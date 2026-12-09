package com.dialbird.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/** Pure DSP parameters and sample processor for IPTV broadcast loudness leveling (unit-tested on JVM). */
internal object BroadcastLoudnessDsp {

    data class ProfileParams(
        val makeupLinear: Float,
        val thresholdLinear: Float,
        val compressionRatio: Float,
        val speechLiftGain: Float,
        val ceilingLinear: Float,
    )

    internal class CompiledDspConfig(
        val mode: BroadcastLoudnessMode,
        val gainPercent: Int,
        val sampleRateHz: Int,
        val params: ProfileParams,
        val userGainLinear: Float,
        val ceilingLinear: Float,
        val attackCoeff: Float,
        val releaseCoeff: Float,
        val lpAlpha: Float,
    )

    data class ProcessorState(
        var envelope: Float = 0f,
        val lpPrev: FloatArray = FloatArray(MAX_CHANNELS),
    ) {
        internal var cachedMode: BroadcastLoudnessMode? = null
        internal var cachedGainPercent: Int = Int.MIN_VALUE
        internal var cachedSampleRateHz: Int = -1
        internal var cachedConfig: CompiledDspConfig? = null

        fun reset() {
            envelope = 0f
            lpPrev.fill(0f)
        }
    }

    const val MAX_CHANNELS = 8

    private val PARAMS_OFF = ProfileParams(1.0f, 1.0f, 1.0f, 0f, 1.0f)
    private val PARAMS_STANDARD = ProfileParams(
        makeupLinear = dbToLinear(6.0f),
        thresholdLinear = dbToLinear(-16.0f),
        compressionRatio = 2.6f,
        speechLiftGain = 0f,
        ceilingLinear = dbToLinear(-1.0f),
    )
    private val PARAMS_SPEECH = ProfileParams(
        makeupLinear = dbToLinear(7.0f),
        thresholdLinear = dbToLinear(-18.0f),
        compressionRatio = 3.0f,
        speechLiftGain = 0.35f,
        ceilingLinear = dbToLinear(-1.0f),
    )
    private val PARAMS_NIGHT = ProfileParams(
        makeupLinear = dbToLinear(9.0f),
        thresholdLinear = dbToLinear(-22.0f),
        compressionRatio = 6.0f,
        speechLiftGain = 0.2f,
        ceilingLinear = dbToLinear(-3.5f),
    )
    private val OFF_CEILING_LINEAR: Float = dbToLinear(-0.5f)

    fun paramsFor(mode: BroadcastLoudnessMode): ProfileParams = when (mode) {
        BroadcastLoudnessMode.OFF -> PARAMS_OFF
        BroadcastLoudnessMode.STANDARD -> PARAMS_STANDARD
        BroadcastLoudnessMode.SPEECH -> PARAMS_SPEECH
        BroadcastLoudnessMode.NIGHT -> PARAMS_NIGHT
    }

    internal fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)

    internal fun linearToDb(linear: Float): Float = 20f * log10(linear.coerceAtLeast(1e-5f))

    /** Maps `100..200%` user audio gain to `0.0..+10.0 dB` boost. */
    internal fun gainPercentToDb(percent: Int): Float =
        (PlaybackConstants.clampAudioGainPercent(percent) - PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) * 0.1f

    internal fun gainPercentToLinear(percent: Int): Float = dbToLinear(gainPercentToDb(percent))

    internal fun compileConfig(
        mode: BroadcastLoudnessMode,
        gainPercent: Int,
        sampleRateHz: Int,
        state: ProcessorState,
    ): CompiledDspConfig {
        val clampedGain = PlaybackConstants.clampAudioGainPercent(gainPercent)
        val safeRate = sampleRateHz.coerceAtLeast(8_000)
        val existing = state.cachedConfig
        if (existing != null &&
            state.cachedMode == mode &&
            state.cachedGainPercent == clampedGain &&
            state.cachedSampleRateHz == safeRate
        ) {
            return existing
        }
        val params = paramsFor(mode)
        val built = CompiledDspConfig(
            mode = mode,
            gainPercent = clampedGain,
            sampleRateHz = safeRate,
            params = params,
            userGainLinear = gainPercentToLinear(clampedGain),
            ceilingLinear = if (mode == BroadcastLoudnessMode.OFF) OFF_CEILING_LINEAR else params.ceilingLinear,
            attackCoeff = exp(-1.0 / (0.008 * safeRate)).toFloat(),
            releaseCoeff = exp(-1.0 / (0.180 * safeRate)).toFloat(),
            lpAlpha = (2.0 * PI * 280.0 / safeRate).toFloat().coerceIn(0.01f, 0.35f),
        )
        state.cachedMode = mode
        state.cachedGainPercent = clampedGain
        state.cachedSampleRateHz = safeRate
        state.cachedConfig = built
        return built
    }

    fun processFrame(
        samples: FloatArray,
        channelCount: Int,
        sampleRateHz: Int,
        mode: BroadcastLoudnessMode,
        state: ProcessorState,
    ) {
        processFrameWithGain(
            samples = samples,
            channelCount = channelCount,
            sampleRateHz = sampleRateHz,
            mode = mode,
            gainPercent = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
            state = state,
        )
    }

    /**
     * Applies broadcast loudness leveling ([mode]) and user PCM boost ([gainPercent], 100..200%)
     * with soft `tanh` ceiling limiting, returning the effective applied gain in dB.
     */
    fun processFrameWithGain(
        samples: FloatArray,
        channelCount: Int,
        sampleRateHz: Int,
        mode: BroadcastLoudnessMode,
        gainPercent: Int,
        state: ProcessorState,
    ): Float {
        val clampedGain = PlaybackConstants.clampAudioGainPercent(gainPercent)
        if (mode == BroadcastLoudnessMode.OFF && clampedGain <= PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) {
            return 0f
        }
        val cfg = compileConfig(mode, clampedGain, sampleRateHz, state)
        val totalGain = processFrameCompiled(samples, channelCount, cfg, state)
        return linearToDb(totalGain)
    }

    /** Hot-path per-frame processor with zero allocations or `pow`/`exp`/`log10` calls; returns linear total gain. */
    internal fun processFrameCompiled(
        samples: FloatArray,
        channelCount: Int,
        cfg: CompiledDspConfig,
        state: ProcessorState,
    ): Float {
        val params = cfg.params
        val ch = channelCount.coerceIn(1, MAX_CHANNELS)
        var peak = 0f
        for (c in 0 until ch) {
            peak = max(peak, abs(samples[c]))
        }
        val coeff = if (peak > state.envelope) cfg.attackCoeff else cfg.releaseCoeff
        state.envelope = coeff * state.envelope + (1f - coeff) * peak

        val env = state.envelope.coerceAtLeast(1e-5f)
        val compGain = if (cfg.mode != BroadcastLoudnessMode.OFF &&
            env > params.thresholdLinear &&
            params.compressionRatio > 1.0f
        ) {
            val targetEnv = params.thresholdLinear + (env - params.thresholdLinear) / params.compressionRatio
            (targetEnv / env).coerceIn(0.15f, 1.0f)
        } else {
            1.0f
        }
        val totalGain = params.makeupLinear * compGain * cfg.userGainLinear
        val ceiling = cfg.ceilingLinear
        val invCeiling = 1.0 / ceiling.toDouble()
        val lpAlpha = cfg.lpAlpha
        val speechLift = params.speechLiftGain
        for (c in 0 until ch) {
            var x = samples[c]
            if (speechLift > 0f) {
                // Gentle 280 Hz high-pass presence delta boosts dialogue intelligibility on TV speakers.
                val low = state.lpPrev[c] + lpAlpha * (x - state.lpPrev[c])
                state.lpPrev[c] = low
                x += (x - low) * speechLift
            }
            val boosted = x * totalGain
            // Soft tanh limiter prevents harsh digital clipping on sudden commercials or explosions.
            val limited = ceiling * tanh(boosted.toDouble() * invCeiling).toFloat()
            samples[c] = limited.coerceIn(-1.0f, 1.0f)
        }
        return totalGain
    }
}

/**
 * Zero-teardown Media3 [BaseAudioProcessor] that levels quiet `-23 LUFS` broadcast TV audio and
 * optional >100% PCM boost using live [modeProvider] and [gainPercentProvider] without recreating
 * ExoPlayer, exposing measured/applied gain dB for UI & diagnostics feedback.
 */
@OptIn(UnstableApi::class)
internal class BroadcastLoudnessAudioProcessor(
    private val modeProvider: () -> BroadcastLoudnessMode,
    private val gainPercentProvider: () -> Int = { PlaybackConstants.MIN_AUDIO_GAIN_PERCENT },
) : BaseAudioProcessor() {

    private var activeEncoding = C.ENCODING_PCM_16BIT
    private var activeChannels = 2
    private var activeSampleRate = 48_000
    private var activeFrameBytes = 4
    private var configuredPcm = false
    private val frameScratch = FloatArray(BroadcastLoudnessDsp.MAX_CHANNELS)
    private val dspState = BroadcastLoudnessDsp.ProcessorState()
    private val pendingBytes = ByteArray(BroadcastLoudnessDsp.MAX_CHANNELS * 4)
    private var pendingLen = 0
    private val pendingFrameBuf = ByteBuffer.wrap(pendingBytes)

    @Volatile
    var measuredAppliedGainDb: Float = 0f
        private set

    @Volatile
    var isDspActive: Boolean = false
        private set

    fun isConfiguredAndReady(): Boolean = configuredPcm

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount !in 1..BroadcastLoudnessDsp.MAX_CHANNELS) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        activeEncoding = encoding
        activeChannels = inputAudioFormat.channelCount
        activeSampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        activeFrameBytes = activeChannels * bytesPerSample
        configuredPcm = true
        pendingLen = 0
        dspState.reset()
        measuredAppliedGainDb = 0f
        isDspActive = false
        return inputAudioFormat
    }

    override fun onFlush() {
        pendingLen = 0
        dspState.reset()
        measuredAppliedGainDb = 0f
    }

    override fun onReset() {
        configuredPcm = false
        pendingLen = 0
        dspState.reset()
        measuredAppliedGainDb = 0f
        isDspActive = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0 || !configuredPcm) return
        val frameBytes = activeFrameBytes
        val totalBytes = pendingLen + remaining
        val totalFrames = totalBytes / frameBytes
        if (totalFrames <= 0) {
            // Buffer partial frame tail so every byte of inputBuffer is consumed (prevents ExoPlayer livelock).
            inputBuffer.get(pendingBytes, pendingLen, remaining)
            pendingLen += remaining
            return
        }

        val mode = modeProvider()
        val gainPercent = PlaybackConstants.clampAudioGainPercent(gainPercentProvider())
        val ch = activeChannels
        val isFloat = activeEncoding == C.ENCODING_PCM_FLOAT
        val dspNeeded = mode != BroadcastLoudnessMode.OFF || gainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        isDspActive = dspNeeded

        val order: ByteOrder = inputBuffer.order()
        val out = replaceOutputBuffer(totalFrames * frameBytes).order(order)
        if (!dspNeeded) {
            measuredAppliedGainDb = 0f
            if (pendingLen > 0) {
                val need = frameBytes - pendingLen
                inputBuffer.get(pendingBytes, pendingLen, need)
                pendingLen = 0
                out.put(pendingBytes, 0, frameBytes)
            }
            val directFrames = inputBuffer.remaining() / frameBytes
            val directBytes = directFrames * frameBytes
            if (directBytes > 0) {
                val dup = inputBuffer.slice()
                dup.limit(directBytes)
                out.put(dup)
                inputBuffer.position(inputBuffer.position() + directBytes)
            }
            val tail = inputBuffer.remaining()
            if (tail > 0) {
                inputBuffer.get(pendingBytes, 0, tail)
                pendingLen = tail
            }
            out.flip()
            return
        }

        val cfg = BroadcastLoudnessDsp.compileConfig(mode, gainPercent, activeSampleRate, dspState)
        var gainLinearSum = 0.0
        if (pendingLen > 0) {
            val need = frameBytes - pendingLen
            inputBuffer.get(pendingBytes, pendingLen, need)
            pendingLen = 0
            pendingFrameBuf.order(order)
            pendingFrameBuf.clear()
            pendingFrameBuf.limit(frameBytes)
            gainLinearSum += processSingleFrame(pendingFrameBuf, out, ch, isFloat, cfg)
        }
        val directFrames = inputBuffer.remaining() / frameBytes
        for (f in 0 until directFrames) {
            gainLinearSum += processSingleFrame(inputBuffer, out, ch, isFloat, cfg)
        }
        val tail = inputBuffer.remaining()
        if (tail > 0) {
            inputBuffer.get(pendingBytes, 0, tail)
            pendingLen = tail
        }
        measuredAppliedGainDb = if (totalFrames > 0) {
            BroadcastLoudnessDsp.linearToDb((gainLinearSum / totalFrames).toFloat())
        } else {
            0f
        }
        out.flip()
    }

    private fun processSingleFrame(
        src: ByteBuffer,
        dst: ByteBuffer,
        ch: Int,
        isFloat: Boolean,
        cfg: BroadcastLoudnessDsp.CompiledDspConfig,
    ): Float {
        if (isFloat) {
            for (c in 0 until ch) {
                frameScratch[c] = src.getFloat()
            }
        } else {
            for (c in 0 until ch) {
                frameScratch[c] = src.getShort().toFloat() / 32_768f
            }
        }
        val totalGain = BroadcastLoudnessDsp.processFrameCompiled(frameScratch, ch, cfg, dspState)
        if (isFloat) {
            for (c in 0 until ch) {
                dst.putFloat(frameScratch[c].coerceIn(-1.0f, 1.0f))
            }
        } else {
            for (c in 0 until ch) {
                val pcm = (frameScratch[c] * 32_767f).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                dst.putShort(pcm)
            }
        }
        return totalGain
    }
}
