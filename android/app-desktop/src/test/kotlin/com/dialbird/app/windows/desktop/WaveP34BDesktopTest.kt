package com.dialbird.app.windows.desktop

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.windows.desktop.player.Bt2408WhiteLevelMetadata
import com.dialbird.app.windows.desktop.player.DisplayHdrCapability
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.MpvHdrMetadataExtractor
import com.dialbird.app.windows.desktop.player.MpvRenderPipeline
import com.dialbird.app.windows.desktop.player.MpvSlotSecurity
import com.dialbird.app.windows.desktop.player.OriginBoundPlaybackProxy
import com.dialbird.app.windows.desktop.player.ProxyManifestRewriter
import com.dialbird.app.windows.desktop.player.WindowsDisplayHdrBackend
import com.dialbird.app.windows.desktop.player.WindowsDisplayHdrController
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveP34BDesktopTest {

    @Test
    fun dashSharedTemplateUsesEachRepresentationBase() {
        val session = OriginBoundPlaybackProxy.ProxySession(
            sessionId = "s1", allowedOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("https://media.example.com/")!!,
            userAgent = "Test", headers = emptyMap(), allowPrivateLan = false, allowLoopback = false,
        )
        val rewrite = ProxyManifestRewriter(
            buildQueryFetchUrl = { _, url, _ -> "proxy:$url" },
            buildDashTemplateFetchUrl = { _, base, suffix, _ -> "proxy:$base$suffix" },
            onManifestTarget = { _, _ -> },
        )
        val manifest = """<MPD><Period><AdaptationSet>
            <SegmentTemplate media="seg-${'$'}Number${'$'}.m4s" initialization="start.mp4" duration="1"/>
            <Representation id="a"><BaseURL>low/</BaseURL></Representation>
            <Representation id="b"><BaseURL>high/</BaseURL></Representation>
        </AdaptationSet></Period></MPD>"""
        val result = requireNotNull(rewrite.rewriteDashManifestForProxy(
            manifest, "https://media.example.com/video/index.mpd".toParsedHttpUrlOrNull()!!, session,
        ))
        for (dir in listOf("low", "high")) {
            assertTrue(result.contains("/video/$dir/seg-"))
            assertTrue(result.contains("/video/$dir/start.mp4"))
        }
    }

    @Test
    fun m03_plsRewrittenAndBlockedMpvPlaylistsDetected() {
        val session = OriginBoundPlaybackProxy.ProxySession(
            sessionId = "s1",
            allowedOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl("http://radio.example.com:80/")!!,
            userAgent = "Dialbird/Test",
            headers = emptyMap(),
            allowPrivateLan = false,
            allowLoopback = false,
        )
        val rewriter = ProxyManifestRewriter(
            buildQueryFetchUrl = { sid, url, _ -> "http://127.0.0.1:9999/tok/fetch?s=$sid&u=$url" },
            buildDashTemplateFetchUrl = { _, _, _, _ -> error("unused") },
            onManifestTarget = { _, _ -> },
        )
        val pls = """
            [playlist]
            File1=http://radio.example.com/live.mp3
            File2=http://192.168.1.1/admin
            Title1=Good Radio
            NumberOfEntries=2
        """.trimIndent()
        val rewritten = rewriter.rewritePlsPlaylistForProxy(
            manifestText = pls,
            playlistBaseUrl = "http://radio.example.com/stream.pls".toParsedHttpUrlOrNull()!!,
            session = session,
        )
        assertNotNull(rewritten)
        val out = rewritten!!
        assertTrue("http://127.0.0.1:9999/tok/fetch?s=s1&u=http://radio.example.com/live.mp3" in out)
        assertFalse("192.168.1.1" in out)
        assertTrue("NumberOfEntries=1" in out)

        assertTrue(ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText("[reference]\nRef1=http://192.168.1.1/x"))
        assertTrue(ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText("[InternetShortcut]\nURL=http://192.168.1.1/x"))
        assertTrue(ProxyManifestRewriter.looksLikeBlockedMpvPlaylistText("# mpv EDL v0\nhttp://192.168.1.1/x"))
        assertTrue(
            ProxyManifestRewriter.looksLikeHeaderlessPlaylistText(
                "http://192.168.1.1/stream\n".toByteArray(),
                "http://192.168.1.1/stream\n",
            ),
        )
        assertFalse(
            ProxyManifestRewriter.looksLikeHeaderlessPlaylistText(
                byteArrayOf(0x47, 0x40, 0x00, 0x10),
                "G@\u0000\u0010",
            ),
        )
    }

    @Test
    fun m101_plexSmbUriPercentEncodesHashQuestionAndAllowsDoubleDotInsideName() {
        val cfg = PlexConfig(
            enabled = true,
            smbPathMappings = listOf(
                PlexSmbPathMapping(serverPathPrefix = "/media", smbShare = "tv", smbSubdir = ""),
            ),
            smbHostOverride = "192.168.1.50",
        )
        val target = PlexEndpointRacer.resolveSmbTarget(
            config = cfg,
            baseUrl = "http://192.168.1.50:32400",
            serverFilePath = "/media/Show #2/100% (2025)/ep..01.mkv",
        )
        assertNotNull(target)
        val t = target!!
        assertTrue("Expected encoded #: ${t.plexSmbUri}", t.plexSmbUri.contains("Show%20%232"))
        assertTrue("Expected encoded %: ${t.plexSmbUri}", t.plexSmbUri.contains("100%25%20%282025%29"))
        val parsed = MpvSlotSecurity.parsePlexSmbTarget(t.plexSmbUri, cfg)
        assertNotNull(parsed)
        assertEquals("\\\\192.168.1.50\\tv\\Show #2\\100% (2025)\\ep..01.mkv", parsed!!.uncPath)
        val qTarget = PlexEndpointRacer.resolveSmbTarget(
            config = cfg,
            baseUrl = "http://192.168.1.50:32400",
            serverFilePath = "/media/Show/What? (2025)/ep01.mkv",
        )!!
        assertTrue("Expected encoded ?: ${qTarget.plexSmbUri}", qTarget.plexSmbUri.contains("What%3F%20%282025%29"))
        // `?` is forbidden in Windows SMB filenames so parser must fail closed (never truncate to parent folder).
        assertNull(MpvSlotSecurity.parsePlexSmbTarget(qTarget.plexSmbUri, cfg))
        assertNull(MpvSlotSecurity.parsePlexSmbTarget("plexsmb://tv/../secret.mkv", cfg))
    }

    @Test
    fun m163_vlcCommandIncludesNoOneInstance() {
        val cmd = DesktopExternalPlayer.buildCommand(
            player = DesktopExternalPlayer.Player(DesktopExternalPlayer.Kind.VLC, File("vlc.exe")),
            request = ResolvedPlaybackRequest(
                url = "http://127.0.0.1:8080/tok/fetch?s=s1",
                userAgent = "Dialbird/Test",
            ),
            title = "Live Game",
        )
        assertEquals("vlc.exe", cmd[0])
        assertEquals("--no-one-instance", cmd[1])
    }

    @Test
    fun previousMonitorIsRestoredOnlyAfterItsCapabilityCanBeQueried() {
        val marker = Files.createTempFile("dialbird-hdr-a-", ".txt").toFile()
        try {
            marker.writeText("A")
            var readable = false
            var restored = ""
            val backend = object : WindowsDisplayHdrBackend {
                override fun queryDisplayCapability(targetHwnd: Long) =
                    DisplayHdrCapability(supported = true, currentlyEnabled = false, displayName = "B")
                override fun queryMonitorCapability(monitorKey: String, targetHwnd: Long) =
                    if (readable && monitorKey == "A") DisplayHdrCapability(
                        supported = true, currentlyEnabled = true, displayName = "A",
                    ) else null
                override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean) = false
                override fun setAdvancedColorEnabledForMonitor(monitorKey: String, targetHwnd: Long, enabled: Boolean): Boolean {
                    if (!enabled) restored = monitorKey
                    return !enabled
                }
            }
            val controller = WindowsDisplayHdrController(backend = backend, markerFile = marker)
            controller.onSlotStoppedOrReleased(0)
            assertEquals("A", marker.readText())
            readable = true
            controller.onSlotStoppedOrReleased(0)
            assertEquals("A", restored)
            assertFalse(marker.exists())
            controller.close()
        } finally {
            marker.delete()
        }
    }

    @Test
    fun m178_hdrControllerAdoptsCrashMarkerAndDeletesAfterRestore() {
        val tmp = Files.createTempFile("dialbird-hdr-marker-", ".txt").toFile()
        try {
            var hdrEnabled = false
            val backend = object : WindowsDisplayHdrBackend {
                override fun resolveMonitorKey(targetHwnd: Long): String = "MONITOR_DEVICE_PATH_1"
                override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability =
                    DisplayHdrCapability(supported = true, currentlyEnabled = hdrEnabled, displayName = "\\\\.\\DISPLAY1")
                override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean {
                    hdrEnabled = enabled
                    return true
                }
            }
            val c1 = WindowsDisplayHdrController(backend = backend, markerFile = tmp)
            c1.onSlotFormatChanged(0, hdrFormat = "HDR10")
            assertTrue(hdrEnabled)
            assertTrue(tmp.isFile)
            assertEquals("MONITOR_DEVICE_PATH_1", tmp.readText().trim())

            // Simulate crash (c1 never restored), launch c2 and stop playback -> SDR restored & marker cleared.
            val c2 = WindowsDisplayHdrController(backend = backend, markerFile = tmp)
            c2.onSlotStoppedOrReleased(0)
            assertFalse(hdrEnabled)
            assertFalse(tmp.exists())
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun m189_mergeLoopbackNoProxyAddsLiteralsWithoutDuplicates() {
        assertEquals("127.0.0.1,localhost,::1", LibMpvNative.mergeLoopbackNoProxy(null))
        assertEquals(
            "corp.internal,127.0.0.0/8,127.0.0.1,localhost,::1",
            LibMpvNative.mergeLoopbackNoProxy("corp.internal,127.0.0.0/8"),
        )
        assertEquals(
            "localhost,127.0.0.1,::1",
            LibMpvNative.mergeLoopbackNoProxy("localhost, 127.0.0.1, ::1"),
        )
        val env = mutableMapOf("http_proxy" to "http://proxy:8080", "no_proxy" to "localhost")
        val writes = mutableMapOf<String, String>()
        LibMpvNative.ensureLoopbackNoProxy(envGetter = env::get, envSetter = { k, v -> writes[k] = v })
        assertEquals("localhost,127.0.0.1,::1", writes["no_proxy"])
    }

    @Test
    fun m226_mergeCookieHeadersPreservesConfiguredAndAppendsSessionCookies() {
        val url = "https://cdn.example.com/live/master.m3u8".toHttpUrl()
        val c1 = Cookie.parse(url, "hdntl=fromJar; Path=/live; Secure")!!
        val c2 = Cookie.parse(url, "sid=overrideAttempt; Path=/live; Secure")!!
        val merged = OriginBoundPlaybackProxy.mergeCookieHeaders("sid=configured; foo=bar", listOf(c1, c2))
        assertEquals("sid=configured; foo=bar; hdntl=fromJar", merged)
    }

    @Test
    fun m248_computeRenderTargetSizeHonorsPerSlotMultiViewCap() {
        val (heroW, heroH) = MpvRenderPipeline.computeRenderTargetSize(
            viewportW = 1920,
            viewportH = 1080,
            videoW = 1920,
            videoH = 1080,
            isMultiView = true,
            maxMultiViewW = 1920,
            maxMultiViewH = 1080,
        )
        assertEquals(1920 to 1080, heroW to heroH)
        val (smallW, smallH) = MpvRenderPipeline.computeRenderTargetSize(
            viewportW = 1920,
            viewportH = 1080,
            videoW = 1920,
            videoH = 1080,
            isMultiView = true,
        )
        assertEquals(960 to 540, smallW to smallH)
    }

    @Test
    fun m249_shouldReopenGrowingPartBatchesRemoteGrowthUntilCushionOrMaxHold() {
        assertFalse(
            WindowsSavedRecordingPlayer.shouldReopenGrowingPart(
                baselineBytes = 10_000_000L,
                updatedBytes = 10_050_000L,
                resumePosMs = 10_000L,
                elapsedWaitMs = 1_000L,
                stillGrowing = true,
                requireCushion = true,
            ),
        )
        assertTrue(
            WindowsSavedRecordingPlayer.shouldReopenGrowingPart(
                baselineBytes = 10_000_000L,
                updatedBytes = 16_000_000L,
                resumePosMs = 10_000L,
                elapsedWaitMs = 1_000L,
                stillGrowing = true,
                requireCushion = true,
            ),
        )
        assertTrue(
            WindowsSavedRecordingPlayer.shouldReopenGrowingPart(
                baselineBytes = 10_000_000L,
                updatedBytes = 10_001_000L,
                resumePosMs = 10_000L,
                elapsedWaitMs = 10_000L,
                stillGrowing = true,
                requireCushion = true,
            ),
        )
    }

    @Test
    fun m256_isAfrVideoActiveRequiresFullscreenWhenSpecified() {
        val state = MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true))
        assertTrue(DesktopMainWindowPolicies.isAfrVideoActive(true, false, state, isFullscreen = true))
        assertFalse(DesktopMainWindowPolicies.isAfrVideoActive(true, false, state, isFullscreen = false))
    }

    @Test
    fun m257_classifyStreamFormatsMarksTransferKnownFlag() {
        val unknown = MpvHdrMetadataExtractor.classifyStreamFormats(gamma = "")
        assertFalse(unknown.transferKnown)
        val hdr = MpvHdrMetadataExtractor.classifyStreamFormats(gamma = "pq")
        assertTrue(hdr.transferKnown)
        assertEquals("HDR10", hdr.hdrFormat)
    }

    @Test
    fun m266_buildMpvCaptionStyleOptionsAppliesScaleColorBoxEdgeAndHdrDimming() {
        val style = CaptionStylePrefs(
            textScalePercent = 150,
            textColorArgb = 0xFFFFFF00.toInt(),
            bgAlphaPercent = 80,
            edgeType = 2,
        )
        val hdrDim = Bt2408WhiteLevelMetadata.SDR_DEFAULT.copy(isHdr = true, subtitleDimmingFactor = 0.5f)
        val opts = LibMpvPlaybackEngine.buildMpvCaptionStyleOptions(style, hdrDim)
        assertEquals("1.500", opts["sub-scale"])
        assertEquals("0.500/0.500/0.000/1.000", opts["sub-color"])
        assertEquals("background-box", opts["sub-border-style"])
        assertEquals("0.000/0.000/0.000/0.800", opts["sub-back-color"])
        assertEquals("2.0", opts["sub-shadow-offset"])
    }

    @Test
    fun m246_savedRecordingPlayerTracksVolumeAndMuteState() {
        val tmp = Files.createTempDirectory("dialbird-p34b-vol-").toFile()
        val paths = WindowsPlatformPaths.detect(tmp).ensureDirectories()
        val fakeSmb = object : SmbDvrSecretStore {
            override fun getSmbDvrConfig(): SmbDvrConfig = SmbDvrConfig()
            override fun setSmbDvrConfig(config: SmbDvrConfig) = Unit
            override fun clearSmbDvrConfig() = Unit
        }
        val player = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = fakeSmb,
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = { false },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
            sharedPrefs = InMemoryPreferencesStore(),
        )
        try {
            player.setVolume(0.25f)
            assertEquals(0.25f, player.currentVolumeFractionForTest())
            player.setMuted(true)
            assertTrue(player.isMutedForTest())
            player.setMuted(false)
            assertFalse(player.isMutedForTest())
        } finally {
            player.release()
            tmp.deleteRecursively()
        }
    }
}
