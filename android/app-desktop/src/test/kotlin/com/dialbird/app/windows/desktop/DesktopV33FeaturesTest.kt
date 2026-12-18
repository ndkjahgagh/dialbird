package com.dialbird.app.windows.desktop

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.windows.desktop.player.DesktopGlContext
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopV33FeaturesTest {

    @Test
    fun libMpvPlaybackEngineClampsAudioGainPercentAndSetsBackend() {
        val tempDir = Files.createTempDirectory("dialbird-mpv-gain-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths)
        try {
            val slot0 = engine.acquireSlot(0)
            assertEquals("libmpv", engine.slots.value[0]?.activeEngineBackend)
            assertEquals(100, engine.slots.value[0]?.audioGainPercent)

            slot0.setAudioGainPercent(175)
            assertEquals(175, engine.slots.value[0]?.audioGainPercent)
            assertEquals("libmpv", engine.slots.value[0]?.activeEngineBackend)

            slot0.setAudioGainPercent(350)
            assertEquals(200, engine.slots.value[0]?.audioGainPercent)

            slot0.setAudioGainPercent(40)
            assertEquals(100, engine.slots.value[0]?.audioGainPercent)

            engine.applyLiveSettings(
                slotId = 0,
                config = PlayerEngineConfig(audioGainPercent = 240),
                aspectMode = VideoAspectMode.FIT,
            )
            assertEquals(200, engine.slots.value[0]?.audioGainPercent)
        } finally {
            engine.releaseAll()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun desktopPlatformPathsResolveCrossOsDirectoriesAndSecretsFiles() {
        val tempHome = Files.createTempDirectory("dialbird-paths-home-").toFile()
        try {
            val win = DesktopPlatformPaths.detect(
                osOverride = DesktopOs.WINDOWS,
                homeDirOverride = tempHome,
                envOverride = mapOf("LOCALAPPDATA" to File(tempHome, "AppData/Local").absolutePath),
            )
            assertEquals(DesktopOs.WINDOWS, win.os)
            assertEquals("secrets.dpapi.json", win.secretsFile.name)
            assertEquals(File(tempHome, "AppData/Local/Dialbird/LocalState/Dialbird/Downloads").absolutePath, win.downloadsDir.absolutePath)

            val mac = DesktopPlatformPaths.detect(
                osOverride = DesktopOs.MACOS,
                homeDirOverride = tempHome,
                envOverride = emptyMap(),
            )
            assertEquals(DesktopOs.MACOS, mac.os)
            assertEquals("secrets.vault.json", mac.secretsFile.name)
            assertEquals(File(tempHome, "Library/Application Support/Dialbird").absolutePath, mac.rootDir.absolutePath)

            val xdgDir = File(tempHome, "custom-xdg")
            val linux = DesktopPlatformPaths.detect(
                osOverride = DesktopOs.LINUX,
                homeDirOverride = tempHome,
                envOverride = mapOf("XDG_DATA_HOME" to xdgDir.absolutePath),
            )
            assertEquals(DesktopOs.LINUX, linux.os)
            assertEquals("secrets.vault.json", linux.secretsFile.name)
            assertEquals(File(xdgDir, "Dialbird").absolutePath, linux.rootDir.absolutePath)
        } finally {
            tempHome.deleteRecursively()
        }
    }

    @Test
    fun libMpvNativeResolvesCrossOsLibraryNamesAndSearchDirectories() {
        assertEquals(listOf("libmpv-2.dll"), LibMpvNative.candidateLibraryNames(DesktopOs.WINDOWS))
        assertEquals(listOf("libmpv.2.dylib", "libmpv.dylib"), LibMpvNative.candidateLibraryNames(DesktopOs.MACOS))
        assertEquals(listOf("libmpv.so.2", "libmpv.so"), LibMpvNative.candidateLibraryNames(DesktopOs.LINUX))

        val macDirs = LibMpvNative.candidateSearchDirectories(os = DesktopOs.MACOS)
        assertTrue(macDirs.any { it.path.replace('\\', '/') == "/opt/homebrew/lib" })
        assertTrue(macDirs.any { it.path.replace('\\', '/') == "/usr/local/lib" })

        val linuxDirs = LibMpvNative.candidateSearchDirectories(os = DesktopOs.LINUX)
        assertTrue(linuxDirs.any { it.path.replace('\\', '/') == "/usr/lib/x86_64-linux-gnu" })
        assertTrue(linuxDirs.any { it.path.replace('\\', '/') == "/usr/local/lib" })

        val tempRoot = Files.createTempDirectory("dialbird-mpv-lookup-").toFile()
        try {
            val winDir = File(tempRoot, "win").apply { mkdirs() }
            val winLib = File(winDir, "libmpv-2.dll").apply { writeText("stub") }
            assertEquals(
                winLib.absolutePath,
                LibMpvNative.findLibMpvFile(os = DesktopOs.WINDOWS, propertyDir = winDir.absolutePath, envDir = null, exeDir = null, cwd = tempRoot)?.absolutePath,
            )

            val macDir = File(tempRoot, "mac/Frameworks").apply { mkdirs() }
            val macLib = File(macDir, "libmpv.2.dylib").apply { writeText("stub") }
            assertEquals(
                macLib.absolutePath,
                LibMpvNative.findLibMpvFile(os = DesktopOs.MACOS, propertyDir = null, envDir = null, exeDir = File(tempRoot, "mac"), cwd = tempRoot)?.absolutePath,
            )

            val linuxDir = File(tempRoot, "linux/lib").apply { mkdirs() }
            val linuxLib = File(linuxDir, "libmpv.so.2").apply { writeText("stub") }
            assertEquals(
                linuxLib.absolutePath,
                LibMpvNative.findLibMpvFile(os = DesktopOs.LINUX, propertyDir = null, envDir = linuxDir.absolutePath, exeDir = null, cwd = tempRoot)?.absolutePath,
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun desktopVodDownloadHostResolvesDownloadsDirAndGuardsDeletion() {
        val tempRoot = Files.createTempDirectory("dialbird-vod-host-").toFile()
        try {
            val downloadsDir = File(tempRoot, "Downloads")
            val outsideFile = File(tempRoot, "outside.txt").apply { writeText("keep") }
            val host = DesktopVodDownloadPlatformHost(downloadsDir)

            val resolvedPath = host.downloadsDirPath()
            assertEquals(downloadsDir.absolutePath, resolvedPath)
            assertTrue(downloadsDir.isDirectory)

            val insideFile = File(downloadsDir, "movie.mp4").apply { writeText("video") }
            assertFalse("Must refuse deleting files outside downloadsDir", host.deleteLocalFile(outsideFile.absolutePath))
            assertTrue(outsideFile.exists())
            assertTrue(host.deleteLocalFile(insideFile.absolutePath))
            assertFalse(insideFile.exists())

            val cappedHost = DesktopVodDownloadPlatformHost(
                downloadsDir = downloadsDir,
                maxOfflineStorageBytesProvider = { 10L * 1024L * 1024L * 1024L },
            )
            assertEquals(10L * 1024L * 1024L * 1024L, cappedHost.maxOfflineStorageBytes())
            val clampedHost = DesktopVodDownloadPlatformHost(
                downloadsDir = downloadsDir,
                maxOfflineStorageBytesProvider = { -5L },
            )
            assertEquals(0L, clampedHost.maxOfflineStorageBytes())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun desktopGlContextReturnsNullGracefullyForNonMatchingHostOs() {
        // Ensures offscreen GL factories guard cleanly against mismatched host OSes without UnsatisfiedLinkError.
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val hostOs = when {
            osName.contains("win") -> DesktopOs.WINDOWS
            osName.contains("mac") || osName.contains("darwin") -> DesktopOs.MACOS
            else -> DesktopOs.LINUX
        }
        for (other in DesktopOs.entries) {
            if (other != hostOs) {
                assertNull(DesktopGlContext.createOffscreen(os = other))
            }
        }
    }
}
