package com.dialbird.app

import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.desktop.DesktopDiagnosticsLogging
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.plex.PlexClient
import java.io.File
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Formatter
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** D-33 single version source + D-59 desktop/agent persistent logging and crash capture. */
class V343VersionAndDesktopLoggingTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        // Bounded so a regressed logging deadlock fails its test instead of hanging the whole test JVM.
        DesktopDiagnosticsLogging.current()?.let { installation ->
            Thread { installation.close() }.apply { isDaemon = true; start() }.join(10_000)
        }
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newLogsDir(): File =
        Files.createTempDirectory("dialbird-logs-test").toFile().also { tempDirs += it }.resolve("Logs")

    private fun gradleProperties(): Properties {
        val candidates = listOf(File("../gradle.properties"), File("gradle.properties"), File("android/gradle.properties"))
        val file = candidates.firstOrNull { it.isFile && it.readText().contains("dialbirdVersionName") }
        assertNotNull(file, "android/gradle.properties not found from ${File(".").absolutePath}")
        return Properties().apply { file.inputStream().use { load(it) } }
    }

    private fun readAllLogs(dir: File): String =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }.orEmpty().sortedBy { it.name }
            .joinToString("\n") { it.readText(Charsets.UTF_8) }

    @Test
    fun generatedVersionMatchesGradlePropertiesAndFeedsClientHeaders() {
        val props = gradleProperties()
        assertEquals(props.getProperty("dialbirdVersionName").trim(), DialbirdBuildConstants.VERSION_NAME)
        assertEquals(props.getProperty("dialbirdVersionCode").trim().toInt(), DialbirdBuildConstants.VERSION_CODE)
        assertEquals(DialbirdBuildConstants.VERSION_NAME, PlexClient.PLEX_VERSION)
        assertEquals(DialbirdBuildConstants.VERSION_NAME, JellyfinClient.CLIENT_VERSION)
        assertEquals("Dialbird/${DialbirdBuildConstants.VERSION_NAME}", UserAgentPresets.DIALBIRD)
    }

    @Test
    fun desktopPathsExposeLogsDirectoryUnderDataRoot() {
        val root = Files.createTempDirectory("dialbird-paths-test").toFile().also { tempDirs += it }
        val paths = DesktopPlatformPaths.detect(root)
        assertEquals(File(paths.rootDir, "Logs"), paths.logsDir)
        assertTrue(DesktopOs.entries.isNotEmpty())
    }

    @Test
    fun slf4jRoutesToJavaUtilLoggingOnDesktop() {
        val factory = Class.forName("org.slf4j.LoggerFactory").getMethod("getILoggerFactory").invoke(null)
        assertEquals("org.slf4j.jul.JDK14LoggerFactory", factory.javaClass.name)
        assertTrue(runCatching { Class.forName("org.slf4j.nop.NOPServiceProvider") }.isFailure, "slf4j-nop must not be on the desktop classpath")
    }

    @Test
    fun installWritesRedactedLogStderrAndSlf4jToRotatingFile() {
        val logsDir = newLogsDir()
        val originalErr = System.err
        val installation = DesktopDiagnosticsLogging.install(logsDir, DesktopDiagnosticsLogging.DESKTOP_LOG_BASE_NAME)
        assertNotNull(installation)
        assertSame(installation, DesktopDiagnosticsLogging.install(logsDir, DesktopDiagnosticsLogging.DESKTOP_LOG_BASE_NAME))

        Logger.getLogger("com.dialbird.test").info("jul-line http://alice:s3cr3tpw@example.invalid:8080/get.php?username=u&password=hunter22")
        System.err.println("stderr-line /live/someuser/somepass/123.ts")
        val slf4j = Class.forName("org.slf4j.LoggerFactory").getMethod("getLogger", String::class.java).invoke(null, "com.dialbird.slf4j")
        slf4j.javaClass.getMethod("warn", String::class.java).invoke(slf4j, "slf4j-line")
        installation.flush()

        val text = readAllLogs(logsDir)
        assertTrue(File(logsDir, "desktop-0.log").isFile, "expected desktop-0.log in ${logsDir.listFiles()?.map { it.name }}")
        assertTrue(text.contains("Dialbird desktop ${DialbirdBuildConstants.VERSION_NAME}"), text)
        assertTrue(text.contains("jul-line"), text)
        assertTrue(text.contains("stderr-line"), text)
        assertTrue(text.contains("slf4j-line"), text)
        assertFalse(text.contains("s3cr3tpw"), text)
        assertFalse(text.contains("hunter22"), text)
        assertFalse(text.contains("somepass"), text)

        installation.close()
        assertSame(originalErr, System.err)
    }

    @Test
    fun uncaughtExceptionIsRecordedWithStackTraceAndPreviousHandlerRestored() {
        val logsDir = newLogsDir()
        val previous = Thread.UncaughtExceptionHandler { _, _ -> }
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(previous)
        try {
            val installation = DesktopDiagnosticsLogging.install(logsDir, DesktopDiagnosticsLogging.AGENT_LOG_BASE_NAME)
            assertNotNull(installation)
            val worker = Thread { throw IllegalStateException("boom-from-worker") }.apply { name = "crash-test-worker" }
            worker.start()
            worker.join(5_000)
            installation.flush()

            val text = readAllLogs(logsDir)
            assertTrue(File(logsDir, "dvr-agent-0.log").isFile)
            assertTrue(text.contains("SEVERE"), text)
            assertTrue(text.contains("crash-test-worker"), text)
            assertTrue(text.contains("java.lang.IllegalStateException: boom-from-worker"), text)
            assertTrue(text.contains("\tat "), "stack trace expected: $text")

            installation.close()
            assertSame(previous, Thread.getDefaultUncaughtExceptionHandler())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun logFilesRotateBySize() {
        val logsDir = newLogsDir()
        val installation = DesktopDiagnosticsLogging.install(
            logsDir,
            "rotate",
            limitBytes = 16 * 1024,
            fileCount = 3,
            captureStderr = false,
            installCrashHandler = false,
        )
        assertNotNull(installation)
        val logger = Logger.getLogger("com.dialbird.rotate")
        val payload = "x".repeat(200)
        repeat(400) { logger.info("line-$it $payload") }
        installation.flush()
        installation.close()

        val names = logsDir.listFiles().orEmpty().map { it.name }.filter { it.endsWith(".log") }.toSet()
        assertTrue("rotate-0.log" in names && "rotate-1.log" in names, "rotation expected: $names")
        assertFalse("rotate-3.log" in names, "file count must be bounded: $names")
        logsDir.listFiles().orEmpty().filter { it.name.endsWith(".log") }.forEach { f ->
            assertTrue(f.length() <= 16 * 1024 + 1024, "${f.name} exceeded the rotation limit: ${f.length()}")
        }
    }

    @Test
    fun handlerFailureReportedWhileAnotherThreadWritesStderrDoesNotDeadlock() {
        val logsDir = newLogsDir()
        val installation = DesktopDiagnosticsLogging.install(logsDir, "deadlock", installCrashHandler = false)
        assertNotNull(installation)
        val failingThread = "log-failure-thread"
        val failingEntered = CountDownLatch(1)
        val writerStarting = CountDownLatch(1)
        installation.fileHandler.formatter = object : Formatter() {
            override fun format(record: LogRecord): String {
                if (Thread.currentThread().name == failingThread) {
                    // Hold the FileHandler monitor until the other thread is inside System.err.println.
                    failingEntered.countDown()
                    writerStarting.await(5, TimeUnit.SECONDS)
                    Thread.sleep(300)
                }
                throw IllegalStateException("simulated log write failure")
            }
        }
        val failing = Thread { Logger.getLogger("com.dialbird.deadlock").warning("trigger") }.apply {
            name = failingThread
            isDaemon = true
        }
        val writer = Thread {
            failingEntered.await(5, TimeUnit.SECONDS)
            writerStarting.countDown()
            System.err.println("stderr-while-handler-fails")
        }.apply {
            name = "stderr-writer-thread"
            isDaemon = true
        }
        failing.start()
        writer.start()
        failing.join(10_000)
        writer.join(10_000)
        val stuck = listOf(failing, writer).filter { it.isAlive }.map { it.name }
        assertTrue(stuck.isEmpty(), "logging deadlocked: $stuck still blocked")
        installation.close()
    }
}
