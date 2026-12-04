package com.dialbird.windows.spike

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.dialbird.windows.spike.agent.detectMsixPackageIdentity
import com.dialbird.windows.spike.agent.parseArgs
import com.dialbird.windows.spike.mpv.LibMpvLoader
import com.dialbird.windows.spike.mpv.RenderBackend
import com.dialbird.windows.spike.ui.BenchScenario
import com.dialbird.windows.spike.ui.DialbirdSpikeRoot
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.system.exitProcess

private val json = Json { prettyPrint = true }

private fun resolveMediaDir(explicit: String?): File {
    val candidates = buildList {
        explicit?.let { add(File(it)) }
        val cwd = File(System.getProperty("user.dir"))
        add(File(cwd, "test-media"))
        add(File(cwd.parentFile ?: cwd, "test-media"))
        add(File("Y:/test-media"))
        add(File("spikes/windows-mpv-dvr/test-media"))
        add(File("dialbird/spikes/windows-mpv-dvr/test-media"))
    }
    return candidates.firstOrNull { it.isDirectory }
        ?: error("Unable to locate test-media directory. Tried: ${candidates.joinToString { it.absolutePath }}")
}

fun main(args: Array<String>) {
    val opts = parseArgs(args)
    if (opts.containsKey("probe")) {
        LibMpvLoader.load()
        println("DialbirdDesktop probe:")
        println("  package=${detectMsixPackageIdentity()}")
        println("  libmpv=${LibMpvLoader.loadedPath}")
        println("  skiko.renderApi=${System.getProperty("skiko.renderApi") ?: "default"}")
        println("  compose.interop.blending=${System.getProperty("compose.interop.blending") ?: "unset"}")
        return
    }

    val backend = opts["bench"]?.let { RenderBackend.valueOf(it.uppercase()) }
        ?: opts["backend"]?.let { RenderBackend.valueOf(it.uppercase()) }
        ?: RenderBackend.GL_PBO
    val scenario = opts["scenario"]?.let { BenchScenario.valueOf(it.uppercase()) }
        ?: BenchScenario.MULTI_2X2_1080P60
    val benchDurationSec = opts["bench"]?.let { (opts["duration-sec"] ?: "10").toInt() }
    val benchOut = opts["bench-out"]?.let(::File)
    val native4k = opts.containsKey("native-4k")

    val chaseDb = opts["chase-db"]
    val chaseJob = opts["chase-job"]
    val chaseSec = (opts["chase-seconds"] ?: "10").toInt()
    val chaseOut = opts["chase-out"]?.let(::File)

    val mediaDir = if (chaseDb != null) {
        runCatching { resolveMediaDir(opts["media-dir"]) }.getOrElse { File(".") }
    } else {
        resolveMediaDir(opts["media-dir"])
    }
    val media4k = File(mediaDir, "test_4k60.ts").absolutePath
    val media1080 = listOf(
        File(mediaDir, "test_1080p60_ch1.ts").absolutePath,
        File(mediaDir, "test_1080p60_ch2.ts").absolutePath,
        File(mediaDir, "test_1080p60_ch3.ts").absolutePath,
        File(mediaDir, "test_1080p60_ch4.ts").absolutePath
    )

    LibMpvLoader.load()
    println(
        "[DialbirdDesktop] package=${detectMsixPackageIdentity()} | " +
            "libmpv=${LibMpvLoader.loadedPath} | backend=$backend | scenario=$scenario | " +
            "skiko.renderApi=${System.getProperty("skiko.renderApi") ?: "default"} | " +
            "interop.blending=${System.getProperty("compose.interop.blending") ?: "unset"}"
    )

    application(exitProcessOnExit = true) {
        val state = rememberWindowState(
            width = 1600.dp,
            height = 900.dp,
            position = WindowPosition(40.dp, 40.dp)
        )
        Window(
            onCloseRequest = ::exitApplication,
            state = state,
            title = "Dialbird Windows Spike · ${backend.name} · ${scenario.label}"
        ) {
            DialbirdSpikeRoot(
                window = window,
                initialBackend = backend,
                initialScenario = scenario,
                media4kPath = media4k,
                media1080Paths = media1080,
                native4kBuffer = native4k,
                autoBenchDurationSec = benchDurationSec,
                benchOutDir = benchOut?.parentFile,
                onBenchComplete = { report ->
                    val payload = json.encodeToString(report)
                    println("\n=== GATE1_BENCH_REPORT ===\n$payload\n=== END_GATE1_BENCH_REPORT ===")
                    benchOut?.let {
                        it.parentFile?.mkdirs()
                        it.writeText(payload)
                    }
                    exitApplication()
                    exitProcess(0)
                },
                chaseDbPath = chaseDb,
                chaseJobId = chaseJob,
                chaseDurationSec = chaseSec,
                chaseOutDir = chaseOut?.parentFile,
                onChaseComplete = { report ->
                    val payload = json.encodeToString(report)
                    println("\n=== GATE2_CHASE_REPORT ===\n$payload\n=== END_GATE2_CHASE_REPORT ===")
                    chaseOut?.let {
                        it.parentFile?.mkdirs()
                        it.writeText(payload)
                    }
                    exitApplication()
                    exitProcess(0)
                }
            )
        }
    }
}
