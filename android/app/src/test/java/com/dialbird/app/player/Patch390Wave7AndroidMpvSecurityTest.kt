package com.dialbird.app.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.SlotPlaybackConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Patch390Wave7AndroidMpvSecurityTest {

    @Test
    fun androidMpvStreamSecurityMatchesSharedAllowlistIncludingRtspsAndRtmps() {
        assertEquals(
            SharedMpvStreamSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES,
            MpvStreamSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES,
        )
        assertTrue(MpvStreamSecurity.isAllowedPlaybackUrl("rtsps://secure.example.com:322/live"))
        assertTrue(MpvStreamSecurity.isAllowedPlaybackUrl("rtmps://ingest.example.com/app/key"))
        assertTrue(MpvStreamSecurity.requiresMpvTlsCaBundle("rtsps://secure.example.com:322/live"))
        assertTrue(MpvStreamSecurity.requiresMpvTlsCaBundle("rtmps://ingest.example.com/app/key"))
        assertFalse(MpvStreamSecurity.requiresMpvTlsCaBundle("rtsp://cam.example.com:554/live"))
        assertFalse(MpvStreamSecurity.isAllowedPlaybackUrl("edl://!new_stream;file:///etc/passwd"))
        assertFalse(MpvStreamSecurity.isAllowedPlaybackUrl("file:///etc/passwd", isVerifiedLocalFile = false))
    }

    @Test
    fun androidRuntimeMpvOptionsHardenRtspsAndRtmpsWithProtocolWhitelistAndDisableRedirects() {
        val rtspsOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(
                url = "rtsps://secure.example.com:322/live",
                userAgent = "Dialbird/3.9.0",
            ),
            config = SlotPlaybackConfig(channelId = "rtsps-1", isLive = true),
            caBundlePath = "/data/user/0/com.dialbird.app/no_backup/mpv/cacerts.pem",
        )
        assertEquals("yes", rtspsOpts["tls-verify"])
        assertEquals("no", rtspsOpts["ordered-chapters"])
        assertEquals("/data/user/0/com.dialbird.app/no_backup/mpv/cacerts.pem", rtspsOpts["tls-ca-file"])
        assertTrue(rtspsOpts["demuxer-lavf-o"].orEmpty().contains("protocol_whitelist=[rtsps,rtsp,rtp,srtp,udp,tcp,tls]"))
        assertTrue(rtspsOpts["demuxer-lavf-o"].orEmpty().contains("enable_drefs=0"))
        assertTrue(rtspsOpts["demuxer-lavf-o"].orEmpty().contains("follow_redirects=0"))
        assertTrue(rtspsOpts["stream-lavf-o"].orEmpty().contains("follow_redirects=0"))

        val rtmpsOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(
                url = "rtmps://ingest.example.com/app/key",
                userAgent = "Dialbird/3.9.0",
            ),
            config = SlotPlaybackConfig(channelId = "rtmps-1", isLive = true),
            caBundlePath = "/data/user/0/com.dialbird.app/no_backup/mpv/cacerts.pem",
        )
        assertTrue(rtmpsOpts["demuxer-lavf-o"].orEmpty().contains("protocol_whitelist=[rtmps,rtmp,tls,tcp]"))
        assertTrue(rtmpsOpts["demuxer-lavf-o"].orEmpty().contains("follow_redirects=0"))
    }
}
