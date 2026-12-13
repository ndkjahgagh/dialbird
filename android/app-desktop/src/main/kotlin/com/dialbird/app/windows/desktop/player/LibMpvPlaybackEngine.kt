package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.MulticastScope
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MpvTrackList
import com.dialbird.app.player.AudioOutput
import com.dialbird.app.player.RadioProgress
import com.dialbird.app.player.MpvRenderSample
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.PremiumFormatFormatter
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.SmbRecordingStorage
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.lang.ref.Reference
import java.net.InetAddress
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

enum class MpvRenderBackendMode {
    GL_PBO,
    GL_SHARED_PBO,
    SW,
    WID_GPU_NEXT,
}

enum class DesktopWasapiRoutingMode {
    SHARED_AUTO,
    EXCLUSIVE_PCM,
    HDMI_PASSTHROUGH,
    OPTICAL_AC3_ENCODE,
}

enum class DesktopDeinterlaceMode {
    AUTO,
    ON,
    OFF,
}

data class DesktopPictureSettings(
    val contrast: Int = 0,
    val brightness: Int = 0,
    val saturation: Int = 0,
    val gamma: Int = 0,
    val sharpen: Float = 0f,
) {
    fun normalized(): DesktopPictureSettings = copy(
        contrast = contrast.coerceIn(-100, 100),
        brightness = brightness.coerceIn(-100, 100),
        saturation = saturation.coerceIn(-100, 100),
        gamma = gamma.coerceIn(-100, 100),
        sharpen = sharpen.coerceIn(0f, 4f),
    )
}

data class DesktopVideoEnhancementConfig(
    val d3d11VsrEnabled: Boolean = false,
    val d3d11Adapter: String? = null,
    val deinterlaceMode: DesktopDeinterlaceMode = DesktopDeinterlaceMode.AUTO,
    val autoDisplayHdrToggle: Boolean = true,
    val pictureSettings: DesktopPictureSettings = DesktopPictureSettings(),
)

data class DesktopAudioMatrixConfig(
    val engineConfig: PlayerEngineConfig = PlayerEngineConfig(),
    val routingMode: DesktopWasapiRoutingMode? = null,
    val exclusivePcm: Boolean = false,
    val opticalAc3Encode: Boolean = false,
    val audioBufferSeconds: Double = LibMpvPlaybackEngine.DEFAULT_WASAPI_AUDIO_BUFFER_SEC,
    val channelStepDownOrder: List<String> = LibMpvPlaybackEngine.DEFAULT_CHANNEL_STEP_DOWN,
    val audioDevice: String = "auto",
)

data class AudioEndpointSnapshot(
    val endpointCount: Int,
    val fingerprint: String,
)

interface DesktopAudioEndpointMonitor {
    fun snapshot(): AudioEndpointSnapshot?
}

data class ClassifiedStreamFormats(
    val hdrFormat: String = "SDR",
    val dolbyVisionProfile: Int = 0,
    val hdr10PlusPresent: Boolean = false,
    val audioObjectFormat: String = "",
    val isImaxEnhanced: Boolean = false,
)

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

/**
 * Production LGPL `libmpv-2.dll` implementation of Dialbird's KMP [PlaybackEngine].
 *
 * Supports hybrid rendering:
 * - Full-bleed single playback on Windows with an attached child-HWND (`wid`): `vo=gpu-next`,
 *   `gpu-api=d3d11`, `target-colorspace-hint=yes`, `libplacebo` DV/HDR10/HLG tone-mapping & passthrough,
 *   plus opt-in D3D11 Video Super Resolution (`vf=d3d11vpp`) and `d3d11-adapter` GPU pinning.
 * - Compose Skiko overlay / Multi-View tiles: `vo=libmpv` offscreen FBO + async double-buffered PBO
 *   copied natively into pooled zero-copy Skia `Data`/`Image` buffers (with immediate PBO drain on paused
 *   seek/step/cache-resume and automatic `MPV_RENDER_API_TYPE_SW` fallback on headless VMs).
 */
class LibMpvPlaybackEngine(
    private val paths: WindowsPlatformPaths = WindowsPlatformPaths.detect(),
    private val cacheSubdirName: String = "mpv-cache",
    private val preferGlShared: Boolean = java.lang.Boolean.getBoolean("dialbird.mpv.glShared"),
    private val forceSoftwareRender: Boolean = java.lang.Boolean.getBoolean("dialbird.mpv.forceSw"),
    private val useCustomGlRender: Boolean = true,
    private val plexConfigProvider: (() -> PlexConfig?)? = null,
    private val fallbackSmbDvrConfigProvider: (() -> SmbDvrConfig?)? = null,
    val displayHdrController: WindowsDisplayHdrController = WindowsDisplayHdrController(),
    private val audioEndpointMonitor: DesktopAudioEndpointMonitor? = Win32AudioEndpointMonitor,
    private val extraAllowedLocalRootsProvider: () -> List<File> = { emptyList() },
) : PlaybackEngine {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()

    /** Test-only hook invoked before libmpv is loaded/created, used to simulate native load or init failures. */
    @Volatile
    internal var nativeInitHookForTest: (() -> Unit)? = null
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    /**
     * Tracks ownership of `mpv_terminate_destroy` across the reaper thread and a slow render task:
     * `0 = pending`, `1 = render quiesced (reaper destroys)`, `2 = ownership transferred to render task`.
     */
    private class RenderTeardownHandoff(
        val mpvPtr: Pointer,
    ) {
        val state = AtomicInteger(0)
    }

    private val slotPlayers = ConcurrentHashMap<Int, MpvSlotPlayer>()
    private val focusedSurfaces = ConcurrentHashMap<Int, Int>()
    private val frameFlows = ConcurrentHashMap<Int, MutableStateFlow<SlotRenderFrame?>>()
    private val nativeWidPreferredFlows = ConcurrentHashMap<Int, MutableStateFlow<Boolean>>()
    private val hdrWhiteLevelFlows = ConcurrentHashMap<Int, MutableStateFlow<Bt2408WhiteLevelMetadata>>()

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
    private var videoEnhancementConfig: DesktopVideoEnhancementConfig = DesktopVideoEnhancementConfig(
        d3d11VsrEnabled = java.lang.Boolean.getBoolean("dialbird.mpv.d3d11Vsr"),
        d3d11Adapter = System.getProperty("dialbird.mpv.d3d11Adapter")?.trim()?.takeIf { it.isNotEmpty() },
        autoDisplayHdrToggle = displayHdrController.autoToggleEnabled,
    )

    @Volatile
    private var audioMatrixOverrides: DesktopAudioMatrixConfig = DesktopAudioMatrixConfig()

    @Volatile
    private var lastAudioEndpointSnapshot: AudioEndpointSnapshot? = null

    private val engineReleased = AtomicBoolean(false)
    private val glShareLock = Any()
    private var sharedGlRootContext: Pointer? = null
    private var sharedGlRootRefCount: Int = 0
    private val activeSharedContextHandles = LinkedHashSet<Pointer>()

    private fun releaseSharedGlContextRefLocked(handle: Pointer) {
        synchronized(glShareLock) {
            activeSharedContextHandles.remove(handle)
            sharedGlRootRefCount = (sharedGlRootRefCount - 1).coerceAtLeast(0)
            if (sharedGlRootRefCount == 0 || slotPlayers.isEmpty()) {
                sharedGlRootContext = null
            } else if (sharedGlRootContext == handle) {
                sharedGlRootContext = activeSharedContextHandles.firstOrNull()
            }
        }
    }
    private val caBundleLock = Any()
    @Volatile
    private var cachedCaBundleFile: File? = null
    private val proxyLock = Any()
    @Volatile
    private var playbackProxy: OriginBoundPlaybackProxy? = null
    private val hotplugExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dialbird-audio-hotplug").apply { isDaemon = true }
    }
    private val hotplugFuture = AtomicReference<ScheduledFuture<*>?>(null)

    init {
        startAudioHotplugMonitor()
    }

    private fun startAudioHotplugMonitor() {
        val monitor = audioEndpointMonitor ?: return
        if (monitor === Win32AudioEndpointMonitor && detectDesktopOs() != DesktopOs.WINDOWS) {
            return
        }
        lastAudioEndpointSnapshot = runCatching { monitor.snapshot() }.getOrNull()
        val future = runCatching {
            hotplugExecutor.scheduleWithFixedDelay(
                {
                    if (engineReleased.get() || slotPlayers.isEmpty()) return@scheduleWithFixedDelay
                    val current = runCatching { monitor.snapshot() }.getOrNull() ?: return@scheduleWithFixedDelay
                    val prev = lastAudioEndpointSnapshot
                    if (prev != null && prev != current) {
                        lastAudioEndpointSnapshot = current
                        notifyAudioHotplugChanged()
                    } else if (prev == null) {
                        lastAudioEndpointSnapshot = current
                    }
                },
                AUDIO_HOTPLUG_POLL_INTERVAL_MS,
                AUDIO_HOTPLUG_POLL_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
        hotplugFuture.set(future)
    }

    internal fun notifyAudioHotplugChanged() {
        if (engineReleased.get()) return
        slotPlayers.values.forEach { it.handleAudioDeviceHotplug() }
    }

    private fun ensureCaBundleExported(): File = synchronized(caBundleLock) {
        val existing = cachedCaBundleFile
        if (existing != null && existing.isFile) {
            runCatching { DesktopCaBundleExporter.validatePemBundleFile(existing) }
                .onSuccess { return existing }
        }
        val target = File(paths.cacheDir, "dialbird-ca-bundle.pem")
        val result = try {
            DesktopCaBundleExporter.exportDefaultCaBundle(target)
        } catch (t: Throwable) {
            java.util.logging.Logger.getLogger("com.dialbird.app.tls")
                .log(java.util.logging.Level.WARNING, "TLS CA bundle export failed (${t.javaClass.simpleName}: ${t.message})", t)
            throw t
        }
        java.util.logging.Logger.getLogger("com.dialbird.app.tls")
            .info("TLS CA bundle exported for libmpv: ${result.certificateCount} certificates")
        cachedCaBundleFile = result.pemFile
        result.pemFile
    }

    private fun getOrCreatePlaybackProxy(): OriginBoundPlaybackProxy = synchronized(proxyLock) {
        check(!engineReleased.get()) { "PlaybackEngine is released" }
        playbackProxy ?: OriginBoundPlaybackProxy().also { playbackProxy = it }
    }

    fun frameFlow(slotId: Int): StateFlow<SlotRenderFrame?> =
        frameFlows.getOrPut(slotId) { MutableStateFlow(null) }.asStateFlow()

    fun nativeWidPreferredFlow(slotId: Int): StateFlow<Boolean> =
        nativeWidPreferredFlows.getOrPut(slotId) { MutableStateFlow(false) }.asStateFlow()

    fun hdrWhiteLevelMetadataFlow(slotId: Int): StateFlow<Bt2408WhiteLevelMetadata> =
        hdrWhiteLevelFlows.getOrPut(slotId) { MutableStateFlow(Bt2408WhiteLevelMetadata.SDR_DEFAULT) }.asStateFlow()

    fun setNativeWidPreferred(slotId: Int, enabled: Boolean) {
        nativeWidPreferredFlows.getOrPut(slotId) { MutableStateFlow(false) }.value = enabled
        if (!enabled) {
            detachNativeWindow(slotId)
        }
    }

    fun attachNativeWindow(slotId: Int, hwnd: Long) {
        if (engineReleased.get() || hwnd == 0L) return
        slotPlayers[slotId]?.attachNativeWindow(hwnd)
    }

    fun detachNativeWindow(slotId: Int, expectedHwnd: Long = 0L) {
        slotPlayers[slotId]?.detachNativeWindow(expectedHwnd)
    }

    fun isNativeWidActive(slotId: Int): Boolean =
        slotPlayers[slotId]?.activeRenderMode == MpvRenderBackendMode.WID_GPU_NEXT

    fun setSurfaceViewportSize(slotId: Int, widthPx: Int, heightPx: Int) {
        slotPlayers[slotId]?.updateViewportSize(widthPx, heightPx)
    }

    internal fun setVideoSurfaceFocused(slotId: Int, focused: Boolean) {
        focusedSurfaces.compute(slotId) { _, count ->
            ((count ?: 0) + if (focused) 1 else -1).takeIf { it > 0 }
        }
        slotPlayers[slotId]?.interruptVideoObservation()
    }

    internal fun onVideoFrameDrawn(slotId: Int, frame: SlotRenderFrame) {
        slotPlayers[slotId]?.onFrameDrawn(frame)
    }

    @Volatile
    private var defaultSlotVolume: Float = 1.0f

    fun setDefaultSlotVolume(volume: Float) {
        defaultSlotVolume = volume.coerceIn(0f, 1.5f)
    }

    fun getSlotMute(slotId: Int): Boolean = slotPlayers[slotId]?.userMuted ?: false

    /**
     * True when [slotId] would actually be heard: not user-muted, volume above zero and, in multi-view, the focused
     * audio tile (the same rule that drives mpv's effective `mute`). Provider-capacity pre-emption uses it to prefer
     * taking a silent tile's connection over the one the user is listening to.
     */
    fun isSlotEffectivelyAudible(slotId: Int): Boolean = slotPlayers[slotId]?.isEffectivelyAudible() ?: false

    fun setSlotMute(slotId: Int, muted: Boolean) {
        slotPlayers[slotId]?.setUserMuted(muted)
    }

    fun stepFrame(slotId: Int, forward: Boolean = true) {
        slotPlayers[slotId]?.stepFrame(forward)
    }

    fun updatePictureSettings(slotId: Int, settings: DesktopPictureSettings) {
        val normalized = settings.normalized()
        videoEnhancementConfig = videoEnhancementConfig.copy(pictureSettings = normalized)
        slotPlayers[slotId]?.applyPictureSettings(normalized)
    }

    fun setAudioMatrixConfig(matrix: DesktopAudioMatrixConfig) {
        audioMatrixOverrides = matrix.copy(
            audioBufferSeconds = clampWasapiAudioBufferSec(matrix.audioBufferSeconds),
        )
        slotPlayers.values.forEach { it.reapplyAudioMatrix() }
    }

    private class ReleasedSlotHandle(private val slotId: Int) : PlayerSlotHandle {
        override fun setVolume(volume: Float) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
        override fun setAudioGainPercent(percent: Int) = Unit
        override fun selectTrack(type: TrackType, trackId: String?) = Unit
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
        override fun currentPositionMs(): Long? = null
        override fun durationMs(): Long? = null
        override fun bufferedPositionMs(): Long = 0L
        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        override fun setPlaybackSpeed(speed: Float) = Unit
        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun setPlayWhenReady(playWhenReady: Boolean) = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun stop() = Unit
    }

    override fun mediaBytesRead(slotId: Int, prepGen: Long): Long? {
        if (_slots.value[slotId]?.prepGen != prepGen) return null
        return slotPlayers[slotId]?.mediaBytesRead()
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle {
        if (engineReleased.get()) return ReleasedSlotHandle(slotId)
        val slot = slotPlayers.computeIfAbsent(slotId) { id ->
            MpvSlotPlayer(id).also { player ->
                _slots.update { cur ->
                    if (id in cur) cur else cur + (id to PlayerSlotState(slotId = id, activeEngineBackend = BACKEND_NAME))
                }
                listeners.forEach { runCatching { it.onPoolChanged() } }
            }
        }
        if (engineReleased.get()) {
            if (slotPlayers.remove(slotId, slot)) {
                slot.releaseInternal()
                _slots.update { it - slotId }
            }
            return ReleasedSlotHandle(slotId)
        }
        return slot
    }

    override fun releaseSlot(slotId: Int) {
        slotPlayers.remove(slotId)?.releaseInternal()
        frameFlows.remove(slotId)?.let { flow ->
            val leftover = flow.value
            flow.value = null
            leftover?.release()
        }
        hdrWhiteLevelFlows.remove(slotId)
        displayHdrController.onSlotStoppedOrReleased(slotId)
        _slots.update { it - slotId }
        listeners.forEach {
            runCatching { it.onPoolChanged() }
            runCatching { it.onPlaybackActivityChanged() }
        }
    }

    /**
     * D-06: stops [slotId] and surfaces [errorCode]/[message] to listeners (used when a DVR capture pre-empts a live
     * viewer, or when the provider's connection limit is already in use). No-op for unknown or released slots.
     */
    fun failSlot(slotId: Int, channelId: String?, errorCode: PlaybackErrorCode, message: String) {
        if (engineReleased.get()) return
        slotPlayers[slotId]?.failWithCode(channelId, errorCode, message)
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
        slotPlayers[slotId]?.applyEngineConfig(config, aspectMode)
    }

    fun setAspectMode(slotId: Int, aspectMode: VideoAspectMode) {
        slotPlayers[slotId]?.setAspectMode(aspectMode)
    }

    override fun releaseAll() {
        if (!engineReleased.compareAndSet(false, true)) return
        hotplugFuture.getAndSet(null)?.cancel(false)
        hotplugExecutor.shutdownNow()
        val ids = slotPlayers.keys.toList()
        ids.forEach(::releaseSlot)
        displayHdrController.restoreIfModified()
        runCatching { File(paths.cacheDir, cacheSubdirName).deleteRecursively() }
        synchronized(proxyLock) {
            runCatching { playbackProxy?.close() }
            playbackProxy = null
        }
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

    private data class VideoDimensionsSnapshot(
        val width: Int,
        val height: Int,
        val fpsFloat: Float,
        val aspect: Float,
        val classified: ClassifiedStreamFormats,
        val displayWidth: Int = width,
        val displayHeight: Int = height,
    )

    private inner class RasterPoolSlot(
        val width: Int,
        val height: Int,
        val imageInfo: ImageInfo,
        val data: Data,
        val pixelPtr: Pointer,
    ) : AutoCloseable {
        val inUseCount = AtomicInteger(0)

        override fun close() {
            runCatching {
                if (!data.isClosed) {
                    data.close()
                }
            }
        }
    }

    private inner class MpvSlotPlayer(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        private val released = AtomicBoolean(false)
        private val initLock = Any()
        private val renderCtxLock = Any()
        private val handleLifecycleLock = Any()
        private val surfaceAttachLock = Any()
        private val openGenerationLock = Any()
        private val slotCommandMutex = Mutex()
        private val pendingRenderTeardowns = AtomicInteger(0)
        private val commandDispatcher = SlotCommandDispatcher(
            scope = engineScope,
            mutex = slotCommandMutex,
            isClosed = { released.get() },
        )
        private val renderSignal = AtomicBoolean(false)
        private val openGeneration = AtomicLong(0L)
        @Volatile
        private var externalPrepGen: Long = 0L
        @Volatile
        private var loadedOpenGen: Long = 0L

        @Volatile
        private var mpvPtr: Pointer? = null

        @Volatile
        private var instanceStopFlag: AtomicBoolean? = null

        @Volatile
        private var renderCtxPtr: Pointer? = null

        @Volatile
        private var offscreenGl: DesktopGlContext? = null

        @Volatile
        private var activeProxySessionUrl: String? = null

        fun mediaBytesRead(): Long? = activeProxySessionUrl?.let { playbackProxy?.mediaBytesRead(it) }

        private val activeSubtitleProxySessionUrls = CopyOnWriteArrayList<String>()

        @Volatile
        private var currentMainIsVerifiedLocal: Boolean = false

        @Volatile
        private var renderThreadId: Long = -1L

        @Volatile
        var activeRenderMode: MpvRenderBackendMode = MpvRenderBackendMode.SW
            private set

        @Volatile
        private var initializedInWidMode: Boolean = false

        @Volatile
        private var attachedNativeWid: Long = 0L
        private val attachedNativeWidFlow = MutableStateFlow(0L)

        @Volatile
        private var currentConfig: SlotPlaybackConfig = SlotPlaybackConfig()

        @Volatile
        private var latestAspectMode: VideoAspectMode = VideoAspectMode.FIT

        @Volatile
        private var currentRequest: ResolvedPlaybackRequest? = null

        @Volatile
        private var userVolume: Float = defaultSlotVolume

        @Volatile
        private var audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT

        @Volatile
        var userMuted: Boolean = false
            private set

        @Volatile
        private var currentSpeed: Float = 1.0f

        @Volatile
        private var loudnessMode: BroadcastLoudnessMode = globalLoudnessMode

        @Volatile
        private var decoderOverride: VideoDecoderMode? = null

        @Volatile
        private var renderPaused: Boolean = backgroundAudioOnly

        @Volatile
        private var isPausedState: Boolean = false

        @Volatile
        private var wasPausedForCache: Boolean = false

        @Volatile
        private var forceRedrawPending: Boolean = false

        @Volatile
        private var streamInterlaced: Boolean = false

        @Volatile
        var pictureSettings: DesktopPictureSettings = videoEnhancementConfig.pictureSettings
            private set

        @Volatile
        private var enhancementConfig: DesktopVideoEnhancementConfig = videoEnhancementConfig

        private val rebufferCounter = AtomicInteger(0)
        private val wasapiFallbackStep = AtomicInteger(0)
        private val wasapiStepPending = AtomicBoolean(false)
        private val lastWasapiStepAtMs = AtomicLong(WASAPI_STEP_TIME_UNSET)

        @Volatile
        private var lastObservedDeviceList: String? = null

        @Volatile
        private var viewportW: Int = 1280

        @Volatile
        private var viewportH: Int = 720

        @Volatile
        private var nativeVideoW: Int = 0

        @Volatile
        private var nativeVideoH: Int = 0

        // Display (aspect-corrected, square-pixel) size used for the offscreen render target, so anamorphic
        // SD/HDV frames are not letterboxed by mpv inside a storage-ratio FBO and then re-fitted by Compose.
        @Volatile
        private var displayVideoW: Int = 0

        @Volatile
        private var displayVideoH: Int = 0

        @Volatile
        private var cachedPositionMs: Long = 0L

        @Volatile
        private var cachedDurationMs: Long = 0L

        @Volatile
        private var cachedBufferSec: Double = 0.0

        @Volatile
        private var firstFrameSeenForGen: Long = -1L

        private val videoProgress = DesktopVideoProgress()
        private val observationEpoch = AtomicLong()
        @Volatile private var videoOutputOwner = Any()
        @Volatile private var lastDrawnFrame = -1L
        @Volatile private var videoTrackGen = -1L
        @Volatile private var playingGen = -1L
        @Volatile private var coreIdle = true

        fun interruptVideoObservation() {
            observationEpoch.incrementAndGet()
        }

        fun onFrameDrawn(frame: SlotRenderFrame) {
            if (frame.outputOwner === videoOutputOwner) lastDrawnFrame = frame.frameNumber
        }

        @Volatile
        private var pendingSmbFallbackUrl: String? = null

        @Volatile
        private var smbFallbackAttemptedForGen: Boolean = false

        @Volatile
        private var pendingSmbFallbackResumePosMs: Long? = null

        // Retain JNA Callback references for the entire lifetime of mpv/render contexts so GC never collects them.
        private var updateCallback: MpvRenderUpdateCallback? = null
        private var getProcCallback: MpvGlGetProcAddressCallback? = null

        private val renderThreadExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "dialbird-mpv-render-$slotId").apply {
                isDaemon = true
                renderThreadId = id
            }
        }
        private var eventThread: Thread? = null

        // Quad-buffered native raster pool so Skiko GPU upload never races PBO/SW write.
        private val poolSize = 4
        private val rasterPool = arrayOfNulls<RasterPoolSlot>(poolSize)
        private var poolW = 0
        private var poolH = 0
        private var poolSeq = 0L
        private val frameRetirementLock = Any()
        private val retiredFrames = ArrayDeque<SlotRenderFrame>(3)

        private val glParams = LibMpvNative.RenderParamList(8)
        private val swParams = LibMpvNative.RenderParamList(8)
        private val swSizeMem = Memory(8)
        private val swFormatMem = Memory(5).apply {
            val bytes = "bgra\u0000".toByteArray(Charsets.US_ASCII)
            write(0L, bytes, 0, bytes.size)
        }
        private val swStrideMem = Memory(8)
        private val fboMem = Memory(16)
        private val flipYMem = Memory(4).apply { setInt(0, FBO_READBACK_FLIP_Y) }

        private fun slotDiskCacheDir(): File = File(File(paths.cacheDir, cacheSubdirName), "slot-$slotId")

        private fun shouldUseNativeWid(isMultiView: Boolean = currentConfig.isMultiView): Boolean =
            detectDesktopOs() == DesktopOs.WINDOWS &&
                useCustomGlRender &&
                attachedNativeWid != 0L &&
                !isMultiView

        fun attachNativeWindow(hwnd: Long) {
            if (released.get() || hwnd == 0L) return
            if (attachedNativeWid != hwnd) interruptVideoObservation()
            val shouldReinit = synchronized(surfaceAttachLock) {
                val changed = attachedNativeWid != hwnd
                attachedNativeWid = hwnd
                attachedNativeWidFlow.value = hwnd
                mpvPtr != null && (changed || !initializedInWidMode) && shouldUseNativeWid()
            }
            if (shouldReinit) {
                reinitializeSurfaceModeAsync()
            }
        }

        fun detachNativeWindow(expectedHwnd: Long = 0L) {
            if (released.get()) return
            val didDetach = synchronized(surfaceAttachLock) {
                if (expectedHwnd != 0L && attachedNativeWid != expectedHwnd) return@synchronized false
                if (attachedNativeWid == 0L) return@synchronized false
                interruptVideoObservation()
                attachedNativeWid = 0L
                attachedNativeWidFlow.value = 0L
                mpvPtr != null && initializedInWidMode
            }
            if (expectedHwnd == 0L || attachedNativeWid == 0L) {
                displayHdrController.onSlotStoppedOrReleased(slotId)
            }
            if (didDetach) {
                reinitializeSurfaceModeAsync()
            }
        }

        private fun reinitializeSurfaceModeAsync() {
            engineScope.launch {
                if (released.get()) return@launch
                var savedReq: ResolvedPlaybackRequest? = null
                var savedCfg = SlotPlaybackConfig()
                var resumeMs = 0L
                var wasPaused = false
                var expectedGen = 0L
                var shouldReopen = false
                slotCommandMutex.withLock {
                    synchronized(initLock) {
                        if (!released.get() && mpvPtr != null && shouldUseNativeWid() != initializedInWidMode) {
                            synchronized(openGenerationLock) {
                                val req = currentRequest
                                if (req != null) {
                                    savedReq = req
                                    expectedGen = openGeneration.get()
                                    shouldReopen = true
                                }
                            }
                            if (shouldReopen) {
                                savedCfg = currentConfig
                                resumeMs = cachedPositionMs
                                wasPaused = isPausedState
                                teardownMpvInstanceLocked()
                            }
                        }
                    }
                }
                val reqToReopen = savedReq
                if (shouldReopen && reqToReopen != null && !released.get()) {
                    val resumeCfg = savedCfg.copy(
                        playWhenReady = !wasPaused,
                        startPositionMs = if (!savedCfg.isLive && resumeMs > 0L) resumeMs else savedCfg.startPositionMs,
                    )
                    openInternal(reqToReopen, resumeCfg, expectedOpenGen = expectedGen)
                }
            }
        }

        private fun ensureInitialized(isMultiView: Boolean = currentConfig.isMultiView): Pointer? {
            if (released.get()) return null
            val wantWid = shouldUseNativeWid(isMultiView)
            if (mpvPtr != null && wantWid == initializedInWidMode) {
                return mpvPtr
            }
            synchronized(initLock) {
                if (released.get()) return null
                val (currentWantWid, widSnapshot) = synchronized(surfaceAttachLock) {
                    shouldUseNativeWid(isMultiView) to attachedNativeWid
                }
                if (mpvPtr != null) {
                    if (currentWantWid == initializedInWidMode) return mpvPtr
                    teardownMpvInstanceLocked()
                }
                nativeInitHookForTest?.invoke()
                val caBundleFile = runCatching { ensureCaBundleExported() }.getOrNull()
                val api = LibMpvNative.api
                val handle = api.mpv_create() ?: throw IllegalStateException("mpv_create returned null")

                val os = detectDesktopOs()
                val useWid = currentWantWid && os == DesktopOs.WINDOWS && widSnapshot != 0L
                if (useWid) {
                    api.mpv_set_option_string(handle, "vo", "gpu-next")
                    api.mpv_set_option_string(handle, "gpu-api", "d3d11")
                    api.mpv_set_option_string(handle, "wid", widSnapshot.toString())
                    api.mpv_set_option_string(handle, "hwdec", "d3d11va")
                    enhancementConfig.d3d11Adapter?.trim()?.takeIf { it.isNotEmpty() }?.let { adapter ->
                        api.mpv_set_option_string(handle, "d3d11-adapter", adapter)
                    }
                } else {
                    api.mpv_set_option_string(handle, "vo", if (useCustomGlRender) "libmpv" else "null")
                    when (os) {
                        DesktopOs.WINDOWS -> {
                            api.mpv_set_option_string(handle, "hwdec", "d3d11va-copy")
                            api.mpv_set_option_string(handle, "gpu-hwdec-interop", "d3d11-egl")
                        }
                        DesktopOs.MACOS -> {
                            api.mpv_set_option_string(handle, "ao", "coreaudio")
                            api.mpv_set_option_string(handle, "hwdec", "videotoolbox-copy")
                        }
                        DesktopOs.LINUX -> {
                            api.mpv_set_option_string(handle, "ao", "pulse,pipewire,alsa,auto")
                            api.mpv_set_option_string(handle, "hwdec", "auto-copy")
                        }
                    }
                }
                if (os == DesktopOs.WINDOWS) {
                    api.mpv_set_option_string(handle, "ao", "wasapi")
                }
                api.mpv_set_option_string(handle, "volume-max", PlaybackConstants.MAX_AUDIO_GAIN_PERCENT.toString())
                api.mpv_set_option_string(handle, "keep-open", "no")
                api.mpv_set_option_string(handle, "idle", "yes")
                api.mpv_set_option_string(handle, "terminal", "no")
                api.mpv_set_option_string(handle, "msg-level", "all=warn")
                api.mpv_set_option_string(handle, "hwdec-codecs", "all")
                api.mpv_set_option_string(handle, "video-sync", "audio")
                api.mpv_set_option_string(handle, "demuxer-lavf-analyzeduration", "1.2")
                api.mpv_set_option_string(handle, "demuxer-lavf-probesize", "1048576")
                api.mpv_set_option_string(handle, "network-timeout", "15")
                api.mpv_set_option_string(handle, "sub-visibility", "yes")
                buildMpvSecurityOptions(caBundleFile = caBundleFile).forEach { (k, v) ->
                    api.mpv_set_option_string(handle, k, v)
                }
                // Plex-validated stability guards (P0-4): never fail playback if exclusive sink is busy,
                // preserve multichannel PCM without downmix, skip slow MKV start-time probing, and keep surround mix unity.
                PLEX_STABILITY_OPTIONS.forEach { (k, v) ->
                    api.mpv_set_option_string(handle, k, v)
                }

                val rc = api.mpv_initialize(handle)
                if (rc < 0) {
                    api.mpv_destroy(handle)
                    throw IllegalStateException("mpv_initialize failed ($rc): ${api.mpv_error_string(rc)}")
                }

                // Observe state, video HDR/interlaced params, audio params & track properties.
                OBSERVED_MPV_PROPERTIES.forEachIndexed { index, (propName, propFormat) ->
                    api.mpv_observe_property(handle, (index + 1).toLong(), propName, propFormat)
                }
                api.mpv_request_log_messages(handle, "warn")

                val stopFlag = AtomicBoolean(false)
                synchronized(handleLifecycleLock) {
                    mpvPtr = handle
                    instanceStopFlag = stopFlag
                    initializedInWidMode = useWid
                }
                startEventLoop(handle, stopFlag)
                if (useWid) {
                    activeRenderMode = MpvRenderBackendMode.WID_GPU_NEXT
                } else if (useCustomGlRender) {
                    if (!initRenderContextOnRenderThread(handle)) {
                        teardownMpvInstanceLocked()
                        if (released.get()) return null
                        throw IllegalStateException("Failed or timed out initializing mpv render context")
                    }
                }
                val surfaceDrifted = synchronized(surfaceAttachLock) {
                    shouldUseNativeWid(isMultiView) != useWid
                }
                if (surfaceDrifted) {
                    reinitializeSurfaceModeAsync()
                }
                return handle
            }
        }

        private var holdsGlShareRef = false

        private fun submitToRenderThread(block: () -> Unit): Boolean {
            if (released.get() || renderThreadExecutor.isShutdown) return false
            return try {
                renderThreadExecutor.execute(block)
                true
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                false
            }
        }

        private fun initRenderContextOnRenderThread(mpv: Pointer): Boolean {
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
                    if (released.get() || timedOut.get()) return@submitToRenderThread
                    val resRef = PointerByReference()
                    var glReady = false
                    if (!forceSoftwareRender) {
                        var gl: DesktopGlContext? = null
                        var shareRefAcquired = false
                        synchronized(glShareLock) {
                            val rootShare = if (preferGlShared) sharedGlRootContext else null
                            gl = DesktopGlContext.createOffscreen(rootShare)
                            val shareHandle = gl?.sharedContextHandle
                            if (gl != null && preferGlShared && shareHandle != null) {
                                activeSharedContextHandles.add(shareHandle)
                                if (sharedGlRootContext == null) {
                                    sharedGlRootContext = shareHandle
                                }
                                sharedGlRootRefCount++
                                shareRefAcquired = true
                            }
                        }
                        val activeGl = gl
                        if (activeGl != null) {
                            val getProc = object : MpvGlGetProcAddressCallback {
                                override fun invoke(ctx: Pointer?, name: String): Pointer? = activeGl.getProcAddress(name)
                            }
                            val glInitMem = Memory(16)
                            glInitMem.setPointer(0L, com.sun.jna.CallbackReference.getFunctionPointer(getProc))
                            glInitMem.setPointer(8L, null)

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
                                    activeGl.sharedContextHandle?.let(::releaseSharedGlContextRefLocked)
                                }
                                activeGl.close()
                            }
                        }
                    }

                    if (!glReady && !released.get() && !timedOut.get()) {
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
                        if (!released.get() && !timedOut.get() && mpvPtr === mpv && localRenderCtx != null) {
                            val rCtx = localRenderCtx
                            val cb = object : MpvRenderUpdateCallback {
                                override fun invoke(ctx: Pointer?) {
                                    if (released.get() || renderPaused) return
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
                                localGl.sharedContextHandle?.let(::releaseSharedGlContextRefLocked)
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

        private val lastObservedHttpError = java.util.concurrent.atomic.AtomicReference<Pair<Long, Int>?>(null)

        private inline fun <T> withLiveMpvResult(mpv: Pointer, block: (Pointer) -> T): T? {
            if (released.get()) return null
            return synchronized(handleLifecycleLock) {
                if (released.get() || mpvPtr !== mpv) null else block(mpv)
            }
        }

        private fun dispatchListeners(action: (PlaybackEngineListener) -> Unit) {
            if (released.get()) return
            engineScope.launch {
                if (released.get()) return@launch
                listeners.forEach { runCatching { action(it) } }
            }
        }

        private fun triggerPausedFrameDrain() {
            if (released.get() || renderPaused || initializedInWidMode) return
            forceRedrawPending = true
            offscreenGl?.requestImmediateReadback()
            if (renderSignal.compareAndSet(false, true)) {
                if (!submitToRenderThread(::drainRenderSignal)) {
                    renderSignal.set(false)
                }
            }
        }

        private fun attemptWasapiExclusiveStepDown(mpv: Pointer) {
            if (detectDesktopOs() != DesktopOs.WINDOWS || released.get()) return
            val nowMs = System.nanoTime() / 1_000_000L
            val lastStepAt = lastWasapiStepAtMs.get()
            if (lastStepAt != WASAPI_STEP_TIME_UNSET && nowMs - lastStepAt < WASAPI_STEP_DEBOUNCE_MS) return
            if (!wasapiStepPending.compareAndSet(false, true)) return
            val gen = openGeneration.get()
            val enqueued = commandDispatcher.enqueue {
                try {
                    if (released.get() || openGeneration.get() != gen) return@enqueue
                    synchronized(handleLifecycleLock) {
                        val liveMpv = mpvPtr ?: return@synchronized
                        if (released.get() || openGeneration.get() != gen || liveMpv != mpv) return@synchronized
                        val step = wasapiStepAfterFailure(
                            current = wasapiFallbackStep.get(),
                            codec = LibMpvNative.getStringProp(liveMpv, "audio-codec-name"),
                            passthrough = LibMpvNative.getStringProp(liveMpv, "audio-spdif"),
                        ) ?: return@synchronized
                        val (channels, exclusive) = nextWasapiExclusiveFallbackStep(step) ?: return@synchronized
                        wasapiFallbackStep.set(step)
                        val api = LibMpvNative.api
                        api.mpv_set_property_string(liveMpv, "audio-exclusive", if (exclusive) "yes" else "no")
                        api.mpv_set_property_string(liveMpv, "audio-channels", channels)
                        if (!exclusive) {
                            api.mpv_set_property_string(liveMpv, "audio-spdif", "")
                        }
                        LibMpvNative.commandAsync(liveMpv, 0L, "ao-reload")
                        lastWasapiStepAtMs.set(System.nanoTime() / 1_000_000L)
                    }
                } finally {
                    wasapiStepPending.set(false)
                }
            }
            if (!enqueued) {
                wasapiStepPending.set(false)
            }
        }

        fun handleAudioDeviceHotplug() {
            if (released.get() || mpvPtr == null) return
            wasapiFallbackStep.set(0)
            wasapiStepPending.set(false)
            lastWasapiStepAtMs.set(WASAPI_STEP_TIME_UNSET)
            withLiveMpv { mpv ->
                if (detectDesktopOs() == DesktopOs.WINDOWS) {
                    applyDesktopAudioOptionsLocked(mpv, currentConfig.engineConfig)
                }
                LibMpvNative.commandAsync(mpv, 0L, "ao-reload")
            }
        }

        private fun ownsOutput(gen: Long): Boolean =
            gen > 0 && gen == loadedOpenGen && gen == openGeneration.get() &&
                !released.get() && !engineReleased.get() && slotPlayers[slotId] === this

        private fun refreshSelectedVideo(mpv: Pointer, gen: Long) {
            if (!ownsOutput(gen)) return
            val active = withLiveMpvResult(mpv) {
                LibMpvNative.getFlagProp(it, "vo-configured") == true &&
                    (LibMpvNative.getIntProp(it, "current-tracks/video/id") ?: 0L) > 0 &&
                    LibMpvNative.getFlagProp(it, "current-tracks/video/image") == false &&
                    LibMpvNative.getFlagProp(it, "current-tracks/video/albumart") != true
            } ?: return
            if (ownsOutput(gen)) videoTrackGen = if (active) gen else -1L
        }

        private fun recordFirstVideoOutput(gen: Long) {
            if (firstFrameSeenForGen == gen || videoTrackGen != gen || nativeVideoW <= 0 || nativeVideoH <= 0) return
            val request = synchronized(openGenerationLock) {
                if (!ownsOutput(gen) || firstFrameSeenForGen == gen || renderPaused ||
                    _slots.value[slotId]?.status != SlotPlaybackStatus.READY
                ) return
                val request = currentRequest ?: return
                firstFrameSeenForGen = gen
                updateSlotState(slotId) { it.copy(firstFrameRendered = true, isConnecting = false, isRadio = false) }
                request
            }
            dispatchListeners {
                if (ownsOutput(gen) && currentRequest === request) it.onFirstVideoFrame(slotId, request.url)
            }
        }

        private fun observingOutput(gen: Long, epoch: Long): Boolean {
            if (!ownsOutput(gen) || epoch != observationEpoch.get() || playingGen != gen) return false
            val state = _slots.value[slotId] ?: return false
            return state.canObserveLiveVideo(
                visible = focusedSurfaces.containsKey(slotId) && (!initializedInWidMode || attachedNativeWid != 0L),
                activeVideo = videoTrackGen == gen && firstFrameSeenForGen == gen,
                interrupted = coreIdle || isPausedState || renderPaused || backgroundAudioOnly || wasPausedForCache,
            )
        }

        @Volatile private var audioOnlyGen = -1L
        private val radioProgress = RadioProgress()

        private fun sampleRadio(mpv: Pointer, gen: Long) {
            val state = _slots.value[slotId] ?: return
            if (audioOnlyGen != gen || !state.isLive || state.isRadio || state.firstFrameRendered || !ownsOutput(gen)) return
            val trackId = state.audioTracks.firstOrNull { it.isSelected }?.trackId.orEmpty()
            val playing = playingGen == gen && state.isPlaying && !state.isBuffering && !coreIdle && !isPausedState
            val clock = if (playing) withLiveMpvResult(mpv) {
                if (LibMpvNative.getStringProp(it, "current-ao").let { ao -> ao.isNullOrBlank() || ao == "null" }) null
                else LibMpvNative.getDoubleProp(it, "audio-pts")
            } else null
            if (radioProgress.sample(gen, trackId, true, clock)) {
                synchronized(openGenerationLock) {
                    if (ownsOutput(gen) && playingGen == gen && audioOnlyGen == gen) {
                        updateSlotState(slotId) { if (it.isPlaying && !it.firstFrameRendered) it.copy(isRadio = true) else it }
                    }
                }
            }
        }

        private fun sampleVideoOutput(mpv: Pointer, nowMs: Long) {
            val gen = openGeneration.get()
            val epoch = observationEpoch.get()
            val request = currentRequest ?: return
            val channel = currentConfig.channelId
            val frame = when {
                !observingOutput(gen, epoch) -> null
                initializedInWidMode -> MpvRenderSample.freshToken(withLiveMpvResult(mpv) { LibMpvNative.getStringProp(it, "vo-passes") })
                else -> lastDrawnFrame.takeIf { it >= 0L }
            }
            val tile = currentConfig.isMultiView
            if (!videoProgress.sample(nowMs, channel, epoch, frame, if (tile) gen else null)) return
            engineScope.launch {
                if (!observingOutput(gen, epoch) || currentRequest !== request || mpvPtr !== mpv) return@launch
                if (!initializedInWidMode && frame != lastDrawnFrame) return@launch
                listeners.forEach { listener ->
                    if (ownsOutput(gen)) runCatching { listener.onVideoStall(slotId, channel) }
                }
                // The controller owns a tile's common retry and standby budget.
                if (tile) return@launch
                // Reuse this slot and its existing provider lease. A user tune or stop wins the CAS.
                if (observingOutput(gen, epoch)) {
                    openInternal(request, currentConfig.copy(playWhenReady = true), expectedOpenGen = gen)
                }
            }
        }

        private fun startEventLoop(mpv: Pointer, stopFlag: AtomicBoolean) {
            val thread = Thread {
                val api = LibMpvNative.api
                var nextSampleMs = Long.MIN_VALUE
                while (!released.get() && !stopFlag.get() && mpvPtr == mpv) {
                    val nowMs = System.nanoTime() / 1_000_000L
                    if (nowMs >= nextSampleMs) {
                        nextSampleMs = nowMs + 1_000L
                        sampleRadio(mpv, openGeneration.get())
                        sampleVideoOutput(mpv, nowMs)
                    }
                    val ev = api.mpv_wait_event(mpv, 0.25) ?: continue
                    if (released.get() || stopFlag.get() || mpvPtr !== mpv) break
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
                                if (isWasapiExclusiveFormatFailureLog(msgText, log?.prefix)) {
                                    attemptWasapiExclusiveStepDown(mpv)
                                }
                            }
                        }
                        LibMpvNative.MPV_EVENT_FILE_LOADED -> {
                            lastObservedHttpError.set(null)
                            refreshTracksFromMpv(mpv)
                            val gen = openGeneration.get()
                            applyQueuedExternalSubtitles(mpv, gen)
                            updateSlotState(slotId) { st ->
                                st.copy(
                                    status = SlotPlaybackStatus.READY,
                                    isConnecting = false,
                                    isBuffering = false,
                                    isPlaying = st.playWhenReady,
                                    hasMediaItem = true,
                                    cues = emptyList(),
                                )
                            }
                            dispatchListeners {
                                it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.READY)
                                it.onPlaybackActivityChanged()
                            }
                            if (!initializedInWidMode && firstFrameSeenForGen != gen && !released.get()) {
                                renderSignal.set(true)
                                if (!submitToRenderThread(::drainRenderSignal)) {
                                    renderSignal.set(false)
                                }
                            }
                        }
                        LibMpvNative.MPV_EVENT_VIDEO_RECONFIG -> {
                            interruptVideoObservation()
                            refreshSelectedVideo(mpv, openGeneration.get())
                            syncVideoDimensions(mpv)
                            if (isPausedState) {
                                triggerPausedFrameDrain()
                            }
                        }
                        LibMpvNative.MPV_EVENT_SEEK -> {
                            playingGen = -1L
                            interruptVideoObservation()
                            if (isPausedState) {
                                triggerPausedFrameDrain()
                            }
                        }
                        LibMpvNative.MPV_EVENT_PLAYBACK_RESTART -> {
                            val gen = openGeneration.get()
                            if (!ownsOutput(gen)) continue
                            playingGen = gen
                            refreshSelectedVideo(mpv, gen)
                            updateSlotState(slotId) { st ->
                                st.copy(
                                    isBuffering = false,
                                    isConnecting = false,
                                    status = if (st.hasMediaItem) SlotPlaybackStatus.READY else st.status,
                                )
                            }
                            if (initializedInWidMode && attachedNativeWid != 0L && videoTrackGen == gen) {
                                syncVideoDimensions(mpv)
                                // Playback restarted with a selected output frame, not merely an opened file.
                                if (withLiveMpvResult(mpv) {
                                        LibMpvNative.getFlagProp(it, "video-frame-info/interlaced")
                                    } != null
                                ) recordFirstVideoOutput(gen)
                            }
                            if (isPausedState) {
                                triggerPausedFrameDrain()
                            }
                        }
                        LibMpvNative.MPV_EVENT_END_FILE -> {
                            playingGen = -1L
                            interruptVideoObservation()
                            val endFile = ev.data?.let { MpvEventEndFile(it) }
                            val reason = endFile?.reason ?: 0
                            val err = endFile?.error ?: 0
                            val (eventGen, fallbackUrl, savedReq) = synchronized(openGenerationLock) {
                                val g = openGeneration.get()
                                val req = currentRequest
                                if (released.get() || req == null || g <= 0L || g != loadedOpenGen) {
                                    Triple(-1L, null, null)
                                } else {
                                    Triple(g, pendingSmbFallbackUrl, req)
                                }
                            }
                            if (eventGen <= 0L || savedReq == null) {
                                continue
                            }
                            if (reason == LibMpvNative.MPV_END_FILE_REASON_ERROR || err < 0) {
                                val gen = eventGen
                                if (!fallbackUrl.isNullOrBlank() &&
                                    !smbFallbackAttemptedForGen &&
                                    !released.get()
                                ) {
                                    smbFallbackAttemptedForGen = true
                                    pendingSmbFallbackUrl = null
                                    val resumeMs = cachedPositionMs.takeIf { it > 0L } ?: pendingSmbFallbackResumePosMs
                                    val fallbackReq = savedReq.copy(
                                        url = fallbackUrl,
                                        headers = stripSmbFallbackHeader(savedReq.headers),
                                        resolvePortalLink = null,
                                        resolvePortalLinkSuspend = null,
                                    )
                                    val fallbackCfg = currentConfig.copy(startPositionMs = resumeMs)
                                    engineScope.launch {
                                        if (!released.get() && openGeneration.get() == gen) {
                                            openInternal(fallbackReq, fallbackCfg, expectedOpenGen = gen)
                                        }
                                    }
                                    continue
                                }
                                val logHttpCode = lastObservedHttpError.get()?.takeIf { it.first == gen }?.second
                                // The origin-bound proxy answers its own policy/transport failures with 403/502; ask it
                                // whether the status mpv saw came from the provider or from the proxy itself.
                                val proxyFailure = activeProxySessionUrl?.let { proxyUrl ->
                                    runCatching { playbackProxy?.lastFailureForSession(proxyUrl) }.getOrNull()
                                }
                                val attribution = attributeProxiedPlaybackError(logHttpCode, proxyFailure)
                                val httpCode = attribution.httpStatusCode
                                val baseMsg = if (err < 0) {
                                    withLiveMpvResult(mpv) { api.mpv_error_string(err) } ?: "Playback error"
                                } else {
                                    "Playback error"
                                }
                                val errMsg = if (httpCode != null) "HTTP $httpCode ($baseMsg)" else baseMsg
                                val committedError = synchronized(openGenerationLock) {
                                    if (released.get() || openGeneration.get() != gen || currentRequest !== savedReq) {
                                        false
                                    } else {
                                        updateSlotState(slotId) { st ->
                                            st.copy(
                                                status = SlotPlaybackStatus.ERROR,
                                                isPlaying = false,
                                                isBuffering = false,
                                                isConnecting = false,
                                                errorCode = attribution.errorCode,
                                                errorMessage = errMsg,
                                            )
                                        }
                                        true
                                    }
                                }
                                if (committedError) {
                                    // Surface the provider's HTTP status (and Retry-After) so DialbirdStore's failover circuit
                                    // breaker and HTTP recovery hints run consistently; proxy-made failures are reported as
                                    // network (no status) or as a TRANSPORT_BLOCKED policy block, never as a provider 403/502.
                                    val evt = SlotErrorEvent(
                                        errorCode = attribution.errorCode,
                                        rawErrorCode = err,
                                        localizedMessage = errMsg,
                                        httpStatusCode = httpCode,
                                        retryAfterHeader = attribution.retryAfterHeader,
                                        isTransientTransportError = proxyFailure?.proxyKind ==
                                            OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE,
                                        emptyHttpResponse = proxyFailure == null && httpCode == null &&
                                            activeProxySessionUrl?.let { playbackProxy?.emptyHttpResponse(it) } == true,
                                        transportErrorMessage = attribution.transportErrorMessage,
                                        isBlockedByNetworkPolicy = attribution.isBlockedByNetworkPolicy,
                                    )
                                    dispatchListeners {
                                        if (openGeneration.get() != gen || currentRequest !== savedReq) return@dispatchListeners
                                        it.onSlotError(slotId, evt)
                                        it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR)
                                    }
                                }
                            } else if (reason == LibMpvNative.MPV_END_FILE_REASON_EOF) {
                                val committedEnd = synchronized(openGenerationLock) {
                                    if (released.get() || openGeneration.get() != eventGen || currentRequest !== savedReq) {
                                        false
                                    } else {
                                        updateSlotState(slotId) { st ->
                                            st.copy(
                                                status = SlotPlaybackStatus.ENDED,
                                                isPlaying = false,
                                                isBuffering = false,
                                            )
                                        }
                                        true
                                    }
                                }
                                if (committedEnd) {
                                    dispatchListeners {
                                        if (openGeneration.get() != eventGen || currentRequest !== savedReq) return@dispatchListeners
                                        it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ENDED)
                                        it.onStreamEnded(slotId)
                                        it.onPlaybackActivityChanged()
                                    }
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
            if (released.get()) return
            val name = prop.name ?: return
            val data = prop.data ?: return
            when (name) {
                "pause" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    val paused = data.getInt(0) != 0
                    if (isPausedState != paused) interruptVideoObservation()
                    isPausedState = paused
                    offscreenGl?.setImmediateReadbackMode(paused)
                    updateSlotState(slotId) { st -> st.copy(playWhenReady = !paused, isPlaying = !paused && !st.isBuffering && st.hasMediaItem) }
                    dispatchListeners {
                        it.onPlayWhenReadyChanged(slotId, !paused)
                        it.onPlaybackActivityChanged()
                    }
                }
                "paused-for-cache", "core-idle" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    if (name == "core-idle") {
                        coreIdle = data.getInt(0) != 0
                        if (coreIdle) interruptVideoObservation()
                    }
                    val bufFlag = withLiveMpvResult(mpv) { LibMpvNative.getFlagProp(it, "paused-for-cache") } ?: return
                    val prevBuf = wasPausedForCache
                    wasPausedForCache = bufFlag
                    if (!prevBuf && bufFlag && firstFrameSeenForGen == openGeneration.get()) {
                        rebufferCounter.incrementAndGet()
                    }
                    val isEdge = prevBuf != bufFlag
                    if (isEdge) interruptVideoObservation()
                    updateSlotState(slotId) { st -> applyCacheBufferingChange(st, bufFlag, isEdge) }
                    if (isEdge) {
                        // Mid-stream rebuffer edges must reach DialbirdStore (spinner + stall watchdog), matching
                        // AndroidMpvPlaybackEngine. The status is re-read at dispatch time because listener
                        // dispatch is asynchronous and rapid BUFFERING/READY edges could otherwise arrive reordered.
                        dispatchListeners { listener ->
                            val cur = _slots.value[slotId]
                            if (cur != null && isCacheBufferingDispatchable(cur)) {
                                listener.onPlaybackStatusChanged(slotId, cur.status)
                            }
                            listener.onPlaybackActivityChanged()
                        }
                    }
                    if (prevBuf && !bufFlag) {
                        triggerPausedFrameDrain()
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
                    dispatchListeners { it.onSeekableChanged(slotId, seekable) }
                }
                in VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES -> {
                    syncVideoDimensions(mpv)
                }
                "video-frame-info/interlaced" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    val interlaced = data.getInt(0) != 0
                    if (interlaced != streamInterlaced) {
                        streamInterlaced = interlaced
                        val gen = openGeneration.get()
                        withLiveMpv(expectedGen = gen) { liveMpv ->
                            applyVideoFilterAndHdrLocked(liveMpv, currentConfig.engineConfig)
                        }
                    }
                }
                "audio-device-list" -> if (prop.format == LibMpvNative.MPV_FORMAT_STRING) {
                    val devJson = data.getPointer(0)?.getString(0, "UTF-8")
                    val prev = lastObservedDeviceList
                    lastObservedDeviceList = devJson
                    if (prev != null && devJson != null && prev != devJson) {
                        handleAudioDeviceHotplug()
                    }
                }
                "track-list/count" -> {
                    refreshTracksFromMpv(mpv)
                }
                "sub-text" -> if (prop.format == LibMpvNative.MPV_FORMAT_STRING) {
                    // Subtitles are rendered natively via libass/mpv (`sub-visibility=yes`);
                    // never duplicate text cues in Skia overlay alongside video.
                    if (slots.value[slotId]?.cues?.isNotEmpty() == true) {
                        updateSlotState(slotId) { st -> st.copy(cues = emptyList()) }
                        dispatchListeners { it.onCuesChanged(slotId, emptyList()) }
                    }
                }
            }
        }

        private fun readClassifiedStreamFormatsLocked(liveMpv: Pointer, aspect: Float): ClassifiedStreamFormats {
            val colormatrix = LibMpvNative.getStringProp(liveMpv, "video-params/colormatrix").orEmpty()
            val primaries = LibMpvNative.getStringProp(liveMpv, "video-params/primaries").orEmpty()
            val gamma = LibMpvNative.getStringProp(liveMpv, "video-params/gamma").orEmpty()
            val doviProfileProp = LibMpvNative.getIntProp(liveMpv, "video-params/dolby-vision-profile")?.toInt()
                ?: LibMpvNative.getIntProp(liveMpv, "dovi")?.toInt()
                ?: 0
            // mpv exposes MaxRGB from HDR10+ metadata separately from container tags.
            val hasHdr10PlusSceneMetadata = listOf("scene-max-r", "scene-max-g", "scene-max-b").any { component ->
                LibMpvNative.getDoubleProp(liveMpv, "video-params/$component")
                    ?.let { it.isFinite() && it > 0.0 } == true
            }
            val videoCodec = LibMpvNative.getStringProp(liveMpv, "video-codec").orEmpty()
            val audioCodec = LibMpvNative.getStringProp(liveMpv, "audio-codec-name").orEmpty()
            val audioCodecLong = LibMpvNative.getStringProp(liveMpv, "audio-codec").orEmpty()
            val selectedAudioTitle = _slots.value[slotId]?.audioTracks?.firstOrNull { it.isSelected }?.rawLabel
                ?: LibMpvNative.getStringProp(liveMpv, "current-tracks/audio/title").orEmpty()
            val mediaTitle = LibMpvNative.getStringProp(liveMpv, "media-title").orEmpty()
            val metadataJson = LibMpvNative.getStringProp(liveMpv, "metadata").orEmpty()
            return classifyStreamFormats(
                colormatrix = colormatrix,
                primaries = primaries,
                gamma = gamma,
                doviProfileProp = doviProfileProp,
                hasHdr10PlusSceneMetadata = hasHdr10PlusSceneMetadata,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                audioCodecDescription = audioCodecLong,
                audioTrackTitle = selectedAudioTitle,
                mediaTitle = mediaTitle,
                metadataJson = metadataJson,
                aspectRatio = aspect,
            )
        }

        private fun syncVideoDimensions(mpv: Pointer) {
            val snap = withLiveMpvResult(mpv) { liveMpv ->
                val w = LibMpvNative.getIntProp(liveMpv, "width")?.toInt() ?: 0
                val h = LibMpvNative.getIntProp(liveMpv, "height")?.toInt() ?: 0
                if (w <= 0 || h <= 0) return@withLiveMpvResult null
                val fpsFloat = (LibMpvNative.getDoubleProp(liveMpv, "estimated-vf-fps")
                    ?: LibMpvNative.getDoubleProp(liveMpv, "container-fps")
                    ?: 0.0).toFloat()
                val aspect = LibMpvNative.getDoubleProp(liveMpv, "video-params/aspect")?.toFloat()
                    ?.takeIf { it > 0.1f }
                    ?: (w.toFloat() / h.toFloat())
                val classified = readClassifiedStreamFormatsLocked(liveMpv, aspect)
                val (dispW, dispH) = computeDisplayVideoSize(
                    storageW = w,
                    storageH = h,
                    displayAspect = aspect,
                    dwidth = LibMpvNative.getIntProp(liveMpv, "dwidth")?.toInt(),
                    dheight = LibMpvNative.getIntProp(liveMpv, "dheight")?.toInt(),
                )
                VideoDimensionsSnapshot(w, h, fpsFloat, aspect, classified, dispW, dispH)
            } ?: return

            displayVideoW = snap.displayWidth
            displayVideoH = snap.displayHeight
            nativeVideoW = snap.width
            nativeVideoH = snap.height
            val classified = snap.classified
            updateSlotState(slotId) { st ->
                st.copy(
                    videoWidth = snap.width,
                    videoHeight = snap.height,
                    videoFpsFloat = snap.fpsFloat,
                    videoFps = snap.fpsFloat.roundToInt(),
                    displayAspectRatio = snap.aspect,
                    hdrFormat = classified.hdrFormat,
                    dolbyVisionProfile = classified.dolbyVisionProfile,
                    audioObjectFormat = classified.audioObjectFormat,
                    isImaxEnhanced = classified.isImaxEnhanced,
                )
            }

            // Update BT.2408 subtitle white-level metadata & Windows Display HDR auto-toggle.
            val isHdr = WindowsDisplayHdrController.isHdrPlaybackActive(classified.hdrFormat, classified.dolbyVisionProfile)
            val bt2408 = WindowsDisplayHdrController.computeBt2408WhiteLevelMetadata(
                isHdr = isHdr,
                pgsHdrBrightnessPercent = currentConfig.engineConfig.clampedPgsHdrBrightnessPercent,
            )
            hdrWhiteLevelFlows.getOrPut(slotId) { MutableStateFlow(Bt2408WhiteLevelMetadata.SDR_DEFAULT) }.value = bt2408
            val gen = openGeneration.get()
            withLiveMpv(expectedGen = gen) { liveMpv ->
                LibMpvNative.api.mpv_set_property_string(liveMpv, "sub-color", bt2408.mpvSubColorArg)
            }
            val isHdrPresentationSurface = initializedInWidMode &&
                activeRenderMode == MpvRenderBackendMode.WID_GPU_NEXT &&
                attachedNativeWid != 0L
            if (enhancementConfig.autoDisplayHdrToggle && isHdrPresentationSurface) {
                displayHdrController.onSlotFormatChanged(
                    slotId = slotId,
                    hdrFormat = classified.hdrFormat,
                    dolbyVisionProfile = classified.dolbyVisionProfile,
                    hdr10PlusPresent = classified.hdr10PlusPresent,
                    targetHwnd = attachedNativeWid,
                )
            } else {
                displayHdrController.onSlotStoppedOrReleased(slotId)
            }

            dispatchListeners {
                it.onVideoFormatChanged(
                    slotId = slotId,
                    width = snap.width,
                    height = snap.height,
                    fps = snap.fpsFloat.roundToInt(),
                    fpsFloat = snap.fpsFloat,
                    displayAspectRatio = snap.aspect,
                    hdrFormat = classified.hdrFormat,
                )
            }
        }

        private fun refreshTracksFromMpv(mpv: Pointer) {
            val arr = withLiveMpvResult(mpv) { handle ->
                MpvTrackList.read { name -> LibMpvNative.getStringProp(handle, name) }
            } ?: return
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
                            streamIndex = obj["ff-index"]?.jsonPrimitive?.intOrNull,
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
                            isForced = obj["forced"]?.jsonPrimitive?.booleanOrNull == true,
                            isHearingImpaired = obj["hearing-impaired"]?.jsonPrimitive?.booleanOrNull == true,
                            isExternal = obj["external"]?.jsonPrimitive?.booleanOrNull == true,
                            streamIndex = obj["ff-index"]?.jsonPrimitive?.intOrNull,
                        ),
                    )
                }
            }
            val subtitles = MpvTrackList.attachSidecarRoles(subOpts, currentConfig.activeSubtitles)
            val audioOnly = MpvTrackList.audioOnly(arr)
            audioOnlyGen = if (audioOnly) openGeneration.get() else -1L
            updateSlotState(slotId) { st ->
                st.copy(audioTracks = audioOpts, subtitleTracks = subtitles, isRadio = st.isRadio && audioOnly)
            }
            dispatchListeners { it.onTracksChanged(slotId) }
        }

        private fun applyQueuedExternalSubtitles(mpv: Pointer, expectedGen: Long) {
            val subs = currentConfig.activeSubtitles
            if (subs.isEmpty()) return
            val req = currentRequest
            val mainVerifiedLocal = currentMainIsVerifiedLocal
            engineScope.launch {
                if (released.get() || openGeneration.get() != expectedGen) return@launch
                val resolvedSubs = ArrayList<Triple<ExternalSubtitleConfig, String, String?>>(subs.size)
                val mainOrigin = req?.url?.let(OriginBoundPlaybackProxy.OriginKey.Companion::fromUrl)
                val allowPrivateLan = req?.allowPrivateLan ?: false
                val userAgent = req?.userAgent ?: StreamUrlResolver.DEFAULT_USER_AGENT
                val baseHeaders = req?.headers?.let(::stripSmbFallbackHeader).orEmpty()

                for (sub in subs) {
                    if (released.get() || openGeneration.get() != expectedGen) return@launch
                    val rawSubUrl = sub.url.trim()
                    if (rawSubUrl.isEmpty()) continue
                    val isHttpSub = rawSubUrl.startsWith("http://", ignoreCase = true) ||
                        rawSubUrl.startsWith("https://", ignoreCase = true)
                    if (isHttpSub) {
                        val (rewrittenSub, verifyHost) = rewritePlexDirectForMpv(rawSubUrl)
                        if (!OriginBoundPlaybackProxy.isAllowedTargetUrl(
                                rawUrl = rewrittenSub,
                                allowPrivateLan = allowPrivateLan,
                            )
                        ) {
                            continue
                        }
                        val subOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(rawSubUrl)
                        val subHeaders = OriginBoundPlaybackProxy.externalSubtitleSessionHeaders(
                            mainHeaders = baseHeaders,
                            mainOrigin = mainOrigin,
                            subtitleOrigin = subOrigin,
                        )
                        val proxy = runCatching { getOrCreatePlaybackProxy() }.getOrNull() ?: continue
                        val proxiedSubUrl = runCatching {
                            proxy.registerExternalSubtitleSession(
                                targetUrl = rewrittenSub,
                                userAgent = userAgent,
                                headers = subHeaders,
                                allowPrivateLan = allowPrivateLan,
                                verifyHost = verifyHost,
                            )
                        }.getOrNull() ?: continue
                        resolvedSubs.add(Triple(sub, proxiedSubUrl, proxiedSubUrl))
                    } else {
                        if (!mainVerifiedLocal || !isVerifiedLocalFileForEngine(rawSubUrl)) continue
                        if (!isAllowedPlaybackUrl(rawSubUrl, isVerifiedLocalFile = true)) continue
                        resolvedSubs.add(Triple(sub, rawSubUrl, null))
                    }
                }

                if (resolvedSubs.isEmpty()) return@launch
                slotCommandMutex.withLock {
                    if (released.get() || openGeneration.get() != expectedGen) {
                        for ((_, _, proxyUrl) in resolvedSubs) {
                            if (proxyUrl != null) runCatching { playbackProxy?.unregisterSession(proxyUrl) }
                        }
                        return@withLock
                    }
                    synchronized(handleLifecycleLock) {
                        if (released.get() || openGeneration.get() != expectedGen || mpvPtr !== mpv) {
                            for ((_, _, proxyUrl) in resolvedSubs) {
                                if (proxyUrl != null) runCatching { playbackProxy?.unregisterSession(proxyUrl) }
                            }
                            return@synchronized
                        }
                        for ((sub, targetUrl, proxyUrl) in resolvedSubs) {
                            if (proxyUrl != null) {
                                activeSubtitleProxySessionUrls.add(proxyUrl)
                            }
                            val flag = if (sub.isDefault) "select" else "auto"
                            val cleanLabel = LibMpvNative.stripCrlfAndControl(sub.label)
                            val cleanLang = LibMpvNative.stripCrlfAndControl(sub.language)
                            LibMpvNative.command(mpv, "sub-add", targetUrl, flag, cleanLabel, cleanLang)
                        }
                    }
                }
            }
        }

        private fun chooseRenderTargetSize(): Pair<Int, Int> {
            val dw = displayVideoW
            val dh = displayVideoH
            return computeRenderTargetSize(
                viewportW = viewportW,
                viewportH = viewportH,
                videoW = if (dw > 0 && dh > 0) dw else nativeVideoW,
                videoH = if (dw > 0 && dh > 0) dh else nativeVideoH,
                isMultiView = currentConfig.isMultiView,
            )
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
            // All pooled slots are momentarily retained by an in-flight UI draw; allocate an unpooled slot.
            return createRasterSlot(w, h) to false
        }

        private fun clearRasterPool() {
            for (i in 0 until poolSize) {
                rasterPool[i]?.close()
                rasterPool[i] = null
            }
        }

        private fun publishRenderFrame(frame: SlotRenderFrame) {
            synchronized(frameRetirementLock) {
                val flow = frameFlows.getOrPut(slotId) { MutableStateFlow(null) }
                val prev = flow.value
                flow.value = frame
                if (prev != null) {
                    retiredFrames.addLast(prev)
                    while (retiredFrames.size > 2) {
                        retiredFrames.removeFirst().release()
                    }
                }
            }
        }

        private fun clearPublishedFrames(removeFlow: Boolean) {
            synchronized(frameRetirementLock) {
                val flow = if (removeFlow) frameFlows.remove(slotId) else frameFlows[slotId]
                val active = flow?.value
                if (flow != null) {
                    flow.value = null
                }
                active?.release()
                while (retiredFrames.isNotEmpty()) {
                    retiredFrames.removeFirst().release()
                }
            }
        }

        private fun drainRenderSignal() {
            if (released.get() || renderPaused || initializedInWidMode) {
                renderSignal.set(false)
                forceRedrawPending = false
                return
            }
            renderSignal.set(false)
            val forceRedraw = forceRedrawPending
            forceRedrawPending = false
            val gen = openGeneration.get()
            val owner = videoOutputOwner
            val hasFrame: Boolean
            val api = LibMpvNative.api
            var renderedWidth = 0
            var renderedHeight = 0
            var frameSnapshot: Image? = null
            var usedSlot: RasterPoolSlot? = null
            var usedSlotPooled = true
            var frameNumber = 0L

            synchronized(renderCtxLock) {
                if (released.get() || renderPaused || initializedInWidMode) return
                val rCtx = renderCtxPtr ?: return
                val flags = api.mpv_render_context_update(rCtx)
                hasFrame = (flags and LibMpvNative.MPV_RENDER_UPDATE_FRAME) != 0L
                if (!hasFrame && !(forceRedraw && nativeVideoW > 0)) return

                val (w, h) = chooseRenderTargetSize()
                val (slot, isPooled) = acquireRasterSlot(w, h)
                val gl = offscreenGl
                val ok = if (gl != null) {
                    if (isPausedState || forceRedraw) {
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
                        api.mpv_render_context_render(rCtx, glParams.memory) == 0
                    }
                } else {
                    swSizeMem.setInt(0L, w)
                    swSizeMem.setInt(4L, h)
                    swStrideMem.setLong(0L, w.toLong() * 4L)
                    swParams.clear()
                    swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_SIZE, swSizeMem)
                    swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_FORMAT, swFormatMem)
                    swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_STRIDE, swStrideMem)
                    swParams.addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_POINTER, slot.pixelPtr)
                    swParams.finish()
                    api.mpv_render_context_render(rCtx, swParams.memory) == 0
                }
                if (ok && !released.get()) {
                    api.mpv_render_context_report_swap(rCtx)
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
            if (released.get() || ownerSlot == null) {
                runCatching { if (!img.isClosed) img.close() }
                if (!usedSlotPooled) {
                    ownerSlot?.close()
                }
                return
            }
            if (nativeVideoW <= 0 || nativeVideoH <= 0) {
                mpvPtr?.let(::syncVideoDimensions)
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
                    ownerSlot.inUseCount.decrementAndGet()
                    if (!usedSlotPooled) {
                        ownerSlot.close()
                    }
                }
            }
            val videoFrame = hasFrame && videoTrackGen == gen
            synchronized(openGenerationLock) {
                if (!ownsOutput(gen) || videoOutputOwner !== owner) {
                    frame.release()
                    return
                }
                if (videoFrame) frame.outputOwner = owner
                publishRenderFrame(frame)
            }
            if (videoFrame) recordFirstVideoOutput(gen)
        }

        private fun emitOpenError(
            channelId: String,
            message: String,
            drmUnsupported: Boolean = false,
            engineUnavailable: Boolean = false,
            engineLibraryUnavailable: Boolean = false,
        ) {
            val evt = SlotErrorEvent(
                errorCode = PlaybackErrorCode.UNAVAILABLE,
                localizedMessage = message,
                isDrmUnsupported = drmUnsupported,
                isEngineUnavailable = engineUnavailable,
                isEngineLibraryUnavailable = engineUnavailable && engineLibraryUnavailable,
            )
            updateSlotState(slotId) {
                it.copy(
                    channelId = channelId,
                    status = SlotPlaybackStatus.ERROR,
                    errorCode = PlaybackErrorCode.UNAVAILABLE,
                    errorMessage = evt.localizedMessage,
                )
            }
            dispatchListeners {
                it.onSlotError(slotId, evt)
                it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR)
            }
        }

        /**
         * D-06: stops this slot and reports [errorCode] the way Android's `failActiveHolder` does, so the store shows
         * the reason (recording hand-off or provider connection limit) instead of retrying the stream.
         */
        fun failWithCode(channelId: String?, errorCode: PlaybackErrorCode, message: String) {
            if (released.get()) return
            stop()
            updateSlotState(slotId) {
                it.copy(
                    channelId = channelId ?: it.channelId,
                    status = SlotPlaybackStatus.ERROR,
                    playWhenReady = false,
                    isPlaying = false,
                    isBuffering = false,
                    isConnecting = false,
                    errorCode = errorCode,
                    errorMessage = message,
                )
            }
            val evt = SlotErrorEvent(errorCode = errorCode, localizedMessage = message)
            dispatchListeners {
                it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR)
                it.onSlotError(slotId, evt)
                it.onStreamUnavailable(slotId, errorCode, message)
            }
        }

        private fun unregisterAllProxySessions() {
            activeProxySessionUrl?.let { proxyUrl ->
                runCatching { playbackProxy?.unregisterSession(proxyUrl) }
            }
            activeProxySessionUrl = null
            val subUrls = activeSubtitleProxySessionUrls.toList()
            activeSubtitleProxySessionUrls.clear()
            for (subProxyUrl in subUrls) {
                runCatching { playbackProxy?.unregisterSession(subProxyUrl) }
            }
        }

        private fun isVerifiedLocalFileForEngine(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) return false
            if (trimmed.startsWith("\\\\")) {
                val (host, share) = parseUncHostAndShare(trimmed) ?: return false
                if (SmbRecordingStorage.sanitizeShareName(share) == null) return false
                if (!SmbRecordingStorage.isAllowedLanSmbHost(host)) return false
                return isConfiguredLanSmbHost(host)
            }
            val file = when {
                trimmed.startsWith("file:", ignoreCase = true) -> {
                    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
                    if (!uri.scheme.equals("file", ignoreCase = true) ||
                        uri.rawQuery != null ||
                        uri.rawFragment != null ||
                        !uri.isAbsolute ||
                        uri.isOpaque
                    ) {
                        return false
                    }
                    val auth = uri.authority
                    if (!auth.isNullOrEmpty() && !auth.equals("localhost", ignoreCase = true)) {
                        return false
                    }
                    val normalizedUri = if (auth.isNullOrEmpty()) uri else URI("file", null, uri.path, null)
                    val parsedPath = normalizedUri.path?.takeIf { it.isNotBlank() } ?: return false
                    runCatching { File(normalizedUri) }.getOrElse { File(parsedPath) }
                }
                WINDOWS_LOCAL_PATH_RE.matches(trimmed) || trimmed.startsWith("/") -> File(trimmed)
                else -> return false
            }
            val targetCanon = runCatching { file.canonicalFile }.getOrNull() ?: return false
            val targetPath = targetCanon.path
            val allowedRoots = buildList {
                add(paths.recordingsDir)
                add(paths.downloadsDir)
                runCatching { extraAllowedLocalRootsProvider() }.getOrNull()?.let(::addAll)
            }
            return allowedRoots.any { root ->
                val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
                val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separatorChar
                targetPath == rootCanon.path || targetPath.startsWith(rootPrefix)
            }
        }

        private fun isConfiguredLanSmbHost(host: String): Boolean {
            val normalizedHost = StreamUrlResolver.normalizeHost(host)
            if (normalizedHost.isEmpty()) return false
            val configuredHosts = buildList {
                fallbackSmbDvrConfigProvider?.invoke()?.takeIf { it.isConfigured }?.host?.let(::add)
                val plexCfg = plexConfigProvider?.invoke()
                plexCfg?.smbHostOverride?.let(::add)
                for (rawUrl in plexCfg?.lanBaseUrls.orEmpty()) {
                    val parsedHost = rawUrl.trim().toParsedHttpUrlOrNull()?.host ?: continue
                    val plexDirectIp = LanHostAddressPolicy.parsePlexDirectIpBytes(parsedHost)
                    if (plexDirectIp != null && plexDirectIp.size == 4) {
                        add(plexDirectIp.joinToString(".") { (it.toInt() and 0xFF).toString() })
                    } else {
                        add(parsedHost)
                    }
                }
            }
            return configuredHosts.any { candidate ->
                StreamUrlResolver.normalizeHost(candidate) == normalizedHost
            }
        }

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            latestAspectMode = config.aspectMode
            openInternal(request, config, expectedOpenGen = null)
        }

        private suspend fun openInternal(
            request: ResolvedPlaybackRequest,
            config: SlotPlaybackConfig,
            expectedOpenGen: Long?,
        ) {
            if (released.get()) return
            val gen = synchronized(openGenerationLock) {
                if (released.get()) return
                if (expectedOpenGen == null) {
                    val next = openGeneration.incrementAndGet()
                    externalPrepGen = next
                    next
                } else {
                    if (!openGeneration.compareAndSet(expectedOpenGen, expectedOpenGen + 1L)) {
                        return
                    }
                    expectedOpenGen + 1L
                }
            }
            val hasPortalResolver = request.resolvePortalLink != null || request.resolvePortalLinkSuspend != null
            val resolvedReq = if (hasPortalResolver) {
                val materialized = try {
                    withContext(Dispatchers.IO) {
                        request.materializeAsync()
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
                if (released.get() || openGeneration.get() != gen) return
                if (materialized == null || materialized.url.isBlank()) {
                    emitOpenError(config.channelId, "Portal failed to provide stream URL.")
                    return
                }
                materialized.copy(resolvePortalLink = null, resolvePortalLinkSuspend = null)
            } else {
                request
            }
            if (released.get() || openGeneration.get() != gen) return

            slotCommandMutex.withLock {
                if (released.get() || openGeneration.get() != gen) return@withLock

                val initialVerifiedLocal = !hasPortalResolver && isVerifiedLocalFileForEngine(resolvedReq.url)
                if (!isAllowedPlaybackUrl(resolvedReq.url, isVerifiedLocalFile = initialVerifiedLocal)) {
                    emitOpenError(config.channelId, "Blocked playback URL scheme.")
                    return@withLock
                }
                val drmPlan = resolveDesktopDrmPlan(resolvedReq.drmConfig)
                if (drmPlan is DesktopDrmPlan.Unsupported) {
                    emitOpenError(config.channelId, "DRM not supported on Desktop (${drmPlan.reason}).", drmUnsupported = true)
                    return@withLock
                }
                val drmDemuxerLavfOpts = (drmPlan as? DesktopDrmPlan.ClearKey)?.demuxerLavfOptions.orEmpty()
                val smbFallbackUrl = extractSmbFallbackHeader(resolvedReq.headers)
                if (smbFallbackUrl != null && !isAllowedPlaybackUrl(smbFallbackUrl, isVerifiedLocalFile = false)) {
                    emitOpenError(config.channelId, "Blocked fallback playback URL scheme.")
                    return@withLock
                }
                val outboundHeaders = stripSmbFallbackHeader(resolvedReq.headers)
                val isSmbTarget = isPlexSmbUri(resolvedReq.url)
                val loadTargetUrl: String
                val verifyHost: String?
                val targetVerifiedLocal: Boolean
                val nextPendingSmbFallbackUrl: String?
                val nextSmbFallbackAttempted: Boolean
                val nextPendingSmbFallbackResumePosMs: Long?
                if (isSmbTarget && !resolvedReq.allowPrivateLan) {
                    emitOpenError(config.channelId, "Private LAN playback is disabled.")
                    return@withLock
                }
                if (isSmbTarget) {
                    val resolvedUnc = resolvePlexSmbToUnc(
                        plexSmbUrl = resolvedReq.url,
                        plexConfig = plexConfigProvider?.invoke(),
                        fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider?.invoke(),
                    )
                    if (resolvedUnc != null) {
                        loadTargetUrl = resolvedUnc
                        verifyHost = null
                        targetVerifiedLocal = true
                        nextPendingSmbFallbackUrl = smbFallbackUrl
                        nextSmbFallbackAttempted = false
                        nextPendingSmbFallbackResumePosMs = config.startPositionMs
                    } else if (smbFallbackUrl != null) {
                        val (rewritten, vh) = rewritePlexDirectForMpv(smbFallbackUrl)
                        loadTargetUrl = rewritten
                        verifyHost = vh
                        targetVerifiedLocal = false
                        nextPendingSmbFallbackUrl = null
                        nextSmbFallbackAttempted = true
                        nextPendingSmbFallbackResumePosMs = null
                    } else {
                        emitOpenError(config.channelId, "Plex SMB path could not be resolved to a valid Windows UNC path.")
                        return@withLock
                    }
                } else {
                    nextPendingSmbFallbackUrl = null
                    nextSmbFallbackAttempted = false
                    nextPendingSmbFallbackResumePosMs = null
                    val (rewritten, vh) = rewritePlexDirectForMpv(resolvedReq.url)
                    loadTargetUrl = rewritten
                    verifyHost = vh
                    targetVerifiedLocal = initialVerifiedLocal
                }

                if (!isAllowedPlaybackUrl(loadTargetUrl, isVerifiedLocalFile = targetVerifiedLocal)) {
                    emitOpenError(config.channelId, "Blocked resolved playback URL scheme.")
                    return@withLock
                }
                if (loadTargetUrl.startsWith("smb://", ignoreCase = true)) {
                    val smbAuthority = loadTargetUrl.substring(6).substringBefore('/').substringBefore('?').substringBefore('#')
                    val cleanSmbHost = extractSmbAuthorityHost(smbAuthority)
                    if (!resolvedReq.allowPrivateLan || cleanSmbHost == null || !isConfiguredLanSmbHost(cleanSmbHost) ||
                        !SmbRecordingStorage.isAllowedLanSmbHost(cleanSmbHost)) {
                        emitOpenError(config.channelId, "Blocked non-LAN SMB playback host.")
                        return@withLock
                    }
                }

                val isHttpTarget = loadTargetUrl.startsWith("http://", ignoreCase = true) ||
                    loadTargetUrl.startsWith("https://", ignoreCase = true)
                val scheme = SCHEME_PREFIX_RE.find(loadTargetUrl)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
                if (scheme in NATIVE_NETWORK_SCHEMES) {
                    val allowed = withContext(Dispatchers.IO) {
                        isAllowedNativeNetworkTarget(loadTargetUrl, resolvedReq.allowPrivateLan)
                    }
                    if (released.get() || openGeneration.get() != gen) return@withLock
                    if (!allowed) {
                        emitOpenError(config.channelId, "Blocked network playback target.")
                        return@withLock
                    }
                }
                if (isHttpTarget && !OriginBoundPlaybackProxy.isAllowedTargetUrl(
                        rawUrl = loadTargetUrl,
                        allowPrivateLan = resolvedReq.allowPrivateLan,
                    )
                ) {
                    emitOpenError(config.channelId, "Blocked HTTP playback target by origin/zone policy.")
                    return@withLock
                }

                // Fail closed on HTTPS if Desktop OS CA export/validation fails rather than disabling tls-verify.
                val caBundleFile: File? = if (loadTargetUrl.startsWith("https://", ignoreCase = true)) {
                    val exported = withContext(Dispatchers.IO) { runCatching { ensureCaBundleExported() } }
                    if (released.get() || openGeneration.get() != gen) return@withLock
                    if (exported.isFailure) {
                        emitOpenError(config.channelId, "TLS CA certificate bundle validation failed.")
                        return@withLock
                    }
                    exported.getOrNull()
                } else {
                    null
                }

                val widPrefFlow = nativeWidPreferredFlow(slotId)
                if (useCustomGlRender &&
                    widPrefFlow.value &&
                    !config.isMultiView &&
                    detectDesktopOs() == DesktopOs.WINDOWS &&
                    attachedNativeWid == 0L
                ) {
                    withTimeoutOrNull(120L) {
                        combine(attachedNativeWidFlow, widPrefFlow) { wid, pref -> wid != 0L || !pref }.first { it }
                    }
                    if (released.get() || openGeneration.get() != gen) return@withLock
                }

                val mpv = try {
                    withContext(Dispatchers.IO) { ensureInitialized(isMultiView = config.isMultiView) }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    // libmpv load (missing/quarantined/non-LGPL DLL), mpv_create/mpv_initialize or render-context
                    // init failures must surface as a slot error instead of escaping to the caller's dispatcher.
                    if (released.get() || openGeneration.get() != gen) return@withLock
                    emitOpenError(
                        config.channelId,
                        describeEngineInitFailure(t, LibMpvNative.lastLoadDiagnostic),
                        engineUnavailable = true,
                        // Only a library that cannot be loaded raises the persistent D-25 status; mpv_create,
                        // mpv_initialize or render-context failures of this instance stay a per-slot error.
                        engineLibraryUnavailable = isEngineLibraryLoadFailure(t),
                    )
                    return@withLock
                }
                if (released.get() || openGeneration.get() != gen || mpv == null) return@withLock

                unregisterAllProxySessions()
                val effectiveLoadUrl: String
                val effectiveMpvHeaders: Map<String, String>
                val verifyHostLavfOpt: String
                if (isHttpTarget) {
                    val proxy = getOrCreatePlaybackProxy()
                    val proxiedUrl = runCatching {
                        proxy.registerSession(
                            targetUrl = loadTargetUrl,
                            userAgent = resolvedReq.userAgent,
                            headers = outboundHeaders,
                            allowPrivateLan = resolvedReq.allowPrivateLan,
                            verifyHost = verifyHost,
                        )
                    }.getOrElse {
                        emitOpenError(config.channelId, "Blocked HTTP playback target.")
                        return@withLock
                    }
                    activeProxySessionUrl = proxiedUrl
                    effectiveLoadUrl = proxiedUrl
                    effectiveMpvHeaders = emptyMap()
                    verifyHostLavfOpt = ""
                } else {
                    effectiveLoadUrl = loadTargetUrl
                    effectiveMpvHeaders = emptyMap()
                    verifyHostLavfOpt = if (!verifyHost.isNullOrBlank()) {
                        "verifyhost=${LibMpvNative.stripCrlfAndControl(verifyHost)}"
                    } else {
                        ""
                    }
                }
                // Per-target FFmpeg protocol_whitelist (stream + demuxer level), merged with the ClearKey options, so
                // a manifest or redirect can never make FFmpeg open file:/concat:/subfile: or an unexpected transport.
                val protocolWhitelist = ffmpegProtocolWhitelist(effectiveLoadUrl, isVerifiedLocalFile = targetVerifiedLocal)
                val effectiveLavfOpts = joinLavfOptions(
                    verifyHostLavfOpt,
                    protocolWhitelistLavfOption(ffmpegStreamProtocolWhitelist(protocolWhitelist)),
                )
                val effectiveDemuxerLavfOpts = joinLavfOptions(
                    protocolWhitelistLavfOption(protocolWhitelist),
                    drmDemuxerLavfOpts,
                )

                val clampedGain = config.engineConfig.clampedAudioGainPercent
                val stateCommitted = synchronized(openGenerationLock) {
                    if (released.get() || openGeneration.get() != gen) {
                        false
                    } else {
                        lastObservedHttpError.set(null)
                        currentConfig = config.copy(aspectMode = latestAspectMode)
                        currentRequest = resolvedReq
                        currentMainIsVerifiedLocal = targetVerifiedLocal
                        pendingSmbFallbackUrl = nextPendingSmbFallbackUrl
                        smbFallbackAttemptedForGen = nextSmbFallbackAttempted
                        pendingSmbFallbackResumePosMs = nextPendingSmbFallbackResumePosMs

                        firstFrameSeenForGen = -1L
                        interruptVideoObservation()
                        videoOutputOwner = Any()
                        lastDrawnFrame = -1L
                        videoTrackGen = -1L
                        playingGen = -1L
                        nativeVideoW = 0
                        nativeVideoH = 0
                        displayVideoW = 0
                        displayVideoH = 0
                        cachedPositionMs = 0L
                        cachedDurationMs = 0L
                        rebufferCounter.set(0)
                        wasapiFallbackStep.set(0)
                        wasapiStepPending.set(false)
                        lastWasapiStepAtMs.set(WASAPI_STEP_TIME_UNSET)
                        wasPausedForCache = false
                        streamInterlaced = false
                        isPausedState = !config.playWhenReady
                        offscreenGl?.setImmediateReadbackMode(isPausedState)
                        audioGainPercent = clampedGain

                        val slotPrepGen = externalPrepGen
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
                                prepGen = slotPrepGen,
                                backupDnsAttempted = config.backupDnsAttempted,
                                audioGainPercent = clampedGain,
                                activeEngineBackend = BACKEND_NAME,
                            )
                        }
                        true
                    }
                }
                if (!stateCommitted) {
                    unregisterAllProxySessions()
                    return@withLock
                }
                dispatchListeners {
                    it.onPoolChanged()
                    it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.BUFFERING)
                    it.onPlaybackActivityChanged()
                }

                withContext(Dispatchers.IO) {
                    if (released.get() || openGeneration.get() != gen) return@withContext
                    synchronized(handleLifecycleLock) {
                        if (released.get() || openGeneration.get() != gen || mpvPtr != mpv) return@synchronized
                        val api = LibMpvNative.api
                        val safeUa = LibMpvNative.stripCrlfAndControl(resolvedReq.userAgent)
                        val formattedHeaders = StreamUrlResolver.formatMpvHttpHeaderFields(
                            effectiveMpvHeaders.entries.map { it.key to it.value },
                        )
                        val runtimeNetworkOpts = mapOf(
                            "user-agent" to safeUa,
                            "referrer" to "",
                            "http-header-fields" to formattedHeaders,
                            "stream-lavf-o" to effectiveLavfOpts,
                            "tls-verify" to "yes",
                            "tls-ca-file" to (caBundleFile?.absolutePath ?: ""),
                        )
                        for (key in RUNTIME_NETWORK_OPTION_KEYS) {
                            api.mpv_set_property_string(mpv, key, runtimeNetworkOpts[key] ?: "")
                        }
                        // Always replaced as a whole so ClearKey material never leaks into the next channel's demuxer
                        // and the previous target's protocol whitelist never carries over.
                        api.mpv_set_property_string(mpv, "demuxer-lavf-o", effectiveDemuxerLavfOpts)
                        applyDecoderModeLocked(mpv, config.videoDecoderOverride ?: config.engineConfig.videoDecoderMode)
                        applyEngineConfigLocked(mpv, config.engineConfig, config.isLive)
                        applyAspectModeLocked(mpv, latestAspectMode)
                        applyLoudnessModeLocked(mpv, config.loudnessMode)
                        applyAudioDelayLocked(mpv, config.engineConfig.audioSyncOffsetMs.toLong())
                        LibMpvNative.setDoubleProp(mpv, "sub-delay", globalCaptionOffsetMs / 1000.0)
                        LibMpvNative.setFlagProp(mpv, "pause", !config.playWhenReady)
                        syncEffectiveAudioMuteLocked(mpv)

                        val startPos = config.startPositionMs
                        if (startPos != null && startPos > 0L && !config.isLive) {
                            api.mpv_set_property_string(mpv, "start", String.format(Locale.US, "%.3f", startPos / 1000.0))
                        } else {
                            api.mpv_set_property_string(mpv, "start", "none")
                        }

                        loadedOpenGen = gen
                        config.mpvSubtitleSelection?.let { sid -> api.mpv_set_property_string(mpv, "sid", sid) }
                        LibMpvNative.command(mpv, "loadfile", effectiveLoadUrl, "replace")
                    }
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
                VideoDecoderMode.HARDWARE -> when (detectDesktopOs()) {
                    DesktopOs.WINDOWS -> if (initializedInWidMode) "d3d11va" else "d3d11va-copy"
                    DesktopOs.MACOS -> "videotoolbox-copy"
                    DesktopOs.LINUX -> "auto-copy"
                }
                VideoDecoderMode.SOFTWARE -> "no"
            }
            LibMpvNative.api.mpv_set_property_string(mpv, "hwdec", hw)
        }

        private fun effectiveAudioMatrixConfig(config: PlayerEngineConfig): DesktopAudioMatrixConfig {
            val ov = audioMatrixOverrides
            val activeStep = wasapiFallbackStep.get()
            if (activeStep <= 0) {
                return ov.copy(engineConfig = config)
            }
            val fallback = nextWasapiExclusiveFallbackStep(activeStep) ?: nextWasapiExclusiveFallbackStep(3)
            if (fallback == null) {
                return ov.copy(engineConfig = config)
            }
            val (channelsOverride, exclusive) = fallback
            return ov.copy(
                engineConfig = config,
                channelStepDownOrder = listOf(channelsOverride),
                exclusivePcm = exclusive,
                routingMode = if (!exclusive && ov.routingMode != DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE) {
                    DesktopWasapiRoutingMode.SHARED_AUTO
                } else {
                    ov.routingMode
                },
            )
        }

        private fun applyDesktopAudioOptionsLocked(mpv: Pointer, config: PlayerEngineConfig) {
            val api = LibMpvNative.api
            val matrix = effectiveAudioMatrixConfig(config)
            val audioOpts = buildDesktopAudioOptions(matrix)
            audioOpts.forEach { (key, value) ->
                if (key == "af") return@forEach // composed in applyAudioFiltersLocked
                val effectiveVal = if (currentConfig.isMultiView && key == "audio-exclusive") "no" else value
                api.mpv_set_property_string(mpv, key, effectiveVal)
            }
            applyAudioFiltersLocked(mpv, loudnessMode)
        }

        private fun applyAudioFiltersLocked(mpv: Pointer, mode: BroadcastLoudnessMode) {
            loudnessMode = mode
            val af = buildDesktopAudioFilterChain(
                loudnessMode = mode,
                opticalAc3Encode = audioMatrixOverrides.opticalAc3Encode ||
                    audioMatrixOverrides.routingMode == DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE,
            )
            LibMpvNative.api.mpv_set_property_string(mpv, "af", af)
        }

        private fun applyPictureSettingsLocked(mpv: Pointer, settings: DesktopPictureSettings) {
            val norm = settings.normalized()
            pictureSettings = norm
            LibMpvNative.setIntProp(mpv, "contrast", norm.contrast.toLong())
            LibMpvNative.setIntProp(mpv, "brightness", norm.brightness.toLong())
            LibMpvNative.setIntProp(mpv, "saturation", norm.saturation.toLong())
            LibMpvNative.setIntProp(mpv, "gamma", norm.gamma.toLong())
            LibMpvNative.setDoubleProp(mpv, "sharpen", norm.sharpen.toDouble())
        }

        private fun applyVideoFilterAndHdrLocked(mpv: Pointer, config: PlayerEngineConfig) {
            val api = LibMpvNative.api
            val useD3d11Api = initializedInWidMode && detectDesktopOs() == DesktopOs.WINDOWS
            val deinterlaceActive = shouldDeinterlace(enhancementConfig.deinterlaceMode, streamInterlaced)
            val videoOpts = buildDesktopVideoHdrOptions(
                config = config,
                enhancement = enhancementConfig,
                useD3d11Api = useD3d11Api,
                streamInterlaced = deinterlaceActive,
            )
            videoOpts.forEach { (key, value) ->
                api.mpv_set_property_string(mpv, key, value)
            }
            if (useD3d11Api) {
                enhancementConfig.d3d11Adapter?.trim()?.takeIf { it.isNotEmpty() }?.let { adapter ->
                    api.mpv_set_property_string(mpv, "d3d11-adapter", adapter)
                }
            }
            api.mpv_set_property_string(mpv, "sub-visibility", "yes")
            api.mpv_set_property_string(mpv, "sub-ass-override", if (config.useLibassForAss) "no" else "strip")
            val currentSlotState = slots.value[slotId]
            val isHdr = currentSlotState != null && WindowsDisplayHdrController.isHdrPlaybackActive(
                currentSlotState.hdrFormat,
                currentSlotState.dolbyVisionProfile,
            )
            val bt2408 = WindowsDisplayHdrController.computeBt2408WhiteLevelMetadata(
                isHdr = isHdr,
                pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent,
            )
            hdrWhiteLevelFlows.getOrPut(slotId) { MutableStateFlow(Bt2408WhiteLevelMetadata.SDR_DEFAULT) }.value = bt2408
            api.mpv_set_property_string(mpv, "sub-color", bt2408.mpvSubColorArg)
        }

        private fun applyEngineConfigLocked(mpv: Pointer, config: PlayerEngineConfig, isLive: Boolean) {
            val api = LibMpvNative.api
            val cacheOpts = buildDesktopCacheOptions(
                cacheRootDir = slotDiskCacheDir(),
                config = config,
                isLive = isLive,
                bypassVodDiskCache = currentConfig.bypassVodDiskCache,
            )
            if (cacheOpts["cache-on-disk"] == "yes") {
                slotDiskCacheDir().mkdirs()
            }
            cacheOpts.forEach { (key, value) ->
                api.mpv_set_property_string(mpv, key, value)
            }

            if (detectDesktopOs() == DesktopOs.WINDOWS) {
                applyDesktopAudioOptionsLocked(mpv, config)
            } else {
                PLEX_STABILITY_OPTIONS.forEach { (key, value) ->
                    api.mpv_set_property_string(mpv, key, value)
                }
                val channels = if (config.stereoDownmix) "stereo" else "7.1,5.1,stereo"
                api.mpv_set_property_string(mpv, "audio-channels", channels)
                applyAudioFiltersLocked(mpv, loudnessMode)
            }

            applyVideoFilterAndHdrLocked(mpv, config)
            applyPictureSettingsLocked(mpv, enhancementConfig.pictureSettings)
        }

        private fun applyLoudnessModeLocked(mpv: Pointer, mode: BroadcastLoudnessMode) {
            applyAudioFiltersLocked(mpv, mode)
        }

        private fun applyAudioDelayLocked(mpv: Pointer, delayMs: Long) {
            LibMpvNative.setDoubleProp(mpv, "audio-delay", delayMs / 1000.0)
        }

        fun isEffectivelyAudible(): Boolean = isAudibleSlot(
            userMuted = userMuted,
            userVolume = userVolume,
            isMultiView = currentConfig.isMultiView,
            slotId = slotId,
            focusedAudioSlotId = focusedAudioSlotId,
        )

        private fun syncEffectiveAudioMuteLocked(mpv: Pointer) {
            val effectiveMute = !isEffectivelyAudible()
            LibMpvNative.setFlagProp(mpv, "mute", effectiveMute)
            val effectiveVolume = (userVolume.coerceIn(0f, 1.5f) * audioGainPercent.toDouble())
                .coerceIn(0.0, PlaybackConstants.MAX_AUDIO_GAIN_PERCENT.toDouble())
            LibMpvNative.setDoubleProp(mpv, "volume", effectiveVolume)
        }

        fun updateViewportSize(w: Int, h: Int) {
            if (w > 0 && h > 0) {
                viewportW = w
                viewportH = h
            }
        }

        fun setVideoRenderPaused(paused: Boolean) {
            if (renderPaused != paused) interruptVideoObservation()
            renderPaused = paused
        }

        fun setUserMuted(muted: Boolean) {
            userMuted = muted
            syncEffectiveAudioMute()
        }

        fun syncEffectiveAudioMute() {
            withLiveMpv { mpv -> syncEffectiveAudioMuteLocked(mpv) }
        }

        private inline fun withLiveMpv(
            expectedGen: Long? = null,
            crossinline block: (Pointer) -> Unit,
        ) {
            if (released.get()) return
            commandDispatcher.enqueue {
                if (released.get()) return@enqueue
                if (expectedGen != null && openGeneration.get() != expectedGen) return@enqueue
                synchronized(handleLifecycleLock) {
                    val mpv = mpvPtr ?: return@synchronized
                    if (released.get()) return@synchronized
                    if (expectedGen != null && openGeneration.get() != expectedGen) return@synchronized
                    block(mpv)
                }
            }
        }

        fun applySubDelayMs(offsetMs: Long) {
            withLiveMpv { mpv -> LibMpvNative.setDoubleProp(mpv, "sub-delay", offsetMs / 1000.0) }
        }

        fun applyPictureSettings(settings: DesktopPictureSettings) {
            val norm = settings.normalized()
            pictureSettings = norm
            withLiveMpv { mpv ->
                applyPictureSettingsLocked(mpv, norm)
                if (isPausedState) {
                    triggerPausedFrameDrain()
                }
            }
        }

        fun reapplyAudioMatrix() {
            wasapiFallbackStep.set(0)
            wasapiStepPending.set(false)
            lastWasapiStepAtMs.set(WASAPI_STEP_TIME_UNSET)
            withLiveMpv { mpv ->
                if (detectDesktopOs() == DesktopOs.WINDOWS) {
                    applyDesktopAudioOptionsLocked(mpv, currentConfig.engineConfig)
                } else {
                    applyAudioFiltersLocked(mpv, loudnessMode)
                }
                LibMpvNative.commandAsync(mpv, 0L, "ao-reload")
            }
        }

        private fun applyAspectModeLocked(mpv: Pointer, mode: VideoAspectMode) {
            val opts = resolveEffectiveAspectMpvOptions(
                initializedInWidMode = initializedInWidMode,
                aspectMode = mode,
            )
            val api = LibMpvNative.api
            api.mpv_set_property_string(mpv, "keepaspect", opts.keepAspect)
            api.mpv_set_property_string(mpv, "video-aspect-override", opts.videoAspectOverride)
            LibMpvNative.setDoubleProp(mpv, "panscan", opts.panscan)
        }

        fun setAspectMode(aspectMode: VideoAspectMode) {
            latestAspectMode = aspectMode
            currentConfig = currentConfig.copy(aspectMode = aspectMode)
            withLiveMpv { mpv -> applyAspectModeLocked(mpv, aspectMode) }
        }

        fun applyEngineConfig(config: PlayerEngineConfig, aspectMode: VideoAspectMode = currentConfig.aspectMode) {
            latestAspectMode = aspectMode
            currentConfig = currentConfig.copy(engineConfig = config, aspectMode = aspectMode)
            val clampedGain = config.clampedAudioGainPercent
            audioGainPercent = clampedGain
            updateSlotState(slotId) { st ->
                st.copy(
                    audioGainPercent = clampedGain,
                    activeEngineBackend = BACKEND_NAME,
                )
            }
            withLiveMpv { mpv ->
                applyEngineConfigLocked(mpv, config, currentConfig.isLive)
                applyAspectModeLocked(mpv, aspectMode)
                applyDecoderModeLocked(mpv, decoderOverride ?: config.videoDecoderMode)
                applyLoudnessModeLocked(mpv, config.broadcastLoudnessMode)
                applyAudioDelayLocked(mpv, config.audioSyncOffsetMs.toLong())
                syncEffectiveAudioMuteLocked(mpv)
            }
        }

        override fun play() {
            val gen = openGeneration.get()
            withLiveMpv(expectedGen = gen) { mpv -> LibMpvNative.setFlagProp(mpv, "pause", false) }
        }

        override fun pause() {
            interruptVideoObservation()
            val gen = openGeneration.get()
            withLiveMpv(expectedGen = gen) { mpv -> LibMpvNative.setFlagProp(mpv, "pause", true) }
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }

        override fun seekTo(positionMs: Long) {
            interruptVideoObservation()
            val gen = openGeneration.get()
            val secs = String.format(Locale.US, "%.3f", positionMs.coerceAtLeast(0L) / 1000.0)
            withLiveMpv(expectedGen = gen) { mpv ->
                LibMpvNative.command(mpv, "seek", secs, "absolute")
                if (isPausedState) {
                    triggerPausedFrameDrain()
                }
            }
        }

        fun stepFrame(forward: Boolean = true) {
            val gen = openGeneration.get()
            val cmd = if (forward) "frame-step" else "frame-back-step"
            withLiveMpv(expectedGen = gen) { mpv ->
                LibMpvNative.command(mpv, cmd)
                triggerPausedFrameDrain()
            }
        }

        override fun stop() {
            val stopGen: Long
            synchronized(openGenerationLock) {
                stopGen = openGeneration.incrementAndGet()
                externalPrepGen = stopGen
                loadedOpenGen = 0L
                currentRequest = null
                pendingSmbFallbackUrl = null
                pendingSmbFallbackResumePosMs = null
                smbFallbackAttemptedForGen = false
                cachedPositionMs = 0L
                cachedDurationMs = 0L
                cachedBufferSec = 0.0
                nativeVideoW = 0
                nativeVideoH = 0
                displayVideoW = 0
                displayVideoH = 0
                firstFrameSeenForGen = -1L
                wasPausedForCache = false
                forceRedrawPending = false
                renderSignal.set(false)
                wasapiFallbackStep.set(0)
                wasapiStepPending.set(false)
                lastWasapiStepAtMs.set(WASAPI_STEP_TIME_UNSET)
                lastObservedHttpError.set(null)
            }
            unregisterAllProxySessions()
            clearPublishedFrames(removeFlow = false)
            withLiveMpv(expectedGen = stopGen) { mpv -> LibMpvNative.command(mpv, "stop") }
            displayHdrController.onSlotStoppedOrReleased(slotId)
            hdrWhiteLevelFlows[slotId]?.value = Bt2408WhiteLevelMetadata.SDR_DEFAULT
            synchronized(openGenerationLock) {
                if (openGeneration.get() == stopGen) {
                    updateSlotState(slotId) { st ->
                        st.copy(
                            status = SlotPlaybackStatus.IDLE,
                            playWhenReady = false,
                            isPlaying = false,
                            isBuffering = false,
                            hasMediaItem = false,
                            hdrFormat = "SDR",
                            dolbyVisionProfile = 0,
                            audioObjectFormat = "",
                            isImaxEnhanced = false,
                            cues = emptyList(),
                        )
                    }
                }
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
            val gen = openGeneration.get()
            val clamped = speed.coerceIn(0.25f, 4.0f)
            currentSpeed = clamped
            withLiveMpv(expectedGen = gen) { mpv -> LibMpvNative.setDoubleProp(mpv, "speed", clamped.toDouble()) }
        }

        override fun setAudioDelayMs(delayMs: Long) {
            withLiveMpv { mpv -> applyAudioDelayLocked(mpv, delayMs) }
        }

        override fun setLoudnessMode(mode: BroadcastLoudnessMode) {
            withLiveMpv { mpv -> applyLoudnessModeLocked(mpv, mode) }
        }

        override fun setAudioGainPercent(percent: Int) {
            val clamped = PlaybackConstants.clampAudioGainPercent(percent)
            audioGainPercent = clamped
            updateSlotState(slotId) { st ->
                st.copy(
                    audioGainPercent = clamped,
                    activeEngineBackend = BACKEND_NAME,
                )
            }
            syncEffectiveAudioMute()
        }

        override fun selectTrack(type: TrackType, trackId: String?) {
            val gen = openGeneration.get()
            val prop = when (type) {
                TrackType.AUDIO -> "aid"
                TrackType.TEXT -> "sid"
                TrackType.VIDEO -> "vid"
            }
            val value = trackId?.takeIf { it.isNotBlank() } ?: "no"
            withLiveMpv(expectedGen = gen) { mpv ->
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

        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = synchronized(handleLifecycleLock) {
            if (released.get()) return@synchronized StreamDiagnosticsSnapshot.EMPTY
            val mpv = mpvPtr ?: return@synchronized StreamDiagnosticsSnapshot.EMPTY
            val w = LibMpvNative.getIntProp(mpv, "width")?.toInt() ?: nativeVideoW
            val h = LibMpvNative.getIntProp(mpv, "height")?.toInt() ?: nativeVideoH
            val fps = (LibMpvNative.getDoubleProp(mpv, "estimated-vf-fps")
                ?: LibMpvNative.getDoubleProp(mpv, "container-fps")
                ?: 0.0).toFloat()
            val aspect = LibMpvNative.getDoubleProp(mpv, "video-params/aspect")?.toFloat()
                ?.takeIf { it > 0.1f }
                ?: if (w > 0 && h > 0) w.toFloat() / h.toFloat() else (16f / 9f)
            val vCodec = LibMpvNative.getStringProp(mpv, "video-codec").orEmpty()
            val vBitrateBps = LibMpvNative.getDoubleProp(mpv, "video-bitrate") ?: 0.0
            val aCodec = LibMpvNative.getStringProp(mpv, "audio-codec-name").orEmpty()
            val aCh = LibMpvNative.getIntProp(mpv, "audio-params/channel-count")?.toInt() ?: 0
            val aRate = LibMpvNative.getIntProp(mpv, "audio-params/samplerate")?.toInt() ?: 0
            val bufMs = ((LibMpvNative.getDoubleProp(mpv, "demuxer-cache-duration") ?: 0.0) * 1000.0).toLong()
            val drops = (LibMpvNative.getIntProp(mpv, "frame-drop-count") ?: 0L).toInt()
            val hwCur = LibMpvNative.getStringProp(mpv, "hwdec-current").orEmpty()
            val aoFmt = LibMpvNative.getStringProp(mpv, "audio-out-params/format").orEmpty().lowercase(Locale.ROOT)
            val baseDecLabel = if (hwCur.isNotBlank() && hwCur != "no") {
                "HW ($hwCur / ${activeRenderMode.name})"
            } else {
                "SW (${activeRenderMode.name})"
            }
            val currentAo = LibMpvNative.getStringProp(mpv, "current-ao")
            val audioOutput = if (ownsOutput(playingGen) && !currentAo.isNullOrBlank() && currentAo != "null") {
                AudioOutput.mpv(
                    aoFmt,
                    LibMpvNative.getIntProp(mpv, "audio-out-params/channel-count")?.toInt(),
                    LibMpvNative.getIntProp(mpv, "audio-out-params/samplerate")?.toInt(),
                )
            } else null
            val classified = readClassifiedStreamFormatsLocked(mpv, aspect)
            val slotState = slots.value[slotId]
            val effectiveHdr = classified.hdrFormat.takeIf { it != "SDR" } ?: (slotState?.hdrFormat ?: "SDR")
            val effectiveDv = classified.dolbyVisionProfile.takeIf { it > 0 } ?: (slotState?.dolbyVisionProfile ?: 0)
            val effectiveObjAudio = classified.audioObjectFormat.ifBlank { slotState?.audioObjectFormat.orEmpty() }
            val effectiveImax = classified.isImaxEnhanced || (slotState?.isImaxEnhanced == true)
            StreamDiagnosticsSnapshot(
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
                decoderMode = baseDecLabel,
                audioOutput = audioOutput,
                isLive = currentConfig.isLive,
                playbackSpeed = currentSpeed,
                hdrFormat = effectiveHdr,
                rebufferCount = rebufferCounter.get(),
                hdr10PlusPresent = classified.hdr10PlusPresent,
                dolbyVisionProfile = effectiveDv,
                audioObjectFormat = effectiveObjAudio,
                isImaxEnhanced = effectiveImax,
            )
        }

        private fun quiesceRenderContextLocked() {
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
                        gl.sharedContextHandle?.let(::releaseSharedGlContextRefLocked)
                        holdsGlShareRef = false
                    }
                    gl.close()
                }
                updateCallback = null
                getProcCallback = null
            }
        }

        /**
         * Tears down the active `mpv` instance (render context -> event thread -> `mpv_terminate_destroy`)
         * while keeping the slot's executor alive when switching surface backend modes (`wid` <-> FBO).
         * Caller must hold [initLock].
         */
        private fun teardownMpvInstanceLocked() {
            val ptr: Pointer?
            val stopFlag: AtomicBoolean?
            val evThread: Thread?
            synchronized(handleLifecycleLock) {
                ptr = mpvPtr
                stopFlag = instanceStopFlag
                evThread = eventThread
            }
            if (ptr == null) return
            renderSignal.set(false)
            forceRedrawPending = false

            var renderQuiesced = false
            var pendingRenderLatch: CountDownLatch? = null
            var pendingHandoff: RenderTeardownHandoff? = null
            if (Thread.currentThread().id == renderThreadId) {
                quiesceRenderContextLocked()
                renderQuiesced = true
            } else if (!renderThreadExecutor.isShutdown) {
                val latch = CountDownLatch(1)
                val handoff = RenderTeardownHandoff(ptr)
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
                        }
                    }
                    true
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    pendingRenderTeardowns.decrementAndGet()
                    false
                }
                if (submitted) {
                    renderQuiesced = try {
                        latch.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        false
                    }
                    if (!renderQuiesced) {
                        pendingRenderLatch = latch
                        pendingHandoff = handoff
                    }
                } else {
                    if (renderCtxPtr != null || offscreenGl != null) {
                        quiesceRenderContextLocked()
                    } else {
                        synchronized(renderCtxLock) {
                            clearRasterPool()
                            updateCallback = null
                            getProcCallback = null
                        }
                    }
                    renderQuiesced = true
                }
            } else {
                // Executor already shut down: free render context & GL surface cleanly so mpv_terminate_destroy still runs.
                if (renderCtxPtr != null || offscreenGl != null) {
                    quiesceRenderContextLocked()
                } else {
                    synchronized(renderCtxLock) {
                        clearRasterPool()
                        updateCallback = null
                        getProcCallback = null
                    }
                }
                renderQuiesced = true
            }

            synchronized(handleLifecycleLock) {
                stopFlag?.set(true)
                instanceStopFlag = null
                mpvPtr = null
                initializedInWidMode = false
                eventThread = null
            }

            runCatching { LibMpvNative.api.mpv_wakeup(ptr) }
            val needEvReaper = if (evThread != null && Thread.currentThread() !== evThread) {
                runCatching { evThread.join(5_000L) }
                evThread.isAlive
            } else {
                false
            }

            if (!needEvReaper && renderQuiesced) {
                runCatching { LibMpvNative.api.mpv_terminate_destroy(ptr) }
            } else if (pendingHandoff != null || renderQuiesced) {
                val handoff = pendingHandoff
                val latch = pendingRenderLatch
                Thread(
                    {
                        if (evThread != null && Thread.currentThread() !== evThread) {
                            var interrupted = false
                            while (evThread.isAlive) {
                                try {
                                    evThread.join()
                                } catch (_: InterruptedException) {
                                    interrupted = true
                                }
                            }
                            if (interrupted) {
                                Thread.currentThread().interrupt()
                            }
                        }
                        if (renderQuiesced || handoff == null || latch == null) {
                            if (renderQuiesced) {
                                runCatching { LibMpvNative.api.mpv_terminate_destroy(ptr) }
                            }
                            return@Thread
                        }
                        val quiesced = try {
                            latch.await(30, TimeUnit.SECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            false
                        }
                        // Destroy here only if render already freed its context; otherwise defer to render completion.
                        val canDestroyHere = quiesced || !handoff.state.compareAndSet(0, 2)
                        if (canDestroyHere) {
                            runCatching { LibMpvNative.api.mpv_terminate_destroy(ptr) }
                        }
                    },
                    "dialbird-mpv-reaper-$slotId",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        }

        fun releaseInternal() {
            synchronized(initLock) {
                if (!released.compareAndSet(false, true)) return
                synchronized(openGenerationLock) {
                    externalPrepGen = openGeneration.incrementAndGet()
                    currentRequest = null
                }
                commandDispatcher.close()
                renderPaused = true
                renderSignal.set(false)
                forceRedrawPending = false
                unregisterAllProxySessions()

                // 1. Fence/quiesce render context, wake/join event loop, and destroy mpv handle in strict order.
                teardownMpvInstanceLocked()
                clearPublishedFrames(removeFlow = true)

                // 2. Shut down the slot render thread executor without purging pending quiesce/destroy handoffs.
                renderThreadExecutor.shutdown()
                val renderTerminated = runCatching {
                    renderThreadExecutor.awaitTermination(1, TimeUnit.SECONDS)
                }.getOrDefault(false)
                if (!renderTerminated && pendingRenderTeardowns.get() == 0) {
                    renderThreadExecutor.shutdownNow()
                }

                // 3. Clean up any disk-backed demuxer cache files for this slot.
                runCatching { slotDiskCacheDir().deleteRecursively() }
            }
        }
    }

    /**
     * Ordered per-slot FIFO command queue backed by an unbounded [Channel] drained by a single
     * sequential worker coroutine, eliminating out-of-order races between back-to-back commands.
     */
    internal class SlotCommandDispatcher(
        scope: CoroutineScope,
        private val mutex: Mutex = Mutex(),
        private val isClosed: () -> Boolean = { false },
    ) {
        private val channel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        private val closed = AtomicBoolean(false)
        private val workerJob = scope.launch {
            for (task in channel) {
                if (closed.get() || isClosed()) continue
                runSuspendCatching {
                    mutex.withLock {
                        if (!closed.get() && !isClosed()) task()
                    }
                }.onFailure { error ->
                    java.util.logging.Logger.getLogger("DialbirdPlayer").warning("Slot command failed (" + error.javaClass.simpleName + ")")
                }
            }
        }.also { job ->
            job.invokeOnCompletion {
                closed.set(true)
                channel.cancel()
            }
        }

        fun enqueue(block: suspend () -> Unit): Boolean {
            if (closed.get() || isClosed()) return false
            return channel.trySend(block).isSuccess
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            channel.close()
            workerJob.cancel()
        }
    }

    companion object {
        const val BACKEND_NAME = "libmpv"

        /**
         * `MPV_RENDER_PARAM_FLIP_Y` for the offscreen FBO + `glReadPixels` readback path (Win32 WGL, Linux EGL,
         * macOS CGL via [GlFboPboPipeline]). mpv's unflipped output puts the top video row at FBO row 0, and
         * `glReadPixels(0, 0, w, h)` returns rows from y = 0 upward, so 0 yields the top-down BGRA rows Skia's
         * raster expects. 1 is only right for drawing straight to a default (window) framebuffer; on this path it
         * produced upside-down video. The `sw` fallback writes top-down rows itself and takes no flip parameter.
         */
        internal const val FBO_READBACK_FLIP_Y = 0

        /** mpv's effective-mute rule: a multi-view tile is only heard while it owns the focused audio slot. */
        internal fun isAudibleSlot(
            userMuted: Boolean,
            userVolume: Float,
            isMultiView: Boolean,
            slotId: Int,
            focusedAudioSlotId: Int,
        ): Boolean = !(userMuted || userVolume <= 0.001f || (isMultiView && slotId != focusedAudioSlotId))
        const val PLEX_SMB_FALLBACK_URL_HEADER = "X-Dialbird-Smb-Fallback-Url"
        const val WASAPI_AUDIO_CATEGORY = "AudioCategory_Media"
        const val WASAPI_AUDIO_CATEGORY_ID = 11
        const val DEFAULT_WASAPI_AUDIO_BUFFER_SEC = 0.05
        const val MIN_WASAPI_AUDIO_BUFFER_SEC = 0.05
        const val MAX_WASAPI_AUDIO_BUFFER_SEC = 0.50
        const val AUDIO_HOTPLUG_POLL_INTERVAL_MS = 1500L
        private const val WASAPI_STEP_DEBOUNCE_MS = 250L
        private const val WASAPI_STEP_TIME_UNSET = Long.MIN_VALUE
        val DEFAULT_CHANNEL_STEP_DOWN: List<String> = listOf("7.1", "5.1", "stereo")

        private const val PLEX_SMB_SCHEME = "plexsmb"
        private val SMB_FORBIDDEN_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
        private val DRIVE_LETTER_PREFIX = Regex("""^[A-Za-z]:.*""")
        private val SCHEME_PREFIX_RE = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
        private val WINDOWS_LOCAL_PATH_RE = Regex("""^[A-Za-z]:[\\/].*""")
        private val DV_CODEC_RE = Regex("""(?:dvhe|dvh1|dvav|dva1|dav1)(?:\.(\d{2})(?:\.\d{2})?)?""")

        private val RUNTIME_NETWORK_OPTION_KEYS = listOf(
            "user-agent",
            "referrer",
            "http-header-fields",
            "stream-lavf-o",
            "tls-verify",
            "tls-ca-file",
        )

        internal val OBSERVED_MPV_PROPERTIES: List<Pair<String, Int>> = listOf(
            "pause" to LibMpvNative.MPV_FORMAT_FLAG,
            "core-idle" to LibMpvNative.MPV_FORMAT_FLAG,
            "paused-for-cache" to LibMpvNative.MPV_FORMAT_FLAG,
            "duration" to LibMpvNative.MPV_FORMAT_DOUBLE,
            "time-pos" to LibMpvNative.MPV_FORMAT_DOUBLE,
            "demuxer-cache-duration" to LibMpvNative.MPV_FORMAT_DOUBLE,
            "seekable" to LibMpvNative.MPV_FORMAT_FLAG,
            "width" to LibMpvNative.MPV_FORMAT_INT64,
            "height" to LibMpvNative.MPV_FORMAT_INT64,
            "estimated-vf-fps" to LibMpvNative.MPV_FORMAT_DOUBLE,
            "sub-text" to LibMpvNative.MPV_FORMAT_STRING,
            "track-list/count" to LibMpvNative.MPV_FORMAT_INT64,
            "video-params/colormatrix" to LibMpvNative.MPV_FORMAT_STRING,
            "video-params/primaries" to LibMpvNative.MPV_FORMAT_STRING,
            "video-params/gamma" to LibMpvNative.MPV_FORMAT_STRING,
            "audio-codec-name" to LibMpvNative.MPV_FORMAT_STRING,
            "audio-params/channel-count" to LibMpvNative.MPV_FORMAT_INT64,
            "video-frame-info/interlaced" to LibMpvNative.MPV_FORMAT_FLAG,
            "audio-device-list" to LibMpvNative.MPV_FORMAT_STRING,
            "video-params/dolby-vision-profile" to LibMpvNative.MPV_FORMAT_INT64,
            "video-params/scene-max-r" to LibMpvNative.MPV_FORMAT_DOUBLE,
            "video-params/scene-max-g" to LibMpvNative.MPV_FORMAT_DOUBLE,
            "video-params/scene-max-b" to LibMpvNative.MPV_FORMAT_DOUBLE,
            "video-codec" to LibMpvNative.MPV_FORMAT_STRING,
            // D-29: display size / aspect can change mid-stream (DVB 4:3 <-> 16:9 SAR switch) without the storage
            // width/height changing; observing them resizes the offscreen surface to the new display aspect.
            "dwidth" to LibMpvNative.MPV_FORMAT_INT64,
            "dheight" to LibMpvNative.MPV_FORMAT_INT64,
            "video-params/aspect" to LibMpvNative.MPV_FORMAT_DOUBLE,
        )

        internal val VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES: Set<String> = setOf(
            "width",
            "height",
            "dwidth",
            "dheight",
            "video-params/aspect",
            "estimated-vf-fps",
            "video-params/colormatrix",
            "video-params/primaries",
            "video-params/gamma",
            "video-params/dolby-vision-profile",
            "video-params/scene-max-r",
            "video-params/scene-max-g",
            "video-params/scene-max-b",
            "video-codec",
            "audio-codec-name",
            "audio-params/channel-count",
        )

        val ALLOWED_REMOTE_PLAYBACK_SCHEMES: Set<String> = setOf(
            "http",
            "https",
            "smb",
            "plexsmb",
            "udp",
            "rtp",
            "rtsp",
            "rtsps",
            "rtmp",
            "rtmps",
            "srt",
        )

        private val NATIVE_NETWORK_SCHEMES = ALLOWED_REMOTE_PLAYBACK_SCHEMES - setOf("http", "https", "smb", "plexsmb")
        private val MULTICAST_CAPABLE_SCHEMES = setOf("udp", "rtp")
        private val HEX_128_BIT_KEY_RE = Regex("^[0-9a-fA-F]{32}$")

        /**
         * SSRF gate for non-HTTP network targets handed directly to libmpv/FFmpeg (`udp`, `rtp`, `rtsp`,
         * `rtmp`, `srt`, ...), mirroring Android `MpvStreamSecurity`:
         * - userinfo (`rtsp://user:pass@cam.lan/`, VLC-style `udp://@239.1.1.1:1234`) is stripped before
         *   validating the host instead of rejecting the URL;
         * - `udp`/`rtp` literal multicast groups (IPv4 224.0.0.0/4, IPv6 ff00::/8) skip the unicast host/DNS
         *   checks (multicast is blocked for HTTP by design, but is the transport of ISP IPTV) when they are
         *   routed groups; local-network scopes (see [classifyMulticastScope]) are treated like private LAN and
         *   need `allowPrivateLan`, and node/interface-local scopes are always rejected (like loopback);
         * - every other host must pass the HTTP host policy and DNS-zone policy (`allowPrivateLan` aware).
         */
        internal fun isAllowedNativeNetworkTarget(
            rawUrl: String,
            allowPrivateLan: Boolean,
            dns: Dns = OriginBoundPlaybackProxy.guardedDns,
        ): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' || it == '\\' }) return false
            val schemeSep = trimmed.indexOf("://")
            if (schemeSep <= 0) return false
            val scheme = trimmed.substring(0, schemeSep).lowercase(Locale.ROOT)
            if (scheme !in NATIVE_NETWORK_SCHEMES) return false
            val afterScheme = trimmed.substring(schemeSep + 3)
            val authority = runCatching { URI(trimmed).rawAuthority }.getOrNull()
                ?: afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            val hostPort = authority.substringAfterLast('@')
            val host: String
            val portText: String
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close <= 1) return false
                host = hostPort.substring(1, close)
                val rest = hostPort.substring(close + 1)
                if (rest.isNotEmpty() && !rest.startsWith(":")) return false
                portText = rest.removePrefix(":")
            } else {
                if (hostPort.count { it == ':' } > 1) return false
                host = hostPort.substringBefore(':')
                portText = hostPort.substringAfter(':', "")
            }
            if (host.isBlank()) return false
            if (portText.isNotEmpty() && (portText.length > 5 || !portText.all { it in '0'..'9' } || portText.toInt() !in 1..65535)) {
                return false
            }
            if (scheme in MULTICAST_CAPABLE_SCHEMES) {
                val literal = DialbirdIpUtils.parseIpLiteralBytes(host)
                    ?.let { bytes -> runCatching { InetAddress.getByAddress(bytes) }.getOrNull() }
                if (literal?.isMulticastAddress == true) {
                    return DialbirdIpUtils.isMulticastScopeAllowed(classifyMulticastScope(literal.address), allowPrivateLan)
                }
            }
            val bracketedHost = if (':' in host) "[$host]" else host
            val portSuffix = if (portText.isNotEmpty()) ":$portText" else ""
            val endpoint = "http://$bracketedHost$portSuffix/".toParsedHttpUrlOrNull() ?: return false
            if (!OriginBoundPlaybackProxy.isAllowedTargetUrl(endpoint.toString(), allowPrivateLan, allowLoopback = false)) {
                return false
            }
            return OriginBoundPlaybackProxy.isDnsZoneAllowed(endpoint, allowPrivateLan, dns)
        }

        /** Shared with Android `MpvStreamSecurity` (see [DialbirdIpUtils.classifyMulticastScope]). */
        internal fun classifyMulticastScope(address: ByteArray): MulticastScope =
            DialbirdIpUtils.classifyMulticastScope(address)

        /** Desktop (libmpv/FFmpeg) handling decided for a request's [DrmPlaybackConfig]. */
        internal sealed class DesktopDrmPlan {
            /** No DRM: play normally. */
            data object None : DesktopDrmPlan()

            /** Static ClearKey (CENC) keys passed to FFmpeg's MP4/DASH demuxers via `demuxer-lavf-o`. */
            class ClearKey(val demuxerLavfOptions: String) : DesktopDrmPlan() {
                override fun toString(): String = "ClearKey([redacted])"
            }

            /** Widevine, license-server ClearKey or malformed key material: cannot be played on Desktop. */
            data class Unsupported(val reason: String) : DesktopDrmPlan()
        }

        /**
         * Maps a resolved [DrmPlaybackConfig] onto what libmpv can do on Desktop. Only static ClearKey
         * `kid:key` pairs are playable (FFmpeg CENC decryption); Widevine and license-server ClearKey need a
         * CDM/license exchange that libmpv does not have, so they are reported as unsupported instead of
         * failing later with a generic decode error.
         */
        internal fun resolveDesktopDrmPlan(drm: DrmPlaybackConfig?): DesktopDrmPlan {
            if (drm == null || drm.scheme == DrmScheme.NONE) return DesktopDrmPlan.None
            return when (drm.scheme) {
                DrmScheme.NONE -> DesktopDrmPlan.None
                DrmScheme.WIDEVINE -> DesktopDrmPlan.Unsupported("Widevine")
                DrmScheme.CLEARKEY -> {
                    if (drm.clearKeyPairs.isEmpty()) {
                        DesktopDrmPlan.Unsupported("ClearKey license server")
                    } else {
                        val keys = drm.clearKeyPairs.entries.map { (kid, key) ->
                            normalizeClearKeyHex(kid) to normalizeClearKeyHex(key)
                        }
                        if (keys.any { it.first == null || it.second == null }) {
                            DesktopDrmPlan.Unsupported("invalid ClearKey key material")
                        } else {
                            DesktopDrmPlan.ClearKey(buildClearKeyDemuxerLavfOptions(keys.map { it.first!! to it.second!! }))
                        }
                    }
                }
            }
        }

        /**
         * `decryption_key` (MP4/fMP4 demuxer) and `cenc_decryption_key` (DASH demuxer) take a single hex key;
         * `decryption_keys` (KID-indexed, newer FFmpeg) is added for multi-key streams. FFmpeg ignores
         * options a demuxer does not define, so the union is safe across builds.
         */
        internal fun buildClearKeyDemuxerLavfOptions(kidKeyHexPairs: List<Pair<String, String>>): String {
            require(kidKeyHexPairs.isNotEmpty())
            val firstKey = kidKeyHexPairs.first().second
            val opts = mutableListOf("decryption_key=$firstKey", "cenc_decryption_key=$firstKey")
            if (kidKeyHexPairs.size > 1) {
                opts += "decryption_keys=" + kidKeyHexPairs.joinToString(":") { (kid, key) -> "$kid=$key" }
            }
            return opts.joinToString(",")
        }

        /** Normalizes a 128-bit ClearKey KID/key given as hex (dashes allowed) or base64url (W3C JSON form). */
        internal fun normalizeClearKeyHex(raw: String): String? {
            val trimmed = raw.trim()
            val dehyphenated = trimmed.replace("-", "")
            if (HEX_128_BIT_KEY_RE.matches(dehyphenated)) return dehyphenated.lowercase(Locale.ROOT)
            val b64 = trimmed.replace('-', '+').replace('_', '/').trimEnd('=')
            if (b64.isEmpty() || b64.length > 24) return null
            val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
            val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
            if (bytes.size != 16) return null
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        /** Builds the slot error text for a libmpv load/initialization failure (never includes URLs or keys). */
        /**
         * True if [t] means the libmpv library itself could not be loaded or bound (missing, quarantined or rejected
         * non-LGPL binary, missing symbol): a [LinkageError] anywhere in the cause chain. Transient per-instance
         * failures (mpv_create/mpv_initialize, render-context init timeout) are not.
         */
        internal fun isEngineLibraryLoadFailure(t: Throwable): Boolean =
            generateSequence(t) { it.cause }.take(8).any { it is LinkageError }

        internal fun describeEngineInitFailure(t: Throwable, loadDiagnostic: String?): String {
            val detail = if (t is LinkageError && !loadDiagnostic.isNullOrBlank()) {
                loadDiagnostic
            } else {
                t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            }
            return "Video engine (libmpv) failed to start: $detail"
        }

        /**
         * Applies a `paused-for-cache` change to slot state. Status only flips BUFFERING/READY on a real edge
         * once the stream has connected (FILE_LOADED clears `isConnecting`), and never overrides ERROR/ENDED/IDLE.
         */
        internal fun applyCacheBufferingChange(st: PlayerSlotState, buffering: Boolean, isEdge: Boolean): PlayerSlotState {
            val updated = st.copy(
                isBuffering = buffering,
                isPlaying = st.playWhenReady && !buffering && st.hasMediaItem,
            )
            if (!isEdge || !isCacheBufferingDispatchable(st)) return updated
            val status = when {
                buffering -> SlotPlaybackStatus.BUFFERING
                st.hasMediaItem -> SlotPlaybackStatus.READY
                else -> st.status
            }
            return updated.copy(status = status)
        }

        /** Whether a slot is in a state where cache-driven BUFFERING/READY transitions should be reported. */
        internal fun isCacheBufferingDispatchable(st: PlayerSlotState): Boolean =
            !st.isConnecting && (st.status == SlotPlaybackStatus.BUFFERING || st.status == SlotPlaybackStatus.READY)

        val ALLOWED_PLAYBACK_SCHEMES: Set<String> = ALLOWED_REMOTE_PLAYBACK_SCHEMES + "file"

        internal fun extractSmbAuthorityHost(authority: String): String? {
            val trimmed = authority.trim()
            if (trimmed.isEmpty() || '@' in trimmed) return null
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close <= 1) return null
                return trimmed.substring(1, close).trim().takeIf { it.isNotEmpty() }
            }
            val colon = trimmed.indexOf(':')
            return (if (colon >= 0) trimmed.substring(0, colon) else trimmed).trim().takeIf { it.isNotEmpty() }
        }

        internal fun parseUncHostAndShare(uncPath: String): Pair<String, String>? {
            if (!uncPath.startsWith("\\\\")) return null
            val body = uncPath.substring(2)
            if (body.isEmpty() || '@' in body) return null
            val parts = body.split('\\', '/')
            if (parts.size < 3) return null
            val host = parts[0].trim()
            val share = parts[1].trim()
            if (host.isEmpty() || share.isEmpty()) return null
            if (parts.drop(2).all { it.isBlank() }) return null
            if (parts.any { it == ".." }) return null
            return host to share
        }

        /**
         * Enforces a strict playback scheme allowlist (`http`, `https`, `smb`, `plexsmb`,
         * `udp`, `rtp`, `rtsp`, `rtmp`, `srt`, etc.), allowing `file://`, verified local OS
         * paths, and LAN-verified Windows UNC paths ONLY when [isVerifiedLocalFile] is `true`,
         * while rejecting dangerous `libmpv`/FFmpeg pseudo-schemes (`lua:`, `memory:`, `app:`,
         * `avfilter:`, `lavfi:`, `edl:`, `fd:`, `archive:`, `slice:`, `hex:`, `data:`, `javascript:`).
         */
        @JvmOverloads
        fun isAllowedPlaybackUrl(
            rawUrl: String?,
            isVerifiedLocalFile: Boolean = false,
        ): Boolean {
            val trimmed = rawUrl?.trim() ?: return false
            if (trimmed.isEmpty()) return false
            if (trimmed.any { it.code < 0x20 || it == '\u007F' }) return false
            // Windows UNC (`\\host\share\...`): allowed ONLY when verified AND host is a LAN SMB host.
            if (trimmed.startsWith("\\\\")) {
                if (!isVerifiedLocalFile) return false
                val (host, share) = parseUncHostAndShare(trimmed) ?: return false
                if (SmbRecordingStorage.sanitizeShareName(share) == null) return false
                return SmbRecordingStorage.isAllowedLanSmbHost(host)
            }
            // Windows drive (`C:\...`) or POSIX absolute (`/path/...`): allowed ONLY when verified local.
            if (WINDOWS_LOCAL_PATH_RE.matches(trimmed) || trimmed.startsWith("/")) {
                return isVerifiedLocalFile
            }
            val match = SCHEME_PREFIX_RE.find(trimmed) ?: return false
            val scheme = match.groupValues[1].lowercase(Locale.ROOT)
            if (scheme == "file") {
                return isVerifiedLocalFile
            }
            return trimmed.startsWith("$scheme://", ignoreCase = true) && scheme in ALLOWED_REMOTE_PLAYBACK_SCHEMES
        }

        /**
         * Builds security-hardening `libmpv` options, always enforcing `tls-verify=yes`,
         * `load-unsafe-playlists=no`, `input-default-bindings=no`, `ytdl=no`, a fail-closed FFmpeg
         * `protocol_whitelist` (loopback-proxy HTTP only) for both the stream and demuxer layers until
         * an open installs the per-target whitelist, and setting `tls-ca-file` when a validated pure
         * PEM CA bundle is supplied.
         */
        fun buildMpvSecurityOptions(caBundleFile: File? = null): Map<String, String> {
            val opts = LinkedHashMap<String, String>(7)
            opts["tls-verify"] = "yes"
            opts["load-unsafe-playlists"] = "no"
            opts["input-default-bindings"] = "no"
            opts["ytdl"] = "no"
            val defaultWhitelist = protocolWhitelistLavfOption(PROXIED_HTTP_PROTOCOLS)
            opts["stream-lavf-o"] = defaultWhitelist
            opts["demuxer-lavf-o"] = defaultWhitelist
            if (caBundleFile != null) {
                opts["tls-ca-file"] = caBundleFile.absolutePath
            }
            return opts
        }

        /**
         * FFmpeg protocols reachable through the loopback origin-bound proxy: plain `http` (+`tcp`) to
         * `127.0.0.1`, `crypto` for AES-128 HLS segments/keys (`crypto+http://`) and inline `data:` URIs.
         * No `https`/`tls`: every HTTP(S) target is proxied, so a direct TLS fetch would bypass the proxy.
         */
        private val PROXIED_HTTP_PROTOCOLS = listOf("http", "tcp", "crypto", "data")

        /** Verified local recordings/downloads (incl. LAN UNC): local HLS segments, AES keys, inline data only. */
        private val LOCAL_FILE_PROTOCOLS = listOf("file", "crypto", "data")

        /** Transports FFmpeg needs for each native (non-proxied) network scheme; never `file`/`concat`/`subfile`. */
        private val NATIVE_SCHEME_PROTOCOLS: Map<String, List<String>> = mapOf(
            "udp" to listOf("udp"),
            "rtp" to listOf("rtp", "udp"),
            "rtsp" to listOf("rtsp", "rtp", "udp", "tcp"),
            "rtsps" to listOf("rtsps", "rtsp", "rtp", "srtp", "udp", "tcp", "tls"),
            "rtmp" to listOf("rtmp", "tcp"),
            "rtmps" to listOf("rtmps", "rtmp", "tls", "tcp"),
            "srt" to listOf("srt"),
            "smb" to listOf("smb"),
        )

        /**
         * Demuxer-level FFmpeg `protocol_whitelist` for the URL actually handed to `loadfile`:
         * verified local files get [LOCAL_FILE_PROTOCOLS] (the dedicated saved-recording/local path), proxied
         * HTTP(S) gets [PROXIED_HTTP_PROTOCOLS], native schemes get only their own transports. `file`, `concat`
         * and `subfile` are never allowed for a network target.
         */
        internal fun ffmpegProtocolWhitelist(loadUrl: String, isVerifiedLocalFile: Boolean): List<String> {
            if (isVerifiedLocalFile) return LOCAL_FILE_PROTOCOLS
            val scheme = SCHEME_PREFIX_RE.find(loadUrl.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            return when (scheme) {
                "http" -> PROXIED_HTTP_PROTOCOLS
                "https" -> listOf("https", "tls") + PROXIED_HTTP_PROTOCOLS
                // Unverified scheme-less paths never reach loadfile (isAllowedPlaybackUrl); fail closed regardless.
                null -> emptyList()
                else -> NATIVE_SCHEME_PROTOCOLS[scheme] ?: listOf(scheme).filter { it !in LOCAL_ONLY_PROTOCOLS }
            }
        }

        /**
         * Stream-level (`stream-lavf-o`) whitelist: the demuxer set plus loopback-proxy `http`/`tcp`, because
         * external subtitles are always added (`sub-add`) through the origin-bound proxy whatever the main target.
         */
        internal fun ffmpegStreamProtocolWhitelist(demuxerWhitelist: List<String>): List<String> =
            (demuxerWhitelist + listOf("http", "tcp")).distinct()

        private val LOCAL_ONLY_PROTOCOLS = setOf("file", "concat", "concatf", "subfile", "pipe", "fd")

        /** `protocol_whitelist=[a,b]`: mpv key/value lists need `[...]` quoting for a value containing commas. */
        internal fun protocolWhitelistLavfOption(protocols: List<String>): String =
            "protocol_whitelist=[${protocols.joinToString(",")}]"

        internal fun joinLavfOptions(vararg parts: String): String =
            parts.filter { it.isNotBlank() }.joinToString(",")

        private val PLEX_STABILITY_OPTIONS: Map<String, String> = linkedMapOf(
            "audio-fallback-to-null" to "yes",
            "ad-lavc-downmix" to "no",
            "demuxer-mkv-probe-start-time" to "no",
            "af-defaults" to "lavrresample:o=[surround_mix_level=1]",
            "audio-swresample-o" to "surround_mix_level=1",
        )

        /**
         * Clamps WASAPI `audio-buffer` to `>= 0.05` seconds and aligns to 10ms device-period
         * increments (Kodi clean-room Exclusive hardening).
         */
        fun clampWasapiAudioBufferSec(seconds: Double): Double {
            if (seconds.isNaN() || seconds.isInfinite()) return MIN_WASAPI_AUDIO_BUFFER_SEC
            val clamped = seconds.coerceIn(MIN_WASAPI_AUDIO_BUFFER_SEC, MAX_WASAPI_AUDIO_BUFFER_SEC)
            return ((clamped * 100.0).roundToInt() / 100.0).coerceAtLeast(MIN_WASAPI_AUDIO_BUFFER_SEC)
        }

        /**
         * Kodi clean-room WASAPI Exclusive `7.1 -> 5.1 -> stereo -> shared` fallback step-down sequence.
         */
        private const val SHARED_PCM_STEP = 3

        // Changing PCM channel layouts cannot repair a rejected encoded bitstream. A single
        // WASAPI error may be all mpv sends, so recover on that event instead of waiting for more.
        internal fun wasapiStepAfterFailure(current: Int, codec: String?, passthrough: String?): Int? {
            if (current >= SHARED_PCM_STEP) return null
            val encoded = !codec.isNullOrBlank() && passthrough.orEmpty().split(',').any {
                it == codec || (codec == "dts" && it == "dts-hd")
            }
            return if (encoded) SHARED_PCM_STEP else current + 1
        }

        fun nextWasapiExclusiveFallbackStep(stepIndex: Int): Pair<String, Boolean>? = when (stepIndex) {
            0 -> "7.1,5.1,stereo" to true
            1 -> "5.1,stereo" to true
            2 -> "stereo" to true
            SHARED_PCM_STEP -> "7.1,5.1,stereo" to false
            else -> null
        }

        internal fun isWasapiExclusiveFormatFailureLog(text: String, prefix: String? = null): Boolean {
            val lower = text.lowercase(Locale.ROOT)
            val isWasapi = prefix.equals("ao/wasapi", ignoreCase = true) ||
                "wasapi" in lower || "ao/" in lower || "audclnt" in lower
            if (!isWasapi) return false
            return "unsupported format" in lower ||
                "audclnt_e_unsupported_format" in lower ||
                "audclnt_e_device_in_use" in lower ||
                "failed to initialize" in lower ||
                "exclusive mode not allowed" in lower ||
                "device in use" in lower
        }

        /**
         * Builds the `audio-spdif` codec list for Windows WASAPI Exclusive HDMI bitstreaming.
         *
         * CRITICAL `plexinc/plex-media-player` P0-4 rule: NEVER place `dts` before or alongside
         * `dts-hd`, or libmpv/FFmpeg matches lossy DTS core instead of DTS-HD MA / DTS:X.
         * Whenever [PlexAudioPassthroughCodec.DTS_HD] is included, `dts` is omitted so `dts-hd`
         * handles both DTS-HD and legacy DTS streams cleanly.
         */
        fun buildAudioSpdifString(
            codecs: Set<PlexAudioPassthroughCodec>,
            forceTrueHd: Boolean = false,
        ): String {
            val ordered = ArrayList<String>(4)
            if (PlexAudioPassthroughCodec.AC3 in codecs) {
                ordered.add("ac3")
            }
            if (PlexAudioPassthroughCodec.EAC3 in codecs || PlexAudioPassthroughCodec.EAC3_JOC in codecs) {
                ordered.add("eac3")
            }
            if (PlexAudioPassthroughCodec.DTS_HD in codecs) {
                ordered.add("dts-hd")
            } else if (PlexAudioPassthroughCodec.DTS in codecs) {
                ordered.add("dts")
            }
            if (PlexAudioPassthroughCodec.TRUEHD in codecs || forceTrueHd) {
                ordered.add("truehd")
            }
            return ordered.joinToString(",")
        }

        /**
         * Pure option builder for Windows WASAPI audio & Plex stability guards.
         *
         * - Enables `--ao=wasapi` + `--audio-exclusive=yes` + `audio-spdif` when passthrough is
         *   requested (`HDMI_PASSTHROUGH` or `AUTO` with passthrough codecs) and `stereoDownmix` is off.
         * - Disables exclusive S/PDIF passthrough when `SOFTWARE_PCM` or `stereoDownmix` is active
         *   so FFmpeg decodes lossless 7.1 PCM (or stereo downmix).
         * - Always applies Plex stability guards (`audio-fallback-to-null=yes`, `ad-lavc-downmix=no`,
         *   `demuxer-mkv-probe-start-time=no`, `af-defaults=lavrresample:o=[surround_mix_level=1]`,
         *   `audio-swresample-o=surround_mix_level=1`) and Kodi `audio-buffer >= 0.05` clamping.
         */
        fun buildDesktopAudioOptions(config: PlayerEngineConfig): Map<String, String> =
            buildDesktopAudioOptions(DesktopAudioMatrixConfig(engineConfig = config))

        fun buildDesktopAudioOptions(matrix: DesktopAudioMatrixConfig): Map<String, String> {
            val normalized = matrix.engineConfig.normalized()
            val opts = LinkedHashMap<String, String>(14)
            opts.putAll(PLEX_STABILITY_OPTIONS)
            opts["ao"] = "wasapi"
            opts["audio-buffer"] = String.format(Locale.US, "%.2f", clampWasapiAudioBufferSec(matrix.audioBufferSeconds))
            matrix.audioDevice.trim().takeIf { it.isNotEmpty() && !it.equals("auto", ignoreCase = true) }?.let {
                opts["audio-device"] = it
            }

            val stepDown = matrix.channelStepDownOrder
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .ifEmpty { DEFAULT_CHANNEL_STEP_DOWN }
                .joinToString(",")

            val spdif = buildAudioSpdifString(
                codecs = normalized.plexAudioPassthroughCodecs,
                forceTrueHd = normalized.forceTrueHdPassthrough,
            )

            val opticalAc3 = matrix.opticalAc3Encode || matrix.routingMode == DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE
            if (opticalAc3) {
                opts["audio-exclusive"] = if (matrix.exclusivePcm && !normalized.stereoDownmix) "yes" else "no"
                opts["audio-spdif"] = ""
                opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else "5.1,stereo"
                opts["af"] = "@ac3:lavcac3enc=tospdif=yes"
                return opts
            }

            when (matrix.routingMode) {
                DesktopWasapiRoutingMode.SHARED_AUTO -> {
                    opts["audio-exclusive"] = "no"
                    opts["audio-spdif"] = ""
                    opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else stepDown
                }
                DesktopWasapiRoutingMode.EXCLUSIVE_PCM -> {
                    opts["audio-exclusive"] = if (normalized.stereoDownmix) "no" else "yes"
                    opts["audio-spdif"] = ""
                    opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else stepDown
                }
                DesktopWasapiRoutingMode.HDMI_PASSTHROUGH, null -> {
                    if (matrix.exclusivePcm && !normalized.stereoDownmix && matrix.routingMode == null) {
                        opts["audio-exclusive"] = "yes"
                        opts["audio-spdif"] = if (normalized.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH) spdif else ""
                        opts["audio-channels"] = stepDown
                    } else {
                        val wantsPassthrough = !normalized.stereoDownmix && (
                            normalized.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH ||
                                (normalized.audioOutputMode == AudioOutputMode.AUTO && normalized.plexAudioPassthroughCodecs.isNotEmpty())
                            )
                        if (wantsPassthrough && spdif.isNotEmpty()) {
                            opts["audio-exclusive"] = "yes"
                            opts["audio-spdif"] = spdif
                            opts["audio-channels"] = stepDown
                        } else {
                            opts["audio-exclusive"] = "no"
                            opts["audio-spdif"] = ""
                            opts["audio-channels"] = if (normalized.stereoDownmix) "stereo" else stepDown
                        }
                    }
                }
                DesktopWasapiRoutingMode.OPTICAL_AC3_ENCODE -> Unit // handled above
            }
            return opts
        }

        fun buildDesktopAudioFilterChain(
            loudnessMode: BroadcastLoudnessMode,
            opticalAc3Encode: Boolean,
        ): String {
            val filters = ArrayList<String>(2)
            when (loudnessMode) {
                BroadcastLoudnessMode.OFF -> Unit
                BroadcastLoudnessMode.STANDARD -> filters.add("lavfi=[loudnorm=I=-16:TP=-1.5:LRA=11]")
                BroadcastLoudnessMode.SPEECH -> filters.add("lavfi=[dynaudnorm=f=150:g=15:p=0.9]")
                BroadcastLoudnessMode.NIGHT -> filters.add("lavfi=[loudnorm=I=-23:TP=-2.0:LRA=6]")
            }
            if (opticalAc3Encode) {
                filters.add("@ac3:lavcac3enc=tospdif=yes")
            }
            return filters.joinToString(",")
        }

        fun shouldDeinterlace(mode: DesktopDeinterlaceMode, streamInterlaced: Boolean): Boolean = when (mode) {
            DesktopDeinterlaceMode.ON -> true
            DesktopDeinterlaceMode.OFF -> false
            DesktopDeinterlaceMode.AUTO -> streamInterlaced
        }

        fun buildDesktopVideoFilterChain(
            d3d11VsrEnabled: Boolean,
            useD3d11Api: Boolean,
            deinterlaceActive: Boolean,
        ): String {
            val filters = ArrayList<String>(2)
            if (deinterlaceActive) {
                filters.add("bwdif=mode=send_field")
            }
            if (d3d11VsrEnabled && useD3d11Api) {
                filters.add("d3d11vpp")
            }
            return filters.joinToString(",")
        }

        fun buildDesktopCacheOptions(
            cacheRootDir: File,
            config: PlayerEngineConfig,
            isLive: Boolean,
            bypassVodDiskCache: Boolean,
        ): Map<String, String> {
            val timeshiftActive = isLive && config.liveTimeshiftSec > 0
            val vodDiskCache = !isLive && !bypassVodDiskCache
            val opts = LinkedHashMap<String, String>(8)
            opts["cache"] = "yes"
            if (timeshiftActive || vodDiskCache) {
                opts["cache-on-disk"] = "yes"
                opts["demuxer-cache-dir"] = cacheRootDir.absolutePath
                opts["cache-dir"] = cacheRootDir.absolutePath
                if (timeshiftActive) {
                    opts["demuxer-max-bytes"] = "268435456"
                    opts["demuxer-max-back-bytes"] = "134217728"
                    opts["demuxer-readahead-secs"] = config.liveTimeshiftSec.coerceAtLeast(30).toString()
                } else {
                    opts["demuxer-max-bytes"] = "134217728"
                    opts["demuxer-max-back-bytes"] = "67108864"
                    opts["demuxer-readahead-secs"] = "30"
                }
            } else {
                opts["cache-on-disk"] = "no"
                opts["demuxer-max-bytes"] = config.liveBufferProfile.targetBytes.toString()
                val backBytes = (config.liveBackBufferMs.coerceAtLeast(0) * 1024L).coerceAtMost(64L * 1024L * 1024L)
                opts["demuxer-max-back-bytes"] = backBytes.toString()
                opts["demuxer-readahead-secs"] = (config.liveBufferProfile.maxMs / 1000).coerceAtLeast(4).toString()
            }
            return opts
        }

        /**
         * Maps [PlayerEngineConfig.doviProfile7Mode] to `libmpv` / `libplacebo` GPU options.
         * `FORCE_HDR10` disables colorspace metadata passthrough and applies `bt.2446a` tone-mapping;
         * default modes keep HDR/DV metadata intact.
         */
        fun buildDesktopVideoHdrOptions(config: PlayerEngineConfig): Map<String, String> = when (config.doviProfile7Mode) {
            DoviProfile7Mode.FORCE_HDR10 -> linkedMapOf(
                "vf" to "",
                "target-colorspace-hint" to "no",
                "tone-mapping" to "bt.2446a",
                "hdr-compute-peak" to "no",
            )
            DoviProfile7Mode.CONVERT_TO_8_1,
            DoviProfile7Mode.PASS_RAW,
            -> linkedMapOf(
                "target-colorspace-hint" to "yes",
                "tone-mapping" to "auto",
                "hdr-compute-peak" to "no",
            )
        }

        fun buildDesktopVideoHdrOptions(
            config: PlayerEngineConfig,
            enhancement: DesktopVideoEnhancementConfig,
            useD3d11Api: Boolean,
            streamInterlaced: Boolean,
        ): Map<String, String> {
            val base = LinkedHashMap<String, String>(buildDesktopVideoHdrOptions(config))
            val vf = buildDesktopVideoFilterChain(
                d3d11VsrEnabled = enhancement.d3d11VsrEnabled,
                useD3d11Api = useD3d11Api,
                deinterlaceActive = streamInterlaced,
            )
            base["vf"] = vf
            return base
        }

        /**
         * Display (square-pixel) size of a decoded frame. mpv's `width`/`height` are the storage size before the
         * sample aspect ratio is applied (720x576 for 16:9 DVB SD, 1440x1080 for HDV); `dwidth`/`dheight` (or the
         * storage size stretched to `video-params/aspect`) give the size the picture is actually shown at.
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
            // Like mpv, keep one storage dimension and stretch the other so no resolution is thrown away.
            return if (aspect > storageAspect) {
                (storageH * aspect).roundToInt() to storageH
            } else {
                storageW to (storageW / aspect).roundToInt()
            }
        }

        /**
         * Offscreen render-target (FBO / SW buffer) size: the display-size frame scaled down to fit the viewport,
         * capped for Multi-View tiles so four streams stay lock-free. Its ratio is the display aspect, so mpv
         * fills it edge to edge and Compose applies the aspect mode exactly once.
         */
        internal fun computeRenderTargetSize(
            viewportW: Int,
            viewportH: Int,
            videoW: Int,
            videoH: Int,
            isMultiView: Boolean,
        ): Pair<Int, Int> {
            val vw = viewportW.coerceIn(160, 3840)
            val vh = viewportH.coerceIn(90, 2160)
            if (videoW <= 0 || videoH <= 0) return vw to vh
            val capW = if (isMultiView) minOf(vw, 1280) else minOf(vw, 3840)
            val capH = if (isMultiView) minOf(vh, 720) else minOf(vh, 2160)
            val scale = minOf(capW.toFloat() / videoW.toFloat(), capH.toFloat() / videoH.toFloat(), 1f)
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

        fun classifyStreamFormats(
            colormatrix: String = "",
            primaries: String = "",
            gamma: String = "",
            doviProfileProp: Int = 0,
            hasHdr10PlusSceneMetadata: Boolean = false,
            videoCodec: String = "",
            audioCodec: String = "",
            audioCodecDescription: String = "",
            audioTrackTitle: String = "",
            mediaTitle: String = "",
            metadataJson: String = "",
            aspectRatio: Float = 0f,
        ): ClassifiedStreamFormats {
            val cm = colormatrix.trim().lowercase(Locale.ROOT)
            val gm = gamma.trim().lowercase(Locale.ROOT).replace("-", "").replace(".", "")
            val vc = videoCodec.trim().lowercase(Locale.ROOT)
            val meta = metadataJson.trim().lowercase(Locale.ROOT)
            val dolbyCodec = DV_CODEC_RE.matchEntire(vc)
            val detectedDvProfile = doviProfileProp.takeIf { it > 0 }
                ?: dolbyCodec?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
            val isDolbyVision = detectedDvProfile > 0 || dolbyCodec != null ||
                vc == "dovi" || cm in setOf("dolbyvision", "dolby-vision", "dolby vision")
            val isPqTransfer = gm in setOf("pq", "st2084", "smpte2084", "smptest2084")
            val isHlgTransfer = gm == "hlg" || gm == "aribstdb67"
            val effectiveHdr10Plus = !isDolbyVision && isPqTransfer && hasHdr10PlusSceneMetadata

            val hdrFormat = when {
                isDolbyVision -> "Dolby Vision"
                effectiveHdr10Plus -> "HDR10+"
                isHlgTransfer -> "HLG"
                isPqTransfer -> "HDR10"
                else -> "SDR"
            }

            val ac = audioCodec.trim().lowercase(Locale.ROOT)
            val acDesc = audioCodecDescription.trim().lowercase(Locale.ROOT)
            val atTitle = audioTrackTitle.trim().lowercase(Locale.ROOT)
            val audioCombined = "$ac $acDesc $atTitle $meta"

            val audioObjectFormat = when {
                ("truehd" in audioCombined || "mlp" in audioCombined) &&
                    ("atmos" in audioCombined || "joc" in audioCombined) -> "Dolby Atmos (TrueHD)"
                ("eac3" in audioCombined || "ec+3" in audioCombined || "e-ac-3" in audioCombined) &&
                    ("joc" in audioCombined || "atmos" in audioCombined || "eac3_joc" in audioCombined) -> "Dolby Atmos (E-AC-3 JOC)"
                "atmos" in audioCombined -> "Dolby Atmos"
                "dts-uhd" in audioCombined || "dtsx-p2" in audioCombined || "dtsx_p2" in audioCombined -> "DTS:X P2"
                "dtsx" in audioCombined || "dts-x" in audioCombined || "dts:x" in audioCombined -> "DTS:X"
                "iamf" in audioCombined || "eclipsa" in audioCombined -> "Eclipsa Audio (IAMF)"
                "mha1" in audioCombined || "mhm1" in audioCombined || "mpeg-h" in audioCombined -> "MPEG-H 3D Audio"
                else -> ""
            }

            val isImaxEnhanced = PremiumFormatFormatter.detectImaxEnhanced(
                audioCodec = ac,
                audioObjectFormat = audioObjectFormat,
                title = mediaTitle,
                editionTitle = metadataJson,
                aspectRatio = aspectRatio,
                hasImaxMetadataFlag = "imax" in meta || "imax" in atTitle,
            )

            return ClassifiedStreamFormats(
                hdrFormat = hdrFormat,
                dolbyVisionProfile = detectedDvProfile,
                hdr10PlusPresent = effectiveHdr10Plus,
                audioObjectFormat = audioObjectFormat,
                isImaxEnhanced = isImaxEnhanced,
            )
        }

        /**
         * DNS-rebinding-safe `*.plex.direct` URL rewriter for `libmpv` / FFmpeg (P0-10).
         * Rewrites `https://<a-b-c-d>.<hash>.plex.direct:32400/...` to connect directly via IP
         * literal while returning the original hostname for `stream-lavf-o=verifyhost=<host>`.
         */
        fun rewritePlexDirectForMpv(url: String): Pair<String, String?> {
            val trimmed = url.trim()
            val schemeSep = trimmed.indexOf("://")
            if (schemeSep <= 0) return url to null
            val scheme = trimmed.substring(0, schemeSep)
            if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
                return url to null
            }
            val afterScheme = trimmed.substring(schemeSep + 3)
            val pathIdx = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
            val authority = if (pathIdx >= 0) afterScheme.substring(0, pathIdx) else afterScheme
            val tail = if (pathIdx >= 0) afterScheme.substring(pathIdx) else ""
            if (authority.isEmpty() || '@' in authority) return url to null

            val host: String
            val portSuffix: String
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close <= 1) return url to null
                host = authority.substring(1, close)
                portSuffix = authority.substring(close + 1)
            } else {
                val colon = authority.lastIndexOf(':')
                if (colon > 0 && authority.indexOf(':') == colon) {
                    host = authority.substring(0, colon)
                    portSuffix = authority.substring(colon)
                } else {
                    host = authority
                    portSuffix = ""
                }
            }

            val ipBytes = LanHostAddressPolicy.parsePlexDirectIpBytes(host) ?: return url to null
            val ipLiteral = formatIpBytesLiteral(ipBytes) ?: return url to null
            val rewritten = "$scheme://$ipLiteral$portSuffix$tail"
            val verifyHost = if (scheme.equals("https", ignoreCase = true)) host else null
            return rewritten to verifyHost
        }

        private fun formatIpBytesLiteral(bytes: ByteArray): String? = when (bytes.size) {
            4 -> "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
            16 -> {
                val groups = (0 until 16 step 2).joinToString(":") { idx ->
                    val v = ((bytes[idx].toInt() and 0xFF) shl 8) or (bytes[idx + 1].toInt() and 0xFF)
                    v.toString(16)
                }
                "[$groups]"
            }
            else -> null
        }

        fun isPlexSmbUri(uriString: String?): Boolean =
            uriString != null && uriString.trimStart().startsWith("$PLEX_SMB_SCHEME://", ignoreCase = true)

        /**
         * Converts `plexsmb://shareName/relative/path` using [PlexConfig] (`smbHostOverride`, LAN IP
         * extracted from `lanBaseUrls`) or fallback [SmbDvrConfig] into a normalized Windows UNC path
         * `\\host\shareName\relative\path`. Strictly rejects `..`, NUL, control characters, drive
         * letters, malformed percent-escapes, and non-LAN hosts.
         */
        fun resolvePlexSmbToUnc(
            plexSmbUrl: String,
            plexConfig: PlexConfig?,
            fallbackSmbDvrConfig: SmbDvrConfig? = null,
        ): String? {
            if (plexSmbUrl.any { it.code < 0x20 || it == '\u007F' }) return null
            val trimmed = plexSmbUrl.trim()
            if (!trimmed.startsWith("$PLEX_SMB_SCHEME://", ignoreCase = true)) return null
            val afterScheme = trimmed.substring(PLEX_SMB_SCHEME.length + 3)
                .substringBefore('?')
                .substringBefore('#')
            val slashIdx = afterScheme.indexOf('/')
            if (slashIdx <= 0) return null
            val rawShare = afterScheme.substring(0, slashIdx)
            val rawPath = afterScheme.substring(slashIdx + 1)
            if (rawShare.isEmpty() || rawPath.isEmpty()) return null
            if ('\\' in rawShare || '@' in rawShare) return null

            val decodedShare = decodePercentUtf8(rawShare) ?: return null
            val cleanShare = sanitizeSmbShare(decodedShare) ?: return null

            val rawSegments = rawPath.split('/')
            val cleanSegments = ArrayList<String>(rawSegments.size)
            for (rawSeg in rawSegments) {
                if (rawSeg.isEmpty()) continue
                val decoded = decodePercentUtf8(rawSeg) ?: return null
                if ('\\' in decoded || '/' in decoded) return null
                if (decoded.any { it.code < 0x20 || it == '\u007F' }) return null
                val seg = decoded.trim()
                if (seg.isEmpty() || seg == "." || seg == ".." || ".." in seg) return null
                if (DRIVE_LETTER_PREFIX.matches(seg)) return null
                if (seg.length > 255 || SMB_FORBIDDEN_CHARS.containsMatchIn(seg)) return null
                cleanSegments.add(seg)
            }
            if (cleanSegments.isEmpty()) return null

            val host = resolveSmbLanHost(plexConfig, fallbackSmbDvrConfig) ?: return null
            return "\\\\$host\\$cleanShare\\${cleanSegments.joinToString("\\")}"
        }

        private fun resolveSmbLanHost(
            plexConfig: PlexConfig?,
            fallbackSmbDvrConfig: SmbDvrConfig?,
        ): String? {
            val candidates = ArrayList<String>(4)
            plexConfig?.smbHostOverride?.trim()?.takeIf { it.isNotEmpty() }?.let(candidates::add)
            for (rawUrl in plexConfig?.lanBaseUrls.orEmpty()) {
                val parsedHost = rawUrl.trim().toParsedHttpUrlOrNull()?.host.orEmpty()
                if (parsedHost.isEmpty()) continue
                val plexDirectIp = LanHostAddressPolicy.parsePlexDirectIpBytes(parsedHost)
                val extracted = if (plexDirectIp != null && plexDirectIp.size == 4) {
                    plexDirectIp.joinToString(".") { (it.toInt() and 0xFF).toString() }
                } else {
                    parsedHost
                }
                if (extracted.isNotEmpty()) candidates.add(extracted)
            }
            fallbackSmbDvrConfig?.host?.trim()?.takeIf { it.isNotEmpty() }?.let(candidates::add)

            for (raw in candidates) {
                val clean = raw.trim().trimEnd('.')
                if (clean.isEmpty() || ':' in clean || '/' in clean || '\\' in clean || '@' in clean) continue
                if (clean.any { it.isWhitespace() || it.code < 0x20 || it == '\u007F' }) continue
                if (LanHostAddressPolicy.isAllowedLanHostString(clean)) {
                    return clean
                }
            }
            return null
        }

        private fun sanitizeSmbShare(raw: String): String? {
            if (raw.any { it.code < 0x20 || it == '\u007F' }) return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 80) return null
            if (trimmed == "." || trimmed == ".." || ".." in trimmed) return null
            if ('/' in trimmed || '\\' in trimmed) return null
            if (DRIVE_LETTER_PREFIX.matches(trimmed) || SMB_FORBIDDEN_CHARS.containsMatchIn(trimmed)) return null
            return SmbRecordingStorage.sanitizeShareName(trimmed)
        }

        private fun decodePercentUtf8(raw: String): String? {
            if ('%' !in raw) return raw
            val out = ArrayList<Byte>(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '%') {
                    if (i + 2 >= raw.length) return null
                    val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                    val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                    out.add(((hi shl 4) or lo).toByte())
                    i += 3
                } else {
                    val utf8 = ch.toString().encodeToByteArray()
                    for (b in utf8) out.add(b)
                    i++
                }
            }
            return runCatching { out.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        }

        private fun extractSmbFallbackHeader(headers: Map<String, String>): String? =
            headers.entries.firstOrNull { it.key.equals(PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }
                ?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

        private fun stripSmbFallbackHeader(headers: Map<String, String>): Map<String, String> =
            if (headers.keys.any { it.equals(PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }) {
                headers.filterKeys { !it.equals(PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }
            } else {
                headers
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

/** How an END_FILE playback error of a proxied load is reported to DialbirdStore. */
internal data class ProxiedPlaybackErrorAttribution(
    val errorCode: PlaybackErrorCode,
    val httpStatusCode: Int?,
    val retryAfterHeader: String?,
    val transportErrorMessage: String?,
    val isBlockedByNetworkPolicy: Boolean,
)

/**
 * Combines the HTTP status parsed from the mpv log with the origin-bound proxy's record of the session's last
 * failed response, so proxy-synthesised 403/502 answers are not classified as provider refusals/server errors
 * and an upstream Retry-After reaches the failover circuit breaker.
 */
internal fun attributeProxiedPlaybackError(
    logHttpCode: Int?,
    proxyFailure: OriginBoundPlaybackProxy.SessionFailure?,
): ProxiedPlaybackErrorAttribution {
    val plain = ProxiedPlaybackErrorAttribution(
        errorCode = PlaybackErrorCode.UNAVAILABLE,
        httpStatusCode = logHttpCode,
        retryAfterHeader = null,
        transportErrorMessage = null,
        isBlockedByNetworkPolicy = false,
    )
    if (proxyFailure == null) return plain
    // A different status in the mpv log belongs to some other response; keep the log's view.
    if (logHttpCode != null && logHttpCode != proxyFailure.httpStatus) return plain
    return when (proxyFailure.proxyKind) {
        null -> plain.copy(httpStatusCode = proxyFailure.httpStatus, retryAfterHeader = proxyFailure.retryAfter)
        OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE -> plain.copy(
            errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED,
            httpStatusCode = null,
            transportErrorMessage = "",
        )
        OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY -> plain.copy(
            errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED,
            httpStatusCode = null,
            transportErrorMessage = "",
            isBlockedByNetworkPolicy = true,
        )
        OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE,
        OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_INVALID,
        -> plain.copy(httpStatusCode = null)
    }
}

/**
 * Windows WinMM audio endpoint monitor (`winmm.dll`) used to detect default playback endpoint
 * changes or USB DAC / HDMI audio hotplugs cleanly so [LibMpvPlaybackEngine] can issue `ao-reload`
 * without interrupting video playback.
 */
internal object Win32AudioEndpointMonitor : DesktopAudioEndpointMonitor {
    private const val WAVE_MAPPER_ID = -1L

    @Structure.FieldOrder(
        "wMid", "wPid", "vDriverVersion", "szPname", "dwFormats", "wChannels", "wReserved1", "dwSupport",
    )
    internal class WAVEOUTCAPSW : Structure() {
        @JvmField var wMid: Short = 0
        @JvmField var wPid: Short = 0
        @JvmField var vDriverVersion: Int = 0
        @JvmField var szPname: CharArray = CharArray(32)
        @JvmField var dwFormats: Int = 0
        @JvmField var wChannels: Short = 0
        @JvmField var wReserved1: Short = 0
        @JvmField var dwSupport: Int = 0
    }

    private interface WinmmApi : StdCallLibrary {
        fun waveOutGetNumDevs(): Int
        fun waveOutGetDevCapsW(uDeviceID: Long, pwoc: WAVEOUTCAPSW, cbwoc: Int): Int

        companion object {
            val INSTANCE: WinmmApi? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("winmm", WinmmApi::class.java, W32APIOptions.UNICODE_OPTIONS) }.getOrNull()
            }
        }
    }

    override fun snapshot(): AudioEndpointSnapshot? {
        if (!Platform.isWindows()) return null
        val api = WinmmApi.INSTANCE ?: return null
        return runCatching {
            val count = api.waveOutGetNumDevs().coerceAtLeast(0)
            val sb = StringBuilder(128)
            val mapperCaps = WAVEOUTCAPSW()
            if (api.waveOutGetDevCapsW(WAVE_MAPPER_ID, mapperCaps, mapperCaps.size()) == 0) {
                mapperCaps.read()
                sb.append("default=").append(Native.toString(mapperCaps.szPname).trim())
                    .append(':').append(mapperCaps.wChannels).append(';')
            }
            for (idx in 0 until count.coerceAtMost(16)) {
                val caps = WAVEOUTCAPSW()
                if (api.waveOutGetDevCapsW(idx.toLong(), caps, caps.size()) == 0) {
                    caps.read()
                    sb.append(idx).append('=').append(Native.toString(caps.szPname).trim())
                        .append(':').append(caps.wChannels).append(';')
                }
            }
            AudioEndpointSnapshot(endpointCount = count, fingerprint = sb.toString())
        }.getOrNull()
    }
}
