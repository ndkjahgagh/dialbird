package com.dialbird.app.plex

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity

/**
 * Conflict-safe replay of queued offline Plex playback progress and watched completions.
 * Shared between [com.dialbird.app.vm.PlexController] and background sync workers so neither
 * duplicates timeline/scrobble reconciliation logic.
 */
object PlexOfflineOutboxSyncer {
    private const val SCROBBLE_THRESHOLD_RATIO = 0.90
    const val MAX_RETRY_ATTEMPTS = 10

    private data class OutboxTargetKey(
        val plexUserUuid: String,
        val serverMachineId: String,
        val ratingKey: String,
    )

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
        if (!config.isConfigured || baseUrl.isBlank()) return 0
        val targetServerId = expectedServerMachineId.trim().ifBlank { config.serverMachineId.trim() }
        // Strict serverMachineId gate: never replay outbox actions without a verified target server ID.
        if (targetServerId.isEmpty()) return 0

        val dao = db.plexOfflineProgressOutboxDao()
        val rawPending = runSuspendCatching {
            dao.getPendingForServerMachine(serverMachineId = targetServerId, limit = 200)
        }.getOrDefault(emptyList())
        if (rawPending.isEmpty()) return 0

        val serverScoped = rawPending
            .filter { it.serverMachineId.trim() == targetServerId && it.ratingKey.isNotBlank() }
            .sortedWith(compareBy<PlexOfflineProgressOutboxEntity> { it.updatedAtEpochMs }.thenBy { it.ratingKey })
        if (serverScoped.isEmpty()) return 0

        // Deduplicate per (plexUserUuid, serverMachineId, ratingKey) keeping the newest monotonic revision
        // while preserving sticky watched completion across profiles/revisions.
        val deduplicatedGroups = serverScoped
            .groupBy { OutboxTargetKey(it.plexUserUuid.trim(), it.serverMachineId.trim(), it.ratingKey.trim()) }
            .values
            .map { group ->
                val ordered = group.sortedBy { it.updatedAtEpochMs }
                val latest = ordered.last()
                val mergedWatched = ordered.any { it.markedWatched }
                ordered to latest.copy(markedWatched = mergedWatched)
            }
            .sortedWith(compareBy<Pair<List<PlexOfflineProgressOutboxEntity>, PlexOfflineProgressOutboxEntity>> { it.second.updatedAtEpochMs }.thenBy { it.second.ratingKey })

        var flushedCount = 0
        for ((groupMembers, entry) in deduplicatedGroups) {
            if (!shouldContinue()) break
            if (groupMembers.all { it.retryCount >= MAX_RETRY_ATTEMPTS }) {
                val evictedAt = nowEpochMs()
                for (member in groupMembers) {
                    runSuspendCatching {
                        dao.markSyncedIfRevisionMatches(
                            profileId = member.profileId,
                            plexUserUuid = member.plexUserUuid,
                            serverMachineId = member.serverMachineId,
                            ratingKey = member.ratingKey,
                            expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                            syncedAtEpochMs = evictedAt,
                        )
                    }
                }
                continue
            }
            val entryUserUuid = entry.plexUserUuid.trim()
            val token = when {
                entryUserUuid.isNotEmpty() -> {
                    val strictUser = config.hasTrackedHomeUsers ||
                        (config.activeHomeUserUuid.isNotBlank() && !entryUserUuid.equals(config.activeHomeUserUuid, ignoreCase = true))
                    config.effectiveTokenForUser(
                        userUuid = entryUserUuid,
                        strict = strictUser,
                    )
                }
                config.hasTrackedHomeUsers -> {
                    // Never borrow an active managed Home user's token when entry UUID is blank.
                    val ownerUuid = config.ownerUserUuid.trim()
                    if (ownerUuid.isNotEmpty()) {
                        config.effectiveTokenForUser(userUuid = ownerUuid, strict = true)
                    } else {
                        ""
                    }
                }
                else -> config.serverAccessToken.trim().ifBlank { config.accountToken.trim() }
            }
            if (token.isBlank()) continue
            val syncRes = runSuspendCatching {
                val metadataRes = runSuspendCatching {
                    plexClient.fetchMetadataDetail(
                        baseUrl = baseUrl,
                        token = token,
                        clientIdentifier = config.clientIdentifier,
                        ratingKey = entry.ratingKey,
                        forceRefresh = true,
                    )
                }
                val existingServer = metadataRes.getOrElse { err ->
                    // Never flatten transient network/5xx errors into null and overwrite potentially newer server state.
                    throw err
                }
                if (existingServer == null) {
                    // Server returned 200 OK with empty metadata (item deleted on PMS): evict cleanly.
                    val syncedAt = nowEpochMs()
                    for (member in groupMembers) {
                        dao.markSyncedIfRevisionMatches(
                            profileId = member.profileId,
                            plexUserUuid = member.plexUserUuid,
                            serverMachineId = member.serverMachineId,
                            ratingKey = member.ratingKey,
                            expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                            syncedAtEpochMs = syncedAt,
                        )
                    }
                    return@runSuspendCatching true
                }
                val serverWatched = existingServer.isWatched
                val serverHasNewerPartialProgress = !entry.markedWatched &&
                    !serverWatched &&
                    existingServer.viewOffsetMs > entry.positionMs
                // Conflict-safe: never clear an existing watched state or overwrite newer server progress.
                if ((!entry.markedWatched && serverWatched) || serverHasNewerPartialProgress) {
                    val syncedAt = nowEpochMs()
                    for (member in groupMembers) {
                        dao.markSyncedIfRevisionMatches(
                            profileId = member.profileId,
                            plexUserUuid = member.plexUserUuid,
                            serverMachineId = member.serverMachineId,
                            ratingKey = member.ratingKey,
                            expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                            syncedAtEpochMs = syncedAt,
                        )
                    }
                    return@runSuspendCatching true
                }
                val sessionId = "outbox-${entry.profileId}-${entry.ratingKey}-${entry.updatedAtEpochMs}"
                plexClient.reportTimeline(
                    baseUrl = baseUrl,
                    token = token,
                    clientIdentifier = config.clientIdentifier,
                    sessionIdentifier = sessionId,
                    ratingKey = entry.ratingKey,
                    state = "stopped",
                    timeMs = entry.positionMs,
                    durationMs = entry.durationMs,
                    platform = deviceName,
                )
                val shouldScrobble = entry.markedWatched ||
                    (entry.durationMs > 0L && entry.positionMs >= (entry.durationMs * SCROBBLE_THRESHOLD_RATIO).toLong())
                if (shouldScrobble) {
                    plexClient.scrobble(
                        baseUrl = baseUrl,
                        token = token,
                        clientIdentifier = config.clientIdentifier,
                        ratingKey = entry.ratingKey,
                    )
                }
                val syncedAt = nowEpochMs()
                for (member in groupMembers) {
                    dao.markSyncedIfRevisionMatches(
                        profileId = member.profileId,
                        plexUserUuid = member.plexUserUuid,
                        serverMachineId = member.serverMachineId,
                        ratingKey = member.ratingKey,
                        expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                        syncedAtEpochMs = syncedAt,
                    )
                }
                true
            }
            syncRes.onSuccess { didFlush ->
                if (didFlush) flushedCount++
            }.onFailure { err ->
                if (isPermanentNotFoundError(err)) {
                    // Item permanently deleted on server (HTTP 404): evict instead of infinite poison-pill retry loop.
                    val evictedAt = nowEpochMs()
                    for (member in groupMembers) {
                        runSuspendCatching {
                            dao.markSyncedIfRevisionMatches(
                                profileId = member.profileId,
                                plexUserUuid = member.plexUserUuid,
                                serverMachineId = member.serverMachineId,
                                ratingKey = member.ratingKey,
                                expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                                syncedAtEpochMs = evictedAt,
                            )
                        }
                    }
                } else {
                    val errMsg = (err.message ?: err::class.simpleName ?: "Sync failed").take(240)
                    val now = nowEpochMs()
                    for (member in groupMembers) {
                        runSuspendCatching {
                            dao.recordAttemptFailureIfRevisionMatches(
                                profileId = member.profileId,
                                plexUserUuid = member.plexUserUuid,
                                serverMachineId = member.serverMachineId,
                                ratingKey = member.ratingKey,
                                expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                                lastError = errMsg,
                            )
                            if (member.retryCount + 1 >= MAX_RETRY_ATTEMPTS) {
                                dao.markSyncedIfRevisionMatches(
                                    profileId = member.profileId,
                                    plexUserUuid = member.plexUserUuid,
                                    serverMachineId = member.serverMachineId,
                                    ratingKey = member.ratingKey,
                                    expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                                    syncedAtEpochMs = now,
                                )
                            }
                        }
                    }
                }
            }
        }
        return flushedCount
    }

    private fun isPermanentNotFoundError(err: Throwable): Boolean {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is PlexHttpException && (cur.statusCode == 404 || cur.statusCode == 410)) {
                return true
            }
            val msg = cur.message.orEmpty()
            if ("(404)" in msg || "HTTP 404" in msg || "(410)" in msg || "HTTP 410" in msg) {
                return true
            }
            cur = cur.cause
        }
        return false
    }
}
