package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class AuditRemediationDesktopAgentTest {
    @Test
    fun daemonPollCoalescesRunningWorkAndStopsOnDisable() = kotlinx.coroutines.test.runTest {
        var polls = 0
        var executions = 0
        val active = mutableSetOf<String>()
        DvrAgentRunner.runPollLoop(
            workerScope = this, inFlight = active,
            enabled = { polls < 4 }, stopping = { false }, intervalMs = 100L,
            due = { polls++; listOf("one", "one") },
            execute = { executions++; kotlinx.coroutines.delay(150L) },
        )
        assertEquals(4, polls)
        assertEquals(2, executions)
        assertTrue(active.isEmpty())
    }


    @Test
    fun wp01_cleanAndCorruptPrefsDoNotExplicitlyEnableDvrAndRootsHaveDistinctTaskNames() {
        val dirA = Files.createTempDirectory("dialbird-wp01-a-").toFile()
        val dirB = Files.createTempDirectory("dialbird-wp01-b-").toFile()
        try {
            val pathsA = WindowsPlatformPaths.detect(dirA).ensureDirectories()
            val pathsB = WindowsPlatformPaths.detect(dirB).ensureDirectories()

            // Fresh clean prefs must NOT trigger auto DVR logon registration.
            val cleanPrefs = WindowsPreferencesStore(pathsA)
            assertFalse(ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(cleanPrefs))

            // Corrupt prefs quarantined on load must also return false.
            pathsB.prefsFile.writeText("{corrupt-json", Charsets.UTF_8)
            val corruptPrefs = WindowsPreferencesStore(pathsB)
            assertFalse(ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(corruptPrefs))

            // Explicit opt-in enables DVR cleanly.
            ModuleGatingPolicy.persistModules(cleanPrefs, EnabledAppModules(iptvLive = true, dvrRecordings = true))
            assertTrue(ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(cleanPrefs))

            val schedA = WindowsTaskScheduler(pathsA)
            val schedB = WindowsTaskScheduler(pathsB)
            assertNotEquals(schedA.logonRecoveryTaskName(), schedB.logonRecoveryTaskName())
            assertTrue(schedA.isLogonRecoveryTaskName("\\Dialbird\\DVR_LogonRecovery"))
            assertTrue(schedA.isLogonRecoveryTaskName(schedB.logonRecoveryTaskName()))
        } finally {
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun wp02_base64DataDirPreservesCjkAndRejectsQuestionMarksOnWindows() {
        val sample = "C:\\Users\\tester\\sample é 数据"
        val encoded = DesktopPlatformPaths.encodeDataDirArgBase64(sample)
        assertTrue(encoded.all { it.code < 128 })
        assertEquals(sample, DesktopPlatformPaths.decodeDataDirArgBase64(encoded))

        val parsed = DvrAgentRunner.parseCliArgs(arrayOf("--probe", "--data-dir-b64", encoded))
        assertEquals(File(sample), parsed?.dataDir)
    }

    @Test
    fun wp03_regularFileAsDataRootFailsEnsureDirectoriesAndProbeWithoutOverwriting() {
        val dir = Files.createTempDirectory("dialbird-wp03-").toFile()
        val regularFile = File(dir, "not-a-dir.txt").apply { writeText("keep-me") }
        try {
            var threw = false
            try {
                DesktopPlatformPaths.detect(regularFile).ensureDirectories()
            } catch (_: IOException) {
                threw = true
            }
            assertTrue("ensureDirectories must reject an existing regular file", threw)
            assertEquals("keep-me", regularFile.readText())

            val exitCode = DvrAgentRunner.runCli(arrayOf("--probe", "--data-dir", regularFile.absolutePath))
            assertEquals(1, exitCode)
            assertEquals("keep-me", regularFile.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lnx02_sanitizeChildEnvironmentStripsJpackageMarkerAndAppLibDir() {
        val dir = Files.createTempDirectory("dialbird-lnx02-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(dir).ensureDirectories()
            val env = linkedMapOf(
                "_JPACKAGE_LAUNCHER" to "12345",
                "LD_LIBRARY_PATH" to "/tools/lib/x86_64-linux-gnu:/app/lib/app",
            )
            DesktopDvrAgentLauncher.sanitizeChildEnvironment(env, paths, isLinux = true)
            assertNull(env["_JPACKAGE_LAUNCHER"])
            assertEquals("/tools/lib/x86_64-linux-gnu", env["LD_LIBRARY_PATH"])
            assertEquals(paths.rootDir.absolutePath, env[DesktopPlatformPaths.ENV_DATA_DIR])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rc04_and_wp02_agentProbeReturnsJsonOnInvalidDataDirAndRefusesUnconfiguredDvr() {
        val prevOut = System.out
        val buf = java.io.ByteArrayOutputStream()
        try {
            System.setOut(java.io.PrintStream(buf, true, "UTF-8"))
            val invalidArg = if (com.dialbird.app.data.desktop.detectDesktopOs() == com.dialbird.app.data.desktop.DesktopOs.WINDOWS) {
                "C:\\bad?path"
            } else {
                "bad\u0000path"
            }
            val code = DvrAgentRunner.runCli(arrayOf("--probe", "--data-dir", invalidArg))
            assertEquals(2, code)
            assertEquals(2, DvrAgentRunner.runCli(arrayOf("--probe", "--data-dir", "bad\u0000path")))
        } finally {
            System.setOut(prevOut)
        }
        val json = buf.toString("UTF-8").trim()
        assertTrue("Expected structured JSON error from --probe, got: $json", json.contains("\"ok\":false"))

        val cleanDir = Files.createTempDirectory("dialbird-rc04-clean-").toFile()
        val nonexistentSubdir = File(cleanDir, "never-created-root")
        val corruptDir = Files.createTempDirectory("dialbird-rc04-corrupt-").toFile()
        try {
            val winPaths = WindowsPlatformPaths.detect(cleanDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(winPaths)
            assertFalse(ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(prefs))
            assertEquals(0, DvrAgentRunner.runCli(arrayOf("--recover", "--data-dir", cleanDir.absolutePath)))
            assertFalse("The module gate must prevent database creation", winPaths.databaseFile.exists())

            // Zero-arg MSIX StartupTask defaults to DAEMON, and unconfigured DAEMON must exit 0 without creating dirs.
            assertEquals(DvrAgentRunner.AgentCliMode.DAEMON, DvrAgentRunner.parseCliArgs(emptyArray())?.mode)
            assertEquals(0, DvrAgentRunner.runCli(arrayOf("--daemon", "--data-dir", nonexistentSubdir.absolutePath)))
            assertFalse("Unconfigured daemon must not create data dir", nonexistentSubdir.exists())

            // Malformed prefs file must also be refused in DAEMON mode without writing a PID file.
            val corruptPaths = WindowsPlatformPaths.detect(corruptDir).ensureDirectories()
            corruptPaths.prefsFile.writeText("{corrupt", Charsets.UTF_8)
            assertEquals(0, DvrAgentRunner.runCli(arrayOf("--daemon", "--data-dir", corruptDir.absolutePath)))
            assertFalse(DesktopDvrAgentLauncher.daemonPidFile(corruptPaths).exists())
        } finally {
            cleanDir.deleteRecursively()
            corruptDir.deleteRecursively()
        }
    }
}
