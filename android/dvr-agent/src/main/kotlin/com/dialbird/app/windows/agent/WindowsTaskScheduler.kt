package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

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
    private val commandRunner: ((List<String>) -> Result<String>)? = null,
    private val processTimeoutSeconds: Long = DesktopSchedulerProcessRunner.DEFAULT_TIMEOUT_SECONDS,
    private val maxOutputBytes: Int = DesktopSchedulerProcessRunner.DEFAULT_MAX_OUTPUT_BYTES,
) : DesktopDvrScheduler {
    data class ResolvedAgentCommand(
        val command: String,
        val baseArguments: List<String>,
        val usesMsixAlias: Boolean,
    )

    private val scopeDigest: String
        get() = schedulerRootDigest(paths, legacy = true)

    override fun scheduleHashCacheDir(): File = paths.dvrLogsDir

    // Tasks embed the agent's absolute path, so a relocated portable install must re-register them.
    override fun scheduleCommandVersion(): String {
        val resolved = resolveAgentCommand()
        // Re-register cached MSIX tasks that previously passed LocalState as an override.
        val mediaMarker = if (paths.asDesktopPaths().usesPackagedMediaDefaults) "|msix-default-media" else ""
        return (listOf(resolved.command) + resolved.baseArguments).joinToString("\u0000", prefix = "$mediaMarker|")
    }

    override fun recordingTaskName(recordingId: String, prefix: String): String {
        require(isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        require(VALID_PREFIX_RE.matches(prefix)) { "Invalid task prefix: $prefix" }
        val normalizedPrefix = prefix.trimEnd('_', '-').lowercase(Locale.ROOT)
        require(normalizedPrefix !in RESERVED_RECORDING_IDS) { "Reserved task prefix: $prefix" }
        // M40: Scope per-recording task under a root-digest subfolder so multiple installs never delete each other's tasks.
        val name = "${taskFolder.trimEnd('\\')}\\$scopeDigest\\$prefix$recordingId"
        require(!name.equals(logonRecoveryTaskName(), ignoreCase = true)) {
            "Recording task name cannot collide with recovery task: $name"
        }
        return name
    }

    override fun logonRecoveryTaskName(): String {
        // WP-01: Scope recovery task per normalized rootDir so independent portable/custom roots
        // cannot overwrite each other's Windows Task Scheduler logon recovery target.
        return "${taskFolder.trimEnd('\\')}\\DVR_LogonRecovery_$scopeDigest"
    }

    /** M182: Removes out-of-package logon recovery tasks left over when running inside MSIX. */
    fun cleanupLegacyLogonRecoveryTasks() {
        runCatching { deleteTask(logonRecoveryTaskName()) }
    }

    private fun dataDirArgs(): List<String> {
        // Let the MSIX alias resolve its own LocalState and Videos folders. Forward only real overrides.
        if (paths.asDesktopPaths().usesPackagedMediaDefaults) return emptyList()
        val abs = paths.rootDir.absolutePath
        return if (abs.any { it.code > 127 }) {
            listOf("--data-dir-b64", com.dialbird.app.data.desktop.DesktopPlatformPaths.encodeDataDirArgBase64(abs))
        } else {
            listOf("--data-dir", abs)
        }
    }

    fun resolveAgentCommand(allowJvmFallback: Boolean = true): ResolvedAgentCommand {
        val explicitProp = System.getProperty(PROP_AGENT_EXE_OVERRIDE)?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        val overrideFile = agentExeOverride ?: explicitProp
        if (overrideFile != null && overrideFile.isFile) {
            return ResolvedAgentCommand(
                command = overrideFile.absolutePath,
                baseArguments = dataDirArgs(),
                usesMsixAlias = false,
            )
        }

        if (paths.isPackaged) {
            val localAppData = System.getenv("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                ?: File(System.getProperty("user.home"), "AppData\\Local").absolutePath
            val aliasExe = File(localAppData, "Microsoft\\WindowsApps\\$AGENT_EXE_NAME")
            return ResolvedAgentCommand(
                command = aliasExe.absolutePath,
                baseArguments = dataDirArgs(),
                usesMsixAlias = true,
            )
        }

        // Unpackaged jpackage app-image: sibling dialbird-dvr-agent.exe next to current process executable.
        val selfCmd = ProcessHandle.current().info().command().orElse(null)?.let(::File)
        val siblingAgent = selfCmd?.parentFile?.resolve(AGENT_EXE_NAME)
        if (siblingAgent != null && siblingAgent.isFile) {
            return ResolvedAgentCommand(
                command = siblingAgent.absolutePath,
                baseArguments = dataDirArgs(),
                usesMsixAlias = false,
            )
        }

        if (!allowJvmFallback) {
            throw IllegalStateException("Could not locate $AGENT_EXE_NAME")
        }

        // Dev / Gradle test fallback: reuse current JDK + classpath via a short @argsfile so Task
        // Scheduler invokes headless DvrAgentMainKt with zero length issues.
        val javaHome = System.getProperty("java.home")
        val javaw = File(javaHome, "bin\\javaw.exe").takeIf { it.isFile }
        val java = File(javaHome, "bin\\java.exe")
        val javaExe = (javaw ?: java).absolutePath
        val argsFile = DesktopSchedulerProcessRunner.writeJvmAgentArgsFile(paths)
        return ResolvedAgentCommand(
            command = javaExe,
            baseArguments = listOf("@${argsFile.absolutePath}") + dataDirArgs(),
            usesMsixAlias = false,
        )
    }

    internal fun buildRecordingArguments(
        resolved: ResolvedAgentCommand,
        recordingId: String,
        allowLoopback: Boolean,
    ): String {
        require(isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        val cmdArgs = buildList {
            addAll(resolved.baseArguments)
            add("--record")
            add(recordingId)
            if (allowLoopback) add("--allow-loopback")
        }
        return cmdArgs.joinToString(" ") { quoteIfNeeded(it) }
    }

    override fun scheduleRecordingTask(
        recordingId: String,
        startEpochMs: Long,
        taskName: String,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
    ): Result<String> = createRecordingTask(recordingId, startEpochMs, null, taskName, wakeToRun, allowLoopback)

    override fun scheduleRecordingWindowTask(
        recordingId: String,
        startEpochMs: Long,
        endEpochMs: Long,
        taskName: String,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
    ): Result<String> = createRecordingTask(recordingId, startEpochMs, endEpochMs, taskName, wakeToRun, allowLoopback)

    private fun createRecordingTask(
        recordingId: String,
        startEpochMs: Long,
        endEpochMs: Long?,
        taskName: String,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
    ): Result<String> {
        require(isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        validateTaskName(taskName)
        require(!taskName.equals(logonRecoveryTaskName(), ignoreCase = true)) {
            "Recording task name cannot collide with recovery task: $taskName"
        }
        val resolved = resolveAgentCommand()
        val arguments = buildRecordingArguments(resolved, recordingId, allowLoopback)
        val boundaryMs = maxOf(startEpochMs, System.currentTimeMillis() + 1_000L)
        val boundaryTime = Instant.ofEpochMilli(boundaryMs).atOffset(ZoneOffset.UTC)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"))
        // M182: Set EndBoundary + DeleteExpiredTaskAfter=PT0S so expired recording tasks clean up automatically.
        val expireMs = if (endEpochMs != null && endEpochMs > boundaryMs) {
            endEpochMs + EXPIRED_TASK_GRACE_MS
        } else {
            boundaryMs + DEFAULT_TASK_END_WINDOW_MS
        }
        val endBoundaryTime = Instant.ofEpochMilli(expireMs).atOffset(ZoneOffset.UTC)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"))

        val triggerXml = """
            <TimeTrigger>
              <StartBoundary>${xmlEscape(boundaryTime)}</StartBoundary>
              <EndBoundary>${xmlEscape(endBoundaryTime)}</EndBoundary>
              <Enabled>true</Enabled>
            </TimeTrigger>
        """.trimIndent()
        return createXmlTask(
            taskName = taskName,
            triggerXml = triggerXml,
            command = resolved.command,
            arguments = arguments,
            wakeToRun = wakeToRun,
            executionTimeLimit = recordingExecutionTimeLimit(boundaryMs, endEpochMs),
            deleteExpiredAfter = "PT0S",
            priority = RECORDING_TASK_PRIORITY,
        ).map { taskName }
    }

    override fun registerLogonRecoveryTask(): Result<String> {
        val resolved = resolveAgentCommand()
        val cmdArgs = resolved.baseArguments + logonAgentModeArgument(paths)
        // M174: Standard (non-elevated) Windows users cannot register a LogonTrigger without <UserId>.
        val userIdXml = currentWindowsUserId()
            ?.takeIf { it.isNotBlank() }
            ?.let { "\n              <UserId>${xmlEscape(it)}</UserId>" }
            .orEmpty()
        val triggerXml = """
            <LogonTrigger>$userIdXml
              <Enabled>true</Enabled>
            </LogonTrigger>
        """.trimIndent()
        val name = logonRecoveryTaskName()
        return createXmlTask(
            taskName = name,
            triggerXml = triggerXml,
            command = resolved.command,
            arguments = cmdArgs.joinToString(" ") { quoteIfNeeded(it) },
            wakeToRun = false,
            // --recover resumes interrupted captures and runs due ones in-process until their window ends;
            // --daemon (portable installs) keeps running for the whole session.
            executionTimeLimit = UNLIMITED_EXECUTION_TIME,
        ).map { name }
    }

    override fun runTaskNow(taskName: String): Result<Unit> {
        validateTaskName(taskName)
        return runSchtasks("schtasks", "/Run", "/TN", taskName).map { Unit }
    }

    override fun queryTaskExists(taskName: String): Boolean {
        validateTaskName(taskName)
        return runSchtasks("schtasks", "/Query", "/TN", taskName).isSuccess
    }

    override fun deleteTask(taskName: String): Boolean {
        validateTaskName(taskName)
        val res = runSchtasks("schtasks", "/Delete", "/TN", taskName, "/F")
        if (res.isSuccess) return true
        val msg = res.exceptionOrNull()?.message.orEmpty()
        if (isTaskNotFoundMessage(msg)) return true
        // Locale-agnostic check: if Task Scheduler responds cleanly to a listing query and the
        // target task is absent from /Query /TN, the delete failed because the task does not exist.
        val queryListRes = runSchtasks("schtasks", "/Query", "/FO", "CSV", "/NH")
        return queryListRes.isSuccess && !queryTaskExists(taskName)
    }

    override fun deleteRecordingTask(recordingId: String): Boolean =
        deleteTask(recordingTaskName(recordingId))

    override fun isRecordingActiveOrLocked(recordingId: String): Boolean =
        WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)

    internal fun isLogonRecoveryTaskName(taskName: String): Boolean {
        val base = "${taskFolder.trimEnd('\\')}\\DVR_LogonRecovery"
        return taskName.equals(base, ignoreCase = true) ||
            taskName.startsWith("${base}_", ignoreCase = true)
    }

    override fun listScheduledRecordingIds(): Set<String> = registrationIdsForReconciliation(emptySet())

    override fun registrationIdsForReconciliation(desired: Set<String>): Set<String> {
        val scopedPrefix = "${taskFolder.trimEnd('\\')}\\$scopeDigest\\DVR_"
        val folderQuery = "${taskFolder.trimEnd('\\')}\\$scopeDigest\\"
        val res = runSchtasksWithLimit(
            maxBytes = maxOf(maxOutputBytes, LIST_MAX_OUTPUT_BYTES),
            "schtasks",
            "/Query",
            "/TN",
            folderQuery,
            "/FO",
            "CSV",
            "/NH",
        )
        if (res.isFailure || res.getOrNull()?.endsWith("[truncated]") == true) {
            // /Create /F would silently re-enable a disabled job omitted from
            // the inventory. Check desired names individually before proceeding.
            return desired.filterTo(linkedSetOf()) { id ->
                if (!isValidRecordingId(id)) return@filterTo false
                val result = runSchtasks("schtasks", "/Query", "/TN", recordingTaskName(id))
                result.isSuccess || !isTaskNotFoundMessage(result.exceptionOrNull()?.message.orEmpty())
            }
        }
        val ids = LinkedHashSet<String>()
        for (line in res.getOrDefault("").lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val firstCol = if (trimmed.startsWith('"')) {
                val endQuote = trimmed.indexOf('"', 1)
                if (endQuote > 1) trimmed.substring(1, endQuote) else continue
            } else {
                trimmed.substringBefore(',').trim()
            }
            if (isLogonRecoveryTaskName(firstCol)) continue
            if (!firstCol.startsWith(scopedPrefix, ignoreCase = true)) continue
            val candidateId = firstCol.substring(scopedPrefix.length)
            if (!candidateId.startsWith("Test_", ignoreCase = true) && isValidRecordingId(candidateId)) {
                ids.add(candidateId)
            }
        }
        return ids
    }

    override fun unavailableRegistrations(candidates: Set<String>): Set<String> =
        candidates.filterTo(linkedSetOf()) { id ->
            // The CSV status column is localized. Check both settings and trigger in the task definition.
            val xml = runSchtasks("schtasks", "/Query", "/TN", recordingTaskName(id), "/XML")
                .getOrNull()?.replace("\u0000", "").orEmpty()
            !xml.contains("<Task") || !xml.contains("</Task>") ||
                Regex("<Enabled>\\s*(?:false|0)\\s*</Enabled>", RegexOption.IGNORE_CASE).containsMatchIn(xml)
        }

    internal fun buildTaskXml(
        triggerXml: String,
        command: String,
        arguments: String,
        wakeToRun: Boolean,
        executionTimeLimit: String = UNLIMITED_EXECUTION_TIME,
        deleteExpiredAfter: String? = null,
        priority: Int = DEFAULT_TASK_PRIORITY,
    ): String {
        val clampedPriority = priority.coerceIn(0, 10)
        val deleteTag = deleteExpiredAfter?.let {
            "\n    <DeleteExpiredTaskAfter>${xmlEscape(it)}</DeleteExpiredTaskAfter>"
        }.orEmpty()
        return """<?xml version="1.0" encoding="UTF-16"?>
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
    <ExecutionTimeLimit>${xmlEscape(executionTimeLimit)}</ExecutionTimeLimit>$deleteTag
    <Priority>$clampedPriority</Priority>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>${xmlEscape(command)}</Command>
      <Arguments>${xmlEscape(arguments)}</Arguments>
    </Exec>
  </Actions>
</Task>
""".trimIndent()
    }

    private fun createXmlTask(
        taskName: String,
        triggerXml: String,
        command: String,
        arguments: String,
        wakeToRun: Boolean,
        executionTimeLimit: String,
        deleteExpiredAfter: String? = null,
        priority: Int = DEFAULT_TASK_PRIORITY,
    ): Result<Unit> {
        validateTaskName(taskName)
        paths.ensureDirectories()
        val xml = buildTaskXml(
            triggerXml = triggerXml,
            command = command,
            arguments = arguments,
            wakeToRun = wakeToRun,
            executionTimeLimit = executionTimeLimit,
            deleteExpiredAfter = deleteExpiredAfter,
            priority = priority,
        )
        // Secure random temp file (`VP2-OPS-10`) rather than predictable System.nanoTime().
        val xmlFile = Files.createTempFile(paths.dvrLogsDir.toPath(), "task-", ".xml").toFile()
        return try {
            val utf16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + xml.toByteArray(Charsets.UTF_16LE)
            xmlFile.writeBytes(utf16Bytes)
            runSchtasks("schtasks", "/Create", "/TN", taskName, "/XML", xmlFile.absolutePath, "/F").map { Unit }
        } finally {
            runCatching { xmlFile.delete() }
        }
    }

    private fun runSchtasks(vararg cmd: String): Result<String> =
        runSchtasksWithLimit(maxOutputBytes, *cmd)

    private fun runSchtasksWithLimit(maxBytes: Int, vararg cmd: String): Result<String> {
        commandRunner?.let { runner ->
            return runner(cmd.toList())
        }
        return executeBoundedProcess(
            cmd = cmd.toList(),
            timeoutSeconds = processTimeoutSeconds,
            maxOutputBytes = maxBytes,
        )
    }

    internal fun executeBoundedProcess(
        cmd: List<String>,
        timeoutSeconds: Long = processTimeoutSeconds,
        maxOutputBytes: Int = this.maxOutputBytes,
    ): Result<String> = DesktopSchedulerProcessRunner.run(
        cmd = cmd,
        toolLabel = "schtasks",
        timeoutSeconds = timeoutSeconds,
        maxOutputBytes = maxOutputBytes,
        charset = resolveSchtasksCharset(),
    )

    companion object {
        const val AGENT_EXE_NAME = "dialbird-dvr-agent.exe"

        /** Task Scheduler `PT0S`: no run-time limit (the agent ends each capture at the recording's endMs). */
        const val UNLIMITED_EXECUTION_TIME = "PT0S"
        const val DEFAULT_TASK_PRIORITY = 7
        /** P111: Normal scheduling priority so active DVR captures are not starved behind foreground load. */
        const val RECORDING_TASK_PRIORITY = 5
        private const val MIN_EXECUTION_MARGIN_MIN = 60L
        private const val MAX_EXECUTION_WINDOW_MS = 7L * 24L * 60L * 60L * 1_000L
        private const val EXPIRED_TASK_GRACE_MS = 10L * 60L * 1_000L
        private const val DEFAULT_TASK_END_WINDOW_MS = 4L * 60L * 60L * 1_000L
        private const val LIST_MAX_OUTPUT_BYTES = 1024 * 1024

        internal fun currentWindowsUserId(
            userDomain: String? = System.getenv("USERDOMAIN"),
            userName: String? = System.getenv("USERNAME"),
        ): String? {
            val user = userName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val domain = userDomain?.trim()?.takeIf { it.isNotEmpty() }
            return if (domain != null) "$domain\\$user" else user
        }

        /**
         * D-52: size the hard-terminate limit to the padded window instead of a fixed PT12H, which killed long
         * recordings (720 min + padding, or long guide events) with no finalization. The limit is a hang guard
         * only: window + max(60 min, 25 %). Unknown end (reconcile, updates) means no limit.
         */
        internal fun recordingExecutionTimeLimit(boundaryMs: Long, endEpochMs: Long?): String {
            if (endEpochMs == null) return UNLIMITED_EXECUTION_TIME
            if (endEpochMs <= boundaryMs) return "PT${MIN_EXECUTION_MARGIN_MIN}M"
            val clampedDiffMs = if (boundaryMs < 0L && endEpochMs > Long.MAX_VALUE + boundaryMs) {
                MAX_EXECUTION_WINDOW_MS
            } else {
                (endEpochMs - boundaryMs).coerceIn(0L, MAX_EXECUTION_WINDOW_MS)
            }
            val windowMin = (clampedDiffMs + 59_999L) / 60_000L
            val totalMin = windowMin + maxOf(MIN_EXECUTION_MARGIN_MIN, windowMin / 4L)
            return "PT${totalMin}M"
        }
        const val PROP_AGENT_EXE_OVERRIDE = "dialbird.dvrAgent.exe"

        private val VALID_RECORDING_ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val VALID_PREFIX_RE = Regex("^[A-Za-z0-9_-]{1,32}$")
        private val VALID_TASK_NAME_RE = Regex("""^\\[A-Za-z0-9_\\-]{1,128}$""")
        private val RESERVED_RECORDING_IDS = setOf(
            "daemon",
            "daemon-instance",
            "daemon_instance",
            "dvr-agent-daemon",
            "dvr_agent_daemon",
            "recovery",
            "logonrecovery",
            "logon-recovery",
            "logon_recovery",
            "dvr-recovery",
            "dvr_recovery",
            "dvr-logonrecovery",
            "dvr_logonrecovery",
            "dialbirddvrrecovery",
            "dialbird-dvr-recovery",
            "dialbird_dvr_recovery",
            "dialbird-recovery",
            "dialbird_recovery",
        )

        private val NOT_FOUND_PATTERNS = listOf(
            "0x80070002",
            "0x80070003",
            "cannot find",
            "does not exist",
            "cannot be found",
            "not found",
            // Localized Windows ERROR_FILE_NOT_FOUND / schtasks messages (DE/FR/ES/PT/IT/NL/PL/RU/JA/ZH/KO)
            "angegebene datei nicht finden",
            "nicht vorhanden",
            "fichier spécifié",
            "introuvable",
            "n'existe pas",
            "no puede encontrar",
            "no existe",
            "não pode encontrar",
            "não existe",
            "impossibile trovare",
            "non esiste",
            "kan het opgegeven bestand niet vinden",
            "bestaat niet",
            "nie można odnaleźć",
            "не удается найти",
            "指定されたファイルが見つかりません",
            "找不到指定的文件",
            "找不到指定的檔案",
            "지정된 파일을 찾을 수 없습니다",
        )

        private fun resolveSchtasksCharset(): Charset {
            for (prop in listOf("sun.stdout.encoding", "native.encoding")) {
                val cs = runCatching {
                    System.getProperty(prop)?.trim()?.takeIf { it.isNotEmpty() }?.let(Charset::forName)
                }.getOrNull()
                if (cs != null) return cs
            }
            return Charset.defaultCharset()
        }

        internal fun isTaskNotFoundMessage(rawMessage: String): Boolean {
            val msg = rawMessage.lowercase(Locale.ROOT)
            return NOT_FOUND_PATTERNS.any { it in msg }
        }

        fun isValidRecordingId(recordingId: String): Boolean =
            VALID_RECORDING_ID_RE.matches(recordingId) &&
                !recordingId.startsWith("-") &&
                recordingId.lowercase(Locale.ROOT) !in RESERVED_RECORDING_IDS

        private fun validateTaskName(taskName: String) {
            require(
                VALID_TASK_NAME_RE.matches(taskName) &&
                    !taskName.contains("..") &&
                    !taskName.contains("\\\\"),
            ) {
                "Invalid task name: $taskName"
            }
        }

        private fun xmlEscape(text: String): String = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        internal fun quoteIfNeeded(arg: String): String {
            require(arg.none { it == '\r' || it == '\n' || it == '\u0000' }) {
                "Windows Task Scheduler argument must not contain control/newline characters"
            }
            if (arg.isEmpty()) return "\"\""
            val needsQuotes = arg.any { it.isWhitespace() || it == '"' || it == '&' || it == '|' || it == '<' || it == '>' || it == '^' }
            if (!needsQuotes) return arg
            // In Windows CommandLineToArgvW, double trailing backslashes before the closing quote.
            val sb = StringBuilder(arg.length + 4)
            sb.append('"')
            var backslashes = 0
            for (ch in arg) {
                when (ch) {
                    '\\' -> backslashes++
                    '"' -> {
                        repeat(backslashes * 2 + 1) { sb.append('\\') }
                        sb.append('"')
                        backslashes = 0
                    }
                    else -> {
                        repeat(backslashes) { sb.append('\\') }
                        sb.append(ch)
                        backslashes = 0
                    }
                }
            }
            repeat(backslashes * 2) { sb.append('\\') }
            sb.append('"')
            return sb.toString()
        }
    }
}
