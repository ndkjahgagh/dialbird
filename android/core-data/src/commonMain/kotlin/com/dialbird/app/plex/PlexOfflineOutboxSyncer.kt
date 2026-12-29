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

    private data class OutboxTargetKey(
        val plexUserUuid: String,
        val serverMachineId: String,
        val ratingKey: String,
    )

    /** What the server already knows about an item. */
    private class ServerProgress(val watched: Boolean, val lastPlayedMs: Long, val positionMs: Long)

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
            tokenFor = { plexToken(config, it.plexUserUuid.trim()) },
            fetch = { entry, token ->
                plexClient.fetchMetadataDetail(baseUrl, token, config.clientIdentifier, entry.ratingKey, forceRefresh = true)
                    ?.let { ServerProgress(it.isWatched, it.lastViewedAt * 1000L, it.viewOffsetMs) }
            },
            send = { entry, token ->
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
                // The user's watched threshold was already applied when the row was queued.
                if (entry.markedWatched) plexClient.scrobble(baseUrl, token, config.clientIdentifier, entry.ratingKey)
            },
        )
    }

    /** Blank when [serverUrl] is not a server address. */
    fun jellyfinServerId(serverUrl: String): String =
        OfflineDownloadMetadataCodec.canonicalizeServerUrl(serverUrl).let { if (it.isEmpty()) "" else "jellyfin:$it" }

    suspend fun flushJellyfin(
        db: DialbirdDatabase,
        client: () -> JellyfinClient,
        config: JellyfinConfig,
        deviceName: String,
        nowEpochMs: () -> Long,
        shouldContinue: () -> Boolean = { true },
    ): Int {
        val serverId = jellyfinServerId(config.serverUrl)
        if (!config.isConfigured || serverId.isEmpty()) return 0
        return flush(
            db = db,
            targetServerId = serverId,
            nowEpochMs = nowEpochMs,
            shouldContinue = shouldContinue,
            tokenFor = { if (it.plexUserUuid.trim().equals(config.userId.trim(), ignoreCase = true)) config.accessToken else "" },
            fetch = { entry, _ ->
                client().fetchItemDetailAsync(config, entry.ratingKey, deviceName, forceRefresh = true)
                    .let { ServerProgress(it.played, it.lastPlayedEpochMs, it.resumePositionMs) }
            },
            send = { entry, _ ->
                if (entry.markedWatched) {
                    client().markPlayedAsync(config, entry.ratingKey, deviceName)
                } else {
                    client().reportPlaybackStoppedAsync(
                        config = config,
                        plan = JellyfinPlaybackPlan(entry.ratingKey, entry.ratingKey, playSessionId = "", directPlayUrl = ""),
                        positionMs = entry.positionMs,
                        isTranscoding = false,
                        deviceName = deviceName,
                    ).getOrThrow()
                }
            },
        )
    }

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
        tokenFor: (PlexOfflineProgressOutboxEntity) -> String,
        fetch: suspend (PlexOfflineProgressOutboxEntity, token: String) -> ServerProgress?,
        send: suspend (PlexOfflineProgressOutboxEntity, token: String) -> Unit,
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

        // Deduplicate per (plexUserUuid, serverMachineId, ratingKey) keeping the newest monotonic revision
        // A newer partial rewatch supersedes any older completion.
        val deduplicatedGroups = serverScoped
            .groupBy { OutboxTargetKey(it.plexUserUuid.trim(), it.serverMachineId.trim(), it.ratingKey.trim()) }
            .values
            .map { group ->
                val ordered = group.sortedBy { it.updatedAtEpochMs }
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
                dao.abandon(groupMembers)
                continue
            }
            val ownerKey = entry.plexUserUuid.trim()
            if (ownerKey in unauthorizedOwners) continue
            val token = tokenFor(entry)
            if (token.isBlank()) continue
            val failure = runSuspendCatching {
                // Transient network/5xx errors must not look like missing state and overwrite newer server progress.
                val server = fetch(entry, token)
                val serverWins = server == null || when {
                    // Both services can round playback activity to whole seconds.
                    server.lastPlayedMs > 0L -> server.lastPlayedMs / 1000L >= entry.updatedAtEpochMs / 1000L
                    entry.markedWatched -> false
                    else -> server.watched || server.positionMs > entry.positionMs
                }
                if (!serverWins) send(entry, token)
                val stillWatched = if (serverWins) server?.watched == true else entry.markedWatched
                if (!stillWatched && groupMembers.any { it.markedWatched }) {
                    // Suppress stale completion markers used by smart-download pruning.
                    dao.retireAllForItem(entry.plexUserUuid, entry.serverMachineId, entry.ratingKey,
                        entry.updatedAtEpochMs, nowEpochMs())
                } else {
                    dao.markSynced(groupMembers, nowEpochMs())
                }
                flushedCount++
                consecutiveServerErrors = 0
            }.exceptionOrNull() ?: continue
            val httpStatus = extractHttpStatus(failure)
            when {
                // Item permanently deleted on server (HTTP 404/410): evict instead of infinite poison-pill retry loop.
                isPermanentNotFoundError(failure) -> {
                    consecutiveServerErrors = 0
                    runSuspendCatching { dao.markSynced(groupMembers, nowEpochMs()) }
                }
                // H07: Offline/unreachable server or timeout must not burn retry budget or loop through remaining rows.
                isTransportFailure(failure) -> break
                isPermanentClientRejection(failure) -> {
                    consecutiveServerErrors = 0
                    val message = (failure.message ?: failure::class.simpleName ?: "Sync failed").take(240)
                    for (member in groupMembers) {
                        runSuspendCatching {
                            dao.recordAttemptFailureIfRevisionMatches(
                                profileId = member.profileId,
                                plexUserUuid = member.plexUserUuid,
                                serverMachineId = member.serverMachineId,
                                ratingKey = member.ratingKey,
                                expectedUpdatedAtEpochMs = member.updatedAtEpochMs,
                                lastError = message,
                            )
                        }
                    }
                    dao.abandon(groupMembers.filter { it.retryCount + 1 >= MAX_RETRY_ATTEMPTS })
                }
                // H07 & B-M12: Transient server/auth failures (401/403/429/5xx) keep the row pending without
                // burning retryCount; only age-based expiry (MAX_TRANSIENT_AGE_MS) evicts abandoned rows.
                // Short-circuit batch/owner to avoid hammering rate-limited, overloaded, or unauthorized servers.
                httpStatus == 401 || httpStatus == 403 -> {
                    consecutiveServerErrors = 0
                    if (entry.updatedAtEpochMs > 0L && nowEpochMs() - entry.updatedAtEpochMs >= MAX_TRANSIENT_AGE_MS) {
                        dao.abandon(groupMembers)
                    }
                    unauthorizedOwners.add(ownerKey)
                }
                httpStatus == 429 || httpStatus == 502 || httpStatus == 503 || httpStatus == 504 -> {
                    if (entry.updatedAtEpochMs > 0L && nowEpochMs() - entry.updatedAtEpochMs >= MAX_TRANSIENT_AGE_MS) {
                        dao.abandon(groupMembers)
                    }
                    break
                }
                httpStatus != null && httpStatus in 500..599 -> {
                    if (entry.updatedAtEpochMs > 0L && nowEpochMs() - entry.updatedAtEpochMs >= MAX_TRANSIENT_AGE_MS) {
                        dao.abandon(groupMembers)
                    }
                    if (++consecutiveServerErrors >= MAX_CONSECUTIVE_SERVER_ERRORS) break
                }
                entry.updatedAtEpochMs > 0L && nowEpochMs() - entry.updatedAtEpochMs >= MAX_TRANSIENT_AGE_MS ->
                    dao.abandon(groupMembers)
            }
        }
        return flushedCount
    }

    private suspend fun PlexOfflineProgressOutboxDao.markSynced(members: List<PlexOfflineProgressOutboxEntity>, atMs: Long) {
        for (it in members) {
            markSyncedIfRevisionMatches(it.profileId, it.plexUserUuid, it.serverMachineId, it.ratingKey, it.updatedAtEpochMs, atMs)
        }
    }

    private suspend fun PlexOfflineProgressOutboxDao.abandon(members: List<PlexOfflineProgressOutboxEntity>) {
        for (it in members) {
            runSuspendCatching {
                abandonIfRevisionMatches(it.profileId, it.plexUserUuid, it.serverMachineId, it.ratingKey, it.updatedAtEpochMs)
            }
        }
    }

    private fun extractHttpStatus(err: Throwable): Int? {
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
