package com.dialbird.app

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.db.DialbirdDatabase
import org.junit.Assert.assertEquals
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

    @Test
    fun migrateAll_1To8_preservesSeededSourceRecordingProgressAndRebuildsEpgFts() {
        helper.createDatabase(TEST_DB, 1).apply {
            execSQL(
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
            execSQL(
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
            close()
        }

        // 1 -> 2 adds recordings table
        helper.runMigrationsAndValidate(TEST_DB, 2, true, DialbirdDatabase.RECORDING_MIGRATION).apply {
            execSQL(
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
            close()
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
        ).apply {
            execSQL(
                """
                INSERT INTO playback_progress (
                    itemKey, itemType, itemId, title, channelId, positionMs, durationMs, updatedAtEpochMs
                ) VALUES (
                    'recording:rec_1', 'recording', 'rec_1', 'Evening News', 'ch_1', 60000, 3600000, 1700005000000
                )
                """.trimIndent()
            )
            close()
        }

        // 6 -> 8 adds recordings.smbTargetId, playback_progress part columns, and epg_programs_fts
        val dbV8 = helper.runMigrationsAndValidate(
            TEST_DB,
            8,
            true,
            DialbirdDatabase.MIGRATION_6_7,
            DialbirdDatabase.MIGRATION_7_8,
        )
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
        dbV8.close()
    }
}
