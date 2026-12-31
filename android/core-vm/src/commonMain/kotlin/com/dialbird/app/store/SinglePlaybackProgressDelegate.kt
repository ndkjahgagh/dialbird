package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.localmedia.LocalMultipartResolver
import com.dialbird.app.recording.Recording
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.OfflineDownloadMetadataEnvelope
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay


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
    private val latestWrite = mutableMapOf<Pair<String, String>, Job>()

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

    private fun launchTrackedWatchProgressJob(
        profileId: String,
        itemKey: String,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        val key = profileId to itemKey
        // Enqueue before releasing the lock. IO dispatcher order alone cannot make a completion
        // delete win over an earlier timer save. Other profiles and titles remain independent.
        val job = synchronized(activeWatchProgressLock) {
            val previous = latestWrite[key]
            store.jobs.launchTracked(store.parentScope, store.ioDispatcher) {
                previous?.join()
                block()
            }.also {
                latestWrite[key] = it
                activeWatchProgressJobs.add(it)
            }
        }
        job.invokeOnCompletion {
            synchronized(activeWatchProgressLock) {
                activeWatchProgressJobs.remove(job)
                if (latestWrite[key] === job) latestWrite.remove(key)
            }
        }
    }

    suspend fun awaitPendingWatchProgressWrites() {
        val snapshot = synchronized(activeWatchProgressLock) { activeWatchProgressJobs.toList() }
        for (job in snapshot) {
            runSuspendCatching { job.join() }
        }
    }

    fun clearWatchProgress(itemKey: String, profileId: String = store.uiStateHolder.value.activeProfile.id) {
        if (itemKey.isBlank()) return
        launchTrackedWatchProgressJob(profileId, itemKey) {
            deleteWatchProgressRow(itemKey, profileId)
        }
    }

    /** The row may carry a timestamp from a device whose clock is ahead, and the deletion must still win. */
    private suspend fun deleteWatchProgressRow(itemKey: String, profileId: String) {
        val previousUpdatedAtMs = store.db.runInWriteTransaction {
            val dao = store.db.playbackProgressDao()
            val existing = dao.getByKey(itemKey, profileId)
            dao.deleteByKey(itemKey, profileId)
            existing?.updatedAtEpochMs ?: 0L
        }
        store.userSync.recordProgressDeleted(profileId, itemKey, previousUpdatedAtMs)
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
                val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId.substringBeforeLast(':')
                val targetStartSec = item.itemId.substringAfterLast(':', "").toLongOrNull()
                val ch = playback.lookupEnabledChannelById(chId)
                if (ch == null) {
                    store.showToast(store.str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    return
                }
                val entryProfileId = st.activeProfile.id
                val entryTargetSeq = playback.singlePlayerTargetSeq
                fun isStillValid(): Boolean {
                    val cur = store.uiStateHolder.value
                    return store.hostLifecycle.isHostForeground &&
                        !cur.isProfileSelectionRequired &&
                        cur.activeProfile.id == entryProfileId &&
                        playback.singlePlayerTargetSeq == entryTargetSeq
                }
                // P1-20 + M82: Support direct catch-up, synthetic catch-up, manual archives, and 0..30 day catch-up windows.
                store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_CONTINUE_WATCHING_CATCHUP) {
                    val progs = store.epgGuide.loadChannelCatchupPrograms(ch, targetStartSec = targetStartSec)
                    if (!isStillValid()) return@launchKeyed
                    val nowSec = store.storePlatform.currentTimeMs() / 1000L
                    val matched = targetStartSec?.let { ts ->
                        progs.findArchivedProgramme(ts)
                    }
                    val isEligible = { prog: EpgProgramEntity ->
                        StreamUrlResolver.isCatchupAvailable(ch, prog, nowSec) ||
                            playback.isSyntheticCatchupEligible(ch, prog, nowSec)
                    }
                    if (matched != null && isEligible(matched)) {
                        playback.openCatchupProgram(ch, matched, startOver = startOver)
                    } else if (targetStartSec != null && targetStartSec > 0L && targetStartSec < nowSec) {
                        val estDurSec = (item.durationMs / 1_000L).takeIf { it > 0L }?.coerceIn(300L, 6L * 3600L) ?: 3600L
                        val endSec = minOf(nowSec, targetStartSec + estDurSec)
                        // The guide hides programmes over the limit, so a missing row may be a refused one.
                        val rating = runSuspendCatching {
                            store.epgGuide.strictestBroadcastRating(ch, targetStartSec, endSec, providerStartSec = targetStartSec)
                        }.getOrNull()
                        if (!isStillValid()) return@launchKeyed
                        if (rating == null) {
                            store.showToast(store.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE))
                            return@launchKeyed
                        }
                        val syntheticProg = EpgProgramEntity(
                            sourceId = ch.sourceId,
                            tvgIdLower = ch.tvgIdLower.ifBlank { "__manual_archive__" },
                            startEpochSec = targetStartSec,
                            endEpochSec = endSec,
                            title = item.title.ifBlank { ch.title },
                            // The guide may have dropped the programme since it was saved.
                            contentRating = ParentalGate.strictestRating(listOf(rating, item.contentRating)),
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
                val ch = playback.lookupEnabledChannelById(chId)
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
        val rating = ratingInPlayback(key)
        launchTrackedWatchProgressJob(profileId, key) {
            if (isLastPart && hasReachedWatchedThreshold(safePos, safeDur, watchedThreshold)) {
                deleteWatchProgressRow(key, profileId)
            } else if (safePartIdx > 0 || (safeDur > 0L && safePos >= 5_000L) || (safeDur == 0L && safePos >= 10_000L)) {
                store.db.runInWriteTransaction {
                    val dao = store.db.playbackProgressDao()
                    // Never step behind a synced row or deletion from a device whose clock is ahead.
                    val existing = dao.getByKey(key, profileId)
                    val lastChangeMs = existing?.updatedAtEpochMs
                        ?: store.userSync.progressDeletedAtMs(profileId, key)
                    dao.upsert(
                        PlaybackProgressEntity(
                            profileId = profileId,
                            itemKey = key,
                            itemType = itemType,
                            itemId = itemId,
                            title = title,
                            channelId = channelId,
                            positionMs = safePos,
                            durationMs = safeDur,
                            updatedAtEpochMs = maxOf(store.storePlatform.currentTimeMs(), lastChangeMs + 1L),
                            partIndex = safePartIdx,
                            partPositionMs = safePartPos,
                            contentRating = rating.ifBlank { existing?.contentRating.orEmpty() },
                        ),
                    )
                }
            }
        }
    }

    /** Rating of the local or cast item that [itemKey] belongs to. Blank when it is unknown or no longer playing. */
    private fun ratingInPlayback(itemKey: String): String {
        for (target in listOf(store.activeTarget, store.castBridge.activeCastTarget)) {
            when (target) {
                is ActivePlaybackTarget.CatchupProgram ->
                    if (catchupProgressKey(target.channel.channelId, target.program) == itemKey) return target.program.contentRating.trim()
                is ActivePlaybackTarget.IptvVodItem ->
                    if (PlaybackProgressEntity.buildKey("iptv_vod", target.episode?.id ?: target.item.id) == itemKey) {
                        val rating = playback.iptvVodParentalRating(target.item, store.uiStateHolder.value)
                        return ParentalGate.strictestRating(listOf(rating, ParentalGate.ADULT_RATING.takeIf { target.item.isAdult }))
                    }
                else -> Unit
            }
        }
        return ""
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
        // Slot 0 may still hold the previous item, for example when this one could not be resolved.
        if (!markCompleted && playback.slot0AwaitingOpen) return
        val alreadyFinished = !markCompleted && playback.nonLiveFinished
        val ownerProfileId = profileIdOverride ?: playback.activePlaybackOwnerProfileId ?: store.uiStateHolder.value.activeProfile.id
        val offline = playback.activeOfflineDownload
        val slot = if (store.playbackEngine.hasSlot(0)) store.slot0HandleInternal() else null
        val slotStatus = store.slotState0Internal()?.status
        val soughtMs = playback.soughtAfterEndMs?.takeIf {
            playback.activePlexSpan() == null &&
                (slotStatus == SlotPlaybackStatus.ENDED || slotStatus == SlotPlaybackStatus.IDLE)
        }
        // P06: Strictly persist backend-confirmed position (never unconfirmed pendingSeekPositionMs).
        val posMs = soughtMs ?: playback.confirmedSlot0PositionMs() ?: 0L
        val durMs = slot?.durationMs()?.takeIf { it > 0L } ?: 0L
        // M32: Refresh remembered non-live title position once playback has actually rendered a frame.
        if (posMs > 0L && store.slotState0Internal()?.firstFrameRendered == true) {
            playback.recordNonLivePosition(playback.playerTitlePosition(posMs))
        }
        if (offline != null && store.activeTarget == null) {
            if (alreadyFinished) return
            val offlineKey = PlaybackProgressEntity.buildKey("offline_vod", offline.downloadId)
            if (markCompleted) {
                clearWatchProgress(offlineKey, offline.profileId)
            } else {
                saveWatchProgressInternal("offline_vod", offline.downloadId, offline.title, null, posMs, durMs, profileId = offline.profileId)
            }
            if ((offline.sourceId == "plex" || offline.sourceId == "jellyfin") && (markCompleted || posMs >= 5_000L)) {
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
                val reportedMs = if (markCompleted && durMs > 0L) durMs else posMs
                store.jobs.launchTracked(store.parentScope) {
                    if (offline.sourceId == "jellyfin") {
                        val owner = OfflineDownloadMetadataCodec.decode(offline.markersJson)
                        // P03: Forward the download's stored verified serverId & mediaSourceId instead of deriving
                        // a URL-scoped key from a potentially rotated LAN/WAN route URL.
                        val verifiedServerId = owner.jellyfinServerId.trim()
                            .ifBlank { offline.plexServerMachineId.trim() }
                        val mediaSourceId = extractJellyfinMediaSourceId(offline, owner)
                        store.jellyfin.queueOfflineProgress(
                            profileId = offline.profileId,
                            serverUrl = owner.serverIdentity,
                            userId = owner.userIdentity,
                            itemId = offline.itemId,
                            positionMs = reportedMs,
                            durationMs = durMs,
                            markedWatched = reachedThreshold,
                            serverId = verifiedServerId,
                            mediaSourceId = mediaSourceId,
                        )
                    } else {
                        store.plexController.queueOfflineProgress(
                            ratingKey = offline.itemId,
                            positionMs = reportedMs,
                            durationMs = durMs,
                            markedWatched = reachedThreshold,
                            expectedProfileId = offline.profileId,
                            serverMachineIdOverride = offline.plexServerMachineId,
                            userUuidOverride = offline.plexUserUuid,
                        )
                    }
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
                } else if (!alreadyFinished) {
                    saveWatchProgressInternal("replay", target.replay.replayId, target.replay.title, null, posMs, durMs, profileId = ownerProfileId)
                }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val itemId = "${target.channel.channelId}:${target.program.providerStartEpochSec()}"
                val key = PlaybackProgressEntity.buildKey("catchup", itemId)
                if (markCompleted) {
                    clearWatchProgress(key, ownerProfileId)
                } else if (!alreadyFinished) {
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
                } else if (!alreadyFinished) {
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
                if (markCompleted && target.plan.isOffline) {
                    playback.mediaPipelines.persistConfirmedPlexOfflineAlternateProgress(
                        target = target,
                        titlePosMs = target.plan.partSpan?.titleTime(posMs) ?: posMs,
                        durMs = durMs,
                        markCompleted = true,
                    )
                } else if (!markCompleted && canReport) {
                    playback.mediaPipelines.reportPlexTimelineTransition(
                        target = target,
                        state = if (store.uiStateHolder.value.singlePlayer.isPaused) "paused" else "playing",
                        overridePositionMs = posMs,
                    )
                }
            }
            is ActivePlaybackTarget.LocalMediaItem -> {
                if (!alreadyFinished || markCompleted) {
                    val partAssetId = target.partAssetIds.getOrElse(target.activePartIndex) { "" }
                    val effectiveDur = durMs.takeIf { it > 0L } ?: target.durationMs
                    val isLastPart = target.partAssetIds.isEmpty() || target.activePartIndex >= target.partAssetIds.lastIndex
                    val reachedThreshold = isLastPart && (markCompleted || hasReachedWatchedThreshold(posMs, effectiveDur))
                    val knownTitlePosMs = if (target.partAssetIds.size <= 1) {
                        posMs
                    } else {
                        val partDurs = LongArray(target.partAssetIds.size) { idx ->
                            if (idx == target.activePartIndex && durMs > 0L) durMs else -1L
                        }
                        LocalMultipartResolver.createTimeline(target.partAssetIds, partDurs)
                            .knownTitlePositionMsOrNull(partAssetId, posMs)
                    }
                    // G01: Write confirmed local progress strictly to local_media_progress (ZERO remote outbox writes).
                    if (markCompleted || posMs >= 5_000L || target.activePartIndex > 0) {
                        store.jobs.launchTracked(store.parentScope) {
                            store.localMediaController.recordConfirmedLocalProgress(
                                profileId = ownerProfileId,
                                editionId = target.editionId,
                                partAssetId = partAssetId,
                                confirmedPartPositionMs = posMs,
                                knownTitlePositionMs = knownTitlePosMs,
                                durationMs = effectiveDur,
                                completed = reachedThreshold,
                            )
                        }
                    }
                }
            }
            is ActivePlaybackTarget.LiveChannel -> Unit
        }
    }

    private fun extractJellyfinMediaSourceId(
        offline: VodDownloadEntity,
        owner: OfflineDownloadMetadataEnvelope,
    ): String {
        val parsed = offline.streamRef.trim().toParsedHttpUrlOrNull()
        val fromQuery = parsed?.let { url ->
            url.queryParameter("mediaSourceId")?.trim()?.takeIf { it.isNotEmpty() }
                ?: url.queryParameter("MediaSourceId")?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (!fromQuery.isNullOrBlank()) return fromQuery
        return owner.plexVersionKey.trim()
    }

    fun startWatchProgressTracker() {
        store.jobs.launchKeyed(store.parentScope, HostLifecycleCoordinator.JOB_WATCH_PROGRESS) {
            while (store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && !store.uiStateHolder.value.singlePlayer.isLiveStream) {
                delay(10_000L)
                if (!store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen || store.uiStateHolder.value.singlePlayer.isLiveStream) break
                playback.syncSlot0ClockAndRangeToState()
                if (!store.uiStateHolder.value.singlePlayer.isPaused) {
                    persistCurrentNonLiveProgress()
                }
            }
        }
    }
}
