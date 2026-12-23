package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class DialbirdDatabaseMigration17To18Test {
    private fun withMigratedDatabase(block: suspend (DialbirdDatabase) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-17-18-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 17) { connection ->
                connection.execSQL(
                    "INSERT INTO playback_progress (itemKey, itemType, itemId, title, channelId, positionMs, durationMs, " +
                        "updatedAtEpochMs, partIndex, partPositionMs, profileId) VALUES " +
                        "('catchup:ch1:1000', 'catchup', 'ch1:1000', 'Late Film', 'ch1', 600000, 3600000, 5, 0, 600000, 'default'), " +
                        "('catchup:ch1:1000', 'catchup', 'ch1:1000', 'Late Film', 'ch1', 700000, 3600000, 6, 0, 700000, 'kids'), " +
                        "('recording:r1', 'recording', 'r1', 'Saved show', 'ch1', 800000, 3600000, 7, 2, 1000, 'default')",
                )
            }
            // Room compares every table with the entities here, so a mismatch fails the open.
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                block(db)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migrationKeepsEveryPositionAndLeavesTheRatingBlank() = withMigratedDatabase { db ->
        var version = 0
        db.useReaderConnection { connection ->
            connection.usePrepared("PRAGMA user_version") { if (it.step()) version = it.getInt(0) }
        }
        assertEquals(18, version)
        val dao = db.playbackProgressDao()
        assertEquals(3, dao.getAllAcrossProfiles().size)
        val recording = assertNotNull(dao.getByKey("recording:r1"))
        assertEquals(PlaybackProgressEntity("recording:r1", "recording", "r1", "Saved show", "ch1", 800_000L, 3_600_000L, 7L, 2, 1_000L), recording)
        assertEquals(700_000L, dao.getByKey("catchup:ch1:1000", "kids")?.positionMs)
        assertEquals("", dao.getByKey("catchup:ch1:1000", "kids")?.contentRating)
    }

    @Test
    fun fillingARatingKeepsThePositionAndNeverReplacesAKnownOne() = withMigratedDatabase { db ->
        val dao = db.playbackProgressDao()
        assertEquals(setOf("default", "kids"), dao.observeUnratedCatchup().first().map { it.profileId }.toSet())
        dao.fillContentRating("catchup:ch1:1000", "TV-MA")
        dao.fillContentRating("catchup:ch1:1000", "TV-G")
        for ((profile, position, updated) in listOf(Triple("default", 600_000L, 5L), Triple("kids", 700_000L, 6L))) {
            val row = assertNotNull(dao.getByKey("catchup:ch1:1000", profile))
            assertEquals("TV-MA", row.contentRating)
            assertEquals(position, row.positionMs)
            assertEquals(updated, row.updatedAtEpochMs)
        }
        assertEquals(emptyList(), dao.observeUnratedCatchup().first())
    }
}
