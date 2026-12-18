package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

class WindowsTaskSchedulerTest {

    @Test
    fun rejectsShellAndFlagInjectionRecordingIds() {
        val tempDir = Files.createTempDirectory("dialbird-sched-sec-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val scheduler = WindowsTaskScheduler(
                paths = paths,
                commandRunner = { Result.success("OK") },
            )
            val maliciousIds = listOf(
                "",
                "   ",
                "foo & calc",
                "rec|calc",
                "rec>out.txt",
                "--evil",
                "-flag",
                "../escape",
                "a/b",
                "a\\b",
                "a\"b",
                "a".repeat(65),
            )
            for (bad in maliciousIds) {
                assertFalse("Expected invalid id rejected: '$bad'", WindowsTaskScheduler.isValidRecordingId(bad))
                try {
                    scheduler.recordingTaskName(bad)
                    fail("recordingTaskName should reject '$bad'")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
                try {
                    scheduler.scheduleRecordingTask(bad, System.currentTimeMillis() + 60_000L)
                    fail("scheduleRecordingTask should reject '$bad'")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
                try {
                    scheduler.deleteRecordingTask(bad)
                    fail("deleteRecordingTask should reject '$bad'")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun quotesPathsWithSpacesSafelyWithoutCmdExeWrapper() {
        val rootParent = Files.createTempDirectory("dialbird space & test-").toFile()
        val dataDir = File(rootParent, "User Name With Spaces/LocalState")
        val fakeAgent = File(rootParent, "App Folder/dialbird-dvr-agent.exe").apply {
            parentFile.mkdirs()
            writeText("stub")
        }
        try {
            val paths = WindowsPlatformPaths.detect(dataDir).ensureDirectories()
            var capturedCmd: List<String>? = null
            var capturedXml: String? = null
            val scheduler = WindowsTaskScheduler(
                paths = paths,
                agentExeOverride = fakeAgent,
                commandRunner = { cmd ->
                    capturedCmd = cmd
                    val xmlIdx = cmd.indexOf("/XML")
                    if (xmlIdx >= 0 && xmlIdx + 1 < cmd.size) {
                        val xmlBytes = File(cmd[xmlIdx + 1]).readBytes()
                        assertTrue("Expected UTF-16LE BOM (FF FE) on Task Scheduler XML", xmlBytes.size >= 2 && xmlBytes[0] == 0xFF.toByte() && xmlBytes[1] == 0xFE.toByte())
                        capturedXml = String(xmlBytes, 2, xmlBytes.size - 2, Charsets.UTF_16LE)
                    }
                    Result.success("SUCCESS")
                },
            )

            val res = scheduler.scheduleRecordingTask(
                recordingId = "rec_valid-123",
                startEpochMs = System.currentTimeMillis() + 60_000L,
            )
            assertTrue(res.isSuccess)
            val cmd = capturedCmd!!
            assertTrue(cmd.contains("/Create"))
            assertTrue(cmd.contains(scheduler.recordingTaskName("rec_valid-123")))

            val xml = capturedXml!!
            assertFalse("Must never wrap commands in cmd.exe /C", xml.contains("cmd.exe", ignoreCase = true))
            assertFalse("Must never pass /C shell wrapper", xml.contains(" /C "))

            val dbf = DocumentBuilderFactory.newInstance().apply {
                setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            val doc = dbf.newDocumentBuilder().parse(InputSource(StringReader(xml)))
            val commandText = doc.getElementsByTagName("Command").item(0).textContent
            val argsText = doc.getElementsByTagName("Arguments").item(0).textContent
            val startBoundary = doc.getElementsByTagName("StartBoundary").item(0).textContent

            assertTrue("StartBoundary must be UTC ISO-8601 ending with 'Z': $startBoundary", startBoundary.endsWith("Z"))
            assertTrue("Command element must point directly to agent exe", commandText == fakeAgent.absolutePath)
            assertTrue("Arguments must quote dataDir with spaces: $argsText", argsText.contains("\"${dataDir.absolutePath}\""))
            assertTrue("Arguments must include --record rec_valid-123: $argsText", argsText.contains("--record rec_valid-123"))
        } finally {
            rootParent.deleteRecursively()
        }
    }

    @Test
    fun quoteIfNeededRejectsControlAndNewlineCharacters() {
        for (bad in listOf("arg\nline2", "arg\rline2", "arg\u0000nul")) {
            try {
                WindowsTaskScheduler.quoteIfNeeded(bad)
                fail("Expected quoteIfNeeded to reject control char in '$bad'")
            } catch (_: IllegalArgumentException) {
                // expected (`VP2-OPS-10`)
            }
        }
    }
}
