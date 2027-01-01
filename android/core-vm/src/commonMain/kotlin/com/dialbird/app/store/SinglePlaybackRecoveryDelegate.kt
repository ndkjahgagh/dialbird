package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.NavSection
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.player.UpNextPlaybackPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.PlexEndDecision
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.player.alternateLiveFormat
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.ConversionEvidence
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.recoverableTileTransport
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.decoderLabel
import com.dialbird.app.data.config.runSuspendCatching
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext


/**
 * Phase 2 (`R2`): Decoder switching, stream retry, live peer/backup-feed failover, EOF handling,
 * and slot error recovery extracted from [SinglePlaybackCoordinator].
 */
internal class SinglePlaybackRecoveryDelegate(
    private val store: DialbirdStore,
    private val playback: SinglePlaybackCoordinator,
) {
    internal var liveTuneLimitMs = 30_000L
    private var lastTuneFailure: SlotFailure? = null
    // P02: Session-scoped set of attempted (planKey, failureCause) recovery pairs so loops cannot repeat.
    private val attemptedRecoveryKeys = mutableSetOf<String>()

    internal fun clearSessionRecoveryKeys() {
        attemptedRecoveryKeys.clear()
    }

    private fun recordRecovery(action: PlaybackRecoveryAction, detailCode: String = "") {
        val sessionId = store.uiStateHolder.value.singlePlayer.activeChannelId.orEmpty().ifBlank { "slot0" }
        store.uxPersonalization.recordRecoveryEvent(
            sessionId = sessionId,
            selectionRevision = playback.currentSelectionRevision(),
            action = action,
            detailCode = detailCode,
        )
    }

    // ==================== DECODER SWITCH, RETRY, FAILOVER & RECOVERY ====================

    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) {
        val target = store.activeTarget
        val offlineDl = playback.activeOfflineDownload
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
        store.circuitBreaker.resetChannelFailures(store.slotState0Internal()?.currentStreamUrl)
        if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().resetRetryFlags()
        }
        val preferExt = mode == VideoDecoderMode.SOFTWARE
        if (mode == VideoDecoderMode.SOFTWARE) {
            recordRecovery(PlaybackRecoveryAction.SW_DECODER_FALLBACK, "user_switch")
        }
        val currentPlayWhenReady = store.slotState0Internal()?.playWhenReady ?: true
        if (target is ActivePlaybackTarget.LiveChannel && currentPlayWhenReady) startTuneDeadline()
        val currentPos = (if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().currentPositionMs() else null)
            ?.takeIf { it > 0L }
            ?.let(playback::playerTitlePosition)
            ?: playback.rememberedNonLivePositionMs()
            ?: PlaybackConstants.TIME_UNSET
        if (target == null && offlineDl != null) {
            playback.mediaPipelines.openOfflineDownloadInPlayer(
                download = offlineDl,
                preferExtAudio = preferExt,
                playWhenReady = currentPlayWhenReady,
                overrideStartPositionMs = currentPos,
                preserveDecoderOverride = mode,
            )
            store.showToast(store.str(VmStringKey.ERR_VIDEO_DECODER_SET, store.strings.decoderLabel(mode)))
            return
        }
        when (target!!) {
            is ActivePlaybackTarget.LiveChannel -> playback.startChannelPlayback(
                channel = target.channel,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                playWhenReady = currentPlayWhenReady,
            )
            is ActivePlaybackTarget.CatchupProgram -> playback.startCatchupPlayback(
                channel = target.channel,
                program = target.program,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                initialStartPositionMs = currentPos,
            )
            is ActivePlaybackTarget.ReplayVod -> playback.startReplayPlayback(
                replay = target.replay,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                initialStartPositionMs = currentPos,
            )
            is ActivePlaybackTarget.IptvVodItem -> playback.mediaPipelines.startIptvVodPlayback(
                target = target,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
                initialStartPositionMs = currentPos,
            )
            is ActivePlaybackTarget.JellyfinItemTarget -> playback.mediaPipelines.startJellyfinSlotPlayback(
                target = target,
                preferExtAudio = preferExt,
                initialStartPositionMs = currentPos,
                resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
            )
            is ActivePlaybackTarget.PlexItemTarget -> playback.mediaPipelines.startPlexSlotPlayback(
                target = target,
                preferExtAudio = preferExt,
                initialTitlePositionMs = currentPos,
                resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
            )
            is ActivePlaybackTarget.LocalMediaItem -> playback.mediaPipelines.startLocalMediaSlotPlayback(
                target = target,
                initialPartPositionMs = currentPos,
                preferExtAudio = preferExt,
                resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
            )
        }
        store.showToast(store.str(VmStringKey.ERR_VIDEO_DECODER_SET, store.strings.decoderLabel(mode)))
    }

    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) {
        val target = store.activeTarget
        val offlineDl = playback.activeOfflineDownload
        if (target == null && offlineDl == null) return
        playback.waitingForConnectivitySlot0 = false
        playback.accountRefusals.clear()
        val rememberedPos = playback.rememberedNonLivePositionMs()
        val curOfflinePos = if (target == null && offlineDl != null && store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L }
                ?: rememberedPos
                ?: PlaybackConstants.TIME_UNSET
        } else {
            rememberedPos ?: PlaybackConstants.TIME_UNSET
        }
        val nextDecoderOverride = if (forceSoftwareDecoder) {
            VideoDecoderMode.SOFTWARE
        } else {
            store.uiStateHolder.value.singlePlayer.videoDecoderOverride
        }
        val effectivePreferExtAudio = forceSoftwareDecoder || nextDecoderOverride == VideoDecoderMode.SOFTWARE
        recordRecovery(
            if (forceSoftwareDecoder) PlaybackRecoveryAction.SW_DECODER_FALLBACK else PlaybackRecoveryAction.MANUAL_RETRY,
            if (forceSoftwareDecoder) "force_sw" else "manual_retry",
        )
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
        store.circuitBreaker.resetChannelFailures(store.slotState0Internal()?.currentStreamUrl)
        if (store.playbackEngine.hasSlot(0)) {
            store.slot0HandleInternal().resetRetryFlags()
        }
        if (target == null && offlineDl != null) {
            playback.mediaPipelines.openOfflineDownloadInPlayer(
                download = offlineDl,
                preferExtAudio = effectivePreferExtAudio,
                playWhenReady = resumePlayback,
                overrideStartPositionMs = curOfflinePos,
                preserveDecoderOverride = nextDecoderOverride,
            )
            return
        }
        if (target is ActivePlaybackTarget.LiveChannel && resumePlayback) startTuneDeadline()
        when (target!!) {
            is ActivePlaybackTarget.LiveChannel -> playback.startChannelPlayback(
                channel = target.channel,
                preferExtAudio = effectivePreferExtAudio,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                playWhenReady = resumePlayback,
            )
            is ActivePlaybackTarget.CatchupProgram -> playback.startCatchupPlayback(
                channel = target.channel,
                program = target.program,
                preferExtAudio = effectivePreferExtAudio,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = resumePlayback,
                initialStartPositionMs = rememberedPos
                    ?: playback.resolveResumablePositionMs(playback.catchupProgressKey(target.channel.channelId, target.program)),
            )
            is ActivePlaybackTarget.ReplayVod -> playback.startReplayPlayback(
                replay = target.replay,
                preferExtAudio = effectivePreferExtAudio,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = resumePlayback,
                initialStartPositionMs = rememberedPos
                    ?: playback.resolveResumablePositionMs(PlaybackProgressEntity.buildKey("replay", target.replay.replayId)),
            )
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val resumePos = rememberedPos
                    ?: playback.resolveResumablePositionMs(PlaybackProgressEntity.buildKey("iptv_vod", itemId))
                        .takeIf { it != PlaybackConstants.TIME_UNSET }
                    ?: playback.resolveResumablePositionMs(PlaybackProgressEntity.buildKey("vod", itemId))
                playback.mediaPipelines.startIptvVodPlayback(
                    target = target,
                    preferExtAudio = effectivePreferExtAudio,
                    forcedFormat = StreamFormat.AUTO,
                    useBackupDns = false,
                    resume = true,
                    resumePlayback = resumePlayback,
                    initialStartPositionMs = resumePos,
                )
            }
            // P1-14 + M46: Preserve videoDecoderOverride, preferExtAudio, resumePlayback, and remembered position across retries.
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val bgResumePos = store.jellyfin.jellyfinBackgroundResumePosMs
                store.jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                val curPos = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().currentPositionMs()?.takeIf { it > 0L } else null
                playback.mediaPipelines.openJellyfinPlaybackInternal(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    forceTranscode = forceSoftwareDecoder || target.usingTranscode,
                    overrideStartPositionMs = curPos
                        ?: rememberedPos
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
                    store.slot0HandleInternal().currentPositionMs()?.let(playback::playerTitlePosition)?.takeIf { it > 0L }
                } else null
                playback.mediaPipelines.planPlexPlayback(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    modeOverride = if (forceSoftwareDecoder) PlexPlaybackMode.CONTROLLED_TRANSCODE else target.plan.playbackMode,
                    overrideStartPositionMs = curPos
                        ?: rememberedPos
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
            is ActivePlaybackTarget.LocalMediaItem -> {
                val curPos = playback.confirmedSlot0PositionMs()?.takeIf { it > 0L }
                    ?: rememberedPos
                    ?: PlaybackConstants.TIME_UNSET
                playback.mediaPipelines.startLocalMediaSlotPlayback(
                    target = target,
                    initialPartPositionMs = curPos,
                    preferExtAudio = effectivePreferExtAudio,
                    resumePlayback = resumePlayback,
                )
            }
        }
    }

    /** `P1-20`: Shared live peer transition cancelling stale recovery jobs and refreshing EPG/variants. */
    private fun transitionLivePlayerToPeer(peer: ChannelEntity, nextFeedIdx: Int) {
        playback.cancelSlot0Recovery(keepTuneDeadline = true)
        val st = store.uiStateHolder.value
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val nowProg = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[peer.channelId].orEmpty(), nowSec).first
        val peerDisplayTitle = store.catalogProjection.resolveDisplayChannelTitle(peer, st)
        val canStartOver = peer.hasCatchup && nowProg != null &&
            StreamUrlResolver.isCatchupAvailable(peer, nowProg, nowSec) &&
            !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays)
        val peerVariants = playback.buildChannelStreamVariants(peer, st)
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
                    currentProgramProviderStartSec = nowProg?.providerStartEpochSec(),
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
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
        playback.startChannelPlayback(peer, preferExtAudio = false, forcedFormat = StreamFormat.AUTO, useBackupDns = false)
        if (nowProg == null) {
            playback.maybeFetchXtreamShortEpg(peer, preferredDnsIndex = 0)
        }
    }

    fun tryNextBackupFeed() {
        val sp = store.uiStateHolder.value.singlePlayer
        if (!sp.isLiveStream) {
            retryCurrentStream(forceSoftwareDecoder = false)
            return
        }
        val current = sp.activeChannelId?.let(playback::lookupEnabledChannelById) ?: return
        playback.accountRefusals.clear()
        playback.singleSessionTriedChannelIds.add(current.channelId)
        selectAllowedPeer(current) { peer ->
            if (peer == null) store.showToast(store.str(VmStringKey.ERR_NO_BACKUP_FEED))
            else openBackupPeer(peer)
        }
    }

    private fun openBackupPeer(peer: ChannelEntity) {
        val sp = store.uiStateHolder.value.singlePlayer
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
        startTuneDeadline()
    }

    /**
     * Reports the next backup feed, or null when none is left. Runs peer selection off Main on
     * [DialbirdStore.defaultDispatcher] (protecting against lazy failover index construction), checks
     * [SinglePlaybackCoordinator.singlePlayerTargetSeq] on return to Main, and for restricted profiles
     * verifies the current programme rating before reporting.
     */
    private fun selectAllowedPeer(current: ChannelEntity, onSelected: (ChannelEntity?) -> Unit) {
        val start = store.uiStateHolder.value
        val sequence = playback.singlePlayerTargetSeq
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_ERROR_RECOVERY, store.mainImmediate) {
            while (true) {
                val snap = store.uiStateHolder.value
                // Both peer selection and the broadcast rating check suspend. Start again if
                // a profile edit, newly hidden feed, or reordered backup arrived in the meantime.
                fun selectionChanged(state: MainUiState): Boolean =
                    snap.effectiveParentRules != state.effectiveParentRules || snap.activeProfile != state.activeProfile ||
                        snap.catalogRevision != state.catalogRevision || snap.channelPrefs !== state.channelPrefs ||
                        snap.sources !== state.sources
                val triedSnapshot = playback.singleSessionTriedChannelIds.toHashSet()
                val backupOriginId = playback.liveBackupOriginId ?: current.channelId
                val refusedSnapshot = HashMap(playback.accountRefusals)
                val rawById = store.catalogProjection.rawEnabledChannelsById
                val enabledById = store.catalogProjection.enabledChannelsById
                val sportsIndex = store.sports.catalogIndex
                val providerPenalties = store.providerHealth.value.mapValues { it.value.penalty }
                val healthSnapshot = store.feedHealthStore.healthSnapshot()
                val peer = withContext(store.defaultDispatcher) {
                    findNextPeer(
                        current = current,
                        state = snap,
                        triedIds = triedSnapshot,
                        backupOriginId = backupOriginId,
                        accountRefusals = refusedSnapshot,
                        rawById = rawById,
                        enabledById = enabledById,
                        sportsIndex = sportsIndex,
                        providerPenalties = providerPenalties,
                        healthSnapshot = healthSnapshot,
                    )
                }
                ensureActive()
                val afterSearch = store.uiStateHolder.value
                if (sequence != playback.singlePlayerTargetSeq || start.activeProfile.id != afterSearch.activeProfile.id ||
                    afterSearch.isProfileSelectionRequired || !afterSearch.singlePlayer.isSinglePlayerOpen ||
                    afterSearch.singlePlayer.activeChannelId != current.channelId
                ) return@launchKeyed
                if (selectionChanged(afterSearch)) continue
                if (!afterSearch.effectiveParentRules.restricted) {
                    onSelected(peer)
                    return@launchKeyed
                }
                val allowed = peer == null ||
                    runSuspendCatching { store.epgGuide.allowsCurrentBroadcast(peer) }.getOrDefault(false)
                ensureActive()
                val now = store.uiStateHolder.value
                if (sequence != playback.singlePlayerTargetSeq || start.activeProfile.id != now.activeProfile.id ||
                    now.isProfileSelectionRequired || !now.singlePlayer.isSinglePlayerOpen ||
                    now.singlePlayer.activeChannelId != current.channelId
                ) return@launchKeyed
                if (selectionChanged(now)) continue
                if (allowed) {
                    onSelected(peer)
                    return@launchKeyed
                }
                if (peer != null) playback.singleSessionTriedChannelIds.add(peer.channelId)
            }
        }
    }

    /** An account that is out of connections ([refused]) says nothing about the health of [ch]. */
    private fun attemptLivePeerFailover(ch: ChannelEntity, refused: Boolean = false, onNoPeer: () -> Unit) {
        if (!refused) {
            store.feedHealthStore.recordFailure(ch.channelId, ch.title, nowMs = store.storePlatform.currentTimeMs())
            store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStore.unhealthyChannelIds()) }
        }
        playback.singleSessionTriedChannelIds.add(ch.channelId)
        selectAllowedPeer(ch) { peer -> if (peer == null) onNoPeer() else failOverToPeer(peer) }
    }

    private fun failOverToPeer(peer: ChannelEntity) {
        recordRecovery(PlaybackRecoveryAction.PEER_FAILOVER, peer.sourceId)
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
        return playback.withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            val source = state.sources.firstOrNull { it.id == channel.sourceId }
            val catchupOffsetMin = state.sourceCatchupOffsets[channel.sourceId] ?: 0
            val activeCatchup = (store.activeTarget as? ActivePlaybackTarget.CatchupProgram)
                ?.takeIf { it.isManualArchive && it.channel.channelId == channel.channelId && it.program.id == program.id }
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val nowSec = store.storePlatform.currentTimeMs() / 1000L
            val quota = playback.quotaFor(state, channel.sourceId)
            val preferredEngine = store.settings.resolveChannelPreferredEngine(channel.channelId, state)
            playback.orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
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
                    playback.resolveCatchupWithSyntheticFallbackAtDnsIndex(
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
        return playback.withPlaybackSecrets(replay.sourceId, preparingSinglePlayer) { secrets ->
            val state = store.uiStateHolder.value
            val source = state.sources.firstOrNull { it.id == replay.sourceId }
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val quota = playback.quotaFor(state, replay.sourceId)
            val preferredEngine = store.settings.resolveChannelPreferredEngine(replay.replayId, state)
            playback.orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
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
        val preferredDns = playback.singlePlayerBackupDnsIndex.coerceAtLeast(0)
        return when (target) {
            is ActivePlaybackTarget.LiveChannel -> {
                val dnsIdx = if ((store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel?.channelId == target.channel.channelId) {
                    preferredDns
                } else 0
                playback.liveRequestCandidates(target.channel, preferredDnsIndex = dnsIdx)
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
                playback.mediaPipelines.iptvVodRequestCandidates(target.item, target.episode, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to label }
            }
            is ActivePlaybackTarget.JellyfinItemTarget ->
                listOf(playback.mediaPipelines.buildJellyfinPlaybackRequest(target.plan, target.usingTranscode)) to target.item.name
            is ActivePlaybackTarget.PlexItemTarget ->
                listOf(playback.mediaPipelines.buildPlexPlaybackRequest(target.plan, target.item.ratingKey)) to target.item.title
            is ActivePlaybackTarget.LocalMediaItem -> null
            null -> {
                val state = store.uiStateHolder.value
                val ch = state.singlePlayer.activeChannelId?.let(playback::lookupEnabledChannelById) ?: return null
                playback.liveRequestCandidates(ch, preferredDnsIndex = preferredDns)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to ch.title }
            }
        }
    }

    private fun startTargetPlaybackAtDnsIndex(
        target: ActivePlaybackTarget?,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        preserveTrackOverrides: Boolean,
        overrideUrl: String? = null,
        resumePlayback: Boolean? = null,
    ) {
        val handle = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal() else null
        // M32: Preserve intended/last-good non-live position when non-Media3 engines report 0 after a failed open.
        val fallbackNonLivePos = handle?.currentPositionMs()?.takeIf { it > 0L }?.let(playback::playerTitlePosition)
            ?: playback.rememberedNonLivePositionMs()
            ?: PlaybackConstants.TIME_UNSET
        when (target) {
            is ActivePlaybackTarget.LiveChannel ->
                playback.startChannelPlaybackAtDnsIndex(
                    channel = target.channel,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    overrideUrl = overrideUrl,
                    playWhenReady = resumePlayback ?: true,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.CatchupProgram ->
                playback.startCatchupPlaybackAtDnsIndex(
                    channel = target.channel,
                    program = target.program,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    initialStartPositionMs = fallbackNonLivePos,
                    resumePlayback = resumePlayback,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.ReplayVod ->
                playback.startReplayPlaybackAtDnsIndex(
                    replay = target.replay,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    initialStartPositionMs = fallbackNonLivePos,
                    resumePlayback = resumePlayback,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.IptvVodItem ->
                playback.mediaPipelines.startIptvVodPlaybackAtDnsIndex(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    initialStartPositionMs = fallbackNonLivePos,
                    resumePlayback = resumePlayback,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.JellyfinItemTarget ->
                playback.mediaPipelines.startJellyfinSlotPlayback(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    initialStartPositionMs = fallbackNonLivePos,
                    resumePlayback = resumePlayback ?: true,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.PlexItemTarget ->
                playback.mediaPipelines.startPlexSlotPlayback(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    initialTitlePositionMs = fallbackNonLivePos,
                    resumePlayback = resumePlayback ?: true,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.LocalMediaItem ->
                playback.mediaPipelines.startLocalMediaSlotPlayback(
                    target = target,
                    initialPartPositionMs = fallbackNonLivePos,
                    preferExtAudio = preferExtAudio,
                    resumePlayback = resumePlayback ?: true,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            null -> {
                val offlineDl = playback.activeOfflineDownload
                if (offlineDl != null) {
                    playback.mediaPipelines.openOfflineDownloadInPlayer(
                        download = offlineDl,
                        preferExtAudio = preferExtAudio,
                        playWhenReady = resumePlayback ?: true,
                        overrideStartPositionMs = fallbackNonLivePos,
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

    /** Opens a stalled live channel again at the same address. The limits of the other recovery steps stay as they are. */
    internal fun reconnectStalledLive(slot: PlayerSlotState) {
        recordRecovery(PlaybackRecoveryAction.STALL_RECONNECT, slot.format.name)
        val target = store.activeTarget
        startTargetPlaybackAtDnsIndex(
            target = target,
            preferExtAudio = slot.preferExtensionAudio,
            forcedFormat = slot.format,
            backupDnsIndex = playback.singlePlayerBackupDnsIndex,
            preserveTrackOverrides = true,
            overrideUrl = preservedFlippedLiveUrl(target, slot),
        )
    }

    // M186: Reopen slot 0 at the same DNS index when device connectivity returns after an offline pause.
    internal fun onConnectivityRestored() {
        if (!playback.waitingForConnectivitySlot0) return
        val st = store.uiStateHolder.value
        if (!st.singlePlayer.isSinglePlayerOpen) {
            playback.waitingForConnectivitySlot0 = false
            return
        }
        if (!store.hostLifecycle.isHostForeground && !store.hostLifecycle.backgroundLiveAudioActive) return
        val intent = playback.offlinePlayIntent
        val target = store.activeTarget
        val dnsIdx = playback.waitingForConnectivityDnsIndex
        playback.waitingForConnectivitySlot0 = false
        val prefExt = store.slotState0Internal()?.preferExtensionAudio == true ||
            st.singlePlayer.videoDecoderOverride == VideoDecoderMode.SOFTWARE
        store.jobs.launchTracked(store.parentScope, store.mainImmediate) {
            if (store.activeTarget !== target || !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen) return@launchTracked
            if (target is ActivePlaybackTarget.LiveChannel && intent) startTuneDeadline()
            startTargetPlaybackAtDnsIndex(
                target = target,
                resumePlayback = intent,
                preferExtAudio = prefExt,
                forcedFormat = StreamFormat.AUTO,
                backupDnsIndex = dnsIdx,
                preserveTrackOverrides = true,
            )
        }
    }

    private fun stopBackgroundLiveAudio(hasSlot0: Boolean) {
        store.hostLifecycle.backgroundLiveAudioActive = false
        store.hostLifecycle.pausedByBackgroundStop = true
        if (hasSlot0) store.slot0HandleInternal().stop(clearItems = false)
        store.playbackServiceHook.stop()
    }

    /** In the background only live audio may recover, and only [MAX_BG_LIVE_RELOADS] times. */
    private fun mayRecover(slotIndex: Int, state: PlayerSlotState?, hasSlot0: Boolean): Boolean {
        if (store.hostLifecycle.isHostForeground) return true
        if (slotIndex != 0 || !store.hostLifecycle.backgroundLiveAudioActive) return false
        if (state?.isLive == true && playback.backgroundLiveAudioReloadCount < MAX_BG_LIVE_RELOADS) return true
        stopBackgroundLiveAudio(hasSlot0)
        return false
    }

    private fun resumeFromAfrPause(hasSlot0: Boolean): Boolean {
        if (!store.hostLifecycle.pausedByAfrResync) return false
        store.jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
        store.hostLifecycle.pausedByAfrResync = false
        if (!store.uiStateHolder.value.singlePlayer.isPaused && hasSlot0) {
            store.slot0HandleInternal().setPlayWhenReady(true)
        }
        return true
    }

    /** Runs [block] after [waitMs] unless slot 0 was paused, reopened or closed meanwhile. */
    private fun launchFenced(
        waitMs: Long,
        expectedGen: Long,
        expectedChannelId: String,
        wasAfrPaused: Boolean,
        block: (PlayerSlotState) -> Unit,
    ) {
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_ERROR_RECOVERY) {
            if (waitMs > 0L) delay(waitMs)
            val liveState = store.slotState0Internal() ?: return@launchKeyed
            val sp = store.uiStateHolder.value.singlePlayer
            if ((store.hostLifecycle.isHostForeground || store.hostLifecycle.backgroundLiveAudioActive) &&
                store.playbackEngine.hasSlot(0) &&
                (liveState.playWhenReady || store.hostLifecycle.pausedByAfrResync || (wasAfrPaused && !sp.isPaused)) &&
                liveState.prepGen == expectedGen &&
                liveState.channelId == expectedChannelId &&
                sp.isSinglePlayerOpen
            ) {
                block(liveState)
            }
        }
    }

    private class SlotFailure(
        val message: String,
        val code: PlaybackErrorCode,
        val isDecoderFailure: Boolean = false,
        val httpCode: Int? = null,
    )

    /** Ends a live tune that still shows nothing after [liveTuneLimitMs], however many feeds were tried meanwhile. */
    fun startTuneDeadline(holdMs: Long = 0L) {
        if (holdMs == 0L) lastTuneFailure = null
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_TUNE_DEADLINE, store.mainImmediate) {
            delay(holdMs + liveTuneLimitMs)
            val sp = store.uiStateHolder.value.singlePlayer
            val slot = store.slotState0Internal()
            val showing = slot?.firstFrameRendered == true || (slot?.status == SlotPlaybackStatus.READY && slot.isPlaying)
            if (!sp.isSinglePlayerOpen || sp.isPaused || sp.errorMessage != null || showing) return@launchKeyed
            store.jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
            playback.cancelPendingSlot0Open()
            if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().stop(clearItems = false)
            failSinglePlayer(
                lastTuneFailure ?: SlotFailure(store.str(VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY), PlaybackErrorCode.UNAVAILABLE),
            )
        }
    }

    private fun failSinglePlayer(failure: SlotFailure, paused: Boolean = false, recordHttp: Boolean = true) {
        store.uiStateHolder.update {
            it.copy(
                singlePlayer = it.singlePlayer.copy(
                    isBuffering = false,
                    isPaused = paused || it.singlePlayer.isPaused,
                    errorMessage = failure.message,
                    errorCode = failure.code,
                    isDecoderFailure = failure.isDecoderFailure,
                    lastFailureHttpCode = if (recordHttp) failure.httpCode else it.singlePlayer.lastFailureHttpCode,
                ),
            )
        }
    }

    /** Listed length of [target] for streams whose container has none, or 0 when unknown. */
    private fun catalogDurationMs(target: ActivePlaybackTarget?): Long = when (target) {
        is ActivePlaybackTarget.JellyfinItemTarget -> target.item.durationMs
        is ActivePlaybackTarget.IptvVodItem -> 1_000L * (
            target.episode?.durationSec
                ?: store.uiStateHolder.value.iptvVod.selectedDetail
                    ?.takeIf { it.item.id == target.item.id && it.item.sourceId == target.item.sourceId }?.durationSec
                ?: 0
            )
        is ActivePlaybackTarget.CatchupProgram -> target.manualDurationMinutes.takeIf { it > 0 }?.let { it * 60_000L }
            ?: ((target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1_000L)
        else -> 0L
    }

    fun handleSlotStreamEnded(slotIndex: Int) {
        if (slotIndex == 0) playback.cancelSustainedPlay()
        val state = store.playbackEngine.slots.value[slotIndex]
        val tileSlot = store.resolvedTilePlayback.getSlot(slotIndex)?.takeIf { it.isMultiViewMode }
        if (state == null && tileSlot == null) return
        val hasSlot0 = slotIndex == 0 && store.playbackEngine.hasSlot(0)
        if (!mayRecover(slotIndex, state, hasSlot0)) return
        val isBgLiveAudio = !store.hostLifecycle.isHostForeground
        val playWhenReady = state?.playWhenReady ?: true
        if (!playWhenReady && !store.hostLifecycle.pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && resumeFromAfrPause(hasSlot0)
        if (slotIndex == 0 && !store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && store.uiStateHolder.value.guidePreviewChannelId != null) {
            playback.handleGuidePreviewFailure(store.uiStateHolder.value.guidePreviewChannelId)
            return
        }
        val streamUrl = state?.currentStreamUrl ?: tileSlot?.currentStreamUrl.orEmpty()
        val isLive = state?.isLive ?: true
        val isMultiView = state?.isMultiView == true || tileSlot != null
        val expectedGen = state?.prepGen ?: tileSlot?.prepGen ?: 0L
        val expectedChId = state?.channelId ?: tileSlot?.currentChannelId.orEmpty()
        val nowMs = store.storePlatform.elapsedRealtimeMs()
        val (disp, delayMs) = store.circuitBreaker.classifyPlaybackEndingOrError(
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
            if (slotIndex != 0 || playback.isSlot0CallbackStale()) return
            val ch = expectedChId.let(playback::lookupEnabledChannelById) ?: run {
                if (isBgLiveAudio) stopBackgroundLiveAudio(hasSlot0)
                return
            }
            if (isBgLiveAudio) {
                playback.backgroundLiveAudioReloadCount += 1
            }
            val prefExt = state?.preferExtensionAudio ?: false
            val curFmt = state?.format ?: StreamFormat.AUTO
            val curBackupDnsIdx = playback.singlePlayerBackupDnsIndex.takeIf { it > 0 }
                ?: if (state?.backupDnsAttempted == true) 1 else 0
            launchFenced(delayMs, expectedGen, expectedChId, wasAfrPaused) { liveState ->
                val preservedUrl = preservedFlippedLiveUrl(store.activeTarget, liveState)
                playback.startChannelPlaybackAtDnsIndex(ch, prefExt, curFmt, curBackupDnsIdx, overrideUrl = preservedUrl, preserveTrackOverrides = true)
            }
        } else if (isBgLiveAudio) {
            stopBackgroundLiveAudio(hasSlot0)
            return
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
                fun showEnded() {
                    if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().stop(clearItems = false)
                    if (ch != null) {
                        store.feedHealthStore.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = store.storePlatform.currentTimeMs())
                        store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStore.unhealthyChannelIds()) }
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
                }
                if (ch == null) showEnded() else attemptLivePeerFailover(ch, onNoPeer = ::showEnded)
            } else {
                if (!hasSlot0 || playback.isSlot0CallbackStale()) return
                val event = playback.singlePlayerTargetSeq to expectedGen
                if (playback.handledVodEnd == event) return
                playback.handledVodEnd = event
                playback.soughtAfterEndMs = null
                val slot = store.slot0HandleInternal()
                val endPosMs = playback.confirmedSlot0PositionMs()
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
                                errorMessage = store.str(VmStringKey.ERR_PLAYBACK_SEEK_UNSUPPORTED),
                            ),
                        )
                    }
                    return
                }
                // G01: Advance seamlessly to the next verified local multipart file before marking the edition finished.
                val localMedia = store.activeTarget as? ActivePlaybackTarget.LocalMediaItem
                if (localMedia != null && localMedia.activePartIndex + 1 < localMedia.partAccessRefs.size) {
                    val nextPartTarget = localMedia.copy(activePartIndex = localMedia.activePartIndex + 1)
                    store.activeTarget = nextPartTarget
                    playback.handledVodEnd = null
                    playback.lastConfirmedPositionMs = null
                    playback.mediaPipelines.startLocalMediaSlotPlayback(
                        target = nextPartTarget,
                        initialPartPositionMs = 0L,
                        preferExtAudio = state?.preferExtensionAudio ?: false,
                        resumePlayback = true,
                        preserveTrackOverrides = true,
                    )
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
                    val online = !plex.plan.isOffline && playback.activePlexSessionId == plex.plan.sessionIdentifier
                    val missingParts = span == null && !plex.plan.isOffline &&
                        (plex.item.primaryMedia?.parts?.size ?: 0) > 1
                    val decision = if (missingParts) PlexEndDecision.INTERRUPTED else PlexEndDecision.classify(
                        endPosMs,
                        duration,
                        span,
                        transportInterrupted = online && (state?.isBuffering == true || slot.snapshotDiagnostics().rebufferCount > 0),
                        retryAvailable = !playback.plexEndRetryUsed && !store.uiStateHolder.value.singlePlayer.isPaused,
                    )
                    if (decision != PlexEndDecision.FINISH) {
                        val titlePosition = playback.playerTitlePosition(endPosMs ?: 0L)
                        playback.interruptedPosition = playback.singlePlayerTargetSeq to titlePosition
                        if (decision == PlexEndDecision.NEXT_PART || decision == PlexEndDecision.RETRY) {
                            if (decision == PlexEndDecision.RETRY) playback.plexEndRetryUsed = true
                            val nextPosition = if (decision == PlexEndDecision.NEXT_PART) span!!.endMs else titlePosition
                            playback.mediaPipelines.reopenPlexAt(plex, nextPosition, resume = true)
                            return
                        }
                    }
                    complete = decision == PlexEndDecision.FINISH
                } else {
                    val slotDuration = slot.durationMs()?.takeIf { it > 0L } ?: 0L
                    val expectedMs = slotDuration.takeIf { it > 0L } ?: catalogDurationMs(store.activeTarget)
                    val rebuffered = slotDuration > 0L &&
                        (state?.isBuffering == true || slot.snapshotDiagnostics().rebufferCount > 0)
                    // Providers often list a wrong length, so on its own it only exposes an end in the first half.
                    val lengthIsReliable = slotDuration > 0L || store.activeTarget is ActivePlaybackTarget.JellyfinItemTarget
                    val interruptedMidStream = endPosMs != null && expectedMs > 0L && when {
                        !lengthIsReliable -> endPosMs < expectedMs / 2
                        !playback.hasReachedWatchedThreshold(endPosMs, expectedMs) -> true
                        else -> rebuffered && endPosMs < slotDuration - 10_000L
                    }
                    complete = !interruptedMidStream
                    // M33: Record interrupted position for all non-live targets so Play resumes instead of restarting at 0:00.
                    if (!complete && endPosMs != null && endPosMs > 0L) {
                        val titlePos = playback.playerTitlePosition(endPosMs)
                        playback.interruptedPosition = playback.singlePlayerTargetSeq to titlePos
                        playback.recordNonLivePosition(titlePos)
                    }
                }

                playback.nonLiveFinished = complete
                if (complete) playback.interruptedPosition = null
                slot.pause()
                store.uiStateHolder.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true, isBuffering = false))
                }
                if (endPosMs != null || complete) {
                    playback.persistCurrentNonLiveProgress(markCompleted = complete, includeJellyfin = false)
                }
                store.catalogProjection.flushDeferredTvHomeWatchNextSync()
                playback.mediaPipelines.stopActiveJellyfinSessionIfNeeded(target = store.activeTarget, posMs = endPosMs, isPaused = true)
                playback.mediaPipelines.stopActivePlexSessionIfNeeded(target = store.activeTarget, posMs = endPosMs)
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
                            isCatchupAvailable = { playback.canOfferCatchup(finishedTarget.channel, it, nowEpochSec) },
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
                    playback.startUpNextCountdown(resolvedTarget)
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
        if (!state.formatFlipAttempted && !playback.slot0FormatFlipUsedAltUrl) return null
        return state.currentStreamUrl.takeIf { it.isNotBlank() }
    }

    fun handleSlotPlayerError(slotIndex: Int, event: SlotErrorEvent) {
        if (slotIndex == 0) playback.cancelSustainedPlay()
        if (event.isEngineLibraryUnavailable) store.setPlayerEngineUnavailable(true)
        val state = store.playbackEngine.slots.value[slotIndex]
        val tileSlot = store.resolvedTilePlayback.getSlot(slotIndex)?.takeIf { it.isMultiViewMode }
        if (state == null && tileSlot == null) return
        val hasSlot0 = slotIndex == 0 && store.playbackEngine.hasSlot(0)
        if (!mayRecover(slotIndex, state, hasSlot0)) return
        val isBgLiveAudio = !store.hostLifecycle.isHostForeground
        if (event.isDrmUnsupported || event.isEngineUnavailable) {
            if (tileSlot != null) {
                store.resolvedTilePlayback.stopStream(tileSlot)
            } else if (store.playbackEngine.hasSlot(slotIndex)) {
                store.playbackEngine.acquireSlot(slotIndex).stop()
            }
            playback.handleStreamUnavailable(
                slotIndex,
                PlaybackErrorCode.UNSUPPORTED,
                store.str(if (event.isDrmUnsupported) VmStringKey.ERR_DRM_UNSUPPORTED else VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE),
            )
            return
        }
        val playWhenReady = state?.playWhenReady ?: true
        if (!playWhenReady && !store.hostLifecycle.pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && resumeFromAfrPause(hasSlot0)
        val expectedGen = state?.prepGen ?: tileSlot?.prepGen ?: 0L
        val expectedChannelId = state?.channelId ?: tileSlot?.currentChannelId.orEmpty()
        val classifiedCode = if (event.errorCode == PlaybackErrorCode.NONE) PlaybackErrorCode.UNAVAILABLE else event.errorCode
        if (event.transportErrorMessage != null) {
            if (tileSlot != null) store.resolvedTilePlayback.stopStream(tileSlot)
            else if (store.playbackEngine.hasSlot(slotIndex)) store.playbackEngine.acquireSlot(slotIndex).stop()
            playback.handleStreamUnavailable(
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
            playback.handleGuidePreviewFailure(store.uiStateHolder.value.guidePreviewChannelId)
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
            -> store.str(
                when {
                    store.jellyfinLiveTuner.couldNotOpen(slotIndex) -> VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL
                    slotIndex == 0 && store.activeTarget is ActivePlaybackTarget.PlexItemTarget -> VmStringKey.PLEX_ERR_PLAYBACK_FAILED
                    slotIndex == 0 && store.activeTarget is ActivePlaybackTarget.JellyfinItemTarget -> VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED
                    else -> VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY
                },
            )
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

        // M186: When the device itself is offline, hold slot 0 in a waiting state without triggering
        // circuit-breaker failover or poisoning FeedHealthStore. Reopen on connectivity restore.
        if (slotIndex == 0 &&
            !isMultiView &&
            hasSlot0 &&
            store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen &&
            !store.uiStateHolder.value.singlePlayer.isOfflinePlayback &&
            failureCategory == PlaybackFailureCategory.NETWORK &&
            !store.sync.isNetworkOnline()
        ) {
            playback.captureSlot0NonLivePositionBeforeStop()
            if (!playback.waitingForConnectivitySlot0) {
                playback.offlinePlayIntent = !store.uiStateHolder.value.singlePlayer.isPaused
            }
            playback.waitingForConnectivitySlot0 = true
            recordRecovery(PlaybackRecoveryAction.CONNECTIVITY_WAIT, "offline")
            store.jobs.cancel(SettingsCoordinator.JOB_TUNE_DEADLINE)
            playback.waitingForConnectivityDnsIndex = playback.singlePlayerBackupDnsIndex
            store.slot0HandleInternal().stop(clearItems = false)
            store.uiStateHolder.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isBuffering = true,
                        errorMessage = null,
                        errorCode = PlaybackErrorCode.NONE,
                    ),
                )
            }
            return
        }

        val srcId = store.uiStateHolder.value.singlePlayer.activeSourceId
        val hasMirrors = store.activeTarget !is ActivePlaybackTarget.JellyfinItemTarget &&
            store.activeTarget !is ActivePlaybackTarget.PlexItemTarget && srcId != "jellyfin" && srcId != "plex"
        val refused = PlaybackRecoveryPolicy.isAccountRefusal(httpCode)
        val quota = playback.quotaFor(store.uiStateHolder.value, srcId)
        // With one connection, an early 403 is often the provider still counting the previous stream.
        val retryRefusal = slotIndex == 0 && !isMultiView && hasMirrors && quota.account !in playback.accountRefusals &&
            (refused || (httpCode == 403 && quota.limit == 1 && state?.firstFrameRendered != true))
        val (disp, delayMs) = store.circuitBreaker.classifyPlaybackEndingOrError(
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
            accountRefusalRetry = retryRefusal,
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
        val failure = SlotFailure(failureMessage, classifiedCode, decoderFailure, httpCode)
        lastTuneFailure = failure
        if (retryRefusal || refused) playback.accountRefusals[quota.account] = !retryRefusal
        fun launchFenced(waitMs: Long, block: (PlayerSlotState) -> Unit) =
            launchFenced(waitMs, expectedGen, expectedChannelId, wasAfrPaused, block)
        fun tryNextDns(delayMs: Long, candidates: List<String>): Boolean {
            val nextDnsIndex = playback.singlePlayerBackupDnsIndex + 1
            if (nextDnsIndex >= candidates.size) return false
            recordRecovery(PlaybackRecoveryAction.BACKUP_DNS, "dns_$nextDnsIndex")
            launchFenced(delayMs) { s ->
                store.showToast(store.str(VmStringKey.ERR_SWITCHING_BACKUP_DNS))
                startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, StreamFormat.AUTO, nextDnsIndex, false)
            }
            return true
        }

        // T03: Tuner capacity exhaustion must NEVER trigger decoder or transcode fallback.
        val isTunerBusy = store.jellyfinLiveTuner.isTunerBusy(slotIndex)
        if (isTunerBusy) {
            slot0.stop(clearItems = false)
            failSinglePlayer(
                SlotFailure(
                    store.str(VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL),
                    PlaybackErrorCode.UNAVAILABLE,
                    isDecoderFailure = false,
                    httpCode = httpCode,
                ),
                paused = true,
            )
            return
        }

        // RC-01: Local offline file open/decode errors must surface immediately instead of retrying remote failover.
        if (store.uiStateHolder.value.singlePlayer.isOfflinePlayback) {
            slot0.stop(clearItems = false)
            val localMsg = event.localizedMessage?.takeIf { it.isNotBlank() } ?: failureMessage
            failSinglePlayer(SlotFailure(localMsg, classifiedCode, decoderFailure, httpCode), paused = true)
            return
        }

        // v3.6.0: If a remembered live StreamFormat hint failed before first frame, drop it and retry AUTO once.
        if (curTarget is ActivePlaybackTarget.LiveChannel &&
            !state.firstFrameRendered &&
            playback.slot0UsedFormatHintChannelId == expectedChannelId &&
            httpCode != 429 && !refused && !retryRefusal
        ) {
            store.streamFormatHintCache.invalidate(expectedChannelId)
            playback.slot0UsedFormatHintChannelId = null
            val keepDnsIdx = playback.singlePlayerBackupDnsIndex
            launchFenced(0L) { s ->
                startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, StreamFormat.AUTO, keepDnsIdx, true, null)
            }
            return
        }

        // v3.6.0: Discover alternate Xtream catch-up forms on HTTP 400/404 before failing.
        if (curTarget is ActivePlaybackTarget.CatchupProgram &&
            !state.firstFrameRendered &&
            (httpCode == 400 || httpCode == 404) &&
            CatchupTemplateEngine.isXtreamTimeshiftUrl(streamUrl)
        ) {
            val srcId = curTarget.channel.sourceId
            val currentFmt = playback.slot0ActiveCatchupFormat ?: CatchupTemplateEngine.getXtreamTimeshiftFormat(srcId)
            playback.slot0TriedCatchupFormats.add(currentFmt)
            val nextFmt = CatchupTemplateEngine.nextCandidateXtreamTimeshiftFormat(currentFmt, playback.slot0TriedCatchupFormats)
            if (nextFmt != null) {
                playback.slot0ActiveCatchupFormat = nextFmt
                playback.slot0ActiveCatchupSourceId = srcId
                playback.slot0CatchupFormatDiscovered = true
                val keepDnsIdx = playback.singlePlayerBackupDnsIndex
                launchFenced(0L) { s ->
                    playback.startCatchupPlaybackAtDnsIndex(
                        channel = curTarget.channel,
                        program = curTarget.program,
                        preferExtAudio = s.preferExtensionAudio,
                        forcedFormat = StreamFormat.AUTO,
                        backupDnsIndex = keepDnsIdx,
                        resume = false,
                        resumePlayback = true,
                        initialStartPositionMs = playback.rememberedNonLivePositionMs() ?: PlaybackConstants.TIME_UNSET,
                        preserveTrackOverrides = true,
                        xtreamTimeshiftFormatOverride = nextFmt,
                    )
                }
                return
            }
        }

        // Another local audio decoder is tried before the server is asked to convert.
        val audioRetryPending = isAudioErr && !state.audioExtensionRetryAttempted && curTarget is ActivePlaybackTarget.PlexItemTarget
        val cannotPlayFile = !audioRetryPending && PlaybackRecoveryPolicy.shouldFallbackToTranscode(
            errorCode = event.rawErrorCode,
            httpCode = httpCode,
            isUnrecognizedFormat = isUnrecognizedFormat || event.isUnplayableInEveryPlayer ||
                (decoderFailure && !event.isCodecResourceExhausted &&
                    (curTarget is ActivePlaybackTarget.PlexItemTarget || curTarget is ActivePlaybackTarget.JellyfinItemTarget)),
            isAudioErr = isAudioErr,
            audioRetryAttempted = state.audioExtensionRetryAttempted,
        )
        // The converted plan no longer has the automatic mode, so this happens once per item.
        if (cannotPlayFile && curTarget is ActivePlaybackTarget.PlexItemTarget && curTarget.plan.playbackMode == PlexPlaybackMode.AUTO &&
            !curTarget.plan.isTranscode && !curTarget.plan.isOffline
        ) {
            val plexRecoveryKey = "plex:${curTarget.plan.activePartId ?: curTarget.item.ratingKey}:${curTarget.plan.playbackMode.name}:$failureCategory"
            if (!attemptedRecoveryKeys.add(plexRecoveryKey)) {
                playback.captureSlot0NonLivePositionBeforeStop()
                slot0.stop(clearItems = false)
                failSinglePlayer(failure, paused = true)
                return
            }
            recordRecovery(PlaybackRecoveryAction.TRANSCODE_FALLBACK, "plex_auto_to_transcode")
            val titleMs = playback.confirmedSlot0PositionMs()?.takeIf { it > 0L }?.let(playback::playerTitlePosition)
                ?: playback.rememberedNonLivePositionMs() ?: playback.playerTitlePosition(0L)
            store.uiStateHolder.update { it.copy(singlePlayer = it.singlePlayer.copy(isBuffering = true)) }
            playback.mediaPipelines.reopenPlexAt(curTarget, titleMs, resume = false, mode = PlexPlaybackMode.CONTROLLED_TRANSCODE)
            return
        }
        if (!state.firstFrameRendered && decoderFailure && !event.isCodecResourceExhausted && !isAudioErr &&
            httpCode !in setOf(401, 403, 404, 410) &&
            (curTarget is ActivePlaybackTarget.PlexItemTarget ||
                (curTarget is ActivePlaybackTarget.JellyfinItemTarget &&
                    (curTarget.usingTranscode || state.jellyfinTranscodeFallbackAttempted)))
        ) {
            playback.captureSlot0NonLivePositionBeforeStop()
            slot0.stop(clearItems = false)
            val filmMsg = store.str(
                if (curTarget is ActivePlaybackTarget.PlexItemTarget) {
                    VmStringKey.PLEX_ERR_PLAYBACK_FAILED
                } else {
                    VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED
                },
            )
            failSinglePlayer(SlotFailure(filmMsg, PlaybackErrorCode.UNAVAILABLE, isDecoderFailure = true, httpCode = httpCode), paused = true)
            return
        }
        if (cannotPlayFile && curTarget is ActivePlaybackTarget.JellyfinItemTarget &&
            !curTarget.usingTranscode &&
            !state.jellyfinTranscodeFallbackAttempted
        ) {
            val jfPlanKey = curTarget.plan.mediaSourceId.ifBlank { curTarget.item.id }
            val jfFailureCause = when {
                decoderFailure -> "DECODER"
                isAudioErr -> "AUDIO"
                isUnrecognizedFormat -> "FORMAT"
                else -> failureCategory.name
            }
            val jfRecoveryKey = "jf:$jfPlanKey:${curTarget.plan.playMethod.name}:$jfFailureCause"
            if (!attemptedRecoveryKeys.add(jfRecoveryKey)) {
                playback.captureSlot0NonLivePositionBeforeStop()
                slot0.stop(clearItems = false)
                failSinglePlayer(failure, paused = true)
                return
            }
            slot0.markJellyfinTranscodeFallbackAttempted()
            recordRecovery(PlaybackRecoveryAction.TRANSCODE_FALLBACK, "jellyfin_$jfFailureCause")
            // H09 + P06: Fall back to active session start position when confirmed position is 0 before initial seek.
            val resumePos = playback.confirmedSlot0PositionMs()?.takeIf { it > 0L }
                ?: store.jellyfin.currentSessionStartPositionMs(curTarget.plan.playSessionId)?.takeIf { it > 0L }
                ?: PlaybackConstants.TIME_UNSET
            val expectedSessionGen = store.jellyfin.jellyfinSessionGen.get()
            val jfClient = store.jellyfin.client
            store.showToast(store.str(VmStringKey.JELLYFIN_TRANSCODE_FALLBACK))
            // P1-20: Track Jellyfin transcode fallback coroutine in store.jobs.
            store.jobs.launchTracked(store.parentScope) {
                val cfg = withContext(store.ioDispatcher) {
                    runSuspendCatching { store.jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                }
                if (store.jellyfin.jellyfinSessionGen.get() != expectedSessionGen ||
                    store.activeTarget !== curTarget ||
                    store.slotState0Internal()?.prepGen != expectedGen
                ) {
                    return@launchTracked
                }
                if (!cfg.isConfigured || jfClient == null) {
                    failSinglePlayer(failure)
                    return@launchTracked
                }
                val ffmpegOk = store.playbackEngine.supportsJellyfinFfmpegAudio()
                val transcodePlan = runSuspendCatching {
                    withContext(store.ioDispatcher) {
                        val caps = store.storePlatform.deviceCapabilities()
                        SyncRequests.run {
                            // P02: Pin active mediaSourceId and selected audio/subtitle tracks, and force video transcode.
                            jfClient.fetchPlaybackPlanAsync(
                                config = cfg,
                                itemId = curTarget.item.id,
                                forceTranscode = true,
                                deviceName = store.jellyfin.jellyfinDeviceName(),
                                deviceCapabilities = caps,
                                ffmpegAudioAvailable = ffmpegOk,
                                audioStreamIndex = curTarget.plan.selectedAudioStreamIndex,
                                subtitleStreamIndex = curTarget.plan.selectedSubtitleStreamIndex,
                                mediaSourceId = curTarget.plan.mediaSourceId.takeIf { it.isNotBlank() },
                                requireVideoTranscode = true,
                            )
                        }
                    }
                }.getOrNull()
                if (!store.hostLifecycle.isHostForeground ||
                    store.activeTarget !== curTarget ||
                    store.slotState0Internal()?.prepGen != expectedGen ||
                    store.jellyfin.jellyfinSessionGen.get() != expectedSessionGen
                ) {
                    transcodePlan?.let(store.jellyfin::discardPlaybackPlan)
                    return@launchTracked
                }
                if (transcodePlan?.transcodeHlsUrl != null) {
                    // G03: Preserve original source mediaStreams when transcode PlaybackInfo omits them
                    // so decoder video-format confirmation can compare decoded codec against source codec.
                    val enrichedPlan = if (transcodePlan.mediaStreams.isEmpty() && curTarget.plan.mediaStreams.isNotEmpty()) {
                        transcodePlan.copy(mediaStreams = curTarget.plan.mediaStreams)
                    } else {
                        transcodePlan
                    }
                    if (curTarget.plan.playSessionId != enrichedPlan.playSessionId) {
                        playback.mediaPipelines.stopActiveJellyfinSessionIfNeeded(
                            target = curTarget,
                            posMs = resumePos.takeIf { it != PlaybackConstants.TIME_UNSET && it >= 0L } ?: 0L,
                            isPaused = true,
                        )
                    }
                    val upgraded = curTarget.copy(plan = enrichedPlan, usingTranscode = true)
                    store.activeTarget = upgraded
                    store.uiStateHolder.update { cur ->
                        cur.copy(
                            singlePlayer = cur.singlePlayer.copy(
                                isJellyfinTranscoding = enrichedPlan.conversionEvidence == ConversionEvidence.SERVER_DECLARED_TRANSCODE ||
                                    enrichedPlan.conversionEvidence == ConversionEvidence.DECODER_OBSERVED_TRANSCODE,
                                isBuffering = true,
                                errorMessage = null,
                                errorCode = PlaybackErrorCode.NONE,
                            ),
                        )
                    }
                    playback.mediaPipelines.startJellyfinSlotPlayback(
                        upgraded,
                        preferExtAudio = true,
                        initialStartPositionMs = resumePos,
                        resumePlayback = !store.uiStateHolder.value.singlePlayer.isPaused,
                        preserveTrackOverrides = true,
                    )
                } else {
                    transcodePlan?.let(store.jellyfin::discardPlaybackPlan)
                    failSinglePlayer(failure)
                }
            }
            return
        }

        if (isBgLiveAudio) {
            when (disp) {
                PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY,
                PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY,
                PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT,
                -> playback.backgroundLiveAudioReloadCount += 1
                else -> {
                    stopBackgroundLiveAudio(hasSlot0)
                    return
                }
            }
        }

        when (disp) {
            PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY -> {
                // M123: For DRM live channels without an explicit manifest_type, try DASH on format flip.
                val isDrmChannel = curTarget is ActivePlaybackTarget.LiveChannel &&
                    curTarget.channel.drmScheme.isNotBlank()
                val altFmt = if (isDrmChannel && state.format != StreamFormat.DASH) {
                    StreamFormat.DASH
                } else {
                    state.format.alternateLiveFormat()
                }
                val altUrl = if (curTarget is ActivePlaybackTarget.LiveChannel) {
                    StreamUrlResolver.alternateXtreamLiveUrl(state.currentStreamUrl)
                } else null
                playback.slot0UsedFormatHintChannelId = null
                playback.slot0FormatFlipUsedAltUrl = !altUrl.isNullOrBlank()
                slot0.markFormatFlipAttempted()
                recordRecovery(PlaybackRecoveryAction.FORMAT_FLIP, altFmt.name)
                val keepDnsIdx = playback.singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, altFmt, keepDnsIdx, true, altUrl)
                }
            }
            PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY -> {
                val useExt = if (isAudioErr) true else state.preferExtensionAudio
                if (isAudioErr) slot0.markAudioExtensionRetryAttempted()
                if (event.isCodecResourceExhausted) slot0.markCodecRetryAttempted()
                val keepDnsIdx = playback.singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, useExt, s.format, keepDnsIdx, true, preservedFlippedLiveUrl(curTarget, s))
                }
            }
            PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF -> {
                val candidates = if (hasMirrors && !refused) {
                    playback.withPlaybackSecrets(srcId) { StreamUrlResolver.resolveXtreamBaseCandidates(it) }
                } else {
                    emptyList()
                }
                if (candidates == null) {
                    if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().stop(clearItems = false)
                    failSinglePlayer(failure, recordHttp = false)
                    return
                }
                if (tryNextDns(delayMs, candidates)) return
                if (curTarget != null && curTarget !is ActivePlaybackTarget.LiveChannel) {
                    // RC-03: Terminal client/not-found HTTP errors on VOD should surface immediately once DNS candidates are exhausted.
                    if (refused || httpCode in setOf(401, 403, 404, 410)) {
                        playback.captureSlot0NonLivePositionBeforeStop()
                        slot0.stop(clearItems = false)
                        failSinglePlayer(failure, paused = true)
                        return
                    }
                    val keepDnsIdx = playback.singlePlayerBackupDnsIndex
                    launchFenced(delayMs.coerceAtLeast(1_500L)) { s ->
                        startTargetPlaybackAtDnsIndex(
                            target = curTarget,
                            preferExtAudio = s.preferExtensionAudio,
                            forcedFormat = s.format,
                            backupDnsIndex = keepDnsIdx,
                            preserveTrackOverrides = hasMirrors,
                        )
                    }
                    return
                }
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null) {
                    launchFenced(delayMs) {
                        attemptLivePeerFailover(ch, refused) {
                            if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal().stop(clearItems = false)
                            failSinglePlayer(failure)
                        }
                    }
                    return
                }
                slot0.stop(clearItems = false)
                failSinglePlayer(failure)
            }
            PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT -> {
                if (httpCode != 429 && !refused && curTarget != null && hasMirrors) {
                    val candidates = playback.withPlaybackSecrets(srcId) { StreamUrlResolver.resolveXtreamBaseCandidates(it) }.orEmpty()
                    if (tryNextDns(delayMs, candidates)) return
                }
                // RC-03: Non-live VOD/offline items must surface an actionable error instead of waiting silently on a black screen.
                if (!isLive || curTarget == null) {
                    playback.captureSlot0NonLivePositionBeforeStop()
                    slot0.stop(clearItems = false)
                    failSinglePlayer(failure, paused = true)
                    return
                }
                val msg = if (httpCode == 429) {
                    store.str(VmStringKey.ERR_RATE_LIMIT_RETRYING, delayMs / 1000L)
                } else {
                    store.str(VmStringKey.ERR_STREAM_INTERRUPTED_RETRYING, delayMs / 1000L)
                }
                store.showToast(msg)
                if (httpCode == 429 && store.jobs.isActive(SettingsCoordinator.JOB_TUNE_DEADLINE)) startTuneDeadline(holdMs = delayMs)
                val keepDnsIdx = playback.singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, s.preferExtensionAudio, s.format, keepDnsIdx, true, preservedFlippedLiveUrl(curTarget, s))
                }
            }
            PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE,
            PlaybackEventDisposition.FALLBACK_SINGLE_VIEW,
            -> {
                playback.captureSlot0NonLivePositionBeforeStop()
                slot0.stop(clearItems = false)
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null && httpCode != 429 && !refused) {
                    store.feedHealthStore.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = store.storePlatform.currentTimeMs())
                    store.uiStateHolder.update { it.copy(unhealthyChannelIds = store.feedHealthStore.unhealthyChannelIds()) }
                }
                failSinglePlayer(failure)
            }
        }
    }

    private fun findNextPeer(
        current: ChannelEntity,
        state: MainUiState,
        triedIds: Set<String>,
        backupOriginId: String,
        accountRefusals: Map<String, Boolean>,
        rawById: Map<String, ChannelEntity>,
        enabledById: Map<String, ChannelEntity>,
        sportsIndex: SportsChannelMatcher.CatalogIndex?,
        providerPenalties: Map<String, Int>,
        healthSnapshot: Map<String, Pair<Int, Int>>,
    ): ChannelEntity? {
        val projected = enabledById[current.channelId] ?: current
        fun isRefused(channel: ChannelEntity) =
            accountRefusals[playback.quotaFor(state, channel.sourceId).account] == true
        val explicitBackupIds = state.channelPrefs[backupOriginId]?.effectiveBackupChannelIds().orEmpty()
        for (explicitBackupId in explicitBackupIds) {
            if (explicitBackupId in triedIds || explicitBackupId == current.channelId ||
                state.channelPrefs[explicitBackupId]?.hidden == true
            ) continue
            val explicitMatch = (rawById[explicitBackupId]
                ?: state.allEnabledChannels.firstOrNull { it.channelId == explicitBackupId })
                ?.takeIf { !isRefused(it) && store.parentalSession.allowsChannelWithPrefs(it, state.parent, state.channelPrefs, state.activeProfile) }
            if (explicitMatch != null && state.sources.any { it.enabled && it.id == explicitMatch.sourceId }) return explicitMatch
        }
        val sourceTypeById = state.sources.associate { it.id to it.sourceType }
        val sp = state.singlePlayer
        val sortedOpts = sp.feedOptions
            .filter { it.channelId !in triedIds && state.channelPrefs[it.channelId]?.hidden != true }
            .sortedWith(
                compareBy<GameFeedOption>(
                    { healthSnapshot[it.channelId]?.first ?: 0 },
                    { sp.gameId == null && enabledById[it.channelId]?.canonicalKey != projected.canonicalKey },
                    { enabledById[it.channelId]?.let { ch -> providerPenalties[ch.sourceId] ?: 0 } ?: 0 },
                ),
            )
        for (opt in sortedOpts) {
            val match = (rawById[opt.channelId]
                ?: state.allEnabledChannels.firstOrNull { it.channelId == opt.channelId })
                ?.takeIf { !isRefused(it) && store.parentalSession.allowsChannelWithPrefs(it, state.parent, state.channelPrefs, state.activeProfile) }
            if (match != null && ChannelGrouping.allowsAutomaticPeer(projected, match) &&
                !DispatcharrFailoverPolicy.isRedundantHop(current, match, sourceTypeById)
            ) return match
        }
        val idx = sportsIndex ?: return null
        return idx.getFailoverPeers(
            ch = projected,
            triedIds = triedIds,
            providerPenalties = providerPenalties,
            healthTiers = healthSnapshot,
            verifiedStats = state.verifiedStreamStats,
        ).mapNotNull { enabledById[it.channelId] }.firstOrNull {
            !isRefused(it) && state.channelPrefs[it.channelId]?.hidden != true &&
                ChannelGrouping.allowsAutomaticPeer(projected, it) &&
                store.parentalSession.allowsChannelWithPrefs(it, state.parent, state.channelPrefs, state.activeProfile) &&
                !DispatcharrFailoverPolicy.isRedundantHop(current, it, sourceTypeById)
        }
    }

    companion object {
        internal const val MAX_BG_LIVE_RELOADS = 6
    }
}
