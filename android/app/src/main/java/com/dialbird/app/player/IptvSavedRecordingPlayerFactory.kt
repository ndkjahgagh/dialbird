package com.dialbird.app.player

import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.TsExtractor
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.recording.SavedRecordingDataSourceFactory
import com.suyashbelekar.exoplayerhdrutils.exoplayer.source.HdrCompatMediaSourceFactory
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.atomic.AtomicLong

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
import com.dialbird.app.player.IptvPlayerPool.Companion.buildSlotAudioAttributes
import com.dialbird.app.player.IptvPlayerPool.Companion.doviTransformStrategyFor
import com.dialbird.app.player.IptvPlayerPool.Companion.isTvDevice
import com.dialbird.app.player.IptvPlayerPool.Companion.shouldEnableTunneling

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
        bluetoothAudioActiveOverride = btActive,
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
        precomputedAudioCapabilities = effectiveAudioCaps,
    )
    val tunnelingAllowed = shouldEnableTunneling(
        config = config,
        isMultiView = false,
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
    val wholeFrameExtractors = ExtractorsFactory {
        extractors.createExtractors().map { if (it is TsExtractor) WholeFrameTsExtractor(it) else it }.toTypedArray()
    }
    val baseMediaSourceFactory: MediaSource.Factory = DefaultMediaSourceFactory(routingFactory, wholeFrameExtractors)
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

