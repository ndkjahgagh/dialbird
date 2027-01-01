package com.dialbird.app.vod

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.platformFileSystem
import com.dialbird.app.data.platformFreeSpaceReserveBytes
import com.dialbird.app.data.platformIoDispatcher
import com.dialbird.app.data.platformUsableSpaceBytes
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.toOfflineSidecarSubtitles
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaVersion
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath

/**
 * Resumable HTTP Range downloader for offline VOD items (IPTV movies/episodes, Jellyfin, and Plex).
 * Coordinates queueing, Room persistence, process-wide pause/cancel/claim locking via
 * [ConcurrentDownloadCoordinator], HTTP range transfers via [HttpRangeTransferEngine], and strict
 * same-origin Plex sidecar/poster fetching & error redaction via [OfflineSidecarFetcher].
 */
class VodDownloadManager(
    private val dao: VodDownloadDao,
    private val downloadsDir: Path,
    private val fileSystem: FileSystem = platformFileSystem(),
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val secretProvider: SourceSecretProvider? = null,
    private val ioDispatcher: CoroutineDispatcher = platformIoDispatcher,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    internal val streamOpener: (suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse)? = null,
    private val isWifiConnected: () -> Boolean = { true },
    private val defaultMaxStorageBytes: Long = 0L,
    private val authHeadersResolver: (suspend (VodDownloadEntity) -> Map<String, String>)? = null,
    private val maxConcurrentPerIptvHost: Int = DEFAULT_MAX_CONCURRENT_PER_IPTV_HOST,
    private val minHostRequestIntervalMs: Long = DEFAULT_MIN_HOST_INTERVAL_MS,
    private val baseRateLimitBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val maxRateLimitRetries: Int = DEFAULT_MAX_RATE_LIMIT_RETRIES,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val maxStorageBytesProvider: (() -> Long)? = null,
    private val usableSpaceBytesProvider: (Path) -> Long = { path ->
        if (fileSystem === FileSystem.SYSTEM) platformUsableSpaceBytes(path) else -1L
    },
    private val freeSpaceReserveBytes: Long = platformFreeSpaceReserveBytes(),
) {
    private val transferEngine = HttpRangeTransferEngine(
        dao = dao,
        fileSystem = fileSystem,
        httpClient = httpClient,
        nowMs = nowMs,
        streamOpener = streamOpener,
        isWifiConnected = isWifiConnected,
        maxConcurrentPerIptvHost = maxConcurrentPerIptvHost,
        minHostRequestIntervalMs = minHostRequestIntervalMs,
        baseRateLimitBackoffMs = baseRateLimitBackoffMs,
        maxRateLimitRetries = maxRateLimitRetries,
        delayFn = delayFn,
        usableSpaceBytesProvider = usableSpaceBytesProvider,
        freeSpaceReserveBytes = freeSpaceReserveBytes,
    )
    private val pendingPosterHeadersLock = SynchronizedObject()
    private val pendingPosterHeaders = BoundedLruCache<String, Map<String, String>>(16, 64)

    private fun transferKey(cleanId: String): String = "${downloadsDir.normalized()}|$cleanId"

    internal fun hostThrottleCountForTest(): Int = transferEngine.hostThrottleCountForTest()

    fun resolveSafeTargetPath(downloadId: String, title: String, containerExt: String = "mp4"): Path {
        val safeBase = sanitizeDownloadFileName(downloadId, title, containerExt)
        val normalizedDir = downloadsDir.normalized()
        val candidate = (normalizedDir / safeBase).normalized()
        require(candidate.parent == normalizedDir) { "Resolved VOD download path escaped downloads directory" }
        return candidate
    }

    fun resolveSafeSiblingPath(downloadId: String, suffix: String, ext: String): Path =
        resolveSafeSiblingPath(downloadsDir, downloadId, suffix, ext)

    fun partPathFor(targetPath: Path): Path = "${targetPath}.part".toPath()

    fun checkpointPathFor(targetPath: Path): Path = "${targetPath}.ckpt".toPath()

    suspend fun enqueue(
        downloadId: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
        sourceId: String,
        itemKind: String,
        itemId: String,
        seriesId: String? = null,
        seasonNumber: Int = 0,
        episodeNumber: Int = 0,
        title: String,
        subtitle: String = "",
        posterUrl: String = "",
        streamRef: String,
        containerExt: String = "mp4",
        downloadMode: String = PlexDownloadMode.ORIGINAL.name,
        subtitleSidecarsJson: String = "[]",
        markersJson: String = "[]",
        plexServerMachineId: String = "",
        plexUserUuid: String = "",
    ): VodDownloadEntity {
        val owner = profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
        val requestedId = sanitizeIdComponent(downloadId)
        val cleanId = if (itemKind.startsWith("iptv_") &&
            requestedId == buildScopedIptvDownloadId(owner, sourceId, itemKind, itemId)
        ) {
            // Older rows may own this numeric ID even when their original item ID
            // or profile differs. Short IDs are also used verbatim in filenames.
            val sameItem = dao.findAllByItem(itemKind, itemId, owner)
            val candidates = if (requestedId == iptvIdentityKey(owner, sourceId, itemKind, itemId)) sameItem
                else sameItem + listOfNotNull(dao.findDownloadIdIgnoringCase(requestedId))
            resolveIptvDownloadId(owner, sourceId, itemKind, itemId, candidates)
        } else {
            requestedId
        }
        val normalizedDir = downloadsDir.normalized()
        val key = transferKey(cleanId)
        return ConcurrentDownloadCoordinator.withClaim(key) {
            val existing = dao.getById(cleanId)
            var reusableExistingPath: Path? = null
            if (existing != null) {
                // Check ownership before reusing a completed file, resuming a partial or
                // deleting a checkpoint. Old sanitized IDs can represent unrelated items.
                require(existing.profileId == owner && existing.sourceId == sourceId &&
                    existing.itemKind == itemKind && existing.itemId == itemId &&
                    existing.plexServerMachineId == plexServerMachineId && existing.plexUserUuid == plexUserUuid
                ) { "Download ID belongs to a different item" }
                if (sourceId == "plex") {
                    val prior = OfflineDownloadMetadataCodec.decode(existing.markersJson).plexVersionKey
                    require(prior.isEmpty() || prior == OfflineDownloadMetadataCodec.decode(markersJson).plexVersionKey) {
                        ERR_PLEX_VERSION_MISSING
                    }
                }
                DownloadPromotion.recover(dao, fileSystem, normalizedDir, existing, nowMs())?.let { return@withClaim it }
                val (rebasedExisting, existingPath) = OfflineSidecarFetcher.rebaseEntryIfNeeded(
                    entry = existing,
                    normalizedDir = normalizedDir,
                    fileSystem = fileSystem,
                )
                val existingCompletedValid = rebasedExisting.status == VodDownloadEntity.STATUS_COMPLETED &&
                    existingPath != null &&
                    existingPath.parent == normalizedDir &&
                    fileSystem.exists(existingPath)
                val liveDownloading = rebasedExisting.status == VodDownloadEntity.STATUS_DOWNLOADING &&
                    ConcurrentDownloadCoordinator.hasActiveTransfer(key)
                if (existingCompletedValid || liveDownloading) {
                    if (rebasedExisting != existing) {
                        dao.upsert(rebasedExisting)
                    }
                    return@withClaim rebasedExisting
                }
                if (existingPath != null && existingPath.parent == normalizedDir) {
                    reusableExistingPath = existingPath
                }
            }
            val desiredTargetPath = resolveSafeTargetPath(cleanId, title, containerExt)
            val desiredExt = desiredTargetPath.name.substringAfterLast('.', "").lowercase()
            val existingExt = reusableExistingPath?.name?.substringAfterLast('.', "")?.lowercase().orEmpty()
            // M26: Reuse existing non-completed targetPath on title rename so .part/.ckpt are never orphaned.
            val targetPath = if (reusableExistingPath != null && desiredExt == existingExt) {
                reusableExistingPath
            } else {
                if (reusableExistingPath != null && reusableExistingPath != desiredTargetPath) {
                    runCatching { fileSystem.delete(partPathFor(reusableExistingPath), mustExist = false) }
                    runCatching { fileSystem.delete(checkpointPathFor(reusableExistingPath), mustExist = false) }
                    if (existing != null) {
                        OfflineSidecarFetcher.deleteLocalSidecarsAndPoster(existing, normalizedDir, fileSystem)
                    }
                }
                desiredTargetPath
            }
            val partPath = partPathFor(targetPath)
            val partSize = if (fileSystem.exists(partPath)) (fileSystem.metadata(partPath).size ?: 0L) else 0L
            val trimmedStreamRef = streamRef.trim()
            val strippedStreamRef = if (StreamFieldCipher.isSealed(trimmedStreamRef)) {
                trimmedStreamRef
            } else {
                stripAuthFromUrl(trimmedStreamRef)
            }
            val strippedPoster = stripAuthFromUrl(posterUrl)
            val safePoster = if (isPathInsideDir(posterUrl, normalizedDir)) {
                posterUrl.trim()
            } else if ((sourceId == "jellyfin" || sourceId == "plex") &&
                strippedPoster.isNotEmpty() &&
                StreamUrlResolver.isSafeHttpUrl(strippedPoster) &&
                isStrictSameOrigin(strippedPoster, strippedStreamRef)
            ) {
                strippedPoster
            } else {
                StreamUrlResolver.sanitizePublicLogoUrl(strippedPoster)
            }
            val storageKey = secretProvider?.getSecrets(sourceId)?.streamStorageKey?.trim().orEmpty()
            val safeStreamRef = if (strippedStreamRef.isNotEmpty() &&
                !StreamFieldCipher.isSealed(strippedStreamRef) &&
                storageKey.isNotEmpty()
            ) {
                // Fail CLOSED: never persist plaintext streamRef into Room when sealing fails.
                val sealed = try {
                    StreamFieldCipher(storageKey).seal(strippedStreamRef)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    throw IOException("Failed to seal offline download stream reference", t)
                }
                check(StreamFieldCipher.isSealed(sealed)) {
                    "StreamFieldCipher returned unsealed download stream reference"
                }
                sealed
            } else {
                strippedStreamRef
            }
            val safeSidecarsJson = sanitizeSubtitleSidecarsJson(subtitleSidecarsJson.ifBlank { "[]" })
            val entity = VodDownloadEntity(
                downloadId = cleanId,
                profileId = owner,
                sourceId = sourceId,
                itemKind = itemKind,
                itemId = itemId,
                seriesId = seriesId,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                title = title,
                subtitle = subtitle,
                posterUrl = safePoster,
                streamRef = safeStreamRef,
                localPath = targetPath.toString(),
                bytesDownloaded = partSize,
                totalBytes = existing?.totalBytes ?: -1L,
                status = VodDownloadEntity.STATUS_QUEUED,
                errorDetail = "",
                updatedAtEpochMs = nowMs(),
                downloadMode = downloadMode.ifBlank { PlexDownloadMode.ORIGINAL.name },
                subtitleSidecarsJson = safeSidecarsJson,
                markersJson = markersJson.ifBlank { "[]" },
                plexServerMachineId = plexServerMachineId,
                plexUserUuid = plexUserUuid,
            )
            dao.upsert(entity)
            entity
        }
    }

    suspend fun enqueuePlexOriginal(
        downloadId: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
        item: PlexMediaItem,
        baseUrl: String = "",
        token: String = "",
        streamRefOverride: String = "",
        subtitleSidecarsJson: String = "[]",
        markersJson: String = "[]",
        plexServerMachineId: String = "",
        plexUserUuid: String = "",
    ): VodDownloadEntity {
        val isEpisode = item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()
        val itemKind = if (isEpisode) "plex_episode" else "plex_movie"
        val title = if (item.grandparentTitle.isNotBlank() && item.parentIndex != null && item.index != null) {
            "${item.grandparentTitle} · S${item.parentIndex}E${item.index} · ${item.title}"
        } else {
            item.title
        }
        val part = item.primaryPart
        val containerExt = part?.container?.ifBlank { "mp4" } ?: "mp4"
        // Persist token-free references in Room; auth tokens/headers are attached dynamically at download time.
        val resolvedStreamRef = when {
            streamRefOverride.isNotBlank() -> stripAuthFromUrl(streamRefOverride)
            baseUrl.isNotBlank() && part != null && part.key.isNotBlank() ->
                stripAuthFromUrl(
                    PlexClient.buildDirectFileUrl(
                        baseUrl = baseUrl,
                        partKey = part.key,
                        token = token.ifBlank { "tmp" },
                        download = true,
                    ),
                )
            else -> part?.key.orEmpty()
        }
        val resolvedSidecarsJson = if (subtitleSidecarsJson.trim().let { it.isEmpty() || it == "[]" } &&
            part != null &&
            baseUrl.isNotBlank()
        ) {
            val sidecars = part.toOfflineSidecarSubtitles(baseUrl = baseUrl, token = "")
            runCatching { OfflineSidecarFetcher.plexJson.encodeToString(sidecars) }.getOrDefault("[]")
        } else {
            sanitizeSubtitleSidecarsJson(subtitleSidecarsJson.ifBlank { "[]" })
        }
        val decodedSidecars = OfflineSidecarCodec.decode(resolvedSidecarsJson)
        val initialFailedCount = decodedSidecars.count { it.isFailed || it.isUnavailableForDownload }
        val initialHasFailedMandatory = OfflineSidecarCodec.missingMandatorySubtitles(decodedSidecars).isNotEmpty()
        val resolvedMarkersJson = OfflineDownloadMetadataCodec.encode(
            markersJsonOrEmpty = markersJson,
            markers = item.markers,
            plexVersionKey = plexVersionKey(item.primaryMedia),
            contentRating = item.contentRating,
            ratingKnown = true,
            serverIdentity = plexServerMachineId,
            userIdentity = plexUserUuid,
            hasFailedMandatorySidecars = initialHasFailedMandatory,
            failedSidecarCount = initialFailedCount,
        )
        return enqueue(
            downloadId = downloadId,
            profileId = profileId,
            sourceId = "plex",
            itemKind = itemKind,
            itemId = item.ratingKey,
            seriesId = item.grandparentRatingKey.takeIf { it.isNotBlank() },
            seasonNumber = item.parentIndex ?: 0,
            episodeNumber = item.index ?: 0,
            title = title,
            subtitle = item.librarySectionTitle,
            posterUrl = "",
            streamRef = resolvedStreamRef,
            containerExt = containerExt,
            downloadMode = PlexDownloadMode.ORIGINAL.name,
            subtitleSidecarsJson = resolvedSidecarsJson,
            markersJson = resolvedMarkersJson,
            plexServerMachineId = plexServerMachineId,
            plexUserUuid = plexUserUuid,
        )
    }

    suspend fun enqueueJellyfinDownload(
        downloadId: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
        item: JellyfinItem,
        serverUrl: String = "",
        userId: String = "",
        streamRefOverride: String = "",
        containerExt: String = "mp4",
        posterUrl: String = "",
        subtitleSidecarsJson: String = "[]",
        markersJson: String = "[]",
        jellyfinServerId: String = "",
        posterHeaders: Map<String, String> = emptyMap(),
    ): VodDownloadEntity {
        val isEpisode = item.seriesId.isNotBlank() || item.type.equals("Episode", ignoreCase = true)
        val itemKind = if (isEpisode) "jellyfin_episode" else "jellyfin_movie"
        val title = if (item.seriesName.isNotBlank() && item.seasonNumber != null && item.episodeNumber != null) {
            "${item.seriesName} · S${item.seasonNumber}E${item.episodeNumber} · ${item.name}"
        } else {
            item.name
        }
        // Persist token-free /Items/{id}/Download references in Room; auth tokens/headers are attached dynamically at download time.
        val rawRef = when {
            streamRefOverride.isNotBlank() -> streamRefOverride
            serverUrl.isNotBlank() -> JellyfinClient.buildItemDownloadUrl(serverUrl, item.id)
            else -> ""
        }
        val safeStreamRef = stripAuthFromUrl(rawRef)
        val safePoster = stripAuthFromUrl(posterUrl)
        val safeSidecarsJson = sanitizeSubtitleSidecarsJson(subtitleSidecarsJson.ifBlank { "[]" })
        val decodedSidecars = OfflineSidecarCodec.decode(safeSidecarsJson)
        val initialFailedCount = decodedSidecars.count { it.isFailed || it.isUnavailableForDownload }
        val initialHasFailedMandatory = OfflineSidecarCodec.missingMandatorySubtitles(decodedSidecars).isNotEmpty()
        val metadataEnvelope = OfflineDownloadMetadataCodec.encode(
            markersJsonOrEmpty = markersJson.ifBlank { "[]" },
            contentRating = item.officialRating,
            ratingKnown = true,
            serverIdentity = OfflineDownloadMetadataCodec.canonicalizeServerUrl(serverUrl),
            userIdentity = userId.trim(),
            jellyfinServerId = jellyfinServerId.trim(),
            hasFailedMandatorySidecars = initialHasFailedMandatory,
            failedSidecarCount = initialFailedCount,
        )
        val enqueued = enqueue(
            downloadId = downloadId,
            profileId = profileId,
            sourceId = "jellyfin",
            itemKind = itemKind,
            itemId = item.id,
            seriesId = item.seriesId.takeIf { it.isNotBlank() },
            seasonNumber = item.seasonNumber ?: 0,
            episodeNumber = item.episodeNumber ?: 0,
            title = title,
            subtitle = item.libraryViewName,
            posterUrl = safePoster,
            streamRef = safeStreamRef,
            containerExt = containerExt.ifBlank { "mp4" },
            subtitleSidecarsJson = safeSidecarsJson,
            markersJson = metadataEnvelope,
        )
        if (posterHeaders.isNotEmpty()) {
            synchronized(pendingPosterHeadersLock) {
                pendingPosterHeaders[enqueued.downloadId] = posterHeaders.toMap()
            }
        }
        return enqueued
    }

    fun rebaseEntry(entry: VodDownloadEntity): Pair<VodDownloadEntity, Path?> =
        OfflineSidecarFetcher.rebaseEntryIfNeeded(entry, downloadsDir.normalized(), fileSystem)

    fun mediaFileExists(localPath: String): Boolean =
        runCatching { fileSystem.metadataOrNull(localPath.toPath())?.isRegularFile == true }.getOrDefault(false)

    suspend fun download(
        downloadId: String,
        request: ResolvedPlaybackRequest? = null,
        wifiOnly: Boolean = false,
        maxStorageBytes: Long = maxStorageBytesProvider?.invoke() ?: defaultMaxStorageBytes,
        posterDownloadUrl: String? = null,
        posterHeaders: Map<String, String> = emptyMap(),
        posterAllowPrivateLan: Boolean = false,
    ): VodDownloadEntity {
        val cleanId = sanitizeIdComponent(downloadId)
        val key = transferKey(cleanId)
        val startEpoch = ConcurrentDownloadCoordinator.currentControlEpoch(key)
        return withContext(ioDispatcher) {
            dao.getById(cleanId)
                ?: throw IllegalArgumentException("Unknown VOD download id: $cleanId")
            val normalizedDir = downloadsDir.normalized()
            ConcurrentDownloadCoordinator.withClaim(key) {
                val rawFreshEntry = dao.getById(cleanId)
                    ?: throw CancellationException("VOD download record missing: $cleanId")
                DownloadPromotion.recover(dao, fileSystem, normalizedDir, rawFreshEntry, nowMs())?.let { return@withClaim it }
                val (freshEntry, rebasedPath) = OfflineSidecarFetcher.rebaseEntryForDownload(
                    entry = rawFreshEntry,
                    normalizedDir = normalizedDir,
                    fileSystem = fileSystem,
                )
                if (rebasedPath != null && freshEntry != rawFreshEntry) {
                    dao.upsert(freshEntry)
                }
                val freshTargetPath = rebasedPath ?: freshEntry.localPath.toPath().normalized()
                require(freshTargetPath.parent == normalizedDir) { "Download target outside downloads directory" }
                if (freshEntry.status == VodDownloadEntity.STATUS_COMPLETED && fileSystem.exists(freshTargetPath)) {
                    return@withClaim freshEntry
                }
                val transferEntry = if (freshEntry.sourceId == "plex" && request != null) {
                    freshEntry.copy(
                        subtitleSidecarsJson = OfflineSidecarFetcher.rebasePlexSidecarsOntoRequest(
                            freshEntry.subtitleSidecarsJson,
                            request.url,
                        ),
                    )
                } else {
                    freshEntry
                }
                val secrets = secretProvider?.getSecrets(freshEntry.sourceId) ?: SourceSecrets()
                val effectivePosterHeaders = if (posterHeaders.isNotEmpty()) {
                    posterHeaders
                } else {
                    synchronized(pendingPosterHeadersLock) { pendingPosterHeaders[cleanId] }.orEmpty()
                }
                val preExtraTokens = collectPreResolutionSensitiveTokens(freshEntry, request, effectivePosterHeaders)
                val result = transferEngine.executeClaimedDownload(
                    cleanId = cleanId,
                    transferKey = key,
                    entry = transferEntry,
                    normalizedDir = normalizedDir,
                    targetPath = freshTargetPath,
                    partPath = partPathFor(freshTargetPath),
                    ckptPath = checkpointPathFor(freshTargetPath),
                    startEpoch = startEpoch,
                    secrets = secrets,
                    preResolutionExtraTokens = preExtraTokens,
                    resolveRequest = { resolveEffectiveRequest(freshEntry, secrets, request) },
                    wifiOnly = wifiOnly,
                    maxStorageBytes = maxStorageBytes,
                    posterDownloadUrl = posterDownloadUrl,
                    posterHeaders = effectivePosterHeaders,
                    posterAllowPrivateLan = posterAllowPrivateLan,
                )
                if (result.status == VodDownloadEntity.STATUS_COMPLETED ||
                    result.status == VodDownloadEntity.STATUS_CANCELLED
                ) {
                    synchronized(pendingPosterHeadersLock) { pendingPosterHeaders.remove(cleanId) }
                }
                result
            }
        }
    }

    /**
     * Detach the current response synchronously when the device revokes a viewing lease.
     * Closing the returned handle on IO cannot cancel a later retry with the same download ID.
     */
    fun detachPreemptedTransfer(downloadId: String): (() -> Unit)? {
        val cleanId = sanitizeIdComponent(downloadId)
        val response = ConcurrentDownloadCoordinator.detachActiveResponseForPreemption(transferKey(cleanId))
            ?: return null
        return { runCatching { response.close() }; Unit }
    }

    suspend fun pause(downloadId: String, userInitiated: Boolean = false) {
        val cleanId = sanitizeIdComponent(downloadId)
        val key = transferKey(cleanId)
        val signal = ConcurrentDownloadCoordinator.requestPause(key)
        try {
            runCatching { signal.responseToClose?.close() }
            val jobToCancel = signal.jobToCancel
            if (jobToCancel != null && jobToCancel !== currentCoroutineContext()[Job]) {
                jobToCancel.cancelAndJoin()
            } else {
                jobToCancel?.cancel()
            }
            ConcurrentDownloadCoordinator.withClaim(key) {
                if (ConcurrentDownloadCoordinator.isCancelRequested(key)) return@withClaim
                val entry = dao.getById(cleanId)
                if (entry != null &&
                    entry.status != VodDownloadEntity.STATUS_COMPLETED &&
                    entry.status != VodDownloadEntity.STATUS_CANCELLED
                ) {
                    dao.updateProgress(
                        downloadId = cleanId,
                        bytesDownloaded = entry.bytesDownloaded,
                        totalBytes = entry.totalBytes,
                        status = VodDownloadEntity.STATUS_PAUSED,
                        errorDetail = if (userInitiated) ERR_USER_PAUSED else "",
                        updatedAtEpochMs = nowMs(),
                    )
                }
            }
        } finally {
            ConcurrentDownloadCoordinator.finishPauseRequest(key)
        }
    }

    /**
     * M154: Reconcile stale DOWNLOADING/QUEUED rows left behind by process death (LMK, crash, force-stop).
     */
    suspend fun directoryUsageBytes(): Long = withContext(ioDispatcher) {
        usedStorageBytes(fileSystem, downloadsDir.normalized())
    }

    suspend fun reconcileInterruptedDownloads(): Int = withContext(ioDispatcher) {
        val normalizedDir = downloadsDir.normalized()
        var reconciled = 0
        for (row in dao.getAll()) {
            if (row.status != VodDownloadEntity.STATUS_DOWNLOADING &&
                row.status != VodDownloadEntity.STATUS_QUEUED
            ) {
                continue
            }
            if (row.sourceId == "plex" && row.downloadMode != PlexDownloadMode.ORIGINAL.name) continue
            val cleanId = runCatching { sanitizeIdComponent(row.downloadId) }.getOrNull() ?: continue
            val key = transferKey(cleanId)
            if (ConcurrentDownloadCoordinator.hasActiveTransfer(key) || ConcurrentDownloadCoordinator.isClaimed(key)) continue
            ConcurrentDownloadCoordinator.withClaim(key) {
                if (ConcurrentDownloadCoordinator.hasActiveTransfer(key)) return@withClaim
                val fresh = dao.getById(cleanId) ?: return@withClaim
                if (fresh.status != VodDownloadEntity.STATUS_DOWNLOADING &&
                    fresh.status != VodDownloadEntity.STATUS_QUEUED
                ) {
                    return@withClaim
                }
                if (DownloadPromotion.recover(dao, fileSystem, normalizedDir, fresh, nowMs()) != null) {
                    reconciled++
                    return@withClaim
                }
                val targetPath = OfflineSidecarFetcher.rebasePathIntoDir(
                    rawPath = fresh.localPath,
                    normalizedDir = normalizedDir,
                    fileSystem = fileSystem,
                    checkPartSuffix = true,
                )
                val partBytes = if (targetPath != null && targetPath.parent == normalizedDir) {
                    fileSystem.metadataOrNull(partPathFor(targetPath))?.size?.coerceAtLeast(0L) ?: 0L
                } else {
                    0L
                }
                dao.updateProgress(
                    downloadId = cleanId,
                    bytesDownloaded = partBytes,
                    totalBytes = fresh.totalBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )
                reconciled++
            }
        }
        reconciled
    }

    suspend fun resume(
        downloadId: String,
        request: ResolvedPlaybackRequest? = null,
        wifiOnly: Boolean = false,
        maxStorageBytes: Long = maxStorageBytesProvider?.invoke() ?: defaultMaxStorageBytes,
        posterDownloadUrl: String? = null,
        posterHeaders: Map<String, String> = emptyMap(),
        posterAllowPrivateLan: Boolean = false,
    ): VodDownloadEntity =
        download(downloadId, request, wifiOnly, maxStorageBytes, posterDownloadUrl, posterHeaders, posterAllowPrivateLan)

    /** False means storage refused deletion. Keep the row so the user can retry. */
    suspend fun cancel(downloadId: String, deleteRecord: Boolean = false): Boolean {
        val cleanId = sanitizeIdComponent(downloadId)
        val key = transferKey(cleanId)
        val signal = ConcurrentDownloadCoordinator.requestCancel(key)
        try {
            runCatching { signal.responseToClose?.close() }
            val jobToCancel = signal.jobToCancel
            if (jobToCancel != null && jobToCancel !== currentCoroutineContext()[Job]) {
                jobToCancel.cancelAndJoin()
            } else {
                jobToCancel?.cancel()
            }
            val normalizedDir = downloadsDir.normalized()
            return ConcurrentDownloadCoordinator.withClaim(key) {
                synchronized(pendingPosterHeadersLock) { pendingPosterHeaders.remove(cleanId) }
                val entry = dao.getById(cleanId)
                if (entry != null) {
                    if (!deleteMediaFiles(entry, normalizedDir, fileSystem)) return@withClaim false
                    OfflineSidecarFetcher.deleteLocalSidecarsAndPoster(entry, normalizedDir, fileSystem)
                    if (deleteRecord) {
                        dao.deleteById(cleanId)
                    } else {
                        dao.updateProgress(
                            downloadId = cleanId,
                            bytesDownloaded = 0L,
                            totalBytes = entry.totalBytes,
                            status = VodDownloadEntity.STATUS_CANCELLED,
                            errorDetail = "",
                            updatedAtEpochMs = nowMs(),
                        )
                    }
                }
                true
            }
        } finally {
            ConcurrentDownloadCoordinator.finishCancelRequest(key)
        }
    }

    private fun collectPreResolutionSensitiveTokens(
        entry: VodDownloadEntity,
        request: ResolvedPlaybackRequest?,
        posterHeaders: Map<String, String>,
    ): List<String> {
        val tokens = LinkedHashSet<String>()
        tokens.addAll(OfflineSidecarFetcher.extractSensitiveTokensFromHeaders(request?.headers, posterHeaders))
        if (entry.sourceId == "plex") {
            val plexCfg = runCatching { (secretProvider as? PlexSecretStore)?.getPlexConfig() }.getOrNull()
            if (plexCfg != null) {
                plexCfg.accountToken.trim().takeIf { it.length >= 3 }?.let(tokens::add)
                plexCfg.serverAccessToken.trim().takeIf { it.length >= 3 }?.let(tokens::add)
                val userUuid = entry.plexUserUuid.takeIf { it.isNotBlank() }
                plexCfg.effectiveTokenForUser(
                    userUuid = userUuid,
                    strict = plexCfg.hasTrackedHomeUsers || userUuid != null,
                ).trim().takeIf { it.length >= 3 }?.let(tokens::add)
            }
        } else if (entry.sourceId == "jellyfin") {
            val jfCfg = runCatching { (secretProvider as? JellyfinSecretStore)?.getJellyfinConfig() }.getOrNull()
            jfCfg?.accessToken?.trim()?.takeIf { it.length >= 3 }?.let(tokens::add)
        }
        return tokens.toList()
    }

    private suspend fun resolveEffectiveRequest(
        entry: VodDownloadEntity,
        secrets: SourceSecrets,
        request: ResolvedPlaybackRequest?,
    ): ResolvedPlaybackRequest {
        if (entry.itemKind == CATCHUP && (request == null || request.drmConfig != null)) {
            throw IOException("Catch-up requires fresh authorization")
        }
        val baseReq = (request ?: resolveRequestForEntry(entry, secrets)).materializeAsync()
        val resolverHeaders = if (request != null) authHeadersResolver?.invoke(entry).orEmpty() else emptyMap()
        if (resolverHeaders.isEmpty()) {
            return baseReq
        }
        val merged = LinkedHashMap<String, String>(baseReq.headers)
        HttpRangeTransferEngine.putMissingHeadersCaseInsensitive(merged, resolverHeaders)
        return baseReq.copy(headers = merged)
    }

    private suspend fun resolveRequestForEntry(entry: VodDownloadEntity, secrets: SourceSecrets): ResolvedPlaybackRequest {
        val jfCfg = if (entry.sourceId == "jellyfin") (secretProvider as? JellyfinSecretStore)?.getJellyfinConfig() else null
        val rawRef = if (entry.sourceId == "jellyfin" && entry.streamRef.isBlank() && jfCfg != null && jfCfg.serverUrl.isNotBlank() && entry.itemId.isNotBlank()) {
            JellyfinClient.buildItemDownloadUrl(jfCfg.serverUrl, entry.itemId)
        } else {
            entry.streamRef
        }
        val url = StreamUrlResolver.resolveStreamRef(rawRef, secrets, useBackupDns = true)
        val parsed = url.toParsedHttpUrlOrNull()
        val isPinnedPlexLan = entry.sourceId == "plex" && parsed != null &&
            LanArtworkOriginPolicy.pinnedLanOriginFor(
                parsed.host,
                parsed.port,
                LanArtworkOriginPolicy.configuredLanOrigins(),
            ) != null
        val plexCfg = if (entry.sourceId == "plex") (secretProvider as? PlexSecretStore)?.getPlexConfig() else null
        val plexBaseUrls = if (plexCfg != null) {
            (plexCfg.lanBaseUrls + plexCfg.tailscaleBaseUrls + plexCfg.wanBaseUrls)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
        val isLanOrTailscaleHost = parsed != null &&
            (StreamUrlResolver.isPrivateLanHostString(parsed.host) || LanHostAddressPolicy.isTailscaleMagicDnsHost(parsed.host))
        val matchesConfiguredPlexLan = isLanOrTailscaleHost &&
            plexBaseUrls.any { isStrictSameOrigin(url, it) }

        val matchesConfiguredJfLan = isLanOrTailscaleHost &&
            jfCfg != null &&
            jfCfg.serverUrl.isNotBlank() &&
            IptvHttpSecurity.isTrustedJellyfinAuthOriginUrl(url, jfCfg.serverUrl)

        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(secrets) ||
            isPinnedPlexLan ||
            matchesConfiguredPlexLan ||
            matchesConfiguredJfLan
        val urlSafe = if (allowLan) StreamUrlResolver.isSafeHttpUrl(url) else StreamUrlResolver.isPublicNonLanHttpUrl(url)
        if (!urlSafe) {
            throw IOException("Blocked unsafe VOD download URL")
        }

        val headers = LinkedHashMap<String, String>(StreamUrlResolver.safeCustomHeadersForUrl(url, secrets))
        if (entry.sourceId == "plex" && plexCfg != null) {
            val userUuid = entry.plexUserUuid.takeIf { it.isNotBlank() }
            val plexToken = plexCfg.effectiveTokenForUser(
                userUuid = userUuid,
                strict = plexCfg.hasTrackedHomeUsers || userUuid != null,
            )
            if (plexToken.isNotBlank() && plexBaseUrls.any { isStrictSameOrigin(url, it) }) {
                HttpRangeTransferEngine.putHeaderCaseInsensitive(headers, "X-Plex-Token", plexToken)
            }
        } else if (entry.sourceId == "jellyfin" && jfCfg != null) {
            if (jfCfg.accessToken.isNotBlank() &&
                jfCfg.serverUrl.isNotBlank() &&
                IptvHttpSecurity.isTrustedJellyfinAuthOriginUrl(url, jfCfg.serverUrl)
            ) {
                HttpRangeTransferEngine.putHeaderCaseInsensitive(headers, "X-Emby-Token", jfCfg.accessToken)
                HttpRangeTransferEngine.putHeaderCaseInsensitive(
                    headers,
                    "Authorization",
                    JellyfinClient.buildAuthorizationHeader(
                        deviceName = "Dialbird",
                        deviceId = jfCfg.deviceId.ifBlank { "dialbird" },
                        token = jfCfg.accessToken,
                    ),
                )
            }
        }
        authHeadersResolver?.invoke(entry)?.let { resolved ->
            HttpRangeTransferEngine.putMissingHeadersCaseInsensitive(headers, resolved)
        }

        return ResolvedPlaybackRequest(
            url = url,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = allowLan,
        )
    }

    companion object {
        const val CATCHUP = "catchup"
        const val DEFAULT_MAX_CONCURRENT_PER_IPTV_HOST = 1
        const val DEFAULT_MIN_HOST_INTERVAL_MS = 350L
        const val DEFAULT_BASE_BACKOFF_MS = 1_000L
        const val DEFAULT_MAX_RATE_LIMIT_RETRIES = 3
        const val ERR_WIFI_REQUIRED = "Wi-Fi required for offline download"
        const val ERR_QUOTA_EXCEEDED = "Offline download storage quota exceeded"
        const val ERR_INSUFFICIENT_STORAGE = "INSUFFICIENT_STORAGE"
        const val ERR_USER_PAUSED = "USER_PAUSED"
        const val ERR_PLEX_VERSION_MISSING = "PLEX_VERSION_MISSING"

        @Serializable
        internal data class VodDownloadCheckpoint(
            val etag: String = "",
            val lastModified: String = "",
            val totalBytes: Long = -1L,
        )

        internal data class ContentRangeSpec(
            val start: Long,
            val end: Long,
            val totalBytes: Long?,
        )

        internal fun parseContentRangeSpec(contentRangeHeader: String?): ContentRangeSpec? =
            HttpRangeTransferEngine.parseContentRangeSpec(contentRangeHeader)

        internal fun validatePartial206Response(
            resumeFromBytes: Long,
            contentRangeHeader: String?,
            responseEtag: String?,
            responseLastModified: String?,
            checkpoint: VodDownloadCheckpoint?,
        ): Boolean = HttpRangeTransferEngine.validatePartial206Response(
            resumeFromBytes = resumeFromBytes,
            contentRangeHeader = contentRangeHeader,
            responseEtag = responseEtag,
            responseLastModified = responseLastModified,
            checkpoint = checkpoint,
        )

        internal fun validateComplete416Response(
            existingPartBytes: Long,
            probeTotalBytes: Long?,
            probeEtag: String?,
            probeLastModified: String?,
            checkpoint: VodDownloadCheckpoint?,
        ): Boolean = HttpRangeTransferEngine.validateComplete416Response(
            existingPartBytes = existingPartBytes,
            probeTotalBytes = probeTotalBytes,
            probeEtag = probeEtag,
            probeLastModified = probeLastModified,
            checkpoint = checkpoint,
        )

        internal fun readDownloadCheckpoint(fileSystem: FileSystem, ckptPath: Path): VodDownloadCheckpoint? =
            HttpRangeTransferEngine.readDownloadCheckpoint(fileSystem, ckptPath)

        internal fun writeDownloadCheckpoint(fileSystem: FileSystem, ckptPath: Path, checkpoint: VodDownloadCheckpoint) =
            HttpRangeTransferEngine.writeDownloadCheckpoint(fileSystem, ckptPath, checkpoint)

        internal fun extractHttpStatusCode(t: Throwable): Int? =
            HttpRangeTransferEngine.extractHttpStatusCode(t)

        internal fun headerValueIgnoreCase(headers: Map<String, List<String>>, name: String): String? =
            HttpRangeTransferEngine.headerValueIgnoreCase(headers, name)

        internal fun parseContentRangeTotalBytes(contentRangeHeader: String?): Long? =
            HttpRangeTransferEngine.parseContentRangeTotalBytes(contentRangeHeader)

        fun stripAuthFromUrl(rawUrl: String): String =
            OfflineSidecarFetcher.stripAuthFromUrl(rawUrl)

        /** Moves a stored Plex library URL onto the route in use now, or returns "" if it is not one. */
        fun rebasePlexUrlOntoBase(rawUrl: String, baseUrl: String): String =
            OfflineSidecarFetcher.rebasePlexUrlOntoBase(rawUrl, baseUrl)

        fun sanitizeSubtitleSidecarsJson(rawJson: String): String =
            OfflineSidecarFetcher.sanitizeSubtitleSidecarsJson(rawJson)

        /**
         * Returns a warning when mandatory (forced or explicitly selected) offline subtitles are
         * missing or unavailable, or `null` when all mandatory tracks are available/acquired (P04).
         */
        fun missingMandatorySubtitleWarning(sidecars: List<OfflineSubtitleSidecar>): String? =
            OfflineSidecarCodec.missingMandatorySubtitleWarning(sidecars)

        fun missingMandatorySubtitleWarning(entry: VodDownloadEntity): String? =
            OfflineSidecarCodec.missingMandatorySubtitleWarning(entry.subtitleSidecarsJson)

        /**
         * True only when the download media completed AND all mandatory subtitles were acquired
         * locally (optional default tracks never block readiness) (P04).
         */
        fun isOfflineDownloadReadyWithMandatorySubtitles(entry: VodDownloadEntity): Boolean =
            entry.status == VodDownloadEntity.STATUS_COMPLETED &&
                OfflineSidecarCodec.evaluateReadiness(OfflineSidecarCodec.decode(entry.subtitleSidecarsJson)) ==
                OfflineSubtitleReadiness.READY

        private val storageProbeLock = SynchronizedObject()
        private var storageProbeSeq = 0L

        /**
         * Verifies [dirPath] exists (or can be created) as a writable directory with usable space
         * above the platform reserve before interrupting an active connection (LOW-21 / T05).
         */
        fun isStorageDirReady(dirPath: String): Boolean {
            val trimmed = dirPath.trim()
            if (trimmed.isEmpty()) return false
            return runCatching {
                val fs = platformFileSystem()
                val dir = trimmed.toPath()
                val meta = fs.metadataOrNull(dir)
                if (meta != null && !meta.isDirectory) return@runCatching false
                if (meta == null) {
                    fs.createDirectories(dir, mustCreate = false)
                }
                val probeSeq = synchronized(storageProbeLock) { ++storageProbeSeq }
                val probe = dir / ".dialbird_write_probe_${Clock.System.now().toEpochMilliseconds()}_$probeSeq"
                try {
                    fs.write(probe, mustCreate = true) { writeUtf8("ok") }
                } finally {
                    runCatching { fs.delete(probe, mustExist = false) }
                }
                val usable = platformUsableSpaceBytes(dir)
                val reserve = platformFreeSpaceReserveBytes()
                if (usable >= 0L && usable <= reserve) return@runCatching false
                true
            }.getOrDefault(false)
        }

        internal fun isStrictSameOrigin(candidateUrl: String, referenceUrl: String): Boolean =
            OfflineSidecarFetcher.isStrictSameOrigin(candidateUrl, referenceUrl)

        internal fun filterAuthHeadersForOrigin(
            targetUrl: String,
            trustedOriginUrl: String?,
            headers: Map<String, String>,
        ): Map<String, String> = OfflineSidecarFetcher.filterAuthHeadersForOrigin(targetUrl, trustedOriginUrl, headers)

        internal fun redactDownloadError(
            rawMessage: String,
            secrets: SourceSecrets,
            extraTokens: Collection<String> = emptyList(),
        ): String = OfflineSidecarFetcher.redactDownloadError(rawMessage, secrets, extraTokens)

        fun sanitizeIdComponent(raw: String): String =
            OfflineSidecarFetcher.sanitizeIdComponent(raw)

        fun buildLegacyDownloadId(profileId: String, itemKind: String, itemId: String): String =
            sanitizeIdComponent("${profileId}_${itemKind}_$itemId")

        fun buildScopedIptvDownloadId(
            profileId: String,
            sourceId: String,
            itemKind: String,
            itemId: String,
        ): String {
            // Preserve unambiguous numeric catalogue IDs. Else hash the original length-
            // prefixed fields before filename normalization can erase case, punctuation or tails.
            val raw = "${profileId}_${sourceId}_${itemKind}_$itemId"
            if (raw.length <= 160 && (itemKind == "iptv_movie" || itemKind == "iptv_episode") &&
                profileId.isSimpleScope() && sourceId.isSimpleScope() &&
                itemId.isNotEmpty() && itemId.all { it in '0'..'9' }
            ) return raw
            return iptvIdentityKey(profileId, sourceId, itemKind, itemId)
        }

        /** Independent of the legacy filename, including when an old download is resumed. */
        fun iptvIdentityKey(profileId: String, sourceId: String, itemKind: String, itemId: String): String {
            val identity = Buffer()
            for (field in listOf(profileId, sourceId, itemKind, itemId)) {
                identity.writeInt(field.length)
                identity.writeUtf8(field)
            }
            // Fits the 32-character filename component without another lossy compaction.
            return IDENTITY_KEY_PREFIX + identity.readByteString().sha256().hex().take(28)
        }

        private const val IDENTITY_KEY_PREFIX = "iv2-"

        private fun String.isSimpleScope(): Boolean =
            isNotEmpty() && all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

        /** Keep existing IDs, files and resume checkpoints only for the exact original owner. */
        fun resolveIptvDownloadId(
            profileId: String,
            sourceId: String,
            itemKind: String,
            itemId: String,
            candidates: List<VodDownloadEntity>,
        ): String {
            val current = buildScopedIptvDownloadId(profileId, sourceId, itemKind, itemId)
            val owned = candidates.filter {
                it.profileId == profileId && it.sourceId == sourceId && it.itemKind == itemKind && it.itemId == itemId
            }
            if (owned.any { it.downloadId == current }) return current
            val distinct = iptvIdentityKey(profileId, sourceId, itemKind, itemId)
            if (owned.any { it.downloadId == distinct }) return distinct
            val previous = sanitizeIdComponent("${profileId}_${sourceId}_${itemKind}_$itemId")
            if (owned.any { it.downloadId == previous }) return previous
            val legacy = buildLegacyDownloadId(profileId, itemKind, itemId)
            if (owned.any { it.downloadId == legacy }) return legacy
            // Case-only differences alias short filenames on Windows and macOS.
            return if (candidates.any { it.downloadId.equals(current, ignoreCase = true) }) distinct else current
        }

        fun buildScopedPlexDownloadId(
            profileId: String,
            serverMachineId: String,
            plexUserUuid: String,
            itemKind: String,
            ratingKey: String,
        ): String = sanitizeIdComponent(
            "${profileId}_${serverMachineId.ifBlank { "default" }}_${plexUserUuid.ifBlank { "owner" }}_${itemKind}_$ratingKey",
        )

        /** Plex may reorder Media on every rescan. Never use its index as a version identity. */
        fun plexVersionKey(version: PlexMediaVersion?): String {
            val partId = version?.startPart?.id ?: 0L
            if (partId > 0L) return partId.toString()
            return version?.id?.takeIf { it > 0L }?.let { "media:$it" }.orEmpty()
        }

        fun plexVersionDownloadId(
            profileId: String,
            titleDownloadId: String,
            media: List<PlexMediaVersion>,
            version: PlexMediaVersion?,
        ): String {
            val key = plexVersionKey(version)
            return if (key.isBlank() || media.size < 2) titleDownloadId
            else iptvIdentityKey(profileId, titleDownloadId, "plex_version", key)
        }

        fun plexTranscodeDownloadId(profileId: String, baseDownloadId: String, mode: PlexDownloadMode): String =
            iptvIdentityKey(profileId, baseDownloadId, "plex_hls", mode.name)

        /** The ID a download of [item]'s selected version gets in [mode]. */
        fun plexDownloadId(
            item: PlexMediaItem,
            mode: PlexDownloadMode,
            profileId: String,
            serverMachineId: String,
            plexUserUuid: String,
        ): String {
            val isEpisode = item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()
            val titleId = buildScopedPlexDownloadId(
                profileId, serverMachineId, plexUserUuid, if (isEpisode) "plex_episode" else "plex_movie", item.ratingKey,
            )
            val baseId = plexVersionDownloadId(profileId, titleId, item.media, item.primaryMedia)
            return if (mode == PlexDownloadMode.ORIGINAL) baseId else plexTranscodeDownloadId(profileId, baseId, mode)
        }

        /** The version in [media] that a transcoded [row] was made from, or null when its ID names none of them. */
        fun plexTranscodeVersion(row: VodDownloadEntity, media: List<PlexMediaVersion>): PlexMediaVersion? {
            val mode = PlexDownloadMode.fromString(row.downloadMode)
            val titleId = row.plexTitleDownloadId()
            val recorded = OfflineDownloadMetadataCodec.decode(row.markersJson).plexVersionKey
            if (recorded.isNotBlank()) return media.singleOrNull { plexVersionKey(it) == recorded }
            // Legacy non-primary IDs identify a part even after it becomes the only version.
            val match = media.singleOrNull { version ->
                val key = plexVersionKey(version)
                val baseId = iptvIdentityKey(row.profileId, titleId, "plex_version", key)
                key.isNotBlank() && plexTranscodeDownloadId(row.profileId, baseId, mode) == row.downloadId
            }
            if (match != null) return match
            if (row.downloadId == plexTranscodeDownloadId(row.profileId, titleId, mode)) return media.singleOrNull()
            return null
        }

        /** A version-specific row must not restart using the current default when its identity cannot be matched. */
        fun isOtherPlexTranscodeVersion(row: VodDownloadEntity): Boolean =
            OfflineDownloadMetadataCodec.decode(row.markersJson).plexVersionKey.isNotBlank() ||
                row.downloadId.startsWith(IDENTITY_KEY_PREFIX) && row.downloadId != plexTranscodeDownloadId(
                row.profileId, row.plexTitleDownloadId(), PlexDownloadMode.fromString(row.downloadMode),
            )

        private fun VodDownloadEntity.plexTitleDownloadId(): String =
            buildScopedPlexDownloadId(profileId, plexServerMachineId, plexUserUuid, itemKind, itemId)

        fun buildScopedJellyfinDownloadId(
            profileId: String,
            serverUrl: String,
            userId: String,
            itemKind: String,
            itemId: String,
        ): String {
            val cleanServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(serverUrl).ifBlank { "default" }
            val cleanUser = userId.trim().ifBlank { "owner" }
            val identityTag = "${cleanServer}|$cleanUser"
            var hash = -3750763034362895579L
            for (ch in identityTag) {
                hash = (hash xor ch.code.toLong()) * 1099511628211L
            }
            val hex = hash.toULong().toString(16).padStart(12, '0').take(12)
            return sanitizeIdComponent("${profileId}_jf_${hex}_${itemKind}_$itemId")
        }

        fun findScopedPlexDownload(
            candidates: List<VodDownloadEntity>,
            serverMachineId: String = "",
            plexUserUuid: String = "",
        ): VodDownloadEntity? {
            val plexRows = candidates.filter { it.sourceId == "plex" }
            if (plexRows.isEmpty()) return null
            val cleanServer = serverMachineId.trim()
            val serverMatched = if (cleanServer.isNotEmpty()) {
                plexRows.filter { it.plexServerMachineId == cleanServer }
            } else {
                plexRows.filter { it.plexServerMachineId.isBlank() }
                    .ifEmpty { plexRows }
            }
            if (serverMatched.isEmpty()) return null
            val cleanUser = plexUserUuid.trim()
            return if (cleanUser.isNotEmpty()) {
                serverMatched.firstOrNull { it.plexUserUuid.equals(cleanUser, ignoreCase = true) }
            } else {
                serverMatched.firstOrNull { it.plexUserUuid.isBlank() }
            }
        }

        fun sanitizeDownloadFileName(downloadId: String, title: String, containerExt: String): String =
            OfflineSidecarFetcher.sanitizeDownloadFileName(downloadId, title, containerExt)

        fun resolveSafeSiblingPath(downloadsDir: Path, downloadId: String, suffix: String, ext: String): Path =
            OfflineSidecarFetcher.resolveSafeSiblingPath(downloadsDir, downloadId, suffix, ext)

        internal fun isPathInsideDir(rawPath: String, normalizedDir: Path): Boolean =
            OfflineSidecarFetcher.isPathInsideDir(rawPath, normalizedDir)

        internal fun usedStorageBytes(
            fileSystem: FileSystem,
            normalizedDir: Path,
            excludePaths: Set<Path> = emptySet(),
        ): Long = OfflineSidecarFetcher.usedStorageBytes(fileSystem, normalizedDir, excludePaths)

        /** Only remove files owned by this downloads directory. Stale paths from a
         * previous container with no local equivalent can still be forgotten. */
        internal fun deleteMediaFiles(entry: VodDownloadEntity, dir: Path, fs: FileSystem): Boolean {
            return try {
                val target = OfflineSidecarFetcher.rebasePathIntoDir(entry.localPath, dir, fs, checkPartSuffix = true)
                    ?: return true
                if (target.parent != dir) return false
                for (suffix in listOf(".ckpt.tmp", ".ckpt", ".part", "")) {
                    val file = "$target$suffix".toPath()
                    if (file.parent != dir) return false
                    fs.delete(file, mustExist = false)
                }
                true
            } catch (_: IOException) {
                false
            }
        }

        internal fun deleteLocalPlexSidecarsAndPoster(
            entry: VodDownloadEntity,
            normalizedDir: Path,
            fileSystem: FileSystem,
        ) = OfflineSidecarFetcher.deleteLocalPlexSidecarsAndPoster(entry, normalizedDir, fileSystem)

        internal suspend fun downloadPlexSidecarsAndPoster(
            downloadId: String,
            entry: VodDownloadEntity,
            downloadsDir: Path,
            fileSystem: FileSystem,
            openStreamFn: suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse,
            userAgent: String,
            authHeaders: Map<String, String>,
            allowPrivateLan: Boolean,
            posterSourceUrl: String? = null,
            trustedOriginUrl: String? = null,
            remainingQuotaBytes: Long = Long.MAX_VALUE,
        ): Pair<String, String> = OfflineSidecarFetcher.downloadPlexSidecarsAndPoster(
            downloadId = downloadId,
            entry = entry,
            downloadsDir = downloadsDir,
            fileSystem = fileSystem,
            openStreamFn = openStreamFn,
            userAgent = userAgent,
            authHeaders = authHeaders,
            allowPrivateLan = allowPrivateLan,
            posterSourceUrl = posterSourceUrl,
            trustedOriginUrl = trustedOriginUrl,
            remainingQuotaBytes = remainingQuotaBytes,
        )

        internal fun normalizePlexSubtitleDownloadUrl(rawUrl: String, codec: String): String =
            OfflineSidecarFetcher.normalizePlexSubtitleDownloadUrl(rawUrl, codec)

        internal fun subtitleExtensionForCodec(codec: String): String =
            OfflineSidecarFetcher.subtitleExtensionForCodec(codec)
    }
}
