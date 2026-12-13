package com.dialbird.app.player

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackOutputTest {
    @Test
    fun observedSinkOnlyAndNoInventedLayoutFromCarrier() {
        val input = StreamDiagnosticsSnapshot.EMPTY.copy(audioMime = "audio/truehd", audioChannels = 8,
            decoderMode = "IEC61937 Passthrough")
        assertNull(input.audioOutput)
        assertNull(AudioOutput.mpv("auto", 8, 192000))
        val pcm = AudioOutput.mpv("float", 2, 48000)
        assertEquals("PCM 2ch 48000Hz", pcm?.label)
        assertEquals("IEC61937", AudioOutput.mpv("spdif-truehd", 8, 192000)?.label)
        assertEquals(listOf("Dolby TrueHD"), PremiumFormatFormatter.buildPopupBadgePills("SDR", audioMime = input.audioMime))
        assertEquals(listOf("HDR10", "Dolby TrueHD → PCM 2ch 48000Hz"),
            PremiumFormatFormatter.buildPopupBadgePills("HDR10", audioMime = input.audioMime, audioOutput = pcm))
    }

    @Test
    fun radioRequiresContinuousSelectedAudioWithoutAnyVideo() {
        val progress = RadioProgress()
        assertFalse(progress.sample(10, "1", true, 1.0))
        assertFalse(progress.sample(10, "1", true, 1.0))
        assertFalse(progress.sample(11, "1", true, 2.0))
        assertFalse(progress.sample(11, "2", true, 3.0))
        assertFalse(progress.sample(11, "2", false, 4.0))
        assertFalse(progress.sample(11, "2", true, 5.0))
        assertTrue(progress.sample(11, "2", true, 6.0))
        assertFalse(progress.sample(11, "2", true, null))
        assertFalse(progress.sample(11, "2", true, 7.0))
        fun audioOnly(list: String) = MpvTrackList.audioOnly(MpvTrackList.read { list }!!)
        assertTrue(audioOnly("""[{"type":"audio","selected":true},{"type":"video","albumart":true}]"""))
        assertFalse(audioOnly("""[{"type":"audio","selected":true},{"type":"video","selected":false}]"""))
        assertFalse(audioOnly("""[{"type":"audio","selected":false}]"""))
    }
}
