package com.dialbird.app.player

import com.dialbird.app.data.config.DoviProfile7Mode
import java.util.Locale

data class SharedMpvHdrInfo(
    val hdrFormat: String = "SDR",
    val dolbyVisionProfile: Int = 0,
    val hdr10PlusPresent: Boolean = false,
    val transferKnown: Boolean = true,
)

data class SharedStreamFormatClassification(
    val hdrFormat: String = "SDR",
    val dolbyVisionProfile: Int = 0,
    val hdr10PlusPresent: Boolean = false,
    val audioObjectFormat: String = "",
    val isImaxEnhanced: Boolean = false,
    val transferKnown: Boolean = true,
)

/**
 * Latches HDR10+ per-frame `video-params/scene-max-{r,g,b}` positivity per `openGeneration`
 * so format sync only fires on `false <-> true` edge transitions instead of on every dynamic
 * HDR10+ frame update.
 */
open class MpvSceneMaxLatch {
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

/**
 * Shared JVM/Android `libmpv` HDR, Dolby Vision, HDR10+, spatial audio object, IMAX Enhanced,
 * tone-mapping, and picture-adjustment option helpers.
 */
object SharedMpvHdrUtils {
    private val DV_PROFILE_REGEX = Regex(
        """(?:dv(?:he|h1|av|a1)|dav1)\.(\d{2})|\bp(?:rofile)?[\s._-]*(\d{1,2})(?:\.\d+)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val DV_CODEC_EXACT_RE = Regex("""(?:dvhe|dvh1|dvav|dva1|dav1)(?:\.(\d{2})(?:\.\d{2})?)?""")
    // A codec can be embedded in mpv's display name. "dav1d" is an AV1 decoder.
    private val DV_CODEC_TOKEN_RE = Regex("""\b(?:dvhe|dvh1|dvav|dva1|dav1|dovi|dolby[\s-]*vision)\b""")

    private val PQ_TRANSFERS = setOf("pq", "st2084", "smpte2084", "smptest2084")
    private val HLG_TRANSFERS = setOf("hlg", "aribstdb67")
    private val DV_COLORMATRIX_EXACT = setOf("dolbyvision", "dolby-vision", "dolby vision")

    val SCENE_MAX_PROPERTIES: Set<String> = setOf(
        "video-params/scene-max-r",
        "video-params/scene-max-g",
        "video-params/scene-max-b",
    )

    fun parseDolbyVisionProfile(vararg hints: String): Int {
        for (raw in hints) {
            if (raw.isBlank()) continue
            val match = DV_PROFILE_REGEX.find(raw)
            val token = match?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
            val parsed = token?.toIntOrNull()
            if (parsed != null && parsed in 1..20) {
                return parsed
            }
            val lower = raw.lowercase(Locale.ROOT)
            if (("dolby" in lower || "dovi" in lower) && ("av1" in lower || "dav1" in lower)) {
                return 10
            }
        }
        return 0
    }

    /**
     * Classifies `libmpv` HDR / Dolby Vision / HDR10+ format from observed video parameters.
     *
     * - When [strictTransferMode] is `true` (Desktop display-HDR mode), only authoritative transfer
     *   functions (`pq`/`st2084`/`hlg`/`arib-std-b67`), explicit Dolby Vision properties/codecs,
     *   and PQ+scene-max metadata trigger HDR — BT.2020 with SDR transfer stays `"SDR"` and
     *   untrusted container metadata never triggers HDR.
     * - When [strictTransferMode] is `false` (Android diagnostics mode), `dhdr10-plus`/`max-cll`
     *   string hints and BT.2020 fallback are also recognized.
     */
    fun classifyHdr(
        colormatrix: String = "",
        primaries: String = "",
        gamma: String = "",
        doviProfileProp: Int = 0,
        hasHdr10PlusSceneMetadata: Boolean = false,
        videoCodec: String = "",
        videoFormat: String = "",
        dynamicHdr10Plus: String = "",
        maxCllHint: String = "",
        strictTransferMode: Boolean = false,
    ): SharedMpvHdrInfo {
        val cm = colormatrix.trim().lowercase(Locale.ROOT)
        val pr = primaries.trim().lowercase(Locale.ROOT)
        val gmRaw = gamma.trim().lowercase(Locale.ROOT)
        val gmNorm = gmRaw.replace("-", "").replace(".", "")
        val vc = videoCodec.trim().lowercase(Locale.ROOT)
        val vf = videoFormat.trim().lowercase(Locale.ROOT)

        if (strictTransferMode) {
            val dolbyCodec = DV_CODEC_EXACT_RE.matchEntire(vc)
            val detectedDvProfile = doviProfileProp.takeIf { it > 0 }
                ?: dolbyCodec?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
            val isDolbyVision = detectedDvProfile > 0 || dolbyCodec != null ||
                vc == "dovi" || cm in DV_COLORMATRIX_EXACT
            val isPqTransfer = gmNorm in PQ_TRANSFERS
            val isHlgTransfer = gmNorm in HLG_TRANSFERS
            val effectiveHdr10Plus = !isDolbyVision && isPqTransfer && hasHdr10PlusSceneMetadata
            val hdrFormat = when {
                isDolbyVision -> "Dolby Vision"
                effectiveHdr10Plus -> "HDR10+"
                isHlgTransfer -> "HLG"
                isPqTransfer -> "HDR10"
                else -> "SDR"
            }
            return SharedMpvHdrInfo(
                hdrFormat = hdrFormat,
                dolbyVisionProfile = detectedDvProfile,
                hdr10PlusPresent = effectiveHdr10Plus,
                transferKnown = gamma.isNotBlank(),
            )
        }

        val isDv = doviProfileProp > 0 ||
            "dolbyvision" in cm ||
            "dovi" in cm ||
            DV_CODEC_TOKEN_RE.containsMatchIn(vc) ||
            DV_CODEC_TOKEN_RE.containsMatchIn(vf)
        if (isDv) {
            val profile = doviProfileProp.takeIf { it > 0 } ?: parseDolbyVisionProfile(vc, vf, cm)
            return SharedMpvHdrInfo(
                hdrFormat = "Dolby Vision",
                dolbyVisionProfile = profile,
                hdr10PlusPresent = false,
                transferKnown = gamma.isNotBlank(),
            )
        }

        val dynLower = dynamicHdr10Plus.lowercase(Locale.ROOT)
        val dynCombined = "$dynamicHdr10Plus $maxCllHint".lowercase(Locale.ROOT)
        val isHdr10Plus = hasHdr10PlusSceneMetadata ||
            "hdr10+" in dynCombined ||
            "hdr10plus" in dynCombined ||
            "2094" in dynLower ||
            "yes" in dynLower ||
            "true" in dynLower ||
            "hdr10+" in vc ||
            "hdr10plus" in vc
        if (isHdr10Plus) {
            return SharedMpvHdrInfo(
                hdrFormat = "HDR10+",
                dolbyVisionProfile = 0,
                hdr10PlusPresent = true,
                transferKnown = gamma.isNotBlank(),
            )
        }

        val hdrFormat = when {
            "pq" in gmRaw || "st2084" in gmRaw || gmNorm in PQ_TRANSFERS -> "HDR10"
            "hlg" in gmRaw || gmNorm in HLG_TRANSFERS -> "HLG"
            "bt.2020" in pr -> "HDR"
            else -> "SDR"
        }
        return SharedMpvHdrInfo(
            hdrFormat = hdrFormat,
            dolbyVisionProfile = 0,
            hdr10PlusPresent = false,
            transferKnown = gamma.isNotBlank(),
        )
    }

    /**
     * Classifies spatial audio object format (Dolby Atmos, DTS:X / P2, Eclipsa IAMF, MPEG-H)
     * and IMAX Enhanced eligibility from mpv audio codec/track metadata.
     */
    fun classifyAudioObjectAndImax(
        audioCodec: String,
        audioCodecDescription: String = "",
        audioTrackTitle: String = "",
        mediaTitle: String = "",
        metadataJson: String = "",
        aspectRatio: Float = 0f,
        detailedAtmosLabels: Boolean = false,
    ): Pair<String, Boolean> {
        val ac = audioCodec.trim().lowercase(Locale.ROOT)
        val acDesc = audioCodecDescription.trim().lowercase(Locale.ROOT)
        val atTitle = audioTrackTitle.trim().lowercase(Locale.ROOT)
        val meta = metadataJson.trim().lowercase(Locale.ROOT)
        val combined = "$ac $acDesc $atTitle $meta"

        val objectFormat = if (detailedAtmosLabels) {
            when {
                ("truehd" in combined || "mlp" in combined) &&
                    ("atmos" in combined || "joc" in combined) -> "Dolby Atmos (TrueHD)"
                ("eac3" in combined || "ec+3" in combined || "e-ac-3" in combined) &&
                    ("joc" in combined || "atmos" in combined || "eac3_joc" in combined) -> "Dolby Atmos (E-AC-3 JOC)"
                "atmos" in combined -> "Dolby Atmos"
                "dts-uhd" in combined || "dtsx-p2" in combined || "dtsx_p2" in combined -> "DTS:X P2"
                "dtsx" in combined || "dts-x" in combined || "dts:x" in combined -> "DTS:X"
                "iamf" in combined || "eclipsa" in combined -> "Eclipsa Audio (IAMF)"
                "mha1" in combined || "mhm1" in combined || "mpeg-h" in combined -> "MPEG-H 3D Audio"
                else -> ""
            }
        } else {
            when {
                "atmos" in combined || "joc" in combined || "ec+3" in combined -> "Dolby Atmos"
                "dtsx-p2" in combined || "dtsx_p2" in combined || "dts-uhd" in combined ||
                    ("dts" in combined && "p2" in combined) -> "DTS:X P2"
                "dtsx" in combined || "dts-x" in combined || "dts:x" in combined -> "DTS:X"
                "iamf" in combined || "eclipsa" in combined -> "Eclipsa Audio (IAMF)"
                else -> ""
            }
        }

        val imax = PremiumFormatFormatter.detectImaxEnhanced(
            audioCodec = if (detailedAtmosLabels) ac else audioCodec,
            audioObjectFormat = objectFormat,
            title = mediaTitle,
            editionTitle = if (metadataJson.isNotEmpty()) metadataJson else audioTrackTitle,
            aspectRatio = aspectRatio,
            hasImaxMetadataFlag = PremiumFormatFormatter.hasImaxToken(meta) ||
                (detailedAtmosLabels && PremiumFormatFormatter.hasImaxToken(atTitle)),
        )
        return objectFormat to imax
    }

    fun classifyStreamFormats(
        colormatrix: String = "",
        primaries: String = "",
        gamma: String = "",
        doviProfileProp: Int = 0,
        hasHdr10PlusSceneMetadata: Boolean = false,
        videoCodec: String = "",
        videoFormat: String = "",
        dynamicHdr10Plus: String = "",
        maxCllHint: String = "",
        audioCodec: String = "",
        audioCodecDescription: String = "",
        audioTrackTitle: String = "",
        mediaTitle: String = "",
        metadataJson: String = "",
        aspectRatio: Float = 0f,
        strictTransferMode: Boolean = true,
        detailedAtmosLabels: Boolean = true,
    ): SharedStreamFormatClassification {
        val hdr = classifyHdr(
            colormatrix = colormatrix,
            primaries = primaries,
            gamma = gamma,
            doviProfileProp = doviProfileProp,
            hasHdr10PlusSceneMetadata = hasHdr10PlusSceneMetadata,
            videoCodec = videoCodec,
            videoFormat = videoFormat,
            dynamicHdr10Plus = dynamicHdr10Plus,
            maxCllHint = maxCllHint,
            strictTransferMode = strictTransferMode,
        )
        val (audioObj, imax) = classifyAudioObjectAndImax(
            audioCodec = audioCodec,
            audioCodecDescription = audioCodecDescription,
            audioTrackTitle = audioTrackTitle,
            mediaTitle = mediaTitle,
            metadataJson = metadataJson,
            aspectRatio = aspectRatio,
            detailedAtmosLabels = detailedAtmosLabels,
        )
        return SharedStreamFormatClassification(
            hdrFormat = hdr.hdrFormat,
            dolbyVisionProfile = hdr.dolbyVisionProfile,
            hdr10PlusPresent = hdr.hdr10PlusPresent,
            audioObjectFormat = audioObj,
            isImaxEnhanced = imax,
            transferKnown = hdr.transferKnown,
        )
    }

    /**
     * Builds shared Dolby Vision / HDR tone-mapping mpv options for [doviProfile7Mode].
     */
    fun buildHdrToneMappingOptions(
        doviProfile7Mode: DoviProfile7Mode,
        includeAutoToneMapping: Boolean = false,
        includeEmptyVfForForceHdr10: Boolean = true,
    ): LinkedHashMap<String, String> = when (doviProfile7Mode) {
        DoviProfile7Mode.FORCE_HDR10 -> LinkedHashMap<String, String>(4).apply {
            if (includeEmptyVfForForceHdr10) put("vf", "")
            put("target-colorspace-hint", "no")
            put("tone-mapping", "bt.2446a")
            put("hdr-compute-peak", "no")
        }
        DoviProfile7Mode.CONVERT_TO_8_1,
        DoviProfile7Mode.PASS_RAW,
        -> LinkedHashMap<String, String>(4).apply {
            put("target-colorspace-hint", "yes")
            if (includeAutoToneMapping) put("tone-mapping", "auto")
            put("hdr-compute-peak", "no")
        }
    }

    /**
     * Maps clamped [PictureAdjustments] to `libmpv` option/property string values.
     */
    fun buildPictureAdjustmentOptions(
        adjustments: PictureAdjustments,
        onlyNonDefault: Boolean = true,
    ): LinkedHashMap<String, String> {
        val pic = adjustments.clamped()
        val opts = LinkedHashMap<String, String>(6)
        if (!onlyNonDefault || pic.contrast != 0) opts["contrast"] = pic.contrast.toString()
        if (!onlyNonDefault || pic.brightness != 0) opts["brightness"] = pic.brightness.toString()
        if (!onlyNonDefault || pic.saturation != 0) opts["saturation"] = pic.saturation.toString()
        if (!onlyNonDefault || pic.gamma != 0) opts["gamma"] = pic.gamma.toString()
        if (!onlyNonDefault || pic.hue != 0) opts["hue"] = pic.hue.toString()
        if (!onlyNonDefault || pic.sharpen > 0f) {
            opts["sharpen"] = String.format(Locale.US, "%.2f", pic.sharpen)
        }
        return opts
    }
}
