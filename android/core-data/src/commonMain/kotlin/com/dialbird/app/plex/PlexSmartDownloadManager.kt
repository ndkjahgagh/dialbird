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
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.platformFileSystem
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.vod.ConcurrentDownloadCoordinator
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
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
    private val originalsOnly: Boolean = false,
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

    suspend fun reconcileInterruptedDownloads() {
        vodDownloadManager.reconcileInterruptedDownloads()
        transcodeDownloader.reconcileInterruptedDownloads()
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
        val serverMachineId = config.serverMachineId.trim()
        if (!config.isConfigured || baseUrl.isBlank() || serverMachineId.isEmpty() || config.homeSessionLocked || routeTier == PlexRouteTier.RELAY) {
            return SmartSyncResult()
        }
        val cleanBase = PlexClient.normalizeServerBaseUrl(baseUrl)
        val clientId = config.clientIdentifier.ifBlank { "dialbird" }
        val hasAnyToken = config.accountToken.isNotBlank() ||
            config.serverAccessToken.isNotBlank() ||
            config.homeUserTokens.values.any { it.isNotBlank() }
        if (!hasAnyToken) return SmartSyncResult()

        val allEnabledRules = syncMutex.withLock {
            db.plexDownloadRuleDao().getEnabled().filter { rule ->
                (rule.serverMachineId.isBlank() || rule.serverMachineId.trim() == serverMachineId) &&
                    (!originalsOnly || PlexDownloadMode.fromString(rule.downloadMode) == PlexDownloadMode.ORIGINAL)
            }
        }
        // A sync on a server with no rules has no authority over another server's files.
        if (allEnabledRules.isEmpty()) return SmartSyncResult()

        val normalizedDir = downloadsDir.normalized()
        fileSystem.createDirectories(normalizedDir)

        var totalPruned = 0
        var totalEnqueued = 0
        var skippedWifi = 0
        var skippedQuota = 0
        var stopAllRules = false

        val prefetchedEpisodesByRuleIdx = HashMap<Int, List<PlexMediaItem>>()
        val resolvedAuthByRuleIdx = HashMap<Int, Pair<String, String>>()
        val failedPass1RuleIdx = HashSet<Int>()

        // Pass 1 (B-H6): Prune watched/synced episodes across ALL enabled rules before downloading
        // under quota, preventing a 100% storage quota deadlock when an earlier rule triggers stopAllRules.
        for ((ruleIdx, rule) in allEnabledRules.withIndex()) {
            if (!shouldContinue()) break
            if (!rule.autoDeleteWatchedAndSynced) continue
            if (!isRuleCurrent(rule)) continue
            val resolvedAuth = resolveRuleAuth(
                config = config,
                rule = rule,
                serverMachineId = serverMachineId,
                profileTokenResolver = profileTokenResolver,
            ) ?: continue
            val (ruleToken, ruleUserUuid) = resolvedAuth
            if (ruleToken.isBlank()) continue
            resolvedAuthByRuleIdx[ruleIdx] = resolvedAuth

            val episodes = runSuspendCatching {
                fetchSortedShowEpisodes(cleanBase, ruleToken, clientId, rule.seriesRatingKey)
            }.getOrNull()
            if (episodes == null) {
                failedPass1RuleIdx.add(ruleIdx)
                continue
            }
            prefetchedEpisodesByRuleIdx[ruleIdx] = episodes
            if (!shouldContinue()) break

            val watchedKeys = episodes
                .filter { it.isWatched }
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

        // Pass 2: Evaluate keep windows and download under quota.
        for ((ruleIdx, rule) in allEnabledRules.withIndex()) {
            if (!shouldContinue() || stopAllRules) break
            if (ruleIdx in failedPass1RuleIdx) continue
            if (!isRuleCurrent(rule)) continue
            val resolvedAuth = resolvedAuthByRuleIdx[ruleIdx] ?: resolveRuleAuth(
                config = config,
                rule = rule,
                serverMachineId = serverMachineId,
                profileTokenResolver = profileTokenResolver,
            ) ?: continue
            val (ruleToken, ruleUserUuid) = resolvedAuth
            if (ruleToken.isBlank()) continue

            if (rule.wifiOnly && !isWifiConnected()) {
                skippedWifi++
                continue
            }

            val episodes = prefetchedEpisodesByRuleIdx[ruleIdx] ?: runSuspendCatching {
                fetchSortedShowEpisodes(cleanBase, ruleToken, clientId, rule.seriesRatingKey)
            }.getOrNull() ?: continue
            if (!shouldContinue()) break

            val outboxDao = db.plexOfflineProgressOutboxDao()
            val maxKeep = rule.keepNextUnwatchedCount.coerceIn(1, 50)
            val keepWindow = ArrayList<PlexMediaItem>(maxKeep)
            for (ep in episodes) {
                if (ep.isWatched) continue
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
                if (!shouldContinue() || !isRuleCurrent(rule)) break
                val baseId = VodDownloadManager.buildScopedPlexDownloadId(
                    profileId = rule.profileId,
                    serverMachineId = serverMachineId,
                    plexUserUuid = ruleUserUuid,
                    itemKind = "plex_episode",
                    ratingKey = ep.ratingKey,
                )
                val downloadId = if (mode == PlexDownloadMode.ORIGINAL) {
                    baseId
                } else {
                    VodDownloadManager.plexTranscodeDownloadId(rule.profileId, baseId, mode)
                }
                fun isBlockedRow(row: VodDownloadEntity): Boolean {
                    val isUserPaused = row.status == VodDownloadEntity.STATUS_PAUSED &&
                        row.errorDetail == VodDownloadManager.ERR_USER_PAUSED
                    return row.status in ACTIVE_OR_DONE_STATUSES || isUserPaused
                }
                val existingPrecheck = db.vodDownloadDao().getById(downloadId)
                if (existingPrecheck != null && isBlockedRow(existingPrecheck)) {
                    continue
                }
                val hasSiblingPrecheck = db.vodDownloadDao().findAllByItem("plex_episode", ep.ratingKey, rule.profileId).any { row ->
                    row.sourceId == "plex" &&
                        row.plexServerMachineId == serverMachineId &&
                        row.plexUserUuid == ruleUserUuid &&
                        isBlockedRow(row)
                }
                if (hasSiblingPrecheck) {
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

                val priorVersion = existingPrecheck?.let {
                    com.dialbird.app.vod.OfflineDownloadMetadataCodec.decode(it.markersJson).plexVersionKey
                }.orEmpty()
                if (priorVersion.isNotBlank() && priorVersion != VodDownloadManager.plexVersionKey(fullEp.primaryMedia)) continue

                var quotaBreak = false
                var wifiBreak = false
                var ruleStopped = false
                ConcurrentDownloadCoordinator.withClaim("${normalizedDir}|${downloadId}") {
                    val existing = db.vodDownloadDao().getById(downloadId)
                    // M73: Respect explicit user-initiated pause so smart sync does not immediately restart it.
                    if (existing != null && isBlockedRow(existing)) {
                        return@withClaim
                    }
                    val hasSibling = db.vodDownloadDao().findAllByItem("plex_episode", ep.ratingKey, rule.profileId).any { row ->
                        row.sourceId == "plex" &&
                            row.plexServerMachineId == serverMachineId &&
                            row.plexUserUuid == ruleUserUuid &&
                            isBlockedRow(row)
                    }
                    if (hasSibling) {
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
                        val target = existing?.let {
                                com.dialbird.app.vod.OfflineSidecarFetcher.rebasePathIntoDir(
                                    it.localPath, normalizedDir, fileSystem, checkPartSuffix = true,
                                )
                            }
                            val ownPaths = if (target == null) emptySet() else
                                setOf(target, "$target.part".toPath(), "$target.ckpt".toPath())
                            val usedBytes = VodDownloadManager.usedStorageBytes(fileSystem, normalizedDir, ownPaths)
                            stopAllRules = usedBytes >= maxStorageBytes && ownPaths.isEmpty()
                        val estimatedBytes = estimateDownloadBytes(fullEp, playablePart, mode)
                        val exceeds = usedBytes >= maxStorageBytes ||
                            (estimatedBytes > 0L && estimatedBytes > maxStorageBytes - usedBytes)
                        if (exceeds) {
                            skippedQuota++
                            quotaBreak = true
                            return@withClaim
                        }
                    }

                    val allowLan = when {
                        routeTier == PlexRouteTier.RELAY -> false
                        !routeTier.isRemote -> true
                        else -> cleanBase.toParsedHttpUrlOrNull()?.host?.let {
                            StreamUrlResolver.isPrivateLanHostString(it) || LanHostAddressPolicy.isTailscaleMagicDnsHost(it)
                        } == true
                    }
                    val headers = PlexClient.buildPlexHeaders(token = ruleToken, clientIdentifier = clientId)
                    val posterUrl = fullEp.thumb.takeIf { it.isNotBlank() }?.let { thumb ->
                        PlexClient.buildImageUrl(cleanBase, thumb, ruleToken)
                    }

                    if (!isRuleCurrent(rule)) {
                        ruleStopped = true
                        return@withClaim
                    }

                    onTransferStateChanged?.invoke(downloadId, fullEp.title)
                    val result = try {
                        transferWhileRuleEnabled(rule, downloadId) {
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
                        }
                    } finally {
                        onTransferStateChanged?.invoke(downloadId, null)
                    }
                    if (result == null) {
                        ruleStopped = true
                        return@withClaim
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
                if (quotaBreak || wifiBreak || ruleStopped) break
            }
        }

        return SmartSyncResult(
            prunedCount = totalPruned,
            enqueuedCount = totalEnqueued,
            skippedWifi = skippedWifi,
            skippedQuota = skippedQuota,
        )
    }

    private fun isMatchingCurrentRule(stored: PlexDownloadRuleEntity, rule: PlexDownloadRuleEntity): Boolean =
        stored.enabled &&
            stored.serverMachineId == rule.serverMachineId &&
            stored.seriesRatingKey == rule.seriesRatingKey &&
            stored.downloadMode == rule.downloadMode &&
            stored.wifiOnly == rule.wifiOnly &&
            stored.keepNextUnwatchedCount == rule.keepNextUnwatchedCount

    /** An edited rule also ends here. Saving it starts a new evaluation with the new settings. */
    private suspend fun isRuleCurrent(rule: PlexDownloadRuleEntity): Boolean {
        val stored = db.plexDownloadRuleDao()
            .getByKey(rule.profileId, rule.serverMachineId, rule.seriesRatingKey) ?: return false
        return isMatchingCurrentRule(stored, rule)
    }

    /**
     * Runs [transfer] and stops only it when [rule] is deleted, disabled, or edited (`wifiOnly`,
     * `downloadMode`, `keepNextUnwatchedCount`), so the evaluation can go on with the other rules.
     * Returns null when the rule stopped it.
     */
    private suspend fun transferWhileRuleEnabled(
        rule: PlexDownloadRuleEntity,
        downloadId: String,
        transfer: suspend () -> VodDownloadEntity,
    ): VodDownloadEntity? = coroutineScope {
        val stoppedByRule = CompletableDeferred<Unit>()
        val running = async { transfer() }
        val watcher = launch {
            db.plexDownloadRuleDao().observeForProfile(rule.profileId).first { rules ->
                rules.none { isMatchingCurrentRule(it, rule) }
            }
            stoppedByRule.complete(Unit)
            running.cancel()
        }
        try {
            running.await()
        } catch (c: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!stoppedByRule.isCompleted) throw c
            // Wait for running's NonCancellable cleanup to finish before reading/updating DAO.
            running.join()
            // Cancelling between enqueue and engine startup leaves the row QUEUED.
            val row = db.vodDownloadDao().getById(downloadId)
            if (row != null &&
                (row.status == VodDownloadEntity.STATUS_QUEUED || row.status == VodDownloadEntity.STATUS_DOWNLOADING)
            ) {
                db.vodDownloadDao().updateProgress(
                    downloadId = downloadId,
                    bytesDownloaded = row.bytesDownloaded,
                    totalBytes = row.totalBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = "",
                    updatedAtEpochMs = Clock.System.now().toEpochMilliseconds(),
                )
            }
            null
        } finally {
            watcher.cancel()
        }
    }

    private fun estimateDownloadBytes(
        item: PlexMediaItem,
        part: PlexMediaPart,
        mode: PlexDownloadMode,
    ): Long = PlexDownloadSizing.estimateDownloadBytes(
        item = item,
        part = part,
        mode = mode,
        conservativeFloorForRules = true,
    )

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
        // A profile-wide outbox flush is not a watched event for every server.
        if (profileId.isNullOrBlank() || serverMachineId?.isBlank() == true) return 0
        if (watchedRatingKeys.isEmpty() && (serverMachineId == null || plexUserUuid == null)) return 0
        val rules = db.plexDownloadRuleDao().getForProfile(profileId)
        // Legacy callers can supply explicit watched keys for a single known server only.
        val targetServer = serverMachineId?.trim()
            ?: rules.map { it.serverMachineId.trim() }.distinct().singleOrNull()?.takeIf { it.isNotEmpty() }
            ?: return 0
        val downloads = db.vodDownloadDao().getForProfile(profileId).filter { dl ->
            dl.sourceId == "plex" &&
                dl.status == VodDownloadEntity.STATUS_COMPLETED &&
                dl.itemKind == "plex_episode" &&
                (seriesRatingKey == null || dl.seriesId == seriesRatingKey) &&
                dl.plexServerMachineId == targetServer &&
                (plexUserUuid == null || dl.plexUserUuid == plexUserUuid)
        }

        if (downloads.isEmpty()) return 0
        if (plexUserUuid == null && downloads.map { it.plexUserUuid }.distinct().size > 1) return 0

        val smartOwnedMap = readSmartOwnedMap(downloadsDir, fileSystem) ?: return 0
        val manualIds = readManualDownloadIds(downloadsDir, fileSystem) ?: return 0
        val outboxDao = db.plexOfflineProgressOutboxDao()
        var deleted = 0
        for (dl in downloads) {
            if (dl.downloadId in manualIds) continue

            val series = dl.seriesId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val rule = rules.firstOrNull { it.seriesRatingKey == series && it.serverMachineId.trim() == targetServer }
                ?: rules.firstOrNull { it.seriesRatingKey == series && it.serverMachineId.isBlank() }
                ?: continue
            if (!rule.enabled || !rule.autoDeleteWatchedAndSynced) continue
            // Even a legacy rule must have recorded this server when it created the download.
            if (smartOwnedMap[dl.downloadId] != ruleOwnershipKey(rule, targetServer)) continue

            if (dl.itemId !in watchedRatingKeys) {
                // A fresh server listing wins over historical progress on a rewatch.
                if (serverAuthoritative || serverMachineId == null || plexUserUuid == null) continue
                val exact = outboxDao.getByKey(profileId, plexUserUuid, targetServer, dl.itemId)
                if (exact?.syncedAtEpochMs == null || !exact.markedWatched) continue
            }
            if (outboxDao.hasPendingForDownload(profileId, dl.plexUserUuid, targetServer, dl.itemId)) continue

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

        private fun inferRouteTier(baseUrl: String): PlexRouteTier {
            val parsed = baseUrl.toParsedHttpUrlOrNull() ?: return PlexRouteTier.WAN
            return PlexClient.classifyConnectionTier(uri = baseUrl, address = parsed.host, local = false)
        }
    }
}
