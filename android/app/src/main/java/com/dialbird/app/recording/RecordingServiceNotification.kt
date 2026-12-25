package com.dialbird.app.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.reminder.ReminderAlarmReceiver

internal fun RecordingService.locStr(@StringRes id: Int, vararg args: Any): String {
    val wrapped = AppLocaleContext.wrap(this)
    return if (args.isEmpty()) wrapped.getString(id) else wrapped.getString(id, *args)
}

internal fun RecordingService.ensureRecordingNotificationChannel() {
    val localized = AppLocaleContext.wrap(this)
    localized.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
        NotificationChannel(
            RecordingService.CHANNEL,
            localized.getString(R.string.notif_recording_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ),
    )
}

internal fun RecordingService.buildRecordingNotification(): Notification {
    ensureRecordingNotificationChannel()
    val localized = AppLocaleContext.wrap(this)
    val open = PendingIntent.getActivity(
        this,
        1,
        Intent(this, MainActivity::class.java)
            .setAction(RecordingService.OPEN_LIBRARY)
            .putExtra(
                ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN,
                ReminderAlarmReceiver.internalIntentToken(this),
            )
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val builder = NotificationCompat.Builder(localized, RecordingService.CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_dialbird)
        .setContentTitle(localized.getString(R.string.notif_recording_title, localized.getString(R.string.app_name)))
        .setContentText(localized.getString(R.string.notif_recording_body))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(open)
    if (tasks.size == 1 && !cachedParentalRestricted) {
        val id = tasks.keys.first()
        val stop = PendingIntent.getService(
            this,
            0,
            RecordingScheduler.service(this, RecordingScheduler.STOP, id)
                .putExtra(RecordingService.EXTRA_NOTIFICATION_STOP, true)
                .setData("dialbird-recording:$id".toUri()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        builder.addAction(0, localized.getString(R.string.player_stop_recording), stop)
    }
    return builder.build()
}

internal fun RecordingService.postLowStorageWarningNotification(item: Recording) {
    runCatching {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr != null && mgr.areNotificationsEnabled()) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    RecordingScheduler.RESUME_CHANNEL,
                    locStr(R.string.notif_interrupted_recordings_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
            val titleText = if (cachedParentalRestricted) {
                locStr(R.string.app_name)
            } else {
                item.title.ifBlank { item.channelTitle }
            }
            mgr.notify(
                "low_storage_${item.id}",
                RecordingScheduler.RESUME_HINT + 2,
                NotificationCompat.Builder(this, RecordingScheduler.RESUME_CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_dialbird)
                    .setContentTitle(titleText)
                    .setContentText(locStr(R.string.recordings_capture_low_storage))
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }
}
