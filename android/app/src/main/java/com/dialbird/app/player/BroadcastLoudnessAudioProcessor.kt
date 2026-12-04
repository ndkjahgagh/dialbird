package com.dialbird.app.player

import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.R
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

enum class BroadcastLoudnessMode(@StringRes val labelRes: Int) {
    OFF(R.string.player_loudness_off),
    STANDARD(R.string.player_loudness_standard),
    SPEECH(R.string.player_loudness_speech),
    NIGHT(R.string.player_loudness_night);

    companion object {
        fun fromString(raw: String?): BroadcastLoudnessMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: OFF
    }
}

/** Pure DSP parameters and sample processor for IPTV broadcast loudness leveling (unit-tested on JVM). */
internal object BroadcastLoudnessDsp {

    data class ProfileParams(
        val makeupLinear: Float,
        val thresholdLinear: Float,
        val compressionRatio: Float,
        val speechLiftGain: Float,
        val ceilingLinear: Float,
    )

    data class ProcessorState(
        var envelope: Float = 0f,
        val lpPrev: FloatArray = FloatArray(MAX_CHANNELS),
    ) {
        fun reset() {
            envelope = 0f
            lpPrev.fill(0f)
        }
    }

    const val MAX_CHANNELS = 8

    fun paramsFor(mode: BroadcastLoudnessMode): ProfileParams = when (mode) {
        BroadcastLoudnessMode.OFF -> ProfileParams(1.0f, 1.0f, 1.0f, 0f, 1.0f)
        BroadcastLoudnessMode.STANDARD -> ProfileParams(
            makeupLinear = dbToLinear(6.0f),
            thresholdLinear = dbToLinear(-16.0f),
            compressionRatio = 2.6f,
            speechLiftGain = 0f,
            ceilingLinear = dbToLinear(-1.0f),
        )
        BroadcastLoudnessMode.SPEECH -> ProfileParams(
            makeupLinear = dbToLinear(7.0f),
            thresholdLinear = dbToLinear(-18.0f),
            compressionRatio = 3.0f,
            speechLiftGain = 0.35f,
            ceilingLinear = dbToLinear(-1.0f),
        )
        BroadcastLoudnessMode.NIGHT -> ProfileParams(
            makeupLinear = dbToLinear(9.0f),
            thresholdLinear = dbToLinear(-22.0f),
            compressionRatio = 6.0f,
            speechLiftGain = 0.2f,
            ceilingLinear = dbToLinear(-3.5f),
        )
    }

    private fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)

    fun processFrame(
        samples: FloatArray,
        channelCount: Int,
        sampleRateHz: Int,
        mode: BroadcastLoudnessMode,
        state: ProcessorState,
    ) {
        if (mode == BroadcastLoudnessMode.OFF) return
        val params = paramsFor(mode)
        val ch = channelCount.coerceIn(1, MAX_CHANNELS)
        var peak = 0f
        for (c in 0 until ch) {
            peak = max(peak, abs(samples[c]))
        }
        val attackCoeff = exp(-1.0 / (0.008 * sampleRateHz.coerceAtLeast(8_000))).toFloat()
        val releaseCoeff = exp(-1.0 / (0.180 * sampleRateHz.coerceAtLeast(8_000))).toFloat()
        val coeff = if (peak > state.envelope) attackCoeff else releaseCoeff
        state.envelope = coeff * state.envelope + (1f - coeff) * peak

        val env = state.envelope.coerceAtLeast(1e-5f)
        val compGain = if (env > params.thresholdLinear && params.compressionRatio > 1.0f) {
            val targetEnv = params.thresholdLinear + (env - params.thresholdLinear) / params.compressionRatio
            (targetEnv / env).coerceIn(0.15f, 1.0f)
        } else {
            1.0f
        }
        val totalGain = params.makeupLinear * compGain
        val lpAlpha = (2.0 * PI * 280.0 / sampleRateHz.coerceAtLeast(8_000)).toFloat().coerceIn(0.01f, 0.35f)
        for (c in 0 until ch) {
            var x = samples[c]
            if (params.speechLiftGain > 0f) {
                // Gentle 280 Hz high-pass presence delta boosts dialogue intelligibility on TV speakers.
                val low = state.lpPrev[c] + lpAlpha * (x - state.lpPrev[c])
                state.lpPrev[c] = low
                x += (x - low) * params.speechLiftGain
            }
            val boosted = x * totalGain
            // Soft tanh limiter prevents harsh digital clipping on sudden commercials or explosions.
            val limited = params.ceilingLinear * tanh((boosted / params.ceilingLinear).toDouble()).toFloat()
            samples[c] = limited.coerceIn(-1.0f, 1.0f)
        }
    }
}

/**
 * Zero-teardown Media3 [BaseAudioProcessor] that levels quiet `-23 LUFS` broadcast TV audio
 * using the live [modeProvider] setting without recreating ExoPlayer.
 */
@OptIn(UnstableApi::class)
internal class BroadcastLoudnessAudioProcessor(
    private val modeProvider: () -> BroadcastLoudnessMode,
) : BaseAudioProcessor() {

    private var activeChannels = 2
    private var activeSampleRate = 48_000
    private val frameScratch = FloatArray(BroadcastLoudnessDsp.MAX_CHANNELS)
    private val dspState = BroadcastLoudnessDsp.ProcessorState()

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount !in 1..BroadcastLoudnessDsp.MAX_CHANNELS) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        activeChannels = inputAudioFormat.channelCount
        activeSampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
        dspState.reset()
        return inputAudioFormat
    }

    override fun onFlush() {
        dspState.reset()
    }

    override fun onReset() {
        dspState.reset()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val mode = modeProvider()
        val ch = activeChannels
        val frameBytes = ch * 2
        val usableBytes = (remaining / frameBytes) * frameBytes
        if (usableBytes <= 0) return

        val out = replaceOutputBuffer(usableBytes)
        if (mode == BroadcastLoudnessMode.OFF) {
            val dup = inputBuffer.slice()
            dup.limit(usableBytes)
            out.put(dup)
            inputBuffer.position(inputBuffer.position() + usableBytes)
            out.flip()
            return
        }

        val frameCount = usableBytes / frameBytes
        val sr = activeSampleRate
        for (f in 0 until frameCount) {
            for (c in 0 until ch) {
                frameScratch[c] = inputBuffer.getShort().toFloat() / 32_768f
            }
            BroadcastLoudnessDsp.processFrame(frameScratch, ch, sr, mode, dspState)
            for (c in 0 until ch) {
                val pcm = (frameScratch[c] * 32_767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                out.putShort(pcm)
            }
        }
        out.flip()
    }
}
