package com.dialbird.app.apple

import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerSlotState
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.SmbTextReadResult
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Swift-friendly localized string bridge using `List<Any>` instead of Kotlin `vararg Any`,
 * since Kotlin/Native maps `vararg` to `KotlinArray<Any?>` whereas `List<Any>` bridges to `[Any]`.
 */
interface AppleStringsDelegate {
    fun str(key: VmStringKey, args: List<Any>): String
    fun quantity(key: VmPluralKey, count: Int, args: List<Any>): String
}

/** Wraps an [AppleStringsDelegate] into a [Strings] implementation consumable by [DialbirdAppleContainer]. */
object AppleStringsBridgeFactory {
    fun create(delegate: AppleStringsDelegate): Strings = object : Strings {
        override fun str(key: VmStringKey, vararg args: Any): String =
            delegate.str(key, args.toList())

        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String =
            delegate.quantity(key, count, args.toList())
    }
}

fun createAppleStrings(delegate: AppleStringsDelegate): Strings =
    AppleStringsBridgeFactory.create(delegate)

/**
 * Base class for Swift [PlayerSlotHandle] implementations that resolves portal/dynamic URLs inside
 * Kotlin coroutines before invoking the plain synchronous [openResolvedStream] callback.
 */
abstract class ApplePlayerSlotHandleBase(
    val slotId: Int,
) : PlayerSlotHandle {
    final override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        val resolved = withContext(Dispatchers.IO) { request.materializeAsync() }
        openResolvedStream(resolved = resolved, config = config)
    }

    protected abstract fun openResolvedStream(
        resolved: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
    )
}

/**
 * Base class for the Apple Swift [PlaybackEngine] (hybrid MPVKit + AVPlayer).
 * Owns the Kotlin `StateFlow<Map<Int, PlayerSlotState>>` and listener registry so Swift never has
 * to instantiate `MutableStateFlow` or construct 34-field `PlayerSlotState` records manually.
 */
abstract class ApplePlaybackEngineBase : PlaybackEngine {
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val listenerLock = SynchronizedObject()
    private val listeners = LinkedHashSet<PlaybackEngineListener>()

    override fun addListener(listener: PlaybackEngineListener) {
        synchronized(listenerLock) {
            listeners.add(listener)
        }
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        synchronized(listenerLock) {
            listeners.remove(listener)
        }
    }

    private fun snapshotListeners(): List<PlaybackEngineListener> = synchronized(listenerLock) {
        listeners.toList()
    }

    fun slotState(slotId: Int): PlayerSlotState? = _slots.value[slotId]

    fun putSlotState(slotId: Int, state: PlayerSlotState) {
        _slots.update { cur -> cur + (slotId to state) }
    }

    fun removeSlotState(slotId: Int) {
        _slots.update { cur -> cur - slotId }
    }

    fun initOrUpdateSlotOpening(
        slotId: Int,
        config: SlotPlaybackConfig,
        streamUrl: String,
    ) {
        _slots.update { cur ->
            val prev = cur[slotId]
            val next = (prev ?: PlayerSlotState(slotId = slotId)).copy(
                slotId = slotId,
                channelId = config.channelId,
                isLive = config.isLive,
                isMultiView = config.isMultiView,
                format = config.forcedFormat,
                status = SlotPlaybackStatus.BUFFERING,
                playWhenReady = config.playWhenReady,
                isPlaying = false,
                isBuffering = true,
                firstFrameRendered = false,
                errorCode = PlaybackErrorCode.NONE,
                errorMessage = null,
                currentStreamUrl = streamUrl,
                preferExtensionAudio = config.preferExtensionAudio,
                hasMediaItem = streamUrl.isNotBlank(),
                hasMediaSession = config.enableMediaSession,
                backupDnsAttempted = config.backupDnsAttempted,
                isConnecting = true,
            )
            cur + (slotId to next)
        }
    }

    fun updateSlotPlaybackStatus(
        slotId: Int,
        status: SlotPlaybackStatus,
        isPlaying: Boolean,
        isBuffering: Boolean,
        isConnecting: Boolean = false,
    ) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (
                slotId to prev.copy(
                    status = status,
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                    isConnecting = isConnecting,
                )
            )
        }
        snapshotListeners().forEach { it.onPlaybackStatusChanged(slotId, status) }
    }

    fun updateSlotPlayWhenReady(slotId: Int, playWhenReady: Boolean, isPlaying: Boolean) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(playWhenReady = playWhenReady, isPlaying = isPlaying))
        }
        snapshotListeners().forEach { it.onPlayWhenReadyChanged(slotId, playWhenReady) }
    }

    fun updateSlotVideoFormat(
        slotId: Int,
        width: Int,
        height: Int,
        fps: Int,
        fpsFloat: Float,
        displayAspectRatio: Float,
        hdrFormat: String,
    ) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (
                slotId to prev.copy(
                    videoWidth = width,
                    videoHeight = height,
                    videoFps = fps,
                    videoFpsFloat = fpsFloat,
                    displayAspectRatio = displayAspectRatio,
                    hdrFormat = hdrFormat,
                )
            )
        }
        snapshotListeners().forEach {
            it.onVideoFormatChanged(slotId, width, height, fps, fpsFloat, displayAspectRatio, hdrFormat)
        }
    }

    fun updateSlotFirstFrame(slotId: Int, streamUrl: String) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(firstFrameRendered = true, isConnecting = false, isBuffering = false))
        }
        snapshotListeners().forEach { it.onFirstVideoFrame(slotId, streamUrl) }
    }

    fun updateSlotTracks(
        slotId: Int,
        audioTracks: List<com.dialbird.app.player.MediaTrackOption>,
        subtitleTracks: List<com.dialbird.app.player.MediaTrackOption>,
    ) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(audioTracks = audioTracks, subtitleTracks = subtitleTracks))
        }
        snapshotListeners().forEach { it.onTracksChanged(slotId) }
    }

    fun updateSlotCues(slotId: Int, cues: List<TextCue>) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(cues = cues))
        }
        snapshotListeners().forEach { it.onCuesChanged(slotId, cues) }
    }

    fun updateSlotSeekable(slotId: Int, isSeekable: Boolean) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(isSeekable = isSeekable))
        }
        snapshotListeners().forEach { it.onSeekableChanged(slotId, isSeekable) }
    }

    fun markSlotFormatFlipAttempted(slotId: Int) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(formatFlipAttempted = true))
        }
    }

    fun markSlotAudioExtensionRetryAttempted(slotId: Int) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(audioExtensionRetryAttempted = true))
        }
    }

    fun markSlotCodecRetryAttempted(slotId: Int) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(codecRetryAttempted = true))
        }
    }

    fun markSlotJellyfinTranscodeFallbackAttempted(slotId: Int) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(jellyfinTranscodeFallbackAttempted = true))
        }
    }

    fun resetSlotRetryFlags(slotId: Int) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (
                slotId to prev.copy(
                    formatFlipAttempted = false,
                    audioExtensionRetryAttempted = false,
                    codecRetryAttempted = false,
                    jellyfinTranscodeFallbackAttempted = false,
                )
            )
        }
    }

    fun notifyPoolChanged() {
        snapshotListeners().forEach { it.onPoolChanged() }
    }

    fun notifyPlaybackActivityChanged() {
        snapshotListeners().forEach { it.onPlaybackActivityChanged() }
    }

    fun notifyExternalPlaybackCommand(slotId: Int, wantPlay: Boolean) {
        snapshotListeners().forEach { it.onExternalPlaybackCommand(slotId, wantPlay) }
    }

    fun notifyExternalStopCommand(slotId: Int) {
        snapshotListeners().forEach { it.onExternalStopCommand(slotId) }
    }

    fun notifyStreamEnded(slotId: Int) {
        updateSlotPlaybackStatus(
            slotId = slotId,
            status = SlotPlaybackStatus.ENDED,
            isPlaying = false,
            isBuffering = false,
            isConnecting = false,
        )
        snapshotListeners().forEach { it.onStreamEnded(slotId) }
    }

    fun notifyStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (
                slotId to prev.copy(
                    status = SlotPlaybackStatus.ERROR,
                    isPlaying = false,
                    isBuffering = false,
                    isConnecting = false,
                    errorCode = errorCode,
                    errorMessage = message,
                )
            )
        }
        snapshotListeners().forEach { it.onStreamUnavailable(slotId, errorCode, message) }
    }

    fun emitSlotError(
        slotId: Int,
        errorCode: PlaybackErrorCode,
        localizedMessage: String?,
        httpStatusCode: Int?,
        transportErrorMessage: String?,
        isBehindLiveWindow: Boolean = false,
        isUnrecognizedFormat: Boolean = false,
        isAudioDecoderError: Boolean = false,
        isDecoderFailure: Boolean = false,
        isCodecResourceExhausted: Boolean = false,
    ) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (
                slotId to prev.copy(
                    status = SlotPlaybackStatus.ERROR,
                    isPlaying = false,
                    isBuffering = false,
                    isConnecting = false,
                    errorCode = errorCode,
                    errorMessage = localizedMessage ?: transportErrorMessage,
                )
            )
        }
        val event = SlotErrorEvent(
            errorCode = errorCode,
            rawErrorCode = httpStatusCode ?: 0,
            localizedMessage = localizedMessage,
            httpStatusCode = httpStatusCode,
            retryAfterHeader = null,
            transportErrorMessage = transportErrorMessage,
            isBehindLiveWindow = isBehindLiveWindow,
            isUnrecognizedFormat = isUnrecognizedFormat,
            isAudioDecoderError = isAudioDecoderError,
            isDecoderFailure = isDecoderFailure,
            isCodecResourceExhausted = isCodecResourceExhausted,
        )
        snapshotListeners().forEach { it.onSlotError(slotId, event) }
    }
}

/**
 * Ergonomic builders for multi-field KMP entities whose default parameters are not bridged to Swift.
 */
object AppleModelBuilders {
    fun makePlaylistSource(
        id: String,
        name: String,
        sourceType: String,
        classificationMode: String,
        priority: Int,
        maxConnections: Int,
        includeUnmatchedGroups: Boolean,
        includeSportsReplayVod: Boolean,
        userAgent: String,
        epgOffsetMinutes: Int,
        enabled: Boolean,
        includedGroupsJson: String?,
    ): PlaylistSourceEntity = PlaylistSourceEntity(
        id = id,
        name = name,
        sourceType = sourceType,
        classificationMode = classificationMode,
        priority = priority,
        maxConnections = maxConnections,
        includeUnmatchedGroups = includeUnmatchedGroups,
        includeSportsReplayVod = includeSportsReplayVod,
        userAgent = userAgent,
        epgOffsetMinutes = epgOffsetMinutes,
        enabled = enabled,
        includedGroupsJson = includedGroupsJson,
    )

    fun makeSourceSecrets(
        playlistUrl: String,
        epgUrl: String,
        xtreamBaseUrl: String,
        xtreamBackupBaseUrl: String,
        xtreamUsername: String,
        xtreamPassword: String,
        portalUrl: String,
        portalMac: String,
        portalUser: String,
        portalPassword: String,
        hdhomerunHost: String,
        dispatcharrUrl: String,
        dispatcharrProfile: String,
        dispatcharrApiUsername: String,
        dispatcharrApiPassword: String,
        dispatcharrApiToken: String,
    ): SourceSecrets = SourceSecrets(
        playlistUrl = playlistUrl,
        epgUrl = epgUrl,
        xtreamBaseUrl = xtreamBaseUrl,
        xtreamBackupBaseUrl = xtreamBackupBaseUrl,
        xtreamUsername = xtreamUsername,
        xtreamPassword = xtreamPassword,
        portalUrl = portalUrl,
        portalMac = portalMac,
        portalUser = portalUser,
        portalPassword = portalPassword,
        hdhomerunHost = hdhomerunHost,
        dispatcharrUrl = dispatcharrUrl,
        dispatcharrProfile = dispatcharrProfile,
        dispatcharrApiUsername = dispatcharrApiUsername,
        dispatcharrApiPassword = dispatcharrApiPassword,
        dispatcharrApiToken = dispatcharrApiToken,
    )

    fun makeSmbDvrConfig(
        enabled: Boolean,
        host: String,
        share: String,
        subdir: String,
        username: String,
        password: String,
        domain: String,
        allowUnencryptedSmb2Fallback: Boolean,
    ): SmbDvrConfig = SmbDvrConfig(
        enabled = enabled,
        host = host,
        share = share,
        subdir = subdir,
        username = username,
        password = password,
        domain = domain,
        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
    )

    fun makeDiagnosticsSnapshot(
        videoWidth: Int,
        videoHeight: Int,
        frameRate: Float,
        videoMime: String,
        videoCodec: String,
        videoBitrateKbps: Int,
        audioMime: String,
        audioChannels: Int,
        audioSampleRateHz: Int,
        bufferedDurationMs: Long,
        droppedFrames: Int,
        decoderMode: String,
        isLive: Boolean,
        playbackSpeed: Float,
        hdrFormat: String,
    ): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot(
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        frameRate = frameRate,
        videoMime = videoMime,
        videoCodec = videoCodec,
        videoBitrateKbps = videoBitrateKbps,
        bitrateEstimated = false,
        audioMime = audioMime,
        audioChannels = audioChannels,
        audioSampleRateHz = audioSampleRateHz,
        bufferedDurationMs = bufferedDurationMs,
        droppedFrames = droppedFrames,
        decoderMode = decoderMode,
        isLive = isLive,
        playbackSpeed = playbackSpeed,
        hdrFormat = hdrFormat,
    )

    fun copyRecordingWith(
        item: Recording,
        status: String,
        detail: String,
        smbRelativePath: String?,
        smbTargetId: String?,
    ): Recording = item.copy(
        status = status,
        detail = detail,
        smbRelativePath = smbRelativePath,
        smbTargetId = smbTargetId,
    )

    fun makeMediaTrackOption(
        groupIndex: Int,
        trackIndex: Int,
        label: String,
        language: String,
        isSelected: Boolean,
        trackType: Int,
        rawLabel: String,
        channelCount: Int,
        mimeType: String,
        isDefault: Boolean,
        trackId: String,
    ): MediaTrackOption = MediaTrackOption(
        groupIndex = groupIndex,
        trackIndex = trackIndex,
        label = label,
        language = language,
        isSelected = isSelected,
        trackType = trackType,
        rawLabel = rawLabel,
        channelCount = channelCount,
        mimeType = mimeType,
        isDefault = isDefault,
        trackId = trackId,
    )

    fun makeTextCue(text: String): TextCue = TextCue(text = text)

    fun makeQrMatrix(width: Int, height: Int, bits: BooleanArray): QrMatrix =
        QrMatrix(width = width, height = height, bits = bits)

    fun makePlaybackRequest(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
    ): ResolvedPlaybackRequest = ResolvedPlaybackRequest(
        url = url,
        userAgent = userAgent,
        headers = headers,
        allowPrivateLan = true,
    )

    fun makeRecordingPlaybackConfig(
        recordingId: String,
        startPositionMs: Long?,
        engineConfig: com.dialbird.app.player.PlayerEngineConfig,
        aspectMode: com.dialbird.app.player.VideoAspectMode,
    ): SlotPlaybackConfig = SlotPlaybackConfig(
        channelId = recordingId,
        isLive = false,
        isMultiView = false,
        forcedFormat = StreamFormat.AUTO,
        playWhenReady = true,
        startPositionMs = startPositionMs,
        isVodReplay = true,
        bypassVodDiskCache = true,
        preserveTrackOverrides = false,
        preferExtensionAudio = false,
        enableMediaSession = true,
        engineConfig = engineConfig,
        aspectMode = aspectMode,
        videoDecoderOverride = null,
        loudnessMode = engineConfig.broadcastLoudnessMode,
        backupDnsAttempted = false,
        externalSubtitles = emptyList(),
    )
}

/** Deterministic Swift factories for sealed-class outcomes without relying on ObjC `data object` names. */
object AppleResultFactories {
    fun smbTestResult(ok: Boolean, encrypted: Boolean, detail: String, errorCode: String?): SmbTestResult =
        SmbTestResult(ok = ok, encrypted = encrypted, detail = detail, errorCode = errorCode)

    fun smbDeleted(): SmbDeleteResult = SmbDeleteResult.Deleted
    fun smbDeleteNotFound(): SmbDeleteResult = SmbDeleteResult.NotFound
    fun smbDeleteFailed(reason: String): SmbDeleteResult = SmbDeleteResult.Failed(reason)

    fun smbSizeFound(bytes: Long): SmbSizeResult = SmbSizeResult.Found(bytes)
    fun smbSizeNotFound(): SmbSizeResult = SmbSizeResult.NotFound
    fun smbSizeUnreachable(): SmbSizeResult = SmbSizeResult.Unreachable

    fun smbTextFound(text: String): SmbTextReadResult = SmbTextReadResult.Found(text)
    fun smbTextNotFound(): SmbTextReadResult = SmbTextReadResult.NotFound
    fun smbTextReadError(): SmbTextReadResult = SmbTextReadResult.ReadError

    fun recordingRemoved(): RecordingRemoveResult = RecordingRemoveResult.Removed
    fun recordingBlockedActive(): RecordingRemoveResult = RecordingRemoveResult.BlockedActive
    fun recordingNasMismatch(): RecordingRemoveResult = RecordingRemoveResult.NasTargetMismatch
    fun recordingStorageDeleteFailed(storage: String, reason: String): RecordingRemoveResult =
        RecordingRemoveResult.StorageDeleteFailed(storage = storage, reason = reason)
}
