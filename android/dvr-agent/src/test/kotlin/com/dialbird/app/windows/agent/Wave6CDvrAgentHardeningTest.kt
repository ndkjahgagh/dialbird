package com.dialbird.app.windows.agent

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.windows.WindowsPlatformPaths
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files

class Wave6CDvrAgentHardeningTest {

    private fun javaExe(): String {
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val bin = if (isWin) "bin/java.exe" else "bin/java"
        return File(System.getProperty("java.home"), bin).absolutePath
    }

    @Test
    fun dvrAgentProbeAndVersionReportCurrentVersion() {
        assertEquals(DialbirdBuildConstants.VERSION_NAME, DvrAgentRunner.AGENT_VERSION)

        val tempDir = Files.createTempDirectory("dialbird-wave6c-probe-").toFile()
        val origOut = System.out
        try {
            val probeBuf = ByteArrayOutputStream()
            System.setOut(PrintStream(probeBuf, true, Charsets.UTF_8))
            val probeCode = DvrAgentRunner.runCli(arrayOf("--probe", "--data-dir", tempDir.absolutePath))
            assertEquals(0, probeCode)
            val probeText = probeBuf.toString(Charsets.UTF_8).trim()
            assertFalse("Probe output must not contain stale 3.3.0: $probeText", probeText.contains("3.3.0"))
            val obj = Json.parseToJsonElement(probeText).jsonObject
            assertTrue(obj["ok"]!!.jsonPrimitive.boolean)
            assertEquals("dialbird-dvr-agent", obj["app"]!!.jsonPrimitive.content)
            assertEquals(DialbirdBuildConstants.VERSION_NAME, obj["version"]!!.jsonPrimitive.content)

            val verBuf = ByteArrayOutputStream()
            System.setOut(PrintStream(verBuf, true, Charsets.UTF_8))
            val verCode = DvrAgentRunner.runCli(arrayOf("--version"))
            assertEquals(0, verCode)
            val verText = verBuf.toString(Charsets.UTF_8).trim()
            assertTrue("Expected ${DialbirdBuildConstants.VERSION_NAME} in --version output: $verText", verText.contains(DialbirdBuildConstants.VERSION_NAME))

            assertEquals(2, DvrAgentRunner.runCli(arrayOf("--probe", "--version")))
        } finally {
            System.setOut(origOut)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun redactUrlAndSecretsMasksBasicAuthQueryParamsAndOpaquePathTokens() {
        val secretUrl =
            "https://user99:superSecretPass@tv.example.com:8443/live/abcdef0123456789abcdef/stream.ts?token=tok_secret_123&auth=hmac_999"
        val secrets = SourceSecrets(
            xtreamUsername = "user99",
            xtreamPassword = "superSecretPass",
            playlistUrl = secretUrl,
        )
        val redacted = WindowsDvrExecutor.redactUrlAndSecrets("Capture error on $secretUrl", secrets)
        for (leaked in listOf(
            "user99",
            "superSecretPass",
            "tok_secret_123",
            "hmac_999",
            "abcdef0123456789abcdef",
        )) {
            assertFalse("Redacted text leaked '$leaked': $redacted", redacted.contains(leaked))
        }
        assertTrue("Expected masked URL in output: $redacted", redacted.contains("https://***@tv.example.com:8443/live/***/stream.ts"))
        assertEquals(
            "Failed http://tv.example.com/***/***/42.ts and http://***@tv.example.com/live/***/***/7.ts",
            WindowsDvrExecutor.redactUrlAndSecrets(
                "Failed http://tv.example.com/someone/hunter2/42.ts and http://a:b@tv.example.com/live/someone/hunter2/7.ts",
            ),
        )
    }



    @Test
    fun crossOsSchedulersHandleIdempotentUpdatesReconcileSanitizationAndBoundedTimeouts() {
        val tempDir = Files.createTempDirectory("dialbird-wave6c-sched-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val fakeAgent = File(tempDir, "bin/dialbird-dvr-agent").apply {
                parentFile.mkdirs()
                writeText("stub")
            }

            // --- 1. MacOsLaunchdScheduler parity: idempotency, padding update, reconcile, bounded timeout ---
            val macAgentsDir = File(tempDir, "LaunchAgents")
            val macCommands = ArrayList<List<String>>()
            val loadedLabels = HashSet<String>()
            val macScheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = macAgentsDir,
                agentExeOverride = fakeAgent,
                commandRunner = { cmd ->
                    macCommands.add(cmd)
                    when {
                        cmd.size >= 4 && cmd[1] == "bootstrap" -> {
                            val label = File(cmd.last()).name.removeSuffix(".plist")
                            loadedLabels.add(label)
                            Result.success("OK")
                        }
                        cmd.size >= 2 && cmd[1] == "list" -> {
                            val label = cmd[2]
                            if (label in loadedLabels) Result.success("OK")
                            else Result.failure(IllegalStateException("Could not find service \"$label\""))
                        }
                        cmd.size >= 3 && cmd[1] == "bootout" -> {
                            val label = cmd[2].substringAfterLast('/')
                            if (loadedLabels.remove(label)) Result.success("OK")
                            else Result.failure(IllegalStateException("Boot-out failed: 3: No such process"))
                        }
                        else -> Result.success("OK")
                    }
                },
                domainTargetProvider = { "gui/501" },
            )

            val start0 = System.currentTimeMillis() + 600_000L
            assertTrue(macScheduler.scheduleRecordingTask("rec_mac_1", start0).isSuccess)
            val bootstrapsAfterFirst = macCommands.count { it.getOrNull(1) == "bootstrap" }
            assertEquals(1, bootstrapsAfterFirst)

            // Re-scheduling same recording + same start time must be an idempotent zero-churn no-op.
            assertTrue(macScheduler.scheduleRecordingTask("rec_mac_1", start0).isSuccess)
            assertEquals(1, macCommands.count { it.getOrNull(1) == "bootstrap" })

            // A shifted start must reload the plist.
            assertTrue(macScheduler.scheduleRecordingTask("rec_mac_1", start0 + 180_000L).isSuccess)
            assertEquals(2, macCommands.count { it.getOrNull(1) == "bootstrap" })

            // Register recovery + create orphan plist, then reconcile.
            val macScope = schedulerRootDigest(paths)
            assertTrue(macScheduler.registerLogonRecoveryTask().isSuccess)
            val orphanLabel = macScheduler.recordingTaskName("orphan_99")
            val orphanPlist = File(macAgentsDir, "$orphanLabel.plist").apply { writeText("<plist/>") }
            loadedLabels.add(orphanLabel)

            val macReconcile = macScheduler.reconcileRecordingTasks(
                desiredSchedules = mapOf("rec_mac_1" to start0 + 180_000L),
            )
            assertEquals(listOf("orphan_99"), macReconcile.removedTaskIds)
            assertTrue(macReconcile.failedTaskIds.isEmpty())
            assertFalse("Orphan plist must be removed", orphanPlist.exists())
            assertTrue("Logon recovery plist must be preserved", File(macAgentsDir, "com.dialbird.dvr.$macScope.recovery.plist").isFile)
            assertTrue("Active scheduled plist must remain", File(macAgentsDir, "com.dialbird.dvr.$macScope.rec_mac_1.plist").isFile)

            // Idempotent delete of already-absent task returns true.
            assertTrue(macScheduler.deleteRecordingTask("already_absent_id"))

            val macFailedLoadScheduler = MacOsLaunchdScheduler(
                paths = paths,
                launchAgentsDirOverride = macAgentsDir,
                agentExeOverride = fakeAgent,
                commandRunner = { cmd ->
                    if (cmd.size >= 2 && cmd[1] == "bootstrap") {
                        Result.failure(IllegalStateException("launchctl bootstrap failed"))
                    } else {
                        Result.success("OK")
                    }
                },
                domainTargetProvider = { "gui/501" },
            )
            val failLoadRes = macFailedLoadScheduler.scheduleRecordingTask("rec_mac_fail", start0)
            assertTrue(failLoadRes.isFailure)
            assertFalse(
                "Failed launchctl bootstrap must not leave orphaned plist",
                macFailedLoadScheduler.plistFile(macFailedLoadScheduler.recordingTaskName("rec_mac_fail")).exists(),
            )

            // --- 2. WindowsTaskScheduler parity: idempotent delete, padding update, reconcile, CSV parsing ---
            val winScope = schedulerRootDigest(paths, legacy = true)
            val winCommands = ArrayList<List<String>>()
            val winTasks = linkedSetOf(
                "\\Dialbird\\$winScope\\DVR_rec_w1",
                "\\Dialbird\\$winScope\\DVR_orphan_w2",
                "\\Dialbird\\DVR_LogonRecovery",
                "\\Dialbird\\$winScope\\DVR_Test_keep",
            )
            val winScheduler = WindowsTaskScheduler(
                paths = paths,
                agentExeOverride = fakeAgent,
                commandRunner = { cmd ->
                    winCommands.add(cmd)
                    when {
                        "/Query" in cmd && "CSV" in cmd -> {
                            val csv = winTasks.joinToString("\n") { "\"$it\",\"12/5/2026 10:00:00 AM\",\"Ready\"" }
                            Result.success(csv)
                        }
                        "/Query" in cmd && "/TN" in cmd -> {
                            val tn = cmd[cmd.indexOf("/TN") + 1]
                            if (tn in winTasks) Result.success(if ("/XML" in cmd) "<Task><Enabled>true</Enabled></Task>" else "SUCCESS")
                            else Result.failure(IllegalStateException("ERROR: The system cannot find the file specified."))
                        }
                        "/Create" in cmd && "/TN" in cmd -> {
                            val tn = cmd[cmd.indexOf("/TN") + 1]
                            winTasks.add(tn)
                            Result.success("SUCCESS")
                        }
                        "/Delete" in cmd && "/TN" in cmd -> {
                            val tn = cmd[cmd.indexOf("/TN") + 1]
                            if (winTasks.remove(tn)) Result.success("SUCCESS")
                            else Result.failure(IllegalStateException("ERROR: The system cannot find the file specified."))
                        }
                        else -> Result.success("SUCCESS")
                    }
                },
            )

            assertEquals(setOf("rec_w1", "orphan_w2"), winScheduler.listScheduledRecordingIds())
            assertTrue(winScheduler.deleteRecordingTask("never_existed"))

            val initialSchedules = mapOf("rec_w1" to start0, "orphan_w2" to start0)
            assertEquals(listOf("rec_w1", "orphan_w2"), winScheduler.reconcileRecordingTasks(initialSchedules).updatedTaskIds)

            // Unchanged start + existing task -> skips /Create
            val createsBefore = winCommands.count { "/Create" in it }
            assertTrue(winScheduler.reconcileRecordingTasks(initialSchedules).updatedTaskIds.isEmpty())
            assertEquals(createsBefore, winCommands.count { "/Create" in it })

            // Changed start -> calls /Create /F, and the recording that is no longer wanted loses its task
            val winReconcile = winScheduler.reconcileRecordingTasks(mapOf("rec_w1" to start0 + 120_000L))
            assertEquals(createsBefore + 1, winCommands.count { "/Create" in it })
            assertEquals(listOf("rec_w1"), winReconcile.updatedTaskIds)
            assertEquals(listOf("orphan_w2"), winReconcile.removedTaskIds)
            assertTrue("\\Dialbird\\DVR_LogonRecovery" in winTasks)
            assertTrue("\\Dialbird\\$winScope\\DVR_Test_keep" in winTasks)
            assertFalse("\\Dialbird\\$winScope\\DVR_orphan_w2" in winTasks)

            // --- 3. Bounded process timeout (no readText() deadlock when stdout stays open) ---
            val cp = System.getProperty("java.class.path")
            val hangCmd = listOf(javaExe(), "-cp", cp, FfmpegChildSimMain::class.java.name, "sleep_open_stdout")

            val macRealTimeout = MacOsLaunchdScheduler(paths = paths, processTimeoutSeconds = 1L, maxOutputBytes = 1024)
            val t0 = System.nanoTime()
            val macRes = macRealTimeout.executeBoundedProcess(hangCmd)
            val macElapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("Expected mac launchctl timeout, got $macRes", macRes.isFailure)
            assertTrue("Expected prompt timeout (<8s), took ${macElapsedMs}ms", macElapsedMs < 8_000L)

            val winRealTimeout = WindowsTaskScheduler(paths = paths, processTimeoutSeconds = 1L, maxOutputBytes = 1024)
            val t1 = System.nanoTime()
            val winRes = winRealTimeout.executeBoundedProcess(hangCmd)
            val winElapsedMs = (System.nanoTime() - t1) / 1_000_000L
            assertTrue("Expected win schtasks timeout, got $winRes", winRes.isFailure)
            assertTrue("Expected prompt timeout (<8s), took ${winElapsedMs}ms", winElapsedMs < 8_000L)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

object FfmpegChildSimMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "sleep_open_stdout") {
            println("staying open...")
            System.out.flush()
            Thread.sleep(60_000L)
        }
    }
}
