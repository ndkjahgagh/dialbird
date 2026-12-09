package com.dialbird.app.windows.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files

class DvrAgentMainTest {

    @Test
    fun zeroArgAndDaemonLaunchInvokeDaemonModeAndReturnZero() {
        val tempDir = Files.createTempDirectory("dialbird-agent-cli-").toFile()
        try {
            var startedCount = 0
            var capturedPort = -1
            val zeroArgCode = DvrAgentRunner.runCli(
                args = arrayOf("--data-dir", tempDir.absolutePath),
                daemonStarter = { _, port, _, _ ->
                    startedCount++
                    capturedPort = port
                },
            )
            assertEquals(0, zeroArgCode)
            assertEquals(1, startedCount)
            assertEquals(LanDvrCompanionServer.DEFAULT_PORT, capturedPort)

            val emptyArgsCode = DvrAgentRunner.runCli(
                args = emptyArray(),
                defaultDataDir = tempDir,
                daemonStarter = { _, port, _, _ ->
                    startedCount++
                    capturedPort = port
                },
            )
            assertEquals(0, emptyArgsCode)
            assertEquals(2, startedCount)

            val explicitDaemonCode = DvrAgentRunner.runCli(
                args = arrayOf("--daemon", "--port", "44890", "--data-dir", tempDir.absolutePath),
                daemonStarter = { _, port, _, _ ->
                    startedCount++
                    capturedPort = port
                },
            )
            assertEquals(0, explicitDaemonCode)
            assertEquals(3, startedCount)
            assertEquals(44890, capturedPort)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun probeModeReturnsZeroAndJson() {
        val tempDir = Files.createTempDirectory("dialbird-agent-probe-").toFile()
        val origOut = System.out
        val buf = ByteArrayOutputStream()
        try {
            System.setOut(PrintStream(buf, true, Charsets.UTF_8))
            val code = DvrAgentRunner.runCli(arrayOf("--probe", "--data-dir", tempDir.absolutePath))
            assertEquals(0, code)
            val out = buf.toString(Charsets.UTF_8)
            assertTrue(out.contains("\"ok\":true"))
            assertTrue(out.contains("\"app\":\"dialbird-dvr-agent\""))
        } finally {
            System.setOut(origOut)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun invalidFlagsConflictingModesAndBadIdsExitWithCode2() {
        val cases = listOf(
            arrayOf("--unknown-flag"),
            arrayOf("--probe", "--daemon"),
            arrayOf("--record"),
            arrayOf("--record", "--evil"),
            arrayOf("--record", "foo & calc"),
            arrayOf("--port", "99999"),
            arrayOf("--data-dir"),
        )
        for (argv in cases) {
            val code = DvrAgentRunner.runCli(argv)
            assertEquals("Expected exit code 2 for ${argv.joinToString(" ")}", 2, code)
        }
    }
}
