package com.dialbird.app.player

import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import io.github.peerless2012.ass.Ass
import io.github.peerless2012.ass.AssRender
import io.github.peerless2012.ass.AssTexType
import io.github.peerless2012.ass.AssTrack
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.AssHandlerConfig
import io.github.peerless2012.ass.media.factory.AssRenderersFactory
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal data class AssViewport(
    val width: Int,
    val height: Int,
    val scale: Float,
    val left: Float,
    val top: Float,
)

/** Rasterize at up to HD resolution and composite with one uniform scale, including Fill crop. */
internal fun assViewport(width: Int, height: Int, displayRatio: Float, fill: Boolean): AssViewport {
    val w = width.coerceAtLeast(1).toFloat()
    val h = height.coerceAtLeast(1).toFloat()
    val ratio = if (fill && displayRatio in 0.4f..3.2f) displayRatio else w / h
    val contentWidth = maxOf(w, h * ratio)
    val contentHeight = maxOf(h, w / ratio)
    val scale = maxOf(1f, maxOf(contentWidth, contentHeight) / 1920f, minOf(contentWidth, contentHeight) / 1080f)
    return AssViewport(
        (contentWidth / scale).roundToInt().coerceAtLeast(1),
        (contentHeight / scale).roundToInt().coerceAtLeast(1),
        scale,
        (w - contentWidth) / 2f,
        (h - contentHeight) / 2f,
    )
}

/**
 * Isolated `libass-android` ([Ass] / [AssRender] / [AssTrack]) and `ass-media:0.5.1`
 * ([AssHandler] / [AssRenderersFactory] / [AssSubtitleParserFactory]) subtitle overlay controller
 * rendering styled ASS/SSA frames onto a dedicated transparent overlay [SurfaceView]
 * (`PixelFormat.TRANSLUCENT`, `setZOrderMediaOverlay(true)`), completely decoupled from
 * tunneled Dolby Vision / HDR hardware video surfaces.
 *
 * All native `libass` calls are guarded against missing native libraries so JVM unit tests
 * and fallback paths remain crash-free.
 */
@OptIn(UnstableApi::class)
class AssOverlayController {

    private val lock = Any()
    private val nativeLock = Any()
    private var renderEpoch = 0L
    private var paintedEpoch = -1L
    private var sizeDirty = true
    private var displayRatio = 0f
    private var fill = false

    private fun invalidateFrameLocked() {
        renderEpoch++
        pendingVideoTimeMs.set(Long.MIN_VALUE)
    }

    private fun invalidateSizesLocked() {
        sizeDirty = true
        invalidateFrameLocked()
    }
    private var ass: Ass? = null
    private var assRender: AssRender? = null
    private var assTrack: AssTrack? = null
    private var boundAssHandler: AssHandler? = null
    private var boundAssRender: AssRender? = null
    private var surfaceView: SurfaceView? = null
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    @Volatile
    private var surfaceReady: Boolean = false
    @Volatile
    private var hasReceivedNativeVideoTimeCallback: Boolean = false
    private var hasDrawnFrame: Boolean = false
    private var captionOffsetMs = 0L

    fun updateCaptionOffsetMs(value: Long) {
        synchronized(lock) {
            if (captionOffsetMs == value) return
            captionOffsetMs = value
            invalidateFrameLocked()
        }
        _renderRevision.update { it + 1 }
    }
    @Volatile private var released: Boolean = false
    private var hdrBrightnessPercent: Int = PgsMergeSubtitleParserFactory.MAX_BRIGHTNESS_PERCENT
    private var drawPaint: Paint? = null
    private var drawPaintDirty: Boolean = true
    private val _renderRevision = MutableStateFlow(0)
    val renderRevision: StateFlow<Int> = _renderRevision.asStateFlow()

    // P59: Offload libass CPU rasterization and lockCanvas() from Media3's videoTimeCallback
    // thread onto a dedicated single-thread daemon executor with latest-timestamp conflation.
    private val pendingVideoTimeMs = AtomicLong(Long.MIN_VALUE)
    private val renderScheduled = AtomicBoolean(false)
    @Volatile
    private var renderExecutorRef: ExecutorService? = null
    private val renderExecutorLock = Any()
    private val renderDrainTask = Runnable { drainPendingVideoTimeRender() }

    private fun getOrCreateRenderExecutor(): ExecutorService? {
        if (released) return null
        renderExecutorRef?.let { return it }
        return synchronized(renderExecutorLock) {
            if (released) {
                null
            } else {
                renderExecutorRef ?: Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "dialbird-ass-render").apply { isDaemon = true }
                }.also { renderExecutorRef = it }
            }
        }
    }

    fun requestFallbackFrame(timeMs: Long, playing: Boolean) = synchronized(lock) {
        if (!released && surfaceReady && (!playing || !isDrivenByNativeVideoTimeCallback)) {
            enqueueVideoTimeRender(timeMs)
        }
    }

    fun onSeek() {
        synchronized(lock) {
            invalidateFrameLocked()
            if (hasDrawnFrame) surfaceView?.holder?.let(::clearCanvasLocked)
            hasDrawnFrame = false
        }
        _renderRevision.update { it + 1 }
    }

    private fun enqueueVideoTimeRender(timeMs: Long) {
        pendingVideoTimeMs.set(timeMs)
        if (renderScheduled.compareAndSet(false, true)) {
            val exec = getOrCreateRenderExecutor()
            if (exec == null) {
                renderScheduled.set(false)
                return
            }
            try {
                exec.execute(renderDrainTask)
            } catch (_: RejectedExecutionException) {
                renderScheduled.set(false)
            }
        }
    }

    private fun drainPendingVideoTimeRender() {
        try {
            while (!released) {
                val epoch: Long
                val timeMs = synchronized(lock) {
                    epoch = renderEpoch
                    pendingVideoTimeMs.getAndSet(Long.MIN_VALUE)
                }
                if (timeMs == Long.MIN_VALUE) break
                if (surfaceReady) renderAtTimeMs(timeMs, epoch)
            }
        } finally {
            renderScheduled.set(false)
            if (!released && pendingVideoTimeMs.get() != Long.MIN_VALUE && renderScheduled.compareAndSet(false, true)) {
                val exec = getOrCreateRenderExecutor()
                if (exec == null) {
                    renderScheduled.set(false)
                } else {
                    try {
                        exec.execute(renderDrainTask)
                    } catch (_: RejectedExecutionException) {
                        renderScheduled.set(false)
                    }
                }
            }
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            synchronized(lock) {
                if (surfaceView?.holder !== holder || released) return
                surfaceReady = true
                invalidateSizesLocked()
                hasDrawnFrame = false
                clearCanvasLocked(holder)
            }
            _renderRevision.update { it + 1 }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            synchronized(lock) {
                if (surfaceView?.holder !== holder || released) return
                surfaceWidth = width
                surfaceHeight = height
                surfaceReady = width > 0 && height > 0
                hasDrawnFrame = false
                invalidateSizesLocked()
            }
            _renderRevision.update { it + 1 }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            synchronized(lock) {
                if (surfaceView?.holder !== holder) return
                invalidateFrameLocked()
                surfaceReady = false
                hasDrawnFrame = false
            }
        }
    }

    val isTrackLoaded: Boolean
        get() = synchronized(lock) {
            if (released) return@synchronized false
            if (assTrack != null) return@synchronized true
            val handler = boundAssHandler ?: return@synchronized false
            handler.track != null && (boundAssRender != null || handler.render != null)
        }

    /**
     * `true` once a bound `ass-media` [AssHandler] is actively driving renders through
     * `videoTimeCallback`. Callers should NOT run a concurrent Compose polling loop when
     * this is `true` (`PL-P1-4`).
     */
    val isDrivenByNativeVideoTimeCallback: Boolean
        get() = synchronized(lock) {
            !released && assTrack == null && boundAssHandler != null && hasReceivedNativeVideoTimeCallback
        }

    /**
     * `true` when rendering is backed by a bound `ass-media` [AssHandler] (rather than a
     * manually loaded [assTrack]).
     */
    val hasBoundAssHandler: Boolean
        get() = synchronized(lock) {
            !released && assTrack == null && boundAssHandler != null
        }

    /**
     * Binds a Media3 `ass-media:0.5.1` [AssHandler] to this overlay controller so embedded MKV
     * and external ASS/SSA subtitle tracks render on the isolated overlay [SurfaceView].
     */
    fun bindAssHandler(handler: AssHandler?) {
        synchronized(nativeLock) {
            synchronized(lock) {
                if (released) return
                if (boundAssHandler === handler) return
                boundAssHandler?.let { prev ->
                    runCatching {
                        prev.renderCallback = null
                        prev.videoTimeCallback = null
                    }
                }
                boundAssHandler = handler
                boundAssRender = handler?.render
                hasReceivedNativeVideoTimeCallback = false
                hasDrawnFrame = false
                invalidateSizesLocked()
                if (handler != null) {
                    handler.renderCallback = { render ->
                        synchronized(lock) {
                            if (boundAssHandler === handler && !released) {
                                boundAssRender = render
                                hasDrawnFrame = false
                                invalidateSizesLocked()
                                if (render == null) {
                                    surfaceView?.holder?.let { h ->
                                        if (surfaceReady && h.surface?.isValid == true) {
                                            clearCanvasLocked(h)
                                        }
                                    }
                                }
                            }
                        }
                        _renderRevision.update { it + 1 }
                    }
                    // H23/P59: ass-media:0.5.1 delivers videoTimeCallback in microseconds; convert to ms for libass,
                    // ignore negative sentinels, and offload CPU rasterization onto the conflated render executor.
                    handler.videoTimeCallback = { timeUs ->
                        val timeMs = nativeVideoTimeUsToMs(timeUs)
                        if (timeMs != null) synchronized(lock) {
                            if (boundAssHandler === handler && !released && assTrack == null) {
                                hasReceivedNativeVideoTimeCallback = true
                                if (surfaceReady) enqueueVideoTimeRender(timeMs)
                            }
                        }
                    }
                    invalidateSizesLocked()
                } else if (assTrack == null) {
                    surfaceView?.holder?.let { h ->
                        if (surfaceReady && h.surface?.isValid == true) {
                            clearCanvasLocked(h)
                        }
                    }
                }
                _renderRevision.update { it + 1 }
            }
        }
    }

    /**
     * Attaches an isolated transparent overlay [SurfaceView] above the video surface without
     * interfering with tunneled Dolby Vision / MediaCodec video output.
     */
    fun attachSurfaceView(view: SurfaceView) {
        synchronized(lock) {
            if (released) return
            if (surfaceView === view) return
            detachSurfaceViewLocked()
            view.setZOrderMediaOverlay(true)
            view.holder.setFormat(PixelFormat.TRANSLUCENT)
            surfaceView = view
            view.holder.addCallback(surfaceCallback)
            val frame = view.holder.surfaceFrame
            if (frame != null && frame.width() > 0 && frame.height() > 0) {
                surfaceWidth = frame.width()
                surfaceHeight = frame.height()
                surfaceReady = view.holder.surface?.isValid == true
                invalidateSizesLocked()
            }
        }
        _renderRevision.update { it + 1 }
    }

    /** A delayed release from the old composition must not clear a replacement overlay. */
    fun detachSurfaceView(view: SurfaceView): Boolean = synchronized(lock) {
        if (surfaceView !== view) return@synchronized false
        detachSurfaceViewLocked()
        true
    }

    private fun detachSurfaceViewLocked() {
        invalidateFrameLocked()
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = null
        surfaceReady = false
        surfaceWidth = 0
        surfaceHeight = 0
        hasDrawnFrame = false
    }

    /** Updates the video storage dimensions used by libass layout scaling. */
    fun setVideoSize(width: Int, height: Int, ratio: Float = 0f, cropToFill: Boolean = false) {
        synchronized(lock) {
            if (released || width <= 0 || height <= 0) return
            val dar = ratio.takeIf { it in 0.4f..3.2f } ?: (width.toFloat() / height)
            if (videoWidth == width && videoHeight == height && displayRatio == dar && fill == cropToFill) return
            videoWidth = width
            videoHeight = height
            displayRatio = dar
            fill = cropToFill
            invalidateSizesLocked()
        }
        _renderRevision.update { it + 1 }
    }

    /** Optional HDR SDR-white dimming (`30..100`) applied when compositing ASS bitmaps over HDR video. */
    fun setHdrBrightnessPercent(brightnessPercent: Int) {
        synchronized(lock) {
            val clamped = PgsMergeSubtitleParserFactory.clampBrightnessPercent(brightnessPercent)
            if (clamped == hdrBrightnessPercent) return
            hdrBrightnessPercent = clamped
            drawPaintDirty = true
            invalidateFrameLocked()
        }
        _renderRevision.update { it + 1 }
    }

    private fun ensureDrawPaintLocked(): Paint {
        val paint = drawPaint ?: Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).also { drawPaint = it }
        if (drawPaintDirty) {
            if (hdrBrightnessPercent >= PgsMergeSubtitleParserFactory.MAX_BRIGHTNESS_PERCENT) {
                paint.colorFilter = null
            } else {
                val scale = PgsMergeSubtitleParserFactory.computeBrightnessScale(hdrBrightnessPercent)
                paint.colorFilter = ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            scale, 0f, 0f, 0f, 0f,
                            0f, scale, 0f, 0f, 0f,
                            0f, 0f, scale, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    ),
                )
            }
            drawPaintDirty = false
        }
        return paint
    }

    /** Loads a full ASS/SSA subtitle script from raw UTF-8/UTF-16 bytes. */
    fun loadAssTrack(bytes: ByteArray): Boolean = synchronized(nativeLock) {
        synchronized(lock) {
            if (released || bytes.isEmpty()) return false
            val engine = ensureNativeEngineLocked() ?: return false
            val render = assRender ?: return false
            return try {
                val nextTrack = engine.createTrack()
                try {
                    nextTrack.readBuffer(bytes, 0, bytes.size)
                } catch (t: Throwable) {
                    runCatching { nextTrack.release() }
                    throw t
                }
                val prevTrack = assTrack
                assTrack = nextTrack
                render.setTrack(nextTrack)
                invalidateSizesLocked()
                hasDrawnFrame = false
                runCatching { prevTrack?.release() }
                _renderRevision.update { it + 1 }
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    /** M165: Clears a previously drawn ASS frame when subtitles are disabled while paused. */
    fun clearIfStale() = synchronized(lock) {
        if (released || !hasDrawnFrame) return@synchronized
        if (assTrack == null && boundAssHandler?.track == null) {
            surfaceView?.holder?.takeIf { it.surface?.isValid == true }?.let { clearCanvasLocked(it) }
            hasDrawnFrame = false
        }
    }

    /** Loads a full ASS/SSA subtitle script from text. */
    fun loadAssTrack(text: String): Boolean {
        if (text.isBlank()) return false
        return loadAssTrack(text.toByteArray(Charsets.UTF_8))
    }

    private data class RenderTarget(
        val holder: SurfaceHolder,
        val renderer: AssRender,
        val viewport: AssViewport,
        val epoch: Long,
        val timeMs: Long,
        val paint: Paint,
        val alreadyDrawn: Boolean,
    )

    private fun renderTarget(timeMs: Long, expectedEpoch: Long): RenderTarget? = synchronized(lock) {
        if (released || !surfaceReady || expectedEpoch != renderEpoch || surfaceWidth <= 0 || surfaceHeight <= 0) {
            return@synchronized null
        }
        val holder = surfaceView?.holder ?: return@synchronized null
        if (holder.surface?.isValid != true) return@synchronized null
        val renderer = if (assTrack != null) assRender else {
            if (boundAssHandler?.track == null) return@synchronized null
            boundAssRender ?: boundAssHandler?.render
        } ?: return@synchronized null
        val viewport = assViewport(surfaceWidth, surfaceHeight, displayRatio, fill)
        if (sizeDirty) {
            sizeDirty = false
            applyRenderSizesLocked(viewport)
        }
        RenderTarget(
            holder, renderer, viewport, renderEpoch, timeMs,
            ensureDrawPaintLocked(), hasDrawnFrame && paintedEpoch == renderEpoch,
        )
    }

    private fun owns(target: RenderTarget): Boolean = synchronized(lock) {
        !released && surfaceReady && renderEpoch == target.epoch && surfaceView?.holder === target.holder
    }

    /** Serialize native track access separately from UI state and never hold a lock for a canvas wait. */
    fun renderAtTimeMs(timeMs: Long): Boolean = renderAtTimeMs(timeMs, synchronized(lock) { renderEpoch })

    private fun renderAtTimeMs(timeMs: Long, epoch: Long): Boolean {
        val target: RenderTarget
        val frame = synchronized(nativeLock) {
            val adjusted = synchronized(lock) { subtitleTimeMs(timeMs, captionOffsetMs) }
            if (adjusted == null) {
                synchronized(lock) {
                    if (epoch == renderEpoch && hasDrawnFrame) {
                        surfaceView?.holder?.let(::clearCanvasLocked)
                        hasDrawnFrame = false
                    }
                }
                return true
            }
            target = renderTarget(adjusted, epoch) ?: return false
            try {
                target.renderer.renderFrame(target.timeMs, AssTexType.BITMAP_RGBA)
            } catch (_: Throwable) {
                return false
            }
        }
        if (!owns(target)) return false
        if (frame == null) {
            synchronized(lock) {
                if (epoch == renderEpoch && hasDrawnFrame) {
                    clearCanvasLocked(target.holder)
                    hasDrawnFrame = false
                }
            }
            return true
        }
        if (frame.changed == 0 && target.alreadyDrawn) return true
        val holder = target.holder
        val canvas = acquireCanvas(holder) ?: return false
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            if (!owns(target)) return false
            canvas.translate(target.viewport.left, target.viewport.top)
            canvas.scale(target.viewport.scale, target.viewport.scale)
            frame.images?.let { images ->
                for (tex in images) {
                    val bitmap = tex.bitmap ?: continue
                    if (!bitmap.isRecycled) {
                        canvas.drawBitmap(bitmap, tex.x.toFloat(), tex.y.toFloat(), target.paint)
                    }
                }
            }
        } finally {
            runCatching { holder.unlockCanvasAndPost(canvas) }
        }
        synchronized(lock) {
            if (epoch == renderEpoch) {
                hasDrawnFrame = true
                paintedEpoch = epoch
            }
        }
        return true
    }

    /** Clears the currently loaded ASS track and wipes the transparent overlay canvas. */
    fun clear() {
        pendingVideoTimeMs.set(Long.MIN_VALUE)
        synchronized(nativeLock) {
            synchronized(lock) {
                invalidateFrameLocked()
                val prevTrack = assTrack
                assTrack = null
                runCatching { assRender?.setTrack(null) }
                runCatching { prevTrack?.release() }
                hasDrawnFrame = false
                surfaceView?.holder?.let { holder ->
                    if (surfaceReady && holder.surface?.isValid == true) {
                        clearCanvasLocked(holder)
                    }
                }
            }
        }
    }

    /** Releases native libass resources and detaches the overlay [SurfaceView] idempotently. */
    fun release() {
        pendingVideoTimeMs.set(Long.MIN_VALUE)
        val execToShutdown = synchronized(renderExecutorLock) {
            if (released) return
            released = true
            val prev = renderExecutorRef
            renderExecutorRef = null
            prev
        }
        synchronized(nativeLock) {
            synchronized(lock) {
                val track = assTrack
                val render = assRender
                val engine = ass
                val handler = boundAssHandler
                assTrack = null
                assRender = null
                ass = null
                boundAssHandler = null
                boundAssRender = null
                hasReceivedNativeVideoTimeCallback = false
                runCatching {
                    handler?.renderCallback = null
                    handler?.videoTimeCallback = null
                }
                detachSurfaceViewLocked()
                runCatching { render?.setTrack(null) }
                runCatching { track?.release() }
                runCatching { render?.release() }
                runCatching { engine?.release() }
            }
        }
        runCatching { execToShutdown?.shutdownNow() }
    }

    private fun ensureNativeEngineLocked(): Ass? {
        if (released) return null
        ass?.let { existing ->
            if (assRender == null) {
                assRender = runCatching { existing.createRender() }.getOrNull()
            }
            return if (assRender != null) existing else null
        }
        return try {
            val createdAss = Ass()
            val createdRender = try {
                createdAss.createRender()
            } catch (t: Throwable) {
                runCatching { createdAss.release() }
                throw t
            }
            ass = createdAss
            assRender = createdRender
            invalidateSizesLocked()
            createdAss
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyRenderSizesLocked(viewport: AssViewport) {
        val storageH = videoHeight.takeIf { it > 0 } ?: viewport.height
        val storageW = if (displayRatio > 0f) (displayRatio * storageH).roundToInt() else viewport.width
        boundAssHandler?.let { handler ->
            runCatching { handler.onSurfaceSizeChanged(viewport.width, viewport.height) }
            runCatching { handler.setVideoSize(storageW, storageH) }
        }
        val render = if (assTrack != null) assRender else boundAssRender ?: boundAssHandler?.render
        render?.let {
            runCatching { it.setFrameSize(viewport.width, viewport.height) }
            runCatching { it.setStorageSize(storageW, storageH) }
        }
    }

    private fun acquireCanvas(holder: SurfaceHolder) =
        runCatching { holder.lockHardwareCanvas() }.getOrNull()
            ?: runCatching { holder.lockCanvas() }.getOrNull()

    private fun clearCanvasLocked(holder: SurfaceHolder) {
        val epoch = renderEpoch
        val executor = getOrCreateRenderExecutor() ?: return
        try {
            executor.execute {
                val current = synchronized(lock) {
                    !released && surfaceReady && surfaceView?.holder === holder && renderEpoch == epoch &&
                        !(hasDrawnFrame && paintedEpoch == epoch)
                }
                if (!current || holder.surface?.isValid != true) return@execute
                val canvas = acquireCanvas(holder) ?: return@execute
                try {
                    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                } finally {
                    runCatching { holder.unlockCanvasAndPost(canvas) }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Controller release already shut down the render queue.
        }
    }

    companion object {
        /** Creates an `ass-media:0.5.1` [AssHandler] when native `libass` is available, or `null` otherwise. */
        fun createOverlayAssHandler(
            config: AssHandlerConfig = AssHandlerConfig(),
        ): AssHandler? {
            if (!isNativeLibraryAvailable()) return null
            return runCatching {
                AssHandler(AssRenderType.OVERLAY_CANVAS, config)
            }.getOrNull()
        }

        /** Wraps [delegate] with [AssRenderersFactory] when [assHandler] is non-null. */
        fun wrapRenderersFactory(
            delegate: RenderersFactory,
            assHandler: AssHandler?,
        ): RenderersFactory = if (assHandler != null) {
            AssRenderersFactory(assHandler, delegate)
        } else {
            delegate
        }

        /**
         * Builds the Media3 [SubtitleParser.Factory] wiring `ass-media:0.5.1` ([AssSubtitleParserFactory])
         * alongside [PgsMergeSubtitleParserFactory] display-set replacement + HDR dimming support.
         */
        fun createSubtitleParserFactory(
            assHandler: AssHandler?,
            fallback: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
        ): SubtitleParser.Factory {
            val base: SubtitleParser.Factory = if (assHandler != null) {
                AssSubtitleParserFactory(assHandler)
            } else {
                fallback
            }
            return PgsMergeSubtitleParserFactory(base, useDisplaySetReplacement = true)
        }

        // Both native callbacks and fallback paints enter here with the original video time.
        internal fun subtitleTimeMs(videoMs: Long, offsetMs: Long): Long? = when {
            videoMs < 0L || videoMs < offsetMs -> null
            offsetMs < 0L && videoMs > Long.MAX_VALUE + offsetMs -> Long.MAX_VALUE
            else -> videoMs - offsetMs
        }

        /** H23: Converts `ass-media` microsecond video-time callback to `libass` milliseconds, rejecting negative sentinels. */
        internal fun nativeVideoTimeUsToMs(timeUs: Long): Long? =
            if (timeUs < 0L) null else timeUs / 1_000L

        /** Best-effort probe returning `true` only when native `libass` / `libasskt` is loadable. */
        fun isNativeLibraryAvailable(): Boolean = nativeLibraryAvailable

        private val nativeLibraryAvailable by lazy {
            try {
                val probe = Ass()
                probe.release()
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            } catch (_: Throwable) {
                false
            }
        }
    }
}
