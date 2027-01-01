package com.dialbird.app.data.config

import com.dialbird.app.data.db.UserProfileEntity

/**
 * Classification of a local tombstone's publication state for S05 retention rules:
 * - [UNPUBLISHED]: created locally after the last confirmed upload (or never uploaded yet).
 * - [PUBLISHED_PRE_S05]: predates S05 publication timestamps and already uploaded at/before
 *   `lastSuccessfulUploadEpochMs`, so it must NOT be re-stamped for an extra 90-day window.
 * - [PUBLISHED_AT]: carries an explicit confirmed first-publication epoch timestamp.
 */
internal sealed class TombstonePublishState {
    data object Unpublished : TombstonePublishState()
    data object PublishedPreS05 : TombstonePublishState()
    data class PublishedAt(val epochMs: Long) : TombstonePublishState()
}

internal data class ComputedTombstoneMaps(
    val favoriteTombstones: MutableMap<String, Long>,
    val favoriteUpdatedAt: MutableMap<String, Long>,
    val progressTombstones: MutableMap<String, Long>,
    val profileTombstones: MutableMap<String, Long>,
    val profileUpdatedAt: MutableMap<String, Long>,
    val channelPrefUpdatedAt: MutableMap<String, Long>,
    val channelPrefTombstones: MutableMap<String, Long>,
    val groupPrefUpdatedAt: MutableMap<String, Long>,
    val groupPrefTombstones: MutableMap<String, Long>,
    val favoriteDeletionPublishedAt: MutableMap<String, Long>,
    val progressDeletionPublishedAt: MutableMap<String, Long>,
    val profileDeletionPublishedAt: MutableMap<String, Long>,
    val channelPrefDeletionPublishedAt: MutableMap<String, Long>,
    val groupPrefDeletionPublishedAt: MutableMap<String, Long>,
    val watchlistDeletionPublishedAt: MutableMap<String, Long>,
    val followedDeletionPublishedAt: MutableMap<String, Long>,
)

internal data class RecoveryProfileScope(
    val validProfileIds: Set<String>,
    val deletedProfileIds: Set<String>,
)

/**
 * Shared tombstone retention, publication-anchor, compaction, and crash-recovery owner-scoping
 * policy extracted from [UserSyncRepository] (`S05`, `S06`).
 */
internal object SyncTombstonePolicy {
    fun scopedKey(profileId: String, itemId: String): String = "$profileId\u0000$itemId"

    fun splitScopedKey(key: String): Pair<String, String> {
        val idx = key.indexOf('\u0000')
        return if (idx >= 0) {
            key.substring(0, idx) to key.substring(idx + 1)
        } else {
            UserProfileEntity.DEFAULT_ID to key
        }
    }

    fun isPayloadEmpty(payload: UserSyncPayload): Boolean =
        payload.profiles.isEmpty() &&
            payload.favorites.isEmpty() &&
            payload.watchProgress.isEmpty() &&
            payload.channelPrefs.isEmpty() &&
            payload.groupPrefs.isEmpty() &&
            payload.uxSettings == null &&
            payload.vodWatchlist.isEmpty() &&
            payload.followedProgrammes.isEmpty() &&
            payload.speedTestHistory.isEmpty() &&
            payload.enabledAppModules == null

    fun classifyLocalPublishState(
        localPublishedAt: Long,
        deletionUpdatedAt: Long,
        localLastSuccessfulUploadEpochMs: Long,
    ): TombstonePublishState = when {
        localPublishedAt > 0L -> TombstonePublishState.PublishedAt(localPublishedAt)
        localLastSuccessfulUploadEpochMs > 0L && deletionUpdatedAt <= localLastSuccessfulUploadEpochMs ->
            TombstonePublishState.PublishedPreS05
        else -> TombstonePublishState.Unpublished
    }

    /**
     * Resolves the first-confirmed-publication retention anchor for a surviving tombstone (`S05`).
     * Conflict ordering always uses `updatedAtEpochMs`; publication anchors only govern TTL compaction.
     */
    fun resolveDeletionPublishedAt(
        deletionUpdatedAt: Long,
        localPresent: Boolean,
        localDeleted: Boolean,
        localUpdatedAt: Long,
        localPublishedAt: Long,
        remotePresent: Boolean,
        remoteDeleted: Boolean,
        remoteUpdatedAt: Long,
        remotePublishedAt: Long,
        localExportedAtMs: Long,
        remoteExportedAtMs: Long,
        mergedAtMs: Long,
        preserveUnpublishedLocalDeletions: Boolean = false,
        remoteIsEmpty: Boolean = false,
        localLastSuccessfulUploadEpochMs: Long = 0L,
    ): Long {
        val remoteIsFreshEmpty = !remotePresent && remoteIsEmpty && remoteExportedAtMs <= 0L
        val localState = if (localPresent && localDeleted) {
            classifyLocalPublishState(
                localPublishedAt = localPublishedAt,
                deletionUpdatedAt = deletionUpdatedAt,
                localLastSuccessfulUploadEpochMs = localLastSuccessfulUploadEpochMs,
            )
        } else {
            null
        }
        val anchor = when {
            remotePresent && remoteDeleted && remoteUpdatedAt == deletionUpdatedAt -> {
                val rPub = remotePublishedAt.takeIf { it > 0L } ?: remoteUpdatedAt
                val lPub = if (localPresent && localDeleted && localUpdatedAt == deletionUpdatedAt && localPublishedAt > 0L) {
                    localPublishedAt
                } else {
                    null
                }
                if (lPub != null) minOf(rPub, lPub) else rPub
            }
            localState is TombstonePublishState.PublishedAt ->
                localState.epochMs
            localState is TombstonePublishState.Unpublished && (
                (remotePresent && !remoteDeleted) ||
                    remoteIsFreshEmpty ||
                    preserveUnpublishedLocalDeletions
                ) ->
                localExportedAtMs.takeIf { it > 0L } ?: mergedAtMs
            localState is TombstonePublishState.PublishedPreS05 && remotePresent && !remoteDeleted ->
                localExportedAtMs.takeIf { it > 0L } ?: mergedAtMs
            remotePresent && remoteDeleted && remotePublishedAt > 0L ->
                remotePublishedAt
            remotePresent && remoteDeleted && localPresent && !localDeleted ->
                remoteExportedAtMs.takeIf { it > 0L } ?: mergedAtMs
            else -> deletionUpdatedAt
        }
        if (anchor <= 0L) return 0L
        return maxOf(deletionUpdatedAt, anchor.coerceAtMost(mergedAtMs))
    }

    /**
     * Resolves profile ownership scope for checkpoint recovery (`S06`).
     * Intersects [docValidProfileIds] with live [existingProfileIds] so profiles deleted after the
     * Room commit crashed are never resurrected back into preferences or tombstones.
     */
    fun resolveRecoveryProfileScope(
        existingProfileIds: Set<String>,
        docValidProfileIds: List<String>?,
        docDeletedProfileIds: List<String>,
        payload: UserSyncPayload,
    ): RecoveryProfileScope {
        val valid = if (docValidProfileIds != null) {
            (docValidProfileIds.toHashSet().intersect(existingProfileIds)) + UserProfileEntity.DEFAULT_ID
        } else {
            existingProfileIds + UserProfileEntity.DEFAULT_ID
        }
        val deleted = if (docDeletedProfileIds.isNotEmpty()) {
            docDeletedProfileIds.filterNotTo(HashSet()) { it == UserProfileEntity.DEFAULT_ID || it in existingProfileIds }
        } else {
            payload.profiles.asSequence()
                .filter { it.deleted && it.id.trim() != UserProfileEntity.DEFAULT_ID && it.id.trim() !in existingProfileIds }
                .mapTo(HashSet()) { it.id.trim() }
        }
        return RecoveryProfileScope(validProfileIds = valid, deletedProfileIds = deleted)
    }

    fun pruneTombstoneMap(
        map: Map<String, Long>,
        publishedAt: Map<String, Long>,
        maxEntries: Int,
        cutoffMs: Long,
        protectAfterMs: Long? = null,
        hardCap: Int = UserSyncRepository.MAX_UNSYNCED_TOMBSTONE_ENTRIES,
    ): Map<String, Long> {
        if (map.isEmpty()) return map
        fun retentionAnchor(key: String, deletedAt: Long): Long =
            publishedAt[key]?.takeIf { it > 0L } ?: deletedAt
        if (protectAfterMs != null) {
            val protectedEntries = ArrayList<Map.Entry<String, Long>>()
            val syncedEntries = ArrayList<Map.Entry<String, Long>>()
            for (entry in map.entries) {
                val isPublished = (publishedAt[entry.key] ?: 0L) > 0L
                if (!isPublished && entry.value > protectAfterMs) {
                    protectedEntries.add(entry)
                } else if (cutoffMs <= 0L || retentionAnchor(entry.key, entry.value) >= cutoffMs) {
                    syncedEntries.add(entry)
                }
            }
            val keptProtected = if (protectedEntries.size <= hardCap) protectedEntries
            else protectedEntries.sortedByDescending { it.value }.take(hardCap)
            val keptSynced = if (syncedEntries.size <= maxEntries) syncedEntries
            else syncedEntries.sortedByDescending { retentionAnchor(it.key, it.value) }.take(maxEntries)
            val totalSize = keptProtected.size + keptSynced.size
            if (totalSize == map.size) return map
            return LinkedHashMap<String, Long>(totalSize).apply {
                for (e in keptProtected) put(e.key, e.value)
                for (e in keptSynced) put(e.key, e.value)
            }
        }
        val filtered = if (cutoffMs > 0L) map.entries.filter { retentionAnchor(it.key, it.value) >= cutoffMs }
        else map.entries.toList()
        if (filtered.size <= maxEntries) {
            return if (filtered.size == map.size) map
            else LinkedHashMap<String, Long>(filtered.size).apply { for (e in filtered) put(e.key, e.value) }
        }
        val top = filtered.sortedByDescending { retentionAnchor(it.key, it.value) }.take(maxEntries)
        return LinkedHashMap<String, Long>(top.size).apply { for (e in top) put(e.key, e.value) }
    }

    fun pruneTimestampMap(
        map: Map<String, Long>,
        maxEntries: Int,
        cutoffMs: Long,
        protectAfterMs: Long? = null,
        hardCap: Int = UserSyncRepository.MAX_UNSYNCED_TOMBSTONE_ENTRIES,
    ): Map<String, Long> {
        if (map.isEmpty()) return map
        if (protectAfterMs != null) {
            val protectedEntries = ArrayList<Map.Entry<String, Long>>()
            val syncedEntries = ArrayList<Map.Entry<String, Long>>()
            for (entry in map.entries) {
                if (entry.value > protectAfterMs) protectedEntries.add(entry)
                else if (cutoffMs <= 0L || entry.value >= cutoffMs) syncedEntries.add(entry)
            }
            val keptProtected = if (protectedEntries.size <= hardCap) protectedEntries
            else protectedEntries.sortedByDescending { it.value }.take(hardCap)
            val keptSynced = if (syncedEntries.size <= maxEntries) syncedEntries
            else syncedEntries.sortedByDescending { it.value }.take(maxEntries)
            val totalSize = keptProtected.size + keptSynced.size
            if (totalSize == map.size) return map
            return LinkedHashMap<String, Long>(totalSize).apply {
                for (e in keptProtected) put(e.key, e.value)
                for (e in keptSynced) put(e.key, e.value)
            }
        }
        val filtered = if (cutoffMs > 0L) map.entries.filter { it.value >= cutoffMs } else map.entries.toList()
        if (filtered.size <= maxEntries) {
            return if (filtered.size == map.size) map
            else LinkedHashMap<String, Long>(filtered.size).apply { for (e in filtered) put(e.key, e.value) }
        }
        val top = filtered.sortedByDescending { it.value }.take(maxEntries)
        return LinkedHashMap<String, Long>(top.size).apply { for (e in top) put(e.key, e.value) }
    }

    fun sanitizeTombstones(
        state: UserSyncTombstoneState,
        nowEpochMs: Long,
        protectUnsynced: Boolean = false,
    ): UserSyncTombstoneState {
        val cutoffMs = if (nowEpochMs > UserSyncRepository.TOMBSTONE_TTL_MS) nowEpochMs - UserSyncRepository.TOMBSTONE_TTL_MS else 0L
        val protectAfterMs = if (protectUnsynced) state.lastSuccessfulUploadEpochMs else null
        val favTomb = pruneTombstoneMap(state.favoriteTombstones, state.favoriteDeletionPublishedAt, UserSyncRepository.MAX_FAVORITE_TOMBSTONES, cutoffMs, protectAfterMs)
        val progTomb = pruneTombstoneMap(state.progressTombstones, state.progressDeletionPublishedAt, UserSyncRepository.MAX_PROGRESS_TOMBSTONES, cutoffMs, protectAfterMs)
        val profTomb = pruneTombstoneMap(state.profileTombstones, state.profileDeletionPublishedAt, UserSyncRepository.MAX_PROFILE_TOMBSTONES, cutoffMs, protectAfterMs)
        val cpTomb = pruneTombstoneMap(state.channelPrefTombstones, state.channelPrefDeletionPublishedAt, UserSyncRepository.MAX_CHANNEL_PREF_TIMESTAMPS, cutoffMs, protectAfterMs)
        val gpTomb = pruneTombstoneMap(state.groupPrefTombstones, state.groupPrefDeletionPublishedAt, UserSyncRepository.MAX_GROUP_PREF_TIMESTAMPS, cutoffMs, protectAfterMs)
        return state.copy(
            favoriteTombstones = favTomb,
            progressTombstones = progTomb,
            profileTombstones = profTomb,
            favoriteUpdatedAt = pruneTimestampMap(state.favoriteUpdatedAt, UserSyncRepository.MAX_FAVORITE_UPDATED_TIMESTAMPS, cutoffMs, protectAfterMs),
            channelPrefUpdatedAt = pruneTimestampMap(state.channelPrefUpdatedAt, UserSyncRepository.MAX_CHANNEL_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
            groupPrefUpdatedAt = pruneTimestampMap(state.groupPrefUpdatedAt, UserSyncRepository.MAX_GROUP_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
            profileUpdatedAt = pruneTimestampMap(state.profileUpdatedAt, UserSyncRepository.MAX_PROFILE_TOMBSTONES, cutoffMs, protectAfterMs),
            channelPrefTombstones = cpTomb,
            groupPrefTombstones = gpTomb,
            favoriteDeletionPublishedAt = state.favoriteDeletionPublishedAt.filterKeys { it in favTomb },
            progressDeletionPublishedAt = state.progressDeletionPublishedAt.filterKeys { it in progTomb },
            profileDeletionPublishedAt = state.profileDeletionPublishedAt.filterKeys { it in profTomb },
            channelPrefDeletionPublishedAt = state.channelPrefDeletionPublishedAt.filterKeys { it in cpTomb },
            groupPrefDeletionPublishedAt = state.groupPrefDeletionPublishedAt.filterKeys { it in gpTomb },
            watchlistDeletionPublishedAt = pruneTimestampMap(state.watchlistDeletionPublishedAt, UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS, cutoffMs),
            followedDeletionPublishedAt = pruneTimestampMap(state.followedDeletionPublishedAt, UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES, cutoffMs),
        )
    }

    inline fun <T> compactDeletedItems(
        items: List<T>,
        isDeleted: (T) -> Boolean,
        crossinline timestampOf: (T) -> Long,
        maxDeleted: Int,
        cutoffMs: Long,
    ): List<T> {
        val active = ArrayList<T>(items.size)
        val deleted = ArrayList<T>()
        for (item in items) {
            if (isDeleted(item)) {
                if (cutoffMs <= 0L || timestampOf(item) >= cutoffMs) deleted.add(item)
            } else {
                active.add(item)
            }
        }
        if (deleted.isEmpty()) return active
        val keptDeleted = if (deleted.size <= maxDeleted) deleted else deleted.sortedByDescending(timestampOf).take(maxDeleted)
        active.addAll(keptDeleted)
        return active
    }

    fun limitTombstones(payload: UserSyncPayload, maxDeleted: Int, cutoffMs: Long = 0L): UserSyncPayload {
        fun cap(minimum: Int) = maxOf(minimum, maxDeleted)
        val limited = payload.copy(
            profiles = compactDeletedItems(payload.profiles, { it.deleted }, {
                payload.profileDeletionPublishedAtEpochMs[it.id] ?: it.updatedAtEpochMs
            }, cap(UserSyncRepository.MAX_PROFILE_TOMBSTONES), cutoffMs),
            favorites = compactDeletedItems(payload.favorites, { it.deleted }, {
                it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
            }, cap(UserSyncRepository.MAX_FAVORITE_TOMBSTONES), cutoffMs),
            watchProgress = compactDeletedItems(payload.watchProgress, { it.deleted }, {
                it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
            }, cap(UserSyncRepository.MAX_PROGRESS_TOMBSTONES), cutoffMs),
            channelPrefs = compactDeletedItems(payload.channelPrefs, { it.deleted }, {
                it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
            }, cap(UserSyncRepository.MAX_CHANNEL_PREF_TIMESTAMPS), cutoffMs),
            groupPrefs = compactDeletedItems(payload.groupPrefs, { it.deleted }, {
                it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
            }, cap(UserSyncRepository.MAX_GROUP_PREF_TIMESTAMPS), cutoffMs),
            vodWatchlist = compactDeletedItems(payload.vodWatchlist, { it.deleted }, {
                it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
            }, cap(UserSyncRepository.MAX_PROFILE_TOMBSTONES), cutoffMs),
            followedProgrammes = compactDeletedItems(payload.followedProgrammes, { it.deleted }, {
                it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
            }, cap(UserSyncRepository.MAX_PROFILE_TOMBSTONES), cutoffMs),
        )
        val used = limited.referencedChannels()
        val retainedDeletes = limited.profiles.filter { it.deleted }.mapTo(HashSet()) { it.id }
        return limited.copy(
            channelKeys = limited.channelKeys.filterKeys { it in used },
            profileDeletionPublishedAtEpochMs = limited.profileDeletionPublishedAtEpochMs.filterKeys { it in retainedDeletes },
        )
    }

    fun buildTombstoneMapsFromPayload(
        payload: UserSyncPayload,
        deletedProfileSet: Set<String>,
        validProfileIds: Set<String>? = null,
    ): ComputedTombstoneMaps {
        fun isAllowedOwner(profileId: String): Boolean =
            profileId !in deletedProfileSet && (validProfileIds == null || profileId in validProfileIds)
        val nextFavTomb = LinkedHashMap<String, Long>()
        val nextFavUpd = LinkedHashMap<String, Long>()
        val nextFavPub = LinkedHashMap<String, Long>()
        val nextProgTomb = LinkedHashMap<String, Long>()
        val nextProgPub = LinkedHashMap<String, Long>()
        val nextProfTomb = LinkedHashMap<String, Long>()
        val nextProfUpd = LinkedHashMap<String, Long>()
        val nextProfPub = LinkedHashMap<String, Long>()
        val nextCpUpd = LinkedHashMap<String, Long>()
        val nextCpTomb = LinkedHashMap<String, Long>()
        val nextCpPub = LinkedHashMap<String, Long>()
        val nextGpUpd = LinkedHashMap<String, Long>()
        val nextGpTomb = LinkedHashMap<String, Long>()
        val nextGpPub = LinkedHashMap<String, Long>()
        val nextWlPub = LinkedHashMap<String, Long>()
        val nextFpPub = LinkedHashMap<String, Long>()

        for (p in payload.profiles) {
            val cid = p.id.trim()
            if (cid.isEmpty()) continue
            if (p.deleted && cid != UserProfileEntity.DEFAULT_ID) {
                nextProfTomb[cid] = p.updatedAtEpochMs
                payload.profileDeletionPublishedAtEpochMs[cid]?.takeIf { it > 0L }?.let { nextProfPub[cid] = it }
            } else {
                nextProfUpd[cid] = p.updatedAtEpochMs
            }
        }
        for (f in payload.favorites) {
            if (!isAllowedOwner(f.profileId)) continue
            val k = scopedKey(f.profileId, f.channelId)
            if (f.deleted) {
                nextFavTomb[k] = f.updatedAtEpochMs
                if (f.deletionPublishedAtEpochMs > 0L) nextFavPub[k] = f.deletionPublishedAtEpochMs
            } else {
                nextFavUpd[k] = f.updatedAtEpochMs
            }
        }
        for (w in payload.watchProgress) {
            if (!isAllowedOwner(w.profileId)) continue
            if (w.itemType == "dispatcharr_dvr" || w.itemKey.startsWith("dispatcharr_dvr:")) continue
            val k = scopedKey(w.profileId, w.itemKey)
            if (w.deleted) {
                nextProgTomb[k] = w.updatedAtEpochMs
                if (w.deletionPublishedAtEpochMs > 0L) nextProgPub[k] = w.deletionPublishedAtEpochMs
            }
        }
        for (cp in payload.channelPrefs) {
            if (cp.deleted) {
                nextCpTomb[cp.channelId] = cp.updatedAtEpochMs
                if (cp.deletionPublishedAtEpochMs > 0L) nextCpPub[cp.channelId] = cp.deletionPublishedAtEpochMs
            } else {
                nextCpUpd[cp.channelId] = cp.updatedAtEpochMs
            }
        }
        for (gp in payload.groupPrefs) {
            if (gp.deleted) {
                nextGpTomb[gp.groupKey] = gp.updatedAtEpochMs
                if (gp.deletionPublishedAtEpochMs > 0L) nextGpPub[gp.groupKey] = gp.deletionPublishedAtEpochMs
            } else {
                nextGpUpd[gp.groupKey] = gp.updatedAtEpochMs
            }
        }
        for (w in payload.vodWatchlist) {
            if (w.deleted && isAllowedOwner(w.profileId) && w.deletionPublishedAtEpochMs > 0L) {
                nextWlPub[scopedKey(w.profileId, w.itemKey)] = w.deletionPublishedAtEpochMs
            }
        }
        for (r in payload.followedProgrammes) {
            if (r.deleted && isAllowedOwner(r.profileId) && r.deletionPublishedAtEpochMs > 0L) {
                nextFpPub[scopedKey(r.profileId, r.id)] = r.deletionPublishedAtEpochMs
            }
        }
        return ComputedTombstoneMaps(
            favoriteTombstones = nextFavTomb,
            favoriteUpdatedAt = nextFavUpd,
            progressTombstones = nextProgTomb,
            profileTombstones = nextProfTomb,
            profileUpdatedAt = nextProfUpd,
            channelPrefUpdatedAt = nextCpUpd,
            channelPrefTombstones = nextCpTomb,
            groupPrefUpdatedAt = nextGpUpd,
            groupPrefTombstones = nextGpTomb,
            favoriteDeletionPublishedAt = nextFavPub,
            progressDeletionPublishedAt = nextProgPub,
            profileDeletionPublishedAt = nextProfPub,
            channelPrefDeletionPublishedAt = nextCpPub,
            groupPrefDeletionPublishedAt = nextGpPub,
            watchlistDeletionPublishedAt = nextWlPub,
            followedDeletionPublishedAt = nextFpPub,
        )
    }

    /**
     * Merges any tombstone/timestamp mutation committed after [baseline] (even with a skewed
     * earlier clock) or strictly after [snapshotTimestampMs] without clobbering concurrent work.
     */
    fun mergeConcurrentTombstoneMaps(
        latestNow: UserSyncTombstoneState,
        baseline: UserSyncTombstoneState,
        snapshotTimestampMs: Long?,
        nextFavTombstones: MutableMap<String, Long>,
        nextFavUpdatedAt: MutableMap<String, Long>,
        nextFavPub: MutableMap<String, Long>,
        nextProfileTombstones: MutableMap<String, Long>,
        nextProfileUpdatedAt: MutableMap<String, Long>,
        nextProfPub: MutableMap<String, Long>,
        nextProgTombstones: MutableMap<String, Long>,
        nextProgPub: MutableMap<String, Long>,
        nextCpTombstones: MutableMap<String, Long>,
        nextCpUpdatedAt: MutableMap<String, Long>,
        nextCpPub: MutableMap<String, Long>,
        nextGpTombstones: MutableMap<String, Long>,
        nextGpUpdatedAt: MutableMap<String, Long>,
        nextGpPub: MutableMap<String, Long>,
    ) {
        fun mergePair(
            latestTomb: Map<String, Long>,
            baseTomb: Map<String, Long>,
            latestUpd: Map<String, Long>,
            baseUpd: Map<String, Long>,
            latestPub: Map<String, Long>,
            outTomb: MutableMap<String, Long>,
            outUpd: MutableMap<String, Long>,
            outPub: MutableMap<String, Long>,
        ) {
            for ((k, ts) in latestTomb) {
                val changed = ts != baseTomb[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changed || afterSnap) && ts >= (outUpd[k] ?: 0L)) {
                    outTomb[k] = maxOf(outTomb[k] ?: 0L, ts)
                    outUpd.remove(k)
                    latestPub[k]?.let { outPub[k] = it } ?: outPub.remove(k)
                }
            }
            for ((k, ts) in latestUpd) {
                val changed = ts != baseUpd[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changed || afterSnap) && ts > (outTomb[k] ?: 0L)) {
                    outUpd[k] = maxOf(outUpd[k] ?: 0L, ts)
                    outTomb.remove(k)
                    outPub.remove(k)
                }
            }
        }

        mergePair(
            latestNow.favoriteTombstones, baseline.favoriteTombstones,
            latestNow.favoriteUpdatedAt, baseline.favoriteUpdatedAt,
            latestNow.favoriteDeletionPublishedAt,
            nextFavTombstones, nextFavUpdatedAt, nextFavPub,
        )
        mergePair(
            latestNow.profileTombstones, baseline.profileTombstones,
            latestNow.profileUpdatedAt, baseline.profileUpdatedAt,
            latestNow.profileDeletionPublishedAt,
            nextProfileTombstones, nextProfileUpdatedAt, nextProfPub,
        )
        for ((k, ts) in latestNow.progressTombstones) {
            val changed = ts != baseline.progressTombstones[k]
            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
            if (changed || afterSnap) {
                nextProgTombstones[k] = maxOf(nextProgTombstones[k] ?: 0L, ts)
                latestNow.progressDeletionPublishedAt[k]?.let { nextProgPub[k] = it } ?: nextProgPub.remove(k)
            }
        }
        mergePair(
            latestNow.channelPrefTombstones, baseline.channelPrefTombstones,
            latestNow.channelPrefUpdatedAt, baseline.channelPrefUpdatedAt,
            latestNow.channelPrefDeletionPublishedAt,
            nextCpTombstones, nextCpUpdatedAt, nextCpPub,
        )
        mergePair(
            latestNow.groupPrefTombstones, baseline.groupPrefTombstones,
            latestNow.groupPrefUpdatedAt, baseline.groupPrefUpdatedAt,
            latestNow.groupPrefDeletionPublishedAt,
            nextGpTombstones, nextGpUpdatedAt, nextGpPub,
        )
    }
}
