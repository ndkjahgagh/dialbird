package com.dialbird.app.data.config

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.HttpRawResponse
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent regression suite for S05 (separate deletionPublishedAtEpochMs retention anchor across
 * all 7 synced collections) and S06 (profile owner reconciliation & orphan child suppression).
 * Adapted from diagnostic fixture AuditDeepSync.
 */
class S05S06SyncTombstoneAndOrphanTest {

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun merge(a: UserSyncPayload, b: UserSyncPayload) = UserSyncRepository.mergeSyncPayloads(a, b)

    @Test
    fun s05_delayedFavoriteDeletionSurvivesPast90DaysUntilPublishedAndExpires90DaysAfterPublication() {
        for (age in listOf(1L, 89L, 90L, 91L)) {
            val deletedAt = now - age * day
            val fav = SyncedFavorite(
                channelId = "A",
                addedEpochSec = (deletedAt - 100L) / 1_000L,
                updatedAtEpochMs = deletedAt - 100L,
            )
            val remote = UserSyncPayload(favorites = listOf(fav), exportedAtEpochMs = deletedAt - 1L)
            val local = UserSyncPayload(
                favorites = listOf(fav.copy(deleted = true, updatedAtEpochMs = deletedAt)),
                exportedAtEpochMs = now,
            )

            // First merge publishes the deletion with publication anchor == now while keeping updatedAt == deletedAt.
            val upload = merge(local, remote)
            val published = assertNotNull(upload.favorites.singleOrNull(), "delayDays=$age")
            assertTrue(published.deleted, "delayDays=$age")
            assertEquals(deletedAt, published.updatedAtEpochMs, "Conflict ordering timestamp must remain deletedAt")
            assertEquals(now, published.deletionPublishedAtEpochMs, "Retention anchor must stamp first publication")

            // Stale peer merging upload receives deletion and does not resurrect the favorite or extend TTL.
            val peer = merge(remote.copy(exportedAtEpochMs = now + 1L), upload)
            assertEquals(0, peer.favorites.count { !it.deleted }, "delayDays=$age")
            assertEquals(now, peer.favorites.single().deletionPublishedAtEpochMs, "Re-merge must never extend TTL")

            // Fresh re-add strictly newer than deletedAt ALWAYS beats the delayed deletion!
            val readded = merge(
                UserSyncPayload(
                    favorites = listOf(fav.copy(deleted = false, updatedAtEpochMs = deletedAt + 1L)),
                    exportedAtEpochMs = now + 2L,
                ),
                upload,
            )
            assertFalse(readded.favorites.single().deleted, "Fresh re-add must beat older delayed delete")

            // Day 89 and Day 90 after confirmed publication: tombstone is retained.
            val atDay89 = merge(UserSyncPayload(exportedAtEpochMs = now + 89L * day), upload)
            assertEquals(1, atDay89.favorites.count { it.deleted })
            val atDay90 = merge(UserSyncPayload(exportedAtEpochMs = now + 90L * day), upload)
            assertEquals(1, atDay90.favorites.count { it.deleted })

            // Day 90 + 1ms and Day 91 after confirmed publication: tombstone compacts cleanly.
            val pastDay90 = merge(UserSyncPayload(exportedAtEpochMs = now + 90L * day + 1L), upload)
            assertTrue(pastDay90.favorites.isEmpty())
            val atDay91 = merge(UserSyncPayload(exportedAtEpochMs = now + 91L * day), upload)
            assertTrue(atDay91.favorites.isEmpty())
        }
    }

    @Test
    fun s05_allSyncedCollectionsHonorFirstPublicationRetentionAndUnstampedEmptyRemoteStillCompacts() {
        val deletedAt = now - 91L * day
        val olderActiveAt = deletedAt - 500L

        val remote = UserSyncPayload(
            exportedAtEpochMs = deletedAt - 1L,
            favorites = listOf(SyncedFavorite(channelId = "ch1", updatedAtEpochMs = olderActiveAt)),
            watchProgress = listOf(
                SyncedWatchProgress(
                    itemKey = "vod:1",
                    itemType = "vod",
                    itemId = "1",
                    title = "Movie",
                    positionMs = 1_000L,
                    durationMs = 10_000L,
                    updatedAtEpochMs = olderActiveAt,
                ),
            ),
            channelPrefs = listOf(SyncedChannelPref(channelId = "ch1", customTitle = "Renamed", updatedAtEpochMs = olderActiveAt)),
            groupPrefs = listOf(SyncedGroupPref(groupKey = "News", hidden = true, updatedAtEpochMs = olderActiveAt)),
            vodWatchlist = listOf(
                VodWatchlistItem(
                    itemKey = "iptv_movie:s:1",
                    itemKind = "iptv_movie",
                    itemId = "1",
                    sourceId = "s",
                    title = "Film",
                    updatedAtEpochMs = olderActiveAt,
                ),
            ),
            followedProgrammes = listOf(
                FollowedProgrammeRule(id = "r1", titleQuery = "News", updatedAtEpochMs = olderActiveAt),
            ),
        )
        val local = UserSyncPayload(
            exportedAtEpochMs = now,
            favorites = listOf(SyncedFavorite(channelId = "ch1", updatedAtEpochMs = deletedAt, deleted = true)),
            watchProgress = listOf(
                SyncedWatchProgress(
                    itemKey = "vod:1",
                    itemType = "vod",
                    itemId = "1",
                    title = "",
                    positionMs = 0L,
                    durationMs = 0L,
                    updatedAtEpochMs = deletedAt,
                    deleted = true,
                ),
            ),
            channelPrefs = listOf(SyncedChannelPref(channelId = "ch1", updatedAtEpochMs = deletedAt, deleted = true)),
            groupPrefs = listOf(SyncedGroupPref(groupKey = "News", updatedAtEpochMs = deletedAt, deleted = true)),
            vodWatchlist = listOf(
                VodWatchlistItem(
                    itemKey = "iptv_movie:s:1",
                    itemKind = "iptv_movie",
                    itemId = "1",
                    sourceId = "s",
                    title = "Film",
                    updatedAtEpochMs = deletedAt,
                    deleted = true,
                ),
            ),
            followedProgrammes = listOf(
                FollowedProgrammeRule(id = "r1", titleQuery = "News", updatedAtEpochMs = deletedAt, deleted = true),
            ),
        )

        val uploaded = merge(local, remote)
        assertTrue(uploaded.favorites.single().deleted)
        assertEquals(now, uploaded.favorites.single().deletionPublishedAtEpochMs)
        assertTrue(uploaded.watchProgress.single().deleted)
        assertEquals(now, uploaded.watchProgress.single().deletionPublishedAtEpochMs)
        assertTrue(uploaded.channelPrefs.single().deleted)
        assertEquals(now, uploaded.channelPrefs.single().deletionPublishedAtEpochMs)
        assertTrue(uploaded.groupPrefs.single().deleted)
        assertEquals(now, uploaded.groupPrefs.single().deletionPublishedAtEpochMs)
        assertTrue(uploaded.vodWatchlist.single().deleted)
        assertEquals(now, uploaded.vodWatchlist.single().deletionPublishedAtEpochMs)
        assertTrue(uploaded.followedProgrammes.single().deleted)
        assertEquals(now, uploaded.followedProgrammes.single().deletionPublishedAtEpochMs)

        // All 6 expire cleanly at day 91 after publication.
        val expired = merge(UserSyncPayload(exportedAtEpochMs = now + 91L * day), uploaded)
        assertTrue(expired.favorites.isEmpty())
        assertTrue(expired.watchProgress.isEmpty())
        assertTrue(expired.channelPrefs.isEmpty())
        assertTrue(expired.groupPrefs.isEmpty())
        assertTrue(expired.vodWatchlist.isEmpty())
        assertTrue(expired.followedProgrammes.isEmpty())

        // Existing invariant (V340CodexAuditCoreDataTest:630): unstamped ancient tombstones merged against empty remote compact.
        val unstampedCompacted = merge(local, UserSyncPayload(exportedAtEpochMs = now))
        assertTrue(unstampedCompacted.favorites.isEmpty())
        assertTrue(unstampedCompacted.watchProgress.isEmpty())
        assertTrue(unstampedCompacted.channelPrefs.isEmpty())
        assertTrue(unstampedCompacted.groupPrefs.isEmpty())
        assertTrue(unstampedCompacted.vodWatchlist.isEmpty())
        assertTrue(unstampedCompacted.followedProgrammes.isEmpty())
    }

    @Test
    fun s05_failedUploadKeepsUnacknowledgedLocalDeletePublishableAfter91Days() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        val secrets = InMemorySecretStore()
        var currentTime = now - 95L * day
        var failPut = true
        var storedBlob: String? = null
        val transport = WebDavSyncTransport(
            rawExecutor = { spec ->
                when (spec.method) {
                    "GET" -> if (storedBlob == null) {
                        HttpRawResponse(404, spec.url, ByteArray(0), "")
                    } else {
                        HttpRawResponse(200, spec.url, storedBlob!!.encodeToByteArray(), storedBlob!!)
                    }
                    "PUT" -> if (failPut) {
                        throw IOException("Simulated network drop during upload")
                    } else {
                        storedBlob = spec.rawBody!!.decodeToString()
                        HttpRawResponse(200, spec.url, ByteArray(0), "")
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
            syncPassphrase = "passphrase-for-test",
        )
        try {
            val repo = UserSyncRepository(db, prefs, secrets, webDavTransport = transport, nowMs = { currentTime })
            repo.setSyncConfiguredHint(true)

            // Initial delete recorded 91 days before reconnect; first upload attempt fails.
            val deleteTs = now - 91L * day
            currentTime = deleteTs
            repo.recordFavoriteChange(UserProfileEntity.DEFAULT_ID, "ch-offline", deleted = true, timestampMs = deleteTs)
            assertIs<UserSyncResult.Failed>(repo.syncNow(configOverride = cfg, deviceId = "dev-a"))
            assertEquals(0L, repo.loadTombstones().lastSuccessfulUploadEpochMs)

            // 91 days later, upload succeeds and publishes the unacknowledged delete with anchor == now.
            currentTime = now
            failPut = false
            val ok = assertIs<UserSyncResult.Success>(repo.syncNow(configOverride = cfg, deviceId = "dev-a"))
            val published = assertNotNull(ok.mergedPayload.favorites.singleOrNull { it.channelId == "ch-offline" })
            assertTrue(published.deleted)
            assertEquals(deleteTs, published.updatedAtEpochMs)
            assertEquals(now, published.deletionPublishedAtEpochMs)
            assertEquals(now, repo.loadTombstones().favoriteDeletionPublishedAt["default\u0000ch-offline"])
        } finally {
            db.close()
        }
    }

    @Test
    fun s06_deletedProfileSuppressesChildrenAcrossMergeExpiryAndApplyWhilePreservingValidProfiles() = runBlocking {
        val deletedProfile = SyncedProfile(id = "P", name = "One", updatedAtEpochMs = now - 500L)
        val survivingProfile = SyncedProfile(id = "keep", name = "Keep", updatedAtEpochMs = now - 500L)
        val remote = UserSyncPayload(
            exportedAtEpochMs = now - 1L,
            profiles = listOf(deletedProfile, survivingProfile),
            favorites = listOf(
                SyncedFavorite(channelId = "A", profileId = "P", addedEpochSec = (now - 500L) / 1_000L, updatedAtEpochMs = now - 500L),
                SyncedFavorite(channelId = "B", profileId = "keep", addedEpochSec = (now - 500L) / 1_000L, updatedAtEpochMs = now - 500L),
                SyncedFavorite(channelId = "C", profileId = UserProfileEntity.DEFAULT_ID, addedEpochSec = (now - 500L) / 1_000L, updatedAtEpochMs = now - 500L),
            ),
            watchProgress = listOf(
                SyncedWatchProgress(profileId = "P", itemKey = "vod:p", itemType = "vod", itemId = "p", title = "P", positionMs = 100L, durationMs = 1_000L, updatedAtEpochMs = now - 500L),
                SyncedWatchProgress(profileId = "keep", itemKey = "vod:k", itemType = "vod", itemId = "k", title = "K", positionMs = 100L, durationMs = 1_000L, updatedAtEpochMs = now - 500L),
            ),
            vodWatchlist = listOf(
                VodWatchlistItem(profileId = "P", itemKey = "iptv_movie:s:p", itemKind = "iptv_movie", itemId = "p", sourceId = "s", title = "P Film", updatedAtEpochMs = now - 500L),
                VodWatchlistItem(profileId = "keep", itemKey = "iptv_movie:s:k", itemKind = "iptv_movie", itemId = "k", sourceId = "s", title = "K Film", updatedAtEpochMs = now - 500L),
            ),
            followedProgrammes = listOf(
                FollowedProgrammeRule(id = "fp-p", profileId = "P", titleQuery = "P Show", updatedAtEpochMs = now - 500L),
                FollowedProgrammeRule(id = "fp-k", profileId = "keep", titleQuery = "K Show", updatedAtEpochMs = now - 500L),
            ),
        )
        val deleted = UserSyncPayload(
            exportedAtEpochMs = now,
            profiles = listOf(deletedProfile.copy(deleted = true, updatedAtEpochMs = now)),
        )

        // 1) Merge suppresses every child row owned by deleted profile "P" while keeping "keep" and "default".
        val upload = merge(deleted, remote)
        assertTrue(upload.favorites.none { it.profileId == "P" })
        assertEquals(setOf("keep", UserProfileEntity.DEFAULT_ID), upload.favorites.map { it.profileId }.toSet())
        assertTrue(upload.watchProgress.none { it.profileId == "P" })
        assertEquals(listOf("keep"), upload.watchProgress.map { it.profileId })
        assertTrue(upload.vodWatchlist.none { it.profileId == "P" })
        assertEquals(listOf("keep"), upload.vodWatchlist.map { it.profileId })
        assertTrue(upload.followedProgrammes.none { it.profileId == "P" })
        assertEquals(listOf("keep"), upload.followedProgrammes.map { it.profileId })

        // 2) After 91 days, "P"'s profile tombstone expires and zero children of "P" exist.
        val expired = merge(UserSyncPayload(exportedAtEpochMs = now + 91L * day), upload)
        assertTrue(expired.profiles.none { it.id == "P" })
        assertTrue(expired.favorites.none { it.profileId == "P" })

        // 3) Applying expired payload AND a hand-crafted orphan payload on an empty DB persists zero orphans.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        try {
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now + 91L * day })
            val payloadWithSyntheticOrphan = expired.copy(
                favorites = expired.favorites + SyncedFavorite(
                    channelId = "orphan-ch",
                    profileId = "ghost-profile",
                    addedEpochSec = now / 1_000L,
                    updatedAtEpochMs = now,
                ),
                watchProgress = expired.watchProgress + SyncedWatchProgress(
                    profileId = "ghost-profile",
                    itemKey = "vod:ghost",
                    itemType = "vod",
                    itemId = "ghost",
                    title = "Ghost",
                    positionMs = 50L,
                    durationMs = 500L,
                    updatedAtEpochMs = now,
                ),
            )
            repo.applyMergedPayload(payloadWithSyntheticOrphan)

            assertNull(db.userProfileDao().getById("P"))
            assertNull(db.userProfileDao().getById("ghost-profile"))
            assertTrue(db.favoriteDao().getAll("P").isEmpty())
            assertTrue(db.favoriteDao().getAll("ghost-profile").isEmpty())
            assertTrue(db.playbackProgressDao().getAll("ghost-profile").isEmpty())

            // Valid surviving profile and default profile remain intact.
            assertNotNull(db.userProfileDao().getById("keep"))
            assertEquals(listOf("B"), db.favoriteDao().getAll("keep").map { it.channelId })
            assertEquals(listOf("C"), db.favoriteDao().getAll(UserProfileEntity.DEFAULT_ID).map { it.channelId })
            assertEquals(listOf("K Film"), UxPreferencesStore.readVodWatchlist(prefs, "keep").map { it.title })
            assertEquals(listOf("fp-k"), UxPreferencesStore.readFollowedProgrammes(prefs, "keep").map { it.id })
        } finally {
            db.close()
        }
    }

    @Test
    fun s06_parentalBlockedProfileDeletionPreservesExistingLocalChildren() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        try {
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), nowMs = { now })
            db.userProfileDao().upsert(UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true, createdAtEpochMs = 1_000L))
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-cartoons", addedEpochSec = 100L, profileId = "kids"))
            db.playbackProgressDao().upsert(
                PlaybackProgressEntity(
                    itemKey = "vod:cartoon1",
                    itemType = "vod",
                    itemId = "cartoon1",
                    title = "Cartoon",
                    positionMs = 5_000L,
                    durationMs = 60_000L,
                    updatedAtEpochMs = 5_000L,
                    profileId = "kids",
                ),
            )
            UxPreferencesStore.replaceVodWatchlistAll(
                prefs,
                listOf(VodWatchlistItem(profileId = "kids", itemKey = "iptv_movie:s:c1", itemKind = "iptv_movie", itemId = "c1", sourceId = "s", title = "Kid Film", updatedAtEpochMs = 5_000L)),
            )

            // Remote deletes "kids" (and suppresses "kids" children per S06), without parental approval.
            val incoming = UserSyncPayload(
                exportedAtEpochMs = now,
                deviceId = "remote",
                profiles = listOf(SyncedProfile(id = "kids", name = "", updatedAtEpochMs = now, deleted = true)),
            )
            repo.applyMergedPayload(incoming, localParentalProtected = true, allowParentalRelaxations = false)

            assertNotNull(db.userProfileDao().getById("kids"))
            assertEquals(listOf("ch-cartoons"), db.favoriteDao().getAll("kids").map { it.channelId })
            assertEquals(listOf("vod:cartoon1"), db.playbackProgressDao().getAll("kids").map { it.itemKey })
            assertEquals(listOf("Kid Film"), UxPreferencesStore.readVodWatchlist(prefs, "kids").map { it.title })
        } finally {
            db.close()
        }
    }
}
