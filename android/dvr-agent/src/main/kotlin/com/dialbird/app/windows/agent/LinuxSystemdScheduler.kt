package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Per-user Linux `systemd --user` oneshot `.service` + `.timer` DVR scheduler.
 *
 * Writes deterministic unit files under `${XDG_CONFIG_HOME:-~/.config}/systemd/user`
 * using validated `recordingId`s and safely quoted `ExecStart=` arguments (escaping
 * `%` -> `%%` and `$` -> `$$` and rejecting control/newline characters).
 */
class LinuxSystemdScheduler(
    private val paths: WindowsPlatformPaths,
    private val unitDirOverride: File? = null,
    private val agentExeOverride: File? = null,
    private val commandRunner: ((List<String>) -> Result<String>)? = null,
    private val processTimeoutSeconds: Long = DEFAULT_PROCESS_TIMEOUT_SECONDS,
    private val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
    private val selfCommandProvider: () -> File? = {
        ProcessHandle.current().info().command().orElse(null)?.let(::File)
    },
) : DesktopDvrScheduler {

    val unitDir: File
        get() = unitDirOverride ?: resolveDefaultUnitDir()

    private val scopeDigest: String
        get() = schedulerRootDigest(paths)

    private val scopedDvrUnitPrefix: String
        get() = "dialbird-dvr-$scopeDigest-DVR_"

    override fun scheduleHashCacheDir(): File = paths.dvrLogsDir

    override fun scheduleCommandVersion(): String {
        val resolved = resolveAgentCommand()
        return (listOf(resolved.command) + resolved.baseArguments).joinToString("\u0000", prefix = "|")
    }

    override fun reusableRecordingIds(candidates: Set<String>): Set<String> {
        val timers = candidates.mapNotNull { id ->
            val task = recordingTaskName(id)
            completeUnit(task)?.name?.let { it to id }
        }.toMap()
        val reusable = mutableSetOf<String>()
        // Keep each listing below the process runner's output limit. Name-based matching also
        // handles units that disappear between the file checks and systemd's response.
        for (batch in timers.keys.chunked(128)) {
            val listing = runSystemctl(
                "systemctl", "--user", "list-unit-files", "--type=timer", "--no-legend", "--no-pager",
                *batch.toTypedArray(),
            ).getOrNull() ?: continue
            val active = runSystemctl(
                "systemctl", "--user", "list-units", "--type=timer", "--state=active",
                "--no-legend", "--plain", "--no-pager", *batch.toTypedArray(),
            ).getOrNull()?.lineSequence()?.map { it.trim().substringBefore(' ') }?.toSet() ?: continue
            for (line in listing.lineSequence()) {
                val columns = line.trim().split(WHITESPACE_RE, limit = 3)
                if (columns.getOrNull(1) == "enabled" && columns[0] in active) timers[columns[0]]?.let(reusable::add)
            }
        }
        return reusable
    }

    override fun recordingTaskName(recordingId: String, prefix: String): String {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        require(VALID_PREFIX_RE.matches(prefix)) { "Invalid task prefix: $prefix" }
        val normalizedPrefix = prefix.trimEnd('_', '-').lowercase(Locale.ROOT)
        require(normalizedPrefix != "recovery") { "Reserved task prefix: $prefix" }
        // M40: Scope systemd unit names to the canonical data root so separate installs never delete each other's timers.
        val unitName = "dialbird-dvr-$scopeDigest-$prefix$recordingId"
        require(!unitName.equals(logonRecoveryTaskName(), ignoreCase = true)) {
            "Recording unit name cannot collide with recovery unit: $unitName"
        }
        return unitName
    }

    override fun logonRecoveryTaskName(): String = "dialbird-dvr-recovery-$scopeDigest"

    fun serviceUnitFile(taskName: String): File {
        validateUnitName(taskName)
        return File(unitDir, "$taskName.service")
    }

    fun timerUnitFile(taskName: String): File {
        validateUnitName(taskName)
        return File(unitDir, "$taskName.timer")
    }

    fun resolveAgentCommand(allowJvmFallback: Boolean = true): UnixAgentCommand =
        UnixAgentCommand.resolve(paths, agentExeOverride, selfCommandProvider()?.parentFile, allowJvmFallback)

    internal fun buildServiceUnit(
        description: String,
        execArgs: List<String>,
        wantedBy: String? = null,
        /** `simple` for the long-running `--daemon` logon service, so the user session never waits on it. */
        serviceType: String = "oneshot",
    ): String {
        val safeDesc = stripControlChars(description)
        val execLine = execArgs.joinToString(" ") { quoteSystemdExecArg(it) }
        require(serviceType == "oneshot" || serviceType == "simple") { "Unsupported service type: $serviceType" }
        return buildString {
            appendLine("[Unit]")
            appendLine("Description=$safeDesc")
            appendLine()
            appendLine("[Service]")
            appendLine("Type=$serviceType")
            appendLine("ExecStart=$execLine")
            if (!wantedBy.isNullOrBlank()) {
                appendLine()
                appendLine("[Install]")
                appendLine("WantedBy=${stripControlChars(wantedBy)}")
            }
        }
    }

    internal fun buildTimerUnit(
        taskName: String,
        recordingId: String,
        startEpochMs: Long,
    ): String {
        validateUnitName(taskName)
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        val fireAtMs = maxOf(startEpochMs, System.currentTimeMillis() + 1_000L)
        val onCalendar = Instant.ofEpochMilli(fireAtMs)
            .atOffset(ZoneOffset.UTC)
            .format(ON_CALENDAR_FORMATTER)
        return buildString {
            appendLine("[Unit]")
            appendLine("Description=Dialbird Scheduled DVR Timer ($recordingId)")
            appendLine()
            appendLine("[Timer]")
            appendLine("OnCalendar=$onCalendar")
            appendLine("AccuracySec=1s")
            appendLine("Persistent=true")
            appendLine("Unit=$taskName.service")
            appendLine()
            appendLine("[Install]")
            appendLine("WantedBy=timers.target")
        }
    }

    override fun scheduleRecordingTask(
        recordingId: String,
        startEpochMs: Long,
        taskName: String,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
    ): Result<String> {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        validateUnitName(taskName)
        require(
            !taskName.equals(RECOVERY_UNIT_NAME, ignoreCase = true) &&
                !taskName.equals(logonRecoveryTaskName(), ignoreCase = true),
        ) {
            "Recording unit name cannot collide with recovery unit: $taskName"
        }
        val resolved = resolveAgentCommand()
        val execArgs = resolved.recordingArguments(recordingId, allowLoopback)
        val serviceContent = buildServiceUnit(
            description = "Dialbird Scheduled DVR Task ($recordingId)",
            execArgs = execArgs,
        )
        val timerContent = buildTimerUnit(
            taskName = taskName,
            recordingId = recordingId,
            startEpochMs = startEpochMs,
        )
        val serviceFile = serviceUnitFile(taskName)
        val timerFile = timerUnitFile(taskName)
        val dir = unitDir
        val prevServiceBytes = if (serviceFile.isFile) runCatching { serviceFile.readBytes() }.getOrNull() else null
        val prevTimerBytes = if (timerFile.isFile) runCatching { timerFile.readBytes() }.getOrNull() else null
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            DesktopSchedulerProcessRunner.writeBytesAtomic(dir, serviceFile, serviceFile.name, serviceContent.toByteArray(StandardCharsets.UTF_8))
            DesktopSchedulerProcessRunner.writeBytesAtomic(dir, timerFile, timerFile.name, timerContent.toByteArray(StandardCharsets.UTF_8))
            runSystemctl("systemctl", "--user", "daemon-reload").getOrThrow()
            runSystemctl("systemctl", "--user", "enable", "--now", "--no-block", "$taskName.timer").getOrThrow()
            taskName
        }.onFailure {
            // `enable --now` can link the timer and then fail to start it; the link must not outlive its file.
            if (prevTimerBytes == null) {
                runCatching { runSystemctl("systemctl", "--user", "disable", "$taskName.timer") }
            }
            if (prevServiceBytes != null) {
                runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, serviceFile, serviceFile.name, prevServiceBytes) }
            } else {
                runCatching { serviceFile.delete() }
            }
            if (prevTimerBytes != null) {
                runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, timerFile, timerFile.name, prevTimerBytes) }
            } else {
                runCatching { timerFile.delete() }
            }
            runCatching { runSystemctl("systemctl", "--user", "daemon-reload") }
            if (prevTimerBytes != null) {
                runCatching {
                    runSystemctl("systemctl", "--user", "enable", "--now", "--no-block", "$taskName.timer")
                }
            }
        }
    }

    private fun ownsLegacyService(file: File): Boolean {
        val dir = quoteSystemdExecArg(paths.rootDir.absolutePath)
        return file.isFile && file.useLines { lines ->
            lines.singleOrNull { it.startsWith("ExecStart=") }?.contains(" --data-dir $dir --") == true
        }
    }

    override fun retireLegacyRegistrations(keep: Set<String>) {
        val prefix = "dialbird-dvr-" + schedulerRootDigest(paths, legacy = true) + "-DVR_"
        unitDir.listFiles().orEmpty().filter { it.name.startsWith(prefix) && it.extension == "service" }.forEach {
            val name = it.nameWithoutExtension
            val id = name.removePrefix(prefix)
            if (id !in keep && WindowsTaskScheduler.isValidRecordingId(id) &&
                ownsLegacyService(it) && !WindowsRecordingStorage.isRecordingLockHeld(paths, id) &&
                !isServiceUnitActive(name)
            ) removeTriggerWithoutStoppingService(name)
        }
    }

    override fun registerLogonRecoveryTask(): Result<String> {
        val resolved = resolveAgentCommand()
        val execArgs = buildList {
            add(resolved.command)
            addAll(resolved.baseArguments)
            add(logonAgentModeArgument(paths))
        }
        val serviceContent = buildServiceUnit(
            description = "Dialbird DVR Logon Recovery",
            execArgs = execArgs,
            wantedBy = "default.target",
            serviceType = if (execArgs.last() == "--daemon") "simple" else "oneshot",
        )
        val dir = unitDir
        val recoveryUnit = logonRecoveryTaskName()
        val recoveryFile = serviceUnitFile(recoveryUnit)
        val prevBytes = if (recoveryFile.isFile) runCatching { recoveryFile.readBytes() }.getOrNull() else null
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            DesktopSchedulerProcessRunner.writeBytesAtomic(dir, recoveryFile, recoveryFile.name, serviceContent.toByteArray(StandardCharsets.UTF_8))
            runSystemctl("systemctl", "--user", "daemon-reload").getOrThrow()
            runSystemctl("systemctl", "--user", "enable", "$recoveryUnit.service").getOrThrow()
            runCatching {
                val old = "dialbird-dvr-recovery-" + schedulerRootDigest(paths, legacy = true)
                val file = serviceUnitFile(old)
                // Do not stop a running daemon during its own upgrade.
                if (ownsLegacyService(file) && runSystemctl("systemctl", "--user", "disable", "$old.service").isSuccess) {
                    file.delete()
                    runSystemctl("systemctl", "--user", "daemon-reload")
                }
            }
            recoveryUnit
        }.onFailure {
            if (prevBytes != null) {
                runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, recoveryFile, recoveryFile.name, prevBytes) }
                runCatching { runSystemctl("systemctl", "--user", "daemon-reload") }
                runCatching { runSystemctl("systemctl", "--user", "enable", "$recoveryUnit.service") }
            } else {
                runCatching { recoveryFile.delete() }
                runCatching { runSystemctl("systemctl", "--user", "daemon-reload") }
            }
        }
    }

    private class BatchUnitSnapshot(
        val taskName: String,
        val serviceFile: File,
        val timerFile: File,
        val prevServiceBytes: ByteArray?,
        val prevTimerBytes: ByteArray?,
    )

    /** P58: Writes all changed unit files first and issues a single `daemon-reload` + `enable` call. */
    override fun scheduleRecordingBatch(
        tasks: List<DesktopDvrScheduler.ScheduledTaskRequest>,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
    ): Pair<List<String>, List<String>> {
        if (tasks.isEmpty()) return emptyList<String>() to emptyList()
        val dir = unitDir
        if (!dir.exists()) dir.mkdirs()
        val resolved = resolveAgentCommand()
        val updated = ArrayList<String>(tasks.size)
        val failed = ArrayList<String>()
        val writtenTimers = ArrayList<String>(tasks.size)
        val writtenSnapshots = ArrayList<BatchUnitSnapshot>(tasks.size)
        val recoveryUnit = logonRecoveryTaskName()
        for (req in tasks) {
            if (!WindowsTaskScheduler.isValidRecordingId(req.recordingId) ||
                req.taskName.equals(RECOVERY_UNIT_NAME, ignoreCase = true) ||
                req.taskName.equals(recoveryUnit, ignoreCase = true)
            ) {
                failed.add(req.recordingId)
                continue
            }
            var snapshot: BatchUnitSnapshot? = null
            val res = runCatching {
                validateUnitName(req.taskName)
                val execArgs = resolved.recordingArguments(req.recordingId, allowLoopback)
                val serviceContent = buildServiceUnit(
                    description = "Dialbird Scheduled DVR Task (${req.recordingId})",
                    execArgs = execArgs,
                )
                val timerContent = buildTimerUnit(
                    taskName = req.taskName,
                    recordingId = req.recordingId,
                    startEpochMs = req.startEpochMs,
                )
                val serviceFile = serviceUnitFile(req.taskName)
                val timerFile = timerUnitFile(req.taskName)
                val snap = BatchUnitSnapshot(
                    taskName = req.taskName,
                    serviceFile = serviceFile,
                    timerFile = timerFile,
                    prevServiceBytes = if (serviceFile.isFile) runCatching { serviceFile.readBytes() }.getOrNull() else null,
                    prevTimerBytes = if (timerFile.isFile) runCatching { timerFile.readBytes() }.getOrNull() else null,
                )
                snapshot = snap
                DesktopSchedulerProcessRunner.writeBytesAtomic(dir, serviceFile, serviceFile.name, serviceContent.toByteArray(StandardCharsets.UTF_8))
                DesktopSchedulerProcessRunner.writeBytesAtomic(dir, timerFile, timerFile.name, timerContent.toByteArray(StandardCharsets.UTF_8))
                snap
            }
            val committedSnap = res.getOrNull()
            if (committedSnap != null) {
                updated.add(req.recordingId)
                writtenTimers.add("${req.taskName}.timer")
                writtenSnapshots.add(committedSnap)
            } else {
                // Roll back any partial service/timer write for this failed item.
                snapshot?.let { snap ->
                    if (snap.prevServiceBytes != null) {
                        runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, snap.serviceFile, snap.serviceFile.name, snap.prevServiceBytes) }
                    } else {
                        runCatching { snap.serviceFile.delete() }
                    }
                    if (snap.prevTimerBytes != null) {
                        runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, snap.timerFile, snap.timerFile.name, snap.prevTimerBytes) }
                    } else {
                        runCatching { snap.timerFile.delete() }
                    }
                }
                failed.add(req.recordingId)
            }
        }
        if (writtenTimers.isNotEmpty()) {
            val reloadRes = runSystemctl("systemctl", "--user", "daemon-reload")
            val enableRes = if (reloadRes.isSuccess) {
                val enableCmd = arrayOf("systemctl", "--user", "enable", "--now", "--no-block") + writtenTimers.toTypedArray()
                runSystemctl(*enableCmd)
            } else {
                null
            }
            if (reloadRes.isFailure || enableRes?.isFailure == true) {
                // Roll back all newly written or overwritten unit files so failed batches leave no orphan units.
                val newTimers = writtenSnapshots
                    .filter { it.prevTimerBytes == null }
                    .map { "${it.taskName}.timer" }
                if (enableRes != null && newTimers.isNotEmpty()) {
                    val disableCmd = arrayOf("systemctl", "--user", "disable") + newTimers.toTypedArray()
                    runCatching { runSystemctl(*disableCmd) }
                }
                for (snap in writtenSnapshots) {
                    if (snap.prevServiceBytes != null) {
                        runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, snap.serviceFile, snap.serviceFile.name, snap.prevServiceBytes) }
                    } else {
                        runCatching { snap.serviceFile.delete() }
                    }
                    if (snap.prevTimerBytes != null) {
                        runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, snap.timerFile, snap.timerFile.name, snap.prevTimerBytes) }
                    } else {
                        runCatching { snap.timerFile.delete() }
                    }
                }
                runCatching { runSystemctl("systemctl", "--user", "daemon-reload") }
                val existingTimers = writtenSnapshots
                    .filter { it.prevTimerBytes != null }
                    .map { "${it.taskName}.timer" }
                if (existingTimers.isNotEmpty()) {
                    val reenableCmd = arrayOf("systemctl", "--user", "enable", "--now", "--no-block") + existingTimers.toTypedArray()
                    runCatching { runSystemctl(*reenableCmd) }
                }
                failed.addAll(updated)
                updated.clear()
            }
        }
        return updated to failed
    }

    override fun runTaskNow(taskName: String): Result<Unit> {
        validateUnitName(taskName)
        return runSystemctl("systemctl", "--user", "start", "--no-block", "$taskName.service").map { Unit }
    }

    private fun completeUnit(taskName: String): File? {
        validateUnitName(taskName)
        val service = serviceUnitFile(taskName)
        if (!service.isFile || service.length() == 0L) return null
        if (taskName == logonRecoveryTaskName()) return service
        return timerUnitFile(taskName).takeIf { it.isFile && it.length() > 0L }
    }

    override fun queryTaskExists(taskName: String): Boolean {
        val unit = completeUnit(taskName) ?: return false
        return runSystemctl("systemctl", "--user", "is-enabled", "--quiet", unit.name).isSuccess &&
            (taskName == logonRecoveryTaskName() || runSystemctl("systemctl", "--user", "is-active", "--quiet", unit.name).isSuccess)
    }

    override fun deleteTask(taskName: String): Boolean {
        validateUnitName(taskName)
        val timerFile = timerUnitFile(taskName)
        val serviceFile = serviceUnitFile(taskName)
        val hadFiles = timerFile.exists() || serviceFile.exists()
        val disableRes = runSystemctl("systemctl", "--user", "disable", "--now", "--no-block", "$taskName.timer")
        runSystemctl("systemctl", "--user", "stop", "--no-block", "$taskName.service")
        runSystemctl("systemctl", "--user", "reset-failed", "$taskName.service", "$taskName.timer")
        val deletedTimer = !timerFile.exists() || timerFile.delete()
        val deletedService = !serviceFile.exists() || serviceFile.delete()
        if (hadFiles) {
            runSystemctl("systemctl", "--user", "daemon-reload")
        }
        return (disableRes.isSuccess || hadFiles) && deletedTimer && deletedService
    }

    /**
     * Cleans up timer and unit files after a recording finishes without stopping the currently
     * running `.service` unit from inside itself.
     */
    fun cleanupCompletedRecordingUnits(recordingId: String): Boolean {
        val taskName = recordingTaskName(recordingId)
        val timerFile = timerUnitFile(taskName)
        val serviceFile = serviceUnitFile(taskName)
        val hadFiles = timerFile.exists() || serviceFile.exists()
        runSystemctl("systemctl", "--user", "disable", "--now", "--no-block", "$taskName.timer")
        val deletedTimer = !timerFile.exists() || timerFile.delete()
        val deletedService = !serviceFile.exists() || serviceFile.delete()
        if (hadFiles) {
            runSystemctl("systemctl", "--user", "daemon-reload")
        }
        return deletedTimer && deletedService
    }

    private fun isServiceUnitActive(taskName: String): Boolean {
        val res = runSystemctl("systemctl", "--user", "is-active", "$taskName.service")
        if (res.isFailure) return false
        val state = res.getOrDefault("").trim().lowercase(Locale.ROOT)
        return state in ACTIVE_SYSTEMD_STATES
    }

    override fun isRecordingActiveOrLocked(recordingId: String): Boolean {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return false
        if (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) return true
        return isServiceUnitActive(recordingTaskName(recordingId))
    }

    override fun deleteOrphanedTrigger(recordingId: String): Boolean {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return false
        if (isRecordingActiveOrLocked(recordingId)) return false
        return removeTriggerWithoutStoppingService(recordingTaskName(recordingId))
    }

    private fun removeTriggerWithoutStoppingService(taskName: String): Boolean {
        val timerFile = timerUnitFile(taskName)
        val serviceFile = serviceUnitFile(taskName)
        val hadFiles = timerFile.exists() || serviceFile.exists()
        val disableRes = runSystemctl("systemctl", "--user", "disable", "--now", "--no-block", "$taskName.timer")
        runSystemctl("systemctl", "--user", "reset-failed", "$taskName.timer", "$taskName.service")
        val deletedTimer = !timerFile.exists() || timerFile.delete()
        val deletedService = !serviceFile.exists() || serviceFile.delete()
        if (hadFiles) {
            runSystemctl("systemctl", "--user", "daemon-reload")
        }
        return (disableRes.isSuccess || hadFiles) && deletedTimer && deletedService
    }

    override fun listScheduledRecordingIds(): Set<String> {
        val ids = LinkedHashSet<String>()
        val prefix = scopedDvrUnitPrefix
        val recoveryUnit = logonRecoveryTaskName()
        val res = runSystemctl(
            "systemctl",
            "--user",
            "list-units",
            "--type=timer",
            "--all",
            "--no-legend",
            "--plain",
            "--no-pager",
        )
        if (res.isSuccess) {
            for (line in res.getOrDefault("").lineSequence()) {
                val token = line.trim().split(WHITESPACE_RE).firstOrNull {
                    it.endsWith(".timer")
                } ?: continue
                extractScopedRecordingIdFromUnitName(token, prefix, recoveryUnit)?.let(ids::add)
            }
        }
        val dir = unitDir
        if (dir.isDirectory) {
            for (file in dir.listFiles().orEmpty()) {
                if (!file.isFile) continue
                extractScopedRecordingIdFromUnitName(file.name, prefix, recoveryUnit)?.let(ids::add)
            }
        }
        return ids
    }

    private fun runSystemctl(vararg cmd: String): Result<String> {
        commandRunner?.let { runner ->
            return runner(cmd.toList())
        }
        return executeBoundedProcess(
            cmd = cmd.toList(),
            timeoutSeconds = processTimeoutSeconds,
            maxOutputBytes = maxOutputBytes,
        )
    }

    internal fun executeBoundedProcess(
        cmd: List<String>,
        timeoutSeconds: Long = processTimeoutSeconds,
        maxOutputBytes: Int = this.maxOutputBytes,
    ): Result<String> = DesktopSchedulerProcessRunner.run(
        cmd = cmd,
        toolLabel = "systemctl",
        timeoutSeconds = timeoutSeconds,
        maxOutputBytes = maxOutputBytes,
        charset = StandardCharsets.UTF_8,
    )

    companion object {
        const val RECOVERY_UNIT_NAME = "dialbird-dvr-recovery"
        const val DEFAULT_PROCESS_TIMEOUT_SECONDS = 20L
        const val DEFAULT_MAX_OUTPUT_BYTES = 64 * 1024

        private val VALID_PREFIX_RE = Regex("^[A-Za-z0-9_-]{1,32}$")
        private val VALID_UNIT_NAME_RE = Regex("^[A-Za-z0-9_-]{1,128}$")
        private val WHITESPACE_RE = Regex("\\s+")
        private val ON_CALENDAR_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
        private val ACTIVE_SYSTEMD_STATES = setOf("active", "activating", "reloading")

        internal fun extractScopedRecordingIdFromUnitName(
            unitName: String,
            prefix: String,
            recoveryUnitName: String,
        ): String? {
            val base = when {
                unitName.endsWith(".timer") -> unitName.removeSuffix(".timer")
                unitName.endsWith(".service") -> unitName.removeSuffix(".service")
                else -> return null
            }
            if (base == RECOVERY_UNIT_NAME || base == recoveryUnitName) return null
            if (!base.startsWith(prefix)) return null
            val candidateId = base.removePrefix(prefix)
            if (candidateId.startsWith("Test_", ignoreCase = true)) return null
            return candidateId.takeIf { WindowsTaskScheduler.isValidRecordingId(it) }
        }

        fun resolveDefaultUnitDir(
            homeDir: File = File(System.getProperty("user.home")),
            xdgConfigHome: String? = System.getenv("XDG_CONFIG_HOME"),
        ): File {
            val cfgBase = xdgConfigHome?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
                ?.takeIf { it.isAbsolute }
                ?: File(homeDir, ".config")
            return File(cfgBase, "systemd/user")
        }

        internal fun validateUnitName(taskName: String) {
            require(VALID_UNIT_NAME_RE.matches(taskName) && !taskName.contains("..")) {
                "Invalid systemd unit name: $taskName"
            }
        }

        private fun stripControlChars(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                if (ch.code < 0x20 || ch.code == 0x7F) continue
                sb.append(ch)
            }
            return sb.toString()
        }

        internal fun quoteSystemdExecArg(arg: String): String {
            require(arg.none { it == '\r' || it == '\n' || it == '\u0000' }) {
                "Systemd ExecStart argument must not contain control/newline characters"
            }
            val escapedSpecifiers = arg
                .replace("%", "%%")
                .replace("$", "$$")
            val needsQuotes = escapedSpecifiers.isEmpty() || escapedSpecifiers.any {
                it.isWhitespace() || it == '"' || it == '\'' || it == '\\' || it == ';'
            }
            if (!needsQuotes) return escapedSpecifiers
            val sb = StringBuilder(escapedSpecifiers.length + 4)
            sb.append('"')
            for (ch in escapedSpecifiers) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    else -> sb.append(ch)
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}
