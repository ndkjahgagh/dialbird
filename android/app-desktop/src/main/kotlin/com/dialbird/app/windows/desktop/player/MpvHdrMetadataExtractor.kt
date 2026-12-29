package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.MpvSceneMaxLatch
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.SharedMpvHdrUtils
import com.dialbird.app.player.SharedMpvOptions
import com.sun.jna.Pointer

typealias DesktopPictureSettings = PictureAdjustments

data class DesktopVideoEnhancementConfig(
    val d3d11VsrEnabled: Boolean = false,
    val d3d11Adapter: String? = null,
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
        "track-list/count" to LibMpvNative.MPV_FORMAT_INT64,
        "sid" to LibMpvNative.MPV_FORMAT_STRING,
        "video-params/colormatrix" to LibMpvNative.MPV_FORMAT_STRING,
        "video-params/primaries" to LibMpvNative.MPV_FORMAT_STRING,
        "video-params/gamma" to LibMpvNative.MPV_FORMAT_STRING,
        "audio-codec-name" to LibMpvNative.MPV_FORMAT_STRING,
        "audio-params/channel-count" to LibMpvNative.MPV_FORMAT_INT64,
        "video-frame-info/interlaced" to LibMpvNative.MPV_FORMAT_FLAG,
        "audio-device-list" to LibMpvNative.MPV_FORMAT_STRING,
        "current-tracks/video/dolby-vision-profile" to LibMpvNative.MPV_FORMAT_INT64,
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
        "current-tracks/video/dolby-vision-profile",
        "video-params/dolby-vision-profile",
        "video-params/scene-max-r",
        "video-params/scene-max-g",
        "video-params/scene-max-b",
        "video-codec",
        "audio-codec-name",
        "audio-params/channel-count",
    )

    internal val SCENE_MAX_PROPERTIES: Set<String> = SharedMpvHdrUtils.SCENE_MAX_PROPERTIES

    internal class SceneMaxLatch : MpvSceneMaxLatch()

    fun buildDesktopVideoFilterChain(
        d3d11VsrEnabled: Boolean,
        useD3d11Api: Boolean,
        deinterlaceActive: Boolean,
    ): String = SharedMpvOptions.buildVideoFilterChain(
        deinterlaceActive = deinterlaceActive,
        deintInterlacedOnly = true,
        extraFilters = if (d3d11VsrEnabled && useD3d11Api) listOf("d3d11vpp") else emptyList(),
    )

    fun buildDesktopVideoHdrOptions(config: PlayerEngineConfig): Map<String, String> =
        SharedMpvHdrUtils.buildHdrToneMappingOptions(
            doviProfile7Mode = config.doviProfile7Mode,
            includeAutoToneMapping = true,
            includeEmptyVfForForceHdr10 = true,
        )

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

    internal fun dolbyVisionProfile(read: (String) -> Long?): Int {
        // Current libmpv reports the profile on the selected track. Preserve older runtime fallbacks.
        val profile = read("current-tracks/video/dolby-vision-profile")
            ?: read("video-params/dolby-vision-profile")
            ?: read("dovi")
        return profile?.takeIf { it in 1L..255L }?.toInt() ?: 0
    }

    fun readClassifiedStreamFormatsLocked(
        liveMpv: Pointer,
        aspect: Float,
        selectedAudioTrackTitle: String?,
    ): ClassifiedStreamFormats {
        val colormatrix = LibMpvNative.getStringProp(liveMpv, "video-params/colormatrix").orEmpty()
        val primaries = LibMpvNative.getStringProp(liveMpv, "video-params/primaries").orEmpty()
        val gamma = LibMpvNative.getStringProp(liveMpv, "video-params/gamma").orEmpty()
        val doviProfileProp = dolbyVisionProfile { name -> LibMpvNative.getIntProp(liveMpv, name) }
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
        val classified = SharedMpvHdrUtils.classifyStreamFormats(
            colormatrix = colormatrix,
            primaries = primaries,
            gamma = gamma,
            doviProfileProp = doviProfileProp,
            hasHdr10PlusSceneMetadata = hasHdr10PlusSceneMetadata,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            audioCodecDescription = audioCodecDescription,
            audioTrackTitle = audioTrackTitle,
            mediaTitle = mediaTitle,
            metadataJson = metadataJson,
            aspectRatio = aspectRatio,
            strictTransferMode = true,
            detailedAtmosLabels = true,
        )
        return ClassifiedStreamFormats(
            hdrFormat = classified.hdrFormat,
            dolbyVisionProfile = classified.dolbyVisionProfile,
            hdr10PlusPresent = classified.hdr10PlusPresent,
            audioObjectFormat = classified.audioObjectFormat,
            isImaxEnhanced = classified.isImaxEnhanced,
            transferKnown = classified.transferKnown,
        )
    }
}
