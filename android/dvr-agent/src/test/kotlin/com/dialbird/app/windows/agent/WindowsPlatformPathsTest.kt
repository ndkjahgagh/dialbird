package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WindowsPlatformPathsTest {
    @Test
    fun packagedDaemonAndScheduledLaunchesKeepVideosUnlessUserChoseAnOverride() {
        val tempDir = Files.createTempDirectory("dialbird-packaged-launch-").toFile()
        try {
            val root = tempDir.resolve("LocalState/Dialbird")
            val videos = tempDir.resolve("Videos/Dialbird")
            // Simulate package identity outside Windows without querying a real package or profile.
            val constructor = DesktopPlatformPaths::class.java.getDeclaredConstructor(
                DesktopOs::class.java, Boolean::class.javaPrimitiveType, String::class.java,
                String::class.java, File::class.java, File::class.java,
            )
            fun packaged(mediaBase: File?) = WindowsPlatformPaths.fromDesktopPaths(
                constructor.newInstance(DesktopOs.WINDOWS, true, "test-package", "test-family", root, mediaBase),
            )
            val paths = packaged(videos)
            val daemon = DvrAgentRunner.resolveDaemonPaths(paths)
            assertSame(paths.asDesktopPaths(), daemon.desktop)
            assertSame(daemon.desktop, WindowsPlatformPaths.detect(daemon.desktop.rootDir).asDesktopPaths())
            val explicit = WindowsPlatformPaths.detect(File(daemon.desktop.rootDir.absolutePath))
            assertEquals(root.resolve("Recordings"), explicit.recordingsDir)
            assertEquals(root.resolve("Downloads"), explicit.downloadsDir)
            assertEquals(root.resolve("dialbird.db"), daemon.windows.databaseFile)
            assertEquals(videos.resolve("Recordings"), daemon.windows.recordingsDir)
            assertEquals(videos.resolve("Downloads"), daemon.windows.downloadsDir)
            assertFalse(root.resolve("Recordings").exists())
            assertFalse(root.resolve("Downloads").exists())

            val scheduled = WindowsTaskScheduler(paths)
            val launch = scheduled.resolveAgentCommand()
            assertTrue(launch.baseArguments.isEmpty())
            assertEquals("--record demo", scheduled.buildRecordingArguments(launch, "demo", false))
            val env = mutableMapOf(DesktopPlatformPaths.ENV_DATA_DIR to "stale")
            DesktopDvrAgentLauncher.sanitizeChildEnvironment(env, paths, isLinux = false)
            assertFalse(DesktopPlatformPaths.ENV_DATA_DIR in env)

            // Even an override equal to the auto-detected root is a user's explicit choice.
            val custom = packaged(null)
            val customScheduler = WindowsTaskScheduler(custom)
            val args = customScheduler.resolveAgentCommand().baseArguments + "--daemon"
            val cliDir = checkNotNull(DvrAgentRunner.parseCliArgs(args.toTypedArray())?.dataDir)
            assertEquals(root, cliDir)
            assertEquals(root.resolve("Recordings"), WindowsPlatformPaths.detect(cliDir).recordingsDir)
            assertTrue(customScheduler.scheduleCommandVersion() != scheduled.scheduleCommandVersion())
            DesktopDvrAgentLauncher.sanitizeChildEnvironment(env, custom, isLinux = false)
            assertEquals(root.absolutePath, env[DesktopPlatformPaths.ENV_DATA_DIR])
            assertEquals(root.resolve("Downloads"), DesktopPlatformPaths.detect(envOverride = env).downloadsDir)
            assertEquals(root.resolve("Recordings"), custom.recordingsDir)

            val previous = root.resolve("Recordings/demo/part.ts")
            previous.parentFile.mkdirs()
            previous.writeBytes(ByteArray(188))
            root.resolve("Downloads").mkdirs()
            assertEquals(listOf(root.resolve("Recordings"), root.resolve("Downloads")), daemon.desktop.legacyMediaDirsForPlayback())
            val row = Recording(
                id = "demo", channelId = "c", sourceId = "s", channelTitle = "Demo", groupKey = "g",
                feedKey = "f", title = "Sample", startMs = 1, endMs = 2, status = Recording.COMPLETE,
            )
            val prefs = InMemoryPreferencesStore()
            assertEquals(listOf(previous), WindowsRecordingStorage.resolveLocalPlayableFiles(row, paths, prefs))
            assertEquals(videos.resolve("Recordings/demo"), WindowsRecordingStorage.resolveRecordingDir(row, paths, prefs))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resolvesUnvirtualizedPathsDeterministically() {
        val tempDir = Files.createTempDirectory("dialbird-win-paths-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val expectedSuffix = if (detectDesktopOs() == DesktopOs.WINDOWS) "dpapi.json" else "vault.json"
            assertFalse(paths.isPackaged)
            assertEquals(tempDir.absoluteFile, paths.rootDir)
            assertEquals(tempDir.resolve("dialbird.db").absoluteFile, paths.databaseFile)
            assertEquals(tempDir.resolve("prefs.json").absoluteFile, paths.prefsFile)
            assertEquals(tempDir.resolve("secrets.$expectedSuffix").absoluteFile, paths.secretsFile)
            assertEquals(tempDir.resolve("tls-keys.$expectedSuffix").absoluteFile, paths.tlsKeysFile)
            assertTrue(paths.recordingsDir.isDirectory)
            assertTrue(paths.cacheDir.isDirectory)
            assertTrue(paths.backupsDir.isDirectory)
            assertTrue(paths.dvrLogsDir.isDirectory)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun packagedFamilyPropertyUsesLocalStateLayout() {
        val prev = System.getProperty(WindowsPlatformPaths.PROP_PACKAGE_FAMILY)
        try {
            System.setProperty(WindowsPlatformPaths.PROP_PACKAGE_FAMILY, "Dialbird.Test_12345")
            val paths = WindowsPlatformPaths.detect(overrideRootDir = null)
            val norm = paths.rootDir.absolutePath.replace('\\', '/')
            assertTrue("Expected Packages/<PFN>/LocalState/Dialbird path, got $norm",
                norm.endsWith("Packages/Dialbird.Test_12345/LocalState/Dialbird"))
        } finally {
            if (prev == null) System.clearProperty(WindowsPlatformPaths.PROP_PACKAGE_FAMILY)
            else System.setProperty(WindowsPlatformPaths.PROP_PACKAGE_FAMILY, prev)
        }
    }
}
