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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DialbirdDatabaseMigration11To12Test {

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
    fun migration11To12LoadsV11SchemaBackfillsFeedKeyClearsEpgValidatorsAndPreservesFts() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-11-12-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            seedSchemaDatabase(dbFile, 11) { conn ->
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone) VALUES ('src1', 'Main IPTV', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2, 0, 0, '', 0, 1, 1000, 1, 2, '', " +
                        "'\"pl-etag\"', 'pl-lm', '\"epg-etag-v11\"', 'Mon, 01 Jan 2024 00:00:00 GMT', 'UTC')",
                )
                conn.execSQL(
                    "INSERT INTO extra_epg_sources (id, name, epgUrl, enabled, etag, lastSyncEpochSec, programCount, lastError) " +
                        "VALUES ('extra1', 'Extra XMLTV', 'https://epg.example.invalid/extra.xml', 1, '\"extra-etag-v11\"', 1000, 1, NULL)",
                )
                conn.execSQL(
                    "INSERT INTO channels (channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
                        "visibility, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup, " +
                        "catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder) " +
                        "VALUES ('ch1', 'src1', 'ref1', 'espn.us', 'espn.us', 'ESPN', 'ESPN HD', 'Sports', 'US Sports', 'visible', '', 'ESPN', 'ESPN', 'espn', 'espn', 2, 1080, 1, 'default', 3, '', '', '', 'espn', ' espn ', 0)",
                )
                conn.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup) VALUES " +
                        "('src1', 'espn.us', 1000, 2000, 'SportsCenter Legacy', 'Morning', 'Daily highlights', 'Sports', 1, 0, '', 'sportscenter', 0)",
                )
                conn.execSQL("INSERT INTO epg_programs_fts(epg_programs_fts) VALUES('rebuild')")
            }

            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertTrue(DialbirdDatabase.runIntegrityQuickCheck(db).ok)
                val src = assertNotNull(db.playlistSourceDao().getById("src1"))
                // Playlist ETag preserved; EPG validators cleared for feedKey backfill.
                assertEquals("\"pl-etag\"", src.playlistEtag)
                assertEquals("", src.epgEtag)
                assertEquals("", src.epgLastModified)

                val extra = assertNotNull(db.extraEpgSourceDao().getById("extra1"))
                assertEquals("", extra.etag)

                val progs = db.epgProgramDao().getAllProgramsInWindow(0, 5000)
                assertEquals(1, progs.size)
                assertEquals(0L, progs.single().feedKey)
                assertEquals("SportsCenter Legacy", progs.single().title)

                // FTS4 remains searchable after migration 11 -> 12.
                val ftsHits = db.epgProgramDao().searchWinningProgramsFtsPage(
                    ftsQuery = "SportsCenter",
                    sourceId = "src1",
                    tvgIdsLower = listOf("espn.us"),
                    minEndSec = 0L,
                    afterId = 0L,
                    pageSize = 10,
                )
                assertEquals(listOf("SportsCenter Legacy"), ftsHits.map { it.title })
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migration10To11ClearsPlaylistValidatorsForBothM3uAndDispatcharr() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-10-12-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            seedSchemaDatabase(dbFile, 10) { conn ->
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, " +
                        "lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, " +
                        "epgLastModified, serverTimezone) VALUES " +
                        "('dsp', 'Dispatcharr', 'DISPATCHARR', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 0, 0, 0, '', '\"dsp-etag\"', 'dsp-lm', 'e', 'l', '')," +
                        "('xt', 'Xtream', 'XTREAM', 'CURATED_PASSTHROUGH', 1, 1, 0, 0, '', 0, 1, 0, 0, 0, '', '\"xt-etag\"', 'xt-lm', 'e', 'l', '')",
                )
            }
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                val dsp = assertNotNull(db.playlistSourceDao().getById("dsp"))
                assertEquals("", dsp.playlistEtag)
                assertEquals("", dsp.playlistLastModified)
                val xt = assertNotNull(db.playlistSourceDao().getById("xt"))
                assertEquals("\"xt-etag\"", xt.playlistEtag)
                assertEquals("xt-lm", xt.playlistLastModified)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun priorityAwareMultiFeedReconciliationPreventsCrossFeedDuplicatesAndCancelledShowGhosts() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s1", "MultiFeed", "M3U_PLAYLIST", "CURATED_PASSTHROUGH"))
            val dao = db.epgProgramDao()
            val k1 = 101L // Higher priority Feed 1
            val k2 = 202L // Lower priority Feed 2
            val configured = listOf(k1, k2)

            fun row(title: String, start: Long, end: Long, feedKey: Long, source: String = "s1") =
                EpgProgramEntity(
                    sourceId = source,
                    tvgIdLower = "espn.us",
                    startEpochSec = start,
                    endEpochSec = end,
                    feedKey = feedKey,
                    title = title,
                )

            // 1) Initial state: Feed 2 populated [1000..2000] and [2000..3000], plus a legacy v11 row [3000..4000] (feedKey=0)
            //    and yesterday's catch-up row for Feed 1 at [100..500].
            dao.insertBatch(
                listOf(
                    row("Yesterday Catchup", 100, 500, k1),
                    row("Feed2 SlotA", 1000, 2000, k2),
                    row("Feed2 SlotB", 2000, 3000, k2),
                    row("Legacy Shifted", 3000, 4000, 0L),
                ),
            )

            // 2) Partial refresh: Feed 1 recovers and covers [1000..2000] + [3010..4010] while Feed 2 is 304/preserved.
            dao.insertBatch(
                listOf(
                    row("Feed1 SlotA", 1000, 2000, k1, source = "s1__staging"),
                    row("Feed1 Updated", 3010, 4010, k1, source = "s1__staging"),
                ),
            )
            dao.commitStagingProgramsPreservingUnrefreshed(
                stagingSourceId = "s1__staging",
                liveSourceId = "s1",
                winStart = 0L,
                winEnd = 10_000L,
                configuredKeys = configured,
                partialRefresh = true,
                refreshedBodyKeys = listOf(k1),
            )
            val afterFeed1 = dao.getAllProgramsInWindow(0, 10_000L).map { it.title to it.feedKey }
            // Yesterday Catchup preserved (before Feed 1's MIN=1000); Feed2 SlotA deleted (superseded by K1);
            // Feed2 SlotB preserved (no overlap); Legacy Shifted deleted (superseded by K1).
            assertEquals(
                listOf(
                    "Yesterday Catchup" to k1,
                    "Feed1 SlotA" to k1,
                    "Feed2 SlotB" to k2,
                    "Feed1 Updated" to k1,
                ),
                afterFeed1,
            )

            // 3) Inverse partial refresh: Feed 2 refreshes with [1000..2000] (overlapping live higher-priority K1)
            //    and [2000..2500] (dropping cancelled show [2500..3000]) plus [4000..4500].
            //    Feed 1 is 304/preserved.
            dao.insertBatch(
                listOf(
                    row("Feed2 DuplicateAttempt", 1000, 2000, k2, source = "s1__staging"),
                    row("Feed2 SlotB Short", 2000, 2500, k2, source = "s1__staging"),
                    row("Feed2 SlotD", 4500, 5000, k2, source = "s1__staging"),
                ),
            )
            dao.commitStagingProgramsPreservingUnrefreshed(
                stagingSourceId = "s1__staging",
                liveSourceId = "s1",
                winStart = 0L,
                winEnd = 10_000L,
                configuredKeys = configured,
                partialRefresh = true,
                refreshedBodyKeys = listOf(k2),
            )
            val afterFeed2 = dao.getAllProgramsInWindow(0, 10_000L).map { it.title to it.feedKey }
            // Feed2 DuplicateAttempt was pruned against higher-priority live K1; Feed2 SlotB ghost inside horizon removed.
            assertEquals(
                listOf(
                    "Yesterday Catchup" to k1,
                    "Feed1 SlotA" to k1,
                    "Feed2 SlotB Short" to k2,
                    "Feed1 Updated" to k1,
                    "Feed2 SlotD" to k2,
                ),
                afterFeed2,
            )

            // 4) Cancelled-show ghost test: Feed 1 previously had [1000..2000] and [3010..4010], plus we add a middle show [2100..2400].
            //    Next Feed 1 sync covers [1000..4010] WITHOUT [2100..2400] -> ghost must be removed while Yesterday Catchup stays!
            dao.insertBatch(listOf(row("Cancelled Middle", 2100, 2400, k1)))
            dao.insertBatch(
                listOf(
                    row("Feed1 SlotA v2", 1000, 2000, k1, source = "s1__staging"),
                    row("Feed1 Updated v2", 3010, 4010, k1, source = "s1__staging"),
                ),
            )
            dao.commitStagingProgramsPreservingUnrefreshed(
                stagingSourceId = "s1__staging",
                liveSourceId = "s1",
                winStart = 0L,
                winEnd = 10_000L,
                configuredKeys = configured,
                partialRefresh = true,
                refreshedBodyKeys = listOf(k1),
            )
            val titlesAfterCancel = dao.getAllProgramsInWindow(0, 10_000L).map { it.title }
            assertFalse("Cancelled Middle" in titlesAfterCancel, "Cancelled show ghost remained: $titlesAfterCancel")
            assertTrue("Yesterday Catchup" in titlesAfterCancel, "Past catchup before feed horizon must be preserved")
            assertTrue("Feed1 SlotA v2" in titlesAfterCancel)
            assertTrue("Feed1 Updated v2" in titlesAfterCancel)
        } finally {
            db.close()
        }
    }

    @Test
    fun daoP103DeleteAllProfilesP147FtsSafetyMultiChunkSortCachePragmaAndCopyOffset() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            // P1-03: PlaybackProgressDao.deleteByKeyAllProfiles wipes recording progress across all profiles.
            val key = PlaybackProgressEntity.buildKey("recording", "rec-42")
            val otherKey = PlaybackProgressEntity.buildKey("recording", "rec-99")
            db.playbackProgressDao().upsertAll(
                listOf(
                    PlaybackProgressEntity(itemKey = key, profileId = "default", itemType = "recording", itemId = "rec-42", title = "Match", positionMs = 10_000L, durationMs = 60_000L, updatedAtEpochMs = 1_000L),
                    PlaybackProgressEntity(itemKey = key, profileId = "kids", itemType = "recording", itemId = "rec-42", title = "Match", positionMs = 20_000L, durationMs = 60_000L, updatedAtEpochMs = 1_000L),
                    PlaybackProgressEntity(itemKey = otherKey, profileId = "kids", itemType = "recording", itemId = "rec-99", title = "Keep", positionMs = 5_000L, durationMs = 60_000L, updatedAtEpochMs = 1_000L),
                ),
            )
            db.playbackProgressDao().deleteByKeyAllProfiles(key)
            assertNull(db.playbackProgressDao().getByKey(key, "default"))
            assertNull(db.playbackProgressDao().getByKey(key, "kids"))
            assertNotNull(db.playbackProgressDao().getByKey(otherKey, "kids"))

            // P1-47: searchWinningProgramsFtsPage safely sanitizes hostile MATCH syntax without throwing SQLiteException.
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s-hi", "High", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", priority = 1))
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s-lo", "Low", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", priority = 2))
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(sourceId = "s-hi", tvgIdLower = "ch0", startEpochSec = 1_000L, endEpochSec = 2_000L, title = "Not Dead Yet"),
                ),
            )
            val safeHits = db.epgProgramDao().searchWinningProgramsFtsPage("NOT DEAD YET", "s-hi", listOf("ch0"), 0L, 0L, 10)
            assertEquals(listOf("Not Dead Yet"), safeHits.map { it.title })
            val syntaxSafe = db.epgProgramDao().searchWinningProgramsFtsPage("a:b (foo -bar) ((( \"\"\" NEAR/9", "s-hi", listOf("ch0"), 0L, 0L, 10)
            assertTrue(syntaxSafe.isEmpty())

            // P1-47: getProgramsForTvgsInWindowMultiChunk re-sorts globally across >900 chunks.
            val tvgs = (0 until 950).map { "tvg_${it.toString().padStart(4, '0')}" }
            db.epgProgramDao().insertBatch(
                listOf(
                    EpgProgramEntity(sourceId = "s-hi", tvgIdLower = tvgs.last(), startEpochSec = 500L, endEpochSec = 600L, title = "Chunk2 Earlier"),
                    EpgProgramEntity(sourceId = "s-hi", tvgIdLower = tvgs.first(), startEpochSec = 900L, endEpochSec = 1000L, title = "Chunk1 Later"),
                ),
            )
            val multi = db.epgProgramDao().getProgramsForTvgsInWindowMultiChunk(tvgs, 0L, 5_000L)
            assertEquals(listOf("Chunk2 Earlier", "Chunk1 Later"), multi.map { it.title })

            // P1-47: positive cacheSizeKb is normalized to negative KiB pragma.
            val pragmas = ArrayList<String>()
            DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggersImpl(
                cacheSizeKb = 8_000,
                runPragma = { pragmas.add(it) },
                hasTable = { false },
                hasScopedUpdateTrigger = { true },
                runInTx = {},
            )
            assertTrue("PRAGMA cache_size = -8000" in pragmas, "Expected negative KiB PRAGMA, got: $pragmas")

            // P1-47: EpgProgramEntity.copyPreservingDisplayOffset retains shifted displayOffsetSeconds.
            val shifted = EpgProgramEntity(
                sourceId = "s-hi",
                tvgIdLower = "ch0",
                startEpochSec = 1_000L,
                endEpochSec = 2_000L,
                title = "Show",
            ).withDisplayOffsetSeconds(3_600L)
            val copied = shifted.copyPreservingDisplayOffset(feedKey = 77L)
            assertEquals(77L, copied.feedKey)
            assertEquals(4_600L, copied.startEpochSec)
            assertEquals(1_000L, copied.providerStartEpochSec())
            assertEquals(2_000L, copied.providerEndEpochSec())
        } finally {
            db.close()
        }
    }

    @Test
    fun searchWinningProgramsFtsAndLikeChunkOver900TvgIdsAndPaginateById() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s1", "LargeSource", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", priority = 1))
            val dao = db.epgProgramDao()
            val tvgs = (0 until 1_050).map { "chan_${it.toString().padStart(4, '0')}" }
            // Insert matching rows interleaved across chunk 1 (index < 900) and chunk 2 (index >= 900)
            // so their auto-generated IDs interleave across chunk boundaries.
            dao.insertBatch(
                listOf(
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = tvgs[1_010], startEpochSec = 100L, endEpochSec = 200L, title = "Championship Match 1"),
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = tvgs[5], startEpochSec = 200L, endEpochSec = 300L, title = "Championship Match 2"),
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = tvgs[950], startEpochSec = 300L, endEpochSec = 400L, title = "Championship Match 3"),
                    EpgProgramEntity(sourceId = "s1", tvgIdLower = tvgs[10], startEpochSec = 400L, endEpochSec = 500L, title = "Championship Match 4"),
                ),
            )
            // Duplicate tvgIds in the input must be deduplicated without returning duplicate rows.
            val withDuplicates = tvgs + tvgs.take(50)

            val ftsPage1 = dao.searchWinningProgramsFtsPage("Championship", "s1", withDuplicates, minEndSec = 0L, afterId = 0L, pageSize = 2)
            assertEquals(listOf("Championship Match 1", "Championship Match 2"), ftsPage1.map { it.title })
            val ftsPage2 = dao.searchWinningProgramsFtsPage("Championship", "s1", withDuplicates, minEndSec = 0L, afterId = ftsPage1.last().id, pageSize = 2)
            assertEquals(listOf("Championship Match 3", "Championship Match 4"), ftsPage2.map { it.title })

            val likePage1 = dao.searchWinningProgramsLikePage("Championship", "s1", withDuplicates, minEndSec = 0L, afterId = 0L, pageSize = 2)
            assertEquals(listOf("Championship Match 1", "Championship Match 2"), likePage1.map { it.title })
            val likePage2 = dao.searchWinningProgramsLikePage("Championship", "s1", withDuplicates, minEndSec = 0L, afterId = likePage1.last().id, pageSize = 2)
            assertEquals(listOf("Championship Match 3", "Championship Match 4"), likePage2.map { it.title })
        } finally {
            db.close()
        }
    }
}
