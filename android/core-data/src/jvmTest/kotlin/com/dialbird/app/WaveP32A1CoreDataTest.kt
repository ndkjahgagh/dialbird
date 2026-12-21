package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.BackupSavedGuideSearch
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SyncParentalRelaxationKind
import com.dialbird.app.data.config.SyncedFavorite
import com.dialbird.app.data.config.SyncedProfile
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbIndexSession
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbPlatformTransport
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.SmbTextReadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class WaveP32A1CoreDataTest {

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    private class FakeSmbTransport : SmbPlatformTransport {
        val files = HashMap<String, String>()
        val writeCount = AtomicInteger(0)
        override fun testConnection(config: SmbDvrConfig): SmbTestResult = SmbTestResult(ok = true)
        override fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String): SmbDeleteResult = SmbDeleteResult.Deleted
        override fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult = SmbSizeResult.NotFound
        override fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean {
            writeCount.incrementAndGet()
            files[relativePath] = content
            return true
        }
        override fun readTextFileResult(config: SmbDvrConfig, relativePath: String, maxBytes: Int): SmbTextReadResult =
            files[relativePath]?.let { SmbTextReadResult.Found(it) } ?: SmbTextReadResult.NotFound
        override fun withExclusiveIndexLockSession(
            config: SmbDvrConfig,
            lockRelativePath: String,
            maxAttempts: Int,
            block: (SmbIndexSession) -> Boolean,
        ): Boolean = block(object : SmbIndexSession {
            override fun readTextFileResult(cleanPath: String, maxBytes: Int): SmbTextReadResult =
                files[cleanPath]?.let { SmbTextReadResult.Found(it) } ?: SmbTextReadResult.NotFound
            override fun writeTextFileAtomic(cleanPath: String, content: String): Boolean {
                writeCount.incrementAndGet()
                files[cleanPath] = content
                return true
            }
        })
        override fun <T> withProcessShareLock(lockKey: String, fallback: (() -> T) -> T, block: () -> T): T = block()
    }

    // ==================== M09: Detect & block unapproved incoming parental relaxations ====================

    @Test
    fun m09_detectIncomingParentalRelaxationsCoversAllFourD18Cases() {
        val localProfiles = listOf(
            UserProfileEntity(
                id = UserProfileEntity.DEFAULT_ID,
                name = "Admin",
                pinHash = "hash_admin",
                isKidsProfile = false,
            ),
            UserProfileEntity(
                id = "kids_del",
                name = "Kids Delete",
                isKidsProfile = true,
            ),
            UserProfileEntity(
                id = "kids_off",
                name = "Kids Off",
                isKidsProfile = true,
            ),
            UserProfileEntity(
                id = "kids_widen",
                name = "Kids Widen",
                isKidsProfile = true,
                allowedGroupsJson = """["Cartoons"]""",
            ),
        )
        val merged = UserSyncPayload(
            exportedAtEpochMs = 2_000L,
            deviceId = "peer",
            profiles = listOf(
                SyncedProfile(id = UserProfileEntity.DEFAULT_ID, name = "Admin", pinHash = "changed_hash", updatedAtEpochMs = 2_000L),
                SyncedProfile(id = "kids_del", name = "Kids Delete", isKidsProfile = true, deleted = true, updatedAtEpochMs = 2_000L),
                SyncedProfile(id = "kids_off", name = "Kids Off", isKidsProfile = false, updatedAtEpochMs = 2_000L),
                SyncedProfile(
                    id = "kids_widen",
                    name = "Kids Widen",
                    isKidsProfile = true,
                    allowedGroupsJson = """["Cartoons","News"]""",
                    updatedAtEpochMs = 2_000L,
                ),
            ),
        )
        val relaxations = UserSyncRepository.detectIncomingParentalRelaxations(localProfiles, merged)
        assertEquals(
            setOf(
                UserProfileEntity.DEFAULT_ID to SyncParentalRelaxationKind.CHANGE_PROFILE_PIN,
                "kids_del" to SyncParentalRelaxationKind.DELETE_KIDS_PROFILE,
                "kids_off" to SyncParentalRelaxationKind.TURN_OFF_KIDS_MODE,
                "kids_widen" to SyncParentalRelaxationKind.WIDEN_KIDS_SCOPE,
            ),
            relaxations.map { it.profileId to it.kind }.toSet(),
        )
    }

    @Test
    fun m09_syncNowPausesForConfirmationAndAppliesOnlyWhenApproved() = runBlocking {
        val dbA = newInMemoryDb()
        val dbB = newInMemoryDb()
        val transport = FakeSmbTransport()
        SmbRecordingStorage.testTransportOverride = transport
        try {
            val prefsA = InMemoryPreferencesStore()
            val prefsB = InMemoryPreferencesStore()
            val smbCfg = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "dvr")
            val cfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.SMB_NAS,
                smbRelativePath = "DialbirdSync/sync.json",
                syncPassphrase = "strong-passphrase-123",
            )
            var now = 10_000L
            val repoA = UserSyncRepository(dbA, prefsA, InMemorySecretStore(), ioDispatcher = Dispatchers.Unconfined, nowMs = { now })
            val repoB = UserSyncRepository(dbB, prefsB, InMemorySecretStore(), ioDispatcher = Dispatchers.Unconfined, nowMs = { now })

            // Device A (protected) has a Kids profile with restricted groups.
            dbA.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", pinHash = "admin_hash", createdAtEpochMs = 1_000L))
            dbA.userProfileDao().upsert(
                UserProfileEntity(
                    id = "kids1",
                    name = "Kids",
                    isKidsProfile = true,
                    allowedGroupsJson = """["Cartoons"]""",
                    createdAtEpochMs = 1_000L,
                ),
            )
            assertTrue(repoA.syncNow(configOverride = cfg, smbConfigOverride = smbCfg, deviceId = "dev-a", localParentalProtected = true) is UserSyncResult.Success)
            val writesAfterInitial = transport.writeCount.get()

            // Device B (peer) turns Kids Mode off and uploads.
            now = 20_000L
            dbB.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default", pinHash = "admin_hash", createdAtEpochMs = 1_000L))
            dbB.userProfileDao().upsert(
                UserProfileEntity(
                    id = "kids1",
                    name = "Kids",
                    isKidsProfile = false,
                    allowedGroupsJson = null,
                    createdAtEpochMs = 1_000L,
                ),
            )
            repoB.recordProfileChange("kids1", deleted = false, timestampMs = now)
            assertTrue(repoB.syncNow(configOverride = cfg, smbConfigOverride = smbCfg, deviceId = "dev-b", localParentalProtected = false) is UserSyncResult.Success)
            val writesBeforeBlockedSync = transport.writeCount.get()

            // Device A syncs without approval -> must pause with ParentalConfirmationRequired and NOT write remote or weaken DB.
            now = 30_000L
            val blocked = repoA.syncNow(
                configOverride = cfg,
                smbConfigOverride = smbCfg,
                deviceId = "dev-a",
                localParentalProtected = true,
                allowParentalRelaxations = false,
            )
            assertTrue("Expected ParentalConfirmationRequired, got $blocked", blocked is UserSyncResult.ParentalConfirmationRequired)
            blocked as UserSyncResult.ParentalConfirmationRequired
            assertTrue(blocked.relaxations.any { it.profileId == "kids1" && it.kind == SyncParentalRelaxationKind.TURN_OFF_KIDS_MODE })
            assertEquals("Blocked sync must not upload", writesBeforeBlockedSync, transport.writeCount.get())
            assertTrue("Local Kids profile must remain protected", dbA.userProfileDao().getById("kids1")!!.isKidsProfile)
            assertTrue(writesBeforeBlockedSync > writesAfterInitial)

            // Defense-in-depth: direct applyMergedPayload without approval also preserves local Kids restriction.
            repoA.applyMergedPayload(
                merged = blocked.mergedPayload,
                localParentalProtected = true,
                allowParentalRelaxations = false,
            )
            assertTrue(dbA.userProfileDao().getById("kids1")!!.isKidsProfile)
            assertEquals("""["Cartoons"]""", dbA.userProfileDao().getById("kids1")!!.allowedGroupsJson)

            // Approval without the matching review must leave the local and remote copies untouched.
            val repeated = repoA.syncNow(
                configOverride = cfg, smbConfigOverride = smbCfg, deviceId = "dev-a",
                localParentalProtected = true, allowParentalRelaxations = true,
            ) as UserSyncResult.ParentalConfirmationRequired
            assertTrue(repeated.reviewId != blocked.reviewId)
            assertEquals(writesBeforeBlockedSync, transport.writeCount.get())
            assertTrue(dbA.userProfileDao().getById("kids1")!!.isKidsProfile)

            // Explicit approval applies the change.
            val approved = repoA.syncNow(
                configOverride = cfg,
                smbConfigOverride = smbCfg,
                deviceId = "dev-a",
                localParentalProtected = true,
                allowParentalRelaxations = true,
                displayedReviewId = repeated.reviewId,
            )
            assertTrue(approved is UserSyncResult.Success)
            assertFalse(dbA.userProfileDao().getById("kids1")!!.isKidsProfile)
        } finally {
            SmbRecordingStorage.testTransportOverride = null
            dbA.close()
            dbB.close()
        }
    }

    // ==================== M28: Backup codec round-trips groupings, guide searches, score alerts ====================

    @Test
    fun m28_configBackupCodecRoundTripsGroupingsGuideSearchesAndScoreAlerts() {
        val raw = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
            channelGroupings = mapOf("default" to mapOf("ch2" to "ch1", "ch3" to "ch3")),
            guideSearches = mapOf(
                "default" to listOf(
                    BackupSavedGuideSearch(
                        name = "Texans",
                        query = "Texans",
                        category = "Sports",
                        time = "WEEKENDS",
                        excludeRecorded = true,
                    ),
                ),
            ),
            scoreAlertsEnabled = true,
            scoreAlertsSpoilerSafe = true,
        )
        val decoded = ConfigBackupCodec.decodeJson(raw)
        assertEquals(mapOf("default" to mapOf("ch2" to "ch1", "ch3" to "ch3")), decoded.channelGroupings)
        assertEquals(1, decoded.guideSearches["default"]?.size)
        assertEquals("Texans", decoded.guideSearches["default"]?.first()?.name)
        assertEquals("WEEKENDS", decoded.guideSearches["default"]?.first()?.time)
        assertEquals(true, decoded.guideSearches["default"]?.first()?.excludeRecorded)
        assertEquals(true, decoded.scoreAlertsEnabled)
        assertEquals(true, decoded.scoreAlertsSpoilerSafe)
    }

    // ==================== M29 & M30: Batched restore timestamps & favorite reorder sync ====================

    @Test
    fun m29_recordRestoreCommitBatchClearsTombstonesAndStampsMonotonicTimestamps() = runBlocking {
        val db = newInMemoryDb()
        try {
            val prefs = InMemoryPreferencesStore()
            var now = 5_000L
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), ioDispatcher = Dispatchers.Unconfined, nowMs = { now })

            // Simulate prior deletions stamped at 5_000 ms.
            repo.recordProfileChange("p1", deleted = true, timestampMs = 5_000L)
            repo.recordFavoriteChange("p1", "ch1", deleted = true, timestampMs = 5_000L)
            repo.recordChannelPrefDeleted("ch2", timestampMs = 5_000L)

            // Restore commit batch at 6_000 ms must clear tombstones and stamp newer updatedAt.
            now = 6_000L
            repo.recordRestoreCommitBatch(
                profileIds = listOf("p1"),
                favorites = listOf("p1" to "ch1"),
                channelPrefIds = listOf("ch2"),
                resetChannelPrefIds = listOf("ch3"),
                groupPrefKeys = listOf("Sports"),
                timestampMs = now,
            )
            val state = repo.loadTombstones()
            assertFalse("p1" in state.profileTombstones)
            assertEquals(6_000L, state.profileUpdatedAt["p1"])
            val favKey = "p1\u0000ch1"
            assertFalse(favKey in state.favoriteTombstones)
            assertEquals(6_000L, state.favoriteUpdatedAt[favKey])
            assertFalse("ch2" in state.channelPrefTombstones)
            assertEquals(6_000L, state.channelPrefUpdatedAt["ch2"])
            assertEquals(6_000L, state.channelPrefTombstones["ch3"])
            assertEquals(6_000L, state.groupPrefUpdatedAt["Sports"])
        } finally {
            db.close()
        }
    }

    @Test
    fun m30_recordFavoritesChangedPreservesUpwardFavoriteReorderAcrossSync() = runBlocking {
        val db = newInMemoryDb()
        try {
            val prefs = InMemoryPreferencesStore()
            val repo = UserSyncRepository(db, prefs, InMemorySecretStore(), ioDispatcher = Dispatchers.Unconfined, nowMs = { 2_000L })

            // Initial remote snapshot had X=0, Y=1, Z=2 at ts=1000.
            val remote = UserSyncPayload(
                exportedAtEpochMs = 1_000L,
                deviceId = "peer",
                favorites = listOf(
                    SyncedFavorite(profileId = "default", channelId = "chX", addedEpochSec = 10, sortOrder = 0, updatedAtEpochMs = 1_000L),
                    SyncedFavorite(profileId = "default", channelId = "chY", addedEpochSec = 20, sortOrder = 1, updatedAtEpochMs = 1_000L),
                    SyncedFavorite(profileId = "default", channelId = "chZ", addedEpochSec = 30, sortOrder = 2, updatedAtEpochMs = 1_000L),
                ),
            )
            repo.applyMergedPayload(remote)

            // User moves Z up -> X=0, Z=1, Y=2; both Z and displaced Y are recorded in one batch.
            db.favoriteDao().upsertAll(
                listOf(
                    FavoriteChannelEntity("chX", addedEpochSec = 10, sortOrder = 0, profileId = "default"),
                    FavoriteChannelEntity("chZ", addedEpochSec = 30, sortOrder = 1, profileId = "default"),
                    FavoriteChannelEntity("chY", addedEpochSec = 20, sortOrder = 2, profileId = "default"),
                ),
            )
            repo.recordFavoritesChanged("default", listOf("chZ", "chY"), deleted = false, timestampMs = 2_000L)

            val local = repo.exportLocalPayload(deviceId = "local", exportedAtMs = 2_000L)
            val merged = UserSyncRepository.mergeSyncPayloads(local, remote)
            val byId = merged.favorites.associateBy { it.channelId }
            assertNotNull(byId["chZ"])
            assertEquals(0, byId["chX"]!!.sortOrder)
            assertEquals(1, byId["chZ"]!!.sortOrder)
            assertEquals(2, byId["chY"]!!.sortOrder)
        } finally {
            db.close()
        }
    }
}
