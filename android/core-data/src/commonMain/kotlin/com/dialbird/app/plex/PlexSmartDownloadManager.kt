package com.dialbird.app.plex

import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.platformFileSystem
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.vod.ConcurrentDownloadCoordinator
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/**
 * Evaluates active [PlexDownloadRuleEntity] "Keep Next N Unwatched Episodes" smart rules and
 * safely prunes watched offline episodes ONLY after [PlexOfflineProgressOutboxDao] confirms
 * no pending unsynced progress row exists for `(profileId, plexServerMachineId, ratingKey)`.
 */
class PlexSmartDownloadManager(
    private val db: DialbirdDatabase,
    private val plexClient: PlexClient,
    private val downloadsDir: Path,
    private val fileSystem: FileSystem = platformFileSystem(),
    private val isWifiConnected: () -> Boolean = { true },
    private val maxStorageBytes: Long = 0L,
    private val vodDownloadManager: VodDownloadManager = VodDownloadManager(
        dao = db.vodDownloadDao(),
        downloadsDir = downloadsDir,
        fileSystem = fileSystem,
        httpClient = plexClient.httpClient,
        isWifiConnected = isWifiConnected,
        defaultMaxStorageBytes = maxStorageBytes,
    ),
    private val transcodeDownloader: PlexTranscodeDownloader = PlexTranscodeDownloader(
        dao = db.vodDownloadDao(),
        downloadsDir = downloadsDir,
        plexClient = plexClient,
        fileSystem = fileSystem,
        isWifiConnected = isWifiConnected,
        defaultMaxStorageBytes = maxStorageBytes,
    ),
) {
    private val syncMutex = Mutex()

    data class SmartSyncResult(
        val prunedCount: Int = 0,
        val enqueuedCount: Int = 0,
        val skippedWifi: Int = 0,
        val skippedQuota: Int = 0,
    )

    fun markManualDownload(downloadId: String) {
        markManualDownload(downloadsDir, downloadId, fileSystem)
    }

    fun markSmartOwnedDownload(downloadId: String, ruleKey: String) {
        markSmartOwnedDownload(downloadsDir, downloadId, ruleKey, fileSystem)
    }

    suspend fun evaluateAndSync(
        config: PlexConfig,
        baseUrl: String,
        routeTier: PlexRouteTier = inferRouteTier(baseUrl),
        shouldContinue: () -> Boolean = { true },
        profileTokenResolver: ((profileId: String, serverMachineId: String) -> Pair<String, String>?)? = null,
        isItemAllowed: (suspend (PlexDownloadRuleEntity, PlexMediaItem) -> Boolean)? = null,
        onTransferStateChanged: ((downloadId: String, activeTitle: String?) -> Unit)? = null,
    ): SmartSyncResult {
        if (!config.isConfigured || baseUrl.isBlank()) return SmartSyncResult()
        val cleanBase = PlexClient.normalizeServerBaseUrl(baseUrl)
        val clientId = config.clientIdentifier.ifBlank { "dialbird" }
        val hasAnyToken = config.accountToken.isNotBlank() ||
            config.serverAccessToken.isNotBlank() ||
            config.homeUserTokens.values.any { it.isNotBlank() }
        if (!hasAnyToken) return SmartSyncResult()

        val allEnabledRules = syncMutex.withLock {
            db.plexDownloadRuleDao().getEnabled().filter { rule ->
                rule.serverMachineId.isBlank() ||
                    config.serverMachineId.isBlank() ||
                    rule.serverMachineId == config.serverMachineId
            }
        }
        if (allEnabledRules.isEmpty()) {
            val pruned = syncMutex.withLock { pruneWatchedAndSyncedInternal() }
            return SmartSyncResult(prunedCount = pruned)
        }

        val normalizedDir = downloadsDir.normalized()
        fileSystem.createDirectories(normalizedDir)

        var totalPruned = 0
        var totalEnqueued = 0
        var skippedWifi = 0
        var skippedQuota = 0
        var stopAllRules = false

        for (rule in allEnabledRules) {
            if (!shouldContinue() || stopAllRules) break
            val serverMachineId = rule.serverMachineId.trim().ifBlank { config.serverMachineId.trim() }
            val resolvedAuth = resolveRuleAuth(
                config = config,
                rule = rule,
                serverMachineId = serverMachineId,
                profileTokenResolver = profileTokenResolver,
            ) ?: continue
            val (ruleToken, ruleUserUuid) = resolvedAuth
            if (ruleToken.isBlank()) continue

            // Short-circuit metered network fetches when auto-delete is disabled and Wi-Fi is required.
            if (!rule.autoDeleteWatchedAndSynced && rule.wifiOnly && !isWifiConnected()) {
                skippedWifi++
                continue
            }

            val episodes = runSuspendCatching {
                fetchSortedShowEpisodes(cleanBase, ruleToken, clientId, rule.seriesRatingKey)
            }.getOrNull() ?: continue

            if (rule.autoDeleteWatchedAndSynced) {
                val watchedKeys = episodes
                    .filter { it.viewCount > 0 || it.isWatched }
                    .mapTo(HashSet()) { it.ratingKey }
                totalPruned += syncMutex.withLock {
                    pruneWatchedAndSyncedInternal(
                        profileId = rule.profileId,
                        watchedRatingKeys = watchedKeys,
                        seriesRatingKey = rule.seriesRatingKey,
                        serverMachineId = serverMachineId,
                        plexUserUuid = ruleUserUuid,
                        serverAuthoritative = true,
                    )
                }
            }

            if (rule.wifiOnly && !isWifiConnected()) {
                skippedWifi++
                continue
            }

            val outboxDao = db.plexOfflineProgressOutboxDao()
            val maxKeep = rule.keepNextUnwatchedCount.coerceIn(1, 50)
            val keepWindow = ArrayList<PlexMediaItem>(maxKeep)
            for (ep in episodes) {
                if (ep.viewCount > 0 || ep.isWatched) continue
                val outbox = if (serverMachineId.isNotBlank()) {
                    outboxDao.getByKey(rule.profileId, ruleUserUuid, serverMachineId, ep.ratingKey)
                } else {
                    null
                }
                // M38: Only pending unsynced offline completions override server viewCount == 0.
                if (outbox?.takeIf { it.syncedAtEpochMs == null }?.markedWatched == true) continue
                keepWindow.add(ep)
                if (keepWindow.size >= maxKeep) break
            }
            val mode = PlexDownloadMode.fromString(rule.downloadMode)
            val ruleKey = ruleOwnershipKey(rule, serverMachineId)

            for (ep in keepWindow) {
                if (!shouldContinue()) break
                val downloadId = VodDownloadManager.buildScopedPlexDownloadId(
                    profileId = rule.profileId,
                    serverMachineId = serverMachineId,
                    plexUserUuid = ruleUserUuid,
                    itemKind = "plex_episode",
                    ratingKey = ep.ratingKey,
                )
                val existingPrecheck = db.vodDownloadDao().getById(downloadId)
                val userPausedPrecheck = existingPrecheck != null &&
                    existingPrecheck.status == VodDownloadEntity.STATUS_PAUSED &&
                    existingPrecheck.errorDetail == VodDownloadManager.ERR_USER_PAUSED
                if ((existingPrecheck != null && existingPrecheck.status in ACTIVE_OR_DONE_STATUSES) || userPausedPrecheck) {
                    continue
                }
                val fullEp = if (ep.primaryPart == null || ep.primaryPart?.streams.isNullOrEmpty()) {
                    runSuspendCatching {
                        plexClient.fetchMetadataDetail(
                            baseUrl = cleanBase,
                            token = ruleToken,
                            clientIdentifier = clientId,
                            ratingKey = ep.ratingKey,
                            forceRefresh = false,
                        )
                    }.getOrNull()?.let { fetched ->
                        val withMedia = if (fetched.media.isEmpty() && ep.media.isNotEmpty()) {
                            fetched.copy(media = ep.media)
                        } else {
                            fetched
                        }
                        val effRating = ParentalGate.effectiveItemRating(withMedia.contentRating, ep.contentRating)
                        val effSection = withMedia.librarySectionTitle.ifBlank { ep.librarySectionTitle }
                        if (withMedia.contentRating == effRating && withMedia.librarySectionTitle == effSection) {
                            withMedia
                        } else {
                            withMedia.copy(contentRating = effRating, librarySectionTitle = effSection)
                        }
                    } ?: ep
                } else {
                    ep
                }
                if (isItemAllowed != null && !isItemAllowed(rule, fullEp)) {
                    continue
                }

                var quotaBreak = false
                var wifiBreak = false
                ConcurrentDownloadCoordinator.withClaim("${normalizedDir}|${downloadId}") {
                    val existing = db.vodDownloadDao().getById(downloadId)
                    // M73: Respect explicit user-initiated pause so smart sync does not immediately restart it.
                    val isUserPaused = existing != null &&
                        existing.status == VodDownloadEntity.STATUS_PAUSED &&
                        existing.errorDetail == VodDownloadManager.ERR_USER_PAUSED
                    if ((existing != null && existing.status in ACTIVE_OR_DONE_STATUSES) || isUserPaused) {
                        return@withClaim
                    }
                    // P184: Re-check offline progress outbox under syncMutex so concurrent watched-prunes win.
                    if (serverMachineId.isNotBlank()) {
                        val watchedConcurrently = syncMutex.withLock {
                            outboxDao.getByKey(rule.profileId, ruleUserUuid, serverMachineId, ep.ratingKey)
                                ?.takeIf { it.syncedAtEpochMs == null }
                                ?.markedWatched == true
                        }
                        if (watchedConcurrently) return@withClaim
                    }

                    // M84: Skip multi-part split Plex items rather than downloading only part 1.
                    if ((fullEp.primaryMedia?.parts?.size ?: 0) > 1) return@withClaim
                    val playablePart = fullEp.primaryPart ?: return@withClaim

                    if (maxStorageBytes > 0L) {
                        val usedBytes = VodDownloadManager.usedStorageBytes(fileSystem, normalizedDir)
                        val estimatedBytes = estimateDownloadBytes(fullEp, playablePart, mode)
                        val exceeds = usedBytes >= maxStorageBytes ||
                            (estimatedBytes > 0L && usedBytes + estimatedBytes > maxStorageBytes)
                        if (exceeds) {
                            skippedQuota++
                            quotaBreak = true
                            return@withClaim
                        }
                    }

                    val allowLan = routeTier != PlexRouteTier.WAN ||
                        (cleanBase.toParsedHttpUrlOrNull()?.host?.let(StreamUrlResolver::isPrivateLanHostString) == true)
                    val headers = PlexClient.buildPlexHeaders(token = ruleToken, clientIdentifier = clientId)
                    val posterUrl = fullEp.thumb.takeIf { it.isNotBlank() }?.let { thumb ->
                        PlexClient.buildImageUrl(cleanBase, thumb, ruleToken)
                    }

                    onTransferStateChanged?.invoke(downloadId, fullEp.title)
                    val result = try {
                        if (mode == PlexDownloadMode.ORIGINAL) {
                            val streamUrl = PlexClient.buildDirectFileUrl(cleanBase, playablePart.key, token = "", download = true)
                            vodDownloadManager.enqueuePlexOriginal(
                                downloadId = downloadId,
                                profileId = rule.profileId,
                                item = fullEp,
                                baseUrl = cleanBase,
                                token = ruleToken,
                                streamRefOverride = streamUrl,
                                plexServerMachineId = serverMachineId,
                                plexUserUuid = ruleUserUuid,
                            )
                            markSmartOwnedIfNotManual(downloadsDir, downloadId, ruleKey, fileSystem)
                            val req = com.dialbird.app.data.config.ResolvedPlaybackRequest(
                                url = streamUrl,
                                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                                headers = headers,
                                allowPrivateLan = allowLan,
                            )
                            vodDownloadManager.download(
                                downloadId = downloadId,
                                request = req,
                                wifiOnly = rule.wifiOnly,
                                maxStorageBytes = maxStorageBytes,
                                posterDownloadUrl = posterUrl,
                                posterHeaders = headers,
                                posterAllowPrivateLan = allowLan,
                            )
                        } else {
                            val configForRule = if (ruleUserUuid.isBlank() && config.activeHomeUserUuid.isNotBlank()) {
                                config.copy(activeHomeUserUuid = "")
                            } else {
                                config
                            }
                            transcodeDownloader.enqueue(
                                downloadId = downloadId,
                                profileId = rule.profileId,
                                item = fullEp,
                                mode = mode,
                                baseUrl = cleanBase,
                                token = ruleToken,
                                plexServerMachineId = serverMachineId,
                                plexUserUuid = ruleUserUuid,
                                effectiveSection = fullEp.librarySectionTitle.takeIf { it.isNotBlank() },
                                effectiveRating = fullEp.contentRating.takeIf { it.isNotBlank() },
                            )
                            markSmartOwnedIfNotManual(downloadsDir, downloadId, ruleKey, fileSystem)
                            transcodeDownloader.downloadTranscoded(
                                downloadId = downloadId,
                                item = fullEp,
                                mode = mode,
                                config = configForRule,
                                baseUrl = cleanBase,
                                routeTier = routeTier,
                                userUuid = ruleUserUuid.takeIf { it.isNotBlank() },
                                wifiOnly = rule.wifiOnly,
                                maxStorageBytes = maxStorageBytes,
                                tokenOverride = ruleToken,
                            )
                        }
                    } finally {
                        onTransferStateChanged?.invoke(downloadId, null)
                    }

                    when (result.status) {
                        VodDownloadEntity.STATUS_COMPLETED -> totalEnqueued++
                        VodDownloadEntity.STATUS_FAILED -> {
                            if (result.errorDetail == VodDownloadManager.ERR_QUOTA_EXCEEDED) {
                                skippedQuota++
                                quotaBreak = true
                            }
                        }
                        VodDownloadEntity.STATUS_PAUSED -> {
                            if (result.errorDetail == VodDownloadManager.ERR_WIFI_REQUIRED) {
                                skippedWifi++
                                wifiBreak = true
                            }
                        }
                    }
                }
                if (quotaBreak || wifiBreak) {
                    stopAllRules = true
                    break
                }
            }
        }

        return SmartSyncResult(
            prunedCount = totalPruned,
            enqueuedCount = totalEnqueued,
            skippedWifi = skippedWifi,
            skippedQuota = skippedQuota,
        )
    }

    private fun estimateDownloadBytes(
        item: PlexMediaItem,
        part: PlexMediaPart,
        mode: PlexDownloadMode,
    ): Long {
        if (mode == PlexDownloadMode.ORIGINAL) return part.sizeBytes.coerceAtLeast(0L)
        val durMs = item.durationMs.takeIf { it > 0L } ?: part.durationMs
        if (durMs <= 0L || mode.bitrateKbps <= 0) return 0L
        // Conservative 80% floor of (durationMs * bitrateKbps / 8) so clearly over-quota transcodes
        // are skipped without spinning up a server QSV session while allowing borderline fits.
        return ((durMs * mode.bitrateKbps.toLong()) / 8L) * 4L / 5L
    }

    private suspend fun resolveRuleAuth(
        config: PlexConfig,
        rule: PlexDownloadRuleEntity,
        serverMachineId: String,
        profileTokenResolver: ((profileId: String, serverMachineId: String) -> Pair<String, String>?)?,
    ): Pair<String, String>? {
        if (profileTokenResolver != null) {
            return profileTokenResolver(rule.profileId, serverMachineId)
                ?.takeIf { it.first.isNotBlank() }
        }
        val profile = db.userProfileDao().getById(rule.profileId)
        if (profile == null) {
            // Skip orphaned rules whose profile was deleted. Allow implicit default profile only on
            // unseeded databases where no profile rows have been created yet.
            if (rule.profileId != UserProfileEntity.DEFAULT_ID) return null
            if (db.userProfileDao().count() > 0) return null
        }
        val homeUuid = profile?.plexHomeUserUuid?.trim().orEmpty()
        if (homeUuid.isNotEmpty()) {
            val token = config.effectiveTokenForUser(homeUuid, strict = true)
            return if (token.isNotBlank()) token to homeUuid else null
        }
        val activeUuid = config.activeHomeUserUuid.trim()
        if (activeUuid.isEmpty()) {
            if (config.hasTrackedHomeUsers) return null
            val token = config.serverAccessToken.trim().ifBlank { config.accountToken.trim() }
            return if (token.isNotBlank()) token to "" else null
        }
        val ownerUuid = config.ownerUserUuid.trim()
        if (ownerUuid.isNotEmpty() && activeUuid.equals(ownerUuid, ignoreCase = true)) {
            val token = config.serverAccessToken.trim().ifBlank { config.accountToken.trim() }
            return if (token.isNotBlank()) token to ownerUuid else null
        }
        // Unbound default profile on an unseeded DB while no Home users are tracked.
        if (profile == null && !config.hasTrackedHomeUsers && rule.profileId == UserProfileEntity.DEFAULT_ID) {
            val token = config.effectiveTokenForUser()
            return if (token.isNotBlank()) token to activeUuid else null
        }
        return null
    }

    /**
     * Deletes completed smart-managed Plex episode downloads covered by an enabled auto-delete
     * rule ONLY once [PlexOfflineProgressOutboxDao] confirms no pending unsynced entry exists
     * for `(profileId, plexServerMachineId, ratingKey)`.
     * Never deletes movies (`plex_movie`), manual downloads, or downloads on other servers.
     */
    suspend fun pruneWatchedAndSynced(
        profileId: String? = null,
        watchedRatingKeys: Set<String> = emptySet(),
        seriesRatingKey: String? = null,
        serverMachineId: String? = null,
        plexUserUuid: String? = null,
        serverAuthoritative: Boolean = false,
    ): Int = syncMutex.withLock {
        pruneWatchedAndSyncedInternal(
            profileId = profileId,
            watchedRatingKeys = watchedRatingKeys,
            seriesRatingKey = seriesRatingKey,
            serverMachineId = serverMachineId,
            plexUserUuid = plexUserUuid,
            serverAuthoritative = serverAuthoritative,
        )
    }

    private suspend fun pruneWatchedAndSyncedInternal(
        profileId: String? = null,
        watchedRatingKeys: Set<String> = emptySet(),
        seriesRatingKey: String? = null,
        serverMachineId: String? = null,
        plexUserUuid: String? = null,
        serverAuthoritative: Boolean = false,
    ): Int {
        val allRules = if (profileId != null) {
            db.plexDownloadRuleDao().getForProfile(profileId)
        } else {
            db.plexDownloadRuleDao().getEnabled()
        }
        val autoDeleteRules = allRules.filter { it.enabled && it.autoDeleteWatchedAndSynced }
        if (autoDeleteRules.isEmpty()) return 0

        val downloads = (if (profileId != null) {
            db.vodDownloadDao().getForProfile(profileId)
        } else {
            db.vodDownloadDao().getAll()
        }).filter { dl ->
            dl.sourceId == "plex" &&
                dl.status == VodDownloadEntity.STATUS_COMPLETED &&
                dl.itemKind == "plex_episode" &&
                (seriesRatingKey == null || dl.seriesId == seriesRatingKey) &&
                (serverMachineId == null ||
                    (serverMachineId.isNotBlank() && dl.plexServerMachineId == serverMachineId) ||
                    (serverMachineId.isBlank() && dl.plexServerMachineId.isBlank())) &&
                (plexUserUuid.isNullOrBlank() || dl.plexUserUuid == plexUserUuid)
        }

        if (downloads.isEmpty()) return 0

        val smartOwnedMap = readSmartOwnedMap(downloadsDir, fileSystem) ?: return 0
        val manualIds = readManualDownloadIds(downloadsDir, fileSystem) ?: return 0
        val outboxDao = db.plexOfflineProgressOutboxDao()
        val pending = outboxDao.getPending()
        var deleted = 0
        for (dl in downloads) {
            if (dl.downloadId in manualIds) continue

            val seriesRule = allRules.firstOrNull { rule ->
                ruleMatchesDownload(rule, dl, smartOwnedMap, fallbackServerMachineId = serverMachineId.orEmpty())
            }
            if (seriesRule != null && (!seriesRule.enabled || !seriesRule.autoDeleteWatchedAndSynced)) {
                continue
            }
            val matchedAutoDeleteRule = autoDeleteRules.firstOrNull { rule ->
                ruleMatchesDownload(rule, dl, smartOwnedMap, fallbackServerMachineId = serverMachineId.orEmpty())
            } ?: continue

            val ownedValue = smartOwnedMap[dl.downloadId]
            val expectedResolvedKey = ruleOwnershipKey(matchedAutoDeleteRule, dl.plexServerMachineId)
            val expectedLegacyKey = ruleOwnershipKey(matchedAutoDeleteRule, "")
            val isSmartOwned = ownedValue == expectedResolvedKey ||
                (matchedAutoDeleteRule.serverMachineId.isBlank() && ownedValue == expectedLegacyKey)
            if (!isSmartOwned) continue

            val serverId = dl.plexServerMachineId
            val exactOutbox = if (serverId.isNotBlank() || dl.plexUserUuid.isNotBlank()) {
                outboxDao.getByKey(
                    profileId = dl.profileId,
                    plexUserUuid = dl.plexUserUuid,
                    serverMachineId = dl.plexServerMachineId,
                    ratingKey = dl.itemId,
                )
            } else {
                null
            }
            if (exactOutbox != null && exactOutbox.syncedAtEpochMs == null) continue
            val hasPending = pending.any {
                it.profileId == dl.profileId &&
                    it.serverMachineId == dl.plexServerMachineId &&
                    (dl.plexUserUuid.isBlank() || it.plexUserUuid.isBlank() || it.plexUserUuid == dl.plexUserUuid) &&
                    it.ratingKey == dl.itemId
            }
            if (hasPending) continue

            // M38: When evaluating against a fresh server episode listing, trust server watchedRatingKeys
            // rather than historical synced outbox rows (prevents download-then-delete loop on rewatch).
            val isWatched = if (serverAuthoritative) {
                dl.itemId in watchedRatingKeys
            } else {
                dl.itemId in watchedRatingKeys || exactOutbox?.markedWatched == true
            }
            if (!isWatched) continue

            if (!vodDownloadManager.cancel(dl.downloadId, deleteRecord = true)) continue
            removeSmartOwnedDownload(downloadsDir, dl.downloadId, fileSystem)
            deleted++
        }
        return deleted
    }

    private suspend fun fetchSortedShowEpisodes(
        baseUrl: String,
        token: String,
        clientId: String,
        seriesRatingKey: String,
    ): List<PlexMediaItem> {
        val allLeaves = runSuspendCatching {
            plexClient.fetchAllLeaves(
                baseUrl = baseUrl,
                token = token,
                clientIdentifier = clientId,
                ratingKey = seriesRatingKey,
            ).filter { it.type.equals("episode", ignoreCase = true) }
        }.getOrNull().orEmpty()

        val episodes = if (allLeaves.isNotEmpty()) {
            allLeaves.filter { (it.parentIndex ?: -1) != 0 }.ifEmpty { allLeaves }
        } else {
            val children = plexClient.fetchChildren(
                baseUrl = baseUrl,
                token = token,
                clientIdentifier = clientId,
                ratingKey = seriesRatingKey,
            )
            val seasons = children.filter { it.type.equals("season", ignoreCase = true) }
            if (seasons.isNotEmpty()) {
                val regularSeasons = seasons.filter { (it.index ?: -1) != 0 }.ifEmpty { seasons }
                    .sortedBy { it.index ?: Int.MAX_VALUE }
                buildList {
                    for (season in regularSeasons) {
                        val seasonEps = plexClient.fetchChildren(
                            baseUrl = baseUrl,
                            token = token,
                            clientIdentifier = clientId,
                            ratingKey = season.ratingKey,
                        ).filter { it.type.equals("episode", ignoreCase = true) }.map { ep ->
                            val effRating = ParentalGate.effectiveItemRating(ep.contentRating, season.contentRating)
                            val effSection = ep.librarySectionTitle.ifBlank { season.librarySectionTitle }
                            if (ep.contentRating == effRating && ep.librarySectionTitle == effSection) {
                                ep
                            } else {
                                ep.copy(contentRating = effRating, librarySectionTitle = effSection)
                            }
                        }
                        addAll(seasonEps)
                    }
                }
            } else {
                children.filter { it.type.equals("episode", ignoreCase = true) }
            }
        }
        val hydratedEpisodes = if (episodes.any { it.contentRating.isBlank() || it.librarySectionTitle.isBlank() }) {
            val showMeta = runSuspendCatching {
                plexClient.fetchMetadataDetail(
                    baseUrl = baseUrl,
                    token = token,
                    clientIdentifier = clientId,
                    ratingKey = seriesRatingKey,
                    forceRefresh = false,
                )
            }.getOrNull()
            if (showMeta != null && (showMeta.contentRating.isNotBlank() || showMeta.librarySectionTitle.isNotBlank())) {
                episodes.map { ep ->
                    val effRating = ParentalGate.effectiveItemRating(ep.contentRating, showMeta.contentRating)
                    val effSection = ep.librarySectionTitle.ifBlank { showMeta.librarySectionTitle }
                    if (ep.contentRating == effRating && ep.librarySectionTitle == effSection) {
                        ep
                    } else {
                        ep.copy(contentRating = effRating, librarySectionTitle = effSection)
                    }
                }
            } else {
                episodes
            }
        } else {
            episodes
        }
        return hydratedEpisodes.sortedWith(
            compareBy<PlexMediaItem>(
                { it.parentIndex ?: Int.MAX_VALUE },
                { it.index ?: Int.MAX_VALUE },
                { it.ratingKey },
            ),
        )
    }

    companion object {
        private const val SMART_OWNED_FILE = ".plex_smart_owned.json"
        private const val SMART_MANUAL_FILE = ".plex_smart_manual.json"
        private val ownershipLock = SynchronizedObject()
        private val ownershipJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private inline fun <T> withOwnershipLock(
            normalizedDir: Path,
            crossinline block: () -> T,
        ): T = SmbRecordingStorage.withProcessShareLock(
            lockKey = "plex-smart-ownership:${normalizedDir}",
            fallback = { runLocked -> synchronized(ownershipLock) { runLocked() } },
            block = { block() },
        )

        private val ACTIVE_OR_DONE_STATUSES = setOf(
            VodDownloadEntity.STATUS_COMPLETED,
            VodDownloadEntity.STATUS_DOWNLOADING,
            VodDownloadEntity.STATUS_QUEUED,
        )

        fun ruleOwnershipKey(
            rule: PlexDownloadRuleEntity,
            resolvedServerMachineId: String = rule.serverMachineId,
        ): String {
            val normalizedServer = rule.serverMachineId.trim().ifBlank { resolvedServerMachineId.trim() }
            return "${rule.profileId}|$normalizedServer|${rule.seriesRatingKey}"
        }

        fun markManualDownload(
            downloadsDir: Path,
            downloadId: String,
            fileSystem: FileSystem = platformFileSystem(),
        ) {
            val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrNull() ?: return
            val normalizedDir = downloadsDir.normalized()
            runCatching { fileSystem.createDirectories(normalizedDir) }
            withOwnershipLock(normalizedDir) {
                val manual = readManualDownloadIdsLocked(normalizedDir, fileSystem)?.toMutableSet()
                if (manual != null && manual.add(cleanId)) {
                    writeJsonLocked(normalizedDir / SMART_MANUAL_FILE, ownershipJson.encodeToString(manual.toList()), fileSystem)
                }
                val owned = readSmartOwnedMapLocked(normalizedDir, fileSystem)?.toMutableMap()
                if (owned != null && owned.remove(cleanId) != null) {
                    writeJsonLocked(normalizedDir / SMART_OWNED_FILE, ownershipJson.encodeToString(owned), fileSystem)
                }
            }
        }

        fun markSmartOwnedDownload(
            downloadsDir: Path,
            downloadId: String,
            ruleKey: String,
            fileSystem: FileSystem = platformFileSystem(),
        ) {
            val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrNull() ?: return
            val normalizedDir = downloadsDir.normalized()
            runCatching { fileSystem.createDirectories(normalizedDir) }
            withOwnershipLock(normalizedDir) {
                val manual = readManualDownloadIdsLocked(normalizedDir, fileSystem)?.toMutableSet()
                if (manual != null && manual.remove(cleanId)) {
                    writeJsonLocked(normalizedDir / SMART_MANUAL_FILE, ownershipJson.encodeToString(manual.toList()), fileSystem)
                }
                val owned = readSmartOwnedMapLocked(normalizedDir, fileSystem)?.toMutableMap()
                if (owned != null && owned[cleanId] != ruleKey) {
                    owned[cleanId] = ruleKey
                    writeJsonLocked(normalizedDir / SMART_OWNED_FILE, ownershipJson.encodeToString(owned), fileSystem)
                }
            }
        }

        fun markSmartOwnedEpisodeIfNotManual(
            downloadsDir: Path,
            downloadId: String,
            rule: PlexDownloadRuleEntity,
            fileSystem: FileSystem = platformFileSystem(),
        ) {
            markSmartOwnedIfNotManual(
                downloadsDir = downloadsDir,
                downloadId = downloadId,
                ruleKey = ruleOwnershipKey(rule),
                fileSystem = fileSystem,
            )
        }

        private fun markSmartOwnedIfNotManual(
            downloadsDir: Path,
            downloadId: String,
            ruleKey: String,
            fileSystem: FileSystem,
        ) {
            val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrNull() ?: return
            val normalizedDir = downloadsDir.normalized()
            withOwnershipLock(normalizedDir) {
                val manual = readManualDownloadIdsLocked(normalizedDir, fileSystem) ?: return@withOwnershipLock
                if (cleanId in manual) return@withOwnershipLock
                val owned = readSmartOwnedMapLocked(normalizedDir, fileSystem)?.toMutableMap() ?: return@withOwnershipLock
                if (owned[cleanId] != ruleKey) {
                    runCatching { fileSystem.createDirectories(normalizedDir) }
                    owned[cleanId] = ruleKey
                    writeJsonLocked(normalizedDir / SMART_OWNED_FILE, ownershipJson.encodeToString(owned), fileSystem)
                }
            }
        }

        private fun removeSmartOwnedDownload(
            downloadsDir: Path,
            downloadId: String,
            fileSystem: FileSystem,
        ) {
            val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrNull() ?: return
            val normalizedDir = downloadsDir.normalized()
            withOwnershipLock(normalizedDir) {
                val owned = readSmartOwnedMapLocked(normalizedDir, fileSystem)?.toMutableMap() ?: return@withOwnershipLock
                if (owned.remove(cleanId) != null) {
                    writeJsonLocked(normalizedDir / SMART_OWNED_FILE, ownershipJson.encodeToString(owned), fileSystem)
                }
            }
        }

        private fun readSmartOwnedMap(downloadsDir: Path, fileSystem: FileSystem): Map<String, String>? {
            val normalizedDir = downloadsDir.normalized()
            return withOwnershipLock(normalizedDir) { readSmartOwnedMapLocked(normalizedDir, fileSystem) }
        }

        private fun readManualDownloadIds(downloadsDir: Path, fileSystem: FileSystem): Set<String>? {
            val normalizedDir = downloadsDir.normalized()
            return withOwnershipLock(normalizedDir) { readManualDownloadIdsLocked(normalizedDir, fileSystem) }
        }

        private fun readSmartOwnedMapLocked(normalizedDir: Path, fileSystem: FileSystem): Map<String, String>? {
            val path = normalizedDir / SMART_OWNED_FILE
            if (!fileSystem.exists(path)) return emptyMap()
            return runCatching {
                val raw = fileSystem.read(path) { readUtf8() }
                ownershipJson.decodeFromString<Map<String, String>>(raw)
            }.getOrNull()
        }

        private fun readManualDownloadIdsLocked(normalizedDir: Path, fileSystem: FileSystem): Set<String>? {
            val path = normalizedDir / SMART_MANUAL_FILE
            if (!fileSystem.exists(path)) return emptySet()
            return runCatching {
                val raw = fileSystem.read(path) { readUtf8() }
                ownershipJson.decodeFromString<List<String>>(raw).toHashSet()
            }.getOrNull()
        }

        private fun writeJsonLocked(targetPath: Path, content: String, fileSystem: FileSystem) {
            runCatching {
                val tmpPath = "${targetPath}.tmp".toPath()
                fileSystem.write(tmpPath) { writeUtf8(content) }
                fileSystem.atomicMove(tmpPath, targetPath)
            }.onFailure {
                runCatching { fileSystem.write(targetPath) { writeUtf8(content) } }
            }
        }

        private fun ruleMatchesDownload(
            rule: PlexDownloadRuleEntity,
            dl: VodDownloadEntity,
            smartOwnedMap: Map<String, String>,
            fallbackServerMachineId: String = "",
        ): Boolean {
            if (rule.profileId != dl.profileId) return false
            val dlSeries = dl.seriesId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            if (rule.seriesRatingKey != dlSeries) return false
            val ruleServer = rule.serverMachineId.trim()
            val dlServer = dl.plexServerMachineId.trim()
            if (ruleServer.isNotEmpty() && dlServer.isNotEmpty()) {
                return ruleServer == dlServer
            }
            if (ruleServer.isEmpty() && dlServer.isNotEmpty()) {
                val fallback = fallbackServerMachineId.trim()
                if (fallback.isNotEmpty() && dlServer != fallback) return false
                val ownedValue = smartOwnedMap[dl.downloadId] ?: return false
                return ownedValue == ruleOwnershipKey(rule, dlServer) ||
                    ownedValue == ruleOwnershipKey(rule, "")
            }
            if (ruleServer.isNotEmpty()) return false
            return smartOwnedMap[dl.downloadId] == ruleOwnershipKey(rule, "")
        }

        private fun inferRouteTier(baseUrl: String): PlexRouteTier {
            val parsed = baseUrl.toParsedHttpUrlOrNull() ?: return PlexRouteTier.WAN
            return PlexClient.classifyConnectionTier(uri = baseUrl, address = parsed.host, local = false)
        }
    }
}
