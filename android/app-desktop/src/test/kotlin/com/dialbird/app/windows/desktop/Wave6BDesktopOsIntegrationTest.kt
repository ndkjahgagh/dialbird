package com.dialbird.app.windows.desktop

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.sun.jna.Pointer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Wave6BDesktopOsIntegrationTest {

    @Test
    fun activePlaybackReacquiresAnExitedPowerHelper() {
        var alive = false
        var calls = 0
        val backend = object : DesktopPowerInhibitor.PowerInhibitorBackend {
            override fun isAlive() = alive
            override fun acquire(): Boolean {
                calls++
                alive = true
                return true
            }
            override fun release() { alive = false }
        }
        val inhibitor = DesktopPowerInhibitor(os = DesktopOs.LINUX, backend = backend)
        try {
            inhibitor.setPlaybackActive(true)
            inhibitor.setPlaybackActive(true)
            assertEquals(1, calls)
            alive = false
            inhibitor.setPlaybackActive(true)
            assertEquals(2, calls)
        } finally {
            inhibitor.close()
        }
    }

    @Test
    fun desktopHostsReportSupportsJellyfinFfmpegAudioTrueAndGateEspnClient() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-wave6b-hosts-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val rawEngine = LibMpvPlaybackEngine(paths = paths)
            val desktopEngine = DesktopPlaybackEngine(rawEngine)
            try {
                assertTrue(desktopEngine.supportsJellyfinFfmpegAudio())
            } finally {
                desktopEngine.shutdown()
            }

            var sportsEnabled = false
            val delegateCalls = AtomicInteger(0)
            val gatedFetcher = createDesktopEspnFetcher(
                httpClient = IptvHttpClient(),
                isSportsModuleEnabled = { sportsEnabled },
                delegateFactory = {
                    EspnFetcher { _, _, _, _, _ ->
                        delegateCalls.incrementAndGet()
                        EspnFetchSnapshot(
                            scoreboardEventsByLeague = mapOf("nfl" to emptyList()),
                            teamSchedules = emptyMap(),
                            allEvents = emptyList(),
                            scoresStale = false,
                            lastSuccessEpochSec = 1234.0,
                        )
                    }
                },
            )

            val disabledSnap = gatedFetcher.fetchMyTeamsAndLeague(emptyList(), null, emptyList(), false, emptySet())
            assertEquals(0, delegateCalls.get())
            assertTrue(disabledSnap.scoreboardEventsByLeague.isEmpty())
            assertEquals(0.0, disabledSnap.lastSuccessEpochSec, 0.001)

            sportsEnabled = true
            val enabledSnap = gatedFetcher.fetchMyTeamsAndLeague(emptyList(), null, emptyList(), false, emptySet())
            assertEquals(1, delegateCalls.get())
            assertTrue("nfl" in enabledSnap.scoreboardEventsByLeague)
            assertEquals(1234.0, enabledSnap.lastSuccessEpochSec, 0.001)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun powerInhibitorTransitionsCleanlyAcrossWindowsMacOsAndLinux() {
        // Windows SetThreadExecutionState state transitions
        val winCalls = CopyOnWriteArrayList<Int>()
        val winBackend = DesktopPowerInhibitor.WindowsPowerInhibitorBackend { flags ->
            winCalls.add(flags)
            1
        }
        val winInhibitor = DesktopPowerInhibitor(os = DesktopOs.WINDOWS, backend = winBackend)
        winInhibitor.setPlaybackActive(false) // No-op when not inhibited
        assertTrue(winCalls.isEmpty())
        winInhibitor.setPlaybackActive(true)
        winInhibitor.setPlaybackActive(true) // Idempotent
        assertEquals(1, winCalls.size)
        assertEquals(
            DesktopPowerInhibitor.ES_CONTINUOUS or
                DesktopPowerInhibitor.ES_DISPLAY_REQUIRED or
                DesktopPowerInhibitor.ES_SYSTEM_REQUIRED,
            winCalls[0],
        )
        winInhibitor.setPlaybackActive(false)
        assertEquals(2, winCalls.size)
        assertEquals(DesktopPowerInhibitor.ES_CONTINUOUS, winCalls[1])
        // System-only wake (hidden-to-tray background audio) omits ES_DISPLAY_REQUIRED
        winInhibitor.setPlaybackActive(displayActive = false, systemActive = true)
        assertEquals(3, winCalls.size)
        assertEquals(
            DesktopPowerInhibitor.ES_CONTINUOUS or DesktopPowerInhibitor.ES_SYSTEM_REQUIRED,
            winCalls[2],
        )
        winInhibitor.close()

        // macOS caffeinate child process lifecycle
        val macCommands = ArrayList<List<String>>()
        val macProc = FakeProcess(stayAlive = true, exitCode = 0)
        val macInhibitor = DesktopPowerInhibitor(
            os = DesktopOs.MACOS,
            backend = DesktopPowerInhibitor.MacOsCaffeinateBackend(
                pidProvider = { 4242L },
                processStarter = { cmd ->
                    macCommands.add(cmd)
                    macProc
                },
            ),
        )
        macInhibitor.acquire()
        assertTrue(macInhibitor.isInhibited)
        assertEquals(listOf("caffeinate", "-disu", "-w", "4242"), macCommands.single())
        macInhibitor.release()
        assertFalse(macInhibitor.isInhibited)
        assertTrue(macProc.destroyed)
        macInhibitor.close()

        // Linux long-lived inhibitor: systemd-inhibit fails -> falls back to persistent python3 D-Bus helper with READY handshake
        val linuxCommands = ArrayList<List<String>>()
        lateinit var pythonProc: FakeProcess
        val linuxInhibitor = DesktopPowerInhibitor(
            os = DesktopOs.LINUX,
            backend = DesktopPowerInhibitor.LinuxPowerInhibitorBackend(
                processStarter = { cmd ->
                    linuxCommands.add(cmd)
                    when (cmd.first()) {
                        "systemd-inhibit" -> FakeProcess(stayAlive = false, exitCode = 1)
                        "python3" -> FakeProcess(
                            stayAlive = true,
                            exitCode = 0,
                            stdout = "READY\n",
                            exitOnStdinClose = true,
                        ).also { pythonProc = it }
                        else -> FakeProcess(stayAlive = false, exitCode = 1)
                    }
                },
            ),
        )
        linuxInhibitor.acquire()
        assertTrue(linuxInhibitor.isInhibited)
        assertTrue(linuxCommands.any { it.first() == "python3" })
        assertFalse("Must never invoke broken short-lived gdbus ScreenSaver.Inhibit", linuxCommands.any { it.first() == "gdbus" })
        linuxInhibitor.release()
        assertFalse(linuxInhibitor.isInhibited)
        assertTrue("stdin EOF must close Python helper cleanly before SIGTERM", pythonProc.stdinClosed)
        assertFalse("Clean stdin-EOF exit must not require SIGTERM destroy()", pythonProc.destroyed)
        linuxInhibitor.close()

        // H39: When systemd-inhibit succeeds for DISPLAY_AND_SYSTEM, the Python session-bus inhibitor MUST ALSO start
        // (GNOME ignores logind idle inhibitors) and BOTH must be stopped cleanly on release().
        val dualCommands = ArrayList<List<String>>()
        lateinit var dualSystemdProc: FakeProcess
        lateinit var dualPythonProc: FakeProcess
        val dualLinuxInhibitor = DesktopPowerInhibitor(
            os = DesktopOs.LINUX,
            backend = DesktopPowerInhibitor.LinuxPowerInhibitorBackend(
                processStarter = { cmd ->
                    dualCommands.add(cmd)
                    when (cmd.first()) {
                        "systemd-inhibit" -> FakeProcess(
                            stayAlive = true,
                            exitCode = 0,
                            stdout = "READY\n",
                            exitOnStdinClose = true,
                        ).also { dualSystemdProc = it }
                        "python3" -> FakeProcess(
                            stayAlive = true,
                            exitCode = 0,
                            stdout = "READY\n",
                            exitOnStdinClose = true,
                        ).also { dualPythonProc = it }
                        else -> FakeProcess(stayAlive = false, exitCode = 1)
                    }
                },
            ),
        )
        dualLinuxInhibitor.acquire()
        assertTrue(dualLinuxInhibitor.isInhibited)
        assertTrue(dualCommands.any { it.first() == "systemd-inhibit" })
        assertTrue(dualCommands.any { it.first() == "python3" })
        dualLinuxInhibitor.release()
        assertFalse(dualLinuxInhibitor.isInhibited)
        assertTrue(dualSystemdProc.stdinClosed)
        assertTrue(dualPythonProc.stdinClosed)
        dualLinuxInhibitor.close()

        // H38: Saved recording keep-awake inhibits display (when visible) and system sleep.
        val idleState = MainUiState()
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(idleState, emptyMap(), savedRecordingKeepAwake = false))
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSleep(idleState, emptyMap(), windowVisible = true, savedRecordingKeepAwake = true))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(idleState, emptyMap(), windowVisible = false, savedRecordingKeepAwake = true))
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(idleState, emptyMap(), savedRecordingKeepAwake = true))
    }

    @Test
    fun shouldInhibitDesktopSleepTracksPlaybackPauseCastAndMultiView() {
        val ch = ChannelEntity(channelId = "ch1", sourceId = "src1", title = "ESPN", streamRef = "http://x")
        val activeSlot0 = mapOf(
            0 to PlayerSlotState(
                slotId = 0,
                status = SlotPlaybackStatus.READY,
                playWhenReady = true,
                isPlaying = true,
                hasMediaItem = true,
            ),
        )
        val bufferingSlot0 = mapOf(
            0 to PlayerSlotState(
                slotId = 0,
                status = SlotPlaybackStatus.BUFFERING,
                playWhenReady = true,
                isPlaying = false,
                hasMediaItem = true,
            ),
        )
        val endedSlot0 = mapOf(
            0 to PlayerSlotState(
                slotId = 0,
                status = SlotPlaybackStatus.ENDED,
                playWhenReady = true,
                isPlaying = false,
                hasMediaItem = true,
            ),
        )
        val errorSlot0 = mapOf(
            0 to PlayerSlotState(
                slotId = 0,
                status = SlotPlaybackStatus.ERROR,
                playWhenReady = true,
                isPlaying = false,
                hasMediaItem = true,
            ),
        )
        val playingSingle = MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, isPaused = false))
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSleep(playingSingle, activeSlot0))
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSleep(playingSingle, bufferingSlot0))
        assertFalse("ENDED VOD must not hold display awake", DesktopPowerInhibitor.shouldInhibitDesktopSleep(playingSingle, endedSlot0))
        assertFalse("ERROR VOD must not hold display awake", DesktopPowerInhibitor.shouldInhibitDesktopSleep(playingSingle, errorSlot0))
        assertFalse("Idle/missing slot must not hold display awake", DesktopPowerInhibitor.shouldInhibitDesktopSleep(playingSingle, emptyMap()))
        // Hidden to tray with background live audio: display can sleep, system stays awake
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(playingSingle, activeSlot0, windowVisible = false))
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(playingSingle, activeSlot0))

        val pausedSingle = MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, isPaused = true))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(pausedSingle, activeSlot0))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(pausedSingle, activeSlot0))

        val castingSingle = playingSingle.copy(cast = CastSessionUiState(connectionState = CastConnectionState.CONNECTED))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(castingSingle, activeSlot0))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(castingSingle, activeSlot0))

        val multiViewPlaying = MainUiState(
            activeSection = NavSection.MULTI_VIEW,
            multiView = MultiViewUiState(tileChannels = listOf(ch)),
        )
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSleep(multiViewPlaying, activeSlot0))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(multiViewPlaying, emptyMap()))
    }

    @Test
    fun windowsDisplayAfrMatchesDiscreteRatesAndRestoresBaseline() {
        val mode60 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 60f, 60)
        val mode59 = WindowsDisplayAfrManager.DisplayModeSpec(
            3840,
            2160,
            32,
            WindowsDisplayAfrManager.normalizeWin32FrequencyHz(59),
            59,
        )
        val mode50 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 50f, 50)
        val mode24 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 24f, 24)
        val mode23 = WindowsDisplayAfrManager.DisplayModeSpec(
            3840,
            2160,
            32,
            WindowsDisplayAfrManager.normalizeWin32FrequencyHz(23),
            23,
        )

        // 23.976 prefers exact 23.976 when available, or falls back to 24Hz within 0.11% tolerance
        assertEquals(
            mode23,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(
                videoFpsFloat = 23.976f,
                baselineMode = mode60,
                supportedModes = listOf(mode60, mode50, mode24, mode23),
            ),
        )
        assertEquals(
            mode24,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(
                videoFpsFloat = 23.976f,
                baselineMode = mode60,
                supportedModes = listOf(mode60, mode50, mode24),
            ),
        )
        // 59.94 -> 60 when 59.94 omitted, 50 -> 50, 25 -> 50
        assertEquals(
            mode60,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(
                videoFpsFloat = 59.94f,
                baselineMode = mode50,
                supportedModes = listOf(mode60, mode50, mode24),
            ),
        )
        assertEquals(
            mode50,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(
                videoFpsFloat = 50f,
                baselineMode = mode60,
                supportedModes = listOf(mode60, mode50, mode24),
            ),
        )
        assertEquals(
            mode50,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(
                videoFpsFloat = 25f,
                baselineMode = mode60,
                supportedModes = listOf(mode60, mode50, mode24),
            ),
        )
        assertEquals(
            mode59,
            WindowsDisplayAfrManager.selectBestWindowsAfrMode(
                videoFpsFloat = 29.97f,
                baselineMode = mode60,
                supportedModes = listOf(mode60, mode59, mode50),
            ),
        )

        // End-to-end manager lifecycle with fake Win32 backend & preference guard
        val applied = ArrayList<Pair<Int, Int>>()
        var restored = 0
        var activeMode = mode60
        val fakeBackend = object : WindowsDisplayAfrManager.AfrDisplayBackend {
            override fun resolveDeviceName(window: java.awt.Window?): String = "\\\\.\\DISPLAY1"
            override fun getCurrentMode(deviceName: String?) = activeMode
            override fun enumerateModes(deviceName: String?) = listOf(mode60, mode50, mode24)
            override fun applyMode(deviceName: String?, mode: WindowsDisplayAfrManager.DisplayModeSpec, cdsFlags: Int): Boolean {
                applied.add(mode.rawDmDisplayFrequency to cdsFlags)
                activeMode = mode
                return true
            }
            override fun restoreDefaultMode(deviceName: String?, baselineMode: WindowsDisplayAfrManager.DisplayModeSpec?): Boolean {
                restored++
                activeMode = baselineMode ?: mode60
                return true
            }
        }
        val manager = WindowsDisplayAfrManager(backend = fakeBackend, isWindowsHost = { true })

        // SEAMLESS_ONLY (D-15): VOD scope excludes live; see V343DesktopPlayerHooksTest for the seamless policy
        assertFalse(
            manager.updateForPlayback(
                WindowsDisplayAfrManager.AfrUpdateRequest(
                    afrMode = AfrMode.SEAMLESS_ONLY,
                    afrScope = AfrScope.VOD_ONLY,
                    videoActive = true,
                    isLiveStream = true,
                    videoFpsFloat = 23.976f,
                ),
            ),
        )
        assertTrue(applied.isEmpty())

        // ALWAYS_MATCH switches to 24Hz with CDS_FULLSCREEN
        assertTrue(
            manager.updateForPlayback(
                WindowsDisplayAfrManager.AfrUpdateRequest(
                    afrMode = AfrMode.ALWAYS_MATCH,
                    afrScope = AfrScope.VOD_ONLY,
                    videoActive = true,
                    isLiveStream = false,
                    videoFpsFloat = 23.976f,
                ),
            ),
        )
        assertEquals(listOf(24 to WindowsDisplayAfrManager.CDS_FULLSCREEN), applied)
        assertEquals(mode24, manager.currentAppliedMode())
        assertEquals(mode60, manager.currentBaselineMode())

        // A channel change reports no rate until the new picture is decoded
        for (fps in listOf(0f, 23.976f)) {
            assertFalse(
                manager.updateForPlayback(
                    WindowsDisplayAfrManager.AfrUpdateRequest(
                        afrMode = AfrMode.ALWAYS_MATCH,
                        afrScope = AfrScope.VOD_ONLY,
                        videoActive = true,
                        isLiveStream = false,
                        videoFpsFloat = fps,
                    ),
                ),
            )
        }
        assertEquals(0, restored)
        assertEquals(1, applied.size)

        // Stopping playback restores baseline cleanly
        assertFalse(
            manager.updateForPlayback(
                WindowsDisplayAfrManager.AfrUpdateRequest(
                    afrMode = AfrMode.ALWAYS_MATCH,
                    afrScope = AfrScope.VOD_ONLY,
                    videoActive = false,
                    isLiveStream = false,
                    videoFpsFloat = 0f,
                ),
            ),
        )
        assertEquals(1, restored)
        assertEquals(mode60, activeMode)
        assertNull(manager.currentAppliedMode())
        manager.close()
    }

    @Test
    fun taskbarProgressBridgeComputesStatesAndDispatchesComSafely() {
        // Taskbar progress computation: VOD download, playback, DVR, paused, idle
        val dlState = MainUiState(
            vodDownloads = listOf(
                VodDownloadEntity(
                    downloadId = "d1",
                    sourceId = "s1",
                    itemKind = "movie",
                    itemId = "m1",
                    title = "Movie",
                    streamRef = "http://x/m.mp4",
                    localPath = "m.mp4",
                    status = VodDownloadEntity.STATUS_DOWNLOADING,
                    bytesDownloaded = 250L,
                    totalBytes = 1000L,
                ),
            ),
        )
        assertEquals(
            WindowsMediaAndTaskbarBridge.TaskbarProgressState(
                WindowsMediaAndTaskbarBridge.TaskbarProgressFlag.NORMAL,
                250L,
                1000L,
            ),
            WindowsMediaAndTaskbarBridge.computeDesktopTaskbarProgress(dlState, 0L, 0L, 100L),
        )

        val mixed = dlState.copy(vodDownloads = dlState.vodDownloads +
            dlState.vodDownloads.single().copy(downloadId = "other", bytesDownloaded = 900, totalBytes = -1))
        assertEquals(
            WindowsMediaAndTaskbarBridge.TaskbarProgressState(WindowsMediaAndTaskbarBridge.TaskbarProgressFlag.INDETERMINATE),
            WindowsMediaAndTaskbarBridge.computeDesktopTaskbarProgress(mixed, 0L, 0L, 100L),
        )

        val vodPlayState = MainUiState(
            singlePlayer = ActivePlaybackState(
                isSinglePlayerOpen = true,
                isLiveStream = false,
                isPaused = false,
            ),
        )
        assertEquals(
            WindowsMediaAndTaskbarBridge.TaskbarProgressState(
                WindowsMediaAndTaskbarBridge.TaskbarProgressFlag.NORMAL,
                30_000L,
                120_000L,
            ),
            WindowsMediaAndTaskbarBridge.computeDesktopTaskbarProgress(vodPlayState, 30_000L, 120_000L, 100L),
        )
        assertEquals(
            WindowsMediaAndTaskbarBridge.TaskbarProgressState(
                WindowsMediaAndTaskbarBridge.TaskbarProgressFlag.PAUSED,
                30_000L,
                120_000L,
            ),
            WindowsMediaAndTaskbarBridge.computeDesktopTaskbarProgress(
                vodPlayState.copy(singlePlayer = vodPlayState.singlePlayer.copy(isPaused = true)),
                30_000L,
                120_000L,
                100L,
            ),
        )

        val dvrState = MainUiState(
            recordings = listOf(
                Recording(
                    id = "r1",
                    channelId = "c1",
                    sourceId = "s1",
                    channelTitle = "NBC",
                    groupKey = "News",
                    feedKey = "nbc",
                    title = "News",
                    startMs = 1_000_000L,
                    endMs = 2_000_000L,
                    status = Recording.ACTIVE,
                ),
            ),
        )
        assertEquals(
            WindowsMediaAndTaskbarBridge.TaskbarProgressState(
                WindowsMediaAndTaskbarBridge.TaskbarProgressFlag.NORMAL,
                400_000L,
                1_000_000L,
            ),
            WindowsMediaAndTaskbarBridge.computeDesktopTaskbarProgress(dvrState, 0L, 0L, nowSec = 1400L),
        )

        // COM backend STA invocation verification
        val comCalls = CopyOnWriteArrayList<String>()
        val comLatch = CountDownLatch(2)
        val comBackend = WindowsMediaAndTaskbarBridge.Win32ComTaskbarProgressBackend(
            comBridge = object : WindowsMediaAndTaskbarBridge.Win32ComTaskbarProgressBackend.ComTaskbarInvoker {
                override fun init(): Boolean {
                    comCalls.add("init")
                    return true
                }
                override fun setProgressState(hwnd: Pointer, flags: Int) {
                    comCalls.add("state:$flags")
                    comLatch.countDown()
                }
                override fun setProgressValue(hwnd: Pointer, completed: Long, total: Long) {
                    comCalls.add("value:$completed/$total")
                    comLatch.countDown()
                }
                override fun release() {
                    comCalls.add("release")
                }
            },
        )
        comBackend.apply(
            Pointer.createConstant(0x1234L),
            WindowsMediaAndTaskbarBridge.TaskbarProgressState(
                WindowsMediaAndTaskbarBridge.TaskbarProgressFlag.NORMAL,
                40L,
                100L,
            ),
        )
        assertTrue(comLatch.await(2, TimeUnit.SECONDS))
        comBackend.close()
        assertEquals(listOf("init", "state:2", "value:40/100", "release"), comCalls)
    }

    @Test
    fun wheelVolumeIdleCursorSingleInstanceAndTrayBehaveCleanly() {
        val tempDir = Files.createTempDirectory("dialbird-wave6b-polish-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val engine = LibMpvPlaybackEngine(paths = paths)
            val bridge = WindowsPlatformUiBridge(
                localeHost = WindowsLocaleHost(prefs) {},
                playbackEngine = engine,
                initialDirProvider = { paths.recordingsDir },
                prefs = prefs,
            )
            try {
                assertEquals(1.0f, bridge.getMediaVolumeFraction(), 0.001f)
                // Scroll down (-5%), clamped
                val afterDown = adjustVolumeFromWheelDelta(1.0f, bridge)!!
                assertEquals(0.95f, afterDown, 0.001f)
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (prefs.getInt(WindowsPlatformUiBridge.PREF_DESKTOP_VOLUME_PERCENT, -1) != 95 && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                assertEquals(95, prefs.getInt(WindowsPlatformUiBridge.PREF_DESKTOP_VOLUME_PERCENT, -1))
                // Scroll up (+5%), clamped at 1.0f
                assertEquals(1.0f, adjustVolumeFromWheelDelta(-1.0f, bridge)!!, 0.001f)
                assertEquals(1.0f, adjustVolumeFromWheelDelta(-1.0f, bridge)!!, 0.001f)

                bridge.setMediaVolumeFraction(0.40f)
                assertTrue(bridge.toggleMuteSlot(0))
                assertFalse(bridge.toggleMuteSlot(0))
                assertEquals(0.40f, bridge.getMediaVolumeFraction(), 0.001f)
            } finally {
                bridge.close()
                engine.shutdown()
            }

            // IdleCursorController ~3s auto-hide and immediate restore
            var clock = 10_000L
            val cursorCtrl = IdleCursorController(idleTimeoutMs = 3_000L, nowMs = { clock })
            assertFalse(cursorCtrl.updatePlaybackContext(fullscreen = true, playbackActive = true, timestampMs = clock))
            clock += 2_900L
            assertFalse(cursorCtrl.evaluate(clock))
            clock += 100L
            assertTrue(cursorCtrl.evaluate(clock))
            // Mouse motion restores immediately
            assertTrue(cursorCtrl.onUserActivity(clock))
            assertFalse(cursorCtrl.isCursorHidden)
            // Exit fullscreen restores immediately
            clock += 3_500L
            assertTrue(cursorCtrl.evaluate(clock))
            assertFalse(cursorCtrl.updatePlaybackContext(fullscreen = false, playbackActive = true, timestampMs = clock))
            assertFalse(cursorCtrl.isCursorHidden)

            // Single-instance lock + loopback wakeup socket
            val raisedLatch = CountDownLatch(1)
            val lockRoot = File(tempDir, "single-instance")
            val primary = DesktopSingleInstanceCoordinator.acquireOrSignalExistingResult(
                rootDir = lockRoot,
                onRaiseRequested = { raisedLatch.countDown() },
            )
            assertTrue("Unexpected result: $primary", primary is DesktopSingleInstanceCoordinator.AcquireResult.Acquired)
            (primary as DesktopSingleInstanceCoordinator.AcquireResult.Acquired).coordinator.use {
                val secondary = DesktopSingleInstanceCoordinator.acquireOrSignalExistingResult(
                    rootDir = lockRoot,
                    onRaiseRequested = {},
                )
                assertEquals(
                    "Second instance must signal the first and exit",
                    DesktopSingleInstanceCoordinator.AcquireResult.SignaledExisting,
                    secondary,
                )
                assertTrue("Primary instance must receive wakeup raise signal", raisedLatch.await(2, TimeUnit.SECONDS))
            }
            assertFalse(File(lockRoot, "desktop-ui.wakeup").exists())

            // Tray close behavior and graceful fallback when SystemTray is unsupported
            assertEquals(
                DesktopTrayManager.CloseBehavior.HIDE_TO_TRAY,
                DesktopTrayManager.resolveWindowCloseBehavior(trayInstalled = true, closeToTrayEnabled = true),
            )
            assertEquals(
                DesktopTrayManager.CloseBehavior.EXIT_APP,
                DesktopTrayManager.resolveWindowCloseBehavior(trayInstalled = false, closeToTrayEnabled = true),
            )
            val unsupportedTray = DesktopTrayManager(prefs = prefs, isTraySupportedProvider = { false })
            assertFalse(unsupportedTray.install({}, {}, {}, {}))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun packagedNoticesMatchTheSettingsReaderAndHostInventory() {
        val resource = "licenses/THIRD-PARTY-NOTICES.txt"
        val staged = File(checkNotNull(System.getProperty("dialbird.test.stagedNotices"))).readText()
        val cl = WindowsPlatformUiBridge::class.java.classLoader
        val bundled = checkNotNull(cl.getResourceAsStream(resource)).bufferedReader().use { it.readText() }
        assertEquals(staged, bundled)
        assertEquals(staged, WindowsPlatformUiBridge.readBundledResourceText(resource))
        val os = detectDesktopOs()
        val library = when (os) {
            DesktopOs.WINDOWS -> "libmpv-2.dll"
            DesktopOs.MACOS -> "libmpv.2.dylib"
            DesktopOs.LINUX -> "libmpv.so.2"
        }
        assertTrue("$os replacement instructions", "$library - exact versions and corresponding source" in staged)
        assertTrue("$os inventory", "${os.name}-NATIVE-INVENTORY.json" in staged)
        if (os != DesktopOs.WINDOWS) {
            assertFalse("Windows inventory on $os", "WINDOWS-NATIVE-INVENTORY.json" in staged)
            assertFalse("Windows instructions on $os", "libmpv-2.dll" in staged)
        }
    }

    @Test
    fun desktopLicensesExcludeGpl3AndLoadThirdPartyNotices() {
        val cl = WindowsPlatformUiBridge::class.java.classLoader
        assertNull("Desktop classpath must not ship GPL-3.0.txt", cl.getResource("licenses/GPL-3.0.txt"))
        val gplLicenseFile = listOf(
            File("src/main/resources/licenses/GPL-3.0.txt"),
            File("app-desktop/src/main/resources/licenses/GPL-3.0.txt"),
        )
        assertFalse(
            "Desktop resources dir must not contain GPL-3.0.txt",
            gplLicenseFile.any { it.exists() },
        )
        assertNotNull("Desktop classpath must ship LGPL-3.0.txt", cl.getResource("licenses/LGPL-3.0.txt"))
        assertNotNull(
            "Desktop classpath must ship LGPL-3.0-GPL-reference.txt",
            cl.getResource("licenses/LGPL-3.0-GPL-reference.txt"),
        )
        val notices = checkNotNull(WindowsPlatformUiBridge.readBundledResourceText("licenses/THIRD-PARTY-NOTICES.txt"))
        assertTrue(notices.contains("LGPL-2.1.txt"))
        assertTrue(notices.contains("LGPL-3.0.txt"))
        assertTrue(notices.contains("LGPL-3.0-GPL-reference.txt"))
        assertTrue(notices.contains("libmpv"))
        assertTrue(notices.contains("FFmpeg"))
        assertTrue(notices.contains("Apache-2.0.txt"))
        assertTrue(notices.contains("OFL-IBM-Plex-Sans.txt"))
        assertTrue(notices.contains("zero GPL-3.0 runtime components"))
        assertTrue(notices.contains("Skia") && notices.contains("BSD-3-Clause"))
        assertTrue(notices.contains("ICU"))
        assertTrue(notices.contains("ISC License") && notices.contains("libass"))
        assertTrue(notices.contains("GPL-2.0") && notices.contains("Classpath Exception") && notices.contains("OpenJDK"))
        val desktopComponents = com.dialbird.app.ui.settings.OpenSourceLicenses.activeComponents(
            WindowsPlatformUiBridge.DESKTOP_EXTRA_OSS_COMPONENTS,
        )
        val desktopAssets = com.dialbird.app.ui.settings.OpenSourceLicenses.textAssetsFor(desktopComponents)
        assertFalse(
            "Desktop licence assets must never reference GPL-3.0.txt",
            desktopAssets.any { it == "licenses/GPL-3.0.txt" },
        )
    }

    private class FakeProcess(
        private val stayAlive: Boolean,
        private val exitCode: Int,
        stdout: String = "",
        private val exitOnStdinClose: Boolean = false,
    ) : Process() {
        private val alive = AtomicBoolean(stayAlive)
        private val exitedLatch = CountDownLatch(if (stayAlive) 1 else 0)
        @Volatile var destroyed = false
            private set
        @Volatile var stdinClosed = false
            private set
        private val out = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                stdinClosed = true
                if (exitOnStdinClose) {
                    alive.set(false)
                    exitedLatch.countDown()
                }
            }
        }
        private val inp = ByteArrayInputStream(stdout.toByteArray(Charsets.UTF_8))

        override fun getOutputStream(): OutputStream = out
        override fun getInputStream(): InputStream = inp
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            alive.set(false)
            exitedLatch.countDown()
            return exitCode
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
            if (!alive.get()) true else exitedLatch.await(timeout, unit)
        override fun exitValue(): Int = exitCode
        override fun destroy() {
            destroyed = true
            alive.set(false)
            exitedLatch.countDown()
        }
        override fun destroyForcibly(): Process {
            destroyed = true
            alive.set(false)
            exitedLatch.countDown()
            return this
        }
        override fun isAlive(): Boolean = alive.get()
    }
}
