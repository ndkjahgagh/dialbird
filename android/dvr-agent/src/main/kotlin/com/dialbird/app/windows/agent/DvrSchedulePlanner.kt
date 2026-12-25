package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao
import com.dialbird.app.recording.forSource
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unified DVR scheduling core shared by [WindowsRecordingScheduler] and [LanDvrCompanionServer]
 * (`CompanionScheduleHandler`).
 *
 * Centralizes:
 * - Concurrency peak calculation ([peakConcurrentInWindow]).
 * - Padded window computation ([computePaddedWindow]).
 * - Process-wide in-progress scheduling gate ([withScheduleInProgress] / [isScheduleInProgress]) so
 *   the daemon poll loop never claims an immediate `SCHEDULED` row before OS task registration finishes.
 * - D-52 window-bounded OS task scheduling and rollback ([scheduleWindowTasksWithRollback],
 *   [rearmOriginalWindowTasks]).
 * - D-46 immediate capture launch with direct agent fallback and trigger-launch grace wait
 *   ([startDueRecordingNow], [awaitTriggerLaunchedCapture], [ensureImmediateCaptureStarted]).
 * - Safe DB trim rollback ([rollbackModifiedAndDeletedTrims]).
 */
object DvrSchedulePlanner {
    const val DEFAULT_DUE_START_GRACE_MS = 2_000L
    const val IMMEDIATE_START_HORIZON_MS = 5_000L

    data class PaddedWindow(
        val startMs: Long,
        val endMs: Long,
        val prePaddingMinutes: Int,
        val postPaddingMinutes: Int,
    )

    data class ClampedTrimWindow(
        val startMs: Long,
        val endMs: Long,
        val prePaddingMinutes: Int,
        val postPaddingMinutes: Int,
    ) {
        val isEmpty: Boolean get() = endMs <= startMs
    }

    data class ResolvedProviderQuota(
        val accountKey: String,
        val accountLimit: Int,
        val sourceToAccountGroups: Map<String, String>,
    )

    enum class OverlapConflictKind {
        CHANNEL_OVERLAP,
        PROVIDER_QUOTA_EXCEEDED,
        DEVICE_LIMIT_EXCEEDED,
    }

    data class ScheduledWindowTaskRollback(
        val succeeded: List<Recording>,
        val error: Throwable?,
    )

    private val inProgressScheduleCounts = ConcurrentHashMap<String, AtomicInteger>()

    fun beginScheduleInProgress(recordingId: String) {
        inProgressScheduleCounts.compute(recordingId) { _, existing ->
            (existing ?: AtomicInteger(0)).apply { incrementAndGet() }
        }
    }

    fun endScheduleInProgress(recordingId: String) {
        inProgressScheduleCounts.computeIfPresent(recordingId) { _, counter ->
            if (counter.decrementAndGet() <= 0) null else counter
        }
    }

    fun isScheduleInProgress(recordingId: String): Boolean {
        val counter = inProgressScheduleCounts[recordingId] ?: return false
        return counter.get() > 0
    }

    inline fun <T> withScheduleInProgress(recordingId: String, block: () -> T): T {
        beginScheduleInProgress(recordingId)
        try {
            return block()
        } finally {
            endScheduleInProgress(recordingId)
        }
    }

    /**
     * Computes padded `[startMs, endMs]` clamped by [DvrPaddingPolicy], or returns `null` when
     * the padded window has already ended (`rawPaddedEnd <= maxOf(nowMs, effectiveStart)`).
     */
    fun computePaddedWindow(
        startMs: Long,
        endMs: Long,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        nowMs: Long,
    ): PaddedWindow? {
        val pre = DvrPaddingPolicy.clampPre(prePaddingMinutes)
        val post = DvrPaddingPolicy.clampPost(postPaddingMinutes)
        val effectiveStart = if (pre > 0 && startMs > nowMs) {
            maxOf(nowMs, startMs - pre * 60_000L)
        } else {
            startMs.coerceAtLeast(nowMs)
        }
        val actualPre = if (startMs > effectiveStart) {
            ((startMs - effectiveStart) / 60_000L).toInt().coerceIn(0, pre)
        } else {
            0
        }
        val rawPaddedEnd = endMs + post * 60_000L
        if (rawPaddedEnd <= maxOf(nowMs, effectiveStart)) {
            return null
        }
        val effectiveEnd = maxOf(rawPaddedEnd, effectiveStart + 60_000L)
        return PaddedWindow(
            startMs = effectiveStart,
            endMs = effectiveEnd,
            prePaddingMinutes = actualPre,
            postPaddingMinutes = post,
        )
    }

    fun peakConcurrentInWindow(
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

    /**
     * Clamps a neighbor-recording padding trim request to narrow (never widen) [target]'s scheduled
     * window and padding minutes. Shared by [WindowsRecordingScheduler] and [CompanionScheduleHandler].
     */
    fun computeClampedTrimWindow(
        target: Recording,
        trimStart: Boolean,
        trimEnd: Boolean,
        requestedStartMs: Long,
        requestedEndMs: Long,
        requestedPrePaddingMinutes: Int,
        requestedPostPaddingMinutes: Int,
    ): ClampedTrimWindow {
        val effStart = if (trimStart) maxOf(target.startMs, requestedStartMs) else target.startMs
        val effEnd = if (trimEnd) minOf(target.endMs, requestedEndMs) else target.endMs
        val effPre = if (trimStart) {
            DvrPaddingPolicy.clampPre(minOf(target.prePaddingMinutes, requestedPrePaddingMinutes))
        } else {
            target.prePaddingMinutes
        }
        val effPost = if (trimEnd) {
            DvrPaddingPolicy.clampPost(minOf(target.postPaddingMinutes, requestedPostPaddingMinutes))
        } else {
            target.postPaddingMinutes
        }
        return ClampedTrimWindow(
            startMs = effStart,
            endMs = effEnd,
            prePaddingMinutes = effPre,
            postPaddingMinutes = effPost,
        )
    }

    /**
     * Groups enabled playlist sources by shared provider account credentials and resolves the
     * concurrent-stream quota for [sourceId].
     */
    fun resolveProviderQuota(
        sourceId: String,
        enabledSources: List<PlaylistSourceEntity>,
        secretLoader: (String) -> SourceSecrets,
    ): ResolvedProviderQuota {
        val groups = MultiViewBudgetPolicy.groupAccounts(enabledSources, secretLoader)
        val (account, accountLimit) = ProviderQuota.forSource(sourceId, enabledSources, groups)
        return ResolvedProviderQuota(
            accountKey = account,
            accountLimit = accountLimit,
            sourceToAccountGroups = groups,
        )
    }

    /**
     * Checks whether scheduling [candidateRecordingId] on [candidateChannelId] for
     * `[windowStartMs, windowEndMs]` violates same-channel overlap, per-provider account connection
     * quota, or device-wide concurrent recording limit against [pendingRecordings].
     */
    fun detectOverlapConflict(
        pendingRecordings: List<Recording>,
        candidateRecordingId: String,
        candidateChannelId: String,
        windowStartMs: Long,
        windowEndMs: Long,
        quota: ResolvedProviderQuota,
        deviceLimit: Int = ProviderQuota.DEVICE_LIMIT,
    ): OverlapConflictKind? {
        val overlappingAny = pendingRecordings.filter {
            it.id != candidateRecordingId && it.startMs < windowEndMs && windowStartMs < it.endMs
        }
        if (overlappingAny.any { it.channelId == candidateChannelId }) {
            return OverlapConflictKind.CHANNEL_OVERLAP
        }
        val accountIntervals = overlappingAny
            .filter { (quota.sourceToAccountGroups[it.sourceId] ?: it.sourceId) == quota.accountKey }
            .map { it.startMs to it.endMs }
        if (peakConcurrentInWindow(accountIntervals, windowStartMs, windowEndMs) >= quota.accountLimit) {
            return OverlapConflictKind.PROVIDER_QUOTA_EXCEEDED
        }
        val deviceIntervals = overlappingAny.map { it.startMs to it.endMs }
        if (peakConcurrentInWindow(deviceIntervals, windowStartMs, windowEndMs) >= deviceLimit) {
            return OverlapConflictKind.DEVICE_LIMIT_EXCEEDED
        }
        return null
    }

    /**
     * Registers D-52 window-bounded OS tasks (`scheduleRecordingWindowTask` with `endEpochMs`) for
     * each recording in [recordings]. If [deleteBeforeSchedule] is true, removes any prior OS task
     * before re-registering (required for start-time updates on schedulers that check existing tasks).
     */
    fun scheduleWindowTasks(
        scheduler: DesktopDvrScheduler,
        recordings: List<Recording>,
        allowLoopback: Boolean = false,
        wakeToRun: Boolean = true,
        deleteBeforeSchedule: Boolean = false,
    ): ScheduledWindowTaskRollback {
        val succeeded = ArrayList<Recording>(recordings.size)
        val err = runCatching {
            for (rec in recordings) {
                if (deleteBeforeSchedule) {
                    scheduler.deleteRecordingTask(rec.id)
                }
                scheduler.scheduleRecordingWindowTask(
                    recordingId = rec.id,
                    startEpochMs = rec.startMs,
                    endEpochMs = rec.endMs,
                    wakeToRun = wakeToRun,
                    allowLoopback = allowLoopback,
                ).getOrThrow()
                succeeded.add(rec)
            }
        }.exceptionOrNull()
        return ScheduledWindowTaskRollback(succeeded = succeeded, error = err)
    }

    /**
     * Re-arms OS tasks for previously modified recordings using D-52 `scheduleRecordingWindowTask`
     * with their original `[startMs, endMs]`.
     */
    fun rearmOriginalWindowTasks(
        scheduler: DesktopDvrScheduler,
        originals: List<Recording>,
        allowLoopback: Boolean = false,
        wakeToRun: Boolean = true,
        deleteBeforeRearm: Boolean = false,
    ) {
        for (orig in originals) {
            runCatching {
                if (deleteBeforeRearm) {
                    scheduler.deleteRecordingTask(orig.id)
                }
                scheduler.scheduleRecordingWindowTask(
                    recordingId = orig.id,
                    startEpochMs = orig.startMs,
                    endEpochMs = orig.endMs,
                    wakeToRun = wakeToRun,
                    allowLoopback = allowLoopback,
                )
            }
        }
    }

    /**
     * D-46: runs the recording's OS task immediately; when the OS scheduler refuses (`/Run` failure),
     * launches the DVR agent directly out-of-process. Returns false only when neither starts capture.
     */
    fun startDueRecordingNow(
        paths: WindowsPlatformPaths,
        scheduler: DesktopDvrScheduler,
        recordingId: String,
        outOfProcessRecordingLauncher: ((String) -> Boolean)? = null,
    ): Boolean {
        val runRes = runCatching { scheduler.runTaskNow(scheduler.recordingTaskName(recordingId)) }
            .getOrElse { Result.failure(it) }
        if (runRes.isSuccess) return true
        System.err.println(
            "DVR scheduler could not run task for recording $recordingId " +
                "(${runRes.exceptionOrNull()?.javaClass?.simpleName}); launching the DVR agent directly.",
        )
        val launcher = outOfProcessRecordingLauncher
            ?: { id: String -> DesktopDvrAgentLauncher.launchRecording(paths, scheduler, id) }
        return runCatching { launcher(recordingId) }.getOrDefault(false)
    }

    /**
     * D-46: when neither `/Run` nor direct agent launch started the capture, waits up to
     * [dueStartGraceMs] for the task's own near-immediate trigger to claim the DB row or hold the
     * per-recording lock.
     */
    suspend fun awaitTriggerLaunchedCapture(
        paths: WindowsPlatformPaths,
        dao: RecordingDao,
        recordingId: String,
        dueStartGraceMs: Long = DEFAULT_DUE_START_GRACE_MS,
    ): Boolean {
        val deadline = System.currentTimeMillis() + dueStartGraceMs.coerceAtLeast(0L)
        while (true) {
            val current = runSuspendCatching { dao.find(recordingId) }.getOrNull()
            if (current != null && current.status != Recording.SCHEDULED) return true
            if (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(minOf(250L, (deadline - System.currentTimeMillis()).coerceAtLeast(1L)))
        }
    }

    suspend fun ensureImmediateCaptureStarted(
        paths: WindowsPlatformPaths,
        scheduler: DesktopDvrScheduler,
        dao: RecordingDao,
        recordingId: String,
        outOfProcessRecordingLauncher: ((String) -> Boolean)? = null,
        dueStartGraceMs: Long = DEFAULT_DUE_START_GRACE_MS,
    ): Boolean {
        if (startDueRecordingNow(paths, scheduler, recordingId, outOfProcessRecordingLauncher)) {
            return true
        }
        return awaitTriggerLaunchedCapture(paths, dao, recordingId, dueStartGraceMs)
    }

    /**
     * Restores trimmed and trim-deleted neighboring rows inside an active DB write transaction.
     * `updateScheduledWindow` only updates rows still in `SCHEDULED` state so concurrently claimed
     * captures are never overwritten.
     */
    suspend fun rollbackModifiedAndDeletedTrims(
        dao: RecordingDao,
        modifiedOriginalRows: List<Recording>,
        deletedTrimRows: List<Recording> = emptyList(),
    ) {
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
            if (dao.find(delRow.id) == null) {
                dao.upsert(delRow)
            }
        }
    }
}
