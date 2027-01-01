package com.dialbird.app.data.db

import androidx.room.useReaderConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DialbirdDatabaseMigration16To17Test {
    private val droppedIndexes = setOf(
        "index_channels_secondaryNetworkKey",
        "index_channels_callSign",
        "index_channels_network",
        "index_channels_visibility_sortOrder",
    )
    private val keptIndexes = setOf(
        "index_channels_sourceId_visibility_bucket",
        "index_channels_canonicalKey",
        "index_channels_tvgIdLower",
    )

    private suspend fun texts(db: DialbirdDatabase, sql: String, column: Int = 0): List<String> {
        val rows = ArrayList<String>()
        db.useReaderConnection { connection ->
            connection.usePrepared(sql) { statement ->
                while (statement.step()) rows.add(statement.getText(column))
            }
        }
        return rows
    }

    private suspend fun channelIndexes(db: DialbirdDatabase): Set<String> =
        texts(db, "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'channels' AND sql IS NOT NULL").toSet()

    private fun withMigratedDatabase(block: suspend (DialbirdDatabase) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-16-17-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 16) { connection ->
                val before = HashSet<String>()
                connection.prepare("PRAGMA index_list(`channels`)").use { while (it.step()) before.add(it.getText(1)) }
                assertTrue(before.containsAll(droppedIndexes + keptIndexes), "Version 16 should hold all seven indexes: $before")
                connection.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone) VALUES ('src1', 'Main', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2, 0, 0, '', 0, 1, 1000, 1, 1, '', '', '', '', '', 'UTC')",
                )
                connection.execSQL(
                    "INSERT INTO channels (channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
                        "visibility, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup, " +
                        "catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder) VALUES " +
                        "('ch1', 'src1', 'ref1', 'Four.us', 'four.us', 'Four', 'Channel Four', 'Local', 'Local TV', 'visible', '', 'KDFW', 'FOX', 'fox:kdfw', 'fox', 1, 720, 0, '', 0, '', '', '', 'channel four', ' channel four ', 0)",
                )
                connection.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src1', 'four.us', 1000, 2000, 'Evening News', '', '', 'News', 0, 0, '', 'evening news', 0, 202)",
                )
                connection.execSQL(
                    "INSERT INTO recordings (id, channelId, sourceId, channelTitle, groupKey, feedKey, title, startMs, endMs, status, detail) " +
                        "VALUES ('r1', 'ch1', 'src1', 'Channel Four', 'Local', 'fox:kdfw', 'Saved show', 1, 2, 'Saved', '')",
                )
            }
            // Room compares every table and index with the entities here, so a mismatch fails the open.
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
    fun migrationDropsOnlyTheUnusedChannelIndexesAndKeepsTheRows() = withMigratedDatabase { db ->
        assertEquals(listOf("24"), texts(db, "PRAGMA user_version"))
        val indexes = channelIndexes(db)
        assertEquals(keptIndexes + setOf("index_channels_sourceId_channelId"), indexes)
        assertFalse("index_channels_sourceId" in indexes)

        val channel = assertNotNull(db.channelDao().getById("ch1"))
        assertEquals("KDFW", channel.callSign)
        assertEquals("FOX", channel.network)
        assertEquals("fox", channel.secondaryNetworkKey)
        val recording = assertNotNull(db.recordingDao().find("r1"))
        assertEquals("Saved show", recording.title)
        assertEquals("", recording.contentRating)
        assertEquals(null, recording.autoRuleId)

        // Call sign and network stay searchable by substring and through full-text search.
        assertEquals(listOf("ch1"), db.channelDao().searchChannelsLike("dfw").map { it.channelId })
        assertEquals(listOf("ch1"), db.channelDao().searchChannelsLike("fox").map { it.channelId })
        assertEquals(setOf("ch1"), db.channelDao().searchAllVisibleFtsIds("kdfw", setOf("ch1")))
        assertEquals("ch1", db.channelDao().getRecordingFeedCandidates("fox:kdfw", "", 1, 0).firstOrNull()?.channelId)
        assertEquals("ch1", db.channelDao().recordingTvgPage("four.us", 0L).firstOrNull()?.channelId)
    }

    @Test
    fun newDatabasesHaveTheSameChannelIndexesAsMigratedOnes() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val indexes = channelIndexes(db)
            assertEquals(keptIndexes + setOf("index_channels_sourceId_channelId"), indexes)
            assertFalse("index_channels_sourceId" in indexes)
        } finally {
            db.close()
        }
    }

    @Test
    fun channelLookupsStillUseAnIndexAfterMigration() = withMigratedDatabase { db ->
        val lookups = mapOf(
            "canonicalKey = 'fox:kdfw'" to "index_channels_canonicalKey",
            "tvgIdLower = 'four.us'" to "index_channels_tvgIdLower",
            "sourceId = 'src1' AND visibility = 'visible'" to "index_channels_sourceId_visibility_bucket",
        )
        for ((where, index) in lookups) {
            // Column 3 of the plan is its description.
            val plan = texts(db, "EXPLAIN QUERY PLAN SELECT * FROM channels WHERE $where", column = 3)
            assertTrue(plan.any { index in it }, "$where should use $index: $plan")
        }
    }

    @Test
    fun queriesThatNameAnIndexStillRunAfterMigration() = withMigratedDatabase { db ->
        val dao = db.epgProgramDao()
        fun staged(title: String, start: Long, end: Long, feedKey: Long) =
            EpgProgramEntity(sourceId = "src1", tvgIdLower = "four.us", startEpochSec = start, endEpochSec = end, title = title, feedKey = feedKey)
        suspend fun publish(refreshed: List<Long>) = dao.commitStagingProgramsPreservingUnrefreshed(
            stagingSourceId = "stage", liveSourceId = "src1", winStart = 0L, winEnd = 10_000L,
            configuredKeys = listOf(101L, 202L), partialRefresh = true, refreshedBodyKeys = refreshed,
        )
        suspend fun titles() = db.storedProgramsInWindow(0L, 10_000L).map { it.title }

        dao.insertStagingBatch(listOf(staged("First feed", 1_000L, 2_000L, 101L).toStaging("stage", 101L)))
        dao.insertStagingBatch(
            listOf(
                staged("Overlap", 1_500L, 2_500L, 202L).toStaging("feed", 202L),
                staged("Gap", 2_000L, 3_000L, 202L).toStaging("feed", 202L),
            ),
        )
        dao.removeLowerPriorityStagedListings("feed", "stage")
        dao.promoteStagingFeed("feed", "stage")
        assertEquals(2, publish(listOf(101L, 202L)))
        assertEquals(listOf("First feed", "Gap"), titles())
        dao.insertStagingBatch(listOf(staged("First feed again", 1_000L, 2_000L, 101L).toStaging("stage", 101L)))
        assertEquals(2, publish(listOf(101L)))
        assertEquals(listOf("First feed again", "Gap"), titles())
        dao.insertStagingBatch(listOf(staged("Second feed again", 2_000L, 3_000L, 202L).toStaging("stage", 202L)))
        assertEquals(2, publish(listOf(202L)))
        assertEquals(listOf("First feed again", "Second feed again"), titles())

        val hits = ArrayList<String>()
        db.searchWinningProgramsLikeStreamed("feed", "src1", listOf("four.us"), minEndSec = 0L) { hits.add(it.title) }
        assertEquals(setOf("First feed again", "Second feed again"), hits.toSet())
    }

    @Test
    fun migration21To22DropsRedundantSourceIdIndexAndPreservesChannels() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-21-22-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 21) { connection ->
                val before = HashSet<String>()
                connection.prepare("PRAGMA index_list(`channels`)").use { while (it.step()) before.add(it.getText(1)) }
                assertTrue("index_channels_sourceId" in before, "v21 should contain redundant index_channels_sourceId: $before")
                connection.execSQL(
                    "INSERT INTO channels (channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
                        "visibility, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup, " +
                        "catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder) VALUES " +
                        "('ch21', 'src21', 'ref21', 'espn.us', 'espn.us', 'ESPN', 'ESPN HD', 'Sports', 'Sports', 'visible', '', 'ESPN', 'ESPN', 'espn:hd', '', 2, 1080, 0, '', 0, '', '', '', 'espn hd', ' espn hd ', 0)",
                )
            }
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertEquals(listOf("24"), texts(db, "PRAGMA user_version"))
                val indexes = channelIndexes(db)
                assertFalse("index_channels_sourceId" in indexes)
                assertEquals(keptIndexes + setOf("index_channels_sourceId_channelId"), indexes)
                val migrated = assertNotNull(db.channelDao().getById("ch21"))
                assertEquals("src21", migrated.sourceId)
                assertEquals("ESPN HD", migrated.title)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
