package com.dialbird.app.player

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.BehindLiveWindowException
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.StreamCapacity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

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
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val observer = object : IptvPlayerPool.SlotEventObserver {
        override fun onSlotUpdated(slotIndex: Int) {
            refreshSlotState(slotIndex)
        }

        override fun onSlotCuesChanged(slotIndex: Int, cues: List<Cue>) {
            val mapped = cues.map(::toTextCue)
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
        pool.onPoolChanged = {
            listeners.forEach { it.onPoolChanged() }
        }
        pool.onPlaybackActivityChanged = {
            listeners.forEach { it.onPlaybackActivityChanged() }
        }
        pool.onVideoFormatChanged = { slotIdx, w, h, fps, fpsFloat, dar ->
            val hdrFmt = pool.getSlot(slotIdx)?.player?.videoFormat?.let { IptvPlayerPool.detectHdrFormat(it) } ?: "SDR"
            refreshSlotState(slotIdx)
            listeners.forEach { it.onVideoFormatChanged(slotIdx, w, h, fps, fpsFloat, dar, hdrFmt) }
        }
        pool.onFirstVideoFrame = { slotIdx, url ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onFirstVideoFrame(slotIdx, url) }
        }
        pool.onPlayWhenReadyChanged = { slotIdx, playWhenReady ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onPlayWhenReadyChanged(slotIdx, playWhenReady) }
        }
        pool.onPlaybackStateChanged = { slotIdx, state ->
            refreshSlotState(slotIdx)
            val mapped = toSlotPlaybackStatus(state, hasError = pool.getSlot(slotIdx)?.player?.playerError != null)
            listeners.forEach { it.onPlaybackStatusChanged(slotIdx, mapped) }
        }
        pool.onTracksChanged = { slotIdx ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onTracksChanged(slotIdx) }
        }
        pool.onCuesChanged = { slotIdx, cues ->
            val mapped = cues.map(::toTextCue)
            listeners.forEach { it.onCuesChanged(slotIdx, mapped) }
        }
        pool.onSeekableChanged = { slotIdx, isSeekable ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onSeekableChanged(slotIdx, isSeekable) }
        }
        pool.onExternalPlaybackCommand = { slotIdx, wantPlay ->
            listeners.forEach { it.onExternalPlaybackCommand(slotIdx, wantPlay) }
        }
        pool.onExternalStopCommand = { slotIdx ->
            listeners.forEach { it.onExternalStopCommand(slotIdx) }
        }
        pool.onStreamEnded = { slotIdx ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onStreamEnded(slotIdx) }
        }
        pool.onStreamUnavailableCode = { index, code, message ->
            listeners.forEach { it.onStreamUnavailable(index, code, message) }
        }
        pool.onPlayerError = { slotIdx, error, isCodecExhausted ->
            val isBehindLive = error.cause is BehindLiveWindowException ||
                generateSequence<Throwable>(error) { it.cause }.any { it is BehindLiveWindowException }
            val response = IptvPlayerPool.httpResponse(error)
            val retryAfter = response?.headerFields?.entries?.firstOrNull {
                it.key.equals("Retry-After", ignoreCase = true)
            }?.value?.firstOrNull()
            val isAudioErr = IptvPlayerPool.isAudioDecoderError(error)
            val event = SlotErrorEvent(
                errorCode = IptvPlayerPool.classifyErrorCode(error),
                rawErrorCode = error.errorCode,
                localizedMessage = error.localizedMessage,
                httpStatusCode = response?.responseCode,
                retryAfterHeader = retryAfter,
                transportErrorMessage = CredentialTransportException.find(error)?.let { tx ->
                    tx.message ?: ""
                },
                isBehindLiveWindow = isBehindLive,
                isUnrecognizedFormat = IptvPlayerPool.isUnrecognizedFormatError(error),
                isAudioDecoderError = isAudioErr,
                isDecoderFailure = isCodecExhausted || isAudioErr || IptvPlayerPool.isDecoderFailure(error),
                isCodecResourceExhausted = isCodecExhausted,
            )
            refreshSlotState(slotIdx)
            listeners.forEach { it.onSlotError(slotIdx, event) }
        }
    }

    fun detach() {
        pool.removeSlotEventObserver(observer)
        pool.onPoolChanged = null
        pool.onPlaybackActivityChanged = null
        pool.onVideoFormatChanged = null
        pool.onFirstVideoFrame = null
        pool.onPlayWhenReadyChanged = null
        pool.onPlaybackStateChanged = null
        pool.onTracksChanged = null
        pool.onCuesChanged = null
        pool.onSeekableChanged = null
        pool.onExternalPlaybackCommand = null
        pool.onExternalStopCommand = null
        pool.onStreamEnded = null
        pool.onStreamUnavailableCode = null
        pool.onPlayerError = null
        listeners.clear()
    }

    override fun addListener(listener: PlaybackEngineListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        listeners.remove(listener)
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle = synchronized(stateLock) {
        val handle = handles.getOrPut(slotId) { AndroidMedia3SlotHandle(slotId) }
        if (slotId !in _slots.value) {
            val initial = buildStateFromPool(slotId) ?: PlayerSlotState(slotId = slotId)
            _slots.update { it + (slotId to initial) }
        }
        handle
    }

    override fun hasSlot(slotId: Int): Boolean = pool.getSlot(slotId) != null

    override fun hasActivePlayback(): Boolean = pool.hasActivePlayback()

    override fun supportsSoftwareVideoOrAudioDecoding(): Boolean = pool.supportsSoftwareVideoOrAudioDecoding

    override fun supportsJellyfinFfmpegAudio(): Boolean = pool.supportsJellyfinFfmpegAudio

    override fun setBackgroundAudioOnly(enabled: Boolean) {
        pool.isBackgroundAudioOnly = enabled
    }

    override fun setFocusedAudioSlot(slotId: Int) {
        runOnMain { pool.setFocusedAudioSlot(slotId) }
    }

    override fun updateCaptionOffsetMs(offsetMs: Long) {
        pool.updateCaptionOffsetMs(offsetMs)
    }

    override fun updateAudioSyncOffsetMs(offsetMs: Int) {
        pool.updateAudioSyncOffsetMs(offsetMs)
    }

    override fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        pool.updateBroadcastLoudnessMode(mode)
    }

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        runOnMain {
            pool.applyLiveSettings(slotId, config, aspectMode)
        }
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

    override fun releaseAll() {
        synchronized(stateLock) {
            handles.clear()
            slotConfigs.clear()
            lastRequests.clear()
            decoderOverrides.clear()
            cachedDiagnostics.clear()
        }
        runOnMain {
            pool.releaseAll()
        }
        _slots.value = emptyMap()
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

    private fun toTextCue(cue: Cue): TextCue = TextCue(
        text = cue.text?.toString().orEmpty(),
        line = cue.line.takeIf { it != Cue.DIMEN_UNSET },
        position = cue.position.takeIf { it != Cue.DIMEN_UNSET },
        size = cue.size.takeIf { it != Cue.DIMEN_UNSET },
    )

    private fun toSlotPlaybackStatus(playbackState: Int, hasError: Boolean): SlotPlaybackStatus = when {
        hasError -> SlotPlaybackStatus.ERROR
        playbackState == Player.STATE_BUFFERING -> SlotPlaybackStatus.BUFFERING
        playbackState == Player.STATE_READY -> SlotPlaybackStatus.READY
        playbackState == Player.STATE_ENDED -> SlotPlaybackStatus.ENDED
        else -> SlotPlaybackStatus.IDLE
    }

    private fun buildStateFromPool(slotId: Int): PlayerSlotState? {
        val managed = pool.getSlot(slotId) ?: return null
        val player = managed.player
        val playbackState = player.playbackState
        val hasError = player.playerError != null
        val status = toSlotPlaybackStatus(playbackState, hasError)
        pool.captureDiagnostics(slotId)?.let { diag ->
            synchronized(stateLock) {
                cachedDiagnostics[slotId] = diag
            }
        }
        val prev = _slots.value[slotId]
        val hdrFmt = player.videoFormat?.let { IptvPlayerPool.detectHdrFormat(it) } ?: "SDR"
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
            prepGen = managed.prepGen,
            currentStreamUrl = managed.currentStreamUrl,
            preferExtensionAudio = managed.preferExtensionAudio,
            hasMediaItem = player.mediaItemCount > 0,
            hasMediaSession = managed.mediaSession != null,
            formatFlipAttempted = managed.formatFlipAttempted,
            audioExtensionRetryAttempted = managed.audioExtensionRetryAttempted,
            codecRetryAttempted = managed.codecRetryAttempted,
            backupDnsAttempted = managed.backupDnsAttempted,
            jellyfinTranscodeFallbackAttempted = managed.jellyfinTranscodeFallbackAttempted,
            hdrFormat = hdrFmt,
            isConnecting = managed.portalJob?.isActive == true,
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

    private fun buildSubtitleConfigs(config: SlotPlaybackConfig): List<MediaItem.SubtitleConfiguration> =
        config.externalSubtitles.mapNotNull { sub ->
            runCatching {
                val flags = (if (sub.isDefault) C.SELECTION_FLAG_DEFAULT else 0) or
                    (if (sub.isForced) C.SELECTION_FLAG_FORCED else 0)
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                    .setMimeType(sub.mimeType)
                    .setLanguage(sub.language.ifBlank { null })
                    .setLabel(sub.label)
                    .setSelectionFlags(flags)
                    .build()
            }.getOrNull()
        }

    private inner class AndroidMedia3SlotHandle(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            withContext(Dispatchers.Main.immediate) {
                val decoderOverride = synchronized(stateLock) {
                    val prevCfg = slotConfigs[slotId]
                    val sameChannelRetry = prevCfg != null &&
                        prevCfg.channelId == config.channelId &&
                        config.preserveTrackOverrides
                    val override = config.videoDecoderOverride ?: if (sameChannelRetry) decoderOverrides[slotId] else null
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
                    subtitleConfigurations = buildSubtitleConfigs(config),
                    bypassVodDiskCache = config.bypassVodDiskCache,
                    preserveTrackOverrides = config.preserveTrackOverrides,
                )
                managed.backupDnsAttempted = config.backupDnsAttempted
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

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            runOnMain {
                pool.getSlot(slotId)?.player?.playWhenReady = playWhenReady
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
            stop(clearItems = true)
        }

        override fun stop(clearItems: Boolean) {
            runOnMain {
                pool.getSlot(slotId)?.let { pool.stopStream(it, clearItems = clearItems) }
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
                            subtitleConfigurations = buildSubtitleConfigs(cfg),
                            bypassVodDiskCache = cfg.bypassVodDiskCache,
                            preserveTrackOverrides = cfg.preserveTrackOverrides,
                        )
                        managed.backupDnsAttempted = cfg.backupDnsAttempted
                    }
                    refreshSlotState(slotId)
                }
            }
        }

        override fun currentPositionMs(): Long? =
            pool.getSlot(slotId)?.player?.currentPosition?.takeIf { it >= 0L }

        override fun durationMs(): Long? =
            pool.getSlot(slotId)?.player?.duration?.takeIf { it != C.TIME_UNSET && it > 0L }

        override fun bufferedPositionMs(): Long =
            pool.getSlot(slotId)?.player?.bufferedPosition ?: 0L

        override fun currentLiveOffsetMs(): Long? =
            pool.getSlot(slotId)?.player?.currentLiveOffset?.takeIf { it != C.TIME_UNSET }

        override fun liveBehindOffsetMs(): Long = pool.liveBehindOffsetMs(slotId)

        override fun jumpToLiveEdge(): Boolean = pool.jumpToLiveEdge(slotId)

        override fun resetRetryFlags() {
            pool.resetSlotRetryFlags(slotId)
        }

        override fun markFormatFlipAttempted() {
            pool.getSlot(slotId)?.formatFlipAttempted = true
        }

        override fun markAudioExtensionRetryAttempted() {
            pool.getSlot(slotId)?.audioExtensionRetryAttempted = true
        }

        override fun markCodecRetryAttempted() {
            pool.getSlot(slotId)?.codecRetryAttempted = true
        }

        override fun markJellyfinTranscodeFallbackAttempted() {
            pool.getSlot(slotId)?.jellyfinTranscodeFallbackAttempted = true
        }

        override fun ownsCapacityLease(): Boolean {
            val slot = pool.getSlot(slotId) ?: return false
            return StreamCapacity.device.owns(slot)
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
