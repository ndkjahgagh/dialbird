package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.SharedMpvOptions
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

    /** The frame still owns the image and its raster lease until publication succeeds. */
    internal inline fun syncDimensionsBeforePublish(sync: () -> Unit) {
        try {
            sync()
        } catch (failure: Throwable) {
            release()
            throw failure
        }
    }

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

    private val activeHandles = LinkedHashSet<Pointer>()

    fun createOffscreenContext(
        preferShared: Boolean,
        factory: (Pointer?) -> DesktopGlContext? = { DesktopGlContext.createOffscreen(it) },
    ): Pair<DesktopGlContext?, Boolean> = synchronized(lock) {
        val rootShare = if (preferShared) rootContext else null
        val gl = factory(rootShare)
        if (gl == null && rootShare != null) {
            // A busy WGL share anchor does not mean independent hardware rendering failed.
            return@synchronized factory(null) to false
        }
        val shareHandle = gl?.sharedContextHandle
        var acquiredShareRef = false
        if (gl != null && preferShared && shareHandle != null) {
            activeHandles.add(shareHandle)
            if (rootContext == null) {
                rootContext = shareHandle
            }

            acquiredShareRef = true
        }
        gl to acquiredShareRef
    }

    fun releaseRef(handle: Pointer, @Suppress("UNUSED_PARAMETER") poolIsEmpty: Boolean) {
        synchronized(lock) {
            // Slot removal precedes asynchronous renderer teardown. Only live context
            // handles determine the share group, never the number of UI slots.
            if (activeHandles.remove(handle) && rootContext == handle) {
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
 * Keep a responsive preview while dragging without replacing the entire FBO, PBO pair and
 * raster pool at every pointer event. The last requested size always gets a timer, including
 * when playback is paused. A lower resource cap is mandatory immediately on either axis.
 */
internal class ReadbackSize(
    initial: Pair<Int, Int>,
    private val isCap: Boolean,
    private val schedule: (Runnable, Long) -> Unit,
    private val onChanged: () -> Unit,
    private val clock: () -> Long = System::nanoTime,
) {
    @Volatile
    var applied = initial
        private set
    private var requested = initial
    private var deadline: Long? = null
    private var armed = false

    @Synchronized
    fun request(width: Int, height: Int) {
        if (width <= 0 || height <= 0 || (requested.first == width && requested.second == height)) return
        requested = width to height
        val now = clock()
        val lastDeadline = deadline
        deadline = now + INTERVAL_NS
        // Repriming a PBO drops a frame on the next read. During a drag, keep scaling the
        // current image until either axis changes by a factor of 1.25 or input settles.
        val largeChange = !isCap &&
            (significant(width, applied.first) || significant(height, applied.second))
        if (lastDeadline == null || now - lastDeadline >= 0L || largeChange) {
            commit(requested)
        } else if (isCap && (width < applied.first || height < applied.second)) {
            commit(minOf(width, applied.first) to minOf(height, applied.second))
        }
        if (requested != applied && !armed) scheduleFlush(INTERVAL_NS)
    }

    private fun significant(next: Int, current: Int) =
        maxOf(next, current).toLong() * 4 >= minOf(next, current).toLong() * 5

    private fun scheduleFlush(delayNs: Long) {
        armed = true
        try {
            schedule(Runnable { flush() }, delayNs)
        } catch (_: RejectedExecutionException) {
            // The owning render thread is shutting down. No replacement executor is needed.
            armed = false
        }
    }

    @Synchronized
    private fun flush() {
        armed = false
        if (requested == applied) return
        val now = clock()
        val remaining = checkNotNull(deadline) - now
        if (remaining > 0L) {
            scheduleFlush(remaining)
        } else {
            deadline = now + INTERVAL_NS
            commit(requested)
        }
    }

    private fun commit(size: Pair<Int, Int>) {
        if (applied == size) return
        applied = size
        onChanged()
    }

    private companion object {
        const val INTERVAL_NS = 96_000_000L
    }
}

/** Render-thread only. A normal PBO priming pass also returns no image after a successful draw. */
internal class RenderFailurePolicy {
    enum class Action { WAIT, RETRY, SOFTWARE, ERROR }

    private var epoch = Long.MIN_VALUE
    private var failures = 0
    private var escalated = false
    private var reduced = false

    val retryPending: Boolean
        get() = failures > 0 && !escalated

    fun begin(currentEpoch: Long) {
        if (currentEpoch == epoch) return
        epoch = currentEpoch
        failures = 0
        reduced = false
        escalated = false
    }

    fun onSuccess() {
        failures = 0
    }

    fun onFailure(gl: Boolean, mayBePriming: Boolean): Action {
        if (escalated) return Action.WAIT
        failures++
        if (failures == 1 && gl && mayBePriming) return Action.WAIT
        if (failures < 3) {
            reduced = true
            return Action.RETRY
        }
        escalated = true
        return if (gl) Action.SOFTWARE else Action.ERROR
    }

    fun boundedSize(size: Pair<Int, Int>, softwareRecovery: Boolean): Pair<Int, Int> {
        if (!reduced && !softwareRecovery) return size
        val w = size.first
        val h = size.second
        val scale = maxOf(1.0, maxOf(w, h) / 1920.0, minOf(w, h) / 1080.0)
        if (scale == 1.0) return size
        return (w / scale).toInt().coerceAtLeast(1) to (h / scale).toInt().coerceAtLeast(1)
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
    private val onRepeatedFailure: (generation: Long, useSoftware: Boolean) -> Unit = { _, _ -> },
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

    private val forceRedrawPending = AtomicBoolean(false)
    private val readbackEpoch = AtomicLong()
    // Accessed only on the dedicated render executor.
    private var lastReadbackEpoch = -1L
    private var pendingVideoEpoch = -1L
    private var pendingVideoGeneration = -1L
    private var pendingVideoOwner: Any? = null
    private val failurePolicy = RenderFailurePolicy()
    private var lastSuccessfulDraw = 0L
    @Volatile private var softwareRecovery = false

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
    val viewport = readbackSize(1280 to 720, isCap = false)
    val multiViewCap = readbackSize(MULTI_VIEW_MAX_READBACK_W to MULTI_VIEW_MAX_READBACK_H, isCap = true)

    private fun readbackSize(initial: Pair<Int, Int>, isCap: Boolean) = ReadbackSize(
        initial = initial,
        isCap = isCap,
        schedule = { task, delayNs -> renderThreadExecutor.schedule(task, delayNs, TimeUnit.NANOSECONDS) },
        onChanged = {
            if (isPausedState() && renderCtxPtr != null) triggerPausedFrameDrain()
        },
    )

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
    private val swFormatMem = Memory(SW_RENDER_FORMAT.length + 1L).apply {
        val bytes = "$SW_RENDER_FORMAT\u0000".toByteArray(Charsets.US_ASCII)
        write(0L, bytes, 0, bytes.size)
    }
    private val swStrideMem = Memory(Native.POINTER_SIZE.toLong())
    private val fboMem = Memory(16)
    private val flipYMem = Memory(4).apply { setInt(0, FBO_READBACK_FLIP_Y) }

    fun setImmediateReadbackMode(enabled: Boolean) {
        offscreenGl?.setImmediateReadbackMode(enabled)
    }

    fun invalidateReadback() {
        readbackEpoch.incrementAndGet()
    }

    fun resetRenderFlags() {
        invalidateReadback()
        forceRedrawPending.set(false)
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
        forceRedrawPending.set(true)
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
                if (!forceSoftwareRender && !softwareRecovery) {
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
                            localRenderMode = if (shareRefAcquired) MpvRenderBackendMode.GL_SHARED_PBO else MpvRenderBackendMode.GL_PBO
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
                        localGl?.makeCurrent()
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
        val pixels = w.toLong() * h
        // Both BGRA write paths require a complete allocation. Saturating to Int.MAX_VALUE
        // would let native code write beyond the end of the buffer on an oversized request.
        require(w > 0 && h > 0 && pixels <= Int.MAX_VALUE / 4L) { "Invalid raster size $w x $h" }
        val byteCount = (pixels * 4L).toInt()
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

    fun useSoftwareAfterContextLoss() {
        softwareRecovery = true
    }

    private fun failedOutput(gen: Long, epoch: Long, mayBePriming: Boolean) {
        if (isReleased() || isWidMode() || epoch != readbackEpoch.get() || gen != currentOpenGeneration()) return
        val action = failurePolicy.onFailure(offscreenGl != null, mayBePriming)
        when (action) {
            RenderFailurePolicy.Action.WAIT -> Unit
            RenderFailurePolicy.Action.RETRY -> {
                // A paused stream may never receive another mpv update. Schedule a bounded
                // redraw, with no retry if the owner changed or another frame already won.
                val previousSuccess = lastSuccessfulDraw
                try {
                    renderThreadExecutor.schedule({
                        if (previousSuccess == lastSuccessfulDraw && epoch == readbackEpoch.get() &&
                            gen == currentOpenGeneration() && renderCtxPtr != null
                        ) triggerPausedFrameDrain()
                    }, 32L, TimeUnit.MILLISECONDS)
                } catch (_: RejectedExecutionException) {
                    // The render executor is already shutting down.
                }
            }
            RenderFailurePolicy.Action.SOFTWARE, RenderFailurePolicy.Action.ERROR ->
                onRepeatedFailure(gen, action == RenderFailurePolicy.Action.SOFTWARE)
        }
    }

    private fun drainRenderSignal() {
        val gen = currentOpenGeneration()
        val epoch = readbackEpoch.get()
        failurePolicy.begin(epoch)
        try {
            drainOutput()
        } catch (_: Exception) {
            failedOutput(gen, epoch, mayBePriming = false)
        } catch (_: OutOfMemoryError) {
            // Includes Skia/JNA native raster allocation failures.
            failedOutput(gen, epoch, mayBePriming = false)
        }
    }

    private fun drainOutput() {
        if (isReleased() || isRenderPaused() || isWidMode()) {
            pacingTick.clear()
            forceRedrawPending.set(false)
            return
        }
        val redrawRequested = forceRedrawPending.get()
        val paused = isPausedState()
        val multiView = isMultiView()
        val nowNs = System.nanoTime()
        val lastRenderNs = lastMultiViewRenderNs.get()
        val intervalNs = multiViewMinFrameIntervalNs()
        val delayNs = multiViewPacingDelayNs(
            isMultiView = multiView,
            forceRedraw = redrawRequested,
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
        // Clear signal ownership first. Any request after the atomic claim will enqueue
        // another drain, while a request racing pacing is consumed by this one.
        val forceRedraw = forceRedrawPending.getAndSet(false)
        val epoch = readbackEpoch.get()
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
            val updated = (flags and LibMpvNative.MPV_RENDER_UPDATE_FRAME) != 0L
            if (updated) {
                pendingVideoEpoch = epoch
                pendingVideoGeneration = gen
                pendingVideoOwner = owner
            }
            // Retrying the first failed frame consumes no new mpv update. Attribute it only
            // while the original seek, stream and output surface are still current.
            hasFrame = updated || (forceRedraw && pendingVideoEpoch == epoch &&
                pendingVideoGeneration == gen && pendingVideoOwner === owner)
            if (!hasFrame && !(forceRedraw && (failurePolicy.retryPending || hasNativeVideoDimensions()))) return

            val (w, h) = failurePolicy.boundedSize(currentTargetDimensions(), softwareRecovery)
            val (slot, isPooled) = acquireRasterSlot(w, h)
            try {
                val gl = offscreenGl
                var mpvRendered = false
                val ok = if (gl != null) {
                    if (paused || forceRedraw || lastReadbackEpoch != epoch) {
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
                if (!ok && !isReleased() && epoch == readbackEpoch.get()) {
                    failedOutput(gen, epoch, mayBePriming = mpvRendered && !paused && !forceRedraw && lastReadbackEpoch == epoch)
                }
                if (ok && !isReleased() && epoch == readbackEpoch.get()) {
                    lastReadbackEpoch = epoch
                    frameSnapshot = Image.makeRaster(slot.imageInfo, slot.data, w * 4)
                    pendingVideoOwner = null
                    failurePolicy.onSuccess()
                    lastSuccessfulDraw++
                    usedSlot = slot
                    usedSlotPooled = isPooled
                    renderedWidth = w
                    renderedHeight = h
                    frameNumber = poolSeq
                }
            } finally {
                if (!isPooled && usedSlot == null) slot.close()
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
        frame.syncDimensionsBeforePublish {
            if (!hasNativeVideoDimensions()) ensureVideoDimensionsSynced()
        }
        if (epoch == readbackEpoch.get()) onFramePublished(frame, hasFrame, gen, owner)
        else frame.release()
    }

    internal fun quiesceRenderContextLocked() {
        cancelIdleBufferReclaim()
        pacingTick.clear()
        synchronized(renderCtxLock) {
            clearRasterPool()
            val rPtr = renderCtxPtr
            renderCtxPtr = null
            val gl = offscreenGl
            if (rPtr != null) {
                gl?.makeCurrent()
                runCatching { LibMpvNative.api.mpv_render_context_set_update_callback(rPtr, null, null) }
                runCatching { LibMpvNative.api.mpv_render_context_free(rPtr) }
            }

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
        forceRedrawPending.set(false)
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

        /**
         * `MPV_RENDER_PARAM_SW_FORMAT` for software readback.
         *
         * The Skia raster pool already wraps buffers as `ColorType.BGRA_8888` + `ColorAlphaType.OPAQUE`.
         * Using opaque `"bgr0"` instead of `"bgra"` is required for `libmpv` builds without `zimg`
         * (including our pinned LGPL Linux `libmpv.so.2`), whose `draw_bmp.c` OSD/subtitle blender
         * rejects alpha-bearing target formats with `"Failed rendering OSD."` and drops all captions.
         */
        internal const val SW_RENDER_FORMAT = "bgr0"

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
            aspectMode: VideoAspectMode = VideoAspectMode.FIT,
        ): Pair<Int, Int> {
            val maxW = if (isMultiView) maxMultiViewW.coerceIn(160, 3840) else 3840
            val maxH = if (isMultiView) maxMultiViewH.coerceIn(90, 2160) else 2160
            val vw = viewportW.coerceIn(160, maxW)
            val vh = viewportH.coerceIn(90, maxH)
            if (videoW <= 0 || videoH <= 0) return vw to vh
            val widthScale = vw.toFloat() / videoW
            val heightScale = vh.toFloat() / videoH
            val viewportScale = if (aspectMode == VideoAspectMode.FILL) {
                maxOf(widthScale, heightScale)
            } else {
                minOf(widthScale, heightScale)
            }
            val scale = minOf(viewportScale, 1f, maxW.toFloat() / videoW, maxH.toFloat() / videoH)
            val targetW = ((videoW * scale).roundToInt()).coerceAtLeast(64) and 0x7FFFFFFE // even width
            val targetH = ((videoH * scale).roundToInt()).coerceAtLeast(64) and 0x7FFFFFFE
            return targetW to targetH
        }

        /**
         * With native captions, libmpv must first crop or stretch the video and then composite the
         * subtitle plane at the final display aspect. Scaling an already captioned 16:9 frame to
         * a square viewport would otherwise cut off both sides of long lines.
         */
        internal fun captionTargetSize(
            viewportW: Int,
            viewportH: Int,
            mode: VideoAspectMode,
        ): Pair<Int, Int>? {
            if (mode == VideoAspectMode.FIT || viewportW <= 0 || viewportH <= 0) return null
            val ratio = when (mode) {
                VideoAspectMode.RATIO_4_3 -> 4.0 / 3.0
                VideoAspectMode.RATIO_16_9 -> 16.0 / 9.0
                else -> viewportW.toDouble() / viewportH
            }
            val height = minOf(viewportH.toDouble(), viewportW / ratio, 2160.0, 3840.0 / ratio)
            val widthPx = (height * ratio).roundToInt().coerceAtLeast(2) and -2
            val heightPx = height.roundToInt().coerceAtLeast(2) and -2
            return widthPx to heightPx
        }

        /**
         * libmpv applies panscan and anamorphic overrides to source-aligned subtitles as well
         * as the video. Fit that plane inside the requested target so neither edge cues nor
         * authored glyph proportions are lost. Reflowable text can use the full target.
         */
        internal fun captionSafeAspect(
            requested: VideoAspectMode,
            codec: String?,
            useLibassForAss: Boolean,
        ): VideoAspectMode {
            val anchored = when (codec?.lowercase()) {
                "ass", "ssa" -> useLibassForAss
                "hdmv_pgs_subtitle", "pgssub", "pgs", "dvd_subtitle", "dvdsub", "vobsub",
                "dvb_subtitle", "dvbsub", "xsub" -> true
                else -> false
            }
            return if (anchored) VideoAspectMode.FIT else requested
        }

        internal data class AspectMpvOptions(
            val keepAspect: String,
            val videoAspectOverride: String,
            val panscan: Double,
        )

        internal fun resolveEffectiveAspectMpvOptions(
            initializedInWidMode: Boolean,
            aspectMode: VideoAspectMode,
            compositeCaptions: Boolean = false,
        ): AspectMpvOptions {
            val effectiveMode = if (initializedInWidMode || compositeCaptions) aspectMode else VideoAspectMode.FIT
            val (videoAspectOverride, panscan) = SharedMpvOptions.aspectModeProperties(effectiveMode)
            return AspectMpvOptions(
                keepAspect = "yes",
                videoAspectOverride = videoAspectOverride,
                panscan = panscan,
            )
        }
    }
}
