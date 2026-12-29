package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.recording.Recording
import com.dialbird.app.windows.agent.DesktopDvrScheduler
import com.dialbird.app.windows.agent.SchedulerReconcileResult
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class WindowsPlatformBridgeAndHostsTest {

    @Test
    fun openExternalUrlRejectsOpaqueAndNonHttpUrisAndAcceptsHttpAndHttps() {
        val launched = ArrayList<URI>()
        val rejectCases = listOf(
            "",
            "   ",
            "http:calc.exe",
            "https:calc.exe",
            "javascript:alert(1)",
            "file:///C:/Windows/win.ini",
            "ftp://example.com/file",
            "ms-msdt:/id",
        )
        for (bad in rejectCases) {
            assertNull("Expected URI rejected: '$bad'", WindowsPlatformUiBridge.parseSafeExternalUri(bad))
            assertFalse(
                "Expected openExternalUrl false for '$bad'",
                WindowsPlatformUiBridge.validateAndOpenExternalUrl(bad) {
                    launched.add(it)
                    true
                },
            )
        }
        assertTrue(launched.isEmpty())

        assertTrue(
            WindowsPlatformUiBridge.validateAndOpenExternalUrl("https://example.com/guide?ch=1") {
                launched.add(it)
                true
            },
        )
        assertEquals(1, launched.size)
        assertEquals("example.com", launched.first().host)
    }

    @Test
    fun strictHttpsPrefRoundTripsBetweenSyncAndHydrate() {
        val tempDir = Files.createTempDirectory("dialbird-strict-https-").toFile()
        val prevValue = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val host1 = WindowsStorePlatformHost(paths = paths, prefs = prefs)

            host1.syncStrictHttpsPref(true)
            assertTrue(StreamUrlResolver.isStrictHttpsCredentialsEnabled())

            StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
            val host2 = WindowsStorePlatformHost(
                paths = paths,
                prefs = WindowsPreferencesStore(paths),
            )
            assertTrue(host2.hydrateStrictHttpsPref())
            assertTrue(StreamUrlResolver.isStrictHttpsCredentialsEnabled())

            host2.syncStrictHttpsPref(false)
            assertFalse(StreamUrlResolver.isStrictHttpsCredentialsEnabled())
            assertFalse(WindowsStorePlatformHost(paths, WindowsPreferencesStore(paths)).hydrateStrictHttpsPref())
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevValue)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun savedRecordingPlayerValidatesExactOriginAndInvalidRanges() {
        assertTrue(
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://192.0.2.10:44789/api/dvr/recordings/r1/stream",
                "https://192.0.2.10:44789",
            ),
        )
        assertTrue(
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://companion.example.com/api/dvr/recordings/r1/stream",
                "https://companion.example.com:443/base",
            ),
        )
        assertFalse(
            "Prefix attack with different port must not match",
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://192.0.2.10:8080/evil",
                "https://192.0.2.10:80",
            ),
        )
        assertFalse(
            "Prefix attack on hostname must not match",
            WindowsSavedRecordingPlayer.matchesHttpOrigin(
                "https://192.0.2.10.evil.example/stream",
                "https://192.0.2.10",
            ),
        )

        // Range end < start must return null (HTTP 416)
        assertNull(WindowsSavedRecordingPlayer.parseByteRange("bytes=200-100", 1024L))
        assertNull(WindowsSavedRecordingPlayer.parseByteRange("bytes=2048-", 1024L))
        val valid = WindowsSavedRecordingPlayer.parseByteRange("bytes=100-199", 1024L)
        assertNotNull(valid)
        assertEquals(Triple(100L, 199L, true), valid)
    }

    @Test
    fun libMpvOptionTextStripsCrlfAndControlsAndPreservesCommas() {
        assertEquals(
            "text/html,application/xhtml+xmlX-Injected: evil",
            LibMpvNative.stripCrlfAndControl("text/html,application/xhtml+xml\r\nX-Injected: evil"),
        )
        assertEquals("val1, val2", LibMpvNative.stripCrlfAndControl("val1,\u0000 val2\n\u007f"))
        assertEquals("", LibMpvNative.stripCrlfAndControl("\r\n"))
    }

    @Test
    fun readBundledResourceTextBlocksTraversalDrivePathsControlsAndSymlinks() {
        val tempRoot = Files.createTempDirectory("dialbird-bundled-res-").toFile()
        try {
            val baseDir = File(tempRoot, "app").apply { mkdirs() }
            val licensesDir = File(baseDir, "licenses").apply { mkdirs() }
            File(licensesDir, "THIRD-PARTY-NOTICES.txt").writeText("Valid notice", Charsets.UTF_8)
            val outsideSecret = File(tempRoot, "secret.txt").apply { writeText("TOP SECRET", Charsets.UTF_8) }

            assertEquals(
                "Valid notice",
                WindowsPlatformUiBridge.readBundledResourceTextFromDirs(
                    assetPath = "licenses/THIRD-PARTY-NOTICES.txt",
                    baseDirs = listOf(baseDir),
                    allowClasspath = false,
                ),
            )

            val forbiddenPaths = listOf(
                "../secret.txt",
                "..\\secret.txt",
                "licenses/../../secret.txt",
                "licenses/..\\..\\secret.txt",
                "C:\\Windows\\win.ini",
                "C:/Windows/win.ini",
                "/etc/passwd",
                "licenses/evil\u0000.txt",
                "licenses/sub/nested.txt",
                "prefs.json",
                "desktop-ui.wakeup",
                outsideSecret.absolutePath,
            )
            for (bad in forbiddenPaths) {
                assertNull(
                    "VP1-DSK-01: path '$bad' must be rejected",
                    WindowsPlatformUiBridge.readBundledResourceTextFromDirs(
                        assetPath = bad,
                        baseDirs = listOf(baseDir),
                        allowClasspath = false,
                    ),
                )
            }

            // Symlink escaping baseDir must be rejected even if its filename is allow-listed.
            val symlinkTarget = File(licensesDir, "symlinked.txt").toPath()
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(symlinkTarget, outsideSecret.toPath())
                true
            }.getOrDefault(false)
            if (symlinkCreated) {
                assertNull(
                    "VP1-DSK-01: symlinked bundled file must be rejected",
                    WindowsPlatformUiBridge.readBundledResourceTextFromDirs(
                        assetPath = "licenses/symlinked.txt",
                        baseDirs = listOf(baseDir),
                        allowClasspath = false,
                    ),
                )
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun multiViewVolumeScrollToZeroAndBackUpUnmutesFocusedAudioTileAndSyncVolumeIsLazy() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-mv-vol-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = InMemoryPreferencesStore()
        val engine = LibMpvPlaybackEngine(paths = paths)
        engine.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: no native libmpv") }
        val bridge = WindowsPlatformUiBridge(
            localeHost = WindowsLocaleHost(prefs) {},
            playbackEngine = engine,
            initialDirProvider = { paths.recordingsDir },
            prefs = prefs,
        )
        try {
            // VP2-DSK-05: syncSlotVolume(0) at startup must NOT eagerly allocate slot 0.
            bridge.syncSlotVolume(0)
            assertFalse("syncSlotVolume(0) must not eagerly allocate slot 0", engine.hasSlot(0))

            // Open two Multi-View slots (0 and 1), focus audio on slot 1.
            val req = com.dialbird.app.data.config.ResolvedPlaybackRequest(
                url = "http://192.168.1.50:8080/live/ch.ts",
                userAgent = "DialbirdTest",
                allowPrivateLan = true,
            )
            engine.acquireSlot(0).open(req, SlotPlaybackConfig(channelId = "ch-0", isLive = true, isMultiView = true))
            engine.acquireSlot(1).open(req, SlotPlaybackConfig(channelId = "ch-1", isLive = true, isMultiView = true))
            engine.setFocusedAudioSlot(1)
            assertEquals(1, engine.focusedAudioSlotId())

            // Scroll down to 0% -> mutes all slots.
            bridge.setMediaVolumeFraction(0f)
            assertFalse(engine.isSlotEffectivelyAudible(0))
            assertFalse(engine.isSlotEffectivelyAudible(1))

            // VP1-DSK-06: scrolling back above 0% must unmute the focused audio tile (1) while keeping tile 0 muted.
            bridge.setMediaVolumeFraction(0.5f)
            assertFalse("unfocused Multi-View tile stays silent", engine.isSlotEffectivelyAudible(0))
            assertTrue("focused Multi-View audio tile must unmute when volume scrolls above 0%", engine.isSlotEffectivelyAudible(1))
            engine.setFocusedAudioSlot(0)
            bridge.syncSlotVolume(0)
            assertTrue(engine.isSlotEffectivelyAudible(0))
            assertFalse(engine.isSlotEffectivelyAudible(1))
            bridge.setMediaVolumeFraction(0f)
            assertFalse(bridge.toggleMuteSlot(0))
            assertEquals(0.5f, bridge.getMediaVolumeFraction())
            assertTrue(engine.isSlotEffectivelyAudible(0))
        } finally {
            bridge.close()
            engine.releaseAll()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun folderPickerComDialogUsesPickFoldersOptionsAndDistinguishesCancelFromError() {
        val opts = Win32WindowStyle.requiredFolderDialogOptions(0)
        assertTrue((opts and Win32WindowStyle.FOS_PICKFOLDERS) != 0)
        assertTrue((opts and Win32WindowStyle.FOS_FORCEFILESYSTEM) != 0)
        assertTrue((opts and Win32WindowStyle.FOS_PATHMUSTEXIST) != 0)
        assertTrue((opts and Win32WindowStyle.FOS_NOCHANGEDIR) != 0)

        val ok = Win32WindowStyle.interpretDialogShowHresult(Win32WindowStyle.S_OK, "C:\\Recordings\\Dialbird")
        assertTrue(ok.completed)
        assertEquals(File("C:\\Recordings\\Dialbird"), ok.selectedFile)

        val cancelled = Win32WindowStyle.interpretDialogShowHresult(Win32WindowStyle.HRESULT_ERROR_CANCELLED, null)
        assertTrue("User cancel must complete cleanly without fallback dialog", cancelled.completed)
        assertNull(cancelled.selectedFile)

        val failed = Win32WindowStyle.interpretDialogShowHresult(0x80004005.toInt(), null)
        assertFalse("COM failure must return completed=false so JFileChooser fallback runs", failed.completed)
        assertNull(failed.selectedFile)

        var capturedOwner: Long? = null
        var capturedTitle: String? = null
        val bridged = Win32WindowStyle.pickDirectoryWindowsCom(
            initialDir = File("C:\\Temp"),
            title = "Sélectionner le dossier d'enregistrements",
            ownerHwnd = 12345L,
            bridge = object : Win32WindowStyle.Win32FolderDialogBridge {
                override fun pickFolder(initialDir: File?, title: String, ownerHwnd: Long?): Win32WindowStyle.ComFolderPickOutcome {
                    capturedOwner = ownerHwnd
                    capturedTitle = title
                    return Win32WindowStyle.ComFolderPickOutcome(completed = true, selectedFile = File("C:\\Picked"))
                }
            },
        )
        assertEquals(12345L, capturedOwner)
        assertEquals("Sélectionner le dossier d'enregistrements", capturedTitle)
        assertTrue(bridged.completed)
        assertEquals(File("C:\\Picked"), bridged.selectedFile)
    }

    @Test
    fun reconcileAlarmsAndRecordingsPreservesActiveIdsAndSerializesConcurrentRuns() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-reconcile-active-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths).apply {
            edit { putBoolean("module_dvr_enabled", true) }
        }
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val recordedActiveIds = CopyOnWriteArrayList<Set<String>>()
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val fakeScheduler = object : DesktopDvrScheduler {
            override fun recordingTaskName(recordingId: String, prefix: String): String = "$prefix$recordingId"
            override fun logonRecoveryTaskName(): String = "DVR_LOGON"
            override fun scheduleRecordingTask(
                recordingId: String,
                startEpochMs: Long,
                taskName: String,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
            ): Result<String> = Result.success(taskName)
            override fun registerLogonRecoveryTask(): Result<String> = Result.success("DVR_LOGON")
            override fun runTaskNow(taskName: String): Result<Unit> = Result.success(Unit)
            override fun queryTaskExists(taskName: String): Boolean = true
            override fun deleteTask(taskName: String): Boolean = true
            override fun reconcileRecordingTasks(
                desiredSchedules: Map<String, Long>,
                activeRecordingIds: Set<String>,
                wakeToRun: Boolean,
                allowLoopback: Boolean,
                desiredEnds: Map<String, Long>,
            ): SchedulerReconcileResult {
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, ::maxOf)
                try {
                    Thread.sleep(50L)
                    recordedActiveIds.add(activeRecordingIds)
                    return SchedulerReconcileResult()
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        val activeLock = WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec-active-1")
        try {
            assertNotNull("recording lock must be acquired to simulate active capture", activeLock)
            val now = System.currentTimeMillis()
            db.recordingDao().upsert(
                Recording(
                    id = "rec-active-1",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "News",
                    groupKey = "g",
                    feedKey = "f",
                    title = "Live Broadcast",
                    startMs = now - 60_000L,
                    endMs = now + 600_000L,
                    status = Recording.ACTIVE,
                ),
            )
            val host = WindowsStorePlatformHost(
                paths = paths,
                prefs = prefs,
                scheduler = fakeScheduler,
                dbProvider = { db },
            )
            val a = async { host.reconcileAlarmsAndRecordings() }
            val b = async { host.reconcileAlarmsAndRecordings() }
            a.await()
            b.await()

            assertEquals("VP2-DSK-01: reconcileMutex must serialize concurrent invocations", 1, maxConcurrent.get())
            assertTrue(recordedActiveIds.isNotEmpty())
            assertTrue(
                "VP2-DSK-01: STILL_RUNNING recording ID must be passed in activeRecordingIds (got $recordedActiveIds)",
                recordedActiveIds.all { "rec-active-1" in it },
            )
        } finally {
            activeLock?.close()
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun desktopExtraOssComponentsCoverAllBundledNativeLibrariesAndInventory() {
        val names = WindowsPlatformUiBridge.DESKTOP_EXTRA_OSS_COMPONENTS.map { it.name.lowercase() }
        val required = listOf(
            "libmpv",
            "ffmpeg",
            "libplacebo",
            "libbluray",
            "libudfread",
            "fribidi",
            "libass",
            "freetype",
            "fontconfig",
            "harfbuzz",
            "expat",
            "libunibreak",
        )
        for (lib in required) {
            assertTrue("VP2-DSK-11: DESKTOP_EXTRA_OSS_COMPONENTS missing '$lib'", names.any { lib in it })
        }

        val invFile = listOf(
            File("src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json"),
            File("app-desktop/src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json"),
        ).first { it.isFile }
        val lgplKeys = Json.parseToJsonElement(invFile.readText(Charsets.UTF_8))
            .jsonObject.getValue("lgpl_components").jsonObject.keys
        for (key in lgplKeys) {
            assertTrue("inventory component '$key' must appear in DESKTOP_EXTRA_OSS_COMPONENTS", names.any { key.lowercase() in it })
        }
    }

    @Test
    fun bootCountIsPositiveAndStableAcrossHostInstancesAndNonWindowsPlexSmbProbesViaSmbClient() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-bootcount-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val host1 = WindowsStorePlatformHost(paths = paths, prefs = prefs)
            val host2 = WindowsStorePlatformHost(paths = paths, prefs = prefs)
            assertTrue("bootCount must be positive", host1.bootCount() > 0)
            assertEquals("bootCount must stay stable across instances on same OS boot", host1.bootCount(), host2.bootCount())
            assertTrue(host1.elapsedRealtimeMs() >= 0L)

            val probed = mutableListOf<Triple<String, String, Boolean>>()
            val linuxPlex = WindowsPlexPlatform(
                storePlatform = host1,
                osProvider = { DesktopOs.LINUX },
                smbClientProbe = { cfg, rel, isConn ->
                    probed += Triple("${cfg.host}/${cfg.share}", rel, isConn)
                    true
                },
            )
            assertTrue(
                linuxPlex.probeSmbShare(
                    config = PlexConfig(smbUsername = "u", smbPassword = "p"),
                    host = "192.168.1.50",
                    shareName = "media",
                    relativePath = "Movies/Film.mkv",
                    isConnectivityProbe = false,
                ),
            )
            assertEquals(listOf(Triple("192.168.1.50/media", "Movies/Film.mkv", false)), probed)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
