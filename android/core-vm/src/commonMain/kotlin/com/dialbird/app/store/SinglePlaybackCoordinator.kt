package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.DialbirdStore
import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.StreamVariantOption
import com.dialbird.app.supportsLiveChannelPreview
import com.dialbird.app.player.AfrMode
import com.dialbird.app.data.mapping.ChannelGrouping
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
import com.dialbird.app.jellyfin.JellyfinClient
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
import com.dialbird.app.PlexEndDecision
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.PlexTrackMatcher
import com.dialbird.app.plex.seekPreviewPath
import com.dialbird.app.player.alternateLiveFormat
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.forSource
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.player.SubtitleApplyDecision
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.VodTrackScope
import com.dialbird.app.player.BackgroundAudioPolicy
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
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
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.recoverableTileTransport
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.aspectLabel
import com.dialbird.app.vm.core.decoderLabel
import com.dialbird.app.data.config.runSuspendCatching
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.math.abs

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

    var singlePlayerTargetSeq: Long = 0L
    private val openSlot0Gen = VmAtomicLong(0L)

    @Volatile
    var activePlaybackOwnerProfileId: String? = null

    @Volatile
    var activeCastOwnerProfileId: String? = null

    @Volatile
    var activeOfflineDownload: VodDownloadEntity? = null

    var promotedMultiViewSnapshot: MultiViewController.PromotedMultiViewSnapshot?
        get() = store.multiView.promotedMultiViewSnapshot
        set(value) { store.multiView.promotedMultiViewSnapshot = value }
    var activePlexSessionId: String? = null
    var plexEndRetryUsed: Boolean = false
    var interruptedPosition: Pair<Long, Long>? = null
    private var handledVodEnd: Pair<Long, Long>? = null

    private val singleSessionTriedChannelIds = mutableSetOf<String>()
    var singlePlayerBackupDnsIndex: Int = 0
    var pendingZapChannelId: String? = null
    var previousPlayedChannelId: String? = null
    private var appliedVodAudioPrepGen: Long = -1L
    private var appliedVodSubPrepGen: Long = -1L

    private val shortEpgLock = SynchronizedObject()
    private val shortEpgLastFetchMs = LinkedHashMap<String, Long>()
    private val activeWatchProgressLock = SynchronizedObject()
    private val activeWatchProgressJobs = mutableListOf<Job>()
    private val liveHistory = LiveHistoryGate()

    // ==================== UNIFIED TARGET TRANSITION & SLOT-0 DISPATCH (P3-04) ====================

    fun tryRouteToCast(target: ActivePlaybackTarget, resumePosMs: Long): Boolean {
        val castState = store.uiStateHolder.value.cast
        val startPos = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
        if (castState.isConnected) {
            store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
            store.castBridge.requestCastForTarget(target, startPos)
            return true
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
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
        store.activeTarget = target
        activePlaybackOwnerProfileId = ownerProfileId
        activeOfflineDownload = offlineDownload
        beforeStateCommit()
        store.uxPersonalization.syncCaptionOffsetForActiveTarget()
        store.uiStateHolder.update(stateUpdate)
        store.clearSubtitleCuesInternal()
        store.storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, savedChannelId)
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
        val cfg = engineConfigOverride ?: store.currentEngineConfig(channelId)
        val effDecoder = videoDecoderOverride ?: sp.videoDecoderOverride
        val effSpeed = desiredSpeed ?: if (isLive) 1.0f else sp.playbackSpeed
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
        }
    }

    fun cancelPendingSlot0Open() {
        openSlot0Gen.incrementAndGet()
        store.jobs.cancel(HostLifecycleCoordinator.JOB_OPEN_SLOT0)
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
            handle.open(request, config)
            ensureActive()
            if (openSlot0Gen.get() != gen) return@launchKeyed
            val liveSlot = store.slotState0Internal()
            if (liveSlot != null && liveSlot.channelId.isNotEmpty() && liveSlot.channelId != config.channelId) {
                return@launchKeyed
            }
            if (!config.isLive && desiredSpeed != 1.0f) {
                handle.setPlaybackSpeed(desiredSpeed)
            }
            if (startWatchdog) {
                restartStallWatchdog(liveSlot?.prepGen ?: 0L)
            }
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
            store.reliabilityInternal.begin(slot.slotId, slot.prepGen, slot.channelId, channel.sourceId)
            return
        }
        store.reliabilityInternal.observe(
            slot.slotId,
            slot.prepGen,
            slot.channelId,
            channel.sourceId,
            outcome,
            backend = slot.activeEngineBackend,
            bytesRead = store.playbackEngine.mediaBytesRead(slot.slotId, slot.prepGen),
        )
        if ((outcome == StreamOutcome.PICTURE || outcome == StreamOutcome.AUDIO) && !slot.isMultiView && store.hostLifecycle.isHostForeground &&
            liveHistory.confirm(singlePlayerTargetSeq, slot.channelId, activePlaybackOwnerProfileId, state.activeProfile.id)
        ) {
            recordConfirmedChannel(state.activeProfile.id, slot.channelId)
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
        store.storePlatform.onLocalPlaybackActiveChanged(playerActive || store.hostLifecycle.savedRecordingOpen)
        return playerActive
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
                            decodedFps = fps,
                            decodedFpsFloat = fpsFloat,
                            displayAspectRatio = displayAspectRatio,
                        ),
                    )
                }
                refreshTrackOptions(0)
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
                    val tile = store.resolvedTilePlaybackInternal.getSlot(slotId) ?: return@launchTracked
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
                    val gen = store.slotState0Internal()?.prepGen ?: -1L
                    store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_SUSTAINED_PLAY) {
                        delay(8_000L)
                        val curState = store.slotState0Internal()
                        if (!store.playbackEngine.hasSlot(0) || curState == null || curState.prepGen != gen) return@launchKeyed
                        store.circuitBreakerInternal.resetChannelFailures(streamUrl)
                        if (chId.isNotEmpty()) {
                            store.feedHealthStoreInternal.clearChannel(chId)
                            store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStoreInternal.unhealthyChannelIds()) }
                        }
                    }
                } else if (store.uiStateHolder.value.activeSection == NavSection.MULTI_VIEW) {
                    store.multiView.onTileFirstFrame(slotId)
                }
            }
        }

        override fun onPlayWhenReadyChanged(slotId: Int, playWhenReady: Boolean) {
            if (slotId != 0 || isSlot0CallbackStale()) return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (isSlot0CallbackStale()) return@launchTracked
                store.uiStateHolder.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = !playWhenReady && !store.hostLifecycle.pausedByAfrResync))
                }
                if (!playWhenReady) {
                    store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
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
            if (status == SlotPlaybackStatus.BUFFERING) {
                store.playbackEngine.slots.value[slotId]?.let { slot ->
                    store.jobs.launchTracked(store.parentScope, store.mainImmediate) { observeLiveSlot(slot, null) }
                }
            }
            if (slotId != 0 && status == SlotPlaybackStatus.READY && store.uiStateHolder.value.playerEngineUnavailable) {
                store.jobs.launchTracked(store.parentScope, store.mainImmediate) { store.setPlayerEngineUnavailable(false) }
            }
            if (slotId != 0 || isSlot0CallbackStale()) return
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (isSlot0CallbackStale()) return@launchTracked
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
                    store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
                    store.setPlayerEngineUnavailable(false)
                    maybeRestoreSavedVodTracksAndRefresh(0)
                }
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
            val slot = store.playbackEngine.slots.value[slotId]
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (slot != null) {
                    if (!isCurrentSlot(slot)) return@launchTracked
                    observeLiveSlot(slot, StreamOutcome.INTERRUPTED)
                }
                handleSlotStreamEnded(slotId)
            }
        }

        override fun onStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                handleStreamUnavailable(slotId, errorCode, message)
            }
        }

        override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
            val slot = store.playbackEngine.slots.value[slotId]
            store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
                if (slot != null) {
                    if (!isCurrentSlot(slot)) return@launchTracked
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
            stopGuidePreview()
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
            if (nextAudio != previousAudio) store.resolvedTilePlaybackInternal.setFocusedAudioSlot(nextAudio)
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
            delay(14_000L)
            val slot = store.slotState0Internal() ?: return@launchKeyed
            val st = store.uiStateHolder.value.singlePlayer
            if (slot.prepGen == expectedGen && st.isSinglePlayerOpen && st.isBuffering && !st.isPaused) {
                store.uiStateHolder.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(stallDetected = true))
                }
            }
        }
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
        if (channel.hasCatchup || channel.catchupDays > 0 || channel.catchupSource.isNotBlank() || channel.catchupType.isNotBlank()) {
            return true
        }
        // P2-04: O(1) lookup via memoized catchupCapableSourceIds instead of scanning allEnabledChannels.
        return channel.sourceId in state.catchupCapableSourceIds
    }

    private fun isSyntheticCatchupEligible(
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

    fun resolveCatchupWithSyntheticFallback(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        nowEpochSec: Long = store.storePlatform.currentTimeMs() / 1000L,
        useBackupDns: Boolean = false,
        catchupOffsetMinutes: Int = 0,
    ): ResolvedPlaybackRequest? = resolveCatchupWithSyntheticFallbackAtDnsIndex(
        channel = channel,
        program = program,
        source = source,
        secrets = secrets,
        nowEpochSec = nowEpochSec,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        catchupOffsetMinutes = catchupOffsetMinutes,
    )

    fun resolveCatchupWithSyntheticFallbackAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        nowEpochSec: Long = store.storePlatform.currentTimeMs() / 1000L,
        backupDnsIndex: Int = 0,
        catchupOffsetMinutes: Int = 0,
    ): ResolvedPlaybackRequest? {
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

    fun previewChannelInGuide(channel: ChannelEntity) {
        if (!canRunGuidePreview(store.uiStateHolder.value)) return
        val rawChannel = store.resolveAuthoritativeChannel(channel)
        if (!store.parentalSession.allowsChannelWithPrefs(channel) || !store.parentalSession.allowsChannelWithPrefs(rawChannel)) return
        val st = store.uiStateHolder.value
        if (st.guidePreviewChannelId == rawChannel.channelId && store.slotState0Internal()?.channelId == rawChannel.channelId) {
            return
        }
        store.jobs.cancel(ParentalSessionCoordinator.JOB_GUIDE_PREVIEW)
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            store.jobs.launchKeyed(store.parentScope, ParentalSessionCoordinator.JOB_GUIDE_PREVIEW) {
                val hydrated = withContext(store.ioDispatcher) { store.db.channelDao().getById(targetId) } ?: return@launchKeyed
                val cur = store.uiStateHolder.value
                if (!canRunGuidePreview(cur)) return@launchKeyed
                if (!store.parentalSession.allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs, cur.activeProfile)) return@launchKeyed
                startGuidePreviewPlayback(hydrated)
            }
            return
        }
        startGuidePreviewPlayback(rawChannel)
    }

    fun startGuidePreviewPlayback(channel: ChannelEntity) {
        val stNow = store.uiStateHolder.value
        if (!canRunGuidePreview(stNow) ||
            !store.parentalSession.allowsChannelWithPrefs(channel, stNow.parent, stNow.channelPrefs, stNow.activeProfile)
        ) {
            return
        }
        val req = liveRequest(channel) ?: return
        store.uiStateHolder.update { it.copy(guidePreviewChannelId = channel.channelId) }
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

    fun stopGuidePreview(restoreDirectoryFocus: Boolean = false) {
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
        singlePlayerTargetSeq++
        pendingZapChannelId = null
        store.jobs.cancel(ParentalSessionCoordinator.JOB_GUIDE_PREVIEW)
        cancelPendingSlot0Open()
        persistActiveNonLiveProgress(includeJellyfin = false)
        activePlaybackOwnerProfileId = null
        mediaPipelines.stopActiveJellyfinSessionIfNeeded()
        store.jellyfin.cancelPendingJellyfinPlaybackPlan()
        mediaPipelines.stopActivePlexSessionIfNeeded()
        store.plexController.cancelPendingPlaybackPlan()
        store.jellyfin.clearMediaSegments()
        activeOfflineDownload = null
        store.castBridge.castToLocalHandoffJob?.cancel()
        store.castBridge.castToLocalHandoffJob = null
        store.jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)
        store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
        store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
        store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        resetSessionTrackAndUpNextState()
        store.hostLifecycle.pausedByBackgroundStop = false
        store.hostLifecycle.pausedByAfrResync = false
        if (!preservePromotedMultiView) {
            promotedMultiViewSnapshot = null
        }
        store.releaseMultiViewPlayers()
        singleSessionTriedChannelIds.clear()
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
    ) {
        // D-17: nothing (reminder auto-tune, host tune, restore) may start playback behind the mandatory picker.
        if (store.uiStateHolder.value.isProfileSelectionRequired) return
        if (store.uiStateHolder.value.sources.none { it.enabled && it.id == channel.sourceId }) {
            return store.showToast(store.str(VmStringKey.ERR_SOURCE_DISABLED))
        }
        val rawChannel = store.catalogProjection.enabledChannelsById[channel.channelId] ?: store.resolveAuthoritativeChannel(channel)
        if (!store.parentalSession.allowsChannelWithPrefs(rawChannel) || !store.parentalSession.allowsChannelWithPrefs(channel)) {
            return store.selectSection(NavSection.SETTINGS)
        }

        val stSnapshot = store.uiStateHolder.value
        val (resolvedFeedOptions, resolvedActiveFeedIdx) = if (feedOptions.isEmpty() && gameId == null) {
            val sourceTypeById = stSnapshot.sources.associate { it.id to it.sourceType }
            val explicitBackupId = stSnapshot.channelPrefs[rawChannel.channelId]?.backupChannelId?.trim().orEmpty()
            val explicitBackup = explicitBackupId.takeIf { it.isNotEmpty() }?.let { bId ->
                store.catalogProjection.enabledChannelsById[bId] ?: stSnapshot.allEnabledChannels.firstOrNull { it.channelId == bId }
            }
            val canonKey = rawChannel.canonicalKey.trim()
            val sameKeyPeers = store.catalogProjection.manualFeedGroups[canonKey]
                ?: store.catalogProjection.rawChannelsByFeedKey[canonKey].orEmpty()
            val normTitle = ParentalGate.normalizeTitleForMatch(rawChannel.title)
            val sameTitlePeers = if (normTitle.isNotEmpty()) store.catalogProjection.rawChannelsByNormTitle[normTitle].orEmpty() else emptyList()
            ChannelQualityPeerPolicy.buildLiveFeedOptions(
                current = rawChannel,
                sameKeyPeers = sameKeyPeers,
                sameTitlePeers = sameTitlePeers,
                explicitBackup = explicitBackup,
                sourceTypeBySourceId = sourceTypeById,
                healthTiers = store.feedHealthStoreInternal.healthSnapshot(),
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
        if (tryRouteToCast(liveTarget, PlaybackConstants.TIME_UNSET)) return

        val channelVariants = buildChannelStreamVariants(rawChannel, stSnapshot)
        val activeVariantId = channelVariants.firstOrNull { it.channelId == rawChannel.channelId }?.variantId
            ?: channelVariants.firstOrNull()?.variantId

        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val currentProgs = store.uiStateHolder.value.epgByChannelId[channel.channelId].orEmpty()
        val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(currentProgs, nowSec)
        val displayTitle = store.catalogProjection.resolveDisplayChannelTitle(rawChannel, store.uiStateHolder.value)
        val canStartOver = rawChannel.hasCatchup && nowProg != null &&
            StreamUrlResolver.isCatchupAvailable(rawChannel, nowProg, nowSec) &&
            !(store.uiStateHolder.value.effectiveParentRules.restricted && store.uiStateHolder.value.effectiveParentRules.lockReplays)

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
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    nextProgramTitle = nextProg?.title.orEmpty(),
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
        val channel = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == chosen.channelId }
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
            val ch = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == cId }
            if (ch != null) {
                openCatchupProgram(ch, cProg, game.gameId, originTeamKey)
                return
            }
        }
        store.showToast(store.str(VmStringKey.ERR_NO_LIVE_OR_REPLAY))
    }

    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) {
        if (store.uiStateHolder.value.sources.none { it.enabled && it.id == channel.sourceId }) {
            return store.showToast(store.str(VmStringKey.ERR_SOURCE_DISABLED))
        }
        val rawChannel = store.resolveAuthoritativeChannel(channel)
        if (!store.parentalSession.allowsChannelWithPrefs(rawChannel) ||
            !store.parentalSession.allowsChannelWithPrefs(channel) ||
            store.uiStateHolder.value.effectiveParentRules.run { restricted && lockReplays }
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
                StreamUrlResolver.isCatchupAvailable(rawChannel, cand, nowCatchupEpochSec) ||
                    isSyntheticCatchupEligible(rawChannel, cand, nowCatchupEpochSec)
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
        if (tryRouteToCast(catchupTarget, resumePosMs)) return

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
                    currentProgramEndSec = program.endEpochSec,
                ),
            )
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
                store.activeTarget = catchupTarget.copy(channel = hydrated)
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
            store.jobs.launchTracked(store.parentScope) {
                val hydrated = withContext(store.ioDispatcher) { store.db.channelDao().getById(targetId) }
                val latest = store.uiStateHolder.value
                if (latest.activeProfile.id != expectedProfileId) return@launchTracked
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
        val displayTitle = store.catalogProjection.resolveDisplayChannelTitle(rawChannel, st)
        val syntheticProgram = EpgProgramEntity(
            id = 0L,
            sourceId = rawChannel.sourceId,
            tvgIdLower = "__manual_archive__",
            startEpochSec = clampedStart,
            endEpochSec = endSec,
            title = "Archive · $displayTitle",
            subtitle = "Manual Catch-Up",
            category = "Manual Archive",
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
            ?: state.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId }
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
        if (cached != null && StreamUrlResolver.isCatchupAvailable(channel, cached, nowSec)) {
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
            if (currentProg != null && StreamUrlResolver.isCatchupAvailable(channel, currentProg, now)) {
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

    // ==================== WATCH PROGRESS & RESUME ====================

    private fun catchupProgressKey(channelId: String, program: EpgProgramEntity): String =
        PlaybackProgressEntity.buildKey("catchup", "${channelId}:${program.providerStartEpochSec()}")

    fun hasReachedWatchedThreshold(
        positionMs: Long,
        durationMs: Long,
        thresholdPercent: Int = store.uiStateHolder.value.watchedThresholdPercent,
    ): Boolean = UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(
        positionMs = positionMs,
        durationMs = durationMs,
        thresholdPercent = thresholdPercent,
    )

    fun applyRewindOnResume(
        resumePositionMs: Long,
        rewindSec: Int = store.uiStateHolder.value.rewindOnResumeSec,
    ): Long = UxPersonalizationAndDiagnosticsController.applyRewindOnResume(
        resumePositionMs = resumePositionMs,
        rewindSec = rewindSec,
    )

    fun computeEffectiveResumePositionMs(
        resumePositionMs: Long,
        durationMs: Long = 0L,
    ): Long {
        if (resumePositionMs <= 0L || resumePositionMs == PlaybackConstants.TIME_UNSET) return 0L
        if (durationMs > 0L && hasReachedWatchedThreshold(resumePositionMs, durationMs)) return 0L
        return applyRewindOnResume(resumePositionMs)
    }

    fun resolveResumablePositionMs(itemKey: String): Long {
        val saved = store.uiStateHolder.value.progressByKey[itemKey] ?: return PlaybackConstants.TIME_UNSET
        if (saved.positionMs < 5_000L) return PlaybackConstants.TIME_UNSET
        if (hasReachedWatchedThreshold(saved.positionMs, saved.durationMs)) return PlaybackConstants.TIME_UNSET
        return applyRewindOnResume(saved.positionMs)
    }

    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val saved = store.uiStateHolder.value.progressByKey[key] ?: return null
        if (saved.partIndex <= 0 && saved.positionMs < 5_000L) return null
        if (hasReachedWatchedThreshold(saved.positionMs, saved.durationMs)) return null
        val rewoundPos = applyRewindOnResume(saved.positionMs)
        val rewoundPartPos = if (saved.partPositionMs > 0L) applyRewindOnResume(saved.partPositionMs) else saved.partPositionMs
        return if (rewoundPos != saved.positionMs || rewoundPartPos != saved.partPositionMs) {
            saved.copy(positionMs = rewoundPos, partPositionMs = rewoundPartPos)
        } else {
            saved
        }
    }

    fun getSavedWatchProgressMs(itemType: String, itemId: String): Long {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val pos = resolveResumablePositionMs(key)
        return if (pos == PlaybackConstants.TIME_UNSET) 0L else pos
    }

    fun saveRecordingWatchProgress(
        recording: Recording,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
        profileId: String = store.uiStateHolder.value.activeProfile.id,
    ) {
        saveWatchProgressInternal(
            profileId = profileId,
            itemType = "recording",
            itemId = recording.id,
            title = recording.title.ifBlank { recording.channelTitle },
            channelId = recording.channelId,
            positionMs = positionMs,
            durationMs = durationMs,
            partIndex = partIndex,
            partPositionMs = partPositionMs,
            isLastPart = isLastPart,
        )
    }

    /** `APP-P2-7`: Records or clears watch progress returned by an external video player activity. */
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
    ) {
        if (itemId.isBlank()) return
        val cleanPid = profileId.trim().ifEmpty { store.uiStateHolder.value.activeProfile.id }
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        if (!legacyKey.isNullOrBlank() && legacyKey != key) {
            clearWatchProgress(legacyKey, cleanPid)
        }
        if (completed) {
            clearWatchProgress(key, cleanPid)
        } else {
            saveWatchProgressInternal(
                itemType = itemType,
                itemId = itemId,
                title = title,
                channelId = channelId,
                positionMs = positionMs,
                durationMs = durationMs,
                profileId = cleanPid,
            )
        }
    }

    private fun launchTrackedWatchProgressJob(block: suspend CoroutineScope.() -> Unit) {
        val job = store.jobs.launchTracked(store.parentScope, store.ioDispatcher, block)
        synchronized(activeWatchProgressLock) {
            activeWatchProgressJobs.add(job)
        }
        job.invokeOnCompletion {
            synchronized(activeWatchProgressLock) {
                activeWatchProgressJobs.remove(job)
            }
        }
    }

    suspend fun awaitPendingWatchProgressWrites() {
        val snapshot = synchronized(activeWatchProgressLock) { activeWatchProgressJobs.toList() }
        for (job in snapshot) {
            runCatching { job.join() }
        }
    }

    fun clearWatchProgress(itemKey: String, profileId: String = store.uiStateHolder.value.activeProfile.id) {
        if (itemKey.isBlank()) return
        launchTrackedWatchProgressJob {
            store.db.playbackProgressDao().deleteByKey(itemKey, profileId)
            store.userSync.recordProgressDeleted(profileId, itemKey)
        }
    }

    fun canPromoteHomeResume(item: PlaybackProgressEntity): Boolean {
        val state = store.uiStateHolder.value
        return when (item.itemType.lowercase()) {
            "iptv_vod" -> state.iptvVodEnabled && mediaPipelines.findResidentIptvVodMatch(state, item.itemId) != null
            "replay" -> state.sportsReplays.any { it.replayId == item.itemId }
            "vod" -> state.sportsReplays.any { it.replayId == item.itemId } ||
                (state.iptvVodEnabled && mediaPipelines.findResidentIptvVodMatch(state, item.itemId) != null)
            "offline_vod" -> state.vodDownloads.any {
                it.downloadId == item.itemId &&
                    it.status == VodDownloadEntity.STATUS_COMPLETED &&
                    store.parentalSession.canAccessOfflineDownload(it, state)
            }
            "recording", "dvr" -> state.recordings.any { recording ->
                recording.id == item.itemId &&
                    (recording.status == Recording.COMPLETE || recording.status == Recording.PARTIAL) &&
                    store.dvr.canAccessRecording(recording)
            }
            else -> false
        }
    }

    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean = false) {
        val st = store.uiStateHolder.value
        when (item.itemType.lowercase()) {
            "replay" -> {
                val replay = st.sportsReplays.firstOrNull { it.replayId == item.itemId }
                if (replay != null) openSportsReplay(replay, startOver = startOver)
                else store.showToast(store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
            }
            "vod" -> {
                val replay = st.sportsReplays.firstOrNull { it.replayId == item.itemId }
                if (replay != null) {
                    openSportsReplay(replay, startOver = startOver)
                } else {
                    val vodMatch = mediaPipelines.findResidentIptvVodMatch(st, item.itemId)
                    if (vodMatch != null) {
                        mediaPipelines.openIptvVodPlayback(vodMatch.first, episode = vodMatch.second, startOver = startOver)
                    } else if (st.iptvVodEnabled && st.vodCapableSources.isNotEmpty()) {
                        closeSinglePlayer()
                        store.selectSection(NavSection.VOD_LIBRARY)
                    } else {
                        store.showToast(store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
                    }
                }
            }
            "iptv_vod" -> {
                val vodMatch = mediaPipelines.findResidentIptvVodMatch(st, item.itemId)
                if (vodMatch != null) {
                    mediaPipelines.openIptvVodPlayback(vodMatch.first, episode = vodMatch.second, startOver = startOver)
                } else if (st.iptvVodEnabled && st.vodCapableSources.isNotEmpty()) {
                    closeSinglePlayer()
                    store.selectSection(NavSection.VOD_LIBRARY)
                } else {
                    store.showToast(store.str(VmStringKey.VOD_ERR_LOAD_FAILED))
                }
            }
            "recording", "dvr" -> {
                val rec = st.recordings.firstOrNull { it.id == item.itemId }
                if (rec == null) {
                    store.showToast(store.str(VmStringKey.ERR_RECORDING_UNAVAILABLE))
                } else if (!store.dvr.canAccessRecording(rec)) {
                    store.selectSection(NavSection.SETTINGS)
                } else {
                    if (startOver) clearWatchProgress(item.itemKey)
                    closeSinglePlayer()
                    store.selectSection(NavSection.RECORDINGS)
                    store.uiStateHolder.update { it.copy(pendingOpenRecordingId = rec.id) }
                }
            }
            "catchup" -> {
                val chId = item.channelId ?: item.itemId.substringBefore(':')
                val targetStartSec = item.itemId.substringAfter(':', "").toLongOrNull()
                val ch = st.allEnabledChannels.firstOrNull { it.channelId == chId }
                if (ch == null) {
                    store.showToast(store.str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    return
                }
                // P1-20: Track catchup continue-watching lookup in store.jobs.
                store.jobs.launchTracked(store.parentScope) {
                    val progs = store.epgGuide.loadChannelCatchupPrograms(ch)
                    val matched = targetStartSec?.let { ts ->
                        progs.firstOrNull { it.providerStartEpochSec() == ts || it.startEpochSec == ts }
                    }
                    if (matched != null && StreamUrlResolver.isCatchupAvailable(ch, matched, store.storePlatform.currentTimeMs() / 1000L)) {
                        openCatchupProgram(ch, matched, startOver = startOver)
                    } else {
                        store.showToast(store.str(VmStringKey.ERR_CATCHUP_EXPIRED))
                    }
                }
            }
            "offline_vod" -> {
                val dl = st.vodDownloads.firstOrNull { it.downloadId == item.itemId }
                    ?: store.catalogProjection.rawVodDownloads.firstOrNull { it.downloadId == item.itemId }
                if (dl != null) {
                    mediaPipelines.openOfflineDownloadInPlayer(dl, startOver = startOver)
                } else {
                    store.showToast(store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
                }
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                val ch = st.allEnabledChannels.firstOrNull { it.channelId == chId }
                if (ch != null) openChannelInSinglePlayer(ch)
                else store.showToast(store.str(VmStringKey.ERR_CHANNEL_UNAVAILABLE))
            }
        }
    }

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
    ) {
        if (itemId.isBlank()) return
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val safePos = positionMs.coerceAtLeast(0L)
        val safeDur = durationMs.coerceAtLeast(0L)
        val safePartIdx = partIndex.coerceAtLeast(0)
        val safePartPos = partPositionMs.coerceAtLeast(0L)
        val watchedThreshold = store.uiStateHolder.value.watchedThresholdPercent
        launchTrackedWatchProgressJob {
            if (isLastPart && hasReachedWatchedThreshold(safePos, safeDur, watchedThreshold)) {
                store.db.playbackProgressDao().deleteByKey(key, profileId)
                store.userSync.recordProgressDeleted(profileId, key)
            } else if (safePartIdx > 0 || (safeDur > 0L && safePos >= 5_000L) || (safeDur == 0L && safePos >= 10_000L)) {
                store.db.playbackProgressDao().upsert(
                    PlaybackProgressEntity(
                        profileId = profileId,
                        itemKey = key,
                        itemType = itemType,
                        itemId = itemId,
                        title = title,
                        channelId = channelId,
                        positionMs = safePos,
                        durationMs = safeDur,
                        updatedAtEpochMs = store.storePlatform.currentTimeMs(),
                        partIndex = safePartIdx,
                        partPositionMs = safePartPos,
                    ),
                )
            }
        }
    }

    fun persistActiveNonLiveProgress(includeJellyfin: Boolean = true) {
        if (store.castBridge.activeCastTarget != null) {
            store.castBridge.persistNonLiveProgress(includeJellyfin = includeJellyfin)
        }
        if (store.activeTarget != null || activeOfflineDownload != null || store.castBridge.activeCastTarget == null) {
            persistCurrentNonLiveProgress(includeJellyfin = includeJellyfin)
        }
    }

    fun persistCurrentNonLiveProgress(
        markCompleted: Boolean = false,
        includeJellyfin: Boolean = true,
        profileIdOverride: String? = null,
    ) {
        val ownerProfileId = profileIdOverride ?: activePlaybackOwnerProfileId ?: store.uiStateHolder.value.activeProfile.id
        val offline = activeOfflineDownload
        val slot = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal() else null
        val posMs = slot?.currentPositionMs()?.takeIf { it >= 0L } ?: 0L
        val durMs = slot?.durationMs()?.takeIf { it > 0L } ?: 0L
        if (offline != null && store.activeTarget == null) {
            val offlineKey = PlaybackProgressEntity.buildKey("offline_vod", offline.downloadId)
            if (markCompleted) {
                clearWatchProgress(offlineKey, offline.profileId)
            } else {
                saveWatchProgressInternal("offline_vod", offline.downloadId, offline.title, null, posMs, durMs, profileId = offline.profileId)
            }
            if (offline.sourceId == "plex") {
                val reachedThreshold = markCompleted || hasReachedWatchedThreshold(posMs, durMs)
                val pinnedProfileId = offline.profileId
                val pinnedMachineId = offline.plexServerMachineId
                val pinnedUserUuid = offline.plexUserUuid
                store.jobs.launchTracked(store.parentScope) {
                    store.plexController.queueOfflineProgress(
                        ratingKey = offline.itemId,
                        positionMs = if (markCompleted && durMs > 0L) durMs else posMs,
                        durationMs = durMs,
                        markedWatched = reachedThreshold,
                        expectedProfileId = pinnedProfileId,
                        serverMachineIdOverride = pinnedMachineId,
                        userUuidOverride = pinnedUserUuid,
                    )
                }
            }
            return
        }
        val target = store.activeTarget ?: return
        when (target) {
            is ActivePlaybackTarget.ReplayVod -> {
                val key = PlaybackProgressEntity.buildKey("replay", target.replay.replayId)
                if (markCompleted) {
                    clearWatchProgress(key, ownerProfileId)
                } else {
                    saveWatchProgressInternal("replay", target.replay.replayId, target.replay.title, null, posMs, durMs, profileId = ownerProfileId)
                }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val itemId = "${target.channel.channelId}:${target.program.providerStartEpochSec()}"
                val key = PlaybackProgressEntity.buildKey("catchup", itemId)
                if (markCompleted) {
                    clearWatchProgress(key, ownerProfileId)
                } else {
                    val estDur = durMs.takeIf { it > 0L }
                        ?: ((target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1000L)
                    saveWatchProgressInternal("catchup", itemId, target.program.title, target.channel.channelId, posMs, estDur, profileId = ownerProfileId)
                }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val key = PlaybackProgressEntity.buildKey("iptv_vod", itemId)
                val legacyKey = PlaybackProgressEntity.buildKey("vod", itemId)
                if (markCompleted) {
                    clearWatchProgress(key, ownerProfileId)
                    clearWatchProgress(legacyKey, ownerProfileId)
                } else {
                    saveWatchProgressInternal(
                        itemType = "iptv_vod",
                        itemId = itemId,
                        title = target.episode?.let { "${target.item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: target.item.title,
                        channelId = target.item.categoryName.takeIf { it.isNotBlank() },
                        positionMs = posMs,
                        durationMs = durMs,
                        profileId = ownerProfileId,
                    )
                }
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                if (includeJellyfin && !markCompleted) {
                    mediaPipelines.reportJellyfinProgressAsync(
                        plan = target.plan,
                        positionMs = posMs,
                        isPaused = store.uiStateHolder.value.singlePlayer.isPaused,
                        isTranscoding = target.usingTranscode,
                        stopped = false,
                    )
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                if (!markCompleted) {
                    mediaPipelines.reportPlexTimelineTransition(
                        target = target,
                        state = if (store.uiStateHolder.value.singlePlayer.isPaused) "paused" else "playing",
                        overridePositionMs = posMs,
                    )
                }
            }
            is ActivePlaybackTarget.LiveChannel -> Unit
        }
    }

    fun startWatchProgressTracker() {
        store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_WATCH_PROGRESS) {
            while (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && !store.uiStateHolder.value.singlePlayer.isLiveStream) {
                delay(10_000L)
                if (!store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen || store.uiStateHolder.value.singlePlayer.isLiveStream) break
                if (!store.uiStateHolder.value.singlePlayer.isPaused) {
                    persistCurrentNonLiveProgress()
                }
            }
        }
    }

    private fun maybeFetchXtreamShortEpg(channel: ChannelEntity, preferredDnsIndex: Int = singlePlayerBackupDnsIndex) {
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
                        store.shortEpgXtreamClientInternal.fetchShortEpgWithFailoverAsync(
                            sourceId = source.id,
                            secrets = secrets,
                            streamId = streamId,
                            userAgent = ua,
                            preferredDnsIndex = resolvedPreferredDns,
                        )
                    }
                    val normalized = fetched.map { prog ->
                        if (prog.tvgIdLower == targetTvgLower) prog else prog.copy(tvgIdLower = targetTvgLower)
                    }
                    if (normalized.isNotEmpty() && channel.tvgIdLower.isNotBlank()) {
                        runSuspendCatching { store.db.epgProgramDao().insertBatch(normalized) }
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
            val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(shifted, nowSec)
            store.uiStateHolder.update { cur ->
                if (store.epgGuide.epgIndexGen.get() != expectedEpgGen ||
                    cur.activeProfile.id != expectedProfileId ||
                    !cur.enabledModules.iptvLive ||
                    !store.parentalSession.allowsChannelWithPrefs(channel, cur.parent, cur.channelPrefs, cur.activeProfile)
                ) {
                    return@update cur
                }
                val mergedEpg = cur.epgByChannelId + (channel.channelId to shifted)
                val sp = cur.singlePlayer
                val nextSp = if (sp.isSinglePlayerOpen && sp.isLiveStream && sp.activeChannelId == channel.channelId && sp.currentProgramTitle.isBlank() && nowProg != null) {
                    val canStartOver = channel.hasCatchup &&
                        StreamUrlResolver.isCatchupAvailable(channel, nowProg, nowSec) &&
                        !(cur.effectiveParentRules.restricted && cur.effectiveParentRules.lockReplays)
                    sp.copy(
                        subtitle = nowProg.title,
                        currentProgramTitle = nowProg.title,
                        currentProgramStartSec = nowProg.startEpochSec,
                        currentProgramEndSec = nowProg.endEpochSec,
                        nextProgramTitle = nextProg?.title.orEmpty(),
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
        val baseReq = liveRequestAtDnsIndex(channel, backupDnsIndex, preparingSinglePlayer = true)
        val req = if (baseReq != null && !overrideUrl.isNullOrBlank()) baseReq.copy(url = overrideUrl) else baseReq
        if (req == null) {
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
            forcedFormat = forcedFormat,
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
    ) {
        if (!store.hostLifecycle.isHostForeground) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        val prevState = store.slotState0Internal()?.takeIf { resume && !it.isLive && it.channelId == channel.channelId }
        val prevPos = if (prevState != null && store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L }
        } else null
        val startPosition = prevPos ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: prevState?.takeIf { it.hasMediaItem }?.playWhenReady ?: true
        val req = archiveRequestAtDnsIndex(channel, program, backupDnsIndex, preparingSinglePlayer = true)
        if (req == null) {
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
        val list = getActiveChannelNavigationList()
        if (list.isEmpty()) return
        val cursor = pendingZapChannelId.takeIf { store.jobs.isActive(SettingsCoordinator.JOB_ZAP_DEBOUNCE) } ?: sp.activeChannelId
        val st = store.uiStateHolder.value
        val curIdx = if (list === st.visibleChannels) {
            store.catalogProjection.visibleIndexFor(st)[cursor] ?: -1
        } else {
            list.indexOfFirst { it.channelId == cursor }
        }
        val nextIdx = if (curIdx < 0) 0 else ((curIdx + effectiveDelta) % list.size + list.size) % list.size
        val target = list[nextIdx]
        store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
        if (target.channelId == sp.activeChannelId) {
            if (pendingZapChannelId != null) {
                pendingZapChannelId = null
                val nowSec = store.storePlatform.currentTimeMs() / 1000L
                val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[target.channelId].orEmpty(), nowSec)
                val restoredTitle = store.catalogProjection.resolveDisplayChannelTitle(target, st)
                val stillBuffering = store.slotState0Internal()?.status == SlotPlaybackStatus.BUFFERING
                store.uiStateHolder.update { cur ->
                    if (!cur.singlePlayer.isSinglePlayerOpen || !cur.singlePlayer.isLiveStream || cur.singlePlayer.activeChannelId != target.channelId) {
                        return@update cur
                    }
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            title = restoredTitle,
                            subtitle = nowProg?.title.orEmpty(),
                            currentProgramTitle = nowProg?.title.orEmpty(),
                            currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                            currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                            nextProgramTitle = nextProg?.title.orEmpty(),
                            isBuffering = stillBuffering,
                            errorMessage = null,
                            errorCode = PlaybackErrorCode.NONE,
                        ),
                    )
                }
            }
            return
        }
        pendingZapChannelId = target.channelId
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[target.channelId].orEmpty(), nowSec)
        val previewTitle = store.catalogProjection.resolveDisplayChannelTitle(target, st)
        store.uiStateHolder.update { cur ->
            if (!cur.singlePlayer.isSinglePlayerOpen || !cur.singlePlayer.isLiveStream) return@update cur
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    title = previewTitle,
                    subtitle = nowProg?.title.orEmpty(),
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    nextProgramTitle = nextProg?.title.orEmpty(),
                    isBuffering = true,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                ),
            )
        }
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_ZAP_DEBOUNCE) {
            delay(130L)
            if (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) {
                pendingZapChannelId = null
                openChannelInSinglePlayer(target)
            }
        }
    }

    fun recallLastChannel() {
        val curId = store.uiStateHolder.value.singlePlayer.activeChannelId
        val prevId = previousPlayedChannelId?.takeIf { it != curId }
            ?: store.uiStateHolder.value.recentChannelIds.firstOrNull { it != curId }
            ?: return
        val target = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == prevId } ?: return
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
        val pool = st.visibleChannels.filter {
            st.channelPrefs[it.channelId]?.hidden != true && store.parentalSession.allowsChannelWithPrefs(it, st.parent, st.channelPrefs)
        }
        pool.filter { it.channelNumber == targetNum }.takeIf { it.isNotEmpty() }?.let { return it }
        pool.filter { it.channelNumber?.toString()?.startsWith(digits) == true }
            .takeIf { it.isNotEmpty() }?.let { return it.sortedBy { ch -> ch.channelNumber } }
        return pool.filter { ch ->
            val leadingDigits = ch.title.trimStart().takeWhile { it.isDigit() }
            leadingDigits.isNotEmpty() && (leadingDigits.toIntOrNull() == targetNum || leadingDigits.startsWith(digits))
        }
    }

    fun getActiveChannelNavigationList(): List<ChannelEntity> {
        val st = store.uiStateHolder.value
        val base = if (st.tvGuideFavoritesOnly || st.activeSection == NavSection.FAVORITES) {
            store.catalogProjection.favoriteNavigationChannelsFor(st)
        } else {
            val bucket = st.selectedBucket
            if (bucket != null) st.visibleChannels.filter { it.bucket == bucket } else st.visibleChannels
        }
        return if (st.showUnhealthyFeeds) base
        else base.filterNot { it.channelId != st.singlePlayer.activeChannelId && it.channelId in st.unhealthyChannelIds }
    }

    fun switchFeedInPlayer(feedIndex: Int) {
        val sp = store.uiStateHolder.value.singlePlayer
        val chosen = sp.feedOptions.getOrNull(feedIndex) ?: return
        val ch = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == chosen.channelId } ?: return
        openChannelInSinglePlayer(
            channel = ch,
            feedOptions = sp.feedOptions,
            activeFeedIdx = feedIndex,
            gameId = sp.gameId,
            originTeamKey = store.uiStateHolder.value.lastReturnedTeamKey,
        )
    }

    fun closeSinglePlayer(resumeGuidePreview: Boolean = false) {
        // P1-20: Advance target sequence and clear pending zap state so in-flight hydrations/callbacks fence cleanly.
        singlePlayerTargetSeq++
        pendingZapChannelId = null
        val snapBeforeClose = store.uiStateHolder.value
        val isCasting = snapBeforeClose.cast.isConnected
        val closingTarget = store.activeTarget
        val closedLiveChannel = (closingTarget as? ActivePlaybackTarget.LiveChannel)?.channel
        val closedCleanly = snapBeforeClose.singlePlayer.errorMessage == null &&
            snapBeforeClose.singlePlayer.errorCode == PlaybackErrorCode.NONE
        val closingPosMs: Long? = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().currentPositionMs() else null
        store.jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        store.plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        persistActiveNonLiveProgress(includeJellyfin = isCasting)
        activePlaybackOwnerProfileId = null
        store.jellyfin.cancelPendingJellyfinPlaybackPlan()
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
        store.castBridge.castToLocalHandoffJob?.cancel()
        store.castBridge.castToLocalHandoffJob = null
        cancelPendingSlot0Open()
        store.jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)
        store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
        store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
        store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        resetSessionTrackAndUpNextState()
        store.jobs.cancel(HostLifecycleCoordinator.JOB_SUSTAINED_PLAY)
        store.hostLifecycle.pausedByBackgroundStop = false
        store.hostLifecycle.pausedByAfrResync = false
        store.hostLifecycle.backgroundLiveAudioActive = false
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
            stAfter.visibleChannels.any { it.channelId == closedLiveChannel.channelId }
        ) {
            startGuidePreviewPlayback(closedLiveChannel)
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
            slot0.pause()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
            persistCurrentNonLiveProgress()
        } else {
            resumeSinglePlayerIfPaused()
        }
    }

    fun resumeSinglePlayerIfPaused() {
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
        val hasLease = slot0.ownsCapacityLease()
        if (hasLease && state0.isConnecting && state0.channelId == state.singlePlayer.activeChannelId) {
            slot0.setPlayWhenReady(true)
            if (!state.singlePlayer.isLiveStream) startWatchProgressTracker()
            return
        }
        if (!hasLease ||
            state0.status == SlotPlaybackStatus.ERROR ||
            state0.status == SlotPlaybackStatus.IDLE ||
            !state0.hasMediaItem ||
            state0.channelId != state.singlePlayer.activeChannelId
        ) {
            retryCurrentStream(resumePlayback = true)
            return
        }
        if (state0.playWhenReady) return
        if (state.singlePlayer.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) {
                if (!slot0.jumpToLiveEdge()) {
                    retryCurrentStream(resumePlayback = true)
                    return
                }
            }
        } else if (state0.status == SlotPlaybackStatus.ENDED) {
            val interrupted = interruptedPosition?.takeIf { it.first == singlePlayerTargetSeq }
            val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
            if (plex != null && (interrupted != null || plex.plan.partSpan != null)) {
                mediaPipelines.reopenPlexAt(plex, interrupted?.second ?: 0L, resume = true)
                return
            }
            handledVodEnd = null
            slot0.seekTo(0L)
        }
        slot0.play()
        if (!state.singlePlayer.isLiveStream) startWatchProgressTracker()
    }

    fun pauseSinglePlayerIfPlaying() {
        if (store.uiStateHolder.value.cast.isConnected) {
            if (!store.uiStateHolder.value.cast.isPaused) store.castBridge.toggleCastPlayPause()
            return
        }
        store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
        val wasAfrPaused = store.hostLifecycle.pausedByAfrResync
        store.hostLifecycle.pausedByAfrResync = false
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        store.hostLifecycle.pausedByBackgroundStop = false
        val state0 = store.slotState0Internal() ?: return
        if (!store.playbackEngine.hasSlot(0)) return
        if (state0.playWhenReady || wasAfrPaused) {
            persistCurrentNonLiveProgress()
            store.slot0HandleInternal().pause()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
        }
    }

    private fun resolveLiveSeekBounds(slot0: PlayerSlotHandle, liveTimeshiftSec: Int): Pair<Long, Long> {
        val curPos = (slot0.currentPositionMs() ?: 0L).coerceAtLeast(0L)
        val liveOffset = slot0.currentLiveOffsetMs()
        val dur = slot0.durationMs()
        val liveEdgeMs = when {
            liveOffset != null && liveOffset >= 0L -> curPos + liveOffset
            dur != null && dur > 0L -> dur
            else -> maxOf(slot0.bufferedPositionMs(), curPos)
        }.coerceAtLeast(0L)
        val maxBackMs = minOf(liveTimeshiftSec * 1000L, PlaybackConstants.MAX_LIVE_BACK_BUFFER_MS.toLong())
        val minPos = (liveEdgeMs - maxBackMs).coerceAtLeast(0L)
        return minPos to liveEdgeMs
    }

    private fun activePlexSpan() = (store.activeTarget as? ActivePlaybackTarget.PlexItemTarget)?.plan?.partSpan

    fun playerTitlePosition(local: Long): Long = activePlexSpan()?.titleTime(local) ?: local
    fun playerTitleDuration(local: Long): Long = activePlexSpan()?.totalMs ?: local

    fun seekToSinglePlayer(positionMs: Long) = seekToSinglePlayerInternal(positionMs, requireSeekable = true)

    private fun seekToSinglePlayerInternal(positionMs: Long, requireSeekable: Boolean) {
        if (store.uiStateHolder.value.cast.isConnected) {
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
            val target = positionMs.coerceIn(minPos, liveEdgeMs)
            if ((liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else if (!requireSeekable || state0.isSeekable) {
                slot0.seekTo(target)
            }
            return
        }
        val duration = slot0.durationMs()?.takeIf { it > 0L } ?: 0L
        val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val span = plex?.plan?.partSpan
        if (span != null) {
            val titleTime = positionMs.coerceIn(0L, span.totalMs)
            if (!span.contains(titleTime)) {
                mediaPipelines.reopenPlexAt(plex, titleTime, resume = false)
            } else if (!requireSeekable || state0.isSeekable) {
                val local = span.localTime(titleTime)
                slot0.seekTo(local)
                mediaPipelines.reportPlexTimelineTransition(plex, if (st.singlePlayer.isPaused) "paused" else "playing", local)
            }
            return
        }
        val target = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        if (!requireSeekable || state0.isSeekable) {
            slot0.seekTo(target)
            val plexTarget = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
            if (plexTarget != null) {
                mediaPipelines.reportPlexTimelineTransition(
                    target = plexTarget,
                    state = if (st.singlePlayer.isPaused) "paused" else "playing",
                    overridePositionMs = target,
                )
            }
        }
    }

    fun seekRelativeSinglePlayer(deltaMs: Long) {
        if (store.uiStateHolder.value.cast.isConnected) {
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
            val curPos = (slot0.currentPositionMs() ?: 0L).coerceAtLeast(0L)
            val (minPos, liveEdgeMs) = resolveLiveSeekBounds(slot0, state.liveTimeshiftSec)
            val target = (curPos + deltaMs).coerceIn(minPos, liveEdgeMs)
            if (deltaMs > 0L && (liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else {
                slot0.seekTo(target)
            }
            return
        }
        if (activePlexSpan() != null) {
            seekToSinglePlayer(playerTitlePosition(slot0.currentPositionMs() ?: 0L) + deltaMs)
            return
        }
        val dur = slot0.durationMs()?.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = ((slot0.currentPositionMs() ?: 0L) + deltaMs).coerceIn(0L, dur)
        if (state0.isSeekable) {
            slot0.seekTo(target)
            val plexTarget = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
            if (plexTarget != null) {
                mediaPipelines.reportPlexTimelineTransition(
                    target = plexTarget,
                    state = if (state.singlePlayer.isPaused) "paused" else "playing",
                    overridePositionMs = target,
                )
            }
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
        } else if (sp.isPaused) {
            slot0.play()
            store.uiStateHolder.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = false)) }
        }
    }

    fun getLiveBehindOffsetMs(): Long {
        if (!store.playbackEngine.hasSlot(0)) return 0L
        return (store.slot0HandleInternal().currentLiveOffsetMs() ?: 0L).coerceAtLeast(0L)
    }

    fun shouldContinueBackgroundLiveAudio(): Boolean {
        val st = store.uiStateHolder.value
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
        store.showToast(store.str(VmStringKey.ERR_ASPECT_RATIO_SET, store.stringsInternal.aspectLabel(next)))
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
        is ActivePlaybackTarget.LiveChannel -> null
        null -> activeOfflineDownload?.let { "offline_vod:${it.downloadId}" }
    }

    fun resetSessionTrackAndUpNextState() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        appliedVodAudioPrepGen = -1L
        appliedVodSubPrepGen = -1L
    }

    private fun maybeRestoreSavedVodTracksAndRefresh(slotIndex: Int = 0) {
        if (slotIndex != 0 || isSlot0CallbackStale()) return
        refreshTrackOptions(0)
        val prepGen = store.slotState0Internal()?.prepGen ?: return
        val scopeKey = activeVodTrackScopeKey()
        if (scopeKey == null && store.activeTarget !is ActivePlaybackTarget.PlexItemTarget) return
        if (appliedVodAudioPrepGen == prepGen && appliedVodSubPrepGen == prepGen) return
        store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            val savedPref = scopeKey?.let { withContext(store.ioDispatcher) { store.storePlatform.getVodTrackPref(it) } }
            val liveState = store.slotState0Internal() ?: return@launchTracked
            if (!store.playbackEngine.hasSlot(0) || liveState.prepGen != prepGen || isSlot0CallbackStale() || activeVodTrackScopeKey() != scopeKey) {
                return@launchTracked
            }
            val slot0 = store.slot0HandleInternal()
            val stNow = store.uiStateHolder.value
            val audioOptions = liveState.audioTracks
            val subOptions = liveState.subtitleTracks
            val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget

            if (appliedVodAudioPrepGen != prepGen && audioOptions.isNotEmpty()) {
                val audioMatch = if (plex != null && plex.plan.explicitAudioSelection) {
                    PlexTrackMatcher.match(plex.item, plex.plan.selectedAudioStreamId, audioOptions, subtitles = false)
                } else VodTrackMatcher.matchAudioTrack(
                    options = audioOptions,
                    saved = savedPref?.audio,
                    globalPreferredLang = stNow.preferredVodAudioLang,
                )
                if (audioMatch != null && !audioMatch.isSelected) {
                    slot0.selectTrack(TrackType.AUDIO, audioMatch.trackId)
                }
                appliedVodAudioPrepGen = prepGen
            }

            if (appliedVodSubPrepGen != prepGen && plex != null &&
                (plex.plan.clientSubtitlesDisabled || plex.plan.explicitSubtitleSelection)
            ) {
                if (plex.plan.clientSubtitlesDisabled) {
                    appliedVodSubPrepGen = prepGen
                    if (subOptions.any { it.isSelected }) slot0.selectTrack(TrackType.TEXT, null)
                } else {
                    val selection = PlexTrackMatcher.match(
                        plex.item,
                        plex.plan.selectedSubtitleStreamId,
                        subOptions,
                        subtitles = true,
                    )
                    if (selection != null) {
                        appliedVodSubPrepGen = prepGen
                        if (!selection.isSelected) slot0.selectTrack(TrackType.TEXT, selection.trackId)
                    }
                }
            } else if (plex?.plan?.automaticSubtitles == true) {
                appliedVodSubPrepGen = prepGen
            } else if (appliedVodSubPrepGen != prepGen) {
                when (
                    val subDecision = VodTrackMatcher.resolveSubtitleDecision(
                        options = subOptions,
                        savedPref = savedPref,
                        globalPreferredSubtitleLang = stNow.preferredVodSubtitleLang,
                    )
                ) {
                    SubtitleApplyDecision.TurnOff -> {
                        slot0.selectTrack(TrackType.TEXT, null)
                        appliedVodSubPrepGen = prepGen
                    }
                    is SubtitleApplyDecision.Select -> {
                        slot0.selectTrack(TrackType.TEXT, subDecision.option.trackId)
                        appliedVodSubPrepGen = prepGen
                    }
                    SubtitleApplyDecision.NoAction -> {
                        if (VodTrackMatcher.isSubtitlePreferenceSatisfied(
                                options = subOptions,
                                savedPref = savedPref,
                                globalPreferredSubtitleLang = stNow.preferredVodSubtitleLang,
                            )
                        ) {
                            appliedVodSubPrepGen = prepGen
                        }
                    }
                }
            }
            refreshTrackOptions(0)
        }
    }

    fun selectAudioTrack(option: MediaTrackOption) {
        appliedVodAudioPrepGen = store.slotState0Internal()?.prepGen ?: -1L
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
        appliedVodSubPrepGen = store.slotState0Internal()?.prepGen ?: -1L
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

    // ==================== DECODER SWITCH, RETRY, FAILOVER & RECOVERY ====================

    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) {
        val target = store.activeTarget
        val offlineDl = activeOfflineDownload
        if (target == null && offlineDl == null) return
        store.uiStateHolder.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    stallDetected = false,
                    isBuffering = true,
                    videoDecoderOverride = mode,
                ),
            )
        }
        store.circuitBreakerInternal.resetChannelFailures(store.slotState0Internal()?.currentStreamUrl)
        if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().resetRetryFlags()
        }
        val preferExt = mode == VideoDecoderMode.SOFTWARE
        val currentPlayWhenReady = store.slotState0Internal()?.playWhenReady ?: true
        val currentPos = (if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().currentPositionMs() else null)?.takeIf { it > 0L }
            ?: PlaybackConstants.TIME_UNSET
        if (target == null && offlineDl != null) {
            mediaPipelines.openOfflineDownloadInPlayer(
                download = offlineDl,
                preferExtAudio = preferExt,
                playWhenReady = currentPlayWhenReady,
                overrideStartPositionMs = currentPos,
                preserveDecoderOverride = mode,
            )
            store.showToast(store.str(VmStringKey.ERR_VIDEO_DECODER_SET, store.stringsInternal.decoderLabel(mode)))
            return
        }
        when (target!!) {
            is ActivePlaybackTarget.LiveChannel -> startChannelPlayback(
                channel = target.channel,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                playWhenReady = currentPlayWhenReady,
            )
            is ActivePlaybackTarget.CatchupProgram -> startCatchupPlayback(
                channel = target.channel,
                program = target.program,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
            )
            is ActivePlaybackTarget.ReplayVod -> startReplayPlayback(
                replay = target.replay,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
            )
            is ActivePlaybackTarget.IptvVodItem -> mediaPipelines.startIptvVodPlayback(
                target = target,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
            )
            is ActivePlaybackTarget.JellyfinItemTarget -> mediaPipelines.startJellyfinSlotPlayback(
                target = target,
                preferExtAudio = preferExt,
                initialStartPositionMs = currentPos,
                resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
            )
            is ActivePlaybackTarget.PlexItemTarget -> mediaPipelines.startPlexSlotPlayback(
                target = target,
                preferExtAudio = preferExt,
                initialStartPositionMs = currentPos,
                resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
            )
        }
        store.showToast(store.str(VmStringKey.ERR_VIDEO_DECODER_SET, store.stringsInternal.decoderLabel(mode)))
    }

    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) {
        val target = store.activeTarget
        val offlineDl = activeOfflineDownload
        if (target == null && offlineDl == null) return
        val curOfflinePos = if (target == null && offlineDl != null && store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET
        } else {
            PlaybackConstants.TIME_UNSET
        }
        val nextDecoderOverride = if (forceSoftwareDecoder) {
            VideoDecoderMode.SOFTWARE
        } else {
            store.uiStateHolder.value.singlePlayer.videoDecoderOverride
        }
        val effectivePreferExtAudio = forceSoftwareDecoder || nextDecoderOverride == VideoDecoderMode.SOFTWARE
        store.uiStateHolder.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    stallDetected = false,
                    isBuffering = true,
                    videoDecoderOverride = nextDecoderOverride,
                ),
            )
        }
        store.circuitBreakerInternal.resetChannelFailures(store.slotState0Internal()?.currentStreamUrl)
        if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().resetRetryFlags()
        }
        if (target == null && offlineDl != null) {
            mediaPipelines.openOfflineDownloadInPlayer(
                download = offlineDl,
                preferExtAudio = effectivePreferExtAudio,
                playWhenReady = resumePlayback,
                overrideStartPositionMs = curOfflinePos,
                preserveDecoderOverride = nextDecoderOverride,
            )
            return
        }
        when (target!!) {
            is ActivePlaybackTarget.LiveChannel -> startChannelPlayback(
                channel = target.channel,
                preferExtAudio = effectivePreferExtAudio,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                playWhenReady = resumePlayback,
            )
            is ActivePlaybackTarget.CatchupProgram -> startCatchupPlayback(
                channel = target.channel,
                program = target.program,
                preferExtAudio = effectivePreferExtAudio,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = resumePlayback,
                initialStartPositionMs = resolveResumablePositionMs(catchupProgressKey(target.channel.channelId, target.program)),
            )
            is ActivePlaybackTarget.ReplayVod -> startReplayPlayback(
                replay = target.replay,
                preferExtAudio = effectivePreferExtAudio,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = resumePlayback,
                initialStartPositionMs = resolveResumablePositionMs(PlaybackProgressEntity.buildKey("replay", target.replay.replayId)),
            )
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val resumePos = resolveResumablePositionMs(PlaybackProgressEntity.buildKey("iptv_vod", itemId))
                    .takeIf { it != PlaybackConstants.TIME_UNSET }
                    ?: resolveResumablePositionMs(PlaybackProgressEntity.buildKey("vod", itemId))
                mediaPipelines.startIptvVodPlayback(
                    target = target,
                    preferExtAudio = effectivePreferExtAudio,
                    forcedFormat = StreamFormat.AUTO,
                    useBackupDns = false,
                    resume = true,
                    resumePlayback = resumePlayback,
                    initialStartPositionMs = resumePos,
                )
            }
            // P1-14: Preserve videoDecoderOverride, preferExtAudio, and resumePlayback across Jellyfin & Plex retries.
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val bgResumePos = store.jellyfin.jellyfinBackgroundResumePosMs
                store.jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                val curPos = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L } else null
                mediaPipelines.openJellyfinPlaybackInternal(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    forceTranscode = forceSoftwareDecoder || target.usingTranscode,
                    overrideStartPositionMs = curPos
                        ?: bgResumePos.takeIf { it > 0L }
                        ?: target.item.resumePositionMs.takeIf { it > 0L }
                        ?: PlaybackConstants.TIME_UNSET,
                    videoDecoderOverride = nextDecoderOverride,
                    preferExtAudio = effectivePreferExtAudio,
                    resumePlayback = resumePlayback,
                )
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val bgResumePos = store.plexController.plexBackgroundResumePosMs
                store.plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                val curPos = if (store.playbackEngine.hasSlot(0)) {
                    store.slot0HandleInternal().currentPositionMs()?.let(::playerTitlePosition)?.takeIf { it > 0L }
                } else null
                mediaPipelines.planPlexPlayback(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    modeOverride = if (forceSoftwareDecoder) PlexPlaybackMode.CONTROLLED_TRANSCODE else target.plan.playbackMode,
                    overrideStartPositionMs = curPos
                        ?: bgResumePos.takeIf { it > 0L }
                        ?: target.item.viewOffsetMs.takeIf { it > 0L }
                        ?: PlaybackConstants.TIME_UNSET,
                    selectedAudioStreamId = null,
                    selectedSubtitleStreamId = null,
                    replacingSession = null,
                    videoDecoderOverride = nextDecoderOverride,
                    preferExtAudio = effectivePreferExtAudio,
                    resumePlayback = resumePlayback,
                )
            }
        }
    }

    /** `P1-20`: Shared live peer transition cancelling stale recovery jobs and refreshing EPG/variants. */
    private fun transitionLivePlayerToPeer(peer: ChannelEntity, nextFeedIdx: Int) {
        store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
        store.jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
        store.jobs.cancel(HostLifecycleCoordinator.JOB_SUSTAINED_PLAY)
        val st = store.uiStateHolder.value
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[peer.channelId].orEmpty(), nowSec)
        val peerDisplayTitle = store.catalogProjection.resolveDisplayChannelTitle(peer, st)
        val canStartOver = peer.hasCatchup && nowProg != null &&
            StreamUrlResolver.isCatchupAvailable(peer, nowProg, nowSec) &&
            !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays)
        val peerVariants = buildChannelStreamVariants(peer, st)
        val activeVariantId = peerVariants.firstOrNull { it.channelId == peer.channelId }?.variantId
            ?: peerVariants.firstOrNull()?.variantId
        store.uiStateHolder.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    title = peerDisplayTitle,
                    subtitle = nowProg?.title.orEmpty(),
                    activeChannelId = peer.channelId,
                    activeSourceId = peer.sourceId,
                    activeFeedIndex = nextFeedIdx,
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    nextProgramTitle = nextProg?.title.orEmpty(),
                    canStartOverCurrentProgram = canStartOver,
                    streamVariants = peerVariants,
                    activeStreamVariantId = activeVariantId,
                    audioGainPercent = store.settings.resolveEffectiveAudioGainPercent(peer.channelId, cur),
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    stallDetected = false,
                    isBuffering = true,
                ),
            )
        }
        startChannelPlayback(peer, preferExtAudio = false, forcedFormat = StreamFormat.AUTO, useBackupDns = false)
        if (nowProg == null) {
            maybeFetchXtreamShortEpg(peer, preferredDnsIndex = 0)
        }
    }

    fun tryNextBackupFeed() {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isLiveStream) {
            retryCurrentStream(forceSoftwareDecoder = false)
            return
        }
        val current = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId } ?: return
        singleSessionTriedChannelIds.add(current.channelId)
        val peer = findNextPeer(current)
        if (peer == null) {
            store.showToast(store.str(VmStringKey.ERR_NO_BACKUP_FEED))
            return
        }
        val nextFeedIdx = sp.feedOptions.indexOfFirst { it.channelId == peer.channelId }.let { if (it >= 0) it else sp.activeFeedIndex }
        val peerTarget = ActivePlaybackTarget.LiveChannel(
            peer,
            sp.feedOptions,
            nextFeedIdx,
            sp.gameId,
            store.uiStateHolder.value.lastReturnedTeamKey,
        )
        if (store.uiStateHolder.value.cast.isConnected) {
            store.castBridge.requestCastForTarget(peerTarget)
            return
        }
        store.activeTarget = peerTarget
        transitionLivePlayerToPeer(peer, nextFeedIdx)
    }

    private fun attemptLivePeerFailover(ch: ChannelEntity): Boolean {
        store.feedHealthStoreInternal.recordFailure(ch.channelId, ch.title, nowMs = store.storePlatform.currentTimeMs())
        store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStoreInternal.unhealthyChannelIds()) }
        singleSessionTriedChannelIds.add(ch.channelId)
        val peer = findNextPeer(ch) ?: return false

        val peerDisplayTitle = store.catalogProjection.resolveDisplayChannelTitle(peer, store.uiStateHolder.value)
        store.showToast(store.str(VmStringKey.ERR_STREAM_FAILOVER, peerDisplayTitle))
        val nextIdx = store.uiStateHolder.value.singlePlayer.feedOptions
            .indexOfFirst { it.channelId == peer.channelId }
            .let { if (it >= 0) it else store.uiStateHolder.value.singlePlayer.activeFeedIndex }
        store.activeTarget = ActivePlaybackTarget.LiveChannel(
            peer,
            store.uiStateHolder.value.singlePlayer.feedOptions,
            nextIdx,
            store.uiStateHolder.value.singlePlayer.gameId,
            store.uiStateHolder.value.lastReturnedTeamKey,
        )
        transitionLivePlayerToPeer(peer, nextIdx)
        return true
    }

    private fun archiveRequestCandidates(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        preferredDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): List<ResolvedPlaybackRequest> {
        if (store.uiStateHolder.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            !store.parentalSession.allowsChannelWithPrefs(channel) ||
            store.uiStateHolder.value.effectiveParentRules.run { restricted && lockReplays }
        ) return emptyList()
        return withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            val source = state.sources.firstOrNull { it.id == channel.sourceId }
            val catchupOffsetMin = state.sourceCatchupOffsets[channel.sourceId] ?: 0
            val activeCatchup = (store.activeTarget as? ActivePlaybackTarget.CatchupProgram)
                ?.takeIf { it.isManualArchive && it.channel.channelId == channel.channelId && it.program.id == program.id }
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val nowSec = store.storePlatform.currentTimeMs() / 1000L
            val quota = quotaFor(state, channel.sourceId)
            val preferredEngine = store.settings.resolveChannelPreferredEngine(channel.channelId, state)
            orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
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
                        nowEpochSec = nowSec,
                        backupDnsIndex = dnsIdx,
                        catchupOffsetMinutes = catchupOffsetMin,
                    )
                } else {
                    resolveCatchupWithSyntheticFallbackAtDnsIndex(
                        channel = channel,
                        program = program,
                        source = source,
                        secrets = secrets,
                        nowEpochSec = nowSec,
                        backupDnsIndex = dnsIdx,
                        catchupOffsetMinutes = catchupOffsetMin,
                    )
                } ?: return@mapNotNull null
                if (resolved.url.isBlank() || !seenUrls.add(resolved.url)) null
                else resolved.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    private fun replayRequestCandidates(
        replay: SportsReplayEntity,
        preferredDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): List<ResolvedPlaybackRequest> {
        if (store.uiStateHolder.value.effectiveParentRules.run { restricted && lockReplays } ||
            !ParentalGate.allowsVodCategory(replay.categoryName, store.uiStateHolder.value.effectiveParentRules) ||
            !ProfileController.allowsVodCategory(replay.categoryName, store.uiStateHolder.value.activeProfile) ||
            store.uiStateHolder.value.sources.none { it.id == replay.sourceId && it.enabled && it.includeSportsReplayVod } ||
            !SportsReplayFilter.isReplayItem(replay.categoryName, replay.title)
        ) return emptyList()
        return withPlaybackSecrets(replay.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            val source = state.sources.firstOrNull { it.id == replay.sourceId }
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val quota = quotaFor(state, replay.sourceId)
            val preferredEngine = store.settings.resolveChannelPreferredEngine(replay.replayId, state)
            orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
                val resolved = StreamUrlResolver.resolveSportsReplayPlaybackAtDnsIndex(
                    replay,
                    source,
                    secrets,
                    state.defaultUserAgent,
                    dnsIdx,
                )
                if (resolved.url.isBlank() || !seenUrls.add(resolved.url)) null
                else resolved.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    fun resolveCurrentPlaybackRequestCandidates(
        target: ActivePlaybackTarget?,
    ): Pair<List<ResolvedPlaybackRequest>, String>? {
        val snapshot = store.uiStateHolder.value
        if (!ParentalGate.allowsExternalHandoff(snapshot.effectiveParentRules) ||
            !store.parentalSession.isTargetAllowedByRules(target, snapshot.effectiveParentRules, snapshot.channelPrefs, snapshot.activeProfile)
        ) return null
        val preferredDns = singlePlayerBackupDnsIndex.coerceAtLeast(0)
        return when (target) {
            is ActivePlaybackTarget.LiveChannel -> {
                val dnsIdx = if ((store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel?.channelId == target.channel.channelId) {
                    preferredDns
                } else 0
                liveRequestCandidates(target.channel, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to target.channel.title }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val curCatchup = store.activeTarget as? ActivePlaybackTarget.CatchupProgram
                val dnsIdx = if (curCatchup?.channel?.channelId == target.channel.channelId &&
                    curCatchup.program.providerStartEpochSec() == target.program.providerStartEpochSec()
                ) preferredDns else 0
                archiveRequestCandidates(target.channel, target.program, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to "${target.program.title} (${target.channel.title})" }
            }
            is ActivePlaybackTarget.ReplayVod -> {
                val dnsIdx = if ((store.activeTarget as? ActivePlaybackTarget.ReplayVod)?.replay?.replayId == target.replay.replayId) {
                    preferredDns
                } else 0
                replayRequestCandidates(target.replay, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to target.replay.title }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val curVod = store.activeTarget as? ActivePlaybackTarget.IptvVodItem
                val itemId = target.episode?.id ?: target.item.id
                val curItemId = curVod?.episode?.id ?: curVod?.item?.id
                val dnsIdx = if (itemId == curItemId) preferredDns else 0
                val label = target.episode?.let { ep -> "${target.item.title} · S${ep.seasonNumber}E${ep.episodeNumber}" } ?: target.item.title
                mediaPipelines.iptvVodRequestCandidates(target.item, target.episode, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to label }
            }
            is ActivePlaybackTarget.JellyfinItemTarget ->
                listOf(mediaPipelines.buildJellyfinPlaybackRequest(target.plan, target.usingTranscode)) to target.item.name
            is ActivePlaybackTarget.PlexItemTarget ->
                listOf(mediaPipelines.buildPlexPlaybackRequest(target.plan, target.item.ratingKey)) to target.item.title
            null -> {
                val state = store.uiStateHolder.value
                val ch = state.allEnabledChannels.firstOrNull { it.channelId == state.singlePlayer.activeChannelId } ?: return null
                liveRequestCandidates(ch, preferredDnsIndex = preferredDns)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to ch.title }
            }
        }
    }

    fun resolveCurrentPlaybackRequest(target: ActivePlaybackTarget?): Pair<ResolvedPlaybackRequest, String>? =
        resolveCurrentPlaybackRequestCandidates(target)?.let { (candidates, label) ->
            candidates.firstOrNull()?.let { it to label }
        }

    private fun startTargetPlaybackAtDnsIndex(
        target: ActivePlaybackTarget?,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        preserveTrackOverrides: Boolean,
        overrideUrl: String? = null,
    ) {
        val handle = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal() else null
        when (target) {
            is ActivePlaybackTarget.LiveChannel ->
                startChannelPlaybackAtDnsIndex(
                    channel = target.channel,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    overrideUrl = overrideUrl,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.CatchupProgram ->
                startCatchupPlaybackAtDnsIndex(
                    channel = target.channel,
                    program = target.program,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.ReplayVod ->
                startReplayPlaybackAtDnsIndex(
                    replay = target.replay,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.IptvVodItem ->
                mediaPipelines.startIptvVodPlaybackAtDnsIndex(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.JellyfinItemTarget ->
                mediaPipelines.startJellyfinSlotPlayback(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    initialStartPositionMs = handle?.currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.PlexItemTarget ->
                mediaPipelines.startPlexSlotPlayback(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    initialStartPositionMs = handle?.currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            null -> {
                val offlineDl = activeOfflineDownload
                if (offlineDl != null) {
                    val curPos = handle?.currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET
                    mediaPipelines.openOfflineDownloadInPlayer(
                        download = offlineDl,
                        preferExtAudio = preferExtAudio,
                        playWhenReady = true,
                        overrideStartPositionMs = curPos,
                        preserveDecoderOverride = if (preferExtAudio) {
                            VideoDecoderMode.SOFTWARE
                        } else {
                            store.uiStateHolder.value.singlePlayer.videoDecoderOverride
                        },
                    )
                }
            }
        }
    }

    private fun handleSlotStreamEnded(slotIndex: Int) {
        val state = store.playbackEngine.slots.value[slotIndex]
        val tileSlot = store.resolvedTilePlaybackInternal.getSlot(slotIndex)?.takeIf { it.isMultiViewMode }
        if (state == null && tileSlot == null) return
        val hasSlot0 = slotIndex == 0 && store.playbackEngine.hasSlot(0)
        if (!store.hostLifecycle.isHostForeground) {
            if (slotIndex == 0 && store.hostLifecycle.backgroundLiveAudioActive) {
                store.hostLifecycle.backgroundLiveAudioActive = false
                store.hostLifecycle.pausedByBackgroundStop = true
                if (hasSlot0) store.slot0HandleInternal().stop(clearItems = false)
                store.playbackServiceHook.stop()
            }
            return
        }
        val playWhenReady = state?.playWhenReady ?: true
        if (!playWhenReady && !store.hostLifecycle.pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && store.hostLifecycle.pausedByAfrResync
        if (wasAfrPaused) {
            store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
            store.hostLifecycle.pausedByAfrResync = false
            if (!store.uiStateHolder.value.singlePlayer.isPaused && hasSlot0) {
                store.slot0HandleInternal().setPlayWhenReady(true)
            }
        }
        if (slotIndex == 0 && !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && store.uiStateHolder.value.guidePreviewChannelId != null) {
            stopGuidePreview()
            return
        }
        val streamUrl = state?.currentStreamUrl ?: tileSlot?.currentStreamUrl.orEmpty()
        val isLive = state?.isLive ?: true
        val isMultiView = state?.isMultiView == true || tileSlot != null
        val expectedGen = state?.prepGen ?: tileSlot?.prepGen ?: 0L
        val expectedChId = state?.channelId ?: tileSlot?.currentChannelId.orEmpty()
        val nowMs = store.storePlatform.elapsedRealtimeMs()
        val (disp, delayMs) = store.circuitBreakerInternal.classifyPlaybackEndingOrError(
            streamUrl = streamUrl,
            isLiveStream = isLive,
            isStreamEnded = true,
            isMultiViewTile = isMultiView,
            nowMs = nowMs,
        )
        val noTileOutput = isMultiView && state != null && !state.firstFrameRendered && !state.isRadio
        if (disp == PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY && !noTileOutput) {
            if (isMultiView && store.uiStateHolder.value.activeSection == NavSection.MULTI_VIEW) {
                store.multiView.scheduleTileReloadAfterEnd(slotIndex, delayMs, expectedGen, expectedChId)
                return
            }
            if (slotIndex != 0 || isSlot0CallbackStale()) return
            val ch = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == expectedChId } ?: return
            val prefExt = state?.preferExtensionAudio ?: false
            val curFmt = state?.format ?: StreamFormat.AUTO
            val curBackupDnsIdx = singlePlayerBackupDnsIndex.takeIf { it > 0 }
                ?: if (state?.backupDnsAttempted == true) 1 else 0
            store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_ERROR_RECOVERY) {
                if (delayMs > 0L) delay(delayMs)
                val liveState = store.slotState0Internal() ?: return@launchKeyed
                if (store.hostLifecycle.isHostForeground &&
                    store.playbackEngine.hasSlot(0) &&
                    (liveState.playWhenReady || store.hostLifecycle.pausedByAfrResync || (wasAfrPaused && !store.uiStateHolder.value.singlePlayer.isPaused)) &&
                    liveState.prepGen == expectedGen &&
                    liveState.channelId == expectedChId &&
                    store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen
                ) {
                    val preservedUrl = if (liveState.formatFlipAttempted) {
                        liveState.currentStreamUrl.takeIf { it.isNotBlank() }
                    } else null
                    startChannelPlaybackAtDnsIndex(ch, prefExt, curFmt, curBackupDnsIdx, overrideUrl = preservedUrl, preserveTrackOverrides = true)
                }
            }
        } else if (isMultiView && store.uiStateHolder.value.activeSection == NavSection.MULTI_VIEW) {
            tileSlot?.let {
                store.multiView.handleTerminalTileError(
                    it,
                    expectedGen,
                    expectedChId,
                    null,
                    store.str(VmStringKey.ERR_STREAM_ENDED),
                    PlaybackErrorCode.UNAVAILABLE,
                    transportFailure = true,
                )
            }
        } else if (slotIndex == 0 && store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) {
            if (isLive) {
                val ch = (store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null && attemptLivePeerFailover(ch)) return
                if (hasSlot0) store.slot0HandleInternal().stop(clearItems = false)
                if (ch != null) {
                    store.feedHealthStoreInternal.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = store.storePlatform.currentTimeMs())
                    store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStoreInternal.unhealthyChannelIds()) }
                }
                store.uiStateHolder.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = store.str(VmStringKey.ERR_STREAM_ENDED_REPEATEDLY),
                            errorCode = PlaybackErrorCode.UNAVAILABLE,
                        ),
                    )
                }
            } else {
                if (!hasSlot0 || isSlot0CallbackStale()) return
                val event = singlePlayerTargetSeq to expectedGen
                if (handledVodEnd == event) return
                handledVodEnd = event
                val slot = store.slot0HandleInternal()
                val endPosMs = slot.currentPositionMs()?.takeIf { it >= 0L }
                // RC-05: Non-live VOD that ends before rendering any video frame at position ~0
                // (e.g. end-indexed MP4 when server ignores Range requests) must show an actionable error.
                if (state?.firstFrameRendered != true && (endPosMs == null || endPosMs <= 1_000L)) {
                    store.jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)
                    slot.stop(clearItems = false)
                    store.uiStateHolder.update { cur ->
                        cur.copy(
                            singlePlayer = cur.singlePlayer.copy(
                                isBuffering = false,
                                isPaused = true,
                                errorCode = PlaybackErrorCode.UNAVAILABLE,
                                errorMessage = "Playback could not start — the server may not support seeking this video. Try Retry or Download for offline playback.",
                            ),
                        )
                    }
                    return
                }
                val plex = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget
                store.jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)

                // P1-13: Gate PlexEndDecision.classify strictly to Plex targets; clean non-Plex non-live EOF marks
                // completed and initiates Up-Next countdown even when container duration is 0/unknown.
                val complete: Boolean
                if (plex != null) {
                    val span = plex.plan.partSpan
                    val duration = maxOf(slot.durationMs() ?: 0L, plex.item.durationMs)
                    val online = !plex.plan.isOffline && activePlexSessionId == plex.plan.sessionIdentifier
                    val missingParts = span == null && !plex.plan.isOffline &&
                        (plex.item.primaryMedia?.parts?.size ?: 0) > 1
                    val decision = if (missingParts) PlexEndDecision.INTERRUPTED else PlexEndDecision.classify(
                        endPosMs,
                        duration,
                        span,
                        transportInterrupted = online && (state?.isBuffering == true || slot.snapshotDiagnostics().rebufferCount > 0),
                        retryAvailable = !plexEndRetryUsed && !store.uiStateHolder.value.singlePlayer.isPaused,
                    )
                    if (decision != PlexEndDecision.FINISH) {
                        val titlePosition = playerTitlePosition(endPosMs ?: 0L)
                        interruptedPosition = singlePlayerTargetSeq to titlePosition
                        if (decision == PlexEndDecision.NEXT_PART || decision == PlexEndDecision.RETRY) {
                            if (decision == PlexEndDecision.RETRY) plexEndRetryUsed = true
                            val nextPosition = if (decision == PlexEndDecision.NEXT_PART) span!!.endMs else titlePosition
                            mediaPipelines.reopenPlexAt(plex, nextPosition, resume = true)
                            return
                        }
                    }
                    complete = decision == PlexEndDecision.FINISH
                } else {
                    val slotDuration = slot.durationMs()?.takeIf { it > 0L } ?: 0L
                    val interruptedMidStream = slotDuration > 0L &&
                        endPosMs != null &&
                        endPosMs < (slotDuration - 10_000L).coerceAtLeast(0L) &&
                        (state?.isBuffering == true || slot.snapshotDiagnostics().rebufferCount > 0)
                    complete = !interruptedMidStream
                }

                slot.pause()
                store.uiStateHolder.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true, isBuffering = false))
                }
                if (endPosMs != null || complete) {
                    persistCurrentNonLiveProgress(markCompleted = complete, includeJellyfin = false)
                }
                mediaPipelines.stopActiveJellyfinSessionIfNeeded(target = store.activeTarget, posMs = endPosMs, isPaused = true)
                mediaPipelines.stopActivePlexSessionIfNeeded(target = store.activeTarget, posMs = endPosMs)
                if (!complete) {
                    store.showToast(store.str(VmStringKey.ERR_STREAM_ENDED))
                    return
                }
                val finishedTarget = store.activeTarget
                val resolvedTarget: ActivePlaybackTarget? = when (finishedTarget) {
                    is ActivePlaybackTarget.CatchupProgram -> {
                        val nowEpochSec = store.storePlatform.currentTimeMs() / 1000L
                        val nextCu = finishedTarget.nextProgram ?: UpNextPlaybackPolicy.findNextCatchupProgram(
                            channelPrograms = store.uiStateHolder.value.epgByChannelId[finishedTarget.channel.channelId].orEmpty(),
                            current = finishedTarget.program,
                            nowEpochSec = nowEpochSec,
                            isCatchupAvailable = { StreamUrlResolver.isCatchupAvailable(finishedTarget.channel, it, nowEpochSec) },
                        )
                        if (nextCu != null && finishedTarget.nextProgram == null) {
                            val updated = finishedTarget.copy(nextProgram = nextCu)
                            store.activeTarget = updated
                            store.uiStateHolder.update { cur ->
                                cur.copy(
                                    singlePlayer = cur.singlePlayer.copy(
                                        hasNextEpisode = true,
                                        nextEpisodeTitle = nextCu.title,
                                        upNextIsCatchup = true,
                                    ),
                                )
                            }
                            updated
                        } else finishedTarget
                    }
                    else -> finishedTarget
                }
                val hasUpNext = when (resolvedTarget) {
                    is ActivePlaybackTarget.IptvVodItem -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.JellyfinItemTarget -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.PlexItemTarget -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.CatchupProgram -> resolvedTarget.nextProgram != null
                    else -> false
                }
                val isUpNextCapable = resolvedTarget is ActivePlaybackTarget.IptvVodItem ||
                    resolvedTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                    resolvedTarget is ActivePlaybackTarget.PlexItemTarget ||
                    resolvedTarget is ActivePlaybackTarget.CatchupProgram
                if (UpNextPlaybackPolicy.shouldStartEpisodeCountdown(
                        autoPlayNextEpisodeEnabled = store.uiStateHolder.value.autoPlayNextEpisode,
                        isVodOrJellyfinTarget = isUpNextCapable,
                        hasNextEpisode = hasUpNext,
                        isHostForeground = store.hostLifecycle.isHostForeground,
                        isSinglePlayerOpen = store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen,
                    )
                ) {
                    startUpNextCountdown(resolvedTarget)
                } else {
                    store.showToast(store.str(VmStringKey.ERR_REPLAY_FINISHED))
                }
            }
        }
    }

    private fun preservedFlippedLiveUrl(
        target: ActivePlaybackTarget?,
        state: PlayerSlotState,
    ): String? {
        if (target !is ActivePlaybackTarget.LiveChannel) return null
        if (!state.formatFlipAttempted) return null
        return state.currentStreamUrl.takeIf { it.isNotBlank() }
    }

    private fun handleSlotPlayerError(slotIndex: Int, event: SlotErrorEvent) {
        if (event.isEngineLibraryUnavailable) store.setPlayerEngineUnavailable(true)
        val state = store.playbackEngine.slots.value[slotIndex]
        val tileSlot = store.resolvedTilePlaybackInternal.getSlot(slotIndex)?.takeIf { it.isMultiViewMode }
        if (state == null && tileSlot == null) return
        val hasSlot0 = slotIndex == 0 && store.playbackEngine.hasSlot(0)
        if (!store.hostLifecycle.isHostForeground) {
            if (slotIndex == 0 && store.hostLifecycle.backgroundLiveAudioActive) {
                store.hostLifecycle.backgroundLiveAudioActive = false
                store.hostLifecycle.pausedByBackgroundStop = true
                if (hasSlot0) store.slot0HandleInternal().stop(clearItems = false)
                store.playbackServiceHook.stop()
            }
            return
        }
        if (event.isDrmUnsupported || event.isEngineUnavailable) {
            if (tileSlot != null) {
                store.resolvedTilePlaybackInternal.stopStream(tileSlot)
            } else if (store.playbackEngine.hasSlot(slotIndex)) {
                store.playbackEngine.acquireSlot(slotIndex).stop()
            }
            handleStreamUnavailable(
                slotIndex,
                PlaybackErrorCode.UNAVAILABLE,
                store.str(if (event.isDrmUnsupported) VmStringKey.ERR_DRM_UNSUPPORTED else VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE),
            )
            return
        }
        val playWhenReady = state?.playWhenReady ?: true
        if (!playWhenReady && !store.hostLifecycle.pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && store.hostLifecycle.pausedByAfrResync
        if (wasAfrPaused) {
            store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
            store.hostLifecycle.pausedByAfrResync = false
            if (!store.uiStateHolder.value.singlePlayer.isPaused && hasSlot0) {
                store.slot0HandleInternal().setPlayWhenReady(true)
            }
        }
        val expectedGen = state?.prepGen ?: tileSlot?.prepGen ?: 0L
        val expectedChannelId = state?.channelId ?: tileSlot?.currentChannelId.orEmpty()
        val classifiedCode = if (event.errorCode == PlaybackErrorCode.NONE) PlaybackErrorCode.UNAVAILABLE else event.errorCode
        if (event.transportErrorMessage != null) {
            if (tileSlot != null) store.resolvedTilePlaybackInternal.stopStream(tileSlot)
            else if (store.playbackEngine.hasSlot(slotIndex)) store.playbackEngine.acquireSlot(slotIndex).stop()
            handleStreamUnavailable(
                slotIndex,
                PlaybackErrorCode.TRANSPORT_BLOCKED,
                event.transportErrorMessage.orEmpty().ifBlank {
                    store.str(
                        if (event.isBlockedByNetworkPolicy) {
                            VmStringKey.ERR_STREAM_TARGET_BLOCKED
                        } else {
                            VmStringKey.ERR_PROVIDER_HTTPS_STREAM
                        },
                    )
                },
            )
            return
        }
        if (slotIndex == 0 && !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && store.uiStateHolder.value.guidePreviewChannelId != null) {
            stopGuidePreview()
            return
        }
        val httpCode = event.httpStatusCode
        val failureCategory = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = classifiedCode,
            httpStatusCode = httpCode,
            isDecoderFailure = event.isDecoderFailure,
        )
        val recoveryHint = PlaybackRecoveryPolicy.resolveRecoveryHint(
            category = failureCategory,
            httpStatusCode = httpCode,
        )
        val failureMessage = when (recoveryHint) {
            PlaybackRecoveryHint.AUTH_HTTP_403,
            PlaybackRecoveryHint.AUTH,
            PlaybackRecoveryHint.PROVIDER_HTTP_456,
            -> store.str(VmStringKey.ERR_HTTP_REFUSED)
            PlaybackRecoveryHint.NOT_FOUND -> store.str(VmStringKey.ERR_HTTP_NOT_FOUND)
            PlaybackRecoveryHint.RATE_LIMIT -> store.str(VmStringKey.ERR_HTTP_RATE_LIMIT)
            PlaybackRecoveryHint.SERVER -> store.str(VmStringKey.ERR_HTTP_SERVER)
            PlaybackRecoveryHint.TRANSPORT_BLOCKED -> store.str(VmStringKey.ERR_PROVIDER_HTTPS_STREAM)
            PlaybackRecoveryHint.DECODER,
            PlaybackRecoveryHint.NETWORK,
            PlaybackRecoveryHint.NONE,
            -> store.str(VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY)
        }
        val isUnrecognizedFormat = event.isUnrecognizedFormat
        val isAudioErr = event.isAudioDecoderError
        val decoderFailure = event.isDecoderFailure
        val nowMs = store.storePlatform.elapsedRealtimeMs()
        val streamUrl = state?.currentStreamUrl ?: tileSlot?.currentStreamUrl.orEmpty()
        val isLive = state?.isLive ?: true
        val isMultiView = state?.isMultiView == true || tileSlot != null
        val curFormat = state?.format ?: tileSlot?.currentFormat ?: StreamFormat.AUTO
        val preferExtAudio = state?.preferExtensionAudio ?: tileSlot?.preferExtensionAudio ?: false
        val formatFlipAttempted = state?.formatFlipAttempted ?: false
        val codecRetryAttempted = state?.codecRetryAttempted ?: false
        val audioExtRetryAttempted = state?.audioExtensionRetryAttempted ?: false
        val tileTransport = isMultiView && event.recoverableTileTransport(
            state?.firstFrameRendered == true || state?.isRadio == true,
            store.playbackEngine.mediaBytesRead(slotIndex, expectedGen),
        )

        val (disp, delayMs) = store.circuitBreakerInternal.classifyPlaybackEndingOrError(
            streamUrl = streamUrl,
            isLiveStream = isLive,
            isStreamEnded = false,
            httpStatusCode = httpCode,
            isBehindLiveWindow = event.isBehindLiveWindow,
            isUnrecognizedFormat = isUnrecognizedFormat && !tileTransport && (!isMultiView || httpCode == null),
            formatFlipAlreadyAttempted = formatFlipAttempted,
            isMultiViewTile = isMultiView,
            isCodecResourceExhausted = event.isCodecResourceExhausted,
            codecRetryAlreadyAttempted = codecRetryAttempted,
            nowMs = nowMs,
            isAudioCodecFallbackCandidate = isAudioErr,
            audioFallbackAlreadyAttempted = audioExtRetryAttempted,
            retryAfterMs = FailoverCircuitBreaker.parseRetryAfterMs(event.retryAfterHeader, store.storePlatform.currentTimeMs()),
        )

        if (disp == PlaybackEventDisposition.FALLBACK_SINGLE_VIEW && isMultiView) {
            store.multiView.fallbackToSingleView()
            return
        }

        if (isMultiView && store.uiStateHolder.value.activeSection == NavSection.MULTI_VIEW) {
            if (disp == PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY ||
                disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY ||
                disp == PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT
            ) {
                val handle = store.playbackEngine.acquireSlot(slotIndex)
                val nextFormat = if (disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY) {
                    handle.markFormatFlipAttempted()
                    curFormat.alternateLiveFormat()
                } else {
                    if (isAudioErr) handle.markAudioExtensionRetryAttempted()
                    if (event.isCodecResourceExhausted) handle.markCodecRetryAttempted()
                    curFormat
                }
                val altUrl = if (disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY) {
                    StreamUrlResolver.alternateXtreamLiveUrl(streamUrl)
                } else null
                val useExt = preferExtAudio || audioExtRetryAttempted || isAudioErr
                if (disp == PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT) {
                    val msg = if (httpCode == 429) {
                        store.str(VmStringKey.ERR_RATE_LIMIT_RETRYING, delayMs / 1000L)
                    } else {
                        store.str(VmStringKey.ERR_STREAM_INTERRUPTED_RETRYING, delayMs / 1000L)
                    }
                    store.showToast(msg)
                }
                store.multiView.scheduleTileRetryAfterError(
                    slotIndex = slotIndex,
                    delayMs = delayMs,
                    expectedGen = expectedGen,
                    expectedChannelId = expectedChannelId,
                    nextFormat = nextFormat,
                    useExt = useExt,
                    overrideUrl = altUrl,
                )
                return
            }
            tileSlot?.let {
                store.multiView.handleTerminalTileError(
                    it,
                    expectedGen,
                    expectedChannelId,
                    httpCode,
                    failureMessage,
                    classifiedCode,
                    tileTransport,
                )
            }
            return
        }

        if (slotIndex != 0 || !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen || state == null || !hasSlot0) return
        val curTarget = store.activeTarget
        val slot0 = store.slot0HandleInternal()

        // RC-01: Local offline file open/decode errors must surface immediately instead of retrying remote failover.
        if (store.uiStateHolder.value.singlePlayer.isOfflinePlayback) {
            slot0.stop(clearItems = false)
            val localMsg = event.localizedMessage?.takeIf { it.isNotBlank() } ?: failureMessage
            store.uiStateHolder.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        isPaused = true,
                        errorMessage = localMsg,
                        errorCode = classifiedCode,
                        isDecoderFailure = decoderFailure,
                        lastFailureHttpCode = httpCode,
                    ),
                )
            }
            return
        }

        if (curTarget is ActivePlaybackTarget.JellyfinItemTarget &&
            !curTarget.usingTranscode &&
            !state.jellyfinTranscodeFallbackAttempted &&
            JellyfinClient.shouldFallbackToTranscode(
                errorCode = event.rawErrorCode,
                httpCode = httpCode,
                isUnrecognizedFormat = isUnrecognizedFormat,
                isAudioErr = isAudioErr,
                audioRetryAttempted = state.audioExtensionRetryAttempted,
            )
        ) {
            slot0.markJellyfinTranscodeFallbackAttempted()
            // H09: Fall back to active session start position when player reports 0 before initial seek.
            val resumePos = slot0.currentPositionMs()?.takeIf { it > 0L }
                ?: store.jellyfin.currentSessionStartPositionMs(curTarget.plan.playSessionId)?.takeIf { it > 0L }
                ?: PlaybackConstants.TIME_UNSET
            val expectedSessionGen = store.jellyfin.jellyfinSessionGen.get()
            val jfClient = store.jellyfin.client
            store.showToast(store.str(VmStringKey.JELLYFIN_TRANSCODE_FALLBACK))
            // P1-20: Track Jellyfin transcode fallback coroutine in store.jobs.
            store.jobs.launchTracked(store.parentScope) {
                val cfg = withContext(store.ioDispatcher) { store.jellyfinSecretStore.getJellyfinConfig() }
                if (!cfg.isConfigured || store.jellyfin.jellyfinSessionGen.get() != expectedSessionGen || jfClient == null) return@launchTracked
                val ffmpegOk = store.playbackEngine.supportsJellyfinFfmpegAudio()
                val transcodePlan = runSuspendCatching {
                    withContext(store.ioDispatcher) {
                        val caps = store.storePlatform.deviceCapabilities()
                        SyncRequests.run {
                            jfClient.fetchPlaybackPlanAsync(
                                config = cfg,
                                itemId = curTarget.item.id,
                                forceTranscode = true,
                                deviceName = store.jellyfin.jellyfinDeviceName(),
                                deviceCapabilities = caps,
                                ffmpegAudioAvailable = ffmpegOk,
                            )
                        }
                    }
                }.getOrNull()
                val liveState = store.slotState0Internal()
                if (transcodePlan?.transcodeHlsUrl != null &&
                    liveState != null &&
                    liveState.prepGen == expectedGen &&
                    store.jellyfin.jellyfinSessionGen.get() == expectedSessionGen &&
                    store.activeTarget === curTarget
                ) {
                    if (curTarget.plan.playSessionId != transcodePlan.playSessionId) {
                        mediaPipelines.stopActiveJellyfinSessionIfNeeded(
                            target = curTarget,
                            posMs = resumePos.takeIf { it != PlaybackConstants.TIME_UNSET && it >= 0L } ?: 0L,
                            isPaused = true,
                        )
                    }
                    val upgraded = curTarget.copy(plan = transcodePlan, usingTranscode = true)
                    store.activeTarget = upgraded
                    store.uiStateHolder.update { cur ->
                        cur.copy(singlePlayer = cur.singlePlayer.copy(isJellyfinTranscoding = true, isBuffering = true, errorMessage = null, errorCode = PlaybackErrorCode.NONE))
                    }
                    mediaPipelines.startJellyfinSlotPlayback(
                        upgraded,
                        preferExtAudio = true,
                        initialStartPositionMs = resumePos,
                        preserveTrackOverrides = true,
                    )
                } else if (store.activeTarget === curTarget) {
                    store.uiStateHolder.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = failureMessage,
                                errorCode = classifiedCode,
                                isDecoderFailure = decoderFailure,
                                lastFailureHttpCode = httpCode,
                            ),
                        )
                    }
                }
            }
            return
        }

        fun launchFenced(waitMs: Long, block: (PlayerSlotState) -> Unit) {
            store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_ERROR_RECOVERY) {
                if (waitMs > 0L) delay(waitMs)
                val liveState = store.slotState0Internal() ?: return@launchKeyed
                if (store.hostLifecycle.isHostForeground &&
                    store.playbackEngine.hasSlot(0) &&
                    (liveState.playWhenReady || store.hostLifecycle.pausedByAfrResync || (wasAfrPaused && !store.uiStateHolder.value.singlePlayer.isPaused)) &&
                    liveState.prepGen == expectedGen &&
                    liveState.channelId == expectedChannelId &&
                    store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen
                ) {
                    block(liveState)
                }
            }
        }

        when (disp) {
            PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY -> {
                val altFmt = state.format.alternateLiveFormat()
                val altUrl = if (curTarget is ActivePlaybackTarget.LiveChannel) {
                    StreamUrlResolver.alternateXtreamLiveUrl(state.currentStreamUrl)
                } else null
                slot0.markFormatFlipAttempted()
                val keepDnsIdx = singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, altFmt, keepDnsIdx, true, altUrl)
                }
            }
            PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY -> {
                val useExt = if (isAudioErr) true else state.preferExtensionAudio
                if (isAudioErr) slot0.markAudioExtensionRetryAttempted()
                if (event.isCodecResourceExhausted) slot0.markCodecRetryAttempted()
                val keepDnsIdx = singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, useExt, s.format, keepDnsIdx, true, preservedFlippedLiveUrl(curTarget, s))
                }
            }
            PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF -> {
                if (curTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                    curTarget is ActivePlaybackTarget.PlexItemTarget ||
                    curTarget is ActivePlaybackTarget.CatchupProgram ||
                    curTarget is ActivePlaybackTarget.ReplayVod ||
                    curTarget is ActivePlaybackTarget.IptvVodItem
                ) {
                    if (curTarget !is ActivePlaybackTarget.JellyfinItemTarget &&
                        curTarget !is ActivePlaybackTarget.PlexItemTarget
                    ) {
                        val srcId = store.uiStateHolder.value.singlePlayer.activeSourceId
                        val candidates = withPlaybackSecrets(srcId) { StreamUrlResolver.resolveXtreamBaseCandidates(it) }
                        if (candidates == null) {
                            if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().stop(clearItems = false)
                            store.uiStateHolder.update {
                                it.copy(
                                    singlePlayer = it.singlePlayer.copy(
                                        isBuffering = false,
                                        errorMessage = failureMessage,
                                        errorCode = classifiedCode,
                                        isDecoderFailure = decoderFailure,
                                    ),
                                )
                            }
                            return
                        }
                        val nextDnsIndex = singlePlayerBackupDnsIndex + 1
                        if (nextDnsIndex < candidates.size) {
                            launchFenced(delayMs) { s ->
                                store.showToast(store.str(VmStringKey.ERR_SWITCHING_BACKUP_DNS))
                                startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, StreamFormat.AUTO, nextDnsIndex, false)
                            }
                            return
                        }
                    }
                    // RC-03: Terminal client/not-found HTTP errors on VOD should surface immediately once DNS candidates are exhausted.
                    if (httpCode in setOf(401, 403, 404, 410)) {
                        slot0.stop(clearItems = false)
                        store.uiStateHolder.update {
                            it.copy(
                                singlePlayer = it.singlePlayer.copy(
                                    isBuffering = false,
                                    isPaused = true,
                                    errorMessage = failureMessage,
                                    errorCode = classifiedCode,
                                    isDecoderFailure = decoderFailure,
                                    lastFailureHttpCode = httpCode,
                                ),
                            )
                        }
                        return
                    }
                    val backoffMs = delayMs.coerceAtLeast(1_500L)
                    val keepDnsIdx = singlePlayerBackupDnsIndex
                    launchFenced(backoffMs) { s ->
                        startTargetPlaybackAtDnsIndex(
                            target = curTarget,
                            preferExtAudio = s.preferExtensionAudio,
                            forcedFormat = s.format,
                            backupDnsIndex = keepDnsIdx,
                            preserveTrackOverrides = curTarget !is ActivePlaybackTarget.JellyfinItemTarget &&
                                curTarget !is ActivePlaybackTarget.PlexItemTarget,
                        )
                    }
                    return
                }
                val srcId = store.uiStateHolder.value.singlePlayer.activeSourceId
                val candidates = if (srcId == "jellyfin" || srcId == "plex") {
                    emptyList()
                } else {
                    withPlaybackSecrets(srcId) { StreamUrlResolver.resolveXtreamBaseCandidates(it) }
                }
                if (candidates == null) {
                    if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().stop(clearItems = false)
                    store.uiStateHolder.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = failureMessage,
                                errorCode = classifiedCode,
                                isDecoderFailure = decoderFailure,
                            ),
                        )
                    }
                    return
                }
                val nextDnsIndex = singlePlayerBackupDnsIndex + 1
                if (nextDnsIndex < candidates.size) {
                    launchFenced(delayMs) { s ->
                        store.showToast(store.str(VmStringKey.ERR_SWITCHING_BACKUP_DNS))
                        startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, StreamFormat.AUTO, nextDnsIndex, false)
                    }
                    return
                }
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null) {
                    launchFenced(delayMs) {
                        if (!attemptLivePeerFailover(ch)) {
                            if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().stop(clearItems = false)
                            store.uiStateHolder.update {
                                it.copy(
                                    singlePlayer = it.singlePlayer.copy(
                                        isBuffering = false,
                                        errorMessage = failureMessage,
                                        errorCode = classifiedCode,
                                        isDecoderFailure = decoderFailure,
                                        lastFailureHttpCode = httpCode,
                                    ),
                                )
                            }
                        }
                    }
                    return
                }
                slot0.stop(clearItems = false)
                store.uiStateHolder.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = failureMessage,
                            errorCode = classifiedCode,
                            isDecoderFailure = decoderFailure,
                            lastFailureHttpCode = httpCode,
                        ),
                    )
                }
            }
            PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT -> {
                val srcId = store.uiStateHolder.value.singlePlayer.activeSourceId
                if (httpCode != 429 &&
                    curTarget != null &&
                    curTarget !is ActivePlaybackTarget.JellyfinItemTarget &&
                    curTarget !is ActivePlaybackTarget.PlexItemTarget &&
                    srcId != "jellyfin" &&
                    srcId != "plex"
                ) {
                    val candidates = withPlaybackSecrets(srcId) {
                        StreamUrlResolver.resolveXtreamBaseCandidates(it)
                    }.orEmpty()
                    val nextDnsIndex = singlePlayerBackupDnsIndex + 1
                    if (nextDnsIndex < candidates.size) {
                        launchFenced(delayMs) { s ->
                            store.showToast(store.str(VmStringKey.ERR_SWITCHING_BACKUP_DNS))
                            startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, StreamFormat.AUTO, nextDnsIndex, false)
                        }
                        return
                    }
                }
                // RC-03: Non-live VOD/offline items must surface an actionable error instead of waiting silently on a black screen.
                if (!isLive || curTarget == null) {
                    slot0.stop(clearItems = false)
                    store.uiStateHolder.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                isPaused = true,
                                errorMessage = failureMessage,
                                errorCode = classifiedCode,
                                isDecoderFailure = decoderFailure,
                                lastFailureHttpCode = httpCode,
                            ),
                        )
                    }
                    return
                }
                val msg = if (httpCode == 429) {
                    store.str(VmStringKey.ERR_RATE_LIMIT_RETRYING, delayMs / 1000L)
                } else {
                    store.str(VmStringKey.ERR_STREAM_INTERRUPTED_RETRYING, delayMs / 1000L)
                }
                store.showToast(msg)
                val keepDnsIdx = singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, s.format, keepDnsIdx, true, preservedFlippedLiveUrl(curTarget, s))
                }
            }
            PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE,
            PlaybackEventDisposition.FALLBACK_SINGLE_VIEW,
            -> {
                slot0.stop(clearItems = false)
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null && httpCode != 429) {
                    store.feedHealthStoreInternal.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = store.storePlatform.currentTimeMs())
                    store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStoreInternal.unhealthyChannelIds()) }
                }
                store.uiStateHolder.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = failureMessage,
                            errorCode = classifiedCode,
                            isDecoderFailure = decoderFailure,
                            lastFailureHttpCode = httpCode,
                        ),
                    )
                }
            }
        }
    }

    private fun findNextPeer(current: ChannelEntity): ChannelEntity? {
        val state = store.uiStateHolder.value
        val projected = store.catalogProjection.enabledChannelsById[current.channelId] ?: current
        val explicitBackupId = state.channelPrefs[current.channelId]?.backupChannelId?.trim().orEmpty()
        if (explicitBackupId.isNotEmpty() && explicitBackupId !in singleSessionTriedChannelIds) {
            val explicitMatch = state.allEnabledChannels.firstOrNull {
                it.channelId == explicitBackupId && store.parentalSession.allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (explicitMatch != null) return explicitMatch
        }
        val sourceTypeById = state.sources.associate { it.id to it.sourceType }
        val sp = state.singlePlayer
        val sortedOpts = sp.feedOptions
            .filter { it.channelId !in singleSessionTriedChannelIds }
            .sortedWith(
                compareBy<GameFeedOption>(
                    { store.feedHealthStoreInternal.healthTier(it.channelId).first },
                    { sp.gameId == null && store.catalogProjection.enabledChannelsById[it.channelId]?.canonicalKey != projected.canonicalKey },
                    { store.catalogProjection.enabledChannelsById[it.channelId]?.let { ch -> store.reliabilityInternal.penalty(ch.sourceId) } ?: 0 },
                ),
            )
        for (opt in sortedOpts) {
            val match = state.allEnabledChannels.firstOrNull {
                it.channelId == opt.channelId && store.parentalSession.allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (match != null && ChannelGrouping.allowsAutomaticPeer(projected, match) &&
                !DispatcharrFailoverPolicy.isRedundantHop(current, match, sourceTypeById)
            ) return match
        }
        val idx = store.sports.catalogIndex ?: return null
        return idx.getFailoverPeers(
            ch = projected,
            triedIds = singleSessionTriedChannelIds,
            providerPenalties = store.providerHealth.value.mapValues { it.value.penalty },
            healthTiers = store.feedHealthStoreInternal.healthSnapshot(),
            verifiedStats = state.verifiedStreamStats,
        ).mapNotNull { store.catalogProjection.enabledChannelsById[it.channelId] }.firstOrNull {
            ChannelGrouping.allowsAutomaticPeer(projected, it) &&
                store.parentalSession.allowsChannelWithPrefs(it, state.parent, state.channelPrefs) &&
                !DispatcharrFailoverPolicy.isRedundantHop(current, it, sourceTypeById)
        }
    }

    // ==================== UP-NEXT, EPISODE SWITCHER & MEDIA SEGMENTS ====================

    private fun startUpNextCountdown(expectedTarget: ActivePlaybackTarget?) {
        val initialSec = UpNextPlaybackPolicy.COUNTDOWN_SEC
        store.setUpNextCountdownSecInternal(initialSec)
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = initialSec)) }
        store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_UP_NEXT) {
            for (sec in initialSec downTo 1) {
                if (!store.hostLifecycle.isHostForeground || store.activeTarget !== expectedTarget || !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) {
                    store.setUpNextCountdownSecInternal(0)
                    store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
                    return@launchKeyed
                }
                store.setUpNextCountdownSecInternal(sec)
                delay(1_000L)
            }
            store.setUpNextCountdownSecInternal(0)
            store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
            if (store.hostLifecycle.isHostForeground && store.activeTarget === expectedTarget && store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) {
                playNextEpisode()
            }
        }
    }

    fun confirmUpNextNow() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
        playNextEpisode()
    }

    fun cancelUpNextCountdown() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
    }

    fun playNextEpisode() {
        store.jobs.cancel(HostLifecycleCoordinator.JOB_UP_NEXT)
        store.setUpNextCountdownSecInternal(0)
        store.uiStateHolder.update { cur ->
            if (cur.singlePlayer.upNextCountdownSec == 0) cur
            else cur.copy(singlePlayer = cur.singlePlayer.copy(upNextCountdownSec = 0))
        }
        when (val target = store.activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                val st = store.uiStateHolder.value
                if (!mediaPipelines.isIptvVodItemAllowed(target.item, st)) return
                val nextEp = target.nextEpisode ?: return
                val allEps = target.episodeQueue.ifEmpty {
                    st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
                }
                val idx = allEps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) allEps.getOrNull(idx + 1) else null
                mediaPipelines.openIptvVodPlayback(target.item, episode = nextEp, nextEpisode = following, episodeQueue = allEps, startOver = true)
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val st = store.uiStateHolder.value
                val rawEps = target.episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }
                val allowedEps = rawEps.filter { mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                val nextEp = target.nextEpisode?.takeIf { mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                    ?: run {
                        val curIdx = allowedEps.indexOfFirst { it.id == target.item.id }
                        if (curIdx >= 0) allowedEps.getOrNull(curIdx + 1) else null
                    }
                    ?: return
                val idx = allowedEps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) allowedEps.getOrNull(idx + 1) else null
                mediaPipelines.openJellyfinPlayback(nextEp, nextEpisode = following, episodeQueue = allowedEps, startOver = true)
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val st = store.uiStateHolder.value
                val rawEps = target.episodeQueue.ifEmpty { st.plex.detailChildren }
                val allowedEps = rawEps.filter { mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                val nextEp = target.nextEpisode?.takeIf { mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                    ?: run {
                        val curIdx = allowedEps.indexOfFirst { it.ratingKey == target.item.ratingKey }
                        if (curIdx >= 0) allowedEps.getOrNull(curIdx + 1) else null
                    }
                    ?: return
                val idx = allowedEps.indexOfFirst { it.ratingKey == nextEp.ratingKey }
                val following = if (idx >= 0) allowedEps.getOrNull(idx + 1) else null
                mediaPipelines.openPlexPlayback(nextEp, nextEpisode = following, episodeQueue = allowedEps, startOver = true)
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val nowEpochSec = store.storePlatform.currentTimeMs() / 1000L
                val nextCu = target.nextProgram ?: UpNextPlaybackPolicy.findNextCatchupProgram(
                    channelPrograms = store.uiStateHolder.value.epgByChannelId[target.channel.channelId].orEmpty(),
                    current = target.program,
                    nowEpochSec = nowEpochSec,
                    isCatchupAvailable = { StreamUrlResolver.isCatchupAvailable(target.channel, it, nowEpochSec) },
                ) ?: return
                openCatchupProgram(
                    channel = target.channel,
                    program = nextCu,
                    gameId = target.gameId,
                    originTeamKey = target.originTeamKey,
                    startOver = true,
                )
            }
            else -> Unit
        }
    }

    fun getAdjacentSeriesEpisodes(): List<ActiveSeriesEpisodeOption> {
        val st = store.uiStateHolder.value
        val options = st.singlePlayer.adjacentEpisodes
        if (options.isEmpty()) return emptyList()
        return when (val target = store.activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                if (!mediaPipelines.isIptvVodItemAllowed(target.item, st)) emptyList() else options
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val allowedIds = target.episodeQueue
                    .filter { mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                    .mapTo(HashSet()) { it.id }
                if (allowedIds.isEmpty()) {
                    val allowedFallback = st.jellyfin.detailEpisodes
                        .filter { mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                        .mapTo(HashSet()) { it.id }
                    options.filter { it.episodeId in allowedFallback }
                } else {
                    options.filter { it.episodeId in allowedIds }
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val allowedIds = target.episodeQueue
                    .filter { mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                    .mapTo(HashSet()) { it.ratingKey }
                if (allowedIds.isEmpty()) {
                    val allowedFallback = st.plex.detailChildren
                        .filter { mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                        .mapTo(HashSet()) { it.ratingKey }
                    options.filter { it.episodeId in allowedFallback }
                } else {
                    options.filter { it.episodeId in allowedIds }
                }
            }
            else -> options
        }
    }

    fun switchActiveSeriesEpisode(episodeId: String): Boolean {
        val cleanId = episodeId.trim()
        if (cleanId.isEmpty()) return false
        val st = store.uiStateHolder.value
        return when (val target = store.activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                if (!mediaPipelines.isIptvVodItemAllowed(target.item, st)) return false
                val eps = target.episodeQueue.ifEmpty {
                    st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
                }
                val idx = eps.indexOfFirst { it.id == cleanId }
                if (idx < 0) return false
                mediaPipelines.openIptvVodPlayback(
                    item = target.item,
                    episode = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val eps = target.episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }
                    .filter { mediaPipelines.isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                val idx = eps.indexOfFirst { it.id == cleanId }
                if (idx < 0) return false
                mediaPipelines.openJellyfinPlayback(
                    item = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val eps = target.episodeQueue.ifEmpty { st.plex.detailChildren }
                    .filter { mediaPipelines.isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                val idx = eps.indexOfFirst { it.ratingKey == cleanId }
                if (idx < 0) return false
                mediaPipelines.openPlexPlayback(
                    item = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            else -> false
        }
    }

    fun skipActiveMediaSegment() {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.isLiveStream || !store.playbackEngine.hasSlot(0)) return
        val handle = store.slot0HandleInternal()
        // P1-16: Convert local multi-part Plex time to title time and seek via seekToSinglePlayer.
        val posMs = playerTitlePosition(handle.currentPositionMs() ?: 0L)
        val segment = store.jellyfin.activeSkipSegment(posMs) ?: return
        val targetMs = segment.endMs.coerceAtLeast(posMs)
        seekToSinglePlayerInternal(targetMs, requireSeekable = false)
    }

    fun evaluateJellyfinAutoSkipAtPosition(positionMs: Long): JellyfinMediaSegment? {
        if (!store.playbackEngine.hasSlot(0)) return null
        // P1-16: Accept either already-title-time (PlayerScreen) or raw local part time (Apple/Swift)
        // without double-offsetting, and jump via seekToSinglePlayerInternal so multi-part Plex spans convert accurately.
        val span = activePlexSpan()
        val titlePosMs = if (span != null) {
            val local = store.slot0HandleInternal().currentPositionMs()?.coerceAtLeast(0L)
            val expectedTitle = local?.let(span::titleTime)
            when {
                expectedTitle != null && abs(positionMs - expectedTitle) <= abs(positionMs - local) -> positionMs
                span.contains(positionMs) -> positionMs
                else -> span.titleTime(positionMs)
            }
        } else {
            positionMs
        }
        return store.jellyfin.evaluateAutoSkipAtPosition(titlePosMs) { targetMs ->
            seekToSinglePlayerInternal(targetMs, requireSeekable = false)
        }
    }

    fun buildActivePlexSeekPreview(positionMs: Long): JellyfinTrickplayTileSpec? {
        val target = store.activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return null
        val state = store.uiStateHolder.value
        if (!state.enabledModules.plex || state.plex.homeSessionLocked || target.plan.isOffline) return null
        val base = state.plex.activeBaseUrl.trimEnd('/')
        if (base.isBlank() || base != target.plan.apiBaseUrl.trimEnd('/')) return null
        val path = target.item.primaryMedia?.seekPreviewPath(positionMs) ?: return null
        return JellyfinTrickplayTileSpec(
            imageUrl = base + path,
            authHeaderValue = "",
            allowPrivateLan = target.plan.allowPrivateLan,
            tileIndex = 0,
            row = 0,
            column = 0,
            tileWidthPx = 160,
            tileHeightPx = 90,
            gridColumns = 1,
            gridRows = 1,
            offsetInTileMs = 0,
            sessionOnly = true,
        )
    }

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
        val candidatePool: Collection<ChannelEntity> = if (store.catalogProjection.rawEnabledChannelsById.isNotEmpty()) {
            val seen = LinkedHashMap<String, ChannelEntity>()
            if (channel.canonicalKey.isNotEmpty()) {
                for (c in store.catalogProjection.rawChannelsByFeedKey[channel.canonicalKey].orEmpty()) seen[c.channelId] = c
            }
            if (channel.tvgIdLower.isNotEmpty()) {
                for (c in store.catalogProjection.rawChannelsByTvgIdLower[channel.tvgIdLower].orEmpty()) seen[c.channelId] = c
            }
            if (normTitle.isNotEmpty()) {
                for (c in store.catalogProjection.rawChannelsByNormTitle[normTitle].orEmpty()) seen[c.channelId] = c
            }
            seen.values
        } else {
            state.allEnabledChannels
        }
        val peers = candidatePool.filter { cand ->
            cand.channelId != channel.channelId &&
                ChannelGrouping.allowsAutomaticPeer(
                    store.catalogProjection.enabledChannelsById[channel.channelId] ?: channel,
                    store.catalogProjection.enabledChannelsById[cand.channelId] ?: cand,
                ) &&
                store.parentalSession.allowsChannelWithPrefs(cand, effRules, state.channelPrefs, state.activeProfile) &&
                (
                    (cand.sourceId == channel.sourceId &&
                        ((channel.canonicalKey.isNotEmpty() && cand.canonicalKey == channel.canonicalKey) ||
                            (channel.tvgIdLower.isNotEmpty() && cand.tvgIdLower == channel.tvgIdLower) ||
                            (normTitle.isNotEmpty() && ParentalGate.normalizeTitleForMatch(cand.title) == normTitle))) ||
                        (channel.canonicalKey.isNotEmpty() && cand.canonicalKey == channel.canonicalKey &&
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
            val targetCh = store.uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == matched.channelId }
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
        )
        val chosenVariantId = matched?.variantId ?: candidateUrl
        val updatedVariants = if (matched != null) {
            variants
        } else {
            variants + StreamVariantOption(
                variantId = chosenVariantId,
                label = "Alternate Stream",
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
        return RecordingHandoff.supportedInput(desktop, slot.activeEngineBackend, liveRequest(raw)?.url ?: return false)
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
        closeSinglePlayer()
        store.selectSection(NavSection.RECORDINGS)
        // P1-20: Track both outer scheduling launch and replaceable watchRecordingJob in store.jobs.
        store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            var scheduled: Recording? = null
            val failure = store.dvr.addRecording(channel, title, startMs, endMs, 0, postPadding) { scheduled = it }
            if (failure != null) {
                store.showToast(failure)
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
}
