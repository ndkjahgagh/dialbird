package com.dialbird.app.player

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Android Media3 / ExoPlayer implementation of [PlaybackEngine] delegating to [IptvPlayerPool].
 */
@OptIn(UnstableApi::class)
class AndroidMedia3PlaybackEngine(
    private val pool: IptvPlayerPool,
) : PlaybackEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val handles = LinkedHashMap<Int, AndroidMedia3SlotHandle>()
    private val slotConfigs = LinkedHashMap<Int, SlotPlaybackConfig>()
    private val lastRequests = LinkedHashMap<Int, ResolvedPlaybackRequest>()
    private val decoderOverrides = LinkedHashMap<Int, VideoDecoderMode?>()
    private val cachedDiagnostics = LinkedHashMap<Int, StreamDiagnosticsSnapshot>()

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val observer = object : IptvPlayerPool.SlotEventObserver {
        override fun onSlotUpdated(slotIndex: Int) {
            refreshSlotState(slotIndex)
        }

        override fun onSlotCuesChanged(slotIndex: Int, cues: List<Cue>) {
            val mapped = cues.map { cue ->
                TextCue(
                    text = cue.text?.toString().orEmpty(),
                    line = cue.line.takeIf { it != Cue.DIMEN_UNSET },
                    position = cue.position.takeIf { it != Cue.DIMEN_UNSET },
                    size = cue.size.takeIf { it != Cue.DIMEN_UNSET },
                )
            }
            _slots.update { cur ->
                val prev = cur[slotIndex] ?: PlayerSlotState(slotId = slotIndex)
                cur + (slotIndex to prev.copy(cues = mapped))
            }
        }

        override fun onSlotError(slotIndex: Int, errorCode: PlaybackErrorCode, message: String?) {
            val existing = _slots.value[slotIndex] ?: buildStateFromPool(slotIndex) ?: PlayerSlotState(slotId = slotIndex)
            _slots.update { cur ->
                cur + (
                    slotIndex to existing.copy(
                        status = SlotPlaybackStatus.ERROR,
                        isBuffering = false,
                        isPlaying = false,
                        errorCode = errorCode,
                        errorMessage = message,
                    )
                )
            }
        }

        override fun onSlotRemoved(slotIndex: Int) {
            synchronized(stateLock) {
                cachedDiagnostics.remove(slotIndex)
            }
            _slots.update { it - slotIndex }
        }
    }

    init {
        pool.addSlotEventObserver(observer)
    }

    fun detach() {
        pool.removeSlotEventObserver(observer)
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle = synchronized(stateLock) {
        val handle = handles.getOrPut(slotId) { AndroidMedia3SlotHandle(slotId) }
        if (slotId !in _slots.value) {
            val initial = buildStateFromPool(slotId) ?: PlayerSlotState(slotId = slotId)
            _slots.update { it + (slotId to initial) }
        }
        handle
    }

    override fun releaseSlot(slotId: Int) {
        synchronized(stateLock) {
            handles.remove(slotId)
            slotConfigs.remove(slotId)
            lastRequests.remove(slotId)
            decoderOverrides.remove(slotId)
            cachedDiagnostics.remove(slotId)
        }
        runOnMain {
            pool.releaseSlot(slotId)
        }
        _slots.update { it - slotId }
    }

    override fun supportsSoftwareVideoDecoder(): Boolean = IptvPlayerPool.hasSoftwareVideoDecoder()

    override fun recommendedMaxMultiViewSlots(): Int =
        MultiViewBudgetPolicy.probeRecommendedDecoderCap(pool.appContext)

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun buildStateFromPool(slotId: Int): PlayerSlotState? {
        val managed = pool.getSlot(slotId) ?: return null
        val player = managed.player
        val playbackState = player.playbackState
        val hasError = player.playerError != null
        val status = when {
            hasError -> SlotPlaybackStatus.ERROR
            playbackState == Player.STATE_BUFFERING -> SlotPlaybackStatus.BUFFERING
            playbackState == Player.STATE_READY -> SlotPlaybackStatus.READY
            playbackState == Player.STATE_ENDED -> SlotPlaybackStatus.ENDED
            else -> SlotPlaybackStatus.IDLE
        }
        pool.captureDiagnostics(slotId)?.let { diag ->
            synchronized(stateLock) {
                cachedDiagnostics[slotId] = diag
            }
        }
        val prev = _slots.value[slotId]
        return PlayerSlotState(
            slotId = slotId,
            channelId = managed.currentChannelId,
            isLive = managed.isLiveStream,
            isMultiView = managed.isMultiViewMode,
            format = managed.currentFormat,
            status = status,
            playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying,
            isBuffering = playbackState == Player.STATE_BUFFERING,
            isSeekable = player.isCurrentMediaItemSeekable,
            firstFrameRendered = managed.firstFrameRendered,
            videoWidth = managed.videoWidth,
            videoHeight = managed.videoHeight,
            videoFps = managed.videoFps,
            videoFpsFloat = managed.videoFpsFloat,
            displayAspectRatio = managed.displayAspectRatio,
            audioTracks = pool.getAvailableTracks(slotId, C.TRACK_TYPE_AUDIO),
            subtitleTracks = pool.getAvailableTracks(slotId, C.TRACK_TYPE_TEXT),
            cues = prev?.cues.orEmpty(),
            errorCode = if (hasError) IptvPlayerPool.classifyErrorCode(player.playerError) else PlaybackErrorCode.NONE,
            errorMessage = if (hasError) player.playerError?.localizedMessage else null,
        )
    }

    private fun refreshSlotState(slotId: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { refreshSlotState(slotId) }
            return
        }
        val next = buildStateFromPool(slotId) ?: return
        _slots.update { it + (slotId to next) }
    }

    private inner class AndroidMedia3SlotHandle(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            withContext(Dispatchers.Main.immediate) {
                val decoderOverride = synchronized(stateLock) {
                    val override = config.videoDecoderOverride ?: decoderOverrides[slotId]
                    slotConfigs[slotId] = config.copy(videoDecoderOverride = override)
                    lastRequests[slotId] = request
                    decoderOverrides[slotId] = override
                    override
                }
                val effectiveEngineConfig = config.engineConfig.copy(
                    videoDecoderMode = decoderOverride ?: config.engineConfig.videoDecoderMode,
                    broadcastLoudnessMode = config.loudnessMode,
                )
                val managed = pool.getOrCreateSlot(
                    slotIndex = slotId,
                    isMultiView = config.isMultiView,
                    preferExtensionAudio = config.preferExtensionAudio,
                    enableMediaSession = config.enableMediaSession,
                    config = effectiveEngineConfig,
                    isLiveContent = config.isLive,
                )
                pool.applyLiveSettings(slotId, effectiveEngineConfig, config.aspectMode)
                pool.playStream(
                    slot = managed,
                    channelId = config.channelId.ifBlank { "slot-$slotId" },
                    request = request,
                    isLive = config.isLive,
                    forcedFormat = config.forcedFormat,
                    playWhenReady = config.playWhenReady,
                    startPositionMs = config.startPositionMs ?: C.TIME_UNSET,
                    isVodReplay = config.isVodReplay,
                    bypassVodDiskCache = config.bypassVodDiskCache,
                    preserveTrackOverrides = config.preserveTrackOverrides,
                )
                refreshSlotState(slotId)
            }
        }

        override fun play() {
            runOnMain {
                pool.getSlot(slotId)?.player?.play()
                refreshSlotState(slotId)
            }
        }

        override fun pause() {
            runOnMain {
                pool.getSlot(slotId)?.player?.pause()
                refreshSlotState(slotId)
            }
        }

        override fun seekTo(positionMs: Long) {
            runOnMain {
                pool.getSlot(slotId)?.player?.seekTo(positionMs)
                refreshSlotState(slotId)
            }
        }

        override fun stop() {
            runOnMain {
                pool.getSlot(slotId)?.let { pool.stopStream(it) }
                refreshSlotState(slotId)
            }
        }

        override fun setVolume(volume: Float) {
            val clamped = volume.coerceIn(0f, 1f)
            runOnMain {
                pool.getSlot(slotId)?.player?.volume = clamped
            }
        }

        override fun setPlaybackSpeed(speed: Float) {
            runOnMain {
                pool.setPlaybackSpeed(slotId, speed)
            }
        }

        override fun setAudioDelayMs(delayMs: Long) {
            runOnMain {
                pool.updateAudioSyncOffsetMs(delayMs.toInt())
            }
        }

        override fun setLoudnessMode(mode: BroadcastLoudnessMode) {
            synchronized(stateLock) {
                slotConfigs[slotId]?.let { cfg ->
                    slotConfigs[slotId] = cfg.copy(loudnessMode = mode)
                }
            }
            runOnMain {
                pool.updateBroadcastLoudnessMode(mode)
            }
        }

        override fun selectTrack(type: TrackType, trackId: String?) {
            val media3Type = when (type) {
                TrackType.AUDIO -> C.TRACK_TYPE_AUDIO
                TrackType.TEXT -> C.TRACK_TYPE_TEXT
                TrackType.VIDEO -> C.TRACK_TYPE_VIDEO
            }
            runOnMain {
                if (trackId == null) {
                    pool.selectTrack(slotId, media3Type, null)
                } else {
                    val option = pool.getAvailableTracks(slotId, media3Type).firstOrNull { opt ->
                        opt.trackId == trackId || "${opt.groupIndex}:${opt.trackIndex}" == trackId
                    }
                    if (option != null) {
                        pool.selectTrack(slotId, media3Type, option)
                    }
                }
                refreshSlotState(slotId)
            }
        }

        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            val (cfg, req) = synchronized(stateLock) {
                decoderOverrides[slotId] = mode
                val updatedCfg = slotConfigs[slotId]?.copy(videoDecoderOverride = mode)
                if (updatedCfg != null) slotConfigs[slotId] = updatedCfg
                updatedCfg to lastRequests[slotId]
            }
            if (cfg != null) {
                runOnMain {
                    val effective = cfg.engineConfig.copy(
                        videoDecoderMode = mode ?: cfg.engineConfig.videoDecoderMode,
                        broadcastLoudnessMode = cfg.loudnessMode,
                    )
                    val managed = pool.getOrCreateSlot(
                        slotIndex = slotId,
                        isMultiView = cfg.isMultiView,
                        preferExtensionAudio = cfg.preferExtensionAudio,
                        enableMediaSession = cfg.enableMediaSession,
                        config = effective,
                        isLiveContent = cfg.isLive,
                    )
                    if (req != null) {
                        pool.playStream(
                            slot = managed,
                            channelId = cfg.channelId.ifBlank { "slot-$slotId" },
                            request = req,
                            isLive = cfg.isLive,
                            forcedFormat = cfg.forcedFormat,
                            playWhenReady = cfg.playWhenReady,
                            startPositionMs = cfg.startPositionMs ?: C.TIME_UNSET,
                            isVodReplay = cfg.isVodReplay,
                            bypassVodDiskCache = cfg.bypassVodDiskCache,
                            preserveTrackOverrides = cfg.preserveTrackOverrides,
                        )
                    }
                    refreshSlotState(slotId)
                }
            }
        }

        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                val live = pool.captureDiagnostics(slotId)
                if (live != null) {
                    synchronized(stateLock) {
                        cachedDiagnostics[slotId] = live
                    }
                    return live
                }
            }
            return synchronized(stateLock) {
                cachedDiagnostics[slotId] ?: StreamDiagnosticsSnapshot.EMPTY
            }
        }
    }
}
