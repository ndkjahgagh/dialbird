package com.dialbird.app.player.api

import com.dialbird.app.data.config.ResolvedPlaybackRequest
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
import kotlinx.coroutines.flow.StateFlow

data class SlotPlaybackConfig(
    val channelId: String = "",
    val isLive: Boolean = true,
    val isMultiView: Boolean = false,
    val forcedFormat: StreamFormat = StreamFormat.AUTO,
    val playWhenReady: Boolean = true,
    val startPositionMs: Long? = null,
    val isVodReplay: Boolean = false,
    val bypassVodDiskCache: Boolean = false,
    val preserveTrackOverrides: Boolean = false,
    val preferExtensionAudio: Boolean = false,
    val enableMediaSession: Boolean = !isMultiView,
    val engineConfig: PlayerEngineConfig = PlayerEngineConfig(),
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val videoDecoderOverride: VideoDecoderMode? = null,
    val loudnessMode: BroadcastLoudnessMode = engineConfig.broadcastLoudnessMode,
)

enum class SlotPlaybackStatus {
    IDLE,
    BUFFERING,
    READY,
    ENDED,
    ERROR,
}

data class PlayerSlotState(
    val slotId: Int,
    val channelId: String = "",
    val isLive: Boolean = true,
    val isMultiView: Boolean = false,
    val format: StreamFormat = StreamFormat.AUTO,
    val status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
    val playWhenReady: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isSeekable: Boolean = false,
    val firstFrameRendered: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoFps: Int = 0,
    val videoFpsFloat: Float = 0f,
    val displayAspectRatio: Float = 16f / 9f,
    val audioTracks: List<MediaTrackOption> = emptyList(),
    val subtitleTracks: List<MediaTrackOption> = emptyList(),
    val cues: List<TextCue> = emptyList(),
    val errorCode: PlaybackErrorCode = PlaybackErrorCode.NONE,
    val errorMessage: String? = null,
)

interface PlaybackEngine {
    val slots: StateFlow<Map<Int, PlayerSlotState>>
    fun acquireSlot(slotId: Int): PlayerSlotHandle
    fun releaseSlot(slotId: Int)
    fun supportsSoftwareVideoDecoder(): Boolean
    fun recommendedMaxMultiViewSlots(): Int
}

interface PlayerSlotHandle {
    suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun stop()
    fun setVolume(volume: Float)
    fun setPlaybackSpeed(speed: Float)
    fun setAudioDelayMs(delayMs: Long)
    fun setLoudnessMode(mode: BroadcastLoudnessMode)
    fun selectTrack(type: TrackType, trackId: String?)
    fun setVideoDecoderOverride(mode: VideoDecoderMode?)
    fun snapshotDiagnostics(): StreamDiagnosticsSnapshot
}
