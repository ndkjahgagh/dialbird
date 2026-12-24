package com.dialbird.app.vm.core

import kotlinx.coroutines.job
import kotlinx.coroutines.CoroutineStart
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Opaque slot handle representing one multi-view playback tile in [TilePlayback], free of
 * `IptvPlayerPool.ManagedSlot` or Media3 types.
 */
interface TileSlot {
    val slotIndex: Int
    val isMultiViewMode: Boolean
    val prepGen: Long
    val currentChannelId: String
    val currentStreamUrl: String
    val currentFormat: StreamFormat
    val preferExtensionAudio: Boolean
    val formatFlipAttempted: Boolean get() = false
    val status: SlotPlaybackStatus
    val isConnecting: Boolean
    val hasError: Boolean
    /** Token registered with StreamCapacity.device (on Android, the underlying ManagedSlot). */
    val capacityOwner: Any
}

/**
 * The multi-view playback surface used by [com.dialbird.app.vm.MultiViewController].
 */
interface TilePlayback {
    fun getSlot(slotIndex: Int): TileSlot?
    fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>)
    fun stopStream(slot: TileSlot, clearItems: Boolean = true)
    fun releaseSlot(slotIndex: Int)
    fun releaseMultiViewSlots()
    fun setFocusedAudioSlot(focusedSlotIndex: Int)
    fun updateAudioSyncOffsetMs(offsetMs: Int)
    fun getOrCreateSlot(
        slotIndex: Int,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean = false,
        config: PlayerEngineConfig = PlayerEngineConfig(),
        isLiveContent: Boolean = true,
    ): TileSlot
    fun playStream(
        slot: TileSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
    )
    fun resetSlotRetryFlags(slotIndex: Int)
    fun updateMultiViewTileVideoCaps(
        layout: String,
        focusedSlotIndex: Int,
        tileCount: Int,
        smartScalingEnabled: Boolean,
    )
}

/** Prefs, the decoder probe and process-death tile ids used by multi-view. */
interface MultiViewPlatform {
    fun probeRecommendedDecoderCap(): Int
    fun hasDecoderCapPref(): Boolean
    fun putDecoderCap(cap: Int)
    fun putSmartScaling(enabled: Boolean)
    fun readSavedTileIds(): List<String>?
    fun saveTileIds(ids: ArrayList<String>)
    fun clearSavedTileIds()
}

/** Room access for multi-view (caller picks the dispatcher and holds configMutex). */
interface MultiViewStore {
    suspend fun channelById(channelId: String): ChannelEntity?
    suspend fun savePresetIfRoom(entity: MultiViewPresetEntity, maxPresets: Int): Boolean
    suspend fun deletePreset(id: String)
}

class RoomMultiViewStore(private val dbProvider: () -> DialbirdDatabase) : MultiViewStore {
    override suspend fun channelById(channelId: String): ChannelEntity? = dbProvider().channelDao().getById(channelId)

    override suspend fun savePresetIfRoom(entity: MultiViewPresetEntity, maxPresets: Int): Boolean {
        val db = dbProvider()
        return db.runInWriteTransaction {
            val existing = db.multiViewPresetDao().getAll()
            if (existing.none { it.id == entity.id } && existing.size >= maxPresets) {
                false
            } else {
                db.multiViewPresetDao().upsert(entity)
                true
            }
        }
    }

    override suspend fun deletePreset(id: String) = dbProvider().multiViewPresetDao().deleteById(id)
}

/**
 * Pure [TilePlayback] adapter over `:core-player-api`'s [PlaybackEngine] for JVM / Desktop hosts.
 * Android uses `AndroidMedia3TilePlayback` directly over `IptvPlayerPool`.
 */
class PlaybackEngineTilePlayback(
    private val engine: PlaybackEngine,
    private val scope: CoroutineScope,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val onVideoCapsChanged: ((layout: String, focusedSlotIndex: Int, tileCount: Int, smartScalingEnabled: Boolean) -> Unit)? = null,
) : TilePlayback {

    /** An open that fails must not end the app when [scope] has no handler of its own. */
    private val openExceptionHandler = scope.coroutineContext[CoroutineExceptionHandler]
        ?: CoroutineExceptionHandler { _, e -> println("Tile open failed: ${e::class.simpleName}") }
    private val slotConfigs = SynchronizedVmMap<Int, PlayerEngineConfig>()
    private val preferExtAudioMap = SynchronizedVmMap<Int, Boolean>()
    private val multiViewSlotFlags = SynchronizedVmMap<Int, Boolean>()
    private val slotOpenLock = SynchronizedObject()
    private val slotOpenJobs = HashMap<Int, Job>()
    private val slotOpenGens = HashMap<Int, Long>()
    private val slotActiveOpen = HashMap<Int, Boolean>()
    private val nextOpenGen = VmAtomicLong(0L)
    private val slotCacheLock = SynchronizedObject()
    private val cachedSlots = HashMap<Int, EngineTileSlot>()

    private fun cachedSlotFor(slotIndex: Int, fallbackMultiView: Boolean = true): EngineTileSlot =
        synchronized(slotCacheLock) {
            cachedSlots.getOrPut(slotIndex) { EngineTileSlot(slotIndex, fallbackMultiView) }
        }

    private inner class EngineTileSlot(
        override val slotIndex: Int,
        private val fallbackMultiView: Boolean = true,
    ) : TileSlot {
        private val st: PlayerSlotState? get() = engine.slots.value[slotIndex]
        override val isMultiViewMode: Boolean get() = multiViewSlotFlags[slotIndex] ?: st?.isMultiView ?: fallbackMultiView
        override val prepGen: Long get() = st?.prepGen ?: 0L
        override val currentChannelId: String get() = st?.channelId.orEmpty()
        override val currentStreamUrl: String get() = st?.currentStreamUrl.orEmpty()
        override val currentFormat: StreamFormat get() = st?.format ?: StreamFormat.AUTO
        override val preferExtensionAudio: Boolean
            get() = st?.preferExtensionAudio ?: (preferExtAudioMap[slotIndex] == true)
        override val formatFlipAttempted: Boolean get() = st?.formatFlipAttempted ?: false
        override val status: SlotPlaybackStatus get() = st?.status ?: SlotPlaybackStatus.IDLE
        override val isConnecting: Boolean get() = st?.isConnecting ?: false
        override val hasError: Boolean get() = st?.status == SlotPlaybackStatus.ERROR
        override val capacityOwner: Any get() = engine.capacityLeaseOwner(slotIndex) ?: this
    }

    override fun getSlot(slotIndex: Int): TileSlot? =
        if (engine.hasSlot(slotIndex)) {
            cachedSlotFor(slotIndex)
        } else {
            synchronized(slotCacheLock) { cachedSlots.remove(slotIndex) }
            null
        }

    override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) {
        val knownSlots = LinkedHashSet<Int>().apply {
            addAll(engine.slots.value.keys)
            synchronized(slotOpenLock) { addAll(slotOpenJobs.keys) }
            addAll(multiViewSlotFlags.snapshot().keys)
            synchronized(slotCacheLock) { addAll(cachedSlots.keys) }
        }
        knownSlots
            .filter { it !in keepSlots }
            .forEach(::releaseSlot)
    }

    override fun stopStream(slot: TileSlot, clearItems: Boolean) {
        val jobToCancel = synchronized(slotOpenLock) {
            slotActiveOpen[slot.slotIndex] = false
            slotOpenGens[slot.slotIndex] = nextOpenGen.incrementAndGet()
            slotOpenJobs.remove(slot.slotIndex)
        }
        jobToCancel?.cancel()
        engine.acquireSlot(slot.slotIndex).stop(clearItems)
    }

    override fun releaseSlot(slotIndex: Int) {
        val jobToCancel = synchronized(slotOpenLock) {
            slotActiveOpen.remove(slotIndex)
            slotOpenGens[slotIndex] = nextOpenGen.incrementAndGet()
            slotOpenJobs.remove(slotIndex)
        }
        jobToCancel?.cancel()
        multiViewSlotFlags.remove(slotIndex)
        slotConfigs.remove(slotIndex)
        preferExtAudioMap.remove(slotIndex)
        synchronized(slotCacheLock) { cachedSlots.remove(slotIndex) }
        engine.releaseSlot(slotIndex)
    }

    override fun releaseMultiViewSlots() {
        val mvSlots = LinkedHashSet<Int>()
        for ((slotId, state) in engine.slots.value) {
            if (state.isMultiView) mvSlots.add(slotId)
        }
        for ((slotId, isMv) in multiViewSlotFlags.snapshot()) {
            if (isMv) mvSlots.add(slotId)
        }
        mvSlots.forEach(::releaseSlot)
    }

    override fun setFocusedAudioSlot(focusedSlotIndex: Int) {
        engine.setFocusedAudioSlot(focusedSlotIndex)
    }

    override fun updateAudioSyncOffsetMs(offsetMs: Int) {
        engine.updateAudioSyncOffsetMs(offsetMs)
    }

    override fun getOrCreateSlot(
        slotIndex: Int,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        config: PlayerEngineConfig,
        isLiveContent: Boolean,
    ): TileSlot {
        slotConfigs[slotIndex] = config
        preferExtAudioMap[slotIndex] = preferExtensionAudio
        multiViewSlotFlags[slotIndex] = isMultiView
        engine.acquireSlot(slotIndex)
        return cachedSlotFor(slotIndex, fallbackMultiView = isMultiView)
    }

    override fun playStream(
        slot: TileSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean,
        forcedFormat: StreamFormat,
    ) {
        val slotId = slot.slotIndex
        val isMv = slot.isMultiViewMode
        multiViewSlotFlags[slotId] = isMv
        val handle = engine.acquireSlot(slotId)
        val cfg = SlotPlaybackConfig(
            channelId = channelId,
            isLive = isLive,
            isMultiView = isMv,
            forcedFormat = forcedFormat,
            playWhenReady = true,
            preferExtensionAudio = slot.preferExtensionAudio,
            enableMediaSession = !isMv,
            engineConfig = slotConfigs[slotId] ?: PlayerEngineConfig(),
        )
        var previousJob: Job? = null
        val job: Job = synchronized(slotOpenLock) {
            previousJob = slotOpenJobs.remove(slotId)
            val gen = nextOpenGen.incrementAndGet()
            slotOpenGens[slotId] = gen
            slotActiveOpen[slotId] = true
            val created = scope.launch(mainImmediate + openExceptionHandler, start = CoroutineStart.LAZY) {
                try {
                    val stillCurrentBeforeOpen = synchronized(slotOpenLock) { slotOpenGens[slotId] == gen }
                    if (!stillCurrentBeforeOpen) return@launch
                    handle.open(request, cfg)
                    ensureActive()
                    val shouldStopStale = synchronized(slotOpenLock) {
                        slotOpenGens[slotId] != gen && slotActiveOpen[slotId] != true
                    }
                    if (shouldStopStale) {
                        handle.stop(clearItems = true)
                    }
                } finally {
                    val self = coroutineContext.job
                    synchronized(slotOpenLock) {
                        if (slotOpenJobs[slotId] === self) {
                            slotOpenJobs.remove(slotId)
                        }
                    }
                }
            }
            slotOpenJobs[slotId] = created
            created
        }
        previousJob?.cancel()
        job.start()
    }

    override fun resetSlotRetryFlags(slotIndex: Int) {
        engine.acquireSlot(slotIndex).resetRetryFlags()
    }

    override fun updateMultiViewTileVideoCaps(
        layout: String,
        focusedSlotIndex: Int,
        tileCount: Int,
        smartScalingEnabled: Boolean,
    ) {
        val clampedCount = tileCount.coerceIn(1, 4)
        val mvFlags = multiViewSlotFlags.snapshot()
        for ((slotId, isMv) in mvFlags) {
            if (!isMv) continue
            val prev = slotConfigs[slotId] ?: PlayerEngineConfig()
            val updated = prev.copy(multiViewTileCount = clampedCount)
            if (updated != prev) {
                slotConfigs[slotId] = updated
                if (engine.hasSlot(slotId)) {
                    engine.applyLiveSettings(slotId, updated, VideoAspectMode.FIT)
                }
            }
            // M248: Forward per-slot video cap so hero/focused/zoomed Multi-View tiles lift the qHD@30 ceiling.
            val cap = MultiViewBudgetPolicy.computeTileVideoCap(
                layout = layout,
                tileIndex = slotId,
                focusedTileIndex = focusedSlotIndex,
                tileCount = clampedCount,
                memoryTier = DeviceMemoryTier.STANDARD,
                smartScalingEnabled = smartScalingEnabled,
            )
            engine.updateMultiViewSlotVideoCap(
                slotId = slotId,
                maxWidth = cap.maxWidth,
                maxHeight = cap.maxHeight,
                maxFps = cap.maxFrameRate,
            )
        }
        onVideoCapsChanged?.invoke(layout, focusedSlotIndex, clampedCount, smartScalingEnabled)
    }
}
