package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ContentChangeMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

enum class MpvRenderBackendMode {
    GL_PBO,
    GL_SHARED_PBO,
    SW,
}

data class SlotRenderFrame(
    val image: Image,
    val width: Int,
    val height: Int,
    val frameNumber: Long,
    val renderBackend: MpvRenderBackendMode,
)

/**
 * Production LGPL `libmpv-2.dll` implementation of Dialbird's KMP [PlaybackEngine].
 *
 * Uses Phase 0B Approach A2 (`GL_PBO`: hidden offscreen WGL FBO + async double-buffered PBO
 * copied natively into a pooled ring of off-heap `Surface.makeRasterDirect` buffers) with
 * automatic `MPV_RENDER_API_TYPE_SW` fallback on headless/VM GPUs and optional `GL_SHARED`
 * context sharing (`-Ddialbird.mpv.glShared=true`).
 */
class LibMpvPlaybackEngine(
    private val paths: WindowsPlatformPaths = WindowsPlatformPaths.detect(),
    private val cacheSubdirName: String = "mpv-cache",
    private val preferGlShared: Boolean = java.lang.Boolean.getBoolean("dialbird.mpv.glShared"),
    private val forceSoftwareRender: Boolean = java.lang.Boolean.getBoolean("dialbird.mpv.forceSw"),
    private val useCustomGlRender: Boolean = true,
) : PlaybackEngine {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val slotPlayers = ConcurrentHashMap<Int, MpvSlotPlayer>()
    private val frameFlows = ConcurrentHashMap<Int, MutableStateFlow<SlotRenderFrame?>>()
    private val trackJson = Json { ignoreUnknownKeys = true }

    @Volatile
    private var focusedAudioSlotId: Int = 0

    @Volatile
    private var globalCaptionOffsetMs: Long = 0L

    @Volatile
    private var globalAudioSyncOffsetMs: Int = 0

    @Volatile
    private var globalLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF

    @Volatile
    private var backgroundAudioOnly: Boolean = false

    @Volatile
    private var sharedGlRootContext: Pointer? = null

    fun frameFlow(slotId: Int): StateFlow<SlotRenderFrame?> =
        frameFlows.getOrPut(slotId) { MutableStateFlow(null) }.asStateFlow()

    fun setSurfaceViewportSize(slotId: Int, widthPx: Int, heightPx: Int) {
        slotPlayers[slotId]?.updateViewportSize(widthPx, heightPx)
    }

    fun getSlotMute(slotId: Int): Boolean = slotPlayers[slotId]?.userMuted ?: false

    fun setSlotMute(slotId: Int, muted: Boolean) {
        slotPlayers[slotId]?.setUserMuted(muted)
    }

    fun activeRenderMode(slotId: Int): MpvRenderBackendMode? = slotPlayers[slotId]?.activeRenderMode

    override fun acquireSlot(slotId: Int): PlayerSlotHandle =
        slotPlayers.computeIfAbsent(slotId) { id ->
            MpvSlotPlayer(id).also { player ->
                _slots.update { cur ->
                    if (id in cur) cur else cur + (id to PlayerSlotState(slotId = id))
                }
                listeners.forEach { runCatching { it.onPoolChanged() } }
            }
        }

    override fun releaseSlot(slotId: Int) {
        slotPlayers.remove(slotId)?.releaseInternal()
        frameFlows.remove(slotId)?.value = null
        _slots.update { it - slotId }
        listeners.forEach {
            runCatching { it.onPoolChanged() }
            runCatching { it.onPlaybackActivityChanged() }
        }
    }

    override fun supportsSoftwareVideoDecoder(): Boolean = true

    override fun recommendedMaxMultiViewSlots(): Int = 4

    override fun setBackgroundAudioOnly(enabled: Boolean) {
        backgroundAudioOnly = enabled
        slotPlayers.values.forEach { it.setVideoRenderPaused(enabled) }
    }

    override fun setFocusedAudioSlot(slotId: Int) {
        focusedAudioSlotId = slotId
        slotPlayers.values.forEach { it.syncEffectiveAudioMute() }
    }

    override fun updateCaptionOffsetMs(offsetMs: Long) {
        globalCaptionOffsetMs = offsetMs
        slotPlayers.values.forEach { it.applySubDelayMs(offsetMs) }
    }

    override fun updateAudioSyncOffsetMs(offsetMs: Int) {
        globalAudioSyncOffsetMs = offsetMs
        slotPlayers.values.forEach { it.setAudioDelayMs(offsetMs.toLong()) }
    }

    override fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        globalLoudnessMode = mode
        slotPlayers.values.forEach { it.setLoudnessMode(mode) }
    }

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        slotPlayers[slotId]?.applyEngineConfig(config)
    }

    override fun releaseAll() {
        val ids = slotPlayers.keys.toList()
        ids.forEach(::releaseSlot)
        engineScope.cancel()
    }

    override fun addListener(listener: PlaybackEngineListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        listeners.remove(listener)
    }

    private fun updateSlotState(slotId: Int, transform: (PlayerSlotState) -> PlayerSlotState) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: PlayerSlotState(slotId = slotId)
            cur + (slotId to transform(prev))
        }
    }

    private inner class RasterPoolSlot(
        val width: Int,
        val height: Int,
        val memory: Memory,
        val surface: Surface,
    ) : AutoCloseable {
        override fun close() {
            runCatching { surface.close() }
        }
    }

    private inner class MpvSlotPlayer(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        private val released = AtomicBoolean(false)
        private val initLock = Any()
        private val renderSignal = AtomicBoolean(false)
        private val openGeneration = AtomicLong(0L)

        @Volatile
        private var mpvPtr: Pointer? = null

        @Volatile
        private var renderCtxPtr: Pointer? = null

        @Volatile
        private var offscreenGl: Win32GlContext.OffscreenPboSurface? = null

        @Volatile
        var activeRenderMode: MpvRenderBackendMode = MpvRenderBackendMode.SW
            private set

        @Volatile
        private var currentConfig: SlotPlaybackConfig = SlotPlaybackConfig()

        @Volatile
        private var currentRequest: ResolvedPlaybackRequest? = null

        @Volatile
        private var userVolume: Float = 1.0f

        @Volatile
        var userMuted: Boolean = false
            private set

        @Volatile
        private var currentSpeed: Float = 1.0f

        @Volatile
        private var audioDelayMs: Long = globalAudioSyncOffsetMs.toLong()

        @Volatile
        private var loudnessMode: BroadcastLoudnessMode = globalLoudnessMode

        @Volatile
        private var decoderOverride: VideoDecoderMode? = null

        @Volatile
        private var renderPaused: Boolean = backgroundAudioOnly

        @Volatile
        private var viewportW: Int = 1280

        @Volatile
        private var viewportH: Int = 720

        @Volatile
        private var nativeVideoW: Int = 0

        @Volatile
        private var nativeVideoH: Int = 0

        @Volatile
        private var nativeFps: Float = 0f

        @Volatile
        private var cachedPositionMs: Long = 0L

        @Volatile
        private var cachedDurationMs: Long = 0L

        @Volatile
        private var cachedBufferSec: Double = 0.0

        @Volatile
        private var firstFrameSeenForGen: Long = -1L

        // Retain JNA Callback references for the entire lifetime of mpv/render contexts so GC never collects them.
        private var wakeupCallback: MpvWakeupCallback? = null
        private var updateCallback: MpvRenderUpdateCallback? = null
        private var getProcCallback: MpvGlGetProcAddressCallback? = null

        private val renderThreadExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "dialbird-mpv-render-$slotId").apply { isDaemon = true }
        }
        private var eventThread: Thread? = null

        // Quad-buffered native raster pool so Skiko GPU upload never races PBO/SW write.
        private val poolSize = 4
        private val rasterPool = arrayOfNulls<RasterPoolSlot>(poolSize)
        private var poolW = 0
        private var poolH = 0
        private var poolSeq = 0L

        private val glParams = LibMpvNative.RenderParamList(8)
        private val swParams = LibMpvNative.RenderParamList(8)
        private val swSizeMem = Memory(8)
        private val swStrideMem = Memory(8)
        private val fboMem = Memory(16)
        private val flipYMem = Memory(4).apply { setInt(0, 1) }

        private fun ensureInitialized(): Pointer? {
            if (released.get()) return null
            mpvPtr?.let { return it }
            synchronized(initLock) {
                mpvPtr?.let { return it }
                if (released.get()) return null
                val api = LibMpvNative.api
                val handle = api.mpv_create() ?: throw IllegalStateException("mpv_create returned null")

                api.mpv_set_option_string(handle, "vo", if (useCustomGlRender) "libmpv" else "null")
                api.mpv_set_option_string(handle, "ao", "wasapi")
                api.mpv_set_option_string(handle, "keep-open", "no")
                api.mpv_set_option_string(handle, "idle", "yes")
                api.mpv_set_option_string(handle, "terminal", "no")
                api.mpv_set_option_string(handle, "msg-level", "all=warn")
                api.mpv_set_option_string(handle, "hwdec", "d3d11va-copy")
                api.mpv_set_option_string(handle, "hwdec-codecs", "all")
                api.mpv_set_option_string(handle, "gpu-hwdec-interop", "d3d11-egl")
                api.mpv_set_option_string(handle, "video-sync", "audio")
                api.mpv_set_option_string(handle, "demuxer-lavf-analyzeduration", "1.2")
                api.mpv_set_option_string(handle, "demuxer-lavf-probesize", "1048576")
                api.mpv_set_option_string(handle, "network-timeout", "15")
                api.mpv_set_option_string(handle, "sub-visibility", "yes")
                api.mpv_set_option_string(handle, "tls-verify", "yes")
                api.mpv_set_option_string(handle, "ytdl", "no")

                val rc = api.mpv_initialize(handle)
                if (rc < 0) {
                    api.mpv_destroy(handle)
                    throw IllegalStateException("mpv_initialize failed ($rc): ${api.mpv_error_string(rc)}")
                }

                // Observe state & track properties.
                api.mpv_observe_property(handle, 1L, "pause", LibMpvNative.MPV_FORMAT_FLAG)
                api.mpv_observe_property(handle, 2L, "core-idle", LibMpvNative.MPV_FORMAT_FLAG)
                api.mpv_observe_property(handle, 3L, "paused-for-cache", LibMpvNative.MPV_FORMAT_FLAG)
                api.mpv_observe_property(handle, 4L, "duration", LibMpvNative.MPV_FORMAT_DOUBLE)
                api.mpv_observe_property(handle, 5L, "time-pos", LibMpvNative.MPV_FORMAT_DOUBLE)
                api.mpv_observe_property(handle, 6L, "demuxer-cache-duration", LibMpvNative.MPV_FORMAT_DOUBLE)
                api.mpv_observe_property(handle, 7L, "seekable", LibMpvNative.MPV_FORMAT_FLAG)
                api.mpv_observe_property(handle, 8L, "width", LibMpvNative.MPV_FORMAT_INT64)
                api.mpv_observe_property(handle, 9L, "height", LibMpvNative.MPV_FORMAT_INT64)
                api.mpv_observe_property(handle, 10L, "estimated-vf-fps", LibMpvNative.MPV_FORMAT_DOUBLE)
                api.mpv_observe_property(handle, 11L, "sub-text", LibMpvNative.MPV_FORMAT_STRING)
                api.mpv_observe_property(handle, 12L, "track-list/count", LibMpvNative.MPV_FORMAT_INT64)
                api.mpv_request_log_messages(handle, "warn")

                mpvPtr = handle
                startEventLoop(handle)
                if (useCustomGlRender) {
                    initRenderContextOnRenderThread(handle)
                }
                return handle
            }
        }

        private fun initRenderContextOnRenderThread(mpv: Pointer) {
            val latch = CountDownLatch(1)
            renderThreadExecutor.execute {
                try {
                    if (released.get()) return@execute
                    val api = LibMpvNative.api
                    val resRef = PointerByReference()
                    var glReady = false
                    if (!forceSoftwareRender) {
                        val rootShare = if (preferGlShared) sharedGlRootContext else null
                        val gl = Win32GlContext.createOffscreenPboSurface(rootShare)
                        if (gl != null) {
                            if (preferGlShared && sharedGlRootContext == null) {
                                sharedGlRootContext = gl.hglrc
                            }
                            val getProc = object : MpvGlGetProcAddressCallback {
                                override fun invoke(ctx: Pointer?, name: String): Pointer? = gl.getProcAddress(name)
                            }.also { getProcCallback = it }
                            val glInitMem = Memory(16)
                            glInitMem.setPointer(0L, com.sun.jna.CallbackReference.getFunctionPointer(getProc))
                            glInitMem.setPointer(8L, null)

                            val createParams = LibMpvNative.RenderParamList(5).apply {
                                addCString(LibMpvNative.MPV_RENDER_PARAM_API_TYPE, "opengl")
                                addPointer(LibMpvNative.MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, glInitMem)
                                addInt(LibMpvNative.MPV_RENDER_PARAM_ADVANCED_CONTROL, 0)
                                finish()
                            }
                            val rRc = api.mpv_render_context_create(resRef, mpv, createParams.memory)
                            if (rRc == 0 && resRef.value != null) {
                                offscreenGl = gl
                                renderCtxPtr = resRef.value
                                activeRenderMode = if (preferGlShared) MpvRenderBackendMode.GL_SHARED_PBO else MpvRenderBackendMode.GL_PBO
                                glReady = true
                            } else {
                                gl.close()
                            }
                        }
                    }

                    if (!glReady) {
                        val swCreateParams = LibMpvNative.RenderParamList(4).apply {
                            addCString(LibMpvNative.MPV_RENDER_PARAM_API_TYPE, "sw")
                            finish()
                        }
                        val swRc = api.mpv_render_context_create(resRef, mpv, swCreateParams.memory)
                        if (swRc == 0 && resRef.value != null) {
                            renderCtxPtr = resRef.value
                            activeRenderMode = MpvRenderBackendMode.SW
                        }
                    }

                    renderCtxPtr?.let { rCtx ->
                        val cb = object : MpvRenderUpdateCallback {
                            override fun invoke(ctx: Pointer?) {
                                if (released.get() || renderPaused) return
                                if (renderSignal.compareAndSet(false, true)) {
                                    renderThreadExecutor.execute(::drainRenderSignal)
                                }
                            }
                        }.also { updateCallback = it }
                        api.mpv_render_context_set_update_callback(rCtx, cb, null)
                    }
                } finally {
                    latch.countDown()
                }
            }
            latch.await(5, TimeUnit.SECONDS)
        }

        private val handleLifecycleLock = Any()
        private val lastObservedHttpError = java.util.concurrent.atomic.AtomicReference<Pair<Long, Int>?>(null)

        private fun startEventLoop(mpv: Pointer) {
            val thread = Thread {
                val api = LibMpvNative.api
                while (!released.get() && mpvPtr === mpv) {
                    val ev = api.mpv_wait_event(mpv, 0.25) ?: continue
                    val eid = ev.event_id
                    if (eid == LibMpvNative.MPV_EVENT_NONE) continue
                    when (eid) {
                        LibMpvNative.MPV_EVENT_SHUTDOWN -> break
                        LibMpvNative.MPV_EVENT_LOG_MESSAGE -> {
                            val log = ev.data?.let { MpvEventLogMessage(it) }
                            val msgText = log?.text?.trim().orEmpty()
                            if (msgText.isNotEmpty()) {
                                parseHttpStatusFromMpvLog(msgText)?.let { code ->
                                    lastObservedHttpError.set(openGeneration.get() to code)
                                }
                            }
                        }
                        LibMpvNative.MPV_EVENT_FILE_LOADED -> {
                            refreshTracksFromMpv(mpv)
                            applyQueuedExternalSubtitles(mpv)
                            val gen = openGeneration.get()
                            updateSlotState(slotId) { st ->
                                st.copy(
                                    status = SlotPlaybackStatus.READY,
                                    isConnecting = false,
                                    isBuffering = false,
                                    isPlaying = st.playWhenReady,
                                    hasMediaItem = true,
                                )
                            }
                            listeners.forEach {
                                runCatching { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.READY) }
                                runCatching { it.onPlaybackActivityChanged() }
                            }
                            // Also emit frame/ready even on audio-only or before first frame so status advances cleanly.
                            if (firstFrameSeenForGen != gen) {
                                renderSignal.set(true)
                                renderThreadExecutor.execute(::drainRenderSignal)
                            }
                        }
                        LibMpvNative.MPV_EVENT_VIDEO_RECONFIG -> {
                            syncVideoDimensions(mpv)
                        }
                        LibMpvNative.MPV_EVENT_PLAYBACK_RESTART -> {
                            updateSlotState(slotId) { st ->
                                st.copy(
                                    isBuffering = false,
                                    isConnecting = false,
                                    status = if (st.hasMediaItem) SlotPlaybackStatus.READY else st.status,
                                )
                            }
                        }
                        LibMpvNative.MPV_EVENT_END_FILE -> {
                            val endFile = ev.data?.let { MpvEventEndFile(it) }
                            val reason = endFile?.reason ?: 0
                            val err = endFile?.error ?: 0
                            if (reason == LibMpvNative.MPV_END_FILE_REASON_ERROR || err < 0) {
                                val gen = openGeneration.get()
                                val httpCode = lastObservedHttpError.get()?.takeIf { it.first == gen }?.second
                                val baseMsg = if (err < 0) api.mpv_error_string(err) else "Playback error"
                                val errMsg = if (httpCode != null) "HTTP $httpCode ($baseMsg)" else baseMsg
                                updateSlotState(slotId) { st ->
                                    st.copy(
                                        status = SlotPlaybackStatus.ERROR,
                                        isPlaying = false,
                                        isBuffering = false,
                                        isConnecting = false,
                                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                                        errorMessage = errMsg,
                                    )
                                }
                                // Surface the underlying HTTP status without fabricating a TRANSPORT_BLOCKED block,
                                // so DialbirdStore's failover circuit breaker and HTTP recovery hints run consistently.
                                val evt = SlotErrorEvent(
                                    errorCode = PlaybackErrorCode.UNAVAILABLE,
                                    rawErrorCode = err,
                                    localizedMessage = errMsg,
                                    httpStatusCode = httpCode,
                                    transportErrorMessage = null,
                                )
                                listeners.forEach {
                                    runCatching { it.onSlotError(slotId, evt) }
                                    runCatching { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR) }
                                }
                            } else if (reason == LibMpvNative.MPV_END_FILE_REASON_EOF) {
                                updateSlotState(slotId) { st ->
                                    st.copy(
                                        status = SlotPlaybackStatus.ENDED,
                                        isPlaying = false,
                                        isBuffering = false,
                                    )
                                }
                                listeners.forEach {
                                    runCatching { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ENDED) }
                                    runCatching { it.onStreamEnded(slotId) }
                                    runCatching { it.onPlaybackActivityChanged() }
                                }
                            }
                        }
                        LibMpvNative.MPV_EVENT_PROPERTY_CHANGE -> {
                            ev.data?.let { p ->
                                handlePropertyEvent(mpv, MpvEventProperty.ByReference(p))
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                name = "dialbird-mpv-events-$slotId"
            }
            eventThread = thread
            thread.start()
        }

        private fun handlePropertyEvent(mpv: Pointer, prop: MpvEventProperty) {
            val name = prop.name ?: return
            val data = prop.data ?: return
            when (name) {
                "pause" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    val paused = data.getInt(0) != 0
                    updateSlotState(slotId) { st -> st.copy(playWhenReady = !paused, isPlaying = !paused && !st.isBuffering && st.hasMediaItem) }
                    listeners.forEach {
                        runCatching { it.onPlayWhenReadyChanged(slotId, !paused) }
                        runCatching { it.onPlaybackActivityChanged() }
                    }
                }
                "paused-for-cache", "core-idle" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    val bufFlag = LibMpvNative.getIntProp(mpv, "paused-for-cache") == 1L
                    updateSlotState(slotId) { st ->
                        st.copy(
                            isBuffering = bufFlag,
                            isPlaying = st.playWhenReady && !bufFlag && st.hasMediaItem,
                        )
                    }
                }
                "time-pos" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    cachedPositionMs = (data.getDouble(0) * 1000.0).toLong().coerceAtLeast(0L)
                }
                "duration" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    cachedDurationMs = (data.getDouble(0) * 1000.0).toLong().coerceAtLeast(0L)
                }
                "demuxer-cache-duration" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    cachedBufferSec = data.getDouble(0).coerceAtLeast(0.0)
                }
                "seekable" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    val seekable = data.getInt(0) != 0
                    updateSlotState(slotId) { st -> st.copy(isSeekable = seekable) }
                    listeners.forEach { runCatching { it.onSeekableChanged(slotId, seekable) } }
                }
                "width", "height", "estimated-vf-fps" -> {
                    syncVideoDimensions(mpv)
                }
                "track-list/count" -> {
                    refreshTracksFromMpv(mpv)
                }
                "sub-text" -> if (prop.format == LibMpvNative.MPV_FORMAT_STRING) {
                    val subPtr = data.getPointer(0)
                    val txt = subPtr?.getString(0, "UTF-8").orEmpty().trim()
                    val cues = if (txt.isEmpty()) emptyList() else listOf(TextCue(text = txt))
                    updateSlotState(slotId) { st -> st.copy(cues = cues) }
                    listeners.forEach { runCatching { it.onCuesChanged(slotId, cues) } }
                }
            }
        }

        private fun syncVideoDimensions(mpv: Pointer) {
            val w = LibMpvNative.getIntProp(mpv, "width")?.toInt() ?: 0
            val h = LibMpvNative.getIntProp(mpv, "height")?.toInt() ?: 0
            val fpsFloat = (LibMpvNative.getDoubleProp(mpv, "estimated-vf-fps")
                ?: LibMpvNative.getDoubleProp(mpv, "container-fps")
                ?: 0.0).toFloat()
            val aspect = LibMpvNative.getDoubleProp(mpv, "video-params/aspect")?.toFloat()
                ?.takeIf { it > 0.1f }
                ?: if (w > 0 && h > 0) w.toFloat() / h.toFloat() else (16f / 9f)
            val primaries = LibMpvNative.getStringProp(mpv, "video-params/primaries").orEmpty().lowercase(Locale.ROOT)
            val gamma = LibMpvNative.getStringProp(mpv, "video-params/gamma").orEmpty().lowercase(Locale.ROOT)
            val hdr = when {
                "pq" in gamma || "st2084" in gamma -> "HDR10"
                "hlg" in gamma -> "HLG"
                "bt.2020" in primaries -> "HDR"
                else -> "SDR"
            }
            if (w > 0 && h > 0) {
                nativeVideoW = w
                nativeVideoH = h
                nativeFps = fpsFloat
                updateSlotState(slotId) { st ->
                    st.copy(
                        videoWidth = w,
                        videoHeight = h,
                        videoFpsFloat = fpsFloat,
                        videoFps = fpsFloat.roundToInt(),
                        displayAspectRatio = aspect,
                        hdrFormat = hdr,
                    )
                }
                listeners.forEach {
                    runCatching {
                        it.onVideoFormatChanged(
                            slotId = slotId,
                            width = w,
                            height = h,
                            fps = fpsFloat.roundToInt(),
                            fpsFloat = fpsFloat,
                            displayAspectRatio = aspect,
                            hdrFormat = hdr,
                        )
                    }
                }
            }
        }

        private fun refreshTracksFromMpv(mpv: Pointer) {
            val raw = LibMpvNative.getStringProp(mpv, "track-list") ?: return
            val arr: JsonArray = runCatching { trackJson.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
            val audioOpts = ArrayList<MediaTrackOption>()
            val subOpts = ArrayList<MediaTrackOption>()
            for ((idx, el) in arr.withIndex()) {
                val obj = el.jsonObject
                val type = obj["type"]?.jsonPrimitive?.content.orEmpty()
                val id = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
                val selected = obj["selected"]?.jsonPrimitive?.booleanOrNull ?: false
                val lang = obj["lang"]?.jsonPrimitive?.content.orEmpty()
                val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
                val codec = obj["codec"]?.jsonPrimitive?.content.orEmpty()
                val ch = obj["demux-channel-count"]?.jsonPrimitive?.intOrNull ?: 0
                val isDefault = obj["default"]?.jsonPrimitive?.booleanOrNull ?: false
                val label = listOfNotNull(
                    title.takeIf { it.isNotBlank() },
                    lang.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT),
                    codec.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT),
                ).joinToString(" · ").ifBlank { "Track $id" }
                when (type) {
                    "audio" -> audioOpts.add(
                        MediaTrackOption(
                            groupIndex = 0,
                            trackIndex = idx,
                            label = label,
                            language = lang,
                            isSelected = selected,
                            trackType = 1,
                            rawLabel = title,
                            channelCount = ch,
                            mimeType = codec,
                            isDefault = isDefault,
                            trackId = id.toString(),
                        ),
                    )
                    "sub" -> subOpts.add(
                        MediaTrackOption(
                            groupIndex = 1,
                            trackIndex = idx,
                            label = label,
                            language = lang,
                            isSelected = selected,
                            trackType = 3,
                            rawLabel = title,
                            channelCount = 0,
                            mimeType = codec,
                            isDefault = isDefault,
                            trackId = id.toString(),
                        ),
                    )
                }
            }
            updateSlotState(slotId) { st -> st.copy(audioTracks = audioOpts, subtitleTracks = subOpts) }
            listeners.forEach { runCatching { it.onTracksChanged(slotId) } }
        }

        private fun applyQueuedExternalSubtitles(mpv: Pointer) {
            val subs = currentConfig.externalSubtitles
            if (subs.isEmpty()) return
            for (sub in subs) {
                val flag = if (sub.isDefault) "select" else "auto"
                LibMpvNative.command(mpv, "sub-add", sub.url, flag, sub.label, sub.language)
            }
        }

        private fun chooseRenderTargetSize(): Pair<Int, Int> {
            val vw = viewportW.coerceIn(160, 3840)
            val vh = viewportH.coerceIn(90, 2160)
            val nw = nativeVideoW
            val nh = nativeVideoH
            if (nw <= 0 || nh <= 0) return vw to vh
            // Scale smoothly to fit inside viewport while capping Multi-View tiles so 4 streams stay lock-free.
            val capW = if (currentConfig.isMultiView) minOf(vw, 1280) else minOf(vw, 3840)
            val capH = if (currentConfig.isMultiView) minOf(vh, 720) else minOf(vh, 2160)
            val scale = minOf(capW.toFloat() / nw.toFloat(), capH.toFloat() / nh.toFloat(), 1f)
            val targetW = ((nw * scale).roundToInt()).coerceAtLeast(64) and 0x7FFFFFFE // even width
            val targetH = ((nh * scale).roundToInt()).coerceAtLeast(64) and 0x7FFFFFFE
            return targetW to targetH
        }

        private fun acquireRasterSlot(w: Int, h: Int): RasterPoolSlot {
            if (w != poolW || h != poolH) {
                clearRasterPool()
                poolW = w
                poolH = h
            }
            val idx = (poolSeq++ % poolSize).toInt()
            rasterPool[idx]?.let { return it }
            val bytes = w.toLong() * h.toLong() * 4L
            val mem = Memory(bytes)
            val info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
            val surface = Surface.makeRasterDirect(info, Pointer.nativeValue(mem), w * 4)
            return RasterPoolSlot(w, h, mem, surface).also { rasterPool[idx] = it }
        }

        private fun clearRasterPool() {
            for (i in 0 until poolSize) {
                rasterPool[i]?.close()
                rasterPool[i] = null
            }
        }

        private fun drainRenderSignal() {
            if (released.get() || renderPaused) {
                renderSignal.set(false)
                return
            }
            val rCtx = renderCtxPtr ?: run {
                renderSignal.set(false)
                return
            }
            renderSignal.set(false)
            val api = LibMpvNative.api
            val flags = api.mpv_render_context_update(rCtx)
            if ((flags and LibMpvNative.MPV_RENDER_UPDATE_FRAME) == 0L) return

            val (w, h) = chooseRenderTargetSize()
            val slot = acquireRasterSlot(w, h)
            val gl = offscreenGl
            val ok = if (gl != null) {
                gl.renderAndCopyBgra(w, h, slot.memory) { fbo ->
                    fboMem.setInt(0L, fbo)
                    fboMem.setInt(4L, w)
                    fboMem.setInt(8L, h)
                    fboMem.setInt(12L, Win32GlContext.GL_RGBA8)
                    glParams.clear()
                    glParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_OPENGL_FBO, fboMem)
                    glParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_FLIP_Y, flipYMem)
                    glParams.finish()
                    api.mpv_render_context_render(rCtx, glParams.memory) == 0
                }
            } else {
                swSizeMem.setInt(0L, w)
                swSizeMem.setInt(4L, h)
                swStrideMem.setLong(0L, w.toLong() * 4L)
                swParams.clear()
                swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_SIZE, swSizeMem)
                swParams.addCString(LibMpvNative.MPV_RENDER_PARAM_SW_FORMAT, "bgra")
                swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_STRIDE, swStrideMem)
                swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_POINTER, slot.memory)
                swParams.finish()
                api.mpv_render_context_render(rCtx, swParams.memory) == 0
            }

            if (ok) {
                api.mpv_render_context_report_swap(rCtx)
                if (nativeVideoW <= 0 || nativeVideoH <= 0) {
                    mpvPtr?.let(::syncVideoDimensions)
                }
                slot.surface.notifyContentWillChange(ContentChangeMode.RETAIN)
                val img = slot.surface.makeImageSnapshot()
                val flow = frameFlows.getOrPut(slotId) { MutableStateFlow(null) }
                flow.value = SlotRenderFrame(
                    image = img,
                    width = w,
                    height = h,
                    frameNumber = poolSeq,
                    renderBackend = activeRenderMode,
                )

                val gen = openGeneration.get()
                if (firstFrameSeenForGen != gen && nativeVideoW > 0 && nativeVideoH > 0) {
                    firstFrameSeenForGen = gen
                    val streamUrl = currentRequest?.url.orEmpty()
                    updateSlotState(slotId) { st -> st.copy(firstFrameRendered = true, isConnecting = false) }
                    listeners.forEach { runCatching { it.onFirstVideoFrame(slotId, streamUrl) } }
                }
            }
        }

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            if (released.get()) return
            val gen = openGeneration.incrementAndGet()
            lastObservedHttpError.set(null)
            currentConfig = config
            val resolvedReq = if (request.resolvePortalLink != null) {
                val materialized = withContext(Dispatchers.IO) {
                    runCatching { request.materialize() }.getOrNull()
                }
                if (materialized == null || materialized.url.isBlank()) {
                    val evt = SlotErrorEvent(
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                        localizedMessage = "Portal failed to provide stream URL.",
                    )
                    updateSlotState(slotId) {
                        it.copy(
                            channelId = config.channelId,
                            status = SlotPlaybackStatus.ERROR,
                            errorCode = PlaybackErrorCode.UNAVAILABLE,
                            errorMessage = evt.localizedMessage,
                        )
                    }
                    listeners.forEach {
                        runCatching { it.onSlotError(slotId, evt) }
                        runCatching { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR) }
                    }
                    return
                }
                materialized.copy(resolvePortalLink = null)
            } else {
                request
            }
            currentRequest = resolvedReq

            val mpv = withContext(Dispatchers.IO) { ensureInitialized() } ?: return

            firstFrameSeenForGen = -1L
            nativeVideoW = 0
            nativeVideoH = 0
            cachedPositionMs = 0L
            cachedDurationMs = 0L

            updateSlotState(slotId) {
                PlayerSlotState(
                    slotId = slotId,
                    channelId = config.channelId,
                    isLive = config.isLive,
                    isMultiView = config.isMultiView,
                    format = if (config.forcedFormat != StreamFormat.AUTO) config.forcedFormat else guessFormat(resolvedReq.url),
                    status = SlotPlaybackStatus.BUFFERING,
                    playWhenReady = config.playWhenReady,
                    isPlaying = false,
                    isBuffering = true,
                    isConnecting = true,
                    currentStreamUrl = resolvedReq.url,
                    preferExtensionAudio = config.preferExtensionAudio,
                    hasMediaItem = true,
                    hasMediaSession = config.enableMediaSession,
                    prepGen = gen,
                    backupDnsAttempted = config.backupDnsAttempted,
                )
            }
            listeners.forEach {
                runCatching { it.onPoolChanged() }
                runCatching { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.BUFFERING) }
                runCatching { it.onPlaybackActivityChanged() }
            }

            withContext(Dispatchers.IO) {
                synchronized(handleLifecycleLock) {
                    if (released.get() || mpvPtr !== mpv) return@synchronized
                    val api = LibMpvNative.api
                    api.mpv_set_property_string(mpv, "user-agent", resolvedReq.userAgent)
                    if (resolvedReq.headers.isNotEmpty()) {
                        val fields = resolvedReq.headers.entries.joinToString(",") { (k, v) -> "$k: $v" }
                        api.mpv_set_property_string(mpv, "http-header-fields", fields)
                    } else {
                        api.mpv_set_property_string(mpv, "http-header-fields", "")
                    }
                    applyDecoderModeLocked(mpv, config.videoDecoderOverride ?: config.engineConfig.videoDecoderMode)
                    applyEngineConfigLocked(mpv, config.engineConfig, config.isLive)
                    applyLoudnessModeLocked(mpv, config.loudnessMode)
                    applyAudioDelayLocked(mpv, config.engineConfig.audioSyncOffsetMs.toLong())
                    LibMpvNative.setFlagProp(mpv, "pause", !config.playWhenReady)
                    syncEffectiveAudioMuteLocked(mpv)

                    val startPos = config.startPositionMs
                    if (startPos != null && startPos > 0L && !config.isLive) {
                        api.mpv_set_property_string(mpv, "start", String.format(Locale.US, "%.3f", startPos / 1000.0))
                    } else {
                        api.mpv_set_property_string(mpv, "start", "none")
                    }

                    LibMpvNative.command(mpv, "loadfile", resolvedReq.url, "replace")
                }
            }
        }

        private fun guessFormat(url: String): StreamFormat = when {
            url.contains(".m3u8", ignoreCase = true) -> StreamFormat.HLS
            url.contains(".mpd", ignoreCase = true) -> StreamFormat.DASH
            url.contains(".ts", ignoreCase = true) -> StreamFormat.PROGRESSIVE_TS
            else -> StreamFormat.PROGRESSIVE_GENERIC
        }

        private fun applyDecoderModeLocked(mpv: Pointer, mode: VideoDecoderMode) {
            val hw = when (mode) {
                VideoDecoderMode.HARDWARE -> "d3d11va-copy"
                VideoDecoderMode.SOFTWARE -> "no"
            }
            LibMpvNative.api.mpv_set_property_string(mpv, "hwdec", hw)
        }

        private fun applyEngineConfigLocked(mpv: Pointer, config: PlayerEngineConfig, isLive: Boolean) {
            val api = LibMpvNative.api
            val timeshiftActive = isLive && config.liveTimeshiftSec > 0
            if (timeshiftActive) {
                val mpvCacheDir = File(paths.cacheDir, cacheSubdirName).apply { mkdirs() }
                api.mpv_set_property_string(mpv, "cache", "yes")
                api.mpv_set_property_string(mpv, "cache-on-disk", "yes")
                api.mpv_set_property_string(mpv, "cache-dir", mpvCacheDir.absolutePath)
                api.mpv_set_property_string(mpv, "demuxer-max-bytes", "268435456")
                api.mpv_set_property_string(mpv, "demuxer-max-back-bytes", "134217728")
                api.mpv_set_property_string(mpv, "demuxer-readahead-secs", config.liveTimeshiftSec.coerceAtLeast(30).toString())
            } else {
                api.mpv_set_property_string(mpv, "cache", "yes")
                api.mpv_set_property_string(mpv, "cache-on-disk", "no")
                api.mpv_set_property_string(mpv, "demuxer-max-bytes", config.liveBufferProfile.targetBytes.toString())
                val backBytes = (config.liveBackBufferMs.coerceAtLeast(0) * 1024L).coerceAtMost(64L * 1024L * 1024L)
                api.mpv_set_property_string(mpv, "demuxer-max-back-bytes", backBytes.toString())
                api.mpv_set_property_string(mpv, "demuxer-readahead-secs", (config.liveBufferProfile.maxMs / 1000).coerceAtLeast(4).toString())
            }
        }

        private fun applyLoudnessModeLocked(mpv: Pointer, mode: BroadcastLoudnessMode) {
            loudnessMode = mode
            val af = when (mode) {
                BroadcastLoudnessMode.OFF -> ""
                BroadcastLoudnessMode.STANDARD -> "lavfi=[loudnorm=I=-16:TP=-1.5:LRA=11]"
                BroadcastLoudnessMode.SPEECH -> "lavfi=[dynaudnorm=f=150:g=15:p=0.9]"
                BroadcastLoudnessMode.NIGHT -> "lavfi=[loudnorm=I=-23:TP=-2.0:LRA=6]"
            }
            LibMpvNative.api.mpv_set_property_string(mpv, "af", af)
        }

        private fun applyAudioDelayLocked(mpv: Pointer, delayMs: Long) {
            audioDelayMs = delayMs
            LibMpvNative.setDoubleProp(mpv, "audio-delay", delayMs / 1000.0)
        }

        private fun syncEffectiveAudioMuteLocked(mpv: Pointer) {
            val isMultiView = currentConfig.isMultiView
            val effectiveMute = userMuted || userVolume <= 0.001f || (isMultiView && slotId != focusedAudioSlotId)
            LibMpvNative.setFlagProp(mpv, "mute", effectiveMute)
            LibMpvNative.setDoubleProp(mpv, "volume", (userVolume.coerceIn(0f, 1.5f) * 100.0))
        }

        fun updateViewportSize(w: Int, h: Int) {
            if (w > 0 && h > 0) {
                viewportW = w
                viewportH = h
            }
        }

        fun setVideoRenderPaused(paused: Boolean) {
            renderPaused = paused
        }

        fun setUserMuted(muted: Boolean) {
            userMuted = muted
            syncEffectiveAudioMute()
        }

        fun syncEffectiveAudioMute() {
            val mpv = mpvPtr ?: return
            engineScope.launch { syncEffectiveAudioMuteLocked(mpv) }
        }

        private inline fun withLiveMpv(crossinline block: (Pointer) -> Unit) {
            if (released.get()) return
            val mpv = mpvPtr ?: return
            engineScope.launch {
                synchronized(handleLifecycleLock) {
                    if (released.get() || mpvPtr !== mpv) return@synchronized
                    block(mpv)
                }
            }
        }

        fun applySubDelayMs(offsetMs: Long) {
            withLiveMpv { mpv -> LibMpvNative.setDoubleProp(mpv, "sub-delay", offsetMs / 1000.0) }
        }

        fun applyEngineConfig(config: PlayerEngineConfig) {
            currentConfig = currentConfig.copy(engineConfig = config)
            withLiveMpv { mpv ->
                applyEngineConfigLocked(mpv, config, currentConfig.isLive)
                applyDecoderModeLocked(mpv, decoderOverride ?: config.videoDecoderMode)
                applyLoudnessModeLocked(mpv, config.broadcastLoudnessMode)
                applyAudioDelayLocked(mpv, config.audioSyncOffsetMs.toLong())
            }
        }

        override fun play() {
            withLiveMpv { mpv -> LibMpvNative.setFlagProp(mpv, "pause", false) }
        }

        override fun pause() {
            withLiveMpv { mpv -> LibMpvNative.setFlagProp(mpv, "pause", true) }
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }

        override fun seekTo(positionMs: Long) {
            val secs = String.format(Locale.US, "%.3f", positionMs.coerceAtLeast(0L) / 1000.0)
            withLiveMpv { mpv -> LibMpvNative.command(mpv, "seek", secs, "absolute") }
        }

        override fun stop() {
            openGeneration.incrementAndGet()
            withLiveMpv { mpv -> LibMpvNative.command(mpv, "stop") }
            updateSlotState(slotId) { st ->
                st.copy(
                    status = SlotPlaybackStatus.IDLE,
                    playWhenReady = false,
                    isPlaying = false,
                    isBuffering = false,
                    hasMediaItem = false,
                )
            }
            listeners.forEach {
                runCatching { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.IDLE) }
                runCatching { it.onPlaybackActivityChanged() }
            }
        }

        override fun setVolume(volume: Float) {
            userVolume = volume.coerceIn(0f, 1.5f)
            syncEffectiveAudioMute()
        }

        override fun setPlaybackSpeed(speed: Float) {
            val clamped = speed.coerceIn(0.25f, 4.0f)
            currentSpeed = clamped
            withLiveMpv { mpv -> LibMpvNative.setDoubleProp(mpv, "speed", clamped.toDouble()) }
        }

        override fun setAudioDelayMs(delayMs: Long) {
            withLiveMpv { mpv -> applyAudioDelayLocked(mpv, delayMs) }
        }

        override fun setLoudnessMode(mode: BroadcastLoudnessMode) {
            withLiveMpv { mpv -> applyLoudnessModeLocked(mpv, mode) }
        }

        override fun selectTrack(type: TrackType, trackId: String?) {
            val prop = when (type) {
                TrackType.AUDIO -> "aid"
                TrackType.TEXT -> "sid"
                TrackType.VIDEO -> "vid"
            }
            val value = trackId?.takeIf { it.isNotBlank() } ?: "no"
            withLiveMpv { mpv ->
                LibMpvNative.api.mpv_set_property_string(mpv, prop, value)
                refreshTracksFromMpv(mpv)
            }
        }

        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            decoderOverride = mode
            withLiveMpv { mpv ->
                applyDecoderModeLocked(mpv, mode ?: currentConfig.engineConfig.videoDecoderMode)
            }
        }

        override fun currentPositionMs(): Long? = if (mpvPtr != null) cachedPositionMs else null

        override fun durationMs(): Long? = if (mpvPtr != null && cachedDurationMs > 0L) cachedDurationMs else null

        override fun bufferedPositionMs(): Long = cachedPositionMs + (cachedBufferSec * 1000.0).toLong()

        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot {
            val mpv = mpvPtr ?: return StreamDiagnosticsSnapshot.EMPTY
            val w = LibMpvNative.getIntProp(mpv, "width")?.toInt() ?: nativeVideoW
            val h = LibMpvNative.getIntProp(mpv, "height")?.toInt() ?: nativeVideoH
            val fps = (LibMpvNative.getDoubleProp(mpv, "estimated-vf-fps")
                ?: LibMpvNative.getDoubleProp(mpv, "container-fps")
                ?: 0.0).toFloat()
            val vCodec = LibMpvNative.getStringProp(mpv, "video-codec").orEmpty()
            val vBitrateBps = LibMpvNative.getDoubleProp(mpv, "video-bitrate") ?: 0.0
            val aCodec = LibMpvNative.getStringProp(mpv, "audio-codec-name").orEmpty()
            val aCh = LibMpvNative.getIntProp(mpv, "audio-params/channel-count")?.toInt() ?: 0
            val aRate = LibMpvNative.getIntProp(mpv, "audio-params/samplerate")?.toInt() ?: 0
            val bufMs = ((LibMpvNative.getDoubleProp(mpv, "demuxer-cache-duration") ?: 0.0) * 1000.0).toLong()
            val drops = (LibMpvNative.getIntProp(mpv, "frame-drop-count") ?: 0L).toInt()
            val hwCur = LibMpvNative.getStringProp(mpv, "hwdec-current").orEmpty()
            val decLabel = if (hwCur.isNotBlank() && hwCur != "no") {
                "HW ($hwCur / ${activeRenderMode.name})"
            } else {
                "SW (${activeRenderMode.name})"
            }
            val hdr = slots.value[slotId]?.hdrFormat ?: "SDR"
            return StreamDiagnosticsSnapshot(
                videoWidth = w,
                videoHeight = h,
                frameRate = fps,
                videoMime = vCodec,
                videoCodec = vCodec,
                videoBitrateKbps = (vBitrateBps / 1000.0).roundToInt(),
                bitrateEstimated = vBitrateBps <= 0.0,
                audioMime = aCodec,
                audioChannels = aCh,
                audioSampleRateHz = aRate,
                bufferedDurationMs = bufMs,
                droppedFrames = drops,
                decoderMode = decLabel,
                isLive = currentConfig.isLive,
                playbackSpeed = currentSpeed,
                hdrFormat = hdr,
            )
        }

        fun releaseInternal() {
            if (!released.compareAndSet(false, true)) return
            val ptr = mpvPtr
            // Wake and join the event thread before destroying the native render context or mpv_handle
            // so mpv_wait_event cannot dereference a freed handle during teardown.
            if (ptr != null) {
                runCatching { LibMpvNative.api.mpv_wakeup(ptr) }
            }
            val evThread = eventThread
            if (evThread != null && Thread.currentThread() !== evThread) {
                runCatching { evThread.join(2_000L) }
            }
            eventThread = null
            val latch = CountDownLatch(1)
            renderThreadExecutor.execute {
                try {
                    clearRasterPool()
                    renderCtxPtr?.let { rPtr ->
                        runCatching { LibMpvNative.api.mpv_render_context_set_update_callback(rPtr, null, null) }
                        runCatching { LibMpvNative.api.mpv_render_context_free(rPtr) }
                    }
                    renderCtxPtr = null
                    offscreenGl?.close()
                    offscreenGl = null
                } finally {
                    latch.countDown()
                }
            }
            latch.await(3, TimeUnit.SECONDS)
            renderThreadExecutor.shutdownNow()
            synchronized(handleLifecycleLock) {
                mpvPtr = null
                if (ptr != null && (evThread == null || !evThread.isAlive || Thread.currentThread() === evThread)) {
                    runCatching { LibMpvNative.api.mpv_terminate_destroy(ptr) }
                }
            }
        }
    }
}

private val MPV_HTTP_STATUS_PATTERNS = listOf(
    Regex("""\bHTTP\s+error\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
    Regex("""\bServer\s+returned\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
    Regex("""\bHTTP/\d(?:\.\d)?\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
    Regex("""\bhttp[_ ]?(?:status|code)\s*[:= ]\s*(\d{3})\b""", RegexOption.IGNORE_CASE),
)

/** Extracts an HTTP 4xx/5xx error code reported by libmpv/FFmpeg log messages. */
internal fun parseHttpStatusFromMpvLog(text: String): Int? {
    for (pattern in MPV_HTTP_STATUS_PATTERNS) {
        val code = pattern.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (code != null && code in 400..599) return code
    }
    return null
}
