package com.dialbird.app

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.db.DialbirdDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DialbirdMigrationTest {

    companion object {
        private const val TEST_DB = "dialbird_migration_test.db"
    }

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        DialbirdDatabase::class.java,
    )

    private inline fun withTestDb(dbName: String, block: () -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)
        try {
            block()
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrateAll_1To8_preservesSeededSourceRecordingProgressAndRebuildsEpgFts() = withTestDb(TEST_DB) {
        helper.createDatabase(TEST_DB, 1).use { db ->
            db.execSQL(
                """
                INSERT INTO playlist_sources (
                    id, name, sourceType, classificationMode, priority, maxConnections,
                    includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                    enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                    lastSyncError, accountExpiryEpochSec, playlistEtag, playlistLastModified,
                    epgEtag, epgLastModified, serverTimezone
                ) VALUES (
                    'src_1', 'Primary M3U', 'M3U_PLAYLIST', 'RAW_PROVIDER_SMART_FILTER', 0, 2,
                    0, 0, 'Dialbird/2.5', 0,
                    1, 1700000000, 42, 120,
                    '', NULL, '', '',
                    '', '', 'UTC'
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO epg_programs (
                    sourceId, tvgIdLower, startEpochSec, endEpochSec, title,
                    subtitle, description, category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup
                ) VALUES (
                    'src_1', 'espn.us', 1700000000, 1700003600, 'Champions League Final',
                    'Live Coverage', 'Kickoff from Madrid', 'Sports', 1, 1, '', 'champions league final', 1
                )
                """.trimIndent()
            )
        }

        // 1 -> 2 adds recordings table
        helper.runMigrationsAndValidate(TEST_DB, 2, true, DialbirdDatabase.RECORDING_MIGRATION).use { db ->
            db.execSQL(
                """
                INSERT INTO recordings (
                    id, channelId, sourceId, channelTitle, groupKey, feedKey, title,
                    startMs, endMs, status, detail
                ) VALUES (
                    'rec_1', 'ch_1', 'src_1', 'NBC', 'Local TV', 'nbc', 'Evening News',
                    1700001000000, 1700004600000, 'Complete', ''
                )
                """.trimIndent()
            )
        }

        // 2 -> 6 seeds playback_progress row before upgrading to v7/v8
        helper.runMigrationsAndValidate(
            TEST_DB,
            6,
            true,
            DialbirdDatabase.SOURCE_CAPABILITIES,
            DialbirdDatabase.MIGRATION_3_4,
            DialbirdDatabase.MIGRATION_4_5,
            DialbirdDatabase.MIGRATION_5_6,
        ).use { db ->
            db.execSQL(
                """
                INSERT INTO playback_progress (
                    itemKey, itemType, itemId, title, channelId, positionMs, durationMs, updatedAtEpochMs
                ) VALUES (
                    'recording:rec_1', 'recording', 'rec_1', 'Evening News', 'ch_1', 60000, 3600000, 1700005000000
                )
                """.trimIndent()
            )
        }

        // 6 -> 8 adds recordings.smbTargetId, playback_progress part columns, and epg_programs_fts
        helper.runMigrationsAndValidate(
            TEST_DB,
            8,
            true,
            DialbirdDatabase.MIGRATION_6_7,
            DialbirdDatabase.MIGRATION_7_8,
        ).use { dbV8 ->
            DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggers(dbV8, -8000)

            dbV8.query(
                "SELECT name, lastSyncReadCount, providerConnectionLimit, includedGroupsJson, manualExpiryEpochSec FROM playlist_sources WHERE id = 'src_1'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Primary M3U", c.getString(0))
                assertEquals(-1, c.getInt(1))
                assertTrue(c.isNull(2))
                assertTrue(c.isNull(3))
                assertTrue(c.isNull(4))
            }
            dbV8.query(
                "SELECT title, prePaddingMinutes, postPaddingMinutes, failoverCount, originDevice, smbTargetId FROM recordings WHERE id = 'rec_1'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Evening News", c.getString(0))
                assertEquals(0, c.getInt(1))
                assertEquals(0, c.getInt(2))
                assertEquals(0, c.getInt(3))
                assertNull(c.getString(4))
                assertNull(c.getString(5))
            }
            dbV8.query(
                "SELECT positionMs, durationMs, partIndex, partPositionMs FROM playback_progress WHERE itemKey = 'recording:rec_1'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(60000L, c.getLong(0))
                assertEquals(3600000L, c.getLong(1))
                assertEquals(0, c.getInt(2))
                assertEquals(0L, c.getLong(3))
            }
            dbV8.query(
                "SELECT e.title FROM epg_programs e WHERE e.id IN (SELECT docid FROM epg_programs_fts WHERE epg_programs_fts MATCH 'champ*')"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Champions League Final", c.getString(0))
            }
        }
    }

    @Test
    fun migrate8To9_preservesProfileScopedDataAndAddsV9TablesAndColumns() {
        val dbName = "dialbird_migration_v8_v9_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 8).use { db ->
            db.execSQL(
                """
                INSERT INTO playlist_sources (
                    id, name, sourceType, classificationMode, priority, maxConnections,
                    includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                    enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                    lastSyncError, accountExpiryEpochSec, playlistEtag, playlistLastModified,
                    epgEtag, epgLastModified, serverTimezone, lastSyncReadCount,
                    providerConnectionLimit, includedGroupsJson, manualExpiryEpochSec
                ) VALUES (
                    'src_v8', 'V8 M3U', 'M3U_PLAYLIST', 'RAW_PROVIDER_SMART_FILTER', 1, 2,
                    0, 0, 'Dialbird/3.2', 0,
                    1, 1700000000, 10, 20,
                    '', NULL, '', '',
                    '', '', 'UTC', 10,
                    NULL, NULL, NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO channels (
                    channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title,
                    rawGroup, bucket, visibility, channelNumber, logoUrl, callSign,
                    network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx,
                    hasCatchup, catchupType, catchupDays, catchupSource,
                    streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                ) VALUES (
                    'ch_v8', 'src_v8', 'https://stream.example.com/live/101.ts', 'news.us', 'news.us', 'News US', 'News US',
                    'News', 'News', 'visible', 101, '', 'NEWS',
                    'NEWS', 'news', '', 1, 1080,
                    0, '', 0, '',
                    '', '', 'news us', ' news us ', 1
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO channel_prefs (
                    channelId, hidden, customEpgTvgId, epgOffsetMinutes,
                    preferredVideoDecoder, preferredAudioMode, audioOffsetMs, customSortOrder,
                    customTitle, customGroup, backupChannelId
                ) VALUES (
                    'ch_v8', 0, 'custom.news', 30,
                    'HARDWARE', 'AUTO', -120, 5,
                    'My News', 'Favorites', NULL
                )
                """.trimIndent()
            )
            db.execSQL("INSERT INTO favorite_channels (channelId, addedEpochSec, sortOrder) VALUES ('ch_v8', 1700001000, 3)")
            db.execSQL("INSERT INTO recent_channels (channelId, lastWatchedEpochSec) VALUES ('ch_v8', 1700002000)")
            db.execSQL(
                """
                INSERT INTO playback_progress (
                    itemKey, itemType, itemId, title, channelId, positionMs, durationMs,
                    updatedAtEpochMs, partIndex, partPositionMs
                ) VALUES (
                    'vod:movie_1', 'vod', 'movie_1', 'Classic Film', NULL, 125000, 5400000,
                    1700003000000, 1, 25000
                )
                """.trimIndent()
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            9,
            true,
            DialbirdDatabase.MIGRATION_8_9,
        ).use { dbV9 ->
            dbV9.query("SELECT id, name FROM playlist_sources WHERE id = 'src_v8'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("src_v8", c.getString(0))
                assertEquals("V8 M3U", c.getString(1))
            }

            dbV9.query("SELECT title, drmScheme, drmLicenseRef FROM channels WHERE channelId = 'ch_v8'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("News US", c.getString(0))
                assertEquals("", c.getString(1))
                assertEquals("", c.getString(2))
            }

            dbV9.query(
                "SELECT customTitle, preferredEngine, audioGainPercent FROM channel_prefs WHERE channelId = 'ch_v8'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("My News", c.getString(0))
                assertEquals("AUTO", c.getString(1))
                assertEquals(100, c.getInt(2))
            }

            dbV9.query("SELECT profileId, channelId, sortOrder FROM favorite_channels WHERE channelId = 'ch_v8'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("default", c.getString(0))
                assertEquals("ch_v8", c.getString(1))
                assertEquals(3, c.getInt(2))
            }

            dbV9.query("SELECT profileId, channelId, lastWatchedEpochSec FROM recent_channels WHERE channelId = 'ch_v8'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("default", c.getString(0))
                assertEquals("ch_v8", c.getString(1))
                assertEquals(1700002000L, c.getLong(2))
            }

            dbV9.query(
                "SELECT profileId, itemKey, positionMs, durationMs, partIndex, partPositionMs FROM playback_progress WHERE itemKey = 'vod:movie_1'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("default", c.getString(0))
                assertEquals("vod:movie_1", c.getString(1))
                assertEquals(125000L, c.getLong(2))
                assertEquals(5400000L, c.getLong(3))
                assertEquals(1, c.getInt(4))
                assertEquals(25000L, c.getLong(5))
            }

            dbV9.query(
                "SELECT id, name, avatarColor, isKidsProfile, pinHash FROM user_profiles WHERE id = 'default'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("default", c.getString(0))
                assertEquals("Default", c.getString(1))
                assertEquals("#38BDF8", c.getString(2))
                assertEquals(0, c.getInt(3))
                assertEquals("", c.getString(4))
            }

            dbV9.execSQL(
                """
                INSERT INTO vod_downloads (
                    downloadId, profileId, sourceId, itemKind, itemId, seriesId, seasonNumber, episodeNumber,
                    title, subtitle, posterUrl, streamRef, localPath, bytesDownloaded, totalBytes,
                    status, errorDetail, updatedAtEpochMs
                ) VALUES (
                    'dl_v9', 'default', 'src_v8', 'iptv_movie', 'm1', NULL, 0, 0,
                    'Sample Film', 'Movies', '', 'https://cdn.example.com/movie.mp4', '/tmp/movie.mp4',
                    0, 1024, 'QUEUED', '', 1700004000000
                )
                """.trimIndent()
            )
            dbV9.query("SELECT title, status FROM vod_downloads WHERE downloadId = 'dl_v9'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Sample Film", c.getString(0))
                assertEquals("QUEUED", c.getString(1))
            }

            dbV9.execSQL(
                """
                INSERT INTO vod_metadata_cache (
                    cacheKey, tmdbId, imdbId, title, year, overview, posterUrl, backdropUrl,
                    ratingVoteAvg, castJson, directorsJson, genresJson, fetchedAtEpochSec
                ) VALUES (
                    'movie:sample:2024', 12345, 'tt1234567', 'Sample', '2024', 'Overview', '', '',
                    8.2, '[]', '[]', '[]', 1700005000
                )
                """.trimIndent()
            )
            dbV9.query("SELECT tmdbId, ratingVoteAvg FROM vod_metadata_cache WHERE cacheKey = 'movie:sample:2024'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(12345, c.getInt(0))
                assertEquals(8.2, c.getDouble(1), 0.001)
            }
        }
        }
    }

    @Test
    fun migrate9To10_addsPlexColumnsAndOutboxAndRuleTables() {
        val dbName = "dialbird_migration_v9_v10_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 9).use { db ->
            db.execSQL(
                """
                INSERT INTO user_profiles (
                    id, name, avatarColor, isKidsProfile, pinHash, allowedGroupsJson, countryFilterJson, createdAtEpochMs
                ) VALUES (
                    'default', 'Default', '#38BDF8', 0, '', NULL, NULL, 1700000000000
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO vod_downloads (
                    downloadId, profileId, sourceId, itemKind, itemId, seriesId, seasonNumber, episodeNumber,
                    title, subtitle, posterUrl, streamRef, localPath, bytesDownloaded, totalBytes,
                    status, errorDetail, updatedAtEpochMs
                ) VALUES (
                    'dl_v9_keep', 'default', 'src_1', 'iptv_movie', 'm9', NULL, 0, 0,
                    'Preserved Download', 'Movies', '', 'https://cdn.example.com/m9.mp4', '/tmp/m9.mp4',
                    1024, 1024, 'COMPLETED', '', 1700004000000
                )
                """.trimIndent()
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            10,
            true,
            DialbirdDatabase.MIGRATION_9_10,
        ).use { dbV10 ->
            dbV10.query("SELECT id, name, plexHomeUserUuid FROM user_profiles WHERE id = 'default'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("default", c.getString(0))
                assertEquals("Default", c.getString(1))
                assertTrue(c.isNull(2))
            }

            dbV10.query(
                "SELECT title, downloadMode, subtitleSidecarsJson, markersJson, plexServerMachineId, plexUserUuid FROM vod_downloads WHERE downloadId = 'dl_v9_keep'"
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Preserved Download", c.getString(0))
                assertEquals("ORIGINAL", c.getString(1))
                assertEquals("[]", c.getString(2))
                assertEquals("[]", c.getString(3))
                assertEquals("", c.getString(4))
                assertEquals("", c.getString(5))
            }

            dbV10.execSQL(
                """
                INSERT INTO plex_offline_progress_outbox (
                    profileId, plexUserUuid, serverMachineId, ratingKey, positionMs, durationMs, markedWatched, updatedAtEpochMs
                ) VALUES (
                    'default', 'plex-u1', 'srv-1', '9001', 120000, 3600000, 0, 1700006000000
                )
                """.trimIndent()
            )
            dbV10.query("SELECT positionMs, retryCount FROM plex_offline_progress_outbox WHERE ratingKey = '9001'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(120000L, c.getLong(0))
                assertEquals(0, c.getInt(1))
            }

            dbV10.execSQL(
                """
                INSERT INTO plex_download_rules (
                    profileId, serverMachineId, seriesRatingKey, seriesTitle
                ) VALUES (
                    'default', 'srv-1', '5001', 'Severance'
                )
                """.trimIndent()
            )
            dbV10.query("SELECT keepNextUnwatchedCount, autoDeleteWatchedAndSynced, wifiOnly, downloadMode, enabled FROM plex_download_rules WHERE seriesRatingKey = '5001'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(3, c.getInt(0))
                assertEquals(1, c.getInt(1))
                assertEquals(1, c.getInt(2))
                assertEquals("ORIGINAL", c.getString(3))
                assertEquals(1, c.getInt(4))
            }
        }
        }
    }

    @Test
    fun migrate11To12_preservesGuideAndMarksUnknownOwnershipAcrossSources() {
        val name = "dialbird_migration_v11_v12_test.db"
        withTestDb(name) {
        helper.createDatabase(name, 11).use { db ->
            db.execSQL(
                "INSERT INTO epg_programs (sourceId,tvgIdLower,startEpochSec,endEpochSec,title,subtitle," +
                    "description,category,isLive,isNew,iconUrl,normBlob,isSpecificMatchup) " +
                    "VALUES ('src_a','espn.us',100,200,'Preserved A','','','',0,0,'','',0)," +
                    "('src_b','espn.us',100,200,'Preserved B','','','',0,0,'','',0)",
            )
        }
        helper.runMigrationsAndValidate(name, 12, true, DialbirdDatabase.MIGRATION_11_12).use { db ->
            db.query("SELECT sourceId, title, feedKey FROM epg_programs ORDER BY sourceId").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("src_a", cursor.getString(0))
                assertEquals("Preserved A", cursor.getString(1))
                assertEquals(0L, cursor.getLong(2))
                assertTrue(cursor.moveToNext())
                assertEquals("src_b", cursor.getString(0))
                assertEquals("Preserved B", cursor.getString(1))
                assertEquals(0L, cursor.getLong(2))
            }
            // Verify distinct feedKeys coexist on the same (sourceId, tvgIdLower, startEpochSec) after v12 index update.
            db.execSQL(
                "INSERT INTO epg_programs (sourceId,tvgIdLower,startEpochSec,endEpochSec,title,subtitle," +
                    "description,category,isLive,isNew,iconUrl,normBlob,isSpecificMatchup,feedKey) " +
                    "VALUES ('src_a','espn.us',100,200,'Feed 1','','','',0,0,'','',0,101)," +
                    "('src_a','espn.us',100,200,'Feed 2','','','',0,0,'','',0,202)",
            )
            db.query("SELECT COUNT(*) FROM epg_programs WHERE sourceId='src_a' AND tvgIdLower='espn.us'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(3, c.getInt(0))
            }
        }
        }
    }

    @Test
    fun migrate12To13_createsStagingTablesPurgesOrphanedStagingAndPreservesLiveRows() {
        val dbName = "dialbird_migration_v12_v13_test.db"
        withTestDb(dbName) {
            helper.createDatabase(dbName, 12).use { db ->
                db.execSQL(
                    """
                    INSERT INTO playlist_sources (
                        id, name, sourceType, classificationMode, priority, maxConnections,
                        includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                        enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                        lastSyncError, playlistEtag, playlistLastModified, epgEtag,
                        epgLastModified, serverTimezone
                    ) VALUES (
                        'src12', 'Main IPTV', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2,
                        0, 0, '', 0, 1, 1000, 1, 1, '', '', '', '', '', 'UTC'
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO channels (
                        channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                        logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                        catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                    ) VALUES
                        ('ch12', 'src12', 'ref12', 'espn.us', 'espn.us', 'ESPN', 'ESPN HD', 'Sports', 'Sports', 'visible', '', 'ESPN', 'ESPN', 'espn', 'espn', 2, 1080, 0, '', 0, '', '', '', 'espn', ' espn ', 0),
                        ('__stg__ch12', 'src12__staging', 'ref_stg', 'espn.us', 'espn.us', 'ESPN', 'Orphan Staged', 'Sports', 'Sports', 'visible', '', 'ESPN', 'ESPN', 'espn', 'espn', 2, 1080, 0, '', 0, '', '', '', 'orphan', ' orphan ', 0)
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src12', 'espn.us', 1000, 2000, 'Live Game', '', '', 'Sports', 1, 0, '', 'live game', 0, 101), " +
                        "('src12__staging', 'espn.us', 1000, 2000, 'Orphan Staged Show', '', '', 'Sports', 0, 0, '', 'orphan staged', 0, 101)",
                )
            }

            helper.runMigrationsAndValidate(
                dbName,
                13,
                true,
                DialbirdDatabase.MIGRATION_12_13,
            ).use { dbV13 ->
                dbV13.query("SELECT channelId, title FROM channels ORDER BY channelId").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("ch12", c.getString(0))
                    assertEquals("ESPN HD", c.getString(1))
                    assertFalse("Orphaned legacy staging channel must be purged", c.moveToNext())
                }
                dbV13.query("SELECT sourceId, title, feedKey FROM epg_programs").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("src12", c.getString(0))
                    assertEquals("Live Game", c.getString(1))
                    assertEquals(101L, c.getLong(2))
                    assertFalse("Orphaned legacy staging EPG row must be purged", c.moveToNext())
                }
                dbV13.execSQL(
                    """
                    INSERT INTO channels_staging (
                        channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                        logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                        catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                    ) VALUES (
                        'ch12_stg', 'src12__staging', 'ref_stg', '', '', '', 'Staged Row', '', '', 'visible',
                        '', '', '', '', '', 1, 720, 0, '', 0, '', '', '', '', ' ', 0
                    )
                    """.trimIndent(),
                )
                dbV13.execSQL(
                    "INSERT INTO epg_programs_staging (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src12__staging', 'espn.us', 2000, 3000, 'Staged Game', '', '', 'Sports', 0, 0, '', 'staged game', 0, 101)",
                )
                dbV13.query("SELECT title FROM channels_staging WHERE channelId = 'ch12_stg'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("Staged Row", c.getString(0))
                }
                dbV13.query("SELECT title FROM epg_programs_staging WHERE sourceId = 'src12__staging'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("Staged Game", c.getString(0))
                }
            }
        }
    }

    @Test
    fun migrate13To14_addsCatchupIdAndFeedIndexAndClearsEpgValidators() {
        val dbName = "dialbird_migration_v13_v14_test.db"
        withTestDb(dbName) {
            helper.createDatabase(dbName, 13).use { db ->
                db.execSQL(
                    """
                    INSERT INTO playlist_sources (
                        id, name, sourceType, classificationMode, priority, maxConnections,
                        includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                        enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                        lastSyncError, playlistEtag, playlistLastModified, epgEtag,
                        epgLastModified, serverTimezone
                    ) VALUES (
                        'src13', 'V13 IPTV', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2,
                        0, 0, '', 0, 1, 1000, 1, 1, '', 'p-etag', 'p-lm', 'e-etag', 'e-lm', 'UTC'
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT INTO extra_epg_sources (id, name, epgUrl, enabled, etag, lastSyncEpochSec, programCount) VALUES " +
                        "('ex13', 'Extra 13', 'https://example.invalid/epg.xml', 1, 'extra-etag', 1000, 5)",
                )
                db.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src13', 'espn.us', 1000, 2000, 'V13 Match', '', '', 'Sports', 1, 0, '', 'v13 match', 0, 55)",
                )
                db.execSQL(
                    "INSERT INTO epg_programs_staging (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src13__staging', 'espn.us', 2000, 3000, 'V13 Staged', '', '', 'Sports', 0, 0, '', 'v13 staged', 0, 55)",
                )
            }

            helper.runMigrationsAndValidate(
                dbName,
                14,
                true,
                DialbirdDatabase.MIGRATION_13_14,
            ).use { dbV14 ->
                dbV14.query("SELECT title, feedKey, catchupId FROM epg_programs WHERE sourceId = 'src13'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("V13 Match", c.getString(0))
                    assertEquals(55L, c.getLong(1))
                    assertEquals("", c.getString(2))
                }
                dbV14.query("SELECT title, catchupId FROM epg_programs_staging WHERE sourceId = 'src13__staging'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("V13 Staged", c.getString(0))
                    assertEquals("", c.getString(1))
                }
                dbV14.query("SELECT playlistEtag, epgEtag, epgLastModified FROM playlist_sources WHERE id = 'src13'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("p-etag", c.getString(0))
                    assertEquals("", c.getString(1))
                    assertEquals("", c.getString(2))
                }
                dbV14.query("SELECT etag FROM extra_epg_sources WHERE id = 'ex13'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("", c.getString(0))
                }
                val epgIndexes = HashSet<String>()
                dbV14.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'epg_programs' AND sql IS NOT NULL").use { c ->
                    while (c.moveToNext()) epgIndexes.add(c.getString(0))
                }
                assertTrue("index_epg_programs_sourceId_feedKey_startEpochSec_endEpochSec" in epgIndexes)
            }
        }
    }

    @Test
    fun migrateAll_1To23_endToEndWithRuntimeRoomOpenAndEpgFtsTriggers() {
        val dbName = "dialbird_migration_v1_to_v23_e2e.db"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(dbName)
        try {
            helper.createDatabase(dbName, 1).use { db ->
                db.execSQL(
                    """
                    INSERT INTO playlist_sources (
                        id, name, sourceType, classificationMode, priority, maxConnections,
                        includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                        enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                        lastSyncError, accountExpiryEpochSec, playlistEtag, playlistLastModified,
                        epgEtag, epgLastModified, serverTimezone
                    ) VALUES (
                        'src_e2e', 'E2E M3U', 'M3U_PLAYLIST', 'RAW_PROVIDER_SMART_FILTER', 0, 2,
                        0, 0, 'Dialbird/3.5', 0,
                        1, 1700000000, 12, 50,
                        '', NULL, '', '',
                        '', '', 'UTC'
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO epg_programs (
                        sourceId, tvgIdLower, startEpochSec, endEpochSec, title,
                        subtitle, description, category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup
                    ) VALUES (
                        'src_e2e', 'bbc.uk', 1700000000, 1700003600, 'World Cup Final',
                        'Live', 'Match coverage', 'Sports', 1, 1, '', 'world cup final', 1
                    )
                    """.trimIndent(),
                )
            }

            helper.runMigrationsAndValidate(
                dbName,
                23,
                true,
                *DialbirdDatabase.ALL_MIGRATIONS,
            ).use { migrated ->
                DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggers(migrated, -8000)
                migrated.query("SELECT id, name, rawLineupDigest FROM playlist_sources WHERE id = 'src_e2e'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("E2E M3U", c.getString(1))
                    assertEquals("", c.getString(2))
                }
                val channelIndexes = HashSet<String>()
                migrated.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'channels' AND sql IS NOT NULL").use { c ->
                    while (c.moveToNext()) channelIndexes.add(c.getString(0))
                }
                assertFalse("index_channels_sourceId" in channelIndexes)
                assertTrue("index_channels_sourceId_channelId" in channelIndexes)
                val epgIndexes = HashSet<String>()
                migrated.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'epg_programs' AND sql IS NOT NULL").use { c ->
                    while (c.moveToNext()) epgIndexes.add(c.getString(0))
                }
                assertFalse("index_epg_programs_tvgIdLower_startEpochSec_endEpochSec" in epgIndexes)
                assertTrue("index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId" in epgIndexes)
                assertTrue("index_epg_programs_sourceId_endEpochSec_tvgIdLower" in epgIndexes)
                migrated.query(
                    "SELECT e.title, e.feedKey FROM epg_programs e WHERE e.id IN (SELECT docid FROM epg_programs_fts WHERE epg_programs_fts MATCH 'world*')",
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("World Cup Final", c.getString(0))
                    assertEquals(0L, c.getLong(1))
                }
            }

            // Open the fully migrated v22 database with Room.databaseBuilder to verify runtime schema compatibility & FTS triggers.
            val roomDb = Room.databaseBuilder(context, DialbirdDatabase::class.java, dbName)
                .addMigrations(*DialbirdDatabase.ALL_MIGRATIONS)
                .build()
            try {
                runBlocking {
                    val sources = roomDb.playlistSourceDao().getAll()
                    assertTrue(sources.any { it.id == "src_e2e" && it.rawLineupDigest == "" })
                    val defaultProfile = roomDb.userProfileDao().getById("default")
                    assertEquals("default", defaultProfile?.id)
                    // Insert a new v22 EPG row and verify FTS index triggers index it cleanly.
                    roomDb.epgProgramDao().insertBatch(
                        listOf(
                            com.dialbird.app.data.db.EpgProgramEntity(
                                sourceId = "src_e2e",
                                tvgIdLower = "bbc.uk",
                                startEpochSec = 1700003600L,
                                endEpochSec = 1700007200L,
                                title = "Postgame Analysis",
                                normBlob = "postgame analysis",
                                feedKey = 77L,
                            ),
                        ),
                    )
                    val ftsHits = roomDb.epgProgramDao().searchProgramsForAutoDvrFts(
                        ftsQuery = "postgame*",
                        windowStartSec = 1700000000L,
                        windowEndSec = 1700010000L,
                        limit = 10,
                    )
                    assertTrue("Expected FTS trigger to index newly inserted v22 EPG row", ftsHits.any { it.title == "Postgame Analysis" && it.feedKey == 77L })
                }
            } finally {
                roomDb.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrate10To11_addsM3uExtensionColumnsAndClearsM3uValidators() {
        val dbName = "dialbird_migration_v10_v11_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 10).use { db ->
            db.execSQL(
                """
                INSERT INTO playlist_sources (
                    id, name, sourceType, classificationMode, priority, maxConnections, includeUnmatchedGroups,
                    includeSportsReplayVod, userAgent, epgOffsetMinutes, enabled, lastSyncEpochSec, lastSyncChannelCount,
                    lastSyncEpgCount, lastSyncError, playlistEtag, playlistLastModified, epgEtag, epgLastModified, serverTimezone
                ) VALUES
                    ('m3u', 'M3U', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 0, 0, 0, '', 'etag-1', 'lm-1', 'e', 'l', ''),
                    ('xt', 'XT', 'XTREAM', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 0, 0, 0, '', 'keep', 'keep-lm', 'e', 'l', '')
                """.trimIndent()
            )
            db.execSQL(
                """
                INSERT INTO channels (
                    channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                    logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                    catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                ) VALUES (
                    'ch1', 'm3u', 'ref', '', '', '', 'Kept', '', '', 'visible', '', '', '', '', '', 1, 720, 0,
                    '', 0, '', '', '', '', ' ', 0
                )
                """.trimIndent()
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            11,
            true,
            DialbirdDatabase.MIGRATION_10_11,
        ).use { dbV11 ->
            dbV11.query("SELECT title, tvgShiftMinutes, catchupCorrectionMinutes, streamHeadersRef FROM channels WHERE channelId = 'ch1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Kept", c.getString(0))
                assertEquals(0, c.getInt(1))
                assertEquals(0, c.getInt(2))
                assertEquals("", c.getString(3))
            }
            dbV11.query("SELECT id, playlistEtag, playlistLastModified FROM playlist_sources ORDER BY id").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("m3u", c.getString(0))
                assertEquals("", c.getString(1))
                assertEquals("", c.getString(2))
                assertTrue(c.moveToNext())
                assertEquals("xt", c.getString(0))
                assertEquals("keep", c.getString(1))
                assertEquals("keep-lm", c.getString(2))
            }
        }
        }
    }

    @Test
    fun migrate14To15AddsIsAdultColumnToChannelsAndStaging() {
        val dbName = "dialbird_migration_v14_v15_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 14).use { db ->
            db.execSQL(
                """
                INSERT INTO channels (
                    channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                    logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                    catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                ) VALUES (
                    'ch14', 'src1', 'ref', '', '', '', 'Legacy Channel', 'General', 'General', 'visible', '', '', '', '', '', 1, 720, 0,
                    '', 0, '', '', '', '', ' ', 0
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO channels_staging (
                    channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                    logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                    catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                ) VALUES (
                    'ch14_stg', 'src1__staging', 'ref', '', '', '', 'Staged Channel', 'General', 'General', 'visible', '', '', '', '', '', 1, 720, 0,
                    '', 0, '', '', '', '', ' ', 0
                )
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            15,
            true,
            DialbirdDatabase.MIGRATION_14_15,
        ).use { dbV15 ->
            dbV15.query("SELECT title, isAdult FROM channels WHERE channelId = 'ch14'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Legacy Channel", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
            dbV15.query("SELECT title, isAdult FROM channels_staging WHERE channelId = 'ch14_stg'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Staged Channel", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
        }
        }
    }

    @Test
    fun migrate15To16_addsXmltvMetadataBackupChainsOfflineArtAndAutoDvrColumns() {
        val dbName = "dialbird_migration_v15_v16_test.db"
        withTestDb(dbName) {
            helper.createDatabase(dbName, 15).use { db ->
                db.execSQL(
                    """
                    INSERT INTO playlist_sources (
                        id, name, sourceType, classificationMode, priority, maxConnections,
                        includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                        enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                        lastSyncError, playlistEtag, playlistLastModified, epgEtag,
                        epgLastModified, serverTimezone
                    ) VALUES (
                        'src15', 'V15 IPTV', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2,
                        0, 0, '', 0, 1, 1000, 1, 1, '', 'keep-p', 'keep-plm', 'old-epg', 'old-elm', 'UTC'
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT INTO extra_epg_sources (id, name, epgUrl, enabled, etag, lastSyncEpochSec, programCount) VALUES " +
                        "('ex15', 'Extra 15', 'https://example.invalid/epg15.xml', 1, 'old-extra', 1000, 10)",
                )
                db.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey, catchupId) VALUES " +
                        "('src15', 'espn.us', 1000, 2000, 'V15 Program', '', '', 'Sports', 1, 0, '', 'v15 program', 0, 7, 'cid-1')",
                )
                db.execSQL(
                    "INSERT INTO epg_programs_staging (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey, catchupId) VALUES " +
                        "('src15__staging', 'espn.us', 2000, 3000, 'V15 Staged', '', '', 'Sports', 0, 0, '', 'v15 staged', 0, 7, 'cid-2')",
                )
                db.execSQL(
                    "INSERT INTO channel_prefs (channelId, hidden, customEpgTvgId, epgOffsetMinutes, preferredVideoDecoder, " +
                        "preferredAudioMode, audioOffsetMs, customSortOrder, backupChannelId) VALUES " +
                        "('ch15', 0, '', 0, 'AUTO', 'AUTO', 0, 0, 'ch15_bak')",
                )
                db.execSQL(
                    """
                    INSERT INTO vod_downloads (
                        downloadId, profileId, sourceId, itemKind, itemId, seasonNumber, episodeNumber,
                        title, subtitle, posterUrl, streamRef, localPath, status, errorDetail
                    ) VALUES (
                        'dl15', 'default', 'src15', 'iptv_movie', 'm15', 0, 0,
                        'V15 Movie', '', '', 'https://example.invalid/m15.mp4', '/tmp/m15.mp4', 'COMPLETED', ''
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT INTO auto_dvr_rules (id, label, ruleType, matchQuery, channelId, prePaddingMinutes, postPaddingMinutes, enabled, createdAtEpochMs) VALUES " +
                        "('rule15', 'Sports Rule', 'TITLE', 'Finals', 'ch15', 2, 5, 1, 1700000000000)",
                )
            }

            helper.runMigrationsAndValidate(
                dbName,
                16,
                true,
                DialbirdDatabase.MIGRATION_15_16,
            ).use { dbV16 ->
                dbV16.query(
                    "SELECT title, catchupId, contentRating, isPreviouslyShown, isPremiere, originalAirDate FROM epg_programs WHERE sourceId = 'src15'",
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("V15 Program", c.getString(0))
                    assertEquals("cid-1", c.getString(1))
                    assertEquals("", c.getString(2))
                    assertEquals(0, c.getInt(3))
                    assertEquals(0, c.getInt(4))
                    assertEquals("", c.getString(5))
                }
                dbV16.query(
                    "SELECT title, contentRating, isPreviouslyShown, isPremiere, originalAirDate FROM epg_programs_staging WHERE sourceId = 'src15__staging'",
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("V15 Staged", c.getString(0))
                    assertEquals("", c.getString(1))
                    assertEquals(0, c.getInt(2))
                    assertEquals(0, c.getInt(3))
                    assertEquals("", c.getString(4))
                }
                dbV16.query("SELECT backupChannelId, backupChannelIdsJson FROM channel_prefs WHERE channelId = 'ch15'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("ch15_bak", c.getString(0))
                    assertEquals("[]", c.getString(1))
                }
                dbV16.query("SELECT title, localPosterPath, localBackdropPath FROM vod_downloads WHERE downloadId = 'dl15'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("V15 Movie", c.getString(0))
                    assertEquals("", c.getString(1))
                    assertEquals("", c.getString(2))
                }
                dbV16.query(
                    "SELECT label, newOnly, recurrenceRule, recurrenceStartMinutes, recurrenceDurationMinutes FROM auto_dvr_rules WHERE id = 'rule15'",
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("Sports Rule", c.getString(0))
                    assertEquals(0, c.getInt(1))
                    assertEquals("", c.getString(2))
                    assertEquals(-1, c.getInt(3))
                    assertEquals(0, c.getInt(4))
                }
                dbV16.query("SELECT playlistEtag, epgEtag, epgLastModified FROM playlist_sources WHERE id = 'src15'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("keep-p", c.getString(0))
                    assertEquals("", c.getString(1))
                    assertEquals("", c.getString(2))
                }
                dbV16.query("SELECT etag FROM extra_epg_sources WHERE id = 'ex15'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("", c.getString(0))
                }
                val epgIndexes = HashSet<String>()
                dbV16.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'epg_programs' AND sql IS NOT NULL").use { c ->
                    while (c.moveToNext()) epgIndexes.add(c.getString(0))
                }
                assertFalse("index_epg_programs_sourceId" in epgIndexes)
            }
        }
    }

    @Test
    fun migrate16To17DropsUnusedChannelIndexesAndKeepsChannels() {
        val dbName = "dialbird_migration_v16_v17_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 16).use { db ->
            db.execSQL(
                """
                INSERT INTO channels (
                    channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                    logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                    catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                ) VALUES (
                    'ch16', 'src1', 'ref', '', '', '', 'Channel Four', 'Local', 'Local TV', 'visible', '', 'KDFW', 'FOX', 'fox:kdfw', 'fox', 1, 720, 0,
                    '', 0, '', '', '', '', ' ', 0
                )
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            17,
            true,
            DialbirdDatabase.MIGRATION_16_17,
        ).use { dbV17 ->
            val indexes = HashSet<String>()
            dbV17.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'channels' AND sql IS NOT NULL").use { c ->
                while (c.moveToNext()) indexes.add(c.getString(0))
            }
            assertEquals(
                setOf(
                    "index_channels_sourceId_visibility_bucket",
                    "index_channels_canonicalKey",
                    "index_channels_tvgIdLower",
                    "index_channels_visibility_sortOrder",
                ),
                indexes,
            )
            dbV17.query("SELECT callSign, network, secondaryNetworkKey FROM channels WHERE channelId = 'ch16'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("KDFW", c.getString(0))
                assertEquals("FOX", c.getString(1))
                assertEquals("fox", c.getString(2))
            }
        }
        }
    }

    @Test
    fun migrate17To18KeepsWatchProgressAndLeavesItsRatingBlank() {
        val dbName = "dialbird_migration_v17_v18_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 17).use { db ->
            db.execSQL(
                "INSERT INTO playback_progress (itemKey, itemType, itemId, title, channelId, positionMs, durationMs, updatedAtEpochMs, profileId) " +
                    "VALUES ('catchup:ch1:1000', 'catchup', 'ch1:1000', 'Saved', 'ch1', 600000, 3600000, 5, 'kids')",
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            18,
            true,
            DialbirdDatabase.MIGRATION_17_18,
        ).use { dbV18 ->
            dbV18.query("SELECT title, positionMs, updatedAtEpochMs, profileId, contentRating FROM playback_progress").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Saved", c.getString(0))
                assertEquals(600_000L, c.getLong(1))
                assertEquals(5L, c.getLong(2))
                assertEquals("kids", c.getString(3))
                assertEquals("", c.getString(4))
            }
        }
        }
    }

    @Test
    fun migrate18To19DropsUnusedIndexesAndKeepsTheGuide() {
        val dbName = "dialbird_migration_v18_v19_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 18).use { db ->
            db.execSQL(
                "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                    "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                    "('src1', 'four.us', 1000, 2000, 'Evening News', '', '', 'News', 0, 0, '', 'evening news', 0, 202)",
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            19,
            true,
            DialbirdDatabase.MIGRATION_18_19,
        ).use { dbV19 ->
            dbV19.query(
                "SELECT (SELECT title FROM epg_programs), COUNT(*) FROM sqlite_master " +
                    "WHERE name IN ('index_channels_visibility_sortOrder', 'index_epg_programs_staging_sourceId_feedKey')",
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Evening News", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
        }
        }
    }

    @Test
    fun migrate19To20ReplacesEpgIndexesAddsRawLineupDigestAndKeepsRows() {
        val dbName = "dialbird_migration_v19_v20_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 19).use { db ->
            val v19Indexes = HashSet<String>()
            db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'epg_programs' AND sql IS NOT NULL").use { c ->
                while (c.moveToNext()) v19Indexes.add(c.getString(0))
            }
            assertTrue("index_epg_programs_tvgIdLower_startEpochSec_endEpochSec" in v19Indexes)

            db.execSQL(
                """
                INSERT INTO playlist_sources (
                    id, name, sourceType, classificationMode, priority, maxConnections,
                    includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                    enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                    lastSyncError, playlistEtag, playlistLastModified, epgEtag,
                    epgLastModified, serverTimezone, lineupDigest
                ) VALUES (
                    'src_v19', 'Primary M3U', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 1, 2,
                    0, 0, 'Dialbird/3.8.1', 0,
                    1, 1700000000, 15, 40,
                    '', 'etag-p', 'lm-p', 'etag-e',
                    'lm-e', 'UTC', '1:abc'
                )
                """.trimIndent(),
            )
            db.execSQL(
                "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                    "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                    "('src_v19', 'espn.us', 1700000000, 1700003600, 'SportsCenter', 'Live', 'Highlights', 'Sports', 1, 0, '', 'sportscenter', 0, 7), " +
                    "('src_v19', 'nbc.us', 1700003600, 1700007200, 'Nightly News', '', 'Top stories', 'News', 0, 1, '', 'nightly news', 0, 12)",
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            20,
            true,
            DialbirdDatabase.MIGRATION_19_20,
        ).use { dbV20 ->
            val v20Indexes = HashSet<String>()
            dbV20.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'epg_programs' AND sql IS NOT NULL").use { c ->
                while (c.moveToNext()) v20Indexes.add(c.getString(0))
            }
            assertFalse("index_epg_programs_tvgIdLower_startEpochSec_endEpochSec" in v20Indexes)
            assertTrue("index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId" in v20Indexes)
            assertTrue("index_epg_programs_sourceId_endEpochSec_tvgIdLower" in v20Indexes)
            assertEquals(
                setOf(
                    "index_epg_programs_endEpochSec_startEpochSec",
                    "index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId",
                    "index_epg_programs_sourceId_endEpochSec_tvgIdLower",
                    "index_epg_programs_sourceId_feedKey_startEpochSec_endEpochSec",
                ),
                v20Indexes,
            )

            dbV20.query(
                "SELECT id, name, lineupDigest, rawLineupDigest, playlistEtag, epgEtag FROM playlist_sources WHERE id = 'src_v19'",
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("src_v19", c.getString(0))
                assertEquals("Primary M3U", c.getString(1))
                assertEquals("1:abc", c.getString(2))
                assertEquals("", c.getString(3))
                assertEquals("etag-p", c.getString(4))
                assertEquals("etag-e", c.getString(5))
                assertFalse(c.moveToNext())
            }

            dbV20.query(
                "SELECT sourceId, tvgIdLower, startEpochSec, endEpochSec, title, feedKey FROM epg_programs ORDER BY startEpochSec",
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("src_v19", c.getString(0))
                assertEquals("espn.us", c.getString(1))
                assertEquals(1700000000L, c.getLong(2))
                assertEquals(1700003600L, c.getLong(3))
                assertEquals("SportsCenter", c.getString(4))
                assertEquals(7L, c.getLong(5))

                assertTrue(c.moveToNext())
                assertEquals("src_v19", c.getString(0))
                assertEquals("nbc.us", c.getString(1))
                assertEquals(1700003600L, c.getLong(2))
                assertEquals(1700007200L, c.getLong(3))
                assertEquals("Nightly News", c.getString(4))
                assertEquals(12L, c.getLong(5))
                assertFalse(c.moveToNext())
            }
        }
        }
    }

    @Test
    fun migrate20To21_addsAutoRuleIdAndIndexesWhilePreservingRecordingsAndChannels() {
        val dbName = "dialbird_migration_v20_v21_test.db"
        withTestDb(dbName) {
            helper.createDatabase(dbName, 20).use { db ->
                db.execSQL(
                    """
                    INSERT INTO recordings (
                        id, channelId, sourceId, channelTitle, groupKey, feedKey, title, startMs, endMs,
                        status, detail, prePaddingMinutes, postPaddingMinutes, smbRelativePath, contentRating
                    ) VALUES
                        ('rec20_saved', 'ch20', 'src20', 'ESPN', 'Sports', 'espn', 'Championship Final', 1000, 2000,
                         'Complete', '', 3, 7, 'Sports/Final.ts', 'TV-PG'),
                        ('rec20_old', 'ch20', 'src20', 'ESPN', 'Sports', 'espn', 'Dismissed Replay', 3000, 4000,
                         'Dismissed', '', 0, 0, NULL, '')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO channels (
                        channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                        logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                        catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                    ) VALUES (
                        'ch20', 'src20', 'ref20', 'espn.us', 'espn.us', 'ESPN', 'ESPN HD', 'Sports', 'Sports', 'visible',
                        '', 'ESPN', 'ESPN', 'espn:hd', '', 2, 1080, 0,
                        '', 0, '', '', '', 'espn hd', ' espn hd ', 1
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT INTO epg_programs (sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, " +
                        "category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey) VALUES " +
                        "('src20', 'espn.us', 1700000000, 1700003600, 'Pregame Show', '', '', 'Sports', 1, 0, '', 'pregame show', 0, 9)",
                )
            }

            helper.runMigrationsAndValidate(
                dbName,
                21,
                true,
                DialbirdDatabase.MIGRATION_20_21,
            ).use { dbV21 ->
                dbV21.query(
                    "SELECT id, title, status, prePaddingMinutes, postPaddingMinutes, smbRelativePath, contentRating, autoRuleId " +
                        "FROM recordings ORDER BY startMs",
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("rec20_saved", c.getString(0))
                    assertEquals("Championship Final", c.getString(1))
                    assertEquals("Complete", c.getString(2))
                    assertEquals(3, c.getInt(3))
                    assertEquals(7, c.getInt(4))
                    assertEquals("Sports/Final.ts", c.getString(5))
                    assertEquals("TV-PG", c.getString(6))
                    assertTrue(c.isNull(7))

                    assertTrue(c.moveToNext())
                    assertEquals("rec20_old", c.getString(0))
                    assertEquals("Dismissed", c.getString(2))
                    assertTrue(c.isNull(7))
                    assertFalse(c.moveToNext())
                }
                dbV21.query("SELECT sourceId, title FROM channels WHERE channelId = 'ch20'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("src20", c.getString(0))
                    assertEquals("ESPN HD", c.getString(1))
                }
                dbV21.query("SELECT title FROM epg_programs WHERE sourceId = 'src20'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("Pregame Show", c.getString(0))
                }
                val channelIndexes = HashSet<String>()
                dbV21.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'channels' AND sql IS NOT NULL").use { c ->
                    while (c.moveToNext()) channelIndexes.add(c.getString(0))
                }
                assertTrue("index_channels_sourceId_channelId" in channelIndexes)
                assertTrue("index_channels_sourceId" in channelIndexes)
                val epgIndexes = HashSet<String>()
                dbV21.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'epg_programs' AND sql IS NOT NULL").use { c ->
                    while (c.moveToNext()) epgIndexes.add(c.getString(0))
                }
                assertTrue("index_epg_programs_startEpochSec" in epgIndexes)
            }
        }
    }

    @Test
    fun migrate21To22() {
        val dbName = "dialbird_migration_v21_v22_test.db"
        withTestDb(dbName) {
        helper.createDatabase(dbName, 21).use { db ->
            val v21Indexes = HashSet<String>()
            db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'channels' AND sql IS NOT NULL").use { c ->
                while (c.moveToNext()) v21Indexes.add(c.getString(0))
            }
            assertTrue("index_channels_sourceId" in v21Indexes)

            db.execSQL(
                """
                INSERT INTO channels (
                    channelId, sourceId, streamRef, tvgId, tvgIdLower, tvgName, title, rawGroup, bucket, visibility,
                    logoUrl, callSign, network, canonicalKey, secondaryNetworkKey, fpsTier, heightPx, hasCatchup,
                    catchupType, catchupDays, catchupSource, streamUserAgent, streamReferer, normBlob, paddedBlob, sortOrder
                ) VALUES (
                    'ch21', 'src21', 'ref21', 'espn.us', 'espn.us', 'ESPN', 'ESPN HD', 'Sports', 'Sports', 'visible',
                    '', 'ESPN', 'ESPN', 'espn:hd', '', 2, 1080, 0,
                    '', 0, '', '', '', 'espn hd', ' espn hd ', 1
                )
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(
            dbName,
            22,
            true,
            DialbirdDatabase.MIGRATION_21_22,
        ).use { dbV22 ->
            val v22Indexes = HashSet<String>()
            dbV22.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'channels' AND sql IS NOT NULL").use { c ->
                while (c.moveToNext()) v22Indexes.add(c.getString(0))
            }
            assertFalse("index_channels_sourceId" in v22Indexes)
            assertEquals(
                setOf(
                    "index_channels_sourceId_visibility_bucket",
                    "index_channels_sourceId_channelId",
                    "index_channels_canonicalKey",
                    "index_channels_tvgIdLower",
                ),
                v22Indexes,
            )

            dbV22.query("SELECT sourceId, title FROM channels WHERE channelId = 'ch21'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("src21", c.getString(0))
                assertEquals("ESPN HD", c.getString(1))
                assertFalse(c.moveToNext())
            }
        }
        }
    }

    @Test
    fun migrate22To23_addsUnifiedV23TablesColumnsIndexesAndBackfillsOutboxAndValidators() {
        val dbName = "dialbird_migration_v22_v23_test.db"
        withTestDb(dbName) {
            helper.createDatabase(dbName, 22).use { db ->
                db.execSQL(
                    """
                    INSERT INTO playlist_sources (
                        id, name, sourceType, classificationMode, priority, maxConnections,
                        includeUnmatchedGroups, includeSportsReplayVod, userAgent, epgOffsetMinutes,
                        enabled, lastSyncEpochSec, lastSyncChannelCount, lastSyncEpgCount,
                        lastSyncError, playlistEtag, playlistLastModified, epgEtag,
                        epgLastModified, serverTimezone, lineupDigest, rawLineupDigest
                    ) VALUES
                        ('m3u22', 'M3U', 'M3U_PLAYLIST', 'CURATED_PASSTHROUGH', 0, 1, 0, 0, '', 0, 1, 0, 1, 0, '', 'etag-m', 'lm-m', 'ee', 'elm', '', 'ld-m', 'rld-m'),
                        ('xt22', 'XT', 'XTREAM', 'CURATED_PASSTHROUGH', 1, 1, 0, 0, '', 0, 1, 0, 1, 0, '', 'etag-x', 'lm-x', 'ee', 'elm', '', 'ld-x', 'rld-x')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO plex_offline_progress_outbox (
                        profileId, plexUserUuid, serverMachineId, ratingKey, positionMs, durationMs,
                        markedWatched, updatedAtEpochMs, syncedAtEpochMs, retryCount, lastError
                    ) VALUES
                        ('default', 'u1', 'srv1', 'k_pending', 1000, 5000, 0, 100, NULL, 0, ''),
                        ('default', 'u1', 'srv1', 'k_synced', 2000, 5000, 1, 101, 200, 0, ''),
                        ('default', 'u1', 'srv1', 'k_abandoned', 3000, 5000, 0, 102, NULL, 10, 'abandoned')
                    """.trimIndent(),
                )
            }

            helper.runMigrationsAndValidate(
                dbName,
                23,
                true,
                DialbirdDatabase.MIGRATION_22_23,
            ).use { dbV23 ->
                dbV23.query("SELECT ratingKey, syncState, actionType FROM plex_offline_progress_outbox ORDER BY ratingKey").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("k_abandoned", c.getString(0))
                    assertEquals("ABANDONED", c.getString(1))
                    assertEquals("PROGRESS", c.getString(2))
                    assertTrue(c.moveToNext())
                    assertEquals("k_pending", c.getString(0))
                    assertEquals("PENDING", c.getString(1))
                    assertTrue(c.moveToNext())
                    assertEquals("k_synced", c.getString(0))
                    assertEquals("SYNCED", c.getString(1))
                    assertFalse(c.moveToNext())
                }
                dbV23.query("SELECT id, playlistEtag, lineupDigest, rawLineupDigest FROM playlist_sources ORDER BY id").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("m3u22", c.getString(0))
                    assertEquals("", c.getString(1))
                    assertEquals("", c.getString(2))
                    assertEquals("", c.getString(3))
                    assertTrue(c.moveToNext())
                    assertEquals("xt22", c.getString(0))
                    assertEquals("etag-x", c.getString(1))
                    assertEquals("ld-x", c.getString(2))
                    assertEquals("rld-x", c.getString(3))
                }
            }
        }
    }

    @Test
    fun migrate23To24_addsInferredEndOutboxRevisionDestinationBindingAndExternalIds() {
        val dbName = "migration-test-23-24"
        withTestDb(dbName) {
            helper.createDatabase(dbName, 23).use { db ->
                db.execSQL(
                    """
                    INSERT INTO epg_programs (
                        sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description,
                        category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey,
                        catchupId, contentRating, isPreviouslyShown, isPremiere, originalAirDate
                    ) VALUES ('s23', 'ch181', 1000, 4600, 'Zero Dur', '', '', '', 0, 0, '', '', 0, 1, '', '', 0, 0, '')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO epg_programs_staging (
                        sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description,
                        category, isLive, isNew, iconUrl, normBlob, isSpecificMatchup, feedKey,
                        catchupId, contentRating, isPreviouslyShown, isPremiere, originalAirDate
                    ) VALUES ('s23__staging', 'ch181', 1000, 4600, 'Staged Show', '', '', '', 0, 0, '', '', 0, 1, '', '', 0, 0, '')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO plex_offline_progress_outbox (
                        profileId, plexUserUuid, serverMachineId, ratingKey, positionMs, durationMs,
                        markedWatched, updatedAtEpochMs, syncedAtEpochMs, retryCount, lastError
                    ) VALUES ('default', 'u1', 'srv1', 'item1', 60000, 3600000, 0, 10000, NULL, 1, 'err')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO dispatcharr_pending_bookings (
                        requestId, sourceId, channelId, programTitle, rawStartEpochSec, rawEndEpochSec,
                        paddedStartEpochSec, paddedEndEpochSec, submittedAtEpochMs, status, matchedRecordingId, lastError
                    ) VALUES ('req-23', 'disp-1', 42, 'Match', 1000, 4600, 900, 5200, 5000, 'CHECKING', NULL, '')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO recordings (
                        id, channelId, sourceId, channelTitle, groupKey, feedKey, title, startMs, endMs, status, detail
                    ) VALUES ('r23', 'ch1', 's23', 'Ch1', 'News', 'f1', 'News', 1000, 2000, 'Scheduled', '')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO local_media_editions (
                        editionId, rootId, workGroupKey, title, cutLabel, year, durationMs,
                        orderedPartAssetIdsJson, matchConfidence, availabilityStatus, updatedAtEpochMs
                    ) VALUES ('ed-23', 'root-1', 'wg1', 'Film', '', 2024, 5400000, '[]', 'EXACT', 'AVAILABLE', 1000)
                    """.trimIndent(),
                )
            }

            helper.runMigrationsAndValidate(
                dbName,
                24,
                true,
                DialbirdDatabase.MIGRATION_23_24,
            ).use { dbV24 ->
                dbV24.query("SELECT isEndTimeInferred FROM epg_programs WHERE tvgIdLower = 'ch181'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(0, c.getInt(0))
                }
                dbV24.query("SELECT isEndTimeInferred FROM epg_programs_staging WHERE tvgIdLower = 'ch181'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(0, c.getInt(0))
                }
                dbV24.query("SELECT lastAttemptEpochMs, queueRevision FROM plex_offline_progress_outbox WHERE ratingKey = 'item1'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(0L, c.getLong(0))
                    assertEquals(0L, c.getLong(1))
                }
                dbV24.query("SELECT destinationBindingKey FROM dispatcharr_pending_bookings WHERE requestId = 'req-23'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("", c.getString(0))
                }
                dbV24.query("SELECT alarmRevision, appliedAlarmRevision FROM recordings WHERE id = 'r23'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(0L, c.getLong(0))
                    assertEquals(0L, c.getLong(1))
                }
                dbV24.query("SELECT externalIdsJson FROM local_media_editions WHERE editionId = 'ed-23'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("", c.getString(0))
                }
            }
        }
    }
}
