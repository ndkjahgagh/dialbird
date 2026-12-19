package com.dialbird.app.vm.core

import android.app.Application
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.Player
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.player.probeRecommendedDecoderCap

/**
 * Android Media3 implementation of [TilePlayback] backing [com.dialbird.app.vm.MultiViewController]
 * over [IptvPlayerPool].
 */
class AndroidMedia3TilePlayback(private val pool: IptvPlayerPool) : TilePlayback {

    private class ManagedTileSlot(
        val managed: IptvPlayerPool.ManagedSlot,
    ) : TileSlot {
        override val slotIndex: Int get() = managed.slotIndex
        override val isMultiViewMode: Boolean get() = managed.isMultiViewMode
        override val prepGen: Long get() = managed.prepGen
        override val currentChannelId: String get() = managed.currentChannelId
        override val currentStreamUrl: String get() = managed.currentStreamUrl
        override val currentFormat: StreamFormat get() = managed.currentFormat
        override val preferExtensionAudio: Boolean get() = managed.preferExtensionAudio
        override val formatFlipAttempted: Boolean get() = managed.formatFlipAttempted
        override val status: SlotPlaybackStatus
            get() {
                val player = managed.player
                if (player.playerError != null) return SlotPlaybackStatus.ERROR
                return when (player.playbackState) {
                    Player.STATE_BUFFERING -> SlotPlaybackStatus.BUFFERING
                    Player.STATE_READY -> SlotPlaybackStatus.READY
                    Player.STATE_ENDED -> SlotPlaybackStatus.ENDED
                    else -> SlotPlaybackStatus.IDLE
                }
            }
        override val isConnecting: Boolean get() = managed.portalJob?.isActive == true
        override val hasError: Boolean get() = managed.player.playerError != null
        override val capacityOwner: Any get() = managed
    }

    override fun getSlot(slotIndex: Int): TileSlot? = pool.getSlot(slotIndex)?.let(::ManagedTileSlot)

    override fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) = pool.releaseUnusedBeforeAllocate(keepSlots)

    override fun stopStream(slot: TileSlot, clearItems: Boolean) {
        val managed = (slot as? ManagedTileSlot)?.managed ?: pool.getSlot(slot.slotIndex) ?: return
        pool.stopStream(managed, clearItems)
    }

    override fun releaseSlot(slotIndex: Int) = pool.releaseSlot(slotIndex)

    override fun releaseMultiViewSlots() = pool.releaseMultiViewSlots()

    override fun setFocusedAudioSlot(focusedSlotIndex: Int) = pool.setFocusedAudioSlot(focusedSlotIndex)

    override fun updateAudioSyncOffsetMs(offsetMs: Int) = pool.updateAudioSyncOffsetMs(offsetMs)

    override fun getOrCreateSlot(
        slotIndex: Int,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        config: PlayerEngineConfig,
        isLiveContent: Boolean,
    ): TileSlot = ManagedTileSlot(
        pool.getOrCreateSlot(
            slotIndex = slotIndex,
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            config = config,
            isLiveContent = isLiveContent,
        ),
    )

    override fun playStream(
        slot: TileSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean,
        forcedFormat: StreamFormat,
    ) {
        val managed = (slot as? ManagedTileSlot)?.managed ?: pool.getSlot(slot.slotIndex) ?: return
        pool.playStream(slot = managed, channelId = channelId, request = request, isLive = isLive, forcedFormat = forcedFormat)
    }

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

class AndroidMultiViewPlatform(
    private val app: Application,
    private val prefs: SharedPreferences,
    private val savedStateHandle: SavedStateHandle,
    private val tileIdsKey: String,
) : MultiViewPlatform {
    override fun probeRecommendedDecoderCap(): Int = MultiViewBudgetPolicy.probeRecommendedDecoderCap(app)
    override fun hasDecoderCapPref(): Boolean = prefs.contains("mv_decoder_cap")
    override fun putDecoderCap(cap: Int) {
        prefs.edit { putInt("mv_decoder_cap", cap) }
    }
    override fun putSmartScaling(enabled: Boolean) {
        prefs.edit { putBoolean("mv_smart_scaling", enabled) }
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
