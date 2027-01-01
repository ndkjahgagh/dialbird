package com.dialbird.app.recording

import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dialbird.app.data.config.runSuspendCatching
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Expedited WorkManager follow-up worker for durable DVR alarm reconciliation (D05).
 *
 * Enqueued when [RecordingAlarmReceiver] times out (8.5 s `goAsync()` budget) or encounters a
 * transient Room/IO failure during boot, package upgrade, clock/timezone change, or exact-alarm
 * permission changes, and when foreground [RecordingScheduler.reconcile] throws.
 */
class RecordingReconcileWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!RecordingScheduler.isDvrModuleEnabled(applicationContext)) {
            RecordingScheduler.clearNeedsRecordingReconcile(applicationContext)
            return@withContext Result.success()
        }
        val systemAction = inputData.getString(EXTRA_SYSTEM_ACTION)?.takeIf { it.isNotBlank() }
            ?: RecordingScheduler.readPendingReconcileAction(applicationContext)
        val deferredRound = inputData.getInt(EXTRA_DEFERRED_ROUND, 0)
        runSuspendCatching {
            val allReconciled = RecordingScheduler.reconcile(applicationContext, systemAction = systemAction)
            if (allReconciled) {
                Result.success()
            } else {
                // D05: Retain pending recovery marker whenever ANY booking failed to arm its alarm.
                RecordingScheduler.markNeedsRecordingReconcile(applicationContext, systemAction)
                handleIncompleteRetry(systemAction, deferredRound)
            }
        }.getOrElse {
            RecordingScheduler.markNeedsRecordingReconcile(applicationContext, systemAction)
            handleIncompleteRetry(systemAction, deferredRound)
        }
    }

    private fun handleIncompleteRetry(systemAction: String?, deferredRound: Int): Result {
        if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
            return Result.retry()
        }
        if (deferredRound < MAX_DEFERRED_ROUNDS) {
            enqueueDelayedBackoff(applicationContext, systemAction, deferredRound + 1)
        }
        // Return success after scheduling the capped delayed follow-up so the reconcile marker stays set
        // without terminating WorkManager permanently on transient OEM/alarm errors.
        return Result.success()
    }

    companion object {
        const val UNIQUE_RECONCILE_WORK_NAME = "dialbird_recording_reconcile"
        const val UNIQUE_DELAYED_RECONCILE_WORK_NAME = "dialbird_recording_reconcile_deferred"
        const val EXTRA_SYSTEM_ACTION = "extra_system_action"
        const val EXTRA_DEFERRED_ROUND = "extra_deferred_round"
        internal const val MAX_RETRY_ATTEMPTS = 4
        internal const val MAX_DEFERRED_ROUNDS = 8
        internal const val DEFERRED_BACKOFF_MINUTES = 15L

        internal fun shouldUseExpeditedReconcile(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
            sdkInt >= Build.VERSION_CODES.S

        internal fun enqueueDelayedBackoff(
            context: Context,
            systemAction: String? = null,
            deferredRound: Int = 1,
        ) {
            val appContext = context.applicationContext
            RecordingScheduler.markNeedsRecordingReconcile(appContext, systemAction)
            val request = OneTimeWorkRequestBuilder<RecordingReconcileWorker>()
                .setInitialDelay(DEFERRED_BACKOFF_MINUTES, TimeUnit.MINUTES)
                .setInputData(
                    workDataOf(
                        EXTRA_SYSTEM_ACTION to systemAction.orEmpty(),
                        EXTRA_DEFERRED_ROUND to deferredRound,
                    ),
                )
                .build()
            runCatching {
                WorkManager.getInstance(appContext).enqueueUniqueWork(
                    UNIQUE_DELAYED_RECONCILE_WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    request,
                )
            }
        }

        fun enqueue(context: Context, systemAction: String? = null) {
            val appContext = context.applicationContext
            RecordingScheduler.markNeedsRecordingReconcile(appContext, systemAction)
            val request = OneTimeWorkRequestBuilder<RecordingReconcileWorker>()
                .apply {
                    if (!systemAction.isNullOrBlank()) {
                        setInputData(workDataOf(EXTRA_SYSTEM_ACTION to systemAction))
                    }
                    if (shouldUseExpeditedReconcile()) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                .build()
            runCatching {
                WorkManager.getInstance(appContext).enqueueUniqueWork(
                    UNIQUE_RECONCILE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            }
        }
    }
}
