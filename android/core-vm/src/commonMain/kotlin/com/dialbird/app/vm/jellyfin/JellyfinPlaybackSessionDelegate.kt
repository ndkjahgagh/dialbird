package com.dialbird.app.vm.jellyfin

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.JellyfinChapterInfo
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinTrickplayInfo
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.ControllerAccessPolicy
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Handles Jellyfin playback session lifecycle: media segments, auto-skip, trickplay sprite specs,
 * progress heartbeats, stopped session reporting, restore stops, and bounded shutdown flushes.
 */
internal class JellyfinPlaybackSessionDelegate(
    private val ctx: JellyfinControllerContext,
) {
    private var jellyfinProgressJob: Job? = null
    private var outboxFlushJob: Job? = null
    private val outboxMutex = Mutex()
    private var jellyfinSegmentsJob: Job? = null
    private var jellyfinSeekMetadataJob: Job? = null
    private val autoSkippedSegmentIds = LinkedHashSet<String>()
    private val segmentSkipLock = SynchronizedObject()

    // H09: Track requested start position and whether playback has reached it so closing/failing
    // before the initial seek completes never reports PositionTicks=0 and wipes server resume state.
    private val sessionStartLock = SynchronizedObject()
    private var activeSessionId: String = ""
    private var activeSessionStartPosMs: Long = 0L
    private var activeSessionReachedStart: Boolean = true
    private val savedStopSessions = LinkedHashSet<String>()

    private data class SavedStopRecord(
        val revision: Long,
        val scopeKey: String,
        val queueRevision: Long,
    )

    private data class RemoteBaselineSnapshot(
        val watched: Boolean,
        val positionMs: Long,
        val lastPlayedMs: Long,
    )

    private fun lookupLoadedItemSnapshot(itemId: String): JellyfinItem? {
        val cleanId = itemId.trim()
        if (cleanId.isEmpty()) return null
        val jf = ctx.ui.value.jellyfin
        return (sequenceOf(jf.selectedDetailItem).filterNotNull() +
            jf.detailEpisodes.asSequence() +
            jf.resumeItems.asSequence() +
            jf.nextUpItems.asSequence() +
            jf.latestItems.asSequence() +
            jf.browseItems.asSequence())
            .firstOrNull { it.id == cleanId }
    }

    private fun resolveEffectiveServerId(
        serverUrl: String,
        userId: String,
        explicitServerId: String = "",
        cfg: JellyfinConfig? = null,
    ): String {
        val cleanExplicit = explicitServerId.trim()
        if (cleanExplicit.isNotEmpty()) return cleanExplicit
        val cleanUser = userId.trim()
        val canonicalUrl = OfflineDownloadMetadataCodec.canonicalizeServerUrl(serverUrl)
        if (cfg != null && cfg.isConfigured && cfg.serverId.isNotBlank()) {
            val cfgUserMatches = cleanUser.isEmpty() || cfg.userId.trim().equals(cleanUser, ignoreCase = true)
            val cfgUrlMatches = canonicalUrl.isEmpty() ||
                OfflineDownloadMetadataCodec.canonicalizeServerUrl(cfg.serverUrl) == canonicalUrl
            if (cfgUserMatches && cfgUrlMatches) return cfg.serverId.trim()
        }
        val activeId = ctx.activeServerId.trim()
        if (activeId.isNotEmpty()) {
            val jf = ctx.ui.value.jellyfin
            val uiUserMatches = cleanUser.isEmpty() || jf.userId.trim().equals(cleanUser, ignoreCase = true)
            val uiUrlMatches = canonicalUrl.isEmpty() ||
                OfflineDownloadMetadataCodec.canonicalizeServerUrl(jf.serverUrl) == canonicalUrl
            if (jf.isConfigured && uiUserMatches && uiUrlMatches) return activeId
        }
        return ""
    }

    fun recordSessionStartPosition(playSessionId: String, requestedStartPosMs: Long) {
        val safeStart = requestedStartPosMs.takeIf { it != PlaybackConstants.TIME_UNSET && it > 0L } ?: 0L
        synchronized(sessionStartLock) {
            activeSessionId = playSessionId
            activeSessionStartPosMs = safeStart
            activeSessionReachedStart = safeStart <= 0L
        }
    }

    fun currentSessionStartPositionMs(playSessionId: String): Long? = synchronized(sessionStartLock) {
        if (activeSessionId == playSessionId && activeSessionStartPosMs > 0L) activeSessionStartPosMs else null
    }

    internal fun resolveSafeReportPositionMs(playSessionId: String, observedPosMs: Long?): Long? =
        synchronized(sessionStartLock) {
            if (activeSessionId != playSessionId || activeSessionStartPosMs <= 0L) {
                return@synchronized observedPosMs
            }
            val threshold = (activeSessionStartPosMs - 2_000L).coerceAtLeast(0L)
            if (observedPosMs != null && observedPosMs >= threshold) {
                activeSessionReachedStart = true
                return@synchronized observedPosMs
            }
            if (!activeSessionReachedStart) {
                if (observedPosMs == null || observedPosMs <= 0L) {
                    return@synchronized activeSessionStartPosMs
                }
            }
            observedPosMs
        }

    private fun clearTrackedSessionStart(playSessionId: String? = null) {
        synchronized(sessionStartLock) {
            if (playSessionId != null && activeSessionId != playSessionId) return
            activeSessionId = ""
            activeSessionStartPosMs = 0L
            activeSessionReachedStart = true
        }
    }

    internal data class PendingStopSnapshot(
        val client: JellyfinClient,
        val plan: JellyfinPlaybackPlan,
        val positionMs: Long,
        val isTranscoding: Boolean,
        val deviceName: String,
        val playMethod: JellyfinPlayMethod,
        val profileId: String,
    )

    val activeMediaSegments: List<JellyfinMediaSegment>
        get() = ctx.ui.value.singlePlayer.activeMediaSegments

    fun activeSkipSegment(positionMs: Long): JellyfinMediaSegment? {
        if (positionMs < 0L) return null
        val segments = ctx.ui.value.singlePlayer.activeMediaSegments
        if (segments.isEmpty()) return null
        return segments.firstOrNull { seg ->
            seg.type.isSkippable && positionMs >= seg.startMs && positionMs < seg.endMs
        }
    }

    fun hydrateSkipSegmentMode() {
        val raw = ctx.prefs?.getString(PREF_JELLYFIN_SKIP_MODE, null)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val parsed = JellyfinSkipSegmentMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: return
        if (ctx.ui.value.jellyfinSkipMode != parsed) {
            ctx.ui.update { it.copy(jellyfinSkipMode = parsed) }
        }
    }

    fun setSkipSegmentMode(mode: JellyfinSkipSegmentMode) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        ctx.ui.update { it.copy(jellyfinSkipMode = mode) }
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        ctx.prefs?.edit { putString(PREF_JELLYFIN_SKIP_MODE, mode.name) }
    }

    private fun buildTrickplayTileSpec(
        trickplay: JellyfinTrickplayInfo,
        positionMs: Long,
        serverUrl: String,
        authHeaderValue: String,
        allowPrivateLan: Boolean,
    ): JellyfinTrickplayTileSpec? {
        val cleanBase = serverUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(cleanBase)) return null
        if (!allowPrivateLan && !StreamUrlResolver.isPublicNonLanHttpUrl(cleanBase)) return null
        if (trickplay.itemId.isBlank() || trickplay.width <= 0 || trickplay.height <= 0) return null

        val cols = trickplay.tileWidth.coerceAtLeast(1)
        val rows = trickplay.tileHeight.coerceAtLeast(1)
        val perSheet = cols * rows
        val interval = trickplay.intervalMs.coerceAtLeast(1L)
        val maxThumbIdx = (trickplay.thumbnailCount - 1).coerceAtLeast(0)
        val rawThumbIdx = (positionMs.coerceAtLeast(0L) / interval).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val thumbIdx = if (trickplay.thumbnailCount > 0) rawThumbIdx.coerceIn(0, maxThumbIdx) else rawThumbIdx
        val tileIndex = thumbIdx / perSheet
        val indexInTile = thumbIdx % perSheet
        val row = indexInTile / cols
        val column = indexInTile % cols
        val mediaSrcQuery = trickplay.mediaSourceId.trim().takeIf { it.isNotEmpty() }
            ?.let { "?mediaSourceId=${urlEncodeFormUtf8(it)}" }
            .orEmpty()
        val imageUrl = "$cleanBase/Videos/${urlEncodeFormUtf8(trickplay.itemId)}/Trickplay/${trickplay.width}/$tileIndex.jpg$mediaSrcQuery"
        return JellyfinTrickplayTileSpec(
            imageUrl = imageUrl,
            authHeaderValue = authHeaderValue,
            allowPrivateLan = allowPrivateLan,
            row = row,
            column = column,
            tileWidthPx = trickplay.width,
            tileHeightPx = trickplay.height,
            gridColumns = cols,
            gridRows = rows,
        )
    }

    fun buildActiveTrickplayTileSpec(positionMs: Long): JellyfinTrickplayTileSpec? {
        val trickplay = ctx.ui.value.singlePlayer.jellyfinTrickplay ?: return null
        val jfTarget = ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val serverUrl = ctx.ui.value.jellyfin.serverUrl
        if (jfTarget != null) {
            // The plan carries the token of the server it came from; never attach it to another item or origin.
            if (jfTarget.item.id != trickplay.itemId || jfTarget.plan.mediaSourceId != trickplay.mediaSourceId) return null
            if (!JellyfinClient.isSameOriginUrl(serverUrl, jfTarget.plan.directPlayUrl)) return null
        }
        val authHeader = jfTarget?.plan?.authHeaderValue.orEmpty()
        val allowLan = jfTarget?.plan?.allowPrivateLan ?: StreamUrlResolver.isPrivateLanHostString(
            serverUrl.toParsedHttpUrlOrNull()?.host.orEmpty(),
        )
        return buildTrickplayTileSpec(
            trickplay = trickplay,
            positionMs = positionMs,
            serverUrl = serverUrl,
            authHeaderValue = authHeader,
            allowPrivateLan = allowLan,
        )
    }

    fun evaluateAutoSkipAtPosition(
        positionMs: Long,
        seekTo: (Long) -> Unit,
    ): JellyfinMediaSegment? {
        if (ctx.ui.value.jellyfinSkipMode != JellyfinSkipSegmentMode.AUTO_SKIP) return null
        val seg = activeSkipSegment(positionMs) ?: return null
        val alreadySkipped = synchronized(segmentSkipLock) {
            !autoSkippedSegmentIds.add(seg.id)
        }
        if (alreadySkipped) return null
        seekTo(seg.endMs)
        return seg
    }

    fun cancelProgressHeartbeat() {
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
    }

    fun cancelPendingJellyfinPlaybackPlan() {
        cancelPlanOnly()
        clearMediaSegments()
    }

    fun cancelPlanOnly() {
        ctx.jellyfinPlaybackPlanGen.incrementAndGet()
        ctx.jellyfinPlaybackPlanJob?.cancel()
        ctx.jellyfinPlaybackPlanJob = null
    }

    fun cancelPendingEpisodeQueue() {
        ctx.jellyfinEpisodeQueueJob?.cancel()
        ctx.jellyfinEpisodeQueueJob = null
    }

    fun cancelAllJobs() {
        cancelProgressHeartbeat()
        cancelPendingJellyfinPlaybackPlan()
        cancelPendingEpisodeQueue()
        outboxFlushJob?.cancel()
    }

    fun loadMediaSegmentsForPlayback(itemId: String) {
        jellyfinSegmentsJob?.cancel()
        jellyfinSegmentsJob = null
        ctx.ui.update { cur ->
            if (cur.singlePlayer.activeMediaSegments.isEmpty()) cur
            else cur.copy(singlePlayer = cur.singlePlayer.copy(activeMediaSegments = emptyList()))
        }
        val cleanId = itemId.trim()
        if (cleanId.isEmpty() || !ctx.ui.value.jellyfin.isConfigured) return
        val sessionGen = ctx.jellyfinSessionGen.get()
        val client = ctx.getOrCreateJellyfinClient()
        jellyfinSegmentsJob = ctx.scope.launch {
            val segments = withContext(ctx.ioDispatcher) {
                val cfg = runCatching { ctx.secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                if (!cfg.isConfigured || ctx.jellyfinSessionGen.get() != sessionGen) {
                    emptyList()
                } else {
                    runSuspendCatching {
                        SyncRequests.run {
                            client.fetchMediaSegments(cfg, cleanId, ctx.jellyfinDeviceName())
                        }
                    }.getOrDefault(emptyList())
                }
            }
            withContext(ctx.mainImmediate) {
                val st = ctx.ui.value
                if (ctx.jellyfinSessionGen.get() != sessionGen) return@withContext
                if (st.singlePlayer.isSinglePlayerOpen &&
                    st.singlePlayer.isJellyfinPlayback &&
                    st.singlePlayer.activeChannelId == cleanId
                ) {
                    ctx.ui.update { cur ->
                        cur.copy(singlePlayer = cur.singlePlayer.copy(activeMediaSegments = segments))
                    }
                }
            }
        }
    }

    /**
     * Fetches chapters and seek thumbnails beside playback, which is already opening. The result is dropped
     * unless [target]'s item and media source are still the ones playing in the same Jellyfin session.
     */
    fun loadSeekMetadataForPlayback(target: ActivePlaybackTarget.JellyfinItemTarget) {
        jellyfinSeekMetadataJob?.cancel()
        jellyfinSeekMetadataJob = null
        val itemId = target.item.id
        val mediaSourceId = target.plan.mediaSourceId
        if (itemId.isBlank() || !ctx.ui.value.jellyfin.isConfigured) return
        val sessionGen = ctx.jellyfinSessionGen.get()
        val client = ctx.getOrCreateJellyfinClient()
        jellyfinSeekMetadataJob = ctx.scope.launch {
            val metadata = withContext(ctx.ioDispatcher) {
                val cfg = runCatching { ctx.secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                if (!cfg.isConfigured || ctx.jellyfinSessionGen.get() != sessionGen) {
                    null
                } else {
                    runSuspendCatching {
                        SyncRequests.run {
                            client.fetchSeekMetadataAsync(cfg, itemId, mediaSourceId, ctx.jellyfinDeviceName())
                        }
                    }.getOrNull()
                }
            } ?: return@launch
            val chapters = metadata.chapters.mapIndexed { index, chapter ->
                JellyfinChapterInfo(index = index, name = chapter.name, startMs = chapter.startMs, imageTag = chapter.imageTag)
            }
            val trickplay = metadata.trickplay?.let {
                JellyfinTrickplayInfo(
                    itemId = itemId,
                    mediaSourceId = mediaSourceId,
                    width = it.width,
                    height = it.height,
                    tileWidth = it.tileWidth,
                    tileHeight = it.tileHeight,
                    thumbnailCount = it.thumbnailCount,
                    intervalMs = it.intervalMs,
                )
            }
            withContext(ctx.mainImmediate) {
                if (ctx.jellyfinSessionGen.get() != sessionGen) return@withContext
                val playing = ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget ?: return@withContext
                if (playing.item.id != itemId || playing.plan.mediaSourceId != mediaSourceId) return@withContext
                ctx.ui.update { cur ->
                    val player = cur.singlePlayer
                    if (!player.isSinglePlayerOpen || !player.isJellyfinPlayback || player.activeChannelId != itemId) {
                        cur
                    } else {
                        cur.copy(singlePlayer = player.copy(jellyfinChapters = chapters, jellyfinTrickplay = trickplay))
                    }
                }
            }
        }
    }

    fun clearMediaSegments() {
        jellyfinSegmentsJob?.cancel()
        jellyfinSegmentsJob = null
        jellyfinSeekMetadataJob?.cancel()
        jellyfinSeekMetadataJob = null
        synchronized(segmentSkipLock) {
            autoSkippedSegmentIds.clear()
        }
        ctx.ui.update { cur ->
            if (cur.singlePlayer.activeMediaSegments.isEmpty() &&
                cur.singlePlayer.jellyfinChapters.isEmpty() &&
                cur.singlePlayer.jellyfinTrickplay == null
            ) {
                cur
            } else {
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        activeMediaSegments = emptyList(),
                        jellyfinChapters = emptyList(),
                        jellyfinTrickplay = null,
                    ),
                )
            }
        }
    }

    fun reportStoppedForRestore(
        oldJfClient: JellyfinClient,
        previousJellyfinForStop: JellyfinConfig,
        prevJfTarget: ActivePlaybackTarget.JellyfinItemTarget,
        prevJfPosMs: Long,
        devName: String,
    ) {
        val effectiveMethod = JellyfinClient.resolveEffectivePlayMethod(prevJfTarget.plan, prevJfTarget.usingTranscode)
        launchOrdered {
            if (ctx.markSessionStopped(prevJfTarget.plan.playSessionId)) {
                oldJfClient.reportPlaybackStoppedAsync(
                    config = previousJellyfinForStop,
                    plan = prevJfTarget.plan,
                    positionMs = prevJfPosMs,
                    isTranscoding = prevJfTarget.usingTranscode,
                    deviceName = devName,
                    playMethod = effectiveMethod,
                )
            }
            runCatching { oldJfClient.clearCache() }
        }
    }

    fun onPlaybackPauseChanged(isPaused: Boolean, positionMs: Long? = null) {
        val jfTarget = (ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
            ?: (ctx.host.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget)
            ?: return
        val activePlan = jfTarget.plan
        if (activePlan.playSessionId.isBlank()) return
        val posMs = positionMs
            ?: (if (jfTarget === ctx.host.activeCastTarget || ctx.ui.value.cast.isConnected) {
                ctx.host.castPositionMs().takeIf { it >= 0L }
            } else {
                null
            })
            ?: ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
            ?: 0L
        reportJellyfinProgressAsync(
            plan = activePlan,
            positionMs = posMs,
            isPaused = isPaused,
            isTranscoding = jfTarget.usingTranscode,
            stopped = false,
            playMethod = JellyfinClient.resolveEffectivePlayMethod(activePlan, jfTarget.usingTranscode),
            audioStreamIndex = activePlan.selectedAudioStreamIndex,
            subtitleStreamIndex = activePlan.selectedSubtitleStreamIndex,
        )
    }

    fun startJellyfinProgressHeartbeat(target: ActivePlaybackTarget.JellyfinItemTarget) {
        jellyfinProgressJob?.cancel()
        if (target.plan.playSessionId.isBlank()) {
            jellyfinProgressJob = null
            return
        }
        jellyfinProgressJob = ctx.scope.launch {
            while (isActive &&
                (ctx.host.isHostForeground() || ctx.ui.value.isInPictureInPictureMode) &&
                !ctx.ui.value.cast.isConnected &&
                ctx.ui.value.singlePlayer.isSinglePlayerOpen &&
                ctx.playback.activeTarget is ActivePlaybackTarget.JellyfinItemTarget
            ) {
                delay(PROGRESS_HEARTBEAT_INTERVAL_MS)
                if (!isActive || (!ctx.host.isHostForeground() && !ctx.ui.value.isInPictureInPictureMode) || ctx.ui.value.cast.isConnected) break
                val curTarget = ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget ?: break
                if (curTarget.plan.playSessionId != target.plan.playSessionId) break
                if (ctx.host.slot0Status() == SlotPlaybackStatus.ENDED) {
                    val endPosMs = ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
                        ?: curTarget.item.durationMs.takeIf { it > 0L }
                        ?: 0L
                    stopActiveJellyfinSessionIfNeeded(curTarget, posMs = endPosMs, isPaused = true)
                    break
                }
                // M86: Keep sending progress heartbeats while paused (with isPaused=true) so Jellyfin
                // does not kill paused HLS transcodes after 60 s or drop idle sessions after 5 min.
                if (ctx.ui.value.singlePlayer.upNextCountdownSec > 0) {
                    continue
                }
                val pausedNow = ctx.ui.value.singlePlayer.isPaused
                val rawPosMs = ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
                val posMs = resolveSafeReportPositionMs(curTarget.plan.playSessionId, rawPosMs) ?: continue
                val activePlan = curTarget.plan
                val method = JellyfinClient.resolveEffectivePlayMethod(activePlan, curTarget.usingTranscode)
                reportJellyfinProgressAsync(
                    plan = activePlan,
                    positionMs = posMs,
                    isPaused = pausedNow,
                    isTranscoding = curTarget.usingTranscode,
                    stopped = false,
                    playMethod = method,
                    audioStreamIndex = activePlan.selectedAudioStreamIndex,
                    subtitleStreamIndex = activePlan.selectedSubtitleStreamIndex,
                )
            }
        }
    }

    fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = ctx.playback.activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ) {
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        clearMediaSegments()
        val jfTarget = target as? ActivePlaybackTarget.JellyfinItemTarget ?: return
        val activePlan = jfTarget.plan
        if (activePlan.playSessionId.isBlank()) return
        val rawPosMs = posMs
            ?: (if (jfTarget === ctx.host.activeCastTarget || ctx.ui.value.cast.isConnected) {
                ctx.host.castPositionMs().takeIf { it > 0L }
            } else {
                null
            })
            ?: ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
            ?: ctx.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
        val reportPosMs = resolveSafeReportPositionMs(activePlan.playSessionId, rawPosMs)
            ?: currentSessionStartPositionMs(activePlan.playSessionId)
            ?: 0L
        clearTrackedSessionStart(activePlan.playSessionId)
        reportJellyfinProgressAsync(
            plan = activePlan,
            positionMs = reportPosMs,
            isPaused = isPaused,
            isTranscoding = jfTarget.usingTranscode,
            stopped = true,
            playMethod = JellyfinClient.resolveEffectivePlayMethod(activePlan, jfTarget.usingTranscode),
            audioStreamIndex = activePlan.selectedAudioStreamIndex,
            subtitleStreamIndex = activePlan.selectedSubtitleStreamIndex,
        )
    }

    fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
        handoffStartPositionMs: Long? = null,
    ) {
        if (plan.playSessionId.isBlank()) return
        val client = ctx.jellyfinClientInstance ?: if (handoffStartPositionMs != null) ctx.getOrCreateJellyfinClient() else return
        val profileId = ctx.ui.value.activeProfile.id
        val devName = ctx.jellyfinDeviceName()
        val effectiveMethod = JellyfinClient.resolveEffectivePlayMethod(plan, isTranscoding, playMethod)
        val sessionGen = ctx.jellyfinSessionGen.get()
        val owner = ctx.ui.value.jellyfin
        val stoppedAtMs = vmCurrentTimeMs()
        // For local stops (non-handoff), pre-save outside ctx.scope so app shutdown while waiting on
        // jellyfinReportMutex does not lose the position; retire that exact revision if guards abort.
        // For external handoffs, wait until profile/user/server identity and sessionGen guards pass.
        val savedRecord = if (stopped && handoffStartPositionMs == null) {
            saveStopAsync(profileId, owner, plan, positionMs)
        } else {
            null
        }
        suspend fun retireAbortedSave() {
            val saved = savedRecord?.await() ?: return
            val db = ctx.dbProvider ?: return
            val user = owner.userId.trim()
            val itemId = plan.itemId.trim()
            if (saved.scopeKey.isEmpty() || user.isEmpty() || itemId.isEmpty()) return
            runSuspendCatching {
                db().plexOfflineProgressOutboxDao().markSyncedIfRevisionMatches(
                    profileId = profileId,
                    plexUserUuid = user,
                    serverMachineId = saved.scopeKey,
                    ratingKey = itemId,
                    expectedUpdatedAtEpochMs = saved.revision,
                    expectedQueueRevision = saved.queueRevision,
                    syncedAtEpochMs = vmCurrentTimeMs(),
                )
            }
        }
        launchOrdered {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
            if (!cfg.isConfigured || ctx.jellyfinSessionGen.get() != sessionGen ||
                plan.playSessionId in ctx.stoppedJellyfinSessions || ctx.isSessionRetired(plan.playSessionId)
            ) {
                retireAbortedSave()
                return@launchOrdered
            }
            if (!stopped) {
                client.reportPlaybackProgressAsync(
                    config = cfg,
                    plan = plan,
                    positionMs = positionMs,
                    isPaused = isPaused,
                    isTranscoding = isTranscoding,
                    deviceName = devName,
                    playMethod = effectiveMethod,
                    audioStreamIndex = audioStreamIndex,
                    subtitleStreamIndex = subtitleStreamIndex,
                )
                return@launchOrdered
            }
            val effectiveSavedRecord = if (handoffStartPositionMs != null) {
                val current = ctx.ui.value
                if (profileId != current.activeProfile.id || current.isProfileSelectionRequired ||
                    current.jellyfin.userId != cfg.userId || current.jellyfin.serverUrl != cfg.serverUrl
                ) return@launchOrdered
                // The local session was stopped on background. Open this distinct handoff
                // before closing it at the returned position, under the same identity lock.
                client.reportPlaybackStartAsync(
                    config = cfg,
                    plan = plan,
                    positionMs = handoffStartPositionMs,
                    isTranscoding = isTranscoding,
                    deviceName = devName,
                    playMethod = effectiveMethod,
                )
                if (ctx.jellyfinSessionGen.get() != sessionGen) return@launchOrdered
                saveStopAsync(profileId, owner, plan, positionMs, providerServerId = cfg.serverId)
            } else {
                savedRecord
            }
            val revision = effectiveSavedRecord?.await()?.revision ?: stoppedAtMs
            ctx.markSessionStopped(plan.playSessionId)
            val sent = client.reportPlaybackStoppedAsync(
                config = cfg,
                plan = plan,
                positionMs = positionMs,
                isTranscoding = isTranscoding,
                deviceName = devName,
                playMethod = effectiveMethod,
                audioStreamIndex = audioStreamIndex,
                subtitleStreamIndex = subtitleStreamIndex,
            )
            if (sent.isSuccess) {
                val effectiveServerId = cfg.serverId.trim()
                retireQueuedProgress(cfg.serverUrl, cfg.userId, plan.itemId, revision, serverId = effectiveServerId)
                if (!owner.serverUrl.equals(cfg.serverUrl, ignoreCase = true) && owner.serverUrl.isNotBlank()) {
                    retireQueuedProgress(owner.serverUrl, owner.userId, plan.itemId, revision, serverId = effectiveServerId)
                }
            } else {
                scheduleOutboxFlush()
            }
            ctx.jellyfinHomeStale = true
        }
    }

    /**
     * Joins the fair report mutex before returning, so reports reach the server in the order they were made.
     * The yield moves [block] off the caller's thread.
     */
    private fun launchOrdered(block: suspend () -> Unit) {
        ctx.scope.launch(ctx.ioDispatcher, CoroutineStart.UNDISPATCHED) {
            ctx.jellyfinReportMutex.withLock {
                yield()
                block()
            }
        }
    }

    private fun launchReport(block: suspend (JellyfinConfig) -> Unit) {
        val sessionGen = ctx.jellyfinSessionGen.get()
        launchOrdered {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
            if (cfg.isConfigured && ctx.jellyfinSessionGen.get() == sessionGen) block(cfg)
        }
    }

    fun reportPlaybackStart(target: ActivePlaybackTarget.JellyfinItemTarget, positionMs: Long) {
        val client = ctx.jellyfinClientInstance ?: return
        if (target.plan.playSessionId.isBlank()) return
        synchronized(sessionStartLock) { savedStopSessions.remove(target.plan.playSessionId) }
        launchReport { cfg ->
            if (ctx.playback.activeTarget !== target) return@launchReport
            // A session stopped on background may be starting again.
            ctx.stoppedJellyfinSessions.remove(target.plan.playSessionId)
            client.reportPlaybackStartAsync(
                config = cfg,
                plan = target.plan,
                positionMs = positionMs.coerceAtLeast(0L),
                isTranscoding = target.usingTranscode,
                deviceName = ctx.jellyfinDeviceName(),
            )
        }
    }

    /** Releases a conversion the server prepared for a plan that was never opened. */
    fun discardPlaybackPlan(plan: JellyfinPlaybackPlan) {
        val client = ctx.jellyfinClientInstance ?: return
        if (plan.playMethod == JellyfinPlayMethod.DIRECT_PLAY || plan.playSessionId.isBlank()) return
        launchReport { cfg -> client.stopActiveTranscodeAsync(cfg, plan.playSessionId, ctx.jellyfinDeviceName()) }
    }

    /** Stores the first stop of a session before it is sent, outside [ctx]'s scope so that closing the app does not lose it. */
    private fun saveStopAsync(
        profileId: String,
        owner: JellyfinUiState,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        providerServerId: String = "",
    ): Deferred<SavedStopRecord?>? {
        if (ctx.isSessionRetired(plan.playSessionId)) return null
        synchronized(sessionStartLock) {
            if (!savedStopSessions.add(plan.playSessionId)) return null
            if (savedStopSessions.size > 32) savedStopSessions.remove(savedStopSessions.first())
        }
        return CoroutineScope(ctx.ioDispatcher).async {
            saveStop(
                profileId = profileId,
                serverUrl = owner.serverUrl,
                userId = owner.userId,
                itemId = plan.itemId,
                positionMs = positionMs,
                serverId = providerServerId,
                mediaSourceId = plan.mediaSourceId,
            )
        }
    }

    /** The server applies its own watched rule to a stop report, so only the position is kept. */
    private suspend fun saveStop(
        profileId: String,
        serverUrl: String,
        userId: String,
        itemId: String,
        positionMs: Long,
        serverId: String = "",
        mediaSourceId: String = "",
    ): SavedStopRecord? =
        if (positionMs < MIN_QUEUED_POSITION_MS) null
        else saveProgress(
            profileId = profileId,
            serverUrl = serverUrl,
            userId = userId,
            itemId = itemId,
            positionMs = positionMs,
            durationMs = 0L,
            markedWatched = false,
            serverId = serverId,
            mediaSourceId = mediaSourceId,
        )

    private suspend fun retireQueuedProgress(
        serverUrl: String,
        userId: String,
        itemId: String,
        upToEpochMs: Long,
        serverId: String = "",
    ) {
        val db = ctx.dbProvider ?: return
        val cleanUser = userId.trim()
        val cleanItem = itemId.trim()
        if (cleanUser.isEmpty() || cleanItem.isEmpty()) return
        val canonicalScope = PlexOfflineOutboxSyncer.jellyfinServerId(serverUrl, serverId)
        val legacyScope = PlexOfflineOutboxSyncer.jellyfinServerId(serverUrl)
        val scopes = listOf(canonicalScope, legacyScope).filter { it.isNotEmpty() }.distinct()
        val syncedAt = vmCurrentTimeMs()
        for (scope in scopes) {
            runSuspendCatching {
                db().plexOfflineProgressOutboxDao().retireProgress(
                    plexUserUuid = cleanUser,
                    serverMachineId = scope,
                    ratingKey = cleanItem,
                    upToEpochMs = upToEpochMs,
                    syncedAtEpochMs = syncedAt,
                )
            }
        }
    }

    suspend fun queueOfflineProgress(
        profileId: String,
        serverUrl: String,
        userId: String,
        itemId: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        serverId: String = "",
        mediaSourceId: String = "",
        actionType: String? = null,
        baselineKnown: Boolean? = null,
        baselineWatched: Boolean = false,
        baselinePositionMs: Long = 0L,
        baselineLastPlayedMs: Long = 0L,
        lastConfirmedPositionMs: Long? = null,
        lastConfirmedEpochMs: Long? = null,
    ) {
        if (saveProgress(
                profileId = profileId,
                serverUrl = serverUrl,
                userId = userId,
                itemId = itemId,
                positionMs = positionMs,
                durationMs = durationMs,
                markedWatched = markedWatched,
                serverId = serverId,
                mediaSourceId = mediaSourceId,
                actionType = actionType,
                baselineKnown = baselineKnown,
                baselineWatched = baselineWatched,
                baselinePositionMs = baselinePositionMs,
                baselineLastPlayedMs = baselineLastPlayedMs,
                lastConfirmedPositionMs = lastConfirmedPositionMs,
                lastConfirmedEpochMs = lastConfirmedEpochMs,
            ) != null
        ) {
            scheduleOutboxFlush()
        }
    }

    /** Returns the stored revision and canonical scope key, or null when nothing was stored. */
    private suspend fun saveProgress(
        profileId: String,
        serverUrl: String,
        userId: String,
        itemId: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        serverId: String = "",
        mediaSourceId: String = "",
        actionType: String? = null,
        baselineKnown: Boolean? = null,
        baselineWatched: Boolean = false,
        baselinePositionMs: Long = 0L,
        baselineLastPlayedMs: Long = 0L,
        lastConfirmedPositionMs: Long? = null,
        lastConfirmedEpochMs: Long? = null,
    ): SavedStopRecord? {
        val db = ctx.dbProvider ?: return null
        val cleanUser = userId.trim()
        val cleanItem = itemId.trim()
        if (cleanUser.isEmpty() || cleanItem.isEmpty()) return null
        return withContext(ctx.ioDispatcher) {
            val storedCfg = runCatching { ctx.secretStore.getJellyfinConfig() }.getOrNull()
            val resolvedServerId = resolveEffectiveServerId(
                serverUrl = serverUrl,
                userId = cleanUser,
                explicitServerId = serverId,
                cfg = storedCfg,
            )
            val scopeKey = PlexOfflineOutboxSyncer.jellyfinServerId(serverUrl, resolvedServerId)
            if (scopeKey.isEmpty()) return@withContext null
            val dao = db().plexOfflineProgressOutboxDao()
            val existingPending = runSuspendCatching {
                dao.getByKey(profileId, cleanUser, scopeKey, cleanItem)
            }.getOrNull()?.takeIf { it.syncedAtEpochMs == null }
            val loadedItem = lookupLoadedItemSnapshot(cleanItem)
            val resolvedBaseline = when {
                baselineKnown == true -> RemoteBaselineSnapshot(
                    watched = baselineWatched,
                    positionMs = baselinePositionMs.coerceAtLeast(0L),
                    lastPlayedMs = baselineLastPlayedMs.coerceAtLeast(0L),
                )
                baselineKnown == false -> null
                existingPending?.baselineKnown == true -> RemoteBaselineSnapshot(
                    watched = existingPending.baselineWatched,
                    positionMs = existingPending.baselinePositionMs,
                    lastPlayedMs = existingPending.baselineLastPlayedMs,
                )
                loadedItem != null -> RemoteBaselineSnapshot(
                    watched = loadedItem.played,
                    positionMs = loadedItem.resumePositionMs.coerceAtLeast(0L),
                    lastPlayedMs = loadedItem.lastPlayedEpochMs.coerceAtLeast(0L),
                )
                else -> null
            }
            val resolvedActionType = when {
                !actionType.isNullOrBlank() -> actionType.trim()
                existingPending?.actionType == PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART && !markedWatched ->
                    PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART
                else -> PlexOfflineProgressOutboxEntity.ACTION_PROGRESS
            }
            val resolvedMediaSourceId = mediaSourceId.trim()
                .ifBlank { existingPending?.mediaSourceId?.trim().orEmpty() }
                .ifBlank { loadedItem?.primaryMediaSourceId?.trim().orEmpty() }
            val nowMs = vmCurrentTimeMs()
            val safePosMs = positionMs.coerceAtLeast(0L)
            val effConfirmedPosMs = (lastConfirmedPositionMs
                ?: existingPending?.lastConfirmedPositionMs?.takeIf { it > 0L }
                ?: safePosMs).coerceAtLeast(0L)
            val effConfirmedEpochMs = (lastConfirmedEpochMs
                ?: existingPending?.lastConfirmedEpochMs?.takeIf { it > 0L }
                ?: nowMs).coerceAtLeast(0L)
            val revision = runSuspendCatching {
                dao.queueNewProgress(
                    PlexOfflineProgressOutboxEntity(
                        profileId = profileId,
                        plexUserUuid = cleanUser,
                        serverMachineId = scopeKey,
                        ratingKey = cleanItem,
                        positionMs = safePosMs,
                        durationMs = durationMs.coerceAtLeast(0L),
                        markedWatched = markedWatched,
                        updatedAtEpochMs = nowMs,
                        actionType = resolvedActionType,
                        baselineKnown = resolvedBaseline != null,
                        baselineWatched = resolvedBaseline?.watched ?: false,
                        baselinePositionMs = resolvedBaseline?.positionMs ?: 0L,
                        baselineLastPlayedMs = resolvedBaseline?.lastPlayedMs ?: 0L,
                        lastConfirmedPositionMs = effConfirmedPosMs,
                        lastConfirmedEpochMs = effConfirmedEpochMs,
                        mediaSourceId = resolvedMediaSourceId,
                        providerServerId = resolvedServerId,
                    ),
                )
            }.getOrNull() ?: return@withContext null
            val savedQueueRevision = runSuspendCatching {
                dao.getByKey(profileId, cleanUser, scopeKey, cleanItem)?.queueRevision
            }.getOrNull() ?: 0L
            SavedStopRecord(revision = revision, scopeKey = scopeKey, queueRevision = savedQueueRevision)
        }
    }

    private fun isOwnedByActiveJellyfinSession(
        entry: PlexOfflineProgressOutboxEntity,
        cfg: JellyfinConfig,
    ): Boolean {
        val state = ctx.ui.value
        if (state.isProfileSelectionRequired || !state.enabledModules.jellyfin || !state.jellyfin.isConfigured) {
            return false
        }
        if (entry.profileId != state.activeProfile.id) return false
        if (!cfg.isConfigured) return false
        val activeUser = cfg.userId.trim()
        if (activeUser.isEmpty() || !entry.plexUserUuid.trim().equals(activeUser, ignoreCase = true)) {
            return false
        }
        val cleanServerId = cfg.serverId.trim()
        val canonicalScope = PlexOfflineOutboxSyncer.jellyfinServerId(cfg.serverUrl, cleanServerId)
        val legacyScope = PlexOfflineOutboxSyncer.jellyfinServerId(cfg.serverUrl)
        val entryProviderId = entry.providerServerId.trim()
        if (cleanServerId.isNotEmpty() && entryProviderId.isNotEmpty()) {
            if (!entryProviderId.equals(cleanServerId, ignoreCase = true)) return false
            return entry.serverMachineId == canonicalScope || entry.serverMachineId == legacyScope
        }
        if (cleanServerId.isNotEmpty() && entry.serverMachineId == canonicalScope) {
            return true
        }
        // Never silently adopt an unpinned legacy URL-scoped row onto a verified server.
        return cleanServerId.isEmpty() && legacyScope.isNotEmpty() && entry.serverMachineId == legacyScope
    }

    private fun outboxScopesForRead(
        cfg: JellyfinConfig,
        explicitServerMachineId: String?,
    ): List<String> {
        val explicit = explicitServerMachineId?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return listOf(explicit)
        val canonical = PlexOfflineOutboxSyncer.jellyfinServerId(cfg.serverUrl, cfg.serverId)
        val legacy = PlexOfflineOutboxSyncer.jellyfinServerId(cfg.serverUrl)
        return listOf(canonical, legacy).filter { it.isNotEmpty() }.distinct()
    }

    suspend fun getOutboxConflicts(serverMachineId: String? = null): List<PlexOfflineProgressOutboxEntity> {
        val db = ctx.dbProvider ?: return emptyList()
        return withContext(ctx.ioDispatcher) {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrNull()
                ?.takeIf { it.isConfigured } ?: return@withContext emptyList()
            val scopes = outboxScopesForRead(cfg, serverMachineId)
            val rows = if (scopes.isEmpty()) {
                emptyList()
            } else {
                scopes.flatMap { PlexOfflineOutboxSyncer.getConflicts(db(), it) }
            }
            rows.filter { isOwnedByActiveJellyfinSession(it, cfg) }
        }
    }

    suspend fun getOutboxBlocked(serverMachineId: String? = null): List<PlexOfflineProgressOutboxEntity> {
        val db = ctx.dbProvider ?: return emptyList()
        return withContext(ctx.ioDispatcher) {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrNull()
                ?.takeIf { it.isConfigured } ?: return@withContext emptyList()
            val scopes = outboxScopesForRead(cfg, serverMachineId)
            val rows = if (scopes.isNotEmpty()) {
                scopes.flatMap { PlexOfflineOutboxSyncer.getBlocked(db(), it) }
            } else {
                PlexOfflineOutboxSyncer.getActionable(db(), null)
                    .filter { it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED }
            }
            rows.filter { isOwnedByActiveJellyfinSession(it, cfg) }
        }
    }

    suspend fun getOutboxActionable(serverMachineId: String? = null): List<PlexOfflineProgressOutboxEntity> {
        val db = ctx.dbProvider ?: return emptyList()
        return withContext(ctx.ioDispatcher) {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrNull()
                ?.takeIf { it.isConfigured } ?: return@withContext emptyList()
            val scopes = outboxScopesForRead(cfg, serverMachineId)
            val rows = if (scopes.isEmpty()) {
                emptyList()
            } else {
                scopes.flatMap { PlexOfflineOutboxSyncer.getActionable(db(), it) }
            }
            rows.filter { isOwnedByActiveJellyfinSession(it, cfg) }
        }
    }

    suspend fun resolveOutboxConflictUseLocal(entry: PlexOfflineProgressOutboxEntity): Boolean {
        val db = ctx.dbProvider ?: return false
        return withContext(ctx.ioDispatcher) {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrNull() ?: return@withContext false
            if (!isOwnedByActiveJellyfinSession(entry, cfg)) return@withContext false
            val resolved = PlexOfflineOutboxSyncer.resolveConflictUseLocal(db(), entry, vmCurrentTimeMs())
            if (resolved) scheduleOutboxFlush()
            resolved
        }
    }

    suspend fun resolveOutboxConflictUseServer(entry: PlexOfflineProgressOutboxEntity): Boolean {
        val db = ctx.dbProvider ?: return false
        return withContext(ctx.ioDispatcher) {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrNull() ?: return@withContext false
            if (!isOwnedByActiveJellyfinSession(entry, cfg)) return@withContext false
            PlexOfflineOutboxSyncer.resolveConflictUseServer(db(), entry, vmCurrentTimeMs())
        }
    }

    suspend fun retryBlockedOutboxEntry(entry: PlexOfflineProgressOutboxEntity): Boolean {
        val db = ctx.dbProvider ?: return false
        return withContext(ctx.ioDispatcher) {
            val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrNull() ?: return@withContext false
            if (!isOwnedByActiveJellyfinSession(entry, cfg)) return@withContext false
            val retried = PlexOfflineOutboxSyncer.retryBlocked(db(), entry, vmCurrentTimeMs())
            if (retried) scheduleOutboxFlush()
            retried
        }
    }

    private fun scheduleOutboxFlush() {
        // Longer than the save interval, so a playing download is sent once, after it stops.
        outboxFlushJob?.cancel()
        outboxFlushJob = ctx.scope.launch {
            delay(OUTBOX_FLUSH_DELAY_MS)
            flushOfflineProgress()
        }
    }

    /** Explicit toggles follow any in-flight flush. Retire only rows owned by this profile/server/user. */
    suspend fun setWatchedAndRetireProgress(
        cfg: JellyfinConfig,
        profileId: String,
        item: JellyfinItem,
        loadedChildIds: Set<String>,
        send: suspend () -> Boolean,
    ): Boolean = outboxMutex.withLock {
        val db = ctx.dbProvider?.invoke()
        if (db == null) return@withLock send()
        val canonicalScope = PlexOfflineOutboxSyncer.jellyfinServerId(cfg.serverUrl, cfg.serverId)
        val legacyScope = PlexOfflineOutboxSyncer.jellyfinServerId(cfg.serverUrl)
        val scopesToCheck = listOf(canonicalScope, legacyScope).filter { it.isNotEmpty() }.distinct()
        val cleanCfgServerId = cfg.serverId.trim()
        val user = cfg.userId.trim()
        val id = item.id.trim()
        val matches = db.vodDownloadDao().getForProfile(profileId).filter { dl ->
            if (dl.sourceId != "jellyfin") return@filter false
            val owner = OfflineDownloadMetadataCodec.decode(dl.markersJson)
            if (!owner.userIdentity.trim().equals(user, ignoreCase = true)) return@filter false
            val ownerServerMatches = if (cleanCfgServerId.isNotEmpty() && owner.jellyfinServerId.isNotBlank()) {
                owner.jellyfinServerId.trim().equals(cleanCfgServerId, ignoreCase = true)
            } else {
                PlexOfflineOutboxSyncer.jellyfinServerId(owner.serverIdentity) == legacyScope
            }
            if (!ownerServerMatches) return@filter false
            dl.itemId == id || dl.itemId in loadedChildIds ||
                (item.type.equals("Series", true) && dl.seriesId == id) ||
                (item.type.equals("Season", true) && item.seriesId.isNotBlank() && dl.seriesId == item.seriesId &&
                    item.seasonNumber != null && dl.seasonNumber == item.seasonNumber)
        }
        val keys = loadedChildIds + id + matches.map { it.itemId }
        val outbox = db.plexOfflineProgressOutboxDao()
        val pending = scopesToCheck.flatMap { scope ->
            keys.mapNotNull { outbox.getByKey(profileId, user, scope, it) }
        }.filter { it.syncedAtEpochMs == null }
        if (!send()) return@withLock false
        val retiredAtMs = vmCurrentTimeMs()
        db.runInWriteTransaction {
            val progress = db.playbackProgressDao()
            for (row in pending) {
                outbox.markSyncedIfRevisionMatches(
                    profileId = profileId,
                    plexUserUuid = user,
                    serverMachineId = row.serverMachineId,
                    ratingKey = row.ratingKey,
                    expectedUpdatedAtEpochMs = row.updatedAtEpochMs,
                    expectedQueueRevision = row.queueRevision,
                    syncedAtEpochMs = retiredAtMs,
                )
            }
            for (key in keys) progress.deleteByKey("jellyfin:$key", profileId)
            for (dl in matches) progress.deleteByKey(PlaybackProgressEntity.buildKey("offline_vod", dl.downloadId), profileId)
        }
        true
    }

    fun flushOfflineProgress() {
        val db = ctx.dbProvider ?: return
        val sessionGen = ctx.jellyfinSessionGen.get()
        fun current() = ctx.jellyfinSessionGen.get() == sessionGen && ctx.ui.value.enabledModules.jellyfin
        if (!current() || !ctx.ui.value.jellyfin.isConfigured) return
        // Not under the report mutex: a long queue must not hold up the reports of what is playing now.
        ctx.scope.launch(ctx.ioDispatcher) {
            outboxMutex.withLock {
                val sent = runSuspendCatching {
                    val cfg = ctx.secretStore.getJellyfinConfig()
                    if (!current()) return@withLock
                    PlexOfflineOutboxSyncer.flushJellyfin(
                        db = db(),
                        client = ctx::getOrCreateJellyfinClient,
                        config = cfg,
                        deviceName = ctx.jellyfinDeviceName(),
                        nowEpochMs = ::vmCurrentTimeMs,
                        shouldContinue = ::current,
                    )
                }.getOrDefault(0)
                if (sent > 0) ctx.jellyfinHomeStale = true
            }
        }
    }

    fun prepareShutdownStopSnapshot(
        isCasting: Boolean,
        activeTarget: ActivePlaybackTarget?,
        slot0PositionMs: Long?,
        cancelOtherJobs: () -> Unit,
    ): PendingStopSnapshot? {
        val activeJfTarget = (activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
            ?.takeIf { !isCasting }
        val activeJfPosMs = activeJfTarget?.let {
            resolveSafeReportPositionMs(it.plan.playSessionId, slot0PositionMs?.takeIf { pos -> pos >= 0L })
        }
            ?: ctx.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
            ?: 0L
        val existingJfClient = ctx.jellyfinClientInstance
        val devName = ctx.jellyfinDeviceName()
        ctx.jellyfinClientInstance = null
        ctx.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        ctx.jellyfinSessionGen.incrementAndGet()
        ctx.jellyfinAuthAttemptGen.incrementAndGet()
        cancelOtherJobs()
        cancelAllJobs()
        if (activeJfTarget == null || existingJfClient == null) {
            existingJfClient?.clearCache()
            return null
        }
        val activePlan = activeJfTarget.plan
        val effectiveMethod = JellyfinClient.resolveEffectivePlayMethod(activePlan, activeJfTarget.usingTranscode)
        return PendingStopSnapshot(
            client = existingJfClient,
            plan = activePlan,
            positionMs = activeJfPosMs,
            isTranscoding = activeJfTarget.usingTranscode,
            deviceName = devName,
            playMethod = effectiveMethod,
            profileId = ctx.ui.value.activeProfile.id,
        )
    }

    suspend fun executeShutdownStopSnapshot(snapshot: PendingStopSnapshot) {
        val plan = snapshot.plan
        withContext(NonCancellable + ctx.ioDispatcher) {
            var unsent: JellyfinConfig? = null
            var delivered: JellyfinConfig? = null
            withTimeoutOrNull(SHUTDOWN_STOP_TIMEOUT_MS) {
                val cfg = runSuspendCatching { ctx.secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                if (!cfg.isConfigured) return@withTimeoutOrNull
                unsent = cfg
                ctx.jellyfinReportMutex.withLock {
                    if (plan.playSessionId.isNotBlank() && !ctx.markSessionStopped(plan.playSessionId)) {
                        unsent = null
                        return@withLock
                    }
                    val sent = snapshot.client.reportPlaybackStoppedAsync(
                        config = cfg,
                        plan = plan,
                        positionMs = snapshot.positionMs,
                        isTranscoding = snapshot.isTranscoding,
                        deviceName = snapshot.deviceName,
                        playMethod = snapshot.playMethod,
                    )
                    if (sent.isSuccess) {
                        unsent = null
                        delivered = cfg
                    }
                }
            }
            unsent?.let {
                saveStop(
                    profileId = snapshot.profileId,
                    serverUrl = it.serverUrl,
                    userId = it.userId,
                    itemId = plan.itemId,
                    positionMs = snapshot.positionMs,
                    serverId = it.serverId,
                    mediaSourceId = plan.mediaSourceId,
                )
            }
            delivered?.let {
                retireQueuedProgress(
                    serverUrl = it.serverUrl,
                    userId = it.userId,
                    itemId = plan.itemId,
                    upToEpochMs = vmCurrentTimeMs(),
                    serverId = it.serverId,
                )
            }
            runCatching { snapshot.client.clearCache() }
        }
    }

    companion object {
        private const val PREF_JELLYFIN_SKIP_MODE = "jellyfin_skip_mode"
        private const val PROGRESS_HEARTBEAT_INTERVAL_MS = 15_000L
        private const val SHUTDOWN_STOP_TIMEOUT_MS = 2_500L
        private const val OUTBOX_FLUSH_DELAY_MS = 15_000L
        private const val MIN_QUEUED_POSITION_MS = 5_000L
    }
}
