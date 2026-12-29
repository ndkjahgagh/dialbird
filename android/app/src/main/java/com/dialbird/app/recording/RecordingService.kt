package com.dialbird.app.recording

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.dialbird.app.R
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

class RecordingService : Service() {
    internal class Task {
        var endMs = Long.MAX_VALUE
        @Volatile var stopped = false
        @Volatile var networkStopped = false
        @Volatile var interruption = ""
        @Volatile var capture: LiveCapture? = null
        @Volatile var linkJob: Job? = null
        @Volatile var backupJob: Job? = null
        val finalizationDone = CompletableDeferred<Unit>()
        fun stopNetwork() {
            networkStopped = true
            linkJob?.cancel()
            backupJob?.cancel()
            capture?.stop()
        }
        var deadline: Job? = null
    }

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val tasks = mutableMapOf<String, Task>()
    internal val pendingAdjacentHandoffs = mutableMapOf<String, Job>()
    internal var lastStartId: Int = -1
    internal var maxTimedOutStartId: Int = -1
    internal var timeoutStopJob: Job? = null
    internal val isTimeoutShutdown = AtomicBoolean(false)
    private val stopFinalized = AtomicBoolean(false)
    @Volatile
    internal var cachedParentalRestricted: Boolean = true

    internal fun clearPendingAdjacentHandoffs() {
        pendingAdjacentHandoffs.values.forEach { it.cancel() }
        pendingAdjacentHandoffs.clear()
    }

    internal fun hasActiveOrPendingWork(): Boolean =
        tasks.isNotEmpty() || (!isTimeoutShutdown.get() && pendingAdjacentHandoffs.isNotEmpty())

    internal fun registerPendingAdjacentHandoff(id: String) {
        pendingAdjacentHandoffs.remove(id)?.cancel()
        pendingAdjacentHandoffs[id] = scope.launch {
            delay(ADJACENT_HANDOFF_GRACE_MS)
            pendingAdjacentHandoffs.remove(id)
            stopIfIdle()
        }
    }

    internal fun stopIfIdle() {
        if (hasActiveOrPendingWork()) return
        timeoutStopJob?.cancel()
        timeoutStopJob = null
        stopForegroundAndSelfOnce(maxOf(lastStartId, maxTimedOutStartId))
    }

    internal fun stopForegroundAndSelfOnce(targetStartId: Int) {
        tryFinalizeStopOnce(
            stopFinalized = stopFinalized,
            onStopForeground = { runCatching { stopForeground(STOP_FOREGROUND_REMOVE) } },
            onStopSelf = { runCatching { stopSelfResult(targetStartId) } },
        )
    }

    internal suspend fun externalPolicy() = withContext(Dispatchers.IO) {
        val id = getSharedPreferences("dialbird_prefs", MODE_PRIVATE)
            .getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
        ExternalProfilePolicy.load(DialbirdDatabase.getInstance(this@RecordingService), id, ParentalControls(this@RecordingService))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureRecordingNotificationChannel()
        scope.launch(Dispatchers.IO) {
            StreamUrlResolver.hydrateStrictHttpsPref(this@RecordingService)
            cachedParentalRestricted = runSuspendCatching { externalPolicy().mutationRestricted }.getOrDefault(true)
        }
    }

    internal fun requestStopTask(recordingId: String) {
        scope.launch {
            val task = tasks[recordingId] ?: return@launch
            task.stopped = true
            task.stopNetwork()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val id = intent?.getStringExtra("id")
        if (!id.isNullOrBlank() && (intent?.action == RecordingScheduler.START || intent?.action == RecordingScheduler.STOP)) {
            pendingAdjacentHandoffs.remove(id)?.cancel()
        }
        if (intent?.action == RecordingScheduler.STOP) {
            val task = tasks[id]
            if (task != null) {
                scope.launch {
                    if (intent.getBooleanExtra(EXTRA_NOTIFICATION_STOP, false) &&
                        runSuspendCatching { externalPolicy().mutationRestricted }.getOrDefault(true)) return@launch
                    if (tasks[id] === task) {
                        task.stopped = true
                        task.stopNetwork()
                    }
                }
            }
            if (!hasActiveOrPendingWork()) stopSelfResult(lastStartId)
            return START_NOT_STICKY
        }
        if (id.isNullOrBlank() || intent?.action != RecordingScheduler.START) {
            if (!hasActiveOrPendingWork()) stopSelfResult(lastStartId)
            return START_NOT_STICKY
        }
        RecordingScheduler.traceStart(this, id, "service")
        val isRedelivery = flags and START_FLAG_REDELIVERY != 0
        val hasBridge = intent?.getBooleanExtra(RecordingScheduler.EXTRA_START_BRIDGE, false) == true &&
            !isRedelivery
        val fromBootRecovery = intent?.getBooleanExtra(RecordingScheduler.EXTRA_BOOT_RECOVERY, false) == true
        val isAdjacentHandoff = !isRedelivery && intent?.hasExtra(EXTRA_ADJACENT_START) == true
        // Android 12-15 requires every startForegroundService() delivery to promote via startForeground()
        // within 5 seconds, even if another overlapping recording task is already active.
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION, buildRecordingNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION, buildRecordingNotification())
            }
        } catch (_: RuntimeException) {
            if (hasBridge) RecordingScheduler.releaseStartBridgeWakeLock()
            if (isAdjacentHandoff) {
                // A rejected adjacent handoff must leave the armed exact alarm and SCHEDULED row untouched.
                RecordingScheduler.traceStart(this, id, "handoff_fgs_denied")
                if (!hasActiveOrPendingWork()) {
                    if (!stopFinalized.get()) {
                        stopForegroundAndSelfOnce(maxOf(lastStartId, maxTimedOutStartId))
                    } else {
                        runCatching { stopSelfResult(startId) }
                    }
                }
                return START_NOT_STICKY
            }
            // A scheduled/boot alarm can create this service even when FGS promotion is denied.
            if (!tasks.containsKey(id)) {
                val app = applicationContext
                scope.launch {
                    try {
                        if (fromBootRecovery) {
                            RecordingScheduler.markAfterBootAndWaitForForeground(app, id)
                        } else {
                            RecordingScheduler.finishUnavailable(
                                app,
                                id,
                                RecordingScheduler.androidLimitMessage(app),
                                RecordingDetailCodes.ANDROID_LIMIT,
                            )
                        }
                    } finally {
                        if (!hasActiveOrPendingWork()) stopSelfResult(startId)
                    }
                }
            } else if (!hasActiveOrPendingWork()) {
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }
        stopFinalized.set(false)
        isTimeoutShutdown.set(false)
        val adjacentStart = if (!isRedelivery) {
            intent?.getLongExtra(EXTRA_ADJACENT_START, -1L)?.takeIf { it >= 0L }
        } else null // Redelivery can resume the ACTIVE row after an interrupted handoff.
        beginTask(id, hasBridge, adjacentStart)
        return START_REDELIVER_INTENT
    }

    // Both alarm deliveries and local handoffs serialize on the main thread.
    private fun beginTask(id: String, hasBridge: Boolean, adjacentStart: Long?) {
        if (tasks.containsKey(id)) {
            if (hasBridge) RecordingScheduler.releaseStartBridgeWakeLock()
            return
        }
        val task = Task()
        tasks[id] = task
        running.add(id)
        scope.launch { runRecording(id, task, hasBridge, adjacentStart) }
    }

    // The next RTC wakeup can be late. While this service is still foreground, hand
    // off at the boundary after releasing the provider lease, before slow storage
    // finalization. Keep the alarm armed as a fallback. Never wait for future work.
    internal suspend fun startAdjacent(dao: RecordingDao, boundary: Long) {
        if (!scope.isActive || isTimeoutShutdown.get() || System.currentTimeMillis() < boundary) return
        val adjacent = withTimeoutOrNull(1_000L) {
            runSuspendCatching { dao.scheduledAt(boundary) }.getOrNull()
        } ?: return
        if (!scope.isActive || isTimeoutShutdown.get() || !RecordingScheduler.isDvrModuleEnabled(this)) return
        for (item in adjacent) {
            if (item.endMs <= System.currentTimeMillis() || RecordingScheduler.isAfterBoot(item) || isRunning(item.id)) continue
            RecordingScheduler.traceStart(this, item.id, "handoff", boundary)
            // A separate start ID lets Android redeliver this booking after process
            // death. Keep foreground alive briefly until AMS delivers the adjacent intent;
            // any rejected handoff leaves the armed alarm and SCHEDULED row untouched.
            val next = RecordingScheduler.service(this, RecordingScheduler.START, item.id)
                .putExtra(EXTRA_ADJACENT_START, boundary)
            registerPendingAdjacentHandoff(item.id)
            runCatching { startService(next) }.onFailure {
                pendingAdjacentHandoffs.remove(item.id)?.cancel()
                RecordingScheduler.traceStart(this, item.id, "handoff_denied", boundary)
            }
        }
    }

    private suspend fun runRecording(id: String, task: Task, hasBridge: Boolean, adjacentStart: Long?) =
        RecordingRun(this, id, task).execute(hasBridge, adjacentStart)

    override fun onTimeout(startId: Int) {
        onTimeout(startId, 0)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        isTimeoutShutdown.set(true)
        clearPendingAdjacentHandoffs()
        maxTimedOutStartId = maxOf(maxTimedOutStartId, startId)
        val msg = locStr(R.string.recordings_detail_android_timeout)
        tasks.values.forEach {
            it.deadline?.cancel()
            it.interruption = msg
            it.stopNetwork()
        }
        val pendingFinalizations = tasks.values.map { it.finalizationDone }
        if (pendingFinalizations.isEmpty()) {
            stopForegroundAndSelfOnce(maxOf(lastStartId, maxTimedOutStartId))
            return
        }
        timeoutStopJob?.cancel()
        timeoutStopJob = scope.launch {
            try {
                awaitFinalizationsWithinGrace(pendingFinalizations, ON_TIMEOUT_FINALIZE_GRACE_MS)
            } finally {
                timeoutStopJob = null
                stopForegroundAndSelfOnce(maxOf(lastStartId, maxTimedOutStartId))
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        val msg = locStr(R.string.recordings_detail_android_interrupted)
        tasks.values.forEach {
            if (it.interruption.isEmpty()) it.interruption = msg
            it.stopNetwork()
        }
        clearPendingAdjacentHandoffs()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val OPEN_LIBRARY = "com.dialbird.app.OPEN_RECORDINGS"
        internal const val EXTRA_ADJACENT_START = "dialbird.extra.ADJACENT_START"
        internal const val ADJACENT_HANDOFF_GRACE_MS = 3_000L
        internal const val EXTRA_NOTIFICATION_STOP = "notification_stop"
        internal const val NOTIFICATION = 2801
        internal const val CHANNEL = "dialbird_recordings"
        internal const val ON_TIMEOUT_FINALIZE_GRACE_MS = 3_500L
        internal const val ON_TIMEOUT_SMB_TOTAL_BUDGET_MS = 1_800L
        internal const val ON_TIMEOUT_SMB_JOB_JOIN_CAP_MS = 350L
        internal const val ON_TIMEOUT_SMB_PURGE_CAP_MS = 350L
        internal const val ON_TIMEOUT_SMB_STAT_CAP_MS = 750L
        internal const val ON_TIMEOUT_SMB_MIN_MANIFEST_BUDGET_MS = 200L
        internal const val NORMAL_SMB_JOB_JOIN_TIMEOUT_MS = 5_000L
        internal const val WAKELOCK_SAFETY_MARGIN_MS = 120_000L
        internal const val EXTERNAL_PATH_PERSIST_MAX_ATTEMPTS = 3
        internal const val EXTERNAL_PATH_PERSIST_RETRY_DELAY_MS = 100L
        internal const val EXTERNAL_PATH_PERSIST_TIMEOUT_MS = 3_000L
        internal const val FINAL_STATE_PERSIST_MAX_ATTEMPTS = 3
        internal const val FINAL_STATE_PERSIST_RETRY_DELAY_MS = 50L
        internal const val FAILOVER_MAIN_TRANSFER_TIMEOUT_MS = 2_000L
        internal const val FAILOVER_HANDOFF_TIMEOUT_MS = 5_000L
        internal const val FAILOVER_CAST_RECLAIM_TIMEOUT_MS = 7_000L
        internal const val FAILOVER_RESOLVE_TIMEOUT_MS = 8_000L
        internal const val FAILOVER_POLICY_TIMEOUT_MS = 2_000L

        internal sealed class BoundedOutcome<out T> {
            data class Completed<T>(val value: T) : BoundedOutcome<T>()
            data object TimedOut : BoundedOutcome<Nothing>()
        }

        internal class TimeoutBudget(
            private val isTimeoutShutdown: () -> Boolean,
            private val totalBudgetMs: Long = ON_TIMEOUT_SMB_TOTAL_BUDGET_MS,
            private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        ) {
            private var startedAtMs: Long = -1L

            fun remainingMs(normalTimeoutMs: Long): Long {
                if (!isTimeoutShutdown()) return normalTimeoutMs
                val now = clockMs()
                if (startedAtMs < 0L) startedAtMs = now
                val elapsed = (now - startedAtMs).coerceAtLeast(0L)
                return (totalBudgetMs - elapsed).coerceAtLeast(0L)
            }
        }

        internal fun computeWakeLockTimeoutMs(remainingDurationMs: Long): Long =
            remainingDurationMs.coerceAtLeast(0L) + WAKELOCK_SAFETY_MARGIN_MS

        internal fun tryFinalizeStopOnce(
            stopFinalized: AtomicBoolean,
            onStopForeground: () -> Unit,
            onStopSelf: () -> Unit,
        ): Boolean = tryFinalizeStopOnceImpl(stopFinalized, onStopForeground, onStopSelf)

        internal suspend fun <T> runBoundedBlocking(
            timeoutMs: Long,
            executor: ExecutorService = smbFinalizeExecutor,
            block: () -> T,
        ): BoundedOutcome<T> = runBoundedBlockingImpl(timeoutMs, executor, block)

        internal suspend fun persistPathWithRetry(
            maxAttempts: Int = EXTERNAL_PATH_PERSIST_MAX_ATTEMPTS,
            retryDelayMs: Long = EXTERNAL_PATH_PERSIST_RETRY_DELAY_MS,
            write: suspend () -> Int,
        ): Boolean = persistPathWithRetryImpl(maxAttempts, retryDelayMs, write)

        internal fun persistExternalDestinationSync(
            timeoutMs: Long = EXTERNAL_PATH_PERSIST_TIMEOUT_MS,
            maxAttempts: Int = EXTERNAL_PATH_PERSIST_MAX_ATTEMPTS,
            retryDelayMs: Long = EXTERNAL_PATH_PERSIST_RETRY_DELAY_MS,
            write: suspend () -> Int,
        ): Boolean = persistExternalDestinationSyncImpl(timeoutMs, maxAttempts, retryDelayMs, write)

        internal suspend fun persistFinalRecordingState(
            maxAttempts: Int = FINAL_STATE_PERSIST_MAX_ATTEMPTS,
            retryDelayMs: Long = FINAL_STATE_PERSIST_RETRY_DELAY_MS,
            runInTransaction: suspend (suspend () -> Unit) -> Unit,
            persistSmbPath: suspend () -> Int,
            persistSafUri: suspend () -> Int,
            persistCaptureMetadata: suspend () -> Int,
            transitionStatus: suspend () -> Int,
            requireExternalPathPersisted: Boolean,
        ): Boolean = persistFinalRecordingStateImpl(
            maxAttempts = maxAttempts,
            retryDelayMs = retryDelayMs,
            runInTransaction = runInTransaction,
            persistSmbPath = persistSmbPath,
            persistSafUri = persistSafUri,
            persistCaptureMetadata = persistCaptureMetadata,
            transitionStatus = transitionStatus,
            requireExternalPathPersisted = requireExternalPathPersisted,
        )

        internal fun <T> runBoundedFailoverStep(
            parentScope: CoroutineScope,
            dispatcher: CoroutineDispatcher,
            timeoutMs: Long,
            isCancelled: () -> Boolean,
            onJobCreated: (Job) -> Unit = {},
            onJobCleared: (Job) -> Unit = {},
            block: suspend () -> T,
        ): T? = runBoundedFailoverStepImpl(
            parentScope = parentScope,
            dispatcher = dispatcher,
            timeoutMs = timeoutMs,
            isCancelled = isCancelled,
            onJobCreated = onJobCreated,
            onJobCleared = onJobCleared,
            block = block,
        )

        internal fun rollbackRecordingQuotaBounded(
            timeoutMs: Long = FAILOVER_MAIN_TRANSFER_TIMEOUT_MS,
            dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            transferOnMain: () -> Boolean,
        ): Boolean = rollbackRecordingQuotaBoundedImpl(timeoutMs, dispatcher, transferOnMain)

        internal fun syncSecretRedactionRegistry(
            provider: SourceSecretProvider,
        ) = StreamUrlResolver.refreshConfiguredSecrets(provider)

        internal suspend fun awaitFinalizationsWithinGrace(
            finalizations: List<CompletableDeferred<Unit>>,
            graceMs: Long = ON_TIMEOUT_FINALIZE_GRACE_MS,
        ): Boolean = awaitFinalizationsWithinGraceImpl(finalizations, graceMs)

        internal val running = ConcurrentHashMap.newKeySet<String>()
        internal val activeBytes = ConcurrentHashMap<String, Long>()
        @Volatile
        private var activeInstance: RecordingService? = null

        fun isRunning(id: String): Boolean = id in running
        fun hasRunningRecordings(): Boolean = running.isNotEmpty()
        fun activeBytesWritten(id: String): Long = activeBytes[id] ?: 0L

        /**
         * Requests the live in-process [RecordingService] to stop [recordingId] on its main [scope],
         * avoiding background `Context.startService()` calls on API 26+.
         * Returns `true` when an active service instance accepted the stop for a running recording.
         */
        fun requestStop(recordingId: String): Boolean {
            if (recordingId.isBlank()) return false
            val instance = activeInstance ?: return false
            if (!isRunning(recordingId)) return false
            instance.requestStopTask(recordingId)
            return true
        }
    }
}
