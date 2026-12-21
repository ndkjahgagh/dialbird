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
        }
        _renderRevision.update { it + 1 }
    }
    private var released: Boolean = false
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
                val timeMs = pendingVideoTimeMs.getAndSet(Long.MIN_VALUE)
                if (timeMs == Long.MIN_VALUE) break
                if (surfaceReady) {
                    renderAtTimeMs(timeMs)
                }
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
                surfaceReady = true
                hasDrawnFrame = false
                clearCanvasLocked(holder)
            }
            _renderRevision.update { it + 1 }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            synchronized(lock) {
                surfaceWidth = width
                surfaceHeight = height
                surfaceReady = width > 0 && height > 0
                hasDrawnFrame = false
                applyRenderSizesLocked()
            }
            _renderRevision.update { it + 1 }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            synchronized(lock) {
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
            pendingVideoTimeMs.set(Long.MIN_VALUE)
            if (handler != null) {
                handler.renderCallback = { render ->
                    synchronized(lock) {
                        if (boundAssHandler === handler && !released) {
                            boundAssRender = render
                            hasDrawnFrame = false
                            applyRenderSizesLocked()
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
                    if (timeMs != null) {
                        if (!hasReceivedNativeVideoTimeCallback) {
                            hasReceivedNativeVideoTimeCallback = true
                        }
                        if (surfaceReady && !released) {
                            enqueueVideoTimeRender(timeMs)
                        }
                    }
                }
                applyRenderSizesLocked()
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
            view.holder.addCallback(surfaceCallback)
            surfaceView = view
            val frame = view.holder.surfaceFrame
            if (frame != null && frame.width() > 0 && frame.height() > 0) {
                surfaceWidth = frame.width()
                surfaceHeight = frame.height()
                surfaceReady = view.holder.surface?.isValid == true
                applyRenderSizesLocked()
            }
        }
        _renderRevision.update { it + 1 }
    }

    fun detachSurfaceView() {
        synchronized(lock) {
            detachSurfaceViewLocked()
        }
    }

    private fun detachSurfaceViewLocked() {
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = null
        surfaceReady = false
        surfaceWidth = 0
        surfaceHeight = 0
        hasDrawnFrame = false
    }

    /** Updates the video storage dimensions used by libass layout scaling. */
    fun setVideoSize(width: Int, height: Int) {
        synchronized(lock) {
            if (released || width <= 0 || height <= 0) return
            videoWidth = width
            videoHeight = height
            applyRenderSizesLocked()
        }
    }

    /** Optional HDR SDR-white dimming (`30..100`) applied when compositing ASS bitmaps over HDR video. */
    fun setHdrBrightnessPercent(brightnessPercent: Int) {
        synchronized(lock) {
            val clamped = PgsMergeSubtitleParserFactory.clampBrightnessPercent(brightnessPercent)
            if (clamped == hdrBrightnessPercent) return
            hdrBrightnessPercent = clamped
            drawPaintDirty = true
            hasDrawnFrame = false
        }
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

    /** Registers an embedded font attachment (e.g. from MKV/Plex) with the native libass engine. */
    fun addFont(name: String, data: ByteArray): Boolean = synchronized(lock) {
        if (released || name.isBlank() || data.isEmpty()) return false
        val engine = ensureNativeEngineLocked() ?: return false
        runCatching {
            engine.addFont(name, data)
            true
        }.getOrDefault(false)
    }

    /** Loads a full ASS/SSA subtitle script from raw UTF-8/UTF-16 bytes. */
    fun loadAssTrack(bytes: ByteArray): Boolean = synchronized(lock) {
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
            applyRenderSizesLocked()
            hasDrawnFrame = false
            runCatching { prevTrack?.release() }
            _renderRevision.update { it + 1 }
            true
        } catch (_: Throwable) {
            false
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

    /** Feeds an incremental MKV/streaming ASS dialogue chunk into the currently loaded track. */
    fun appendDialogueChunk(startTimeMs: Long, durationMs: Long, data: ByteArray): Boolean = synchronized(lock) {
        val track = assTrack ?: return false
        if (released || data.isEmpty()) return false
        runCatching {
            track.readChunk(startTimeMs, durationMs, data, 0, data.size)
            hasDrawnFrame = false
            true
        }.getOrDefault(false)
    }

    /**
     * Renders the active ASS/SSA track at [timeMs] onto the attached translucent [SurfaceView].
     * Returns `true` if a frame was rendered or preserved cleanly, or `false` if unavailable.
     */
    fun renderAtTimeMs(timeMs: Long): Boolean = synchronized(lock) {
        if (released || !surfaceReady || surfaceWidth <= 0 || surfaceHeight <= 0) return false
        val hasDirectTrack = assTrack != null
        val handlerTrack = boundAssHandler?.track
        if (!hasDirectTrack && handlerTrack == null) {
            // M165: Clear any previously drawn ASS subtitle frame when the ASS track is turned off.
            if (hasDrawnFrame) {
                surfaceView?.holder?.takeIf { it.surface?.isValid == true }?.let { clearCanvasLocked(it) }
                hasDrawnFrame = false
            }
            return false
        }
        val render = if (hasDirectTrack) {
            assRender
        } else {
            boundAssRender ?: boundAssHandler?.render
        } ?: return false
        val holder = surfaceView?.holder ?: return false
        if (holder.surface?.isValid != true) return false

        val subtitleTime = subtitleTimeMs(timeMs, captionOffsetMs)
        if (subtitleTime == null) {
            if (hasDrawnFrame) clearCanvasLocked(holder)
            hasDrawnFrame = false
            return true
        }
        val frame = try {
            render.renderFrame(subtitleTime, AssTexType.BITMAP_RGBA)
        } catch (_: Throwable) {
            return false
        }

        if (frame == null) {
            if (hasDrawnFrame) {
                clearCanvasLocked(holder)
                hasDrawnFrame = false
            }
            return true
        }
        if (frame.changed == 0 && hasDrawnFrame) {
            return true
        }

        val canvas = try {
            holder.lockCanvas()
        } catch (_: Throwable) {
            null
        } ?: return false
        try {
            val paint = ensureDrawPaintLocked()
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val images = frame.images
            if (images != null) {
                for (tex in images) {
                    val bmp = tex.bitmap ?: continue
                    if (!bmp.isRecycled) {
                        canvas.drawBitmap(bmp, tex.x.toFloat(), tex.y.toFloat(), paint)
                    }
                }
            }
            hasDrawnFrame = true
        } finally {
            runCatching { holder.unlockCanvasAndPost(canvas) }
        }
        return true
    }

    /** Clears the currently loaded ASS track and wipes the transparent overlay canvas. */
    fun clear() {
        pendingVideoTimeMs.set(Long.MIN_VALUE)
        synchronized(lock) {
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

    /** Releases native libass resources and detaches the overlay [SurfaceView] idempotently. */
    fun release() {
        pendingVideoTimeMs.set(Long.MIN_VALUE)
        val execToShutdown = synchronized(renderExecutorLock) {
            val prev = renderExecutorRef
            renderExecutorRef = null
            prev
        }
        synchronized(lock) {
            if (released) return
            released = true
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
            applyRenderSizesLocked()
            createdAss
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyRenderSizesLocked() {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val storageW = if (videoWidth > 0) videoWidth else surfaceWidth
        val storageH = if (videoHeight > 0) videoHeight else surfaceHeight
        assRender?.let { render ->
            runCatching { render.setFrameSize(surfaceWidth, surfaceHeight) }
            runCatching { render.setStorageSize(storageW, storageH) }
        }
        (boundAssRender ?: boundAssHandler?.render)?.let { render ->
            runCatching { render.setFrameSize(surfaceWidth, surfaceHeight) }
            runCatching { render.setStorageSize(storageW, storageH) }
        }
        boundAssHandler?.let { handler ->
            runCatching { handler.onSurfaceSizeChanged(surfaceWidth, surfaceHeight) }
            if (videoWidth > 0 && videoHeight > 0) {
                runCatching { handler.setVideoSize(videoWidth, videoHeight) }
            }
        }
    }

    private fun clearCanvasLocked(holder: SurfaceHolder) {
        val canvas = runCatching { holder.lockCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        } finally {
            runCatching { holder.unlockCanvasAndPost(canvas) }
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
