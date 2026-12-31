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
        runSuspendCatching {
            val allReconciled = RecordingScheduler.reconcile(applicationContext, systemAction = systemAction)
            if (allReconciled) {
                Result.success()
            } else {
                // D05: Retain pending recovery marker whenever ANY booking failed to arm its alarm.
                RecordingScheduler.markNeedsRecordingReconcile(applicationContext, systemAction)
                if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
            }
        }.getOrElse {
            RecordingScheduler.markNeedsRecordingReconcile(applicationContext, systemAction)
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val UNIQUE_RECONCILE_WORK_NAME = "dialbird_recording_reconcile"
        const val EXTRA_SYSTEM_ACTION = "extra_system_action"
        internal const val MAX_RETRY_ATTEMPTS = 4

        internal fun shouldUseExpeditedReconcile(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
            sdkInt >= Build.VERSION_CODES.S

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
