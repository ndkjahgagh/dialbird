package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

/**
 * Review follow-up (D-13): native rtsp/rtmp/rtp/udp/srt hand-offs pass the same SSRF gate as in-app playback, and
 * header names/values can never break the Windows command line built for mpv/VLC.
 */
class V343DesktopExternalPlayerHardeningTest {

    private fun dns(vararg ips: String): (String) -> Array<InetAddress> =
        { _ -> ips.map { InetAddress.getByName(it) }.toTypedArray() }

    private fun req(url: String, allowPrivateLan: Boolean = true) =
        ResolvedPlaybackRequest(url = url, userAgent = "", allowPrivateLan = allowPrivateLan)

    @Test
    fun nativeStreamUrlsAreCheckedAgainstBlockedPrivateAndMulticastRules() {
        val v = DesktopExternalPlayer::validateDestination
        // Public unicast hosts and routed multicast groups are handed off.
        assertNull(v(req("rtsp://cam.example.invalid:554/live"), dns("203.0.113.10")))
        assertNull(v(req("rtmp://user:pass@ingest.example.invalid/app/key", allowPrivateLan = false), dns("203.0.113.10")))
        assertNull(v(req("udp://@239.0.0.1:1234", allowPrivateLan = false), dns()))
        assertNull(v(req("rtp://[ff0e::1]:5004", allowPrivateLan = false), dns()))

        // Blocked/special destinations: loopback, link-local metadata, unspecified.
        for (url in listOf("rtsp://127.0.0.1/live", "srt://169.254.169.254:9000", "rtmp://0.0.0.0/app", "rtsp://[::1]/x")) {
            assertEquals(url, DesktopExternalPlayer.Block.BLOCKED_DESTINATION, v(req(url), dns()))
        }
        // A hostname resolving to metadata/loopback is blocked too (DNS-rebinding style).
        assertEquals(
            DesktopExternalPlayer.Block.BLOCKED_DESTINATION,
            v(req("rtsp://cam.example.invalid/live"), dns("169.254.169.254")),
        )

        // Private LAN follows allowPrivateLan, for literals and resolved names.
        assertNull(v(req("rtsp://192.168.1.50:554/live"), dns("192.168.1.50")))
        assertEquals(
            DesktopExternalPlayer.Block.BLOCKED_DESTINATION,
            v(req("rtsp://192.168.1.50:554/live", allowPrivateLan = false), dns("192.168.1.50")),
        )
        assertEquals(
            DesktopExternalPlayer.Block.BLOCKED_DESTINATION,
            v(req("srt://tuner.example.invalid:9000", allowPrivateLan = false), dns("192.168.1.50")),
        )

        // Multicast scopes: local-network groups need allowPrivateLan, node-local groups are never allowed.
        assertNull(v(req("udp://@239.255.0.1:1234"), dns()))
        assertEquals(DesktopExternalPlayer.Block.BLOCKED_DESTINATION, v(req("udp://@239.255.0.1:1234", allowPrivateLan = false), dns()))
        assertEquals(DesktopExternalPlayer.Block.BLOCKED_DESTINATION, v(req("udp://[ff01::1]:1234"), dns()))
        // Multicast only for udp/rtp: rtsp to a multicast literal goes through the unicast policy and is blocked.
        assertEquals(DesktopExternalPlayer.Block.BLOCKED_DESTINATION, v(req("rtsp://239.0.0.1/live"), dns()))

        // Malformed native URLs.
        for (url in listOf("rtsp://", "udp:239.0.0.1:1234", "rtsp://cam.example.invalid\\live", "rtsp://cam.example.invalid/\u007F", "rtsp://h:99999/x")) {
            assertTrue(url, v(req(url), dns("203.0.113.10")) != null)
        }
        // Schemes the in-app engine does not play are not forwarded either.
        assertEquals(DesktopExternalPlayer.Block.INVALID_STREAM, v(req("mms://media.example.invalid/live"), dns("203.0.113.10")))
    }

    @Test
    fun headerKeysAndValuesCannotBreakWindowsQuoting() {
        val request = ResolvedPlaybackRequest(
            url = "https://cdn.example.invalid/live/101.ts",
            userAgent = "Agent \"X\"\u007F\\",
            headers = linkedMapOf(
                "X-Good" to "v1",
                "X-Quote\"Key" to "v",
                "X-Del\u007FKey" to "v",
                "X-Slash\\" to "v",
                "X Space" to "v",
                "X-Tab\tKey" to "v",
                "X-Ünicode" to "v",
                "(X-Paren)" to "v",
                "X-Value" to "a\"b\u0001c\u007Fd \\\\",
                "X-Only-Controls" to "\u0001\u007F",
                "Referer" to "https://portal.example.invalid/ \\",
            ),
        )
        val mpv = DesktopExternalPlayer.buildCommand(
            DesktopExternalPlayer.Player(DesktopExternalPlayer.Kind.MPV, File("mpv.exe")),
            request,
            "Title\\",
        )
        val headerArgs = mpv.filter { it.startsWith("--http-header-fields-append=") }
        assertEquals(
            listOf("--http-header-fields-append=X-Good: v1", "--http-header-fields-append=X-Value: abcd"),
            headerArgs,
        )
        assertTrue(mpv.contains("--user-agent=Agent X"))
        assertTrue(mpv.contains("--referrer=https://portal.example.invalid/"))
        assertTrue(mpv.contains("--force-media-title=Title"))
        for (arg in mpv.dropLast(1)) {
            assertFalse(arg, arg.any { it == '"' || it.code < 0x20 || it.code == 0x7F })
            assertFalse(arg, arg.endsWith("\\"))
        }

        assertTrue(DesktopExternalPlayer.isHeaderToken("X-Custom_1.!#$%&'*+^`|~"))
        for (bad in listOf("", "X Y", "X:Y", "X\"Y", "X\\", "X\u007F", "X\tY", "Ü", "(X)", "X/Y", "X=Y", "{X}")) {
            assertFalse(bad, DesktopExternalPlayer.isHeaderToken(bad))
        }
    }
}
