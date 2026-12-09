package com.dialbird.app.reminder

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
import com.dialbird.app.R
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity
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

    const val NOTIFICATION_CHANNEL_ID = "dialbird_game_reminders"
    internal const val NOTIFICATION_ID_BASE = 2820
    private const val MAX_LATE_WINDOW_SEC = 3600L

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        return alarmManager.canScheduleExactAlarms()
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
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(reminderId, NOTIFICATION_ID_BASE)
        }
    }

    suspend fun rescheduleAll(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dao = DialbirdDatabase.getInstance(appContext).reminderDao()
        val nowSec = System.currentTimeMillis() / 1000L
        runSuspendCatching { dao.pruneExpired(nowSec - MAX_LATE_WINDOW_SEC) }
        val upcoming = runSuspendCatching { dao.getPending() }.getOrDefault(emptyList())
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
        Uri.parse(reminderDataUriString(reminderId))

    private fun buildAlarmPendingIntent(context: Context, reminder: ReminderEntity): PendingIntent {
        val intent = Intent(context, ReminderAlarmReceiver::class.java)
            .setAction(ACTION_FIRE_REMINDER)
            .setData(reminderDataUri(reminder.reminderId))
            .putExtra(EXTRA_REMINDER_ID, reminder.reminderId)
            .putExtra(EXTRA_REMINDER_CHANNEL_ID, reminder.channelId)
            .putExtra(EXTRA_REMINDER_GAME_ID, reminder.gameId)
            .putExtra(EXTRA_REMINDER_TITLE, reminder.title)
            .putExtra(EXTRA_REMINDER_SUBTITLE, reminder.subtitle)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
