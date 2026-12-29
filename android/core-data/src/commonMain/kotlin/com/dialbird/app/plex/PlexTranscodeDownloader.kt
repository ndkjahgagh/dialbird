package com.dialbird.app.plex

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.vod.useCancellableResponse
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.platformFileSystem
import com.dialbird.app.data.platformFreeSpaceReserveBytes
import com.dialbird.app.data.platformIoDispatcher
import com.dialbird.app.data.platformUsableSpaceBytes
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.vod.ConcurrentDownloadCoordinator
import com.dialbird.app.vod.DownloadPromotion
import com.dialbird.app.vod.HttpRangeTransferEngine
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.OfflineSidecarFetcher
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.BufferedSink
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/**
 * Resumable segment-checkpointed Space-Saver downloader for Plex Intel Alder Lake-N QSV
 * transcoded downloads (`TRANSCODED_1080P_8M`, `TRANSCODED_720P_4M`, `TRANSCODED_480P_2M`).
 *
 * Pulls HLS playlists (`subtitles=none`, `autoAdjustQuality=0`, `location=lan|wan`, explicit
 * bitrate & resolution cap), downloads optional `EXT-X-MAP` init segment and media segments
 * sequentially into a `.part` file with `.ckpt` segment-count checkpointing strictly inside
 * [downloadsDir], downloads external subtitle sidecars & poster artwork locally, and ALWAYS
 * invokes `PlexClient.stopTranscodeSession` in `finally` so Unraid QSV sessions never leak.
 */
class PlexTranscodeDownloader(
    private val dao: VodDownloadDao,
    private val downloadsDir: Path,
    private val plexClient: PlexClient,
    private val fileSystem: FileSystem = platformFileSystem(),
    private val ioDispatcher: CoroutineDispatcher = platformIoDispatcher,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val isWifiConnected: () -> Boolean = { true },
    private val defaultMaxStorageBytes: Long = 0L,
    internal val textFetcher: (suspend (url: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> String)? = null,
    internal val streamOpener: (suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse)? = null,
    private val initialPollDelayMs: Long = DEFAULT_PLAYLIST_POLL_INITIAL_MS,
    private val maxPollDelayMs: Long = DEFAULT_PLAYLIST_POLL_MAX_MS,
    private val maxStallPolls: Int = DEFAULT_MAX_STALL_POLLS,
    private val maxPlaylistWaitMs: Long = DEFAULT_MAX_PLAYLIST_WAIT_MS,
    private val maxTransientPlaylistErrors: Int = DEFAULT_MAX_TRANSIENT_POLL_ERRORS,
    private val sleeper: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val maxStorageBytesProvider: (() -> Long)? = null,
    private val usableSpaceBytesProvider: (Path) -> Long = { path ->
        if (fileSystem === FileSystem.SYSTEM) platformUsableSpaceBytes(path) else -1L
    },
    private val freeSpaceReserveBytes: Long = platformFreeSpaceReserveBytes(),
    private val maxSegmentRetries: Int = DEFAULT_MAX_SEGMENT_RETRIES,
) {
    private fun transferKey(cleanId: String): String = "${downloadsDir.normalized()}|$cleanId"

    data class ParsedMediaPlaylist(
        val initSegmentUri: String?,
        val segmentUris: List<String>,
        val hasEndList: Boolean,
        val keyUris: List<String> = emptyList(),
    )

    data class TranscodeCheckpoint(
        val completedSegmentCount: Int,
        val partByteOffset: Long,
        val sessionIdentity: String = "",
        val sessionStopped: Boolean = false,
    )

    suspend fun enqueue(
        downloadId: String,
        profileId: String = UserProfileEntity.DEFAULT_ID,
        item: PlexMediaItem,
        mode: PlexDownloadMode,
        baseUrl: String,
        token: String,
        subtitleSidecarsJson: String = "[]",
        markersJson: String = "[]",
        plexServerMachineId: String = "",
        plexUserUuid: String = "",
        effectiveSection: String? = null,
        effectiveRating: String? = null,
    ): VodDownloadEntity {
        require(mode != PlexDownloadMode.ORIGINAL) {
            "PlexTranscodeDownloader requires a transcoded PlexDownloadMode"
        }
        val cleanId = VodDownloadManager.sanitizeIdComponent(downloadId)
        val isEpisode = item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()
        val itemKind = if (isEpisode) "plex_episode" else "plex_movie"
        val title = if (item.grandparentTitle.isNotBlank() && item.parentIndex != null && item.index != null) {
            "${item.grandparentTitle} · S${item.parentIndex}E${item.index} · ${item.title}"
        } else {
            item.title
        }
        val normalizedDir = downloadsDir.normalized()
        // Controlled transcode streams request container=mpegts, so persist as .ts.
        val existing = dao.getById(cleanId)
        if (existing != null) {
            val priorVersion = OfflineDownloadMetadataCodec.decode(existing.markersJson).plexVersionKey
            require(priorVersion.isEmpty() || priorVersion == VodDownloadManager.plexVersionKey(item.primaryMedia)) {
                VodDownloadManager.ERR_PLEX_VERSION_MISSING
            }
            require(existing.profileId == profileId.ifBlank { UserProfileEntity.DEFAULT_ID } &&
                existing.itemId == item.ratingKey && existing.itemKind == itemKind &&
                existing.plexServerMachineId == plexServerMachineId && existing.plexUserUuid == plexUserUuid &&
                existing.downloadMode == mode.name) { "A different Plex download owns this file" }
        }
        if (existing != null && !ConcurrentDownloadCoordinator.hasActiveTransfer(transferKey(cleanId))) {
            DownloadPromotion.recover(dao, fileSystem, normalizedDir, existing, nowMs())?.let { return it }
        }
        val existingPath = existing?.let {
            OfflineSidecarFetcher.rebasePathIntoDir(
                rawPath = it.localPath,
                normalizedDir = normalizedDir,
                fileSystem = fileSystem,
                checkPartSuffix = true,
            )
        }
        if (existing != null && existing.status == VodDownloadEntity.STATUS_COMPLETED &&
            existingPath != null && fileSystem.exists(existingPath)) return existing
        val desiredTargetPath = resolveSafeTargetPath(cleanId, title, "ts")
        // M26: Reuse existing non-completed .ts targetPath on title rename so .part/.ckpt are never orphaned.
        val targetPath = if (existing != null &&
            existing.status != VodDownloadEntity.STATUS_COMPLETED &&
            existingPath != null &&
            existingPath.parent == normalizedDir &&
            existingPath.name.endsWith(".ts", ignoreCase = true)
        ) {
            existingPath
        } else {
            if (existingPath != null && existingPath.parent == normalizedDir && existingPath != desiredTargetPath) {
                runCatching { fileSystem.delete("${existingPath}.part".toPath(), mustExist = false) }
                runCatching { fileSystem.delete("${existingPath}.ckpt".toPath(), mustExist = false) }
            }
            desiredTargetPath
        }
        val partPath = "${targetPath}.part".toPath()
        val partSize = if (fileSystem.exists(partPath)) (fileSystem.metadata(partPath).size ?: 0L) else 0L

        val incomingEnvelope = OfflineDownloadMetadataCodec.decode(markersJson)
        val resolvedRating = effectiveRating?.trim()?.takeIf { it.isNotEmpty() }
            ?: item.contentRating.trim().takeIf { it.isNotEmpty() }
            ?: incomingEnvelope.contentRating.trim().takeIf { it.isNotEmpty() }
            ?: ""
        val resolvedRatingKnown = resolvedRating.isNotEmpty() ||
            effectiveRating != null ||
            incomingEnvelope.ratingKnown
        val resolvedSubtitle = effectiveSection?.takeIf { it.isNotBlank() }
            ?: item.librarySectionTitle

        val resolvedMarkersJson = OfflineDownloadMetadataCodec.encode(
            markersJsonOrEmpty = markersJson,
            markers = item.markers,
            plexVersionKey = VodDownloadManager.plexVersionKey(item.primaryMedia),
            contentRating = resolvedRating,
            ratingKnown = resolvedRatingKnown,
            serverIdentity = plexServerMachineId,
            userIdentity = plexUserUuid,
        )
        val part = item.primaryPart
        val resolvedSidecarsJson = if (subtitleSidecarsJson.trim().let { it.isEmpty() || it == "[]" } &&
            part != null &&
            baseUrl.isNotBlank()
        ) {
            val sidecars = part.toOfflineSidecarSubtitles(baseUrl = baseUrl, token = "")
            runCatching { plexJson.encodeToString(sidecars) }.getOrDefault("[]")
        } else {
            VodDownloadManager.sanitizeSubtitleSidecarsJson(subtitleSidecarsJson.ifBlank { "[]" })
        }
        val safePoster = existing?.posterUrl?.takeIf { VodDownloadManager.isPathInsideDir(it, normalizedDir) }.orEmpty()

        val entity = VodDownloadEntity(
            downloadId = cleanId,
            profileId = profileId.ifBlank { UserProfileEntity.DEFAULT_ID },
            sourceId = "plex",
            itemKind = itemKind,
            itemId = item.ratingKey,
            seriesId = item.grandparentRatingKey.takeIf { it.isNotBlank() },
            seasonNumber = item.parentIndex ?: 0,
            episodeNumber = item.index ?: 0,
            title = title,
            subtitle = resolvedSubtitle,
            posterUrl = safePoster,
            streamRef = "",
            localPath = targetPath.toString(),
            bytesDownloaded = partSize,
            totalBytes = existing?.totalBytes ?: -1L,
            status = VodDownloadEntity.STATUS_QUEUED,
            errorDetail = "",
            updatedAtEpochMs = nowMs(),
            downloadMode = mode.name,
            subtitleSidecarsJson = resolvedSidecarsJson,
            markersJson = resolvedMarkersJson,
            plexServerMachineId = plexServerMachineId,
            plexUserUuid = plexUserUuid,
        )
        dao.upsert(entity)
        return entity
    }

    suspend fun downloadTranscoded(
        downloadId: String,
        item: PlexMediaItem,
        mode: PlexDownloadMode,
        config: PlexConfig,
        baseUrl: String,
        routeTier: PlexRouteTier = PlexRouteTier.WAN,
        userUuid: String? = null,
        wifiOnly: Boolean = false,
        maxStorageBytes: Long = maxStorageBytesProvider?.invoke() ?: defaultMaxStorageBytes,
        selectedAudioStreamId: Long? = null,
        sessionIdentifier: String = "",
        platform: String = PlexClient.PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        tokenOverride: String? = null,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
    ): VodDownloadEntity {
        require(mode != PlexDownloadMode.ORIGINAL) {
            "PlexTranscodeDownloader requires a transcoded PlexDownloadMode"
        }
        val cleanId = VodDownloadManager.sanitizeIdComponent(downloadId)
        // Generate a fresh session identifier per run when none is explicitly provided so a resumed
        // run after stopTranscodeSession never splices segments across two server transcode sessions.
        val effectiveSessionIdentifier = sessionIdentifier.trim().ifEmpty {
            "dialbird-dl-$cleanId-${PlatformCrypto.generateUuid().replace("-", "").take(12)}"
        }
        val normalizedDir = downloadsDir.normalized()
        val key = "${normalizedDir}|${cleanId}"
        // PC-7: Snapshot control epoch before dispatching/claiming so a concurrent pause/cancel
        // during startup preempts registration instead of being wiped out.
        val startEpoch = ConcurrentDownloadCoordinator.currentControlEpoch(key)
        return withContext(ioDispatcher) {
            ConcurrentDownloadCoordinator.withClaim(key) {
                downloadTranscodedClaimed(
                    cleanId = cleanId,
                    transferKey = key,
                    startEpoch = startEpoch,
                    effectiveSessionIdentifier = effectiveSessionIdentifier,
                    normalizedDir = normalizedDir,
                    item = item,
                    mode = mode,
                    config = config,
                    baseUrl = baseUrl,
                    routeTier = routeTier,
                    userUuid = userUuid,
                    wifiOnly = wifiOnly,
                    maxStorageBytes = maxStorageBytes,
                    selectedAudioStreamId = selectedAudioStreamId,
                    platform = platform,
                    platformVersion = platformVersion,
                    device = device,
                    deviceName = deviceName,
                    tokenOverride = tokenOverride,
                    deviceCapabilities = deviceCapabilities,
                    ffmpegAudioAvailable = ffmpegAudioAvailable,
                )
            }
        }
    }

    private suspend fun downloadTranscodedClaimed(
        cleanId: String,
        transferKey: String,
        startEpoch: Long,
        effectiveSessionIdentifier: String,
        normalizedDir: Path,
        item: PlexMediaItem,
        mode: PlexDownloadMode,
        config: PlexConfig,
        baseUrl: String,
        routeTier: PlexRouteTier,
        userUuid: String?,
        wifiOnly: Boolean,
        maxStorageBytes: Long,
        selectedAudioStreamId: Long?,
        platform: String,
        platformVersion: String,
        device: String,
        deviceName: String,
        tokenOverride: String?,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
    ): VodDownloadEntity {
        val rawEntry = dao.getById(cleanId)
            ?: throw IllegalArgumentException("Unknown VOD download id: $cleanId")
        DownloadPromotion.recover(dao, fileSystem, normalizedDir, rawEntry, nowMs())?.let { return it }
        val (entry, rebasedPath) = com.dialbird.app.vod.OfflineSidecarFetcher.rebaseEntryForDownload(
            entry = rawEntry,
            normalizedDir = normalizedDir,
            fileSystem = fileSystem,
        )
        if (rebasedPath != null && entry != rawEntry) {
            dao.upsert(entry)
        }
        val targetPath = rebasedPath ?: entry.localPath.toPath().normalized()
        require(targetPath.parent == normalizedDir) { "Download target outside downloads directory" }
        if (entry.status == VodDownloadEntity.STATUS_COMPLETED && fileSystem.exists(targetPath)) {
            return entry
        }
        val priorVersion = OfflineDownloadMetadataCodec.decode(entry.markersJson).plexVersionKey
        require(priorVersion.isEmpty() || priorVersion == VodDownloadManager.plexVersionKey(item.primaryMedia)) {
            VodDownloadManager.ERR_PLEX_VERSION_MISSING
        }
        fileSystem.createDirectories(normalizedDir)

        val partPath = "${targetPath}.part".toPath()
        val ckptPath = "${targetPath}.ckpt".toPath()
        require(partPath.parent == normalizedDir && ckptPath.parent == normalizedDir) {
            "Download temp/checkpoint path escaped downloads directory"
        }

        val job = currentCoroutineContext()[Job]
        while (true) {
            when (val reg = ConcurrentDownloadCoordinator.tryRegisterActiveTransfer(transferKey, job, startEpoch)) {
                is ConcurrentDownloadCoordinator.TransferRegistration.Registered -> break
                is ConcurrentDownloadCoordinator.TransferRegistration.AlreadyActive -> {
                    reg.existingJob.join()
                    return dao.getById(cleanId) ?: entry
                }
                is ConcurrentDownloadCoordinator.TransferRegistration.Preempted -> {
                    if (reg.cancelled) {
                        runCatching { fileSystem.delete(partPath, mustExist = false) }
                        runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                        runCatching { fileSystem.delete(targetPath, mustExist = false) }
                        val cancelled = entry.copy(
                            bytesDownloaded = 0L,
                            totalBytes = entry.totalBytes,
                            status = VodDownloadEntity.STATUS_CANCELLED,
                            errorDetail = "",
                            updatedAtEpochMs = nowMs(),
                        )
                        withContext(NonCancellable) { dao.upsert(cancelled) }
                        return cancelled
                    }
                    if (entry.status == VodDownloadEntity.STATUS_PAUSED) {
                        return entry
                    }
                    val partSize = fileSystem.metadataOrNull(partPath)?.size?.coerceAtLeast(0L) ?: 0L
                    val paused = entry.copy(
                        bytesDownloaded = partSize,
                        totalBytes = entry.totalBytes,
                        status = VodDownloadEntity.STATUS_PAUSED,
                        errorDetail = "",
                        updatedAtEpochMs = nowMs(),
                    )
                    withContext(NonCancellable) { dao.upsert(paused) }
                    return paused
                }
            }
        }

        val cleanBase = PlexClient.normalizeServerBaseUrl(baseUrl)
        val token = tokenOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: config.effectiveTokenForUser(
                userUuid = userUuid,
                strict = config.hasTrackedHomeUsers || !userUuid.isNullOrBlank(),
            )
        val clientId = config.clientIdentifier.ifBlank { "dialbird" }
        val allowPrivateLan = resolveAllowPrivateLan(cleanBase, routeTier)

        var startRequestDispatched = false
        var completedMedia: VodDownloadEntity? = null
        val createdSidecars = mutableListOf<Path>()
        var currentDownloaded = 0L
        fun discardStoppedSession() {
            runCatching { fileSystem.delete(partPath, mustExist = false) }
            runCatching { fileSystem.delete(ckptPath, mustExist = false) }
            currentDownloaded = fileSystem.metadataOrNull(partPath)?.size ?: 0L
        }
        var completedCount = 0
        var partSink: BufferedSink? = null
        var expectedSessionIdentity = ""
        var dirtyCheckpoint = false
        var segmentsSinceCheckpoint = 0
        var lastCheckpointMs = nowMs()

        fun closePartSink(swallowFlushErrors: Boolean = true) {
            val s = partSink ?: return
            partSink = null
            var flushError: Exception? = null
            try {
                s.flush()
            } catch (e: Exception) {
                flushError = e
            } finally {
                runCatching { s.close() }
            }
            if (!swallowFlushErrors && flushError != null) {
                throw flushError
            }
        }

        fun openOrReusePartSink(append: Boolean): BufferedSink {
            val existingSink = partSink
            if (existingSink != null) return existingSink
            val created = (if (append && fileSystem.exists(partPath)) fileSystem.appendingSink(partPath) else fileSystem.sink(partPath)).buffer()
            partSink = created
            return created
        }

        fun resetPartAndCheckpoint() {
            closePartSink()
            runCatching { fileSystem.delete(partPath, mustExist = false) }
            runCatching { fileSystem.delete(ckptPath, mustExist = false) }
            currentDownloaded = 0L
            completedCount = 0
            segmentsSinceCheckpoint = 0
            dirtyCheckpoint = false
        }

        suspend fun flushCheckpointAndProgress(
            hasEndList: Boolean,
            totalSegments: Int,
            sessionStopped: Boolean = false,
            updateDao: Boolean = true,
        ) {
            partSink?.flush()
            if (expectedSessionIdentity.isNotEmpty() && (dirtyCheckpoint || sessionStopped)) {
                writeCheckpoint(
                    ckptPath,
                    TranscodeCheckpoint(
                        completedSegmentCount = completedCount,
                        partByteOffset = currentDownloaded,
                        sessionIdentity = expectedSessionIdentity,
                        sessionStopped = sessionStopped,
                    ),
                )
                dirtyCheckpoint = false
                segmentsSinceCheckpoint = 0
                lastCheckpointMs = nowMs()
            }
            if (updateDao) {
                val reportedTotal = if (hasEndList) {
                    if (completedCount in 1 until totalSegments) {
                        (currentDownloaded * totalSegments.toLong()) / completedCount.toLong()
                    } else {
                        currentDownloaded
                    }
                } else {
                    -1L
                }
                dao.updateProgress(
                    downloadId = cleanId,
                    bytesDownloaded = currentDownloaded,
                    totalBytes = reportedTotal,
                    status = VodDownloadEntity.STATUS_DOWNLOADING,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )
            }
        }

        val dirKey = normalizedDir.toString()
        val ownPaths = setOf(targetPath, partPath, ckptPath)
        var cachedQuotaGen = -1L
        var cachedInactiveDiskBytes = 0L
        fun currentOtherUsedBytes(forceRefreshDisk: Boolean = false): Long {
            if (maxStorageBytes <= 0L) return 0L
            val gen = ConcurrentDownloadCoordinator.quotaDirGeneration(dirKey)
            if (forceRefreshDisk || gen != cachedQuotaGen) {
                val snap = ConcurrentDownloadCoordinator.quotaDirSnapshot(dirKey, excludeTransferKey = transferKey)
                cachedInactiveDiskBytes = OfflineSidecarFetcher.usedStorageBytes(
                    fileSystem = fileSystem,
                    normalizedDir = normalizedDir,
                    excludePaths = snap.allActivePaths + ownPaths,
                )
                cachedQuotaGen = snap.generation
                return cachedInactiveDiskBytes + snap.otherActiveBytes
            }
            return cachedInactiveDiskBytes +
                ConcurrentDownloadCoordinator.otherActiveBytes(dirKey, excludeTransferKey = transferKey)
        }

        val initialPartBytesForQuota = fileSystem.metadataOrNull(partPath)?.size?.coerceAtLeast(0L) ?: 0L
        ConcurrentDownloadCoordinator.registerActiveQuotaPaths(dirKey, transferKey, ownPaths, initialPartBytesForQuota)

        // The compiler copies a finally block to every exit of its try, so the many exits live in their own function.
        suspend fun transfer(): VodDownloadEntity = try {
            val existingCkpt = readCheckpoint(ckptPath)
            val existingPartSize = if (fileSystem.exists(partPath)) {
                (fileSystem.metadata(partPath).size ?: 0L).coerceAtLeast(0L)
            } else {
                0L
            }
            currentDownloaded = existingPartSize
            ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, currentDownloaded)

            if (token.isBlank()) {
                val failed = entry.copy(
                    bytesDownloaded = existingPartSize,
                    status = VodDownloadEntity.STATUS_FAILED,
                    errorDetail = "Missing Plex Home user token",
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    dao.upsert(failed)
                }
                return failed
            }

            if (wifiOnly && !isWifiConnected()) {
                val paused = entry.copy(
                    bytesDownloaded = existingPartSize,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = VodDownloadManager.ERR_WIFI_REQUIRED,
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    dao.upsert(paused)
                }
                return paused
            }

            if (maxStorageBytes > 0L && currentOtherUsedBytes(forceRefreshDisk = true) + existingPartSize >= maxStorageBytes) {
                val failed = entry.copy(
                    bytesDownloaded = existingPartSize,
                    status = VodDownloadEntity.STATUS_FAILED,
                    errorDetail = VodDownloadManager.ERR_QUOTA_EXCEEDED,
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    dao.upsert(failed)
                }
                return failed
            }
            // M23: Free-space reserve guard before starting transcode download.
            val initialFreeBytes = usableSpaceBytesProvider(normalizedDir)
            if (initialFreeBytes in 0L until freeSpaceReserveBytes) {
                val failed = entry.copy(
                    bytesDownloaded = existingPartSize,
                    status = VodDownloadEntity.STATUS_FAILED,
                    errorDetail = VodDownloadManager.ERR_INSUFFICIENT_STORAGE,
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    runSuspendCatching { dao.upsert(failed) }
                }
                return failed
            }

            val part = item.primaryPart
            val (mediaIdx, partIdx) = resolveMediaAndPartIndices(item, part)
            expectedSessionIdentity = buildSessionIdentity(
                ratingKey = item.ratingKey,
                mode = mode,
                mediaIndex = mediaIdx,
                partIndex = partIdx,
                audioStreamId = selectedAudioStreamId,
                sessionIdentifier = effectiveSessionIdentifier,
            )

            if (existingCkpt != null &&
                !existingCkpt.sessionStopped &&
                existingPartSize > 0L &&
                existingCkpt.sessionIdentity.isNotEmpty() &&
                existingCkpt.sessionIdentity == expectedSessionIdentity
            ) {
                if (existingPartSize > existingCkpt.partByteOffset && existingCkpt.partByteOffset >= 0L) {
                    val resizeOk = runCatching {
                        fileSystem.openReadWrite(partPath).use { handle ->
                            handle.resize(existingCkpt.partByteOffset)
                        }
                        (fileSystem.metadataOrNull(partPath)?.size ?: -1L) == existingCkpt.partByteOffset
                    }.getOrDefault(false)
                    if (resizeOk) {
                        currentDownloaded = existingCkpt.partByteOffset
                        completedCount = existingCkpt.completedSegmentCount.coerceAtLeast(0)
                    } else {
                        resetPartAndCheckpoint()
                    }
                } else if (existingPartSize == existingCkpt.partByteOffset) {
                    currentDownloaded = existingCkpt.partByteOffset
                    completedCount = existingCkpt.completedSegmentCount.coerceAtLeast(0)
                } else {
                    // Truncated or corrupted .part relative to checkpoint -> restart cleanly
                    resetPartAndCheckpoint()
                }
            } else {
                if (existingPartSize > 0L) {
                    runCatching { fileSystem.delete(partPath, mustExist = false) }
                }
                if (existingCkpt != null || fileSystem.exists(ckptPath)) {
                    runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                }
                currentDownloaded = 0L
                completedCount = 0
            }

            dao.updateProgress(
                downloadId = cleanId,
                bytesDownloaded = currentDownloaded,
                totalBytes = entry.totalBytes,
                status = VodDownloadEntity.STATUS_DOWNLOADING,
                errorDetail = "",
                updatedAtEpochMs = nowMs(),
            )

            val headers = PlexClient.buildPlexHeaders(
                token = token,
                clientIdentifier = clientId,
                platform = platform,
                extraHeaders = mapOf("X-Plex-Session-Identifier" to effectiveSessionIdentifier),
                platformVersion = platformVersion,
                device = device,
                deviceName = deviceName,
            )
            val request = PlexTranscodeRequest(
                baseUrl = cleanBase,
                clientIdentifier = clientId,
                sessionIdentifier = effectiveSessionIdentifier,
                ratingKey = item.ratingKey,
                maxVideoBitrateKbps = mode.bitrateKbps,
                videoResolution = mode.maxResolution,
                controlledTranscode = true,
                audioStreamId = selectedAudioStreamId,
                mediaIndex = mediaIdx,
                partIndex = partIdx,
                location = PlexClient.transcodeLocationForTier(routeTier),
                platform = platform,
                platformVersion = platformVersion,
                device = device,
                deviceName = deviceName,
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
            )
            val decisionUrl = PlexClient.buildTranscodeDecisionUrl(request, token = "")
            val startUrl = PlexClient.buildTranscodeStartUrl(request, token = "")

            // Pre-flight /decision registration required by PMS 1.29+/1.40+ before start.m3u8.
            if (isCancelRequested(transferKey)) {
                runCatching { fileSystem.delete(partPath, mustExist = false) }
                runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                runCatching { fileSystem.delete(targetPath, mustExist = false) }
                val cancelled = entry.copy(
                    bytesDownloaded = 0L,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_CANCELLED,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) { dao.upsert(cancelled) }
                return cancelled
            }
            if (isPauseRequested(transferKey)) {
                val paused = entry.copy(
                    bytesDownloaded = currentDownloaded,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) { dao.upsert(paused) }
                return paused
            }
            try {
                preflightTranscodeDecision(decisionUrl, cleanBase, headers, allowPrivateLan)
            } catch (cancelled: CancellationException) {
                // The server may have registered a session before cancellation.
                startRequestDispatched = true
                throw cancelled
            }
            // A timeout or error reading the playlist does not tell us whether PMS started.
            startRequestDispatched = true
            val masterText = fetchPlaylistText(startUrl, cleanBase, headers, allowPrivateLan)
            val variantUrl = extractVariantPlaylistUrl(startUrl, masterText, mode.bitrateKbps)
            val (mediaPlaylistUrl, initialMediaText) = if (variantUrl != null) {
                validatePlaylistOrSegmentUrl(variantUrl, cleanBase, allowPrivateLan)
                variantUrl to fetchPlaylistText(variantUrl, cleanBase, headers, allowPrivateLan)
            } else {
                startUrl to masterText
            }
            var parsedPlaylist = parseMediaPlaylist(mediaPlaylistUrl, initialMediaText)
            for (keyUri in parsedPlaylist.keyUris) {
                validatePlaylistOrSegmentUrl(keyUri, cleanBase, allowPrivateLan)
            }

            // If a resumed checkpoint has completedCount ahead of the server playlist (e.g., server
            // started a fresh transcode session from segment 0), reset cleanly rather than stalling
            // or splicing segments across incompatible transcode sessions.
            if (completedCount > 0 && parsedPlaylist.segmentUris.size < completedCount) {
                resetPartAndCheckpoint()
            }

            var initWritten = completedCount > 0
            var totalSegments = parsedPlaylist.segmentUris.size

            val pollStartMs = nowMs()
            var pollDelayMs = initialPollDelayMs.coerceAtLeast(0L)
            val effectiveMaxPollDelayMs = maxPollDelayMs.coerceAtLeast(pollDelayMs)
            var stallPolls = 0
            var transientErrors = 0
            var pausedForWifi = false

            var pausedForStorage = false
            var bytesSinceFreeSpaceCheck = 0L

            suspend fun appendSegmentWithRetry(
                segmentUrl: String,
                appendOnFirstAttempt: Boolean,
                startOffset: Long,
            ): Long {
                val maxAttempts = maxSegmentRetries.coerceAtLeast(0) + 1
                var attempt = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (isPauseOrCancelRequested(transferKey)) {
                        throw CancellationException("Transcode download paused or cancelled")
                    }
                    val sink = openOrReusePartSink(append = if (attempt == 0) appendOnFirstAttempt else startOffset > 0L)
                    try {
                        val after = appendSegmentToPart(
                            transferKey = transferKey,
                            segmentUrl = segmentUrl,
                            serverBaseUrl = cleanBase,
                            sink = sink,
                            headers = headers,
                            allowPrivateLan = allowPrivateLan,
                            otherUsedBytesProvider = { currentOtherUsedBytes() },
                            currentDownloaded = startOffset,
                            maxStorageBytes = maxStorageBytes,
                            onProgressBytes = { written ->
                                ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, written)
                            },
                        )
                        ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, after)
                        return after
                    } catch (err: IOException) {
                        val canRetry = attempt + 1 < maxAttempts &&
                            !isPauseOrCancelRequested(transferKey) &&
                            !isSecurityBlockError(err) &&
                            err !is QuotaExceededException &&
                            !HttpRangeTransferEngine.isOutOfSpaceError(err)
                        if (!canRetry) throw err
                        closePartSink(swallowFlushErrors = false)
                        if (startOffset > 0L && !fileSystem.exists(partPath)) {
                            throw IOException("Plex transcode partial file missing before segment retry (expected $startOffset bytes)")
                        }
                        if (fileSystem.exists(partPath)) {
                            fileSystem.openReadWrite(partPath).use { handle ->
                                val actualSize = handle.size()
                                when {
                                    actualSize > startOffset -> {
                                        handle.resize(startOffset)
                                        if (handle.size() != startOffset) {
                                            throw IOException("Failed to truncate Plex transcode partial file to $startOffset bytes")
                                        }
                                    }
                                    actualSize < startOffset -> {
                                        throw IOException(
                                            "Plex transcode partial file truncated ($actualSize < $startOffset bytes) before segment retry",
                                        )
                                    }
                                }
                            }
                        }
                        ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, startOffset)
                        val backoffMs = (500L shl attempt).coerceAtMost(2_000L)
                        attempt++
                        sleeper(backoffMs)
                    }
                }
            }

            while (true) {
                currentCoroutineContext().ensureActive()
                if (isPauseOrCancelRequested(transferKey)) break
                if (wifiOnly && !isWifiConnected()) {
                    pausedForWifi = true
                    break
                }

                // Write EXT-X-MAP init segment once at the start of .part
                if (!initWritten && completedCount == 0 && parsedPlaylist.initSegmentUri != null) {
                    currentCoroutineContext().ensureActive()
                    validatePlaylistOrSegmentUrl(parsedPlaylist.initSegmentUri!!, cleanBase, allowPrivateLan)
                    currentDownloaded = appendSegmentWithRetry(
                        segmentUrl = parsedPlaylist.initSegmentUri!!,
                        appendOnFirstAttempt = false,
                        startOffset = 0L,
                    )
                    initWritten = true
                    dirtyCheckpoint = true
                    flushCheckpointAndProgress(
                        hasEndList = parsedPlaylist.hasEndList,
                        totalSegments = parsedPlaylist.segmentUris.size,
                        updateDao = false,
                    )
                }

                totalSegments = parsedPlaylist.segmentUris.size
                if (completedCount > 0 && totalSegments < completedCount) {
                    resetPartAndCheckpoint()
                    ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, 0L)
                    initWritten = false
                    continue
                }

                var downloadedInPass = 0
                while (completedCount < totalSegments) {
                    currentCoroutineContext().ensureActive()
                    if (isPauseOrCancelRequested(transferKey)) break
                    if (wifiOnly && !isWifiConnected()) {
                        pausedForWifi = true
                        break
                    }

                    val segIdx = completedCount
                    val segUrl = parsedPlaylist.segmentUris[segIdx]
                    validatePlaylistOrSegmentUrl(segUrl, cleanBase, allowPrivateLan)

                    val segStartOffset = currentDownloaded
                    currentDownloaded = appendSegmentWithRetry(
                        segmentUrl = segUrl,
                        appendOnFirstAttempt = segIdx > 0 || parsedPlaylist.initSegmentUri != null || segStartOffset > 0L,
                        startOffset = segStartOffset,
                    )
                    bytesSinceFreeSpaceCheck += (currentDownloaded - segStartOffset).coerceAtLeast(0L)
                    completedCount = segIdx + 1
                    downloadedInPass++
                    segmentsSinceCheckpoint++
                    dirtyCheckpoint = true

                    if (bytesSinceFreeSpaceCheck >= FREE_SPACE_RECHECK_BYTES) {
                        bytesSinceFreeSpaceCheck = 0L
                        val freeNow = usableSpaceBytesProvider(normalizedDir)
                        if (freeNow in 0L until freeSpaceReserveBytes) {
                            pausedForStorage = true
                            break
                        }
                    }

                    val now = nowMs()
                    val shouldFlushBatch = segmentsSinceCheckpoint >= CHECKPOINT_BATCH_SEGMENTS ||
                        (now - lastCheckpointMs) >= CHECKPOINT_BATCH_INTERVAL_MS ||
                        completedCount >= totalSegments
                    if (shouldFlushBatch) {
                        flushCheckpointAndProgress(
                            hasEndList = parsedPlaylist.hasEndList,
                            totalSegments = totalSegments,
                        )
                    }
                }

                if (pausedForWifi || pausedForStorage || isPauseOrCancelRequested(transferKey)) break
                if (parsedPlaylist.hasEndList) break

                if (downloadedInPass > 0) {
                    stallPolls = 0
                    pollDelayMs = initialPollDelayMs.coerceAtLeast(0L)
                } else {
                    stallPolls++
                    if (stallPolls > maxStallPolls.coerceAtLeast(0)) {
                        if (parsedPlaylist.segmentUris.isEmpty()) {
                            throw IOException("Plex transcode HLS playlist contained no media segments")
                        }
                        throw IOException("Plex transcode HLS playlist stalled without #EXT-X-ENDLIST")
                    }
                }
                if (maxPlaylistWaitMs > 0L && (nowMs() - pollStartMs) >= maxPlaylistWaitMs) {
                    throw IOException("Timed out waiting for Plex transcode HLS #EXT-X-ENDLIST")
                }

                if (pollDelayMs > 0L) {
                    sleeper(pollDelayMs)
                }
                currentCoroutineContext().ensureActive()
                if (isPauseOrCancelRequested(transferKey)) break
                if (wifiOnly && !isWifiConnected()) {
                    pausedForWifi = true
                    break
                }

                val nextMediaText = try {
                    val fetched = fetchPlaylistText(mediaPlaylistUrl, cleanBase, headers, allowPrivateLan)
                    transientErrors = 0
                    fetched
                } catch (err: Throwable) {
                    if (err is CancellationException || isSecurityBlockError(err)) throw err
                    transientErrors++
                    if (transientErrors > maxTransientPlaylistErrors.coerceAtLeast(0)) throw err
                    pollDelayMs = nextBackoffDelayMs(pollDelayMs, effectiveMaxPollDelayMs)
                    continue
                }

                val nextParsed = parseMediaPlaylist(mediaPlaylistUrl, nextMediaText)
                for (keyUri in nextParsed.keyUris) {
                    validatePlaylistOrSegmentUrl(keyUri, cleanBase, allowPrivateLan)
                }
                if ((initWritten || completedCount > 0) && nextParsed.initSegmentUri != parsedPlaylist.initSegmentUri) {
                    throw IOException("Blocked changed Plex initialization segment")
                }
                if (nextParsed.segmentUris.size < completedCount || (0 until completedCount).any { index ->
                        nextParsed.segmentUris[index] != parsedPlaylist.segmentUris[index]
                    }) throw IOException("Plex changed the downloaded segment sequence")
                val grew = nextParsed.segmentUris.size > parsedPlaylist.segmentUris.size ||
                    (nextParsed.hasEndList && !parsedPlaylist.hasEndList)
                parsedPlaylist = nextParsed
                if (!grew && downloadedInPass == 0) {
                    pollDelayMs = nextBackoffDelayMs(pollDelayMs, effectiveMaxPollDelayMs)
                } else if (grew) {
                    stallPolls = 0
                    pollDelayMs = initialPollDelayMs.coerceAtLeast(0L)
                }
            }

            if (parsedPlaylist.segmentUris.isEmpty() && !pausedForWifi && !isPauseOrCancelRequested(transferKey)) {
                throw IOException("Plex transcode HLS playlist contained no media segments")
            }

            if (isCancelRequested(transferKey)) {
                closePartSink()
                runCatching { fileSystem.delete(partPath, mustExist = false) }
                runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                runCatching { fileSystem.delete(targetPath, mustExist = false) }
                val cancelled = entry.copy(
                    bytesDownloaded = 0L,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_CANCELLED,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )
                dao.upsert(cancelled)
                return cancelled
            }

            if (pausedForWifi || pausedForStorage || isPauseRequested(transferKey) || !parsedPlaylist.hasEndList || completedCount < parsedPlaylist.segmentUris.size) {
                closePartSink()
                discardStoppedSession()
                val paused = entry.copy(
                    bytesDownloaded = currentDownloaded,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = when {
                        pausedForStorage -> VodDownloadManager.ERR_INSUFFICIENT_STORAGE
                        pausedForWifi -> VodDownloadManager.ERR_WIFI_REQUIRED
                        else -> ""
                    },
                    updatedAtEpochMs = nowMs(),
                )
                runSuspendCatching { dao.upsert(paused) }
                return paused
            }

            closePartSink(swallowFlushErrors = false)
            val finalSize = currentDownloaded
            val media = entry.copy(
                bytesDownloaded = finalSize, totalBytes = finalSize,
                status = VodDownloadEntity.STATUS_COMPLETED, errorDetail = "", updatedAtEpochMs = nowMs(),
            )
            withContext(NonCancellable) {
                completedMedia = DownloadPromotion.commit(dao, fileSystem, targetPath, media)
            }

            // M91: Rebuild or rebase subtitle sidecar URLs onto the active route origin before fetching.
            val rebasedSidecarsJson = rebaseSubtitleSidecarsForRoute(
                entry = entry,
                item = item,
                config = config,
                cleanBase = cleanBase,
                normalizedDir = normalizedDir,
            )
            val remainingQuotaForSidecars = if (maxStorageBytes > 0L) {
                (maxStorageBytes - currentOtherUsedBytes(forceRefreshDisk = true) - finalSize).coerceAtLeast(0L)
            } else {
                Long.MAX_VALUE
            }
            val posterSourceUrl = item.thumb.takeIf { it.isNotBlank() }?.let { thumbPath ->
                PlexClient.buildImageUrl(cleanBase, thumbPath, token = "")
            }
            val (updatedSidecarsJson, updatedPosterUrl) = com.dialbird.app.vod.OfflineSidecarFetcher.downloadPlexSidecarsAndPoster(
                downloadId = cleanId,
                entry = entry.copy(subtitleSidecarsJson = rebasedSidecarsJson),
                downloadsDir = normalizedDir,
                fileSystem = fileSystem,
                openStreamFn = { url, ua, hdrs, allowLan ->
                    openStream(
                        url = url,
                        userAgent = ua,
                        headers = hdrs,
                        allowPrivateLan = allowLan,
                        serverBaseUrl = cleanBase,
                        enforceSameOrigin = false,
                    )
                },
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                authHeaders = headers,
                allowPrivateLan = allowPrivateLan,
                posterSourceUrl = posterSourceUrl,
                trustedOriginUrl = cleanBase,
                remainingQuotaBytes = remainingQuotaForSidecars,
                networkAllowed = { !wifiOnly || isWifiConnected() },
                onFileCreated = { createdSidecars.add(it) },
            )

            val done = entry.copy(
                posterUrl = updatedPosterUrl,
                subtitleSidecarsJson = updatedSidecarsJson,
                bytesDownloaded = finalSize,
                totalBytes = finalSize,
                status = VodDownloadEntity.STATUS_COMPLETED,
                errorDetail = "",
                updatedAtEpochMs = nowMs(),
            )
            withContext(NonCancellable) {
                dao.upsert(done)
                completedMedia = done
                createdSidecars.clear()
            }
            return done
        } catch (c: CancellationException) {
            closePartSink()
            if (completedMedia != null) {
                for (path in createdSidecars) runCatching { fileSystem.delete(path, mustExist = false) }
                throw c
            }
            if (isCancelRequested(transferKey)) {
                runCatching { fileSystem.delete(partPath, mustExist = false) }
                runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                runCatching { fileSystem.delete(targetPath, mustExist = false) }
                withContext(NonCancellable) {
                    dao.updateProgress(cleanId, 0L, entry.totalBytes, VodDownloadEntity.STATUS_CANCELLED, "", nowMs())
                }
            } else {
                discardStoppedSession()
                withContext(NonCancellable) {
                    dao.updateProgress(cleanId, currentDownloaded, entry.totalBytes, VodDownloadEntity.STATUS_PAUSED, "", nowMs())
                }
            }
            throw c
        } catch (t: Throwable) {
            if (t is DownloadPromotion.Pending) throw t
            closePartSink()
            if (completedMedia != null) {
                for (path in createdSidecars) runCatching { fileSystem.delete(path, mustExist = false) }
                return checkNotNull(completedMedia)
            }
            if (isCancelRequested(transferKey)) {
                runCatching { fileSystem.delete(partPath, mustExist = false) }
                runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                runCatching { fileSystem.delete(targetPath, mustExist = false) }
                val cancelled = entry.copy(
                    bytesDownloaded = 0L,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_CANCELLED,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    dao.upsert(cancelled)
                }
                return cancelled
            }
            if (isPauseRequested(transferKey)) {
                discardStoppedSession()
                val paused = entry.copy(
                    bytesDownloaded = currentDownloaded,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    dao.upsert(paused)
                }
                return paused
            }
            discardStoppedSession()
            if (HttpRangeTransferEngine.isOutOfSpaceError(t)) {
                val paused = entry.copy(
                    bytesDownloaded = currentDownloaded,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = VodDownloadManager.ERR_INSUFFICIENT_STORAGE,
                    updatedAtEpochMs = nowMs(),
                )
                withContext(NonCancellable) {
                    runSuspendCatching { dao.upsert(paused) }
                }
                return paused
            }
            val safeErr = VodDownloadManager.redactDownloadError(
                t.message ?: t::class.simpleName ?: "Transcode download error",
                SourceSecrets(),
                extraTokens = listOf(token),
            )
            val failed = entry.copy(
                bytesDownloaded = currentDownloaded,
                totalBytes = entry.totalBytes,
                status = VodDownloadEntity.STATUS_FAILED,
                errorDetail = safeErr,
                updatedAtEpochMs = nowMs(),
            )
            withContext(NonCancellable) {
                runSuspendCatching { dao.upsert(failed) }
            }
            return failed
        }

        return try {
            transfer()
        } finally {
            closePartSink()
            try {
                if (startRequestDispatched) {
                    withContext(NonCancellable) {
                        kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                            runSuspendCatching {
                                plexClient.stopTranscodeSession(
                                    baseUrl = cleanBase,
                                    token = token,
                                    clientIdentifier = clientId,
                                    sessionIdentifier = effectiveSessionIdentifier,
                                    platform = platform,
                                    platformVersion = platformVersion,
                                    device = device,
                                    deviceName = deviceName,
                                )
                            }
                        }
                    }
                }
            } finally {
                ConcurrentDownloadCoordinator.unregisterActiveQuota(dirKey, transferKey)
                ConcurrentDownloadCoordinator.unregisterActiveTransfer(transferKey, job)
            }
        }
    }

    suspend fun pause(downloadId: String, userInitiated: Boolean = false) {
        val cleanId = VodDownloadManager.sanitizeIdComponent(downloadId)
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
                        errorDetail = if (userInitiated) VodDownloadManager.ERR_USER_PAUSED else "",
                        updatedAtEpochMs = nowMs(),
                    )
                }
            }
        } finally {
            ConcurrentDownloadCoordinator.finishPauseRequest(key)
        }
    }

    /**
     * M154: Reconcile stale DOWNLOADING/QUEUED transcoded Plex rows left behind by process death.
     */
    suspend fun reconcileInterruptedDownloads(): Int = withContext(ioDispatcher) {
        val normalizedDir = downloadsDir.normalized()
        var reconciled = 0
        for (row in dao.getAll()) {
            if (row.status != VodDownloadEntity.STATUS_DOWNLOADING &&
                row.status != VodDownloadEntity.STATUS_QUEUED
            ) {
                continue
            }
            if (row.sourceId != "plex" || row.downloadMode == PlexDownloadMode.ORIGINAL.name) continue
            val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(row.downloadId) }.getOrNull() ?: continue
            val key = "${normalizedDir}|${cleanId}"
            if (ConcurrentDownloadCoordinator.hasActiveTransfer(key) || ConcurrentDownloadCoordinator.isClaimed(key)) {
                continue
            }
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
                    fileSystem.metadataOrNull("${targetPath}.part".toPath())?.size?.coerceAtLeast(0L) ?: 0L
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

    suspend fun cancel(downloadId: String, deleteRecord: Boolean = false): Boolean {
        val cleanId = VodDownloadManager.sanitizeIdComponent(downloadId)
        val normalizedDir = downloadsDir.normalized()
        val key = "${normalizedDir}|${cleanId}"
        val signal = ConcurrentDownloadCoordinator.requestCancel(key)
        try {
            runCatching { signal.responseToClose?.close() }
            val jobToCancel = signal.jobToCancel
            if (jobToCancel != null && jobToCancel !== currentCoroutineContext()[Job]) {
                jobToCancel.cancelAndJoin()
            } else {
                jobToCancel?.cancel()
            }
            return ConcurrentDownloadCoordinator.withClaim(key) {
                val entry = dao.getById(cleanId)
                if (entry != null) {
                    if (!VodDownloadManager.deleteMediaFiles(entry, normalizedDir, fileSystem)) return@withClaim false
                    VodDownloadManager.deleteLocalPlexSidecarsAndPoster(entry, normalizedDir, fileSystem)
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

    internal fun resolveSafeTargetPath(downloadId: String, title: String, containerExt: String): Path {
        val safeBase = VodDownloadManager.sanitizeDownloadFileName(downloadId, title, containerExt)
        val normalizedDir = downloadsDir.normalized()
        val candidate = (normalizedDir / safeBase).normalized()
        require(candidate.parent == normalizedDir) { "Resolved transcode target escaped downloads directory" }
        return candidate
    }

    private suspend fun preflightTranscodeDecision(
        decisionUrl: String,
        serverBaseUrl: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
    ): Boolean {
        validatePlaylistOrSegmentUrl(decisionUrl, serverBaseUrl, allowPrivateLan)
        val scopedHeaders = headersForPlexOrigin(decisionUrl, serverBaseUrl, headers)
        val custom = textFetcher
        if (custom != null) {
            val raw = try {
                custom(decisionUrl, scopedHeaders, allowPrivateLan)
            } catch (c: CancellationException) {
                throw c
            } catch (err: Throwable) {
                if (isSecurityBlockError(err)) throw err
                return false
            }
            val trimmed = raw.trim()
            if (trimmed.startsWith("{")) {
                val parsed = runCatching { PlexClient.parseTranscodeDecisionResponse(trimmed) }.getOrNull()
                if (parsed != null && parsed.generalDecisionCode >= 2000) {
                    throw IOException(
                        parsed.generalDecisionText.ifBlank { "Plex transcode decision rejected (${parsed.generalDecisionCode})" },
                    )
                }
                return parsed != null
            }
            return false
        }
        val parsedBase = serverBaseUrl.toParsedHttpUrlOrNull()
            ?: throw IOException("Invalid Plex server URL")
        val resp = plexClient.httpClient.executeRawAsync(
            HttpRequestSpec(
                url = decisionUrl,
                method = "GET",
                headers = scopedHeaders,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowPrivateLan,
                    lanOnly = false,
                    rootOriginHost = parsedBase.host,
                ),
                maxResponseBytes = MAX_PLAYLIST_BYTES,
                registerWithSyncRequests = false,
            ),
        )
        if (resp.finalUrl.isNotBlank() &&
            (!isZoneSafeUrl(resp.finalUrl, allowPrivateLan) || !isStrictSameOrigin(resp.finalUrl, serverBaseUrl))
        ) {
            throw IOException("Blocked cross-origin Plex decision redirect")
        }
        if (resp.code == 401 || resp.code == 403) {
            throw PlexHttpException(resp.code, "Plex transcode decision HTTP ${resp.code}")
        }
        if (resp.code == 404 || resp.code == 405 || resp.code == 501) {
            return false
        }
        if (resp.code !in 200..299) {
            throw PlexHttpException(resp.code, "Plex transcode decision HTTP ${resp.code}")
        }
        val trimmed = resp.bodyText.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching { PlexClient.parseTranscodeDecisionResponse(trimmed) }.getOrNull()
            if (parsed != null && parsed.generalDecisionCode >= 2000) {
                throw IOException(
                    parsed.generalDecisionText.ifBlank { "Plex transcode decision rejected (${parsed.generalDecisionCode})" },
                )
            }
        }
        return true
    }

    private suspend fun fetchPlaylistText(
        url: String,
        serverBaseUrl: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
    ): String {
        validatePlaylistOrSegmentUrl(url, serverBaseUrl, allowPrivateLan)
        val scopedHeaders = headersForPlexOrigin(url, serverBaseUrl, headers)
        val custom = textFetcher
        if (custom != null) return custom(url, scopedHeaders, allowPrivateLan)
        val parsedBase = serverBaseUrl.toParsedHttpUrlOrNull()
            ?: throw IOException("Invalid Plex server URL")
        val resp = plexClient.httpClient.executeRawAsync(
            HttpRequestSpec(
                url = url,
                method = "GET",
                headers = scopedHeaders,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowPrivateLan,
                    lanOnly = false,
                    rootOriginHost = parsedBase.host,
                ),
                maxResponseBytes = MAX_PLAYLIST_BYTES,
                registerWithSyncRequests = false,
            ),
        )
        if (resp.code !in 200..299) {
            throw IOException("Plex transcode playlist HTTP ${resp.code}")
        }
        if (resp.finalUrl.isNotBlank() &&
            (!isZoneSafeUrl(resp.finalUrl, allowPrivateLan) || !isStrictSameOrigin(resp.finalUrl, serverBaseUrl))
        ) {
            throw IOException("Blocked cross-origin Plex playlist redirect")
        }
        return resp.bodyText
    }

    private suspend fun openStream(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
        serverBaseUrl: String,
        enforceSameOrigin: Boolean = true,
    ): HttpBufferedResponse {
        if (enforceSameOrigin) {
            validatePlaylistOrSegmentUrl(url, serverBaseUrl, allowPrivateLan)
        } else if (!isZoneSafeUrl(url, allowPrivateLan)) {
            throw IOException("Blocked unsafe Plex resource URL")
        }
        val scopedHeaders = headersForPlexOrigin(url, serverBaseUrl, headers)
        val safeUrl = if (isStrictSameOrigin(url, serverBaseUrl)) {
            url
        } else {
            VodDownloadManager.stripAuthFromUrl(url)
        }
        val custom = streamOpener
        val resp = if (custom != null) {
            custom(safeUrl, userAgent, scopedHeaders, allowPrivateLan)
        } else {
            plexClient.httpClient.openStreamBufferedAsync(
                url = safeUrl,
                userAgent = userAgent,
                headers = scopedHeaders,
                longCatalogImport = true,
                allowPrivateLan = allowPrivateLan,
            )
        }
        if (resp.finalUrl.isNotBlank()) {
            val zoneOk = isZoneSafeUrl(resp.finalUrl, allowPrivateLan)
            val originOk = !enforceSameOrigin || isStrictSameOrigin(resp.finalUrl, serverBaseUrl)
            if (!zoneOk || !originOk) {
                runCatching { resp.close() }
                throw IOException("Blocked cross-origin or unsafe Plex redirect")
            }
        }
        return resp
    }

    private suspend fun appendSegmentToPart(
        transferKey: String,
        segmentUrl: String,
        serverBaseUrl: String,
        sink: BufferedSink,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
        otherUsedBytesProvider: () -> Long,
        currentDownloaded: Long,
        maxStorageBytes: Long,
        onProgressBytes: (Long) -> Unit,
    ): Long {
        var totalWritten = currentDownloaded
        openStream(
            url = segmentUrl,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
            serverBaseUrl = serverBaseUrl,
            enforceSameOrigin = true,
        ).useCancellableResponse use@{ resp ->
            if (!ConcurrentDownloadCoordinator.attachActiveResponse(transferKey, resp)) {
                runCatching { resp.close() }
                throw CancellationException("Transcode download paused or cancelled")
            }
            try {
                // No Range was sent. Partial or bodyless responses cannot complete a segment.
                if (resp.code != 200) {
                    throw IOException("Plex transcode segment HTTP ${resp.code}")
                }
                if (maxStorageBytes > 0L && resp.contentLength > 0L && otherUsedBytesProvider() + totalWritten + resp.contentLength > maxStorageBytes) {
                    throw QuotaExceededException()
                }
                if (HttpRangeTransferEngine.isSuspiciousNonMediaContentType(resp.contentType)) {
                    throw IOException("Non-media Plex segment response")
                }
                // Peek across short network reads before touching the checkpointed sink.
                val prefix = resp.source.peek().run {
                    request(64L)
                    readByteArray(minOf(buffer.size, 64L))
                }
                if (HttpRangeTransferEngine.isNonMediaPayloadPrefix(prefix, prefix.size)) {
                    throw IOException("Invalid Plex media segment")
                }
                val scratch = Buffer()
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (isPauseOrCancelRequested(transferKey)) {
                        throw CancellationException("Transcode download paused or cancelled")
                    }
                    val read = resp.source.read(scratch, CHUNK_BYTES)
                    if (isPauseOrCancelRequested(transferKey)) {
                        throw CancellationException("Transcode download paused or cancelled")
                    }
                    if (read < 0L) break
                    if (read > 0L) {
                        if (maxStorageBytes > 0L && otherUsedBytesProvider() + totalWritten + read > maxStorageBytes) {
                            scratch.clear()
                            throw QuotaExceededException()
                        }
                        sink.write(scratch, read)
                        totalWritten += read
                        onProgressBytes(totalWritten)
                    }
                }
                val received = totalWritten - currentDownloaded
                if (received <= 0L || (resp.contentLength >= 0L && received != resp.contentLength)) {
                    throw IOException("Empty or incomplete Plex media segment")
                }
                // B-H5: Flush each completed segment to disk immediately so a subsequent segment
                // retry never splices over un-flushed buffered bytes.
                sink.flush()
            } finally {
                ConcurrentDownloadCoordinator.detachActiveResponseIfSame(transferKey, resp)
            }
        }
        return totalWritten
    }

    private fun readCheckpoint(ckptPath: Path): TranscodeCheckpoint? {
        if (!fileSystem.exists(ckptPath)) return null
        val text = runCatching { fileSystem.read(ckptPath) { readUtf8() } }.getOrNull()?.trim() ?: return null
        val parts = text.split(':', limit = 4)
        if (parts.size < 2) return null
        val count = parts[0].toIntOrNull() ?: return null
        val offset = parts[1].toLongOrNull() ?: return null
        if (count < 0 || offset < 0L) return null
        val identity = if (parts.size >= 3) parts[2].trim() else ""
        val stopped = parts.size >= 4 && parts[3].trim().equals("stopped", ignoreCase = true)
        return TranscodeCheckpoint(
            completedSegmentCount = count,
            partByteOffset = offset,
            sessionIdentity = identity,
            sessionStopped = stopped,
        )
    }

    private fun writeCheckpoint(ckptPath: Path, checkpoint: TranscodeCheckpoint) {
        val tmpPath = "${ckptPath}.tmp".toPath()
        fileSystem.write(tmpPath) {
            val payload = buildString {
                append(checkpoint.completedSegmentCount)
                append(':')
                append(checkpoint.partByteOffset)
                if (checkpoint.sessionIdentity.isNotEmpty() || checkpoint.sessionStopped) {
                    append(':')
                    append(checkpoint.sessionIdentity)
                }
                if (checkpoint.sessionStopped) {
                    append(":stopped")
                }
            }
            writeUtf8(payload)
        }
        moveAtomically(tmpPath, ckptPath)
    }

    private fun moveAtomically(source: Path, target: Path) {
        try {
            fileSystem.atomicMove(source, target)
        } catch (err: IOException) {
            if (!fileSystem.exists(source)) throw err
            runCatching { fileSystem.delete(target, mustExist = false) }
            fileSystem.atomicMove(source, target)
        }
    }

    internal fun resolveAllowPrivateLan(baseUrl: String, routeTier: PlexRouteTier): Boolean {
        if (routeTier == PlexRouteTier.RELAY) return false
        if (!routeTier.isRemote) return true
        val parsed = baseUrl.toParsedHttpUrlOrNull() ?: return false
        return StreamUrlResolver.isPrivateLanHostString(parsed.host) ||
            LanHostAddressPolicy.isTailscaleMagicDnsHost(parsed.host) ||
            LanArtworkOriginPolicy.pinnedLanOriginFor(
                parsed.host,
                parsed.port,
                LanArtworkOriginPolicy.configuredLanOrigins(),
            ) != null
    }

    private fun validatePlaylistOrSegmentUrl(url: String, serverBaseUrl: String, allowPrivateLan: Boolean) {
        if (!isZoneSafeUrl(url, allowPrivateLan)) {
            throw IOException("Blocked unsafe Plex HLS URL")
        }
        if (!isStrictSameOrigin(url, serverBaseUrl)) {
            throw IOException("Blocked cross-origin Plex HLS URL")
        }
    }

    private fun resolveMediaAndPartIndices(item: PlexMediaItem, mediaPart: PlexMediaPart?): Pair<Int, Int> {
        if (mediaPart == null) return 0 to 0
        if (mediaPart.id > 0L) {
            item.media.forEachIndexed { mIdx, version ->
                val pIdx = version.parts.indexOfFirst { it.id == mediaPart.id }
                if (pIdx >= 0) return mIdx to pIdx
            }
        }
        if (mediaPart.key.isNotBlank()) {
            item.media.forEachIndexed { mIdx, version ->
                val pIdx = version.parts.indexOfFirst { it.key == mediaPart.key }
                if (pIdx >= 0) return mIdx to pIdx
            }
        }
        return 0 to 0
    }

    private fun isPauseRequested(transferKey: String): Boolean =
        ConcurrentDownloadCoordinator.isPauseRequested(transferKey)
    private fun isCancelRequested(transferKey: String): Boolean =
        ConcurrentDownloadCoordinator.isCancelRequested(transferKey)
    private fun isPauseOrCancelRequested(transferKey: String): Boolean =
        ConcurrentDownloadCoordinator.isPauseOrCancelRequested(transferKey)

    private fun isSecurityBlockError(err: Throwable): Boolean =
        err.message?.startsWith("Blocked ", ignoreCase = true) == true

    private fun nextBackoffDelayMs(currentMs: Long, maxMs: Long): Long {
        val cap = maxMs.coerceAtLeast(1L)
        val base = if (currentMs <= 0L) initialPollDelayMs.coerceAtLeast(1L) else currentMs * 2L
        return base.coerceAtMost(cap)
    }

    private class QuotaExceededException : IOException(VodDownloadManager.ERR_QUOTA_EXCEEDED)

    companion object {
        private const val CHUNK_BYTES = 64L * 1024L
        private const val MAX_PLAYLIST_BYTES = 16L * 1024L * 1024L
        private const val CHECKPOINT_BATCH_SEGMENTS = 10
        private const val CHECKPOINT_BATCH_INTERVAL_MS = 2_000L
        const val DEFAULT_PLAYLIST_POLL_INITIAL_MS = 500L
        const val DEFAULT_PLAYLIST_POLL_MAX_MS = 4_000L
        const val DEFAULT_MAX_STALL_POLLS = 30
        const val DEFAULT_MAX_PLAYLIST_WAIT_MS = 4L * 60L * 60L * 1000L
        const val DEFAULT_MAX_TRANSIENT_POLL_ERRORS = 5
        private val plexJson = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
        private val bandwidthRe = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
        private val quotedUriRe = Regex("""URI\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
        private val unquotedUriRe = Regex("""URI\s*=\s*([^,\s]+)""", RegexOption.IGNORE_CASE)
        private val keyMethodRe = Regex("""METHOD\s*=\s*"?([^",\s]+)"?""", RegexOption.IGNORE_CASE)
        private val byterangeAttrRe = Regex("""\bBYTERANGE\s*=""", RegexOption.IGNORE_CASE)
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        internal fun buildSessionIdentity(
            ratingKey: String,
            mode: PlexDownloadMode,
            mediaIndex: Int,
            partIndex: Int,
            audioStreamId: Long?,
            sessionIdentifier: String,
        ): String {
            val raw = "${ratingKey.trim()}|${mode.name}|$mediaIndex|$partIndex|${audioStreamId ?: -1L}|${sessionIdentifier.trim()}"
            val digest = PlatformCrypto.sha256(raw.encodeToByteArray())
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
        }

        internal fun isZoneSafeUrl(url: String, allowPrivateLan: Boolean): Boolean =
            if (allowPrivateLan) {
                StreamUrlResolver.isSafeHttpUrl(url)
            } else {
                StreamUrlResolver.isPublicNonLanHttpUrl(url)
            }

        internal fun isStrictSameOrigin(candidateUrl: String, serverBaseUrl: String): Boolean =
            VodDownloadManager.isStrictSameOrigin(candidateUrl, serverBaseUrl)

        internal fun headersForPlexOrigin(
            targetUrl: String,
            serverBaseUrl: String,
            headers: Map<String, String>,
        ): Map<String, String> =
            VodDownloadManager.filterAuthHeadersForOrigin(targetUrl, serverBaseUrl, headers)

        fun extractVariantPlaylistUrl(
            masterUrl: String,
            masterBody: String,
            targetBitrateKbps: Int = 0,
        ): String? {
            val lines = masterBody.lineSequence().map { it.trim() }.toList()
            val variants = ArrayList<Pair<Int, String>>()
            var pendingBandwidth = -1
            for (line in lines) {
                if (line.isEmpty()) continue
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    pendingBandwidth = bandwidthRe.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                } else if (pendingBandwidth >= 0 && !line.startsWith("#")) {
                    val resolved = resolveHlsUri(masterUrl, line)
                    if (resolved.isNotBlank()) {
                        variants.add(pendingBandwidth to resolved)
                    }
                    pendingBandwidth = -1
                } else if (line.startsWith("#")) {
                    // Other directive
                }
            }
            if (variants.isEmpty()) return null
            val targetBps = if (targetBitrateKbps > 0) targetBitrateKbps * 1000 else Int.MAX_VALUE
            return variants
                .filter { it.first <= targetBps }
                .maxByOrNull { it.first }
                ?.second
                ?: variants.minByOrNull { it.first }?.second
        }

        fun parseMediaPlaylist(playlistUrl: String, playlistBody: String): ParsedMediaPlaylist {
            var initUri: String? = null
            val keyUris = ArrayList<String>()
            val segments = ArrayList<String>()
            var hasEndList = false
            for (rawLine in playlistBody.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXT-X-BYTERANGE", ignoreCase = true)) {
                    throw IOException("Unsupported HLS #EXT-X-BYTERANGE playlist for offline download")
                }
                if (line.startsWith("#EXT-X-MAP:", ignoreCase = true)) {
                    if (byterangeAttrRe.containsMatchIn(line)) {
                        throw IOException("Unsupported HLS #EXT-X-MAP BYTERANGE playlist for offline download")
                    }
                    val rawRef = quotedUriRe.find(line)?.groupValues?.getOrNull(1)
                        ?: unquotedUriRe.find(line)?.groupValues?.getOrNull(1)
                    if (!rawRef.isNullOrBlank()) {
                        val resolved = resolveHlsUri(playlistUrl, rawRef)
                        if (resolved.isNotBlank()) initUri = resolved
                    }
                    continue
                }
                if (line.startsWith("#EXT-X-KEY:", ignoreCase = true)) {
                    val method = keyMethodRe.find(line)?.groupValues?.getOrNull(1)?.trim()?.uppercase().orEmpty()
                    if (method != "NONE") {
                        throw IOException(
                            "Encrypted HLS playlists (#EXT-X-KEY METHOD=${method.ifEmpty { "UNKNOWN" }}) are not supported for offline download",
                        )
                    }
                    val rawRef = quotedUriRe.find(line)?.groupValues?.getOrNull(1)
                        ?: unquotedUriRe.find(line)?.groupValues?.getOrNull(1)
                    if (!rawRef.isNullOrBlank()) {
                        val resolved = resolveHlsUri(playlistUrl, rawRef)
                        if (resolved.isNotBlank()) keyUris.add(resolved)
                    }
                    continue
                }
                if (line.startsWith("#EXT-X-ENDLIST", ignoreCase = true)) {
                    hasEndList = true
                    continue
                }
                if (line.startsWith("#")) continue
                val resolved = resolveHlsUri(playlistUrl, line)
                if (resolved.isNotBlank()) {
                    segments.add(resolved)
                }
            }
            return ParsedMediaPlaylist(
                initSegmentUri = initUri,
                segmentUris = segments,
                hasEndList = hasEndList,
                keyUris = keyUris,
            )
        }

        fun resolveHlsUri(baseUrl: String, ref: String): String {
            val cleanRef = ref.trim()
            if (cleanRef.isEmpty()) return ""
            if (cleanRef.startsWith("http://", ignoreCase = true) || cleanRef.startsWith("https://", ignoreCase = true)) {
                return cleanRef
            }
            if ("://" in cleanRef) return ""
            val parsed = baseUrl.toParsedHttpUrlOrNull() ?: return ""
            return parsed.resolve(cleanRef)?.toString().orEmpty()
        }

        private const val DEFAULT_MAX_SEGMENT_RETRIES = 3
        private const val FREE_SPACE_RECHECK_BYTES = 64L * 1024L * 1024L

        /**
         * M91: Rebuild or rebase remote subtitle sidecar URLs onto [cleanBase] so resuming a
         * transcoded download on a different LAN/WAN route does not drop subtitles.
         */
        internal fun rebaseSubtitleSidecarsForRoute(
            entry: VodDownloadEntity,
            item: PlexMediaItem,
            config: PlexConfig,
            cleanBase: String,
            normalizedDir: Path? = null,
        ): String {
            val existingSidecars = runCatching {
                plexJson.decodeFromString<List<PlexExternalSubtitle>>(entry.subtitleSidecarsJson.ifBlank { "[]" })
            }.getOrDefault(emptyList())
            val localByStreamId = existingSidecars
                .filter { sub ->
                    val u = sub.url.trim()
                    u.isNotEmpty() &&
                        !u.startsWith("http://", ignoreCase = true) &&
                        !u.startsWith("https://", ignoreCase = true) &&
                        (normalizedDir == null || VodDownloadManager.isPathInsideDir(u, normalizedDir))
                }
                .associateBy { it.streamId }

            val part = item.primaryPart
            if (part != null && cleanBase.isNotBlank()) {
                val built = part.toOfflineSidecarSubtitles(baseUrl = cleanBase, token = "")
                if (built.isNotEmpty()) {
                    val rebuilt = built.map { sub -> localByStreamId[sub.streamId] ?: sub }
                    return runCatching { plexJson.encodeToString(rebuilt) }.getOrDefault(entry.subtitleSidecarsJson)
                }
            }
            if (existingSidecars.isEmpty() || cleanBase.isBlank()) return entry.subtitleSidecarsJson
            val targetOrigin = cleanBase.trim().trimEnd('/')
            val targetParsed = targetOrigin.toParsedHttpUrlOrNull() ?: return entry.subtitleSidecarsJson
            val rebased = existingSidecars.map { sub ->
                val rawUrl = sub.url.trim()
                if (!rawUrl.startsWith("http://", ignoreCase = true) && !rawUrl.startsWith("https://", ignoreCase = true)) {
                    sub
                } else {
                    val parsed = rawUrl.toParsedHttpUrlOrNull()
                    val configuredBases = config.lanBaseUrls + config.tailscaleBaseUrls + config.wanBaseUrls
                    if (parsed != null && configuredBases.any { base -> base.isNotBlank() && isStrictSameOrigin(rawUrl, base) }) {
                        val pathAndQuery = buildString {
                            append(parsed.encodedPath.ifBlank { "/" })
                            parsed.encodedQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
                        }
                        val originStr = buildString {
                            append(targetParsed.scheme).append("://")
                            if (':' in targetParsed.host) {
                                append('[').append(targetParsed.host).append(']')
                            } else {
                                append(targetParsed.host)
                            }
                            val isDefaultPort = (targetParsed.scheme == "http" && targetParsed.port == 80) ||
                                (targetParsed.scheme == "https" && targetParsed.port == 443)
                            if (!isDefaultPort) append(':').append(targetParsed.port)
                        }
                        sub.copy(url = originStr + pathAndQuery)
                    } else {
                        sub
                    }
                }
            }
            return runCatching { plexJson.encodeToString(rebased) }.getOrDefault(entry.subtitleSidecarsJson)
        }
    }
}
