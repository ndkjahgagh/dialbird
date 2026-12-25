package com.dialbird.app.player

import com.dialbird.app.player.api.ExternalSubtitleConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Patch390PlayerApiTests {

    @Test
    fun mpvTrackListParseHandlesAudioSubtitlesSidecarsAndSelectedMeta() {
        val raw = """
            [
              {"type":"video","id":1,"albumart":false,"selected":true},
              {
                "type":"audio",
                "id":2,
                "selected":"yes",
                "default":"1",
                "lang":"fre",
                "title":"TrueHD Atmos",
                "codec":"truehd",
                "decoder-desc":"truehd",
                "demux-channel-count":8,
                "ff-index":1
              },
              {
                "type":"audio",
                "id":3,
                "selected":false,
                "lang":"und",
                "title":"",
                "codec":"",
                "demux-channel-count":2
              },
              {
                "type":"sub",
                "id":4,
                "selected":false,
                "lang":"eng",
                "title":"English (SDH)",
                "codec":"subrip",
                "forced":false,
                "hearing-impaired":false,
                "external":false,
                "ff-index":3
              },
              {
                "type":"sub",
                "id":5,
                "selected":"true",
                "lang":"ger",
                "title":"German Forced",
                "codec":"srt",
                "forced":false,
                "hearing-impaired":false,
                "external":"yes",
                "ff-index":4
              },
              {"type":"audio"},
              "malformed-entry"
            ]
        """.trimIndent()
        val tracks = Json.parseToJsonElement(raw) as JsonArray
        val sidecars = listOf(
            ExternalSubtitleConfig(
                url = "https://example.invalid/german.srt",
                mimeType = "application/x-subrip",
                language = "de",
                label = "German Forced",
                isForced = true,
                isHearingImpaired = false,
                streamId = 77L,
            ),
        )

        val parsed = MpvTrackList.parse(
            tracks = tracks,
            activeSubtitles = sidecars,
            fallbackLabel = { type, id, ord -> "${type.name}-$ord-#$id" },
        )

        assertFalse(parsed.audioOnly)
        assertEquals(2, parsed.audioTracks.size)
        val firstAudio = parsed.audioTracks[0]
        assertEquals("2", firstAudio.trackId)
        assertTrue(firstAudio.isSelected)
        assertTrue(firstAudio.isDefault)
        assertEquals("TrueHD Atmos · French · TRUEHD", firstAudio.label)
        assertEquals("fre", firstAudio.language)
        assertEquals(8, firstAudio.channelCount)
        assertEquals(1, firstAudio.streamIndex)
        assertEquals(MpvTrackList.TRACK_TYPE_AUDIO, firstAudio.trackType)

        assertEquals("truehd", parsed.selectedAudio.codec)
        assertEquals("TrueHD Atmos", parsed.selectedAudio.title)
        assertEquals("truehd", parsed.selectedAudio.decoderDesc)
        assertEquals("fre", parsed.selectedAudio.language)

        val secondAudio = parsed.audioTracks[1]
        assertEquals("AUDIO-2-#3", secondAudio.label)
        assertFalse(secondAudio.isSelected)

        assertEquals(2, parsed.subtitleTracks.size)
        val sdhSub = parsed.subtitleTracks[0]
        assertEquals("4", sdhSub.trackId)
        assertTrue(sdhSub.isHearingImpaired)
        assertFalse(sdhSub.isForced)
        assertNull(sdhSub.externalStreamId)
        assertEquals(MpvTrackList.TRACK_TYPE_TEXT, sdhSub.trackType)

        val extSub = parsed.subtitleTracks[1]
        assertEquals("5", extSub.trackId)
        assertTrue(extSub.isSelected)
        assertTrue(extSub.isExternal)
        assertTrue(extSub.isForced)
        assertEquals(77L, extSub.externalStreamId)
        assertEquals("German Forced · German · SRT", extSub.label)
    }

    @Test
    fun mpvTrackListAudioOnlyAndLanguageHelpers() {
        val albumArtOnly = Json.parseToJsonElement(
            """
            [
              {"type":"video","id":1,"albumart":true,"selected":true},
              {"type":"audio","id":2,"selected":"yes","lang":"jpn"}
            ]
            """.trimIndent(),
        ) as JsonArray
        val parsed = MpvTrackList.parse(albumArtOnly)
        assertTrue(parsed.audioOnly)
        assertEquals("Japanese", parsed.audioTracks.single().label)

        assertEquals("fr", MpvTrackList.normalizeLanguageCode("FRE"))
        assertEquals("de", MpvTrackList.normalizeLanguageCode("ger"))
        assertEquals("", MpvTrackList.normalizeLanguageCode("und"))
        assertEquals("", MpvTrackList.normalizeLanguageCode("unk"))
        assertEquals("pt-br", MpvTrackList.normalizeLanguageCode("pt-BR"))
        assertEquals("Japanese", MpvTrackList.defaultLanguageLabel("jpn"))
        assertEquals("Portuguese", MpvTrackList.defaultLanguageLabel("pt-BR"))
        assertEquals("", MpvTrackList.defaultLanguageLabel("und"))
    }

    @Test
    fun pictureAdjustmentsClampedAndPlaybackConstants() {
        val outOfBounds = PictureAdjustments(
            contrast = 150,
            brightness = -200,
            saturation = 45,
            gamma = -101,
            hue = 101,
            sharpen = 5f,
        )
        assertEquals(
            PictureAdjustments(
                contrast = PictureAdjustments.MAX_ADJUSTMENT,
                brightness = PictureAdjustments.MIN_ADJUSTMENT,
                saturation = 45,
                gamma = PictureAdjustments.MIN_ADJUSTMENT,
                hue = PictureAdjustments.MAX_ADJUSTMENT,
                sharpen = PictureAdjustments.MAX_SHARPEN,
            ),
            outOfBounds.clamped(),
        )
        assertEquals(0f, PictureAdjustments(sharpen = Float.NaN).clamped().sharpen)
        assertTrue(PictureAdjustments.DEFAULT.isDefault)
        assertEquals("X-Dialbird-Smb-Fallback-Url", PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER)
    }
}
