package com.dialbird.app.vm

import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.StreamConsumerKind
import com.dialbird.app.recording.forSource
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.plex.PlexTranscodeDownloader
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.OfflineSidecarCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDownloadManager
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import kotlin.concurrent.Volatile

/** Shared by Android hosts for the lifetime of the download service process. */
class VodTransferRegistry(val scope: CoroutineScope) {
    internal val activeJobs = SynchronizedVmMap<String, Job>()
    internal val pendingControls = SynchronizedVmMap<String, CompletableDeferred<Unit>>()
    internal val activeSmartTransferIds = SynchronizedVmMap<String, String>()
    internal val activeSmartEvalTokens = SynchronizedVmMap<Long, Job>()
    internal val nextSmartEvalToken = VmAtomicLong(0L)
    @Volatile internal var smartSyncJob: Job? = null
    internal val reconcileLock = SynchronizedObject()
    internal var interruptedReconciled = false
    internal val catchupAccountSemLock = SynchronizedObject()
    internal val catchupAccountSemaphores = LinkedHashMap<String, Semaphore>()

    @Volatile var timeoutHandler: (() -> Unit)? = null
    @Volatile internal var checkpointDatabase: DialbirdDatabase? = null

    /** The process service can time out between activity owners. Keep only the Room
     * database here, never a callback to a cleared screen or its controller. */
    fun handleServiceTimeout() {
        timeoutHandler?.let { it(); return }
        val running = activeJobs.snapshot()
        running.values.forEach { it.cancel() }
        activeSmartEvalTokens.snapshot().values.forEach { it.cancel() }
        smartSyncJob?.cancel()
        val db = checkpointDatabase ?: return
        if (running.isEmpty()) return
        scope.launch(vmIoDispatcher) {
            running.values.forEach { it.join() }
            // Engines checkpoint in their cancellation handlers. A job cancelled
            // before reaching the engine can still have a queued/downloading row.
            runSuspendCatching {
                db.runInWriteTransaction {
                    val dao = db.vodDownloadDao()
                    for (row in dao.getAll()) {
                        if (row.status != VodDownloadEntity.STATUS_QUEUED &&
                            row.status != VodDownloadEntity.STATUS_DOWNLOADING) continue
                        val key = if (row.itemKind.startsWith("iptv_")) {
                            VodDownloadManager.iptvIdentityKey(row.profileId, row.sourceId, row.itemKind, row.itemId)
                        } else row.downloadId
                        if (key in running && activeJobs[key] == null) {
                            dao.upsert(row.copy(status = VodDownloadEntity.STATUS_PAUSED))
                        }
                    }
                }
            }
        }
    }
}

internal fun requiresWifiOnResume(row: VodDownloadEntity, rules: List<PlexDownloadRuleEntity>): Boolean {
    // Preserve an individually paused transfer's Wi-Fi requirement independently from Smart Download rules.
    if (row.errorDetail == VodDownloadManager.ERR_WIFI_REQUIRED) return true
    if (row.sourceId != "plex" || row.seriesId.isNullOrBlank() || row.plexServerMachineId.isBlank()) return false
    return rules.any { it.enabled && it.wifiOnly && it.profileId == row.profileId &&
        it.serverMachineId == row.plexServerMachineId && it.seriesRatingKey == row.seriesId }
}

internal class OfflineMediaRemovalFailed : Exception()

/**
 * Offline VOD download queue controller backed by [VodDownloadManager], [PlexTranscodeDownloader],
 * [PlexSmartDownloadManager], and [VodDownloadPlatformHost].
 * Scopes download rows per active user profile and enforces parental/Kids Mode replay restrictions.
 */
class VodDownloadController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val dbProvider: () -> DialbirdDatabase,
    private val secretStore: SourceSecretProvider,
    private val httpClient: IptvHttpClient,
    private val platform: VodDownloadPlatformHost = VodDownloadPlatformHost.NoOp,
    private val toasts: ToastController,
    private val playback: PlaybackHost,
    private val openOfflineFile: (VodDownloadEntity) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    internal val managerOverride: VodDownloadManager? = null,
    private val plexClientFactory: () -> PlexClient = { PlexClient(httpClient) },
    private val plexConfigProvider: (() -> PlexConfig)? = null,
    private val plexRouteProvider: (() -> Pair<String, PlexRouteTier>?)? = null,
    private val isPlexDownloadRoute: (PlexConfig, String) -> Boolean = { cfg, url -> cfg.hasConfiguredBaseUrl(url) },
    private val filterAccessibleDownloads: (List<VodDownloadEntity>, MainUiState) -> List<VodDownloadEntity> = { rows, _ -> rows },
    private val onRawDownloadsRefreshed: (List<VodDownloadEntity>) -> Unit = {},
    private val strings: Strings = KeyTokenStrings,
    private val iptvResumeRequestResolver: (suspend (VodDownloadEntity) -> ResolvedPlaybackRequest?)? = null,
) : DomainController(parent) {
    private val db: DialbirdDatabase get() = dbProvider()
    // The visible snapshot may omit a legacy row. Address jobs by their owner
    // throughout enqueue, resume and cancellation, independent of the chosen file ID.
    private class IptvTransfer(val key: String, var rowId: String? = null)

    private fun VodDownloadEntity.iptvTransfer(): IptvTransfer? =
        if (itemKind.startsWith("iptv_")) {
            IptvTransfer(VodDownloadManager.iptvIdentityKey(profileId, sourceId, itemKind, itemId), downloadId)
        } else null

    private val transfers = platform.transferRegistry ?: VodTransferRegistry(scope)
    private val serviceTimeoutHandler: () -> Unit = { pauseAllForServiceTimeout() }
    @Volatile private var cleared = false
    private val activeJobs get() = transfers.activeJobs
    private val pendingControls get() = transfers.pendingControls
    private val activeSmartTransferIds get() = transfers.activeSmartTransferIds
    private val activeSmartEvalTokens get() = transfers.activeSmartEvalTokens
    private val nextSmartEvalToken get() = transfers.nextSmartEvalToken
    private var smartSyncJob: Job?
        get() = transfers.smartSyncJob
        set(value) { transfers.smartSyncJob = value }
    private val reconcileLock get() = transfers.reconcileLock
    private var interruptedReconciled: Boolean
        get() = transfers.interruptedReconciled
        set(value) { transfers.interruptedReconciled = value }
    private val managerCacheLock = SynchronizedObject()
    private var cachedManagerPair: Pair<String, VodDownloadManager>? = null
    private var cachedTranscoderPair: Pair<String, PlexTranscodeDownloader>? = null

    init {
        if (platform.transferRegistry != null &&
            (activeJobs.size > 0 || activeSmartTransferIds.size > 0 || activeSmartEvalTokens.size > 0)
        ) {
            transfers.timeoutHandler = serviceTimeoutHandler
        }
    }

    val vodDownloads: List<VodDownloadEntity> get() = ui.value.vodDownloads

    suspend fun directoryUsageBytes(): Long? = withContext(ioDispatcher) {
        getOrCreateManager()?.directoryUsageBytes()
    }

    fun getOrCreateManager(): VodDownloadManager? {
        if (managerOverride != null) return managerOverride
        val dirPath = platform.downloadsDirPath()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(managerCacheLock) {
            val existing = cachedManagerPair
            if (existing != null && existing.first == dirPath) return@synchronized existing.second
            val created = VodDownloadManager(
                dao = db.vodDownloadDao(),
                downloadsDir = dirPath.toPath(),
                httpClient = httpClient,
                secretProvider = secretStore,
                ioDispatcher = ioDispatcher,
                isWifiConnected = platform::isWifiConnected,
                defaultMaxStorageBytes = platform.maxOfflineStorageBytes(),
                maxStorageBytesProvider = platform::maxOfflineStorageBytes,
            )
            cachedManagerPair = dirPath to created
            created
        }
    }

    fun getOrCreateTranscodeDownloader(): PlexTranscodeDownloader? {
        val dirPath = platform.downloadsDirPath()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(managerCacheLock) {
            val existing = cachedTranscoderPair
            if (existing != null && existing.first == dirPath) return@synchronized existing.second
            val created = PlexTranscodeDownloader(
                dao = db.vodDownloadDao(),
                downloadsDir = dirPath.toPath(),
                plexClient = plexClientFactory(),
                ioDispatcher = ioDispatcher,
                isWifiConnected = platform::isWifiConnected,
                defaultMaxStorageBytes = platform.maxOfflineStorageBytes(),
                maxStorageBytesProvider = platform::maxOfflineStorageBytes,
            )
            cachedTranscoderPair = dirPath to created
            created
        }
    }

    /**
     * M154: Reconciles any rows left DOWNLOADING/QUEUED by process death once per process lifetime,
     * before UI actions or Plex smart-sync evaluations inspect them.
     */
    suspend fun reconcileInterruptedDownloadsOnce(): Int {
        val shouldRun = synchronized(reconcileLock) {
            if (interruptedReconciled) false else {
                interruptedReconciled = true
                true
            }
        }
        if (!shouldRun) return 0
        val count = withContext(ioDispatcher) {
            var total = 0
            runSuspendCatching { getOrCreateManager()?.reconcileInterruptedDownloads() ?: 0 }.onSuccess { total += it }
            runSuspendCatching { getOrCreateTranscodeDownloader()?.reconcileInterruptedDownloads() ?: 0 }.onSuccess { total += it }
            total
        }
        if (count > 0) {
            refreshDownloadsSnapshotForProfile(ui.value.activeProfile.id)
        }
        return count
    }

    private fun createSmartDownloadManager(): PlexSmartDownloadManager? {
        val dirPath = platform.downloadsDirPath()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val manager = getOrCreateManager() ?: return null
        val transcoder = getOrCreateTranscodeDownloader() ?: return null
        return PlexSmartDownloadManager(
            db = db,
            plexClient = plexClientFactory(),
            downloadsDir = dirPath.toPath(),
            isWifiConnected = platform::isWifiConnected,
            maxStorageBytes = platform.maxOfflineStorageBytes(),
            vodDownloadManager = manager,
            transcodeDownloader = transcoder,
        )
    }

    fun buildDownloadId(profileId: String, itemKind: String, itemId: String): String =
        VodDownloadManager.buildLegacyDownloadId(profileId, itemKind, itemId)

    fun buildScopedIptvDownloadId(
        profileId: String,
        sourceId: String,
        itemKind: String,
        itemId: String,
    ): String = VodDownloadManager.buildScopedIptvDownloadId(profileId, sourceId, itemKind, itemId)

    fun buildScopedPlexDownloadId(
        profileId: String,
        serverMachineId: String,
        plexUserUuid: String,
        itemKind: String,
        ratingKey: String,
    ): String = VodDownloadManager.buildScopedPlexDownloadId(profileId, serverMachineId, plexUserUuid, itemKind, ratingKey)

    private data class ArchiveRequest(
        val channel: ChannelEntity,
        val program: EpgProgramEntity,
        val resolved: ResolvedPlaybackRequest,
    )

    private suspend fun currentArchive(
        profileId: String,
        sourceId: String,
        ref: CatchupRef,
    ): ArchiveRequest? = withContext(ioDispatcher) {
        val channel = db.channelDao().getById(ref.channelId)?.takeIf { it.sourceId == sourceId }
            ?: return@withContext null
        val program = db.epgProgramDao().findArchiveProgram(sourceId, ref.feedKey, ref.tvgId, ref.start, ref.end)
            ?: return@withContext null
        val state = ui.value
        val source = state.sources.firstOrNull { it.id == sourceId && it.enabled } ?: return@withContext null
        if (profileId != state.activeProfile.id || !state.showOnDemandTab || state.isMutationRestricted ||
            !CatchupDownload.allowed(channel, state) ||
            state.effectiveParentRules.let { rules ->
                rules.restricted && (rules.lockReplays ||
                    (!rules.maxRating.isNullOrBlank() && program.contentRating.isBlank()) ||
                    !ParentalGate.allowsRating(program.contentRating, rules))
            }
        ) return@withContext null
        val request = CatchupDownload.resolve(
            channel, program, source, secretStore.getSecrets(sourceId),
            state.sourceCatchupOffsets[sourceId] ?: 0, vmCurrentTimeMs() / 1000L, state.defaultUserAgent,
        ) ?: return@withContext null
        ArchiveRequest(channel, program, request)
    }

    suspend fun canSaveCatchup(channel: ChannelEntity, program: EpgProgramEntity): Boolean {
        if (program.sourceId != channel.sourceId || program.feedKey == 0L ||
            !CatchupDownload.ENABLED || !ui.value.showOnDemandTab
        ) return false
        val profile = ui.value.activeProfile.id
        val ref = CatchupRef.from(channel, program)
        val id = ref.downloadId(profile, channel.sourceId)
        if (activeJobs[id] != null || ui.value.vodDownloads.any { it.downloadId == id }) return false
        return runSuspendCatching {
            (managerOverride != null || platform.downloadsDirPath() != null) &&
                currentArchive(profile, channel.sourceId, ref) != null
        }.getOrDefault(false)
    }

    fun saveCatchup(channel: ChannelEntity, program: EpgProgramEntity) {
        if (program.sourceId != channel.sourceId || program.feedKey == 0L) return
        val profile = ui.value.activeProfile.id
        val ref = CatchupRef.from(channel, program)
        val id = ref.downloadId(profile, channel.sourceId)
        val manager = getOrCreateManager() ?: return
        if (activeJobs[id] != null) return
        startDownloadJob(id) {
            if (withContext(ioDispatcher) { db.vodDownloadDao().getById(id) } != null) return@startDownloadJob
            val archive = currentArchive(profile, channel.sourceId, ref)
                ?: error(strings.str(VmStringKey.ERR_CATCHUP_EXPIRED))
            val row = withContext(ioDispatcher) {
                manager.enqueue(
                    downloadId = id, profileId = profile, sourceId = channel.sourceId,
                    itemKind = VodDownloadManager.CATCHUP, itemId = ref.encode(),
                    title = archive.program.title, subtitle = archive.channel.rawGroup,
                    markersJson = OfflineDownloadMetadataCodec.encode(
                        contentRating = archive.program.contentRating, ratingKnown = archive.program.contentRating.isNotBlank(),
                    ),
                    streamRef = "", containerExt = "ts",
                )
            }
            refreshDownloadsSnapshotForProfile(profile)
            notifyActiveDownloads(row.title)
            val done = transferArchive(manager, row)
            refreshDownloadsSnapshotForProfile(profile)
            if (done.status == VodDownloadEntity.STATUS_COMPLETED) {
                toasts.showToast(strings.str(VmStringKey.VOD_DOWNLOAD_COMPLETED, done.title))
            } else if (done.status == VodDownloadEntity.STATUS_FAILED) {
                toasts.showToast(strings.str(VmStringKey.VOD_DOWNLOAD_FAILED))
            }
        }
    }

    /**
     * The playable form of a finished row, or null when its file is gone. The rebase alone does not
     * prove that: it accepts a path already in the directory, or one with only a partial file.
     */
    internal fun playableOfflineDownload(entry: VodDownloadEntity): VodDownloadEntity? {
        val manager = getOrCreateManager() ?: return null
        val (rebased, _) = manager.rebaseEntry(entry)
        return listOf(rebased, entry).firstOrNull { manager.mediaFileExists(it.localPath) }
    }

    internal fun rebaseDownloadForCurrentDir(entry: VodDownloadEntity): VodDownloadEntity {
        val manager = getOrCreateManager() ?: return entry
        val (rebased, path) = manager.rebaseEntry(entry)
        return if (path != null) rebased else entry
    }

    private suspend fun <T> withIptvCapacityLease(
        manager: VodDownloadManager,
        row: VodDownloadEntity,
        validateBeforeAcquire: (MainUiState) -> Unit = {},
        onLimitReached: suspend () -> T,
        block: suspend () -> T,
    ): T {
        val owner = Any()
        val job = currentCoroutineContext()[Job]!!
        // Acquisition and release share the player's dispatcher. A recorder may preempt this
        // low-priority viewer. Never evict an existing viewer to start an offline transfer.
        return withContext(mainImmediate) {
            val state = ui.value
            validateBeforeAcquire(state)
            val quota = ProviderQuota.forSource(row.sourceId, state.sources, state.multiViewBudget.accountBySource)
            val capacity = StreamCapacity.device
            if (!capacity.watch(
                    owner = owner,
                    quota = quota,
                    consumerKind = StreamConsumerKind.BACKGROUND_DOWNLOAD,
                    isAudible = { false },
                ) {
                    val close = manager.detachPreemptedTransfer(row.downloadId)
                    job.cancel()
                    if (close != null) transfers.scope.launch(ioDispatcher) { close() }
                }
            ) {
                return@withContext onLimitReached()
            }
            try {
                block()
            } finally {
                capacity.release(owner)
                if (job.isCancelled) withContext(NonCancellable) {
                    refreshDownloadsSnapshotForProfile(row.profileId)
                }
            }
        }
    }

    private suspend fun pauseForCapacityLimit(row: VodDownloadEntity): VodDownloadEntity {
        val msg = strings.str(VmStringKey.ERR_MULTIVIEW_ACCOUNT_LIMIT, row.title)
        val now = vmCurrentTimeMs()
        withContext(ioDispatcher) {
            db.vodDownloadDao().updateProgress(
                downloadId = row.downloadId,
                bytesDownloaded = row.bytesDownloaded,
                totalBytes = row.totalBytes,
                status = VodDownloadEntity.STATUS_PAUSED,
                errorDetail = msg,
                updatedAtEpochMs = now,
            )
        }
        toasts.showToast(msg)
        return row.copy(
            status = VodDownloadEntity.STATUS_PAUSED,
            errorDetail = msg,
            updatedAtEpochMs = now,
        )
    }

    // M105: Serialize catch-up archive transfers per provider account BEFORE taking a StreamCapacity
    // viewer lease, so queued saves do not hold idle viewer leases or fail on single-connection plans.
    private val catchupAccountSemLock get() = transfers.catchupAccountSemLock
    private val catchupAccountSemaphores get() = transfers.catchupAccountSemaphores

    private fun catchupSemaphoreFor(accountKey: String): Semaphore = synchronized(catchupAccountSemLock) {
        catchupAccountSemaphores.getOrPut(accountKey) { Semaphore(1) }
    }

    private suspend fun transferArchive(manager: VodDownloadManager, row: VodDownloadEntity): VodDownloadEntity {
        val ref = CatchupRef.decode(row.itemId) ?: error(strings.str(VmStringKey.ERR_CATCHUP_EXPIRED))
        val archive = currentArchive(row.profileId, row.sourceId, ref)
            ?: error(strings.str(VmStringKey.ERR_CATCHUP_EXPIRED))
        val quotaAccountKey = ui.value.let { st ->
            ProviderQuota.forSource(row.sourceId, st.sources, st.multiViewBudget.accountBySource).account
        }
        return catchupSemaphoreFor(quotaAccountKey).withPermit {
            withIptvCapacityLease(
                manager = manager,
                row = row,
                validateBeforeAcquire = { state ->
                    if (row.downloadId != ref.downloadId(row.profileId, row.sourceId) ||
                        !OfflineDownloadPolicy.canMutate(row, state) || state.isMutationRestricted
                    ) error(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
                },
                onLimitReached = { pauseForCapacityLimit(row) },
                block = {
                    manager.download(row.downloadId, archive.resolved, maxStorageBytes = platform.maxOfflineStorageBytes())
                },
            )
        }
    }

    fun enqueueVodDownload(
        sourceId: String,
        itemKind: String,
        itemId: String,
        title: String,
        streamRef: String,
        subtitle: String = "",
        posterUrl: String = "",
        seriesId: String? = null,
        seasonNumber: Int = 0,
        episodeNumber: Int = 0,
        containerExt: String = "mp4",
        resolvedRequest: ResolvedPlaybackRequest? = null,
        downloadIdOverride: String? = null,
        contentRating: String = "",
        ratingKnown: Boolean = false,
        serverIdentity: String = "",
        userIdentity: String = "",
        markersJson: String = "[]",
        isAdult: Boolean = false,
    ): String {
        if (itemKind == VodDownloadManager.CATCHUP) return ""
        val st = ui.value
        if (!OfflineDownloadPolicy.allowsEnqueue(subtitle, contentRating, st, isAdult = isAdult)) {
            toasts.showToast(strings.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return ""
        }
        val manager = getOrCreateManager() ?: run {
            toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE))
            return ""
        }
        val profileId = st.activeProfile.id
        val downloadId = downloadIdOverride?.takeIf { it.isNotBlank() }
            ?: if (itemKind.startsWith("iptv_")) {
                VodDownloadManager.resolveIptvDownloadId(profileId, sourceId, itemKind, itemId, st.vodDownloads)
            } else {
                buildDownloadId(profileId, itemKind, itemId)
            }
        val encodedMarkersJson = OfflineDownloadMetadataCodec.encode(
            markersJsonOrEmpty = markersJson,
            contentRating = contentRating,
            ratingKnown = ratingKnown,
            serverIdentity = serverIdentity,
            userIdentity = userIdentity,
            isAdult = isAdult,
        )
        val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrDefault(downloadId)
        val transfer = if (itemKind.startsWith("iptv_")) {
            IptvTransfer(VodDownloadManager.iptvIdentityKey(profileId, sourceId, itemKind, itemId))
        } else null
        if (activeJobs[transfer?.key ?: cleanId]?.isActive == true) return downloadId
        startDownloadJob(downloadId, transfer) {
            val enqueued = withContext(ioDispatcher) {
                manager.enqueue(
                    downloadId = downloadId,
                    profileId = profileId,
                    sourceId = sourceId,
                    itemKind = itemKind,
                    itemId = itemId,
                    seriesId = seriesId,
                    seasonNumber = seasonNumber,
                    episodeNumber = episodeNumber,
                    title = title,
                    subtitle = subtitle,
                    posterUrl = posterUrl,
                    streamRef = streamRef,
                    containerExt = containerExt,
                    markersJson = encodedMarkersJson,
                )
            }
            transfer?.rowId = enqueued.downloadId
            refreshDownloadsSnapshotForProfile(profileId)
            notifyActiveDownloads(enqueued.title)
            // H14: IPTV VOD downloads consume a provider connection and must hold a StreamCapacity watch lease.
            val done = if (enqueued.itemKind.startsWith("iptv_")) {
                withIptvCapacityLease(
                    manager = manager,
                    row = enqueued,
                    onLimitReached = { pauseForCapacityLimit(enqueued) },
                    block = {
                        manager.download(
                            enqueued.downloadId,
                            resolvedRequest,
                            maxStorageBytes = platform.maxOfflineStorageBytes(),
                        )
                    },
                )
            } else {
                manager.download(
                    enqueued.downloadId,
                    resolvedRequest,
                    maxStorageBytes = platform.maxOfflineStorageBytes(),
                )
            }
            refreshDownloadsSnapshotForProfile(profileId)
            notifyDownloadCompletion(done)
        }
        return downloadId
    }

    private fun isDownloadsStorageReady(
        manager: VodDownloadManager,
        downloadId: String,
        title: String,
        containerExt: String,
    ): Boolean {
        val dirPath = platform.downloadsDirPath()?.trim()?.takeIf { it.isNotEmpty() }
        if (managerOverride == null && dirPath == null) return false
        val pathValid = runCatching {
            manager.resolveSafeTargetPath(downloadId, title, containerExt.ifBlank { "mp4" })
            true
        }.getOrDefault(false)
        if (!pathValid) return false
        if (dirPath == null) return true
        // LOW-21: Verify directory exists/is writable and has usable space above reserve before
        // closing an active 1-connection stream.
        return VodDownloadManager.isStorageDirReady(dirPath)
    }

    /**
     * T05: Preflight eligibility validation for IPTV VOD downloads before interrupting active
     * playback on 1-connection provider plans.
     */
    fun canEnqueueIptvVodDownload(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        resolvedRequest: ResolvedPlaybackRequest? = null,
        showToastOnFailure: Boolean = false,
    ): Boolean {
        val st = ui.value
        if (!st.enabledModules.iptvVod) {
            if (showToastOnFailure) toasts.showToast(strings.str(VmStringKey.ERR_MODULE_DISABLED, "IPTV VOD"))
            return false
        }
        if (!OfflineDownloadPolicy.allowsEnqueue(item.categoryName, item.rating, st, isAdult = item.isAdult)) {
            if (showToastOnFailure) toasts.showToast(strings.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return false
        }
        val itemId = episode?.savedItemId ?: item.savedItemId
        val itemKind = if (episode != null) "iptv_episode" else "iptv_movie"
        val rawRef = (episode?.streamRef ?: item.streamRef).trim()
        val effectiveUrl = resolvedRequest?.url?.trim().orEmpty().ifBlank { rawRef }
        if (itemId.isBlank() || effectiveUrl.isEmpty()) {
            if (showToastOnFailure) toasts.showToast(strings.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE))
            return false
        }
        if (resolvedRequest != null && !StreamUrlResolver.isSafeHttpUrl(resolvedRequest.url)) {
            if (showToastOnFailure) toasts.showToast(strings.str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE))
            return false
        }
        val manager = getOrCreateManager() ?: run {
            if (showToastOnFailure) toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE))
            return false
        }
        val profileId = st.activeProfile.id
        val downloadId = VodDownloadManager.resolveIptvDownloadId(
            profileId = profileId,
            sourceId = item.sourceId,
            itemKind = itemKind,
            itemId = itemId,
            candidates = st.vodDownloads,
        )
        val ext = episode?.containerExt ?: item.containerExt
        val title = episode?.let { ep ->
            val epLabel = "S${ep.seasonNumber}E${ep.episodeNumber}"
            if (ep.title.isNotBlank() && ep.title != item.title) "${item.title} · $epLabel · ${ep.title}"
            else "${item.title} · $epLabel"
        } ?: item.title
        if (!isDownloadsStorageReady(manager, downloadId, title, ext)) {
            if (showToastOnFailure) toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE))
            return false
        }
        val transferKey = VodDownloadManager.iptvIdentityKey(profileId, item.sourceId, itemKind, itemId)
        if (activeJobs[transferKey]?.isActive == true) {
            return false
        }
        val existing = st.vodDownloads.firstOrNull { row ->
            row.profileId == profileId &&
                row.sourceId == item.sourceId &&
                row.itemKind == itemKind &&
                row.itemId == itemId
        }
        if (existing != null && existing.status in setOf(
                VodDownloadEntity.STATUS_QUEUED,
                VodDownloadEntity.STATUS_DOWNLOADING,
                VodDownloadEntity.STATUS_COMPLETED,
            )
        ) {
            return false
        }
        return true
    }

    private fun notifyDownloadCompletion(done: VodDownloadEntity) {
        if (done.status == VodDownloadEntity.STATUS_COMPLETED) {
            // P04: Surface missing mandatory (forced or selected) external subtitle warning before advertising ready.
            val subWarning = missingMandatorySubtitleWarning(done)
            if (subWarning != null) {
                toasts.showToast(subWarning)
            } else {
                toasts.showToast(strings.str(VmStringKey.VOD_DOWNLOAD_COMPLETED, done.title))
            }
        } else if (done.status == VodDownloadEntity.STATUS_FAILED) {
            toasts.showToast(scrubErrorDetail(done.errorDetail))
        }
    }

    fun enqueueIptvVodDownload(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        resolvedRequest: ResolvedPlaybackRequest? = null,
    ): String {
        val st = ui.value
        if (!st.enabledModules.iptvVod) {
            toasts.showToast(strings.str(VmStringKey.ERR_MODULE_DISABLED, "IPTV VOD"))
            return ""
        }
        if (!OfflineDownloadPolicy.allowsEnqueue(item.categoryName, item.rating, st, isAdult = item.isAdult)) {
            toasts.showToast(strings.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return ""
        }
        val itemId = episode?.savedItemId ?: item.savedItemId
        val itemKind = if (episode != null) "iptv_episode" else "iptv_movie"
        val streamRef = episode?.streamRef ?: item.streamRef
        val ext = episode?.containerExt ?: item.containerExt
        val title = episode?.let { ep ->
            val epLabel = "S${ep.seasonNumber}E${ep.episodeNumber}"
            if (ep.title.isNotBlank() && ep.title != item.title) "${item.title} · $epLabel · ${ep.title}"
            else "${item.title} · $epLabel"
        } ?: item.title
        val subtitle = item.categoryName
        return enqueueVodDownload(
            sourceId = item.sourceId,
            itemKind = itemKind,
            itemId = itemId,
            title = title,
            streamRef = streamRef,
            subtitle = subtitle,
            posterUrl = item.posterUrl,
            seriesId = if (episode != null) item.id else null,
            seasonNumber = episode?.seasonNumber ?: 0,
            episodeNumber = episode?.episodeNumber ?: 0,
            containerExt = ext,
            resolvedRequest = resolvedRequest,
            contentRating = item.rating,
            ratingKnown = true,
            isAdult = item.isAdult,
        )
    }

    private fun resolveJellyfinItemRating(item: JellyfinItem, state: MainUiState): String {
        if (item.officialRating.isNotBlank()) return item.officialRating.trim()
        val seriesId = item.seriesId.trim()
        if (seriesId.isEmpty()) return ""
        val candidates = sequenceOf(state.jellyfin.selectedDetailItem).filterNotNull() +
            state.jellyfin.browseItems.asSequence() +
            state.jellyfin.resumeItems.asSequence() +
            state.jellyfin.nextUpItems.asSequence() +
            state.jellyfin.latestItems.asSequence()
        return ParentalGate.effectiveItemRating(
            item.officialRating,
            candidates.firstOrNull { it.id == seriesId && it.officialRating.isNotBlank() }?.officialRating,
        )
    }

    private fun resolvePlexAncestor(item: PlexMediaItem, state: MainUiState, fallbackSeriesKey: String = ""): PlexMediaItem? {
        val gpKey = item.grandparentRatingKey.trim().ifEmpty { fallbackSeriesKey.trim() }
        val pKey = item.parentRatingKey.trim()
        if (gpKey.isEmpty() && pKey.isEmpty()) return null
        val candidates = sequenceOf(state.plex.detailItem).filterNotNull() +
            state.plex.detailChildren.asSequence() +
            state.plex.sectionItems.asSequence() +
            state.plex.searchResults.asSequence() +
            state.plex.hubs.asSequence().flatMap { it.items.asSequence() }
        return candidates.firstOrNull { candidate ->
            val rk = candidate.ratingKey.trim()
            rk.isNotEmpty() &&
                (candidate.contentRating.isNotBlank() || candidate.librarySectionTitle.isNotBlank()) &&
                (rk == gpKey || rk == pKey)
        }
    }

    private fun resolvePlexItemRating(item: PlexMediaItem, state: MainUiState, fallbackSeriesKey: String = ""): String =
        ParentalGate.effectiveItemRating(
            item.contentRating,
            resolvePlexAncestor(item, state, fallbackSeriesKey)?.contentRating,
        )

    private fun resolvePlexSectionTitle(item: PlexMediaItem, state: MainUiState, fallbackSeriesKey: String = ""): String =
        item.librarySectionTitle.ifBlank {
            resolvePlexAncestor(item, state, fallbackSeriesKey)?.librarySectionTitle.orEmpty()
        }

    fun enqueueJellyfinDownload(
        item: JellyfinItem,
        streamUrl: String,
        authHeaders: Map<String, String> = emptyMap(),
        allowPrivateLan: Boolean = false,
        posterUrl: String = "",
        containerExt: String = "mp4",
        subtitleSidecarsJson: String = "",
        markersJson: String = "",
        posterHeaders: Map<String, String> = emptyMap(),
        jellyfinServerId: String = "",
    ): String {
        val st = ui.value
        if (!st.enabledModules.jellyfin) {
            toasts.showToast(strings.str(VmStringKey.ERR_MODULE_DISABLED, "Jellyfin"))
            return ""
        }
        val effectiveRating = resolveJellyfinItemRating(item, st)
        if (!OfflineDownloadPolicy.allowsEnqueue(item.libraryViewName, effectiveRating, st)) {
            toasts.showToast(strings.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return ""
        }
        val manager = getOrCreateManager() ?: run {
            toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE))
            return ""
        }
        val profileId = st.activeProfile.id
        val isEpisode = item.type.equals("Episode", ignoreCase = true) || item.seriesId.isNotBlank()
        val itemKind = if (isEpisode) "jellyfin_episode" else "jellyfin_movie"
        val scopedId = VodDownloadManager.buildScopedJellyfinDownloadId(
            profileId = profileId,
            serverUrl = st.jellyfin.serverUrl,
            userId = st.jellyfin.userId,
            itemKind = itemKind,
            itemId = item.id,
        )
        val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(scopedId) }.getOrDefault(scopedId)
        if (activeJobs[cleanId]?.isActive == true) return scopedId
        val resolvedExt = containerExt.trim().ifBlank { "mp4" }
        val resolvedPosterHeaders = if (posterHeaders.isNotEmpty()) posterHeaders else authHeaders
        val resolvedSidecarsJson = subtitleSidecarsJson.ifBlank { "[]" }
        val resolvedMarkersJson = markersJson.ifBlank { "[]" }
        val itemWithRating = if (item.officialRating == effectiveRating) {
            item
        } else {
            item.copy(officialRating = effectiveRating)
        }
        val resolvedRequest = ResolvedPlaybackRequest(
            url = streamUrl,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = authHeaders,
            allowPrivateLan = allowPrivateLan,
        )
        startDownloadJob(scopedId) {
            val enqueued = withContext(ioDispatcher) {
                manager.enqueueJellyfinDownload(
                    downloadId = scopedId,
                    profileId = profileId,
                    item = itemWithRating,
                    serverUrl = st.jellyfin.serverUrl,
                    userId = st.jellyfin.userId.trim(),
                    streamRefOverride = streamUrl,
                    containerExt = resolvedExt,
                    posterUrl = posterUrl,
                    subtitleSidecarsJson = resolvedSidecarsJson,
                    markersJson = resolvedMarkersJson,
                    jellyfinServerId = jellyfinServerId.trim(),
                    posterHeaders = resolvedPosterHeaders,
                )
            }
            refreshDownloadsSnapshotForProfile(profileId)
            notifyActiveDownloads(enqueued.title)
            val done = manager.download(
                downloadId = enqueued.downloadId,
                request = resolvedRequest,
                maxStorageBytes = platform.maxOfflineStorageBytes(),
                posterDownloadUrl = posterUrl.takeIf { it.isNotBlank() },
                posterHeaders = resolvedPosterHeaders,
                posterAllowPrivateLan = allowPrivateLan,
            )
            refreshDownloadsSnapshotForProfile(profileId)
            notifyDownloadCompletion(done)
        }
        return scopedId
    }

    /** True when one or more mandatory offline subtitle sidecars failed to download for [entry] (P04). */
    fun hasFailedMandatorySidecars(entry: VodDownloadEntity): Boolean =
        Companion.hasFailedMandatorySidecars(entry)

    /** Viewer-facing diagnostic warning when mandatory (forced or selected) external subtitles are missing (P04). */
    fun missingMandatorySubtitleWarning(entry: VodDownloadEntity): String? =
        strings.offlineSubtitleWarning(entry)

    /** True only when [entry] is completed AND has no missing mandatory offline subtitles (P04). */
    fun isOfflineDownloadReadyWithMandatorySubtitles(entry: VodDownloadEntity): Boolean =
        VodDownloadManager.isOfflineDownloadReadyWithMandatorySubtitles(entry)

    /** Count of subtitle sidecars whose acquisition failed or went missing for [entry] (P04). */
    fun failedSidecarCount(entry: VodDownloadEntity): Int =
        Companion.failedSidecarCount(entry)

    /** Completed downloads that have failed mandatory offline subtitles requiring warning before disconnect (P04). */
    fun downloadsWithFailedMandatorySidecars(
        downloads: List<VodDownloadEntity> = ui.value.vodDownloads,
    ): List<VodDownloadEntity> = downloads.filter {
        it.status == VodDownloadEntity.STATUS_COMPLETED && hasFailedMandatorySidecars(it)
    }

    private fun refusedRouteMessage(tier: PlexRouteTier): VmStringKey =
        if (tier == PlexRouteTier.RELAY) VmStringKey.PLEX_DOWNLOAD_RELAY else VmStringKey.PLEX_ENDPOINT_UNREACHABLE

    fun enqueuePlexDownload(
        item: PlexMediaItem,
        mode: PlexDownloadMode,
        subtitleSidecarsJson: String = "[]",
        markersJson: String = "[]",
        resolvedRequest: ResolvedPlaybackRequest? = null,
        serverMachineId: String = "",
        plexUserUuid: String = "",
        plexConfig: PlexConfig? = null,
        plexBaseUrl: String = "",
        routeTier: PlexRouteTier = PlexRouteTier.WAN,
        wifiOnly: Boolean = false,
        maxStorageBytes: Long = platform.maxOfflineStorageBytes(),
        markAsManual: Boolean = true,
    ): String {
        val st = ui.value
        if (!st.enabledModules.plex) {
            toasts.showToast(strings.str(VmStringKey.ERR_MODULE_DISABLED, "Plex"))
            return ""
        }
        if (st.plex.homeSessionLocked) {
            toasts.showToast(strings.str(VmStringKey.PLEX_DOWNLOAD_UNLOCK))
            return ""
        }
        val effectiveSection = resolvePlexSectionTitle(item, st)
        val effectiveRating = resolvePlexItemRating(item, st)
        if (!OfflineDownloadPolicy.allowsEnqueue(effectiveSection, effectiveRating, st)) {
            toasts.showToast(strings.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return ""
        }
        val manager = getOrCreateManager() ?: run {
            toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE))
            return ""
        }
        val profileId = st.activeProfile.id
        val isEpisode = item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()
        val itemKind = if (isEpisode) "plex_episode" else "plex_movie"
        val resolvedMachineId = serverMachineId.ifBlank { st.plex.serverMachineId }
        val resolvedUserUuid = plexUserUuid.ifBlank { st.plex.activeHomeUserUuid }
        val titleDownloadId = buildScopedPlexDownloadId(
            profileId = profileId,
            serverMachineId = resolvedMachineId,
            plexUserUuid = resolvedUserUuid,
            itemKind = itemKind,
            ratingKey = item.ratingKey,
        )
        // Another version is a different file, so a finished copy of the first one must not stand in for it.
        val baseDownloadId = VodDownloadManager.plexVersionDownloadId(profileId, titleDownloadId, item.media, item.primaryMedia)
        val title = if (item.grandparentTitle.isNotBlank() && item.parentIndex != null && item.index != null) {
            "${item.grandparentTitle} · S${item.parentIndex}E${item.index} · ${item.title}"
        } else {
            item.title
        }
        val containerExt = if (mode == PlexDownloadMode.ORIGINAL) {
            item.primaryPart?.container?.ifBlank { "mp4" } ?: "mp4"
        } else {
            "mp4"
        }
        val resolvedMarkersJson = OfflineDownloadMetadataCodec.encode(
            markersJsonOrEmpty = markersJson,
            markers = item.markers,
            plexVersionKey = VodDownloadManager.plexVersionKey(item.primaryMedia),
            contentRating = effectiveRating,
            ratingKnown = true,
            serverIdentity = resolvedMachineId,
            userIdentity = resolvedUserUuid,
        )
        val resolvedSidecarsJson = subtitleSidecarsJson.ifBlank { "[]" }
        val effectiveConfig = plexConfig ?: plexConfigProvider?.invoke()
        val fallbackRoute = plexRouteProvider?.invoke()
        val effectiveBaseUrl = plexBaseUrl.ifBlank { fallbackRoute?.first.orEmpty() }
        val effectiveTier = if (plexBaseUrl.isNotBlank()) routeTier else (fallbackRoute?.second ?: routeTier)
        if (effectiveConfig != null && effectiveBaseUrl.isNotBlank() && !isPlexDownloadRoute(effectiveConfig, effectiveBaseUrl)) {
            toasts.showToast(strings.str(refusedRouteMessage(effectiveTier)))
            return ""
        }
        val useHlsTranscoder = mode != PlexDownloadMode.ORIGINAL &&
            effectiveConfig != null &&
            effectiveBaseUrl.isNotBlank() &&
            (resolvedRequest == null ||
                "/video/:/transcode/universal/start" in resolvedRequest.url ||
                resolvedRequest.url.contains(".m3u8", ignoreCase = true))

        // An independent row keeps the playable original and all other qualities
        // available across quota failure, cancellation, app restart and retry.
        val downloadId = if (useHlsTranscoder) {
            VodDownloadManager.plexTranscodeDownloadId(profileId, baseDownloadId, mode)
        } else baseDownloadId
        val streamRef = resolvedRequest?.url ?: item.primaryPart?.key.orEmpty()

        val dlDirPath = platform.downloadsDirPath()?.trim()?.takeIf { it.isNotEmpty() }?.toPath()
        val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrDefault(downloadId)
        if (activeJobs[cleanId]?.isActive == true) return downloadId

        startDownloadJob(downloadId) {
            if (dlDirPath != null) {
                withContext(ioDispatcher) {
                    if (markAsManual) {
                        PlexSmartDownloadManager.markManualDownload(dlDirPath, downloadId)
                    } else if (itemKind == "plex_episode" &&
                        resolvedMachineId.isNotBlank() &&
                        item.grandparentRatingKey.isNotBlank()
                    ) {
                        PlexSmartDownloadManager.markSmartOwnedEpisodeIfNotManual(
                            downloadsDir = dlDirPath,
                            downloadId = downloadId,
                            rule = PlexDownloadRuleEntity(
                                profileId = profileId,
                                serverMachineId = resolvedMachineId,
                                seriesRatingKey = item.grandparentRatingKey,
                                seriesTitle = item.grandparentTitle,
                            ),
                        )
                    }
                }
            }
            val done = if (useHlsTranscoder) {
                val transcoder = getOrCreateTranscodeDownloader() ?: run {
                    toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DIR_UNAVAILABLE))
                    return@startDownloadJob
                }
                val token = effectiveConfig!!.effectiveTokenForUser(
                    userUuid = resolvedUserUuid.takeIf { it.isNotBlank() },
                    strict = effectiveConfig.hasTrackedHomeUsers ||
                        (resolvedUserUuid.isNotBlank() && !resolvedUserUuid.equals(effectiveConfig.activeHomeUserUuid, ignoreCase = true)),
                )
                if (token.isBlank()) {
                    toasts.showToast(strings.str(VmStringKey.PLEX_DOWNLOAD_TOKEN_MISSING))
                    return@startDownloadJob
                }
                val enqueued = withContext(ioDispatcher) {
                    transcoder.enqueue(
                        downloadId = downloadId,
                        profileId = profileId,
                        item = item,
                        mode = mode,
                        baseUrl = effectiveBaseUrl,
                        token = token,
                        subtitleSidecarsJson = resolvedSidecarsJson,
                        markersJson = resolvedMarkersJson,
                        plexServerMachineId = resolvedMachineId,
                        plexUserUuid = resolvedUserUuid,
                        effectiveSection = effectiveSection,
                        effectiveRating = effectiveRating,
                    )
                }
                refreshDownloadsSnapshotForProfile(profileId)
                notifyActiveDownloads(enqueued.title)
                transcoder.downloadTranscoded(
                    downloadId = enqueued.downloadId,
                    item = item,
                    mode = mode,
                    config = effectiveConfig,
                    baseUrl = effectiveBaseUrl,
                    routeTier = effectiveTier,
                    userUuid = resolvedUserUuid.takeIf { it.isNotBlank() },
                    wifiOnly = wifiOnly,
                    maxStorageBytes = maxStorageBytes,
                )
            } else {
                val token = effectiveConfig?.effectiveTokenForUser(
                    userUuid = resolvedUserUuid.takeIf { it.isNotBlank() },
                    strict = effectiveConfig.hasTrackedHomeUsers ||
                        (resolvedUserUuid.isNotBlank() && !resolvedUserUuid.equals(effectiveConfig.activeHomeUserUuid, ignoreCase = true)),
                ).orEmpty()
                if (effectiveConfig != null && resolvedRequest == null && token.isBlank()) {
                    toasts.showToast(strings.str(VmStringKey.PLEX_DOWNLOAD_TOKEN_MISSING))
                    return@startDownloadJob
                }
                val enqueued = withContext(ioDispatcher) {
                    manager.enqueue(
                        downloadId = downloadId,
                        profileId = profileId,
                        sourceId = "plex",
                        itemKind = itemKind,
                        itemId = item.ratingKey,
                        seriesId = item.grandparentRatingKey.takeIf { it.isNotBlank() },
                        seasonNumber = item.parentIndex ?: 0,
                        episodeNumber = item.index ?: 0,
                        title = title,
                        subtitle = effectiveSection,
                        posterUrl = item.thumb,
                        streamRef = streamRef,
                        containerExt = containerExt,
                        downloadMode = mode.name,
                        subtitleSidecarsJson = resolvedSidecarsJson,
                        markersJson = resolvedMarkersJson,
                        plexServerMachineId = resolvedMachineId,
                        plexUserUuid = resolvedUserUuid,
                    )
                }
                refreshDownloadsSnapshotForProfile(profileId)
                notifyActiveDownloads(enqueued.title)
                val posterDownloadUrl = if (effectiveBaseUrl.isNotBlank() && item.thumb.isNotBlank() && token.isNotBlank()) {
                    PlexClient.buildImageUrl(effectiveBaseUrl, item.thumb, token)
                } else {
                    null
                }
                val allowPosterLan = resolvedRequest?.allowPrivateLan == true || effectiveTier != PlexRouteTier.WAN
                manager.download(
                    downloadId = enqueued.downloadId,
                    request = resolvedRequest,
                    wifiOnly = wifiOnly,
                    maxStorageBytes = maxStorageBytes,
                    posterDownloadUrl = posterDownloadUrl,
                    posterHeaders = resolvedRequest?.headers.orEmpty(),
                    posterAllowPrivateLan = allowPosterLan,
                )
            }
            refreshDownloadsSnapshotForProfile(profileId)
            notifyDownloadCompletion(done)
        }
        return downloadId
    }

    /** [config] is a snapshot, so the live session must still be the account, server and user it describes. */
    private fun canEvaluatePlexSmartRules(state: MainUiState, config: PlexConfig): Boolean {
        val live = state.plex
        if (!state.enabledModules.plex || live.homeSessionLocked || !config.isConfigured) return false
        if (!live.isConfigured || live.serverMachineId.trim() != config.serverMachineId.trim() ||
            !live.activeHomeUserUuid.trim().equals(config.activeHomeUserUuid.trim(), ignoreCase = true)
        ) return false
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        return !(effRules.restricted && effRules.lockReplays)
    }

    fun triggerPlexSmartRulesEvaluationAsync() {
        smartSyncJob?.cancel()
        smartSyncJob = transfers.scope.launch {
            val (cfg, route) = withContext(ioDispatcher) {
                plexConfigProvider?.invoke() to plexRouteProvider?.invoke()
            }
            if (cfg == null || route == null) return@launch
            if (!canEvaluatePlexSmartRules(ui.value, cfg)) return@launch
            evaluatePlexSmartRules(config = cfg, baseUrl = route.first, routeTier = route.second)
        }
    }

    suspend fun evaluatePlexSmartRules(
        config: PlexConfig,
        baseUrl: String,
        routeTier: PlexRouteTier = PlexRouteTier.WAN,
    ): PlexSmartDownloadManager.SmartSyncResult {
        reconcileInterruptedDownloadsOnce()
        if (!isPlexDownloadRoute(config, baseUrl) || !canEvaluatePlexSmartRules(ui.value, config)) {
            return PlexSmartDownloadManager.SmartSyncResult()
        }
        val smart = createSmartDownloadManager() ?: return PlexSmartDownloadManager.SmartSyncResult()
        val evalToken = nextSmartEvalToken.incrementAndGet()
        val result = try {
            withContext(ioDispatcher) {
                // Track this evaluation only. Cancelling its caller could also stop library refresh.
                activeSmartEvalTokens[evalToken] = checkNotNull(currentCoroutineContext()[Job])
                notifyActiveDownloads(null)
                smart.evaluateAndSync(
                    config = config,
                    baseUrl = baseUrl,
                    routeTier = routeTier,
                    shouldContinue = { canEvaluatePlexSmartRules(ui.value, config) },
                    profileTokenResolver = { ruleProfileId, serverMachineId ->
                        val cur = ui.value
                        val effRules = ParentalGate.effectiveRules(cur.parent, cur.activeProfile)
                        val parentAllowed = !(effRules.restricted && effRules.lockReplays)
                        val profileAllowed = ruleProfileId == cur.activeProfile.id && !cur.plex.homeSessionLocked
                        val serverAllowed = serverMachineId.isBlank() || serverMachineId == cur.plex.serverMachineId.trim()
                        if (!parentAllowed || !profileAllowed || !serverAllowed || !canEvaluatePlexSmartRules(cur, config)) {
                            null
                        } else {
                            val userUuid = cur.plex.activeHomeUserUuid.trim()
                            val token = config.effectiveTokenForUser(
                                userUuid = userUuid.takeIf { it.isNotEmpty() },
                                strict = config.hasTrackedHomeUsers || userUuid.isNotEmpty(),
                            )
                            if (token.isBlank()) null else (token to userUuid)
                        }
                    },
                    isItemAllowed = { rule, epItem ->
                        val cur = ui.value
                        val epSection = resolvePlexSectionTitle(epItem, cur, rule.seriesRatingKey)
                        val epRating = resolvePlexItemRating(epItem, cur, rule.seriesRatingKey)
                        cur.activeProfile.id == rule.profileId &&
                            !cur.plex.homeSessionLocked &&
                            OfflineDownloadPolicy.allowsEnqueue(epSection, epRating, cur)
                    },
                    onTransferStateChanged = { downloadId, activeTitle ->
                        if (activeTitle != null) {
                            if (activeSmartEvalTokens[evalToken]?.isActive == true) {
                                activeSmartTransferIds[downloadId] = activeTitle
                                notifyActiveDownloads(activeTitle)
                            }
                            scope.launch {
                                refreshDownloadsSnapshotForProfile(ui.value.activeProfile.id)
                            }
                        } else {
                            activeSmartTransferIds.remove(downloadId)
                            notifyActiveDownloads(null)
                            // A rule turned off mid-transfer pauses its row while other rules continue.
                            scope.launch {
                                refreshDownloadsSnapshotForProfile(ui.value.activeProfile.id)
                            }
                        }
                    },
                )
            }
        } finally {
            activeSmartEvalTokens.remove(evalToken)
            if (activeSmartEvalTokens.size == 0) {
                activeSmartTransferIds.clear()
            }
            notifyActiveDownloads(null)
        }
        refreshDownloadsSnapshotForProfile(ui.value.activeProfile.id)
        return result
    }

    suspend fun upsertPlexSmartRule(rule: PlexDownloadRuleEntity) {
        val profileId = rule.profileId.ifBlank { ui.value.activeProfile.id }
        if (ControllerAccessPolicy.isMutationBlocked(ui.value) || profileId != ui.value.activeProfile.id) return
        val normalized = rule.copy(
            profileId = profileId,
            keepNextUnwatchedCount = rule.keepNextUnwatchedCount.coerceIn(1, 50),
            updatedAtEpochMs = if (rule.updatedAtEpochMs > 0L) rule.updatedAtEpochMs else vmCurrentTimeMs(),
        )
        withContext(ioDispatcher) {
            db.plexDownloadRuleDao().upsert(normalized)
        }
        refreshPlexSmartRules(profileId)
        if (normalized.enabled && ui.value.activeProfile.id == profileId) {
            triggerPlexSmartRulesEvaluationAsync()
        }
    }

    suspend fun deletePlexSmartRule(
        profileId: String = ui.value.activeProfile.id,
        serverMachineId: String,
        seriesRatingKey: String,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value) || profileId != ui.value.activeProfile.id) return
        withContext(ioDispatcher) {
            db.plexDownloadRuleDao().deleteByKey(profileId, serverMachineId, seriesRatingKey)
        }
        refreshPlexSmartRules(profileId)
    }

    suspend fun refreshPlexSmartRules(profileId: String = ui.value.activeProfile.id) {
        val rules = withContext(ioDispatcher) {
            runSuspendCatching { db.plexDownloadRuleDao().getForProfile(profileId) }.getOrDefault(emptyList())
        }
        withContext(mainImmediate) {
            if (ui.value.activeProfile.id == profileId) {
                ui.update { cur -> cur.copy(plex = cur.plex.copy(smartRules = rules)) }
            }
        }
    }

    /**
     * Deletes watched Plex episode downloads covered by an enabled auto-delete rule
     * ONLY once [plex_offline_progress_outbox] has no pending unsynced entry for that item.
     */
    @Throws(Exception::class)
    suspend fun pruneWatchedPlexDownloadsIfSynced(
        profileId: String = ui.value.activeProfile.id,
        watchedRatingKeys: Set<String> = emptySet(),
        seriesRatingKey: String? = null,
        serverMachineId: String? = null,
        plexUserUuid: String? = null,
    ): Int {
        val smart = createSmartDownloadManager()
        val deleted = withContext(ioDispatcher) {
            if (smart != null) {
                smart.pruneWatchedAndSynced(
                    profileId = profileId,
                    watchedRatingKeys = watchedRatingKeys,
                    seriesRatingKey = seriesRatingKey,
                    serverMachineId = serverMachineId,
                    plexUserUuid = plexUserUuid,
                )
            } else {
                0
            }
        }
        if (deleted > 0) {
            refreshDownloadsSnapshotForProfile(profileId)
        }
        return deleted
    }

    private suspend fun cancelAndJoinActiveJob(cleanId: String): Boolean {
        val jobToCancel = activeJobs.remove(cleanId) ?: return false
        if (jobToCancel !== currentCoroutineContext()[Job]) {
            jobToCancel.cancelAndJoin()
        } else {
            jobToCancel.cancel()
        }
        return true
    }

    private suspend fun cancelAndJoinSmartSyncJob() {
        val sj = smartSyncJob
        smartSyncJob = null
        if (sj != null) {
            if (sj !== currentCoroutineContext()[Job]) {
                sj.cancelAndJoin()
            } else {
                sj.cancel()
            }
        }
        val evals = activeSmartEvalTokens.snapshot()
        for ((token, evalJob) in evals) {
            if (evalJob !== currentCoroutineContext()[Job]) {
                evalJob.cancelAndJoin()
            } else {
                evalJob.cancel()
            }
            activeSmartEvalTokens.remove(token, evalJob)
        }
    }

    // Cancellation can publish PAUSED before manager.pause finishes. Order commands at
    // submission so that a late pause cannot cancel a newly resumed transfer. Only the
    // command waits here. Transfers run independently and can still be interrupted.
    private fun launchDownloadControl(cleanId: String, command: suspend () -> Unit) {
        val done = CompletableDeferred<Unit>()
        val previous = pendingControls.replace(cleanId, done)
        scope.launch {
            previous?.await()
            command()
        }.invokeOnCompletion {
            pendingControls.remove(cleanId, done)
            done.complete(Unit)
        }
    }

    fun pauseVodDownload(downloadId: String, userInitiated: Boolean = true) {
        val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrNull() ?: return
        val initiatingProfile = ui.value.activeProfile.id
        val cached = ui.value.vodDownloads.firstOrNull { it.downloadId == cleanId }
        if (cached != null && !OfflineDownloadPolicy.canDeleteOrPause(cached, ui.value)) {
            toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
            return
        }
        val manager = getOrCreateManager()
        val transcoder = getOrCreateTranscodeDownloader()
        launchDownloadControl(cleanId) {
            val mutated = withContext(ioDispatcher) {
                val existing = db.vodDownloadDao().getById(cleanId) ?: return@withContext false
                if (existing.profileId != initiatingProfile || !OfflineDownloadPolicy.canDeleteOrPause(existing, ui.value)) {
                    return@withContext false
                }
                val wasManualActive = cancelAndJoinActiveJob(existing.iptvTransfer()?.key ?: cleanId)
                val wasSmartActive = activeSmartTransferIds.remove(cleanId) != null ||
                    (!wasManualActive && smartSyncJob?.isActive == true && existing.sourceId == "plex" &&
                        (existing.status == VodDownloadEntity.STATUS_DOWNLOADING || existing.status == VodDownloadEntity.STATUS_QUEUED))
                if (wasSmartActive) {
                    cancelAndJoinSmartSyncJob()
                }
                if (existing.sourceId == "plex" &&
                    existing.downloadMode != PlexDownloadMode.ORIGINAL.name &&
                    transcoder != null
                ) {
                    transcoder.pause(cleanId, userInitiated = userInitiated)
                } else {
                    manager?.pause(cleanId, userInitiated = userInitiated)
                }
                true
            }
            if (!mutated) {
                toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
                return@launchDownloadControl
            }
            refreshDownloadsSnapshotForProfile(ui.value.activeProfile.id)
            notifyActiveDownloads(null)
        }
    }

    fun resumeVodDownload(
        downloadId: String,
        resolvedRequest: ResolvedPlaybackRequest? = null,
    ) {
        val st = ui.value
        val effectiveRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (effectiveRules.restricted && effectiveRules.lockReplays) {
            toasts.showToast(strings.str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return
        }
        val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrNull() ?: return
        val cached = st.vodDownloads.firstOrNull { it.downloadId == cleanId }
        if (cached != null && !OfflineDownloadPolicy.canMutate(cached, st)) {
            toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
            return
        }
        val manager = getOrCreateManager() ?: return
        val profileId = st.activeProfile.id
        launchDownloadControl(cleanId) {
            val existing = withContext(ioDispatcher) { db.vodDownloadDao().getById(cleanId) } ?: return@launchDownloadControl
            if (existing.profileId != profileId || !OfflineDownloadPolicy.canMutate(existing, ui.value)) {
                toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
                return@launchDownloadControl
            }
            val iptvTransfer = existing.iptvTransfer()
            if (activeJobs[iptvTransfer?.key ?: cleanId]?.isActive == true) return@launchDownloadControl
            startDownloadJob(cleanId, iptvTransfer) {
                if (!OfflineDownloadPolicy.canMutate(existing, ui.value)) return@startDownloadJob
                notifyActiveDownloads(existing.title)
                val mode = PlexDownloadMode.fromString(existing.downloadMode)
                val (cfg, route) = withContext(ioDispatcher) {
                    plexConfigProvider?.invoke() to plexRouteProvider?.invoke()
                }
                if (existing.sourceId == "plex" && cfg != null && route != null && !isPlexDownloadRoute(cfg, route.first)) {
                    toasts.showToast(strings.str(refusedRouteMessage(route.second)))
                    return@startDownloadJob
                }
                val isPlexTranscode = existing.sourceId == "plex" &&
                    mode != PlexDownloadMode.ORIGINAL && resolvedRequest == null
                val done = if (existing.itemKind == VodDownloadManager.CATCHUP) {
                    transferArchive(manager, existing)
                } else if (isPlexTranscode) {
                    val transcoder = getOrCreateTranscodeDownloader()
                    if (cfg == null || route == null || transcoder == null) {
                        toasts.showToast(strings.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE))
                        return@startDownloadJob
                    }
                    val plexClient = plexClientFactory()
                    val token = cfg!!.effectiveTokenForUser(
                        userUuid = existing.plexUserUuid.takeIf { it.isNotBlank() },
                        strict = cfg.hasTrackedHomeUsers || existing.plexUserUuid.isNotBlank(),
                    )
                    if (token.isBlank()) {
                        toasts.showToast(strings.str(VmStringKey.PLEX_DOWNLOAD_TOKEN_MISSING))
                        return@startDownloadJob
                    }
                    val fetchedItem = withContext(ioDispatcher) {
                        runSuspendCatching {
                            plexClient.fetchMetadataDetail(
                                baseUrl = route!!.first,
                                token = token,
                                clientIdentifier = cfg.clientIdentifier,
                                ratingKey = existing.itemId,
                                forceRefresh = true,
                            )
                        }.getOrNull()
                    }
                    // Fresh metadata marks the server's default version, not the one this download was started for.
                    val version = fetchedItem?.let { VodDownloadManager.plexTranscodeVersion(existing, it.media) }
                    if (version == null && (VodDownloadManager.isOtherPlexTranscodeVersion(existing) ||
                            (fetchedItem?.media?.size ?: 0) > 1)) {
                        val detail = if (fetchedItem == null || fetchedItem.media.isEmpty()) {
                            "Plex version details are unavailable"
                        } else {
                            VodDownloadManager.ERR_PLEX_VERSION_MISSING
                        }
                        withContext(ioDispatcher) {
                            db.vodDownloadDao().updateProgress(
                                downloadId = cleanId,
                                bytesDownloaded = existing.bytesDownloaded,
                                totalBytes = existing.totalBytes,
                                status = VodDownloadEntity.STATUS_FAILED,
                                errorDetail = detail,
                                updatedAtEpochMs = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                            )
                        }
                        refreshDownloadsSnapshotForProfile(profileId)
                        toasts.showToast(scrubErrorDetail(detail))
                        return@startDownloadJob
                    }
                    val fullItem = version?.startPart?.let { fetchedItem?.withSelectedVersion(it.id) } ?: fetchedItem ?: PlexMediaItem(
                        ratingKey = existing.itemId,
                        key = "/library/metadata/${existing.itemId}",
                        type = if (existing.itemKind == "plex_episode") "episode" else "movie",
                        title = existing.title,
                        grandparentRatingKey = existing.seriesId.orEmpty(),
                        parentIndex = existing.seasonNumber.takeIf { it > 0 },
                        index = existing.episodeNumber.takeIf { it > 0 },
                    )
                    val effectiveWifiOnly = requiresWifiOnResume(existing, ui.value.plex.smartRules)
                    transcoder.downloadTranscoded(
                        downloadId = cleanId,
                        item = fullItem,
                        mode = mode,
                        config = cfg,
                        baseUrl = route!!.first,
                        routeTier = route.second,
                        userUuid = existing.plexUserUuid.takeIf { it.isNotBlank() },
                        wifiOnly = effectiveWifiOnly,
                        maxStorageBytes = platform.maxOfflineStorageBytes(),
                    )
                } else {
                    val effectiveWifiOnly = requiresWifiOnResume(existing, ui.value.plex.smartRules)
                    val liveMaxBytes = platform.maxOfflineStorageBytes()
                    if (existing.itemKind.startsWith("iptv_")) {
                        // M77: Rebuild full IPTV VOD request (UA, Referer, per-entry headers, Stalker portal).
                        val effectiveReq = resolvedRequest ?: withContext(ioDispatcher) {
                            runSuspendCatching { iptvResumeRequestResolver?.invoke(existing) }.getOrNull()
                        }
                        if (effectiveReq == null && (existing.streamRef.isBlank() || iptvResumeRequestResolver != null)) {
                            val msg = "Open the title in On Demand to resume this download"
                            withContext(ioDispatcher) {
                                db.vodDownloadDao().updateProgress(
                                    downloadId = cleanId,
                                    bytesDownloaded = existing.bytesDownloaded,
                                    totalBytes = existing.totalBytes,
                                    status = VodDownloadEntity.STATUS_FAILED,
                                    errorDetail = msg,
                                    updatedAtEpochMs = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                                )
                            }
                            existing.copy(status = VodDownloadEntity.STATUS_FAILED, errorDetail = msg)
                        } else {
                            withIptvCapacityLease(
                                manager = manager,
                                row = existing,
                                onLimitReached = { pauseForCapacityLimit(existing) },
                                block = {
                                    manager.resume(
                                        cleanId,
                                        effectiveReq,
                                        wifiOnly = effectiveWifiOnly,
                                        maxStorageBytes = liveMaxBytes,
                                    )
                                },
                            )
                        }
                    } else {
                        val thumb = existing.posterUrl.takeIf {
                            existing.sourceId == "plex" && it.startsWith("/") && !it.startsWith("//") &&
                                (it.startsWith("/library/") || it.startsWith("/photo/"))
                        }
                        val token = if (existing.sourceId != "plex") null else cfg?.effectiveTokenForUser(
                            userUuid = existing.plexUserUuid.takeIf(String::isNotBlank),
                            strict = cfg.hasTrackedHomeUsers || existing.plexUserUuid.isNotBlank(),
                        )?.takeIf(String::isNotBlank)
                        // The stored URL names the route used at enqueue time, which may be gone.
                        val routedUrl = if (existing.sourceId == "plex" && resolvedRequest == null && cfg != null && route != null) {
                            withContext(ioDispatcher) {
                                VodDownloadManager.rebasePlexUrlOntoBase(
                                    StreamUrlResolver.resolveStreamRef(
                                        existing.streamRef,
                                        secretStore.getSecrets(existing.sourceId),
                                        useBackupDns = true,
                                    ),
                                    route.first,
                                )
                            }
                        } else ""
                        if (routedUrl.isNotEmpty() && token == null) {
                            toasts.showToast(strings.str(VmStringKey.PLEX_DOWNLOAD_TOKEN_MISSING))
                            return@startDownloadJob
                        }
                        val effectiveReq = if (routedUrl.isNotEmpty() && token != null && route != null) {
                            ResolvedPlaybackRequest(
                                url = routedUrl,
                                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                                headers = mapOf("X-Plex-Token" to token),
                                allowPrivateLan = route.second != PlexRouteTier.WAN ||
                                    routedUrl.toParsedHttpUrlOrNull()?.host
                                        ?.let(StreamUrlResolver::isPrivateLanHostString) == true,
                            )
                        } else resolvedRequest
                        val poster = if (token != null && route != null && thumb != null) {
                            PlexClient.buildImageUrl(route.first, thumb, token)
                        } else null
                        manager.resume(
                            cleanId,
                            effectiveReq,
                            wifiOnly = effectiveWifiOnly,
                            maxStorageBytes = liveMaxBytes,
                            posterDownloadUrl = poster,
                            posterHeaders = if (poster != null && token != null) mapOf("X-Plex-Token" to token) else emptyMap(),
                            posterAllowPrivateLan = poster != null && route?.second != PlexRouteTier.WAN,
                        )
                    }
                }
                refreshDownloadsSnapshotForProfile(profileId)
                notifyDownloadCompletion(done)
            }
        }
    }

    private suspend fun cancelEntryOrFallback(
        cleanId: String,
        entry: VodDownloadEntity,
        manager: VodDownloadManager?,
        transcoder: PlexTranscodeDownloader?,
    ): Boolean {
        return if (entry.sourceId == "plex" &&
            entry.downloadMode != PlexDownloadMode.ORIGINAL.name &&
            transcoder != null
        ) {
            transcoder.cancel(cleanId, deleteRecord = true)
        } else if (manager != null) {
            manager.cancel(cleanId, deleteRecord = true)
        } else if (transcoder != null) {
            transcoder.cancel(cleanId, deleteRecord = true)
        } else {
            val deleted = entry.localPath.isBlank() || platform.deleteLocalFile(entry.localPath)
            if (deleted) db.vodDownloadDao().deleteById(cleanId)
            deleted
        }
    }

    fun deleteVodDownload(downloadId: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
            toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrNull() ?: return
        val cached = ui.value.vodDownloads.firstOrNull { it.downloadId == cleanId }
        if (cached != null && !OfflineDownloadPolicy.canDeleteOrPause(cached, ui.value)) {
            toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
            return
        }
        val manager = getOrCreateManager()
        val transcoder = getOrCreateTranscodeDownloader()
        val profileId = ui.value.activeProfile.id
        launchDownloadControl(cleanId) {
            val mutated = withContext(ioDispatcher) {
                val entry = db.vodDownloadDao().getById(cleanId) ?: return@withContext null
                if (entry.profileId != profileId || !OfflineDownloadPolicy.canDeleteOrPause(entry, ui.value)) {
                    return@withContext null
                }
                withContext(mainImmediate) {
                    val sp = ui.value.singlePlayer
                    if (playback.isSinglePlayerOpen() && sp.isOfflinePlayback &&
                        sp.activeChannelId == entry.downloadId
                    ) {
                        playback.closeSinglePlayer()
                    }
                }
                val wasManualActive = cancelAndJoinActiveJob(entry.iptvTransfer()?.key ?: cleanId)
                val wasSmartActive = activeSmartTransferIds.remove(cleanId) != null ||
                    (!wasManualActive && smartSyncJob?.isActive == true && entry.sourceId == "plex" &&
                        (entry.status == VodDownloadEntity.STATUS_DOWNLOADING || entry.status == VodDownloadEntity.STATUS_QUEUED))
                if (wasSmartActive) {
                    cancelAndJoinSmartSyncJob()
                }
                cancelEntryOrFallback(
                    cleanId = cleanId,
                    entry = entry,
                    manager = manager,
                    transcoder = transcoder,
                )
            }
            if (mutated == null) {
                toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
                return@launchDownloadControl
            }
            if (!mutated) toasts.showToast(strings.str(VmStringKey.VOD_DOWNLOAD_FAILED))
            refreshDownloadsSnapshotForProfile(profileId)
            notifyActiveDownloads(null)
        }
    }

    /**
     * Cancels and deletes all offline download files and DB rows belonging to [profileId]
     * so deleting a profile never orphans multi-GB media files on disk.
     */
    suspend fun deleteAllForProfile(profileId: String) {
        val cleanProfileId = profileId.trim()
        if (cleanProfileId.isEmpty()) return
        val manager = getOrCreateManager()
        val transcoder = getOrCreateTranscodeDownloader()
        withContext(mainImmediate) {
            if (ui.value.activeProfile.id == cleanProfileId &&
                playback.isSinglePlayerOpen() &&
                ui.value.singlePlayer.isOfflinePlayback
            ) {
                playback.closeSinglePlayer()
            }
        }
        // One locked file must not keep the profile's other media on disk.
        val allRemoved = withContext(ioDispatcher) {
            cancelAndJoinSmartSyncJob()
            var removed = true
            val entries = db.vodDownloadDao().getForProfile(cleanProfileId)
            for (entry in entries) {
                val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(entry.downloadId) }.getOrNull()
                if (cleanId != null) {
                    while (true) {
                        val pending = pendingControls[cleanId] ?: break
                        pending.await()
                    }
                    activeSmartTransferIds.remove(cleanId)
                    val iptvKey = entry.iptvTransfer()?.key
                    if (iptvKey != null) cancelAndJoinActiveJob(iptvKey)
                    cancelAndJoinActiveJob(cleanId)
                    if (!cancelEntryOrFallback(cleanId, entry, manager, transcoder)) removed = false
                } else {
                    db.vodDownloadDao().deleteById(entry.downloadId)
                }
            }
            removed
        }
        if (ui.value.activeProfile.id == cleanProfileId) {
            refreshDownloadsSnapshotForProfile(cleanProfileId)
        }
        notifyActiveDownloads(null)
        if (!allRemoved) throw OfflineMediaRemovalFailed()
    }

    private fun scrubErrorDetail(raw: String?): String = strings.str(
        when (raw?.trim()) {
            VodDownloadManager.ERR_WIFI_REQUIRED -> VmStringKey.VOD_DOWNLOAD_WIFI
            VodDownloadManager.ERR_QUOTA_EXCEEDED -> VmStringKey.VOD_DOWNLOAD_QUOTA
            VodDownloadManager.ERR_INSUFFICIENT_STORAGE -> VmStringKey.VOD_DOWNLOAD_STORAGE
            VodDownloadManager.ERR_PLEX_VERSION_MISSING -> VmStringKey.PLEX_DOWNLOAD_VERSION_MISSING
            else -> VmStringKey.VOD_DOWNLOAD_FAILED
        },
    )

    fun playOfflineDownload(downloadId: String) {
        val st = ui.value
        val effectiveRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (effectiveRules.restricted && effectiveRules.lockReplays) {
            toasts.showToast(strings.str(VmStringKey.ERR_VOD_PLAYBACK_PARENTAL))
            return
        }
        val inState = st.vodDownloads.firstOrNull { it.downloadId == downloadId }
        if (inState != null) {
            if (!canAccessOfflineDownload(inState, st)) {
                toasts.showToast(
                    if (inState.profileId != st.activeProfile.id) strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE)
                    else strings.str(VmStringKey.ERR_VOD_PLAYBACK_PARENTAL),
                )
                return
            }
            if (inState.status != VodDownloadEntity.STATUS_COMPLETED || inState.localPath.isBlank()) {
                toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_NOT_READY))
                return
            }
            openOfflineFile(inState)
            return
        }
        scope.launch {
            val loaded = withContext(ioDispatcher) { db.vodDownloadDao().getById(downloadId) }
            withContext(mainImmediate) {
                val latest = ui.value
                if (loaded == null) {
                    toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_NOT_READY))
                    return@withContext
                }
                if (!canAccessOfflineDownload(loaded, latest)) {
                    toasts.showToast(
                        if (loaded.profileId != latest.activeProfile.id) strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE)
                        else strings.str(VmStringKey.ERR_VOD_PLAYBACK_PARENTAL),
                    )
                    return@withContext
                }
                if (loaded.status != VodDownloadEntity.STATUS_COMPLETED || loaded.localPath.isBlank()) {
                    toasts.showToast(strings.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_NOT_READY))
                    return@withContext
                }
                openOfflineFile(loaded)
            }
        }
    }

    internal fun activeJobForTest(downloadId: String): Job? {
        val id = VodDownloadManager.sanitizeIdComponent(downloadId)
        val row = ui.value.vodDownloads.firstOrNull { it.downloadId == id }
        return activeJobs[row?.iptvTransfer()?.key ?: id]
    }

    private fun startDownloadJob(downloadId: String, iptv: IptvTransfer? = null, block: suspend () -> Unit) {
        val cleanId = runCatching { VodDownloadManager.sanitizeIdComponent(downloadId) }.getOrDefault(downloadId)
        val jobKey = iptv?.key ?: cleanId
        lateinit var job: Job
        var priorJob: Job? = null
        job = transfers.scope.launch(start = CoroutineStart.LAZY) {
            try {
                priorJob?.let { prev ->
                    if (prev !== job) {
                        withContext(NonCancellable) {
                            prev.cancelAndJoin()
                        }
                    }
                }
                ensureActive()
                block()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                val safeDetail = scrubErrorDetail(t.message)
                val targetProfileId = withContext(NonCancellable + ioDispatcher) {
                    // Failed ownership checks must never mark another item's row failed.
                    val rowId = if (iptv == null) cleanId else iptv.rowId
                    val existing = rowId?.let { id ->
                        runSuspendCatching { db.vodDownloadDao().getById(id) }.getOrNull()
                    }?.takeIf { iptv == null || it.iptvTransfer()?.key == jobKey }
                    if (existing != null &&
                        existing.status != VodDownloadEntity.STATUS_COMPLETED &&
                        existing.status != VodDownloadEntity.STATUS_CANCELLED &&
                        existing.status != VodDownloadEntity.STATUS_PAUSED
                    ) {
                        runSuspendCatching {
                            db.vodDownloadDao().updateProgress(
                                downloadId = existing.downloadId,
                                bytesDownloaded = existing.bytesDownloaded,
                                totalBytes = existing.totalBytes,
                                status = VodDownloadEntity.STATUS_FAILED,
                                errorDetail = safeDetail,
                                updatedAtEpochMs = vmCurrentTimeMs(),
                            )
                        }
                    }
                    existing?.profileId ?: ui.value.activeProfile.id
                }
                runSuspendCatching {
                    withContext(NonCancellable) {
                        refreshDownloadsSnapshotForProfile(targetProfileId)
                    }
                }
                toasts.showToast(safeDetail)
            } finally {
                activeJobs.remove(jobKey, job)
                notifyActiveDownloads(null)
            }
        }
        priorJob = activeJobs.replace(jobKey, job)
        priorJob?.cancel()
        if (!job.start() && job.isCancelled) {
            activeJobs.remove(jobKey, job)
        }
    }

    private suspend fun refreshDownloadsSnapshotForProfile(profileId: String) {
        val rawRows = withContext(ioDispatcher) {
            runSuspendCatching { db.vodDownloadDao().getForProfile(profileId) }.getOrNull()
        } ?: return
        val manager = getOrCreateManager()
        val rows = if (manager != null) {
            withContext(ioDispatcher) {
                rawRows.map { row ->
                    val (rebased, path) = manager.rebaseEntry(row)
                    if (path != null && rebased != row) {
                        runSuspendCatching { db.vodDownloadDao().upsert(rebased) }
                        rebased
                    } else {
                        row
                    }
                }
            }
        } else {
            rawRows
        }
        withContext(mainImmediate) {
            if (ui.value.activeProfile.id == profileId) {
                onRawDownloadsRefreshed(rows)
                ui.update { cur -> cur.copy(vodDownloads = filterAccessibleDownloads(rows, cur)) }
            }
        }
    }

    fun pauseAllForServiceTimeout() {
        // A service owns all manual jobs even if the profile changed. Cancel them
        // synchronously so each transfer engine can save its partial checkpoint.
        // User-triggered pause/delete remain governed by OfflineDownloadPolicy.
        val running = activeJobs.snapshot()
        running.values.forEach { it.cancel() }
        cancelSmartSyncForServiceTimeout()
        if (running.isEmpty()) return
        transfers.scope.launch(ioDispatcher) {
            running.values.forEach { it.join() }
            // Cancellation between enqueue and engine startup has no engine
            // checkpoint. Mark only those owned rows that still need pausing.
            val rows = runSuspendCatching { db.vodDownloadDao().getAll() }.getOrElse { return@launch }
            for (row in rows) {
                val key = row.iptvTransfer()?.key ?: row.downloadId
                if (key !in running || activeJobs[key] != null) continue
                if (row.status != VodDownloadEntity.STATUS_QUEUED &&
                    row.status != VodDownloadEntity.STATUS_DOWNLOADING) continue
                runSuspendCatching {
                    if (row.sourceId == "plex" && row.downloadMode != PlexDownloadMode.ORIGINAL.name) {
                        getOrCreateTranscodeDownloader()?.pause(row.downloadId, userInitiated = false)
                    } else {
                        getOrCreateManager()?.pause(row.downloadId, userInitiated = false)
                    }
                }
            }
        }
    }

    fun cancelSmartSyncForServiceTimeout() = cancelPlexSmartSync()

    /** Stops every evaluation. Unfinished rows stay resumable, as after a service timeout. */
    fun cancelPlexSmartSync() {
        val evals = activeSmartEvalTokens.snapshot()
        val runningSmart = smartSyncJob
        smartSyncJob = null
        evals.values.forEach { it.cancel() }
        runningSmart?.cancel()
        if (evals.isEmpty() && runningSmart == null) {
            activeSmartTransferIds.clear()
            notifyActiveDownloads(null)
            return
        }
        transfers.scope.launch(ioDispatcher) {
            for ((token, evalJob) in evals) {
                evalJob.join()
                activeSmartEvalTokens.remove(token, evalJob)
            }
            runningSmart?.join()
            if (activeSmartEvalTokens.size == 0) {
                activeSmartTransferIds.clear()
            }
            notifyActiveDownloads(null)
        }
    }

    private fun notifyActiveDownloads(activeTitle: String?) {
        val smartActiveCount = activeSmartTransferIds.size
        val evalOverhead = if (smartActiveCount == 0 && activeSmartEvalTokens.size > 0) 1 else 0
        val count = activeJobs.size + smartActiveCount + evalOverhead
        val effectiveTitle = if (count > 0) {
            activeTitle ?: activeSmartTransferIds.snapshot().values.firstOrNull()
        } else {
            null
        }
        if (count > 0) {
            transfers.checkpointDatabase = db
            if (!cleared) transfers.timeoutHandler = serviceTimeoutHandler
        } else if (transfers.timeoutHandler === serviceTimeoutHandler) {
            transfers.timeoutHandler = null
        }
        platform.onDownloadActiveChanged(count, effectiveTitle)
    }

    override fun onCleared() {
        cleared = true
        super.onCleared()
        if (transfers.timeoutHandler === serviceTimeoutHandler) {
            transfers.timeoutHandler = null
        }
        // Only the owner of the registry can stop the service and cancel active transfers.
        if (platform.transferRegistry != null) return
        smartSyncJob?.cancel()
        smartSyncJob = null
        for (job in activeSmartEvalTokens.snapshot().values) {
            job.cancel()
        }
        for (job in activeJobs.snapshot().values) {
            job.cancel()
        }
        activeJobs.clear()
        activeSmartTransferIds.clear()
        activeSmartEvalTokens.clear()
        platform.onDownloadActiveChanged(0, null)
    }

    companion object {
        fun canAccessOfflineDownload(
            entry: VodDownloadEntity,
            state: MainUiState,
            activeJellyfinServerId: String = "",
        ): Boolean = OfflineDownloadPolicy.canAccess(
            entry = entry,
            state = state,
            activeJellyfinServerId = activeJellyfinServerId,
        )

        fun hasFailedMandatorySidecars(entry: VodDownloadEntity): Boolean {
            val env = OfflineDownloadMetadataCodec.decode(entry.markersJson)
            return env.hasFailedMandatorySidecars || OfflineSidecarCodec.hasFailedMandatorySidecars(entry.subtitleSidecarsJson)
        }

        fun missingMandatorySubtitleWarning(entry: VodDownloadEntity): String? =
            VodDownloadManager.missingMandatorySubtitleWarning(entry)

        fun failedSidecarCount(entry: VodDownloadEntity): Int {
            val env = OfflineDownloadMetadataCodec.decode(entry.markersJson)
            return maxOf(env.failedSidecarCount, OfflineSidecarCodec.failedSidecars(entry.subtitleSidecarsJson).size)
        }
    }
}
