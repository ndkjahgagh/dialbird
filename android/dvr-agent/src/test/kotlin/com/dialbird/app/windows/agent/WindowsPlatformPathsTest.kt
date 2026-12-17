package com.dialbird.app.windows.agent

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WindowsPlatformPathsTest {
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
