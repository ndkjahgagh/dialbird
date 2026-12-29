package com.dialbird.app.windows.desktop

import androidx.compose.ui.window.application
import com.dialbird.app.data.desktop.DesktopDiagnosticsLogging
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.windows.desktop.player.LibMpvNative
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.system.exitProcess

@Serializable
private data class DesktopProbeResult(
    val ok: Boolean,
    val app: String,
    val packaged: Boolean,
    val libmpvLoaded: Boolean,
    val libmpvPath: String? = null,
    val rootDir: String,
    val databasePath: String,
    val error: String? = null,
)

private val desktopProbeJson = Json { prettyPrint = false }

private fun findCliArgValue(args: Array<String>, flag: String): String? {
    val idx = args.indexOf(flag)
    return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
}

private fun resolveCliDataDir(args: Array<String>): Pair<File?, String?> {
    findCliArgValue(args, "--data-dir-b64")?.let { encoded ->
        val decoded = DesktopPlatformPaths.decodeDataDirArgBase64(encoded)
            ?: return null to "Invalid --data-dir-b64 argument"
        return File(decoded) to null
    }
    findCliArgValue(args, "--data-dir")?.let { raw ->
        if (!DesktopPlatformPaths.isValidCliDataDirArg(raw)) {
            return null to "Invalid --data-dir path (contains unsupported/corrupted characters; use DIALBIRD_DATA_DIR or --data-dir-b64)"
        }
        return File(raw.trim()) to null
    }
    return null to null
}

fun main(args: Array<String>) {
    // AWT reads these options once during toolkit initialization. Respect explicit launch flags.
    System.getProperties().putIfAbsent("sun.awt.noerasebackground", "true")
    if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) {
        System.getProperties().putIfAbsent("apple.awt.application.appearance", "system")
        System.getProperties().putIfAbsent("apple.awt.enableTemplateImages", "true")
    }
    // H21 & DSK-14: Sanitize native CRT locale and loopback proxy bypass before spawning AWT/Compose/worker threads.
    LibMpvNative.ensureCLocaleNumeric()
    LibMpvNative.ensureLoopbackNoProxy()
    if (args.firstOrNull() == "--dvr-agent") {
        com.dialbird.app.windows.agent.main(args.drop(1).toTypedArray())
        return
    }
    val (dataDir, dataDirErr) = resolveCliDataDir(args)
    val isProbe = args.contains("--probe")
    if (dataDirErr != null) {
        if (isProbe) {
            val payload = DesktopProbeResult(
                ok = false,
                app = "DialbirdDesktop",
                packaged = false,
                libmpvLoaded = false,
                rootDir = "",
                databasePath = "",
                error = dataDirErr,
            )
            println(desktopProbeJson.encodeToString(DesktopProbeResult.serializer(), payload))
        } else {
            System.err.println(dataDirErr)
        }
        exitProcess(2)
    }

    val detectedDesktop = DesktopPlatformPaths.detect(dataDir)
    val detectedPaths = WindowsPlatformPaths.fromDesktopPaths(detectedDesktop)
    val dirError = runCatching {
        detectedDesktop.ensureDirectories()
    }.exceptionOrNull()

    if (isProbe) {
        val libAvailable = LibMpvNative.isAvailable()
        val handleCreatable = if (libAvailable) LibMpvNative.probeCreateAndDestroy() else false
        val ok = dirError == null && libAvailable && handleCreatable
        val errMsg = when {
            dirError != null -> dirError.message ?: dirError.javaClass.simpleName
            !libAvailable -> "libmpv native library could not be loaded"
            !handleCreatable -> "libmpv loaded but mpv_create() returned null (check LC_NUMERIC locale/runtime)"
            else -> null
        }
        val payload = DesktopProbeResult(
            ok = ok,
            app = "DialbirdDesktop",
            packaged = detectedPaths.isPackaged,
            libmpvLoaded = libAvailable,
            libmpvPath = LibMpvNative.resolvedLibraryFile?.absolutePath,
            rootDir = detectedPaths.rootDir.absolutePath,
            databasePath = detectedPaths.databaseFile.absolutePath,
            error = errMsg,
        )
        println(desktopProbeJson.encodeToString(DesktopProbeResult.serializer(), payload))
        if (!ok) {
            exitProcess(1)
        }
        return
    }

    if (dirError != null) {
        System.err.println("DialbirdDesktop: unusable data directory: ${dirError.message ?: dirError.javaClass.simpleName}")
        exitProcess(1)
    }
    val desktopPaths = detectedDesktop
    val paths = detectedPaths

    // GUI-subsystem launcher: without this, stderr diagnostics, SLF4J output and crashes are lost.
    DesktopDiagnosticsLogging.install(desktopPaths.logsDir, DesktopDiagnosticsLogging.DESKTOP_LOG_BASE_NAME)

    val services = DesktopAppServices.initialize(
        args = args,
        desktopPaths = desktopPaths,
        paths = paths,
    ) ?: return

    val startFullscreen = args.contains("--fullscreen")
    application(exitProcessOnExit = true) {
        DesktopApplicationHost(services, startFullscreen = startFullscreen)
    }
}

/** Monotonic milliseconds (immune to wall-clock changes) for inactivity timers. */
internal fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L
