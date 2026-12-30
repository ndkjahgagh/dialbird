package com.dialbird.app.player

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.session.MediaSession
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.SmbSessionPool
import com.suyashbelekar.exoplayerhdrutils.video.transformers.TransformStrategy
import io.github.peerless2012.ass.media.AssHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Pool of Media3 [ExoPlayer] slots supporting single-view (live/VOD/DRM/SMB/HDR/ASS) and
 * Multi-View (`2x2`, `1+3`, `1+1`, `PiP`) playback.
 *
 * Modular architecture:
 * - [IptvPlayerPoolLifecycle]: slot creation, live settings, renderers factory
 * - [IptvPlayerPoolTeardown]: slot stopping, staggered teardown, memory & thermal throttling
 * - [IptvPlayerPoolPlayback]: playback execution, seeking, live edge, diagnostics, SMB proxy
 * - [IptvPlayerPoolTracks]: track snapshots/hints, overrides, Multi-View grid audio focus
 * - [IptvPlayerPoolTypes]: active pool registry, display/thermal caches & pure companion helpers
 * - [IptvPlayerAudioPolicy], [IptvSlotRebuildController], [IptvSavedRecordingPlayerFactory], [IptvPlayerErrorClassifier]
 * - [DialbirdRenderersFactory], [DialbirdAudioSinkWrapper], [DialbirdMediaSourceFactory], [HdrBitstreamRewriters], [SlotWatchdogController], [DialbirdMediaSessionAdapter]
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
        fun updateProgressiveTsFastCatchup(enabled: Boolean) = delegate.updateProgressiveTsFastCatchup(enabled)
    }

    internal class FailFastLoadErrorHandlingPolicy(
        maxRetryCount: Int,
        retryDelayMs: Long,
        useJitteredBackoff: Boolean = false,
    ) : DialbirdMediaSourceFactory.DialbirdFailFastLoadErrorHandlingPolicy(maxRetryCount, retryDelayMs, useJitteredBackoff)

    internal val playbackCookieJar = InMemoryPlaybackCookieJar()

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

    @Volatile var plexSmbConfigProvider: (() -> PlexConfig?)? = null
    @Volatile var fallbackSmbDvrConfigProvider: (() -> SmbDvrConfig?)? = null
    @Volatile internal var smbPrePlaybackProber: (suspend (String) -> PlexSmbProbeResult)? = null
    internal val smbLoopbackProxyLock = Any()
    @Volatile internal var smbLoopbackProxyInstance: SmbLoopbackHttpProxy? = null
    internal val smbMedia3PoolLock = Any()
    @Volatile internal var smbMedia3PoolInstance: SmbSessionPool? = null

    /** `P57`: Shared idle SMB2/SMB3 read session pool for Media3 seeks across Plex SMB and DVR SMB. */
    internal fun getOrCreateSmbMedia3SessionPool(): SmbSessionPool = ext_getOrCreateSmbMedia3SessionPool()
    internal fun resolvePlexConfigOffMain(): PlexConfig? = ext_resolvePlexConfigOffMain()
    internal fun resolveFallbackSmbDvrConfigOffMain(): SmbDvrConfig? = ext_resolveFallbackSmbDvrConfigOffMain()

    suspend fun probeSmbTargetOffMain(
        uriString: String,
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
    ): PlexSmbProbeResult = ext_probeSmbTargetOffMain(uriString, timeoutMs)

    /**
     * Probes an SMB target off the main thread and registers a bounded localhost Range-streaming
     * proxy route suitable for `libmpv` or HTTP-only consumers, returning `null` if unreachable.
     */
    suspend fun resolveSmbLoopbackUrlOffMain(
        smbUri: String,
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
    ): String? = ext_resolveSmbLoopbackUrlOffMain(smbUri, timeoutMs)

    fun revokeSmbLoopbackUrl(proxyUrl: String?) = ext_revokeSmbLoopbackUrl(proxyUrl)

    internal val slotBitstreamForceFailed = HashMap<Int, Boolean>()
    internal val slotTunnelingFailed = HashMap<Int, Boolean>()
    internal val slotHdrFallbackAttempted = HashMap<Int, Boolean>()
    internal val slotStripHdr10Plus = HashMap<Int, Boolean>()
    internal val slotHdrForceMode = HashMap<Int, DoviProfile7Mode>()
    internal val slotAudioGainPercentMap = HashMap<Int, AtomicInteger>()
    internal val slotLastAudioSignature = HashMap<Int, String>()

    internal val lifecycleLock = Any()
    internal val slotLifecycleCoordinator = SlotLifecycleCoordinator()
    internal val pendingStaggeredReleaseRunnables = CopyOnWriteArrayList<Runnable>()

    internal val audioSyncOffsetUs = AtomicLong(0L)
    internal val captionOffsetUs = AtomicLong(0L)
    internal val broadcastLoudnessModeRef = AtomicReference(BroadcastLoudnessMode.OFF)

    @Volatile internal var latestAudioCapabilitiesSig: Int = 0
    @Volatile internal var latestBluetoothAudioActive: Boolean = false
    @Volatile internal var audioCapabilitiesReceiver: AudioCapabilitiesReceiver? = null
    @Volatile internal var audioDeviceCallback: AudioDeviceCallback? = null
    @Volatile internal var audioReceiverRegistered = false
    @Volatile internal var poolReleased = false
    internal val mainHandler = Handler(Looper.getMainLooper())
    @Volatile internal var pendingAudioReceiverRunnable: Runnable? = null
    @Volatile internal var pendingAudioHotplugRunnable: Runnable? = null
    @Volatile internal var boundAssOverlayController: AssOverlayController? = null
    @Volatile internal var lastMultiViewLayoutParams: MultiViewLayoutSnapshot? = null
    @Volatile internal var poolScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    internal data class MultiViewLayoutSnapshot(
        val layout: String,
        val focusedSlotIndex: Int,
        val tileCount: Int,
        val smartScalingEnabled: Boolean,
    )

    internal val failFastLivePolicy = FailFastLoadErrorHandlingPolicy(maxRetryCount = 1, retryDelayMs = 350L)
    // PL-P1-00d: Bump HLS retry count 2 -> 3 with jittered backoff for transient discontinuity reloads.
    internal val failFastHlsPolicy = FailFastLoadErrorHandlingPolicy(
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
        @Volatile internal var hdr10PlusFrameFormat: Format? = null

        internal fun hasFrameHdr10Plus(format: Format?): Boolean =
            format != null && hdr10PlusFrameFormat == format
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
        val renderedChannel = mutableStateOf<String?>(null)
        val displayAspectRatioState = mutableFloatStateOf(16f / 9f)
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
        internal var renderedSurface: Surface? = null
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
        // P06: Confirmed media clock vs in-flight seek tracking per open generation.
        @Volatile internal var confirmedPositionMs: Long = 0L
        @Volatile internal var confirmedPositionGen: Long = -1L
        @Volatile internal var pendingSeekPositionMs: Long? = null
        @Volatile internal var pendingSeekGen: Long = -1L
        @Volatile internal var pendingSeekSeq: Long = 0L
        @Volatile internal var dispatchedSeekSeq: Long = 0L
        @Volatile internal var pendingSeekRequestedAtMs: Long = 0L
        @Volatile internal var nextSeekSeq: Long = 0L
    }

    internal val slots = ConcurrentHashMap<Int, ManagedSlot>()
    internal val multiViewAvcBudget = MultiViewAvcBudget()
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

    @Volatile var onPoolChanged: (() -> Unit)? = null
    /** (slotIndex, width, height, roundedFps, exactFpsFloat, displayAspectRatio) */
    @Volatile var onVideoFormatChanged: ((Int, Int, Int, Int, Float, Float) -> Unit)? = null
    @Volatile var onFirstVideoFrame: ((Int, String) -> Unit)? = null
    @Volatile var onVideoStall: ((Int, String) -> Unit)? = null
    @Volatile var onPlayWhenReadyChanged: ((Int, Boolean) -> Unit)? = null
    @Volatile var onPlaybackStateChanged: ((Int, Int) -> Unit)? = null
    @Volatile var onSeekableChanged: ((Int, Boolean) -> Unit)? = null
    @Volatile var onSeekCompleted: ((Int, Long) -> Unit)? = null
    @Volatile var onCuesChanged: ((Int, List<Cue>) -> Unit)? = null
    @Volatile var onTracksChanged: ((Int) -> Unit)? = null
    @Volatile var onExternalPlaybackCommand: ((Int, Boolean) -> Unit)? = null
    @Volatile var onExternalStopCommand: ((Int) -> Unit)? = null
    @Volatile var onStreamEnded: ((Int) -> Unit)? = null
    @Volatile var onPlayerError: ((Int, PlaybackException, Boolean) -> Unit)? = null
    @Volatile var onStreamUnavailableCode: ((Int, PlaybackErrorCode, String) -> Unit)? = null
    @Volatile var onPlaybackActivityChanged: (() -> Unit)? = null

    val supportsJellyfinFfmpegAudio: Boolean by lazy { isFfmpegAudioAvailable() }
    val supportsSoftwareVideoOrAudioDecoding: Boolean by lazy { supportsJellyfinFfmpegAudio || hasSoftwareVideoDecoder() }

    @Volatile internal var memoryTrimLevel = 0
    internal val underMemoryPressure: Boolean get() = memoryTrimLevel > 0
    internal val clearTrimMemoryRunnable = Runnable { ext_clearMemoryPressureInternal() }
    internal val externalLoadControlRefs = mutableListOf<WeakReference<DynamicAdaptiveLoadControl>>()

    fun bindAssOverlayController(controller: AssOverlayController?) {
        boundAssOverlayController = controller
        if (controller != null) {
            controller.updateCaptionOffsetMs(captionOffsetUs.get() / 1_000L)
            slots[0]?.assHandler?.let { handler ->
                controller.bindAssHandler(handler)
            }
        }
    }

    internal fun ensureAudioCapabilitiesReceiver() = ext_ensureAudioCapabilitiesReceiver()
    internal fun cancelPendingAudioHotplug() = ext_cancelPendingAudioHotplug()
    internal fun onAudioDeviceTopologyChanged() = ext_onAudioDeviceTopologyChanged()
    internal fun scheduleAudioHotplugRenegotiation(newSig: Int, btActive: Boolean) = ext_scheduleAudioHotplugRenegotiation(newSig, btActive)
    internal fun resolveHotplugOrRebuildResumePositionMs(slot: ManagedSlot): Long = ext_resolveHotplugOrRebuildResumePositionMs(slot)
    internal fun renegotiateActiveSlotsOnAudioHotplug() = ext_renegotiateActiveSlotsOnAudioHotplug()
    internal fun refreshAudioOffloadForAllSlots() = ext_refreshAudioOffloadForAllSlots()

    fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) = ext_releaseUnusedBeforeAllocate(keepSlots)
    fun stopStream(slot: ManagedSlot, clearItems: Boolean = true) = ext_stopStream(slot, clearItems, keepDecoders = false)
    /** `PL-P1-6`: Enforces Main-Looper execution for `ExoPlayer`/`MediaSession`/`LoudnessEnhancer` teardown. */
    fun releaseSlot(slotIndex: Int) = ext_releaseSlot(slotIndex)
    internal fun activeSlotIndices(): List<Int> = ArrayList(slots.keys)
    fun releaseMultiViewSlots() = ext_releaseMultiViewSlots()
    /** `PL-P1-6`: Enforces Main-Looper execution for full pool teardown, guarding stale background posts. */
    fun releaseAll() = ext_releaseAll()
    internal fun registerExternalLoadControl(loadControl: DynamicAdaptiveLoadControl) = ext_registerExternalLoadControl(loadControl)
    /** H44: Restores normal buffer budgets across all active slots after memory pressure subsides. */
    fun clearMemoryPressure() = ext_clearMemoryPressure()
    fun handleTrimMemory(level: Int) = ext_handleTrimMemory(level)
    fun handleThermalStatusChanged(status: Int) = ext_handleThermalStatusChanged(status)

    fun seekCoalesced(slotIndex: Int, positionMs: Long) = ext_seekCoalesced(slotIndex, positionMs)
    fun getSlot(slotIndex: Int): ManagedSlot? = slots[slotIndex]

    fun updateAudioSyncOffsetMs(offsetMs: Int) {
        audioSyncOffsetUs.set(offsetMs.coerceIn(-1000, 1000) * 1_000L)
    }

    fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        broadcastLoudnessModeRef.set(mode)
    }

    fun setAudioGainPercent(slotIndex: Int, percent: Int) = ext_setAudioGainPercent(slotIndex, percent)
    internal fun releaseLoudnessEnhancer(slot: ManagedSlot) = ext_releaseLoudnessEnhancer(slot)
    internal fun applyLoudnessEnhancerForSlot(slot: ManagedSlot, audioSessionId: Int) = ext_applyLoudnessEnhancerForSlot(slot, audioSessionId)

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
        precomputedAudioCapabilities: AudioCapabilities? = null,
    ): RenderersFactory = ext_buildRenderersFactory(
        config, isMultiView, routingPlan, bitstreamForceFailed, bluetoothAudioActive, syncOffsetRef,
        gainPercentProvider, enableLowLatencyProvider, singleLiveTsProvider, changingChannelProvider,
        stallDetector, trackedAudioTrackRef, onLoudnessProcessorCreated, onAudioSinkCreated,
        onAudioTrackStallRecover, assHandler, slotIndex, streamGenProvider, precomputedAudioCapabilities,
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
    ): ExoPlayer = ext_createSavedRecordingPlayer(
        config, smbDataSourceFactory, isGrowingProvider, httpHeaders,
        allowedHttpOriginBaseUrl, allowPrivateLan, isExternalPartGrowingProvider,
    )

    fun createSavedRecordingDataSourceFactory(
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
        allowPrivateLan: Boolean = false,
        isExternalPartGrowingProvider: () -> Boolean = isGrowingProvider,
    ): DataSource.Factory = ext_createSavedRecordingDataSourceFactory(
        smbDataSourceFactory, isGrowingProvider, httpHeaders,
        allowedHttpOriginBaseUrl, allowPrivateLan, isExternalPartGrowingProvider,
    )

    internal fun renegotiateSlotInPlaceForAudioChange(slotIndex: Int, updatedConfig: PlayerEngineConfig) =
        ext_renegotiateSlotInPlaceForAudioChange(slotIndex, updatedConfig)

    internal data class SavedTrackSelectionHint(
        val language: String?,
        val label: String?,
        val roleFlags: Int,
        val sampleMimeType: String?,
        val accessibilityChannel: Int,
    )

    internal data class SavedTrackSelectionSnapshot(
        val overrides: Map<TrackGroup, TrackSelectionOverride>,
        val audioHint: SavedTrackSelectionHint?,
        val textHint: SavedTrackSelectionHint?,
        val subtitlesDisabled: Boolean,
    )

    internal fun captureTrackSelectionSnapshot(slot: ManagedSlot): SavedTrackSelectionSnapshot =
        ext_captureTrackSelectionSnapshot(slot)

    internal fun applyTrackSelectionSnapshot(slot: ManagedSlot, snapshot: SavedTrackSelectionSnapshot) =
        ext_applyTrackSelectionSnapshot(slot, snapshot)

    internal fun maybeRestorePendingTrackHints(slot: ManagedSlot, tracks: Tracks) =
        ext_maybeRestorePendingTrackHints(slot, tracks)

    internal fun rebuildAndReplay(
        slot: ManagedSlot,
        updatedConfig: PlayerEngineConfig = slot.lastEngineConfig,
        preferExtensionAudio: Boolean = slot.requestedPreferExtensionAudio,
        isMultiView: Boolean = slot.isMultiViewMode,
        resumePositionMs: Long = resolveHotplugOrRebuildResumePositionMs(slot),
    ): Boolean = ext_rebuildAndReplay(slot, updatedConfig, preferExtensionAudio, isMultiView, resumePositionMs)

    internal fun scheduleBlackScreenWatchdog(slot: ManagedSlot) = ext_scheduleBlackScreenWatchdog(slot)
    internal fun cancelBlackScreenWatchdog(slot: ManagedSlot) = ext_cancelBlackScreenWatchdog(slot)
    internal fun cancelFrameWatchdog(slot: ManagedSlot) = ext_cancelFrameWatchdog(slot)
    internal fun cancelTileNoFirstFrameWatchdog(slot: ManagedSlot) = SlotWatchdogController.cancelTileNoFirstFrameWatchdog(mainHandler, slot)
    internal fun newVideoOutputGuard(isMultiView: Boolean): VideoOutputGuard = ext_newVideoOutputGuard(isMultiView)
    internal fun watchVideoOutput(slot: ManagedSlot) = ext_watchVideoOutput(slot)
    internal fun scheduleTileNoFirstFrameWatchdog(slot: ManagedSlot) = ext_scheduleTileNoFirstFrameWatchdog(slot)
    internal fun escalateMultiViewTileToSoftwareDecoder(slot: ManagedSlot): Boolean = ext_escalateMultiViewTileToSoftwareDecoder(slot)
    internal fun buildAudioSettingKey(config: PlayerEngineConfig): String = ext_buildAudioSettingKey(config)
    internal fun computeAudioPipelineSignature(
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        config: PlayerEngineConfig,
        btActive: Boolean,
        bitstreamForceFailed: Boolean,
        precomputedHasPassthroughCaps: Boolean? = null,
        precomputedSkipDownmixForSpatializer: Boolean? = null,
    ): String = ext_computeAudioPipelineSignature(
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        config = config,
        btActive = btActive,
        bitstreamForceFailed = bitstreamForceFailed,
        precomputedHasPassthroughCaps = precomputedHasPassthroughCaps,
        precomputedSkipDownmixForSpatializer = precomputedSkipDownmixForSpatializer,
    )

    fun applyLiveSettings(slotIndex: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode? = null) =
        ext_applyLiveSettings(slotIndex, config, aspectMode)

    fun getOrCreateSlot(
        slotIndex: Int,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean = false,
        enableMediaSession: Boolean = !isMultiView && slotIndex == 0,
        config: PlayerEngineConfig = PlayerEngineConfig(),
        isLiveContent: Boolean = true,
        aspectMode: VideoAspectMode? = null,
        channelId: String? = null,
    ): ManagedSlot = ext_getOrCreateSlot(
        slotIndex = slotIndex,
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        enableMediaSession = enableMediaSession,
        config = config,
        isLiveContent = isLiveContent,
        aspectMode = aspectMode,
        channelId = channelId,
    )

    internal fun attachSlotListeners(slotIndex: Int, managed: ManagedSlot, player: ExoPlayer) {
        ext_attachSlotListeners(slotIndex, managed, player)
        player.addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    if (slots[slotIndex] !== managed || managed.released) return
                    if (reason == Player.DISCONTINUITY_REASON_SEEK &&
                        managed.pendingSeekPositionMs != null &&
                        managed.pendingSeekGen == managed.prepGen &&
                        managed.dispatchedSeekSeq > 0L &&
                        managed.dispatchedSeekSeq == managed.pendingSeekSeq &&
                        player.playbackState == Player.STATE_READY
                    ) {
                        val confirmedPos = newPosition.positionMs.coerceAtLeast(0L)
                        managed.confirmedPositionMs = confirmedPos
                        managed.confirmedPositionGen = managed.prepGen
                        managed.pendingSeekPositionMs = null
                        managed.dispatchedSeekSeq = 0L
                        onSeekCompleted?.invoke(slotIndex, confirmedPos)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (slots[slotIndex] !== managed || managed.released) return
                    when (playbackState) {
                        Player.STATE_READY -> {
                            val confirmedPos = player.currentPosition.coerceAtLeast(0L)
                            if (managed.pendingSeekPositionMs != null &&
                                managed.pendingSeekGen == managed.prepGen &&
                                managed.dispatchedSeekSeq > 0L &&
                                managed.dispatchedSeekSeq == managed.pendingSeekSeq
                            ) {
                                managed.confirmedPositionMs = confirmedPos
                                managed.confirmedPositionGen = managed.prepGen
                                managed.pendingSeekPositionMs = null
                                managed.dispatchedSeekSeq = 0L
                                onSeekCompleted?.invoke(slotIndex, confirmedPos)
                            } else if (managed.pendingSeekPositionMs == null) {
                                managed.confirmedPositionMs = confirmedPos
                                managed.confirmedPositionGen = managed.prepGen
                            }
                        }
                        Player.STATE_ENDED, Player.STATE_IDLE -> {
                            managed.pendingSeekPositionMs = null
                            managed.dispatchedSeekSeq = 0L
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (slots[slotIndex] !== managed || managed.released) return
                    managed.pendingSeekPositionMs = null
                    managed.dispatchedSeekSeq = 0L
                }
            },
        )
    }

    fun resetSlotRetryFlags(slotIndex: Int) = ext_resetSlotRetryFlags(slotIndex)
    fun hasActivePlayback(): Boolean = ext_hasActivePlayback()
    fun resetTrackOverrides(slotIndex: Int) = ext_resetTrackOverrides(slotIndex)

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
    ) = ext_playStream(
        slot, channelId, request, isLive, forcedFormat, playWhenReady, startPositionMs,
        isVodReplay, subtitleConfigurations, bypassVodDiskCache, preserveTrackOverrides,
        fallbackHttpUrl, subtitlesDisabled,
    )

    fun setPlaybackSpeed(slotIndex: Int, speed: Float) = ext_setPlaybackSpeed(slotIndex, speed)
    fun liveBehindOffsetMs(slotIndex: Int): Long = ext_liveBehindOffsetMs(slotIndex)
    fun resolveSeekableRangeMs(slotIndex: Int): SeekableRangeMs? = ext_resolveSeekableRangeMs(slotIndex)
    /**
     * Jumps a live slot back to the live edge. Returns `true` if handled in-place, or `false`
     * when a progressive live stream is unseekable/stalled behind live and must be re-prepared.
     */
    fun jumpToLiveEdge(slotIndex: Int): Boolean = ext_jumpToLiveEdge(slotIndex)
    internal fun checkStation(slot: ManagedSlot) = ext_checkStation(slot)
    fun captureDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? = ext_captureDiagnostics(slotIndex)

    /**
     * Updates Multi-View adaptive video caps AND `DynamicAdaptiveLoadControl` policy in place
     * (zero ExoPlayer teardown) on focus/layout transitions (`V-NEW-3`, `P0-08`, `P0-09`).
     */
    fun updateMultiViewTileVideoCaps(layout: String, focusedSlotIndex: Int, tileCount: Int, smartScalingEnabled: Boolean) =
        ext_updateMultiViewTileVideoCaps(layout, focusedSlotIndex, tileCount, smartScalingEnabled)

    internal fun gridAudioSelectorChange(slot: ManagedSlot, tracks: Tracks): Boolean? = ext_gridAudioSelectorChange(slot, tracks)
    internal fun refreshGridAudio(slot: ManagedSlot, tracks: Tracks) = ext_refreshGridAudio(slot, tracks)
    fun setFocusedAudioSlot(focusedSlotIndex: Int) = ext_setFocusedAudioSlot(focusedSlotIndex)
    fun getAvailableTracks(slotIndex: Int, trackType: Int): List<MediaTrackOption> = ext_getAvailableTracks(slotIndex, trackType)
    fun selectTrack(slotIndex: Int, trackType: Int, option: MediaTrackOption?) = ext_selectTrack(slotIndex, trackType, option)

    internal enum class VideoResolutionTier(val maxWidth: Int, val maxHeight: Int, val maxFps: Int) {
        UHD_2160P(3840, 2160, 60),
        FHD_1080P(1920, 1080, 60),
        HD_720P(1280, 720, 30),
        SD_480P(854, 480, 30),
    }

    internal data class GuardedCodecMaxValues(val width: Int, val height: Int, val inputSize: Int)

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
        internal const val THERMAL_STATUS_CACHE_TTL_MS: Long = 5_000L
        internal const val PRIMARY_DISPLAY_CACHE_TTL_MS: Long = 3_000L
        internal const val PENDING_SEEK_TIMEOUT_MS: Long = 10_000L

        internal fun isSeekAllowedForMedia3State(playbackState: Int, mediaItemCount: Int): Boolean =
            mediaItemCount > 0 && playbackState != Player.STATE_ENDED && playbackState != Player.STATE_IDLE

        /**
         * Pure Media3 seekable-range resolver (T04):
         * - Dynamic live windows (HLS/DASH): `[0, windowDurationMs]` (or live edge when duration is unset).
         * - Progressive live streams with RAM back-buffer: `[max(0, pos - backBufferMs), max(pos, buffered)]`.
         * - Non-live VOD/recordings: `[0, durationMs]`.
         * Returns `null` when the stream is unseekable or bounds are unknown/empty.
         */
        internal fun computeMedia3SeekableRangeMs(
            isSeekable: Boolean,
            isLiveStream: Boolean,
            isDynamicWindow: Boolean,
            windowDurationMs: Long,
            playerDurationMs: Long,
            currentPositionMs: Long,
            bufferedPositionMs: Long,
            currentLiveOffsetMs: Long,
            configuredBackBufferMs: Long,
        ): SeekableRangeMs? {
            if (!isSeekable) return null
            val pos = currentPositionMs.coerceAtLeast(0L)
            val buf = bufferedPositionMs.coerceAtLeast(0L)
            if (isDynamicWindow) {
                val endMs = when {
                    windowDurationMs != C.TIME_UNSET && windowDurationMs > 0L -> windowDurationMs
                    currentLiveOffsetMs != C.TIME_UNSET && currentLiveOffsetMs >= 0L -> pos + currentLiveOffsetMs
                    buf > 0L -> buf
                    else -> 0L
                }
                return SeekableRangeMs(0L, endMs).takeIf { it.isValid }
            }
            if (isLiveStream) {
                val liveEdgeMs = maxOf(pos, buf)
                if (configuredBackBufferMs <= 0L || liveEdgeMs <= 0L) return null
                val startMs = (pos - configuredBackBufferMs).coerceAtLeast(0L)
                return SeekableRangeMs(startMs, liveEdgeMs).takeIf { it.isValid }
            }
            val durMs = windowDurationMs.takeIf { it != C.TIME_UNSET && it > 0L }
                ?: playerDurationMs.takeIf { it != C.TIME_UNSET && it > 0L }
                ?: return null
            return SeekableRangeMs(0L, durMs).takeIf { it.isValid }
        }

        internal var monotonicClockMsProvider: () -> Long
            get() = IptvPlayerPoolRuntimeState.monotonicClockMsProvider
            set(value) { IptvPlayerPoolRuntimeState.monotonicClockMsProvider = value }

        internal fun invalidatePrimaryDisplayCache() = IptvPlayerPoolRuntimeState.invalidatePrimaryDisplayCache()
        internal fun resetDynamicCachesForTest() = IptvPlayerPoolRuntimeState.resetDynamicCachesForTest()
        internal fun registerActivePool(pool: IptvPlayerPool) = IptvPlayerPoolRuntimeState.registerActivePool(pool)
        /** Cross-worker hook for [DialbirdApplication.onTrimMemory]: sheds media3 allocator buffers across active pools. */
        fun notifyTrimMemory(level: Int) = IptvPlayerPoolRuntimeState.notifyTrimMemory(level)
        /** H44: Restores baseline buffer policies across active pools when the host returns to the foreground. */
        fun notifyHostForeground() = IptvPlayerPoolRuntimeState.notifyHostForeground()
        /** Cross-worker hook for [MainActivity] thermal listener: steps down non-focused Multi-View tile caps on SEVERE/CRITICAL. */
        fun notifyThermalStatus(status: Int) = IptvPlayerPoolRuntimeState.notifyThermalStatus(status)
        internal fun cachedThermalStatus(context: Context, querier: (Context) -> Int = ::queryThermalStatus): Int =
            IptvPlayerPoolRuntimeState.cachedThermalStatus(context, querier)
        internal fun queryThermalStatus(context: Context): Int = IptvPlayerPoolRuntimeState.queryThermalStatus(context)

        /**
         * Pure structural signature determining whether an existing slot's `ExoPlayer` must be
         * rebuilt vs updated in place. Intentionally omits `multiViewTileCount` (`P0-08` / `V-NEW-3`)
         * so `1+3 -> PiP` transitions update `DynamicAdaptiveLoadControl` without codec teardown.
         */
        internal fun computeSlotStructuralSignature(
            isMultiView: Boolean, preferExtensionAudio: Boolean, effectiveExtAudio: Boolean, enableMediaSession: Boolean,
            config: PlayerEngineConfig, poolDownmix: Boolean, skipDownmixForSpatializer: Boolean, forceLocalPcmForDsp: Boolean,
            btActive: Boolean, bitstreamForceFailed: Boolean, effectiveDoviMode: DoviProfile7Mode, stripHdr10Plus: Boolean,
            useLibass: Boolean, effectiveTunneling: Boolean, latestAudioCapabilitiesSig: Int,
            backBufferDurationUs: Long, retainBackBufferFromKeyframe: Boolean,
        ): String = computeSlotStructuralSignatureImpl(
            isMultiView, preferExtensionAudio, effectiveExtAudio, enableMediaSession, config,
            poolDownmix, skipDownmixForSpatializer, forceLocalPcmForDsp, btActive, bitstreamForceFailed,
            effectiveDoviMode, stripHdr10Plus, useLibass, effectiveTunneling, latestAudioCapabilitiesSig,
            backBufferDurationUs, retainBackBufferFromKeyframe,
        )

        /** `PL-P1-00b`: Formats active HW/SW codec diagnostics label, flagging HW fallback when SW was requested. */
        internal fun formatDecoderModeLabel(activeVideoDecoderName: String, requestedMode: VideoDecoderMode): String =
            formatDecoderModeLabelImpl(activeVideoDecoderName, requestedMode)

        // --- Forwarding facades to decomposed modules (preserving 100% API/test compatibility) ---

        internal class DialbirdAudioTrackBufferSizeProvider : com.dialbird.app.player.DialbirdAudioTrackBufferSizeProvider()

        fun alignTrueHdMatBufferSizeBytes(rawBytes: Int): Int = DialbirdAudioSinkWrapper.alignTrueHdMatBufferSizeBytes(rawBytes)
        fun buildSlotAudioAttributes(passthroughActive: Boolean, stereoDownmix: Boolean): AudioAttributes =
            DialbirdAudioSinkWrapper.buildSlotAudioAttributes(passthroughActive, stereoDownmix)
        internal fun buildAudioOffloadPreferences(
            isBackgroundAudioOnly: Boolean, isMultiView: Boolean, config: PlayerEngineConfig, bitstreamPassthroughActive: Boolean,
        ): TrackSelectionParameters.AudioOffloadPreferences =
            DialbirdAudioSinkWrapper.buildAudioOffloadPreferences(isBackgroundAudioOnly, isMultiView, config, bitstreamPassthroughActive)
        fun computeLoudnessEnhancerGainMb(percent: Int): Int = DialbirdAudioSinkWrapper.computeLoudnessEnhancerGainMb(percent)
        fun hasTunnelingIncompatibleAudioProcessing(config: PlayerEngineConfig): Boolean =
            DialbirdAudioSinkWrapper.hasTunnelingIncompatibleAudioProcessing(config)
        @JvmOverloads
        fun shouldEnableTunneling(
            config: PlayerEngineConfig, isMultiView: Boolean,
            bluetoothAudioActive: Boolean = false, hasActiveAudioDspOrOffset: Boolean = hasTunnelingIncompatibleAudioProcessing(config),
        ): Boolean = DialbirdAudioSinkWrapper.shouldEnableTunneling(
            config, isMultiView, bluetoothAudioActive, hasActiveAudioDspOrOffset,
        )

        internal fun evaluateCodecReuseDiscardReasons(codecName: String, oldFormat: Format, newFormat: Format): Int =
            HdrBitstreamRewriters.evaluateCodecReuseDiscardReasons(codecName, oldFormat, newFormat)
        @JvmOverloads
        fun doviTransformStrategyFor(mode: DoviProfile7Mode, stripHdr10PlusSei: Boolean = false): TransformStrategy? =
            HdrBitstreamRewriters.doviTransformStrategyFor(mode, stripHdr10PlusSei)
        fun detectHdrFormat(videoFormat: Format?): String = HdrBitstreamRewriters.detectHdrFormat(videoFormat)
        fun extractDolbyVisionProfile(videoFormat: Format?): Int = HdrBitstreamRewriters.extractDolbyVisionProfile(videoFormat)
        fun hasHdr10PlusMetadata(videoFormat: Format?): Boolean = HdrBitstreamRewriters.hasHdr10PlusMetadata(videoFormat)
        fun extractAudioObjectFormat(audioFormat: Format?, passthroughActive: Boolean = false): String =
            HdrBitstreamRewriters.extractAudioObjectFormat(audioFormat, passthroughActive)
        fun isInterlaced1080Broadcast(format: Format?, streamUrl: String = "", isLive: Boolean = false): Boolean =
            HdrBitstreamRewriters.isInterlaced1080Broadcast(format, streamUrl, isLive)
        fun shouldRouteFormatToLibMpv(
            format: Format?, streamUrl: String = "", isLive: Boolean = false, capabilities: DeviceCapabilitySnapshot? = null,
            supportsH264Hi10pHardware: Boolean = false, hasMediaTekVc1Quirk: Boolean = false,
        ): String? = HdrBitstreamRewriters.shouldRouteFormatToLibMpv(
            format, streamUrl, isLive, capabilities, supportsH264Hi10pHardware, hasMediaTekVc1Quirk,
        )
        internal fun parseH264SpsInterlaced(initBytes: ByteArray): Boolean? = HdrBitstreamRewriters.parseH264SpsInterlaced(initBytes)
        internal fun isFireTvStick4kMax(deviceModel: String = Build.MODEL.orEmpty()): Boolean = HdrBitstreamRewriters.isFireTvStick4kMax(deviceModel)
        internal fun shouldStripHdrStaticInfoForQuirk(deviceModel: String, format: Format): Boolean =
            HdrBitstreamRewriters.shouldStripHdrStaticInfoForQuirk(deviceModel, format)
        internal fun computeGuardedCodecMaxValues(
            codecName: String, format: Format, baseWidth: Int, baseHeight: Int, baseInputSize: Int,
            deviceModel: String = Build.MODEL.orEmpty(),
        ): GuardedCodecMaxValues = HdrBitstreamRewriters.computeGuardedCodecMaxValues(
            codecName, format, baseWidth, baseHeight, baseInputSize, deviceModel,
        )

        internal enum class BlackScreenWatchdogAction { NONE, DISABLE_TUNNELING_AND_RETRY, HDR_FALLBACK_AND_RETRY, DECODER_FAILURE_FOR_MPV }

        internal fun planBlackScreenWatchdogAction(
            hasVideoTrack: Boolean, videoSelected: Boolean, firstFrameRendered: Boolean, isBackgroundAudioOnly: Boolean,
            playWhenReady: Boolean, isMultiView: Boolean, tunnelingActive: Boolean, tunnelingAlreadyFailed: Boolean,
            hdrFallbackAttempted: Boolean, isDolbyVisionOrHdr10Plus: Boolean,
        ): BlackScreenWatchdogAction = SlotWatchdogController.planBlackScreenWatchdogAction(
            hasVideoTrack, videoSelected, firstFrameRendered, isBackgroundAudioOnly, playWhenReady,
            isMultiView, tunnelingActive, tunnelingAlreadyFailed, hdrFallbackAttempted, isDolbyVisionOrHdr10Plus,
        )

        internal fun retryDelayForHttpStatus(statusCode: Int?, errorCount: Int, maxRetryCount: Int, defaultDelayMs: Long): Long =
            DialbirdMediaSourceFactory.retryDelayForHttpStatus(statusCode, errorCount, maxRetryCount, defaultDelayMs)

        data class PrePlaybackSmbFallbackPlan(val request: ResolvedPlaybackRequest, val fellBackToHttp: Boolean)

        fun resolvePrePlaybackSmbFallback(
            request: ResolvedPlaybackRequest, fallbackHttpUrl: String?, probeResult: PlexSmbProbeResult,
        ): PrePlaybackSmbFallbackPlan = DialbirdMediaSourceFactory.resolvePrePlaybackSmbFallback(request, fallbackHttpUrl, probeResult)
        internal fun verifyConfinedLocalFileTarget(context: Context, expectedFile: File?, requestedUrl: String): File =
            DialbirdMediaSourceFactory.verifyConfinedLocalFileTarget(context, expectedFile, requestedUrl)
        fun createLocalFileDataSourceFactory(context: Context, rawUrl: String, transferListener: TransferListener? = null): DataSource.Factory =
            DialbirdMediaSourceFactory.createLocalFileDataSourceFactory(context, rawUrl, transferListener)
        internal fun verifyConfinedContentUriTarget(context: Context, expectedUriString: String?, requestedUrl: String): String =
            DialbirdMediaSourceFactory.verifyConfinedContentUriTarget(context, expectedUriString, requestedUrl)
        fun createContentUriDataSourceFactory(context: Context, rawUrl: String, transferListener: TransferListener? = null): DataSource.Factory =
            DialbirdMediaSourceFactory.createContentUriDataSourceFactory(context, rawUrl, transferListener)
        fun buildClearKeyLicenseJsonBytes(clearKeyPairs: Map<String, String>): ByteArray =
            DialbirdMediaSourceFactory.buildClearKeyLicenseJsonBytes(clearKeyPairs)
        internal fun withOriginHeaders(request: Request, origin: HttpUrl?, headers: Map<String, String>): Request =
            DialbirdMediaSourceFactory.withOriginHeaders(request, origin, headers)
        internal fun mergePlaylistCookieHeader(jarHeader: String?, playlistHeader: String): String =
            DialbirdMediaSourceFactory.mergePlaylistCookieHeader(jarHeader, playlistHeader)
        fun inferFormatFromUrl(url: String, isLive: Boolean): StreamFormat = DialbirdMediaSourceFactory.inferFormatFromUrl(url, isLive)
        internal fun shouldCancelAdaptiveChunkLoad(
            elapsedLoadMs: Long, bytesLoaded: Long, contentLengthBytes: Long, bufferedAheadUs: Long,
            hasLowerBitrateAlternative: Boolean, stallThresholdMs: Long = ABR_STALL_THRESHOLD_MS,
            maxCompletionFraction: Float = ABR_MAX_COMPLETION_FRACTION, bufferSafetyFloorUs: Long = ABR_BUFFER_SAFETY_FLOOR_US,
        ): Boolean = DialbirdMediaSourceFactory.shouldCancelAdaptiveChunkLoad(
            elapsedLoadMs, bytesLoaded, contentLengthBytes, bufferedAheadUs,
            hasLowerBitrateAlternative, stallThresholdMs, maxCompletionFraction, bufferSafetyFloorUs,
        )

        // --- Pool-level device, error classification & live-edge helpers ---

        @Suppress("DEPRECATION")
        internal fun queryPrimaryDisplayMaxSizeAndFps(
            context: Context,
            querier: (Context) -> Triple<Int, Int, Int> = IptvPlayerPoolRuntimeState::queryPrimaryDisplayMaxSizeAndFpsUncached,
        ): Triple<Int, Int, Int> = IptvPlayerPoolRuntimeState.queryPrimaryDisplayMaxSizeAndFps(context, querier)

        fun isTvDevice(context: Context): Boolean = isTvDeviceImpl(context)
        fun isFfmpegAudioAvailable(): Boolean = isFfmpegAudioAvailableImpl()
        internal fun isSoftwareCodec(name: String, softwareOnlyFlag: Boolean): Boolean = isSoftwareCodecImpl(name, softwareOnlyFlag)
        fun hasSoftwareVideoDecoder(): Boolean = hasSoftwareVideoDecoderImpl()

        internal enum class LiveEdgeJumpAction { SEEK_DEFAULT, SEEK_TO_BUFFERED_HEAD, RESUME_AT_EDGE, REPREPARE }

        internal fun computeLiveBehindOffsetMs(
            currentLiveOffsetMs: Long, durationMs: Long, currentPositionMs: Long, bufferedPositionMs: Long,
        ): Long = computeLiveBehindOffsetMsImpl(currentLiveOffsetMs, durationMs, currentPositionMs, bufferedPositionMs)

        internal fun planJumpToLiveEdge(
            isDynamicLiveWindow: Boolean, isSeekable: Boolean, isReady: Boolean,
            currentPositionMs: Long, bufferedPositionMs: Long, pausedDurationMs: Long = 0L,
        ): LiveEdgeJumpAction = planJumpToLiveEdgeImpl(
            isDynamicLiveWindow, isSeekable, isReady, currentPositionMs, bufferedPositionMs, pausedDurationMs,
        )

        internal val STANDARD_RATES = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 50f, 59.94f, 60f, 119.88f, 120f)

        fun snapStandardRefreshRate(rawFps: Float): Float = IptvPlayerErrorClassifier.snapStandardRefreshRate(rawFps)
        fun isSmbIoError(error: Throwable?): Boolean = IptvPlayerErrorClassifier.isSmbIoError(error)
        fun classifyErrorCode(error: Throwable?, isMultiView: Boolean = false): PlaybackErrorCode =
            IptvPlayerErrorClassifier.classifyErrorCode(error, isMultiView)
        fun httpResponse(error: Throwable?): HttpDataSource.InvalidResponseCodeException? = IptvPlayerErrorClassifier.httpResponse(error)
        fun extractHttpStatusCode(error: Throwable?): Int? = IptvPlayerErrorClassifier.extractHttpStatusCode(error)
        internal fun isOriginPolicyBlock(error: Throwable): Boolean = IptvPlayerErrorClassifier.isOriginPolicyBlock(error)
        fun isUnrecognizedFormatError(error: Throwable?): Boolean = IptvPlayerErrorClassifier.isUnrecognizedFormatError(error)
        fun isAudioDecoderError(error: PlaybackException): Boolean = IptvPlayerErrorClassifier.isAudioDecoderError(error)
        fun isDecoderFailure(error: Throwable?): Boolean = IptvPlayerErrorClassifier.isDecoderFailure(error)
        fun isCodecResourceExhausted(error: Throwable?, isMultiView: Boolean = false): Boolean =
            IptvPlayerErrorClassifier.isCodecResourceExhausted(error, isMultiView)
        internal fun isCodecResourceExhausted(
            error: Throwable?, errorCode: Int?, isAudioError: Boolean, isHttpError: Boolean, isMultiView: Boolean = false,
        ): Boolean = IptvPlayerErrorClassifier.isCodecResourceExhausted(error, errorCode, isAudioError, isHttpError, isMultiView)
        internal fun isMedia3PinnedForCodecStepDown(
            slotIndex: Int, isMultiView: Boolean, request: ResolvedPlaybackRequest?, engineConfig: PlayerEngineConfig,
            isLive: Boolean = false,
        ): Boolean = IptvPlayerErrorClassifier.isMedia3PinnedForCodecStepDown(slotIndex, isMultiView, request, engineConfig, isLive)
        internal fun nextResolutionStepDownTier(
            currentTier: VideoResolutionTier?, observedHeight: Int = 0, isMultiView: Boolean = false, displayMaxHeight: Int = 0,
        ): VideoResolutionTier? = IptvPlayerErrorClassifier.nextResolutionStepDownTier(currentTier, observedHeight, isMultiView, displayMaxHeight)
        internal fun resolveCodecStepDownResumePositionMs(
            isLive: Boolean, currentPositionMs: Long, lastPositionMs: Long, lastStartPositionMs: Long,
        ): Long = IptvPlayerErrorClassifier.resolveCodecStepDownResumePositionMs(isLive, currentPositionMs, lastPositionMs, lastStartPositionMs)
        internal suspend fun materializePortalRequest(request: ResolvedPlaybackRequest): Result<ResolvedPlaybackRequest> =
            IptvPlayerErrorClassifier.materializePortalRequest(request)
    }
}
