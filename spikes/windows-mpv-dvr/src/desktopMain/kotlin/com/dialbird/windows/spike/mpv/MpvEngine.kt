package com.dialbird.windows.spike.mpv

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.platform.win32.WinDef.HGLRC
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.roundToInt

enum class RenderBackend(val label: String) {
    SW("Approach A1: mpv SW -> Skia Canvas"),
    GL_PBO("Approach A2: mpv OpenGL FBO + Async PBO -> Skia Canvas"),
    GL_SHARED("Approach A3: mpv OpenGL Shared Texture -> Skia GL Canvas"),
    WID_SWING("Approach B: SwingPanel + wid HWND")
}

data class PlayerStatsSnapshot(
    val framesRendered: Long = 0,
    val recentFps: Double = 0.0,
    val avgFps: Double = 0.0,
    val p50FrameMs: Double = 0.0,
    val p95FrameMs: Double = 0.0,
    val avgRenderWorkMs: Double = 0.0,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val hwdecCurrent: String = "none",
    val estimatedVfFps: Double = 0.0,
    val dropFrameCount: Long = 0,
    val glRenderer: String = "",
    val timePosSec: Double = 0.0,
    val lastError: String? = null
)

class MpvFrameTracker {
    private val lock = Any()
    private val totalFrames = AtomicLong(0)
    private var startNs = 0L
    private val recentTimestampsNs = ArrayDeque<Long>(160)
    private val frameIntervalsMs = ArrayDeque<Double>(512)
    private val renderWorkSamplesMs = ArrayDeque<Double>(256)
    private var lastFrameNs = 0L

    fun recordFrame(workMs: Double) {
        val now = System.nanoTime()
        synchronized(lock) {
            if (startNs == 0L) startNs = now
            if (lastFrameNs != 0L) {
                val intervalMs = (now - lastFrameNs) / 1_000_000.0
                if (frameIntervalsMs.size >= 512) frameIntervalsMs.removeFirst()
                frameIntervalsMs.addLast(intervalMs)
            }
            lastFrameNs = now
            totalFrames.incrementAndGet()
            recentTimestampsNs.addLast(now)
            val cutoff = now - 1_500_000_000L
            while (recentTimestampsNs.isNotEmpty() && recentTimestampsNs.first() < cutoff) {
                recentTimestampsNs.removeFirst()
            }
            if (renderWorkSamplesMs.size >= 256) renderWorkSamplesMs.removeFirst()
            renderWorkSamplesMs.addLast(workMs)
        }
    }

    fun reset() {
        synchronized(lock) {
            totalFrames.set(0)
            startNs = 0L
            lastFrameNs = 0L
            recentTimestampsNs.clear()
            frameIntervalsMs.clear()
            renderWorkSamplesMs.clear()
        }
    }

    fun snapshot(
        videoW: Int,
        videoH: Int,
        hwdec: String,
        vfFps: Double,
        dropCount: Long,
        glRenderer: String,
        timePosSec: Double,
        lastError: String?
    ): PlayerStatsSnapshot {
        synchronized(lock) {
            val now = System.nanoTime()
            val count = totalFrames.get()
            val elapsedSec = if (startNs > 0L) (now - startNs) / 1_000_000_000.0 else 0.0
            val avgFps = if (elapsedSec > 0.2 && count > 1) (count - 1) / elapsedSec else 0.0
            val recentFps = if (recentTimestampsNs.size >= 2) {
                val spanSec = (recentTimestampsNs.last() - recentTimestampsNs.first()) / 1_000_000_000.0
                if (spanSec > 0.05) (recentTimestampsNs.size - 1) / spanSec else 0.0
            } else {
                0.0
            }
            val sortedIntervals = frameIntervalsMs.sorted()
            val p50 = if (sortedIntervals.isNotEmpty()) sortedIntervals[(sortedIntervals.size * 0.50).toInt().coerceIn(sortedIntervals.indices)] else 0.0
            val p95 = if (sortedIntervals.isNotEmpty()) sortedIntervals[(sortedIntervals.size * 0.95).toInt().coerceIn(sortedIntervals.indices)] else 0.0
            val avgWork = if (renderWorkSamplesMs.isNotEmpty()) renderWorkSamplesMs.average() else 0.0
            return PlayerStatsSnapshot(
                framesRendered = count,
                recentFps = recentFps,
                avgFps = avgFps,
                p50FrameMs = p50,
                p95FrameMs = p95,
                avgRenderWorkMs = avgWork,
                videoWidth = videoW,
                videoHeight = videoH,
                hwdecCurrent = hwdec,
                estimatedVfFps = vfFps,
                dropFrameCount = dropCount,
                glRenderer = glRenderer,
                timePosSec = timePosSec,
                lastError = lastError
            )
        }
    }
}

class MpvPlayerController(
    val id: String,
    val backend: RenderBackend,
    private val initialWidth: Int,
    private val initialHeight: Int,
    private val muteAudio: Boolean = true,
    private val hwdecOption: String = "auto-copy",
    private val loopFile: Boolean = true
) : Closeable {
    private val mpv = LibMpvLoader.load()
    private val running = AtomicBoolean(true)
    private val renderLock = ReentrantLock()
    private val renderCondition = renderCondition()

    private fun renderCondition() = renderLock.newCondition()

    private val desiredWidth = AtomicInteger(max(64, initialWidth))
    private val desiredHeight = AtomicInteger(max(64, initialHeight))

    @Volatile private var mpvHandle: Pointer? = null
    @Volatile private var renderCtx: Pointer? = null
    @Volatile private var eventThread: Thread? = null
    @Volatile private var renderThread: Thread? = null

    // Prevent JNA callbacks from being garbage-collected
    private var updateCbRef: MpvRenderUpdateFn? = null
    private var getProcCbRef: MpvGetProcAddressFn? = null

    // Frame publication for SW / GL_PBO
    private val pendingSkiaImage = AtomicReference<Image?>(null)
    val frameTick: MutableState<Long> = mutableStateOf(0L)

    // Shared GL texture state for GL_SHARED
    private val sharedTextureLock = Any()
    @Volatile private var sharedWglReady = false
    @Volatile private var sharedReadyTexId = 0
    @Volatile private var sharedReadyW = 0
    @Volatile private var sharedReadyH = 0
    @Volatile private var sharedGlInitRequested = false
    @Volatile private var skikoContextHandle: HGLRC? = null
    private val glSharedSurfaceCache = GlSharedDrawHelper()

    // Cached mpv stats updated on event thread
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var hwdecCurrent = "none"
    @Volatile private var vfFps = 0.0
    @Volatile private var dropFrames = 0L
    @Volatile private var glRenderer = ""
    @Volatile private var timePosSec = 0.0
    @Volatile private var lastError: String? = null
    @Volatile private var widHwnd: Long = 0L
    @Volatile private var currentMediaPath: String? = null

    val tracker = MpvFrameTracker()

    fun setRenderSize(width: Int, height: Int) {
        val w = width.coerceIn(128, 3840)
        val h = height.coerceIn(128, 2160)
        desiredWidth.set(w)
        desiredHeight.set(h)
    }

    fun start(mediaPath: String, widHandle: Long = 0L) {
        currentMediaPath = mediaPath
        widHwnd = widHandle
        val ctx = mpv.mpv_create() ?: error("mpv_create returned null")
        mpvHandle = ctx

        mpv.mpv_set_option_string(ctx, "idle", "yes")
        mpv.mpv_set_option_string(ctx, "keep-open", "yes")
        mpv.mpv_set_option_string(ctx, "loop-file", if (loopFile) "inf" else "no")
        mpv.mpv_set_option_string(ctx, "osc", "no")
        mpv.mpv_set_option_string(ctx, "osd-level", "0")
        mpv.mpv_set_option_string(ctx, "input-default-bindings", "no")
        mpv.mpv_set_option_string(ctx, "input-vo-keyboard", "no")
        mpv.mpv_set_option_string(ctx, "video-sync", "audio")
        if (muteAudio) {
            mpv.mpv_set_option_string(ctx, "ao", "null")
            mpv.mpv_set_option_string(ctx, "mute", "yes")
        }

        when (backend) {
            RenderBackend.WID_SWING -> {
                require(widHandle != 0L) { "WID_SWING requires non-zero HWND" }
                mpv.setInt64Option(ctx, "wid", widHandle)
                mpv.mpv_set_option_string(ctx, "vo", "gpu")
                mpv.mpv_set_option_string(ctx, "hwdec", if (hwdecOption == "auto-copy") "d3d11va" else hwdecOption)
            }
            RenderBackend.SW -> {
                mpv.mpv_set_option_string(ctx, "vo", "libmpv")
                mpv.mpv_set_option_string(ctx, "hwdec", hwdecOption)
                mpv.mpv_set_option_string(ctx, "sw-fast", "yes")
            }
            RenderBackend.GL_PBO, RenderBackend.GL_SHARED -> {
                mpv.mpv_set_option_string(ctx, "vo", "libmpv")
                mpv.mpv_set_option_string(ctx, "hwdec", hwdecOption)
                mpv.mpv_set_option_string(ctx, "vd-lavc-dr", "yes")
            }
        }

        mpv.mpv_request_log_messages(ctx, "warn")
        mpv.checkErr(mpv.mpv_initialize(ctx), "mpv_initialize")

        startEventLoop(ctx)

        when (backend) {
            RenderBackend.SW -> startSwRenderLoop(ctx, mediaPath)
            RenderBackend.GL_PBO -> startGlPboRenderLoop(ctx, mediaPath)
            RenderBackend.GL_SHARED -> {
                // Render context and media load are triggered once Compose GL draw supplies Skiko's HGLRC.
                currentMediaPath = mediaPath
            }
            RenderBackend.WID_SWING -> loadMedia(ctx, mediaPath)
        }
    }

    fun loadMedia(ctx: Pointer? = mpvHandle, mediaPath: String) {
        val h = ctx ?: return
        currentMediaPath = mediaPath
        val args = StringArray(arrayOf("loadfile", mediaPath, "replace", null))
        val rc = mpv.mpv_command(h, args)
        if (rc < 0) {
            lastError = "loadfile failed: ${mpv.mpv_error_string(rc)}"
        }
    }

    fun pollStats(): PlayerStatsSnapshot {
        val h = mpvHandle
        if (h != null && running.get()) {
            mpv.getLongProp(h, "width")?.let { if (it > 0) videoW = it.toInt() }
            mpv.getLongProp(h, "height")?.let { if (it > 0) videoH = it.toInt() }
            mpv.getStringProp(h, "hwdec-current")?.let { hwdecCurrent = it }
            mpv.getDoubleProp(h, "estimated-vf-fps")?.let { vfFps = it }
            mpv.getLongProp(h, "frame-drop-count")?.let { dropFrames = it }
            mpv.getDoubleProp(h, "time-pos")?.let { timePosSec = it }
        }
        return tracker.snapshot(
            videoW = videoW,
            videoH = videoH,
            hwdec = hwdecCurrent,
            vfFps = vfFps,
            dropCount = dropFrames,
            glRenderer = glRenderer,
            timePosSec = timePosSec,
            lastError = lastError
        )
    }

    /**
     * Called on Compose UI thread when drawing Approach A1/A2/A3.
     */
    fun takeLatestSkiaImage(): Image? = pendingSkiaImage.getAndSet(null)

    /**
     * Called on Compose UI draw thread (with Skiko OpenGL context current) for Approach A3.
     */
    fun drawSharedGlIntoCanvas(
        skiaCanvas: org.jetbrains.skia.Canvas,
        skikoDirectContext: DirectContext?,
        dstWidth: Float,
        dstHeight: Float
    ) {
        val activeHglrc = OpenGl32.INSTANCE.wglGetCurrentContext()
        if (activeHglrc == null) {
            lastError = "Skiko is not using OpenGL (no active HGLRC); run with -Dskiko.renderApi=OPENGL"
            return
        }
        if (!sharedGlInitRequested) {
            sharedGlInitRequested = true
            skikoContextHandle = activeHglrc
            val ctx = mpvHandle
            val media = currentMediaPath
            if (ctx != null && media != null) {
                runCatching {
                    val sharedWgl = OffscreenWglContext.create(shareWith = activeHglrc)
                    startGlSharedRenderLoop(ctx, media, sharedWgl)
                }.onFailure {
                    lastError = "OffscreenWglContext shareWith failed: ${it.message}"
                }
            }
        }
        val texId: Int
        val texW: Int
        val texH: Int
        synchronized(sharedTextureLock) {
            texId = sharedReadyTexId
            texW = sharedReadyW
            texH = sharedReadyH
        }
        if (texId <= 0 || texW <= 0 || texH <= 0) return

        glSharedSurfaceCache.drawSharedTexture(
            skiaCanvas = skiaCanvas,
            skikoDirectContext = skikoDirectContext,
            sharedTexId = texId,
            texW = texW,
            texH = texH,
            dstW = dstWidth,
            dstH = dstHeight
        )
    }

    private fun startEventLoop(ctx: Pointer) {
        val t = Thread({
            while (running.get()) {
                val evPtr = mpv.mpv_wait_event(ctx, 0.05)
                val ev = MpvEvent(evPtr)
                when (ev.event_id) {
                    MpvConstants.MPV_EVENT_NONE -> Unit
                    MpvConstants.MPV_EVENT_SHUTDOWN -> running.set(false)
                    MpvConstants.MPV_EVENT_LOG_MESSAGE -> {
                        ev.data?.let { dataPtr ->
                            val log = MpvEventLogMessage(dataPtr)
                            val msg = log.text?.getString(0, "UTF-8")?.trim().orEmpty()
                            if (log.log_level <= 20 && msg.isNotEmpty()) {
                                lastError = "[${log.prefix?.getString(0, "UTF-8")}] $msg"
                            }
                        }
                    }
                    MpvConstants.MPV_EVENT_VIDEO_RECONFIG, MpvConstants.MPV_EVENT_FILE_LOADED -> {
                        mpv.getLongProp(ctx, "width")?.let { if (it > 0) videoW = it.toInt() }
                        mpv.getLongProp(ctx, "height")?.let { if (it > 0) videoH = it.toInt() }
                        mpv.getStringProp(ctx, "hwdec-current")?.let { hwdecCurrent = it }
                    }
                }
            }
        }, "mpv-events-$id").apply { isDaemon = true }
        eventThread = t
        t.start()
    }

    private fun startSwRenderLoop(ctx: Pointer, mediaPath: String) {
        val t = Thread({
            val apiTypeMem = cStringMemory(MPV_RENDER_API_TYPE_SW_STR)
            val params = MpvRenderParam().toArray(2) as Array<MpvRenderParam>
            params[0].type = MpvConstants.MPV_RENDER_PARAM_API_TYPE
            params[0].data = apiTypeMem
            params[1].type = MpvConstants.MPV_RENDER_PARAM_INVALID
            params[1].data = null

            val rCtxRef = PointerByReference()
            val rc = mpv.mpv_render_context_create(rCtxRef, ctx, params[0])
            if (rc < 0) {
                lastError = "mpv_render_context_create(sw) failed: ${mpv.mpv_error_string(rc)}"
                return@Thread
            }
            val rCtx = rCtxRef.value
            renderCtx = rCtx

            val cb = MpvRenderUpdateFn { _ ->
                renderLock.withLock { renderCondition.signal() }
            }
            updateCbRef = cb
            mpv.mpv_render_context_set_update_callback(rCtx, cb, null)

            loadMedia(ctx, mediaPath)

            val swFormatMem = cStringMemory("bgr0")
            val sizeMem = Memory(8)
            val strideMem = Memory(8)
            val renderParams = MpvRenderParam().toArray(5) as Array<MpvRenderParam>
            renderParams[0].type = MpvConstants.MPV_RENDER_PARAM_SW_SIZE
            renderParams[0].data = sizeMem
            renderParams[1].type = MpvConstants.MPV_RENDER_PARAM_SW_FORMAT
            renderParams[1].data = swFormatMem
            renderParams[2].type = MpvConstants.MPV_RENDER_PARAM_SW_STRIDE
            renderParams[2].data = strideMem
            renderParams[3].type = MpvConstants.MPV_RENDER_PARAM_SW_POINTER
            renderParams[4].type = MpvConstants.MPV_RENDER_PARAM_INVALID
            renderParams[4].data = null

            var allocW = 0
            var allocH = 0
            var stride = 0
            var rawPixelMem: Memory? = null
            var alignedPtr: Pointer? = null
            var byteArray = ByteArray(0)

            try {
                while (running.get()) {
                    renderLock.withLock {
                        renderCondition.await(30, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    if (!running.get()) break

                    val flags = mpv.mpv_render_context_update(rCtx)
                    if ((flags and MpvConstants.MPV_RENDER_UPDATE_FRAME) == 0L) continue

                    val w = desiredWidth.get()
                    val h = desiredHeight.get()
                    if (w != allocW || h != allocH || rawPixelMem == null) {
                        allocW = w
                        allocH = h
                        stride = ((w * 4 + 63) / 64) * 64
                        val totalBytes = stride.toLong() * h.toLong() + 64L
                        val mem = Memory(totalBytes)
                        val baseAddr = Pointer.nativeValue(mem)
                        val alignedAddr = (baseAddr + 63L) and -64L
                        rawPixelMem = mem
                        alignedPtr = Pointer(alignedAddr)
                        byteArray = ByteArray(stride * h)
                    }

                    sizeMem.setInt(0, allocW)
                    sizeMem.setInt(4, allocH)
                    strideMem.setLong(0, stride.toLong())
                    renderParams[3].data = alignedPtr

                    val t0 = System.nanoTime()
                    val rrc = mpv.mpv_render_context_render(rCtx, renderParams[0])
                    if (rrc < 0) {
                        lastError = "mpv_render_context_render(sw) error: ${mpv.mpv_error_string(rrc)}"
                        continue
                    }

                    alignedPtr!!.read(0, byteArray, 0, stride * allocH)
                    val imgInfo = ImageInfo(allocW, allocH, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
                    val img = Image.makeRaster(imgInfo, byteArray, stride)
                    val workMs = (System.nanoTime() - t0) / 1_000_000.0
                    mpv.mpv_render_context_report_swap(rCtx)

                    val droppedOld = pendingSkiaImage.getAndSet(img)
                    droppedOld?.close()
                    tracker.recordFrame(workMs)
                    frameTick.value = frameTick.value + 1L
                }
            } finally {
                mpv.mpv_render_context_set_update_callback(rCtx, null, null)
                mpv.mpv_render_context_free(rCtx)
                renderCtx = null
            }
        }, "mpv-sw-render-$id").apply { isDaemon = true }
        renderThread = t
        t.start()
    }

    private fun startGlPboRenderLoop(ctx: Pointer, mediaPath: String) {
        val t = Thread({
            val wgl = OffscreenWglContext.create()
            if (!wgl.makeCurrent()) {
                lastError = "wglMakeCurrent failed on GL_PBO thread"
                wgl.dispose()
                return@Thread
            }
            glRenderer = wgl.rendererString()
            val gl = OpenGl32.INSTANCE
            val glExt = GlExtProcs { wgl.resolveGlProc(it) }

            val apiTypeMem = cStringMemory(MpvConstants.MPV_RENDER_API_TYPE_OPENGL)
            val glInit = MpvOpenGlInitParams()
            val procCb = MpvGetProcAddressFn { _, name ->
                if (name == null) null else wgl.resolveGlProc(name)
            }
            getProcCbRef = procCb
            glInit.get_proc_address = procCb
            glInit.get_proc_address_ctx = null
            glInit.write()

            val advMem = Memory(4).apply { setInt(0, 1) }
            val params = MpvRenderParam().toArray(4) as Array<MpvRenderParam>
            params[0].type = MpvConstants.MPV_RENDER_PARAM_API_TYPE
            params[0].data = apiTypeMem
            params[1].type = MpvConstants.MPV_RENDER_PARAM_OPENGL_INIT_PARAMS
            params[1].data = glInit.pointer
            params[2].type = MpvConstants.MPV_RENDER_PARAM_ADVANCED_CONTROL
            params[2].data = advMem
            params[3].type = MpvConstants.MPV_RENDER_PARAM_INVALID
            params[3].data = null

            val rCtxRef = PointerByReference()
            val rc = mpv.mpv_render_context_create(rCtxRef, ctx, params[0])
            if (rc < 0) {
                lastError = "mpv_render_context_create(opengl) failed: ${mpv.mpv_error_string(rc)}"
                wgl.dispose()
                return@Thread
            }
            val rCtx = rCtxRef.value
            renderCtx = rCtx

            val cb = MpvRenderUpdateFn { _ ->
                renderLock.withLock { renderCondition.signal() }
            }
            updateCbRef = cb
            mpv.mpv_render_context_set_update_callback(rCtx, cb, null)

            loadMedia(ctx, mediaPath)

            val fboStruct = MpvOpenGlFbo()
            val flipYMem = Memory(4).apply { setInt(0, 1) }
            val renderParams = MpvRenderParam().toArray(3) as Array<MpvRenderParam>
            renderParams[0].type = MpvConstants.MPV_RENDER_PARAM_OPENGL_FBO
            renderParams[0].data = fboStruct.pointer
            renderParams[1].type = MpvConstants.MPV_RENDER_PARAM_FLIP_Y
            renderParams[1].data = flipYMem
            renderParams[2].type = MpvConstants.MPV_RENDER_PARAM_INVALID
            renderParams[2].data = null

            var curW = 0
            var curH = 0
            var fboId = 0
            var texId = 0
            val pboIds = intArrayOf(0, 0)
            var pboIdx = 0
            var pboPrimed = false
            var byteArray = ByteArray(0)

            fun destroyTargets() {
                if (fboId != 0) {
                    glExt.glDeleteFramebuffer(fboId)
                    fboId = 0
                }
                if (texId != 0) {
                    gl.glDeleteTextures(1, intArrayOf(texId))
                    texId = 0
                }
                for (i in 0..1) {
                    if (pboIds[i] != 0) {
                        glExt.glDeleteBuffer(pboIds[i])
                        pboIds[i] = 0
                    }
                }
                pboPrimed = false
            }

            fun ensureTargets(w: Int, h: Int) {
                if (w == curW && h == curH && fboId != 0) return
                destroyTargets()
                curW = w
                curH = h
                val texArr = IntArray(1)
                gl.glGenTextures(1, texArr)
                texId = texArr[0]
                gl.glBindTexture(GlConstants.GL_TEXTURE_2D, texId)
                gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MIN_FILTER, GlConstants.GL_LINEAR)
                gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MAG_FILTER, GlConstants.GL_LINEAR)
                gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_CLAMP_TO_EDGE)
                gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_CLAMP_TO_EDGE)
                gl.glTexImage2D(
                    GlConstants.GL_TEXTURE_2D, 0, GlConstants.GL_RGBA8,
                    w, h, 0, GlConstants.GL_BGRA, GlConstants.GL_UNSIGNED_BYTE, null
                )
                gl.glBindTexture(GlConstants.GL_TEXTURE_2D, 0)

                fboId = glExt.glGenFramebuffer()
                glExt.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, fboId)
                glExt.glFramebufferTexture2D(
                    GlConstants.GL_FRAMEBUFFER, GlConstants.GL_COLOR_ATTACHMENT0,
                    GlConstants.GL_TEXTURE_2D, texId, 0
                )
                val status = glExt.glCheckFramebufferStatus(GlConstants.GL_FRAMEBUFFER)
                glExt.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, 0)
                if (status != GlConstants.GL_FRAMEBUFFER_COMPLETE) {
                    error("FBO incomplete: 0x${status.toString(16)}")
                }

                val byteLen = w.toLong() * h.toLong() * 4L
                for (i in 0..1) {
                    pboIds[i] = glExt.glGenBuffer()
                    glExt.glBindBuffer(GlConstants.GL_PIXEL_PACK_BUFFER, pboIds[i])
                    glExt.glBufferData(GlConstants.GL_PIXEL_PACK_BUFFER, byteLen, null, GlConstants.GL_STREAM_READ)
                }
                glExt.glBindBuffer(GlConstants.GL_PIXEL_PACK_BUFFER, 0)
                byteArray = ByteArray(w * h * 4)
            }

            try {
                while (running.get()) {
                    renderLock.withLock {
                        renderCondition.await(30, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    if (!running.get()) break

                    val flags = mpv.mpv_render_context_update(rCtx)
                    if ((flags and MpvConstants.MPV_RENDER_UPDATE_FRAME) == 0L) continue

                    val w = desiredWidth.get()
                    val h = desiredHeight.get()
                    ensureTargets(w, h)

                    fboStruct.fbo = fboId
                    fboStruct.w = curW
                    fboStruct.h = curH
                    fboStruct.internal_format = GlConstants.GL_RGBA8
                    fboStruct.write()

                    val t0 = System.nanoTime()
                    val rrc = mpv.mpv_render_context_render(rCtx, renderParams[0])
                    if (rrc < 0) {
                        lastError = "mpv_render_context_render(opengl) error: ${mpv.mpv_error_string(rrc)}"
                        continue
                    }

                    // Trigger async DMA readback into current PBO
                    val writePbo = pboIds[pboIdx]
                    val readPbo = pboIds[1 - pboIdx]
                    glExt.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, fboId)
                    glExt.glBindBuffer(GlConstants.GL_PIXEL_PACK_BUFFER, writePbo)
                    gl.glReadPixels(0, 0, curW, curH, GlConstants.GL_BGRA, GlConstants.GL_UNSIGNED_BYTE, null)

                    if (pboPrimed) {
                        glExt.glBindBuffer(GlConstants.GL_PIXEL_PACK_BUFFER, readPbo)
                        val mapped = glExt.glMapBuffer(GlConstants.GL_PIXEL_PACK_BUFFER, GlConstants.GL_READ_ONLY)
                        if (mapped != null) {
                            mapped.read(0, byteArray, 0, curW * curH * 4)
                            glExt.glUnmapBuffer(GlConstants.GL_PIXEL_PACK_BUFFER)
                            val imgInfo = ImageInfo(curW, curH, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
                            val img = Image.makeRaster(imgInfo, byteArray, curW * 4)
                            val droppedOld = pendingSkiaImage.getAndSet(img)
                            droppedOld?.close()
                            val workMs = (System.nanoTime() - t0) / 1_000_000.0
                            tracker.recordFrame(workMs)
                            frameTick.value = frameTick.value + 1L
                        }
                    } else {
                        pboPrimed = true
                    }
                    pboIdx = 1 - pboIdx
                    glExt.glBindBuffer(GlConstants.GL_PIXEL_PACK_BUFFER, 0)
                    glExt.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, 0)
                    mpv.mpv_render_context_report_swap(rCtx)
                }
            } finally {
                destroyTargets()
                mpv.mpv_render_context_set_update_callback(rCtx, null, null)
                mpv.mpv_render_context_free(rCtx)
                renderCtx = null
                wgl.dispose()
            }
        }, "mpv-gl-pbo-render-$id").apply { isDaemon = true }
        renderThread = t
        t.start()
    }

    private fun startGlSharedRenderLoop(ctx: Pointer, mediaPath: String, wgl: OffscreenWglContext) {
        val t = Thread({
            if (!wgl.makeCurrent()) {
                lastError = "wglMakeCurrent failed on GL_SHARED thread"
                wgl.dispose()
                return@Thread
            }
            sharedWglReady = true
            glRenderer = wgl.rendererString() + " [SHARED]"
            val gl = OpenGl32.INSTANCE
            val glExt = GlExtProcs { wgl.resolveGlProc(it) }

            val apiTypeMem = cStringMemory(MpvConstants.MPV_RENDER_API_TYPE_OPENGL)
            val glInit = MpvOpenGlInitParams()
            val procCb = MpvGetProcAddressFn { _, name ->
                if (name == null) null else wgl.resolveGlProc(name)
            }
            getProcCbRef = procCb
            glInit.get_proc_address = procCb
            glInit.get_proc_address_ctx = null
            glInit.write()

            val advMem = Memory(4).apply { setInt(0, 1) }
            val params = MpvRenderParam().toArray(4) as Array<MpvRenderParam>
            params[0].type = MpvConstants.MPV_RENDER_PARAM_API_TYPE
            params[0].data = apiTypeMem
            params[1].type = MpvConstants.MPV_RENDER_PARAM_OPENGL_INIT_PARAMS
            params[1].data = glInit.pointer
            params[2].type = MpvConstants.MPV_RENDER_PARAM_ADVANCED_CONTROL
            params[2].data = advMem
            params[3].type = MpvConstants.MPV_RENDER_PARAM_INVALID
            params[3].data = null

            val rCtxRef = PointerByReference()
            val rc = mpv.mpv_render_context_create(rCtxRef, ctx, params[0])
            if (rc < 0) {
                lastError = "mpv_render_context_create(gl_shared) failed: ${mpv.mpv_error_string(rc)}"
                wgl.dispose()
                return@Thread
            }
            val rCtx = rCtxRef.value
            renderCtx = rCtx

            val cb = MpvRenderUpdateFn { _ ->
                renderLock.withLock { renderCondition.signal() }
            }
            updateCbRef = cb
            mpv.mpv_render_context_set_update_callback(rCtx, cb, null)

            loadMedia(ctx, mediaPath)

            val fboStruct = MpvOpenGlFbo()
            val flipYMem = Memory(4).apply { setInt(0, 0) }
            val renderParams = MpvRenderParam().toArray(3) as Array<MpvRenderParam>
            renderParams[0].type = MpvConstants.MPV_RENDER_PARAM_OPENGL_FBO
            renderParams[0].data = fboStruct.pointer
            renderParams[1].type = MpvConstants.MPV_RENDER_PARAM_FLIP_Y
            renderParams[1].data = flipYMem
            renderParams[2].type = MpvConstants.MPV_RENDER_PARAM_INVALID
            renderParams[2].data = null

            // Triple-buffered shared GL textures so worker never overwrites active Skia texture
            val texIds = IntArray(3)
            val fboIds = IntArray(3)
            var curW = 0
            var curH = 0
            var slot = 0

            fun destroyTargets() {
                for (i in 0..2) {
                    if (fboIds[i] != 0) {
                        glExt.glDeleteFramebuffer(fboIds[i])
                        fboIds[i] = 0
                    }
                    if (texIds[i] != 0) {
                        gl.glDeleteTextures(1, intArrayOf(texIds[i]))
                        texIds[i] = 0
                    }
                }
            }

            fun ensureTargets(w: Int, h: Int) {
                if (w == curW && h == curH && fboIds[0] != 0) return
                synchronized(sharedTextureLock) {
                    sharedReadyTexId = 0
                    sharedReadyW = 0
                    sharedReadyH = 0
                }
                destroyTargets()
                curW = w
                curH = h
                gl.glGenTextures(3, texIds)
                for (i in 0..2) {
                    gl.glBindTexture(GlConstants.GL_TEXTURE_2D, texIds[i])
                    gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MIN_FILTER, GlConstants.GL_LINEAR)
                    gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_MAG_FILTER, GlConstants.GL_LINEAR)
                    gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_S, GlConstants.GL_CLAMP_TO_EDGE)
                    gl.glTexParameteri(GlConstants.GL_TEXTURE_2D, GlConstants.GL_TEXTURE_WRAP_T, GlConstants.GL_CLAMP_TO_EDGE)
                    gl.glTexImage2D(
                        GlConstants.GL_TEXTURE_2D, 0, GlConstants.GL_RGBA8,
                        w, h, 0, GlConstants.GL_RGBA, GlConstants.GL_UNSIGNED_BYTE, null
                    )
                    fboIds[i] = glExt.glGenFramebuffer()
                    glExt.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, fboIds[i])
                    glExt.glFramebufferTexture2D(
                        GlConstants.GL_FRAMEBUFFER, GlConstants.GL_COLOR_ATTACHMENT0,
                        GlConstants.GL_TEXTURE_2D, texIds[i], 0
                    )
                }
                gl.glBindTexture(GlConstants.GL_TEXTURE_2D, 0)
                glExt.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, 0)
            }

            try {
                while (running.get()) {
                    renderLock.withLock {
                        renderCondition.await(30, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                    if (!running.get()) break

                    val flags = mpv.mpv_render_context_update(rCtx)
                    if ((flags and MpvConstants.MPV_RENDER_UPDATE_FRAME) == 0L) continue

                    val w = desiredWidth.get()
                    val h = desiredHeight.get()
                    ensureTargets(w, h)

                    fboStruct.fbo = fboIds[slot]
                    fboStruct.w = curW
                    fboStruct.h = curH
                    fboStruct.internal_format = GlConstants.GL_RGBA8
                    fboStruct.write()

                    val t0 = System.nanoTime()
                    val rrc = mpv.mpv_render_context_render(rCtx, renderParams[0])
                    if (rrc < 0) {
                        lastError = "mpv_render_context_render(gl_shared) error: ${mpv.mpv_error_string(rrc)}"
                        continue
                    }

                    val fence = glExt.glFenceSync()
                    if (fence != null) {
                        glExt.glClientWaitSync(fence, 5_000_000L)
                        glExt.glDeleteSync(fence)
                    } else {
                        gl.glFinish()
                    }
                    val workMs = (System.nanoTime() - t0) / 1_000_000.0
                    mpv.mpv_render_context_report_swap(rCtx)

                    synchronized(sharedTextureLock) {
                        sharedReadyTexId = texIds[slot]
                        sharedReadyW = curW
                        sharedReadyH = curH
                    }
                    slot = (slot + 1) % 3
                    tracker.recordFrame(workMs)
                    frameTick.value = frameTick.value + 1L
                }
            } finally {
                synchronized(sharedTextureLock) { sharedReadyTexId = 0 }
                destroyTargets()
                mpv.mpv_render_context_set_update_callback(rCtx, null, null)
                mpv.mpv_render_context_free(rCtx)
                renderCtx = null
                wgl.dispose()
            }
        }, "mpv-gl-shared-render-$id").apply { isDaemon = true }
        renderThread = t
        t.start()
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        renderLock.withLock { renderCondition.signalAll() }
        val h = mpvHandle
        if (h != null) {
            runCatching {
                val quitArgs = StringArray(arrayOf("quit", null))
                mpv.mpv_command(h, quitArgs)
                mpv.mpv_wakeup(h)
            }
        }
        renderThread?.join(2500)
        eventThread?.join(1500)
        pendingSkiaImage.getAndSet(null)?.close()
        glSharedSurfaceCache.dispose()
        if (h != null) {
            runCatching { mpv.mpv_terminate_destroy(h) }
            mpvHandle = null
        }
        updateCbRef = null
        getProcCbRef = null
    }

    companion object {
        private const val MPV_RENDER_API_TYPE_SW_STR = MpvConstants.MPV_RENDER_API_TYPE_SW
    }
}

/**
 * Draws an OpenGL texture shared via wglShareLists into Skia Canvas using Skia's DirectContext.
 */
private class GlSharedDrawHelper {
    private data class CachedSlot(
        val fbo: Int,
        val rt: BackendRenderTarget,
        val surf: Surface,
        val w: Int,
        val h: Int
    )

    private var glExt: GlExtProcs? = null
    private var ownedDirectContext: DirectContext? = null
    private var cachedSlots = HashMap<Int, CachedSlot>()
    private var glGetIntegervFn: com.sun.jna.Function? = null

    fun drawSharedTexture(
        skiaCanvas: org.jetbrains.skia.Canvas,
        skikoDirectContext: DirectContext?,
        sharedTexId: Int,
        texW: Int,
        texH: Int,
        dstW: Float,
        dstH: Float
    ) {
        val dc = skikoDirectContext ?: ownedDirectContext ?: DirectContext.makeGL().also { ownedDirectContext = it }
        val ext = glExt ?: GlExtProcs { name ->
            val p = OpenGl32.INSTANCE.wglGetProcAddress(name)
            val addr = Pointer.nativeValue(p)
            if (addr != 0L && addr != 1L && addr != 2L && addr != 3L && addr != -1L) p
            else {
                val mod = com.sun.jna.platform.win32.Kernel32.INSTANCE.GetModuleHandle("opengl32.dll")
                if (mod != null) Kernel32Extra.INSTANCE.GetProcAddress(mod, name) else null
            }
        }.also { glExt = it }

        if (glGetIntegervFn == null) {
            val mod = com.sun.jna.platform.win32.Kernel32.INSTANCE.GetModuleHandle("opengl32.dll")
            val p = mod?.let { Kernel32Extra.INSTANCE.GetProcAddress(it, "glGetIntegerv") }
            if (p != null) glGetIntegervFn = com.sun.jna.Function.getFunction(p)
        }

        val existing = cachedSlots[sharedTexId]
        val slot = if (existing != null && existing.w == texW && existing.h == texH) {
            existing
        } else {
            if (existing != null) {
                existing.surf.close()
                existing.rt.close()
                ext.glDeleteFramebuffer(existing.fbo)
            }
            val fbo = ext.glGenFramebuffer()
            val prevFbo = IntArray(1)
            glGetIntegervFn?.invokeVoid(arrayOf(0x8CA6 /* GL_FRAMEBUFFER_BINDING */, prevFbo))

            ext.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, fbo)
            ext.glFramebufferTexture2D(
                GlConstants.GL_FRAMEBUFFER, GlConstants.GL_COLOR_ATTACHMENT0,
                GlConstants.GL_TEXTURE_2D, sharedTexId, 0
            )
            ext.glBindFramebuffer(GlConstants.GL_FRAMEBUFFER, prevFbo[0])

            val rt = BackendRenderTarget.makeGL(texW, texH, 0, 8, fbo, GlConstants.GL_RGBA8)
            val surf = Surface.makeFromBackendRenderTarget(
                dc, rt, SurfaceOrigin.BOTTOM_LEFT, SurfaceColorFormat.RGBA_8888, ColorSpace.sRGB, null
            ) ?: error("Surface.makeFromBackendRenderTarget returned null")
            CachedSlot(fbo, rt, surf, texW, texH).also { cachedSlots[sharedTexId] = it }
        }

        val snap = slot.surf.makeImageSnapshot()
        try {
            skiaCanvas.drawImageRect(
                snap,
                org.jetbrains.skia.Rect.makeWH(texW.toFloat(), texH.toFloat()),
                org.jetbrains.skia.Rect.makeWH(dstW, dstH)
            )
        } finally {
            snap.close()
        }
    }

    fun dispose() {
        val ext = glExt
        cachedSlots.values.forEach { slot ->
            runCatching { slot.surf.close() }
            runCatching { slot.rt.close() }
            if (ext != null) runCatching { ext.glDeleteFramebuffer(slot.fbo) }
        }
        cachedSlots.clear()
        ownedDirectContext?.close()
        ownedDirectContext = null
    }
}
