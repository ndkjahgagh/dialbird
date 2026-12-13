package com.dialbird.app.player

import java.io.IOException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAudioAndTransportTest {
    @Test
    fun distinguishBlockedOriginsFromTransientNetworkErrors() {
        assertTrue(IptvPlayerPool.isOriginPolicyBlock(IOException(UnknownHostException("Blocked unsafe host"))))
        assertTrue(IptvPlayerPool.isOriginPolicyBlock(IOException("Blocked cross-host/port private-LAN redirect")))
        assertFalse(IptvPlayerPool.isOriginPolicyBlock(java.net.SocketTimeoutException()))
    }

    @Test
    fun audioGetsProgressiveSniffingAndHlsKeepsItsNativeExtractor() {
        for (extension in listOf("mp3", "AAC", "ogg", "flac", "m4a", "opus")) {
            assertEquals(StreamFormat.PROGRESSIVE_GENERIC,
                IptvPlayerPool.inferFormatFromUrl("https://example.invalid/station.$extension?v=1", true))
        }
        assertEquals(StreamFormat.HLS, IptvPlayerPool.inferFormatFromUrl("https://example.invalid/live.m3u8", true))
        assertEquals(StreamFormat.PROGRESSIVE_TS, IptvPlayerPool.inferFormatFromUrl("https://example.invalid/live.ts", true))
    }
}
