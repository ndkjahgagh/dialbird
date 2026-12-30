package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import com.dialbird.app.recording.Recording
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DialbirdDatabaseJvmTest {
    @Test
    fun bundledDriverOpensCurrentSchemaInWalModeWithFts4AndWriteTransactions() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-jvm-db-").toFile()
        val dbFile = tempDir.resolve("dialbird.db")
        val db = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            var journalMode = ""
            var userVersion = 0
            val tables = mutableSetOf<String>()
            db.useReaderConnection { conn ->
                conn.usePrepared("PRAGMA journal_mode") { stmt ->
                    if (stmt.step()) journalMode = stmt.getText(0).lowercase()
                }
                conn.usePrepared("PRAGMA user_version") { stmt ->
                    if (stmt.step()) userVersion = stmt.getInt(0)
                }
                conn.usePrepared("SELECT name FROM sqlite_master WHERE type='table'") { stmt ->
                    while (stmt.step()) tables += stmt.getText(0)
                }
            }
            assertEquals("wal", journalMode)
            assertEquals(23, userVersion)
            assertTrue("channels" in tables)
            assertTrue("channels_fts" in tables)
            assertTrue("epg_programs" in tables)
            assertTrue("epg_programs_fts" in tables)
            assertTrue("recordings" in tables)
            assertTrue("auto_dvr_rules" in tables)
            assertTrue("sync_apply_checkpoint" in tables)
            assertTrue("dispatcharr_pending_bookings" in tables)
            assertTrue("local_media_roots" in tables)
            assertTrue("local_media_assets" in tables)
            assertTrue("local_media_editions" in tables)
            assertTrue("local_media_tracks" in tables)
            assertTrue("local_media_progress" in tables)
            assertTrue("work_copy_grouping_overrides" in tables)

            val source = PlaylistSourceEntity(
                id = "src-1",
                name = "Test Source",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                maxConnections = 2,
            )
            val rec = Recording(
                id = "rec-1",
                channelId = "ch-1",
                sourceId = "src-1",
                channelTitle = "News",
                groupKey = "news",
                feedKey = "feed-1",
                title = "Evening Report",
                startMs = 1_000L,
                endMs = 2_000L,
                status = Recording.SCHEDULED,
                detail = "Queued",
            )
            db.runInWriteTransaction {
                db.playlistSourceDao().upsert(source)
                db.recordingDao().upsert(rec)
            }
            assertEquals("Test Source", db.playlistSourceDao().getById("src-1")?.name)
            assertEquals("Evening Report", db.recordingDao().find("rec-1")?.title)
            DialbirdDatabase.runWalMaintenance(db, truncate = true)
            assertTrue(DialbirdDatabase.runIntegrityQuickCheck(db).ok)
            assertEquals("Test Source", db.playlistSourceDao().getById("src-1")?.name)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun integrityQuickCheckReturnsFalseOnCorruptedDatabasePages() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-jvm-corrupt-").toFile()
        val dbFile = tempDir.resolve("corrupt.db")
        val initialDb = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            initialDb.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "s-corrupt",
                    name = "Corrupt Test",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                ),
            )
            initialDb.epgProgramDao().insertBatch(
                (1..200).map { i ->
                    EpgProgramEntity(
                        sourceId = "s-corrupt",
                        tvgIdLower = "ch-$i",
                        startEpochSec = 1000L + i * 60L,
                        endEpochSec = 1060L + i * 60L,
                        title = "Program payload number $i with enough text to span multiple pages",
                    )
                },
            )
            DialbirdDatabase.runWalMaintenance(initialDb, truncate = true)
        } finally {
            initialDb.close()
        }

        // Corrupt interior B-tree pages (beyond the 100-byte SQLite header) so SQLite opens the file
        // but PRAGMA quick_check detects structural corruption.
        val raw = dbFile.readBytes()
        assertTrue(raw.size >= 8192, "Expected multi-page DB, got ${raw.size} bytes")
        for (i in 4096 until minOf(raw.size, 8192)) {
            raw[i] = (raw[i].toInt() xor 0xA5).toByte()
        }
        dbFile.writeBytes(raw)
        File(dbFile.parentFile, "${dbFile.name}-wal").delete()
        File(dbFile.parentFile, "${dbFile.name}-shm").delete()

        val corruptDb = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            assertFalse(DialbirdDatabase.runIntegrityQuickCheck(corruptDb).ok)
        } finally {
            corruptDb.close()
            tempDir.deleteRecursively()
        }
    }
}
