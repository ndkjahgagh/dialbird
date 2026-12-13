package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlayerEngineConfig
import java.util.Locale
import kotlin.math.roundToInt

enum class DesktopWasapiRoutingMode {
    SHARED_AUTO,
    EXCLUSIVE_PCM,
    HDMI_PASSTHROUGH,
    OPTICAL_AC3_ENCODE,
}

data class DesktopAudioMatrixConfig(
    val engineConfig: PlayerEngineConfig = PlayerEngineConfig(),
    val routingMode: DesktopWasapiRoutingMode? = null,
    val exclusivePcm: Boolean = false,
    val opticalAc3Encode: Boolean = false,
    val audioBufferSeconds: Double = MpvAudioMatrix.DEFAULT_WASAPI_AUDIO_BUFFER_SEC,
    val channelStepDownOrder: List<String> = MpvAudioMatrix.DEFAULT_CHANNEL_STEP_DOWN,
    val audioDevice: String = "auto",
)

/**
 * Pure audio routing, WASAPI Exclusive fallback step-down, S/PDIF codec ordering, loudness filter
 * chain, and Multi-View effective audibility rules for [LibMpvPlaybackEngine].
 */
internal object MpvAudioMatrix {
    const val WASAPI_AUDIO_CATEGORY = "AudioCategory_Media"
    const val WASAPI_AUDIO_CATEGORY_ID = 11
    const val DEFAULT_WASAPI_AUDIO_BUFFER_SEC = 0.05
    const val MIN_WASAPI_AUDIO_BUFFER_SEC = 0.05
    const val MAX_WASAPI_AUDIO_BUFFER_SEC = 0.50
    const val WASAPI_STEP_DEBOUNCE_MS = 250L
    const val WASAPI_STEP_TIME_UNSET = Long.MIN_VALUE
    private const val SHARED_PCM_STEP = 3

    val DEFAULT_CHANNEL_STEP_DOWN: List<String> = listOf("7.1", "5.1", "stereo")

    val PLEX_STABILITY_OPTIONS: Map<String, String> = linkedMapOf(
        "audio-fallback-to-null" to "yes",
        "ad-lavc-downmix" to "no",
        "demuxer-mkv-probe-start-time" to "no",
        "af-defaults" to "lavrresample:o=[surround_mix_level=1]",
        "audio-swresample-o" to "surround_mix_level=1",
    )

    /** mpv's effective-mute rule: a multi-view tile is only heard while it owns the focused audio slot. */
    fun isAudibleSlot(
        userMuted: Boolean,
        userVolume: Float,
        isMultiView: Boolean,
        slotId: Int,
        focusedAudioSlotId: Int,
    ): Boolean = !(userMuted || userVolume <= 0.001f || (isMultiView && slotId != focusedAudioSlotId))

    /**
     * Clamps WASAPI `audio-buffer` to `>= 0.05` seconds and aligns to 10ms device-period
     * increments (Kodi clean-room Exclusive hardening).
     */
    fun clampWasapiAudioBufferSec(seconds: Double): Double {
        if (seconds.isNaN() || seconds.isInfinite()) return MIN_WASAPI_AUDIO_BUFFER_SEC
        val clamped = seconds.coerceIn(MIN_WASAPI_AUDIO_BUFFER_SEC, MAX_WASAPI_AUDIO_BUFFER_SEC)
        return ((clamped * 100.0).roundToInt() / 100.0).coerceAtLeast(MIN_WASAPI_AUDIO_BUFFER_SEC)
    }

    // Changing PCM channel layouts cannot repair a rejected encoded bitstream. A single
    // WASAPI error may be all mpv sends, so recover on that event instead of waiting for more.
    fun wasapiStepAfterFailure(current: Int, codec: String?, passthrough: String?): Int? {
        if (current >= SHARED_PCM_STEP) return null
        val encoded = !codec.isNullOrBlank() && passthrough.orEmpty().split(',').any {
            it == codec || (codec == "dts" && it == "dts-hd")
        }
        return if (encoded) SHARED_PCM_STEP else current + 1
    }

    /** Kodi clean-room WASAPI Exclusive `7.1 -> 5.1 -> stereo -> shared` fallback step-down sequence. */
    fun nextWasapiExclusiveFallbackStep(stepIndex: Int): Pair<String, Boolean>? = when (stepIndex) {
        0 -> "7.1,5.1,stereo" to true
        1 -> "5.1,stereo" to true
        2 -> "stereo" to true
        SHARED_PCM_STEP -> "7.1,5.1,stereo" to false
        else -> null
    }

    fun isWasapiExclusiveFormatFailureLog(text: String, prefix: String? = null): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        val isWasapi = prefix.equals("ao/wasapi", ignoreCase = true) ||
            "wasapi" in lower || "ao/" in lower || "audclnt" in lower
        if (!isWasapi) return false
        return "unsupported format" in lower ||
            "audclnt_e_unsupported_format" in lower ||
            "audclnt_e_device_in_use" in lower ||
            "failed to initialize" in lower ||
            "exclusive mode not allowed" in lower ||
            "device in use" in lower
    }

    /**
     * Builds the `audio-spdif` codec list for Windows WASAPI Exclusive HDMI bitstreaming.
     *
     * CRITICAL `plexinc/plex-media-player` P0-4 rule: NEVER place `dts` before or alongside
     * `dts-hd`, or libmpv/FFmpeg matches lossy DTS core instead of DTS-HD MA / DTS:X.
     */
    fun buildAudioSpdifString(
        codecs: Set<PlexAudioPassthroughCodec>,
        forceTrueHd: Boolean = false,
    ): String {
        val ordered = ArrayList<String>(4)
        if (PlexAudioPassthroughCodec.AC3 in codecs) {
            ordered.add("ac3")
        }
        if (PlexAudioPassthroughCodec.EAC3 in codecs || PlexAudioPassthroughCodec.EAC3_JOC in codecs) {
            ordered.add("eac3")
        }
        if (PlexAudioPassthroughCodec.DTS_HD in codecs) {
            ordered.add("dts-hd")
        } else if (PlexAudioPassthroughCodec.DTS in codecs) {
            ordered.add("dts")
        }
        if (PlexAudioPassthroughCodec.TRUEHD in codecs || forceTrueHd) {
            ordered.add("truehd")
        }
        return ordered.joinToString(",")
    }

    fun effectiveAudioMatrixConfig(
        overrides: DesktopAudioMatrixConfig,
        config: PlayerEngineConfig,
        activeStep: Int,
    ): DesktopAudioMatrixConfig {
        if (activeStep <= 0) {
            return overrides.copy(engineConfig = config)
        }
        val fallback = nextWasapiExclusiveFallbackStep(activeStep) ?: nextWasapiExclusiveFallbackStep(SHARED_PCM_STEP)
            ?: return overrides.copy(engineConfig = config)
        val (channelsOverride, exclusive) = fallback
        return overrides.copy(
            engineConfig = config,
            channelStepDownOrder = listOf(channelsOverride),
            exclusivePcm = exclusive,
            routingMode = if (!exclusive && overrides.routingMode != DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE) {
                DesktopWasapiRoutingMode.SHARED_AUTO
            } else {
                overrides.routingMode
            },
        )
    }

    fun buildDesktopAudioOptions(config: PlayerEngineConfig): Map<String, String> =
        buildDesktopAudioOptions(DesktopAudioMatrixConfig(engineConfig = config))

    fun buildDesktopAudioOptions(matrix: DesktopAudioMatrixConfig): Map<String, String> {
        val normalized = matrix.engineConfig.normalized()
        val opts = LinkedHashMap<String, String>(14)
        opts.putAll(PLEX_STABILITY_OPTIONS)
        opts["ao"] = "wasapi"
        opts["audio-buffer"] = String.format(Locale.US, "%.2f", clampWasapiAudioBufferSec(matrix.audioBufferSeconds))
        matrix.audioDevice.trim().takeIf { it.isNotEmpty() && !it.equals("auto", ignoreCase = true) }?.let {
            opts["audio-device"] = it
        }

        val stepDown = matrix.channelStepDownOrder
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { DEFAULT_CHANNEL_STEP_DOWN }
            .joinToString(",")

        val spdif = buildAudioSpdifString(
            codecs = normalized.plexAudioPassthroughCodecs,
            forceTrueHd = normalized.forceTrueHdPassthrough,
        )

        val opticalAc3 = matrix.opticalAc3Encode || matrix.routingMode == DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE
        if (opticalAc3) {
            opts["audio-exclusive"] = if (matrix.exclusivePcm && !normalized.stereoDownmix) "yes" else "no"
            opts["audio-spdif"] = ""
            opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else "5.1,stereo"
            opts["af"] = "@ac3:lavcac3enc=tospdif=yes"
            return opts
        }

        when (matrix.routingMode) {
            DesktopWasapiRoutingMode.SHARED_AUTO -> {
                opts["audio-exclusive"] = "no"
                opts["audio-spdif"] = ""
                opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else stepDown
            }
            DesktopWasapiRoutingMode.EXCLUSIVE_PCM -> {
                opts["audio-exclusive"] = if (normalized.stereoDownmix) "no" else "yes"
                opts["audio-spdif"] = ""
                opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else stepDown
            }
            DesktopWasapiRoutingMode.HDMI_PASSTHROUGH, null -> {
                if (matrix.exclusivePcm && !normalized.stereoDownmix && matrix.routingMode == null) {
                    opts["audio-exclusive"] = "yes"
                    opts["audio-spdif"] = if (normalized.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH) spdif else ""
                    opts["audio-channels"] = stepDown
                } else {
                    val wantsPassthrough = !normalized.stereoDownmix && (
                        normalized.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH ||
                            (normalized.audioOutputMode == AudioOutputMode.AUTO && normalized.plexAudioPassthroughCodecs.isNotEmpty())
                        )
                    if (wantsPassthrough && spdif.isNotEmpty()) {
                        opts["audio-exclusive"] = "yes"
                        opts["audio-spdif"] = spdif
                        opts["audio-channels"] = stepDown
                    } else {
                        opts["audio-exclusive"] = "no"
                        opts["audio-spdif"] = ""
                        opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else stepDown
                    }
                }
            }
            DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE -> Unit // handled above
        }
        return opts
    }

    fun buildDesktopAudioFilterChain(
        loudnessMode: BroadcastLoudnessMode,
        opticalAc3Encode: Boolean,
    ): String {
        val filters = ArrayList<String>(2)
        when (loudnessMode) {
            BroadcastLoudnessMode.OFF -> Unit
            BroadcastLoudnessMode.STANDARD -> filters.add("lavfi=[loudnorm=I=-16:TP=-1.5:LRA=11]")
            BroadcastLoudnessMode.SPEECH -> filters.add("lavfi=[dynaudnorm=f=150:g=15:p=0.9]")
            BroadcastLoudnessMode.NIGHT -> filters.add("lavfi=[loudnorm=I=-23:TP=-2.0:LRA=6]")
        }
        if (opticalAc3Encode) {
            filters.add("@ac3:lavcac3enc=tospdif=yes")
        }
        return filters.joinToString(",")
    }
}
