package com.dialbird.app.windows.agent
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import java.nio.file.Files
import org.junit.Test
import org.junit.Assert.*

class SchedulerAuditTest {
    @Test fun linuxSeparateRoots() = compare(DesktopOs.LINUX)
    @Test fun macSeparateRoots() = compare(DesktopOs.MACOS)
    private fun compare(os:DesktopOs) {
        val temp = Files.createTempDirectory("dial-roots").toFile()
        try {
            fun scheduler(name:String):DesktopDvrScheduler {
                val path=DesktopPlatformPaths.detect(overrideRootDir=temp.resolve(name), osOverride=os)
                return DesktopDvrSchedulers.forCurrentOs(WindowsPlatformPaths.fromDesktopPaths(path), os)
            }
            val a=scheduler("Family")
            val b=scheduler("family")
            assertNotEquals("Different paths on a case-sensitive volume need distinct recovery tasks",a.logonRecoveryTaskName(),b.logonRecoveryTaskName())
            assertNotEquals(a.recordingTaskName("id1"),b.recordingTaskName("id1"))
        } finally { temp.deleteRecursively() }
    }
    @Test fun legacyLinuxCleanupRequiresAnExactDataDirectory() {
        val temp = Files.createTempDirectory("dial-migrate").toFile()
        try {
            val root = temp.resolve("Family")
            val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
            val units = temp.resolve("units").apply { mkdirs() }
            val commands = mutableListOf<List<String>>()
            val scheduler = LinuxSystemdScheduler(paths, unitDirOverride = units,
                commandRunner = { command -> commands.add(command); Result.success("inactive") })
            val prefix = "dialbird-dvr-" + schedulerRootDigest(paths, legacy = true) + "-DVR_"
            fun seed(id: String, directory: String) = units.resolve("$prefix$id.service").apply {
                writeText(scheduler.buildServiceUnit("recording", listOf("agent", "--data-dir", directory, "--record", id)))
            }
            val own = seed("one", root.absolutePath)
            val foreign = seed("two", temp.resolve("family").absolutePath)
            val active = seed("three", root.absolutePath)
            scheduler.retireLegacyRegistrations(setOf("three"))
            assertFalse(own.exists())
            assertTrue(foreign.exists())
            assertTrue(active.exists())
            assertFalse("A service may have started after the activity check", commands.any { "stop" in it })
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test fun legacyMacCleanupKeepsTheOtherCaseAndRunningJob() {
        val temp = Files.createTempDirectory("dial-mac-migrate").toFile()
        try {
            val root = temp.resolve("Family & Friends")
            val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
            val agents = temp.resolve("LaunchAgents").apply { mkdirs() }
            val commands = mutableListOf<List<String>>()
            val scheduler = MacOsLaunchdScheduler(paths, launchAgentsDirOverride = agents,
                commandRunner = { command -> commands.add(command); Result.success("") },
                domainTargetProvider = { "gui/501" })
            val prefix = "com.dialbird.dvr." + schedulerRootDigest(paths, legacy = true) + "."
            fun seed(id: String, directory: String) = agents.resolve("$prefix$id.plist").apply {
                writeText(scheduler.buildRecordingPlist("$prefix$id",
                    listOf("agent", "--data-dir", directory, "--record", id), 5_000L, java.time.ZoneOffset.UTC))
            }
            val own = seed("one", root.absolutePath)
            val foreign = seed("two", temp.resolve("family & friends").absolutePath)
            val active = seed("three", root.absolutePath)
            scheduler.xpcServiceNameProvider = { active.nameWithoutExtension }
            scheduler.retireLegacyRegistrations(emptySet())
            assertFalse(own.exists())
            assertTrue(foreign.exists())
            assertTrue(active.exists())
            assertEquals("gui/501/${own.nameWithoutExtension}", commands.single().last())
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test fun disabledWindowsJob() {
        val temp = Files.createTempDirectory("dial-task").toFile()
        try {
            val paths=WindowsPlatformPaths.detect(temp).ensureDirectories()
            var task=""
            val exe=temp.resolve("agent.exe").apply{writeText("stub")}
            var writes=0
            var enabled=true
            var listingAvailable = true
            val scheduler=WindowsTaskScheduler(paths, agentExeOverride=exe,commandRunner={ cmd ->
                when {
                    "/Create" in cmd -> { task=cmd[cmd.indexOf("/TN")+1];writes++;Result.success("") }
                    "/XML" in cmd -> Result.success("<Task><Settings><Enabled>$enabled</Enabled></Settings></Task>")
                    "CSV" in cmd && !listingAvailable -> Result.failure(IllegalStateException("Query timed out"))
                    "/Query" in cmd -> Result.success(if(task.isEmpty()) "" else "\"$task\",\"N/A\",\"Disabled\"")
                    else -> error("Unexpected command")
                }
            })
            val plan=mapOf("rec001" to System.currentTimeMillis()+3_600_000L)
            scheduler.reconcileRecordingTasks(plan)
            assertEquals(1,writes)
            assertTrue("rec001" in scheduler.listScheduledRecordingIds())
            assertTrue(scheduler.reconcileRecordingTasks(plan).failedTaskIds.isEmpty())
            assertEquals(1, writes)
            enabled=false
            val second=scheduler.reconcileRecordingTasks(plan)
            assertTrue("Disabled registration silently reused. $second", "rec001" in second.failedTaskIds)
            assertEquals(1, writes)
            listingAvailable = false
            assertTrue("An unavailable list must not authorize overwriting a disabled task",
                "rec001" in scheduler.reconcileRecordingTasks(plan).failedTaskIds)
            assertEquals(1, writes)
            listingAvailable = true
            task=""
            scheduler.reconcileRecordingTasks(plan)
            assertEquals(2, writes)
        } finally { temp.deleteRecursively() }
    }
}
