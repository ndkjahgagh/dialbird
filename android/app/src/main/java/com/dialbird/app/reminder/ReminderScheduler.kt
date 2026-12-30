package com.dialbird.app.reminder

import androidx.core.content.edit
import androidx.core.net.toUri
import com.dialbird.app.data.config.runSuspendCatching
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dialbird.app.R
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.i18n.AppLocaleContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object ForegroundReminderCoordinator {
    @Volatile var activeBannerReminderId: String? = null
    @Volatile private var foregroundHandler: ((String) -> Boolean)? = null
    @Volatile private var foregroundEntityHandler: ((ReminderEntity) -> Boolean)? = null

    fun registerForegroundHandler(handler: ((String) -> Boolean)?) {
        foregroundHandler = handler
        if (handler == null) foregroundEntityHandler = null
    }

    fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) {
        foregroundEntityHandler = handler
    }

    fun tryHandleInForeground(reminder: ReminderEntity): Boolean {
        if (reminder.reminderId.isBlank()) return false
        if (activeBannerReminderId == reminder.reminderId) return true
        val entityHandler = foregroundEntityHandler
        if (entityHandler != null) {
            return runCatching { entityHandler.invoke(reminder) }.getOrDefault(false)
        }
        return tryHandleInForeground(reminder.reminderId)
    }

    fun tryHandleInForeground(reminderId: String): Boolean {
        if (reminderId.isBlank()) return false
        if (activeBannerReminderId == reminderId) return true
        return runCatching { foregroundHandler?.invoke(reminderId) == true }.getOrDefault(false)
    }
}

object ReminderScheduler {
    const val ACTION_FIRE_REMINDER = "com.dialbird.app.action.FIRE_REMINDER"
    const val ACTION_WATCH_REMINDER = "com.dialbird.app.action.WATCH_REMINDER"

    const val EXTRA_REMINDER_ID = "extra_reminder_id"
    const val EXTRA_REMINDER_CHANNEL_ID = "extra_reminder_channel_id"
    const val EXTRA_REMINDER_GAME_ID = "extra_reminder_game_id"
    const val EXTRA_REMINDER_TITLE = "extra_reminder_title"
    const val EXTRA_REMINDER_SUBTITLE = "extra_reminder_subtitle"
    const val EXTRA_REMINDER_TRIGGER_EPOCH_SEC = "extra_reminder_trigger_epoch_sec"

    const val NOTIFICATION_CHANNEL_ID = "dialbird_game_reminders"
    internal const val NOTIFICATION_ID_BASE = 2820
    internal const val UNIQUE_RESCHEDULE_WORK_NAME = "dialbird_reminder_reschedule"
    internal val DELIVERY_WORK_POLICY: ExistingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE
    internal const val PREFS_NAME = "dialbird_prefs"
    internal const val PREF_REMINDER_OWNER_PREFIX = "reminder_owner_profile_"
    internal const val MAX_LATE_WINDOW_SEC = 3600L

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    internal fun recordReminderOwnerProfile(context: Context, reminderId: String, profileId: String) {
        if (reminderId.isBlank()) return
        val effectiveProfileId = profileId.trim().ifEmpty { UserProfileEntity.DEFAULT_ID }
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit { putString(PREF_REMINDER_OWNER_PREFIX + reminderId, effectiveProfileId) }
        }
    }

    internal fun readReminderOwnerProfile(context: Context, reminderId: String): String {
        if (reminderId.isBlank()) return UserProfileEntity.DEFAULT_ID
        return runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_REMINDER_OWNER_PREFIX + reminderId, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: UserProfileEntity.DEFAULT_ID
        }.getOrDefault(UserProfileEntity.DEFAULT_ID)
    }

    internal fun clearReminderOwnerProfile(context: Context, reminderId: String) {
        if (reminderId.isBlank()) return
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit { remove(PREF_REMINDER_OWNER_PREFIX + reminderId) }
        }
    }

    internal fun shouldUseExpeditedReschedule(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.S

    internal fun enqueueDelivery(context: Context, id: String) {
        // D05: Use APPEND_OR_REPLACE so concurrent or rescheduled deliveries for a reminder
        // are not silently dropped while an earlier run is finishing or retrying.
        val request = OneTimeWorkRequestBuilder<ReminderDeliveryWorker>()
            .setInputData(androidx.work.workDataOf(EXTRA_REMINDER_ID to id))
            .apply {
                if (shouldUseExpeditedReschedule()) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("dialbird_reminder_delivery_$id", DELIVERY_WORK_POLICY, request)
    }

    fun enqueueReschedule(context: Context) {
        val request = OneTimeWorkRequestBuilder<ReminderRescheduleWorker>()
            .apply {
                if (shouldUseExpeditedReschedule()) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .build()
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_RESCHEDULE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }

    internal fun cancelReminderNotification(context: Context, reminderId: String) {
        if (reminderId.isBlank()) return
        runCatching {
            androidx.core.app.NotificationManagerCompat.from(context)
                .cancel(reminderId, NOTIFICATION_ID_BASE)
        }
    }

    @SuppressLint("ScheduleExactAlarm")
    fun scheduleReminder(context: Context, reminder: ReminderEntity): Boolean {
        if (reminder.fired || reminder.reminderId.isBlank()) {
            cancelReminder(context, reminder.reminderId)
            return true
        }
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        val nowMs = System.currentTimeMillis()
        val triggerAtMs = reminder.triggerEpochSec * 1000L
        if (triggerAtMs < nowMs - MAX_LATE_WINDOW_SEC * 1000L) {
            cancelReminder(context, reminder.reminderId)
            return true
        }
        if (triggerAtMs > nowMs) {
            // D06: Dismiss any stale delivered tray notification when rescheduling a future occurrence.
            cancelReminderNotification(context, reminder.reminderId)
        }
        val effectiveTriggerMs = maxOf(triggerAtMs, nowMs + 1_000L)
        val pendingIntent = buildAlarmPendingIntent(context, reminder)
        return try {
            if (canScheduleExactAlarms(context)) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    effectiveTriggerMs,
                    pendingIntent,
                )
                true
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    effectiveTriggerMs,
                    pendingIntent,
                )
                false
            }
        } catch (_: SecurityException) {
            runCatching {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    effectiveTriggerMs,
                    pendingIntent,
                )
            }
            false
        }
    }

    fun cancelReminder(context: Context, reminderId: String) {
        if (reminderId.isBlank()) return
        clearReminderOwnerProfile(context, reminderId)
        val existing = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ReminderAlarmReceiver::class.java)
                .setAction(ACTION_FIRE_REMINDER)
                .setData(reminderDataUri(reminderId)),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) {
            runCatching {
                context.getSystemService(AlarmManager::class.java)?.cancel(existing)
                existing.cancel()
            }
        }
        cancelReminderNotification(context, reminderId)
    }

    suspend fun rescheduleAll(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dao = DialbirdDatabase.getInstance(appContext).reminderDao()
        val nowSec = System.currentTimeMillis() / 1000L
        runSuspendCatching { dao.pruneExpired(nowSec - MAX_LATE_WINDOW_SEC) }
        val upcoming = dao.getPending()
        val activeIds = upcoming.mapTo(HashSet()) { it.reminderId }
        runCatching {
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val staleKeys = prefs.all.keys.filter { key ->
                key.startsWith(PREF_REMINDER_OWNER_PREFIX) &&
                    key.removePrefix(PREF_REMINDER_OWNER_PREFIX) !in activeIds
            }
            if (staleKeys.isNotEmpty()) {
                prefs.edit { staleKeys.forEach { key -> remove(key) } }
            }
        }
        for (reminder in upcoming) {
            if (!reminder.fired && reminder.triggerEpochSec >= nowSec - MAX_LATE_WINDOW_SEC) {
                scheduleReminder(appContext, reminder)
            }
        }
    }

    fun ensureNotificationChannel(context: Context) {
        val localized = AppLocaleContext.wrap(context)
        localized.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                localized.getString(R.string.notif_reminder_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = localized.getString(R.string.notif_reminder_channel_desc)
            }
        )
    }

    internal fun reminderDataUriString(reminderId: String): String {
        val encoded = java.net.URLEncoder.encode(reminderId, "UTF-8").replace("+", "%20")
        return "dialbird-reminder:$encoded"
    }

    internal fun reminderDataUri(reminderId: String): Uri =
        reminderDataUriString(reminderId).toUri()

    private fun buildAlarmPendingIntent(context: Context, reminder: ReminderEntity): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java)
            .setAction(ACTION_FIRE_REMINDER)
            .setData(reminderDataUri(reminder.reminderId))
            .putExtra(EXTRA_REMINDER_ID, reminder.reminderId)
            .putExtra(EXTRA_REMINDER_CHANNEL_ID, reminder.channelId)
            .putExtra(EXTRA_REMINDER_GAME_ID, reminder.gameId)
            .putExtra(EXTRA_REMINDER_TITLE, reminder.title)
            .putExtra(EXTRA_REMINDER_SUBTITLE, reminder.subtitle)
            .putExtra(EXTRA_REMINDER_TRIGGER_EPOCH_SEC, reminder.triggerEpochSec)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class ReminderDeliveryWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(ReminderScheduler.EXTRA_REMINDER_ID) ?: return@withContext Result.failure()
        runSuspendCatching {
            val prefs = applicationContext.getSharedPreferences(ReminderScheduler.PREFS_NAME, Context.MODE_PRIVATE)
            if (ReminderAlarmReceiver.isIptvLiveModuleEnabled(prefs)) {
                ReminderAlarmReceiver.handleReminderFired(applicationContext, id)
            }
            Result.success()
        }.getOrElse {
            // Intentional deletions are evaluated successfully. Only failed I/O retries.
            if (runAttemptCount < 6) Result.retry() else Result.failure()
        }
    }
}

class ReminderRescheduleWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences(ReminderScheduler.PREFS_NAME, Context.MODE_PRIVATE)
        if (!ReminderAlarmReceiver.isIptvLiveModuleEnabled(prefs)) {
            return Result.success()
        }
        return runSuspendCatching {
            ReminderScheduler.rescheduleAll(applicationContext)
            Result.success()
        }.getOrElse {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
