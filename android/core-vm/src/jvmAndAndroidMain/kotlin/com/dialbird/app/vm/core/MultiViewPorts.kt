package com.dialbird.app.vm.core

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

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
) : TilePlayback {

    private val slotConfigs = ConcurrentHashMap<Int, PlayerEngineConfig>()
    private val preferExtAudioMap = ConcurrentHashMap<Int, Boolean>()

    private inner class EngineTileSlot(
        override val slotIndex: Int,
        private val fallbackMultiView: Boolean = true,
    ) : TileSlot {
        private val st: PlayerSlotState? get() = engine.slots.value[slotIndex]
        override val isMultiViewMode: Boolean get() = st?.isMultiView ?: fallbackMultiView
        override val prepGen: Long get() = st?.prepGen ?: 0L
        override val currentChannelId: String get() = st?.channelId.orEmpty()
        override val currentStreamUrl: String get() = st?.currentStreamUrl.orEmpty()
        override val currentFormat: StreamFormat get() = st?.format ?: StreamFormat.AUTO
        override val preferExtensionAudio: Boolean
            get() = st?.preferExtensionAudio ?: (preferExtAudioMap[slotIndex] == true)
        override val status: SlotPlaybackStatus get() = st?.status ?: SlotPlaybackStatus.IDLE
        override val isConnecting: Boolean get() = st?.isConnecting ?: false
        override val hasError: Boolean get() = st?.status == SlotPlaybackStatus.ERROR
        override val capacityOwner: Any get() = this
    }

    override fun getSlot(slotIndex: Int): TileSlot? =
        if (engine.hasSlot(slotIndex)) EngineTileSlot(slotIndex) else null

    override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) {
        engine.slots.value.keys
            .filter { it !in keepSlots }
            .forEach { slotId ->
                slotConfigs.remove(slotId)
                preferExtAudioMap.remove(slotId)
                engine.releaseSlot(slotId)
            }
    }

    override fun stopStream(slot: TileSlot, clearItems: Boolean) {
        engine.acquireSlot(slot.slotIndex).stop(clearItems)
    }

    override fun releaseSlot(slotIndex: Int) {
        slotConfigs.remove(slotIndex)
        preferExtAudioMap.remove(slotIndex)
        engine.releaseSlot(slotIndex)
    }

    override fun releaseMultiViewSlots() {
        engine.slots.value.entries
            .filter { it.value.isMultiView }
            .map { it.key }
            .forEach { releaseSlot(it) }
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
        engine.acquireSlot(slotIndex)
        return EngineTileSlot(slotIndex, fallbackMultiView = isMultiView)
    }

    override fun playStream(
        slot: TileSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean,
        forcedFormat: StreamFormat,
    ) {
        val handle = engine.acquireSlot(slot.slotIndex)
        val cfg = SlotPlaybackConfig(
            channelId = channelId,
            isLive = isLive,
            isMultiView = slot.isMultiViewMode,
            forcedFormat = forcedFormat,
            playWhenReady = true,
            preferExtensionAudio = slot.preferExtensionAudio,
            enableMediaSession = !slot.isMultiViewMode,
            engineConfig = slotConfigs[slot.slotIndex] ?: PlayerEngineConfig(),
        )
        scope.launch(mainImmediate) {
            handle.open(request, cfg)
        }
    }

    override fun resetSlotRetryFlags(slotIndex: Int) {
        engine.acquireSlot(slotIndex).resetRetryFlags()
    }

    override fun updateMultiViewTileVideoCaps(
        layout: String,
        focusedSlotIndex: Int,
        tileCount: Int,
        smartScalingEnabled: Boolean,
    ) = Unit
}
