package com.dialbird.app.windows.desktop

import com.dialbird.app.data.windows.WindowsPlatformPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Regression guards for the desktop runtime classpath and logs folder. */
class V343DesktopLoggingClasspathTest {
    @Test
    fun desktopRuntimeBindsSlf4jToJavaUtilLoggingNotNop() {
        val factory = Class.forName("org.slf4j.LoggerFactory").getMethod("getILoggerFactory").invoke(null)
        assertEquals("org.slf4j.jul.JDK14LoggerFactory", factory.javaClass.name)
        assertTrue(
            "slf4j-nop silences SMBJ/library diagnostics and must not ship on desktop",
            runCatching { Class.forName("org.slf4j.nop.NOPServiceProvider") }.isFailure,
        )
    }

    @Test
    fun desktopLogsDirectoryLivesUnderDataRoot() {
        val root = Files.createTempDirectory("dialbird-desktop-logs-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(root)
            assertEquals(File(paths.rootDir, "Logs"), paths.logsDir)
        } finally {
            root.deleteRecursively()
        }
    }
}
