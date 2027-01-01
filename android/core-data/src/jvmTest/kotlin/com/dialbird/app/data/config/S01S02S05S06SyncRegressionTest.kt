package com.dialbird.app.data.config

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SyncApplyCheckpointEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.HttpRawResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okio.ByteString.Companion.encodeUtf8
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Round-2 permanent regression suite closing S01, S02, S05, and S06:
 * - S01: Near-limit (500-item followed & 500/5,000-item watchlist) recovery snapshot round-trip
 *        without truncation, plus explicit UNREADABLE_BASE reporting with 0 recoverable items.
 * - S02: Concurrent local personalization edits between final validation and checkpoint/apply
 *        (converted from RecheckSyncCheckpoint), including crash-before-prefs recovery, skewed
 *        post-crash edits, and household-limit overflow protection via personalizationRevision.
 * - S05: Offline deletions surviving against a fresh empty remote and blocking resurrection when
 *        a stale peer returns, while preserving legacy compaction on timestamped empty remotes.
 * - S06: Orphaned children for unknown non-default profile owners quarantined from merged wire
 *        payloads (converted from RecheckSyncCheckpoint) while preserving default-profile and
 *        parental-blocked profile invariants.
 */
class S01S02S05S06SyncRegressionTest {

    private class FaultInjectingPreferencesStore(
        private val delegate: InMemoryPreferencesStore = InMemoryPreferencesStore(),
        val failNextCommit: AtomicBoolean = AtomicBoolean(false),
    ) : PreferencesStore by delegate {
        override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
            if (commit && failNextCommit.compareAndSet(true, false)) {
                throw IllegalStateException("Simulated termination before PreferencesStore commit")
            }
            return delegate.edit(commit, block)
        }
    }

    @Test
    fun s01_nearLimit500FollowedAndWatchlistRecoverySnapshotsRoundTripWithoutTruncation() {
        val now = 1_800_000_000_000L

        // 1) Near-limit 500 followed programmes round-trip through recovery snapshot with zero truncation.
        val fpPrefs = InMemoryPreferencesStore()
        val rules500 = (1..UxPreferencesStore.MAX_FOLLOWED_PROGRAMMES).map { i ->
            FollowedProgrammeRule(
                id = "follow-rule-$i",
                profileId = UserProfileEntity.DEFAULT_ID,
                titleQuery = "Championship Matchup Episode $i Live Coverage",
                channelId = "ch-sports-$i",
                channelName = "Regional Sports Network HD $i",
                notifyBeforeMinutes = 15,
                notifyEnabled = true,
                autoRecord = i % 2 == 0,
                createdAtEpochMs = now + i,
                updatedAtEpochMs = now + i,
            )
        }
        UxPreferencesStore.replaceFollowedProgrammesAll(fpPrefs, rules500)
        val fpKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON
        val rawFpBase = assertNotNull(fpPrefs.getString(fpKey))
        fpPrefs.edit(commit = true) { putString("${fpKey}_edits", "{truncated-journal") }

        val fpResult = assertIs<PersonalizationReadResult.RecoverableBase<FollowedProgrammeRule>>(
            UxPreferencesStore.readFollowedProgrammesResult(fpPrefs),
        )
        assertEquals(PersonalizationStoreHealthState.RECOVERABLE_BASE, fpResult.healthState)
        assertTrue(fpResult.isDamaged)
        assertTrue(fpResult.canKeepRecoverableBase)
        assertEquals(500, fpResult.recoverableItemCount)
        assertEquals(500, fpResult.baseItems.size)
        // Recovery snapshot must retain the full base without truncation.
        assertEquals(rawFpBase, fpPrefs.getString("${fpKey}_recovery_base"))
        assertEquals("{truncated-journal", fpPrefs.getString("${fpKey}_recovery_edits"))

        val repairedRules = UxPreferencesStore.repairFollowedProgrammesStore(fpPrefs, keepRecoverableBase = true)
        assertEquals(500, repairedRules.size)
        assertEquals(rules500.map { it.id }.toSet(), repairedRules.map { it.id }.toSet())
        val validFp = assertIs<PersonalizationReadResult.Valid<FollowedProgrammeRule>>(
            UxPreferencesStore.readFollowedProgrammesResult(fpPrefs),
        )
        assertEquals(PersonalizationStoreHealthState.VALID, validFp.healthState)
        assertEquals(500, validFp.items.size)

        // 2) Near-limit 500 rich VOD watchlist items (and full 5,000-item household cap) round-trip cleanly.
        for (watchlistCount in listOf(500, UxPreferencesStore.MAX_VOD_WATCHLIST_ITEMS)) {
            val wlPrefs = InMemoryPreferencesStore()
            val items = (1..watchlistCount).map { i ->
                VodWatchlistItem(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "iptv_movie:src-1:movie-$i",
                    itemKind = "iptv_movie",
                    itemId = "movie-$i",
                    sourceId = "src-1",
                    title = "Feature Film Collection Title Number $i",
                    posterUrl = "https://cdn.example.invalid/posters/collection/item-$i.jpg",
                    year = "2026",
                    categoryName = "Action & Adventure",
                    addedAtEpochMs = now + i,
                    updatedAtEpochMs = now + i,
                )
            }
            UxPreferencesStore.replaceVodWatchlistAll(wlPrefs, items)
            val wlKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON
            val rawWlBase = assertNotNull(wlPrefs.getString(wlKey))
            wlPrefs.edit(commit = true) { putString("${wlKey}_edits", "{corrupt-edit") }

            val wlResult = assertIs<PersonalizationReadResult.RecoverableBase<VodWatchlistItem>>(
                UxPreferencesStore.readVodWatchlistResult(wlPrefs),
            )
            assertEquals(PersonalizationStoreHealthState.RECOVERABLE_BASE, wlResult.healthState)
            assertTrue(wlResult.canKeepRecoverableBase)
            assertEquals(watchlistCount, wlResult.recoverableItemCount)
            assertEquals(
                rawWlBase,
                wlPrefs.getString("${wlKey}_recovery_base"),
                "Recovery snapshot must not truncate $watchlistCount watchlist items",
            )

            val repairedWatchlist = UxPreferencesStore.repairVodWatchlistStore(wlPrefs, keepRecoverableBase = true)
            assertEquals(watchlistCount, repairedWatchlist.size)
            assertEquals(items.map { it.itemKey }.toSet(), repairedWatchlist.map { it.itemKey }.toSet())
            assertIs<PersonalizationReadResult.Valid<VodWatchlistItem>>(
                UxPreferencesStore.readVodWatchlistResult(wlPrefs),
            )
        }
    }

    @Test
    fun s01_unreadableBaseReportsUnreadableStateWithZeroRecoverableItemsSoUiDisablesKeep() {
        val prefs = InMemoryPreferencesStore()
        val wlKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON
        val fpKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON

        // Corrupt base JSON with no edits -> UNREADABLE_BASE, 0 recoverable, keep disabled.
        prefs.edit(commit = true) { putString(wlKey, "{not-valid-json") }
        val wlUnreadable = assertIs<PersonalizationReadResult.UnreadableBase>(
            UxPreferencesStore.readVodWatchlistResult(prefs),
        )
        assertEquals(PersonalizationStoreHealthState.UNREADABLE_BASE, wlUnreadable.healthState)
        assertTrue(wlUnreadable.isDamaged)
        assertEquals(0, wlUnreadable.recoverableItemCount)
        assertFalse(wlUnreadable.canKeepRecoverableBase)
        assertTrue(wlUnreadable.readableItems.isEmpty())

        // Absent base with corrupt edits -> UNREADABLE_BASE, 0 recoverable, keep disabled.
        prefs.edit(commit = true) { putString("${fpKey}_edits", "{broken") }
        val fpUnreadable = assertIs<PersonalizationReadResult.UnreadableBase>(
            UxPreferencesStore.readFollowedProgrammesResult(prefs),
        )
        assertEquals(PersonalizationStoreHealthState.UNREADABLE_BASE, fpUnreadable.healthState)
        assertTrue(fpUnreadable.isDamaged)
        assertEquals(0, fpUnreadable.recoverableItemCount)
        assertFalse(fpUnreadable.canKeepRecoverableBase)
        assertTrue(fpUnreadable.readableItems.isEmpty())

        // Valid empty base "[]" with corrupt edits -> 0 recoverable items, keep disabled.
        val emptyBasePrefs = InMemoryPreferencesStore()
        UxPreferencesStore.replaceVodWatchlistAll(emptyBasePrefs, emptyList())
        emptyBasePrefs.edit(commit = true) { putString("${wlKey}_edits", "{broken") }
        val emptyRecoverable = assertIs<PersonalizationReadResult.RecoverableBase<VodWatchlistItem>>(
            UxPreferencesStore.readVodWatchlistResult(emptyBasePrefs),
        )
        assertEquals(PersonalizationStoreHealthState.RECOVERABLE_BASE, emptyRecoverable.healthState)
        assertEquals(0, emptyRecoverable.recoverableItemCount)
        assertFalse(emptyRecoverable.canKeepRecoverableBase)
    }

    @Test
    fun s02_concurrentLocalFollowBetweenFinalValidationAndCheckpointIsPreserved() = runBlocking {
        // Direct asserting conversion of diagnostic probe RecheckSyncCheckpoint.editAfterFinalValidationBeforeCheckpoint.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val now = 1_800_000_000_000L
            assertEquals(0L, prefs.personalizationRevision())
            var fired = false
            var during = listOf<String>()
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = {
                if (!fired) {
                    fired = true
                    UxPreferencesStore.toggleFollowedProgramme(
                        prefs = prefs,
                        profileId = UserProfileEntity.DEFAULT_ID,
                        titleQuery = "Late",
                        channelId = null,
                        createRule = {
                            FollowedProgrammeRule(
                                id = "late",
                                titleQuery = "Late",
                                createdAtEpochMs = now + 100L,
                                updatedAtEpochMs = now + 100L,
                            )
                        },
                        nowMs = now + 100L,
                        commit = true,
                    )
                    during = UxPreferencesStore.readFollowedProgrammes(prefs).map { it.id }
                }
                now + 200L
            })
            val before = UserSyncPayload(exportedAtEpochMs = now)
            val merged = before.copy(
                followedProgrammes = listOf(
                    FollowedProgrammeRule(
                        id = "remote",
                        titleQuery = "Remote",
                        createdAtEpochMs = now - 100L,
                        updatedAtEpochMs = now - 100L,
                    ),
                ),
            )
            repo.applyMergedPayload(merged, preSyncLocal = before, snapshotTimestampMs = now)
            val end = UxPreferencesStore.readFollowedProgrammes(prefs).map { it.id }
            assertEquals(listOf("late"), during)
            assertEquals(setOf("late", "remote"), end.toSet())
            assertTrue(prefs.personalizationRevision() >= 2L)
            assertNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
        } finally {
            db.close()
        }
    }

    @Test
    fun s02_pauseAfterValidationCommitFollowCrashAndReopenPreservesAllAcceptedEdits() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val backingPrefs = InMemoryPreferencesStore()
        val faultyPrefs = FaultInjectingPreferencesStore(backingPrefs)
        try {
            val now = 1_800_000_000_000L
            var fired = false
            val repoBeforeCrash = UserSyncRepository(db, faultyPrefs, InMemorySecretStore(), nowMs = {
                if (!fired) {
                    fired = true
                    // Commit a follow AFTER validation inside the Room transaction, before checkpoint & prefs replace.
                    UxPreferencesStore.toggleFollowedProgramme(
                        prefs = backingPrefs,
                        profileId = UserProfileEntity.DEFAULT_ID,
                        titleQuery = "Late Before Crash",
                        channelId = null,
                        createRule = {
                            FollowedProgrammeRule(
                                id = "late-before-crash",
                                titleQuery = "Late Before Crash",
                                createdAtEpochMs = now + 50L,
                                updatedAtEpochMs = now + 50L,
                            )
                        },
                        nowMs = now + 50L,
                        commit = true,
                    )
                    // Now terminate before PreferencesStore replacement commits.
                    faultyPrefs.failNextCommit.set(true)
                }
                now + 200L
            })
            val before = UserSyncPayload(exportedAtEpochMs = now)
            val merged = before.copy(
                followedProgrammes = listOf(
                    FollowedProgrammeRule(
                        id = "remote",
                        titleQuery = "Remote",
                        createdAtEpochMs = now - 100L,
                        updatedAtEpochMs = now - 100L,
                    ),
                ),
            )
            assertFailsWith<IllegalStateException> {
                repoBeforeCrash.applyMergedPayload(merged, preSyncLocal = before, snapshotTimestampMs = now)
            }

            // Room checkpoint survives as a small v2 manifest with expectedPrefsRevision bound before the concurrent follow.
            val checkpoint = assertNotNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
            assertEquals(SyncApplyCheckpointEntity.PHASE_ROOM_COMMITTED, checkpoint.phase)
            val manifestJson = UserSyncRepository.syncPayloadJson.parseToJsonElement(checkpoint.payloadJson) as kotlinx.serialization.json.JsonObject
            assertEquals("0", manifestJson["expectedPrefsRevision"]?.toString())
            assertEquals("2", manifestJson["version"]?.toString())
            assertEquals(listOf("late-before-crash"), UxPreferencesStore.readFollowedProgrammes(backingPrefs).map { it.id })

            // Simulate another local edit arriving before restart recovery (even with a skewed earlier timestamp).
            UxPreferencesStore.toggleFollowedProgramme(
                prefs = backingPrefs,
                profileId = UserProfileEntity.DEFAULT_ID,
                titleQuery = "Before Reopen",
                channelId = null,
                createRule = {
                    FollowedProgrammeRule(
                        id = "before-reopen",
                        titleQuery = "Before Reopen",
                        createdAtEpochMs = now - 500L,
                        updatedAtEpochMs = now - 500L,
                    )
                },
                nowMs = now - 500L,
                commit = true,
            )

            // Reopen with a fresh repository and recover the checkpoint.
            val repoAfterRestart = UserSyncRepository(db, backingPrefs, InMemorySecretStore(), nowMs = { now + 5_000L })
            assertTrue(repoAfterRestart.recoverPendingApplyCheckpointIfNeeded())
            assertNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
            assertEquals(
                setOf("late-before-crash", "before-reopen", "remote"),
                UxPreferencesStore.readFollowedProgrammes(backingPrefs).map { it.id }.toSet(),
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun s02_concurrentFollowOverflowAndConcurrentWatchlistDeleteAreHandledSafely() = runBlocking {
        // 1) Concurrent local follow pushing 500 -> 501 after validation fails closed without overwriting local follow.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val now = 1_800_000_000_000L
            val all500 = (1..500).map { i ->
                FollowedProgrammeRule(id = "r$i", titleQuery = "Rule $i", createdAtEpochMs = now - i, updatedAtEpochMs = now - i)
            }
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, all500.take(250))
            val preSync = UserSyncPayload(exportedAtEpochMs = now, followedProgrammes = all500.take(250))
            val merged500 = UserSyncPayload(exportedAtEpochMs = now, followedProgrammes = all500)
            var injected = false
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = {
                if (!injected) {
                    injected = true
                    UxPreferencesStore.toggleFollowedProgramme(
                        prefs = prefs,
                        profileId = UserProfileEntity.DEFAULT_ID,
                        titleQuery = "Late 501",
                        channelId = null,
                        createRule = {
                            FollowedProgrammeRule(
                                id = "late501",
                                titleQuery = "Late 501",
                                createdAtEpochMs = now + 50L,
                                updatedAtEpochMs = now + 50L,
                            )
                        },
                        nowMs = now + 50L,
                        commit = true,
                    )
                }
                now + 100L
            })
            val exc = assertFailsWith<SyncHouseholdLimitExceededException> {
                repo.applyMergedPayload(merged500, preSyncLocal = preSync, snapshotTimestampMs = now)
            }
            assertEquals(501, exc.activeCount)
            // The committed concurrent local follow must still be present in preferences!
            assertTrue(UxPreferencesStore.readFollowedProgrammes(prefs).any { it.id == "late501" })
            assertNotNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))

            // Once the user frees a slot, checkpoint recovery completes cleanly and keeps late501.
            UxPreferencesStore.removeFollowedProgramme(prefs, UserProfileEntity.DEFAULT_ID, "r1", nowMs = now + 150L, commit = true)
            assertTrue(repo.recoverPendingApplyCheckpointIfNeeded())
            val finalIds = UxPreferencesStore.readFollowedProgrammes(prefs).map { it.id }.toSet()
            assertEquals(500, finalIds.size)
            assertTrue("late501" in finalIds)
            assertFalse("r1" in finalIds)
            assertNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
        } finally {
            db.close()
        }

        // 2) Concurrent watchlist add & delete between validation and prefs commit are both preserved.
        val dbWl = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefsWl = InMemoryPreferencesStore()
            val now = 1_800_000_000_000L
            val existing = VodWatchlistItem(
                itemKey = "iptv_movie:s:existing",
                itemKind = "iptv_movie",
                itemId = "existing",
                sourceId = "s",
                title = "Existing",
                addedAtEpochMs = now - 500L,
                updatedAtEpochMs = now - 500L,
            )
            val remote = existing.copy(
                itemKey = "iptv_movie:s:remote",
                itemId = "remote",
                title = "Remote",
                addedAtEpochMs = now - 100L,
                updatedAtEpochMs = now - 100L,
            )
            val lateAdd = existing.copy(
                itemKey = "iptv_movie:s:late",
                itemId = "late",
                title = "Late",
                addedAtEpochMs = now + 100L,
                updatedAtEpochMs = now + 100L,
            )
            UxPreferencesStore.replaceVodWatchlistAll(prefsWl, listOf(existing))
            val preSync = UserSyncPayload(exportedAtEpochMs = now, vodWatchlist = listOf(existing))
            val merged = UserSyncPayload(exportedAtEpochMs = now, vodWatchlist = listOf(existing, remote))
            var injected = false
            val repoWl = UserSyncRepository(dbWl, prefsWl, InMemorySecretStore(), nowMs = {
                if (!injected) {
                    injected = true
                    // Delete existing and add late concurrently after final validation.
                    UxPreferencesStore.toggleVodWatchlistItem(
                        prefs = prefsWl,
                        profileId = UserProfileEntity.DEFAULT_ID,
                        item = existing,
                        effectiveKey = existing.itemKey,
                        nowMs = now + 90L,
                        commit = true,
                    )
                    UxPreferencesStore.toggleVodWatchlistItem(
                        prefs = prefsWl,
                        profileId = UserProfileEntity.DEFAULT_ID,
                        item = lateAdd,
                        effectiveKey = lateAdd.itemKey,
                        nowMs = now + 100L,
                        commit = true,
                    )
                }
                now + 200L
            })
            repoWl.applyMergedPayload(merged, preSyncLocal = preSync, snapshotTimestampMs = now)
            val activeKeys = UxPreferencesStore.readVodWatchlist(prefsWl, UserProfileEntity.DEFAULT_ID).map { it.itemKey }.toSet()
            assertEquals(setOf(remote.itemKey, lateAdd.itemKey), activeKeys)
        } finally {
            dbWl.close()
        }
    }

    @Test
    fun s05_offlineDeleteAgainstFreshEmptyRemoteBlocksReturningStalePeerWhileLegacyEmptyCompactStillWorks() = runBlocking {
        val now = 1_800_000_000_000L
        val day = 86_400_000L
        val deletedAt = now - 95L * day
        val olderActiveAt = deletedAt - 500L

        // 1) Direct merge against an uninitialized fresh empty remote (exportedAtEpochMs == 0)
        //    and explicit preserveUnpublishedLocalDeletions=true both retain the offline deletion.
        val offlineDelete = UserSyncPayload(
            exportedAtEpochMs = now,
            deviceId = "dev-a",
            favorites = listOf(SyncedFavorite(channelId = "ch-offline", updatedAtEpochMs = deletedAt, deleted = true)),
        )
        val mergedAgainstFreshZero = UserSyncRepository.mergeSyncPayloads(offlineDelete, UserSyncPayload())
        val keptFromFresh = assertNotNull(mergedAgainstFreshZero.favorites.singleOrNull())
        assertTrue(keptFromFresh.deleted)
        assertEquals(deletedAt, keptFromFresh.updatedAtEpochMs)
        assertEquals(now, keptFromFresh.deletionPublishedAtEpochMs)

        val timestampedEmptyRemote = UserSyncPayload(exportedAtEpochMs = now, deviceId = "fresh-remote")
        val mergedPreserved = UserSyncRepository.mergeSyncPayloads(
            local = offlineDelete,
            remote = timestampedEmptyRemote,
            preserveUnpublishedLocalDeletions = true,
        )
        val keptFromPreserved = assertNotNull(mergedPreserved.favorites.singleOrNull())
        assertTrue(keptFromPreserved.deleted)
        assertEquals(now, keptFromPreserved.deletionPublishedAtEpochMs)

        // Legacy 2-argument merge against timestamped empty remote preserves V340CodexAuditCoreDataTest:630 compaction.
        val legacyCompacted = UserSyncRepository.mergeSyncPayloads(offlineDelete, timestampedEmptyRemote)
        assertTrue(legacyCompacted.favorites.isEmpty())

        // 2) Full end-to-end flow: Device A deletes offline 95 days ago, syncs to a fresh timestamped empty
        //    WebDAV remote, then Device B returns from 100 days offline with the old active favorite -> stays deleted!
        val dbA = DialbirdDatabase.buildJvmInMemoryDatabase()
        val dbB = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefsA = InMemoryPreferencesStore()
        val prefsB = InMemoryPreferencesStore()
        val syncPassphrase = "s05-sync-passphrase"
        var remoteBlob: String = ConfigBackupCodec.encryptCompressedBackupJson(
            UserSyncRepository.syncPayloadJson.encodeToString(UserSyncPayload(exportedAtEpochMs = now, deviceId = "fresh-empty")),
            syncPassphrase,
        )
        var remoteEtag = "\"v1\""
        var remoteRev = 1
        val transport = WebDavSyncTransport(
            rawExecutor = { spec ->
                when (spec.method) {
                    "GET" -> HttpRawResponse(
                        200,
                        spec.url,
                        remoteBlob.encodeToByteArray(),
                        remoteBlob,
                        headers = mapOf("ETag" to listOf(remoteEtag)),
                    )
                    "PUT" -> {
                        remoteBlob = spec.rawBody!!.decodeToString()
                        remoteRev++
                        remoteEtag = "\"v$remoteRev\""
                        HttpRawResponse(200, spec.url, ByteArray(0), "", headers = mapOf("ETag" to listOf(remoteEtag)))
                    }
                    else -> HttpRawResponse(200, spec.url, ByteArray(0), "")
                }
            },
        )
        val cfg = UserSyncConfig(
            enabled = true,
            backend = UserSyncBackend.WEBDAV,
            webDavBaseUrl = "https://dav.example.invalid/sync",
            webDavUsername = "user",
            webDavPassword = "secret",
            syncPassphrase = syncPassphrase,
        )
        try {
            var timeA = deletedAt
            val repoA = UserSyncRepository(dbA, prefsA, InMemorySecretStore(), webDavTransport = transport, nowMs = { timeA })
            repoA.setSyncConfiguredHint(true)
            repoA.recordFavoriteChange(UserProfileEntity.DEFAULT_ID, "ch-old", deleted = true, timestampMs = deletedAt)

            // 95 days later, Device A syncs against the fresh empty remote.
            timeA = now
            val resA = assertIs<UserSyncResult.Success>(repoA.syncNow(configOverride = cfg, deviceId = "dev-a"))
            val publishedFav = assertNotNull(resA.mergedPayload.favorites.singleOrNull { it.channelId == "ch-old" })
            assertTrue(publishedFav.deleted)
            assertEquals(deletedAt, publishedFav.updatedAtEpochMs)
            assertEquals(now, publishedFav.deletionPublishedAtEpochMs)

            // Device B returns from offline with the older active favorite and syncs.
            val repoB = UserSyncRepository(dbB, prefsB, InMemorySecretStore(), webDavTransport = transport, nowMs = { now + day })
            repoB.setSyncConfiguredHint(true)
            dbB.favoriteDao().upsert(
                FavoriteChannelEntity(
                    channelId = "ch-old",
                    addedEpochSec = olderActiveAt / 1_000L,
                    profileId = UserProfileEntity.DEFAULT_ID,
                ),
            )
            repoB.recordFavoriteChange(UserProfileEntity.DEFAULT_ID, "ch-old", deleted = false, timestampMs = olderActiveAt)

            val resB = assertIs<UserSyncResult.Success>(repoB.syncNow(configOverride = cfg, deviceId = "dev-b"))
            assertTrue(resB.mergedPayload.favorites.single { it.channelId == "ch-old" }.deleted)
            assertTrue(dbB.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).isEmpty(), "Stale peer must not resurrect offline deletion")

            // 91 days after confirmed publication, the tombstone compacts cleanly.
            val expired = UserSyncRepository.mergeSyncPayloads(
                UserSyncPayload(exportedAtEpochMs = now + 91L * day),
                resB.mergedPayload,
            )
            assertTrue(expired.favorites.isEmpty())
        } finally {
            dbA.close()
            dbB.close()
        }
    }

    @Test
    fun s06_orphanChildrenForUnknownProfileQuarantinedFromMergedWirePayloadWhilePreservingDefaultAndBlockedProfiles() = runBlocking {
        // Direct asserting conversion of diagnostic probe RecheckSyncCheckpoint.orphanInLegacyWireDocument,
        // expanded across all four profile-scoped child collections plus default & parental-blocked invariants.
        val now = 1_800_000_000_000L
        val stale = UserSyncPayload(
            exportedAtEpochMs = now - 100L,
            favorites = listOf(
                SyncedFavorite(profileId = "gone", channelId = "x", addedEpochSec = now / 1000L, updatedAtEpochMs = now - 500L),
                SyncedFavorite(profileId = UserProfileEntity.DEFAULT_ID, channelId = "keep-default", addedEpochSec = now / 1000L, updatedAtEpochMs = now - 500L),
            ),
            watchProgress = listOf(
                SyncedWatchProgress(profileId = "gone", itemKey = "vod:g", itemType = "vod", itemId = "g", title = "Gone", positionMs = 100L, durationMs = 1_000L, updatedAtEpochMs = now - 500L),
            ),
            vodWatchlist = listOf(
                VodWatchlistItem(profileId = "gone", itemKey = "iptv_movie:s:g", itemKind = "iptv_movie", itemId = "g", sourceId = "s", title = "Gone Film", updatedAtEpochMs = now - 500L),
            ),
            followedProgrammes = listOf(
                FollowedProgrammeRule(id = "fp-gone", profileId = "gone", titleQuery = "Gone Show", updatedAtEpochMs = now - 500L),
            ),
        )
        val next = UserSyncRepository.mergeSyncPayloads(UserSyncPayload(exportedAtEpochMs = now), stale)
        assertTrue(next.profiles.isEmpty())
        assertEquals(listOf(UserProfileEntity.DEFAULT_ID), next.favorites.map { it.profileId })
        assertEquals(listOf("keep-default"), next.favorites.map { it.channelId })
        assertTrue(next.watchProgress.isEmpty())
        assertTrue(next.vodWatchlist.isEmpty())
        assertTrue(next.followedProgrammes.isEmpty())

        // Exact probe case with zero default rows -> zero child owners circulate in merged wire payload.
        val exactProbeStale = UserSyncPayload(
            exportedAtEpochMs = now - 100L,
            favorites = listOf(SyncedFavorite(profileId = "gone", channelId = "x", addedEpochSec = now / 1000L, updatedAtEpochMs = now - 500L)),
        )
        val exactProbeMerged = UserSyncRepository.mergeSyncPayloads(UserSyncPayload(exportedAtEpochMs = now), exactProbeStale)
        assertTrue(exactProbeMerged.favorites.isEmpty())
        assertTrue(exactProbeMerged.profiles.isEmpty())

        // Active profiles in merged payload retain their children while unknown "gone" is stripped.
        val withSurviving = UserSyncRepository.mergeSyncPayloads(
            UserSyncPayload(
                exportedAtEpochMs = now,
                profiles = listOf(SyncedProfile(id = "active-p", name = "Active", updatedAtEpochMs = now)),
                favorites = listOf(SyncedFavorite(profileId = "active-p", channelId = "ch-active", addedEpochSec = now / 1000L, updatedAtEpochMs = now)),
            ),
            exactProbeStale,
        )
        assertEquals(listOf("active-p"), withSurviving.favorites.map { it.profileId })

        // Parental-blocked profile deletion still preserves that local profile AND all its children.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        try {
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now })
            db.userProfileDao().upsert(UserProfileEntity(id = "child", name = "Kids", isKidsProfile = true, createdAtEpochMs = 1_000L))
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-kids", addedEpochSec = 100L, profileId = "child"))
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    itemKey = "vod:kid1",
                    itemType = "vod",
                    itemId = "kid1",
                    title = "Kid Show",
                    positionMs = 12_000L,
                    durationMs = 60_000L,
                    updatedAtEpochMs = 5_000L,
                    profileId = "child",
                ),
            )
            UxPreferencesStore.replaceFollowedProgrammesAll(
                prefs,
                listOf(FollowedProgrammeRule(id = "fp-kid", profileId = "child", titleQuery = "Cartoons", updatedAtEpochMs = 5_000L)),
            )

            // Also verify exportLocalPayload never leaks tombstones for an unknown non-default profile.
            repo.recordFavoriteChange("gone", "ch-ghost", deleted = true, timestampMs = now - 10L)
            val exported = repo.exportLocalPayload("dev-a", now)
            assertTrue(exported.favorites.none { it.profileId == "gone" })

            val incomingDelete = UserSyncPayload(
                exportedAtEpochMs = now,
                deviceId = "peer",
                profiles = listOf(SyncedProfile(id = "child", name = "", updatedAtEpochMs = now, deleted = true)),
                favorites = listOf(SyncedFavorite(profileId = "gone", channelId = "orphan", addedEpochSec = now / 1000L, updatedAtEpochMs = now)),
            )
            repo.applyMergedPayload(incomingDelete, localParentalProtected = true, allowParentalRelaxations = false)
            assertNotNull(db.userProfileDao().getById("child"))
            assertEquals(listOf("ch-kids"), db.favoriteDao().getAll("child").map { it.channelId })
            assertEquals(listOf("vod:kid1"), db.playbackProgressDao().getAll("child").map { it.itemKey })
            assertEquals(listOf("fp-kid"), UxPreferencesStore.readFollowedProgrammes(prefs, "child").map { it.id })
            assertTrue(db.favoriteDao().getAll("gone").isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun s01_oversizedRecoveryBlobSetsTruncatedFlagAndRepairKeepFailsClosedWithoutReadableBase() {
        val prefs = InMemoryPreferencesStore()
        val wlKey = UxPreferenceKeys.KEY_VOD_WATCHLIST_JSON
        val fpKey = UxPreferenceKeys.KEY_FOLLOWED_PROGRAMMES_JSON

        // 1) Oversized corrupt base (> 4 MiB chars) sets *_recovery_truncated=true and does NOT store half-cut JSON.
        val oversizedCorruptBase = "{" + "x".repeat(4 * 1024 * 1024 + 128)
        prefs.edit(commit = true) { putString(wlKey, oversizedCorruptBase) }
        val unreadable = assertIs<PersonalizationReadResult.UnreadableBase>(
            UxPreferencesStore.readVodWatchlistResult(prefs),
        )
        assertFalse(unreadable.canKeepRecoverableBase)
        assertTrue(UxPreferencesStore.isVodWatchlistRecoveryTruncated(prefs))
        assertNull(prefs.getString("${wlKey}_recovery_base"))

        // 2) repair*Store(keepRecoverableBase = true) fails closed on UnreadableBase without wiping raw data.
        assertFailsWith<CorruptPersonalizationStoreException> {
            UxPreferencesStore.repairVodWatchlistStore(prefs, keepRecoverableBase = true)
        }
        assertEquals(oversizedCorruptBase, prefs.getString(wlKey))

        // 3) repair*Store(keepRecoverableBase = true) also fails closed on empty RecoverableBase ("[]" + corrupt edits).
        val emptyFpPrefs = InMemoryPreferencesStore()
        UxPreferencesStore.replaceFollowedProgrammesAll(emptyFpPrefs, emptyList())
        emptyFpPrefs.edit(commit = true) { putString("${fpKey}_edits", "{broken") }
        assertFailsWith<CorruptPersonalizationStoreException> {
            UxPreferencesStore.repairFollowedProgrammesStore(emptyFpPrefs, keepRecoverableBase = true)
        }
        assertEquals("{broken", emptyFpPrefs.getString("${fpKey}_edits"))
    }

    @Test
    fun s02_chunkedCheckpointExceeding2MbRoundTripsAndPreservesPostCrashModulesUxTombstonesAndProfileDeletes() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val backingPrefs = InMemoryPreferencesStore()
        val faultyPrefs = FaultInjectingPreferencesStore(backingPrefs)
        try {
            val now = 1_800_000_000_000L
            db.userProfileDao().upsert(UserProfileEntity(id = "post-crash-del", name = "Temp", createdAtEpochMs = now - 5_000L))
            ModuleGatingPolicy.persistModules(backingPrefs, EnabledAppModules(iptvLive = true, plex = false, jellyfin = false), commit = true)
            UxPreferencesStore.writeUxSettings(backingPrefs, SyncedUxSettings(simpleTvMode = false, rewindOnResumeSec = 5, updatedAtEpochMs = now - 2_000L), updatedAtMs = now - 2_000L, commit = true)
            val preCrashRepo = UserSyncRepository(db, faultyPrefs, InMemorySecretStore(), nowMs = { now })
            preCrashRepo.setSyncConfiguredHint(true)
            preCrashRepo.recordFavoriteChange(UserProfileEntity.DEFAULT_ID, "fav-old", deleted = false, timestampMs = now - 2_000L)
            val pRevBeforeTomb = backingPrefs.personalizationRevision()
            val tRevBeforeTomb = backingPrefs.tombstoneRevision()
            preCrashRepo.recordFavoriteChange(UserProfileEntity.DEFAULT_ID, "fav-sep", deleted = true, timestampMs = now - 1_500L)
            assertEquals(pRevBeforeTomb, backingPrefs.personalizationRevision(), "Unrelated tombstone write must not bump personalizationRevision")
            assertTrue(backingPrefs.tombstoneRevision() > tRevBeforeTomb)

            // Build >2 MB combined payload + baseline by populating 3,800 rich watchlist items (~350 chars each -> >2.6 MB duplicated).
            val bigWatchlist = (1..3_800).map { i ->
                VodWatchlistItem(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "iptv_movie:src-1:big-$i",
                    itemKind = "iptv_movie",
                    itemId = "big-$i",
                    sourceId = "src-1",
                    title = "Feature Film Extended Title Entry Number $i ".repeat(2).trim(),
                    posterUrl = "https://cdn.example.invalid/posters/large/item-$i.jpg",
                    categoryName = "Action & Documentary Collection",
                    addedAtEpochMs = now - 10_000L + i,
                    updatedAtEpochMs = now - 10_000L + i,
                )
            }
            val delProfileWl = bigWatchlist.first().copy(profileId = "post-crash-del", itemKey = "iptv_movie:src-1:temp-only")
            UxPreferencesStore.replaceVodWatchlistAll(backingPrefs, bigWatchlist)

            val merged = UserSyncPayload(
                exportedAtEpochMs = now,
                deviceId = "peer",
                profiles = listOf(SyncedProfile(id = "post-crash-del", name = "Temp", updatedAtEpochMs = now - 5_000L)),
                vodWatchlist = bigWatchlist + delProfileWl,
                enabledAppModules = EnabledAppModules(iptvLive = true, plex = false, jellyfin = true),
                enabledAppModulesUpdatedAtEpochMs = now - 1_000L,
                uxSettings = SyncedUxSettings(simpleTvMode = true, rewindOnResumeSec = 25, updatedAtEpochMs = now - 1_000L),
                favorites = listOf(
                    SyncedFavorite(profileId = UserProfileEntity.DEFAULT_ID, channelId = "fav-old", updatedAtEpochMs = now - 2_000L),
                ),
            )
            faultyPrefs.failNextCommit.set(true)
            assertFailsWith<IllegalStateException> {
                preCrashRepo.applyMergedPayload(merged, snapshotTimestampMs = now)
            }

            // Manifest row must stay small (< 16 KiB) and split body across multiple <= 128 KiB chunk rows.
            val manifest = assertNotNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
            assertTrue(manifest.payloadJson.length < 16 * 1024, "Manifest must stay well under CursorWindow limits")
            val manifestObj = UserSyncRepository.syncPayloadJson.parseToJsonElement(manifest.payloadJson) as kotlinx.serialization.json.JsonObject
            val chunkCount = assertNotNull(manifestObj["chunkCount"]?.toString()?.toIntOrNull())
            assertTrue(chunkCount >= 16, "Expected >2 MB body to span >=16 128 KiB chunks, got $chunkCount")
            for (i in 0 until chunkCount) {
                val chunk = assertNotNull(db.syncApplyCheckpointDao().getById(SyncApplyCheckpointStore.chunkId(UserSyncRepository.CHECKPOINT_ID, i)))
                assertTrue(chunk.payloadJson.length <= SyncApplyCheckpointStore.MAX_CHUNK_CHARS)
            }

            // Post-crash mutations: modules change, skewed-clock UX change, skewed-clock favorite tombstone, and profile delete.
            ModuleGatingPolicy.persistModules(backingPrefs, EnabledAppModules(iptvLive = true, plex = true, jellyfin = false), commit = true)
            UxPreferencesStore.writeUxSettings(
                backingPrefs,
                SyncedUxSettings(simpleTvMode = false, rewindOnResumeSec = 12, updatedAtEpochMs = now - 9_000L),
                updatedAtMs = now - 9_000L,
                commit = true,
            )
            preCrashRepo.recordFavoriteChange(UserProfileEntity.DEFAULT_ID, "fav-old", deleted = true, timestampMs = now - 9_000L)
            db.userProfileDao().deleteById("post-crash-del")

            val restarted = UserSyncRepository(db, backingPrefs, InMemorySecretStore(), nowMs = { now + 5_000L })
            assertTrue(restarted.recoverPendingApplyCheckpointIfNeeded())
            assertNull(db.syncApplyCheckpointDao().getById(UserSyncRepository.CHECKPOINT_ID))
            assertNull(db.syncApplyCheckpointDao().getById(SyncApplyCheckpointStore.chunkId(UserSyncRepository.CHECKPOINT_ID, 0)))
            // Post-crash edits must survive recovery!
            assertEquals(true, ModuleGatingPolicy.readPersistedModulesOrNull(backingPrefs)?.plex)
            assertEquals(false, ModuleGatingPolicy.readPersistedModulesOrNull(backingPrefs)?.jellyfin)
            assertEquals(12, UxPreferencesStore.readUxSettings(backingPrefs).rewindOnResumeSec)
            assertTrue(restarted.loadTombstones().favoriteTombstones.containsKey("${UserProfileEntity.DEFAULT_ID}\u0000fav-old"))
            assertTrue(UxPreferencesStore.readVodWatchlist(backingPrefs, "post-crash-del").isEmpty())
            assertEquals(3_800, UxPreferencesStore.readVodWatchlist(backingPrefs, UserProfileEntity.DEFAULT_ID).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun s05_preS05AlreadyPublishedTombstoneNotRestampedAndNonEmptyZeroTimestampRemoteNotTreatedAsFreshEmpty() {
        val now = 1_800_000_000_000L
        val day = 86_400_000L
        val deletedAt = now - 95L * day
        val lastUpload = now - 90L * day

        val local = UserSyncPayload(
            exportedAtEpochMs = now,
            deviceId = "dev-a",
            favorites = listOf(SyncedFavorite(channelId = "ch-pre-s05", updatedAtEpochMs = deletedAt, deleted = true, deletionPublishedAtEpochMs = 0L)),
        )
        // Pre-S05 tombstone already uploaded (deletedAt <= lastUpload) must NOT be re-stamped and must compact.
        val compacted = UserSyncRepository.mergeSyncPayloads(
            local = local,
            remote = UserSyncPayload(exportedAtEpochMs = now, deviceId = "remote"),
            preserveUnpublishedLocalDeletions = true,
            localLastSuccessfulUploadEpochMs = lastUpload,
        )
        assertTrue(compacted.favorites.isEmpty(), "Already-published pre-S05 tombstone must compact instead of re-stamping")

        // Non-empty remote with corrupt/legacy exportedAtEpochMs == 0 must NOT be treated as fresh empty.
        val corruptZeroTsRemote = UserSyncPayload(
            exportedAtEpochMs = 0L,
            deviceId = "legacy",
            favorites = listOf(SyncedFavorite(channelId = "other-ch", updatedAtEpochMs = now - day)),
        )
        val mergedLegacy = UserSyncRepository.mergeSyncPayloads(local = local, remote = corruptZeroTsRemote)
        assertTrue(mergedLegacy.favorites.none { it.channelId == "ch-pre-s05" })
        assertTrue(mergedLegacy.favorites.any { it.channelId == "other-ch" })
    }

    @Test
    fun s06_exportAndApplyQuarantineOrphanChildrenAcrossAllFourCollections() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        try {
            val now = 1_800_000_000_000L
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now })
            // Seed orphan rows for unknown profile "gone" across all 4 collections locally.
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "f-gone", addedEpochSec = now / 1000L, profileId = "gone"))
            db.playbackProgressDao().upsert(PlaybackProgressEntity(itemKey = "vod:g", itemType = "vod", itemId = "g", title = "G", positionMs = 10L, durationMs = 100L, updatedAtEpochMs = now, profileId = "gone"))
            UxPreferencesStore.replaceVodWatchlistAll(
                prefs,
                listOf(VodWatchlistItem(profileId = "gone", itemKey = "iptv_movie:s:g", itemKind = "iptv_movie", itemId = "g", sourceId = "s", title = "G", updatedAtEpochMs = now)),
            )
            UxPreferencesStore.replaceFollowedProgrammesAll(
                prefs,
                listOf(FollowedProgrammeRule(id = "fp-gone", profileId = "gone", titleQuery = "G", updatedAtEpochMs = now)),
            )

            val exported = repo.exportLocalPayload("dev-a", now)
            assertTrue(exported.favorites.none { it.profileId == "gone" })
            assertTrue(exported.watchProgress.none { it.profileId == "gone" })
            assertTrue(exported.vodWatchlist.none { it.profileId == "gone" })
            assertTrue(exported.followedProgrammes.none { it.profileId == "gone" })

            val incoming = UserSyncPayload(
                exportedAtEpochMs = now,
                deviceId = "peer",
                favorites = listOf(SyncedFavorite(profileId = "gone", channelId = "f-in", addedEpochSec = now / 1000L, updatedAtEpochMs = now)),
                watchProgress = listOf(SyncedWatchProgress(profileId = "gone", itemKey = "vod:in", itemType = "vod", itemId = "in", title = "In", positionMs = 10L, durationMs = 100L, updatedAtEpochMs = now)),
                vodWatchlist = listOf(VodWatchlistItem(profileId = "gone", itemKey = "iptv_movie:s:in", itemKind = "iptv_movie", itemId = "in", sourceId = "s", title = "In", updatedAtEpochMs = now)),
                followedProgrammes = listOf(FollowedProgrammeRule(id = "fp-in", profileId = "gone", titleQuery = "In", updatedAtEpochMs = now)),
            )
            repo.applyMergedPayload(incoming)
            assertTrue(db.favoriteDao().getAll("gone").isEmpty())
            assertTrue(db.playbackProgressDao().getAll("gone").isEmpty())
            assertTrue(UxPreferencesStore.readVodWatchlist(prefs, "gone").isEmpty())
            assertTrue(UxPreferencesStore.readFollowedProgrammes(prefs, "gone").isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun s02_syncNowRecordsPublishedUploadTimestampEvenWhenPostUploadApplyHitsHouseholdLimit() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        try {
            val now = 1_800_000_000_000L
            val all500 = (1..500).map { i ->
                FollowedProgrammeRule(id = "r$i", titleQuery = "Rule $i", createdAtEpochMs = now - i, updatedAtEpochMs = now - i)
            }
            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, all500.take(250))
            val remotePayload = UserSyncPayload(
                exportedAtEpochMs = now - 1_000L,
                deviceId = "peer",
                followedProgrammes = all500.drop(250),
            )
            val syncPass = "b-m6-pass"
            var remoteBlob = ConfigBackupCodec.encryptCompressedBackupJson(
                UserSyncRepository.syncPayloadJson.encodeToString(remotePayload),
                syncPass,
            )
            var putDone = false
            val transport = WebDavSyncTransport(
                rawExecutor = { spec ->
                    when (spec.method) {
                        "GET" -> HttpRawResponse(200, spec.url, remoteBlob.encodeToByteArray(), remoteBlob, headers = mapOf("ETag" to listOf("\"v1\"")))
                        "PUT" -> {
                            remoteBlob = spec.rawBody!!.decodeToString()
                            putDone = true
                            // Inject a 501st local rule right after remote PUT succeeds, before applyMergedPayload runs.
                            UxPreferencesStore.toggleFollowedProgramme(
                                prefs = prefs,
                                profileId = UserProfileEntity.DEFAULT_ID,
                                titleQuery = "Late 501",
                                channelId = null,
                                createRule = { FollowedProgrammeRule(id = "late501", titleQuery = "Late 501", createdAtEpochMs = now + 10L, updatedAtEpochMs = now + 10L) },
                                nowMs = now + 10L,
                                commit = true,
                            )
                            HttpRawResponse(200, spec.url, ByteArray(0), "", headers = mapOf("ETag" to listOf("\"v2\"")))
                        }
                        else -> HttpRawResponse(200, spec.url, ByteArray(0), "")
                    }
                },
            )
            val cfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.invalid/sync",
                webDavUsername = "user",
                webDavPassword = "secret",
                syncPassphrase = syncPass,
            )
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), webDavTransport = transport, nowMs = { now })
            repo.setSyncConfiguredHint(true)
            repo.recordFavoriteChange(UserProfileEntity.DEFAULT_ID, "ch-pub", deleted = true, timestampMs = now - 500L)
            val res = assertIs<UserSyncResult.Failed>(repo.syncNow(configOverride = cfg, deviceId = "dev-a"))
            assertTrue(putDone)
            assertTrue(res.reason.contains("limit", ignoreCase = true))
            val state = repo.loadTombstones()
            assertEquals(now, state.lastSuccessfulUploadEpochMs)
            assertTrue(state.favoriteDeletionPublishedAt.containsKey("${UserProfileEntity.DEFAULT_ID}\u0000ch-pub"))
        } finally {
            db.close()
        }
    }

    @Test
    fun s02_checkpointChunkerNeverSplitsUtf16SurrogatePairsAcrossSqliteBoundary() = runBlocking {
        val emoji = "\uD83C\uDFAC" // Supplementary code point (high + low UTF-16 surrogate pair)
        val boundaryInput = "A".repeat(SyncApplyCheckpointStore.MAX_CHUNK_CHARS - 1) + emoji + "B"
        val directChunks = SyncApplyCheckpointStore.chunkSurrogateSafe(boundaryInput).toList()
        assertEquals(2, directChunks.size)
        assertEquals(SyncApplyCheckpointStore.MAX_CHUNK_CHARS - 1, directChunks[0].length)
        assertFalse(directChunks[0].last().isHighSurrogate())
        assertFalse(directChunks[1].first().isLowSurrogate())
        assertEquals(boundaryInput, directChunks.joinToString(""))

        // Round-trip through SQLite with both even and odd prefixes so one pass strictly straddles MAX_CHUNK_CHARS.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val baseEmojiRun = emoji.repeat(SyncApplyCheckpointStore.MAX_CHUNK_CHARS / 2 + 16)
            for (prefix in listOf("", "x")) {
                val title = prefix + baseEmojiRun
                val item = VodWatchlistItem(
                    profileId = UserProfileEntity.DEFAULT_ID,
                    itemKey = "iptv_movie:s:emoji-$prefix",
                    itemKind = "iptv_movie",
                    itemId = "emoji-$prefix",
                    sourceId = "s",
                    title = title,
                    updatedAtEpochMs = 1_000L,
                )
                val payload = UserSyncPayload(exportedAtEpochMs = 1_000L, deviceId = "dev", vodWatchlist = listOf(item))
                SyncApplyCheckpointStore.writeCheckpoint(
                    db = db,
                    checkpointId = UserSyncRepository.CHECKPOINT_ID,
                    operationId = "emoji-op-$prefix",
                    snapshotTimestampMs = 1_000L,
                    updatedAtEpochMs = 1_000L,
                    json = UserSyncRepository.syncPayloadJson,
                    payload = payload,
                    expectedPrefsRevision = 0L,
                    hasWatchlistUpdate = true,
                    hasFollowedUpdate = false,
                    baseWatchlistAtValidation = emptyList(),
                    baseFollowedAtValidation = emptyList(),
                    baseEnabledModulesAtValidation = null,
                    baseUxSettingsAtValidation = null,
                    baseTombstonesAtValidation = UserSyncTombstoneState(),
                    validProfileIds = listOf(UserProfileEntity.DEFAULT_ID),
                    deletedProfileIds = emptyList(),
                    blockedDeleteIds = emptyList(),
                )
                val chunk0 = assertNotNull(db.syncApplyCheckpointDao().getById(SyncApplyCheckpointStore.chunkId(UserSyncRepository.CHECKPOINT_ID, 0)))
                val chunk1 = assertNotNull(db.syncApplyCheckpointDao().getById(SyncApplyCheckpointStore.chunkId(UserSyncRepository.CHECKPOINT_ID, 1)))
                assertFalse(chunk0.payloadJson.last().isHighSurrogate(), "Chunk 0 must not end with a lone high surrogate")
                assertFalse(chunk1.payloadJson.first().isLowSurrogate(), "Chunk 1 must not start with a lone low surrogate")

                val decoded = assertNotNull(
                    SyncApplyCheckpointStore.readCheckpoint(db, UserSyncRepository.CHECKPOINT_ID, UserSyncRepository.syncPayloadJson),
                    "Surrogate-straddling checkpoint must round-trip cleanly with matching SHA-256",
                )
                assertEquals(title, decoded.payload.vodWatchlist.single().title)
                val dao = db.syncApplyCheckpointDao()
                val id = UserSyncRepository.CHECKPOINT_ID
                val json = UserSyncRepository.syncPayloadJson
                val manifest = assertNotNull(dao.getById(id))
                val headers = json.parseToJsonElement(manifest.payloadJson) as kotlinx.serialization.json.JsonObject
                val count = headers.getValue("chunkCount").toString().toInt()
                val fullBody = buildString {
                    for (i in 0 until count) append(assertNotNull(dao.getById(SyncApplyCheckpointStore.chunkId(id, i))).payloadJson)
                }
                assertEquals(fullBody.encodeUtf8().sha256().hex(), headers.getValue("sha256").toString().trim('"'))
                // Old v2 manifests included a revision. Recovery uses the full baseline instead.
                dao.upsert(manifest.copy(payloadJson = manifest.payloadJson.replaceFirst("{", "{\"expectedTombstoneRevision\":42,")))
                assertEquals(payload, assertNotNull(SyncApplyCheckpointStore.readCheckpoint(db, id, json)).payload)
                dao.upsert(chunk1.copy(payloadJson = chunk1.payloadJson.replaceFirst(emoji, "aa")))
                assertNull(SyncApplyCheckpointStore.readCheckpoint(db, id, json))
                dao.deleteById(chunk1.id)
                assertNull(SyncApplyCheckpointStore.readCheckpoint(db, id, json))
            }
        } finally {
            db.close()
        }
    }
}
