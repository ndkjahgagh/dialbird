package com.dialbird.app.player

import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidMpvPlaybackEngine.AudioPassthroughStage
import com.dialbird.app.player.AndroidMpvPlaybackEngine.DirectAudioProbeResult
import com.dialbird.app.player.AndroidMpvPlaybackEngine.MpvSmoothnessDetector
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.Job

internal class AndroidMpvPendingOpen(
    val token: SlotLifecycleCoordinator.OpenToken,
    var play: Boolean,
)

internal data class AndroidMpvOpenEnvSnapshot(
    val audioProbe: DirectAudioProbeResult,
    val memoryTier: DeviceMemoryTier,
    val hwdecCodecs: String,
    val allowGpuNext: Boolean,
)

internal data class AndroidMpvVideoMetricsSnapshot(
    val width: Int,
    val height: Int,
    val snappedFps: Float,
    val aspect: Float,
    val hdrFormat: String,
    val dolbyVisionProfile: Int,
    val hdr10PlusPresent: Boolean,
    val interlaced: Boolean,
)

internal data class AndroidMpvParsedTrackSnapshot(
    val audioOnly: Boolean,
    val audioTracks: List<MediaTrackOption>,
    val subtitleTracks: List<MediaTrackOption>,
    val audioObjectFormat: String,
    val isImaxEnhanced: Boolean,
)

/**
 * Per-slot native `MPVLib` holder state shared across [AndroidMpvPlaybackEngine] and its sibling
 * audio, subtitle/metrics, observer, and lifecycle delegates.
 */
@OptIn(UnstableApi::class)
internal class AndroidMpvSlotHolder(
    override val slotId: Int,
    val prepGen: Long,
    val openToken: SlotLifecycleCoordinator.OpenToken,
    val requiresLease: Boolean,
    var audioProbe: DirectAudioProbeResult,
    override val mpv: MPVLib,
    override val nativeExecutor: MpvSerialExecutor,
    val allowGpuNext: Boolean,
    var channelId: String = "",
    var streamUrl: String = "",
    var isLive: Boolean = true,
    var isMultiView: Boolean = false,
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
    @Volatile var supportsVideoPts: Boolean? = null,
    @Volatile var dhdr10PlusUnsupported: Boolean = false,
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
    var pictureControls: PictureAdjustments = PictureAdjustments.DEFAULT,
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
    var validatedExternalSubtitles: List<ExternalSubtitleConfig> = emptyList(),
    var activeSmbProxyUrl: String? = null,
    var pendingSmbFallbackRequest: ResolvedPlaybackRequest? = null,
    var pendingSmbFallbackConfig: SlotPlaybackConfig? = null,
    var pendingSmbFallbackResumePosMs: Long = PlaybackConstants.TIME_UNSET,
    var smbFallbackAttempted: Boolean = false,
    @Volatile var dohSession: MpvDohRouter.Session? = null,
    var closingDohSession: MpvDohRouter.Session? = null,
    val subtitleSessions: MutableList<MpvDohRouter.Session> = mutableListOf(),
    var audioStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
    var bluetoothAudioActive: Boolean = false,
    var memoryTier: DeviceMemoryTier = DeviceMemoryTier.STANDARD,
    var enableMediaSession: Boolean = false,
    var mediaSession: MediaSession? = null,
    var sessionPlayer: MpvSessionPlayer? = null,
    var openJob: Job? = null,
    var externalSubtitlesApplied: Boolean = false,
    var swFallbackJob: Job? = null,
    var telemetryJob: Job? = null,
    var audioRoutingUpdateJob: Job? = null,
    var pendingAudioRouting: Boolean = false,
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
    // Accessed only on Main. Property changes during a read require one trailing update.
    var metricsPending = false
    var metricsDirty = false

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

    fun toSlotState(): PlayerSlotState = PlayerSlotState(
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
        activeEngineBackend = AndroidMpvPlaybackEngine.BACKEND_NAME,
        dolbyVisionProfile = dolbyVisionProfile,
        audioObjectFormat = audioObjectFormat,
        isImaxEnhanced = isImaxEnhanced,
    )
}
