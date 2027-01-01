package com.dialbird.app

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal object NoOpPlayerSlotHandle : PlayerSlotHandle {
    override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
    override fun play() = Unit
    override fun pause() = Unit
    override fun stop() = Unit
    override fun seekTo(positionMs: Long) = Unit
    override fun setVolume(volume: Float) = Unit
    override fun setPlaybackSpeed(speed: Float) = Unit
    override fun setAudioDelayMs(delayMs: Long) = Unit
    override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
    override fun selectTrack(type: TrackType, trackId: String?) = Unit
    override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
    override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
    override fun currentPositionMs(): Long? = null
    override fun durationMs(): Long? = null
}

internal open class NoOpPlaybackEngine(
    private val maxMultiViewSlots: Int = 4,
    private val failOnAcquire: Boolean = false,
) : PlaybackEngine {
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = MutableStateFlow(emptyMap())
    override fun acquireSlot(slotId: Int): PlayerSlotHandle =
        if (failOnAcquire) error("unused") else NoOpPlayerSlotHandle
    override fun releaseSlot(slotId: Int) = Unit
    override fun releaseAll() = Unit
    override fun setFocusedAudioSlot(slotId: Int) = Unit
    override fun supportsSoftwareVideoDecoder(): Boolean = false
    override fun recommendedMaxMultiViewSlots(): Int = maxMultiViewSlots
    override fun addListener(listener: PlaybackEngineListener) = Unit
    override fun removeListener(listener: PlaybackEngineListener) = Unit
}
