package com.dialbird.app.windows.agent

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopDiagnosticsLogging
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

@Serializable
private data class AgentProbeResult(
    val ok: Boolean,
    val app: String,
    val version: String = DvrAgentRunner.AGENT_VERSION,
    val packaged: Boolean,
    val packageFullName: String? = null,
    val packageFamilyName: String? = null,
    val rootDir: String,
    val databasePath: String,
    val error: String? = null,
)

/**
 * Headless Windows background DVR & LAN Companion entry point (`dialbird-dvr-agent.exe`).
 *
 * Modes:
 * - `--probe`: Fast health probe outputting JSON (including `version` = [DialbirdBuildConstants.VERSION_NAME]) and exiting 0.
 * - `--version`: Prints agent version ([DialbirdBuildConstants.VERSION_NAME]) and exits 0.
 * - `--record <recordingId>`: Captures scheduled DVR recording directly into shared Room KMP WAL
 *   database + local/SMB NAS without spawning any GUI/AWT window.
 * - `--recover`: Recovers orphaned active captures and reschedules due recordings on Windows logon.
 * - `--daemon`: Runs background due-recording monitor + [LanDvrCompanionServer] TLS/mTLS server, and evaluates
 *   Auto-DVR rules every few hours so new airings keep getting scheduled while the GUI is closed.
 */
fun main(args: Array<String>) {
    val exitCode = DvrAgentRunner.runCli(args, installDiagnosticsLogging = true)
    if (exitCode != 0) {
        exitProcess(exitCode)
    }
}

object DvrAgentRunner {
    const val AGENT_VERSION = DialbirdBuildConstants.VERSION_NAME
    private const val STOP_GRACE_MS = 5_000L
    private const val FINALIZE_GRACE_MS = 2_000L
    // Companion.close can also wait two seconds for each of its two worker pools.
    private const val HOOK_WAIT_MS = STOP_GRACE_MS + FINALIZE_GRACE_MS + 4_000L + 1_000L
    private const val DAEMON_EXIT_FINALIZE_WAIT_MS = 15_000L
    private val probeJson = Json {
        prettyPrint = false
        encodeDefaults = true
    }

    internal enum class AgentCliMode {
        PROBE,
        VERSION,
        RECORD,
        RECOVER,
        DAEMON,
    }

    internal data class ParsedAgentCli(
        val mode: AgentCliMode,
        val dataDir: File?,
        val recordId: String?,
        val port: Int,
        val allowLoopback: Boolean,
        val noToasts: Boolean,
    )

    internal fun parseCliArgs(args: Array<String>): ParsedAgentCli? {
        var mode: AgentCliMode? = null
        var dataDir: File? = null
        var recordId: String? = null
        var port = LanDvrCompanionServer.DEFAULT_PORT
        var allowLoopback = java.lang.Boolean.getBoolean("dialbird.dvr.allowLoopback")
        var noToasts = false

        fun setMode(next: AgentCliMode): Boolean {
            if (mode != null && mode != next) return false
            mode = next
            return true
        }

        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--probe" -> if (!setMode(AgentCliMode.PROBE)) return null
                "--version" -> if (!setMode(AgentCliMode.VERSION)) return null
                "--recover" -> if (!setMode(AgentCliMode.RECOVER)) return null
                "--daemon" -> if (!setMode(AgentCliMode.DAEMON)) return null
                "--record" -> {
                    if (!setMode(AgentCliMode.RECORD)) return null
                    if (i + 1 >= args.size) return null
                    recordId = args[++i].trim()
                }
                "--data-dir" -> {
                    if (i + 1 >= args.size) return null
                    val raw = args[++i].trim()
                    if (!DesktopPlatformPaths.isValidCliDataDirArg(raw)) return null
                    dataDir = File(raw)
                }
                "--data-dir-b64" -> {
                    if (i + 1 >= args.size) return null
                    val decoded = DesktopPlatformPaths.decodeDataDirArgBase64(args[++i]) ?: return null
                    dataDir = File(decoded)
                }
                "--port" -> {
                    if (i + 1 >= args.size) return null
                    val parsedPort = args[++i].toIntOrNull() ?: return null
                    if (parsedPort !in 1..65535) return null
                    port = parsedPort
                }
                "--allow-loopback" -> allowLoopback = true
                "--no-toasts" -> noToasts = true
                else -> return null
            }
            i++
        }

        val resolvedMode = mode ?: AgentCliMode.DAEMON
        if (resolvedMode == AgentCliMode.RECORD) {
            val id = recordId
            if (id.isNullOrEmpty() || !WindowsTaskScheduler.isValidRecordingId(id)) {
                return null
            }
        }
        return ParsedAgentCli(
            mode = resolvedMode,
            dataDir = dataDir,
            recordId = recordId,
            port = port,
            allowLoopback = allowLoopback,
            noToasts = noToasts,
        )
    }

    fun runCli(
        args: Array<String>,
        defaultDataDir: File? = null,
        daemonStarter: ((WindowsPlatformPaths, Int, Boolean, Boolean) -> Unit)? = null,
        installDiagnosticsLogging: Boolean = false,
        /** Registers the vault's configured secrets for redaction/credential guards (production `main` does). */
        registerConfiguredSecrets: Boolean = installDiagnosticsLogging,
        /** Opens the shared credential vault (OS-keyed in production; tests substitute a local-key-file vault). */
        vaultStoreFactory: (DesktopPlatformPaths) -> DesktopCredentialStore = { DesktopCredentialStore(it) },
        configuredSecretsRegistration: (DesktopPlatformPaths, WindowsPlatformPaths) -> Unit = { desktop, win ->
            AgentConfiguredSecretsRegistrar.forDesktopVault(desktop, WindowsPreferencesStore(win), vaultStoreFactory(desktop)).register()
        },
    ): Int {
        val parsed = parseCliArgs(args) ?: run {
            if (args.contains("--probe")) {
                val payload = AgentProbeResult(
                    ok = false,
                    app = "dialbird-dvr-agent",
                    version = AGENT_VERSION,
                    packaged = false,
                    packageFullName = null,
                    packageFamilyName = null,
                    rootDir = "",
                    databasePath = "",
                    error = "Invalid CLI arguments (for non-ASCII paths use --data-dir-b64 or DIALBIRD_DATA_DIR)",
                )
                println(probeJson.encodeToString(AgentProbeResult.serializer(), payload))
            } else {
                System.err.println("Usage: dialbird-dvr-agent [--probe | --version | --record <id> | --recover | --daemon] [--data-dir <path> | --data-dir-b64 <b64>] [--port <port>]")
            }
            return 2
        }
        if (parsed.mode == AgentCliMode.VERSION) {
            println("dialbird-dvr-agent $AGENT_VERSION")
            return 0
        }

        val detectedDesktop = DesktopPlatformPaths.detect(parsed.dataDir ?: defaultDataDir)
        val detectedPaths = WindowsPlatformPaths.fromDesktopPaths(detectedDesktop)
        if (parsed.mode == AgentCliMode.DAEMON && daemonStarter == null) {
            if (!detectedPaths.prefsFile.isFile ||
                !ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(WindowsPreferencesStore(detectedPaths))
            ) {
                System.err.println("DVR module is not explicitly enabled in preferences; DVR agent daemon exiting without starting.")
                return 0
            }
        }
        val dirErr = runCatching {
            detectedDesktop.ensureDirectories()
        }.exceptionOrNull()
        if (dirErr != null) {
            val msg = dirErr.message ?: dirErr.javaClass.simpleName
            if (parsed.mode == AgentCliMode.PROBE) {
                val payload = AgentProbeResult(
                    ok = false,
                    app = "dialbird-dvr-agent",
                    version = AGENT_VERSION,
                    packaged = detectedPaths.isPackaged,
                    packageFullName = detectedPaths.packageFullName,
                    packageFamilyName = detectedPaths.packageFamilyName,
                    rootDir = detectedPaths.rootDir.absolutePath,
                    databasePath = detectedPaths.databaseFile.absolutePath,
                    error = msg,
                )
                println(probeJson.encodeToString(AgentProbeResult.serializer(), payload))
            } else {
                System.err.println("dialbird-dvr-agent: unusable data directory: $msg")
            }
            return 1
        }
        val desktopPaths = detectedDesktop
        val paths = detectedPaths

        // A duplicate `--daemon` is routine (at logon the MSIX StartupTask races the GUI's own launch, and the PID file
        // only appears once the winner holds the lock). It must exit before it opens a second FileHandler on the live
        // daemon's log family (JUL would fork a `.log.1` family) or decrypts the vault, so the instance lock comes first.
        var daemonPaths: DaemonPaths? = null
        var daemonLock: Closeable? = null
        if (parsed.mode == AgentCliMode.DAEMON && daemonStarter == null) {
            val resolved = resolveDaemonPaths(paths)
            daemonLock = tryAcquireDaemonInstanceLock(resolved.windows) ?: run {
                System.err.println(
                    "Another Dialbird DVR agent daemon is already running for ${resolved.windows.rootDir.absolutePath}; exiting.",
                )
                return 0
            }
            daemonPaths = resolved
        }
        var lockHandedOff = false
        try {
            // The probe stays a fast, side-effect-free health check (no log files, no vault access).
            if (parsed.mode != AgentCliMode.PROBE) {
                if (installDiagnosticsLogging) {
                    // The jpackage agent launcher has no console: persist stderr, SLF4J/JUL output and crashes.
                    installAgentLogging(paths, parsed.mode)
                }
                if (registerConfiguredSecrets) {
                    // Before any mode runs and can log a provider URL: the redactor must know the configured secrets.
                    configuredSecretsRegistration(desktopPaths, paths)
                }
            }
            if (daemonPaths != null && daemonLock != null) {
                lockHandedOff = true
                runDaemon(daemonPaths, daemonLock, parsed.port, parsed.allowLoopback, !parsed.noToasts, vaultStoreFactory)
                return 0
            }
        } finally {
            if (!lockHandedOff) runCatching { daemonLock?.close() }
        }

        return when (parsed.mode) {
            AgentCliMode.PROBE -> {
                val payload = AgentProbeResult(
                    ok = true,
                    app = "dialbird-dvr-agent",
                    version = AGENT_VERSION,
                    packaged = paths.isPackaged,
                    packageFullName = paths.packageFullName,
                    packageFamilyName = paths.packageFamilyName,
                    rootDir = paths.rootDir.absolutePath,
                    databasePath = paths.databaseFile.absolutePath,
                )
                println(probeJson.encodeToString(AgentProbeResult.serializer(), payload))
                0
            }
            AgentCliMode.RECORD -> {
                val prefs = WindowsPreferencesStore(paths)
                if (!ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(prefs)) {
                    System.err.println("DVR module is not explicitly enabled; skipping --record.")
                    return 0
                }
                val recId = parsed.recordId.orEmpty()
                val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = parsed.allowLoopback)
                val finalizationLatch = CountDownLatch(1)
                WindowsDvrExecutor.registerRecordFinalizationLatch(finalizationLatch)
                val res = try {
                    runBlocking { executor.executeRecording(recId, showToast = !parsed.noToasts, awaitToast = true) }
                } finally {
                    finalizationLatch.countDown()
                    WindowsDvrExecutor.clearRecordFinalizationLatch(finalizationLatch)
                }
                if (!res.success) {
                    System.err.println("DVR recording $recId did not succeed (${res.finalStatus}): ${res.detail}")
                }
                if (res.success) 0 else 1
            }
            AgentCliMode.RECOVER -> {
                val prefs = WindowsPreferencesStore(paths)
                if (!ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(prefs)) {
                    System.err.println("DVR module is not explicitly enabled; skipping --recover.")
                    return 0
                }
                val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = parsed.allowLoopback)
                val finalizationLatch = CountDownLatch(1)
                WindowsDvrExecutor.registerRecordFinalizationLatch(finalizationLatch)
                try {
                    runBlocking { executor.recoverInterruptedAndReschedule(showToast = !parsed.noToasts) }
                } finally {
                    finalizationLatch.countDown()
                    WindowsDvrExecutor.clearRecordFinalizationLatch(finalizationLatch)
                }
                0
            }
            AgentCliMode.DAEMON -> {
                // Production (no starter) already ran the daemon above, under the instance lock it took first.
                daemonStarter?.invoke(paths, parsed.port, parsed.allowLoopback, !parsed.noToasts)
                0
            }
            AgentCliMode.VERSION -> error("Handled above")
        }
    }

    /**
     * One log family per process role: the long-lived daemon writes `dvr-agent-daemon-<g>.log`, each worker
     * `dvr-agent-worker-<mode>-<g>.log` with a smaller bounded rotation. A worker spawned while the daemon runs
     * therefore never contends with the daemon's open FileHandler (JUL would otherwise fork `.log.1` copies).
     */
    internal fun agentLogBaseName(mode: AgentCliMode): String = when (mode) {
        AgentCliMode.DAEMON -> DesktopDiagnosticsLogging.AGENT_DAEMON_LOG_BASE_NAME
        else -> DesktopDiagnosticsLogging.agentWorkerLogBaseName(mode.name)
    }

    private fun installAgentLogging(paths: WindowsPlatformPaths, mode: AgentCliMode) {
        if (mode == AgentCliMode.DAEMON) {
            DesktopDiagnosticsLogging.install(paths.logsDir, agentLogBaseName(mode))
        } else {
            DesktopDiagnosticsLogging.install(
                logsDir = paths.logsDir,
                baseName = agentLogBaseName(mode),
                limitBytes = DesktopDiagnosticsLogging.WORKER_LIMIT_BYTES,
                fileCount = DesktopDiagnosticsLogging.WORKER_FILE_COUNT,
            )
        }
    }

    internal interface DaemonCompanionHandle : Closeable {
        val fingerprint: String
        val compactFingerprint: String
            get() = fingerprint
        fun start(): Int

        /** False once the server must be restarted to serve the stored TLS identity. */
        fun isIdentityCurrent(): Boolean = true
    }

    internal interface DaemonMdnsHandle : Closeable {
        fun start()
    }

    internal data class StartedDaemonHandles(
        val boundPort: Int,
        val companion: DaemonCompanionHandle?,
        val mdns: DaemonMdnsHandle?,
        val recoverJob: Job = Job().apply { complete() },
        val companionRetryJob: Job? = null,
    )

    internal fun startDaemonSession(
        scope: CoroutineScope,
        companionFactory: () -> DaemonCompanionHandle,
        mdnsFactory: (boundPort: Int, fingerprint: String) -> DaemonMdnsHandle,
        recoverAction: suspend () -> Unit,
        retryBackoffMs: LongArray = longArrayOf(5_000L, 10_000L, 20_000L, 60_000L),
        identityCheckMs: Long = 5_000L,
    ): StartedDaemonHandles {
        fun tryBindOnce(): Pair<Int, DaemonCompanionHandle>? {
            val candidate = runCatching { companionFactory() }.getOrNull() ?: return null
            val port = try {
                candidate.start()
            } catch (t: Throwable) {
                runCatching { candidate.close() }
                System.err.println("LanDvrCompanionServer bind failed (will retry in background): ${t.message}")
                return null
            }
            if (port !in 1..65535) {
                runCatching { candidate.close() }
                System.err.println("LanDvrCompanionServer bound invalid port $port (will retry in background)")
                return null
            }
            return port to candidate
        }

        val publishLock = Any()
        var closed = false
        var activeCompanion: DaemonCompanionHandle? = null
        var activeMdns: DaemonMdnsHandle? = null

        fun publish(boundPort: Int, companion: DaemonCompanionHandle) {
            synchronized(publishLock) {
                if (closed) {
                    runCatching { companion.close() }
                } else {
                    activeCompanion = companion
                    val mdns = mdnsFactory(boundPort, companion.compactFingerprint)
                    activeMdns = mdns
                    runCatching { mdns.start() }.onFailure { err ->
                        System.err.println("mDNS companion advertiser failed to start on port $boundPort: ${err.message}")
                    }
                }
            }
        }

        fun unpublishMdns() {
            val mdns = synchronized(publishLock) { activeMdns.also { activeMdns = null } }
            runCatching { mdns?.close() }
        }

        fun unpublishCompanion() {
            val companion = synchronized(publishLock) { activeCompanion.also { activeCompanion = null } }
            runCatching { companion?.close() }
        }

        val initial = tryBindOnce()
        if (initial != null) publish(initial.first, initial.second)

        // H07: Always launch local recording recovery independently when Companion bind fails
        // so a busy Companion port never disables local DVR recovery, EPG refresh, or Auto-DVR evaluation.
        val recoverJob = scope.launch {
            runSuspendCatching { recoverAction() }.onFailure { err ->
                System.err.println("Supervised DVR recovery failed: ${err.message}")
            }
        }

        val superviseJob = scope.launch {
            var bound = initial != null
            while (isActive) {
                var attempt = 0
                while (!bound) {
                    delay(retryBackoffMs[minOf(attempt, retryBackoffMs.lastIndex)])
                    attempt++
                    val (boundPort, companion) = tryBindOnce() ?: continue
                    publish(boundPort, companion)
                    bound = true
                }
                while (synchronized(publishLock) { activeCompanion }?.isIdentityCurrent() != false) {
                    delay(identityCheckMs)
                }
                System.err.println("LAN DVR pairing was reset with a new TLS identity; restarting the companion server")
                unpublishMdns()
                unpublishCompanion()
                val restarted = tryBindOnce()
                if (restarted != null) publish(restarted.first, restarted.second)
                bound = restarted != null
            }
        }
        val companionHandle = object : DaemonCompanionHandle {
            override val fingerprint: String get() = synchronized(publishLock) { activeCompanion }?.fingerprint.orEmpty()
            override val compactFingerprint: String
                get() = synchronized(publishLock) { activeCompanion }?.compactFingerprint.orEmpty()
            override fun start(): Int = -1
            override fun close() {
                superviseJob.cancel()
                synchronized(publishLock) { closed = true }
                unpublishCompanion()
            }
        }
        val mdnsHandle = object : DaemonMdnsHandle {
            override fun start() = Unit
            override fun close() {
                superviseJob.cancel()
                synchronized(publishLock) { closed = true }
                unpublishMdns()
            }
        }
        return StartedDaemonHandles(
            boundPort = initial?.first ?: -1,
            companion = companionHandle,
            mdns = mdnsHandle,
            recoverJob = recoverJob,
            companionRetryJob = superviseJob,
        )
    }

    private val activeDaemonLockKeys = ConcurrentHashMap.newKeySet<String>()
    private val daemonLockMutex = Any()

    internal fun tryAcquireDaemonInstanceLock(paths: WindowsPlatformPaths): Closeable? {
        val lockDir = File(paths.dvrLogsDir, "daemon").apply { mkdirs() }
        val lockFile = File(lockDir, "daemon-instance.lock")
        val key = runCatching { lockFile.canonicalPath }.getOrNull() ?: return null
        synchronized(daemonLockMutex) {
            if (!activeDaemonLockKeys.add(key)) {
                return null
            }
            var channel: FileChannel? = null
            return try {
                channel = FileChannel.open(
                    lockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock == null) {
                    runCatching { channel.close() }
                    activeDaemonLockKeys.remove(key)
                    null
                } else {
                    val openedChannel = channel
                    Closeable {
                        try {
                            runCatching { lock.release() }
                            runCatching { openedChannel.close() }
                        } finally {
                            activeDaemonLockKeys.remove(key)
                        }
                    }
                }
            } catch (_: Throwable) {
                runCatching { channel?.close() }
                activeDaemonLockKeys.remove(key)
                null
            }
        }
    }

    internal class DaemonPaths(val desktop: DesktopPlatformPaths, val windows: WindowsPlatformPaths)

    internal fun resolveDaemonPaths(paths: WindowsPlatformPaths): DaemonPaths {
        return DaemonPaths(paths.asDesktopPaths().ensureDirectories(), paths)
    }

    /** Runs the daemon under [daemonLock] (taken by [runCli] before logging), which it releases on every exit path. */
    private fun runDaemon(
        daemonPaths: DaemonPaths,
        daemonLock: Closeable,
        companionPort: Int,
        allowLoopback: Boolean,
        showToasts: Boolean,
        vaultStoreFactory: (DesktopPlatformPaths) -> DesktopCredentialStore,
    ) {
        val desktopPaths = daemonPaths.desktop
        val effectivePaths = daemonPaths.windows
        val prefs = WindowsPreferencesStore(effectivePaths)
        if (!ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(prefs)) {
            System.err.println("DVR module is not explicitly enabled in preferences; DVR agent daemon will not bind LAN Companion or mDNS ports.")
            runCatching { daemonLock.close() }
            return
        }

        // Lets the GUI tell a live daemon apart without probing (and racing) the instance lock (D-21).
        DesktopDvrAgentLauncher.writeDaemonPid(effectivePaths)

        val executor = WindowsDvrExecutor(paths = effectivePaths, allowLoopbackStreams = allowLoopback)
        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            System.err.println("DvrAgent daemon coroutine error: ${throwable.message}")
        }
        val daemonJob = SupervisorJob()
        val scope = CoroutineScope(daemonJob + Dispatchers.IO + exceptionHandler)
        val daemonDb = DialbirdDatabase.buildJvmDatabase(
            dbFile = effectivePaths.databaseFile,
            cacheSizeKb = DialbirdDatabase.DVR_AGENT_CACHE_SIZE_KB,
            mmapSizeBytes = DialbirdDatabase.DVR_AGENT_MMAP_SIZE_BYTES,
        )
        val pendingRecovery = File(DesktopDvrAgentLauncher.daemonStateDir(effectivePaths), "recovery.pending")

        val handles = try {
            startDaemonSession(
                scope = scope,
                companionFactory = {
                    val server = LanDvrCompanionServer(
                        paths = effectivePaths,
                        requestedPort = companionPort,
                        allowLoopback = allowLoopback,
                        dbOverride = daemonDb,
                    )
                    object : DaemonCompanionHandle {
                        override val fingerprint: String get() = server.fingerprint
                        override val compactFingerprint: String get() = server.compactFingerprint
                        override fun start(): Int = server.start()
                        override fun isIdentityCurrent(): Boolean = server.isIdentityCurrent()
                        override fun close() = server.close()
                    }
                },
                mdnsFactory = { boundPort, fp ->
                    val advertiser = MdnsCompanionAdvertiser(
                        servicePort = boundPort,
                        fingerprint = fp,
                    )
                    object : DaemonMdnsHandle {
                        override fun start() = advertiser.start()
                        override fun close() = advertiser.close()
                    }
                },
                recoverAction = {
                    recoverDaemonSession(pendingRecovery) {
                        executor.recoverInterruptedAndReschedule(
                            showToast = false,
                            dbOverride = daemonDb,
                        )
                    }
                },
            )
        } catch (t: Throwable) {
            scope.cancel()
            runCatching { daemonDb.close() }
            DesktopDvrAgentLauncher.clearDaemonPid(effectivePaths)
            runCatching { daemonLock.close() }
            throw t
        }
        val daemonCreds = vaultStoreFactory(desktopPaths)
        // Keeps the redaction/credential-guard registry in step with sources the GUI edits while the daemon runs.
        val secretsRegistrar = AgentConfiguredSecretsRegistrar.forDesktopVault(desktopPaths, prefs, daemonCreds)
        secretsRegistrar.registerIfChanged()
        val autoDvrScheduler = WindowsRecordingScheduler(
            paths = effectivePaths,
            prefs = prefs,
            smbSecretStore = daemonCreds,
            dbProvider = { daemonDb },
        )
        // D-22: keep the guide fresh while the GUI is closed so Auto-DVR keeps finding new airings.
        val epgRefresher = DaemonEpgRefresher(
            paths = effectivePaths,
            prefs = prefs,
            db = daemonDb,
            secretProvider = daemonCreds,
        )
        val autoDvrEvaluator = DaemonAutoDvrEvaluator(
            paths = effectivePaths,
            prefs = prefs,
            db = daemonDb,
            scheduleFn = autoDvrScheduler::scheduleAutoDvrRecording,
        )

        val inFlight = ConcurrentHashMap.newKeySet<String>()
        // A capture started during a daemon guide refresh (in-process OR standalone OS-scheduled --record worker)
        // defers Dispatcharr catalog rebuilds, as in the GUI (VP2-OPS-05).
        com.dialbird.app.data.ingest.SyncRepository.hasRunningRecordingsHook = {
            hasRunningDvrCaptures(effectivePaths, inFlight)
        }
        val shuttingDown = AtomicBoolean(false)
        val stopLatch = CountDownLatch(1)
        val mainCleanedUpLatch = CountDownLatch(1)

        val shutdownHook = Thread({
            shuttingDown.set(true)
            runCatching { executor.stopAllActiveCaptures() }
            runCatching { WindowsDvrExecutor.shutdownAllActiveCaptures() }
            stopLatch.countDown()
            runCatching { mainCleanedUpLatch.await(HOOK_WAIT_MS, TimeUnit.MILLISECONDS) }
        }, "dialbird-dvr-agent-shutdown")
        var hookRegistered = false
        var pollJob: Job? = null
        var autoDvrJob: Job? = null
        try {
            hookRegistered = runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }.isSuccess
            autoDvrJob = scope.launch {
                delay(DaemonAutoDvrEvaluator.INITIAL_DELAY_MS)
                var failedRefreshStreak = 0
                while (isActive && !shuttingDown.get()) {
                    // Android PeriodicSyncWorker order: refresh the guide, then evaluate the rules against it.
                    val refresh = runSuspendCatching { epgRefresher.refreshIfDue() }.getOrDefault(DaemonEpgRefresher.Outcome.FAILED)
                    runSuspendCatching { autoDvrEvaluator.evaluateOnce() }.onFailure { err ->
                        System.err.println("DVR daemon Auto-DVR evaluation failed: ${err.javaClass.simpleName}")
                    }
                    // M109: Retry early on BUSY or FAILED (capped exponential backoff) instead of waiting 6h.
                    val nextDelayMs = when (refresh) {
                        DaemonEpgRefresher.Outcome.BUSY -> {
                            failedRefreshStreak = 0
                            DaemonAutoDvrEvaluator.BUSY_RETRY_MS
                        }
                        DaemonEpgRefresher.Outcome.FAILED -> {
                            val shift = failedRefreshStreak.coerceIn(0, 3)
                            failedRefreshStreak++
                            minOf(DaemonAutoDvrEvaluator.INTERVAL_MS, DaemonAutoDvrEvaluator.BUSY_RETRY_MS shl shift)
                        }
                        else -> {
                            failedRefreshStreak = 0
                            epgRefresher.nextDelayMs()
                        }
                    }
                    delay(nextDelayMs)
                }
            }
            pollJob = scope.launch {
                runPollLoop(
                    workerScope = scope,
                    inFlight = inFlight,
                    enabled = { ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(prefs) },
                    stopping = shuttingDown::get,
                    due = {
                        secretsRegistrar.registerIfChanged()
                        executor.findDueScheduledIds(dbOverride = daemonDb)
                    },
                    execute = { id ->
                        val result = executor.executeRecording(id, showToast = showToasts, dbOverride = daemonDb)
                        if (!result.success) System.err.println("DVR daemon capture failed: ${result.finalStatus}")
                    },
                )
                stopLatch.countDown()
            }
            stopLatch.await()
        } finally {
            val fromShutdownHook = shuttingDown.getAndSet(true)
            pollJob?.cancel()
            autoDvrJob?.cancel()
            handles.companionRetryJob?.cancel()
            autoDvrScheduler.close()
            // VP1-OPS-03: always stop active captures before joining jobs and closing daemonDb
            // (including DVR-module-disable exit, not only JVM shutdown hook).
            val unfinished = stopActiveCapturesAndDrainJobs(
                stopCaptures = {
                    runCatching { executor.stopAllActiveCaptures() }
                    runCatching { WindowsDvrExecutor.shutdownAllActiveCaptures() }
                },
                recoverJob = handles.recoverJob,
                activeJobsProvider = {
                    // Before cancellation, include polling, guide refresh and all captures. After it,
                    // joining the supervisor also covers children launched concurrently with shutdown.
                    val users = if (daemonJob.isActive) daemonJob.children.toList() else listOf(daemonJob)
                    users + autoDvrScheduler.schedulerJob
                },
                cancelScope = {
                    if (hookRegistered && !fromShutdownHook) {
                        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
                    }
                    scope.cancel()
                    runCatching { handles.mdns?.close() }
                    runCatching { handles.companion?.close() }
                },
            )
            com.dialbird.app.data.ingest.SyncRepository.hasRunningRecordingsHook = { false }
            finishDaemonShutdown(unfinished, pendingRecovery) {
                runCatching { daemonDb.close() }
                DesktopDvrAgentLauncher.clearDaemonPid(effectivePaths)
                runCatching { daemonLock.close() }
                mainCleanedUpLatch.countDown()
            }
            // When exiting via DVR-disable (not the JVM shutdown hook) while NonCancellable finalizers
            // are still running on Dispatchers.IO daemon threads, keep main() alive until finalizers and
            // daemonDb.close() finish so the JVM does not exit early and kill in-flight DB/playlist writes.
            if (!fromShutdownHook && unfinished.isNotEmpty()) {
                runCatching { mainCleanedUpLatch.await(DAEMON_EXIT_FINALIZE_WAIT_MS, TimeUnit.MILLISECONDS) }
            }
        }
    }

    internal suspend fun runPollLoop(
        workerScope: CoroutineScope,
        inFlight: MutableSet<String>,
        enabled: () -> Boolean,
        stopping: () -> Boolean,
        due: suspend () -> List<String>,
        execute: suspend (String) -> Unit,
        intervalMs: Long = 5_000L,
    ) {
        while (currentCoroutineContext().isActive && !stopping() && enabled()) {
            try {
                for (id in due()) {
                    if (stopping()) return
                    if (!inFlight.add(id)) continue
                    workerScope.launch {
                        try {
                            execute(id)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            System.err.println("DVR daemon execution error: ${e.javaClass.simpleName}")
                        } finally {
                            inFlight.remove(id)
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                System.err.println("DVR daemon poll error: ${e.javaClass.simpleName}")
            }
            delay(intervalMs)
        }
    }

    internal fun hasRunningDvrCaptures(paths: WindowsPlatformPaths, inFlight: Set<String>): Boolean =
        inFlight.isNotEmpty() || WindowsRecordingStorage.hasAnyHeldRecordingLock(paths)

    internal fun stopActiveCapturesAndDrainJobs(
        stopCaptures: () -> Unit,
        recoverJob: Job?,
        activeJobsProvider: () -> List<Job>,
        cancelScope: () -> Unit,
        graceBeforeCancelMs: Long = STOP_GRACE_MS,
        graceAfterCancelMs: Long = FINALIZE_GRACE_MS,
    ): List<Job> {
        stopCaptures()
        val jobs = (listOfNotNull(recoverJob) + activeJobsProvider()).toMutableSet()
        runBlocking {
            withTimeoutOrNull(graceBeforeCancelMs) { jobs.joinAll() }
        }
        cancelScope()
        // A cancelling job is inactive while its NonCancellable finalizer can still write to Room.
        jobs.addAll(activeJobsProvider())
        val remaining = jobs.filterNot { it.isCompleted }
        if (remaining.isNotEmpty()) {
            runBlocking {
                withTimeoutOrNull(graceAfterCancelMs) { remaining.joinAll() }
            }
        }
        return remaining.filterNot { it.isCompleted }
    }

    internal fun finishDaemonShutdown(unfinished: List<Job>, pendingRecovery: File, close: () -> Unit) {
        if (unfinished.isEmpty()) return close()
        // The durable ACTIVE/PARTIAL rows are the work list. Record a retry request before the
        // JVM may exit, and keep Room and the instance lock alive while finalizers still run.
        runCatching {
            DesktopSchedulerProcessRunner.writeBytesAtomic(
                pendingRecovery.absoluteFile.parentFile, pendingRecovery, "recovery", "recover-interrupted\n".toByteArray(),
            )
        }
            .onFailure { System.err.println("Could not persist DVR recovery request: ${it.javaClass.simpleName}") }
        val outstanding = AtomicInteger(unfinished.size)
        unfinished.forEach { job ->
            job.invokeOnCompletion { if (outstanding.decrementAndGet() == 0) close() }
        }
    }

    internal suspend fun recoverDaemonSession(pendingRecovery: File, recover: suspend () -> Unit) {
        if (!pendingRecovery.isFile) return recover()
        // After an incomplete shutdown, retry a transient failure once and preserve the request
        // for the next launch if recovery fails again or the daemon is cancelled.
        runSuspendCatching { recover() }.onFailure {
            delay(5_000L)
            recover()
        }
        currentCoroutineContext().ensureActive()
        pendingRecovery.delete()
    }
}
