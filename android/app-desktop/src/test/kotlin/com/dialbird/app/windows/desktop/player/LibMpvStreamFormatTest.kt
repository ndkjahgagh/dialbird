package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.SharedMpvOptions
import com.dialbird.app.player.StreamFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class LibMpvStreamFormatTest {
    @Test
    fun guessStreamFormatInspectsPathOnlyAndIgnoresQueryOrFragment() {
        assertEquals(
            StreamFormat.PROGRESSIVE_GENERIC,
            SharedMpvOptions.guessStreamFormat("https://cdn.example.com/proxy?next=stream.m3u8", isLive = true),
        )
        assertEquals(
            StreamFormat.PROGRESSIVE_GENERIC,
            SharedMpvOptions.guessStreamFormat("https://cdn.example.com/watch?file=clip.ts#part.mpd", isLive = false),
        )
        assertEquals(
            StreamFormat.HLS,
            SharedMpvOptions.guessStreamFormat("https://cdn.example.com/live/u/p/123.m3u8?token=abc#seg", isLive = true),
        )
        assertEquals(
            StreamFormat.DASH,
            SharedMpvOptions.guessStreamFormat("https://cdn.example.com/video/manifest.mpd?auth=1", isLive = false),
        )
        assertEquals(
            StreamFormat.PROGRESSIVE_TS,
            SharedMpvOptions.guessStreamFormat("https://cdn.example.com/channel/77.ts?sig=xyz", isLive = true),
        )
    }

    @Test
    fun guessStreamFormatClassifiesExtensionlessLiveProxyAndLivePathsAsProgressiveTs() {
        assertEquals(
            StreamFormat.PROGRESSIVE_TS,
            SharedMpvOptions.guessStreamFormat("http://dsp.example.com/proxy/ts/stream/11111111-2222-3333-4444-555555555555?token=abc", isLive = true),
        )
        assertEquals(
            StreamFormat.PROGRESSIVE_TS,
            SharedMpvOptions.guessStreamFormat("https://iptv.example.com/live/user/pass/42", isLive = true),
        )
        assertEquals(
            StreamFormat.PROGRESSIVE_GENERIC,
            SharedMpvOptions.guessStreamFormat("https://iptv.example.com/live/user/pass/42", isLive = false),
        )
        assertEquals(
            StreamFormat.PROGRESSIVE_GENERIC,
            SharedMpvOptions.guessStreamFormat("https://iptv.example.com/live/user/pass/42.mp4", isLive = true),
        )
    }
}
