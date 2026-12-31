package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SyncApplyCheckpointEntity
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
import kotlinx.serialization.Serializable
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
 * Thrown before any remote upload or Room write transaction when a merged household sync payload
 * would exceed the local household cap (5,000 active watchlist items or 500 active followed rules) (S02).
 */
class SyncHouseholdLimitExceededException(
    val collectionName: String,
    val activeCount: Int,
    val maxAllowed: Int,
    message: String,
) : IllegalStateException(message)

/**
 * Durable checkpoint document stored inside [SyncApplyCheckpointEntity.payloadJson] without any
 * Room schema change, binding preferences replacement and crash recovery to the exact
 * [PreferencesStore.personalizationRevision] captured during final validation (S02).
 */
@Serializable
private data class SyncApplyCheckpointDocument(
    val payload: UserSyncPayload,
    val expectedPrefsRevision: Long = -1L,
    val hasWatchlistUpdate: Boolean = false,
    val hasFollowedUpdate: Boolean = false,
    val baseWatchlistAtValidation: List<VodWatchlistItem>? = null,
    val baseFollowedAtValidation: List<FollowedProgrammeRule>? = null,
    val validProfileIds: List<String>? = null,
    val deletedProfileIds: List<String> = emptyList(),
    val blockedDeleteIds: List<String> = emptyList(),
)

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
            UxPreferencesStore.bumpPersonalizationRevisionLocked(prefs, this)
        }
    }

    private fun updateTombstones(transform: (UserSyncTombstoneState) -> UserSyncTombstoneState): UserSyncTombstoneState {
        val syncConfigured = isSyncConfiguredOutsideLock()
        // Lock order is strictly UxPreferencesStore.lock -> tombstoneLock everywhere to prevent deadlock.
        return UxPreferencesStore.withPersonalizationLock {
            synchronized(tombstoneLock) {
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
    }

    fun loadTombstones(): UserSyncTombstoneState {
        val syncConfigured = isSyncConfiguredOutsideLock()
        return synchronized(tombstoneLock) {
            loadTombstonesLocked(syncConfigured)
        }
    }

    fun saveTombstones(state: UserSyncTombstoneState) {
        val syncConfigured = isSyncConfiguredOutsideLock()
        UxPreferencesStore.withPersonalizationLock {
            synchronized(tombstoneLock) {
                saveTombstonesLocked(state, protectUnsyncedHint = syncConfigured)
            }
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
            val nextPub = cur.favoriteDeletionPublishedAt.toMutableMap()
            for (channelId in channelIds) {
                val key = scopedKey(profileId, channelId)
                val known = maxOf(nextUpd[key] ?: 0L, nextTomb[key] ?: 0L)
                val ts = maxOf(baseTs, known + 1L)
                nextPub.remove(key)
                if (deleted) {
                    nextTomb[key] = ts
                    nextUpd.remove(key)
                } else {
                    nextTomb.remove(key)
                    nextUpd[key] = ts
                }
            }
            cur.copy(
                favoriteTombstones = nextTomb,
                favoriteUpdatedAt = nextUpd,
                favoriteDeletionPublishedAt = nextPub,
            )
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
            val nextProfPub = cur.profileDeletionPublishedAt.toMutableMap()
            for (rawPid in profileIds) {
                val pid = rawPid.trim()
                if (pid.isEmpty()) continue
                val known = maxOf(nextProfUpd[pid] ?: 0L, nextProfTomb[pid] ?: 0L)
                nextProfTomb.remove(pid)
                nextProfPub.remove(pid)
                nextProfUpd[pid] = maxOf(baseTs, known + 1L)
            }
            val nextFavTomb = cur.favoriteTombstones.toMutableMap()
            val nextFavUpd = cur.favoriteUpdatedAt.toMutableMap()
            val nextFavPub = cur.favoriteDeletionPublishedAt.toMutableMap()
            for ((pid, cid) in favorites) {
                if (cid.isBlank()) continue
                val key = scopedKey(pid.ifBlank { UserProfileEntity.DEFAULT_ID }, cid)
                val known = maxOf(nextFavUpd[key] ?: 0L, nextFavTomb[key] ?: 0L)
                nextFavTomb.remove(key)
                nextFavPub.remove(key)
                nextFavUpd[key] = maxOf(baseTs, known + 1L)
            }
            val nextCpTomb = cur.channelPrefTombstones.toMutableMap()
            val nextCpUpd = cur.channelPrefUpdatedAt.toMutableMap()
            val nextCpPub = cur.channelPrefDeletionPublishedAt.toMutableMap()
            for (cid in resetChannelPrefIds) {
                if (cid.isBlank()) continue
                val known = maxOf(nextCpUpd[cid] ?: 0L, nextCpTomb[cid] ?: 0L)
                nextCpTomb[cid] = maxOf(baseTs, known + 1L)
                nextCpUpd.remove(cid)
                nextCpPub.remove(cid)
            }
            for (cid in channelPrefIds) {
                if (cid.isBlank()) continue
                val known = maxOf(nextCpUpd[cid] ?: 0L, nextCpTomb[cid] ?: 0L)
                nextCpTomb.remove(cid)
                nextCpPub.remove(cid)
                nextCpUpd[cid] = maxOf(baseTs, known + 1L)
            }
            val nextGpTomb = cur.groupPrefTombstones.toMutableMap()
            val nextGpUpd = cur.groupPrefUpdatedAt.toMutableMap()
            val nextGpPub = cur.groupPrefDeletionPublishedAt.toMutableMap()
            for (gk in groupPrefKeys) {
                if (gk.isBlank()) continue
                val known = maxOf(nextGpUpd[gk] ?: 0L, nextGpTomb[gk] ?: 0L)
                nextGpTomb.remove(gk)
                nextGpPub.remove(gk)
                nextGpUpd[gk] = maxOf(baseTs, known + 1L)
            }
            cur.copy(
                profileTombstones = nextProfTomb,
                profileUpdatedAt = nextProfUpd,
                profileDeletionPublishedAt = nextProfPub,
                favoriteTombstones = nextFavTomb,
                favoriteUpdatedAt = nextFavUpd,
                favoriteDeletionPublishedAt = nextFavPub,
                channelPrefTombstones = nextCpTomb,
                channelPrefUpdatedAt = nextCpUpd,
                channelPrefDeletionPublishedAt = nextCpPub,
                groupPrefTombstones = nextGpTomb,
                groupPrefUpdatedAt = nextGpUpd,
                groupPrefDeletionPublishedAt = nextGpPub,
            )
        }
    }

    fun recordSourceProgressRemoved(rows: List<PlaybackProgressEntity>) {
        val timestamp = nowMs()
        updateTombstones { cur ->
            val deletes = cur.progressTombstones.toMutableMap()
            val nextPub = cur.progressDeletionPublishedAt.toMutableMap()
            for (row in rows) {
                if (row.itemKey.startsWith("dispatcharr_dvr:")) continue
                val key = scopedKey(row.profileId, row.itemKey)
                deletes[key] = maxOf(timestamp, (deletes[key] ?: 0L) + 1, row.updatedAtEpochMs + 1)
                nextPub.remove(key)
            }
            cur.copy(progressTombstones = deletes, progressDeletionPublishedAt = nextPub)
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
            cur.copy(
                progressTombstones = cur.progressTombstones + (key to ts),
                progressDeletionPublishedAt = cur.progressDeletionPublishedAt - key,
            )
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
                    profileDeletionPublishedAt = cur.profileDeletionPublishedAt - profileId,
                )
            } else {
                cur.copy(
                    profileTombstones = cur.profileTombstones - profileId,
                    profileUpdatedAt = cur.profileUpdatedAt + (profileId to ts),
                    profileDeletionPublishedAt = cur.profileDeletionPublishedAt - profileId,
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
                channelPrefDeletionPublishedAt = cur.channelPrefDeletionPublishedAt - channelId,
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
                channelPrefDeletionPublishedAt = cur.channelPrefDeletionPublishedAt - channelId,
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
                groupPrefDeletionPublishedAt = cur.groupPrefDeletionPublishedAt - groupKey,
            )
        }
    }

    fun recordGroupPrefsUpdated(groupKeys: Collection<String>, timestampMs: Long = nowMs()) {
        if (groupKeys.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextUpdated = LinkedHashMap(cur.groupPrefUpdatedAt)
            val nextTombstones = LinkedHashMap(cur.groupPrefTombstones)
            val nextPub = LinkedHashMap(cur.groupPrefDeletionPublishedAt)
            for (groupKey in groupKeys) {
                val known = maxOf(nextUpdated[groupKey] ?: 0L, nextTombstones[groupKey] ?: 0L)
                nextUpdated[groupKey] = maxOf(baseTs, known + 1L)
                nextTombstones.remove(groupKey)
                nextPub.remove(groupKey)
            }
            cur.copy(
                groupPrefUpdatedAt = nextUpdated,
                groupPrefTombstones = nextTombstones,
                groupPrefDeletionPublishedAt = nextPub,
            )
        }
    }

    fun recordGroupPrefsDeleted(groupKeys: Collection<String>, timestampMs: Long = nowMs()) {
        if (groupKeys.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextTombstones = LinkedHashMap(cur.groupPrefTombstones)
            val nextUpdated = LinkedHashMap(cur.groupPrefUpdatedAt)
            val nextPub = LinkedHashMap(cur.groupPrefDeletionPublishedAt)
            for (groupKey in groupKeys) {
                val known = maxOf(nextUpdated[groupKey] ?: 0L, nextTombstones[groupKey] ?: 0L)
                nextTombstones[groupKey] = maxOf(baseTs, known + 1L)
                nextUpdated.remove(groupKey)
                nextPub.remove(groupKey)
            }
            cur.copy(
                groupPrefTombstones = nextTombstones,
                groupPrefUpdatedAt = nextUpdated,
                groupPrefDeletionPublishedAt = nextPub,
            )
        }
    }

    fun recordChannelPrefsUpdated(channelIds: Collection<String>, timestampMs: Long = nowMs()) {
        if (channelIds.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextUpdated = LinkedHashMap(cur.channelPrefUpdatedAt)
            val nextTombstones = LinkedHashMap(cur.channelPrefTombstones)
            val nextPub = LinkedHashMap(cur.channelPrefDeletionPublishedAt)
            for (channelId in channelIds) {
                val known = maxOf(nextUpdated[channelId] ?: 0L, nextTombstones[channelId] ?: 0L)
                nextUpdated[channelId] = maxOf(baseTs, known + 1L)
                nextTombstones.remove(channelId)
                nextPub.remove(channelId)
            }
            cur.copy(
                channelPrefUpdatedAt = nextUpdated,
                channelPrefTombstones = nextTombstones,
                channelPrefDeletionPublishedAt = nextPub,
            )
        }
    }

    fun recordChannelPrefsDeleted(channelIds: Collection<String>, timestampMs: Long = nowMs()) {
        if (channelIds.isEmpty()) return
        val baseTs = timestampMs.coerceAtLeast(1L)
        updateTombstones { cur ->
            val nextTombstones = LinkedHashMap(cur.channelPrefTombstones)
            val nextUpdated = LinkedHashMap(cur.channelPrefUpdatedAt)
            val nextPub = LinkedHashMap(cur.channelPrefDeletionPublishedAt)
            for (channelId in channelIds) {
                val known = maxOf(nextUpdated[channelId] ?: 0L, nextTombstones[channelId] ?: 0L)
                nextTombstones[channelId] = maxOf(baseTs, known + 1L)
                nextUpdated.remove(channelId)
                nextPub.remove(channelId)
            }
            cur.copy(
                channelPrefTombstones = nextTombstones,
                channelPrefUpdatedAt = nextUpdated,
                channelPrefDeletionPublishedAt = nextPub,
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
            val nextPub = LinkedHashMap(cur.favoriteDeletionPublishedAt)
            for (cid in addedChannelIds) {
                val key = scopedKey(profileId, cid)
                val known = maxOf(nextUpdated[key] ?: 0L, nextTombstones[key] ?: 0L)
                nextTombstones.remove(key)
                nextPub.remove(key)
                nextUpdated[key] = maxOf(baseTs, known + 1L)
            }
            for (cid in removedChannelIds) {
                val key = scopedKey(profileId, cid)
                val known = maxOf(nextUpdated[key] ?: 0L, nextTombstones[key] ?: 0L)
                nextUpdated.remove(key)
                nextPub.remove(key)
                nextTombstones[key] = maxOf(baseTs, known + 1L)
            }
            cur.copy(
                favoriteUpdatedAt = nextUpdated,
                favoriteTombstones = nextTombstones,
                favoriteDeletionPublishedAt = nextPub,
            )
        }
    }

    /** Fails closed if either persisted personalization store is damaged before sync upload or apply (S01). */
    fun validatePersonalizationStoreHealth(targetPrefs: PreferencesStore = prefs) {
        Companion.validatePersonalizationStoreHealth(targetPrefs)
    }

    /**
     * Preflight validation executed BEFORE any SMB/WebDAV upload or Room write transaction (S01, S02).
     * Verifies schema compatibility, personalization store integrity, and effective household limits.
     */
    fun validateMergedPayloadBeforeCommit(
        merged: UserSyncPayload,
        localPrefs: PreferencesStore = prefs,
        preSyncLocal: UserSyncPayload? = null,
        snapshotTimestampMs: Long? = null,
        deletedProfileIds: Set<String> = emptySet(),
        validProfileIds: Set<String>? = null,
        blockedDeleteIds: Set<String> = emptySet(),
    ) {
        requireCompatiblePayload(merged)
        Companion.validatePersonalizationStoreHealth(localPrefs)
        UxPreferencesStore.withPersonalizationLock {
            computeAndValidateEffectivePersonalizationLocked(
                localPrefs = localPrefs,
                localRows = merged,
                preSyncLocal = preSyncLocal,
                snapshotTimestampMs = snapshotTimestampMs,
                deletedProfileSet = deletedProfileIds,
                validProfileIds = validProfileIds,
                blockedDeleteIds = blockedDeleteIds,
            )
        }
    }

    private data class EffectivePersonalizationLists(
        val watchlist: List<VodWatchlistItem>?,
        val followedProgrammes: List<FollowedProgrammeRule>?,
    )

    private fun computeAndValidateEffectivePersonalizationLocked(
        localPrefs: PreferencesStore,
        localRows: UserSyncPayload,
        preSyncLocal: UserSyncPayload?,
        snapshotTimestampMs: Long?,
        deletedProfileSet: Set<String>,
        validProfileIds: Set<String>?,
        blockedDeleteIds: Set<String>,
        strictlyAfterSnapshot: Boolean = false,
        forceComputeWatchlist: Boolean = false,
        forceComputeFollowed: Boolean = false,
    ): EffectivePersonalizationLists {
        fun isProfileAllowed(pid: String): Boolean {
            if (pid in deletedProfileSet) return false
            if (validProfileIds != null && pid !in validProfileIds) return false
            return true
        }

        val finalWatchlist = if (forceComputeWatchlist || localRows.vodWatchlist.isNotEmpty() || deletedProfileSet.isNotEmpty()) {
            val currentLocal = UxPreferencesStore.readVodWatchlist(localPrefs, includeDeleted = true)
            val before = preSyncLocal?.vodWatchlist?.associateBy { it.profileId to it.itemKey }
            val localPreserved = currentLocal.filter { item ->
                if (!isProfileAllowed(item.profileId)) return@filter false
                if (item.profileId in blockedDeleteIds) return@filter true
                when {
                    before != null -> before[item.profileId to item.itemKey] != item
                    snapshotTimestampMs != null -> if (strictlyAfterSnapshot) item.updatedAtEpochMs > snapshotTimestampMs else item.updatedAtEpochMs >= snapshotTimestampMs
                    else -> false
                }
            }
            val edited = localPreserved.mapTo(HashSet()) { it.profileId to it.itemKey }
            val filteredMerged = localRows.vodWatchlist.filter {
                isProfileAllowed(it.profileId) && (it.profileId to it.itemKey) !in edited
            }
            mergeByKey(
                local = localPreserved,
                remote = filteredMerged,
                keyOf = { it.profileId to it.itemKey },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    else if (a.addedAtEpochMs >= b.addedAtEpochMs) a else b
                },
            )
        } else {
            null
        }

        if (finalWatchlist != null) {
            val activeWatchlist = finalWatchlist.count { !it.deleted }
            if (activeWatchlist > UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS) {
                throw SyncHouseholdLimitExceededException(
                    collectionName = "vodWatchlist",
                    activeCount = activeWatchlist,
                    maxAllowed = UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS,
                    message = "Household VodWatchlist limit exceeded ($activeWatchlist / ${UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS}). Remove at least ${activeWatchlist - UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS} items before syncing.",
                )
            }
        }

        val finalFollowed = if (forceComputeFollowed || localRows.followedProgrammes.isNotEmpty() || deletedProfileSet.isNotEmpty()) {
            val currentLocal = UxPreferencesStore.readFollowedProgrammes(localPrefs, includeDeleted = true)
            val before = preSyncLocal?.followedProgrammes?.associateBy { it.profileId to it.id }
            val localPreserved = currentLocal.filter { rule ->
                if (!isProfileAllowed(rule.profileId)) return@filter false
                if (rule.profileId in blockedDeleteIds) return@filter true
                when {
                    before != null -> before[rule.profileId to rule.id] != rule
                    snapshotTimestampMs != null -> if (strictlyAfterSnapshot) rule.updatedAtEpochMs > snapshotTimestampMs else rule.updatedAtEpochMs >= snapshotTimestampMs
                    else -> false
                }
            }
            val edited = localPreserved.mapTo(HashSet()) { it.profileId to it.id }
            val filteredMerged = localRows.followedProgrammes.filter {
                isProfileAllowed(it.profileId) && (it.profileId to it.id) !in edited
            }
            mergeByKey(
                local = localPreserved,
                remote = filteredMerged,
                keyOf = { it.profileId to it.id },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    else if (a.titleQuery <= b.titleQuery) a else b
                },
            )
        } else {
            null
        }

        if (finalFollowed != null) {
            val activeFollowed = finalFollowed.count { !it.deleted }
            if (activeFollowed > UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES) {
                throw SyncHouseholdLimitExceededException(
                    collectionName = "followedProgrammes",
                    activeCount = activeFollowed,
                    maxAllowed = UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES,
                    message = "Household FollowedProgrammes limit exceeded ($activeFollowed / ${UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES}). Remove at least ${activeFollowed - UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES} rules before syncing.",
                )
            }
        }

        return EffectivePersonalizationLists(
            watchlist = finalWatchlist,
            followedProgrammes = finalFollowed,
        )
    }

    private fun decodeCheckpointDocument(rawJson: String): SyncApplyCheckpointDocument? {
        runCatching { syncPayloadJson.decodeFromString<SyncApplyCheckpointDocument>(rawJson) }
            .getOrNull()
            ?.let { return it }
        val legacyPayload = runCatching { syncPayloadJson.decodeFromString<UserSyncPayload>(rawJson) }
            .getOrNull()
            ?: return null
        return SyncApplyCheckpointDocument(
            payload = legacyPayload,
            expectedPrefsRevision = -1L,
            hasWatchlistUpdate = legacyPayload.vodWatchlist.isNotEmpty(),
            hasFollowedUpdate = legacyPayload.followedProgrammes.isNotEmpty(),
        )
    }

    private fun reconcilePersonalizationForCommitLocked(
        localPrefs: PreferencesStore,
        resolvedPayload: UserSyncPayload,
        initialWatchlist: List<VodWatchlistItem>?,
        initialFollowed: List<FollowedProgrammeRule>?,
        hasWatchlistUpdate: Boolean,
        hasFollowedUpdate: Boolean,
        expectedPrefsRevision: Long?,
        baseWatchlistAtValidation: List<VodWatchlistItem>?,
        baseFollowedAtValidation: List<FollowedProgrammeRule>?,
        snapshotTimestampMs: Long?,
        deletedProfileSet: Set<String>,
        validProfileIds: Set<String>?,
        blockedDeleteIds: Set<String>,
    ): EffectivePersonalizationLists {
        Companion.validatePersonalizationStoreHealth(localPrefs)
        val currentRev = localPrefs.personalizationRevision()
        if (expectedPrefsRevision != null && expectedPrefsRevision >= 0L && currentRev == expectedPrefsRevision) {
            return EffectivePersonalizationLists(
                watchlist = if (hasWatchlistUpdate) initialWatchlist ?: resolvedPayload.vodWatchlist else null,
                followedProgrammes = if (hasFollowedUpdate) initialFollowed ?: resolvedPayload.followedProgrammes else null,
            )
        }
        // S02: A local personalization write committed after final validation (or checkpoint lacks
        // revision metadata). Re-merge newly committed local edits under the personalization lock
        // while enforcing household limits instead of blind-overwriting prefs with a stale snapshot.
        val mergedWatchlistBase = initialWatchlist ?: resolvedPayload.vodWatchlist
        val mergedFollowedBase = initialFollowed ?: resolvedPayload.followedProgrammes
        val mergedRows = resolvedPayload.copy(
            vodWatchlist = if (hasWatchlistUpdate) mergedWatchlistBase else emptyList(),
            followedProgrammes = if (hasFollowedUpdate) mergedFollowedBase else emptyList(),
        )
        val validationBaseline = if (baseWatchlistAtValidation != null || baseFollowedAtValidation != null) {
            UserSyncPayload(
                vodWatchlist = baseWatchlistAtValidation.orEmpty(),
                followedProgrammes = baseFollowedAtValidation.orEmpty(),
            )
        } else {
            null
        }
        val recomputed = computeAndValidateEffectivePersonalizationLocked(
            localPrefs = localPrefs,
            localRows = mergedRows,
            preSyncLocal = validationBaseline,
            snapshotTimestampMs = snapshotTimestampMs,
            deletedProfileSet = deletedProfileSet,
            validProfileIds = validProfileIds,
            blockedDeleteIds = blockedDeleteIds,
            strictlyAfterSnapshot = true,
            forceComputeWatchlist = hasWatchlistUpdate,
            forceComputeFollowed = hasFollowedUpdate,
        )
        return EffectivePersonalizationLists(
            watchlist = if (hasWatchlistUpdate) recomputed.watchlist else null,
            followedProgrammes = if (hasFollowedUpdate) recomputed.followedProgrammes else null,
        )
    }

    /**
     * Completes any interrupted cross-store sync apply whose Room transaction committed before
     * PreferencesStore finished writing (S02). Safe to call on startup and before any sync/export.
     */
    suspend fun recoverPendingApplyCheckpointIfNeeded(): Boolean = applyMutex.withLock {
        recoverPendingApplyCheckpointLocked()
    }

    private suspend fun recoverPendingApplyCheckpointLocked(): Boolean {
        val checkpoint = db.syncApplyCheckpointDao().getById(CHECKPOINT_ID) ?: return false
        if (checkpoint.phase != SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED) {
            db.syncApplyCheckpointDao().deleteById(CHECKPOINT_ID)
            return false
        }
        val doc = decodeCheckpointDocument(checkpoint.payloadJson)
        if (doc == null) {
            db.syncApplyCheckpointDao().deleteById(CHECKPOINT_ID)
            return false
        }
        val payload = doc.payload
        val existingProfileIds = db.userProfileDao().getAll().mapTo(HashSet()) { it.id } + UserProfileEntity.DEFAULT_ID
        val validProfileIds = doc.validProfileIds?.mapTo(HashSet()) { it }?.apply {
            addAll(existingProfileIds)
            add(UserProfileEntity.DEFAULT_ID)
        } ?: existingProfileIds
        val deletedProfileIds = if (doc.deletedProfileIds.isNotEmpty()) {
            doc.deletedProfileIds.filterNotTo(HashSet()) { it == UserProfileEntity.DEFAULT_ID || it in existingProfileIds }
        } else {
            payload.profiles.asSequence()
                .filter { it.deleted && it.id.trim() != UserProfileEntity.DEFAULT_ID && it.id.trim() !in existingProfileIds }
                .mapTo(HashSet()) { it.id.trim() }
        }
        val blockedDeleteIds = doc.blockedDeleteIds.toHashSet()
        val snapMs = checkpoint.snapshotTimestampMs.takeIf { it > 0L }
        val hasWatchlistUpdate = doc.hasWatchlistUpdate || payload.vodWatchlist.isNotEmpty() || deletedProfileIds.isNotEmpty()
        val hasFollowedUpdate = doc.hasFollowedUpdate || payload.followedProgrammes.isNotEmpty() || deletedProfileIds.isNotEmpty()
        applyPreferencesAtomically(
            resolvedPayload = payload,
            effectiveWatchlist = if (hasWatchlistUpdate) payload.vodWatchlist else null,
            effectiveFollowed = if (hasFollowedUpdate) payload.followedProgrammes else null,
            hasWatchlistUpdate = hasWatchlistUpdate,
            hasFollowedUpdate = hasFollowedUpdate,
            expectedPrefsRevision = doc.expectedPrefsRevision,
            baseWatchlistAtValidation = doc.baseWatchlistAtValidation,
            baseFollowedAtValidation = doc.baseFollowedAtValidation,
            preSyncLocal = null,
            snapshotTimestampMs = snapMs,
            deletedProfileSet = deletedProfileIds,
            validProfileIds = validProfileIds,
            blockedDeleteIds = blockedDeleteIds,
            latestTombstonesBeforeTx = loadTombstones(),
            tombstonesOverride = buildTombstoneMapsFromPayload(payload, deletedProfileIds, validProfileIds),
        )
        db.syncApplyCheckpointDao().deleteById(CHECKPOINT_ID)
        return true
    }

    private data class ComputedTombstoneMaps(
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

    private fun buildTombstoneMapsFromPayload(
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

    private fun applyPreferencesAtomically(
        resolvedPayload: UserSyncPayload,
        effectiveWatchlist: List<VodWatchlistItem>?,
        effectiveFollowed: List<FollowedProgrammeRule>?,
        hasWatchlistUpdate: Boolean,
        hasFollowedUpdate: Boolean,
        expectedPrefsRevision: Long?,
        baseWatchlistAtValidation: List<VodWatchlistItem>?,
        baseFollowedAtValidation: List<FollowedProgrammeRule>?,
        preSyncLocal: UserSyncPayload?,
        snapshotTimestampMs: Long?,
        deletedProfileSet: Set<String>,
        validProfileIds: Set<String>?,
        blockedDeleteIds: Set<String>,
        latestTombstonesBeforeTx: UserSyncTombstoneState,
        tombstonesOverride: ComputedTombstoneMaps,
    ) {
        val syncConfigured = isSyncConfiguredOutsideLock()
        val hasSpeedTests = resolvedPayload.speedTestHistory.isNotEmpty() || resolvedPayload.speedTestClearedAtEpochMs > 0L
        val dohUx: SyncedUxSettings? = UxPreferencesStore.withPersonalizationLock {
            val currentRev = prefs.personalizationRevision()
            val finalPersonalization = reconcilePersonalizationForCommitLocked(
                localPrefs = prefs,
                resolvedPayload = resolvedPayload,
                initialWatchlist = effectiveWatchlist,
                initialFollowed = effectiveFollowed,
                hasWatchlistUpdate = hasWatchlistUpdate,
                hasFollowedUpdate = hasFollowedUpdate,
                expectedPrefsRevision = expectedPrefsRevision,
                baseWatchlistAtValidation = baseWatchlistAtValidation,
                baseFollowedAtValidation = baseFollowedAtValidation,
                snapshotTimestampMs = snapshotTimestampMs,
                deletedProfileSet = deletedProfileSet,
                validProfileIds = validProfileIds,
                blockedDeleteIds = blockedDeleteIds,
            )
            val finalWatchlist = finalPersonalization.watchlist
            val finalFollowed = finalPersonalization.followedProgrammes
            val effectiveUxToApply: SyncedUxSettings? = resolvedPayload.uxSettings?.let { incomingUx ->
                val currentUx = if (UxPreferencesStore.hasPersistedUxSettings(prefs)) {
                    UxPreferencesStore.readUxSettings(prefs)
                } else {
                    null
                }
                val revisionAdvanced = expectedPrefsRevision != null && expectedPrefsRevision >= 0L && currentRev != expectedPrefsRevision
                val keepLocalUx = currentUx != null && (
                    (snapshotTimestampMs != null &&
                        currentUx.updatedAtEpochMs > snapshotTimestampMs &&
                        currentUx.updatedAtEpochMs >= incomingUx.updatedAtEpochMs) ||
                        (revisionAdvanced && currentUx.updatedAtEpochMs > incomingUx.updatedAtEpochMs)
                    )
                if (keepLocalUx) null else incomingUx.normalized()
            }
            val resolvedDohUx = resolvedPayload.uxSettings?.let {
                effectiveUxToApply ?: UxPreferencesStore.readUxSettings(prefs)
            }
            val incomingModules = resolvedPayload.enabledAppModules
            val currentModules = if (incomingModules != null) {
                ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.ensureValidSelection()
            } else {
                null
            }
            val modifiedModulesInFlight = incomingModules != null &&
                preSyncLocal != null &&
                currentModules != preSyncLocal.enabledAppModules?.ensureValidSelection()
            val modulesToPersist = if (incomingModules != null && !modifiedModulesInFlight) {
                incomingModules.ensureValidSelection()
            } else {
                null
            }

            UxPreferencesStore.commitAtomicPersonalizationBatch(
                prefs = prefs,
                watchlist = finalWatchlist,
                followedProgrammes = finalFollowed,
                uxSettings = effectiveUxToApply,
                speedTestEntries = if (hasSpeedTests) resolvedPayload.speedTestHistory else null,
                speedTestRemoteClear = if (hasSpeedTests) resolvedPayload.speedTestClearedAtEpochMs else 0L,
                extraWrites = {
                    if (modulesToPersist != null) {
                        ModuleGatingPolicy.writeModulesToEditor(this, modulesToPersist)
                    }
                    synchronized(tombstoneLock) {
                        val latestNow = loadTombstonesLocked(syncConfigured)
                        val nextFavTombstones = LinkedHashMap(tombstonesOverride.favoriteTombstones)
                        val nextFavUpdatedAt = LinkedHashMap(tombstonesOverride.favoriteUpdatedAt)
                        val nextProgTombstones = LinkedHashMap(tombstonesOverride.progressTombstones)
                        val nextProfileTombstones = LinkedHashMap(tombstonesOverride.profileTombstones)
                        val nextProfileUpdatedAt = LinkedHashMap(tombstonesOverride.profileUpdatedAt)
                        val nextCpTombstones = LinkedHashMap(tombstonesOverride.channelPrefTombstones)
                        val nextCpUpdatedAt = LinkedHashMap(tombstonesOverride.channelPrefUpdatedAt)
                        val nextGpTombstones = LinkedHashMap(tombstonesOverride.groupPrefTombstones)
                        val nextGpUpdatedAt = LinkedHashMap(tombstonesOverride.groupPrefUpdatedAt)
                        val nextFavPub = LinkedHashMap(tombstonesOverride.favoriteDeletionPublishedAt)
                        val nextProgPub = LinkedHashMap(tombstonesOverride.progressDeletionPublishedAt)
                        val nextProfPub = LinkedHashMap(tombstonesOverride.profileDeletionPublishedAt)
                        val nextCpPub = LinkedHashMap(tombstonesOverride.channelPrefDeletionPublishedAt)
                        val nextGpPub = LinkedHashMap(tombstonesOverride.groupPrefDeletionPublishedAt)
                        val nextWlPub = LinkedHashMap(latestNow.watchlistDeletionPublishedAt).apply {
                            putAll(tombstonesOverride.watchlistDeletionPublishedAt)
                            finalWatchlist?.filterNot { it.deleted }?.forEach { remove(scopedKey(it.profileId, it.itemKey)) }
                        }
                        val nextFpPub = LinkedHashMap(latestNow.followedDeletionPublishedAt).apply {
                            putAll(tombstonesOverride.followedDeletionPublishedAt)
                            finalFollowed?.filterNot { it.deleted }?.forEach { remove(scopedKey(it.profileId, it.id)) }
                        }

                        // Merge any concurrent tombstone/timestamp mutations recorded while db.runInWriteTransaction was executing.
                        for ((k, ts) in latestNow.favoriteTombstones) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.favoriteTombstones[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts >= (nextFavUpdatedAt[k] ?: 0L)) {
                                nextFavTombstones[k] = maxOf(nextFavTombstones[k] ?: 0L, ts)
                                nextFavUpdatedAt.remove(k)
                                latestNow.favoriteDeletionPublishedAt[k]?.let { nextFavPub[k] = it } ?: nextFavPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.favoriteUpdatedAt) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.favoriteUpdatedAt[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts > (nextFavTombstones[k] ?: 0L)) {
                                nextFavUpdatedAt[k] = maxOf(nextFavUpdatedAt[k] ?: 0L, ts)
                                nextFavTombstones.remove(k)
                                nextFavPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.profileTombstones) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.profileTombstones[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts >= (nextProfileUpdatedAt[k] ?: 0L)) {
                                nextProfileTombstones[k] = maxOf(nextProfileTombstones[k] ?: 0L, ts)
                                nextProfileUpdatedAt.remove(k)
                                latestNow.profileDeletionPublishedAt[k]?.let { nextProfPub[k] = it } ?: nextProfPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.profileUpdatedAt) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.profileUpdatedAt[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts > (nextProfileTombstones[k] ?: 0L)) {
                                nextProfileUpdatedAt[k] = maxOf(nextProfileUpdatedAt[k] ?: 0L, ts)
                                nextProfileTombstones.remove(k)
                                nextProfPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.progressTombstones) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.progressTombstones[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if (changedDuringApply || afterSnap) {
                                nextProgTombstones[k] = maxOf(nextProgTombstones[k] ?: 0L, ts)
                                latestNow.progressDeletionPublishedAt[k]?.let { nextProgPub[k] = it } ?: nextProgPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.channelPrefTombstones) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.channelPrefTombstones[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts >= (nextCpUpdatedAt[k] ?: 0L)) {
                                nextCpTombstones[k] = maxOf(nextCpTombstones[k] ?: 0L, ts)
                                nextCpUpdatedAt.remove(k)
                                latestNow.channelPrefDeletionPublishedAt[k]?.let { nextCpPub[k] = it } ?: nextCpPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.channelPrefUpdatedAt) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.channelPrefUpdatedAt[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts > (nextCpTombstones[k] ?: 0L)) {
                                nextCpUpdatedAt[k] = maxOf(nextCpUpdatedAt[k] ?: 0L, ts)
                                nextCpTombstones.remove(k)
                                nextCpPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.groupPrefTombstones) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.groupPrefTombstones[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts >= (nextGpUpdatedAt[k] ?: 0L)) {
                                nextGpTombstones[k] = maxOf(nextGpTombstones[k] ?: 0L, ts)
                                nextGpUpdatedAt.remove(k)
                                latestNow.groupPrefDeletionPublishedAt[k]?.let { nextGpPub[k] = it } ?: nextGpPub.remove(k)
                            }
                        }
                        for ((k, ts) in latestNow.groupPrefUpdatedAt) {
                            val changedDuringApply = ts != latestTombstonesBeforeTx.groupPrefUpdatedAt[k]
                            val afterSnap = snapshotTimestampMs != null && ts > snapshotTimestampMs
                            if ((changedDuringApply || afterSnap) && ts > (nextGpTombstones[k] ?: 0L)) {
                                nextGpUpdatedAt[k] = maxOf(nextGpUpdatedAt[k] ?: 0L, ts)
                                nextGpTombstones.remove(k)
                                nextGpPub.remove(k)
                            }
                        }

                        val nextModulesKnown = when {
                            modulesToPersist != null -> modulesToPersist
                            modifiedModulesInFlight && currentModules != null -> currentModules
                            else -> latestNow.lastKnownEnabledModules
                        }
                        val nextModulesUpdatedAt = when {
                            modulesToPersist != null -> maxOf(latestNow.enabledModulesUpdatedAtMs, resolvedPayload.enabledAppModulesUpdatedAtEpochMs)
                            modifiedModulesInFlight && currentModules != null -> maxOf(latestNow.enabledModulesUpdatedAtMs, (snapshotTimestampMs ?: 0L) + 1L)
                            else -> latestNow.enabledModulesUpdatedAtMs
                        }

                        val mergedState = UserSyncTombstoneState(
                            favoriteTombstones = nextFavTombstones,
                            progressTombstones = nextProgTombstones,
                            profileTombstones = nextProfileTombstones,
                            favoriteUpdatedAt = nextFavUpdatedAt,
                            channelPrefUpdatedAt = nextCpUpdatedAt,
                            groupPrefUpdatedAt = nextGpUpdatedAt,
                            profileUpdatedAt = nextProfileUpdatedAt,
                            lastKnownEnabledModules = nextModulesKnown,
                            enabledModulesUpdatedAtMs = nextModulesUpdatedAt,
                            channelPrefTombstones = nextCpTombstones,
                            groupPrefTombstones = nextGpTombstones,
                            lastSuccessfulUploadEpochMs = latestNow.lastSuccessfulUploadEpochMs,
                            favoriteDeletionPublishedAt = nextFavPub,
                            progressDeletionPublishedAt = nextProgPub,
                            profileDeletionPublishedAt = nextProfPub,
                            channelPrefDeletionPublishedAt = nextCpPub,
                            groupPrefDeletionPublishedAt = nextGpPub,
                            watchlistDeletionPublishedAt = nextWlPub,
                            followedDeletionPublishedAt = nextFpPub,
                        )
                        val sanitized = sanitizeTombstones(
                            mergedState,
                            nowMs(),
                            protectUnsynced = syncConfigured || mergedState.lastSuccessfulUploadEpochMs > 0L,
                        )
                        putString(PREF_SYNC_TOMBSTONES, json.encodeToString(sanitized))
                    }
                },
            )
            resolvedDohUx
        }
        if (dohUx != null) {
            IptvHttpClient.configureDoh(dohUx.dohEnabled, dohUx.dohProvider)
        }
    }

    private fun recordPublishedUploadTimestamps(uploaded: UserSyncPayload, timestamp: Long) {
        updateTombstones { cur ->
            val nextProfPub = LinkedHashMap(cur.profileDeletionPublishedAt)
            for (p in uploaded.profiles) {
                if (p.deleted && p.id != UserProfileEntity.DEFAULT_ID) {
                    val pub = uploaded.profileDeletionPublishedAtEpochMs[p.id]?.takeIf { it > 0L } ?: timestamp
                    nextProfPub[p.id] = nextProfPub[p.id]?.let { minOf(it, pub) } ?: pub
                }
            }
            val nextFavPub = LinkedHashMap(cur.favoriteDeletionPublishedAt)
            for (f in uploaded.favorites) {
                if (f.deleted) {
                    val key = scopedKey(f.profileId, f.channelId)
                    val pub = f.deletionPublishedAtEpochMs.takeIf { it > 0L } ?: timestamp
                    nextFavPub[key] = nextFavPub[key]?.let { minOf(it, pub) } ?: pub
                }
            }
            val nextProgPub = LinkedHashMap(cur.progressDeletionPublishedAt)
            for (w in uploaded.watchProgress) {
                if (w.deleted) {
                    val key = scopedKey(w.profileId, w.itemKey)
                    val pub = w.deletionPublishedAtEpochMs.takeIf { it > 0L } ?: timestamp
                    nextProgPub[key] = nextProgPub[key]?.let { minOf(it, pub) } ?: pub
                }
            }
            val nextCpPub = LinkedHashMap(cur.channelPrefDeletionPublishedAt)
            for (cp in uploaded.channelPrefs) {
                if (cp.deleted) {
                    val pub = cp.deletionPublishedAtEpochMs.takeIf { it > 0L } ?: timestamp
                    nextCpPub[cp.channelId] = nextCpPub[cp.channelId]?.let { minOf(it, pub) } ?: pub
                }
            }
            val nextGpPub = LinkedHashMap(cur.groupPrefDeletionPublishedAt)
            for (gp in uploaded.groupPrefs) {
                if (gp.deleted) {
                    val pub = gp.deletionPublishedAtEpochMs.takeIf { it > 0L } ?: timestamp
                    nextGpPub[gp.groupKey] = nextGpPub[gp.groupKey]?.let { minOf(it, pub) } ?: pub
                }
            }
            val nextWlPub = LinkedHashMap(cur.watchlistDeletionPublishedAt)
            for (w in uploaded.vodWatchlist) {
                if (w.deleted) {
                    val key = scopedKey(w.profileId, w.itemKey)
                    val pub = w.deletionPublishedAtEpochMs.takeIf { it > 0L } ?: timestamp
                    nextWlPub[key] = nextWlPub[key]?.let { minOf(it, pub) } ?: pub
                }
            }
            val nextFpPub = LinkedHashMap(cur.followedDeletionPublishedAt)
            for (r in uploaded.followedProgrammes) {
                if (r.deleted) {
                    val key = scopedKey(r.profileId, r.id)
                    val pub = r.deletionPublishedAtEpochMs.takeIf { it > 0L } ?: timestamp
                    nextFpPub[key] = nextFpPub[key]?.let { minOf(it, pub) } ?: pub
                }
            }
            cur.copy(
                lastSuccessfulUploadEpochMs = maxOf(cur.lastSuccessfulUploadEpochMs, timestamp),
                profileDeletionPublishedAt = nextProfPub,
                favoriteDeletionPublishedAt = nextFavPub,
                progressDeletionPublishedAt = nextProgPub,
                channelPrefDeletionPublishedAt = nextCpPub,
                groupPrefDeletionPublishedAt = nextGpPub,
                watchlistDeletionPublishedAt = nextWlPub,
                followedDeletionPublishedAt = nextFpPub,
            )
        }
    }

    suspend fun exportLocalPayload(
        deviceId: String,
        exportedAtMs: Long = nowMs(),
    ): UserSyncPayload {
        recoverPendingApplyCheckpointIfNeeded()
        val state = loadTombstones()
        fun resolveExportPublishedAt(confirmed: Long?, deletedAt: Long): Long =
            confirmed?.takeIf { it > 0L }
                ?: if (deletedAt > state.lastSuccessfulUploadEpochMs) exportedAtMs else 0L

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
        val validLocalProfileIds = activeProfileIds + UserProfileEntity.DEFAULT_ID
        val deletedProfileIds = HashSet<String>()
        for ((pid, delTs) in state.profileTombstones) {
            if (pid != UserProfileEntity.DEFAULT_ID && pid !in activeProfileIds) {
                profiles.add(SyncedProfile(id = pid, name = "", updatedAtEpochMs = delTs, deleted = true))
                deletedProfileIds.add(pid)
            }
        }

        // S06: Only export active child rows owned by active local profiles or the default profile.
        val favs = db.favoriteDao().getAllAcrossProfiles()
            .filter { it.profileId in validLocalProfileIds }
            .map { f ->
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
                if (pid !in validLocalProfileIds) continue
                favs.add(
                    SyncedFavorite(
                        profileId = pid,
                        channelId = cid,
                        updatedAtEpochMs = delTs,
                        deleted = true,
                        deletionPublishedAtEpochMs = resolveExportPublishedAt(state.favoriteDeletionPublishedAt[key], delTs),
                    ),
                )
            }
        }

        val progress = db.playbackProgressDao().getAllAcrossProfiles()
            .filter { it.profileId in validLocalProfileIds }
            .map { p ->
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
                if (pid !in validLocalProfileIds) continue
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
                        deletionPublishedAtEpochMs = resolveExportPublishedAt(state.progressDeletionPublishedAt[key], delTs),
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
                val cleanTs = ts.coerceAtLeast(1L)
                channelPrefs.add(
                    SyncedChannelPref(
                        channelId = cid,
                        updatedAtEpochMs = cleanTs,
                        deleted = true,
                        deletionPublishedAtEpochMs = resolveExportPublishedAt(state.channelPrefDeletionPublishedAt[cid], cleanTs),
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
                val cleanTs = ts.coerceAtLeast(1L)
                groupPrefs.add(
                    SyncedGroupPref(
                        groupKey = gk,
                        updatedAtEpochMs = cleanTs,
                        deleted = true,
                        deletionPublishedAtEpochMs = resolveExportPublishedAt(state.groupPrefDeletionPublishedAt[gk], cleanTs),
                    ),
                )
            }
        }

        val uxSettings = if (UxPreferencesStore.hasPersistedUxSettings(prefs)) {
            UxPreferencesStore.readUxSettings(prefs)
        } else {
            null
        }
        // S01 & S05 & S06: Read structured personalization state so recoverable bases are never emitted as empty lists,
        // filter to valid local profiles, and carry publication timestamps on tombstones.
        val watchlistRead = UxPreferencesStore.readVodWatchlistResult(prefs)
        val vodWatchlist = watchlistRead.readableItems
            .filter { it.profileId in validLocalProfileIds }
            .map { item ->
                if (!item.deleted) {
                    item
                } else {
                    val key = scopedKey(item.profileId, item.itemKey)
                    val pub = item.deletionPublishedAtEpochMs.takeIf { it > 0L }
                        ?: resolveExportPublishedAt(state.watchlistDeletionPublishedAt[key], item.updatedAtEpochMs)
                    if (pub == item.deletionPublishedAtEpochMs) item else item.copy(deletionPublishedAtEpochMs = pub)
                }
            }
        val followedRead = UxPreferencesStore.readFollowedProgrammesResult(prefs)
        val followedProgrammes = followedRead.readableItems
            .filter { it.profileId in validLocalProfileIds }
            .map { rule ->
                if (!rule.deleted) {
                    rule
                } else {
                    val key = scopedKey(rule.profileId, rule.id)
                    val pub = rule.deletionPublishedAtEpochMs.takeIf { it > 0L }
                        ?: resolveExportPublishedAt(state.followedDeletionPublishedAt[key], rule.updatedAtEpochMs)
                    if (pub == rule.deletionPublishedAtEpochMs) rule else rule.copy(deletionPublishedAtEpochMs = pub)
                }
            }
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

        val profilePubMap = buildMap<String, Long> {
            for (p in profiles) {
                if (!p.deleted) continue
                val pub = resolveExportPublishedAt(state.profileDeletionPublishedAt[p.id], p.updatedAtEpochMs)
                if (pub > 0L) put(p.id, pub)
            }
        }

        return identity.export(UserSyncPayload(
            exportedAtEpochMs = exportedAtMs,
            deviceId = deviceId,
            profiles = profiles,
            profileDeletionPublishedAtEpochMs = profilePubMap,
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
        recoverPendingApplyCheckpointLocked()
        requireCompatiblePayload(merged)
        val localRows = identity.forLocalApply(merged, preSyncLocal)
        val nextFavTombstones = LinkedHashMap<String, Long>()
        val nextFavUpdatedAt = LinkedHashMap<String, Long>()
        val nextFavPub = LinkedHashMap<String, Long>()
        val nextProgTombstones = LinkedHashMap<String, Long>()
        val nextProgPub = LinkedHashMap<String, Long>()
        val nextProfileTombstones = LinkedHashMap<String, Long>()
        val nextProfileUpdatedAt = LinkedHashMap<String, Long>()
        val nextProfilePub = LinkedHashMap<String, Long>()
        val nextCpUpdatedAt = LinkedHashMap<String, Long>()
        val nextCpTombstones = LinkedHashMap<String, Long>()
        val nextCpPub = LinkedHashMap<String, Long>()
        val nextGpUpdatedAt = LinkedHashMap<String, Long>()
        val nextGpTombstones = LinkedHashMap<String, Long>()
        val nextGpPub = LinkedHashMap<String, Long>()
        val nextWlPub = LinkedHashMap<String, Long>()
        val nextFpPub = LinkedHashMap<String, Long>()

        val incomingProfiles = ArrayList<SyncedProfile>()
        val deletedProfileIds = ArrayList<String>()
        for (p in localRows.profiles) {
            val cleanId = p.id.trim()
            if (cleanId.isEmpty()) continue
            val normalizedProfile = if (cleanId == p.id) p else p.copy(id = cleanId)
            if (normalizedProfile.deleted && cleanId != UserProfileEntity.DEFAULT_ID) {
                deletedProfileIds.add(cleanId)
                nextProfileTombstones[cleanId] = normalizedProfile.updatedAtEpochMs
                localRows.profileDeletionPublishedAtEpochMs[cleanId]?.takeIf { it > 0L }?.let { nextProfilePub[cleanId] = it }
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
                if (f.deletionPublishedAtEpochMs > 0L) nextFavPub[k] = f.deletionPublishedAtEpochMs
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
                if (w.deletionPublishedAtEpochMs > 0L) nextProgPub[k] = w.deletionPublishedAtEpochMs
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
                if (cp.deletionPublishedAtEpochMs > 0L) nextCpPub[cp.channelId] = cp.deletionPublishedAtEpochMs
            } else {
                nextCpUpdatedAt[cp.channelId] = cp.updatedAtEpochMs
            }
        }
        for (gp in localRows.groupPrefs) {
            if (gp.deleted) {
                nextGpTombstones[gp.groupKey] = gp.updatedAtEpochMs
                if (gp.deletionPublishedAtEpochMs > 0L) nextGpPub[gp.groupKey] = gp.deletionPublishedAtEpochMs
            } else {
                nextGpUpdatedAt[gp.groupKey] = gp.updatedAtEpochMs
            }
        }

        // S01 & S02: Preflight personalization health & household limits BEFORE opening any Room write transaction.
        val prelimProfilesById = db.userProfileDao().getAll().associateBy { it.id }
        val prelimProtected = localParentalProtected || prelimProfilesById.values.any { it.isKidsProfile || it.pinHash.isNotBlank() }
        val prelimApproved = allowParentalRelaxations && approvalStillValid?.invoke(prelimProfilesById) == true
        val prelimBlockedDeleteIds = if (prelimProtected && !prelimApproved) {
            detectIncomingParentalRelaxations(prelimProfilesById.values.toList(), merged)
                .filter {
                    it.kind == SyncParentalRelaxationKind.DELETE_KIDS_PROFILE ||
                        it.kind == SyncParentalRelaxationKind.DELETE_PROTECTED_PROFILE
                }
                .mapTo(HashSet()) { it.profileId }
        } else {
            emptySet()
        }
        val prelimDeletedProfileSet = deletedProfileIds.filterNotTo(HashSet()) { it in prelimBlockedDeleteIds }
        val prelimValidProfileIds = (prelimProfilesById.keys - prelimDeletedProfileSet) +
            incomingProfiles.map { it.id } +
            prelimBlockedDeleteIds +
            UserProfileEntity.DEFAULT_ID
        validateMergedPayloadBeforeCommit(
            merged = localRows,
            localPrefs = prefs,
            preSyncLocal = preSyncLocal,
            snapshotTimestampMs = snapshotTimestampMs,
            deletedProfileIds = prelimDeletedProfileSet,
            validProfileIds = prelimValidProfileIds,
            blockedDeleteIds = prelimBlockedDeleteIds,
        )

        var latestTombstonesBeforeTx = UserSyncTombstoneState()
        val deletedProfileSet = HashSet<String>()
        val finalValidProfileSet = HashSet<String>()
        val finalBlockedDeleteSet = HashSet<String>()
        val removedFiles = mutableSetOf<String>()
        val downloadsToPurge = linkedSetOf<String>()
        var committedPersonalization = EffectivePersonalizationLists(watchlist = null, followedProgrammes = null)
        var basePrefsRevisionAtValidation = -1L
        var baseWatchlistAtValidation: List<VodWatchlistItem> = emptyList()
        var baseFollowedAtValidation: List<FollowedProgrammeRule> = emptyList()
        var resolvedCheckpointPayload = localRows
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
                nextProfilePub.remove(pid)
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
                        nextProfilePub.remove(pid)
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

            // S06: Only profiles that survive this transaction (plus DEFAULT_ID) may own child rows.
            val validProfileIds = (existingProfilesById.keys - effectiveDeleteSet) +
                finalProfilesById.keys +
                UserProfileEntity.DEFAULT_ID

            // Drop stale favorite/progress tombstones for profiles that were deleted or do not exist.
            nextFavTombstones.keys.retainAll { splitScopedKey(it).first in validProfileIds }
            nextFavUpdatedAt.keys.retainAll { splitScopedKey(it).first in validProfileIds }
            nextFavPub.keys.retainAll { it in nextFavTombstones }
            nextProgTombstones.keys.retainAll { splitScopedKey(it).first in validProfileIds }
            nextProgPub.keys.retainAll { it in nextProgTombstones }

            // Reconcile favorites inside the write transaction so additions/removals made
            // while remote network I/O was in flight are never clobbered.
            val currentFavMap = db.favoriteDao().getAllAcrossProfiles()
                .associateBy { it.profileId to it.channelId }
            val mergedFavMap = LinkedHashMap<Pair<String, String>, FavoriteChannelEntity>(activeFavs.size)
            for (fav in activeFavs) {
                if (fav.profileId !in effectiveDeleteSet && fav.profileId in validProfileIds) {
                    mergedFavMap[fav.profileId to fav.channelId] = fav
                }
            }
            // Preserve local favorites of any profile whose deletion was blocked by parental controls.
            for ((key, curFav) in currentFavMap) {
                if (key.first in blockedDeleteIds && key !in mergedFavMap) {
                    val scoped = scopedKey(key.first, key.second)
                    if (scoped !in nextFavTombstones) {
                        mergedFavMap[key] = curFav
                        val localUpdatedAt = latestTombstonesBeforeTx.favoriteUpdatedAt[scoped] ?: (curFav.addedEpochSec * 1_000L)
                        nextFavUpdatedAt[scoped] = maxOf(nextFavUpdatedAt[scoped] ?: 0L, localUpdatedAt)
                    }
                }
            }
            if (preSyncLocal != null) {
                val preSyncActiveFavKeys = preSyncLocal.favorites
                    .filterNot { it.deleted }
                    .mapTo(HashSet()) { it.profileId to it.channelId }
                for ((key, curFav) in currentFavMap) {
                    if (key.first in effectiveDeleteSet || key.first !in validProfileIds) continue
                    val scoped = scopedKey(key.first, key.second)
                    val localUpdatedAt = latestTombstonesBeforeTx.favoriteUpdatedAt[scoped] ?: 0L
                    val addedDuringSync = key !in preSyncActiveFavKeys
                    val updatedAfterSnap = snapshotTimestampMs != null && localUpdatedAt > snapshotTimestampMs
                    if (addedDuringSync || updatedAfterSnap) {
                        mergedFavMap[key] = curFav
                        nextFavTombstones.remove(scoped)
                        nextFavPub.remove(scoped)
                        nextFavUpdatedAt[scoped] = maxOf(
                            localUpdatedAt,
                            curFav.addedEpochSec * 1_000L,
                            (snapshotTimestampMs ?: 0L) + 1L,
                        )
                    }
                }
                for (key in preSyncActiveFavKeys) {
                    if (key.first in effectiveDeleteSet || key.first !in validProfileIds) continue
                    if (key !in currentFavMap) {
                        val scoped = scopedKey(key.first, key.second)
                        val localDelTs = latestTombstonesBeforeTx.favoriteTombstones[scoped] ?: 0L
                        mergedFavMap.remove(key)
                        nextFavUpdatedAt.remove(scoped)
                        nextFavTombstones[scoped] = maxOf(localDelTs, (snapshotTimestampMs ?: 0L) + 1L)
                        nextFavPub.remove(scoped)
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
                if (prog.profileId !in effectiveDeleteSet && prog.profileId in validProfileIds) {
                    mergedProgMap[prog.profileId to prog.itemKey] = prog
                }
            }
            for ((key, curProg) in currentProgMap) {
                if (key.first in blockedDeleteIds && key !in mergedProgMap) {
                    val scoped = scopedKey(key.first, key.second)
                    if (scoped !in nextProgTombstones) {
                        mergedProgMap[key] = curProg
                    }
                }
            }
            if (preSyncLocal != null) {
                val preSyncActiveProgKeys = preSyncLocal.watchProgress
                    .filterNot { it.deleted }
                    .mapTo(HashSet()) { it.profileId to it.itemKey }
                for (key in preSyncActiveProgKeys) {
                    if (key.first in effectiveDeleteSet || key.first !in validProfileIds) continue
                    if (key !in currentProgMap) {
                        val scoped = scopedKey(key.first, key.second)
                        val localDelTs = latestTombstonesBeforeTx.progressTombstones[scoped] ?: 0L
                        val deletedAt = maxOf(localDelTs, (snapshotTimestampMs ?: 0L) + 1L)
                        val candidate = mergedProgMap[key]
                        if (candidate == null || candidate.updatedAtEpochMs <= deletedAt) {
                            mergedProgMap.remove(key)
                            nextProgTombstones[scoped] = deletedAt
                            nextProgPub.remove(scoped)
                        }
                    }
                }
            }
            for ((key, curProg) in currentProgMap) {
                if (key.first in effectiveDeleteSet || key.first !in validProfileIds) continue
                val scoped = scopedKey(key.first, key.second)
                val deletedAt = nextProgTombstones[scoped]
                val newerThanSnap = snapshotTimestampMs != null && curProg.updatedAtEpochMs > snapshotTimestampMs
                val newerThanMerged = mergedProgMap[key]?.let { curProg.updatedAtEpochMs > it.updatedAtEpochMs } ?: false
                if ((newerThanSnap || newerThanMerged) && (deletedAt == null || curProg.updatedAtEpochMs >= deletedAt)) {
                    mergedProgMap[key] = curProg
                    nextProgTombstones.remove(scoped)
                    nextProgPub.remove(scoped)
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
                        nextCpPub.remove(cp.channelId)
                    } else {
                        cpDeletes.add(cp.channelId)
                        nextCpTombstones[cp.channelId] = effectiveTs
                        nextCpUpdatedAt.remove(cp.channelId)
                        nextCpPub.remove(cp.channelId)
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
                            nextCpPub.remove(cid)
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
                        nextGpPub.remove(gp.groupKey)
                    } else {
                        if (finalGpMap.remove(gp.groupKey) != null) gpDeletedAny = true
                        nextGpTombstones[gp.groupKey] = effectiveTs
                        nextGpUpdatedAt.remove(gp.groupKey)
                        nextGpPub.remove(gp.groupKey)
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
                            nextGpPub.remove(gk)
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

            // S01 & S02: Re-verify personalization health & limits with the exact post-reconciliation
            // profile set BEFORE committing Room, and bind the validation result to prefs.personalizationRevision().
            finalValidProfileSet.clear()
            finalValidProfileSet.addAll(validProfileIds)
            finalBlockedDeleteSet.clear()
            finalBlockedDeleteSet.addAll(blockedDeleteIds)
            committedPersonalization = UxPreferencesStore.withPersonalizationLock {
                Companion.validatePersonalizationStoreHealth(prefs)
                basePrefsRevisionAtValidation = prefs.personalizationRevision()
                baseWatchlistAtValidation = UxPreferencesStore.readVodWatchlist(prefs, includeDeleted = true)
                baseFollowedAtValidation = UxPreferencesStore.readFollowedProgrammes(prefs, includeDeleted = true)
                computeAndValidateEffectivePersonalizationLocked(
                    localPrefs = prefs,
                    localRows = localRows,
                    preSyncLocal = preSyncLocal,
                    snapshotTimestampMs = snapshotTimestampMs,
                    deletedProfileSet = effectiveDeleteSet,
                    validProfileIds = validProfileIds,
                    blockedDeleteIds = blockedDeleteIds,
                )
            }
            committedPersonalization.watchlist?.forEach { w ->
                if (w.deleted && w.deletionPublishedAtEpochMs > 0L) {
                    nextWlPub[scopedKey(w.profileId, w.itemKey)] = w.deletionPublishedAtEpochMs
                }
            }
            committedPersonalization.followedProgrammes?.forEach { r ->
                if (r.deleted && r.deletionPublishedAtEpochMs > 0L) {
                    nextFpPub[scopedKey(r.profileId, r.id)] = r.deletionPublishedAtEpochMs
                }
            }

            resolvedCheckpointPayload = localRows.copy(
                profiles = finalProfilesById.values.map { p ->
                    SyncedProfile(
                        id = p.id,
                        name = p.name,
                        avatarColor = p.avatarColor,
                        isKidsProfile = p.isKidsProfile,
                        pinHash = p.pinHash,
                        allowedGroupsJson = p.allowedGroupsJson,
                        countryFilterJson = p.countryFilterJson,
                        createdAtEpochMs = p.createdAtEpochMs,
                        updatedAtEpochMs = nextProfileUpdatedAt[p.id] ?: p.createdAtEpochMs,
                        deleted = false,
                        plexHomeUserUuid = p.plexHomeUserUuid,
                    )
                } + nextProfileTombstones.entries.map { (pid, ts) ->
                    SyncedProfile(id = pid, name = "", updatedAtEpochMs = ts, deleted = true)
                },
                profileDeletionPublishedAtEpochMs = nextProfilePub.toMap(),
                favorites = mergedFavMap.values.map { f ->
                    val scoped = scopedKey(f.profileId, f.channelId)
                    SyncedFavorite(
                        profileId = f.profileId,
                        channelId = f.channelId,
                        addedEpochSec = f.addedEpochSec,
                        sortOrder = f.sortOrder,
                        updatedAtEpochMs = nextFavUpdatedAt[scoped] ?: (f.addedEpochSec * 1_000L),
                        deleted = false,
                    )
                } + nextFavTombstones.entries.map { (scoped, ts) ->
                    val (pid, cid) = splitScopedKey(scoped)
                    SyncedFavorite(
                        profileId = pid,
                        channelId = cid,
                        updatedAtEpochMs = ts,
                        deleted = true,
                        deletionPublishedAtEpochMs = nextFavPub[scoped] ?: 0L,
                    )
                },
                watchProgress = mergedProgMap.values.map { p ->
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
                } + nextProgTombstones.entries.map { (scoped, ts) ->
                    val (pid, itemKey) = splitScopedKey(scoped)
                    SyncedWatchProgress(
                        profileId = pid,
                        itemKey = itemKey,
                        itemType = itemKey.substringBefore(':', "vod"),
                        itemId = itemKey.substringAfter(':', itemKey),
                        title = "",
                        positionMs = 0L,
                        durationMs = 0L,
                        updatedAtEpochMs = ts,
                        deleted = true,
                        deletionPublishedAtEpochMs = nextProgPub[scoped] ?: 0L,
                    )
                },
                vodWatchlist = committedPersonalization.watchlist.orEmpty(),
                followedProgrammes = committedPersonalization.followedProgrammes.orEmpty(),
            )
            val checkpointNow = nowMs()
            val checkpointDoc = SyncApplyCheckpointDocument(
                payload = resolvedCheckpointPayload,
                expectedPrefsRevision = basePrefsRevisionAtValidation,
                hasWatchlistUpdate = committedPersonalization.watchlist != null,
                hasFollowedUpdate = committedPersonalization.followedProgrammes != null,
                baseWatchlistAtValidation = baseWatchlistAtValidation,
                baseFollowedAtValidation = baseFollowedAtValidation,
                validProfileIds = validProfileIds.toList(),
                deletedProfileIds = effectiveDeleteSet.toList(),
                blockedDeleteIds = blockedDeleteIds.toList(),
            )
            db.syncApplyCheckpointDao().upsert(
                SyncApplyCheckpointEntity(
                    id = CHECKPOINT_ID,
                    operationId = "sync-$checkpointNow-${merged.deviceId.take(24)}",
                    phase = SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED,
                    snapshotTimestampMs = snapshotTimestampMs ?: merged.exportedAtEpochMs,
                    payloadJson = syncPayloadJson.encodeToString(checkpointDoc),
                    updatedAtEpochMs = checkpointNow,
                ),
            )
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

        // S02: Commit ALL PreferencesStore updates in a single atomic prefs.edit(commit = true) block,
        // reconciling any concurrent local personalization edits committed after validation,
        // then clear the crash-recovery checkpoint only after PreferencesStore succeeds.
        applyPreferencesAtomically(
            resolvedPayload = resolvedCheckpointPayload,
            effectiveWatchlist = committedPersonalization.watchlist,
            effectiveFollowed = committedPersonalization.followedProgrammes,
            hasWatchlistUpdate = committedPersonalization.watchlist != null,
            hasFollowedUpdate = committedPersonalization.followedProgrammes != null,
            expectedPrefsRevision = basePrefsRevisionAtValidation,
            baseWatchlistAtValidation = baseWatchlistAtValidation,
            baseFollowedAtValidation = baseFollowedAtValidation,
            preSyncLocal = preSyncLocal,
            snapshotTimestampMs = snapshotTimestampMs,
            deletedProfileSet = deletedProfileSet,
            validProfileIds = finalValidProfileSet,
            blockedDeleteIds = finalBlockedDeleteSet,
            latestTombstonesBeforeTx = latestTombstonesBeforeTx,
            tombstonesOverride = ComputedTombstoneMaps(
                favoriteTombstones = nextFavTombstones,
                favoriteUpdatedAt = nextFavUpdatedAt,
                progressTombstones = nextProgTombstones,
                profileTombstones = nextProfileTombstones,
                profileUpdatedAt = nextProfileUpdatedAt,
                channelPrefUpdatedAt = nextCpUpdatedAt,
                channelPrefTombstones = nextCpTombstones,
                groupPrefUpdatedAt = nextGpUpdatedAt,
                groupPrefTombstones = nextGpTombstones,
                favoriteDeletionPublishedAt = nextFavPub,
                progressDeletionPublishedAt = nextProgPub,
                profileDeletionPublishedAt = nextProfilePub,
                channelPrefDeletionPublishedAt = nextCpPub,
                groupPrefDeletionPublishedAt = nextGpPub,
                watchlistDeletionPublishedAt = nextWlPub,
                followedDeletionPublishedAt = nextFpPub,
            ),
        )
        db.syncApplyCheckpointDao().deleteById(CHECKPOINT_ID)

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
                // S02: Recover any interrupted cross-store apply checkpoint before exporting or syncing.
                recoverPendingApplyCheckpointIfNeeded()
                // S01: Refuse to upload or overwrite while a personalization store is damaged.
                validatePersonalizationStoreHealth(prefs)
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
                                            mergeSyncPayloads(
                                                local = localPayload,
                                                remote = remotePayload,
                                                preserveUnpublishedLocalDeletions = true,
                                            ).copy(
                                                exportedAtEpochMs = timestamp,
                                                deviceId = deviceId,
                                            )
                                        } else {
                                            localPayload
                                        }
                                        pendingConfirmation = reviewRequired(merged, remoteEnvelope)
                                        if (pendingConfirmation != null) return@withExclusiveIndexLockSession true
                                        // S01 & S02: Validate household limits & store health BEFORE uploading to SMB NAS.
                                        validateMergedPayloadBeforeCommit(
                                            merged = merged,
                                            localPrefs = prefs,
                                            preSyncLocal = localPayload,
                                            snapshotTimestampMs = timestamp,
                                            deletedProfileIds = merged.profiles.asSequence()
                                                .filter { it.deleted && it.id.trim() != UserProfileEntity.DEFAULT_ID }
                                                .mapTo(HashSet()) { it.id.trim() },
                                        )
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
                        recordPublishedUploadTimestamps(finalMerged, timestamp)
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
                            mergeSyncPayloads(
                                local = localPayload,
                                remote = remotePayload,
                                preserveUnpublishedLocalDeletions = true,
                            ).copy(
                                exportedAtEpochMs = timestamp,
                                deviceId = deviceId,
                            )
                        } else {
                            localPayload
                        }
                        reviewRequired(merged, remoteEnvelope)?.let { return@withLock it }
                        // S01 & S02: Validate household limits & store health BEFORE uploading to WebDAV.
                        validateMergedPayloadBeforeCommit(
                            merged = merged,
                            localPrefs = prefs,
                            preSyncLocal = localPayload,
                            snapshotTimestampMs = timestamp,
                            deletedProfileIds = merged.profiles.asSequence()
                                .filter { it.deleted && it.id.trim() != UserProfileEntity.DEFAULT_ID }
                                .mapTo(HashSet()) { it.id.trim() },
                        )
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
                    recordPublishedUploadTimestamps(merged, timestamp)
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
        const val CHECKPOINT_ID = "user_sync_apply"
        const val DEFAULT_WEBDAV_SYNC_FILE = "dialbird-sync.enc.json"
        const val TOMBSTONE_TTL_MS = 90L * 24L * 60L * 60L * 1000L
        const val MAX_PROGRESS_TOMBSTONES = 2_000
        const val MAX_CHANNEL_PREF_TIMESTAMPS = 2_000
        const val MAX_FAVORITE_UPDATED_TIMESTAMPS = 2_000
        const val MAX_FAVORITE_TOMBSTONES = 500
        const val MAX_GROUP_PREF_TIMESTAMPS = 500
        const val MAX_PROFILE_TOMBSTONES = 500
        const val MAX_UNSYNCED_TOMBSTONE_ENTRIES = ConfigBackupCodec.MAX_CHANNEL_PREFS

        /** Validates that neither persisted personalization store is damaged before sync or restore (S01). */
        fun validatePersonalizationStoreHealth(prefs: PreferencesStore) {
            val watchlistResult = UxPreferencesStore.readVodWatchlistResult(prefs)
            if (watchlistResult.isDamaged) {
                throw CorruptPersonalizationStoreException(
                    storeKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON,
                    message = "VOD watchlist data is damaged and must be repaired before syncing.",
                )
            }
            val followedResult = UxPreferencesStore.readFollowedProgrammesResult(prefs)
            if (followedResult.isDamaged) {
                throw CorruptPersonalizationStoreException(
                    storeKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON,
                    message = "Followed programmes data is damaged and must be repaired before syncing.",
                )
            }
        }

        private fun pruneTombstoneMap(
            map: Map<String, Long>,
            publishedAt: Map<String, Long>,
            maxEntries: Int,
            cutoffMs: Long,
            protectAfterMs: Long? = null,
            hardCap: Int = MAX_UNSYNCED_TOMBSTONE_ENTRIES,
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
                val keptProtected = if (protectedEntries.size <= hardCap) {
                    protectedEntries
                } else {
                    protectedEntries.sortedByDescending { it.value }.take(hardCap)
                }
                val keptSynced = if (syncedEntries.size <= maxEntries) {
                    syncedEntries
                } else {
                    syncedEntries.sortedByDescending { retentionAnchor(it.key, it.value) }.take(maxEntries)
                }
                val totalSize = keptProtected.size + keptSynced.size
                if (totalSize == map.size) return map
                return LinkedHashMap<String, Long>(totalSize).apply {
                    for (e in keptProtected) put(e.key, e.value)
                    for (e in keptSynced) put(e.key, e.value)
                }
            }
            val filtered = if (cutoffMs > 0L) {
                map.entries.filter { retentionAnchor(it.key, it.value) >= cutoffMs }
            } else {
                map.entries.toList()
            }
            if (filtered.size <= maxEntries) {
                return if (filtered.size == map.size) map
                else LinkedHashMap<String, Long>(filtered.size).apply {
                    for (e in filtered) put(e.key, e.value)
                }
            }
            val top = filtered.sortedByDescending { retentionAnchor(it.key, it.value) }.take(maxEntries)
            return LinkedHashMap<String, Long>(top.size).apply {
                for (e in top) put(e.key, e.value)
            }
        }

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
            val favTomb = pruneTombstoneMap(state.favoriteTombstones, state.favoriteDeletionPublishedAt, MAX_FAVORITE_TOMBSTONES, cutoffMs, protectAfterMs)
            val progTomb = pruneTombstoneMap(state.progressTombstones, state.progressDeletionPublishedAt, MAX_PROGRESS_TOMBSTONES, cutoffMs, protectAfterMs)
            val profTomb = pruneTombstoneMap(state.profileTombstones, state.profileDeletionPublishedAt, MAX_PROFILE_TOMBSTONES, cutoffMs, protectAfterMs)
            val cpTomb = pruneTombstoneMap(state.channelPrefTombstones, state.channelPrefDeletionPublishedAt, MAX_CHANNEL_PREF_TIMESTAMPS, cutoffMs, protectAfterMs)
            val gpTomb = pruneTombstoneMap(state.groupPrefTombstones, state.groupPrefDeletionPublishedAt, MAX_GROUP_PREF_TIMESTAMPS, cutoffMs, protectAfterMs)
            return state.copy(
                favoriteTombstones = favTomb,
                progressTombstones = progTomb,
                profileTombstones = profTomb,
                favoriteUpdatedAt = pruneTimestampMap(state.favoriteUpdatedAt, MAX_FAVORITE_UPDATED_TIMESTAMPS, cutoffMs, protectAfterMs),
                channelPrefUpdatedAt = pruneTimestampMap(state.channelPrefUpdatedAt, MAX_CHANNEL_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
                groupPrefUpdatedAt = pruneTimestampMap(state.groupPrefUpdatedAt, MAX_GROUP_PREF_TIMESTAMPS, cutoffMs, protectAfterMs),
                profileUpdatedAt = pruneTimestampMap(state.profileUpdatedAt, MAX_PROFILE_TOMBSTONES, cutoffMs, protectAfterMs),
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
                favorites = compactDeletedItems(payload.favorites, { it.deleted }, {
                    it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
                }, cap(MAX_FAVORITE_TOMBSTONES), cutoffMs),
                watchProgress = compactDeletedItems(payload.watchProgress, { it.deleted }, {
                    it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
                }, cap(MAX_PROGRESS_TOMBSTONES), cutoffMs),
                channelPrefs = compactDeletedItems(payload.channelPrefs, { it.deleted }, {
                    it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
                }, cap(MAX_CHANNEL_PREF_TIMESTAMPS), cutoffMs),
                groupPrefs = compactDeletedItems(payload.groupPrefs, { it.deleted }, {
                    it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
                }, cap(MAX_GROUP_PREF_TIMESTAMPS), cutoffMs),
                vodWatchlist = compactDeletedItems(payload.vodWatchlist, { it.deleted }, {
                    it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
                }, cap(MAX_PROFILE_TOMBSTONES), cutoffMs),
                followedProgrammes = compactDeletedItems(payload.followedProgrammes, { it.deleted }, {
                    it.deletionPublishedAtEpochMs.takeIf { ts -> ts > 0L } ?: it.updatedAtEpochMs
                }, cap(MAX_PROFILE_TOMBSTONES), cutoffMs),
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
         * Resolves the first-confirmed-publication retention anchor for a surviving tombstone (S05):
         * - Conflict ordering ALWAYS uses `updatedAtEpochMs` (so fresh re-adds beat older deletes).
         * - If remote already published this tombstone, retain its existing publication anchor (never extending TTL).
         * - If local carries an explicit publication timestamp (e.g. unacknowledged local delete from export), retain it.
         * - If an unstamped delete is newly superseding an active peer record, stamp publication time now so a
         *   long-offline delete survives its first 90-day propagation window.
         * - Unstamped legacy tombstones with no active peer record fall back to `updatedAtEpochMs` so they compact.
         */
        private fun resolveDeletionPublishedAt(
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
        ): Long {
            val remoteIsFreshEmpty = !remotePresent && remoteExportedAtMs <= 0L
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
                localPresent && localDeleted && localPublishedAt > 0L ->
                    localPublishedAt
                localPresent && localDeleted && (
                    (remotePresent && !remoteDeleted) ||
                        remoteIsFreshEmpty ||
                        preserveUnpublishedLocalDeletions
                    ) ->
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
         * Deterministic, timestamp-based merge across profiles, scoped favorites (with tombstones),
         * watch progress (with tombstones), channel preferences, and group preferences.
         *
         * When [preserveUnpublishedLocalDeletions] is true (used by [syncNow] and callers merging an
         * offline device against a fresh empty remote), unconfirmed local tombstones are stamped with
         * their first-publication timestamp instead of expiring against an empty remote (S05).
         * Legacy 2-argument callers merging unstamped tombstones against a timestamped empty remote
         * preserve compaction compatibility.
         */
        fun mergeSyncPayloads(
            local: UserSyncPayload,
            remote: UserSyncPayload,
            preserveUnpublishedLocalDeletions: Boolean = false,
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
            // S06: Reconcile winning profile deletions and quarantine children whose non-default
            // owner does not exist in mergedProfiles before finalizing dependent child collections.
            val survivingProfileIds = mergedProfiles.asSequence()
                .filter { !it.deleted && it.id.isNotBlank() }
                .mapTo(HashSet()) { it.id }
                .apply { add(UserProfileEntity.DEFAULT_ID) }

            val mergedAtMs = maxOf(local.exportedAtEpochMs, aligned.exportedAtEpochMs)
            val tombstoneCutoffMs = if (mergedAtMs > TOMBSTONE_TTL_MS) mergedAtMs - TOMBSTONE_TTL_MS else 0L

            val localFavByKey = local.favorites.associateBy { it.profileId to it.channelId }
            val remoteFavByKey = aligned.favorites.associateBy { it.profileId to it.channelId }
            val mergedFavorites = mergeByKey(
                local = local.favorites,
                remote = aligned.favorites,
                keyOf = { it.profileId to it.channelId },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b -> if (a.deleted != b.deleted) (if (a.deleted) a else b) else if (a.sortOrder <= b.sortOrder) a else b },
            ).filter { it.profileId in survivingProfileIds }.map { item ->
                if (!item.deleted) item else {
                    val key = item.profileId to item.channelId
                    val l = localFavByKey[key]
                    val r = remoteFavByKey[key]
                    val pub = resolveDeletionPublishedAt(
                        deletionUpdatedAt = item.updatedAtEpochMs,
                        localPresent = l != null,
                        localDeleted = l?.deleted == true,
                        localUpdatedAt = l?.updatedAtEpochMs ?: 0L,
                        localPublishedAt = l?.deletionPublishedAtEpochMs ?: 0L,
                        remotePresent = r != null,
                        remoteDeleted = r?.deleted == true,
                        remoteUpdatedAt = r?.updatedAtEpochMs ?: 0L,
                        remotePublishedAt = r?.deletionPublishedAtEpochMs ?: 0L,
                        localExportedAtMs = local.exportedAtEpochMs,
                        remoteExportedAtMs = aligned.exportedAtEpochMs,
                        mergedAtMs = mergedAtMs,
                        preserveUnpublishedLocalDeletions = preserveUnpublishedLocalDeletions,
                    )
                    if (pub == item.deletionPublishedAtEpochMs) item else item.copy(deletionPublishedAtEpochMs = pub)
                }
            }

            val localProgFiltered = local.watchProgress.filterNot { it.itemType == "dispatcharr_dvr" || it.itemKey.startsWith("dispatcharr_dvr:") }
            val remoteProgFiltered = aligned.watchProgress.filterNot { it.itemType == "dispatcharr_dvr" || it.itemKey.startsWith("dispatcharr_dvr:") }
            val localProgByKey = localProgFiltered.associateBy { it.profileId to it.itemKey }
            val remoteProgByKey = remoteProgFiltered.associateBy { it.profileId to it.itemKey }
            val mergedProgress = mergeByKey(
                local = localProgFiltered,
                remote = remoteProgFiltered,
                keyOf = { it.profileId to it.itemKey },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    // A rating can be added without a newer timestamp, so both devices must settle on the same one.
                    else if (a.positionMs == b.positionMs) (if (a.contentRating >= b.contentRating) a else b)
                    else if (a.positionMs > b.positionMs) a else b
                },
            ).filter { it.profileId in survivingProfileIds }.map { item ->
                if (!item.deleted) item else {
                    val key = item.profileId to item.itemKey
                    val l = localProgByKey[key]
                    val r = remoteProgByKey[key]
                    val pub = resolveDeletionPublishedAt(
                        deletionUpdatedAt = item.updatedAtEpochMs,
                        localPresent = l != null,
                        localDeleted = l?.deleted == true,
                        localUpdatedAt = l?.updatedAtEpochMs ?: 0L,
                        localPublishedAt = l?.deletionPublishedAtEpochMs ?: 0L,
                        remotePresent = r != null,
                        remoteDeleted = r?.deleted == true,
                        remoteUpdatedAt = r?.updatedAtEpochMs ?: 0L,
                        remotePublishedAt = r?.deletionPublishedAtEpochMs ?: 0L,
                        localExportedAtMs = local.exportedAtEpochMs,
                        remoteExportedAtMs = aligned.exportedAtEpochMs,
                        mergedAtMs = mergedAtMs,
                        preserveUnpublishedLocalDeletions = preserveUnpublishedLocalDeletions,
                    )
                    if (pub == item.deletionPublishedAtEpochMs) item else item.copy(deletionPublishedAtEpochMs = pub)
                }
            }
            // A device that does not store ratings can still send the newest position.
            val knownRatings = (aligned.watchProgress.asSequence() + local.watchProgress.asSequence())
                .filter { !it.deleted && it.contentRating.isNotBlank() }
                .associate { (it.profileId to it.itemKey) to it.contentRating }
            // A newer edit from a legacy peer cannot express a change to the chain.
            // Preserve it in the published payload too, so fresh devices receive it.
            val knownSlots = (local.channelPrefs.asSequence() + aligned.channelPrefs.asSequence())
                .filter { !it.deleted && it.backupChannelIds != null }
                .associate { it.channelId to it.backupChannelIds }
            val localCpByKey = local.channelPrefs.associateBy { it.channelId }
            val remoteCpByKey = aligned.channelPrefs.associateBy { it.channelId }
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
                if (!pref.deleted) {
                    if (pref.backupChannelIds != null) pref else pref.copy(backupChannelIds = knownSlots[pref.channelId])
                } else {
                    val l = localCpByKey[pref.channelId]
                    val r = remoteCpByKey[pref.channelId]
                    val pub = resolveDeletionPublishedAt(
                        deletionUpdatedAt = pref.updatedAtEpochMs,
                        localPresent = l != null,
                        localDeleted = l?.deleted == true,
                        localUpdatedAt = l?.updatedAtEpochMs ?: 0L,
                        localPublishedAt = l?.deletionPublishedAtEpochMs ?: 0L,
                        remotePresent = r != null,
                        remoteDeleted = r?.deleted == true,
                        remoteUpdatedAt = r?.updatedAtEpochMs ?: 0L,
                        remotePublishedAt = r?.deletionPublishedAtEpochMs ?: 0L,
                        localExportedAtMs = local.exportedAtEpochMs,
                        remoteExportedAtMs = aligned.exportedAtEpochMs,
                        mergedAtMs = mergedAtMs,
                        preserveUnpublishedLocalDeletions = preserveUnpublishedLocalDeletions,
                    )
                    if (pub == pref.deletionPublishedAtEpochMs) pref else pref.copy(deletionPublishedAtEpochMs = pub)
                }
            }
            val localGpByKey = local.groupPrefs.associateBy { it.groupKey }
            val remoteGpByKey = aligned.groupPrefs.associateBy { it.groupKey }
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
            ).map { pref ->
                if (!pref.deleted) pref else {
                    val l = localGpByKey[pref.groupKey]
                    val r = remoteGpByKey[pref.groupKey]
                    val pub = resolveDeletionPublishedAt(
                        deletionUpdatedAt = pref.updatedAtEpochMs,
                        localPresent = l != null,
                        localDeleted = l?.deleted == true,
                        localUpdatedAt = l?.updatedAtEpochMs ?: 0L,
                        localPublishedAt = l?.deletionPublishedAtEpochMs ?: 0L,
                        remotePresent = r != null,
                        remoteDeleted = r?.deleted == true,
                        remoteUpdatedAt = r?.updatedAtEpochMs ?: 0L,
                        remotePublishedAt = r?.deletionPublishedAtEpochMs ?: 0L,
                        localExportedAtMs = local.exportedAtEpochMs,
                        remoteExportedAtMs = aligned.exportedAtEpochMs,
                        mergedAtMs = mergedAtMs,
                        preserveUnpublishedLocalDeletions = preserveUnpublishedLocalDeletions,
                    )
                    if (pub == pref.deletionPublishedAtEpochMs) pref else pref.copy(deletionPublishedAtEpochMs = pub)
                }
            }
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
            val localCanonicalWatchlist = local.vodWatchlist.map { it.canonicalWatchlistItem() }
            val remoteCanonicalWatchlist = aligned.vodWatchlist.map { it.canonicalWatchlistItem() }
            val localWlByKey = localCanonicalWatchlist.associateBy { it.profileId to it.itemKey }
            val remoteWlByKey = remoteCanonicalWatchlist.associateBy { it.profileId to it.itemKey }
            val mergedWatchlist = mergeByKey(
                local = localCanonicalWatchlist,
                remote = remoteCanonicalWatchlist,
                keyOf = { it.profileId to it.itemKey },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    else if (a.isAdult != b.isAdult) {
                        // A relayed legacy copy must not erase a known provider flag.
                        if (a.isAdult == true || b.isAdult == null) a else b
                    } else if (a.addedAtEpochMs >= b.addedAtEpochMs) a else b
                },
            ).filter { it.profileId in survivingProfileIds }.map { item ->
                if (!item.deleted) item else {
                    val key = item.profileId to item.itemKey
                    val l = localWlByKey[key]
                    val r = remoteWlByKey[key]
                    val pub = resolveDeletionPublishedAt(
                        deletionUpdatedAt = item.updatedAtEpochMs,
                        localPresent = l != null,
                        localDeleted = l?.deleted == true,
                        localUpdatedAt = l?.updatedAtEpochMs ?: 0L,
                        localPublishedAt = l?.deletionPublishedAtEpochMs ?: 0L,
                        remotePresent = r != null,
                        remoteDeleted = r?.deleted == true,
                        remoteUpdatedAt = r?.updatedAtEpochMs ?: 0L,
                        remotePublishedAt = r?.deletionPublishedAtEpochMs ?: 0L,
                        localExportedAtMs = local.exportedAtEpochMs,
                        remoteExportedAtMs = aligned.exportedAtEpochMs,
                        mergedAtMs = mergedAtMs,
                        preserveUnpublishedLocalDeletions = preserveUnpublishedLocalDeletions,
                    )
                    if (pub == item.deletionPublishedAtEpochMs) item else item.copy(deletionPublishedAtEpochMs = pub)
                }
            }
            val localFpByKey = local.followedProgrammes.associateBy { it.profileId to it.id }
            val remoteFpByKey = aligned.followedProgrammes.associateBy { it.profileId to it.id }
            val mergedFollowed = mergeByKey(
                local = local.followedProgrammes,
                remote = aligned.followedProgrammes,
                keyOf = { it.profileId to it.id },
                timestampOf = { it.updatedAtEpochMs },
                tieBreak = { a, b ->
                    if (a.deleted != b.deleted) (if (a.deleted) a else b)
                    else if (a.titleQuery <= b.titleQuery) a else b
                },
            ).filter { it.profileId in survivingProfileIds }.map { rule ->
                if (!rule.deleted) rule else {
                    val key = rule.profileId to rule.id
                    val l = localFpByKey[key]
                    val r = remoteFpByKey[key]
                    val pub = resolveDeletionPublishedAt(
                        deletionUpdatedAt = rule.updatedAtEpochMs,
                        localPresent = l != null,
                        localDeleted = l?.deleted == true,
                        localUpdatedAt = l?.updatedAtEpochMs ?: 0L,
                        localPublishedAt = l?.deletionPublishedAtEpochMs ?: 0L,
                        remotePresent = r != null,
                        remoteDeleted = r?.deleted == true,
                        remoteUpdatedAt = r?.updatedAtEpochMs ?: 0L,
                        remotePublishedAt = r?.deletionPublishedAtEpochMs ?: 0L,
                        localExportedAtMs = local.exportedAtEpochMs,
                        remoteExportedAtMs = aligned.exportedAtEpochMs,
                        mergedAtMs = mergedAtMs,
                        preserveUnpublishedLocalDeletions = preserveUnpublishedLocalDeletions,
                    )
                    if (pub == rule.deletionPublishedAtEpochMs) rule else rule.copy(deletionPublishedAtEpochMs = pub)
                }
            }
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
