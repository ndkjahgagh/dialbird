package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import com.dialbird.app.recording.Recording
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DialbirdDatabaseJvmTest {
    @Test
    fun bundledDriverOpensV10InWalModeWithFts4AndWriteTransactions() = runTest {
        val tempDir = Files.createTempDirectory("dialbird-jvm-db-").toFile()
        val dbFile = tempDir.resolve("dialbird.db")
        val db = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            var journalMode = ""
            val tables = mutableSetOf<String>()
            db.useReaderConnection { conn ->
                conn.usePrepared("PRAGMA journal_mode") { stmt ->
                    if (stmt.step()) journalMode = stmt.getText(0).lowercase()
                }
                conn.usePrepared("SELECT name FROM sqlite_master WHERE type='table'") { stmt ->
                    while (stmt.step()) tables += stmt.getText(0)
                }
            }
            assertEquals("wal", journalMode)
            assertTrue("channels" in tables)
            assertTrue("channels_fts" in tables)
            assertTrue("epg_programs" in tables)
            assertTrue("epg_programs_fts" in tables)
            assertTrue("recordings" in tables)
            assertTrue("auto_dvr_rules" in tables)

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
            DialbirdDatabase.runWalMaintenance(db, truncate = false)
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
