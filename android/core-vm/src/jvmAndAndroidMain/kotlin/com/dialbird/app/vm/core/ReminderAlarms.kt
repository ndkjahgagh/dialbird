package com.dialbird.app.vm.core

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity

/**
 * Port over the platform alarm & notification mechanics used by [com.dialbird.app.vm.ReminderController].
 */
interface ReminderAlarms {
    /** True when an exact alarm was scheduled. */
    fun schedule(reminder: ReminderEntity): Boolean
    fun cancel(reminderId: String)
    fun postNotificationNow(reminder: ReminderEntity)
    fun parentRules(): ParentRules
    /** True on Android 12+ (API 31+) where inexact reminders warrant a one-time permission prompt. */
    fun warnsOnInexactAlarm(): Boolean = false

    fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?)
    fun registerForegroundHandler(handler: ((String) -> Boolean)?)
    var activeBannerReminderId: String?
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
