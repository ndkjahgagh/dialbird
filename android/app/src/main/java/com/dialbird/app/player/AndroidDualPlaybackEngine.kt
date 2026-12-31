package com.dialbird.app.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure routing and Media3 -> LGPL libmpv automatic fallback policy for [AndroidDualPlaybackEngine].
 */
object DualEngineRoutingPolicy {

    enum class EngineTarget(val backendName: String) {
        MEDIA3("Media3"),
        LIBMPV(AndroidMpvPlaybackEngine.BACKEND_NAME),
    }

    /** Optional pre-open stream hints derived from URL, headers, or caller metadata. */
    data class StreamRoutingHints(
        val isH264Hi10p: Boolean = false,
        val isVvc: Boolean = false,
        val dolbyVisionProfile: Int = 0,
        val isVc1Mkv: Boolean = false,
        val isInterlaced1080Broadcast: Boolean = false,
    ) {
        companion object {
            private val INTERLACED_1080I_REGEX =
                Regex("""(?:^|[^a-z0-9])1080i(?:\d+)?(?:[^a-z0-9]|$)""", RegexOption.IGNORE_CASE)
            private val DV_P10_REGEX =
                Regex("""(?:^|[^a-z0-9])(?:dav1\.10|dv[a-z0-9._-]{0,12}p10|profile[._-]?10|dvav110)(?![0-9])""", RegexOption.IGNORE_CASE)
            private val DV_P5_REGEX = Regex("""(?:^|[^a-z0-9])(?:dvhe|dvh1)\.05(?![0-9])""", RegexOption.IGNORE_CASE)
            private val VC1_TOKEN_REGEX =
                Regex("""(?:^|[^a-z0-9])vc-?1(?:[^a-z0-9]|$)""", RegexOption.IGNORE_CASE)

            fun fromRequest(
                request: ResolvedPlaybackRequest,
                config: SlotPlaybackConfig,
            ): StreamRoutingHints {
                val urlLower = request.url.lowercase(Locale.US)
                val headersJoined = MpvStreamSecurity.stripSensitiveAuthHeaders(request.headers).entries
                    .joinToString(" ") { "${it.key}:${it.value}" }
                    .lowercase(Locale.US)
                val combined = "$urlLower $headersJoined"
                val isMkv = ".mkv" in urlLower ||
                    "matroska" in headersJoined ||
                    "webm" in headersJoined
                val isVc1 = "video/wvc1" in combined ||
                    "video/vc1" in combined ||
                    "wvc1" in combined ||
                    VC1_TOKEN_REGEX.containsMatchIn(combined)
                return StreamRoutingHints(
                    isH264Hi10p = "hi10p" in combined ||
                        "high10" in combined ||
                        "avc1.6e" in combined ||
                        "avc3.6e" in combined,
                    isVvc = "video/vvc" in combined ||
                        "vvc1" in combined ||
                        "h266" in combined ||
                        "h.266" in combined ||
                        ".vvc" in urlLower,
                    dolbyVisionProfile = when {
                        DV_P10_REGEX.containsMatchIn(combined) -> 10
                        DV_P5_REGEX.containsMatchIn(combined) -> 5
                        else -> 0
                    },
                    isVc1Mkv = isMkv && isVc1,
                    isInterlaced1080Broadcast = config.isLive && INTERLACED_1080I_REGEX.containsMatchIn(combined),
                )
            }
        }
    }

    private const val MEDIA3_ERROR_CODE_PARSING_CONTAINER_MALFORMED = 3001
    private const val MEDIA3_ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED = 3004

    /** A Jellyfin tuner address gets its sign-in header only after an engine has been chosen. */
    internal fun requiresScopedHeaders(request: ResolvedPlaybackRequest): Boolean {
        val url = request.url.trim()
        if (url.startsWith(StreamUrlResolver.JELLYFIN_LIVE_SCHEME)) return true
        return (url.startsWith("http://", true) || url.startsWith("https://", true)) &&
            MpvStreamSecurity.hasNonSafeRedirectHeaders(request.headers)
    }

    internal fun canAutoRoute(request: ResolvedPlaybackRequest, live: Boolean): Boolean {
        if (requiresScopedHeaders(request)) return false
        if (request.allowPrivateLan) return true
        val url = request.url.trim()
        val http = url.startsWith("http://", true) || url.startsWith("https://", true)
        return !http || (!live && !isLikelyHttpManifestCandidate(request))
    }

    fun selectInitialEngine(
        slotId: Int,
        isMultiView: Boolean,
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        capabilities: DeviceCapabilitySnapshot? = null,
        supportsH264Hi10pHardware: Boolean = false,
        hasMediaTekVc1Quirk: Boolean = false,
        hints: StreamRoutingHints = StreamRoutingHints.fromRequest(request, config),
    ): EngineTarget {
        if (isMultiView || config.isMultiView || slotId > 0) {
            return EngineTarget.MEDIA3
        }
        val drm = request.drmConfig
        if (drm != null && drm.scheme != DrmScheme.NONE) {
            return EngineTarget.MEDIA3
        }
        val effectivePref = if (request.preferredEngine != PlaybackEnginePreference.AUTO) {
            request.preferredEngine
        } else {
            config.engineConfig.playbackEnginePreference
        }
        // FFmpeg cannot confine custom headers to the originating host of nested media.
        if (requiresScopedHeaders(request)) return EngineTarget.MEDIA3
        if (effectivePref == PlaybackEnginePreference.COMPATIBILITY) return EngineTarget.LIBMPV
        if (!canAutoRoute(request, config.isLive)) return EngineTarget.MEDIA3
        if (effectivePref == PlaybackEnginePreference.AUTO &&
            shouldRouteHintsToLibMpv(
                capabilities = capabilities,
                supportsH264Hi10pHardware = supportsH264Hi10pHardware,
                hasMediaTekVc1Quirk = hasMediaTekVc1Quirk,
                hints = hints,
            )
        ) {
            return EngineTarget.LIBMPV
        }
        return EngineTarget.MEDIA3
    }

    internal fun isLikelyHttpManifestCandidate(request: ResolvedPlaybackRequest): Boolean {
        val raw = request.url.trim()
        if (!raw.startsWith("http://", ignoreCase = true) && !raw.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val path = raw.substringBefore('?').substringBefore('#').lowercase(java.util.Locale.US)
        if (path.endsWith(".m3u8") || path.endsWith(".mpd") || path.contains(".ism/")) return true
        val lastSeg = path.substringAfterLast('/')
        return '.' !in lastSeg
    }

    internal fun shouldRouteHintsToLibMpv(
        capabilities: DeviceCapabilitySnapshot?,
        supportsH264Hi10pHardware: Boolean,
        hasMediaTekVc1Quirk: Boolean,
        hints: StreamRoutingHints,
    ): Boolean {
        if (hints.isH264Hi10p && !supportsH264Hi10pHardware) return true
        if (hints.isVvc && capabilities?.supportsVvcHardware == false) return true
        if (hints.dolbyVisionProfile == 10 && capabilities?.supportsDvProfile10 == false &&
            !capabilities.canDecodeDv10BaseLayer()
        ) return true
        // M124: Route DV Profile 5 to libmpv gpu-next on non-DV displays (plain HEVC produces wrong colours).
        if (hints.dolbyVisionProfile == 5 && capabilities?.supportsDolbyVisionDisplay == false) return true
        if (hints.isVc1Mkv && (hasMediaTekVc1Quirk || capabilities?.supportsVc1Hardware == false)) return true
        if (hints.isInterlaced1080Broadcast) return true
        return false
    }

    fun shouldAutoFallbackToLibMpv(
        slotId: Int,
        isMultiView: Boolean,
        request: ResolvedPlaybackRequest?,
        config: SlotPlaybackConfig?,
        event: SlotErrorEvent,
        alreadyAttemptedFallback: Boolean,
    ): Boolean {
        if (alreadyAttemptedFallback) return false
        if (slotId != 0 || isMultiView || config?.isMultiView == true) return false
        if (request == null) return false
        val drm = request.drmConfig
        if (drm != null && drm.scheme != DrmScheme.NONE) return false
        val effectivePref = if (request.preferredEngine != PlaybackEnginePreference.AUTO) {
            request.preferredEngine
        } else {
            config?.engineConfig?.playbackEnginePreference ?: PlaybackEnginePreference.AUTO
        }
        if (effectivePref != PlaybackEnginePreference.AUTO) return false
        if (event.errorCode == PlaybackErrorCode.TRANSPORT_BLOCKED ||
            event.errorCode == PlaybackErrorCode.RECORDING_HANDOFF
        ) {
            return false
        }
        if (event.httpStatusCode != null) return false
        if (!canAutoRoute(request, config?.isLive == true)) return false
        val isContainerOrParserError =
            event.rawErrorCode in MEDIA3_ERROR_CODE_PARSING_CONTAINER_MALFORMED..MEDIA3_ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
        return event.isDecoderFailure ||
            event.isAudioDecoderError ||
            event.isUnrecognizedFormat ||
            event.errorCode == PlaybackErrorCode.CODEC_EXHAUSTED ||
            isContainerOrParserError
    }
}

/**
 * Dual [PlaybackEngine] delegating primarily to [media3] and falling back once to [mpv]
 * (LGPL libmpv 0.41.0 + FFmpeg 9.0.1 + libplacebo + libass) for compatibility streams or
 * non-HTTP Media3 decoder/extractor/container failures.
 *
 * Live Multi-View and `#KODIPROP` DRM streams always remain on Media3.
 */
class AndroidDualPlaybackEngine @JvmOverloads constructor(
    val media3: PlaybackEngine,
    val mpv: PlaybackEngine,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    smbLoopbackResolver: (suspend (ResolvedPlaybackRequest) -> String?)? = null,
    smbLoopbackRevoker: ((String?) -> Unit)? = null,
) : PlaybackEngine {

    private val scope = CoroutineScope(SupervisorJob() + mainImmediate)
    private val stateLock = Any()
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val handles = LinkedHashMap<Int, DualSlotHandle>()
    private val activeSlotEngines = LinkedHashMap<Int, DualEngineRoutingPolicy.EngineTarget>()
    private val lastRequests = LinkedHashMap<Int, ResolvedPlaybackRequest>()
    private val lastConfigs = LinkedHashMap<Int, SlotPlaybackConfig>()
    /** Slots that fell back to libmpv, and whether Media3 could not handle the file itself. */
    private val fallbackAttemptedSlots = HashMap<Int, Boolean>()
    private val fallbackJobs = LinkedHashMap<Int, Job>()
    private val slotOpenGen = AtomicLong(0L)
    private val slotGenerations = LinkedHashMap<Int, Long>()
    // M07: persist desired speed per slot and apply a non-colliding prepGen offset on Media3 -> libmpv
    // fallback so playbackSpeed is preserved and VOD track restoration never collides on prepGen == 1L.
    private val desiredPlaybackSpeeds = LinkedHashMap<Int, Float>()
    private val slotLastPrepGen = LinkedHashMap<Int, Long>()
    private val slotFallbackPrepGenOffset = LinkedHashMap<Int, Long>()

    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    private val _errors = MutableSharedFlow<SlotErrorEvent>(extraBufferCapacity = 16)
    val errors: Flow<SlotErrorEvent> = _errors.asSharedFlow()

    private val media3Listener = ChildEngineListener(DualEngineRoutingPolicy.EngineTarget.MEDIA3)
    private val mpvListener = ChildEngineListener(DualEngineRoutingPolicy.EngineTarget.LIBMPV)

    private var slotsCollectorJob: Job? = null

    init {
        if (smbLoopbackResolver != null || smbLoopbackRevoker != null) {
            when (mpv) {
                is AndroidMpvPlaybackEngine -> mpv.configureSmbLoopback(smbLoopbackResolver, smbLoopbackRevoker)
                is LazyMpvPlaybackEngineProxy -> mpv.configureSmbLoopback(smbLoopbackResolver, smbLoopbackRevoker)
            }
        }
        media3.addListener(media3Listener)
        mpv.addListener(mpvListener)
        slotsCollectorJob = scope.launch {
            launch {
                media3.slots.collectLatest { rebuildUnifiedSlots() }
            }
            launch {
                mpv.slots.collectLatest { rebuildUnifiedSlots() }
            }
        }
    }

    fun detach() {
        slotsCollectorJob?.cancel()
        slotsCollectorJob = null
        val jobsToCancel: List<Job>
        synchronized(stateLock) {
            handles.clear()
            activeSlotEngines.clear()
            lastRequests.clear()
            lastConfigs.clear()
            fallbackAttemptedSlots.clear()
            slotGenerations.clear()
            desiredPlaybackSpeeds.clear()
            slotLastPrepGen.clear()
            slotFallbackPrepGenOffset.clear()
            slotOpenGen.incrementAndGet()
            jobsToCancel = fallbackJobs.values.toList()
            fallbackJobs.clear()
        }
        jobsToCancel.forEach { it.cancel() }
        media3.removeListener(media3Listener)
        mpv.removeListener(mpvListener)
        (media3 as? AndroidMedia3PlaybackEngine)?.detach()
        when (mpv) {
            is AndroidMpvPlaybackEngine -> mpv.detach()
            is LazyMpvPlaybackEngineProxy -> mpv.detachIfInitialized()
        }
        listeners.clear()
        _slots.value = emptyMap()
        scope.cancel()
    }

    private fun engineFor(target: DualEngineRoutingPolicy.EngineTarget): PlaybackEngine =
        if (target == DualEngineRoutingPolicy.EngineTarget.LIBMPV) mpv else media3

    private fun activeTargetFor(slotId: Int): DualEngineRoutingPolicy.EngineTarget = synchronized(stateLock) {
        activeSlotEngines[slotId] ?: DualEngineRoutingPolicy.EngineTarget.MEDIA3
    }

    private fun activeEngineFor(slotId: Int): PlaybackEngine =
        engineFor(activeTargetFor(slotId))

    private fun rebuildUnifiedSlots() {
        val media3Slots = media3.slots.value
        val mpvSlots = mpv.slots.value
        val snapshot = synchronized(stateLock) {
            val allIds = LinkedHashSet<Int>(media3Slots.size + mpvSlots.size + activeSlotEngines.size)
            allIds.addAll(activeSlotEngines.keys)
            allIds.addAll(media3Slots.keys)
            allIds.addAll(mpvSlots.keys)
            val merged = LinkedHashMap<Int, PlayerSlotState>(allIds.size)
            for (id in allIds) {
                val target = activeSlotEngines[id] ?: when {
                    id in mpvSlots && id !in media3Slots -> DualEngineRoutingPolicy.EngineTarget.LIBMPV
                    else -> DualEngineRoutingPolicy.EngineTarget.MEDIA3
                }
                val raw = if (target == DualEngineRoutingPolicy.EngineTarget.LIBMPV) {
                    mpvSlots[id]
                } else {
                    media3Slots[id]
                }
                if (raw != null) {
                    val offset = if (target == DualEngineRoutingPolicy.EngineTarget.LIBMPV) {
                        slotFallbackPrepGenOffset[id] ?: 0L
                    } else {
                        0L
                    }
                    val effectivePrepGen = raw.prepGen + offset
                    slotLastPrepGen[id] = effectivePrepGen
                    merged[id] = if (raw.activeEngineBackend == target.backendName && raw.prepGen == effectivePrepGen) {
                        raw
                    } else {
                        raw.copy(activeEngineBackend = target.backendName, prepGen = effectivePrepGen)
                    }
                } else if (id in activeSlotEngines) {
                    val cfg = lastConfigs[id]
                    val preservedGen = slotLastPrepGen[id] ?: 0L
                    merged[id] = PlayerSlotState(
                        slotId = id,
                        channelId = cfg?.channelId.orEmpty(),
                        isLive = cfg?.isLive ?: true,
                        isMultiView = cfg?.isMultiView ?: false,
                        status = SlotPlaybackStatus.BUFFERING,
                        playWhenReady = cfg?.playWhenReady ?: true,
                        isBuffering = true,
                        prepGen = preservedGen,
                        activeEngineBackend = target.backendName,
                    )
                }
            }
            merged
        }
        _slots.value = snapshot
    }

    override fun addListener(listener: PlaybackEngineListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        listeners.remove(listener)
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle = synchronized(stateLock) {
        handles.getOrPut(slotId) { DualSlotHandle(slotId) }
    }

    override fun hasSlot(slotId: Int): Boolean =
        activeEngineFor(slotId).hasSlot(slotId) || synchronized(stateLock) { fallbackJobs[slotId]?.isActive == true }

    override fun mediaBytesRead(slotId: Int, prepGen: Long): Long? =
        activeEngineFor(slotId).mediaBytesRead(slotId, prepGen)

    override fun hasActivePlayback(): Boolean =
        media3.hasActivePlayback() || mpv.hasActivePlayback()

    override fun supportsSoftwareVideoDecoder(): Boolean =
        media3.supportsSoftwareVideoDecoder() || mpv.supportsSoftwareVideoDecoder()

    override fun supportsSoftwareVideoOrAudioDecoding(): Boolean =
        media3.supportsSoftwareVideoOrAudioDecoding() || mpv.supportsSoftwareVideoOrAudioDecoding()

    override fun supportsJellyfinFfmpegAudio(): Boolean =
        media3.supportsJellyfinFfmpegAudio() || mpv.supportsJellyfinFfmpegAudio()

    override fun recommendedMaxMultiViewSlots(): Int =
        media3.recommendedMaxMultiViewSlots()

    override fun setBackgroundAudioOnly(enabled: Boolean) {
        media3.setBackgroundAudioOnly(enabled)
        mpv.setBackgroundAudioOnly(enabled)
    }

    override fun setFocusedAudioSlot(slotId: Int) {
        media3.setFocusedAudioSlot(slotId)
        mpv.setFocusedAudioSlot(slotId)
    }

    override fun updateCaptionOffsetMs(offsetMs: Long) {
        media3.updateCaptionOffsetMs(offsetMs)
        mpv.updateCaptionOffsetMs(offsetMs)
    }

    override fun updateAudioSyncOffsetMs(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(-1000, 1000)
        synchronized(stateLock) {
            for (slotId in lastConfigs.keys.toList()) {
                lastConfigs[slotId]?.let { cfg ->
                    lastConfigs[slotId] = cfg.copy(
                        engineConfig = cfg.engineConfig.copy(audioSyncOffsetMs = clamped),
                    )
                }
            }
        }
        media3.updateAudioSyncOffsetMs(clamped)
        mpv.updateAudioSyncOffsetMs(clamped)
    }

    override fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        synchronized(stateLock) {
            for (slotId in lastConfigs.keys.toList()) {
                lastConfigs[slotId]?.let { cfg ->
                    lastConfigs[slotId] = cfg.copy(
                        loudnessMode = mode,
                        engineConfig = cfg.engineConfig.copy(broadcastLoudnessMode = mode),
                    )
                }
            }
        }
        media3.updateBroadcastLoudnessMode(mode)
        mpv.updateBroadcastLoudnessMode(mode)
    }

    override fun updatePictureAdjustments(slotId: Int, adjustments: com.dialbird.app.player.PictureAdjustments) {
        mpv.updatePictureAdjustments(slotId, adjustments)
    }

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        synchronized(stateLock) {
            lastConfigs[slotId]?.let { cfg ->
                lastConfigs[slotId] = cfg.copy(
                    aspectMode = aspectMode,
                    loudnessMode = config.broadcastLoudnessMode,
                    engineConfig = config,
                )
            }
        }
        activeEngineFor(slotId).applyLiveSettings(slotId, config, aspectMode)
    }

    override fun releaseSlot(slotId: Int) {
        val jobToCancel: Job?
        synchronized(stateLock) {
            handles.remove(slotId)
            activeSlotEngines.remove(slotId)
            lastRequests.remove(slotId)
            lastConfigs.remove(slotId)
            fallbackAttemptedSlots.remove(slotId)
            slotGenerations[slotId] = slotOpenGen.incrementAndGet()
            jobToCancel = fallbackJobs.remove(slotId)
        }
        jobToCancel?.cancel()
        if (media3.hasSlot(slotId)) media3.releaseSlot(slotId)
        if (mpv.hasSlot(slotId)) mpv.releaseSlot(slotId)
        rebuildUnifiedSlots()
    }

    override fun releaseAll() {
        val jobs: List<Job>
        synchronized(stateLock) {
            handles.clear()
            activeSlotEngines.clear()
            lastRequests.clear()
            lastConfigs.clear()
            fallbackAttemptedSlots.clear()
            slotGenerations.clear()
            desiredPlaybackSpeeds.clear()
            slotLastPrepGen.clear()
            slotFallbackPrepGenOffset.clear()
            slotOpenGen.incrementAndGet()
            jobs = fallbackJobs.values.toList()
            fallbackJobs.clear()
        }
        jobs.forEach { it.cancel() }
        media3.releaseAll()
        mpv.releaseAll()
        _slots.value = emptyMap()
    }

    private fun maybeTriggerFallbackToMpv(slotId: Int, event: SlotErrorEvent): Boolean {
        val (request, config, expectedGen, resumePos) = synchronized(stateLock) {
            if (activeSlotEngines[slotId] != DualEngineRoutingPolicy.EngineTarget.MEDIA3) {
                return false
            }
            val req = lastRequests[slotId]
            val cfg = lastConfigs[slotId]
            val alreadyAttempted = slotId in fallbackAttemptedSlots
            val allowed = DualEngineRoutingPolicy.shouldAutoFallbackToLibMpv(
                slotId = slotId,
                isMultiView = cfg?.isMultiView == true,
                request = req,
                config = cfg,
                event = event,
                alreadyAttemptedFallback = alreadyAttempted,
            )
            if (!allowed || req == null || cfg == null) {
                return false
            }
            fallbackAttemptedSlots[slotId] = !event.isCodecResourceExhausted && event.errorCode != PlaybackErrorCode.CODEC_EXHAUSTED
            val priorPrepGen = maxOf(slotLastPrepGen[slotId] ?: 0L, media3.slots.value[slotId]?.prepGen ?: 0L)
            slotFallbackPrepGenOffset[slotId] = priorPrepGen + 1L
            activeSlotEngines[slotId] = DualEngineRoutingPolicy.EngineTarget.LIBMPV
            val pos = if (!cfg.isLive && media3.hasSlot(slotId)) {
                media3.acquireSlot(slotId).confirmedPositionMs()?.takeIf { it > 0L }
            } else {
                null
            }
            val gen = slotGenerations[slotId] ?: 0L
            FallbackContext(req, cfg, gen, pos)
        }

        if (media3.hasSlot(slotId)) {
            media3.releaseSlot(slotId)
        }
        rebuildUnifiedSlots()

        var jobRef: Job? = null
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val stillCurrent = synchronized(stateLock) {
                    activeSlotEngines[slotId] == DualEngineRoutingPolicy.EngineTarget.LIBMPV &&
                        (slotGenerations[slotId] ?: 0L) == expectedGen
                }
                if (!stillCurrent) return@launch
                val fallbackConfig = if (resumePos != null && !config.isLive) {
                    config.copy(startPositionMs = resumePos)
                } else {
                    config
                }
                val fallbackHandle = mpv.acquireSlot(slotId)
                fallbackHandle.open(request, fallbackConfig)
                val savedSpeed = synchronized(stateLock) { desiredPlaybackSpeeds[slotId] }
                if (savedSpeed != null && savedSpeed != 1f) {
                    fallbackHandle.setPlaybackSpeed(savedSpeed)
                }
                rebuildUnifiedSlots()
            } finally {
                synchronized(stateLock) {
                    if (fallbackJobs[slotId] === jobRef) {
                        fallbackJobs.remove(slotId)
                    }
                }
            }
        }
        jobRef = job
        var shouldStart = false
        synchronized(stateLock) {
            if ((slotGenerations[slotId] ?: 0L) == expectedGen &&
                activeSlotEngines[slotId] == DualEngineRoutingPolicy.EngineTarget.LIBMPV
            ) {
                fallbackJobs.remove(slotId)?.cancel()
                fallbackJobs[slotId] = job
                shouldStart = true
            }
        }
        if (shouldStart) {
            job.start()
        } else {
            job.cancel()
        }
        return true
    }

    private data class FallbackContext(
        val request: ResolvedPlaybackRequest,
        val config: SlotPlaybackConfig,
        val expectedGen: Long,
        val resumePos: Long?,
    )

    private inner class ChildEngineListener(
        private val sourceTarget: DualEngineRoutingPolicy.EngineTarget,
    ) : PlaybackEngineListener {

        private fun isOwnerForSlot(slotId: Int): Boolean = synchronized(stateLock) {
            activeSlotEngines[slotId] == sourceTarget
        }

        // AndroidMedia3TilePlayback allocates directly in the pool, bypassing DualSlotHandle.open.
        // Accept only an existing Media3 tile when there is no explicit owner for this slot.
        private fun ownsOutput(slotId: Int): Boolean = synchronized(stateLock) {
            val owner = activeSlotEngines[slotId]
            owner == sourceTarget || (owner == null && sourceTarget == DualEngineRoutingPolicy.EngineTarget.MEDIA3 &&
                media3.slots.value[slotId]?.isMultiView == true)
        }

        override fun onPoolChanged() {
            rebuildUnifiedSlots()
            listeners.forEach { it.onPoolChanged() }
        }

        override fun onPlaybackActivityChanged() {
            listeners.forEach { it.onPlaybackActivityChanged() }
        }

        override fun onVideoFormatChanged(
            slotId: Int,
            width: Int,
            height: Int,
            fps: Int,
            fpsFloat: Float,
            displayAspectRatio: Float,
            hdrFormat: String,
        ) {
            if (!isOwnerForSlot(slotId)) return
            listeners.forEach {
                it.onVideoFormatChanged(slotId, width, height, fps, fpsFloat, displayAspectRatio, hdrFormat)
            }
        }

        override fun onFirstVideoFrame(slotId: Int, streamUrl: String) {
            if (!ownsOutput(slotId)) return
            rebuildUnifiedSlots()
            listeners.forEach { it.onFirstVideoFrame(slotId, streamUrl) }
        }

        override fun onVideoStall(slotId: Int, channelId: String) {
            if (!ownsOutput(slotId)) return
            rebuildUnifiedSlots()
            listeners.forEach { it.onVideoStall(slotId, channelId) }
        }

        override fun onPlayWhenReadyChanged(slotId: Int, playWhenReady: Boolean) {
            if (!isOwnerForSlot(slotId)) return
            rebuildUnifiedSlots()
            listeners.forEach { it.onPlayWhenReadyChanged(slotId, playWhenReady) }
        }

        override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
            if (!ownsOutput(slotId)) return
            rebuildUnifiedSlots()
            listeners.forEach { it.onPlaybackStatusChanged(slotId, status) }
        }

        override fun onTracksChanged(slotId: Int) {
            if (!isOwnerForSlot(slotId)) return
            listeners.forEach { it.onTracksChanged(slotId) }
        }

        override fun onCuesChanged(slotId: Int, cues: List<TextCue>) {
            if (!isOwnerForSlot(slotId)) return
            listeners.forEach { it.onCuesChanged(slotId, cues) }
        }

        override fun onSeekableChanged(slotId: Int, isSeekable: Boolean) {
            if (!isOwnerForSlot(slotId)) return
            listeners.forEach { it.onSeekableChanged(slotId, isSeekable) }
        }

        override fun onSeekCompleted(slotId: Int, confirmedPositionMs: Long) {
            if (!ownsOutput(slotId)) return
            listeners.forEach { it.onSeekCompleted(slotId, confirmedPositionMs) }
        }

        override fun onExternalPlaybackCommand(slotId: Int, wantPlay: Boolean) {
            if (!isOwnerForSlot(slotId)) return
            listeners.forEach { it.onExternalPlaybackCommand(slotId, wantPlay) }
        }

        override fun onExternalStopCommand(slotId: Int) {
            if (!isOwnerForSlot(slotId)) return
            listeners.forEach { it.onExternalStopCommand(slotId) }
        }

        override fun onStreamEnded(slotId: Int) {
            if (!ownsOutput(slotId)) return
            rebuildUnifiedSlots()
            listeners.forEach { it.onStreamEnded(slotId) }
        }

        override fun onStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
            if (!ownsOutput(slotId)) return
            listeners.forEach { it.onStreamUnavailable(slotId, errorCode, message) }
        }

        override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
            if (!ownsOutput(slotId)) return
            // The store validates the current generation synchronously in its error listener.
            rebuildUnifiedSlots()
            if (sourceTarget == DualEngineRoutingPolicy.EngineTarget.MEDIA3 &&
                maybeTriggerFallbackToMpv(slotId, event)
            ) {
                return
            }
            val reported = if (sourceTarget == DualEngineRoutingPolicy.EngineTarget.LIBMPV && failedInBothPlayers(slotId, event)) {
                event.copy(isUnplayableInEveryPlayer = true)
            } else {
                event
            }
            _errors.tryEmit(reported)
            listeners.forEach { it.onSlotError(slotId, reported) }
        }

        /** Failures that have a cause outside the file, or that follow a first picture, do not count. */
        private fun failedInBothPlayers(slotId: Int, event: SlotErrorEvent): Boolean =
            event.errorCode == PlaybackErrorCode.UNAVAILABLE && event.httpStatusCode == null &&
                event.transportErrorMessage == null && !event.isTransientTransportError && !event.emptyHttpResponse &&
                !event.isDrmUnsupported && !event.isEngineUnavailable &&
                mpv.slots.value[slotId]?.firstFrameRendered != true &&
                synchronized(stateLock) { fallbackAttemptedSlots[slotId] == true && lastConfigs[slotId]?.isLive == false }
    }

    private inner class DualSlotHandle(
        private val slotId: Int,
    ) : PlayerSlotHandle {

        private fun child(): PlayerSlotHandle = activeEngineFor(slotId).acquireSlot(slotId)

        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
            val media3Engine = media3 as? AndroidMedia3PlaybackEngine
            val target = DualEngineRoutingPolicy.selectInitialEngine(
                slotId = slotId,
                isMultiView = config.isMultiView,
                request = request,
                config = config,
                capabilities = media3Engine?.deviceCapabilitySnapshotOrNull(),
                supportsH264Hi10pHardware = media3Engine?.supportsH264Hi10pHardware() == true,
                hasMediaTekVc1Quirk = media3Engine?.hasMediaTekVc1Quirk() == true,
            )
            val prevJob: Job?
            val openGen: Long
            synchronized(stateLock) {
                openGen = slotOpenGen.incrementAndGet()
                slotGenerations[slotId] = openGen
                prevJob = fallbackJobs.remove(slotId)
                fallbackAttemptedSlots.remove(slotId)
                desiredPlaybackSpeeds[slotId] = 1f
                slotFallbackPrepGenOffset.remove(slotId)
                lastRequests[slotId] = request
                lastConfigs[slotId] = config
                activeSlotEngines[slotId] = target
            }
            prevJob?.cancel()
            rebuildUnifiedSlots()

            if ((synchronized(stateLock) { slotGenerations[slotId] ?: 0L }) != openGen) return

            if (target == DualEngineRoutingPolicy.EngineTarget.LIBMPV) {
                val mpvHandle = mpv.acquireSlot(slotId)
                if (media3.hasSlot(slotId)) media3.releaseSlot(slotId)
                mpvHandle.open(request, config)
            } else {
                val media3Handle = media3.acquireSlot(slotId)
                if (mpv.hasSlot(slotId)) mpv.releaseSlot(slotId)
                media3Handle.open(request, config)
            }
            val (stillCurrent, slotCleared) = synchronized(stateLock) {
                val curGen = (slotGenerations[slotId] ?: 0L) == openGen
                curGen to (slotId !in activeSlotEngines)
            }
            if (!stillCurrent && slotCleared) {
                if (target == DualEngineRoutingPolicy.EngineTarget.LIBMPV) {
                    if (mpv.hasSlot(slotId)) mpv.releaseSlot(slotId)
                } else {
                    if (media3.hasSlot(slotId)) media3.releaseSlot(slotId)
                }
            } else if (stillCurrent) {
                rebuildUnifiedSlots()
            }
        }

        private fun updateConfig(transform: (SlotPlaybackConfig) -> SlotPlaybackConfig) {
            synchronized(stateLock) { lastConfigs[slotId]?.let { lastConfigs[slotId] = transform(it) } }
        }

        override fun play() {
            updateConfig { it.copy(playWhenReady = true) }
            child().play()
        }

        override fun pause() {
            updateConfig { it.copy(playWhenReady = false) }
            child().pause()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            updateConfig { it.copy(playWhenReady = playWhenReady) }
            child().setPlayWhenReady(playWhenReady)
        }
        override fun seekTo(positionMs: Long) = child().seekTo(positionMs)
        override fun stop() = child().stop()
        override fun stop(clearItems: Boolean) = child().stop(clearItems)
        override fun setVolume(volume: Float) = child().setVolume(volume)
        override fun setPlaybackSpeed(speed: Float) {
            synchronized(stateLock) { desiredPlaybackSpeeds[slotId] = speed }
            child().setPlaybackSpeed(speed)
        }
        override fun setAudioDelayMs(delayMs: Long) {
            val offset = delayMs.coerceIn(-1000L, 1000L).toInt()
            updateConfig { it.copy(engineConfig = it.engineConfig.copy(audioSyncOffsetMs = offset)) }
            child().setAudioDelayMs(offset.toLong())
        }
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) {
            updateConfig { it.copy(loudnessMode = mode, engineConfig = it.engineConfig.copy(broadcastLoudnessMode = mode)) }
            child().setLoudnessMode(mode)
        }

        override fun setAudioGainPercent(percent: Int) {
            val clamped = PlaybackConstants.clampAudioGainPercent(percent)
            synchronized(stateLock) {
                lastConfigs[slotId]?.let { cfg ->
                    lastConfigs[slotId] = cfg.copy(
                        engineConfig = cfg.engineConfig.copy(audioGainPercent = clamped),
                    )
                }
            }
            child().setAudioGainPercent(clamped)
            rebuildUnifiedSlots()
        }

        override fun selectTrack(type: TrackType, trackId: String?) = child().selectTrack(type, trackId)

        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) {
            synchronized(stateLock) {
                lastConfigs[slotId]?.let { cfg ->
                    lastConfigs[slotId] = cfg.copy(videoDecoderOverride = mode)
                }
            }
            child().setVideoDecoderOverride(mode)
        }

        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = child().snapshotDiagnostics()
        override fun currentPositionMs(): Long? = child().currentPositionMs()
        override fun confirmedPositionMs(): Long? = child().confirmedPositionMs()
        override fun pendingSeekPositionMs(): Long? = child().pendingSeekPositionMs()
        override fun seekableRangeMs(): SeekableRangeMs? = child().seekableRangeMs()
        override fun durationMs(): Long? = child().durationMs()
        override fun bufferedPositionMs(): Long = child().bufferedPositionMs()
        override fun currentLiveOffsetMs(): Long? = child().currentLiveOffsetMs()
        override fun liveBehindOffsetMs(): Long = child().liveBehindOffsetMs()
        override fun jumpToLiveEdge(): Boolean = child().jumpToLiveEdge()
        override fun resetRetryFlags() = child().resetRetryFlags()
        override fun markFormatFlipAttempted() = child().markFormatFlipAttempted()
        override fun markAudioExtensionRetryAttempted() = child().markAudioExtensionRetryAttempted()
        override fun markCodecRetryAttempted() = child().markCodecRetryAttempted()
        override fun markJellyfinTranscodeFallbackAttempted() = child().markJellyfinTranscodeFallbackAttempted()
        override fun ownsCapacityLease(): Boolean = child().ownsCapacityLease()
        override fun capacityLeaseState(): SlotLeaseState = child().capacityLeaseState()
        override fun tuneTimingBreakdown(): TuneTimingBreakdown? = child().tuneTimingBreakdown()
    }
}

/**
 * Defers constructing [AndroidMpvPlaybackEngine] (and its CA-bundle warmup coroutine)
 * until a slot actually routes or falls back to libmpv. Safe for lifecycle teardown:
 * [detachIfInitialized] never instantiates the underlying engine if it was never used.
 */
internal class LazyMpvPlaybackEngineProxy(
    private val factory: () -> AndroidMpvPlaybackEngine,
    private val mainImmediate: CoroutineDispatcher? = null,
) : PlaybackEngine {
    private val initLock = Any()
    private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
    private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
    override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

    @Volatile
    private var initialized: AndroidMpvPlaybackEngine? = null

    @Volatile
    private var detached: Boolean = false

    private var proxyScope: CoroutineScope? = null
    private var slotsJob: Job? = null
    private var smbLoopbackResolver: (suspend (ResolvedPlaybackRequest) -> String?)? = null
    private var smbLoopbackRevoker: ((String?) -> Unit)? = null
    private var pendingBackgroundAudioOnly: Boolean? = null
    private var pendingFocusedAudioSlot: Int? = null
    private var pendingCaptionOffsetMs: Long? = null
    private var pendingAudioSyncOffsetMs: Int? = null
    private var pendingLoudnessMode: BroadcastLoudnessMode? = null
    private var pendingPicture: Pair<Int, PictureAdjustments>? = null

    override fun updatePictureAdjustments(slotId: Int, adjustments: PictureAdjustments) {
        val current = synchronized(initLock) {
            pendingPicture = slotId to adjustments
            initialized
        }
        current?.updatePictureAdjustments(slotId, adjustments)
    }

    internal val isInitialized: Boolean
        get() = initialized != null

    fun configureSmbLoopback(
        resolver: (suspend (ResolvedPlaybackRequest) -> String?)?,
        revoker: ((String?) -> Unit)?,
    ) {
        val current = synchronized(initLock) {
            if (resolver != null) smbLoopbackResolver = resolver
            if (revoker != null) smbLoopbackRevoker = revoker
            initialized
        }
        current?.configureSmbLoopback(resolver, revoker)
    }

    private fun getOrCreate(): AndroidMpvPlaybackEngine {
        initialized?.let { return it }
        return synchronized(initLock) {
            initialized?.let { return@synchronized it }
            val created = factory()
            if (smbLoopbackResolver != null || smbLoopbackRevoker != null) {
                created.configureSmbLoopback(smbLoopbackResolver, smbLoopbackRevoker)
            }
            pendingBackgroundAudioOnly?.let(created::setBackgroundAudioOnly)
            pendingFocusedAudioSlot?.let(created::setFocusedAudioSlot)
            pendingCaptionOffsetMs?.let(created::updateCaptionOffsetMs)
            pendingAudioSyncOffsetMs?.let(created::updateAudioSyncOffsetMs)
            pendingLoudnessMode?.let(created::updateBroadcastLoudnessMode)
            pendingPicture?.let { (slot, adjustment) -> created.updatePictureAdjustments(slot, adjustment) }
            if (!detached) {
                listeners.forEach(created::addListener)
                val collectorScope = CoroutineScope(SupervisorJob() + (mainImmediate ?: Dispatchers.Main.immediate))
                proxyScope = collectorScope
                slotsJob = collectorScope.launch {
                    created.slots.collectLatest { _slots.value = it }
                }
            }
            initialized = created
            created
        }
    }

    fun detachIfInitialized() {
        val toDetach: AndroidMpvPlaybackEngine?
        val jobToCancel: Job?
        val scopeToCancel: CoroutineScope?
        val listenersSnapshot: List<PlaybackEngineListener>
        synchronized(initLock) {
            detached = true
            toDetach = initialized
            jobToCancel = slotsJob
            slotsJob = null
            scopeToCancel = proxyScope
            proxyScope = null
            listenersSnapshot = listeners.toList()
            listeners.clear()
        }
        jobToCancel?.cancel()
        scopeToCancel?.cancel()
        if (toDetach != null) {
            listenersSnapshot.forEach(toDetach::removeListener)
            toDetach.detach()
        }
        _slots.value = emptyMap()
    }

    override fun addListener(listener: PlaybackEngineListener) {
        val current = synchronized(initLock) {
            if (detached) return
            listeners.addIfAbsent(listener)
            initialized
        }
        current?.addListener(listener)
    }

    override fun removeListener(listener: PlaybackEngineListener) {
        val current = synchronized(initLock) {
            listeners.remove(listener)
            initialized
        }
        current?.removeListener(listener)
    }

    override fun acquireSlot(slotId: Int): PlayerSlotHandle = getOrCreate().acquireSlot(slotId)

    override fun hasSlot(slotId: Int): Boolean = initialized?.hasSlot(slotId) ?: false

    override fun mediaBytesRead(slotId: Int, prepGen: Long): Long? =
        initialized?.mediaBytesRead(slotId, prepGen)

    override fun hasActivePlayback(): Boolean = initialized?.hasActivePlayback() ?: false

    // Matches AndroidMpvPlaybackEngine capabilities without constructing libmpv eagerly.
    override fun supportsSoftwareVideoDecoder(): Boolean = true

    override fun supportsSoftwareVideoOrAudioDecoding(): Boolean = true

    override fun supportsJellyfinFfmpegAudio(): Boolean = true

    override fun recommendedMaxMultiViewSlots(): Int = 1

    override fun setBackgroundAudioOnly(enabled: Boolean) {
        val current = synchronized(initLock) {
            pendingBackgroundAudioOnly = enabled
            initialized
        }
        current?.setBackgroundAudioOnly(enabled)
    }

    override fun setFocusedAudioSlot(slotId: Int) {
        val current = synchronized(initLock) {
            pendingFocusedAudioSlot = slotId
            initialized
        }
        current?.setFocusedAudioSlot(slotId)
    }

    override fun updateCaptionOffsetMs(offsetMs: Long) {
        val current = synchronized(initLock) {
            pendingCaptionOffsetMs = offsetMs
            initialized
        }
        current?.updateCaptionOffsetMs(offsetMs)
    }

    override fun updateAudioSyncOffsetMs(offsetMs: Int) {
        val current = synchronized(initLock) {
            pendingAudioSyncOffsetMs = offsetMs
            initialized
        }
        current?.updateAudioSyncOffsetMs(offsetMs)
    }

    override fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        val current = synchronized(initLock) {
            pendingLoudnessMode = mode
            initialized
        }
        current?.updateBroadcastLoudnessMode(mode)
    }

    override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        initialized?.applyLiveSettings(slotId, config, aspectMode)
    }

    override fun releaseSlot(slotId: Int) {
        initialized?.releaseSlot(slotId)
    }

    override fun releaseAll() {
        initialized?.releaseAll()
    }
}
