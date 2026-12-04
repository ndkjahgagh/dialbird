package com.dialbird.app.vm.core

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat

/**
 * The slice of [IptvPlayerPool] the multi-view controller drives. Parameter names and defaults
 * match the pool, so the moved call sites are unchanged. [PoolTilePlayback] forwards each call.
 */
interface TilePlayback {
    fun getSlot(slotIndex: Int): IptvPlayerPool.ManagedSlot?
    fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>)
    fun stopStream(slot: IptvPlayerPool.ManagedSlot, clearItems: Boolean = true)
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
    ): IptvPlayerPool.ManagedSlot
    fun playStream(
        slot: IptvPlayerPool.ManagedSlot,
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

class PoolTilePlayback(private val pool: IptvPlayerPool) : TilePlayback {
    override fun getSlot(slotIndex: Int): IptvPlayerPool.ManagedSlot? = pool.getSlot(slotIndex)
    override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) = pool.releaseUnusedBeforeAllocate(keepSlots)
    override fun stopStream(slot: IptvPlayerPool.ManagedSlot, clearItems: Boolean) = pool.stopStream(slot, clearItems)
    override fun releaseSlot(slotIndex: Int) = pool.releaseSlot(slotIndex)
    override fun releaseMultiViewSlots() = pool.releaseMultiViewSlots()
    override fun setFocusedAudioSlot(focusedSlotIndex: Int) = pool.setFocusedAudioSlot(focusedSlotIndex)
    override fun updateAudioSyncOffsetMs(offsetMs: Int) = pool.updateAudioSyncOffsetMs(offsetMs)
    // enableMediaSession keeps the pool default (!isMultiView && slotIndex == 0), as the VM call sites did.
    override fun getOrCreateSlot(
        slotIndex: Int,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        config: PlayerEngineConfig,
        isLiveContent: Boolean,
    ): IptvPlayerPool.ManagedSlot = pool.getOrCreateSlot(
        slotIndex = slotIndex,
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        config = config,
        isLiveContent = isLiveContent,
    )
    override fun playStream(
        slot: IptvPlayerPool.ManagedSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean,
        forcedFormat: StreamFormat,
    ) = pool.playStream(slot = slot, channelId = channelId, request = request, isLive = isLive, forcedFormat = forcedFormat)
    override fun resetSlotRetryFlags(slotIndex: Int) = pool.resetSlotRetryFlags(slotIndex)
    override fun updateMultiViewTileVideoCaps(
        layout: String,
        focusedSlotIndex: Int,
        tileCount: Int,
        smartScalingEnabled: Boolean,
    ) = pool.updateMultiViewTileVideoCaps(
        layout = layout,
        focusedSlotIndex = focusedSlotIndex,
        tileCount = tileCount,
        smartScalingEnabled = smartScalingEnabled,
    )
}

/** Prefs, the decoder probe and the process-death tile ids (savedStateHandle) used by multi-view. */
interface MultiViewPlatform {
    /** MultiViewBudgetPolicy.probeRecommendedDecoderCap(app) */
    fun probeRecommendedDecoderCap(): Int
    /** prefs.contains("mv_decoder_cap") */
    fun hasDecoderCapPref(): Boolean
    fun putDecoderCap(cap: Int)
    fun putSmartScaling(enabled: Boolean)
    /** savedStateHandle.get<ArrayList<String>>(key)?.toList()?.takeIf { it.isNotEmpty() } */
    fun readSavedTileIds(): List<String>?
    fun saveTileIds(ids: ArrayList<String>)
    fun clearSavedTileIds()
}

class AndroidMultiViewPlatform(
    private val app: Application,
    private val prefs: SharedPreferences,
    private val savedStateHandle: SavedStateHandle,
    private val tileIdsKey: String,
) : MultiViewPlatform {
    override fun probeRecommendedDecoderCap(): Int = MultiViewBudgetPolicy.probeRecommendedDecoderCap(app)
    override fun hasDecoderCapPref(): Boolean = prefs.contains("mv_decoder_cap")
    override fun putDecoderCap(cap: Int) {
        prefs.edit().putInt("mv_decoder_cap", cap).apply()
    }
    override fun putSmartScaling(enabled: Boolean) {
        prefs.edit().putBoolean("mv_smart_scaling", enabled).apply()
    }
    override fun readSavedTileIds(): List<String>? =
        savedStateHandle.get<ArrayList<String>>(tileIdsKey)?.toList()?.takeIf { it.isNotEmpty() }
    override fun saveTileIds(ids: ArrayList<String>) {
        savedStateHandle[tileIdsKey] = ids
    }
    override fun clearSavedTileIds() {
        savedStateHandle.remove<ArrayList<String>>(tileIdsKey)
    }
}

/** Room access for multi-view (the caller picks the dispatcher and holds configMutex). */
interface MultiViewStore {
    /** db.channelDao().getById(channelId) */
    suspend fun channelById(channelId: String): ChannelEntity?
    /** The preset-save transaction: refuses a new id once [maxPresets] exist, else upserts. */
    suspend fun savePresetIfRoom(entity: MultiViewPresetEntity, maxPresets: Int): Boolean
    /** db.multiViewPresetDao().deleteById(id) */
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
