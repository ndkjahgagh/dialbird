package com.dialbird.app.vod

import com.dialbird.app.data.config.JellyfinSecretStore
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.data.platformFileSystem
import com.dialbird.app.data.platformIoDispatcher
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

/**
 * Resumable HTTP Range downloader for offline VOD items (IPTV movies/episodes, Jellyfin, and Plex).
 * Writes into a `.part` temp file strictly inside [downloadsDir], handles HTTP 206 vs 200 responses,
 * supports pause/resume/cancel, enforces optional Wi-Fi & storage quota limits, downloads Plex
 * subtitle sidecars & poster artwork locally, and persists live progress in [VodDownloadDao].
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
) {
    private data class HostThrottleState(
        val semaphore: Semaphore,
        val rateMutex: Mutex = Mutex(),
        var lastRequestAtMs: Long = 0L,
    )

    private val lock = SynchronizedObject()
    private val activeJobs = HashMap<String, Job>()
    private val activeResponses = HashMap<String, HttpBufferedResponse>()
    private val pauseRequestedIds = HashSet<String>()
    private val cancelRequestedIds = HashSet<String>()
    private val hostThrottles = HashMap<String, HostThrottleState>()

    private fun hostThrottleFor(hostKey: String): HostThrottleState = synchronized(lock) {
        hostThrottles.getOrPut(hostKey) {
            HostThrottleState(semaphore = Semaphore(permits = maxConcurrentPerIptvHost.coerceAtLeast(1)))
        }
    }

    private suspend fun enforceHostRateInterval(hostKey: String) {
        if (minHostRequestIntervalMs <= 0L) return
        val throttle = hostThrottleFor(hostKey)
        throttle.rateMutex.withLock {
            val now = nowMs()
            val elapsed = now - throttle.lastRequestAtMs
            if (throttle.lastRequestAtMs > 0L && elapsed in 0L until minHostRequestIntervalMs) {
                delayFn(minHostRequestIntervalMs - elapsed)
            }
            throttle.lastRequestAtMs = nowMs()
        }
    }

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
        val cleanId = sanitizeIdComponent(downloadId)
        val targetPath = resolveSafeTargetPath(cleanId, title, containerExt)
        val existing = dao.getById(cleanId)
        val partPath = partPathFor(targetPath)
        val partSize = if (fileSystem.exists(partPath)) (fileSystem.metadata(partPath).size ?: 0L) else 0L
        val normalizedDir = downloadsDir.normalized()
        val safePoster = if (isPathInsideDir(posterUrl, normalizedDir)) {
            posterUrl.trim()
        } else {
            StreamUrlResolver.sanitizePublicLogoUrl(stripAuthFromUrl(posterUrl))
        }
        val strippedStreamRef = stripAuthFromUrl(streamRef)
        val storageKey = secretProvider?.getSecrets(sourceId)?.streamStorageKey?.trim().orEmpty()
        val safeStreamRef = if (strippedStreamRef.isNotEmpty() &&
            !StreamFieldCipher.isSealed(strippedStreamRef) &&
            storageKey.isNotEmpty()
        ) {
            runCatching { StreamFieldCipher(storageKey).seal(strippedStreamRef) }.getOrDefault(strippedStreamRef)
        } else {
            strippedStreamRef
        }
        val safeSidecarsJson = sanitizeSubtitleSidecarsJson(subtitleSidecarsJson.ifBlank { "[]" })
        val entity = VodDownloadEntity(
            downloadId = cleanId,
            profileId = profileId.ifBlank { UserProfileEntity.DEFAULT_ID },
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
            bytesDownloaded = existing?.bytesDownloaded ?: partSize,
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
        return entity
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
        val resolvedMarkersJson = OfflineDownloadMetadataCodec.encode(
            markersJsonOrEmpty = markersJson,
            markers = item.markers,
            contentRating = item.contentRating,
            ratingKnown = true,
            serverIdentity = plexServerMachineId,
            userIdentity = plexUserUuid,
        )
        val resolvedSidecarsJson = if (subtitleSidecarsJson.trim().let { it.isEmpty() || it == "[]" } &&
            part != null &&
            baseUrl.isNotBlank()
        ) {
            val sidecars = part.streams
                .filter { it.isSubtitle && it.key.isNotBlank() }
                .map { st ->
                    PlexExternalSubtitle(
                        streamId = st.id,
                        language = st.language,
                        languageCode = st.languageCode,
                        displayTitle = st.displayTitle.ifBlank { st.extendedDisplayTitle }
                            .ifBlank { st.language.ifBlank { st.codec.uppercase() } },
                        codec = st.codec,
                        url = PlexClient.buildSubtitleStreamUrl(baseUrl, st.key, token = "", codec = st.codec),
                        isDefault = st.default,
                        isForced = st.forced,
                    )
                }
            runCatching { plexJson.encodeToString(sidecars) }.getOrDefault("[]")
        } else {
            sanitizeSubtitleSidecarsJson(subtitleSidecarsJson.ifBlank { "[]" })
        }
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
        mediaSourceId: String = "",
        streamRefOverride: String = "",
        containerExt: String = "mp4",
        posterUrl: String = "",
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
        val metadataEnvelope = OfflineDownloadMetadataCodec.encode(
            markersJsonOrEmpty = "[]",
            contentRating = item.officialRating,
            ratingKnown = true,
            serverIdentity = OfflineDownloadMetadataCodec.canonicalizeServerUrl(serverUrl),
            userIdentity = userId.trim(),
        )
        return enqueue(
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
            markersJson = metadataEnvelope,
        )
    }

    suspend fun download(
        downloadId: String,
        request: ResolvedPlaybackRequest? = null,
        wifiOnly: Boolean = false,
        maxStorageBytes: Long = defaultMaxStorageBytes,
        posterDownloadUrl: String? = null,
        posterHeaders: Map<String, String> = emptyMap(),
        posterAllowPrivateLan: Boolean = false,
    ): VodDownloadEntity = withContext(ioDispatcher) {
        val cleanId = sanitizeIdComponent(downloadId)
        val entry = dao.getById(cleanId)
            ?: throw IllegalArgumentException("Unknown VOD download id: $cleanId")
        val targetPath = entry.localPath.toPath().normalized()
        val normalizedDir = downloadsDir.normalized()
        return@withContext ConcurrentDownloadCoordinator.withClaim("${normalizedDir}|${cleanId}") {
            val freshEntry = dao.getById(cleanId)
                ?: throw CancellationException("VOD download record missing: $cleanId")
            val freshTargetPath = freshEntry.localPath.toPath().normalized()
            require(freshTargetPath.parent == normalizedDir) { "Download target outside downloads directory" }
            if (freshEntry.status == VodDownloadEntity.STATUS_COMPLETED && fileSystem.exists(freshTargetPath)) {
                return@withClaim freshEntry
            }
            downloadClaimed(
                cleanId = cleanId,
                entry = freshEntry,
                normalizedDir = normalizedDir,
                targetPath = freshTargetPath,
                request = request,
                wifiOnly = wifiOnly,
                maxStorageBytes = maxStorageBytes,
                posterDownloadUrl = posterDownloadUrl,
                posterHeaders = posterHeaders,
                posterAllowPrivateLan = posterAllowPrivateLan,
            )
        }
    }

    private suspend fun downloadClaimed(
        cleanId: String,
        entry: VodDownloadEntity,
        normalizedDir: Path,
        targetPath: Path,
        request: ResolvedPlaybackRequest? = null,
        wifiOnly: Boolean = false,
        maxStorageBytes: Long = defaultMaxStorageBytes,
        posterDownloadUrl: String? = null,
        posterHeaders: Map<String, String> = emptyMap(),
        posterAllowPrivateLan: Boolean = false,
    ): VodDownloadEntity {
        fileSystem.createDirectories(normalizedDir)
        val partPath = partPathFor(targetPath)
        val ckptPath = checkpointPathFor(targetPath)

        val job = currentCoroutineContext()[Job]
        while (true) {
            val existing = synchronized(lock) {
                val cur = activeJobs[cleanId]
                when {
                    cur == null || cur === job || cur.isCompleted -> {
                        pauseRequestedIds.remove(cleanId)
                        cancelRequestedIds.remove(cleanId)
                        if (job != null) activeJobs[cleanId] = job
                        null
                    }
                    cur.isActive -> cur to true
                    else -> cur to false
                }
            } ?: break
            existing.first.join()
            if (existing.second) {
                return dao.getById(cleanId) ?: entry
            }
        }

        try {
            val existingPartBytes = if (fileSystem.exists(partPath)) {
                (fileSystem.metadata(partPath).size ?: 0L).coerceAtLeast(0L)
            } else {
                0L
            }

            if (wifiOnly && !isWifiConnected()) {
                val paused = entry.copy(
                    bytesDownloaded = existingPartBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = ERR_WIFI_REQUIRED,
                    updatedAtEpochMs = nowMs(),
                )
                dao.upsert(paused)
                return paused
            }

            val otherUsedBytes = if (maxStorageBytes > 0L) {
                usedStorageBytes(fileSystem, normalizedDir, excludePaths = setOf(targetPath, partPath, ckptPath))
            } else {
                0L
            }
            if (maxStorageBytes > 0L && otherUsedBytes + existingPartBytes >= maxStorageBytes) {
                val failed = entry.copy(
                    bytesDownloaded = existingPartBytes,
                    status = VodDownloadEntity.STATUS_FAILED,
                    errorDetail = ERR_QUOTA_EXCEEDED,
                    updatedAtEpochMs = nowMs(),
                )
                dao.upsert(failed)
                return failed
            }

            val secrets = secretProvider?.getSecrets(entry.sourceId) ?: SourceSecrets()
            val resolvedReq = try {
                if (entry.itemKind == CATCHUP && (request == null || request.drmConfig != null)) {
                    throw IOException("Catch-up requires fresh authorization")
                }
                val baseReq = (request ?: resolveRequestForEntry(entry, secrets)).materializeAsync()
                val resolverHeaders = if (request != null) authHeadersResolver?.invoke(entry).orEmpty() else emptyMap()
                if (resolverHeaders.isEmpty()) {
                    baseReq
                } else {
                    val merged = LinkedHashMap<String, String>(baseReq.headers)
                    for ((k, v) in resolverHeaders) {
                        if (merged.keys.none { it.equals(k, ignoreCase = true) } && v.isNotBlank()) {
                            merged[k] = v
                        }
                    }
                    baseReq.copy(headers = merged)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                val safeErr = redactDownloadError(t.message ?: "Failed to resolve download URL", secrets)
                val failed = entry.copy(
                    status = VodDownloadEntity.STATUS_FAILED,
                    errorDetail = safeErr,
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    dao.upsert(failed)
                }
                return failed
            }

            val reqHeaders = LinkedHashMap<String, String>(resolvedReq.headers)
            if (existingPartBytes > 0L) {
                reqHeaders["Range"] = "bytes=$existingPartBytes-"
            }

            var currentDownloaded = existingPartBytes
            var totalBytes = entry.totalBytes
            val isIptvSource = entry.sourceId != "plex" && entry.sourceId != "jellyfin"
            val hostKey = resolvedReq.url.toParsedHttpUrlOrNull()?.host?.lowercase()?.ifBlank { entry.sourceId }
                ?: entry.sourceId

            suspend fun <T> withPoliteHostPermit(block: suspend () -> T): T =
                if (isIptvSource) hostThrottleFor(hostKey).semaphore.withPermit { block() } else block()

            try {
                dao.updateProgress(
                    downloadId = cleanId,
                    bytesDownloaded = currentDownloaded,
                    totalBytes = totalBytes,
                    status = VodDownloadEntity.STATUS_DOWNLOADING,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )

                return withPoliteHostPermit {
                    var nextExistingBytes = existingPartBytes
                    var nextReqHeaders = reqHeaders
                    var rangeChunks = 0
                    var terminalResult: VodDownloadEntity? = null
                    while (terminalResult == null) {
                        if (wifiOnly && !isWifiConnected()) {
                            val paused = entry.copy(
                                bytesDownloaded = currentDownloaded,
                                totalBytes = totalBytes,
                                status = VodDownloadEntity.STATUS_PAUSED,
                                errorDetail = ERR_WIFI_REQUIRED,
                                updatedAtEpochMs = nowMs(),
                            )
                            dao.upsert(paused)
                            terminalResult = paused
                            break
                        }
                        val outcome = openStreamRecovering416(
                            entry = entry,
                            baseRequest = resolvedReq,
                            initialHeaders = nextReqHeaders,
                            existingPartBytes = nextExistingBytes,
                            partPath = partPath,
                            ckptPath = ckptPath,
                            hostKey = hostKey,
                            enforceMinInterval = isIptvSource,
                        )
                        when (outcome) {
                            is StreamOpenOutcome.AlreadyComplete -> {
                                val activeReq = outcome.activeRequest
                                val (updatedSidecarsJson, updatedPosterUrl) = if (entry.sourceId == "plex") {
                                    downloadPlexSidecarsAndPoster(
                                        downloadId = cleanId,
                                        entry = entry,
                                        downloadsDir = normalizedDir,
                                        fileSystem = fileSystem,
                                        openStreamFn = { url, ua, hdrs, allowLan ->
                                            openStream(ResolvedPlaybackRequest(url = url, userAgent = ua, headers = hdrs, allowPrivateLan = allowLan), hdrs)
                                        },
                                        userAgent = activeReq.userAgent,
                                        authHeaders = posterHeaders.ifEmpty { activeReq.headers },
                                        allowPrivateLan = activeReq.allowPrivateLan || posterAllowPrivateLan,
                                        posterSourceUrl = posterDownloadUrl,
                                        trustedOriginUrl = activeReq.url,
                                    )
                                } else {
                                    entry.subtitleSidecarsJson to entry.posterUrl
                                }
                                currentCoroutineContext().ensureActive()
                                if (isPauseOrCancelRequested(cleanId)) {
                                    throw CancellationException("Download paused or cancelled")
                                }
                                withContext(NonCancellable) {
                                    val verifiedPartSize = fileSystem.metadataOrNull(partPath)?.size ?: -1L
                                    if (verifiedPartSize != outcome.totalBytes) {
                                        throw IOException("Partial file size mismatch before promotion ($verifiedPartSize != ${outcome.totalBytes})")
                                    }
                                    if (fileSystem.exists(targetPath)) {
                                        fileSystem.delete(targetPath, mustExist = false)
                                    }
                                    fileSystem.atomicMove(partPath, targetPath)
                                    runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                                    val finalSize = fileSystem.metadata(targetPath).size ?: outcome.totalBytes
                                    val done = entry.copy(
                                        posterUrl = updatedPosterUrl,
                                        subtitleSidecarsJson = updatedSidecarsJson,
                                        bytesDownloaded = finalSize,
                                        totalBytes = maxOf(outcome.totalBytes, finalSize),
                                        status = VodDownloadEntity.STATUS_COMPLETED,
                                        errorDetail = "",
                                        updatedAtEpochMs = nowMs(),
                                    )
                                    dao.upsert(done)
                                    terminalResult = done
                                }
                            }
                            is StreamOpenOutcome.Opened -> {
                                val activeReq = outcome.activeRequest
                                val effectiveExistingBytes = if (outcome.resetPartial) 0L else nextExistingBytes
                                if (outcome.resetPartial) {
                                    currentDownloaded = 0L
                                    totalBytes = -1L
                                    runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                                }
                                var continueNextRange = false
                                val chunkOutcome: VodDownloadEntity? = outcome.response.use { resp ->
                                    val alreadyStopped = synchronized(lock) {
                                        if (cleanId in pauseRequestedIds || cleanId in cancelRequestedIds) {
                                            true
                                        } else {
                                            activeResponses[cleanId] = resp
                                            false
                                        }
                                    }
                                    if (alreadyStopped) {
                                        runCatching { resp.close() }
                                        throw CancellationException("Download paused or cancelled")
                                    }
                                    try {
                                        val isPartial = !outcome.resetPartial && resp.code == 206 && effectiveExistingBytes > 0L
                                        val rangeSpec = if (resp.code == 206) parseContentRangeSpec(resp.contentRangeHeader) else null
                                        val rangeTotal = rangeSpec?.totalBytes?.takeIf { it > 0L }
                                        if (entry.itemKind == CATCHUP && resp.code == 206 &&
                                            (rangeSpec?.start != effectiveExistingBytes || rangeTotal == null)
                                        ) throw IOException("Unknown archive range")
                                        val expectedChunkEndBytes: Long = when {
                                            rangeSpec != null -> (rangeSpec.end + 1L)
                                            resp.contentLength > 0L -> (if (isPartial) effectiveExistingBytes else 0L) + resp.contentLength
                                            else -> -1L
                                        }
                                        if (!isPartial) {
                                            currentDownloaded = 0L
                                            totalBytes = rangeTotal ?: if (resp.contentLength > 0L) resp.contentLength else -1L
                                        } else {
                                            totalBytes = rangeTotal
                                                ?: entry.totalBytes.takeIf { it > 0L }
                                                ?: if (resp.contentLength > 0L) effectiveExistingBytes + resp.contentLength else -1L
                                        }

                                        if (entry.itemKind == CATCHUP) {
                                            CatchupTransfer.checkResponse(resp, currentDownloaded, totalBytes, expectedChunkEndBytes)
                                            // Discard the previous representation before publishing a new validator.
                                            if (!isPartial && effectiveExistingBytes > 0L) {
                                                fileSystem.delete(partPath, mustExist = false)
                                                fileSystem.delete(ckptPath, mustExist = false)
                                            }
                                        }
                                        if (maxStorageBytes > 0L && totalBytes > 0L && totalBytes > maxStorageBytes - otherUsedBytes) {
                                            val failed = entry.copy(
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = ERR_QUOTA_EXCEEDED,
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(failed)
                                            return@use failed
                                        }

                                        dao.updateProgress(
                                            downloadId = cleanId,
                                            bytesDownloaded = currentDownloaded,
                                            totalBytes = totalBytes,
                                            status = VodDownloadEntity.STATUS_DOWNLOADING,
                                            errorDetail = "",
                                            updatedAtEpochMs = nowMs(),
                                        )
                                        val prevCkpt = if (isPartial) readDownloadCheckpoint(fileSystem, ckptPath) else null
                                        val respEtag = resp.etagHeader?.trim().orEmpty().ifEmpty { prevCkpt?.etag.orEmpty() }
                                        val respLm = resp.lastModifiedHeader?.trim().orEmpty().ifEmpty { prevCkpt?.lastModified.orEmpty() }
                                        if (respEtag.isNotEmpty() || respLm.isNotEmpty() || totalBytes > 0L) {
                                            writeDownloadCheckpoint(
                                                fileSystem = fileSystem,
                                                ckptPath = ckptPath,
                                                checkpoint = VodDownloadCheckpoint(
                                                    etag = respEtag,
                                                    lastModified = respLm,
                                                    totalBytes = totalBytes,
                                                ),
                                            )
                                        }

                                        val sink = (if (isPartial) fileSystem.appendingSink(partPath) else fileSystem.sink(partPath)).buffer()
                                        val scratch = Buffer()
                                        var lastReportedBytes = currentDownloaded
                                        var lastReportMs = nowMs()
                                        var completed = false
                                        var quotaExceededDuringWrite = false
                                        var pausedForWifi = false
                                        val bytesBeforeChunk = currentDownloaded

                                        try {
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                if (isPauseOrCancelRequested(cleanId)) break
                                                if (wifiOnly && !isWifiConnected()) {
                                                    pausedForWifi = true
                                                    break
                                                }
                                                val read = resp.source.read(scratch, CHUNK_BYTES)
                                                if (read < 0L) {
                                                    completed = true
                                                    break
                                                }
                                                if (read > 0L) {
                                                    if (maxStorageBytes > 0L && otherUsedBytes + currentDownloaded + read > maxStorageBytes) {
                                                        scratch.clear()
                                                        quotaExceededDuringWrite = true
                                                        break
                                                    }
                                                    if (entry.itemKind == CATCHUP) {
                                                        CatchupTransfer.checkBytes(scratch, currentDownloaded, read, expectedChunkEndBytes)
                                                    }
                                                    sink.write(scratch, read)
                                                    currentDownloaded += read
                                                    val tNow = nowMs()
                                                    if (currentDownloaded - lastReportedBytes >= PROGRESS_REPORT_STEP_BYTES ||
                                                        tNow - lastReportMs >= PROGRESS_REPORT_INTERVAL_MS
                                                    ) {
                                                        sink.flush()
                                                        lastReportedBytes = currentDownloaded
                                                        lastReportMs = tNow
                                                        dao.updateProgress(
                                                            downloadId = cleanId,
                                                            bytesDownloaded = currentDownloaded,
                                                            totalBytes = totalBytes,
                                                            status = VodDownloadEntity.STATUS_DOWNLOADING,
                                                            errorDetail = "",
                                                            updatedAtEpochMs = tNow,
                                                        )
                                                        if (wifiOnly && !isWifiConnected()) {
                                                            pausedForWifi = true
                                                            break
                                                        }
                                                    }
                                                }
                                            }
                                            sink.flush()
                                        } finally {
                                            runCatching { sink.close() }
                                        }

                                        if (pausedForWifi) {
                                            val paused = entry.copy(
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_PAUSED,
                                                errorDetail = ERR_WIFI_REQUIRED,
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(paused)
                                            return@use paused
                                        }

                                        if (quotaExceededDuringWrite) {
                                            val failed = entry.copy(
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = ERR_QUOTA_EXCEEDED,
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(failed)
                                            return@use failed
                                        }

                                        if (isCancelRequested(cleanId)) {
                                            runCatching { fileSystem.delete(partPath, mustExist = false) }
                                            runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                                            runCatching { fileSystem.delete(targetPath, mustExist = false) }
                                            val cancelled = entry.copy(
                                                bytesDownloaded = 0L,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_CANCELLED,
                                                errorDetail = "",
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(cancelled)
                                            return@use cancelled
                                        }

                                        if (isPauseRequested(cleanId) || !completed) {
                                            val paused = entry.copy(
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_PAUSED,
                                                errorDetail = "",
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(paused)
                                            return@use paused
                                        }

                                        val truncatedStream = (expectedChunkEndBytes > 0L && currentDownloaded < expectedChunkEndBytes) ||
                                            (totalBytes > 0L && currentDownloaded < totalBytes && rangeSpec == null)
                                        if (truncatedStream) {
                                            val failed = entry.copy(
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = "Incomplete download: received $currentDownloaded of ${if (totalBytes > 0L) totalBytes else expectedChunkEndBytes} bytes",
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(failed)
                                            return@use failed
                                        }

                                        val hasMoreRanges = rangeSpec != null &&
                                            rangeSpec.totalBytes != null &&
                                            currentDownloaded < rangeSpec.totalBytes
                                        if (hasMoreRanges) {
                                            if (entry.itemKind == CATCHUP && CatchupTransfer.strongTag(respEtag) == null) {
                                                throw IOException("Cannot join unverified archive ranges")
                                            }
                                            if (currentDownloaded > bytesBeforeChunk && rangeChunks < MAX_206_CHUNK_CONTINUATIONS) {
                                                rangeChunks++
                                                nextExistingBytes = currentDownloaded
                                                nextReqHeaders = LinkedHashMap<String, String>(resolvedReq.headers).apply {
                                                    this["Range"] = "bytes=$currentDownloaded-"
                                                }
                                                continueNextRange = true
                                                return@use null
                                            }
                                            val failed = entry.copy(
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = "Incomplete range download: received $currentDownloaded of ${rangeSpec?.totalBytes} bytes",
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(failed)
                                            return@use failed
                                        }

                                        if (entry.itemKind == CATCHUP && (currentDownloaded != totalBytes ||
                                            fileSystem.metadata(partPath).size != totalBytes)
                                        ) throw IOException("Incomplete catch-up archive")
                                        val (updatedSidecarsJson, updatedPosterUrl) = if (entry.sourceId == "plex") {
                                            downloadPlexSidecarsAndPoster(
                                                downloadId = cleanId,
                                                entry = entry,
                                                downloadsDir = normalizedDir,
                                                fileSystem = fileSystem,
                                                openStreamFn = { url, ua, hdrs, allowLan ->
                                                    openStream(ResolvedPlaybackRequest(url = url, userAgent = ua, headers = hdrs, allowPrivateLan = allowLan), hdrs)
                                                },
                                                userAgent = activeReq.userAgent,
                                                authHeaders = posterHeaders.ifEmpty { activeReq.headers },
                                                allowPrivateLan = activeReq.allowPrivateLan || posterAllowPrivateLan,
                                                posterSourceUrl = posterDownloadUrl,
                                                trustedOriginUrl = activeReq.url,
                                            )
                                        } else {
                                            entry.subtitleSidecarsJson to entry.posterUrl
                                        }

                                        currentCoroutineContext().ensureActive()
                                        if (isPauseOrCancelRequested(cleanId)) {
                                            throw CancellationException("Download paused or cancelled")
                                        }
                                        withContext(NonCancellable) {
                                            if (fileSystem.exists(targetPath)) {
                                                fileSystem.delete(targetPath, mustExist = false)
                                            }
                                            fileSystem.atomicMove(partPath, targetPath)
                                            runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                                            val finalSize = fileSystem.metadata(targetPath).size ?: currentDownloaded
                                            val done = entry.copy(
                                                posterUrl = updatedPosterUrl,
                                                subtitleSidecarsJson = updatedSidecarsJson,
                                                bytesDownloaded = finalSize,
                                                totalBytes = if (totalBytes > 0L) maxOf(totalBytes, finalSize) else finalSize,
                                                status = VodDownloadEntity.STATUS_COMPLETED,
                                                errorDetail = "",
                                                updatedAtEpochMs = nowMs(),
                                            )
                                            dao.upsert(done)
                                            done
                                        }
                                    } finally {
                                        synchronized(lock) {
                                            if (activeResponses[cleanId] === resp) {
                                                activeResponses.remove(cleanId)
                                            }
                                        }
                                    }
                                }
                                if (!continueNextRange) {
                                    terminalResult = checkNotNull(chunkOutcome)
                                }
                            }
                        }
                    }
                    checkNotNull(terminalResult)
                }
            } catch (c: CancellationException) {
                withContext(NonCancellable) {
                    if (isCancelRequested(cleanId)) {
                        runCatching { fileSystem.delete(partPath, mustExist = false) }
                        runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                        runCatching { fileSystem.delete(targetPath, mustExist = false) }
                        dao.updateProgress(cleanId, 0L, totalBytes, VodDownloadEntity.STATUS_CANCELLED, "", nowMs())
                    } else {
                        dao.updateProgress(cleanId, currentDownloaded, totalBytes, VodDownloadEntity.STATUS_PAUSED, "", nowMs())
                    }
                }
                throw c
            } catch (t: Throwable) {
                if (isCancelRequested(cleanId)) {
                    runCatching { fileSystem.delete(partPath, mustExist = false) }
                    runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                    runCatching { fileSystem.delete(targetPath, mustExist = false) }
                    val cancelled = entry.copy(
                        bytesDownloaded = 0L,
                        totalBytes = totalBytes,
                        status = VodDownloadEntity.STATUS_CANCELLED,
                        errorDetail = "",
                        updatedAtEpochMs = nowMs(),
                    )
                    withContext(NonCancellable) {
                        dao.upsert(cancelled)
                    }
                    return cancelled
                }
                if (isPauseRequested(cleanId)) {
                    val paused = entry.copy(
                        bytesDownloaded = currentDownloaded,
                        totalBytes = totalBytes,
                        status = VodDownloadEntity.STATUS_PAUSED,
                        errorDetail = "",
                        updatedAtEpochMs = nowMs(),
                    )
                    withContext(NonCancellable) {
                        dao.upsert(paused)
                    }
                    return paused
                }
                val safeErr = redactDownloadError(
                    t.message ?: t::class.simpleName ?: "Download error",
                    secrets,
                    extraTokens = listOfNotNull(
                        resolvedReq.headers["X-Plex-Token"],
                        resolvedReq.headers["X-Emby-Token"],
                        resolvedReq.headers["Authorization"],
                        posterHeaders["X-Plex-Token"],
                    ),
                )
                val failed = entry.copy(
                    bytesDownloaded = currentDownloaded,
                    totalBytes = totalBytes,
                    status = VodDownloadEntity.STATUS_FAILED,
                    errorDetail = safeErr,
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    dao.upsert(failed)
                }
                return failed
            }
        } finally {
            synchronized(lock) {
                if (activeJobs[cleanId] === job) {
                    activeJobs.remove(cleanId)
                    activeResponses.remove(cleanId)
                    pauseRequestedIds.remove(cleanId)
                    cancelRequestedIds.remove(cleanId)
                }
            }
        }
    }

    /**
     * Detach the current response synchronously when the device revokes a viewing lease.
     * Closing the returned handle on IO cannot cancel a later retry with the same download ID.
     */
    fun detachPreemptedTransfer(downloadId: String): (() -> Unit)? {
        val response = synchronized(lock) {
            if (downloadId !in activeJobs) return@synchronized null
            pauseRequestedIds.add(downloadId)
            activeResponses.remove(downloadId)
        } ?: return null
        return { runCatching { response.close() }; Unit }
    }

    suspend fun pause(downloadId: String) {
        val cleanId = sanitizeIdComponent(downloadId)
        val (jobToCancel, responseToClose) = synchronized(lock) {
            pauseRequestedIds.add(cleanId)
            activeJobs[cleanId] to activeResponses.remove(cleanId)
        }
        runCatching { responseToClose?.close() }
        if (jobToCancel != null && jobToCancel !== currentCoroutineContext()[Job]) {
            jobToCancel.cancelAndJoin()
        } else {
            jobToCancel?.cancel()
        }
        val entry = dao.getById(cleanId)
        if (entry != null && entry.status != VodDownloadEntity.STATUS_COMPLETED) {
            dao.updateProgress(
                downloadId = cleanId,
                bytesDownloaded = entry.bytesDownloaded,
                totalBytes = entry.totalBytes,
                status = VodDownloadEntity.STATUS_PAUSED,
                errorDetail = "",
                updatedAtEpochMs = nowMs(),
            )
        }
    }

    suspend fun resume(
        downloadId: String,
        request: ResolvedPlaybackRequest? = null,
        wifiOnly: Boolean = false,
    ): VodDownloadEntity =
        download(downloadId, request, wifiOnly = wifiOnly)

    suspend fun cancel(downloadId: String, deleteRecord: Boolean = false) {
        val cleanId = sanitizeIdComponent(downloadId)
        val (jobToCancel, responseToClose) = synchronized(lock) {
            cancelRequestedIds.add(cleanId)
            activeJobs[cleanId] to activeResponses.remove(cleanId)
        }
        runCatching { responseToClose?.close() }
        if (jobToCancel != null && jobToCancel !== currentCoroutineContext()[Job]) {
            jobToCancel.cancelAndJoin()
        } else {
            jobToCancel?.cancel()
        }
        try {
            val normalizedDir = downloadsDir.normalized()
            ConcurrentDownloadCoordinator.withClaim("${normalizedDir}|${cleanId}") {
                val entry = dao.getById(cleanId)
                if (entry != null) {
                    val targetPath = runCatching { entry.localPath.toPath().normalized() }.getOrNull()
                    if (targetPath == null || targetPath.parent != normalizedDir) {
                        return@withClaim
                    }
                    val partPath = partPathFor(targetPath)
                    val ckptPath = checkpointPathFor(targetPath)
                    if (partPath.parent != normalizedDir || ckptPath.parent != normalizedDir) {
                        return@withClaim
                    }
                    runCatching { fileSystem.delete(partPath, mustExist = false) }
                    runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                    runCatching { fileSystem.delete(targetPath, mustExist = false) }
                    deleteLocalPlexSidecarsAndPoster(entry, normalizedDir, fileSystem)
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
            }
        } finally {
            synchronized(lock) {
                if (activeJobs[cleanId] == null) {
                    cancelRequestedIds.remove(cleanId)
                }
            }
        }
    }

    private sealed class StreamOpenOutcome {
        data class Opened(
            val activeRequest: ResolvedPlaybackRequest,
            val response: HttpBufferedResponse,
            val resetPartial: Boolean,
        ) : StreamOpenOutcome()

        data class AlreadyComplete(
            val activeRequest: ResolvedPlaybackRequest,
            val totalBytes: Long,
        ) : StreamOpenOutcome()
    }

    private suspend fun openWithJellyfinFallback(
        entry: VodDownloadEntity,
        request: ResolvedPlaybackRequest,
        headers: Map<String, String>,
        onActiveRequest: (ResolvedPlaybackRequest) -> Unit = {},
    ): Pair<ResolvedPlaybackRequest, HttpBufferedResponse> {
        fun safeFallbackRequest(currentReq: ResolvedPlaybackRequest): ResolvedPlaybackRequest? {
            if (entry.sourceId != "jellyfin" || !JellyfinClient.isItemDownloadUrl(currentReq.url)) return null
            val fallbackUrl = JellyfinClient.buildDownloadFallbackUrl(currentReq.url, entry.itemId) ?: return null
            val safe = if (currentReq.allowPrivateLan) {
                StreamUrlResolver.isSafeHttpUrl(fallbackUrl)
            } else {
                StreamUrlResolver.isPublicNonLanHttpUrl(fallbackUrl)
            }
            return if (safe) currentReq.copy(url = fallbackUrl) else null
        }

        onActiveRequest(request)
        return try {
            val resp = openStream(request, headers)
            if (resp.code in JELLYFIN_DOWNLOAD_FALLBACK_CODES) {
                val fallbackReq = safeFallbackRequest(request)
                if (fallbackReq != null) {
                    runCatching { resp.close() }
                    onActiveRequest(fallbackReq)
                    return fallbackReq to openStream(fallbackReq, headers)
                }
            }
            request to resp
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val statusCode = extractHttpStatusCode(t)
            if (statusCode in JELLYFIN_DOWNLOAD_FALLBACK_CODES) {
                val fallbackReq = safeFallbackRequest(request)
                if (fallbackReq != null) {
                    onActiveRequest(fallbackReq)
                    return fallbackReq to openStream(fallbackReq, headers)
                }
            }
            throw t
        }
    }

    private suspend fun openWithRateLimitBackoff(
        entry: VodDownloadEntity,
        request: ResolvedPlaybackRequest,
        headers: Map<String, String>,
        hostKey: String,
        enforceMinInterval: Boolean,
        onActiveRequest: (ResolvedPlaybackRequest) -> Unit = {},
    ): Pair<ResolvedPlaybackRequest, HttpBufferedResponse> {
        val maxRetries = maxRateLimitRetries.coerceAtLeast(0)
        for (attempt in 0..maxRetries) {
            currentCoroutineContext().ensureActive()
            if (isPauseOrCancelRequested(sanitizeIdComponent(entry.downloadId))) {
                throw IOException("Download paused or cancelled")
            }
            if (enforceMinInterval) {
                enforceHostRateInterval(hostKey)
            }
            val result = try {
                val (reqUsed, resp) = openWithJellyfinFallback(entry, request, headers, onActiveRequest)
                if (resp.code in RATE_LIMIT_HTTP_CODES) {
                    val code = resp.code
                    runCatching { resp.close() }
                    if (attempt < maxRetries) {
                        delayRateLimitBackoff(attempt)
                        continue
                    }
                    throw IOException("HTTP $code")
                }
                reqUsed to resp
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                val statusCode = extractHttpStatusCode(t)
                if (statusCode in RATE_LIMIT_HTTP_CODES && attempt < maxRetries) {
                    delayRateLimitBackoff(attempt)
                    continue
                }
                throw t
            }
            return result
        }
        throw IOException("HTTP 429")
    }

    private suspend fun delayRateLimitBackoff(attempt: Int) {
        if (baseRateLimitBackoffMs <= 0L) return
        val expMs = (baseRateLimitBackoffMs * (1L shl attempt.coerceAtMost(6))).coerceAtMost(MAX_RATE_LIMIT_BACKOFF_MS)
        val jitterMs = ((attempt + 1) * 97L) % 250L
        delayFn(expMs + jitterMs)
    }

    private suspend fun openStreamRecovering416(
        entry: VodDownloadEntity,
        baseRequest: ResolvedPlaybackRequest,
        initialHeaders: Map<String, String>,
        existingPartBytes: Long,
        partPath: Path,
        ckptPath: Path,
        hostKey: String,
        enforceMinInterval: Boolean,
    ): StreamOpenOutcome {
        var activeRequest = baseRequest
        var caught416 = false
        var directResponse: HttpBufferedResponse? = null
        var direct416ContentRange: String? = null
        var direct416Etag: String? = null
        var direct416LastModified: String? = null
        val archiveCheckpoint = if (entry.itemKind == CATCHUP && existingPartBytes > 0L) {
            val checkpoint = readDownloadCheckpoint(fileSystem, ckptPath)
            if (checkpoint == null || CatchupTransfer.strongTag(checkpoint.etag) == null ||
                checkpoint.totalBytes <= existingPartBytes
            ) return restartFreshFromZero(entry, activeRequest, initialHeaders, partPath, ckptPath, hostKey, enforceMinInterval)
            checkpoint
        } else null
        try {
            val (reqUsed, resp) = openWithRateLimitBackoff(
                entry = entry,
                request = baseRequest,
                headers = if (archiveCheckpoint == null) initialHeaders else initialHeaders + ("If-Range" to archiveCheckpoint.etag),
                hostKey = hostKey,
                enforceMinInterval = enforceMinInterval,
            ) { req ->
                activeRequest = req
            }
            activeRequest = reqUsed
            if (resp.code == 416) {
                direct416ContentRange = resp.contentRangeHeader
                direct416Etag = resp.etagHeader
                direct416LastModified = resp.lastModifiedHeader
                runCatching { resp.close() }
                caught416 = true
            } else {
                directResponse = resp
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (extractHttpStatusCode(t) == 416 && existingPartBytes > 0L) {
                caught416 = true
                // If fallback URL was not used yet, keep activeRequest as baseRequest
            } else {
                throw t
            }
        }

        if (!caught416) {
            val resp = directResponse!!
            if (resp.code !in 200..299) {
                val code = resp.code
                runCatching { resp.close() }
                throw IOException("HTTP $code")
            }
            if (resp.code == 206 && existingPartBytes > 0L) {
                val existingCkpt = readDownloadCheckpoint(fileSystem, ckptPath)
                val shouldValidate206 = streamOpener == null ||
                    existingCkpt != null ||
                    resp.contentRangeHeader != null ||
                    resp.etagHeader != null ||
                    resp.lastModifiedHeader != null
                if ((archiveCheckpoint != null && (CatchupTransfer.strongTag(resp.etagHeader) != archiveCheckpoint.etag ||
                        parseContentRangeSpec(resp.contentRangeHeader)?.totalBytes != archiveCheckpoint.totalBytes)) ||
                    shouldValidate206 && !validatePartial206Response(
                        resumeFromBytes = existingPartBytes,
                        contentRangeHeader = resp.contentRangeHeader,
                        responseEtag = resp.etagHeader,
                        responseLastModified = resp.lastModifiedHeader,
                        checkpoint = existingCkpt,
                    )
                ) {
                    runCatching { resp.close() }
                    return restartFreshFromZero(entry, activeRequest, initialHeaders, partPath, ckptPath, hostKey, enforceMinInterval)
                }
            }
            return StreamOpenOutcome.Opened(activeRequest, resp, resetPartial = false)
        }

        // HTTP 416 Range Not Satisfiable recovery
        if (entry.itemKind == CATCHUP) {
            return restartFreshFromZero(entry, activeRequest, initialHeaders, partPath, ckptPath, hostKey, enforceMinInterval)
        }
        val existingCkpt = readDownloadCheckpoint(fileSystem, ckptPath)
        val probe = probeRepresentationOn416(
            request = activeRequest,
            existingPartBytes = existingPartBytes,
            fallbackKnownTotal = entry.totalBytes,
            directContentRange = direct416ContentRange,
            directEtag = direct416Etag,
            directLastModified = direct416LastModified,
        )
        if (validateComplete416Response(
                existingPartBytes = existingPartBytes,
                probeTotalBytes = probe.totalBytes,
                probeEtag = probe.etag,
                probeLastModified = probe.lastModified,
                checkpoint = existingCkpt,
            )
        ) {
            return StreamOpenOutcome.AlreadyComplete(activeRequest, probe.totalBytes!!)
        }

        return restartFreshFromZero(entry, activeRequest, initialHeaders, partPath, ckptPath, hostKey, enforceMinInterval)
    }

    private suspend fun restartFreshFromZero(
        entry: VodDownloadEntity,
        activeRequest: ResolvedPlaybackRequest,
        initialHeaders: Map<String, String>,
        partPath: Path,
        ckptPath: Path,
        hostKey: String,
        enforceMinInterval: Boolean,
    ): StreamOpenOutcome.Opened {
        // Partial file or representation does not match server's Content-Range/validator: restart cleanly from byte 0
        runCatching { fileSystem.delete(partPath, mustExist = false) }
        runCatching { fileSystem.delete(ckptPath, mustExist = false) }
        val freshHeaders = LinkedHashMap<String, String>(activeRequest.headers).apply {
            for ((k, v) in initialHeaders) {
                if (!k.equals("Range", ignoreCase = true) && k !in this) {
                    this[k] = v
                }
            }
            keys.removeAll { it.equals("Range", ignoreCase = true) || it.equals("If-Range", ignoreCase = true) }
        }
        val (freshReq, freshResp) = openWithRateLimitBackoff(
            entry = entry,
            request = activeRequest,
            headers = freshHeaders,
            hostKey = hostKey,
            enforceMinInterval = enforceMinInterval,
        )
        if (freshResp.code !in 200..299) {
            val code = freshResp.code
            runCatching { freshResp.close() }
            throw IOException("HTTP $code")
        }
        return StreamOpenOutcome.Opened(freshReq, freshResp, resetPartial = true)
    }

    private data class Probe416Result(
        val totalBytes: Long?,
        val etag: String,
        val lastModified: String,
    )

    private suspend fun probeRepresentationOn416(
        request: ResolvedPlaybackRequest,
        existingPartBytes: Long,
        fallbackKnownTotal: Long,
        directContentRange: String? = null,
        directEtag: String? = null,
        directLastModified: String? = null,
    ): Probe416Result {
        var totalBytes: Long? = parseContentRangeTotalBytes(directContentRange)
        var etag: String = directEtag?.trim().orEmpty()
        var lastModified: String = directLastModified?.trim().orEmpty()
        if (streamOpener != null) {
            return Probe416Result(
                totalBytes = totalBytes ?: fallbackKnownTotal.takeIf { it > 0L },
                etag = etag,
                lastModified = lastModified,
            )
        }
        val originHost = request.url.toParsedHttpUrlOrNull()?.host
        val policy = IptvHttpClient.OriginZonePolicy(
            allowPrivateLan = request.allowPrivateLan,
            rootOriginHost = originHost,
        )
        // 1. Probe Range request via executeRawAsync to capture Content-Range & validators.
        if (totalBytes == null || etag.isEmpty() || lastModified.isEmpty()) {
            val rangeHeaders = LinkedHashMap<String, String>(request.headers).apply {
                this["Range"] = "bytes=$existingPartBytes-"
            }
            val rangeResp = runSuspendCatching {
                httpClient.executeRawAsync(
                    HttpRequestSpec(
                        url = request.url,
                        method = "GET",
                        headers = rangeHeaders,
                        userAgent = request.userAgent,
                        zonePolicy = policy,
                        maxResponseBytes = 64L * 1024L,
                    ),
                )
            }.getOrNull()
            if (rangeResp != null) {
                if (totalBytes == null) {
                    val contentRange = headerValueIgnoreCase(rangeResp.headers, "Content-Range")
                    totalBytes = parseContentRangeTotalBytes(contentRange)
                        ?: if (rangeResp.code in 200..299) {
                            headerValueIgnoreCase(rangeResp.headers, "Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                        } else null
                }
                if (etag.isEmpty()) {
                    etag = headerValueIgnoreCase(rangeResp.headers, "ETag")?.trim().orEmpty()
                }
                if (lastModified.isEmpty()) {
                    lastModified = headerValueIgnoreCase(rangeResp.headers, "Last-Modified")?.trim().orEmpty()
                }
            }
        }
        // 2. Always fall through to HEAD if totalBytes or any validator is still missing (many servers strip validators on 416).
        if (totalBytes == null || etag.isEmpty() || lastModified.isEmpty()) {
            val headResp = runSuspendCatching {
                httpClient.executeRawAsync(
                    HttpRequestSpec(
                        url = request.url,
                        method = "HEAD",
                        headers = request.headers,
                        userAgent = request.userAgent,
                        zonePolicy = policy,
                        maxResponseBytes = 64L * 1024L,
                    ),
                )
            }.getOrNull()
            if (headResp != null && headResp.code in 200..299) {
                if (totalBytes == null) {
                    val cr = headerValueIgnoreCase(headResp.headers, "Content-Range")
                    totalBytes = parseContentRangeTotalBytes(cr)
                        ?: headerValueIgnoreCase(headResp.headers, "Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                }
                if (etag.isEmpty()) {
                    etag = headerValueIgnoreCase(headResp.headers, "ETag")?.trim().orEmpty()
                }
                if (lastModified.isEmpty()) {
                    lastModified = headerValueIgnoreCase(headResp.headers, "Last-Modified")?.trim().orEmpty()
                }
            }
        }
        return Probe416Result(
            totalBytes = totalBytes,
            etag = etag,
            lastModified = lastModified,
        )
    }

    private suspend fun openStream(
        request: ResolvedPlaybackRequest,
        headers: Map<String, String>,
    ): HttpBufferedResponse {
        val opener = streamOpener
        if (opener != null) {
            return opener(request.url, request.userAgent, headers, request.allowPrivateLan)
        }
        return httpClient.openStreamBufferedAsync(
            url = request.url,
            userAgent = request.userAgent,
            headers = headers,
            longCatalogImport = true,
            allowPrivateLan = request.allowPrivateLan,
        )
    }

    private suspend fun resolveRequestForEntry(entry: VodDownloadEntity, secrets: SourceSecrets): ResolvedPlaybackRequest {
        val jfCfg = if (entry.sourceId == "jellyfin") (secretProvider as? JellyfinSecretStore)?.getJellyfinConfig() else null
        val rawRef = if (entry.sourceId == "jellyfin" && entry.streamRef.isBlank() && jfCfg != null && jfCfg.serverUrl.isNotBlank() && entry.itemId.isNotBlank()) {
            JellyfinClient.buildItemDownloadUrl(jfCfg.serverUrl, entry.itemId)
        } else {
            entry.streamRef
        }
        val url = StreamUrlResolver.resolveStreamRef(rawRef, secrets, useBackupDns = false)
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
        val matchesConfiguredPlexLan = parsed != null &&
            StreamUrlResolver.isPrivateLanHostString(parsed.host) &&
            plexBaseUrls.any { isStrictSameOrigin(url, it) }

        val matchesConfiguredJfLan = parsed != null &&
            jfCfg != null &&
            jfCfg.serverUrl.isNotBlank() &&
            StreamUrlResolver.isPrivateLanHostString(parsed.host) &&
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
                headers["X-Plex-Token"] = plexToken
            }
        } else if (entry.sourceId == "jellyfin" && jfCfg != null) {
            if (jfCfg.accessToken.isNotBlank() &&
                jfCfg.serverUrl.isNotBlank() &&
                IptvHttpSecurity.isTrustedJellyfinAuthOriginUrl(url, jfCfg.serverUrl)
            ) {
                headers["X-Emby-Token"] = jfCfg.accessToken
                headers["Authorization"] = JellyfinClient.buildAuthorizationHeader(
                    deviceName = "Dialbird",
                    deviceId = jfCfg.deviceId.ifBlank { "dialbird" },
                    token = jfCfg.accessToken,
                )
            }
        }
        authHeadersResolver?.invoke(entry)?.forEach { (k, v) ->
            if (k !in headers && v.isNotBlank()) {
                headers[k] = v
            }
        }

        return ResolvedPlaybackRequest(
            url = url,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = allowLan,
        )
    }

    private fun isPauseRequested(id: String): Boolean = synchronized(lock) { id in pauseRequestedIds }
    private fun isCancelRequested(id: String): Boolean = synchronized(lock) { id in cancelRequestedIds }
    private fun isPauseOrCancelRequested(id: String): Boolean =
        synchronized(lock) { id in pauseRequestedIds || id in cancelRequestedIds }

    companion object {
        const val CATCHUP = "catchup"
        private const val CHUNK_BYTES = 64L * 1024L
        private const val MAX_206_CHUNK_CONTINUATIONS = 4096
        private const val PROGRESS_REPORT_STEP_BYTES = 256L * 1024L
        private const val PROGRESS_REPORT_INTERVAL_MS = 500L
        private const val MAX_SUBTITLE_BYTES = 32L * 1024L * 1024L
        private const val MAX_POSTER_BYTES = 4L * 1024L * 1024L
        const val DEFAULT_MAX_CONCURRENT_PER_IPTV_HOST = 1
        const val DEFAULT_MIN_HOST_INTERVAL_MS = 350L
        const val DEFAULT_BASE_BACKOFF_MS = 1_000L
        const val DEFAULT_MAX_RATE_LIMIT_RETRIES = 3
        private const val MAX_RATE_LIMIT_BACKOFF_MS = 16_000L
        private val RATE_LIMIT_HTTP_CODES = setOf(429, 503)
        const val ERR_WIFI_REQUIRED = "Wi-Fi required for offline download"
        const val ERR_QUOTA_EXCEEDED = "Offline download storage quota exceeded"
        private val ALLOWED_EXTS = setOf("mp4", "mkv", "ts", "m4v", "webm", "avi", "mov")
        private val plexJson = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
        private val PLACEHOLDER_VALUES = setOf(
            StreamUrlResolver.PLACEHOLDER_TOKEN,
            StreamUrlResolver.PLACEHOLDER_XTREAM_USER,
            StreamUrlResolver.PLACEHOLDER_XTREAM_PASS,
            StreamUrlResolver.PLACEHOLDER_BASIC_AUTH,
        )
        private val JELLYFIN_DOWNLOAD_FALLBACK_CODES = setOf(403, 404, 405, 501)
        private val HTTP_STATUS_CODE_RE = Regex("""\bHTTP\s+(\d{3})\b""", RegexOption.IGNORE_CASE)
        private val CONTENT_RANGE_SPEC_RE = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
        private val CONTENT_RANGE_TOTAL_RE = Regex("""bytes\s+(?:\*|\d+-\d+)/(\d+)""", RegexOption.IGNORE_CASE)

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

        internal fun parseContentRangeSpec(contentRangeHeader: String?): ContentRangeSpec? {
            val clean = contentRangeHeader?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val m = CONTENT_RANGE_SPEC_RE.matchEntire(clean) ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].toLongOrNull() ?: return null
            val totalRaw = m.groupValues[3]
            val total = if (totalRaw == "*") null else totalRaw.toLongOrNull() ?: return null
            if (start < 0L || end < start) return null
            if (total != null && end >= total) return null
            return ContentRangeSpec(start = start, end = end, totalBytes = total)
        }

        internal fun validatePartial206Response(
            resumeFromBytes: Long,
            contentRangeHeader: String?,
            responseEtag: String?,
            responseLastModified: String?,
            checkpoint: VodDownloadCheckpoint?,
        ): Boolean {
            val spec = parseContentRangeSpec(contentRangeHeader) ?: return false
            if (spec.start != resumeFromBytes) return false
            if (checkpoint != null) {
                if (checkpoint.etag.isNotBlank()) {
                    val respEtag = responseEtag?.trim().orEmpty()
                    if (respEtag != checkpoint.etag) return false
                }
                if (checkpoint.lastModified.isNotBlank()) {
                    val respLm = responseLastModified?.trim().orEmpty()
                    if (respLm != checkpoint.lastModified) return false
                }
                if (checkpoint.totalBytes > 0L && spec.totalBytes != null && spec.totalBytes != checkpoint.totalBytes) {
                    return false
                }
            }
            return true
        }

        internal fun validateComplete416Response(
            existingPartBytes: Long,
            probeTotalBytes: Long?,
            probeEtag: String?,
            probeLastModified: String?,
            checkpoint: VodDownloadCheckpoint?,
        ): Boolean {
            val total = probeTotalBytes?.takeIf { it > 0L } ?: return false
            if (existingPartBytes != total) return false
            val saved = checkpoint ?: return false
            val savedEtag = saved.etag.trim()
            val savedLastModified = saved.lastModified.trim()
            if (saved.totalBytes > 0L && saved.totalBytes != total) return false
            if (savedEtag.isNotEmpty() && probeEtag?.trim() != savedEtag) return false
            if (savedLastModified.isNotEmpty() && probeLastModified?.trim() != savedLastModified) return false
            val strongEtag = savedEtag.length >= 2 && savedEtag.startsWith('"') && savedEtag.endsWith('"')
            return strongEtag || savedLastModified.isNotEmpty()
        }

        internal fun readDownloadCheckpoint(fileSystem: FileSystem, ckptPath: Path): VodDownloadCheckpoint? {
            if (!fileSystem.exists(ckptPath)) return null
            return runCatching {
                val raw = fileSystem.read(ckptPath) { readUtf8() }
                plexJson.decodeFromString<VodDownloadCheckpoint>(raw)
            }.getOrNull()
        }

        internal fun writeDownloadCheckpoint(fileSystem: FileSystem, ckptPath: Path, checkpoint: VodDownloadCheckpoint) {
            val tmpPath = "${ckptPath}.tmp".toPath()
            runCatching {
                fileSystem.write(tmpPath) { writeUtf8(plexJson.encodeToString(checkpoint)) }
                if (fileSystem.exists(ckptPath)) fileSystem.delete(ckptPath, mustExist = false)
                fileSystem.atomicMove(tmpPath, ckptPath)
            }.onFailure {
                runCatching { fileSystem.delete(tmpPath, mustExist = false) }
            }
        }

        internal fun extractHttpStatusCode(t: Throwable): Int? =
            generateSequence(t) { it.cause }
                .mapNotNull { err ->
                    err.message?.let { msg ->
                        HTTP_STATUS_CODE_RE.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    }
                }
                .firstOrNull()

        internal fun headerValueIgnoreCase(headers: Map<String, List<String>>, name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()?.trim()

        internal fun parseContentRangeTotalBytes(contentRangeHeader: String?): Long? {
            val clean = contentRangeHeader?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val m = CONTENT_RANGE_TOTAL_RE.find(clean) ?: return null
            return m.groupValues.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L }
        }

        private val EXTRA_AUTH_QUERY_PARAMS = setOf(
            "x-plex-token",
            "x-emby-token",
            "x-mediabrowser-token",
            "token",
            "tok",
            "api_key",
            "apikey",
            "auth",
            "access_token",
            "auth_token",
            "key",
            "secret",
            "password",
            "pass",
            "pwd",
            "username",
            "user",
            "mac",
            "session",
            "session_id",
            "sessionid",
            "sid",
            "jwt",
            "signature",
            "sig",
        )
        private val AUTH_HEADER_NAMES = setOf(
            "x-plex-token",
            "authorization",
            "x-emby-token",
            "x-mediabrowser-token",
            "cookie",
        )
        private val FALLBACK_USERINFO_RE = Regex("""^(https?://)([^/@\s]+@)(.+)$""", RegexOption.IGNORE_CASE)
        private val FALLBACK_QUERY_AUTH_RE = Regex(
            """([?&])(?:x-plex-token|x-emby-token|x-mediabrowser-token|token|tok|api_key|apikey|auth|access_token|auth_token|key|secret|password|pass|pwd|username|user|mac|session|session_id|sessionid|sid|jwt|signature|sig)=[^&#]*""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Strips embedded HTTP userinfo and auth query parameters from [rawUrl] so persisted
         * Room `VodDownloadEntity` rows never store plaintext tokens or passwords.
         * Opaque non-HTTP references (e.g. `xtream:vod:...`) and `{M3U_TOKEN}` placeholders are preserved.
         */
        fun stripAuthFromUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            val low = trimmed.lowercase()
            if (!low.startsWith("http://") && !low.startsWith("https://")) {
                return trimmed
            }
            val parsed = trimmed.toParsedHttpUrlOrNull()
            if (parsed != null) {
                val builder = parsed.newBuilder()
                if (parsed.encodedUsername.isNotEmpty() && parsed.username != StreamUrlResolver.PLACEHOLDER_BASIC_AUTH) {
                    builder.username("")
                }
                if (parsed.encodedPassword.isNotEmpty()) {
                    builder.password("")
                }
                val keysToRemove = LinkedHashSet<String>()
                for (i in 0 until parsed.querySize) {
                    val key = parsed.queryParameterName(i)
                    val valStr = parsed.queryParameterValue(i).orEmpty()
                    if (valStr in PLACEHOLDER_VALUES) continue
                    if (key.lowercase() in EXTRA_AUTH_QUERY_PARAMS ||
                        StreamUrlResolver.isShortCredentialQueryParam(parsed, i)
                    ) {
                        keysToRemove.add(key)
                    }
                }
                for (k in keysToRemove) {
                    builder.removeAllQueryParameters(k)
                }
                return builder.build().toString()
            }
            var out = FALLBACK_USERINFO_RE.replace(trimmed) { mr -> "${mr.groupValues[1]}${mr.groupValues[3]}" }
            out = FALLBACK_QUERY_AUTH_RE.replace(out) { mr -> mr.groupValues[1] }
                .replace("?&", "?")
                .replace("&&", "&")
                .trimEnd('?', '&')
            return out
        }

        fun sanitizeSubtitleSidecarsJson(rawJson: String): String {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty() || trimmed == "[]") return "[]"
            val sidecars = runCatching {
                plexJson.decodeFromString<List<PlexExternalSubtitle>>(trimmed)
            }.getOrNull() ?: return trimmed
            if (sidecars.isEmpty()) return "[]"
            val cleaned = sidecars.map { sub ->
                val raw = sub.url.trim()
                if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                    sub.copy(url = stripAuthFromUrl(raw))
                } else {
                    sub
                }
            }
            return runCatching { plexJson.encodeToString(cleaned) }.getOrDefault(trimmed)
        }

        internal fun isStrictSameOrigin(candidateUrl: String, referenceUrl: String): Boolean {
            val a = candidateUrl.toParsedHttpUrlOrNull() ?: return false
            val b = referenceUrl.toParsedHttpUrlOrNull() ?: return false
            if (a.encodedUsername.isNotEmpty() || a.encodedPassword.isNotEmpty()) return false
            val hostA = a.host.trimEnd('.').lowercase()
            val hostB = b.host.trimEnd('.').lowercase()
            val portA = if (a.port > 0) a.port else if (a.isHttps) 443 else 80
            val portB = if (b.port > 0) b.port else if (b.isHttps) 443 else 80
            return a.scheme.equals(b.scheme, ignoreCase = true) &&
                hostA == hostB &&
                portA == portB
        }

        internal fun filterAuthHeadersForOrigin(
            targetUrl: String,
            trustedOriginUrl: String?,
            headers: Map<String, String>,
        ): Map<String, String> {
            if (headers.isEmpty()) return emptyMap()
            val sameOrigin = !trustedOriginUrl.isNullOrBlank() && isStrictSameOrigin(targetUrl, trustedOriginUrl)
            if (sameOrigin) return headers
            return headers.filterKeys { it.trim().lowercase() !in AUTH_HEADER_NAMES }
        }

        internal fun redactDownloadError(
            rawMessage: String,
            secrets: SourceSecrets,
            extraTokens: Collection<String> = emptyList(),
        ): String {
            var out = StreamUrlResolver.redactSecretsForLog(rawMessage, secrets)
            for (tok in extraTokens) {
                val clean = tok.trim()
                if (clean.length >= 3) {
                    out = out.replace(clean, "***")
                    val enc = runCatching { urlEncodeFormUtf8(clean) }.getOrNull()
                    if (!enc.isNullOrBlank() && enc != clean) {
                        out = out.replace(enc, "***")
                    }
                }
            }
            return out
        }

        fun sanitizeIdComponent(raw: String): String {
            val clean = SmbRecordingStorage.sanitizeAsciiFileComponent(raw, 160, "vod")
            require(clean.isNotBlank() && clean != "." && clean != "..") { "Invalid download ID" }
            return clean
        }

        fun buildLegacyDownloadId(profileId: String, itemKind: String, itemId: String): String =
            sanitizeIdComponent("${profileId}_${itemKind}_$itemId")

        fun buildScopedIptvDownloadId(
            profileId: String,
            sourceId: String,
            itemKind: String,
            itemId: String,
        ): String = sanitizeIdComponent("${profileId}_${sourceId}_${itemKind}_$itemId")

        fun buildScopedPlexDownloadId(
            profileId: String,
            serverMachineId: String,
            plexUserUuid: String,
            itemKind: String,
            ratingKey: String,
        ): String = sanitizeIdComponent(
            "${profileId}_${serverMachineId.ifBlank { "default" }}_${plexUserUuid.ifBlank { "owner" }}_${itemKind}_$ratingKey",
        )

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

        private fun compactIdForFileName(downloadId: String): String {
            val clean = sanitizeIdComponent(downloadId)
            if (clean.length <= 32) return clean
            var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
            for (ch in clean) {
                hash = (hash xor ch.code.toLong()) * 1099511628211L
            }
            val hex = hash.toULong().toString(16).padStart(16, '0')
            return "${clean.take(12)}_${hex}_${clean.takeLast(8)}"
        }

        fun sanitizeDownloadFileName(downloadId: String, title: String, containerExt: String): String {
            val idPart = compactIdForFileName(downloadId)
            val titlePart = SmbRecordingStorage.sanitizeAsciiFileComponent(title, 64, "video")
            val ext = containerExt.trim().lowercase().takeIf { it in ALLOWED_EXTS } ?: "mp4"
            return "${titlePart}_$idPart.$ext"
        }

        fun resolveSafeSiblingPath(downloadsDir: Path, downloadId: String, suffix: String, ext: String): Path {
            val normalizedDir = downloadsDir.normalized()
            val idPart = compactIdForFileName(downloadId)
            val suffixPart = SmbRecordingStorage.sanitizeAsciiFileComponent(suffix, 32, "sidecar")
            val cleanExt = ext.trim().lowercase().filter { it.isLetterOrDigit() }.take(8).ifBlank { "bin" }
            val candidate = (normalizedDir / "${idPart}_${suffixPart}.$cleanExt").normalized()
            require(candidate.parent == normalizedDir) { "Resolved sibling path escaped downloads directory" }
            return candidate
        }

        internal fun isPathInsideDir(rawPath: String, normalizedDir: Path): Boolean {
            val clean = rawPath.trim()
            if (clean.isEmpty() || clean.startsWith("http://", true) || clean.startsWith("https://", true)) return false
            return runCatching { clean.toPath().normalized().parent == normalizedDir }.getOrDefault(false)
        }

        internal fun usedStorageBytes(
            fileSystem: FileSystem,
            normalizedDir: Path,
            excludePaths: Set<Path> = emptySet(),
        ): Long {
            val excluded = excludePaths.mapTo(HashSet()) { it.normalized() }
            val children = fileSystem.listOrNull(normalizedDir).orEmpty()
            var total = 0L
            for (child in children) {
                val norm = child.normalized()
                if (norm in excluded) continue
                if (norm.name.startsWith(".plex_smart_")) continue
                val meta = fileSystem.metadataOrNull(norm) ?: continue
                if (meta.isRegularFile) {
                    total += (meta.size ?: 0L).coerceAtLeast(0L)
                }
            }
            return total
        }

        internal fun deleteLocalPlexSidecarsAndPoster(
            entry: VodDownloadEntity,
            normalizedDir: Path,
            fileSystem: FileSystem,
        ) {
            val sidecars = runCatching {
                plexJson.decodeFromString<List<PlexExternalSubtitle>>(entry.subtitleSidecarsJson)
            }.getOrDefault(emptyList())
            for (sub in sidecars) {
                if (isPathInsideDir(sub.url, normalizedDir)) {
                    runCatching { fileSystem.delete(sub.url.toPath().normalized(), mustExist = false) }
                }
            }
            if (isPathInsideDir(entry.posterUrl, normalizedDir)) {
                runCatching { fileSystem.delete(entry.posterUrl.toPath().normalized(), mustExist = false) }
            }
        }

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
        ): Pair<String, String> {
            val normalizedDir = downloadsDir.normalized()
            val effectiveTrustedOrigin = trustedOriginUrl?.takeIf { it.isNotBlank() }
                ?: posterSourceUrl?.trim()?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            val sidecars = runCatching {
                plexJson.decodeFromString<List<PlexExternalSubtitle>>(entry.subtitleSidecarsJson)
            }.getOrDefault(emptyList())
            val updatedSidecars = if (sidecars.isEmpty()) {
                sidecars
            } else {
                sidecars.mapIndexed { idx, sub ->
                    val rawUrl = sub.url.trim()
                    if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) {
                        return@mapIndexed sub
                    }
                    val normalizedSubUrl = normalizePlexSubtitleDownloadUrl(rawUrl, sub.codec)
                    val parsed = normalizedSubUrl.toParsedHttpUrlOrNull() ?: return@mapIndexed sub
                    if (!StreamUrlResolver.isSafeHttpUrl(normalizedSubUrl)) return@mapIndexed sub
                    val isLan = StreamUrlResolver.isPrivateLanHostString(parsed.host)
                    if (isLan && !allowPrivateLan) return@mapIndexed sub
                    val scopedHeaders = filterAuthHeadersForOrigin(normalizedSubUrl, effectiveTrustedOrigin, authHeaders)
                    val safeSubUrl = if (effectiveTrustedOrigin != null && isStrictSameOrigin(normalizedSubUrl, effectiveTrustedOrigin)) {
                        normalizedSubUrl
                    } else {
                        stripAuthFromUrl(normalizedSubUrl)
                    }
                    val ext = subtitleExtensionForCodec(sub.codec)
                    val suffix = if (sub.streamId > 0L) "sub_${sub.streamId}" else "sub_${sub.codec.ifBlank { "track" }}_$idx"
                    val subTarget = resolveSafeSiblingPath(normalizedDir, downloadId, suffix, ext)
                    val downloaded = downloadBoundedSiblingFile(
                        url = safeSubUrl,
                        targetPath = subTarget,
                        maxBytes = MAX_SUBTITLE_BYTES,
                        fileSystem = fileSystem,
                        openStreamFn = openStreamFn,
                        userAgent = userAgent,
                        headers = scopedHeaders,
                        allowPrivateLan = isLan,
                    )
                    if (downloaded) sub.copy(url = subTarget.toString()) else sub
                }
            }
            val updatedSidecarsJson = if (updatedSidecars.isEmpty()) {
                entry.subtitleSidecarsJson.ifBlank { "[]" }
            } else {
                runCatching { plexJson.encodeToString(updatedSidecars) }.getOrDefault(entry.subtitleSidecarsJson)
            }

            var updatedPosterUrl = entry.posterUrl
            val candidatePoster = posterSourceUrl?.trim()
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: entry.posterUrl.trim()
                    .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            if (candidatePoster != null) {
                val parsed = candidatePoster.toParsedHttpUrlOrNull()
                val isLan = parsed != null && StreamUrlResolver.isPrivateLanHostString(parsed.host)
                if (parsed != null && StreamUrlResolver.isSafeHttpUrl(candidatePoster) && (!isLan || allowPrivateLan)) {
                    val scopedHeaders = filterAuthHeadersForOrigin(candidatePoster, effectiveTrustedOrigin, authHeaders)
                    val safePosterUrl = if (effectiveTrustedOrigin != null && isStrictSameOrigin(candidatePoster, effectiveTrustedOrigin)) {
                        candidatePoster
                    } else {
                        stripAuthFromUrl(candidatePoster)
                    }
                    val posterTarget = resolveSafeSiblingPath(normalizedDir, downloadId, "poster", "jpg")
                    val downloadedPoster = downloadBoundedSiblingFile(
                        url = safePosterUrl,
                        targetPath = posterTarget,
                        maxBytes = MAX_POSTER_BYTES,
                        fileSystem = fileSystem,
                        openStreamFn = openStreamFn,
                        userAgent = userAgent,
                        headers = scopedHeaders,
                        allowPrivateLan = isLan,
                    )
                    if (downloadedPoster) {
                        updatedPosterUrl = posterTarget.toString()
                    }
                }
            }
            return updatedSidecarsJson to updatedPosterUrl
        }

        internal fun normalizePlexSubtitleDownloadUrl(rawUrl: String, codec: String): String {
            if ("/library/streams/" !in rawUrl) return rawUrl
            val out = StringBuilder(rawUrl)
            if ("encoding=" !in rawUrl) {
                out.append(if ('?' in out) "&" else "?").append("encoding=utf-8")
            }
            if (codec.trim().equals("smi", ignoreCase = true) && "format=" !in rawUrl) {
                out.append(if ('?' in out) "&" else "?").append("format=srt")
            }
            return out.toString()
        }

        internal fun subtitleExtensionForCodec(codec: String): String = when (codec.trim().lowercase()) {
            "smi", "srt", "subrip" -> "srt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            "vtt", "webvtt" -> "vtt"
            "pgs", "hdmv_pgs_subtitle" -> "sup"
            "dvd_subtitle", "vobsub" -> "sub"
            else -> codec.trim().lowercase().filter { it.isLetterOrDigit() }.take(8).ifBlank { "srt" }
        }

        private suspend fun downloadBoundedSiblingFile(
            url: String,
            targetPath: Path,
            maxBytes: Long,
            fileSystem: FileSystem,
            openStreamFn: suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse,
            userAgent: String,
            headers: Map<String, String>,
            allowPrivateLan: Boolean,
        ): Boolean {
            val partPath = "${targetPath}.part".toPath()
            var promoted = false
            return try {
                openStreamFn(url, userAgent, headers, allowPrivateLan).use { resp ->
                    if (resp.code !in 200..299) return@use false
                    if (resp.contentLength > maxBytes) return@use false
                    val ct = resp.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                    if ("json" in ct || "html" in ct) return@use false
                    var written = 0L
                    val scratch = Buffer()
                    val sink = fileSystem.sink(partPath).buffer()
                    try {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = resp.source.read(scratch, CHUNK_BYTES)
                            if (read < 0L) break
                            if (read > 0L) {
                                if (written + read > maxBytes) {
                                    scratch.clear()
                                    return@use false
                                }
                                sink.write(scratch, read)
                                written += read
                            }
                        }
                        sink.flush()
                    } finally {
                        runCatching { sink.close() }
                    }
                    if (written <= 0L) {
                        return@use false
                    }
                    if (fileSystem.exists(targetPath)) {
                        fileSystem.delete(targetPath, mustExist = false)
                    }
                    fileSystem.atomicMove(partPath, targetPath)
                    promoted = true
                    true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            } finally {
                if (!promoted) {
                    runCatching { fileSystem.delete(partPath, mustExist = false) }
                }
            }
        }
    }
}
