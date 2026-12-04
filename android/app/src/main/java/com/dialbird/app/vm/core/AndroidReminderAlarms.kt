package com.dialbird.app.vm.core

import android.app.Application
import android.os.Build
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.reminder.ForegroundReminderCoordinator
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.reminder.ReminderScheduler

/** Production [ReminderAlarms]: delegates to Android alarm scheduler and foreground coordinator. */
class AndroidReminderAlarms(private val app: Application) : ReminderAlarms {
    override fun schedule(reminder: ReminderEntity): Boolean = ReminderScheduler.scheduleReminder(app, reminder)
    override fun cancel(reminderId: String) = ReminderScheduler.cancelReminder(app, reminderId)
    override fun postNotificationNow(reminder: ReminderEntity) =
        ReminderAlarmReceiver.postReminderNotificationNow(app, reminder)
    override fun parentRules(): ParentRules = ParentalControls(app).rules()
    override fun warnsOnInexactAlarm(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) =
        ForegroundReminderCoordinator.registerForegroundEntityHandler(handler)
    override fun registerForegroundHandler(handler: ((String) -> Boolean)?) =
        ForegroundReminderCoordinator.registerForegroundHandler(handler)
    override var activeBannerReminderId: String?
        get() = ForegroundReminderCoordinator.activeBannerReminderId
        set(value) { ForegroundReminderCoordinator.activeBannerReminderId = value }
}
