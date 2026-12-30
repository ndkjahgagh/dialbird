package com.dialbird.app.windows.agent

import com.dialbird.app.data.desktop.detectUnixTimeZoneId
import com.dialbird.app.data.windows.WindowsPlatformPaths
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Per-user macOS `launchd` LaunchAgent scheduler (`~/Library/LaunchAgents/com.dialbird.dvr.<id>.plist`).
 *
 * Generates XML plists with `StartCalendarInterval` and XML-escaped `<ProgramArguments>`,
 * loaded/unloaded via modern `launchctl bootstrap` / `bootout` against `gui/<uid>` (avoiding
 * deprecated `load -w` / `unload -w` which bloat `/var/db/com.apple.xpc.launchd/disabled.<uid>.plist`,
 * `VP2-OPS-09`).
 */
class MacOsLaunchdScheduler(
    private val paths: WindowsPlatformPaths,
    private val launchAgentsDirOverride: File? = null,
    private val agentExeOverride: File? = null,
    private val commandRunner: ((List<String>) -> Result<String>)? = null,
    private val processTimeoutSeconds: Long = DesktopSchedulerProcessRunner.DEFAULT_TIMEOUT_SECONDS,
    private val maxOutputBytes: Int = DesktopSchedulerProcessRunner.DEFAULT_MAX_OUTPUT_BYTES,
    private val selfCommandProvider: () -> File? = {
        ProcessHandle.current().info().command().orElse(null)?.let(::File)
    },
    private val domainTargetProvider: () -> String = ::resolveUserGuiDomain,
    // launchd uses the current system zone. The JVM default stays at the zone the process started in, and a
    // long-lived daemon would write its plists in that old zone.
    private val zoneIdProvider: () -> ZoneId = {
        detectUnixTimeZoneId()?.let { ZoneId.of(it) } ?: ZoneId.systemDefault()
    },
) : DesktopDvrScheduler {

    internal var xpcServiceNameProvider: () -> String? = { System.getenv("XPC_SERVICE_NAME") }

    /**
     * Launches a detached post-exit `launchctl bootout <domain>/<label>` when a launchd-spawned
     * `--record` job cleans up itself, avoiding both synchronous self-SIGTERM and lingering
     * in-memory `launchd` jobs after plist removal.
     */
    internal var detachedSelfBootoutLauncher: ((domain: String, label: String) -> Unit)? = null

    val launchAgentsDir: File
        get() = launchAgentsDirOverride ?: resolveDefaultLaunchAgentsDir()

    private val scopeDigest: String
        get() = schedulerRootDigest(paths)

    private val scopedLabelPrefix: String
        get() = "$LABEL_PREFIX.$scopeDigest"

    override fun scheduleHashCacheDir(): File = paths.dvrLogsDir

    // Plists embed the agent's absolute path and a wall-clock start time, so a moved .app or a new system time
    // zone must re-register them.
    override fun scheduleCommandVersion(): String {
        val resolved = resolveAgentCommand()
        return (listOf(resolved.command) + resolved.baseArguments + zoneIdProvider().id)
            .joinToString("\u0000", prefix = "|")
    }

    override fun recordingTaskName(recordingId: String, prefix: String): String {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        require(VALID_PREFIX_RE.matches(prefix)) { "Invalid task prefix: $prefix" }
        // M40: Scope LaunchAgent labels to the canonical data root so separate installs never delete each other's plists.
        val label = if (prefix == "DVR_") {
            "$scopedLabelPrefix.$recordingId"
        } else {
            val cleanPrefix = prefix.trimEnd('_').ifEmpty { "custom" }
            require(!cleanPrefix.equals("recovery", ignoreCase = true)) { "Reserved task prefix: $prefix" }
            "$scopedLabelPrefix.$cleanPrefix.$recordingId"
        }
        require(!label.equals(logonRecoveryTaskName(), ignoreCase = true)) {
            "Recording label cannot collide with recovery label: $label"
        }
        return label
    }

    override fun logonRecoveryTaskName(): String = "$scopedLabelPrefix.recovery"

    fun plistFile(label: String): File {
        validateLabel(label)
        val base = launchAgentsDir.toPath().normalize()
        val resolved = base.resolve("$label.plist").normalize()
        require(resolved.parent == base) { "Plist path escaped LaunchAgents directory: $label" }
        return resolved.toFile()
    }

    fun resolveAgentCommand(allowJvmFallback: Boolean = true): UnixAgentCommand =
        UnixAgentCommand.resolve(paths, agentExeOverride, selfCommandProvider()?.parentFile, allowJvmFallback)

    internal fun buildRecordingPlist(
        label: String,
        programArguments: List<String>,
        startEpochMs: Long,
        zoneId: ZoneId = zoneIdProvider(),
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String {
        validateLabel(label)
        require(programArguments.isNotEmpty()) { "ProgramArguments must not be empty" }
        val fireAtMs = maxOf(startEpochMs, nowEpochMs + 1_000L)
        val nowDt = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowEpochMs), zoneId)
        val dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(fireAtMs), zoneId)
        // launchd.plist(5) StartCalendarInterval has minute granularity and no Year key (Month/Day/Hour/Minute
        // only); same-minute, imminent (<=65s), or past targets set RunAtLoad=true, and completed recordings
        // always bootout/delete their plist via cleanupCompletedRecordingPlist so no yearly re-fire occurs.
        val isSameOrPastMinute = (fireAtMs - nowEpochMs) <= 65_000L ||
            !dt.truncatedTo(ChronoUnit.MINUTES).isAfter(nowDt.truncatedTo(ChronoUnit.MINUTES))
        val outLog = File(paths.dvrLogsDir, "$label.out.log").absolutePath
        val errLog = File(paths.dvrLogsDir, "$label.err.log").absolutePath
        val argsXml = programArguments.joinToString("\n") { arg ->
            "        <string>${xmlEscape(validatePlistArg(arg))}</string>"
        }
        return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>${xmlEscape(label)}</string>
    <key>ProgramArguments</key>
    <array>
$argsXml
    </array>
    <key>StartCalendarInterval</key>
    <dict>
        <key>Month</key>
        <integer>${dt.monthValue}</integer>
        <key>Day</key>
        <integer>${dt.dayOfMonth}</integer>
        <key>Hour</key>
        <integer>${dt.hour}</integer>
        <key>Minute</key>
        <integer>${dt.minute}</integer>
    </dict>
    <key>RunAtLoad</key>
    <${if (isSameOrPastMinute) "true" else "false"}/>
    <key>StandardOutPath</key>
    <string>${xmlEscape(outLog)}</string>
    <key>StandardErrorPath</key>
    <string>${xmlEscape(errLog)}</string>
</dict>
</plist>
""".trimIndent() + "\n"
    }

    internal fun buildLogonRecoveryPlist(
        programArguments: List<String>,
        label: String = RECOVERY_LABEL,
    ): String {
        require(programArguments.isNotEmpty()) { "ProgramArguments must not be empty" }
        val outLog = File(paths.dvrLogsDir, "$label.out.log").absolutePath
        val errLog = File(paths.dvrLogsDir, "$label.err.log").absolutePath
        val argsXml = programArguments.joinToString("\n") { arg ->
            "        <string>${xmlEscape(validatePlistArg(arg))}</string>"
        }
        return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>${xmlEscape(label)}</string>
    <key>ProgramArguments</key>
    <array>
$argsXml
    </array>
    <key>RunAtLoad</key>
    <true/>
    <key>StandardOutPath</key>
    <string>${xmlEscape(outLog)}</string>
    <key>StandardErrorPath</key>
    <string>${xmlEscape(errLog)}</string>
</dict>
</plist>
""".trimIndent() + "\n"
    }

    override fun scheduleRecordingTask(
        recordingId: String,
        startEpochMs: Long,
        taskName: String,
        wakeToRun: Boolean,
        allowLoopback: Boolean,
    ): Result<String> {
        require(WindowsTaskScheduler.isValidRecordingId(recordingId)) { "Invalid recording id: $recordingId" }
        validateLabel(taskName)
        require(
            !taskName.equals(RECOVERY_LABEL, ignoreCase = true) &&
                !taskName.equals(logonRecoveryTaskName(), ignoreCase = true),
        ) {
            "Recording label cannot collide with recovery label: $taskName"
        }
        val resolved = resolveAgentCommand()
        val args = resolved.recordingArguments(recordingId, allowLoopback)
        val plistXml = buildRecordingPlist(
            label = taskName,
            programArguments = args,
            startEpochMs = startEpochMs,
        )
        return installAndLoadPlist(taskName, plistXml)
    }

    private fun ownsLegacyPlist(file: File): Boolean {
        val args = file.readLines().map { it.trim() }
        val index = args.indexOf("<string>--data-dir</string>")
        val root = xmlEscape(paths.rootDir.absolutePath)
        return index >= 0 && args.getOrNull(index + 1) == "<string>$root</string>"
    }

    override fun retireLegacyRegistrations(keep: Set<String>) {
        val prefix = "$LABEL_PREFIX." + schedulerRootDigest(paths, legacy = true) + "."
        launchAgentsDir.listFiles().orEmpty().filter { it.name.startsWith(prefix) && it.extension == "plist" }.forEach {
            val name = it.nameWithoutExtension
            val id = name.removePrefix(prefix)
            if (id != "recovery" && id !in keep && WindowsTaskScheduler.isValidRecordingId(id) &&
                ownsLegacyPlist(it) && !WindowsRecordingStorage.isRecordingLockHeld(paths, id) &&
                xpcServiceNameProvider()?.trim() != name
            ) deleteTask(name)
        }
    }

    override fun registerLogonRecoveryTask(): Result<String> {
        val resolved = resolveAgentCommand()
        val args = buildList {
            add(resolved.command)
            addAll(resolved.baseArguments)
            add(logonAgentModeArgument(paths))
        }
        val recoveryLabel = logonRecoveryTaskName()
        val plistXml = buildLogonRecoveryPlist(args, label = recoveryLabel)
        return installAndLoadPlist(recoveryLabel, plistXml).onSuccess {
            runCatching {
                val old = "$LABEL_PREFIX." + schedulerRootDigest(paths, legacy = true) + ".recovery"
                val file = plistFile(old)
                if (file.isFile && ownsLegacyPlist(file) && xpcServiceNameProvider()?.trim() != old) deleteTask(old)
            }
        }
    }

    private fun installAndLoadPlist(label: String, plistXml: String): Result<String> = runCatching {
        if (com.sun.jna.Platform.isMac()) {
            paths.ensureDirectories()
        }
        val dir = launchAgentsDir
        if (!dir.exists()) dir.mkdirs()
        val file = plistFile(label)
        val domain = domainTargetProvider()
        val serviceTarget = "$domain/$label"
        val previousBytes = if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
        val existingText = previousBytes?.toString(StandardCharsets.UTF_8)
        val wasLoaded = previousBytes != null && runLaunchctl("launchctl", "list", label).isSuccess
        if (existingText == plistXml && wasLoaded) {
            return@runCatching label
        }
        val tmpPath = Files.createTempFile(dir.toPath(), ".$label.", ".plist.tmp")
        val tmpFile = tmpPath.toFile()
        runCatching {
            Files.setPosixFilePermissions(tmpPath, PosixFilePermissions.fromString("rw-------"))
        }
        try {
            // Stage replacement plist before booting out any previously active LaunchAgent.
            tmpFile.writeText(plistXml, StandardCharsets.UTF_8)
            if (previousBytes != null) {
                runLaunchctl("launchctl", "bootout", serviceTarget)
            }
            try {
                Files.move(
                    tmpPath,
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                Files.move(
                    tmpPath,
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (err: Throwable) {
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
            if (previousBytes != null) {
                runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, file, "$label.plist", previousBytes) }
                if (wasLoaded) {
                    runCatching { runLaunchctl("launchctl", "bootstrap", domain, file.absolutePath) }
                }
            }
            throw err
        } finally {
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
        }
        runCatching {
            runLaunchctl("launchctl", "bootstrap", domain, file.absolutePath).getOrThrow()
        }.onFailure { err ->
            if (previousBytes != null) {
                // Restore previously working registration rather than deleting it on reload failure.
                runCatching { DesktopSchedulerProcessRunner.writeBytesAtomic(dir, file, "$label.plist", previousBytes) }
                if (wasLoaded) {
                    runCatching { runLaunchctl("launchctl", "bootstrap", domain, file.absolutePath) }
                }
            } else {
                // Do not leave an unloaded/orphaned plist behind when fresh launchctl bootstrap fails.
                runCatching { file.delete() }
            }
            throw err
        }
        label
    }

    override fun runTaskNow(taskName: String): Result<Unit> {
        validateLabel(taskName)
        return runLaunchctl("launchctl", "start", taskName).map { Unit }
    }

    override fun reusableRecordingIds(candidates: Set<String>): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        // One launchctl call for the full batch. The orphan inventory alone also contains unloaded plists.
        val loaded = loadedRecordingIds()
        return candidates.filterTo(mutableSetOf()) { id ->
            id in loaded && plistFile(recordingTaskName(id)).let { it.isFile && it.length() > 0L }
        }
    }

    override fun queryTaskExists(taskName: String): Boolean {
        validateLabel(taskName)
        val file = plistFile(taskName)
        if (!file.isFile || file.length() == 0L) return false
        return runLaunchctl("launchctl", "list", taskName).isSuccess
    }

    override fun deleteTask(taskName: String): Boolean {
        validateLabel(taskName)
        val file = plistFile(taskName)
        val existed = file.exists()
        val domain = domainTargetProvider()
        val bootoutRes = runLaunchctl("launchctl", "bootout", "$domain/$taskName")
        val unloadedOrAbsent = bootoutRes.isSuccess ||
            isLaunchctlAbsentError(bootoutRes.exceptionOrNull()?.message.orEmpty()) ||
            runLaunchctl("launchctl", "list", taskName).isFailure
        if (!unloadedOrAbsent) {
            return false
        }
        deleteLaunchdLogs(taskName)
        return !existed || file.delete()
    }

    fun cleanupCompletedRecordingPlist(recordingId: String): Boolean {
        val label = recordingTaskName(recordingId)
        val file = plistFile(label)
        val fileDeleted = !file.exists() || runCatching { file.delete() }.getOrDefault(false)
        deleteLaunchdLogs(label)
        // Skip synchronous self-bootout when running inside the launchd job itself: bootout sends
        // SIGTERM/SIGKILL to our own process. Instead, schedule a detached post-exit bootout (and
        // listScheduledRecordingIds() also discovers loaded jobs without a disk plist so periodic
        // daemon reconciliation evicts any stragglers).
        if (xpcServiceNameProvider()?.trim() == label) {
            val domain = domainTargetProvider()
            val launcher = detachedSelfBootoutLauncher
            if (launcher != null) {
                runCatching { launcher(domain, label) }
            } else if (commandRunner == null) {
                spawnDetachedSelfBootout(domain, label)
            }
            return fileDeleted
        }
        val domain = domainTargetProvider()
        val bootoutRes = runLaunchctl("launchctl", "bootout", "$domain/$label")
        val unloadedOrAbsent = bootoutRes.isSuccess ||
            isLaunchctlAbsentError(bootoutRes.exceptionOrNull()?.message.orEmpty()) ||
            runLaunchctl("launchctl", "list", label).isFailure
        return fileDeleted && unloadedOrAbsent
    }

    private fun deleteLaunchdLogs(label: String) {
        if (label.equals(RECOVERY_LABEL, ignoreCase = true) ||
            label.equals(logonRecoveryTaskName(), ignoreCase = true)
        ) return
        runCatching { File(paths.dvrLogsDir, "$label.out.log").delete() }
        runCatching { File(paths.dvrLogsDir, "$label.err.log").delete() }
    }

    fun pruneStaleLaunchdLogs(activeOrPendingIds: Set<String>): Int {
        val dir = paths.dvrLogsDir
        if (!dir.isDirectory) return 0
        val recoveryLabel = logonRecoveryTaskName()
        val prefix = "$scopedLabelPrefix."
        var pruned = 0
        for (file in dir.listFiles().orEmpty()) {
            if (!file.isFile) continue
            val name = file.name
            if (!name.startsWith(prefix)) continue
            val suffix = when {
                name.endsWith(".out.log") -> ".out.log"
                name.endsWith(".err.log") -> ".err.log"
                else -> continue
            }
            val label = name.removeSuffix(suffix)
            if (label.equals(RECOVERY_LABEL, ignoreCase = true) || label.equals(recoveryLabel, ignoreCase = true)) continue
            val candidateId = label.removePrefix(prefix)
            if (!WindowsTaskScheduler.isValidRecordingId(candidateId)) continue
            if (candidateId in activeOrPendingIds || isRecordingActiveOrLocked(candidateId)) continue
            if (runCatching { file.delete() }.getOrDefault(false)) {
                pruned++
            }
        }
        return pruned
    }

    private fun isLaunchctlAbsentError(rawMsg: String): Boolean {
        val msg = rawMsg.lowercase(Locale.ROOT)
        return "could not find" in msg ||
            "no such process" in msg ||
            "not found" in msg ||
            "could not unload" in msg ||
            "boot-out failed: 3" in msg ||
            "service could not be found" in msg
    }

    override fun isRecordingActiveOrLocked(recordingId: String): Boolean =
        WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)

    override fun listScheduledRecordingIds(): Set<String> {
        val prefix = "$scopedLabelPrefix."
        val recoveryLabel = logonRecoveryTaskName()
        val suffix = ".plist"
        val ids = LinkedHashSet<String>()
        val dir = launchAgentsDir
        if (dir.isDirectory) {
            for (file in dir.listFiles().orEmpty()) {
                if (!file.isFile) continue
                val name = file.name
                if (name.equals("$RECOVERY_LABEL$suffix", ignoreCase = true) ||
                    name.equals("$recoveryLabel$suffix", ignoreCase = true)
                ) continue
                if (!name.startsWith(prefix) || !name.endsWith(suffix)) continue
                val candidateId = name.removePrefix(prefix).removeSuffix(suffix)
                if (!candidateId.startsWith("Test_", ignoreCase = true) &&
                    WindowsTaskScheduler.isValidRecordingId(candidateId)
                ) {
                    ids.add(candidateId)
                }
            }
        }
        // Also inspect loaded launchd jobs so completed recordings whose .plist was deleted during
        // self-cleanup (without synchronous self-bootout) are discovered and booted out by cleanup.
        ids.addAll(loadedRecordingIds())
        return ids
    }

    private fun loadedRecordingIds(): Set<String> {
        val prefix = "$scopedLabelPrefix."
        val recoveryLabel = logonRecoveryTaskName()
        val ids = LinkedHashSet<String>()
        val loadedOutput = runCatching { runLaunchctl("launchctl", "list").getOrNull() }.getOrNull()
        if (!loadedOutput.isNullOrBlank()) {
            for (rawLine in loadedOutput.lineSequence()) {
                val label = rawLine.trim().split(WHITESPACE_RE).lastOrNull()?.trim().orEmpty()
                if (label.isEmpty() ||
                    label.equals(RECOVERY_LABEL, ignoreCase = true) ||
                    label.equals(recoveryLabel, ignoreCase = true)
                ) continue
                if (!label.startsWith(prefix)) continue
                val candidateId = label.removePrefix(prefix)
                if (!candidateId.startsWith("Test_", ignoreCase = true) &&
                    WindowsTaskScheduler.isValidRecordingId(candidateId)
                ) {
                    ids.add(candidateId)
                }
            }
        }
        return ids
    }

    private fun spawnDetachedSelfBootout(domain: String, label: String) {
        val target = "$domain/$label"
        runCatching {
            val pb = ProcessBuilder(
                "/usr/bin/nohup",
                "/bin/sh",
                "-c",
                "sleep 2; /bin/launchctl bootout \"\$1\" >/dev/null 2>&1",
                "dialbird-launchd-bootout",
                target,
            )
            pb.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.redirectError(ProcessBuilder.Redirect.DISCARD)
            pb.start()
        }
    }

    private fun runLaunchctl(vararg cmd: String): Result<String> {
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
        toolLabel = "launchctl",
        timeoutSeconds = timeoutSeconds,
        maxOutputBytes = maxOutputBytes,
        charset = StandardCharsets.UTF_8,
    )

    companion object {
        const val LABEL_PREFIX = "com.dialbird.dvr"
        const val RECOVERY_LABEL = "com.dialbird.dvr.recovery"
        private const val DEFAULT_GUI_UID = "501"

        private val VALID_PREFIX_RE = Regex("^[A-Za-z0-9_-]{1,32}$")
        private val VALID_LABEL_RE = Regex("^[A-Za-z0-9._-]{1,128}$")
        private val DIGITS_RE = Regex("^\\d+$")
        private val WHITESPACE_RE = Regex("\\s+")

        private val cachedUserGuiDomain: String by lazy {
            val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            if ("win" in osName) return@lazy "gui/$DEFAULT_GUI_UID"
            val uid = runCatching {
                DesktopSchedulerProcessRunner.run(
                    cmd = listOf("id", "-u"),
                    toolLabel = "id",
                    timeoutSeconds = 5L,
                ).getOrNull()?.trim()
            }.getOrNull()
            if (uid != null && DIGITS_RE.matches(uid)) "gui/$uid" else "gui/$DEFAULT_GUI_UID"
        }

        internal fun resolveUserGuiDomain(): String = cachedUserGuiDomain

        fun resolveDefaultLaunchAgentsDir(
            homeDir: File = File(System.getProperty("user.home")),
        ): File = File(homeDir, "Library/LaunchAgents")

        internal fun validateLabel(label: String) {
            require(VALID_LABEL_RE.matches(label) && !label.contains("..") && !label.startsWith("-")) {
                "Invalid launchd label: $label"
            }
        }

        private fun validatePlistArg(arg: String): String {
            require(arg.none { it == '\r' || it == '\n' || it == '\u0000' }) {
                "Plist ProgramArgument must not contain control/newline characters"
            }
            return arg
        }

        internal fun xmlEscape(text: String): String = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
