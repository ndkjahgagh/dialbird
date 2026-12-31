package com.dialbird.app.player

import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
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
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.StreamCapacity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

internal fun toTextCue(cue: Cue, bitmapId: Long?): TextCue = TextCue(
    bitmapId = bitmapId,
    text = cue.text?.toString().orEmpty(),
    line = cue.line.takeIf { it != Cue.DIMEN_UNSET },
    position = cue.position.takeIf { it != Cue.DIMEN_UNSET },
    size = cue.size.takeIf { it != Cue.DIMEN_UNSET },
    lineType = cue.lineType.takeIf { it != Cue.TYPE_UNSET },
    lineAnchor = cue.lineAnchor.takeIf { it != Cue.TYPE_UNSET },
    positionAnchor = cue.positionAnchor.takeIf { it != Cue.TYPE_UNSET },
    textAlignment = cue.textAlignment?.name,
    multiRowAlignment = cue.multiRowAlignment?.name,
    verticalType = cue.verticalType.takeIf { it != Cue.TYPE_UNSET },
)

internal fun TextCue.toMedia3TextCue(): Cue = Cue.Builder()
    .setText(text)
    .apply {
        this@toMedia3TextCue.line?.let { setLine(it, this@toMedia3TextCue.lineType ?: Cue.LINE_TYPE_FRACTION) }
        this@toMedia3TextCue.lineAnchor?.let { setLineAnchor(it) }
        this@toMedia3TextCue.position?.let { setPosition(it) }
        this@toMedia3TextCue.positionAnchor?.let { setPositionAnchor(it) }
        this@toMedia3TextCue.size?.let { setSize(it) }
        this@toMedia3TextCue.verticalType?.let { setVerticalType(it) }
        this@toMedia3TextCue.textAlignment?.let { setTextAlignment(android.text.Layout.Alignment.valueOf(it)) }
        this@toMedia3TextCue.multiRowAlignment?.let { setMultiRowAlignment(android.text.Layout.Alignment.valueOf(it)) }
    }
    .build()

/** Small FIFO of bitmap payloads for the shared presentation queue. Guarded by the bridge lock. */
internal class SubtitleBitmapHistory<T : Any>(
    private val maxPixels: Long = 2 * PgsMergeSubtitleParserFactory.MAX_MERGED_PIXELS,
    private val maxEntries: Int = 2 * PgsMergeSubtitleParserFactory.MAX_MERGED_CUES,
) {
    private val entries = LinkedHashMap<Long, Pair<T, Long>>()
    private var nextId = 0L
    private var retainedPixels = 0L

    fun retain(value: T, pixels: Long): Long? {
        if (pixels !in 1L..maxPixels || maxEntries <= 0) return null
        while (entries.size >= maxEntries || retainedPixels > maxPixels - pixels) {
            val oldest = entries.entries.first()
            retainedPixels -= oldest.value.second
            entries.remove(oldest.key)
        }
        retainedPixels += pixels
        val id = ++nextId
        entries[id] = value to pixels
        return id
    }

    operator fun get(id: Long): T? = entries[id]?.first

    fun clear() {
        entries.clear()
        retainedPixels = 0L
        // Never reuse a delayed token across a slot or channel change.
    }
}

/** Keep bitmap payloads and HDR metadata outside the shared, platform-independent cue queue. */
@OptIn(UnstableApi::class)
internal object NativeSubtitleCueBridge {
    data class Slot0CueSnapshot(
        val generation: Long = 0L,
        val isMedia3Slot0Active: Boolean = false,
        val hdrFormat: String = "SDR",
        val pgsHdrBrightnessPercent: Int = PgsMergeSubtitleParserFactory.MAX_BRIGHTNESS_PERCENT,
    )

    private val lock = Any()
    private var ownerRef: WeakReference<IptvPlayerPool>? = null
    private val history = SubtitleBitmapHistory<Cue>()
    private var generation = 0L
    private val _slot0State = MutableStateFlow(Slot0CueSnapshot())
    val slot0State: StateFlow<Slot0CueSnapshot> = _slot0State.asStateFlow()

    fun markSlot0Active(
        pool: IptvPlayerPool,
        hdrFormat: String,
        brightnessPercent: Int,
    ) {
        synchronized(lock) {
            ownerRef = WeakReference(pool)
            history.clear()
            _slot0State.value = Slot0CueSnapshot(
                generation = ++generation,
                isMedia3Slot0Active = true,
                hdrFormat = hdrFormat,
                pgsHdrBrightnessPercent = PgsMergeSubtitleParserFactory.clampBrightnessPercent(brightnessPercent),
            )
        }
    }

    fun retainBitmap(pool: IptvPlayerPool, cue: Cue): Long? = synchronized(lock) {
        if (ownerRef?.get() !== pool) return@synchronized null
        history.retain(cue, PgsMergeSubtitleParserFactory.estimateCueBitmapPixels(cue))
    }

    fun bitmap(id: Long, playbackGeneration: Long): Cue? = synchronized(lock) {
        if (generation != playbackGeneration || ownerRef?.get() == null) null else history[id]
    }

    fun updateSlot0HdrState(
        pool: IptvPlayerPool,
        hdrFormat: String,
        brightnessPercent: Int,
    ) {
        synchronized(lock) {
            if (ownerRef?.get() !== pool) return
            _slot0State.value = _slot0State.value.copy(
                hdrFormat = hdrFormat,
                pgsHdrBrightnessPercent = PgsMergeSubtitleParserFactory.clampBrightnessPercent(brightnessPercent),
            )
        }
    }

    fun clearIfOwner(pool: IptvPlayerPool) {
        synchronized(lock) {
            val owner = ownerRef?.get()
            if (owner == null || owner === pool) {
                ownerRef = null
                history.clear()
                _slot0State.value = Slot0CueSnapshot(generation = ++generation)
            }
        }
    }
}

/**
 * Android Media3 / ExoPlayer implementation of [PlaybackEngine] delegating to [IptvPlayerPool].
 */
@OptIn(UnstableApi::class)
class AndroidMedia3PlaybackEngine(
    private val pool: IptvPlayerPool,
) : PlaybackEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val lifecycleCoordinator = SlotLifecycleCoordinator()
    private val handles = LinkedHashMap<Int, AndroidMedia3SlotHandle>()
    private val slotConfigs = LinkedHashMap<Int, SlotPlaybackConfig>()
    private val lastRequests = LinkedHashMap<Int, ResolvedPlaybackRequest>()
    private val decoderOverrides = LinkedHashMap<Int, VideoDecoderMode?>()
    private val cachedDiagnostics = LinkedHashMap<Int, StreamDiagnosticsSnapshot>()
    private val tuneTimings = LinkedHashMap<Int, TuneTimingBreakdown>()
    private val tracksDirty = HashSet<Int>()
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val observer = object : IptvPlayerPool.SlotEventObserver {
        override fun onSlotUpdated(slotIndex: Int) {
            syncDirectPoolSlotIfNeeded(slotIndex)
            refreshSlotState(slotIndex)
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
                tuneTimings.remove(slotIndex)
                tracksDirty.remove(slotIndex)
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
            if (w > 0 && h > 0) {
                recordTuneTimingStage(slotIdx, firstKeyframe = true, firstDecoded = true)
            }
            val hdrFmt = pool.getSlot(slotIdx)?.player?.videoFormat?.let { IptvPlayerPool.detectHdrFormat(it) } ?: "SDR"
            refreshSlotState(slotIdx)
            listeners.forEach { it.onVideoFormatChanged(slotIdx, w, h, fps, fpsFloat, dar, hdrFmt) }
        }
        pool.onFirstVideoFrame = { slotIdx, url ->
            recordTuneTimingStage(slotIdx, firstRendered = true)
            listeners.forEach { it.onFirstVideoFrame(slotIdx, url) }
        }
        pool.onVideoStall = { index, channelId ->
            listeners.forEach { it.onVideoStall(index, channelId) }
        }
        pool.onPlayWhenReadyChanged = { slotIdx, playWhenReady ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onPlayWhenReadyChanged(slotIdx, playWhenReady) }
        }
        pool.onPlaybackStateChanged = { slotIdx, state ->
            val managed = pool.getSlot(slotIdx)
            if (state == Player.STATE_READY) {
                recordTuneTimingStage(slotIdx, headers = true, firstPacket = true, firstKeyframe = true, firstDecoded = true)
            } else if (state == Player.STATE_BUFFERING && managed != null &&
                (managed.mediaBytes.get() > 0L || managed.player.bufferedPosition > 0L)
            ) {
                recordTuneTimingStage(slotIdx, headers = true, firstPacket = true)
            }
            refreshSlotState(slotIdx)
            val mapped = toSlotPlaybackStatus(state, hasError = pool.getSlot(slotIdx)?.player?.playerError != null)
            listeners.forEach { it.onPlaybackStatusChanged(slotIdx, mapped) }
        }
        pool.onTracksChanged = { slotIdx ->
            synchronized(stateLock) { tracksDirty.add(slotIdx) }
            refreshSlotState(slotIdx)
            listeners.forEach { it.onTracksChanged(slotIdx) }
        }
        pool.onCuesChanged = { slotIdx, cues ->
            val mapped = cues.map { cue ->
                val id = if (slotIdx == 0 && cue.bitmap != null) NativeSubtitleCueBridge.retainBitmap(pool, cue) else null
                toTextCue(cue, id)
            }
            listeners.forEach { it.onCuesChanged(slotIdx, mapped) }
            _slots.update { cur ->
                val prev = cur[slotIdx]
                if (prev?.cues == mapped) return@update cur
                cur + (slotIdx to (prev ?: PlayerSlotState(slotId = slotIdx)).copy(cues = mapped))
            }
        }
        pool.onSeekableChanged = { slotIdx, isSeekable ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onSeekableChanged(slotIdx, isSeekable) }
        }
        pool.onSeekCompleted = { slotIdx, confirmedPositionMs ->
            refreshSlotState(slotIdx)
            listeners.forEach { it.onSeekCompleted(slotIdx, confirmedPositionMs) }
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
            val policyBlock = IptvPlayerPool.isOriginPolicyBlock(error)
            val event = SlotErrorEvent(
                errorCode = if (policyBlock) PlaybackErrorCode.TRANSPORT_BLOCKED else IptvPlayerPool.classifyErrorCode(
                    error,
                    isMultiView = pool.getSlot(slotIdx)?.isMultiViewMode == true,
                ),
                rawErrorCode = error.errorCode,
                localizedMessage = error.localizedMessage,
                httpStatusCode = response?.responseCode,
                emptyHttpResponse = response == null && pool.getSlot(slotIdx)?.let {
                    it.emptyHttpResponse && it.mediaBytes.get() == 0L && !it.firstFrameRendered && !it.radioConfirmed
                } == true,
                isTransientTransportError = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                retryAfterHeader = retryAfter,
                transportErrorMessage = if (policyBlock) "" else CredentialTransportException.find(error)?.let {
                    com.dialbird.app.i18n.AppLocaleContext.wrap(pool.appContext)
                        .getString(com.dialbird.app.R.string.err_provider_requires_https)
                },
                isBlockedByNetworkPolicy = policyBlock,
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
        pool.onVideoStall = null
        pool.onPlayWhenReadyChanged = null
        pool.onPlaybackStateChanged = null
        pool.onTracksChanged = null
        pool.onCuesChanged = null
        pool.onSeekableChanged = null
        pool.onSeekCompleted = null
        pool.onExternalPlaybackCommand = null
        pool.onExternalStopCommand = null
        pool.onStreamEnded = null
        pool.onStreamUnavailableCode = null
        pool.onPlayerError = null
        listeners.clear()
        synchronized(stateLock) {
            handles.clear()
            slotConfigs.clear()
            lastRequests.clear()
            decoderOverrides.clear()
            cachedDiagnostics.clear()
            tuneTimings.clear()
            tracksDirty.clear()
        }
        _slots.value = emptyMap()
        runOnMain { pool.releaseAll() }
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
            val initial = if (Looper.myLooper() == Looper.getMainLooper()) {
                buildStateFromPool(slotId) ?: PlayerSlotState(slotId = slotId)
            } else {
                PlayerSlotState(slotId = slotId)
            }
            _slots.update { it + (slotId to initial) }
        }
        handle
    }

    override fun hasSlot(slotId: Int): Boolean = pool.getSlot(slotId) != null

    override fun mediaBytesRead(slotId: Int, prepGen: Long): Long? =
        pool.getSlot(slotId)?.takeIf { it.prepGen == prepGen }?.mediaBytes?.get()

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
        val clamped = offsetMs.coerceIn(-1000, 1000)
        synchronized(stateLock) {
            for (slotId in slotConfigs.keys.toList()) {
                slotConfigs[slotId]?.let { cfg ->
                    slotConfigs[slotId] = cfg.copy(
                        engineConfig = cfg.engineConfig.copy(audioSyncOffsetMs = clamped),
                    )
                }
            }
        }
        pool.updateAudioSyncOffsetMs(clamped)
    }

    override fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        pool.updateBroadcastLoudnessMode(mode)
    }

    internal fun deviceCapabilitySnapshotOrNull(): DeviceCapabilitySnapshot? =
        runCatching { DeviceMediaCapabilities.get(pool.appContext) }.getOrNull()

    internal fun supportsH264Hi10pHardware(): Boolean =
        runCatching { DeviceMediaCapabilities.supportsH264Hi10pHardware(pool.appContext) }.getOrDefault(false)

    internal fun hasMediaTekVc1Quirk(): Boolean =
        runCatching { DeviceMediaCapabilities.hasMediaTekVc1Quirk(pool.appContext) }.getOrDefault(false)

    /** Returns the active MediaCodec video decoder name for [slotId], or blank if not initialized. */
    fun activeVideoDecoderName(slotId: Int): String =
        pool.getSlot(slotId)?.activeVideoDecoderName.orEmpty()

    /**
     * Synchronizes direct-pool Multi-View slots (opened via `AndroidMedia3TilePlayback` directly on
     * [IptvPlayerPool]) into [slotConfigs] and [lastRequests] so [setVideoDecoderOverride] and
     * [applyLiveSettings] work uniformly across every slot (`PL-P1-00b` / `PL-P3-2`).
     */
    private fun syncDirectPoolSlotIfNeeded(slotId: Int) {
        val managed = pool.getSlot(slotId) ?: return
        if (managed.released) return
        val req = managed.lastPlaybackRequest
        synchronized(stateLock) {
            val existingCfg = slotConfigs[slotId]
            if (existingCfg == null || (managed.isMultiViewMode && existingCfg.channelId != managed.currentChannelId)) {
                tracksDirty.add(slotId)
                slotConfigs[slotId] = SlotPlaybackConfig(
                    channelId = managed.currentChannelId,
                    isLive = managed.isLiveStream,
                    isMultiView = managed.isMultiViewMode,
                    forcedFormat = managed.lastForcedFormat,
                    playWhenReady = existingCfg?.playWhenReady ?: true,
                    startPositionMs = managed.lastStartPositionMs.takeIf { it != C.TIME_UNSET },
                    isVodReplay = managed.lastIsVodReplay,
                    preferExtensionAudio = managed.requestedPreferExtensionAudio,
                    enableMediaSession = managed.lastEnableMediaSession,
                    aspectMode = managed.lastAspectMode,
                    loudnessMode = managed.lastEngineConfig.broadcastLoudnessMode,
                    videoDecoderOverride = decoderOverrides[slotId],
                    engineConfig = managed.lastEngineConfig,
                    bypassVodDiskCache = managed.lastBypassVodDiskCache,
                    subtitlesDisabled = managed.subtitlesDisabled,
                    backupDnsAttempted = managed.backupDnsAttempted,
                )
            }
            if (req != null && lastRequests[slotId] !== req) {
                lastRequests[slotId] = req
            }
        }
    }

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        synchronized(stateLock) {
            slotConfigs[slotId]?.let { cfg ->
                val decoderChanged = cfg.engineConfig.videoDecoderMode != config.videoDecoderMode
                if (decoderChanged) {
                    decoderOverrides.remove(slotId)
                }
                slotConfigs[slotId] = cfg.copy(
                    aspectMode = aspectMode,
                    loudnessMode = config.broadcastLoudnessMode,
                    videoDecoderOverride = if (decoderChanged) null else cfg.videoDecoderOverride,
                    engineConfig = config,
                )
            }
        }
        runOnMain {
            pool.applyLiveSettings(slotId, config, aspectMode)
        }
    }

    override fun releaseSlot(slotId: Int) {
        val token: Long
        synchronized(stateLock) {
            handles.remove(slotId)
            slotConfigs.remove(slotId)
            lastRequests.remove(slotId)
            decoderOverrides.remove(slotId)
            cachedDiagnostics.remove(slotId)
            tuneTimings.remove(slotId)
            tracksDirty.remove(slotId)
            token = lifecycleCoordinator.beginReleaseSlot(slotId)
        }
        runOnMain {
            val shouldRelease = synchronized(stateLock) {
                lifecycleCoordinator.shouldExecuteReleaseSlot(slotId, token)
            }
            if (shouldRelease) {
                pool.releaseSlot(slotId)
            }
        }
        _slots.update { it - slotId }
    }

    override fun releaseAll() {
        val token: SlotLifecycleCoordinator.ReleaseAllToken
        synchronized(stateLock) {
            handles.clear()
            slotConfigs.clear()
            lastRequests.clear()
            decoderOverrides.clear()
            cachedDiagnostics.clear()
            tuneTimings.clear()
            tracksDirty.clear()
            token = lifecycleCoordinator.beginReleaseAll()
        }
        runOnMain {
            val releaseWholePool = synchronized(stateLock) {
                lifecycleCoordinator.shouldExecuteReleaseAll(token)
            }
            if (releaseWholePool) {
                pool.releaseAll()
            } else {
                val staleIds = synchronized(stateLock) {
                    lifecycleCoordinator.staleSlotsAfterReleaseAll(pool.activeSlotIndices(), token)
                }
                staleIds.forEach { pool.releaseSlot(it) }
            }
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
        val diag = pool.captureDiagnostics(slotId)?.also { captured ->
            synchronized(stateLock) {
                cachedDiagnostics[slotId] = captured
            }
        } ?: synchronized(stateLock) { cachedDiagnostics[slotId] }
        val prev = _slots.value[slotId]
        val shouldRefreshTracks = synchronized(stateLock) {
            val dirty = tracksDirty.remove(slotId)
            dirty || prev == null || prev.prepGen != managed.prepGen
        }
        val audioTracks = if (shouldRefreshTracks) {
            pool.getAvailableTracks(slotId, C.TRACK_TYPE_AUDIO)
        } else {
            prev!!.audioTracks
        }
        val subtitleTracks = if (shouldRefreshTracks) {
            pool.getAvailableTracks(slotId, C.TRACK_TYPE_TEXT)
        } else {
            prev!!.subtitleTracks
        }
        val videoFormat = player.videoFormat
        val audioFormat = player.audioFormat
        val hdrFmt = diag?.hdrFormat?.takeIf { it.isNotBlank() }
            ?: videoFormat?.let { IptvPlayerPool.detectHdrFormat(it) }
            ?: "SDR"
        val dvProfile = diag?.dolbyVisionProfile?.takeIf { it > 0 }
            ?: IptvPlayerPool.extractDolbyVisionProfile(videoFormat)
        val audioObjFmt = diag?.audioObjectFormat?.takeIf { it.isNotBlank() }
            ?: IptvPlayerPool.extractAudioObjectFormat(audioFormat, managed.bitstreamPassthroughActive)
        val imaxEnhanced = diag?.isImaxEnhanced ?: PremiumFormatFormatter.detectImaxEnhanced(
            audioMime = audioFormat?.sampleMimeType.orEmpty(),
            audioCodec = audioFormat?.codecs.orEmpty(),
            audioObjectFormat = audioObjFmt,
            title = videoFormat?.label ?: audioFormat?.label.orEmpty(),
            aspectRatio = managed.displayAspectRatio,
        )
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
            isRadio = managed.radioConfirmed && !managed.firstFrameRendered,
            videoWidth = managed.videoWidth,
            videoHeight = managed.videoHeight,
            videoFps = managed.videoFps,
            videoFpsFloat = managed.videoFpsFloat,
            displayAspectRatio = managed.displayAspectRatio,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            cues = prev?.cues.orEmpty(),
            errorCode = if (hasError) {
                IptvPlayerPool.classifyErrorCode(player.playerError, isMultiView = managed.isMultiViewMode)
            } else {
                PlaybackErrorCode.NONE
            },
            errorMessage = if (hasError) player.playerError?.localizedMessage else null,
            prepGen = managed.prepGen,
            currentStreamUrl = managed.currentStreamUrl,
            preferExtensionAudio = managed.requestedPreferExtensionAudio,
            hasMediaItem = player.mediaItemCount > 0,
            hasMediaSession = managed.mediaSession != null,
            formatFlipAttempted = managed.formatFlipAttempted,
            audioExtensionRetryAttempted = managed.audioExtensionRetryAttempted,
            codecRetryAttempted = managed.codecRetryAttempted,
            backupDnsAttempted = managed.backupDnsAttempted,
            jellyfinTranscodeFallbackAttempted = managed.jellyfinTranscodeFallbackAttempted,
            hdrFormat = hdrFmt,
            isConnecting = managed.portalJob?.isActive == true,
            audioGainPercent = managed.audioGainPercent,
            activeEngineBackend = BACKEND_NAME,
            dolbyVisionProfile = dvProfile,
            audioObjectFormat = audioObjFmt,
            isImaxEnhanced = imaxEnhanced,
        )
    }

    private fun beginTuneTiming(slotId: Int, nowMs: Long = System.currentTimeMillis()) {
        synchronized(stateLock) {
            tuneTimings[slotId] = TuneTimingBreakdown(requestStartMs = nowMs)
        }
    }

    private fun recordTuneTimingStage(
        slotId: Int,
        headers: Boolean = false,
        firstPacket: Boolean = false,
        firstKeyframe: Boolean = false,
        firstDecoded: Boolean = false,
        firstRendered: Boolean = false,
    ) {
        val nowMs = System.currentTimeMillis()
        synchronized(stateLock) {
            val cur = tuneTimings[slotId] ?: return
            var next = cur
            if (headers && next.responseHeadersMs == null) {
                next = next.copy(responseHeadersMs = nowMs)
            }
            if (firstPacket && next.firstPacketMs == null) {
                if (next.responseHeadersMs == null) next = next.copy(responseHeadersMs = nowMs)
                next = next.copy(firstPacketMs = nowMs)
            }
            if (firstKeyframe && next.firstKeyframeMs == null) {
                if (next.responseHeadersMs == null) next = next.copy(responseHeadersMs = nowMs)
                if (next.firstPacketMs == null) next = next.copy(firstPacketMs = nowMs)
                next = next.copy(firstKeyframeMs = nowMs)
            }
            if (firstDecoded && next.firstDecodedFrameMs == null) {
                if (next.responseHeadersMs == null) next = next.copy(responseHeadersMs = nowMs)
                if (next.firstPacketMs == null) next = next.copy(firstPacketMs = nowMs)
                if (next.firstKeyframeMs == null) next = next.copy(firstKeyframeMs = nowMs)
                next = next.copy(firstDecodedFrameMs = nowMs)
            }
            if (firstRendered && next.firstRenderedFrameMs == null) {
                if (next.responseHeadersMs == null) next = next.copy(responseHeadersMs = nowMs)
                if (next.firstPacketMs == null) next = next.copy(firstPacketMs = nowMs)
                if (next.firstKeyframeMs == null) next = next.copy(firstKeyframeMs = nowMs)
                if (next.firstDecodedFrameMs == null) next = next.copy(firstDecodedFrameMs = nowMs)
                next = next.copy(firstRenderedFrameMs = nowMs)
            }
            if (next !== cur) tuneTimings[slotId] = next
        }
    }

    private fun refreshSlotState(slotId: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { refreshSlotState(slotId) }
            return
        }
        val managed = pool.getSlot(slotId)
        if (managed != null) {
            if (managed.mediaBytes.get() > 0L || managed.player.bufferedPosition > 0L) {
                recordTuneTimingStage(slotId, headers = true, firstPacket = true)
            }
            if (managed.videoWidth > 0 && managed.videoHeight > 0) {
                recordTuneTimingStage(slotId, firstKeyframe = true, firstDecoded = true)
            }
            if (managed.firstFrameRendered) {
                recordTuneTimingStage(slotId, firstRendered = true)
            }
        }
        val next = buildStateFromPool(slotId) ?: return
        _slots.update { it + (slotId to next) }
    }

    private fun buildSubtitleConfigs(config: SlotPlaybackConfig): List<MediaItem.SubtitleConfiguration> =
        config.activeSubtitles.mapNotNull { sub ->
            runCatching {
                val flags = (if (sub.isDefault) C.SELECTION_FLAG_DEFAULT else 0) or
                    (if (sub.isForced) C.SELECTION_FLAG_FORCED else 0)
                MediaItem.SubtitleConfiguration.Builder(sub.url.toUri())
                    .setId("dialbird-sidecar-" + sub.streamId?.toString().orEmpty())
                    .setRoleFlags(if (sub.isHearingImpaired) C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND else 0)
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
            beginTuneTiming(slotId)
            val openToken = synchronized(stateLock) {
                lifecycleCoordinator.beginOpen(slotId)
            }
            withContext(Dispatchers.Main.immediate) {
                val stillCurrent = synchronized(stateLock) {
                    lifecycleCoordinator.isOpenStillCurrent(slotId, openToken)
                }
                if (!stillCurrent) return@withContext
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
                val channelId = config.channelId.ifBlank { "slot-$slotId" }
                val managed = pool.getOrCreateSlot(
                    slotIndex = slotId,
                    isMultiView = config.isMultiView,
                    preferExtensionAudio = config.preferExtensionAudio,
                    enableMediaSession = config.enableMediaSession,
                    config = effectiveEngineConfig,
                    isLiveContent = config.isLive,
                    aspectMode = config.aspectMode,
                    channelId = channelId,
                )
                synchronized(stateLock) { tracksDirty.add(slotId) }
                pool.playStream(
                    slot = managed,
                    channelId = channelId,
                    request = request,
                    isLive = config.isLive,
                    forcedFormat = config.forcedFormat,
                    playWhenReady = config.playWhenReady,
                    startPositionMs = config.startPositionMs ?: C.TIME_UNSET,
                    isVodReplay = config.isVodReplay,
                    subtitleConfigurations = buildSubtitleConfigs(config),
                    subtitlesDisabled = config.subtitlesDisabled,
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
                pool.seekCoalesced(slotId, positionMs)
                refreshSlotState(slotId)
            }
        }

        override fun stop() {
            stop(clearItems = true)
        }

        override fun stop(clearItems: Boolean) {
            runOnMain {
                if (clearItems) {
                    synchronized(stateLock) { tracksDirty.add(slotId) }
                }
                pool.getSlot(slotId)?.let {
                    it.pendingSeekPositionMs = null
                    it.dispatchedSeekSeq = 0L
                    pool.stopStream(it, clearItems = clearItems)
                }
                refreshSlotState(slotId)
            }
        }

        override fun setVolume(volume: Float) {
            val clamped = volume.coerceIn(0f, 1f)
            runOnMain {
                val slot = pool.getSlot(slotId)?.takeUnless { it.released } ?: return@runOnMain
                val target = if (slot.isMultiViewMode) {
                    slot.gridAudio.requestedVolume = clamped
                    slot.gridAudio.volume(audible = slotId == pool.focusedAudioSlot, confirmed = slot.audioConfirmed)
                } else {
                    clamped
                }
                if (slot.player.volume != target) slot.player.volume = target
            }
        }

        override fun setPlaybackSpeed(speed: Float) {
            runOnMain {
                pool.setPlaybackSpeed(slotId, speed)
            }
        }

        override fun setAudioDelayMs(delayMs: Long) {
            val clamped = delayMs.coerceIn(-1000L, 1000L).toInt()
            synchronized(stateLock) {
                slotConfigs[slotId]?.let { cfg ->
                    slotConfigs[slotId] = cfg.copy(
                        engineConfig = cfg.engineConfig.copy(audioSyncOffsetMs = clamped),
                    )
                }
            }
            runOnMain {
                pool.updateAudioSyncOffsetMs(clamped)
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

        override fun setAudioGainPercent(percent: Int) {
            val clamped = PlaybackConstants.clampAudioGainPercent(percent)
            synchronized(stateLock) {
                slotConfigs[slotId]?.let { cfg ->
                    slotConfigs[slotId] = cfg.copy(
                        engineConfig = cfg.engineConfig.copy(audioGainPercent = clamped),
                    )
                }
            }
            runOnMain {
                pool.setAudioGainPercent(slotId, clamped)
                refreshSlotState(slotId)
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
                synchronized(stateLock) { tracksDirty.add(slotId) }
                refreshSlotState(slotId)
            }
        }

        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            syncDirectPoolSlotIfNeeded(slotId)
            val (cfg, req) = synchronized(stateLock) {
                decoderOverrides[slotId] = mode
                val updatedCfg = slotConfigs[slotId]?.copy(videoDecoderOverride = mode)
                if (updatedCfg != null) slotConfigs[slotId] = updatedCfg
                updatedCfg to lastRequests[slotId]
            }
            runOnMain {
                val existingSlot = pool.getSlot(slotId)
                val effectiveCfg = cfg ?: existingSlot?.takeUnless { it.released }?.let { managed ->
                    SlotPlaybackConfig(
                        channelId = managed.currentChannelId,
                        isLive = managed.isLiveStream,
                        isMultiView = managed.isMultiViewMode,
                        forcedFormat = managed.lastForcedFormat,
                        playWhenReady = managed.player.playWhenReady,
                        startPositionMs = managed.lastStartPositionMs.takeIf { it != C.TIME_UNSET },
                        isVodReplay = managed.lastIsVodReplay,
                        preferExtensionAudio = managed.preferExtensionAudio,
                        enableMediaSession = managed.lastEnableMediaSession,
                        aspectMode = managed.lastAspectMode,
                        loudnessMode = managed.lastEngineConfig.broadcastLoudnessMode,
                        videoDecoderOverride = mode,
                        engineConfig = managed.lastEngineConfig,
                        bypassVodDiskCache = managed.lastBypassVodDiskCache,
                        subtitlesDisabled = managed.subtitlesDisabled,
                        backupDnsAttempted = managed.backupDnsAttempted,
                    )
                } ?: return@runOnMain
                val effectiveReq = req ?: existingSlot?.lastPlaybackRequest
                synchronized(stateLock) {
                    slotConfigs[slotId] = effectiveCfg
                    if (effectiveReq != null) lastRequests[slotId] = effectiveReq
                }
                val resumePositionMs = if (!effectiveCfg.isLive) {
                    existingSlot?.player?.currentPosition?.takeIf { it > 0L }
                        ?: existingSlot?.lastPositionMs?.takeIf { it != C.TIME_UNSET && it > 0L }
                        ?: effectiveCfg.startPositionMs
                        ?: C.TIME_UNSET
                } else {
                    C.TIME_UNSET
                }
                val effectivePlayWhenReady = existingSlot?.player?.playWhenReady ?: effectiveCfg.playWhenReady
                val effective = effectiveCfg.engineConfig.copy(
                    videoDecoderMode = mode ?: effectiveCfg.engineConfig.videoDecoderMode,
                    broadcastLoudnessMode = effectiveCfg.loudnessMode,
                )
                val effectiveChannelId = effectiveCfg.channelId.ifBlank { "slot-$slotId" }
                val managed = pool.getOrCreateSlot(
                    slotIndex = slotId,
                    isMultiView = effectiveCfg.isMultiView,
                    preferExtensionAudio = effectiveCfg.preferExtensionAudio,
                    enableMediaSession = effectiveCfg.enableMediaSession,
                    config = effective,
                    isLiveContent = effectiveCfg.isLive,
                    aspectMode = effectiveCfg.aspectMode,
                    channelId = effectiveChannelId,
                )
                if (effectiveReq != null) {
                    synchronized(stateLock) { tracksDirty.add(slotId) }
                    pool.playStream(
                        slot = managed,
                        channelId = effectiveChannelId,
                        request = effectiveReq,
                        isLive = effectiveCfg.isLive,
                        forcedFormat = effectiveCfg.forcedFormat,
                        playWhenReady = effectivePlayWhenReady,
                        startPositionMs = resumePositionMs,
                        isVodReplay = effectiveCfg.isVodReplay,
                        subtitleConfigurations = buildSubtitleConfigs(effectiveCfg),
                        subtitlesDisabled = effectiveCfg.subtitlesDisabled,
                        bypassVodDiskCache = effectiveCfg.bypassVodDiskCache,
                        preserveTrackOverrides = effectiveCfg.preserveTrackOverrides,
                    )
                    managed.backupDnsAttempted = effectiveCfg.backupDnsAttempted
                }
                refreshSlotState(slotId)
            }
        }

        private fun activePendingSeekMs(slot: IptvPlayerPool.ManagedSlot): Long? {
            val target = slot.pendingSeekPositionMs ?: return null
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (slot.pendingSeekGen != slot.prepGen ||
                nowMs - slot.pendingSeekRequestedAtMs >= IptvPlayerPool.PENDING_SEEK_TIMEOUT_MS
            ) {
                slot.pendingSeekPositionMs = null
                slot.dispatchedSeekSeq = 0L
                return null
            }
            return target
        }

        override fun currentPositionMs(): Long? {
            val slot = pool.getSlot(slotId) ?: return null
            activePendingSeekMs(slot)?.let { return it }
            return slot.player.currentPosition.takeIf { it >= 0L }
        }

        override fun confirmedPositionMs(): Long? {
            val slot = pool.getSlot(slotId) ?: return null
            if (activePendingSeekMs(slot) != null) {
                return slot.confirmedPositionMs.takeIf { slot.confirmedPositionGen == slot.prepGen && it >= 0L }
            }
            return slot.player.currentPosition.takeIf { it >= 0L }?.also { pos ->
                slot.confirmedPositionMs = pos
                slot.confirmedPositionGen = slot.prepGen
            }
        }

        override fun pendingSeekPositionMs(): Long? =
            pool.getSlot(slotId)?.let(::activePendingSeekMs)

        override fun seekableRangeMs(): SeekableRangeMs? =
            pool.resolveSeekableRangeMs(slotId)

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
            return slot.lastPlaybackRequest?.quota == null || StreamCapacity.device.owns(slot)
        }

        override fun capacityLeaseState(): SlotLeaseState {
            val slot = pool.getSlot(slotId)
            val req = slot?.lastPlaybackRequest ?: synchronized(stateLock) { lastRequests[slotId] }
            if (req?.quota == null) return SlotLeaseState.UNMETERED
            return if (slot != null && StreamCapacity.device.owns(slot)) {
                SlotLeaseState.HELD
            } else {
                SlotLeaseState.LOST
            }
        }

        override fun tuneTimingBreakdown(): TuneTimingBreakdown? = synchronized(stateLock) {
            tuneTimings[slotId]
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

    companion object {
        const val BACKEND_NAME = "Media3"
    }
}

/**
 * Coordinates per-slot and pool-wide lifecycle epochs so an asynchronous `releaseSlot` /
 * `releaseAll` posted from a background thread cannot clobber a newer `open` on the same slot,
 * and a queued `open` superseded by `releaseSlot` / `releaseAll` aborts before touching [IptvPlayerPool].
 */
internal class SlotLifecycleCoordinator {
    data class OpenToken(
        val slotEpoch: Long,
        val releaseAllEpoch: Long,
    )

    data class ReleaseAllToken(
        val releaseAllEpoch: Long,
        val capturedSlotEpochs: Map<Int, Long>,
    )

    private val slotEpochs = HashMap<Int, Long>()
    private var releaseAllEpoch: Long = 0L

    fun beginOpen(slotId: Int): OpenToken {
        val next = (slotEpochs[slotId] ?: 0L) + 1L
        slotEpochs[slotId] = next
        return OpenToken(slotEpoch = next, releaseAllEpoch = releaseAllEpoch)
    }

    fun isOpenStillCurrent(slotId: Int, token: OpenToken): Boolean =
        (slotEpochs[slotId] ?: 0L) == token.slotEpoch && releaseAllEpoch == token.releaseAllEpoch

    fun beginReleaseSlot(slotId: Int): Long {
        val next = (slotEpochs[slotId] ?: 0L) + 1L
        slotEpochs[slotId] = next
        return next
    }

    fun shouldExecuteReleaseSlot(slotId: Int, releaseToken: Long): Boolean =
        (slotEpochs[slotId] ?: 0L) == releaseToken

    fun beginReleaseAll(): ReleaseAllToken {
        val nextAll = ++releaseAllEpoch
        for (k in slotEpochs.keys.toList()) {
            slotEpochs[k] = (slotEpochs[k] ?: 0L) + 1L
        }
        return ReleaseAllToken(
            releaseAllEpoch = nextAll,
            capturedSlotEpochs = HashMap(slotEpochs),
        )
    }

    fun shouldExecuteReleaseAll(token: ReleaseAllToken): Boolean =
        releaseAllEpoch == token.releaseAllEpoch &&
            slotEpochs.none { (id, ep) -> ep != (token.capturedSlotEpochs[id] ?: 0L) }

    fun staleSlotsAfterReleaseAll(activeSlotIds: Collection<Int>, token: ReleaseAllToken): List<Int> =
        activeSlotIds.filter { id ->
            (slotEpochs[id] ?: 0L) == (token.capturedSlotEpochs[id] ?: 0L)
        }
}
