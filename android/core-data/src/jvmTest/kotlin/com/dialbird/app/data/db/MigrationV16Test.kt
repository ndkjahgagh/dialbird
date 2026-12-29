package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import androidx.sqlite.execSQL
import com.dialbird.app.data.ingest.XmltvStreamParser
import kotlinx.coroutines.runBlocking
import okio.Buffer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationV16Test {
    @Test
    fun migration15To16AddsColumnsDropsRedundantIndexAndClearsValidators() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-v16-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 15) { conn ->
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, " +
                        "lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, " +
                        "playlistLastModified, epgEtag, epgLastModified, serverTimezone) " +
                        "VALUES ('s1', 'S1', 'M3U_PLAYLIST', 'RAW_PROVIDER_SMART_FILTER', 0, 1, 1, 0, '', 0, 1, 0, 0, 0, '', '', '', 'etag-15', 'lm-15', '')",
                )
                conn.execSQL(
                    "INSERT INTO extra_epg_sources (id, name, epgUrl, enabled, etag, lastSyncEpochSec, programCount, lastError) " +
                        "VALUES ('e1', 'E1', 'https://example.invalid/epg.xml', 1, 'extra-15', 0, 0, NULL)",
                )
                val beforeIndexes = buildSet {
                    conn.prepare("PRAGMA index_list(`epg_programs`)").use { stmt ->
                        while (stmt.step()) add(stmt.getText(1))
                    }
                }
                assertTrue("index_epg_programs_sourceId" in beforeIndexes)
            }

            // Open via Room so MIGRATION_15_16..latest and Room schema identity validation execute.
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertTrue(DialbirdDatabase.runIntegrityQuickCheck(db).ok)
                val epgCols = mutableSetOf<String>()
                val stgCols = mutableSetOf<String>()
                val prefCols = mutableSetOf<String>()
                val dlCols = mutableSetOf<String>()
                val ruleCols = mutableSetOf<String>()
                val afterIndexes = mutableSetOf<String>()
                db.useReaderConnection { conn ->
                    suspend fun collectCols(table: String, dst: MutableSet<String>) {
                        conn.usePrepared("PRAGMA table_info(`$table`)") { stmt ->
                            while (stmt.step()) dst += stmt.getText(1)
                        }
                    }
                    collectCols("epg_programs", epgCols)
                    collectCols("epg_programs_staging", stgCols)
                    collectCols("channel_prefs", prefCols)
                    collectCols("vod_downloads", dlCols)
                    collectCols("auto_dvr_rules", ruleCols)
                    conn.usePrepared("PRAGMA index_list(`epg_programs`)") { stmt ->
                        while (stmt.step()) afterIndexes += stmt.getText(1)
                    }
                }
                for (col in listOf("contentRating", "isPreviouslyShown", "isPremiere", "originalAirDate")) {
                    assertTrue(col in epgCols, "Missing $col in epg_programs")
                    assertTrue(col in stgCols, "Missing $col in epg_programs_staging")
                }
                assertTrue("backupChannelIdsJson" in prefCols)
                assertTrue("localPosterPath" in dlCols)
                assertTrue("localBackdropPath" in dlCols)
                for (col in listOf("newOnly", "recurrenceRule", "recurrenceStartMinutes", "recurrenceDurationMinutes")) {
                    assertTrue(col in ruleCols, "Missing $col in auto_dvr_rules")
                }
                // P136: redundant sourceId-only index dropped, covering feedKey index retained.
                assertFalse("index_epg_programs_sourceId" in afterIndexes)
                assertTrue("index_epg_programs_sourceId_feedKey_startEpochSec_endEpochSec" in afterIndexes)

                assertEquals("", db.playlistSourceDao().getById("s1")?.epgEtag)
                assertEquals("", db.extraEpgSourceDao().getById("e1")?.etag)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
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
