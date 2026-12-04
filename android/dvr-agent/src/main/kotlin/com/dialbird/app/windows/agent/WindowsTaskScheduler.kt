package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Per-user Windows Task Scheduler integration (`schtasks /Create /XML ... /F`).
 *
 * Uses `LogonType=InteractiveToken` + `RunLevel=LeastPrivilege` + UTF-16LE XML so zero UAC
 * elevation prompt is shown and arbitrary argument lengths work cleanly in both MSIX
 * (`AppExecutionAlias` under `%LOCALAPPDATA%\Microsoft\WindowsApps\dialbird-dvr-agent.exe`)
 * and unpackaged desktop/test runs.
 */
class WindowsTaskScheduler(
    private val paths: WindowsPlatformPaths,
    private val taskFolder: String = "\\Dialbird",
    private val agentExeOverride: File? = null,
) {
    data class ResolvedAgentCommand(
        val command: String,
        val baseArguments: List<String>,
        val usesMsixAlias: Boolean,
    )

    fun recordingTaskName(recordingId: String, prefix: String = "DVR_"): String {
        val safeId = recordingId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "${taskFolder.trimEnd('\\')}\\$prefix$safeId"
    }

    fun logonRecoveryTaskName(): String = "${taskFolder.trimEnd('\\')}\\DVR_LogonRecovery"

    fun resolveAgentCommand(allowJvmFallback: Boolean = true): ResolvedAgentCommand {
        val explicitProp = System.getProperty(PROP_AGENT_EXE_OVERRIDE)?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        val overrideFile = agentExeOverride ?: explicitProp
        if (overrideFile != null && overrideFile.isFile) {
            return ResolvedAgentCommand(
                command = overrideFile.absolutePath,
                baseArguments = listOf("--data-dir", paths.rootDir.absolutePath),
                usesMsixAlias = false,
            )
        }

        if (paths.isPackaged) {
            val localAppData = System.getenv("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                ?: File(System.getProperty("user.home"), "AppData\\Local").absolutePath
            val aliasExe = File(localAppData, "Microsoft\\WindowsApps\\$AGENT_EXE_NAME")
            val comspec = System.getenv("ComSpec")?.takeIf { it.isNotBlank() } ?: "cmd.exe"
            return ResolvedAgentCommand(
                command = comspec,
                baseArguments = listOf(
                    "/C",
                    quoteArg(aliasExe.absolutePath),
                    "--data-dir",
                    quoteArg(paths.rootDir.absolutePath),
                ),
                usesMsixAlias = true,
            )
        }

        // Unpackaged jpackage app-image: sibling dialbird-dvr-agent.exe next to current process executable.
        val selfCmd = ProcessHandle.current().info().command().orElse(null)?.let(::File)
        val siblingAgent = selfCmd?.parentFile?.resolve(AGENT_EXE_NAME)
        if (siblingAgent != null && siblingAgent.isFile) {
            return ResolvedAgentCommand(
                command = siblingAgent.absolutePath,
                baseArguments = listOf("--data-dir", paths.rootDir.absolutePath),
                usesMsixAlias = false,
            )
        }

        if (!allowJvmFallback) {
            throw IllegalStateException("Could not locate $AGENT_EXE_NAME")
        }

        // Dev / Gradle test fallback: reuse current JDK + classpath via a short @argsfile so Task
        // Scheduler invokes headless DvrAgentMainKt with zero length issues.
        paths.ensureDirectories()
        val javaHome = System.getProperty("java.home")
        val javaw = File(javaHome, "bin\\javaw.exe").takeIf { it.isFile }
        val java = File(javaHome, "bin\\java.exe")
        val javaExe = (javaw ?: java).absolutePath
        val argsFile = File(paths.dvrLogsDir, "dvr-agent-jvm.args")
        val cp = System.getProperty("java.class.path").orEmpty()
        val escapedCp = cp.replace("\\", "\\\\").replace("\"", "\\\"")
        val argsContent = buildString {
            appendLine("-Ddialbird.dataDir=${paths.rootDir.absolutePath.replace("\\", "\\\\")}")
            appendLine("-Dfile.encoding=UTF-8")
            appendLine("-cp")
            appendLine("\"$escapedCp\"")
            appendLine("com.dialbird.app.windows.agent.DvrAgentMainKt")
        }
        argsFile.writeText(argsContent, StandardCharsets.UTF_8)
        return ResolvedAgentCommand(
            command = javaExe,
            baseArguments = listOf(
                "@${argsFile.absolutePath}",
                "--data-dir",
                paths.rootDir.absolutePath,
            ),
            usesMsixAlias = false,
        )
    }

    fun scheduleRecordingTask(
        recordingId: String,
        startEpochMs: Long,
        taskName: String = recordingTaskName(recordingId),
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): Result<String> {
        val resolved = resolveAgentCommand()
        val cmdArgs = buildList {
            addAll(resolved.baseArguments)
            add("--record")
            add(recordingId)
            if (allowLoopback) add("--allow-loopback")
        }
        val boundaryTime = LocalDateTime.ofInstant(
            Instant.ofEpochMilli(maxOf(startEpochMs, System.currentTimeMillis() + 1_000L)),
            ZoneId.systemDefault(),
        ).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))

        val triggerXml = """
            <TimeTrigger>
              <StartBoundary>${xmlEscape(boundaryTime)}</StartBoundary>
              <Enabled>true</Enabled>
            </TimeTrigger>
        """.trimIndent()
        return createXmlTask(
            taskName = taskName,
            triggerXml = triggerXml,
            command = resolved.command,
            arguments = cmdArgs.joinToString(" ") { arg ->
                if (resolved.usesMsixAlias && arg == "/C") arg else quoteIfNeeded(arg)
            },
            wakeToRun = wakeToRun,
        ).map { taskName }
    }

    fun registerLogonRecoveryTask(): Result<String> {
        val resolved = resolveAgentCommand()
        val cmdArgs = resolved.baseArguments + "--recover"
        val triggerXml = """
            <LogonTrigger>
              <Enabled>true</Enabled>
            </LogonTrigger>
        """.trimIndent()
        val name = logonRecoveryTaskName()
        return createXmlTask(
            taskName = name,
            triggerXml = triggerXml,
            command = resolved.command,
            arguments = cmdArgs.joinToString(" ") { arg ->
                if (resolved.usesMsixAlias && arg == "/C") arg else quoteIfNeeded(arg)
            },
            wakeToRun = false,
        ).map { name }
    }

    fun runTaskNow(taskName: String): Result<Unit> = runSchtasks("schtasks", "/Run", "/TN", taskName).map { Unit }

    fun queryTaskExists(taskName: String): Boolean =
        runSchtasks("schtasks", "/Query", "/TN", taskName).isSuccess

    fun deleteTask(taskName: String): Boolean =
        runSchtasks("schtasks", "/Delete", "/TN", taskName, "/F").isSuccess

    fun deleteRecordingTask(recordingId: String): Boolean =
        deleteTask(recordingTaskName(recordingId))

    private fun createXmlTask(
        taskName: String,
        triggerXml: String,
        command: String,
        arguments: String,
        wakeToRun: Boolean,
    ): Result<Unit> {
        paths.ensureDirectories()
        val xml = """<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>Dialbird Scheduled DVR Task</Description>
  </RegistrationInfo>
  <Triggers>
    $triggerXml
  </Triggers>
  <Principals>
    <Principal id="Author">
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <IdleSettings>
      <StopOnIdleEnd>false</StopOnIdleEnd>
      <RestartOnIdle>false</RestartOnIdle>
    </IdleSettings>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>false</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <WakeToRun>${if (wakeToRun) "true" else "false"}</WakeToRun>
    <ExecutionTimeLimit>PT12H</ExecutionTimeLimit>
    <Priority>7</Priority>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>${xmlEscape(command)}</Command>
      <Arguments>${xmlEscape(arguments)}</Arguments>
    </Exec>
  </Actions>
</Task>
""".trimIndent()
        val xmlFile = File(paths.dvrLogsDir, "task-${System.nanoTime()}.xml")
        return try {
            val utf16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + xml.toByteArray(Charsets.UTF_16LE)
            xmlFile.writeBytes(utf16Bytes)
            runSchtasks("schtasks", "/Create", "/TN", taskName, "/XML", xmlFile.absolutePath, "/F").map { Unit }
        } finally {
            runCatching { xmlFile.delete() }
        }
    }

    private fun runSchtasks(vararg cmd: String): Result<String> = runCatching {
        val process = ProcessBuilder(cmd.toList())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("schtasks timed out: ${cmd.joinToString(" ")}")
        }
        val code = process.exitValue()
        if (code != 0) {
            error("schtasks failed ($code): $output")
        }
        output
    }

    companion object {
        const val AGENT_EXE_NAME = "dialbird-dvr-agent.exe"
        const val PROP_AGENT_EXE_OVERRIDE = "dialbird.dvrAgent.exe"

        private fun xmlEscape(text: String): String = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        private fun quoteArg(arg: String): String =
            if (arg.startsWith("\"") && arg.endsWith("\"")) arg else "\"$arg\""

        private fun quoteIfNeeded(arg: String): String =
            if (arg.isEmpty() || arg.any { it.isWhitespace() || it == '"' } && !(arg.startsWith("\"") && arg.endsWith("\""))) {
                "\"${arg.replace("\"", "\\\"")}\""
            } else {
                arg
            }
    }
}
