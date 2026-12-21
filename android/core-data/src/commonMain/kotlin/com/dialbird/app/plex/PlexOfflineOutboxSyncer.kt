package com.dialbird.app.plex

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException
import okio.IOException

/**
 * Conflict-safe replay of queued offline Plex playback progress and watched completions.
 * Shared between [com.dialbird.app.vm.PlexController] and background sync workers so neither
 * duplicates timeline/scrobble reconciliation logic.
 */
object PlexOfflineOutboxSyncer {
    private const val SCROBBLE_THRESHOLD_RATIO = 0.90
    private const val TARGETS_PER_FLUSH = 200
    const val MAX_RETRY_ATTEMPTS = 10
    const val MAX_TRANSIENT_AGE_MS = 30L * 24L * 60L * 60L * 1000L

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
        if (!config.isConfigured || config.homeSessionLocked || baseUrl.isBlank()) return 0
        val targetServerId = expectedServerMachineId.trim().ifBlank { config.serverMachineId.trim() }
        // Strict serverMachineId gate: never replay outbox actions without a verified target server ID.
        if (targetServerId.isEmpty()) return 0
        if (config.serverMachineId.isNotBlank() && targetServerId != config.serverMachineId.trim()) return 0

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

        val byOwner = deduplicatedGroups.groupBy { it.second.plexUserUuid }.values
        val roundRobin = sequence {
            for (index in 0 until perOwner) {
                for (batch in byOwner) yield(batch.getOrNull(index) ?: continue)
            }
        }
        var flushedCount = 0
        for ((groupMembers, entry) in roundRobin) {
            if (!shouldContinue()) break
            val checkNow = nowEpochMs()
            val expiredByAge = entry.updatedAtEpochMs > 0L && (checkNow - entry.updatedAtEpochMs) >= MAX_TRANSIENT_AGE_MS
            if (groupMembers.all { it.retryCount >= MAX_RETRY_ATTEMPTS } || expiredByAge) {
                for (member in groupMembers) {
                    runSuspendCatching {
                        dao.markSyncedIfRevisionMatches(
                            profileId = member.profileId,
                            plexUserUuid = member.plexUserUuid,
                            serverMachineId = member.serverMachineId,
                            ratingKey = member.ratingKey,
                            expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                            syncedAtEpochMs = checkNow,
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
                    deviceName = deviceName,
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
            var stopLoopOnTransportFailure = false
            syncRes.onSuccess { didFlush ->
                if (didFlush) flushedCount++
            }.onFailure { err ->
                when {
                    isPermanentNotFoundError(err) -> {
                        // Item permanently deleted on server (HTTP 404/410): evict instead of infinite poison-pill retry loop.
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
                    }
                    isTransportFailure(err) -> {
                        // H07: Offline/unreachable server or timeout must not burn retry budget or loop through remaining rows.
                        stopLoopOnTransportFailure = true
                    }
                    isPermanentClientRejection(err) -> {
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
                    else -> {
                        // H07: Transient server/auth failures (401/403/429/5xx) keep the row pending without
                        // burning retryCount; only age-based expiry (MAX_TRANSIENT_AGE_MS) evicts abandoned rows.
                        val now = nowEpochMs()
                        if (entry.updatedAtEpochMs > 0L && (now - entry.updatedAtEpochMs) >= MAX_TRANSIENT_AGE_MS) {
                            for (member in groupMembers) {
                                runSuspendCatching {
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
            if (stopLoopOnTransportFailure) break
        }
        return flushedCount
    }

    private fun extractPlexHttpStatus(err: Throwable): Int? {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is PlexHttpException) return cur.statusCode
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
        val code = extractPlexHttpStatus(err)
        return code == 404 || code == 410
    }

    private fun isPermanentClientRejection(err: Throwable): Boolean {
        val code = extractPlexHttpStatus(err)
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
        if (extractPlexHttpStatus(err) != null) return false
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
