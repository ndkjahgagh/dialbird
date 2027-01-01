package com.dialbird.app.plex

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxDao
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException
import okio.IOException
import kotlin.math.abs

/**
 * Conflict-safe replay of queued offline playback progress and watched completions, for Plex and for
 * Jellyfin, whose rows carry a [jellyfinServerId] and the Jellyfin user. Shared between the media
 * controllers and background sync workers so neither duplicates the reconciliation logic.
 */
object PlexOfflineOutboxSyncer {
    private const val TARGETS_PER_FLUSH = 200
    private const val MAX_CONSECUTIVE_SERVER_ERRORS = 2
    const val MAX_RETRY_ATTEMPTS = 10
    const val MAX_TRANSIENT_AGE_MS = 30L * 24L * 60L * 60L * 1000L
    const val BASELINE_TOLERANCE_MS = 2_000L

    /** 3-way conflict resolution outcome preventing silent loss of deliberate rewatches (S04). */
    enum class ConflictResolution {
        LOCAL_WINS,
        SERVER_WINS,
        CONFLICT,
    }

    /** Remote progress snapshot returned by Plex or Jellyfin metadata lookup. */
    data class RemoteProgressSnapshot(
        val watched: Boolean,
        val lastPlayedMs: Long,
        val positionMs: Long,
        val mediaSourceId: String = "",
    )

    private data class OutboxTargetKey(
        val plexUserUuid: String,
        val serverMachineId: String,
        val ratingKey: String,
    )

    private class OutboxOperationException(
        val operation: String,
        cause: Throwable,
    ) : Exception(cause.message, cause)

    /**
     * Deterministic 3-way conflict resolution between a queued local outbox edit and the server's
     * current playback state (S04):
     * 1. If the baseline seen when offline playback began still matches the server, local wins.
     * 2. If the server provides a playback timestamp, compare at whole-second resolution; equal-second
     *    divergent ties produce [ConflictResolution.CONFLICT] instead of silently discarding local work.
     * 3. For undated server state, preserve legacy watched-at-zero compatibility while surfacing
     *    divergent positions, explicit restarts, and remote resets as [ConflictResolution.CONFLICT].
     */
    fun resolveConflict(
        entry: PlexOfflineProgressOutboxEntity,
        server: RemoteProgressSnapshot,
    ): ConflictResolution {
        val converged = server.watched == entry.markedWatched &&
            abs(server.positionMs - entry.positionMs) <= BASELINE_TOLERANCE_MS

        if (entry.baselineKnown) {
            val matchesBaseline = server.watched == entry.baselineWatched &&
                abs(server.positionMs - entry.baselinePositionMs) <= BASELINE_TOLERANCE_MS &&
                server.lastPlayedMs == entry.baselineLastPlayedMs
            if (matchesBaseline) return ConflictResolution.LOCAL_WINS
        }

        if (server.lastPlayedMs > 0L) {
            val serverSec = server.lastPlayedMs / 1_000L
            val localSec = entry.updatedAtEpochMs / 1_000L
            return when {
                serverSec < localSec -> ConflictResolution.LOCAL_WINS
                serverSec > localSec -> ConflictResolution.SERVER_WINS
                else -> if (converged) ConflictResolution.SERVER_WINS else ConflictResolution.CONFLICT
            }
        }

        // Undated remote (server.lastPlayedMs <= 0L):
        if (entry.baselineKnown) {
            // Baseline was recorded when offline work began and no longer matches the undated remote
            // (e.g., remote reset or concurrent playback on another device).
            return if (converged) ConflictResolution.SERVER_WINS else ConflictResolution.CONFLICT
        }

        if (entry.actionType == PlexOfflineProgressOutboxEntity.ACTION_EXPLICIT_RESTART ||
            entry.actionType == PlexOfflineProgressOutboxEntity.ACTION_RESET
        ) {
            return if (server.watched || server.positionMs > BASELINE_TOLERANCE_MS) {
                ConflictResolution.CONFLICT
            } else {
                ConflictResolution.LOCAL_WINS
            }
        }

        // Legacy compatibility (PlexOfflineOwnershipTest "seen"): undated server marked watched at
        // position 0 with no recorded baseline on a normal progress row retires to SERVER_WINS.
        if (entry.actionType == PlexOfflineProgressOutboxEntity.ACTION_PROGRESS &&
            !entry.markedWatched &&
            server.watched &&
            server.positionMs == 0L
        ) {
            return ConflictResolution.SERVER_WINS
        }

        if (entry.markedWatched) {
            return ConflictResolution.LOCAL_WINS
        }

        if (server.watched || server.positionMs > entry.positionMs + BASELINE_TOLERANCE_MS) {
            return ConflictResolution.CONFLICT
        }

        return ConflictResolution.LOCAL_WINS
    }

    suspend fun flushPending(
        db: DialbirdDatabase,
        plexClient: PlexClient,
        config: PlexConfig,
        baseUrl: String,
        deviceName: String,
        nowEpochMs: () -> Long,
        shouldContinue: () -> Boolean = { true },
        expectedServerMachineId: String = config.serverMachineId,
    ): Int {
        if (!config.isConfigured || config.homeSessionLocked || baseUrl.isBlank()) return 0
        val targetServerId = expectedServerMachineId.trim().ifBlank { config.serverMachineId.trim() }
        // Strict serverMachineId gate: never replay outbox actions without a verified target server ID.
        if (targetServerId.isEmpty()) return 0
        if (config.serverMachineId.isNotBlank() && targetServerId != config.serverMachineId.trim()) return 0
        return flush(
            db = db,
            targetServerId = targetServerId,
            nowEpochMs = nowEpochMs,
            shouldContinue = shouldContinue,
            sendProgressBeforeWatched = true,
            tokenFor = { plexToken(config, it.plexUserUuid.trim()) },
            fetch = { entry, token ->
                plexClient.fetchMetadataDetail(baseUrl, token, config.clientIdentifier, entry.ratingKey, forceRefresh = true)
                    ?.let { RemoteProgressSnapshot(it.isWatched, it.lastViewedAt * 1000L, it.viewOffsetMs) }
            },
            sendProgress = { entry, token, _ ->
                plexClient.reportTimeline(
                    baseUrl = baseUrl,
                    token = token,
                    clientIdentifier = config.clientIdentifier,
                    sessionIdentifier = "outbox-${entry.profileId}-${entry.ratingKey}-${entry.updatedAtEpochMs}",
                    ratingKey = entry.ratingKey,
                    state = "stopped",
                    timeMs = entry.positionMs,
                    durationMs = entry.durationMs,
                    deviceName = deviceName,
                )
            },
            sendWatched = { entry, token ->
                // The user's watched threshold was already applied when the row was queued.
                plexClient.scrobble(baseUrl, token, config.clientIdentifier, entry.ratingKey)
            },
        )
    }

    /**
     * Canonical outbox scope key for Jellyfin. When a verified [serverId] is known, keys by stable
     * provider server identity (`jellyfin:id:<serverId>`) so LAN/WAN/reverse-proxy URL changes do
     * not strand queued progress (P03). Falls back to canonicalized URL when [serverId] is blank.
     */
    fun jellyfinServerId(serverUrl: String, serverId: String = ""): String {
        val cleanId = serverId.trim().lowercase()
        if (cleanId.isNotEmpty()) return "jellyfin:id:$cleanId"
        return OfflineDownloadMetadataCodec.canonicalizeServerUrl(serverUrl)
            .let { if (it.isEmpty()) "" else "jellyfin:$it" }
    }

    /**
     * Safely migrates unresolved legacy URL-keyed Jellyfin outbox rows to the verified server-ID
     * scope for the matching user (P03).
     *
     * Refuses to adopt unpinned legacy rows (blank `providerServerId`) onto an arbitrary server
     * unless [allowUnpinnedLegacy] is explicitly true, refuses rows pinned to a different
     * `providerServerId`, and never overwrites a destination row whose
     * `updatedAtEpochMs >= row.updatedAtEpochMs` even when the destination is already SYNCED.
     */
    suspend fun migrateJellyfinOutboxScope(
        db: DialbirdDatabase,
        previousServerUrl: String,
        serverId: String,
        userId: String,
        allowUnpinnedLegacy: Boolean = false,
    ): Int {
        val verifiedServerId = serverId.trim()
        val activeUserId = userId.trim()
        if (verifiedServerId.isEmpty() || activeUserId.isEmpty()) return 0
        val legacyScope = jellyfinServerId(previousServerUrl)
        val canonicalScope = jellyfinServerId(previousServerUrl, verifiedServerId)
        if (legacyScope.isEmpty() || canonicalScope.isEmpty() || legacyScope == canonicalScope) return 0
        return db.plexOfflineProgressOutboxDao().migrateServerScope(
            oldServerMachineId = legacyScope,
            newServerMachineId = canonicalScope,
            providerServerId = verifiedServerId,
            homeUserId = activeUserId,
            allowUnpinnedLegacy = allowUnpinnedLegacy,
        )
    }

    suspend fun flushJellyfin(
        db: DialbirdDatabase,
        client: () -> JellyfinClient,
        config: JellyfinConfig,
        deviceName: String,
        nowEpochMs: () -> Long,
        shouldContinue: () -> Boolean = { true },
    ): Int {
        val canonicalServerId = jellyfinServerId(config.serverUrl, config.serverId)
        if (!config.isConfigured || canonicalServerId.isEmpty()) return 0
        val verifiedServerId = config.serverId.trim()
        val activeUserId = config.userId.trim()
        // P03: Safely migrate legacy URL-keyed rows pinned to this exact verified server + user before flushing.
        if (verifiedServerId.isNotEmpty() && activeUserId.isNotEmpty()) {
            runSuspendCatching {
                migrateJellyfinOutboxScope(
                    db = db,
                    previousServerUrl = config.serverUrl,
                    serverId = verifiedServerId,
                    userId = activeUserId,
                    allowUnpinnedLegacy = false,
                )
            }
        }
        return flush(
            db = db,
            targetServerId = canonicalServerId,
            nowEpochMs = nowEpochMs,
            shouldContinue = shouldContinue,
            sendProgressBeforeWatched = false,
            tokenFor = { row ->
                val userMatches = row.plexUserUuid.trim().equals(activeUserId, ignoreCase = true)
                val serverMatches = when {
                    verifiedServerId.isEmpty() -> row.providerServerId.isBlank()
                    else -> row.providerServerId.isNotBlank() && row.providerServerId.equals(verifiedServerId, ignoreCase = true)
                }
                if (userMatches && serverMatches) config.accessToken else ""
            },
            fetch = { entry, _ ->
                client().fetchItemDetailAsync(config, entry.ratingKey, deviceName, forceRefresh = true)
                    .let {
                        RemoteProgressSnapshot(
                            watched = it.played,
                            lastPlayedMs = it.lastPlayedEpochMs,
                            positionMs = it.resumePositionMs,
                            mediaSourceId = it.primaryMediaSourceId,
                        )
                    }
            },
            sendProgress = { entry, _, server ->
                // P03: Preserve the queued version identity or the primary MediaSource ID returned by metadata.
                val resolvedMediaSourceId = entry.mediaSourceId.trim()
                    .ifBlank { server?.mediaSourceId?.trim().orEmpty() }
                    .ifBlank { entry.ratingKey }
                client().reportPlaybackStoppedAsync(
                    config = config,
                    plan = JellyfinPlaybackPlan(
                        itemId = entry.ratingKey,
                        mediaSourceId = resolvedMediaSourceId,
                        playSessionId = "",
                        directPlayUrl = "",
                    ),
                    positionMs = entry.positionMs,
                    isTranscoding = false,
                    deviceName = deviceName,
                ).getOrThrow()
            },
            sendWatched = { entry, _ ->
                client().markPlayedAsync(config, entry.ratingKey, deviceName)
            },
        )
    }

    suspend fun getConflicts(
        db: DialbirdDatabase,
        serverMachineId: String? = null,
    ): List<PlexOfflineProgressOutboxEntity> = if (serverMachineId.isNullOrBlank()) {
        db.plexOfflineProgressOutboxDao().listConflicts()
    } else {
        db.plexOfflineProgressOutboxDao().listConflictsForServer(serverMachineId.trim())
    }

    suspend fun getBlocked(
        db: DialbirdDatabase,
        serverMachineId: String,
    ): List<PlexOfflineProgressOutboxEntity> =
        db.plexOfflineProgressOutboxDao().listBlockedForServer(serverMachineId.trim())

    suspend fun getActionable(
        db: DialbirdDatabase,
        serverMachineId: String? = null,
    ): List<PlexOfflineProgressOutboxEntity> = if (serverMachineId.isNullOrBlank()) {
        db.plexOfflineProgressOutboxDao().listAllActionable()
    } else {
        db.plexOfflineProgressOutboxDao().listActionableForServer(serverMachineId.trim())
    }

    /**
     * Returns actionable outbox entries (PENDING, TIMELINE_SENT, BLOCKED, CONFLICT) strictly scoped
     * to [profileId] and the verified [serverMachineIds] across Plex and Jellyfin, optionally further
     * constrained by per-server authorized provider user IDs (S04).
     */
    suspend fun getActionableForProfileAndServers(
        db: DialbirdDatabase,
        profileId: String,
        serverMachineIds: Collection<String>,
        allowedUsersByServer: Map<String, Set<String>>? = null,
    ): List<PlexOfflineProgressOutboxEntity> {
        val cleanProfileId = profileId.trim()
        val cleanServerIds = serverMachineIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanProfileId.isEmpty() || cleanServerIds.isEmpty()) return emptyList()
        val rows = db.plexOfflineProgressOutboxDao()
            .listActionableForProfileAndServers(cleanProfileId, cleanServerIds)
        if (allowedUsersByServer == null) return rows
        val normalizedAllowedUsers = allowedUsersByServer.entries.associate { (serverKey, users) ->
            serverKey.trim().lowercase() to users
        }
        return rows.filter { row ->
            val allowedUsers = normalizedAllowedUsers[row.serverMachineId.trim().lowercase()] ?: return@filter false
            if (allowedUsers.isEmpty()) return@filter false
            val rowUser = row.plexUserUuid.trim()
            allowedUsers.any { it.trim().equals(rowUser, ignoreCase = true) }
        }
    }

    suspend fun getConflictsForProfileAndServers(
        db: DialbirdDatabase,
        profileId: String,
        serverMachineIds: Collection<String>,
        allowedUsersByServer: Map<String, Set<String>>? = null,
    ): List<PlexOfflineProgressOutboxEntity> =
        getActionableForProfileAndServers(db, profileId, serverMachineIds, allowedUsersByServer)
            .filter { it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_CONFLICT }

    suspend fun getBlockedForProfileAndServers(
        db: DialbirdDatabase,
        profileId: String,
        serverMachineIds: Collection<String>,
        allowedUsersByServer: Map<String, Set<String>>? = null,
    ): List<PlexOfflineProgressOutboxEntity> =
        getActionableForProfileAndServers(db, profileId, serverMachineIds, allowedUsersByServer)
            .filter { it.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_BLOCKED }

    suspend fun resolveConflictUseLocal(
        db: DialbirdDatabase,
        entry: PlexOfflineProgressOutboxEntity,
        nowMs: Long,
    ): Boolean = db.plexOfflineProgressOutboxDao().resolveConflictUseLocal(
        profileId = entry.profileId,
        plexUserUuid = entry.plexUserUuid,
        serverMachineId = entry.serverMachineId,
        ratingKey = entry.ratingKey,
        expectedUpdatedAtEpochMs = entry.updatedAtEpochMs,
        expectedQueueRevision = entry.queueRevision,
        nowMs = maxOf(nowMs, entry.updatedAtEpochMs + 1L),
    ) > 0

    suspend fun resolveConflictUseServer(
        db: DialbirdDatabase,
        entry: PlexOfflineProgressOutboxEntity,
        nowMs: Long,
    ): Boolean = db.plexOfflineProgressOutboxDao().resolveConflictUseServer(
        profileId = entry.profileId,
        plexUserUuid = entry.plexUserUuid,
        serverMachineId = entry.serverMachineId,
        ratingKey = entry.ratingKey,
        expectedUpdatedAtEpochMs = entry.updatedAtEpochMs,
        expectedQueueRevision = entry.queueRevision,
        syncedAtMs = nowMs,
    ) > 0

    suspend fun retryBlocked(
        db: DialbirdDatabase,
        entry: PlexOfflineProgressOutboxEntity,
        nowMs: Long,
    ): Boolean = db.plexOfflineProgressOutboxDao().retryBlockedRow(
        profileId = entry.profileId,
        plexUserUuid = entry.plexUserUuid,
        serverMachineId = entry.serverMachineId,
        ratingKey = entry.ratingKey,
        expectedUpdatedAtEpochMs = entry.updatedAtEpochMs,
        expectedQueueRevision = entry.queueRevision,
        nowMs = nowMs,
    ) > 0

    private fun plexToken(config: PlexConfig, userUuid: String): String = when {
        userUuid.isNotEmpty() -> config.effectiveTokenForUser(
            userUuid = userUuid,
            strict = config.hasTrackedHomeUsers ||
                (config.activeHomeUserUuid.isNotBlank() && !userUuid.equals(config.activeHomeUserUuid, ignoreCase = true)),
        )
        // Never borrow an active managed Home user's token when entry UUID is blank.
        config.hasTrackedHomeUsers -> config.ownerUserUuid.trim()
            .let { if (it.isEmpty()) "" else config.effectiveTokenForUser(userUuid = it, strict = true) }
        else -> config.serverAccessToken.trim().ifBlank { config.accountToken.trim() }
    }

    /** Rows whose [tokenFor] is blank belong to someone who is not signed in, and stay queued. */
    private suspend fun flush(
        db: DialbirdDatabase,
        targetServerId: String,
        nowEpochMs: () -> Long,
        shouldContinue: () -> Boolean,
        sendProgressBeforeWatched: Boolean,
        tokenFor: (PlexOfflineProgressOutboxEntity) -> String,
        fetch: suspend (PlexOfflineProgressOutboxEntity, token: String) -> RemoteProgressSnapshot?,
        sendProgress: suspend (PlexOfflineProgressOutboxEntity, token: String, server: RemoteProgressSnapshot?) -> Unit,
        sendWatched: suspend (PlexOfflineProgressOutboxEntity, token: String) -> Unit,
    ): Int {
        val dao = db.plexOfflineProgressOutboxDao()
        // M38: Prune synced historical outbox rows older than 30 days even when no new rows are pending.
        runSuspendCatching { dao.pruneSyncedOlderThan(nowEpochMs() - 30L * 86_400_000L) }
        // Reserve a slice for each owner before applying the page limit. A missing token
        // or rejected Home account must not monopolize the oldest page on every flush.
        val owners = runSuspendCatching { dao.getPendingOwners(targetServerId) }.getOrDefault(emptyList())
        if (owners.isEmpty()) return 0
        val perOwner = (TARGETS_PER_FLUSH / owners.size).coerceAtLeast(1)
        val rawPending = runSuspendCatching {
            owners.flatMap { owner -> dao.getPendingOwnerBatch(targetServerId, owner, perOwner) }
        }.getOrDefault(emptyList())
        if (rawPending.isEmpty()) return 0

        val serverScoped = rawPending
            .filter { it.serverMachineId.trim() == targetServerId && it.ratingKey.isNotBlank() }
            .sortedWith(compareBy<PlexOfflineProgressOutboxEntity> { it.updatedAtEpochMs }.thenBy { it.ratingKey })
        if (serverScoped.isEmpty()) return 0

        // Deduplicate per (plexUserUuid, serverMachineId, ratingKey) keeping the newest monotonic revision.
        // A newer partial rewatch supersedes any older completion.
        val deduplicatedGroups = serverScoped
            .groupBy { OutboxTargetKey(it.plexUserUuid.trim(), it.serverMachineId.trim(), it.ratingKey.trim()) }
            .values
            .map { group ->
                val ordered = group.sortedWith(
                    compareBy<PlexOfflineProgressOutboxEntity> { it.updatedAtEpochMs }.thenBy { it.queueRevision },
                )
                val latest = ordered.last()
                val mergedWatched = ordered.any { it.updatedAtEpochMs == latest.updatedAtEpochMs && it.markedWatched }
                ordered to latest.copy(markedWatched = mergedWatched)
            }
            .sortedWith(compareBy<Pair<List<PlexOfflineProgressOutboxEntity>, PlexOfflineProgressOutboxEntity>> { it.second.updatedAtEpochMs }.thenBy { it.second.ratingKey })

        val byOwner = deduplicatedGroups.groupBy { it.second.plexUserUuid }.values
        val roundRobin = sequence {
            for (index in 0 until perOwner) {
                for (batch in byOwner) yield(batch.getOrNull(index) ?: continue)
            }
        }
        var flushedCount = 0
        var consecutiveServerErrors = 0
        val unauthorizedOwners = HashSet<String>()
        for ((groupMembers, entry) in roundRobin) {
            if (!shouldContinue()) break
            if (groupMembers.all { it.retryCount >= MAX_RETRY_ATTEMPTS }) {
                if (entry.failedOperation == PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS ||
                    entry.failedOperation == PlexOfflineProgressOutboxEntity.OP_MARK_WATCHED
                ) {
                    dao.markBlocked(
                        members = groupMembers,
                        failedOperation = entry.failedOperation,
                        lastHttpStatus = entry.lastHttpStatus,
                        lastError = entry.lastError.ifBlank { "Max retries exceeded" },
                    )
                } else {
                    dao.abandon(groupMembers)
                }
                continue
            }
            val ownerKey = entry.plexUserUuid.trim()
            if (ownerKey in unauthorizedOwners) continue
            val token = tokenFor(entry)
            if (token.isBlank()) continue
            var activeMembers = groupMembers
            val failure = runSuspendCatching {
                // S03: If step 1 (timeline progress) already succeeded on an earlier attempt for a watched item,
                // resume directly at OP_MARK_WATCHED without duplicating the timeline call or self-conflicting.
                if (entry.syncState == PlexOfflineProgressOutboxEntity.SYNC_STATE_TIMELINE_SENT && entry.markedWatched) {
                    runSuspendCatching { sendWatched(entry, token) }
                        .getOrElse { throw OutboxOperationException(PlexOfflineProgressOutboxEntity.OP_MARK_WATCHED, it) }
                    dao.markSynced(activeMembers, nowEpochMs())
                    flushedCount++
                    consecutiveServerErrors = 0
                    return@runSuspendCatching
                }

                // Transient network/5xx errors must not look like missing state and overwrite newer server progress.
                val server = runSuspendCatching { fetch(entry, token) }
                    .getOrElse { throw OutboxOperationException(PlexOfflineProgressOutboxEntity.OP_FETCH_METADATA, it) }
                if (server == null) {
                    // Confirmed empty Plex metadata container: item deleted on server.
                    if (activeMembers.any { it.markedWatched }) {
                        dao.retireAllForItem(
                            entry.plexUserUuid,
                            entry.serverMachineId,
                            entry.ratingKey,
                            entry.updatedAtEpochMs,
                            nowEpochMs(),
                        )
                    } else {
                        dao.markSynced(activeMembers, nowEpochMs())
                    }
                    flushedCount++
                    consecutiveServerErrors = 0
                    return@runSuspendCatching
                }

                when (resolveConflict(entry, server)) {
                    ConflictResolution.CONFLICT -> {
                        // S04: Retain visible conflict snapshot; never write to server or falsely mark synced.
                        dao.markConflict(
                            members = activeMembers,
                            server = server,
                            errorMsg = "Remote playback position diverged without a reliable timestamp order.",
                        )
                        flushedCount++
                        consecutiveServerErrors = 0
                    }
                    ConflictResolution.SERVER_WINS -> {
                        if (!server.watched && activeMembers.any { it.markedWatched }) {
                            // Suppress stale completion markers used by smart-download pruning.
                            dao.retireAllForItem(
                                entry.plexUserUuid,
                                entry.serverMachineId,
                                entry.ratingKey,
                                entry.updatedAtEpochMs,
                                nowEpochMs(),
                            )
                        } else {
                            dao.markSynced(activeMembers, nowEpochMs())
                        }
                        flushedCount++
                        consecutiveServerErrors = 0
                    }
                    ConflictResolution.LOCAL_WINS -> {
                        if (!entry.markedWatched) {
                            runSuspendCatching { sendProgress(entry, token, server) }
                                .getOrElse { throw OutboxOperationException(PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS, it) }
                            if (activeMembers.any { it.markedWatched }) {
                                dao.retireAllForItem(
                                    entry.plexUserUuid,
                                    entry.serverMachineId,
                                    entry.ratingKey,
                                    entry.updatedAtEpochMs,
                                    nowEpochMs(),
                                )
                            } else {
                                dao.markSynced(activeMembers, nowEpochMs())
                            }
                        } else {
                            if (sendProgressBeforeWatched) {
                                runSuspendCatching { sendProgress(entry, token, server) }
                                    .getOrElse { throw OutboxOperationException(PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS, it) }
                                // S03: Immediately persist TIMELINE_SENT and advance in-memory queueRevision
                                // so subsequent markSynced or scrobble-failure updates match the new revision.
                                activeMembers = dao.markTimelineSynced(activeMembers, nowEpochMs())
                                if (activeMembers.isEmpty()) return@runSuspendCatching
                            }
                            runSuspendCatching { sendWatched(entry, token) }
                                .getOrElse { throw OutboxOperationException(PlexOfflineProgressOutboxEntity.OP_MARK_WATCHED, it) }
                            dao.markSynced(activeMembers, nowEpochMs())
                        }
                        flushedCount++
                        consecutiveServerErrors = 0
                    }
                }
            }.exceptionOrNull() ?: continue

            val failedOp = (failure as? OutboxOperationException)?.operation
                ?: PlexOfflineProgressOutboxEntity.OP_FETCH_METADATA
            val rootFailure = (failure as? OutboxOperationException)?.cause ?: failure
            val isWriteOp = failedOp == PlexOfflineProgressOutboxEntity.OP_REPORT_PROGRESS ||
                failedOp == PlexOfflineProgressOutboxEntity.OP_MARK_WATCHED
            val httpStatus = extractHttpStatus(rootFailure)
            val message = (rootFailure.message ?: rootFailure::class.simpleName ?: "Sync failed").take(240)

            when {
                // S03: ONLY a metadata lookup HTTP 404/410 confirms the item is missing and retires the row.
                // A 404/410 on a progress/watched write MUST stay pending (or become BLOCKED after max retries).
                !isWriteOp && isPermanentNotFoundError(rootFailure) -> {
                    consecutiveServerErrors = 0
                    runSuspendCatching { dao.markSynced(activeMembers, nowEpochMs()) }
                }
                isWriteOp && isPermanentNotFoundError(rootFailure) -> {
                    consecutiveServerErrors = 0
                    val updated = dao.markRetryableFailure(activeMembers, failedOp, httpStatus ?: 404, message, incrementRetry = true)
                    val exhausted = updated.filter { it.retryCount + 1 >= MAX_RETRY_ATTEMPTS }
                    if (exhausted.isNotEmpty()) {
                        dao.markBlocked(exhausted, failedOp, httpStatus ?: 404, message)
                    }
                }
                // H07: Offline/unreachable server or timeout must not burn retry budget or loop through remaining rows.
                isTransportFailure(rootFailure) -> break
                isPermanentClientRejection(rootFailure) -> {
                    consecutiveServerErrors = 0
                    val updated = dao.markRetryableFailure(activeMembers, failedOp, httpStatus ?: 0, message, incrementRetry = true)
                    val exhausted = updated.filter { it.retryCount + 1 >= MAX_RETRY_ATTEMPTS }
                    if (exhausted.isNotEmpty()) {
                        dao.markBlocked(exhausted, failedOp, httpStatus ?: 0, message)
                    }
                }
                // H07 & B-M12: Transient server/auth failures (401/403/429/5xx) keep the row pending without
                // burning retryCount; only age-based expiry (MAX_TRANSIENT_AGE_MS) evicts abandoned rows.
                // Anchor transient expiry to the newer of user-event updatedAtEpochMs and manual retry lastAttemptEpochMs
                // without ever mutating updatedAtEpochMs (S03).
                // Short-circuit batch/owner to avoid hammering rate-limited, overloaded, or unauthorized servers.
                httpStatus == 401 || httpStatus == 403 -> {
                    consecutiveServerErrors = 0
                    if (isTransientRetryExpired(entry, nowEpochMs())) {
                        dao.abandon(activeMembers)
                    } else {
                        dao.markRetryableFailure(activeMembers, failedOp, httpStatus, message, incrementRetry = false)
                    }
                    unauthorizedOwners.add(ownerKey)
                }
                httpStatus == 429 || httpStatus == 502 || httpStatus == 503 || httpStatus == 504 -> {
                    if (isTransientRetryExpired(entry, nowEpochMs())) {
                        dao.abandon(activeMembers)
                    } else {
                        dao.markRetryableFailure(activeMembers, failedOp, httpStatus, message, incrementRetry = false)
                    }
                    break
                }
                httpStatus != null && httpStatus in 500..599 -> {
                    if (isTransientRetryExpired(entry, nowEpochMs())) {
                        dao.abandon(activeMembers)
                    } else {
                        dao.markRetryableFailure(activeMembers, failedOp, httpStatus, message, incrementRetry = false)
                    }
                    if (++consecutiveServerErrors >= MAX_CONSECUTIVE_SERVER_ERRORS) break
                }
                isTransientRetryExpired(entry, nowEpochMs()) ->
                    dao.abandon(activeMembers)
                else ->
                    dao.markRetryableFailure(activeMembers, failedOp, httpStatus ?: 0, message, incrementRetry = false)
            }
        }
        return flushedCount
    }

    private fun isTransientRetryExpired(entry: PlexOfflineProgressOutboxEntity, nowMs: Long): Boolean {
        val ageAnchorMs = maxOf(entry.updatedAtEpochMs, entry.lastAttemptEpochMs)
        return ageAnchorMs > 0L && nowMs - ageAnchorMs >= MAX_TRANSIENT_AGE_MS
    }

    private suspend fun PlexOfflineProgressOutboxDao.markSynced(members: List<PlexOfflineProgressOutboxEntity>, atMs: Long) {
        for (it in members) {
            markSyncedIfRevisionMatches(
                profileId = it.profileId,
                plexUserUuid = it.plexUserUuid,
                serverMachineId = it.serverMachineId,
                ratingKey = it.ratingKey,
                expectedUpdatedAtEpochMs = it.updatedAtEpochMs,
                expectedQueueRevision = it.queueRevision,
                syncedAtEpochMs = atMs,
            )
        }
    }

    private suspend fun PlexOfflineProgressOutboxDao.markTimelineSynced(
        members: List<PlexOfflineProgressOutboxEntity>,
        atMs: Long,
    ): List<PlexOfflineProgressOutboxEntity> {
        val updated = ArrayList<PlexOfflineProgressOutboxEntity>(members.size)
        for (it in members) {
            val rowsChanged = markTimelineSyncedIfRevisionMatches(
                profileId = it.profileId,
                plexUserUuid = it.plexUserUuid,
                serverMachineId = it.serverMachineId,
                ratingKey = it.ratingKey,
                expectedUpdatedAtEpochMs = it.updatedAtEpochMs,
                expectedQueueRevision = it.queueRevision,
                timelineSyncedAtEpochMs = atMs,
            )
            if (rowsChanged > 0) {
                updated.add(it.copy(queueRevision = it.queueRevision + 1L))
            }
        }
        return updated
    }

    private suspend fun PlexOfflineProgressOutboxDao.markRetryableFailure(
        members: List<PlexOfflineProgressOutboxEntity>,
        failedOperation: String,
        lastHttpStatus: Int,
        lastError: String,
        incrementRetry: Boolean,
    ): List<PlexOfflineProgressOutboxEntity> {
        val updated = ArrayList<PlexOfflineProgressOutboxEntity>(members.size)
        for (it in members) {
            val rowsChanged = runSuspendCatching {
                markRetryableFailureIfRevisionMatches(
                    profileId = it.profileId,
                    plexUserUuid = it.plexUserUuid,
                    serverMachineId = it.serverMachineId,
                    ratingKey = it.ratingKey,
                    expectedUpdatedAtEpochMs = it.updatedAtEpochMs,
                    expectedQueueRevision = it.queueRevision,
                    failedOperation = failedOperation,
                    lastHttpStatus = lastHttpStatus,
                    lastError = lastError,
                    incrementRetry = incrementRetry,
                )
            }.getOrDefault(0)
            if (rowsChanged > 0) {
                updated.add(it.copy(queueRevision = it.queueRevision + 1L))
            }
        }
        return updated
    }

    private suspend fun PlexOfflineProgressOutboxDao.markBlocked(
        members: List<PlexOfflineProgressOutboxEntity>,
        failedOperation: String,
        lastHttpStatus: Int,
        lastError: String,
    ) {
        for (it in members) {
            runSuspendCatching {
                markBlockedIfRevisionMatches(
                    profileId = it.profileId,
                    plexUserUuid = it.plexUserUuid,
                    serverMachineId = it.serverMachineId,
                    ratingKey = it.ratingKey,
                    expectedUpdatedAtEpochMs = it.updatedAtEpochMs,
                    expectedQueueRevision = it.queueRevision,
                    failedOperation = failedOperation,
                    lastHttpStatus = lastHttpStatus,
                    lastError = lastError,
                )
            }
        }
    }

    private suspend fun PlexOfflineProgressOutboxDao.markConflict(
        members: List<PlexOfflineProgressOutboxEntity>,
        server: RemoteProgressSnapshot,
        errorMsg: String,
    ) {
        for (it in members) {
            runSuspendCatching {
                markConflictIfRevisionMatches(
                    profileId = it.profileId,
                    plexUserUuid = it.plexUserUuid,
                    serverMachineId = it.serverMachineId,
                    ratingKey = it.ratingKey,
                    expectedUpdatedAtEpochMs = it.updatedAtEpochMs,
                    expectedQueueRevision = it.queueRevision,
                    remoteWatched = server.watched,
                    remotePositionMs = server.positionMs,
                    remoteLastPlayedMs = server.lastPlayedMs,
                    errorMsg = errorMsg,
                )
            }
        }
    }

    private suspend fun PlexOfflineProgressOutboxDao.abandon(members: List<PlexOfflineProgressOutboxEntity>) {
        for (it in members) {
            runSuspendCatching {
                abandonIfRevisionMatches(
                    profileId = it.profileId,
                    plexUserUuid = it.plexUserUuid,
                    serverMachineId = it.serverMachineId,
                    ratingKey = it.ratingKey,
                    expectedUpdatedAtEpochMs = it.updatedAtEpochMs,
                    expectedQueueRevision = it.queueRevision,
                )
            }
        }
    }

    private fun extractHttpStatus(err: Throwable): Int? {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is PlexHttpException) return cur.statusCode
            if (cur is JellyfinClient.Companion.JellyfinHttpException) return cur.statusCode
            val msg = cur.message.orEmpty()
            HTTP_STATUS_REGEX.find(msg)?.let { match ->
                val code = (match.groupValues[1].ifEmpty { match.groupValues[2] }).toIntOrNull()
                if (code != null && code in 400..599) return code
            }
            cur = cur.cause
        }
        return null
    }

    private fun isPermanentNotFoundError(err: Throwable): Boolean {
        val code = extractHttpStatus(err)
        return code == 404 || code == 410
    }

    private fun isPermanentClientRejection(err: Throwable): Boolean {
        val code = extractHttpStatus(err)
        if (code == 400 || code == 422) return true
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is SerializationException || cur is IllegalArgumentException) return true
            cur = cur.cause
        }
        return false
    }

    private fun isTransportFailure(err: Throwable): Boolean {
        if (extractHttpStatus(err) != null) return false
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is IOException || cur is TimeoutCancellationException) return true
            cur = cur.cause
        }
        return false
    }

    private val HTTP_STATUS_REGEX = Regex("""HTTP\s+(\d{3})|\((\d{3})\)""")
}
