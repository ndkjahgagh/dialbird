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

/**
 * Full Room migration-chain verification (`TC-09`): seeds every exported schema (`1.json`..`23.json`)
 * and opens it through [DialbirdDatabase.buildJvmDatabase] so Room executes the complete migration
 * chain to v24 alongside full schema & identity-hash validation.
 */
class DialbirdDatabaseSchemaChainMigrationTest {

    @Test
    fun allExportedSchemasFromV1ToV23MigrateCleanlyToCurrentVersion() = runBlocking {
        for (startVersion in 1..23) {
            val dir = Files.createTempDirectory("dialbird-mig-chain-v$startVersion-").toFile()
            val dbFile = dir.resolve("dialbird.db")
            try {
                createSchemaDatabase(dbFile, startVersion) {}
                val db = DialbirdDatabase.buildJvmDatabase(dbFile)
                try {
                    var userVersion = 0
                    db.useReaderConnection { conn ->
                        conn.usePrepared("PRAGMA user_version") { stmt ->
                            if (stmt.step()) userVersion = stmt.getInt(0)
                        }
                    }
                    assertEquals(24, userVersion, "Schema v$startVersion must migrate to v24")
                    assertTrue(
                        DialbirdDatabase.runIntegrityQuickCheck(db).ok,
                        "Integrity check failed after migrating v$startVersion -> v24",
                    )
                } finally {
                    db.close()
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun migration14To15AddsIsAdultDefaultFalseAndPreservesLiveChannels() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-14-15-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 14) { conn ->
                conn.execSQL(
                    "INSERT INTO playlist_sources (id, name, sourceType, classificationMode, priority, maxConnections, " +
                        "includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, " +
                        "lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount, lastSyncError, playlistEtag, " +
                        "playlistLastModified, epgEtag, epgLastModified, serverTimezone) " +
                        "VALUES ('s14', 'V14 Source', 'XTREAM', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 0, 1, 0, '', '', '', '', '', '')",
                )
                conn.execSQL(
                    "INSERT INTO channels (channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, " +
                        "visibility, logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup, " +
                        "catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder) " +
                        "VALUES ('ch14', 's14', 'xtream:live:1', 'news.us', 'news.us', 'News', 'News HD', 'News', 'News', 'visible', " +
                        "'', 'NEWS', 'News', 'news', 'news', 1, 1080, 0, '', 0, '', '', '', 'news', ' news ', 0)",
                )
            }

            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertTrue(DialbirdDatabase.runIntegrityQuickCheck(db).ok)
                val ch = assertNotNull(db.channelDao().getById("ch14"))
                assertEquals("News HD", ch.title)
                assertFalse(ch.isAdult, "MIGRATION_14_15 must default isAdult to false for pre-existing channels")
                var hasStagingIsAdult = false
                db.useReaderConnection { conn ->
                    conn.usePrepared("PRAGMA table_info(`channels_staging`)") { stmt ->
                        while (stmt.step()) {
                            if (stmt.getText(1) == "isAdult") hasStagingIsAdult = true
                        }
                    }
                }
                assertTrue(hasStagingIsAdult, "MIGRATION_14_15 must add isAdult column to channels_staging")
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migration21To22DropsRedundantChannelSourceIdIndex() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-21-22-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 21) { conn ->
                val v21Indexes = buildSet {
                    conn.prepare("PRAGMA index_list(`channels`)").use { stmt ->
                        while (stmt.step()) add(stmt.getText(1))
                    }
                }
                assertTrue("index_channels_sourceId" in v21Indexes, "v21 schema should contain redundant index_channels_sourceId")
            }

            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertTrue(DialbirdDatabase.runIntegrityQuickCheck(db).ok)
                val v22Indexes = mutableSetOf<String>()
                db.useReaderConnection { conn ->
                    conn.usePrepared("PRAGMA index_list(`channels`)") { stmt ->
                        while (stmt.step()) v22Indexes += stmt.getText(1)
                    }
                }
                assertFalse("index_channels_sourceId" in v22Indexes, "MIGRATION_21_22 must drop redundant index_channels_sourceId")
                assertTrue("index_channels_sourceId_channelId" in v22Indexes)
                assertTrue("index_channels_sourceId_visibility_bucket" in v22Indexes)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun migration23To24AddsInferredEndAttemptClockRevisionDestinationBindingAndExternalIds() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-mig-23-24-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        try {
            createSchemaDatabase(dbFile, 23) { conn ->
                conn.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey, catchupId, contentRating, " +
                        "isPreviouslyShown, isPremiere, originalAirDate) " +
                        "VALUES ('src23', 'ch181', 1000, 4600, 'Late Show', '', '', '', 0, 0, '', '', 0, 1, '', '', 0, 0, '')",
                )
                conn.execSQL(
                    "INSERT INTO plex_offline_progress_outbox (profileId, plexUserUuid, serverMachineId, ratingKey, positionMs, durationMs, " +
                        "markedWatched, updatedAtEpochMs, syncedAtEpochMs, retryCount, lastError) " +
                        "VALUES ('default', 'u1', 'srv1', 'item1', 60000, 3600000, 0, 10000, NULL, 1, 'err')",
                )
                conn.execSQL(
                    "INSERT INTO dispatcharr_pending_bookings (requestId, sourceId, channelId, programTitle, rawStartEpochSec, " +
                        "rawEndEpochSec, paddedStartEpochSec, paddedEndEpochSec, submittedAtEpochMs, status, matchedRecordingId, lastError) " +
                        "VALUES ('req-1', 'disp-1', 42, 'Match', 1000, 4600, 900, 5200, 5000, 'CHECKING', NULL, '')",
                )
                conn.execSQL(
                    "INSERT INTO recordings (id, channelId, sourceId, channelTitle, groupKey, feedKey, title, startMs, endMs, status, detail) " +
                        "VALUES ('rec-23', 'ch1', 'src23', 'Ch 1', 'Sports', 'f1', 'Game', 10000, 20000, 'Scheduled', '')",
                )
                conn.execSQL(
                    "INSERT INTO local_media_editions (editionId, rootId, workGroupKey, title, cutLabel, year, durationMs, " +
                        "orderedPartAssetIdsJson, matchConfidence, availabilityStatus, updatedAtEpochMs) " +
                        "VALUES ('ed-23', 'root-1', 'wg1', 'Film', '', 2024, 5400000, '[]', 'EXACT', 'AVAILABLE', 1000)",
                )
            }
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            try {
                assertTrue(DialbirdDatabase.runIntegrityQuickCheck(db).ok)
                val prog = db.epgProgramDao().getOverlappingForChannel("src23", "ch181", 0L, 10_000L).single()
                assertFalse(prog.isEndTimeInferred)
                val outbox = assertNotNull(db.plexOfflineProgressOutboxDao().getByKey("default", "u1", "srv1", "item1"))
                assertEquals(0L, outbox.lastAttemptEpochMs)
                assertEquals(0L, outbox.queueRevision)
                val pending = assertNotNull(db.dispatcharrPendingBookingDao().getByRequestId("req-1"))
                assertEquals("", pending.destinationBindingKey)
                val rec = assertNotNull(db.recordingDao().find("rec-23"))
                assertEquals(0L, rec.alarmRevision)
                assertEquals(0L, rec.appliedAlarmRevision)
                val edition = assertNotNull(db.localMediaDao().getEditionById("ed-23"))
                assertEquals("", edition.externalIdsJson)
            } finally {
                db.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
