package com.dialbird.app.recording

import android.app.NotificationManager
import android.os.PowerManager
import androidx.core.net.toUri
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.player.ViewerTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// A provider may persist bytes before flush, or even before throwing on a partial write.
// A missing progress callback is never proof that it is safe to delete the first part.
internal class ExternalWriteTracker {
    @Volatile var attempted = false
        private set
    @Volatile var accepted = 0L
        private set

    fun wrap(sink: OutputStream): OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            attempted = true
            sink.write(b)
            accepted++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > 0) attempted = true
            sink.write(b, off, len)
            accepted += len
        }

        override fun flush() = sink.flush()
        override fun close() = sink.close()
    }
}

/** Each capture owns its resources until terminal persistence and wake-lock release. */
internal class RecordingRun(
    internal val service: RecordingService,
    internal val id: String,
    internal val task: RecordingService.Task,
) {
    internal val db = DialbirdDatabase.getInstance(service)
    internal val dao = db.recordingDao()
    internal var record: Recording? = null
    internal var claimed = false
    internal var disabled = false
    internal var detail = ""
    internal var detailCode: String? = null
    internal var incomplete = false
    internal var storageFallback = false
    internal var fallbackMessage = ""
    internal val activeSafUri = AtomicReference<String?>(null)
    internal val activeSmbPath = AtomicReference<String?>(null)
    internal val activeSmbTargetId = AtomicReference<String?>(null)
    private val clearedSmbPathOnFallback = AtomicReference<String?>(null)
    private val clearedSafUriOnFallback = AtomicReference<String?>(null)
    internal val activeIndexPublishJob = AtomicReference<Job?>(null)
    private val fallbackCleanupJob = AtomicReference<Job?>(null)
    private val fellBackToInternal = AtomicBoolean(false)
    private val externalWrites = ExternalWriteTracker()
    private val externalBytesAtFallback = AtomicLong(0L)
    internal val latestAdMarkersJson = AtomicReference<String?>(null)
    private val failoverCountRef = AtomicInteger(0)
    internal val activeQuotaRef = AtomicReference<ProviderQuota?>(null)
    private var smbConfigSnapshot = SmbDvrConfig()
    internal var smbTargetIdSnapshot: String? = null
    internal val wake = RecordingWakeLock(
        wifi = TransferWifiLock.forContext("Dialbird:Recording") { service },
    ) {
        service.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:Recording")
            ?.let { lock ->
                lock.setReferenceCounted(false)
                object : RecordingWakeLock.Handle {
                    override val isHeld: Boolean get() = lock.isHeld
                    override fun acquire(timeoutMs: Long) = lock.acquire(timeoutMs)
                    override fun release() = lock.release()
                }
            }
    }
    internal var startedLate = false
    internal var resumedAfterRestart = false
    internal var preservePriorAdMarkers = false

    suspend fun execute(hasBridge: Boolean, adjacentStart: Long?) {
        try {
            val admission = admit(hasBridge, adjacentStart) ?: return
            val plan = planRequests(admission)
            capture(admission.item, admission.store, plan)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!task.stopped && (record?.endMs ?: 0L) > System.currentTimeMillis()) {
                val (msg, code) = classifyRecordingFailure(service, e)
                detail = msg
                detailCode = detailCode ?: code
                incomplete = true
            }
        } finally {
            finishRecording()
        }
    }

    private suspend fun capture(item: Recording, store: CredentialStore, plan: RecordingRequestPlan) {
        val currentPartIndex = if (resumedAfterRestart) {
            val priorExternal = if (!activeSmbPath.get().isNullOrBlank() || !activeSafUri.get().isNullOrBlank()) 1 else 0
            val priorLocal = withContext(Dispatchers.IO) {
                item.mediaParts(service).size
            }
            priorExternal + priorLocal
        } else {
            0
        }
        val directory = withContext(Dispatchers.IO) { item.newCaptureDirectory(service) }
        val (smbConfig, smbHostAllowed) = withContext(Dispatchers.IO) {
            val cfg = store.getSmbDvrConfig()
            cfg to (cfg.isConfigured && SmbRecordingStorage.isAllowedLanSmbHost(cfg.host))
        }
        smbConfigSnapshot = smbConfig
        smbTargetIdSnapshot = SmbRecordingStorage.computeTargetId(smbConfig)
        val configuredSafTree = RecordingStorage.readSafTreeUri(service)
        // M04: when resuming a capture that already wrote local internal parts, stay local so
        // chronological part order is never reversed by prepending a later external NAS/SAF part.
        val hasPriorInternalMedia = resumedAfterRestart && withContext(Dispatchers.IO) {
            item.mediaParts(service).isNotEmpty()
        }
        val externalOutputFactory = createExternalOutputFactory(
            item = item,
            smbConfig = smbConfig,
            smbHostAllowed = smbHostAllowed,
            configuredSafTree = configuredSafTree,
            hasPriorInternalMedia = hasPriorInternalMedia,
        )

        // If Run 1 captured to SMB and process restart forced Run 2 onto local storage, withdraw any
        // stale ACTIVE shared NAS manifest entry immediately so peer TVs don't stay stuck chasing Run 1.
        val priorSmbPath = activeSmbPath.get()
        if (resumedAfterRestart && !priorSmbPath.isNullOrBlank() && externalOutputFactory == null &&
            smbHostAllowed && smbTargetIdSnapshot != null && activeSmbTargetId.get() == smbTargetIdSnapshot
        ) {
            val priorSubdir = SmbRecordingStorage.sanitizeRelativeFilePath(priorSmbPath)?.substringBeforeLast('\\', "")
            service.scope.launch(Dispatchers.IO) {
                runCatching { SmbSharedDvrIndex.removeRecording(smbConfig, id, subdirOverride = priorSubdir) }
            }
        }

        // M152: Decouple Room metadata updates (ad markers & backup failovers) from the live
        // capture thread via a CONFLATED channel so EPG/catalog FTS commits never stall capture.
        val metadataUpdates = Channel<Unit>(Channel.CONFLATED)
        val metadataWriterJob = service.scope.launch(Dispatchers.IO) {
            for (signal in metadataUpdates) {
                runSuspendCatching {
                    val markersToKeep = latestAdMarkersJson.get() ?: item.adMarkersJson
                    dao.updateCaptureMetadata(id, markersToKeep, failoverCountRef.get())
                }
            }
        }

        val capture = LiveCapture(
            dir = directory,
            request = plan.primary,
            endMs = item.endMs,
            outputStreamFactory = externalOutputFactory?.let { open -> { open()?.let(externalWrites::wrap) } },
            onStorageFallback = { reason ->
                storageFallback = true
                fallbackMessage = reason
                if (fellBackToInternal.compareAndSet(false, true)) {
                    val extBytes = maxOf(RecordingService.activeBytes[id] ?: 0L, externalWrites.accepted)
                    externalBytesAtFallback.set(extBytes)
                    if (!resumedAfterRestart && !externalWrites.attempted && extBytes < RecordingStorage.MIN_VALID_TS_BYTES) {
                        val staleSmb = activeSmbPath.getAndSet(null)
                        activeSmbTargetId.set(null)
                        val staleSaf = activeSafUri.getAndSet(null)
                        if (!staleSmb.isNullOrBlank()) clearedSmbPathOnFallback.set(staleSmb)
                        if (!staleSaf.isNullOrBlank()) clearedSafUriOnFallback.set(staleSaf)
                        if (!staleSmb.isNullOrBlank() || !staleSaf.isNullOrBlank()) {
                            fallbackCleanupJob.set(
                                service.scope.launch(Dispatchers.IO) {
                                    if (!staleSmb.isNullOrBlank()) {
                                        activeIndexPublishJob.getAndSet(null)?.let { job ->
                                            job.cancel()
                                            withTimeoutOrNull(5_000L) { runSuspendCatching { job.join() } }
                                        }
                                        runSuspendCatching { dao.updateSmbRelativePath(id, null, null) }
                                        runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, staleSmb) }
                                        val staleSub = SmbRecordingStorage.sanitizeRelativeFilePath(staleSmb)?.substringBeforeLast('\\', "")
                                        runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = staleSub) }
                                    }
                                    if (!staleSaf.isNullOrBlank()) {
                                        runSuspendCatching { dao.updateSafDocumentUri(id, null) }
                                        runCatching { RecordingStorage.deleteSafDocument(service, staleSaf) }
                                    }
                                },
                            )
                        }
                    }
                }
            },
            onBytesWritten = { bytes ->
                val previousBytes = RecordingService.activeBytes.put(id, bytes)
                if (bytes > 0L && (previousBytes ?: 0L) == 0L) {
                    RecordingScheduler.traceStart(service, id, "first-write")
                }
            },
            context = service,
            backupRequestProvider = plan.backup,
            onBackupFailover = { count ->
                failoverCountRef.set(count)
                metadataUpdates.trySend(Unit)
            },
            onAdMarkersUpdated = { markers ->
                val priorMarkers = if (preservePriorAdMarkers) {
                    CommercialSkipMarkers.decode(item.adMarkersJson)
                } else {
                    emptyList()
                }
                // M05: anchor markers from this capture session to its partIndex & relative media timeline
                // rather than shifting by wall-clock elapsed downtime.
                val anchoredNew = markers.map { m -> m.copy(partIndex = currentPartIndex) }
                val merged = if (priorMarkers.isEmpty()) {
                    anchoredNew
                } else {
                    val combined = ArrayList<AdBreakMarker>(priorMarkers.size + anchoredNew.size)
                    combined.addAll(priorMarkers.filter { it.partIndex != currentPartIndex })
                    combined.addAll(anchoredNew)
                    combined
                }
                val encoded = CommercialSkipMarkers.encode(merged)
                latestAdMarkersJson.set(encoded)
                metadataUpdates.trySend(Unit)
            },
            onDiskSpaceWarning = {
                service.postLowStorageWarningNotification(item)
            },
        )
        task.capture = capture
        try {
            if (!task.stopped && System.currentTimeMillis() < item.endMs) {
                if (startedLate && detail.isEmpty()) {
                    detail = service.locStr(R.string.recordings_detail_started_late)
                    incomplete = true
                }
                val captureDetail = withContext(Dispatchers.IO) { capture.run() }
                if (captureDetail.isNotBlank()) {
                    detail = captureDetail
                    incomplete = true
                }
            }
        } finally {
            metadataUpdates.close()
            withContext(NonCancellable) {
                withTimeoutOrNull(2_000L) { runSuspendCatching { metadataWriterJob.join() } }
                runSuspendCatching {
                    val finalMarkers = latestAdMarkersJson.get() ?: item.adMarkersJson
                    dao.updateCaptureMetadata(id, finalMarkers, failoverCountRef.get())
                }
            }
        }
    }

    private suspend fun finishRecording() {
        // The WakeLock outlives all SMB joins, HLS finalization, Room DB persistence,
        // NAS manifest publish, and teardown bookkeeping.
        wake.releaseAfter {
            if (claimed) {
                if (task.capture != null) ViewerTransport.captureClosed(activeQuotaRef.get()?.account)
                StreamCapacity.device.release(task)
            }
            task.deadline?.cancel()
            withContext(NonCancellable) {
                val smbBudget = RecordingService.Companion.TimeoutBudget(
                    isTimeoutShutdown = { service.isTimeoutShutdown.get() },
                    totalBudgetMs = RecordingService.ON_TIMEOUT_SMB_TOTAL_BUDGET_MS,
                )
                try {
                    if (claimed && task.capture != null && !task.stopped) {
                        runSuspendCatching { service.startAdjacent(dao, task.endMs) }
                    }
                    activeIndexPublishJob.getAndSet(null)?.let { job ->
                        job.cancel()
                        val joinTimeout = if (service.isTimeoutShutdown.get()) {
                            minOf(
                                smbBudget.remainingMs(RecordingService.NORMAL_SMB_JOB_JOIN_TIMEOUT_MS),
                                RecordingService.ON_TIMEOUT_SMB_JOB_JOIN_CAP_MS,
                            )
                        } else {
                            RecordingService.NORMAL_SMB_JOB_JOIN_TIMEOUT_MS
                        }
                        if (joinTimeout > 0L) {
                            withTimeoutOrNull(joinTimeout) { runSuspendCatching { job.join() } }
                        }
                    }
                    fallbackCleanupJob.getAndSet(null)?.let { job ->
                        val joinTimeout = if (service.isTimeoutShutdown.get()) {
                            minOf(
                                smbBudget.remainingMs(RecordingService.NORMAL_SMB_JOB_JOIN_TIMEOUT_MS),
                                RecordingService.ON_TIMEOUT_SMB_JOB_JOIN_CAP_MS,
                            )
                        } else {
                            RecordingService.NORMAL_SMB_JOB_JOIN_TIMEOUT_MS
                        }
                        if (joinTimeout > 0L) {
                            withTimeoutOrNull(joinTimeout) { runSuspendCatching { job.join() } }
                        }
                    }
                    record?.let { item ->
                        val didFallback = fellBackToInternal.get()
                        val extBytesBeforeFallback = externalBytesAtFallback.get()
                        var finalSafUri = activeSafUri.get()
                        var finalSmbPath = activeSmbPath.get()
                        var finalSmbTargetId = activeSmbTargetId.get()
                        val preserveExternal = didFallback && (resumedAfterRestart || externalWrites.attempted)
                if (didFallback && !preserveExternal && extBytesBeforeFallback < RecordingStorage.MIN_VALID_TS_BYTES) {
                            val smbToPurge = finalSmbPath ?: clearedSmbPathOnFallback.getAndSet(null)
                            val safToPurge = finalSafUri ?: clearedSafUriOnFallback.getAndSet(null)
                            if (!smbToPurge.isNullOrBlank() || !safToPurge.isNullOrBlank()) {
                                if (!smbToPurge.isNullOrBlank()) {
                                    val purgeSub = SmbRecordingStorage.sanitizeRelativeFilePath(smbToPurge)?.substringBeforeLast('\\', "")
                                    if (service.isTimeoutShutdown.get()) {
                                        val purgeBudget = minOf(smbBudget.remainingMs(0L), RecordingService.ON_TIMEOUT_SMB_PURGE_CAP_MS)
                                        if (purgeBudget > 0L) {
                                            RecordingService.runBoundedBlocking(purgeBudget) {
                                                runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, smbToPurge) }
                                                runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = purgeSub) }
                                            }
                                        }
                                    } else {
                                        withContext(Dispatchers.IO) {
                                            runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, smbToPurge) }
                                            runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = purgeSub) }
                                        }
                                    }
                                }
                                if (!safToPurge.isNullOrBlank()) {
                                    withContext(Dispatchers.IO) {
                                        runCatching { RecordingStorage.deleteSafDocument(service, safToPurge) }
                                    }
                                }
                            }
                            finalSmbPath = null
                            finalSmbTargetId = null
                            finalSafUri = null
                        }
                        val resolvedSmbTargetId = if (!finalSmbPath.isNullOrBlank()) {
                            finalSmbTargetId ?: smbTargetIdSnapshot
                        } else {
                            null
                        }
                        val effectiveItem = item.copy(
                            safDocumentUri = finalSafUri,
                            smbRelativePath = finalSmbPath,
                            smbTargetId = resolvedSmbTargetId,
                        )
                        val writtenBytes = RecordingService.activeBytes[id] ?: 0L
                        var smbUnreachableAtFinalize = false
                        // Authoritative local HLS finalization always runs before Room persistence.
                        val hasInternalMedia = withContext(Dispatchers.IO) {
                            effectiveItem.finalizeOpenHlsPlaylists(service)
                            effectiveItem.mediaParts(service).any { it.isFile && it.length() > 0L }
                        }
                        var persistSmbPath = finalSmbPath
                        var persistSmbTargetId = resolvedSmbTargetId
                        var persistSafUri = finalSafUri
                        val outcome = run {
                            val smbCheck: SmbSizeResult? = if (!finalSmbPath.isNullOrBlank() && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                                if (service.isTimeoutShutdown.get()) {
                                    val statBudget = minOf(smbBudget.remainingMs(0L), RecordingService.ON_TIMEOUT_SMB_STAT_CAP_MS)
                                    when (val bounded = RecordingService.runBoundedBlocking(statBudget) {
                                        runCatching {
                                            SmbRecordingStorage.recordingSizeResult(smbConfigSnapshot, finalSmbPath)
                                        }.getOrElse { SmbSizeResult.Unreachable }
                                    }) {
                                        is RecordingService.Companion.BoundedOutcome.Completed -> bounded.value
                                        RecordingService.Companion.BoundedOutcome.TimedOut -> SmbSizeResult.Unreachable
                                    }
                                } else {
                                    withContext(Dispatchers.IO) {
                                        runCatching {
                                            SmbRecordingStorage.recordingSizeResult(smbConfigSnapshot, finalSmbPath)
                                        }.getOrElse { SmbSizeResult.Unreachable }
                                    }
                                }
                            } else {
                                null
                            }
                            smbUnreachableAtFinalize = smbCheck is SmbSizeResult.Unreachable
                            val safProbeAtFinalize: RecordingStorage.SafSizeProbe? = if (!finalSafUri.isNullOrBlank()) {
                                withContext(Dispatchers.IO) {
                                    val parsedUri = runCatching { finalSafUri.toUri() }.getOrNull()
                                    if (parsedUri != null) {
                                        RecordingStorage.probeSafDocumentSize(service, parsedUri, if (didFallback) extBytesBeforeFallback else writtenBytes)
                                    } else {
                                        RecordingStorage.SafSizeProbe.Indeterminate
                                    }
                                }
                            } else {
                                null
                            }
                            val safIndeterminateWithWrittenBytes =
                                safProbeAtFinalize is RecordingStorage.SafSizeProbe.Indeterminate &&
                                    (if (didFallback) extBytesBeforeFallback else writtenBytes) >= RecordingStorage.MIN_VALID_TS_BYTES
                            val hasMedia = withContext(Dispatchers.IO) {
                                when (smbCheck) {
                                    is SmbSizeResult.Found -> smbCheck.bytes >= RecordingStorage.MIN_VALID_TS_BYTES ||
                                        safIndeterminateWithWrittenBytes ||
                                        effectiveItem.copy(smbRelativePath = null, smbTargetId = null).hasSavedMedia(service)
                                    is SmbSizeResult.Unreachable -> {
                                        val validExternalEstimate = if (didFallback) extBytesBeforeFallback else writtenBytes
                                        (item.status == Recording.ACTIVE && item.smbRelativePath == finalSmbPath &&
                                            !finalSmbPath.isNullOrBlank()) ||
                                            validExternalEstimate >= RecordingStorage.MIN_VALID_TS_BYTES ||
                                            safIndeterminateWithWrittenBytes ||
                                            effectiveItem.copy(smbRelativePath = null, smbTargetId = null).hasSavedMedia(service)
                                    }
                                    is SmbSizeResult.NotFound -> {
                                        persistSmbPath = null
                                        persistSmbTargetId = null
                                        safIndeterminateWithWrittenBytes ||
                                            effectiveItem.copy(smbRelativePath = null, smbTargetId = null)
                                                .hasSavedMedia(service, allowSmbProbe = false)
                                    }
                                    null -> safIndeterminateWithWrittenBytes ||
                                        effectiveItem.hasSavedMedia(
                                            service,
                                            allowSmbProbe = !service.isTimeoutShutdown.get(),
                                        )
                                }
                            }
                            val decision = recordingOutcome(
                                playable = hasMedia,
                                disabled = disabled,
                                incomplete = incomplete || smbUnreachableAtFinalize,
                                detailCode = detailCode,
                                interrupted = task.interruption.isNotEmpty(),
                                stopped = task.stopped,
                                storageFallback = storageFallback,
                                failovers = failoverCountRef.get(),
                                safConfirmedEmpty = safProbeAtFinalize is RecordingStorage.SafSizeProbe.Empty,
                                smbReachable = !smbUnreachableAtFinalize,
                            )
                            if (decision.deleteLocal) {
                                withContext(Dispatchers.IO) {
                                    item.directory(service).deleteRecursively()
                                    // H01: never delete a SAF document whose final size probe was indeterminate.
                                    if (!finalSafUri.isNullOrBlank() && decision.deleteSaf && !preserveExternal) {
                                        val safDel = RecordingStorage.deleteSafDocumentResult(service, finalSafUri)
                                        if (safDel is SafDeleteResult.Deleted || safDel is SafDeleteResult.NotFound) {
                                            persistSafUri = null
                                        }
                                    }
                                }
                                // Never wipe smbRelativePath or delete NAS file if the NAS is merely unreachable right now.
                                if (!finalSmbPath.isNullOrBlank() && decision.deleteSmb && !preserveExternal && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                                    if (service.isTimeoutShutdown.get()) {
                                        val delBudget = minOf(smbBudget.remainingMs(0L), RecordingService.ON_TIMEOUT_SMB_PURGE_CAP_MS)
                                        if (delBudget > 0L) {
                                            RecordingService.runBoundedBlocking(delBudget) {
                                                runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, finalSmbPath) }
                                            }
                                        }
                                    } else {
                                        withContext(Dispatchers.IO) {
                                            runCatching { SmbRecordingStorage.deleteRecording(smbConfigSnapshot, finalSmbPath) }
                                        }
                                    }
                                    persistSmbPath = null
                                    persistSmbTargetId = null
                                }
                            }
                            decision
                        }
                        val playable = outcome.playable
                        if (task.interruption.isNotEmpty()) {
                            detail = task.interruption
                            detailCode = RecordingDetailCodes.INTERRUPTED
                            incomplete = true
                        }
                        if (!playable && task.stopped) {
                            detail = service.locStr(R.string.recordings_detail_stopped_by_user)
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER
                        } else if (!playable && detail.isEmpty()) {
                            detail = service.locStr(R.string.recordings_detail_no_complete_media)
                            detailCode = detailCode ?: RecordingDetailCodes.STREAM_ERROR
                        }
                        val status = outcome.status
                        val finalFailovers = failoverCountRef.get()
                        val finalAdMarkers = latestAdMarkersJson.get() ?: item.adMarkersJson
                        val finalDetail = when {
                            detail.isNotBlank() -> detail
                            storageFallback && fallbackMessage.isNotBlank() -> fallbackMessage
                            finalFailovers > 0 -> service.locStr(R.string.recordings_detail_failover_recovered, finalFailovers)
                            else -> ""
                        }
                        val finalCode = outcome.detailCode
                        // Atomically persist final SMB/SAF paths, capture metadata, and status in one write transaction
                        // so Room NEVER commits COMPLETE/PARTIAL with null SMB/SAF paths.
                        // H03: require confirmed DB commit before publishing any terminal NAS manifest entry.
                        val finalStateCommitted = RecordingService.persistFinalRecordingState(
                            runInTransaction = { txBlock -> db.runInWriteTransaction(txBlock) },
                            persistSmbPath = { dao.updateSmbRelativePath(id, persistSmbPath, persistSmbTargetId) },
                            persistSafUri = { dao.updateSafDocumentUri(id, persistSafUri) },
                            persistCaptureMetadata = { dao.updateCaptureMetadata(id, finalAdMarkers, finalFailovers) },
                            transitionStatus = { dao.transitionWithCode(id, Recording.ACTIVE, status, finalDetail, finalCode) },
                            requireExternalPathPersisted = playable && (!persistSmbPath.isNullOrBlank() || !persistSafUri.isNullOrBlank()),
                        )
                        if (finalStateCommitted && !task.stopped && RecordingScheduler.shouldNotifyRecordingOutcome(status, finalCode)) {
                            runCatching {
                                RecordingScheduler.notifyRecordingOutcome(
                                    context = service.applicationContext,
                                    item = effectiveItem,
                                    finalStatus = status,
                                    reason = finalDetail,
                                    detailCode = finalCode,
                                )
                            }
                        }
                        if (finalStateCommitted && !finalSmbPath.isNullOrBlank() && effectiveItem.matchesSmbConfig(smbConfigSnapshot)) {
                            // Never publish split SMB+internal recordings (fallback OR process-restart split) to peer TVs.
                            val splitWithInternalFallback = hasInternalMedia
                            val finalSubdir = SmbRecordingStorage.sanitizeRelativeFilePath(finalSmbPath)?.substringBeforeLast('\\', "")
                            if (playable && !persistSmbPath.isNullOrBlank() && !splitWithInternalFallback && !smbUnreachableAtFinalize) {
                                val finalRecord = effectiveItem.copy(
                                    smbRelativePath = persistSmbPath,
                                    smbTargetId = persistSmbTargetId,
                                    safDocumentUri = persistSafUri,
                                    status = status,
                                    adMarkersJson = finalAdMarkers,
                                    failoverCount = finalFailovers,
                                )
                                if (service.isTimeoutShutdown.get()) {
                                    val manifestBudget = smbBudget.remainingMs(0L)
                                    if (manifestBudget >= RecordingService.ON_TIMEOUT_SMB_MIN_MANIFEST_BUDGET_MS) {
                                        RecordingService.runBoundedBlocking(manifestBudget) {
                                            runCatching {
                                                SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                            }
                                        }
                                    }
                                } else {
                                    withContext(Dispatchers.IO) {
                                        val published = runCatching {
                                            SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                        }.getOrDefault(false)
                                        if (!published) {
                                            delay(1_000L)
                                            runCatching {
                                                SmbSharedDvrIndex.publishRecording(smbConfigSnapshot, finalRecord, subdirOverride = finalSubdir)
                                            }
                                        }
                                    }
                                }
                            } else if (!smbUnreachableAtFinalize) {
                                if (service.isTimeoutShutdown.get()) {
                                    val manifestBudget = smbBudget.remainingMs(0L)
                                    if (manifestBudget >= RecordingService.ON_TIMEOUT_SMB_MIN_MANIFEST_BUDGET_MS) {
                                        RecordingService.runBoundedBlocking(manifestBudget) {
                                            runCatching {
                                                SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = finalSubdir)
                                            }
                                        }
                                    }
                                } else {
                                    withContext(Dispatchers.IO) {
                                        runCatching { SmbSharedDvrIndex.removeRecording(smbConfigSnapshot, id, subdirOverride = finalSubdir) }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    task.finalizationDone.complete(Unit)
                    RecordingService.activeBytes.remove(id)
                    service.tasks.remove(id)
                    RecordingService.running.remove(id)
                    if (service.tasks.isEmpty()) {
                        service.timeoutStopJob?.cancel()
                        service.timeoutStopJob = null
                        service.stopForegroundAndSelfOnce(maxOf(service.lastStartId, service.maxTimedOutStartId))
                    } else {
                        service.getSystemService(NotificationManager::class.java)
                            .notify(RecordingService.NOTIFICATION, service.buildRecordingNotification())
                    }
                }
            }
        }
    }
}
