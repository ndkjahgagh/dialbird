package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Remaps user-owned channel references (favorites, recents, channel preferences, reminders,
 * playback progress, Auto-DVR rules, and Multi-View presets) across catalog ID transitions
 * without losing preferences on chain swaps (`old1 -> old2`, `old2 -> new3`) or target collisions
 * (`P1-45`, `P3-1`, `P3-2`).
 */
internal object ChannelIdRemapper {
    fun preferenceChannelIds(prefs: PreferencesStore, profiles: Set<String>): Set<String> = buildSet {
        UxPreferencesStore.readFollowedProgrammes(prefs).mapNotNullTo(this) { it.channelId }
        for (profile in profiles) {
            val links = ChannelGrouping.read(prefs, profile).toLinksMap()
            addAll(links.keys)
            addAll(links.values)
        }
    }

    fun remapPreferences(prefs: PreferencesStore, profiles: Set<String>, mapping: Map<String, String>, nowMs: Long) {
        if (mapping.isEmpty()) return
        UxPreferencesStore.remapFollowedChannels(prefs, mapping, nowMs)
        for (profile in profiles) {
            val links = ChannelGrouping.read(prefs, profile).toLinksMap()
            if (links.none { it.key in mapping || it.value in mapping }) continue
            // Resolve chains from the original snapshot, preferring an unchanged link on collision.
            val moved = linkedMapOf<String, String>()
            for ((child, root) in links.entries.sortedBy { it.key in mapping }) {
                val target = mapping[child] ?: child
                val primary = mapping[root] ?: root
                if (target == primary && child != root) continue
                if (target !in moved) moved[target] = primary
            }
            val valid = moved.filter { (child, root) -> child == root || root !in moved }
            ChannelGrouping.fromLinksOrNull(valid)?.save(prefs, profile)
        }
    }

    data class Effects(
        val mapping: Map<String, String> = emptyMap(),
        val reminderChanges: Map<String, ReminderEntity> = emptyMap(),
    )

    suspend fun collectUserReferencedIds(db: DialbirdDatabase): Set<String> {
        val ids = HashSet<String>()
        ids.addAll(db.favoriteDao().getAllIdsAcrossProfiles())
        db.recentChannelDao().getAllAcrossProfiles(1000).forEach { ids.add(it.channelId) }
        db.channelPrefDao().getAll().forEach { pref ->
            ids.add(pref.channelId)
            ids.addAll(pref.effectiveBackupChannelIds())
        }
        db.reminderDao().getAll().forEach { if (it.channelId.isNotEmpty()) ids.add(it.channelId) }
        db.playbackProgressDao().getAllWithChannelId().forEach { it.channelId?.takeIf(String::isNotEmpty)?.let(ids::add) }
        db.autoDvrRuleDao().getAll().forEach { it.channelId?.takeIf(String::isNotEmpty)?.let(ids::add) }
        db.recordingDao().pending().forEach { if (it.channelId.isNotEmpty()) ids.add(it.channelId) }
        for (preset in db.multiViewPresetDao().getAll()) {
            runCatching { Json.decodeFromString<List<String>>(preset.channelIdsJson) }
                .getOrNull()
                ?.forEach { if (it.isNotEmpty()) ids.add(it) }
        }
        return ids
    }

    /** Saved channels of this source that the refresh did not list, as they are stored now. */
    private suspend fun missingSavedRows(
        db: DialbirdDatabase,
        sourceId: String,
        seenIds: Set<String>,
        preferenceIds: Set<String>,
    ): List<ChannelEntity> = db.channelDao().getByIds((collectUserReferencedIds(db) + preferenceIds).toList())
        .filter { it.sourceId == sourceId && it.channelId !in seenIds }

    /**
     * Follows a saved channel to its current ID by stream reference. When the provider renumbered it, follows it to
     * the only new channel with the same name and either the same group or the same guide ID.
     * [stillOffered] marks channels that are missing only because an import rule hides them.
     */
    suspend fun computeRemapByIdentity(
        db: DialbirdDatabase,
        sourceId: String,
        stagingId: String,
        seenIds: Set<String>,
        preferenceIds: Set<String>,
        ambiguous: MutableSet<String>? = null,
        stillOffered: (ChannelEntity) -> Boolean,
    ): Map<String, String> {
        val missing = missingSavedRows(db, sourceId, seenIds, preferenceIds)
        val byRef = missing.associate { it.channelId to SmartChannelMapper.makeDeterministicChannelId(sourceId, it.streamRef) }
            .filterValues { it in seenIds }
        val renumbered = missing.filter { it.channelId !in byRef && !stillOffered(it) }
        if (renumbered.isEmpty()) return byRef
        fun name(title: String) = SmartChannelMapper.normalizeProviderText(title).lowercase()
        val wanted = renumbered.mapTo(HashSet()) { name(it.title) }
        val stagedByName = db.channelDao().stagedIdentities(stagingId).groupBy { name(it.title) }.filterKeys { it in wanted }
        val byIdentity = renumbered.mapNotNull { old ->
            val sharedGuide = old.tvgIdLower.takeIf { it.isNotBlank() && !it.startsWith("dialbird-name:") }
            val candidates = stagedByName[name(old.title)].orEmpty().asSequence()
                .filter { it.rawGroup == old.rawGroup || it.tvgId == sharedGuide }.take(2).toList()
            if (candidates.size > 1) ambiguous?.add(old.channelId)
            candidates.singleOrNull()?.let { old.channelId to it.channelId }
        }.toMap()
        val installed = db.channelDao().getByIds(byIdentity.values.toList()).mapTo(HashSet()) { it.channelId }
        val claims = (byRef.values + byIdentity.values).groupingBy { it }.eachCount()
        return byRef + byIdentity.filterValues { it !in installed && claims[it] == 1 }
    }

    suspend fun computeRemapByTvgOrNumber(
        db: DialbirdDatabase,
        sourceId: String,
        seenIds: Set<String>,
        newIdByTvgLower: Map<String, String>,
        // HDHomeRun's integer number drops the subchannel and must never be used alone.
        newIdByNum: Map<Int, String?> = emptyMap(),
        dispatcharrTitles: Map<String, String>? = null,
        preferenceIds: Set<String> = emptySet(),
    ): Map<String, String> {
        return buildMap {
            for (old in missingSavedRows(db, sourceId, seenIds, preferenceIds)) {
                val candidateNewId = newIdByTvgLower[old.tvgIdLower]
                    ?: old.channelNumber?.let { newIdByNum[it] }
                if (dispatcharrTitles != null) {
                    val title = dispatcharrTitles[candidateNewId] ?: continue
                    val normalized = SmartChannelMapper.normalizeProviderText(old.title)
                    if (normalized.isBlank() || !normalized.equals(SmartChannelMapper.normalizeProviderText(title), ignoreCase = true)) continue
                }
                if (candidateNewId != null && candidateNewId in seenIds && candidateNewId != old.channelId) {
                    put(old.channelId, candidateNewId)
                }
            }
        }
    }

    suspend fun remapChannelIdsLocked(db: DialbirdDatabase, oldToNew: Map<String, String>): Effects {
        if (oldToNew.isEmpty()) return Effects()

        val favs = db.favoriteDao().getAllAcrossProfiles()
        val favRemapped = favs.filter { it.channelId in oldToNew && oldToNew.getValue(it.channelId) != it.channelId }
        if (favRemapped.isNotEmpty()) {
            favRemapped.map { it.channelId }.distinct().chunked(500).forEach { chunk ->
                db.favoriteDao().deleteByIdsAllProfiles(chunk)
            }
            val dedupedFavs = LinkedHashMap<Pair<String, String>, FavoriteChannelEntity>(favRemapped.size)
            for (fav in favRemapped) {
                val targetId = oldToNew.getValue(fav.channelId)
                val key = fav.profileId to targetId
                if (key !in dedupedFavs) {
                    dedupedFavs[key] = fav.copy(channelId = targetId)
                }
            }
            db.favoriteDao().upsertAll(dedupedFavs.values.toList())
        }

        val recRemapped = oldToNew.keys.toList()
            .chunked(500)
            .flatMap { chunk -> db.recentChannelDao().getByChannelIdsAllProfiles(chunk) }
            .filter { oldToNew[it.channelId]?.let { next -> next != it.channelId } == true }
        if (recRemapped.isNotEmpty()) {
            recRemapped.map { it.channelId }.distinct().chunked(500).forEach { chunk ->
                db.recentChannelDao().deleteByIdsAllProfiles(chunk)
            }
            val dedupedRecs = LinkedHashMap<Pair<String, String>, RecentChannelEntity>(recRemapped.size)
            for (rec in recRemapped) {
                val targetId = oldToNew.getValue(rec.channelId)
                val key = rec.profileId to targetId
                val existing = dedupedRecs[key]
                if (existing == null || rec.lastWatchedEpochSec > existing.lastWatchedEpochSec) {
                    dedupedRecs[key] = rec.copy(channelId = targetId)
                }
            }
            db.recentChannelDao().upsertAll(dedupedRecs.values.toList())
        }

        // Chain-swap safe ChannelPref remapping (P1-45):
        // Subtract IDs being moved out before checking collisions so `old1 -> old2` + `old2 -> new3`
        // preserves both preferences instead of dropping `old1`.
        val prefs = db.channelPrefDao().getAll()
        val existingPrefIds = prefs.mapTo(HashSet(prefs.size)) { it.channelId }
        val deletingPrefIds = HashSet<String>()
        for (pref in prefs) {
            val nextId = oldToNew[pref.channelId]
            if (nextId != null && nextId != pref.channelId) {
                deletingPrefIds.add(pref.channelId)
            }
        }
        val survivingExistingIds = existingPrefIds - deletingPrefIds
        val prefsToUpsertById = LinkedHashMap<String, ChannelPrefEntity>()
        for (pref in prefs) {
            val nextId = oldToNew[pref.channelId]?.takeIf { it != pref.channelId }
            val targetId = nextId ?: pref.channelId
            val remappedBackup = pref.backupChannelId?.let { oldToNew[it] ?: it }
                ?.takeIf { it.isNotEmpty() && it != targetId }
            val slots = pref.backupSlots()
            val remappedSlots = slots.map { oldToNew[it] ?: it }.filterNot { it == targetId }.distinct()
            if (nextId != null || remappedBackup != pref.backupChannelId || slots != remappedSlots) {
                val candidate = pref.copy(
                    channelId = targetId,
                    backupChannelId = remappedBackup,
                    backupChannelIdsJson = if (slots == remappedSlots) pref.backupChannelIdsJson
                        else Json.encodeToString(remappedSlots),
                )
                if (nextId == null) {
                    // Surviving pref whose backupChannelId changed takes precedence over any remapped collision.
                    prefsToUpsertById[targetId] = candidate
                } else if (targetId !in survivingExistingIds) {
                    val existing = prefsToUpsertById[targetId]
                    // Deduplicate colliding targets deterministically (preferring non-default prefs).
                    if (existing == null || (existing.isDefault() && !candidate.isDefault())) {
                        prefsToUpsertById[targetId] = candidate
                    }
                }
            }
        }
        if (deletingPrefIds.isNotEmpty()) {
            db.channelPrefDao().deleteByIds(deletingPrefIds.toList())
        }
        if (prefsToUpsertById.isNotEmpty()) {
            db.channelPrefDao().upsertAll(prefsToUpsertById.values.toList())
        }

        val reminders = db.reminderDao()
        val changes = mutableMapOf<String, ReminderEntity>()
        val remUpdates = reminders.getAll().mapNotNull { rem ->
            val nextId = oldToNew[rem.channelId] ?: return@mapNotNull null
            val start = rem.reminderId.substringAfterLast('_')
            val suffix = "_${rem.channelId}_$start"
            val id = if (rem.reminderId.startsWith("follow_") && start.toLongOrNull() != null &&
                rem.reminderId.endsWith(suffix)
            ) rem.reminderId.removeSuffix(suffix) + "_${nextId}_$start" else rem.reminderId
            val updated = rem.copy(reminderId = id, channelId = nextId)
            if (id != rem.reminderId) {
                reminders.deleteById(rem.reminderId)
                changes[rem.reminderId] = updated
            }
            updated
        }
        // Delete every source before assigning destinations, including cyclic channel remaps.
        for (updated in remUpdates.sortedBy { it.fired }) {
            if (updated.fired || reminders.getById(updated.reminderId)?.fired != true) reminders.upsert(updated)
        }
        for ((key, row) in changes.toMap()) changes[key] = reminders.getById(row.reminderId) ?: row

        val progress = db.playbackProgressDao()
        val progUpdates = progress.getAllWithChannelId().mapNotNull { prog ->
            val chId = prog.channelId ?: return@mapNotNull null
            val nextId = oldToNew[chId] ?: return@mapNotNull null
            if (prog.itemType != "catchup" || !prog.itemId.startsWith("$chId:")) {
                return@mapNotNull prog.copy(channelId = nextId)
            }
            val id = nextId + prog.itemId.removePrefix(chId)
            val key = PlaybackProgressEntity.buildKey(prog.itemType, id)
            if (key != prog.itemKey) progress.deleteByKey(prog.itemKey, prog.profileId)
            prog.copy(channelId = nextId, itemId = id, itemKey = key)
        }
        for (row in progUpdates) {
            val current = progress.getByKey(row.itemKey, row.profileId)
            if (current == null || row.updatedAtEpochMs >= current.updatedAtEpochMs) progress.upsert(row)
        }

        val ruleUpdates = db.autoDvrRuleDao().getAll().mapNotNull { rule ->
            val chId = rule.channelId ?: return@mapNotNull null
            val nextId = oldToNew[chId] ?: return@mapNotNull null
            rule.copy(channelId = nextId)
        }
        if (ruleUpdates.isNotEmpty()) db.autoDvrRuleDao().upsertAll(ruleUpdates)

        val presetUpdates = db.multiViewPresetDao().getAll().mapNotNull { preset ->
            val list = runCatching { Json.decodeFromString<List<String>>(preset.channelIdsJson) }.getOrNull()
                ?: return@mapNotNull null
            val updated = list.map { oldToNew[it] ?: it }
            if (updated == list) null else preset.copy(
                channelIdsJson = Json.encodeToString(updated),
            )
        }
        if (presetUpdates.isNotEmpty()) db.multiViewPresetDao().upsertAll(presetUpdates)

        // M51: Chain-swap & cycle-safe Scheduled recording remapping respecting unique (channelId, startMs).
        val recsToRemap = db.recordingDao().pending()
            .filter { it.status == "Scheduled" }
            .mapNotNull { rec ->
                val nextId = oldToNew[rec.channelId]?.takeIf { it != rec.channelId } ?: return@mapNotNull null
                rec to nextId
            }
        if (recsToRemap.isNotEmpty()) {
            for ((rec, _) in recsToRemap) {
                db.recordingDao().updateScheduledChannelId(rec.id, "__remap_tmp_${rec.id}")
            }
            for ((rec, targetId) in recsToRemap) {
                val occupant = db.recordingDao().findBySlot(targetId, rec.startMs)
                if (occupant != null && occupant.id != rec.id) {
                    // X4-03: Replace stale Failed/Skipped/Dismissed occupants instead of dropping a valid Scheduled booking.
                    if (occupant.status in setOf("Failed", "Skipped", "Dismissed")) {
                        db.recordingDao().deleteIdle(occupant.id)
                        db.recordingDao().updateScheduledChannelId(rec.id, targetId)
                    } else {
                        db.recordingDao().deleteIdle(rec.id)
                    }
                } else {
                    db.recordingDao().updateScheduledChannelId(rec.id, targetId)
                }
            }
        }
        return Effects(oldToNew, changes)
    }
}
