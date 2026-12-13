package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine.Companion.DesktopDrmPlan
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v3.4.3 Desktop playback-core regressions:
 * - D-08 multicast udp/rtp and credentialed rtsp/rtmp/srt targets pass the openInternal network gate;
 * - D-25 libmpv load/init failures become a slot error instead of escaping open();
 * - D-26 static ClearKey maps to FFmpeg CENC options, Widevine/license-server DRM is reported as unsupported;
 * - D-27 paused-for-cache edges drive BUFFERING/READY status transitions.
 */
class V343DesktopPlaybackCoreTest {

    private class OpenOutcome(val events: List<SlotErrorEvent>, val slot: PlayerSlotState?)

    /**
     * Drives the real [LibMpvPlaybackEngine] `open()` -> `openInternal` path with libmpv initialization forced to
     * fail, so a URL that clears every network/DRM gate deterministically ends in an `isEngineUnavailable` error
     * (no native player, no network I/O), while a URL rejected by a gate ends in that gate's error.
     */
    private fun openWithFailingNativeInit(
        request: ResolvedPlaybackRequest,
        initFailure: () -> Throwable = { UnsatisfiedLinkError("test: libmpv-2.dll unavailable") },
    ): OpenOutcome = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-playback-core-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths)
        engine.nativeInitHookForTest = { throw initFailure() }
        val events = CopyOnWriteArrayList<SlotErrorEvent>()
        engine.addListener(
            object : PlaybackEngineListener {
                override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                    events.add(event)
                }
            },
        )
        try {
            val slot = engine.acquireSlot(0)
            slot.open(request, SlotPlaybackConfig(channelId = "v343-test", isLive = true, playWhenReady = true))
            withTimeout(5_000L) {
                while (events.isEmpty()) yield()
            }
            OpenOutcome(events.toList(), engine.slots.value[0])
        } finally {
            engine.releaseAll()
            tempDir.deleteRecursively()
        }
    }

    private fun assertPassesNetworkGate(url: String, allowPrivateLan: Boolean) {
        val outcome = openWithFailingNativeInit(
            ResolvedPlaybackRequest(url = url, userAgent = "DialbirdDesktopTest/3.4.3", allowPrivateLan = allowPrivateLan),
        )
        val event = outcome.events.first()
        assertFalse(
            "openInternal must not block $url: ${event.localizedMessage}",
            event.localizedMessage.orEmpty().contains("Blocked"),
        )
        assertTrue("expected the open to reach libmpv init for $url: $event", event.isEngineUnavailable)
    }

    private fun assertBlockedByNetworkGate(url: String, allowPrivateLan: Boolean) {
        val outcome = openWithFailingNativeInit(
            ResolvedPlaybackRequest(url = url, userAgent = "DialbirdDesktopTest/3.4.3", allowPrivateLan = allowPrivateLan),
        )
        val event = outcome.events.first()
        assertEquals("Blocked network playback target.", event.localizedMessage)
        assertFalse(event.isEngineUnavailable)
    }

    // ---------------------------------------------------------------- D-08

    @Test
    fun openInternalAllowsMulticastUdpRtpAndCredentialedLanRtsp() {
        assertPassesNetworkGate("udp://239.0.0.1:5000", allowPrivateLan = false)
        assertPassesNetworkGate("udp://@239.1.1.1:1234", allowPrivateLan = false)
        assertPassesNetworkGate("rtp://239.2.2.2:5004", allowPrivateLan = false)
        assertPassesNetworkGate("udp://[ff0e::1]:1234", allowPrivateLan = false)
        assertPassesNetworkGate("rtsp://user:pass@192.168.1.50:554/stream", allowPrivateLan = true)
        assertPassesNetworkGate("rtmp://user:pass@192.168.1.50/live/key", allowPrivateLan = true)
    }

    @Test
    fun openInternalStillBlocksUnsafeNativeTargets() {
        // Credentials no longer bypass the host policy: private LAN stays blocked when LAN playback is disabled.
        assertBlockedByNetworkGate("rtsp://user:pass@192.168.1.50/stream", allowPrivateLan = false)
        assertBlockedByNetworkGate("udp://127.0.0.1:5000", allowPrivateLan = true)
        assertBlockedByNetworkGate("rtsp://169.254.169.254/latest", allowPrivateLan = true)
        // A multicast literal is only exempt for udp/rtp, never for rtsp/rtmp/srt.
        assertBlockedByNetworkGate("rtsp://239.0.0.1/stream", allowPrivateLan = true)
    }

    @Test
    fun nativeTargetGateStripsUserinfoAndOnlyExemptsUdpRtpMulticast() {
        val failingDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
        }
        val lanDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
        }
        // Multicast udp/rtp: no DNS lookup is needed (failing resolver still allows).
        assertTrue(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("udp://239.0.0.1:5000", false, failingDns))
        assertTrue(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("udp://@239.1.1.1:1234", false, failingDns))
        assertTrue(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("rtp://@232.1.2.3:5004", false, failingDns))
        // Local-scope groups (239.255/16 is the RFC 2365 IPv4 Local Scope) follow the private-LAN switch.
        assertTrue(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("rtp://@239.255.0.1:5004", true, failingDns))
        // Credentialed hosts are validated on the host part.
        assertTrue(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("rtsp://user:p%40ss@cam.lan:8554/live", true, lanDns))
        assertTrue(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("srt://user:pass@192.168.1.50:9000", true, lanDns))
        assertFalse(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("rtsp://user:pass@cam.lan/live", false, lanDns))
        assertFalse(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("rtsp://user:pass@example.invalid/live", true, failingDns))
        // Malformed / missing hosts and bad ports.
        assertFalse(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("udp://@:1234", false, failingDns))
        assertFalse(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("udp://239.0.0.1:99999", false, failingDns))
        assertFalse(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("http://239.0.0.1/", false, failingDns))
        assertFalse(LibMpvPlaybackEngine.isAllowedNativeNetworkTarget("udp://224.0.0.1\\x:5000", false, failingDns))
    }

    // ---------------------------------------------------------------- D-25

    @Test
    fun libmpvLoadFailureBecomesEngineUnavailableSlotErrorInsteadOfThrowing() {
        val outcome = openWithFailingNativeInit(
            ResolvedPlaybackRequest(url = "rtsp://192.168.1.50/stream", userAgent = "DialbirdDesktopTest/3.4.3", allowPrivateLan = true),
        )
        val event = outcome.events.single()
        assertTrue(event.isEngineUnavailable)
        assertTrue("a library load failure raises the persistent engine status", event.isEngineLibraryUnavailable)
        assertFalse(event.isDrmUnsupported)
        assertTrue(event.localizedMessage.orEmpty().startsWith("Video engine (libmpv) failed to start"))
        assertEquals(SlotPlaybackStatus.ERROR, outcome.slot?.status)
    }

    @Test
    fun transientMpvInitFailureIsASlotErrorButNotALibraryUnavailableStatus() {
        val outcome = openWithFailingNativeInit(
            ResolvedPlaybackRequest(url = "rtsp://192.168.1.50/stream", userAgent = "DialbirdDesktopTest/3.4.3", allowPrivateLan = true),
            initFailure = { IllegalStateException("Failed or timed out initializing mpv render context") },
        )
        val event = outcome.events.single()
        assertTrue(event.isEngineUnavailable)
        assertFalse("libmpv loaded fine: no persistent reinstall/antivirus banner", event.isEngineLibraryUnavailable)
        assertEquals(SlotPlaybackStatus.ERROR, outcome.slot?.status)

        assertTrue(LibMpvPlaybackEngine.isEngineLibraryLoadFailure(UnsatisfiedLinkError("libmpv-2.dll not found")))
        assertTrue(LibMpvPlaybackEngine.isEngineLibraryLoadFailure(IllegalStateException("wrapped", NoClassDefFoundError("com/sun/jna/Native"))))
        assertFalse(LibMpvPlaybackEngine.isEngineLibraryLoadFailure(IllegalStateException("mpv_create returned null")))
        assertFalse(LibMpvPlaybackEngine.isEngineLibraryLoadFailure(IllegalStateException("mpv_initialize failed: -1")))
    }

    @Test
    fun engineInitFailureMessagePrefersLoaderDiagnosticOnlyForLinkErrors() {
        assertEquals(
            "Video engine (libmpv) failed to start: libmpv-2.dll not found",
            LibMpvPlaybackEngine.describeEngineInitFailure(UnsatisfiedLinkError("x"), "libmpv-2.dll not found"),
        )
        assertEquals(
            "Video engine (libmpv) failed to start: Failed or timed out initializing mpv render context",
            LibMpvPlaybackEngine.describeEngineInitFailure(
                IllegalStateException("Failed or timed out initializing mpv render context"),
                "Loaded LGPL libmpv from C:/x/libmpv-2.dll",
            ),
        )
    }

    // ---------------------------------------------------------------- D-26

    @Test
    fun widevineAndLicenseServerClearKeyAreReportedAsUnsupportedDrm() {
        for (drm in listOf(
            DrmPlaybackConfig(scheme = DrmScheme.WIDEVINE, licenseUrl = "https://license.example.invalid/wv"),
            DrmPlaybackConfig(scheme = DrmScheme.CLEARKEY, licenseUrl = "https://license.example.invalid/ck"),
        )) {
            val outcome = openWithFailingNativeInit(
                ResolvedPlaybackRequest(
                    url = "https://cdn.example.invalid/live/manifest.mpd",
                    userAgent = "DialbirdDesktopTest/3.4.3",
                    drmConfig = drm,
                ),
            )
            val event = outcome.events.single()
            assertTrue("expected DRM-unsupported for ${drm.scheme}: $event", event.isDrmUnsupported)
            assertFalse(event.isEngineUnavailable)
        }
    }

    @Test
    fun staticClearKeyPassesTheDrmGate() {
        val outcome = openWithFailingNativeInit(
            ResolvedPlaybackRequest(
                url = "rtsp://192.168.1.50/stream",
                userAgent = "DialbirdDesktopTest/3.4.3",
                allowPrivateLan = true,
                drmConfig = DrmPlaybackConfig(
                    scheme = DrmScheme.CLEARKEY,
                    clearKeyPairs = mapOf("0123456789abcdef0123456789abcdef" to "fedcba9876543210fedcba9876543210"),
                ),
            ),
        )
        val event = outcome.events.single()
        assertFalse(event.isDrmUnsupported)
        assertTrue(event.isEngineUnavailable)
    }

    @Test
    fun clearKeyPlanBuildsFfmpegCencOptionsFromHexAndBase64UrlKeys() {
        assertEquals(DesktopDrmPlan.None, LibMpvPlaybackEngine.resolveDesktopDrmPlan(null))
        assertEquals(
            DesktopDrmPlan.None,
            LibMpvPlaybackEngine.resolveDesktopDrmPlan(DrmPlaybackConfig(scheme = DrmScheme.NONE)),
        )
        val single = LibMpvPlaybackEngine.resolveDesktopDrmPlan(
            DrmPlaybackConfig(
                scheme = DrmScheme.CLEARKEY,
                clearKeyPairs = mapOf("0123456789ABCDEF0123456789ABCDEF" to "FEDCBA98-7654-3210-FEDC-BA9876543210"),
            ),
        ) as DesktopDrmPlan.ClearKey
        assertEquals(
            "decryption_key=fedcba9876543210fedcba9876543210,cenc_decryption_key=fedcba9876543210fedcba9876543210",
            single.demuxerLavfOptions,
        )
        assertFalse("key material must not leak via toString", single.toString().contains("fedcba"))

        // W3C ClearKey JSON form uses base64url (unpadded) KIDs and keys.
        val kidB64 = "ASNFZ4mrze8BI0VniavN7w"
        val keyB64 = "_ty6mHZUMhD-3LqYdlQyEA"
        assertEquals("0123456789abcdef0123456789abcdef", LibMpvPlaybackEngine.normalizeClearKeyHex(kidB64))
        assertEquals("fedcba9876543210fedcba9876543210", LibMpvPlaybackEngine.normalizeClearKeyHex(keyB64))

        val multi = LibMpvPlaybackEngine.resolveDesktopDrmPlan(
            DrmPlaybackConfig(
                scheme = DrmScheme.CLEARKEY,
                clearKeyPairs = linkedMapOf(
                    kidB64 to keyB64,
                    "11111111111111111111111111111111" to "22222222222222222222222222222222",
                ),
            ),
        ) as DesktopDrmPlan.ClearKey
        assertEquals(
            "decryption_key=fedcba9876543210fedcba9876543210,cenc_decryption_key=fedcba9876543210fedcba9876543210," +
                "decryption_keys=0123456789abcdef0123456789abcdef=fedcba9876543210fedcba9876543210:" +
                "11111111111111111111111111111111=22222222222222222222222222222222",
            multi.demuxerLavfOptions,
        )

        val bad = LibMpvPlaybackEngine.resolveDesktopDrmPlan(
            DrmPlaybackConfig(scheme = DrmScheme.CLEARKEY, clearKeyPairs = mapOf("0123456789abcdef_0123" to "zz")),
        )
        assertTrue(bad is DesktopDrmPlan.Unsupported)
        assertNull(LibMpvPlaybackEngine.normalizeClearKeyHex("not,a=key"))
        assertNull(LibMpvPlaybackEngine.normalizeClearKeyHex("0123456789abcdef"))
    }

    // ---------------------------------------------------------------- D-27

    @Test
    fun pausedForCacheEdgesFlipBufferingAndReadyOnlyAfterConnect() {
        val playing = PlayerSlotState(
            slotId = 0,
            status = SlotPlaybackStatus.READY,
            playWhenReady = true,
            isPlaying = true,
            hasMediaItem = true,
            isConnecting = false,
        )
        val stalled = LibMpvPlaybackEngine.applyCacheBufferingChange(playing, buffering = true, isEdge = true)
        assertEquals(SlotPlaybackStatus.BUFFERING, stalled.status)
        assertTrue(stalled.isBuffering)
        assertFalse(stalled.isPlaying)
        assertTrue(LibMpvPlaybackEngine.isCacheBufferingDispatchable(stalled))

        val recovered = LibMpvPlaybackEngine.applyCacheBufferingChange(stalled, buffering = false, isEdge = true)
        assertEquals(SlotPlaybackStatus.READY, recovered.status)
        assertFalse(recovered.isBuffering)
        assertTrue(recovered.isPlaying)

        // Non-edge updates (core-idle re-evaluations) never change the reported status.
        val noEdge = LibMpvPlaybackEngine.applyCacheBufferingChange(playing, buffering = true, isEdge = false)
        assertEquals(SlotPlaybackStatus.READY, noEdge.status)

        // While still connecting (before FILE_LOADED) and in terminal states, status is left alone and not dispatched.
        val connecting = playing.copy(status = SlotPlaybackStatus.BUFFERING, isConnecting = true)
        assertEquals(
            SlotPlaybackStatus.BUFFERING,
            LibMpvPlaybackEngine.applyCacheBufferingChange(connecting, buffering = false, isEdge = true).status,
        )
        assertFalse(LibMpvPlaybackEngine.isCacheBufferingDispatchable(connecting))
        for (terminal in listOf(SlotPlaybackStatus.ERROR, SlotPlaybackStatus.ENDED, SlotPlaybackStatus.IDLE)) {
            val st = playing.copy(status = terminal)
            assertEquals(terminal, LibMpvPlaybackEngine.applyCacheBufferingChange(st, buffering = true, isEdge = true).status)
            assertFalse(LibMpvPlaybackEngine.isCacheBufferingDispatchable(st))
        }
    }
}
