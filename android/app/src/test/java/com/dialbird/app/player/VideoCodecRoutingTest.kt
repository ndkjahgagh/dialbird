package com.dialbird.app.player

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@UnstableApi
class VideoCodecRoutingTest {
    private fun route(mime: String, codecs: String, vc1: Boolean = false): String? {
        val caps = DeviceCapabilitySnapshot(
            videoCodecs = setOf("h264", "hevc"),
            supportsDolbyVisionDisplay = false,
            passthroughAudioCodecs = emptySet(),
            supportsVvcHardware = false,
            supportsVc1Hardware = vc1,
            supportsDvProfile10 = false,
        )
        val format = Format.Builder().setSampleMimeType(mime).setCodecs(codecs).build()
        return IptvPlayerPool.shouldRouteFormatToLibMpv(format = format, capabilities = caps)
    }

    @Test fun ordinaryAvcStaysOnMedia3() {
        assertNull(route(MimeTypes.VIDEO_H264, "avc1.640028"))
        assertNull(route(MimeTypes.VIDEO_H264, "mp4a.40.2, AVC1.640028"))
    }

    @Test fun ordinaryHevcStaysOnMedia3() {
        assertNull(route(MimeTypes.VIDEO_H265, "hvc1.1.6.L93.B0"))
    }

    @Test fun genuineVc1StillFallsBackByMimeOrToken() {
        val reason = "VC-1 hardware decoder unavailable"
        assertEquals(reason, route("video/wvc1", ""))
        assertEquals(reason, route("video/unknown", "mp4a.40.2, WVC1.1"))
        assertEquals(reason, route("video/unknown", "vc1"))
    }

    @Test fun hardwareCapableDeviceKeepsBothFormats() {
        assertNull(route(MimeTypes.VIDEO_H264, "avc1.640028", vc1 = true))
        assertNull(route("video/vc1", "vc1", vc1 = true))
    }
}
