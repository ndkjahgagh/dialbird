package com.dialbird.app.player

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaSession
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SavedRecordingDataSourceFactory
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.suyashbelekar.exoplayerhdrutils.exoplayer.source.HdrCompatMediaSourceFactory
import com.suyashbelekar.exoplayerhdrutils.video.transformers.TransformStrategy
import io.github.peerless2012.ass.media.AssHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pool of Media3 [ExoPlayer] slots supporting single-view (live/VOD/DRM/SMB/HDR/ASS) and
 * Multi-View (`2x2`, `1+3`, `1+1`, `PiP`) playback.
 *
 * Modular architecture (`PL-P3-1`):
 * - [DialbirdRenderersFactory]: video/audio/text renderers, Multi-View VDEC QoS & temporal decimation
 * - [DialbirdAudioSinkWrapper]: AudioSink wrapper, LPCM/passthrough routing, stall detection
 * - [DialbirdMediaSourceFactory]: HLS/DASH/TS/MKV/SMB media sources, cookies, ClearKey, ABR
 * - [HdrBitstreamRewriters]: Dolby Vision/HDR10+/SPS parsing & MTK/Amlogic codec reuse rules
 * - [SlotWatchdogController]: black-screen & rendered-output watchdogs + FPS collapse detection
 * - [DialbirdMediaSessionAdapter]: Media3 MediaSession wrapper & callback
 */
@OptIn(UnstableApi::class)
class IptvPlayerPool(
    context: Context,
) {
    internal val appContext: Context = context.applicationContext
    private val context: Context
        get() = appContext

    init {
        registerActivePool(this)
    }

    internal interface SlotEventObserver {
        fun onSlotUpdated(slotIndex: Int) = Unit
        fun onSlotCuesChanged(slotIndex: Int, cues: List<Cue>) = Unit
        fun onSlotError(slotIndex: Int, errorCode: PlaybackErrorCode, message: String?) = Unit
        fun onSlotRemoved(slotIndex: Int) = Unit
    }

    private val slotEventObservers = CopyOnWriteArrayList<SlotEventObserver>()

    internal fun addSlotEventObserver(observer: SlotEventObserver) {
        slotEventObservers.addIfAbsent(observer)
    }

    internal fun removeSlotEventObserver(observer: SlotEventObserver) {
        slotEventObservers.remove(observer)
    }

    private fun notifySlotUpdated(slotIndex: Int) {
        slotEventObservers.forEach { it.onSlotUpdated(slotIndex) }
    }

    private fun notifySlotError(slotIndex: Int, errorCode: PlaybackErrorCode, message: String?) {
        slotEventObservers.forEach { it.onSlotError(slotIndex, errorCode, message) }
    }

    internal class InMemoryPlaybackCookieJar : DialbirdMediaSourceFactory.DialbirdInMemoryPlaybackCookieJar()
    internal class CaptionLeadOffsetTextRenderer(
        delegate: Renderer,
        captionOffsetUsRef: AtomicLong,
        slotIndex: Int = 0,
        streamGenProvider: () -> Long = { 0L },
        warnLogger: (String, Throwable) -> Unit = { msg, err ->
            runCatching { android.util.Log.w("IptvPlayerPool", msg, err) }
        },
    ) : DialbirdCaptionLeadOffsetTextRenderer(delegate, captionOffsetUsRef, slotIndex, streamGenProvider, warnLogger)

    class DynamicLivePlaybackSpeedControl private constructor(
        private val delegate: DialbirdMediaSourceFactory.DialbirdDynamicLivePlaybackSpeedControl,
    ) : LivePlaybackSpeedControl by delegate {
        constructor(
            initialProfile: LiveBufferProfile = LiveBufferProfile.NORMAL,
            initialAllowTimeStretch: Boolean = true,
        ) : this(
            DialbirdMediaSourceFactory.DialbirdDynamicLivePlaybackSpeedControl(
                initialProfile = initialProfile,
                initialAllowTimeStretch = initialAllowTimeStretch,
            ),
        )

        fun updateProfile(profile: LiveBufferProfile) = delegate.updateProfile(profile)

        fun updateAllowTimeStretch(allowed: Boolean) = delegate.updateAllowTimeStretch(allowed)

        fun updateProgressiveTsFastCatchup(enabled: Boolean) =
            delegate.updateProgressiveTsFastCatchup(enabled)
    }

    internal class AdaptiveChunkAbandonmentTracker(
        elapsedRealtimeMs: () -> Long,
    ) : DialbirdMediaSourceFactory.DialbirdAdaptiveChunkAbandonmentTracker(elapsedRealtimeMs)

    internal class FailFastLoadErrorHandlingPolicy(
        maxRetryCount: Int,
        retryDelayMs: Long,
        useJitteredBackoff: Boolean = false,
    ) : DialbirdMediaSourceFactory.DialbirdFailFastLoadErrorHandlingPolicy(maxRetryCount, retryDelayMs, useJitteredBackoff)

    internal class StereoDownmixAudioProcessor : DialbirdStereoDownmixAudioProcessor()

    private val playbackCookieJar = InMemoryPlaybackCookieJar()

    private val sharedOkHttpClient: OkHttpClient by lazy {
        IptvHttpClient.sharedBaseClient.newBuilder()
            .socketFactory(DialbirdMediaSourceFactory.HighThroughputSocketFactory(OKHTTP_SOCKET_RECEIVE_BUFFER_BYTES))
            .cookieJar(playbackCookieJar)
            .addNetworkInterceptor(PlaylistCookieMergeInterceptor)
            .eventListenerFactory { call -> call.request().tag(ViewerTransport::class.java) ?: okhttp3.EventListener.NONE }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(14, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    var plexSmbConfigProvider: (() -> PlexConfig?)? = null

    @Volatile
    var fallbackSmbDvrConfigProvider: (() -> SmbDvrConfig?)? = null

    @Volatile
    internal var smbPrePlaybackProber: (suspend (String) -> PlexSmbProbeResult)? = null

    private val smbLoopbackProxyLock = Any()
    @Volatile
    private var smbLoopbackProxyInstance: SmbLoopbackHttpProxy? = null

    private fun getOrCreateSmbLoopbackProxy(): SmbLoopbackHttpProxy {
        smbLoopbackProxyInstance?.let { return it }
        return synchronized(smbLoopbackProxyLock) {
            smbLoopbackProxyInstance ?: SmbLoopbackHttpProxy().also { smbLoopbackProxyInstance = it }
        }
    }

    internal fun resolvePlexConfigOffMain(): PlexConfig? {
        plexSmbConfigProvider?.let { return runCatching { it.invoke() }.getOrNull() }
        return runCatching { CredentialStore.getInstance(context).getPlexConfig() }.getOrNull()
    }

    internal fun resolveFallbackSmbDvrConfigOffMain(): SmbDvrConfig? {
        fallbackSmbDvrConfigProvider?.let { return runCatching { it.invoke() }.getOrNull() }
        return runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
    }

    suspend fun probeSmbTargetOffMain(
        uriString: String,
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
    ): PlexSmbProbeResult {
        smbPrePlaybackProber?.let { custom ->
            return withContext(Dispatchers.IO) { custom(uriString) }
        }
        return PlexSmbProber.probeOffMain(
            uriString = uriString,
            plexConfigProvider = ::resolvePlexConfigOffMain,
            fallbackSmbDvrConfigProvider = ::resolveFallbackSmbDvrConfigOffMain,
            timeoutMs = timeoutMs,
        )
    }

    /**
     * Probes an SMB target off the main thread and registers a bounded localhost Range-streaming
     * proxy route suitable for `libmpv` or HTTP-only consumers, returning `null` if unreachable.
     */
    suspend fun resolveSmbLoopbackUrlOffMain(
        smbUri: String,
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
    ): String? {
        val probe = probeSmbTargetOffMain(smbUri, timeoutMs = timeoutMs)
        if (probe !is PlexSmbProbeResult.Reachable) return null
        val parsed = PlexSmbUri.parseAnySmbUri(smbUri) ?: return null
        val cfg = withContext(Dispatchers.IO) {
            if (parsed.isDvrAuthority) {
                resolveFallbackSmbDvrConfigOffMain()?.takeIf { it.isConfigured }
            } else {
                PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
                    shareName = parsed.shareName,
                    plexConfig = resolvePlexConfigOffMain(),
                    fallbackSmbDvrConfig = resolveFallbackSmbDvrConfigOffMain(),
                    uriHostOverride = parsed.hostOverride,
                )
            }
        } ?: return null
        return getOrCreateSmbLoopbackProxy().registerTarget(cfg, parsed.relativePath)
    }

    fun revokeSmbLoopbackUrl(proxyUrl: String?) {
        smbLoopbackProxyInstance?.revokeUrl(proxyUrl)
    }

    private val slotBitstreamForceFailed = HashMap<Int, Boolean>()
    private val slotTunnelingFailed = HashMap<Int, Boolean>()
    private val slotHdrFallbackAttempted = HashMap<Int, Boolean>()
    private val slotStripHdr10Plus = HashMap<Int, Boolean>()
    private val slotHdrForceMode = HashMap<Int, DoviProfile7Mode>()
    private val slotAudioGainPercentMap = HashMap<Int, AtomicInteger>()
    private val slotLastAudioSignature = HashMap<Int, String>()

    private val lifecycleLock = Any()
    private val slotLifecycleCoordinator = SlotLifecycleCoordinator()
    private val pendingStaggeredReleaseRunnables = CopyOnWriteArrayList<Runnable>()

    private val audioSyncOffsetUs = AtomicLong(0L)
    private val captionOffsetUs = AtomicLong(0L)
    private val broadcastLoudnessModeRef = AtomicReference(BroadcastLoudnessMode.OFF)

    @Volatile
    private var latestAudioCapabilitiesSig: Int = 0
    @Volatile
    private var latestBluetoothAudioActive: Boolean = false
    @Volatile
    private var audioCapabilitiesReceiver: AudioCapabilitiesReceiver? = null
    @Volatile
    private var audioDeviceCallback: AudioDeviceCallback? = null
    @Volatile
    private var audioReceiverRegistered = false
    @Volatile
    private var poolReleased = false
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var pendingAudioReceiverRunnable: Runnable? = null
    @Volatile
    private var pendingAudioHotplugRunnable: Runnable? = null
    @Volatile
    private var boundAssOverlayController: AssOverlayController? = null
    @Volatile
    private var lastMultiViewLayoutParams: MultiViewLayoutSnapshot? = null
    @Volatile
    private var poolScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private data class MultiViewLayoutSnapshot(
        val layout: String,
        val focusedSlotIndex: Int,
        val tileCount: Int,
        val smartScalingEnabled: Boolean,
    )

    private val failFastLivePolicy = FailFastLoadErrorHandlingPolicy(maxRetryCount = 1, retryDelayMs = 350L)
    // PL-P1-00d: Bump HLS retry count 2 -> 3 with jittered backoff for transient discontinuity reloads.
    private val failFastHlsPolicy = FailFastLoadErrorHandlingPolicy(
        maxRetryCount = 3,
        retryDelayMs = 400L,
        useJitteredBackoff = true,
    )

    class ManagedSlot(
        val slotIndex: Int,
        val player: ExoPlayer,
        val trackSelector: DefaultTrackSelector,
        val loadControl: DynamicAdaptiveLoadControl,
        val liveSpeedControl: DynamicLivePlaybackSpeedControl,
        val isMultiViewMode: Boolean = false,
        val preferExtensionAudio: Boolean = false,
        val requestedVideoDecoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
        val configSignature: String = "",
        @Volatile var liveTimeshiftSec: Int = 0,
        @Volatile var activeVideoDecoderName: String = "",
        @Volatile var mediaSession: MediaSession? = null,
        @Volatile var prepGen: Long = 0L,
        @Volatile var currentChannelId: String = "",
        @Volatile var currentStreamUrl: String = "",
        @Volatile var currentFormat: StreamFormat = StreamFormat.AUTO,
        @Volatile var isLiveStream: Boolean = true,
        @Volatile var formatFlipAttempted: Boolean = false,
        @Volatile var audioExtensionRetryAttempted: Boolean = false,
        @Volatile var codecRetryAttempted: Boolean = false,
        @Volatile var backupDnsAttempted: Boolean = false,
        @Volatile var jellyfinTranscodeFallbackAttempted: Boolean = false,
        @Volatile var firstFrameRendered: Boolean = false,
        @Volatile var videoWidth: Int = 0,
        @Volatile var videoHeight: Int = 0,
        @Volatile var displayAspectRatio: Float = 16f / 9f,
        @Volatile var videoFps: Int = 0,
        @Volatile var videoFpsFloat: Float = 0f,
        @Volatile var measuredPresentedFpsFloat: Float = 0f,
        @Volatile var degradedCompositionDetected: Boolean = false,
        @Volatile var pausedSinceElapsedMs: Long = 0L,
        var portalJob: Job? = null,
        @Volatile var released: Boolean = false,
        @Volatile var frameListener: VideoFrameMetadataListener? = null,
        @Volatile var audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
        @Volatile var doviProfile7Mode: DoviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
        @Volatile var pgsHdrBrightnessPercent: Int = PlayerEngineConfig().clampedPgsHdrBrightnessPercent,
        @Volatile var bitstreamPassthroughActive: Boolean = false,
        @Volatile var bitstreamForceFailed: Boolean = false,
        @Volatile var tunnelingActive: Boolean = false,
        @Volatile var smbFallbackAttempted: Boolean = false,
        @Volatile var fallbackHttpUrl: String? = null,
        @Volatile var lastStartPositionMs: Long = C.TIME_UNSET,
        @Volatile var lastPositionMs: Long = C.TIME_UNSET,
        @Volatile var activeSmbProxyUrl: String? = null,
        @Volatile var audioUnderrunCount: Int = 0,
        @Volatile var rebufferCount: Int = 0,
        @Volatile var hfrDropBurstCount: Int = 0,
        @Volatile var stripHdr10PlusSei: Boolean = false,
        @Volatile var mpvRouteNotificationSent: Boolean = false,
        @Volatile var audioPipelineSignature: String = "",
    ) {
        @Volatile internal var currentResolutionTier: VideoResolutionTier? = null
        @Volatile internal var isPrimaryOrFocusedMultiViewTile: Boolean = slotIndex == 0
        @Volatile internal var thermalForceDecimation: Boolean = false
        @Volatile internal var dropBurstForceDecimation: Boolean = false
        internal val forceTemporalDecimation: Boolean
            get() = thermalForceDecimation || dropBurstForceDecimation
        @Volatile internal var hlsDiscontinuityStallSeen: Boolean = false
        @Volatile internal var lastAspectMode: VideoAspectMode = VideoAspectMode.FIT
        internal var transport: ViewerTransport? = null
        internal var lastEngineConfig: PlayerEngineConfig = PlayerEngineConfig()
        internal var lastEnableMediaSession: Boolean = false
        internal var lastPlaybackRequest: ResolvedPlaybackRequest? = null
        internal var lastForcedFormat: StreamFormat = StreamFormat.AUTO
        internal var lastIsVodReplay: Boolean = false
        internal var lastSubtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList()
        internal var subtitlesDisabled: Boolean = false
        internal var lastBypassVodDiskCache: Boolean = false
        val renderedChannel = androidx.compose.runtime.mutableStateOf<String?>(null)
        val displayAspectRatioState = androidx.compose.runtime.mutableFloatStateOf(16f / 9f)
        internal var audioConfirmed = false
        internal var hasReachedReady = false
        internal var mediaBytes = AtomicLong()
        @Volatile internal var emptyHttpResponse = false
        internal var trackedAudio = AtomicReference<AudioTrack?>()
        internal var radioConfirmed = false
        internal var radioCheck: Runnable? = null
        internal val bitrateEstimator = StreamBitrateEstimator { android.os.SystemClock.elapsedRealtime() }
        internal var loudnessEnhancer: LoudnessEnhancer? = null
        internal var loudnessAudioSessionId: Int = C.AUDIO_SESSION_ID_UNSET
        internal var loudnessProcessor: BroadcastLoudnessAudioProcessor? = null
        internal var assHandler: AssHandler? = null
        internal val hfrDropBurstDetector = HfrDropBurstDetector()
        internal val seekCoalescer = SeekCoalescer()
        internal val audioTrackStallDetector = AudioTrackStallDetector()
        internal var audioStallRecovery = AudioStallRecovery()
        internal var pendingSeekRunnable: Runnable? = null
        internal var scrubbingOffRunnable: Runnable? = null
        internal var blackScreenWatchdogRunnable: Runnable? = null
        internal var frameWatchdog: Runnable? = null
        internal var renderedSurface: android.view.Surface? = null
        internal var tileView: WeakReference<View>? = null
        internal val tileOutput = Media3TileOutput()
        internal var videoOutputGuard = VideoOutputGuard(
            stallTimeoutMs = if (isMultiViewMode) MULTI_VIEW_STALL_TIMEOUT_MS else VideoOutputGuard.DEFAULT_STALL_TIMEOUT_MS,
        )
        internal val tileLivenessTracker = TileLivenessTracker()
        internal val fpsCollapseDetector = SustainedFpsCollapseDetector()
        internal var lastAudioSinkRef: AudioSink? = null
        internal var activeSpatializerSkipDownmix: Boolean = false
    }

    private val slots = ConcurrentHashMap<Int, ManagedSlot>()
    private var focusedAudioSlot = 0
    private val _slot0NativeCues = MutableStateFlow<List<Cue>>(emptyList())
    val slot0NativeCues: StateFlow<List<Cue>> = _slot0NativeCues.asStateFlow()
    @Volatile
    var isBackgroundAudioOnly: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (Looper.myLooper() == Looper.getMainLooper()) {
                refreshAudioOffloadForAllSlots()
            } else {
                mainHandler.post { refreshAudioOffloadForAllSlots() }
            }
        }
    private val mediaAudioAttributes = buildSlotAudioAttributes(passthroughActive = false, stereoDownmix = false)

    @Volatile
    var onPoolChanged: (() -> Unit)? = null

    /** (slotIndex, width, height, roundedFps, exactFpsFloat, displayAspectRatio) */
    @Volatile
    var onVideoFormatChanged: ((Int, Int, Int, Int, Float, Float) -> Unit)? = null

    @Volatile
    var onFirstVideoFrame: ((Int, String) -> Unit)? = null

    @Volatile
    var onVideoStall: ((Int, String) -> Unit)? = null

    @Volatile
    var onPlayWhenReadyChanged: ((Int, Boolean) -> Unit)? = null

    @Volatile
    var onPlaybackStateChanged: ((Int, Int) -> Unit)? = null

    @Volatile
    var onSeekableChanged: ((Int, Boolean) -> Unit)? = null

    @Volatile
    var onCuesChanged: ((Int, List<Cue>) -> Unit)? = null

    @Volatile
    var onTracksChanged: ((Int) -> Unit)? = null

    @Volatile
    var onExternalPlaybackCommand: ((Int, Boolean) -> Unit)? = null

    @Volatile
    var onExternalStopCommand: ((Int) -> Unit)? = null

    @Volatile
    var onStreamEnded: ((Int) -> Unit)? = null

    @Volatile
    var onPlayerError: ((Int, PlaybackException, Boolean) -> Unit)? = null

    @Volatile
    var onStreamUnavailableCode: ((Int, PlaybackErrorCode, String) -> Unit)? = null

    @Volatile
    var onPlaybackActivityChanged: (() -> Unit)? = null

    val supportsJellyfinFfmpegAudio: Boolean by lazy { isFfmpegAudioAvailable() }

    val supportsSoftwareVideoOrAudioDecoding: Boolean by lazy {
        supportsJellyfinFfmpegAudio || hasSoftwareVideoDecoder()
    }

    fun bindAssOverlayController(controller: AssOverlayController?) {
        boundAssOverlayController = controller
        if (controller != null) {
            slots[0]?.assHandler?.let { handler ->
                controller.bindAssHandler(handler)
            }
        }
    }

    private fun ensureAudioCapabilitiesReceiver() {
        poolReleased = false
        registerActivePool(this)
        if (audioReceiverRegistered) return
        val register = Runnable {
            pendingAudioReceiverRunnable = null
            if (audioReceiverRegistered || poolReleased) return@Runnable
            runCatching {
                val receiver = AudioCapabilitiesReceiver(
                    appContext,
                    { caps ->
                        DialbirdAudioCapabilities.invalidateDirectAudioProbeCache()
                        DeviceMediaCapabilities.invalidateDynamicCache()
                        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(appContext, mediaAudioAttributes)
                        val newSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(
                            caps = caps,
                            maxChannels = caps.maxChannelCount,
                            bluetoothAudioActive = btActive,
                        )
                        if (newSig != latestAudioCapabilitiesSig || btActive != latestBluetoothAudioActive) {
                            scheduleAudioHotplugRenegotiation(newSig, btActive)
                        } else {
                            cancelPendingAudioHotplug()
                        }
                    },
                    mediaAudioAttributes,
                    null,
                )
                val initialCaps = receiver.register()
                val initialBt = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
                latestBluetoothAudioActive = initialBt
                latestAudioCapabilitiesSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(
                    caps = initialCaps,
                    maxChannels = initialCaps.maxChannelCount,
                    bluetoothAudioActive = initialBt,
                )
                audioCapabilitiesReceiver = receiver
                audioReceiverRegistered = true
            }
            runCatching {
                val am = context.applicationContext.getSystemService(AudioManager::class.java)
                if (am != null && audioDeviceCallback == null) {
                    val cb = object : AudioDeviceCallback() {
                        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                            onAudioDeviceTopologyChanged()
                        }

                        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                            onAudioDeviceTopologyChanged()
                        }
                    }
                    am.registerAudioDeviceCallback(cb, mainHandler)
                    audioDeviceCallback = cb
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            register.run()
        } else {
            pendingAudioReceiverRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingAudioReceiverRunnable = register
            mainHandler.post(register)
        }
    }

    private fun cancelPendingAudioHotplug() {
        pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioHotplugRunnable = null
    }

    private fun onAudioDeviceTopologyChanged() {
        if (poolReleased) return
        DialbirdAudioCapabilities.invalidateDirectAudioProbeCache()
        DeviceMediaCapabilities.invalidateDynamicCache()
        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
        val caps = runCatching { AudioCapabilities.getCapabilities(context, mediaAudioAttributes, null) }
            .getOrElse { AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES }
        val newSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(
            caps = caps,
            maxChannels = caps.maxChannelCount,
            bluetoothAudioActive = btActive,
        )
        if (newSig != latestAudioCapabilitiesSig || btActive != latestBluetoothAudioActive) {
            scheduleAudioHotplugRenegotiation(newSig, btActive)
        } else {
            cancelPendingAudioHotplug()
        }
    }

    private fun scheduleAudioHotplugRenegotiation(newSig: Int, btActive: Boolean) {
        pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
        val applyUpdate = Runnable {
            pendingAudioHotplugRunnable = null
            if (poolReleased) return@Runnable
            val changed = newSig != latestAudioCapabilitiesSig || btActive != latestBluetoothAudioActive
            latestAudioCapabilitiesSig = newSig
            latestBluetoothAudioActive = btActive
            if (changed) {
                renegotiateActiveSlotsOnAudioHotplug()
            }
        }
        pendingAudioHotplugRunnable = applyUpdate
        mainHandler.postDelayed(applyUpdate, 320L)
    }

    private fun resolveHotplugOrRebuildResumePositionMs(slot: ManagedSlot): Long {
        if (slot.isLiveStream) return C.TIME_UNSET
        val playerPos = slot.player.currentPosition.coerceAtLeast(0L)
        if (playerPos > 0L) return playerPos
        val trackedPos = slot.lastPositionMs
        if (trackedPos > 0L && trackedPos != C.TIME_UNSET) return trackedPos
        val initialStartPos = slot.lastStartPositionMs
        if (initialStartPos > 0L && initialStartPos != C.TIME_UNSET) return initialStartPos
        return 0L
    }

    private fun renegotiateActiveSlotsOnAudioHotplug() {
        if (poolReleased || slots.isEmpty()) return
        for (slotIndex in slots.keys.toList()) {
            val slot = slots[slotIndex] ?: continue
            if (slot.released || slot.isMultiViewMode) continue
            val savedReq = slot.lastPlaybackRequest ?: continue
            val state = slot.player.playbackState
            if ((state == Player.STATE_IDLE && slot.portalJob?.isActive != true) || state == Player.STATE_ENDED) continue
            slotBitstreamForceFailed.remove(slotIndex)
            slotTunnelingFailed.remove(slotIndex)
            val resumePosMs = resolveHotplugOrRebuildResumePositionMs(slot)
            val wasPlayWhenReady = slot.player.playWhenReady
            val savedConfig = slot.lastEngineConfig
            val enableSession = slot.lastEnableMediaSession
            val isLive = slot.isLiveStream
            val channelId = slot.currentChannelId
            val forcedFmt = slot.lastForcedFormat
            val isVodReplay = slot.lastIsVodReplay
            val subs = slot.lastSubtitleConfigurations
            val bypassCache = slot.lastBypassVodDiskCache
            val savedFallbackUrl = slot.fallbackHttpUrl
            val savedAspect = slot.lastAspectMode
            val rebuilt = getOrCreateSlot(
                slotIndex = slotIndex,
                isMultiView = false,
                preferExtensionAudio = slot.preferExtensionAudio,
                enableMediaSession = enableSession,
                config = savedConfig,
                isLiveContent = isLive,
            )
            rebuilt.audioPipelineSignature = computeAudioPipelineSignature(
                isMultiView = false,
                preferExtensionAudio = rebuilt.preferExtensionAudio,
                config = savedConfig,
                btActive = latestBluetoothAudioActive,
                bitstreamForceFailed = false,
            )
            applyLiveSettings(slotIndex, savedConfig, savedAspect)
            playStream(
                slot = rebuilt,
                channelId = channelId,
                request = savedReq,
                isLive = isLive,
                forcedFormat = forcedFmt,
                playWhenReady = wasPlayWhenReady,
                startPositionMs = resumePosMs,
                isVodReplay = isVodReplay,
                subtitleConfigurations = subs,
                subtitlesDisabled = slot.subtitlesDisabled,
                bypassVodDiskCache = bypassCache,
                preserveTrackOverrides = true,
                fallbackHttpUrl = savedFallbackUrl,
            )
        }
    }

    private fun refreshAudioOffloadForAllSlots() {
        for (slot in slots.values) {
            if (slot.released) continue
            val prefs = buildAudioOffloadPreferences(
                isBackgroundAudioOnly = isBackgroundAudioOnly,
                isMultiView = slot.isMultiViewMode,
                config = slot.lastEngineConfig,
                bitstreamPassthroughActive = slot.bitstreamPassthroughActive,
            )
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .setAudioOffloadPreferences(prefs)
                .build()
        }
    }

    /**
     * `P0-08` & `PL-P1-6`: Releases unused Multi-View slots (such as slots 2–3 during `1+3 -> PiP`)
     * on the Main looper, immediately freeing stream capacity leases and staggering secondary
     * `ExoPlayer.release()` calls across frames to avoid simultaneous ION/EGL memory spikes.
     */
    fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) {
        val runRelease = {
            val excessIndices = slots.keys.filter { it !in keepSlots }.sortedDescending()
            excessIndices.forEachIndexed { order, idx ->
                releaseSlotOnMain(idx, staggerReleaseDelayMs = order * STAGGERED_SLOT_TEARDOWN_MS)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runRelease()
        } else {
            mainHandler.post(runRelease)
        }
    }

    fun stopStream(slot: ManagedSlot, clearItems: Boolean = true) {
        slot.prepGen++
        cancelBlackScreenWatchdog(slot)
        cancelFrameWatchdog(slot)
        slot.renderedSurface = null
        slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.pendingSeekRunnable = null
        slot.scrubbingOffRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.scrubbingOffRunnable = null
        slot.seekCoalescer.reset()
        slot.hfrDropBurstDetector.reset()
        slot.audioTrackStallDetector.reset()
        runCatching { slot.player.setScrubbingModeEnabled(false) }
        slot.player.volume = 0f
        slot.audioConfirmed = false
        slot.hasReachedReady = false
        slot.firstFrameRendered = false
        slot.measuredPresentedFpsFloat = 0f
        slot.degradedCompositionDetected = false
        slot.audioUnderrunCount = 0
        slot.rebufferCount = 0
        slot.hfrDropBurstCount = 0
        slot.thermalForceDecimation = false
        slot.dropBurstForceDecimation = false
        slot.mpvRouteNotificationSent = false
        slot.activeVideoDecoderName = ""
        slot.renderedChannel.value = null
        slot.displayAspectRatio = 16f / 9f
        slot.displayAspectRatioState.floatValue = 16f / 9f
        slot.portalJob?.cancel()
        slot.portalJob = null
        slot.activeSmbProxyUrl?.let { proxyUrl ->
            slot.activeSmbProxyUrl = null
            revokeSmbLoopbackUrl(proxyUrl)
        }
        slot.frameListener?.let { fl ->
            runCatching { slot.player.clearVideoFrameMetadataListener(fl) }
            slot.frameListener = null
        }
        slot.transport?.retire()
        slot.transport = null
        slot.mediaBytes = AtomicLong()
        slot.emptyHttpResponse = false
        slot.trackedAudio.set(null)
        slot.radioConfirmed = false
        slot.radioCheck?.let { mainHandler.removeCallbacks(it) }
        slot.radioCheck = null
        slot.bitrateEstimator.reset()
        releaseLoudnessEnhancer(slot)
        if (slot.slotIndex == 0) {
            _slot0NativeCues.value = emptyList()
            NativeSubtitleCueBridge.clearIfOwner(this)
            if (slot.assHandler != null) {
                boundAssOverlayController?.clear()
            }
        }
        slot.player.playWhenReady = false
        slot.player.stop()
        if (clearItems) slot.player.clearMediaItems()
        StreamCapacity.device.release(slot)
        if (slots.values.none { it !== slot && it.player.playbackState != Player.STATE_IDLE }) {
            playbackCookieJar.clear()
        }
        notifySlotUpdated(slot.slotIndex)
    }

    /** `PL-P1-6`: Enforces Main-Looper execution for `ExoPlayer`/`MediaSession`/`LoudnessEnhancer` teardown. */
    fun releaseSlot(slotIndex: Int) {
        val token = synchronized(lifecycleLock) {
            slotLifecycleCoordinator.beginReleaseSlot(slotIndex)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            releaseSlotOnMain(slotIndex, staggerReleaseDelayMs = 0L)
        } else {
            mainHandler.post {
                val shouldRun = synchronized(lifecycleLock) {
                    slotLifecycleCoordinator.shouldExecuteReleaseSlot(slotIndex, token)
                }
                if (shouldRun) {
                    releaseSlotOnMain(slotIndex, staggerReleaseDelayMs = 0L)
                }
            }
        }
    }

    private fun releaseSlotOnMain(slotIndex: Int, staggerReleaseDelayMs: Long) {
        val removed = slots.remove(slotIndex) ?: return
        stopStream(removed)
        releaseLoudnessEnhancer(removed)
        removed.assHandler?.let { handler ->
            if (slotIndex == 0) {
                boundAssOverlayController?.bindAssHandler(null)
            } else if (boundAssOverlayController != null) {
                runCatching {
                    handler.renderCallback = null
                    handler.videoTimeCallback = null
                }
            }
            runCatching { handler.release() }
        }
        removed.assHandler = null
        removed.mediaSession?.let { session ->
            // Order matters: detach from MediaPlaybackService (removeSession) first so the service never
            // holds a released session, then release the session, and only then the player it wraps.
            runCatching { BackgroundSessionRegistry.withdraw(session) }
            runCatching { session.release() }
        }
        removed.mediaSession = null
        runCatching { removed.frameListener?.let { removed.player.clearVideoFrameMetadataListener(it) } }
        removed.frameListener = null
        removed.released = true
        runCatching { removed.player.clearVideoSurface() }
        if (staggerReleaseDelayMs > 0L && !poolReleased) {
            lateinit var staggeredTask: Runnable
            staggeredTask = Runnable {
                pendingStaggeredReleaseRunnables.remove(staggeredTask)
                runCatching {
                    if (!removed.player.isReleased) {
                        removed.player.release()
                    }
                }
            }
            pendingStaggeredReleaseRunnables.add(staggeredTask)
            mainHandler.postDelayed(staggeredTask, staggerReleaseDelayMs)
        } else {
            runCatching {
                if (!removed.player.isReleased) {
                    removed.player.release()
                }
            }
        }
        slotEventObservers.forEach { it.onSlotRemoved(slotIndex) }
        onPoolChanged?.invoke()
    }

    internal fun activeSlotIndices(): List<Int> = slots.keys.toList()

    fun releaseMultiViewSlots() {
        val runRelease = {
            focusedAudioSlot = 0
            lastMultiViewLayoutParams = null
            val mvIndices = slots.values.filter { it.isMultiViewMode }.map { it.slotIndex }.sortedDescending()
            mvIndices.forEach { releaseSlotOnMain(it, staggerReleaseDelayMs = 0L) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runRelease()
        } else {
            mainHandler.post(runRelease)
        }
    }

    /** `PL-P1-6`: Enforces Main-Looper execution for full pool teardown, guarding stale background posts. */
    fun releaseAll() {
        val token = synchronized(lifecycleLock) {
            slotLifecycleCoordinator.beginReleaseAll()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            releaseAllOnMain()
        } else {
            mainHandler.post {
                val releaseWholePool = synchronized(lifecycleLock) {
                    slotLifecycleCoordinator.shouldExecuteReleaseAll(token)
                }
                if (releaseWholePool) {
                    releaseAllOnMain()
                } else {
                    val staleIds = synchronized(lifecycleLock) {
                        slotLifecycleCoordinator.staleSlotsAfterReleaseAll(slots.keys.toList(), token)
                    }
                    staleIds.forEach { releaseSlotOnMain(it, staggerReleaseDelayMs = 0L) }
                }
            }
        }
    }

    private fun releaseAllOnMain() {
        focusedAudioSlot = 0
        lastMultiViewLayoutParams = null
        poolReleased = true
        pendingAudioReceiverRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioReceiverRunnable = null
        pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioHotplugRunnable = null
        // Drain any staggered player releases synchronously on Main before finishing teardown.
        val pendingStaggered = pendingStaggeredReleaseRunnables.toList()
        pendingStaggeredReleaseRunnables.clear()
        for (task in pendingStaggered) {
            mainHandler.removeCallbacks(task)
            runCatching { task.run() }
        }
        poolScope.coroutineContext[Job]?.cancel()
        poolScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        for (idx in slots.keys.toList()) {
            releaseSlotOnMain(idx, staggerReleaseDelayMs = 0L)
        }
        boundAssOverlayController?.bindAssHandler(null)
        boundAssOverlayController = null
        _slot0NativeCues.value = emptyList()
        NativeSubtitleCueBridge.clearIfOwner(this)
        slotBitstreamForceFailed.clear()
        slotTunnelingFailed.clear()
        slotHdrFallbackAttempted.clear()
        slotStripHdr10Plus.clear()
        slotHdrForceMode.clear()
        slotAudioGainPercentMap.clear()
        slotLastAudioSignature.clear()
        playbackCookieJar.clear()
        LiveTimeshiftCache.releaseAndClear(context)
        synchronized(smbLoopbackProxyLock) {
            runCatching { smbLoopbackProxyInstance?.close() }
            smbLoopbackProxyInstance = null
        }
        if (audioReceiverRegistered) {
            val rec = audioCapabilitiesReceiver
            audioCapabilitiesReceiver = null
            audioReceiverRegistered = false
            if (rec != null) {
                runCatching { rec.unregister() }
            }
        }
        val devCb = audioDeviceCallback
        audioDeviceCallback = null
        if (devCb != null) {
            val am = context.applicationContext.getSystemService(AudioManager::class.java)
            if (am != null) {
                runCatching { am.unregisterAudioDeviceCallback(devCb) }
            }
        }
        mainHandler.removeCallbacks(clearTrimMemoryRunnable)
        unregisterActivePool(this)
    }

    private val clearTrimMemoryRunnable = Runnable {
        clearMemoryPressureInternal()
    }

    private fun clearMemoryPressureInternal() {
        if (poolReleased) return
        mainHandler.removeCallbacks(clearTrimMemoryRunnable)
        for (slot in slots.values) {
            if (!slot.released) {
                slot.loadControl.clearMemoryPressure()
            }
        }
    }

    /** H44: Restores normal buffer budgets across all active slots after memory pressure subsides. */
    fun clearMemoryPressure() {
        if (poolReleased) return
        val dispatch = Runnable { clearMemoryPressureInternal() }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
    }

    fun handleTrimMemory(level: Int) {
        if (poolReleased) return
        val dispatch = Runnable {
            if (poolReleased) return@Runnable
            for (slot in slots.values) {
                if (!slot.released) {
                    slot.loadControl.shedBuffersForMemoryPressure(level)
                }
            }
            mainHandler.removeCallbacks(clearTrimMemoryRunnable)
            if (level > 0) {
                // H44: Never latch memory-pressure shedding permanently; auto-restore after 60s.
                mainHandler.postDelayed(clearTrimMemoryRunnable, 60_000L)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
    }

    fun handleThermalStatusChanged(status: Int) {
        if (poolReleased) return
        val dispatch = Runnable {
            if (poolReleased) return@Runnable
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                val severeCap = if (status >= PowerManager.THERMAL_STATUS_CRITICAL) {
                    MultiViewTileVideoCap(640, 360, 30, 800_000)
                } else {
                    MultiViewTileVideoCap(854, 480, 30, 1_500_000)
                }
                for ((idx, slot) in slots) {
                    if (slot.released || !slot.isMultiViewMode) continue
                    val isSecondary = idx != focusedAudioSlot
                    slot.thermalForceDecimation = isSecondary
                    if (!isSecondary) continue
                    slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                        .setMaxVideoSize(severeCap.maxWidth, severeCap.maxHeight)
                        .setMaxVideoFrameRate(severeCap.maxFrameRate)
                        .setMaxVideoBitrate(severeCap.maxBitrateBps)
                        .setExceedVideoConstraintsIfNecessary(true)
                        .setForceHighestSupportedBitrate(false)
                        .build()
                }
            } else {
                // M08: always clear thermal decimation across ALL slots on cooling, even if layout snapshot is absent.
                for ((_, slot) in slots) {
                    if (!slot.released) slot.thermalForceDecimation = false
                }
                lastMultiViewLayoutParams?.let { mv ->
                    updateMultiViewTileVideoCaps(
                        layout = mv.layout,
                        focusedSlotIndex = mv.focusedSlotIndex,
                        tileCount = mv.tileCount,
                        smartScalingEnabled = mv.smartScalingEnabled,
                    )
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
    }

    fun setScrubbingModeEnabled(slotIndex: Int, enabled: Boolean) {
        val slot = slots[slotIndex] ?: return
        if (slot.released) return
        runCatching {
            slot.player.setScrubbingModeEnabled(enabled && !slot.isLiveStream)
        }
    }

    fun seekCoalesced(slotIndex: Int, positionMs: Long) {
        val slot = slots[slotIndex] ?: return
        if (slot.released) return
        val safePos = positionMs.coerceAtLeast(0L)
        if (slot.isLiveStream) {
            slot.player.seekTo(safePos)
            return
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        when (val plan = slot.seekCoalescer.enqueueSeek(safePos, nowMs)) {
            is SeekCoalescer.Plan.Immediate -> {
                slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
                slot.pendingSeekRunnable = null
                slot.player.seekTo(plan.positionMs)
            }
            is SeekCoalescer.Plan.Deferred -> {
                runCatching { slot.player.setScrubbingModeEnabled(true) }
                slot.scrubbingOffRunnable?.let { mainHandler.removeCallbacks(it) }
                slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
                val runSeek = Runnable {
                    slot.pendingSeekRunnable = null
                    if (slots[slotIndex] !== slot || slot.released) return@Runnable
                    val finalPos = slot.seekCoalescer.consumePending(android.os.SystemClock.elapsedRealtime())
                    if (finalPos != null) {
                        slot.player.seekTo(finalPos)
                    }
                    val disableScrub = Runnable {
                        slot.scrubbingOffRunnable = null
                        if (slots[slotIndex] === slot && !slot.released) {
                            runCatching { slot.player.setScrubbingModeEnabled(false) }
                        }
                    }
                    slot.scrubbingOffRunnable = disableScrub
                    mainHandler.postDelayed(disableScrub, 300L)
                }
                slot.pendingSeekRunnable = runSeek
                mainHandler.postDelayed(runSeek, plan.delayMs)
            }
        }
    }

    fun getAppliedLoudnessGainDb(slotIndex: Int): Float {
        val slot = slots[slotIndex] ?: return 0f
        val proc = slot.loudnessProcessor
        if (proc != null && proc.isConfiguredAndReady()) {
            return proc.measuredAppliedGainDb
        }
        val userGainDb = BroadcastLoudnessDsp.gainPercentToDb(slot.audioGainPercent)
        val modeGainDb = if (broadcastLoudnessModeRef.get() != BroadcastLoudnessMode.OFF) {
            BroadcastLoudnessDsp.linearToDb(BroadcastLoudnessDsp.paramsFor(broadcastLoudnessModeRef.get()).makeupLinear)
        } else {
            0f
        }
        return userGainDb + modeGainDb
    }

    fun getSlot(slotIndex: Int): ManagedSlot? = slots[slotIndex]

    fun updateAudioSyncOffsetMs(offsetMs: Int) {
        audioSyncOffsetUs.set(offsetMs.coerceIn(-1000, 1000) * 1_000L)
    }

    fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        broadcastLoudnessModeRef.set(mode)
    }

    fun setAudioGainPercent(slotIndex: Int, percent: Int) {
        val clamped = PlaybackConstants.clampAudioGainPercent(percent)
        slotAudioGainPercentMap.getOrPut(slotIndex) { AtomicInteger(PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) }.set(clamped)
        val slot = slots[slotIndex] ?: return
        val prevGain = slot.audioGainPercent
        slot.audioGainPercent = clamped
        val crossingPcmBoundary = !slot.isMultiViewMode &&
            slot.bitstreamPassthroughActive &&
            prevGain <= PlaybackConstants.MIN_AUDIO_GAIN_PERCENT &&
            clamped > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        if (crossingPcmBoundary && slot.lastPlaybackRequest != null) {
            renegotiateSlotInPlaceForAudioChange(slotIndex, slot.lastEngineConfig.copy(audioGainPercent = clamped))
            return
        }
        applyLoudnessEnhancerForSlot(slot, slot.player.audioSessionId)
        notifySlotUpdated(slotIndex)
    }

    private fun releaseLoudnessEnhancer(slot: ManagedSlot) {
        slot.loudnessEnhancer?.let { enhancer ->
            runCatching { enhancer.enabled = false }
            runCatching { enhancer.release() }
        }
        slot.loudnessEnhancer = null
        slot.loudnessAudioSessionId = C.AUDIO_SESSION_ID_UNSET
    }

    private fun applyLoudnessEnhancerForSlot(slot: ManagedSlot, audioSessionId: Int) {
        if (slot.released || slot.isMultiViewMode) {
            releaseLoudnessEnhancer(slot)
            return
        }
        if (slot.loudnessProcessor?.isConfiguredAndReady() == true) {
            releaseLoudnessEnhancer(slot)
            return
        }
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId == 0) {
            releaseLoudnessEnhancer(slot)
            return
        }
        val clamped = PlaybackConstants.clampAudioGainPercent(slot.audioGainPercent)
        if (clamped <= PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) {
            releaseLoudnessEnhancer(slot)
            return
        }
        val gainMb = computeLoudnessEnhancerGainMb(clamped)
        if (slot.loudnessEnhancer != null && slot.loudnessAudioSessionId != audioSessionId) {
            releaseLoudnessEnhancer(slot)
        }
        val existing = slot.loudnessEnhancer
        if (existing != null) {
            runCatching {
                existing.setTargetGain(gainMb)
                existing.enabled = true
            }.onFailure {
                releaseLoudnessEnhancer(slot)
            }
            return
        }
        runCatching {
            LoudnessEnhancer(audioSessionId).apply {
                setTargetGain(gainMb)
                enabled = true
            }
        }.onSuccess { enhancer ->
            slot.loudnessEnhancer = enhancer
            slot.loudnessAudioSessionId = audioSessionId
        }.onFailure {
            slot.loudnessEnhancer = null
            slot.loudnessAudioSessionId = C.AUDIO_SESSION_ID_UNSET
        }
    }

    /** Updates subtitle timing offset in ms; negative offsets advance TextRenderer reads so earlier captions work (UI-P1-11). */
    fun updateCaptionOffsetMs(offsetMs: Long) {
        captionOffsetUs.set(offsetMs.coerceIn(-10_000L, 10_000L) * 1_000L)
    }

    private fun buildRenderersFactory(
        config: PlayerEngineConfig,
        isMultiView: Boolean,
        routingPlan: DialbirdAudioRoutingPlan,
        bitstreamForceFailed: Boolean = false,
        bluetoothAudioActive: Boolean = false,
        syncOffsetRef: AtomicLong = audioSyncOffsetUs,
        gainPercentProvider: () -> Int = { config.clampedAudioGainPercent },
        enableLowLatencyProvider: () -> Boolean = { false },
        stallDetector: AudioTrackStallDetector = AudioTrackStallDetector(),
        trackedAudioTrackRef: AtomicReference<AudioTrack?> = AtomicReference(),
        onLoudnessProcessorCreated: (BroadcastLoudnessAudioProcessor) -> Unit = {},
        onAudioSinkCreated: (AudioSink) -> Unit = {},
        onAudioTrackStallRecover: (AudioTrack, Long) -> Unit = { _, _ -> },
        assHandler: AssHandler? = null,
        slotIndex: Int = 0,
        streamGenProvider: () -> Long = { slots[slotIndex]?.prepGen ?: 0L },
    ): RenderersFactory = DialbirdRenderersFactory.build(
        context = context,
        config = config,
        isMultiView = isMultiView,
        routingPlan = routingPlan,
        supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
        mediaAudioAttributes = mediaAudioAttributes,
        bitstreamForceFailed = bitstreamForceFailed,
        bluetoothAudioActive = bluetoothAudioActive,
        isConstrainedSoc = isConstrainedMultiViewSoc(context),
        syncOffsetRef = syncOffsetRef,
        captionOffsetUsRef = captionOffsetUs,
        broadcastLoudnessModeProvider = { broadcastLoudnessModeRef.get() },
        gainPercentProvider = gainPercentProvider,
        enableLowLatencyProvider = enableLowLatencyProvider,
        isPrimaryOrFocusedTileProvider = {
            slots[slotIndex]?.isPrimaryOrFocusedMultiViewTile ?: (slotIndex == focusedAudioSlot)
        },
        forceTemporalDecimationProvider = { slots[slotIndex]?.forceTemporalDecimation == true },
        firstFrameRenderedProvider = { slots[slotIndex]?.firstFrameRendered == true },
        declaredFpsProvider = { slots[slotIndex]?.videoFpsFloat ?: 0f },
        stallDetector = stallDetector,
        trackedAudioTrackRef = trackedAudioTrackRef,
        mainHandler = mainHandler,
        onLoudnessProcessorCreated = onLoudnessProcessorCreated,
        onAudioSinkCreated = onAudioSinkCreated,
        onAudioTrackStallRecover = onAudioTrackStallRecover,
        assHandler = assHandler,
        slotIndex = slotIndex,
        streamGenProvider = streamGenProvider,
    )

    /** Creates an ExoPlayer for saved recordings (local, SAF, SMB/NAS, or Dispatcharr HTTP) using the same FFmpeg audio/video pipeline. */
    fun createSavedRecordingPlayer(
        config: PlayerEngineConfig,
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
        allowPrivateLan: Boolean = false,
    ): ExoPlayer {
        ensureAudioCapabilitiesReceiver()
        val isolatedOffsetUs = AtomicLong(config.audioSyncOffsetMs.coerceIn(-1000, 1000) * 1_000L)
        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
        val skipDownmixForSpatializer = config.stereoDownmix &&
            DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, isTvDevice(context))
        val routingPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = config,
            isMultiView = false,
            preferExtensionAudio = false,
            supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
            bitstreamForceFailed = false,
            bluetoothAudioActive = btActive,
            skipDownmixForSpatializer = skipDownmixForSpatializer,
        )
        val renderersFactory = buildRenderersFactory(
            config = config,
            isMultiView = false,
            routingPlan = routingPlan,
            bluetoothAudioActive = btActive,
            syncOffsetRef = isolatedOffsetUs,
        )
        val tunnelingAllowed = shouldEnableTunneling(
            config = config,
            isMultiView = false,
            isLiveContent = false,
            isTvDevice = isTvDevice(context),
            bluetoothAudioActive = btActive,
        )
        val trackSelector = DefaultTrackSelector(context, DialbirdMediaSourceFactory.DialbirdAdaptiveTrackSelectionFactory()).apply {
            parameters = buildUponParameters()
                .clearViewportSizeConstraints()
                .clearVideoSizeConstraints()
                .setTunnelingEnabled(tunnelingAllowed)
                .build()
        }
        val routingFactory = createSavedRecordingDataSourceFactory(
            smbDataSourceFactory = smbDataSourceFactory,
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
            allowPrivateLan = allowPrivateLan,
        )
        val pgsMergeFactory = PgsMergeSubtitleParserFactory(useDisplaySetReplacement = true)
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
            .setSubtitleParserFactory(pgsMergeFactory)
            .setTsExtractorFlags(DEFAULT_TS_PAYLOAD_FLAGS)
        val baseMediaSourceFactory: MediaSource.Factory = DefaultMediaSourceFactory(routingFactory, extractors)
            .setSubtitleParserFactory(pgsMergeFactory)
        val doviStrategy = doviTransformStrategyFor(config.doviProfile7Mode)
        val mediaSourceFactory: MediaSource.Factory = if (doviStrategy != null) {
            HdrCompatMediaSourceFactory(baseMediaSourceFactory, doviStrategy)
        } else {
            baseMediaSourceFactory
        }
        val slotAttrs = buildSlotAudioAttributes(
            passthroughActive = routingPlan.bitstreamPassthroughActive,
            stereoDownmix = routingPlan.poolDownmix,
        )
        return ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setAudioAttributes(slotAttrs, true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setUsePlatformDiagnostics(false)
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
    }

    fun createSavedRecordingDataSourceFactory(
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
        allowPrivateLan: Boolean = false,
    ): DataSource.Factory {
        val origin = allowedHttpOriginBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
        val httpFactory = if (origin != null) {
            val originScopedClient = okhttp3.Call.Factory { req ->
                val urlStr = req.url.toString()
                val sameOrigin = com.dialbird.app.data.ingest.DispatcharrUrls.isExactTokenOrigin(origin, urlStr)
                val allowLan = sameOrigin && allowPrivateLan
                val next = req.newBuilder()
                    .tag(
                        IptvHttpClient.OriginZonePolicy::class.java,
                        IptvHttpClient.OriginZonePolicy(
                            allowPrivateLan = allowLan,
                            lanOnly = false,
                            rootOriginHost = origin.toHttpUrlOrNull()?.host,
                        ),
                    )
                if (sameOrigin) {
                    httpHeaders.forEach { (k, v) -> next.header(k, v) }
                } else {
                    val safeHeaderNames = StreamUrlResolver.stripSensitiveAuthHeaders(
                        req.headers.names().associateWith { req.headers[it].orEmpty() },
                    ).keys
                    for (name in req.headers.names()) {
                        if (name !in safeHeaderNames) {
                            next.removeHeader(name)
                        }
                    }
                }
                sharedOkHttpClient.newCall(next.build())
            }
            OkHttpDataSource.Factory(originScopedClient)
                .setUserAgent(StreamUrlResolver.DEFAULT_USER_AGENT)
        } else {
            null
        }
        return SavedRecordingDataSourceFactory(context, smbDataSourceFactory, isGrowingProvider, httpFactory)
    }

    private fun renegotiateSlotInPlaceForAudioChange(
        slotIndex: Int,
        updatedConfig: PlayerEngineConfig,
    ) {
        val managed = slots[slotIndex] ?: return
        rebuildAndReplay(
            slot = managed,
            updatedConfig = updatedConfig,
        )
    }

    /**
     * Rebuilds [slot] with [updatedConfig] / [preferExtensionAudio] and replays the active stream
     * on the Main thread only if [slot], its `prepGen`, `currentChannelId`, `currentStreamUrl`,
     * and `lastPlaybackRequest` are still active (preventing delayed fallbacks from overwriting a zapped channel).
     */
    private fun rebuildAndReplay(
        slot: ManagedSlot,
        updatedConfig: PlayerEngineConfig = slot.lastEngineConfig,
        preferExtensionAudio: Boolean = slot.preferExtensionAudio,
        isMultiView: Boolean = slot.isMultiViewMode,
        resumePositionMs: Long = resolveHotplugOrRebuildResumePositionMs(slot),
    ): Boolean {
        val savedReq = slot.lastPlaybackRequest ?: return false
        if (slot.released || poolReleased) return false
        val slotIndex = slot.slotIndex
        val capturedGen = slot.prepGen
        val channelId = slot.currentChannelId
        val streamUrl = slot.currentStreamUrl
        val wasPlayWhenReady = slot.player.playWhenReady
        val enableSession = slot.lastEnableMediaSession
        val isLive = slot.isLiveStream
        val forcedFmt = slot.lastForcedFormat
        val isVodReplay = slot.lastIsVodReplay
        val subs = slot.lastSubtitleConfigurations
        val bypassCache = slot.lastBypassVodDiskCache
        val savedFallbackUrl = slot.fallbackHttpUrl
        val savedAspect = slot.lastAspectMode
        mainHandler.post {
            if (poolReleased || slot.released) return@post
            val currentSlot = slots[slotIndex] ?: return@post
            if (currentSlot !== slot ||
                currentSlot.prepGen != capturedGen ||
                currentSlot.currentChannelId != channelId ||
                currentSlot.currentStreamUrl != streamUrl ||
                currentSlot.lastPlaybackRequest !== savedReq
            ) {
                return@post
            }
            val rebuilt = getOrCreateSlot(
                slotIndex = slotIndex,
                isMultiView = isMultiView,
                preferExtensionAudio = preferExtensionAudio,
                enableMediaSession = enableSession,
                config = updatedConfig,
                isLiveContent = isLive,
            )
            applyLiveSettings(slotIndex, updatedConfig, savedAspect)
            playStream(
                slot = rebuilt,
                channelId = channelId,
                request = savedReq,
                isLive = isLive,
                forcedFormat = forcedFmt,
                playWhenReady = wasPlayWhenReady,
                startPositionMs = resumePositionMs,
                isVodReplay = isVodReplay,
                subtitleConfigurations = subs,
                subtitlesDisabled = slot.subtitlesDisabled,
                bypassVodDiskCache = bypassCache,
                preserveTrackOverrides = true,
                fallbackHttpUrl = savedFallbackUrl,
            )
        }
        return true
    }

    private fun scheduleBlackScreenWatchdog(slot: ManagedSlot) {
        SlotWatchdogController.scheduleBlackScreenWatchdog(
            mainHandler = mainHandler,
            slot = slot,
            isPoolReleased = { poolReleased },
            isSlotCurrent = { idx, s -> slots[idx] === s },
            isBackgroundAudioOnly = { isBackgroundAudioOnly },
            isTunnelingAlreadyFailed = { slotTunnelingFailed[it] == true },
            isHdrFallbackAttempted = { slotHdrFallbackAttempted[it] == true },
            onDisableTunnelingAndRetry = { s ->
                slotTunnelingFailed[s.slotIndex] = true
                renegotiateSlotInPlaceForAudioChange(s.slotIndex, s.lastEngineConfig)
            },
            onHdrFallbackAndRetry = { s ->
                slotHdrFallbackAttempted[s.slotIndex] = true
                slotHdrForceMode[s.slotIndex] = DoviProfile7Mode.FORCE_HDR10
                slotStripHdr10Plus[s.slotIndex] = true
                renegotiateSlotInPlaceForAudioChange(
                    s.slotIndex,
                    s.lastEngineConfig.copy(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10),
                )
            },
            onDecoderFailureForMpv = { s, ex ->
                s.renderedChannel.value = null
                s.audioConfirmed = false
                s.player.volume = 0f
                notifySlotError(s.slotIndex, PlaybackErrorCode.UNAVAILABLE, ex.localizedMessage)
                onPlayerError?.invoke(s.slotIndex, ex, false)
            },
        )
    }

    private fun cancelBlackScreenWatchdog(slot: ManagedSlot) {
        SlotWatchdogController.cancelBlackScreenWatchdog(mainHandler, slot)
    }

    private fun cancelFrameWatchdog(slot: ManagedSlot) {
        SlotWatchdogController.cancelFrameWatchdog(mainHandler, slot)
    }

    private fun newVideoOutputGuard(isMultiView: Boolean): VideoOutputGuard =
        VideoOutputGuard(
            stallTimeoutMs = if (isMultiView) MULTI_VIEW_STALL_TIMEOUT_MS else VideoOutputGuard.DEFAULT_STALL_TIMEOUT_MS,
        )

    private fun watchVideoOutput(slot: ManagedSlot) {
        SlotWatchdogController.watchVideoOutput(
            context = context,
            mainHandler = mainHandler,
            slot = slot,
            isPoolReleased = { poolReleased },
            isSlotCurrent = { idx, s -> slots[idx] === s },
            isBackgroundAudioOnly = { isBackgroundAudioOnly },
            onVideoStall = { idx, channelId ->
                if (slots[idx]?.currentFormat == StreamFormat.HLS) {
                    slots[idx]?.hlsDiscontinuityStallSeen = true
                }
                onVideoStall?.invoke(idx, channelId)
            },
            onEscalateTileToSoftwareDecoder = { wedgedSlot ->
                escalateMultiViewTileToSoftwareDecoder(wedgedSlot)
            },
            onStopStreamPreserveItems = { s -> stopStream(s, clearItems = false) },
            onStreamUnavailable = { idx, code, msg ->
                notifySlotError(idx, code, msg)
                onStreamUnavailableCode?.invoke(idx, code, msg)
            },
        )
    }

    private fun escalateMultiViewTileToSoftwareDecoder(slot: ManagedSlot): Boolean {
        if (!slot.isMultiViewMode || slot.requestedVideoDecoderMode == VideoDecoderMode.SOFTWARE) return false
        if (slots[slot.slotIndex] !== slot || slot.released || poolReleased) return false
        return rebuildAndReplay(
            slot = slot,
            updatedConfig = slot.lastEngineConfig.copy(videoDecoderMode = VideoDecoderMode.SOFTWARE),
        )
    }

    private fun buildAudioSettingKey(config: PlayerEngineConfig): String = buildString {
        append(config.audioOutputMode.name).append('|')
        append(config.forceTrueHdPassthrough).append('|')
        append(config.plexAudioPassthroughCodecs.sortedBy { it.ordinal }.joinToString(",") { it.name })
    }

    private fun computeAudioPipelineSignature(
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        config: PlayerEngineConfig,
        btActive: Boolean,
        bitstreamForceFailed: Boolean,
    ): String {
        val tvDevice = isTvDevice(context)
        val skipDownmixForSpatializer = !isMultiView &&
            config.stereoDownmix &&
            DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, tvDevice)
        val plan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = config,
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
            bitstreamForceFailed = bitstreamForceFailed,
            bluetoothAudioActive = btActive,
            skipDownmixForSpatializer = skipDownmixForSpatializer,
        )
        return buildString {
            append(buildAudioSettingKey(config)).append('|')
            append(plan.poolDownmix).append('|')
            append(plan.skipDownmixForSpatializer).append('|')
            append(plan.effectiveExtAudio).append('|')
            append(plan.loudnessProcessorInstalled).append('|')
            append(plan.bitstreamPassthroughActive).append('|')
            append(bitstreamForceFailed).append('|')
            append(btActive).append('|')
            append(latestAudioCapabilitiesSig)
        }
    }

    fun applyLiveSettings(
        slotIndex: Int,
        config: PlayerEngineConfig,
        aspectMode: VideoAspectMode? = null,
    ) {
        updateAudioSyncOffsetMs(config.audioSyncOffsetMs)
        updateBroadcastLoudnessMode(config.broadcastLoudnessMode)
        slotAudioGainPercentMap.getOrPut(slotIndex) { AtomicInteger(PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) }
            .set(config.clampedAudioGainPercent)
        val slot = slots[slotIndex] ?: return
        if (aspectMode != null) {
            slot.lastAspectMode = aspectMode
        }
        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
        latestBluetoothAudioActive = btActive
        val audioSettingKey = buildAudioSettingKey(config)
        if (slotLastAudioSignature[slotIndex] != audioSettingKey) {
            slotLastAudioSignature[slotIndex] = audioSettingKey
            slotBitstreamForceFailed.remove(slotIndex)
        }
        val bitstreamForceFailed = slotBitstreamForceFailed[slotIndex] == true

        // PL-P1-00b: Live videoDecoderMode toggle triggers rebuildAndReplay immediately across
        // single-view AND all active Multi-View tiles.
        val videoDecoderChanged = config.videoDecoderMode != slot.lastEngineConfig.videoDecoderMode
        if (videoDecoderChanged) {
            if (slot.isMultiViewMode) {
                for (mvSlot in slots.values.toList()) {
                    if (mvSlot.released || !mvSlot.isMultiViewMode) continue
                    val targetCfg = mvSlot.lastEngineConfig.copy(
                        videoDecoderMode = config.videoDecoderMode,
                        audioOutputMode = config.audioOutputMode,
                        stereoDownmix = config.stereoDownmix,
                        broadcastLoudnessMode = config.broadcastLoudnessMode,
                        audioSyncOffsetMs = config.audioSyncOffsetMs,
                    )
                    if (mvSlot.lastPlaybackRequest != null) {
                        rebuildAndReplay(slot = mvSlot, updatedConfig = targetCfg)
                    } else {
                        mvSlot.lastEngineConfig = targetCfg
                    }
                }
                return
            } else if (slot.lastPlaybackRequest != null) {
                rebuildAndReplay(slot = slot, updatedConfig = config)
                return
            }
        }

        val newAudioSig = computeAudioPipelineSignature(
            isMultiView = slot.isMultiViewMode,
            preferExtensionAudio = slot.preferExtensionAudio,
            config = config,
            btActive = btActive,
            bitstreamForceFailed = bitstreamForceFailed,
        )
        // PL-P1-12: Renegotiate audio settings live on BOTH single-view and Multi-View slots.
        if (newAudioSig != slot.audioPipelineSignature) {
            slot.audioPipelineSignature = newAudioSig
            if (slot.lastPlaybackRequest != null) {
                renegotiateSlotInPlaceForAudioChange(slotIndex, config)
                return
            }
        }
        slot.doviProfile7Mode = slotHdrForceMode[slotIndex] ?: config.doviProfile7Mode
        slot.stripHdr10PlusSei = slotStripHdr10Plus[slotIndex] == true
        slot.pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent
        if (slotIndex == 0) {
            NativeSubtitleCueBridge.updateSlot0HdrState(
                pool = this,
                hdrFormat = detectHdrFormat(slot.player.videoFormat),
                brightnessPercent = slot.pgsHdrBrightnessPercent,
            )
        }
        slot.lastEngineConfig = config
        val tunnelingAllowed = slotTunnelingFailed[slotIndex] != true &&
            shouldEnableTunneling(
                config = config,
                isMultiView = slot.isMultiViewMode,
                isLiveContent = slot.isLiveStream,
                isTvDevice = isTvDevice(context),
                bluetoothAudioActive = btActive,
            )
        slot.tunnelingActive = tunnelingAllowed
        val offloadPrefs = buildAudioOffloadPreferences(
            isBackgroundAudioOnly = isBackgroundAudioOnly,
            isMultiView = slot.isMultiViewMode,
            config = config,
            bitstreamPassthroughActive = slot.bitstreamPassthroughActive,
        )
        val stepDownTier = slot.currentResolutionTier
        val paramsBuilder = slot.trackSelector.buildUponParameters()
            .setTunnelingEnabled(tunnelingAllowed)
            .setAudioOffloadPreferences(offloadPrefs)
            .setForceHighestSupportedBitrate(
                stepDownTier == null && config.abrPolicy == AbrPolicy.FORCE_MAX && !slot.isMultiViewMode,
            )
        if (stepDownTier != null) {
            paramsBuilder
                .setMaxVideoSize(stepDownTier.maxWidth, stepDownTier.maxHeight)
                .setMaxVideoFrameRate(stepDownTier.maxFps)
                .setExceedVideoConstraintsIfNecessary(true)
        }
        slot.trackSelector.parameters = paramsBuilder.build()
        val slotAttrs = buildSlotAudioAttributes(
            passthroughActive = slot.bitstreamPassthroughActive,
            stereoDownmix = !slot.isMultiViewMode && config.stereoDownmix && !slot.activeSpatializerSkipDownmix,
        )
        slot.player.setAudioAttributes(slotAttrs, !slot.isMultiViewMode || slotIndex == focusedAudioSlot)
        slot.audioGainPercent = config.clampedAudioGainPercent
        applyLoudnessEnhancerForSlot(slot, slot.player.audioSessionId)
        if (aspectMode != null) {
            slot.player.videoScalingMode = if (aspectMode == VideoAspectMode.FILL) {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            } else {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            }
        }
        slot.player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
    }

    fun getOrCreateSlot(
        slotIndex: Int,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean = false,
        enableMediaSession: Boolean = !isMultiView && slotIndex == 0,
        config: PlayerEngineConfig = PlayerEngineConfig(),
        isLiveContent: Boolean = true,
    ): ManagedSlot {
        synchronized(lifecycleLock) {
            slotLifecycleCoordinator.beginOpen(slotIndex)
        }
        ensureAudioCapabilitiesReceiver()
        updateAudioSyncOffsetMs(config.audioSyncOffsetMs)
        updateBroadcastLoudnessMode(config.broadcastLoudnessMode)
        val gainAtom = slotAudioGainPercentMap.getOrPut(slotIndex) {
            AtomicInteger(config.clampedAudioGainPercent)
        }
        gainAtom.set(config.clampedAudioGainPercent)

        val audioSettingKey = buildAudioSettingKey(config)
        if (slotLastAudioSignature[slotIndex] != audioSettingKey) {
            slotLastAudioSignature[slotIndex] = audioSettingKey
            slotBitstreamForceFailed.remove(slotIndex)
        }

        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
        latestBluetoothAudioActive = btActive
        val bitstreamForceFailed = slotBitstreamForceFailed[slotIndex] == true
        val tunnelingFailed = slotTunnelingFailed[slotIndex] == true
        val tvDevice = isTvDevice(context)
        val skipDownmixForSpatializer = !isMultiView &&
            config.stereoDownmix &&
            DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, tvDevice)
        val routingPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = config,
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
            bitstreamForceFailed = bitstreamForceFailed,
            bluetoothAudioActive = btActive,
            skipDownmixForSpatializer = skipDownmixForSpatializer,
        )
        val effectiveTunneling = !tunnelingFailed && shouldEnableTunneling(
            config = config,
            isMultiView = isMultiView,
            isLiveContent = isLiveContent,
            isTvDevice = tvDevice,
            bluetoothAudioActive = btActive,
        )
        val effectiveLiveTimeshiftSec = if (!isMultiView && isLiveContent) {
            com.dialbird.app.data.config.LiveTimeshiftPolicy.clamp(config.liveTimeshiftSec)
        } else {
            0
        }
        val effectiveLiveBackBufferMs = if (!isMultiView && isLiveContent) {
            maxOf(
                config.liveBackBufferMs.coerceIn(0, MAX_LIVE_BACK_BUFFER_MS),
                if (effectiveLiveTimeshiftSec > 0) minOf(effectiveLiveTimeshiftSec * 1000, MAX_LIVE_BACK_BUFFER_MS) else 0,
            )
        } else {
            0
        }
        val effectiveDoviMode = slotHdrForceMode[slotIndex] ?: config.doviProfile7Mode
        val stripHdr10Plus = slotStripHdr10Plus[slotIndex] == true
        val useLibass = !isMultiView && slotIndex == 0 && config.useLibassForAss
        val bufferPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = isMultiView,
            multiViewTileCount = config.multiViewTileCount,
            isLiveContent = isLiveContent,
            liveBufferProfile = config.liveBufferProfile,
            effectiveLiveBackBufferMs = effectiveLiveBackBufferMs,
            forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context),
            backCapBytes = DeviceProfile.media3BackBufferCapBytes(context),
            totalMemBytes = DynamicAdaptiveLoadControl.queryDeviceTotalMemBytes(context),
        )

        // P0-08 / V-NEW-3: multiViewTileCount is EXCLUDED from structuralSignature so 1+3 -> PiP
        // (4 -> 2 tiles) never tears down and recreates ExoPlayer; LoadControl updates in place!
        val structuralSignature = computeSlotStructuralSignature(
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            effectiveExtAudio = routingPlan.effectiveExtAudio,
            enableMediaSession = enableMediaSession,
            config = config,
            poolDownmix = routingPlan.poolDownmix,
            skipDownmixForSpatializer = routingPlan.skipDownmixForSpatializer,
            forceLocalPcmForDsp = routingPlan.forceLocalPcmForDsp,
            btActive = btActive,
            bitstreamForceFailed = bitstreamForceFailed,
            effectiveDoviMode = effectiveDoviMode,
            stripHdr10Plus = stripHdr10Plus,
            useLibass = useLibass,
            effectiveTunneling = effectiveTunneling,
            latestAudioCapabilitiesSig = latestAudioCapabilitiesSig,
            backBufferDurationUs = bufferPolicy.backBufferDurationUs,
            retainBackBufferFromKeyframe = bufferPolicy.retainBackBufferFromKeyframe,
        )

        var prevChannelId = ""
        var prevStreamUrl = ""
        var prevPrepGen = 0L
        var prevFormatFlip = false
        var prevAudioExtRetry = false
        var prevCodecRetry = false
        var prevBackupDns = false
        var prevJellyfinTranscodeFallback = false
        var previousVideoGuard: VideoOutputGuard? = null
        var previousAudioRecovery: AudioStallRecovery? = null
        val audioPipelineSignature = computeAudioPipelineSignature(
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            config = config,
            btActive = btActive,
            bitstreamForceFailed = bitstreamForceFailed,
        )
        slots[slotIndex]?.let { existing ->
            if (existing.configSignature == structuralSignature) {
                existing.audioPipelineSignature = audioPipelineSignature
                existing.loadControl.updatePolicy(bufferPolicy)
                existing.liveSpeedControl.updateProfile(config.liveBufferProfile)
                existing.liveSpeedControl.updateAllowTimeStretch(routingPlan.allowTimeStretch)
                existing.liveTimeshiftSec = effectiveLiveTimeshiftSec
                existing.doviProfile7Mode = effectiveDoviMode
                existing.stripHdr10PlusSei = stripHdr10Plus
                existing.pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent
                existing.bitstreamPassthroughActive = routingPlan.bitstreamPassthroughActive
                existing.bitstreamForceFailed = bitstreamForceFailed
                existing.tunnelingActive = effectiveTunneling
                existing.activeSpatializerSkipDownmix = routingPlan.skipDownmixForSpatializer
                existing.lastEngineConfig = config
                existing.lastEnableMediaSession = enableMediaSession
                applyLiveSettings(slotIndex, config)
                return existing
            }
            prevChannelId = existing.currentChannelId
            prevStreamUrl = existing.currentStreamUrl
            prevPrepGen = existing.prepGen
            prevFormatFlip = existing.formatFlipAttempted
            prevAudioExtRetry = existing.audioExtensionRetryAttempted
            prevCodecRetry = existing.codecRetryAttempted
            prevBackupDns = existing.backupDnsAttempted
            prevJellyfinTranscodeFallback = existing.jellyfinTranscodeFallbackAttempted
            previousVideoGuard = existing.videoOutputGuard
            previousAudioRecovery = existing.audioStallRecovery
            releaseSlotOnMain(slotIndex, staggerReleaseDelayMs = 0L)
        }

        val loadControl = DynamicAdaptiveLoadControl(bufferPolicy)
        val liveSpeedControl = DynamicLivePlaybackSpeedControl(
            initialProfile = config.liveBufferProfile,
            initialAllowTimeStretch = routingPlan.allowTimeStretch,
        )
        val assHandler = if (useLibass) AssOverlayController.createOverlayAssHandler() else null
        var createdLoudnessProcessor: BroadcastLoudnessAudioProcessor? = null
        var createdAudioSink: AudioSink? = null
        val stallDetector = AudioTrackStallDetector()
        val trackedAudio = AtomicReference<AudioTrack?>()

        val renderersFactory = buildRenderersFactory(
            config = config,
            isMultiView = isMultiView,
            routingPlan = routingPlan,
            bitstreamForceFailed = bitstreamForceFailed,
            bluetoothAudioActive = btActive,
            gainPercentProvider = { gainAtom.get() },
            enableLowLatencyProvider = {
                val cur = slots[slotIndex]
                cur != null && cur.isLiveStream && !cur.isMultiViewMode &&
                    cur.lastEngineConfig.liveBufferProfile == LiveBufferProfile.FAST_ZAP
            },
            stallDetector = stallDetector,
            trackedAudioTrackRef = trackedAudio,
            onLoudnessProcessorCreated = { createdLoudnessProcessor = it },
            onAudioSinkCreated = { createdAudioSink = it },
            onAudioTrackStallRecover = { stalledTrack, generation ->
                val cur = slots[slotIndex]
                if (cur != null && !poolReleased && !cur.released && cur.trackedAudio === trackedAudio &&
                    cur.lastPlaybackRequest != null && cur.player.playWhenReady && cur.player.playerError == null &&
                    cur.audioStallRecovery.tryClaim(stalledTrack, generation, trackedAudio.get(), cur.prepGen)
                ) {
                    val activeAudioMime = cur.player.audioFormat?.sampleMimeType
                    val isEncodedAudio = activeAudioMime != null && !activeAudioMime.equals(MimeTypes.AUDIO_RAW, ignoreCase = true)
                    if ((cur.bitstreamPassthroughActive || isEncodedAudio) && !cur.bitstreamForceFailed) {
                        slotBitstreamForceFailed[slotIndex] = true
                        cur.bitstreamForceFailed = true
                    }
                    renegotiateSlotInPlaceForAudioChange(slotIndex, cur.lastEngineConfig)
                }
            },
            assHandler = assHandler,
            slotIndex = slotIndex,
        )

        val displayMax = queryPrimaryDisplayMaxSizeAndFps(context)
        val offloadPrefs = buildAudioOffloadPreferences(
            isBackgroundAudioOnly = isBackgroundAudioOnly,
            isMultiView = isMultiView,
            config = config,
            bitstreamPassthroughActive = routingPlan.bitstreamPassthroughActive,
        )
        val trackSelector = DefaultTrackSelector(context, DialbirdMediaSourceFactory.DialbirdAdaptiveTrackSelectionFactory()).apply {
            parameters = buildUponParameters()
                .clearViewportSizeConstraints()
                .clearVideoSizeConstraints()
                .apply {
                    setTunnelingEnabled(effectiveTunneling)
                    setAudioOffloadPreferences(offloadPrefs)
                    if (isMultiView) {
                        setMaxVideoSize(1920, 1080)
                        setMaxVideoFrameRate(60)
                        setExceedVideoConstraintsIfNecessary(true)
                        setForceHighestSupportedBitrate(false)
                    } else {
                        setMaxVideoSize(displayMax.first, displayMax.second)
                        setMaxVideoFrameRate(displayMax.third)
                        setExceedVideoConstraintsIfNecessary(true)
                        setForceHighestSupportedBitrate(config.abrPolicy == AbrPolicy.FORCE_MAX)
                    }
                }
                .build()
        }

        val slotAudioAttrs = buildSlotAudioAttributes(
            passthroughActive = routingPlan.bitstreamPassthroughActive,
            stereoDownmix = routingPlan.poolDownmix,
        )

        val player = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setLivePlaybackSpeedControl(liveSpeedControl)
            .setAudioAttributes(slotAudioAttrs, !isMultiView || slotIndex == focusedAudioSlot)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setUsePlatformDiagnostics(false)
            .setHandleAudioBecomingNoisy(true)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .build()

        if (assHandler != null) {
            runCatching { assHandler.init(player) }
            boundAssOverlayController?.bindAssHandler(assHandler)
        }

        val mediaSession = if (enableMediaSession) {
            DialbirdMediaSessionAdapter.createSlotMediaSession(
                context = context,
                player = player,
                slotIndex = slotIndex,
                mainHandler = mainHandler,
                isCurrentSessionPlayer = { sp -> slots[slotIndex]?.mediaSession?.player === sp },
                externalPlaybackCommandProvider = { onExternalPlaybackCommand },
                externalStopCommandProvider = { onExternalStopCommand },
            )
        } else {
            null
        }

        val managed = ManagedSlot(
            slotIndex = slotIndex,
            player = player,
            trackSelector = trackSelector,
            loadControl = loadControl,
            liveSpeedControl = liveSpeedControl,
            isMultiViewMode = isMultiView,
            preferExtensionAudio = routingPlan.effectiveExtAudio,
            requestedVideoDecoderMode = config.videoDecoderMode,
            configSignature = structuralSignature,
            liveTimeshiftSec = effectiveLiveTimeshiftSec,
            mediaSession = mediaSession,
            prepGen = prevPrepGen,
            currentChannelId = prevChannelId,
            currentStreamUrl = prevStreamUrl,
            formatFlipAttempted = prevFormatFlip,
            audioExtensionRetryAttempted = prevAudioExtRetry,
            codecRetryAttempted = prevCodecRetry,
            backupDnsAttempted = prevBackupDns,
            jellyfinTranscodeFallbackAttempted = prevJellyfinTranscodeFallback,
            audioGainPercent = config.clampedAudioGainPercent,
            doviProfile7Mode = effectiveDoviMode,
            pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent,
            bitstreamPassthroughActive = routingPlan.bitstreamPassthroughActive,
            bitstreamForceFailed = bitstreamForceFailed,
            tunnelingActive = effectiveTunneling,
            stripHdr10PlusSei = stripHdr10Plus,
            audioPipelineSignature = audioPipelineSignature,
        ).apply {
            lastEngineConfig = config
            lastEnableMediaSession = enableMediaSession
            isPrimaryOrFocusedMultiViewTile = !isMultiView || slotIndex == focusedAudioSlot
            previousVideoGuard?.let { videoOutputGuard = it }
            previousAudioRecovery?.let { audioStallRecovery = it }
            loudnessProcessor = createdLoudnessProcessor
            lastAudioSinkRef = createdAudioSink
            this.trackedAudio = trackedAudio
            this.assHandler = assHandler
            this.activeSpatializerSkipDownmix = routingPlan.skipDownmixForSpatializer
        }

        attachSlotListeners(slotIndex, managed, player)

        // PL-P1-12: Mute unfocused Multi-View tiles via volume = 0f & handleAudioFocus = false
        // without disabling C.TRACK_TYPE_AUDIO (avoiding AudioTrack/DefaultMediaClock teardown on focus swap).
        if (isMultiView && slotIndex != focusedAudioSlot) {
            player.volume = 0f
        }
        slots[slotIndex] = managed
        if (mediaSession != null && slotIndex == 0 && !isMultiView) {
            runCatching { BackgroundSessionRegistry.publish(mediaSession) }
        }
        onPoolChanged?.invoke()
        return managed
    }

    private fun attachSlotListeners(
        slotIndex: Int,
        managed: ManagedSlot,
        player: ExoPlayer,
    ) {
        fun matchesGeneration(event: AnalyticsListener.EventTime): Boolean {
            if (slots[slotIndex] !== managed || event.windowIndex !in 0 until event.timeline.windowCount) return false
            val item = event.timeline.getWindow(event.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem
            return item.mediaId == managed.currentChannelId && item.localConfiguration?.tag == managed.prepGen &&
                player.currentMediaItem?.localConfiguration?.tag == managed.prepGen && player.playerError == null
        }

        fun allowAudio() {
            managed.audioConfirmed = true
            player.volume = if (focusedAudioSlot == slotIndex) 1f else 0f
            applyLoudnessEnhancerForSlot(managed, player.audioSessionId)
        }

        fun maybeRouteIncompatibleFormatToMpv(tracks: Tracks): Boolean {
            if (slotIndex != 0 || managed.isMultiViewMode || managed.mpvRouteNotificationSent) return false
            val req = managed.lastPlaybackRequest ?: return false
            val drm = req.drmConfig
            if (drm != null && drm.scheme != DrmScheme.NONE) return false
            val pref = if (req.preferredEngine != PlaybackEnginePreference.AUTO) {
                req.preferredEngine
            } else {
                managed.lastEngineConfig.playbackEnginePreference
            }
            if (pref != PlaybackEnginePreference.AUTO) return false
            val caps = DeviceMediaCapabilities.get(context)
            val supportsHi10p = DeviceMediaCapabilities.supportsH264Hi10pHardware(context)
            val hasMtkVc1Quirk = DeviceMediaCapabilities.hasMediaTekVc1Quirk(context)
            val hasSelectedVideo = tracks.groups.any { g ->
                g.type == C.TRACK_TYPE_VIDEO && (0 until g.length).any { idx -> g.isTrackSelected(idx) }
            }
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_VIDEO) continue
                for (i in 0 until group.length) {
                    if (hasSelectedVideo && !group.isTrackSelected(i)) continue
                    val fmt = group.getTrackFormat(i)
                    val reason = shouldRouteFormatToLibMpv(
                        format = fmt,
                        streamUrl = managed.currentStreamUrl,
                        isLive = managed.isLiveStream,
                        capabilities = caps,
                        supportsH264Hi10pHardware = supportsHi10p,
                        hasMediaTekVc1Quirk = hasMtkVc1Quirk,
                    )
                    if (reason != null) {
                        managed.mpvRouteNotificationSent = true
                        val ex = ExoPlaybackException.createForRenderer(
                            IllegalStateException("Routing stream to libmpv: $reason"),
                            "MediaCodecVideoRenderer",
                            0,
                            fmt,
                            C.FORMAT_UNSUPPORTED_SUBTYPE,
                            false,
                            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                        )
                        stopStream(managed)
                        notifySlotError(slotIndex, PlaybackErrorCode.UNAVAILABLE, ex.localizedMessage)
                        onPlayerError?.invoke(slotIndex, ex, false)
                        return true
                    }
                }
            }
            return false
        }

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
            ) {
                if (!matchesGeneration(eventTime)) return
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && loadEventInfo.bytesLoaded > 0L) {
                    val durMs = mediaLoadData.mediaEndTimeMs - mediaLoadData.mediaStartTimeMs
                    if (durMs in 100L..120_000L) {
                        managed.bitrateEstimator.onMediaSegmentLoaded(loadEventInfo.bytesLoaded, durMs)
                    }
                }
            }

            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                if (!matchesGeneration(eventTime)) return
                managed.audioUnderrunCount++
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                if (!matchesGeneration(eventTime)) return
                val fps = managed.videoFpsFloat.takeIf { it > 0f } ?: (player.videoFormat?.frameRate ?: 0f)
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (managed.hfrDropBurstDetector.recordDrops(nowMs, droppedFrames, fps)) {
                    managed.hfrDropBurstCount++
                    if (managed.isMultiViewMode) {
                        // P0-09: Guard TrackSelector mutation idempotently (`maxVideoFrameRate > 30`)
                        // and NEVER invoke notifySlotUpdated() on drop bursts (avoiding 6s thermal IPC + Compose storm).
                        val curParams = managed.trackSelector.parameters
                        if (curParams.maxVideoFrameRate > 30) {
                            managed.trackSelector.parameters = curParams.buildUpon()
                                .setMaxVideoFrameRate(30)
                                .setExceedVideoConstraintsIfNecessary(true)
                                .build()
                        }
                        if (!managed.isPrimaryOrFocusedMultiViewTile) {
                            managed.dropBurstForceDecimation = true
                        }
                    } else if (managed.tunnelingActive && slotTunnelingFailed[slotIndex] != true) {
                        slotTunnelingFailed[slotIndex] = true
                        renegotiateSlotInPlaceForAudioChange(slotIndex, managed.lastEngineConfig)
                    } else {
                        val curParams = managed.trackSelector.parameters
                        if (curParams.maxVideoFrameRate > 30) {
                            managed.trackSelector.parameters = curParams.buildUpon()
                                .setMaxVideoFrameRate(30)
                                .setExceedVideoConstraintsIfNecessary(true)
                                .build()
                        }
                    }
                }
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (slots[slotIndex] !== managed) return
                managed.activeVideoDecoderName = decoderName
                // PL-P1-00b: Surface explicit diagnostic warning when SOFTWARE mode falls back to HW.
                if (managed.requestedVideoDecoderMode == VideoDecoderMode.SOFTWARE &&
                    !isSoftwareCodec(decoderName, false)
                ) {
                    runCatching {
                        android.util.Log.w(
                            "IptvPlayerPool",
                            "VideoDecoderMode.SOFTWARE requested on slot=$slotIndex but Media3 fell back to hardware decoder '$decoderName'",
                        )
                    }
                }
                notifySlotUpdated(slotIndex)
            }

            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (!matchesGeneration(eventTime)) return
                cancelBlackScreenWatchdog(managed)
                managed.firstFrameRendered = true
                managed.renderedSurface = output as? android.view.Surface
                managed.tileOutput.onFrame()
                managed.videoOutputGuard.suspendObservation()
                watchVideoOutput(managed)
                managed.renderedChannel.value = managed.currentChannelId
                allowAudio()
                player.setSeekParameters(if (managed.isLiveStream) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
                if (managed.currentStreamUrl.isNotBlank()) onFirstVideoFrame?.invoke(slotIndex, managed.currentStreamUrl)
                notifySlotUpdated(slotIndex)
            }

            override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
                if (!matchesGeneration(eventTime)) return
                if (state == Player.STATE_READY) {
                    managed.hasReachedReady = true
                    val tracks = player.currentTracks
                    if (maybeRouteIncompatibleFormatToMpv(tracks)) {
                        return
                    }
                    val hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
                    val videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                    if (tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) && (!hasVideo || (slotIndex == 0 && isBackgroundAudioOnly))) {
                        allowAudio()
                    } else if (hasVideo && !videoSelected && !managed.firstFrameRendered) {
                        val msg = AppLocaleContext.wrap(context).getString(R.string.err_unsupported_video_track)
                        stopStream(managed)
                        notifySlotError(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                        onStreamUnavailableCode?.invoke(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    } else if (hasVideo && videoSelected && !managed.firstFrameRendered && player.playWhenReady) {
                        scheduleBlackScreenWatchdog(managed)
                    }
                } else if (state == Player.STATE_BUFFERING && managed.hasReachedReady && player.playWhenReady) {
                    managed.rebufferCount++
                }
            }
        })

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (slots[slotIndex] !== managed) return
                if (isPlaying) watchVideoOutput(managed) else cancelFrameWatchdog(managed)
                checkStation(managed)
            }

            override fun onSurfaceSizeChanged(width: Int, height: Int) {
                if (slots[slotIndex] !== managed) return
                val rearm = managed.isMultiViewMode && managed.tileOutput.onSizeChanged(
                    width, height, managed.firstFrameRendered, managed.videoOutputGuard,
                )
                if (width == 0 || height == 0) {
                    cancelFrameWatchdog(managed)
                    if (managed.isMultiViewMode) managed.renderedSurface = null
                } else if (rearm || managed.firstFrameRendered) {
                    watchVideoOutput(managed)
                }
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                    )
                ) {
                    onPlaybackActivityChanged?.invoke()
                }
                if (slots[slotIndex] === managed && events.containsAny(
                        Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                    )
                ) {
                    onSeekableChanged?.invoke(slotIndex, player.isCurrentMediaItemSeekable)
                    notifySlotUpdated(slotIndex)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (slots[slotIndex] !== managed) return
                if (!managed.isLiveStream && oldPosition.positionMs > 0L) {
                    managed.lastPositionMs = oldPosition.positionMs
                }
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    managed.audioTrackStallDetector.reset()
                    managed.videoOutputGuard.suspendObservation()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (slots[slotIndex] !== managed) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    managed.videoWidth = videoSize.width
                    managed.videoHeight = videoSize.height
                    val par = videoSize.pixelWidthHeightRatio.takeIf { it > 0.1f } ?: 1f
                    val dar = ((videoSize.width * par) / videoSize.height.toFloat()).coerceIn(0.4f, 3.2f)
                    managed.displayAspectRatio = dar
                    managed.displayAspectRatioState.floatValue = dar
                    val fmtFpsExact = snapStandardRefreshRate(player.videoFormat?.frameRate ?: 0f)
                    if (fmtFpsExact > 0f) {
                        managed.videoFpsFloat = fmtFpsExact
                        managed.videoFps = fmtFpsExact.roundToInt()
                    }
                    onVideoFormatChanged?.invoke(
                        slotIndex,
                        managed.videoWidth,
                        managed.videoHeight,
                        managed.videoFps,
                        managed.videoFpsFloat,
                        managed.displayAspectRatio,
                    )
                    if (slotIndex == 0) {
                        NativeSubtitleCueBridge.updateSlot0HdrState(
                            pool = this@IptvPlayerPool,
                            hdrFormat = detectHdrFormat(player.videoFormat),
                            brightnessPercent = managed.pgsHdrBrightnessPercent,
                        )
                    }
                    notifySlotUpdated(slotIndex)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (slots[slotIndex] !== managed) return
                managed.bitrateEstimator.setPaused(!playWhenReady)
                managed.pausedSinceElapsedMs = if (playWhenReady) 0L else android.os.SystemClock.elapsedRealtime()
                if (!playWhenReady) {
                    cancelBlackScreenWatchdog(managed)
                } else if (player.playbackState == Player.STATE_READY && !managed.firstFrameRendered) {
                    scheduleBlackScreenWatchdog(managed)
                }
                onPlayWhenReadyChanged?.invoke(slotIndex, playWhenReady)
                notifySlotUpdated(slotIndex)
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (slots[slotIndex] !== managed) return
                if (maybeRouteIncompatibleFormatToMpv(tracks) || slots[slotIndex] !== managed || managed.released) return
                checkStation(managed)
                onTracksChanged?.invoke(slotIndex)
                notifySlotUpdated(slotIndex)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (slots[slotIndex] !== managed) return
                if (!managed.isLiveStream) {
                    val pos = player.currentPosition
                    if (pos > 0L) {
                        managed.lastPositionMs = pos
                    }
                }
                onPlaybackStateChanged?.invoke(slotIndex, playbackState)
                notifySlotUpdated(slotIndex)
                if (playbackState == Player.STATE_ENDED) {
                    cancelBlackScreenWatchdog(managed)
                    // RC-05: If non-live VOD ends at position ~0 without rendering a single frame
                    // (e.g. end-indexed MP4 on a server ignoring Range requests), surface an actionable error.
                    if (!managed.isLiveStream &&
                        !managed.firstFrameRendered &&
                        !managed.isMultiViewMode &&
                        managed.currentChannelId.isNotBlank() &&
                        player.currentPosition <= 1_000L
                    ) {
                        val msg = "Playback could not start — the server may not support seeking this video. Try Retry or Download for offline playback."
                        notifySlotError(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                        onStreamUnavailableCode?.invoke(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    } else {
                        onStreamEnded?.invoke(slotIndex)
                    }
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                if (slots[slotIndex] !== managed) return
                val nativeCues = cueGroup.cues
                if (slotIndex == 0) {
                    _slot0NativeCues.value = nativeCues
                    NativeSubtitleCueBridge.updateSlot0Cues(
                        pool = this@IptvPlayerPool,
                        cues = nativeCues,
                        hdrFormat = detectHdrFormat(player.videoFormat),
                        brightnessPercent = managed.pgsHdrBrightnessPercent,
                    )
                }
                onCuesChanged?.invoke(slotIndex, nativeCues)
                slotEventObservers.forEach { it.onSlotCuesChanged(slotIndex, nativeCues) }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (slots[slotIndex] !== managed) return
                val currentTag = player.currentMediaItem?.localConfiguration?.tag
                if (currentTag != null && currentTag != managed.prepGen) return
                cancelBlackScreenWatchdog(managed)
                if (managed.currentFormat == StreamFormat.HLS) {
                    managed.hlsDiscontinuityStallSeen = true
                }
                val fallbackUrl = managed.fallbackHttpUrl
                if (PlexSmbUri.isAnySmbUri(managed.currentStreamUrl) &&
                    !managed.smbFallbackAttempted &&
                    !fallbackUrl.isNullOrBlank() &&
                    isSmbIoError(error)
                ) {
                    val savedReq = managed.lastPlaybackRequest
                    if (savedReq != null) {
                        managed.smbFallbackAttempted = true
                        val resumePosMs = if (!managed.isLiveStream) {
                            val curPos = player.currentPosition.coerceAtLeast(0L)
                            if (curPos > 0L) curPos else managed.lastStartPositionMs
                        } else {
                            C.TIME_UNSET
                        }
                        val wasPlayWhenReady = player.playWhenReady
                        val channelId = managed.currentChannelId
                        val forcedFmt = managed.lastForcedFormat
                        val isLive = managed.isLiveStream
                        val isVodReplay = managed.lastIsVodReplay
                        val subs = managed.lastSubtitleConfigurations
                        val bypassCache = managed.lastBypassVodDiskCache
                        val capturedGen = managed.prepGen
                        val fallbackReq = savedReq.copy(
                            url = fallbackUrl,
                            headers = savedReq.headers - PLEX_SMB_FALLBACK_URL_HEADER,
                            resolvePortalLink = null,
                            resolvePortalLinkSuspend = null,
                        )
                        mainHandler.post {
                            if (poolReleased || managed.released) return@post
                            val currentSlot = slots[slotIndex] ?: return@post
                            if (currentSlot !== managed ||
                                currentSlot.prepGen != capturedGen ||
                                currentSlot.currentChannelId != channelId ||
                                currentSlot.lastPlaybackRequest !== savedReq
                            ) {
                                return@post
                            }
                            playStream(
                                slot = currentSlot,
                                channelId = channelId,
                                request = fallbackReq,
                                isLive = isLive,
                                forcedFormat = forcedFmt,
                                playWhenReady = wasPlayWhenReady,
                                startPositionMs = resumePosMs,
                                isVodReplay = isVodReplay,
                                subtitleConfigurations = subs,
                                subtitlesDisabled = managed.subtitlesDisabled,
                                bypassVodDiskCache = bypassCache,
                                preserveTrackOverrides = true,
                                fallbackHttpUrl = null,
                            )
                        }
                        return
                    }
                }

                if (managed.tunnelingActive &&
                    slotTunnelingFailed[slotIndex] != true &&
                    (DialbirdAudioCapabilities.isAudioSinkFailure(error) ||
                        (isDecoderFailure(error) && !isAudioDecoderError(error)))
                ) {
                    if (managed.lastPlaybackRequest != null) {
                        slotTunnelingFailed[slotIndex] = true
                        if (rebuildAndReplay(slot = managed)) return
                    }
                }

                // P0-07: Trigger LPCM fallback on AudioSink failure when bitstream passthrough or
                // encoded audio output is active.
                val activeAudioMime = player.audioFormat?.sampleMimeType
                val encodedAudioActive = activeAudioMime != null && !activeAudioMime.equals(MimeTypes.AUDIO_RAW, ignoreCase = true)
                if (DialbirdAudioCapabilities.isAudioSinkFailure(error) &&
                    (managed.bitstreamPassthroughActive || encodedAudioActive) &&
                    !managed.bitstreamForceFailed
                ) {
                    if (managed.lastPlaybackRequest != null) {
                        slotBitstreamForceFailed[slotIndex] = true
                        managed.bitstreamForceFailed = true
                        if (rebuildAndReplay(slot = managed, preferExtensionAudio = true)) return
                    }
                }

                val exoVideoRendererFormat = (error as? ExoPlaybackException)
                    ?.takeIf { MimeTypes.getTrackType(it.rendererFormat?.sampleMimeType) == C.TRACK_TYPE_VIDEO }
                    ?.rendererFormat
                val codecExhausted = isCodecResourceExhausted(error, isMultiView = managed.isMultiViewMode)
                if (codecExhausted &&
                    isMedia3PinnedForCodecStepDown(
                        slotIndex = slotIndex,
                        isMultiView = managed.isMultiViewMode,
                        request = managed.lastPlaybackRequest,
                        engineConfig = managed.lastEngineConfig,
                    )
                ) {
                    val observedHeight = maxOf(managed.videoHeight, player.videoFormat?.height ?: 0, exoVideoRendererFormat?.height ?: 0)
                    val displayMaxHeight = if (managed.isMultiViewMode) {
                        1080
                    } else {
                        queryPrimaryDisplayMaxSizeAndFps(context).second
                    }
                    val nextTier = nextResolutionStepDownTier(
                        currentTier = managed.currentResolutionTier,
                        observedHeight = observedHeight,
                        isMultiView = managed.isMultiViewMode,
                        displayMaxHeight = displayMaxHeight,
                    )
                    if (nextTier != null) {
                        managed.currentResolutionTier = nextTier
                        managed.firstFrameRendered = false
                        managed.hasReachedReady = false
                        val resumePosMs = resolveCodecStepDownResumePositionMs(
                            isLive = managed.isLiveStream,
                            currentPositionMs = player.currentPosition,
                            lastPositionMs = managed.lastPositionMs,
                            lastStartPositionMs = managed.lastStartPositionMs,
                        )
                        if (!managed.isLiveStream && resumePosMs != C.TIME_UNSET) {
                            managed.lastPositionMs = resumePosMs
                            managed.lastStartPositionMs = resumePosMs
                        }
                        val capturedPrepGen = managed.prepGen
                        val wasPlayWhenReady = player.playWhenReady
                        mainHandler.post {
                            val currentSlot = slots[slotIndex] ?: return@post
                            if (poolReleased ||
                                currentSlot.released ||
                                currentSlot !== managed ||
                                currentSlot.prepGen != capturedPrepGen
                            ) return@post
                            currentSlot.trackSelector.parameters = currentSlot.trackSelector.buildUponParameters()
                                .setMaxVideoSize(nextTier.maxWidth, nextTier.maxHeight)
                                .setMaxVideoFrameRate(nextTier.maxFps)
                                .setExceedVideoConstraintsIfNecessary(true)
                                .setForceHighestSupportedBitrate(false)
                                .build()
                            if (!currentSlot.isLiveStream && resumePosMs > 0L) {
                                currentSlot.player.seekTo(resumePosMs)
                            }
                            currentSlot.player.prepare()
                            currentSlot.player.playWhenReady = wasPlayWhenReady
                            notifySlotUpdated(slotIndex)
                        }
                        return
                    }
                }

                val curHdr = detectHdrFormat(player.videoFormat ?: exoVideoRendererFormat)
                if (isDecoderFailure(error) &&
                    !isAudioDecoderError(error) &&
                    !managed.isMultiViewMode &&
                    slotHdrFallbackAttempted[slotIndex] != true &&
                    (curHdr == "Dolby Vision" || curHdr == "HDR10+")
                ) {
                    if (managed.lastPlaybackRequest != null) {
                        slotHdrFallbackAttempted[slotIndex] = true
                        slotHdrForceMode[slotIndex] = DoviProfile7Mode.FORCE_HDR10
                        slotStripHdr10Plus[slotIndex] = true
                        val savedConfig = managed.lastEngineConfig.copy(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10)
                        if (rebuildAndReplay(slot = managed, updatedConfig = savedConfig, isMultiView = false)) return
                    }
                }

                managed.renderedChannel.value = null
                managed.audioConfirmed = false
                player.volume = 0f
                notifySlotError(slotIndex, classifyErrorCode(error, isMultiView = managed.isMultiViewMode), error.localizedMessage)
                onPlayerError?.invoke(slotIndex, error, isCodecResourceExhausted(error, isMultiView = managed.isMultiViewMode))
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                if (slots[slotIndex] !== managed) return
                applyLoudnessEnhancerForSlot(managed, audioSessionId)
            }
        })
    }

    fun resetSlotRetryFlags(slotIndex: Int) {
        slotHdrFallbackAttempted.remove(slotIndex)
        slotHdrForceMode.remove(slotIndex)
        slotStripHdr10Plus.remove(slotIndex)
        slots[slotIndex]?.let { slot ->
            slot.videoOutputGuard = newVideoOutputGuard(slot.isMultiViewMode)
            slot.audioStallRecovery = AudioStallRecovery()
            slot.tileLivenessTracker.reset()
            slot.fpsCollapseDetector.reset()
            slot.codecRetryAttempted = false
            slot.formatFlipAttempted = false
            slot.audioExtensionRetryAttempted = false
            slot.backupDnsAttempted = false
            slot.jellyfinTranscodeFallbackAttempted = false
            slot.smbFallbackAttempted = false
            slot.hlsDiscontinuityStallSeen = false
            slot.currentResolutionTier = null
            slot.doviProfile7Mode = slot.lastEngineConfig.doviProfile7Mode
            slot.stripHdr10PlusSei = false
        }
    }

    fun hasActivePlayback(): Boolean = slots.values.any { slot ->
        val player = slot.player
        player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE)
    }

    private fun trackFrameRate(slot: ManagedSlot) {
        val generation = slot.prepGen
        val channelId = slot.currentChannelId
        val appLooper = slot.player.applicationLooper
        val handler = if (appLooper == Looper.getMainLooper()) mainHandler else Handler(appLooper)
        val estimator = PresentationFrameRateEstimator()
        var lastPostedFps = 0f
        var lastFormatFps = Float.NaN
        var lastSnappedFormatFps = 0f
        val listener = VideoFrameMetadataListener { presentationUs, _, format, _ ->
            val rawFmtFps = format.frameRate
            if (rawFmtFps != lastFormatFps) {
                lastFormatFps = rawFmtFps
                lastSnappedFormatFps = snapStandardRefreshRate(rawFmtFps)
            }
            val fps = if (lastSnappedFormatFps > 0f) lastSnappedFormatFps else snapStandardRefreshRate(estimator.sample(presentationUs))
            if (fps > 0f && abs(fps - lastPostedFps) > 0.01f) {
                lastPostedFps = fps
                handler.post {
                    if (slots[slot.slotIndex] !== slot || slot.prepGen != generation || slot.currentChannelId != channelId) return@post
                    slot.videoFpsFloat = fps
                    slot.videoFps = fps.roundToInt()
                    onVideoFormatChanged?.invoke(
                        slot.slotIndex,
                        slot.videoWidth,
                        slot.videoHeight,
                        slot.videoFps,
                        fps,
                        slot.displayAspectRatio,
                    )
                }
            }
        }
        slot.frameListener = listener
        slot.player.setVideoFrameMetadataListener(listener)
    }

    fun resetTrackOverrides(slotIndex: Int) {
        val slot = slots[slotIndex] ?: return
        if (slot.isMultiViewMode) return
        slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
    }

    fun playStream(
        slot: ManagedSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        playWhenReady: Boolean = true,
        startPositionMs: Long = C.TIME_UNSET,
        isVodReplay: Boolean = false,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
        bypassVodDiskCache: Boolean = false,
        preserveTrackOverrides: Boolean = false,
        fallbackHttpUrl: String? = null,
        subtitlesDisabled: Boolean = false,
    ) {
        stopStream(slot)
        if (!preserveTrackOverrides && !slot.isMultiViewMode) {
            resetTrackOverrides(slot.slotIndex)
        }
        slot.subtitlesDisabled = subtitlesDisabled
        if (subtitlesDisabled) {
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        val effectiveFallbackHttpUrl = fallbackHttpUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: request.headers[PLEX_SMB_FALLBACK_URL_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
        val isNewChannel = channelId != slot.currentChannelId
        if (!isNewChannel && slot.isMultiViewMode) {
            slot.videoOutputGuard = newVideoOutputGuard(isMultiView = true)
            slot.audioStallRecovery = AudioStallRecovery()
        }
        if (isNewChannel) {
            slot.loadControl.clearMemoryPressure()
            slot.videoOutputGuard = newVideoOutputGuard(slot.isMultiViewMode)
            slot.audioStallRecovery = AudioStallRecovery()
            slot.tileLivenessTracker.reset()
            slot.fpsCollapseDetector.reset()
            slot.hlsDiscontinuityStallSeen = false
            slot.thermalForceDecimation = false
            slot.dropBurstForceDecimation = false
            slotHdrFallbackAttempted.remove(slot.slotIndex)
            slotHdrForceMode.remove(slot.slotIndex)
            slotStripHdr10Plus.remove(slot.slotIndex)
            slot.doviProfile7Mode = slot.lastEngineConfig.doviProfile7Mode
            slot.stripHdr10PlusSei = false
            slot.codecRetryAttempted = false
            slot.formatFlipAttempted = false
            slot.audioExtensionRetryAttempted = false
            slot.backupDnsAttempted = false
            slot.jellyfinTranscodeFallbackAttempted = false
            slot.smbFallbackAttempted = false
        } else if (PlexSmbUri.isAnySmbUri(request.url) && request.url != slot.currentStreamUrl) {
            slot.smbFallbackAttempted = false
        }
        if (isNewChannel || request.url != slot.currentStreamUrl) {
            slot.videoWidth = 0
            slot.videoHeight = 0
            slot.displayAspectRatio = 16f / 9f
            slot.displayAspectRatioState.floatValue = 16f / 9f
            slot.videoFps = 0
            slot.videoFpsFloat = 0f
            slot.measuredPresentedFpsFloat = 0f
            if (!preserveTrackOverrides) {
                slot.currentResolutionTier = null
                if (!slot.isMultiViewMode) {
                    val displayMax = queryPrimaryDisplayMaxSizeAndFps(context)
                    slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                        .setMaxVideoSize(displayMax.first, displayMax.second)
                        .setMaxVideoFrameRate(displayMax.third)
                        .setExceedVideoConstraintsIfNecessary(true)
                        .setForceHighestSupportedBitrate(slot.lastEngineConfig.abrPolicy == AbrPolicy.FORCE_MAX)
                        .build()
                }
            }
        }
        TvHomeChannelPublisher.unDismissItemOnPlayback(context, channelId)
        slot.currentChannelId = channelId
        slot.currentStreamUrl = request.url
        slot.isLiveStream = isLive
        slot.fallbackHttpUrl = effectiveFallbackHttpUrl
        slot.lastStartPositionMs = startPositionMs
        slot.lastPositionMs = startPositionMs
        slot.lastPlaybackRequest = request
        slot.lastForcedFormat = forcedFormat
        slot.lastIsVodReplay = isVodReplay
        slot.lastSubtitleConfigurations = subtitleConfigurations
        slot.lastBypassVodDiskCache = bypassVodDiskCache
        slot.firstFrameRendered = false
        slot.pausedSinceElapsedMs = if (playWhenReady) 0L else android.os.SystemClock.elapsedRealtime()
        if (isLive) {
            slot.player.playbackParameters = PlaybackParameters.DEFAULT
        }
        if (slot.slotIndex == 0) {
            NativeSubtitleCueBridge.markSlot0Active(
                pool = this,
                hdrFormat = detectHdrFormat(slot.player.videoFormat),
                brightnessPercent = slot.pgsHdrBrightnessPercent,
            )
        }
        notifySlotUpdated(slot.slotIndex)
        val generation = slot.prepGen
        val quota = request.quota
        if (quota != null) {
            val acquired = StreamCapacity.device.watch(
                slot,
                quota,
                isAudible = { slot.player.playWhenReady && slot.player.volume > 0f },
            ) {
                val handleEviction = {
                    if (!poolReleased && !slot.released && slots[slot.slotIndex] === slot && slot.prepGen == generation) {
                        stopStream(slot)
                        val handoffMsg = AppLocaleContext.wrap(context).getString(R.string.err_recording_handoff)
                        notifySlotError(slot.slotIndex, PlaybackErrorCode.RECORDING_HANDOFF, handoffMsg)
                        onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.RECORDING_HANDOFF, handoffMsg)
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    handleEviction()
                } else {
                    mainHandler.post(handleEviction)
                }
            }
            if (!acquired) {
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_provider_conn_limit)
                notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                return
            }
        }
        slot.player.playWhenReady = playWhenReady
        slot.portalJob = poolScope.launch {
            if (quota != null && !ViewerTransport.awaitHandoff(quota.account)) {
                StreamCapacity.device.release(slot)
                slot.player.playWhenReady = false
                slot.portalJob = null
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_prev_stream_closing)
                notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                return@launch
            }
            val resolvedResult = materializePortalRequest(request)
            if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
            val resolved = resolvedResult.getOrElse { err ->
                StreamCapacity.device.release(slot)
                slot.player.playWhenReady = false
                slot.portalJob = null
                slot.activeSmbProxyUrl?.let { proxyUrl ->
                    slot.activeSmbProxyUrl = null
                    revokeSmbLoopbackUrl(proxyUrl)
                }
                val transportErr = com.dialbird.app.data.ingest.CredentialTransportException.find(err)
                val localized = AppLocaleContext.wrap(context)
                if (transportErr != null) {
                    val msg = transportErr.message ?: localized.getString(R.string.err_provider_requires_https)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                } else {
                    val msg = localized.getString(R.string.err_portal_open_channel)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                }
                return@launch
            }
            slot.currentStreamUrl = resolved.url
            slot.transport = ViewerTransport(quota?.account.orEmpty())
            val preFallbackPlan = if (PlexSmbUri.isAnySmbUri(resolved.url) &&
                !effectiveFallbackHttpUrl.isNullOrBlank() &&
                !slot.smbFallbackAttempted
            ) {
                val probe = probeSmbTargetOffMain(resolved.url)
                if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
                resolvePrePlaybackSmbFallback(
                    request = resolved,
                    fallbackHttpUrl = effectiveFallbackHttpUrl,
                    probeResult = probe,
                )
            } else {
                PrePlaybackSmbFallbackPlan(request = resolved, fellBackToHttp = false)
            }
            val effectiveResolved = preFallbackPlan.request
            if (preFallbackPlan.fellBackToHttp) {
                slot.smbFallbackAttempted = true
                slot.fallbackHttpUrl = null
                slot.currentStreamUrl = effectiveResolved.url
            }
            val inferredFormat = inferFormatFromUrl(effectiveResolved.url, isLive)
            val effectiveFormat = if (forcedFormat != StreamFormat.AUTO) {
                forcedFormat
            } else {
                inferredFormat
            }
            val shouldUseVodDiskCache = !PlexSmbUri.isAnySmbUri(effectiveResolved.url) &&
                !isLive && isVodReplay && !bypassVodDiskCache && !slot.isMultiViewMode &&
                (effectiveFormat == StreamFormat.PROGRESSIVE_GENERIC || effectiveFormat == StreamFormat.PROGRESSIVE_TS) &&
                inferredFormat != StreamFormat.HLS &&
                inferredFormat != StreamFormat.DASH
            val vodCache = if (shouldUseVodDiskCache) {
                withContext(Dispatchers.IO) { VodReplayCache.acquireCacheOffMain(context) }
            } else {
                null
            }
            if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
            prepareResolved(
                slot = slot,
                request = effectiveResolved,
                isLive = isLive,
                forcedFormat = forcedFormat,
                playWhenReady = slot.player.playWhenReady,
                startPositionMs = startPositionMs,
                isVodReplay = isVodReplay,
                vodCache = vodCache,
                subtitleConfigurations = subtitleConfigurations,
                bypassVodDiskCache = bypassVodDiskCache,
            )
        }
    }

    fun setPlaybackSpeed(slotIndex: Int, speed: Float) {
        val slot = slots[slotIndex] ?: return
        val clamped = if (speed.isFinite()) speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED) else 1.0f
        slot.player.playbackParameters = PlaybackParameters(clamped)
    }

    fun liveBehindOffsetMs(slotIndex: Int): Long {
        val slot = slots[slotIndex] ?: return 0L
        if (!slot.isLiveStream) return 0L
        val player = slot.player
        return computeLiveBehindOffsetMs(
            currentLiveOffsetMs = player.currentLiveOffset,
            durationMs = player.duration,
            currentPositionMs = player.currentPosition,
            bufferedPositionMs = player.bufferedPosition,
        )
    }

    /**
     * Jumps a live slot back to the live edge. Returns `true` if handled in-place, or `false`
     * when a progressive live stream is unseekable/stalled behind live and must be re-prepared.
     */
    fun jumpToLiveEdge(slotIndex: Int): Boolean {
        val slot = slots[slotIndex] ?: return true
        if (!slot.isLiveStream) return true
        val player = slot.player
        return runCatching {
            val isDynamicLiveWindow = player.isCurrentMediaItemDynamic || player.currentLiveOffset != C.TIME_UNSET
            val pos = player.currentPosition.coerceAtLeast(0L)
            val buffered = player.bufferedPosition
            val pausedDurationMs = if (!player.playWhenReady && slot.pausedSinceElapsedMs > 0L) {
                (android.os.SystemClock.elapsedRealtime() - slot.pausedSinceElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }
            when (
                planJumpToLiveEdge(
                    isDynamicLiveWindow = isDynamicLiveWindow,
                    isSeekable = player.isCurrentMediaItemSeekable,
                    isReady = player.playbackState == Player.STATE_READY,
                    currentPositionMs = pos,
                    bufferedPositionMs = buffered,
                    pausedDurationMs = pausedDurationMs,
                )
            ) {
                LiveEdgeJumpAction.SEEK_DEFAULT -> {
                    player.seekToDefaultPosition()
                    player.playWhenReady = true
                    true
                }
                LiveEdgeJumpAction.SEEK_TO_BUFFERED_HEAD -> {
                    player.seekTo((buffered - 500L).coerceAtLeast(pos))
                    player.playWhenReady = true
                    true
                }
                LiveEdgeJumpAction.RESUME_AT_EDGE -> {
                    player.playWhenReady = true
                    true
                }
                LiveEdgeJumpAction.REPREPARE -> false
            }
        }.getOrDefault(false)
    }

    private fun observedAudio(track: AudioTrack?): AudioOutput? {
        if (track == null || track.state != AudioTrack.STATE_INITIALIZED ||
            track.playState != AudioTrack.PLAYSTATE_PLAYING
        ) return null
        val encoding = when (track.audioFormat) {
            android.media.AudioFormat.ENCODING_AC3 -> AudioOutput.Encoding.AC3
            android.media.AudioFormat.ENCODING_E_AC3,
            android.media.AudioFormat.ENCODING_E_AC3_JOC -> AudioOutput.Encoding.EAC3
            android.media.AudioFormat.ENCODING_DOLBY_TRUEHD -> AudioOutput.Encoding.TRUEHD
            android.media.AudioFormat.ENCODING_DTS -> AudioOutput.Encoding.DTS
            android.media.AudioFormat.ENCODING_DTS_HD -> AudioOutput.Encoding.DTS_HD
            android.media.AudioFormat.ENCODING_IEC61937 -> AudioOutput.Encoding.IEC61937
            android.media.AudioFormat.ENCODING_AC4 -> AudioOutput.Encoding.AC4
            else -> if (Util.isEncodingLinearPcm(track.audioFormat)) AudioOutput.Encoding.PCM else return null
        }
        return AudioOutput(encoding, track.channelCount, track.sampleRate)
    }

    private fun checkStation(slot: ManagedSlot) {
        val player = slot.player
        slot.radioCheck?.let { mainHandler.removeCallbacks(it) }
        slot.radioCheck = null
        fun hasAudioOnly() = slot.isLiveStream && !slot.firstFrameRendered &&
            !player.currentTracks.containsType(C.TRACK_TYPE_VIDEO) && player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
        if (!hasAudioOnly()) slot.radioConfirmed = false
        if (slot.radioConfirmed || !player.isPlaying || !hasAudioOnly()) return
        val generation = slot.prepGen
        val progress = RadioProgress()
        val tick = object : Runnable {
            override fun run() {
                if (slot.radioCheck !== this || slot.prepGen != generation || slot.released ||
                    slots[slot.slotIndex] !== slot || !player.isPlaying || !hasAudioOnly() ||
                    player.currentMediaItem?.localConfiguration?.tag != generation
                ) return
                val track = slot.trackedAudio.get()
                val head = runCatching {
                    track?.takeIf { it.playState == AudioTrack.PLAYSTATE_PLAYING }?.playbackHeadPosition?.toDouble()
                }.getOrNull()
                if (progress.sample(generation, System.identityHashCode(track).toString(), true, head)) {
                    slot.radioCheck = null
                    slot.radioConfirmed = true
                    notifySlotUpdated(slot.slotIndex)
                } else mainHandler.postDelayed(this, 650L)
            }
        }
        slot.radioCheck = tick
        mainHandler.post(tick)
    }

    fun captureDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? {
        val slot = slots[slotIndex] ?: return null
        val player = slot.player
        val vf = player.videoFormat
        val af = player.audioFormat
        val counters = player.videoDecoderCounters
        val dropped = counters?.let {
            it.ensureUpdated()
            it.droppedBufferCount
        } ?: 0
        val rawBitrateBps = vf?.bitrate?.takeIf { it > 0 }
            ?: vf?.averageBitrate?.takeIf { it > 0 }
            ?: vf?.peakBitrate?.takeIf { it > 0 }
            ?: 0
        val measuredKbps = if (rawBitrateBps > 0) 0 else slot.bitrateEstimator.estimateKbps()
        val effectiveBitrateKbps = if (rawBitrateBps > 0) rawBitrateBps / 1000 else measuredKbps
        val bitrateEstimated = rawBitrateBps <= 0 && measuredKbps > 0
        val declaredFps = slot.videoFpsFloat.takeIf { it > 0f }
            ?: vf?.frameRate?.takeIf { it > 0f }
            ?: 0f
        // PL-P2-3: Report measured presented FPS when throughput collapses below declared cadence
        // so stats/HUD reflect actual presented motion instead of masking 5.2 fps behind 59.94 fps.
        val measuredFps = slot.measuredPresentedFpsFloat
        val fps = if (measuredFps > 0f && (declaredFps <= 0f || measuredFps < declaredFps * 0.85f)) {
            measuredFps
        } else {
            declaredFps
        }
        val decoderMode = formatDecoderModeLabel(
            activeVideoDecoderName = slot.activeVideoDecoderName,
            requestedMode = slot.requestedVideoDecoderMode,
        )
        val hdrFmt = detectHdrFormat(vf)
        val dvProfile = extractDolbyVisionProfile(vf)
        val hdr10Plus = hdrFmt == "HDR10+" || hasHdr10PlusMetadata(vf)
        val audioObjFmt = extractAudioObjectFormat(af, slot.bitstreamPassthroughActive)
        val imaxEnhanced = PremiumFormatFormatter.detectImaxEnhanced(
            audioMime = af?.sampleMimeType.orEmpty(),
            audioCodec = af?.codecs.orEmpty(),
            audioObjectFormat = audioObjFmt,
            title = vf?.label ?: af?.label.orEmpty(),
            aspectRatio = slot.displayAspectRatio,
        )
        val thermal = cachedThermalStatus(context)
        return StreamDiagnosticsSnapshot(
            videoWidth = vf?.width?.takeIf { it > 0 } ?: slot.videoWidth,
            videoHeight = vf?.height?.takeIf { it > 0 } ?: slot.videoHeight,
            frameRate = fps,
            videoMime = vf?.sampleMimeType.orEmpty(),
            videoCodec = vf?.codecs?.takeIf { it.isNotBlank() }
                ?: vf?.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US).orEmpty(),
            videoBitrateKbps = effectiveBitrateKbps,
            bitrateEstimated = bitrateEstimated,
            audioMime = af?.sampleMimeType.orEmpty(),
            audioOutput = if (af != null && player.isPlaying) runCatching { observedAudio(slot.trackedAudio.get()) }.getOrNull() else null,
            audioChannels = af?.channelCount?.takeIf { it > 0 } ?: 0,
            audioSampleRateHz = af?.sampleRate?.takeIf { it > 0 } ?: 0,
            bufferedDurationMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L),
            droppedFrames = dropped.coerceAtLeast(0),
            decoderMode = decoderMode,
            isLive = slot.isLiveStream,
            playbackSpeed = player.playbackParameters.speed,
            hdrFormat = hdrFmt,
            audioUnderrunCount = slot.audioUnderrunCount,
            rebufferCount = slot.rebufferCount,
            hdr10PlusPresent = hdr10Plus,
            dolbyVisionProfile = dvProfile,
            audioObjectFormat = audioObjFmt,
            isImaxEnhanced = imaxEnhanced,
            thermalStatus = thermal,
        )
    }

    private fun prepareResolved(
        slot: ManagedSlot,
        request: ResolvedPlaybackRequest,
        isLive: Boolean,
        forcedFormat: StreamFormat,
        playWhenReady: Boolean,
        startPositionMs: Long,
        isVodReplay: Boolean = false,
        vodCache: SimpleCache? = null,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
        bypassVodDiskCache: Boolean = false,
    ) {
        val isAnySmb = PlexSmbUri.isAnySmbUri(request.url)
        val inferredFormat = if (PlexSmbUri.isPlexSmbUri(request.url)) StreamFormat.PROGRESSIVE_GENERIC else inferFormatFromUrl(request.url, isLive)
        val effectiveFormat = if (forcedFormat != StreamFormat.AUTO && !isAnySmb) {
            forcedFormat
        } else {
            inferredFormat
        }
        slot.currentFormat = effectiveFormat
        slot.lastPlaybackRequest = request
        val isProgressiveTsLive = isLive && !slot.isMultiViewMode &&
            (effectiveFormat == StreamFormat.PROGRESSIVE_TS ||
                (effectiveFormat == StreamFormat.AUTO && inferredFormat == StreamFormat.PROGRESSIVE_TS))
        slot.liveSpeedControl.updateProgressiveTsFastCatchup(isProgressiveTsLive)
        if (isLive && !slot.isMultiViewMode) {
            val cfg = slot.lastEngineConfig
            val effectiveLiveTimeshiftSec = com.dialbird.app.data.config.LiveTimeshiftPolicy.clamp(cfg.liveTimeshiftSec)
            val effectiveLiveBackBufferMs = maxOf(
                cfg.liveBackBufferMs.coerceIn(0, MAX_LIVE_BACK_BUFFER_MS),
                if (effectiveLiveTimeshiftSec > 0) minOf(effectiveLiveTimeshiftSec * 1000, MAX_LIVE_BACK_BUFFER_MS) else 0,
            )
            slot.loadControl.updatePolicy(
                DynamicAdaptiveLoadControl.computePolicy(
                    isMultiView = false,
                    multiViewTileCount = 1,
                    isLiveContent = true,
                    liveBufferProfile = cfg.liveBufferProfile,
                    effectiveLiveBackBufferMs = effectiveLiveBackBufferMs,
                    forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context),
                    backCapBytes = DeviceProfile.media3BackBufferCapBytes(context),
                    totalMemBytes = DynamicAdaptiveLoadControl.queryDeviceTotalMemBytes(context),
                    isProgressiveTsLive = isProgressiveTsLive,
                ),
            )
        }

        val gen = slot.prepGen
        val counter = slot.mediaBytes
        val slotTransferListener = object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                if (slot.prepGen == gen && isNetwork && dataSpec.position == 0L && dataSpec.uri.toString() == request.url) {
                    slot.emptyHttpResponse = (source as? HttpDataSource)?.responseCode == 200
                }
            }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                if (!slot.released && slot.prepGen == gen && bytesTransferred > 0) {
                    if (isNetwork) {
                        counter.addAndGet(bytesTransferred.toLong())
                        if (slot.emptyHttpResponse) slot.emptyHttpResponse = false
                    }
                    slot.bitrateEstimator.onBytesTransferred(bytesTransferred.toLong())
                }
            }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        }
        trackFrameRate(slot)
        val mediaSource = DialbirdMediaSourceFactory.buildMediaSource(
            context = context,
            sharedOkHttpClient = sharedOkHttpClient,
            slot = slot,
            request = request,
            effectiveFormat = effectiveFormat,
            inferredFormat = inferredFormat,
            isLive = isLive,
            isVodReplay = isVodReplay,
            vodCache = vodCache,
            subtitleConfigurations = subtitleConfigurations,
            bypassVodDiskCache = bypassVodDiskCache,
            failFastLivePolicy = failFastLivePolicy,
            failFastHlsPolicy = failFastHlsPolicy,
            slotTransferListener = slotTransferListener,
            resolvePlexConfigOffMain = ::resolvePlexConfigOffMain,
            resolveFallbackSmbDvrConfigOffMain = ::resolveFallbackSmbDvrConfigOffMain,
        )

        if (!isLive && startPositionMs > 0L) {
            slot.player.setMediaSource(mediaSource, startPositionMs)
        } else {
            slot.player.setMediaSource(mediaSource)
        }
        slot.player.setSeekParameters(if (isLive) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
        slot.player.prepare()
        slot.player.playWhenReady = playWhenReady
    }

    /**
     * Updates Multi-View adaptive video caps AND `DynamicAdaptiveLoadControl` policy in place
     * (zero ExoPlayer teardown) on focus/layout transitions (`V-NEW-3`, `P0-08`, `P0-09`).
     */
    fun updateMultiViewTileVideoCaps(
        layout: String,
        focusedSlotIndex: Int,
        tileCount: Int,
        smartScalingEnabled: Boolean,
    ) {
        lastMultiViewLayoutParams = MultiViewLayoutSnapshot(layout, focusedSlotIndex, tileCount, smartScalingEnabled)
        val tier = DeviceProfile.tier(context)
        val thermal = cachedThermalStatus(context)
        val forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context)
        val backCapBytes = DeviceProfile.media3BackBufferCapBytes(context)
        val totalMemBytes = DynamicAdaptiveLoadControl.queryDeviceTotalMemBytes(context)
        for ((idx, slot) in slots) {
            if (!slot.isMultiViewMode || slot.released) continue
            val isPrimaryOrFocused = idx == focusedSlotIndex
            slot.isPrimaryOrFocusedMultiViewTile = isPrimaryOrFocused
            slot.thermalForceDecimation = thermal >= PowerManager.THERMAL_STATUS_SEVERE && !isPrimaryOrFocused
            if (isPrimaryOrFocused) {
                slot.dropBurstForceDecimation = false
            }
            // V-NEW-3: Update surviving Multi-View tiles' LoadControl buffer policy in place when
            // transitioning tile counts (e.g., 1+3 -> PiP expands 6 MiB -> 10 MiB forward budget).
            val updatedPolicy = DynamicAdaptiveLoadControl.computePolicy(
                isMultiView = true,
                multiViewTileCount = tileCount,
                isLiveContent = slot.isLiveStream,
                liveBufferProfile = slot.lastEngineConfig.liveBufferProfile,
                effectiveLiveBackBufferMs = 0,
                forwardCapBytes = forwardCapBytes,
                backCapBytes = backCapBytes,
                totalMemBytes = totalMemBytes,
            )
            slot.loadControl.updatePolicy(updatedPolicy)
            slot.lastEngineConfig = slot.lastEngineConfig.copy(multiViewTileCount = tileCount.coerceIn(2, 4))

            val baseCap = MultiViewBudgetPolicy.computeTileVideoCap(
                layout = layout,
                tileIndex = idx,
                focusedTileIndex = focusedSlotIndex,
                tileCount = tileCount,
                memoryTier = tier,
                smartScalingEnabled = smartScalingEnabled,
            )
            val cap = if (thermal >= PowerManager.THERMAL_STATUS_SEVERE && idx != focusedAudioSlot) {
                val maxW = if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) 640 else 854
                val maxH = if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) 360 else 480
                val maxBps = if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) 800_000 else 1_500_000
                MultiViewTileVideoCap(
                    maxWidth = minOf(baseCap.maxWidth, maxW),
                    maxHeight = minOf(baseCap.maxHeight, maxH),
                    maxFrameRate = minOf(baseCap.maxFrameRate, 30),
                    maxBitrateBps = minOf(baseCap.maxBitrateBps, maxBps),
                )
            } else {
                baseCap
            }
            val stepDownTier = slot.currentResolutionTier
            val effectiveMaxW = if (stepDownTier != null) minOf(cap.maxWidth, stepDownTier.maxWidth) else cap.maxWidth
            val effectiveMaxH = if (stepDownTier != null) minOf(cap.maxHeight, stepDownTier.maxHeight) else cap.maxHeight
            val effectiveMaxFps = multiViewFrameRateCap(
                requestedFps = if (stepDownTier != null) minOf(cap.maxFrameRate, stepDownTier.maxFps) else cap.maxFrameRate,
                tileCount = tileCount,
                dropBursts = slot.hfrDropBurstCount,
            )
            val curParams = slot.trackSelector.parameters
            if (curParams.maxVideoWidth != effectiveMaxW ||
                curParams.maxVideoHeight != effectiveMaxH ||
                curParams.maxVideoFrameRate != effectiveMaxFps ||
                curParams.maxVideoBitrate != cap.maxBitrateBps
            ) {
                slot.trackSelector.parameters = curParams.buildUpon()
                    .setMaxVideoSize(effectiveMaxW, effectiveMaxH)
                    .setMaxVideoFrameRate(effectiveMaxFps)
                    .setMaxVideoBitrate(cap.maxBitrateBps)
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setForceHighestSupportedBitrate(false)
                    .build()
            }
        }
    }

    /**
     * `PL-P1-12`: Switches Multi-View audio focus cleanly via volume mute (`0f` / `1f`) and
     * audio-focus relinquishment WITHOUT disabling/re-enabling `C.TRACK_TYPE_AUDIO` (preventing
     * `AudioTrack` teardown, `ExoPlayerImplInternal` track reselection, and `DefaultMediaClock`
     * thrash on every D-pad focus swap).
     */
    fun setFocusedAudioSlot(focusedSlotIndex: Int) {
        focusedAudioSlot = focusedSlotIndex
        // Relinquish the previous focus owner before asking the newly audible player for focus.
        for ((idx, slot) in slots) {
            if (idx == focusedSlotIndex || slot.released) continue
            val attrs = buildSlotAudioAttributes(
                passthroughActive = slot.bitstreamPassthroughActive,
                stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix && !slot.activeSpatializerSkipDownmix,
            )
            slot.player.volume = 0f
            slot.player.setAudioAttributes(attrs, false)
        }
        slots[focusedSlotIndex]?.takeUnless { it.released }?.let { slot ->
            val attrs = buildSlotAudioAttributes(
                passthroughActive = slot.bitstreamPassthroughActive,
                stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix && !slot.activeSpatializerSkipDownmix,
            )
            slot.player.setAudioAttributes(attrs, true)
            slot.player.volume = if (slot.audioConfirmed) 1f else 0f
        }
    }

    fun getAvailableTracks(slotIndex: Int, trackType: Int): List<MediaTrackOption> {
        val player = slots[slotIndex]?.player ?: return emptyList()
        val tracks: Tracks = player.currentTracks
        val out = mutableListOf<MediaTrackOption>()
        for ((groupIdx, group) in tracks.groups.withIndex()) {
            if (group.type != trackType) continue
            for (trackIdx in 0 until group.length) {
                if (!group.isTrackSupported(trackIdx)) continue
                val fmt = group.getTrackFormat(trackIdx)
                val lang = fmt.language.orEmpty()
                val labelParts = listOfNotNull(
                    fmt.label?.takeIf { it.isNotBlank() },
                    lang.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
                    if (trackType == C.TRACK_TYPE_AUDIO && fmt.channelCount > 0) "${fmt.channelCount}ch" else null,
                    fmt.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US),
                ).distinct()
                val label = labelParts.joinToString(" · ").ifBlank {
                    val localized = AppLocaleContext.wrap(context)
                    if (trackType == C.TRACK_TYPE_AUDIO) {
                        localized.getString(R.string.player_audio_track_fallback, out.size + 1)
                    } else {
                        localized.getString(R.string.player_subtitle_track_fallback, out.size + 1)
                    }
                }
                out.add(
                    MediaTrackOption(
                        groupIndex = groupIdx,
                        trackIndex = trackIdx,
                        label = label,
                        language = lang,
                        isSelected = group.isTrackSelected(trackIdx),
                        trackType = trackType,
                        rawLabel = fmt.label.orEmpty(),
                        channelCount = if (trackType == C.TRACK_TYPE_AUDIO && fmt.channelCount > 0) fmt.channelCount else 0,
                        mimeType = fmt.sampleMimeType.orEmpty(),
                        isDefault = (fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                        isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                        isHearingImpaired = (fmt.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0,
                        isExternal = fmt.id?.startsWith("dialbird-sidecar-") == true,
                        externalStreamId = fmt.id?.takeIf { it.startsWith("dialbird-sidecar-") }
                            ?.removePrefix("dialbird-sidecar-")?.toLongOrNull(),
                    ),
                )
            }
        }
        return out
    }

    fun selectTrack(slotIndex: Int, trackType: Int, option: MediaTrackOption?) {
        val slot = slots[slotIndex] ?: return
        val paramsBuilder = slot.trackSelector.buildUponParameters()
            .clearOverridesOfType(trackType)
        if (option == null) {
            if (trackType == C.TRACK_TYPE_TEXT) {
                paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            }
        } else {
            val group = slot.player.currentTracks.groups.getOrNull(option.groupIndex) ?: return
            paramsBuilder.setTrackTypeDisabled(trackType, false)
            paramsBuilder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
        }
        if (trackType == C.TRACK_TYPE_TEXT) slot.subtitlesDisabled = option == null
        slot.trackSelector.parameters = paramsBuilder.build()
    }

    internal enum class VideoResolutionTier(
        val maxWidth: Int,
        val maxHeight: Int,
        val maxFps: Int,
    ) {
        UHD_2160P(3840, 2160, 60),
        FHD_1080P(1920, 1080, 60),
        HD_720P(1280, 720, 30),
        SD_480P(854, 480, 30),
    }

    internal data class GuardedCodecMaxValues(
        val width: Int,
        val height: Int,
        val inputSize: Int,
    )

    companion object {
        const val PLEX_SMB_FALLBACK_URL_HEADER: String = "X-Dialbird-Smb-Fallback-Url"
        const val OKHTTP_SOCKET_RECEIVE_BUFFER_BYTES: Int = 256 * 1024
        const val BLACK_SCREEN_WATCHDOG_MS: Long = 4_500L
        internal const val MULTI_VIEW_STALL_TIMEOUT_MS: Long = 3_500L
        const val MAT_FRAME_BYTES: Int = DialbirdAudioSinkWrapper.MAT_FRAME_BYTES
        const val RECORDING_HANDOFF = "Watching paused for recording. You can watch again when a connection is free."
        const val RECORDING_HANDOFF_CODE = "RECORDING_HANDOFF"
        const val SESSION_COMMAND_STOP = "com.dialbird.app.session.STOP"
        const val MAX_LIVE_BACK_BUFFER_MS = 120_000
        const val MIN_PLAYBACK_SPEED = 0.5f
        const val MAX_PLAYBACK_SPEED = 2.0f
        internal const val STAGGERED_SLOT_TEARDOWN_MS: Long = 60L
        internal const val ABR_STALL_THRESHOLD_MS: Long = DialbirdMediaSourceFactory.ABR_STALL_THRESHOLD_MS
        internal const val ABR_MAX_COMPLETION_FRACTION: Float = DialbirdMediaSourceFactory.ABR_MAX_COMPLETION_FRACTION
        internal const val ABR_BUFFER_SAFETY_FLOOR_US: Long = DialbirdMediaSourceFactory.ABR_BUFFER_SAFETY_FLOOR_US
        internal const val PARSER_TRACK_FALLBACK_EXCLUSION_MS: Long = DialbirdMediaSourceFactory.PARSER_TRACK_FALLBACK_EXCLUSION_MS
        internal val DEFAULT_TS_PAYLOAD_FLAGS: Int = DialbirdMediaSourceFactory.DEFAULT_TS_PAYLOAD_FLAGS

        private val activePoolsLock = Any()
        private val activePoolRefs = ArrayList<WeakReference<IptvPlayerPool>>()

        internal const val THERMAL_STATUS_CACHE_TTL_MS: Long = 5_000L
        internal const val PRIMARY_DISPLAY_CACHE_TTL_MS: Long = 3_000L

        private data class CachedDisplayMetrics(
            val value: Triple<Int, Int, Int>,
            val capturedElapsedMs: Long,
        )

        @Volatile
        private var latestThermalStatus: Int = 0

        @Volatile
        private var latestThermalStatusUpdatedElapsedMs: Long = Long.MIN_VALUE

        @Volatile
        private var cachedPrimaryDisplayMetrics: CachedDisplayMetrics? = null

        internal var monotonicClockMsProvider: () -> Long = {
            runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
        }

        internal fun invalidatePrimaryDisplayCache() {
            cachedPrimaryDisplayMetrics = null
        }

        internal fun resetDynamicCachesForTest() {
            latestThermalStatus = 0
            latestThermalStatusUpdatedElapsedMs = Long.MIN_VALUE
            cachedPrimaryDisplayMetrics = null
            monotonicClockMsProvider = {
                runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
            }
        }

        private fun registerActivePool(pool: IptvPlayerPool) {
            synchronized(activePoolsLock) {
                activePoolRefs.removeAll { it.get() == null || it.get() === pool }
                activePoolRefs.add(WeakReference(pool))
            }
        }

        private fun unregisterActivePool(pool: IptvPlayerPool) {
            synchronized(activePoolsLock) {
                activePoolRefs.removeAll { it.get() == null || it.get() === pool }
            }
        }

        private fun snapshotActivePools(): List<IptvPlayerPool> = synchronized(activePoolsLock) {
            activePoolRefs.removeAll { it.get() == null }
            activePoolRefs.mapNotNull { it.get() }
        }

        /** Cross-worker hook for [DialbirdApplication.onTrimMemory]: sheds media3 allocator buffers across active pools. */
        fun notifyTrimMemory(level: Int) {
            for (pool in snapshotActivePools()) {
                pool.handleTrimMemory(level)
            }
        }

        /** H44: Restores baseline buffer policies across active pools when the host returns to the foreground. */
        fun notifyHostForeground() {
            for (pool in snapshotActivePools()) {
                pool.clearMemoryPressure()
            }
        }

        /** Cross-worker hook for [MainActivity] thermal listener: steps down non-focused Multi-View tile caps on SEVERE/CRITICAL. */
        fun notifyThermalStatus(status: Int) {
            latestThermalStatus = status
            latestThermalStatusUpdatedElapsedMs = monotonicClockMsProvider()
            for (pool in snapshotActivePools()) {
                pool.handleThermalStatusChanged(status)
            }
        }

        internal fun cachedThermalStatus(
            context: Context,
            querier: (Context) -> Int = ::queryThermalStatus,
        ): Int {
            val nowMs = monotonicClockMsProvider()
            val lastUpdated = latestThermalStatusUpdatedElapsedMs
            if (lastUpdated != Long.MIN_VALUE && (nowMs - lastUpdated) in 0L until THERMAL_STATUS_CACHE_TTL_MS) {
                return latestThermalStatus
            }
            val fresh = querier(context)
            latestThermalStatus = fresh
            latestThermalStatusUpdatedElapsedMs = nowMs
            return fresh
        }

        internal fun queryThermalStatus(context: Context): Int {
            if (Build.VERSION.SDK_INT < 29) return 0
            return runCatching {
                context.applicationContext.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
            }.getOrDefault(0)
        }

        /**
         * Pure structural signature determining whether an existing slot's `ExoPlayer` must be
         * rebuilt vs updated in place. Intentionally omits `multiViewTileCount` (`P0-08` / `V-NEW-3`)
         * so `1+3 -> PiP` transitions update `DynamicAdaptiveLoadControl` without codec teardown.
         */
        internal fun computeSlotStructuralSignature(
            isMultiView: Boolean,
            preferExtensionAudio: Boolean,
            effectiveExtAudio: Boolean,
            enableMediaSession: Boolean,
            config: PlayerEngineConfig,
            poolDownmix: Boolean,
            skipDownmixForSpatializer: Boolean,
            forceLocalPcmForDsp: Boolean,
            btActive: Boolean,
            bitstreamForceFailed: Boolean,
            effectiveDoviMode: DoviProfile7Mode,
            stripHdr10Plus: Boolean,
            useLibass: Boolean,
            effectiveTunneling: Boolean,
            latestAudioCapabilitiesSig: Int,
            backBufferDurationUs: Long,
            retainBackBufferFromKeyframe: Boolean,
        ): String = buildString {
            append(isMultiView).append('|')
            append(preferExtensionAudio).append('|')
            append(effectiveExtAudio).append('|')
            append(enableMediaSession).append('|')
            append(config.audioOutputMode.name).append('|')
            append(config.videoDecoderMode.name).append('|')
            append(poolDownmix).append('|')
            append(skipDownmixForSpatializer).append('|')
            append(forceLocalPcmForDsp).append('|')
            append(btActive).append('|')
            append(bitstreamForceFailed).append('|')
            append(config.forceTrueHdPassthrough).append('|')
            append(config.plexAudioPassthroughCodecs.sortedBy { it.ordinal }.joinToString(",") { it.name }).append('|')
            append(effectiveDoviMode.name).append('|')
            append(stripHdr10Plus).append('|')
            append(useLibass).append('|')
            append(effectiveTunneling).append('|')
            append(latestAudioCapabilitiesSig).append('|')
            append(backBufferDurationUs).append('|')
            append(retainBackBufferFromKeyframe)
        }

        /** `PL-P1-00b`: Formats active HW/SW codec diagnostics label, flagging HW fallback when SW was requested. */
        internal fun formatDecoderModeLabel(
            activeVideoDecoderName: String,
            requestedMode: VideoDecoderMode,
        ): String {
            if (activeVideoDecoderName.isBlank()) return requestedMode.name
            val isSw = isSoftwareCodec(activeVideoDecoderName, false) ||
                activeVideoDecoderName.contains("ffmpeg", ignoreCase = true) ||
                activeVideoDecoderName.contains("dav1d", ignoreCase = true)
            return when {
                isSw -> "SW ($activeVideoDecoderName)"
                requestedMode == VideoDecoderMode.SOFTWARE -> "HW fallback ($activeVideoDecoderName; SW requested)"
                else -> "HW ($activeVideoDecoderName)"
            }
        }

        // --- Forwarding facades to decomposed modules (preserving 100% API/test compatibility) ---

        internal class DialbirdAudioTrackBufferSizeProvider : com.dialbird.app.player.DialbirdAudioTrackBufferSizeProvider()

        fun alignTrueHdMatBufferSizeBytes(rawBytes: Int): Int =
            DialbirdAudioSinkWrapper.alignTrueHdMatBufferSizeBytes(rawBytes)

        fun buildSlotAudioAttributes(passthroughActive: Boolean, stereoDownmix: Boolean): AudioAttributes =
            DialbirdAudioSinkWrapper.buildSlotAudioAttributes(passthroughActive, stereoDownmix)

        internal fun buildAudioOffloadPreferences(
            isBackgroundAudioOnly: Boolean,
            isMultiView: Boolean,
            config: PlayerEngineConfig,
            bitstreamPassthroughActive: Boolean,
        ): TrackSelectionParameters.AudioOffloadPreferences =
            DialbirdAudioSinkWrapper.buildAudioOffloadPreferences(
                isBackgroundAudioOnly,
                isMultiView,
                config,
                bitstreamPassthroughActive,
            )

        fun computeLoudnessEnhancerGainMb(percent: Int): Int =
            DialbirdAudioSinkWrapper.computeLoudnessEnhancerGainMb(percent)

        fun hasTunnelingIncompatibleAudioProcessing(config: PlayerEngineConfig): Boolean =
            DialbirdAudioSinkWrapper.hasTunnelingIncompatibleAudioProcessing(config)

        @JvmOverloads
        fun shouldEnableTunneling(
            config: PlayerEngineConfig,
            isMultiView: Boolean,
            isLiveContent: Boolean,
            isTvDevice: Boolean,
            bluetoothAudioActive: Boolean = false,
            hasActiveAudioDspOrOffset: Boolean = hasTunnelingIncompatibleAudioProcessing(config),
        ): Boolean = DialbirdAudioSinkWrapper.shouldEnableTunneling(
            config,
            isMultiView,
            isLiveContent,
            isTvDevice,
            bluetoothAudioActive,
            hasActiveAudioDspOrOffset,
        )

        internal fun isAmlogicOrMediaTekDecoder(codecName: String): Boolean =
            HdrBitstreamRewriters.isAmlogicOrMediaTekDecoder(codecName)

        internal fun evaluateCodecReuseDiscardReasons(
            codecName: String,
            oldFormat: Format,
            newFormat: Format,
        ): Int = HdrBitstreamRewriters.evaluateCodecReuseDiscardReasons(codecName, oldFormat, newFormat)

        internal fun evaluateCodecReuseOverride(
            codecName: String,
            oldFormat: Format,
            newFormat: Format,
        ): DecoderReuseEvaluation? = HdrBitstreamRewriters.evaluateCodecReuseOverride(codecName, oldFormat, newFormat)

        @JvmOverloads
        fun doviTransformStrategyFor(
            mode: DoviProfile7Mode,
            stripHdr10PlusSei: Boolean = false,
        ): TransformStrategy? = HdrBitstreamRewriters.doviTransformStrategyFor(mode, stripHdr10PlusSei)

        fun detectHdrFormat(videoFormat: Format?): String =
            HdrBitstreamRewriters.detectHdrFormat(videoFormat)

        fun extractDolbyVisionProfile(videoFormat: Format?): Int =
            HdrBitstreamRewriters.extractDolbyVisionProfile(videoFormat)

        fun hasHdr10PlusMetadata(videoFormat: Format?): Boolean =
            HdrBitstreamRewriters.hasHdr10PlusMetadata(videoFormat)

        fun extractAudioObjectFormat(audioFormat: Format?, passthroughActive: Boolean = false): String =
            HdrBitstreamRewriters.extractAudioObjectFormat(audioFormat, passthroughActive)

        fun isH264Hi10pFormat(format: Format?): Boolean =
            HdrBitstreamRewriters.isH264Hi10pFormat(format)

        fun isInterlaced1080Broadcast(format: Format?, streamUrl: String = "", isLive: Boolean = false): Boolean =
            HdrBitstreamRewriters.isInterlaced1080Broadcast(format, streamUrl, isLive)

        fun shouldRouteFormatToLibMpv(
            format: Format?,
            streamUrl: String = "",
            isLive: Boolean = false,
            capabilities: DeviceCapabilitySnapshot? = null,
            supportsH264Hi10pHardware: Boolean = false,
            hasMediaTekVc1Quirk: Boolean = false,
        ): String? = HdrBitstreamRewriters.shouldRouteFormatToLibMpv(
            format,
            streamUrl,
            isLive,
            capabilities,
            supportsH264Hi10pHardware,
            hasMediaTekVc1Quirk,
        )

        internal fun parseH264SpsInterlaced(initBytes: ByteArray): Boolean? =
            HdrBitstreamRewriters.parseH264SpsInterlaced(initBytes)

        internal fun isFireTvStick4kMax(deviceModel: String = Build.MODEL.orEmpty()): Boolean =
            HdrBitstreamRewriters.isFireTvStick4kMax(deviceModel)

        internal fun isHev1Codec(format: Format): Boolean =
            HdrBitstreamRewriters.isHev1Codec(format)

        internal fun shouldStripHdrStaticInfoForQuirk(deviceModel: String, format: Format): Boolean =
            HdrBitstreamRewriters.shouldStripHdrStaticInfoForQuirk(deviceModel, format)

        internal fun applyDeviceMediaFormatQuirks(
            mediaFormat: MediaFormat,
            format: Format,
            deviceModel: String = Build.MODEL.orEmpty(),
        ) = HdrBitstreamRewriters.applyDeviceMediaFormatQuirks(mediaFormat, format, deviceModel)

        internal fun computeGuardedCodecMaxValues(
            codecName: String,
            format: Format,
            baseWidth: Int,
            baseHeight: Int,
            baseInputSize: Int,
            deviceModel: String = Build.MODEL.orEmpty(),
        ): GuardedCodecMaxValues = HdrBitstreamRewriters.computeGuardedCodecMaxValues(
            codecName,
            format,
            baseWidth,
            baseHeight,
            baseInputSize,
            deviceModel,
        )

        internal enum class BlackScreenWatchdogAction {
            NONE,
            DISABLE_TUNNELING_AND_RETRY,
            HDR_FALLBACK_AND_RETRY,
            DECODER_FAILURE_FOR_MPV,
        }

        internal fun planBlackScreenWatchdogAction(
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
        ): BlackScreenWatchdogAction = SlotWatchdogController.planBlackScreenWatchdogAction(
            hasVideoTrack,
            videoSelected,
            firstFrameRendered,
            isBackgroundAudioOnly,
            playWhenReady,
            isMultiView,
            tunnelingActive,
            tunnelingAlreadyFailed,
            hdrFallbackAttempted,
            isDolbyVisionOrHdr10Plus,
        )

        internal fun retryDelayForHttpStatus(
            statusCode: Int?,
            errorCount: Int,
            maxRetryCount: Int,
            defaultDelayMs: Long,
        ): Long = DialbirdMediaSourceFactory.retryDelayForHttpStatus(statusCode, errorCount, maxRetryCount, defaultDelayMs)

        data class PrePlaybackSmbFallbackPlan(
            val request: ResolvedPlaybackRequest,
            val fellBackToHttp: Boolean,
        )

        fun resolvePrePlaybackSmbFallback(
            request: ResolvedPlaybackRequest,
            fallbackHttpUrl: String?,
            probeResult: PlexSmbProbeResult,
        ): PrePlaybackSmbFallbackPlan =
            DialbirdMediaSourceFactory.resolvePrePlaybackSmbFallback(request, fallbackHttpUrl, probeResult)

        internal fun verifyConfinedLocalFileTarget(
            context: Context,
            expectedFile: File?,
            requestedUrl: String,
        ): File = DialbirdMediaSourceFactory.verifyConfinedLocalFileTarget(context, expectedFile, requestedUrl)

        fun createLocalFileDataSourceFactory(
            context: Context,
            rawUrl: String,
            transferListener: TransferListener? = null,
        ): DataSource.Factory = DialbirdMediaSourceFactory.createLocalFileDataSourceFactory(context, rawUrl, transferListener)

        fun hexOrBase64UrlToBase64Url(raw: String): String =
            DialbirdMediaSourceFactory.hexOrBase64UrlToBase64Url(raw)

        fun buildClearKeyLicenseJsonBytes(clearKeyPairs: Map<String, String>): ByteArray =
            DialbirdMediaSourceFactory.buildClearKeyLicenseJsonBytes(clearKeyPairs)

        internal fun withOriginHeaders(request: Request, origin: HttpUrl?, headers: Map<String, String>): Request =
            DialbirdMediaSourceFactory.withOriginHeaders(request, origin, headers)

        internal fun mergePlaylistCookieHeader(jarHeader: String?, playlistHeader: String): String =
            DialbirdMediaSourceFactory.mergePlaylistCookieHeader(jarHeader, playlistHeader)

        fun inferFormatFromUrl(url: String, isLive: Boolean): StreamFormat =
            DialbirdMediaSourceFactory.inferFormatFromUrl(url, isLive)

        fun alternateLiveFormat(current: StreamFormat): StreamFormat =
            DialbirdMediaSourceFactory.alternateLiveFormat(current)

        internal fun resolveChunkContentLengthBytes(chunk: Chunk): Long =
            DialbirdMediaSourceFactory.resolveChunkContentLengthBytes(chunk)

        internal fun shouldCancelAdaptiveChunkLoad(
            elapsedLoadMs: Long,
            bytesLoaded: Long,
            contentLengthBytes: Long,
            bufferedAheadUs: Long,
            hasLowerBitrateAlternative: Boolean,
            stallThresholdMs: Long = ABR_STALL_THRESHOLD_MS,
            maxCompletionFraction: Float = ABR_MAX_COMPLETION_FRACTION,
            bufferSafetyFloorUs: Long = ABR_BUFFER_SAFETY_FLOOR_US,
        ): Boolean = DialbirdMediaSourceFactory.shouldCancelAdaptiveChunkLoad(
            elapsedLoadMs,
            bytesLoaded,
            contentLengthBytes,
            bufferedAheadUs,
            hasLowerBitrateAlternative,
            stallThresholdMs,
            maxCompletionFraction,
            bufferSafetyFloorUs,
        )

        internal fun hasParserException(error: Throwable?): Boolean =
            DialbirdMediaSourceFactory.hasParserException(error)

        // --- Pool-level device, error classification & live-edge helpers ---

        @Suppress("DEPRECATION")
        internal fun queryPrimaryDisplayMaxSizeAndFps(
            context: Context,
            querier: (Context) -> Triple<Int, Int, Int> = ::queryPrimaryDisplayMaxSizeAndFpsUncached,
        ): Triple<Int, Int, Int> {
            val nowMs = monotonicClockMsProvider()
            val cached = cachedPrimaryDisplayMetrics
            if (cached != null && (nowMs - cached.capturedElapsedMs) in 0L until PRIMARY_DISPLAY_CACHE_TTL_MS) {
                return cached.value
            }
            val fresh = querier(context)
            cachedPrimaryDisplayMetrics = CachedDisplayMetrics(fresh, nowMs)
            return fresh
        }

        @Suppress("DEPRECATION")
        private fun queryPrimaryDisplayMaxSizeAndFpsUncached(context: Context): Triple<Int, Int, Int> = runCatching {
            val dm = context.applicationContext.getSystemService(DisplayManager::class.java)
            val mode = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return@runCatching Triple(3840, 2160, 60)
            val w = maxOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(1280)
            val h = minOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(720)
            val fps = mode.refreshRate.roundToInt().coerceIn(60, 240)
            Triple(w, h, fps)
        }.getOrDefault(Triple(3840, 2160, 60))

        fun isTvDevice(context: Context): Boolean = runCatching {
            context.packageManager?.hasSystemFeature(PackageManager.FEATURE_LEANBACK) == true
        }.getOrDefault(false)

        fun isFfmpegAudioAvailable(): Boolean = runCatching {
            androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable()
        }.getOrDefault(false)

        internal fun isSoftwareCodec(name: String, softwareOnlyFlag: Boolean): Boolean =
            softwareOnlyFlag ||
                name.startsWith("OMX.google.", ignoreCase = true) ||
                name.startsWith("c2.android.", ignoreCase = true) ||
                name.contains(".sw.", ignoreCase = true) ||
                name.endsWith(".sw", ignoreCase = true) ||
                name.startsWith("OMX.ffmpeg.", ignoreCase = true) ||
                name.startsWith("c2.ffmpeg.", ignoreCase = true)

        fun hasSoftwareVideoDecoder(): Boolean = runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            list.any { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.startsWith("video/", ignoreCase = true) } &&
                    isSoftwareCodec(
                        name = info.name,
                        softwareOnlyFlag = Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly,
                    )
            }
        }.getOrDefault(true)

        internal enum class LiveEdgeJumpAction {
            SEEK_DEFAULT,
            SEEK_TO_BUFFERED_HEAD,
            RESUME_AT_EDGE,
            REPREPARE,
        }

        internal fun computeLiveBehindOffsetMs(
            currentLiveOffsetMs: Long,
            durationMs: Long,
            currentPositionMs: Long,
            bufferedPositionMs: Long,
        ): Long {
            if (currentLiveOffsetMs != C.TIME_UNSET && currentLiveOffsetMs >= -5_000L) {
                return currentLiveOffsetMs.coerceAtLeast(0L)
            }
            val pos = currentPositionMs.coerceAtLeast(0L)
            if (durationMs != C.TIME_UNSET && durationMs > 0L && durationMs > pos) {
                return (durationMs - pos).coerceAtLeast(0L)
            }
            if (bufferedPositionMs != C.TIME_UNSET && bufferedPositionMs > pos) {
                return (bufferedPositionMs - pos).coerceAtLeast(0L)
            }
            return 0L
        }

        internal fun planJumpToLiveEdge(
            isDynamicLiveWindow: Boolean,
            isSeekable: Boolean,
            isReady: Boolean,
            currentPositionMs: Long,
            bufferedPositionMs: Long,
            pausedDurationMs: Long = 0L,
        ): LiveEdgeJumpAction {
            if (isDynamicLiveWindow) return LiveEdgeJumpAction.SEEK_DEFAULT
            val pos = currentPositionMs.coerceAtLeast(0L)
            val target = (bufferedPositionMs - 500L).coerceAtLeast(pos)
            return when {
                pausedDurationMs >= 4_000L &&
                    (!isSeekable || bufferedPositionMs == C.TIME_UNSET || (bufferedPositionMs - pos) < pausedDurationMs - 4_000L) ->
                    LiveEdgeJumpAction.REPREPARE
                isSeekable && bufferedPositionMs != C.TIME_UNSET && target > pos + 500L ->
                    LiveEdgeJumpAction.SEEK_TO_BUFFERED_HEAD
                isReady && bufferedPositionMs != C.TIME_UNSET && (bufferedPositionMs - pos) <= 4_000L ->
                    LiveEdgeJumpAction.RESUME_AT_EDGE
                else -> LiveEdgeJumpAction.REPREPARE
            }
        }

        private val STANDARD_RATES = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 50f, 59.94f, 60f, 119.88f, 120f)

        fun snapStandardRefreshRate(rawFps: Float): Float {
            if (rawFps <= 1f || rawFps.isNaN()) return 0f
            var best = 0f
            var bestDiff = Float.MAX_VALUE
            for (cand in STANDARD_RATES) {
                val d = abs(rawFps - cand)
                if (d < bestDiff) {
                    bestDiff = d
                    best = cand
                }
            }
            return if (bestDiff <= 0.6f) best else rawFps.coerceIn(15f, 240f)
        }

        fun isSmbIoError(error: Throwable?): Boolean {
            if (error == null) return false
            if (error is PlaybackException &&
                error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                )
            ) {
                return true
            }
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is IOException || cur is SMBApiException || cur is SMBRuntimeException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        @JvmOverloads
        fun classifyErrorCode(error: Throwable?, isMultiView: Boolean = false): PlaybackErrorCode = when {
            error == null -> PlaybackErrorCode.NONE
            com.dialbird.app.data.ingest.CredentialTransportException.find(error) != null -> PlaybackErrorCode.TRANSPORT_BLOCKED
            isCodecResourceExhausted(error, isMultiView = isMultiView) -> PlaybackErrorCode.CODEC_EXHAUSTED
            else -> PlaybackErrorCode.UNAVAILABLE
        }

        fun httpResponse(error: Throwable?): HttpDataSource.InvalidResponseCodeException? {
            var cause = error
            repeat(12) {
                val current = cause ?: return null
                if (current is HttpDataSource.InvalidResponseCodeException) return current
                cause = current.cause
            }
            return null
        }

        fun extractHttpStatusCode(error: Throwable?): Int? = httpResponse(error)?.responseCode

        internal fun isOriginPolicyBlock(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(12).any {
                it is IOException && it.message?.startsWith("Blocked ", ignoreCase = true) == true
            }

        fun isUnrecognizedFormatError(error: Throwable?): Boolean {
            var cur = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is UnrecognizedInputFormatException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        fun isAudioDecoderError(error: PlaybackException): Boolean {
            if (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
            ) {
                return true
            }
            if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
            ) {
                val renderer = error as? ExoPlaybackException
                when (MimeTypes.getTrackType(renderer?.rendererFormat?.sampleMimeType)) {
                    C.TRACK_TYPE_VIDEO -> return false
                    C.TRACK_TYPE_AUDIO -> return true
                }
                val msg = buildString {
                    var c: Throwable? = error
                    var d = 0
                    while (c != null && d < 6) {
                        append(c.message.orEmpty()).append(' ')
                        c = c.cause
                        d++
                    }
                }.lowercase(Locale.US)
                if ("video/" in msg || "videorenderer" in msg) return false
                if ("audio" in msg || "ac3" in msg || "ec-3" in msg || "truehd" in msg || "atmos" in msg || "mp2" in msg) {
                    return true
                }
            }
            return false
        }

        fun isDecoderFailure(error: Throwable?): Boolean {
            val pex = error as? PlaybackException ?: return false
            return pex.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                isAudioDecoderError(pex) ||
                isCodecResourceExhausted(pex)
        }

        @JvmOverloads
        fun isCodecResourceExhausted(error: Throwable?, isMultiView: Boolean = false): Boolean {
            if (error == null) return false
            val pex = error as? PlaybackException
            return isCodecResourceExhausted(
                error = error,
                errorCode = pex?.errorCode,
                isAudioError = pex != null && isAudioDecoderError(pex),
                isHttpError = httpResponse(error) != null,
                isMultiView = isMultiView,
            )
        }

        internal fun isCodecResourceExhausted(
            error: Throwable?,
            errorCode: Int?,
            isAudioError: Boolean,
            isHttpError: Boolean,
            isMultiView: Boolean = false,
        ): Boolean {
            if (error == null) return false
            val isDecoderInitFailed = errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
            val isDecoderErrorCode = errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is MediaCodec.CodecException) {
                    if (cur.isTransient ||
                        cur.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
                        cur.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED
                    ) {
                        return true
                    }
                    val diag = runCatching { cur.diagnosticInfo }.getOrNull().orEmpty()
                    if (hasResourceExhaustionDiagnostic(diag) || hasResourceExhaustionDiagnostic(cur.message.orEmpty())) {
                        return true
                    }
                } else if (cur is IllegalStateException && isDecoderInitFailed && !isAudioError) {
                    return true
                } else if (cur is OutOfMemoryError && !isHttpError && !isAudioError) {
                    return true
                }
                if (!isHttpError && !isAudioError) {
                    val isCodecOrMv = isDecoderErrorCode ||
                        isMultiView ||
                        cur is IllegalStateException ||
                        cur::class.java.simpleName.contains("Codec", ignoreCase = true) ||
                        cur::class.java.simpleName.contains("Decoder", ignoreCase = true)
                    if (isCodecOrMv && hasResourceExhaustionDiagnostic(cur.message.orEmpty())) {
                        return true
                    }
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        private fun hasResourceExhaustionDiagnostic(text: String): Boolean {
            if (text.isBlank()) return false
            val lower = text.lowercase(Locale.US)
            return "no_memory" in lower ||
                "no memory" in lower ||
                "out of memory" in lower ||
                "decoder oom" in lower ||
                "codec oom" in lower ||
                "insufficient" in lower ||
                "reclaimed" in lower ||
                "no_more_instances" in lower ||
                "max concurrent" in lower ||
                "omx_errorinsufficientresources" in lower ||
                ("resource" in lower && ("exhaust" in lower || "unavailable" in lower || "busy" in lower || "limit" in lower)) ||
                ("too many" in lower && ("codec" in lower || "decoder" in lower || "instance" in lower))
        }

        internal fun isMedia3PinnedForCodecStepDown(
            slotIndex: Int,
            isMultiView: Boolean,
            request: ResolvedPlaybackRequest?,
            engineConfig: PlayerEngineConfig,
        ): Boolean {
            if (isMultiView || slotIndex != 0) return true
            val drm = request?.drmConfig
            if (drm != null && drm.scheme != DrmScheme.NONE) return true
            val effectivePref = if (request != null && request.preferredEngine != PlaybackEnginePreference.AUTO) {
                request.preferredEngine
            } else {
                engineConfig.playbackEnginePreference
            }
            return effectivePref != PlaybackEnginePreference.AUTO
        }

        internal fun nextResolutionStepDownTier(
            currentTier: VideoResolutionTier?,
            observedHeight: Int = 0,
            isMultiView: Boolean = false,
            displayMaxHeight: Int = 0,
        ): VideoResolutionTier? {
            if (currentTier != null) {
                val tiers = VideoResolutionTier.entries
                val nextIdx = currentTier.ordinal + 1
                return if (nextIdx < tiers.size) tiers[nextIdx] else null
            }
            val effectiveHeight = when {
                observedHeight > 0 -> observedHeight
                isMultiView -> 1080
                displayMaxHeight > 0 -> displayMaxHeight
                else -> 2160
            }
            return when {
                effectiveHeight > 2160 -> VideoResolutionTier.UHD_2160P
                effectiveHeight > 1080 -> VideoResolutionTier.FHD_1080P
                effectiveHeight > 720 -> VideoResolutionTier.HD_720P
                effectiveHeight > 480 -> VideoResolutionTier.SD_480P
                else -> null
            }
        }

        internal fun resolveCodecStepDownResumePositionMs(
            isLive: Boolean,
            currentPositionMs: Long,
            lastPositionMs: Long,
            lastStartPositionMs: Long,
        ): Long {
            if (isLive) return C.TIME_UNSET
            if (currentPositionMs > 0L) return currentPositionMs
            if (lastPositionMs > 0L) return lastPositionMs
            if (lastStartPositionMs > 0L) return lastStartPositionMs
            return C.TIME_UNSET
        }

        internal suspend fun materializePortalRequest(
            request: ResolvedPlaybackRequest,
        ): Result<ResolvedPlaybackRequest> {
            if (request.resolvePortalLink == null && request.resolvePortalLinkSuspend == null) {
                return Result.success(request)
            }
            return com.dialbird.app.data.config.runSuspendCatching {
                com.dialbird.app.data.ingest.SyncRequests.run { request.materializeAsync() }
            }
        }
    }
}
