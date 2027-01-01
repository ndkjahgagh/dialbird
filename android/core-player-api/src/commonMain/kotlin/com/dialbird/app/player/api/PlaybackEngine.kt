package com.dialbird.app.player.api

import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.TuneTimingBreakdown
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

data class ExternalSubtitleConfig(
    val url: String,
    val mimeType: String,
    val language: String = "",
    val label: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isHearingImpaired: Boolean = false,
    val streamId: Long? = null,
) {
    override fun toString(): String =
        "ExternalSubtitleConfig(mimeType=$mimeType, language=$language, label=$label, isDefault=$isDefault, isForced=$isForced, isHearingImpaired=$isHearingImpaired, streamId=$streamId, hasUrl=${url.isNotBlank()})"
}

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
    /** Disable built-in captions too, before the first frame of the new item. */
    val subtitlesDisabled: Boolean = false,
) {
    /** Default subtitles come first so first-default-wins players (Media3/AVPlayer) pick the right track. */
    val activeSubtitles: List<ExternalSubtitleConfig>
        get() = if (subtitlesDisabled) emptyList() else externalSubtitles.sortedByDescending { it.isDefault }

    // A persistent mpv instance keeps sid=no across files unless reset on the next fresh open.
    val mpvSubtitleSelection: String?
        get() = when {
            subtitlesDisabled -> "no"
            preserveTrackOverrides -> null
            else -> "auto"
        }

    /** Swift-friendly helper to toggle playWhenReady without exposing all 19 data-class copy parameters. */
    fun withPlayWhenReady(playWhenReady: Boolean): SlotPlaybackConfig = copy(playWhenReady = playWhenReady)

    override fun toString(): String =
        "SlotPlaybackConfig(channelId=$channelId, isLive=$isLive, isMultiView=$isMultiView, forcedFormat=$forcedFormat, playWhenReady=$playWhenReady, externalSubtitlesCount=${externalSubtitles.size}, subtitlesDisabled=$subtitlesDisabled)"
}

enum class SlotPlaybackStatus {
    IDLE,
    BUFFERING,
    READY,
    ENDED,
    ERROR,
}

/** Tri-state provider capacity lease status separating unmetered playback from a lost quota lease (T05). */
enum class SlotLeaseState {
    UNMETERED,
    HELD,
    LOST,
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
    /** The stream requires a DRM scheme (e.g. Widevine or license-server ClearKey) this engine cannot play. */
    val isDrmUnsupported: Boolean = false,
    /** The playback engine itself could not be loaded or initialized (e.g. missing/quarantined native player library). */
    val isEngineUnavailable: Boolean = false,
    /**
     * With [isEngineUnavailable]: the native player library itself could not be loaded (missing, quarantined or
     * rejected binary), so every later open will fail too. False for transient per-instance init failures
     * (e.g. a render-context timeout), which must not raise a persistent "engine unavailable" status.
     */
    val isEngineLibraryUnavailable: Boolean = false,
    /**
     * The player's own origin/zone (SSRF) policy blocked the stream or one of its redirects/sub-resources;
     * the provider did not refuse it. Only meaningful together with a non-null [transportErrorMessage].
     */
    val isBlockedByNetworkPolicy: Boolean = false,
    val isTransientTransportError: Boolean = false,
    /** Primary HTTP 200 ended with zero body bytes. Never infer this from a parser error alone. */
    val emptyHttpResponse: Boolean = false,
    /** A second player also failed to start a file whose format or codec the first one could not handle. */
    val isUnplayableInEveryPlayer: Boolean = false,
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

    /** A confirmed video stall, emitted once per incident by the rendering engine. */
    fun onVideoStall(slotId: Int, channelId: String) = Unit
    fun onPlayWhenReadyChanged(slotId: Int, playWhenReady: Boolean) = Unit
    fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) = Unit
    fun onTracksChanged(slotId: Int) = Unit
    fun onCuesChanged(slotId: Int, cues: List<TextCue>) = Unit
    fun onSeekableChanged(slotId: Int, isSeekable: Boolean) = Unit
    /** Fired once the playback backend confirms a requested seek has reached [confirmedPositionMs] (P06). */
    fun onSeekCompleted(slotId: Int, confirmedPositionMs: Long) = Unit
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
    val isRadio: Boolean = false,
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

    /** Optional measured payload at this event. Do not infer bytes from elapsed time or encoded bitrate. */
    fun mediaBytesRead(slotId: Int, prepGen: Long): Long? = null
    fun hasActivePlayback(): Boolean = slots.value.values.any {
        (it.status == SlotPlaybackStatus.BUFFERING || it.status == SlotPlaybackStatus.READY) &&
            (it.isPlaying || it.playWhenReady)
    }
    fun supportsSoftwareVideoOrAudioDecoding(): Boolean = supportsSoftwareVideoDecoder()
    fun supportsJellyfinFfmpegAudio(): Boolean = false
    fun setBackgroundAudioOnly(enabled: Boolean) {}
    fun setFocusedAudioSlot(slotId: Int) {}
    fun updateCaptionOffsetMs(offsetMs: Long) {}
    /** M266: Applies visual caption style preferences (scale, text color, background box, edge). */
    fun updateCaptionStyle(style: CaptionStylePrefs) {}
    /** M248: Pushes per-slot Multi-View resolution/FPS caps so hero/zoomed tiles stay crisp. */
    fun updateMultiViewSlotVideoCap(slotId: Int, maxWidth: Int, maxHeight: Int, maxFps: Int) {}
    fun updateAudioSyncOffsetMs(offsetMs: Int) {}
    fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {}
    /** v3.6.0: Live libmpv picture adjustments (contrast/brightness/saturation/gamma/hue/sharpen). */
    fun updatePictureAdjustments(slotId: Int, adjustments: PictureAdjustments) {}
    fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {}
    fun releaseAll() {
        slots.value.keys.toList().forEach(::releaseSlot)
    }
    fun addListener(listener: PlaybackEngineListener) {}
    fun removeListener(listener: PlaybackEngineListener) {}

    /**
     * Owner token this engine registers with `StreamCapacity.device` for [slotId]'s viewer lease, or null when the
     * engine does not lease per slot. Lets shared multi-view code check `StreamCapacity.device.owns(...)` (D-06).
     */
    fun capacityLeaseOwner(slotId: Int): Any? = null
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

    /** Engines that support retaining queued items when [clearItems] is false should override this method. */
    fun stop(clearItems: Boolean) = stop()
    fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) play() else pause()
    }
    fun currentPositionMs(): Long? = null
    /** Confirmed presentation position (never speculative pre-seek target) used for persistence & remote reporting (P06). */
    fun confirmedPositionMs(): Long? = currentPositionMs()
    /** In-flight seek target awaiting backend confirmation, or null when no seek is pending (P06). */
    fun pendingSeekPositionMs(): Long? = null
    /** Backend-reported currently seekable media range, or null if unavailable (T04). */
    fun seekableRangeMs(): SeekableRangeMs? = null
    fun durationMs(): Long? = null
    fun bufferedPositionMs(): Long = 0L
    fun currentLiveOffsetMs(): Long? = null
    fun liveBehindOffsetMs(): Long = 0L
    fun jumpToLiveEdge(): Boolean = false
    fun resetRetryFlags() {}
    fun markFormatFlipAttempted() {}
    fun markAudioExtensionRetryAttempted() {}
    fun markCodecRetryAttempted() {}
    fun markJellyfinTranscodeFallbackAttempted() {}
    fun ownsCapacityLease(): Boolean = false
    /**
     * Tri-state capacity lease status; defaults to HELD/LOST from [ownsCapacityLease] until overridden (T05).
     * Fails closed (`LOST`) when [ownsCapacityLease] is `false` so quota-bound handles that omit an override
     * never silently resume a dropped lease (e.g. `SinglePlaybackCoordinator` and `TestStoreHarness`).
     * Unmetered handles (local media, Plex, Jellyfin VOD, offline/saved recordings) MUST override this
     * to return [SlotLeaseState.UNMETERED].
     */
    fun capacityLeaseState(): SlotLeaseState =
        if (ownsCapacityLease()) SlotLeaseState.HELD else SlotLeaseState.LOST
    /** Optional per-stage tune latency breakdown for the current open attempt (Live Dispatcharr). */
    fun tuneTimingBreakdown(): TuneTimingBreakdown? = null
}

/**
 * Shared live-edge math for libmpv slot handles (Android & Desktop) using observed
 * `time-pos`, `demuxer-cache-time`, and `seekable` properties (`M224`).
 */
object LibMpvLiveEdgeMath {
    fun computeLiveOffsetMs(
        isLive: Boolean,
        isSeekable: Boolean,
        timePosSec: Double,
        cacheEndSec: Double,
    ): Long? {
        if (!isLive || !isSeekable || !timePosSec.isFinite() || !cacheEndSec.isFinite() || cacheEndSec <= 0.0) {
            return null
        }
        return ((cacheEndSec - timePosSec) * 1000.0).toLong().coerceAtLeast(0L)
    }

    fun computeLiveEdgeSeekSec(
        isLive: Boolean,
        isSeekable: Boolean,
        cacheEndSec: Double,
    ): Double? {
        if (!isLive || !isSeekable || !cacheEndSec.isFinite() || cacheEndSec <= 0.0) {
            return null
        }
        return (cacheEndSec - 1.0).coerceAtLeast(0.0)
    }

    /**
     * Parses libmpv's `demuxer-cache-state` JSON into the active `(startSec, endSec)` seekable range (T04).
     *
     * Prefers `"seekable-ranges"` containing [currentTimeSec] (or the closest/latest valid range on live
     * discontinuities), falling back to `(cache-end - cache-duration, cache-end)` when ranges are omitted.
     */
    fun parseSeekableRangeSec(
        cacheStateJson: String?,
        currentTimeSec: Double?,
    ): Pair<Double, Double>? {
        val raw = cacheStateJson?.trim()
        if (raw.isNullOrEmpty()) return null
        val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null

        val rangesElement = root["seekable-ranges"] as? JsonArray
        if (rangesElement != null && rangesElement.isNotEmpty()) {
            val validRanges = ArrayList<Pair<Double, Double>>(rangesElement.size)
            for (elem in rangesElement) {
                val obj = elem as? JsonObject ?: continue
                val start = obj["start"]?.jsonPrimitive?.doubleOrNull ?: continue
                val end = obj["end"]?.jsonPrimitive?.doubleOrNull ?: continue
                if (start.isFinite() && end.isFinite() && start >= 0.0 && end > start) {
                    validRanges.add(start to end)
                }
            }
            if (validRanges.isNotEmpty()) {
                if (currentTimeSec != null && currentTimeSec.isFinite()) {
                    val containing = validRanges.lastOrNull { (s, e) -> currentTimeSec >= s && currentTimeSec <= e }
                    if (containing != null) return containing
                    val nearby = validRanges.minByOrNull { (s, e) ->
                        when {
                            currentTimeSec < s -> s - currentTimeSec
                            currentTimeSec > e -> currentTimeSec - e
                            else -> 0.0
                        }
                    }
                    if (nearby != null) {
                        val dist = when {
                            currentTimeSec < nearby.first -> nearby.first - currentTimeSec
                            currentTimeSec > nearby.second -> currentTimeSec - nearby.second
                            else -> 0.0
                        }
                        if (dist <= 2.0) return nearby
                    }
                }
                return validRanges.maxByOrNull { it.second }
            }
        }

        val cacheEnd = root["cache-end"]?.jsonPrimitive?.doubleOrNull
        if (cacheEnd != null && cacheEnd.isFinite() && cacheEnd > 0.0) {
            val cacheDuration = root["cache-duration"]?.jsonPrimitive?.doubleOrNull
            if (cacheDuration != null && cacheDuration.isFinite() && cacheDuration > 0.0) {
                val start = (cacheEnd - cacheDuration).coerceAtLeast(0.0)
                if (cacheEnd > start) return start to cacheEnd
            }
            if (currentTimeSec != null && currentTimeSec.isFinite() && currentTimeSec >= 0.0 && cacheEnd > currentTimeSec) {
                return currentTimeSec to cacheEnd
            }
        }
        return null
    }
}
