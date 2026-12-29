package com.dialbird.app.player

import android.content.Context
import android.media.AudioTrack
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import io.github.peerless2012.ass.media.AssHandler
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Classify unknown-rate streams before Media3 drops late frames or we skip a secondary output. */
internal class MultiViewOutputCadence {
    private var lastUs = C.TIME_UNSET
    private var fastIntervals = 0
    private var confirmedFps = 0f

    fun reset() {
        lastUs = C.TIME_UNSET
        fastIntervals = 0
        confirmedFps = 0f
    }

    fun sample(timeUs: Long, renderedFps: Float): Float {
        // Returning false from processOutputBuffer lets Media3 retry the same output.
        if (timeUs == lastUs) return confirmedFps
        val previousUs = lastUs
        lastUs = timeUs
        val deltaUs = timeUs - previousUs
        // Allow timestamp rounding at 48 Hz. A slower interval immediately protects
        // the first frame after a rate change, timestamp discontinuity or flush.
        if (previousUs == C.TIME_UNSET || timeUs == C.TIME_UNSET || deltaUs !in 4_000L..21_000L) {
            fastIntervals = 0
            confirmedFps = 0f
        } else if (confirmedFps == 0f) {
            // Rendered cadence can corroborate a fast stream but must never turn off
            // decimation when the displayed frame rate consequently falls by half.
            val required = if (renderedFps >= 48f) 6 else 12
            if (++fastIntervals >= required) confirmedFps = maxOf(48f, 1_000_000f / deltaUs)
        }
        return confirmedFps
    }
}

/**
 * `P0-09`: Smooth 2:1 odd-frame temporal decimator for unfocused secondary Multi-View tiles
 * receiving single-rendition `>= 48 fps` TS streams on `<= 2`-decoder TV SoCs (e.g., MediaTek
 * MT9689), halving presentation/HWC load before Media3 hits its 500 ms `dropBuffersToKeyframe()` cliff.
 */
internal class SecondaryTileFrameDecimator {
    private var skipNext = false
    private var eligible = false

    fun shouldSkipOutputFrame(
        isMultiView: Boolean,
        isPrimaryOrFocused: Boolean,
        isConstrainedSoc: Boolean,
        forceDecimation: Boolean,
        firstFrameRendered: Boolean,
        isDecodeOnlyBuffer: Boolean,
        isLastBuffer: Boolean,
        effectiveFps: Float,
    ): Boolean {
        eligible = isMultiView && !isPrimaryOrFocused && firstFrameRendered &&
            !isDecodeOnlyBuffer && !isLastBuffer && (isConstrainedSoc || forceDecimation) && effectiveFps >= 48f
        if (!eligible) skipNext = false
        return skipNext
    }

    // Media3 retries early buffers. Only its successful consumption callback advances parity.
    fun onOutputConsumed() {
        skipNext = eligible && !skipNext
        eligible = false
    }

    fun reset() {
        skipNext = false
        eligible = false
    }
}

/**
 * Extracted Media3 [RenderersFactory] construction, codec selectors, Multi-View VDEC QoS priority
 * & temporal decimation (`P0-09`), and caption lead-offset wrapper (decomposed from `IptvPlayerPool.kt`,
 * `PL-P3-1`).
 */
@OptIn(UnstableApi::class)
internal object DialbirdRenderersFactory {

    internal const val SECONDARY_CONSTRAINED_OPERATING_RATE_FPS: Float = 24f
    internal const val SECONDARY_DEFAULT_OPERATING_RATE_FPS: Float = 30f

    internal data class MultiViewQosConfig(
        val priority: Int,
        val operatingRateFps: Float?,
    )

    /**
     * `P0-09`: Computes MediaCodec QoS parameters for Multi-View tiles. Hero / focused tiles keep
     * `KEY_PRIORITY = 0` (realtime) with native operating rate; unfocused secondary tiles drop to
     * `KEY_PRIORITY = 1` (best-effort) + `KEY_OPERATING_RATE = 24f` (constrained `<= 2`-decoder
     * SoCs) or `30f` so the shared VDEC guarantees smooth hero playback.
     */
    internal fun computeMultiViewMediaFormatQos(
        isMultiView: Boolean,
        isPrimaryOrFocused: Boolean,
        isConstrainedSoc: Boolean,
    ): MultiViewQosConfig? {
        if (!isMultiView) return null
        return if (isPrimaryOrFocused) {
            MultiViewQosConfig(priority = 0, operatingRateFps = null)
        } else {
            MultiViewQosConfig(
                priority = 1,
                operatingRateFps = if (isConstrainedSoc) {
                    SECONDARY_CONSTRAINED_OPERATING_RATE_FPS
                } else {
                    SECONDARY_DEFAULT_OPERATING_RATE_FPS
                },
            )
        }
    }

    internal fun applyMultiViewMediaFormatQos(
        mediaFormat: MediaFormat,
        isMultiView: Boolean,
        isPrimaryOrFocused: Boolean,
        isConstrainedSoc: Boolean,
    ) {
        val qos = computeMultiViewMediaFormatQos(isMultiView, isPrimaryOrFocused, isConstrainedSoc) ?: return
        runCatching { mediaFormat.setInteger(MediaFormat.KEY_PRIORITY, qos.priority) }
        qos.operatingRateFps?.let { opRate ->
            runCatching { mediaFormat.setFloat(MediaFormat.KEY_OPERATING_RATE, opRate) }
        }
    }

    /** A secondary tile's presented cadence can be half its actual input rate. */
    internal fun focusedOperatingRate(original: Float, declared: Float, measured: Float): Float {
        val requested = original.takeIf { it.isFinite() && it > 0f } ?: 0f
        val source = declared.takeIf { it.isFinite() && it > 0f }
            ?: maxOf(60f, measured.takeIf { it.isFinite() } ?: 0f)
        return maxOf(source, requested)
    }

    internal inline fun requestUhdRate(
        eligible: Boolean,
        encrypted: Boolean,
        alreadySet: Boolean,
        supported: () -> Boolean,
    ): Boolean = eligible && !encrypted && !alreadySet && runCatching(supported).getOrDefault(false)

    fun build(
        context: Context,
        config: PlayerEngineConfig,
        isMultiView: Boolean,
        routingPlan: DialbirdAudioRoutingPlan,
        supportsJellyfinFfmpegAudio: Boolean,
        mediaAudioAttributes: AudioAttributes,
        bitstreamForceFailed: Boolean,
        bluetoothAudioActive: Boolean,
        isConstrainedSoc: Boolean,
        avcBudget: MultiViewAvcBudget,
        automaticSoftwareRetry: () -> Boolean,
        tileCountProvider: () -> Int,
        syncOffsetRef: AtomicLong,
        captionOffsetUsRef: AtomicLong,
        broadcastLoudnessModeProvider: () -> BroadcastLoudnessMode,
        gainPercentProvider: () -> Int,
        enableLowLatencyProvider: () -> Boolean,
        singleLiveTsProvider: () -> Boolean,
        changingChannelProvider: () -> Boolean,
        isPrimaryOrFocusedTileProvider: () -> Boolean,
        forceTemporalDecimationProvider: () -> Boolean,
        firstFrameRenderedProvider: () -> Boolean,
        declaredFpsProvider: () -> Float,
        stallDetector: AudioTrackStallDetector,
        trackedAudioTrackRef: AtomicReference<AudioTrack?>,
        mainHandler: Handler,
        onLoudnessProcessorCreated: (BroadcastLoudnessAudioProcessor) -> Unit,
        onAudioSinkCreated: (AudioSink) -> Unit,
        onAudioTrackStallRecover: (AudioTrack, Long) -> Unit,
        assHandler: AssHandler?,
        slotIndex: Int,
        streamGenProvider: () -> Long,
        precomputedAudioCapabilities: AudioCapabilities? = null,
    ): RenderersFactory {
        val extMode = if (routingPlan.preferFfmpegAudio) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        }
        // P0-07: Include isMultiView via forceLocalPcmForCapabilities so Multi-View never negotiates
        // raw AC-3/E-AC-3 passthrough while bitstreamPassthroughActive == false.
        val effectiveAudioCapabilities = precomputedAudioCapabilities
            ?: DialbirdAudioCapabilities.buildEffectiveAudioCapabilities(
                context = context,
                config = config,
                bitstreamForceFailed = bitstreamForceFailed,
                audioAttributes = mediaAudioAttributes,
                forceLocalPcmForDsp = routingPlan.forceLocalPcmForCapabilities,
                bluetoothAudioActiveOverride = bluetoothAudioActive,
            )
        val baseSelector = when {
            // Honor an explicit software preference before applying the hardware-first grid
            // default. A device with a failing hardware decoder needs a usable escape hatch.
            config.videoDecoderMode == VideoDecoderMode.SOFTWARE -> SoftwarePreferringMediaCodecSelector()
            isMultiView -> MultiViewVideoMediaCodecSelector()
            else -> MediaCodecSelector.DEFAULT
        }

        // M124: Do not blindly wrap the codec selector to remap all video/dolby-vision MIME
        // types to HEVC. Profile-aware fallback happens inside MediaCodecVideoRenderer.getDecoderInfos
        // so non-backward-compatible Profile 5 never decodes on a plain HEVC decoder with green/purple colors.
        val codecSelector = baseSelector
        val baseFactory = object : DefaultRenderersFactory(context) {
            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: java.util.ArrayList<Renderer>,
            ) {
                val dialbirdVideoRenderer = object : MediaCodecVideoRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    allowedVideoJoiningTimeMs,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                ) {
                    private val secondaryDecimator = SecondaryTileFrameDecimator()
                    private val outputCadence = MultiViewOutputCadence()
                    private var previousOutputFormat: Format? = null
                    private var configuredFocus = false
                    private var originalOperatingRate = 0f
                    private var configuredLowLatency = false
                    private var configuredUhdRate = false
                    private val decoderOwner = Any()
                    private val manageDecoders = isMultiView && isConstrainedSoc

                    private fun avcLoad(format: Format) =
                        MultiViewAvcBudget.load(format.width, format.height, format.frameRate) {
                            MediaCodecUtil.getCodecProfileAndLevel(format)?.second
                        }

                    // Media3 checks format support separately from decoder initialization.
                    // An adaptive group must skip the UHD variant during track selection too.
                    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int {
                        if (isUnsafeGridFormat(isMultiView, format)) {
                            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
                        }
                        return super.supportsFormat(mediaCodecSelector, format)
                    }

                    override fun getDecoderInfos(
                        mediaCodecSelector: MediaCodecSelector,
                        format: Format,
                        requiresSecureDecoder: Boolean,
                    ): MutableList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> {
                        // Reject only the unsafe rendition before codec creation. Media3 can
                        // still choose an HD track from the same adaptive group.
                        if (isUnsafeGridFormat(isMultiView, format)) return mutableListOf()
                        var baseInfos = super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
                        // Support queries must not acquire the software-decoder reservation.
                        val initializing = state != Renderer.STATE_DISABLED
                        val tunneling = initializing && configuration.tunneling
                        // Watchdog rebuilds also use the software-preferring selector. Only an
                        // explicit user preference may bypass the shared automatic CPU budget.
                        if (initializing && !tunneling && manageDecoders && config.videoDecoderMode == VideoDecoderMode.SOFTWARE &&
                            automaticSoftwareRetry() && !requiresSecureDecoder &&
                            baseInfos.any { IptvPlayerPool.isSoftwareCodec(it.name, it.softwareOnly) }
                        ) {
                            val load = if (format.sampleMimeType == MimeTypes.VIDEO_H264) avcLoad(format)
                                else MultiViewAvcBudget.Load.HEAVY
                            val order = avcBudget.select(
                                decoderOwner, tileCountProvider(), isPrimaryOrFocusedTileProvider(), load, retry = true,
                            )
                            if (order == MultiViewAvcBudget.Order.HARDWARE) {
                                baseInfos = baseInfos.filterNot { IptvPlayerPool.isSoftwareCodec(it.name, it.softwareOnly) }
                                    .toMutableList()
                            }
                        }
                        if (initializing && !tunneling && config.videoDecoderMode != VideoDecoderMode.SOFTWARE &&
                            MultiViewAvcBudget.eligible(
                                isMultiView, isConstrainedSoc, requiresSecureDecoder, format.sampleMimeType,
                                format.width, format.height, baseInfos.firstOrNull()?.name,
                            )
                        ) {
                            val androidAvc = MediaCodecSelector.DEFAULT
                                .getDecoderInfos(MimeTypes.VIDEO_H264, false, false)
                                .firstOrNull { it.name == "c2.android.avc.decoder" && it.isFormatSupported(context, format) }
                            if (androidAvc != null) {
                                return when (avcBudget.select(
                                    decoderOwner, tileCountProvider(), isPrimaryOrFocusedTileProvider(), avcLoad(format),
                                )) {
                                    MultiViewAvcBudget.Order.HARDWARE -> baseInfos
                                    MultiViewAvcBudget.Order.SOFTWARE_FIRST -> (listOf(androidAvc) + baseInfos).toMutableList()
                                    MultiViewAvcBudget.Order.HARDWARE_FIRST -> (baseInfos + androidAvc).toMutableList()
                                }
                            }
                        }
                        if (!format.sampleMimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) ||
                            DeviceMediaCapabilities.supportsDolbyVisionDisplay(context)
                        ) {
                            return baseInfos
                        }
                        return nonDvDecoders(
                            profile = HdrBitstreamRewriters.extractDolbyVisionProfile(format),
                            baseInfos = baseInfos,
                            secure = requiresSecureDecoder,
                            tunneling = tunneling,
                            lookup = mediaCodecSelector::getDecoderInfos,
                            isDolbyVision = { it.mimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) },
                            key = { it.name },
                        ).toMutableList()
                    }

                    override fun onCodecInitialized(
                        name: String,
                        configuration: MediaCodecAdapter.Configuration,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
                        // Record only what the successfully initialized decoder actually received.
                        val applied = configuration.mediaFormat
                        configuredUhdRate = applied.containsKey(MediaFormat.KEY_OPERATING_RATE) &&
                            runCatching { applied.getFloat(MediaFormat.KEY_OPERATING_RATE) >= 60f }.getOrDefault(false)
                        if (manageDecoders) {
                            val software = IptvPlayerPool.isSoftwareCodec(name, configuration.codecInfo.softwareOnly)
                            // Reconcile fallback and explicitly selected codecs, including non-AVC CPU load.
                            val load = when {
                                !software -> null
                                name == "c2.android.avc.decoder" -> avcLoad(configuration.format)
                                else -> MultiViewAvcBudget.Load.HEAVY
                            }
                            avcBudget.initialized(decoderOwner, load)
                        }
                    }

                    override fun onCodecReleased(name: String) {
                        if (manageDecoders) avcBudget.release(decoderOwner)
                        super.onCodecReleased(name)
                    }

                    override fun onDisabled() {
                        super.onDisabled()
                        // An abandoned initialization has no codec-release callback. Media3 may
                        // also retain a warm codec, in which case its reservation must survive.
                        if (manageDecoders && codec == null) avcBudget.release(decoderOwner)
                    }

                    override fun getCodecMaxValues(
                        codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo,
                        format: Format,
                        streamFormats: Array<Format>,
                    ): CodecMaxValues {
                        val base = super.getCodecMaxValues(codecInfo, format, streamFormats)
                        val guarded = HdrBitstreamRewriters.computeGuardedCodecMaxValues(
                            codecName = codecInfo.name,
                            format = format,
                            baseWidth = base.width,
                            baseHeight = base.height,
                            baseInputSize = base.inputSize,
                        )
                        return CodecMaxValues(guarded.width, guarded.height, guarded.inputSize)
                    }

                    override fun getMediaFormat(
                        format: Format,
                        codecMimeType: String,
                        codecMaxValues: CodecMaxValues,
                        codecOperatingRate: Float,
                        deviceNeedsNoPostProcessWorkaround: Boolean,
                        tunnelingAudioSessionId: Int,
                    ): MediaFormat {
                        val mediaFormat = super.getMediaFormat(
                            HdrBitstreamRewriters.formatForCodec(format),
                            codecMimeType,
                            codecMaxValues,
                            codecOperatingRate,
                            deviceNeedsNoPostProcessWorkaround,
                            tunnelingAudioSessionId,
                        )
                        HdrBitstreamRewriters.applyDeviceMediaFormatQuirks(mediaFormat, format)
                        configuredFocus = isPrimaryOrFocusedTileProvider()
                        originalOperatingRate = codecOperatingRate
                        applyMultiViewMediaFormatQos(
                            mediaFormat = mediaFormat,
                            isMultiView = isMultiView,
                            isPrimaryOrFocused = configuredFocus,
                            isConstrainedSoc = isConstrainedSoc,
                        )
                        return mediaFormat
                    }

                    override fun canReuseCodec(
                        codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo,
                        oldFormat: Format,
                        newFormat: Format,
                        allowMediaFormatReplacement: Boolean,
                    ): DecoderReuseEvaluation {
                        // Re-evaluate an adaptive upgrade before a small CPU tile becomes a second HD decode.
                        if (manageDecoders && (config.videoDecoderMode != VideoDecoderMode.SOFTWARE || automaticSoftwareRetry()) &&
                            codecInfo.name == "c2.android.avc.decoder" && avcLoad(newFormat) > avcLoad(oldFormat)
                        ) {
                            return DecoderReuseEvaluation(
                                codecInfo.name, oldFormat, newFormat, DecoderReuseEvaluation.REUSE_RESULT_NO,
                                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
                            )
                        }
                        if (!isMultiView && ZapDecoderRetention.needsFreshConfiguration(
                                configuredLowLatency = configuredLowLatency,
                                wantsLowLatency = enableLowLatencyProvider(),
                                configuredUhdRate = configuredUhdRate,
                                wantsUhdRate = !configuredUhdRate && canRequestUhdRate(
                                    codecInfo, newFormat, encrypted = codecInfo.secure || newFormat.drmInitData != null,
                                    alreadySet = false,
                                ),
                                newChannel = changingChannelProvider(),
                                sameSize = oldFormat.width == newFormat.width && oldFormat.height == newFormat.height,
                            )
                        ) {
                            return DecoderReuseEvaluation(
                                codecInfo.name, oldFormat, newFormat, DecoderReuseEvaluation.REUSE_RESULT_NO,
                                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
                            )
                        }
                        val overrideEval = HdrBitstreamRewriters.evaluateCodecReuseOverride(
                            codecName = codecInfo.name,
                            oldFormat = oldFormat,
                            newFormat = newFormat,
                        )
                        if (overrideEval != null) {
                            return overrideEval
                        }
                        return super.canReuseCodec(codecInfo, oldFormat, newFormat, allowMediaFormatReplacement)
                    }

                    private fun canRequestUhdRate(
                        codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo,
                        format: Format,
                        encrypted: Boolean,
                        alreadySet: Boolean,
                    ) = requestUhdRate(
                        eligible = needsUhdOperatingRate(
                            singleLiveTsProvider(), codecInfo.name, format.sampleMimeType,
                            format.width, format.height, format.frameRate, hasOperatingRate = false,
                        ),
                        encrypted = encrypted,
                        alreadySet = alreadySet,
                    ) {
                        codecInfo.capabilities?.videoCapabilities?.areSizeAndRateSupported(
                            format.width, format.height, 60.0,
                        ) == true
                    }

                    override fun getMediaCodecConfiguration(
                        codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo,
                        format: Format,
                        crypto: android.media.MediaCrypto?,
                        codecOperatingRate: Float,
                    ): MediaCodecAdapter.Configuration {
                        val cfg = super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate)
                        val lowLatency = enableLowLatencyProvider()
                        configuredLowLatency = lowLatency
                        if (!isMultiView && canRequestUhdRate(
                                codecInfo, format,
                                encrypted = crypto != null || codecInfo.secure || format.drmInitData != null,
                                alreadySet = cfg.mediaFormat.containsKey(MediaFormat.KEY_OPERATING_RATE),
                            )
                        ) {
                            cfg.mediaFormat.setFloat(MediaFormat.KEY_OPERATING_RATE, 60f)
                        }
                        if (Build.VERSION.SDK_INT >= 30 &&
                            lowLatency &&
                            codecInfo.capabilities?.isFeatureSupported(
                                MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency,
                            ) == true
                        ) {
                            cfg.mediaFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        return cfg
                    }

                    override fun processOutputBuffer(
                        positionUs: Long,
                        elapsedRealtimeUs: Long,
                        codec: MediaCodecAdapter?,
                        buffer: ByteBuffer?,
                        bufferIndex: Int,
                        bufferFlags: Int,
                        sampleCount: Int,
                        bufferPresentationTimeUs: Long,
                        isDecodeOnlyBuffer: Boolean,
                        isLastBuffer: Boolean,
                        format: Format,
                    ): Boolean {
                        if (codec != null && isMultiView) {
                            // Codec calls stay on Media3's renderer thread. Some vendor codecs
                            // reject runtime QoS changes, so only try once per focus transition.
                            val focused = isPrimaryOrFocusedTileProvider()
                            if (focused != configuredFocus) {
                                configuredFocus = focused
                                val qos = checkNotNull(computeMultiViewMediaFormatQos(true, focused, isConstrainedSoc))
                                val rate = qos.operatingRateFps ?: focusedOperatingRate(
                                    originalOperatingRate, format.frameRate, declaredFpsProvider(),
                                )
                                runCatching {
                                    codec.setParameters(android.os.Bundle().apply {
                                        putInt(MediaFormat.KEY_PRIORITY, qos.priority)
                                        putFloat(MediaFormat.KEY_OPERATING_RATE, rate)
                                    })
                                }
                            }
                            if (format != previousOutputFormat) {
                                resetOutputCadence()
                                previousOutputFormat = format
                            }
                            val fps = when {
                                format.frameRate > 0f -> format.frameRate
                                isDecodeOnlyBuffer || isLastBuffer -> 0f
                                else -> outputCadence.sample(bufferPresentationTimeUs, declaredFpsProvider())
                            }
                            if (secondaryDecimator.shouldSkipOutputFrame(
                                    isMultiView = true,
                                    isPrimaryOrFocused = focused,
                                    isConstrainedSoc = isConstrainedSoc,
                                    forceDecimation = forceTemporalDecimationProvider(),
                                    firstFrameRendered = firstFrameRenderedProvider(),
                                    isDecodeOnlyBuffer = isDecodeOnlyBuffer,
                                    isLastBuffer = isLastBuffer,
                                    effectiveFps = fps,
                                )
                            ) {
                                skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs)
                                return true
                            }
                        }
                        return super.processOutputBuffer(
                            positionUs,
                            elapsedRealtimeUs,
                            codec,
                            buffer,
                            bufferIndex,
                            bufferFlags,
                            sampleCount,
                            bufferPresentationTimeUs,
                            isDecodeOnlyBuffer,
                            isLastBuffer,
                            format,
                        )
                    }

                    override fun onProcessedOutputBuffer(presentationTimeUs: Long) {
                        super.onProcessedOutputBuffer(presentationTimeUs)
                        if (isMultiView) secondaryDecimator.onOutputConsumed()
                    }

                    private fun resetOutputCadence() {
                        secondaryDecimator.reset()
                        outputCadence.reset()
                        previousOutputFormat = null
                    }

                    override fun resetCodecStateForFlush() {
                        resetOutputCadence()
                        super.resetCodecStateForFlush()
                    }

                    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
                        resetOutputCadence()
                        super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
                    }

                    override fun onReset() {
                        // Also covers a codec whose initialization failed before onCodecInitialized.
                        if (manageDecoders) avcBudget.release(decoderOwner)
                        resetOutputCadence()
                        super.onReset()
                    }
                }
                out.add(dialbirdVideoRenderer)
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: java.util.ArrayList<Renderer>,
            ) {
                val ffmpegRenderer = if (supportsJellyfinFfmpegAudio) {
                    runCatching {
                        androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer(
                            eventHandler,
                            eventListener,
                            audioSink,
                        )
                    }.getOrNull()
                } else {
                    null
                }
                // Defer multichannel clear AAC (>2ch) on MediaCodecAudioRenderer only when the
                // FFmpeg renderer actually supports the exact format (clear, codec enabled, sink OK)
                // so encrypted AAC or unsupported sink/native setups keep the platform renderer eligible.
                val mediaCodecAudioRenderer = object : MediaCodecAudioRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    audioSink,
                ) {
                    override fun supportsFormat(
                        mediaCodecSelector: MediaCodecSelector,
                        format: Format,
                    ): Int {
                        val ffmpegSupport = ffmpegRenderer?.let { runCatching { it.supportsFormat(format) }.getOrNull() }
                        if (DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(
                                format = format,
                                supportsFfmpeg = supportsJellyfinFfmpegAudio,
                                ffmpegFormatSupport = ffmpegSupport,
                            )
                        ) {
                            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
                        }
                        return super.supportsFormat(mediaCodecSelector, format)
                    }
                }
                if (routingPlan.preferFfmpegAudio && ffmpegRenderer != null) {
                    out.add(ffmpegRenderer)
                    out.add(mediaCodecAudioRenderer)
                } else {
                    out.add(mediaCodecAudioRenderer)
                    if (ffmpegRenderer != null) {
                        out.add(ffmpegRenderer)
                    }
                }
            }

            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParameters: Boolean,
            ): AudioSink = DialbirdAudioSinkWrapper.buildAudioSink(
                effectiveAudioCapabilities = effectiveAudioCapabilities,
                routingPlan = routingPlan,
                config = config,
                bitstreamForceFailed = bitstreamForceFailed,
                bluetoothAudioActive = bluetoothAudioActive,
                enableFloatOutput = enableFloatOutput,
                enableAudioOutputPlaybackParameters = enableAudioOutputPlaybackParameters,
                broadcastLoudnessModeProvider = broadcastLoudnessModeProvider,
                gainPercentProvider = gainPercentProvider,
                syncOffsetRef = syncOffsetRef,
                stallDetector = stallDetector,
                trackedAudioTrackRef = trackedAudioTrackRef,
                streamGenProvider = streamGenProvider,
                mainHandler = mainHandler,
                onLoudnessProcessorCreated = onLoudnessProcessorCreated,
                onAudioSinkCreated = onAudioSinkCreated,
                onAudioTrackStallRecover = onAudioTrackStallRecover,
            )

            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: java.util.ArrayList<Renderer>,
            ) {
                val base = TextRenderer(output, outputLooper).apply {
                    experimentalSetLegacyDecodingEnabled(true)
                }
                out.add(
                    DialbirdCaptionLeadOffsetTextRenderer(
                        delegate = base,
                        captionOffsetUsRef = captionOffsetUsRef,
                        slotIndex = slotIndex,
                        streamGenProvider = streamGenProvider,
                    ),
                )
            }
        }
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(extMode)
            .setMediaCodecSelector(codecSelector)
        return AssOverlayController.wrapRenderersFactory(baseFactory, assHandler)
    }

    /**
     * `M124`: Profile-aware Dolby Vision decoder selection on non-DV displays:
     * - Backward-compatible HEVC base-layer profiles (`4`, `7`, `8`): prepend HEVC decoders so
     *   HDR10/SDR base-layer fallback works cleanly.
     * - Backward-compatible AVC base-layer profile (`9`): prepend AVC decoders.
     * - Profile 10 uses an AV1 base layer.
     * - Profile `5` (IPTPQc2, no backward-compatible base layer): NEVER map to a plain HEVC
     *   decoder; return only genuine `video/dolby-vision` decoders so devices without a DV
     *   decoder fail codec init cleanly and fall back to libmpv `gpu-next`.
     */
    internal fun <T> resolveNonDvDisplayDecoderInfos(
        dvProfile: Int?,
        baseInfos: List<T>,
        hevcInfosProvider: () -> List<T>,
        avcInfosProvider: () -> List<T>,
        isDolbyVisionDecoder: (T) -> Boolean = { true },
        keyOf: (T) -> Any? = { it },
        av1InfosProvider: () -> List<T> = { emptyList() },
    ): List<T> {
        fun mergeUnique(primary: List<T>, secondary: List<T>): List<T> {
            val seen = HashSet<Any?>(primary.size + secondary.size)
            val out = ArrayList<T>(primary.size + secondary.size)
            for (item in primary) {
                if (seen.add(keyOf(item))) out.add(item)
            }
            for (item in secondary) {
                if (seen.add(keyOf(item))) out.add(item)
            }
            return out
        }
        return when (dvProfile) {
            5 -> baseInfos.filter(isDolbyVisionDecoder)
            4, 7, 8 -> mergeUnique(hevcInfosProvider(), baseInfos)
            9 -> mergeUnique(avcInfosProvider(), baseInfos)
            10 -> mergeUnique(av1InfosProvider(), baseInfos)
            else -> baseInfos
        }
    }

    internal fun <T> nonDvDecoders(
        profile: Int,
        baseInfos: List<T>,
        secure: Boolean,
        tunneling: Boolean,
        lookup: (String, Boolean, Boolean) -> List<T>,
        isDolbyVision: (T) -> Boolean,
        key: (T) -> Any?,
    ): List<T> = resolveNonDvDisplayDecoderInfos(
        dvProfile = profile,
        baseInfos = baseInfos,
        hevcInfosProvider = { lookup(MimeTypes.VIDEO_H265, secure, tunneling) },
        avcInfosProvider = { lookup(MimeTypes.VIDEO_H264, secure, tunneling) },
        av1InfosProvider = { lookup(MimeTypes.VIDEO_AV1, secure, tunneling) },
        isDolbyVisionDecoder = isDolbyVision,
        keyOf = key,
    )

    // The G17 display compositor stopped responding during simultaneous UHD HEVC
    // and 1080p playback. This restriction is local to that TV and to grid renderers.
    internal fun isUnsafeGridFormat(
        grid: Boolean,
        format: Format,
        manufacturer: String = Build.MANUFACTURER,
        device: String = Build.DEVICE,
    ): Boolean = grid && device.equals("G17", ignoreCase = true) &&
        manufacturer.equals("TCL", ignoreCase = true) && format.sampleMimeType == MimeTypes.VIDEO_H265 &&
        (format.width >= 3840 || format.height >= 2160)

    // Goldfish's emulated AVC codec can stall all four tiles after the first frames.
    // Avoid a watchdog restart when Android's AVC codec is already available. Never
    // expand a secure or tunneled decoder list or override a real hardware decoder.
    internal fun <T> multiViewVideoDecoders(
        infos: List<T>,
        allowClearAvcFallback: Boolean,
        name: (T) -> String,
        isSoftware: (T) -> Boolean,
    ): List<T> {
        val hardware = infos.filterNot(isSoftware)
        if (!allowClearAvcFallback || hardware.any { name(it) != "c2.goldfish.h264.decoder" }) return hardware
        // Pie can advertise only the Android software AVC decoder. Omitting it leaves Media3
        // with audio but no selectable video track. Keep the platform's original candidate list.
        val androidAvc = infos.firstOrNull { name(it) == "c2.android.avc.decoder" }
            ?: infos.firstOrNull { name(it) == "OMX.google.h264.decoder" }
            ?: return hardware
        return listOf(androidAvc) + hardware
    }

    internal class MultiViewVideoMediaCodecSelector : MediaCodecSelector {
        override fun getDecoderInfos(
            mimeType: String,
            requiresSecureDecoder: Boolean,
            requiresTunnelingDecoder: Boolean,
        ) = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            .let { infos ->
                if (!mimeType.startsWith("video/", ignoreCase = true)) {
                    infos
                } else {
                    multiViewVideoDecoders(
                        infos,
                        allowClearAvcFallback = mimeType == MimeTypes.VIDEO_H264 &&
                            !requiresSecureDecoder && !requiresTunnelingDecoder,
                        name = { it.name },
                        isSoftware = { IptvPlayerPool.isSoftwareCodec(it.name, it.softwareOnly) },
                    )
                }
            }
    }

    internal class SoftwarePreferringMediaCodecSelector : MediaCodecSelector {
        override fun getDecoderInfos(
            mimeType: String,
            requiresSecureDecoder: Boolean,
            requiresTunnelingDecoder: Boolean,
        ) = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            .let { infos ->
                if (!mimeType.startsWith("video/", ignoreCase = true) || infos.size <= 1) {
                    infos
                } else {
                    val swFirst = infos.filter { info ->
                        IptvPlayerPool.isSoftwareCodec(info.name, info.softwareOnly)
                    }
                    val hwRest = infos.filterNot { it in swFirst }
                    (swFirst + hwRest).ifEmpty { infos }
                }
            }
    }
}

/**
 * Wraps Media3 [TextRenderer] so negative caption offsets advance subtitle presentation time
 * earlier (pulling buffered cues ahead by |offsetMs|), while positive offsets defer to the
 * overlay cue queue so live CEA-608/708 streams delay cleanly too (UI-P1-11).
 * Isolates unexpected subtitle parser [RuntimeException]s inside [render] so malformed captions
 * do not tear down video/audio playback.
 */
@OptIn(UnstableApi::class)
internal class DialbirdCaptionLeadOffsetTextRenderer(
    private val delegate: Renderer,
    private val captionOffsetUsRef: AtomicLong,
    private val slotIndex: Int = 0,
    private val streamGenProvider: () -> Long = { 0L },
    private val warnLogger: (String, Throwable) -> Unit = { msg, err ->
        runCatching { android.util.Log.w("IptvPlayerPool", msg, err) }
    },
) : Renderer by delegate {
    private var lastWarnedStreamGen: Long = Long.MIN_VALUE

    private fun shiftForLead(positionUs: Long): Long {
        val rawOffsetUs = captionOffsetUsRef.get()
        if (rawOffsetUs >= 0L || positionUs == C.TIME_UNSET) return positionUs
        val leadUs = -rawOffsetUs
        return if (positionUs <= Long.MAX_VALUE - leadUs) positionUs + leadUs else Long.MAX_VALUE
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        try {
            delegate.render(shiftForLead(positionUs), elapsedRealtimeUs)
        } catch (e: RuntimeException) {
            val gen = streamGenProvider()
            if (lastWarnedStreamGen != gen) {
                lastWarnedStreamGen = gen
                warnLogger(
                    "Isolated subtitle render failure on slot $slotIndex (streamGen=$gen)",
                    e,
                )
            }
        }
    }

    override fun disable() {
        lastWarnedStreamGen = Long.MIN_VALUE
        delegate.disable()
    }

    override fun reset() {
        lastWarnedStreamGen = Long.MIN_VALUE
        delegate.reset()
    }

    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
        delegate.resetPosition(shiftForLead(positionUs), sampleStreamIsResetToKeyFrame)
    }

    override fun supportsResetPositionWithoutKeyFrameReset(positionUs: Long): Boolean =
        delegate.supportsResetPositionWithoutKeyFrameReset(shiftForLead(positionUs))
}
