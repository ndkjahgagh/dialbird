package com.dialbird.app.vm.plex

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexSessionOwner
import com.dialbird.app.vm.hasConfiguredBaseUrl
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles Plex real-time `/:/timeline` heartbeats (strictly off-Main for Keystore/Room/network I/O),
 * transition & scrobble reporting, conflict-safe offline progress outbox queuing/flushing, and
 * bounded shutdown stop snapshots.
 */
internal class PlexTimelineAndOutboxDelegate(
    private val ctx: PlexControllerContext,
    private val router: PlexEndpointRouter,
) {
    private var heartbeatJob: Job? = null
    private var debouncedOutboxFlushJob: Job? = null
    private val stoppedSessions = LinkedHashSet<String>()
    private val scrobbledSessions = LinkedHashSet<Pair<String, String>>()
    private var lastOutboxWallClockMs: Long = Long.MIN_VALUE
    private var lastOutboxRevisionMs: Long = Long.MIN_VALUE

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
    ) {
        heartbeatJob?.cancel()
        val sessionGen = ctx.plexSessionGen.get()
        val durationFallback = part?.durationMs?.takeIf { it > 0L } ?: item.durationMs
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
    ) {
        if (!ctx.isPlexModuleEnabled() || ctx.closingRetiredPlayback) return
        val sessionGen = ctx.plexSessionGen.get()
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
            )
        }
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
            val ep = ctx.activeEndpoint?.takeIf { cfg.hasConfiguredBaseUrl(it.baseUrl) }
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
                        if (stoppedSessions.size >= PlexControllerContext.MAX_STOPPED_SESSIONS) {
                            stoppedSessions.iterator().let { it.next(); it.remove() }
                        }
                        stoppedSessions.add(sessionIdentifier)
                    }
                }
                val transcodeToStopOnStopped = if (normalizedState == "stopped") {
                    ctx.takeActiveTranscodeSession(sessionIdentifier.takeIf { it.isNotBlank() })
                } else {
                    null
                }
                if (forceOffline || ep == null) {
                    if (transcodeToStopOnStopped != null) {
                    ctx.stopTranscodeSessionBestEffort(plexClient, transcodeToStopOnStopped)
                }
                queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = safeDur,
                        markedWatched = reachedThreshold,
                        owner = owner,
                    )
                    return@withLock
                }
                val token = reportToken(cfg, owner)
                if (token.isBlank()) {
                    if (transcodeToStopOnStopped != null) {
                    ctx.stopTranscodeSessionBestEffort(plexClient, transcodeToStopOnStopped)
                }
                queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = safeDur,
                        markedWatched = reachedThreshold,
                        owner = owner,
                    )
                    return@withLock
                }
                val timelineResult = runSuspendCatching {
                    router.executeWithRouteRetry(ep) { activeEp ->
                        plexClient.reportTimeline(
                            baseUrl = activeEp.baseUrl,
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
                    }.second
                }
                if (timelineResult.isFailure) {
                    if (transcodeToStopOnStopped != null) {
                        ctx.stopTranscodeSessionBestEffort(plexClient, transcodeToStopOnStopped)
                    }
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = safeDur,
                        markedWatched = reachedThreshold,
                        owner = owner,
                    )
                    return@withLock
                }
                val timelineResp = timelineResult.getOrThrow()
                if (timelineResp.isTerminated) {
                    if (sessionIdentifier.isNotBlank() && sessionIdentifier !in stoppedSessions) {
                        if (stoppedSessions.size >= PlexControllerContext.MAX_STOPPED_SESSIONS) {
                            stoppedSessions.iterator().let { it.next(); it.remove() }
                        }
                        stoppedSessions.add(sessionIdentifier)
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
                if (transcodeToStopOnStopped != null) {
                    ctx.stopTranscodeSessionBestEffort(plexClient, transcodeToStopOnStopped)
                }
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
                        if (scrobbledSessions.size >= MAX_SCROBBLED_KEYS) {
                            scrobbledSessions.iterator().let { it.next(); it.remove() }
                        }
                        scrobbledSessions.add(scrobbleKey)
                        ctx.homeRevision.incrementAndGet()
                        if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                            triggerEpisodeSmartSync = true
                        }
                    } else {
                        queueOfflineProgressLocked(
                            cfg = cfg,
                            ratingKey = item.ratingKey,
                            positionMs = safePos,
                            durationMs = safeDur,
                            markedWatched = true,
                            owner = owner,
                        )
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
    ) = queueOfflineProgressLocked(
        cfg = cfg,
        ratingKey = ratingKey,
        positionMs = positionMs,
        durationMs = durationMs,
        markedWatched = markedWatched,
        expectedProfileId = owner?.profileId,
        serverMachineIdOverride = owner?.serverMachineId,
        userUuidOverride = owner?.homeUserUuid,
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
    ) {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return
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
        dao.queueNewProgress(
            PlexOfflineProgressOutboxEntity(
                profileId = profileId,
                plexUserUuid = userUuid,
                serverMachineId = machineId,
                ratingKey = cleanKey,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                markedWatched = markedWatched,
                updatedAtEpochMs = revisionMs,
                syncedAtEpochMs = null,
                retryCount = 0,
                lastError = "",
            ),
        )
        scheduleDebouncedOutboxFlush()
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
        if (!cfg.hasConfiguredBaseUrl(ep.baseUrl) || ctx.isPlexSessionLocked(cfg, ctx.ui.value)) return 0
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

    suspend fun reportStoppedSafely(
        plexClient: PlexClient,
        cfg: PlexConfig,
        item: PlexMediaItem,
        plan: PlexPlaybackPlan,
        positionMs: Long,
        fallbackBaseUrl: String = "",
    ) {
        val dur = when {
            plan.partSpan != null -> plan.partSpan?.totalMs ?: 0L
            !plan.isOffline && (item.primaryMedia?.parts?.size ?: 0) > 1 -> 0L
            else -> item.durationMs.takeIf { it > 0L } ?: item.primaryPart?.durationMs ?: 0L
        }
        val safePos = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        val thresholdPercent = ctx.ui.value.watchedThresholdPercent.coerceIn(75, 98)
        val scrobbleKey = plan.sessionIdentifier to item.ratingKey
        val reachedThreshold = dur > 0L && (safePos * 100.0 >= dur.toDouble() * thresholdPercent)
        // Keep a session's token paired with its original server, including while disconnecting.
        val capturedBase = plan.apiBaseUrl.takeIf { it.isNotBlank() && plan.token.isNotBlank() }
        val resolvedBaseUrl = capturedBase ?: fallbackBaseUrl.takeIf { cfg.hasConfiguredBaseUrl(it) }
        ctx.plexReportMutex.withLock {
            if (plan.sessionIdentifier.isNotBlank()) {
                if (plan.sessionIdentifier in stoppedSessions) return@withLock
                if (stoppedSessions.size >= PlexControllerContext.MAX_STOPPED_SESSIONS) {
                    stoppedSessions.iterator().let { it.next(); it.remove() }
                }
                stoppedSessions.add(plan.sessionIdentifier)
            }
            val stored = runSuspendCatching { ctx.secretStore.getPlexConfig() }.getOrNull()
            val stillCurrent = stored != null && isSamePlexIdentity(stored, cfg)
            // A row without a Home user is later sent with whichever account is configured by then.
            val canQueue = cfg.isConfigured &&
                (stillCurrent || stored?.isConfigured != true || !plan.owner?.homeUserUuid.isNullOrBlank())
            val baseUrl = resolvedBaseUrl
            val token = if (capturedBase != null) plan.token else reportToken(cfg, plan.owner)
            if (baseUrl == null || token.isBlank()) {
                if (canQueue) {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = dur,
                        markedWatched = reachedThreshold,
                        owner = plan.owner,
                    )
                }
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
                if (canQueue) {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = dur,
                        markedWatched = reachedThreshold,
                        owner = plan.owner,
                    )
                }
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
                    if (scrobbledSessions.size >= MAX_SCROBBLED_KEYS) {
                        scrobbledSessions.iterator().let { it.next(); it.remove() }
                    }
                    scrobbledSessions.add(scrobbleKey)
                    if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                        if (stillCurrent && cfg.hasConfiguredBaseUrl(baseUrl)) ctx.onSmartDownloadSyncRequested?.invoke(cfg, baseUrl, plan.routeTier)
                    }
                } else if (canQueue) {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = dur,
                        markedWatched = true,
                        owner = plan.owner,
                    )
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
        ctx.plexSessionGen.incrementAndGet()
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
            withTimeoutOrNull(SHUTDOWN_STOP_TIMEOUT_MS) {
                val cfg = runSuspendCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                if (cfg.isConfigured && snapshot.activeTarget != null) {
                    reportStoppedSafely(
                        plexClient = snapshot.client,
                        cfg = cfg,
                        item = snapshot.activeTarget.item,
                        plan = snapshot.activeTarget.plan,
                        positionMs = snapshot.positionMs,
                        fallbackBaseUrl = snapshot.fallbackBaseUrl,
                    )
                }
                if (snapshot.transcodeSession != null) {
                    ctx.stopTranscodeSessionBestEffort(snapshot.client, snapshot.transcodeSession)
                }
            }
            runCatching { snapshot.client.clearCache() }
        }
    }

    companion object {
        private const val SHUTDOWN_STOP_TIMEOUT_MS = 2_500L
        private const val OUTBOX_FLUSH_DEBOUNCE_MS = 5_000L
        private const val MAX_SCROBBLED_KEYS = 64
    }
}
