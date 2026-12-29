package com.dialbird.app.data.db

import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DialbirdDatabaseMigration20To21Test {
    @Test
    fun upgradingPreservesRecordingsAndDoesNotAssignOldDismissalsToNewRules() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-20-21-").toFile()
        val file = dir.resolve("recordings.db")
        try {
            createSchemaDatabase(file, 20) { connection ->
                connection.execSQL(
                    """INSERT INTO recordings
                       (id, channelId, sourceId, channelTitle, groupKey, feedKey, title, startMs, endMs,
                        status, detail, prePaddingMinutes, postPaddingMinutes, smbRelativePath, contentRating)
                       VALUES
                       ('saved', 'c', 's', 'Channel', 'group', 'feed', 'Final', 1000, 2000,
                        'Saved', '', 3, 7, 'Sports/Final.ts', 'TV-PG'),
                       ('old', 'c', 's', 'Channel', 'group', 'feed', 'Replay', 3000, 4000,
                        'Dismissed', '', 0, 0, NULL, '')""",
                )
            }
            val migrated = DialbirdDatabase.buildJvmDatabase(file)
            try {
                val dao = migrated.recordingDao()
                val saved = dao.getAll().single()
                assertEquals("saved", saved.id)
                assertEquals("Sports/Final.ts", saved.smbRelativePath)
                assertEquals("TV-PG", saved.contentRating)
                assertEquals(3, saved.prePaddingMinutes)
                assertEquals(7, saved.postPaddingMinutes)
                assertNull(saved.autoRuleId)
                val legacy = assertNotNull(dao.find("old"))
                assertNull(legacy.autoRuleId)
                assertEquals(0, dao.deleteRuleDismissal("old", "sports"))
                dao.insert(legacy.copy(id = "new", startMs = 5000L, endMs = 6000L, autoRuleId = "sports"))
            } finally {
                migrated.close()
            }
            val reopened = DialbirdDatabase.buildJvmDatabase(file)
            try {
                val dao = reopened.recordingDao()
                assertEquals("sports", dao.find("new")?.autoRuleId)
                assertEquals(0, dao.deleteRuleDismissal("new", "other"))
                assertEquals(1, dao.deleteRuleDismissal("new", "sports"))
                assertEquals(setOf("saved", "old"), dao.getAllIncludingDismissed().map { it.id }.toSet())
            } finally {
                reopened.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
