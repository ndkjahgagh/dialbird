package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

@Serializable
private data class AgentProbeResult(
    val ok: Boolean,
    val app: String,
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
 * - `--probe`: Fast health probe outputting JSON and exiting 0.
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
    private val probeJson = Json { prettyPrint = false }

    fun runCli(args: Array<String>): Int {
        val dataDir = findOptionValue(args, "--data-dir")?.let(::File)
        val allowLoopback = args.contains("--allow-loopback") ||
            java.lang.Boolean.getBoolean("dialbird.dvr.allowLoopback")
        val noToasts = args.contains("--no-toasts")
        if (noToasts) {
            WindowsToastNotifier.enabled = false
        }

        val paths = WindowsPlatformPaths.detect(dataDir).ensureDirectories()

        return when {
            args.contains("--probe") -> {
                val payload = AgentProbeResult(
                    ok = true,
                    app = "dialbird-dvr-agent",
                    packaged = paths.isPackaged,
                    packageFullName = paths.packageFullName,
                    packageFamilyName = paths.packageFamilyName,
                    rootDir = paths.rootDir.absolutePath,
                    databasePath = paths.databaseFile.absolutePath,
                )
                println(probeJson.encodeToString(AgentProbeResult.serializer(), payload))
                0
            }
            args.contains("--record") -> {
                val recId = findOptionValue(args, "--record")?.trim().orEmpty()
                if (recId.isEmpty()) {
                    System.err.println("Missing recording id after --record")
                    2
                } else {
                    val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = allowLoopback)
                    val res = runBlocking { executor.executeRecording(recId, showToast = !noToasts) }
                    if (res.success) 0 else 1
                }
            }
            args.contains("--recover") -> {
                val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = allowLoopback)
                runBlocking { executor.recoverInterruptedAndReschedule(showToast = !noToasts) }
                0
            }
            args.contains("--daemon") -> {
                val companionPort = findOptionValue(args, "--port")?.toIntOrNull()
                    ?: LanDvrCompanionServer.DEFAULT_PORT
                runDaemon(paths, companionPort, allowLoopback, !noToasts)
                0
            }
            else -> {
                System.err.println("Usage: dialbird-dvr-agent [--probe | --record <id> | --recover | --daemon] [--data-dir <path>]")
                2
            }
        }
    }

    private fun runDaemon(
        paths: WindowsPlatformPaths,
        companionPort: Int,
        allowLoopback: Boolean,
        showToasts: Boolean,
    ) {
        val executor = WindowsDvrExecutor(paths = paths, allowLoopbackStreams = allowLoopback)
        runBlocking { executor.recoverInterruptedAndReschedule(showToast = false) }

        val companion = LanDvrCompanionServer(
            paths = paths,
            requestedPort = companionPort,
            allowLoopback = allowLoopback,
        )
        runCatching { companion.start() }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val inFlight = ConcurrentHashMap.newKeySet<String>()
        val stopLatch = CountDownLatch(1)

        Runtime.getRuntime().addShutdownHook(
            Thread {
                runCatching { companion.close() }
                scope.cancel()
                stopLatch.countDown()
            },
        )

        scope.launch {
            while (isActive) {
                runCatching {
                    val dueIds = executor.findDueScheduledIds()
                    for (id in dueIds) {
                        if (inFlight.add(id)) {
                            launch {
                                try {
                                    executor.executeRecording(id, showToast = showToasts)
                                } finally {
                                    inFlight.remove(id)
                                }
                            }
                        }
                    }
                }
                delay(5_000L)
            }
        }
        stopLatch.await()
    }

    private fun findOptionValue(args: Array<String>, flag: String): String? {
        val idx = args.indexOf(flag)
        return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
    }
}
