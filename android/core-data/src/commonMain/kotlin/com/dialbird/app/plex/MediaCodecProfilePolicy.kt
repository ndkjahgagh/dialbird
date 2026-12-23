package com.dialbird.app.plex

import com.dialbird.app.player.DeviceCapabilitySnapshot

/**
 * Shared codec capability policy used by both [PlexClient] and
 * [com.dialbird.app.jellyfin.JellyfinClient] so Direct Play, Direct Stream,
 * and Controlled Transcode profiles stay consistent across both media servers
 * and respect [DeviceCapabilitySnapshot.bluetoothAudioActive],
 * [DeviceCapabilitySnapshot.passthroughAudioCodecs], and [ffmpegAudioAvailable].
 */
internal object MediaCodecProfilePolicy {
    val PLEX_ALWAYS_SUPPORTED_AUDIO_CODECS = listOf(
        "aac", "flac", "alac", "opus", "vorbis", "mp3", "mp2", "pcm", "xhe-aac",
    )
    val PLEX_LGPL_AUDIO_CODECS = listOf(
        "ac3", "eac3", "truehd", "dca", "ac4", "mlp", "wavpack", "wmapro", "wmalossless", "wmav2", "ape",
    )

    val JELLYFIN_DEFAULT_DIRECT_PLAY_VIDEO_CODECS = listOf(
        "h264", "hevc", "av1", "vp9", "mpeg2video", "vc1", "vvc",
    )
    val JELLYFIN_ALL_LGPL_AUDIO_CODECS = listOf(
        "aac", "mp3", "mp2", "ac3", "eac3", "truehd", "dca", "dts",
        "flac", "alac", "opus", "vorbis", "pcm_s16le", "pcm_s24le", "wmav2",
        "wmapro", "wmalossless", "mlp", "wavpack", "ape", "ac4", "xhe-aac",
    )
    val PASSTHROUGH_GATED_AUDIO_CODECS = setOf(
        "ac3", "eac3", "dts", "dca", "truehd", "ac4", "dts-uhd", "dtsx", "mha1", "mhm1", "iamf",
    )

    fun effectivePassthroughAudioCodecs(deviceCapabilities: DeviceCapabilitySnapshot?): Set<String> =
        if (deviceCapabilities == null || deviceCapabilities.bluetoothAudioActive) {
            emptySet()
        } else {
            deviceCapabilities.passthroughAudioCodecs
        }

    fun supportsAudioCodec(
        codec: String,
        ffmpegAudioAvailable: Boolean,
        effectivePassthrough: Set<String>,
    ): Boolean = ffmpegAudioAvailable ||
        codec in effectivePassthrough ||
        (codec == "dca" && "dts" in effectivePassthrough) ||
        (codec == "dts" && "dca" in effectivePassthrough)

    fun plexDirectPlayVideoCodecs(deviceCapabilities: DeviceCapabilitySnapshot?): List<String> {
        if (deviceCapabilities == null) {
            return listOf("hevc", "h264", "vp9", "av1", "vc1", "vvc")
        }
        val ordered = listOf("hevc", "h264", "vp9", "av1", "mpeg2video", "vc1", "vvc")
        val filtered = ordered.filter { codec ->
            codec in deviceCapabilities.videoCodecs ||
                (codec == "vc1" && deviceCapabilities.supportsVc1Hardware) ||
                (codec == "vvc" && deviceCapabilities.supportsVvcHardware)
        }
        return filtered.ifEmpty { listOf("hevc", "h264", "vp9") }
    }

    fun plexDirectPlayAudioCodecs(
        deviceCapabilities: DeviceCapabilitySnapshot?,
        ffmpegAudioAvailable: Boolean,
    ): List<String> {
        val effectivePassthrough = effectivePassthroughAudioCodecs(deviceCapabilities)
        val out = LinkedHashSet<String>()
        out.addAll(PLEX_ALWAYS_SUPPORTED_AUDIO_CODECS)
        if (ffmpegAudioAvailable) {
            out.addAll(PLEX_LGPL_AUDIO_CODECS)
        } else {
            for (codec in PLEX_LGPL_AUDIO_CODECS) {
                if (supportsAudioCodec(codec, ffmpegAudioAvailable = false, effectivePassthrough = effectivePassthrough)) {
                    out.add(codec)
                }
            }
        }
        appendPremiumPassthroughAudio(out, deviceCapabilities, effectivePassthrough)
        return out.toList()
    }

    /** A server that names no codec is trusted. DTS and HEVC go by more than one name. */
    fun plexCodecAllowed(granted: String, allowed: List<String>): Boolean = when (val codec = granted.trim().lowercase()) {
        "" -> true
        "dts", "dca-ma" -> "dca" in allowed
        "h265" -> "hevc" in allowed
        else -> codec in allowed
    }

    fun plexDirectStreamVideoCodecs(deviceCapabilities: DeviceCapabilitySnapshot?): List<String> {
        if (deviceCapabilities == null) return listOf("hevc", "h264", "vp9", "av1")
        return listOf("hevc", "h264", "vp9", "av1")
            .filter { it in deviceCapabilities.videoCodecs }
            .ifEmpty { listOf("hevc", "h264") }
    }

    fun plexDirectStreamAudioCodecs(
        deviceCapabilities: DeviceCapabilitySnapshot?,
        ffmpegAudioAvailable: Boolean,
    ): List<String> {
        val effectivePassthrough = effectivePassthroughAudioCodecs(deviceCapabilities)
        return buildList {
            add("aac")
            if (supportsAudioCodec("ac3", ffmpegAudioAvailable, effectivePassthrough)) add("ac3")
            if (supportsAudioCodec("eac3", ffmpegAudioAvailable, effectivePassthrough)) add("eac3")
            if (supportsAudioCodec("dca", ffmpegAudioAvailable, effectivePassthrough)) add("dca")
            if (supportsAudioCodec("truehd", ffmpegAudioAvailable, effectivePassthrough)) add("truehd")
            add("flac")
            add("opus")
            if (supportsAudioCodec("ac4", ffmpegAudioAvailable, effectivePassthrough)) add("ac4")
        }
    }

    fun plexControlledTranscodeVideoCodecs(deviceCapabilities: DeviceCapabilitySnapshot?): List<String> {
        if (deviceCapabilities == null) return listOf("hevc", "h264")
        return listOf("hevc", "h264")
            .filter { it in deviceCapabilities.videoCodecs }
            .ifEmpty { listOf("h264") }
    }

    fun plexControlledTranscodeAudioCodecs(
        deviceCapabilities: DeviceCapabilitySnapshot?,
        ffmpegAudioAvailable: Boolean,
    ): List<String> {
        val effectivePassthrough = effectivePassthroughAudioCodecs(deviceCapabilities)
        return buildList {
            add("aac")
            if (supportsAudioCodec("ac3", ffmpegAudioAvailable, effectivePassthrough)) add("ac3")
            if (supportsAudioCodec("eac3", ffmpegAudioAvailable, effectivePassthrough)) add("eac3")
        }
    }

    fun jellyfinDirectPlayVideoCodecs(deviceCapabilities: DeviceCapabilitySnapshot?): List<String> =
        deviceCapabilities?.directPlayVideoCodecs() ?: JELLYFIN_DEFAULT_DIRECT_PLAY_VIDEO_CODECS

    fun jellyfinDirectPlayAudioCodecs(
        deviceCapabilities: DeviceCapabilitySnapshot?,
        ffmpegAudioAvailable: Boolean,
    ): List<String> {
        if (deviceCapabilities == null) {
            return if (ffmpegAudioAvailable) {
                JELLYFIN_ALL_LGPL_AUDIO_CODECS
            } else {
                JELLYFIN_ALL_LGPL_AUDIO_CODECS.filter { it !in PASSTHROUGH_GATED_AUDIO_CODECS }
            }
        }
        val effectivePassthrough = effectivePassthroughAudioCodecs(deviceCapabilities)
        val out = LinkedHashSet<String>(deviceCapabilities.directPlayAudioCodecs(ffmpegAudioAvailable))
        if (ffmpegAudioAvailable) {
            out.addAll(JELLYFIN_ALL_LGPL_AUDIO_CODECS)
        } else {
            for (c in JELLYFIN_ALL_LGPL_AUDIO_CODECS) {
                if (c !in PASSTHROUGH_GATED_AUDIO_CODECS ||
                    supportsAudioCodec(c, ffmpegAudioAvailable = false, effectivePassthrough = effectivePassthrough)
                ) {
                    out.add(c)
                }
            }
        }
        appendPremiumPassthroughAudio(out, deviceCapabilities, effectivePassthrough)
        return out.toList()
    }

    fun jellyfinTranscodeVideoCodecs(deviceCapabilities: DeviceCapabilitySnapshot?): List<String> =
        if (deviceCapabilities == null || "hevc" in deviceCapabilities.videoCodecs) {
            listOf("h264", "hevc")
        } else {
            listOf("h264")
        }

    fun jellyfinTranscodeAudioCodecs(
        deviceCapabilities: DeviceCapabilitySnapshot?,
        ffmpegAudioAvailable: Boolean,
    ): List<String> {
        val effectivePassthrough = effectivePassthroughAudioCodecs(deviceCapabilities)
        return buildList {
            add("aac")
            add("mp3")
            if (supportsAudioCodec("ac3", ffmpegAudioAvailable, effectivePassthrough)) add("ac3")
            if (supportsAudioCodec("eac3", ffmpegAudioAvailable, effectivePassthrough)) add("eac3")
            add("opus")
        }
    }

    private fun appendPremiumPassthroughAudio(
        out: MutableSet<String>,
        deviceCapabilities: DeviceCapabilitySnapshot?,
        effectivePassthrough: Set<String>,
    ) {
        if ("dts-uhd" in effectivePassthrough || "dtsx" in effectivePassthrough) {
            out.add("dts-uhd")
            out.add("dtsx")
        }
        if ("mha1" in effectivePassthrough || "mhm1" in effectivePassthrough) {
            out.add("mha1")
            out.add("mhm1")
        }
        if (deviceCapabilities?.supportsSpatializer == true ||
            "iamf" in effectivePassthrough
        ) {
            out.add("iamf")
        }
    }
}
