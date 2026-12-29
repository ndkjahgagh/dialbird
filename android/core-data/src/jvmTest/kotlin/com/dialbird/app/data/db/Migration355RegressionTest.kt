package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.ConfigBackupCodec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Migration355RegressionTest {
    @Test
    fun caseDistinctSourceSurvivesLegacyCleanup() = runBlocking {
        val id = "studio__STAGINGlive"
        assertFalse(ConfigBackupCodec.isReservedSourceId(id))
        val schema = resolveSchemaFile(12).readText()
        val entities = Json.parseToJsonElement(schema).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
        val dir = Files.createTempDirectory("dialbird-mig-355-12-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            val tables = listOf("playlist_sources", "channels", "epg_programs")
            createSchemaDatabase(dbFile, 12) { conn ->
                for (name in tables) {
                    val e = entities.first { it.jsonObject["tableName"]!!.jsonPrimitive.content == name }.jsonObject
                    val fields = e["fields"]!!.jsonArray.map { it.jsonObject }
                    val columns = fields.map { it["columnName"]!!.jsonPrimitive.content }
                    val values = fields.mapIndexed { i, f ->
                        when {
                            columns[i] == "sourceId" || (name == "playlist_sources" && columns[i] == "id") -> "'$id'"
                            columns[i] == "channelId" -> "'channel1'"
                            f["affinity"]!!.jsonPrimitive.content == "TEXT" -> "'demo'"
                            else -> "1"
                        }
                    }
                    conn.execSQL("INSERT INTO $name (${columns.joinToString()}) VALUES (${values.joinToString()})")
                }
                // Also seed genuine orphan lowercase staging rows that SHOULD be cleaned up.
                val chEntity = entities.first { it.jsonObject["tableName"]!!.jsonPrimitive.content == "channels" }.jsonObject
                val chFields = chEntity["fields"]!!.jsonArray.map { it.jsonObject }
                val chCols = chFields.map { it["columnName"]!!.jsonPrimitive.content }
                val chOrphanVals = chFields.mapIndexed { i, f ->
                    when {
                        chCols[i] == "sourceId" -> "'orphan__staging'"
                        chCols[i] == "channelId" -> "'__stg__ch1'"
                        f["affinity"]!!.jsonPrimitive.content == "TEXT" -> "'demo'"
                        else -> "1"
                    }
                }
                conn.execSQL("INSERT INTO channels (${chCols.joinToString()}) VALUES (${chOrphanVals.joinToString()})")
                val epgEntity = entities.first { it.jsonObject["tableName"]!!.jsonPrimitive.content == "epg_programs" }.jsonObject
                val epgFields = epgEntity["fields"]!!.jsonArray.map { it.jsonObject }
                val epgCols = epgFields.map { it["columnName"]!!.jsonPrimitive.content }
                val epgOrphanVals = epgFields.mapIndexed { i, f ->
                    when {
                        epgCols[i] == "sourceId" -> "'orphan__staging'"
                        epgCols[i] == "id" -> "2"
                        f["affinity"]!!.jsonPrimitive.content == "TEXT" -> "'demo'"
                        else -> "1"
                    }
                }
                conn.execSQL("INSERT INTO epg_programs (${epgCols.joinToString()}) VALUES (${epgOrphanVals.joinToString()})")
                val preCounts = tables.map { name ->
                    conn.prepare("SELECT COUNT(*) FROM $name").use { it.step(); it.getLong(0) }
                }
                assertEquals(listOf(1L, 2L, 2L), preCounts)
            }

            // Open via Room so MIGRATION_12_13..latest and full schema identity validation execute.
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                val integrity = DialbirdDatabase.runIntegrityQuickCheck(db)
                assertTrue(integrity.ok, "Integrity check failed: ${integrity.messages}")
                val postCounts = mutableListOf<Long>()
                db.useReaderConnection { conn ->
                    for (name in tables) {
                        conn.usePrepared("SELECT COUNT(*) FROM $name") { stmt ->
                            stmt.step()
                            postCounts += stmt.getLong(0)
                        }
                    }
                }
                assertEquals(listOf(1L, 1L, 1L), postCounts, "Live mixed-case source survives while genuine orphan staging rows are cleaned")
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migration13To14AddsCatchupIdIndexAndClearsValidators() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-355-13-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 13) { conn ->
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, " +
                        "lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, " +
                        "playlistLastModified, epgEtag, epgLastModified, serverTimezone) " +
                        "VALUES ('s1', 'S1', 'M3U_PLAYLIST', 'RAW_PROVIDER_SMART_FILTER', 0, 1, 1, 0, '', 0, 1, 0, 0, 0, '', '', '', 'etag-old', 'lm-old', '')",
                )
                conn.execSQL(
                    "INSERT INTO extra_epg_sources (id, name, epgUrl, enabled, etag, lastSyncEpochSec, programCount, lastError) " +
                        "VALUES ('e1', 'E1', 'https://example.invalid/epg.xml', 1, 'extra-etag', 0, 0, NULL)",
                )
            }

            // Open via Room so MIGRATION_13_14..latest and Room schema validation execute.
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                val integrity = DialbirdDatabase.runIntegrityQuickCheck(db)
                assertTrue(integrity.ok, "Integrity check failed: ${integrity.messages}")
                var hasCatchupCol = false
                var hasFeedHorizonIndex = false
                db.useReaderConnection { conn ->
                    conn.usePrepared("PRAGMA table_info(`epg_programs`)") { stmt ->
                        while (stmt.step()) {
                            if (stmt.getText(1) == "catchupId") hasCatchupCol = true
                        }
                    }
                    conn.usePrepared("PRAGMA index_list(`epg_programs`)") { stmt ->
                        while (stmt.step()) {
                            if (stmt.getText(1) == "index_epg_programs_sourceId_feedKey_startEpochSec_endEpochSec") {
                                hasFeedHorizonIndex = true
                            }
                        }
                    }
                }
                assertTrue(hasCatchupCol)
                assertTrue(hasFeedHorizonIndex)
                assertEquals("", db.playlistSourceDao().getById("s1")?.epgEtag)
                assertEquals("", db.extraEpgSourceDao().getById("e1")?.etag)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
