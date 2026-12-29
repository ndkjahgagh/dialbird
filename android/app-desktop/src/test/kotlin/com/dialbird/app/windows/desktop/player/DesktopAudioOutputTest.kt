package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.PlayerEngineConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopAudioOutputTest {
    @Test
    fun multiViewAlwaysClearsBitstreamAndExclusiveFlagsEvenAfterAnExclusiveFallback() {
        val config = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
            plexAudioPassthroughCodecs = setOf(PlexAudioPassthroughCodec.AC3),
        )
        for (step in 0..3) {
            val matrix = MpvAudioMatrix.effectiveAudioMatrixConfig(config, activeStep = step, isMultiView = true)
            val options = MpvAudioMatrix.buildDesktopAudioOptions(matrix)
            assertEquals("no", options["audio-exclusive"])
            assertEquals("", options["audio-spdif"])
        }
        val restored = MpvAudioMatrix.buildDesktopAudioOptions(MpvAudioMatrix.effectiveAudioMatrixConfig(config, 0))
        assertEquals("yes", restored["audio-exclusive"])
        assertEquals("ac3", restored["audio-spdif"])
    }

    @Test
    fun overlappingDeviceNotificationsShareOneReloadAndNeverSuppressANewOpen() {
        val gate = AudioDeviceReloadGate()
        assertTrue(gate.claim(generation = 1, nowMs = 1_000))
        assertFalse(gate.claim(generation = 1, nowMs = 1_010))
        assertTrue(gate.claim(generation = 2, nowMs = 1_015))
        assertFalse(gate.claim(generation = 2, nowMs = 1_050))
        assertTrue(gate.claim(generation = 2, nowMs = 2_000))
    }
}
