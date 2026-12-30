package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.platformIoDispatcher
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbTextReadResult
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.IOException
import kotlin.concurrent.Volatile

/**
 * 100% user-owned, end-to-end encrypted cross-device sync repository.
 * Supports ONLY user-configured SMB NAS ([SmbRecordingStorage]) or user-configured WebDAV
 * ([WebDavSyncTransport]), encrypting every payload with the user's passphrase via
 * [ConfigBackupCodec] (AES-256-GCM + PBKDF2-HMAC-SHA256).
 */
class UserSyncRepository(
    private val db: DialbirdDatabase,
    private val prefs: PreferencesStore,
    private val secretProvider: SourceSecretProvider,
    private val webDavTransport: WebDavSyncTransport = WebDavSyncTransport(IptvHttpClient()),
    private val ioDispatcher: CoroutineDispatcher = platformIoDispatcher,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val deleteDownloadFile: (String) -> Boolean = { false },
    private val purgeProfileDownloads: (suspend (String) -> Unit)? = null,
) {
    private val identity = UserSyncIdentity(db, secretProvider)
    private val tombstoneLock = SynchronizedObject()
    private val applyMutex = Mutex()
    private val syncMutex = Mutex()

    // Kept only in memory under syncMutex. A confirmation covers this exact remote snapshot
    // and these local/merged profiles, including PIN hashes and Kids restrictions.
    private class ProfileReview(
        val id: Long,
        val remoteDigest: ByteString?,
        val local: Map<String, UserProfileEntity>,
        val incoming: List<SyncedProfile>,
    )

    private var pendingReview: ProfileReview? = null
    private var reviewSequence = 0L

    @Volatile
    private var syncConfiguredHint: Boolean? = null

    fun setSyncConfiguredHint(configured: Boolean) {
        syncConfiguredHint = configured
    }

    private fun isSyncConfiguredOutsideLock(): Boolean {
        syncConfiguredHint?.let { return it }
        val configured = runCatching { secretProvider.getUserSyncConfig()?.isConfigured == true }.getOrDefault(false)
        syncConfiguredHint = configured
        return configured
    }

    private fun loadTombstonesLocked(protectUnsyncedHint: Boolean): UserSyncTombstoneState {
        val raw = prefs.getString(PREF_SYNC_TOMBSTONES, null) ?: return UserSyncTombstoneState()
        val parsed = runCatching { json.decodeFromString<UserSyncTombstoneState>(raw) }.getOrDefault(UserSyncTombstoneState())
        return sanitizeTombstones(parsed, nowMs(), protectUnsynced = protectUnsyncedHint || parsed.lastSuccessfulUploadEpochMs > 0L)
    }

    private fun saveTombstonesLocked(
        state: UserSyncTombstoneState,
        protectUnsyncedHint: Boolean,
        alreadySanitized: Boolean = false,
    ) {
        val sanitized = if (alreadySanitized) {
            state
        } else {
            sanitizeTombstones(state, nowMs(), protectUnsynced = protectUnsyncedHint || state.lastSuccessfulUploadEpochMs > 0L)
        }
        prefs.edit(commit = true) {
            putString(PREF_SYNC_TOMBSTONES, json.encodeToString(sanitized))
        }
    }

    private inline fun updateTombstones(transform: (UserSyncTombstoneState) -> UserSyncTombstoneState): UserSyncTombstoneState {
        val syncConfigured = isSyncConfiguredOutsideLock()
        return synchronized(tombstoneLock) {
            val cur = loadTombstonesLocked(syncConfigured)
            val updated = transform(cur)
            val next = sanitizeTombstones(
                updated,
                nowMs(),
                protectUnsynced = syncConfigured || updated.lastSuccessfulUploadEpochMs > 0L,
            )
            if (next != cur) {
                saveTombstonesLocked(next, protectUnsyncedHint = syncConfigured, alreadySanitized = true)
            }
            next
        }
    }

    fun loadTombstones(): UserSyncTombstoneState {
        val syncConfigured = isSyncConfiguredOutsideLock()
        return synchronized(tombstoneLock) {
            loadTombstonesLocked(syncConfigured)
        }
    }

    fun saveTombstones(state: UserSyncTombstoneState) {
        val syncConfigured = isSyncConfiguredOutsideLock()
        synchronized(tombstoneLock) {
            saveTombstonesLocked(state, protectUnsyncedHint = syncConfigured)
        }
    }

    fun recordModulesChanged(modules: EnabledAppModules, timestampMs: Long = nowMs()) {
        val normalized = modules.ensureValidSelection()
        updateTombstones { cur ->
            val ts = maxOf(timestampMs.coerceAtLeast(1L), cur.enabledModulesUpdatedAtMs + 1L)
            cur.copy(
                lastKnownEnabledModules = normalized,
                enabledModulesUpdatedAtMs = ts,
            )
        }
    }

    fun recordFavoriteChange(profileId: String, channelId: String, deleted: Boolean, timestampMs: Long = nowMs()) {
        recordFavoritesChanged(profileId, listOf(channelId), deleted, timestampMs)
    }

    /** M30: Batched favorite sync timestamp update (one tombstone pref write for all displaced rows). */
    fun recordFavoritesChanged(
        profileId: String,
        channelIds: Collection<String>,
        deleted: Boolean,
        timestampMs: Long = nowMs(),
    ) {
        if (channelIds.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextTomb = cur.favoriteTombstones.toMutableMap()
            val nextUpd = cur.favoriteUpdatedAt.toMutableMap()
            for (channelId in channelIds) {
                val key = scopedKey(profileId, channelId)
                val known = maxOf(nextUpd[key] ?: 0L, nextTomb[key] ?: 0L)
                val ts = maxOf(baseTs, known + 1L)
                if (deleted) {
                    nextTomb[key] = ts
                    nextUpd.remove(key)
                } else {
                    nextTomb.remove(key)
                    nextUpd[key] = ts
                }
            }
            cur.copy(favoriteTombstones = nextTomb, favoriteUpdatedAt = nextUpd)
        }
    }

    /**
     * M29: Single batched tombstone/timestamp update after a backup restore commits, so restored
     * profiles, favourites, channel prefs, group prefs, and resets survive the next User Sync.
     */
    fun recordRestoreCommitBatch(
        profileIds: Collection<String> = emptyList(),
        favorites: Collection<Pair<String, String>> = emptyList(),
        channelPrefIds: Collection<String> = emptyList(),
        resetChannelPrefIds: Collection<String> = emptyList(),
        groupPrefKeys: Collection<String> = emptyList(),
        timestampMs: Long = nowMs(),
    ) {
        if (profileIds.isEmpty() && favorites.isEmpty() && channelPrefIds.isEmpty() &&
            resetChannelPrefIds.isEmpty() && groupPrefKeys.isEmpty()
        ) {
            return
        }
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextProfTomb = cur.profileTombstones.toMutableMap()
            val nextProfUpd = cur.profileUpdatedAt.toMutableMap()
            for (rawPid in profileIds) {
                val pid = rawPid.trim()
                if (pid.isEmpty()) continue
                val known = maxOf(nextProfUpd[pid] ?: 0L, nextProfTomb[pid] ?: 0L)
                nextProfTomb.remove(pid)
                nextProfUpd[pid] = maxOf(baseTs, known + 1L)
            }
            val nextFavTomb = cur.favoriteTombstones.toMutableMap()
            val nextFavUpd = cur.favoriteUpdatedAt.toMutableMap()
            for ((pid, cid) in favorites) {
                if (cid.isBlank()) continue
                val key = scopedKey(pid.ifBlank { UserProfileEntity.DEFAULT_ID }, cid)
                val known = maxOf(nextFavUpd[key] ?: 0L, nextFavTomb[key] ?: 0L)
                nextFavTomb.remove(key)
                nextFavUpd[key] = maxOf(baseTs, known + 1L)
            }
            val nextCpTomb = cur.channelPrefTombstones.toMutableMap()
            val nextCpUpd = cur.channelPrefUpdatedAt.toMutableMap()
            for (cid in resetChannelPrefIds) {
                if (cid.isBlank()) continue
                val known = maxOf(nextCpUpd[cid] ?: 0L, nextCpTomb[cid] ?: 0L)
                nextCpTomb[cid] = maxOf(baseTs, known + 1L)
                nextCpUpd.remove(cid)
            }
            for (cid in channelPrefIds) {
                if (cid.isBlank()) continue
                val known = maxOf(nextCpUpd[cid] ?: 0L, nextCpTomb[cid] ?: 0L)
                nextCpTomb.remove(cid)
                nextCpUpd[cid] = maxOf(baseTs, known + 1L)
            }
            val nextGpTomb = cur.groupPrefTombstones.toMutableMap()
            val nextGpUpd = cur.groupPrefUpdatedAt.toMutableMap()
            for (gk in groupPrefKeys) {
                if (gk.isBlank()) continue
                val known = maxOf(nextGpUpd[gk] ?: 0L, nextGpTomb[gk] ?: 0L)
                nextGpTomb.remove(gk)
                nextGpUpd[gk] = maxOf(baseTs, known + 1L)
            }
            cur.copy(
                profileTombstones = nextProfTomb,
                profileUpdatedAt = nextProfUpd,
                favoriteTombstones = nextFavTomb,
                favoriteUpdatedAt = nextFavUpd,
                channelPrefTombstones = nextCpTomb,
                channelPrefUpdatedAt = nextCpUpd,
                groupPrefTombstones = nextGpTomb,
                groupPrefUpdatedAt = nextGpUpd,
            )
        }
    }

    fun recordSourceProgressRemoved(rows: List<PlaybackProgressEntity>) {
        val timestamp = nowMs()
        updateTombstones { cur ->
            val deletes = cur.progressTombstones.toMutableMap()
            for (row in rows) {
                if (row.itemKey.startsWith("dispatcharr_dvr:")) continue
                val key = scopedKey(row.profileId, row.itemKey)
                deletes[key] = maxOf(timestamp, (deletes[key] ?: 0L) + 1, row.updatedAtEpochMs + 1)
            }
            cur.copy(progressTombstones = deletes)
        }
    }

    fun recordProgressDeleted(
        profileId: String,
        itemKey: String,
        timestampMs: Long = nowMs(),
        previousUpdatedAtMs: Long = 0L,
    ) {
        if (itemKey.startsWith("dispatcharr_dvr:")) return
        val key = scopedKey(profileId, itemKey)
        updateTombstones { cur ->
            val known = maxOf(cur.progressTombstones[key] ?: 0L, previousUpdatedAtMs)
            val ts = maxOf(timestampMs.coerceAtLeast(1L), known + 1L)
            cur.copy(progressTombstones = cur.progressTombstones + (key to ts))
        }
    }

    /** When this device last deleted the item, or 0. A later save must be newer or the next sync drops it. */
    fun progressDeletedAtMs(profileId: String, itemKey: String): Long =
        loadTombstones().progressTombstones[scopedKey(profileId, itemKey)] ?: 0L

    fun recordProfileChange(profileId: String, deleted: Boolean, timestampMs: Long = nowMs()) {
        updateTombstones { cur ->
            val known = maxOf(cur.profileUpdatedAt[profileId] ?: 0L, cur.profileTombstones[profileId] ?: 0L)
            val ts = maxOf(timestampMs.coerceAtLeast(1L), known + 1L)
            if (deleted && profileId != UserProfileEntity.DEFAULT_ID) {
                cur.copy(
                    profileTombstones = cur.profileTombstones + (profileId to ts),
                    profileUpdatedAt = cur.profileUpdatedAt - profileId,
                )
            } else {
                cur.copy(
                    profileTombstones = cur.profileTombstones - profileId,
                    profileUpdatedAt = cur.profileUpdatedAt + (profileId to ts),
                )
            }
        }
    }

    fun recordChannelPrefUpdated(channelId: String, timestampMs: Long = nowMs()) {
        updateTombstones { cur ->
            val known = maxOf(cur.channelPrefUpdatedAt[channelId] ?: 0L, cur.channelPrefTombstones[channelId] ?: 0L)
            val ts = maxOf(timestampMs.coerceAtLeast(1L), known + 1L)
            cur.copy(
                channelPrefUpdatedAt = cur.channelPrefUpdatedAt + (channelId to ts),
                channelPrefTombstones = cur.channelPrefTombstones - channelId,
            )
        }
    }

    fun recordChannelPrefDeleted(channelId: String, timestampMs: Long = nowMs()) {
        updateTombstones { cur ->
            val known = maxOf(cur.channelPrefUpdatedAt[channelId] ?: 0L, cur.channelPrefTombstones[channelId] ?: 0L)
            val ts = maxOf(timestampMs.coerceAtLeast(1L), known + 1L)
            cur.copy(
                channelPrefTombstones = cur.channelPrefTombstones + (channelId to ts),
                channelPrefUpdatedAt = cur.channelPrefUpdatedAt - channelId,
            )
        }
    }

    fun recordGroupPrefUpdated(groupKey: String, timestampMs: Long = nowMs()) {
        updateTombstones { cur ->
            val known = maxOf(cur.groupPrefUpdatedAt[groupKey] ?: 0L, cur.groupPrefTombstones[groupKey] ?: 0L)
            val ts = maxOf(timestampMs.coerceAtLeast(1L), known + 1L)
            cur.copy(
                groupPrefUpdatedAt = cur.groupPrefUpdatedAt + (groupKey to ts),
                groupPrefTombstones = cur.groupPrefTombstones - groupKey,
            )
        }
    }

    fun recordGroupPrefsUpdated(groupKeys: Collection<String>, timestampMs: Long = nowMs()) {
        if (groupKeys.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextUpdated = LinkedHashMap(cur.groupPrefUpdatedAt)
            val nextTombstones = LinkedHashMap(cur.groupPrefTombstones)
            for (groupKey in groupKeys) {
                val known = maxOf(nextUpdated[groupKey] ?: 0L, nextTombstones[groupKey] ?: 0L)
                nextUpdated[groupKey] = maxOf(baseTs, known + 1L)
                nextTombstones.remove(groupKey)
            }
            cur.copy(
                groupPrefUpdatedAt = nextUpdated,
                groupPrefTombstones = nextTombstones,
            )
        }
    }

    fun recordGroupPrefsDeleted(groupKeys: Collection<String>, timestampMs: Long = nowMs()) {
        if (groupKeys.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextTombstones = LinkedHashMap(cur.groupPrefTombstones)
            val nextUpdated = LinkedHashMap(cur.groupPrefUpdatedAt)
            for (groupKey in groupKeys) {
                val known = maxOf(nextUpdated[groupKey] ?: 0L, nextTombstones[groupKey] ?: 0L)
                nextTombstones[groupKey] = maxOf(baseTs, known + 1L)
                nextUpdated.remove(groupKey)
            }
            cur.copy(
                groupPrefTombstones = nextTombstones,
                groupPrefUpdatedAt = nextUpdated,
            )
        }
    }

    fun recordChannelPrefsUpdated(channelIds: Collection<String>, timestampMs: Long = nowMs()) {
        if (channelIds.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextUpdated = LinkedHashMap(cur.channelPrefUpdatedAt)
            val nextTombstones = LinkedHashMap(cur.channelPrefTombstones)
            for (channelId in channelIds) {
                val known = maxOf(nextUpdated[channelId] ?: 0L, nextTombstones[channelId] ?: 0L)
                nextUpdated[channelId] = maxOf(baseTs, known + 1L)
                nextTombstones.remove(channelId)
            }
            cur.copy(
                channelPrefUpdatedAt = nextUpdated,
                channelPrefTombstones = nextTombstones,
            )
        }
    }

    fun recordChannelPrefsDeleted(channelIds: Collection<String>, timestampMs: Long = nowMs()) {
        if (channelIds.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextTombstones = LinkedHashMap(cur.channelPrefTombstones)
            val nextUpdated = LinkedHashMap(cur.channelPrefUpdatedAt)
            for (channelId in channelIds) {
                val known = maxOf(nextUpdated[channelId] ?: 0L, nextTombstones[channelId] ?: 0L)
                nextTombstones[channelId] = maxOf(baseTs, known + 1L)
                nextUpdated.remove(channelId)
            }
            cur.copy(
                channelPrefTombstones = nextTombstones,
                channelPrefUpdatedAt = nextUpdated,
            )
        }
    }

    fun recordFavoriteChanges(
        profileId: String,
        addedChannelIds: Collection<String>,
        removedChannelIds: Collection<String>,
        timestampMs: Long = nowMs(),
    ) {
        if (addedChannelIds.isEmpty() && removedChannelIds.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextUpdated = LinkedHashMap(cur.favoriteUpdatedAt)
            val nextTombstones = LinkedHashMap(cur.favoriteTombstones)
            for (cid in addedChannelIds) {
                val key = scopedKey(profileId, cid)
                val known = maxOf(nextUpdated[key] ?: 0L, nextTombstones[key] ?: 0L)
                nextTombstones.remove(key)
                nextUpdated[key] = maxOf(baseTs, known + 1L)
            }
            for (cid in removedChannelIds) {
                val key = scopedKey(profileId, cid)
                val known = maxOf(nextUpdated[key] ?: 0L, nextTombstones[key] ?: 0L)
                nextUpdated.remove(key)
                nextTombstones[key] = maxOf(baseTs, known + 1L)
            }
            cur.copy(
                favoriteUpdatedAt = nextUpdated,
                favoriteTombstones = nextTombstones,
            )
        }
    }

    suspend fun exportLocalPayload(
        deviceId: String,
        exportedAtMs: Long = nowMs(),
    ): UserSyncPayload {
        val state = loadTombstones()
        val profiles = db.userProfileDao().getAll().map { p ->
            val updatedAt = maxOf(
                p.createdAtEpochMs,
                state.profileUpdatedAt[p.id] ?: p.createdAtEpochMs,
            )
            SyncedProfile(
                id = p.id,
                name = p.name,
                avatarColor = p.avatarColor,
                isKidsProfile = p.isKidsProfile,
                pinHash = p.pinHash,
                allowedGroupsJson = p.allowedGroupsJson,
                countryFilterJson = p.countryFilterJson,
                createdAtEpochMs = p.createdAtEpochMs,
                updatedAtEpochMs = updatedAt,
                deleted = false,
                plexHomeUserUuid = p.plexHomeUserUuid,
                plexHomeBindingKnown = p.plexHomeUserUuid != null || p.id in state.profileUpdatedAt,
            )
        }.toMutableList()
        val activeProfileIds = profiles.mapTo(HashSet()) { it.id }
        for ((pid, delTs) in state.profileTombstones) {
            if (pid != UserProfileEntity.DEFAULT_ID && pid !in activeProfileIds) {
                profiles.add(SyncedProfile(id = pid, name = "", updatedAtEpochMs = delTs, deleted = true))
            }
        }

        val favs = db.favoriteDao().getAllAcrossProfiles().map { f ->
            val key = scopedKey(f.profileId, f.channelId)
            val fallbackMs = f.addedEpochSec * 1_000L
            SyncedFavorite(
                profileId = f.profileId,
                channelId = f.channelId,
                addedEpochSec = f.addedEpochSec,
                sortOrder = f.sortOrder,
                updatedAtEpochMs = maxOf(fallbackMs, state.favoriteUpdatedAt[key] ?: fallbackMs),
                deleted = false,
            )
        }.toMutableList()
        val activeFavKeys = favs.mapTo(HashSet()) { scopedKey(it.profileId, it.channelId) }
        for ((key, delTs) in state.favoriteTombstones) {
            if (key !in activeFavKeys) {
                val (pid, cid) = splitScopedKey(key)
                favs.add(SyncedFavorite(profileId = pid, channelId = cid, updatedAtEpochMs = delTs, deleted = true))
            }
        }

        val progress = db.playbackProgressDao().getAllAcrossProfiles().map { p ->
            SyncedWatchProgress(
                profileId = p.profileId,
                itemKey = p.itemKey,
                itemType = p.itemType,
                itemId = p.itemId,
                title = p.title,
                channelId = p.channelId,
                positionMs = p.positionMs,
                durationMs = p.durationMs,
                updatedAtEpochMs = p.updatedAtEpochMs,
                partIndex = p.partIndex,
                partPositionMs = p.partPositionMs,
                deleted = false,
                contentRating = p.contentRating,
            )
        }.toMutableList()
        val activeProgKeys = progress.mapTo(HashSet()) { scopedKey(it.profileId, it.itemKey) }
        for ((key, delTs) in state.progressTombstones) {
            if (key !in activeProgKeys) {
                val (pid, itemKey) = splitScopedKey(key)
                if (itemKey.startsWith("dispatcharr_dvr:")) continue
                progress.add(
                    SyncedWatchProgress(
                        profileId = pid,
                        itemKey = itemKey,
                        itemType = itemKey.substringBefore(':', "vod"),
                        itemId = itemKey.substringAfter(':', itemKey),
                        title = "",
                        positionMs = 0L,
                        durationMs = 0L,
                        updatedAtEpochMs = delTs,
                        deleted = true,
                    ),
                )
            }
        }

        val channelPrefs = db.channelPrefDao().getAll().mapNotNull { cp ->
            val recordedTs = state.channelPrefUpdatedAt[cp.channelId]
            if (cp.isDefault() && recordedTs == null) return@mapNotNull null
            // P1-41: Default missing/evicted timestamps to 1L (never exportedAtMs) so 90-day / 2000-entry
            // pruning never stamps ancient local rows as "now" and clobbers newer remote edits or deletions.
            val effectiveTs = recordedTs ?: 1L
            SyncedChannelPref(
                channelId = cp.channelId,
                hidden = cp.hidden,
                customEpgTvgId = cp.customEpgTvgId,
                epgOffsetMinutes = cp.epgOffsetMinutes,
                preferredVideoDecoder = cp.preferredVideoDecoder,
                preferredAudioMode = cp.preferredAudioMode,
                audioOffsetMs = cp.audioOffsetMs,
                customSortOrder = cp.customSortOrder,
                customTitle = cp.customTitle,
                customGroup = cp.customGroup,
                backupChannelId = cp.backupChannelId,
                backupChannelIds = cp.backupSlots(),
                preferredEngine = cp.preferredEngine,
                audioGainPercent = cp.audioGainPercent,
                updatedAtEpochMs = effectiveTs,
                deleted = false,
            )
        }.toMutableList()
        val activeChannelPrefIds = channelPrefs.mapTo(HashSet(channelPrefs.size)) { it.channelId }
        // P1-41: Emit deleted channel prefs strictly from explicit deletion tombstones (never from channelPrefUpdatedAt).
        for ((cid, ts) in state.channelPrefTombstones) {
            if (cid !in activeChannelPrefIds) {
                channelPrefs.add(
                    SyncedChannelPref(
                        channelId = cid,
                        updatedAtEpochMs = ts.coerceAtLeast(1L),
                        deleted = true,
                    ),
                )
            }
        }

        val groupPrefs = db.groupPrefDao().getAll().map { gp ->
            val recordedTs = state.groupPrefUpdatedAt[gp.groupKey]
            val effectiveTs = recordedTs ?: 1L
            SyncedGroupPref(
                groupKey = gp.groupKey,
                hidden = gp.hidden,
                sortOrder = gp.sortOrder,
                updatedAtEpochMs = effectiveTs,
                deleted = false,
            )
        }.toMutableList()
        val activeGroupPrefKeys = groupPrefs.mapTo(HashSet(groupPrefs.size)) { it.groupKey }
        for ((gk, ts) in state.groupPrefTombstones) {
            if (gk !in activeGroupPrefKeys) {
                groupPrefs.add(
                    SyncedGroupPref(
                        groupKey = gk,
                        updatedAtEpochMs = ts.coerceAtLeast(1L),
                        deleted = true,
                    ),
                )
            }
        }

        val uxSettings = if (UxPreferencesStore.hasPersistedUxSettings(prefs)) {
            UxPreferencesStore.readUxSettings(prefs)
        } else {
            null
        }
        val vodWatchlist = UxPreferencesStore.readVodWatchlist(prefs, includeDeleted = true)
        val followedProgrammes = UxPreferencesStore.readFollowedProgrammes(prefs, includeDeleted = true)
        val speedTestHistory = UxPreferencesStore.readSpeedTestHistory(prefs)
        val enabledModules = ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.ensureValidSelection()
        val enabledModulesUpdatedAtMs = if (enabledModules != null) {
            val updatedState = updateTombstones { cur ->
                when {
                    // M20: First sync on a fresh device (never explicitly changed via recordModulesChanged)
                    // stamps 1L so any timestamped remote household module selection wins.
                    cur.lastKnownEnabledModules == null -> cur.copy(
                        lastKnownEnabledModules = enabledModules,
                        enabledModulesUpdatedAtMs = 1L,
                    )
                    enabledModules != cur.lastKnownEnabledModules -> cur.copy(
                        lastKnownEnabledModules = enabledModules,
                        enabledModulesUpdatedAtMs = maxOf(exportedAtMs.coerceAtLeast(1L), cur.enabledModulesUpdatedAtMs + 1L),
                    )
                    cur.enabledModulesUpdatedAtMs <= 0L -> cur.copy(enabledModulesUpdatedAtMs = 1L)
                    else -> cur
                }
            }
            updatedState.enabledModulesUpdatedAtMs
        } else {
            0L
        }

        return identity.export(UserSyncPayload(
            exportedAtEpochMs = exportedAtMs,
            deviceId = deviceId,
            profiles = profiles,
            profileDeletionPublishedAtEpochMs = profiles.asSequence()
                .filter { it.deleted && it.updatedAtEpochMs > state.lastSuccessfulUploadEpochMs }
                .associate { it.id to exportedAtMs },
            favorites = favs,
            watchProgress = progress,
            channelPrefs = channelPrefs,
            groupPrefs = groupPrefs,
            uxSettings = uxSettings,
            vodWatchlist = vodWatchlist,
            followedProgrammes = followedProgrammes,
            speedTestHistory = speedTestHistory,
            speedTestClearedAtEpochMs = prefs.getLong(UxPreferenceKeys.KEY_SPEED_TEST_CLEARED),
            enabledAppModules = enabledModules,
            enabledAppModulesUpdatedAtEpochMs = enabledModulesUpdatedAtMs,
        ))
    }

    suspend fun applyMergedPayload(
        merged: UserSyncPayload,
        preSyncLocal: UserSyncPayload? = null,
        snapshotTimestampMs: Long? = null,
        localParentalProtected: Boolean = false,
        allowParentalRelaxations: Boolean = false,
        approvalStillValid: ((Map<String, UserProfileEntity>) -> Boolean)? = null,
    ) = applyMutex.withLock {
        requireCompatiblePayload(merged)
        val localRows = identity.forLocalApply(merged, preSyncLocal)
        val nextFavTombstones = LinkedHashMap<String, Long>()
        val nextFavUpdatedAt = LinkedHashMap<String, Long>()
        val nextProgTombstones = LinkedHashMap<String, Long>()
        val nextProfileTombstones = LinkedHashMap<String, Long>()
        val nextProfileUpdatedAt = LinkedHashMap<String, Long>()
        val nextCpUpdatedAt = LinkedHashMap<String, Long>()
        val nextCpTombstones = LinkedHashMap<String, Long>()
        val nextGpUpdatedAt = LinkedHashMap<String, Long>()
        val nextGpTombstones = LinkedHashMap<String, Long>()

        val incomingProfiles = ArrayList<SyncedProfile>()
        val deletedProfileIds = ArrayList<String>()
        for (p in localRows.profiles) {
            val cleanId = p.id.trim()
            if (cleanId.isEmpty()) continue
            val normalizedProfile = if (cleanId == p.id) p else p.copy(id = cleanId)
            if (normalizedProfile.deleted && cleanId != UserProfileEntity.DEFAULT_ID) {
                deletedProfileIds.add(cleanId)
                nextProfileTombstones[cleanId] = normalizedProfile.updatedAtEpochMs
            } else {
                incomingProfiles.add(normalizedProfile)
                nextProfileUpdatedAt[cleanId] = normalizedProfile.updatedAtEpochMs
            }
        }

        val activeFavs = ArrayList<FavoriteChannelEntity>()
        for (f in localRows.favorites) {
            val k = scopedKey(f.profileId, f.channelId)
            if (f.deleted) {
                nextFavTombstones[k] = f.updatedAtEpochMs
            } else {
                activeFavs.add(
                    FavoriteChannelEntity(
                        channelId = f.channelId,
                        addedEpochSec = f.addedEpochSec,
                        sortOrder = f.sortOrder,
                        profileId = f.profileId,
                    ),
                )
                nextFavUpdatedAt[k] = f.updatedAtEpochMs
            }
        }

        val activeProgress = ArrayList<PlaybackProgressEntity>()
        for (w in localRows.watchProgress) {
            if (w.itemType == "dispatcharr_dvr" || w.itemKey.startsWith("dispatcharr_dvr:")) continue
            val k = scopedKey(w.profileId, w.itemKey)
            if (w.deleted) {
                nextProgTombstones[k] = w.updatedAtEpochMs
            } else {
                activeProgress.add(
                    PlaybackProgressEntity(
                        itemKey = w.itemKey,
                        itemType = w.itemType,
                        itemId = w.itemId,
                        title = w.title,
                        channelId = w.channelId,
                        positionMs = w.positionMs,
                        durationMs = w.durationMs,
                        updatedAtEpochMs = w.updatedAtEpochMs,
                        partIndex = w.partIndex,
                        partPositionMs = w.partPositionMs,
                        profileId = w.profileId,
                        contentRating = w.contentRating,
                    ),
                )
            }
        }

        for (cp in localRows.channelPrefs) {
            if (cp.deleted) {
                nextCpTombstones[cp.channelId] = cp.updatedAtEpochMs
            } else {
                nextCpUpdatedAt[cp.channelId] = cp.updatedAtEpochMs
            }
        }
        for (gp in localRows.groupPrefs) {
            if (gp.deleted) {
                nextGpTombstones[gp.groupKey] = gp.updatedAtEpochMs
            } else {
                nextGpUpdatedAt[gp.groupKey] = gp.updatedAtEpochMs
            }
        }

        var latestTombstonesBeforeTx = UserSyncTombstoneState()
        val deletedProfileSet = HashSet<String>()
        val removedFiles = mutableSetOf<String>()
        val downloadsToPurge = linkedSetOf<String>()
        db.runInWriteTransaction {
            // Read tombstones INSIDE the write transaction so concurrent local mutations right before tx lock are captured (P1-41).
            latestTombstonesBeforeTx = loadTombstones()
            val existingProfilesById = db.userProfileDao().getAll().associateBy { it.id }
            val protectedLocal = localParentalProtected || existingProfilesById.values.any { it.isKidsProfile || it.pinHash.isNotBlank() }
            val approved = allowParentalRelaxations && approvalStillValid?.invoke(existingProfilesById) == true
            val blockedRelaxations = if (protectedLocal && !approved) {
                detectIncomingParentalRelaxations(existingProfilesById.values.toList(), merged)
            } else {
                emptyList()
            }
            // Sync must not report success after a switch, revocation or concurrent PIN edit.
            // Direct callers without an approval retain the existing field-preserving behavior.
            check(approvalStillValid == null || blockedRelaxations.isEmpty()) {
                "Profile protection changed during sync. Review the changes again."
            }
            val blockedDeleteIds = blockedRelaxations
                .filter { it.kind == SyncParentalRelaxationKind.DELETE_KIDS_PROFILE ||
                    it.kind == SyncParentalRelaxationKind.DELETE_PROTECTED_PROFILE }
                .mapTo(HashSet()) { it.profileId }
            val blockedRelaxationIds = blockedRelaxations
                .mapTo(HashSet()) { it.profileId }
            val preSyncProfileIds = preSyncLocal?.profiles
                ?.filterNot { it.deleted }
                ?.mapTo(HashSet()) { it.id }
                .orEmpty()

            val effectiveDeletedProfileIds = deletedProfileIds.filter { pid ->
                if (pid in blockedDeleteIds) return@filter false
                val localModTs = latestTombstonesBeforeTx.profileUpdatedAt[pid] ?: 0L
                val createdDuringSync = preSyncLocal != null && pid in existingProfilesById && pid !in preSyncProfileIds
                !createdDuringSync && (snapshotTimestampMs == null || localModTs <= snapshotTimestampMs)
            }
            for (pid in blockedDeleteIds) {
                nextProfileTombstones.remove(pid)
            }
            for (pid in effectiveDeletedProfileIds) {
                db.userProfileDao().deleteById(pid)
                db.favoriteDao().deleteAll(pid)
                db.playbackProgressDao().deleteForProfile(pid)
                db.recentChannelDao().clearAll(pid)
                if (purgeProfileDownloads != null) {
                    // Preserve the rows needed by the transfer manager, including paused downloads.
                    // Joining a writer inside this transaction could deadlock SQLite.
                    downloadsToPurge.add(pid)
                } else {
                    for (dl in db.vodDownloadDao().getForProfile(pid)) {
                        collectDownloadLocalFiles(dl, removedFiles)
                    }
                    db.vodDownloadDao().deleteForProfile(pid)
                }
                db.plexOfflineProgressOutboxDao().deleteForProfile(pid)
                db.plexDownloadRuleDao().deleteForProfile(pid)
            }

            // M01: detect profiles deleted locally while remote sync I/O was in flight so they are never resurrected.
            val midSyncDeletedProfileIds = HashSet<String>()
            for (p in incomingProfiles) {
                val pid = p.id
                if (pid == UserProfileEntity.DEFAULT_ID) continue
                val existing = existingProfilesById[pid]
                val localDelTs = latestTombstonesBeforeTx.profileTombstones[pid] ?: 0L
                val localModTs = latestTombstonesBeforeTx.profileUpdatedAt[pid] ?: 0L
                val deletedByTombstone = localDelTs > 0L &&
                    localDelTs >= localModTs &&
                    (localDelTs >= p.updatedAtEpochMs || (snapshotTimestampMs != null && localDelTs > snapshotTimestampMs))
                val deletedFromDbMidSync = existing == null && preSyncLocal != null && pid in preSyncProfileIds
                if (deletedByTombstone || deletedFromDbMidSync) {
                    midSyncDeletedProfileIds.add(pid)
                }
            }
            val effectiveDeleteSet = (effectiveDeletedProfileIds + midSyncDeletedProfileIds).toHashSet()
            for (pid in midSyncDeletedProfileIds) {
                val localDelTs = latestTombstonesBeforeTx.profileTombstones[pid] ?: 0L
                nextProfileTombstones[pid] = maxOf(
                    nextProfileTombstones[pid] ?: 0L,
                    localDelTs,
                    (snapshotTimestampMs ?: 0L) + 1L,
                )
                nextProfileUpdatedAt.remove(pid)
            }
            deletedProfileSet.addAll(effectiveDeleteSet)
            val finalProfilesById = LinkedHashMap<String, UserProfileEntity>()
            for (p in incomingProfiles) {
                if (p.id in effectiveDeleteSet) continue
                val existing = existingProfilesById[p.id]
                val localModTs = latestTombstonesBeforeTx.profileUpdatedAt[p.id] ?: 0L
                if (existing != null && snapshotTimestampMs != null && localModTs > snapshotTimestampMs) {
                    finalProfilesById[p.id] = existing
                    nextProfileUpdatedAt[p.id] = localModTs
                } else {
                    val fallbackName = if (p.id == UserProfileEntity.DEFAULT_ID) "Default" else "Profile"
                    val preserveRestrictedFields = existing != null && p.id in blockedRelaxationIds
                    finalProfilesById[p.id] = UserProfileEntity(
                        id = p.id,
                        name = p.name.trim().ifBlank { fallbackName }.take(60),
                        avatarColor = p.avatarColor.trim().ifBlank { "#38BDF8" },
                        isKidsProfile = if (preserveRestrictedFields) existing!!.isKidsProfile else p.isKidsProfile,
                        pinHash = if (preserveRestrictedFields) existing!!.pinHash else p.pinHash,
                        allowedGroupsJson = if (preserveRestrictedFields) existing!!.allowedGroupsJson else p.allowedGroupsJson,
                        countryFilterJson = if (preserveRestrictedFields) existing!!.countryFilterJson else p.countryFilterJson,
                        createdAtEpochMs = p.createdAtEpochMs,
                        plexHomeUserUuid = if (preserveRestrictedFields) existing!!.plexHomeUserUuid
                            else p.effectivePlexHomeUserUuid(existing?.plexHomeUserUuid),
                    )
                    if (preserveRestrictedFields && localModTs > 0L) {
                        nextProfileUpdatedAt[p.id] = localModTs
                    }
                }
            }
            for (pid in blockedDeleteIds) {
                val existing = existingProfilesById[pid] ?: continue
                if (pid !in finalProfilesById) {
                    finalProfilesById[pid] = existing
                    val localModTs = latestTombstonesBeforeTx.profileUpdatedAt[pid] ?: 0L
                    if (localModTs > 0L) nextProfileUpdatedAt[pid] = localModTs
                }
            }
            if (preSyncLocal != null) {
                for ((pid, existing) in existingProfilesById) {
                    if (pid !in finalProfilesById && pid !in effectiveDeleteSet && pid !in preSyncProfileIds) {
                        finalProfilesById[pid] = existing
                        nextProfileTombstones.remove(pid)
                        nextProfileUpdatedAt[pid] = maxOf(
                            latestTombstonesBeforeTx.profileUpdatedAt[pid] ?: 0L,
                            existing.createdAtEpochMs,
                            (snapshotTimestampMs ?: 0L) + 1L,
                        )
                    }
                }
            }
            if (UserProfileEntity.DEFAULT_ID !in finalProfilesById) {
                val existingDefault = existingProfilesById[UserProfileEntity.DEFAULT_ID]
                finalProfilesById[UserProfileEntity.DEFAULT_ID] = existingDefault
                    ?: UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default")
            }
            db.userProfileDao().upsertAll(finalProfilesById.values.toList())

            // Reconcile favorites inside the write transaction so additions/removals made
            // while remote network I/O was in flight are never clobbered.
            val currentFavMap = db.favoriteDao().getAllAcrossProfiles()
                .associateBy { it.profileId to it.channelId }
            val mergedFavMap = LinkedHashMap<Pair<String, String>, FavoriteChannelEntity>(activeFavs.size)
            for (fav in activeFavs) {
                if (fav.profileId !in effectiveDeleteSet) {
                    mergedFavMap[fav.profileId to fav.channelId] = fav
                }
            }
            if (preSyncLocal != null) {
                val preSyncActiveFavKeys = preSyncLocal.favorites
                    .filterNot { it.deleted }
                    .mapTo(HashSet()) { it.profileId to it.channelId }
                for ((key, curFav) in currentFavMap) {
                    if (key.first in effectiveDeleteSet) continue
                    val scoped = scopedKey(key.first, key.second)
                    val localUpdatedAt = latestTombstonesBeforeTx.favoriteUpdatedAt[scoped] ?: 0L
                    val addedDuringSync = key !in preSyncActiveFavKeys
                    val updatedAfterSnap = snapshotTimestampMs != null && localUpdatedAt > snapshotTimestampMs
                    if (addedDuringSync || updatedAfterSnap) {
                        mergedFavMap[key] = curFav
                        nextFavTombstones.remove(scoped)
                        nextFavUpdatedAt[scoped] = maxOf(
                            localUpdatedAt,
                            curFav.addedEpochSec * 1_000L,
                            (snapshotTimestampMs ?: 0L) + 1L,
                        )
                    }
                }
                for (key in preSyncActiveFavKeys) {
                    if (key.first in effectiveDeleteSet) continue
                    if (key !in currentFavMap) {
                        val scoped = scopedKey(key.first, key.second)
                        val localDelTs = latestTombstonesBeforeTx.favoriteTombstones[scoped] ?: 0L
                        mergedFavMap.remove(key)
                        nextFavUpdatedAt.remove(scoped)
                        nextFavTombstones[scoped] = maxOf(localDelTs, (snapshotTimestampMs ?: 0L) + 1L)
                    }
                }
            }
            db.favoriteDao().deleteAllProfiles()
            if (mergedFavMap.isNotEmpty()) db.favoriteDao().upsertAll(mergedFavMap.values.toList())

            // Reconcile watch progress so newer in-flight local playback progress or deletions are preserved.
            val currentProgMap = db.playbackProgressDao().getAllAcrossProfiles()
                .associateBy { it.profileId to it.itemKey }
            val mergedProgMap = LinkedHashMap<Pair<String, String>, PlaybackProgressEntity>(activeProgress.size)
            for (prog in activeProgress) {
                if (prog.profileId !in effectiveDeleteSet) {
                    mergedProgMap[prog.profileId to prog.itemKey] = prog
                }
            }
            if (preSyncLocal != null) {
                val preSyncActiveProgKeys = preSyncLocal.watchProgress
                    .filterNot { it.deleted }
                    .mapTo(HashSet()) { it.profileId to it.itemKey }
                for (key in preSyncActiveProgKeys) {
                    if (key.first in effectiveDeleteSet) continue
                    if (key !in currentProgMap) {
                        val scoped = scopedKey(key.first, key.second)
                        val localDelTs = latestTombstonesBeforeTx.progressTombstones[scoped] ?: 0L
                        val deletedAt = maxOf(localDelTs, (snapshotTimestampMs ?: 0L) + 1L)
                        val candidate = mergedProgMap[key]
                        if (candidate == null || candidate.updatedAtEpochMs <= deletedAt) {
                            mergedProgMap.remove(key)
                            nextProgTombstones[scoped] = deletedAt
                        }
                    }
                }
            }
            for ((key, curProg) in currentProgMap) {
                if (key.first in effectiveDeleteSet) continue
                val scoped = scopedKey(key.first, key.second)
                val deletedAt = nextProgTombstones[scoped]
                val newerThanSnap = snapshotTimestampMs != null && curProg.updatedAtEpochMs > snapshotTimestampMs
                val newerThanMerged = mergedProgMap[key]?.let { curProg.updatedAtEpochMs > it.updatedAtEpochMs } ?: false
                if ((newerThanSnap || newerThanMerged) && (deletedAt == null || curProg.updatedAtEpochMs >= deletedAt)) {
                    mergedProgMap[key] = curProg
                    nextProgTombstones.remove(scoped)
                }
                // A rating found while the sync was running does not change the row's timestamp.
                mergedProgMap[key]?.takeIf { it.contentRating.isBlank() && curProg.contentRating.isNotBlank() }?.let {
                    mergedProgMap[key] = it.copy(contentRating = curProg.contentRating)
                }
            }
            for ((scoped, delTs) in latestTombstonesBeforeTx.progressTombstones) {
                val (pid, itemKey) = splitScopedKey(scoped)
                val pairKey = pid to itemKey
                val candidate = mergedProgMap[pairKey]
                if (candidate != null && candidate.updatedAtEpochMs <= delTs) {
                    mergedProgMap.remove(pairKey)
                }
                if (pairKey in currentProgMap && currentProgMap.getValue(pairKey).updatedAtEpochMs <= delTs) {
                    db.playbackProgressDao().deleteByKey(itemKey, pid)
                }
            }
            for (w in localRows.watchProgress) {
                if (w.itemType == "dispatcharr_dvr" || w.itemKey.startsWith("dispatcharr_dvr:")) continue
                val key = w.profileId to w.itemKey
                if (w.deleted && key in currentProgMap && key !in mergedProgMap) {
                    db.playbackProgressDao().deleteByKey(w.itemKey, w.profileId)
                }
            }
            if (mergedProgMap.isNotEmpty()) db.playbackProgressDao().upsertAll(mergedProgMap.values.toList())

            // Reconcile channelPrefs and groupPrefs so concurrent local edits or resets/deletions
            // made while sync network I/O was in flight are preserved rather than overwritten.
            val currentCpMap = db.channelPrefDao().getAll().associateBy { it.channelId }
            val preSyncActiveCpMap = preSyncLocal?.channelPrefs
                ?.filterNot { it.deleted }
                ?.associateBy { it.channelId }
                .orEmpty()
            val cpUpserts = LinkedHashMap<String, ChannelPrefEntity>()
            val cpDeletes = HashSet<String>()
            for (cp in localRows.channelPrefs) {
                val localModTs = maxOf(
                    latestTombstonesBeforeTx.channelPrefUpdatedAt[cp.channelId] ?: 0L,
                    latestTombstonesBeforeTx.channelPrefTombstones[cp.channelId] ?: 0L,
                )
                val updatedAfterSnap = snapshotTimestampMs != null && localModTs > snapshotTimestampMs
                val currentLocal = currentCpMap[cp.channelId]
                val currentNormalized = currentLocal?.toNormalizedForSyncComparison()
                val preSyncEntity = preSyncActiveCpMap[cp.channelId]?.toEntity()
                val modifiedLocallyMidSync = preSyncLocal != null && when {
                    preSyncEntity == null && currentLocal?.isDefault() == true -> false
                    else -> currentNormalized != preSyncEntity
                }
                if (updatedAfterSnap || modifiedLocallyMidSync) {
                    val effectiveTs = maxOf(localModTs, (snapshotTimestampMs ?: 0L) + 1L)
                    if (currentLocal != null) {
                        cpUpserts[cp.channelId] = currentLocal
                        nextCpUpdatedAt[cp.channelId] = effectiveTs
                        nextCpTombstones.remove(cp.channelId)
                    } else {
                        cpDeletes.add(cp.channelId)
                        nextCpTombstones[cp.channelId] = effectiveTs
                        nextCpUpdatedAt.remove(cp.channelId)
                    }
                } else if (cp.deleted) {
                    if (cp.channelId in currentCpMap) {
                        cpDeletes.add(cp.channelId)
                    }
                } else {
                    cpUpserts[cp.channelId] = cp.toEntity(currentLocal)
                }
            }
            if (preSyncLocal != null) {
                for ((cid, curCp) in currentCpMap) {
                    if (cid !in cpUpserts && cid !in cpDeletes) {
                        val localModTs = latestTombstonesBeforeTx.channelPrefUpdatedAt[cid] ?: 0L
                        val addedMidSync = cid !in preSyncActiveCpMap && !curCp.isDefault()
                        val updatedAfterSnap = snapshotTimestampMs != null && localModTs > snapshotTimestampMs
                        if (addedMidSync || updatedAfterSnap) {
                            cpUpserts[cid] = curCp
                            nextCpUpdatedAt[cid] = maxOf(localModTs, (snapshotTimestampMs ?: 0L) + 1L)
                            nextCpTombstones.remove(cid)
                        }
                    }
                }
            }
            if (cpDeletes.isNotEmpty()) {
                for (chunk in cpDeletes.chunked(450)) {
                    db.channelPrefDao().deleteByIds(chunk)
                }
            }
            if (cpUpserts.isNotEmpty()) {
                db.channelPrefDao().upsertAll(cpUpserts.values.toList())
            }

            val currentGpMap = db.groupPrefDao().getAll().associateBy { it.groupKey }
            val preSyncActiveGpMap = preSyncLocal?.groupPrefs
                ?.filterNot { it.deleted }
                ?.associateBy { it.groupKey }
                .orEmpty()
            val finalGpMap = LinkedHashMap<String, GroupPrefEntity>(currentGpMap)
            var gpDeletedAny = false
            for (gp in localRows.groupPrefs) {
                val localModTs = maxOf(
                    latestTombstonesBeforeTx.groupPrefUpdatedAt[gp.groupKey] ?: 0L,
                    latestTombstonesBeforeTx.groupPrefTombstones[gp.groupKey] ?: 0L,
                )
                val updatedAfterSnap = snapshotTimestampMs != null && localModTs > snapshotTimestampMs
                val currentLocal = currentGpMap[gp.groupKey]
                val preSyncEntity = preSyncActiveGpMap[gp.groupKey]?.toEntity()
                val modifiedLocallyMidSync = preSyncLocal != null && currentLocal != preSyncEntity
                if (updatedAfterSnap || modifiedLocallyMidSync) {
                    val effectiveTs = maxOf(localModTs, (snapshotTimestampMs ?: 0L) + 1L)
                    if (currentLocal != null) {
                        finalGpMap[gp.groupKey] = currentLocal
                        nextGpUpdatedAt[gp.groupKey] = effectiveTs
                        nextGpTombstones.remove(gp.groupKey)
                    } else {
                        if (finalGpMap.remove(gp.groupKey) != null) gpDeletedAny = true
                        nextGpTombstones[gp.groupKey] = effectiveTs
                        nextGpUpdatedAt.remove(gp.groupKey)
                    }
                } else if (gp.deleted) {
                    if (finalGpMap.remove(gp.groupKey) != null) {
                        gpDeletedAny = true
                    }
                } else {
                    finalGpMap[gp.groupKey] = gp.toEntity()
                }
            }
            if (preSyncLocal != null) {
                val mergedGpKeys = localRows.groupPrefs.mapTo(HashSet(localRows.groupPrefs.size)) { it.groupKey }
                for (gk in currentGpMap.keys) {
                    if (gk !in mergedGpKeys) {
                        val localModTs = latestTombstonesBeforeTx.groupPrefUpdatedAt[gk] ?: 0L
                        val addedMidSync = gk !in preSyncActiveGpMap
                        val updatedAfterSnap = snapshotTimestampMs != null && localModTs > snapshotTimestampMs
                        if (addedMidSync || updatedAfterSnap) {
                            nextGpUpdatedAt[gk] = maxOf(localModTs, (snapshotTimestampMs ?: 0L) + 1L)
                            nextGpTombstones.remove(gk)
                        }
                    }
                }
            }
            if (gpDeletedAny) {
                db.groupPrefDao().deleteAll()
                if (finalGpMap.isNotEmpty()) {
                    db.groupPrefDao().upsertAll(finalGpMap.values.toList())
                }
            } else if (finalGpMap.isNotEmpty()) {
                db.groupPrefDao().upsertAll(finalGpMap.values.toList())
            }
            // A relock or profile switch during suspended writes invalidates the approval.
            // Compare the reviewed snapshot, not the profiles modified by this transaction.
            check(!approved || approvalStillValid?.invoke(existingProfilesById) == true) {
                "Profile protection changed during sync. Review the changes again."
            }
        }

        if (removedFiles.isNotEmpty()) {
            val retainedPaths = HashSet<String>()
            for (dl in db.vodDownloadDao().getAll()) {
                collectDownloadLocalFiles(dl, retainedPaths)
            }
            for (file in removedFiles) {
                if (file.isNotBlank() && file !in retainedPaths) deleteDownloadFile(file)
            }
        }

        updateTombstones { latestNow ->
            // Merge any concurrent tombstone/timestamp mutations recorded while db.runInWriteTransaction was executing.
            for ((k, ts) in latestNow.favoriteTombstones) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.favoriteTombstones[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts >= (nextFavUpdatedAt[k] ?: 0L)) {
                    nextFavTombstones[k] = maxOf(nextFavTombstones[k] ?: 0L, ts)
                    nextFavUpdatedAt.remove(k)
                }
            }
            for ((k, ts) in latestNow.favoriteUpdatedAt) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.favoriteUpdatedAt[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts > (nextFavTombstones[k] ?: 0L)) {
                    nextFavUpdatedAt[k] = maxOf(nextFavUpdatedAt[k] ?: 0L, ts)
                    nextFavTombstones.remove(k)
                }
            }
            for ((k, ts) in latestNow.profileTombstones) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.profileTombstones[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts >= (nextProfileUpdatedAt[k] ?: 0L)) {
                    nextProfileTombstones[k] = maxOf(nextProfileTombstones[k] ?: 0L, ts)
                    nextProfileUpdatedAt.remove(k)
                }
            }
            for ((k, ts) in latestNow.profileUpdatedAt) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.profileUpdatedAt[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts > (nextProfileTombstones[k] ?: 0L)) {
                    nextProfileUpdatedAt[k] = maxOf(nextProfileUpdatedAt[k] ?: 0L, ts)
                    nextProfileTombstones.remove(k)
                }
            }
            for ((k, ts) in latestNow.progressTombstones) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.progressTombstones[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if (changedDuringApply || afterSnap) {
                    nextProgTombstones[k] = maxOf(nextProgTombstones[k] ?: 0L, ts)
                }
            }
            for ((k, ts) in latestNow.channelPrefTombstones) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.channelPrefTombstones[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts >= (nextCpUpdatedAt[k] ?: 0L)) {
                    nextCpTombstones[k] = maxOf(nextCpTombstones[k] ?: 0L, ts)
                    nextCpUpdatedAt.remove(k)
                }
            }
            for ((k, ts) in latestNow.channelPrefUpdatedAt) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.channelPrefUpdatedAt[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts > (nextCpTombstones[k] ?: 0L)) {
                    nextCpUpdatedAt[k] = maxOf(nextCpUpdatedAt[k] ?: 0L, ts)
                    nextCpTombstones.remove(k)
                }
            }
            for ((k, ts) in latestNow.groupPrefTombstones) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.groupPrefTombstones[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts >= (nextGpUpdatedAt[k] ?: 0L)) {
                    nextGpTombstones[k] = maxOf(nextGpTombstones[k] ?: 0L, ts)
                    nextGpUpdatedAt.remove(k)
                }
            }
            for ((k, ts) in latestNow.groupPrefUpdatedAt) {
                val changedDuringApply = ts != latestTombstonesBeforeTx.groupPrefUpdatedAt[k]
                val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                if ((changedDuringApply || afterSnap) && ts > (nextGpTombstones[k] ?: 0L)) {
                    nextGpUpdatedAt[k] = maxOf(nextGpUpdatedAt[k] ?: 0L, ts)
                    nextGpTombstones.remove(k)
                }
            }
            UserSyncTombstoneState(
                favoriteTombstones = nextFavTombstones,
                progressTombstones = nextProgTombstones,
                profileTombstones = nextProfileTombstones,
                favoriteUpdatedAt = nextFavUpdatedAt,
                channelPrefUpdatedAt = nextCpUpdatedAt,
                groupPrefUpdatedAt = nextGpUpdatedAt,
                profileUpdatedAt = nextProfileUpdatedAt,
                lastKnownEnabledModules = latestNow.lastKnownEnabledModules,
                enabledModulesUpdatedAtMs = latestNow.enabledModulesUpdatedAtMs,
                channelPrefTombstones = nextCpTombstones,
                groupPrefTombstones = nextGpTombstones,
                lastSuccessfulUploadEpochMs = latestNow.lastSuccessfulUploadEpochMs,
            )
        }

        localRows.uxSettings?.let { incomingUx ->
            val currentUx = if (UxPreferencesStore.hasPersistedUxSettings(prefs)) {
                UxPreferencesStore.readUxSettings(prefs)
            } else {
                null
            }
            val keepLocalUx = snapshotTimestampMs != null &&
                currentUx != null &&
                currentUx.updatedAtEpochMs > snapshotTimestampMs &&
                currentUx.updatedAtEpochMs >= incomingUx.updatedAtEpochMs
            val effectiveUx = if (keepLocalUx) currentUx!! else incomingUx.normalized()
            if (!keepLocalUx) {
                UxPreferencesStore.writeUxSettings(prefs, effectiveUx, updatedAtMs = effectiveUx.updatedAtEpochMs)
            }
            IptvHttpClient.configureDoh(effectiveUx.dohEnabled, effectiveUx.dohProvider)
        }

        UxPreferencesStore.withPersonalizationLock {
            if (localRows.vodWatchlist.isNotEmpty() || deletedProfileSet.isNotEmpty()) {
                val before = preSyncLocal?.vodWatchlist?.associateBy { it.profileId to it.itemKey }
                val localInFlight = if (before != null || snapshotTimestampMs != null) {
                    UxPreferencesStore.readVodWatchlist(prefs, includeDeleted = true)
                        .filter { it.profileId !in deletedProfileSet && (if (before != null) before[it.profileId to it.itemKey] != it else it.updatedAtEpochMs >= checkNotNull(snapshotTimestampMs)) }
                } else {
                    emptyList()
                }
                val edited = localInFlight.mapTo(hashSetOf()) { it.profileId to it.itemKey }
                val filteredMerged = localRows.vodWatchlist.filter { it.profileId !in deletedProfileSet && (it.profileId to it.itemKey) !in edited }
                val finalWatchlist = mergeByKey(
                    local = localInFlight,
                    remote = filteredMerged,
                    keyOf = { it.profileId to it.itemKey },
                    timestampOf = { it.updatedAtEpochMs },
                    tieBreak = { a, b -> if (a.deleted != b.deleted) (if (a.deleted) a else b) else if (a.addedAtEpochMs >= b.addedAtEpochMs) a else b },
                )
                UxPreferencesStore.replaceVodWatchlistAll(prefs, finalWatchlist)
            }

            if (localRows.followedProgrammes.isNotEmpty() || deletedProfileSet.isNotEmpty()) {
                val before = preSyncLocal?.followedProgrammes?.associateBy { it.profileId to it.id }
                val localInFlight = if (before != null || snapshotTimestampMs != null) {
                    UxPreferencesStore.readFollowedProgrammes(prefs, includeDeleted = true)
                        .filter { it.profileId !in deletedProfileSet && (if (before != null) before[it.profileId to it.id] != it else it.updatedAtEpochMs >= checkNotNull(snapshotTimestampMs)) }
                } else {
                    emptyList()
                }
                val edited = localInFlight.mapTo(hashSetOf()) { it.profileId to it.id }
                val filteredMerged = localRows.followedProgrammes.filter { it.profileId !in deletedProfileSet && (it.profileId to it.id) !in edited }
                val finalFollowed = mergeByKey(
                    local = localInFlight,
                    remote = filteredMerged,
                    keyOf = { it.profileId to it.id },
                    timestampOf = { it.updatedAtEpochMs },
                    tieBreak = { a, b -> if (a.deleted != b.deleted) (if (a.deleted) a else b) else if (a.titleQuery <= b.titleQuery) a else b },
                )
                UxPreferencesStore.replaceFollowedProgrammesAll(prefs, finalFollowed)
            }
        }

        if (localRows.speedTestHistory.isNotEmpty() || localRows.speedTestClearedAtEpochMs > 0L) {
            UxPreferencesStore.mergeSpeedTests(prefs, localRows.speedTestHistory, localRows.speedTestClearedAtEpochMs)
        }

        localRows.enabledAppModules?.let { incomingModules ->
            val currentModules = ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.ensureValidSelection()
            val modifiedInFlight = preSyncLocal != null && currentModules != preSyncLocal.enabledAppModules?.ensureValidSelection()
            if (!modifiedInFlight) {
                val normalized = incomingModules.ensureValidSelection()
                ModuleGatingPolicy.persistModules(prefs, normalized)
                updateTombstones { cur ->
                    cur.copy(
                        lastKnownEnabledModules = normalized,
                        enabledModulesUpdatedAtMs = maxOf(
                            cur.enabledModulesUpdatedAtMs,
                            localRows.enabledAppModulesUpdatedAtEpochMs,
                        ),
                    )
                }
            } else if (currentModules != null) {
                updateTombstones { cur ->
                    cur.copy(
                        lastKnownEnabledModules = currentModules,
                        enabledModulesUpdatedAtMs = maxOf(
                            cur.enabledModulesUpdatedAtMs,
                            (snapshotTimestampMs ?: 0L) + 1L,
                        ),
                    )
                }
            }
        }

        // Only purge accepted tombstones after all protection checks and a successful commit.
        // A rollback must never delete media and an interrupted sync must not strand it.
        // Media that cannot be removed now keeps its download rows, and the profile tombstone
        // brings it back here on the next sync, so it must not fail the rest of this one.
        if (purgeProfileDownloads != null && downloadsToPurge.isNotEmpty()) {
            withContext(NonCancellable) {
                for (pid in downloadsToPurge) {
                    try {
                        purgeProfileDownloads.invoke(pid)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        continue
                    }
                }
            }
        }
    }

    suspend fun syncNow(
        configOverride: UserSyncConfig? = null,
        smbConfigOverride: SmbDvrConfig? = null,
        deviceId: String = "dialbird",
        localParentalProtected: Boolean = false,
        allowParentalRelaxations: Boolean = false,
        displayedReviewId: Long? = null,
        isApprovalCurrent: () -> Boolean = { true },
    ): UserSyncResult = withContext(ioDispatcher) {
        // Serialize concurrent sync callers on the same device to avoid lost-update races (P1-41).
        syncMutex.withLock {
            val config = configOverride ?: secretProvider.getUserSyncConfig() ?: return@withLock UserSyncResult.NotConfigured
            if (!config.isConfigured) return@withLock UserSyncResult.NotConfigured
            syncConfiguredHint = true

            var loadedSmbConfig: SmbDvrConfig? = null
            var lastAttemptedPayload: UserSyncPayload? = null
            try {
                var attempt = 0
                while (true) {
                    val timestamp = nowMs()
                    val localProfilesSnapshot = db.userProfileDao().getAll()
                    val protectedLocal = localParentalProtected || localProfilesSnapshot.any { it.isKidsProfile || it.pinHash.isNotBlank() }
                    var approvedReview: ProfileReview? = null
                    fun reviewRequired(merged: UserSyncPayload, envelope: String?): UserSyncResult.ParentalConfirmationRequired? {
                        if (!protectedLocal) return null
                        val changes = detectIncomingParentalRelaxations(localProfilesSnapshot, merged)
                        if (changes.isEmpty()) return null
                        val digest = envelope?.encodeUtf8()?.sha256()
                        val local = localProfilesSnapshot.associateBy { it.id }
                        val review = pendingReview
                        if (allowParentalRelaxations && review != null && review.remoteDigest == digest &&
                            displayedReviewId == review.id &&
                            review.local == local && review.incoming == merged.profiles && isApprovalCurrent()
                        ) {
                            approvedReview = review
                            return null
                        }
                        // Allocate the ID with the snapshot, even if cancellation prevents the UI
                        // from seeing this result. An older prompt can never approve the new file.
                        val id = ++reviewSequence
                        pendingReview = ProfileReview(id, digest, local, merged.profiles.toList())
                        return UserSyncResult.ParentalConfirmationRequired(changes, merged, timestamp, id)
                    }
                    val approvalStillValid: (Map<String, UserProfileEntity>) -> Boolean = { current ->
                        approvedReview?.local == current && isApprovalCurrent()
                    }
                    val localPayload = exportLocalPayload(deviceId = deviceId, exportedAtMs = timestamp)
                    if (config.backend == UserSyncBackend.NONE) return@withLock UserSyncResult.NotConfigured

                    if (config.backend == UserSyncBackend.SMB_NAS) {
                        val smbCfg = (smbConfigOverride ?: secretProvider.getSmbDvrConfig()
                            ?: throw IOException("SMB NAS DVR configuration is required for SMB sync")).also {
                            loadedSmbConfig = it
                        }
                        if (!smbCfg.isConfigured) throw IOException("SMB NAS is not configured")
                        val cleanSyncPath = SmbRecordingStorage.sanitizeRelativeFilePath(config.smbRelativePath)
                            ?: throw IOException("Invalid SMB sync file path")
                        val slashIdx = cleanSyncPath.lastIndexOf('\\')
                        val lockPath = if (slashIdx >= 0) {
                            cleanSyncPath.substring(0, slashIdx + 1) + ".dialbird-sync.lock"
                        } else {
                            ".dialbird-sync.lock"
                        }
                        val shareLockKey = "${smbCfg.host.trim().lowercase()}|${smbCfg.share.trim().lowercase()}|$lockPath"
                        var lockedFailure: Throwable? = null
                        var mergedResult: UserSyncPayload? = null
                        var pendingConfirmation: UserSyncResult.ParentalConfirmationRequired? = null
                        // M03: serialize cross-device SMB user sync read-merge-write under an exclusive NAS lock.
                        val lockedOk = SmbRecordingStorage.withProcessShareLock(
                            lockKey = shareLockKey,
                            fallback = { block -> block() },
                        ) {
                            SmbRecordingStorage.withExclusiveIndexLockSession(
                                config = smbCfg,
                                lockRelativePath = lockPath,
                            ) { session ->
                                try {
                                    val remoteEnvelope = when (val res = session.readTextFileResult(cleanSyncPath, ConfigBackupCodec.MAX_BACKUP_BYTES)) {
                                        is SmbTextReadResult.Found -> res.text
                                        SmbTextReadResult.NotFound -> null
                                        SmbTextReadResult.ReadError -> throw IOException("Failed to read SMB sync file")
                                    }
                                    var keySession: com.dialbird.app.data.config.DecryptedBackupSession? = null
                                    try {
                                        val remotePayload = remoteEnvelope?.let { env ->
                                            val sessionDec = ConfigBackupCodec.decryptBackupJsonWithReusableKey(env, config.syncPassphrase)
                                            keySession = sessionDec
                                            syncPayloadJson.decodeFromString<UserSyncPayload>(sessionDec.plaintextJson)
                                        }
                                        val merged = if (remotePayload != null) {
                                            mergeSyncPayloads(localPayload, remotePayload).copy(
                                                exportedAtEpochMs = timestamp,
                                                deviceId = deviceId,
                                            )
                                        } else {
                                            localPayload
                                        }
                                        pendingConfirmation = reviewRequired(merged, remoteEnvelope)
                                        if (pendingConfirmation != null) return@withExclusiveIndexLockSession true
                                        lastAttemptedPayload = merged
                                        val encryptedEnvelope = encryptWithinSizeLimit(merged) { encoded ->
                                            keySession?.let {
                                                ConfigBackupCodec.encryptCompressedBackupJsonWithKey(encoded, it, config.syncPassphrase)
                                            } ?: ConfigBackupCodec.encryptCompressedBackupJson(encoded, config.syncPassphrase)
                                        }
                                        check(approvedReview == null || isApprovalCurrent()) {
                                            "Profile approval expired before upload."
                                        }
                                        if (!session.writeTextFileAtomic(cleanSyncPath, encryptedEnvelope)) {
                                            throw IOException("Failed to write encrypted sync file to SMB NAS")
                                        }
                                        mergedResult = merged
                                        true
                                    } finally {
                                        keySession?.close()
                                    }
                                } catch (t: Throwable) {
                                    lockedFailure = t
                                    false
                                }
                            }
                        }
                        lockedFailure?.let { throw it }
                        pendingConfirmation?.let { return@withLock it }
                        val finalMerged = if (lockedOk) mergedResult else null
                        if (finalMerged == null) {
                            throw IOException("Failed to acquire exclusive SMB sync lock on NAS")
                        }
                        applyMergedPayload(
                            merged = finalMerged,
                            preSyncLocal = localPayload,
                            snapshotTimestampMs = timestamp,
                            localParentalProtected = localParentalProtected,
                            allowParentalRelaxations = allowParentalRelaxations,
                            approvalStillValid = approvalStillValid,
                        )
                        pendingReview = null
                        updateTombstones { cur ->
                            cur.copy(lastSuccessfulUploadEpochMs = maxOf(cur.lastSuccessfulUploadEpochMs, timestamp))
                        }
                        return@withLock UserSyncResult.Success(
                            mergedPayload = finalMerged,
                            syncedAtEpochMs = timestamp,
                        )
                    }

                    var remoteEtag: String? = null
                    var remoteLastModified: String? = null
                    val readRes = webDavTransport.readTextWithEtag(config, DEFAULT_WEBDAV_SYNC_FILE)
                    remoteEtag = readRes.etag
                    remoteLastModified = readRes.lastModified
                    val remoteEnvelope: String? = readRes.text

                    var keySession: com.dialbird.app.data.config.DecryptedBackupSession? = null
                    var remotePayload: UserSyncPayload? = null
                    val encryptedEnvelope = try {
                        remotePayload = remoteEnvelope?.let { env ->
                            val sessionDec = ConfigBackupCodec.decryptBackupJsonWithReusableKey(env, config.syncPassphrase)
                            keySession = sessionDec
                            syncPayloadJson.decodeFromString<UserSyncPayload>(sessionDec.plaintextJson)
                        }

                        val merged = if (remotePayload != null) {
                            mergeSyncPayloads(localPayload, remotePayload).copy(
                                exportedAtEpochMs = timestamp,
                                deviceId = deviceId,
                            )
                        } else {
                            localPayload
                        }
                        reviewRequired(merged, remoteEnvelope)?.let { return@withLock it }
                        lastAttemptedPayload = merged

                        encryptWithinSizeLimit(merged) { encoded ->
                            keySession?.let {
                                ConfigBackupCodec.encryptCompressedBackupJsonWithKey(encoded, it, config.syncPassphrase)
                            } ?: ConfigBackupCodec.encryptCompressedBackupJson(encoded, config.syncPassphrase)
                        }
                    } finally {
                        keySession?.close()
                    }
                    val merged = lastAttemptedPayload!!

                    try {
                        check(approvedReview == null || isApprovalCurrent()) {
                            "Profile approval expired before upload."
                        }
                        webDavTransport.writeText(
                            config = config,
                            relativePath = DEFAULT_WEBDAV_SYNC_FILE,
                            content = encryptedEnvelope,
                            expectedEtag = remoteEtag,
                            createOnly = remoteEnvelope == null,
                            expectedLastModified = remoteLastModified,
                        )
                    } catch (e: WebDavSyncTransport.WebDavPreconditionFailedException) {
                        if (attempt < MAX_WEBDAV_PRECONDITION_RETRIES) {
                            attempt++
                            continue
                        }
                        throw e
                    }

                    applyMergedPayload(
                        merged = merged,
                        preSyncLocal = localPayload,
                        snapshotTimestampMs = timestamp,
                        localParentalProtected = localParentalProtected,
                        allowParentalRelaxations = allowParentalRelaxations,
                        approvalStillValid = approvalStillValid,
                    )
                    pendingReview = null
                    updateTombstones { cur ->
                        cur.copy(lastSuccessfulUploadEpochMs = maxOf(cur.lastSuccessfulUploadEpochMs, timestamp))
                    }
                    return@withLock UserSyncResult.Success(
                        mergedPayload = merged,
                        syncedAtEpochMs = timestamp,
                    )
                }
                @Suppress("UNREACHABLE_CODE")
                error("Unreachable")
            } catch (c: CancellationException) {
                throw c
            } catch (e: BackupValidationException) {
                if (e.code == BackupValidationError.TOO_LARGE) {
                    val detail = lastAttemptedPayload?.let(::describeOversizedSyncPayload)
                        ?: "Sync payload exceeds the 2 MiB size limit."
                    UserSyncResult.Failed(detail)
                } else {
                    UserSyncResult.Failed((e.message ?: "Sync validation failed").take(240))
                }
            } catch (t: Throwable) {
                val safeReason = t.message?.let { raw ->
                    val extraSecrets = buildList {
                        config.syncPassphrase.takeIf { it.isNotEmpty() }?.let(::add)
                        config.webDavUsername.takeIf { it.isNotEmpty() }?.let(::add)
                        config.webDavPassword.takeIf { it.isNotEmpty() }?.let(::add)
                        config.webDavBaseUrl.takeIf { it.isNotEmpty() }?.let(::add)
                        loadedSmbConfig?.username?.takeIf { it.isNotEmpty() }?.let(::add)
                        loadedSmbConfig?.password?.takeIf { it.isNotEmpty() }?.let(::add)
                    }
                    val scrubbedUrls = CredentialRedactor.redactUrlsInText(raw)
                    CredentialRedactor.redactSecretsForLog(
                        text = scrubbedUrls,
                        secrets = extraSecrets + StreamUrlResolver.activeConfiguredSecrets(),
                    ).take(240)
                } ?: "Sync failed"
                UserSyncResult.Failed(safeReason)
            }
        }
    }

    companion object {
        private const val PREF_SYNC_TOMBSTONES = "user_sync_tombstones_v1"
        private const val MAX_WEBDAV_PRECONDITION_RETRIES = 3
        const val DEFAULT_WEBDAV_SYNC_FILE = "dialbird-sync.enc.json"
        const val TOMBSTONE_TTL_MS = 90L * 24L * 60L * 60L * 1000L
        const val MAX_PROGRESS_TOMBSTONES = 2_000
        const val MAX_CHANNEL_PREF_TIMESTAMPS = 2_000
        const val MAX_FAVORITE_UPDATED_TIMESTAMPS = 2_000
        const val MAX_FAVORITE_TOMBSTONES = 500
        const val MAX_GROUP_PREF_TIMESTAMPS = 500
        const val MAX_PROFILE_TOMBSTONES = 500
        const val MAX_UNSYNCED_TOMBSTONE_ENTRIES = ConfigBackupCodec.MAX_CHANNEL_PREFS

        private fun pruneTimestampMap(
            map: Map<String, Long>,
            maxEntries: Int,
            cutoffMs: Long,
            protectAfterMs: Long? = null,
            hardCap: Int = MAX_UNSYNCED_TOMBSTONE_ENTRIES,
        ): Map<String, Long> {
            if (map.isEmpty()) return map
            if (protectAfterMs != null) {
                val protectedEntries = ArrayList<Map.Entry<String, Long>>()
                val syncedEntries = ArrayList<Map.Entry<String, Long>>()
                for (entry in map.entries) {
                    if (entry.value > protectAfterMs) {
                        protectedEntries.add(entry)
                    } else if (cutoffMs <= 0L || entry.value >= cutoffMs) {
                        syncedEntries.add(entry)
                    }
                }
                val keptProtected = if (protectedEntries.size <= hardCap) {
                    protectedEntries
                } else {
                    protectedEntries.sortedByDescending { it.value }.take(hardCap)
                }
                val keptSynced = if (syncedEntries.size <= maxEntries) {
                    syncedEntries
                } else {
                    syncedEntries.sortedByDescending { it.value }.take(maxEntries)
                }
                val totalSize = keptProtected.size + keptSynced.size
                if (totalSize == map.size) return map
                return LinkedHashMap<String, Long>(totalSize).apply {
                    for (e in keptProtected) put(e.key, e.value)
                    for (e in keptSynced) put(e.key, e.value)
                }
            }
            val filtered = if (cutoffMs > 0L) {
                map.entries.filter { it.value >= cutoffMs }
            } else {
                map.entries.toList()
            }
            if (filtered.size <= maxEntries) {
                return if (filtered.size == map.size) map
                else LinkedHashMap<String, Long>(filtered.size).apply {
                    for (e in filtered) put(e.key, e.value)
                }
            }
            val top = filtered.sortedByDescending { it.value }.take(maxEntries)
            return LinkedHashMap<String, Long>(top.size).apply {
                for (e in top) put(e.key, e.value)
            }
        }

        internal fun sanitizeTombstones(
            state: UserSyncTombstoneState,
            nowEpochMs: Long,
            protectUnsynced: Boolean = false,
        ): UserSyncTombstoneState {
            val cutoffMs = if (nowEpochMs > TOMBSTONE_TTL_MS) nowEpochMs - TOMBSTONE_TTL_MS else 0L
            val protectAfterMs = if (protectUnsynced) state.lastSuccessfulUploadEpochMs else null
            return state.copy(
                favoriteTombstones = pruneTimestampMap(state.favoriteTombstones, MAX_FAVORITE_TOMBSTONES, cutoffMs, protectAfterMs),
                progressTombstones = pruneTimestampMap(state.progressTombstones, MAX_PROGRESS_TOMBSTONES, cutoffMs, protectAfterMs),
                profileTombstones = pruneTimestampMap(state.profileTombstones, MAX_PROFILE_TOMBSTONES, cutoffMs, protectAfterMs),
                favoriteUpdatedAt = pruneTimestampMap(state.favoriteUpdatedAt, MAX_FAVORITE_UPDATED_TIMESTAMPS, cutoffMs, protectAfterMs),
                channelPrefUpdatedAt = pruneTimestampMap(state.channelPrefUpdatedAt, MAX_CHANNEL_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
                groupPrefUpdatedAt = pruneTimestampMap(state.groupPrefUpdatedAt, MAX_GROUP_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
                profileUpdatedAt = pruneTimestampMap(state.profileUpdatedAt, MAX_PROFILE_TOMBSTONES, cutoffMs, protectAfterMs),
                channelPrefTombstones = pruneTimestampMap(state.channelPrefTombstones, MAX_CHANNEL_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
                groupPrefTombstones = pruneTimestampMap(state.groupPrefTombstones, MAX_GROUP_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
            )
        }

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

        private fun parseAllowedGroupsForSync(rawJson: String?): Set<String> {
            val clean = rawJson?.trim().orEmpty()
            if (clean.isEmpty()) return emptySet()
            val arr = runCatching { json.parseToJsonElement(clean) as? JsonArray }.getOrNull()
            return if (arr != null) {
                arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }.toSet()
            } else {
                clean.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
        }

        private fun parseCountryFilterForSync(rawJson: String?): CountryFilterConfig? {
            val clean = rawJson?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val elem = runCatching { json.parseToJsonElement(clean) }.getOrNull()
            return when (elem) {
                is JsonArray -> {
                    val codes = CountryChannelFilter.normalizeAllowedSet(
                        elem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    )
                    if (codes.isEmpty()) null else CountryFilterConfig(allowedCountries = codes, includeUntagged = false)
                }
                is JsonObject -> {
                    val rawCodes = ((elem["allowedCountries"] as? JsonArray) ?: (elem["countries"] as? JsonArray))
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        .orEmpty()
                    val codes = CountryChannelFilter.normalizeAllowedSet(rawCodes)
                    if (codes.isEmpty()) null else {
                        val mode = (elem["mode"] as? JsonPrimitive)?.contentOrNull
                            ?.let { runCatching { CountryFilterMode.valueOf(it) }.getOrNull() }
                            ?: CountryFilterMode.INCLUDE_ONLY
                        val includeUntagged = (elem["includeUntagged"] as? JsonPrimitive)?.booleanOrNull ?: false
                        CountryFilterConfig(allowedCountries = codes, includeUntagged = includeUntagged, mode = mode)
                    }
                }
                else -> {
                    val codes = CountryChannelFilter.normalizeAllowedSet(clean.split(','))
                    if (codes.isEmpty()) null else CountryFilterConfig(allowedCountries = codes, includeUntagged = false)
                }
            }
        }

        private fun widensKidsScope(local: UserProfileEntity, incoming: SyncedProfile): Boolean {
            if (!local.isKidsProfile || !incoming.isKidsProfile) return false
            val curGroups = parseAllowedGroupsForSync(local.allowedGroupsJson)
            val nextGroups = parseAllowedGroupsForSync(incoming.allowedGroupsJson)
            val groupsWiden = curGroups.isNotEmpty() &&
                (nextGroups.isEmpty() || !curGroups.containsAll(nextGroups))
            val curCountry = parseCountryFilterForSync(local.countryFilterJson)
            val nextCountry = parseCountryFilterForSync(incoming.countryFilterJson)
            val countryWidens = curCountry != null && nextCountry != curCountry
            val currentUser = local.plexHomeUserUuid?.trim()?.takeIf { it.isNotEmpty() }
            val nextUser = incoming.effectivePlexHomeUserUuid(currentUser)
            return groupsWiden || countryWidens || !nextUser.equals(currentUser, ignoreCase = true)
        }

        /**
         * M09 (D-18): Detects incoming sync changes that delete a Kids profile, turn Kids Mode off,
         * change or clear a profile PIN, or change a Kids profile's scope or Plex Home user.
         */
        fun detectIncomingParentalRelaxations(
            localProfiles: List<UserProfileEntity>,
            merged: UserSyncPayload,
        ): List<SyncParentalRelaxation> {
            if (localProfiles.isEmpty() || merged.profiles.isEmpty()) return emptyList()
            val localById = localProfiles.associateBy { it.id.trim() }
            val out = ArrayList<SyncParentalRelaxation>()
            for (p in merged.profiles) {
                val pid = p.id.trim()
                if (pid.isEmpty()) continue
                val local = localById[pid] ?: continue
                val label = local.name.ifBlank { p.name.ifBlank { pid } }
                // Default tombstones are treated as upserts by applyMergedPayload. Inspect
                // their fields too, or a malformed tombstone can silently clear the admin PIN.
                if (p.deleted && pid != UserProfileEntity.DEFAULT_ID) {
                    if (local.isKidsProfile) {
                        out.add(SyncParentalRelaxation(pid, label, SyncParentalRelaxationKind.DELETE_KIDS_PROFILE))
                    } else if (local.pinHash.isNotBlank()) {
                        out.add(SyncParentalRelaxation(pid, label, SyncParentalRelaxationKind.DELETE_PROTECTED_PROFILE))
                    }
                    continue
                }
                if (local.isKidsProfile && !p.isKidsProfile) {
                    out.add(SyncParentalRelaxation(pid, label, SyncParentalRelaxationKind.TURN_OFF_KIDS_MODE))
                }
                if (local.pinHash.isNotBlank() && p.pinHash != local.pinHash) {
                    out.add(SyncParentalRelaxation(pid, label, SyncParentalRelaxationKind.CHANGE_PROFILE_PIN))
                }
                if (widensKidsScope(local, p)) {
                    out.add(SyncParentalRelaxation(pid, label, SyncParentalRelaxationKind.WIDEN_KIDS_SCOPE))
                }
            }
            return out
        }

        /** Dedicated compact serializer for [UserSyncPayload] (`encodeDefaults = false`, `@EncodeDefault(ALWAYS)` on `app`/`schemaVersion`, M66). */
        internal val syncPayloadJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            prettyPrint = false
        }

        // Only acknowledge an upload containing the whole merge. Truncating a deletion
        // would let an offline peer resurrect that row on its next successful sync.
        internal fun encryptWithinSizeLimit(payload: UserSyncPayload, encrypt: (String) -> String): String =
            encrypt(syncPayloadJson.encodeToString(payload)).also { ConfigBackupCodec.requireBackupEnvelopeSize(it) }

        private fun limitTombstones(payload: UserSyncPayload, maxDeleted: Int, cutoffMs: Long = 0L): UserSyncPayload {
            fun cap(minimum: Int) = maxOf(minimum, maxDeleted)
            val limited = payload.copy(
                profiles = compactDeletedItems(payload.profiles, { it.deleted }, {
                    payload.profileDeletionPublishedAtEpochMs[it.id] ?: it.updatedAtEpochMs
                }, cap(MAX_PROFILE_TOMBSTONES), cutoffMs),
                favorites = compactDeletedItems(payload.favorites, { it.deleted }, { it.updatedAtEpochMs }, cap(MAX_FAVORITE_TOMBSTONES), cutoffMs),
                watchProgress = compactDeletedItems(payload.watchProgress, { it.deleted }, { it.updatedAtEpochMs }, cap(MAX_PROGRESS_TOMBSTONES), cutoffMs),
                channelPrefs = compactDeletedItems(payload.channelPrefs, { it.deleted }, { it.updatedAtEpochMs }, cap(MAX_CHANNEL_PREF_TIMESTAMPS), cutoffMs),
                groupPrefs = compactDeletedItems(payload.groupPrefs, { it.deleted }, { it.updatedAtEpochMs }, cap(MAX_GROUP_PREF_TIMESTAMPS), cutoffMs),
                vodWatchlist = compactDeletedItems(payload.vodWatchlist, { it.deleted }, { it.updatedAtEpochMs }, cap(MAX_PROFILE_TOMBSTONES), cutoffMs),
                followedProgrammes = compactDeletedItems(payload.followedProgrammes, { it.deleted }, { it.updatedAtEpochMs }, cap(MAX_PROFILE_TOMBSTONES), cutoffMs),
            )
            val used = limited.referencedChannels()
            val retainedDeletes = limited.profiles.filter { it.deleted }.mapTo(HashSet()) { it.id }
            return limited.copy(
                channelKeys = limited.channelKeys.filterKeys { it in used },
                profileDeletionPublishedAtEpochMs = limited.profileDeletionPublishedAtEpochMs.filterKeys { it in retainedDeletes },
            )
        }

        internal fun describeOversizedSyncPayload(payload: UserSyncPayload): String {
            val collections = listOf(
                "channel customizations" to payload.channelPrefs.size,
                "favorites" to payload.favorites.size,
                "watch history" to payload.watchProgress.size,
                "group customizations" to payload.groupPrefs.size,
                "watchlist items" to payload.vodWatchlist.size,
                "profiles" to payload.profiles.size,
                "followed programmes" to payload.followedProgrammes.size,
            )
            val largest = collections.maxByOrNull { it.second }
            return if (largest != null && largest.second > 0) {
                "Sync payload exceeds the 2 MiB limit (largest collection: ${largest.first} with ${largest.second} items)."
            } else {
                "Sync payload exceeds the 2 MiB size limit."
            }
        }

        private fun collectDownloadLocalFiles(
            download: com.dialbird.app.data.db.VodDownloadEntity,
            out: MutableSet<String>,
        ) {
            fun addIfLocal(raw: String?) {
                val clean = raw?.trim().orEmpty()
                if (clean.isEmpty()) return
                if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) return
                out.add(clean)
            }
            addIfLocal(download.localPath)
            if (download.localPath.isNotBlank()) {
                for (suffix in listOf(".part", ".ckpt", ".ckpt.tmp")) addIfLocal(download.localPath + suffix)
            }
            addIfLocal(download.posterUrl)
            val rawSidecars = download.subtitleSidecarsJson.trim()
            if (rawSidecars.length > 2 && rawSidecars.startsWith("[")) {
                val arr = runCatching { json.parseToJsonElement(rawSidecars) as? JsonArray }.getOrNull()
                if (arr != null) {
                    for (el in arr) {
                        val obj = el as? JsonObject ?: continue
                        addIfLocal((obj["localPath"] as? JsonPrimitive)?.contentOrNull)
                        addIfLocal((obj["path"] as? JsonPrimitive)?.contentOrNull)
                        addIfLocal((obj["url"] as? JsonPrimitive)?.contentOrNull)
                    }
                }
            }
        }

        private fun SyncedChannelPref.toEntity(current: ChannelPrefEntity? = null): ChannelPrefEntity = ChannelPrefEntity(
            channelId = channelId,
            hidden = hidden,
            customEpgTvgId = customEpgTvgId,
            epgOffsetMinutes = epgOffsetMinutes.coerceIn(-720, 720),
            preferredVideoDecoder = preferredVideoDecoder,
            preferredAudioMode = preferredAudioMode,
            audioOffsetMs = audioOffsetMs.coerceIn(-1000, 1000),
            customSortOrder = customSortOrder,
            customTitle = customTitle?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_TITLE_LENGTH)?.takeIf { it.isNotEmpty() },
            customGroup = customGroup?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_GROUP_LENGTH)?.takeIf { it.isNotEmpty() },
            backupChannelId = backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId },
            backupChannelIdsJson = Json.encodeToString(
                (backupChannelIds ?: current?.backupSlots().orEmpty()).asSequence()
                    .map { it.trim() }.filter { it.isNotEmpty() && it != channelId }
                    .distinct().take(ChannelPrefEntity.MAX_BACKUP_SLOTS).toList(),
            ),
            preferredEngine = preferredEngine.ifBlank { "AUTO" },
            // Preserve -100 as the explicit 100% per-channel override sentinel (P2-07 / #140).
            audioGainPercent = if (audioGainPercent == -100) -100 else audioGainPercent.coerceIn(100, 200),
        )

        private fun ChannelPrefEntity.toNormalizedForSyncComparison(): ChannelPrefEntity = ChannelPrefEntity(
            channelId = channelId,
            hidden = hidden,
            customEpgTvgId = customEpgTvgId,
            epgOffsetMinutes = epgOffsetMinutes.coerceIn(-720, 720),
            preferredVideoDecoder = preferredVideoDecoder,
            preferredAudioMode = preferredAudioMode,
            audioOffsetMs = audioOffsetMs.coerceIn(-1000, 1000),
            customSortOrder = customSortOrder,
            customTitle = customTitle?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_TITLE_LENGTH)?.takeIf { it.isNotEmpty() },
            customGroup = customGroup?.trim()?.take(ChannelPrefEntity.MAX_CUSTOM_GROUP_LENGTH)?.takeIf { it.isNotEmpty() },
            backupChannelId = backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId },
            backupChannelIdsJson = Json.encodeToString(backupSlots()),
            preferredEngine = preferredEngine.ifBlank { "AUTO" },
            audioGainPercent = if (audioGainPercent == -100) -100 else audioGainPercent.coerceIn(100, 200),
        )

        private fun SyncedGroupPref.toEntity(): GroupPrefEntity = GroupPrefEntity(
            groupKey = groupKey,
            hidden = hidden,
            sortOrder = sortOrder,
        )

        private fun scopedKey(profileId: String, itemId: String): String = "$profileId\u0000$itemId"

        private fun splitScopedKey(key: String): Pair<String, String> {
            val idx = key.indexOf('\u0000')
            return if (idx >= 0) {
                key.substring(0, idx) to key.substring(idx + 1)
            } else {
                UserProfileEntity.DEFAULT_ID to key
            }
        }

        private fun requireCompatiblePayload(payload: UserSyncPayload) {
            require(payload.app == "Dialbird") { "Unrecognized sync document" }
            require(payload.schemaVersion in 1..UserSyncPayload.CURRENT_SYNC_SCHEMA_VERSION) {
                "Unsupported sync schema version ${payload.schemaVersion}"
            }
        }

        /**
         * Deterministic, timestamp-based merge across profiles, scoped favorites (with tombstones),
         * watch progress (with tombstones), channel preferences, and group preferences.
         */
        fun mergeSyncPayloads(
            local: UserSyncPayload,
            remote: UserSyncPayload,
        ): UserSyncPayload {
            requireCompatiblePayload(local)
            requireCompatiblePayload(remote)
            val aligned = UserSyncIdentity.align(local, remote)
            val localProfiles = local.profiles.associateBy { it.id }
            val remoteProfiles = aligned.profiles.associateBy { it.id }
            val mergedProfiles = mergeByKey(
                local = local.profiles,
                remote = aligned.profiles,
                keyOf = { it.id },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b) else if (a.name != b.name) (if (a.name > b.name) a else b)
                    else if (syncPayloadJson.encodeToString(a) <= syncPayloadJson.encodeToString(b)) a else b
                },
            ).map { chosen ->
                if (chosen.deleted || chosen.plexHomeBindingKnown || chosen.plexHomeUserUuid != null) return@map chosen
                // Only an older client can send a profile with no binding information.
                val fallback = listOfNotNull(localProfiles[chosen.id], remoteProfiles[chosen.id]).firstOrNull {
                    !it.deleted && (it.plexHomeBindingKnown || it.plexHomeUserUuid != null)
                } ?: return@map chosen
                chosen.copy(plexHomeUserUuid = fallback.plexHomeUserUuid, plexHomeBindingKnown = true)
            }
            val mergedFavorites = mergeByKey(
                local = local.favorites,
                remote = aligned.favorites,
                keyOf = { it.profileId to it.channelId },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b -> if (a.deleted != b.deleted) (if (a.deleted) a else b) else if (a.sortOrder <= b.sortOrder) a else b },
            )
            val mergedProgress = mergeByKey(
                local = local.watchProgress.filterNot { it.itemType == "dispatcharr_dvr" || it.itemKey.startsWith("dispatcharr_dvr:") },
                remote = aligned.watchProgress.filterNot { it.itemType == "dispatcharr_dvr" || it.itemKey.startsWith("dispatcharr_dvr:") },
                keyOf = { it.profileId to it.itemKey },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    // A rating can be added without a newer timestamp, so both devices must settle on the same one.
                    else if (a.positionMs == b.positionMs) (if (a.contentRating >= b.contentRating) a else b)
                    else if (a.positionMs > b.positionMs) a else b
                },
            )
            // A device that does not store ratings can still send the newest position.
            val knownRatings = (aligned.watchProgress.asSequence() + local.watchProgress.asSequence())
                .filter { !it.deleted && it.contentRating.isNotBlank() }
                .associate { (it.profileId to it.itemKey) to it.contentRating }
            // A newer edit from a legacy peer cannot express a change to the chain.
            // Preserve it in the published payload too, so fresh devices receive it.
            val knownSlots = (local.channelPrefs.asSequence() + aligned.channelPrefs.asSequence())
                .filter { !it.deleted && it.backupChannelIds != null }
                .associate { it.channelId to it.backupChannelIds }
            val mergedChannelPrefs = mergeByKey(
                local = local.channelPrefs,
                remote = aligned.channelPrefs,
                keyOf = { it.channelId },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    // Both devices may have imported an untracked preference (timestamp 1).
                    // Preserve the more complete chain. Break equal-length ties consistently.
                    else if (a.backupChannelIds.orEmpty().size != b.backupChannelIds.orEmpty().size) {
                        if (a.backupChannelIds.orEmpty().size > b.backupChannelIds.orEmpty().size) a else b
                    } else if (a == b || syncPayloadJson.encodeToString(a) <= syncPayloadJson.encodeToString(b)) a else b
                },
            ).map { pref ->
                if (pref.deleted || pref.backupChannelIds != null) pref
                else pref.copy(backupChannelIds = knownSlots[pref.channelId])
            }
            val mergedGroupPrefs = mergeByKey(
                local = local.groupPrefs,
                remote = aligned.groupPrefs,
                keyOf = { it.groupKey },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    else if (a.sortOrder != b.sortOrder) (if (a.sortOrder < b.sortOrder) a else b)
                    else if (a.hidden) a else b
                },
            )
            val mergedUxSettings = when {
                local.uxSettings == null -> aligned.uxSettings
                aligned.uxSettings == null -> local.uxSettings
                else -> pickNewer(
                    a = local.uxSettings,
                    b = aligned.uxSettings,
                    timestampOf = { it.updatedAtEpochMs },
                    tieBreak = { a, b -> if (aligned.exportedAtEpochMs > local.exportedAtEpochMs) b else a },
                )
            }
            val mergedWatchlist = mergeByKey(
                local = local.vodWatchlist.map { it.canonicalWatchlistItem() },
                remote = aligned.vodWatchlist.map { it.canonicalWatchlistItem() },
                keyOf = { it.profileId to it.itemKey },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    else if (a.isAdult != b.isAdult) {
                        // A relayed legacy copy must not erase a known provider flag.
                        if (a.isAdult == true || b.isAdult == null) a else b
                    } else if (a.addedAtEpochMs >= b.addedAtEpochMs) a else b
                },
            )
            val mergedFollowed = mergeByKey(
                local = local.followedProgrammes,
                remote = aligned.followedProgrammes,
                keyOf = { it.profileId to it.id },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    else if (a.titleQuery <= b.titleQuery) a else b
                },
            )
            val speedClear = maxOf(local.speedTestClearedAtEpochMs, aligned.speedTestClearedAtEpochMs)
            val mergedSpeedHistory = mergeByKey(
                local = local.speedTestHistory,
                remote = aligned.speedTestHistory,
                keyOf = { it.id },
                timestampOf = { it.testedAtEpochMs },
                tieBreak = { a, _ -> a },
            ).filter { it.testedAtEpochMs > speedClear }.sortedByDescending { it.testedAtEpochMs }
                .take(UxPreferencesStore.DEFAULT_MAX_SPEED_TEST_ENTRIES)
            val localModulesTs = local.enabledAppModulesUpdatedAtEpochMs.takeIf { it > 0L } ?: local.exportedAtEpochMs
            val remoteModulesTs = aligned.enabledAppModulesUpdatedAtEpochMs.takeIf { it > 0L } ?: aligned.exportedAtEpochMs
            val (mergedModules, mergedModulesUpdatedAt) = when {
                local.enabledAppModules == null -> aligned.enabledAppModules to remoteModulesTs
                aligned.enabledAppModules == null -> local.enabledAppModules to localModulesTs
                remoteModulesTs > localModulesTs -> aligned.enabledAppModules to remoteModulesTs
                localModulesTs > remoteModulesTs -> local.enabledAppModules to localModulesTs
                aligned.exportedAtEpochMs > local.exportedAtEpochMs -> aligned.enabledAppModules to remoteModulesTs
                else -> local.enabledAppModules to localModulesTs
            }
            val mergedAtMs = maxOf(local.exportedAtEpochMs, aligned.exportedAtEpochMs)
            val tombstoneCutoffMs = if (mergedAtMs > TOMBSTONE_TTL_MS) mergedAtMs - TOMBSTONE_TTL_MS else 0L
            val result = UserSyncPayload(
                app = "Dialbird",
                schemaVersion = maxOf(local.schemaVersion, aligned.schemaVersion),
                exportedAtEpochMs = mergedAtMs,
                deviceId = if (aligned.exportedAtEpochMs > local.exportedAtEpochMs) aligned.deviceId else local.deviceId,
                profiles = mergedProfiles,
                profileDeletionPublishedAtEpochMs = mergedProfiles.asSequence().filter { it.deleted }.associate { deletion ->
                    val id = deletion.id
                    val existing = remoteProfiles[id]
                    // Re-exporting a deletion never resets its lifetime. A device that
                    // was offline for months still gets a full window on first upload.
                    val publishedAt = if (existing?.deleted == true && existing.updatedAtEpochMs == deletion.updatedAtEpochMs) {
                        aligned.profileDeletionPublishedAtEpochMs[id] ?: existing.updatedAtEpochMs
                    } else {
                        local.profileDeletionPublishedAtEpochMs[id] ?: local.exportedAtEpochMs
                    }
                    id to maxOf(deletion.updatedAtEpochMs, publishedAt.coerceAtMost(mergedAtMs))
                },
                favorites = mergedFavorites,
                watchProgress = mergedProgress.filter {
                    it.deleted || it.updatedAtEpochMs >= mergedAtMs - 30L * 86_400_000L
                }.map {
                    if (it.deleted || it.contentRating.isNotBlank()) it
                    else it.copy(contentRating = knownRatings[it.profileId to it.itemKey].orEmpty())
                },
                channelPrefs = mergedChannelPrefs,
                groupPrefs = mergedGroupPrefs,
                uxSettings = mergedUxSettings,
                vodWatchlist = mergedWatchlist,
                followedProgrammes = mergedFollowed,
                speedTestHistory = mergedSpeedHistory,
                speedTestClearedAtEpochMs = speedClear,
                enabledAppModules = mergedModules,
                enabledAppModulesUpdatedAtEpochMs = if (mergedModules != null) mergedModulesUpdatedAt else 0L,
                sourceKeys = aligned.sourceKeys + local.sourceKeys,
                channelKeys = aligned.channelKeys + local.channelKeys,
                legacySourceKeys = buildMap {
                    for ((k, v) in aligned.legacySourceKeys) put(k, v)
                    for ((k, v) in local.legacySourceKeys) {
                        val existing = this[k]
                        put(k, if (existing == null) v else (existing + v).distinct())
                    }
                },
            )
            // Dropping a deletion here brings the row back from any device that still has it, so the
            // small local bookkeeping caps must not apply. The TTL bounds how long they accumulate.
            return limitTombstones(result, MAX_UNSYNCED_TOMBSTONE_ENTRIES, tombstoneCutoffMs)
        }

        private inline fun <T> compactDeletedItems(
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
                    if (cutoffMs <= 0L || timestampOf(item) >= cutoffMs) {
                        deleted.add(item)
                    }
                } else {
                    active.add(item)
                }
            }
            if (deleted.isEmpty()) return active
            val keptDeleted = if (deleted.size <= maxDeleted) deleted else deleted.sortedByDescending(timestampOf).take(maxDeleted)
            active.addAll(keptDeleted)
            return active
        }

        private inline fun <T, K> mergeByKey(
            local: List<T>,
            remote: List<T>,
            keyOf: (T) -> K,
            timestampOf: (T) -> Long,
            tieBreak: (T, T) -> T,
        ): List<T> {
            val map = LinkedHashMap<K, T>(local.size + remote.size)
            for (item in local) {
                val k = keyOf(item)
                val existing = map[k]
                map[k] = if (existing == null) item else pickNewer(existing, item, timestampOf, tieBreak)
            }
            for (item in remote) {
                val k = keyOf(item)
                val existing = map[k]
                map[k] = if (existing == null) item else pickNewer(existing, item, timestampOf, tieBreak)
            }
            return map.values.toList()
        }

        private inline fun <T> pickNewer(
            a: T,
            b: T,
            timestampOf: (T) -> Long,
            tieBreak: (T, T) -> T,
        ): T {
            val ta = timestampOf(a)
            val tb = timestampOf(b)
            return when {
                tb > ta -> b
                ta > tb -> a
                else -> tieBreak(a, b)
            }
        }
    }
}
