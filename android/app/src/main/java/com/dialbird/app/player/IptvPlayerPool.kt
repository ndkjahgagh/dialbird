package com.dialbird.app.player

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioManager
import android.media.AudioTrack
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
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.session.MediaSession
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.SmbSessionPool
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.suyashbelekar.exoplayerhdrutils.video.transformers.TransformStrategy
import io.github.peerless2012.ass.media.AssHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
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
    internal val context: Context
        get() = appContext

    init {
        registerActivePool(this)
    }

    internal interface SlotEventObserver {
        fun onSlotUpdated(slotIndex: Int) = Unit
        fun onSlotError(slotIndex: Int, errorCode: PlaybackErrorCode, message: String?) = Unit
        fun onSlotRemoved(slotIndex: Int) = Unit
    }

    internal val slotEventObservers = CopyOnWriteArrayList<SlotEventObserver>()

    internal fun addSlotEventObserver(observer: SlotEventObserver) {
        slotEventObservers.addIfAbsent(observer)
    }

    internal fun removeSlotEventObserver(observer: SlotEventObserver) {
        slotEventObservers.remove(observer)
    }

    internal fun notifySlotUpdated(slotIndex: Int) {
        slotEventObservers.forEach { it.onSlotUpdated(slotIndex) }
    }

    internal fun notifySlotError(slotIndex: Int, errorCode: PlaybackErrorCode, message: String?) {
        slotEventObservers.forEach { it.onSlotError(slotIndex, errorCode, message) }
    }

    internal class InMemoryPlaybackCookieJar : DialbirdMediaSourceFactory.DialbirdInMemoryPlaybackCookieJar()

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

    internal class FailFastLoadErrorHandlingPolicy(
        maxRetryCount: Int,
        retryDelayMs: Long,
        useJitteredBackoff: Boolean = false,
    ) : DialbirdMediaSourceFactory.DialbirdFailFastLoadErrorHandlingPolicy(maxRetryCount, retryDelayMs, useJitteredBackoff)

    private val playbackCookieJar = InMemoryPlaybackCookieJar()

    internal val sharedOkHttpClient: OkHttpClient by lazy {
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

    private val smbMedia3PoolLock = Any()
    @Volatile
    private var smbMedia3PoolInstance: SmbSessionPool? = null

    /** `P57`: Shared idle SMB2/SMB3 read session pool for Media3 seeks across Plex SMB and DVR SMB. */
    internal fun getOrCreateSmbMedia3SessionPool(): SmbSessionPool {
        smbMedia3PoolInstance?.let { return it }
        return synchronized(smbMedia3PoolLock) {
            smbMedia3PoolInstance ?: SmbSessionPool(
                idleTtlMs = 20_000L,
                maxIdlePerRoute = 2,
                maxTotalIdle = 4,
            ).also { smbMedia3PoolInstance = it }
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

    internal val slotBitstreamForceFailed = HashMap<Int, Boolean>()
    internal val slotTunnelingFailed = HashMap<Int, Boolean>()
    internal val slotHdrFallbackAttempted = HashMap<Int, Boolean>()
    internal val slotStripHdr10Plus = HashMap<Int, Boolean>()
    internal val slotHdrForceMode = HashMap<Int, DoviProfile7Mode>()
    internal val slotAudioGainPercentMap = HashMap<Int, AtomicInteger>()
    private val slotLastAudioSignature = HashMap<Int, String>()

    private val lifecycleLock = Any()
    private val slotLifecycleCoordinator = SlotLifecycleCoordinator()
    private val pendingStaggeredReleaseRunnables = CopyOnWriteArrayList<Runnable>()

    private val audioSyncOffsetUs = AtomicLong(0L)
    private val captionOffsetUs = AtomicLong(0L)
    private val broadcastLoudnessModeRef = AtomicReference(BroadcastLoudnessMode.OFF)

    @Volatile
    internal var latestAudioCapabilitiesSig: Int = 0
    @Volatile
    internal var latestBluetoothAudioActive: Boolean = false
    @Volatile
    internal var audioCapabilitiesReceiver: AudioCapabilitiesReceiver? = null
    @Volatile
    internal var audioDeviceCallback: AudioDeviceCallback? = null
    @Volatile
    internal var audioReceiverRegistered = false
    @Volatile
    internal var poolReleased = false
    internal val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    internal var pendingAudioReceiverRunnable: Runnable? = null
    @Volatile
    internal var pendingAudioHotplugRunnable: Runnable? = null
    @Volatile
    private var boundAssOverlayController: AssOverlayController? = null
    @Volatile
    internal var lastMultiViewLayoutParams: MultiViewLayoutSnapshot? = null
    @Volatile
    private var poolScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    internal data class MultiViewLayoutSnapshot(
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
        val requestedPreferExtensionAudio: Boolean = preferExtensionAudio,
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
        @Volatile internal var automaticSoftwareRetry: Boolean = false
        internal val forceTemporalDecimation: Boolean
            get() = thermalForceDecimation || dropBurstForceDecimation
        @Volatile internal var hlsDiscontinuityStallSeen: Boolean = false
        @Volatile internal var lastAspectMode: VideoAspectMode = VideoAspectMode.FIT
        internal var transport: ViewerTransport? = null
        @Volatile internal var lastEngineConfig: PlayerEngineConfig = PlayerEngineConfig()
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
        internal val gridAudio = MultiViewAudioPolicy()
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
        internal var multiViewHfrRecovery = MultiViewHfrRecovery()
        internal val uhdFrameRateRecovery = UhdFrameRateRecovery()
        internal val seekCoalescer = SeekCoalescer()
        internal val audioTrackStallDetector = AudioTrackStallDetector()
        internal var audioStallRecovery = AudioStallRecovery()
        internal var pendingSeekRunnable: Runnable? = null
        internal var scrubbingOffRunnable: Runnable? = null
        internal var blackScreenWatchdogRunnable: Runnable? = null
        internal var frameWatchdog: Runnable? = null
        internal var tileNoFrameRunnable: Runnable? = null
        internal var pendingRestoredAudioHint: SavedTrackSelectionHint? = null
        internal var pendingRestoredTextHint: SavedTrackSelectionHint? = null
        internal var renderedSurface: android.view.Surface? = null
        internal var tileView: WeakReference<View>? = null
        internal val tileOutput = Media3TileOutput()
        internal var videoOutputGuard = VideoOutputGuard(
            stallTimeoutMs = if (isMultiViewMode) MULTI_VIEW_STALL_TIMEOUT_MS else VideoOutputGuard.DEFAULT_STALL_TIMEOUT_MS,
        )
        internal val tileLivenessTracker = TileLivenessTracker()
        internal val fpsCollapseDetector = SustainedFpsCollapseDetector()
        internal var lastAudioSinkRef: AudioSink? = null
        internal val zapDecoders = ZapDecoderRetention { player.setForegroundMode(it) }
        internal var activeSpatializerSkipDownmix: Boolean = false
    }

    internal val slots = ConcurrentHashMap<Int, ManagedSlot>()
    private val multiViewAvcBudget = MultiViewAvcBudget()
    internal var focusedAudioSlot = 0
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
    internal val mediaAudioAttributes = buildSlotAudioAttributes(passthroughActive = false, stereoDownmix = false)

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
            controller.updateCaptionOffsetMs(captionOffsetUs.get() / 1_000L)
            slots[0]?.assHandler?.let { handler ->
                controller.bindAssHandler(handler)
            }
        }
    }

    internal fun ensureAudioCapabilitiesReceiver() =
        ext_ensureAudioCapabilitiesReceiver()

    internal fun cancelPendingAudioHotplug() =
        ext_cancelPendingAudioHotplug()

    internal fun onAudioDeviceTopologyChanged() =
        ext_onAudioDeviceTopologyChanged()

    internal fun scheduleAudioHotplugRenegotiation(newSig: Int, btActive: Boolean) =
        ext_scheduleAudioHotplugRenegotiation(newSig, btActive)

    internal fun resolveHotplugOrRebuildResumePositionMs(slot: ManagedSlot): Long =
        ext_resolveHotplugOrRebuildResumePositionMs(slot)

    internal fun renegotiateActiveSlotsOnAudioHotplug() =
        ext_renegotiateActiveSlotsOnAudioHotplug()

    internal fun refreshAudioOffloadForAllSlots() =
        ext_refreshAudioOffloadForAllSlots()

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

    fun stopStream(slot: ManagedSlot, clearItems: Boolean = true) =
        stopStream(slot, clearItems, keepDecoders = false)

    private fun stopStream(slot: ManagedSlot, clearItems: Boolean, keepDecoders: Boolean) {
        val renderedFrame = slot.firstFrameRendered
        slot.prepGen++
        cancelBlackScreenWatchdog(slot)
        cancelFrameWatchdog(slot)
        cancelTileNoFirstFrameWatchdog(slot)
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
        slot.multiViewHfrRecovery = MultiViewHfrRecovery()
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
            NativeSubtitleCueBridge.clearIfOwner(this)
            if (slot.assHandler != null) {
                boundAssOverlayController?.clear()
            }
        }
        slot.player.playWhenReady = false
        // The stream itself closes either way. Only the fate of idle decoders differs.
        if (keepDecoders) slot.zapDecoders.begin(renderedFrame) else slot.zapDecoders.end()
        slot.player.stop()
        if (clearItems) slot.player.clearMediaItems()
        if (!slot.isMultiViewMode) {
            slot.uhdFrameRateRecovery.reset(
                slot.trackSelector.parameters.maxVideoFrameRate, slot.currentResolutionTier?.maxFps,
            )?.let { limit ->
                slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                    .setMaxVideoFrameRate(limit).build()
            }
        }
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
        synchronized(smbMedia3PoolLock) {
            runCatching { smbMedia3PoolInstance?.close() }
            smbMedia3PoolInstance = null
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

    private var underMemoryPressure = false

    private val clearTrimMemoryRunnable = Runnable {
        clearMemoryPressureInternal()
    }

    private val externalLoadControlRefs = mutableListOf<java.lang.ref.WeakReference<DynamicAdaptiveLoadControl>>()

    internal fun registerExternalLoadControl(loadControl: DynamicAdaptiveLoadControl) {
        synchronized(externalLoadControlRefs) {
            externalLoadControlRefs.removeAll { it.get() == null || it.get() === loadControl }
            externalLoadControlRefs.add(java.lang.ref.WeakReference(loadControl))
        }
    }

    private fun snapshotExternalLoadControls(): List<DynamicAdaptiveLoadControl> = synchronized(externalLoadControlRefs) {
        externalLoadControlRefs.removeAll { it.get() == null }
        externalLoadControlRefs.mapNotNull { it.get() }
    }

    private fun clearMemoryPressureInternal() {
        if (poolReleased) return
        underMemoryPressure = false
        mainHandler.removeCallbacks(clearTrimMemoryRunnable)
        for (slot in slots.values) {
            if (!slot.released) {
                slot.loadControl.clearMemoryPressure()
            }
        }
        for (lc in snapshotExternalLoadControls()) {
            lc.clearMemoryPressure()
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
            underMemoryPressure = level > 0
            for (slot in slots.values) {
                if (!slot.released) {
                    if (underMemoryPressure) slot.zapDecoders.end()
                    slot.loadControl.shedBuffersForMemoryPressure(level)
                }
            }
            for (lc in snapshotExternalLoadControls()) {
                lc.shedBuffersForMemoryPressure(level)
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
                for (slot in slots.values) {
                    if (slot.released || !slot.isMultiViewMode) continue
                    val isSecondary = !slot.isPrimaryOrFocusedMultiViewTile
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

    fun getSlot(slotIndex: Int): ManagedSlot? = slots[slotIndex]

    fun updateAudioSyncOffsetMs(offsetMs: Int) {
        audioSyncOffsetUs.set(offsetMs.coerceIn(-1000, 1000) * 1_000L)
    }

    fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        broadcastLoudnessModeRef.set(mode)
    }

    fun setAudioGainPercent(slotIndex: Int, percent: Int) =
        ext_setAudioGainPercent(slotIndex, percent)

    internal fun releaseLoudnessEnhancer(slot: ManagedSlot) =
        ext_releaseLoudnessEnhancer(slot)

    internal fun applyLoudnessEnhancerForSlot(slot: ManagedSlot, audioSessionId: Int) =
        ext_applyLoudnessEnhancerForSlot(slot, audioSessionId)

    fun updateCaptionOffsetMs(offsetMs: Long) {
        val bounded = offsetMs.coerceIn(-10_000L, 10_000L)
        captionOffsetUs.set(bounded * 1_000L)
        boundAssOverlayController?.updateCaptionOffsetMs(bounded)
    }

    internal fun buildRenderersFactory(
        config: PlayerEngineConfig,
        isMultiView: Boolean,
        routingPlan: DialbirdAudioRoutingPlan,
        bitstreamForceFailed: Boolean = false,
        bluetoothAudioActive: Boolean = false,
        syncOffsetRef: AtomicLong = audioSyncOffsetUs,
        gainPercentProvider: () -> Int = { config.clampedAudioGainPercent },
        enableLowLatencyProvider: () -> Boolean = { false },
        singleLiveTsProvider: () -> Boolean = { false },
        changingChannelProvider: () -> Boolean = { false },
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
        avcBudget = multiViewAvcBudget,
        automaticSoftwareRetry = { slots[slotIndex]?.automaticSoftwareRetry == true },
        tileCountProvider = {
            // The renderer survives layout changes. Read the latest in-place slot config.
            slots[slotIndex]?.lastEngineConfig?.multiViewTileCount ?: config.multiViewTileCount
        },
        syncOffsetRef = syncOffsetRef,
        captionOffsetUsRef = captionOffsetUs,
        broadcastLoudnessModeProvider = { broadcastLoudnessModeRef.get() },
        gainPercentProvider = gainPercentProvider,
        enableLowLatencyProvider = enableLowLatencyProvider,
        singleLiveTsProvider = singleLiveTsProvider,
        changingChannelProvider = changingChannelProvider,
        isPrimaryOrFocusedTileProvider = {
            slots[slotIndex]?.isPrimaryOrFocusedMultiViewTile
                ?: isMultiViewVideoPrimary(slotIndex, lastMultiViewLayoutParams?.focusedSlotIndex, focusedAudioSlot)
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
        isExternalPartGrowingProvider: () -> Boolean = isGrowingProvider,
    ): ExoPlayer =
        ext_createSavedRecordingPlayer(
            config = config,
            smbDataSourceFactory = smbDataSourceFactory,
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
            allowPrivateLan = allowPrivateLan,
            isExternalPartGrowingProvider = isExternalPartGrowingProvider,
        )

    fun createSavedRecordingDataSourceFactory(
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
        allowPrivateLan: Boolean = false,
        isExternalPartGrowingProvider: () -> Boolean = isGrowingProvider,
    ): DataSource.Factory =
        ext_createSavedRecordingDataSourceFactory(
            smbDataSourceFactory = smbDataSourceFactory,
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
            allowPrivateLan = allowPrivateLan,
            isExternalPartGrowingProvider = isExternalPartGrowingProvider,
        )

    internal fun renegotiateSlotInPlaceForAudioChange(
        slotIndex: Int,
        updatedConfig: PlayerEngineConfig,
    ) =
        ext_renegotiateSlotInPlaceForAudioChange(slotIndex, updatedConfig)

    internal data class SavedTrackSelectionHint(
        val language: String?,
        val label: String?,
        val roleFlags: Int,
        val sampleMimeType: String?,
        val accessibilityChannel: Int,
    )

    internal data class SavedTrackSelectionSnapshot(
        val overrides: Map<androidx.media3.common.TrackGroup, TrackSelectionOverride>,
        val audioHint: SavedTrackSelectionHint?,
        val textHint: SavedTrackSelectionHint?,
        val subtitlesDisabled: Boolean,
    )

    internal fun captureTrackSelectionSnapshot(slot: ManagedSlot): SavedTrackSelectionSnapshot {
        val overrides = runCatching { slot.trackSelector.parameters.overrides }.getOrDefault(emptyMap())
        val tracks = runCatching { slot.player.currentTracks }.getOrNull()
        fun selectedHint(trackType: Int): SavedTrackSelectionHint? {
            if (tracks == null) return null
            for (group in tracks.groups) {
                if (group.type != trackType) continue
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val fmt = group.getTrackFormat(i)
                        return SavedTrackSelectionHint(
                            language = fmt.language,
                            label = fmt.label,
                            roleFlags = fmt.roleFlags,
                            sampleMimeType = fmt.sampleMimeType,
                            accessibilityChannel = fmt.accessibilityChannel,
                        )
                    }
                }
            }
            return null
        }
        val hasAudioOverride = overrides.values.any { it.type == C.TRACK_TYPE_AUDIO }
        val hasTextOverrideOrSelected = !slot.subtitlesDisabled && (
            overrides.values.any { it.type == C.TRACK_TYPE_TEXT } ||
                tracks?.isTypeSelected(C.TRACK_TYPE_TEXT) == true
            )
        return SavedTrackSelectionSnapshot(
            overrides = LinkedHashMap(overrides),
            audioHint = if (hasAudioOverride) selectedHint(C.TRACK_TYPE_AUDIO) else null,
            textHint = if (hasTextOverrideOrSelected) selectedHint(C.TRACK_TYPE_TEXT) else null,
            subtitlesDisabled = slot.subtitlesDisabled,
        )
    }

    internal fun applyTrackSelectionSnapshot(slot: ManagedSlot, snapshot: SavedTrackSelectionSnapshot) {
        if (snapshot.overrides.isNotEmpty()) {
            val builder = slot.trackSelector.buildUponParameters()
            for (override in snapshot.overrides.values) {
                if (snapshot.subtitlesDisabled && override.type == C.TRACK_TYPE_TEXT) continue
                builder.addOverride(override)
            }
            slot.trackSelector.parameters = builder.build()
        }
        slot.pendingRestoredAudioHint = snapshot.audioHint
        slot.pendingRestoredTextHint = if (snapshot.subtitlesDisabled) null else snapshot.textHint
    }

    internal fun maybeRestorePendingTrackHints(slot: ManagedSlot, tracks: Tracks) {
        fun restoreHint(hint: SavedTrackSelectionHint, trackType: Int): Boolean {
            if (!tracks.containsType(trackType)) return false
            var bestGroup: Tracks.Group? = null
            var bestIdx = -1
            var bestScore = 0
            for (group in tracks.groups) {
                if (group.type != trackType) continue
                for (i in 0 until group.length) {
                    if (!group.isTrackSupported(i)) continue
                    val fmt = group.getTrackFormat(i)
                    var score = 0
                    if (!hint.language.isNullOrBlank() && hint.language.equals(fmt.language, ignoreCase = true)) score += 4
                    if (!hint.label.isNullOrBlank() && hint.label.equals(fmt.label, ignoreCase = true)) score += 4
                    if (!hint.sampleMimeType.isNullOrBlank() && hint.sampleMimeType.equals(fmt.sampleMimeType, ignoreCase = true)) score += 2
                    if (hint.roleFlags != 0 && hint.roleFlags == fmt.roleFlags) score += 2
                    if (hint.accessibilityChannel != Format.NO_VALUE && hint.accessibilityChannel == fmt.accessibilityChannel) score += 3
                    if (score > bestScore) {
                        bestScore = score
                        bestGroup = group
                        bestIdx = i
                    }
                }
            }
            val matchedGroup = bestGroup ?: return true
            if (bestIdx >= 0 && !matchedGroup.isTrackSelected(bestIdx)) {
                val builder = slot.trackSelector.buildUponParameters()
                    .clearOverridesOfType(trackType)
                    .addOverride(TrackSelectionOverride(matchedGroup.mediaTrackGroup, bestIdx))
                if (trackType == C.TRACK_TYPE_TEXT) {
                    builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                }
                slot.trackSelector.parameters = builder.build()
            }
            return true
        }
        slot.pendingRestoredAudioHint?.let { hint ->
            if (restoreHint(hint, C.TRACK_TYPE_AUDIO)) {
                slot.pendingRestoredAudioHint = null
            }
        }
        if (!slot.subtitlesDisabled) {
            slot.pendingRestoredTextHint?.let { hint ->
                if (restoreHint(hint, C.TRACK_TYPE_TEXT)) {
                    slot.pendingRestoredTextHint = null
                }
            }
        } else {
            slot.pendingRestoredTextHint = null
        }
    }

    internal fun rebuildAndReplay(
        slot: ManagedSlot,
        updatedConfig: PlayerEngineConfig = slot.lastEngineConfig,
        preferExtensionAudio: Boolean = slot.requestedPreferExtensionAudio,
        isMultiView: Boolean = slot.isMultiViewMode,
        resumePositionMs: Long = resolveHotplugOrRebuildResumePositionMs(slot),
    ): Boolean =
        ext_rebuildAndReplay(slot, updatedConfig, preferExtensionAudio, isMultiView, resumePositionMs)

    internal fun scheduleBlackScreenWatchdog(slot: ManagedSlot) =
        ext_scheduleBlackScreenWatchdog(slot)

    internal fun cancelBlackScreenWatchdog(slot: ManagedSlot) =
        ext_cancelBlackScreenWatchdog(slot)

    internal fun cancelFrameWatchdog(slot: ManagedSlot) =
        ext_cancelFrameWatchdog(slot)

    internal fun cancelTileNoFirstFrameWatchdog(slot: ManagedSlot) =
        SlotWatchdogController.cancelTileNoFirstFrameWatchdog(mainHandler, slot)

    internal fun newVideoOutputGuard(isMultiView: Boolean): VideoOutputGuard =
        ext_newVideoOutputGuard(isMultiView)

    internal fun watchVideoOutput(slot: ManagedSlot) =
        ext_watchVideoOutput(slot)

    internal fun scheduleTileNoFirstFrameWatchdog(slot: ManagedSlot) =
        ext_scheduleTileNoFirstFrameWatchdog(slot)

    internal fun escalateMultiViewTileToSoftwareDecoder(slot: ManagedSlot): Boolean =
        ext_escalateMultiViewTileToSoftwareDecoder(slot)

    internal fun buildAudioSettingKey(config: PlayerEngineConfig): String =
        ext_buildAudioSettingKey(config)

    internal fun computeAudioPipelineSignature(
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        config: PlayerEngineConfig,
        btActive: Boolean,
        bitstreamForceFailed: Boolean,
    ): String =
        ext_computeAudioPipelineSignature(isMultiView, preferExtensionAudio, config, btActive, bitstreamForceFailed)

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
            preferExtensionAudio = slot.requestedPreferExtensionAudio,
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
        val tunnelingAllowed = slot.player.playbackParameters.speed == 1f && slotTunnelingFailed[slotIndex] != true &&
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
        val forceLocalPcmForDsp = !isMultiView &&
            (config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
                config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT)
        val effectiveAudioCaps = DialbirdAudioCapabilities.buildEffectiveAudioCapabilities(
            context = context,
            config = config,
            bitstreamForceFailed = bitstreamForceFailed,
            audioAttributes = mediaAudioAttributes,
            forceLocalPcmForDsp = forceLocalPcmForDsp || isMultiView,
        )
        val hasPassthroughCaps = DialbirdAudioCapabilities.supportsAnyEncodedBitstream(effectiveAudioCaps)
        val routingPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
            config = config,
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
            bitstreamForceFailed = bitstreamForceFailed,
            bluetoothAudioActive = btActive,
            skipDownmixForSpatializer = skipDownmixForSpatializer,
            hasPassthroughCapabilities = hasPassthroughCaps,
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
                // Watchdog rebuilds reapply their retry marker before preparing the item.
                existing.automaticSoftwareRetry = false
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
            singleLiveTsProvider = {
                val cur = slots[slotIndex]
                cur != null && cur.trackedAudio === trackedAudio && cur.isLiveStream &&
                    !cur.isMultiViewMode && cur.currentFormat == StreamFormat.PROGRESSIVE_TS
            },
            changingChannelProvider = { slots[slotIndex]?.zapDecoders?.active == true },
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
                    // M143: Classify AudioTrack stalls by actual platform AudioTrack output encoding
                    // so a benign PCM stall never permanently disables bitstream passthrough.
                    val isEncodedOutput = runCatching {
                        !DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(stalledTrack.audioFormat)
                    }.getOrDefault(false)
                    if (isEncodedOutput && !cur.bitstreamForceFailed) {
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
            // M166: Do not auto-pause Multi-View tiles on ACTION_AUDIO_BECOMING_NOISY; Multi-View
            // has no per-tile pause UI and unplugging headphones would otherwise freeze every tile.
            .setHandleAudioBecomingNoisy(!isMultiView)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .experimentalSetForegroundModeTimeoutMs(ZapDecoderRetention.RELEASE_TIMEOUT_MS)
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
            requestedPreferExtensionAudio = preferExtensionAudio,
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
            isPrimaryOrFocusedMultiViewTile = !isMultiView ||
                isMultiViewVideoPrimary(slotIndex, lastMultiViewLayoutParams?.focusedSlotIndex, focusedAudioSlot)
            previousVideoGuard?.let { videoOutputGuard = it }
            previousAudioRecovery?.let { audioStallRecovery = it }
            loudnessProcessor = createdLoudnessProcessor
            lastAudioSinkRef = createdAudioSink
            this.trackedAudio = trackedAudio
            this.assHandler = assHandler
            this.activeSpatializerSkipDownmix = routingPlan.skipDownmixForSpatializer
        }

        attachSlotListeners(slotIndex, managed, player)

        // Mute before preparation. Once tracks are known, only four-way video grids also
        // suspend decoding of the secondary audio tracks. Radio needs its audio clock.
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

    internal fun attachSlotListeners(
        slotIndex: Int,
        managed: ManagedSlot,
        player: ExoPlayer,
    ) =
        ext_attachSlotListeners(slotIndex, managed, player)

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

    private fun canKeepDecoders(
        slot: ManagedSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean,
    ): Boolean {
        fun ResolvedPlaybackRequest.isProtected() = drmConfig != null && drmConfig?.scheme != DrmScheme.NONE
        val state = slot.player.playbackState
        return slot.zapDecoders.canRetain(
            ZapDecoderConditions(
                isNewChannel = channelId != slot.currentChannelId,
                wasLive = slot.isLiveStream,
                isLive = isLive,
                isMultiView = slot.isMultiViewMode,
                tunneling = slot.tunnelingActive,
                backgroundAudioOnly = isBackgroundAudioOnly,
                hdr = detectHdrFormat(slot.player.videoFormat) != "SDR",
                drm = request.isProtected() || slot.lastPlaybackRequest?.isProtected() == true,
                playbackFailed = slot.player.playerError != null,
                decoderTrouble = slot.videoOutputGuard.attemptedRestart || slot.codecRetryAttempted ||
                    slot.currentResolutionTier != null,
                memoryPressure = underMemoryPressure,
                playing = state == Player.STATE_BUFFERING || state == Player.STATE_READY,
                renderedFrame = slot.firstFrameRendered,
            ),
        )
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
        stopStream(slot, clearItems = true, keepDecoders = canKeepDecoders(slot, channelId, request, isLive))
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
        // A tune clears the old stream's drop history, but the device may still be hot.
        slot.thermalForceDecimation = slot.isMultiViewMode && !slot.isPrimaryOrFocusedMultiViewTile &&
            cachedThermalStatus(context) >= PowerManager.THERMAL_STATUS_SEVERE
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
            slot.pendingRestoredAudioHint = null
            slot.pendingRestoredTextHint = null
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
        // M127: Reset playback speed on live streams OR whenever tuning a different VOD title/episode
        // on a reused ExoPlayer slot so the previous episode's 1.5x speed never leaks into the next.
        if (isLive || isNewChannel) {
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
                slot.zapDecoders.abandonTune(owner = slot) {
                    val msg = AppLocaleContext.wrap(context).getString(R.string.err_provider_conn_limit)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                }
                return
            }
        }
        slot.player.playWhenReady = playWhenReady
        slot.portalJob = poolScope.launch {
            if (quota != null && !ViewerTransport.awaitHandoffForQuota(quota.account, quota.limit)) {
                slot.zapDecoders.abandonTune(owner = slot) {
                    slot.player.playWhenReady = false
                    slot.portalJob = null
                    val msg = AppLocaleContext.wrap(context).getString(R.string.err_prev_stream_closing)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                }
                return@launch
            }
            val resolvedResult = materializePortalRequest(request)
            if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
            val resolved = resolvedResult.getOrElse { err ->
                slot.zapDecoders.abandonTune(owner = slot) {
                    slot.player.playWhenReady = false
                    slot.portalJob = null
                    slot.activeSmbProxyUrl?.let { proxyUrl ->
                        slot.activeSmbProxyUrl = null
                        revokeSmbLoopbackUrl(proxyUrl)
                    }
                    val transportErr = com.dialbird.app.data.ingest.CredentialTransportException.find(err)
                    val localized = AppLocaleContext.wrap(context)
                    if (transportErr != null) {
                        val msg = localized.getString(R.string.err_provider_requires_https)
                        notifySlotError(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                        onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                    } else {
                        val msg = localized.getString(IptvPlayerErrorClassifier.openFailureText(request))
                        notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                        onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    }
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
            val drmManifestFormat = DialbirdMediaSourceFactory.streamFormatFromDrmManifestType(
                effectiveResolved.drmConfig?.manifestType,
            )
            val effectiveFormat = when {
                forcedFormat != StreamFormat.AUTO -> forcedFormat
                drmManifestFormat != null -> drmManifestFormat
                else -> inferredFormat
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
        val tunnel = slotTunnelingFailed[slotIndex] != true && DialbirdAudioSinkWrapper.shouldEnableTunneling(
            config = slot.lastEngineConfig,
            isMultiView = slot.isMultiViewMode,
            isLiveContent = slot.isLiveStream,
            isTvDevice = isTvDevice(context),
            bluetoothAudioActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes),
            playbackSpeed = clamped,
        )
        if (slot.tunnelingActive != tunnel) {
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters().setTunnelingEnabled(tunnel).build()
            slot.tunnelingActive = tunnel
        }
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

    internal fun checkStation(slot: ManagedSlot) {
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
        val drmManifestFormat = DialbirdMediaSourceFactory.streamFormatFromDrmManifestType(
            request.drmConfig?.manifestType,
        )
        val effectiveFormat = when {
            forcedFormat != StreamFormat.AUTO && !isAnySmb -> forcedFormat
            drmManifestFormat != null && !isAnySmb -> drmManifestFormat
            else -> inferredFormat
        }
        slot.currentFormat = effectiveFormat
        // Keep the original request (portal resolver, quota and engine preference) for subsequent rebuilds.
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
            smbSessionPool = getOrCreateSmbMedia3SessionPool(),
        )

        if (!isLive && startPositionMs > 0L) {
            slot.player.setMediaSource(mediaSource, startPositionMs)
        } else {
            slot.player.setMediaSource(mediaSource)
        }
        slot.player.setSeekParameters(if (isLive) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
        slot.player.prepare()
        slot.player.playWhenReady = playWhenReady
        // M128: Arm the 8s no-first-frame watchdog for Multi-View tiles so a silently wedged HW
        // decoder escalates to software decoding instead of spinning in STATE_BUFFERING for 10 min.
        if (slot.isMultiViewMode && playWhenReady) {
            scheduleTileNoFirstFrameWatchdog(slot)
        }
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
    ) =
        ext_updateMultiViewTileVideoCaps(layout, focusedSlotIndex, tileCount, smartScalingEnabled)

    internal fun gridAudioSelectorChange(slot: ManagedSlot, tracks: Tracks): Boolean? {
        if (!slot.isMultiViewMode || slot.released || slots[slot.slotIndex] !== slot) return null
        val layout = lastMultiViewLayoutParams
        return slot.gridAudio.selectorChange(
            layout = layout?.layout,
            count = layout?.tileCount ?: 0,
            audible = slot.slotIndex == focusedAudioSlot,
            backgroundAudioOnly = isBackgroundAudioOnly,
            videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO),
            hasAudio = tracks.containsType(C.TRACK_TYPE_AUDIO),
            audioDisabled = C.TRACK_TYPE_AUDIO in slot.trackSelector.parameters.disabledTrackTypes,
        )
    }

    internal fun refreshGridAudio(slot: ManagedSlot, tracks: Tracks) {
        val disabled = gridAudioSelectorChange(slot, tracks) ?: return
        slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, disabled)
            .build()
    }

    fun setFocusedAudioSlot(focusedSlotIndex: Int) {
        val previous = focusedAudioSlot
        focusedAudioSlot = focusedSlotIndex
        // Relinquish the previous focus owner before asking the newly audible player for focus.
        for ((idx, slot) in slots) {
            if (idx == focusedSlotIndex || slot.released || (slot.isMultiViewMode && idx != previous)) continue
            val attrs = buildSlotAudioAttributes(
                passthroughActive = slot.bitstreamPassthroughActive,
                stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix && !slot.activeSpatializerSkipDownmix,
            )
            slot.player.volume = 0f
            slot.player.setAudioAttributes(attrs, false)
            if (slot.isMultiViewMode) refreshGridAudio(slot, slot.player.currentTracks)
        }
        slots[focusedSlotIndex]?.takeUnless { it.released }?.let { slot ->
            if (slot.isMultiViewMode) refreshGridAudio(slot, slot.player.currentTracks)
            if (previous != focusedSlotIndex || !slot.isMultiViewMode) {
                val attrs = buildSlotAudioAttributes(
                    passthroughActive = slot.bitstreamPassthroughActive,
                    stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix &&
                        !slot.activeSpatializerSkipDownmix,
                )
                slot.player.setAudioAttributes(attrs, true)
            }
            val volume = slot.gridAudio.volume(audible = true, confirmed = slot.audioConfirmed)
            if (slot.player.volume != volume) slot.player.volume = volume
            // M166: If a Multi-View tile was paused by a transient audio-focus/noisy event, resume it.
            if (slot.isMultiViewMode && slot.player.playbackState == Player.STATE_READY && !slot.player.playWhenReady) {
                slot.player.play()
            }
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
            // Keep the chosen language override ready for the next audio focus handoff.
            paramsBuilder.setTrackTypeDisabled(trackType, trackType == C.TRACK_TYPE_AUDIO && slot.gridAudio.suppressed)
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

        internal fun registerActivePool(pool: IptvPlayerPool) {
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
            val list = DeviceMediaCapabilities.getCodecInfos()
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

        internal val STANDARD_RATES = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 50f, 59.94f, 60f, 119.88f, 120f)

        fun snapStandardRefreshRate(rawFps: Float): Float =
            IptvPlayerErrorClassifier.snapStandardRefreshRate(rawFps)

        fun isSmbIoError(error: Throwable?): Boolean =
            IptvPlayerErrorClassifier.isSmbIoError(error)

        fun classifyErrorCode(error: Throwable?, isMultiView: Boolean = false): PlaybackErrorCode =
            IptvPlayerErrorClassifier.classifyErrorCode(error, isMultiView)

        fun httpResponse(error: Throwable?): HttpDataSource.InvalidResponseCodeException? =
            IptvPlayerErrorClassifier.httpResponse(error)

        fun extractHttpStatusCode(error: Throwable?): Int? =
            IptvPlayerErrorClassifier.extractHttpStatusCode(error)

        internal fun isOriginPolicyBlock(error: Throwable): Boolean =
            IptvPlayerErrorClassifier.isOriginPolicyBlock(error)

        fun isUnrecognizedFormatError(error: Throwable?): Boolean =
            IptvPlayerErrorClassifier.isUnrecognizedFormatError(error)

        fun isAudioDecoderError(error: PlaybackException): Boolean =
            IptvPlayerErrorClassifier.isAudioDecoderError(error)

        fun isDecoderFailure(error: Throwable?): Boolean =
            IptvPlayerErrorClassifier.isDecoderFailure(error)

        fun isCodecResourceExhausted(error: Throwable?, isMultiView: Boolean = false): Boolean =
            IptvPlayerErrorClassifier.isCodecResourceExhausted(error, isMultiView)

        internal fun isCodecResourceExhausted(
            error: Throwable?,
            errorCode: Int?,
            isAudioError: Boolean,
            isHttpError: Boolean,
            isMultiView: Boolean = false,
        ): Boolean =
            IptvPlayerErrorClassifier.isCodecResourceExhausted(error, errorCode, isAudioError, isHttpError, isMultiView)

        internal fun isMedia3PinnedForCodecStepDown(
            slotIndex: Int,
            isMultiView: Boolean,
            request: ResolvedPlaybackRequest?,
            engineConfig: PlayerEngineConfig,
        ): Boolean =
            IptvPlayerErrorClassifier.isMedia3PinnedForCodecStepDown(slotIndex, isMultiView, request, engineConfig)

        internal fun nextResolutionStepDownTier(
            currentTier: VideoResolutionTier?,
            observedHeight: Int = 0,
            isMultiView: Boolean = false,
            displayMaxHeight: Int = 0,
        ): VideoResolutionTier? =
            IptvPlayerErrorClassifier.nextResolutionStepDownTier(currentTier, observedHeight, isMultiView, displayMaxHeight)

        internal fun resolveCodecStepDownResumePositionMs(
            isLive: Boolean,
            currentPositionMs: Long,
            lastPositionMs: Long,
            lastStartPositionMs: Long,
        ): Long =
            IptvPlayerErrorClassifier.resolveCodecStepDownResumePositionMs(isLive, currentPositionMs, lastPositionMs, lastStartPositionMs)

        internal suspend fun materializePortalRequest(
            request: ResolvedPlaybackRequest,
        ): Result<ResolvedPlaybackRequest> =
            IptvPlayerErrorClassifier.materializePortalRequest(request)

    }
}
