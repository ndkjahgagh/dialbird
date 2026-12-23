package com.dialbird.app.data.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dialbird.app.data.ingest.XmltvStreamParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.Buffer
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationV16Test {
    @Test
    fun migration15To16AddsColumnsDropsRedundantIndexAndClearsValidators() {
        val schema15 = File("schemas/com.dialbird.app.data.db.DialbirdDatabase/15.json").readText()
        val entities = Json.parseToJsonElement(schema15).jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray
        val driver = BundledSQLiteDriver()
        driver.open(":memory:").use { db ->
            val tables = listOf(
                "playlist_sources",
                "extra_epg_sources",
                "epg_programs",
                "epg_programs_staging",
                "channel_prefs",
                "vod_downloads",
                "auto_dvr_rules",
            )
            for (name in tables) {
                val e = entities.first { it.jsonObject["tableName"]!!.jsonPrimitive.content == name }.jsonObject
                db.execSQL(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", name))
                e["indices"]?.jsonArray?.forEach { idxObj ->
                    val sql = idxObj.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", name)
                    db.execSQL(sql)
                }
            }
            db.execSQL(
                "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                    "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, " +
                    "lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, " +
                    "playlistLastModified, epgEtag, epgLastModified, serverTimezone) " +
                    "VALUES ('s1', 'S1', 'M3U_PLAYLIST', 'RAW_PROVIDER_SMART_FILTER', 0, 1, 1, 0, '', 0, 1, 0, 0, 0, '', '', '', 'etag-15', 'lm-15', '')",
            )
            db.execSQL(
                "INSERT INTO extra_epg_sources (id, name, epgUrl, enabled, etag, lastSyncEpochSec, programCount, lastError) " +
                    "VALUES ('e1', 'E1', 'https://example.invalid/epg.xml', 1, 'extra-15', 0, 0, NULL)",
            )

            // Confirm redundant index existed in v15 before migration.
            fun indexNames(): Set<String> = buildSet {
                db.prepare("PRAGMA index_list(`epg_programs`)").use { stmt ->
                    while (stmt.step()) add(stmt.getText(1))
                }
            }
            assertTrue("index_epg_programs_sourceId" in indexNames())

            DialbirdDatabase.MIGRATION_15_16.migrate(db)

            fun columnsOf(table: String): Set<String> = buildSet {
                db.prepare("PRAGMA table_info(`$table`)").use { stmt ->
                    while (stmt.step()) add(stmt.getText(1))
                }
            }
            val epgCols = columnsOf("epg_programs")
            val stgCols = columnsOf("epg_programs_staging")
            for (col in listOf("contentRating", "isPreviouslyShown", "isPremiere", "originalAirDate")) {
                assertTrue(col in epgCols, "Missing $col in epg_programs")
                assertTrue(col in stgCols, "Missing $col in epg_programs_staging")
            }
            assertTrue("backupChannelIdsJson" in columnsOf("channel_prefs"))
            val dlCols = columnsOf("vod_downloads")
            assertTrue("localPosterPath" in dlCols)
            assertTrue("localBackdropPath" in dlCols)
            val ruleCols = columnsOf("auto_dvr_rules")
            for (col in listOf("newOnly", "recurrenceRule", "recurrenceStartMinutes", "recurrenceDurationMinutes")) {
                assertTrue(col in ruleCols, "Missing $col in auto_dvr_rules")
            }

            // P136: redundant sourceId-only index dropped, covering feedKey index retained.
            val afterIndexes = indexNames()
            assertFalse("index_epg_programs_sourceId" in afterIndexes)
            assertTrue("index_epg_programs_sourceId_feedKey_startEpochSec_endEpochSec" in afterIndexes)

            val clearedEtag = db.prepare("SELECT epgEtag FROM playlist_sources WHERE id = 's1'").use { it.step(); it.getText(0) }
            val clearedExtra = db.prepare("SELECT etag FROM extra_epg_sources WHERE id = 'e1'").use { it.step(); it.getText(0) }
            assertEquals("", clearedEtag)
            assertEquals("", clearedExtra)
        }
    }

    @Test
    fun xmltvParsesRatingPreviouslyShownPremiereAndDate() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="ch1.us"><display-name>Channel One</display-name></channel>
              <programme start="20261218200000 +0000" stop="20261218210000 +0000" channel="ch1.us">
                <title>Drama Show</title>
                <date>20261218</date>
                <premiere>Series premiere</premiere>
                <rating system="BBFC"><value>15</value></rating>
                <rating system="VCHIP"><value>TV-14</value></rating>
              </programme>
              <programme start="20261218210000 +0000" stop="20261218220000 +0000" channel="ch1.us">
                <title>Old Episode</title>
                <date>2021</date>
                <previously-shown/>
                <rating system="MPAA"><value>PG-13</value></rating>
              </programme>
            </tv>
        """.trimIndent()
        val parsed = ArrayList<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().writeUtf8(xml),
            sourceId = "s1",
            activeTvgIdsLower = setOf("ch1.us"),
            windowStartEpochSec = 0L,
            windowEndEpochSec = Long.MAX_VALUE / 2,
            onBatch = { parsed.addAll(it) },
        )
        assertEquals(2, stats.programsKept)
        val first = parsed.first { it.title == "Drama Show" }
        assertEquals("TV-14", first.contentRating)
        assertTrue(first.isPremiere)
        assertFalse(first.isPreviouslyShown)
        assertEquals("", first.originalAirDate, "the reserved column stays empty")

        val second = parsed.first { it.title == "Old Episode" }
        assertEquals("PG-13", second.contentRating)
        assertFalse(second.isPremiere)
        assertTrue(second.isPreviouslyShown)
        assertEquals("", second.originalAirDate)
    }

    @Test
    fun channelPrefEffectiveBackupChannelIdsDedupsAndCapsAtThree() {
        val pref = ChannelPrefEntity(
            channelId = "ch-main",
            backupChannelId = "ch-b1",
            backupChannelIdsJson = """["ch-b1","ch-b2","ch-main","ch-b3","ch-b4"]""",
        )
        assertEquals(listOf("ch-b1", "ch-b2", "ch-b3"), pref.effectiveBackupChannelIds())
        assertFalse(pref.isDefault())
        assertTrue(ChannelPrefEntity(channelId = "ch-main").isDefault())
    }
}
