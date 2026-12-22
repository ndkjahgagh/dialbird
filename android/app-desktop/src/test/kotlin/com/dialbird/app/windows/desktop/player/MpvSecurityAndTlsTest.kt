package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.net.DesktopCaBundleExporter
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral regression tests covering Desktop libmpv TLS CA provisioning, native-scheme IP
 * pinning & container hardening, external subtitle proxy lifecycle & Plex SMB origin headers,
 * non-Windows `plexsmb://` routing, parallel slot teardown, and activity-gated WinMM hotplug.
 */
class MpvSecurityAndTlsTest {

    // ---------------------------------------------------------------- VP1-DSK-05: TLS CA bundle

    @Test
    fun requiresMpvTlsCaBundleTargetsRtspsRtmpsAndNonProxiedHttpsOnly() {
        assertTrue(MpvSlotSecurity.requiresMpvTlsCaBundle("rtsps://stream.example.com:322/live", usingHttpProxy = false))
        assertTrue(MpvSlotSecurity.requiresMpvTlsCaBundle("rtmps://ingest.example.com/app/key", usingHttpProxy = false))
        assertTrue(MpvSlotSecurity.requiresMpvTlsCaBundle("https://cdn.example.com/live.m3u8", usingHttpProxy = false))
        // Proxied HTTPS is terminated by OkHttp inside OriginBoundPlaybackProxy, not libmpv.
        assertFalse(MpvSlotSecurity.requiresMpvTlsCaBundle("https://cdn.example.com/live.m3u8", usingHttpProxy = true))
        assertFalse(MpvSlotSecurity.requiresMpvTlsCaBundle("http://127.0.0.1:45000/tok/fetch?s=1", usingHttpProxy = true))
        assertFalse(MpvSlotSecurity.requiresMpvTlsCaBundle("rtsp://192.168.1.50:554/stream", usingHttpProxy = false))
        assertFalse(MpvSlotSecurity.requiresMpvTlsCaBundle("udp://239.0.0.1:5000", usingHttpProxy = false))
    }

    @Test
    fun caBundleMemoizerReusesUnchangedFileAndRevalidatesOnlyWhenModified() {
        val tempDir = Files.createTempDirectory("dialbird-ca-memo-").toFile()
        try {
            val pemFile = File(tempDir, "ca.pem")
            val exportCalls = AtomicInteger(0)
            val validateCalls = AtomicInteger(0)
            val memoizer = CaBundleMemoizer(
                targetFileProvider = { pemFile },
                validateFn = {
                    validateCalls.incrementAndGet()
                    listOf("cert-ok")
                },
                exportFn = { target ->
                    exportCalls.incrementAndGet()
                    target.writeText("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n")
                    DesktopCaBundleExporter.ExportResult(target, 1, "deadbeef")
                },
            )

            val f1 = memoizer.ensureExported()
            assertEquals(1, exportCalls.get())
            assertEquals(0, validateCalls.get())

            // Subsequent zaps hit the (path, mtime, length) cache without re-parsing X.509 PEM.
            val f2 = memoizer.ensureExported()
            val f3 = memoizer.ensureExported()
            assertEquals(f1, f2)
            assertEquals(f1, f3)
            assertEquals(1, exportCalls.get())
            assertEquals(0, validateCalls.get())

            // Modifying the file on disk invalidates the memoized stamp and re-validates.
            pemFile.writeText("-----BEGIN CERTIFICATE-----\nBBBBBBBB\n-----END CERTIFICATE-----\n")
            pemFile.setLastModified(pemFile.lastModified() + 5_000L)
            memoizer.ensureExported()
            assertEquals(1, exportCalls.get())
            assertEquals(1, validateCalls.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun engineOpenRequestsCaBundleForRtspsAndSkipsForProxiedHttps() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-rtsps-ca-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths, audioEndpointMonitor = null)
        val observed = CopyOnWriteArrayList<Pair<String, Boolean>>()
        engine.preOpenInspectionHookForTest = { url, needsCa -> observed.add(url to needsCa) }
        engine.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: stop before native load") }
        try {
            val slot = engine.acquireSlot(0)
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = "rtsps://192.168.1.50:322/live",
                    userAgent = "DialbirdTest/3.5.4",
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(channelId = "rtsps-1"),
            )
            slot.open(
                request = ResolvedPlaybackRequest(
                    url = "https://192.168.1.50:32400/video.m3u8",
                    userAgent = "DialbirdTest/3.5.4",
                    allowPrivateLan = true,
                ),
                config = SlotPlaybackConfig(channelId = "https-1"),
            )
            assertEquals(2, observed.size)
            assertEquals("rtsps://192.168.1.50:322/live" to true, observed[0])
            assertEquals("https://192.168.1.50:32400/video.m3u8" to false, observed[1])
        } finally {
            engine.releaseAll()
            tempDir.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- VP1-DSK-02: Native IP pinning & lavf hardening

    @Test
    fun nativeNonTlsTargetsPinToValidatedLiteralIpAndFailClosedOnMixedDns() {
        val publicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(203.toByte(), 0, 113, 42)))
        }
        val lanDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(192.toByte(), 168.toByte(), 1, 77)))
        }
        val mixedRebindDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(
                InetAddress.getByAddress(hostname, byteArrayOf(203.toByte(), 0, 113, 10)),
                InetAddress.getByAddress(hostname, byteArrayOf(192.toByte(), 168.toByte(), 1, 1)),
            )
        }

        // Non-TLS schemes pin hostname -> validated literal IP while preserving userinfo, port, path, and query.
        val pinnedRtsp = MpvSlotSecurity.resolveAndPinNativeNetworkTarget(
            "rtsp://user:p%40ss@cam.lan:8554/stream/main?hd=1",
            allowPrivateLan = true,
            dns = lanDns,
        )
        assertNotNull(pinnedRtsp)
        assertEquals("rtsp://user:p%40ss@192.168.1.77:8554/stream/main?hd=1", pinnedRtsp!!.pinnedUrl)
        assertEquals("192.168.1.77", pinnedRtsp.resolvedIpLiteral)
        assertFalse(pinnedRtsp.isTls)

        val pinnedRtmp = MpvSlotSecurity.resolveAndPinNativeNetworkTarget(
            "rtmp://ingest.example.com/live/key?token=abc",
            allowPrivateLan = false,
            dns = publicDns,
        )
        assertEquals("rtmp://203.0.113.42/live/key?token=abc", pinnedRtmp?.pinnedUrl)

        val pinnedSrt = MpvSlotSecurity.resolveAndPinNativeNetworkTarget(
            "srt://edge.example.com:9000?streamid=pub",
            allowPrivateLan = false,
            dns = publicDns,
        )
        assertEquals("srt://203.0.113.42:9000?streamid=pub", pinnedSrt?.pinnedUrl)

        // TLS native schemes validate DNS but keep hostname for SNI and certificate hostname verification.
        val rtsps = MpvSlotSecurity.resolveAndPinNativeNetworkTarget(
            "rtsps://secure.example.com:322/live",
            allowPrivateLan = false,
            dns = publicDns,
        )
        assertNotNull(rtsps)
        assertTrue(rtsps!!.isTls)
        assertEquals("rtsps://secure.example.com:322/live", rtsps.pinnedUrl)

        // Mixed public + private DNS records MUST fail closed even when allowPrivateLan = true!
        assertNull(
            MpvSlotSecurity.resolveAndPinNativeNetworkTarget(
                "rtsp://rebind.example.com/stream",
                allowPrivateLan = true,
                dns = mixedRebindDns,
            ),
        )
        assertFalse(
            LibMpvPlaybackEngine.isAllowedNativeNetworkTarget(
                "rtsp://rebind.example.com/stream",
                allowPrivateLan = true,
                dns = mixedRebindDns,
            ),
        )
    }

    @Test
    fun runtimeLavfAndSecurityOptionsDisableDrefsUnsafePlaylistsLinkedSegmentsAndNativeRedirects() {
        val secOpts = LibMpvPlaybackEngine.buildMpvSecurityOptions(null)
        assertEquals("no", secOpts["load-unsafe-playlists"])
        assertEquals("no", secOpts["ordered-chapters"])
        assertEquals("yes", secOpts["tls-verify"])

        val proxiedDemux = MpvSlotSecurity.buildRuntimeDemuxerLavfOptions(
            effectiveLoadUrl = "http://127.0.0.1:41234/tok/fetch?s=s1&u=abc",
            isVerifiedLocalFile = false,
        )
        assertTrue("enable_drefs=0 must be present in demuxer-lavf-o: $proxiedDemux", "enable_drefs=0" in proxiedDemux)
        assertTrue("protocol_whitelist=[http,tcp,crypto,data]" in proxiedDemux)

        val rtspDemux = MpvSlotSecurity.buildRuntimeDemuxerLavfOptions(
            effectiveLoadUrl = "rtsp://192.168.1.50:554/stream",
            isVerifiedLocalFile = false,
        )
        val rtspStream = MpvSlotSecurity.buildRuntimeStreamLavfOptions(
            effectiveLoadUrl = "rtsp://192.168.1.50:554/stream",
            isVerifiedLocalFile = false,
        )
        assertTrue("enable_drefs=0" in rtspDemux)
        assertTrue("follow_redirects=0" in rtspDemux)
        assertTrue("follow_redirects=0" in rtspStream)
    }

    // ---------------------------------------------------------------- VP1-DSK-13 & VP2-DSK-08: External subtitles

    @Test
    fun subtitleMidLoopCancellationUnregistersPreviouslyRegisteredProxySessions() = runBlocking {
        val registered = CopyOnWriteArrayList<String>()
        val unregistered = CopyOnWriteArrayList<String>()
        var stale = false
        val subs = listOf(
            ExternalSubtitleConfig(url = "https://203.0.113.10/sub1.srt", mimeType = "application/x-subrip", label = "EN"),
            ExternalSubtitleConfig(url = "https://203.0.113.10/sub2.srt", mimeType = "application/x-subrip", label = "ES"),
            ExternalSubtitleConfig(url = "https://203.0.113.10/sub3.srt", mimeType = "application/x-subrip", label = "FR"),
        )
        val committed = MpvTrackController.registerAndCommitExternalSubtitles(
            subs = subs,
            request = ResolvedPlaybackRequest(url = "https://203.0.113.10/video.m3u8", userAgent = "Test/1.0"),
            mainVerifiedLocal = false,
            plexConfig = null,
            isStale = { stale },
            isVerifiedLocalFile = { false },
            registerHttpSubtitleSession = { targetUrl, _, _, _, _ ->
                val proxyUrl = "http://127.0.0.1:49000/tok/fetch?s=sub-${registered.size}&u=$targetUrl"
                registered.add(proxyUrl)
                // Flip openGeneration stale mid-loop after registering the first two subtitles!
                if (registered.size == 2) stale = true
                proxyUrl
            },
            unregisterProxySession = { unregistered.add(it) },
            slotCommandMutex = Mutex(),
            commitToMpv = { true },
        )
        assertFalse(committed)
        assertEquals(2, registered.size)
        assertEquals("Every earlier proxy session must be unregistered on mid-loop abort", registered, unregistered)
    }

    @Test
    fun plexSmbDirectPlayPreservesPlexTokenForPmsExternalSubtitlesAndStripsForThirdParty() {
        val plexCfg = PlexConfig(
            enabled = true,
            lanBaseUrls = listOf("https://192-168-1-50.deadbeef12345678.plex.direct:32400"),
            smbHostOverride = "192.168.1.50",
        )
        val mainHeaders = mapOf(
            "X-Plex-Token" to "secret-plex-token",
            LibMpvPlaybackEngine.PLEX_SMB_FALLBACK_URL_HEADER to "https://192-168-1-50.deadbeef12345678.plex.direct:32400/library/parts/1/file.mkv",
        )

        val pmsSubOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://192.168.1.50:32400/library/streams/99")
        val resolvedPmsOrigin = MpvTrackController.resolveMainOriginForSubtitle(
            requestUrl = "plexsmb://media/Movies/film.mkv",
            requestHeaders = mainHeaders,
            plexConfig = plexCfg,
            subtitleOrigin = pmsSubOrigin,
        )
        assertEquals(pmsSubOrigin, resolvedPmsOrigin)
        val pmsSubHeaders = OriginBoundPlaybackProxy.externalSubtitleSessionHeaders(
            mainHeaders = MpvSlotSecurity.stripSmbFallbackHeader(mainHeaders),
            mainOrigin = resolvedPmsOrigin,
            subtitleOrigin = pmsSubOrigin,
        )
        assertEquals("secret-plex-token", pmsSubHeaders["X-Plex-Token"])

        // Unrelated third-party subtitle host must still have X-Plex-Token stripped!
        val evilSubOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://evil.example.com/sub.srt")
        val resolvedForEvil = MpvTrackController.resolveMainOriginForSubtitle(
            requestUrl = "plexsmb://media/Movies/film.mkv",
            requestHeaders = mainHeaders,
            plexConfig = plexCfg,
            subtitleOrigin = evilSubOrigin,
        )
        val evilHeaders = OriginBoundPlaybackProxy.externalSubtitleSessionHeaders(
            mainHeaders = MpvSlotSecurity.stripSmbFallbackHeader(mainHeaders),
            mainOrigin = resolvedForEvil,
            subtitleOrigin = evilSubOrigin,
        )
        assertNull("Third-party subtitle origin must NEVER receive X-Plex-Token", evilHeaders["X-Plex-Token"])
    }

    // ---------------------------------------------------------------- VP1-DSK-12: Non-Windows plexsmb://

    @Test
    fun plexSmbRoutesToNativeUncOnWindowsAndLoopbackSmbRangeProxyOnLinuxAndMacOs() {
        val plexCfg = PlexConfig(
            enabled = true,
            smbHostOverride = "192.168.1.50",
            smbUsername = "plexuser",
            smbPassword = "secret",
            smbAllowUnencryptedSmb2Fallback = true,
        )
        val winRoute = MpvSlotSecurity.routePlexSmbForOs(
            plexSmbUrl = "plexsmb://media/Movies/My%20Film.mkv",
            plexConfig = plexCfg,
            fallbackSmbDvrConfig = SmbDvrConfig(),
            os = DesktopOs.WINDOWS,
        )
        assertTrue(winRoute is MpvSlotSecurity.PlexSmbPlaybackRoute.WindowsUnc)
        assertEquals("\\\\192.168.1.50\\media\\Movies\\My Film.mkv", (winRoute as MpvSlotSecurity.PlexSmbPlaybackRoute.WindowsUnc).uncPath)

        for (nonWinOs in listOf(DesktopOs.LINUX, DesktopOs.MACOS)) {
            val route = MpvSlotSecurity.routePlexSmbForOs(
                plexSmbUrl = "plexsmb://media/Movies/My%20Film.mkv",
                plexConfig = plexCfg,
                fallbackSmbDvrConfig = SmbDvrConfig(),
                os = nonWinOs,
            )
            assertTrue("Expected LoopbackSmbProxy route on $nonWinOs", route is MpvSlotSecurity.PlexSmbPlaybackRoute.LoopbackSmbProxy)
            val target = (route as MpvSlotSecurity.PlexSmbPlaybackRoute.LoopbackSmbProxy).target
            assertEquals("192.168.1.50", target.host)
            assertEquals("media", target.share)
            assertEquals("Movies\\My Film.mkv", target.relativePathWindows)
            assertEquals("My Film.mkv", target.fileName)
            assertEquals("plexuser", target.smbConfig.username)
            assertTrue(target.smbConfig.isConfigured)
        }
    }

    // ---------------------------------------------------------------- VP1-DSK-15: Parallel releaseAll

    @Test
    fun singleSlotShutdownReturnsAtDeadlineWhileNativeTeardownIsStillBlocked() {
        val allowFinish = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            val done = MpvParallelShutdown.releaseAllBounded(listOf(0), globalDeadlineMs = 100L) { _, _ ->
                allowFinish.await(5, TimeUnit.SECONDS)
                finished.countDown()
            }
            assertFalse(done)
            assertEquals(1L, finished.count)
        } finally {
            allowFinish.countDown()
        }
        assertTrue(finished.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun parallelShutdownTearsDownFourSlowSlotsConcurrentlyWithinBoundedDeadline() {
        val started = AtomicInteger(0)
        val finished = AtomicInteger(0)
        val t0 = System.nanoTime()
        val allDone = MpvParallelShutdown.releaseAllBounded(
            items = listOf(0, 1, 2, 3),
            globalDeadlineMs = 3_000L,
        ) { _, _ ->
            started.incrementAndGet()
            Thread.sleep(350L)
            finished.incrementAndGet()
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(allDone)
        assertEquals(4, started.get())
        assertEquals(4, finished.get())
        // Sequential would take >= 1400ms; parallel should complete in ~350-900ms.
        assertTrue("Expected parallel teardown (< 1200ms), took ${elapsedMs}ms", elapsedMs < 1_200L)

        // Hung slot is bounded by globalDeadlineMs and never hangs shutdown indefinitely.
        val hungStart = System.nanoTime()
        val hungFinished = MpvParallelShutdown.releaseAllBounded(
            items = listOf(0, 1),
            globalDeadlineMs = 250L,
        ) { _, _ ->
            try {
                Thread.sleep(5_000L)
            } catch (_: InterruptedException) {
            }
        }
        val hungElapsedMs = (System.nanoTime() - hungStart) / 1_000_000L
        assertFalse(hungFinished)
        assertTrue("Bounded shutdown must return near deadline, took ${hungElapsedMs}ms", hungElapsedMs < 1_500L)
    }

    // ---------------------------------------------------------------- VP2-DSK-05 & Cross-Slice Contracts

    @Test
    fun winMmHotplugMonitorIsGatedOnActiveSlotsAndCrossSliceContractsWork() {
        val tempDir = Files.createTempDirectory("dialbird-hotplug-gate-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val fakeMonitor = object : DesktopAudioEndpointMonitor {
            override fun snapshot(): AudioEndpointSnapshot = AudioEndpointSnapshot(1, "default=Speakers:2")
        }
        val engine = LibMpvPlaybackEngine(
            paths = paths,
            audioEndpointMonitor = fakeMonitor,
            desktopOsProvider = { DesktopOs.WINDOWS },
        )
        try {
            // Idle at startup: zero slots allocated -> hotplug timer must NOT be scheduled.
            assertFalse(engine.isAudioHotplugPollingScheduled)
            assertFalse(engine.hasSlot(0))
            assertEquals(0, engine.focusedAudioSlotId())

            engine.acquireSlot(0)
            assertTrue(engine.hasSlot(0))
            assertTrue(engine.isAudioHotplugPollingScheduled)

            engine.setFocusedAudioSlot(2)
            assertEquals(2, engine.focusedAudioSlotId())
            engine.setSlotMute(0, true)
            assertTrue(engine.getSlotMute(0))
            engine.setSlotMute(0, false)
            assertFalse(engine.getSlotMute(0))

            // Releasing the last slot must cancel hotplug polling immediately (zero idle wakeups in tray).
            engine.releaseSlot(0)
            assertFalse(engine.hasSlot(0))
            assertFalse(engine.isAudioHotplugPollingScheduled)
        } finally {
            engine.releaseAll()
            tempDir.deleteRecursively()
        }
    }
}
