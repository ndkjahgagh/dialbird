package com.dialbird.app.vm

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity

/** Resolve the stored programme identity against today's guide so a changed rating takes effect. */
object ReminderProgrammePolicy {
    fun needsRating(reminder: ReminderEntity, rules: ParentRules): Boolean =
        reminder.channelId.isNotBlank() && reminder.gameId.isBlank() && rules.restricted &&
            (rules.blockAdult || !rules.maxRating.isNullOrBlank())

    suspend fun allows(
        db: DialbirdDatabase,
        reminder: ReminderEntity,
        channel: ChannelEntity?,
        pref: ChannelPrefEntity?,
        ownerRules: ParentRules,
        activeRules: ParentRules,
    ): Boolean {
        if (pref?.hidden == true || channel?.visibility == "hidden") return false
        if (!needsRating(reminder, ownerRules) && !needsRating(reminder, activeRules)) return true
        if (channel == null || channel.channelId != reminder.channelId) return false
        val guideId = pref?.customEpgTvgId?.trim()?.lowercase().orEmpty().ifBlank { channel.tvgIdLower }
        if (guideId.isBlank()) return false
        return runSuspendCatching {
            val shifts = db.playlistSourceDao().getEnabled().associate { it.id to it.epgOffsetMinutes }
            val whenSec = reminder.triggerEpochSec
            val channelOffset = channel.tvgShiftMinutes + (pref?.epgOffsetMinutes ?: 0)
            val rows = db.epgProgramDao().getProgramsForTvgsInWindow(
                listOf(guideId), whenSec - 86_400L, whenSec + 86_401L,
            ).filter { row ->
                row.title == reminder.title &&
                    row.withDisplayOffset(channelOffset + (shifts[row.sourceId] ?: 0)).startEpochSec == whenSec
            }
            rows.isNotEmpty() && rows.all {
                it.contentRating.isNotBlank() && ParentalGate.allowsRating(it.contentRating, ownerRules) &&
                    ParentalGate.allowsRating(it.contentRating, activeRules)
            }
        }.getOrDefault(false)
    }
}
