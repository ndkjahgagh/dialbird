package com.dialbird.app

import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexTranscodeRequest
import java.net.URLDecoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Wave5ACodecProfileTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun plexProfileExtraGatesPremiumCodecsByDeviceCapabilities() {
        val defaultUrl = URLDecoder.decode(
            PlexClient.buildTranscodeDecisionUrl(
                PlexTranscodeRequest(
                    baseUrl = "http://192.168.0.50:32400",
                    clientIdentifier = "cid",
                    sessionIdentifier = "sess",
                    ratingKey = "42",
                    directPlay = true,
                    directStream = false,
                ),
                token = "tok",
            ),
            "UTF-8",
        )
        assertTrue("ac4" in defaultUrl)
        assertTrue("mlp" in defaultUrl)
        assertTrue("wavpack" in defaultUrl)
        assertTrue("xhe-aac" in defaultUrl)

        val limitedTvCaps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc"),
            supportsDolbyVisionDisplay = true,
            passthroughAudioCodecs = setOf("ac3", "eac3"),
        )
        val limitedExtra = PlexClient.buildDirectPlayProfileExtra(
            deviceCapabilities = limitedTvCaps,
            ffmpegAudioAvailable = false,
        )
        assertTrue("videoCodec=hevc,h264&" in limitedExtra)
        assertFalse("vvc" in limitedExtra)
        assertFalse("ac4" in limitedExtra)
        assertFalse("dts-uhd" in limitedExtra)
        assertFalse("mha1" in limitedExtra)
        assertFalse("iamf" in limitedExtra)
        assertTrue("video.DOVIProfile&value=8" in limitedExtra)

        val flagshipTvCaps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc", "av1"),
            supportsDolbyVisionDisplay = true,
            passthroughAudioCodecs = setOf("ac3", "eac3", "dts-uhd", "mha1", "truehd"),
            supportsSpatializer = true,
            supportsVvcHardware = true,
            supportsVc1Hardware = true,
            supportsDvProfile10 = true,
        )
        val flagshipExtra = PlexClient.buildDirectPlayProfileExtra(
            deviceCapabilities = flagshipTvCaps,
            ffmpegAudioAvailable = true,
        )
        assertTrue("vvc" in flagshipExtra)
        assertTrue("vc1" in flagshipExtra)
        assertTrue("dts-uhd" in flagshipExtra)
        assertTrue("dtsx" in flagshipExtra)
        assertTrue("mha1" in flagshipExtra)
        assertTrue("mhm1" in flagshipExtra)
        assertTrue("iamf" in flagshipExtra)
        assertTrue("video.DOVIProfile&value=10" in flagshipExtra)

        val btCaps = flagshipTvCaps.copy(bluetoothAudioActive = true)
        val btExtra = PlexClient.buildDirectPlayProfileExtra(
            deviceCapabilities = btCaps,
            ffmpegAudioAvailable = false,
        )
        assertFalse("dts-uhd" in btExtra)
        assertFalse("mha1" in btExtra)
        assertFalse("truehd" in btExtra)

        // F-04: Bluetooth audio must suppress passthrough-only IAMF when spatializer is unavailable.
        val btIamfPassthroughCaps = flagshipTvCaps.copy(
            passthroughAudioCodecs = setOf("ac3", "eac3", "iamf"),
            supportsSpatializer = false,
            bluetoothAudioActive = true,
        )
        val btIamfPlexExtra = PlexClient.buildDirectPlayProfileExtra(
            deviceCapabilities = btIamfPassthroughCaps,
            ffmpegAudioAvailable = false,
        )
        assertFalse("iamf" in btIamfPlexExtra)

        val btIamfJellyfinPayload = JellyfinClient.buildPlaybackInfoPayload(
            userId = "u1",
            maxStreamingBitrateBps = 120_000_000,
            enableDirectPlay = true,
            deviceCapabilities = btIamfPassthroughCaps,
            ffmpegAudioAvailable = false,
        )
        val btIamfJellyfinAudio = json.parseToJsonElement(btIamfJellyfinPayload).jsonObject["DeviceProfile"]!!
            .jsonObject["DirectPlayProfiles"]!!.jsonArray.first().jsonObject["AudioCodec"]!!
            .jsonPrimitive.content.split(",").toSet()
        assertFalse("iamf" in btIamfJellyfinAudio)
    }

    @Test
    fun jellyfinProfileGatesPremiumCodecsByDeviceCapabilities() {
        val defaultPayload = JellyfinClient.buildPlaybackInfoPayload(
            userId = "u1",
            maxStreamingBitrateBps = 120_000_000,
            enableDirectPlay = true,
        )
        val defaultProfile = json.parseToJsonElement(defaultPayload).jsonObject["DeviceProfile"]!!.jsonObject
        val defaultDirect = defaultProfile["DirectPlayProfiles"]!!.jsonArray.first().jsonObject
        val defaultVideo = defaultDirect["VideoCodec"]!!.jsonPrimitive.content.split(",").toSet()
        val defaultAudio = defaultDirect["AudioCodec"]!!.jsonPrimitive.content.split(",").toSet()
        assertTrue("vvc" in defaultVideo)
        assertTrue("vc1" in defaultVideo)
        for (codec in listOf("ac4", "mlp", "wavpack", "wmapro", "wmalossless", "ape", "xhe-aac")) {
            assertTrue(codec in defaultAudio, "Expected $codec in default Jellyfin audio codecs")
        }

        val limitedCaps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc"),
            supportsDolbyVisionDisplay = false,
            passthroughAudioCodecs = setOf("ac3"),
        )
        val limitedPayload = JellyfinClient.buildPlaybackInfoPayload(
            userId = "u1",
            maxStreamingBitrateBps = 120_000_000,
            enableDirectPlay = true,
            deviceCapabilities = limitedCaps,
            ffmpegAudioAvailable = false,
        )
        val limitedDirect = json.parseToJsonElement(limitedPayload).jsonObject["DeviceProfile"]!!
            .jsonObject["DirectPlayProfiles"]!!.jsonArray.first().jsonObject
        assertEquals("h264,hevc", limitedDirect["VideoCodec"]!!.jsonPrimitive.content)
        val limitedAudio = limitedDirect["AudioCodec"]!!.jsonPrimitive.content.split(",").toSet()
        assertTrue("xhe-aac" in limitedAudio)
        assertFalse("ac4" in limitedAudio)
        assertFalse("dts-uhd" in limitedAudio)
        assertFalse("mha1" in limitedAudio)
        assertFalse("iamf" in limitedAudio)

        val flagshipCaps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc", "av1"),
            supportsDolbyVisionDisplay = true,
            passthroughAudioCodecs = setOf("ac3", "eac3", "dts-uhd", "mha1"),
            supportsSpatializer = true,
            supportsVvcHardware = true,
            supportsDvProfile10 = true,
        )
        val flagshipPayload = JellyfinClient.buildPlaybackInfoPayload(
            userId = "u1",
            maxStreamingBitrateBps = 120_000_000,
            enableDirectPlay = true,
            deviceCapabilities = flagshipCaps,
            ffmpegAudioAvailable = true,
        )
        val flagshipDirect = json.parseToJsonElement(flagshipPayload).jsonObject["DeviceProfile"]!!
            .jsonObject["DirectPlayProfiles"]!!.jsonArray.first().jsonObject
        val flagshipVideo = flagshipDirect["VideoCodec"]!!.jsonPrimitive.content.split(",").toSet()
        val flagshipAudio = flagshipDirect["AudioCodec"]!!.jsonPrimitive.content.split(",").toSet()
        assertTrue("vvc" in flagshipVideo)
        assertTrue("dts-uhd" in flagshipAudio)
        assertTrue("dtsx" in flagshipAudio)
        assertTrue("mha1" in flagshipAudio)
        assertTrue("mhm1" in flagshipAudio)
        assertTrue("iamf" in flagshipAudio)
        assertTrue("ac4" in flagshipAudio)
    }
}
