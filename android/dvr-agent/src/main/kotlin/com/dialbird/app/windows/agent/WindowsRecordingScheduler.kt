package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import com.dialbird.app.vm.core.DvrScheduleRejectedException
import com.dialbird.app.vm.core.DvrScheduleUnavailableException
import com.dialbird.app.vm.core.PendingNasManifestRemoval
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    /** Starts `--record <id>` directly when the OS scheduler refuses `/Run` (D-46); defaults to the native agent. */
    private val outOfProcessRecordingLauncher: ((String) -> Boolean)? = null,
    /** How long a refused immediate start waits for the task's own trigger to launch the agent (D-46). */
    private val dueStartGraceMs: Long = DvrSchedulePlanner.DEFAULT_DUE_START_GRACE_MS,
    /** Legacy NAS recording size probe (overridable in tests); null represents unreachable, 0L absent. */
    private val smbByteSizeProbe: ((SmbDvrConfig, String) -> Long?)? = null,
    /** Tri-state NAS size probe (D04); defaults to [SmbRecordingStorage.recordingSizeResult] unless [smbByteSizeProbe] is supplied. */
    private val smbSizeResultProbe: ((SmbDvrConfig, String) -> SmbSizeResult)? = null,
) : DvrPlatform, Closeable {

    private val effectiveSmbSizeProbe: (SmbDvrConfig, String) -> SmbSizeResult =
        smbSizeResultProbe ?: { cfg, rel ->
            val legacy = smbByteSizeProbe
            if (legacy != null) {
                when (val bytes = runCatching { legacy(cfg, rel) }.getOrNull()) {
                    null -> SmbSizeResult.Unreachable
                    0L -> SmbSizeResult.NotFound
                    else -> SmbSizeResult.Found(bytes)
                }
            } else {
                SmbRecordingStorage.recordingSizeResult(cfg, rel)
            }
        }

    private val deletingIds = ConcurrentHashMap.newKeySet<String>()
    private val scheduleMutex = Mutex()
    internal val schedulerJob: Job = SupervisorJob()
    private val ioScope = CoroutineScope(schedulerJob + Dispatchers.IO)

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
        if (!isDvrModuleEnabled()) {
            throw DvrScheduleUnavailableException(DvrScheduleErrorReason.MODULE_DISABLED, "DVR module is disabled.")
        }
        require(WindowsTaskScheduler.isValidRecordingId(item.id)) {
            "Invalid recording id: ${item.id}"
        }
        val now = System.currentTimeMillis()
        val window = DvrSchedulePlanner.computePaddedWindow(
            startMs = item.startMs,
            endMs = item.endMs,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
            nowMs = now,
        ) ?: throw DvrScheduleRejectedException(
            DvrScheduleErrorReason.WINDOW_ENDED,
            "This recording window has already ended.",
        )
        val effectiveStart = window.startMs
        val effectiveEnd = window.endMs
        val updated = item.copy(
            startMs = effectiveStart,
            endMs = effectiveEnd,
            prePaddingMinutes = window.prePaddingMinutes,
            postPaddingMinutes = window.postPaddingMinutes,
            status = Recording.SCHEDULED,
            // Blank by default: the Recordings UI shows the localized status label (D-45).
            detail = item.detail,
            detailCode = item.detailCode ?: RecordingDetailCodes.SCHEDULED,
        )

        val tasksToDelete = ArrayList<String>()
        val deletedTrimRows = ArrayList<Recording>()
        val tasksToRearm = ArrayList<Recording>()
        val modifiedOriginalRows = ArrayList<Recording>()
        var previousOwnRow: Recording? = null
        var replacedOccupant: Recording? = null

        withContext(Dispatchers.IO) {
            scheduleMutex.withLock {
                val db = dbProvider()
                val dao = db.recordingDao()
                val sources = db.playlistSourceDao().getEnabled()
                rejectUnless(sources.any { it.id == updated.sourceId }, DvrScheduleErrorReason.SOURCE_DISABLED) {
                    "Enable the playlist source before scheduling a recording."
                }
                val quota = DvrSchedulePlanner.resolveProviderQuota(updated.sourceId, sources) { srcId ->
                    secretProvider?.getSecrets(srcId) ?: SourceSecrets()
                }

                var rearmedSucceeded: List<Recording> = emptyList()
                val guardedIds = (listOf(updated.id) + trims.map { it.recordingId }).distinct().sorted()
                for (gid in guardedIds) DvrSchedulePlanner.beginScheduleInProgress(gid)
                var inProgressReleased = false
                try {
                    db.runInWriteTransaction {
                        com.dialbird.app.recording.requireCurrentAutoDvrRule(db)
                        previousOwnRow = dao.find(updated.id)
                        for (trim in trims) {
                            val cur = dao.find(trim.recordingId) ?: continue
                            if (cur.status != Recording.SCHEDULED) continue
                            val clamped = DvrSchedulePlanner.computeClampedTrimWindow(
                                target = cur,
                                trimStart = trim.trimStart,
                                trimEnd = trim.trimEnd,
                                requestedStartMs = trim.startMs,
                                requestedEndMs = trim.endMs,
                                requestedPrePaddingMinutes = trim.prePaddingMinutes,
                                requestedPostPaddingMinutes = trim.postPaddingMinutes,
                            )
                            if (clamped.isEmpty) {
                                if (dao.deleteIdle(cur.id) == 1) {
                                    tasksToDelete.add(cur.id)
                                    deletedTrimRows.add(cur)
                                }
                            } else if (clamped.startMs != cur.startMs || clamped.endMs != cur.endMs ||
                                clamped.prePaddingMinutes != cur.prePaddingMinutes ||
                                clamped.postPaddingMinutes != cur.postPaddingMinutes
                            ) {
                                if (dao.updateScheduledWindow(
                                        cur.id,
                                        clamped.startMs,
                                        clamped.endMs,
                                        clamped.prePaddingMinutes,
                                        clamped.postPaddingMinutes,
                                    ) == 1
                                ) {
                                    if (modifiedOriginalRows.none { it.id == cur.id }) {
                                        modifiedOriginalRows.add(cur)
                                    }
                                    if (clamped.startMs != cur.startMs) {
                                        tasksToRearm.removeAll { it.id == cur.id }
                                        tasksToRearm.add(
                                            cur.copy(
                                                startMs = clamped.startMs,
                                                endMs = clamped.endMs,
                                                prePaddingMinutes = clamped.prePaddingMinutes,
                                                postPaddingMinutes = clamped.postPaddingMinutes,
                                            ),
                                        )
                                    }
                                }
                            }
                        }

                        when (
                            DvrSchedulePlanner.detectOverlapConflict(
                                pendingRecordings = dao.pending(),
                                candidateRecordingId = updated.id,
                                candidateChannelId = updated.channelId,
                                windowStartMs = updated.startMs,
                                windowEndMs = updated.endMs,
                                quota = quota,
                            )
                        ) {
                            DvrSchedulePlanner.OverlapConflictKind.CHANNEL_OVERLAP ->
                                throw DvrScheduleRejectedException(
                                    DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                                    "Another recording is already scheduled on this channel at that time.",
                                )
                            DvrSchedulePlanner.OverlapConflictKind.PROVIDER_QUOTA_EXCEEDED ->
                                throw DvrScheduleRejectedException(
                                    DvrScheduleErrorReason.CONNECTION_OVERLAP,
                                    "This recording overlaps another recording using all available connections for this provider.",
                                )
                            DvrSchedulePlanner.OverlapConflictKind.DEVICE_LIMIT_EXCEEDED ->
                                throw DvrScheduleRejectedException(
                                    DvrScheduleErrorReason.DEVICE_LIMIT,
                                    "At most ${ProviderQuota.DEVICE_LIMIT} concurrent recordings are supported.",
                                    limit = ProviderQuota.DEVICE_LIMIT,
                                )
                            null -> Unit
                        }

                        dao.deleteDismissedAtSlot(updated.channelId, updated.startMs)
                        val occupant = dao.findBySlot(updated.channelId, updated.startMs)
                        if (occupant != null && occupant.id != updated.id) {
                            if (occupant.status in setOf(Recording.FAILED, Recording.SKIPPED)) {
                                rejectUnless(dao.deleteIdle(occupant.id) == 1, DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN) {
                                    "Another recording already occupies this slot."
                                }
                                replacedOccupant = occupant
                            } else {
                                throw DvrScheduleRejectedException(
                                    DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                                    "Another recording is already scheduled on this channel at that time.",
                                )
                            }
                        }
                        dao.upsert(updated)
                    }

                    if (registerWindowsTasks && isDvrModuleEnabled()) {
                        val toSchedule = tasksToRearm + updated
                        val schedResult = DvrSchedulePlanner.scheduleWindowTasks(
                            scheduler = scheduler,
                            recordings = toSchedule,
                            allowLoopback = false,
                            wakeToRun = true,
                            deleteBeforeSchedule = false,
                        )
                        rearmedSucceeded = schedResult.succeeded.filter { it.id != updated.id }
                        val osScheduleError = schedResult.error

                        if (osScheduleError != null) {
                            withContext(NonCancellable) {
                                db.runInWriteTransaction {
                                    // VP1-OPS-06: never overwrite a concurrently claimed (ACTIVE) row on rollback.
                                    val currentOwn = dao.find(updated.id)
                                    if (currentOwn != null && currentOwn.status == Recording.SCHEDULED) {
                                        val prior = previousOwnRow
                                        if (prior == null) {
                                            dao.deleteIdle(updated.id)
                                        } else {
                                            dao.upsert(prior)
                                        }
                                        replacedOccupant?.let { dao.upsert(it) }
                                    }
                                    DvrSchedulePlanner.rollbackModifiedAndDeletedTrims(
                                        dao = dao,
                                        modifiedOriginalRows = modifiedOriginalRows,
                                        deletedTrimRows = deletedTrimRows,
                                    )
                                }
                            }
                            val originalsToRearm = modifiedOriginalRows.filter { orig ->
                                rearmedSucceeded.any { it.id == orig.id }
                            }
                            DvrSchedulePlanner.rearmOriginalWindowTasks(
                                scheduler = scheduler,
                                originals = originalsToRearm,
                                allowLoopback = false,
                                wakeToRun = true,
                            )
                            if (osScheduleError is CancellationException) {
                                throw osScheduleError
                            }
                            throw DvrScheduleUnavailableException(
                                DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                "Failed to schedule OS DVR task for recording ${updated.id}: ${osScheduleError.message}",
                                osScheduleError,
                            )
                        }
                    }
                } finally {
                    if (!inProgressReleased) {
                        for (gid in guardedIds) DvrSchedulePlanner.endScheduleInProgress(gid)
                        inProgressReleased = true
                    }
                }

                if (registerWindowsTasks && isDvrModuleEnabled()) {
                    val postCommitNow = System.currentTimeMillis()
                    // If the recording starts immediately (manual Record button on live TV), launch right now.
                    // D-46: a refused /Run must not leave a "Recording started" toast over a row nobody captures.
                    if (effectiveStart <= postCommitNow + DvrSchedulePlanner.IMMEDIATE_START_HORIZON_MS &&
                        !DvrSchedulePlanner.ensureImmediateCaptureStarted(
                            paths = paths,
                            scheduler = scheduler,
                            dao = dao,
                            recordingId = updated.id,
                            outOfProcessRecordingLauncher = outOfProcessRecordingLauncher,
                            dueStartGraceMs = dueStartGraceMs,
                        )
                    ) {
                        // The task was registered with its own near-immediate trigger: only declare failure when the
                        // row is still unclaimed at the moment it is failed (a trigger-launched agent may have won).
                        val failed = withContext(NonCancellable) {
                            dao.transitionWithCode(
                                id = updated.id,
                                expected = Recording.SCHEDULED,
                                next = Recording.FAILED,
                                detail = "",
                                detailCode = RecordingDetailCodes.INTERRUPTED,
                            )
                        }
                        if (failed == 1) {
                            runCatching { scheduler.deleteRecordingTask(updated.id) }
                            // VP1-OPS-06: roll back neighboring trims, deleted trim rows, replaced occupant, and
                            // prior rescheduled row so a failed immediate start never damages neighboring recordings.
                            withContext(NonCancellable) {
                                db.runInWriteTransaction {
                                    val prior = previousOwnRow
                                    val occupant = replacedOccupant
                                    if (prior != null) {
                                        dao.upsert(prior)
                                        occupant?.let { dao.upsert(it) }
                                    } else if (occupant != null) {
                                        dao.deleteIdle(updated.id)
                                        dao.upsert(occupant)
                                    }
                                    DvrSchedulePlanner.rollbackModifiedAndDeletedTrims(
                                        dao = dao,
                                        modifiedOriginalRows = modifiedOriginalRows,
                                        deletedTrimRows = deletedTrimRows,
                                    )
                                }
                            }
                            val originalsToRearm = modifiedOriginalRows.filter { orig ->
                                rearmedSucceeded.any { it.id == orig.id }
                            }
                            DvrSchedulePlanner.rearmOriginalWindowTasks(
                                scheduler = scheduler,
                                originals = originalsToRearm,
                                allowLoopback = false,
                                wakeToRun = true,
                            )
                            throw DvrScheduleUnavailableException(
                                DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                "Recording ${updated.id} could not be started by the OS scheduler or the DVR agent.",
                            )
                        }
                    }

                    // Only delete trimmed-out neighbor tasks AFTER immediate start succeeded (or for future schedules).
                    for (delId in tasksToDelete) {
                        scheduler.deleteRecordingTask(delId)
                    }
                    val afterStartNow = System.currentTimeMillis()
                    for (rearmRec in tasksToRearm) {
                        if (rearmRec.startMs <= afterStartNow + DvrSchedulePlanner.IMMEDIATE_START_HORIZON_MS &&
                            rearmRec.endMs > afterStartNow
                        ) {
                            DvrSchedulePlanner.startDueRecordingNow(
                                paths = paths,
                                scheduler = scheduler,
                                recordingId = rearmRec.id,
                                outOfProcessRecordingLauncher = outOfProcessRecordingLauncher,
                            )
                        }
                    }
                }
            }
        }
        return updated
    }

    override fun stopRecordingService(recordingId: String) {
        ioScope.launch {
            runSuspendCatching {
                val dao = dbProvider().recordingDao()
                val existing = dao.find(recordingId)
                if (existing == null) {
                    if (registerWindowsTasks && WindowsTaskScheduler.isValidRecordingId(recordingId)) {
                        runCatching { scheduler.deleteRecordingTask(recordingId) }
                    }
                    return@runSuspendCatching
                }
                when (existing.status) {
                    Recording.SCHEDULED -> {
                        if (registerWindowsTasks && WindowsTaskScheduler.isValidRecordingId(recordingId)) {
                            runCatching { scheduler.deleteRecordingTask(recordingId) }
                        }
                        dao.transitionWithCode(
                            id = recordingId,
                            expected = Recording.SCHEDULED,
                            next = Recording.FAILED,
                            detail = "", // UI shows the localized STOPPED_BY_USER text
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                        )
                    }
                    Recording.ACTIVE -> {
                        // M161: Signal STOPPED_BY_USER and wait for the capture worker to release its lock
                        // BEFORE deleting the OS task (on Linux/macOS, task delete sends SIGTERM).
                        val hadActiveLock = WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)
                        if (hadActiveLock) {
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.ACTIVE,
                                next = Recording.ACTIVE,
                                detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                            )
                            val deadline = System.currentTimeMillis() + STOP_LOCK_WAIT_MS
                            while (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId) &&
                                System.currentTimeMillis() < deadline
                            ) {
                                kotlinx.coroutines.delay(150L)
                            }
                        }
                        if (registerWindowsTasks && WindowsTaskScheduler.isValidRecordingId(recordingId)) {
                            runCatching { scheduler.deleteRecordingTask(recordingId) }
                        }
                        val afterWait = dao.find(recordingId)
                        if (afterWait != null && afterWait.status == Recording.ACTIVE) {
                            // M42: Finalize open EVENT HLS playlists when GUI takes over stopping an unlocked capture.
                            for (dir in WindowsRecordingStorage.candidateRecordingDirs(afterWait, paths, prefs)) {
                                runCatching { com.dialbird.app.recording.finalizeOpenHlsPlaylistsInDir(dir) }
                            }
                            val hasMedia = WindowsRecordingStorage.hasLocalMediaParts(afterWait, paths, prefs) ||
                                !afterWait.smbRelativePath.isNullOrBlank()
                            val nextStatus = if (hasMedia) Recording.PARTIAL else Recording.FAILED
                            dao.transitionWithCode(
                                id = recordingId,
                                expected = Recording.ACTIVE,
                                next = nextStatus,
                                detail = "",
                                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                            )
                        }
                    }
                    else -> {
                        if (registerWindowsTasks && WindowsTaskScheduler.isValidRecordingId(recordingId)) {
                            runCatching { scheduler.deleteRecordingTask(recordingId) }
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
        val recordingLock = if (WindowsTaskScheduler.isValidRecordingId(item.id)) {
            WindowsRecordingStorage.tryAcquireRecordingLock(paths, item.id)
                ?: run {
                    deletingIds.remove(item.id)
                    return@withContext RecordingRemoveResult.BlockedActive
                }
        } else {
            null
        }
        var lockTargetId = item.id
        try {
            val dao = dbProvider().recordingDao()
            val current = dao.find(item.id)
            if ((current?.status == Recording.SCHEDULED) != (item.status == Recording.SCHEDULED)) {
                return@withContext RecordingRemoveResult.BlockedActive
            }
            val isExpiredSharedNasActive = current != null &&
                current.sourceId == Recording.NAS_SHARED_SOURCE_ID &&
                current.status == Recording.ACTIVE &&
                current.endMs > 0L &&
                current.endMs + SmbSharedDvrIndex.STALE_ACTIVE_GRACE_MS < System.currentTimeMillis()
            if (current?.status == Recording.ACTIVE && !isExpiredSharedNasActive) {
                return@withContext RecordingRemoveResult.BlockedActive
            }

            var priorStatus: String? = null
            var claimedDeleting = false
            if (current != null) {
                priorStatus = current.status
                val claimed = when {
                    item.status == Recording.SCHEDULED -> dao.claimScheduledCancellation(current.id) == 1
                    // Holding the OS recording lock proves no other process is concurrently deleting or capturing
                    // this recording, so an existing DELETING row is a crashed prior delete safe to finish.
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
            lockTargetId = target.id
            val rollbackStatus = priorStatus?.takeUnless { it == Recording.DELETING } ?: Recording.PARTIAL
            try {
                // Interrupted captures briefly become Scheduled again while waiting
                // to resume. Cancel only the remaining window, never the saved part.
                val cancelSchedule = item.status == Recording.SCHEDULED
                val keepCapturedPart = cancelSchedule && when {
                    target.isSmbStored -> true
                    target.detailCode == RecordingDetailCodes.INTERRUPTED_RESUMED ->
                        DesktopRecordingRecovery.checkRecoverableMedia(target, paths, prefs, smbSecretStore::getSmbDvrConfig) !=
                            DesktopRecordingRecovery.MediaCheck.ABSENT
                    else -> WindowsRecordingStorage.hasLocalMediaParts(target, paths, prefs) ||
                        WindowsRecordingStorage.localMediaBytes(target, paths, prefs) >= Recording.MIN_VALID_TS_BYTES
                }
                // Clear unusable staging remnants of ordinary bookings, but never the
                // retained recording or any files on a list-only confirmation.
                val deleteLocal = !forceRemoveRowOnly && !keepCapturedPart
                val smbRel = target.smbRelativePath?.takeIf { it.isNotBlank() }
                if (smbRel != null && !cancelSchedule && !forceRemoveRowOnly) {
                    val cfg = smbSecretStore.getSmbDvrConfig()
                    if (!cfg.isConfigured) {
                        if (claimedDeleting) {
                            withContext(NonCancellable) { dao.releaseDeleting(target.id, rollbackStatus) }
                        }
                        return@withContext RecordingRemoveResult.StorageDeleteFailed(
                            storage = "NAS",
                            reason = "SMB NAS storage is not configured.",
                        )
                    }
                    val currentTarget = SmbRecordingStorage.computeTargetId(cfg)
                    if (!target.matchesSmbConfig(cfg)) {
                        if (claimedDeleting) {
                            withContext(NonCancellable) { dao.releaseDeleting(target.id, rollbackStatus) }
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
                            if (claimedDeleting) {
                                withContext(NonCancellable) { dao.releaseDeleting(target.id, rollbackStatus) }
                            }
                            return@withContext RecordingRemoveResult.StorageDeleteFailed(
                                storage = "NAS",
                                reason = delRes.reason,
                            )
                        }
                    }
                }

                if (deleteLocal && !WindowsRecordingStorage.deleteLocalMediaResult(target, paths, prefs)) {
                    if (claimedDeleting) {
                        withContext(NonCancellable) { dao.releaseDeleting(target.id, rollbackStatus) }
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
                    val shouldDismiss = (priorStatus == Recording.SCHEDULED ||
                        (priorStatus == Recording.FAILED && current.detailCode == RecordingDetailCodes.STOPPED_BY_USER)) &&
                        current.endMs > System.currentTimeMillis()
                    if (keepCapturedPart) {
                        dao.transitionWithCode(
                            id = current.id,
                            expected = Recording.DELETING,
                            next = Recording.PARTIAL,
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                        )
                    } else if (current.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
                        dao.deleteClaimedSharedIndexRow(current.id)
                    } else if (shouldDismiss) {
                        dao.dismissClaimedScheduled(current.id)
                    } else {
                        dao.deleteIdle(current.id)
                    }
                }
                RecordingRemoveResult.Removed
            } catch (t: Throwable) {
                if (claimedDeleting) {
                    withContext(NonCancellable) {
                        runSuspendCatching { dao.releaseDeleting(target.id, rollbackStatus) }
                    }
                }
                throw t
            }
        } finally {
            runCatching { recordingLock?.close() }
            if (recordingLock != null) {
                WindowsRecordingStorage.deleteRecordingLockIfIdle(paths, lockTargetId)
            }
            deletingIds.remove(item.id)
        }
    }

    override fun clearSafTreeUri() {
        WindowsRecordingStorage.recordPriorRootUri(prefs, prefs.getString(Recording.PREF_DVR_SAF_TREE_URI))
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
        if (!dir.exists()) runCatching { dir.mkdirs() }
        // Validation can finish after another choice. Only the controller commits it.
        return WindowsRecordingStorage.isValidWritableDirectory(dir)
    }

    override fun saveSafTreeUri(treeUri: String) {
        val prev = prefs.getString(Recording.PREF_DVR_SAF_TREE_URI)
        val normalized = WindowsRecordingStorage.parseLocalDirectoryPath(treeUri)?.toURI()?.toString() ?: treeUri
        if (!prev.isNullOrBlank() && WindowsRecordingStorage.parseLocalDirectoryPath(prev)?.toPath()?.normalize() !=
            WindowsRecordingStorage.parseLocalDirectoryPath(normalized)?.toPath()?.normalize()) {
            WindowsRecordingStorage.recordPriorRootUri(prefs, prev)
        }
        prefs.edit { putString(Recording.PREF_DVR_SAF_TREE_URI, normalized) }
    }

    override fun describeConfiguredTree(): String {
        val custom = WindowsRecordingStorage.parseLocalDirectoryPath(readConfiguredSafTreeUri())
        return (custom ?: paths.recordingsDir).absolutePath
    }

    /**
     * Retimes an existing rule-owned `SCHEDULED` recording in Room (honoring `userOverridden == 0`)
     * and re-arms its OS scheduler task (D07).
     */
    suspend fun retimeScheduledRecording(
        recordingId: String,
        newStartMs: Long,
        newEndMs: Long,
        newTitle: String,
        programUid: String,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isDvrModuleEnabled() || !WindowsTaskScheduler.isValidRecordingId(recordingId) || newEndMs <= newStartMs) {
            return@withContext false
        }
        scheduleMutex.withLock {
            val db = dbProvider()
            val dao = db.recordingDao()
            var updatedRec: Recording? = null
            db.runInWriteTransaction {
                val updatedRows = dao.updateScheduledWindow(
                    id = recordingId,
                    startTimeMs = newStartMs,
                    endTimeMs = newEndMs,
                    title = newTitle,
                    programUid = programUid,
                )
                if (updatedRows == 1) {
                    updatedRec = dao.find(recordingId)
                }
            }
            val target = updatedRec ?: return@withLock false
            if (registerWindowsTasks && isDvrModuleEnabled()) {
                DvrSchedulePlanner.scheduleWindowTasks(
                    scheduler = scheduler,
                    recordings = listOf(target),
                    allowLoopback = false,
                    wakeToRun = true,
                    deleteBeforeSchedule = true,
                )
            }
            true
        }
    }

    override fun resolvePlaybackUris(item: Recording): List<String> {
        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(item, paths, prefs)
        if (localFiles.isNotEmpty()) {
            val localUris = localFiles.map { it.toURI().toString() }
            // D-24 / D04: a NAS first part plays before the local parts; preserve slot 0 on Unreachable
            // so local continuations never shift into slot 0 during transient NAS outages.
            val nasLead = when (
                val probe = runCatching {
                    WindowsRecordingStorage.probeLeadingNasPart(
                        recording = item,
                        localParts = localFiles,
                        smbConfig = smbSecretStore.getSmbDvrConfig(),
                        probe = effectiveSmbSizeProbe,
                    )
                }.getOrElse {
                    item.smbRelativePath?.takeIf { it.isNotBlank() }?.let(WindowsRecordingStorage.LeadingNasPartResult::Unreachable)
                        ?: WindowsRecordingStorage.LeadingNasPartResult.Absent
                }
            ) {
                is WindowsRecordingStorage.LeadingNasPartResult.Present -> SmbRecordingStorage.buildSmbUriString(probe.relativePath)
                is WindowsRecordingStorage.LeadingNasPartResult.Unreachable -> SmbRecordingStorage.buildSmbUriString(probe.relativePath)
                WindowsRecordingStorage.LeadingNasPartResult.Absent -> null
            }
            return if (nasLead != null) listOf(nasLead) + localUris else localUris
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
        private const val STOP_LOCK_WAIT_MS = 10_000L
        private inline fun rejectUnless(
            condition: Boolean,
            reason: DvrScheduleErrorReason,
            limit: Int = 0,
            message: () -> String,
        ) {
            if (!condition) throw DvrScheduleRejectedException(reason, message(), limit)
        }

        internal fun peakConcurrentInWindow(
            intervals: List<Pair<Long, Long>>,
            windowStartMs: Long,
            windowEndMs: Long,
        ): Int = DvrSchedulePlanner.peakConcurrentInWindow(intervals, windowStartMs, windowEndMs)
    }
}
