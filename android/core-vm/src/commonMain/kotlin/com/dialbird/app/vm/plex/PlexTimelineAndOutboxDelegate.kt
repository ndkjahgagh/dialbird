package com.dialbird.app.vm.plex

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.OutboxSyncStatus
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexSessionOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * Handles Plex real-time `/:/timeline` heartbeats (strictly off-Main for Keystore/Room/network I/O),
 * transition & scrobble reporting, conflict-safe offline progress outbox queuing/flushing, and
 * bounded shutdown stop snapshots.
 */
internal class PlexTimelineAndOutboxDelegate(
    private val ctx: PlexControllerContext,
    private val router: PlexEndpointRouter,
    private val onFlushJellyfin: (suspend () -> Unit)? = null,
) {
    /** S04: Optional Jellyfin outbox flush callback dispatched when resolving/retrying `jellyfin:*` rows. */
    @Volatile var onFlushJellyfinOutbox: (suspend () -> Unit)? = onFlushJellyfin
    private var heartbeatJob: Job? = null
    private var debouncedOutboxFlushJob: Job? = null
    // A slow network operation holds plexReportMutex. Local shutdown checkpoints must
    // still be able to advance the outbox revision without waiting on the network.
    private val outboxWriteMutex = kotlinx.coroutines.sync.Mutex()
    private var checkpointedSession: String? = null
    private val stoppedSessions = LinkedHashSet<String>()
    private val scrobbledSessions = LinkedHashSet<Pair<String, String>>()
    private var lastOutboxWallClockMs: Long = Long.MIN_VALUE
    private var lastOutboxRevisionMs: Long = Long.MIN_VALUE
    private val lastConfirmedTimelineBySession = LinkedHashMap<String, Pair<Long, Long>>()

    private data class RemoteBaselineSnapshot(
        val watched: Boolean,
        val positionMs: Long,
        val lastPlayedMs: Long,
    )

    private fun recordConfirmedTimeline(sessionIdentifier: String, positionMs: Long, epochMs: Long) {
        val cleanSession = sessionIdentifier.trim()
        if (cleanSession.isEmpty()) return
        if (cleanSession !in lastConfirmedTimelineBySession && lastConfirmedTimelineBySession.size >= PlexControllerContext.MAX_STOPPED_SESSIONS) {
            lastConfirmedTimelineBySession.entries.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
        }
        lastConfirmedTimelineBySession[cleanSession] = positionMs.coerceAtLeast(0L) to epochMs.coerceAtLeast(0L)
    }

    private fun lookupLoadedItemSnapshot(ratingKey: String): PlexMediaItem? {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return null
        val p = ctx.ui.value.plex
        return (sequenceOf(p.detailItem).filterNotNull() +
            p.detailChildren.asSequence() +
            p.hubs.asSequence().flatMap { it.items.asSequence() } +
            p.sectionItems.asSequence() +
            p.searchResults.asSequence())
            .firstOrNull { it.ratingKey == cleanKey }
    }

    private fun resolveRemoteBaseline(
        ratingKey: String,
        itemSnapshot: PlexMediaItem? = null,
    ): RemoteBaselineSnapshot? {
        val loaded = lookupLoadedItemSnapshot(ratingKey)
        val candidate = when {
            itemSnapshot != null && (itemSnapshot.viewCount > 0 || itemSnapshot.viewOffsetMs > 0L || itemSnapshot.lastViewedAt > 0L) ->
                itemSnapshot
            loaded != null -> loaded
            else -> null
        } ?: return null
        return RemoteBaselineSnapshot(
            watched = candidate.isWatched,
            positionMs = candidate.viewOffsetMs.coerceAtLeast(0L),
            lastPlayedMs = candidate.lastViewedAt.coerceAtLeast(0L) * 1_000L,
        )
    }

    internal data class PendingShutdownStopSnapshot(
        val client: PlexClient,
        val activeTarget: ActivePlaybackTarget.PlexItemTarget?,
        val positionMs: Long,
        val fallbackBaseUrl: String,
        val transcodeSession: PlexControllerContext.ActiveTranscodeSession?,
    )

    fun startTimelineHeartbeat(
        item: PlexMediaItem,
        part: PlexMediaPart? = item.primaryPart,
        positionMsProvider: () -> Long,
        durationMsProvider: () -> Long,
        pausedProvider: () -> Boolean,
        sessionIdentifier: String = PlatformCrypto.generateUuid(),
        owner: PlexSessionOwner?,
        explicitRestart: Boolean = false,
    ) {
        heartbeatJob?.cancel()
        val sessionGen = ctx.plexSessionGen.get()
        val durationFallback = part?.durationMs?.takeIf { it > 0L } ?: item.durationMs
        val actionType = if (explicitRestart) {
            PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART
        } else {
            PlexOfflineProgressOutboxEntity.ACTION_PROGRESS
        }
        heartbeatJob = ctx.scope.launch {
            while (isActive &&
                ctx.isPlexModuleEnabled() &&
                ctx.plexSessionGen.get() == sessionGen
            ) {
                delay(ctx.timelineHeartbeatIntervalMs)
                if (!isActive || !ctx.isPlexModuleEnabled() || ctx.plexSessionGen.get() != sessionGen) break
                // P1-21: Read player state callbacks on mainImmediate, then run Keystore/Room/network strictly on ioDispatcher.
                val (posMs, durMs, paused) = withContext(ctx.mainImmediate) {
                    Triple(
                        positionMsProvider().coerceAtLeast(0L),
                        durationMsProvider().takeIf { it > 0L } ?: durationFallback,
                        pausedProvider(),
                    )
                }
                val stateStr = if (paused) "paused" else "playing"
                withContext(ctx.ioDispatcher) {
                    if (!isActive || !ctx.isPlexModuleEnabled() || ctx.plexSessionGen.get() != sessionGen) return@withContext
                    reportTimelineOrQueueInternal(
                        item = item,
                        sessionIdentifier = sessionIdentifier,
                        state = stateStr,
                        positionMs = posMs,
                        durationMs = durMs,
                        forceOffline = false,
                        owner = owner,
                        actionType = actionType,
                    )
                }
            }
        }
    }

    fun stopTimelineHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    fun reportTimelineTransition(
        item: PlexMediaItem,
        sessionIdentifier: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        forceOffline: Boolean = false,
        owner: PlexSessionOwner?,
        explicitRestart: Boolean = false,
    ) {
        if (!ctx.isPlexModuleEnabled() || ctx.closingRetiredPlayback) return
        val sessionGen = ctx.plexSessionGen.get()
        val actionType = if (explicitRestart) {
            PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART
        } else {
            PlexOfflineProgressOutboxEntity.ACTION_PROGRESS
        }
        ctx.scope.launch(ctx.ioDispatcher) {
            if (ctx.plexSessionGen.get() != sessionGen || !ctx.isPlexModuleEnabled()) return@launch
            reportTimelineOrQueueInternal(
                item = item,
                sessionIdentifier = sessionIdentifier,
                state = state,
                positionMs = positionMs,
                durationMs = durationMs,
                forceOffline = forceOffline,
                owner = owner,
                actionType = actionType,
            )
        }
    }

    private fun <T> LinkedHashSet<T>.addBounded(value: T, max: Int) {
        if (value !in this && size >= max) remove(first())
        add(value)
    }

    /** Blank when the session's own user has no usable token; the report must then be queued, never sent as someone else. */
    private fun reportToken(cfg: PlexConfig, owner: PlexSessionOwner?): String {
        if (owner == null) return cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
        val currentServerId = ctx.serverMachineId(cfg)
        if (owner.serverMachineId.isNotBlank() && currentServerId.isNotBlank() && owner.serverMachineId != currentServerId) return ""
        if (owner.homeUserUuid.isNotBlank()) return cfg.effectiveTokenForUser(owner.homeUserUuid, strict = true)
        if (!cfg.hasTrackedHomeUsers) return cfg.effectiveTokenForUser(strict = false)
        // The session predates Home user tracking, so it belongs to the account owner.
        val accountOwner = cfg.ownerUserUuid.trim()
        return if (accountOwner.isEmpty()) "" else cfg.effectiveTokenForUser(accountOwner, strict = true)
    }

    private suspend fun reportTimelineOrQueueInternal(
        item: PlexMediaItem,
        sessionIdentifier: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        forceOffline: Boolean,
        owner: PlexSessionOwner?,
        actionType: String = PlexOfflineProgressOutboxEntity.ACTION_PROGRESS,
    ) {
        val safeDur = durationMs.coerceAtLeast(0L)
        val safePos = if (safeDur > 0L) positionMs.coerceIn(0L, safeDur) else positionMs.coerceAtLeast(0L)
        val normalizedState = state.trim().lowercase()
        val thresholdPercent = ctx.ui.value.watchedThresholdPercent.coerceIn(75, 98)
        val scrobbleKey = sessionIdentifier to item.ratingKey
        val reachedThreshold = safeDur > 0L && (safePos * 100.0 >= safeDur.toDouble() * thresholdPercent)

        // P1-21: Always guarantee ioDispatcher for Keystore secretStore reads, Room outbox writes, and network calls.
        val terminatedToastMessage: String? = withContext(ctx.ioDispatcher) {
            val cfg = runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            if (!cfg.isConfigured) return@withContext null
            val ep = ctx.activeEndpoint?.takeIf { ctx.isUsableRoute(cfg, it.baseUrl) }
            val plexClient = ctx.getOrCreateClient()
            var termMessage: String? = null

            ctx.plexReportMutex.withLock {
                // Checked after the config read: a session is retired before the next account is saved.
                if (ctx.isSessionRetired(sessionIdentifier)) return@withLock
                // M88: Reject any timeline state (playing, paused, or stopped) for an already-stopped session
                // so stale transitions after end-of-stream or backgrounding never leave ghost Plex sessions.
                if (sessionIdentifier.isNotBlank()) {
                    if (sessionIdentifier in stoppedSessions) return@withLock
                    if (normalizedState == "stopped") {
                        stoppedSessions.addBounded(sessionIdentifier, PlexControllerContext.MAX_STOPPED_SESSIONS)
                    }
                }
                val transcodeToStopOnStopped = if (normalizedState == "stopped") {
                    ctx.takeActiveTranscodeSession(sessionIdentifier.takeIf { it.isNotBlank() })
                } else {
                    null
                }
                suspend fun stopTranscode() {
                    if (transcodeToStopOnStopped != null) ctx.stopTranscodeSessionBestEffort(plexClient, transcodeToStopOnStopped)
                }
                suspend fun queue(markedWatched: Boolean = reachedThreshold) =
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = safeDur,
                        markedWatched = markedWatched,
                        owner = owner,
                        sessionIdentifier = sessionIdentifier,
                        actionType = actionType,
                        itemSnapshot = item,
                    )
                val token = if (forceOffline || ep == null) "" else reportToken(cfg, owner)
                if (ep == null || token.isBlank()) {
                    stopTranscode()
                    queue()
                    return@withLock
                }
                // Sent once: a failed report is queued, and other reports wait behind this lock.
                val timelineResult = runSuspendCatching {
                    plexClient.reportTimeline(
                        baseUrl = ep.baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        sessionIdentifier = sessionIdentifier,
                        ratingKey = item.ratingKey,
                        state = normalizedState,
                        timeMs = safePos,
                        durationMs = safeDur,
                        platform = ctx.plexPlatformName(),
                        platformVersion = ctx.plexPlatformVersion(),
                        device = ctx.plexDevice(),
                        deviceName = ctx.plexDeviceName(),
                        playbackId = ctx.lookupPlaybackId(sessionIdentifier),
                    )
                }
                timelineResult.exceptionOrNull()?.let { err ->
                    if (PlexEndpointRouter.isTransportFailure(err)) {
                        ctx.scope.launch { if (router.recoverRoute(ep, err) != null) scheduleDebouncedOutboxFlush() }
                    }
                    stopTranscode()
                    queue()
                    return@withLock
                }
                val timelineResp = timelineResult.getOrThrow()
                recordConfirmedTimeline(sessionIdentifier, safePos, ctx.clock())
                if (timelineResp.isTerminated) {
                    if (sessionIdentifier.isNotBlank()) {
                        stoppedSessions.addBounded(sessionIdentifier, PlexControllerContext.MAX_STOPPED_SESSIONS)
                    }
                    val termTranscode = transcodeToStopOnStopped
                        ?: ctx.takeActiveTranscodeSession(sessionIdentifier.takeIf { it.isNotBlank() })
                    if (termTranscode != null) {
                        withContext(NonCancellable) {
                            ctx.stopTranscodeSessionBestEffort(plexClient, termTranscode)
                        }
                    }
                    ctx.homeRevision.incrementAndGet()
                    termMessage = timelineResp.terminationText.ifBlank {
                        "Playback stopped by Plex server (code ${timelineResp.terminationCode ?: 0})"
                    }
                    return@withLock
                }
                stopTranscode()
                var triggerEpisodeSmartSync = false
                if (reachedThreshold && scrobbleKey !in scrobbledSessions) {
                    val scrobbleOk = runSuspendCatching {
                        plexClient.scrobble(
                            baseUrl = ep.baseUrl,
                            token = token,
                            clientIdentifier = cfg.clientIdentifier,
                            ratingKey = item.ratingKey,
                        )
                    }.isSuccess
                    if (scrobbleOk) {
                        scrobbledSessions.addBounded(scrobbleKey, MAX_SCROBBLED_KEYS)
                        ctx.homeRevision.incrementAndGet()
                        if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                            triggerEpisodeSmartSync = true
                        }
                    } else {
                        queue(markedWatched = true)
                    }
                }
                if (normalizedState == "stopped") {
                    ctx.homeRevision.incrementAndGet()
                }
                if (triggerEpisodeSmartSync) {
                    ctx.onSmartDownloadSyncRequested?.invoke(cfg, ep.baseUrl, ep.tier)
                }
            }
            termMessage
        }

        if (terminatedToastMessage != null) {
            withContext(NonCancellable + ctx.mainImmediate) {
                val local = ctx.playback.activeTarget as? ActivePlaybackTarget.PlexItemTarget
                val cast = ctx.host.activeCastTarget as? ActivePlaybackTarget.PlexItemTarget
                if (local?.plan?.sessionIdentifier != sessionIdentifier && cast?.plan?.sessionIdentifier != sessionIdentifier) {
                    return@withContext
                }
                ctx.showToast(terminatedToastMessage)
                if (cast?.plan?.sessionIdentifier == sessionIdentifier) {
                    ctx.host.disconnectCast()
                }
                if (local?.plan?.sessionIdentifier == sessionIdentifier) {
                    ctx.playback.closeSinglePlayer()
                }
                stopTimelineHeartbeat()
            }
        }
    }

    suspend fun queueOfflineProgress(
        ratingKey: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        expectedProfileId: String? = null,
        serverMachineIdOverride: String? = null,
        userUuidOverride: String? = null,
        actionType: String? = null,
        baselineKnown: Boolean? = null,
        baselineWatched: Boolean = false,
        baselinePositionMs: Long = 0L,
        baselineLastPlayedMs: Long = 0L,
        lastConfirmedPositionMs: Long? = null,
        lastConfirmedEpochMs: Long? = null,
    ) {
        withContext(ctx.ioDispatcher) {
            val cfg = runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            ctx.plexReportMutex.withLock {
                queueOfflineProgressLocked(
                    cfg = cfg,
                    ratingKey = ratingKey,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    markedWatched = markedWatched,
                    expectedProfileId = expectedProfileId,
                    serverMachineIdOverride = serverMachineIdOverride,
                    userUuidOverride = userUuidOverride,
                    actionType = actionType,
                    baselineKnown = baselineKnown,
                    baselineWatched = baselineWatched,
                    baselinePositionMs = baselinePositionMs,
                    baselineLastPlayedMs = baselineLastPlayedMs,
                    lastConfirmedPositionMs = lastConfirmedPositionMs,
                    lastConfirmedEpochMs = lastConfirmedEpochMs,
                )
            }
        }
    }

    private suspend fun queueOfflineProgressLocked(
        cfg: PlexConfig,
        ratingKey: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        owner: PlexSessionOwner?,
        sessionIdentifier: String? = null,
        shutdown: Boolean = false,
        actionType: String? = null,
        itemSnapshot: PlexMediaItem? = null,
    ) = queueOfflineProgressLocked(
        cfg = cfg,
        ratingKey = ratingKey,
        positionMs = positionMs,
        durationMs = durationMs,
        markedWatched = markedWatched,
        expectedProfileId = owner?.profileId,
        serverMachineIdOverride = owner?.serverMachineId,
        userUuidOverride = owner?.homeUserUuid,
        sessionIdentifier = sessionIdentifier,
        shutdown = shutdown,
        actionType = actionType,
        itemSnapshot = itemSnapshot,
    )

    private suspend fun queueOfflineProgressLocked(
        cfg: PlexConfig,
        ratingKey: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        expectedProfileId: String?,
        serverMachineIdOverride: String?,
        userUuidOverride: String?,
        sessionIdentifier: String? = null,
        shutdown: Boolean = false,
        actionType: String? = null,
        baselineKnown: Boolean? = null,
        baselineWatched: Boolean = false,
        baselinePositionMs: Long = 0L,
        baselineLastPlayedMs: Long = 0L,
        lastConfirmedPositionMs: Long? = null,
        lastConfirmedEpochMs: Long? = null,
        itemSnapshot: PlexMediaItem? = null,
    ) = outboxWriteMutex.withLock {
        if (!sessionIdentifier.isNullOrBlank() && sessionIdentifier == checkpointedSession) return@withLock
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return@withLock
        val profileId = expectedProfileId?.trim()?.takeIf { it.isNotEmpty() } ?: ctx.ui.value.activeProfile.id
        val userUuid = userUuidOverride?.trim() ?: cfg.activeHomeUserUuid.trim()
        val machineId = serverMachineIdOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: ctx.serverMachineId(cfg)
        val wallNowMs = ctx.clock()
        val revisionMs = when {
            lastOutboxWallClockMs == Long.MIN_VALUE -> {
                lastOutboxWallClockMs = wallNowMs
                lastOutboxRevisionMs = wallNowMs
                wallNowMs
            }
            wallNowMs == lastOutboxWallClockMs -> {
                val bumped = lastOutboxRevisionMs + 1L
                lastOutboxRevisionMs = bumped
                bumped
            }
            wallNowMs > lastOutboxWallClockMs -> {
                val nextRev = maxOf(wallNowMs, lastOutboxRevisionMs + 1L)
                lastOutboxWallClockMs = wallNowMs
                lastOutboxRevisionMs = nextRev
                nextRev
            }
            else -> {
                lastOutboxWallClockMs = wallNowMs
                ++lastOutboxRevisionMs
            }
        }
        val dao = ctx.db.plexOfflineProgressOutboxDao()
        val existingPending = runSuspendCatching {
            dao.getByKey(profileId, userUuid, machineId, cleanKey)
        }.getOrNull()?.takeIf { it.syncedAtEpochMs == null }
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
            else -> resolveRemoteBaseline(cleanKey, itemSnapshot)
        }
        val resolvedActionType = when {
            !actionType.isNullOrBlank() -> actionType.trim()
            existingPending?.actionType == PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART && !markedWatched ->
                PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART
            else -> PlexOfflineProgressOutboxEntity.ACTION_PROGRESS
        }
        val confirmedFromSession = sessionIdentifier?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { lastConfirmedTimelineBySession[it] }
        val safePosMs = positionMs.coerceAtLeast(0L)
        val effConfirmedPosMs = (lastConfirmedPositionMs
            ?: confirmedFromSession?.first
            ?: existingPending?.lastConfirmedPositionMs?.takeIf { it > 0L }
            ?: safePosMs).coerceAtLeast(0L)
        val effConfirmedEpochMs = (lastConfirmedEpochMs
            ?: confirmedFromSession?.second
            ?: existingPending?.lastConfirmedEpochMs?.takeIf { it > 0L }
            ?: wallNowMs).coerceAtLeast(0L)
        dao.queueNewProgress(
            PlexOfflineProgressOutboxEntity(
                profileId = profileId,
                plexUserUuid = userUuid,
                serverMachineId = machineId,
                ratingKey = cleanKey,
                positionMs = safePosMs,
                durationMs = durationMs.coerceAtLeast(0L),
                markedWatched = markedWatched,
                updatedAtEpochMs = revisionMs,
                syncedAtEpochMs = null,
                retryCount = 0,
                lastError = "",
                actionType = resolvedActionType,
                baselineKnown = resolvedBaseline != null,
                baselineWatched = resolvedBaseline?.watched ?: false,
                baselinePositionMs = resolvedBaseline?.positionMs ?: 0L,
                baselineLastPlayedMs = resolvedBaseline?.lastPlayedMs ?: 0L,
                lastConfirmedPositionMs = effConfirmedPosMs,
                lastConfirmedEpochMs = effConfirmedEpochMs,
            ),
        )
        if (shutdown) checkpointedSession = sessionIdentifier else scheduleDebouncedOutboxFlush()
    }

    internal data class ScopedOutboxScope(
        val profileId: String,
        val serverMachineIds: List<String>,
        val authorizedUsersByServer: Map<String, Set<String>>,
    ) {
        fun authorizes(entry: PlexOfflineProgressOutboxEntity): Boolean {
            if (profileId.isEmpty() || entry.profileId.trim() != profileId) return false
            val serverKey = entry.serverMachineId.trim()
            if (serverKey.isEmpty() || serverKey !in serverMachineIds) return false
            val allowedUsers = authorizedUsersByServer[serverKey] ?: return false
            if (allowedUsers.isEmpty()) return false
            val entryUser = entry.plexUserUuid.trim()
            return allowedUsers.any { it.equals(entryUser, ignoreCase = true) }
        }
    }

    private fun currentScopedOutboxScope(
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): ScopedOutboxScope {
        val state = ctx.ui.value
        if (state.isProfileSelectionRequired) {
            return ScopedOutboxScope("", emptyList(), emptyMap())
        }
        val storedPlex = runCatching { ctx.secretStore.getPlexConfig() }.getOrNull()
        val plexCfg = storedPlex?.takeIf { it.isConfigured }
        val plexLocked = if (plexCfg != null) ctx.isPlexSessionLocked(plexCfg, state) else state.plex.homeSessionLocked
        val fallbackPlexServerId = if (plexCfg != null && state.plex.isConfigured) {
            state.plex.serverMachineId.trim().ifBlank { ctx.activeEndpoint?.machineIdentifier?.trim().orEmpty() }
        } else {
            ""
        }
        val fallbackPlexUser = if (plexCfg != null && state.plex.isConfigured) state.plex.activeHomeUserUuid.trim() else ""
        val jfUi = state.jellyfin
        val useJfUiFallback = allowJellyfinUiFallback && jfUi.isConfigured
        return buildScopedOutboxScope(
            profileId = state.activeProfile.id,
            plexConfig = plexCfg,
            jellyfinConfig = jellyfinConfig,
            plexEnabled = state.enabledModules.plex,
            jellyfinEnabled = state.enabledModules.jellyfin,
            plexLocked = plexLocked,
            fallbackPlexServerId = fallbackPlexServerId,
            fallbackPlexUserUuid = fallbackPlexUser,
            fallbackJellyfinServerUrl = if (useJfUiFallback) jfUi.serverUrl else "",
            fallbackJellyfinServerId = if (useJfUiFallback) jfUi.serverId else "",
            fallbackJellyfinUserId = if (useJfUiFallback) jfUi.userId else "",
        )
    }

    private fun dispatchFlushForEntry(entry: PlexOfflineProgressOutboxEntity) {
        if (isJellyfinOutboxEntry(entry)) {
            val jfFlush = onFlushJellyfinOutbox
            if (jfFlush != null) {
                ctx.scope.launch {
                    runSuspendCatching { jfFlush() }
                }
            }
        } else {
            scheduleDebouncedOutboxFlush()
        }
    }

    /** S04: Computes and publishes profile- and account-scoped outbox status across Plex and Jellyfin. */
    suspend fun refreshOutboxSyncStatus(
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): OutboxSyncStatus {
        val startProfileId = ctx.ui.value.activeProfile.id
        val status = withContext(ctx.ioDispatcher) {
            val scope = currentScopedOutboxScope(jellyfinConfig, allowJellyfinUiFallback)
            queryScopedOutboxStatus(ctx.db, scope)
        }
        withContext(ctx.mainImmediate) {
            ctx.ui.update { cur ->
                if (cur.activeProfile.id != startProfileId || cur.outboxSyncStatus == status) {
                    cur
                } else {
                    cur.copy(outboxSyncStatus = status)
                }
            }
        }
        return status
    }

    suspend fun getOutboxConflicts(
        serverMachineId: String? = null,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): List<PlexOfflineProgressOutboxEntity> =
        getOutboxActionable(serverMachineId, jellyfinConfig, allowJellyfinUiFallback)
            .filter { it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT }

    suspend fun getOutboxBlocked(
        serverMachineId: String? = null,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): List<PlexOfflineProgressOutboxEntity> =
        getOutboxActionable(serverMachineId, jellyfinConfig, allowJellyfinUiFallback)
            .filter { it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED }

    suspend fun getOutboxActionable(
        serverMachineId: String? = null,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): List<PlexOfflineProgressOutboxEntity> =
        withContext(ctx.ioDispatcher) {
            val scope = currentScopedOutboxScope(jellyfinConfig, allowJellyfinUiFallback)
            if (scope.serverMachineIds.isEmpty()) return@withContext emptyList()
            val cleanFilter = serverMachineId?.trim()?.takeIf { it.isNotEmpty() }
            val targetServers = if (cleanFilter == null) {
                scope.serverMachineIds
            } else {
                scope.serverMachineIds.filter { it == cleanFilter }
            }
            if (targetServers.isEmpty()) return@withContext emptyList()
            PlexOfflineOutboxSyncer.getActionableForProfileAndServers(
                db = ctx.db,
                profileId = scope.profileId,
                serverMachineIds = targetServers,
                allowedUsersByServer = scope.authorizedUsersByServer,
            )
        }

    suspend fun resolveOutboxConflictUseLocal(
        entry: PlexOfflineProgressOutboxEntity,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): Boolean = withContext(ctx.ioDispatcher) {
        val scope = currentScopedOutboxScope(jellyfinConfig, allowJellyfinUiFallback)
        if (!scope.authorizes(entry)) return@withContext false
        val resolved = PlexOfflineOutboxSyncer.resolveConflictUseLocal(ctx.db, entry, ctx.clock())
        if (resolved) dispatchFlushForEntry(entry)
        resolved
    }

    suspend fun resolveOutboxConflictUseServer(
        entry: PlexOfflineProgressOutboxEntity,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): Boolean = withContext(ctx.ioDispatcher) {
        val scope = currentScopedOutboxScope(jellyfinConfig, allowJellyfinUiFallback)
        if (!scope.authorizes(entry)) return@withContext false
        PlexOfflineOutboxSyncer.resolveConflictUseServer(ctx.db, entry, ctx.clock())
    }

    suspend fun retryBlockedOutboxEntry(
        entry: PlexOfflineProgressOutboxEntity,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): Boolean = withContext(ctx.ioDispatcher) {
        val scope = currentScopedOutboxScope(jellyfinConfig, allowJellyfinUiFallback)
        if (!scope.authorizes(entry)) return@withContext false
        val retried = PlexOfflineOutboxSyncer.retryBlocked(ctx.db, entry, ctx.clock())
        if (retried) dispatchFlushForEntry(entry)
        retried
    }

    private fun scheduleDebouncedOutboxFlush() {
        val st = ctx.ui.value
        if (ctx.activeEndpoint == null || !st.enabledModules.plex || st.plex.homeSessionLocked) return
        debouncedOutboxFlushJob?.cancel()
        debouncedOutboxFlushJob = ctx.scope.launch {
            delay(OUTBOX_FLUSH_DEBOUNCE_MS)
            runSuspendCatching { flushOfflineProgressOutbox() }
        }
    }

    fun cancelDebouncedOutboxFlush() {
        debouncedOutboxFlushJob?.cancel()
        debouncedOutboxFlushJob = null
    }

    suspend fun flushOfflineProgressOutbox(): Int {
        if (!ctx.ui.value.enabledModules.plex || ctx.ui.value.plex.homeSessionLocked) return 0
        val cfg = withContext(ctx.ioDispatcher) {
            runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        val state = ctx.ui.value
        if (!cfg.isConfigured || !ctx.isPlexModuleEnabled(state) || ctx.isPlexSessionLocked(cfg, state)) return 0
        val ep = ctx.activeEndpoint ?: router.raceEndpoints(forceRefresh = false) ?: return 0
        if (!ctx.isUsableRoute(cfg, ep.baseUrl) || ctx.isPlexSessionLocked(cfg, ctx.ui.value)) return 0
        val configuredServerId = cfg.serverMachineId.trim()
        val endpointServerId = ep.machineIdentifier.trim()
        if (configuredServerId.isNotEmpty() && endpointServerId.isNotEmpty() && configuredServerId != endpointServerId) {
            return 0
        }
        val expectedServerId = configuredServerId.ifBlank { endpointServerId }
        val plexClient = ctx.getOrCreateClient()
        val flushedCount = withContext(ctx.ioDispatcher) {
            ctx.plexReportMutex.withLock {
                PlexOfflineOutboxSyncer.flushPending(
                    db = ctx.db,
                    plexClient = plexClient,
                    config = cfg,
                    baseUrl = ep.baseUrl,
                    // P2-13: pass plexDeviceName() rather than plexPlatformName() for deviceName.
                    deviceName = ctx.plexDeviceName(),
                    nowEpochMs = ctx.clock,
                    shouldContinue = {
                        val cur = ctx.ui.value
                        cur.enabledModules.plex && !ctx.isPlexSessionLocked(cfg, cur)
                    },
                    expectedServerMachineId = expectedServerId,
                )
            }
        }
        if (flushedCount > 0) {
            ctx.homeRevision.incrementAndGet()
            ctx.onOutboxFlushed?.invoke()
            ctx.onSmartDownloadSyncRequested?.invoke(cfg, ep.baseUrl, ep.tier)
        }
        return flushedCount
    }

    private fun stopDuration(plan: PlexPlaybackPlan, item: PlexMediaItem): Long = when {
        plan.partSpan != null -> plan.partSpan?.totalMs ?: 0L
        !plan.isOffline && (item.primaryMedia?.parts?.size ?: 0) > 1 -> 0L
        else -> item.durationMs.takeIf { it > 0L } ?: item.primaryPart?.durationMs ?: 0L
    }

    // A stop without a Home user would be flushed as whichever account is configured later.
    // Recheck at the write boundary, since the account can change during the network call.
    private suspend fun canQueueStop(cfg: PlexConfig, plan: PlexPlaybackPlan): Boolean {
        if (!cfg.isConfigured) return false
        if (!plan.owner?.homeUserUuid.isNullOrBlank()) return true
        val stored = runSuspendCatching { ctx.secretStore.getPlexConfig() }.getOrNull() ?: return false
        return !stored.isConfigured || isSamePlexIdentity(stored, cfg)
    }

    suspend fun reportStoppedSafely(
        plexClient: PlexClient,
        cfg: PlexConfig,
        item: PlexMediaItem,
        plan: PlexPlaybackPlan,
        positionMs: Long,
        fallbackBaseUrl: String = "",
    ) {
        val dur = stopDuration(plan, item)
        val safePos = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        val thresholdPercent = ctx.ui.value.watchedThresholdPercent.coerceIn(75, 98)
        val scrobbleKey = plan.sessionIdentifier to item.ratingKey
        val reachedThreshold = dur > 0L && (safePos * 100.0 >= dur.toDouble() * thresholdPercent)
        // Keep a session's token paired with its original server, including while disconnecting.
        val capturedBase = plan.apiBaseUrl.takeIf { it.isNotBlank() && plan.token.isNotBlank() }
        val resolvedBaseUrl = capturedBase ?: fallbackBaseUrl.takeIf { ctx.isUsableRoute(cfg, it) }
        ctx.plexReportMutex.withLock {
            if (plan.sessionIdentifier.isNotBlank()) {
                if (plan.sessionIdentifier in stoppedSessions) return@withLock
                stoppedSessions.addBounded(plan.sessionIdentifier, PlexControllerContext.MAX_STOPPED_SESSIONS)
            }
            val stored = runSuspendCatching { ctx.secretStore.getPlexConfig() }.getOrNull()
            val stillCurrent = stored != null && isSamePlexIdentity(stored, cfg)
            suspend fun queue(markedWatched: Boolean = reachedThreshold) {
                if (canQueueStop(cfg, plan)) {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = dur,
                        markedWatched = markedWatched,
                        owner = plan.owner,
                        sessionIdentifier = plan.sessionIdentifier,
                        itemSnapshot = item,
                    )
                }
            }
            val baseUrl = resolvedBaseUrl
            val token = if (capturedBase != null) plan.token else reportToken(cfg, plan.owner)
            if (baseUrl == null || token.isBlank()) {
                queue()
                return@withLock
            }
            val transcodeSession = if (plan.isDirectStream || plan.isTranscode) {
                ctx.takeActiveTranscodeSession(plan.sessionIdentifier.takeIf { it.isNotBlank() })
                    ?: PlexControllerContext.ActiveTranscodeSession(
                        sessionIdentifier = plan.sessionIdentifier,
                        baseUrl = baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        playbackId = plan.playbackId,
                    )
            } else {
                null
            }
            val timelineResult = runSuspendCatching {
                plexClient.reportTimeline(
                    baseUrl = baseUrl,
                    token = token,
                    clientIdentifier = cfg.clientIdentifier,
                    sessionIdentifier = plan.sessionIdentifier,
                    ratingKey = item.ratingKey,
                    state = "stopped",
                    timeMs = safePos,
                    durationMs = dur,
                    platform = ctx.plexPlatformName(),
                    platformVersion = ctx.plexPlatformVersion(),
                    device = ctx.plexDevice(),
                    deviceName = ctx.plexDeviceName(),
                    playbackId = plan.playbackId.ifBlank { ctx.lookupPlaybackId(plan.sessionIdentifier).orEmpty() }.takeIf { it.isNotBlank() },
                )
            }
            if (timelineResult.isFailure) {
                if (transcodeSession != null) {
                    ctx.stopTranscodeSessionBestEffort(plexClient, transcodeSession)
                }
                queue()
                return@withLock
            }
            if (transcodeSession != null) {
                ctx.stopTranscodeSessionBestEffort(plexClient, transcodeSession)
            }
            if (reachedThreshold && scrobbleKey !in scrobbledSessions) {
                val scrobbleResult = runSuspendCatching {
                    plexClient.scrobble(
                        baseUrl = baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        ratingKey = item.ratingKey,
                    )
                }
                if (scrobbleResult.isSuccess) {
                    scrobbledSessions.addBounded(scrobbleKey, MAX_SCROBBLED_KEYS)
                    if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                        if (stillCurrent && ctx.isUsableRoute(cfg, baseUrl, forDownload = true)) ctx.onSmartDownloadSyncRequested?.invoke(cfg, baseUrl, plan.routeTier)
                    }
                } else {
                    queue(markedWatched = true)
                }
            }
        }
    }

    fun prepareShutdownStopSnapshot(
        isCasting: Boolean,
        activeTarget: ActivePlaybackTarget?,
        slot0PositionMs: Long?,
        cancelOtherJobs: () -> Unit,
    ): PendingShutdownStopSnapshot? {
        val activePlexTarget = (activeTarget as? ActivePlaybackTarget.PlexItemTarget)
            ?.takeIf { !isCasting }
        val activePosMs = slot0PositionMs?.takeIf { it >= 0L }?.let { activePlexTarget?.plan?.partSpan?.titleTime(it) ?: it }
            ?: ctx.plexBackgroundResumePosMs.takeIf { it > 0L }
            ?: 0L
        val existingClient = ctx.plexClientInstance
        val prevEndpoint = ctx.activeEndpoint
        val prevTranscode = ctx.takeActiveTranscodeSession(null)
        ctx.plexClientInstance = null
        ctx.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        ctx.nextPlexSession()
        ctx.plexAuthAttemptGen.incrementAndGet()
        cancelOtherJobs()
        stopTimelineHeartbeat()
        val hasStopWork = existingClient != null && (
            (activePlexTarget != null && (prevEndpoint != null || activePlexTarget.plan.apiBaseUrl.isNotBlank())) ||
                prevTranscode != null
            )
        if (!hasStopWork) {
            existingClient?.clearCache()
            return null
        }
        return PendingShutdownStopSnapshot(
            client = existingClient!!,
            activeTarget = activePlexTarget,
            positionMs = activePosMs,
            fallbackBaseUrl = prevEndpoint?.baseUrl.orEmpty(),
            transcodeSession = prevTranscode,
        )
    }

    suspend fun executeShutdownStopSnapshot(snapshot: PendingShutdownStopSnapshot) {
        withContext(NonCancellable + ctx.ioDispatcher) {
            val cfg = runSuspendCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            val target = snapshot.activeTarget
            var needsCheckpoint = cfg.isConfigured && target != null
            withTimeoutOrNull(SHUTDOWN_STOP_TIMEOUT_MS) {
                if (cfg.isConfigured && snapshot.activeTarget != null) {
                    reportStoppedSafely(
                        plexClient = snapshot.client,
                        cfg = cfg,
                        item = snapshot.activeTarget.item,
                        plan = snapshot.activeTarget.plan,
                        positionMs = snapshot.positionMs,
                        fallbackBaseUrl = snapshot.fallbackBaseUrl,
                    )
                    needsCheckpoint = false
                }
                if (snapshot.transcodeSession != null) {
                    ctx.stopTranscodeSessionBestEffort(snapshot.client, snapshot.transcodeSession)
                }
            }
            if (needsCheckpoint && target != null && canQueueStop(cfg, target.plan)) {
                // The deadline may expire in the HTTP call or while waiting for the
                // reporting mutex. Do not let either discard the final seek position.
                val dur = stopDuration(target.plan, target.item)
                val pos = if (dur > 0L) snapshot.positionMs.coerceIn(0L, dur) else snapshot.positionMs.coerceAtLeast(0L)
                val threshold = ctx.ui.value.watchedThresholdPercent.coerceIn(75, 98)
                runSuspendCatching {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = target.item.ratingKey,
                        positionMs = pos,
                        durationMs = dur,
                        markedWatched = dur > 0L && pos * 100.0 >= dur * threshold.toDouble(),
                        owner = target.plan.owner,
                        sessionIdentifier = target.plan.sessionIdentifier,
                        shutdown = true,
                        itemSnapshot = target.item,
                    )
                }
            }
            runCatching { snapshot.client.clearCache() }
        }
    }

    companion object {
        private const val SHUTDOWN_STOP_TIMEOUT_MS = 2_500L
        private const val OUTBOX_FLUSH_DEBOUNCE_MS = 5_000L
        private const val MAX_SCROBBLED_KEYS = 64

        internal fun isJellyfinOutboxEntry(entry: PlexOfflineProgressOutboxEntity): Boolean =
            entry.serverMachineId.trim().startsWith("jellyfin:", ignoreCase = true)

        private fun resolveAuthorizedPlexUsers(
            plexConfig: PlexConfig?,
            fallbackActiveHomeUserUuid: String,
        ): Set<String> {
            // C-M8: Fail closed when secretStore failed or has no configured Plex account.
            if (plexConfig == null || !plexConfig.isConfigured) return emptySet()
            if (plexConfig.homeSessionLocked) return emptySet()
            val activeUser = plexConfig.activeHomeUserUuid.trim()
                .ifBlank { fallbackActiveHomeUserUuid.trim() }
            if (activeUser.isNotEmpty()) return setOf(activeUser)
            if (!plexConfig.hasTrackedHomeUsers) return setOf("")
            return plexConfig.ownerUserUuid.trim()
                .takeIf { it.isNotEmpty() }
                ?.let { setOf(it) }
                ?: emptySet()
        }

        internal fun buildScopedOutboxScope(
            profileId: String,
            plexConfig: PlexConfig?,
            jellyfinConfig: JellyfinConfig?,
            plexEnabled: Boolean = true,
            jellyfinEnabled: Boolean = true,
            plexLocked: Boolean = plexConfig?.homeSessionLocked == true,
            fallbackPlexServerId: String = "",
            fallbackPlexUserUuid: String = "",
            fallbackJellyfinServerUrl: String = "",
            fallbackJellyfinServerId: String = "",
            fallbackJellyfinUserId: String = "",
        ): ScopedOutboxScope {
            val cleanProfile = profileId.trim()
            if (cleanProfile.isEmpty()) {
                return ScopedOutboxScope("", emptyList(), emptyMap())
            }
            val servers = LinkedHashSet<String>()
            val usersByServer = LinkedHashMap<String, Set<String>>()

            val plexConfigured = plexConfig?.isConfigured == true || fallbackPlexServerId.trim().isNotEmpty()
            if (plexEnabled && plexConfigured && !plexLocked) {
                val plexServerId = plexConfig?.serverMachineId?.trim().orEmpty()
                    .ifBlank { fallbackPlexServerId.trim() }
                if (plexServerId.isNotEmpty()) {
                    val allowedUsers = resolveAuthorizedPlexUsers(plexConfig, fallbackPlexUserUuid)
                    if (allowedUsers.isNotEmpty()) {
                        servers.add(plexServerId)
                        usersByServer[plexServerId] = allowedUsers
                    }
                }
            }

            val jfConfigured = jellyfinConfig?.isConfigured == true ||
                (fallbackJellyfinServerUrl.trim().isNotEmpty() && fallbackJellyfinUserId.trim().isNotEmpty())
            if (jellyfinEnabled && jfConfigured) {
                val jfUrl = jellyfinConfig?.serverUrl?.trim().orEmpty()
                    .ifBlank { fallbackJellyfinServerUrl.trim() }
                val jfServerId = jellyfinConfig?.serverId?.trim().orEmpty()
                    .ifBlank { fallbackJellyfinServerId.trim() }
                val jfUserId = jellyfinConfig?.userId?.trim().orEmpty()
                    .ifBlank { fallbackJellyfinUserId.trim() }
                val jfScopeId = PlexOfflineOutboxSyncer.jellyfinServerId(jfUrl, jfServerId)
                if (jfScopeId.isNotEmpty() && jfUserId.isNotEmpty()) {
                    servers.add(jfScopeId)
                    usersByServer[jfScopeId] = setOf(jfUserId)
                }
            }

            return ScopedOutboxScope(
                profileId = cleanProfile,
                serverMachineIds = servers.toList(),
                authorizedUsersByServer = usersByServer,
            )
        }

        private suspend fun queryScopedOutboxStatus(
            db: DialbirdDatabase,
            scope: ScopedOutboxScope,
        ): OutboxSyncStatus {
            if (scope.serverMachineIds.isEmpty()) return OutboxSyncStatus()
            val actionable = PlexOfflineOutboxSyncer.getActionableForProfileAndServers(
                db = db,
                profileId = scope.profileId,
                serverMachineIds = scope.serverMachineIds,
                allowedUsersByServer = scope.authorizedUsersByServer,
            )
            val pendingCount = actionable.count {
                it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_PENDING ||
                    it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_TIMELINE_SENT
            }
            val conflicts = actionable.filter { it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT }
            val blocked = actionable.filter { it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED }
            return OutboxSyncStatus(
                pendingCount = pendingCount,
                conflictCount = conflicts.size,
                blockedCount = blocked.size,
                conflicts = conflicts,
                blocked = blocked,
            )
        }

        /**
         * S04: Computes profile- and account-scoped [OutboxSyncStatus] across BOTH configured Plex
         * and Jellyfin providers using [PlexOfflineOutboxSyncer.getActionableForProfileAndServers].
         * Guarantees zero cross-profile, cross-server, or cross-user leakage.
         */
        suspend fun computeScopedOutboxStatus(
            db: DialbirdDatabase,
            profileId: String,
            plexConfig: PlexConfig?,
            jellyfinConfig: JellyfinConfig?,
            plexEnabled: Boolean = true,
            jellyfinEnabled: Boolean = true,
            plexLocked: Boolean = plexConfig?.homeSessionLocked == true,
        ): OutboxSyncStatus {
            val scope = buildScopedOutboxScope(
                profileId = profileId,
                plexConfig = plexConfig,
                jellyfinConfig = jellyfinConfig,
                plexEnabled = plexEnabled,
                jellyfinEnabled = jellyfinEnabled,
                plexLocked = plexLocked,
            )
            return queryScopedOutboxStatus(db, scope)
        }
    }
}
