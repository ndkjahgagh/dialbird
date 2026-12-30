package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.StreamDiagnosticsSnapshot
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
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.StreamConsumerKind
import com.dialbird.app.vm.core.CastBridge
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.NoOpLocalMediaPlatform
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared canonical [PlaybackEngine] test double with monotonic `prepGen`, configurable slot
 * position/duration, recorded `open(...)` / `applyLiveSettings(...)` / `seekTo(...)` calls,
 * and deterministic listener dispatch for `core-vm` store regression tests.
 */
internal class StoreTestPlaybackEngine : PlaybackEngine {
    data class OpenCall(
        val slotId: Int,
        val request: ResolvedPlaybackRequest,
        val config: SlotPlaybackConfig,
    )

    data class LiveSettingsCall(
        val slotId: Int,
        val config: PlayerEngineConfig,
        val aspectMode: VideoAspectMode,
    )

    private val prepGenCounter = AtomicLong(0L)
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    val openCalls = CopyOnWriteArrayList<OpenCall>()
    val liveSettingsCalls = CopyOnWriteArrayList<LiveSettingsCall>()
    val seekCalls = CopyOnWriteArrayList<Pair<Int, Long>>()
    val audioGainCalls = CopyOnWriteArrayList<Pair<Int, Int>>()
    val volumeCalls = CopyOnWriteArrayList<Pair<Int, Float>>()
    val playbackSpeedCalls = CopyOnWriteArrayList<Pair<Int, Float>>()
    val audioDelayCalls = CopyOnWriteArrayList<Pair<Int, Long>>()
    val loudnessModeCalls = CopyOnWriteArrayList<Pair<Int, BroadcastLoudnessMode>>()
    val decoderOverrideCalls = CopyOnWriteArrayList<Pair<Int, VideoDecoderMode?>>()

    val trackCalls = CopyOnWriteArrayList<Pair<TrackType, String?>>()

    val slotPositions = ConcurrentHashMap<Int, Long>()
    val slotConfirmedPositions = ConcurrentHashMap<Int, Long>()
    val slotPendingSeeks = ConcurrentHashMap<Int, Long>()
    val slotSeekableRanges = ConcurrentHashMap<Int, SeekableRangeMs>()
    val slotDurations = ConcurrentHashMap<Int, Long>()
    val slotLiveOffsets = ConcurrentHashMap<Int, Long>()
    val slotVolumes = ConcurrentHashMap<Int, Float>()
    val slotPlaybackSpeeds = ConcurrentHashMap<Int, Float>()
    val slotAudioDelaysMs = ConcurrentHashMap<Int, Long>()
    val slotLoudnessModes = ConcurrentHashMap<Int, BroadcastLoudnessMode>()
    val slotDecoderOverrides = ConcurrentHashMap<Int, VideoDecoderMode>()
    @Volatile var supportsSoftwareDecoderFlag: Boolean = true
    @Volatile var autoEmitReadyOnOpen: Boolean = false
    @Volatile var openedBackend: String = ""
    @Volatile var ownsCapacityLeaseFlag: Boolean = false
    @Volatile var deferSeekConfirmation: Boolean = false
    @Volatile var enforceStreamCapacity: Boolean = false

    private val handles = ConcurrentHashMap<Int, FakeSlotHandle>()
    private val leaseOwners = ConcurrentHashMap<Int, Any>()

    override fun capacityLeaseOwner(slotId: Int): Any =
        leaseOwners.computeIfAbsent(slotId) { "StoreTestSlotLease#$slotId" }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle =
        handles.computeIfAbsent(slotId) { FakeSlotHandle(slotId) }

    override fun releaseSlot(slotId: Int) {
        if (enforceStreamCapacity) {
            leaseOwners[slotId]?.let { StreamCapacity.device.release(it) }
        }
        handles.remove(slotId)
        slotPendingSeeks.remove(slotId)
        slotConfirmedPositions.remove(slotId)
        slotSeekableRanges.remove(slotId)
        _slots.update { it - slotId }
        listeners.forEach { it.onPoolChanged() }
    }

    override fun supportsSoftwareVideoDecoder(): Boolean = supportsSoftwareDecoderFlag
    override fun recommendedMaxMultiViewSlots(): Int = 4

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        liveSettingsCalls.add(LiveSettingsCall(slotId, config, aspectMode))
    }

    override fun addListener(listener: PlaybackEngineListener) {
        if (listener !in listeners) listeners.add(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        listeners.remove(listener)
    }

    fun emitStreamEnded(slotId: Int) {
        _slots.update { map ->
            val cur = map[slotId] ?: return@update map
            map + (slotId to cur.copy(status = SlotPlaybackStatus.ENDED, isPlaying = false))
        }
        listeners.forEach { it.onStreamEnded(slotId) }
    }

    fun emitStatus(slotId: Int, status: SlotPlaybackStatus, isPlaying: Boolean = status == SlotPlaybackStatus.READY) {
        _slots.update { map ->
            val cur = map[slotId] ?: return@update map
            map + (slotId to cur.copy(status = status, isPlaying = isPlaying, isBuffering = status == SlotPlaybackStatus.BUFFERING))
        }
        listeners.forEach { it.onPlaybackStatusChanged(slotId, status) }
    }

    /** Reports [change] on slot 0 followed by its first picture. */
    fun emitFirstFrame(change: (PlayerSlotState) -> PlayerSlotState = { it }) {
        val shown = change(slots.value.getValue(0)).copy(
            status = SlotPlaybackStatus.READY, isPlaying = true, isBuffering = false, firstFrameRendered = true,
        )
        _slots.update { it + (0 to shown) }
        listeners.forEach { it.onFirstVideoFrame(0, shown.currentStreamUrl) }
    }

    fun emitSeekCompleted(slotId: Int, confirmedPositionMs: Long) {
        slotPendingSeeks.remove(slotId)
        slotConfirmedPositions[slotId] = confirmedPositionMs
        slotPositions[slotId] = confirmedPositionMs
        listeners.forEach { it.onSeekCompleted(slotId, confirmedPositionMs) }
    }

    fun emitSlotError(slotId: Int, event: SlotErrorEvent) {
        _slots.update { map ->
            val cur = map[slotId] ?: return@update map
            map + (slotId to cur.copy(status = SlotPlaybackStatus.ERROR, isPlaying = false, isBuffering = false))
        }
        listeners.forEach { it.onSlotError(slotId, event) }
    }

    fun seedSlotState(state: PlayerSlotState) {
        handles.computeIfAbsent(state.slotId) { FakeSlotHandle(state.slotId) }
        _slots.update { it + (state.slotId to state) }
    }

    private inner class FakeSlotHandle(private val slotId: Int) : PlayerSlotHandle {
        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            if (enforceStreamCapacity) {
                val owner = capacityLeaseOwner(slotId)
                val q = request.quota
                if (q != null) {
                    StreamCapacity.device.watch(
                        owner = owner,
                        quota = q,
                        consumerKind = StreamConsumerKind.LIVE_VIEWER,
                        isAudible = { true },
                        pause = { stop() },
                    )
                } else {
                    StreamCapacity.device.release(owner)
                }
            }
            val gen = prepGenCounter.incrementAndGet()
            openCalls.add(OpenCall(slotId, request, config))
            val initialStatus = if (autoEmitReadyOnOpen) SlotPlaybackStatus.READY else SlotPlaybackStatus.BUFFERING
            slotPlaybackSpeeds[slotId] = 1f
            slotLoudnessModes[slotId] = config.loudnessMode
            val decoderOverride = config.videoDecoderOverride
            if (decoderOverride != null) {
                slotDecoderOverrides[slotId] = decoderOverride
            } else {
                slotDecoderOverrides.remove(slotId)
            }
            _slots.update { map ->
                map + (slotId to PlayerSlotState(
                    slotId = slotId,
                    channelId = config.channelId,
                    isLive = config.isLive,
                    isMultiView = config.isMultiView,
                    format = config.forcedFormat,
                    status = initialStatus,
                    playWhenReady = config.playWhenReady,
                    isPlaying = autoEmitReadyOnOpen && config.playWhenReady,
                    isBuffering = !autoEmitReadyOnOpen,
                    firstFrameRendered = autoEmitReadyOnOpen,
                    prepGen = gen,
                    currentStreamUrl = request.url,
                    preferExtensionAudio = config.preferExtensionAudio,
                    hasMediaItem = true,
                    activeEngineBackend = openedBackend,
                    audioGainPercent = config.engineConfig.audioGainPercent,
                ))
            }
            val startPos = config.startPositionMs
            slotPendingSeeks.remove(slotId)
            if (startPos != null && startPos >= 0L) {
                slotPositions[slotId] = startPos
                slotConfirmedPositions[slotId] = startPos
            }
            listeners.forEach { it.onPoolChanged() }
            listeners.forEach { it.onPlaybackActivityChanged() }
            listeners.forEach { it.onPlaybackStatusChanged(slotId, initialStatus) }
        }

        override fun play() {
            _slots.update { map ->
                val cur = map[slotId] ?: return@update map
                map + (slotId to cur.copy(playWhenReady = true, isPlaying = true))
            }
            listeners.forEach { it.onPlayWhenReadyChanged(slotId, true) }
            listeners.forEach { it.onPlaybackActivityChanged() }
        }

        override fun pause() {
            _slots.update { map ->
                val cur = map[slotId] ?: return@update map
                map + (slotId to cur.copy(playWhenReady = false, isPlaying = false))
            }
            listeners.forEach { it.onPlayWhenReadyChanged(slotId, false) }
            listeners.forEach { it.onPlaybackActivityChanged() }
        }

        override fun seekTo(positionMs: Long) {
            seekCalls.add(slotId to positionMs)
            if (deferSeekConfirmation) {
                slotPendingSeeks[slotId] = positionMs
            } else {
                slotPendingSeeks.remove(slotId)
                slotPositions[slotId] = positionMs
                slotConfirmedPositions[slotId] = positionMs
            }
        }

        override fun stop() {
            if (enforceStreamCapacity) {
                leaseOwners[slotId]?.let { StreamCapacity.device.release(it) }
            }
            _slots.update { map ->
                val cur = map[slotId] ?: return@update map
                map + (slotId to cur.copy(status = SlotPlaybackStatus.IDLE, isPlaying = false, playWhenReady = false))
            }
            listeners.forEach { it.onPlaybackStatusChanged(slotId, SlotPlaybackStatus.IDLE) }
            listeners.forEach { it.onPlaybackActivityChanged() }
        }

        override fun setVolume(volume: Float) {
            slotVolumes[slotId] = volume
            volumeCalls.add(slotId to volume)
        }

        override fun setPlaybackSpeed(speed: Float) {
            slotPlaybackSpeeds[slotId] = speed
            playbackSpeedCalls.add(slotId to speed)
        }

        override fun setAudioDelayMs(delayMs: Long) {
            slotAudioDelaysMs[slotId] = delayMs
            audioDelayCalls.add(slotId to delayMs)
        }

        override fun setLoudnessMode(mode: BroadcastLoudnessMode) {
            slotLoudnessModes[slotId] = mode
            loudnessModeCalls.add(slotId to mode)
        }

        override fun setAudioGainPercent(percent: Int) {
            audioGainCalls.add(slotId to percent)
            _slots.update { map ->
                val cur = map[slotId] ?: return@update map
                map + (slotId to cur.copy(audioGainPercent = percent))
            }
        }
        override fun selectTrack(type: TrackType, trackId: String?) {
            trackCalls.add(type to trackId)
        }
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            if (mode != null) slotDecoderOverrides[slotId] = mode else slotDecoderOverrides.remove(slotId)
            decoderOverrideCalls.add(slotId to mode)
        }
        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot(
            videoWidth = 0,
            videoHeight = 0,
            frameRate = 0f,
            videoMime = "",
            videoCodec = "",
            videoBitrateKbps = 0,
            bitrateEstimated = false,
            audioMime = "",
            audioChannels = 0,
            audioSampleRateHz = 0,
            bufferedDurationMs = 0L,
            droppedFrames = 0,
            decoderMode = slotDecoderOverrides[slotId]?.name.orEmpty(),
            isLive = _slots.value[slotId]?.isLive == true,
            playbackSpeed = slotPlaybackSpeeds[slotId] ?: 1f,
        )
        override fun ownsCapacityLease(): Boolean =
            if (enforceStreamCapacity) leaseOwners[slotId]?.let { StreamCapacity.device.owns(it) } == true
            else ownsCapacityLeaseFlag
        override fun currentPositionMs(): Long? = slotPendingSeeks[slotId] ?: slotPositions[slotId]
        override fun confirmedPositionMs(): Long? =
            if (deferSeekConfirmation) slotConfirmedPositions[slotId] else (slotConfirmedPositions[slotId] ?: slotPositions[slotId])
        override fun pendingSeekPositionMs(): Long? = slotPendingSeeks[slotId]
        override fun seekableRangeMs(): SeekableRangeMs? = slotSeekableRanges[slotId]
        override fun durationMs(): Long? = slotDurations[slotId]
        override fun currentLiveOffsetMs(): Long? = slotLiveOffsets[slotId]
    }
}

internal open class ControllableStorePlatformHost(
    @Volatile var nowMs: Long = 1_796_500_000_000L,
    @Volatile var elapsedMs: Long = 50_000L,
    @Volatile var currentBootCount: Int = 10,
) : StorePlatformHost {
    @Volatile var biometricKeyDeletedCount: Int = 0
    @Volatile var flushPlatformStoresCount: Int = 0
    override fun currentTimeMs(): Long = nowMs
    override fun elapsedRealtimeMs(): Long = elapsedMs
    override fun bootCount(): Int = currentBootCount
    override fun deleteBiometricKey() {
        biometricKeyDeletedCount++
    }
    override fun flushPlatformStores() {
        flushPlatformStoresCount++
    }
}

internal suspend fun awaitCondition(
    timeoutMs: Long = 3_000L,
    pollMs: Long = 15L,
    predicate: suspend () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadline) {
        if (predicate()) return true
        delay(pollMs)
    }
    return predicate()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun runIsolatedStoreTest(
    prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
    secrets: InMemorySecretStore = InMemorySecretStore(),
    platform: ControllableStorePlatformHost = ControllableStorePlatformHost(),
    dvrPlatform: DvrPlatform? = null,
    lanPlatform: LanPlatform? = null,
    vodDownloadPlatform: VodDownloadPlatformHost? = null,
    plexPlatform: PlexPlatform? = null,
    castBridgeFactory: (CastStoreOps) -> CastBridge = { CastBridge.NoOp },
    autoStartStartupLoads: Boolean = false,
    sourceSyncPlatform: com.dialbird.app.vm.core.SourceSyncPlatform? = null,
    httpClient: IptvHttpClient? = null,
    runCustomSeedBootstrap: (suspend () -> CustomSeedBootstrapResult)? = null,
    initialCustomSeedPresent: Boolean = false,
    localMediaPlatform: LocalMediaPlatform = NoOpLocalMediaPlatform,
    block: suspend (
        store: DialbirdStore,
        db: DialbirdDatabase,
        engine: StoreTestPlaybackEngine,
        prefs: InMemoryPreferencesStore,
        secrets: InMemorySecretStore,
        platform: ControllableStorePlatformHost,
    ) -> Unit,
): Unit = runBlocking {
    val mainExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-test-main").apply { isDaemon = true }
    }
    val mainDisp = mainExecutor.asCoroutineDispatcher()
    var tempDir: File? = null
    var db: DialbirdDatabase? = null
    var scope: CoroutineScope? = null
    var store: DialbirdStore? = null
    var offlineOkClient: okhttp3.OkHttpClient? = null
    var primaryFailure: Throwable? = null
    try {
        Dispatchers.setMain(mainDisp)
        val createdDir = Files.createTempDirectory("dialbird-v355-store-").toFile().also { tempDir = it }
        val openedDb = DialbirdDatabase.buildJvmDatabase(File(createdDir, "test.db")).also { db = it }
        val activeScope = CoroutineScope(SupervisorJob() + mainDisp).also { scope = it }
        val engine = StoreTestPlaybackEngine()
        val effectiveHttp = httpClient ?: IptvHttpClient(
            okhttp3.OkHttpClient.Builder()
                .addInterceptor { throw java.io.IOException("Offline unit test client") }
                .build()
                .also { offlineOkClient = it },
        )
        val createdStore = DialbirdStore(
            parentScope = activeScope,
            prefs = prefs,
            parental = ParentalControls(
                prefs = prefs,
                elapsed = platform::elapsedRealtimeMs,
                wall = platform::currentTimeMs,
                bootCount = platform::bootCount,
            ),
            secretStore = secrets,
            dbProvider = { openedDb },
            playbackEngine = engine,
            storePlatform = platform,
            dvrPlatform = dvrPlatform ?: JvmDvrPlatform(prefs),
            lanPlatform = lanPlatform,
            vodDownloadPlatform = vodDownloadPlatform,
            plexPlatform = plexPlatform,
            httpClient = effectiveHttp,
            castBridgeFactory = castBridgeFactory,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
            mainImmediate = mainDisp,
            autoStartStartupLoads = autoStartStartupLoads,
            sourceSyncPlatform = sourceSyncPlatform,
            initialCustomSeedPresent = initialCustomSeedPresent,
            runCustomSeedBootstrap = runCustomSeedBootstrap,
            localMediaPlatform = localMediaPlatform,
        ).also { store = it }
        withContext(mainDisp) {
            if (!autoStartStartupLoads && runCustomSeedBootstrap == null) {
                createdStore.onForegroundStart()
            }
            block(createdStore, openedDb, engine, prefs, secrets, platform)
        }
    } catch (t: Throwable) {
        primaryFailure = t
        throw t
    } finally {
        var teardownFailure: Throwable? = null
        try {
            val currentDb = db
            val currentScope = scope
            if (currentDb != null && currentScope != null) {
                closeDatabaseAfterWork(
                    scope = currentScope,
                    db = currentDb,
                    store = store,
                    onBeforeJoin = {
                        withContext(mainDisp) { store?.onCleared() }
                    },
                )
            } else {
                withContext(NonCancellable) {
                    withContext(mainDisp) { store?.onCleared() }
                    scope?.coroutineContext?.get(Job)?.cancelAndJoin()
                    store?.awaitDetachedShutdownWork()
                }
                db?.close()
            }
        } catch (t: Throwable) {
            teardownFailure = t
        } finally {
            offlineOkClient?.shutdownForTest()
            runCatching { tempDir?.deleteRecursively() }
            Dispatchers.resetMain()
            mainExecutor.shutdownNow()
        }
        if (teardownFailure != null) {
            val primary = primaryFailure
            if (primary != null) {
                primary.addSuppressed(teardownFailure)
            } else {
                throw teardownFailure
            }
        }
    }
}
