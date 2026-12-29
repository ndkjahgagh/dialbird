package com.dialbird.app.recording

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import com.dialbird.app.CustomSeedApplier
import com.dialbird.app.R
import com.dialbird.app.cast.CastLease
import com.dialbird.app.cast.connectPersistedCastSession
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.core.SharedPrefsCastPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.OutputStream
import java.nio.file.FileSystemException
import javax.net.ssl.SSLException

internal class RecordingAdmission(
    val item: Recording,
    val store: CredentialStore,
    val sources: List<PlaylistSourceEntity>,
    val provider: RecordingProvider,
)

internal class RecordingRequestPlan(
    val primary: ResolvedPlaybackRequest,
    val backup: () -> ResolvedPlaybackRequest?,
)

internal data class RecordingOutcome(
    val playable: Boolean,
    val status: String,
    val detailCode: String,
    val deleteLocal: Boolean,
    val deleteSaf: Boolean,
    val deleteSmb: Boolean,
)

internal fun recordingOutcome(
    playable: Boolean,
    disabled: Boolean = false,
    incomplete: Boolean = false,
    detailCode: String? = null,
    interrupted: Boolean = false,
    stopped: Boolean = false,
    storageFallback: Boolean = false,
    failovers: Int = 0,
    safConfirmedEmpty: Boolean = false,
    smbReachable: Boolean = false,
): RecordingOutcome {
    val status = when {
        !playable && disabled -> Recording.SKIPPED
        !playable -> Recording.FAILED
        interrupted || incomplete -> Recording.PARTIAL
        else -> Recording.COMPLETE
    }
    val code = when {
        !playable && disabled -> RecordingDetailCodes.SOURCE_DISABLED
        !playable && stopped -> RecordingDetailCodes.STOPPED_BY_USER
        interrupted -> RecordingDetailCodes.INTERRUPTED
        !playable -> detailCode ?: RecordingDetailCodes.STREAM_ERROR
        status == Recording.PARTIAL -> detailCode ?: RecordingDetailCodes.PARTIAL
        stopped -> RecordingDetailCodes.STOPPED_BY_USER
        storageFallback -> RecordingDetailCodes.STORAGE_FALLBACK
        failovers > 0 -> RecordingDetailCodes.FAILOVER_RECOVERED
        else -> RecordingDetailCodes.COMPLETED
    }
    return RecordingOutcome(
        playable, status, code,
        deleteLocal = !playable,
        deleteSaf = !playable && safConfirmedEmpty,
        deleteSmb = !playable && smbReachable,
    )
}

internal fun classifyRecordingFailure(context: Context, error: Exception): Pair<String, String> {
    val loc = AppLocaleContext.wrap(context)
    if (error is CaptureError) {
        val msg = error.message ?: loc.getString(R.string.recordings_detail_provider_could_not_supply)
        val code = error.detailCode ?: when {
            msg.contains("storage is low", true) || msg.contains("storage is unavailable", true) ->
                RecordingDetailCodes.NO_SPACE
            msg.contains("protects the stream", true) || msg.contains("Encrypted HLS", true) ->
                RecordingDetailCodes.PROTECTED_STREAM
            msg.contains("window was missed", true) -> RecordingDetailCodes.MISSED_WINDOW
            else -> RecordingDetailCodes.STREAM_ERROR
        }
        return msg to code
    }
    val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
    return when {
        causes.any { it.message?.contains("requires HTTPS to protect credentials", true) == true } ->
            loc.getString(R.string.recordings_detail_https_blocked) to RecordingDetailCodes.STREAM_ERROR
        causes.any {
            it is StorageSinkException ||
                it is FileSystemException || it is FileNotFoundException ||
                (it is ErrnoException && it.errno == OsConstants.ENOSPC)
        } -> loc.getString(R.string.recordings_detail_write_failed) to RecordingDetailCodes.NO_SPACE
        causes.any { it is SSLException } ->
            loc.getString(R.string.recordings_detail_ssl_failed) to RecordingDetailCodes.STREAM_ERROR
        else -> loc.getString(R.string.recordings_detail_stream_unrecordable) to RecordingDetailCodes.STREAM_ERROR
    }
}

internal suspend fun RecordingRun.admit(hasBridge: Boolean, adjacentStart: Long?): RecordingAdmission? {
    // M167: Acquire provisional wakelock immediately at the top of runRecording and hand off
    // from RecordingScheduler's bridging wakelock before any IO or DB work runs.
    wake.acquire(60_000L)
    if (hasBridge) RecordingScheduler.releaseStartBridgeWakeLock()
    withContext(Dispatchers.IO) {
        val prefStore = AndroidSharedPreferencesStore(service.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE))
        StreamUrlResolver.hydrateStrictHttpsPref(prefStore)
        PublicDohResolver.hydrateFromPrefs(prefStore)
        service.cachedParentalRestricted = runSuspendCatching { service.externalPolicy().mutationRestricted }.getOrDefault(true)
    }
    val item = dao.find(id) ?: return null
    RecordingScheduler.traceStart(service, id, "service_read", item.startMs)
    if (adjacentStart != null && (item.status != Recording.SCHEDULED || item.startMs != adjacentStart ||
            RecordingScheduler.isAfterBoot(item) || System.currentTimeMillis() !in item.startMs until item.endMs)) return null
    // Remote household NAS index rows belong to the peer TV that is recording them — never capture locally.
    if (item.sourceId == Recording.NAS_SHARED_SOURCE_ID) return null
    // Only this instance can own an id in tasks. ACTIVE here means Android redelivered
    // the original intent after the recording process died.
    if (item.status != Recording.ACTIVE &&
        dao.transitionWithCode(id, Recording.SCHEDULED, Recording.ACTIVE, "", RecordingDetailCodes.ACTIVE) == 0) return null
    record = item
    activeSafUri.set(item.safDocumentUri)
    activeSmbPath.set(item.smbRelativePath)
    activeSmbTargetId.set(item.smbTargetId)
    task.endMs = item.endMs
    resumedAfterRestart = item.status == Recording.ACTIVE || RecordingScheduler.isAfterBoot(item)
    preservePriorAdMarkers = resumedAfterRestart && !item.adMarkersJson.isNullOrBlank()
    if (preservePriorAdMarkers) {
        latestAdMarkersJson.set(item.adMarkersJson)
    }
    if (resumedAfterRestart) {
        detail = service.locStr(R.string.recordings_detail_interrupted_resumed)
        incomplete = true
    }
    if (item.status == Recording.ACTIVE && RecordingScheduler.isAfterBoot(item)) {
        dao.transitionWithCode(id, Recording.ACTIVE, Recording.ACTIVE, "", RecordingDetailCodes.ACTIVE)
    }
    val actualStart = System.currentTimeMillis()
    startedLate = actualStart - item.startMs > 60_000
    val remaining = item.endMs - actualStart
    if (remaining <= 0) {
        RecordingScheduler.traceStart(service, id, "expired_claim", item.startMs)
        detailCode = RecordingDetailCodes.MISSED_WINDOW
        throw CaptureError(service.locStr(R.string.recordings_detail_missed_window), RecordingDetailCodes.MISSED_WINDOW)
    }
    wake.acquire(RecordingService.computeWakeLockTimeoutMs(remaining))
    service.getSystemService(NotificationManager::class.java).notify(RecordingService.NOTIFICATION, service.buildRecordingNotification())
    task.deadline = service.scope.launch { delay(remaining); task.stopNetwork() }
    withContext(Dispatchers.IO) {
        CustomSeedApplier.recoverPendingIfNeeded(service.applicationContext)
    }
    val sources = db.playlistSourceDao().getEnabled()
    if (sources.none { it.id == item.sourceId }) {
        disabled = true
        detailCode = RecordingDetailCodes.SOURCE_DISABLED
        throw CaptureError(service.locStr(R.string.recordings_detail_source_disabled_removed), RecordingDetailCodes.SOURCE_DISABLED)
    }
    val channel = withContext(Dispatchers.IO) {
        val channels = db.channelDao()
        var policy: ExternalProfilePolicy? = null
        resolveRecordingChannel(
            booking = item,
            sources = sources,
            direct = channels.getById(item.channelId),
            replacements = { offset ->
                if (item.feedKey.isBlank()) channels.getBySource(item.sourceId)
                else channels.getRecordingFeedCandidates(item.feedKey, item.sourceId, RECORDING_FEED_PAGE_SIZE, offset)
            },
            allowed = { candidate ->
                val current = policy ?: service.externalPolicy().also { policy = it }
                current.allowsChannel(candidate)
            },
        )
    } ?: run {
        detailCode = RecordingDetailCodes.STREAM_ERROR
        throw CaptureError(service.locStr(R.string.recordings_detail_channel_removed), RecordingDetailCodes.STREAM_ERROR)
    }
    val store = withContext(Dispatchers.IO) {
        val cs = CredentialStore.getInstance(service)
        runCatching {
            RecordingService.syncSecretRedactionRegistry(cs)
        }
        cs
    }
    val provider = withContext(Dispatchers.IO) { RecordingProvider(channel, sources, store::getSecrets) }
    val quota = provider.quota
    activeQuotaRef.set(quota)
    reclaimUnattendedCast(quota, sources, provider)
    claimed = StreamCapacity.device.record(task, quota)
    // Exact alarms may deliver the next programme slightly before the boundary while
    // the previous writer is still closing its response. Never open a second connection
    // until the previous writer has actually returned its lease.
    val closeDeadline = SystemClock.elapsedRealtime() + 8000L
    while (!claimed && !task.stopped && System.currentTimeMillis() < item.endMs &&
        SystemClock.elapsedRealtime() < closeDeadline &&
        service.tasks.values.any { it !== task && it.endMs <= System.currentTimeMillis() + 5_000L }) {
        delay(100)
        claimed = StreamCapacity.device.record(task, quota)
    }
    if (!claimed && !task.stopped) {
        detailCode = RecordingDetailCodes.STREAM_ERROR
        throw CaptureError(service.locStr(R.string.recordings_detail_another_recording_conn), RecordingDetailCodes.STREAM_ERROR)
    }
    if (!claimed) return null
    if (!ViewerTransport.awaitHandoff(quota.account)) {
        detailCode = RecordingDetailCodes.STREAM_ERROR
        throw CaptureError(service.locStr(R.string.err_prev_stream_closing), RecordingDetailCodes.STREAM_ERROR)
    }
    if (task.stopped || System.currentTimeMillis() >= item.endMs) return null
    return RecordingAdmission(item, store, sources, provider)
}

/** A cast that outlived the process still uses a provider connection that no lease accounts for. */
internal suspend fun RecordingRun.reclaimUnattendedCast(
    quota: ProviderQuota,
    sources: List<PlaylistSourceEntity>,
    provider: RecordingProvider,
) {
    val prefs = withContext(Dispatchers.IO) {
        SharedPrefsCastPrefs(service.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE))
    }
    CastLease.device.reclaim(
        prefs = prefs,
        recording = quota,
        quotaFor = { sourceId -> ProviderQuota.forSource(sourceId, sources, provider.groups) },
        ioDispatcher = Dispatchers.IO,
        watchDispatcher = Dispatchers.Main.immediate,
        connect = { sessionId, ref -> connectPersistedCastSession(service, sessionId, ref) },
    )
}

internal suspend fun RecordingRun.planRequests(admission: RecordingAdmission): RecordingRequestPlan {
    val provider = admission.provider
    val uaPref = withContext(Dispatchers.IO) {
        service.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE).getString("default_user_agent", null)
            ?: StreamUrlResolver.DEFAULT_USER_AGENT
    }
    val req = coroutineScope {
        val link = async(Dispatchers.IO) {
            SyncRequests.run {
                provider.playbackRequest(uaPref).materialize()
            }
        }
        task.linkJob = link
        if (task.stopped || task.networkStopped) link.cancel()
        try { link.await() } finally { task.linkJob = null }
    }
    return RecordingRequestPlan(req, planFailovers(admission, uaPref, req.url))
}

internal suspend fun RecordingRun.planFailovers(
    admission: RecordingAdmission,
    uaPref: String,
    primaryUrl: String,
): () -> ResolvedPlaybackRequest? {
    val sources = admission.sources
    val provider = admission.provider
    val channel = provider.channel
    val quota = provider.quota
    // Build ordered finite failover cursor: primary Xtream mirrors first, then explicit/canonical peers + all their mirrors.
    val failoverQueue = ArrayDeque<LiveCapture.Companion.DvrFailoverTarget>()
    val seenFailoverUrls = HashSet<String>().apply { add(primaryUrl) }
    withContext(Dispatchers.IO) {
        val policy = service.externalPolicy()
        val enabledById = sources.associateBy { it.id }
        val seenBackupIds = HashSet<String>().apply { add(channel.channelId) }
        val peers = ArrayList<Pair<ChannelEntity, PlaylistSourceEntity>>()
        val explicitId = db.channelPrefDao().getById(channel.channelId)?.backupChannelId?.trim()
        if (!explicitId.isNullOrEmpty() && seenBackupIds.add(explicitId)) {
            val explicitCh = db.channelDao().getById(explicitId)
            val explicitSrc = explicitCh?.let { enabledById[it.sourceId] }
            if (explicitCh != null && explicitSrc != null &&
                policy.allowsChannel(explicitCh)
            ) {
                peers.add(explicitCh to explicitSrc)
            }
        }
        if (channel.canonicalKey.isNotBlank()) {
            val canonicalPeers = db.channelDao().recordingBackupCandidates(
                feed = channel.canonicalKey,
                excludeSourceId = channel.sourceId,
                limit = 16,
                targetTitle = channel.title,
            ).filter { it.channelId !in seenBackupIds && policy.allowsChannel(it) }
                .take(2)
            for (peer in canonicalPeers) {
                val peerSrc = enabledById[peer.sourceId] ?: continue
                if (seenBackupIds.add(peer.channelId)) {
                    peers.add(peer to peerSrc)
                }
            }
        }
        failoverQueue.addAll(
            LiveCapture.buildOrderedDvrFailoverTargets(
                primaryChannel = channel,
                primarySource = provider.source,
                primarySecrets = provider.secrets,
                peers = peers,
                secretsForSource = provider::secretsFor,
                primaryDnsIndex = 0,
            ),
        )
    }
    val backupRequestProvider: () -> ResolvedPlaybackRequest? = {
        var resolvedBackup: ResolvedPlaybackRequest? = null
        fun isFailoverActive(): Boolean = !task.stopped && !task.networkStopped && service.scope.isActive
        fun rollbackQuota(targetQuota: ProviderQuota): Boolean = RecordingService.rollbackRecordingQuotaBounded(
            timeoutMs = RecordingService.FAILOVER_MAIN_TRANSFER_TIMEOUT_MS,
            transferOnMain = { StreamCapacity.device.transferRecording(task, targetQuota) },
        )
        while (resolvedBackup == null && isFailoverActive()) {
            val nextTarget = synchronized(failoverQueue) {
                if (failoverQueue.isEmpty()) null else failoverQueue.removeFirst()
            } ?: break
            val bCh = nextTarget.channel
            val bSrc = nextTarget.source ?: continue
            if (!nextTarget.isSamePrimarySource) {
                val allowed = RecordingService.runBoundedFailoverStep(
                    parentScope = service.scope,
                    dispatcher = Dispatchers.IO,
                    timeoutMs = RecordingService.FAILOVER_POLICY_TIMEOUT_MS,
                    isCancelled = { !isFailoverActive() },
                    onJobCreated = { task.backupJob = it },
                    onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                ) {
                    service.externalPolicy().allowsChannel(bCh)
                } ?: false
                if (!allowed) continue
            }
            val currentQuota = activeQuotaRef.get() ?: quota
            var quotaTransferred = false
            try {
                if (!nextTarget.isSamePrimarySource) {
                    val bQuota = ProviderQuota.forSource(bSrc.id, sources, provider.groups)
                    if (bQuota.account != currentQuota.account) {
                        RecordingService.runBoundedFailoverStep(
                            parentScope = service.scope,
                            dispatcher = Dispatchers.IO,
                            timeoutMs = RecordingService.FAILOVER_CAST_RECLAIM_TIMEOUT_MS,
                            isCancelled = { !isFailoverActive() },
                            onJobCreated = { task.backupJob = it },
                            onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                        ) {
                            reclaimUnattendedCast(bQuota, sources, provider)
                        }
                        val transferred = RecordingService.runBoundedFailoverStep(
                            parentScope = service.scope,
                            dispatcher = Dispatchers.Main.immediate,
                            timeoutMs = RecordingService.FAILOVER_MAIN_TRANSFER_TIMEOUT_MS,
                            isCancelled = { !isFailoverActive() },
                            onJobCreated = { task.backupJob = it },
                            onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                        ) {
                            StreamCapacity.device.transferRecording(task, bQuota)
                        } ?: false
                        if (!transferred) continue
                        quotaTransferred = true
                        activeQuotaRef.set(bQuota)
                        if (!isFailoverActive()) {
                            if (rollbackQuota(currentQuota)) {
                                activeQuotaRef.set(currentQuota)
                            }
                            quotaTransferred = false
                            break
                        }
                        val handedOff = RecordingService.runBoundedFailoverStep(
                            parentScope = service.scope,
                            dispatcher = Dispatchers.IO,
                            timeoutMs = RecordingService.FAILOVER_HANDOFF_TIMEOUT_MS,
                            isCancelled = { !isFailoverActive() },
                            onJobCreated = { task.backupJob = it },
                            onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                        ) {
                            ViewerTransport.awaitHandoff(bQuota.account)
                        } ?: false
                        if (!handedOff) {
                            if (rollbackQuota(currentQuota)) {
                                activeQuotaRef.set(currentQuota)
                            }
                            quotaTransferred = false
                            continue
                        }
                        ViewerTransport.captureClosed(currentQuota.account)
                    }
                }
                if (!isFailoverActive()) {
                    if (quotaTransferred) {
                        if (rollbackQuota(currentQuota)) {
                            activeQuotaRef.set(currentQuota)
                        }
                        quotaTransferred = false
                    }
                    break
                }
                val candidate = RecordingService.runBoundedFailoverStep(
                    parentScope = service.scope,
                    dispatcher = Dispatchers.IO,
                    timeoutMs = RecordingService.FAILOVER_RESOLVE_TIMEOUT_MS,
                    isCancelled = { !isFailoverActive() },
                    onJobCreated = { task.backupJob = it },
                    onJobCleared = { if (task.backupJob === it) task.backupJob = null },
                ) {
                    SyncRequests.run {
                        StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                            bCh,
                            bSrc,
                            provider.secretsFor(bSrc.id),
                            uaPref,
                            nextTarget.dnsIndex,
                        ).materialize()
                    }
                }
                val isUniqueCandidate = candidate != null && synchronized(seenFailoverUrls) {
                    seenFailoverUrls.add(candidate.url)
                }
                if (isUniqueCandidate && isFailoverActive()) {
                    resolvedBackup = candidate
                    quotaTransferred = false
                } else if (quotaTransferred) {
                    if (rollbackQuota(currentQuota)) {
                        activeQuotaRef.set(currentQuota)
                    }
                    quotaTransferred = false
                }
            } catch (e: CancellationException) {
                if (quotaTransferred) {
                    try {
                        if (rollbackQuota(currentQuota)) {
                            activeQuotaRef.set(currentQuota)
                        }
                    } catch (_: Throwable) {
                        // Best-effort rollback before propagating cancellation.
                    }
                }
                throw e
            }
        }
        resolvedBackup
    }
    return backupRequestProvider
}

internal fun RecordingRun.createExternalOutputFactory(
    item: Recording,
    smbConfig: SmbDvrConfig,
    smbHostAllowed: Boolean,
    configuredSafTree: Uri?,
    hasPriorInternalMedia: Boolean,
): (() -> OutputStream?)? {
    val canTrySmb = !hasPriorInternalMedia &&
        smbHostAllowed &&
        activeSmbPath.get().isNullOrBlank() &&
        activeSafUri.get().isNullOrBlank()
    val canTrySaf = !hasPriorInternalMedia &&
        configuredSafTree != null &&
        activeSafUri.get().isNullOrBlank() &&
        activeSmbPath.get().isNullOrBlank()
    // Storage target cascade: SMB/NAS (LAN-valid & reachable) -> SAF External Folder -> Internal noBackupFilesDir
    return if (canTrySmb || canTrySaf) {
        {
            if (task.stopped || task.networkStopped) {
                null
            } else {
                var opened: OutputStream? = null
                val fileName = RecordingStorage.buildSafFileName(item)
                if (canTrySmb) {
                    val smbHandle = runCatching {
                        SmbRecordingStorage.openRecordingOutputStream(smbConfig, fileName)
                    }.getOrNull()
                    if (smbHandle != null) {
                        val smbPersisted = try {
                            RecordingService.persistExternalDestinationSync {
                                dao.updateSmbRelativePath(id, smbHandle.relativePath, smbTargetIdSnapshot)
                            }
                        } catch (e: CancellationException) {
                            runCatching { smbHandle.close() }
                            runCatching { SmbRecordingStorage.deleteRecording(smbConfig, smbHandle.relativePath) }
                            throw e
                        }
                        if (smbPersisted) {
                            activeSmbPath.set(smbHandle.relativePath)
                            activeSmbTargetId.set(smbTargetIdSnapshot)
                            // Publish active recording to shared NAS manifest asynchronously off the capture open path
                            val activeEntry = item.copy(
                                status = Recording.ACTIVE,
                                smbRelativePath = smbHandle.relativePath,
                                smbTargetId = smbTargetIdSnapshot,
                            )
                            activeIndexPublishJob.set(
                                service.scope.launch(Dispatchers.IO) {
                                    runCatching { SmbSharedDvrIndex.publishRecording(smbConfig, activeEntry) }
                                },
                            )
                            opened = smbHandle.outputStream
                        } else {
                            // Fail closed: never stream media to NAS if Room cannot persist its destination path.
                            runCatching { smbHandle.close() }
                            runCatching { SmbRecordingStorage.deleteRecording(smbConfig, smbHandle.relativePath) }
                            storageFallback = true
                            fallbackMessage = service.locStr(R.string.recordings_capture_external_fallback)
                        }
                    }
                }
                if (opened == null && configuredSafTree != null && !task.stopped && !task.networkStopped) {
                    val docUri = RecordingStorage.createSafTsDocument(
                        service,
                        configuredSafTree,
                        fileName,
                    )
                    if (docUri != null) {
                        val safStream = RecordingStorage.openSafOutputStream(service, docUri, "w")
                        if (safStream == null) {
                            RecordingStorage.deleteSafDocument(service, docUri.toString())
                        } else {
                            val safPersisted = try {
                                RecordingService.persistExternalDestinationSync {
                                    dao.updateSafDocumentUri(id, docUri.toString())
                                }
                            } catch (e: CancellationException) {
                                runCatching { safStream.close() }
                                runCatching { RecordingStorage.deleteSafDocument(service, docUri.toString()) }
                                throw e
                            }
                            if (safPersisted) {
                                if (canTrySmb) {
                                    storageFallback = true
                                    fallbackMessage = service.locStr(R.string.recordings_capture_external_fallback)
                                }
                                activeSafUri.set(docUri.toString())
                                opened = safStream
                            } else {
                                // Fail closed: clean up SAF document and trigger local fallback.
                                runCatching { safStream.close() }
                                runCatching { RecordingStorage.deleteSafDocument(service, docUri.toString()) }
                                storageFallback = true
                                fallbackMessage = service.locStr(R.string.recordings_capture_external_fallback)
                            }
                        }
                    }
                }
                opened
            }
        }
    } else null
}
