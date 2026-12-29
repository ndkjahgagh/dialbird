package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.CachedChannelProjection
import com.dialbird.app.data.config.CachedSourceSummary
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.VerifiedStreamStatsStore
import com.dialbird.app.player.VodTrackPreferenceStore
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

/** Regression tests for the desktop player / store hooks: D-13, D-14, D-15, D-34, D-35, D-38. */
class V343DesktopPlayerHooksTest {

    private fun <T> withHost(block: (WindowsPlatformPaths, WindowsPreferencesStore, WindowsStorePlatformHost) -> T): T {
        val dir = Files.createTempDirectory("dialbird v343 player hooks ").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(dir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            return block(paths, prefs, WindowsStorePlatformHost(paths = paths, prefs = prefs))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun awaitFile(file: File) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!file.isFile && System.currentTimeMillis() < deadline) Thread.sleep(20)
        // The file exists after the first save. Later saves may still be queued on the shared writer thread, so
        // wait for the queue; each call gives up after two seconds.
        val writerQueue = VodTrackPreferenceStore(asyncPersist = true)
        repeat(3) { writerQueue.flush() }
        assertTrue("expected ${file.name} to be persisted", file.isFile)
    }

    @Test
    fun d14VodTrackChoicesPersistAcrossDesktopRelaunch() = withHost { paths, prefs, host ->
        val scope = "iptv_series:src1:42"
        host.saveVodAudioPref(
            scope,
            MediaTrackOption(groupIndex = 1, trackIndex = 2, label = "Spanish", language = "spa", isSelected = true, trackType = 1, channelCount = 6),
        )
        host.saveVodSubtitlePref(
            scope,
            MediaTrackOption(groupIndex = 2, trackIndex = 0, label = "English", language = "en", isSelected = true, trackType = 3),
        )
        val live = host.getVodTrackPref(scope)
        assertNotNull("saved choice must be readable immediately (was the no-op default)", live)
        awaitFile(File(paths.rootDir, VodTrackPreferenceStore.FILE_NAME))

        val relaunched = WindowsStorePlatformHost(paths = paths, prefs = prefs).getVodTrackPref(scope)
        assertNotNull(relaunched)
        assertEquals("es", relaunched!!.audio?.language)
        assertEquals(6, relaunched.audio?.channelCount)
        assertEquals(SavedSubtitleMode.SELECTED, relaunched.subtitleMode)
        assertEquals("en", relaunched.subtitle?.language)
        assertFalse(File(paths.rootDir, VodTrackPreferenceStore.FILE_NAME).readText().contains("http"))
    }

    @Test
    fun d34VerifiedStreamStatsAreRecordedAndPersisted() = withHost { paths, prefs, host ->
        assertTrue(host.recordVerifiedStreamStats("ch1", "News One", 1920, 1080, 60, "HDR10"))
        assertFalse("unchanged re-observation is not re-written", host.recordVerifiedStreamStats("ch1", "News One", 1920, 1080, 60, "HDR10"))
        val snap = host.snapshotVerifiedStreamStats()
        assertEquals(1080, snap["ch1"]?.height)
        assertTrue(host.formatVerifiedBadge(snap.getValue("ch1")).isNotBlank())
        awaitFile(File(paths.rootDir, VerifiedStreamStatsStore.FILE_NAME))
        val reloaded = WindowsStorePlatformHost(paths = paths, prefs = prefs).readVerifiedStreamStats()
        assertEquals(60, reloaded["ch1"]?.fps)
    }

    private fun snapshot() = StartupCatalogSnapshot(
        version = StartupCatalogCache.CURRENT_VERSION,
        savedAtEpochSec = 1_700_000_000L,
        totalVisibleCount = 1,
        sources = listOf(CachedSourceSummary(id = "s1", name = "Home", sourceType = "M3U_PLAYLIST", classificationMode = "AUTO")),
        buckets = listOf("News"),
        channels = listOf(CachedChannelProjection(channelId = "c1", sourceId = "s1", title = "News One", bucket = "News")),
    )

    @Test
    fun d35StartupCatalogSnapshotIsSavedLoadedAndCleared() = withHost { paths, prefs, host ->
        val sync = WindowsSourceSyncPlatform(
            playbackActiveProvider = { false },
            runningRecordingsProvider = { false },
            startupCatalogStore = host.startupCatalogStore,
        )
        val (saved, stats) = sync.saveStartupCacheWithStats(snapshot())
        assertTrue("desktop must persist the snapshot (was always false)", saved)
        assertEquals(1, stats.channelCount)
        assertTrue(File(paths.cacheDir, StartupCatalogCache.FILE_NAME).isFile)

        val (loaded, loadStats) = host.loadStartupCatalog(enabled = true, parentalEnabled = false)
        assertEquals("c1", loaded?.channels?.single()?.channelId)
        assertTrue(loadStats.exists)

        val (disabled, disabledStats) = host.loadStartupCatalog(enabled = false, parentalEnabled = false)
        assertNull("disabled cache must not hydrate the UI", disabled)
        assertTrue("stats are still reported for the Settings row", disabledStats.exists)

        // Parental lock: the read deletes the file so locked channels never flash on launch.
        assertNull(host.loadStartupCatalog(enabled = true, parentalEnabled = true).first)
        assertFalse(File(paths.cacheDir, StartupCatalogCache.FILE_NAME).exists())

        assertTrue(sync.saveStartupCacheWithStats(snapshot()).first)
        sync.clearStartupCache()
        assertNull(host.loadStartupCatalog(enabled = true, parentalEnabled = false).first)

        // The Settings toggle (PREF_ENABLED=false) stops writes.
        prefs.edit { putBoolean(StartupCatalogCache.PREF_ENABLED, false) }
        assertFalse(sync.saveStartupCacheWithStats(snapshot()).first)
    }

    @Test
    fun d15SeamlessOnlyIsARealPolicyNotADeadPref() {
        val mode60 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 60f, 60)
        val mode24 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 24f, 24)
        val mode120 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 120f, 120)
        val mode24Interlaced = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 24f, 24, displayFlags = 0x2)
        val mode1080p24 = WindowsDisplayAfrManager.DisplayModeSpec(1920, 1080, 32, 24f, 24)

        assertTrue(WindowsDisplayAfrManager.isAfrEnabledForRequest(AfrMode.SEAMLESS_ONLY, AfrScope.ALL, isLiveStream = true))
        assertFalse(WindowsDisplayAfrManager.isAfrEnabledForRequest(AfrMode.OFF, AfrScope.ALL, isLiveStream = true))

        // 120 Hz already shows 23.976 without judder: Seamless Only keeps it, Always Match goes to 24 Hz.
        assertEquals(
            mode120,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(23.976f, mode120, mode120, listOf(mode120, mode60, mode24), seamlessOnly = true),
        )
        assertEquals(
            mode24,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(23.976f, mode120, mode120, listOf(mode120, mode60, mode24), seamlessOnly = false),
        )
        // Refresh-only switch at the baseline resolution; never a scan-type or resolution change.
        assertEquals(
            mode24,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(23.976f, mode60, mode60, listOf(mode60, mode24Interlaced, mode24, mode1080p24), seamlessOnly = true),
        )
        assertNull(
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(23.976f, mode60, mode60, listOf(mode60, mode24Interlaced, mode1080p24), seamlessOnly = true),
        )

        val applied = ArrayList<Int>()
        var active = mode60
        val backend = object : WindowsDisplayAfrManager.AfrDisplayBackend {
            override fun resolveDeviceName(window: java.awt.Window?): String = "\\\\.\\DISPLAY1"
            override fun getCurrentMode(deviceName: String?) = active
            override fun enumerateModes(deviceName: String?) = listOf(mode60, mode24)
            override fun applyMode(deviceName: String?, mode: WindowsDisplayAfrManager.DisplayModeSpec, cdsFlags: Int): Boolean {
                applied.add(mode.rawDmDisplayFrequency)
                active = mode
                return true
            }
            override fun restoreDefaultMode(deviceName: String?, baselineMode: WindowsDisplayAfrManager.DisplayModeSpec?): Boolean {
                active = baselineMode ?: mode60
                return true
            }
        }
        val manager = WindowsDisplayAfrManager(backend = backend, isWindowsHost = { true })
        try {
            // Default mode (Seamless Only) now actually switches a 60 Hz display for 23.976 fps content.
            assertTrue(
                manager.updateForPlayback(
                    WindowsDisplayAfrManager.AfrUpdateRequest(
                        afrMode = AfrMode.SEAMLESS_ONLY,
                        afrScope = AfrScope.ALL,
                        videoActive = true,
                        isLiveStream = true,
                        videoFpsFloat = 23.976f,
                    ),
                ),
            )
            assertEquals(listOf(24), applied)
            // ... and leaves a judder-free 60 Hz alone for 30 fps content.
            manager.restoreBaseline()
            applied.clear()
            assertFalse(
                manager.updateForPlayback(
                    WindowsDisplayAfrManager.AfrUpdateRequest(
                        afrMode = AfrMode.SEAMLESS_ONLY,
                        afrScope = AfrScope.ALL,
                        videoActive = true,
                        isLiveStream = true,
                        videoFpsFloat = 29.97f,
                    ),
                ),
            )
            assertTrue(applied.isEmpty())
        } finally {
            manager.close()
        }
    }

    @Test
    fun d13ExternalPlayerDiscoveryPrefersConfiguredThenMpvThenVlc() {
        val existing = HashSet<String>()
        val exists: (File) -> Boolean = { it.path in existing }
        val env = mapOf(
            "Path" to "C:\\Tools;C:\\Other",
            "ProgramFiles" to "C:\\Program Files",
            "ProgramFiles(x86)" to "C:\\Program Files (x86)",
        )
        assertNull(DesktopExternalPlayer.discover(null, DesktopOs.WINDOWS, env, exists) { null })

        val vlc = File(File(File("C:\\Program Files", "VideoLAN"), "VLC"), "vlc.exe").path
        existing += vlc
        assertEquals(
            DesktopExternalPlayer.Player(DesktopExternalPlayer.Kind.VLC, File(vlc)),
            DesktopExternalPlayer.discover(null, DesktopOs.WINDOWS, env, exists) { null },
        )

        // Registry App Paths entry for mpv wins over the VLC install (mpv forwards arbitrary headers).
        val mpvAppPath = "D:\\Apps\\mpv\\mpv.exe"
        existing += File(mpvAppPath).path
        assertEquals(
            DesktopExternalPlayer.Kind.MPV,
            DesktopExternalPlayer.discover(null, DesktopOs.WINDOWS, env, exists) { key -> if (key == "mpv.exe") "\"$mpvAppPath\"" else null }?.kind,
        )

        // An explicitly configured player beats discovery; unknown executables are ignored.
        assertEquals(
            File(vlc),
            DesktopExternalPlayer.discover(vlc, DesktopOs.WINDOWS, env, exists) { key -> if (key == "mpv.exe") mpvAppPath else null }?.executable,
        )
        existing += File("C:\\Tools\\notepad.exe").path
        assertEquals(
            DesktopExternalPlayer.Kind.VLC,
            DesktopExternalPlayer.discover("C:\\Tools\\notepad.exe", DesktopOs.WINDOWS, env, exists) { null }?.kind,
        )

        existing += File("/usr/bin", "mpv").path
        assertEquals(
            DesktopExternalPlayer.Kind.MPV,
            DesktopExternalPlayer.discover(null, DesktopOs.LINUX, mapOf("PATH" to "/usr/local/bin"), exists) { null }?.kind,
        )
    }

    // D-13 review: a batch wrapper would be run through cmd.exe, which re-parses the provider URL ("&", "|", "^").
    @Test
    fun d13WindowsExternalPlayerIgnoresBatchAndScriptWrappers() {
        val env = mapOf("Path" to "C:\\Tools")
        val existing = hashSetOf(
            File("C:\\Tools\\mpv.bat").path,
            File("C:\\Tools\\mpv.cmd").path,
            File("C:\\Tools\\vlc.ps1").path,
            File("D:\\Apps\\mpv\\mpv.cmd").path,
        )
        val exists: (File) -> Boolean = { it.path in existing }
        assertNull(DesktopExternalPlayer.kindFor(File("C:\\Tools\\mpv.bat"), DesktopOs.WINDOWS))
        assertNull(DesktopExternalPlayer.kindFor(File("C:\\Tools\\mpv.cmd"), DesktopOs.WINDOWS))
        assertNull(DesktopExternalPlayer.kindFor(File("C:\\Tools\\vlc.ps1"), DesktopOs.WINDOWS))
        assertNull(DesktopExternalPlayer.discover("C:\\Tools\\mpv.bat", DesktopOs.WINDOWS, env, exists) { null })
        assertNull(DesktopExternalPlayer.discover("C:\\Tools\\mpv.cmd", DesktopOs.WINDOWS, env, exists) { null })
        assertNull(DesktopExternalPlayer.discover("C:\\Tools\\vlc.ps1", DesktopOs.WINDOWS, env, exists) { null })
        // A registry App Paths value pointing at a script is not trusted either.
        assertNull(
            DesktopExternalPlayer.discover(null, DesktopOs.WINDOWS, env, exists) { key -> if (key == "mpv.exe") "D:\\Apps\\mpv\\mpv.cmd" else null },
        )
        // Real PE images still qualify (mpv ships mpv.com as its console launcher).
        assertEquals(DesktopExternalPlayer.Kind.MPV, DesktopExternalPlayer.kindFor(File("C:\\Tools\\mpv.com"), DesktopOs.WINDOWS))
        assertEquals(DesktopExternalPlayer.Kind.VLC, DesktopExternalPlayer.kindFor(File("C:\\Tools\\vlc.exe"), DesktopOs.WINDOWS))
        existing += File("C:\\Tools\\mpv.com").path
        assertEquals(
            DesktopExternalPlayer.Kind.MPV,
            DesktopExternalPlayer.discover("C:\\Tools\\mpv.com", DesktopOs.WINDOWS, env, exists) { null }?.kind,
        )
        // Non-Windows platforms exec argv directly (no shell re-parsing), so extensionless binaries remain valid.
        assertEquals(DesktopExternalPlayer.Kind.MPV, DesktopExternalPlayer.kindFor(File("/usr/bin/mpv"), DesktopOs.LINUX))
    }

    @Test
    fun d13ExternalPlayerGetsOriginalUrlAndHeadersViaPlayerFlags() {
        val request = ResolvedPlaybackRequest(
            url = "https://cdn.example.invalid/live/user/pass/101.ts",
            userAgent = "DialbirdTest/1.0",
            headers = mapOf(
                "Referer" to "https://portal.example.invalid/",
                "X-Token" to "abc,def",
                "Bad\nHeader" to "x",
            ),
        )
        val mpv = DesktopExternalPlayer.buildCommand(
            DesktopExternalPlayer.Player(DesktopExternalPlayer.Kind.MPV, File("mpv.exe")),
            request,
            "News \"One\"",
        )
        assertEquals(request.url, mpv.last())
        assertEquals("--", mpv[mpv.size - 2])
        assertTrue(mpv.contains("--no-ytdl"))
        assertTrue(mpv.contains("--load-scripts=no"))
        assertTrue(mpv.contains("--load-unsafe-playlists=no"))
        assertTrue(mpv.contains("--user-agent=DialbirdTest/1.0"))
        assertTrue(mpv.contains("--referrer=https://portal.example.invalid/"))
        assertTrue("commas inside a value must not split the header", mpv.contains("--http-header-fields-append=X-Token: abc,def"))
        assertTrue(mpv.contains("--force-media-title=News One"))
        assertFalse(mpv.any { it.contains("Bad") })
        assertFalse("never the loopback proxy URL", mpv.any { it.contains("127.0.0.1") })

        val vlc = DesktopExternalPlayer.buildCommand(
            DesktopExternalPlayer.Player(DesktopExternalPlayer.Kind.VLC, File("vlc.exe")),
            request,
            "News One",
        )
        assertEquals(listOf("vlc.exe", "--no-one-instance", request.url), vlc.take(3))
        assertTrue(vlc.contains(":http-user-agent=DialbirdTest/1.0"))
        assertTrue(vlc.contains(":http-referrer=https://portal.example.invalid/"))

        var started: List<String>? = null
        assertTrue(DesktopExternalPlayer.launch(mpv) { cmd -> started = cmd; dummyProcess() })
        assertEquals(mpv, started)
        assertFalse(DesktopExternalPlayer.launch(mpv) { throw java.io.IOException("not found") })
    }

    private fun dummyProcess(): Process = object : Process() {
        override fun getOutputStream() = java.io.OutputStream.nullOutputStream()
        override fun getInputStream() = java.io.InputStream.nullInputStream()
        override fun getErrorStream() = java.io.InputStream.nullInputStream()
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() = Unit
    }

    @Test
    fun d13ExternalHandOffValidatesDestinationLikeAndroid() {
        fun dns(vararg ips: String): (String) -> Array<InetAddress> = { _ -> ips.map { InetAddress.getByName(it) }.toTypedArray() }
        val lan = ResolvedPlaybackRequest(url = "http://192.168.1.50:5004/auto/v2.1", userAgent = "", allowPrivateLan = true)
        assertNull(DesktopExternalPlayer.validateDestination(lan, dns("192.168.1.50")))
        assertEquals(
            DesktopExternalPlayer.Block.BLOCKED_DESTINATION,
            DesktopExternalPlayer.validateDestination(lan.copy(allowPrivateLan = false), dns("192.168.1.50")),
        )
        assertEquals(
            DesktopExternalPlayer.Block.BLOCKED_DESTINATION,
            DesktopExternalPlayer.validateDestination(
                ResolvedPlaybackRequest(url = "http://metadata.example.invalid/latest", userAgent = ""),
                dns("169.254.169.254"),
            ),
        )
        assertEquals(
            DesktopExternalPlayer.Block.INVALID_STREAM,
            DesktopExternalPlayer.validateDestination(ResolvedPlaybackRequest(url = "file:///C:/secret.txt", userAgent = ""), dns()),
        )
        assertEquals(
            DesktopExternalPlayer.Block.INVALID_STREAM,
            DesktopExternalPlayer.validateDestination(ResolvedPlaybackRequest(url = "jellyfin:a1", userAgent = "", allowPrivateLan = true), dns()),
        )
        // D-08 native schemes the desktop engine plays are handed over as-is.
        assertNull(
            DesktopExternalPlayer.validateDestination(ResolvedPlaybackRequest(url = "udp://@239.0.0.1:1234", userAgent = ""), dns()),
        )
        assertTrue(DesktopExternalPlayer.DisclosureGate.allows(true))
        assertFalse(DesktopExternalPlayer.DisclosureGate.allows(false))
    }

    @Test
    fun d38GlobalMediaKeysAreClaimedOnlyWhilePlaying() {
        val calls = ArrayList<Boolean>()
        var closed = false
        val keys = DesktopGlobalMediaKeys(
            object : DesktopGlobalMediaKeys.Backend {
                override fun setRegistered(registered: Boolean) {
                    calls += registered
                }
                override fun close() {
                    closed = true
                }
            },
        )
        val playing = PlayerSlotState(slotId = 0, status = SlotPlaybackStatus.READY, playWhenReady = true, isPlaying = true)
        val buffering = playing.copy(status = SlotPlaybackStatus.BUFFERING, isPlaying = false)
        val paused = playing.copy(playWhenReady = false, isPlaying = false)
        // Hide-to-tray stop (D-16): the engine slot is stopped while the UI still shows an open, un-paused player.
        val suspendedByTray = playing.copy(status = SlotPlaybackStatus.IDLE, playWhenReady = false, isPlaying = false)
        val ended = playing.copy(status = SlotPlaybackStatus.ENDED, isPlaying = false)
        val failed = playing.copy(status = SlotPlaybackStatus.ERROR, isPlaying = false)
        assertTrue(DesktopGlobalMediaKeys.isSlotActivelyPlaying(playing, isPaused = false))
        assertTrue(DesktopGlobalMediaKeys.isSlotActivelyPlaying(buffering, isPaused = false))
        assertFalse(DesktopGlobalMediaKeys.isSlotActivelyPlaying(playing, isPaused = true))
        assertFalse(DesktopGlobalMediaKeys.isSlotActivelyPlaying(paused, isPaused = false))
        assertFalse(DesktopGlobalMediaKeys.isSlotActivelyPlaying(suspendedByTray, isPaused = false))
        assertFalse(DesktopGlobalMediaKeys.isSlotActivelyPlaying(ended, isPaused = false))
        assertFalse(DesktopGlobalMediaKeys.isSlotActivelyPlaying(failed, isPaused = false))
        assertFalse(DesktopGlobalMediaKeys.isSlotActivelyPlaying(null, isPaused = false))

        assertTrue(DesktopGlobalMediaKeys.shouldHoldMediaKeys(isSinglePlayerOpen = true, isCasting = false, isActivelyPlaying = true))
        assertFalse(DesktopGlobalMediaKeys.shouldHoldMediaKeys(isSinglePlayerOpen = false, isCasting = false, isActivelyPlaying = true))
        assertFalse(DesktopGlobalMediaKeys.shouldHoldMediaKeys(isSinglePlayerOpen = true, isCasting = true, isActivelyPlaying = true))
        // An open but paused or tray-suspended player releases the keys to other media apps.
        for (slot in listOf(paused, suspendedByTray, ended, failed)) {
            assertFalse(
                DesktopGlobalMediaKeys.shouldHoldMediaKeys(
                    isSinglePlayerOpen = true,
                    isCasting = false,
                    isActivelyPlaying = DesktopGlobalMediaKeys.isSlotActivelyPlaying(slot, isPaused = false),
                ),
            )
        }
        assertFalse(
            DesktopGlobalMediaKeys.shouldHoldMediaKeys(
                isSinglePlayerOpen = true,
                isCasting = false,
                isActivelyPlaying = DesktopGlobalMediaKeys.isSlotActivelyPlaying(playing, isPaused = true),
            ),
        )
        // Hidden to the tray: a stopped/paused player cannot be restarted by a media button; running background audio can be driven.
        assertFalse(DesktopGlobalMediaKeys.allowsStartFromMediaButton(windowVisible = false, isActivelyPlaying = false))
        assertTrue(DesktopGlobalMediaKeys.allowsStartFromMediaButton(windowVisible = false, isActivelyPlaying = true))
        assertTrue(DesktopGlobalMediaKeys.allowsStartFromMediaButton(windowVisible = true, isActivelyPlaying = false))

        keys.setActive(true)
        keys.setActive(true)
        assertTrue(keys.isActive)
        keys.setActive(false)
        keys.setActive(false)
        assertEquals(listOf(true, false), calls)
        keys.close()
        keys.setActive(true)
        assertEquals("no registration after close", listOf(true, false), calls)
        assertTrue(closed)

        assertEquals(
            listOf(0xB3, 0xB2, 0xB0, 0xB1),
            DesktopMediaKeys.ALL,
        )
        // No backend (non-Windows): harmless no-op.
        DesktopGlobalMediaKeys(null).apply { setActive(true); assertFalse(isActive); close() }
    }

    @Test
    fun d38SystemMediaSessionPublishesStateAndRoutesButtons() {
        assertEquals(WindowsSystemMediaControls.Button.PLAY, WindowsSystemMediaControls.buttonFor(0))
        assertEquals(WindowsSystemMediaControls.Button.PAUSE, WindowsSystemMediaControls.buttonFor(1))
        assertEquals(WindowsSystemMediaControls.Button.STOP, WindowsSystemMediaControls.buttonFor(2))
        assertEquals(WindowsSystemMediaControls.Button.NEXT, WindowsSystemMediaControls.buttonFor(6))
        assertEquals(WindowsSystemMediaControls.Button.PREVIOUS, WindowsSystemMediaControls.buttonFor(7))
        assertEquals(WindowsSystemMediaControls.Button.OTHER, WindowsSystemMediaControls.buttonFor(3))
        assertEquals(3, WindowsSystemMediaControls.playbackStatusFor(WindowsSystemMediaControls.MediaState(active = true, isPlaying = true)))
        assertEquals(4, WindowsSystemMediaControls.playbackStatusFor(WindowsSystemMediaControls.MediaState(active = true, isPlaying = false)))
        assertEquals(0, WindowsSystemMediaControls.playbackStatusFor(WindowsSystemMediaControls.MediaState(active = false)))

        val applied = ArrayList<WindowsSystemMediaControls.MediaState>()
        val pressed = ArrayList<WindowsSystemMediaControls.Button>()
        var attachedTo = 0L
        var buttonSink: ((Int) -> Unit)? = null
        var created = 0
        var closedCount = 0
        val controls = WindowsSystemMediaControls(
            onButton = { pressed += it },
            backendFactory = {
                created++
                object : WindowsSystemMediaControls.Backend {
                    override fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean {
                        attachedTo = hwnd
                        buttonSink = onButton
                        return true
                    }
                    override fun apply(state: WindowsSystemMediaControls.MediaState) {
                        applied += state
                    }
                    override fun close() {
                        closedCount++
                    }
                }
            },
        )
        try {
            // Nothing is created until a player is open on a real window.
            controls.updateHandle(0L, WindowsSystemMediaControls.MediaState(active = true, title = "News One"))
            controls.updateHandle(42L, WindowsSystemMediaControls.MediaState(active = false))
            controls.awaitIdle()
            assertEquals(0, created)
            assertFalse(controls.isBackendAttached)

            val playing = WindowsSystemMediaControls.MediaState(active = true, title = "News One", subtitle = "Evening News", isPlaying = true, canSkip = true)
            controls.updateHandle(42L, playing)
            controls.updateHandle(42L, playing)
            controls.awaitIdle()
            assertEquals(1, created)
            assertEquals(42L, attachedTo)
            assertTrue(controls.isBackendAttached)
            assertEquals("duplicate states are not re-published", listOf(playing), applied)

            // HWND change re-binds SMTC cleanly (closes old backend, attaches new HWND, re-publishes state)
            controls.updateHandle(99L, playing)
            controls.awaitIdle()
            assertEquals(2, created)
            assertEquals(1, closedCount)
            assertEquals(99L, attachedTo)
            assertTrue(controls.isBackendAttached)

            buttonSink!!(1)
            buttonSink!!(6)
            assertEquals(listOf(WindowsSystemMediaControls.Button.PAUSE, WindowsSystemMediaControls.Button.NEXT), pressed)
        } finally {
            controls.close()
        }
        assertFalse(controls.isBackendAttached)
        assertEquals("closing clears the OS media session", WindowsSystemMediaControls.MediaState(active = false), applied.last())

        var attachCloses = 0
        val throwsDuringAttach = WindowsSystemMediaControls(
            onButton = {},
            backendFactory = {
                object : WindowsSystemMediaControls.Backend {
                    override fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean = error("partial attach")
                    override fun apply(state: WindowsSystemMediaControls.MediaState) = Unit
                    override fun close() { attachCloses++ }
                }
            },
        )
        throwsDuringAttach.updateHandle(42L, WindowsSystemMediaControls.MediaState(active = true))
        throwsDuringAttach.awaitIdle()
        throwsDuringAttach.close()
        assertEquals(1, attachCloses)

        // A native failure disables the bridge for the session instead of throwing into the UI.
        var failingCreated = 0
        val failing = WindowsSystemMediaControls(
            onButton = {},
            backendFactory = {
                failingCreated++
                object : WindowsSystemMediaControls.Backend {
                    override fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean = true
                    override fun apply(state: WindowsSystemMediaControls.MediaState) = throw IllegalStateException("boom")
                    override fun close() = Unit
                }
            },
        )
        failing.updateHandle(7L, WindowsSystemMediaControls.MediaState(active = true, isPlaying = true))
        failing.updateHandle(7L, WindowsSystemMediaControls.MediaState(active = true, isPlaying = false))
        failing.awaitIdle()
        assertEquals(1, failingCreated)
        failing.close()
    }
}
