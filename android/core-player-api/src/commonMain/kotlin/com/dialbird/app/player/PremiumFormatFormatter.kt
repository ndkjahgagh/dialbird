package com.dialbird.app.player

/**
 * Pure multiplatform formatter and classifier for premium HDR video, object/lossless audio,
 * and IMAX Enhanced stream badges.
 */
object PremiumFormatFormatter {

    private val dvProfileRegex = Regex(
        """(?:dv(?:he|h1|av|a1)|dav1)\.(\d{2})|\bp(?:rofile)?[\s._-]*(\d{1,2})(?:\.(\d+))?\b|\b(\d{1,2})\.(\d+)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val dtsMaTokenRegex = Regex("""(?:^|[\s._/-])ma(?:$|[\s._/-])""", RegexOption.IGNORE_CASE)
    private val dtsHraTokenRegex = Regex("""(?:^|[\s._/-])hra(?:$|[\s._/-])""", RegexOption.IGNORE_CASE)

    fun formatVideoHdrLabel(
        hdrFormat: String,
        dolbyVisionProfile: Int = 0,
        doviConversionMode: String = "",
    ): String {
        val clean = hdrFormat.trim()
        val upper = clean.uppercase()
        val isDolbyVision = dolbyVisionProfile > 0 ||
            "DOLBY" in upper ||
            "DOVI" in upper ||
            upper == "DV" ||
            upper.startsWith("DV ") ||
            upper.startsWith("DVH") ||
            upper.startsWith("DVA") ||
            upper.startsWith("DAV1")

        if (isDolbyVision) {
            val (parsedProfile, parsedSubProfile) = extractDvProfile(clean)
            val profile = if (dolbyVisionProfile > 0) dolbyVisionProfile else parsedProfile
            return when (profile) {
                7 -> {
                    val modeUpper = doviConversionMode.trim().uppercase()
                    when {
                        "CONVERT_TO_8_1" in modeUpper || "8.1" in modeUpper -> "Dolby Vision P7\u21928.1"
                        "FORCE_HDR10" in modeUpper || modeUpper == "HDR10" -> "HDR10"
                        else -> "Dolby Vision P7"
                    }
                }
                8 -> when {
                    parsedSubProfile != null -> "Dolby Vision P8.$parsedSubProfile"
                    "HLG" in upper || "ARIB-STD-B67" in upper -> "Dolby Vision P8.4"
                    "SDR" in upper -> "Dolby Vision P8.2"
                    "HDR10" in upper || "PQ" in upper || "SMPTE2084" in upper -> "Dolby Vision P8.1"
                    else -> "Dolby Vision P8"
                }
                in 1..99 -> "Dolby Vision P$profile"
                else -> "Dolby Vision"
            }
        }

        if (clean.isEmpty() || upper == "SDR") return "SDR"
        return when {
            "HDR10+" in upper || "HDR10PLUS" in upper || "HDR10_PLUS" in upper || "SMPTE2094" in upper -> "HDR10+"
            "HLG" in upper || "ARIB-STD-B67" in upper -> "HLG"
            "HDR10" in upper || "HDR" in upper || "SMPTE2084" in upper || upper == "PQ" -> "HDR10"
            else -> clean
        }
    }

    fun formatAudioLabel(
        audioMime: String,
        audioCodec: String = "",
        audioChannels: Int = 0,
        passthroughActive: Boolean = false,
        audioObjectFormat: String = "",
    ): String {
        val mime = audioMime.trim().lowercase()
        val codec = audioCodec.trim().lowercase()
        val obj = audioObjectFormat.trim().lowercase()
        if (mime.isEmpty() && codec.isEmpty() && obj.isEmpty()) return ""

        val isTrueHd = "truehd" in mime || "truehd" in codec || "truehd" in obj
        val isEac3Joc = "eac3-joc" in mime || "ec+3" in mime || "ec+3" in codec || "joc" in mime || "joc" in codec
        val isEac3 = isEac3Joc || "eac3" in mime || "e-ac3" in mime || "e-ac-3" in mime || "ec-3" in mime ||
            "eac3" in codec || "e-ac3" in codec || "ec-3" in codec
        val isAc4 = "ac4" in mime || "ac-4" in mime || "ac4" in codec || "ac-4" in codec
        val hasAtmos = "atmos" in obj || "joc" in obj || isEac3Joc
        val isDtsHd = "vnd.dts.hd" in mime || "dts-hd" in mime || "dts_hd" in mime ||
            "dts-hd" in codec || "dts_hd" in codec || "dtshd" in codec ||
            "dts-hd" in obj || codec == "dtsl" || codec == "dtsh"
        val isDtsHdMa = isDtsHd && (
            "dtsl" in mime || "dtsl" in codec ||
                "master" in codec || "master" in obj ||
                "lossless" in codec || "lossless" in obj ||
                dtsMaTokenRegex.containsMatchIn(codec) ||
                dtsMaTokenRegex.containsMatchIn(obj)
            )
        val isDtsHdHra = isDtsHd && (
            "dtsh" in mime || "dtsh" in codec ||
                "high resolution" in codec || "high resolution" in obj ||
                dtsHraTokenRegex.containsMatchIn(codec) ||
                dtsHraTokenRegex.containsMatchIn(obj)
            )

        return when {
            isTrueHd && hasAtmos -> "Dolby Atmos (TrueHD)"
            isEac3Joc || (isEac3 && hasAtmos) -> "Dolby Atmos (E-AC-3 JOC)"
            isAc4 && hasAtmos -> "Dolby Atmos (AC-4)"
            isTrueHd -> "Dolby TrueHD"
            isEac3 -> "Dolby Digital Plus"
            "ac3" in mime || "ac-3" in mime || "ac3" in codec || "ac-3" in codec -> "Dolby Digital"
            isAc4 -> "AC-4"
            hasAtmos -> "Dolby Atmos"

            "dts-uhd" in mime || "vnd.dts.uhd" in mime || "dtsx-p2" in mime ||
                "dts-uhd" in codec || "dtsx-p2" in codec || "dtsx_p2" in codec ||
                "dts:x p2" in obj || ("dts" in obj && "p2" in obj) -> "DTS:X P2"

            "dtsx" in mime || "dts-x" in mime || "dtsx" in codec || "dts-x" in codec ||
                "dts:x" in obj || "dtsx" in obj -> "DTS:X"

            isDtsHdMa -> "DTS-HD MA"
            isDtsHdHra -> "DTS-HD HRA"
            isDtsHd -> "DTS-HD"

            "dts" in mime || "dca" in mime || "dts" in codec || "dca" in codec -> "DTS"

            "iamf" in mime || "iamf" in codec || "iamf" in obj || "eclipsa" in obj -> "Eclipsa Audio (IAMF)"
            "mha1" in mime || "mhm1" in mime || "mpegh" in mime || "mpeg-h" in mime ||
                "mha1" in codec || "mhm1" in codec || "mpegh" in codec || "mpeg-h" in codec ||
                "mpeg-h" in obj -> "MPEG-H 3D Audio"

            "x-hx-aac" in mime || "xhe-aac" in mime || "xhe_aac" in mime || "usac" in mime ||
                "x-hx-aac" in codec || "xhe-aac" in codec || "xhe_aac" in codec || "usac" in codec -> "xHE-AAC"

            "mlp" in mime || codec == "mlp" -> "MLP"
            "flac" in mime || "flac" in codec -> "FLAC"
            "alac" in mime || "alac" in codec -> "ALAC"
            "wavpack" in mime || "x-wavpack" in mime || codec == "wavpack" || codec == "wv" -> "WavPack"
            "monkeys-audio" in mime || "x-ape" in mime || mime == "audio/ape" || codec == "ape" -> "Monkey's Audio"
            "wmalossless" in mime || "wmalossless" in codec || "wma lossless" in codec -> "WMA Lossless"
            "wmapro" in mime || "wmapro" in codec || "wma pro" in codec -> "WMA Pro"
            "x-ms-wma" in mime || "wma" in mime || "wma" in codec -> "WMA"
            "opus" in mime || "opus" in codec -> "Opus"
            "vorbis" in mime || "vorbis" in codec -> "Vorbis"
            "aac" in mime || "mp4a" in mime || "mpeg4-generic" in mime ||
                "aac" in codec || "mp4a" in codec -> "AAC"
            "lpcm" in mime || "audio/raw" in mime || "pcm" in mime || "lpcm" in codec || "pcm" in codec -> "PCM"
            "mpeg-l2" in mime || codec == "mp2" -> "MP2"
            mime == "audio/mpeg" || mime == "audio/mp3" || mime == "audio/x-mpeg" || mime == "audio/x-mp3" ||
                "mpeg-l3" in mime || codec == "mp3" || codec == "mp3float" -> "MP3"
            else -> audioCodec.trim().ifBlank { audioMime.trim().substringAfter('/') }.uppercase()
        }
    }

    fun buildPopupBadgePills(
        hdrFormat: String,
        dolbyVisionProfile: Int = 0,
        audioMime: String = "",
        audioCodec: String = "",
        audioObjectFormat: String = "",
        isImaxEnhanced: Boolean = false,
        width: Int = 0,
        height: Int = 0,
        doviConversionMode: String = "",
        audioOutput: AudioOutput? = null,
    ): List<String> {
        val pills = ArrayList<String>(4)
        formatResolutionPill(width, height)?.let(pills::add)

        val hdrPill = formatVideoHdrLabel(
            hdrFormat = hdrFormat,
            dolbyVisionProfile = dolbyVisionProfile,
            doviConversionMode = doviConversionMode,
        )
        if (hdrPill != "SDR") {
            pills.add(hdrPill)
        }

        val fullAudioLabel = formatAudioLabel(
            audioMime = audioMime,
            audioCodec = audioCodec,
            audioObjectFormat = audioObjectFormat,
        )
        if (fullAudioLabel.isNotBlank()) {
            val conciseAudio = when {
                fullAudioLabel.startsWith("Dolby Atmos") -> "Dolby Atmos"
                fullAudioLabel == "Eclipsa Audio (IAMF)" -> "Eclipsa Audio"
                else -> fullAudioLabel
            }
            pills.add(if (audioOutput == null) conciseAudio else "$conciseAudio → ${audioOutput.label}")
        }

        if (isImaxEnhanced) {
            pills.add("IMAX Enhanced")
        }
        return pills
    }

    private val imaxToken = Regex("""(?:^|[^\p{L}\p{N}])imax(?:$|[^\p{L}\p{N}])""", RegexOption.IGNORE_CASE)

    fun hasImaxToken(text: String): Boolean = imaxToken.containsMatchIn(text)

    fun detectImaxEnhanced(
        audioMime: String = "",
        audioCodec: String = "",
        audioObjectFormat: String = "",
        title: String = "",
        editionTitle: String = "",
        aspectRatio: Float = 0f,
        hasImaxMetadataFlag: Boolean = false,
    ): Boolean {
        val audioLabel = formatAudioLabel(
            audioMime = audioMime,
            audioCodec = audioCodec,
            audioObjectFormat = audioObjectFormat,
        )
        if (audioLabel == "DTS:X P2") return true
        if (audioLabel != "DTS:X") return false

        if (hasImaxMetadataFlag) return true
        if (hasImaxToken(title) || hasImaxToken(editionTitle)) return true
        return aspectRatio in 1.88f..1.95f || aspectRatio in 1.40f..1.46f
    }

    private fun extractDvProfile(raw: String): Pair<Int, String?> {
        val match = dvProfileRegex.find(raw) ?: return 0 to null
        val codecProfile = match.groupValues[1].takeIf { it.isNotEmpty() }?.toIntOrNull()
        if (codecProfile != null) return codecProfile to null
        val labeledProfile = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull()
        if (labeledProfile != null) {
            val sub = match.groupValues[3].takeIf { it.isNotEmpty() }
            return labeledProfile to sub
        }
        val bareProfile = match.groupValues[4].takeIf { it.isNotEmpty() }?.toIntOrNull()
        if (bareProfile != null) {
            val sub = match.groupValues[5].takeIf { it.isNotEmpty() }
            return bareProfile to sub
        }
        return 0 to null
    }

    internal fun formatResolutionPill(width: Int, height: Int): String? = when {
        width >= 7680 || height >= 4320 -> "8K"
        width >= 3840 || height >= 2160 -> "4K"
        width >= 2560 || height >= 1440 -> "1440p"
        width >= 1920 || height >= 1080 -> "1080p"
        width >= 1280 || height >= 720 -> "720p"
        height > 0 -> "${height}p"
        else -> null
    }
}
