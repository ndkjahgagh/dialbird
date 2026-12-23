package com.dialbird.app.windows.agent

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

class CrossOsDvrSchedulerTest {

    @Test
    fun factorySelectsExpectedSchedulerPerDesktopOs() {
        val tempDir = Files.createTempDirectory("dialbird-sched-factory-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            assertTrue(DesktopDvrSchedulers.forCurrentOs(paths, DesktopOs.WINDOWS) is WindowsTaskScheduler)
            assertTrue(DesktopDvrSchedulers.forCurrentOs(paths, DesktopOs.LINUX) is LinuxSystemdScheduler)
            assertTrue(DesktopDvrSchedulers.forCurrentOs(paths, DesktopOs.MACOS) is MacOsLaunchdScheduler)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun linuxSystemdSchedulerGeneratesDeterministicUnitsAndQuotesSpecifiers() {
        val rootParent = Files.createTempDirectory("dialbird-linux-sched-").toFile()
        val dataDir = File(rootParent, "Data Dir %h/\$USER")
        val unitDir = File(rootParent, "systemd-user")
        val fakeAgent = File(rootParent, "bin/dialbird-dvr-agent").apply {
            parentFile.mkdirs()
            writeText("stub")
        }
        try {
            val paths = WindowsPlatformPaths.detect(dataDir)
            val commands = ArrayList<List<String>>()
            val scheduler = LinuxSystemdScheduler(
                paths = paths,
                unitDirOverride = unitDir,
                agentExeOverride = fakeAgent,
                commandRunner = { cmd ->
                    commands.add(cmd)
                    Result.success("OK")
                },
            )

            val futureMs = System.currentTimeMillis() + 300_000L
            val res = scheduler.scheduleRecordingTask(
                recordingId = "rec_linux-42",
                startEpochMs = futureMs,
                allowLoopback = true,
            )
            assertTrue(res.isSuccess)
            val taskName = res.getOrThrow()
            val expectedTask = scheduler.recordingTaskName("rec_linux-42")
            assertEquals(expectedTask, taskName)
            assertTrue(taskName.startsWith("dialbird-dvr-${schedulerRootDigest(paths)}-DVR_rec_linux-42"))

            val serviceFile = File(unitDir, "$taskName.service")
            val timerFile = File(unitDir, "$taskName.timer")
            assertTrue("Expected .service file written", serviceFile.isFile)
            assertTrue("Expected .timer file written", timerFile.isFile)

            val serviceText = serviceFile.readText(Charsets.UTF_8)
            assertTrue(serviceText.contains("Type=oneshot"))
            assertTrue(serviceText.contains("--record rec_linux-42"))
            assertTrue(serviceText.contains("--allow-loopback"))
            // Systemd specifiers % and $ in dataDir must be doubled inside ExecStart.
            assertTrue("Expected %%h escaping in ExecStart: $serviceText", serviceText.contains("%%h"))
            assertTrue("Expected \$\$USER escaping in ExecStart: $serviceText", serviceText.contains("\$\$USER"))

            val timerText = timerFile.readText(Charsets.UTF_8)
            assertTrue(timerText.contains("OnCalendar="))
            assertTrue(timerText.contains("AccuracySec=1s"))
            assertTrue(timerText.contains("Persistent=true"))
            assertTrue(timerText.contains("Unit=$taskName.service"))
            assertTrue(timerText.contains("WantedBy=timers.target"))

            assertTrue(commands.any { it == listOf("systemctl", "--user", "daemon-reload") })
            assertTrue(commands.any { it == listOf("systemctl", "--user", "enable", "--now", "--no-block", "$taskName.timer") })

            assertTrue(scheduler.queryTaskExists(taskName))
            assertTrue(scheduler.runTaskNow(taskName).isSuccess)
            assertTrue(commands.any { it == listOf("systemctl", "--user", "start", "--no-block", "$taskName.service") })

            val recovRes = scheduler.registerLogonRecoveryTask()
            assertTrue(recovRes.isSuccess)
            val recovService = File(unitDir, "${scheduler.logonRecoveryTaskName()}.service")
            assertTrue(recovService.isFile)
            assertTrue(recovService.readText(Charsets.UTF_8).contains("--daemon")) // D-22: unpackaged logon starts the daemon
            assertTrue(recovService.readText(Charsets.UTF_8).contains("Type=simple"))

            assertTrue(scheduler.deleteRecordingTask("rec_linux-42"))
            assertFalse(serviceFile.exists())
            assertFalse(timerFile.exists())
        } finally {
            rootParent.deleteRecursively()
        }
    }

    @Test
    fun linuxTimerThatCannotStartIsDisabledBeforeItsFilesAreRemoved() {
        val tempDir = Files.createTempDirectory("dialbird-linux-rollback-").toFile()
        try {
            val unitDir = File(tempDir, "units")
            val agent = File(tempDir, "dialbird-dvr-agent").apply { writeText("stub") }
            var timerPresentAtDisable: Boolean? = null
            val scheduler = LinuxSystemdScheduler(
                paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories(),
                unitDirOverride = unitDir,
                agentExeOverride = agent,
                commandRunner = { cmd ->
                    when {
                        "enable" in cmd -> Result.failure(IllegalStateException("enabled but not started"))
                        "disable" in cmd -> {
                            timerPresentAtDisable = File(unitDir, cmd.last()).isFile
                            Result.success("")
                        }
                        else -> Result.success("")
                    }
                },
            )
            val res = scheduler.scheduleRecordingTask("rec_linux-43", System.currentTimeMillis() + 300_000L)
            assertTrue(res.isFailure)
            assertEquals(true, timerPresentAtDisable)
            assertEquals(emptyList<String>(), unitDir.list().orEmpty().toList())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun linuxSystemdSchedulerRejectsInjectionInIdsUnitsAndControlChars() {
        val tempDir = Files.createTempDirectory("dialbird-linux-sec-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val scheduler = LinuxSystemdScheduler(
                paths = paths,
                unitDirOverride = File(tempDir, "units"),
                commandRunner = { Result.success("OK") },
            )
            val maliciousIds = listOf(
                "",
                "   ",
                "rec;rm -rf /",
                "rec\nExecStart=/bin/sh",
                "../escape",
                "--flag",
                "a/b",
                "a".repeat(65),
            )
            for (bad in maliciousIds) {
                try {
                    scheduler.recordingTaskName(bad)
                    fail("Expected recordingTaskName to reject '$bad'")
                } catch (_: IllegalArgumentException) {
                }
                try {
                    scheduler.scheduleRecordingTask(bad, System.currentTimeMillis() + 60_000L)
                    fail("Expected scheduleRecordingTask to reject '$bad'")
                } catch (_: IllegalArgumentException) {
                }
                try {
                    scheduler.deleteRecordingTask(bad)
                    fail("Expected deleteRecordingTask to reject '$bad'")
                } catch (_: IllegalArgumentException) {
                }
            }
            try {
                LinuxSystemdScheduler.quoteSystemdExecArg("bad\nExecStart=/bin/sh")
                fail("Expected newline in ExecStart arg to be rejected")
            } catch (_: IllegalArgumentException) {
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun macOsLaunchdSchedulerGeneratesValidXmlEscapedPlistAndLoadsViaLaunchctl() {
        val rootParent = Files.createTempDirectory("dialbird-mac-sched-").toFile()
        val dataDir = File(rootParent, "App & Support <Test> '1'")
        val agentsDir = File(rootParent, "LaunchAgents")
        val fakeAgent = File(rootParent, "MacOS/dialbird-dvr-agent").apply {
            parentFile.mkdirs()
            writeText("stub")
        }
        try {
            val paths = WindowsPlatformPaths.detect(dataDir)
            val commands = ArrayList<List<String>>()
            val scheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = agentsDir,
                agentExeOverride = fakeAgent,
                commandRunner = { cmd ->
                    commands.add(cmd)
                    Result.success("OK")
                },
                domainTargetProvider = { "gui/501" },
            )

            val futureMs = System.currentTimeMillis() + 300_000L
            val res = scheduler.scheduleRecordingTask(
                recordingId = "rec_mac-99",
                startEpochMs = futureMs,
            )
            assertTrue(res.isSuccess)
            val label = res.getOrThrow()
            val expectedLabel = scheduler.recordingTaskName("rec_mac-99")
            assertEquals(expectedLabel, label)

            val plistFile = File(agentsDir, "$label.plist")
            assertTrue("Expected plist file written", plistFile.isFile)
            val plistXml = plistFile.readText(Charsets.UTF_8)

            // Raw unescaped '&' or '<Test>' must not appear in XML.
            assertFalse(plistXml.contains("<Test>"))
            assertTrue(plistXml.contains("&amp;"))
            assertTrue(plistXml.contains("&lt;Test&gt;"))

            // Parse offline with external DTD loading disabled to verify valid XML structure.
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(plistXml)))
            val strings = doc.getElementsByTagName("string")
            val stringValues = (0 until strings.length).map { strings.item(it).textContent }
            assertTrue(stringValues.contains(label))
            assertTrue(stringValues.contains(fakeAgent.absolutePath))
            assertTrue(stringValues.contains(dataDir.absolutePath))
            assertTrue(stringValues.contains("rec_mac-99"))

            val keys = doc.getElementsByTagName("key")
            val keyNames = (0 until keys.length).map { keys.item(it).textContent }
            assertTrue(keyNames.contains("StartCalendarInterval"))
            assertTrue(keyNames.contains("ProgramArguments"))
            assertTrue(keyNames.contains("Month"))
            assertTrue(keyNames.contains("Day"))
            assertTrue(keyNames.contains("Hour"))
            assertTrue(keyNames.contains("Minute"))

            assertTrue(commands.any { it == listOf("launchctl", "bootstrap", "gui/501", plistFile.absolutePath) })
            assertTrue(scheduler.queryTaskExists(label))
            assertTrue(scheduler.runTaskNow(label).isSuccess)
            assertTrue(commands.any { it == listOf("launchctl", "start", label) })

            val recovRes = scheduler.registerLogonRecoveryTask()
            assertTrue(recovRes.isSuccess)
            val expectedRecov = scheduler.logonRecoveryTaskName()
            assertEquals(expectedRecov, recovRes.getOrThrow())
            val recovFile = File(agentsDir, "$expectedRecov.plist")
            assertTrue(recovFile.isFile)
            assertTrue(recovFile.readText(Charsets.UTF_8).contains("--daemon")) // D-22: unpackaged logon starts the daemon

            assertTrue(scheduler.deleteRecordingTask("rec_mac-99"))
            assertFalse(plistFile.exists())
            assertTrue(commands.any { it == listOf("launchctl", "bootout", "gui/501/$label") })
            assertFalse("Must never invoke deprecated launchctl unload -w", commands.any { "unload" in it || "-w" in it })
        } finally {
            rootParent.deleteRecursively()
        }
    }

    @Test
    fun macOsLaunchdSchedulerRejectsMaliciousIdsAndControlCharacters() {
        val tempDir = Files.createTempDirectory("dialbird-mac-sec-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val scheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = File(tempDir, "LaunchAgents"),
                commandRunner = { Result.success("OK") },
            )
            for (bad in listOf("", "../bad", "bad<xml>", "bad&id", "--flag", "a".repeat(65))) {
                try {
                    scheduler.recordingTaskName(bad)
                    fail("Expected rejection for '$bad'")
                } catch (_: IllegalArgumentException) {
                }
            }
            try {
                scheduler.buildRecordingPlist(
                    label = "com.dialbird.dvr.valid",
                    programArguments = listOf("/usr/bin/agent", "bad\narg"),
                    startEpochMs = System.currentTimeMillis() + 60_000L,
                )
                fail("Expected newline in ProgramArguments to be rejected")
            } catch (_: IllegalArgumentException) {
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
