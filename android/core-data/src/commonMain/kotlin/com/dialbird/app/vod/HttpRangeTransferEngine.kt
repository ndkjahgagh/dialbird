package com.dialbird.app.vod

import com.dialbird.app.data.platformFreeSpaceReserveBytes
import com.dialbird.app.data.platformUsableSpaceBytes
import com.dialbird.app.data.config.HeadUnsupportedCache
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.jellyfin.JellyfinClient
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/**
 * Resumable HTTP Range / 206 / 416 transfer engine with bounded per-host polite throttling,
 * checkpoint validator verification, remembered Jellyfin `/Download` -> `/Stream` fallback,
 * concurrent storage quota accounting, and crash-atomic completed-part promotion.
 */
internal class HttpRangeTransferEngine(
    private val dao: VodDownloadDao,
    private val fileSystem: FileSystem,
    private val httpClient: IptvHttpClient,
    private val nowMs: () -> Long,
    private val streamOpener: (suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse)?,
    private val isWifiConnected: () -> Boolean,
    private val maxConcurrentPerIptvHost: Int,
    private val minHostRequestIntervalMs: Long,
    private val baseRateLimitBackoffMs: Long,
    private val maxRateLimitRetries: Int,
    private val delayFn: suspend (Long) -> Unit,
    private val usableSpaceBytesProvider: (Path) -> Long = { path ->
        if (fileSystem === FileSystem.SYSTEM) platformUsableSpaceBytes(path) else -1L
    },
    private val freeSpaceReserveBytes: Long = platformFreeSpaceReserveBytes(),
) {
    private data class HostThrottleState(
        val semaphore: Semaphore,
        val rateMutex: Mutex = Mutex(),
        var lastRequestAtMs: Long = 0L,
        var activeUsers: Int = 0,
    )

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

    private data class Probe416Result(
        val totalBytes: Long?,
        val etag: String,
        val lastModified: String,
    )

    private val throttleLock = SynchronizedObject()
    private val hostThrottles = LinkedHashMap<String, HostThrottleState>()

    internal fun hostThrottleCountForTest(): Int = synchronized(throttleLock) { hostThrottles.size }

    private fun acquireHostThrottle(hostKey: String): HostThrottleState = synchronized(throttleLock) {
        val existing = hostThrottles.remove(hostKey)
        val state = existing ?: HostThrottleState(
            semaphore = Semaphore(permits = maxConcurrentPerIptvHost.coerceAtLeast(1)),
        )
        state.activeUsers++
        hostThrottles[hostKey] = state
        evictIdleHostThrottlesLocked()
        state
    }

    private fun releaseHostThrottle(state: HostThrottleState) {
        synchronized(throttleLock) {
            if (state.activeUsers > 0) {
                state.activeUsers--
            }
            evictIdleHostThrottlesLocked()
        }
    }

    private fun evictIdleHostThrottlesLocked() {
        if (hostThrottles.size <= MAX_HOST_THROTTLES) return
        val iter = hostThrottles.entries.iterator()
        while (hostThrottles.size > MAX_HOST_THROTTLES && iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.activeUsers <= 0) {
                iter.remove()
            }
        }
    }

    private suspend fun enforceHostRateInterval(throttle: HostThrottleState) {
        if (minHostRequestIntervalMs <= 0L) return
        throttle.rateMutex.withLock {
            val now = nowMs()
            val elapsed = now - throttle.lastRequestAtMs
            if (throttle.lastRequestAtMs > 0L && elapsed in 0L until minHostRequestIntervalMs) {
                delayFn(minHostRequestIntervalMs - elapsed)
            }
            throttle.lastRequestAtMs = nowMs()
        }
    }

    suspend fun executeClaimedDownload(
        cleanId: String,
        transferKey: String,
        entry: VodDownloadEntity,
        normalizedDir: Path,
        targetPath: Path,
        partPath: Path,
        ckptPath: Path,
        startEpoch: Long,
        secrets: SourceSecrets,
        preResolutionExtraTokens: Collection<String>,
        resolveRequest: suspend () -> ResolvedPlaybackRequest,
        wifiOnly: Boolean,
        maxStorageBytes: Long,
        posterDownloadUrl: String?,
        posterHeaders: Map<String, String>,
        posterAllowPrivateLan: Boolean,
    ): VodDownloadEntity {
        fileSystem.createDirectories(normalizedDir)
        val dirKey = normalizedDir.toString()
        val job = currentCoroutineContext()[Job]

        while (true) {
            when (val reg = ConcurrentDownloadCoordinator.tryRegisterActiveTransfer(transferKey, job, startEpoch)) {
                is ConcurrentDownloadCoordinator.TransferRegistration.Registered -> break
                is ConcurrentDownloadCoordinator.TransferRegistration.AlreadyActive -> {
                    reg.existingJob.join()
                    return dao.getById(cleanId) ?: entry
                }
                is ConcurrentDownloadCoordinator.TransferRegistration.Preempted -> {
                    val partSize = fileSystem.metadataOrNull(partPath)?.size?.coerceAtLeast(0L) ?: 0L
                    return if (reg.cancelled) {
                        runCatching { fileSystem.delete(partPath, mustExist = false) }
                        runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                        runCatching { fileSystem.delete(targetPath, mustExist = false) }
                        OfflineSidecarFetcher.deleteLocalSidecarsAndPoster(entry, normalizedDir, fileSystem)
                        persistProgress(
                            cleanId = cleanId,
                            fallbackEntry = entry,
                            bytesDownloaded = 0L,
                            totalBytes = entry.totalBytes,
                            status = VodDownloadEntity.STATUS_CANCELLED,
                            errorDetail = "",
                        )
                    } else {
                        persistProgress(
                            cleanId = cleanId,
                            fallbackEntry = entry,
                            bytesDownloaded = partSize,
                            totalBytes = entry.totalBytes,
                            status = VodDownloadEntity.STATUS_PAUSED,
                            errorDetail = "",
                        )
                    }
                }
            }
        }

        val ownPaths = setOf(targetPath, partPath, ckptPath)
        val existingPartBytes = fileSystem.metadataOrNull(partPath)?.size?.coerceAtLeast(0L) ?: 0L
        ConcurrentDownloadCoordinator.registerActiveQuotaPaths(dirKey, transferKey, ownPaths, existingPartBytes)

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

        try {
            if (wifiOnly && !isWifiConnected()) {
                return persistProgress(
                    cleanId = cleanId,
                    fallbackEntry = entry,
                    bytesDownloaded = existingPartBytes,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_PAUSED,
                    errorDetail = VodDownloadManager.ERR_WIFI_REQUIRED,
                )
            }

            if (maxStorageBytes > 0L && currentOtherUsedBytes(forceRefreshDisk = true) + existingPartBytes >= maxStorageBytes) {
                return persistProgress(
                    cleanId = cleanId,
                    fallbackEntry = entry,
                    bytesDownloaded = existingPartBytes,
                    totalBytes = entry.totalBytes,
                    status = VodDownloadEntity.STATUS_FAILED,
                    errorDetail = VodDownloadManager.ERR_QUOTA_EXCEEDED,
                )
            }

            val resolvedReq = try {
                resolveRequest()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                val safeErr = OfflineSidecarFetcher.redactDownloadError(
                    rawMessage = t.message ?: "Failed to resolve download URL",
                    secrets = secrets,
                    extraTokens = preResolutionExtraTokens,
                )
                return withContext(NonCancellable) {
                    persistProgress(
                        cleanId = cleanId,
                        fallbackEntry = entry,
                        bytesDownloaded = existingPartBytes,
                        totalBytes = entry.totalBytes,
                        status = VodDownloadEntity.STATUS_FAILED,
                        errorDetail = safeErr,
                    )
                }
            }

            val reqHeaders = LinkedHashMap<String, String>(resolvedReq.headers)
            if (existingPartBytes > 0L) {
                putHeaderCaseInsensitive(reqHeaders, "Range", "bytes=$existingPartBytes-")
            }

            var currentDownloaded = existingPartBytes
            var totalBytes = entry.totalBytes
            var activeBaseRequest = resolvedReq
            val isIptvSource = entry.sourceId != "plex" && entry.sourceId != "jellyfin"
            val hostKey = resolvedReq.url.toParsedHttpUrlOrNull()?.host?.lowercase()?.ifBlank { entry.sourceId }
                ?: entry.sourceId

            suspend fun <T> withPoliteHostPermit(block: suspend (HostThrottleState?) -> T): T {
                if (!isIptvSource) return block(null)
                val throttle = acquireHostThrottle(hostKey)
                return try {
                    throttle.semaphore.withPermit { block(throttle) }
                } finally {
                    releaseHostThrottle(throttle)
                }
            }

            try {
                dao.updateProgress(
                    downloadId = cleanId,
                    bytesDownloaded = currentDownloaded,
                    totalBytes = totalBytes,
                    status = VodDownloadEntity.STATUS_DOWNLOADING,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                )

                return withPoliteHostPermit { hostThrottle ->
                    var nextExistingBytes = existingPartBytes
                    var nextReqHeaders = reqHeaders
                    var rangeChunks = 0
                    var consecutiveNoProgressRetries = 0
                    var totalMidBodyResumes = 0
                    var bytesAtResumeReset = existingPartBytes
                    var terminalResult: VodDownloadEntity? = null
                    while (terminalResult == null) {
                        if (wifiOnly && !isWifiConnected()) {
                            terminalResult = persistProgress(
                                cleanId = cleanId,
                                fallbackEntry = entry,
                                bytesDownloaded = currentDownloaded,
                                totalBytes = totalBytes,
                                status = VodDownloadEntity.STATUS_PAUSED,
                                errorDetail = VodDownloadManager.ERR_WIFI_REQUIRED,
                            )
                            break
                        }
                        val outcome = try {
                            openStreamRecovering416(
                                transferKey = transferKey,
                                entry = entry,
                                baseRequest = activeBaseRequest,
                                initialHeaders = nextReqHeaders,
                                existingPartBytes = nextExistingBytes,
                                ckptPath = ckptPath,
                                hostThrottle = hostThrottle,
                            )
                        } catch (io: IOException) {
                            // An outage that broke the body usually outlasts the first reconnect.
                            // First opens and HTTP answers still fail at once.
                            val canRetryOpen = totalMidBodyResumes > 0 &&
                                nextExistingBytes > 0L &&
                                extractHttpStatusCode(io) == null &&
                                !isOutOfSpaceError(io) &&
                                !ConcurrentDownloadCoordinator.isPauseOrCancelRequested(transferKey)
                            consecutiveNoProgressRetries++
                            if (!canRetryOpen ||
                                consecutiveNoProgressRetries > MAX_MID_BODY_NO_PROGRESS_RETRIES ||
                                totalMidBodyResumes >= MAX_MID_BODY_RESUMES
                            ) {
                                throw io
                            }
                            totalMidBodyResumes++
                            delayFn(midBodyRetryBackoffMs(consecutiveNoProgressRetries))
                            continue
                        }
                        when (outcome) {
                            is StreamOpenOutcome.AlreadyComplete -> {
                                activeBaseRequest = outcome.activeRequest
                                terminalResult = promoteCompletedDownload(
                                    cleanId = cleanId,
                                    transferKey = transferKey,
                                    entry = entry,
                                    normalizedDir = normalizedDir,
                                    targetPath = targetPath,
                                    partPath = partPath,
                                    ckptPath = ckptPath,
                                    activeReq = outcome.activeRequest,
                                    wifiOnly = wifiOnly,
                                    expectedExactPartSize = outcome.totalBytes,
                                    reportedDownloadedBytes = outcome.totalBytes,
                                    maxStorageBytes = maxStorageBytes,
                                    otherUsedBytes = currentOtherUsedBytes(forceRefreshDisk = true),
                                    posterDownloadUrl = posterDownloadUrl,
                                    posterHeaders = posterHeaders,
                                    posterAllowPrivateLan = posterAllowPrivateLan,
                                )
                            }
                            is StreamOpenOutcome.Opened -> {
                                val activeReq = outcome.activeRequest
                                activeBaseRequest = activeReq
                                val effectiveExistingBytes = if (outcome.resetPartial) 0L else nextExistingBytes
                                if (outcome.resetPartial) {
                                    currentDownloaded = 0L
                                    totalBytes = -1L
                                    ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, 0L)
                                }
                                var continueNextRange = false
                                val chunkOutcome: VodDownloadEntity? = outcome.response.useCancellableResponse use@{ resp ->
                                    if (!ConcurrentDownloadCoordinator.attachActiveResponse(transferKey, resp)) {
                                        runCatching { resp.close() }
                                        throw CancellationException("Download paused or cancelled")
                                    }
                                    try {
                                        val isPartial = !outcome.resetPartial && resp.code == 206 && effectiveExistingBytes > 0L
                                        val rangeSpec = if (resp.code == 206) parseContentRangeSpec(resp.contentRangeHeader) else null
                                        val rangeTotal = rangeSpec?.totalBytes?.takeIf { it > 0L }
                                        // Content-Length describes this slice only. A missing, malformed
                                        // or unknown total cannot prove that a 206 reached the file end.
                                        if (resp.code == 206 &&
                                            (rangeSpec?.start != effectiveExistingBytes || rangeTotal == null)
                                        ) {
                                            throw IOException("Unknown or inconsistent media range")
                                        }
                                        val expectedChunkEndBytes: Long = when {
                                            rangeSpec != null -> (rangeSpec.end + 1L)
                                            resp.contentLength > 0L -> (if (isPartial) effectiveExistingBytes else 0L) + resp.contentLength
                                            else -> -1L
                                        }
                                        if (rangeSpec != null && resp.contentLength >= 0L &&
                                            resp.contentLength != expectedChunkEndBytes - rangeSpec.start
                                        ) throw IOException("Media range length mismatch")
                                        if (!isPartial) {
                                            currentDownloaded = 0L
                                            ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, 0L)
                                            totalBytes = rangeTotal ?: if (resp.contentLength > 0L) resp.contentLength else -1L
                                        } else {
                                            totalBytes = rangeTotal
                                                ?: entry.totalBytes.takeIf { it > 0L }
                                                ?: if (resp.contentLength > 0L) effectiveExistingBytes + resp.contentLength else -1L
                                        }

                                        if (entry.itemKind == VodDownloadManager.CATCHUP) {
                                            CatchupTransfer.checkResponse(resp, currentDownloaded, totalBytes, expectedChunkEndBytes)
                                        } else {
                                            // M24: Reject obvious HTML/JSON/HLS error responses before touching any existing .part.
                                            if (isSuspiciousNonMediaContentType(resp.contentType) &&
                                                (totalBytes < 0L || totalBytes < NON_MEDIA_CT_MAX_BYTES)
                                            ) {
                                                throw IOException("Server returned a non-media response")
                                            }
                                        }
                                        if (maxStorageBytes > 0L && totalBytes > 0L &&
                                            totalBytes > maxStorageBytes - currentOtherUsedBytes(forceRefreshDisk = true)
                                        ) {
                                            return@use persistProgress(
                                                cleanId = cleanId,
                                                fallbackEntry = entry,
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = VodDownloadManager.ERR_QUOTA_EXCEEDED,
                                            )
                                        }
                                        // M23: Check usable free space + reserve before writing.
                                        val initialFreeBytes = usableSpaceBytesProvider(normalizedDir)
                                        if (initialFreeBytes >= 0L) {
                                            val needed = if (totalBytes > 0L) {
                                                (totalBytes - currentDownloaded).coerceAtLeast(0L) + freeSpaceReserveBytes
                                            } else {
                                                freeSpaceReserveBytes
                                            }
                                            if (needed > initialFreeBytes) {
                                                return@use persistProgress(
                                                    cleanId = cleanId,
                                                    fallbackEntry = entry,
                                                    bytesDownloaded = currentDownloaded,
                                                    totalBytes = totalBytes,
                                                    status = VodDownloadEntity.STATUS_FAILED,
                                                    errorDetail = VodDownloadManager.ERR_INSUFFICIENT_STORAGE,
                                                )
                                            }
                                        }

                                        val scratch = Buffer()
                                        var pendingFirstRead = -2L
                                        if (!isPartial && entry.itemKind != VodDownloadManager.CATCHUP) {
                                            // M24: Sniff the first non-empty chunk BEFORE deleting an existing .part on 200 restart.
                                            var firstRead: Long
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                if (ConcurrentDownloadCoordinator.isPauseOrCancelRequested(transferKey)) {
                                                    firstRead = -2L
                                                    break
                                                }
                                                val r = resp.source.read(scratch, CHUNK_BYTES)
                                                if (r != 0L) {
                                                    firstRead = r
                                                    break
                                                }
                                            }
                                            if (firstRead == -1L) {
                                                throw IOException("Server returned an empty response")
                                            }
                                            if (firstRead > 0L) {
                                                val sniffLen = minOf(scratch.size, 64L).toInt()
                                                val prefix = ByteArray(sniffLen) { idx -> scratch[idx.toLong()] }
                                                if (isNonMediaPayloadPrefix(prefix, sniffLen)) {
                                                    scratch.clear()
                                                    throw IOException("Server returned a non-media response")
                                                }
                                                pendingFirstRead = firstRead
                                            }
                                        }

                                        // On HTTP 200 restart (or any non-partial overwrite), discard BOTH stale
                                        // .part and stale .ckpt for ALL item kinds only after first-chunk sniff passes.
                                        if (!isPartial) {
                                            fileSystem.delete(partPath, mustExist = false)
                                            fileSystem.delete(ckptPath, mustExist = false)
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
                                        val hasResumeValidator = CatchupTransfer.strongTag(respEtag) != null
                                        if (respEtag.isNotEmpty() || respLm.isNotEmpty() || totalBytes > 0L) {
                                            writeDownloadCheckpoint(
                                                fileSystem = fileSystem,
                                                ckptPath = ckptPath,
                                                checkpoint = VodDownloadManager.Companion.VodDownloadCheckpoint(
                                                    etag = respEtag,
                                                    lastModified = respLm,
                                                    totalBytes = totalBytes,
                                                ),
                                            )
                                        }

                                        val sink = (if (isPartial) fileSystem.appendingSink(partPath) else fileSystem.sink(partPath)).buffer()
                                        var lastReportedBytes = currentDownloaded
                                        var lastReportMs = nowMs()
                                        var completed = false
                                        var quotaExceededDuringWrite = false
                                        var pausedForWifi = false
                                        var pausedForStorage = false
                                        var midBodyIoError: IOException? = null
                                        var rangeOverrun = false
                                        val bytesBeforeChunk = currentDownloaded
                                        var bytesSinceFreeSpaceCheck = 0L
                                        var bytesSinceLoopMetrics = 0L
                                        var readsSinceMetrics = 0
                                        var cachedOtherUsedBytes = if (maxStorageBytes > 0L) currentOtherUsedBytes() else 0L
                                        var firstChunkWritten = false

                                        try {
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                if (ConcurrentDownloadCoordinator.isPauseOrCancelRequested(transferKey)) break
                                                val read = if (pendingFirstRead > 0L) {
                                                    val r = pendingFirstRead
                                                    pendingFirstRead = -2L
                                                    r
                                                } else {
                                                    try {
                                                        resp.source.read(scratch, CHUNK_BYTES)
                                                    } catch (network: IOException) {
                                                        midBodyIoError = network
                                                        break
                                                    }
                                                }
                                                if (read < 0L) {
                                                    // P21: Single Wi-Fi check at unknown-length EOF prevents false completion after Wi-Fi drop.
                                                    if (totalBytes <= 0L && wifiOnly && !isWifiConnected()) {
                                                        pausedForWifi = true
                                                    } else {
                                                        completed = true
                                                    }
                                                    break
                                                }
                                                if (read > 0L) {
                                                    // Never append bytes outside a 206 slice. Otherwise a subsequent
                                                    // 416 probe could mistake a rejected body for a complete file.
                                                    if (rangeSpec != null && read > expectedChunkEndBytes - currentDownloaded) {
                                                        rangeOverrun = true
                                                        break
                                                    }
                                                    if (maxStorageBytes > 0L) {
                                                        var otherUsed = cachedOtherUsedBytes
                                                        if (otherUsed + currentDownloaded + read > maxStorageBytes) {
                                                            otherUsed = currentOtherUsedBytes(forceRefreshDisk = true)
                                                            cachedOtherUsedBytes = otherUsed
                                                        }
                                                        if (otherUsed + currentDownloaded + read > maxStorageBytes) {
                                                            scratch.clear()
                                                            quotaExceededDuringWrite = true
                                                            break
                                                        }
                                                    }
                                                    if (entry.itemKind == VodDownloadManager.CATCHUP) {
                                                        CatchupTransfer.checkBytes(scratch, currentDownloaded, read, expectedChunkEndBytes)
                                                    }
                                                    sink.write(scratch, read)
                                                    currentDownloaded += read
                                                    bytesSinceFreeSpaceCheck += read
                                                    bytesSinceLoopMetrics += read
                                                    readsSinceMetrics++
                                                    if (bytesSinceFreeSpaceCheck >= FREE_SPACE_RECHECK_BYTES) {
                                                        bytesSinceFreeSpaceCheck = 0L
                                                        val freeNow = usableSpaceBytesProvider(normalizedDir)
                                                        if (freeNow in 0L until freeSpaceReserveBytes) {
                                                            pausedForStorage = true
                                                            break
                                                        }
                                                    }
                                                    val shouldSampleMetrics = !firstChunkWritten ||
                                                        bytesSinceLoopMetrics >= CHUNK_BYTES ||
                                                        readsSinceMetrics >= METRICS_READ_STRIDE ||
                                                        maxStorageBytes in 1L..SMALL_QUOTA_EAGER_UPDATE_BYTES
                                                    if (shouldSampleMetrics) {
                                                        firstChunkWritten = true
                                                        bytesSinceLoopMetrics = 0L
                                                        readsSinceMetrics = 0
                                                        if (maxStorageBytes > 0L) {
                                                            cachedOtherUsedBytes = currentOtherUsedBytes()
                                                        }
                                                        ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, currentDownloaded)
                                                        val tNow = nowMs()
                                                        val elapsedReportMs = tNow - lastReportMs
                                                        if (elapsedReportMs >= PROGRESS_REPORT_INTERVAL_MS ||
                                                            (currentDownloaded - lastReportedBytes >= PROGRESS_REPORT_FAST_STEP_BYTES &&
                                                                elapsedReportMs >= PROGRESS_REPORT_MIN_INTERVAL_MS)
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
                                            }
                                            ConcurrentDownloadCoordinator.updateActiveQuotaBytes(dirKey, transferKey, currentDownloaded)
                                            sink.flush()
                                        } finally {
                                            // Flush/close failures are local storage errors. Never retry them as reads.
                                            sink.close()
                                        }
                                        if (rangeOverrun) {
                                            fileSystem.delete(ckptPath, mustExist = false)
                                            throw IOException("Media body exceeded its declared range")
                                        }

                                        if (midBodyIoError != null &&
                                            !ConcurrentDownloadCoordinator.isPauseOrCancelRequested(transferKey)
                                        ) {
                                            if (isOutOfSpaceError(midBodyIoError)) {
                                                return@use withContext(NonCancellable) {
                                                    persistProgressSafe(
                                                        cleanId = cleanId,
                                                        fallbackEntry = entry,
                                                        bytesDownloaded = currentDownloaded,
                                                        totalBytes = totalBytes,
                                                        status = VodDownloadEntity.STATUS_PAUSED,
                                                        errorDetail = VodDownloadManager.ERR_INSUFFICIENT_STORAGE,
                                                    )
                                                }
                                            }
                                            val closedSize = fileSystem.metadataOrNull(partPath)?.size
                                            val canAutoResume = closedSize == currentDownloaded &&
                                                entry.itemKind != VodDownloadManager.CATCHUP &&
                                                hasResumeValidator &&
                                                currentDownloaded > 0L
                                            if (canAutoResume) {
                                                if (currentDownloaded > bytesBeforeChunk) {
                                                    consecutiveNoProgressRetries = 0
                                                    if (currentDownloaded - bytesAtResumeReset >= RESUME_RESET_BYTES) {
                                                        // Not zero: a failed reopen may only be retried after a resume.
                                                        totalMidBodyResumes = 1
                                                        bytesAtResumeReset = currentDownloaded
                                                    }
                                                } else {
                                                    consecutiveNoProgressRetries++
                                                }
                                                if (consecutiveNoProgressRetries <= MAX_MID_BODY_NO_PROGRESS_RETRIES &&
                                                    totalMidBodyResumes < MAX_MID_BODY_RESUMES
                                                ) {
                                                    totalMidBodyResumes++
                                                    dao.updateProgress(
                                                        downloadId = cleanId,
                                                        bytesDownloaded = currentDownloaded,
                                                        totalBytes = totalBytes,
                                                        status = VodDownloadEntity.STATUS_DOWNLOADING,
                                                        errorDetail = "",
                                                        updatedAtEpochMs = nowMs(),
                                                    )
                                                    delayFn(midBodyRetryBackoffMs(consecutiveNoProgressRetries))
                                                    nextExistingBytes = currentDownloaded
                                                    nextReqHeaders = LinkedHashMap<String, String>(activeBaseRequest.headers).apply {
                                                        putHeaderCaseInsensitive(this, "Range", "bytes=$currentDownloaded-")
                                                    }
                                                    continueNextRange = true
                                                    return@use null
                                                }
                                            }
                                            throw midBodyIoError
                                        }

                                        if (pausedForStorage) {
                                            return@use withContext(NonCancellable) {
                                                persistProgressSafe(
                                                    cleanId = cleanId,
                                                    fallbackEntry = entry,
                                                    bytesDownloaded = currentDownloaded,
                                                    totalBytes = totalBytes,
                                                    status = VodDownloadEntity.STATUS_PAUSED,
                                                    errorDetail = VodDownloadManager.ERR_INSUFFICIENT_STORAGE,
                                                )
                                            }
                                        }

                                        if (pausedForWifi) {
                                            return@use persistProgress(
                                                cleanId = cleanId,
                                                fallbackEntry = entry,
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_PAUSED,
                                                errorDetail = VodDownloadManager.ERR_WIFI_REQUIRED,
                                            )
                                        }

                                        if (quotaExceededDuringWrite) {
                                            return@use persistProgress(
                                                cleanId = cleanId,
                                                fallbackEntry = entry,
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = VodDownloadManager.ERR_QUOTA_EXCEEDED,
                                            )
                                        }

                                        if (ConcurrentDownloadCoordinator.isCancelRequested(transferKey)) {
                                            runCatching { fileSystem.delete(partPath, mustExist = false) }
                                            runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                                            runCatching { fileSystem.delete(targetPath, mustExist = false) }
                                            OfflineSidecarFetcher.deleteLocalSidecarsAndPoster(entry, normalizedDir, fileSystem)
                                            return@use persistProgress(
                                                cleanId = cleanId,
                                                fallbackEntry = entry,
                                                bytesDownloaded = 0L,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_CANCELLED,
                                                errorDetail = "",
                                            )
                                        }

                                        if (ConcurrentDownloadCoordinator.isPauseRequested(transferKey) || !completed) {
                                            return@use persistProgress(
                                                cleanId = cleanId,
                                                fallbackEntry = entry,
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_PAUSED,
                                                errorDetail = "",
                                            )
                                        }

                                        val truncatedStream = (rangeSpec != null && currentDownloaded != expectedChunkEndBytes) ||
                                            (expectedChunkEndBytes > 0L && currentDownloaded < expectedChunkEndBytes) ||
                                            (totalBytes > 0L && currentDownloaded < totalBytes && rangeSpec == null)
                                        if (truncatedStream) {
                                            return@use persistProgress(
                                                cleanId = cleanId,
                                                fallbackEntry = entry,
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = "Incomplete download: received $currentDownloaded of ${if (totalBytes > 0L) totalBytes else expectedChunkEndBytes} bytes",
                                            )
                                        }

                                        val hasMoreRanges = rangeSpec != null &&
                                            rangeSpec.totalBytes != null &&
                                            currentDownloaded < rangeSpec.totalBytes
                                        if (hasMoreRanges) {
                                            if ((!hasResumeValidator && outcome.resetPartial) ||
                                                (entry.itemKind == VodDownloadManager.CATCHUP &&
                                                    CatchupTransfer.strongTag(respEtag) == null)
                                            ) {
                                                throw IOException("Cannot join unverified media ranges")
                                            }
                                            if (currentDownloaded > bytesBeforeChunk && rangeChunks < MAX_206_CHUNK_CONTINUATIONS) {
                                                rangeChunks++
                                                nextExistingBytes = currentDownloaded
                                                nextReqHeaders = LinkedHashMap<String, String>(activeBaseRequest.headers).apply {
                                                    putHeaderCaseInsensitive(this, "Range", "bytes=$currentDownloaded-")
                                                }
                                                continueNextRange = true
                                                return@use null
                                            }
                                            return@use persistProgress(
                                                cleanId = cleanId,
                                                fallbackEntry = entry,
                                                bytesDownloaded = currentDownloaded,
                                                totalBytes = totalBytes,
                                                status = VodDownloadEntity.STATUS_FAILED,
                                                errorDetail = "Incomplete range download: received $currentDownloaded of ${rangeSpec?.totalBytes} bytes",
                                            )
                                        }

                                        if (entry.itemKind == VodDownloadManager.CATCHUP && (currentDownloaded != totalBytes ||
                                                fileSystem.metadata(partPath).size != totalBytes)
                                        ) {
                                            throw IOException("Incomplete catch-up archive")
                                        }
                                        if (entry.itemKind != VodDownloadManager.CATCHUP) {
                                            val actualPartBytes = fileSystem.metadataOrNull(partPath)?.size ?: 0L
                                            if (currentDownloaded <= 0L || actualPartBytes <= 0L) {
                                                return@use persistProgress(
                                                    cleanId = cleanId,
                                                    fallbackEntry = entry,
                                                    bytesDownloaded = 0L,
                                                    totalBytes = totalBytes,
                                                    status = VodDownloadEntity.STATUS_FAILED,
                                                    errorDetail = "Server returned an empty response",
                                                )
                                            }
                                            if (totalBytes <= 0L && rangeSpec == null && currentDownloaded < MIN_UNKNOWN_LENGTH_MEDIA_BYTES) {
                                                return@use persistProgress(
                                                    cleanId = cleanId,
                                                    fallbackEntry = entry,
                                                    bytesDownloaded = currentDownloaded,
                                                    totalBytes = totalBytes,
                                                    status = VodDownloadEntity.STATUS_FAILED,
                                                    errorDetail = "Incomplete or empty media response ($currentDownloaded bytes)",
                                                )
                                            }
                                        }

                                        promoteCompletedDownload(
                                            cleanId = cleanId,
                                            transferKey = transferKey,
                                            entry = entry,
                                            normalizedDir = normalizedDir,
                                            targetPath = targetPath,
                                            partPath = partPath,
                                            ckptPath = ckptPath,
                                            activeReq = activeReq,
                                            wifiOnly = wifiOnly,
                                            expectedExactPartSize = totalBytes.takeIf { it > 0L } ?: currentDownloaded,
                                            reportedDownloadedBytes = currentDownloaded,
                                            maxStorageBytes = maxStorageBytes,
                                            otherUsedBytes = currentOtherUsedBytes(forceRefreshDisk = true),
                                            posterDownloadUrl = posterDownloadUrl,
                                            posterHeaders = posterHeaders,
                                            posterAllowPrivateLan = posterAllowPrivateLan,
                                        )
                                    } finally {
                                        ConcurrentDownloadCoordinator.detachActiveResponseIfSame(transferKey, resp)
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
                    if (ConcurrentDownloadCoordinator.isCancelRequested(transferKey)) {
                        runCatching { fileSystem.delete(partPath, mustExist = false) }
                        runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                        runCatching { fileSystem.delete(targetPath, mustExist = false) }
                        OfflineSidecarFetcher.deleteLocalSidecarsAndPoster(entry, normalizedDir, fileSystem)
                        dao.updateProgress(cleanId, 0L, totalBytes, VodDownloadEntity.STATUS_CANCELLED, "", nowMs())
                    } else {
                        dao.updateProgress(cleanId, currentDownloaded, totalBytes, VodDownloadEntity.STATUS_PAUSED, "", nowMs())
                    }
                }
                throw c
            } catch (t: Throwable) {
                if (t is DownloadPromotion.Pending) throw t
                if (ConcurrentDownloadCoordinator.isCancelRequested(transferKey)) {
                    runCatching { fileSystem.delete(partPath, mustExist = false) }
                    runCatching { fileSystem.delete(ckptPath, mustExist = false) }
                    runCatching { fileSystem.delete(targetPath, mustExist = false) }
                    OfflineSidecarFetcher.deleteLocalSidecarsAndPoster(entry, normalizedDir, fileSystem)
                    return withContext(NonCancellable) {
                        persistProgress(
                            cleanId = cleanId,
                            fallbackEntry = entry,
                            bytesDownloaded = 0L,
                            totalBytes = totalBytes,
                            status = VodDownloadEntity.STATUS_CANCELLED,
                            errorDetail = "",
                        )
                    }
                }
                if (ConcurrentDownloadCoordinator.isPauseRequested(transferKey)) {
                    return withContext(NonCancellable) {
                        persistProgress(
                            cleanId = cleanId,
                            fallbackEntry = entry,
                            bytesDownloaded = currentDownloaded,
                            totalBytes = totalBytes,
                            status = VodDownloadEntity.STATUS_PAUSED,
                            errorDetail = "",
                        )
                    }
                }
                if (isOutOfSpaceError(t)) {
                    return withContext(NonCancellable) {
                        persistProgressSafe(
                            cleanId = cleanId,
                            fallbackEntry = entry,
                            bytesDownloaded = currentDownloaded,
                            totalBytes = totalBytes,
                            status = VodDownloadEntity.STATUS_PAUSED,
                            errorDetail = VodDownloadManager.ERR_INSUFFICIENT_STORAGE,
                        )
                    }
                }
                val extraTokens = LinkedHashSet<String>(preResolutionExtraTokens).apply {
                    addAll(
                        OfflineSidecarFetcher.extractSensitiveTokensFromHeaders(
                            resolvedReq.headers,
                            activeBaseRequest.headers,
                            posterHeaders,
                        ),
                    )
                }
                val safeErr = OfflineSidecarFetcher.redactDownloadError(
                    rawMessage = t.message ?: t::class.simpleName ?: "Download error",
                    secrets = secrets,
                    extraTokens = extraTokens,
                )
                return withContext(NonCancellable) {
                    persistProgressSafe(
                        cleanId = cleanId,
                        fallbackEntry = entry,
                        bytesDownloaded = currentDownloaded,
                        totalBytes = totalBytes,
                        status = VodDownloadEntity.STATUS_FAILED,
                        errorDetail = safeErr,
                    )
                }
            }
        } finally {
            ConcurrentDownloadCoordinator.unregisterActiveQuota(dirKey, transferKey)
            ConcurrentDownloadCoordinator.unregisterActiveTransfer(transferKey, job)
        }
    }

    private suspend fun promoteCompletedDownload(
        cleanId: String,
        transferKey: String,
        entry: VodDownloadEntity,
        normalizedDir: Path,
        targetPath: Path,
        partPath: Path,
        ckptPath: Path,
        activeReq: ResolvedPlaybackRequest,
        wifiOnly: Boolean,
        expectedExactPartSize: Long?,
        reportedDownloadedBytes: Long,
        maxStorageBytes: Long,
        otherUsedBytes: Long,
        posterDownloadUrl: String?,
        posterHeaders: Map<String, String>,
        posterAllowPrivateLan: Boolean,
    ): VodDownloadEntity {
        val partSizeForQuota = fileSystem.metadataOrNull(partPath)?.size?.coerceAtLeast(0L) ?: reportedDownloadedBytes
        val remainingSidecarQuota = if (maxStorageBytes > 0L) {
            (maxStorageBytes - otherUsedBytes - partSizeForQuota).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val created = mutableListOf<Path>()
        try {
            val supportsSidecars = entry.sourceId == "plex" || entry.sourceId == "jellyfin"
            val sidecarHeaders = LinkedHashMap<String, String>(activeReq.headers).apply {
                for ((k, v) in posterHeaders) {
                    if (v.isNotBlank()) putHeaderCaseInsensitive(this, k, v)
                }
            }
            val (updatedSidecarsJson, updatedPosterUrl) = if (supportsSidecars) {
                OfflineSidecarFetcher.downloadSidecarsAndPoster(
                    downloadId = cleanId,
                    entry = entry,
                    downloadsDir = normalizedDir,
                    fileSystem = fileSystem,
                    openStreamFn = { url, ua, hdrs, allowLan ->
                        openStream(
                            ResolvedPlaybackRequest(url = url, userAgent = ua, headers = hdrs, allowPrivateLan = allowLan),
                            hdrs,
                        )
                    },
                    userAgent = activeReq.userAgent,
                    authHeaders = sidecarHeaders,
                    allowPrivateLan = activeReq.allowPrivateLan || posterAllowPrivateLan,
                    posterSourceUrl = posterDownloadUrl,
                    trustedOriginUrl = activeReq.url,
                    remainingQuotaBytes = remainingSidecarQuota,
                    networkAllowed = { !wifiOnly || isWifiConnected() },
                    onFileCreated = { created.add(it) },
                )
            } else {
                entry.subtitleSidecarsJson to entry.posterUrl
            }

            currentCoroutineContext().ensureActive()
            if (ConcurrentDownloadCoordinator.isPauseOrCancelRequested(transferKey)) {
                throw CancellationException("Download paused or cancelled")
            }

            return withContext(NonCancellable) {
                if (expectedExactPartSize != null) {
                    val verifiedPartSize = fileSystem.metadataOrNull(partPath)?.size ?: -1L
                    if (verifiedPartSize != expectedExactPartSize) {
                        throw IOException("Partial file size mismatch before promotion ($verifiedPartSize != $expectedExactPartSize)")
                    }
                }
                val finalSize = expectedExactPartSize ?: reportedDownloadedBytes
                val fresh = dao.getById(cleanId) ?: entry
                val updatedMarkersJson = if (supportsSidecars) {
                    val decodedSidecars = OfflineSidecarCodec.decode(updatedSidecarsJson)
                    val failedCount = decodedSidecars.count { it.isFailed || it.isUnavailableForDownload }
                    val hasFailedMandatory = OfflineSidecarCodec.missingMandatorySubtitles(decodedSidecars).isNotEmpty()
                    if (failedCount > 0 || hasFailedMandatory) {
                        OfflineDownloadMetadataCodec.withSidecarStatus(
                            rawJson = fresh.markersJson,
                            hasFailedMandatorySidecars = hasFailedMandatory,
                            failedSidecarCount = failedCount,
                        )
                    } else {
                        fresh.markersJson
                    }
                } else {
                    fresh.markersJson
                }
                DownloadPromotion.commit(dao, fileSystem, targetPath, fresh.copy(
                    posterUrl = updatedPosterUrl,
                    subtitleSidecarsJson = updatedSidecarsJson,
                    markersJson = updatedMarkersJson,
                    bytesDownloaded = finalSize,
                    totalBytes = finalSize,
                    status = VodDownloadEntity.STATUS_COMPLETED,
                    errorDetail = "",
                    updatedAtEpochMs = nowMs(),
                ))
            }
        } catch (t: Throwable) {
            if (t is DownloadPromotion.Pending) throw t
            // P09-04: Always delete untracked newly-created sidecars/poster files on any failure before rethrowing;
            // the row only receives these paths in the final atomic commit.
            for (path in created) runCatching { fileSystem.delete(path, mustExist = false) }
            throw t
        }
    }

    private suspend fun persistProgressSafe(
        cleanId: String,
        fallbackEntry: VodDownloadEntity,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
    ): VodDownloadEntity = runSuspendCatching {
        persistProgress(
            cleanId = cleanId,
            fallbackEntry = fallbackEntry,
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            status = status,
            errorDetail = errorDetail,
        )
    }.getOrElse {
        fallbackEntry.copy(
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            status = status,
            errorDetail = errorDetail,
            updatedAtEpochMs = nowMs(),
        )
    }

    private suspend fun persistProgress(
        cleanId: String,
        fallbackEntry: VodDownloadEntity,
        bytesDownloaded: Long,
        totalBytes: Long,
        status: String,
        errorDetail: String,
    ): VodDownloadEntity {
        val now = nowMs()
        dao.updateProgress(
            downloadId = cleanId,
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            status = status,
            errorDetail = errorDetail,
            updatedAtEpochMs = now,
        )
        return (dao.getById(cleanId) ?: fallbackEntry).copy(
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            status = status,
            errorDetail = errorDetail,
            updatedAtEpochMs = now,
        )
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
        transferKey: String,
        entry: VodDownloadEntity,
        request: ResolvedPlaybackRequest,
        headers: Map<String, String>,
        hostThrottle: HostThrottleState?,
        onActiveRequest: (ResolvedPlaybackRequest) -> Unit = {},
    ): Pair<ResolvedPlaybackRequest, HttpBufferedResponse> {
        val maxRetries = maxRateLimitRetries.coerceAtLeast(0)
        var currentReq = request
        for (attempt in 0..maxRetries) {
            currentCoroutineContext().ensureActive()
            if (ConcurrentDownloadCoordinator.isPauseOrCancelRequested(transferKey)) {
                throw IOException("Download paused or cancelled")
            }
            if (hostThrottle != null) {
                enforceHostRateInterval(hostThrottle)
            }
            val result = try {
                val (reqUsed, resp) = openWithJellyfinFallback(entry, currentReq, headers) { active ->
                    currentReq = active
                    onActiveRequest(active)
                }
                currentReq = reqUsed
                if (resp.code in RATE_LIMIT_HTTP_CODES) {
                    val code = resp.code
                    runCatching { resp.close() }
                    if (attempt < maxRetries) {
                        delayRateLimitBackoff(attempt)
                        continue
                    }
                    throw HttpStatusException(code)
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
        throw HttpStatusException(429)
    }

    private suspend fun delayRateLimitBackoff(attempt: Int) {
        if (baseRateLimitBackoffMs <= 0L) return
        val expMs = (baseRateLimitBackoffMs * (1L shl attempt.coerceAtMost(6))).coerceAtMost(MAX_RATE_LIMIT_BACKOFF_MS)
        val jitterMs = ((attempt + 1) * 97L) % 250L
        delayFn(expMs + jitterMs)
    }

    private suspend fun openStreamRecovering416(
        transferKey: String,
        entry: VodDownloadEntity,
        baseRequest: ResolvedPlaybackRequest,
        initialHeaders: Map<String, String>,
        existingPartBytes: Long,
        ckptPath: Path,
        hostThrottle: HostThrottleState?,
    ): StreamOpenOutcome {
        var activeRequest = baseRequest
        var caught416 = false
        var directResponse: HttpBufferedResponse? = null
        var direct416ContentRange: String? = null
        var direct416Etag: String? = null
        var direct416LastModified: String? = null
        val checkpoint = if (existingPartBytes > 0L) readDownloadCheckpoint(fileSystem, ckptPath) else null
        val strongTag = CatchupTransfer.strongTag(checkpoint?.etag)
        val archiveResume = entry.itemKind == VodDownloadManager.CATCHUP && existingPartBytes > 0L
        if (archiveResume && (strongTag == null || checkpoint == null || checkpoint.totalBytes <= existingPartBytes)) {
            return restartFreshFromZero(transferKey, entry, activeRequest, initialHeaders, hostThrottle)
        }
        val requestHeaders = LinkedHashMap<String, String>(initialHeaders).apply {
            removeHeadersCaseInsensitive(this, "If-Range")
            if (strongTag != null) putHeaderCaseInsensitive(this, "If-Range", strongTag)
        }
        try {
            val (reqUsed, resp) = openWithRateLimitBackoff(
                transferKey = transferKey,
                entry = entry,
                request = baseRequest,
                headers = requestHeaders,
                hostThrottle = hostThrottle,
            ) { req ->
                activeRequest = req
            }
            activeRequest = reqUsed
            if (resp.code == 416) {
                if (existingPartBytes <= 0L) {
                    runCatching { resp.close() }
                    throw HttpStatusException(416)
                }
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
            } else {
                throw t
            }
        }

        if (!caught416) {
            val resp = directResponse!!
            if (resp.code !in 200..299) {
                val code = resp.code
                runCatching { resp.close() }
                throw HttpStatusException(code)
            }
            if (resp.code == 206 && existingPartBytes > 0L) {
                val catchupMismatch = archiveResume &&
                    parseContentRangeSpec(resp.contentRangeHeader)?.totalBytes != checkpoint?.totalBytes
                val valid206 = !catchupMismatch && validatePartial206Response(
                    resumeFromBytes = existingPartBytes,
                    contentRangeHeader = resp.contentRangeHeader,
                    responseEtag = resp.etagHeader,
                    responseLastModified = resp.lastModifiedHeader,
                    checkpoint = checkpoint,
                )
                if (!valid206) {
                    runCatching { resp.close() }
                    return restartFreshFromZero(transferKey, entry, activeRequest, initialHeaders, hostThrottle)
                }
            }
            return StreamOpenOutcome.Opened(activeRequest, resp, resetPartial = false)
        }

        // HTTP 416 Range Not Satisfiable recovery (only reached when existingPartBytes > 0L)
        if (entry.itemKind == VodDownloadManager.CATCHUP) {
            return restartFreshFromZero(transferKey, entry, activeRequest, initialHeaders, hostThrottle)
        }
        val probe = probeRepresentationOn416(
            request = activeRequest,
            existingPartBytes = existingPartBytes,
            fallbackKnownTotal = entry.totalBytes,
            directContentRange = direct416ContentRange,
            directEtag = direct416Etag,
            directLastModified = direct416LastModified,
            needLastModified = !checkpoint?.lastModified.isNullOrBlank(),
        )
        if (validateComplete416Response(
                existingPartBytes = existingPartBytes,
                probeTotalBytes = probe.totalBytes,
                probeEtag = probe.etag,
                probeLastModified = probe.lastModified,
                checkpoint = checkpoint,
            )
        ) {
            return StreamOpenOutcome.AlreadyComplete(activeRequest, probe.totalBytes!!)
        }

        return restartFreshFromZero(transferKey, entry, activeRequest, initialHeaders, hostThrottle)
    }

    private suspend fun restartFreshFromZero(
        transferKey: String,
        entry: VodDownloadEntity,
        activeRequest: ResolvedPlaybackRequest,
        initialHeaders: Map<String, String>,
        hostThrottle: HostThrottleState?,
    ): StreamOpenOutcome.Opened {
        val freshHeaders = LinkedHashMap<String, String>(activeRequest.headers).apply {
            putMissingHeadersCaseInsensitive(this, initialHeaders)
            removeHeadersCaseInsensitive(this, "Range", "If-Range")
        }
        val (freshReq, freshResp) = openWithRateLimitBackoff(
            transferKey = transferKey,
            entry = entry,
            request = activeRequest,
            headers = freshHeaders,
            hostThrottle = hostThrottle,
        )
        if (freshResp.code !in 200..299) {
            val code = freshResp.code
            runCatching { freshResp.close() }
            throw HttpStatusException(code)
        }
        return StreamOpenOutcome.Opened(freshReq, freshResp, resetPartial = true)
    }

    private suspend fun probeRepresentationOn416(
        request: ResolvedPlaybackRequest,
        existingPartBytes: Long,
        fallbackKnownTotal: Long,
        directContentRange: String? = null,
        directEtag: String? = null,
        directLastModified: String? = null,
        needLastModified: Boolean = false,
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
        // B-L6: Skip redundant GET/HEAD fallback probes when totalBytes + ETag are already present
        // (unless the checkpoint requires verifying a persisted Last-Modified header).
        fun needsProbe(): Boolean =
            totalBytes == null ||
                etag.isEmpty() ||
                (needLastModified && lastModified.isEmpty())

        val originHost = request.url.toParsedHttpUrlOrNull()?.host
        val policy = IptvHttpClient.OriginZonePolicy(
            allowPrivateLan = request.allowPrivateLan,
            rootOriginHost = originHost,
        )
        if (needsProbe()) {
            val rangeHeaders = LinkedHashMap<String, String>(request.headers).apply {
                putHeaderCaseInsensitive(this, "Range", "bytes=$existingPartBytes-")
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
                        } else {
                            null
                        }
                }
                if (etag.isEmpty()) {
                    etag = headerValueIgnoreCase(rangeResp.headers, "ETag")?.trim().orEmpty()
                }
                if (lastModified.isEmpty()) {
                    lastModified = headerValueIgnoreCase(rangeResp.headers, "Last-Modified")?.trim().orEmpty()
                }
            }
        }
        if (needsProbe() &&
            !HeadUnsupportedCache.shared.isHeadUnsupported("", request.url)
        ) {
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
            if (headResp != null && (headResp.code == 405 || headResp.code == 501)) {
                HeadUnsupportedCache.shared.recordHeadUnsupported("", request.url)
            } else if (headResp != null && headResp.code in 200..299) {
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
            unboundedBodyTimeout = true,
        )
    }

    companion object {
        private const val CHUNK_BYTES = 64L * 1024L
        private const val MAX_206_CHUNK_CONTINUATIONS = 4096
        private const val MAX_MID_BODY_NO_PROGRESS_RETRIES = 5
        private const val MAX_MID_BODY_RESUMES = 64
        private const val RESUME_RESET_BYTES = 8L * 1024L * 1024L
        private const val PROGRESS_REPORT_FAST_STEP_BYTES = 32L * 1024L * 1024L
        private const val PROGRESS_REPORT_INTERVAL_MS = 1_000L
        private const val PROGRESS_REPORT_MIN_INTERVAL_MS = 250L
        private const val MAX_RATE_LIMIT_BACKOFF_MS = 16_000L
        private const val MAX_HOST_THROTTLES = 64

        private fun midBodyRetryBackoffMs(noProgressRetries: Int): Long =
            minOf(1_000L shl minOf(noProgressRetries, 4), MAX_RATE_LIMIT_BACKOFF_MS)

        private val RATE_LIMIT_HTTP_CODES = setOf(429, 503)
        private val JELLYFIN_DOWNLOAD_FALLBACK_CODES = setOf(403, 404, 405, 501)
        private val CONTENT_RANGE_SPEC_RE = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
        private val CONTENT_RANGE_TOTAL_RE = Regex("""bytes\s+(?:\*|\d+-\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        internal class HttpStatusException(
            val statusCode: Int,
            message: String = "HTTP $statusCode",
        ) : IOException(message)

        fun putHeaderCaseInsensitive(headers: LinkedHashMap<String, String>, name: String, value: String) {
            headers.keys.removeAll { it.equals(name, ignoreCase = true) }
            headers[name] = value
        }

        fun putMissingHeadersCaseInsensitive(headers: LinkedHashMap<String, String>, incoming: Map<String, String>) {
            for ((k, v) in incoming) {
                if (headers.keys.none { it.equals(k, ignoreCase = true) } && v.isNotBlank()) {
                    headers[k] = v
                }
            }
        }

        fun removeHeadersCaseInsensitive(headers: LinkedHashMap<String, String>, vararg names: String) {
            headers.keys.removeAll { key -> names.any { n -> key.equals(n, ignoreCase = true) } }
        }

        fun parseContentRangeSpec(contentRangeHeader: String?): VodDownloadManager.Companion.ContentRangeSpec? {
            val clean = contentRangeHeader?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val m = CONTENT_RANGE_SPEC_RE.matchEntire(clean) ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].toLongOrNull() ?: return null
            val totalRaw = m.groupValues[3]
            val total = if (totalRaw == "*") null else totalRaw.toLongOrNull() ?: return null
            if (start < 0L || end < start) return null
            if (total != null && end >= total) return null
            return VodDownloadManager.Companion.ContentRangeSpec(start = start, end = end, totalBytes = total)
        }

        fun validatePartial206Response(
            resumeFromBytes: Long,
            contentRangeHeader: String?,
            responseEtag: String?,
            responseLastModified: String?,
            checkpoint: VodDownloadManager.Companion.VodDownloadCheckpoint?,
        ): Boolean {
            val spec = parseContentRangeSpec(contentRangeHeader) ?: return false
            if (spec.start != resumeFromBytes) return false
            val saved = checkpoint ?: return false
            val savedEtag = saved.etag.trim()
            val savedTag = CatchupTransfer.strongTag(savedEtag)
            val savedLastModified = saved.lastModified.trim()
            // Same-size media can be replaced within a timestamp's one-second precision.
            if (savedTag == null || spec.totalBytes == null) return false
            if (saved.totalBytes > 0L && spec.totalBytes != saved.totalBytes) {
                return false
            }
            if (savedEtag.isNotEmpty() && responseEtag?.trim() != savedEtag) return false
            if (savedLastModified.isNotEmpty() && responseLastModified?.trim() != savedLastModified) return false
            return true
        }

        fun validateComplete416Response(
            existingPartBytes: Long,
            probeTotalBytes: Long?,
            probeEtag: String?,
            probeLastModified: String?,
            checkpoint: VodDownloadManager.Companion.VodDownloadCheckpoint?,
        ): Boolean {
            val total = probeTotalBytes?.takeIf { it > 0L } ?: return false
            if (existingPartBytes != total) return false
            val saved = checkpoint ?: return false
            val savedEtag = saved.etag.trim()
            val savedLastModified = saved.lastModified.trim()
            if (saved.totalBytes > 0L && saved.totalBytes != total) return false
            if (savedEtag.isNotEmpty() && probeEtag?.trim() != savedEtag) return false
            if (savedLastModified.isNotEmpty() && probeLastModified?.trim() != savedLastModified) return false
            return CatchupTransfer.strongTag(savedEtag) != null
        }

        fun readDownloadCheckpoint(
            fileSystem: FileSystem,
            ckptPath: Path,
        ): VodDownloadManager.Companion.VodDownloadCheckpoint? {
            if (!fileSystem.exists(ckptPath)) return null
            return runCatching {
                val raw = fileSystem.read(ckptPath) { readUtf8() }
                OfflineSidecarFetcher.plexJson.decodeFromString<VodDownloadManager.Companion.VodDownloadCheckpoint>(raw)
            }.getOrNull()
        }

        fun writeDownloadCheckpoint(
            fileSystem: FileSystem,
            ckptPath: Path,
            checkpoint: VodDownloadManager.Companion.VodDownloadCheckpoint,
        ) {
            val tmpPath = "${ckptPath}.tmp".toPath()
            runCatching {
                fileSystem.write(tmpPath) {
                    writeUtf8(OfflineSidecarFetcher.plexJson.encodeToString(checkpoint))
                }
                OfflineSidecarFetcher.safeAtomicMove(fileSystem, tmpPath, ckptPath)
            }.onFailure {
                runCatching { fileSystem.delete(tmpPath, mustExist = false) }
            }
        }

        fun extractHttpStatusCode(t: Throwable): Int? =
            generateSequence(t) { it.cause }
                .mapNotNull { err ->
                    if (err is HttpStatusException) {
                        err.statusCode.takeIf { it in 100..599 }
                    } else {
                        err.message?.let(::parseHttpStatusCodeFromMessage)
                    }
                }
                .firstOrNull()

        /**
         * Deterministic RFC 9110 status-code parser for HTTP transport error messages (handles
         * `HTTP 429`, `HTTP/1.1 503`, `HTTP/2 416`, `HTTP status 404`, `HTTP code=403`) without
         * matching URLs (`http://...`) or non-3-digit / out-of-range numbers.
         */
        internal fun parseHttpStatusCodeFromMessage(message: String): Int? {
            val len = message.length
            var idx = 0
            while (idx <= len - 4) {
                val prevOk = idx == 0 || !message[idx - 1].isLetterOrDigit()
                if (prevOk && message.regionMatches(idx, "HTTP", 0, 4, ignoreCase = true)) {
                    var p = idx + 4
                    // Reject URL schemes like "http://" or "https://"
                    if (p < len && (message[p] == ':' || message[p] == 's' || message[p] == 'S')) {
                        idx = p
                        continue
                    }
                    // Optional HTTP version suffix: "/1.1", "/2", "/2.0"
                    if (p < len && message[p] == '/') {
                        p++
                        val verStart = p
                        while (p < len && (message[p].isDigit() || message[p] == '.')) p++
                        if (p == verStart) {
                            idx = p
                            continue
                        }
                    }
                    // Require at least one separator after HTTP[/ver]
                    val sepStart = p
                    while (p < len && (message[p].isWhitespace() || message[p] == ':' || message[p] == '=')) p++
                    if (p == sepStart) {
                        idx += 4
                        continue
                    }
                    // Optional label word: "status", "code", "error"
                    for (label in HTTP_STATUS_LABELS) {
                        if (p + label.length <= len &&
                            message.regionMatches(p, label, 0, label.length, ignoreCase = true) &&
                            (p + label.length == len || !message[p + label.length].isLetterOrDigit())
                        ) {
                            p += label.length
                            while (p < len && (message[p].isWhitespace() || message[p] == ':' || message[p] == '=')) p++
                            break
                        }
                    }
                    // Match exactly 3 ASCII digits in 100..599
                    if (p + 3 <= len &&
                        message[p].isAsciiDigit() &&
                        message[p + 1].isAsciiDigit() &&
                        message[p + 2].isAsciiDigit() &&
                        (p + 3 == len || !message[p + 3].isLetterOrDigit())
                    ) {
                        val code = ((message[p] - '0') * 100) +
                            ((message[p + 1] - '0') * 10) +
                            (message[p + 2] - '0')
                        if (code in 100..599) return code
                    }
                }
                idx++
            }
            return null
        }

        private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

        private val HTTP_STATUS_LABELS = listOf("status", "code", "error")

        fun headerValueIgnoreCase(headers: Map<String, List<String>>, name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()?.trim()

        fun parseContentRangeTotalBytes(contentRangeHeader: String?): Long? {
            val clean = contentRangeHeader?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val m = CONTENT_RANGE_TOTAL_RE.find(clean) ?: return null
            return m.groupValues.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L }
        }

        private const val FREE_SPACE_RECHECK_BYTES = 64L * 1024L * 1024L
        private const val NON_MEDIA_CT_MAX_BYTES = 1024L * 1024L
        internal const val MIN_UNKNOWN_LENGTH_MEDIA_BYTES = 64L * 1024L
        private const val METRICS_READ_STRIDE = 8
        private const val SMALL_QUOTA_EAGER_UPDATE_BYTES = 1024L * 1024L

        internal fun isOutOfSpaceError(t: Throwable): Boolean {
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth < 8) {
                val msg = cur.message?.lowercase().orEmpty()
                if ("enospc" in msg ||
                    "no space left" in msg ||
                    "not enough space" in msg ||
                    "disk full" in msg ||
                    "sqlite_full" in msg
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun isSuspiciousNonMediaContentType(contentType: String?): Boolean {
            val ct = contentType?.trim()?.lowercase().orEmpty()
            if (ct.isEmpty()) return false
            return "text/html" in ct ||
                "application/xhtml" in ct ||
                "application/json" in ct ||
                "+json" in ct ||
                "mpegurl" in ct
        }

        internal fun isNonMediaPayloadPrefix(bytes: ByteArray, length: Int, rejectBlank: Boolean = false): Boolean {
            val n = minOf(bytes.size, length)
            var i = 0
            if (n >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                i = 3
            }
            while (i < n && (bytes[i] == ' '.code.toByte() || bytes[i] == '\t'.code.toByte() ||
                    bytes[i] == '\r'.code.toByte() || bytes[i] == '\n'.code.toByte())
            ) {
                i++
            }
            if (i >= n) return rejectBlank
            val first = bytes[i].toInt() and 0xFF
            if (first == '<'.code || first == '{'.code || first == '['.code) return true
            if (first == '#'.code && n - i >= 7) {
                val hdr = bytes.copyOfRange(i, i + 7).decodeToString()
                if (hdr.equals("#EXTM3U", ignoreCase = true)) return true
            }
            return false
        }
    }
}

/** A transfer owner can be cancelled before the UI invokes pause or delete. */
internal suspend inline fun <T> HttpBufferedResponse.useCancellableResponse(
    crossinline action: suspend (HttpBufferedResponse) -> T,
): T = kotlinx.coroutines.coroutineScope {
    val owner = currentCoroutineContext()[kotlinx.coroutines.Job]!!
    val closer = launch(kotlinx.coroutines.Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!owner.isActive) runCatching { this@useCancellableResponse.close() }
        }
    }
    try {
        this@useCancellableResponse.use { action(it) }
    } finally {
        closer.cancel()
    }
}
