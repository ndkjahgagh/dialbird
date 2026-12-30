package com.dialbird.app.vm

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.readChannelCatalog
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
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
        // Do not turn transient Room failures into policy denials. Android's worker
        // must retry failed reads, while the UI waits for its next watcher poll.
        val sources = db.playlistSourceDao().getEnabled()
        val available = db.epgProgramDao().getActiveDistinctTvgIds(reminder.triggerEpochSec - 86_400L).toSet()
        val guideId = if (pref?.customEpgTvgId.isNullOrBlank() && channel.tvgIdLower in available) {
            channel.tvgIdLower
        } else {
            val types = sources.associate { it.id to it.sourceType }
            val channels = db.readChannelCatalog().filter { it.sourceId in types && it.channelId != channel.channelId } + channel
            val prefs = db.channelPrefDao().getAll().associateBy { it.channelId }.toMutableMap()
            if (pref != null) prefs[channel.channelId] = pref
            val restrictions = listOf(ownerRules, activeRules).distinct().filter { it.restricted }
            val blocked = mutableSetOf<String>()
            for (rules in restrictions) {
                val allowedIds = mutableSetOf<String>()
                val blockedIds = mutableSetOf<String>()
                for (ch in channels) {
                    val id = ch.tvgIdLower
                    if (id.isBlank() || id.startsWith("dialbird-name:")) continue
                    if (ParentalGate.allowsChannel(ch, rules, prefs[ch.channelId]?.customGroup)) allowedIds.add(id)
                    else blockedIds.add(id)
                }
                blocked.addAll(blockedIds - allowedIds)
            }
            EffectiveGuideIdResolver.resolveAll(
                channels = channels.filter { ch ->
                    restrictions.all { ParentalGate.allowsChannel(ch, it, prefs[ch.channelId]?.customGroup) }
                },
                channelPrefs = prefs, availableTvgIds = available, sourceTypeById = types,
                parentRules = activeRules, blockedGuideIds = blocked,
            )[channel.channelId].orEmpty()
        }
        if (guideId.isBlank()) return false
        val shifts = sources.associate { it.id to it.epgOffsetMinutes }
        val whenSec = reminder.triggerEpochSec
        val followProviderStartSec = if (reminder.followRuleId() != null) {
            reminder.reminderId.substringAfterLast('_').toLongOrNull()
        } else {
            null
        }
        val minAnchor = if (followProviderStartSec != null) minOf(whenSec, followProviderStartSec) else whenSec
        val maxAnchor = if (followProviderStartSec != null) maxOf(whenSec, followProviderStartSec) else whenSec
        val channelOffset = channel.tvgShiftMinutes + (pref?.epgOffsetMinutes ?: 0)
        val candidates = db.epgProgramDao().getProgramsForTvgsInWindow(
            listOf(guideId), minAnchor - 86_400L, maxAnchor + 86_401L,
        ).filter { it.title == reminder.title }
        val rows = if (followProviderStartSec != null) {
            val exactProviderMatches = candidates.filter { it.providerStartEpochSec() == followProviderStartSec }
            if (exactProviderMatches.isNotEmpty()) {
                exactProviderMatches
            } else {
                candidates.filter { row ->
                    val displayStart = row.withDisplayOffset(channelOffset + (shifts[row.sourceId] ?: 0)).startEpochSec
                    displayStart == followProviderStartSec || displayStart == whenSec
                }
            }
        } else {
            candidates.filter { row ->
                row.withDisplayOffset(channelOffset + (shifts[row.sourceId] ?: 0)).startEpochSec == whenSec
            }
        }
        return rows.isNotEmpty() && rows.all {
            it.contentRating.isNotBlank() && ParentalGate.allowsRating(it.contentRating, ownerRules) &&
                ParentalGate.allowsRating(it.contentRating, activeRules)
        }
    }
}
