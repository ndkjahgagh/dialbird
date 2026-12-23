package com.dialbird.app.data.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DialbirdDatabaseMigration12To13Test {

    private fun seedSchemaDatabase(dbFile: File, schemaVersion: Int, populate: (androidx.sqlite.SQLiteConnection) -> Unit) {
        val schema = Json.parseToJsonElement(
            File("schemas/com.dialbird.app.data.db.DialbirdDatabase/$schemaVersion.json").readText(),
        ).jsonObject["database"]!!.jsonObject
        val conn = BundledSQLiteDriver().open(dbFile.absolutePath)
        try {
            for (entity in schema["entities"]!!.jsonArray) {
                val obj = entity.jsonObject
                val table = obj["tableName"]!!.jsonPrimitive.content
                conn.execSQL(obj["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                obj["indices"]?.jsonArray?.forEach { idx ->
                    conn.execSQL(idx.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
                obj["contentSyncTriggers"]?.jsonArray?.forEach { trig ->
                    conn.execSQL(trig.jsonPrimitive.content)
                }
            }
            for (q in schema["setupQueries"]!!.jsonArray) {
                conn.execSQL(q.jsonPrimitive.content)
            }
            populate(conn)
            conn.execSQL("PRAGMA user_version = $schemaVersion")
        } finally {
            conn.close()
        }
    }

    @Test
    fun migration12To13CreatesStagingTablesCleansOrphanedLegacyStagingAndPreservesLiveData() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-12-13-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            seedSchemaDatabase(dbFile, 12) { conn ->
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone) VALUES ('src1', 'Main IPTV', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2, 0, 0, '', 0, 1, 1000, 1, 1, '', '', '', '', '', 'UTC')",
                )
                conn.execSQL(
                    "INSERT INTO channels (channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
                        "visibility, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup, " +
                        "catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder) VALUES " +
                        "('ch1', 'src1', 'ref1', 'espn.us', 'espn.us', 'ESPN', 'ESPN HD', 'Sports', 'Sports', 'visible', '', 'ESPN', 'ESPN', 'espn', 'espn', 2, 1080, 0, '', 0, '', '', '', 'espn', ' espn ', 0)," +
                        "('__stg__ch1', 'src1__staging', 'ref_stg', 'espn.us', 'espn.us', 'ESPN', 'Orphan Staged', 'Sports', 'Sports', 'visible', '', 'ESPN', 'ESPN', 'espn', 'espn', 2, 1080, 0, '', 0, '', '', '', 'orphan', ' orphan ', 0)",
                )
                conn.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src1', 'espn.us', 1000, 2000, 'Live Game', '', '', 'Sports', 1, 0, '', 'live game', 0, 101)," +
                        "('src1__staging', 'espn.us', 1000, 2000, 'Orphan Staged Show', '', '', 'Sports', 0, 0, '', 'orphan staged', 0, 101)",
                )
                conn.execSQL("INSERT INTO channels_fts(channels_fts) VALUES('rebuild')")
                conn.execSQL("INSERT INTO epg_programs_fts(epg_programs_fts) VALUES('rebuild')")
            }

            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                // Live data preserved, orphaned legacy __staging rows purged during migration.
                assertEquals(1, db.channelDao().countForSource("src1"))
                assertEquals(0, db.channelDao().countForSource("src1__staging"))
                assertEquals(1, db.epgProgramDao().countForSource("src1"))
                assertEquals(0, db.epgProgramDao().countForSource("src1__staging"))
                assertEquals(0, db.channelDao().countStagingForSource("src1__staging"))
                assertEquals(0, db.epgProgramDao().countStagingForSource("src1__staging"))

                // Staging channels into `channels_staging` must NOT pollute `channels` or `channels_fts`.
                val stagedChannel = ChannelEntity(
                    channelId = "ch2",
                    sourceId = "src1",
                    streamRef = "ref2",
                    tvgId = "nba.us",
                    tvgIdLower = "nba.us",
                    title = "ZebraUniqueStagingChannel",
                    rawGroup = "Sports",
                    bucket = "Sports",
                    visibility = "visible",
                    normBlob = "zebrauniquestagingchannel",
                ).toStaging("src1__staging")
                db.channelDao().insertStagingBatch(listOf(stagedChannel))
                assertEquals(1, db.channelDao().countStagingForSource("src1__staging"))
                assertEquals(0, db.channelDao().countForSource("src1__staging"))
                assertTrue(db.channelDao().searchAllVisibleFtsIds("ZebraUniqueStagingChannel", setOf("ch1", "ch2")).isEmpty())

                // Committing promotes from `channels_staging` into live `channels` and populates `channels_fts`.
                db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                    db.channelDao().commitStagingChannels("src1__staging", "src1")
                }
                assertEquals(0, db.channelDao().countStagingForSource("src1__staging"))
                assertEquals(1, db.channelDao().countForSource("src1"))
                val ftsChannels = db.channelDao().searchAllVisibleFtsIds("ZebraUniqueStagingChannel", setOf("ch1", "ch2"))
                assertEquals(setOf("ch2"), ftsChannels)

                // Staging EPG into `epg_programs_staging` must NOT pollute `epg_programs` or `epg_programs_fts`.
                val stagedEpg1 = EpgProgramEntity(
                    sourceId = "src1__staging",
                    tvgIdLower = "nba.us",
                    startEpochSec = 1000L,
                    endEpochSec = 2000L,
                    title = "QuantumUniqueStagedMatch",
                    feedKey = 101L,
                ).toStaging("src1__staging", 101L)
                val stagedEpgLowerFeed = EpgProgramEntity(
                    sourceId = "src1__staging_feed",
                    tvgIdLower = "nba.us",
                    startEpochSec = 1000L,
                    endEpochSec = 2000L,
                    title = "LowerPriorityOverlapShouldLose",
                    feedKey = 202L,
                ).toStaging("src1__staging_feed", 202L)
                val stagedEpgGapFill = EpgProgramEntity(
                    sourceId = "src1__staging_feed",
                    tvgIdLower = "nba.us",
                    startEpochSec = 2000L,
                    endEpochSec = 3000L,
                    title = "LowerPriorityGapFiller",
                    feedKey = 202L,
                ).toStaging("src1__staging_feed", 202L)

                db.epgProgramDao().insertStagingBatch(listOf(stagedEpg1))
                db.epgProgramDao().insertStagingBatch(listOf(stagedEpgLowerFeed, stagedEpgGapFill))
                db.epgProgramDao().removeLowerPriorityStagedListings("src1__staging_feed", "src1__staging")
                db.epgProgramDao().promoteStagingFeed("src1__staging_feed", "src1__staging")

                assertEquals(2, db.epgProgramDao().countStagingForSource("src1__staging"))
                assertEquals(0, db.epgProgramDao().countStagingForSource("src1__staging_feed"))
                assertEquals(0, db.epgProgramDao().countForSource("src1__staging"))
                assertTrue(
                    db.epgProgramDao().searchWinningProgramsFtsPage(
                        ftsQuery = "QuantumUniqueStagedMatch",
                        sourceId = "src1",
                        tvgIdsLower = listOf("nba.us"),
                        minEndSec = 0L,
                        afterId = 0L,
                        pageSize = 10,
                    ).isEmpty(),
                )

                // Commit preserving unrefreshed promotes staged rows and rebuilds FTS cleanly.
                val committedCount = db.runWithDeferredFtsRebuild(deferEpgFts = true) {
                    db.epgProgramDao().commitStagingProgramsPreservingUnrefreshed(
                        stagingSourceId = "src1__staging",
                        liveSourceId = "src1",
                        winStart = 500L,
                        winEnd = 5000L,
                        configuredKeys = listOf(101L, 202L),
                        partialRefresh = false,
                        refreshedBodyKeys = listOf(101L, 202L),
                    )
                }
                assertEquals(2, committedCount)
                assertEquals(0, db.epgProgramDao().countStagingForSource("src1__staging"))
                val livePrograms = db.epgProgramDao().getOverlappingForChannel("src1", "nba.us", 0L, 5000L).sortedBy { it.startEpochSec }
                assertEquals(listOf("QuantumUniqueStagedMatch", "LowerPriorityGapFiller"), livePrograms.map { it.title })

                val ftsPrograms = db.epgProgramDao().searchWinningProgramsFtsPage(
                    ftsQuery = "QuantumUniqueStagedMatch",
                    sourceId = "src1",
                    tvgIdsLower = listOf("nba.us"),
                    minEndSec = 0L,
                    afterId = 0L,
                    pageSize = 10,
                )
                assertEquals(listOf("QuantumUniqueStagedMatch"), ftsPrograms.map { it.title })
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
