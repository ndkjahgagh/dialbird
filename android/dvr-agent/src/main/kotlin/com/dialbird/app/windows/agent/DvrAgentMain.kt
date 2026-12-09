package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
)

/**
 * Headless Windows background DVR & LAN Companion entry point (`dialbird-dvr-agent.exe`).
 *
 * Modes:
 * - `--probe`: Fast health probe outputting JSON (including `version = "3.4.1"`) and exiting 0.
 * - `--version`: Prints agent version (`3.4.1`) and exits 0.
 * - `--record <recordingId>`: Captures scheduled DVR recording directly into shared Room KMP WAL
 *   database + local/SMB NAS without spawning any GUI/AWT window.
 * - `--recover`: Recovers orphaned active captures and reschedules due recordings on Windows logon.
 * - `--daemon`: Runs background due-recording monitor + [LanDvrCompanionServer] TLS/mTLS server.
 */
fun main(args: Array<String>) {
    val exitCode = DvrAgentRunner.runCli(args)
    if (exitCode != 0) {
        exitProcess(exitCode)
    }
}

object DvrAgentRunner {
    const val AGENT_VERSION = "3.4.1"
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
            when (val arg = args[i]) {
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
                    if (raw.isEmpty()) return null
                    dataDir = File(raw)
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
    ): Int {
        val parsed = parseCliArgs(args) ?: run {
            System.err.println("Usage: dialbird-dvr-agent [--probe | --version | --record <id> | --recover | --daemon] [--data-dir <path>] [--port <port>]")
            return 2
        }
        if (parsed.mode == AgentCliMode.VERSION) {
            println("dialbird-dvr-agent $AGENT_VERSION")
            return 0
        }

        val desktopPaths = DesktopPlatformPaths.detect(parsed.dataDir ?: defaultDataDir).ensureDirectories()
        val paths = WindowsPlatformPaths.detect(desktopPaths.rootDir).ensureDirectories()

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
                if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
                    System.err.println("DVR module is disabled; skipping --record.")
                    return 0
                }
                val recId = parsed.recordId.orEmpty()
                val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = parsed.allowLoopback)
                val res = runBlocking { executor.executeRecording(recId, showToast = !parsed.noToasts) }
                if (!res.success) {
                    System.err.println("DVR recording $recId did not succeed (${res.finalStatus}): ${res.detail}")
                }
                if (res.success) 0 else 1
            }
            AgentCliMode.RECOVER -> {
                val prefs = WindowsPreferencesStore(paths)
                if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
                    System.err.println("DVR module is disabled; skipping --recover.")
                    return 0
                }
                val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = parsed.allowLoopback)
                runBlocking { executor.recoverInterruptedAndReschedule(showToast = !parsed.noToasts) }
                0
            }
            AgentCliMode.DAEMON -> {
                val starter = daemonStarter ?: ::runDaemon
                starter(paths, parsed.port, parsed.allowLoopback, !parsed.noToasts)
                0
            }
            AgentCliMode.VERSION -> error("Handled above")
        }
    }

    internal interface DaemonCompanionHandle : Closeable {
        val fingerprint: String
        val compactFingerprint: String
            get() = fingerprint
        fun start(): Int
    }

    internal interface DaemonMdnsHandle : Closeable {
        fun start()
    }

    internal data class StartedDaemonHandles(
        val boundPort: Int,
        val companion: DaemonCompanionHandle,
        val mdns: DaemonMdnsHandle,
        val recoverJob: Job = Job().apply { complete() },
    )

    internal fun startDaemonSession(
        scope: CoroutineScope,
        companionFactory: () -> DaemonCompanionHandle,
        mdnsFactory: (boundPort: Int, fingerprint: String) -> DaemonMdnsHandle,
        recoverAction: suspend () -> Unit,
    ): StartedDaemonHandles {
        val companion = companionFactory()
        val boundPort = try {
            companion.start()
        } catch (t: Throwable) {
            runCatching { companion.close() }
            throw IllegalStateException("LanDvrCompanionServer failed to start: ${t.message}", t)
        }
        if (boundPort !in 1..65535) {
            runCatching { companion.close() }
            throw IllegalStateException("LanDvrCompanionServer bound invalid port: $boundPort")
        }

        // Only advertise via mDNS and launch supervised recovery AFTER Companion port is bound and verified.
        val mdns = mdnsFactory(boundPort, companion.compactFingerprint)
        runCatching { mdns.start() }.onFailure { err ->
            System.err.println("mDNS companion advertiser failed to start on port $boundPort: ${err.message}")
        }
        val recoverJob = scope.launch {
            runSuspendCatching { recoverAction() }.onFailure { err ->
                System.err.println("Supervised DVR recovery failed: ${err.message}")
            }
        }
        return StartedDaemonHandles(
            boundPort = boundPort,
            companion = companion,
            mdns = mdns,
            recoverJob = recoverJob,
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

    private fun runDaemon(
        paths: WindowsPlatformPaths,
        companionPort: Int,
        allowLoopback: Boolean,
        showToasts: Boolean,
    ) {
        val desktopOs = detectDesktopOs()
        val desktopPaths = DesktopPlatformPaths.detect(paths.rootDir, osOverride = desktopOs).ensureDirectories()
        val effectivePaths = if (desktopOs == DesktopOs.WINDOWS) {
            paths
        } else {
            // Keep rootDir aligned with cross-OS DesktopPlatformPaths (never invoking Windows-only DPAPI directly).
            WindowsPlatformPaths.detect(desktopPaths.rootDir).ensureDirectories()
        }
        val prefs = WindowsPreferencesStore(effectivePaths)
        if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
            System.err.println("DVR module is disabled in preferences; DVR agent daemon will not bind LAN Companion or mDNS ports.")
            return
        }
        val daemonLock = tryAcquireDaemonInstanceLock(effectivePaths)
        if (daemonLock == null) {
            System.err.println(
                "Another Dialbird DVR agent daemon is already running for ${effectivePaths.rootDir.absolutePath}; exiting.",
            )
            return
        }

        val executor = WindowsDvrExecutor(paths = effectivePaths, allowLoopbackStreams = allowLoopback)
        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            System.err.println("DvrAgent daemon coroutine error: ${throwable.message}")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
        val daemonDb = DialbirdDatabase.buildJvmDatabase(effectivePaths.databaseFile)

        val handles = try {
            startDaemonSession(
                scope = scope,
                companionFactory = {
                    val server = LanDvrCompanionServer(
                        paths = effectivePaths,
                        requestedPort = companionPort,
                        allowLoopback = allowLoopback,
                    )
                    object : DaemonCompanionHandle {
                        override val fingerprint: String get() = server.fingerprint
                        override val compactFingerprint: String get() = server.compactFingerprint
                        override fun start(): Int = server.start()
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
                    executor.recoverInterruptedAndReschedule(
                        showToast = false,
                        dbOverride = daemonDb,
                    )
                },
            )
        } catch (t: Throwable) {
            scope.cancel()
            runCatching { daemonDb.close() }
            runCatching { daemonLock.close() }
            throw t
        }

        val inFlight = ConcurrentHashMap.newKeySet<String>()
        val activeJobs = ConcurrentHashMap<String, Job>()
        val shuttingDown = AtomicBoolean(false)
        val stopLatch = CountDownLatch(1)
        val mainCleanedUpLatch = CountDownLatch(1)

        val shutdownHook = Thread({
            shuttingDown.set(true)
            runCatching { executor.stopAllActiveCaptures() }
            runCatching { WindowsDvrExecutor.shutdownAllActiveCaptures() }
            stopLatch.countDown()
            runCatching { mainCleanedUpLatch.await(6_000L, TimeUnit.MILLISECONDS) }
        }, "dialbird-dvr-agent-shutdown")
        var hookRegistered = false
        var pollJob: Job? = null
        try {
            hookRegistered = runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }.isSuccess
            pollJob = scope.launch {
                while (isActive && !shuttingDown.get()) {
                    if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
                        stopLatch.countDown()
                        break
                    }
                    try {
                        val dueIds = executor.findDueScheduledIds(dbOverride = daemonDb)
                        for (id in dueIds) {
                            if (shuttingDown.get()) break
                            if (inFlight.add(id)) {
                                val job = scope.launch {
                                    try {
                                        val res = executor.executeRecording(
                                            recordingId = id,
                                            showToast = showToasts,
                                            dbOverride = daemonDb,
                                        )
                                        if (!res.success) {
                                            System.err.println(
                                                "DVR daemon recording $id failed (${res.finalStatus}): ${res.detail}",
                                            )
                                        }
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (t: Throwable) {
                                        System.err.println("DVR daemon execution error for $id: ${t.message}")
                                    } finally {
                                        inFlight.remove(id)
                                    }
                                }
                                activeJobs[id] = job
                                job.invokeOnCompletion { activeJobs.remove(id, job) }
                            }
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        System.err.println("DVR daemon poll error: ${t.message}")
                    }
                    delay(5_000L)
                }
            }
            stopLatch.await()
        } finally {
            val fromShutdownHook = shuttingDown.getAndSet(true)
            pollJob?.cancel()
            runBlocking {
                withTimeoutOrNull(5_000L) {
                    handles.recoverJob.join()
                    activeJobs.values.toList().forEach { it.join() }
                }
            }
            if (hookRegistered && !fromShutdownHook) {
                runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            }
            runCatching { handles.mdns.close() }
            runCatching { handles.companion.close() }
            scope.cancel()
            runCatching { daemonDb.close() }
            runCatching { daemonLock.close() }
            mainCleanedUpLatch.countDown()
        }
    }
}
