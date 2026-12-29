package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WaveP34ASchedulersTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ==================== M40: Per-root task/unit/label isolation ====================

    @Test
    fun m40_twoDataRootsNeverListOrDeleteEachOthersTasks() {
        val rootA = tempFolder.newFolder("install-a")
        val rootB = tempFolder.newFolder("install-b")
        val pathsA = WindowsPlatformPaths.detect(rootA).ensureDirectories()
        val pathsB = WindowsPlatformPaths.detect(rootB).ensureDirectories()
        val fakeAgent = File(tempFolder.root, "dialbird-dvr-agent").apply { writeText("stub") }

        val winTasks = linkedSetOf<String>()
        val winA = WindowsTaskScheduler(paths = pathsA, agentExeOverride = fakeAgent, commandRunner = { cmd ->
            if ("/Query" in cmd && "CSV" in cmd) {
                Result.success(winTasks.joinToString("\n") { "\"$it\",\"Ready\"" })
            } else {
                Result.success("OK")
            }
        })
        val winB = WindowsTaskScheduler(paths = pathsB, agentExeOverride = fakeAgent, commandRunner = { cmd ->
            if ("/Query" in cmd && "CSV" in cmd) {
                Result.success(winTasks.joinToString("\n") { "\"$it\",\"Ready\"" })
            } else {
                Result.success("OK")
            }
        })
        assertNotEquals(winA.recordingTaskName("rec_1"), winB.recordingTaskName("rec_1"))
        winTasks.add(winA.recordingTaskName("rec_a"))
        winTasks.add(winB.recordingTaskName("rec_b"))
        assertEquals(setOf("rec_a"), winA.listScheduledRecordingIds())
        assertEquals(setOf("rec_b"), winB.listScheduledRecordingIds())

        val sharedUnitDir = tempFolder.newFolder("systemd-units")
        val linuxA = LinuxSystemdScheduler(pathsA, unitDirOverride = sharedUnitDir, agentExeOverride = fakeAgent, commandRunner = { Result.success("OK") })
        val linuxB = LinuxSystemdScheduler(pathsB, unitDirOverride = sharedUnitDir, agentExeOverride = fakeAgent, commandRunner = { Result.success("OK") })
        assertNotEquals(linuxA.recordingTaskName("rec_1"), linuxB.recordingTaskName("rec_1"))
        File(sharedUnitDir, "${linuxA.recordingTaskName("rec_a")}.timer").writeText("[Timer]\n")
        File(sharedUnitDir, "${linuxB.recordingTaskName("rec_b")}.timer").writeText("[Timer]\n")
        assertEquals(setOf("rec_a"), linuxA.listScheduledRecordingIds())
        assertEquals(setOf("rec_b"), linuxB.listScheduledRecordingIds())

        val sharedAgentsDir = tempFolder.newFolder("launch-agents")
        val macA = MacOsLaunchdScheduler(pathsA, launchAgentsDirOverride = sharedAgentsDir, agentExeOverride = fakeAgent, commandRunner = { Result.success("OK") }, domainTargetProvider = { "gui/501" })
        val macB = MacOsLaunchdScheduler(pathsB, launchAgentsDirOverride = sharedAgentsDir, agentExeOverride = fakeAgent, commandRunner = { Result.success("OK") }, domainTargetProvider = { "gui/501" })
        assertNotEquals(macA.recordingTaskName("rec_1"), macB.recordingTaskName("rec_1"))
        File(sharedAgentsDir, "${macA.recordingTaskName("rec_a")}.plist").writeText("<plist/>")
        File(sharedAgentsDir, "${macB.recordingTaskName("rec_b")}.plist").writeText("<plist/>")
        assertEquals(setOf("rec_a"), macA.listScheduledRecordingIds())
        assertEquals(setOf("rec_b"), macB.listScheduledRecordingIds())
    }

    // ==================== M161: stoppedByUser takes precedence over daemonShutdownMidWindow ====================

    @Test
    fun m161_classifyCaptureOutcome_prefersStoppedByUserOverDaemonShutdown() {
        val (status, code, _) = WindowsDvrExecutor.classifyCaptureOutcome(
            hasMedia = true,
            captureError = null,
            stoppedByUser = true,
            wasCancelled = true,
            captureNote = "",
            storageFallback = null,
            resumed = false,
            daemonShutdownMidWindow = true,
            startedLate = false,
        )
        assertEquals(Recording.PARTIAL, status)
        assertEquals(RecordingDetailCodes.STOPPED_BY_USER, code)
    }

    // ==================== M174 & M182: LogonTrigger UserId & EndBoundary / DeleteExpiredTaskAfter ====================

    @Test
    fun m174_m182_windowsTaskXml_includesUserIdOnLogonAndExpiryOnRecordingTasks() {
        val root = tempFolder.newFolder("win-xml")
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val fakeAgent = File(tempFolder.root, "dialbird-dvr-agent.exe").apply { writeText("stub") }
        val xmls = ArrayList<String>()
        val win = WindowsTaskScheduler(paths = paths, agentExeOverride = fakeAgent, commandRunner = { cmd ->
            val idx = cmd.indexOf("/XML")
            if (idx >= 0 && idx + 1 < cmd.size) {
                val bytes = File(cmd[idx + 1]).readBytes()
                xmls.add(String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE))
            }
            Result.success("OK")
        })

        assertTrue(win.registerLogonRecoveryTask().isSuccess)
        val logonXml = xmls.last()
        val expectedUser = WindowsTaskScheduler.currentWindowsUserId()
        if (!expectedUser.isNullOrBlank()) {
            assertTrue("Expected <UserId> in LogonTrigger: $logonXml", "<UserId>" in logonXml)
        }

        val start = System.currentTimeMillis() + 60_000L
        val end = start + 3_600_000L
        assertTrue(win.scheduleRecordingWindowTask("rec_exp", start, end).isSuccess)
        val recXml = xmls.last()
        assertTrue("Expected <EndBoundary> inside TimeTrigger: $recXml", "<EndBoundary>" in recXml)
        assertTrue("Expected <DeleteExpiredTaskAfter>PT0S</DeleteExpiredTaskAfter>: $recXml", "<DeleteExpiredTaskAfter>PT0S</DeleteExpiredTaskAfter>" in recXml)
    }

    // ==================== P58: Hash-skip unchanged tasks & Linux single batched reload/enable ====================

    @Test
    fun linuxReconciliationRepairsPartialDisabledAndRelocatedUnits() {
        val paths = WindowsPlatformPaths.detect(tempFolder.newFolder("data")).ensureDirectories()
        val units = tempFolder.newFolder("units")
        val oldAgent = tempFolder.newFile("old-agent")
        val desired = mapOf("rec1" to System.currentTimeMillis() + 600_000L)
        var enabled = true
        var active = true
        var listedTimer = ""
        val commands = mutableListOf<List<String>>()
        fun scheduler(agent: File) = LinuxSystemdScheduler(
            paths, unitDirOverride = units, agentExeOverride = agent,
            commandRunner = { cmd ->
                commands.add(cmd)
                when {
                    "list-units" in cmd -> Result.success(if (active || "--state=active" !in cmd) listedTimer else "")
                    "list-unit-files" in cmd -> Result.success("$listedTimer " + if (enabled) "enabled" else "disabled")
                    else -> Result.success("")
                }
            },
        )
        val original = scheduler(oldAgent)
        val name = original.recordingTaskName("rec1")
        val service = original.serviceUnitFile(name)
        val timer = original.timerUnitFile(name)
        fun verifyRepair(current: LinuxSystemdScheduler) {
            commands.clear()
            val result = current.reconcileRecordingTasks(desired)
            assertTrue(result.failedTaskIds.isEmpty())
            assertEquals(listOf("rec1"), result.updatedTaskIds)
            assertTrue(service.isFile && timer.isFile)
            assertEquals(1, commands.count { "daemon-reload" in it })
            assertEquals(1, commands.count { "enable" in it && timer.name in it })
        }
        verifyRepair(original)
        assertTrue(service.readText().contains("old-agent"))
        assertTrue(timer.delete())
        verifyRepair(original)
        assertTrue(service.delete())
        verifyRepair(original)
        assertTrue(timer.delete() && service.delete())
        verifyRepair(original)
        listedTimer = timer.name
        assertTrue(timer.delete() && service.delete())
        verifyRepair(original)
        enabled = false
        verifyRepair(original)
        enabled = true
        active = false
        verifyRepair(original)
        active = true
        assertTrue(oldAgent.delete())
        val moved = scheduler(tempFolder.newFile("new-agent"))
        verifyRepair(moved)
        assertTrue(service.readText().contains("new-agent"))
        assertFalse(service.readText().contains("old-agent"))
        assertTrue(moved.reconcileRecordingTasks(desired).updatedTaskIds.isEmpty())
    }

    @Test
    fun p58_reconcileSkipsUnchangedSchedules_andLinuxBatchesDaemonReloadAndEnable() {
        val root = tempFolder.newFolder("p58-linux")
        val unitDir = tempFolder.newFolder("p58-units")
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val fakeAgent = File(tempFolder.root, "dialbird-dvr-agent").apply { writeText("stub") }
        val commands = ArrayList<List<String>>()
        var disabledTimer: String? = null
        val linux = LinuxSystemdScheduler(
            paths = paths,
            unitDirOverride = unitDir,
            agentExeOverride = fakeAgent,
            commandRunner = { cmd ->
                commands.add(cmd)
                if ("--state=active" in cmd) {
                    Result.success(cmd.filter { it.endsWith(".timer") }.joinToString("\n") { "$it loaded active waiting" })
                } else if ("list-unit-files" in cmd) {
                    Result.success(cmd.filter { it.endsWith(".timer") }.reversed().joinToString("\n") {
                        if (it == disabledTimer) "$it disabled enabled" else "$it enabled disabled"
                    })
                } else Result.success("OK")
            },
        )
        val start1 = System.currentTimeMillis() + 600_000L
        val start2 = start1 + 3_600_000L
        val desired = linkedMapOf("rec_1" to start1, "rec_2" to start2)

        val first = linux.reconcileRecordingTasks(desiredSchedules = desired)
        assertEquals(listOf("rec_1", "rec_2"), first.updatedTaskIds)
        assertEquals(1, commands.count { "daemon-reload" in it })
        assertEquals(1, commands.count { "enable" in it })

        commands.clear()
        val second = linux.reconcileRecordingTasks(desiredSchedules = desired)
        assertTrue("Second reconcile with identical hashes must skip OS task writes", second.updatedTaskIds.isEmpty())
        assertFalse(commands.any { "daemon-reload" in it })
        assertFalse(commands.any { "enable" in it })
        val listing = commands.single { "list-unit-files" in it }
        assertEquals(2, listing.count { it.endsWith(".timer") })
        assertFalse(commands.any { "is-enabled" in it })

        commands.clear()
        disabledTimer = linux.timerUnitFile(linux.recordingTaskName("rec_2")).name
        val repaired = linux.reconcileRecordingTasks(desiredSchedules = desired)
        assertEquals(listOf("rec_2"), repaired.updatedTaskIds)
        assertEquals(1, commands.count { "list-unit-files" in it })
        assertFalse(commands.any { "is-enabled" in it })
    }
}
