package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.PendingNasManifestRemoval
import com.dialbird.app.windows.agent.DesktopDvrScheduler
import com.dialbird.app.windows.agent.DesktopDvrSchedulers
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Desktop [DvrPlatform] connecting `DialbirdStore` / `DvrController` cleanly to per-user
 * Windows Task Scheduler (`\Dialbird\DVR_<id>` launching headless `dialbird-dvr-agent.exe`),
 * shared Room WAL `dialbird.db`, local DVR directories, and SMB NAS recording storage.
 */
class WindowsRecordingScheduler(
    private val paths: WindowsPlatformPaths,
    private val prefs: PreferencesStore,
    private val smbSecretStore: SmbDvrSecretStore,
    private val dbProvider: () -> DialbirdDatabase,
    private val scheduler: DesktopDvrScheduler = DesktopDvrSchedulers.forCurrentOs(paths),
    private val secretProvider: SourceSecretProvider? = smbSecretStore as? SourceSecretProvider,
    private val registerWindowsTasks: Boolean = true,
) : DvrPlatform, Closeable {

    private val deletingIds = ConcurrentHashMap.newKeySet<String>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun close() {
        ioScope.cancel()
    }

    fun isDvrModuleEnabled(): Boolean = ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)

    /** Cancels any scheduled desktop DVR tasks when the DVR (or IPTV Live) module is disabled. */
    suspend fun cancelScheduledDvrWorkIfDisabled(): Int = withContext(Dispatchers.IO) {
        if (isDvrModuleEnabled()) return@withContext 0
        val pending = runSuspendCatching { dbProvider().recordingDao().pending() }.getOrDefault(emptyList())
        var cancelled = 0
        for (rec in pending) {
            if (rec.status == Recording.SCHEDULED &&
                registerWindowsTasks &&
                WindowsTaskScheduler.isValidRecordingId(rec.id)
            ) {
                if (runCatching { scheduler.deleteRecordingTask(rec.id) }.getOrDefault(false)) {
                    cancelled++
                }
            }
        }
        cancelled
    }

    override fun putDvrPadding(pre: Int, post: Int) {
        prefs.edit {
            putInt("dvr_pre_padding_min", pre)
            putInt("dvr_post_padding_min", post)
        }
    }

    override fun putCommercialSkipMode(mode: CommercialSkipMode) {
        prefs.edit { putString("commercial_skip_mode", mode.name) }
    }

    override fun putCommercialJumpSec(sec: Int) {
        prefs.edit { putInt("commercial_jump_sec", sec) }
    }

    override suspend fun scheduleRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
    ): Recording = scheduleInternal(
        item = item,
        prePaddingMinutes = prePaddingMinutes,
        postPaddingMinutes = postPaddingMinutes,
        trims = emptyList(),
    )

    override suspend fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ) {
        scheduleInternal(
            item = item,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
            trims = trims,
        )
    }

    private suspend fun scheduleInternal(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ): Recording {
        check(isDvrModuleEnabled()) { "DVR module is disabled." }
        require(WindowsTaskScheduler.isValidRecordingId(item.id)) {
            "Invalid recording id: ${item.id}"
        }
        val now = System.currentTimeMillis()
        val pre = DvrPaddingPolicy.clampPre(prePaddingMinutes)
        val post = DvrPaddingPolicy.clampPost(postPaddingMinutes)
        val effectiveStart = if (pre > 0 && item.startMs > now) {
            maxOf(now, item.startMs - pre * 60_000L)
        } else {
            item.startMs.coerceAtLeast(now)
        }
        val actualPre = if (item.startMs > effectiveStart) {
            ((item.startMs - effectiveStart) / 60_000L).toInt().coerceIn(0, pre)
        } else {
            0
        }
        val rawPaddedEnd = item.endMs + post * 60_000L
        require(rawPaddedEnd > maxOf(now, effectiveStart)) {
            "This recording window has already ended."
        }
        val effectiveEnd = maxOf(rawPaddedEnd, effectiveStart + 60_000L)
        val updated = item.copy(
            startMs = effectiveStart,
            endMs = effectiveEnd,
            prePaddingMinutes = actualPre,
            postPaddingMinutes = post,
            status = Recording.SCHEDULED,
            detail = item.detail.ifBlank {
                if (effectiveStart > now + 5_000L) "Scheduled" else "Starting..."
            },
            detailCode = item.detailCode ?: RecordingDetailCodes.SCHEDULED,
        )

        val tasksToDelete = ArrayList<String>()
        val deletedTrimRows = ArrayList<Recording>()
        val tasksToRearm = ArrayList<Recording>()
        val modifiedOriginalRows = ArrayList<Recording>()
        var previousOwnRow: Recording? = null
        var replacedOccupant: Recording? = null

        withContext(Dispatchers.IO) {
            val db = dbProvider()
            val dao = db.recordingDao()
            val sources = db.playlistSourceDao().getEnabled()
            require(sources.any { it.id == updated.sourceId }) {
                "Enable the playlist source before scheduling a recording."
            }
            val groups = MultiViewBudgetPolicy.groupAccounts(sources) { srcId ->
                secretProvider?.getSecrets(srcId) ?: SourceSecrets()
            }
            val account = groups[updated.sourceId] ?: updated.sourceId
            val accountLimit = sources
                .filter { (groups[it.id] ?: it.id) == account }
                .minOfOrNull { it.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT) }
                ?: 1

            db.runInWriteTransaction {
                previousOwnRow = dao.find(updated.id)
                for (trim in trims) {
                    val cur = dao.find(trim.recordingId) ?: continue
                    if (cur.status != Recording.SCHEDULED) continue
                    val effStart = if (trim.trimStart) maxOf(cur.startMs, trim.startMs) else cur.startMs
                    val effEnd = if (trim.trimEnd) minOf(cur.endMs, trim.endMs) else cur.endMs
                    val effPre = if (trim.trimStart) DvrPaddingPolicy.clampPre(minOf(cur.prePaddingMinutes, trim.prePaddingMinutes)) else cur.prePaddingMinutes
                    val effPost = if (trim.trimEnd) DvrPaddingPolicy.clampPost(minOf(cur.postPaddingMinutes, trim.postPaddingMinutes)) else cur.postPaddingMinutes
                    if (effEnd <= effStart) {
                        if (dao.deleteIdle(cur.id) == 1) {
                            tasksToDelete.add(cur.id)
                            deletedTrimRows.add(cur)
                        }
                    } else if (effStart != cur.startMs || effEnd != cur.endMs || effPre != cur.prePaddingMinutes || effPost != cur.postPaddingMinutes) {
                        if (dao.updateScheduledWindow(cur.id, effStart, effEnd, effPre, effPost) == 1) {
                            if (modifiedOriginalRows.none { it.id == cur.id }) {
                                modifiedOriginalRows.add(cur)
                            }
                            if (effStart != cur.startMs) {
                                tasksToRearm.removeAll { it.id == cur.id }
                                tasksToRearm.add(
                                    cur.copy(
                                        startMs = effStart,
                                        endMs = effEnd,
                                        prePaddingMinutes = effPre,
                                        postPaddingMinutes = effPost,
                                    ),
                                )
                            }
                        }
                    }
                }

                val allPending = dao.pending()
                val overlappingAny = allPending.filter {
                    it.id != updated.id && it.startMs < updated.endMs && updated.startMs < it.endMs
                }
                require(overlappingAny.none { it.channelId == updated.channelId }) {
                    "Another recording is already scheduled on this channel at that time."
                }
                val accountIntervals = overlappingAny
                    .filter { (groups[it.sourceId] ?: it.sourceId) == account }
                    .map { it.startMs to it.endMs }
                require(peakConcurrentInWindow(accountIntervals, updated.startMs, updated.endMs) < accountLimit) {
                    "This recording overlaps another recording using all available connections for this provider."
                }
                val deviceIntervals = overlappingAny.map { it.startMs to it.endMs }
                require(peakConcurrentInWindow(deviceIntervals, updated.startMs, updated.endMs) < ProviderQuota.DEVICE_LIMIT) {
                    "At most ${ProviderQuota.DEVICE_LIMIT} concurrent recordings are supported."
                }

                val occupant = dao.findBySlot(updated.channelId, updated.startMs)
                if (occupant != null && occupant.id != updated.id) {
                    if (occupant.status in setOf(Recording.FAILED, Recording.SKIPPED)) {
                        require(dao.deleteIdle(occupant.id) == 1) {
                            "Another recording already occupies this slot."
                        }
                        replacedOccupant = occupant
                    } else {
                        throw IllegalArgumentException("Another recording is already scheduled on this channel at that time.")
                    }
                }
                dao.upsert(updated)
            }

            if (registerWindowsTasks && isDvrModuleEnabled()) {
                val rearmedSucceeded = ArrayList<Recording>()
                val osScheduleError = runCatching {
                    for (rearmRec in tasksToRearm) {
                        scheduler.scheduleRecordingTask(
                            recordingId = rearmRec.id,
                            startEpochMs = rearmRec.startMs,
                            wakeToRun = true,
                        ).getOrThrow()
                        rearmedSucceeded.add(rearmRec)
                    }
                    scheduler.scheduleRecordingTask(
                        recordingId = updated.id,
                        startEpochMs = effectiveStart,
                        wakeToRun = true,
                    ).getOrThrow()
                }.exceptionOrNull()

                if (osScheduleError != null) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        db.runInWriteTransaction {
                            val prior = previousOwnRow
                            if (prior == null) {
                                dao.deleteIdle(updated.id)
                            } else {
                                dao.upsert(prior)
                            }
                            replacedOccupant?.let { dao.upsert(it) }
                            for (orig in modifiedOriginalRows) {
                                dao.updateScheduledWindow(
                                    orig.id,
                                    orig.startMs,
                                    orig.endMs,
                                    orig.prePaddingMinutes,
                                    orig.postPaddingMinutes,
                                )
                            }
                            for (delRow in deletedTrimRows) {
                                dao.upsert(delRow)
                            }
                        }
                    }
                    for (orig in modifiedOriginalRows) {
                        if (rearmedSucceeded.any { it.id == orig.id }) {
                            runCatching {
                                scheduler.scheduleRecordingTask(
                                    recordingId = orig.id,
                                    startEpochMs = orig.startMs,
                                    wakeToRun = true,
                                )
                            }
                        }
                    }
                    if (osScheduleError is CancellationException) {
                        throw osScheduleError
                    }
                    throw IllegalStateException(
                        "Failed to schedule OS DVR task for recording ${updated.id}: ${osScheduleError.message}",
                        osScheduleError,
                    )
                }

                for (delId in tasksToDelete) {
                    scheduler.deleteRecordingTask(delId)
                }
                val postCommitNow = System.currentTimeMillis()
                for (rearmRec in tasksToRearm) {
                    if (rearmRec.startMs <= postCommitNow + 5_000L && rearmRec.endMs > postCommitNow) {
                        scheduler.runTaskNow(scheduler.recordingTaskName(rearmRec.id))
                    }
                }
                // If the recording starts immediately (manual Record button on live TV), launch right now.
                if (effectiveStart <= postCommitNow + 5_000L) {
                    scheduler.runTaskNow(scheduler.recordingTaskName(updated.id))
                }
            }
        }
        return updated
    }

    override fun stopRecordingService(recordingId: String) {
        ioScope.launch {
            if (registerWindowsTasks && WindowsTaskScheduler.isValidRecordingId(recordingId)) {
                runCatching { scheduler.deleteRecordingTask(recordingId) }
            }
            runSuspendCatching {
                val dao = dbProvider().recordingDao()
                val existing = dao.find(recordingId) ?: return@runSuspendCatching
                when (existing.status) {
                    Recording.SCHEDULED -> {
                        dao.transitionWithCode(
                            id = recordingId,
                            expected = Recording.SCHEDULED,
                            next = Recording.FAILED,
                            detail = "Cancelled by user.",
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                        )
                    }
                    Recording.ACTIVE -> {
                        if (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) {
                            // Signal the active dvr-agent capture owner to stop and finalize status/NAS index cleanly.
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.ACTIVE,
                                next = Recording.ACTIVE,
                                detail = "Stopping...",
                                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                            )
                        } else {
                            val hasMedia = WindowsRecordingStorage.hasLocalMediaParts(existing, paths, prefs) ||
                                !existing.smbRelativePath.isNullOrBlank()
                            val nextStatus = if (hasMedia) Recording.PARTIAL else Recording.FAILED
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.ACTIVE,
                                next = nextStatus,
                                detail = "Stopped by user.",
                                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                            )
                        }
                    }
                }
            }
        }
    }

    override suspend fun removeRecording(
        item: Recording,
        forceRemoveRowOnly: Boolean,
    ): RecordingRemoveResult = withContext(Dispatchers.IO) {
        if (!deletingIds.add(item.id)) {
            return@withContext RecordingRemoveResult.BlockedActive
        }
        try {
            val dao = dbProvider().recordingDao()
            val current = dao.find(item.id)
            val isExpiredSharedNasActive = current != null &&
                current.sourceId == Recording.NAS_SHARED_SOURCE_ID &&
                current.status == Recording.ACTIVE &&
                current.endMs > 0L &&
                current.endMs + SmbSharedDvrIndex.STALE_ACTIVE_GRACE_MS < System.currentTimeMillis()
            if (isRecordingServiceRunning(item.id) || (current?.status == Recording.ACTIVE && !isExpiredSharedNasActive)) {
                return@withContext RecordingRemoveResult.BlockedActive
            }

            var priorStatus: String? = null
            var claimedDeleting = false
            if (current != null) {
                priorStatus = current.status
                val claimed = when {
                    current.status == Recording.DELETING -> true
                    isExpiredSharedNasActive -> dao.claimDeletingExpiredSharedNas(current.id) == 1
                    else -> dao.claimDeleting(current.id) == 1
                }
                if (!claimed) {
                    return@withContext RecordingRemoveResult.BlockedActive
                }
                claimedDeleting = true
            }

            val target = current ?: item
            try {
                val smbRel = target.smbRelativePath?.takeIf { it.isNotBlank() }
                if (smbRel != null && !forceRemoveRowOnly) {
                    val cfg = smbSecretStore.getSmbDvrConfig()
                    if (!cfg.isConfigured) {
                        if (claimedDeleting && priorStatus != null && priorStatus != Recording.DELETING) {
                            withContext(NonCancellable) { dao.releaseDeleting(target.id, priorStatus) }
                        }
                        return@withContext RecordingRemoveResult.StorageDeleteFailed(
                            storage = "NAS",
                            reason = "SMB NAS storage is not configured.",
                        )
                    }
                    val currentTarget = SmbRecordingStorage.computeTargetId(cfg)
                    if (!target.smbTargetId.isNullOrBlank() && target.smbTargetId != currentTarget) {
                        if (claimedDeleting && priorStatus != null && priorStatus != Recording.DELETING) {
                            withContext(NonCancellable) { dao.releaseDeleting(target.id, priorStatus) }
                        }
                        return@withContext RecordingRemoveResult.NasTargetMismatch
                    }
                    when (val delRes = SmbRecordingStorage.deleteRecordingResult(cfg, smbRel)) {
                        is SmbDeleteResult.Deleted, is SmbDeleteResult.NotFound -> {
                            val manifestRemoved = SmbSharedDvrIndex.removeRecording(cfg, target.id)
                            if (!manifestRemoved) {
                                recordPendingNasManifestRemoval(
                                    PendingNasManifestRemoval(
                                        targetId = currentTarget.orEmpty(),
                                        subdir = cfg.subdir,
                                        recordingId = target.id,
                                    ),
                                )
                            }
                        }
                        is SmbDeleteResult.Failed -> {
                            if (claimedDeleting && priorStatus != null && priorStatus != Recording.DELETING) {
                                withContext(NonCancellable) { dao.releaseDeleting(target.id, priorStatus) }
                            }
                            return@withContext RecordingRemoveResult.StorageDeleteFailed(
                                storage = "NAS",
                                reason = delRes.reason,
                            )
                        }
                    }
                }

                if (!forceRemoveRowOnly && !WindowsRecordingStorage.deleteLocalMediaResult(target, paths, prefs)) {
                    if (claimedDeleting && priorStatus != null && priorStatus != Recording.DELETING) {
                        withContext(NonCancellable) { dao.releaseDeleting(target.id, priorStatus) }
                    }
                    return@withContext RecordingRemoveResult.StorageDeleteFailed(
                        storage = "Local",
                        reason = "Failed to delete local recording media.",
                    )
                }
                if (registerWindowsTasks && WindowsTaskScheduler.isValidRecordingId(item.id)) {
                    runCatching { scheduler.deleteRecordingTask(item.id) }
                }
                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, target.id)

                if (current != null) {
                    if (current.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
                        dao.deleteClaimedSharedIndexRow(current.id)
                    } else {
                        dao.deleteIdle(current.id)
                    }
                }
                RecordingRemoveResult.Removed
            } catch (t: Throwable) {
                if (claimedDeleting && priorStatus != null && priorStatus != Recording.DELETING) {
                    withContext(NonCancellable) {
                        runSuspendCatching { dao.releaseDeleting(target.id, priorStatus) }
                    }
                }
                throw t
            }
        } finally {
            deletingIds.remove(item.id)
        }
    }

    override fun clearSafTreeUri() {
        prefs.edit { remove(Recording.PREF_DVR_SAF_TREE_URI) }
    }

    override fun readConfiguredSafTreeUri(): String? =
        prefs.getString(Recording.PREF_DVR_SAF_TREE_URI)?.takeIf { it.isNotBlank() }

    override fun isValidContentTreeUri(uriString: String): Boolean {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.startsWith("file:", ignoreCase = true) || File(trimmed).isAbsolute
    }

    override fun isSafTreeWritable(treeUri: String): Boolean {
        val dir = WindowsRecordingStorage.parseLocalDirectoryPath(treeUri)
        return WindowsRecordingStorage.isValidWritableDirectory(dir)
    }

    override fun persistSafTreeUri(treeUri: String): Boolean {
        val dir = WindowsRecordingStorage.parseLocalDirectoryPath(treeUri) ?: return false
        if (!WindowsRecordingStorage.isValidWritableDirectory(dir)) return false
        saveSafTreeUri(dir.toURI().toString())
        return true
    }

    override fun saveSafTreeUri(treeUri: String) {
        val normalized = WindowsRecordingStorage.parseLocalDirectoryPath(treeUri)?.toURI()?.toString() ?: treeUri
        prefs.edit { putString(Recording.PREF_DVR_SAF_TREE_URI, normalized) }
    }

    override fun describeConfiguredTree(): String {
        val custom = WindowsRecordingStorage.parseLocalDirectoryPath(readConfiguredSafTreeUri())
        return (custom ?: paths.recordingsDir).absolutePath
    }

    override fun resolvePlaybackUris(item: Recording): List<String> {
        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(item, paths, prefs)
        if (localFiles.isNotEmpty()) {
            return localFiles.map { it.toURI().toString() }
        }
        val rel = item.smbRelativePath?.takeIf { it.isNotBlank() }
        if (rel != null) {
            SmbRecordingStorage.buildSmbUriString(rel)?.let { return listOf(it) }
        }
        return emptyList()
    }

    override fun isChasePlayReady(item: Recording): Boolean =
        isDvrModuleEnabled() && WindowsRecordingStorage.isChasePlayReady(item, paths, smbSecretStore.getSmbDvrConfig(), prefs)

    override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult =
        SmbRecordingStorage.testConnection(config)

    override fun isRecordingDeleting(recordingId: String): Boolean = recordingId in deletingIds

    override fun isRecordingServiceRunning(recordingId: String): Boolean =
        WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)

    override fun hasLocalMediaParts(recording: Recording): Boolean =
        WindowsRecordingStorage.hasLocalMediaParts(recording, paths, prefs)

    override fun readPendingNasManifestRemovals(): List<PendingNasManifestRemoval> {
        val file = paths.pendingNasRemovalsFile
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines(Charsets.UTF_8).mapNotNull(PendingNasManifestRemoval::decode)
        }.getOrDefault(emptyList())
    }

    override fun clearPendingNasManifestRemoval(entry: PendingNasManifestRemoval) {
        paths.updatePendingNasRemovals { lines -> lines.filterNot { it == entry.encode() } }
    }

    private fun recordPendingNasManifestRemoval(entry: PendingNasManifestRemoval) {
        paths.updatePendingNasRemovals { lines -> (lines + entry.encode()).distinct() }
    }

    companion object {
        internal fun peakConcurrentInWindow(
            intervals: List<Pair<Long, Long>>,
            windowStartMs: Long,
            windowEndMs: Long,
        ): Int {
            if (windowEndMs <= windowStartMs || intervals.isEmpty()) return 0
            val events = ArrayList<Pair<Long, Int>>(intervals.size * 2)
            for ((s, e) in intervals) {
                if (s < windowEndMs && windowStartMs < e) {
                    events.add(maxOf(s, windowStartMs) to 1)
                    events.add(minOf(e, windowEndMs) to -1)
                }
            }
            if (events.isEmpty()) return 0
            events.sortWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
            var active = 0
            var peak = 0
            for ((_, delta) in events) {
                active += delta
                if (active > peak) peak = active
            }
            return peak
        }
    }
}
