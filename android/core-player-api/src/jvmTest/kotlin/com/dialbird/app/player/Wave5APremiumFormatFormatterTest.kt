package com.dialbird.app.player

import com.dialbird.app.player.api.PlayerSlotState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Wave5APremiumFormatFormatterTest {

    @Test
    fun formatVideoHdrLabelHandlesAllDolbyVisionAndHdrFormats() {
        assertEquals("SDR", PremiumFormatFormatter.formatVideoHdrLabel(""))
        assertEquals("SDR", PremiumFormatFormatter.formatVideoHdrLabel("SDR"))
        assertEquals("HDR10", PremiumFormatFormatter.formatVideoHdrLabel("HDR10"))
        assertEquals("HDR10+", PremiumFormatFormatter.formatVideoHdrLabel("HDR10+"))
        assertEquals("HDR10+", PremiumFormatFormatter.formatVideoHdrLabel("HDR10Plus"))
        assertEquals("HLG", PremiumFormatFormatter.formatVideoHdrLabel("HLG"))

        assertEquals("Dolby Vision", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision"))
        assertEquals("Dolby Vision P5", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision", dolbyVisionProfile = 5))
        assertEquals("Dolby Vision P7", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision", dolbyVisionProfile = 7, doviConversionMode = "PASS_RAW"))
        assertEquals("Dolby Vision P7\u21928.1", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision", dolbyVisionProfile = 7, doviConversionMode = "CONVERT_TO_8_1"))
        assertEquals("HDR10", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision", dolbyVisionProfile = 7, doviConversionMode = "FORCE_HDR10"))
        assertEquals("Dolby Vision P8", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision", dolbyVisionProfile = 8))
        assertEquals("Dolby Vision P8.1", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision P8.1", dolbyVisionProfile = 8))
        assertEquals("Dolby Vision P8.4", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision P8.4", dolbyVisionProfile = 8))
        assertEquals("Dolby Vision P8.4", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision HLG", dolbyVisionProfile = 8))
        assertEquals("Dolby Vision P8.2", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision SDR", dolbyVisionProfile = 8))
        assertEquals("Dolby Vision P8", PremiumFormatFormatter.formatVideoHdrLabel("dvhe.08.06"))
        assertEquals("Dolby Vision P10", PremiumFormatFormatter.formatVideoHdrLabel("Dolby Vision", dolbyVisionProfile = 10))
        assertEquals("Dolby Vision P10", PremiumFormatFormatter.formatVideoHdrLabel("dav1.10.06"))
        assertEquals("Dolby Vision P7\u21928.1", PremiumFormatFormatter.formatVideoHdrLabel("dvhe.07.06", doviConversionMode = "CONVERT_TO_8_1"))

        // VerifiedStreamStatsFormatter unified HDR normalization (P2-30)
        assertEquals("DV", VerifiedStreamStatsFormatter.normalizeHdrLabel("dvhe.08.06"))
        assertEquals("DV", VerifiedStreamStatsFormatter.normalizeHdrLabel("dvh1.05.06"))
        assertEquals("DV", VerifiedStreamStatsFormatter.normalizeHdrLabel("dav1.10.06"))
        assertEquals("HDR", VerifiedStreamStatsFormatter.normalizeHdrLabel("PQ"))
        assertEquals("HDR", VerifiedStreamStatsFormatter.normalizeHdrLabel("SMPTE2084"))
        assertEquals("HDR10+", VerifiedStreamStatsFormatter.normalizeHdrLabel("SMPTE2094"))
        assertEquals("HLG", VerifiedStreamStatsFormatter.normalizeHdrLabel("ARIB-STD-B67"))
    }

    @Test
    fun formatAudioLabelMapsObjectLosslessAndExtendedCodecs() {
        assertEquals(
            "Dolby Atmos (TrueHD)",
            PremiumFormatFormatter.formatAudioLabel("audio/truehd", audioObjectFormat = "Dolby Atmos"),
        )
        assertEquals(
            "Dolby Atmos (E-AC-3 JOC)",
            PremiumFormatFormatter.formatAudioLabel("audio/eac3-joc"),
        )
        assertEquals(
            "Dolby Atmos (E-AC-3 JOC)",
            PremiumFormatFormatter.formatAudioLabel("audio/eac3", audioCodec = "ec+3"),
        )
        assertEquals("Dolby TrueHD", PremiumFormatFormatter.formatAudioLabel("audio/truehd"))
        assertEquals("Dolby Digital Plus", PremiumFormatFormatter.formatAudioLabel("audio/eac3"))
        assertEquals("Dolby Digital", PremiumFormatFormatter.formatAudioLabel("audio/ac3"))

        assertEquals("DTS:X P2", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dts.uhd"))
        assertEquals("DTS:X P2", PremiumFormatFormatter.formatAudioLabel("", audioCodec = "dtsx-p2"))
        assertEquals("DTS:X", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dts.hd", audioObjectFormat = "DTS:X"))
        assertEquals("DTS-HD", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dts.hd"))
        assertEquals("DTS-HD MA", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dts.hd", audioCodec = "dts-hd ma"))
        assertEquals("DTS-HD MA", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dts.hd", audioCodec = "dtsl"))
        assertEquals("DTS-HD HRA", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dts.hd", audioCodec = "dts-hd hra"))
        assertEquals("DTS", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dts"))

        assertEquals("AC-4", PremiumFormatFormatter.formatAudioLabel("audio/ac4"))
        assertEquals("AC-4", PremiumFormatFormatter.formatAudioLabel("", audioCodec = "ac-4"))
        assertEquals(
            "Dolby Atmos (AC-4)",
            PremiumFormatFormatter.formatAudioLabel("audio/ac4", audioObjectFormat = "Dolby Atmos"),
        )
        assertEquals("Eclipsa Audio (IAMF)", PremiumFormatFormatter.formatAudioLabel("audio/iamf"))
        assertEquals("MPEG-H 3D Audio", PremiumFormatFormatter.formatAudioLabel("audio/mpegh"))
        assertEquals("xHE-AAC", PremiumFormatFormatter.formatAudioLabel("audio/x-hx-aac"))
        assertEquals("xHE-AAC", PremiumFormatFormatter.formatAudioLabel("", audioCodec = "usac"))
        assertEquals("AAC", PremiumFormatFormatter.formatAudioLabel("audio/x-he-aac"))
        assertEquals("AAC", PremiumFormatFormatter.formatAudioLabel("audio/mpeg4-generic"))
        assertEquals("MP3", PremiumFormatFormatter.formatAudioLabel("audio/mpeg"))

        assertEquals("FLAC", PremiumFormatFormatter.formatAudioLabel("audio/flac"))
        assertEquals("ALAC", PremiumFormatFormatter.formatAudioLabel("audio/alac"))
        assertEquals("MLP", PremiumFormatFormatter.formatAudioLabel("audio/vnd.dolby.mlp"))
        assertEquals("WavPack", PremiumFormatFormatter.formatAudioLabel("audio/x-wavpack"))
        assertEquals("Monkey's Audio", PremiumFormatFormatter.formatAudioLabel("audio/x-monkeys-audio"))
        assertEquals("WMA Lossless", PremiumFormatFormatter.formatAudioLabel("audio/x-ms-wmalossless"))
        assertEquals("WMA Pro", PremiumFormatFormatter.formatAudioLabel("audio/x-ms-wmapro"))
        assertEquals("WMA", PremiumFormatFormatter.formatAudioLabel("audio/x-ms-wma"))
        assertEquals("Opus", PremiumFormatFormatter.formatAudioLabel("audio/opus"))
        assertEquals("Vorbis", PremiumFormatFormatter.formatAudioLabel("audio/vorbis"))
        assertEquals("AAC", PremiumFormatFormatter.formatAudioLabel("audio/mp4a-latm"))
        assertEquals("PCM", PremiumFormatFormatter.formatAudioLabel("audio/raw", audioCodec = "lpcm"))
    }

    @Test
    fun buildPopupBadgePillsAndImaxEnhancedDetectionWorkWithoutFalsePositives() {
        assertEquals(
            listOf("4K", "Dolby Vision", "Dolby Atmos"),
            PremiumFormatFormatter.buildPopupBadgePills(
                hdrFormat = "Dolby Vision",
                dolbyVisionProfile = 0,
                audioMime = "audio/eac3-joc",
                audioCodec = "eac3",
                audioObjectFormat = "Dolby Atmos",
                isImaxEnhanced = false,
                width = 3840,
                height = 2160,
            ),
        )

        assertEquals(
            listOf("HDR10+", "DTS:X", "IMAX Enhanced"),
            PremiumFormatFormatter.buildPopupBadgePills(
                hdrFormat = "HDR10+",
                dolbyVisionProfile = 0,
                audioMime = "audio/vnd.dts.hd",
                audioCodec = "dts",
                audioObjectFormat = "DTS:X",
                isImaxEnhanced = true,
                width = 0,
                height = 0,
            ),
        )

        assertEquals(
            listOf("Dolby Vision P10", "DTS:X P2"),
            PremiumFormatFormatter.buildPopupBadgePills(
                hdrFormat = "Dolby Vision",
                dolbyVisionProfile = 10,
                audioMime = "audio/vnd.dts.uhd",
                audioCodec = "dts-uhd",
                audioObjectFormat = "DTS:X P2",
                isImaxEnhanced = false,
                width = 0,
                height = 0,
            ),
        )

        // IMAX Enhanced detection
        assertTrue(PremiumFormatFormatter.detectImaxEnhanced(audioMime = "audio/vnd.dts.uhd"))
        assertTrue(
            PremiumFormatFormatter.detectImaxEnhanced(
                audioObjectFormat = "DTS:X",
                aspectRatio = 1.90f,
            ),
        )
        assertTrue(
            PremiumFormatFormatter.detectImaxEnhanced(
                audioObjectFormat = "DTS:X",
                editionTitle = "IMAX Enhanced",
            ),
        )
        assertFalse(
            PremiumFormatFormatter.detectImaxEnhanced(
                audioObjectFormat = "DTS:X",
                aspectRatio = 2.39f,
            ),
        )
        // Non-DTS audio must never trigger false-positive IMAX Enhanced detection
        assertFalse(
            PremiumFormatFormatter.detectImaxEnhanced(
                audioMime = "audio/eac3-joc",
                audioObjectFormat = "Dolby Atmos",
                title = "IMAX Documentary",
                aspectRatio = 1.90f,
                hasImaxMetadataFlag = true,
            ),
        )
    }

    @Test
    fun playerContractModelsPreserveDefaultsForNewWave5AFields() {
        val emptyDiag = StreamDiagnosticsSnapshot.EMPTY
        assertEquals(0, emptyDiag.audioUnderrunCount)
        assertEquals(0, emptyDiag.rebufferCount)
        assertFalse(emptyDiag.hdr10PlusPresent)
        assertEquals(0, emptyDiag.dolbyVisionProfile)
        assertEquals("", emptyDiag.audioObjectFormat)
        assertFalse(emptyDiag.isImaxEnhanced)
        assertEquals(0, emptyDiag.thermalStatus)

        val caps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc"),
            supportsDolbyVisionDisplay = true,
            passthroughAudioCodecs = setOf("ac3"),
        )
        assertFalse(caps.supportsSpatializer)
        assertFalse(caps.supportsHdr10PlusDisplay)
        assertFalse(caps.supportsVvcHardware)
        assertFalse(caps.supportsVc1Hardware)
        assertFalse(caps.supportsDvProfile10)
        assertFalse(caps.bluetoothAudioActive)
        assertEquals(listOf("h264", "hevc"), caps.directPlayVideoCodecs())

        val slot = PlayerSlotState(slotId = 0)
        assertEquals(0, slot.dolbyVisionProfile)
        assertEquals("", slot.audioObjectFormat)
        assertFalse(slot.isImaxEnhanced)
    }
}
