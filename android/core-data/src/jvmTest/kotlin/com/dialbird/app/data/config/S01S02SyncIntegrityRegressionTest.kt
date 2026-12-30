package com.dialbird.app.data.config

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.SyncApplyCheckpointEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.HttpRawResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent regression suite for S01 (damaged personalization journal/base protection & recovery)
 * and S02 (household limit preflight validation, zero partial Room commit, and crash-recovery checkpoint).
 * Adapted from diagnostic fixture AuditDeepSyncLimits.
 */
class S01S02SyncIntegrityRegressionTest {

    private class FaultInjectingPreferencesStore(
        private val delegate: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        val failNextCommit: AtomicBoolean = AtomicBoolean(false),
    ) : PreferencesStore by delegate {
        override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
            if (commit && failNextCommit.compareAndSet(true, false)) {
                throw IllegalStateException("Simulated crash before preferences commit")
            }
            return delegate.edit(commit, block)
        }
    }

    @Test
    fun s01_damagedWatchlistEditLogBlocksDestructiveSyncPreservesBaseAndRecoversCleanly() = runBlocking {
        // Control: healthy store deletes unrelated adult profile and keeps Default watchlist movie.
        run {
            val db = DialbirdDatabase.buildJvmInMemoryDatabase()
            try {
                val prefs = InMemoryPreferencesStore()
                val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { 10_000L })
                db.userProfileDao().upsert(UserProfileEntity(id = "adult", name = "Other", createdAtEpochMs = 1_000L))
                val key = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON
                val row = VodWatchlistItem(
                    itemKey = "iptv_movie:s:1",
                    sourceId = "s",
                    itemKind = "iptv_movie",
                    itemId = "1",
                    title = "My Film",
                    updatedAtEpochMs = 5_000L,
                )
                UxPreferencesStore.replaceVodWatchlistAll(prefs, listOf(row))

                val local = repo.exportLocalPayload("A", 10_000L)
                val remote = UserSyncPayload(
                    exportedAtEpochMs = 10_000L,
                    deviceId = "B",
                    profiles = listOf(SyncedProfile(id = "adult", name = "", updatedAtEpochMs = 9_990L, deleted = true)),
                )
                val merged = UserSyncRepository.mergeSyncPayloads(local, remote)
                repo.applyMergedPayload(merged, preSyncLocal = local)

                assertEquals(1, local.vodWatchlist.size)
                assertTrue(prefs.getString(key)?.contains("My Film") == true)
                assertNull(db.userProfileDao().getById("adult"))
                assertEquals(listOf("My Film"), UxPreferencesStore.readVodWatchlist(prefs, UserProfileEntity.DEFAULT_ID).map { it.title })
            } finally {
                db.close()
            }
        }

        // Damaged edit log: valid base + malformed *_edits MUST preserve raw values, capture recovery snapshot,
        // display recoverable rows to UI, block destructive replace/apply, and leave Room untouched.
        run {
            val db = DialbirdDatabase.buildJvmInMemoryDatabase()
            try {
                val prefs = InMemoryPreferencesStore()
                val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { 10_000L })
                db.userProfileDao().upsert(UserProfileEntity(id = "adult", name = "Other", createdAtEpochMs = 1_000L))
                val key = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON
                val row = VodWatchlistItem(
                    itemKey = "iptv_movie:s:1",
                    sourceId = "s",
                    itemKind = "iptv_movie",
                    itemId = "1",
                    title = "My Film",
                    updatedAtEpochMs = 5_000L,
                )
                UxPreferencesStore.replaceVodWatchlistAll(prefs, listOf(row))
                val beforeBase = assertNotNull(prefs.getString(key))
                assertTrue(beforeBase.contains("My Film"))
                prefs.edit(commit = true) { putString("${key}_edits", "{") }

                val readResult = UxPreferencesStore.readVodWatchlistResult(prefs)
                val recoverable = assertIs<PersonalizationReadResult.RecoverableBase<VodWatchlistItem>>(readResult)
                assertTrue(recoverable.isDamaged)
                assertEquals(listOf("My Film"), recoverable.baseItems.map { it.title })
                assertEquals(beforeBase, recoverable.rawBase)
                assertEquals("{", recoverable.rawEdits)

                // UI reader still exposes recoverable base rows while direct toggle refuses to mutate raw store.
                assertEquals(listOf("My Film"), UxPreferencesStore.readVodWatchlist(prefs, UserProfileEntity.DEFAULT_ID).map { it.title })
                val (toggled, _) = UxPreferencesStore.toggleVodWatchlistItem(
                    prefs = prefs,
                    profileId = UserProfileEntity.DEFAULT_ID,
                    item = row.copy(itemKey = "iptv_movie:s:2", itemId = "2", title = "Other"),
                    effectiveKey = "iptv_movie:s:2",
                    nowMs = 10_000L,
                )
                assertFalse(toggled)
                assertEquals(beforeBase, prefs.getString(key))
                assertEquals("{", prefs.getString("${key}_edits"))

                // Bounded one-time recovery snapshot captured without mutating original keys.
                assertEquals(beforeBase, prefs.getString("${key}_recovery_base"))
                assertEquals("{", prefs.getString("${key}_recovery_edits"))

                // Bulk replace is blocked with CorruptPersonalizationStoreException.
                assertFailsWith<CorruptPersonalizationStoreException> {
                    UxPreferencesStore.replaceVodWatchlistAll(prefs, emptyList())
                }

                // Export does not emit an empty list inferring outbound deletions; apply fails BEFORE Room commit.
                val local = repo.exportLocalPayload("A", 10_000L)
                assertEquals(listOf("My Film"), local.vodWatchlist.map { it.title })
                val remote = UserSyncPayload(
                    exportedAtEpochMs = 10_000L,
                    deviceId = "B",
                    profiles = listOf(SyncedProfile(id = "adult", name = "", updatedAtEpochMs = 9_990L, deleted = true)),
                )
                val merged = UserSyncRepository.mergeSyncPayloads(local, remote)
                assertFailsWith<CorruptPersonalizationStoreException> {
                    repo.applyMergedPayload(merged, preSyncLocal = local)
                }

                // Raw base, malformed journal, and Room profile all survive untouched.
                assertEquals(beforeBase, prefs.getString(key))
                assertTrue(prefs.contains("${key}_edits"))
                assertEquals("{", prefs.getString("${key}_edits"))
                assertNotNull(db.userProfileDao().getById("adult"), "Preflight must fail before Room deletes adult profile")

                // Cold reopen simulation (fresh PreferencesStore instance holding the persisted raw strings).
                val coldPrefs = InMemoryPreferencesStore()
                coldPrefs.edit(commit = true) {
                    putString(key, beforeBase)
                    putString("${key}_edits", "{")
                }
                val coldRead = UxPreferencesStore.readVodWatchlistResult(coldPrefs)
                assertIs<PersonalizationReadResult.RecoverableBase<VodWatchlistItem>>(coldRead)

                // Explicit repair keeps recoverable base, clears malformed edits, preserves recovery copy, and unblocks sync.
                val repaired = UxPreferencesStore.repairVodWatchlistStore(prefs, keepRecoverableBase = true)
                assertEquals(listOf("My Film"), repaired.map { it.title })
                assertFalse(prefs.contains("${key}_edits"))
                assertEquals(beforeBase, prefs.getString("${key}_recovery_base"))
                assertIs<PersonalizationReadResult.Valid<VodWatchlistItem>>(UxPreferencesStore.readVodWatchlistResult(prefs))

                repo.applyMergedPayload(merged, preSyncLocal = local)
                assertNull(db.userProfileDao().getById("adult"))
                assertEquals(listOf("My Film"), UxPreferencesStore.readVodWatchlist(prefs, UserProfileEntity.DEFAULT_ID).map { it.title })
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun s01_unreadableBaseAndFollowedStoreDamageBlockUploadAndAllowExplicitRepair() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        val secrets = InMemorySecretStore()
        val putCount = AtomicInteger(0)
        val transport = WebDavSyncTransport(
            rawExecutor = { spec ->
                if (spec.method == "PUT") putCount.incrementAndGet()
                HttpRawResponse(404, spec.url, ByteArray(0), "")
            },
        )
        try {
            val syncCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.invalid/sync",
                webDavUsername = "user",
                webDavPassword = "secret",
                syncPassphrase = "passphrase-for-test",
            )
            val repo = UserSyncRepository(db, prefs, secrets, webDavTransport = transport, nowMs = { 20_000L })

            // Absent vs genuinely empty list are NOT damaged.
            assertIs<PersonalizationReadResult.Absent>(UxPreferencesStore.readVodWatchlistResult(prefs))
            assertIs<PersonalizationReadResult.Absent>(UxPreferencesStore.readFollowedProgrammesResult(prefs))
            UxPreferencesStore.replaceVodWatchlistAll(prefs, emptyList())
            val emptyValid = assertIs<PersonalizationReadResult.Valid<VodWatchlistItem>>(
                UxPreferencesStore.readVodWatchlistResult(prefs),
            )
            assertTrue(emptyValid.items.isEmpty())

            // Corrupt watchlist base -> UnreadableBase; syncNow fails BEFORE any WebDAV PUT.
            val wlKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON
            prefs.edit(commit = true) { putString(wlKey, "{not-json-at-all") }
            val unreadable = assertIs<PersonalizationReadResult.UnreadableBase>(UxPreferencesStore.readVodWatchlistResult(prefs))
            assertEquals("{not-json-at-all", unreadable.rawBase)
            assertEquals("{not-json-at-all", prefs.getString("${wlKey}_recovery_base"))
            val failedResult = assertIs<UserSyncResult.Failed>(repo.syncNow(configOverride = syncCfg))
            assertTrue(failedResult.reason.contains("damaged", ignoreCase = true))
            assertEquals(0, putCount.get())
            assertEquals("{not-json-at-all", prefs.getString(wlKey))

            // Explicit reset repairs UnreadableBase to empty while keeping recovery snapshot until explicitly cleared.
            assertTrue(UxPreferencesStore.repairVodWatchlistStore(prefs, keepRecoverableBase = false).isEmpty())
            assertEquals("{not-json-at-all", prefs.getString("${wlKey}_recovery_base"))
            UxPreferencesStore.clearVodWatchlistRecoverySnapshot(prefs)
            assertFalse(prefs.contains("${wlKey}_recovery_base"))

            // Followed programmes store: damaged edit log + deleting owner profile still blocks destructive apply.
            db.userProfileDao().upsert(UserProfileEntity(id = "owner-p", name = "Owner", createdAtEpochMs = 1_000L))
            val fpKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON
            val rule = FollowedProgrammeRule(
                id = "r1",
                profileId = "owner-p",
                titleQuery = "Match of the Day",
                createdAtEpochMs = 2_000L,
                updatedAtEpochMs = 2_000L,
            )
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, listOf(rule))
            val fpBase = assertNotNull(prefs.getString(fpKey))
            prefs.edit(commit = true) { putString("${fpKey}_edits", "{corrupt") }

            val fpRead = assertIs<PersonalizationReadResult.RecoverableBase<FollowedProgrammeRule>>(
                UxPreferencesStore.readFollowedProgrammesResult(prefs),
            )
            assertEquals(listOf("r1"), fpRead.baseItems.map { it.id })
            assertEquals(listOf("r1"), UxPreferencesStore.readFollowedProgrammes(prefs, "owner-p").map { it.id })
            assertFailsWith<CorruptPersonalizationStoreException> {
                repo.applyMergedPayload(
                    UserSyncPayload(
                        exportedAtEpochMs = 20_000L,
                        deviceId = "peer",
                        profiles = listOf(SyncedProfile(id = "owner-p", name = "", updatedAtEpochMs = 19_000L, deleted = true)),
                    ),
                )
            }
            assertNotNull(db.userProfileDao().getById("owner-p"))
            assertEquals(fpBase, prefs.getString(fpKey))
            assertEquals("{corrupt", prefs.getString("${fpKey}_edits"))

            val repairedRules = UxPreferencesStore.repairFollowedProgrammesStore(prefs, keepRecoverableBase = true)
            assertEquals(listOf("r1"), repairedRules.map { it.id })
            assertFalse(prefs.contains("${fpKey}_edits"))
        } finally {
            db.close()
        }
    }

    @Test
    fun s02_followedProgrammesLimits499And500CommitAnd501RejectsBeforeRoomOrUpload() = runBlocking {
        val now = 1_800_000_000_000L
        for (count in listOf(499, 500, 501)) {
            val db = DialbirdDatabase.buildJvmInMemoryDatabase()
            try {
                val prefs = InMemoryPreferencesStore()
                val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now })
                val all = (1..count).map {
                    FollowedProgrammeRule(
                        id = "show$it",
                        profileId = UserProfileEntity.DEFAULT_ID,
                        titleQuery = "Title $it",
                        updatedAtEpochMs = now,
                        createdAtEpochMs = now,
                    )
                }
                UxPreferencesStore.replaceFollowedProgrammesAll(prefs, all.take(250))
                val local = repo.exportLocalPayload("A", now)
                val remote = UserSyncPayload(
                    deviceId = "B",
                    exportedAtEpochMs = now,
                    followedProgrammes = all.drop(250),
                    favorites = listOf(
                        SyncedFavorite(channelId = "fav-1", addedEpochSec = now / 1_000L, updatedAtEpochMs = now),
                    ),
                )
                val merged = UserSyncRepository.mergeSyncPayloads(local, remote)
                assertEquals(count, merged.followedProgrammes.size)

                if (count <= UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES) {
                    repo.applyMergedPayload(merged, preSyncLocal = local)
                    assertEquals(1, db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).size)
                    assertEquals(count, UxPreferencesStore.readFollowedProgrammes(prefs, UserProfileEntity.DEFAULT_ID).size)
                    assertNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
                } else {
                    val exc = assertFailsWith<SyncHouseholdLimitExceededException> {
                        repo.applyMergedPayload(merged, preSyncLocal = local)
                    }
                    assertEquals(501, exc.activeCount)
                    assertEquals(UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES, exc.maxAllowed)
                    // Zero partial commit: incoming favorite NOT written to Room, original 250 rules untouched.
                    assertEquals(0, db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).size)
                    assertEquals(250, UxPreferencesStore.readFollowedProgrammes(prefs, UserProfileEntity.DEFAULT_ID).size)
                    assertNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
                }
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun s02_overlappingIdsInFlightEditAndWatchlistLimitPreflight() = runBlocking {
        val now = 1_800_000_000_000L
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now })

            // 1) 250 local + 260 remote with 10 overlapping IDs = 500 unique -> succeeds cleanly.
            val shared = (1..10).map {
                FollowedProgrammeRule(id = "shared$it", titleQuery = "Shared $it", createdAtEpochMs = now, updatedAtEpochMs = now)
            }
            val localOnly = (11..250).map {
                FollowedProgrammeRule(id = "l$it", titleQuery = "Local $it", createdAtEpochMs = now, updatedAtEpochMs = now)
            }
            val remoteOnly = (251..500).map {
                FollowedProgrammeRule(id = "r$it", titleQuery = "Remote $it", createdAtEpochMs = now, updatedAtEpochMs = now)
            }
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, shared + localOnly)
            val snap = repo.exportLocalPayload("A", now)
            val merged500 = UserSyncRepository.mergeSyncPayloads(
                snap,
                UserSyncPayload(
                    deviceId = "B",
                    exportedAtEpochMs = now,
                    followedProgrammes = shared + remoteOnly,
                    favorites = listOf(SyncedFavorite(channelId = "fav-overlap", addedEpochSec = now / 1_000L, updatedAtEpochMs = now)),
                ),
            )
            assertEquals(500, merged500.followedProgrammes.size)

            // 2) An in-flight local edit pushing 500 -> 501 MUST abort before Room commits the favorite.
            UxPreferencesStore.toggleFollowedProgramme(
                prefs = prefs,
                profileId = UserProfileEntity.DEFAULT_ID,
                titleQuery = "In-Flight 501",
                channelId = null,
                createRule = {
                    FollowedProgrammeRule(id = "inflight501", titleQuery = "In-Flight 501", createdAtEpochMs = now + 10L, updatedAtEpochMs = now + 10L)
                },
                nowMs = now + 10L,
                commit = true,
            )
            assertFailsWith<SyncHouseholdLimitExceededException> {
                repo.applyMergedPayload(merged500, preSyncLocal = snap, snapshotTimestampMs = now)
            }
            assertEquals(0, db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).size)

            // Removing the in-flight rule restores 500 and lets apply succeed.
            UxPreferencesStore.removeFollowedProgramme(prefs, UserProfileEntity.DEFAULT_ID, "inflight501", nowMs = now + 20L, commit = true)
            repo.applyMergedPayload(merged500, preSyncLocal = snap, snapshotTimestampMs = now)
            assertEquals(1, db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).size)
            assertEquals(500, UxPreferencesStore.readFollowedProgrammes(prefs, UserProfileEntity.DEFAULT_ID).size)

            // 3) Analogous VOD watchlist household limit: 5,000 succeeds, 5,001 rejects before Room commit.
            val prefsWl = InMemoryPreferencesStore()
            val dbWl = DialbirdDatabase.buildJvmInMemoryDatabase()
            try {
                val repoWl = UserSyncRepository(dbWl, prefsWl, InMemorySecretStore(), nowMs = { now })
                val items5001 = (1..5_001).map {
                    VodWatchlistItem(
                        itemKey = "iptv_movie:s:$it",
                        sourceId = "s",
                        itemKind = "iptv_movie",
                        itemId = "$it",
                        title = "Film $it",
                        addedAtEpochMs = now,
                        updatedAtEpochMs = now,
                    )
                }
                UxPreferencesStore.replaceVodWatchlistAll(prefsWl, items5001.take(2_500))
                val localWl = repoWl.exportLocalPayload("A", now)
                val merged5001 = UserSyncRepository.mergeSyncPayloads(
                    localWl,
                    UserSyncPayload(
                        deviceId = "B",
                        exportedAtEpochMs = now,
                        vodWatchlist = items5001.drop(2_500),
                        favorites = listOf(SyncedFavorite(channelId = "fav-wl-5001", addedEpochSec = now / 1_000L, updatedAtEpochMs = now)),
                    ),
                )
                assertFailsWith<SyncHouseholdLimitExceededException> {
                    repoWl.applyMergedPayload(merged5001, preSyncLocal = localWl)
                }
                assertEquals(0, dbWl.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).size)
                assertEquals(2_500, UxPreferencesStore.readVodWatchlist(prefsWl, UserProfileEntity.DEFAULT_ID).size)
            } finally {
                dbWl.close()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun s02_syncNowBlocksRemoteWebDavUploadOn501Overflow() = runBlocking {
        val now = 1_800_000_000_000L
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        val secrets = InMemorySecretStore()
        val syncPassphrase = "sync-passphrase-test"
        val remoteRules = (251..501).map {
            FollowedProgrammeRule(id = "r$it", titleQuery = "Remote $it", createdAtEpochMs = now, updatedAtEpochMs = now)
        }
        val remotePayload = UserSyncPayload(
            deviceId = "remote",
            exportedAtEpochMs = now,
            followedProgrammes = remoteRules,
            favorites = listOf(SyncedFavorite(channelId = "fav-remote", addedEpochSec = now / 1_000L, updatedAtEpochMs = now)),
        )
        val encryptedRemote = ConfigBackupCodec.encryptCompressedBackupJson(
            UserSyncRepository.syncPayloadJson.encodeToString(remotePayload),
            syncPassphrase,
        )
        val putCalls = AtomicInteger(0)
        val transport = WebDavSyncTransport(
            rawExecutor = { spec ->
                when (spec.method) {
                    "GET" -> HttpRawResponse(200, spec.url, encryptedRemote.encodeToByteArray(), encryptedRemote)
                    "PUT" -> {
                        putCalls.incrementAndGet()
                        HttpRawResponse(200, spec.url, ByteArray(0), "")
                    }
                    else -> HttpRawResponse(200, spec.url, ByteArray(0), "")
                }
            },
        )
        try {
            val localRules = (1..250).map {
                FollowedProgrammeRule(id = "l$it", titleQuery = "Local $it", createdAtEpochMs = now, updatedAtEpochMs = now)
            }
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, localRules)
            val repo = UserSyncRepository(db, prefs, secrets, webDavTransport = transport, nowMs = { now })
            val cfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.invalid/sync",
                webDavUsername = "user",
                webDavPassword = "secret",
                syncPassphrase = syncPassphrase,
            )
            val result = assertIs<UserSyncResult.Failed>(repo.syncNow(configOverride = cfg, deviceId = "local"))
            assertTrue(result.reason.contains("501"), result.reason)
            assertEquals(0, putCalls.get(), "Overflow must fail BEFORE uploading to WebDAV")
            assertEquals(0, db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).size)
            assertEquals(250, UxPreferencesStore.readFollowedProgrammes(prefs, UserProfileEntity.DEFAULT_ID).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun s02_interruptedApplyCheckpointRecoversPreferencesIdempotentlyOnRestart() = runBlocking {
        val now = 1_800_000_000_000L
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val backingPrefs = InMemoryPreferencesStore()
        val faultyPrefs = FaultInjectingPreferencesStore(backingPrefs)
        try {
            val repoBeforeCrash = UserSyncRepository(db, faultyPrefs, InMemorySecretStore(), nowMs = { now })
            val incoming = UserSyncPayload(
                exportedAtEpochMs = now,
                deviceId = "peer",
                favorites = listOf(SyncedFavorite(channelId = "ch-ckpt", addedEpochSec = now / 1_000L, updatedAtEpochMs = now)),
                vodWatchlist = listOf(
                    VodWatchlistItem(
                        itemKey = "iptv_movie:s:ckpt",
                        sourceId = "s",
                        itemKind = "iptv_movie",
                        itemId = "ckpt",
                        title = "Checkpoint Film",
                        addedAtEpochMs = now,
                        updatedAtEpochMs = now,
                    ),
                ),
                followedProgrammes = listOf(
                    FollowedProgrammeRule(id = "fp-ckpt", titleQuery = "Checkpoint Show", createdAtEpochMs = now, updatedAtEpochMs = now),
                ),
                uxSettings = SyncedUxSettings(simpleTvMode = true, rewindOnResumeSec = 15, updatedAtEpochMs = now),
            )

            // Inject termination immediately after Room commits, before PreferencesStore writes.
            faultyPrefs.failNextCommit.set(true)
            assertFailsWith<IllegalStateException> {
                repoBeforeCrash.applyMergedPayload(incoming)
            }

            // Room committed favorite + ROOM_COMMITTED checkpoint, while preferences have not yet been written.
            assertEquals(listOf("ch-ckpt"), db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).map { it.channelId })
            val checkpoint = assertNotNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
            assertEquals(SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED, checkpoint.phase)
            assertTrue(UxPreferencesStore.readVodWatchlist(backingPrefs, UserProfileEntity.DEFAULT_ID).isEmpty())
            assertTrue(UxPreferencesStore.readFollowedProgrammes(backingPrefs, UserProfileEntity.DEFAULT_ID).isEmpty())

            // Simulate process restart with a fresh UserSyncRepository bound to the same DB & preferences.
            val repoAfterRestart = UserSyncRepository(db, backingPrefs, InMemorySecretStore(), nowMs = { now + 5_000L })
            assertTrue(repoAfterRestart.recoverPendingApplyCheckpointIfNeeded())
            assertNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
            assertEquals(listOf("Checkpoint Film"), UxPreferencesStore.readVodWatchlist(backingPrefs, UserProfileEntity.DEFAULT_ID).map { it.title })
            assertEquals(listOf("fp-ckpt"), UxPreferencesStore.readFollowedProgrammes(backingPrefs, UserProfileEntity.DEFAULT_ID).map { it.id })
            assertTrue(UxPreferencesStore.readUxSettings(backingPrefs).simpleTvMode)
            assertEquals(15, UxPreferencesStore.readUxSettings(backingPrefs).rewindOnResumeSec)

            // Second recovery call is an idempotent no-op.
            assertFalse(repoAfterRestart.recoverPendingApplyCheckpointIfNeeded())
        } finally {
            db.close()
        }
    }
}
