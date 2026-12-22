package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.net.MulticastScope
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Follow-up hardening of the Desktop libmpv path and its origin-bound proxy:
 * FFmpeg protocol_whitelist per target, multicast scope policy, pre-connect DNS-zone checks on redirect hops,
 * HTTPS-downgrade tracking through manifests, cross-origin header allow-list, blocked HLS URI tags, primary vs
 * sub-request failure attribution, 503 on worker saturation and D-29 display-size observation.
 */
class V343DesktopMpvProxyHardeningTest {

    // ---------------------------------------------------------------- item 1: protocol_whitelist

    @Test
    fun ffmpegProtocolWhitelistIsPerTargetAndNeverOpensLocalFilesForNetworkTargets() {
        val proxied = LibMpvPlaybackEngine.ffmpegProtocolWhitelist("http://127.0.0.1:40000/tok/fetch?s=s1&u=abc", false)
        assertEquals(listOf("http", "tcp", "crypto", "data"), proxied)
        assertEquals(listOf("udp"), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("udp://@239.1.1.1:1234", false))
        assertEquals(listOf("rtp", "udp"), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("rtp://239.1.1.1:5004", false))
        assertTrue("tcp" in LibMpvPlaybackEngine.ffmpegProtocolWhitelist("rtsp://192.168.1.50/stream", false))
        assertTrue("tls" in LibMpvPlaybackEngine.ffmpegProtocolWhitelist("rtmps://192.168.1.50/live/key", false))
        assertEquals(listOf("srt"), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("srt://192.168.1.50:9000", false))
        for (url in listOf(
            "http://127.0.0.1:40000/x", "https://cdn.example.invalid/x", "udp://239.1.1.1:1", "rtp://239.1.1.1:1",
            "rtsp://192.168.1.50/s", "rtsps://192.168.1.50/s", "rtmp://192.168.1.50/l", "rtmps://192.168.1.50/l",
            "srt://192.168.1.50:9000", "smb://192.168.1.50/share/a.ts", "concat:a|b", "subfile:x",
        )) {
            val demuxer = LibMpvPlaybackEngine.ffmpegProtocolWhitelist(url, isVerifiedLocalFile = false)
            val stream = LibMpvPlaybackEngine.ffmpegStreamProtocolWhitelist(demuxer)
            for (local in listOf("file", "concat", "subfile", "pipe", "fd")) {
                assertFalse("$local must not be reachable for $url", local in demuxer || local in stream)
            }
        }
        // Unverified scheme-less paths fail closed.
        assertEquals(emptyList<String>(), LibMpvPlaybackEngine.ffmpegProtocolWhitelist("/etc/passwd", false))

        // The dedicated local/saved-recording path keeps file access (local HLS segments) but no network transport,
        // while the SMB saved-recording range proxy (loopback http) uses the proxied set.
        val local = LibMpvPlaybackEngine.ffmpegProtocolWhitelist("C:\\Users\\me\\Videos\\Dialbird\\rec.ts", true)
        assertEquals(listOf("file", "crypto", "data"), local)
        assertEquals(proxied, LibMpvPlaybackEngine.ffmpegProtocolWhitelist("http://127.0.0.1:41000/t/p/recording.ts", false))
        // Stream level adds only loopback-proxy http/tcp (external subtitles are always proxied).
        assertEquals(listOf("file", "crypto", "data", "http", "tcp"), LibMpvPlaybackEngine.ffmpegStreamProtocolWhitelist(local))
    }

    @Test
    fun protocolWhitelistIsQuotedForMpvAndMergedWithClearKeyOptions() {
        val wl = LibMpvPlaybackEngine.protocolWhitelistLavfOption(listOf("http", "tcp", "crypto", "data"))
        assertEquals("protocol_whitelist=[http,tcp,crypto,data]", wl)
        val clearKey = LibMpvPlaybackEngine.buildClearKeyDemuxerLavfOptions(
            listOf("0123456789abcdef0123456789abcdef" to "fedcba9876543210fedcba9876543210"),
        )
        assertEquals(
            "protocol_whitelist=[http,tcp,crypto,data]," +
                "decryption_key=fedcba9876543210fedcba9876543210,cenc_decryption_key=fedcba9876543210fedcba9876543210",
            LibMpvPlaybackEngine.joinLavfOptions(wl, clearKey),
        )
        assertEquals(wl, LibMpvPlaybackEngine.joinLavfOptions("", wl, ""))
        // Before any open, both lavf layers are already restricted (fail closed).
        val sec = LibMpvPlaybackEngine.buildMpvSecurityOptions(null)
        assertEquals(wl, sec["stream-lavf-o"])
        assertEquals(wl, sec["demuxer-lavf-o"])
    }

    // ---------------------------------------------------------------- item 2(g): multicast scope

    @Test
    fun localScopeMulticastFollowsPrivateLanAndNodeLocalIsAlwaysRejected() {
        val failingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
        }
        fun allowed(url: String, lan: Boolean) = LibMpvPlaybackEngine.isAllowedNativeNetworkTarget(url, lan, failingDns)

        // Link-local control block (mDNS 224.0.0.251) and RFC 2365 local scope (SSDP 239.255.255.250).
        for (url in listOf("udp://224.0.0.251:5353", "udp://@239.255.255.250:1900", "rtp://[ff02::fb]:5004", "udp://[ff05::2]:1234")) {
            assertFalse("$url must need allowPrivateLan", allowed(url, lan = false))
            assertTrue("$url is fine with allowPrivateLan", allowed(url, lan = true))
        }
        // Interface/node-local and reserved scopes never leave the host: rejected like loopback.
        assertFalse(allowed("udp://[ff01::1]:1234", lan = true))
        assertFalse(allowed("udp://[ff00::1]:1234", lan = true))
        // Routed ISP IPTV groups (admin-scoped 239.x below 239.252, SSM 232/8, global IPv6) stay exempt.
        for (url in listOf("udp://@239.1.1.1:1234", "udp://239.35.10.1:10000", "rtp://232.1.2.3:5004", "udp://[ff0e::1]:1234", "udp://[ff38::1]:1234")) {
            assertTrue("$url is a routed group", allowed(url, lan = false))
        }

        assertEquals(MulticastScope.LOCAL_NETWORK, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(224.toByte(), 0, 0, 1)))
        assertEquals(MulticastScope.ROUTED, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(224.toByte(), 0, 1, 1)))
        assertEquals(MulticastScope.ROUTED, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(239.toByte(), 251.toByte(), 0, 1)))
        assertEquals(MulticastScope.LOCAL_NETWORK, LibMpvPlaybackEngine.classifyMulticastScope(byteArrayOf(239.toByte(), 252.toByte(), 0, 1)))
    }

    // ---------------------------------------------------------------- D-29

    @Test
    fun displaySizeAndAspectAreObservedSoMidStreamAspectChangesResizeSurfaces() {
        val observed = LibMpvPlaybackEngine.OBSERVED_MPV_PROPERTIES.toMap()
        assertEquals(LibMpvNative.MPV_FORMAT_INT64, observed["dwidth"])
        assertEquals(LibMpvNative.MPV_FORMAT_INT64, observed["dheight"])
        assertEquals(LibMpvNative.MPV_FORMAT_DOUBLE, observed["video-params/aspect"])
        for (prop in listOf("dwidth", "dheight", "video-params/aspect")) {
            assertTrue("$prop must re-sync video dimensions", prop in LibMpvPlaybackEngine.VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES)
        }
        // Same storage size, SAR switch 4:3 -> 16:9: the display size (render target ratio) follows.
        assertEquals(768 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 4f / 3f))
        assertEquals(1024 to 576, LibMpvPlaybackEngine.computeDisplayVideoSize(720, 576, 16f / 9f))
    }
}
