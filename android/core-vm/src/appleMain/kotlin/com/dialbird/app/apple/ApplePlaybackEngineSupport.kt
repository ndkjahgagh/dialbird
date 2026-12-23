package com.dialbird.app.apple

import com.dialbird.app.GuideSearchTime
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.SyncMessageResolver
import com.dialbird.app.data.ingest.SyncStringKey
import com.dialbird.app.player.MpvTrackList
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.ParentalControlsMessageResolver
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.api.PlayerSlotState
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
import com.dialbird.app.vm.core.HostConnectivityGate
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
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
    fun syncText(resource: String, count: Int, fallback: String, args: List<Any>): String
    fun str(key: VmStringKey, args: List<Any>): String
    fun quantity(key: VmPluralKey, count: Int, args: List<Any>): String
}

/** Wraps an [AppleStringsDelegate] into a [Strings] implementation consumable by [DialbirdAppleContainer]. */
object AppleStringsBridgeFactory {
    private fun SyncStringKey.resourceKey(): String = when (this) {
        SyncStringKey.ERR_CREDS_UNAVAILABLE -> "err_sync_creds_unavailable"
        SyncStringKey.ERR_CREDS_UNLOCK_RETRY -> "err_sync_creds_unlock_retry"
        SyncStringKey.ERR_DISPATCHARR_URL_INVALID -> "err_sync_dispatcharr_url_invalid"
        SyncStringKey.ERR_PORTAL_GUIDE_UNAVAILABLE -> "err_sync_portal_guide_unavailable"
        SyncStringKey.ERR_SOURCE_NOT_FOUND -> "err_sync_source_not_found"
        SyncStringKey.ERR_LOCAL_DOC_UNAVAILABLE -> "err_sync_local_doc_unavailable"
        SyncStringKey.ERR_PLAYLIST_DOC_UNAVAILABLE -> "err_sync_playlist_doc_unavailable"
        SyncStringKey.ERR_EMPTY_PLAYLIST -> "err_sync_empty_playlist"
        SyncStringKey.ERR_AMBIGUOUS_SAVED_CHANNELS -> "err_sync_ambiguous_saved_channels"
        SyncStringKey.ERR_INVALID_PLAYLIST -> "err_sync_invalid_playlist"
        SyncStringKey.ERR_REPLAY_INCOMPLETE -> "err_sync_replay_incomplete"
        SyncStringKey.ERR_PORTAL_REPLAYS_UNAVAILABLE -> "err_sync_portal_replays_unavailable"
        SyncStringKey.ERR_PLAYLIST_URL_BLANK -> "err_sync_playlist_url_blank"
        SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT -> "err_sync_playlist_catalog_limit"
        SyncStringKey.ERR_SELECT_DOC_AGAIN -> "err_sync_select_doc_again"
        SyncStringKey.ERR_NO_LIVE_CHANNELS -> "err_sync_no_live_channels"
        SyncStringKey.ERR_EMPTY_XMLTV_RESPONSE -> "err_sync_empty_xmltv_response"
        SyncStringKey.ERR_EMPTY_XMLTV_PRESERVED -> "err_sync_empty_xmltv_preserved"
        SyncStringKey.ERR_EPG_URL_SAFE -> "err_sync_epg_url_safe"
        SyncStringKey.ERR_DISPATCHARR_AUTH -> "err_sync_dispatcharr_auth"
        SyncStringKey.ERR_DISPATCHARR_PROFILE -> "err_sync_dispatcharr_profile"
        SyncStringKey.ERR_NOT_DISPATCHARR -> "source_dispatcharr_err_not_dispatcharr"
        SyncStringKey.ERR_PROVIDER_TIMEOUT -> "err_sync_provider_timeout"
        SyncStringKey.ERR_PROVIDER_CONNECT -> "err_sync_provider_connect"
        SyncStringKey.ERR_PROVIDER_HOST -> "err_sync_provider_host"
        SyncStringKey.ERR_PROVIDER_SSL -> "err_sync_provider_ssl"
        SyncStringKey.ERR_GENERIC_FAILED -> "err_sync_generic_failed"
        SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN -> "source_read_entries_none_shown"
        SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES -> "source_insecure_live_entries"
    }

    fun create(delegate: AppleStringsDelegate): Strings = object : Strings, SyncMessageResolver, ParentalControlsMessageResolver {
        override fun alreadyEnabled(): String = str(VmStringKey.PARENTAL_ALREADY_ENABLED)
        override fun pinDigitRequirement(): String =
            delegate.syncText("parental_pin_digit_requirement", -1, "PIN", emptyList())
        override fun tryAgainSeconds(seconds: Int): String =
            quantity(VmPluralKey.PARENTAL_TRY_AGAIN_SECONDS, seconds, seconds)

        override fun resolveString(key: SyncStringKey, fallback: String, vararg args: Any): String =
            delegate.syncText(key.resourceKey(), -1, fallback, args.toList())

        override fun resolvePlural(key: SyncStringKey, count: Int, fallback: String, vararg args: Any): String =
            delegate.syncText(key.resourceKey(), count, fallback, args.toList())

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
    @Throws(Exception::class)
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
 * Swift helper entry point for [PlayerSlotHandle.open]. Both [PlayerSlotHandle.open] and this
 * wrapper declare `@Throws(Exception::class)` so a Kotlin exception raised while materializing
 * or opening the request surfaces as a Swift `throws` error instead of terminating the app (audit C08).
 */
object AppleSlotOpener {
    @Throws(Exception::class)
    suspend fun openSlot(handle: PlayerSlotHandle, request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        handle.open(request, config)
    }
}

/**
 * Base class for the Apple Swift [PlaybackEngine] (hybrid MPVKit + AVPlayer).
 * Owns the Kotlin `StateFlow<Map<Int, PlayerSlotState>>` and listener registry so Swift never has
 * to instantiate `MutableStateFlow` or construct 34-field `PlayerSlotState` records manually.
 */
abstract class ApplePlaybackEngineBase : PlaybackEngine {
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val prepGenSeq = VmAtomicLong(0L)
    private val connectivityGate = VmAtomicReference<HostConnectivityGate?>(null)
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

    open override fun releaseAll() {
        super.releaseAll()
    }

    internal fun setConnectivityGate(gate: HostConnectivityGate) = connectivityGate.set(gate)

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

    fun currentPrepGen(slotId: Int): Long = _slots.value[slotId]?.prepGen ?: 0L

    fun beginOrUpdateSlotOpening(
        slotId: Int,
        config: SlotPlaybackConfig,
        streamUrl: String,
    ) {
        val nextGen = prepGenSeq.incrementAndGet()
        _slots.update { cur ->
            val prev = cur[slotId]
            val sameChannel = prev != null && prev.channelId == config.channelId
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
                prepGen = nextGen,
                currentStreamUrl = streamUrl,
                preferExtensionAudio = config.preferExtensionAudio,
                hasMediaItem = streamUrl.isNotBlank(),
                hasMediaSession = config.enableMediaSession,
                formatFlipAttempted = if (sameChannel) prev.formatFlipAttempted else false,
                audioExtensionRetryAttempted = if (sameChannel) prev.audioExtensionRetryAttempted else false,
                codecRetryAttempted = if (sameChannel) prev.codecRetryAttempted else false,
                jellyfinTranscodeFallbackAttempted = if (sameChannel) prev.jellyfinTranscodeFallbackAttempted else false,
                backupDnsAttempted = config.backupDnsAttempted,
                isConnecting = true,
                audioGainPercent = config.engineConfig.clampedAudioGainPercent,
            )
            cur + (slotId to next)
        }
    }

    fun updateSlotEngineBackend(slotId: Int, backendName: String) {
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(activeEngineBackend = backendName))
        }
    }

    fun updateSlotAudioGainPercent(slotId: Int, percent: Int) {
        val clamped = PlaybackConstants.clampAudioGainPercent(percent)
        _slots.update { cur ->
            val prev = cur[slotId] ?: return@update cur
            cur + (slotId to prev.copy(audioGainPercent = clamped))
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
        emitSlotError(
            slotId = slotId,
            errorCode = errorCode,
            localizedMessage = localizedMessage,
            httpStatusCode = httpStatusCode,
            transportErrorMessage = transportErrorMessage,
            isBehindLiveWindow = isBehindLiveWindow,
            isUnrecognizedFormat = isUnrecognizedFormat,
            isAudioDecoderError = isAudioDecoderError,
            isDecoderFailure = isDecoderFailure,
            isCodecResourceExhausted = isCodecResourceExhausted,
            retryAfterHeader = null,
        )
    }

    fun emitSlotError(
        slotId: Int,
        errorCode: PlaybackErrorCode,
        localizedMessage: String?,
        httpStatusCode: Int?,
        transportErrorMessage: String?,
        isBehindLiveWindow: Boolean,
        isUnrecognizedFormat: Boolean,
        isAudioDecoderError: Boolean,
        isDecoderFailure: Boolean,
        isCodecResourceExhausted: Boolean,
        retryAfterHeader: String?,
    ) = publishSlotError(slotId, errorCode, localizedMessage, httpStatusCode, transportErrorMessage,
        isBehindLiveWindow, isUnrecognizedFormat, isAudioDecoderError, isDecoderFailure,
        isCodecResourceExhausted, retryAfterHeader, false)

    fun emitUnsupportedDrm(slotId: Int, message: String) =
        publishSlotError(slotId, PlaybackErrorCode.UNAVAILABLE, message, null, null,
            false, false, false, false, false, null, true)

    private fun publishSlotError(
        slotId: Int,
        errorCode: PlaybackErrorCode,
        localizedMessage: String?,
        httpStatusCode: Int?,
        transportErrorMessage: String?,
        isBehindLiveWindow: Boolean,
        isUnrecognizedFormat: Boolean,
        isAudioDecoderError: Boolean,
        isDecoderFailure: Boolean,
        isCodecResourceExhausted: Boolean,
        retryAfterHeader: String?,
        isDrmUnsupported: Boolean,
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
        val gate = connectivityGate.get()
        val providerStatus = if (gate == null) httpStatusCode else gate.providerHttpStatus(httpStatusCode)
        val event = SlotErrorEvent(
            isDrmUnsupported = isDrmUnsupported,
            errorCode = errorCode,
            rawErrorCode = providerStatus ?: 0,
            localizedMessage = localizedMessage,
            httpStatusCode = providerStatus,
            retryAfterHeader = retryAfterHeader,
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
    // Validate with the URL parsers used when opening the source.
    fun validStalkerSource(url: String, mac: String): Boolean =
        StalkerPortal.validMac(mac) && runCatching { StalkerPortal.endpointsParsed(url) }.isSuccess

    fun hdHomeRunBase(url: String): String? =
        HdHomeRunClient.normalizeBase(url).takeIf { it.isNotEmpty() && HdHomeRunClient.isValidLanBase(it) }

    fun dispatcharrBase(url: String): String? = DispatcharrUrls.normalizeBaseUrl(url)?.baseUrl

    fun dispatcharrProfileFromUrl(url: String): String = DispatcharrUrls.normalizeBaseUrl(url)?.profileFromPath.orEmpty()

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
    ): PlaylistSourceEntity = makePlaylistSource(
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
        manualExpiryEpochSec = null,
    )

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
        manualExpiryEpochSec: Long?,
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
        manualExpiryEpochSec = manualExpiryEpochSec,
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
    ): SourceSecrets = makeSourceSecrets(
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
        exportHeaderName = "",
        exportHeaderValue = "",
        configuredMaxConnections = null,
        sharedConnectionAccount = "",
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
        exportHeaderName: String,
        exportHeaderValue: String,
        configuredMaxConnections: Int?,
        sharedConnectionAccount: String,
    ): SourceSecrets = makeSourceSecrets(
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
        exportHeaderName = exportHeaderName,
        exportHeaderValue = exportHeaderValue,
        configuredMaxConnections = configuredMaxConnections,
        sharedConnectionAccount = sharedConnectionAccount,
        xtreamFallbackBaseUrls = emptyList(),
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
        exportHeaderName: String,
        exportHeaderValue: String,
        configuredMaxConnections: Int?,
        sharedConnectionAccount: String,
        xtreamFallbackBaseUrls: List<String>,
    ): SourceSecrets = SourceSecrets(
        playlistUrl = playlistUrl,
        epgUrl = epgUrl,
        xtreamBaseUrl = xtreamBaseUrl,
        xtreamBackupBaseUrl = xtreamBackupBaseUrl,
        xtreamFallbackBaseUrls = xtreamFallbackBaseUrls,
        xtreamUsername = xtreamUsername,
        xtreamPassword = xtreamPassword,
        exportHeaderName = exportHeaderName,
        exportHeaderValue = exportHeaderValue,
        configuredMaxConnections = configuredMaxConnections,
        sharedConnectionAccount = sharedConnectionAccount,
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
    ): MediaTrackOption = makeMediaTrackOption(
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
        isForced = false,
        isHearingImpaired = false,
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
        isForced: Boolean,
        isHearingImpaired: Boolean,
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
        isForced = isForced,
        isHearingImpaired = isHearingImpaired,
    )

    fun withTrackIdentity(track: MediaTrackOption, external: Boolean, index: Int): MediaTrackOption =
        track.copy(isExternal = external, streamIndex = index.takeIf { !external && it >= 0 })

    fun withSidecarRoles(tracks: List<MediaTrackOption>, sidecars: List<ExternalSubtitleConfig>): List<MediaTrackOption> =
        MpvTrackList.attachSidecarRoles(tracks, sidecars)

    fun programsForChannels(state: MainUiState, ids: List<String>): Map<String, List<EpgProgramEntity>> =
        ids.associateWith { state.epgByChannelId[it].orEmpty() }

    fun makeSavedGuideSearch(
        name: String,
        query: String,
        category: String,
        time: GuideSearchTime,
        excludeRecorded: Boolean,
    ): SavedGuideSearch = SavedGuideSearch(
        name = name,
        query = query,
        category = category,
        time = time,
        excludeRecorded = excludeRecorded,
    )

    fun makeChannelGroupingMerge(primaryId: String, peerId: String): ChannelGrouping.Edit =
        ChannelGrouping.Edit.Merge(primaryId = primaryId, peerId = peerId)

    fun makeChannelGroupingSplit(primaryId: String, peerId: String): ChannelGrouping.Edit =
        ChannelGrouping.Edit.Split(primaryId = primaryId, peerId = peerId)

    fun makeChannelGroupingReset(primaryId: String): ChannelGrouping.Edit =
        ChannelGrouping.Edit.Reset(primaryId = primaryId)

    fun makeTextCue(text: String): TextCue = TextCue(text = text)

    fun makeQrMatrix(width: Int, height: Int, bits: BooleanArray): QrMatrix =
        QrMatrix(width = width, height = height, bits = bits)

    fun makePlaybackRequest(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
    ): ResolvedPlaybackRequest = ResolvedPlaybackRequest(
        url = url,
        userAgent = userAgent,
        headers = headers,
        allowPrivateLan = allowPrivateLan,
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

    fun makeUserProfile(
        id: String = "",
        name: String,
        avatarColor: String = "#38BDF8",
        isKidsProfile: Boolean = false,
        pinHash: String = "",
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
    ): UserProfileEntity = UserProfileEntity(
        id = id,
        name = name,
        avatarColor = avatarColor,
        isKidsProfile = isKidsProfile,
        pinHash = pinHash,
        allowedGroupsJson = allowedGroupsJson,
        countryFilterJson = countryFilterJson,
    )

    fun makeUserSyncConfig(
        enabled: Boolean,
        backend: UserSyncBackend,
        webDavBaseUrl: String = "",
        webDavUsername: String = "",
        webDavPassword: String = "",
        webDavAllowPrivateLanHttp: Boolean = false,
        smbRelativePath: String = "DialbirdSync/dialbird-sync.json",
        syncPassphrase: String = "",
    ): UserSyncConfig = UserSyncConfig(
        enabled = enabled,
        backend = backend,
        webDavBaseUrl = webDavBaseUrl,
        webDavUsername = webDavUsername,
        webDavPassword = webDavPassword,
        webDavAllowPrivateLanHttp = webDavAllowPrivateLanHttp,
        smbRelativePath = smbRelativePath,
        syncPassphrase = syncPassphrase,
    )

    fun makeTmdbConfig(
        enabled: Boolean,
        apiReadAccessToken: String = "",
    ): TmdbConfig = TmdbConfig(
        enabled = enabled,
        apiReadAccessToken = apiReadAccessToken,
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

    fun dvrScheduled(recording: Recording): AppleDvrScheduleResult =
        AppleDvrScheduleResult.Scheduled(recording)

    fun dvrScheduled(recording: Recording, appliedTrims: List<Recording>): AppleDvrScheduleResult =
        AppleDvrScheduleResult.Scheduled(recording = recording, appliedTrims = appliedTrims)

    fun dvrScheduleFailed(reason: String): AppleDvrScheduleResult =
        AppleDvrScheduleResult.Failed(reason)

    /** [errorCode]: the LAN DVR Companion's `code` (a `DvrScheduleErrorReason` name), localized by the VM (D-45). */
    fun dvrScheduleFailed(reason: String, errorCode: String?): AppleDvrScheduleResult =
        AppleDvrScheduleResult.Failed(reason = reason, errorCode = errorCode)
}
