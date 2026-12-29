package com.dialbird.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

@OptIn(UnstableApi::class)
class AndroidHdrRendererPolicyTest {
    // HEVC Main 10, level 5.1, 3840 x 2160, with emulation prevention bytes.
    private val sps = byteArrayOf(
        66, 1, 1, 2, 32, 0, 0, 3, 0, -112, 0, 0, 3, 0, 0, 3, 0,
        -103, -96, 1, -32, 32, 2, 28, 77, -108, 87, -110, 70, -38, -56,
    )
    private val annex = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1, 68, 1)
    private val hvcc = ByteArray(23).apply {
        this[0] = 1
        this[1] = 2
        this[12] = 153.toByte()
        this[22] = 2
    } + byteArrayOf(32, 0, 1, 0, 3, 64, 1, 12, 33, 0, 1, 0, sps.size.toByte()) + sps

    @Test
    fun hvccAndAnnexBResolveTheSameSpsEvenWithVpsAndFourBytePrefixes() {
        val a = requireNotNull(HdrBitstreamRewriters.parseHevcConfigParameters(annex))
        assertEquals(3840, a.codedWidth)
        assertEquals(2160, a.codedHeight)
        assertEquals(a, HdrBitstreamRewriters.parseHevcConfigParameters(hvcc))
        val format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
            .setInitializationData(listOf(annex)).build()
        val alternate = format.buildUpon().setInitializationData(listOf(hvcc)).build()
        assertTrue(HdrBitstreamRewriters.hasEquivalentCodecInitParameters(format, alternate))
    }

    @Test
    fun truncatedOrMissingHevcArraysNeverMatchOnHeaderAlone() {
        for (length in 0 until hvcc.size) {
            assertNull("Truncated at $length", HdrBitstreamRewriters.parseHevcConfigParameters(hvcc.copyOf(length)))
        }
        val wrongType = hvcc.copyOf().apply { this[31] = 34 }
        assertNull(HdrBitstreamRewriters.parseHevcConfigParameters(wrongType))
        val oversized = hvcc.copyOf().apply { this[34] = -1 }
        assertNull(HdrBitstreamRewriters.parseHevcConfigParameters(oversized))
    }

    @Test
    fun avcNeedsDimensionsAndScanModeBeforeReuse() {
        val prefix = byteArrayOf(0, 0, 1, 0x67, 0x42, 0, 0x28)
        assertNull(HdrBitstreamRewriters.parseH264SpsParameters(prefix))
        assertNull(HdrBitstreamRewriters.parseH264SpsParameters(prefix + byteArrayOf(0)))
        assertNull(HdrBitstreamRewriters.parseH264SpsParameters(byteArrayOf(1, 0x42, 0, 0x28)))
        assertTrue(HdrBitstreamRewriters.parseH264SpsInterlaced(prefix + byteArrayOf(-12, 0x68)) == true)
    }

    @Test
    fun incompleteAvcCanChangeFramingButCannotHideDifferentSpsOrPpsBytes() {
        fun format(extra: Int, pps: Int, leadingZero: Boolean) = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1920).setHeight(1080)
            .setInitializationData(listOf(
                (if (leadingZero) byteArrayOf(0) else byteArrayOf()) +
                    byteArrayOf(0, 0, 1, 0x67, 0x64, 0, 0x28, extra.toByte(), 0, 0, 1, 0x68, pps.toByte()),
            )).build()
        val original = format(0xAC, 2, true)
        assertTrue(HdrBitstreamRewriters.hasEquivalentCodecInitParameters(original, format(0xAC, 2, false)))
        assertFalse(HdrBitstreamRewriters.hasEquivalentCodecInitParameters(original, format(0xAD, 2, false)))
        assertFalse(HdrBitstreamRewriters.hasEquivalentCodecInitParameters(original, format(0xAC, 3, false)))
    }

    @Test
    fun profileTenKeepsSecureTunneledAv1AndProfileFiveCannotUseOrdinaryHevc() {
        val calls = mutableListOf<Triple<String, Boolean, Boolean>>()
        fun decoders(profile: Int) = DialbirdRenderersFactory.nonDvDecoders(
            profile, listOf("native", "base"), secure = true, tunneling = true,
            lookup = { mime, secure, tunnel ->
                calls += Triple(mime, secure, tunnel)
                listOf("base")
            },
            isDolbyVision = { it == "native" },
            key = { it },
        )
        assertEquals(listOf("base", "native"), decoders(10))
        assertEquals(listOf("base", "native"), decoders(9))
        assertEquals(listOf("base", "native"), decoders(8))
        assertEquals(listOf("native"), decoders(5))
        assertEquals(listOf(MimeTypes.VIDEO_AV1, MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265)
            .map { Triple(it, true, true) }, calls)
    }

    @Test
    fun nonDvProfileTenBaseLayerNeedsAnEligibleTenBitAv1Decoder() {
        val caps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("av1"),
            supportsDolbyVisionDisplay = false,
            passthroughAudioCodecs = emptySet(),
            videoLimits = mapOf("av1" to VideoLimits(1920, 1080, 10)),
        )
        assertTrue(caps.canDecodeDv10BaseLayer(1920, 1080))
        assertFalse(caps.canDecodeDv10BaseLayer(3840, 2160))
        assertFalse(caps.copy(videoCodecs = emptySet()).canDecodeDv10BaseLayer())
        assertFalse(caps.copy(videoLimits = mapOf("av1" to VideoLimits(1920, 1080, 8))).canDecodeDv10BaseLayer())
        assertFalse(caps.copy(supportsDolbyVisionDisplay = true).canDecodeDv10BaseLayer())
    }

    @Test
    fun focusPromotionCannotReuseTheDecimatedOutputRateAsAnUndeclaredInputRate() {
        for (rendered in listOf(0f, 25f, 30f, Float.NaN)) {
            assertEquals(60f, DialbirdRenderersFactory.focusedOperatingRate(-1f, -1f, rendered), 0f)
        }
        assertEquals(50f, DialbirdRenderersFactory.focusedOperatingRate(-1f, 50f, 25f), 0f)
        assertEquals(120f, DialbirdRenderersFactory.focusedOperatingRate(120f, 60f, 30f), 0f)
    }

    @Test
    fun uhdRateRequiresARealCodecCapabilityAndDoesNotReplaceAnExistingRate() {
        assertFalse(DialbirdRenderersFactory.requestUhdRate(true, false, false) { false })
        assertFalse(DialbirdRenderersFactory.requestUhdRate(true, true, false) { error("encrypted") })
        assertFalse(DialbirdRenderersFactory.requestUhdRate(true, false, true) { error("already set") })
        assertTrue(DialbirdRenderersFactory.requestUhdRate(true, false, false) { true })
        assertFalse(DialbirdRenderersFactory.requestUhdRate(true, false, false) { error("driver") })
    }

    @Test
    fun dynamicHdr10PlusIsRecognizedWithoutConsumingTheFrameBufferOrScanningStaticHdr() {
        val signature = byteArrayOf(0xB5.toByte(), 0, 0x3C, 0, 1, 4, 1)
        val frame = ByteBuffer.wrap(byteArrayOf(0) + signature)
        frame.position(1)
        assertTrue(HdrBitstreamRewriters.hasHdr10PlusPayload(frame))
        assertEquals(1, frame.position())
        frame.limit(6)
        assertFalse(HdrBitstreamRewriters.hasHdr10PlusPayload(frame))
        val pq = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084)
                .setHdrStaticInfo(signature).build()).build()
        assertEquals("HDR10", HdrBitstreamRewriters.detectHdrFormat(pq))
        assertTrue(HdrBitstreamRewriters.hdr10RetryCanChange(pq, frameHdr10Plus = true))
        assertFalse(HdrBitstreamRewriters.hdr10RetryCanChange(pq))
    }

    @Test
    fun ordinaryTitlesDoNotAcquireAnImaxBadge() {
        for (title in listOf("Cinemax", "Climax", "Primax 4K", "IMAXimum")) {
            val audio = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setLabel(title).build()
            assertEquals("", HdrBitstreamRewriters.extractAudioObjectFormat(audio))
            assertFalse(PremiumFormatFormatter.detectImaxEnhanced(audioObjectFormat = "DTS:X", title = title))
        }
        assertTrue(PremiumFormatFormatter.detectImaxEnhanced(audioObjectFormat = "DTS:X", title = "Film [IMAX Enhanced]"))
    }
}
