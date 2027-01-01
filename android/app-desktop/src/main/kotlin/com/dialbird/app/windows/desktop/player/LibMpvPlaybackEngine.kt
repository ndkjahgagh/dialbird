package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.dialbird.app.data.smb.SmbLoopbackHttpProxy
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.AudioOutput
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.MpvRenderSample
import com.dialbird.app.player.MpvTrackList
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.RadioProgress
import com.dialbird.app.player.SharedMpvOptions
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.TuneTimingBreakdown
import com.dialbird.app.player.TuneTimingStage
import com.dialbird.app.player.TuneTimingTracker
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VideoFrameStallDetector
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.player.api.LibMpvLiveEdgeMath
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.SmbRecordingStorage
import com.sun.jna.Pointer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import okhttp3.Dns
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Only the serial mpv command queue samples frames. Filters such as bwdif report progressive
 * output, so a positive input observation must stay latched until the next open.
 */
internal class MpvInterlaceLatch {
    @Volatile private var interlacedGeneration = 0L

    fun active(generation: Long): Boolean = generation > 0 && generation == interlacedGeneration

    fun sample(generation: Long, readFlag: () -> Boolean?): Boolean {
        if (generation <= interlacedGeneration || readFlag() != true) return false
        interlacedGeneration = generation
        return true
    }
}

/**
 * Production LGPL `libmpv` implementation of Dialbird's KMP [PlaybackEngine].
 *
 * Delegates specialized concerns to focused collaborators:
 * - [MpvSlotSecurity] / [CaBundleMemoizer] / [MpvParallelShutdown] (`MpvSlotLifecycle.kt`)
 * - [MpvRenderPipeline] / [SharedGlContextRegistry] (`MpvRenderPipeline.kt`)
 * - [MpvTrackController] (`MpvTrackController.kt`)
 * - [MpvAudioMatrix] (`MpvAudioMatrix.kt`)
 * - [MpvHdrMetadataExtractor] (`MpvHdrMetadataExtractor.kt`)
 * - [WinMmAudioHotplugMonitor] (`WinMmAudioHotplugMonitor.kt`)
 */
class LibMpvPlaybackEngine(
    private val paths: WindowsPlatformPaths = WindowsPlatformPaths.detect(),
    private val cacheSubdirName: String = "mpv-cache",
    private val preferGlShared: Boolean = java.lang.Boolean.getBoolean("dialbird.mpv.glShared"),
    private val forceSoftwareRender: Boolean = java.lang.Boolean.getBoolean("dialbird.mpv.forceSw"),
    private val useCustomGlRender: Boolean = true,
    private val plexConfigProvider: (() -> PlexConfig?)? = null,
    private val fallbackSmbDvrConfigProvider: (() -> SmbDvrConfig?)? = null,
    val displayHdrController: WindowsDisplayHdrController = WindowsDisplayHdrController(
        markerFile = File(paths.rootDir, "hdr-auto-toggle.marker"),
    ),
    private val audioEndpointMonitor: DesktopAudioEndpointMonitor? = Win32AudioEndpointMonitor,
    private val extraAllowedLocalRootsProvider: () -> List<File> = { emptyList() },
    private val sharedPlaybackProxy: OriginBoundPlaybackProxy? = null,
    internal val desktopOsProvider: () -> DesktopOs = ::detectDesktopOs,
) : PlaybackEngine {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val shutdownLock = Any()

    /** Test-only hook invoked before libmpv is loaded/created, used to simulate native load or init failures. */
    @Volatile
    internal var nativeInitHookForTest: (() -> Unit)? = null

    /** Test-only hook invoked right before native init/open to inspect resolved load URLs & TLS CA decisions. */
    @Volatile
    internal var preOpenInspectionHookForTest: ((resolvedUrl: String, requiresCaBundle: Boolean) -> Unit)? = null

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val slotPlayers = ConcurrentHashMap<Int, MpvSlotPlayer>()
    private val retiring = ConcurrentHashMap.newKeySet<MpvSlotPlayer>()
    // Publish/retire a slot's state and display request together. Native teardown
    // must never hold this lock: a replacement can open while destroy is blocked.
    private val slotOwnershipLock = Any()
    // A Compose host can attach before acquireSlot, or survive a slot replacement.
    // Serialize replay and callbacks so a late detach cannot erase a newer HWND.
    private data class SurfaceBinding(
        var hwnd: Long = 0L,
        var width: Int = 0,
        var height: Int = 0,
        var lifetime: NativeWidLifetime? = null,
    )
    private val surfaceBindings = mutableMapOf<Int, SurfaceBinding>()
    private val focusedSurfaces = ConcurrentHashMap<Int, Int>()
    private val frameFlows = ConcurrentHashMap<Int, MutableStateFlow<SlotRenderFrame?>>()
    private val frameFlowViews = ConcurrentHashMap<Int, StateFlow<SlotRenderFrame?>>()
    private val nativeWidPreferredFlows = ConcurrentHashMap<Int, MutableStateFlow<Boolean>>()
    private val nativeWidPreferredFlowViews = ConcurrentHashMap<Int, StateFlow<Boolean>>()

    @Volatile
    private var focusedAudioSlotId: Int = 0

    @Volatile
    private var globalCaptionOffsetMs: Long = 0L

    @Volatile
    private var globalCaptionStyle: CaptionStylePrefs = CaptionStylePrefs()

    @Volatile
    private var globalAudioSyncOffsetMs: Int = 0

    @Volatile
    private var globalLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF

    @Volatile
    private var backgroundAudioOnly: Boolean = false

    @Volatile
    private var defaultSlotVolume: Float = 1.0f

    @Volatile
    private var videoEnhancementConfig: DesktopVideoEnhancementConfig = DesktopVideoEnhancementConfig(
        d3d11VsrEnabled = java.lang.Boolean.getBoolean("dialbird.mpv.d3d11Vsr"),
        d3d11Adapter = System.getProperty("dialbird.mpv.d3d11Adapter")?.trim()?.takeIf { it.isNotEmpty() },
        autoDisplayHdrToggle = displayHdrController.autoToggleEnabled,
    )

    private val engineReleased = AtomicBoolean(false)
    private val sharedGlRegistry = SharedGlContextRegistry()
    private val caBundleMemoizer = CaBundleMemoizer(
        targetFileProvider = { File(paths.cacheDir, "dialbird-ca-bundle.pem") },
    )
    private val proxyLock = Any()
    @Volatile
    private var ownedPlaybackProxy: OriginBoundPlaybackProxy? = null
    @Volatile
    private var plexSmbProxy: SmbLoopbackHttpProxy? = null

    private val hotplugMonitor = WinMmAudioHotplugMonitor(
        monitor = audioEndpointMonitor,
        hasActiveSlots = { !engineReleased.get() && slotPlayers.isNotEmpty() },
        onHotplugChanged = ::notifyAudioHotplugChanged,
        pollIntervalMs = AUDIO_HOTPLUG_POLL_INTERVAL_MS,
        osProvider = desktopOsProvider,
    )

    internal val isAudioHotplugPollingScheduled: Boolean
        get() = hotplugMonitor.isPollingScheduled

    private val activePlaybackProxy: OriginBoundPlaybackProxy?
        get() = sharedPlaybackProxy ?: ownedPlaybackProxy

    internal fun notifyAudioHotplugChanged() {
        if (engineReleased.get()) return
        slotPlayers.values.forEach { it.handleAudioDeviceHotplug() }
    }

    private fun ensureCaBundleExported(): File = caBundleMemoizer.ensureExported()

    internal fun sharedOrOwnedPlaybackProxy(): OriginBoundPlaybackProxy = getOrCreatePlaybackProxy()

    private fun getOrCreatePlaybackProxy(): OriginBoundPlaybackProxy {
        sharedPlaybackProxy?.let { return it }
        return synchronized(proxyLock) {
            check(!engineReleased.get()) { "PlaybackEngine is released" }
            ownedPlaybackProxy ?: OriginBoundPlaybackProxy().also { ownedPlaybackProxy = it }
        }
    }

    private fun getOrCreatePlexSmbProxy(): SmbLoopbackHttpProxy = synchronized(proxyLock) {
        check(!engineReleased.get()) { "PlaybackEngine is released" }
        plexSmbProxy ?: SmbLoopbackHttpProxy(
            openRetryBackoffsMs = longArrayOf(0L, 200L, 500L),
        ).also {
            plexSmbProxy = it
        }
    }

    // A composed surface can outlive its slot player across backgrounding or a mode change.
    // Keep the observable per slot for the engine lifetime, but retire each player's frames.
    fun frameFlow(slotId: Int): StateFlow<SlotRenderFrame?> =
        frameFlowViews.getOrPut(slotId) {
            frameFlows.getOrPut(slotId) { MutableStateFlow(null) }.asStateFlow()
        }

    fun nativeWidPreferredFlow(slotId: Int): StateFlow<Boolean> =
        nativeWidPreferredFlowViews.getOrPut(slotId) {
            nativeWidPreferredFlows.getOrPut(slotId) { MutableStateFlow(false) }.asStateFlow()
        }

    fun setNativeWidPreferred(slotId: Int, enabled: Boolean) {
        nativeWidPreferredFlows.getOrPut(slotId) { MutableStateFlow(false) }.value = enabled
        if (!enabled) {
            detachNativeWindow(slotId)
        }
    }

    fun attachNativeWindow(slotId: Int, hwnd: Long) = attachNativeWindow(slotId, hwnd, null)

    internal fun attachNativeWindow(slotId: Int, hwnd: Long, lifetime: NativeWidLifetime?) {
        synchronized(surfaceBindings) {
            if (engineReleased.get() || hwnd == 0L) return
            val binding = surfaceBindings.getOrPut(slotId) { SurfaceBinding() }
            if (binding.hwnd == hwnd) return
            binding.hwnd = hwnd
            binding.lifetime = lifetime
            slotPlayers[slotId]?.attachNativeWindow(hwnd, lifetime)
        }
    }

    fun detachNativeWindow(slotId: Int, expectedHwnd: Long = 0L) {
        synchronized(surfaceBindings) {
            val binding = surfaceBindings[slotId] ?: return
            val hwnd = binding.hwnd
            if (hwnd == 0L || (expectedHwnd != 0L && expectedHwnd != hwnd)) return
            binding.hwnd = 0L
            binding.lifetime = null
            slotPlayers[slotId]?.detachNativeWindow(hwnd)
        }
    }

    fun isNativeWidActive(slotId: Int): Boolean =
        slotPlayers[slotId]?.activeRenderMode == MpvRenderBackendMode.WID_GPU_NEXT

    fun setSurfaceViewportSize(slotId: Int, widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        synchronized(surfaceBindings) {
            if (engineReleased.get()) return
            val binding = surfaceBindings.getOrPut(slotId) { SurfaceBinding() }
            if (binding.width == widthPx && binding.height == heightPx) return
            binding.width = widthPx
            binding.height = heightPx
            slotPlayers[slotId]?.updateViewportSize(widthPx, heightPx)
        }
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

    fun setDefaultSlotVolume(volume: Float) {
        defaultSlotVolume = volume.coerceIn(0f, 1.5f)
    }

    fun focusedAudioSlotId(): Int = focusedAudioSlotId

    override fun hasSlot(slotId: Int): Boolean = slotPlayers.containsKey(slotId)

    fun getSlotMute(slotId: Int): Boolean = slotPlayers[slotId]?.userMuted ?: false

    fun isSlotEffectivelyAudible(slotId: Int): Boolean = slotPlayers[slotId]?.isEffectivelyAudible() ?: false

    fun setSlotMute(slotId: Int, muted: Boolean) {
        slotPlayers[slotId]?.setUserMuted(muted)
    }

    fun updatePictureSettings(slotId: Int, settings: DesktopPictureSettings) {
        val normalized = settings.normalized()
        videoEnhancementConfig = videoEnhancementConfig.copy(pictureSettings = normalized)
        slotPlayers[slotId]?.applyPictureSettings(normalized)
    }

    override fun updatePictureAdjustments(slotId: Int, adjustments: com.dialbird.app.player.PictureAdjustments) {
        updatePictureSettings(slotId = slotId, settings = adjustments)
    }

    private class ReleasedSlotHandle(private val slotId: Int) : PlayerSlotHandle {
        override fun setVolume(volume: Float) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
        override fun setAudioGainPercent(percent: Int) = Unit
        override fun selectTrack(type: TrackType, trackId: String?) = Unit
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
        override fun currentPositionMs(): Long? = null
        override fun confirmedPositionMs(): Long? = null
        override fun pendingSeekPositionMs(): Long? = null
        override fun seekableRangeMs(): SeekableRangeMs? = null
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
        override fun capacityLeaseState(): SlotLeaseState = SlotLeaseState.UNMETERED
    }

    override fun mediaBytesRead(slotId: Int, prepGen: Long): Long? {
        if (_slots.value[slotId]?.prepGen != prepGen) return null
        return slotPlayers[slotId]?.mediaBytesRead()
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle {
        if (engineReleased.get()) return ReleasedSlotHandle(slotId)
        var created = false
        val slot = synchronized(slotOwnershipLock) {
            if (engineReleased.get()) return ReleasedSlotHandle(slotId)
            slotPlayers[slotId] ?: MpvSlotPlayer(slotId).also { player ->
                created = true
                slotPlayers[slotId] = player
                _slots.update { it + (slotId to PlayerSlotState(slotId = slotId, activeEngineBackend = BACKEND_NAME)) }
            }
        }
        if (created) listeners.forEach { runCatching { it.onPoolChanged() } }
        if (created) synchronized(surfaceBindings) {
            surfaceBindings[slotId]?.let { binding ->
                slot.updateViewportSize(binding.width, binding.height)
                if (binding.hwnd != 0L) slot.attachNativeWindow(binding.hwnd, binding.lifetime)
            }
        }
        if (engineReleased.get()) {
            retireSlot(slotId, slot)?.releaseInternal()
            hotplugMonitor.updateActiveSlots(false)
            return ReleasedSlotHandle(slotId)
        }
        hotplugMonitor.updateActiveSlots(true)
        return slot
    }

    private fun retireSlot(slotId: Int, expected: MpvSlotPlayer? = null): MpvSlotPlayer? =
        synchronized(slotOwnershipLock) {
            val player = slotPlayers[slotId] ?: return@synchronized null
            if (expected != null && player !== expected) return@synchronized null
            slotPlayers.remove(slotId)
            player.retire()
            displayHdrController.onSlotStoppedOrReleasedAsync(slotId)
            _slots.update { it - slotId }
            player
        }

    override fun releaseSlot(slotId: Int) {
        val player = synchronized(slotOwnershipLock) {
            retireSlot(slotId)?.also { retiring.add(it) }
        }
        if (player != null) {
            if (java.awt.EventQueue.isDispatchThread()) {
                // retireSlot already withdrew ownership. Native threads must never be joined on the EDT.
                engineScope.launch { player.releaseInternal() }
            } else {
                player.releaseInternal()
            }
        }
        hotplugMonitor.updateActiveSlots(!engineReleased.get() && slotPlayers.isNotEmpty())
        listeners.forEach {
            runCatching { it.onPoolChanged() }
            runCatching { it.onPlaybackActivityChanged() }
        }
    }

    fun failSlot(
        slotId: Int,
        channelId: String?,
        errorCode: PlaybackErrorCode,
        message: String,
        expectedOwner: PlayerSlotHandle? = null,
    ) {
        if (engineReleased.get()) return
        val slot = slotPlayers[slotId] ?: return
        if (expectedOwner == null || slot === expectedOwner) slot.failWithCode(channelId, errorCode, message)
    }

    override fun supportsSoftwareVideoDecoder(): Boolean = true

    override fun recommendedMaxMultiViewSlots(): Int = 4

    override fun setBackgroundAudioOnly(enabled: Boolean) {
        backgroundAudioOnly = enabled
        displayHdrController.setPresentationVisible(!enabled)
        slotPlayers.values.forEach { it.setVideoRenderPaused(enabled) }
    }

    /** M179: True when [slotId] is actively presenting through a heavyweight Windows HWND surface. */
    fun isUsingNativeWidSurface(slotId: Int): Boolean =
        slotPlayers[slotId]?.isUsingNativeWidSurface() == true

    /** M179: Displays a transient message via libmpv's native OSD without detaching the HWND surface. */
    fun showTransientOsd(slotId: Int, text: String, durationMs: Long = 1_400L) {
        slotPlayers[slotId]?.showTransientOsd(text, durationMs)
    }

    override fun setFocusedAudioSlot(slotId: Int) {
        focusedAudioSlotId = slotId
        slotPlayers.values.forEach { it.syncEffectiveAudioMute() }
    }

    override fun updateCaptionOffsetMs(offsetMs: Long) {
        globalCaptionOffsetMs = offsetMs
        slotPlayers.values.forEach { it.applySubDelayMs(offsetMs) }
    }

    /** M266: Applies visual caption style preferences live across all active libmpv slots. */
    override fun updateCaptionStyle(style: CaptionStylePrefs) {
        val norm = style.normalized()
        globalCaptionStyle = norm
        slotPlayers.values.forEach { it.applyCaptionStyle(norm) }
    }

    /** M248: Updates per-slot Multi-View render resolution and frame pacing cap. */
    override fun updateMultiViewSlotVideoCap(slotId: Int, maxWidth: Int, maxHeight: Int, maxFps: Int) {
        slotPlayers[slotId]?.updateMultiViewCap(maxWidth, maxHeight, maxFps)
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
        releaseAllSlotsAndTransientResources()
        // Keep the engine reusable after backgrounding/mode resets (`HostLifecycleCoordinator.onAppBackgrounded`
        // and `VP1-DSK-07`); final process exit uses [shutdown].
        hotplugMonitor.updateActiveSlots(!engineReleased.get() && slotPlayers.isNotEmpty())
        // Each retiring slot withdrew its own HDR request. Retry outstanding
        // restores without clearing the requests of newly acquired players.
        displayHdrController.onDisplayTopologyChanged()
        listeners.forEach {
            runCatching { it.onPoolChanged() }
            runCatching { it.onPlaybackActivityChanged() }
        }
    }

    /** Final process-exit teardown: releases all slots and permanently closes monitors, HDR controller, and scopes. */
    fun shutdown() {
        synchronized(shutdownLock) {
            if (!engineReleased.compareAndSet(false, true)) return
            synchronized(surfaceBindings) { surfaceBindings.clear() }
            hotplugMonitor.close()
            releaseAllSlotsAndTransientResources()
            displayHdrController.close()
            engineScope.cancel()
        }
        listeners.forEach {
            runCatching { it.onPoolChanged() }
            runCatching { it.onPlaybackActivityChanged() }
        }
    }

    private fun releaseAllSlotsAndTransientResources() {
        // Snapshot jobs and players together. New acquisitions during native
        // teardown must keep their command dispatchers and their proxy sessions.
        val (removedPlayers, oldJobs) = synchronized(slotOwnershipLock) {
            val jobs = engineScope.coroutineContext[Job]?.children?.toList().orEmpty()
            val active = slotPlayers.keys.toList().mapNotNull { id -> retireSlot(id) }
            (active + retiring.toList()) to jobs
        }
        // Tear down all active slots concurrently within a single bounded 5s global shutdown deadline.
        MpvParallelShutdown.releaseAllBounded(
            items = removedPlayers,
            globalDeadlineMs = MpvParallelShutdown.DEFAULT_GLOBAL_SHUTDOWN_DEADLINE_MS,
            threadNamePrefix = "dialbird-mpv-shutdown",
        ) { player, budgetMs ->
            player.releaseInternal(teardownTimeoutMs = budgetMs)
        }
        for (player in removedPlayers) {
            // A bounded shutdown may return while a native handle is still being released.
            player.clearPublishedFrames()
        }
        oldJobs.forEach { it.cancel() }
        val (oldProxy, oldSmbProxy) = synchronized(slotOwnershipLock) {
            if (slotPlayers.isNotEmpty()) return
            synchronized(proxyLock) {
                val owned = ownedPlaybackProxy to plexSmbProxy
                ownedPlaybackProxy = null
                plexSmbProxy = null
                owned
            }
        }
        runCatching { File(paths.cacheDir, cacheSubdirName).deleteRecursively() }
        runCatching { oldProxy?.close() }
        runCatching { oldSmbProxy?.close() }
    }

    override fun addListener(listener: PlaybackEngineListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        listeners.remove(listener)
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

    private data class HdrControllerDispatchKey(
        val active: Boolean,
        val hdrFormat: String,
        val dolbyVisionProfile: Int,
        val hdr10PlusPresent: Boolean,
        val targetHwnd: Long,
    )

    private data class PendingDesktopSeek(
        val openGen: Long,
        val seekSeq: Long,
        val targetMs: Long,
        val requestedAtMs: Long,
        val restartObserved: Boolean = false,
    )

    private inner class MpvSlotPlayer(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        private fun updateSlotState(slotId: Int, transform: (PlayerSlotState) -> PlayerSlotState) {
            synchronized(slotOwnershipLock) {
                if (slotPlayers[slotId] !== this) return
                _slots.update { cur ->
                    val prev = cur[slotId] ?: return@update cur
                    cur + (slotId to transform(prev))
                }
            }
        }

        private fun retireHdrRequest() {
            synchronized(videoFormatMemoLock) { lastHdrDispatchKey = null }
            synchronized(slotOwnershipLock) {
                if (slotPlayers[slotId] === this) displayHdrController.onSlotStoppedOrReleasedAsync(slotId)
            }
        }

        private val released = AtomicBoolean(false)
        private val initLock = Any()
        private val handleLifecycleLock = Any()
        private val surfaceAttachLock = Any()
        private val openGenerationLock = Any()
        private val slotCommandMutex = Mutex()
        private val commandDispatcher = SlotCommandDispatcher(
            scope = engineScope,
            mutex = slotCommandMutex,
            isClosed = { released.get() },
        )
        private val openGeneration = AtomicLong(0L)
        @Volatile private var externalPrepGen: Long = 0L
        @Volatile private var loadedOpenGen: Long = 0L
        private val playlistLock = Any()
        private var requestedEntryId: Long? = null
        @Volatile private var startedEntryId: Long? = null
        @Volatile private var pendingOpenGen: Long = 0L
        @Volatile private var mpvPtr: Pointer? = null
        @Volatile private var instanceStopFlag: AtomicBoolean? = null
        @Volatile private var activeProxySessionUrl: String? = null
        @Volatile private var activeProxyAccount: String? = null
        @Volatile private var activeSmbProxyTargetUrl: String? = null
        private val activeSubtitleProxySessionUrls = CopyOnWriteArrayList<String>()
        @Volatile private var currentMainIsVerifiedLocal: Boolean = false
        @Volatile private var initializedInWidMode: Boolean = false
        @Volatile private var initializedWid: Long = 0L
        private var attachedLifetime: NativeWidLifetime? = null
        private var initializedLifetime: NativeWidLifetime? = null
        @Volatile private var attachedNativeWid: Long = 0L
        private val attachedNativeWidFlow = MutableStateFlow(0L)
        @Volatile private var currentConfig: SlotPlaybackConfig = SlotPlaybackConfig()
        @Volatile private var latestAspectMode: VideoAspectMode = VideoAspectMode.FIT
        @Volatile private var selectedSubtitleCodec: String? = null
        @Volatile private var sidecarToSelect: ExternalSubtitleConfig? = null
        @Volatile private var registeredSidecars = emptyList<MpvTrackController.ResolvedExternalSubtitle>()
        private val compositeOffscreenCaptions: Boolean
            get() = selectedSubtitleCodec != null && !initializedInWidMode && !currentConfig.isMultiView
        @Volatile private var currentRequest: ResolvedPlaybackRequest? = null
        @Volatile private var userVolume: Float = defaultSlotVolume
        @Volatile private var audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        @Volatile var userMuted: Boolean = false
            private set
        @Volatile private var currentSpeed: Float = 1.0f
        @Volatile private var loudnessMode: BroadcastLoudnessMode = globalLoudnessMode
        @Volatile private var renderPaused: Boolean = backgroundAudioOnly
        @Volatile private var isPausedState: Boolean = false
        // Written under openGenerationLock. A pause or play issued while an open is still resolving has no
        // loaded file to act on, so the open reads this instead of the config it was started with.
        @Volatile private var desiredPlayWhenReady: Boolean = true
        @Volatile private var wasPausedForCache: Boolean = false
        private val interlace = MpvInterlaceLatch()
        @Volatile var pictureSettings: DesktopPictureSettings = videoEnhancementConfig.pictureSettings
            private set
        @Volatile private var enhancementConfig: DesktopVideoEnhancementConfig = videoEnhancementConfig

        private val rebufferCounter = AtomicInteger(0)
        private val wasapiFallbackStep = AtomicInteger(0)
        private val wasapiStepPending = AtomicBoolean(false)
        private val lastWasapiStepAtMs = AtomicLong(MpvAudioMatrix.WASAPI_STEP_TIME_UNSET)
        private val audioDeviceReloadGate = AudioDeviceReloadGate()
        @Volatile private var lastObservedDeviceList: String? = null

        @Volatile private var mvCapIntervalNs: Long = MpvRenderPipeline.MULTI_VIEW_MIN_FRAME_INTERVAL_NS
        @Volatile private var nativeVideoW: Int = 0
        @Volatile private var nativeVideoH: Int = 0
        @Volatile private var displayVideoW: Int = 0
        @Volatile private var displayVideoH: Int = 0
        private val videoFormatMemoLock = Any()
        @Volatile private var latchedFpsFloat: Float = 0f
        @Volatile private var lastDimensionsSnapshot: VideoDimensionsSnapshot? = null
        @Volatile private var lastAppliedBt2408: Bt2408WhiteLevelMetadata? = null
        @Volatile private var lastHdrDispatchKey: HdrControllerDispatchKey? = null
        private val sceneMaxLatch = MpvHdrMetadataExtractor.SceneMaxLatch()

        private val seekLock = Any()
        @Volatile private var confirmedPositionMs: Long = 0L
        @Volatile private var pendingSeek: PendingDesktopSeek? = null
        private var nextSeekSeq: Long = 0L
        @Volatile private var dispatchedSeekSeq: Long = 0L
        @Volatile private var cachedTimePosSec: Double = Double.NaN
        @Volatile private var cachedDurationMs: Long = 0L
        @Volatile private var cachedSeekableRangeMs: SeekableRangeMs? = null
        @Volatile private var cachedSeekableRangeGen: Long = -1L
        @Volatile private var lastSeekableRangeSampleMs: Long = Long.MIN_VALUE
        // M44: Gate time-pos / duration updates and getters until MPV_EVENT_START_FILE for loadedOpenGen.
        @Volatile private var positionGen: Long = -1L
        @Volatile private var savedVidBeforeBgAudio: String? = null
        @Volatile private var vidSuppressedForBgAudio: Boolean = false
        @Volatile private var cachedBufferSec: Double = 0.0
        @Volatile private var cachedCacheEndSec: Double = Double.NaN
        @Volatile private var cachedSeekable: Boolean = false
        @Volatile private var firstFrameSeenForGen: Long = -1L
        private val tuneTimingTracker = TuneTimingTracker()

        private val videoProgress = DesktopVideoProgress()
        private val observationEpoch = AtomicLong()
        @Volatile private var videoOutputOwner = Any()
        @Volatile private var lastDrawnFrame = -1L
        @Volatile private var videoTrackGen = -1L
        @Volatile private var playingGen = -1L
        @Volatile private var coreIdle = true
        @Volatile private var audioOnlyGen = -1L
        private val radioProgress = RadioProgress()

        @Volatile private var pendingSmbFallbackUrl: String? = null
        @Volatile private var smbFallbackAttemptedForGen: Boolean = false
        @Volatile private var pendingSmbFallbackResumePosMs: Long? = null
        private val lastObservedHttpError = AtomicReference<Pair<Long, Int>?>(null)
        private var eventThread: Thread? = null

        private val renderPipeline: MpvRenderPipeline = MpvRenderPipeline(
            slotId = slotId,
            preferGlShared = preferGlShared,
            forceSoftwareRender = forceSoftwareRender,
            sharedGlRegistry = sharedGlRegistry,
            frameFlow = frameFlows.getOrPut(slotId) { MutableStateFlow(null) },
            isPoolEmpty = { slotPlayers.isEmpty() },
            isReleased = { released.get() },
            isRenderPaused = { renderPaused },
            isWidMode = { initializedInWidMode },
            isPausedState = { isPausedState },
            isMultiView = { currentConfig.isMultiView },
            multiViewMinFrameIntervalNs = { mvCapIntervalNs },
            currentOpenGeneration = { openGeneration.get() },
            isCurrentMpv = { ptr -> mpvPtr === ptr },
            currentTargetDimensions = ::chooseRenderTargetSize,
            hasNativeVideoDimensions = { nativeVideoW > 0 && nativeVideoH > 0 },
            ensureVideoDimensionsSynced = { mpvPtr?.let(::syncVideoDimensions) },
            onFramePublished = { frame, hasFrame, gen, owner ->
                val videoFrame = hasFrame && videoTrackGen == gen
                val accepted = synchronized(openGenerationLock) {
                    synchronized(slotOwnershipLock) {
                        if (!ownsOutput(gen) || videoOutputOwner !== owner) {
                            false
                        } else {
                            if (videoFrame) frame.outputOwner = owner
                            renderPipeline.publishRenderFrame(frame)
                            true
                        }
                    }
                }
                if (!accepted) frame.release()
                if (accepted && videoFrame) recordFirstVideoOutput(gen)
            },
            currentVideoOutputOwner = { videoOutputOwner },
            onRepeatedFailure = { gen, useSoftware ->
                if (useSoftware) {
                    reinitializeSurfaceModeAsync(recoverGeneration = gen)
                } else {
                    engineScope.launch {
                        slotCommandMutex.withLock {
                            if (ownsOutput(gen) && !initializedInWidMode) {
                                emitOpenError(gen, currentConfig.channelId, "Video output failed. Retry playback.")
                            }
                        }
                    }
                }
            },
        )

        val activeRenderMode: MpvRenderBackendMode
            get() = renderPipeline.activeRenderMode

        fun mediaBytesRead(): Long? = activeProxySessionUrl?.let { activePlaybackProxy?.mediaBytesRead(it) }

        fun interruptVideoObservation() {
            observationEpoch.incrementAndGet()
        }

        fun onFrameDrawn(frame: SlotRenderFrame) {
            if (frame.outputOwner === videoOutputOwner) lastDrawnFrame = frame.frameNumber
        }

        private fun shouldUseNativeWid(
            isMultiView: Boolean = currentConfig.isMultiView,
            wid: Long = attachedNativeWid,
        ): Boolean =
            desktopOsProvider() == DesktopOs.WINDOWS &&
                useCustomGlRender &&
                wid != 0L &&
                !isMultiView

        private fun isSurfaceModeMismatched(wantWid: Boolean, wid: Long): Boolean =
            LibMpvPlaybackEngine.isSurfaceModeMismatched(
                wantWid = wantWid,
                wid = wid,
                initializedInWidMode = initializedInWidMode,
                initializedWid = initializedWid,
            )

        fun attachNativeWindow(hwnd: Long, lifetime: NativeWidLifetime?) {
            if (released.get() || hwnd == 0L) return
            if (attachedNativeWid != hwnd) interruptVideoObservation()
            val shouldReinit = synchronized(surfaceAttachLock) {
                attachedNativeWid = hwnd
                attachedLifetime = lifetime
                attachedNativeWidFlow.value = hwnd
                mpvPtr != null && isSurfaceModeMismatched(shouldUseNativeWid(wid = hwnd), hwnd)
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
                attachedLifetime = null
                attachedNativeWidFlow.value = 0L
                mpvPtr != null && initializedInWidMode
            }
            if (expectedHwnd == 0L || attachedNativeWid == 0L) {
                retireHdrRequest()
            }
            if (didDetach) {
                reinitializeSurfaceModeAsync()
            }
        }

        private fun reinitializeSurfaceModeAsync(recoverGeneration: Long? = null) {
            engineScope.launch {
                if (released.get()) return@launch
                var savedReq: ResolvedPlaybackRequest? = null
                var savedCfg = SlotPlaybackConfig()
                var resumeMs = 0L
                var expectedGen = 0L
                var shouldReopen = false
                var reopenState: InternalReopenState? = null
                slotCommandMutex.withLock {
                    synchronized(initLock) {
                        val (wantWid, widSnapshot) = synchronized(surfaceAttachLock) {
                            val wid = attachedNativeWid
                            shouldUseNativeWid(wid = wid) to wid
                        }
                        val recoverGl = recoverGeneration != null && ownsOutput(recoverGeneration) &&
                            !initializedInWidMode && !wantWid
                        if (!released.get() && mpvPtr != null &&
                            (recoverGl || (recoverGeneration == null && isSurfaceModeMismatched(wantWid, widSnapshot)))
                        ) {
                            synchronized(openGenerationLock) {
                                val req = currentRequest
                                if (req != null && loadedOpenGen == openGeneration.get() &&
                                    (recoverGeneration == null || recoverGeneration == loadedOpenGen)
                                ) {
                                    savedCfg = currentConfig
                                    savedReq = req
                                    expectedGen = openGeneration.get()
                                    shouldReopen = true
                                }
                            }
                            if (shouldReopen) {
                                resumeMs = confirmedPositionMs
                                // M177: Preserve speed and chosen audio/sub/video tracks across surface-mode reopen.
                                reopenState = mpvPtr?.let(::snapshotReopenState)
                            }
                            if (shouldReopen || (!isOpenPending() && initializedInWidMode && !wantWid)) {
                                if (recoverGl) renderPipeline.useSoftwareAfterContextLoss()
                                teardownMpvInstanceLocked(shutdownRenderExecutorAfter = false)
                            }
                        }
                    }
                }
                val reqToReopen = savedReq
                if (shouldReopen && reqToReopen != null && !released.get()) {
                    val resumeCfg = savedCfg.copy(
                        startPositionMs = if (!savedCfg.isLive && resumeMs > 0L) resumeMs else savedCfg.startPositionMs,
                    )
                    openInternal(reqToReopen, resumeCfg, expectedOpenGen = expectedGen, internalReopenState = reopenState)
                }
            }
        }

        private fun ensureInitialized(
            isMultiView: Boolean = currentConfig.isMultiView,
            initialCaBundleFile: File? = null,
        ): Pointer? {
            if (released.get()) return null
            val widFast = attachedNativeWid
            val wantWidFast = shouldUseNativeWid(isMultiView, widFast)
            if (mpvPtr != null && !isSurfaceModeMismatched(wantWidFast, widFast)) {
                return mpvPtr
            }
            synchronized(initLock) {
                if (released.get()) return null
                val (currentWantWid, widSnapshot, lifetime) = synchronized(surfaceAttachLock) {
                    val wid = attachedNativeWid
                    Triple(shouldUseNativeWid(isMultiView, wid), wid, attachedLifetime)
                }
                if (mpvPtr != null) {
                    if (!isSurfaceModeMismatched(currentWantWid, widSnapshot)) return mpvPtr
                    teardownMpvInstanceLocked(shutdownRenderExecutorAfter = false)
                }
                nativeInitHookForTest?.invoke()
                // H21: Ensure LC_NUMERIC=C immediately before mpv_create() (GTK/AWT may restore process locale).
                LibMpvNative.ensureCLocaleNumeric()
                val api = LibMpvNative.api
                val handle = api.mpv_create() ?: throw IllegalStateException("mpv_create returned null")

                val os = desktopOsProvider()
                val useWid = currentWantWid && os == DesktopOs.WINDOWS && widSnapshot != 0L &&
                    lifetime?.tryAcquire() != false
                val ownership = if (useWid) lifetime else null
                try {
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
                                // The offscreen context is WGL, with copied frames, not EGL.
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
                    buildMpvSecurityOptions(caBundleFile = initialCaBundleFile).forEach { (k, v) ->
                        api.mpv_set_option_string(handle, k, v)
                    }
                    MpvAudioMatrix.PLEX_STABILITY_OPTIONS.forEach { (k, v) ->
                        api.mpv_set_option_string(handle, k, v)
                    }

                    val rc = api.mpv_initialize(handle)
                    if (rc < 0) {
                        throw IllegalStateException("mpv_initialize failed ($rc): ${api.mpv_error_string(rc)}")
                    }

                    OBSERVED_MPV_PROPERTIES.forEachIndexed { index, (propName, propFormat) ->
                        api.mpv_observe_property(handle, (index + 1).toLong(), propName, propFormat)
                    }
                    api.mpv_request_log_messages(handle, "warn")
                } catch (failure: Throwable) {
                    runCatching { api.mpv_destroy(handle) }.onSuccess { ownership?.release() }
                    throw failure
                }

                val stopFlag = AtomicBoolean(false)
                synchronized(handleLifecycleLock) {
                    mpvPtr = handle
                    instanceStopFlag = stopFlag
                    initializedInWidMode = useWid
                    initializedWid = if (useWid) widSnapshot else 0L
                    initializedLifetime = ownership
                }
                startEventLoop(handle, stopFlag)
                if (useWid) {
                    renderPipeline.activeRenderMode = MpvRenderBackendMode.WID_GPU_NEXT
                } else if (useCustomGlRender) {
                    if (!renderPipeline.initRenderContextOnRenderThread(handle)) {
                        teardownMpvInstanceLocked(shutdownRenderExecutorAfter = false)
                        if (released.get()) return null
                        throw IllegalStateException("Failed or timed out initializing mpv render context")
                    }
                }
                val surfaceDrifted = synchronized(surfaceAttachLock) {
                    val wid = attachedNativeWid
                    isSurfaceModeMismatched(shouldUseNativeWid(isMultiView, wid), wid)
                }
                if (surfaceDrifted) {
                    reinitializeSurfaceModeAsync()
                }
                return handle
            }
        }

        private inline fun <T> withLiveMpvResult(mpv: Pointer, block: (Pointer) -> T): T? {
            if (released.get()) return null
            return synchronized(handleLifecycleLock) {
                if (released.get() || mpvPtr !== mpv) null else block(mpv)
            }
        }

        private fun dispatchListeners(action: (PlaybackEngineListener) -> Unit) {
            if (released.get() || slotPlayers[slotId] !== this) return
            engineScope.launch {
                if (released.get() || slotPlayers[slotId] !== this@MpvSlotPlayer) return@launch
                listeners.forEach { runCatching { action(it) } }
            }
        }

        private fun attemptWasapiExclusiveStepDown(mpv: Pointer) {
            if (desktopOsProvider() != DesktopOs.WINDOWS || released.get()) return
            val nowMs = System.nanoTime() / 1_000_000L
            val lastStepAt = lastWasapiStepAtMs.get()
            if (lastStepAt != MpvAudioMatrix.WASAPI_STEP_TIME_UNSET && nowMs - lastStepAt < MpvAudioMatrix.WASAPI_STEP_DEBOUNCE_MS) return
            if (!wasapiStepPending.compareAndSet(false, true)) return
            val gen = openGeneration.get()
            val enqueued = commandDispatcher.enqueue {
                try {
                    if (released.get() || openGeneration.get() != gen) return@enqueue
                    synchronized(handleLifecycleLock) {
                        val liveMpv = mpvPtr ?: return@synchronized
                        if (released.get() || openGeneration.get() != gen || liveMpv != mpv) return@synchronized
                        if (currentConfig.isMultiView || loadedOpenGen != gen) return@synchronized
                        val requested = buildDesktopAudioOptions(currentConfig.engineConfig)
                        if (requested["audio-exclusive"] != "yes" && requested["audio-spdif"].isNullOrBlank()) return@synchronized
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
            val generation = openGeneration.get()
            if (!audioDeviceReloadGate.claim(generation, System.nanoTime() / 1_000_000L)) return
            withLiveMpv(expectedGen = generation) { mpv ->
                wasapiFallbackStep.set(0)
                wasapiStepPending.set(false)
                lastWasapiStepAtMs.set(MpvAudioMatrix.WASAPI_STEP_TIME_UNSET)
                if (desktopOsProvider() == DesktopOs.WINDOWS) {
                    applyDesktopAudioOptionsLocked(mpv, currentConfig.engineConfig)
                }
                LibMpvNative.commandAsync(mpv, 0L, "ao-reload")
            }
        }

        private fun ownsOutput(gen: Long): Boolean =
            gen > 0 && gen == loadedOpenGen && gen == openGeneration.get() &&
                !released.get() && !engineReleased.get() && slotPlayers[slotId] === this

        /** True from the moment an open claims its generation until its own loadfile is issued. */
        private fun isOpenPending(): Boolean {
            val gen = openGeneration.get()
            return gen == pendingOpenGen && gen != loadedOpenGen
        }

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

        /** A restart may precede the selected track, dimensions or the first presented frame. */
        private fun checkNativeFirstFrame(mpv: Pointer, gen: Long) {
            if (!initializedInWidMode || firstFrameSeenForGen == gen || playingGen != gen ||
                positionGen != gen || renderPaused || backgroundAudioOnly || !ownsOutput(gen) ||
                initializedWid == 0L || initializedWid != attachedNativeWid ||
                _slots.value[slotId]?.status != SlotPlaybackStatus.READY
            ) return
            if (videoTrackGen != gen) refreshSelectedVideo(mpv, gen)
            if (videoTrackGen != gen) return
            val frameAvailable = withLiveMpvResult(mpv) {
                LibMpvNative.getFlagProp(it, "video-frame-info/interlaced") != null ||
                    LibMpvNative.getDoubleProp(it, "video-pts")?.isFinite() == true
            }
            if (frameAvailable != true) return
            if (nativeVideoW <= 0 || nativeVideoH <= 0) syncVideoDimensions(mpv)
            if (playingGen == gen && attachedNativeWid == initializedWid && mpvPtr === mpv) {
                recordFirstVideoOutput(gen)
            }
        }

        private fun resetTuneTimingLocked(gen: Long) {
            tuneTimingTracker.start(slotId, gen)
        }

        private fun markTuneStage(
            gen: Long,
            stage: TuneTimingStage,
            hasConfirmedVideoDims: Boolean = true,
        ) {
            tuneTimingTracker.mark(slotId, gen, stage, hasConfirmedVideoDims = hasConfirmedVideoDims)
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
            markTuneStage(gen, TuneTimingStage.FIRST_RENDERED_FRAME, hasConfirmedVideoDims = true)
            // A reused libmpv handle can coalesce true → true across consecutive interlaced
            // files. Inspect the first owned frame even when no property event was delivered.
            refreshInterlace(gen)
            dispatchListeners {
                if (ownsOutput(gen) && currentRequest === request) it.onFirstVideoFrame(slotId, request.url)
            }
        }

        private fun refreshInterlace(gen: Long) {
            if (interlace.active(gen) || firstFrameSeenForGen != gen || !ownsOutput(gen)) return
            withLiveMpv(expectedGen = gen) { mpv ->
                if (!ownsOutput(gen) || positionGen != gen || videoTrackGen != gen) return@withLiveMpv
                // Read the current frame instead of accepting a queued flag from a previous file.
                if (interlace.sample(gen) { LibMpvNative.getFlagProp(mpv, "video-frame-info/interlaced") }) {
                    applyVideoFilterAndHdrLocked(mpv, currentConfig.engineConfig)
                }
            }
        }

        private fun observingOutput(gen: Long, epoch: Long): Boolean {
            if (!ownsOutput(gen) || epoch != observationEpoch.get() || playingGen != gen) return false
            val state = _slots.value[slotId] ?: return false
            return state.canObserveVideo(
                visible = focusedSurfaces.containsKey(slotId) && (!initializedInWidMode || attachedNativeWid != 0L),
                activeVideo = videoTrackGen == gen && firstFrameSeenForGen == gen,
                interrupted = coreIdle || isPausedState || renderPaused || backgroundAudioOnly || wasPausedForCache,
            )
        }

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
                !currentConfig.isLive && VideoFrameStallDetector.isNearEnd(confirmedPositionMs, cachedDurationMs) -> null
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
                if (tile) return@launch
                if (observingOutput(gen, epoch)) {
                    val config = currentConfig
                    openInternal(
                        request,
                        if (config.isLive) config else config.copy(startPositionMs = confirmedPositionMs),
                        expectedOpenGen = gen,
                        internalReopenState = snapshotReopenState(mpv),
                    )
                }
            }
        }

        private fun snapshotReopenState(mpv: Pointer): InternalReopenState {
            val sid = withLiveMpvResult(mpv) { LibMpvNative.getStringProp(it, "sid") }?.takeIf { it.isNotBlank() }
            val selected = _slots.value[slotId]?.subtitleTracks?.firstOrNull { it.trackId == sid && it.isExternal }
            val sidecar = selected?.let { track ->
                // mpv can generate a title from the filename and different
                // languages often have the same label. Prefer the actual source.
                val filename = withLiveMpvResult(mpv) {
                    LibMpvNative.getStringProp(it, "track-list/${track.trackIndex}/external-filename")
                }
                val candidates = registeredSidecars.map { it.config }
                val language = MpvTrackList.normalizeLanguageCode(track.language)
                val labeled = candidates.filter { track.rawLabel.isNotBlank() && it.label == track.rawLabel }
                registeredSidecars.singleOrNull { it.mpvTargetUrl == filename }?.config
                    ?: candidates.singleOrNull { track.externalStreamId != null && it.streamId == track.externalStreamId }
                    ?: labeled.singleOrNull()
                    ?: labeled.ifEmpty { candidates }.singleOrNull {
                        language.isNotEmpty() && MpvTrackList.normalizeLanguageCode(it.language) == language
                    }
            }
            return InternalReopenState(
                speed = currentSpeed,
                aid = withLiveMpvResult(mpv) { LibMpvNative.getStringProp(it, "aid") }?.takeIf { it.isNotBlank() },
                // mpv assigns external track IDs again when the sidecars are added.
                sid = if (selected != null) "no" else sid,
                selectedSidecar = sidecar,
                vid = withLiveMpvResult(mpv) {
                    // Background audio turns the live track off, so keep the one that must come back.
                    if (vidSuppressedForBgAudio) savedVidBeforeBgAudio ?: "auto" else LibMpvNative.getStringProp(it, "vid")
                }?.takeIf { it.isNotBlank() },
            )
        }

        private fun resetSeekAndRangeState(clearConfirmed: Boolean = true) {
            synchronized(seekLock) {
                if (clearConfirmed) {
                    confirmedPositionMs = 0L
                    cachedTimePosSec = Double.NaN
                }
                pendingSeek = null
                dispatchedSeekSeq = 0L
                cachedSeekableRangeMs = null
                cachedSeekableRangeGen = -1L
                lastSeekableRangeSampleMs = Long.MIN_VALUE
            }
        }

        private fun activePendingSeekLocked(
            gen: Long,
            nowMs: Long = System.nanoTime() / 1_000_000L,
        ): PendingDesktopSeek? {
            val pending = pendingSeek ?: return null
            if (pending.openGen != gen) {
                pendingSeek = null
                return null
            }
            if (nowMs - pending.requestedAtMs >= PENDING_SEEK_TIMEOUT_MS) {
                pendingSeek = null
                return null
            }
            return pending
        }

        private fun refreshSeekableRange(
            mpv: Pointer,
            gen: Long,
            nowMs: Long,
            force: Boolean = false,
        ) {
            if (!ownsOutput(gen) || positionGen != gen) return
            if (!force && lastSeekableRangeSampleMs != Long.MIN_VALUE &&
                nowMs - lastSeekableRangeSampleMs < SEEKABLE_RANGE_SAMPLE_INTERVAL_MS
            ) {
                return
            }
            lastSeekableRangeSampleMs = nowMs
            val rawJson = withLiveMpvResult(mpv) { LibMpvNative.getStringProp(it, "demuxer-cache-state") }
            if (!ownsOutput(gen) || positionGen != gen) return
            val curSec = cachedTimePosSec.takeIf { it.isFinite() && it >= 0.0 }
                ?: confirmedPositionMs.takeIf { it > 0L }?.let { it / 1000.0 }
            val parsed = LibMpvLiveEdgeMath.parseSeekableRangeSec(rawJson, curSec)
            synchronized(seekLock) {
                if (openGeneration.get() == gen && positionGen == gen) {
                    cachedSeekableRangeMs = parsed?.let { (startSec, endSec) ->
                        SeekableRangeMs(
                            startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L),
                            endMs = (endSec * 1000.0).toLong().coerceAtLeast(0L),
                        )
                    }
                    cachedSeekableRangeGen = gen
                }
            }
        }

        private fun startEventLoop(mpv: Pointer, stopFlag: AtomicBoolean) {
            val thread = Thread {
                val api = LibMpvNative.api
                var nextSampleMs = Long.MIN_VALUE
                var formatGeneration: Long? = null
                var formatDeadlineMs = 0L
                while (!released.get() && !stopFlag.get() && mpvPtr == mpv) {
                    val nowMs = System.nanoTime() / 1_000_000L
                    if (formatGeneration != null && nowMs >= formatDeadlineMs) {
                        if (formatGeneration == openGeneration.get()) syncVideoDimensions(mpv)
                        formatGeneration = null
                    }
                    if (nowMs >= nextSampleMs) {
                        nextSampleMs = nowMs + 1_000L
                        val sampleGen = openGeneration.get()
                        checkNativeFirstFrame(mpv, sampleGen)
                        sampleRadio(mpv, sampleGen)
                        sampleVideoOutput(mpv, nowMs)
                        refreshSeekableRange(mpv, sampleGen, nowMs, force = false)
                    }
                    // P150: Wait up to the next 1 s sampling deadline (4 Hz -> ~1 Hz idle) while mpv_wakeup wakes teardown instantly.
                    val deadline = if (formatGeneration == null) nextSampleMs else minOf(nextSampleMs, formatDeadlineMs)
                    val waitSec = (deadline - System.nanoTime() / 1_000_000L).coerceIn(1L, 1_000L) / 1000.0
                    val ev = api.mpv_wait_event(mpv, waitSec) ?: continue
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
                        LibMpvNative.MPV_EVENT_START_FILE -> {
                            // START_FILE may itself be queued from the outgoing request. loadfile replace
                            // installs the only playlist entry synchronously, before releasing playlistLock.
                            synchronized(playlistLock) {
                                val entry = ev.data?.getLong(0)
                                if (ownsOutput(loadedOpenGen) && (requestedEntryId == null || requestedEntryId == entry)) {
                                    startedEntryId = entry
                                    resetSeekAndRangeState(clearConfirmed = true)
                                    positionGen = loadedOpenGen
                                }
                            }
                        }
                        LibMpvNative.MPV_EVENT_FILE_LOADED -> {
                            val gen = openGeneration.get()
                            // The outgoing file can finish loading while a newer open is still resolving.
                            if (!ownsOutput(gen) || positionGen != gen) continue
                            lastObservedHttpError.set(null)
                            markTuneStage(gen, TuneTimingStage.RESPONSE_HEADERS)
                            markTuneStage(gen, TuneTimingStage.FIRST_PACKET)
                            refreshTracksFromMpv(mpv)
                            applyQueuedExternalSubtitles(mpv, gen)
                            refreshSeekableRange(mpv, gen, System.nanoTime() / 1_000_000L, force = true)
                            val ready = synchronized(openGenerationLock) {
                                if (!ownsOutput(gen)) {
                                    false
                                } else {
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
                                    true
                                }
                            }
                            if (!ready) continue
                            dispatchListeners {
                                if (!ownsOutput(gen)) return@dispatchListeners
                                it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.READY)
                                it.onPlaybackActivityChanged()
                            }
                            if (!initializedInWidMode && firstFrameSeenForGen != gen && !released.get()) {
                                renderPipeline.requestInitialFrameDrain()
                            }
                        }
                        LibMpvNative.MPV_EVENT_VIDEO_RECONFIG -> {
                            interruptVideoObservation()
                            refreshSelectedVideo(mpv, openGeneration.get())
                            syncVideoDimensions(mpv)
                            checkNativeFirstFrame(mpv, openGeneration.get())
                            if (isPausedState) {
                                renderPipeline.triggerPausedFrameDrain()
                            }
                        }
                        LibMpvNative.MPV_EVENT_SEEK -> {
                            renderPipeline.invalidateReadback()
                            playingGen = -1L
                            interruptVideoObservation()
                            if (isPausedState) {
                                renderPipeline.triggerPausedFrameDrain()
                            }
                        }
                        LibMpvNative.MPV_EVENT_PLAYBACK_RESTART -> {
                            val gen = openGeneration.get()
                            if (!ownsOutput(gen) || positionGen != gen) continue
                            renderPipeline.invalidateReadback()
                            playingGen = gen
                            refreshSelectedVideo(mpv, gen)
                            val reportedTimeSec = withLiveMpvResult(mpv) { LibMpvNative.getDoubleProp(it, "time-pos") }
                                ?.takeIf { it.isFinite() && it >= 0.0 }
                            var completedSeekPosMs: Long? = null
                            synchronized(seekLock) {
                                val pending = activePendingSeekLocked(gen)
                                if (pending != null) {
                                    val supersededByNewerSeek = dispatchedSeekSeq in 1L until pending.seekSeq
                                    if (!supersededByNewerSeek) {
                                        if (reportedTimeSec != null) {
                                            val posMs = (reportedTimeSec * 1000.0).toLong().coerceAtLeast(0L)
                                            confirmedPositionMs = posMs
                                            cachedTimePosSec = reportedTimeSec
                                            pendingSeek = null
                                            completedSeekPosMs = posMs
                                        } else {
                                            pendingSeek = pending.copy(restartObserved = true)
                                        }
                                    }
                                }
                            }
                            refreshSeekableRange(mpv, gen, System.nanoTime() / 1_000_000L, force = true)
                            val hasDims = nativeVideoW > 0 && nativeVideoH > 0
                            markTuneStage(gen, TuneTimingStage.FIRST_KEYFRAME, hasConfirmedVideoDims = hasDims)
                            markTuneStage(gen, TuneTimingStage.FIRST_DECODED_FRAME, hasConfirmedVideoDims = hasDims)
                            updateSlotState(slotId) { st ->
                                st.copy(
                                    isBuffering = false,
                                    isConnecting = false,
                                    status = if (st.hasMediaItem) SlotPlaybackStatus.READY else st.status,
                                )
                            }
                            completedSeekPosMs?.let { settledPos ->
                                dispatchListeners {
                                    if (ownsOutput(gen)) it.onSeekCompleted(slotId, settledPos)
                                }
                            }
                            checkNativeFirstFrame(mpv, gen)
                            if (isPausedState) {
                                renderPipeline.triggerPausedFrameDrain()
                            }
                        }
                        LibMpvNative.MPV_EVENT_END_FILE -> handleEndFileEvent(mpv, api, ev)
                        LibMpvNative.MPV_EVENT_PROPERTY_CHANGE -> {
                            ev.data?.let { p ->
                                val property = MpvEventProperty.ByReference(p)
                                if (property.name in VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES &&
                                    property.name !in MpvHdrMetadataExtractor.SCENE_MAX_PROPERTIES
                                ) {
                                    // Drain geometry and color changes for one frame, without starving continuous streams.
                                    val gen = openGeneration.get()
                                    if (formatGeneration != gen) formatDeadlineMs = System.nanoTime() / 1_000_000L + 16
                                    formatGeneration = gen
                                } else {
                                    handlePropertyEvent(mpv, property)
                                }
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

        private fun handleEndFileEvent(mpv: Pointer, api: LibMpvApi, ev: MpvEvent) {
            val endFile = ev.data?.let { MpvEventEndFile(it) } ?: return
            val reason = endFile.reason
            val err = endFile.error
            val (eventGen, fallbackUrl, savedReq) = synchronized(openGenerationLock) {
                val g = openGeneration.get()
                val req = currentRequest
                if (released.get() || req == null || g <= 0L || g != loadedOpenGen || positionGen != g ||
                    startedEntryId != endFile.playlistEntryId
                ) {
                    Triple(-1L, null, null)
                } else {
                    playingGen = -1L
                    interruptVideoObservation()
                    startedEntryId = null
                    Triple(g, pendingSmbFallbackUrl, req)
                }
            }
            if (eventGen <= 0L || savedReq == null) return
            if (reason == LibMpvNative.MPV_END_FILE_REASON_ERROR || err < 0) {
                val gen = eventGen
                if (!fallbackUrl.isNullOrBlank() && !smbFallbackAttemptedForGen && !released.get()) {
                    smbFallbackAttemptedForGen = true
                    pendingSmbFallbackUrl = null
                    val resumeMs = confirmedPositionMs.takeIf { positionGen == gen && it > 0L } ?: pendingSmbFallbackResumePosMs
                    val fallbackReopenState = snapshotReopenState(mpv)
                    val fallbackReq = savedReq.copy(
                        url = fallbackUrl,
                        headers = MpvSlotSecurity.stripSmbFallbackHeader(savedReq.headers),
                        resolvePortalLink = null,
                        resolvePortalLinkSuspend = null,
                    )
                    val fallbackCfg = currentConfig.copy(startPositionMs = resumeMs, playWhenReady = desiredPlayWhenReady)
                    engineScope.launch {
                        if (!released.get() && openGeneration.get() == gen) {
                            openInternal(fallbackReq, fallbackCfg, expectedOpenGen = gen, internalReopenState = fallbackReopenState)
                        }
                    }
                    return
                }
                val logHttpCode = lastObservedHttpError.get()?.takeIf { it.first == gen }?.second
                val proxyFailure = activeProxySessionUrl?.let { proxyUrl ->
                    runCatching { activePlaybackProxy?.lastFailureForSession(proxyUrl) }.getOrNull()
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
                        resetSeekAndRangeState(clearConfirmed = false)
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
                        // Publish the terminal state before retiring the request so
                        // a concurrent video observation cannot turn HDR back on.
                        retireHdrRequest()
                        true
                    }
                }
                if (committedError) {
                    val evt = SlotErrorEvent(
                        errorCode = attribution.errorCode,
                        rawErrorCode = err,
                        localizedMessage = errMsg,
                        httpStatusCode = httpCode,
                        retryAfterHeader = attribution.retryAfterHeader,
                        isTransientTransportError = proxyFailure?.proxyKind ==
                            OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE,
                        emptyHttpResponse = proxyFailure == null && httpCode == null &&
                            activeProxySessionUrl?.let { activePlaybackProxy?.emptyHttpResponse(it) } == true,
                        transportErrorMessage = attribution.transportErrorMessage,
                        isBlockedByNetworkPolicy = attribution.isBlockedByNetworkPolicy,
                        isUnrecognizedFormat = err == LibMpvNative.MPV_ERROR_UNKNOWN_FORMAT &&
                            httpCode == null && proxyFailure == null && !currentConfig.isLive,
                    )
                    dispatchListeners {
                        if (!ownsOutput(gen) || currentRequest !== savedReq) return@dispatchListeners
                        it.onSlotError(slotId, evt)
                        it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR)
                    }
                }
            } else if (reason == LibMpvNative.MPV_END_FILE_REASON_EOF) {
                val committedEnd = synchronized(openGenerationLock) {
                    if (released.get() || openGeneration.get() != eventGen || currentRequest !== savedReq) {
                        false
                    } else {
                        resetSeekAndRangeState(clearConfirmed = false)
                        updateSlotState(slotId) { st ->
                            st.copy(
                                status = SlotPlaybackStatus.ENDED,
                                isPlaying = false,
                                isBuffering = false,
                            )
                        }
                        retireHdrRequest()
                        true
                    }
                }
                if (committedEnd) {
                    dispatchListeners {
                        if (!ownsOutput(eventGen) || currentRequest !== savedReq) return@dispatchListeners
                        it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ENDED)
                        it.onStreamEnded(slotId)
                        it.onPlaybackActivityChanged()
                    }
                }
            }
        }

        private fun handlePropertyEvent(mpv: Pointer, prop: MpvEventProperty) {
            if (released.get()) return
            val name = prop.name ?: return
            if (name in MpvHdrMetadataExtractor.SCENE_MAX_PROPERTIES) {
                val sceneVal = if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    prop.data?.getDouble(0)
                } else {
                    null
                }
                if (sceneMaxLatch.onComponentUpdate(name, sceneVal, openGeneration.get())) {
                    syncVideoDimensions(mpv)
                }
                return
            }
            val data = prop.data ?: return
            when (name) {
                "pause" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    val paused = data.getInt(0) != 0
                    if (isPausedState != paused) interruptVideoObservation()
                    isPausedState = paused
                    renderPipeline.setImmediateReadbackMode(paused)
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
                        dispatchListeners { listener ->
                            val cur = _slots.value[slotId]
                            if (cur != null && isCacheBufferingDispatchable(cur)) {
                                listener.onPlaybackStatusChanged(slotId, cur.status)
                            }
                            listener.onPlaybackActivityChanged()
                        }
                    }
                    if (prevBuf && !bufFlag) {
                        renderPipeline.triggerPausedFrameDrain()
                    }
                }
                "time-pos" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    val curGen = openGeneration.get()
                    if (positionGen == curGen && loadedOpenGen == curGen) {
                        val sec = data.getDouble(0)
                        if (sec.isFinite() && sec >= 0.0) {
                            val posMs = (sec * 1000.0).toLong().coerceAtLeast(0L)
                            val nowMs = System.nanoTime() / 1_000_000L
                            var completedSeekPosMs: Long? = null
                            synchronized(seekLock) {
                                val pending = activePendingSeekLocked(curGen, nowMs)
                                if (pending != null) {
                                    if (pending.restartObserved) {
                                        confirmedPositionMs = posMs
                                        cachedTimePosSec = sec
                                        pendingSeek = null
                                        completedSeekPosMs = posMs
                                    }
                                    // Else ignore stale pre-seek time-pos samples until PLAYBACK_RESTART settles.
                                } else {
                                    confirmedPositionMs = posMs
                                    cachedTimePosSec = sec
                                }
                            }
                            completedSeekPosMs?.let { settledPos ->
                                dispatchListeners {
                                    if (ownsOutput(curGen)) it.onSeekCompleted(slotId, settledPos)
                                }
                            }
                        }
                    }
                }
                "duration" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    val curGen = openGeneration.get()
                    if (positionGen == curGen && loadedOpenGen == curGen) {
                        cachedDurationMs = (data.getDouble(0) * 1000.0).toLong().coerceAtLeast(0L)
                    }
                }
                "demuxer-cache-duration" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    val curGen = openGeneration.get()
                    cachedBufferSec = data.getDouble(0).coerceAtLeast(0.0)
                    if (cachedBufferSec > 0.0 && ownsOutput(curGen) && positionGen == curGen) {
                        markTuneStage(curGen, TuneTimingStage.RESPONSE_HEADERS)
                        markTuneStage(curGen, TuneTimingStage.FIRST_PACKET)
                    }
                }
                "demuxer-cache-time" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    val endSec = data.getDouble(0)
                    if (endSec.isFinite() && endSec >= 0.0) {
                        val curGen = openGeneration.get()
                        cachedCacheEndSec = endSec
                        if (endSec > 0.0 && ownsOutput(curGen) && positionGen == curGen) {
                            markTuneStage(curGen, TuneTimingStage.RESPONSE_HEADERS)
                            markTuneStage(curGen, TuneTimingStage.FIRST_PACKET)
                        }
                    }
                }
                "seekable" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG) {
                    val seekable = data.getInt(0) != 0
                    cachedSeekable = seekable
                    updateSlotState(slotId) { st -> st.copy(isSeekable = seekable) }
                    dispatchListeners { it.onSeekableChanged(slotId, seekable) }
                }
                "estimated-vf-fps" -> if (prop.format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    val fps = data.getDouble(0).toFloat()
                    var updatedSnap: VideoDimensionsSnapshot? = null
                    var needInitialSync = false
                    synchronized(videoFormatMemoLock) {
                        if (!shouldAcceptFpsUpdate(latchedFpsFloat, fps)) return
                        latchedFpsFloat = fps
                        val prevSnap = lastDimensionsSnapshot
                        if (prevSnap != null && prevSnap.width > 0 && prevSnap.height > 0) {
                            updatedSnap = prevSnap.copy(fpsFloat = fps)
                            lastDimensionsSnapshot = updatedSnap
                        } else {
                            needInitialSync = true
                        }
                    }
                    val snap = updatedSnap
                    if (snap != null) {
                        val roundedFps = fps.roundToInt()
                        val gen = openGeneration.get()
                        updateSlotState(slotId) { st ->
                            if (st.videoFpsFloat == fps && st.videoFps == roundedFps) st
                            else st.copy(videoFpsFloat = fps, videoFps = roundedFps)
                        }
                        dispatchListeners {
                            if (openGeneration.get() != gen) return@dispatchListeners
                            it.onVideoFormatChanged(
                                slotId = slotId,
                                width = snap.width,
                                height = snap.height,
                                fps = roundedFps,
                                fpsFloat = fps,
                                displayAspectRatio = snap.aspect,
                                hdrFormat = snap.classified.hdrFormat,
                            )
                        }
                    } else if (needInitialSync) {
                        syncVideoDimensions(mpv)
                    }
                }
                "video-frame-info/interlaced" -> if (prop.format == LibMpvNative.MPV_FORMAT_FLAG && data.getInt(0) != 0) {
                    refreshInterlace(openGeneration.get())
                }
                "audio-device-list" -> if (prop.format == LibMpvNative.MPV_FORMAT_STRING) {
                    val devJson = data.getPointer(0)?.getString(0, "UTF-8")
                    val prev = lastObservedDeviceList
                    lastObservedDeviceList = devJson
                    if (prev != null && devJson != null && prev != devJson) {
                        handleAudioDeviceHotplug()
                    }
                }
                "track-list/count", "sid" -> refreshTracksFromMpv(mpv)
            }
        }

        private fun readClassifiedStreamFormatsLocked(liveMpv: Pointer, aspect: Float): ClassifiedStreamFormats {
            val selectedTitle = _slots.value[slotId]?.audioTracks?.firstOrNull { it.isSelected }?.rawLabel
            return MpvHdrMetadataExtractor.readClassifiedStreamFormatsLocked(liveMpv, aspect, selectedTitle)
        }

        private fun syncVideoDimensions(mpv: Pointer) {
            val generation = openGeneration.get()
            val snap = withLiveMpvResult(mpv) { liveMpv ->
                val w = LibMpvNative.getIntProp(liveMpv, "width")?.toInt() ?: 0
                val h = LibMpvNative.getIntProp(liveMpv, "height")?.toInt() ?: 0
                if (w <= 0 || h <= 0) return@withLiveMpvResult null
                val rawFpsFloat = (LibMpvNative.getDoubleProp(liveMpv, "estimated-vf-fps")
                    ?: LibMpvNative.getDoubleProp(liveMpv, "container-fps")
                    ?: 0.0).toFloat()
                val prevLatchedFps = latchedFpsFloat
                val fpsFloat = when {
                    !rawFpsFloat.isFinite() || rawFpsFloat <= 0f -> prevLatchedFps
                    shouldAcceptFpsUpdate(prevLatchedFps, rawFpsFloat) -> rawFpsFloat
                    else -> prevLatchedFps
                }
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
            if (ownsOutput(generation) && positionGen == generation) {
                markTuneStage(generation, TuneTimingStage.FIRST_KEYFRAME, hasConfirmedVideoDims = true)
                markTuneStage(generation, TuneTimingStage.FIRST_DECODED_FRAME, hasConfirmedVideoDims = true)
            }

            val classified = snap.classified
            val isHdr = WindowsDisplayHdrController.isHdrPlaybackActive(classified.hdrFormat, classified.dolbyVisionProfile)
            val bt2408 = WindowsDisplayHdrController.computeBt2408WhiteLevelMetadata(
                isHdr = isHdr && isUsingNativeWidSurface(),
                pgsHdrBrightnessPercent = currentConfig.engineConfig.clampedPgsHdrBrightnessPercent,
            )
            val currentWid = attachedNativeWid
            val isHdrPresentationSurface = initializedInWidMode &&
                activeRenderMode == MpvRenderBackendMode.WID_GPU_NEXT &&
                currentWid != 0L
            val hdrKey = if (enhancementConfig.autoDisplayHdrToggle && isHdrPresentationSurface) {
                HdrControllerDispatchKey(
                    active = true,
                    hdrFormat = classified.hdrFormat,
                    dolbyVisionProfile = classified.dolbyVisionProfile,
                    hdr10PlusPresent = classified.hdr10PlusPresent,
                    targetHwnd = currentWid,
                )
            } else {
                HdrControllerDispatchKey(
                    active = false,
                    hdrFormat = "SDR",
                    dolbyVisionProfile = 0,
                    hdr10PlusPresent = false,
                    targetHwnd = 0L,
                )
            }

            // M257: Skip HDR controller dispatch until transfer function is known (avoid HDR -> SDR -> HDR flicker on zap).
            val unknownTransferPreFrame = !classified.transferKnown &&
                classified.dolbyVisionProfile == 0 &&
                classified.hdrFormat != "Dolby Vision"
            val snapChanged: Boolean
            val bt2408Changed: Boolean
            synchronized(videoFormatMemoLock) {
                if (snap.fpsFloat > 0f && shouldAcceptFpsUpdate(latchedFpsFloat, snap.fpsFloat)) {
                    latchedFpsFloat = snap.fpsFloat
                }
                snapChanged = snap != lastDimensionsSnapshot
                if (snapChanged) {
                    lastDimensionsSnapshot = snap
                }
                bt2408Changed = bt2408 != lastAppliedBt2408
                if (bt2408Changed) {
                    lastAppliedBt2408 = bt2408
                }
            }

            if (snapChanged) {
                displayVideoW = snap.displayWidth
                displayVideoH = snap.displayHeight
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
                // Positive native dimensions let the renderer announce the first frame.
                // Publish the slot's format before making that signal visible to it.
                nativeVideoW = snap.width
                nativeVideoH = snap.height
            }

            if (bt2408Changed) {
                val gen = openGeneration.get()
                withLiveMpv(expectedGen = gen) { liveMpv ->
                    applyCaptionStyleLocked(liveMpv, globalCaptionStyle, bt2408)
                }
            }

            // Offload DisplayConfigSetDeviceInfo to the coalesced HDR worker so mpv event/render threads never stall.
            if (!unknownTransferPreFrame) synchronized(slotOwnershipLock) {
                val status = _slots.value[slotId]?.status
                if (!ownsOutput(generation) || audioOnlyGen == generation ||
                    status == SlotPlaybackStatus.ENDED || status == SlotPlaybackStatus.ERROR ||
                    hdrKey == lastHdrDispatchKey || (hdrKey.active && hdrKey.targetHwnd != attachedNativeWid)
                ) return@synchronized
                // Only a delivered request can suppress a subsequent observation.
                lastHdrDispatchKey = hdrKey
                if (hdrKey.active) {
                    displayHdrController.onSlotFormatChangedAsync(
                        slotId = slotId,
                        hdrFormat = classified.hdrFormat,
                        dolbyVisionProfile = classified.dolbyVisionProfile,
                        hdr10PlusPresent = classified.hdr10PlusPresent,
                        targetHwnd = hdrKey.targetHwnd,
                    )
                } else {
                    displayHdrController.onSlotStoppedOrReleasedAsync(slotId)
                }
            }

            if (snapChanged) {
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
        }

        private fun refreshTracksFromMpv(mpv: Pointer) {
            // Until loadfile, mpv still lists the outgoing file's tracks.
            if (isOpenPending()) return
            val generation = openGeneration.get()
            val arr = withLiveMpvResult(mpv) { handle ->
                MpvTrackList.read { name -> LibMpvNative.getStringProp(handle, name) }
            } ?: return
            val parsed = MpvTrackController.parseTrackList(arr, currentConfig.activeSubtitles)
            // A direct ASS/PGS to text switch changes projection even when sid never becomes "no".
            val codec = parsed.subtitleTracks.firstOrNull { it.isSelected }?.mimeType
            if (codec != selectedSubtitleCodec) {
                withLiveMpvResult(mpv) { handle ->
                    if (!ownsOutput(generation) || isOpenPending()) return@withLiveMpvResult
                    selectedSubtitleCodec = codec
                    applyAspectModeLocked(handle, latestAspectMode)
                    renderPipeline.invalidateReadback()
                    renderPipeline.triggerPausedFrameDrain()
                }
            }
            val lostAudioOnlyStatus = synchronized(slotOwnershipLock) {
                if (!ownsOutput(generation)) return
                val wasAudioOnly = audioOnlyGen == generation
                audioOnlyGen = if (parsed.audioOnly) generation else -1L
                if (parsed.audioOnly && positionGen == generation) retireHdrRequest()
                wasAudioOnly && !parsed.audioOnly && arr.isNotEmpty()
            }
            if (lostAudioOnlyStatus) syncVideoDimensions(mpv)
            updateSlotState(slotId) { st ->
                st.copy(
                    audioTracks = parsed.audioTracks,
                    subtitleTracks = parsed.subtitleTracks,
                    isRadio = st.isRadio && parsed.audioOnly,
                )
            }
            dispatchListeners { it.onTracksChanged(slotId) }
        }

        private fun applyQueuedExternalSubtitles(mpv: Pointer, expectedGen: Long) {
            val subs = currentConfig.activeSubtitles
            if (subs.isEmpty()) return
            val req = currentRequest
            val mainVerifiedLocal = currentMainIsVerifiedLocal
            engineScope.launch {
                MpvTrackController.registerAndCommitExternalSubtitles(
                    subs = subs,
                    request = req,
                    mainVerifiedLocal = mainVerifiedLocal,
                    plexConfig = plexConfigProvider?.invoke(),
                    isStale = { released.get() || openGeneration.get() != expectedGen },
                    isVerifiedLocalFile = ::isVerifiedLocalFileForEngine,
                    registerHttpSubtitleSession = { targetUrl, userAgent, headers, allowPrivateLan, verifyHost ->
                        val proxy = getOrCreatePlaybackProxy()
                        proxy.registerExternalSubtitleSession(
                            targetUrl = targetUrl,
                            userAgent = userAgent,
                            headers = headers,
                            allowPrivateLan = allowPrivateLan,
                            verifyHost = verifyHost,
                        )
                    },
                    unregisterProxySession = { proxyUrl ->
                        activePlaybackProxy?.unregisterSession(proxyUrl)
                    },
                    slotCommandMutex = slotCommandMutex,
                    commitToMpv = { resolvedSubs ->
                        // M151: Track all subtitle sessions upfront and issue async sub-add without blocking locks on network I/O.
                        val registeredAll = synchronized(handleLifecycleLock) {
                            if (released.get() || openGeneration.get() != expectedGen || mpvPtr !== mpv) {
                                false
                            } else {
                                registeredSidecars = resolvedSubs.toList()
                                for (entry in resolvedSubs) {
                                    entry.proxySessionUrl?.let(activeSubtitleProxySessionUrls::add)
                                }
                                true
                            }
                        }
                        if (!registeredAll) {
                            false
                        } else {
                            for (entry in resolvedSubs) {
                                val cleanLabel = LibMpvNative.stripCrlfAndControl(entry.config.label)
                                val cleanLang = LibMpvNative.stripCrlfAndControl(entry.config.language)
                                synchronized(handleLifecycleLock) {
                                    if (!released.get() && openGeneration.get() == expectedGen && mpvPtr === mpv) {
                                        val flag = if (entry.config == sidecarToSelect) "select" else "auto"
                                        LibMpvNative.commandAsync(mpv, 0L, "sub-add", entry.mpvTargetUrl, flag, cleanLabel, cleanLang)
                                    }
                                }
                            }
                            true
                        }
                    },
                )
            }
        }

        private fun chooseRenderTargetSize(): Pair<Int, Int> {
            val (viewportW, viewportH) = renderPipeline.viewport.applied
            val (mvCapW, mvCapH) = renderPipeline.multiViewCap.applied
            if (compositeOffscreenCaptions) {
                MpvRenderPipeline.captionTargetSize(viewportW, viewportH, latestAspectMode)?.let { return it }
            }
            val dw = displayVideoW
            val dh = displayVideoH
            return computeRenderTargetSize(
                viewportW = viewportW,
                viewportH = viewportH,
                videoW = if (dw > 0 && dh > 0) dw else nativeVideoW,
                videoH = if (dw > 0 && dh > 0) dh else nativeVideoH,
                isMultiView = currentConfig.isMultiView,
                maxMultiViewW = mvCapW,
                maxMultiViewH = mvCapH,
                aspectMode = latestAspectMode,
            )
        }

        private fun emitOpenError(
            gen: Long,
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
            synchronized(openGenerationLock) {
                if (released.get() || openGeneration.get() != gen) return
                loadedOpenGen = 0L
                pendingOpenGen = 0L
                positionGen = 0L
                currentRequest = null
                pendingSmbFallbackUrl = null
                firstFrameSeenForGen = -1L
                retireHdrRequest()
                resetSeekAndRangeState(clearConfirmed = true)
                cachedDurationMs = 0L
                unregisterAllProxySessions()
                clearPublishedFrames()
                withLiveMpv(expectedGen = gen) { mpv -> LibMpvNative.command(mpv, "stop") }
                updateSlotState(slotId) {
                    PlayerSlotState(
                        slotId = slotId,
                        channelId = channelId,
                        prepGen = externalPrepGen,
                        // Recovery and its error message only run while playback is wanted.
                        playWhenReady = desiredPlayWhenReady,
                        isLive = currentConfig.isLive,
                        isMultiView = currentConfig.isMultiView,
                        format = currentConfig.forcedFormat,
                        backupDnsAttempted = currentConfig.backupDnsAttempted,
                        formatFlipAttempted = it.formatFlipAttempted,
                        status = SlotPlaybackStatus.ERROR,
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                        errorMessage = evt.localizedMessage,
                    )
                }
            }
            dispatchListeners {
                it.onSlotError(slotId, evt)
                it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.ERROR)
            }
        }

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
                runCatching { activePlaybackProxy?.unregisterSession(proxyUrl) }
                activeProxyAccount?.let(ViewerTransport::viewerClosed)
            }
            activeProxySessionUrl = null
            activeProxyAccount = null
            activeSmbProxyTargetUrl?.let { smbUrl ->
                runCatching { plexSmbProxy?.revokeUrl(smbUrl) }
            }
            activeSmbProxyTargetUrl = null
            registeredSidecars = emptyList()
            val subUrls = ArrayList(activeSubtitleProxySessionUrls)
            activeSubtitleProxySessionUrls.clear()
            for (subProxyUrl in subUrls) {
                runCatching { activePlaybackProxy?.unregisterSession(subProxyUrl) }
            }
        }

        private fun isVerifiedLocalFileForEngine(rawUrl: String): Boolean {
            val allowedRoots = buildList {
                add(paths.recordingsDir)
                add(paths.downloadsDir)
                addAll(paths.asDesktopPaths().legacyMediaDirsForPlayback())
                runCatching { extraAllowedLocalRootsProvider() }.getOrNull()?.let(::addAll)
            }
            return MpvSlotSecurity.isVerifiedLocalFile(
                rawUrl = rawUrl,
                allowedRoots = allowedRoots,
                isConfiguredLanSmbHost = ::isConfiguredLanSmbHost,
            )
        }

        private fun isConfiguredLanSmbHost(host: String): Boolean =
            MpvSlotSecurity.isConfiguredLanSmbHost(
                host = host,
                plexConfig = plexConfigProvider?.invoke(),
                fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider?.invoke(),
            )

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {

            openInternal(request, config, expectedOpenGen = null)
        }

        private suspend fun openInternal(
            request: ResolvedPlaybackRequest,
            config: SlotPlaybackConfig,
            expectedOpenGen: Long?,
            internalReopenState: InternalReopenState? = null,
        ) {
            if (released.get()) return
            val gen = synchronized(openGenerationLock) {
                if (released.get()) return
                if (expectedOpenGen == null) {
                    val next = openGeneration.incrementAndGet()
                    externalPrepGen = next
                    pendingOpenGen = next
                    resetTuneTimingLocked(next)
                    latestAspectMode = config.aspectMode
                    currentConfig = config
                    desiredPlayWhenReady = config.playWhenReady
                    updateSlotState(slotId) {
                        it.copy(channelId = config.channelId, isLive = config.isLive,
                            isMultiView = config.isMultiView, playWhenReady = config.playWhenReady,
                            formatFlipAttempted = it.formatFlipAttempted && it.channelId == config.channelId)
                    }
                    next
                } else {
                    if (!openGeneration.compareAndSet(expectedOpenGen, expectedOpenGen + 1L)) {
                        return
                    }
                    // A reopen keeps desiredPlayWhenReady: the user may have paused or resumed since the snapshot.
                    val nextGen = expectedOpenGen + 1L
                    pendingOpenGen = nextGen
                    resetTuneTimingLocked(nextGen)
                    nextGen
                }
            }
            renderPipeline.cancelIdleBufferReclaim()
            val hasPortalResolver = request.resolvePortalLink != null || request.resolvePortalLinkSuspend != null
            val resolvedReq = if (hasPortalResolver) {
                val materialized = try {
                    withContext(Dispatchers.IO) { request.materializeAsync() }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    null
                }
                if (released.get() || openGeneration.get() != gen) return
                if (materialized == null || materialized.url.isBlank()) {
                    emitOpenError(gen, config.channelId, "Portal failed to provide stream URL.")
                    return
                }
                materialized.copy(resolvePortalLink = null, resolvePortalLinkSuspend = null)
            } else {
                request
            }
            if (released.get() || openGeneration.get() != gen) return
            // A disconnected Windows share can block File.isDirectory beyond coroutine cancellation.
            // Keep the OS probe outside the command queue and bound how long an open waits for it.
            val isSmbTarget = isPlexSmbUri(resolvedReq.url)
            val route = if (isSmbTarget && resolvedReq.allowPrivateLan) {
                MpvSlotSecurity.routePlexSmbForOs(
                    plexSmbUrl = resolvedReq.url,
                    plexConfig = plexConfigProvider?.invoke(),
                    fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider?.invoke(),
                    os = desktopOsProvider(),
                )
            } else null
            val uncDirectory = if (route is MpvSlotSecurity.PlexSmbPlaybackRoute.WindowsUnc) {
                val probe = engineScope.async(Dispatchers.IO) { runCatching { File(route.uncPath).isDirectory }.getOrNull() }
                try {
                    withTimeoutOrNull(2_000L) { probe.await() }
                } finally {
                    probe.cancel()
                }
            } else false

            slotCommandMutex.withLock {
                if (released.get() || openGeneration.get() != gen) return@withLock

                val initialVerifiedLocal = !hasPortalResolver && isVerifiedLocalFileForEngine(resolvedReq.url)
                if (!isAllowedPlaybackUrl(resolvedReq.url, isVerifiedLocalFile = initialVerifiedLocal)) {
                    emitOpenError(gen, config.channelId, "Blocked playback URL scheme.")
                    return@withLock
                }
                val drmPlan = resolveDesktopDrmPlan(resolvedReq.drmConfig)
                if (drmPlan is DesktopDrmPlan.Unsupported) {
                    emitOpenError(gen, config.channelId, "DRM not supported on Desktop (${drmPlan.reason}).", drmUnsupported = true)
                    return@withLock
                }
                val drmDemuxerLavfOpts = (drmPlan as? DesktopDrmPlan.ClearKey)?.demuxerLavfOptions.orEmpty()
                val smbFallbackUrl = MpvSlotSecurity.extractSmbFallbackHeader(resolvedReq.headers)
                if (smbFallbackUrl != null && !isAllowedPlaybackUrl(smbFallbackUrl, isVerifiedLocalFile = false)) {
                    emitOpenError(gen, config.channelId, "Blocked fallback playback URL scheme.")
                    return@withLock
                }
                val outboundHeaders = MpvSlotSecurity.stripSmbFallbackHeader(resolvedReq.headers)
                var loadTargetUrl: String
                val verifyHost: String?
                val targetVerifiedLocal: Boolean
                val nextPendingSmbFallbackUrl: String?
                val nextSmbFallbackAttempted: Boolean
                val nextPendingSmbFallbackResumePosMs: Long?
                var pendingSmbProxyTarget: MpvSlotSecurity.ResolvedPlexSmbTarget? = null
                if (isSmbTarget && !resolvedReq.allowPrivateLan) {
                    emitOpenError(gen, config.channelId, "Private LAN playback is disabled.")
                    return@withLock
                }
                if (isSmbTarget) {
                    when (route) {
                        is MpvSlotSecurity.PlexSmbPlaybackRoute.WindowsUnc -> {
                            if (uncDirectory != false) {
                                if (!smbFallbackUrl.isNullOrBlank()) {
                                    val (rewritten, vh) = rewritePlexDirectForMpv(smbFallbackUrl)
                                    loadTargetUrl = rewritten
                                    verifyHost = vh
                                    targetVerifiedLocal = false
                                    nextPendingSmbFallbackUrl = null
                                    nextSmbFallbackAttempted = true
                                    nextPendingSmbFallbackResumePosMs = config.startPositionMs
                                } else {
                                    emitOpenError(gen, config.channelId, if (uncDirectory == null) "SMB directory probe timed out." else "SMB playback path is a directory, not a media file.")
                                    return@withLock
                                }
                            } else {
                                loadTargetUrl = route.uncPath
                                verifyHost = null
                                targetVerifiedLocal = true
                                nextPendingSmbFallbackUrl = smbFallbackUrl
                                nextSmbFallbackAttempted = false
                                nextPendingSmbFallbackResumePosMs = config.startPositionMs
                            }
                        }
                        is MpvSlotSecurity.PlexSmbPlaybackRoute.LoopbackSmbProxy -> {
                            pendingSmbProxyTarget = route.target
                            loadTargetUrl = resolvedReq.url
                            verifyHost = null
                            targetVerifiedLocal = false
                            nextPendingSmbFallbackUrl = smbFallbackUrl
                            nextSmbFallbackAttempted = false
                            nextPendingSmbFallbackResumePosMs = config.startPositionMs
                        }
                        null -> if (smbFallbackUrl != null) {
                            val (rewritten, vh) = rewritePlexDirectForMpv(smbFallbackUrl)
                            loadTargetUrl = rewritten
                            verifyHost = vh
                            targetVerifiedLocal = false
                            nextPendingSmbFallbackUrl = null
                            nextSmbFallbackAttempted = true
                            nextPendingSmbFallbackResumePosMs = null
                        } else {
                            emitOpenError(gen, config.channelId, "Plex SMB path could not be resolved to a valid LAN share.")
                            return@withLock
                        }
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

                if (pendingSmbProxyTarget == null && !isAllowedPlaybackUrl(loadTargetUrl, isVerifiedLocalFile = targetVerifiedLocal)) {
                    emitOpenError(gen, config.channelId, "Blocked resolved playback URL scheme.")
                    return@withLock
                }
                if (pendingSmbProxyTarget == null && loadTargetUrl.startsWith("smb://", ignoreCase = true)) {
                    val smbAuthority = loadTargetUrl.substring(6).substringBefore('/').substringBefore('?').substringBefore('#')
                    val cleanSmbHost = MpvSlotSecurity.extractSmbAuthorityHost(smbAuthority)
                    if (!resolvedReq.allowPrivateLan || cleanSmbHost == null || !isConfiguredLanSmbHost(cleanSmbHost) ||
                        !SmbRecordingStorage.isAllowedLanSmbHost(cleanSmbHost)
                    ) {
                        emitOpenError(gen, config.channelId, "Blocked non-LAN SMB playback host.")
                        return@withLock
                    }
                }

                val isHttpTarget = pendingSmbProxyTarget == null && (
                    loadTargetUrl.startsWith("http://", ignoreCase = true) ||
                        loadTargetUrl.startsWith("https://", ignoreCase = true)
                    )
                val scheme = loadTargetUrl.trim().substringBefore("://", "").lowercase(Locale.ROOT)
                // H43: Clear stale negative DNS cache before resolving/opening a stream so recovery after a brief drop is immediate.
                OriginBoundPlaybackProxy.guardedDns.clearNegativeCache()
                if (pendingSmbProxyTarget == null && scheme in MpvSlotSecurity.NATIVE_NETWORK_SCHEMES) {
                    val resolution = withContext(Dispatchers.IO) {
                        MpvSlotSecurity.resolveAndPinNativeNetworkTarget(loadTargetUrl, resolvedReq.allowPrivateLan)
                    }
                    if (released.get() || openGeneration.get() != gen) return@withLock
                    if (resolution == null) {
                        emitOpenError(gen, config.channelId, "Blocked network playback target.")
                        return@withLock
                    }
                    // Pin non-TLS native targets to the validated literal IP to prevent DNS-rebinding TOCTOU.
                    loadTargetUrl = resolution.pinnedUrl
                }
                if (isHttpTarget && !OriginBoundPlaybackProxy.isAllowedTargetUrl(
                        rawUrl = loadTargetUrl,
                        allowPrivateLan = resolvedReq.allowPrivateLan,
                    )
                ) {
                    emitOpenError(gen, config.channelId, "Blocked HTTP playback target by origin/zone policy.")
                    return@withLock
                }

                // Export & pass tls-ca-file whenever libmpv itself performs TLS (rtsps://, rtmps://, or non-proxied https://).
                val needsMpvTlsCa = pendingSmbProxyTarget == null &&
                    MpvSlotSecurity.requiresMpvTlsCaBundle(loadTargetUrl, usingHttpProxy = isHttpTarget)
                preOpenInspectionHookForTest?.invoke(loadTargetUrl, needsMpvTlsCa)
                val caBundleFile: File? = if (needsMpvTlsCa) {
                    val exported = withContext(Dispatchers.IO) { runCatching { ensureCaBundleExported() } }
                    if (released.get() || openGeneration.get() != gen) return@withLock
                    if (exported.isFailure) {
                        emitOpenError(gen, config.channelId, "TLS CA certificate bundle validation failed.")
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
                    desktopOsProvider() == DesktopOs.WINDOWS &&
                    attachedNativeWid == 0L
                ) {
                    withTimeoutOrNull(120L) {
                        combine(attachedNativeWidFlow, widPrefFlow) { wid, pref -> wid != 0L || !pref }.first { it }
                    }
                    if (released.get() || openGeneration.get() != gen) return@withLock
                }

                val mpv = try {
                    withContext(Dispatchers.IO) {
                        ensureInitialized(isMultiView = config.isMultiView, initialCaBundleFile = caBundleFile)
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    if (released.get() || openGeneration.get() != gen) return@withLock
                    emitOpenError(
                        gen, config.channelId,
                        describeEngineInitFailure(t, LibMpvNative.lastLoadDiagnostic),
                        engineUnavailable = true,
                        engineLibraryUnavailable = isEngineLibraryLoadFailure(t),
                    )
                    return@withLock
                }
                if (released.get() || openGeneration.get() != gen || mpv == null) return@withLock

                unregisterAllProxySessions()
                resolvedReq.quota?.let {
                    ViewerTransport.awaitHandoffForQuota(it.account, it.limit)
                    if (released.get() || openGeneration.get() != gen) return@withLock
                }
                val effectiveLoadUrl: String
                val effectiveMpvHeaders: Map<String, String> = emptyMap()
                if (pendingSmbProxyTarget != null) {
                    // M247: Keep proxy startup/registration off the Swing UI thread.
                    val target = pendingSmbProxyTarget
                    var unclaimed: Pair<SmbLoopbackHttpProxy, String>? = null
                    try {
                        // Capture the registration before returning across the cancellable dispatcher hop.
                        val url = withContext(Dispatchers.IO) {
                            val proxy = runCatching { getOrCreatePlexSmbProxy() }.getOrNull()
                                ?: return@withContext null
                            proxy.registerTarget(target.smbConfig, target.relativePathWindows, target.fileName)
                                ?.also { unclaimed = proxy to it }
                        }
                        if (released.get() || openGeneration.get() != gen) return@withLock
                        if (url.isNullOrBlank()) {
                            emitOpenError(gen, config.channelId, "Failed to register local SMB stream target.")
                            return@withLock
                        }
                        synchronized(openGenerationLock) {
                            if (released.get() || openGeneration.get() != gen) return@withLock
                            activeSmbProxyTargetUrl = url
                            unclaimed = null
                        }
                        effectiveLoadUrl = url
                    } finally {
                        unclaimed?.let { (proxy, url) -> proxy.revokeUrl(url) }
                    }
                } else if (isHttpTarget) {
                    // M247 / DSK-5: Run blocking DNS pinning & macOS Keychain TLS trust setup on Dispatchers.IO,
                    // tracking the registered session so coroutine cancellation across the dispatcher hop cannot leak it.
                    val unclaimed = AtomicReference<Pair<OriginBoundPlaybackProxy, String>?>(null)
                    try {
                        val proxyReg = withContext(Dispatchers.IO) {
                            runCatching {
                                val proxy = getOrCreatePlaybackProxy()
                                val sessionUrl = proxy.registerSession(
                                    targetUrl = loadTargetUrl,
                                    userAgent = resolvedReq.userAgent,
                                    headers = outboundHeaders,
                                    allowPrivateLan = resolvedReq.allowPrivateLan,
                                    verifyHost = verifyHost,
                                )
                                (proxy to sessionUrl).also { unclaimed.set(it) }
                            }
                        }
                        if (released.get() || openGeneration.get() != gen) return@withLock
                        val regPair = proxyReg.getOrNull()
                        if (regPair == null) {
                            emitOpenError(gen, config.channelId, "Blocked HTTP playback target.")
                            return@withLock
                        }
                        synchronized(openGenerationLock) {
                            if (released.get() || openGeneration.get() != gen) return@withLock
                            activeProxyAccount = resolvedReq.quota?.account
                            activeProxySessionUrl = regPair.second
                            unclaimed.set(null)
                        }
                        effectiveLoadUrl = regPair.second
                    } finally {
                        unclaimed.getAndSet(null)?.let { (proxy, sessionUrl) ->
                            runCatching { proxy.unregisterSession(sessionUrl) }
                        }
                    }
                } else if (targetVerifiedLocal && loadTargetUrl.startsWith("file:", ignoreCase = true)) {
                    effectiveLoadUrl = MpvSlotSecurity.resolveVerifiedLocalFilePath(loadTargetUrl) ?: loadTargetUrl
                } else {
                    effectiveLoadUrl = loadTargetUrl
                }

                val effectiveLavfOpts = MpvSlotSecurity.buildRuntimeStreamLavfOptions(
                    effectiveLoadUrl = effectiveLoadUrl,
                    isVerifiedLocalFile = targetVerifiedLocal,
                )
                val effectiveDemuxerLavfOpts = MpvSlotSecurity.buildRuntimeDemuxerLavfOptions(
                    effectiveLoadUrl = effectiveLoadUrl,
                    isVerifiedLocalFile = targetVerifiedLocal,
                    drmDemuxerLavfOpts = drmDemuxerLavfOpts,
                )

                val clampedGain = config.engineConfig.clampedAudioGainPercent
                val stateCommitted = synchronized(openGenerationLock) {
                    if (released.get() || openGeneration.get() != gen) {
                        false
                    } else {
                        lastObservedHttpError.set(null)
                        currentConfig = config.copy(
                            aspectMode = latestAspectMode,
                            videoDecoderOverride = currentConfig.videoDecoderOverride,
                        )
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
                        synchronized(videoFormatMemoLock) {
                            latchedFpsFloat = 0f
                            lastDimensionsSnapshot = null
                            lastAppliedBt2408 = null
                            lastHdrDispatchKey = null
                        }
                        sceneMaxLatch.reset(gen)
                        currentSpeed = internalReopenState?.speed?.coerceIn(0.25f, 4.0f) ?: 1.0f
                        resetSeekAndRangeState(clearConfirmed = true)
                        cachedDurationMs = 0L
                        positionGen = -1L
                        savedVidBeforeBgAudio = null
                        vidSuppressedForBgAudio = false
                        cachedBufferSec = 0.0
                        cachedCacheEndSec = Double.NaN
                        cachedSeekable = false
                        rebufferCounter.set(0)
                        wasapiFallbackStep.set(0)
                        wasapiStepPending.set(false)
                        lastWasapiStepAtMs.set(MpvAudioMatrix.WASAPI_STEP_TIME_UNSET)
                        wasPausedForCache = false
                        selectedSubtitleCodec = null
                        val playWhenReady = desiredPlayWhenReady
                        isPausedState = !playWhenReady
                        renderPipeline.resetRenderFlags()
                        renderPipeline.setImmediateReadbackMode(isPausedState)
                        audioGainPercent = clampedGain

                        val slotPrepGen = externalPrepGen
                        updateSlotState(slotId) {
                            PlayerSlotState(
                                slotId = slotId,
                                channelId = config.channelId,
                                isLive = config.isLive,
                                isMultiView = config.isMultiView,
                                format = if (config.forcedFormat != StreamFormat.AUTO) config.forcedFormat else guessFormat(resolvedReq.url, config.isLive),
                                status = SlotPlaybackStatus.BUFFERING,
                                playWhenReady = playWhenReady,
                                isPlaying = false,
                                isBuffering = true,
                                isConnecting = true,
                                currentStreamUrl = resolvedReq.url,
                                preferExtensionAudio = config.preferExtensionAudio,
                                hasMediaItem = true,
                                hasMediaSession = config.enableMediaSession,
                                prepGen = slotPrepGen,
                                backupDnsAttempted = config.backupDnsAttempted,
                                formatFlipAttempted = it.formatFlipAttempted,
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
                    var loadFailed = false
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
                            "load-unsafe-playlists" to "no",
                            "ordered-chapters" to "no",
                        )
                        for (key in MpvSlotSecurity.RUNTIME_NETWORK_OPTION_KEYS) {
                            api.mpv_set_property_string(mpv, key, runtimeNetworkOpts[key] ?: "")
                        }
                        api.mpv_set_property_string(mpv, "demuxer-lavf-o", effectiveDemuxerLavfOpts)
                        applyDecoderModeLocked(mpv, currentConfig.videoDecoderOverride ?: config.engineConfig.videoDecoderMode)
                        applyEngineConfigLocked(mpv, config.engineConfig, config.isLive, config.loudnessMode)
                        applyAspectModeLocked(mpv, latestAspectMode)
                        applyAudioDelayLocked(mpv, config.engineConfig.audioSyncOffsetMs.toLong())
                        LibMpvNative.setDoubleProp(mpv, "sub-delay", globalCaptionOffsetMs / 1000.0)
                        LibMpvNative.setDoubleProp(mpv, "speed", currentSpeed.toDouble())
                        val startPaused = !desiredPlayWhenReady
                        LibMpvNative.setFlagProp(mpv, "pause", startPaused)
                        if (isPausedState != startPaused) {
                            // mpv sends no change event when a reused handle already holds this value.
                            isPausedState = startPaused
                            renderPipeline.setImmediateReadbackMode(startPaused)
                            updateSlotState(slotId) { it.copy(playWhenReady = !startPaused) }
                        }
                        syncEffectiveAudioMuteLocked(mpv)

                        val startPos = config.startPositionMs
                        if (startPos != null && startPos > 0L && !config.isLive) {
                            api.mpv_set_property_string(mpv, "start", String.format(Locale.US, "%.3f", startPos / 1000.0))
                        } else {
                            api.mpv_set_property_string(mpv, "start", "none")
                        }

                        // M112 / M177 / P26: Restore saved track IDs on internal reopen; otherwise reset aid/vid to auto
                        // (or vid=no when hidden to tray for background audio-only) so prior selections never bleed across zaps.
                        val targetAid = internalReopenState?.aid ?: "auto"
                        val targetSid = subtitleSelectionForOpen(config, internalReopenState?.sid)
                        sidecarToSelect = when (internalReopenState?.sid) {
                            null, "auto" -> config.activeSubtitles.firstOrNull { it.isDefault }
                            else -> internalReopenState.selectedSidecar
                        }
                        val isBgAudioHide = renderPaused && backgroundAudioOnly && slots.value[slotId]?.isRadio != true
                        val targetVid = when {
                            isBgAudioHide -> {
                                savedVidBeforeBgAudio = internalReopenState?.vid ?: "auto"
                                vidSuppressedForBgAudio = true
                                "no"
                            }
                            internalReopenState?.vid != null -> internalReopenState.vid
                            else -> "auto"
                        }
                        api.mpv_set_property_string(mpv, "aid", targetAid)
                        api.mpv_set_property_string(mpv, "vid", targetVid)
                        if (targetSid != null) {
                            api.mpv_set_property_string(mpv, "sid", targetSid)
                        }
                        synchronized(playlistLock) {
                            startedEntryId = null
                            loadFailed = LibMpvNative.command(mpv, "loadfile", effectiveLoadUrl, "replace") < 0
                            if (!loadFailed) {
                                requestedEntryId = LibMpvNative.getIntProp(mpv, "playlist/0/id")
                                loadedOpenGen = gen
                            }
                        }
                    }
                    if (loadFailed) emitOpenError(gen, config.channelId, "Playback command failed.")
                }
            }
        }

        private fun guessFormat(url: String, isLive: Boolean = false): StreamFormat =
            guessStreamFormat(url, isLive)

        private fun applyDecoderModeLocked(mpv: Pointer, mode: VideoDecoderMode) {
            val hw = when (mode) {
                VideoDecoderMode.HARDWARE -> when (desktopOsProvider()) {
                    DesktopOs.WINDOWS -> if (initializedInWidMode) "d3d11va" else "d3d11va-copy"
                    DesktopOs.MACOS -> "videotoolbox-copy"
                    DesktopOs.LINUX -> "auto-copy"
                }
                VideoDecoderMode.SOFTWARE -> "no"
            }
            LibMpvNative.api.mpv_set_property_string(mpv, "hwdec", hw)
        }

        private fun applyDesktopAudioOptionsLocked(
            mpv: Pointer,
            config: PlayerEngineConfig,
            mode: BroadcastLoudnessMode = loudnessMode,
        ) {
            val api = LibMpvNative.api
            val matrix = MpvAudioMatrix.effectiveAudioMatrixConfig(
                config, wasapiFallbackStep.get(), isMultiView = currentConfig.isMultiView,
            )
            buildDesktopAudioOptions(matrix).forEach { (key, value) ->
                api.mpv_set_property_string(mpv, key, value)
            }
            applyAudioFiltersLocked(mpv, mode)
        }

        private fun applyAudioFiltersLocked(mpv: Pointer, mode: BroadcastLoudnessMode) {
            loudnessMode = mode
            LibMpvNative.api.mpv_set_property_string(mpv, "af", buildDesktopAudioFilterChain(mode))
        }

        private fun applyPictureSettingsLocked(mpv: Pointer, settings: DesktopPictureSettings) {
            val norm = settings.normalized()
            pictureSettings = norm
            LibMpvNative.setIntProp(mpv, "contrast", norm.contrast.toLong())
            LibMpvNative.setIntProp(mpv, "brightness", norm.brightness.toLong())
            LibMpvNative.setIntProp(mpv, "saturation", norm.saturation.toLong())
            LibMpvNative.setIntProp(mpv, "gamma", norm.gamma.toLong())
            LibMpvNative.setIntProp(mpv, "hue", norm.hue.toLong())
            LibMpvNative.setDoubleProp(mpv, "sharpen", norm.sharpen.toDouble())
        }

        private fun applyVideoFilterAndHdrLocked(mpv: Pointer, config: PlayerEngineConfig) {
            val api = LibMpvNative.api
            val useD3d11Api = initializedInWidMode && desktopOsProvider() == DesktopOs.WINDOWS
            val decoder = currentConfig.videoDecoderOverride ?: config.videoDecoderMode
            resolvePlaybackVideoOptions(
                config = config,
                enhancement = enhancementConfig,
                directD3d11 = useD3d11Api && decoder == VideoDecoderMode.HARDWARE,
                nativePresentation = useD3d11Api,
                streamInterlaced = interlace.active(openGeneration.get()),
            ).forEach { (key, value) ->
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
                isHdr = isHdr && isUsingNativeWidSurface(),
                pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent,
            )
            synchronized(videoFormatMemoLock) {
                lastAppliedBt2408 = bt2408
            }
            applyCaptionStyleLocked(mpv, globalCaptionStyle, bt2408)
        }

        private fun applyCaptionStyleLocked(
            mpv: Pointer,
            style: CaptionStylePrefs,
            bt2408: Bt2408WhiteLevelMetadata,
        ) {
            val api = LibMpvNative.api
            val textWhite = applySubtitlePeak(bt2408) { value ->
                api.mpv_set_property_string(mpv, "sub-hdr-peak", value) >= 0
            }
            buildMpvCaptionStyleOptions(style, textWhite).forEach { (key, value) ->
                api.mpv_set_property_string(mpv, key, value)
            }
        }

        fun applyCaptionStyle(style: CaptionStylePrefs) {
            withLiveMpv { mpv ->
                val bt2408 = synchronized(videoFormatMemoLock) { lastAppliedBt2408 }
                    ?: Bt2408WhiteLevelMetadata.SDR_DEFAULT
                applyCaptionStyleLocked(mpv, style, bt2408)
            }
        }

        private fun applyEngineConfigLocked(
            mpv: Pointer,
            config: PlayerEngineConfig,
            isLive: Boolean,
            mode: BroadcastLoudnessMode,
        ) {
            val api = LibMpvNative.api
            val cacheOpts = buildDesktopCacheOptions(
                config = config,
                isLive = isLive,
                bypassVodDiskCache = currentConfig.bypassVodDiskCache,
            )
            cacheOpts.forEach { (key, value) -> api.mpv_set_property_string(mpv, key, value) }

            if (desktopOsProvider() == DesktopOs.WINDOWS) {
                applyDesktopAudioOptionsLocked(mpv, config, mode)
            } else {
                MpvAudioMatrix.PLEX_STABILITY_OPTIONS.forEach { (key, value) ->
                    api.mpv_set_property_string(mpv, key, value)
                }
                val channels = if (config.stereoDownmix) "stereo" else "7.1,5.1,stereo"
                api.mpv_set_property_string(mpv, "audio-channels", channels)
                applyAudioFiltersLocked(mpv, mode)
            }

            applyVideoFilterAndHdrLocked(mpv, config)
            applyPictureSettingsLocked(mpv, pictureSettings)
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
            renderPipeline.viewport.request(w, h)
        }

        fun isUsingNativeWidSurface(): Boolean =
            initializedInWidMode && activeRenderMode == MpvRenderBackendMode.WID_GPU_NEXT && attachedNativeWid != 0L

        fun showTransientOsd(text: String, durationMs: Long = 1_400L) {
            val clean = LibMpvNative.stripCrlfAndControl(text).trim()
            if (clean.isEmpty()) return
            withLiveMpv { mpv ->
                LibMpvNative.commandAsync(mpv, 0L, "show-text", clean, durationMs.coerceIn(200L, 10_000L).toString())
            }
        }

        fun updateMultiViewCap(maxWidth: Int, maxHeight: Int, maxFps: Int) {
            mvCapIntervalNs = if (maxFps >= 50 || maxFps == Int.MAX_VALUE) {
                0L
            } else {
                (1_000_000_000L / maxFps.coerceIn(1, 60)).coerceAtLeast(16_666_666L)
            }
            renderPipeline.multiViewCap.request(maxWidth.coerceIn(160, 3840), maxHeight.coerceIn(90, 2160))
        }

        fun setVideoRenderPaused(paused: Boolean) {
            val changed = renderPaused != paused
            if (changed) interruptVideoObservation()
            renderPaused = paused
            if (!changed) return
            if (paused) {
                if (!initializedInWidMode) {
                    renderPipeline.scheduleIdleBufferReclaim()
                }
            } else {
                renderPipeline.cancelIdleBufferReclaim()
            }
            // P26 / P61: Stop decoding video frames while hidden to tray for background audio-only playback.
            withLiveMpv { mpv ->
                val suppress = renderPaused && backgroundAudioOnly && slots.value[slotId]?.isRadio != true
                if (suppress && !vidSuppressedForBgAudio) {
                    val curVid = LibMpvNative.getStringProp(mpv, "vid")?.takeIf { it.isNotBlank() && it != "no" }
                    savedVidBeforeBgAudio = curVid ?: "auto"
                    vidSuppressedForBgAudio = true
                    LibMpvNative.api.mpv_set_property_string(mpv, "vid", "no")
                } else if (!suppress && vidSuppressedForBgAudio) {
                    val restoreVid = savedVidBeforeBgAudio ?: "auto"
                    vidSuppressedForBgAudio = false
                    savedVidBeforeBgAudio = null
                    LibMpvNative.api.mpv_set_property_string(mpv, "vid", restoreVid)
                    if (!initializedInWidMode) renderPipeline.triggerPausedFrameDrain()
                }
            }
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
                    renderPipeline.triggerPausedFrameDrain()
                }
            }
        }

        private fun applyAspectModeLocked(mpv: Pointer, mode: VideoAspectMode) {
            val opts = MpvRenderPipeline.resolveEffectiveAspectMpvOptions(
                initializedInWidMode = initializedInWidMode,
                aspectMode = MpvRenderPipeline.captionSafeAspect(
                    requested = mode,
                    codec = selectedSubtitleCodec,
                    useLibassForAss = currentConfig.engineConfig.useLibassForAss,
                ),
                compositeCaptions = compositeOffscreenCaptions,
            )
            val api = LibMpvNative.api
            api.mpv_set_property_string(mpv, "keepaspect", opts.keepAspect)
            api.mpv_set_property_string(mpv, "video-aspect-override", opts.videoAspectOverride)
            LibMpvNative.setDoubleProp(mpv, "panscan", opts.panscan)
        }

        fun setAspectMode(aspectMode: VideoAspectMode) {
            synchronized(openGenerationLock) {
                latestAspectMode = aspectMode
                currentConfig = currentConfig.copy(aspectMode = aspectMode)
            }
            withLiveMpv { mpv ->
                applyAspectModeLocked(mpv, aspectMode)
                if (compositeOffscreenCaptions) renderPipeline.invalidateReadback()
                if (isPausedState) renderPipeline.triggerPausedFrameDrain()
            }
        }

        fun applyEngineConfig(config: PlayerEngineConfig, aspectMode: VideoAspectMode = currentConfig.aspectMode) {
            synchronized(openGenerationLock) {
                latestAspectMode = aspectMode
                currentConfig = currentConfig.copy(engineConfig = config, aspectMode = aspectMode)
            }
            val clampedGain = config.clampedAudioGainPercent
            audioGainPercent = clampedGain
            updateSlotState(slotId) { st ->
                st.copy(
                    audioGainPercent = clampedGain,
                    activeEngineBackend = BACKEND_NAME,
                )
            }
            withLiveMpv { mpv ->
                applyEngineConfigLocked(mpv, config, currentConfig.isLive, config.broadcastLoudnessMode)
                applyAspectModeLocked(mpv, aspectMode)
                applyDecoderModeLocked(mpv, currentConfig.videoDecoderOverride ?: config.videoDecoderMode)
                applyAudioDelayLocked(mpv, config.audioSyncOffsetMs.toLong())
                syncEffectiveAudioMuteLocked(mpv)
            }
        }

        override fun play() {
            val gen = recordPlayIntent(playWhenReady = true)
            withLiveMpv(expectedGen = gen) { mpv -> LibMpvNative.setFlagProp(mpv, "pause", false) }
        }

        override fun pause() {
            interruptVideoObservation()
            val gen = recordPlayIntent(playWhenReady = false)
            withLiveMpv(expectedGen = gen) { mpv -> LibMpvNative.setFlagProp(mpv, "pause", true) }
        }

        private fun recordPlayIntent(playWhenReady: Boolean): Long {
            var pendingChanged = false
            val gen = synchronized(openGenerationLock) {
                desiredPlayWhenReady = playWhenReady
                // The pending open may have no mpv handle yet to report this change back.
                if (isOpenPending() && _slots.value[slotId]?.playWhenReady != playWhenReady) {
                    updateSlotState(slotId) { it.copy(playWhenReady = playWhenReady) }
                    pendingChanged = true
                }
                openGeneration.get()
            }
            if (pendingChanged) {
                dispatchListeners {
                    if (openGeneration.get() != gen || desiredPlayWhenReady != playWhenReady) return@dispatchListeners
                    it.onPlayWhenReadyChanged(slotId, playWhenReady)
                    it.onPlaybackActivityChanged()
                }
            }
            return gen
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }

        override fun seekTo(positionMs: Long) {
            interruptVideoObservation()
            val gen = openGeneration.get()
            val slotState = _slots.value[slotId]
            if (released.get() || mpvPtr == null || positionGen != gen || loadedOpenGen != gen) return
            if (slotState == null || !slotState.hasMediaItem ||
                slotState.status == SlotPlaybackStatus.ENDED ||
                slotState.status == SlotPlaybackStatus.ERROR ||
                slotState.status == SlotPlaybackStatus.IDLE
            ) {
                return
            }
            val targetMs = positionMs.coerceAtLeast(0L)
            val nowMs = System.nanoTime() / 1_000_000L
            // P06: Keep confirmedPositionMs untouched until libmpv confirms the post-seek clock;
            // pendingSeek tracks the optimistic UI scrub target tagged with (openGen, seekSeq).
            val seekSeq = synchronized(seekLock) {
                val seq = ++nextSeekSeq
                pendingSeek = PendingDesktopSeek(
                    openGen = gen,
                    seekSeq = seq,
                    targetMs = targetMs,
                    requestedAtMs = nowMs,
                    restartObserved = false,
                )
                seq
            }
            val seekMode = resolveDesktopSeekMode(currentConfig.isLive)
            val secs = String.format(Locale.US, "%.3f", targetMs / 1000.0)
            withLiveMpv(expectedGen = gen) { mpv ->
                val latestState = _slots.value[slotId]
                if (latestState == null || !latestState.hasMediaItem ||
                    latestState.status == SlotPlaybackStatus.ENDED ||
                    latestState.status == SlotPlaybackStatus.ERROR ||
                    latestState.status == SlotPlaybackStatus.IDLE
                ) {
                    synchronized(seekLock) {
                        if (pendingSeek?.openGen == gen && pendingSeek?.seekSeq == seekSeq) {
                            pendingSeek = null
                        }
                    }
                    return@withLiveMpv
                }
                synchronized(seekLock) {
                    if (pendingSeek?.openGen == gen && seekSeq > dispatchedSeekSeq) {
                        dispatchedSeekSeq = seekSeq
                    }
                }
                renderPipeline.invalidateReadback()
                val rc = LibMpvNative.command(mpv, "seek", secs, seekMode)
                if (rc < 0) {
                    synchronized(seekLock) {
                        if (pendingSeek?.openGen == gen && pendingSeek?.seekSeq == seekSeq) {
                            pendingSeek = null
                        }
                    }
                    return@withLiveMpv
                }
                if (isPausedState) {
                    renderPipeline.triggerPausedFrameDrain()
                }
            }
        }

        override fun stop() {
            val stopGen: Long
            synchronized(openGenerationLock) {
                if (released.get() || slotPlayers[slotId] !== this) return
                stopGen = openGeneration.incrementAndGet()
                externalPrepGen = stopGen
                loadedOpenGen = 0L
                tuneTimingTracker.clear(slotId)
                desiredPlayWhenReady = false
                currentRequest = null
                pendingSmbFallbackUrl = null
                pendingSmbFallbackResumePosMs = null
                smbFallbackAttemptedForGen = false
                resetSeekAndRangeState(clearConfirmed = true)
                cachedDurationMs = 0L
                cachedBufferSec = 0.0
                cachedCacheEndSec = Double.NaN
                cachedSeekable = false
                nativeVideoW = 0
                nativeVideoH = 0
                displayVideoW = 0
                displayVideoH = 0
                synchronized(videoFormatMemoLock) {
                    latchedFpsFloat = 0f
                    lastDimensionsSnapshot = null
                    lastAppliedBt2408 = null
                    lastHdrDispatchKey = null
                }
                sceneMaxLatch.reset(stopGen)
                currentSpeed = 1.0f
                firstFrameSeenForGen = -1L
                wasPausedForCache = false
                renderPipeline.resetRenderFlags()
                wasapiFallbackStep.set(0)
                wasapiStepPending.set(false)
                lastWasapiStepAtMs.set(MpvAudioMatrix.WASAPI_STEP_TIME_UNSET)
                lastObservedHttpError.set(null)
            }
            unregisterAllProxySessions()
            clearPublishedFrames()
            renderPipeline.scheduleIdleBufferReclaim()
            withLiveMpv(expectedGen = stopGen) { mpv -> LibMpvNative.command(mpv, "stop") }
            synchronized(openGenerationLock) {
                if (openGeneration.get() == stopGen) {
                    retireHdrRequest()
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
                if (slotPlayers[slotId] !== this || openGeneration.get() != stopGen) return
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
            withLiveMpv { mpv -> applyAudioFiltersLocked(mpv, mode) }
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
            val prop = MpvTrackController.mpvTrackPropertyName(type)
            val value = trackId?.takeIf { it.isNotBlank() } ?: "no"
            withLiveMpv(expectedGen = gen) { mpv ->
                if (type == TrackType.TEXT) sidecarToSelect = null
                LibMpvNative.api.mpv_set_property_string(mpv, prop, value)
                refreshTracksFromMpv(mpv)
            }
        }

        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            val gen = synchronized(openGenerationLock) {
                currentConfig = currentConfig.copy(videoDecoderOverride = mode)
                openGeneration.get()
            }
            withLiveMpv(expectedGen = gen) { mpv ->
                if (!ownsOutput(gen)) return@withLiveMpv
                applyDecoderModeLocked(mpv, currentConfig.videoDecoderOverride ?: currentConfig.engineConfig.videoDecoderMode)
                applyVideoFilterAndHdrLocked(mpv, currentConfig.engineConfig)
            }
        }

        override fun resetRetryFlags() = updateSlotState(slotId) { it.copy(formatFlipAttempted = false) }
        override fun markFormatFlipAttempted() = updateSlotState(slotId) { it.copy(formatFlipAttempted = true) }

        override fun currentPositionMs(): Long? {
            val gen = openGeneration.get()
            if (mpvPtr == null || positionGen != gen) return null
            return synchronized(seekLock) {
                activePendingSeekLocked(gen)?.targetMs ?: confirmedPositionMs
            }
        }

        override fun confirmedPositionMs(): Long? {
            val gen = openGeneration.get()
            if (mpvPtr == null || positionGen != gen) return null
            return confirmedPositionMs
        }

        override fun pendingSeekPositionMs(): Long? {
            val gen = openGeneration.get()
            if (mpvPtr == null || positionGen != gen) return null
            return synchronized(seekLock) {
                activePendingSeekLocked(gen)?.targetMs
            }
        }

        override fun seekableRangeMs(): SeekableRangeMs? {
            val gen = openGeneration.get()
            if (mpvPtr == null || positionGen != gen || cachedSeekableRangeGen != gen) return null
            return cachedSeekableRangeMs
        }

        override fun durationMs(): Long? =
            if (mpvPtr != null && positionGen == openGeneration.get() && cachedDurationMs > 0L) cachedDurationMs else null

        override fun bufferedPositionMs(): Long = confirmedPositionMs + (cachedBufferSec * 1000.0).toLong()

        override fun currentLiveOffsetMs(): Long? {
            if (mpvPtr == null || released.get()) return null
            return com.dialbird.app.player.api.LibMpvLiveEdgeMath.computeLiveOffsetMs(
                isLive = currentConfig.isLive,
                isSeekable = cachedSeekable,
                timePosSec = cachedTimePosSec,
                cacheEndSec = cachedCacheEndSec,
            )
        }

        override fun liveBehindOffsetMs(): Long = currentLiveOffsetMs() ?: 0L

        override fun jumpToLiveEdge(): Boolean {
            if (mpvPtr == null || released.get()) return false
            val targetSec = com.dialbird.app.player.api.LibMpvLiveEdgeMath.computeLiveEdgeSeekSec(
                isLive = currentConfig.isLive,
                isSeekable = cachedSeekable,
                cacheEndSec = cachedCacheEndSec,
            ) ?: return false
            seekTo((targetSec * 1000.0).toLong())
            return true
        }

        override fun capacityLeaseState(): SlotLeaseState = SlotLeaseState.UNMETERED

        override fun tuneTimingBreakdown(): TuneTimingBreakdown? = tuneTimingTracker.snapshot(slotId)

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

        private fun teardownMpvInstanceLocked(
            shutdownRenderExecutorAfter: Boolean,
            timeoutMs: Long = 5_000L,
        ) {
            val ptr: Pointer?
            val stopFlag: AtomicBoolean?
            val evThread: Thread?
            synchronized(handleLifecycleLock) {
                ptr = mpvPtr
                stopFlag = instanceStopFlag
                evThread = eventThread
            }
            if (ptr == null) return
            val ownership = initializedLifetime
            initializedLifetime = null
            fun destroyAfterDrain() {
                runCatching { LibMpvNative.api.mpv_terminate_destroy(ptr) }.onSuccess { ownership?.release() }
            }

            val halfBudgetMs = (timeoutMs / 2L).coerceIn(200L, 5_000L)
            // WID has no libmpv render context or GL targets. Its sole lifetime fence is
            // mpv_terminate_destroy after the event thread has exited.
            val quiesceResult = if (ownership != null) {
                MpvRenderPipeline.RenderQuiesceResult(quiesced = true)
            } else renderPipeline.quiesceForTeardown(
                mpvPtr = ptr,
                timeoutMs = halfBudgetMs,
                shutdownExecutorAfter = shutdownRenderExecutorAfter,
            )

            synchronized(handleLifecycleLock) {
                stopFlag?.set(true)
                instanceStopFlag = null
                mpvPtr = null
                initializedInWidMode = false
                initializedWid = 0L
                eventThread = null
            }
            synchronized(videoFormatMemoLock) {
                lastAppliedBt2408 = null
                lastHdrDispatchKey = null
            }

            runCatching { LibMpvNative.api.mpv_wakeup(ptr) }
            val needEvReaper = if (evThread != null && Thread.currentThread() !== evThread) {
                runCatching { evThread.join(halfBudgetMs) }
                evThread.isAlive
            } else {
                false
            }

            if (!needEvReaper && quiesceResult.quiesced) {
                destroyAfterDrain()
            } else if (quiesceResult.pendingHandoff != null || quiesceResult.quiesced) {
                val handoff = quiesceResult.pendingHandoff
                val latch = quiesceResult.pendingLatch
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
                        if (quiesceResult.quiesced || handoff == null || latch == null) {
                            if (quiesceResult.quiesced) {
                                destroyAfterDrain()
                            }
                            return@Thread
                        }
                        val quiesced = try {
                            latch.await(30, TimeUnit.SECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            false
                        }
                        val canDestroyHere = quiesced || !handoff.state.compareAndSet(0, 2)
                        if (canDestroyHere) {
                            destroyAfterDrain()
                        }
                    },
                    "dialbird-mpv-reaper-$slotId",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        }

        fun clearPublishedFrames() = renderPipeline.clearPublishedFrames()

        fun retire() {
            released.set(true)
        }

        private var teardownStarted = false

        fun releaseInternal(teardownTimeoutMs: Long = 5_000L) {
            try {
                finishRelease(teardownTimeoutMs)
            } finally {
                retiring.remove(this)
            }
        }

        private fun finishRelease(teardownTimeoutMs: Long) {
            synchronized(initLock) {
                if (teardownStarted) return
                teardownStarted = true
                released.set(true)
                synchronized(openGenerationLock) {
                    externalPrepGen = openGeneration.incrementAndGet()
                    currentRequest = null
                    tuneTimingTracker.clear(slotId)
                    resetSeekAndRangeState(clearConfirmed = true)
                }
                commandDispatcher.close()
                renderPaused = true
                renderPipeline.resetRenderFlags()
                unregisterAllProxySessions()

                // 1. Quiesce render context on the render thread (gating executor shutdown strictly after quiesce),
                //    wake/join event loop, and destroy mpv handle in strict order.
                teardownMpvInstanceLocked(
                    shutdownRenderExecutorAfter = true,
                    timeoutMs = teardownTimeoutMs,
                )
                clearPublishedFrames()

                // 2. Finalize render executor shutdown only when no render-thread quiesce handoff is still in flight.
                renderPipeline.finalizeRenderExecutorShutdown(
                    awaitTimeoutMs = minOf(1_000L, teardownTimeoutMs.coerceAtLeast(100L)),
                )
            }
        }
    }

    internal class SlotCommandDispatcher(
        scope: CoroutineScope,
        mutex: Mutex = Mutex(),
        isClosed: () -> Boolean = { false },
    ) : MpvSlotCommandDispatcher(scope, mutex, isClosed)

    companion object {
        const val BACKEND_NAME = "libmpv"
        const val AUDIO_HOTPLUG_POLL_INTERVAL_MS = 1500L
        val ALLOWED_REMOTE_PLAYBACK_SCHEMES: Set<String> = MpvSlotSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES

        internal val OBSERVED_MPV_PROPERTIES: List<Pair<String, Int>> = MpvHdrMetadataExtractor.OBSERVED_MPV_PROPERTIES
        internal val VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES: Set<String> = MpvHdrMetadataExtractor.VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES
        internal const val FPS_UPDATE_DEADBAND: Float = 0.05f
        internal const val PENDING_SEEK_TIMEOUT_MS: Long = 10_000L
        internal const val SEEKABLE_RANGE_SAMPLE_INTERVAL_MS: Long = 1_000L

        internal fun resolveDesktopSeekMode(isLive: Boolean): String =
            if (isLive) "absolute" else "absolute+exact"

        internal fun shouldAcceptFpsUpdate(previousFps: Float, candidateFps: Float): Boolean {
            if (!candidateFps.isFinite() || candidateFps <= 0f) return false
            if (previousFps <= 0f) return true
            return abs(candidateFps - previousFps) >= FPS_UPDATE_DEADBAND
        }

        internal fun isSurfaceModeMismatched(
            wantWid: Boolean,
            wid: Long,
            initializedInWidMode: Boolean,
            initializedWid: Long,
        ): Boolean = wantWid != initializedInWidMode || (wantWid && wid != initializedWid)

        internal sealed class DesktopDrmPlan {
            data object None : DesktopDrmPlan()

            class ClearKey(val demuxerLavfOptions: String) : DesktopDrmPlan() {
                override fun toString(): String = "ClearKey([redacted])"
            }

            data class Unsupported(val reason: String) : DesktopDrmPlan()
        }

        internal fun isAudibleSlot(
            userMuted: Boolean,
            userVolume: Float,
            isMultiView: Boolean,
            slotId: Int,
            focusedAudioSlotId: Int,
        ): Boolean = MpvAudioMatrix.isAudibleSlot(userMuted, userVolume, isMultiView, slotId, focusedAudioSlotId)

        internal fun isAllowedNativeNetworkTarget(
            rawUrl: String,
            allowPrivateLan: Boolean,
            dns: Dns = OriginBoundPlaybackProxy.guardedDns,
        ): Boolean = MpvSlotSecurity.isAllowedNativeNetworkTarget(rawUrl, allowPrivateLan, dns)

        internal fun resolveDesktopDrmPlan(drm: DrmPlaybackConfig?): DesktopDrmPlan =
            MpvSlotSecurity.resolveDesktopDrmPlan(drm)

        internal fun isEngineLibraryLoadFailure(t: Throwable): Boolean =
            MpvSlotSecurity.isEngineLibraryLoadFailure(t)

        internal fun describeEngineInitFailure(t: Throwable, loadDiagnostic: String?): String =
            MpvSlotSecurity.describeEngineInitFailure(t, loadDiagnostic)

        internal fun applyCacheBufferingChange(st: PlayerSlotState, buffering: Boolean, isEdge: Boolean): PlayerSlotState =
            MpvSlotSecurity.applyCacheBufferingChange(st, buffering, isEdge)

        internal fun isCacheBufferingDispatchable(st: PlayerSlotState): Boolean =
            MpvSlotSecurity.isCacheBufferingDispatchable(st)

        @JvmOverloads
        fun isAllowedPlaybackUrl(
            rawUrl: String?,
            isVerifiedLocalFile: Boolean = false,
        ): Boolean = MpvSlotSecurity.isAllowedPlaybackUrl(rawUrl, isVerifiedLocalFile)

        fun buildMpvSecurityOptions(caBundleFile: File? = null): Map<String, String> =
            MpvSlotSecurity.buildMpvSecurityOptions(caBundleFile)

        internal fun wasapiStepAfterFailure(current: Int, codec: String?, passthrough: String?): Int? =
            MpvAudioMatrix.wasapiStepAfterFailure(current, codec, passthrough)

        fun nextWasapiExclusiveFallbackStep(stepIndex: Int): Pair<String, Boolean>? =
            MpvAudioMatrix.nextWasapiExclusiveFallbackStep(stepIndex)

        internal fun isWasapiExclusiveFormatFailureLog(text: String, prefix: String? = null): Boolean =
            MpvAudioMatrix.isWasapiExclusiveFormatFailureLog(text, prefix)

        fun buildDesktopAudioOptions(config: PlayerEngineConfig): Map<String, String> =
            MpvAudioMatrix.buildDesktopAudioOptions(config)

        fun buildDesktopAudioOptions(matrix: DesktopAudioMatrixConfig): Map<String, String> =
            MpvAudioMatrix.buildDesktopAudioOptions(matrix)

        fun buildDesktopAudioFilterChain(loudnessMode: BroadcastLoudnessMode): String =
            MpvAudioMatrix.buildDesktopAudioFilterChain(loudnessMode)

        fun buildDesktopCacheOptions(
            config: PlayerEngineConfig,
            isLive: Boolean,
            bypassVodDiskCache: Boolean,
        ): Map<String, String> = MpvSlotSecurity.buildDesktopCacheOptions(config, isLive, bypassVodDiskCache)

        /**
         * A direct D3D11 decoder hands out hardware surfaces. Let mpv select the compatible
         * deinterlacer there. A software bwdif output cannot feed a D3D11 video processor.
         * Clear the previous stream's filter when switching back to progressive playback.
         */
        /** The renderer's peak applies to bitmap and styled captions as well as plain text. */
        internal fun applySubtitlePeak(
            white: Bt2408WhiteLevelMetadata,
            setPeak: (String) -> Boolean,
        ): Bt2408WhiteLevelMetadata {
            val peak = if (white.isHdr) white.referenceWhiteNits.roundToInt().toString() else "auto"
            // Older libmpv builds only support dimming plain text. Avoid applying both multipliers.
            return if (setPeak(peak)) Bt2408WhiteLevelMetadata.SDR_DEFAULT else white
        }

        internal fun resolvePlaybackVideoOptions(
            config: PlayerEngineConfig,
            enhancement: DesktopVideoEnhancementConfig,
            directD3d11: Boolean,
            streamInterlaced: Boolean,
            nativePresentation: Boolean = directD3d11,
        ): Map<String, String> {
            val nativeDeinterlace = directD3d11 && streamInterlaced
            return buildDesktopVideoHdrOptions(
                config = config,
                enhancement = enhancement,
                useD3d11Api = directD3d11 && !streamInterlaced,
                streamInterlaced = streamInterlaced && !directD3d11,
            ).toMutableMap().apply {
                put("deinterlace", if (nativeDeinterlace) "yes" else "no")
                if (!nativePresentation || !enhancement.autoDisplayHdrToggle) put("target-colorspace-hint", "no")
            }
        }

        fun buildDesktopVideoHdrOptions(config: PlayerEngineConfig): Map<String, String> =
            MpvHdrMetadataExtractor.buildDesktopVideoHdrOptions(config)

        fun buildDesktopVideoHdrOptions(
            config: PlayerEngineConfig,
            enhancement: DesktopVideoEnhancementConfig,
            useD3d11Api: Boolean,
            streamInterlaced: Boolean,
        ): Map<String, String> = MpvHdrMetadataExtractor.buildDesktopVideoHdrOptions(
            config = config,
            enhancement = enhancement,
            useD3d11Api = useD3d11Api,
            streamInterlaced = streamInterlaced,
        )

        internal fun computeDisplayVideoSize(
            storageW: Int,
            storageH: Int,
            displayAspect: Float?,
            dwidth: Int? = null,
            dheight: Int? = null,
        ): Pair<Int, Int> = MpvRenderPipeline.computeDisplayVideoSize(storageW, storageH, displayAspect, dwidth, dheight)

        private data class InternalReopenState(
            val speed: Float,
            val aid: String?,
            val sid: String?,
            val selectedSidecar: ExternalSubtitleConfig?,
            val vid: String?,
        )

        internal fun subtitleSelectionForOpen(config: SlotPlaybackConfig, reopenedSid: String?): String? {
            // Internal reopens restore the user's current track, including Off.
            if (reopenedSid != null) return reopenedSid
            val selection = config.mpvSubtitleSelection
            // Live tiles have no caption picker. Avoid automatic embedded captions on a fresh tune.
            val liveTile = config.isLive && config.isMultiView && !config.isVodReplay
            return if (liveTile && selection == "auto" && config.externalSubtitles.isEmpty()) "no" else selection
        }

        /** M266: Maps [CaptionStylePrefs] + BT.2408 HDR dimming factor to live `libmpv` subtitle properties. */
        internal fun buildMpvCaptionStyleOptions(
            style: CaptionStylePrefs,
            bt2408: Bt2408WhiteLevelMetadata = Bt2408WhiteLevelMetadata.SDR_DEFAULT,
        ): Map<String, String> = SharedMpvOptions.buildMpvCaptionStyleOptions(
            style = style,
            subtitleDimmingFactor = bt2408.subtitleDimmingFactor,
        )

        internal fun computeRenderTargetSize(
            viewportW: Int,
            viewportH: Int,
            videoW: Int,
            videoH: Int,
            isMultiView: Boolean,
            maxMultiViewW: Int = MpvRenderPipeline.MULTI_VIEW_MAX_READBACK_W,
            maxMultiViewH: Int = MpvRenderPipeline.MULTI_VIEW_MAX_READBACK_H,
            aspectMode: VideoAspectMode = VideoAspectMode.FIT,
        ): Pair<Int, Int> = MpvRenderPipeline.computeRenderTargetSize(
            viewportW = viewportW,
            viewportH = viewportH,
            videoW = videoW,
            videoH = videoH,
            isMultiView = isMultiView,
            maxMultiViewW = maxMultiViewW,
            maxMultiViewH = maxMultiViewH,
            aspectMode = aspectMode,
        )

        internal fun resolveEffectiveAspectMpvOptions(
            initializedInWidMode: Boolean,
            aspectMode: VideoAspectMode,
        ): MpvRenderPipeline.Companion.AspectMpvOptions =
            MpvRenderPipeline.resolveEffectiveAspectMpvOptions(initializedInWidMode, aspectMode)

        fun rewritePlexDirectForMpv(url: String): Pair<String, String?> =
            LanHostAddressPolicy.rewritePlexDirectForMpv(url)

        internal fun guessStreamFormat(url: String, isLive: Boolean = false): StreamFormat =
            SharedMpvOptions.guessStreamFormat(url, isLive)

        fun isPlexSmbUri(uriString: String?): Boolean =
            MpvSlotSecurity.isPlexSmbUri(uriString)
    }
}
