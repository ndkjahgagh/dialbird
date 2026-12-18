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
import com.dialbird.app.player.IptvPlayerPool.Companion.DEFAULT_TS_PAYLOAD_FLAGS
import com.dialbird.app.player.IptvPlayerPool.Companion.MULTI_VIEW_STALL_TIMEOUT_MS
import com.dialbird.app.player.IptvPlayerPool.Companion.PLEX_SMB_FALLBACK_URL_HEADER
import com.dialbird.app.player.IptvPlayerPool.Companion.STANDARD_RATES
import com.dialbird.app.player.IptvPlayerPool.Companion.alignTrueHdMatBufferSizeBytes
import com.dialbird.app.player.IptvPlayerPool.Companion.applyDeviceMediaFormatQuirks
import com.dialbird.app.player.IptvPlayerPool.Companion.buildAudioOffloadPreferences
import com.dialbird.app.player.IptvPlayerPool.Companion.buildSlotAudioAttributes
import com.dialbird.app.player.IptvPlayerPool.Companion.cachedThermalStatus
import com.dialbird.app.player.IptvPlayerPool.Companion.classifyErrorCode
import com.dialbird.app.player.IptvPlayerPool.Companion.computeGuardedCodecMaxValues
import com.dialbird.app.player.IptvPlayerPool.Companion.computeLoudnessEnhancerGainMb
import com.dialbird.app.player.IptvPlayerPool.Companion.createLocalFileDataSourceFactory
import com.dialbird.app.player.IptvPlayerPool.Companion.detectHdrFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.doviTransformStrategyFor
import com.dialbird.app.player.IptvPlayerPool.Companion.extractAudioObjectFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.extractDolbyVisionProfile
import com.dialbird.app.player.IptvPlayerPool.Companion.extractHttpStatusCode
import com.dialbird.app.player.IptvPlayerPool.Companion.formatDecoderModeLabel
import com.dialbird.app.player.IptvPlayerPool.Companion.hasHdr10PlusMetadata
import com.dialbird.app.player.IptvPlayerPool.Companion.hasTunnelingIncompatibleAudioProcessing
import com.dialbird.app.player.IptvPlayerPool.Companion.isAudioDecoderError
import com.dialbird.app.player.IptvPlayerPool.Companion.isCodecResourceExhausted
import com.dialbird.app.player.IptvPlayerPool.Companion.isDecoderFailure
import com.dialbird.app.player.IptvPlayerPool.Companion.isMedia3PinnedForCodecStepDown
import com.dialbird.app.player.IptvPlayerPool.Companion.isSmbIoError
import com.dialbird.app.player.IptvPlayerPool.Companion.isSoftwareCodec
import com.dialbird.app.player.IptvPlayerPool.Companion.isTvDevice
import com.dialbird.app.player.IptvPlayerPool.Companion.isUnrecognizedFormatError
import com.dialbird.app.player.IptvPlayerPool.Companion.nextResolutionStepDownTier
import com.dialbird.app.player.IptvPlayerPool.Companion.planBlackScreenWatchdogAction
import com.dialbird.app.player.IptvPlayerPool.Companion.queryPrimaryDisplayMaxSizeAndFps
import com.dialbird.app.player.IptvPlayerPool.Companion.registerActivePool
import com.dialbird.app.player.IptvPlayerPool.Companion.resolveCodecStepDownResumePositionMs
import com.dialbird.app.player.IptvPlayerPool.Companion.shouldEnableTunneling
import com.dialbird.app.player.IptvPlayerPool.Companion.shouldRouteFormatToLibMpv
import com.dialbird.app.player.IptvPlayerPool.Companion.snapStandardRefreshRate
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot
import com.dialbird.app.player.IptvPlayerPool.MultiViewLayoutSnapshot
import com.dialbird.app.player.IptvPlayerPool.VideoResolutionTier

/**
 * Phase 2 (`R3`): Standalone saved-recording ExoPlayer & DataSource factory extracted from [IptvPlayerPool].
 */

internal fun IptvPlayerPool.ext_createSavedRecordingPlayer(
    config: PlayerEngineConfig,
    smbDataSourceFactory: DataSource.Factory? = null,
    isGrowingProvider: () -> Boolean = { false },
    httpHeaders: Map<String, String> = emptyMap(),
    allowedHttpOriginBaseUrl: String? = null,
    allowPrivateLan: Boolean = false,
    isExternalPartGrowingProvider: () -> Boolean = isGrowingProvider,
): ExoPlayer {
    ensureAudioCapabilitiesReceiver()
    val isolatedOffsetUs = AtomicLong(config.audioSyncOffsetMs.coerceIn(-1000, 1000) * 1_000L)
    val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
    val skipDownmixForSpatializer = config.stereoDownmix &&
        DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, isTvDevice(context))
    val forceLocalPcmForDsp = config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
        config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
    val effectiveAudioCaps = DialbirdAudioCapabilities.buildEffectiveAudioCapabilities(
        context = context,
        config = config,
        bitstreamForceFailed = false,
        audioAttributes = mediaAudioAttributes,
        forceLocalPcmForDsp = forceLocalPcmForDsp,
    )
    val hasPassthroughCaps = DialbirdAudioCapabilities.supportsAnyEncodedBitstream(effectiveAudioCaps)
    val routingPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
        config = config,
        isMultiView = false,
        preferExtensionAudio = false,
        supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
        bitstreamForceFailed = false,
        bluetoothAudioActive = btActive,
        skipDownmixForSpatializer = skipDownmixForSpatializer,
        hasPassthroughCapabilities = hasPassthroughCaps,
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
            // M142: Honor the user's tunneledPlayback toggle and any prior slot-0 tunneling failure
            // on the bare saved-recording player, which has no black-screen fallback watchdog.
            .setTunnelingEnabled(tunnelingAllowed && config.tunneledPlayback && slotTunnelingFailed[0] != true)
            .build()
    }
    val routingFactory = createSavedRecordingDataSourceFactory(
        smbDataSourceFactory = smbDataSourceFactory,
        isGrowingProvider = isGrowingProvider,
        httpHeaders = httpHeaders,
        allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
        allowPrivateLan = allowPrivateLan,
        isExternalPartGrowingProvider = isExternalPartGrowingProvider,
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
    // M211: Use RAM-tiered DynamicAdaptiveLoadControl and register with pool memory-pressure shedding.
    val bufferPolicy = DynamicAdaptiveLoadControl.computePolicy(
        isMultiView = false,
        multiViewTileCount = 1,
        isLiveContent = false,
        liveBufferProfile = config.liveBufferProfile,
        effectiveLiveBackBufferMs = 0,
        forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context),
        backCapBytes = DeviceProfile.media3BackBufferCapBytes(context),
        totalMemBytes = DynamicAdaptiveLoadControl.queryDeviceTotalMemBytes(context),
    )
    val loadControl = DynamicAdaptiveLoadControl(bufferPolicy)
    registerExternalLoadControl(loadControl)
    return ExoPlayer.Builder(context, renderersFactory)
        .setTrackSelector(trackSelector)
        .setLoadControl(loadControl)
        .setAudioAttributes(slotAttrs, true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setUsePlatformDiagnostics(false)
        .setHandleAudioBecomingNoisy(true)
        .setMediaSourceFactory(mediaSourceFactory)
        .build()
}

internal fun IptvPlayerPool.ext_createSavedRecordingDataSourceFactory(
    smbDataSourceFactory: DataSource.Factory? = null,
    isGrowingProvider: () -> Boolean = { false },
    httpHeaders: Map<String, String> = emptyMap(),
    allowedHttpOriginBaseUrl: String? = null,
    allowPrivateLan: Boolean = false,
    isExternalPartGrowingProvider: () -> Boolean = isGrowingProvider,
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
    return SavedRecordingDataSourceFactory(
        context = context,
        smbDataSourceFactory = smbDataSourceFactory,
        isGrowingProvider = isGrowingProvider,
        httpDataSourceFactory = httpFactory,
        isExternalPartGrowingProvider = isExternalPartGrowingProvider,
    )
}

