package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.PremiumFormatFormatter
import com.sun.jna.Pointer
import java.util.Locale

enum class DesktopDeinterlaceMode {
    AUTO,
    ON,
    OFF,
}

data class DesktopPictureSettings(
    val contrast: Int = 0,
    val brightness: Int = 0,
    val saturation: Int = 0,
    val gamma: Int = 0,
    val hue: Int = 0,
    val sharpen: Float = 0f,
) {
    fun normalized(): DesktopPictureSettings = copy(
        contrast = contrast.coerceIn(-100, 100),
        brightness = brightness.coerceIn(-100, 100),
        saturation = saturation.coerceIn(-100, 100),
        gamma = gamma.coerceIn(-100, 100),
        hue = hue.coerceIn(-100, 100),
        sharpen = if (sharpen.isFinite()) sharpen.coerceIn(0f, 2f) else 0f,
    )
}

data class DesktopVideoEnhancementConfig(
    val d3d11VsrEnabled: Boolean = false,
    val d3d11Adapter: String? = null,
    val deinterlaceMode: DesktopDeinterlaceMode = DesktopDeinterlaceMode.AUTO,
    val autoDisplayHdrToggle: Boolean = true,
    val pictureSettings: DesktopPictureSettings = DesktopPictureSettings(),
)

data class ClassifiedStreamFormats(
    val hdrFormat: String = "SDR",
    val dolbyVisionProfile: Int = 0,
    val hdr10PlusPresent: Boolean = false,
    val audioObjectFormat: String = "",
    val isImaxEnhanced: Boolean = false,
    /** M257: False when `video-params/gamma` has not yet been populated (pre-first-frame container metadata). */
    val transferKnown: Boolean = true,
)

/**
 * Extracts and classifies HDR / Dolby Vision / HDR10+ / spatial audio / IMAX Enhanced metadata
 * and video filter / tone-mapping options from `libmpv` stream parameters.
 */
internal object MpvHdrMetadataExtractor {
    private val DV_CODEC_RE = Regex("""(?:dvhe|dvh1|dvav|dva1|dav1)(?:\.(\d{2})(?:\.\d{2})?)?""")

    val OBSERVED_MPV_PROPERTIES: List<Pair<String, Int>> = listOf(
        "pause" to LibMpvNative.MPV_FORMAT_FLAG,
        "core-idle" to LibMpvNative.MPV_FORMAT_FLAG,
        "paused-for-cache" to LibMpvNative.MPV_FORMAT_FLAG,
        "duration" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "time-pos" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "demuxer-cache-duration" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "demuxer-cache-time" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "seekable" to LibMpvNative.MPV_FORMAT_FLAG,
        "width" to LibMpvNative.MPV_FORMAT_INT64,
        "height" to LibMpvNative.MPV_FORMAT_INT64,
        "estimated-vf-fps" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "sub-text" to LibMpvNative.MPV_FORMAT_STRING,
        "track-list/count" to LibMpvNative.MPV_FORMAT_INT64,
        "video-params/colormatrix" to LibMpvNative.MPV_FORMAT_STRING,
        "video-params/primaries" to LibMpvNative.MPV_FORMAT_STRING,
        "video-params/gamma" to LibMpvNative.MPV_FORMAT_STRING,
        "audio-codec-name" to LibMpvNative.MPV_FORMAT_STRING,
        "audio-params/channel-count" to LibMpvNative.MPV_FORMAT_INT64,
        "video-frame-info/interlaced" to LibMpvNative.MPV_FORMAT_FLAG,
        "audio-device-list" to LibMpvNative.MPV_FORMAT_STRING,
        "video-params/dolby-vision-profile" to LibMpvNative.MPV_FORMAT_INT64,
        "video-params/scene-max-r" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "video-params/scene-max-g" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "video-params/scene-max-b" to LibMpvNative.MPV_FORMAT_DOUBLE,
        "video-codec" to LibMpvNative.MPV_FORMAT_STRING,
        // D-29: display size / aspect can change mid-stream (DVB 4:3 <-> 16:9 SAR switch) without storage size changing.
        "dwidth" to LibMpvNative.MPV_FORMAT_INT64,
        "dheight" to LibMpvNative.MPV_FORMAT_INT64,
        "video-params/aspect" to LibMpvNative.MPV_FORMAT_DOUBLE,
    )

    val VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES: Set<String> = setOf(
        "width",
        "height",
        "dwidth",
        "dheight",
        "video-params/aspect",
        "video-params/colormatrix",
        "video-params/primaries",
        "video-params/gamma",
        "video-params/dolby-vision-profile",
        "video-params/scene-max-r",
        "video-params/scene-max-g",
        "video-params/scene-max-b",
        "video-codec",
        "audio-codec-name",
        "audio-params/channel-count",
    )

    internal val SCENE_MAX_PROPERTIES: Set<String> = setOf(
        "video-params/scene-max-r",
        "video-params/scene-max-g",
        "video-params/scene-max-b",
    )

    /**
     * Latches HDR10+ per-frame `video-params/scene-max-{r,g,b}` positivity per `openGeneration`
     * so `syncVideoDimensions()` only fires on `false <-> true` edge transitions instead of on
     * every dynamic HDR10+ frame update.
     */
    internal class SceneMaxLatch {
        private var latchedGen: Long = -1L
        private var rPositive: Boolean = false
        private var gPositive: Boolean = false
        private var bPositive: Boolean = false

        @Volatile
        var hasPositiveSceneMax: Boolean = false
            private set

        @Synchronized
        fun reset(gen: Long = -1L) {
            latchedGen = gen
            rPositive = false
            gPositive = false
            bPositive = false
            hasPositiveSceneMax = false
        }

        @Synchronized
        fun onComponentUpdate(propName: String, value: Double?, gen: Long): Boolean {
            if (latchedGen != gen) {
                latchedGen = gen
                rPositive = false
                gPositive = false
                bPositive = false
                hasPositiveSceneMax = false
            }
            val positive = value != null && value.isFinite() && value > 0.0
            when (propName) {
                "video-params/scene-max-r" -> rPositive = positive
                "video-params/scene-max-g" -> gPositive = positive
                "video-params/scene-max-b" -> bPositive = positive
                else -> return false
            }
            val nowPositive = rPositive || gPositive || bPositive
            if (nowPositive == hasPositiveSceneMax) return false
            hasPositiveSceneMax = nowPositive
            return true
        }
    }

    fun shouldDeinterlace(mode: DesktopDeinterlaceMode, streamInterlaced: Boolean): Boolean = when (mode) {
        DesktopDeinterlaceMode.ON -> true
        DesktopDeinterlaceMode.OFF -> false
        DesktopDeinterlaceMode.AUTO -> streamInterlaced
    }

    fun buildDesktopVideoFilterChain(
        d3d11VsrEnabled: Boolean,
        useD3d11Api: Boolean,
        deinterlaceActive: Boolean,
    ): String {
        val filters = ArrayList<String>(2)
        if (deinterlaceActive) {
            // H18: Only deinterlace interlaced frames so progressive frames pass through untouched once latched.
            filters.add("bwdif=mode=send_field:deint=interlaced")
        }
        if (d3d11VsrEnabled && useD3d11Api) {
            filters.add("d3d11vpp")
        }
        return filters.joinToString(",")
    }

    fun buildDesktopVideoHdrOptions(config: PlayerEngineConfig): Map<String, String> = when (config.doviProfile7Mode) {
        DoviProfile7Mode.FORCE_HDR10 -> linkedMapOf(
            "vf" to "",
            "target-colorspace-hint" to "no",
            "tone-mapping" to "bt.2446a",
            "hdr-compute-peak" to "no",
        )
        DoviProfile7Mode.CONVERT_TO_8_1,
        DoviProfile7Mode.PASS_RAW,
        -> linkedMapOf(
            "target-colorspace-hint" to "yes",
            "tone-mapping" to "auto",
            "hdr-compute-peak" to "no",
        )
    }

    fun buildDesktopVideoHdrOptions(
        config: PlayerEngineConfig,
        enhancement: DesktopVideoEnhancementConfig,
        useD3d11Api: Boolean,
        streamInterlaced: Boolean,
    ): Map<String, String> {
        val base = LinkedHashMap<String, String>(buildDesktopVideoHdrOptions(config))
        base["vf"] = buildDesktopVideoFilterChain(
            d3d11VsrEnabled = enhancement.d3d11VsrEnabled,
            useD3d11Api = useD3d11Api,
            deinterlaceActive = streamInterlaced,
        )
        return base
    }

    fun readClassifiedStreamFormatsLocked(
        liveMpv: Pointer,
        aspect: Float,
        selectedAudioTrackTitle: String?,
    ): ClassifiedStreamFormats {
        val colormatrix = LibMpvNative.getStringProp(liveMpv, "video-params/colormatrix").orEmpty()
        val primaries = LibMpvNative.getStringProp(liveMpv, "video-params/primaries").orEmpty()
        val gamma = LibMpvNative.getStringProp(liveMpv, "video-params/gamma").orEmpty()
        val doviProfileProp = LibMpvNative.getIntProp(liveMpv, "video-params/dolby-vision-profile")?.toInt()
            ?: LibMpvNative.getIntProp(liveMpv, "dovi")?.toInt()
            ?: 0
        // mpv exposes MaxRGB from HDR10+ metadata separately from container tags.
        val hasHdr10PlusSceneMetadata = listOf("scene-max-r", "scene-max-g", "scene-max-b").any { component ->
            LibMpvNative.getDoubleProp(liveMpv, "video-params/$component")
                ?.let { it.isFinite() && it > 0.0 } == true
        }
        val videoCodec = LibMpvNative.getStringProp(liveMpv, "video-codec").orEmpty()
        val audioCodec = LibMpvNative.getStringProp(liveMpv, "audio-codec-name").orEmpty()
        val audioCodecLong = LibMpvNative.getStringProp(liveMpv, "audio-codec").orEmpty()
        val selectedAudioTitle = selectedAudioTrackTitle
            ?: LibMpvNative.getStringProp(liveMpv, "current-tracks/audio/title").orEmpty()
        val mediaTitle = LibMpvNative.getStringProp(liveMpv, "media-title").orEmpty()
        val metadataJson = LibMpvNative.getStringProp(liveMpv, "metadata").orEmpty()
        return classifyStreamFormats(
            colormatrix = colormatrix,
            primaries = primaries,
            gamma = gamma,
            doviProfileProp = doviProfileProp,
            hasHdr10PlusSceneMetadata = hasHdr10PlusSceneMetadata,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            audioCodecDescription = audioCodecLong,
            audioTrackTitle = selectedAudioTitle,
            mediaTitle = mediaTitle,
            metadataJson = metadataJson,
            aspectRatio = aspect,
        )
    }

    fun classifyStreamFormats(
        colormatrix: String = "",
        primaries: String = "",
        gamma: String = "",
        doviProfileProp: Int = 0,
        hasHdr10PlusSceneMetadata: Boolean = false,
        videoCodec: String = "",
        audioCodec: String = "",
        audioCodecDescription: String = "",
        audioTrackTitle: String = "",
        mediaTitle: String = "",
        metadataJson: String = "",
        aspectRatio: Float = 0f,
    ): ClassifiedStreamFormats {
        val cm = colormatrix.trim().lowercase(Locale.ROOT)
        val gm = gamma.trim().lowercase(Locale.ROOT).replace("-", "").replace(".", "")
        val vc = videoCodec.trim().lowercase(Locale.ROOT)
        val meta = metadataJson.trim().lowercase(Locale.ROOT)
        val dolbyCodec = DV_CODEC_RE.matchEntire(vc)
        val detectedDvProfile = doviProfileProp.takeIf { it > 0 }
            ?: dolbyCodec?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        val isDolbyVision = detectedDvProfile > 0 || dolbyCodec != null ||
            vc == "dovi" || cm in setOf("dolbyvision", "dolby-vision", "dolby vision")
        val isPqTransfer = gm in setOf("pq", "st2084", "smpte2084", "smptest2084")
        val isHlgTransfer = gm == "hlg" || gm == "aribstdb67"
        val effectiveHdr10Plus = !isDolbyVision && isPqTransfer && hasHdr10PlusSceneMetadata

        val hdrFormat = when {
            isDolbyVision -> "Dolby Vision"
            effectiveHdr10Plus -> "HDR10+"
            isHlgTransfer -> "HLG"
            isPqTransfer -> "HDR10"
            else -> "SDR"
        }

        val ac = audioCodec.trim().lowercase(Locale.ROOT)
        val acDesc = audioCodecDescription.trim().lowercase(Locale.ROOT)
        val atTitle = audioTrackTitle.trim().lowercase(Locale.ROOT)
        val audioCombined = "$ac $acDesc $atTitle $meta"

        val audioObjectFormat = when {
            ("truehd" in audioCombined || "mlp" in audioCombined) &&
                ("atmos" in audioCombined || "joc" in audioCombined) -> "Dolby Atmos (TrueHD)"
            ("eac3" in audioCombined || "ec+3" in audioCombined || "e-ac-3" in audioCombined) &&
                ("joc" in audioCombined || "atmos" in audioCombined || "eac3_joc" in audioCombined) -> "Dolby Atmos (E-AC-3 JOC)"
            "atmos" in audioCombined -> "Dolby Atmos"
            "dts-uhd" in audioCombined || "dtsx-p2" in audioCombined || "dtsx_p2" in audioCombined -> "DTS:X P2"
            "dtsx" in audioCombined || "dts-x" in audioCombined || "dts:x" in audioCombined -> "DTS:X"
            "iamf" in audioCombined || "eclipsa" in audioCombined -> "Eclipsa Audio (IAMF)"
            "mha1" in audioCombined || "mhm1" in audioCombined || "mpeg-h" in audioCombined -> "MPEG-H 3D Audio"
            else -> ""
        }

        val isImaxEnhanced = PremiumFormatFormatter.detectImaxEnhanced(
            audioCodec = ac,
            audioObjectFormat = audioObjectFormat,
            title = mediaTitle,
            editionTitle = metadataJson,
            aspectRatio = aspectRatio,
            hasImaxMetadataFlag = "imax" in meta || "imax" in atTitle,
        )

        return ClassifiedStreamFormats(
            hdrFormat = hdrFormat,
            dolbyVisionProfile = detectedDvProfile,
            hdr10PlusPresent = effectiveHdr10Plus,
            audioObjectFormat = audioObjectFormat,
            isImaxEnhanced = isImaxEnhanced,
            transferKnown = gamma.isNotBlank(),
        )
    }
}
