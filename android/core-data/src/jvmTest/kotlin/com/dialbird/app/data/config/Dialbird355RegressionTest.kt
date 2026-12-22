package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbIndexSession
import com.dialbird.app.recording.SmbPlatformTransport
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.SmbTextReadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Dialbird355RegressionTest {
    @Test
    fun localProfileDeletionWinsAgainstInFlightSnapshot() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val repo = UserSyncRepository(db, InMemoryPreferencesStore(), InMemorySecretStore(), nowMs = { 3000L })
            val id = "audit-household"
            db.userProfileDao().upsert(UserProfileEntity(id = id, name = "Guest", createdAtEpochMs = 100L))
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-1", profileId = id, addedEpochSec = 100L))
            val snapshot = repo.exportLocalPayload("A", 1000L)
            db.userProfileDao().deleteById(id)
            db.favoriteDao().deleteAll(id)
            repo.recordProfileChange(id, deleted = true, timestampMs = 2000L)
            repo.applyMergedPayload(snapshot, preSyncLocal = snapshot, snapshotTimestampMs = 1000L)
            val exported = repo.exportLocalPayload("A", 3000L).profiles.single { it.id == id }
            assertTrue(exported.deleted, "Next export resurrected an active profile")
            assertNull(db.userProfileDao().getById(id))
            assertTrue(db.favoriteDao().getAllAcrossProfiles().none { it.profileId == id })
        } finally {
            db.close()
        }
    }

    private fun program(start: Long, id: Long = 0L, catchupId: String = "") = EpgProgramEntity(
        id = id,
        sourceId = "probe",
        tvgIdLower = "station",
        startEpochSec = start,
        endEpochSec = start + 60,
        title = "Show",
        feedKey = 7L,
        catchupId = catchupId,
    )

    private fun resolve(program: EpgProgramEntity) = CatchupTemplateEngine.applyCatchupTemplate(
        template = "archive/{catchup-id}",
        startSec = program.startEpochSec,
        endSec = program.endEpochSec,
        durationSec = 60,
        durationMin = 1,
        nowSec = 10_000_000L,
        tz = TimeZone.UTC,
        catchupId = CatchupTemplateEngine.resolveProgrammeCatchupId(program).orEmpty(),
    )

    @Test
    fun restartWithUnchangedGuideRetainsReplayId() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-m02-reopen").toFile()
        val dbFile = File(dir, "dialbird.db")
        try {
            val db1 = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                db1.epgProgramDao().insertBatch(listOf(program(1200L, catchupId = "item")))
            } finally {
                db1.close()
            }
            // Simulate process restart + HTTP 304 (memory cache completely empty).
            CatchupTemplateEngine.clearProgrammeCatchupIds()
            val db2 = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                val loaded = db2.epgProgramDao().getProgramsForSourceChannelInWindow("probe", "station", 0L, 5_000L).single()
                assertTrue(loaded.id > 0L)
                assertEquals("archive/item", resolve(loaded))
            } finally {
                db2.close()
            }
        } finally {
            CatchupTemplateEngine.clearProgrammeCatchupIds()
            dir.deleteRecursively()
        }
    }

    @Test
    fun allImportedReplayIdsRemainResolvable() {
        try {
            val ids = (1..25_001).associate { "station|${it * 60L}" to "item$it" }
            CatchupTemplateEngine.publishProgrammeIds("probe", mapOf(7L to ids))
            assertEquals("archive/item25001", resolve(program(25_001 * 60L)))
            assertEquals("archive/item1", resolve(program(60L)))
        } finally {
            CatchupTemplateEngine.clearProgrammeCatchupIds()
        }
    }

    @Test
    fun requiredCatchupIdMissingRefusesBrokenArchiveUrl() {
        val ch = ChannelEntity(
            channelId = "ch1",
            sourceId = "src1",
            streamRef = "https://example.invalid/live.ts",
            tvgId = "station",
            tvgIdLower = "station",
            title = "Station",
            hasCatchup = true,
            catchupType = "default",
            catchupDays = 3,
            catchupSource = "https://example.invalid/archive/{catchup-id}.ts",
        )
        val prog = EpgProgramEntity(
            id = 42L,
            sourceId = "src1",
            tvgIdLower = "station",
            startEpochSec = 1_000L,
            endEpochSec = 4_600L,
            title = "News",
            catchupId = "",
        )
        CatchupTemplateEngine.clearProgrammeCatchupIds()
        val resolved = StreamUrlResolver.resolveCatchupPlaybackAtDnsIndex(
            channel = ch,
            program = prog,
            source = PlaylistSourceEntity(
                id = "src1",
                name = "S1",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            ),
            secrets = SourceSecrets(),
            nowEpochSec = 5_000L,
        )
        assertNull(resolved, "Missing required {catchup-id} must not emit broken archive/ URL")
    }

    @Test
    fun concurrentSmbUserSyncSerializesUnderExclusiveLock() = runBlocking {
        val lock = ReentrantLock()
        val files = HashMap<String, String>()
        val lockCalls = AtomicInteger(0)
        val activeInLock = AtomicInteger(0)
        val overlapObserved = AtomicBoolean(false)
        val firstEntered = CountDownLatch(1)
        val secondAttempted = CountDownLatch(1)
        val nonSessionCalls = AtomicInteger(0)

        val transport = object : SmbPlatformTransport {
            override fun testConnection(config: SmbDvrConfig): SmbTestResult = SmbTestResult(ok = true)
            override fun deleteRecordingResult(config: SmbDvrConfig, relativePath: String): SmbDeleteResult = SmbDeleteResult.Deleted
            override fun recordingSizeResult(config: SmbDvrConfig, relativePath: String): SmbSizeResult = SmbSizeResult.NotFound
            override fun writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String): Boolean {
                nonSessionCalls.incrementAndGet()
                files[relativePath] = content
                return true
            }
            override fun readTextFileResult(config: SmbDvrConfig, relativePath: String, maxBytes: Int): SmbTextReadResult {
                nonSessionCalls.incrementAndGet()
                return files[relativePath]?.let { SmbTextReadResult.Found(it) } ?: SmbTextReadResult.NotFound
            }
            override fun withExclusiveIndexLockSession(
                config: SmbDvrConfig,
                lockRelativePath: String,
                maxAttempts: Int,
                block: (SmbIndexSession) -> Boolean,
            ): Boolean {
                val order = lockCalls.incrementAndGet()
                if (order == 2) secondAttempted.countDown()
                return lock.withLock {
                    if (activeInLock.incrementAndGet() > 1) overlapObserved.set(true)
                    firstEntered.countDown()
                    try {
                        if (order == 1) check(secondAttempted.await(10, TimeUnit.SECONDS)) { "B never tried to acquire the lock" }
                        val session = object : SmbIndexSession {
                            override fun readTextFileResult(cleanPath: String, maxBytes: Int): SmbTextReadResult =
                                files[cleanPath]?.let { SmbTextReadResult.Found(it) } ?: SmbTextReadResult.NotFound
                            override fun writeTextFileAtomic(cleanPath: String, content: String): Boolean {
                                files[cleanPath] = content
                                return true
                            }
                        }
                        block(session)
                    } finally {
                        activeInLock.decrementAndGet()
                    }
                }
            }
            override fun <T> withProcessShareLock(lockKey: String, fallback: (() -> T) -> T, block: () -> T): T = block()
        }

        val dbA = DialbirdDatabase.buildJvmInMemoryDatabase()
        val dbB = DialbirdDatabase.buildJvmInMemoryDatabase()
        SmbRecordingStorage.testTransportOverride = transport
        try {
            val smbCfg = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "dvr")
            val syncCfg = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.SMB_NAS,
                smbRelativePath = "DialbirdSync/sync.json",
                syncPassphrase = "strong-test-passphrase-1234",
            )
            dbA.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-A", profileId = UserProfileEntity.DEFAULT_ID, addedEpochSec = 100L))
            dbB.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch-B", profileId = UserProfileEntity.DEFAULT_ID, addedEpochSec = 200L))
            val repoA = UserSyncRepository(dbA, InMemoryPreferencesStore(), InMemorySecretStore(), nowMs = { 1000L })
            val repoB = UserSyncRepository(dbB, InMemoryPreferencesStore(), InMemorySecretStore(), nowMs = { 2000L })

            val jobA = async(Dispatchers.Default) { repoA.syncNow(configOverride = syncCfg, smbConfigOverride = smbCfg, deviceId = "A") }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val jobB = async(Dispatchers.Default) { repoB.syncNow(configOverride = syncCfg, smbConfigOverride = smbCfg, deviceId = "B") }

            val resA = jobA.await()
            val resB = jobB.await()
            assertTrue(resA is UserSyncResult.Success, "Sync A failed: $resA")
            assertTrue(resB is UserSyncResult.Success, "Sync B failed: $resB")
            assertFalse(overlapObserved.get(), "Exclusive SMB lock must prevent overlapping read-merge-write")
            assertEquals(2, lockCalls.get())
            assertEquals(0, nonSessionCalls.get(), "No read or write may bypass the exclusive SMB session")
            val finalFavs = (resB as UserSyncResult.Success).mergedPayload.favorites.filterNot { it.deleted }.map { it.channelId }.toSet()
            assertTrue("ch-A" in finalFavs && "ch-B" in finalFavs, "Both devices' edits must survive: $finalFavs")
        } finally {
            SmbRecordingStorage.testTransportOverride = null
            dbA.close()
            dbB.close()
        }
    }
}
