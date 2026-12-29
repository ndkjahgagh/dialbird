package com.dialbird.app.windows.desktop

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.windows.desktop.player.LocalRecordingLease
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import com.sun.jna.platform.win32.WinNT
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Window
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dialbird 3.9.1 adversarial review regression tests (`DSK-3`, `DSK-4`, `DSK-6`, `DSK-11`).
 */
class Review391DesktopRegressionsTest {

    private class StubSmbStore : SmbDvrSecretStore {
        private var cfg = SmbDvrConfig()
        override fun getSmbDvrConfig(): SmbDvrConfig = cfg
        override fun setSmbDvrConfig(config: SmbDvrConfig) { cfg = config }
        override fun clearSmbDvrConfig() { cfg = SmbDvrConfig() }
    }

    // ---- DSK-3: Pop-out Multi-View suppression under session lock & profile selection --------------------

    @Test
    fun shouldSuppressPopOutWindowsSuppressesOnSessionLockAndProfileSelectionStates() {
        val adult = UserProfileEntity(id = "adult", name = "Adult", isKidsProfile = false)
        val kids = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true)
        val unlockedState = MainUiState(
            activeProfile = adult,
            profiles = listOf(adult, kids),
            showProfilePicker = false,
        )

        assertFalse(unlockedState.isProfileSelectionRequired)
        assertFalse(unlockedState.isProfilePickerVisible)
        assertFalse(DesktopMainWindowPolicies.shouldSuppressPopOutWindows(unlockedState))
        assertFalse(DesktopMainWindowPolicies.shouldSuppressPopOutWindows(unlockedState, sessionLocked = false))

        // OS session lock must suppress pop-out windows even while unlocked profile is active.
        assertTrue(DesktopMainWindowPolicies.shouldSuppressPopOutWindows(unlockedState, sessionLocked = true))

        // Explicit profile picker must suppress pop-outs (both single-profile and multi-profile lists).
        val singleProfilePicker = MainUiState(
            activeProfile = adult,
            profiles = listOf(adult),
            showProfilePicker = true,
        )
        assertTrue(DesktopMainWindowPolicies.shouldSuppressPopOutWindows(singleProfilePicker, sessionLocked = false))

        val multiProfilePicker = unlockedState.copy(showProfilePicker = true)
        assertTrue(multiProfilePicker.isProfilePickerVisible)
        assertTrue(DesktopMainWindowPolicies.shouldSuppressPopOutWindows(multiProfilePicker, sessionLocked = false))

        // Cold-start locked placeholder (isProfileSelectionRequired) must suppress pop-outs even if showProfilePicker is false.
        val selectionRequired = MainUiState(
            activeProfile = ProfileController.lockedPlaceholderProfile(),
            profiles = listOf(adult, kids),
            showProfilePicker = false,
        )
        assertTrue(selectionRequired.isProfileSelectionRequired)
        assertTrue(DesktopMainWindowPolicies.shouldSuppressPopOutWindows(selectionRequired, sessionLocked = false))
    }

    // ---- DSK-4: LocalRecordingLease FAT32/exFAT fallback, reparse/dir rejection & chase-play reopen ------

    @Test
    fun localRecordingLeaseLegacyFallbackRejectsReparseAndDirAndTracksContinuation() {
        val fileAttributeArchive = 0x20
        val fileAttributeNormal = 0x80

        assertFalse(LocalRecordingLease.isRejectedHandleAttributes(fileAttributeNormal))
        assertFalse(LocalRecordingLease.isRejectedHandleAttributes(fileAttributeArchive))
        assertTrue(LocalRecordingLease.isRejectedHandleAttributes(WinNT.FILE_ATTRIBUTE_REPARSE_POINT))
        assertTrue(LocalRecordingLease.isRejectedHandleAttributes(WinNT.FILE_ATTRIBUTE_DIRECTORY))
        assertTrue(
            LocalRecordingLease.isRejectedHandleAttributes(
                fileAttributeArchive or WinNT.FILE_ATTRIBUTE_REPARSE_POINT,
            ),
        )
        assertTrue(
            LocalRecordingLease.isRejectedHandleAttributes(
                fileAttributeNormal or WinNT.FILE_ATTRIBUTE_DIRECTORY,
            ),
        )

        fun byHandleInfo(
            attributes: Int = fileAttributeArchive,
            volumeSerial: Int = 0x5A5A_1234,
            indexHigh: Int = 0,
            indexLow: Int = 42,
            sizeHigh: Int = 0,
            sizeLow: Int = 1024,
        ) = LocalRecordingLease.BY_HANDLE_FILE_INFORMATION().apply {
            dwFileAttributes = attributes
            dwVolumeSerialNumber = volumeSerial
            nFileIndexHigh = indexHigh
            nFileIndexLow = indexLow
            nFileSizeHigh = sizeHigh
            nFileSizeLow = sizeLow
        }

        val initial = LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(sizeLow = 1024))
        assertNotNull("Valid FAT32/exFAT BY_HANDLE_FILE_INFORMATION must yield a snapshot", initial)
        assertEquals(1024L, initial!!.bytes)

        val grown = LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(sizeLow = 4096))!!
        assertEquals(4096L, grown.bytes)
        assertTrue("Growing file with same volume + file index must continue", grown.continues(initial))

        val truncated = LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(sizeLow = 512))!!
        assertFalse("Truncated file must not continue", truncated.continues(initial))

        val differentIndex = LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(indexLow = 43, sizeLow = 4096))!!
        assertFalse("Replaced file with different index must not continue", differentIndex.continues(initial))

        val differentVolume = LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(volumeSerial = 0x7777_0001, sizeLow = 4096))!!
        assertFalse("Different volume serial must not continue", differentVolume.continues(initial))

        // Unsigned 64-bit file size (> 4 GiB) must not sign-extend nFileSizeLow.
        val largeFile = LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(sizeHigh = 1, sizeLow = -1))!!
        assertEquals((1L shl 32) or 0xFFFF_FFFFL, largeFile.bytes)
        assertTrue(largeFile.continues(grown))

        // Reparse points, directories, and zero file IDs must be rejected fail-closed.
        assertNull(LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(attributes = WinNT.FILE_ATTRIBUTE_REPARSE_POINT)))
        assertNull(LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(attributes = WinNT.FILE_ATTRIBUTE_DIRECTORY)))
        assertNull(
            LocalRecordingLease.snapshotFromByHandleFileInfo(
                byHandleInfo(attributes = fileAttributeArchive or WinNT.FILE_ATTRIBUTE_REPARSE_POINT),
            ),
        )
        assertNull(LocalRecordingLease.snapshotFromByHandleFileInfo(byHandleInfo(indexHigh = 0, indexLow = 0)))

        val tempDir = Files.createTempDirectory("dialbird-dsk4-dir-").toFile()
        try {
            assertNull("Directories must never acquire a LocalRecordingLease", LocalRecordingLease.acquire(tempDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun savedRecordingPlayerChasePlayReopensGrownLocalFileAndRejectsNullOrReplacedIdentity() {
        val tempDir = Files.createTempDirectory("dialbird-dsk4-chase-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val partFile = File(paths.recordingsDir, "chase_dsk4.ts").apply {
                writeBytes(ByteArray(188 * 4) { 0x47 })
            }

            // 1. If LocalRecordingLease.acquire returns null (e.g., rejected reparse point / unreadable handle),
            //    openPartLocked must fail closed immediately without calling mpv or storing a null snapshot.
            val nullLeasePlayer = WindowsSavedRecordingPlayer(
                paths = paths,
                smbSecretStore = StubSmbStore(),
                smbRelativePath = "",
                expectedTargetId = "",
                isGrowingProvider = { true },
                httpHeaders = emptyMap(),
                allowedHttpOriginBaseUrl = null,
                sharedPrefs = InMemoryPreferencesStore(),
            )
            val nullLeaseInitCalls = AtomicInteger(0)
            nullLeasePlayer.engine.nativeInitHookForTest = {
                nullLeaseInitCalls.incrementAndGet()
                throw UnsatisfiedLinkError("test: skip native mpv")
            }
            nullLeasePlayer.leaseAcquirerForTest = { null }
            try {
                nullLeasePlayer.setMediaItems(listOf(partFile.toURI().toString()), startPartIndex = 0, startPositionMs = 0L)
                nullLeasePlayer.prepareAndPlay()
                val failedState = runBlocking {
                    withTimeout(5_000L) { nullLeasePlayer.state.first { it.hasError } }
                }
                assertTrue(failedState.hasError)
                assertFalse(failedState.playWhenReady)
                assertEquals("Null lease must fail before opening libmpv", 0, nullLeaseInitCalls.get())
            } finally {
                nullLeasePlayer.release()
            }

            // 2. Growing local file with stable identity reopens on chase-play EOF; replacing the file with
            //    a different filesystem identity fails closed on the next reopen without opening mpv.
            val growing = AtomicBoolean(true)
            val openAttempts = AtomicInteger(0)
            val leaseCalls = AtomicInteger(0)
            val firstErrorDone = CountDownLatch(1)
            val secondErrorDone = CountDownLatch(1)
            val thirdLeaseChecked = CountDownLatch(1)
            val thirdOpenReached = CountDownLatch(1)

            val player = WindowsSavedRecordingPlayer(
                paths = paths,
                smbSecretStore = StubSmbStore(),
                smbRelativePath = "",
                expectedTargetId = "",
                isGrowingProvider = growing::get,
                httpHeaders = emptyMap(),
                allowedHttpOriginBaseUrl = null,
                sharedPrefs = InMemoryPreferencesStore(),
            )
            player.engine.addListener(
                object : PlaybackEngineListener {
                    override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
                        when (openAttempts.get()) {
                            1 -> firstErrorDone.countDown()
                            2 -> secondErrorDone.countDown()
                        }
                    }
                },
            )
            player.engine.nativeInitHookForTest = {
                if (openAttempts.incrementAndGet() >= 3) thirdOpenReached.countDown()
                throw UnsatisfiedLinkError("test: skip native mpv")
            }
            player.leaseAcquirerForTest = { file ->
                val lease = LocalRecordingLease.acquire(file)
                if (leaseCalls.incrementAndGet() >= 3) thirdLeaseChecked.countDown()
                lease
            }
            try {
                player.setMediaItems(listOf(partFile.toURI().toString()), startPartIndex = 0, startPositionMs = 0L)
                player.prepareAndPlay()
                assertTrue("Initial open should acquire lease and reach slot open", firstErrorDone.await(5, TimeUnit.SECONDS))
                assertEquals(1, openAttempts.get())

                // Grow the same file in place -> chase-play reopen must succeed.
                partFile.appendBytes(ByteArray(188 * 4) { 0x47 })
                player.handlePartEnded()
                assertTrue("Grown local file with preserved identity must reopen", secondErrorDone.await(5, TimeUnit.SECONDS))
                assertEquals(2, openAttempts.get())

                // Retain the original file at another name so its identity cannot be recycled, then create a new larger file.
                val archived = File(paths.recordingsDir, "chase_dsk4_previous.ts")
                Files.move(partFile.toPath(), archived.toPath())
                partFile.writeBytes(ByteArray(188 * 16) { 0x47 })

                player.handlePartEnded()
                assertTrue("Chase-play reopen must re-check lease for replaced file", thirdLeaseChecked.await(5, TimeUnit.SECONDS))
                val rejectedState = runBlocking {
                    withTimeout(5_000L) {
                        player.state.first { !it.isBuffering && it.hasError && !it.playWhenReady }
                    }
                }
                assertTrue(rejectedState.hasError)
                assertFalse(rejectedState.playWhenReady)
                assertFalse("Replaced file must never reopen libmpv", thirdOpenReached.await(150, TimeUnit.MILLISECONDS))
                assertEquals(2, openAttempts.get())
            } finally {
                player.release()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---- DSK-6: Disconnected AFR crash-marker recovery & parent directory creation -----------------------

    @Test
    fun afrRecoveryCreatesMissingParentDirsAndDisconnectedCrashMarkerDoesNotBrickOtherMonitors() {
        val tempDir = Files.createTempDirectory("dialbird-dsk6-afr-").toFile()
        try {
            val mode60 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 60f, 60)
            val mode24 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 24f, 24)

            // 1. WindowsAfrRecovery.save() must create missing nested parent directories cleanly.
            val nestedMarker = File(tempDir, "missing-parent/nested/afr-auto-switch.marker")
            assertFalse(nestedMarker.parentFile.exists())
            val recovery = WindowsAfrRecovery(nestedMarker)
            val crashedEntry = WindowsAfrRecovery.Entry(
                device = "\\\\.\\DISPLAY1",
                monitor = "MON_A_STABLE",
                baseline = mode60,
                applied = mode24,
            )
            recovery.save(crashedEntry)
            assertTrue("Expected nested marker file to be created", nestedMarker.isFile)
            assertEquals(crashedEntry, recovery.read())

            // 2. Monitor A (from crash marker) is currently disconnected; Monitor B is active on DISPLAY2.
            val deviceForWindow = "\\\\.\\DISPLAY2"
            val connectedMonitors = LinkedHashMap<String, String>().apply {
                put("\\\\.\\DISPLAY2", "MON_B_STABLE")
            }
            val currentModes = HashMap<String, WindowsDisplayAfrManager.DisplayModeSpec>().apply {
                put("\\\\.\\DISPLAY2", mode60)
            }
            val restoredDevices = CopyOnWriteArrayList<Pair<String?, WindowsDisplayAfrManager.DisplayModeSpec?>>()

            val backend = object : WindowsDisplayAfrManager.AfrDisplayBackend {
                override fun resolveDeviceName(window: Window?): String = deviceForWindow
                override fun stableMonitorId(deviceName: String): String? = connectedMonitors[deviceName]
                override fun findDeviceByStableMonitorId(monitorId: String): String? =
                    connectedMonitors.entries.firstOrNull { it.value == monitorId }?.key

                override fun getCurrentMode(deviceName: String?): WindowsDisplayAfrManager.DisplayModeSpec? =
                    deviceName?.let(currentModes::get)

                override fun enumerateModes(deviceName: String?): List<WindowsDisplayAfrManager.DisplayModeSpec> =
                    if (deviceName != null && deviceName in connectedMonitors) listOf(mode60, mode24) else emptyList()

                override fun applyMode(
                    deviceName: String?,
                    mode: WindowsDisplayAfrManager.DisplayModeSpec,
                    cdsFlags: Int,
                ): Boolean {
                    if (deviceName == null || deviceName !in connectedMonitors) return false
                    currentModes[deviceName] = mode
                    return true
                }

                override fun restoreDefaultMode(
                    deviceName: String?,
                    baselineMode: WindowsDisplayAfrManager.DisplayModeSpec?,
                ): Boolean {
                    if (deviceName == null || deviceName !in connectedMonitors) return false
                    restoredDevices.add(deviceName to baselineMode)
                    if (baselineMode != null) currentModes[deviceName] = baselineMode
                    return true
                }
            }

            val manager = WindowsDisplayAfrManager(
                backend = backend,
                markerFile = nestedMarker,
                isWindowsHost = { true },
            )
            try {
                val playReq = WindowsDisplayAfrManager.AfrUpdateRequest(
                    afrMode = AfrMode.ALWAYS_MATCH,
                    afrScope = AfrScope.ALL,
                    videoActive = true,
                    isLiveStream = false,
                    videoFpsFloat = 24f,
                )

                // Disconnected Monitor A marker must NOT brick AFR on connected Monitor B.
                assertTrue("AFR on connected Monitor B must still switch to 24 Hz", manager.updateForPlayback(playReq))
                assertEquals(mode24, currentModes["\\\\.\\DISPLAY2"])
                assertEquals(mode24, manager.currentAppliedMode())

                // Stopping playback restores Monitor B and keeps Monitor A's crash marker armed on disk.
                assertFalse(manager.updateForPlayback(playReq.copy(videoActive = false)))
                assertEquals(mode60, currentModes["\\\\.\\DISPLAY2"])
                assertEquals(
                    "Pending recovery marker for disconnected Monitor A must remain preserved after Monitor B stops",
                    crashedEntry,
                    recovery.read(),
                )

                // Reconnect Monitor A at a relocated device path (DISPLAY3), still stuck at 24 Hz.
                connectedMonitors["\\\\.\\DISPLAY3"] = "MON_A_STABLE"
                currentModes["\\\\.\\DISPLAY3"] = mode24

                // Trigger recovery -> Monitor A must be matched via stableMonitorId, restored to 60 Hz, and marker cleared.
                assertTrue(manager.restoreBaseline())
                assertEquals(mode60, currentModes["\\\\.\\DISPLAY3"])
                assertTrue(
                    "Expected relocated Monitor A on DISPLAY3 to be restored to 60 Hz",
                    restoredDevices.any { it.first == "\\\\.\\DISPLAY3" && it.second == mode60 },
                )
                assertNull("Crash marker must be cleared once Monitor A is recovered", recovery.read())
            } finally {
                manager.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---- DSK-11: DesktopPreferenceWriter.close() flushes in-flight & debounced writes without drop -------

    @Test
    fun desktopPreferenceWriterCloseFlushesInFlightAndDebouncedWritesWithoutDropping() {
        // 1. An active in-flight write plus a long-debounced write and coalesced writes all flush cleanly on close().
        val slowStarted = CountDownLatch(1)
        val allowSlowFinish = CountDownLatch(1)
        val slowCompleted = AtomicBoolean(false)
        val debouncedCount = AtomicInteger(0)
        val coalescedValues = CopyOnWriteArrayList<String>()

        val writer = DesktopPreferenceWriter()
        writer.queue("slow", delayMs = 0L) {
            slowStarted.countDown()
            assertTrue(allowSlowFinish.await(5, TimeUnit.SECONDS))
            slowCompleted.set(true)
        }
        assertTrue("Expected in-flight preference write to start", slowStarted.await(5, TimeUnit.SECONDS))

        writer.queue("debounced", delayMs = 60_000L) {
            debouncedCount.incrementAndGet()
        }
        writer.queue("coalesced", delayMs = 60_000L) {
            coalescedValues.add("stale")
        }
        writer.queue("coalesced", delayMs = 60_000L) {
            coalescedValues.add("latest")
        }

        val closer = Thread {
            writer.close()
        }.apply {
            isDaemon = true
            start()
        }
        // Release the in-flight write while close() is active so close() awaits both in-flight and flushed tasks.
        allowSlowFinish.countDown()
        val startNs = System.nanoTime()
        closer.join(5_000L)
        val closeElapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertFalse("close() must finish promptly without waiting for 60s debounce", closer.isAlive)
        assertTrue("close() took too long: ${closeElapsedMs}ms", closeElapsedMs < 4_000L)
        assertTrue("In-flight write must finish before close() returns", slowCompleted.get())
        assertEquals("Debounced write must flush exactly once on close()", 1, debouncedCount.get())
        assertEquals("Coalesced key must flush only its latest value", listOf("latest"), coalescedValues.toList())

        // 2. Race stress: queuing delayMs = 0L right before close() must execute the write exactly once
        //    on every iteration (never silently dropped when future.cancel(false) returns false, and never duplicated).
        repeat(50) { iteration ->
            val runs = AtomicInteger(0)
            val racingWriter = DesktopPreferenceWriter()
            val gateStarted = CountDownLatch(1)
            val releaseGate = CountDownLatch(1)
            racingWriter.queue("gate", delayMs = 0L) {
                gateStarted.countDown()
                releaseGate.await(5, TimeUnit.SECONDS)
            }
            assertTrue(gateStarted.await(5, TimeUnit.SECONDS))
            racingWriter.queue("raced-key", delayMs = 0L) {
                runs.incrementAndGet()
            }
            releaseGate.countDown()
            racingWriter.close()
            assertEquals("Iteration $iteration must execute raced write exactly once", 1, runs.get())
        }
    }
}
