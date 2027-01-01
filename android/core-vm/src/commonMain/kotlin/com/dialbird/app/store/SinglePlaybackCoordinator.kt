package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.StreamVariantOption
import com.dialbird.app.supportsLiveChannelPreview
import com.dialbird.app.player.AfrMode
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.player.ChannelQualityPeerPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.player.UpNextPlaybackPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.PlexTrackMatcher
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.forSource
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.player.SubtitleApplyDecision
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.VodTrackScope
import com.dialbird.app.player.BackgroundAudioPolicy
import com.dialbird.app.player.ConversionEvidence
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.PlaybackRouteTier
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotLeaseState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.vm.LiveHistoryGate
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProviderReliability
import com.dialbird.app.vm.RecordingHandoff
import com.dialbird.app.vm.StreamOutcome
import com.dialbird.app.vm.SustainedPlay
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.aspectLabel
import com.dialbird.app.data.config.runSuspendCatching
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * Unified single-player playback lifecycle coordinator owning Live, Catch-Up, Replay, Manual
 * Archive, Guide Preview, Zapping, Transport, Failover, Error Recovery, Watch Progress, Up-Next,
 * Record-and-Watch, and Media Segment Skip, plus delegating on-demand pipelines to
 * [SinglePlaybackMediaPipelines].
 *
 * Incorporates:
 * - `P1-13`: Clean non-Plex non-live EOF completion & Up-Next countdown (gates `PlexEndDecision.classify` strictly to Plex).
 * - `P1-14`: `retryCurrentStream` preserves `videoDecoderOverride`, `preferExtAudio`, and `resumePlayback` on Jellyfin & Plex.
 * - `P1-15`: Unified `dispatchSlot0Open` always uses `store.currentEngineConfig(channelId)`.
 * - `P1-16`: Multi-part Plex `playerTitlePosition` + `seekToSinglePlayer` in `skipActiveMediaSegment` & `evaluateJellyfinAutoSkipAtPosition`.
 * - `P1-20`: Preserves manual archive fields on cold-cache Catch-Up hydration; hydrates blank `streamRef` in
 *   `playManualCatchup`; increments `singlePlayerTargetSeq++` & clears `pendingZapChannelId` in `closeSinglePlayer`;
 *   cancels recovery/stall/sustained jobs & refreshes peer EPG/variants in `tryNextBackupFeed` & `attemptLivePeerFailover`;
 *   tracks all ad-hoc & keyed coroutines in `store.jobs`.
 * - `P2-04`: O(1) `isChannelOrSourceCatchupCapable` via `MainUiState.catchupCapableSourceIds`.
 * - `P3-04`: Unified `beginLocalTargetTransition(...)` and `dispatchSlot0Open(...)` launch pipeline.
 * - `APP-P2-7`: `recordExternalWatchProgress(...)` for Android external player progress recording.
 */
internal class SinglePlaybackCoordinator(
    private val store: DialbirdStore,
) {
    val mediaPipelines = SinglePlaybackMediaPipelines(store, this)
    val progress = SinglePlaybackProgressDelegate(store, this)
    val recovery = SinglePlaybackRecoveryDelegate(store, this)
    val upNext = SinglePlaybackUpNextDelegate(store, this)

    @Volatile
    var singlePlayerTargetSeq: Long = 0L
    private val openSlot0Gen = VmAtomicLong(0L)

    @Volatile
    var activePlaybackOwnerProfileId: String? = null

    @Volatile
    var activeCastOwnerProfileId: String? = null

    @Volatile
    var activeOfflineDownload: VodDownloadEntity? = null

    // P01: Tracks confirmed alternate offline Plex download identity so subsequent progress writes
    // also persist cleanly to that alternate download's offline_vod progress slot.
    @Volatile
    var activePlexOfflineDownloadId: String? = null

    @Volatile
    var activePlexOfflineDownloadProfileId: String? = null

    var promotedMultiViewSnapshot: MultiViewController.PromotedMultiViewSnapshot?
        get() = store.multiView.promotedMultiViewSnapshot
        set(value) { store.multiView.promotedMultiViewSnapshot = value }
    var activePlexSessionId: String? = null
    var plexEndRetryUsed: Boolean = false
    var interruptedPosition: Pair<Long, Long>? = null
    var handledVodEnd: Pair<Long, Long>? = null

    /** The non-live item in slot 0 played to its end and its watch progress was cleared. */
    internal var nonLiveFinished: Boolean = false

    /** Title position chosen after the end, for engines that unload the file at EOF and cannot seek in it. */
    internal var soughtAfterEndMs: Long? = null

    /** Slot 0 still holds what played before the current target, so its position is not the target's. */
    internal var slot0AwaitingOpen: Boolean = false
    // M32/M46: Remember intended / last-good non-live title position per target seq across error stops & retries.
    @Volatile internal var rememberedNonLivePosition: Pair<Long, Long>? = null
    // P06: Last backend-confirmed slot-0 local position per target seq (never an unconfirmed pendingSeekPositionMs).
    @Volatile internal var lastConfirmedPositionMs: Pair<Long, Long>? = null
    private var sustainedPlay: SustainedPlay? = null
    internal var sustainedPlayResetMs = 8_000L
    internal var stallLimitMs = 14_000L

    /** The channel that has shown a picture or played as radio since it was tuned. */
    private var playedChannelId: String? = null

    /** A stalled live channel is reconnected once without asking. Sustained play allows it again. */
    private var stallReconnectUsed = false

    /** The viewer rewound or paused live since it was last opened or moved to the live edge. */
    private var leftLiveEdge = false
    // M157: Bounded background live audio reload counter (reset on sustained play / foreground / target change).
    @Volatile internal var backgroundLiveAudioReloadCount: Int = 0
    // M186: Connectivity gate state while slot 0 waits for device network to return without poisoning feed health.
    @Volatile internal var waitingForConnectivitySlot0: Boolean = false
    @Volatile internal var offlinePlayIntent = true

    private fun changeOfflineIntent(play: Boolean): Boolean {
        if (!waitingForConnectivitySlot0) return false
        offlinePlayIntent = play
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(isPaused = !play)) }
        return true
    }
    @Volatile internal var waitingForConnectivityDnsIndex: Int = 0

    internal fun currentSelectionRevision(): Long = singlePlayerTargetSeq

    internal fun recordConfirmedSlot0Position(localPosMs: Long) {
        if (localPosMs >= 0L && localPosMs != PlaybackConstants.TIME_UNSET) {
            lastConfirmedPositionMs = singlePlayerTargetSeq to localPosMs
            if (localPosMs > 0L) {
                recordNonLivePosition(playerTitlePosition(localPosMs))
            }
        }
    }

    internal fun lastConfirmedNonLivePositionMs(): Long? =
        lastConfirmedPositionMs?.takeIf { it.first == singlePlayerTargetSeq }?.second?.takeIf { it >= 0L }

    /**
     * P06: Returns the backend-confirmed slot-0 position for persistence and remote timeline reporting,
     * falling back ONLY to [lastConfirmedNonLivePositionMs] — never an unconfirmed [PlayerSlotHandle.pendingSeekPositionMs].
     */
    internal fun confirmedSlot0PositionMs(): Long? {
        val liveConfirmed = if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().confirmedPositionMs()?.takeIf { it >= 0L }
        } else {
            null
        }
        if (liveConfirmed != null) {
            lastConfirmedPositionMs = singlePlayerTargetSeq to liveConfirmed
            return liveConfirmed
        }
        return lastConfirmedNonLivePositionMs()
    }

    internal fun publishRouteSummary(summary: PlaybackRouteSummary) {
        store.uxPersonalization.updateRouteSummary(summary)
    }

    internal fun updateRouteSummary(transform: (PlaybackRouteSummary) -> PlaybackRouteSummary) {
        val expectedSeq = singlePlayerTargetSeq
        store.uxPersonalization.updateRouteSummary { current ->
            if (current.selectionRevision != expectedSeq) null else transform(current)
        }
    }

    internal fun updateRouteSummarySeekState(pendingSeekMs: Long?, confirmedPosMs: Long? = null) {
        updateRouteSummary { cur ->
            cur.copy(
                pendingSeekPositionMs = pendingSeekMs,
                confirmedPositionMs = confirmedPosMs ?: cur.confirmedPositionMs,
            )
        }
    }

    /**
     * T04 + TuneTiming: Synchronizes backend-reported live seekable range, confirmed clock,
     * pending seek position, and tune timing breakdown from slot 0 into [ActivePlaybackState]
     * and [PlaybackRouteSummary], skipping state churn when unchanged.
     */
    internal fun syncSlot0ClockAndRangeToState() {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || isSlot0CallbackStale() || !store.playbackEngine.hasSlot(0)) return
        val slot0 = store.slot0HandleInternal()
        val seekableRange = if (sp.isLiveStream) {
            slot0.seekableRangeMs()?.takeIf { it.startMs >= 0L && it.endMs >= it.startMs }
        } else {
            null
        }
        val confirmedPos = slot0.confirmedPositionMs()?.takeIf { it >= 0L }
        if (confirmedPos != null) {
            lastConfirmedPositionMs = singlePlayerTargetSeq to confirmedPos
        }
        val pendingSeek = slot0.pendingSeekPositionMs()?.takeIf { it >= 0L }
        val timing = slot0.tuneTimingBreakdown()
        if (sp.liveSeekableRangeMs != seekableRange ||
            sp.confirmedPositionMs != confirmedPos ||
            sp.pendingSeekPositionMs != pendingSeek ||
            sp.tuneTiming != timing
        ) {
            store.uiStateHolder.update { cur ->
                val curSp = cur.singlePlayer
                if (!curSp.isSinglePlayerOpen ||
                    (curSp.liveSeekableRangeMs == seekableRange &&
                        curSp.confirmedPositionMs == confirmedPos &&
                        curSp.pendingSeekPositionMs == pendingSeek &&
                        curSp.tuneTiming == timing)
                ) {
                    cur
                } else {
                    cur.copy(
                        singlePlayer = curSp.copy(
                            liveSeekableRangeMs = seekableRange,
                            confirmedPositionMs = confirmedPos,
                            pendingSeekPositionMs = pendingSeek,
                            tuneTiming = timing,
                        ),
                    )
                }
            }
        }
        // C-M5: Update route summary atomically under PlaybackDiagnosticsLog lock to avoid lost updates.
        val expectedSeq = singlePlayerTargetSeq
        store.uxPersonalization.updateRouteSummary { curSummary ->
            if (curSummary.selectionRevision != expectedSeq) return@updateRouteSummary null
            val nextConfirmed = confirmedPos ?: curSummary.confirmedPositionMs
            val nextTiming = timing ?: curSummary.tuneTiming
            if (curSummary.confirmedPositionMs == nextConfirmed &&
                curSummary.pendingSeekPositionMs == pendingSeek &&
                curSummary.tuneTiming == nextTiming
            ) {
                null
            } else {
                curSummary.copy(
                    confirmedPositionMs = nextConfirmed,
                    pendingSeekPositionMs = pendingSeek,
                    tuneTiming = nextTiming,
                )
            }
        }
    }

    private fun startLiveSeekableRangeSync() {
        store.jobs.launchKeyed(store.parentScope, JOB_LIVE_CLOCK_RANGE_SYNC) {
            while (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen &&
                store.uiStateHolder.value.singlePlayer.isLiveStream
            ) {
                delay(LIVE_CLOCK_RANGE_SYNC_MS)
                val sp = store.uiStateHolder.value.singlePlayer
                if (!sp.isSinglePlayerOpen || !sp.isLiveStream) break
                syncSlot0ClockAndRangeToState()
            }
        }
    }

    private fun applyDecoderFormatToRouteSummary(
        diagSnap: StreamDiagnosticsSnapshot?,
        confirmedPosMs: Long? = null,
    ) {
        val timing = if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().tuneTimingBreakdown()
        } else {
            null
        }
        val rawVideoCodec = diagSnap?.videoCodec?.trim().orEmpty()
            .ifBlank { diagSnap?.videoMime?.trim().orEmpty() }
        val observedVideo = normalizeCodecToken(rawVideoCodec)
        val confirmedAudio = diagSnap?.audioMime?.trim().orEmpty()
        updateRouteSummary { cur ->
            val jf = store.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
            val nextObservedVideo = observedVideo.ifBlank { cur.observedVideoCodec }
            val nextConfirmedVideo = rawVideoCodec.ifBlank { cur.confirmedVideoCodec }
            val nextConfirmedAudio = confirmedAudio.ifBlank { cur.confirmedAudioCodec }
            var nextEvidence = cur.conversionEvidence
            var nextConfirmedMethod = cur.confirmedMethod
            if (cur.providerKind == "JELLYFIN" && jf != null) {
                if (jf.usingTranscode) {
                    val sourceVideoCodec = normalizeCodecToken(
                        jf.plan.mediaStreams.firstOrNull { it.type.equals("Video", ignoreCase = true) }?.codec,
                    )
                    val positiveDecoderTranscode = nextObservedVideo.isNotBlank() &&
                        sourceVideoCodec.isNotBlank() &&
                        nextObservedVideo != sourceVideoCodec
                    if (positiveDecoderTranscode) {
                        if (nextEvidence == null || nextEvidence == ConversionEvidence.UNKNOWN) {
                            nextEvidence = ConversionEvidence.DECODER_OBSERVED_TRANSCODE
                        }
                        if (nextEvidence == ConversionEvidence.SERVER_DECLARED_TRANSCODE ||
                            nextEvidence == ConversionEvidence.DECODER_OBSERVED_TRANSCODE
                        ) {
                            nextConfirmedMethod = "TRANSCODE"
                        }
                    } else if (nextEvidence == ConversionEvidence.SERVER_DECLARED_TRANSCODE) {
                        nextConfirmedMethod = "TRANSCODE"
                    } else if (nextEvidence == ConversionEvidence.SERVER_DECLARED_COPY) {
                        nextConfirmedMethod = "DIRECT_PLAY"
                    }
                } else {
                    if (nextEvidence == null) nextEvidence = ConversionEvidence.SERVER_DECLARED_COPY
                    nextConfirmedMethod = nextConfirmedMethod.ifBlank { "DIRECT_PLAY" }
                }
            } else {
                nextConfirmedMethod = nextConfirmedMethod.ifBlank { cur.requestedMethod }
            }
            cur.copy(
                confirmedMethod = nextConfirmedMethod,
                confirmedVideoCodec = nextConfirmedVideo,
                observedVideoCodec = nextObservedVideo,
                confirmedAudioCodec = nextConfirmedAudio,
                conversionEvidence = nextEvidence,
                confirmedPositionMs = confirmedPosMs ?: cur.confirmedPositionMs,
                tuneTiming = timing ?: cur.tuneTiming,
            )
        }
        syncSlot0ClockAndRangeToState()
    }

    internal fun recordNonLivePosition(posMs: Long) {
        if (posMs > 0L && posMs != PlaybackConstants.TIME_UNSET) {
            rememberedNonLivePosition = singlePlayerTargetSeq to posMs
        }
    }

    internal fun rememberedNonLivePositionMs(): Long? =
        rememberedNonLivePosition?.takeIf { it.first == singlePlayerTargetSeq }?.second?.takeIf { it > 0L }

    internal fun captureSlot0NonLivePositionBeforeStop() {
        if (store.playbackEngine.hasSlot(0) && !store.uiStateHolder.value.singlePlayer.isLiveStream) {
            confirmedSlot0PositionMs()
                ?.takeIf { it > 0L }
                ?.let(::playerTitlePosition)
                ?.let(::recordNonLivePosition)
        }
    }

    val singleSessionTriedChannelIds = mutableSetOf<String>()
    // A failed backup must continue the original tune's order, not walk the backup's own chain.
    var liveBackupOriginId: String? = null
        private set

    /** Provider accounts that refused a stream for lack of connections: false after the one retry, true once refused again. */
    internal val accountRefusals = mutableMapOf<String, Boolean>()
    var singlePlayerBackupDnsIndex: Int = 0
    private val latencyProbe = com.dialbird.app.player.PlaybackLatencyProbe()
    var pendingZapChannelId: String? = null
    private var zapPreviewShown: Boolean = false
    var previousPlayedChannelId: String? = null
    @Volatile internal var lastZapOrOpenElapsedMs: Long = -1L
    @Volatile private var lastZapPressElapsedMs: Long = -1L
    internal var slot0UsedFormatHintChannelId: String? = null
    internal var slot0FormatFlipUsedAltUrl: Boolean = false

    /** The player that opened slot 0, or empty when a particular one was asked for. */
    private var slot0OpenedBackend: String = ""
    internal var slot0ActiveSourceId: String = ""
    internal var slot0ActiveCatchupFormat: String? = null
    internal var slot0ActiveCatchupSourceId: String = ""
    internal val slot0TriedCatchupFormats = mutableSetOf<String>()
    internal var slot0CatchupFormatDiscovered: Boolean = false
    private val audioRestore = TrackRestore()
    private val subtitleRestore = TrackRestore()

    /** A saved track is settled for one preparation once it reports selected, or after two attempts. */
    private class TrackRestore {
        private var prepGen = -1L
        private var attempts = 0
        fun isPending(gen: Long) = gen != prepGen || attempts < 2
        fun settle(gen: Long) {
            prepGen = gen
            attempts = 2
        }
        fun countAttempt(gen: Long) {
            attempts = if (gen == prepGen) attempts + 1 else 1
            prepGen = gen
        }
    }

    internal fun isZappingRecently(windowMs: Long = ZAP_QUIET_WINDOW_MS): Boolean {
        if (store.jobs.isActive(SettingsCoordinator.JOB_ZAP_DEBOUNCE) ||
            store.jobs.isActive(HostLifecycleCoordinator.JOB_OPEN_SLOT0)
        ) return true
        val last = lastZapOrOpenElapsedMs
        if (last < 0L) return false
        val now = store.storePlatform.elapsedRealtimeMs()
        return now >= last && (now - last) < windowMs
    }

    internal fun lookupEnabledChannelById(channelId: String): ChannelEntity? =
        store.catalogProjection.enabledChannelsById[channelId]
            ?: store.catalogProjection.rawEnabledChannelsById[channelId]
            ?: if (store.catalogProjection.enabledChannelsById.isEmpty() &&
                store.catalogProjection.rawEnabledChannelsById.isEmpty()
            ) {
                store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == channelId }
            } else {
                null
            }

    private val shortEpgLock = SynchronizedObject()
    private val shortEpgLastFetchMs = LinkedHashMap<String, Long>()
    private val liveHistory = LiveHistoryGate()

    // ==================== UNIFIED TARGET TRANSITION & SLOT-0 DISPATCH (P3-04) ====================

    fun tryRouteToCast(target: ActivePlaybackTarget, resumePosMs: Long): Boolean {
        val castState = store.uiStateHolder.value.cast
        if (target is ActivePlaybackTarget.LocalMediaItem) {
            if (castState.isConnectingOrConnected) {
                store.showToast(store.str(VmStringKey.CAST_REJECT_LOCAL_RECORDING))
                return true
            }
            return false
        }
        val startPos = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
        if (castState.isConnected) {
            store.sync.cancelPendingLaunchSync()
            store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
            store.castBridge.requestCastForTarget(target, startPos)
            return true
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            store.sync.cancelPendingLaunchSync()
            store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
            store.castBridge.pendingCastTarget = target
            store.castBridge.pendingCastStartPosMs = startPos
            return true
        }
        return false
    }

    fun beginLocalTargetTransition(
        target: ActivePlaybackTarget?,
        ownerProfileId: String,
        offlineDownload: VodDownloadEntity? = null,
        preservePromotedMultiView: Boolean = false,
        savedChannelId: String? = null,
        beforeStateCommit: () -> Unit = {},
        stateUpdate: (MainUiState) -> MainUiState,
    ) {
        prepareLocalPlaybackTargetChange(preservePromotedMultiView = preservePromotedMultiView)
        store.sync.cancelPendingLaunchSync()
        lastZapOrOpenElapsedMs = store.storePlatform.elapsedRealtimeMs()
        // M146: Clear any stale pending cast target once a local playback transition starts.
        store.castBridge.pendingCastTarget = null
        store.castBridge.pendingCastStartPosMs = 0L
        rememberedNonLivePosition = null
        lastConfirmedPositionMs = null
        recovery.clearSessionRecoveryKeys()
        mediaPipelines.dismissPlexOfflineAlternatePrompt()
        backgroundLiveAudioReloadCount = 0
        waitingForConnectivitySlot0 = false
        waitingForConnectivityDnsIndex = 0
        playedChannelId = null
        stallReconnectUsed = false
        slot0UsedFormatHintChannelId = null
        slot0FormatFlipUsedAltUrl = false
        slot0ActiveCatchupFormat = null
        slot0ActiveCatchupSourceId = (target as? ActivePlaybackTarget.CatchupProgram)?.channel?.sourceId.orEmpty()
        slot0TriedCatchupFormats.clear()
        slot0CatchupFormatDiscovered = false
        slot0AwaitingOpen = true
        slot0ActiveSourceId = when (target) {
            is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId
            is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId
            else -> ""
        }
        store.activeTarget = target
        activePlaybackOwnerProfileId = ownerProfileId
        activeOfflineDownload = offlineDownload
        activePlexOfflineDownloadId = null
        activePlexOfflineDownloadProfileId = null
        beforeStateCommit()
        store.uxPersonalization.syncCaptionOffsetForActiveTarget()
        store.uiStateHolder.update(stateUpdate)
        store.clearSubtitleCuesInternal()
        store.storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, savedChannelId)
        if (target is ActivePlaybackTarget.LiveChannel) recovery.startTuneDeadline()
    }

    fun dispatchSlot0Open(
        request: ResolvedPlaybackRequest,
        channelId: String,
        isLive: Boolean,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        playWhenReady: Boolean = true,
        startPositionMs: Long = PlaybackConstants.TIME_UNSET,
        isVodReplay: Boolean = false,
        bypassVodDiskCache: Boolean = false,
        preserveTrackOverrides: Boolean = false,
        preferExtAudio: Boolean = false,
        enableMediaSession: Boolean = true,
        backupDnsAttempted: Boolean = false,
        externalSubtitles: List<ExternalSubtitleConfig> = emptyList(),
        subtitlesDisabled: Boolean = false,
        startWatchdog: Boolean = true,
        desiredSpeed: Float? = null,
        trackNonLiveProgress: Boolean = false,
        engineConfigOverride: PlayerEngineConfig? = null,
        videoDecoderOverride: VideoDecoderMode? = null,
    ) {
        val sp = store.uiStateHolder.value.singlePlayer
        store.sync.cancelPendingLaunchSync()
        lastZapOrOpenElapsedMs = store.storePlatform.elapsedRealtimeMs()
        val cfg = engineConfigOverride ?: store.currentEngineConfig(channelId)
        val effDecoder = videoDecoderOverride ?: sp.videoDecoderOverride
        val effSpeed = desiredSpeed ?: if (isLive) 1.0f else sp.playbackSpeed
        if (!isLive && startPositionMs > 0L && startPositionMs != PlaybackConstants.TIME_UNSET) {
            recordNonLivePosition(playerTitlePosition(startPositionMs))
        }
        val existingSummary = store.uxPersonalization.playbackDiagnosticsFlow.value.routeSummary
        if (sp.isSinglePlayerOpen && (existingSummary == null || existingSummary.selectionRevision != singlePlayerTargetSeq)) {
            val providerKind = when (store.activeTarget) {
                is ActivePlaybackTarget.LiveChannel -> "LIVE_IPTV"
                is ActivePlaybackTarget.CatchupProgram -> "CATCHUP"
                is ActivePlaybackTarget.ReplayVod -> "REPLAY"
                is ActivePlaybackTarget.IptvVodItem -> "IPTV_VOD"
                is ActivePlaybackTarget.JellyfinItemTarget -> "JELLYFIN"
                is ActivePlaybackTarget.PlexItemTarget -> "PLEX"
                is ActivePlaybackTarget.LocalMediaItem -> "LOCAL_MEDIA"
                null -> if (activeOfflineDownload != null) "OFFLINE" else "LIVE_IPTV"
            }
            val tier = when {
                request.url.startsWith("file://", ignoreCase = true) -> PlaybackRouteTier.LOCAL_FILE
                request.url.startsWith("http://127.0.0.1", ignoreCase = true) ||
                    request.url.startsWith("http://localhost", ignoreCase = true) -> PlaybackRouteTier.PROXY_LOOPBACK
                request.allowPrivateLan -> PlaybackRouteTier.LAN_HTTP
                store.uiStateHolder.value.dohEnabled -> PlaybackRouteTier.DOH_ROUTED
                else -> PlaybackRouteTier.WAN
            }
            publishRouteSummary(
                PlaybackRouteSummary(
                    sessionId = channelId.ifBlank { "slot0" },
                    selectionRevision = singlePlayerTargetSeq,
                    providerKind = providerKind,
                    routeTier = tier,
                    requestedMethod = "DIRECT_PLAY",
                    confirmedMethod = "",
                ),
            )
        }
        openSlot0(
            request = request,
            config = SlotPlaybackConfig(
                channelId = channelId,
                isLive = isLive,
                isMultiView = false,
                forcedFormat = forcedFormat,
                playWhenReady = playWhenReady,
                startPositionMs = startPositionMs,
                isVodReplay = isVodReplay,
                bypassVodDiskCache = bypassVodDiskCache,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtensionAudio = preferExtAudio,
                enableMediaSession = enableMediaSession,
                engineConfig = cfg,
                aspectMode = sp.aspectMode,
                videoDecoderOverride = effDecoder,
                loudnessMode = cfg.broadcastLoudnessMode,
                backupDnsAttempted = backupDnsAttempted,
                externalSubtitles = externalSubtitles,
                subtitlesDisabled = subtitlesDisabled,
            ),
            desiredSpeed = effSpeed,
            startWatchdog = startWatchdog,
        )
        if (!isLive && trackNonLiveProgress && playWhenReady) {
            startWatchProgressTracker()
        } else if (isLive && sp.isSinglePlayerOpen) {
            startLiveSeekableRangeSync()
        }
    }

    fun cancelSlot0Recovery(keepTuneDeadline: Boolean = false) {
        store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
        if (!keepTuneDeadline) store.jobs.cancel(SettingsCoordinator.JOB_TUNE_DEADLINE)
        store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
        cancelSustainedPlay()
    }

    internal fun cancelSustainedPlay() {
        sustainedPlay?.cancel()
        sustainedPlay = null
    }

    /** Failure limits start afresh only after slot 0 has played without interruption for a while. */
    private fun armSustainedPlay(slot: PlayerSlotState) {
        store.jobs.cancel(SettingsCoordinator.JOB_TUNE_DEADLINE)
        cancelSustainedPlay()
        val chId = slot.channelId
        playedChannelId = chId
        sustainedPlay = SustainedPlay(
            store.parentScope + store.mainImmediate,
            sustainedPlayResetMs,
            slot.prepGen,
            currentStatus = {
                store.slotState0Internal()?.takeIf { it.prepGen == slot.prepGen && it.channelId == chId }?.let {
                    if (it.status == SlotPlaybackStatus.READY && !it.playWhenReady && !it.isPlaying) SlotPlaybackStatus.BUFFERING else it.status
                }
            },
        ) {
            backgroundLiveAudioReloadCount = 0
            stallReconnectUsed = false
            singleSessionTriedChannelIds.clear()
            accountRefusals.clear()
            store.circuitBreaker.resetChannelFailures(slot.currentStreamUrl)
            if (chId.isNotEmpty()) {
                singleSessionTriedChannelIds.add(chId)
                store.feedHealthStore.clearChannel(chId)
                store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStore.unhealthyChannelIds()) }
            }
        }.also { it.onStatus(store.slotState0Internal()?.status ?: slot.status) }
    }

    fun cancelPendingSlot0Open() {
        openSlot0Gen.incrementAndGet()
        store.jobs.cancel(HostLifecycleCoordinator.JOB_OPEN_SLOT0)
    }

    /** Ends what played before a target whose request cannot be resolved. A retry of the same item is kept. */
    internal fun stopStaleSlot0(expectedChannelId: String, isLive: Boolean) {
        cancelPendingSlot0Open()
        val slot = store.slotState0Internal() ?: return
        if (!store.playbackEngine.hasSlot(0)) return
        // Two catch-up programmes share a channel id, so matching ids alone do not prove it is the same archive item.
        if ((!isLive && slot0AwaitingOpen) || slot.channelId != expectedChannelId || slot.isLive != isLive) {
            store.slot0HandleInternal().stop(clearItems = true)
        }
    }

    fun openSlot0(
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        desiredSpeed: Float = 1.0f,
        startWatchdog: Boolean = true,
    ) {
        val gen = openSlot0Gen.incrementAndGet()
        store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_OPEN_SLOT0, store.mainImmediate) {
            if (openSlot0Gen.get() != gen) return@launchKeyed
            store.playbackEngine.setFocusedAudioSlot(0)
            val handle = store.slot0HandleInternal()
            val preparedRequest = try {
                store.jellyfinLiveTuner.prepare(0, config.channelId, request)
            } catch (_: JellyfinTunerBusyException) {
                // T03: Tuner capacity exhaustion must NEVER trigger decoder or transcode fallback.
                if (openSlot0Gen.get() == gen) {
                    handleStreamUnavailable(
                        0,
                        PlaybackErrorCode.UNAVAILABLE,
                        store.str(VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL),
                    )
                }
                return@launchKeyed
            }
            handle.open(preparedRequest, config)
            ensureActive()
            if (openSlot0Gen.get() != gen) return@launchKeyed
            slot0AwaitingOpen = false
            // Some backends become ready synchronously during open.
            confirmLiveHandoffIfReady()
            nonLiveFinished = false
            soughtAfterEndMs = null
            leftLiveEdge = false
            val liveSlot = store.slotState0Internal()
            slot0OpenedBackend = liveSlot?.activeEngineBackend.orEmpty()
                .takeIf { request.preferredEngine == PlaybackEnginePreference.AUTO }.orEmpty()
            if (liveSlot != null && liveSlot.channelId.isNotEmpty() && liveSlot.channelId != config.channelId) {
                return@launchKeyed
            }
            if (!config.isLive && desiredSpeed != 1.0f) {
                handle.setPlaybackSpeed(desiredSpeed)
            }
            if (startWatchdog) {
                restartStallWatchdog(liveSlot?.prepGen ?: 0L)
            }
            syncSlot0ClockAndRangeToState()
        }
    }

    // ==================== ENGINE CALLBACKS & SLOT OBSERVATION ====================

    fun recordConfirmedChannel(profileId: String, channelId: String) {
        val last = store.uiStateHolder.value.lastChannelId
        if (last != null && last != channelId) previousPlayedChannelId = last
        store.prefs.edit { putString(ProfileController.lastChannelPrefKey(profileId), channelId) }
        store.uiStateHolder.update { it.copy(lastChannelId = channelId) }
        val watchedAt = store.storePlatform.currentTimeMs() / 1000L
        store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
            store.db.recentChannelDao().upsert(
                RecentChannelEntity(channelId = channelId, lastWatchedEpochSec = watchedAt, profileId = profileId),
            )
        }
    }

    /** A queued callback from an old preparation must not affect a replacement tile or tune. */
    private fun isCurrentSlot(slot: PlayerSlotState): Boolean {
        val current = store.playbackEngine.slots.value[slot.slotId] ?: return false
        return current.prepGen == slot.prepGen && current.channelId == slot.channelId
    }

    private fun observeLiveSlot(slot: PlayerSlotState, outcome: StreamOutcome?) {
        if (!slot.isLive || slot.channelId.isBlank() || !isCurrentSlot(slot)) return
        val state = store.uiStateHolder.value
        if (state.activeProfile.id == ProfileController.LOCKED_PROFILE_ID || state.cast.isConnectingOrConnected) return
        val channel = if (slot.isMultiView) {
            if (state.activeSection != NavSection.MULTI_VIEW) return
            state.multiView.tileChannels.getOrNull(slot.slotId) ?: return
        } else {
            if (slot.slotId != 0 || isSlot0CallbackStale() || activePlaybackOwnerProfileId != state.activeProfile.id) return
            (store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel ?: return
        }
        if (channel.channelId != slot.channelId) return
        if (outcome == null) {
            store.reliability.begin(slot.slotId, slot.prepGen, slot.channelId, channel.sourceId)
            return
        }
        store.reliability.observe(
            slot.slotId,
            slot.prepGen,
            slot.channelId,
            channel.sourceId,
            outcome,
            backend = slot.activeEngineBackend,
            bytesRead = store.playbackEngine.mediaBytesRead(slot.slotId, slot.prepGen),
        )
        if ((outcome == StreamOutcome.PICTURE || outcome == StreamOutcome.AUDIO) && !slot.isMultiView && store.hostLifecycle.isHostForeground) {
            if (liveWatchChannelId != slot.channelId || liveWatchStartedEpochSec <= 0L) {
                liveWatchChannelId = slot.channelId
                liveWatchStartedEpochSec = store.storePlatform.currentTimeMs() / 1000L
            }
            if (liveHistory.confirm(singlePlayerTargetSeq, slot.channelId, activePlaybackOwnerProfileId, state.activeProfile.id)) {
                recordConfirmedChannel(state.activeProfile.id, slot.channelId)
            }
        }
    }

    fun isSlot0CallbackStale(): Boolean {
        if (store.jobs.isActive(SettingsCoordinator.JOB_ZAP_DEBOUNCE)) return true
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen) return true
        val slot0 = store.slotState0Internal() ?: return true
        return slot0.channelId != sp.activeChannelId
    }

    fun syncLocalPlaybackActivityGate(): Boolean {
        val playerActive = store.playbackEngine.hasActivePlayback()
        val localActive = playerActive || store.hostLifecycle.savedRecordingOpen
        com.dialbird.app.data.sync.PlaybackActivityGate.setLocalPlaybackActive(localActive)
        store.storePlatform.onLocalPlaybackActiveChanged(localActive)
        return playerActive
    }

    // A retry can be queued on the UI thread before the engine has published its new
    // preparation. The old channel ID and prepGen can still match during that interval.
    private fun previewGeneration(slotId: Int): Long? {
        if (slotId != 0) return null
        val state = store.uiStateHolder.value
        return if (state.guidePreviewChannelId != null && !state.singlePlayer.isSinglePlayerOpen &&
            state.activeSection != NavSection.MULTI_VIEW
        ) openSlot0Gen.get() else null
    }

    val engineListener: PlaybackEngineListener = object : PlaybackEngineListener {
        override fun onPoolChanged() {
            val active = syncLocalPlaybackActivityGate()
            store.setPlaybackActiveInternal(active)
            store.bumpPlayerPoolRevisionInternal()
        }

        override fun onPlaybackActivityChanged() {
            val active = syncLocalPlaybackActivityGate()
            store.setPlaybackActiveInternal(active)
            store.sports.updateScoreAlertPolling()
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
            if (slotId != 0 || isSlot0CallbackStale()) return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (isSlot0CallbackStale()) return@launchTracked
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            decodedWidth = width,
                            decodedHeight = height,
                            decodedFpsFloat = fpsFloat,
                            displayAspectRatio = displayAspectRatio,
                        ),
                    )
                }
                refreshTrackOptions(0)
                val diagSnap = captureCurrentDiagnostics(0)
                applyDecoderFormatToRouteSummary(diagSnap)
                val spState = store.uiStateHolder.value.singlePlayer
                val liveChId = spState.activeChannelId
                val liveTitle = store.catalogProjection.rawEnabledChannelsById[liveChId]?.title ?: spState.title
                if (spState.isLiveStream && !spState.isCatchupPlayback && !spState.isReplayPlayback &&
                    liveChId.isNotEmpty() && width > 0 && height > 0
                ) {
                    store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
                        if (store.storePlatform.recordVerifiedStreamStats(liveChId, liveTitle, width, height, fps, hdrFormat)) {
                            val snap = store.storePlatform.snapshotVerifiedStreamStats()
                            withContext(store.mainImmediate) {
                                store.uiStateHolder.update { it.copy(verifiedStreamStats = snap) }
                            }
                        }
                    }
                }
            }
        }

        override fun onVideoStall(slotId: Int, channelId: String) {
            val slot = store.playbackEngine.slots.value[slotId]?.takeIf { it.channelId == channelId } ?: return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (!isCurrentSlot(slot)) return@launchTracked
                observeLiveSlot(slot, StreamOutcome.STALLED)
                if (slot.isMultiView && slot.isLive && store.hostLifecycle.isHostForeground &&
                    store.uiStateHolder.value.activeSection == NavSection.MULTI_VIEW
                ) {
                    val tile = store.resolvedTilePlayback.getSlot(slotId) ?: return@launchTracked
                    store.multiView.handleTerminalTileError(
                        tile,
                        slot.prepGen,
                        channelId,
                        null,
                        store.str(VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY),
                        PlaybackErrorCode.UNAVAILABLE,
                        transportFailure = true,
                    )
                }
            }
        }

        override fun onFirstVideoFrame(slotId: Int, streamUrl: String) {
            val slot = store.playbackEngine.slots.value[slotId] ?: return
            if (streamUrl.isNotBlank() && slot.currentStreamUrl.isNotBlank() && slot.currentStreamUrl != streamUrl) return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (!isCurrentSlot(slot)) return@launchTracked
                if (slotId == 0 && !slot.isMultiView && !isSlot0CallbackStale()) {
                    latencyProbe.rendered(slot.channelId, singlePlayerTargetSeq)
                }
                observeLiveSlot(slot, StreamOutcome.PICTURE)
                if (slotId == 0 && !isSlot0CallbackStale()) {
                    store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
                    refreshTrackOptions(0)
                    store.uiStateHolder.update { cur ->
                        cur.copy(
                            singlePlayer = cur.singlePlayer.copy(
                                isBuffering = false,
                                stallDetected = false,
                                errorMessage = null,
                                errorCode = PlaybackErrorCode.NONE,
                            ),
                        )
                    }
                    val chId = store.uiStateHolder.value.singlePlayer.activeChannelId
                    val srcId = slot0ActiveSourceId.ifBlank { store.uiStateHolder.value.singlePlayer.activeSourceId }
                    val fellBackToMpv = slot0OpenedBackend == "Media3" && slot.activeEngineBackend == "libmpv"
                    val isDrm = (store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel?.drmScheme?.isNotBlank() == true
                    if (slot.isLive && (slot.formatFlipAttempted || (fellBackToMpv && !isDrm))) {
                        val formatLearned = slot.formatFlipAttempted || slot0UsedFormatHintChannelId == chId
                        store.streamFormatHintCache.put(
                            chId,
                            srcId,
                            if (formatLearned) slot.format else StreamFormat.AUTO,
                            formatLearned && slot0FormatFlipUsedAltUrl,
                            if (fellBackToMpv) PlaybackEnginePreference.COMPATIBILITY else PlaybackEnginePreference.AUTO,
                        )
                    }
                    slot0UsedFormatHintChannelId = null
                    if (slot0CatchupFormatDiscovered && slot0ActiveCatchupFormat != null && slot0ActiveCatchupSourceId.isNotEmpty()) {
                        com.dialbird.app.data.config.CatchupTemplateEngine.setXtreamTimeshiftFormat(
                            slot0ActiveCatchupSourceId,
                            slot0ActiveCatchupFormat!!,
                            store.prefs,
                        )
                        slot0CatchupFormatDiscovered = false
                    }
                    waitingForConnectivitySlot0 = false
                    val confirmedNow = if (store.playbackEngine.hasSlot(0)) {
                        store.slot0HandleInternal().confirmedPositionMs()?.takeIf { it >= 0L }
                    } else null
                    if (confirmedNow != null) recordConfirmedSlot0Position(confirmedNow)
                    val firstFrameDiag = captureCurrentDiagnostics(0)
                    applyDecoderFormatToRouteSummary(firstFrameDiag, confirmedPosMs = confirmedNow)
                    armSustainedPlay(slot)
                } else if (store.uiStateHolder.value.activeSection == NavSection.MULTI_VIEW) {
                    store.multiView.onTileFirstFrame(slotId)
                }
            }
        }

        override fun onPlayWhenReadyChanged(slotId: Int, playWhenReady: Boolean) {
            val slot = store.playbackEngine.slots.value[slotId]
            val updatePlayer = slotId == 0 && !isSlot0CallbackStale() && !waitingForConnectivitySlot0
            if (!updatePlayer && (playWhenReady || slot == null)) return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (slot != null && !isCurrentSlot(slot)) return@launchTracked
                if (!playWhenReady && slot != null) latencyProbe.paused(slotId, slot.prepGen)
                if (!updatePlayer || isSlot0CallbackStale()) return@launchTracked
                store.slotState0Internal()?.let { sustainedPlay?.onStatus(it.status) }
                store.uiStateHolder.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = !playWhenReady && !store.hostLifecycle.pausedByAfrResync))
                }
                if (!playWhenReady) {
                    store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
                    // Without live rewind, playing again jumps to the live edge.
                    if (!store.hostLifecycle.pausedByAfrResync && store.uiStateHolder.value.liveTimeshiftSec > 0) leftLiveEdge = true
                }
                val plexTarget = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
                if (plexTarget != null) {
                    mediaPipelines.reportPlexTimelineTransition(
                        target = plexTarget,
                        state = if (playWhenReady) "playing" else "paused",
                    )
                }
                if (store.hostLifecycle.backgroundLiveAudioActive && !store.hostLifecycle.isHostForeground && store.playbackServiceHook.isRunning) {
                    val sp = store.uiStateHolder.value.singlePlayer
                    store.playbackServiceHook.update(
                        title = sp.title,
                        subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                        isPlaying = playWhenReady,
                    )
                }
            }
        }

        override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
            store.playbackEngine.slots.value[slotId]?.let { slot ->
                if (status == SlotPlaybackStatus.READY || status == SlotPlaybackStatus.BUFFERING) {
                    store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                        if (isCurrentSlot(slot)) {
                            latencyProbe.buffering(
                                slotId, slot.prepGen.toLong(), status == SlotPlaybackStatus.BUFFERING,
                                slot.firstFrameRendered && slot.playWhenReady,
                            )
                        }
                    }
                }
                if (slot.isMultiView || status == SlotPlaybackStatus.BUFFERING) {
                    store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                        if (slot.isMultiView && isCurrentSlot(slot)) {
                            store.multiView.onTilePlaybackStatusChanged(slotId, status)
                        }
                        if (status == SlotPlaybackStatus.BUFFERING) observeLiveSlot(slot, null)
                    }
                }
            }
            if (slotId != 0 && status == SlotPlaybackStatus.READY && store.uiStateHolder.value.playerEngineUnavailable) {
                store.jobs.launchTracked(store.parentScope, store.mainImmediate) { store.setPlayerEngineUnavailable(false) }
            }
            if (slotId != 0 || isSlot0CallbackStale()) return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (isSlot0CallbackStale()) return@launchTracked
                sustainedPlay?.onStatus(status)
                val buffering = status == SlotPlaybackStatus.BUFFERING
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            isBuffering = buffering,
                            stallDetected = if (!buffering) false else cur.singlePlayer.stallDetected,
                        ),
                    )
                }
                if (buffering && !store.uiStateHolder.value.singlePlayer.isPaused) {
                    val gen = store.slotState0Internal()?.prepGen ?: -1L
                    restartStallWatchdog(gen)
                } else if (status == SlotPlaybackStatus.READY) {
                    confirmLiveHandoffIfReady()
                    store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
                    store.setPlayerEngineUnavailable(false)
                    maybeRestoreSavedVodTracksAndRefresh(0)
                }
                syncSlot0ClockAndRangeToState()
            }
        }

        override fun onTracksChanged(slotId: Int) {
            if (slotId == 0 && !isSlot0CallbackStale()) {
                store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                    maybeRestoreSavedVodTracksAndRefresh(0)
                }
            }
        }

        override fun onCuesChanged(slotId: Int, cues: List<TextCue>) {
            if (slotId == 0 && !isSlot0CallbackStale()) {
                store.setSubtitleCuesInternal(cues)
            }
        }

        override fun onSeekableChanged(slotId: Int, isSeekable: Boolean) {
            if (slotId != 0 || isSlot0CallbackStale()) return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (!isSlot0CallbackStale()) {
                    store.uiStateHolder.update { cur ->
                        if (cur.singlePlayer.isSeekable == isSeekable) cur
                        else cur.copy(singlePlayer = cur.singlePlayer.copy(isSeekable = isSeekable))
                    }
                    syncSlot0ClockAndRangeToState()
                }
            }
        }

        override fun onSeekCompleted(slotId: Int, confirmedPositionMs: Long) {
            if (slotId != 0 || isSlot0CallbackStale()) return
            val safeConfirmed = confirmedPositionMs.coerceAtLeast(0L)
            val expectedSeq = singlePlayerTargetSeq
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (expectedSeq != singlePlayerTargetSeq || isSlot0CallbackStale()) return@launchTracked
                recordConfirmedSlot0Position(safeConfirmed)
                updateRouteSummarySeekState(pendingSeekMs = null, confirmedPosMs = safeConfirmed)
                syncSlot0ClockAndRangeToState()
                val state = store.uiStateHolder.value
                when (val active = store.activeTarget) {
                    is ActivePlaybackTarget.PlexItemTarget -> {
                        mediaPipelines.reportPlexTimelineTransition(
                            target = active,
                            state = if (state.singlePlayer.isPaused) "paused" else "playing",
                            overridePositionMs = safeConfirmed,
                        )
                    }
                    is ActivePlaybackTarget.JellyfinItemTarget -> {
                        mediaPipelines.reportJellyfinProgressAsync(
                            plan = active.plan,
                            positionMs = safeConfirmed,
                            isPaused = state.singlePlayer.isPaused,
                            isTranscoding = active.usingTranscode,
                            stopped = false,
                        )
                    }
                    else -> Unit
                }
            }
        }

        override fun onExternalPlaybackCommand(slotId: Int, wantPlay: Boolean) {
            if (slotId == 0) {
                store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                    if (wantPlay) resumeSinglePlayerIfPaused() else pauseSinglePlayerIfPlaying()
                }
            }
        }

        override fun onExternalStopCommand(slotId: Int) {
            if (slotId == 0) {
                store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                    closeSinglePlayer()
                }
            }
        }

        override fun onStreamEnded(slotId: Int) {
            val preview = previewGeneration(slotId)
            val slot = store.playbackEngine.slots.value[slotId]
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (preview != previewGeneration(slotId)) return@launchTracked
                if (slot != null) {
                    if (!isCurrentSlot(slot)) return@launchTracked
                    observeLiveSlot(slot, StreamOutcome.INTERRUPTED)
                }
                handleSlotStreamEnded(slotId)
            }
        }

        override fun onStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
            val preview = previewGeneration(slotId)
            val slot = store.playbackEngine.slots.value[slotId]
            val state = store.uiStateHolder.value
            val multiView = state.activeSection == NavSection.MULTI_VIEW && !state.singlePlayer.isSinglePlayerOpen
            val tile = if (multiView) state.multiView.tileChannels.getOrNull(slotId)?.channelId else null
            val generation = openSlot0Gen.get()
            val target = singlePlayerTargetSeq
            val noTuner = errorCode == PlaybackErrorCode.UNAVAILABLE && store.jellyfinLiveTuner.couldNotOpen(slotId)
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (preview != previewGeneration(slotId)) return@launchTracked
                // During handoff the requested generation may change before the slot's owner.
                if (slot != null && !isCurrentSlot(slot)) return@launchTracked
                if (slot == null && store.playbackEngine.slots.value[slotId] != null) return@launchTracked
                val now = store.uiStateHolder.value
                if (multiView != (now.activeSection == NavSection.MULTI_VIEW && !now.singlePlayer.isSinglePlayerOpen)) return@launchTracked
                if (multiView) {
                    if (tile != now.multiView.tileChannels.getOrNull(slotId)?.channelId) return@launchTracked
                } else if (generation != openSlot0Gen.get() || target != singlePlayerTargetSeq) return@launchTracked
                handleStreamUnavailable(
                    slotId,
                    errorCode,
                    if (noTuner) store.str(VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL) else message,
                )
            }
        }

        override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
            val preview = previewGeneration(slotId)
            val slot = store.playbackEngine.slots.value[slotId]
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (preview != previewGeneration(slotId)) return@launchTracked
                if (slot != null) {
                    if (!isCurrentSlot(slot)) return@launchTracked
                    latencyProbe.error(slotId, slot.firstFrameRendered)
                    ProviderReliability.classify(event)?.let { observeLiveSlot(slot, it) }
                }
                handleSlotPlayerError(slotId, event)
            }
        }
    }

    fun wirePlayerCallbacks() {
        store.playbackEngine.updateCaptionOffsetMs(store.uiStateHolder.value.captionStyle.offsetMs)
        store.playbackEngine.updateBroadcastLoudnessMode(store.uiStateHolder.value.broadcastLoudnessMode)
        store.playbackEngine.addListener(engineListener)
        store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_SLOT_OBSERVER, store.mainImmediate) {
            store.playbackEngine.slots.collectLatest { slotsMap ->
                for (slot in slotsMap.values) {
                    if (slot.isRadio && slot.isPlaying && !slot.firstFrameRendered && !slot.isBuffering) {
                        observeLiveSlot(slot, StreamOutcome.AUDIO)
                    }
                }
                val slot0 = slotsMap[0] ?: return@collectLatest
                if (isSlot0CallbackStale()) return@collectLatest
                if (slot0.isRadio && slot0.isPlaying && sustainedPlay?.generation != slot0.prepGen) armSustainedPlay(slot0)
                val backend = slot0.activeEngineBackend
                val gain = slot0.clampedAudioGainPercent
                store.uiStateHolder.update { cur ->
                    val sp = cur.singlePlayer
                    if (!sp.isSinglePlayerOpen || (sp.activeEngineBackend == backend && sp.audioGainPercent == gain)) {
                        cur
                    } else {
                        cur.copy(singlePlayer = sp.copy(activeEngineBackend = backend, audioGainPercent = gain))
                    }
                }
            }
        }
        store.playbackServiceHook.setOnStartPromotionFailedListener { failedAttemptId ->
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                store.hostLifecycle.onBackgroundFgsPromotionFailed(failedAttemptId)
            }
        }
    }

    fun handleStreamUnavailable(index: Int, code: PlaybackErrorCode, message: String) {
        val stNow = store.uiStateHolder.value
        if (index == 0 && !stNow.singlePlayer.isSinglePlayerOpen && stNow.guidePreviewChannelId != null) {
            handleGuidePreviewFailure(stNow.guidePreviewChannelId)
            if (code != PlaybackErrorCode.RECORDING_HANDOFF) store.showToast(message)
        } else {
            val previousAudio = stNow.multiView.audioPlayingTileIndex
            store.uiStateHolder.update { state ->
                when {
                    index == 0 && state.singlePlayer.isSinglePlayerOpen -> state.copy(
                        singlePlayer = state.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = message,
                            errorCode = code,
                        ),
                    )
                    state.activeSection == NavSection.MULTI_VIEW -> {
                        val updated = state.multiView.copy(
                            tileErrors = state.multiView.tileErrors + (index to message),
                            tileErrorCodes = state.multiView.tileErrorCodes + (index to code),
                        )
                        state.copy(multiView = updated.copy(audioPlayingTileIndex = updated.availableAudioTile(previousAudio)))
                    }
                    else -> state
                }
            }
            val nextAudio = store.uiStateHolder.value.multiView.audioPlayingTileIndex
            if (nextAudio != previousAudio) store.resolvedTilePlayback.setFocusedAudioSlot(nextAudio)
            if (index == 0 && store.hostLifecycle.backgroundLiveAudioActive && !store.hostLifecycle.isHostForeground) {
                store.hostLifecycle.backgroundLiveAudioActive = false
                store.playbackServiceHook.stop()
            }
            store.showToast(message)
        }
    }

    private fun restartStallWatchdog(expectedGen: Long) {
        store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
        if (expectedGen <= 0L) return
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_STALL_WATCHDOG) {
            delay(stallLimitMs)
            val slot = store.slotState0Internal() ?: return@launchKeyed
            val st = store.uiStateHolder.value.singlePlayer
            if (slot.prepGen == expectedGen && st.isSinglePlayerOpen && st.isBuffering && !st.isPaused) {
                if (mayReconnectStalledLive(slot)) {
                    stallReconnectUsed = true
                    recovery.reconnectStalledLive(slot)
                    return@launchKeyed
                }
                store.uiStateHolder.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(stallDetected = true))
                }
            }
        }
    }

    /**
     * Reconnecting returns to the live edge, so a viewer who is watching further back is asked first. The engine's
     * live offset cannot tell: at the live edge of an HLS channel it is already several segments.
     */
    private fun mayReconnectStalledLive(slot: PlayerSlotState): Boolean {
        val state = store.uiStateHolder.value
        val behindLive = state.liveTimeshiftSec > 0 && leftLiveEdge
        val recovering = waitingForConnectivitySlot0 || listOf(
            SettingsCoordinator.JOB_TUNE_DEADLINE,
            SettingsCoordinator.JOB_ERROR_RECOVERY,
            HostLifecycleCoordinator.JOB_OPEN_SLOT0,
        ).any(store.jobs::isActive)
        return !stallReconnectUsed && playedChannelId == slot.channelId && slot.playWhenReady &&
            store.activeTarget is ActivePlaybackTarget.LiveChannel && !isSlot0CallbackStale() &&
            (store.hostLifecycle.isHostForeground || store.hostLifecycle.backgroundLiveAudioActive) &&
            !state.cast.isConnectingOrConnected && !behindLive && !recovering
    }

    // ==================== REQUEST RESOLUTION & SYNTHETIC CATCH-UP ====================

    internal fun <T> withPlaybackSecrets(
        sourceId: String,
        preparingSinglePlayer: Boolean = false,
        block: (SourceSecrets) -> T,
    ): T? = try {
        block(store.secretStore.getSecrets(sourceId))
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        val message = store.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE)
        if (preparingSinglePlayer) {
            store.uiStateHolder.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = message,
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    ),
                )
            }
        }
        store.showToast(message)
        null
    }

    internal fun quotaFor(state: MainUiState, id: String) =
        ProviderQuota.forSource(id, state.sources, state.multiViewBudget.accountBySource)

    fun recordingWillInterruptViewing(channel: ChannelEntity): Boolean =
        com.dialbird.app.recording.StreamCapacity.device.willInterruptViewing(
            quotaFor(store.uiStateHolder.value, channel.sourceId),
        )

    fun orderedDnsIndices(candidateCount: Int, preferredDnsIndex: Int): List<Int> {
        if (candidateCount <= 1) return listOf(0)
        val start = preferredDnsIndex.coerceIn(0, candidateCount - 1)
        return buildList(candidateCount) {
            add(start)
            for (idx in 0 until candidateCount) {
                if (idx != start) add(idx)
            }
        }
    }

    fun liveRequest(channel: ChannelEntity, backup: Boolean = false, preparingSinglePlayer: Boolean = false): ResolvedPlaybackRequest? =
        liveRequestAtDnsIndex(channel, backupDnsIndex = if (backup) 1 else 0, preparingSinglePlayer = preparingSinglePlayer)

    fun liveRequestCandidates(
        channel: ChannelEntity,
        preferredDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): List<ResolvedPlaybackRequest> {
        if (store.uiStateHolder.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            !store.parentalSession.allowsChannelWithPrefs(channel)
        ) {
            return emptyList()
        }
        return withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            val source = state.sources.firstOrNull { it.id == channel.sourceId }
            val quota = quotaFor(state, channel.sourceId)
            val preferredEngine = store.settings.resolveChannelPreferredEngine(channel.channelId, state)
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
                val req = StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                    channel,
                    source,
                    secrets,
                    state.defaultUserAgent,
                    dnsIdx,
                )
                if (req.url.isBlank() || !seenUrls.add(req.url)) null
                else req.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    fun liveRequestAtDnsIndex(
        channel: ChannelEntity,
        backupDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? =
        if (store.uiStateHolder.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            !store.parentalSession.allowsChannelWithPrefs(channel)
        ) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                channel,
                state.sources.firstOrNull { it.id == channel.sourceId },
                secrets,
                state.defaultUserAgent,
                backupDnsIndex,
            ).copy(
                quota = quotaFor(state, channel.sourceId),
                preferredEngine = store.settings.resolveChannelPreferredEngine(channel.channelId, state),
            )
        }

    fun archiveRequest(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        backup: Boolean = false,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? = archiveRequestAtDnsIndex(
        channel = channel,
        program = program,
        backupDnsIndex = if (backup) 1 else 0,
        preparingSinglePlayer = preparingSinglePlayer,
    )

    fun archiveRequestAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        backupDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
        xtreamTimeshiftFormatOverride: String? = null,
    ): ResolvedPlaybackRequest? =
        if (store.uiStateHolder.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            !store.parentalSession.allowsChannelWithPrefs(channel) ||
            store.uiStateHolder.value.effectiveParentRules.run { restricted && lockReplays }
        ) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            val source = state.sources.firstOrNull { it.id == channel.sourceId }
            val catchupOffsetMin = state.sourceCatchupOffsets[channel.sourceId] ?: 0
            val activeCatchup = (store.activeTarget as? ActivePlaybackTarget.CatchupProgram)
                ?.takeIf { it.isManualArchive && it.channel.channelId == channel.channelId && it.program.id == program.id }
            val resolved = if (activeCatchup != null || (program.id == 0L && program.tvgIdLower == "__manual_archive__")) {
                val startSec = activeCatchup?.manualStartEpochSec?.takeIf { it > 0L } ?: program.providerStartEpochSec()
                val durationMin = activeCatchup?.manualDurationMinutes?.takeIf { it > 0 }
                    ?: (((program.endEpochSec - program.startEpochSec).coerceAtLeast(60L) / 60L).toInt().coerceIn(1, 720))
                StreamUrlResolver.resolveManualArchivePlaybackAtDnsIndex(
                    channel = channel,
                    source = source,
                    secrets = secrets,
                    startEpochSec = startSec,
                    durationMinutes = durationMin,
                    globalDefaultUserAgent = state.defaultUserAgent,
                    nowEpochSec = store.storePlatform.currentTimeMs() / 1000L,
                    backupDnsIndex = backupDnsIndex,
                    catchupOffsetMinutes = catchupOffsetMin,
                    xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
                )
            } else {
                resolveCatchupWithSyntheticFallbackAtDnsIndex(
                    channel = channel,
                    program = program,
                    source = source,
                    secrets = secrets,
                    nowEpochSec = store.storePlatform.currentTimeMs() / 1000L,
                    backupDnsIndex = backupDnsIndex,
                    catchupOffsetMinutes = catchupOffsetMin,
                    xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
                )
            }
            resolved?.copy(
                quota = quotaFor(state, channel.sourceId),
                preferredEngine = store.settings.resolveChannelPreferredEngine(channel.channelId, state),
            )
        }

    fun replayRequest(
        replay: SportsReplayEntity,
        backup: Boolean = false,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? = replayRequestAtDnsIndex(
        replay = replay,
        backupDnsIndex = if (backup) 1 else 0,
        preparingSinglePlayer = preparingSinglePlayer,
    )

    fun replayRequestAtDnsIndex(
        replay: SportsReplayEntity,
        backupDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? =
        if (store.uiStateHolder.value.effectiveParentRules.run { restricted && lockReplays } ||
            !ParentalGate.allowsVodCategory(replay.categoryName, store.uiStateHolder.value.effectiveParentRules) ||
            !ProfileController.allowsVodCategory(replay.categoryName, store.uiStateHolder.value.activeProfile) ||
            store.uiStateHolder.value.sources.none { it.id == replay.sourceId && it.enabled && it.includeSportsReplayVod } ||
            !SportsReplayFilter.isReplayItem(replay.categoryName, replay.title)
        ) null else withPlaybackSecrets(replay.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            StreamUrlResolver.resolveSportsReplayPlaybackAtDnsIndex(
                replay,
                state.sources.firstOrNull { it.id == replay.sourceId },
                secrets,
                state.defaultUserAgent,
                backupDnsIndex,
            ).copy(
                quota = quotaFor(state, replay.sourceId),
                preferredEngine = store.settings.resolveChannelPreferredEngine(replay.replayId, state),
            )
        }

    fun isChannelOrSourceCatchupCapable(channel: ChannelEntity, state: MainUiState = store.uiStateHolder.value): Boolean {
        if (channel.catchupDisabled) return false
        if (channel.hasCatchup || channel.catchupDays > 0 || channel.catchupSource.isNotBlank() || channel.catchupType.isNotBlank()) {
            return true
        }
        // P2-04: O(1) lookup via memoized catchupCapableSourceIds instead of scanning allEnabledChannels.
        return channel.sourceId in state.catchupCapableSourceIds
    }

    internal fun canOfferCatchup(channel: ChannelEntity, program: EpgProgramEntity, now: Long): Boolean {
        val rules = store.uiStateHolder.value.effectiveParentRules
        return !(rules.restricted && rules.lockReplays) &&
            com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(program.contentRating, rules) &&
            (StreamUrlResolver.isCatchupAvailable(channel, program, now) || isSyntheticCatchupEligible(channel, program, now))
    }

    internal fun isSyntheticCatchupEligible(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        nowEpochSec: Long,
        state: MainUiState = store.uiStateHolder.value,
    ): Boolean {
        if (!isChannelOrSourceCatchupCapable(channel, state)) return false
        val startSec = program.providerStartEpochSec()
        if (startSec <= 0L || program.startEpochSec >= nowEpochSec || startSec >= nowEpochSec) return false
        val maxDays = channel.catchupDays.takeIf { it > 0 } ?: 7
        val effectiveEnd = if (program.providerEndEpochSec() > startSec) program.providerEndEpochSec() else startSec + 3600L
        return (nowEpochSec - effectiveEnd) <= maxDays * 86_400L
    }

    fun resolveCatchupWithSyntheticFallbackAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        nowEpochSec: Long = store.storePlatform.currentTimeMs() / 1000L,
        backupDnsIndex: Int = 0,
        catchupOffsetMinutes: Int = 0,
        xtreamTimeshiftFormatOverride: String? = null,
    ): ResolvedPlaybackRequest? {
        if (channel.catchupDisabled) return null
        val state = store.uiStateHolder.value
        StreamUrlResolver.resolveCatchupPlaybackAtDnsIndex(
            channel = channel,
            program = program,
            source = source,
            secrets = secrets,
            globalDefaultUserAgent = state.defaultUserAgent,
            nowEpochSec = nowEpochSec,
            backupDnsIndex = backupDnsIndex,
            catchupOffsetMinutes = catchupOffsetMinutes,
            xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
        )?.let { return it }

        if (!isSyntheticCatchupEligible(channel, program, nowEpochSec, state)) return null
        val isXtream = source?.sourceType == SourceType.XTREAM.name ||
            channel.streamRef.startsWith("xtream:live:")
        val syntheticChannel = channel.copy(
            hasCatchup = true,
            catchupType = channel.catchupType.ifBlank { if (isXtream) "xc" else "shift" },
            catchupDays = channel.catchupDays.takeIf { it > 0 } ?: 7,
        )
        return if (program.endEpochSec > program.startEpochSec) {
            StreamUrlResolver.resolveCatchupPlaybackAtDnsIndex(
                channel = syntheticChannel,
                program = program,
                source = source,
                secrets = secrets,
                globalDefaultUserAgent = state.defaultUserAgent,
                nowEpochSec = nowEpochSec,
                backupDnsIndex = backupDnsIndex,
                catchupOffsetMinutes = catchupOffsetMinutes,
                xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
            )
        } else {
            StreamUrlResolver.resolveManualArchivePlaybackAtDnsIndex(
                channel = syntheticChannel,
                source = source,
                secrets = secrets,
                startEpochSec = program.providerStartEpochSec(),
                durationMinutes = 60,
                globalDefaultUserAgent = state.defaultUserAgent,
                nowEpochSec = nowEpochSec,
                backupDnsIndex = backupDnsIndex,
                catchupOffsetMinutes = catchupOffsetMinutes,
                xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
            )
        }
    }

    // ==================== GUIDE PREVIEW ====================

    private fun canRunGuidePreview(st: MainUiState): Boolean =
        store.hostLifecycle.isHostForeground &&
            !store.hostLifecycle.savedRecordingOpen &&
            // D-17 / AND-2: no live preview (audio, provider connection) behind the profile picker.
            !st.isProfileSelectionRequired &&
            !st.isProfilePickerVisible &&
            st.enabledModules.iptvLive &&
            !st.showOnboardingOverlay &&
            st.activeSection.supportsLiveChannelPreview &&
            !st.singlePlayer.isSinglePlayerOpen &&
            st.previewInGuide &&
            !st.cast.isConnectingOrConnected

    /** Keep restricted names out of UI state, including short-guide updates. */
    internal fun enforceBroadcastBlock(channelId: String) {
        if (store.uiStateHolder.value.guidePreviewChannelId == channelId) stopGuidePreview()
        val isTarget: (ActivePlaybackTarget?) -> Boolean = {
            it is ActivePlaybackTarget.LiveChannel && it.channel.channelId == channelId
        }
        if (isTarget(store.castBridge.pendingCastTarget)) store.castBridge.pendingCastTarget = null
        if (isTarget(store.castBridge.activeCastTarget)) store.castBridge.stopCastPlaybackIfMatches(isTarget)
        if (isTarget(store.activeTarget)) store.closeSinglePlayer(resumeGuidePreview = false)
        store.multiView.blockTilesForBroadcast(channelId)
    }

    internal fun checkActiveBroadcastRatings() {
        val state = store.uiStateHolder.value
        if (!state.effectiveParentRules.restricted) return
        val tiles = if (state.activeSection == NavSection.MULTI_VIEW) state.multiView.tileChannels else emptyList()
        val channels = listOfNotNull(
            (store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel,
            (store.castBridge.activeCastTarget as? ActivePlaybackTarget.LiveChannel)?.channel,
            (store.castBridge.pendingCastTarget as? ActivePlaybackTarget.LiveChannel)?.channel,
            state.guidePreviewChannelId?.let { store.catalogProjection.enabledChannelsById[it] },
        ).plus(tiles).distinctBy { it.channelId }
        if (channels.isEmpty()) return
        store.jobs.launchKeyed(store.parentScope, "activeLiveRatings", store.mainImmediate) {
            for (channel in channels) {
                val allowed = store.epgGuide.allowsCurrentBroadcast(channel)
                val current = store.uiStateHolder.value
                if (state.activeProfile.id != current.activeProfile.id ||
                    current.effectiveParentRules != state.effectiveParentRules) return@launchKeyed
                if (!allowed) enforceBroadcastBlock(channel.channelId)
            }
        }
    }

    // Serialize the final handoff to slot zero with cancellation. Hydration and EPG checks
    // stay outside the lock so a slow lookup cannot delay navigation.
    private val guidePreviewLock = SynchronizedObject()

    fun previewChannelInGuide(channel: ChannelEntity) {
        if (!canRunGuidePreview(store.uiStateHolder.value)) return
        val rawChannel = store.resolveAuthoritativeChannel(channel)
        if (!store.parentalSession.allowsChannelWithPrefs(channel) || !store.parentalSession.allowsChannelWithPrefs(rawChannel)) return
        val st = store.uiStateHolder.value
        if (st.guidePreviewChannelId == rawChannel.channelId) {
            val slot = store.slotState0Internal()
            // A failed live preview can still own slot zero when Retry is pressed.
            if (slot?.channelId == rawChannel.channelId &&
                (slot.status != SlotPlaybackStatus.ERROR || !slot.isLive || slot.isMultiView)
            ) return
        }
        store.jobs.cancel(ParentalSessionCoordinator.JOB_GUIDE_PREVIEW)
        if (rawChannel.streamRef.isEmpty() || st.effectiveParentRules.restricted) {
            val targetId = rawChannel.channelId
            store.jobs.launchKeyed(store.parentScope, ParentalSessionCoordinator.JOB_GUIDE_PREVIEW) {
                val hydrated = if (rawChannel.streamRef.isNotEmpty()) rawChannel else
                    withContext(store.ioDispatcher) { store.db.channelDao().getById(targetId) } ?: return@launchKeyed
                if (!store.epgGuide.allowsCurrentBroadcast(hydrated)) return@launchKeyed
                if (st.activeProfile.id != store.uiStateHolder.value.activeProfile.id ||
                    st.effectiveParentRules != store.uiStateHolder.value.effectiveParentRules) return@launchKeyed
                val cur = store.uiStateHolder.value
                if (!canRunGuidePreview(cur)) return@launchKeyed
                if (!store.parentalSession.allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs, cur.activeProfile)) return@launchKeyed
                synchronized(guidePreviewLock) {
                    ensureActive()
                    startGuidePreviewPlayback(hydrated)
                }
            }
            return
        }
        synchronized(guidePreviewLock) { startGuidePreviewPlayback(rawChannel) }
    }

    internal var lastFailedGuidePreviewChannelId: String? = null

    internal fun handleGuidePreviewFailure(channelId: String? = store.uiStateHolder.value.guidePreviewChannelId) {
        if (!channelId.isNullOrBlank()) {
            lastFailedGuidePreviewChannelId = channelId
        }
        stopGuidePreview()
    }

    private fun startGuidePreviewPlayback(channel: ChannelEntity) {
        val stNow = store.uiStateHolder.value
        if (!canRunGuidePreview(stNow) ||
            !store.parentalSession.allowsChannelWithPrefs(channel, stNow.parent, stNow.channelPrefs, stNow.activeProfile)
        ) {
            return
        }
        val req = liveRequest(channel) ?: run {
            lastFailedGuidePreviewChannelId = channel.channelId
            stopGuidePreview()
            return
        }
        lastFailedGuidePreviewChannelId = null
        store.uiStateHolder.update { it.copy(guidePreviewChannelId = channel.channelId) }
        // A synchronous observer can navigate during publication, cancelling this preview.
        val published = store.uiStateHolder.value
        if (published.guidePreviewChannelId != channel.channelId || !canRunGuidePreview(published)) return
        val cfg = store.currentEngineConfig(channel.channelId).copy(
            liveBufferProfile = LiveBufferProfile.FAST_ZAP,
            afrMode = AfrMode.OFF,
            liveBackBufferMs = 0,
            liveTimeshiftSec = 0,
        )
        dispatchSlot0Open(
            request = req,
            channelId = channel.channelId,
            isLive = true,
            playWhenReady = true,
            enableMediaSession = false,
            startWatchdog = false,
            desiredSpeed = 1.0f,
            engineConfigOverride = cfg,
            videoDecoderOverride = cfg.videoDecoderMode,
        )
    }

    fun stopGuidePreview(restoreDirectoryFocus: Boolean = false): Unit = synchronized(guidePreviewLock) {
        store.jobs.cancel(ParentalSessionCoordinator.JOB_GUIDE_PREVIEW)
        if (store.uiStateHolder.value.guidePreviewChannelId == null) return
        cancelPendingSlot0Open()
        store.uiStateHolder.update { cur ->
            val stoppedId = cur.guidePreviewChannelId
            val restoreDir = restoreDirectoryFocus &&
                cur.isTvDevice &&
                cur.activeSection in setOf(NavSection.TV_GUIDE, NavSection.FAVORITES, NavSection.ALL_CHANNELS)
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = if (restoreDir && !stoppedId.isNullOrBlank()) stoppedId else cur.lastReturnedChannelId,
                lastReturnedProgramStartSec = if (restoreDir) null else cur.lastReturnedProgramStartSec,
                pendingDirectoryFocusRestore = if (restoreDir) true else cur.pendingDirectoryFocusRestore,
                returnToDirectoryFocusSeq = if (restoreDir) cur.returnToDirectoryFocusSeq + 1 else cur.returnToDirectoryFocusSeq,
            )
        }
        if (!store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && store.uiStateHolder.value.activeSection != NavSection.MULTI_VIEW) {
            store.playbackEngine.releaseSlot(0)
        }
    }

    fun stopGuidePreviewIfMatchesInternal(predicate: (ChannelEntity?) -> Boolean) {
        val st = store.uiStateHolder.value
        val activeId = st.guidePreviewChannelId
        if (activeId == null && !store.jobs.isActive(ParentalSessionCoordinator.JOB_GUIDE_PREVIEW)) return
        val ch = activeId?.let { id ->
            store.catalogProjection.rawEnabledChannelsById[id] ?: st.allEnabledChannels.firstOrNull { it.channelId == id }
        }
        if (activeId == null || predicate(ch)) {
            stopGuidePreview()
        }
    }

    // ==================== LOCAL TARGET LIFECYCLE & LIVE/CATCHUP/REPLAY ====================

    fun prepareLocalPlaybackTargetChange(preservePromotedMultiView: Boolean = false) {
        store.deepLinks.cancelCatchupLookup()
        singlePlayerTargetSeq++
        pendingZapChannelId = null
        synchronized(guidePreviewLock) {
            store.jobs.cancel(ParentalSessionCoordinator.JOB_GUIDE_PREVIEW)
            cancelPendingSlot0Open()
        }
        persistActiveNonLiveProgress(includeJellyfin = false)
        nonLiveFinished = false
        soughtAfterEndMs = null
        zapPreviewShown = false
        activePlaybackOwnerProfileId = null
        mediaPipelines.stopActiveJellyfinSessionIfNeeded()
        store.jellyfin.cancelPendingJellyfinPlaybackPlan()
        store.jellyfin.cancelPendingEpisodeQueue()
        mediaPipelines.stopActivePlexSessionIfNeeded()
        store.plexController.cancelPendingPlaybackPlan()
        store.jellyfin.clearMediaSegments()
        activeOfflineDownload = null
        activePlexOfflineDownloadId = null
        activePlexOfflineDownloadProfileId = null
        store.castBridge.castToLocalHandoffJob?.cancel()
        store.castBridge.castToLocalHandoffJob = null
        store.jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)
        store.jobs.cancel(JOB_LIVE_CLOCK_RANGE_SYNC)
        store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
        cancelSlot0Recovery()
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        resetSessionTrackAndUpNextState()
        store.hostLifecycle.pausedByBackgroundStop = false
        store.hostLifecycle.pausedByAfrResync = false
        if (!preservePromotedMultiView) {
            promotedMultiViewSnapshot = null
        }
        store.releaseMultiViewPlayers()
        singleSessionTriedChannelIds.clear()
        accountRefusals.clear()
        singlePlayerBackupDnsIndex = 0
    }

    fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption> = emptyList(),
        activeFeedIdx: Int = 0,
        gameId: String? = null,
        originTeamKey: String? = null,
        guideProgramStartSec: Long? = null,
    ) = openChannelInSinglePlayerInternal(
        channel = channel,
        feedOptions = feedOptions,
        activeFeedIdx = activeFeedIdx,
        gameId = gameId,
        originTeamKey = originTeamKey,
        preservePromotedMultiView = false,
        guideProgramStartSec = guideProgramStartSec,
    )

    internal fun openChannelInSinglePlayerInternal(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption>,
        activeFeedIdx: Int,
        gameId: String?,
        originTeamKey: String?,
        preservePromotedMultiView: Boolean,
        guideProgramStartSec: Long? = null,
        preferredDnsIndex: Int = 0,
        fromZap: Boolean = false,
    ) {
        if (!fromZap) latencyProbe.cancelPress()
        store.deepLinks.cancelCatchupLookup()
        store.jobs.cancel("checkLiveTune")
        store.jobs.cancel("checkCatchupRating")
        val snapshot = store.uiStateHolder.value
        if (snapshot.isProfileSelectionRequired) return
        fun open() = openCheckedChannel(channel, feedOptions, activeFeedIdx, gameId, originTeamKey,
            preservePromotedMultiView, guideProgramStartSec, preferredDnsIndex)
        if (!snapshot.effectiveParentRules.restricted) return open()
        val sequence = singlePlayerTargetSeq
        store.jobs.launchKeyed(store.parentScope, "checkLiveTune", store.mainImmediate) {
            var checkSnapshot = store.uiStateHolder.value
            if (sequence != singlePlayerTargetSeq ||
                snapshot.activeProfile.id != checkSnapshot.activeProfile.id ||
                snapshot.effectiveParentRules != checkSnapshot.effectiveParentRules ||
                checkSnapshot.isProfileSelectionRequired
            ) {
                restoreActiveLiveOverlay()
                return@launchKeyed
            }
            var allowed = false
            var attempts = 0
            while (true) {
                allowed = store.epgGuide.allowsCurrentBroadcast(store.resolveAuthoritativeChannel(channel))
                val current = store.uiStateHolder.value
                if (sequence != singlePlayerTargetSeq ||
                    checkSnapshot.activeProfile.id != current.activeProfile.id ||
                    checkSnapshot.effectiveParentRules != current.effectiveParentRules ||
                    current.isProfileSelectionRequired
                ) {
                    restoreActiveLiveOverlay()
                    return@launchKeyed
                }
                if (checkSnapshot.catalogRevision == current.catalogRevision &&
                    checkSnapshot.channelPrefs == current.channelPrefs &&
                    checkSnapshot.sources == current.sources
                ) {
                    break
                }
                checkSnapshot = current
                if (++attempts >= 5) {
                    restoreActiveLiveOverlay()
                    return@launchKeyed
                }
            }
            if (allowed) open() else refuseLiveTune()
        }
    }

    private fun refuseLiveTune() {
        restoreActiveLiveOverlay()
        store.selectSection(NavSection.SETTINGS)
    }

    /**
     * A fast zap shows the next channel before it is tuned. When that channel does not open, show the channel
     * that is still playing again. A newer zap keeps its own preview.
     */
    private fun restoreActiveLiveOverlay() {
        if (pendingZapChannelId != null) return
        latencyProbe.cancelPress()
        if (!zapPreviewShown) return
        zapPreviewShown = false
        val st = store.uiStateHolder.value
        val activeId = st.singlePlayer.activeChannelId ?: return
        val channel = lookupEnabledChannelById(activeId)
            ?: (store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel?.takeIf { it.channelId == activeId }
            ?: return
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val nowProg = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[activeId].orEmpty(), nowSec).first
        val restoredTitle = store.catalogProjection.resolveDisplayChannelTitle(channel, st)
        val stillBuffering = store.slotState0Internal()?.status == SlotPlaybackStatus.BUFFERING
        store.uiStateHolder.update { cur ->
            if (!cur.singlePlayer.isSinglePlayerOpen || !cur.singlePlayer.isLiveStream || cur.singlePlayer.activeChannelId != activeId) {
                return@update cur
            }
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    title = restoredTitle,
                    subtitle = nowProg?.title.orEmpty(),
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramProviderStartSec = nowProg?.providerStartEpochSec(),
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    isBuffering = stillBuffering,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                ),
            )
        }
    }

    private fun openCheckedChannel(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption>,
        activeFeedIdx: Int,
        gameId: String?,
        originTeamKey: String?,
        preservePromotedMultiView: Boolean,
        guideProgramStartSec: Long?,
        preferredDnsIndex: Int,
    ) {
        // D-17: nothing (reminder auto-tune, host tune, restore) may start playback behind the mandatory picker.
        if (store.uiStateHolder.value.isProfileSelectionRequired) return
        if (store.uiStateHolder.value.sources.none { it.enabled && it.id == channel.sourceId }) {
            restoreActiveLiveOverlay()
            return store.showToast(store.str(VmStringKey.ERR_SOURCE_DISABLED))
        }
        val rawChannel = store.catalogProjection.enabledChannelsById[channel.channelId] ?: store.resolveAuthoritativeChannel(channel)
        if (!store.parentalSession.allowsChannelWithPrefs(rawChannel) || !store.parentalSession.allowsChannelWithPrefs(channel)) {
            return refuseLiveTune()
        }

        val stSnapshot = store.uiStateHolder.value
        val (resolvedFeedOptions, resolvedActiveFeedIdx) = if (feedOptions.isEmpty() && gameId == null) {
            val sourceTypeById = stSnapshot.sources.associate { it.id to it.sourceType }
            val explicitBackupId = stSnapshot.channelPrefs[rawChannel.channelId]?.backupChannelId?.trim().orEmpty()
            val explicitBackup = explicitBackupId.takeIf { it.isNotEmpty() }?.let { bId ->
                lookupEnabledChannelById(bId)
            }
            val canonKey = rawChannel.canonicalKey.trim()
            val raw = store.catalogProjection.catalogIndex
            val sameKeyPeers = store.catalogProjection.manualFeedGroups[canonKey]
                ?: raw.byFeedKey[canonKey].orEmpty()
            val normTitle = ParentalGate.normalizeTitleForMatch(rawChannel.title)
            val sameTitlePeers = if (normTitle.isNotEmpty()) raw.byNormTitle[normTitle].orEmpty() else emptyList()
            ChannelQualityPeerPolicy.buildLiveFeedOptions(
                current = rawChannel,
                sameKeyPeers = sameKeyPeers,
                sameTitlePeers = sameTitlePeers,
                explicitBackup = explicitBackup,
                sourceTypeBySourceId = sourceTypeById,
                healthTiers = store.feedHealthStore.healthSnapshot(),
                verifiedStats = stSnapshot.verifiedStreamStats,
                allowsChannel = { cand ->
                    stSnapshot.sources.any { it.enabled && it.id == cand.sourceId } &&
                        (cand.channelId == explicitBackupId || ChannelGrouping.allowsAutomaticPeer(
                            rawChannel,
                            store.catalogProjection.enabledChannelsById[cand.channelId] ?: cand,
                        )) &&
                        store.parentalSession.allowsChannelWithPrefs(cand, stSnapshot.parent, stSnapshot.channelPrefs)
                },
            )
        } else {
            feedOptions to activeFeedIdx
        }

        val liveTarget = ActivePlaybackTarget.LiveChannel(
            rawChannel,
            resolvedFeedOptions,
            resolvedActiveFeedIdx,
            gameId,
            originTeamKey,
        )
        val channelVariants = buildChannelStreamVariants(rawChannel, stSnapshot)
        val activeVariantId = channelVariants.firstOrNull { it.channelId == rawChannel.channelId }?.variantId
            ?: channelVariants.firstOrNull()?.variantId

        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val currentProgs = store.uiStateHolder.value.epgByChannelId[channel.channelId].orEmpty()
        val nowProg = EpgSelectionPolicy.selectCurrentAndNext(currentProgs, nowSec).first
        val effRulesForOpen = store.uiStateHolder.value.effectiveParentRules
        if (nowProg != null && !com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(nowProg.contentRating, effRulesForOpen)) {
            return refuseLiveTune()
        }
        if (tryRouteToCast(liveTarget, PlaybackConstants.TIME_UNSET)) return
        liveBackupOriginId = rawChannel.channelId
        val displayTitle = store.catalogProjection.resolveDisplayChannelTitle(rawChannel, store.uiStateHolder.value)
        val canStartOver = rawChannel.hasCatchup && nowProg != null &&
            StreamUrlResolver.isCatchupAvailable(rawChannel, nowProg, nowSec) &&
            !(effRulesForOpen.restricted && effRulesForOpen.lockReplays)

        beginLocalTargetTransition(
            target = liveTarget,
            ownerProfileId = stSnapshot.activeProfile.id,
            preservePromotedMultiView = preservePromotedMultiView,
            savedChannelId = channel.channelId,
        ) { cur ->
            val tuningFromGuidePlayer = cur.activeSection == NavSection.TV_GUIDE && cur.singlePlayer.isSinglePlayerOpen
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = if (tuningFromGuidePlayer) cur.lastReturnedChannelId else channel.channelId,
                lastReturnedProgramStartSec = if (tuningFromGuidePlayer) cur.lastReturnedProgramStartSec else guideProgramStartSec,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = preservePromotedMultiView && promotedMultiViewSnapshot != null,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = displayTitle,
                    subtitle = nowProg?.title.orEmpty(),
                    activeChannelId = channel.channelId,
                    activeSourceId = channel.sourceId,
                    isLiveStream = true,
                    isCatchupPlayback = false,
                    isReplayPlayback = false,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    canStartOverCurrentProgram = canStartOver,
                    feedOptions = resolvedFeedOptions,
                    activeFeedIndex = resolvedActiveFeedIdx,
                    gameId = gameId,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(channel.channelId, cur),
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramProviderStartSec = nowProg?.providerStartEpochSec(),
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    streamVariants = channelVariants,
                    activeStreamVariantId = activeVariantId,
                ),
            )
        }
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            val hydrateSeq = singlePlayerTargetSeq
            // P1-20: Track cold-cache channel hydration job in store.jobs.
            store.jobs.launchTracked(store.parentScope) {
                val hydrated = withContext(store.ioDispatcher) { store.db.channelDao().getById(targetId) }
                if (singlePlayerTargetSeq != hydrateSeq ||
                    store.uiStateHolder.value.singlePlayer.activeChannelId != targetId ||
                    !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen
                ) return@launchTracked
                if (hydrated == null) {
                    store.uiStateHolder.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = store.str(VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH),
                                errorCode = PlaybackErrorCode.UNAVAILABLE,
                            ),
                        )
                    }
                    return@launchTracked
                }
                if (!store.parentalSession.allowsChannelWithPrefs(hydrated)) {
                    closeSinglePlayer()
                    store.selectSection(NavSection.SETTINGS)
                    return@launchTracked
                }
                val hydratedTarget = ActivePlaybackTarget.LiveChannel(hydrated, resolvedFeedOptions, resolvedActiveFeedIdx, gameId, originTeamKey)
                store.activeTarget = hydratedTarget
                if (store.uiStateHolder.value.cast.isConnected) {
                    store.castBridge.requestCastForTarget(hydratedTarget)
                } else {
                    startChannelPlaybackAtDnsIndex(
                        channel = hydrated,
                        preferExtAudio = false,
                        forcedFormat = StreamFormat.AUTO,
                        backupDnsIndex = preferredDnsIndex,
                    )
                    if (nowProg == null) {
                        maybeFetchXtreamShortEpg(hydrated, preferredDnsIndex = preferredDnsIndex)
                    }
                }
            }
        } else {
            startChannelPlaybackAtDnsIndex(
                channel = rawChannel,
                preferExtAudio = false,
                forcedFormat = StreamFormat.AUTO,
                backupDnsIndex = preferredDnsIndex,
            )
            if (nowProg == null) {
                maybeFetchXtreamShortEpg(rawChannel, preferredDnsIndex = preferredDnsIndex)
            }
        }
    }

    fun openGameInSinglePlayer(
        game: GameEventItem,
        feedIndex: Int = 0,
        originTeamKey: String? = null,
    ) {
        val chosen = game.feeds.getOrNull(feedIndex) ?: game.feeds.firstOrNull()
        if (chosen == null) {
            openGameReplayIfAvailable(game, originTeamKey)
            return
        }
        val channel = lookupEnabledChannelById(chosen.channelId)
        if (channel == null) {
            store.showToast(store.str(VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH))
            return
        }
        openChannelInSinglePlayer(
            channel = channel,
            feedOptions = game.feeds,
            activeFeedIdx = feedIndex.coerceIn(0, game.feeds.lastIndex),
            gameId = game.gameId,
            originTeamKey = originTeamKey,
        )
    }

    fun openGameReplayIfAvailable(game: GameEventItem, originTeamKey: String? = null) {
        val replay = game.matchedReplay
        if (replay != null) {
            openSportsReplay(replay, game.gameId, originTeamKey)
            return
        }
        val cId = game.catchupChannelId
        val cProg = game.catchupProgram
        if (cId != null && cProg != null) {
            val ch = lookupEnabledChannelById(cId)
            if (ch != null) {
                openCatchupProgram(ch, cProg, game.gameId, originTeamKey)
                return
            }
        }
        store.showToast(store.str(VmStringKey.ERR_NO_LIVE_OR_REPLAY))
    }

    /**
     * Looks up what [channel] broadcast in an archive window and hands the strictest rating to [open]. Does nothing
     * when the player moved on or the profile changed meanwhile, and refuses when the guide could not be read.
     */
    private fun withArchiveRating(channel: ChannelEntity, startSec: Long, endSec: Long, open: (String) -> Unit) {
        store.deepLinks.cancelCatchupLookup()
        store.jobs.cancel("checkLiveTune")
        restoreActiveLiveOverlay()
        val sequence = singlePlayerTargetSeq
        val profileId = store.uiStateHolder.value.activeProfile.id
        store.jobs.launchKeyed(store.parentScope, "checkCatchupRating", store.mainImmediate) {
            val rating = runSuspendCatching { store.epgGuide.strictestBroadcastRating(channel, startSec, endSec) }.getOrNull()
            val current = store.uiStateHolder.value
            if (sequence != singlePlayerTargetSeq || current.activeProfile.id != profileId || current.isProfileSelectionRequired) {
                return@launchKeyed
            }
            if (rating == null) store.showToast(store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE)) else open(rating)
        }
    }

    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        handoff: com.dialbird.app.data.config.LiveHandoffBookmark? = null,
    ) {
        fun open(rated: EpgProgramEntity) =
            openCheckedCatchupProgram(channel, rated, gameId, originTeamKey, startOver, overrideStartPositionMs, handoff)
        val rules = store.uiStateHolder.value.effectiveParentRules
        // Placeholder and resumed programmes have no rating of their own. Look it up while unlocked too, so
        // that a later relock can judge what is playing.
        if (program.contentRating.isNotBlank() || !rules.enabled || (rules.restricted && rules.lockReplays)) return open(program)
        val endSec = program.endEpochSec.takeIf { it > program.startEpochSec } ?: (program.startEpochSec + 3_600L)
        withArchiveRating(store.resolveAuthoritativeChannel(channel), program.startEpochSec, endSec) { rating ->
            open(program.withContentRating(rating))
        }
    }

    private fun openCheckedCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String?,
        originTeamKey: String?,
        startOver: Boolean,
        overrideStartPositionMs: Long,
        handoff: com.dialbird.app.data.config.LiveHandoffBookmark?,
    ) {
        if (store.uiStateHolder.value.sources.none { it.enabled && it.id == channel.sourceId }) {
            return store.showToast(store.str(VmStringKey.ERR_SOURCE_DISABLED))
        }
        val rawChannel = store.resolveAuthoritativeChannel(channel)
        val catchupRules = store.uiStateHolder.value.effectiveParentRules
        if (!store.parentalSession.allowsChannelWithPrefs(rawChannel) ||
            !store.parentalSession.allowsChannelWithPrefs(channel) ||
            catchupRules.run { restricted && lockReplays } ||
            !com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(program.contentRating, catchupRules)
        ) return store.selectSection(NavSection.SETTINGS)
        val nowCatchupEpochSec = store.storePlatform.currentTimeMs() / 1000L
        val directAvailable = StreamUrlResolver.isCatchupAvailable(rawChannel, program, nowCatchupEpochSec)
        val syntheticAvailable = !directAvailable && isSyntheticCatchupEligible(rawChannel, program, nowCatchupEpochSec)
        if (!directAvailable && !syntheticAvailable) {
            store.showToast(
                if (rawChannel.hasCatchup) store.str(VmStringKey.ERR_PROGRAM_OUTSIDE_CATCHUP)
                else store.str(VmStringKey.ERR_CATCHUP_UNAVAILABLE_ON, channel.title),
            )
            return
        }

        val progressKey = catchupProgressKey(rawChannel.channelId, program)
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                applyRewindOnResume(overrideStartPositionMs)
            else -> resolveResumablePositionMs(progressKey)
        }
        val nextCatchup = UpNextPlaybackPolicy.findNextCatchupProgram(
            channelPrograms = store.uiStateHolder.value.epgByChannelId[rawChannel.channelId].orEmpty(),
            current = program,
            nowEpochSec = nowCatchupEpochSec,
            isCatchupAvailable = { cand ->
                canOfferCatchup(rawChannel, cand, nowCatchupEpochSec)
            },
        )
        val catchupTarget = ActivePlaybackTarget.CatchupProgram(
            channel = rawChannel,
            program = program,
            gameId = gameId,
            originTeamKey = originTeamKey,
            nextProgram = nextCatchup,
            isManualArchive = syntheticAvailable && program.endEpochSec <= program.startEpochSec,
            manualStartEpochSec = if (syntheticAvailable && program.endEpochSec <= program.startEpochSec) program.providerStartEpochSec() else 0L,
            manualDurationMinutes = if (syntheticAvailable && program.endEpochSec <= program.startEpochSec) 60 else 0,
        )
        pendingCastHandoff = handoff?.let { catchupTarget to it }
        if (tryRouteToCast(catchupTarget, resumePosMs)) return
        pendingCastHandoff = null

        val displayTitle = store.catalogProjection.resolveDisplayChannelTitle(channel, store.uiStateHolder.value)
        beginLocalTargetTransition(
            target = catchupTarget,
            ownerProfileId = store.uiStateHolder.value.activeProfile.id,
        ) { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = channel.channelId,
                lastReturnedProgramStartSec = program.startEpochSec,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = program.title,
                    subtitle = store.str(VmStringKey.PLAYER_CATCHUP_SUBTITLE, displayTitle),
                    activeChannelId = channel.channelId,
                    activeSourceId = channel.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = true,
                    isReplayPlayback = false,
                    hasNextEpisode = nextCatchup != null,
                    nextEpisodeTitle = nextCatchup?.title.orEmpty(),
                    upNextIsCatchup = nextCatchup != null,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(rawChannel.channelId, cur),
                    currentProgramTitle = program.title,
                    currentProgramStartSec = program.startEpochSec,
                    currentProgramProviderStartSec = program.providerStartEpochSec(),
                    currentProgramEndSec = program.endEpochSec,
                ),
            )
        }
        pendingLiveHandoff = handoff?.let { singlePlayerTargetSeq to it }
        if (nextCatchup == null && !catchupTarget.isManualArchive && program.endEpochSec < nowCatchupEpochSec) {
            val targetSeq = singlePlayerTargetSeq
            store.jobs.launchKeyed(store.parentScope, "nextCatchupWindow", store.mainImmediate) {
                val rows = runSuspendCatching {
                    store.epgGuide.loadProgramsForWindow(
                        listOf(rawChannel), program.endEpochSec, minOf(program.endEpochSec + 6 * 3600L, nowCatchupEpochSec),
                    )
                }.getOrNull()?.get(rawChannel.channelId) ?: return@launchKeyed
                val active = store.activeTarget as? ActivePlaybackTarget.CatchupProgram ?: return@launchKeyed
                if (singlePlayerTargetSeq != targetSeq || active.program != program ||
                    active.channel.channelId != rawChannel.channelId || !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen
                ) return@launchKeyed
                val now = store.storePlatform.currentTimeMs() / 1000L
                val next = UpNextPlaybackPolicy.findNextCatchupProgram(rows, program, now) {
                    canOfferCatchup(active.channel, it, now)
                } ?: return@launchKeyed
                store.activeTarget = active.copy(nextProgram = next)
                store.uiStateHolder.update {
                    it.copy(singlePlayer = it.singlePlayer.copy(
                        hasNextEpisode = true, nextEpisodeTitle = next.title, upNextIsCatchup = true,
                    ))
                }
            }
        }
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            val hydrateSeq = singlePlayerTargetSeq
            // P1-20: Track hydration job and preserve isManualArchive/manualStartEpochSec/manualDurationMinutes.
            store.jobs.launchTracked(store.parentScope) {
                val hydrated = withContext(store.ioDispatcher) { store.db.channelDao().getById(targetId) }
                if (singlePlayerTargetSeq != hydrateSeq ||
                    store.uiStateHolder.value.singlePlayer.activeChannelId != targetId ||
                    !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen
                ) return@launchTracked
                if (hydrated == null) {
                    store.uiStateHolder.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE),
                                errorCode = PlaybackErrorCode.UNAVAILABLE,
                            ),
                        )
                    }
                    return@launchTracked
                }
                if (!store.parentalSession.allowsChannelWithPrefs(hydrated) ||
                    store.uiStateHolder.value.effectiveParentRules.run { restricted && lockReplays }
                ) {
                    closeSinglePlayer()
                    store.selectSection(NavSection.SETTINGS)
                    return@launchTracked
                }
                val current = store.activeTarget as? ActivePlaybackTarget.CatchupProgram ?: return@launchTracked
                store.activeTarget = current.copy(channel = hydrated)
                startCatchupPlayback(
                    channel = hydrated,
                    program = program,
                    preferExtAudio = false,
                    forcedFormat = StreamFormat.AUTO,
                    useBackupDns = false,
                    resume = false,
                    initialStartPositionMs = resumePosMs,
                )
            }
        } else {
            startCatchupPlayback(
                channel = rawChannel,
                program = program,
                preferExtAudio = false,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resume = false,
                initialStartPositionMs = resumePosMs,
            )
        }
    }

    fun playManualCatchup(
        channel: ChannelEntity,
        startEpochSec: Long,
        durationMinutes: Int = 120,
    ) {
        val st = store.uiStateHolder.value
        val source = st.sources.firstOrNull { it.enabled && it.id == channel.sourceId }
            ?: return store.showToast(store.str(VmStringKey.ERR_SOURCE_DISABLED))
        val rawChannel = store.resolveAuthoritativeChannel(channel)
        if (!store.parentalSession.allowsChannelWithPrefs(rawChannel) ||
            !store.parentalSession.allowsChannelWithPrefs(channel) ||
            (st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays)
        ) {
            return store.selectSection(NavSection.SETTINGS)
        }
        if (!rawChannel.hasCatchup) {
            store.showToast(store.str(VmStringKey.ERR_CATCHUP_UNAVAILABLE_ON, store.catalogProjection.resolveDisplayChannelTitle(rawChannel, st)))
            return
        }
        // P1-20: Hydrate cold-cache channels with blank streamRef from Room before resolving manual archive URL.
        if (rawChannel.streamRef.isBlank()) {
            val targetId = rawChannel.channelId
            val expectedProfileId = st.activeProfile.id
            val hydrateSeq = singlePlayerTargetSeq
            store.jobs.launchTracked(store.parentScope) {
                val hydrated = withContext(store.ioDispatcher) { store.db.channelDao().getById(targetId) }
                val latest = store.uiStateHolder.value
                if (latest.activeProfile.id != expectedProfileId || singlePlayerTargetSeq != hydrateSeq) return@launchTracked
                val latestSource = latest.sources.firstOrNull { it.enabled && it.id == targetId.let { hydrated?.sourceId ?: channel.sourceId } }
                if (hydrated == null || hydrated.streamRef.isBlank() || latestSource == null) {
                    store.showToast(store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE))
                    return@launchTracked
                }
                if (!store.parentalSession.allowsChannelWithPrefs(hydrated) ||
                    (latest.effectiveParentRules.restricted && latest.effectiveParentRules.lockReplays)
                ) {
                    store.selectSection(NavSection.SETTINGS)
                    return@launchTracked
                }
                playManualCatchupResolved(hydrated, latestSource, startEpochSec, durationMinutes)
            }
            return
        }
        playManualCatchupResolved(rawChannel, source, startEpochSec, durationMinutes)
    }

    private fun playManualCatchupResolved(
        rawChannel: ChannelEntity,
        source: PlaylistSourceEntity,
        startEpochSec: Long,
        durationMinutes: Int,
    ) {
        val st = store.uiStateHolder.value
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val clampedDuration = durationMinutes.coerceIn(1, 720)
        val clampedStart = startEpochSec.coerceIn(1L, (nowSec - 60L).coerceAtLeast(1L))
        val secrets = withPlaybackSecrets(rawChannel.sourceId, preparingSinglePlayer = false) { it } ?: return
        val probeReq = StreamUrlResolver.resolveManualArchivePlayback(
            channel = rawChannel,
            source = source,
            secrets = secrets,
            startEpochSec = clampedStart,
            durationMinutes = clampedDuration,
            globalDefaultUserAgent = st.defaultUserAgent,
            nowEpochSec = nowSec,
            useBackupDns = false,
            catchupOffsetMinutes = st.sourceCatchupOffsets[rawChannel.sourceId] ?: 0,
        )
        if (probeReq == null) {
            store.showToast(store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE))
            return
        }

        val endSec = (clampedStart + clampedDuration.toLong() * 60L).coerceAtMost(nowSec).coerceAtLeast(clampedStart + 60L)
        withArchiveRating(rawChannel, clampedStart, endSec) { rating ->
            openManualArchive(rawChannel, clampedStart, endSec, clampedDuration, rating)
        }
    }

    private fun openManualArchive(
        rawChannel: ChannelEntity,
        clampedStart: Long,
        endSec: Long,
        clampedDuration: Int,
        contentRating: String,
    ) {
        val st = store.uiStateHolder.value
        if (st.sources.none { it.enabled && it.id == rawChannel.sourceId }) {
            return store.showToast(store.str(VmStringKey.ERR_SOURCE_DISABLED))
        }
        if (!store.parentalSession.allowsChannelWithPrefs(rawChannel) ||
            st.effectiveParentRules.run { restricted && lockReplays } ||
            !ParentalGate.allowsEpgProgramRating(contentRating, st.effectiveParentRules)
        ) {
            return store.selectSection(NavSection.SETTINGS)
        }
        val displayTitle = store.catalogProjection.resolveDisplayChannelTitle(rawChannel, st)
        val syntheticProgram = EpgProgramEntity(
            id = 0L,
            sourceId = rawChannel.sourceId,
            tvgIdLower = "__manual_archive__",
            startEpochSec = clampedStart,
            endEpochSec = endSec,
            title = store.str(VmStringKey.PLAYER_MANUAL_ARCHIVE_TITLE, displayTitle),
            subtitle = store.str(VmStringKey.PLAYER_MANUAL_CATCHUP_SUBTITLE),
            category = store.str(VmStringKey.PLAYER_MANUAL_ARCHIVE_CATEGORY),
            contentRating = contentRating,
        )
        val catchupTarget = ActivePlaybackTarget.CatchupProgram(
            channel = rawChannel,
            program = syntheticProgram,
            gameId = null,
            originTeamKey = null,
            isManualArchive = true,
            manualStartEpochSec = clampedStart,
            manualDurationMinutes = clampedDuration,
        )
        if (tryRouteToCast(catchupTarget, PlaybackConstants.TIME_UNSET)) return

        beginLocalTargetTransition(
            target = catchupTarget,
            ownerProfileId = store.uiStateHolder.value.activeProfile.id,
        ) { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = rawChannel.channelId,
                lastReturnedProgramStartSec = clampedStart,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = syntheticProgram.title,
                    subtitle = store.str(VmStringKey.PLAYER_CATCHUP_SUBTITLE, displayTitle),
                    activeChannelId = rawChannel.channelId,
                    activeSourceId = rawChannel.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = true,
                    isReplayPlayback = false,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(rawChannel.channelId, cur),
                    currentProgramTitle = syntheticProgram.title,
                    currentProgramStartSec = clampedStart,
                    currentProgramEndSec = endSec,
                ),
            )
        }
        startCatchupPlayback(
            channel = rawChannel,
            program = syntheticProgram,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            initialStartPositionMs = PlaybackConstants.TIME_UNSET,
        )
    }

    fun playSyntheticCatchup(
        channel: ChannelEntity,
        program: EpgProgramEntity? = null,
        startEpochSec: Long = (store.storePlatform.currentTimeMs() / 1000L) - 3600L,
        durationMinutes: Int = 60,
    ) {
        val effProg = program ?: EpgProgramEntity(
            sourceId = channel.sourceId,
            tvgIdLower = channel.tvgIdLower,
            startEpochSec = startEpochSec,
            endEpochSec = startEpochSec + durationMinutes.coerceIn(1, 720) * 60L,
            title = store.catalogProjection.resolveDisplayChannelTitle(channel, store.uiStateHolder.value),
        )
        openCatchupProgram(channel = channel, program = effProg)
    }

    fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) {
        val st = store.uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if ((effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodCategory(replay.categoryName, effRules) ||
            !ProfileController.allowsVodCategory(replay.categoryName, st.activeProfile)
        ) {
            return store.selectSection(NavSection.SETTINGS)
        }
        if (st.isProfileSelectionRequired) return
        val validatedReq = replayRequestAtDnsIndex(replay, backupDnsIndex = 0, preparingSinglePlayer = false)
        if (validatedReq == null) {
            if (st.sources.none { it.id == replay.sourceId && it.enabled && it.includeSportsReplayVod } ||
                !SportsReplayFilter.isReplayItem(replay.categoryName, replay.title)
            ) {
                store.showToast(store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE))
            }
            return
        }
        val progressKey = PlaybackProgressEntity.buildKey("replay", replay.replayId)
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                applyRewindOnResume(overrideStartPositionMs)
            else -> resolveResumablePositionMs(progressKey)
        }
        val replayTarget = ActivePlaybackTarget.ReplayVod(replay, gameId, originTeamKey)
        if (tryRouteToCast(replayTarget, resumePosMs)) return

        beginLocalTargetTransition(
            target = replayTarget,
            ownerProfileId = st.activeProfile.id,
        ) { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = replay.title,
                    subtitle = store.str(VmStringKey.PLAYER_REPLAY_SUBTITLE, replay.categoryName),
                    activeChannelId = replay.replayId,
                    activeSourceId = replay.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = true,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(replay.replayId, cur),
                ),
            )
        }
        startReplayPlayback(
            replay = replay,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            initialStartPositionMs = resumePosMs,
        )
    }

    fun startOverCurrentProgram() {
        val state = store.uiStateHolder.value
        val sp = state.singlePlayer
        if (!sp.isSinglePlayerOpen) return
        val liveTarget = store.activeTarget as? ActivePlaybackTarget.LiveChannel
        val catchupTarget = store.activeTarget as? ActivePlaybackTarget.CatchupProgram
        if (catchupTarget != null) {
            openCatchupProgram(
                channel = catchupTarget.channel,
                program = catchupTarget.program,
                gameId = catchupTarget.gameId,
                originTeamKey = catchupTarget.originTeamKey,
                startOver = true,
            )
            return
        }
        val channel = liveTarget?.channel
            ?: sp.activeChannelId?.let(::lookupEnabledChannelById)
            ?: return
        if (state.effectiveParentRules.run { restricted && lockReplays }) {
            store.showToast(store.str(VmStringKey.ERR_START_OVER_PARENTAL))
            return
        }
        if (!channel.hasCatchup) {
            store.showToast(store.str(VmStringKey.ERR_START_OVER_UNSUPPORTED, sp.title))
            return
        }
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val cached = EpgSelectionPolicy.selectCurrentAndNext(
            state.epgByChannelId[channel.channelId].orEmpty(),
            nowSec,
        ).first
        if (cached != null &&
            StreamUrlResolver.isCatchupAvailable(channel, cached, nowSec) &&
            com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(cached.contentRating, state.effectiveParentRules)
        ) {
            openCatchupProgram(
                channel = channel,
                program = cached,
                gameId = sp.gameId,
                originTeamKey = state.lastReturnedTeamKey,
                startOver = true,
            )
            return
        }
        val startSeq = singlePlayerTargetSeq
        // P1-20: Track start-over EPG lookup in store.jobs.
        store.jobs.launchTracked(store.parentScope) {
            val programs = store.epgGuide.loadChannelCatchupPrograms(channel)
            if (singlePlayerTargetSeq != startSeq ||
                !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen ||
                store.uiStateHolder.value.singlePlayer.activeChannelId != channel.channelId ||
                !store.parentalSession.allowsChannelWithPrefs(channel)
            ) {
                return@launchTracked
            }
            val now = store.storePlatform.currentTimeMs() / 1000L
            val currentProg = EpgSelectionPolicy.selectCurrentAndNext(programs, now).first
            if (currentProg != null &&
                StreamUrlResolver.isCatchupAvailable(channel, currentProg, now) &&
                com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(currentProg.contentRating, store.uiStateHolder.value.effectiveParentRules)
            ) {
                openCatchupProgram(
                    channel = channel,
                    program = currentProg,
                    gameId = sp.gameId,
                    originTeamKey = store.uiStateHolder.value.lastReturnedTeamKey,
                    startOver = true,
                )
            } else {
                store.showToast(store.str(VmStringKey.ERR_START_OVER_NO_PROGRAM))
            }
        }
    }

    // ==================== WATCH PROGRESS & RESUME (delegated to SinglePlaybackProgressDelegate) ====================

    internal fun catchupProgressKey(channelId: String, program: EpgProgramEntity): String =
        progress.catchupProgressKey(channelId, program)

    fun hasReachedWatchedThreshold(
        positionMs: Long,
        durationMs: Long,
        thresholdPercent: Int = store.uiStateHolder.value.watchedThresholdPercent,
    ): Boolean = progress.hasReachedWatchedThreshold(positionMs, durationMs, thresholdPercent)

    fun applyRewindOnResume(
        resumePositionMs: Long,
        rewindSec: Int = store.uiStateHolder.value.rewindOnResumeSec,
    ): Long = progress.applyRewindOnResume(resumePositionMs, rewindSec)

    fun resolveResumablePositionMs(itemKey: String): Long =
        progress.resolveResumablePositionMs(itemKey)

    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? =
        progress.getSavedWatchProgress(itemType, itemId)

    fun saveRecordingWatchProgress(
        recording: Recording,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
        profileId: String = store.uiStateHolder.value.activeProfile.id,
    ) = progress.saveRecordingWatchProgress(recording, positionMs, durationMs, partIndex, partPositionMs, isLastPart, profileId)

    fun recordExternalWatchProgress(
        profileId: String,
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean,
        legacyKey: String? = null,
    ) = progress.recordExternalWatchProgress(
        profileId, itemType, itemId, title, channelId, positionMs, durationMs, completed, legacyKey,
    )

    suspend fun awaitPendingWatchProgressWrites() = progress.awaitPendingWatchProgressWrites()

    fun clearWatchProgress(itemKey: String, profileId: String = store.uiStateHolder.value.activeProfile.id) =
        progress.clearWatchProgress(itemKey, profileId)

    fun canPromoteHomeResume(item: PlaybackProgressEntity): Boolean =
        progress.canPromoteHomeResume(item)

    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean = false) =
        progress.openContinueWatchingItem(item, startOver)

    fun saveWatchProgressInternal(
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
        profileId: String = store.uiStateHolder.value.activeProfile.id,
    ) = progress.saveWatchProgressInternal(
        itemType, itemId, title, channelId, positionMs, durationMs, partIndex, partPositionMs, isLastPart, profileId,
    )

    fun persistActiveNonLiveProgress(includeJellyfin: Boolean = true) =
        progress.persistActiveNonLiveProgress(includeJellyfin)

    fun persistCurrentNonLiveProgress(
        markCompleted: Boolean = false,
        includeJellyfin: Boolean = true,
        profileIdOverride: String? = null,
    ) = progress.persistCurrentNonLiveProgress(markCompleted, includeJellyfin, profileIdOverride)

    fun startWatchProgressTracker() = progress.startWatchProgressTracker()
    internal fun maybeFetchXtreamShortEpg(channel: ChannelEntity, preferredDnsIndex: Int = singlePlayerBackupDnsIndex) {
        if (!channel.streamRef.startsWith("xtream:live:")) return
        val initialSnap = store.uiStateHolder.value
        if (!initialSnap.enabledModules.iptvLive) return
        val source = initialSnap.sources.firstOrNull { it.id == channel.sourceId && it.enabled } ?: return
        if (source.sourceType != SourceType.XTREAM.name) return
        val streamId = channel.streamRef.removePrefix("xtream:live:").substringBefore('.').trim()
        if (streamId.isEmpty()) return
        val nowMs = store.storePlatform.elapsedRealtimeMs()
        synchronized(shortEpgLock) {
            val prev = shortEpgLastFetchMs[channel.channelId]
            if (prev != null && (nowMs - prev) < 15 * 60_000L) return
            shortEpgLastFetchMs.remove(channel.channelId)
            if (shortEpgLastFetchMs.size >= 64) {
                shortEpgLastFetchMs.keys.firstOrNull()?.let { shortEpgLastFetchMs.remove(it) }
            }
            shortEpgLastFetchMs[channel.channelId] = nowMs - (14 * 60_000L)
        }
        val expectedProfileId = initialSnap.activeProfile.id
        val expectedEpgGen = store.epgGuide.epgIndexGen.get()
        val ua = source.userAgent.ifBlank { initialSnap.defaultUserAgent }
        val targetTvgLower = channel.tvgIdLower.ifBlank { "xtream:$streamId" }
        val resolvedPreferredDns = preferredDnsIndex.coerceAtLeast(0)
        // P1-20: Track short-EPG fetch in store.jobs.
        store.jobs.launchTracked(store.parentScope) {
            val programs = withContext(store.ioDispatcher) {
                runSuspendCatching {
                    val secrets = store.secretStore.getSecrets(source.id)
                    if (secrets.xtreamUsername.isBlank() || StreamUrlResolver.resolveXtreamBaseCandidates(secrets).isEmpty()) {
                        return@runSuspendCatching emptyList()
                    }
                    val fetched = SyncRequests.run {
                        store.shortEpgXtreamClient.fetchShortEpgWithFailoverAsync(
                            sourceId = source.id,
                            secrets = secrets,
                            streamId = streamId,
                            userAgent = ua,
                            preferredDnsIndex = resolvedPreferredDns,
                            serverTimezone = source.serverTimezone,
                        )
                    }
                    val normalized = fetched.map { prog ->
                        if (prog.tvgIdLower == targetTvgLower) prog else prog.copy(tvgIdLower = targetTvgLower)
                    }
                    if (normalized.isNotEmpty() && channel.tvgIdLower.isNotBlank()) {
                        runSuspendCatching { store.db.epgProgramDao().insertNonOverlappingBatch(normalized) }
                        store.epgGuide.invalidateSearchSupply()
                    }
                    normalized
                }.getOrDefault(emptyList())
            }
            if (programs.isEmpty()) return@launchTracked
            val postSnap = store.uiStateHolder.value
            if (store.epgGuide.epgIndexGen.get() != expectedEpgGen ||
                postSnap.activeProfile.id != expectedProfileId ||
                !postSnap.enabledModules.iptvLive
            ) {
                return@launchTracked
            }
            synchronized(shortEpgLock) {
                shortEpgLastFetchMs.remove(channel.channelId)
                if (shortEpgLastFetchMs.size >= 64) {
                    shortEpgLastFetchMs.keys.firstOrNull()?.let { shortEpgLastFetchMs.remove(it) }
                }
                shortEpgLastFetchMs[channel.channelId] = store.storePlatform.elapsedRealtimeMs()
            }
            val nowSec = store.storePlatform.currentTimeMs() / 1000L
            val offsetSec = (source.epgOffsetMinutes.coerceIn(-720, 720) +
                (postSnap.channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0).coerceIn(-720, 720) +
                channel.tvgShiftMinutes.coerceIn(-1440, 1440)) * 60L
            val shifted = if (offsetSec == 0L) programs else programs.map { p -> p.withDisplayOffsetSeconds(offsetSec) }
            val rules = store.uiStateHolder.value.effectiveParentRules
            val allowed = shifted.filter { ParentalGate.allowsEpgProgramRating(it.contentRating, rules) }
            if (shifted.any { it.startEpochSec <= nowSec && it.endEpochSec > nowSec && it !in allowed } &&
                store.epgGuide.epgIndexGen.get() == expectedEpgGen && store.uiStateHolder.value.activeProfile.id == expectedProfileId
            ) enforceBroadcastBlock(channel.channelId)
            val nowProg = EpgSelectionPolicy.selectCurrentAndNext(allowed, nowSec).first
            store.uiStateHolder.update { cur ->
                if (store.epgGuide.epgIndexGen.get() != expectedEpgGen ||
                    cur.activeProfile.id != expectedProfileId ||
                    !cur.enabledModules.iptvLive ||
                    !store.parentalSession.allowsChannelWithPrefs(channel, cur.parent, cur.channelPrefs, cur.activeProfile)
                ) {
                    return@update cur
                }
                if (cur.effectiveParentRules != rules) return@update cur
                val mergedEpg = cur.epgByChannelId + (channel.channelId to allowed)
                val sp = cur.singlePlayer
                val nextSp = if (sp.isSinglePlayerOpen && sp.isLiveStream && sp.activeChannelId == channel.channelId && sp.currentProgramTitle.isBlank() && nowProg != null) {
                    val canStartOver = channel.hasCatchup &&
                        StreamUrlResolver.isCatchupAvailable(channel, nowProg, nowSec) &&
                        !(cur.effectiveParentRules.restricted && cur.effectiveParentRules.lockReplays)
                    sp.copy(
                        subtitle = nowProg.title,
                        currentProgramTitle = nowProg.title,
                        currentProgramStartSec = nowProg.startEpochSec,
                        currentProgramProviderStartSec = nowProg.providerStartEpochSec(),
                        currentProgramEndSec = nowProg.endEpochSec,
                        canStartOverCurrentProgram = canStartOver,
                    )
                } else {
                    sp
                }
                cur.copy(epgByChannelId = mergedEpg, singlePlayer = nextSp)
            }
        }
    }

    // ==================== STREAM STARTERS ====================

    fun startChannelPlayback(
        channel: ChannelEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        playWhenReady: Boolean = true,
        overrideUrl: String? = null,
        preserveTrackOverrides: Boolean = false,
    ) = startChannelPlaybackAtDnsIndex(
        channel = channel,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        playWhenReady = playWhenReady,
        overrideUrl = overrideUrl,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    fun startChannelPlaybackAtDnsIndex(
        channel: ChannelEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        playWhenReady: Boolean = true,
        overrideUrl: String? = null,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!store.hostLifecycle.isHostForeground && !store.hostLifecycle.backgroundLiveAudioActive) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        slot0ActiveSourceId = channel.sourceId
        val baseReq = liveRequestAtDnsIndex(channel, backupDnsIndex, preparingSinglePlayer = true)
        // A tuner gives a new address each time it is opened, in a format the server chooses.
        val isTuner = baseReq?.url?.startsWith(StreamUrlResolver.JELLYFIN_LIVE_SCHEME) == true
        val keptUrl = overrideUrl?.takeIf { it.isNotBlank() && !isTuner }
        val cached = if (baseReq != null && channel.drmScheme.isBlank()) {
            store.streamFormatHintCache.get(channel.channelId)?.takeIf { it.sourceId == channel.sourceId }
        } else null
        val hint = cached?.takeIf {
            !isTuner && it.format != StreamFormat.AUTO && forcedFormat == StreamFormat.AUTO && keptUrl == null
        }
        val hintedEngine = cached?.engine?.takeIf {
            it != PlaybackEnginePreference.AUTO && baseReq?.preferredEngine == PlaybackEnginePreference.AUTO
        }
        val effFormat = if (isTuner) StreamFormat.AUTO else hint?.format ?: forcedFormat
        val hintedAltUrl = if (hint?.flipXtreamUrl == true && baseReq != null) {
            StreamUrlResolver.alternateXtreamLiveUrl(baseReq.url)
        } else null
        if (hint != null || hintedEngine != null) {
            slot0UsedFormatHintChannelId = channel.channelId
        }
        if (keptUrl == null) slot0FormatFlipUsedAltUrl = !hintedAltUrl.isNullOrBlank()
        val req = when {
            baseReq != null && keptUrl != null -> baseReq.copy(url = keptUrl)
            baseReq != null && !hintedAltUrl.isNullOrBlank() -> baseReq.copy(url = hintedAltUrl)
            else -> baseReq
        }?.let { if (hintedEngine != null) it.copy(preferredEngine = hintedEngine) else it }
        if (req == null) {
            stopStaleSlot0(channel.channelId, isLive = true)
            store.uiStateHolder.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: store.str(VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    ),
                )
            }
            return
        }
        dispatchSlot0Open(
            request = req,
            channelId = channel.channelId,
            isLive = true,
            forcedFormat = effFormat,
            playWhenReady = playWhenReady,
            preserveTrackOverrides = preserveTrackOverrides,
            preferExtAudio = preferExtAudio,
            backupDnsAttempted = backupDnsIndex > 0,
        )
        if (backupDnsIndex > 0 && store.uiStateHolder.value.singlePlayer.currentProgramTitle.isBlank()) {
            maybeFetchXtreamShortEpg(channel, preferredDnsIndex = backupDnsIndex)
        }
    }

    fun startCatchupPlayback(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) = startCatchupPlaybackAtDnsIndex(
        channel = channel,
        program = program,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        resume = resume,
        resumePlayback = resumePlayback,
        initialStartPositionMs = initialStartPositionMs,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    fun startCatchupPlaybackAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
        xtreamTimeshiftFormatOverride: String? = null,
    ) {
        if (!store.hostLifecycle.isHostForeground) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        slot0ActiveCatchupSourceId = channel.sourceId
        if (xtreamTimeshiftFormatOverride != null) {
            slot0ActiveCatchupFormat = xtreamTimeshiftFormatOverride
        }
        val prevState = store.slotState0Internal()?.takeIf { resume && !it.isLive && it.channelId == channel.channelId }
        val prevPos = if (prevState != null && store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L }
        } else null
        val startPosition = prevPos ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: prevState?.takeIf { it.hasMediaItem }?.playWhenReady ?: true
        val req = archiveRequestAtDnsIndex(
            channel = channel,
            program = program,
            backupDnsIndex = backupDnsIndex,
            preparingSinglePlayer = true,
            xtreamTimeshiftFormatOverride = xtreamTimeshiftFormatOverride,
        )
        if (req == null) {
            stopStaleSlot0(channel.channelId, isLive = false)
            store.uiStateHolder.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    ),
                )
            }
            return
        }
        dispatchSlot0Open(
            request = req,
            channelId = channel.channelId,
            isLive = false,
            forcedFormat = forcedFormat,
            playWhenReady = wantPlay,
            startPositionMs = startPosition,
            preserveTrackOverrides = preserveTrackOverrides,
            preferExtAudio = preferExtAudio,
            backupDnsAttempted = backupDnsIndex > 0,
            trackNonLiveProgress = true,
        )
    }

    fun startReplayPlayback(
        replay: SportsReplayEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean = false,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) = startReplayPlaybackAtDnsIndex(
        replay = replay,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        resume = resume,
        resumePlayback = resumePlayback,
        initialStartPositionMs = initialStartPositionMs,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    fun startReplayPlaybackAtDnsIndex(
        replay: SportsReplayEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int = 0,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!store.hostLifecycle.isHostForeground) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        val prevState = store.slotState0Internal()?.takeIf { resume && !it.isLive && it.channelId == replay.replayId }
        val prevPos = if (prevState != null && store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L }
        } else null
        val startPosition = prevPos ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: prevState?.takeIf { it.hasMediaItem }?.playWhenReady ?: true
        val req = replayRequestAtDnsIndex(replay, backupDnsIndex, preparingSinglePlayer = true)
        if (req == null) {
            stopStaleSlot0(replay.replayId, isLive = false)
            val msg = store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE)
            store.uiStateHolder.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: msg,
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    ),
                )
            }
            store.showToast(msg)
            return
        }
        dispatchSlot0Open(
            request = req,
            channelId = replay.replayId,
            isLive = false,
            forcedFormat = forcedFormat,
            playWhenReady = wantPlay,
            startPositionMs = startPosition,
            isVodReplay = true,
            preserveTrackOverrides = preserveTrackOverrides,
            preferExtAudio = preferExtAudio,
            backupDnsAttempted = backupDnsIndex > 0,
            trackNonLiveProgress = true,
        )
    }

    // ==================== ZAPPING, NAVIGATION & CLOSE ====================

    fun zapChannel(delta: Int) {
        val effectiveDelta = if (store.uiStateHolder.value.invertChannelUpDown) -delta else delta
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        val cursor = pendingZapChannelId.takeIf { store.jobs.isActive(SettingsCoordinator.JOB_ZAP_DEBOUNCE) } ?: sp.activeChannelId
        val st = store.uiStateHolder.value
        val list = navigationChannels(st)
        var idx = if (list === st.visibleChannels) {
            store.catalogProjection.visiblePositions(list)[cursor] ?: -1
        } else {
            list.indexOfFirst { it.channelId == cursor }
        }
        val target = if (idx < 0 || !isNavigable(list[idx], st)) {
            list.firstOrNull { isNavigable(it, st) } ?: return
        } else {
            repeat(abs(effectiveDelta)) {
                do idx = (idx + effectiveDelta.sign).mod(list.size) while (!isNavigable(list[idx], st))
            }
            list[idx]
        }
        store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
        if (target.channelId == sp.activeChannelId) {
            latencyProbe.clearSingle()
            if (pendingZapChannelId != null) {
                lastZapPressElapsedMs = store.storePlatform.elapsedRealtimeMs()
                lastZapOrOpenElapsedMs = lastZapPressElapsedMs
                pendingZapChannelId = null
                restoreActiveLiveOverlay()
            }
            return
        }
        val nowElapsed = store.storePlatform.elapsedRealtimeMs()
        val prevPress = lastZapPressElapsedMs
        val isRapidRepeat = pendingZapChannelId != null ||
            (prevPress >= 0L && nowElapsed >= prevPress && (nowElapsed - prevPress) < ZAP_IDLE_WINDOW_MS)
        latencyProbe.pressed(target.channelId, isRapidRepeat, singlePlayerTargetSeq + 1L)
        lastZapPressElapsedMs = nowElapsed
        lastZapOrOpenElapsedMs = nowElapsed
        if (!isRapidRepeat) {
            pendingZapChannelId = null
            openZapTarget(target)
            return
        }
        pendingZapChannelId = target.channelId
        zapPreviewShown = true
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val nowProg = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[target.channelId].orEmpty(), nowSec).first
        val previewTitle = store.catalogProjection.resolveDisplayChannelTitle(target, st)
        store.uiStateHolder.update { cur ->
            if (!cur.singlePlayer.isSinglePlayerOpen || !cur.singlePlayer.isLiveStream) return@update cur
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    title = previewTitle,
                    subtitle = nowProg?.title.orEmpty(),
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramProviderStartSec = nowProg?.providerStartEpochSec(),
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    isBuffering = true,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                ),
            )
        }
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_ZAP_DEBOUNCE) {
            delay(ZAP_RAPID_DEBOUNCE_MS)
            if (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) {
                pendingZapChannelId = null
                openZapTarget(target)
            }
        }
    }

    private fun openZapTarget(channel: ChannelEntity) = openChannelInSinglePlayerInternal(
        channel, emptyList(), 0, null, null, preservePromotedMultiView = false, fromZap = true,
    )

    fun recallLastChannel() {
        val curId = store.uiStateHolder.value.singlePlayer.activeChannelId
        val prevId = previousPlayedChannelId?.takeIf { it != curId }
            ?: store.uiStateHolder.value.recentChannelIds.firstOrNull { it != curId }
            ?: return
        val target = lookupEnabledChannelById(prevId) ?: return
        openChannelInSinglePlayer(target)
    }

    fun jumpToChannelNumber(numberStr: String): ChannelEntity? {
        val match = channelNumberMatches(numberStr).singleOrNull()
        if (match != null) openChannelInSinglePlayer(match)
        else store.showToast(store.str(VmStringKey.ERR_CHANNEL_NUMBER_NOT_FOUND, numberStr.toIntOrNull() ?: 0))
        return match
    }

    fun channelNumberMatches(numberStr: String): List<ChannelEntity> {
        val digits = numberStr.trim()
        if (digits.length !in 1..6 || digits.any { it !in '0'..'9' }) return emptyList()
        val targetNum = digits.toInt()
        val st = store.uiStateHolder.value
        if (st.isProfileSelectionRequired) return emptyList()
        fun allowed(ch: ChannelEntity): Boolean =
            st.channelPrefs[ch.channelId]?.hidden != true &&
                store.parentalSession.allowsChannelWithPrefs(ch, st.parent, st.channelPrefs)
        val exact = st.visibleChannels.filter { it.channelNumber == targetNum && allowed(it) }
        if (exact.isNotEmpty()) return exact
        val prefix = st.visibleChannels.filter {
            it.channelNumber?.toString()?.startsWith(digits) == true && allowed(it)
        }
        if (prefix.isNotEmpty()) return prefix.sortedBy { ch -> ch.channelNumber }
        return st.visibleChannels.filter { ch ->
            val leadingDigits = ch.title.trimStart().takeWhile { it.isDigit() }
            leadingDigits.isNotEmpty() &&
                (leadingDigits.toIntOrNull() == targetNum || leadingDigits.startsWith(digits)) &&
                allowed(ch)
        }
    }

    fun getActiveChannelNavigationList(): List<ChannelEntity> {
        val st = store.uiStateHolder.value
        val channels = navigationChannels(st)
        return if (st.showUnhealthyFeeds || st.unhealthyChannelIds.isEmpty()) channels else channels.filter { isNavigable(it, st) }
    }

    /** Hidden feeds are skipped, except the one that is playing. */
    private fun isNavigable(channel: ChannelEntity, st: MainUiState): Boolean = st.showUnhealthyFeeds ||
        channel.channelId !in st.unhealthyChannelIds || channel.channelId == st.singlePlayer.activeChannelId

    private fun navigationChannels(st: MainUiState): List<ChannelEntity> {
        val favoritesOnly = when (st.activeSection) {
            NavSection.ALL_CHANNELS -> st.directoryFavoritesOnly
            NavSection.FAVORITES -> true
            NavSection.TV_GUIDE -> st.tvGuideFavoritesOnly
            else -> false
        }
        return if (favoritesOnly) {
            store.catalogProjection.favoriteNavigationChannelsFor(st)
        } else {
            store.catalogProjection.bucketNavigationChannelsFor(st)
        }
    }

    fun switchFeedInPlayer(feedIndex: Int) {
        val sp = store.uiStateHolder.value.singlePlayer
        val chosen = sp.feedOptions.getOrNull(feedIndex) ?: return
        val ch = lookupEnabledChannelById(chosen.channelId) ?: return
        openChannelInSinglePlayer(
            channel = ch,
            feedOptions = sp.feedOptions,
            activeFeedIdx = feedIndex,
            gameId = sp.gameId,
            originTeamKey = store.uiStateHolder.value.lastReturnedTeamKey,
        )
    }

    fun closeSinglePlayer(resumeGuidePreview: Boolean = false) {
        latencyProbe.clearSingle()
        store.deepLinks.cancelCatchupLookup()
        store.jobs.cancel("checkLiveTune")
        store.jobs.cancel("checkCatchupRating")
        // P1-20: Advance target sequence and clear pending zap state so in-flight hydrations/callbacks fence cleanly.
        singlePlayerTargetSeq++
        pendingZapChannelId = null
        lastZapPressElapsedMs = -1L
        liveBackupOriginId = null
        val snapBeforeClose = store.uiStateHolder.value
        val isCasting = snapBeforeClose.cast.isConnected
        val closingTarget = store.activeTarget
        val closedLiveChannel = (closingTarget as? ActivePlaybackTarget.LiveChannel)?.channel
        val closedCleanly = snapBeforeClose.singlePlayer.errorMessage == null &&
            snapBeforeClose.singlePlayer.errorCode == PlaybackErrorCode.NONE
        val closingPosMs: Long? = confirmedSlot0PositionMs()
        recordLiveHandoffIfEligible(snapBeforeClose, closedLiveChannel)
        liveWatchChannelId = ""
        liveWatchStartedEpochSec = 0L
        store.jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        store.plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        persistActiveNonLiveProgress(includeJellyfin = isCasting)
        nonLiveFinished = false
        soughtAfterEndMs = null
        slot0AwaitingOpen = false
        zapPreviewShown = false
        activePlaybackOwnerProfileId = null
        store.jellyfin.cancelPendingJellyfinPlaybackPlan()
        store.jellyfin.cancelPendingEpisodeQueue()
        store.plexController.cancelPendingPlaybackPlan()
        store.jellyfin.clearMediaSegments()
        store.uxPersonalization.cancelIntroDbLookup()
        activeOfflineDownload = null
        mediaPipelines.stopActiveJellyfinSessionIfNeeded(
            target = if (!isCasting) closingTarget else null,
            posMs = closingPosMs,
            isPaused = true,
        )
        mediaPipelines.stopActivePlexSessionIfNeeded(
            target = if (!isCasting) closingTarget else null,
            posMs = closingPosMs,
        )
        // C-M4: Clear alternate offline identity AFTER stopActivePlexSessionIfNeeded persists final closingPosMs.
        activePlexOfflineDownloadId = null
        activePlexOfflineDownloadProfileId = null
        store.castBridge.castToLocalHandoffJob?.cancel()
        store.castBridge.castToLocalHandoffJob = null
        cancelPendingSlot0Open()
        store.jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)
        store.jobs.cancel(JOB_LIVE_CLOCK_RANGE_SYNC)
        store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
        cancelSlot0Recovery()
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        resetSessionTrackAndUpNextState()
        store.hostLifecycle.pausedByBackgroundStop = false
        store.hostLifecycle.pausedByAfrResync = false
        store.hostLifecycle.backgroundLiveAudioActive = false
        rememberedNonLivePosition = null
        lastConfirmedPositionMs = null
        recovery.clearSessionRecoveryKeys()
        mediaPipelines.dismissPlexOfflineAlternatePrompt()
        store.uxPersonalization.clearPlaybackDiagnostics()
        backgroundLiveAudioReloadCount = 0
        waitingForConnectivitySlot0 = false
        waitingForConnectivityDnsIndex = 0
        promotedMultiViewSnapshot = null
        store.playbackServiceHook.stop()
        store.activeTarget = null
        store.uxPersonalization.syncCaptionOffsetForActiveTarget()
        store.clearSubtitleCuesInternal()
        if (!isCasting) {
            store.setSleepTimerEndsAtMsInternal(null)
            store.jobs.cancel(HostLifecycleCoordinator.JOB_SLEEP_TIMER)
        }
        store.storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        store.playbackEngine.releaseSlot(0)
        store.catalogProjection.flushDeferredTvHomeWatchNextSync()
        store.uiStateHolder.update { cur ->
            val restoreDir = cur.activeSection in setOf(NavSection.TV_GUIDE, NavSection.FAVORITES, NavSection.ALL_CHANNELS)
            val restoreContent = cur.activeSection == NavSection.HOME || cur.activeSection == NavSection.SPORTS ||
                cur.activeSection == NavSection.VOD_LIBRARY
            cur.copy(
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(aspectMode = cur.singlePlayer.aspectMode),
                pendingDirectoryFocusRestore = restoreDir,
                returnToDirectoryFocusSeq = if (restoreDir) cur.returnToDirectoryFocusSeq + 1 else cur.returnToDirectoryFocusSeq,
                pendingContentFocusRestore = restoreContent,
                returnToContentFocusSeq = if (restoreContent) cur.returnToContentFocusSeq + 1 else cur.returnToContentFocusSeq,
            )
        }
        val stAfter = store.uiStateHolder.value
        if (resumeGuidePreview &&
            closedLiveChannel != null &&
            closedCleanly &&
            !isCasting &&
            store.hostLifecycle.isHostForeground &&
            stAfter.isTvDevice &&
            canRunGuidePreview(stAfter) &&
            store.parentalSession.allowsChannelWithPrefs(closedLiveChannel, stAfter.parent, stAfter.channelPrefs, stAfter.activeProfile) &&
            store.catalogProjection.visibleChannel(closedLiveChannel.channelId, stAfter) != null
        ) {
            previewChannelInGuide(closedLiveChannel)
        }
        store.sports.updateScoreAlertPolling()
    }

    // ==================== TRANSPORT, SEEK, BACKGROUND AUDIO & TRACKS ====================

    fun setPlaybackSpeed(speed: Float) {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.isLiveStream) return
        val clamped = if (speed.isFinite()) speed.coerceIn(0.75f, 2.0f) else 1.0f
        if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().setPlaybackSpeed(clamped)
        }
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(playbackSpeed = clamped)) }
    }

    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot? =
        if (store.playbackEngine.hasSlot(slotIndex)) store.playbackEngine.acquireSlot(slotIndex).snapshotDiagnostics() else null

    fun togglePauseSinglePlayer() {
        if (changeOfflineIntent(!offlinePlayIntent)) return
        if (store.uiStateHolder.value.cast.isConnected) {
            store.castBridge.toggleCastPlayPause()
            return
        }
        if (!store.hostLifecycle.isHostForeground) return
        val wasAfrPaused = store.hostLifecycle.pausedByAfrResync
        store.hostLifecycle.pausedByAfrResync = false
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        store.hostLifecycle.pausedByBackgroundStop = false
        val state0 = store.slotState0Internal() ?: return
        if (!store.playbackEngine.hasSlot(0)) return
        val slot0 = store.slot0HandleInternal()
        if (wasAfrPaused || state0.isPlaying || state0.playWhenReady) {
            store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
            store.jobs.cancel(SettingsCoordinator.JOB_TUNE_DEADLINE)
            slot0.pause()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
            persistCurrentNonLiveProgress()
            store.catalogProjection.flushDeferredTvHomeWatchNextSync()
        } else {
            resumeSinglePlayerIfPaused()
        }
    }

    fun resumeSinglePlayerIfPaused() {
        if (changeOfflineIntent(true)) return
        if (store.uiStateHolder.value.cast.isConnected) {
            if (store.uiStateHolder.value.cast.isPaused) store.castBridge.toggleCastPlayPause()
            return
        }
        if (!store.hostLifecycle.isHostForeground && !store.hostLifecycle.backgroundLiveAudioActive) return
        store.hostLifecycle.pausedByAfrResync = false
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        store.hostLifecycle.pausedByBackgroundStop = false
        val state = store.uiStateHolder.value
        if (!state.singlePlayer.isSinglePlayerOpen || (state.isInPictureInPictureMode && !store.canEnterPictureInPicture())) return
        // M83: Pressing Play during an active Up Next countdown cancels auto-advance.
        if (!state.singlePlayer.isLiveStream) {
            cancelUpNextCountdown()
        }
        val state0 = store.slotState0Internal()
        if (!store.playbackEngine.hasSlot(0) || state0 == null) {
            val pendingLive = store.activeTarget as? ActivePlaybackTarget.LiveChannel
            if (pendingLive != null && pendingLive.channel.streamRef.isEmpty()) {
                openChannelInSinglePlayer(
                    channel = pendingLive.channel,
                    feedOptions = pendingLive.feedOptions,
                    activeFeedIdx = pendingLive.activeFeedIdx,
                    gameId = pendingLive.gameId,
                    originTeamKey = pendingLive.originTeamKey,
                )
            } else {
                retryCurrentStream(resumePlayback = true)
            }
            return
        }
        val slot0 = store.slot0HandleInternal()
        // T05: Distinguish UNMETERED slots (Plex, Jellyfin VOD, Local Media, offline/recordings)
        // from quota-bound IPTV targets whose provider lease was actually LOST.
        val leaseState = slot0.capacityLeaseState()
        val hasLease = when (leaseState) {
            SlotLeaseState.UNMETERED, SlotLeaseState.HELD -> true
            SlotLeaseState.LOST -> !requiresProviderCapacityLease(store.activeTarget)
        }
        if (hasLease && state0.isConnecting && state0.channelId == state.singlePlayer.activeChannelId) {
            slot0.setPlayWhenReady(true)
            if (state.singlePlayer.isLiveStream) recovery.startTuneDeadline()
            val usesExternalHeartbeat = store.activeTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                store.activeTarget is ActivePlaybackTarget.PlexItemTarget
            if (!state.singlePlayer.isLiveStream && !usesExternalHeartbeat) startWatchProgressTracker()
            return
        }
        // The chosen position is opened anew, so the lease of the ended stream does not matter.
        val reopensAfterEnd = !state.singlePlayer.isLiveStream && soughtAfterEndMs != null &&
            state0.status == SlotPlaybackStatus.ENDED
        if ((!hasLease && !reopensAfterEnd) ||
            state0.status == SlotPlaybackStatus.ERROR ||
            state0.status == SlotPlaybackStatus.IDLE ||
            !state0.hasMediaItem ||
            state0.channelId != state.singlePlayer.activeChannelId
        ) {
            retryCurrentStream(resumePlayback = true)
            return
        }
        if (state0.playWhenReady) return
        val soughtMs = soughtAfterEndMs
        soughtAfterEndMs = null
        if (state.singlePlayer.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) {
                if (!slot0.jumpToLiveEdge()) {
                    retryCurrentStream(resumePlayback = true)
                    return
                }
            }
        } else if (state0.status == SlotPlaybackStatus.ENDED) {
            // M33 + M103: Reopen non-live targets explicitly at interruptedPosition (or 0) so libmpv engines
            // (keep-open=no; idle=yes) reload cleanly instead of failing seekTo(0) on an unloaded file.
            val interruptedMs = interruptedPosition?.takeIf { it.first == singlePlayerTargetSeq }?.second?.takeIf { it > 0L }
            handledVodEnd = null
            interruptedPosition = null
            val restartPosMs = soughtMs ?: interruptedMs ?: 0L
            val prefExt = state0.preferExtensionAudio || state.singlePlayer.videoDecoderOverride == VideoDecoderMode.SOFTWARE
            when (val active = store.activeTarget) {
                is ActivePlaybackTarget.PlexItemTarget -> {
                    mediaPipelines.reopenPlexAt(active, restartPosMs, resume = true)
                    return
                }
                is ActivePlaybackTarget.JellyfinItemTarget -> {
                    mediaPipelines.startJellyfinSlotPlayback(
                        target = active,
                        preferExtAudio = prefExt,
                        initialStartPositionMs = restartPosMs,
                        resumePlayback = true,
                    )
                    return
                }
                is ActivePlaybackTarget.CatchupProgram -> {
                    startCatchupPlayback(
                        channel = active.channel,
                        program = active.program,
                        preferExtAudio = prefExt,
                        forcedFormat = StreamFormat.AUTO,
                        useBackupDns = false,
                        resume = false,
                        resumePlayback = true,
                        initialStartPositionMs = restartPosMs,
                    )
                    return
                }
                is ActivePlaybackTarget.ReplayVod -> {
                    startReplayPlayback(
                        replay = active.replay,
                        preferExtAudio = prefExt,
                        forcedFormat = StreamFormat.AUTO,
                        useBackupDns = false,
                        resume = false,
                        resumePlayback = true,
                        initialStartPositionMs = restartPosMs,
                    )
                    return
                }
                is ActivePlaybackTarget.IptvVodItem -> {
                    mediaPipelines.startIptvVodPlayback(
                        target = active,
                        preferExtAudio = prefExt,
                        forcedFormat = StreamFormat.AUTO,
                        useBackupDns = false,
                        resume = false,
                        resumePlayback = true,
                        initialStartPositionMs = restartPosMs,
                    )
                    return
                }
                null -> {
                    val offlineDl = activeOfflineDownload
                    if (offlineDl != null) {
                        mediaPipelines.openOfflineDownloadInPlayer(
                            download = offlineDl,
                            preferExtAudio = prefExt,
                            playWhenReady = true,
                            overrideStartPositionMs = restartPosMs,
                            preserveDecoderOverride = state.singlePlayer.videoDecoderOverride,
                        )
                        return
                    }
                    slot0.seekTo(restartPosMs)
                }
                is ActivePlaybackTarget.LocalMediaItem -> {
                    mediaPipelines.startLocalMediaSlotPlayback(
                        target = active,
                        initialPartPositionMs = restartPosMs,
                        preferExtAudio = prefExt,
                        resumePlayback = true,
                    )
                    return
                }
                is ActivePlaybackTarget.LiveChannel -> slot0.seekTo(0L)
            }
        }
        slot0.play()
        if (store.activeTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            store.jellyfin.onPlaybackPauseChanged(isPaused = false)
        }
        if (!state.singlePlayer.isLiveStream) startWatchProgressTracker()
    }

    fun pauseSinglePlayerIfPlaying() {
        if (changeOfflineIntent(false)) return
        if (store.uiStateHolder.value.cast.isConnected) {
            if (!store.uiStateHolder.value.cast.isPaused) store.castBridge.toggleCastPlayPause()
            return
        }
        store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
        store.jobs.cancel(SettingsCoordinator.JOB_TUNE_DEADLINE)
        val wasAfrPaused = store.hostLifecycle.pausedByAfrResync
        store.hostLifecycle.pausedByAfrResync = false
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        store.hostLifecycle.pausedByBackgroundStop = false
        val state0 = store.slotState0Internal() ?: return
        if (!store.playbackEngine.hasSlot(0)) return
        if (state0.playWhenReady || wasAfrPaused) {
            // M86: Pause slot 0 and set isPaused=true BEFORE persisting so Jellyfin/Plex reports carry isPaused=true.
            store.slot0HandleInternal().pause()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
            persistCurrentNonLiveProgress()
            store.catalogProjection.flushDeferredTvHomeWatchNextSync()
        }
    }

    internal fun requiresProviderCapacityLease(target: ActivePlaybackTarget?): Boolean = when (target) {
        is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId != SourceType.JELLYFIN_LIVE_SOURCE_ID
        is ActivePlaybackTarget.CatchupProgram,
        is ActivePlaybackTarget.ReplayVod,
        is ActivePlaybackTarget.IptvVodItem,
        -> true
        is ActivePlaybackTarget.PlexItemTarget,
        is ActivePlaybackTarget.JellyfinItemTarget,
        is ActivePlaybackTarget.LocalMediaItem,
        null,
        -> false
    }

    internal fun resolveLiveSeekBounds(slot0: PlayerSlotHandle, liveTimeshiftSec: Int): Pair<Long, Long> {
        val maxBackMs = minOf(liveTimeshiftSec.coerceAtLeast(0) * 1000L, PlaybackConstants.MAX_LIVE_BACK_BUFFER_MS.toLong())
        // T04: Intersect configured back-buffer with backend-reported live seekable range when available.
        val seekable = slot0.seekableRangeMs()
        if (seekable != null && seekable.startMs >= 0L && seekable.endMs >= seekable.startMs) {
            if (seekable.endMs == seekable.startMs) {
                return seekable.endMs to seekable.endMs
            }
            val effectiveMax = seekable.endMs.coerceAtLeast(0L)
            val configuredMin = (effectiveMax - maxBackMs).coerceAtLeast(0L)
            val effectiveMin = maxOf(configuredMin, seekable.startMs).coerceAtLeast(0L)
            return if (effectiveMin >= effectiveMax) {
                effectiveMax to effectiveMax
            } else {
                effectiveMin to effectiveMax
            }
        }
        // T04: Anchor live-edge estimation to confirmed/current playback position (never an outstanding
        // pendingSeekPositionMs, which would corrupt `curPos + liveOffset` during repeated seeks).
        val actualPos = (slot0.confirmedPositionMs() ?: slot0.currentPositionMs() ?: 0L).coerceAtLeast(0L)
        val liveOffset = slot0.currentLiveOffsetMs()
        val dur = slot0.durationMs()
        val rawLiveEdgeMs = when {
            liveOffset != null && liveOffset >= 0L -> actualPos + liveOffset
            dur != null && dur > 0L -> dur
            else -> maxOf(slot0.bufferedPositionMs(), actualPos)
        }.coerceAtLeast(0L)
        val configuredMin = (rawLiveEdgeMs - maxBackMs).coerceAtLeast(0L)
        return configuredMin to rawLiveEdgeMs
    }

    internal fun activePlexSpan() = (store.activeTarget as? ActivePlaybackTarget.PlexItemTarget)?.plan?.partSpan

    fun playerTitlePosition(local: Long): Long = activePlexSpan()?.titleTime(local) ?: local
    fun playerTitleDuration(local: Long): Long = activePlexSpan()?.totalMs ?: local

    /** Rewinding a finished item makes it unfinished: its next end must be handled and its progress saved again. */
    private fun noteSeekAfterEnd(state0: PlayerSlotState, slot0: PlayerSlotHandle, titlePositionMs: Long) {
        if (state0.status != SlotPlaybackStatus.ENDED) return
        val endMs = slot0.currentPositionMs()?.let(::playerTitlePosition)
        if (soughtAfterEndMs == null && endMs != null && titlePositionMs >= endMs) return
        handledVodEnd = null
        nonLiveFinished = false
        soughtAfterEndMs = titlePositionMs
        recordNonLivePosition(titlePositionMs)
    }

    fun seekToSinglePlayer(positionMs: Long) = seekToSinglePlayerInternal(positionMs, requireSeekable = true)

    internal fun seekToSinglePlayerInternal(positionMs: Long, requireSeekable: Boolean) {
        if (store.uiStateHolder.value.cast.isConnected) {
            if (!store.uiStateHolder.value.cast.allowsCastSeeking) return
            store.castBridge.seekCastTo(positionMs)
            return
        }
        val st = store.uiStateHolder.value
        val state0 = store.slotState0Internal() ?: return
        if (!store.playbackEngine.hasSlot(0)) return
        val slot0 = store.slot0HandleInternal()
        if (st.singlePlayer.isLiveStream) {
            if (st.liveTimeshiftSec <= 0) return
            val (minPos, liveEdgeMs) = resolveLiveSeekBounds(slot0, st.liveTimeshiftSec)
            if (minPos >= liveEdgeMs) {
                // T04: Empty rewind window on freshly opened stream — clamp without seeking before available media.
                if (positionMs >= liveEdgeMs) jumpToLiveEdgeSinglePlayer()
                return
            }
            val target = positionMs.coerceIn(minPos, liveEdgeMs)
            if ((liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else if (!requireSeekable || state0.isSeekable) {
                if (target < (slot0.pendingSeekPositionMs() ?: slot0.currentPositionMs() ?: Long.MAX_VALUE)) leftLiveEdge = true
                updateRouteSummarySeekState(pendingSeekMs = target)
                slot0.seekTo(target)
                syncSlot0ClockAndRangeToState()
            }
            return
        }
        // M83: Seeking during an active Up Next countdown cancels auto-advance.
        cancelUpNextCountdown()
        val duration = slot0.durationMs()?.takeIf { it > 0L } ?: 0L
        val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val span = plex?.plan?.partSpan
        if (span != null) {
            val titleTime = positionMs.coerceIn(0L, span.totalMs)
            if (!span.contains(titleTime)) {
                mediaPipelines.reopenPlexAt(plex, titleTime, resume = false)
            } else if (!requireSeekable || state0.isSeekable) {
                val local = span.localTime(titleTime)
                noteSeekAfterEnd(state0, slot0, titleTime)
                updateRouteSummarySeekState(pendingSeekMs = local)
                // P06: Never send an optimistic remote Plex timeline report before backend seek confirmation.
                slot0.seekTo(local)
                syncSlot0ClockAndRangeToState()
            }
            return
        }
        val target = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        if (!requireSeekable || state0.isSeekable) {
            noteSeekAfterEnd(state0, slot0, target)
            updateRouteSummarySeekState(pendingSeekMs = target)
            // P06: Remote timeline/progress updates wait for PlaybackEngineListener.onSeekCompleted.
            slot0.seekTo(target)
            syncSlot0ClockAndRangeToState()
        }
    }

    fun seekRelativeSinglePlayer(deltaMs: Long) {
        if (store.uiStateHolder.value.cast.isConnected) {
            if (!store.uiStateHolder.value.cast.allowsCastSeeking) return
            store.castBridge.seekCastRelative(deltaMs)
            return
        }
        val state = store.uiStateHolder.value
        val state0 = store.slotState0Internal() ?: return
        if (!store.playbackEngine.hasSlot(0)) return
        val slot0 = store.slot0HandleInternal()
        if (state.singlePlayer.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) return
            if (!state0.isSeekable) {
                if (deltaMs > 0L) jumpToLiveEdgeSinglePlayer()
                return
            }
            val (minPos, liveEdgeMs) = resolveLiveSeekBounds(slot0, state.liveTimeshiftSec)
            if (minPos >= liveEdgeMs) {
                if (deltaMs > 0L) jumpToLiveEdgeSinglePlayer()
                return
            }
            // T04: Anchor relative step to pending seek (for repeated steps) or confirmed/current pos,
            // clamped into the active live window so HLS discontinuities cannot step out of bounds.
            val rawBasePos = (slot0.pendingSeekPositionMs() ?: slot0.confirmedPositionMs() ?: slot0.currentPositionMs() ?: liveEdgeMs).coerceAtLeast(0L)
            val basePos = rawBasePos.coerceIn(minPos, liveEdgeMs)
            val target = (basePos + deltaMs).coerceIn(minPos, liveEdgeMs)
            if (deltaMs > 0L && (liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else {
                if (deltaMs < 0L) leftLiveEdge = true
                updateRouteSummarySeekState(pendingSeekMs = target)
                slot0.seekTo(target)
                syncSlot0ClockAndRangeToState()
            }
            return
        }
        // M83: Rewinding/seeking during an active Up Next countdown cancels auto-advance.
        cancelUpNextCountdown()
        // An engine that unloads at EOF stays at the end, so repeated rewinds continue from the last chosen position.
        val soughtMs = soughtAfterEndMs.takeIf { state0.status == SlotPlaybackStatus.ENDED }
        val scrubBasePos = slot0.pendingSeekPositionMs() ?: slot0.currentPositionMs() ?: 0L
        if (activePlexSpan() != null) {
            seekToSinglePlayer((soughtMs ?: playerTitlePosition(scrubBasePos)) + deltaMs)
            return
        }
        val dur = slot0.durationMs()?.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = ((soughtMs ?: scrubBasePos) + deltaMs).coerceIn(0L, dur)
        if (state0.isSeekable) {
            noteSeekAfterEnd(state0, slot0, target)
            updateRouteSummarySeekState(pendingSeekMs = target)
            // P06: Never send an optimistic remote Plex timeline report before backend seek confirmation.
            slot0.seekTo(target)
            syncSlot0ClockAndRangeToState()
        }
    }

    fun jumpToLiveEdge() {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        jumpToLiveEdgeSinglePlayer()
    }

    fun jumpToLiveEdgeSinglePlayer() {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        if (!store.playbackEngine.hasSlot(0)) {
            retryCurrentStream(resumePlayback = true)
            return
        }
        val slot0 = store.slot0HandleInternal()
        if (!slot0.jumpToLiveEdge()) {
            retryCurrentStream(resumePlayback = true)
            return
        }
        leftLiveEdge = false
        if (sp.isPaused) {
            slot0.play()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = false)) }
        }
        syncSlot0ClockAndRangeToState()
    }

    internal var liveWatchChannelId: String = ""
    internal var liveWatchStartedEpochSec: Long = 0L
    private val liveHandoffStore = com.dialbird.app.data.config.LiveHandoffStore(store.prefs)

    internal fun recordLiveHandoffIfEligible(state: MainUiState, liveChannel: ChannelEntity?) {
        val ch = liveChannel ?: return
        if (state.isProfileSelectionRequired) return
        val profileId = state.activeProfile.id
        if (profileId == ProfileController.LOCKED_PROFILE_ID) return
        val effRules = state.effectiveParentRules
        if (effRules.restricted && effRules.lockReplays) return
        if (!store.parentalSession.allowsChannelWithPrefs(ch, state.parent, state.channelPrefs, state.activeProfile)) return
        val startedSec = liveWatchStartedEpochSec
        if (liveWatchChannelId != ch.channelId || startedSec <= 0L) return
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val sp = state.singlePlayer
        val progStart = sp.currentProgramStartSec
        val progEnd = sp.currentProgramEndSec
        val watchedSec = (nowSec - startedSec).coerceAtLeast(0L)
        if (!com.dialbird.app.data.config.LiveHandoffPolicy.shouldRecord(
                hasCatchup = ch.hasCatchup,
                watchedSec = watchedSec,
                programStartEpochSec = progStart,
                programEndEpochSec = progEnd,
                stoppedAtEpochSec = nowSec,
            )
        ) return
        val resumeMs = ((nowSec - progStart) * 1_000L - getLiveBehindOffsetMs()).coerceAtLeast(0L)
        liveHandoffStore.save(
            com.dialbird.app.data.config.LiveHandoffBookmark(
                profileId = profileId,
                channelId = ch.channelId,
                sourceId = ch.sourceId,
                programTitle = sp.currentProgramTitle.ifBlank { ch.title },
                programStartEpochSec = progStart,
                programEndEpochSec = progEnd,
                resumePositionMs = resumeMs,
                savedAtEpochSec = nowSec,
                providerStartEpochSec = sp.currentProgramProviderStartSec
                    ?: state.epgByChannelId[ch.channelId]?.firstOrNull { it.startEpochSec == progStart }?.providerStartEpochSec(),
            ),
        )
    }

    private fun com.dialbird.app.data.config.LiveHandoffBookmark.lookup(state: MainUiState): EpgProgramEntity? =
        state.epgByChannelId[channelId]?.firstOrNull { row ->
            if (providerStartEpochSec != null) row.providerStartEpochSec() == providerStartEpochSec
            else row.startEpochSec == programStartEpochSec
        }

    fun loadFreshLiveHandoff(): com.dialbird.app.data.config.LiveHandoffBookmark? {
        val st = store.uiStateHolder.value
        if (st.isProfileSelectionRequired) return null
        val profileId = st.activeProfile.id
        if (profileId == ProfileController.LOCKED_PROFILE_ID) return null
        val effRules = st.effectiveParentRules
        if (effRules.restricted && effRules.lockReplays) return null
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val bookmark = liveHandoffStore.loadFresh(profileId, nowSec) ?: return null
        val ch = store.catalogProjection.rawEnabledChannelsById[bookmark.channelId] ?: return null
        if (ch.sourceId != bookmark.sourceId || !ch.hasCatchup || st.sources.none { it.enabled && it.id == ch.sourceId }) return null
        if (!store.parentalSession.allowsChannelWithPrefs(ch, st.parent, st.channelPrefs, st.activeProfile)) return null
        val prog = bookmark.lookup(st)
        if (effRules.restricted && !com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(prog?.contentRating, effRules, failClosedUnrated = prog == null)) {
            return null
        }
        return bookmark
    }

    fun resumeLiveHandoff(): Boolean {
        val bookmark = loadFreshLiveHandoff() ?: return false
        val st = store.uiStateHolder.value
        val ch = store.catalogProjection.rawEnabledChannelsById[bookmark.channelId] ?: return false
        val providerStart = bookmark.providerStartEpochSec ?: bookmark.programStartEpochSec
        val displayOffsetSec = bookmark.programStartEpochSec - providerStart
        val prog = bookmark.lookup(st)
            ?: EpgProgramEntity(
                sourceId = bookmark.sourceId,
                tvgIdLower = ch.tvgIdLower,
                startEpochSec = providerStart,
                endEpochSec = bookmark.programEndEpochSec - displayOffsetSec,
                title = bookmark.programTitle,
            ).withDisplayOffsetSeconds(displayOffsetSec)
        if (!canOfferCatchup(ch, prog, store.storePlatform.currentTimeMs() / 1000L)) return false
        openCatchupProgram(ch, prog, overrideStartPositionMs = bookmark.resumePositionMs, handoff = bookmark)
        return true
    }

    // Rating, channel hydration and archive resolution can all reject an otherwise eligible bookmark.
    private var pendingLiveHandoff: Pair<Long, com.dialbird.app.data.config.LiveHandoffBookmark>? = null

    private var pendingCastHandoff: Pair<ActivePlaybackTarget.CatchupProgram, com.dialbird.app.data.config.LiveHandoffBookmark>? = null

    fun confirmCastHandoff(request: ActivePlaybackTarget.CatchupProgram) {
        val (pending, bookmark) = pendingCastHandoff ?: return
        if (request !== pending) return
        pendingCastHandoff = null
        consumeLiveHandoff(bookmark)
    }

    private fun confirmLiveHandoffIfReady() {
        val (sequence, bookmark) = pendingLiveHandoff ?: return
        if (sequence != singlePlayerTargetSeq || slot0AwaitingOpen) return
        val slot = store.slotState0Internal() ?: return
        if (slot.status != SlotPlaybackStatus.READY || slot.isLive || slot.channelId != bookmark.channelId) return
        pendingLiveHandoff = null
        consumeLiveHandoff(bookmark)
    }

    private fun consumeLiveHandoff(bookmark: com.dialbird.app.data.config.LiveHandoffBookmark) {
        if (store.uiStateHolder.value.activeProfile.id != bookmark.profileId) return
        if (liveHandoffStore.loadFresh(bookmark.profileId, store.storePlatform.currentTimeMs() / 1000L) == bookmark) {
            liveHandoffStore.clear(bookmark.profileId)
        }
    }

    fun dismissLiveHandoff() {
        val profileId = store.uiStateHolder.value.activeProfile.id
        if (profileId.isNotBlank()) liveHandoffStore.clear(profileId)
    }

    fun getLiveBehindOffsetMs(): Long {
        if (!store.playbackEngine.hasSlot(0)) return 0L
        return (store.slot0HandleInternal().currentLiveOffsetMs() ?: 0L).coerceAtLeast(0L)
    }

    fun shouldContinueBackgroundLiveAudio(): Boolean {
        val st = store.uiStateHolder.value
        if (!permitsUnattendedAudio(st)) return false
        val sp = st.singlePlayer
        val state0 = store.slotState0Internal()
        return BackgroundAudioPolicy.shouldContinueInBackground(
            BackgroundAudioPolicy.Inputs(
                isTvDevice = st.isTvDevice,
                backgroundAudioEnabled = st.bgAudioEnabled,
                castActive = st.cast.isConnectingOrConnected,
                parentalUnlocked = st.parent.unlocked,
                singlePlayerOpen = sp.isSinglePlayerOpen,
                isLiveStream = sp.isLiveStream,
                isPaused = sp.isPaused,
                hasError = sp.errorMessage != null,
                contentAllowedWhileLocked = store.canEnterPictureInPicture(),
                hasLocalPlayer = store.playbackEngine.hasSlot(0) && state0 != null,
                hasMediaSession = state0?.hasMediaSession == true,
                playWhenReady = state0 != null && (state0.playWhenReady || store.hostLifecycle.pausedByAfrResync),
                playbackEnded = state0?.status == SlotPlaybackStatus.ENDED,
            ),
        )
    }

    fun toggleBackgroundLiveAudioPause(): Boolean {
        if (!store.hostLifecycle.backgroundLiveAudioActive && !store.hostLifecycle.isHostForeground) return false
        val state0 = store.slotState0Internal() ?: return false
        if (!store.playbackEngine.hasSlot(0)) return false
        val slot0 = store.slot0HandleInternal()
        return if (state0.isPlaying || state0.playWhenReady) {
            slot0.pause()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
            false
        } else {
            val st = store.uiStateHolder.value
            if (st.singlePlayer.isLiveStream && st.liveTimeshiftSec <= 0) {
                if (!slot0.jumpToLiveEdge()) {
                    retryCurrentStream(resumePlayback = true)
                    return true
                }
            }
            slot0.play()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = false)) }
            true
        }
    }

    fun stopBackgroundLiveAudio() {
        store.hostLifecycle.backgroundLiveAudioActive = false
        store.hostLifecycle.pausedByBackgroundStop = false
        closeSinglePlayer()
    }

    fun cycleAspectMode() {
        val modes = VideoAspectMode.entries
        val cur = store.uiStateHolder.value.singlePlayer.aspectMode
        val next = modes[(modes.indexOf(cur) + 1) % modes.size]
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(aspectMode = next)) }
        store.playbackEngine.applyLiveSettings(0, store.currentEngineConfig(store.uiStateHolder.value.singlePlayer.activeChannelId), next)
        store.showToast(store.str(VmStringKey.ERR_ASPECT_RATIO_SET, store.strings.aspectLabel(next)))
    }

    fun refreshTrackOptions(slotIndex: Int = 0) {
        if (slotIndex != 0) return
        val state0 = store.slotState0Internal()
        val audio = state0?.audioTracks.orEmpty()
        val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val subs = if (plex != null && plex.plan.subtitlesBurnedIn) {
            val stream = plex.item.media.asSequence().flatMap { it.parts.asSequence() }
                .flatMap { it.streams.asSequence() }
                .firstOrNull { it.isSubtitle && it.id == plex.plan.selectedSubtitleStreamId }
            listOf(
                MediaTrackOption(
                    groupIndex = -1,
                    trackIndex = -1,
                    isSelected = true,
                    trackType = 3,
                    label = stream?.displayTitle.orEmpty().ifBlank { stream?.language.orEmpty() }.ifBlank { "Plex" },
                    language = stream?.languageCode.orEmpty(),
                    isForced = true,
                    isHearingImpaired = stream?.hearingImpaired == true,
                ),
            )
        } else {
            val nativeTracks = state0?.subtitleTracks.orEmpty()
            if (plex == null) nativeTracks else nativeTracks + mediaPipelines.deferredPlexSubtitles(plex, nativeTracks)
        }
        store.uiStateHolder.update {
            it.copy(singlePlayer = it.singlePlayer.copy(audioTracks = audio, subtitleTracks = subs))
        }
    }

    fun activeVodTrackScopeKey(): String? = when (val t = store.activeTarget) {
        is ActivePlaybackTarget.JellyfinItemTarget -> VodTrackScope.jellyfinKey(t.item.id, t.item.seriesId)
        is ActivePlaybackTarget.PlexItemTarget -> t.plan.trackScope
        is ActivePlaybackTarget.IptvVodItem -> VodTrackScope.iptvVodKey(
            sourceId = t.item.sourceId,
            itemId = t.item.id,
            isSeries = t.episode != null || t.item.kind == VodKind.SERIES,
        )
        is ActivePlaybackTarget.ReplayVod -> VodTrackScope.replayKey(t.replay.replayId)
        is ActivePlaybackTarget.CatchupProgram -> VodTrackScope.catchupKey(t.channel.channelId, t.program.title)
        is ActivePlaybackTarget.LocalMediaItem -> "local_media:${t.editionId}"
        is ActivePlaybackTarget.LiveChannel -> null
        null -> activeOfflineDownload?.let { "offline_vod:${it.downloadId}" }
    }

    fun resetSessionTrackAndUpNextState() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        audioRestore.settle(-1L)
        subtitleRestore.settle(-1L)
    }

    private fun maybeRestoreSavedVodTracksAndRefresh(slotIndex: Int = 0) {
        if (slotIndex != 0 || isSlot0CallbackStale()) return
        refreshTrackOptions(0)
        val prepGen = store.slotState0Internal()?.prepGen ?: return
        val scopeKey = activeVodTrackScopeKey()
        if (scopeKey == null && store.activeTarget !is ActivePlaybackTarget.PlexItemTarget) return
        if (!audioRestore.isPending(prepGen) && !subtitleRestore.isPending(prepGen)) return
        store.jobs.launchKeyed(store.parentScope, "restoreVodTracks", store.mainImmediate) {
            val savedPref = scopeKey?.let { withContext(store.ioDispatcher) { store.storePlatform.getVodTrackPref(it) } }
            val liveState = store.slotState0Internal() ?: return@launchKeyed
            if (!store.playbackEngine.hasSlot(0) || liveState.prepGen != prepGen || isSlot0CallbackStale() || activeVodTrackScopeKey() != scopeKey) {
                return@launchKeyed
            }
            val slot0 = store.slot0HandleInternal()
            val stNow = store.uiStateHolder.value
            val audioOptions = liveState.audioTracks
            val subOptions = liveState.subtitleTracks
            val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget

            fun apply(restore: TrackRestore, type: TrackType, trackId: String?, inEffect: Boolean) {
                if (inEffect) return restore.settle(prepGen)
                restore.countAttempt(prepGen)
                slot0.selectTrack(type, trackId)
            }

            if (audioRestore.isPending(prepGen) && audioOptions.isNotEmpty()) {
                val explicit = plex != null && plex.plan.explicitAudioSelection
                val audioMatch = if (plex != null && explicit) {
                    PlexTrackMatcher.match(
                        plex.item, plex.plan.grantedAudioStreamId ?: plex.plan.selectedAudioStreamId, audioOptions, subtitles = false,
                    )
                } else VodTrackMatcher.matchAudioTrack(
                    options = audioOptions,
                    saved = savedPref?.audio,
                    globalPreferredLang = stNow.preferredVodAudioLang,
                )
                when {
                    audioMatch != null -> apply(audioRestore, TrackType.AUDIO, audioMatch.trackId, audioMatch.isSelected)
                    // The wanted track may be listed later.
                    !explicit && savedPref?.audio == null -> audioRestore.settle(prepGen)
                }
            }

            val subtitlesOff = subOptions.none { it.isSelected }
            when {
                !subtitleRestore.isPending(prepGen) -> Unit
                plex != null && plex.plan.clientSubtitlesDisabled ->
                    if (subOptions.isNotEmpty()) apply(subtitleRestore, TrackType.TEXT, null, subtitlesOff)
                plex != null && plex.plan.explicitSubtitleSelection ->
                    PlexTrackMatcher.match(plex.item, plex.plan.selectedSubtitleStreamId, subOptions, subtitles = true)
                        ?.let { apply(subtitleRestore, TrackType.TEXT, it.trackId, it.isSelected) }
                plex?.plan?.automaticSubtitles == true -> subtitleRestore.settle(prepGen)
                else -> when (
                    val subDecision = VodTrackMatcher.resolveSubtitleDecision(
                        options = subOptions,
                        savedPref = savedPref,
                        globalPreferredSubtitleLang = stNow.preferredVodSubtitleLang,
                    )
                ) {
                    SubtitleApplyDecision.TurnOff -> apply(subtitleRestore, TrackType.TEXT, null, inEffect = false)
                    is SubtitleApplyDecision.Select ->
                        apply(subtitleRestore, TrackType.TEXT, subDecision.option.trackId, inEffect = false)
                    SubtitleApplyDecision.NoAction -> if (subOptions.isNotEmpty() && VodTrackMatcher.isSubtitlePreferenceSatisfied(
                            options = subOptions,
                            savedPref = savedPref,
                            globalPreferredSubtitleLang = stNow.preferredVodSubtitleLang,
                        )
                    ) {
                        subtitleRestore.settle(prepGen)
                    }
                }
            }
            refreshTrackOptions(0)
        }
    }

    fun selectAudioTrack(option: MediaTrackOption) {
        audioRestore.settle(store.slotState0Internal()?.prepGen ?: -1L)
        if (store.playbackEngine.hasSlot(0)) {
            mediaPipelines.rememberPlexTrackChange(option, subtitles = false)
            store.slot0HandleInternal().selectTrack(TrackType.AUDIO, option.trackId)
        }
        refreshTrackOptions(0)
        activeVodTrackScopeKey()?.let { scopeKey ->
            store.jobs.launchTracked(store.parentScope, store.ioDispatcher) { store.storePlatform.saveVodAudioPref(scopeKey, option) }
        }
        store.showToast(store.str(VmStringKey.ERR_AUDIO_TRACK_SET, option.label))
    }

    fun activateAddedPlexSubtitle(item: PlexMediaItem, streamId: Long, session: String) {
        val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return
        if (plex.item.ratingKey != item.ratingKey || plex.plan.sessionIdentifier != session ||
            activePlexSessionId != session || !store.playbackEngine.hasSlot(0) || !store.hostLifecycle.isHostForeground ||
            !store.plexController.canFindSubtitles(item) || store.uiStateHolder.value.cast.isConnectingOrConnected
        ) return
        mediaPipelines.planPlexPlayback(
            item = item,
            nextEpisode = plex.nextEpisode,
            episodeQueue = plex.episodeQueue,
            modeOverride = plex.plan.playbackMode,
            selectedSubtitleStreamId = streamId,
            overrideStartPositionMs = playerTitlePosition(store.slot0HandleInternal().currentPositionMs() ?: 0L),
            startOver = false,
            selectedAudioStreamId = null,
            replacingSession = plex,
        )
    }

    fun selectSubtitleTrack(option: MediaTrackOption?) {
        val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val deferred = option != null && PlexTrackMatcher.isDeferred(option)
        if (deferred || plex?.plan?.subtitlesBurnedIn == true) {
            if (plex == null || !store.playbackEngine.hasSlot(0)) return
            val streamId = when {
                option == null -> 0L
                deferred -> mediaPipelines.deferredPlexSubtitles(plex, store.slotState0Internal()?.subtitleTracks.orEmpty())
                    .singleOrNull { it == option }?.externalStreamId ?: return
                else -> return
            }
            mediaPipelines.planPlexPlayback(
                item = plex.item,
                nextEpisode = plex.nextEpisode,
                episodeQueue = plex.episodeQueue,
                modeOverride = plex.plan.playbackMode,
                selectedSubtitleStreamId = streamId,
                overrideStartPositionMs = playerTitlePosition(store.slot0HandleInternal().currentPositionMs() ?: 0L),
                startOver = false,
                selectedAudioStreamId = null,
                replacingSession = plex,
            )
            return
        }
        subtitleRestore.settle(store.slotState0Internal()?.prepGen ?: -1L)
        if (store.playbackEngine.hasSlot(0)) {
            mediaPipelines.rememberPlexTrackChange(option, subtitles = true)
            store.slot0HandleInternal().selectTrack(TrackType.TEXT, option?.trackId)
        }
        refreshTrackOptions(0)
        activeVodTrackScopeKey()?.let { scopeKey ->
            store.jobs.launchTracked(store.parentScope, store.ioDispatcher) { store.storePlatform.saveVodSubtitlePref(scopeKey, option) }
        }
        store.showToast(
            if (option == null) store.str(VmStringKey.ERR_CAPTIONS_OFF)
            else store.str(VmStringKey.ERR_CAPTIONS_TRACK_SET, option.label),
        )
    }

    // ==================== DECODER SWITCH, RETRY, FAILOVER & RECOVERY (delegated to SinglePlaybackRecoveryDelegate) ====================

    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) =
        recovery.switchSinglePlayerDecoder(mode)

    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) =
        recovery.retryCurrentStream(forceSoftwareDecoder, resumePlayback)

    fun tryNextBackupFeed() = recovery.tryNextBackupFeed()

    fun resolveCurrentPlaybackRequestCandidates(target: ActivePlaybackTarget?): Pair<List<ResolvedPlaybackRequest>, String>? =
        recovery.resolveCurrentPlaybackRequestCandidates(target)

    internal fun handleSlotStreamEnded(slotIndex: Int) =
        recovery.handleSlotStreamEnded(slotIndex)

    internal fun handleSlotPlayerError(slotIndex: Int, event: SlotErrorEvent) =
        recovery.handleSlotPlayerError(slotIndex, event)

    // ==================== UP-NEXT, EPISODE SWITCHER & MEDIA SEGMENTS (delegated to SinglePlaybackUpNextDelegate) ====================

    internal fun startUpNextCountdown(expectedTarget: ActivePlaybackTarget?) =
        upNext.startUpNextCountdown(expectedTarget)

    fun confirmUpNextNow() = upNext.confirmUpNextNow()

    fun cancelUpNextCountdown() = upNext.cancelUpNextCountdown()

    fun playNextEpisode() = upNext.playNextEpisode()

    fun getAdjacentSeriesEpisodes(): List<ActiveSeriesEpisodeOption> =
        upNext.getAdjacentSeriesEpisodes()

    fun switchActiveSeriesEpisode(episodeId: String): Boolean =
        upNext.switchActiveSeriesEpisode(episodeId)

    fun skipActiveMediaSegment() = upNext.skipActiveMediaSegment()

    fun evaluateJellyfinAutoSkipAtPosition(positionMs: Long): JellyfinMediaSegment? =
        upNext.evaluateJellyfinAutoSkipAtPosition(positionMs)

    fun buildActivePlexSeekPreview(positionMs: Long): JellyfinTrickplayTileSpec? =
        upNext.buildActivePlexSeekPreview(positionMs)
    // ==================== STREAM VARIANTS & RECORD-AND-WATCH ====================

    fun buildChannelStreamVariants(
        channel: ChannelEntity,
        state: MainUiState = store.uiStateHolder.value,
    ): List<StreamVariantOption> {
        val sourceTypeById = state.sources.associate { it.id to it.sourceType }
        val isDispatcharr = SourceType.fromString(sourceTypeById[channel.sourceId]) == SourceType.DISPATCHARR
        val out = LinkedHashMap<String, StreamVariantOption>()
        out["ch:${channel.channelId}"] = StreamVariantOption(
            variantId = "ch:${channel.channelId}",
            label = channel.title,
            streamUrl = "",
            channelId = channel.channelId,
            isDispatcharr = isDispatcharr,
            priority = 0,
        )
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val normTitle = ParentalGate.normalizeTitleForMatch(channel.title)
        val canonKey = channel.canonicalKey.trim()
        val raw = store.catalogProjection.catalogIndex
        val candidatePool: Collection<ChannelEntity> = if (raw.channels.isNotEmpty()) {
            val seen = LinkedHashMap<String, ChannelEntity>()
            if (canonKey.isNotEmpty()) {
                for (c in raw.byFeedKey[canonKey].orEmpty()) seen[c.channelId] = c
            }
            if (channel.tvgIdLower.isNotEmpty()) {
                for (c in raw.byTvgIdLower[channel.tvgIdLower].orEmpty()) seen[c.channelId] = c
            }
            if (normTitle.isNotEmpty()) {
                for (c in raw.byNormTitle[normTitle].orEmpty()) seen[c.channelId] = c
            }
            seen.values
        } else {
            state.allEnabledChannels
        }
        val peers = candidatePool.filter { cand ->
            cand.channelId != channel.channelId &&
                SmartChannelMapper.networksCompatibleForSameCallSign(channel, cand) &&
                ChannelGrouping.allowsAutomaticPeer(
                    store.catalogProjection.enabledChannelsById[channel.channelId] ?: channel,
                    store.catalogProjection.enabledChannelsById[cand.channelId] ?: cand,
                ) &&
                store.parentalSession.allowsChannelWithPrefs(cand, effRules, state.channelPrefs, state.activeProfile) &&
                (
                    (cand.sourceId == channel.sourceId &&
                        ((canonKey.isNotEmpty() && cand.canonicalKey.trim() == canonKey) ||
                            (channel.tvgIdLower.isNotEmpty() && cand.tvgIdLower == channel.tvgIdLower) ||
                            (normTitle.isNotEmpty() && ParentalGate.normalizeTitleForMatch(cand.title) == normTitle))) ||
                        (canonKey.isNotEmpty() && cand.canonicalKey.trim() == canonKey &&
                            SourceType.fromString(sourceTypeById[cand.sourceId]) == SourceType.DISPATCHARR)
                    )
        }
        peers.forEachIndexed { idx, peer ->
            val vId = "ch:${peer.channelId}"
            if (vId !in out) {
                out[vId] = StreamVariantOption(
                    variantId = vId,
                    label = peer.title,
                    streamUrl = "",
                    channelId = peer.channelId,
                    isDispatcharr = SourceType.fromString(sourceTypeById[peer.sourceId]) == SourceType.DISPATCHARR,
                    priority = idx + 1,
                )
            }
        }
        return out.values.sortedBy { it.priority }
    }

    fun switchActiveChannelStreamVariant(variantKeyOrUrl: String): Boolean {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return false
        if (!store.hostLifecycle.isHostForeground && !store.hostLifecycle.backgroundLiveAudioActive) return false
        val key = variantKeyOrUrl.trim()
        if (key.isEmpty()) return false
        val curLive = store.activeTarget as? ActivePlaybackTarget.LiveChannel ?: return false
        val currentChannel = curLive.channel
        val variants = sp.streamVariants.ifEmpty { buildChannelStreamVariants(currentChannel) }
        val matched = variants.firstOrNull {
            it.variantId == key || it.channelId == key || (it.streamUrl.isNotEmpty() && it.streamUrl == key)
        }
        if (matched != null && matched.channelId.isNotEmpty() && matched.channelId != currentChannel.channelId) {
            val targetCh = lookupEnabledChannelById(matched.channelId)
                ?: return false
            if (!store.parentalSession.allowsChannelWithPrefs(targetCh)) return false
            openChannelInSinglePlayer(targetCh, feedOptions = sp.feedOptions, activeFeedIdx = sp.activeFeedIndex, gameId = sp.gameId)
            return true
        }
        val candidateUrl = matched?.streamUrl?.takeIf { it.isNotBlank() } ?: key
        if (!StreamUrlResolver.isSafeHttpUrl(candidateUrl)) return false
        val baseReq = liveRequest(currentChannel) ?: return false
        if (!baseReq.allowPrivateLan && !StreamUrlResolver.isPublicNonLanHttpUrl(candidateUrl)) return false
        val sameOrigin = IptvHttpSecurity.sameOriginUrl(baseReq.url, candidateUrl)
        val overrideReq = baseReq.copy(
            url = candidateUrl,
            headers = if (sameOrigin) baseReq.headers else emptyMap(),
            resolvePortalLink = null,
            resolvePortalLinkSuspend = null,
        )
        val chosenVariantId = matched?.variantId ?: candidateUrl
        val updatedVariants = if (matched != null) {
            variants
        } else {
            variants + StreamVariantOption(
                variantId = chosenVariantId,
                label = store.str(VmStringKey.PLAYER_ALTERNATE_STREAM_LABEL),
                streamUrl = candidateUrl,
                channelId = currentChannel.channelId,
                isDispatcharr = true,
                priority = variants.size,
            )
        }
        store.uiStateHolder.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    isBuffering = true,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    streamVariants = updatedVariants,
                    activeStreamVariantId = chosenVariantId,
                ),
            )
        }
        cancelSlot0Recovery()
        recovery.startTuneDeadline()
        dispatchSlot0Open(
            request = overrideReq,
            channelId = currentChannel.channelId,
            isLive = true,
            forcedFormat = StreamFormat.AUTO,
            playWhenReady = true,
        )
        return true
    }

    fun canRecordAndWatch(channel: ChannelEntity, desktop: Boolean): Boolean {
        val state = store.uiStateHolder.value
        val slot = store.slotState0Internal() ?: return false
        if (slot.channelId != channel.channelId || slot.isRadio || !slot.firstFrameRendered) return false
        val raw = store.resolveAuthoritativeChannel(channel)
        if (!RecordingHandoff.eligible(state, raw) || !store.parentalSession.allowsChannelWithPrefs(channel) ||
            state.recordings.any { it.channelId == channel.channelId && it.status == Recording.ACTIVE }
        ) return false
        return RecordingHandoff.supportedInput(
            desktop,
            slot.activeEngineBackend,
            liveRequest(raw)?.url ?: return false,
            slot.format,
        )
    }

    /** Release the viewer first. Only the recorder reopens the upstream, even with a one-slot provider. */
    fun recordAndWatch(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        postPadding: Int,
        desktop: Boolean,
        unavailableMessage: String,
    ) {
        if (!canRecordAndWatch(channel, desktop)) return store.showToast(store.str(VmStringKey.ERR_RECORDING_UNAVAILABLE))
        val profile = store.uiStateHolder.value.activeProfile.id
        val generation = store.parentalSession.parentSession
        val wasOpen = store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen &&
            store.uiStateHolder.value.singlePlayer.activeChannelId == channel.channelId
        closeSinglePlayer()
        store.selectSection(NavSection.RECORDINGS)
        // P1-20: Track both outer scheduling launch and replaceable watchRecordingJob in store.jobs.
        store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            var scheduled: Recording? = null
            val failure = store.dvr.addRecording(channel, title, startMs, endMs, 0, postPadding) { scheduled = it }
            if (failure != null) {
                store.showToast(failure)
                val cur = store.uiStateHolder.value
                if (wasOpen && cur.activeProfile.id == profile &&
                    store.parentalSession.parentSession == generation &&
                    store.hostLifecycle.isHostForeground &&
                    !cur.singlePlayer.isSinglePlayerOpen &&
                    store.parentalSession.allowsChannelWithPrefs(channel)
                ) {
                    openChannelInSinglePlayer(channel)
                }
                return@launchTracked
            }
            val capture = scheduled ?: return@launchTracked
            store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_WATCH_RECORDING, store.mainImmediate) {
                fun stillWatching(state: MainUiState) =
                    state.activeProfile.id == profile &&
                        store.parentalSession.parentSession == generation &&
                        store.hostLifecycle.isHostForeground &&
                        state.activeSection == NavSection.RECORDINGS &&
                        !store.hostLifecycle.savedRecordingOpen &&
                        !state.singlePlayer.isSinglePlayerOpen &&
                        state.pendingOpenRecordingId == null &&
                        RecordingHandoff.allowed(state)

                val opened = withTimeoutOrNull(25_000L) {
                    while (stillWatching(store.uiStateHolder.value)) {
                        val item = store.uiStateHolder.value.recordings.firstOrNull { it.id == capture.id }
                        if (item != null && item.status != Recording.SCHEDULED && item.status != Recording.ACTIVE) break
                        if (item != null && RecordingHandoff.matches(item, capture) &&
                            withContext(store.ioDispatcher) { store.dvr.canChasePlayRecording(item) }
                        ) {
                            store.uiStateHolder.update { state ->
                                val current = state.recordings.firstOrNull { it.id == capture.id }
                                if (stillWatching(state) && current != null && RecordingHandoff.matches(current, capture) &&
                                    store.dvr.canAccessRecording(current)
                                ) state.copy(pendingOpenRecordingId = capture.id) else state
                            }
                            return@withTimeoutOrNull store.uiStateHolder.value.pendingOpenRecordingId == capture.id
                        }
                        delay(350L)
                    }
                    false
                }
                if (opened != true && stillWatching(store.uiStateHolder.value)) store.showToast(unavailableMessage)
            }
        }
    }

    // ==================== FORWARDERS FOR MEDIA PIPELINES ====================

    fun jellyfinParentalRating(item: JellyfinItem, state: MainUiState): String =
        mediaPipelines.jellyfinParentalRating(item, state)

    fun plexParentalRating(item: PlexMediaItem, state: MainUiState): String =
        mediaPipelines.plexParentalRating(item, state)

    fun iptvVodParentalRating(item: VodCatalogItem, state: MainUiState): String =
        mediaPipelines.iptvVodParentalRating(item, state)

    fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = store.activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ) = mediaPipelines.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)

    fun stopActivePlexSessionIfNeeded(
        target: ActivePlaybackTarget? = store.activeTarget,
        posMs: Long? = null,
    ) = mediaPipelines.stopActivePlexSessionIfNeeded(target, posMs)

    companion object {
        // Programme ratings are enforced by the foreground guide loop. Do not leave
        // a restricted session playing across a boundary while that loop is stopped.
        internal fun permitsUnattendedAudio(state: MainUiState): Boolean {
            val rules = state.effectiveParentRules
            return !rules.restricted || (!rules.blockAdult && rules.maxRating.isNullOrBlank())
        }

        internal fun normalizeCodecToken(raw: String?): String {
            val token = raw?.trim()?.lowercase()?.substringAfter('/')?.substringBefore('.')?.substringBefore(' ').orEmpty()
            return when (token) {
                "avc", "avc1", "avc3", "h264", "h.264", "x264" -> "h264"
                "hevc", "hvc1", "hev1", "h265", "h.265", "x265" -> "hevc"
                "vp09", "vp9", "x-vnd.on2.vp9" -> "vp9"
                "vp08", "vp8", "x-vnd.on2.vp8" -> "vp8"
                "av01", "av1" -> "av1"
                "mp4v", "mpeg4" -> "mpeg4"
                "mpeg2", "mp2v" -> "mpeg2"
                else -> token
            }
        }

        internal const val JOB_LIVE_CLOCK_RANGE_SYNC = "liveClockAndRangeSync"
        internal const val LIVE_CLOCK_RANGE_SYNC_MS = 1_000L
        internal const val ZAP_IDLE_WINDOW_MS = 350L
        internal const val ZAP_RAPID_DEBOUNCE_MS = 130L
        internal const val ZAP_QUIET_WINDOW_MS = 1_500L
    }
}
