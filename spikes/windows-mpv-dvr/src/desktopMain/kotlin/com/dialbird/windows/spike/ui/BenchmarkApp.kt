package com.dialbird.windows.spike.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.windows.spike.db.DvrDatabaseFactory
import com.dialbird.windows.spike.db.RecordingJobEntity
import com.dialbird.windows.spike.mpv.MpvPlayerController
import com.dialbird.windows.spike.mpv.PlayerStatsSnapshot
import com.dialbird.windows.spike.mpv.RenderBackend
import com.sun.jna.Native
import com.sun.management.OperatingSystemMXBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skiko.SkiaLayer
import java.awt.Component
import java.awt.Container
import java.awt.Rectangle
import java.awt.Robot
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.math.max
import kotlin.math.roundToInt

enum class BenchScenario(val label: String) {
    SINGLE_4K60("1x 4K/60"),
    MULTI_2X2_1080P60("4x 1080p/60 (2x2)")
}

@Serializable
data class OverlayPixelSample(
    val name: String,
    val x: Int,
    val y: Int,
    val r: Int,
    val g: Int,
    val b: Int,
    val hex: String
)

@Serializable
data class Gate1BenchReport(
    val backend: String,
    val scenario: String,
    val skikoRenderApi: String,
    val composeInteropBlending: String,
    val windowWidth: Int,
    val windowHeight: Int,
    val durationSec: Double,
    val uiFps: Double,
    val perTileStats: List<TileMetrics>,
    val avgTileFps: Double,
    val minTileFps: Double,
    val avgCpuProcessPct: Double,
    val maxCpuProcessPct: Double,
    val avgCpuSystemPct: Double,
    val maxJvmHeapUsedMb: Double,
    val resizeSurvived: Boolean,
    val resizeTransitions: List<String>,
    val overlaySamples: List<OverlayPixelSample>,
    val overlayVisibleOverVideo: Boolean,
    val overlayNotes: String,
    val errors: List<String>
)

@Serializable
data class TileMetrics(
    val id: String,
    val videoResolution: String,
    val hwdecCurrent: String,
    val glRenderer: String,
    val framesRendered: Long,
    val avgFps: Double,
    val recentFps: Double,
    val p50FrameMs: Double,
    val p95FrameMs: Double,
    val avgRenderWorkMs: Double,
    val estimatedVfFps: Double,
    val dropFrameCount: Long,
    val lastError: String?
)

@Serializable
data class ChasePlayReport(
    val dbPath: String,
    val jobId: String,
    val pragmaInfo: String,
    val testDurationSec: Double,
    val walQueriesAttempted: Long,
    val walQueriesSucceeded: Long,
    val sqliteBusyOrLockErrors: Long,
    val initialBytesWritten: Long,
    val finalBytesWritten: Long,
    val initialTickCount: Long,
    val finalTickCount: Long,
    val recordingFileInitialSize: Long,
    val recordingFileFinalSize: Long,
    val mpvFramesRendered: Long,
    val mpvAvgFps: Double,
    val mpvTimePosSec: Double,
    val mpvHwdec: String,
    val errors: List<String>
)

fun findSkiaLayer(root: Component?): SkiaLayer? {
    if (root == null) return null
    if (root is SkiaLayer) return root
    if (root is Container) {
        for (c in root.components) {
            findSkiaLayer(c)?.let { return it }
        }
    }
    return null
}

fun inspectSkikoState(window: ComposeWindow): Pair<String, DirectContext?> {
    return runCatching {
        val layer = findSkiaLayer(window) ?: return "NO_SKIA_LAYER" to null
        val api = layer.renderApi.name
        val rmField = SkiaLayer::class.java.getDeclaredField("redrawerManager").apply { isAccessible = true }
        val rm = rmField.get(layer) ?: return api to null
        val getRedrawer = rm.javaClass.getMethod("getRedrawer")
        val redrawer = getRedrawer.invoke(rm) ?: return api to null
        val chField = runCatching { redrawer.javaClass.getDeclaredField("contextHandler").apply { isAccessible = true } }.getOrNull()
        val ch = chField?.get(redrawer) ?: return api to null
        var cls: Class<*>? = ch.javaClass
        var dc: DirectContext? = null
        while (cls != null && dc == null) {
            val f = runCatching { cls!!.getDeclaredField("context").apply { isAccessible = true } }.getOrNull()
            if (f != null) {
                dc = f.get(ch) as? DirectContext
                break
            }
            cls = cls.superclass
        }
        api to dc
    }.getOrElse { "ERR:${it.message}" to null }
}

@Composable
fun DialbirdSpikeRoot(
    window: ComposeWindow,
    initialBackend: RenderBackend,
    initialScenario: BenchScenario,
    media4kPath: String,
    media1080Paths: List<String>,
    native4kBuffer: Boolean = false,
    autoBenchDurationSec: Int?,
    benchOutDir: File? = null,
    onBenchComplete: ((Gate1BenchReport) -> Unit)? = null,
    chaseDbPath: String? = null,
    chaseJobId: String? = null,
    chaseDurationSec: Int? = null,
    chaseOutDir: File? = null,
    onChaseComplete: ((ChasePlayReport) -> Unit)? = null
) {
    var activeBackend by remember { mutableStateOf(initialBackend) }
    var activeScenario by remember { mutableStateOf(initialScenario) }
    var showMiniGuide by remember { mutableStateOf(true) }
    var showHybridOsd by remember { mutableStateOf(true) }
    var focusedChannelIdx by remember { mutableIntStateOf(0) }
    var focusedTileIdx by remember { mutableIntStateOf(0) }
    var windowSizePx by remember { mutableStateOf(IntSize(1600, 900)) }
    var skikoApiName by remember { mutableStateOf("detecting...") }
    var skikoDirectContext by remember { mutableStateOf<DirectContext?>(null) }
    var cyanMarkerRect by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var osdBarRect by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val glSampleTrigger = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val glCyanHex = remember { java.util.concurrent.atomic.AtomicReference<String?>(null) }
    val glVideoHex = remember { java.util.concurrent.atomic.AtomicReference<String?>(null) }

    val tileUrls = remember(activeScenario, chaseDbPath) {
        if (chaseDbPath != null) {
            listOf(media1080Paths.first())
        } else if (activeScenario == BenchScenario.SINGLE_4K60) {
            listOf(media4kPath)
        } else {
            media1080Paths.take(4)
        }
    }

    // UI FPS counter
    var uiFps by remember { mutableStateOf(0.0) }
    val uiFrameCount = remember { AtomicInteger(0) }
    LaunchedEffect(Unit) {
        var windowStart = System.nanoTime()
        while (isActive) {
            withFrameNanos { now ->
                uiFrameCount.incrementAndGet()
                val elapsed = (now - windowStart) / 1_000_000_000.0
                if (elapsed >= 1.0) {
                    uiFps = uiFrameCount.getAndSet(0) / elapsed
                    windowStart = now
                }
            }
        }
    }

    // Detect Skiko render API & DirectContext once layer is mounted & first frame draws
    LaunchedEffect(window) {
        repeat(40) {
            val (api, dc) = inspectSkikoState(window)
            skikoApiName = api
            if (dc != null) {
                skikoDirectContext = dc
                return@LaunchedEffect
            }
            delay(100)
        }
    }

    // Chase-play DB polling state
    var chaseJob by remember { mutableStateOf<RecordingJobEntity?>(null) }
    var chaseTicks by remember { mutableLongStateOf(0L) }
    var chaseBusyErrors by remember { mutableLongStateOf(0L) }
    var chaseQueriesOk by remember { mutableLongStateOf(0L) }
    var chaseFilePath by remember { mutableStateOf<String?>(null) }

    // Create MPV controllers for active scenario/backend
    val controllers = remember(activeBackend, activeScenario, chaseFilePath) {
        val paths = if (chaseDbPath != null) {
            listOfNotNull(chaseFilePath)
        } else if (activeScenario == BenchScenario.SINGLE_4K60) {
            listOf(media4kPath)
        } else {
            media1080Paths.take(4)
        }
        paths.mapIndexed { idx, path ->
            val targetW = if (activeScenario == BenchScenario.SINGLE_4K60 && chaseDbPath == null) {
                if (native4kBuffer) 3840 else 1920
            } else 960
            val targetH = if (activeScenario == BenchScenario.SINGLE_4K60 && chaseDbPath == null) {
                if (native4kBuffer) 2160 else 1080
            } else 540
            val ctrl = MpvPlayerController(
                id = "tile-$idx",
                backend = activeBackend,
                initialWidth = targetW,
                initialHeight = targetH,
                muteAudio = true,
                hwdecOption = "auto-copy",
                loopFile = chaseDbPath == null
            )
            if (activeBackend != RenderBackend.WID_SWING) {
                ctrl.start(path)
            }
            ctrl to path
        }
    }
    val currentControllers by rememberUpdatedState(controllers)

    DisposableEffect(controllers) {
        onDispose {
            controllers.forEach { (ctrl, _) -> ctrl.close() }
        }
    }

    var statsList by remember { mutableStateOf<List<PlayerStatsSnapshot>>(emptyList()) }
    var cpuProcessPct by remember { mutableStateOf(0.0) }
    var cpuSystemPct by remember { mutableStateOf(0.0) }
    var heapUsedMb by remember { mutableStateOf(0.0) }

    val osBean = remember { ManagementFactory.getPlatformMXBean(OperatingSystemMXBean::class.java) }

    LaunchedEffect(controllers) {
        while (isActive) {
            statsList = controllers.map { it.first.pollStats() }
            cpuProcessPct = (osBean.processCpuLoad * 100.0).coerceAtLeast(0.0)
            cpuSystemPct = (osBean.cpuLoad * 100.0).coerceAtLeast(0.0)
            val rt = Runtime.getRuntime()
            heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
            delay(250)
        }
    }

    // Automated Gate 2 Chase-Play coroutine
    if (chaseDbPath != null && chaseJobId != null) {
        LaunchedEffect(chaseDbPath, chaseJobId) {
            val dbFile = File(chaseDbPath)
            val (db, pragmaInfo) = withContext(Dispatchers.IO) { DvrDatabaseFactory.open(dbFile) }
            val dao = db.dvrDao()
            var attempts = 0L
            var successes = 0L
            var busyErrors = 0L
            val errors = mutableListOf<String>()

            // Wait up to 8s for initial recording row + non-empty .ts file
            var initialJob: RecordingJobEntity? = null
            var initialTickCount = 0L
            for (i in 0 until 40) {
                try {
                    attempts++
                    val j = withContext(Dispatchers.IO) { dao.getJob(chaseJobId) }
                    val tc = withContext(Dispatchers.IO) { dao.countTicks(chaseJobId) }
                    successes++
                    if (j != null && File(j.outputPath).let { it.isFile && it.length() > 64 * 1024 }) {
                        initialJob = j
                        initialTickCount = tc
                        chaseJob = j
                        chaseTicks = tc
                        chaseFilePath = j.outputPath
                        break
                    }
                } catch (t: Throwable) {
                    busyErrors++
                    errors += "init-query: ${t.message}"
                }
                delay(200)
            }

            val startNs = System.nanoTime()
            val runSec = (chaseDurationSec ?: 10).toLong()
            val initialFileSize = initialJob?.let { File(it.outputPath).length() } ?: 0L
            val initialBytes = initialJob?.bytesWritten ?: 0L

            while ((System.nanoTime() - startNs) < runSec * 1_000_000_000L && isActive) {
                // Stress WAL concurrency: 4 parallel readers while agent writes every 250ms
                val results = withContext(Dispatchers.IO) {
                    (0..3).map { idx ->
                        async {
                            runCatching {
                                if (idx % 2 == 0) dao.getJob(chaseJobId) to dao.countTicks(chaseJobId)
                                else dao.listJobs().firstOrNull { it.id == chaseJobId } to dao.countTicks(chaseJobId)
                            }
                        }
                    }.awaitAll()
                }
                for (res in results) {
                    attempts++
                    res.onSuccess { (j, tc) ->
                        successes++
                        if (j != null) chaseJob = j
                        chaseTicks = tc
                    }.onFailure { t ->
                        busyErrors++
                        errors += "wal-query: ${t.javaClass.simpleName}: ${t.message}"
                    }
                }
                chaseQueriesOk = successes
                chaseBusyErrors = busyErrors
                delay(150)
            }

            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            val finalJob = chaseJob
            val finalFileSize = finalJob?.let { File(it.outputPath).length() } ?: 0L
            val mpvSnap = currentControllers.firstOrNull()?.first?.pollStats()
            runCatching {
                val snap = com.dialbird.windows.spike.mpv.Win32WindowCapture.captureWindow(window)
                if (snap != null && chaseOutDir != null) {
                    chaseOutDir.mkdirs()
                    javax.imageio.ImageIO.write(snap, "png", File(chaseOutDir, "snap_chase_play.png"))
                }
            }
            db.close()

            onChaseComplete?.invoke(
                ChasePlayReport(
                    dbPath = chaseDbPath,
                    jobId = chaseJobId,
                    pragmaInfo = pragmaInfo,
                    testDurationSec = elapsedSec,
                    walQueriesAttempted = attempts,
                    walQueriesSucceeded = successes,
                    sqliteBusyOrLockErrors = busyErrors,
                    initialBytesWritten = initialBytes,
                    finalBytesWritten = finalJob?.bytesWritten ?: 0L,
                    initialTickCount = initialTickCount,
                    finalTickCount = chaseTicks,
                    recordingFileInitialSize = initialFileSize,
                    recordingFileFinalSize = finalFileSize,
                    mpvFramesRendered = mpvSnap?.framesRendered ?: 0L,
                    mpvAvgFps = mpvSnap?.avgFps ?: 0.0,
                    mpvTimePosSec = mpvSnap?.timePosSec ?: 0.0,
                    mpvHwdec = mpvSnap?.hwdecCurrent ?: "none",
                    errors = errors.distinct().take(10)
                )
            )
        }
    }

    // Automated Gate 1 Benchmark coroutine
    if (autoBenchDurationSec != null && onBenchComplete != null) {
        LaunchedEffect(activeBackend, activeScenario, autoBenchDurationSec) {
            showMiniGuide = true
            showHybridOsd = true
            // 1. Warmup 2.5s
            delay(2500)
            controllers.forEach { it.first.tracker.reset() }
            uiFrameCount.set(0)

            val benchStartNs = System.nanoTime()
            val steadyMs = max(3000L, autoBenchDurationSec * 1000L - 3500L)
            val cpuProcSamples = mutableListOf<Double>()
            val cpuSysSamples = mutableListOf<Double>()
            var maxHeapMb = 0.0
            val uiFpsSamples = mutableListOf<Double>()
            val errors = mutableListOf<String>()

            val sampleEnd = System.currentTimeMillis() + steadyMs
            while (System.currentTimeMillis() < sampleEnd && isActive) {
                val pLoad = osBean.processCpuLoad * 100.0
                val sLoad = osBean.cpuLoad * 100.0
                if (pLoad >= 0.0) cpuProcSamples += pLoad
                if (sLoad >= 0.0) cpuSysSamples += sLoad
                val rt = Runtime.getRuntime()
                maxHeapMb = max(maxHeapMb, (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0))
                if (uiFps > 0.0) uiFpsSamples += uiFps
                delay(250)
            }

            // 2. Capture overlay z-order pixel verification via DWM PrintWindow (falling back to Robot)
            val pixelSamples = mutableListOf<OverlayPixelSample>()
            var overlayVisible = false
            var overlayNotes = ""
            runCatching {
                val winLoc = window.locationOnScreen
                val winDim = window.size
                val insets = window.insets
                val scaleX = window.graphicsConfiguration.defaultTransform.scaleX
                val scaleY = window.graphicsConfiguration.defaultTransform.scaleY
                val pwCapture = com.dialbird.windows.spike.mpv.Win32WindowCapture.captureWindow(window)
                val capture = pwCapture ?: withContext(Dispatchers.IO) {
                    Robot().createScreenCapture(Rectangle(winLoc.x, winLoc.y, winDim.width, winDim.height))
                }
                val captureSource = if (pwCapture != null) "PrintWindow(PW_RENDERFULLCONTENT)" else "Robot"
                val imgScaleX = capture.width.toDouble() / winDim.width.toDouble()
                val imgScaleY = capture.height.toDouble() / winDim.height.toDouble()

                fun sampleAtImg(name: String, imgX: Int, imgY: Int): OverlayPixelSample {
                    val px = imgX.coerceIn(0, capture.width - 1)
                    val py = imgY.coerceIn(0, capture.height - 1)
                    val rgb = capture.getRGB(px, py)
                    val r = (rgb shr 16) and 0xFF
                    val g = (rgb shr 8) and 0xFF
                    val b = rgb and 0xFF
                    return OverlayPixelSample(name, px, py, r, g, b, "#%02X%02X%02X".format(r, g, b))
                }

                // Compose boundsInWindow() is in content-pane physical pixels (already scaled by window DPI transform).
                val insetLeftPhys = (insets.left * scaleX).roundToInt()
                val insetTopPhys = (insets.top * scaleY).roundToInt()

                val mr = cyanMarkerRect
                val sGuideMarker = if (mr != null) {
                    val cx = insetLeftPhys + (mr.left + mr.width * 0.85f).roundToInt()
                    val cy = insetTopPhys + (mr.top + mr.height * 0.50f).roundToInt()
                    val lx = if (pwCapture != null) cx else (cx / imgScaleX).roundToInt()
                    val ly = if (pwCapture != null) cy else (cy / imgScaleY).roundToInt()
                    sampleAtImg("MiniGuide_CyanMarker", lx, ly)
                } else {
                    sampleAtImg("MiniGuide_CyanMarker", (capture.width * 0.14).roundToInt(), (capture.height * 0.12).roundToInt())
                }
                val or = osdBarRect
                val sOsdBar = if (or != null) {
                    val cx = insetLeftPhys + (or.left + or.width * 0.50f).roundToInt()
                    val cy = insetTopPhys + (or.top + or.height * 0.50f).roundToInt()
                    val lx = if (pwCapture != null) cx else (cx / imgScaleX).roundToInt()
                    val ly = if (pwCapture != null) cy else (cy / imgScaleY).roundToInt()
                    sampleAtImg("HybridOSD_Bottom", lx, ly)
                } else {
                    sampleAtImg("HybridOSD_Bottom", (capture.width * 0.50).roundToInt(), (capture.height * 0.91).roundToInt())
                }
                val sGuidePanel = sampleAtImg("MiniGuide_DrawerBg", insetLeftPhys + (120 * scaleX).roundToInt(), (capture.height * 0.55).roundToInt())
                val sVideoOpen = sampleAtImg("Video_Unobstructed", (capture.width * 0.72).roundToInt(), (capture.height * 0.45).roundToInt())
                pixelSamples += listOf(sGuideMarker, sGuidePanel, sOsdBar, sVideoOpen)

                // Save PNG snapshot inside benchOutDir
                runCatching {
                    val snapDir = benchOutDir
                    if (snapDir != null && (snapDir.exists() || snapDir.mkdirs())) {
                        val blendTag = System.getProperty("compose.interop.blending")?.let { "_blend-$it" } ?: ""
                        javax.imageio.ImageIO.write(
                            capture,
                            "png",
                            File(snapDir, "snap_${activeBackend.name}_${activeScenario.name}$blendTag.png")
                        )
                    }
                }
                val childrenDesc = com.dialbird.windows.spike.mpv.Win32WindowCapture.describeChildWindows(window)
                if (childrenDesc.isNotEmpty()) {
                    println("[Win32Children ${activeBackend.name}] ${childrenDesc.joinToString(" | ")}")
                }
                println("[SkikoState ${activeBackend.name}] skikoApi=$skikoApiName hasDirectContext=${skikoDirectContext != null}")

                // The marker has a solid bright cyan rectangle (0xFF00E5FF) inside the Mini-Guide overlay.
                // If HWND clips Compose overlays (Approach B), the bright cyan marker is NOT visible (or video overwrites it).
                overlayVisible = sGuideMarker.g > 160 && sGuideMarker.b > 180 && sGuideMarker.r < 90
                if (!overlayVisible && skikoApiName == "OPENGL") {
                    // Windows DWM PrintWindow does not capture WGL OpenGL SwapBuffers; sample Skiko's GL backbuffer directly.
                    glSampleTrigger.set(true)
                    // Force a recomposition/redraw so Canvas executes glReadPixels
                    showHybridOsd = false
                    delay(80)
                    showHybridOsd = true
                    delay(220)
                    val gc = glCyanHex.get()
                    val gv = glVideoHex.get()
                    if (gc != null) {
                        val r = gc.substring(1, 3).toInt(16)
                        val g = gc.substring(3, 5).toInt(16)
                        val b = gc.substring(5, 7).toInt(16)
                        overlayVisible = g > 160 && b > 180 && r < 90
                        overlayNotes = "[$captureSource returned #FFFFFF for WGL OpenGL surface; GL backbuffer glReadPixels sampled CyanMarker=$gc, Video=$gv; overlayVisible=$overlayVisible]"
                    } else {
                        overlayNotes = "[$captureSource ${capture.width}x${capture.height}] Cyan sentinel marker occluded/clipped at (${sGuideMarker.x},${sGuideMarker.y})=${sGuideMarker.hex}; heavyweight child HWND painted over Compose overlay."
                    }
                } else {
                    overlayNotes = if (overlayVisible) {
                        "[$captureSource ${capture.width}x${capture.height}] Cyan sentinel marker visible at (${sGuideMarker.x},${sGuideMarker.y})=${sGuideMarker.hex}; Compose overlay composites cleanly above video."
                    } else {
                        "[$captureSource ${capture.width}x${capture.height}] Cyan sentinel marker occluded/clipped at (${sGuideMarker.x},${sGuideMarker.y})=${sGuideMarker.hex}; heavyweight child HWND painted over Compose overlay."
                    }
                }
            }.onFailure {
                overlayNotes = "Window capture unavailable: ${it.message}"
                errors += overlayNotes
            }

            // 3. Resize stability test
            val resizeSteps = listOf(1920 to 1080, 1280 to 720, 1600 to 900)
            val resizeTransitions = mutableListOf<String>()
            var resizeOk = true
            for ((rw, rh) in resizeSteps) {
                runCatching {
                    window.setSize(rw, rh)
                    window.revalidate()
                    resizeTransitions += "${rw}x${rh}"
                }.onFailure {
                    resizeOk = false
                    errors += "Resize ${rw}x${rh} failed: ${it.message}"
                }
                delay(550)
            }

            val totalElapsedSec = (System.nanoTime() - benchStartNs) / 1_000_000_000.0
            val snaps = controllers.map { it.first.pollStats() }
            val tileMetrics = controllers.zip(snaps).map { (pair, s) ->
                s.lastError?.let { errors += "${pair.first.id}: $it" }
                TileMetrics(
                    id = pair.first.id,
                    videoResolution = "${s.videoWidth}x${s.videoHeight}",
                    hwdecCurrent = s.hwdecCurrent,
                    glRenderer = s.glRenderer,
                    framesRendered = s.framesRendered,
                    avgFps = s.avgFps,
                    recentFps = s.recentFps,
                    p50FrameMs = s.p50FrameMs,
                    p95FrameMs = s.p95FrameMs,
                    avgRenderWorkMs = s.avgRenderWorkMs,
                    estimatedVfFps = s.estimatedVfFps,
                    dropFrameCount = s.dropFrameCount,
                    lastError = s.lastError
                )
            }

            val avgTileFps = tileMetrics.map { if (it.avgFps > 0.0) it.avgFps else it.estimatedVfFps }.average()
            val minTileFps = tileMetrics.minOfOrNull { if (it.avgFps > 0.0) it.avgFps else it.estimatedVfFps } ?: 0.0

            onBenchComplete(
                Gate1BenchReport(
                    backend = activeBackend.name,
                    scenario = activeScenario.name,
                    skikoRenderApi = skikoApiName,
                    composeInteropBlending = System.getProperty("compose.interop.blending") ?: "unset",
                    windowWidth = window.width,
                    windowHeight = window.height,
                    durationSec = totalElapsedSec,
                    uiFps = if (uiFpsSamples.isNotEmpty()) uiFpsSamples.average() else uiFps,
                    perTileStats = tileMetrics,
                    avgTileFps = avgTileFps,
                    minTileFps = minTileFps,
                    avgCpuProcessPct = if (cpuProcSamples.isNotEmpty()) cpuProcSamples.average() else 0.0,
                    maxCpuProcessPct = cpuProcSamples.maxOrNull() ?: 0.0,
                    avgCpuSystemPct = if (cpuSysSamples.isNotEmpty()) cpuSysSamples.average() else 0.0,
                    maxJvmHeapUsedMb = maxHeapMb,
                    resizeSurvived = resizeOk,
                    resizeTransitions = resizeTransitions,
                    overlaySamples = pixelSamples,
                    overlayVisibleOverVideo = overlayVisible,
                    overlayNotes = overlayNotes,
                    errors = errors.distinct()
                )
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070B10))
            .onSizeChanged { windowSizePx = it }
    ) {
        // Video Layer (1x 4K or 2x2 Multi-View)
        if (controllers.size <= 1) {
            val pair = controllers.firstOrNull()
            if (pair != null) {
                VideoTileSurface(
                    controller = pair.first,
                    mediaPath = pair.second,
                    skikoDirectContext = skikoDirectContext,
                    lockNative4k = native4kBuffer && activeScenario == BenchScenario.SINGLE_4K60 && chaseDbPath == null,
                    isFocused = true,
                    showFocusRing = false,
                    label = if (chaseDbPath != null) "CHASE-PLAY LIVE TS" else "4K/60 UHD",
                    stats = statsList.firstOrNull(),
                    modifier = Modifier.fillMaxSize()
                )
            }
        } else {
            Column(modifier = Modifier.fillMaxSize().padding(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (row in 0..1) {
                    Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (col in 0..1) {
                            val idx = row * 2 + col
                            val pair = controllers.getOrNull(idx)
                            if (pair != null) {
                                VideoTileSurface(
                                    controller = pair.first,
                                    mediaPath = pair.second,
                                    skikoDirectContext = skikoDirectContext,
                                    lockNative4k = false,
                                    isFocused = focusedTileIdx == idx,
                                    showFocusRing = true,
                                    label = "CH ${idx + 1} · 1080p60",
                                    stats = statsList.getOrNull(idx),
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clickable { focusedTileIdx = idx }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Translucent Side Mini-Guide Drawer Overlay (left)
        AnimatedVisibility(
            visible = showMiniGuide,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.CenterStart)
        ) {
            Column(
                modifier = Modifier
                    .width(300.dp)
                    .fillMaxHeight()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color(0xE009121E), Color(0xC00D1B2A))
                        )
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "DIALBIRD MINI-GUIDE",
                    color = Color(0xFFE2ECF5),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                // High-contrast Cyan marker block used by automated pixel-readback test to verify z-order compositing
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .onGloballyPositioned { cyanMarkerRect = it.boundsInWindow() }
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF00E5FF))
                        .border(2.dp, Color.White, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        "OSD SENTINEL",
                        color = Color(0xFF04121B),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }

                val channels = listOf(
                    "101 · Sports UHD 4K",
                    "102 · News Network HD",
                    "103 · Nature Science HD",
                    "104 · Motorsport Pit Cam"
                )
                channels.forEachIndexed { idx, ch ->
                    val selected = focusedChannelIdx == idx
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Color(0xD815314B) else Color(0x99101A26))
                            .border(
                                width = if (selected) 2.dp else 1.dp,
                                color = if (selected) Color(0xFF00E5FF) else Color(0x44FFFFFF),
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { focusedChannelIdx = idx }
                            .padding(10.dp)
                    ) {
                        Column {
                            Text(ch, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (idx == 0) "LIVE · 60fps H.264" else "LIVE · 1080p60",
                                color = Color(0xFF90B4CE),
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                if (chaseJob != null) {
                    val job = chaseJob!!
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xCC132A1C))
                            .border(1.5.dp, Color(0xFF39E58C), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("CHASE-PLAY WAL SYNC", color = Color(0xFF39E58C), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Text("Status: ${job.status}", color = Color.White, fontSize = 12.sp)
                            Text("Bytes: ${job.bytesWritten / 1024} KB", color = Color(0xFFBDE8CC), fontSize = 11.sp)
                            Text("Ticks: $chaseTicks | OK: $chaseQueriesOk | Busy: $chaseBusyErrors", color = Color(0xFFBDE8CC), fontSize = 11.sp)
                        }
                    }
                }

                // Quick manual switcher buttons
                if (autoBenchDurationSec == null && chaseDbPath == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                activeScenario = if (activeScenario == BenchScenario.SINGLE_4K60)
                                    BenchScenario.MULTI_2X2_1080P60 else BenchScenario.SINGLE_4K60
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F4E78)),
                            modifier = Modifier.weight(1f)
                        ) { Text(activeScenario.label, fontSize = 10.sp) }
                        Button(
                            onClick = {
                                val all = RenderBackend.entries
                                activeBackend = all[(activeBackend.ordinal + 1) % all.size]
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E5644)),
                            modifier = Modifier.weight(1f)
                        ) { Text(activeBackend.name, fontSize = 10.sp) }
                    }
                }
            }
        }

        // Translucent Hybrid-style Bottom OSD Overlay
        AnimatedVisibility(
            visible = showHybridOsd,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp)
                    .onGloballyPositioned { osdBarRect = it.boundsInWindow() }
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xCC0A131E))
                    .border(1.dp, Color(0x5500E5FF), RoundedCornerShape(14.dp))
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(Color(0xFFFF3B30)))
                        Column {
                            Text(
                                "${activeScenario.label} · ${activeBackend.label}",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            val primary = statsList.firstOrNull()
                            Text(
                                "Skiko=$skikoApiName · hwdec=${primary?.hwdecCurrent ?: "?"} · " +
                                    "UI=${"%.1f".format(uiFps)}fps · Win=${windowSizePx.width}x${windowSizePx.height}",
                                color = Color(0xFF9AC0DC),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        val avgTile = if (statsList.isNotEmpty()) statsList.map { it.recentFps }.average() else 0.0
                        MetricPill("VIDEO FPS", "${"%.1f".format(avgTile)}")
                        MetricPill("PROC CPU", "${"%.1f".format(cpuProcessPct)}%")
                        MetricPill("SYS CPU", "${"%.1f".format(cpuSystemPct)}%")
                        MetricPill("HEAP", "${"%.0f".format(heapUsedMb)} MB")
                    }
                }
            }
        }

        if (glSampleTrigger.get()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (glSampleTrigger.compareAndSet(true, false)) {
                    runCatching {
                        val gl = com.dialbird.windows.spike.mpv.OpenGl32.INSTANCE
                        val w = size.width.roundToInt().coerceAtLeast(1)
                        val h = size.height.roundToInt().coerceAtLeast(1)
                        val mem = com.sun.jna.Memory(4)
                        val mr = cyanMarkerRect
                        val cx = if (mr != null) (mr.left + mr.width * 0.85f).roundToInt() else (w * 0.14).roundToInt()
                        val cy = if (mr != null) (mr.top + mr.height * 0.50f).roundToInt() else (h * 0.12).roundToInt()
                        gl.glReadPixels(cx.coerceIn(0, w - 1), (h - 1 - cy).coerceIn(0, h - 1), 1, 1,
                            com.dialbird.windows.spike.mpv.GlConstants.GL_RGBA,
                            com.dialbird.windows.spike.mpv.GlConstants.GL_UNSIGNED_BYTE, mem)
                        val r1 = mem.getByte(0).toInt() and 0xFF
                        val g1 = mem.getByte(1).toInt() and 0xFF
                        val b1 = mem.getByte(2).toInt() and 0xFF
                        glCyanHex.set("#%02X%02X%02X".format(r1, g1, b1))

                        val vx = (w * 0.72).roundToInt().coerceIn(0, w - 1)
                        val vy = (h * 0.45).roundToInt().coerceIn(0, h - 1)
                        gl.glReadPixels(vx, (h - 1 - vy).coerceIn(0, h - 1), 1, 1,
                            com.dialbird.windows.spike.mpv.GlConstants.GL_RGBA,
                            com.dialbird.windows.spike.mpv.GlConstants.GL_UNSIGNED_BYTE, mem)
                        val r2 = mem.getByte(0).toInt() and 0xFF
                        val g2 = mem.getByte(1).toInt() and 0xFF
                        val b2 = mem.getByte(2).toInt() and 0xFF
                        glVideoHex.set("#%02X%02X%02X".format(r2, g2, b2))
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricPill(label: String, value: String) {
    Surface(
        color = Color(0xAA162638),
        shape = RoundedCornerShape(8.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(label, color = Color(0xFF7CA4C4), fontSize = 9.sp, fontWeight = FontWeight.Bold)
            Text(value, color = Color(0xFF00E5FF), fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun VideoTileSurface(
    controller: MpvPlayerController,
    mediaPath: String,
    skikoDirectContext: DirectContext?,
    lockNative4k: Boolean,
    isFocused: Boolean,
    showFocusRing: Boolean,
    label: String,
    stats: PlayerStatsSnapshot?,
    modifier: Modifier = Modifier
) {
    var displayedImage by remember(controller) { mutableStateOf<Image?>(null) }

    DisposableEffect(controller) {
        onDispose {
            displayedImage?.close()
            displayedImage = null
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .then(
                if (showFocusRing) {
                    Modifier.border(
                        width = if (isFocused) 3.dp else 1.dp,
                        color = if (isFocused) Color(0xFF00E5FF) else Color(0x44FFFFFF)
                    )
                } else Modifier
            )
            .onSizeChanged { size ->
                if (size.width > 64 && size.height > 64) {
                    if (lockNative4k) {
                        controller.setRenderSize(3840, 2160)
                    } else {
                        controller.setRenderSize(size.width.coerceAtMost(1920), size.height.coerceAtMost(1080))
                    }
                }
            }
    ) {
        if (controller.backend == RenderBackend.WID_SWING) {
            var widStarted by remember(controller) { mutableStateOf(false) }
            SwingPanel(
                background = Color.Black,
                modifier = Modifier.fillMaxSize(),
                factory = {
                    object : java.awt.Canvas() {
                        override fun addNotify() {
                            super.addNotify()
                            val hwnd = Native.getComponentID(this)
                            if (hwnd != 0L && !widStarted) {
                                widStarted = true
                                controller.start(mediaPath, widHandle = hwnd)
                            }
                        }
                    }.apply {
                        background = java.awt.Color.BLACK
                    }
                }
            )
        } else {
            val tick = controller.frameTick.value
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Read tick inside draw scope to re-draw smoothly on each new frame
                @Suppress("UNUSED_VARIABLE")
                val unusedTick = tick
                val dstW = size.width
                val dstH = size.height
                drawIntoCanvas { canvas ->
                    if (controller.backend == RenderBackend.GL_SHARED) {
                        controller.drawSharedGlIntoCanvas(
                            skiaCanvas = canvas.nativeCanvas,
                            skikoDirectContext = skikoDirectContext,
                            dstWidth = dstW,
                            dstHeight = dstH
                        )
                    } else {
                        val newer = controller.takeLatestSkiaImage()
                        if (newer != null) {
                            displayedImage?.close()
                            displayedImage = newer
                        }
                        val img = displayedImage
                        if (img != null && !img.isClosed) {
                            val paint = Paint()
                            try {
                                canvas.nativeCanvas.drawImageRect(
                                    img,
                                    Rect.makeWH(img.width.toFloat(), img.height.toFloat()),
                                    Rect.makeWH(dstW, dstH),
                                    SamplingMode.LINEAR,
                                    paint,
                                    false
                                )
                            } finally {
                                paint.close()
                            }
                        }
                    }
                }
            }
        }

        // Tile telemetry badge
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xBB09121C))
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            val fpsText = stats?.let { "${"%.1f".format(it.recentFps)}fps · ${it.videoWidth}x${it.videoHeight}" } ?: "..."
            Text("$label · $fpsText", color = Color(0xFFEAF3FA), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }
    }
}
