package com.dialbird.app.windows.agent

import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Starts the headless `dialbird-dvr-agent` directly (no OS scheduler round-trip):
 * - `--record <id>` when the OS scheduler refuses to run a due task (reconcile and manual "Record now"),
 * - `--daemon` for unpackaged/portable installs, which have no MSIX StartupTask to launch the LAN DVR
 *   Companion server, mDNS advertiser and the due-recording / Auto-DVR loop.
 *
 * Only native agent launchers are used (no JVM/classpath fallback): dev runs keep using Task Scheduler.
 */
object DesktopDvrAgentLauncher {
    const val DAEMON_PID_FILE_NAME = "daemon-instance.pid"

    fun daemonStateDir(paths: WindowsPlatformPaths): File = File(paths.dvrLogsDir, "daemon")

    fun daemonPidFile(paths: WindowsPlatformPaths): File = File(daemonStateDir(paths), DAEMON_PID_FILE_NAME)

    fun resolveNativeAgentCommand(
        paths: WindowsPlatformPaths,
        scheduler: DesktopDvrScheduler,
    ): Pair<String, List<String>>? = runCatching {
        val target = when (scheduler) {
            is WindowsTaskScheduler, is LinuxSystemdScheduler, is MacOsLaunchdScheduler -> scheduler
            else -> DesktopDvrSchedulers.forCurrentOs(paths)
        }
        when (target) {
            is WindowsTaskScheduler -> target.resolveAgentCommand(allowJvmFallback = false)
                .let { it.command to it.baseArguments }
            is LinuxSystemdScheduler -> target.resolveAgentCommand(allowJvmFallback = false)
                .let { it.command to it.baseArguments }
            is MacOsLaunchdScheduler -> target.resolveAgentCommand(allowJvmFallback = false)
                .let { it.command to it.baseArguments }
            else -> null
        }
    }.getOrNull()

    /** Launches `--record <recordingId>` out of process. True when the agent started (or already holds the lock). */
    fun launchRecording(
        paths: WindowsPlatformPaths,
        scheduler: DesktopDvrScheduler,
        recordingId: String,
        commandResolver: () -> Pair<String, List<String>>? = { resolveNativeAgentCommand(paths, scheduler) },
    ): Boolean {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return false
        if (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) return true
        val (command, baseArgs) = commandResolver() ?: return false
        val cmd = ArrayList<String>(baseArgs.size + 3).apply {
            add(command)
            addAll(baseArgs)
            add("--record")
            add(recordingId)
        }
        return startDetached(cmd, File(paths.dvrLogsDir, "agent-fallback-$recordingId.log"), paths)
    }

    /** Contents of the daemon PID file: the PID and, since 3.4.3, the process start time as an ownership token. */
    internal data class DaemonPidRecord(val pid: Long, val startEpochMs: Long?)

    internal fun readDaemonPid(paths: WindowsPlatformPaths): DaemonPidRecord? = runCatching {
        val lines = daemonPidFile(paths).readText(Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() }
        val pid = lines.firstOrNull()?.toLongOrNull()?.takeIf { it > 0L } ?: return@runCatching null
        DaemonPidRecord(pid, lines.getOrNull(1)?.toLongOrNull())
    }.getOrNull()

    /**
     * True when the daemon that last took the single-instance lock is still alive. The daemon writes its PID
     * only after acquiring that lock, so this check never touches the lock itself (no probe race with a
     * starting daemon).
     */
    fun isDaemonAlive(paths: WindowsPlatformPaths): Boolean {
        val record = readDaemonPid(paths) ?: return false
        val self = ProcessHandle.current()
        if (record.pid == self.pid()) {
            // Only the GUI calls this, so its own PID in the file normally means the OS reused a crashed or
            // previous-boot daemon's PID: trust it only when the start-time token proves it is this very process.
            return isSameStart(self.info(), record.startEpochMs)
        }
        val handle = ProcessHandle.of(record.pid).orElse(null) ?: return false
        if (!handle.isAlive) return false
        return isDaemonProcess(handle.info(), record.startEpochMs)
    }

    /**
     * Guards against PID reuse after a crash left a stale PID file behind (which would make the GUI never restart
     * the daemon). The recorded start time is the ownership token: a different start time is a different process,
     * whatever its image. The image must also be the agent: the native `dialbird-dvr-agent` launcher, or (dev runs)
     * a `java` whose visible arguments name the agent main class / `--daemon`. A bare `java` whose arguments the OS
     * does not expose (Windows) is accepted only with a matching start-time token, never on the name alone, so the
     * GUI's own JVM or any other Java program that inherited the PID does not count.
     */
    internal fun isSameStart(info: ProcessHandle.Info, recordedStartEpochMs: Long?): Boolean {
        val actualStartMs = info.startInstant().map { it.toEpochMilli() }.orElse(null) ?: return false
        return recordedStartEpochMs != null && kotlin.math.abs(actualStartMs - recordedStartEpochMs) <= START_TIME_TOLERANCE_MS
    }

    internal fun isDaemonProcess(info: ProcessHandle.Info, recordedStartEpochMs: Long?): Boolean {
        val actualStartMs = info.startInstant().map { it.toEpochMilli() }.orElse(null)
        val startMatches = when {
            recordedStartEpochMs == null || actualStartMs == null -> null
            else -> kotlin.math.abs(actualStartMs - recordedStartEpochMs) <= START_TIME_TOLERANCE_MS
        }
        if (startMatches == false) return false
        val command = info.command().orElse("")
        val image = command.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
        if (image.isEmpty()) {
            // Command hidden (other user/elevated): only the ownership token can vouch for it.
            return startMatches == true
        }
        if (image == AGENT_IMAGE_NAME || image == "$AGENT_IMAGE_NAME.exe") return true
        // Linux packages without a sibling agent launch the desktop binary in agent mode.
        // Require both PID ownership and the actual CLI mode so a GUI or recording worker
        // cannot suppress daemon startup.
        if (LinuxSystemdScheduler.DESKTOP_LAUNCHER_NAMES.any { it.equals(image, ignoreCase = true) }) {
            if (startMatches != true) return false
            val args = info.arguments().orElse(null) ?: return false
            if (args.firstOrNull() != "--dvr-agent") return false
            return DvrAgentRunner.parseCliArgs(args.copyOfRange(1, args.size))?.mode ==
                DvrAgentRunner.AgentCliMode.DAEMON
        }
        if (image in JAVA_IMAGE_NAMES) {
            val args = info.arguments().orElse(null)?.takeIf { it.isNotEmpty() }
                ?: return startMatches == true
            return args.any { arg ->
                arg == "--daemon" || AGENT_MAIN_CLASS in arg || arg.endsWith(DesktopSchedulerProcessRunner.JVM_AGENT_ARGS_FILE_NAME)
            }
        }
        return false
    }

    enum class DaemonStartResult {
        /** DVR module off: the daemon must not run (it would exit immediately anyway). */
        DISABLED,
        ALREADY_RUNNING,
        STARTED,
        /** No native agent launcher (Gradle/IDE dev run): OS scheduler tasks still run recordings, no daemon. */
        UNAVAILABLE,
        FAILED,
    }

    /** Spawns `--daemon` unless one is already running; the daemon's own instance lock rejects duplicates. */
    fun ensureDaemonRunning(
        paths: WindowsPlatformPaths,
        scheduler: DesktopDvrScheduler,
        commandResolver: () -> Pair<String, List<String>>? = { resolveNativeAgentCommand(paths, scheduler) },
        starter: (List<String>) -> Boolean = { cmd -> startDetached(cmd, File(paths.dvrLogsDir, "agent-daemon-launch.log"), paths) },
    ): Boolean = startDaemonIfNeeded(paths, dvrEnabled = true, commandResolver, starter).let {
        it == DaemonStartResult.ALREADY_RUNNING || it == DaemonStartResult.STARTED
    }

    /**
     * One start path for every install flavour, used by the GUI at launch and when DVR is re-enabled:
     * - MSIX: the StartupTask only runs at logon (and can be disabled in Settings > Startup apps), so after install,
     *   a daemon crash or a DVR off/on toggle nothing serves the LAN companion until the next logon. The GUI starts
     *   the packaged agent through its app-execution alias, which keeps the package identity;
     * - unpackaged/portable: there is no StartupTask at all, the sibling `dialbird-dvr-agent` is started;
     * - dev (no native launcher): [DaemonStartResult.UNAVAILABLE], nothing is spawned (no JVM fallback).
     */
    fun startDaemonIfNeeded(
        paths: WindowsPlatformPaths,
        dvrEnabled: Boolean,
        commandResolver: () -> Pair<String, List<String>>?,
        starter: (List<String>) -> Boolean = { cmd -> startDetached(cmd, File(paths.dvrLogsDir, "agent-daemon-launch.log"), paths) },
    ): DaemonStartResult {
        if (!dvrEnabled) return DaemonStartResult.DISABLED
        if (isDaemonAlive(paths)) return DaemonStartResult.ALREADY_RUNNING
        val (command, baseArgs) = commandResolver() ?: return DaemonStartResult.UNAVAILABLE
        return if (starter(listOf(command) + baseArgs + "--daemon")) DaemonStartResult.STARTED else DaemonStartResult.FAILED
    }

    internal fun writeDaemonPid(paths: WindowsPlatformPaths) {
        runCatching {
            val dir = daemonStateDir(paths).apply { mkdirs() }
            val self = ProcessHandle.current()
            val startMs = self.info().startInstant().map { it.toEpochMilli() }.orElse(null)
            val content = buildString {
                append(self.pid())
                if (startMs != null) append('\n').append(startMs)
            }
            DesktopSchedulerProcessRunner.writeBytesAtomic(
                dir,
                daemonPidFile(paths),
                "daemon-pid",
                content.toByteArray(Charsets.UTF_8),
            )
        }
    }

    internal fun clearDaemonPid(paths: WindowsPlatformPaths) {
        val file = daemonPidFile(paths)
        val recorded = readDaemonPid(paths)?.pid
        if (recorded == null || recorded == ProcessHandle.current().pid()) {
            runCatching { file.delete() }
        }
    }

    private const val AGENT_IMAGE_NAME = "dialbird-dvr-agent"
    private const val AGENT_MAIN_CLASS = "com.dialbird.app.windows.agent.DvrAgentMainKt"
    private val JAVA_IMAGE_NAMES = setOf("java", "java.exe", "javaw", "javaw.exe")

    /** `startInstant` is derived from OS process times; allow for rounding between two reads. */
    private const val START_TIME_TOLERANCE_MS = 2_000L

    /**
     * The child's stdout/stderr land in [logFile] so a launch that fails before the agent installs its own (rotating,
     * redacted) log stays diagnosable. Everything the agent writes to stderr afterwards is redacted by its stderr tee,
     * but the file would still grow for the daemon's whole lifetime, launch after launch: it is rolled to `<name>.1`
     * once it exceeds [LAUNCH_LOG_LIMIT_BYTES].
     */
    internal fun rollLaunchLogIfLarge(logFile: File, limitBytes: Long = LAUNCH_LOG_LIMIT_BYTES) {
        runCatching {
            if (!logFile.isFile || logFile.length() <= limitBytes) return
            val previous = File(logFile.parentFile, "${logFile.name}.1")
            java.nio.file.Files.move(logFile.toPath(), previous.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    internal const val LAUNCH_LOG_LIMIT_BYTES = 256L * 1024L

    internal fun sanitizeChildEnvironment(
        env: MutableMap<String, String>,
        paths: WindowsPlatformPaths,
        isLinux: Boolean = com.sun.jna.Platform.isLinux(),
    ) {
        // LNX-02: jpackage sets _JPACKAGE_LAUNCHER in the parent GUI process; inheriting it alongside
        // the parent app's /lib/app entry on LD_LIBRARY_PATH causes sibling native launchers to pass
        // application options (like --data-dir) straight to the JVM and abort before main().
        env.remove("_JPACKAGE_LAUNCHER")
        if (paths.asDesktopPaths().usesPackagedMediaDefaults) {
            env.remove(DesktopPlatformPaths.ENV_DATA_DIR)
        } else {
            env[DesktopPlatformPaths.ENV_DATA_DIR] = paths.rootDir.absolutePath
        }
        if (isLinux) {
            val rawLd = env["LD_LIBRARY_PATH"]
            if (!rawLd.isNullOrBlank()) {
                val filtered = rawLd.split(':')
                    .filter { seg -> seg.isNotBlank() && !seg.trimEnd('/').endsWith("/lib/app") }
                    .joinToString(":")
                if (filtered.isEmpty()) env.remove("LD_LIBRARY_PATH") else env["LD_LIBRARY_PATH"] = filtered
            }
        }
    }

    private fun startDetached(cmd: List<String>, logFile: File, paths: WindowsPlatformPaths): Boolean = runCatching {
        paths.ensureDirectories()
        rollLaunchLogIfLarge(logFile)
        val pb = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        sanitizeChildEnvironment(pb.environment(), paths)
        val proc = pb.start()
        runCatching { proc.outputStream.close() }
        val exitedEarly = proc.waitFor(50L, TimeUnit.MILLISECONDS)
        !exitedEarly || proc.exitValue() == 0
    }.onFailure { err ->
        System.err.println("Dialbird DVR agent launch failed (${cmd.lastOrNull()}): ${err.javaClass.simpleName}")
    }.getOrDefault(false)
}
