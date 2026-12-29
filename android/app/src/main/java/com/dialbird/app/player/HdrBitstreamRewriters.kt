package com.dialbird.app.player

import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.dialbird.app.data.config.DoviProfile7Mode
import com.suyashbelekar.exoplayerhdrutils.video.transformers.DoviStrategy
import com.suyashbelekar.exoplayerhdrutils.video.transformers.Hdr10PlusStrategy
import com.suyashbelekar.exoplayerhdrutils.video.transformers.TransformStrategy
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs

internal fun DeviceCapabilitySnapshot.canDecodeDv10BaseLayer(
    width: Int = Format.NO_VALUE,
    height: Int = Format.NO_VALUE,
): Boolean = !supportsDolbyVisionDisplay && "av1" in videoCodecs && supportsVideoFormat("av1", width, height, 10)

/**
 * Extracted HDR / Dolby Vision / SPS bitstream analysis, MediaTek/Amlogic codec-reuse evaluation,
 * and device-specific [MediaFormat] / codec max-value guards (decomposed from `IptvPlayerPool.kt`,
 * `PL-P3-1` & `PL-P1-00d`).
 */
@OptIn(UnstableApi::class)
object HdrBitstreamRewriters {

    private const val MAX_GUARDED_HEVC_DV_INPUT_SIZE_BYTES: Int = 16 * 1024 * 1024

    // ITU-T T.35 Samsung/SMPTE ST 2094-40 HDR10+ application header: country=0xB5, provider=0x003C, app=0x0001, ver=0x04
    private val SMPTE_2094_40_SIGNATURE = byteArrayOf(
        0xB5.toByte(), 0x00, 0x3C, 0x00, 0x01, 0x04,
    )
    private val DOLBY_VISION_CODEC_PREFIXES = setOf("dvhe", "dvh1", "dvav", "dva1", "dav1")
    private val DV_PROFILE_REGEX = Regex("""^(?:dvhe|dvh1|dvav|dva1|dav1)\.(\d{2})(?:\.|$)""", RegexOption.IGNORE_CASE)
    private val INTERLACED_1080I_REGEX = Regex("""(?:^|[^a-z0-9])1080i(?:\d+)?(?:[^a-z0-9]|$)""", RegexOption.IGNORE_CASE)

    internal data class H264SpsParameters(
        val profileIdc: Int,
        val levelIdc: Int,
        val codedWidth: Int = 0,
        val codedHeight: Int = 0,
        val interlaced: Boolean? = null,
    )

    internal data class HevcConfigParameters(
        val generalProfileIdc: Int,
        val generalLevelIdc: Int,
        val codedWidth: Int = 0,
        val codedHeight: Int = 0,
    )

    /**
     * Maps Dialbird's [DoviProfile7Mode] to ExoplayerHdrUtils's [TransformStrategy], or `null`
     * when [DoviProfile7Mode.PASS_RAW] requests bypassing bitstream rewriting completely (unless
     * [stripHdr10PlusSei] is requested).
     */
    @JvmOverloads
    fun doviTransformStrategyFor(
        mode: DoviProfile7Mode,
        stripHdr10PlusSei: Boolean = false,
    ): TransformStrategy? {
        val hdr10Plus = if (stripHdr10PlusSei) Hdr10PlusStrategy.DISCARD else Hdr10PlusStrategy.KEEP
        return when (mode) {
            DoviProfile7Mode.CONVERT_TO_8_1 -> TransformStrategy(
                doviP7Fel = DoviStrategy.CONVERT_TO_P8,
                doviP7Mel = DoviStrategy.CONVERT_TO_P8,
                doviHdr10Plus = hdr10Plus,
            )
            DoviProfile7Mode.PASS_RAW -> if (stripHdr10PlusSei) {
                TransformStrategy(
                    doviP7Fel = DoviStrategy.KEEP,
                    doviP7Mel = DoviStrategy.KEEP,
                    doviHdr10Plus = Hdr10PlusStrategy.DISCARD,
                )
            } else {
                null
            }
            DoviProfile7Mode.FORCE_HDR10 -> TransformStrategy(
                doviP7Fel = DoviStrategy.DISCARD,
                doviP7Mel = DoviStrategy.DISCARD,
                doviHdr10Plus = hdr10Plus,
            )
        }
    }

    fun detectHdrFormat(videoFormat: Format?): String {
        if (videoFormat == null) return "SDR"
        val mime = videoFormat.sampleMimeType.orEmpty().trim()
        val codecsLower = videoFormat.codecs.orEmpty().trim().lowercase(Locale.US)
        if (mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) ||
            mime.equals("video/dolby-vision", ignoreCase = true) ||
            hasDolbyVisionCodec(codecsLower)
        ) {
            return "Dolby Vision"
        }
        val transfer = videoFormat.colorInfo?.colorTransfer ?: Format.NO_VALUE
        return when (transfer) {
            C.COLOR_TRANSFER_ST2084 -> if (hasHdr10PlusIndicators(videoFormat, codecsLower)) "HDR10+" else "HDR10"
            C.COLOR_TRANSFER_HLG -> "HLG"
            else -> "SDR"
        }
    }

    private fun hasDolbyVisionCodec(codecsLower: String): Boolean {
        if (codecsLower.isEmpty()) return false
        return codecsLower.split(',', ' ', ';').any { raw ->
            val tok = raw.trim()
            if (tok.isEmpty()) false
            else tok.substringBefore('.') in DOLBY_VISION_CODEC_PREFIXES
        }
    }

    private fun hasHdr10PlusIndicators(videoFormat: Format, codecsLower: String): Boolean {
        val labelLower = videoFormat.label.orEmpty().lowercase(Locale.US)
        fun textHasHdr10Plus(text: String): Boolean =
            "hdr10+" in text || "hdr10plus" in text || "2094-40" in text || "2094_40" in text || "smpte2094" in text || "st2094" in text
        if (textHasHdr10Plus(codecsLower) || textHasHdr10Plus(labelLower)) return true
        val isHdr10PlusCapableCodec = codecsLower.contains("av01") ||
            codecsLower.contains("hev1") ||
            codecsLower.contains("hvc1")
        if (isHdr10PlusCapableCodec && ("hdr10p" in codecsLower || "+2094" in codecsLower)) {
            return true
        }
        val metadata = videoFormat.metadata
        if (metadata != null) {
            for (i in 0 until metadata.length()) {
                if (textHasHdr10Plus(metadata.get(i).toString().lowercase(Locale.US))) {
                    return true
                }
            }
        }
        // hdrStaticInfo describes the display and content light levels. It cannot carry T.35 data.
        for (initBytes in videoFormat.initializationData) {
            if (containsSubsequence(initBytes, SMPTE_2094_40_SIGNATURE)) {
                return true
            }
        }
        return false
    }

    internal fun hasHdr10PlusPayload(buffer: ByteBuffer?): Boolean {
        if (buffer == null || buffer.remaining() < SMPTE_2094_40_SIGNATURE.size) return false
        val start = buffer.position()
        for (i in SMPTE_2094_40_SIGNATURE.indices) {
            if (buffer[start + i] != SMPTE_2094_40_SIGNATURE[i]) return false
        }
        return true
    }

    internal fun hasFrameHdr10Plus(output: MediaFormat?): Boolean {
        if (Build.VERSION.SDK_INT < 29 || output == null) return false
        return runCatching {
            output.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO) &&
                hasHdr10PlusPayload(output.getByteBuffer(MediaFormat.KEY_HDR10_PLUS_INFO))
        }.getOrDefault(false)
    }

    private fun containsSubsequence(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    /** Extracts numeric Dolby Vision profile (e.g. 5, 7, 8, 10) from codec string, profile info, or label. */
    fun extractDolbyVisionProfile(videoFormat: Format?): Int {
        if (videoFormat == null) return 0
        val codecs = videoFormat.codecs.orEmpty().trim()
        if (codecs.isNotEmpty()) {
            for (raw in codecs.split(',', ' ', ';')) {
                val match = DV_PROFILE_REGEX.find(raw.trim()) ?: continue
                val parsed = match.groupValues[1].toIntOrNull()
                if (parsed != null && parsed in 1..20) return parsed
            }
        }
        val mime = videoFormat.sampleMimeType.orEmpty().lowercase(Locale.US)
        if (mime == MimeTypes.VIDEO_DOLBY_VISION || mime == "video/dolby-vision" || hasDolbyVisionCodec(codecs.lowercase(Locale.US))) {
            val codecProfile = runCatching {
                MediaCodecUtil.getCodecProfileAndLevel(videoFormat)?.first
            }.getOrNull()
            when (codecProfile) {
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavPer -> return 1
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavPen -> return 2
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDer -> return 3
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtr -> return 4
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn -> return 5
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDth -> return 6
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb -> return 7
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt -> return 8
                MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavSe -> return 9
                1024 -> return 10 // CodecProfileLevel.DolbyVisionProfileDvav110 (API 33+)
            }
        }
        val labelLower = videoFormat.label.orEmpty().lowercase(Locale.US)
        Regex("""(?:profile\s*|dv\s*p)(\d{1,2})\b""").find(labelLower)?.let { m ->
            val p = m.groupValues[1].toIntOrNull()
            if (p != null && p in 1..20 && ("dolby" in labelLower || "dovi" in labelLower || "dv" in labelLower)) {
                return p
            }
        }
        return 0
    }

    /** Returns true when dynamic SMPTE ST 2094-40 HDR10+ metadata or signaling is present on [videoFormat]. */
    fun hasHdr10PlusMetadata(videoFormat: Format?): Boolean {
        if (videoFormat == null) return false
        return hasHdr10PlusIndicators(videoFormat, videoFormat.codecs.orEmpty().trim().lowercase(Locale.US))
    }

    /**
     * Returns true when `FORCE_HDR10` / HDR10+ SEI stripping can actually alter [videoFormat]:
     * HDR10+, Dolby Vision profile 7 or unknown profile (0), or Dolby Vision with HDR10+ metadata.
     * Profiles 5 and 8 without HDR10+ metadata are left untouched by the bitstream rewriter.
     */
    fun hdr10RetryCanChange(videoFormat: Format?, frameHdr10Plus: Boolean = false): Boolean = when (detectHdrFormat(videoFormat)) {
        "HDR10+" -> true
        "HDR10" -> frameHdr10Plus
        "Dolby Vision" -> extractDolbyVisionProfile(videoFormat).let { it == 7 || it == 0 } ||
            frameHdr10Plus || hasHdr10PlusMetadata(videoFormat)
        else -> false
    }

    /** Extracts an object/spatial audio format tag (e.g. `"Dolby Atmos"`, `"DTS:X"`, `"IAMF"`, `"MPEG-H 3D"`) for diagnostics & badges. */
    fun extractAudioObjectFormat(
        audioFormat: Format?,
        passthroughActive: Boolean = false,
    ): String {
        if (audioFormat == null) return ""
        val mime = audioFormat.sampleMimeType.orEmpty().lowercase(Locale.US)
        val codecs = audioFormat.codecs.orEmpty().lowercase(Locale.US)
        val label = audioFormat.label.orEmpty().lowercase(Locale.US)
        val combined = "$mime $codecs $label"

        return when {
            PremiumFormatFormatter.hasImaxToken(combined) -> "IMAX Enhanced"
            mime == MimeTypes.AUDIO_E_AC3_JOC ||
                "ec+3" in codecs ||
                "joc" in codecs ||
                "atmos" in combined -> "Dolby Atmos"
            mime == MimeTypes.AUDIO_DTS_X ||
                "dtsx" in codecs ||
                "dts:x" in combined ||
                "dts-x" in combined ||
                "dts_uhd" in combined ||
                mime == "audio/vnd.dts.uhd" -> "DTS:X"
            mime == "audio/iamf" || "iamf" in codecs || "iamf" in label -> "IAMF"
            mime == "audio/mpegh-mha1" ||
                mime == "audio/mpegh-mhm1" ||
                "mhm1" in codecs ||
                "mhm2" in codecs ||
                "mha1" in codecs ||
                "mha2" in codecs ||
                "mpeg-h" in label -> "MPEG-H 3D"
            mime == MimeTypes.AUDIO_AC4 || "ac-4" in codecs || "ac4" in label -> "AC-4"
            mime == MimeTypes.AUDIO_TRUEHD && passthroughActive -> "TrueHD"
            else -> ""
        }
    }

    /** Detects H.264 High 10 (Hi10P, profile_idc = 110) from codec string or AVCC/Annex-B initialization data. */
    fun isH264Hi10pFormat(format: Format?): Boolean {
        if (format == null) return false
        val mime = format.sampleMimeType.orEmpty().lowercase(Locale.US)
        val codecs = format.codecs.orEmpty().trim().lowercase(Locale.US)
        val looksH264 = mime == MimeTypes.VIDEO_H264 ||
            mime == "video/h264" ||
            codecs.startsWith("avc1") ||
            codecs.startsWith("avc3") ||
            codecs.contains("h264")
        if (!looksH264) return false

        for (raw in codecs.split(',', ' ', ';')) {
            val tok = raw.trim()
            if ((tok.startsWith("avc1.") || tok.startsWith("avc3.")) && tok.length >= 7) {
                val profileHex = tok.substring(5, 7)
                if (profileHex.equals("6e", ignoreCase = true)) return true
            }
        }
        for (initBytes in format.initializationData) {
            val spsProfileIdc = extractH264ProfileIdc(initBytes)
            if (spsProfileIdc == 110) return true
        }
        val labelLower = format.label.orEmpty().lowercase(Locale.US)
        if ("hi10p" in labelLower || "high 10" in labelLower) return true
        val codecProfile = runCatching {
            MediaCodecUtil.getCodecProfileAndLevel(format)?.first
        }.getOrNull()
        return codecProfile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
    }

    /** Detects interlaced 1080i broadcast streams via H.264 SPS `frame_mbs_only_flag`, MPEG-2 broadcast cues, or labels/URLs. */
    fun isInterlaced1080Broadcast(
        format: Format?,
        streamUrl: String = "",
        isLive: Boolean = false,
    ): Boolean {
        if (format == null) return false
        val label = format.label.orEmpty()
        val urlLower = streamUrl.lowercase(Locale.US)
        if (INTERLACED_1080I_REGEX.containsMatchIn(label) ||
            INTERLACED_1080I_REGEX.containsMatchIn(urlLower)
        ) {
            return true
        }
        val width = format.width
        val height = format.height
        val is1080Height = height in 1072..1088 || (width >= 1440 && height in 540..544)
        if (!is1080Height) return false

        val mime = format.sampleMimeType.orEmpty().lowercase(Locale.US)
        if (mime == MimeTypes.VIDEO_H264 || format.codecs.orEmpty().lowercase(Locale.US).startsWith("avc")) {
            for (initBytes in format.initializationData) {
                val interlaced = parseH264SpsInterlaced(initBytes)
                if (interlaced != null) return interlaced
            }
        }
        if (mime == MimeTypes.VIDEO_MPEG2 && isLive) {
            return true
        }
        return false
    }

    /**
     * Determines whether [format] on [streamUrl] should route cleanly to libmpv instead of Media3:
     * H.264 Hi10P without HW decoder, unsupported VVC/H.266, unsupported DV Profile 10,
     * MediaTek VC-1 MKVs (or VC-1 without HW decoder), and interlaced 1080i broadcast streams.
     */
    fun shouldRouteFormatToLibMpv(
        format: Format?,
        streamUrl: String = "",
        isLive: Boolean = false,
        capabilities: DeviceCapabilitySnapshot? = null,
        supportsH264Hi10pHardware: Boolean = false,
        hasMediaTekVc1Quirk: Boolean = false,
    ): String? {
        if (format == null) return null
        val mime = format.sampleMimeType.orEmpty().lowercase(Locale.US)
        val codecs = format.codecs.orEmpty().lowercase(Locale.US)

        if (isH264Hi10pFormat(format) && !supportsH264Hi10pHardware) {
            return "H.264 Hi10P requires libmpv software decode on this device"
        }
        if ((DeviceMediaCapabilities.isVvcMimeType(mime) || "vvc" in codecs || "h266" in codecs) &&
            capabilities?.supportsVvcHardware == false
        ) {
            return "VVC/H.266 hardware decoder unavailable"
        }
        val dvProfile = extractDolbyVisionProfile(format)
        if (dvProfile == 10 && capabilities?.supportsDvProfile10 == false &&
            !capabilities.canDecodeDv10BaseLayer(format.width, format.height)
        ) {
            return "Dolby Vision Profile 10 hardware decoder unavailable"
        }
        // RFC 6381 uses comma-separated identifiers. Both avc1 and hvc1 end in "vc1".
        val hasVc1Codec = "vc1" in codecs && codecs.splitToSequence(',').any {
            val token = it.trim().substringBefore('.')
            token == "vc1" || token == "wvc1"
        }
        if (DeviceMediaCapabilities.isVc1MimeType(mime) || hasVc1Codec) {
            val container = format.containerMimeType.orEmpty().lowercase(Locale.US)
            val urlLower = streamUrl.lowercase(Locale.US)
            val isMkv = "matroska" in container ||
                "webm" in container ||
                urlLower.contains(".mkv")
            if ((hasMediaTekVc1Quirk && isMkv) || capabilities?.supportsVc1Hardware == false) {
                return if (hasMediaTekVc1Quirk && isMkv) {
                    "MediaTek VC-1 MKV routed to libmpv"
                } else {
                    "VC-1 hardware decoder unavailable"
                }
            }
        }
        if (isInterlaced1080Broadcast(format, streamUrl, isLive)) {
            return "Interlaced 1080i broadcast stream routed to libmpv"
        }
        return null
    }

    internal fun extractH264SpsNal(initBytes: ByteArray): ByteArray? {
        if (initBytes.size < 4) return null
        // AVCC decoder configuration record: configurationVersion == 1
        if (initBytes[0].toInt() == 1 && initBytes.size >= 8) {
            val numSps = initBytes[5].toInt() and 0x1F
            if (numSps > 0) {
                val spsLen = ((initBytes[6].toInt() and 0xFF) shl 8) or (initBytes[7].toInt() and 0xFF)
                if (spsLen > 0 && 8 + spsLen <= initBytes.size) {
                    if (initBytes[8].toInt() and 0x9F != 7) return null
                    return initBytes.copyOfRange(8, 8 + spsLen)
                }
            }
        }
        // Annex-B start code scan for nal_unit_type == 7 (SPS)
        var i = 0
        while (i + 3 < initBytes.size) {
            val startCodeLen = when {
                initBytes[i].toInt() == 0 && initBytes[i + 1].toInt() == 0 && initBytes[i + 2].toInt() == 1 -> 3
                i + 4 < initBytes.size &&
                    initBytes[i].toInt() == 0 &&
                    initBytes[i + 1].toInt() == 0 &&
                    initBytes[i + 2].toInt() == 0 &&
                    initBytes[i + 3].toInt() == 1 -> 4
                else -> 0
            }
            if (startCodeLen > 0) {
                val nalStart = i + startCodeLen
                if (nalStart < initBytes.size && (initBytes[nalStart].toInt() and 0x1F) == 7) {
                    var nalEnd = initBytes.size
                    var j = nalStart + 1
                    while (j + 2 < initBytes.size) {
                        if (initBytes[j].toInt() == 0 && initBytes[j + 1].toInt() == 0 &&
                            (initBytes[j + 2].toInt() == 1 || (j + 3 < initBytes.size && initBytes[j + 2].toInt() == 0 && initBytes[j + 3].toInt() == 1))
                        ) {
                            nalEnd = j
                            break
                        }
                        j++
                    }
                    return initBytes.copyOfRange(nalStart, nalEnd)
                }
                i = nalStart
            } else {
                i++
            }
        }
        return null
    }

    private fun extractH264ProfileIdc(initBytes: ByteArray): Int? {
        val sps = extractH264SpsNal(initBytes) ?: return null
        return if (sps.size >= 4) (sps[1].toInt() and 0xFF) else null
    }

    /**
     * Parses structural H.264 SPS parameters (`profile_idc`, `level_idc`, coded width/height,
     * `frame_mbs_only_flag`) from AVCC or Annex-B initialization data (`PL-P1-00d`).
     */
    internal fun parseH264SpsParameters(initBytes: ByteArray): H264SpsParameters? {
        // A profile/level prefix is not an SPS and cannot establish reuse compatibility.
        val nal = extractH264SpsNal(initBytes) ?: return null
        if (nal.size !in 5..65535 || nal[0].toInt() and 0x9F != 7) return null
        val rbsp = ByteArray(nal.size)
        var rbspLen = 0
        var zeros = 0
        for (idx in 1 until nal.size) {
            val b = nal[idx].toInt() and 0xFF
            if (zeros >= 2 && b == 0x03) {
                zeros = 0
                continue
            }
            rbsp[rbspLen++] = nal[idx]
            zeros = if (b == 0) zeros + 1 else 0
        }
        if (rbspLen < 4) return null
        val profileIdc = rbsp[0].toInt() and 0xFF
        val levelIdc = rbsp[2].toInt() and 0xFF
        var bitOffset = 24
        val totalBits = rbspLen * 8

        fun readBit(): Int? {
            if (bitOffset >= totalBits) return null
            val byteIdx = bitOffset ushr 3
            val shift = 7 - (bitOffset and 7)
            bitOffset++
            return (rbsp[byteIdx].toInt() ushr shift) and 1
        }

        fun readUe(): Int? {
            var leadingZeros = 0
            while (true) {
                val b = readBit() ?: return null
                if (b == 0) leadingZeros++ else break
                if (leadingZeros > 24) return null
            }
            var value = 1
            repeat(leadingZeros) {
                val b = readBit() ?: return null
                value = (value shl 1) or b
            }
            return value - 1
        }

        fun readSe(): Int? {
            val u = readUe() ?: return null
            val mag = (u + 1) ushr 1
            return if ((u and 1) != 0) mag else -mag
        }

        readUe() ?: return null // seq_parameter_set_id
        if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244 ||
            profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118 ||
            profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134 || profileIdc == 135
        ) {
            val chromaFormatIdc = readUe() ?: return null
            if (chromaFormatIdc > 3) return null
            if (chromaFormatIdc == 3) {
                readBit() ?: return null
            }
            readUe() ?: return null // bit_depth_luma_minus8
            readUe() ?: return null // bit_depth_chroma_minus8
            readBit() ?: return null // qpprime_y_zero_transform_bypass_flag
            val seqScalingMatrixPresent = readBit() ?: return null
            if (seqScalingMatrixPresent == 1) {
                val listCount = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until listCount) {
                    val present = readBit() ?: return null
                    if (present == 1) {
                        val size = if (i < 6) 16 else 64
                        var lastScale = 8
                        var nextScale = 8
                        for (j in 0 until size) {
                            if (nextScale != 0) {
                                val delta = readSe() ?: return null
                                nextScale = (lastScale + delta + 256) and 0xFF
                            }
                            lastScale = if (nextScale == 0) lastScale else nextScale
                        }
                    }
                }
            }
        }
        readUe() ?: return null // log2_max_frame_num_minus4
        val pocType = readUe() ?: return null
        if (pocType > 2) return null
        if (pocType == 0) {
            readUe() ?: return null
        } else if (pocType == 1) {
            readBit() ?: return null
            readSe() ?: return null
            readSe() ?: return null
            val numRefFramesInPoc = readUe() ?: return null
            if (numRefFramesInPoc > 255) return null
            repeat(numRefFramesInPoc) { readSe() ?: return null }
        }
        readUe() ?: return null // max_num_ref_frames
        readBit() ?: return null // gaps_in_frame_num_value_allowed_flag
        val picWidthInMbsMinus1 = readUe() ?: return null
        val picHeightInMapUnitsMinus1 = readUe() ?: return null
        val frameMbsOnlyFlag = readBit() ?: return null
        val codedWidth = (picWidthInMbsMinus1 + 1) * 16
        val codedHeight = (picHeightInMapUnitsMinus1 + 1) * 16 * (2 - frameMbsOnlyFlag)
        return H264SpsParameters(
            profileIdc = profileIdc,
            levelIdc = levelIdc,
            codedWidth = codedWidth,
            codedHeight = codedHeight,
            interlaced = frameMbsOnlyFlag == 0,
        )
    }

    /** Parses H.264 SPS RBSP `frame_mbs_only_flag`; returns true if interlaced (flag == 0), false if progressive (flag == 1), null if invalid. */
    internal fun parseH264SpsInterlaced(initBytes: ByteArray): Boolean? =
        parseH264SpsParameters(initBytes)?.interlaced

    private fun parseHevcSps(bytes: ByteArray, start: Int, end: Int): HevcConfigParameters? {
        if (end - start !in 8..65535 || (bytes[start].toInt() and 0xFE) != 0x42 ||
            (bytes[start + 1].toInt() and 7) == 0
        ) return null
        return try {
            val sps = androidx.media3.container.NalUnitUtil.parseH265SpsNalUnit(bytes, start, end, null)
            val profile = sps.profileTierLevel ?: return null
            if (sps.decodedWidth <= 0 || sps.decodedHeight <= 0) return null
            HevcConfigParameters(profile.generalProfileIdc, profile.generalLevelIdc, sps.decodedWidth, sps.decodedHeight)
        } catch (_: RuntimeException) {
            null
        }
    }

    internal fun parseHevcConfigParameters(initBytes: ByteArray): HevcConfigParameters? {
        fun u8(index: Int) = initBytes[index].toInt() and 0xFF
        fun u16(index: Int) = (u8(index) shl 8) or u8(index + 1)
        if (initBytes.isEmpty()) return null
        if (u8(0) == 1) {
            // hvcC stores length-prefixed NAL arrays after its 23-byte header. All arrays
            // must fit, even if the first one contains an otherwise parseable SPS.
            if (initBytes.size < 23) return null
            var offset = 23
            var result: HevcConfigParameters? = null
            repeat(u8(22)) {
                if (initBytes.size - offset < 3) return null
                val type = u8(offset) and 63
                val count = u16(offset + 1)
                offset += 3
                repeat(count) {
                    if (initBytes.size - offset < 2) return null
                    val length = u16(offset)
                    offset += 2
                    if (length < 2 || length > initBytes.size - offset) return null
                    if ((u8(offset) ushr 1) and 63 != type) return null
                    if (type == 33) {
                        val sps = parseHevcSps(initBytes, offset, offset + length) ?: return null
                        if (result != null && result != sps) return null
                        result = sps
                    }
                    offset += length
                }
            }
            return result
        }
        // Annex B may mix three- and four-byte start codes. Exclude the entire run of
        // trailing zero bytes, including the optional leading zero of the next prefix.
        var start = -1
        var zeros = 0
        for (index in initBytes.indices) {
            val byte = u8(index)
            if (byte == 1 && zeros >= 2) {
                if (start >= 0) return parseHevcSps(initBytes, start, index - zeros)
                if (index + 1 < initBytes.size && (u8(index + 1) and 0xFE) == 0x42) start = index + 1
            }
            zeros = if (byte == 0) zeros + 1 else 0
        }
        return if (start < 0) null else parseHevcSps(initBytes, start, initBytes.size - zeros)
    }

    // Some broadcasters omit the rest of the SPS at discontinuities. If neither SPS
    // can be parsed, permit framing and SEI changes only when every other NAL is
    // byte-identical. Never infer matching dimensions from profile/level alone.
    private fun annexBAvcConfig(format: Format): List<ByteBuffer>? {
        val config = mutableListOf<ByteBuffer>()
        var hasSps = false
        for (bytes in format.initializationData) {
            var start = -1
            var zeros = 0
            for (i in 0..bytes.size) {
                val end = i == bytes.size
                if (end || (bytes[i].toInt() == 1 && zeros >= 2)) {
                    if (start < 0) {
                        if (end || i != zeros) return null
                    } else {
                        val length = i - zeros - start
                        if (length <= 0 || bytes[start].toInt() < 0) return null
                        val type = bytes[start].toInt() and 0x1F
                        if (type == 7) {
                            if (length < 5) return null
                            hasSps = true
                        }
                        if (type != 6) config.add(ByteBuffer.wrap(bytes, start, length))
                    }
                    start = i + 1
                }
                if (!end) zeros = if (bytes[i].toInt() == 0) zeros + 1 else 0
            }
        }
        return config.takeIf { hasSps }
    }

    /**
     * `PL-P1-00d`: Compares parsed SPS/PPS structural parameters (profile, level, coded dimensions)
     * instead of raw byte-for-byte `initializationDataEquals` so harmless SEI bytes, start-code
     * length differences, or SPS/PPS NAL ordering variations across `#EXT-X-DISCONTINUITY` do not
     * trigger unnecessary MediaTek/Amlogic codec teardown.
     */
    internal fun hasEquivalentCodecInitParameters(oldFormat: Format, newFormat: Format): Boolean {
        if (oldFormat.initializationDataEquals(newFormat)) return true
        if (oldFormat.initializationData.isEmpty() || newFormat.initializationData.isEmpty()) return false
        val oldMime = oldFormat.sampleMimeType.orEmpty()
        val newMime = newFormat.sampleMimeType.orEmpty()
        if (!oldMime.equals(newMime, ignoreCase = true)) return false
        val sameDeclaredDims = oldFormat.width == newFormat.width && oldFormat.height == newFormat.height
        if (!sameDeclaredDims) return false

        if (oldMime.equals(MimeTypes.VIDEO_H264, ignoreCase = true)) {
            val oldSps = oldFormat.initializationData.firstNotNullOfOrNull { parseH264SpsParameters(it) }
            val newSps = newFormat.initializationData.firstNotNullOfOrNull { parseH264SpsParameters(it) }
            if (oldSps != null && newSps != null) {
                return oldSps == newSps
            }
            if (oldSps == null && newSps == null) {
                val oldConfig = annexBAvcConfig(oldFormat) ?: return false
                return oldConfig == annexBAvcConfig(newFormat)
            }
        } else if (oldMime.equals(MimeTypes.VIDEO_H265, ignoreCase = true)) {
            val oldHevc = oldFormat.initializationData.firstNotNullOfOrNull { parseHevcConfigParameters(it) }
            val newHevc = newFormat.initializationData.firstNotNullOfOrNull { parseHevcConfigParameters(it) }
            if (oldHevc != null && newHevc != null) {
                return oldHevc == newHevc
            }
        }
        return false
    }

    /**
     * `PL-P1-00d`: Returns `true` when [oldFps] and [newFps] are compatible across HLS
     * discontinuities — unset (`<= 0`), within `<= 5 fps`, standard 2:1 broadcast ratios
     * (`29.97 <-> 59.94`, `30 <-> 60`, `25 <-> 50`, `23.976 <-> 47.952`, `24 <-> 48`), or
     * standard 5:4 / 3:2 telecine ratios (`23.976 <-> 29.97`, `24 <-> 30`).
     */
    internal fun isToleratedDiscontinuityFrameRate(oldFps: Float, newFps: Float): Boolean {
        if (oldFps <= 0f || newFps <= 0f) return true
        if (abs(oldFps - newFps) <= 5.0f) return true
        val lo = minOf(oldFps, newFps)
        val hi = maxOf(oldFps, newFps)
        val ratio = hi / lo
        // Standard 2:1 broadcast (30<->60, 29.97<->59.94, 25<->50, 24<->48)
        if (abs(ratio - 2.0f) <= 0.05f) return true
        // Standard 5:4 telecine / film-to-NTSC (24<->30, 23.976<->29.97)
        if (abs(ratio - 1.25f) <= 0.04f) return true
        return false
    }

    internal fun isAmlogicOrMediaTekDecoder(codecName: String): Boolean {
        val lower = codecName.lowercase(Locale.US)
        return "amlogic" in lower || "mtk" in lower || "mediatek" in lower
    }

    /**
     * Pure discard-reason computation for Amlogic/MediaTek decoder reuse checks (returns 0 when
     * default Media3 behavior applies). Compares parsed SPS/PPS parameters and ignores unset or
     * standard broadcast-ratio FPS deltas across `#EXT-X-DISCONTINUITY` (`PL-P1-00d`).
     */
    internal fun evaluateCodecReuseDiscardReasons(
        codecName: String,
        oldFormat: Format,
        newFormat: Format,
    ): Int {
        if (!isAmlogicOrMediaTekDecoder(codecName)) return 0
        // Adaptive switches must use the renderer’s own reuse evaluation.
        if (oldFormat.width != newFormat.width || oldFormat.height != newFormat.height) return 0
        if (!hasEquivalentCodecInitParameters(oldFormat, newFormat)) {
            return DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED
        }
        if (!isToleratedDiscontinuityFrameRate(oldFormat.frameRate, newFormat.frameRate)) {
            return DecoderReuseEvaluation.DISCARD_REASON_VIDEO_FRAME_RATE_CHANGED
        }
        return 0
    }

    /**
     * Guards codec reuse on Amlogic and MediaTek decoders: forces codec reconfiguration only when
     * parsed SPS/PPS parameters actually change OR frame rate jumps outside standard broadcast ratios.
     */
    internal fun evaluateCodecReuseOverride(
        codecName: String,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation? {
        val discardReasons = evaluateCodecReuseDiscardReasons(codecName, oldFormat, newFormat)
        if (discardReasons == 0) return null
        return DecoderReuseEvaluation(
            codecName,
            oldFormat,
            newFormat,
            DecoderReuseEvaluation.REUSE_RESULT_NO,
            discardReasons,
        )
    }

    internal fun isFireTvStick4kMax(deviceModel: String = Build.MODEL.orEmpty()): Boolean =
        deviceModel.trim().equals("AFTKA", ignoreCase = true)

    internal fun isHev1Codec(format: Format): Boolean =
        format.sampleMimeType.equals(MimeTypes.VIDEO_H265, ignoreCase = true) &&
            (format.codecs?.contains("hev1", ignoreCase = true) == true)

    internal fun shouldStripHdrStaticInfoForQuirk(
        deviceModel: String,
        format: Format,
    ): Boolean = isFireTvStick4kMax(deviceModel) && isHev1Codec(format)

    // API 28 has no MediaFormat.removeKey. Strip only static metadata from the
    // immutable input copy before Media3 builds the platform format.
    internal fun formatForCodec(
        format: Format,
        deviceModel: String = Build.MODEL.orEmpty(),
        sdk: Int = Build.VERSION.SDK_INT,
    ): Format {
        val color = format.colorInfo ?: return format
        if (sdk >= 29 || color.hdrStaticInfo == null || !shouldStripHdrStaticInfoForQuirk(deviceModel, format)) return format
        return format.buildUpon().setColorInfo(color.buildUpon().setHdrStaticInfo(null).build()).build()
    }

    internal fun applyDeviceMediaFormatQuirks(
        mediaFormat: MediaFormat,
        format: Format,
        deviceModel: String = Build.MODEL.orEmpty(),
    ) {
        if (Build.VERSION.SDK_INT >= 29 && shouldStripHdrStaticInfoForQuirk(deviceModel, format) &&
            mediaFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
        ) {
            mediaFormat.removeKey(MediaFormat.KEY_HDR_STATIC_INFO)
        }
    }

    internal fun computeGuardedCodecMaxValues(
        codecName: String,
        format: Format,
        baseWidth: Int,
        baseHeight: Int,
        baseInputSize: Int,
        deviceModel: String = Build.MODEL.orEmpty(),
    ): IptvPlayerPool.GuardedCodecMaxValues {
        val guardedWidth = if (codecName.equals("OMX.amlogic.avc.decoder.awesome", ignoreCase = true)) {
            maxOf(baseWidth, 1920)
        } else {
            baseWidth
        }
        val guardedHeight = if (codecName.equals("OMX.amlogic.avc.decoder.awesome", ignoreCase = true)) {
            maxOf(baseHeight, 1089)
        } else {
            baseHeight
        }
        val mime = format.sampleMimeType.orEmpty()
        val isHevcOrDv = mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) ||
            mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)
        val guardedInputSize = if (isHevcOrDv) {
            val effectiveW = maxOf(guardedWidth, format.width).coerceAtLeast(0)
            val effectiveH = maxOf(guardedHeight, format.height).coerceAtLeast(0)
            val floorBytes = if (effectiveW > 0 && effectiveH > 0) {
                ((effectiveW.toLong() * effectiveH.toLong() * 3L) / 6L)
                    .coerceAtMost(MAX_GUARDED_HEVC_DV_INPUT_SIZE_BYTES.toLong())
                    .toInt()
            } else {
                0
            }
            when {
                baseInputSize > 0 -> {
                    val boosted = ((baseInputSize.toLong() * 3L) / 2L)
                        .coerceAtMost(MAX_GUARDED_HEVC_DV_INPUT_SIZE_BYTES.toLong())
                        .toInt()
                    maxOf(baseInputSize, boosted, floorBytes)
                }
                isFireTvStick4kMax(deviceModel) && floorBytes > 0 -> floorBytes
                else -> baseInputSize
            }
        } else {
            baseInputSize
        }
        return IptvPlayerPool.GuardedCodecMaxValues(guardedWidth, guardedHeight, guardedInputSize)
    }
}
