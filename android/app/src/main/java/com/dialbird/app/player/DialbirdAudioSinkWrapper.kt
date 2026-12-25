package com.dialbird.app.player

import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import com.dialbird.app.data.config.DoviProfile7Mode
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** Main-thread budget for a logical selection. Replacing the decoder or sink cannot renew it. */
internal class AudioStallRecovery {
    private var attempted = false

    fun <T : Any> tryClaim(stalledTrack: T, generation: Long, activeTrack: T?, activeGeneration: Long): Boolean {
        if (attempted || generation != activeGeneration || stalledTrack !== activeTrack) return false
        attempted = true
        return true
    }
}

/**
 * Detects frozen `AudioTrack` playback stalls (> [stallThresholdMs] while actively writing under
 * backpressure in `PLAYSTATE_PLAYING`), escalating cleanly from `FLUSH_REPRIME` to
 * `RECREATE_OR_LPCM_FALLBACK`.
 *
 * `P0-07` & `V-NEW-2`:
 * - Default threshold is `1_500L` ms (`3x` the 500 ms AC-3 passthrough buffer) so MT9689's batched
 *   ~213.3 ms HDMI DMA head updates NEVER false-trigger.
 * - [onAudioTrackRecreated] clears transient head-position tracking WITHOUT resetting
 *   `flushAttemptedForCurrentStall`; escalation state is cleared ONLY after sustained head
 *   advancement `> sustainedAdvanceResetMs` (2 s) or an explicit channel/stream change ([reset]).
 */
internal class AudioTrackStallDetector(
    private val stallThresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS,
    private val sustainedAdvanceResetMs: Long = DEFAULT_SUSTAINED_ADVANCE_RESET_MS,
) {
    enum class Action {
        NONE,
        FLUSH_REPRIME,
        RECREATE_OR_LPCM_FALLBACK,
    }

    private var lastHeadPos: Int = -1
    @Volatile
    private var lastProgressElapsedMs: Long = Long.MIN_VALUE
    private var advancingSinceElapsedMs: Long = Long.MIN_VALUE
    @Volatile
    private var flushAttemptedForCurrentStall: Boolean = false

    /**
     * Lock-free fast-path predicate: returns `true` when either a stall timer or post-flush
     * sustained-advance recovery window is active so healthy buffers still clear escalation state.
     */
    fun hasActiveStallOrRecoveryWindow(): Boolean =
        lastProgressElapsedMs != Long.MIN_VALUE || flushAttemptedForCurrentStall

    @Synchronized
    fun observe(
        headPosition: Int,
        isPlaying: Boolean,
        isActivelyWriting: Boolean,
        nowElapsedMs: Long,
    ): Action {
        if (!isPlaying || !isActivelyWriting) {
            if (isPlaying && lastHeadPos != -1 && headPosition != lastHeadPos) {
                recordHeadAdvanceLocked(headPosition, nowElapsedMs)
            } else {
                lastHeadPos = headPosition
            }
            lastProgressElapsedMs = Long.MIN_VALUE
            return Action.NONE
        }
        if (lastProgressElapsedMs == Long.MIN_VALUE) {
            if (lastHeadPos != -1 && headPosition != lastHeadPos) {
                recordHeadAdvanceLocked(headPosition, nowElapsedMs)
            } else {
                lastHeadPos = headPosition
            }
            lastProgressElapsedMs = nowElapsedMs
            return Action.NONE
        }
        if (headPosition != lastHeadPos) {
            recordHeadAdvanceLocked(headPosition, nowElapsedMs)
            lastProgressElapsedMs = nowElapsedMs
            return Action.NONE
        }
        // Head has not moved; reset sustained-advance window.
        advancingSinceElapsedMs = Long.MIN_VALUE
        val stalledMs = nowElapsedMs - lastProgressElapsedMs
        if (stalledMs <= stallThresholdMs) {
            return Action.NONE
        }
        return if (!flushAttemptedForCurrentStall) {
            flushAttemptedForCurrentStall = true
            lastProgressElapsedMs = nowElapsedMs
            Action.FLUSH_REPRIME
        } else {
            lastProgressElapsedMs = nowElapsedMs
            Action.RECREATE_OR_LPCM_FALLBACK
        }
    }

    private fun recordHeadAdvanceLocked(headPosition: Int, nowElapsedMs: Long) {
        lastHeadPos = headPosition
        if (advancingSinceElapsedMs == Long.MIN_VALUE) {
            advancingSinceElapsedMs = nowElapsedMs
        } else if (nowElapsedMs - advancingSinceElapsedMs > sustainedAdvanceResetMs) {
            flushAttemptedForCurrentStall = false
        }
    }

    /**
     * Called inside `AudioTrackProvider` when `DefaultAudioSink` allocates a new `AudioTrack`.
     * Preserves `flushAttemptedForCurrentStall` so sink recreation cannot trap recovery in an
     * endless loop (`V-NEW-2`).
     */
    @Synchronized
    fun onAudioTrackRecreated() {
        lastHeadPos = -1
        lastProgressElapsedMs = Long.MIN_VALUE
        advancingSinceElapsedMs = Long.MIN_VALUE
    }

    /** Full reset on explicit channel change, seek discontinuity, pause, or sink teardown. */
    @Synchronized
    fun reset() {
        lastHeadPos = -1
        lastProgressElapsedMs = Long.MIN_VALUE
        advancingSinceElapsedMs = Long.MIN_VALUE
        flushAttemptedForCurrentStall = false
    }

    companion object {
        const val DEFAULT_STALL_THRESHOLD_MS: Long = 1_500L
        const val DEFAULT_SUSTAINED_ADVANCE_RESET_MS: Long = 2_000L
    }
}

/**
 * Pure audio routing plan unifying `IptvPlayerPool`, `DialbirdRenderersFactory`, and
 * `DialbirdAudioSinkWrapper` (`P0-07` & `PL-P1-12`):
 * - Multi-View ALWAYS forces LPCM (`forcePcmOutput = true`, `forceLocalPcmForCapabilities = true`,
 *   `bitstreamPassthroughActive = false`, and `preferFfmpegAudio = true` when FFmpeg is available).
 * - `allowTimeStretch = !bitstreamPassthroughActive` so `AudioOutputMode.AUTO` HDMI passthrough
 *   never feeds live speed adjustments (`0.97x..1.08x`) into a compressed bitstream sink.
 */
internal data class DialbirdAudioRoutingPlan(
    val poolDownmix: Boolean,
    val skipDownmixForSpatializer: Boolean,
    val forceLocalPcmForDsp: Boolean,
    val forceLocalPcmForCapabilities: Boolean,
    val forcePcmOutput: Boolean,
    val effectiveExtAudio: Boolean,
    val preferFfmpegAudio: Boolean,
    val bitstreamPassthroughActive: Boolean,
    val allowTimeStretch: Boolean,
    val loudnessProcessorInstalled: Boolean,
)

@OptIn(UnstableApi::class)
internal object DialbirdAudioSinkWrapper {

    const val MAT_FRAME_BYTES: Int = 61_440

    fun resolveAudioRoutingPlan(
        config: PlayerEngineConfig,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        supportsJellyfinFfmpegAudio: Boolean,
        bitstreamForceFailed: Boolean,
        bluetoothAudioActive: Boolean,
        skipDownmixForSpatializer: Boolean,
        hasPassthroughCapabilities: Boolean = true,
    ): DialbirdAudioRoutingPlan {
        val forceLocalPcmForDsp = !isMultiView &&
            (config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
                config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT)
        val effectiveSkipDownmix = !isMultiView && config.stereoDownmix && skipDownmixForSpatializer
        val poolDownmix = config.stereoDownmix && !isMultiView && !effectiveSkipDownmix
        val poolAudioMode = config.audioOutputMode
        // P0-07: Multi-View unambiguously forces LPCM across capabilities, sink, and FFmpeg routing.
        val forceLocalPcmForCapabilities = forceLocalPcmForDsp || isMultiView
        val forcePcmOutput = isMultiView ||
            poolDownmix ||
            forceLocalPcmForDsp ||
            poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
            bitstreamForceFailed ||
            bluetoothAudioActive
        val effectiveExtAudio = when {
            isMultiView -> supportsJellyfinFfmpegAudio || preferExtensionAudio
            bitstreamForceFailed || forceLocalPcmForDsp -> supportsJellyfinFfmpegAudio
            poolAudioMode == AudioOutputMode.HDMI_PASSTHROUGH && !bluetoothAudioActive -> false
            else -> preferExtensionAudio ||
                poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
                (forcePcmOutput && supportsJellyfinFfmpegAudio)
        }
        val preferFfmpegAudio = (isMultiView && supportsJellyfinFfmpegAudio) ||
            bitstreamForceFailed ||
            forceLocalPcmForDsp ||
            bluetoothAudioActive ||
            (effectiveExtAudio && poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH)
        // M253: Require actual device/route compressed bitstream capability so phones and AVR-less
        // TVs in default AUTO mode retain live time-stretch catch-up, background offload, and spatializer.
        val bitstreamPassthroughActive = !isMultiView &&
            hasPassthroughCapabilities &&
            DialbirdAudioCapabilities.isBitstreamPassthroughEligible(
                config = config,
                bitstreamForceFailed = bitstreamForceFailed,
                bluetoothAudioActive = bluetoothAudioActive,
                forceLocalPcmForDsp = forceLocalPcmForDsp,
            )
        // P0-07 / PL-P1-12: Never time-stretch when bitstream passthrough is active (including AUTO mode).
        val allowTimeStretch = !bitstreamPassthroughActive
        val loudnessProcessorInstalled = !isMultiView &&
            (poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH ||
                bitstreamForceFailed ||
                forceLocalPcmForDsp ||
                bluetoothAudioActive)
        return DialbirdAudioRoutingPlan(
            poolDownmix = poolDownmix,
            skipDownmixForSpatializer = effectiveSkipDownmix,
            forceLocalPcmForDsp = forceLocalPcmForDsp,
            forceLocalPcmForCapabilities = forceLocalPcmForCapabilities,
            forcePcmOutput = forcePcmOutput,
            effectiveExtAudio = effectiveExtAudio,
            preferFfmpegAudio = preferFfmpegAudio,
            bitstreamPassthroughActive = bitstreamPassthroughActive,
            allowTimeStretch = allowTimeStretch,
            loudnessProcessorInstalled = loudnessProcessorInstalled,
        )
    }

    /** Aligns Dolby TrueHD / MAT buffer sizes to integer multiples of [MAT_FRAME_BYTES] (61,440 bytes). */
    fun alignTrueHdMatBufferSizeBytes(rawBytes: Int): Int {
        val minMatBytes = MAT_FRAME_BYTES * 4
        val clamped = maxOf(rawBytes, minMatBytes)
        val rem = clamped % MAT_FRAME_BYTES
        return if (rem == 0) clamped else clamped + (MAT_FRAME_BYTES - rem)
    }

    /** Linearly maps audio boost percentage `100..200%` to `LoudnessEnhancer` target gain `0..1000 mB` (+10 dB). */
    fun computeLoudnessEnhancerGainMb(percent: Int): Int {
        val clamped = PlaybackConstants.clampAudioGainPercent(percent)
        return (clamped - PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) * 10
    }

    fun buildSlotAudioAttributes(
        passthroughActive: Boolean,
        stereoDownmix: Boolean,
    ): AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .setSpatializationBehavior(
            if (passthroughActive || stereoDownmix) {
                C.SPATIALIZATION_BEHAVIOR_NEVER
            } else {
                C.SPATIALIZATION_BEHAVIOR_AUTO
            },
        )
        .build()

    fun buildAudioOffloadPreferences(
        isBackgroundAudioOnly: Boolean,
        isMultiView: Boolean,
        config: PlayerEngineConfig,
        bitstreamPassthroughActive: Boolean,
    ): TrackSelectionParameters.AudioOffloadPreferences {
        val enableOffload = isBackgroundAudioOnly &&
            !isMultiView &&
            !bitstreamPassthroughActive &&
            !config.stereoDownmix &&
            config.broadcastLoudnessMode == BroadcastLoudnessMode.OFF &&
            config.clampedAudioGainPercent <= PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        return TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(
                if (enableOffload) {
                    TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                } else {
                    TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                },
            )
            .build()
    }

    fun hasTunnelingIncompatibleAudioProcessing(config: PlayerEngineConfig): Boolean =
        config.stereoDownmix ||
            config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
            config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT ||
            config.audioSyncOffsetMs != 0

    @JvmOverloads
    fun shouldEnableTunneling(
        config: PlayerEngineConfig,
        isMultiView: Boolean,
        bluetoothAudioActive: Boolean = false,
        hasActiveAudioDspOrOffset: Boolean = hasTunnelingIncompatibleAudioProcessing(config),
        playbackSpeed: Float = 1f,
    ): Boolean = config.tunneledPlayback && playbackSpeed == 1f &&
        !isMultiView && !bluetoothAudioActive && !hasActiveAudioDspOrOffset

    fun buildAudioSink(
        effectiveAudioCapabilities: AudioCapabilities,
        routingPlan: DialbirdAudioRoutingPlan,
        config: PlayerEngineConfig,
        bitstreamForceFailed: Boolean,
        bluetoothAudioActive: Boolean,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParameters: Boolean,
        broadcastLoudnessModeProvider: () -> BroadcastLoudnessMode,
        gainPercentProvider: () -> Int,
        syncOffsetRef: AtomicLong,
        stallDetector: AudioTrackStallDetector,
        trackedAudioTrackRef: AtomicReference<AudioTrack?>,
        streamGenProvider: () -> Long,
        mainHandler: Handler,
        onLoudnessProcessorCreated: (BroadcastLoudnessAudioProcessor) -> Unit,
        onAudioSinkCreated: (AudioSink) -> Unit,
        onAudioTrackStallRecover: (AudioTrack, Long) -> Unit,
    ): AudioSink {
        val processorList = ArrayList<AudioProcessor>(2)
        if (routingPlan.poolDownmix) {
            processorList += DialbirdStereoDownmixAudioProcessor()
        }
        if (routingPlan.loudnessProcessorInstalled) {
            val loudnessProc = BroadcastLoudnessAudioProcessor(
                modeProvider = broadcastLoudnessModeProvider,
                gainPercentProvider = gainPercentProvider,
            )
            onLoudnessProcessorCreated(loudnessProc)
            processorList += loudnessProc
        }
        val processors: Array<AudioProcessor> = processorList.toTypedArray()
        val audioTrackProvider = DefaultAudioSink.AudioTrackProvider { audioTrackConfig, attrs, sessionId, ctx ->
            val track = DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(
                audioTrackConfig,
                attrs,
                sessionId,
                ctx,
            )
            trackedAudioTrackRef.set(track)
            // V-NEW-2: Preserve flushAttemptedForCurrentStall across AudioTrack recreations so
            // RECREATE_OR_LPCM_FALLBACK remains reachable.
            stallDetector.onAudioTrackRecreated()
            track
        }
        // Use no-arg DefaultAudioSink.Builder() + setAudioCapabilities(effectiveAudioCapabilities)
        // so DefaultAudioSink does not register an internal AudioCapabilitiesReceiver that would
        // overwrite Dialbird's per-codec passthrough filtering or forced TrueHD eARC profile.
        @Suppress("DEPRECATION")
        val baseSink = DefaultAudioSink.Builder()
            .setAudioCapabilities(effectiveAudioCapabilities)
            .setAudioProcessors(processors)
            .setAudioTrackBufferSizeProvider(DialbirdAudioTrackBufferSizeProvider())
            .setAudioTrackProvider(audioTrackProvider)
            .setEnableFloatOutput(
                enableFloatOutput && !routingPlan.poolDownmix && !routingPlan.forceLocalPcmForDsp &&
                    (config.audioOutputMode != AudioOutputMode.HDMI_PASSTHROUGH || bitstreamForceFailed || bluetoothAudioActive),
            )
            .setEnableAudioTrackPlaybackParams(enableAudioOutputPlaybackParameters)
            .build()

        val audioTimestamp = AudioTimestamp()
        var lastTimestampFramePos = Long.MIN_VALUE
        var dispatchedTrack: AudioTrack? = null

        return object : ForwardingAudioSink(baseSink) {
            override fun supportsFormat(format: Format): Boolean {
                if (routingPlan.forcePcmOutput &&
                    (format.sampleMimeType != MimeTypes.AUDIO_RAW || !Util.isEncodingLinearPcm(format.pcmEncoding))
                ) {
                    return false
                }
                return super.supportsFormat(format)
            }

            override fun getFormatSupport(format: Format): Int {
                if (routingPlan.forcePcmOutput &&
                    (format.sampleMimeType != MimeTypes.AUDIO_RAW || !Util.isEncodingLinearPcm(format.pcmEncoding))
                ) {
                    return AudioSink.SINK_FORMAT_UNSUPPORTED
                }
                return super.getFormatSupport(format)
            }

            override fun handleBuffer(
                buffer: ByteBuffer,
                presentationTimeUs: Long,
                encodedAccessUnitCount: Int,
            ): Boolean {
                val pendingBytes = buffer.remaining()
                val consumed = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                val isBlockedWithoutProgress = !consumed && buffer.remaining() == pendingBytes
                if (!isBlockedWithoutProgress) {
                    lastTimestampFramePos = Long.MIN_VALUE
                }
                val track = trackedAudioTrackRef.get()
                if (track != null && pendingBytes > 0 &&
                    (isBlockedWithoutProgress || stallDetector.hasActiveStallOrRecoveryWindow())
                ) {
                    val headPos = runCatching { track.playbackHeadPosition }.getOrDefault(-1)
                    val playing = runCatching { track.playState == AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(false)
                    val timestampAdvanced = if (isBlockedWithoutProgress && playing) {
                        runCatching {
                            if (track.getTimestamp(audioTimestamp)) {
                                val nextFrame = audioTimestamp.framePosition
                                val moved = lastTimestampFramePos != Long.MIN_VALUE && nextFrame > lastTimestampFramePos
                                lastTimestampFramePos = nextFrame
                                moved
                            } else {
                                false
                            }
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (headPos >= 0) {
                        val effectiveActivelyBlocked = isBlockedWithoutProgress && !timestampAdvanced
                        val action = stallDetector.observe(
                            headPosition = headPos,
                            isPlaying = playing,
                            isActivelyWriting = effectiveActivelyBlocked,
                            nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
                        )
                        // P0-07: NEVER invoke mid-stream `super.flush()` behind MediaCodecAudioRenderer's
                        // back (which dropped ~213 ms and injected audio clock discontinuities).
                        // Escalate sustained stalls (>= 1,500 ms) cleanly to LPCM recovery instead.
                        if ((action == AudioTrackStallDetector.Action.FLUSH_REPRIME ||
                                action == AudioTrackStallDetector.Action.RECREATE_OR_LPCM_FALLBACK) &&
                            dispatchedTrack !== track
                        ) {
                            dispatchedTrack = track
                            val generation = streamGenProvider()
                            mainHandler.post { onAudioTrackStallRecover(track, generation) }
                        }
                    }
                }
                return consumed
            }

            override fun flush() {
                trackedAudioTrackRef.set(null)
                lastTimestampFramePos = Long.MIN_VALUE
                dispatchedTrack = null
                stallDetector.reset()
                super.flush()
            }

            override fun pause() {
                lastTimestampFramePos = Long.MIN_VALUE
                dispatchedTrack = null
                stallDetector.reset()
                super.pause()
            }

            override fun reset() {
                lastTimestampFramePos = Long.MIN_VALUE
                dispatchedTrack = null
                stallDetector.reset()
                trackedAudioTrackRef.set(null)
                super.reset()
            }

            override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                val raw = super.getCurrentPositionUs(sourceEnded)
                if (raw == AudioSink.CURRENT_POSITION_NOT_SET) return raw
                val deltaUs = syncOffsetRef.get()
                return if (deltaUs == 0L) raw else maxOf(0L, raw + deltaUs)
            }
        }.also(onAudioSinkCreated)
    }
}

@OptIn(UnstableApi::class)
internal open class DialbirdAudioTrackBufferSizeProvider : DefaultAudioTrackBufferSizeProvider(
    Builder()
        .setDtshdBufferMultiplicationFactor(4)
        .setAc3BufferMultiplicationFactor(2)
        .setPassthroughBufferDurationUs(250_000),
) {
    override fun getPassthroughBufferSizeInBytes(encoding: Int, bitrate: Int): Int {
        val base = super.getPassthroughBufferSizeInBytes(encoding, bitrate)
        return if (encoding == C.ENCODING_DOLBY_TRUEHD ||
            encoding == android.media.AudioFormat.ENCODING_DOLBY_TRUEHD ||
            encoding == android.media.AudioFormat.ENCODING_DOLBY_MAT
        ) {
            DialbirdAudioSinkWrapper.alignTrueHdMatBufferSizeBytes(base)
        } else {
            base
        }
    }
}

@OptIn(UnstableApi::class)
internal class DialbirdStereoDownmixAudioProcessor : BaseAudioProcessor() {
    private var inputChannels = 2
    private var pendingBytes = ByteArray(16)
    private var pendingLen = 0

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount <= 2) {
            pendingLen = 0
            return AudioFormat.NOT_SET
        }
        inputChannels = inputAudioFormat.channelCount
        val bytesPerFrame = inputChannels * 2
        if (pendingBytes.size < bytesPerFrame) {
            pendingBytes = ByteArray(bytesPerFrame)
        }
        pendingLen = 0
        return AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun onFlush() {
        pendingLen = 0
    }

    override fun onReset() {
        pendingLen = 0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val ch = inputChannels.coerceAtLeast(3)
        val bytesPerInputFrame = ch * 2
        if (pendingBytes.size < bytesPerInputFrame) {
            pendingBytes = ByteArray(bytesPerInputFrame)
        }
        val totalBytes = pendingLen + inputBuffer.remaining()
        val totalFrames = totalBytes / bytesPerInputFrame
        if (totalFrames <= 0) {
            val rem = inputBuffer.remaining()
            if (rem > 0) {
                inputBuffer.get(pendingBytes, pendingLen, rem)
                pendingLen += rem
            }
            return
        }

        val order = inputBuffer.order()
        val out = replaceOutputBuffer(totalFrames * 4).order(order)
        if (pendingLen > 0) {
            val need = bytesPerInputFrame - pendingLen
            inputBuffer.get(pendingBytes, pendingLen, need)
            pendingLen = 0
            val pBuf = ByteBuffer.wrap(pendingBytes, 0, bytesPerInputFrame).order(order)
            downmixFrame(pBuf, ch, out)
        }
        val directFrames = inputBuffer.remaining() / bytesPerInputFrame
        for (i in 0 until directFrames) {
            downmixFrame(inputBuffer, ch, out)
        }
        val tail = inputBuffer.remaining()
        if (tail > 0) {
            inputBuffer.get(pendingBytes, 0, tail)
            pendingLen = tail
        }
        out.flip()
    }

    private fun downmixFrame(src: ByteBuffer, ch: Int, dst: ByteBuffer) {
        val s0 = src.short.toInt()
        val s1 = src.short.toInt()
        val s2 = src.short.toInt()
        val s3 = if (ch >= 4) src.short.toInt() else 0
        val s4 = if (ch >= 5) src.short.toInt() else 0
        val s5 = if (ch >= 6) src.short.toInt() else 0
        val s6 = if (ch >= 7) src.short.toInt() else 0
        val s7 = if (ch >= 8) src.short.toInt() else 0
        for (extra in 8 until ch) {
            src.short
        }

        val rawL: Float
        val rawR: Float
        val normGain: Float
        when (ch) {
            3 -> { // 3.0: FL, FR, FC
                rawL = s0 + 0.707f * s2
                rawR = s1 + 0.707f * s2
                normGain = 1f / 1.707f
            }
            4 -> { // 4.0 Quad: FL, FR, RL, RR
                rawL = s0 + 0.707f * s2
                rawR = s1 + 0.707f * s3
                normGain = 1f / 1.707f
            }
            5 -> { // 5.0: FL, FR, FC, RL, RR
                rawL = s0 + 0.707f * s2 + 0.707f * s3
                rawR = s1 + 0.707f * s2 + 0.707f * s4
                normGain = 1f / 2.414f
            }
            6 -> { // 5.1: FL, FR, FC, LFE, RL, RR
                rawL = s0 + 0.707f * s2 + 0.5f * s3 + 0.707f * s4
                rawR = s1 + 0.707f * s2 + 0.5f * s3 + 0.707f * s5
                normGain = 1f / 2.914f
            }
            7 -> { // 6.1: FL, FR, FC, LFE, BC, RL, RR
                rawL = s0 + 0.707f * s2 + 0.5f * s3 + 0.5f * s4 + 0.707f * s5
                rawR = s1 + 0.707f * s2 + 0.5f * s3 + 0.5f * s4 + 0.707f * s6
                normGain = 1f / 3.414f
            }
            else -> { // 7.1+: FL, FR, FC, LFE, RL, RR, SL, SR
                rawL = s0 + 0.707f * s2 + 0.5f * s3 + 0.5f * s4 + 0.5f * s6
                rawR = s1 + 0.707f * s2 + 0.5f * s3 + 0.5f * s5 + 0.5f * s7
                normGain = 1f / 3.207f
            }
        }

        val lMix = (rawL * normGain).roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        val rMix = (rawR * normGain).roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        dst.putShort(lMix)
        dst.putShort(rMix)
    }
}
