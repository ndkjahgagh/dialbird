package com.dialbird.app.vm.core

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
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
