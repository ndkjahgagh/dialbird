package com.dialbird.app.windows.desktop

import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.windows.desktop.WindowsDisplayAfrManager.AfrDisplayBackend
import com.dialbird.app.windows.desktop.WindowsDisplayAfrManager.AfrUpdateRequest
import com.dialbird.app.windows.desktop.WindowsDisplayAfrManager.DisplayModeSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Window

class DesktopRefreshOwnershipTest {
    private fun mode(hz: Int) = DisplayModeSpec(1920, 1080, 32, hz.toFloat(), hz)

    private inner class Display : AfrDisplayBackend {
        var current = mode(60)
        var path: String? = "monitor-serial-A"
        var supported = listOf(mode(24), mode(60))
        var failSwitch = false
        override fun stableMonitorId(deviceName: String) = path
        var restoreAttempts = 0
        var failRestore = false
        val switches = mutableListOf<Int>()
        override fun resolveDeviceName(window: Window?) = "monitor-A"
        override fun getCurrentMode(deviceName: String?) = current
        override fun enumerateModes(deviceName: String?) = supported
        override fun applyMode(deviceName: String?, mode: DisplayModeSpec, cdsFlags: Int): Boolean {
            switches += mode.rawDmDisplayFrequency
            if (failSwitch) return false
            current = mode
            return true
        }

        override fun restoreDefaultMode(deviceName: String?, baselineMode: DisplayModeSpec?): Boolean {
            restoreAttempts++
            if (failRestore) return false
            current = checkNotNull(baselineMode)
            return true
        }
    }

    private val movie = AfrUpdateRequest(
        afrMode = AfrMode.ALWAYS_MATCH, afrScope = AfrScope.ALL,
        videoActive = true, isLiveStream = true, videoFpsFloat = 24f,
    )

    @Test
    fun cannotSwitchWithoutStableMonitorIdentityWhenJournaling() {
        val file = java.nio.file.Files.createTempFile("dialbird-afr-missing", ".marker").toFile()
        val display = Display()
        try {
            WindowsDisplayAfrManager(display, markerFile = file) { true }.use { manager ->
                for (unusableId in listOf(null, "", " ")) {
                    display.path = unusableId
                    assertFalse(manager.updateForPlayback(movie))
                }
                assertTrue(display.switches.isEmpty())
                assertNull(manager.currentAppliedMode())
                assertEquals(mode(60), display.current)
                display.path = "monitor-A"
                assertTrue(manager.updateForPlayback(movie))
            }
            assertFalse(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test
    fun externalGeometryReplacesBaselineAndDiscardsStaleRecoveryAfterFailedSwitch() {
        val file = java.nio.file.Files.createTempFile("dialbird-afr-geometry", ".marker").toFile()
        val display = Display()
        val newBase = mode(60).copy(width = 3840, height = 2160)
        val newMovie = mode(24).copy(width = 3840, height = 2160)
        try {
            WindowsDisplayAfrManager(display, markerFile = file) { true }.use { manager ->
                assertTrue(manager.updateForPlayback(movie))
                display.current = newBase
                display.supported = listOf(newBase, newMovie)
                display.failSwitch = true
                assertFalse(manager.updateForPlayback(movie))
                assertNull(manager.currentAppliedMode())
                assertEquals(newBase, manager.currentBaselineMode())
                assertFalse(file.exists())
                assertEquals(0, display.restoreAttempts)
                display.failSwitch = false
                assertTrue(manager.updateForPlayback(movie))
                assertEquals(newMovie, display.current)
                assertEquals(newBase, WindowsAfrRecovery(file).read()?.baseline)
            }
            assertEquals(newBase, display.current)
            assertFalse(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test
    fun crashMarkerOnlyRestoresTheAppOwnedModeOnTheOriginalMonitor() {
        val file = java.nio.file.Files.createTempFile("dialbird-afr-test", ".marker").toFile()
        val display = Display()
        try {
            WindowsDisplayAfrManager(display, markerFile = file) { true }.use { first ->
                assertTrue(first.updateForPlayback(movie))
                assertTrue(file.length() > 0)
                // A restarted app sees a different display at the old device number.
                display.path = "monitor-serial-B"
                WindowsDisplayAfrManager(display, markerFile = file) { true }.use { next ->
                    next.updateForPlayback(movie.copy(videoActive = false))
                    assertEquals(0, display.restoreAttempts)
                    assertEquals(mode(24), display.current)
                    display.path = "monitor-serial-A"
                    next.updateForPlayback(movie.copy(videoActive = false))
                    assertEquals(mode(60), display.current)
                    assertEquals(1, display.restoreAttempts)
                    assertFalse(file.exists())
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun restoringAnExactBaselineReleasesExclusiveMode() {
        val display = Display()
        WindowsDisplayAfrManager(display) { true }.use { manager ->
            assertTrue(manager.updateForPlayback(movie))
            manager.updateForPlayback(movie.copy(videoFpsFloat = 60f))
            assertEquals(listOf(24), display.switches)
            assertEquals(1, display.restoreAttempts)
            assertNull(manager.currentAppliedMode())
        }
    }

    @Test
    fun unsupportedSlowerContentReleasesCinemaRefreshAndCanRetry() {
        val display = Display()
        WindowsDisplayAfrManager(display) { true }.use { manager ->
            assertTrue(manager.updateForPlayback(movie))
            display.failRestore = true
            val unsupported = movie.copy(videoFpsFloat = 19f)
            manager.updateForPlayback(unsupported)
            assertEquals(1, display.restoreAttempts)
            assertEquals(mode(24), manager.currentAppliedMode())
            display.failRestore = false
            manager.updateForPlayback(unsupported)
            assertEquals(mode(60), display.current)
            assertNull(manager.currentAppliedMode())
        }
    }

    @Test
    fun preservesUserRefreshOverrideOnStop() {
        val display = Display()
        WindowsDisplayAfrManager(display) { true }.use { manager ->
            manager.updateForPlayback(movie)
            display.current = mode(144)
            manager.updateForPlayback(movie.copy(videoActive = false))
            assertNull(manager.currentAppliedMode())
            assertEquals(mode(144), display.current)
            assertEquals(0, display.restoreAttempts)
        }
    }

    @Test
    fun seamlessRestoresHighRefreshAfterTemporaryModeWhileAlwaysMatchRequestsNativeCadence() {
        val seamless = movie.copy(afrMode = AfrMode.SEAMLESS_ONLY)
        for (hz in listOf(120, 144, 240)) {
            val display = Display().apply {
                current = mode(hz)
                supported = listOf(current, mode(24), mode(50))
            }
            WindowsDisplayAfrManager(display) { true }.use { manager ->
                assertFalse(manager.updateForPlayback(seamless.copy(videoFpsFloat = 23.976f)))
                assertTrue(display.switches.isEmpty())
                assertTrue(manager.updateForPlayback(seamless.copy(videoFpsFloat = 25f)))
                assertEquals(mode(50), display.current)
                assertTrue(manager.updateForPlayback(seamless))
                assertEquals(mode(hz), display.current)
                assertEquals(listOf(50), display.switches)
                assertNull(manager.currentAppliedMode())
                assertTrue(manager.updateForPlayback(movie.copy(videoFpsFloat = 23.976f)))
                assertEquals(mode(24), display.current)
                assertEquals(listOf(50, 24), display.switches)
                manager.updateForPlayback(movie.copy(videoActive = false))
                assertEquals(2, display.restoreAttempts)
                assertEquals(mode(hz), display.current)
                assertNull(manager.currentAppliedMode())
            }
        }
    }

    @Test
    fun highRefreshSeamlessPlaybackKeepsJudderFreeMultiples() {
        for (hz in listOf(144, 240)) {
            assertTrue(WindowsDisplayAfrManager.isJudderFreeRefresh(hz.toFloat(), 23.976f))
            assertEquals(
                mode(hz),
                WindowsDisplayAfrManager.selectBestWindowsAfrMode(
                    24f, mode(hz), mode(hz), listOf(mode(24), mode(hz)), seamlessOnly = true,
                ),
            )
        }
    }
}
