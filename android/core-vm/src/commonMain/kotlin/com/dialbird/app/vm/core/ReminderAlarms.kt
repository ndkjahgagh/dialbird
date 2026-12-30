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
    suspend fun scheduleConfirmed(reminder: ReminderEntity): Boolean = schedule(reminder)
    suspend fun postNotificationConfirmed(reminder: ReminderEntity): Boolean = postNotificationNow(reminder)
    fun cancel(reminderId: String)
    /** H52: Returns true only when an OS notification was actually posted/enqueued; false leaves the reminder pending. */
    fun postNotificationNow(reminder: ReminderEntity): Boolean
    fun parentRules(): ParentRules
    /**
     * True when the system shows a scheduled reminder without running app code, so parental rules cannot be
     * checked at delivery. Requests for channels the active profile may not see are then withdrawn up front.
     */
    val deliversWithoutAppCode: Boolean get() = false
    /** True on Android 12+ (API 31+) or tvOS where reminders warrant a one-time notice. */
    fun warnsOnInexactAlarm(): Boolean = false
    /** Optional platform-specific notice when [schedule] returns false and [warnsOnInexactAlarm] is true. */
    fun inexactAlarmWarningMessage(): String? = null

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
    /** Guarded acknowledgement: marks fired only if the stored reminder is unfired and matches [expectedTriggerEpochSec] (D06). */
    suspend fun markFiredIfTriggerMatches(reminderId: String, expectedTriggerEpochSec: Long): Int {
        val current = getById(reminderId) ?: return 0
        if (current.fired || current.triggerEpochSec != expectedTriggerEpochSec) return 0
        markFired(reminderId)
        return 1
    }
    suspend fun deleteById(reminderId: String)
    suspend fun channelById(channelId: String): ChannelEntity?
    suspend fun customGroupFor(channelId: String): String?
}
