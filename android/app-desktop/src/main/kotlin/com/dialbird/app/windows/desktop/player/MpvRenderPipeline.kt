package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.VideoAspectMode
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.lang.ref.Reference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

enum class MpvRenderBackendMode {
    GL_PBO,
    GL_SHARED_PBO,
    SW,
    WID_GPU_NEXT,
}

data class SlotRenderFrame(
    val image: Image,
    val width: Int,
    val height: Int,
    val frameNumber: Long,
    val renderBackend: MpvRenderBackendMode,
) {
    private val refCount = AtomicInteger(1)

    // Identity, not a slot number: a released slot can be recreated with the same generation.
    internal var outputOwner: Any? = null

    @Transient
    internal var releaseHook: (() -> Unit)? = null

    internal fun tryRetain(): Boolean {
        while (true) {
            val cur = refCount.get()
            if (cur <= 0) return false
            if (refCount.compareAndSet(cur, cur + 1)) return true
        }
    }

    internal fun release() {
        if (refCount.decrementAndGet() == 0) {
            runCatching {
                if (!image.isClosed) {
                    image.close()
                }
            }
            val hook = releaseHook
            releaseHook = null
            hook?.invoke()
        }
    }
}

internal class RasterPoolSlot(
    val width: Int,
    val height: Int,
    val imageInfo: ImageInfo,
    val data: Data,
    val pixelPtr: Pointer,
) : AutoCloseable {
    val inUseCount = AtomicInteger(0)
    private val retired = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    fun retire() {
        retired.set(true)
        if (inUseCount.get() <= 0) {
            close()
        }
    }

    fun releaseUse() {
        if (inUseCount.decrementAndGet() <= 0 && retired.get()) {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            if (!data.isClosed) {
                data.close()
            }
        }
    }
}

/**
 * Coordinates optional cross-slot OpenGL context sharing across Multi-View tiles.
 */
internal class SharedGlContextRegistry {
    private val lock = Any()
    private var rootContext: Pointer? = null
    private var rootRefCount: Int = 0
    private val activeHandles = LinkedHashSet<Pointer>()

    fun createOffscreenContext(
        preferShared: Boolean,
        factory: (Pointer?) -> DesktopGlContext? = { DesktopGlContext.createOffscreen(it) },
    ): Pair<DesktopGlContext?, Boolean> = synchronized(lock) {
        val rootShare = if (preferShared) rootContext else null
        val gl = factory(rootShare)
        val shareHandle = gl?.sharedContextHandle
        var acquiredShareRef = false
        if (gl != null && preferShared && shareHandle != null) {
            activeHandles.add(shareHandle)
            if (rootContext == null) {
                rootContext = shareHandle
            }
            rootRefCount++
            acquiredShareRef = true
        }
        gl to acquiredShareRef
    }

    fun releaseRef(handle: Pointer, poolIsEmpty: Boolean) {
        synchronized(lock) {
            activeHandles.remove(handle)
            rootRefCount = (rootRefCount - 1).coerceAtLeast(0)
            if (rootRefCount == 0 || poolIsEmpty) {
                rootContext = null
            } else if (rootContext == handle) {
                rootContext = activeHandles.firstOrNull()
            }
        }
    }
}

/** One deferred drain per slot. The render thread may need to defer again after a cap change. */
internal class MultiViewPacingTick(
    private val renderSignal: AtomicBoolean,
    private val drain: () -> Unit,
    private val schedule: (Runnable, Long) -> Future<*>,
) {
    private var pending: Future<*>? = null
    private var owner = 0L

    @Synchronized
    fun arm(delayNs: Long) {
        if (pending != null || !renderSignal.get()) return
        val id = ++owner
        val tick = Runnable {
            synchronized(this) {
                // cancel(false) can race a task that has started but has not claimed the tick.
                if (pending == null || id != owner) return@Runnable
                pending = null
            }
            // Release ownership before draining. The running future is not done until we return.
            drain()
        }
        try {
            pending = schedule(tick, delayNs)
        } catch (_: RejectedExecutionException) {
            renderSignal.set(false)
        }
    }

    @Synchronized
    fun clear() {
        val previous = pending
        pending = null
        renderSignal.set(false)
        previous?.cancel(false)
    }
}

/**
 * Owns one slot's offscreen `mpv_render_context`, dedicated single-thread OpenGL/SW render
 * executor, quad-buffered Skia raster pool, Multi-View readback pacing, and strict render-thread
 * quiesce-before-shutdown teardown.
 */
internal class MpvRenderPipeline(
    private val slotId: Int,
    private val preferGlShared: Boolean,
    private val forceSoftwareRender: Boolean,
    private val sharedGlRegistry: SharedGlContextRegistry,
    private val frameFlow: MutableStateFlow<SlotRenderFrame?>,
    private val isPoolEmpty: () -> Boolean,
    private val isReleased: () -> Boolean,
    private val isRenderPaused: () -> Boolean,
    private val isWidMode: () -> Boolean,
    private val isPausedState: () -> Boolean,
    private val isMultiView: () -> Boolean,
    private val multiViewMinFrameIntervalNs: () -> Long = { MULTI_VIEW_MIN_FRAME_INTERVAL_NS },
    private val currentOpenGeneration: () -> Long,
    private val isCurrentMpv: (Pointer) -> Boolean,
    private val currentTargetDimensions: () -> Pair<Int, Int>,
    private val hasNativeVideoDimensions: () -> Boolean,
    private val ensureVideoDimensionsSynced: () -> Unit,
    private val onFramePublished: (frame: SlotRenderFrame, hasFrame: Boolean, gen: Long, owner: Any) -> Unit,
    private val currentVideoOutputOwner: () -> Any,
) {
    private val renderCtxLock = Any()
    private val pendingRenderTeardowns = AtomicInteger(0)
    private val renderSignal = AtomicBoolean(false)

    @Volatile
    private var renderThreadId: Long = -1L

    @Volatile
    var activeRenderMode: MpvRenderBackendMode = MpvRenderBackendMode.SW

    @Volatile
    private var renderCtxPtr: Pointer? = null

    @Volatile
    private var offscreenGl: DesktopGlContext? = null

    @Volatile
    private var forceRedrawPending: Boolean = false

    private var holdsGlShareRef = false
    private var updateCallback: MpvRenderUpdateCallback? = null
    private var getProcCallback: MpvGlGetProcAddressCallback? = null

    private val renderThreadExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dialbird-mpv-render-$slotId").apply {
            isDaemon = true
            renderThreadId = id
        }
    }

    private val pacingTick = MultiViewPacingTick(renderSignal, ::drainRenderSignal) { tick, delayNs ->
        renderThreadExecutor.schedule(tick, delayNs, TimeUnit.NANOSECONDS)
    }
    private val lastMultiViewRenderNs = AtomicLong(0L)

    // Quad-buffered native raster pool so Skiko GPU upload never races PBO/SW write.
    private val poolSize = 4
    private val rasterPool = arrayOfNulls<RasterPoolSlot>(poolSize)
    private var poolW = 0
    private var poolH = 0
    private var poolSeq = 0L
    private val frameRetirementLock = Any()
    private var publishedFrame: SlotRenderFrame? = null
    private val retiredFrames = ArrayDeque<SlotRenderFrame>(3)
    private val idleReclaimLock = Any()
    private var idleReclaimTask: Future<*>? = null
    private var idleReclaimGen: Long = 0L
    internal val idleReclaimCountForTest = AtomicInteger(0)

    private val glParams = LibMpvNative.RenderParamList(8)
    private val swParams = LibMpvNative.RenderParamList(8)
    private val swSizeMem = Memory(8)
    private val swFormatMem = Memory(5).apply {
        val bytes = "bgra\u0000".toByteArray(Charsets.US_ASCII)
        write(0L, bytes, 0, bytes.size)
    }
    private val swStrideMem = Memory(Native.POINTER_SIZE.toLong())
    private val fboMem = Memory(16)
    private val flipYMem = Memory(4).apply { setInt(0, FBO_READBACK_FLIP_Y) }

    fun setImmediateReadbackMode(enabled: Boolean) {
        offscreenGl?.setImmediateReadbackMode(enabled)
    }

    fun resetRenderFlags() {
        forceRedrawPending = false
        lastMultiViewRenderNs.set(0L)
        pacingTick.clear()
    }

    fun requestInitialFrameDrain() {
        if (isReleased() || isRenderPaused() || isWidMode()) return
        cancelIdleBufferReclaim()
        renderSignal.set(true)
        if (!submitToRenderThread(::drainRenderSignal)) {
            renderSignal.set(false)
        }
    }

    fun triggerPausedFrameDrain() {
        if (isReleased() || isRenderPaused() || isWidMode()) return
        cancelIdleBufferReclaim()
        forceRedrawPending = true
        offscreenGl?.requestImmediateReadback()
        if (renderSignal.compareAndSet(false, true)) {
            if (!submitToRenderThread(::drainRenderSignal)) {
                renderSignal.set(false)
            }
        }
    }

    /**
     * Schedules deferred reclamation of quad-buffered BGRA Skia `Data` slots and offscreen GL
     * FBO/PBO targets (~60-232 MiB/slot) after [delayMs] of stop/background-pause idle time.
     * Any quick channel zap or unpause calls [cancelIdleBufferReclaim] to avoid realloc churn.
     */
    fun scheduleIdleBufferReclaim(delayMs: Long = DEFAULT_IDLE_RECLAIM_DELAY_MS) {
        if (isReleased() || renderThreadExecutor.isShutdown) return
        val scheduledGen: Long
        synchronized(idleReclaimLock) {
            idleReclaimTask?.cancel(false)
            idleReclaimTask = null
            scheduledGen = ++idleReclaimGen
            val task = Runnable {
                synchronized(idleReclaimLock) {
                    if (scheduledGen != idleReclaimGen) return@Runnable
                    idleReclaimTask = null
                }
                if (isReleased()) return@Runnable
                reclaimIdleBuffersOnRenderThread()
            }
            idleReclaimTask = try {
                renderThreadExecutor.schedule(task, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                null
            }
        }
    }

    fun cancelIdleBufferReclaim() {
        synchronized(idleReclaimLock) {
            idleReclaimGen++
            idleReclaimTask?.cancel(false)
            idleReclaimTask = null
        }
    }

    internal fun reclaimIdleBuffersOnRenderThread() {
        clearPublishedFrames()
        synchronized(renderCtxLock) {
            clearRasterPool()
            offscreenGl?.releaseTargets()
        }
        idleReclaimCountForTest.incrementAndGet()
    }

    internal fun allocatedRasterSlotCountForTest(): Int = synchronized(renderCtxLock) {
        rasterPool.count { it != null }
    }

    internal fun seedRasterSlotsForTest(w: Int, h: Int, count: Int = 2, gl: DesktopGlContext? = null) {
        synchronized(renderCtxLock) {
            if (gl != null) offscreenGl = gl
            poolW = w
            poolH = h
            for (i in 0 until count.coerceIn(0, poolSize)) {
                rasterPool[i]?.retire()
                rasterPool[i] = createRasterSlot(w, h)
            }
        }
    }

    private fun submitToRenderThread(block: () -> Unit): Boolean {
        if (isReleased() || renderThreadExecutor.isShutdown) return false
        return try {
            renderThreadExecutor.execute(block)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    fun initRenderContextOnRenderThread(mpv: Pointer): Boolean {
        val latch = CountDownLatch(1)
        val timedOut = AtomicBoolean(false)
        val initialized = AtomicBoolean(false)
        val submitted = submitToRenderThread {
            var localGl: DesktopGlContext? = null
            var acquiredShareRef = false
            var localRenderCtx: Pointer? = null
            var localRenderMode: MpvRenderBackendMode? = null
            var localGetProcCallback: MpvGlGetProcAddressCallback? = null
            var localUpdateCallback: MpvRenderUpdateCallback? = null
            val api = LibMpvNative.api
            try {
                if (isReleased() || timedOut.get()) return@submitToRenderThread
                val resRef = PointerByReference()
                var glReady = false
                if (!forceSoftwareRender) {
                    val (activeGl, shareRefAcquired) = sharedGlRegistry.createOffscreenContext(preferGlShared)
                    if (activeGl != null) {
                        val getProc = object : MpvGlGetProcAddressCallback {
                            override fun invoke(ctx: Pointer?, name: String): Pointer? = activeGl.getProcAddress(name)
                        }
                        val ptrSize = Native.POINTER_SIZE.toLong()
                        val glInitMem = Memory(ptrSize * 2L)
                        glInitMem.setPointer(0L, CallbackReference.getFunctionPointer(getProc))
                        glInitMem.setPointer(ptrSize, null)

                        val createParams = LibMpvNative.RenderParamList(5).apply {
                            addCString(LibMpvNative.MPV_RENDER_PARAM_API_TYPE, "opengl")
                            addPointer(LibMpvNative.MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, glInitMem)
                            addInt(LibMpvNative.MPV_RENDER_PARAM_ADVANCED_CONTROL, 0)
                            finish()
                        }
                        val rRc = try {
                            api.mpv_render_context_create(resRef, mpv, createParams.memory)
                        } finally {
                            Reference.reachabilityFence(glInitMem)
                            Reference.reachabilityFence(createParams)
                        }
                        if (rRc == 0 && resRef.value != null) {
                            localGl = activeGl
                            acquiredShareRef = shareRefAcquired
                            localGetProcCallback = getProc
                            localRenderCtx = resRef.value
                            localRenderMode = if (preferGlShared) MpvRenderBackendMode.GL_SHARED_PBO else MpvRenderBackendMode.GL_PBO
                            glReady = true
                        } else {
                            if (shareRefAcquired) {
                                activeGl.sharedContextHandle?.let { sharedGlRegistry.releaseRef(it, isPoolEmpty()) }
                            }
                            activeGl.close()
                        }
                    }
                }

                if (!glReady && !isReleased() && !timedOut.get()) {
                    val swCreateParams = LibMpvNative.RenderParamList(4).apply {
                        addCString(LibMpvNative.MPV_RENDER_PARAM_API_TYPE, "sw")
                        finish()
                    }
                    val swRc = try {
                        api.mpv_render_context_create(resRef, mpv, swCreateParams.memory)
                    } finally {
                        Reference.reachabilityFence(swCreateParams)
                    }
                    if (swRc == 0 && resRef.value != null) {
                        localRenderCtx = resRef.value
                        localRenderMode = MpvRenderBackendMode.SW
                    }
                }

                var published = false
                synchronized(renderCtxLock) {
                    if (!isReleased() && !timedOut.get() && isCurrentMpv(mpv) && localRenderCtx != null) {
                        val rCtx = localRenderCtx
                        val cb = object : MpvRenderUpdateCallback {
                            override fun invoke(ctx: Pointer?) {
                                if (isReleased() || isRenderPaused()) return
                                if (renderSignal.compareAndSet(false, true)) {
                                    if (!submitToRenderThread(::drainRenderSignal)) {
                                        renderSignal.set(false)
                                    }
                                }
                            }
                        }
                        localUpdateCallback = cb
                        api.mpv_render_context_set_update_callback(rCtx, cb, null)
                        offscreenGl = localGl
                        holdsGlShareRef = acquiredShareRef
                        getProcCallback = localGetProcCallback
                        updateCallback = localUpdateCallback
                        renderCtxPtr = rCtx
                        localRenderMode?.let { activeRenderMode = it }
                        published = true
                    }
                }
                if (published) {
                    initialized.set(true)
                } else {
                    localRenderCtx?.let { rCtx ->
                        runCatching { api.mpv_render_context_set_update_callback(rCtx, null, null) }
                        runCatching { api.mpv_render_context_free(rCtx) }
                    }
                    if (localGl != null) {
                        if (acquiredShareRef) {
                            localGl.sharedContextHandle?.let { sharedGlRegistry.releaseRef(it, isPoolEmpty()) }
                        }
                        runCatching { localGl.close() }
                    }
                }
            } finally {
                latch.countDown()
            }
        }
        if (!submitted) return false
        val awaited = try {
            latch.await(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!awaited) {
            timedOut.set(true)
            return false
        }
        return initialized.get()
    }

    private fun createRasterSlot(w: Int, h: Int): RasterPoolSlot {
        val byteCount = (w.toLong() * h.toLong() * 4L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val data = Data.makeUninitialized(byteCount)
        val pixelPtr = Pointer(data.writableData())
        return RasterPoolSlot(w, h, info, data, pixelPtr)
    }

    private fun acquireRasterSlot(w: Int, h: Int): Pair<RasterPoolSlot, Boolean> {
        if (w != poolW || h != poolH) {
            clearRasterPool()
            poolW = w
            poolH = h
        }
        val startIdx = (poolSeq++ % poolSize).toInt()
        for (offset in 0 until poolSize) {
            val idx = (startIdx + offset) % poolSize
            val existing = rasterPool[idx]
            if (existing == null) {
                return createRasterSlot(w, h).also { rasterPool[idx] = it } to true
            }
            if (existing.inUseCount.get() == 0) {
                return existing to true
            }
        }
        return createRasterSlot(w, h) to false
    }

    private fun clearRasterPool() {
        for (i in 0 until poolSize) {
            rasterPool[i]?.retire()
            rasterPool[i] = null
        }
        poolW = 0
        poolH = 0
    }

    fun publishRenderFrame(frame: SlotRenderFrame) {
        synchronized(frameRetirementLock) {
            val prev = frameFlow.getAndUpdate { frame }
            publishedFrame = frame
            if (prev != null) {
                retiredFrames.addLast(prev)
                while (retiredFrames.size > 2) {
                    retiredFrames.removeFirst().release()
                }
            }
        }
    }

    fun clearPublishedFrames() {
        synchronized(frameRetirementLock) {
            // A late teardown must not clear a replacement player's output for the same slot.
            val active = publishedFrame
            publishedFrame = null
            if (active != null && frameFlow.compareAndSet(active, null)) active.release()
            while (retiredFrames.isNotEmpty()) {
                retiredFrames.removeFirst().release()
            }
        }
    }

    private fun setSwStrideBytes(stride: Long) {
        if (Native.POINTER_SIZE == 4) {
            swStrideMem.setInt(0L, stride.toInt())
        } else {
            swStrideMem.setLong(0L, stride)
        }
    }

    private fun drainRenderSignal() {
        if (isReleased() || isRenderPaused() || isWidMode()) {
            pacingTick.clear()
            forceRedrawPending = false
            return
        }
        val forceRedraw = forceRedrawPending
        val paused = isPausedState()
        val multiView = isMultiView()
        val nowNs = System.nanoTime()
        val lastRenderNs = lastMultiViewRenderNs.get()
        val intervalNs = multiViewMinFrameIntervalNs()
        val delayNs = multiViewPacingDelayNs(
            isMultiView = multiView,
            forceRedraw = forceRedraw,
            isPaused = paused,
            nowNs = nowNs,
            lastRenderNs = lastRenderNs,
            minIntervalNs = intervalNs,
        )
        if (delayNs > 0L) {
            pacingTick.arm(delayNs)
            return
        }

        pacingTick.clear()
        forceRedrawPending = false
        val gen = currentOpenGeneration()
        val owner = currentVideoOutputOwner()
        val hasFrame: Boolean
        val api = LibMpvNative.api
        var renderedWidth = 0
        var renderedHeight = 0
        var frameSnapshot: Image? = null
        var usedSlot: RasterPoolSlot? = null
        var usedSlotPooled = true
        var frameNumber = 0L

        synchronized(renderCtxLock) {
            if (isReleased() || isRenderPaused() || isWidMode()) return
            val rCtx = renderCtxPtr ?: return
            val flags = api.mpv_render_context_update(rCtx)
            hasFrame = (flags and LibMpvNative.MPV_RENDER_UPDATE_FRAME) != 0L
            if (!hasFrame && !(forceRedraw && hasNativeVideoDimensions())) return

            val (w, h) = currentTargetDimensions()
            val (slot, isPooled) = acquireRasterSlot(w, h)
            val gl = offscreenGl
            var mpvRendered = false
            val ok = if (gl != null) {
                if (paused || forceRedraw) {
                    gl.requestImmediateReadback()
                }
                gl.renderAndCopyBgra(w, h, slot.pixelPtr) { fbo ->
                    fboMem.setInt(0L, fbo)
                    fboMem.setInt(4L, w)
                    fboMem.setInt(8L, h)
                    fboMem.setInt(12L, DesktopGlContext.GL_RGBA8)
                    glParams.clear()
                    glParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_OPENGL_FBO, fboMem)
                    glParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_FLIP_Y, flipYMem)
                    glParams.finish()
                    val rendered = api.mpv_render_context_render(rCtx, glParams.memory) == 0
                    mpvRendered = rendered
                    rendered
                }
            } else {
                swSizeMem.setInt(0L, w)
                swSizeMem.setInt(4L, h)
                setSwStrideBytes(w.toLong() * 4L)
                swParams.clear()
                swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_SIZE, swSizeMem)
                swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_FORMAT, swFormatMem)
                swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_STRIDE, swStrideMem)
                swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_POINTER, slot.pixelPtr)
                swParams.finish()
                val rendered = api.mpv_render_context_render(rCtx, swParams.memory) == 0
                mpvRendered = rendered
                rendered
            }
            if (mpvRendered && !isReleased()) {
                api.mpv_render_context_report_swap(rCtx)
                if (multiView && gen == currentOpenGeneration()) {
                    val anchorNs = multiViewPacingAnchorNs(nowNs, lastRenderNs, intervalNs, forceRedraw, paused)
                    lastMultiViewRenderNs.compareAndSet(lastRenderNs, anchorNs)
                }
            }
            if (ok && !isReleased()) {
                frameSnapshot = try {
                    Image.makeRaster(slot.imageInfo, slot.data, w * 4)
                } catch (t: Throwable) {
                    if (!isPooled) {
                        slot.close()
                    }
                    throw t
                }
                usedSlot = slot
                usedSlotPooled = isPooled
                renderedWidth = w
                renderedHeight = h
                frameNumber = poolSeq
            } else if (!isPooled) {
                slot.close()
            }
        }

        val img = frameSnapshot ?: return
        val ownerSlot = usedSlot
        if (isReleased() || ownerSlot == null) {
            runCatching { if (!img.isClosed) img.close() }
            if (!usedSlotPooled) {
                ownerSlot?.close()
            }
            return
        }
        if (!hasNativeVideoDimensions()) {
            ensureVideoDimensionsSynced()
        }
        ownerSlot.inUseCount.incrementAndGet()
        val frame = SlotRenderFrame(
            image = img,
            width = renderedWidth,
            height = renderedHeight,
            frameNumber = frameNumber,
            renderBackend = activeRenderMode,
        ).apply {
            releaseHook = {
                ownerSlot.releaseUse()
                if (!usedSlotPooled) {
                    ownerSlot.close()
                }
            }
        }
        onFramePublished(frame, hasFrame, gen, owner)
    }

    internal fun quiesceRenderContextLocked() {
        cancelIdleBufferReclaim()
        pacingTick.clear()
        synchronized(renderCtxLock) {
            clearRasterPool()
            val rPtr = renderCtxPtr
            renderCtxPtr = null
            if (rPtr != null) {
                runCatching { LibMpvNative.api.mpv_render_context_set_update_callback(rPtr, null, null) }
                runCatching { LibMpvNative.api.mpv_render_context_free(rPtr) }
            }
            val gl = offscreenGl
            offscreenGl = null
            if (gl != null) {
                if (holdsGlShareRef) {
                    gl.sharedContextHandle?.let { sharedGlRegistry.releaseRef(it, isPoolEmpty()) }
                    holdsGlShareRef = false
                }
                gl.close()
            }
            updateCallback = null
            getProcCallback = null
        }
    }

    internal data class RenderQuiesceResult(
        val quiesced: Boolean,
        val pendingLatch: CountDownLatch? = null,
        val pendingHandoff: RenderTeardownHandoff? = null,
    )

    /**
     * Quiesces `mpv_render_context` and [offscreenGl] strictly on the owning render thread.
     * When [shutdownExecutorAfter] is `true`, `renderThreadExecutor.shutdown()` is gated strictly
     * AFTER `quiesceRenderContextLocked()` finishes on the render thread so GL/HWND teardown never
     * degrades to a cross-thread fallback.
     */
    fun quiesceForTeardown(
        mpvPtr: Pointer,
        timeoutMs: Long,
        shutdownExecutorAfter: Boolean,
    ): RenderQuiesceResult {
        forceRedrawPending = false
        cancelIdleBufferReclaim()
        pacingTick.clear()

        if (Thread.currentThread().id == renderThreadId) {
            quiesceRenderContextLocked()
            if (shutdownExecutorAfter) {
                renderThreadExecutor.shutdown()
            }
            return RenderQuiesceResult(quiesced = true)
        }

        if (!renderThreadExecutor.isShutdown) {
            val latch = CountDownLatch(1)
            val handoff = RenderTeardownHandoff(mpvPtr)
            pendingRenderTeardowns.incrementAndGet()
            val submitted = try {
                renderThreadExecutor.execute {
                    try {
                        quiesceRenderContextLocked()
                    } finally {
                        pendingRenderTeardowns.decrementAndGet()
                        latch.countDown()
                        if (!handoff.state.compareAndSet(0, 1)) {
                            // Reaper timed out and transferred ownership here after joining evThread.
                            runCatching { LibMpvNative.api.mpv_terminate_destroy(handoff.mpvPtr) }
                        }
                        if (shutdownExecutorAfter) {
                            renderThreadExecutor.shutdown()
                        }
                    }
                }
                true
            } catch (_: RejectedExecutionException) {
                pendingRenderTeardowns.decrementAndGet()
                false
            }
            if (submitted) {
                val quiesced = try {
                    latch.await(timeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                return if (quiesced) {
                    RenderQuiesceResult(quiesced = true)
                } else {
                    RenderQuiesceResult(quiesced = false, pendingLatch = latch, pendingHandoff = handoff)
                }
            }
        }

        // Only reachable if the render executor died abnormally before teardown.
        if (renderCtxPtr != null || offscreenGl != null) {
            quiesceRenderContextLocked()
        } else {
            synchronized(renderCtxLock) {
                clearRasterPool()
                updateCallback = null
                getProcCallback = null
            }
        }
        if (shutdownExecutorAfter) {
            renderThreadExecutor.shutdown()
        }
        return RenderQuiesceResult(quiesced = true)
    }

    /**
     * Finalizes the render thread executor after quiesce has completed; never interrupts an in-flight
     * render-thread teardown handoff.
     */
    fun finalizeRenderExecutorShutdown(awaitTimeoutMs: Long = 1_000L) {
        if (pendingRenderTeardowns.get() > 0) {
            // Render thread itself will call renderThreadExecutor.shutdown() immediately after quiesce finishes.
            return
        }
        renderThreadExecutor.shutdown()
        val terminated = runCatching {
            renderThreadExecutor.awaitTermination(awaitTimeoutMs.coerceAtLeast(10L), TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!terminated && pendingRenderTeardowns.get() == 0) {
            renderThreadExecutor.shutdownNow()
        }
    }

    companion object {
        /**
         * `MPV_RENDER_PARAM_FLIP_Y` for the offscreen FBO + `glReadPixels` readback path.
         */
        internal const val FBO_READBACK_FLIP_Y = 0

        /** Default grace period before reclaiming offscreen Skia BGRA raster slots & GL FBO/PBO buffers when stopped/paused. */
        internal const val DEFAULT_IDLE_RECLAIM_DELAY_MS = 7_500L

        /** Cap per-tile Multi-View readback to qHD (960x540) @ ~30fps to prevent 4K60x4 copy storms. */
        internal const val MULTI_VIEW_MAX_READBACK_W = 960
        internal const val MULTI_VIEW_MAX_READBACK_H = 540
        internal const val MULTI_VIEW_MIN_FRAME_INTERVAL_NS = 33_333_333L

        /** Absorb timer jitter without accumulating drift or attempting to catch up after a stall. */
        internal fun multiViewPacingAnchorNs(
            nowNs: Long,
            lastRenderNs: Long,
            minIntervalNs: Long,
            forceRedraw: Boolean,
            isPaused: Boolean,
        ): Long {
            if (forceRedraw || isPaused || lastRenderNs == 0L || minIntervalNs <= 0L) return nowNs
            val deadlineNs = lastRenderNs + minIntervalNs
            val lateNs = nowNs - deadlineNs
            return if (lateNs in 0L..(minIntervalNs / 10L)) deadlineNs else nowNs
        }

        internal fun multiViewPacingDelayNs(
            isMultiView: Boolean,
            forceRedraw: Boolean,
            isPaused: Boolean,
            nowNs: Long,
            lastRenderNs: Long,
            minIntervalNs: Long = MULTI_VIEW_MIN_FRAME_INTERVAL_NS,
        ): Long {
            if (!isMultiView || forceRedraw || isPaused || lastRenderNs == 0L || minIntervalNs <= 0L) {
                return 0L
            }
            val elapsed = nowNs - lastRenderNs
            return if (elapsed in 0L until minIntervalNs) minIntervalNs - elapsed else 0L
        }

        /**
         * Display (square-pixel) size of a decoded frame.
         */
        internal fun computeDisplayVideoSize(
            storageW: Int,
            storageH: Int,
            displayAspect: Float?,
            dwidth: Int? = null,
            dheight: Int? = null,
        ): Pair<Int, Int> {
            if (storageW <= 0 || storageH <= 0) return storageW to storageH
            if (dwidth != null && dheight != null && dwidth > 0 && dheight > 0) return dwidth to dheight
            val aspect = displayAspect?.takeIf { it.isFinite() && it > 0.1f && it < 10f } ?: return storageW to storageH
            val storageAspect = storageW.toFloat() / storageH.toFloat()
            if (kotlin.math.abs(aspect - storageAspect) < 0.005f) return storageW to storageH
            return if (aspect > storageAspect) {
                (storageH * aspect).roundToInt() to storageH
            } else {
                storageW to (storageW / aspect).roundToInt()
            }
        }

        /**
         * Offscreen render-target (FBO / SW buffer) size: the display-size frame scaled down to fit
         * the viewport, capped for Multi-View tiles to actual tile layout size (<= 960x540) so four
         * concurrent tiles stay free of GPU->CPU->GPU copy storms.
         */
        internal fun computeRenderTargetSize(
            viewportW: Int,
            viewportH: Int,
            videoW: Int,
            videoH: Int,
            isMultiView: Boolean,
            maxMultiViewW: Int = MULTI_VIEW_MAX_READBACK_W,
            maxMultiViewH: Int = MULTI_VIEW_MAX_READBACK_H,
        ): Pair<Int, Int> {
            val maxW = if (isMultiView) maxMultiViewW.coerceIn(160, 3840) else 3840
            val maxH = if (isMultiView) maxMultiViewH.coerceIn(90, 2160) else 2160
            val vw = viewportW.coerceIn(160, maxW)
            val vh = viewportH.coerceIn(90, maxH)
            if (videoW <= 0 || videoH <= 0) return vw to vh
            val scale = minOf(vw.toFloat() / videoW.toFloat(), vh.toFloat() / videoH.toFloat(), 1f)
            val targetW = ((videoW * scale).roundToInt()).coerceAtLeast(64) and 0x7FFFFFFE // even width
            val targetH = ((videoH * scale).roundToInt()).coerceAtLeast(64) and 0x7FFFFFFE
            return targetW to targetH
        }

        internal data class AspectMpvOptions(
            val keepAspect: String,
            val videoAspectOverride: String,
            val panscan: Double,
        )

        internal fun resolveEffectiveAspectMpvOptions(
            initializedInWidMode: Boolean,
            aspectMode: VideoAspectMode,
        ): AspectMpvOptions {
            val effectiveMode = if (initializedInWidMode) aspectMode else VideoAspectMode.FIT
            return when (effectiveMode) {
                VideoAspectMode.FIT -> AspectMpvOptions(keepAspect = "yes", videoAspectOverride = "-1", panscan = 0.0)
                VideoAspectMode.FILL -> AspectMpvOptions(keepAspect = "yes", videoAspectOverride = "-1", panscan = 1.0)
                VideoAspectMode.RATIO_16_9 -> AspectMpvOptions(keepAspect = "yes", videoAspectOverride = "16:9", panscan = 0.0)
                VideoAspectMode.RATIO_4_3 -> AspectMpvOptions(keepAspect = "yes", videoAspectOverride = "4:3", panscan = 0.0)
            }
        }
    }
}
