package com.dialbird.app.data.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.ConfigBackupCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class Migration355RegressionTest {
    @Test
    fun caseDistinctSourceSurvivesLegacyCleanup() {
        val id = "studio__STAGINGlive"
        assertFalse(ConfigBackupCodec.isReservedSourceId(id))
        val schema = File("schemas/com.dialbird.app.data.db.DialbirdDatabase/12.json").readText()
        val entities = Json.parseToJsonElement(schema).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
        val driver = BundledSQLiteDriver()
        driver.open(":memory:").use { db ->
            val tables = listOf("playlist_sources", "channels", "epg_programs")
            for (name in tables) {
                val e = entities.first { it.jsonObject["tableName"]!!.jsonPrimitive.content == name }.jsonObject
                db.execSQL(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", name))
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
                db.execSQL("INSERT INTO $name (${columns.joinToString()}) VALUES (${values.joinToString()})")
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
            db.execSQL("INSERT INTO channels (${chCols.joinToString()}) VALUES (${chOrphanVals.joinToString()})")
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
            db.execSQL("INSERT INTO epg_programs (${epgCols.joinToString()}) VALUES (${epgOrphanVals.joinToString()})")

            fun counts() = tables.map { name ->
                db.prepare("SELECT COUNT(*) FROM $name").use { it.step(); it.getLong(0) }
            }
            assertEquals(listOf(1L, 2L, 2L), counts())
            DialbirdDatabase.MIGRATION_12_13.migrate(db)
            assertEquals(listOf(1L, 1L, 1L), counts(), "Live mixed-case source survives while genuine orphan staging rows are cleaned")
        }
    }

    @Test
    fun migration13To14AddsCatchupIdIndexAndClearsValidators() {
        val schema13 = File("schemas/com.dialbird.app.data.db.DialbirdDatabase/13.json").readText()
        val entities = Json.parseToJsonElement(schema13).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
        val driver = BundledSQLiteDriver()
        driver.open(":memory:").use { db ->
            for (name in listOf("playlist_sources", "extra_epg_sources", "epg_programs", "epg_programs_staging")) {
                val e = entities.first { it.jsonObject["tableName"]!!.jsonPrimitive.content == name }.jsonObject
                db.execSQL(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", name))
            }
            db.execSQL(
                "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                    "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, " +
                    "lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, " +
                    "playlistLastModified, epgEtag, epgLastModified, serverTimezone) " +
                    "VALUES ('s1', 'S1', 'M3U_PLAYLIST', 'RAW_PROVIDER_SMART_FILTER', 0, 1, 1, 0, '', 0, 1, 0, 0, 0, '', '', '', 'etag-old', 'lm-old', '')",
            )
            db.execSQL(
                "INSERT INTO extra_epg_sources (id, name, epgUrl, enabled, etag, lastSyncEpochSec, programCount, lastError) " +
                    "VALUES ('e1', 'E1', 'https://example.invalid/epg.xml', 1, 'extra-etag', 0, 0, NULL)",
            )
            DialbirdDatabase.MIGRATION_13_14.migrate(db)

            var hasCatchupCol = false
            db.prepare("PRAGMA table_info(`epg_programs`)").use { stmt ->
                while (stmt.step()) {
                    if (stmt.getText(1) == "catchupId") hasCatchupCol = true
                }
            }
            assertEquals(true, hasCatchupCol)

            var hasFeedHorizonIndex = false
            db.prepare("PRAGMA index_list(`epg_programs`)").use { stmt ->
                while (stmt.step()) {
                    if (stmt.getText(1) == "index_epg_programs_sourceId_feedKey_startEpochSec_endEpochSec") {
                        hasFeedHorizonIndex = true
                    }
                }
            }
            assertEquals(true, hasFeedHorizonIndex)

            val clearedEtag = db.prepare("SELECT epgEtag FROM playlist_sources WHERE id = 's1'").use { it.step(); it.getText(0) }
            val clearedExtra = db.prepare("SELECT etag FROM extra_epg_sources WHERE id = 'e1'").use { it.step(); it.getText(0) }
            assertEquals("", clearedEtag)
            assertEquals("", clearedExtra)
        }
    }
}
