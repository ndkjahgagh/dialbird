package com.dialbird.app.apple

import com.dialbird.app.DialbirdStore
import com.dialbird.app.GuideSearchTime
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.PlexTrackMatcher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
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
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackHandoffDescriptor
import com.dialbird.app.player.VideoFrameStallDetector
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.SmbTextReadResult
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.StreamConsumerKind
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
        SyncStringKey.ERR_PLAYLIST_PARTIAL -> "err_sync_playlist_partial"
        SyncStringKey.ERR_PLAYLIST_SHRANK -> "err_sync_playlist_shrank"
        SyncStringKey.ERR_LINEUP_IMPACT -> "err_sync_lineup_impact"
        SyncStringKey.ERR_SELECT_DOC_AGAIN -> "err_sync_select_doc_again"
        SyncStringKey.ERR_NO_LIVE_CHANNELS -> "err_sync_no_live_channels"
        SyncStringKey.ERR_EMPTY_XMLTV_RESPONSE -> "err_sync_empty_xmltv_response"
        SyncStringKey.ERR_EMPTY_XMLTV_PRESERVED -> "err_sync_empty_xmltv_preserved"
        SyncStringKey.ERR_GUIDE_SHRANK -> "err_guide_shrank"
        SyncStringKey.ERR_EPG_URL_SAFE -> "err_sync_epg_url_safe"
        SyncStringKey.ERR_DISPATCHARR_AUTH -> "err_sync_dispatcharr_auth"
        SyncStringKey.ERR_DISPATCHARR_PROFILE -> "err_sync_dispatcharr_profile"
        SyncStringKey.ERR_JELLYFIN_SIGN_IN -> "err_sync_jellyfin_sign_in"
        SyncStringKey.ERR_JELLYFIN_GUIDE_UNAVAILABLE -> "err_sync_jellyfin_guide_unavailable"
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

/**
 * T05: Apple viewer capacity lease tracker mirroring Desktop's `DesktopViewerCapacityLeases` using
 * KMP-safe synchronization over [StreamCapacity.device] so Apple live/VOD/Multi-View slots enforce
 * provider connection limits and preemption identically to Android & Desktop.
 */
class AppleViewerCapacityLeases(
    private val capacity: StreamCapacity = StreamCapacity.device,
) {
    private class ViewerLease(
        val slotId: Int,
        val generation: Long,
    ) {
        override fun toString(): String = "AppleViewerLease(slot=$slotId,gen=$generation)"
    }

    enum class AcquireResult {
        ACQUIRED,
        LIMIT_REACHED,
        SUPERSEDED,
    }

    private val lock = SynchronizedObject()
    private val tokensByKey = HashMap<Pair<Int, Long>, ViewerLease>()
    private val activeTokens = HashMap<Int, ViewerLease>()
    private val leaseRequired = HashSet<Int>()
    private val held = HashSet<Int>()
    private val generationCounter = VmAtomicLong(0L)
    private val slotGenerations = HashMap<Int, Long>()

    private fun currentGenerationLocked(slotId: Int): Long =
        slotGenerations.getOrPut(slotId) { generationCounter.incrementAndGet() }

    private fun tokenForLocked(slotId: Int, generation: Long): ViewerLease =
        tokensByKey.getOrPut(slotId to generation) { ViewerLease(slotId, generation) }.also {
            activeTokens[slotId] = it
        }

    fun capacityOwner(slotId: Int): Any = synchronized(lock) {
        val gen = currentGenerationLocked(slotId)
        tokenForLocked(slotId, gen)
    }

    fun beginOpen(slotId: Int): Long = synchronized(lock) {
        val next = generationCounter.incrementAndGet()
        slotGenerations[slotId] = next
        activeTokens[slotId] = ViewerLease(slotId, next).also { tokensByKey[slotId to next] = it }
        next
    }

    fun acquire(
        slotId: Int,
        generation: Long,
        quota: ProviderQuota,
        isAudible: () -> Boolean,
        onPreempted: () -> Unit,
    ): AcquireResult {
        val token: ViewerLease = synchronized(lock) {
            if (slotGenerations[slotId] != generation) return AcquireResult.SUPERSEDED
            val leaseToken = tokenForLocked(slotId, generation)
            leaseRequired.add(slotId)
            held.add(slotId)
            leaseToken
        }
        val acquired = capacity.watch(
            owner = token,
            quota = quota,
            consumerKind = StreamConsumerKind.LIVE_VIEWER,
            isAudible = isAudible,
        ) {
            val shouldNotify = synchronized(lock) {
                if (slotGenerations[slotId] != generation) return@synchronized false
                held.remove(slotId)
            }
            if (shouldNotify) onPreempted()
        }
        val stillCurrent = synchronized(lock) {
            val current = slotGenerations[slotId] == generation
            if (!acquired || !current) {
                tokensByKey.remove(slotId to generation)
                if (current) {
                    held.remove(slotId)
                }
            }
            current
        }
        if (!acquired) {
            capacity.release(token)
            return if (!stillCurrent) AcquireResult.SUPERSEDED else AcquireResult.LIMIT_REACHED
        }
        if (!stillCurrent) {
            capacity.release(token)
            return AcquireResult.SUPERSEDED
        }
        return AcquireResult.ACQUIRED
    }

    fun releaseIfCurrent(slotId: Int, generation: Long) {
        val tokenToRelease: ViewerLease? = synchronized(lock) {
            if (slotGenerations[slotId] != generation) return
            slotGenerations[slotId] = generationCounter.incrementAndGet()
            val tok = tokensByKey.remove(slotId to generation)
            if (activeTokens[slotId] === tok) activeTokens.remove(slotId)
            if (held.remove(slotId)) tok else null
        }
        if (tokenToRelease != null) capacity.release(tokenToRelease)
    }

    fun forget(slotId: Int) {
        val tokensToRelease: List<ViewerLease> = synchronized(lock) {
            slotGenerations[slotId] = generationCounter.incrementAndGet()
            leaseRequired.remove(slotId)
            held.remove(slotId)
            val removed = ArrayList<ViewerLease>()
            val it = tokensByKey.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.first == slotId) {
                    removed.add(entry.value)
                    it.remove()
                }
            }
            activeTokens.remove(slotId)?.let { active ->
                if (removed.none { it === active }) removed.add(active)
            }
            removed
        }
        for (tok in tokensToRelease) capacity.release(tok)
    }

    fun release(slotId: Int) {
        val tokensToRelease: List<ViewerLease> = synchronized(lock) {
            slotGenerations[slotId] = generationCounter.incrementAndGet()
            held.remove(slotId)
            val removed = ArrayList<ViewerLease>()
            val it = tokensByKey.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.first == slotId) {
                    removed.add(entry.value)
                    it.remove()
                }
            }
            activeTokens.remove(slotId)?.let { active ->
                if (removed.none { it === active }) removed.add(active)
            }
            removed
        }
        for (tok in tokensToRelease) capacity.release(tok)
    }

    fun ownsLease(slotId: Int): Boolean {
        val token = synchronized(lock) {
            if (slotId !in held) return false
            activeTokens[slotId]
        } ?: return false
        return capacity.owns(token)
    }

    fun leaseState(slotId: Int): SlotLeaseState {
        val (required, token) = synchronized(lock) {
            val req = slotId in leaseRequired
            val tok = if (slotId in held) activeTokens[slotId] else null
            req to tok
        }
        if (!required) return SlotLeaseState.UNMETERED
        return if (token != null && capacity.owns(token)) SlotLeaseState.HELD else SlotLeaseState.LOST
    }

    fun releaseAll() {
        val allTokens = synchronized(lock) {
            val slots = HashSet<Int>(slotGenerations.keys.size + activeTokens.keys.size)
            slots.addAll(slotGenerations.keys)
            slots.addAll(activeTokens.keys)
            for (slotId in slots) {
                slotGenerations[slotId] = generationCounter.incrementAndGet()
            }
            leaseRequired.clear()
            held.clear()
            val out = LinkedHashSet<ViewerLease>(tokensByKey.size + activeTokens.size)
            out.addAll(tokensByKey.values)
            out.addAll(activeTokens.values)
            tokensByKey.clear()
            activeTokens.clear()
            out.toList()
        }
        for (token in allTokens) {
            capacity.release(token)
        }
    }
}

/**
 * Base class for Swift [PlayerSlotHandle] implementations that acquires provider capacity leases (T05)
 * and resolves portal/dynamic URLs inside Kotlin coroutines before invoking the plain synchronous
 * [openResolvedStream] callback.
 */
abstract class ApplePlayerSlotHandleBase(
    val slotId: Int,
    private val capacityEngine: ApplePlaybackEngineBase? = null,
) : PlayerSlotHandle {
    constructor(slotId: Int) : this(slotId, null)

    protected open val ownerEngine: ApplePlaybackEngineBase?
        get() = capacityEngine

    override fun ownsCapacityLease(): Boolean =
        ownerEngine?.ownsCapacityLease(slotId) ?: false

    override fun capacityLeaseState(): SlotLeaseState =
        ownerEngine?.capacityLeaseState(slotId) ?: SlotLeaseState.UNMETERED

    /** Releases any active network provider capacity lease held by this slot (T05). */
    fun releaseCapacityLease() {
        ownerEngine?.releaseCapacityLease(slotId)
    }

    /** Called when a higher-priority recording preempts this viewer slot's provider connection (T05). */
    protected open fun onCapacityPreempted() {
        stop()
    }

    @Throws(Exception::class)
    final override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        val engine = ownerEngine
        val quota = request.quota
        var openGen: Long? = null
        if (engine != null) {
            if (quota == null) {
                // Local files and saved recordings consume ZERO provider network leases (T05).
                engine.releaseCapacityLease(slotId)
            } else {
                val gen = engine.beginCapacityOpen(slotId)
                openGen = gen
                when (
                    engine.acquireCapacityLeaseForOpen(
                        slotId = slotId,
                        generation = gen,
                        quota = quota,
                        onPreempted = {
                            onCapacityPreempted()
                            engine.stopForCapacityPreemption(slotId)
                        },
                    )
                ) {
                    AppleViewerCapacityLeases.AcquireResult.SUPERSEDED -> return
                    AppleViewerCapacityLeases.AcquireResult.LIMIT_REACHED -> {
                        engine.emitStreamUnavailable(
                            slotId = slotId,
                            errorCode = PlaybackErrorCode.UNAVAILABLE,
                            message = "err_provider_conn_limit",
                        )
                        return
                    }
                    AppleViewerCapacityLeases.AcquireResult.ACQUIRED -> Unit
                }
            }
        }
        try {
            if (request.resolvePortalLink != null || request.resolvePortalLinkSuspend != null) {
                beginResolving(request = request, config = config)
            }
            val resolved = withContext(Dispatchers.IO) { runSuspendCatching { request.materializeAsync() } }.getOrElse {
                if (engine != null && openGen != null) engine.releaseCapacityLeaseIfCurrent(slotId, openGen)
                currentCoroutineContext().ensureActive()
                reportResolveFailure()
                return
            }
            openResolvedStream(resolved = resolved, config = config)
        } catch (t: Throwable) {
            if (engine != null && openGen != null) engine.releaseCapacityLeaseIfCurrent(slotId, openGen)
            throw t
        }
    }

    /**
     * Called before a portal is asked for the address. Ends the old stream, so that its late events are ignored, and
     * marks the slot as opening the new channel, so that a failure is reported for that channel.
     */
    protected abstract fun beginResolving(
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
    )

    /** Reports a slot error, because the portal gave no address. */
    protected abstract fun reportResolveFailure()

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
    private val capacityLeases = AppleViewerCapacityLeases()

    override fun capacityLeaseOwner(slotId: Int): Any = capacityLeases.capacityOwner(slotId)

    fun ownsCapacityLease(slotId: Int): Boolean = capacityLeases.ownsLease(slotId)

    fun capacityLeaseState(slotId: Int): SlotLeaseState = capacityLeases.leaseState(slotId)

    fun releaseCapacityLease(slotId: Int) = capacityLeases.forget(slotId)

    internal fun beginCapacityOpen(slotId: Int): Long = capacityLeases.beginOpen(slotId)

    internal fun acquireCapacityLeaseForOpen(
        slotId: Int,
        generation: Long,
        quota: ProviderQuota,
        onPreempted: () -> Unit,
    ): AppleViewerCapacityLeases.AcquireResult = capacityLeases.acquire(
        slotId = slotId,
        generation = generation,
        quota = quota,
        isAudible = { isSlotAudibleForCapacity(slotId) },
        onPreempted = onPreempted,
    )

    internal fun releaseCapacityLeaseIfCurrent(slotId: Int, generation: Long) =
        capacityLeases.releaseIfCurrent(slotId, generation)

    open fun isSlotAudibleForCapacity(slotId: Int): Boolean =
        slotId == 0 || slotState(slotId)?.isMultiView != true

    open fun stopForCapacityPreemption(slotId: Int) {
        emitStreamUnavailable(
            slotId = slotId,
            errorCode = PlaybackErrorCode.RECORDING_HANDOFF,
            message = "err_recording_handoff",
        )
    }

    fun emitStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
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
        notifyPlaybackActivityChanged()
    }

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
        capacityLeases.releaseAll()
        super.releaseAll()
    }

    internal fun setConnectivityGate(gate: HostConnectivityGate) = connectivityGate.set(gate)

    private fun snapshotListeners(): List<PlaybackEngineListener> = synchronized(listenerLock) {
        listeners.toList()
    }

    fun slotState(slotId: Int): PlayerSlotState? = _slots.value[slotId]

    fun removeSlotState(slotId: Int) {
        capacityLeases.forget(slotId)
        _slots.update { cur -> cur - slotId }
    }

    fun beginOrUpdateSlotOpening(
        slotId: Int,
        config: SlotPlaybackConfig,
        streamUrl: String,
    ) {
        val nextGen = prepGenSeq.incrementAndGet()
        _slots.update { cur ->
            val prev = cur[slotId]
            val sameChannel = prev != null && prev.channelId == config.channelId
            // P13-04: Never carry stale tracks/HDR/seekable flags across channel or title switches.
            val next = (if (sameChannel) prev else PlayerSlotState(slotId = slotId)).copy(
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
                // A recording part switch reuses its channel ID but never its cues.
                cues = emptyList(),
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
            // U06: Clamp isPlaying so ended/error/idle/buffering slots never report active playback.
            val clampedPlaying = playWhenReady && isPlaying && prev.status == SlotPlaybackStatus.READY
            cur + (slotId to prev.copy(playWhenReady = playWhenReady, isPlaying = clampedPlaying))
        }
        snapshotListeners().forEach { it.onPlayWhenReadyChanged(slotId, playWhenReady) }
        notifyPlaybackActivityChanged()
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
        val generation = _slots.value[slotId]?.prepGen ?: return
        reportFirstOutput(slotId, generation, streamUrl)
    }

    fun reportFirstOutput(slotId: Int, generation: Long, streamUrl: String) {
        while (true) {
            val cur = _slots.value
            val prev = cur[slotId] ?: return
            if (prev.prepGen != generation || prev.firstFrameRendered) return
            val next = prev.copy(firstFrameRendered = true, isConnecting = false)
            if (_slots.compareAndSet(cur, cur + (slotId to next))) break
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

    fun notifySeekCompleted(slotId: Int, confirmedPositionMs: Long) {
        snapshotListeners().forEach { it.onSeekCompleted(slotId, confirmedPositionMs) }
    }

    fun notifyStreamEnded(slotId: Int) {
        // U06: Keep playWhenReady untouched (preserving SinglePlaybackRecoveryDelegate.kt:838) while
        // clearing isPlaying via ENDED status and notifying playback activity observers immediately.
        updateSlotPlaybackStatus(
            slotId = slotId,
            status = SlotPlaybackStatus.ENDED,
            isPlaying = false,
            isBuffering = false,
            isConnecting = false,
        )
        notifyPlaybackActivityChanged()
        snapshotListeners().forEach { it.onStreamEnded(slotId) }
    }

    /**
     * Tiles recover in the stall callback. The single player reopens the same address first, as for a lost live window.
     * A slot error ends playback of a downloaded file, whose sound is still playing here.
     */
    fun reportVideoStall(slotId: Int) {
        val slot = slotState(slotId) ?: return
        snapshotListeners().forEach { it.onVideoStall(slotId, slot.channelId) }
        if (!slot.isMultiView && !slot.currentStreamUrl.startsWith("file:", ignoreCase = true)) {
            emitSlotError(slotId, PlaybackErrorCode.UNAVAILABLE, null, null, null, isBehindLiveWindow = true)
        }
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

    fun emitUnsupportedDrm(slotId: Int, message: String) {
        releaseCapacityLease(slotId)
        publishSlotError(slotId, PlaybackErrorCode.UNAVAILABLE, message, null, null,
            false, false, false, false, false, null, true)
    }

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
    /** Keep the entire queue on the Kotlin side until the picker applies parental rules. */
    fun hasEpisodeChoices(state: MainUiState): Boolean = state.singlePlayer.adjacentEpisodes.size > 1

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

    fun withPortalIdentity(
        secrets: SourceSecrets,
        serial: String,
        deviceId: String,
        deviceId2: String,
        signature: String,
    ): SourceSecrets = secrets.copy(
        portalSerial = serial,
        portalDeviceId = deviceId,
        portalDeviceId2 = deviceId2,
        portalSignature = signature,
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

    /** Bounded current + next EPG pair avoiding bridging full 7-day schedules to Swift. */
    fun nowAndNextProgram(state: MainUiState, channelId: String, nowSec: Long): AppleNowNextProgram {
        val progs = state.epgByChannelId[channelId] ?: return AppleNowNextProgram(null, null)
        var current: EpgProgramEntity? = null
        var next: EpgProgramEntity? = null
        for (p in progs) {
            if (current == null && p.startEpochSec <= nowSec && p.endEpochSec > nowSec) {
                current = p
            } else if (p.startEpochSec > nowSec) {
                if (next == null || p.startEpochSec < next.startEpochSec) {
                    next = p
                }
            }
        }
        return AppleNowNextProgram(current = current, next = next)
    }

    /** Batch current + next EPG lookup for a small visible set of channels (Home, Side Guide). */
    fun nowAndNextForChannels(
        state: MainUiState,
        ids: List<String>,
        nowSec: Long,
    ): Map<String, AppleNowNextProgram> {
        if (ids.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, AppleNowNextProgram>(ids.size)
        for (id in ids) {
            if (id !in out) {
                out[id] = nowAndNextProgram(state, id, nowSec)
            }
        }
        return out
    }

    /** Bounded time-grid fallback returning only programmes overlapping [windowStartSec, windowEndSec). */
    fun programsInWindowForChannel(
        state: MainUiState,
        channelId: String,
        windowStartSec: Long,
        windowEndSec: Long,
    ): List<EpgProgramEntity> {
        val progs = state.epgByChannelId[channelId] ?: return emptyList()
        return progs.filter { it.endEpochSec > windowStartSec && it.startEpochSec < windowEndSec }
    }

    /** O(N) Kotlin-side hidden-channel counter avoiding bridging the entire channelPrefs Map to Swift. */
    fun hiddenChannelCount(state: MainUiState): Int =
        state.channelPrefs.values.count { it.hidden }

    /** O(1) per-channel pref lookup avoiding bridging the full channelPrefs Map to Swift. */
    fun channelPref(state: MainUiState, channelId: String): ChannelPrefEntity? =
        state.channelPrefs[channelId]

    /** Resolves the active diagnostics channel ID in Kotlin without bridging 40k visibleChannels. */
    fun resolveDiagnosticsChannelId(
        store: DialbirdStore,
        state: MainUiState,
        selectedId: String,
    ): String {
        if (selectedId.isNotBlank() && store.visibleChannel(selectedId, state) != null) {
            return selectedId
        }
        val activeId = state.singlePlayer.activeChannelId
        if (activeId.isNotBlank() && store.visibleChannel(activeId, state) != null) {
            return activeId
        }
        val lastId = state.lastChannelId
        if (!lastId.isNullOrBlank() && store.visibleChannel(lastId, state) != null) {
            return lastId
        }
        return state.visibleChannels.firstOrNull()?.channelId.orEmpty()
    }

    private fun MainUiState.listed(id: String) = showUnhealthyFeeds || id !in unhealthyChannelIds

    fun homeRecentAndFavoriteChannels(state: MainUiState, recentLimit: Int = 10): AppleHomeChannels =
        homeChannels(state, recentLimit, state.visibleChannels.withIndex().associate { it.value.channelId to it.index })

    internal fun homeChannels(state: MainUiState, recentLimit: Int, positions: Map<String, Int>): AppleHomeChannels {
        if (!state.enabledModules.iptvLive) return AppleHomeChannels(emptyList(), emptyList())
        fun visible(id: String) = positions[id]?.let { state.visibleChannels.getOrNull(it) }
            ?.takeIf { it.channelId == id && state.listed(id) }
        return AppleHomeChannels(
            favorites = state.favoriteOrderIds.mapNotNull(::visible),
            recents = state.recentChannelIds.asSequence().mapNotNull(::visible).take(recentLimit.coerceAtLeast(0)).toList(),
        )
    }

    fun topShelfChannels(state: MainUiState, limit: Int = 8): AppleTopShelfChannels =
        shelfChannels(state, limit, state.visibleChannels.withIndex().associate { it.value.channelId to it.index })

    internal fun shelfChannels(state: MainUiState, limit: Int, positions: Map<String, Int>): AppleTopShelfChannels {
        val cap = limit.coerceAtLeast(1)
        if (!state.enabledModules.iptvLive) return AppleTopShelfChannels(emptyList(), false)
        val favorites = state.favoriteOrderIds.asSequence().filter { state.listed(it) }.mapNotNull { id ->
            positions[id]?.let { state.visibleChannels.getOrNull(it) }?.takeIf { it.channelId == id }
        }.take(cap).toList()
        if (favorites.isNotEmpty()) return AppleTopShelfChannels(favorites, true)
        return AppleTopShelfChannels(
            state.visibleChannels.asSequence().filter { state.listed(it.channelId) }.take(cap).toList(), false,
        )
    }

    /** Resolves a small set of channel IDs from visibleChannels inside Kotlin without bridging the full list. */
    fun visibleChannelsByIds(state: MainUiState, ids: Set<String>): Map<String, ChannelEntity> {
        if (ids.isEmpty()) return emptyMap()
        val found = HashMap<String, ChannelEntity>(ids.size)
        for (ch in state.visibleChannels) {
            if (ch.channelId in ids && state.listed(ch.channelId) && ch.channelId !in found) {
                found[ch.channelId] = ch
                if (found.size == ids.size) break
            }
        }
        return found
    }

    /** Runs the Live Guide directory filter inside Kotlin so Swift never bridges channelPrefs or non-matching rows. */
    fun filteredVisibleChannels(
        state: MainUiState,
        query: String,
        ftsIds: Set<String>?,
    ): List<ChannelEntity> {
        val visible = state.visibleChannels
        val favoritesOnly = state.activeSection == NavSection.FAVORITES || state.tvGuideFavoritesOnly
        val replaysOnly = state.activeSection == NavSection.TV_GUIDE && state.tvGuideReplaysOnly
        val selectedBucket = state.selectedBucket
        val trimmedQuery = query.trim()
        val hasQuery = trimmedQuery.isNotEmpty()
        if (!favoritesOnly && !replaysOnly && selectedBucket == null && !hasQuery &&
            (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty())
        ) {
            return visible
        }
        val favs = if (favoritesOnly) state.favoriteChannelIds else emptySet()
        val prefs = if (selectedBucket != null || hasQuery) state.channelPrefs else emptyMap()
        val result = ArrayList<ChannelEntity>(minOf(visible.size, 512))
        for (ch in visible) {
            if (!state.listed(ch.channelId)) continue
            if (favoritesOnly && ch.channelId !in favs) continue
            if (replaysOnly && !ch.hasCatchup) continue
            val pref = if (selectedBucket != null || hasQuery) prefs[ch.channelId] else null
            if (selectedBucket != null) {
                val effectiveGroup = pref?.customGroup?.trim()?.takeIf { it.isNotEmpty() } ?: ch.bucket
                if (effectiveGroup != selectedBucket) continue
            }
            if (hasQuery) {
                val matched = (ftsIds != null && ch.channelId in ftsIds) ||
                    ch.title.contains(trimmedQuery, ignoreCase = true) ||
                    ch.bucket.contains(trimmedQuery, ignoreCase = true) ||
                    (pref?.customTitle?.contains(trimmedQuery, ignoreCase = true) == true) ||
                    (pref?.customGroup?.contains(trimmedQuery, ignoreCase = true) == true)
                if (!matched) continue
            }
            result.add(ch)
        }
        if (favoritesOnly) {
            val rank = state.favoriteOrderIds.withIndex().associate { it.value to it.index }
            result.sortBy { rank[it.channelId] ?: Int.MAX_VALUE }
        }
        return result
    }

    /** Bounded visible-channel search for Multi-View swap picker and Settings diagnostics picker. */
    fun searchVisibleChannels(
        state: MainUiState,
        query: String,
        limit: Int = 120,
    ): List<ChannelEntity> {
        val cap = limit.coerceAtLeast(1)
        val q = query.trim()
        val out = ArrayList<ChannelEntity>(minOf(cap, state.visibleChannels.size))
        for (ch in state.visibleChannels) {
            if (!state.listed(ch.channelId)) continue
            if (q.isEmpty() ||
                ch.title.contains(q, ignoreCase = true) ||
                ch.bucket.contains(q, ignoreCase = true)
            ) {
                out.add(ch)
                if (out.size >= cap) break
            }
        }
        return out
    }

    /** Bounded all-enabled-channel search for Parental Controls sheet (avoids 40k bridging on sheet appear). */
    fun searchAllEnabledChannels(
        state: MainUiState,
        query: String,
        limit: Int = 60,
    ): List<ChannelEntity> {
        val cap = limit.coerceAtLeast(1)
        val q = query.trim()
        val out = ArrayList<ChannelEntity>(minOf(cap, state.allEnabledChannels.size))
        for (ch in state.allEnabledChannels) {
            if (q.isEmpty() ||
                ch.title.contains(q, ignoreCase = true) ||
                ch.bucket.contains(q, ignoreCase = true)
            ) {
                out.add(ch)
                if (out.size >= cap) break
            }
        }
        return out
    }

    /** Bounded grouping-eligible channel search for Channel Grouping sheet. */
    fun searchGroupingEligibleChannels(
        state: MainUiState,
        query: String,
        limit: Int = 80,
    ): List<ChannelEntity> {
        val cap = limit.coerceAtLeast(1)
        val q = query.trim()
        val grouping = state.channelGrouping
        val eligibleSources = ChannelGrouping.eligibleSources(state.sources)
        val out = ArrayList<ChannelEntity>(minOf(cap, 80))
        for (ch in state.allEnabledChannels) {
            if (!grouping.isManaged(ch.channelId) && !ChannelGrouping.eligible(ch, eligibleSources)) continue
            if (q.isEmpty() ||
                ch.title.contains(q, ignoreCase = true) ||
                ch.bucket.contains(q, ignoreCase = true)
            ) {
                out.add(ch)
                if (out.size >= cap) break
            }
        }
        return out
    }

    /** Bounded channel slice for PlayerSideGuide centered on the active channel so 40k lists never bridge on @MainActor. */
    fun sideGuideChannels(
        state: MainUiState,
        activeChannelId: String,
        query: String = "",
        limit: Int = 250,
    ): List<ChannelEntity> {
        if (query.isNotBlank()) return searchVisibleChannels(state, query.trim(), limit.coerceAtLeast(1))
        val index = if (activeChannelId.isBlank()) -1 else state.visibleChannels.indexOfFirst {
            it.channelId == activeChannelId
        }
        return sideGuideWindow(state, index, limit)
    }

    internal fun sideGuideWindow(state: MainUiState, activeIndex: Int, limit: Int): List<ChannelEntity> {
        val visible = state.visibleChannels
        val cap = limit.coerceAtLeast(1).coerceAtMost(visible.size)
        val active = activeIndex.takeIf { it in visible.indices && state.listed(visible[it].channelId) } ?: 0
        val window = ArrayDeque<ChannelEntity>(cap)
        var left = active - 1
        var right = active
        fun prependTo(size: Int) {
            while (left >= 0 && window.size < size) {
                val channel = visible[left--]
                if (state.listed(channel.channelId)) window.addFirst(channel)
            }
        }
        prependTo(cap / 2)
        while (right < visible.size && window.size < cap) {
            val channel = visible[right++]
            if (state.listed(channel.channelId)) window.addLast(channel)
        }
        prependTo(cap)
        return window
    }

    /** U04: Provider-independent track handoff matcher shared between AVPlayer, VLCKit, and libmpv. */
    fun matchHandoffTrack(
        languageTag: String,
        role: String,
        title: String,
        channelCount: Int,
        isForced: Boolean,
        isSdh: Boolean,
        isExplicitOff: Boolean,
        candidates: List<MediaTrackOption>,
    ): String? = VodTrackMatcher.matchHandoffTrack(
        descriptor = TrackHandoffDescriptor(
            languageTag = languageTag,
            role = role,
            title = title,
            channelCount = channelCount,
            isForced = isForced,
            isSdh = isSdh,
            isExplicitOff = isExplicitOff,
        ),
        candidates = candidates,
    )

    /** Delegates Plex track->stream matching to shared KMP PlexTrackMatcher to avoid Swift duplication. */
    fun matchPlexStream(
        item: PlexMediaItem,
        part: PlexMediaPart,
        track: MediaTrackOption,
        options: List<MediaTrackOption>,
        subtitles: Boolean,
    ): PlexMediaStream? {
        val candidates = part.streams.filter { it.id > 0L && (if (subtitles) it.isSubtitle else it.isAudio) }
        if (candidates.isEmpty()) return null
        val extId = track.externalStreamId
        if (extId != null) {
            candidates.firstOrNull { it.id == extId }?.let { return it }
        }
        return candidates.firstOrNull { stream ->
            PlexTrackMatcher.match(item, stream.id, options, subtitles)?.trackId == track.trackId
        }
    }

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

    fun makeQrMatrix(width: Int, height: Int, bits: BooleanArray): QrMatrix =
        QrMatrix(width = width, height = height, bits = bits)

    fun makeVideoStallDetector() = VideoFrameStallDetector(requireProgressBeforeArming = true, rearmAfterMs = 60_000L)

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
}

/** Bounded current + next EPG programme pair for Apple UI rows. */
data class AppleNowNextProgram(
    val current: EpgProgramEntity?,
    val next: EpgProgramEntity?,
)

/** Bounded favorite + recent channel lists resolved inside Kotlin for Apple Home. */
data class AppleHomeChannels(
    val favorites: List<ChannelEntity>,
    val recents: List<ChannelEntity>,
)

/** Bounded tvOS Top Shelf channels with whether they came from explicit favorites. */
data class AppleTopShelfChannels(
    val channels: List<ChannelEntity>,
    val hasFavorites: Boolean,
)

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
