package com.dialbird.app.vm.core

import android.app.Application
import android.content.Context
import android.os.Build
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.reminder.ForegroundReminderCoordinator
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.vm.ProfileController

/** Production [ReminderAlarms]: delegates to Android alarm scheduler and foreground coordinator. */
class AndroidReminderAlarms(private val app: Application) : ReminderAlarms {
    override fun schedule(reminder: ReminderEntity): Boolean {
        val ownerProfileId = runCatching {
            app.getSharedPreferences(ReminderScheduler.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: UserProfileEntity.DEFAULT_ID
        }.getOrDefault(UserProfileEntity.DEFAULT_ID)
        ReminderScheduler.recordReminderOwnerProfile(app, reminder.reminderId, ownerProfileId)
        return ReminderScheduler.scheduleReminder(app, reminder)
    }
    override fun cancel(reminderId: String) = ReminderScheduler.cancelReminder(app, reminderId)
    override fun postNotificationNow(reminder: ReminderEntity): Boolean =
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
