package com.dialbird.app

import android.media.AudioFormat
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.ui.clampSavedRecordingSeekPositionMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Patch390AndroidUiTests {

    private val allPassthroughCodecs = setOf(
        PlexAudioPassthroughCodec.AC3,
        PlexAudioPassthroughCodec.EAC3,
        PlexAudioPassthroughCodec.EAC3_JOC,
        PlexAudioPassthroughCodec.DTS,
        PlexAudioPassthroughCodec.DTS_HD,
        PlexAudioPassthroughCodec.TRUEHD,
    )

    @Test
    fun andBug1Api28LegacyProbeEnablesRawBitstreamAndIecCarrierPassthrough() {
        val configured = listOf(
            AudioFormat.ENCODING_AC3,
            AudioFormat.ENCODING_E_AC3,
            AudioFormat.ENCODING_DTS,
            AudioFormat.ENCODING_DOLBY_TRUEHD,
        )

        // Fire TV Cube (API 28): AC3/EAC3/DTS supported directly without IEC61937 8ch carrier.
        val rawOnly = MpvOptionsBuilder.probeLegacyDirectAudioCapabilities(
            configuredEncodings = configured,
            supportsEncoding = { enc -> enc == AudioFormat.ENCODING_AC3 || enc == AudioFormat.ENCODING_E_AC3 },
            maxChannelCount = 6,
            iec192k8chMinBufferBytes = { -2 },
        )
        assertFalse(rawOnly.bluetoothAudioActive)
        assertFalse(rawOnly.supportsIec192k8ch)
        assertTrue(rawOnly.supportsRawDirectBitstream)

        val hdmiCfg = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
            plexAudioPassthroughCodecs = allPassthroughCodecs,
            forceTrueHdPassthrough = false,
        )
        val rawStage = AndroidMpvPlaybackEngine.selectInitialAudioPassthroughStage(
            config = hdmiCfg,
            bluetoothAudioActive = rawOnly.bluetoothAudioActive,
            supportsIec192k8ch = rawOnly.supportsIec192k8ch,
            supportsRawDirectBitstream = rawOnly.supportsRawDirectBitstream,
        )
        assertEquals(AndroidMpvPlaybackEngine.AudioPassthroughStage.RAW_DIRECT_FORMAT, rawStage)
        val rawOpts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(url = "https://stream.example.com/movie.mkv", userAgent = "Dialbird/3.9.0"),
            config = SlotPlaybackConfig(channelId = "firetv-api28", engineConfig = hdmiCfg),
            audioAttemptStage = rawStage,
            bluetoothAudioActive = false,
        )
        assertTrue("Fire TV API 28 raw direct stage must populate audio-spdif", rawOpts["audio-spdif"].orEmpty().contains("ac3"))

        // API 28 AVR with IEC61937 + 8ch + positive minBufferSize -> IEC_CARRIER_8CH_192K.
        val iec8ch = MpvOptionsBuilder.probeLegacyDirectAudioCapabilities(
            configuredEncodings = configured,
            supportsEncoding = { enc -> enc == AudioFormat.ENCODING_IEC61937 || enc == AudioFormat.ENCODING_DOLBY_TRUEHD },
            maxChannelCount = 8,
            iec192k8chMinBufferBytes = { 65_536 },
        )
        assertTrue(iec8ch.supportsIec192k8ch)
        assertTrue(iec8ch.supportsRawDirectBitstream)
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            AndroidMpvPlaybackEngine.selectInitialAudioPassthroughStage(
                config = hdmiCfg,
                bluetoothAudioActive = false,
                supportsIec192k8ch = iec8ch.supportsIec192k8ch,
                supportsRawDirectBitstream = iec8ch.supportsRawDirectBitstream,
            ),
        )

        // PCM-only TV / DEFAULT_AUDIO_CAPABILITIES -> falls back cleanly to LPCM_7_1_FALLBACK.
        val pcmOnly = MpvOptionsBuilder.probeLegacyDirectAudioCapabilities(
            configuredEncodings = configured,
            supportsEncoding = { false },
            maxChannelCount = 2,
            iec192k8chMinBufferBytes = { -2 },
        )
        assertFalse(pcmOnly.supportsIec192k8ch)
        assertFalse(pcmOnly.supportsRawDirectBitstream)
        assertEquals(
            AndroidMpvPlaybackEngine.AudioPassthroughStage.LPCM_7_1_FALLBACK,
            AndroidMpvPlaybackEngine.selectInitialAudioPassthroughStage(
                config = hdmiCfg,
                bluetoothAudioActive = false,
                supportsIec192k8ch = pcmOnly.supportsIec192k8ch,
                supportsRawDirectBitstream = pcmOnly.supportsRawDirectBitstream,
            ),
        )
    }

    @Test
    fun andBug2LiveSwitchToHdmiPassthroughTriggersReprobeAndDelta() {
        val pcmCfg = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.SOFTWARE_PCM,
            plexAudioPassthroughCodecs = allPassthroughCodecs,
        )
        val hdmiCfg = pcmCfg.copy(audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH)
        val stereoHdmiCfg = hdmiCfg.copy(stereoDownmix = true)
        val staleEmptyProbe = AndroidMpvPlaybackEngine.DirectAudioProbeResult(
            bluetoothAudioActive = false,
            supportsIec192k8ch = false,
            supportsRawDirectBitstream = false,
        )
        val btProbe = AndroidMpvPlaybackEngine.DirectAudioProbeResult(
            bluetoothAudioActive = true,
            supportsIec192k8ch = false,
            supportsRawDirectBitstream = false,
        )

        // Transition SOFTWARE_PCM -> HDMI_PASSTHROUGH flags audioRoutingChanged and requires re-probe.
        val pcmToHdmiDelta = AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(pcmCfg, hdmiCfg)
        assertTrue(pcmToHdmiDelta.audioRoutingChanged)
        assertTrue(
            AndroidMpvPlaybackEngine.shouldReprobeAudioCapabilitiesOnLiveRoutingChange(
                config = hdmiCfg,
                currentProbe = staleEmptyProbe,
                currentBluetoothActive = false,
            ),
        )

        // Transition stereoDownmix=true -> stereoDownmix=false under HDMI_PASSTHROUGH also requires re-probe.
        val stereoToHdmiDelta = AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(stereoHdmiCfg, hdmiCfg)
        assertTrue(stereoToHdmiDelta.audioRoutingChanged)
        assertTrue(
            AndroidMpvPlaybackEngine.shouldReprobeAudioCapabilitiesOnLiveRoutingChange(
                config = hdmiCfg,
                currentProbe = staleEmptyProbe,
                currentBluetoothActive = false,
            ),
        )

        // Previously Bluetooth-active slot always re-probes so disconnecting BT clears the guard.
        assertTrue(
            AndroidMpvPlaybackEngine.shouldReprobeAudioCapabilitiesOnLiveRoutingChange(
                config = pcmCfg,
                currentProbe = btProbe,
                currentBluetoothActive = true,
            ),
        )

        // Switching HDMI -> SOFTWARE_PCM when BT was never active does not need an I/O re-probe.
        assertFalse(
            AndroidMpvPlaybackEngine.shouldReprobeAudioCapabilitiesOnLiveRoutingChange(
                config = pcmCfg,
                currentProbe = staleEmptyProbe,
                currentBluetoothActive = false,
            ),
        )
    }

    @Test
    fun cr1SharedPlaybackConstantsAndPictureAdjustmentsApplyCleanly() {
        val smbUrl = "http://127.0.0.1:43210/media.mkv"
        val fallbackUrl = "https://plex.example.com/library/parts/1/file.mkv?X-Plex-Token=secret"
        val resolved = ResolvedPlaybackRequest(
            url = smbUrl,
            userAgent = "Dialbird/3.9.0",
            headers = mapOf(
                PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER to fallbackUrl,
                "X-Custom-Header" to "ok",
            ),
        )
        val subValidation = MpvOptionsBuilder.resolveSubtitleValidationRequest(resolved, resolved)
        assertEquals(fallbackUrl, subValidation.url)
        assertFalse(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER in subValidation.headers)
        assertEquals("ok", subValidation.headers["X-Custom-Header"])

        val opts = AndroidMpvPlaybackEngine.buildRuntimeMpvOptions(
            request = resolved,
            config = SlotPlaybackConfig(channelId = "plex-smb", isLive = false),
            pictureControls = PictureAdjustments(
                contrast = 150,
                brightness = -150,
                saturation = 20,
                gamma = -10,
                sharpen = 5f,
            ),
        )
        assertFalse(opts["http-header-fields"].orEmpty().contains(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER))
        assertEquals("100", opts["contrast"])
        assertEquals("-100", opts["brightness"])
        assertEquals("20", opts["saturation"])
        assertEquals("-10", opts["gamma"])
        assertEquals("2.00", opts["sharpen"])
    }

    @Test
    fun rd18SavedRecordingSeekClampPreservesSub1sSeeksAndProtectsLastPartEof() {
        // Sub-1s clip on last part must preserve valid seeks rather than collapsing to 0ms.
        assertEquals(500L, clampSavedRecordingSeekPositionMs(requestedPositionMs = 500L, partDurationMs = 800L, isLastPart = true))
        assertEquals(799L, clampSavedRecordingSeekPositionMs(requestedPositionMs = 900L, partDurationMs = 800L, isLastPart = true))
        // Multi-second last part retains 1s EOF guard.
        assertEquals(9_000L, clampSavedRecordingSeekPositionMs(requestedPositionMs = 9_800L, partDurationMs = 10_000L, isLastPart = true))
        // Non-last part clamps safely inside the part (partDurationMs - 1L) without crossing EOF.
        assertEquals(9_800L, clampSavedRecordingSeekPositionMs(requestedPositionMs = 9_800L, partDurationMs = 10_000L, isLastPart = false))
        assertEquals(9_999L, clampSavedRecordingSeekPositionMs(requestedPositionMs = 12_000L, partDurationMs = 10_000L, isLastPart = false))
        // Negative / unknown duration handling.
        assertEquals(0L, clampSavedRecordingSeekPositionMs(requestedPositionMs = -250L, partDurationMs = 10_000L, isLastPart = true))
        assertEquals(4_200L, clampSavedRecordingSeekPositionMs(requestedPositionMs = 4_200L, partDurationMs = 0L, isLastPart = true))
    }
}
