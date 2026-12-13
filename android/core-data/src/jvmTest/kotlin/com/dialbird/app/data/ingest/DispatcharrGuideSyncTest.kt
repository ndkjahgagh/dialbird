package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DispatcharrGuideSyncTest {
    @Test
    fun lateGuideResultCannotRestoreAnObsoleteTunerLimit(): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-guide-budget-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(dir, "test.db"))
        try {
            val dao = db.playlistSourceDao()
            val old = PlaylistSourceEntity(
                id = "tv", name = "Server", sourceType = "DISPATCHARR",
                classificationMode = "CURATED_PASSTHROUGH", maxConnections = 2,
                providerConnectionLimit = 2, playlistEtag = "lineup",
            )
            dao.upsert(old)
            val migrated = old.withDispatcharrConnectionPolicy { SourceSecrets(dispatcharrUrl = "http://tv.local") }
            dao.clearVerifiedLimit(old.id, migrated.maxConnections)
            dao.updateGuideMeta(old.id, 123L, 201, 8000, "", "guide", "today")
            val row = assertNotNull(dao.getById(old.id))
            assertEquals(DispatcharrConnectionBudget.SERVER_MANAGED, row.maxConnections)
            assertEquals(null, row.providerConnectionLimit)
            assertEquals("lineup", row.playlistEtag)
            assertEquals("guide", row.epgEtag)
            assertEquals(8000, row.lastSyncEpgCount)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
