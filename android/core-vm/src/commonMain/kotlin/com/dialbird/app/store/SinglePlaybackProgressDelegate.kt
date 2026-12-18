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
 * Phase 2 (`R2`): Watch-progress persistence, resume-position resolution, Continue Watching launch,
 * and periodic watch-progress tracker extracted from [SinglePlaybackCoordinator].
 */
internal class SinglePlaybackProgressDelegate(
    private val store: DialbirdStore,
    private val playback: SinglePlaybackCoordinator,
) {
    private val activeWatchProgressLock = SynchronizedObject()
    private val activeWatchProgressJobs = mutableListOf<Job>()

    // ==================== WATCH PROGRESS & RESUME ====================

    fun catchupProgressKey(channelId: String, program: EpgProgramEntity): String =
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
        val saved = store.uiStateHolder.value.progressByKey[itemKey]
            ?: store.catalogProjection.allProgressByKey[itemKey]
            ?: return PlaybackConstants.TIME_UNSET
        if (saved.positionMs < 5_000L) return PlaybackConstants.TIME_UNSET
        if (hasReachedWatchedThreshold(saved.positionMs, saved.durationMs)) return PlaybackConstants.TIME_UNSET
        return applyRewindOnResume(saved.positionMs)
    }

    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val saved = store.uiStateHolder.value.progressByKey[key]
            ?: store.catalogProjection.allProgressByKey[key]
            ?: return null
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
            "iptv_vod" -> state.iptvVodEnabled && playback.mediaPipelines.findResidentIptvVodMatch(state, item.itemId) != null
            "replay" -> state.sportsReplays.any { it.replayId == item.itemId }
            "vod" -> state.sportsReplays.any { it.replayId == item.itemId } ||
                (state.iptvVodEnabled && playback.mediaPipelines.findResidentIptvVodMatch(state, item.itemId) != null)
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
                if (replay != null) playback.openSportsReplay(replay, startOver = startOver)
                else store.showToast(store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
            }
            "vod" -> {
                val replay = st.sportsReplays.firstOrNull { it.replayId == item.itemId }
                if (replay != null) {
                    playback.openSportsReplay(replay, startOver = startOver)
                } else {
                    val vodMatch = playback.mediaPipelines.findResidentIptvVodMatch(st, item.itemId)
                    if (vodMatch != null) {
                        playback.mediaPipelines.openIptvVodPlayback(vodMatch.first, episode = vodMatch.second, startOver = startOver)
                    } else if (st.iptvVodEnabled && st.vodCapableSources.isNotEmpty()) {
                        playback.closeSinglePlayer()
                        store.selectSection(NavSection.VOD_LIBRARY)
                    } else {
                        store.showToast(store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
                    }
                }
            }
            "iptv_vod" -> {
                val vodMatch = playback.mediaPipelines.findResidentIptvVodMatch(st, item.itemId)
                if (vodMatch != null) {
                    playback.mediaPipelines.openIptvVodPlayback(vodMatch.first, episode = vodMatch.second, startOver = startOver)
                } else if (st.iptvVodEnabled && st.vodCapableSources.isNotEmpty()) {
                    playback.closeSinglePlayer()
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
                    playback.closeSinglePlayer()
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
                // P1-20 + M82: Support direct catch-up, synthetic catch-up, manual archives, and 0..30 day catch-up windows.
                store.jobs.launchTracked(store.parentScope) {
                    val progs = store.epgGuide.loadChannelCatchupPrograms(ch, targetStartSec = targetStartSec)
                    val nowSec = store.storePlatform.currentTimeMs() / 1000L
                    val matched = targetStartSec?.let { ts ->
                        progs.firstOrNull { it.providerStartEpochSec() == ts || it.startEpochSec == ts }
                    }
                    val isEligible = { prog: EpgProgramEntity ->
                        StreamUrlResolver.isCatchupAvailable(ch, prog, nowSec) ||
                            playback.isSyntheticCatchupEligible(ch, prog, nowSec)
                    }
                    if (matched != null && isEligible(matched)) {
                        playback.openCatchupProgram(ch, matched, startOver = startOver)
                    } else if (targetStartSec != null && targetStartSec > 0L && targetStartSec < nowSec) {
                        val estDurSec = (item.durationMs / 1_000L).takeIf { it > 0L }?.coerceIn(300L, 6L * 3600L) ?: 3600L
                        val syntheticProg = EpgProgramEntity(
                            sourceId = ch.sourceId,
                            tvgIdLower = ch.tvgIdLower.ifBlank { "__manual_archive__" },
                            startEpochSec = targetStartSec,
                            endEpochSec = minOf(nowSec, targetStartSec + estDurSec),
                            title = item.title.ifBlank { ch.title },
                        )
                        if (isEligible(syntheticProg)) {
                            playback.openCatchupProgram(
                                channel = ch,
                                program = syntheticProg,
                                startOver = startOver,
                                overrideStartPositionMs = if (startOver) PlaybackConstants.TIME_UNSET else item.positionMs,
                            )
                        } else {
                            store.showToast(store.str(VmStringKey.ERR_CATCHUP_EXPIRED))
                        }
                    } else {
                        store.showToast(store.str(VmStringKey.ERR_CATCHUP_EXPIRED))
                    }
                }
            }
            "offline_vod" -> {
                val dl = st.vodDownloads.firstOrNull { it.downloadId == item.itemId }
                    ?: store.catalogProjection.rawVodDownloads.firstOrNull { it.downloadId == item.itemId }
                if (dl != null) {
                    playback.mediaPipelines.openOfflineDownloadInPlayer(dl, startOver = startOver)
                } else {
                    store.showToast(store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
                }
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                val ch = st.allEnabledChannels.firstOrNull { it.channelId == chId }
                if (ch != null) playback.openChannelInSinglePlayer(ch)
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
        val isCastingTarget = store.castBridge.activeCastTarget != null
        if (isCastingTarget) {
            store.castBridge.persistNonLiveProgress(includeJellyfin = includeJellyfin)
        }
        // M58: Do not report torn-down local slot 0 (pos=0) to Plex/Jellyfin while casting remotely.
        val hasLocalSlot0 = store.playbackEngine.hasSlot(0)
        if (!isCastingTarget || hasLocalSlot0 || playback.activeOfflineDownload != null) {
            persistCurrentNonLiveProgress(includeJellyfin = includeJellyfin)
        }
    }

    fun persistCurrentNonLiveProgress(
        markCompleted: Boolean = false,
        includeJellyfin: Boolean = true,
        profileIdOverride: String? = null,
    ) {
        val ownerProfileId = profileIdOverride ?: playback.activePlaybackOwnerProfileId ?: store.uiStateHolder.value.activeProfile.id
        val offline = playback.activeOfflineDownload
        val slot = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal() else null
        val posMs = slot?.currentPositionMs()?.takeIf { it >= 0L } ?: 0L
        val durMs = slot?.durationMs()?.takeIf { it > 0L } ?: 0L
        // M32: Refresh remembered non-live title position once playback has actually rendered a frame.
        if (posMs > 0L && store.slotState0Internal()?.firstFrameRendered == true) {
            playback.recordNonLivePosition(playback.playerTitlePosition(posMs))
        }
        if (offline != null && store.activeTarget == null) {
            val offlineKey = PlaybackProgressEntity.buildKey("offline_vod", offline.downloadId)
            if (markCompleted) {
                clearWatchProgress(offlineKey, offline.profileId)
            } else {
                saveWatchProgressInternal("offline_vod", offline.downloadId, offline.title, null, posMs, durMs, profileId = offline.profileId)
            }
            if (offline.sourceId == "plex") {
                // M84: Do not mark a multi-part Plex title watched if the downloaded file is shorter than the full item.
                val plexState = store.uiStateHolder.value.plex
                val residentTotalMs = (sequenceOf(plexState.detailItem).filterNotNull() +
                    plexState.detailChildren.asSequence() +
                    plexState.sectionItems.asSequence() +
                    plexState.searchResults.asSequence() +
                    plexState.hubs.asSequence().flatMap { it.items.asSequence() })
                    .firstOrNull { it.ratingKey == offline.itemId }
                    ?.durationMs ?: 0L
                val isPartialOfflineFile = durMs > 0L && residentTotalMs > durMs + 60_000L
                val reachedThreshold = !isPartialOfflineFile && (markCompleted || hasReachedWatchedThreshold(posMs, durMs))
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
                    playback.mediaPipelines.reportJellyfinProgressAsync(
                        plan = target.plan,
                        positionMs = posMs,
                        isPaused = store.uiStateHolder.value.singlePlayer.isPaused,
                        isTranscoding = target.usingTranscode,
                        stopped = false,
                    )
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                // M88: Skip online timeline transitions if the session was already stopped (keep offline outbox writes).
                val canReport = target.plan.isOffline || playback.activePlexSessionId == target.plan.sessionIdentifier
                if (!markCompleted && canReport) {
                    playback.mediaPipelines.reportPlexTimelineTransition(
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
}
