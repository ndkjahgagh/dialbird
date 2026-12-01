package com.dialbird.app.vm.core

import android.app.Application
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.reminder.ForegroundReminderCoordinator
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.reminder.ReminderScheduler

/**
 * Port over the Android statics the reminder domain touches (AlarmManager scheduling,
 * immediate notifications, parental rules and the process-wide foreground coordinator),
 * so [com.dialbird.app.vm.ReminderController] can be unit-tested on the JVM.
 */
interface ReminderAlarms {
    /** ReminderScheduler.scheduleReminder; true when an exact alarm was scheduled. */
    fun schedule(reminder: ReminderEntity): Boolean
    fun cancel(reminderId: String)
    fun postNotificationNow(reminder: ReminderEntity)
    fun parentRules(): ParentRules

    fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?)
    fun registerForegroundHandler(handler: ((String) -> Boolean)?)
    var activeBannerReminderId: String?
}

/** Production [ReminderAlarms]: delegates to the existing statics unchanged. */
class AndroidReminderAlarms(private val app: Application) : ReminderAlarms {
    override fun schedule(reminder: ReminderEntity): Boolean = ReminderScheduler.scheduleReminder(app, reminder)
    override fun cancel(reminderId: String) = ReminderScheduler.cancelReminder(app, reminderId)
    override fun postNotificationNow(reminder: ReminderEntity) =
        ReminderAlarmReceiver.postReminderNotificationNow(app, reminder)
    override fun parentRules(): ParentRules = ParentalControls(app).rules()

    override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) =
        ForegroundReminderCoordinator.registerForegroundEntityHandler(handler)
    override fun registerForegroundHandler(handler: ((String) -> Boolean)?) =
        ForegroundReminderCoordinator.registerForegroundHandler(handler)
    override var activeBannerReminderId: String?
        get() = ForegroundReminderCoordinator.activeBannerReminderId
        set(value) { ForegroundReminderCoordinator.activeBannerReminderId = value }
}

/** Thin data port over the Room DAOs the reminder domain uses. */
interface ReminderStore {
    suspend fun pruneExpired(cutoffSec: Long)
    suspend fun getById(reminderId: String): ReminderEntity?
    suspend fun upsert(reminder: ReminderEntity)
    suspend fun markFired(reminderId: String)
    suspend fun deleteById(reminderId: String)
    suspend fun channelById(channelId: String): ChannelEntity?
    suspend fun customGroupFor(channelId: String): String?
}

/** Production [ReminderStore] over [DialbirdDatabase]. */
class RoomReminderStore(private val db: DialbirdDatabase) : ReminderStore {
    override suspend fun pruneExpired(cutoffSec: Long) = db.reminderDao().pruneExpired(cutoffSec)
    override suspend fun getById(reminderId: String): ReminderEntity? = db.reminderDao().getById(reminderId)
    override suspend fun upsert(reminder: ReminderEntity) = db.reminderDao().upsert(reminder)
    override suspend fun markFired(reminderId: String) = db.reminderDao().markFired(reminderId)
    override suspend fun deleteById(reminderId: String) = db.reminderDao().deleteById(reminderId)
    override suspend fun channelById(channelId: String): ChannelEntity? = db.channelDao().getById(channelId)
    override suspend fun customGroupFor(channelId: String): String? = db.channelPrefDao().getById(channelId)?.customGroup
}
