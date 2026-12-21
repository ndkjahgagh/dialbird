package com.dialbird.app.windows.agent

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D-22: agent mode the per-user logon task starts. MSIX installs launch `--daemon` from their StartupTask, so their
 * logon task only recovers (`--recover`). Portable/unpackaged Windows installs and Linux/macOS have no other
 * launcher, so their logon task starts the daemon itself (it runs the same recovery on start): Auto-DVR, due
 * recordings and the LAN companion then survive a reboot without opening the GUI.
 */
internal fun logonAgentModeArgument(paths: WindowsPlatformPaths): String =
    if (paths.isPackaged) "--recover" else "--daemon"

/** M40: Canonical lowercase rootDir digest (8 hex chars) isolating per-install OS tasks/units/labels. */
internal fun schedulerRootDigest(paths: WindowsPlatformPaths): String {
    val canonical = runCatching { paths.rootDir.canonicalPath }.getOrDefault(paths.rootDir.absolutePath)
        .lowercase(java.util.Locale.ROOT)
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
    return digest.take(4).joinToString("") { "%02x".format(it) }
}

internal const val PACKAGED_TASK_HORIZON_MS: Long = 48L * 60L * 60L * 1_000L

data class SchedulerReconcileResult(
    val removedTaskIds: List<String> = emptyList(),
    val updatedTaskIds: List<String> = emptyList(),
    val failedTaskIds: List<String> = emptyList(),
)

/**
 * Cross-OS closed-app DVR scheduler contract implemented by:
 * - [WindowsTaskScheduler] (Windows Task Scheduler `schtasks`)
 * - [LinuxSystemdScheduler] (Linux `systemd --user` timers & oneshot services)
 * - [MacOsLaunchdScheduler] (macOS `~/Library/LaunchAgents` plists via `launchctl`)
 */
interface DesktopDvrScheduler {
    fun recordingTaskName(recordingId: String, prefix: String = "DVR_"): String

    fun logonRecoveryTaskName(): String

    fun scheduleRecordingTask(
        recordingId: String,
        startEpochMs: Long,
        taskName: String = recordingTaskName(recordingId),
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): Result<String>

    /**
     * Like [scheduleRecordingTask], but also tells the OS scheduler when the padded window ends so it can size
     * the task's run-time limit (D-52). Schedulers without such a limit simply ignore [endEpochMs].
     */
    fun scheduleRecordingWindowTask(
        recordingId: String,
        startEpochMs: Long,
        endEpochMs: Long,
        taskName: String = recordingTaskName(recordingId),
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): Result<String> = scheduleRecordingTask(
        recordingId = recordingId,
        startEpochMs = startEpochMs,
        taskName = taskName,
        wakeToRun = wakeToRun,
        allowLoopback = allowLoopback,
    )

    fun registerLogonRecoveryTask(): Result<String>

    fun runTaskNow(taskName: String): Result<Unit>

    fun queryTaskExists(taskName: String): Boolean

    fun deleteTask(taskName: String): Boolean

    fun deleteRecordingTask(recordingId: String): Boolean =
        deleteTask(recordingTaskName(recordingId))

    /**
     * Idempotently updates a scheduled recording's start trigger when padding or schedule window changes.
     * If [previousStartEpochMs] matches [newStartEpochMs] and the OS task already exists, returns
     * success without unnecessary OS scheduler churn.
     */
    fun updateRecordingWindow(
        recordingId: String,
        newStartEpochMs: Long,
        previousStartEpochMs: Long? = null,
        taskName: String = recordingTaskName(recordingId),
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): Result<String> {
        val startChanged = previousStartEpochMs == null || previousStartEpochMs != newStartEpochMs
        if (!startChanged && queryTaskExists(taskName)) {
            return Result.success(taskName)
        }
        return scheduleRecordingTask(
            recordingId = recordingId,
            startEpochMs = newStartEpochMs,
            taskName = taskName,
            wakeToRun = wakeToRun,
            allowLoopback = allowLoopback,
        )
    }

    /** Lists recording IDs currently registered in the OS scheduler (excluding logon recovery). */
    fun listScheduledRecordingIds(): Set<String> = emptySet()

    /** P58: Directory where per-recording schedule hashes are persisted to skip unchanged OS task updates. */
    fun scheduleHashCacheDir(): File? = null

    /** M182: True when running as a packaged MSIX install whose out-of-package tasks should be horizon-bounded. */
    fun isPackagedInstall(): Boolean = false

    /** Changes when an unchanged schedule needs a different agent command line. */
    fun scheduleCommandVersion(): String = ""

    /** An orphan inventory may include partial registrations that need repair before reuse. */
    fun reusableRecordingIds(candidates: Set<String>): Set<String> = candidates

    /**
     * P58: Optional batch install hook (used by [LinuxSystemdScheduler] to write all changed unit
     * files first and issue a single `daemon-reload` + `enable`). Returns `null` to fall back to
     * per-task scheduling.
     */
    fun scheduleRecordingBatch(
        tasks: List<ScheduledTaskRequest>,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
    ): Pair<List<String>, List<String>>? = null

    data class ScheduledTaskRequest(
        val recordingId: String,
        val startEpochMs: Long,
        val endEpochMs: Long?,
        val taskName: String,
    )

    /**
     * Returns true when [recordingId] currently holds an active recording lock or running execution
     * unit and must not be stopped or deleted by orphan reconciliation.
     */
    fun isRecordingActiveOrLocked(recordingId: String): Boolean = false

    /**
     * Removes an orphaned scheduler trigger for [recordingId] during reconciliation without
     * stopping an active capture service unit.
     */
    fun deleteOrphanedTrigger(recordingId: String): Boolean = deleteRecordingTask(recordingId)

    /**
     * Reconciles OS-registered DVR tasks against [desiredSchedules] (`recordingId -> startEpochMs`),
     * removing orphaned tasks while preserving the logon recovery task and idempotently ensuring
     * desired tasks are registered.
     */
    fun reconcileRecordingTasks(
        desiredSchedules: Map<String, Long>,
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): SchedulerReconcileResult = reconcileRecordingTasks(
        desiredSchedules = desiredSchedules,
        activeRecordingIds = emptySet(),
        wakeToRun = wakeToRun,
        allowLoopback = allowLoopback,
    )

    fun reconcileRecordingTasks(
        desiredSchedules: Map<String, Long>,
        activeRecordingIds: Set<String>,
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
        /** Optional `recordingId -> padded endEpochMs`, so re-created tasks get a window-sized run-time limit. */
        desiredEnds: Map<String, Long> = emptyMap(),
    ): SchedulerReconcileResult {
        val existingIds = listScheduledRecordingIds()
        val removed = ArrayList<String>()
        val updated = ArrayList<String>()
        val failed = ArrayList<String>()
        // M182: Bound packaged MSIX WakeToRun tasks to a 48h horizon so uninstall leaves minimal future wakes.
        val nowMs = System.currentTimeMillis()
        val effectiveSchedules = if (isPackagedInstall()) {
            desiredSchedules.filterValues { startMs -> startMs <= nowMs + PACKAGED_TASK_HORIZON_MS }
        } else {
            desiredSchedules
        }
        val hashFile = scheduleHashCacheDir()?.let { File(it, "schedule-hashes.properties") }
        val prevHashes = loadScheduleHashes(hashFile)
        val nextHashes = HashMap<String, String>(prevHashes.size)
        var hashesDirty = false

        for (existingId in existingIds) {
            if (existingId !in effectiveSchedules) {
                if (existingId in activeRecordingIds || isRecordingActiveOrLocked(existingId)) {
                    continue
                }
                if (runCatching { deleteOrphanedTrigger(existingId) }.getOrDefault(false)) {
                    removed.add(existingId)
                    if (prevHashes.containsKey(existingId)) hashesDirty = true
                } else {
                    failed.add(existingId)
                }
            }
        }

        val toCreate = ArrayList<ScheduledTaskRequest>()
        val commandVersion by lazy { scheduleCommandVersion() }
        val reusableIds by lazy { reusableRecordingIds(existingIds.intersect(effectiveSchedules.keys)) }
        for ((recId, startMs) in effectiveSchedules) {
            if (!WindowsTaskScheduler.isValidRecordingId(recId)) {
                failed.add(recId)
                continue
            }
            val endMs = desiredEnds[recId]
            val taskName = recordingTaskName(recId)
            val hash = computeScheduleHash(taskName, startMs, endMs, wakeToRun, allowLoopback, commandVersion)
            // P58: Skip re-registering OS tasks whose schedule/options hash matches and task still exists.
            if (recId in existingIds && prevHashes[recId] == hash && recId in reusableIds) {
                nextHashes[recId] = hash
                continue
            }
            toCreate.add(ScheduledTaskRequest(recId, startMs, endMs, taskName))
            nextHashes[recId] = hash
            hashesDirty = true
        }

        if (toCreate.isNotEmpty()) {
            val batchResult = scheduleRecordingBatch(toCreate, wakeToRun, allowLoopback)
            if (batchResult != null) {
                updated.addAll(batchResult.first)
                failed.addAll(batchResult.second)
                for (failedId in batchResult.second) nextHashes.remove(failedId)
            } else {
                for (req in toCreate) {
                    val res = runCatching {
                        if (req.endEpochMs != null) {
                            scheduleRecordingWindowTask(
                                recordingId = req.recordingId,
                                startEpochMs = req.startEpochMs,
                                endEpochMs = req.endEpochMs,
                                taskName = req.taskName,
                                wakeToRun = wakeToRun,
                                allowLoopback = allowLoopback,
                            )
                        } else {
                            scheduleRecordingTask(
                                recordingId = req.recordingId,
                                startEpochMs = req.startEpochMs,
                                taskName = req.taskName,
                                wakeToRun = wakeToRun,
                                allowLoopback = allowLoopback,
                            )
                        }
                    }.getOrElse { Result.failure(it) }
                    if (res.isSuccess) {
                        updated.add(req.recordingId)
                    } else {
                        failed.add(req.recordingId)
                        nextHashes.remove(req.recordingId)
                    }
                }
            }
        }
        if (hashesDirty || prevHashes.keys != nextHashes.keys) {
            saveScheduleHashes(hashFile, nextHashes)
        }
        return SchedulerReconcileResult(
            removedTaskIds = removed,
            updatedTaskIds = updated,
            failedTaskIds = failed,
        )
    }

    private fun computeScheduleHash(
        taskName: String,
        startMs: Long,
        endMs: Long?,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
        commandVersion: String,
    ): String {
        val raw = "$taskName|$startMs|${endMs ?: -1L}|$wakeToRun|$allowLoopback$commandVersion"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun loadScheduleHashes(file: File?): Map<String, String> {
        if (file == null || !file.isFile) return emptyMap()
        return runCatching {
            val map = HashMap<String, String>()
            file.forEachLine(Charsets.UTF_8) { line ->
                val idx = line.indexOf('=')
                if (idx > 0 && idx < line.length - 1) {
                    map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun saveScheduleHashes(file: File?, hashes: Map<String, String>) {
        if (file == null) return
        runCatching {
            file.parentFile?.mkdirs()
            val text = hashes.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}=${it.value}" }
            DesktopSchedulerProcessRunner.writeBytesAtomic(
                file.parentFile,
                file,
                file.name,
                text.toByteArray(Charsets.UTF_8),
            )
        }
    }

    suspend fun scheduleRecordingTaskAsync(
        recordingId: String,
        startEpochMs: Long,
        taskName: String = recordingTaskName(recordingId),
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): Result<String> = withContext(Dispatchers.IO) {
        scheduleRecordingTask(
            recordingId = recordingId,
            startEpochMs = startEpochMs,
            taskName = taskName,
            wakeToRun = wakeToRun,
            allowLoopback = allowLoopback,
        )
    }

    suspend fun updateRecordingWindowAsync(
        recordingId: String,
        newStartEpochMs: Long,
        previousStartEpochMs: Long? = null,
        taskName: String = recordingTaskName(recordingId),
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): Result<String> = withContext(Dispatchers.IO) {
        updateRecordingWindow(
            recordingId = recordingId,
            newStartEpochMs = newStartEpochMs,
            previousStartEpochMs = previousStartEpochMs,
            taskName = taskName,
            wakeToRun = wakeToRun,
            allowLoopback = allowLoopback,
        )
    }

    suspend fun deleteRecordingTaskAsync(recordingId: String): Boolean = withContext(Dispatchers.IO) {
        deleteRecordingTask(recordingId)
    }

    suspend fun reconcileRecordingTasksAsync(
        desiredSchedules: Map<String, Long>,
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): SchedulerReconcileResult = withContext(Dispatchers.IO) {
        reconcileRecordingTasks(
            desiredSchedules = desiredSchedules,
            activeRecordingIds = emptySet(),
            wakeToRun = wakeToRun,
            allowLoopback = allowLoopback,
        )
    }

    suspend fun reconcileRecordingTasksAsync(
        desiredSchedules: Map<String, Long>,
        activeRecordingIds: Set<String>,
        wakeToRun: Boolean = true,
        allowLoopback: Boolean = false,
    ): SchedulerReconcileResult = withContext(Dispatchers.IO) {
        reconcileRecordingTasks(
            desiredSchedules = desiredSchedules,
            activeRecordingIds = activeRecordingIds,
            wakeToRun = wakeToRun,
            allowLoopback = allowLoopback,
        )
    }
}

internal object DesktopSchedulerProcessRunner {
    const val DEFAULT_TIMEOUT_SECONDS = 20L
    const val DEFAULT_MAX_OUTPUT_BYTES = 64 * 1024
    const val JVM_AGENT_ARGS_FILE_NAME = "dvr-agent-jvm.args"

    /**
     * Executes a scheduler CLI command with immediate stdin EOF, bounded output capture on a daemon
     * reader thread (preventing pipe-buffer deadlocks), and descendant-tree cleanup on timeout.
     */
    fun run(
        cmd: List<String>,
        toolLabel: String,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        charset: Charset = StandardCharsets.UTF_8,
    ): Result<String> = runCatching {
        val process = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        runCatching { process.outputStream.close() }
        val captured = ByteArrayOutputStream()
        val truncated = AtomicBoolean(false)
        val readerThread = Thread {
            runCatching {
                process.inputStream.use { inp ->
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        val remaining = maxOutputBytes - captured.size()
                        if (remaining > 0) {
                            captured.write(buf, 0, minOf(n, remaining))
                        }
                        if (n > remaining) {
                            truncated.set(true)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "dialbird-$toolLabel-reader"
            start()
        }

        val finished = try {
            process.waitFor(timeoutSeconds.coerceAtLeast(1L), TimeUnit.SECONDS)
        } catch (ie: InterruptedException) {
            try {
                val descendants = runCatching { process.toHandle().descendants().toList() }.getOrElse { emptyList() }
                for (child in descendants.asReversed()) {
                    if (child.isAlive) runCatching { child.destroyForcibly() }
                }
                process.destroyForcibly()
                runCatching { process.waitFor(500L, TimeUnit.MILLISECONDS) }
                runCatching { process.inputStream.close() }
                runCatching { readerThread.join(500L) }
            } finally {
                Thread.currentThread().interrupt()
            }
            throw ie
        }
        if (!finished) {
            val descendants = runCatching { process.toHandle().descendants().toList() }.getOrElse { emptyList() }
            for (child in descendants.asReversed()) {
                if (child.isAlive) runCatching { child.destroyForcibly() }
            }
            process.destroyForcibly()
            try {
                process.waitFor(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            runCatching { process.inputStream.close() }
            try {
                readerThread.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            error("$toolLabel timed out after ${timeoutSeconds}s: ${cmd.joinToString(" ")}")
        }
        try {
            readerThread.join(1_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val rawText = captured.toString(charset)
        val output = if (truncated.get()) "$rawText\n[truncated]" else rawText
        val code = process.exitValue()
        if (code != 0) {
            error("$toolLabel failed ($code): $output")
        }
        output
    }

    fun writeBytesAtomic(dir: File, target: File, prefix: String, bytes: ByteArray) {
        if (!dir.exists()) dir.mkdirs()
        val safePrefix = prefix.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "file" }
        val tmpFile = Files.createTempFile(dir.toPath(), ".$safePrefix.", ".tmp").toFile()
        try {
            tmpFile.writeBytes(bytes)
            try {
                Files.move(
                    tmpFile.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                Files.move(
                    tmpFile.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
        }
    }

    /**
     * Writes the shared JVM `@argsfile` used when schedulers invoke `DvrAgentMainKt` in dev/test
     * runs without a standalone native launcher binary.
     */
    fun writeJvmAgentArgsFile(paths: WindowsPlatformPaths): File {
        paths.ensureDirectories()
        val argsFile = File(paths.dvrLogsDir, JVM_AGENT_ARGS_FILE_NAME)
        val cp = System.getProperty("java.class.path").orEmpty()
        val escapedCp = cp.replace("\\", "\\\\").replace("\"", "\\\"")
        val escapedDataDir = paths.rootDir.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")
        val argsContent = buildString {
            appendLine("\"-Ddialbird.dataDir=$escapedDataDir\"")
            appendLine("-Dfile.encoding=UTF-8")
            appendLine("-cp")
            appendLine("\"$escapedCp\"")
            appendLine("com.dialbird.app.windows.agent.DvrAgentMainKt")
        }
        writeBytesAtomic(paths.dvrLogsDir, argsFile, "dvr-agent-jvm", argsContent.toByteArray(StandardCharsets.UTF_8))
        return argsFile
    }
}

object DesktopDvrSchedulers {
    fun forCurrentOs(
        paths: WindowsPlatformPaths,
        os: DesktopOs = detectDesktopOs(),
    ): DesktopDvrScheduler = when (os) {
        DesktopOs.WINDOWS -> WindowsTaskScheduler(paths)
        DesktopOs.LINUX -> LinuxSystemdScheduler(paths)
        DesktopOs.MACOS -> MacOsLaunchdScheduler(paths)
    }
}
