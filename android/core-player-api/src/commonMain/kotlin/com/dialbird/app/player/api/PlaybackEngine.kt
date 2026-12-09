package com.dialbird.app.player.api

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import kotlinx.coroutines.flow.StateFlow

data class ExternalSubtitleConfig(
    val url: String,
    val mimeType: String,
    val language: String = "",
    val label: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
)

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
    val backupDnsAttempted: Boolean = false,
    val externalSubtitles: List<ExternalSubtitleConfig> = emptyList(),
)

enum class SlotPlaybackStatus {
    IDLE,
    BUFFERING,
    READY,
    ENDED,
    ERROR,
}

data class SlotErrorEvent(
    val errorCode: PlaybackErrorCode = PlaybackErrorCode.UNAVAILABLE,
    val rawErrorCode: Int = 0,
    val localizedMessage: String? = null,
    val httpStatusCode: Int? = null,
    val retryAfterHeader: String? = null,
    val transportErrorMessage: String? = null,
    val isBehindLiveWindow: Boolean = false,
    val isUnrecognizedFormat: Boolean = false,
    val isAudioDecoderError: Boolean = false,
    val isDecoderFailure: Boolean = false,
    val isCodecResourceExhausted: Boolean = false,
)

interface PlaybackEngineListener {
    fun onPoolChanged() = Unit
    fun onPlaybackActivityChanged() = Unit
    fun onVideoFormatChanged(
        slotId: Int,
        width: Int,
        height: Int,
        fps: Int,
        fpsFloat: Float,
        displayAspectRatio: Float,
        hdrFormat: String,
    ) = Unit
    fun onFirstVideoFrame(slotId: Int, streamUrl: String) = Unit
    fun onPlayWhenReadyChanged(slotId: Int, playWhenReady: Boolean) = Unit
    fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) = Unit
    fun onTracksChanged(slotId: Int) = Unit
    fun onCuesChanged(slotId: Int, cues: List<TextCue>) = Unit
    fun onSeekableChanged(slotId: Int, isSeekable: Boolean) = Unit
    fun onExternalPlaybackCommand(slotId: Int, wantPlay: Boolean) = Unit
    fun onExternalStopCommand(slotId: Int) = Unit
    fun onStreamEnded(slotId: Int) = Unit
    fun onStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) = Unit
    fun onSlotError(slotId: Int, event: SlotErrorEvent) = Unit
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
    val prepGen: Long = 0L,
    val currentStreamUrl: String = "",
    val preferExtensionAudio: Boolean = false,
    val hasMediaItem: Boolean = false,
    val hasMediaSession: Boolean = false,
    val formatFlipAttempted: Boolean = false,
    val audioExtensionRetryAttempted: Boolean = false,
    val codecRetryAttempted: Boolean = false,
    val backupDnsAttempted: Boolean = false,
    val jellyfinTranscodeFallbackAttempted: Boolean = false,
    val hdrFormat: String = "SDR",
    val isConnecting: Boolean = false,
    val audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
    val activeEngineBackend: String = "",
    val dolbyVisionProfile: Int = 0,
    val audioObjectFormat: String = "",
    val isImaxEnhanced: Boolean = false,
) {
    override fun toString(): String = "PlayerSlotState([redacted])"

    val clampedAudioGainPercent: Int
        get() = PlaybackConstants.clampAudioGainPercent(audioGainPercent)
}

interface PlaybackEngine {
    val slots: StateFlow<Map<Int, PlayerSlotState>>
    fun acquireSlot(slotId: Int): PlayerSlotHandle
    fun releaseSlot(slotId: Int)
    fun supportsSoftwareVideoDecoder(): Boolean
    fun recommendedMaxMultiViewSlots(): Int

    fun hasSlot(slotId: Int): Boolean = slotId in slots.value
    fun hasActivePlayback(): Boolean = slots.value.values.any { it.isPlaying || it.playWhenReady }
    fun supportsSoftwareVideoOrAudioDecoding(): Boolean = supportsSoftwareVideoDecoder()
    fun supportsJellyfinFfmpegAudio(): Boolean = false
    fun setBackgroundAudioOnly(enabled: Boolean) {}
    fun setFocusedAudioSlot(slotId: Int) {}
    fun updateCaptionOffsetMs(offsetMs: Long) {}
    fun updateAudioSyncOffsetMs(offsetMs: Int) {}
    fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {}
    fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {}
    fun releaseAll() {
        slots.value.keys.toList().forEach(::releaseSlot)
    }
    fun addListener(listener: PlaybackEngineListener) {}
    fun removeListener(listener: PlaybackEngineListener) {}
}

interface PlayerSlotHandle {
    /** `@Throws` so a Kotlin failure surfaces as a Swift error instead of terminating the Apple app (audit C08). */
    @Throws(Exception::class)
    suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun stop()
    fun setVolume(volume: Float)
    fun setPlaybackSpeed(speed: Float)
    fun setAudioDelayMs(delayMs: Long)
    fun setLoudnessMode(mode: BroadcastLoudnessMode)
    fun setAudioGainPercent(percent: Int) {}
    fun selectTrack(type: TrackType, trackId: String?)
    fun setVideoDecoderOverride(mode: VideoDecoderMode?)
    fun snapshotDiagnostics(): StreamDiagnosticsSnapshot

    fun stop(clearItems: Boolean) = stop()
    fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) play() else pause()
    }
    fun currentPositionMs(): Long? = null
    fun durationMs(): Long? = null
    fun bufferedPositionMs(): Long = 0L
    fun currentLiveOffsetMs(): Long? = null
    fun liveBehindOffsetMs(): Long = 0L
    fun jumpToLiveEdge(): Boolean = true
    fun resetRetryFlags() {}
    fun markFormatFlipAttempted() {}
    fun markAudioExtensionRetryAttempted() {}
    fun markCodecRetryAttempted() {}
    fun markJellyfinTranscodeFallbackAttempted() {}
    fun ownsCapacityLease(): Boolean = true
}
