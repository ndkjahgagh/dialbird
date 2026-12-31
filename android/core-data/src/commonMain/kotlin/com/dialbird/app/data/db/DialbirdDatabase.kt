package com.dialbird.app.data.db

import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.room.Transactor
import androidx.room.migration.Migration
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal expect fun platformAvailableRamBytes(): Long
internal expect val platformPreferTempStoreFileForVacuum: Boolean

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class DialbirdDatabaseCompanionBase()

@Database(
    entities = [
        PlaylistSourceEntity::class,
        ChannelEntity::class,
        ChannelStagingEntity::class,
        ChannelFtsEntity::class,
        EpgProgramEntity::class,
        EpgProgramStagingEntity::class,
        EpgProgramFtsEntity::class,
        SportsReplayEntity::class,
        GroupPrefEntity::class,
        FavoriteChannelEntity::class,
        RecentChannelEntity::class,
        ChannelPrefEntity::class,
        ReminderEntity::class,
        MyTeamEntity::class,
        Recording::class,
        PlaybackProgressEntity::class,
        MultiViewPresetEntity::class,
        ExtraEpgSourceEntity::class,
        AutoDvrRuleEntity::class,
        UserProfileEntity::class,
        VodDownloadEntity::class,
        VodMetadataCacheEntity::class,
        PlexOfflineProgressOutboxEntity::class,
        PlexDownloadRuleEntity::class,
        SyncApplyCheckpointEntity::class,
        DispatcharrPendingBookingEntity::class,
        LocalMediaRootEntity::class,
        LocalMediaAssetEntity::class,
        LocalMediaEditionEntity::class,
        LocalMediaTrackEntity::class,
        LocalMediaProgressEntity::class,
        WorkCopyGroupingOverrideEntity::class,
    ],
    version = 24,
    exportSchema = true,
)
@ConstructedBy(DialbirdDatabaseConstructor::class)
abstract class DialbirdDatabase : RoomDatabase() {
    abstract fun playlistSourceDao(): PlaylistSourceDao
    abstract fun recordingDao(): RecordingDao
    abstract fun channelDao(): ChannelDao
    abstract fun epgProgramDao(): EpgProgramDao
    abstract fun sportsReplayDao(): SportsReplayDao
    abstract fun favoriteDao(): FavoriteDao
    abstract fun recentChannelDao(): RecentChannelDao
    abstract fun groupPrefDao(): GroupPrefDao
    abstract fun channelPrefDao(): ChannelPrefDao
    abstract fun reminderDao(): ReminderDao
    abstract fun myTeamDao(): MyTeamDao
    abstract fun playbackProgressDao(): PlaybackProgressDao
    abstract fun multiViewPresetDao(): MultiViewPresetDao
    abstract fun extraEpgSourceDao(): ExtraEpgSourceDao
    abstract fun autoDvrRuleDao(): AutoDvrRuleDao
    abstract fun userProfileDao(): UserProfileDao
    abstract fun vodDownloadDao(): VodDownloadDao
    abstract fun vodMetadataCacheDao(): VodMetadataCacheDao
    abstract fun plexOfflineProgressOutboxDao(): PlexOfflineProgressOutboxDao
    abstract fun plexDownloadRuleDao(): PlexDownloadRuleDao
    abstract fun syncApplyCheckpointDao(): SyncApplyCheckpointDao
    abstract fun dispatcharrPendingBookingDao(): DispatcharrPendingBookingDao
    abstract fun localMediaDao(): LocalMediaDao
    abstract fun workCopyGroupingDao(): WorkCopyGroupingDao

    data class IntegrityCheckResult(
        val ok: Boolean,
        val messages: List<String> = emptyList(),
    )

    suspend fun runIntegrityQuickCheck(): IntegrityCheckResult =
        runIntegrityQuickCheck(this)

    companion object : DialbirdDatabaseCompanionBase() {
        val RECORDING_MIGRATION = object : Migration(1, 2) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL(
                    """CREATE TABLE IF NOT EXISTS recordings (
                    id TEXT NOT NULL PRIMARY KEY, channelId TEXT NOT NULL, sourceId TEXT NOT NULL,
                    channelTitle TEXT NOT NULL, groupKey TEXT NOT NULL, feedKey TEXT NOT NULL, title TEXT NOT NULL,
                    startMs INTEGER NOT NULL, endMs INTEGER NOT NULL, status TEXT NOT NULL, detail TEXT NOT NULL)""",
                )
                connection.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_recordings_channelId_startMs ON recordings(channelId,startMs)",
                )
            }
        }
        val SOURCE_CAPABILITIES = object : Migration(2, 3) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE playlist_sources ADD COLUMN lastSyncReadCount INTEGER NOT NULL DEFAULT -1")
                connection.execSQL("ALTER TABLE playlist_sources ADD COLUMN providerConnectionLimit INTEGER")
            }
        }
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playback_progress` (" +
                        "`itemKey` TEXT NOT NULL, `itemType` TEXT NOT NULL, `itemId` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `channelId` TEXT, `positionMs` INTEGER NOT NULL, " +
                        "`durationMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`itemKey`))",
                )
                connection.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_progress_updatedAtEpochMs` ON `playback_progress` (`updatedAtEpochMs`)")
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `multiview_presets` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `layoutMode` TEXT NOT NULL, " +
                        "`channelIdsJson` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `extra_epg_sources` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `epgUrl` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, `etag` TEXT, `lastSyncEpochSec` INTEGER NOT NULL, " +
                        "`programCount` INTEGER NOT NULL, `lastError` TEXT, " +
                        "PRIMARY KEY(`id`))",
                )
                connection.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `customTitle` TEXT")
                connection.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `customGroup` TEXT")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `safDocumentUri` TEXT")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `prePaddingMinutes` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `postPaddingMinutes` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `detailCode` TEXT")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `smbRelativePath` TEXT")
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `auto_dvr_rules` (" +
                        "`id` TEXT NOT NULL, `label` TEXT NOT NULL, `ruleType` TEXT NOT NULL, " +
                        "`matchQuery` TEXT NOT NULL, `channelId` TEXT, `prePaddingMinutes` INTEGER NOT NULL, " +
                        "`postPaddingMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, " +
                        "`createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
            }
        }
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `playlist_sources` ADD COLUMN `includedGroupsJson` TEXT")
                connection.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `backupChannelId` TEXT")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `adMarkersJson` TEXT")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `failoverCount` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `originDevice` TEXT")
            }
        }
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `playlist_sources` ADD COLUMN `manualExpiryEpochSec` INTEGER")
            }
        }
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `smbTargetId` TEXT")
                connection.execSQL("ALTER TABLE `playback_progress` ADD COLUMN `partIndex` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `playback_progress` ADD COLUMN `partPositionMs` INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `epg_programs_fts` USING FTS4(" +
                        "`title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, " +
                        "tokenize=unicode61, content=`epg_programs`)",
                )
                for (sql in EPG_FTS_CREATE_TRIGGER_SQL) {
                    connection.execSQL(sql)
                }
                connection.execSQL("INSERT INTO `epg_programs_fts`(`epg_programs_fts`) VALUES('rebuild')")
            }
        }
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `channels` ADD COLUMN `drmScheme` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `channels` ADD COLUMN `drmLicenseRef` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `preferredEngine` TEXT NOT NULL DEFAULT 'AUTO'")
                connection.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `audioGainPercent` INTEGER NOT NULL DEFAULT 100")
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `user_profiles` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                        "`avatarColor` TEXT NOT NULL DEFAULT '#38BDF8', " +
                        "`isKidsProfile` INTEGER NOT NULL DEFAULT 0, " +
                        "`pinHash` TEXT NOT NULL DEFAULT '', " +
                        "`allowedGroupsJson` TEXT, `countryFilterJson` TEXT, " +
                        "`createdAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
                )
                connection.execSQL(
                    "INSERT OR IGNORE INTO `user_profiles` (`id`, `name`, `avatarColor`, `isKidsProfile`, `pinHash`, `allowedGroupsJson`, `countryFilterJson`, `createdAtEpochMs`) " +
                        "VALUES ('default', 'Default', '#38BDF8', 0, '', NULL, NULL, 0)",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `favorite_channels_v9` (" +
                        "`channelId` TEXT NOT NULL, `addedEpochSec` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, " +
                        "`profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `channelId`))",
                )
                connection.execSQL(
                    "INSERT INTO `favorite_channels_v9` (`channelId`, `addedEpochSec`, `sortOrder`, `profileId`) " +
                        "SELECT `channelId`, `addedEpochSec`, `sortOrder`, 'default' FROM `favorite_channels`",
                )
                connection.execSQL("DROP TABLE `favorite_channels`")
                connection.execSQL("ALTER TABLE `favorite_channels_v9` RENAME TO `favorite_channels`")
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `recent_channels_v9` (" +
                        "`channelId` TEXT NOT NULL, `lastWatchedEpochSec` INTEGER NOT NULL, " +
                        "`profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `channelId`))",
                )
                connection.execSQL(
                    "INSERT INTO `recent_channels_v9` (`channelId`, `lastWatchedEpochSec`, `profileId`) " +
                        "SELECT `channelId`, `lastWatchedEpochSec`, 'default' FROM `recent_channels`",
                )
                connection.execSQL("DROP TABLE `recent_channels`")
                connection.execSQL("ALTER TABLE `recent_channels_v9` RENAME TO `recent_channels`")
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playback_progress_v9` (" +
                        "`itemKey` TEXT NOT NULL, `itemType` TEXT NOT NULL, `itemId` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `channelId` TEXT, `positionMs` INTEGER NOT NULL, " +
                        "`durationMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, " +
                        "`partIndex` INTEGER NOT NULL DEFAULT 0, `partPositionMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`profileId` TEXT NOT NULL DEFAULT 'default', PRIMARY KEY(`profileId`, `itemKey`))",
                )
                connection.execSQL(
                    "INSERT INTO `playback_progress_v9` (`itemKey`, `itemType`, `itemId`, `title`, `channelId`, `positionMs`, `durationMs`, `updatedAtEpochMs`, `partIndex`, `partPositionMs`, `profileId`) " +
                        "SELECT `itemKey`, `itemType`, `itemId`, `title`, `channelId`, `positionMs`, `durationMs`, `updatedAtEpochMs`, `partIndex`, `partPositionMs`, 'default' FROM `playback_progress`",
                )
                connection.execSQL("DROP TABLE `playback_progress`")
                connection.execSQL("ALTER TABLE `playback_progress_v9` RENAME TO `playback_progress`")
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_progress_profileId_updatedAtEpochMs` ON `playback_progress` (`profileId`, `updatedAtEpochMs`)",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `vod_downloads` (" +
                        "`downloadId` TEXT NOT NULL, `profileId` TEXT NOT NULL DEFAULT 'default', " +
                        "`sourceId` TEXT NOT NULL, `itemKind` TEXT NOT NULL, `itemId` TEXT NOT NULL, " +
                        "`seriesId` TEXT, `seasonNumber` INTEGER NOT NULL, `episodeNumber` INTEGER NOT NULL, " +
                        "`title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `posterUrl` TEXT NOT NULL, " +
                        "`streamRef` TEXT NOT NULL, `localPath` TEXT NOT NULL, " +
                        "`bytesDownloaded` INTEGER NOT NULL DEFAULT 0, `totalBytes` INTEGER NOT NULL DEFAULT -1, " +
                        "`status` TEXT NOT NULL, `errorDetail` TEXT NOT NULL, " +
                        "`updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`downloadId`))",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_vod_downloads_profileId_updatedAtEpochMs` ON `vod_downloads` (`profileId`, `updatedAtEpochMs`)",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `vod_metadata_cache` (" +
                        "`cacheKey` TEXT NOT NULL, `tmdbId` INTEGER, `imdbId` TEXT, " +
                        "`title` TEXT NOT NULL, `year` TEXT NOT NULL, `overview` TEXT NOT NULL, " +
                        "`posterUrl` TEXT NOT NULL, `backdropUrl` TEXT NOT NULL, `ratingVoteAvg` REAL NOT NULL, " +
                        "`castJson` TEXT NOT NULL, `directorsJson` TEXT NOT NULL, `genresJson` TEXT NOT NULL, " +
                        "`fetchedAtEpochSec` INTEGER NOT NULL, PRIMARY KEY(`cacheKey`))",
                )
            }
        }
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `user_profiles` ADD COLUMN `plexHomeUserUuid` TEXT")
                connection.execSQL("ALTER TABLE `vod_downloads` ADD COLUMN `downloadMode` TEXT NOT NULL DEFAULT 'ORIGINAL'")
                connection.execSQL("ALTER TABLE `vod_downloads` ADD COLUMN `subtitleSidecarsJson` TEXT NOT NULL DEFAULT '[]'")
                connection.execSQL("ALTER TABLE `vod_downloads` ADD COLUMN `markersJson` TEXT NOT NULL DEFAULT '[]'")
                connection.execSQL("ALTER TABLE `vod_downloads` ADD COLUMN `plexServerMachineId` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `vod_downloads` ADD COLUMN `plexUserUuid` TEXT NOT NULL DEFAULT ''")
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `plex_offline_progress_outbox` (" +
                        "`profileId` TEXT NOT NULL, `plexUserUuid` TEXT NOT NULL, `serverMachineId` TEXT NOT NULL, " +
                        "`ratingKey` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, " +
                        "`markedWatched` INTEGER NOT NULL DEFAULT 0, `updatedAtEpochMs` INTEGER NOT NULL, " +
                        "`syncedAtEpochMs` INTEGER, `retryCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastError` TEXT NOT NULL DEFAULT '', " +
                        "PRIMARY KEY(`profileId`, `plexUserUuid`, `serverMachineId`, `ratingKey`))",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_plex_offline_progress_outbox_syncedAtEpochMs_updatedAtEpochMs` " +
                        "ON `plex_offline_progress_outbox` (`syncedAtEpochMs`, `updatedAtEpochMs`)",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `plex_download_rules` (" +
                        "`profileId` TEXT NOT NULL, `serverMachineId` TEXT NOT NULL, `seriesRatingKey` TEXT NOT NULL, " +
                        "`seriesTitle` TEXT NOT NULL DEFAULT '', `keepNextUnwatchedCount` INTEGER NOT NULL DEFAULT 3, " +
                        "`autoDeleteWatchedAndSynced` INTEGER NOT NULL DEFAULT 1, `wifiOnly` INTEGER NOT NULL DEFAULT 1, " +
                        "`downloadMode` TEXT NOT NULL DEFAULT 'ORIGINAL', `enabled` INTEGER NOT NULL DEFAULT 1, " +
                        "`updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`profileId`, `serverMachineId`, `seriesRatingKey`))",
                )
            }
        }

        /**
         * v3.4.3 (D-30): persist M3U `tvg-shift`, `catchup-correction` and per-entry Cookie/Origin headers.
         * M3U playlist validators are cleared so the next sync re-reads the playlist (instead of a 304) and
         * back-fills the new columns for existing channels.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE `channels` ADD COLUMN `tvgShiftMinutes` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `channels` ADD COLUMN `catchupCorrectionMinutes` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `channels` ADD COLUMN `streamHeadersRef` TEXT NOT NULL DEFAULT ''")
                connection.execSQL(
                    "UPDATE `playlist_sources` SET `playlistEtag` = '', `playlistLastModified` = '' " +
                        "WHERE `sourceType` IN ('M3U_PLAYLIST', 'DISPATCHARR')",
                )
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE epg_programs ADD COLUMN feedKey INTEGER NOT NULL DEFAULT 0")
                // Revalidate the next sync from the body, even if the previous URL returns an ETag.
                connection.execSQL("UPDATE playlist_sources SET epgEtag = '', epgLastModified = ''")
                connection.execSQL("UPDATE extra_epg_sources SET etag = ''")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `channels_staging` (" +
                        "`channelId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `streamRef` TEXT NOT NULL, " +
                        "`tvgId` TEXT NOT NULL, `tvgIdLower` TEXT NOT NULL, `tvgName` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `rawGroup` TEXT NOT NULL, `bucket` TEXT NOT NULL, " +
                        "`visibility` TEXT NOT NULL, `channelNumber` INTEGER, `logoUrl` TEXT NOT NULL, " +
                        "`callSign` TEXT NOT NULL, `network` TEXT NOT NULL, `canonicalKey` TEXT NOT NULL, " +
                        "`secondaryNetworkKey` TEXT NOT NULL, `fpsTier` INTEGER NOT NULL, `heightPx` INTEGER NOT NULL, " +
                        "`hasCatchup` INTEGER NOT NULL, `catchupType` TEXT NOT NULL, `catchupDays` INTEGER NOT NULL, " +
                        "`catchupSource` TEXT NOT NULL, `streamUserAgent` TEXT NOT NULL, `streamReferer` TEXT NOT NULL, " +
                        "`normBlob` TEXT NOT NULL, `paddedBlob` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, " +
                        "`drmScheme` TEXT NOT NULL DEFAULT '', `drmLicenseRef` TEXT NOT NULL DEFAULT '', " +
                        "`tvgShiftMinutes` INTEGER NOT NULL DEFAULT 0, `catchupCorrectionMinutes` INTEGER NOT NULL DEFAULT 0, " +
                        "`streamHeadersRef` TEXT NOT NULL DEFAULT '', " +
                        "PRIMARY KEY(`sourceId`, `channelId`))",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `epg_programs_staging` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sourceId` TEXT NOT NULL, " +
                        "`tvgIdLower` TEXT NOT NULL, `startEpochSec` INTEGER NOT NULL, `endEpochSec` INTEGER NOT NULL, " +
                        "`title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, " +
                        "`category` TEXT NOT NULL, `isLive` INTEGER NOT NULL, `isNew` INTEGER NOT NULL, " +
                        "`iconUrl` TEXT NOT NULL, `normBlob` TEXT NOT NULL, `isSpecificMatchup` INTEGER NOT NULL, " +
                        "`feedKey` INTEGER NOT NULL DEFAULT 0)",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_epg_programs_staging_sourceId_tvgIdLower_startEpochSec_endEpochSec` " +
                        "ON `epg_programs_staging` (`sourceId`, `tvgIdLower`, `startEpochSec`, `endEpochSec`)",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_epg_programs_staging_sourceId_feedKey` " +
                        "ON `epg_programs_staging` (`sourceId`, `feedKey`)",
                )
                // Clean up any orphaned legacy staging rows left in live tables by crashed v12 syncs (L03: case-sensitive GLOB + live-source guard).
                // Room drops FTS4 content-sync triggers in onPreMigrate before migrations run, so rebuild FTS4 whenever rows are removed.
                connection.execSQL("DELETE FROM `channels` WHERE (`sourceId` GLOB '*__staging*' OR `channelId` GLOB '__stg__*') AND `sourceId` NOT IN (SELECT `id` FROM `playlist_sources`)")
                val deletedChannels = connection.prepare("SELECT changes()").use { if (it.step()) it.getLong(0) else 0L }
                if (deletedChannels > 0L &&
                    connection.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='channels_fts' LIMIT 1").use { it.step() }
                ) {
                    connection.execSQL("INSERT INTO `channels_fts`(`channels_fts`) VALUES('rebuild')")
                }
                connection.execSQL("DELETE FROM `epg_programs` WHERE `sourceId` GLOB '*__staging*' AND `sourceId` NOT IN (SELECT `id` FROM `playlist_sources`)")
                val deletedEpg = connection.prepare("SELECT changes()").use { if (it.step()) it.getLong(0) else 0L }
                if (deletedEpg > 0L &&
                    connection.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='epg_programs_fts' LIMIT 1").use { it.step() }
                ) {
                    connection.execSQL("INSERT INTO `epg_programs_fts`(`epg_programs_fts`) VALUES('rebuild')")
                }
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(connection: SQLiteConnection) {
                // M02: persist XMLTV catchup-id on EPG rows so replays survive restarts & HTTP 304.
                connection.execSQL("ALTER TABLE `epg_programs` ADD COLUMN `catchupId` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `epg_programs_staging` ADD COLUMN `catchupId` TEXT NOT NULL DEFAULT ''")
                // Opt #3: covering feed-horizon index for removeLiveProgramsInFeedHorizon & feed-scoped deletes.
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_epg_programs_sourceId_feedKey_startEpochSec_endEpochSec` " +
                        "ON `epg_programs` (`sourceId`, `feedKey`, `startEpochSec`, `endEpochSec`)",
                )
                // Revalidate the next guide sync once so existing databases hydrate persisted catchupId values.
                connection.execSQL("UPDATE `playlist_sources` SET `epgEtag` = '', `epgLastModified` = ''")
                connection.execSQL("UPDATE `extra_epg_sources` SET `etag` = ''")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(connection: SQLiteConnection) {
                // M10: persist provider-declared adult flag (e.g. Xtream is_adult=1) on live channels.
                connection.execSQL("ALTER TABLE `channels` ADD COLUMN `isAdult` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `channels_staging` ADD COLUMN `isAdult` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(connection: SQLiteConnection) {
                // XMLTV <rating>, <previously-shown>, <premiere>, <date> on live + staging EPG tables.
                connection.execSQL("ALTER TABLE `epg_programs` ADD COLUMN `contentRating` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `epg_programs` ADD COLUMN `isPreviouslyShown` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `epg_programs` ADD COLUMN `isPremiere` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `epg_programs` ADD COLUMN `originalAirDate` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `epg_programs_staging` ADD COLUMN `contentRating` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `epg_programs_staging` ADD COLUMN `isPreviouslyShown` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `epg_programs_staging` ADD COLUMN `isPremiere` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `epg_programs_staging` ADD COLUMN `originalAirDate` TEXT NOT NULL DEFAULT ''")
                // Multi-slot backup chains (up to 3 slots) on channel_prefs.
                connection.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `backupChannelIdsJson` TEXT NOT NULL DEFAULT '[]'")
                // Local offline artwork paths on vod_downloads.
                connection.execSQL("ALTER TABLE `vod_downloads` ADD COLUMN `localPosterPath` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `vod_downloads` ADD COLUMN `localBackdropPath` TEXT NOT NULL DEFAULT ''")
                // New-only + recurring wall-clock fields on auto_dvr_rules.
                connection.execSQL("ALTER TABLE `auto_dvr_rules` ADD COLUMN `newOnly` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `auto_dvr_rules` ADD COLUMN `recurrenceRule` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `auto_dvr_rules` ADD COLUMN `recurrenceStartMinutes` INTEGER NOT NULL DEFAULT -1")
                connection.execSQL("ALTER TABLE `auto_dvr_rules` ADD COLUMN `recurrenceDurationMinutes` INTEGER NOT NULL DEFAULT 0")
                // P136: Drop redundant sourceId-only index covered by (sourceId, feedKey, startEpochSec, endEpochSec).
                connection.execSQL("DROP INDEX IF EXISTS `index_epg_programs_sourceId`")
                // Clear EPG validators once so existing databases backfill new XMLTV metadata on next sync.
                connection.execSQL("UPDATE `playlist_sources` SET `epgEtag` = '', `epgLastModified` = ''")
                connection.execSQL("UPDATE `extra_epg_sources` SET `etag` = ''")
            }
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(connection: SQLiteConnection) {
                // Guide rating of the recorded window, so the maximum rating also covers saved recordings.
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `contentRating` TEXT NOT NULL DEFAULT ''")
                // No query looks channels up by these columns, yet every playlist import rewrote the indexes.
                connection.execSQL("DROP INDEX IF EXISTS `index_channels_secondaryNetworkKey`")
                connection.execSQL("DROP INDEX IF EXISTS `index_channels_callSign`")
                connection.execSQL("DROP INDEX IF EXISTS `index_channels_network`")
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(connection: SQLiteConnection) {
                // Rating of the watched item, so the maximum rating also covers Continue Watching.
                connection.execSQL("ALTER TABLE `playback_progress` ADD COLUMN `contentRating` TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(connection: SQLiteConnection) {
                // No query uses these indexes, yet every refresh rewrote them.
                connection.execSQL("DROP INDEX IF EXISTS `index_channels_visibility_sortOrder`")
                connection.execSQL("DROP INDEX IF EXISTS `index_epg_programs_staging_sourceId_feedKey`")
                connection.execSQL("ALTER TABLE `playlist_sources` ADD COLUMN `lineupDigest` TEXT NOT NULL DEFAULT ''")
                // Rows from old releases can hold credential placeholders that no longer expand. Read each playlist
                // once more, so a saved validator always belongs to rows that this format wrote.
                connection.execSQL(
                    "UPDATE `playlist_sources` SET `playlistEtag` = '', `playlistLastModified` = '' WHERE `sourceType` = 'M3U_PLAYLIST'",
                )
            }
        }

        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("DROP INDEX IF EXISTS `index_epg_programs_tvgIdLower_startEpochSec_endEpochSec`")
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId` " +
                        "ON `epg_programs` (`tvgIdLower`, `endEpochSec`, `startEpochSec`, `sourceId`)",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_epg_programs_sourceId_endEpochSec_tvgIdLower` " +
                        "ON `epg_programs` (`sourceId`, `endEpochSec`, `tvgIdLower`)",
                )
                connection.execSQL("ALTER TABLE `playlist_sources` ADD COLUMN `rawLineupDigest` TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(connection: SQLiteConnection) {
                connection.execSQL("ALTER TABLE recordings ADD COLUMN autoRuleId TEXT")
                connection.execSQL("CREATE INDEX IF NOT EXISTS index_channels_sourceId_channelId ON channels(sourceId, channelId)")
                connection.execSQL("CREATE INDEX IF NOT EXISTS index_channels_sourceId ON channels(sourceId)")
                connection.execSQL("CREATE INDEX IF NOT EXISTS index_epg_programs_startEpochSec ON epg_programs(startEpochSec)")
            }
        }

        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(connection: SQLiteConnection) {
                // Drop redundant single-column sourceId index covered by (sourceId, channelId) and (sourceId, visibility, bucket).
                connection.execSQL("DROP INDEX IF EXISTS `index_channels_sourceId`")
            }
        }

        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(connection: SQLiteConnection) {
                // S02: Crash-recoverable checkpoint bridging Room commit and PreferencesStore apply.
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_apply_checkpoint` (" +
                        "`id` TEXT NOT NULL, `operationId` TEXT NOT NULL, `phase` TEXT NOT NULL, " +
                        "`snapshotTimestampMs` INTEGER NOT NULL, `payloadJson` TEXT NOT NULL, " +
                        "`updatedAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )

                // S03 / S04 / P03: Structured outbox sync state, conflict snapshot, baseline & media/server identity.
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `syncState` TEXT NOT NULL DEFAULT 'PENDING'")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `failedOperation` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `lastHttpStatus` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `timelineSyncedAtEpochMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `actionType` TEXT NOT NULL DEFAULT 'PROGRESS'")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `baselineKnown` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `baselineWatched` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `baselinePositionMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `baselineLastPlayedMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `lastConfirmedPositionMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `lastConfirmedEpochMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `conflictRemoteWatched` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `conflictRemotePositionMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `conflictRemoteLastPlayedMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `mediaSourceId` TEXT NOT NULL DEFAULT ''")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `providerServerId` TEXT NOT NULL DEFAULT ''")
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_plex_offline_progress_outbox_serverMachineId_syncState_updatedAtEpochMs` " +
                        "ON `plex_offline_progress_outbox` (`serverMachineId`, `syncState`, `updatedAtEpochMs`)",
                )
                connection.execSQL(
                    "UPDATE `plex_offline_progress_outbox` SET `syncState` = 'SYNCED' WHERE `syncedAtEpochMs` IS NOT NULL",
                )
                connection.execSQL(
                    "UPDATE `plex_offline_progress_outbox` SET `syncState` = 'ABANDONED' " +
                        "WHERE `syncedAtEpochMs` IS NULL AND `lastError` = 'abandoned'",
                )

                // T02: Persist explicit catchupDisabled flag on channels & staging, clearing M3U/Dispatcharr validators once to backfill.
                connection.execSQL("ALTER TABLE `channels` ADD COLUMN `catchupDisabled` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `channels_staging` ADD COLUMN `catchupDisabled` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL(
                    "UPDATE `playlist_sources` SET `playlistEtag` = '', `playlistLastModified` = '', " +
                        "`lineupDigest` = '', `rawLineupDigest` = '' " +
                        "WHERE `sourceType` IN ('M3U_PLAYLIST', 'DISPATCHARR')",
                )

                // D01: Persisted pending Dispatcharr recording intent table.
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dispatcharr_pending_bookings` (" +
                        "`requestId` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `channelId` INTEGER NOT NULL, " +
                        "`programTitle` TEXT NOT NULL, `rawStartEpochSec` INTEGER NOT NULL, " +
                        "`rawEndEpochSec` INTEGER NOT NULL, `paddedStartEpochSec` INTEGER NOT NULL, " +
                        "`paddedEndEpochSec` INTEGER NOT NULL, `submittedAtEpochMs` INTEGER NOT NULL, " +
                        "`status` TEXT NOT NULL, `matchedRecordingId` INTEGER, " +
                        "`lastError` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`requestId`))",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_dispatcharr_pending_bookings_sourceId_status_submittedAtEpochMs` " +
                        "ON `dispatcharr_pending_bookings` (`sourceId`, `status`, `submittedAtEpochMs`)",
                )

                // D03 / Section 9 Perf: itemKey index for batched cross-profile progress cleanup.
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_progress_itemKey` " +
                        "ON `playback_progress` (`itemKey`)",
                )

                // D07: Auto-DVR retiming override flag & stable programme UID on recordings.
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `userOverridden` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `programUid` TEXT NOT NULL DEFAULT ''")

                // G01: Local media library root, asset, edition, track, and profile-scoped progress tables.
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `local_media_roots` (" +
                        "`rootId` TEXT NOT NULL, `deviceId` TEXT NOT NULL, `platformAccessRef` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, `scope` TEXT NOT NULL, `permissionStatus` TEXT NOT NULL, " +
                        "`volumeId` TEXT NOT NULL DEFAULT '', `lastCompleteScanEpochMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastScanCount` INTEGER NOT NULL DEFAULT 0, `lastSkippedCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`createdAtEpochMs` INTEGER NOT NULL DEFAULT 0, `updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`rootId`))",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `local_media_assets` (" +
                        "`assetId` TEXT NOT NULL, `rootId` TEXT NOT NULL, " +
                        "`providerFileId` TEXT NOT NULL DEFAULT '', `relativePath` TEXT NOT NULL, " +
                        "`fileName` TEXT NOT NULL, `mimeType` TEXT NOT NULL DEFAULT '', " +
                        "`sizeBytes` INTEGER NOT NULL DEFAULT 0, `modifiedEpochMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`contentFingerprint` TEXT NOT NULL DEFAULT '', " +
                        "`availabilityStatus` TEXT NOT NULL DEFAULT 'AVAILABLE', " +
                        "`mediaKind` TEXT NOT NULL DEFAULT 'VIDEO', " +
                        "`updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`assetId`))",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_local_media_assets_rootId` ON `local_media_assets` (`rootId`)",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_local_media_assets_contentFingerprint` ON `local_media_assets` (`contentFingerprint`)",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `local_media_editions` (" +
                        "`editionId` TEXT NOT NULL, `rootId` TEXT NOT NULL, " +
                        "`workGroupKey` TEXT NOT NULL DEFAULT '', `title` TEXT NOT NULL, " +
                        "`cutLabel` TEXT NOT NULL DEFAULT '', `year` INTEGER, " +
                        "`durationMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`orderedPartAssetIdsJson` TEXT NOT NULL DEFAULT '[]', " +
                        "`matchConfidence` TEXT NOT NULL DEFAULT 'EXACT', " +
                        "`availabilityStatus` TEXT NOT NULL DEFAULT 'AVAILABLE', " +
                        "`updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`editionId`))",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_local_media_editions_rootId` ON `local_media_editions` (`rootId`)",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `local_media_tracks` (" +
                        "`trackId` TEXT NOT NULL, `editionId` TEXT NOT NULL, " +
                        "`sourceAssetId` TEXT NOT NULL DEFAULT '', `kind` TEXT NOT NULL, " +
                        "`language` TEXT NOT NULL DEFAULT '', `role` TEXT NOT NULL DEFAULT '', " +
                        "`label` TEXT NOT NULL DEFAULT '', `isForced` INTEGER NOT NULL DEFAULT 0, " +
                        "`isSdh` INTEGER NOT NULL DEFAULT 0, `isExternal` INTEGER NOT NULL DEFAULT 1, " +
                        "`parseStatus` TEXT NOT NULL DEFAULT 'OK', `isAmbiguous` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`trackId`))",
                )
                connection.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_local_media_tracks_editionId` ON `local_media_tracks` (`editionId`)",
                )
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `local_media_progress` (" +
                        "`profileId` TEXT NOT NULL, `editionId` TEXT NOT NULL, " +
                        "`partAssetId` TEXT NOT NULL DEFAULT '', `confirmedPartPositionMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`knownTitlePositionMs` INTEGER, `durationMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`completed` INTEGER NOT NULL DEFAULT 0, `localRevision` INTEGER NOT NULL DEFAULT 0, " +
                        "`updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`profileId`, `editionId`))",
                )

                // G02: Reversible user overrides for cross-source copy grouping.
                connection.execSQL(
                    "CREATE TABLE IF NOT EXISTS `work_copy_grouping_overrides` (" +
                        "`copyKey` TEXT NOT NULL, `overrideGroupId` TEXT NOT NULL DEFAULT '', " +
                        "`separated` INTEGER NOT NULL DEFAULT 0, `preferredRank` INTEGER NOT NULL DEFAULT 0, " +
                        "`updatedAtEpochMs` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`copyKey`))",
                )
            }
        }

        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(connection: SQLiteConnection) {
                // Live Dispatcharr Ch 181: distinguish inferred 1h stop from explicit XMLTV stop.
                connection.execSQL("ALTER TABLE `epg_programs` ADD COLUMN `isEndTimeInferred` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `epg_programs_staging` ADD COLUMN `isEndTimeInferred` INTEGER NOT NULL DEFAULT 0")
                // S03 / S04: Separate attempt timestamp & monotonic queue revision from user-event updatedAtEpochMs.
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `lastAttemptEpochMs` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `plex_offline_progress_outbox` ADD COLUMN `queueRevision` INTEGER NOT NULL DEFAULT 0")
                // D01: Bind pending Dispatcharr bookings to destination server+account identity.
                connection.execSQL("ALTER TABLE `dispatcharr_pending_bookings` ADD COLUMN `destinationBindingKey` TEXT NOT NULL DEFAULT ''")
                // D07 / D05: Track scheduled window revision vs applied OS alarm revision for durable retime reconciliation.
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `alarmRevision` INTEGER NOT NULL DEFAULT 0")
                connection.execSQL("ALTER TABLE `recordings` ADD COLUMN `appliedAlarmRevision` INTEGER NOT NULL DEFAULT 0")
                // G02: Persist parsed external IDs (IMDb/TMDB/TVDB) on local media editions for cross-source copy grouping.
                connection.execSQL("ALTER TABLE `local_media_editions` ADD COLUMN `externalIdsJson` TEXT NOT NULL DEFAULT ''")
            }
        }

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            RECORDING_MIGRATION,
            SOURCE_CAPABILITIES,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
            MIGRATION_18_19,
            MIGRATION_19_20,
            MIGRATION_20_21,
            MIGRATION_21_22,
            MIGRATION_22_23,
            MIGRATION_23_24,
        )

        internal val CHANNELS_FTS_TRIGGER_NAMES = listOf(
            "room_fts_content_sync_channels_fts_BEFORE_UPDATE",
            "room_fts_content_sync_channels_fts_BEFORE_DELETE",
            "room_fts_content_sync_channels_fts_AFTER_UPDATE",
            "room_fts_content_sync_channels_fts_AFTER_INSERT",
        )

        private const val CHANNELS_FTS_BEFORE_UPDATE_SQL =
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_BEFORE_UPDATE " +
                "BEFORE UPDATE OF `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob` ON `channels` " +
                "BEGIN DELETE FROM `channels_fts` WHERE `docid`=OLD.`rowid`; END"

        private const val CHANNELS_FTS_AFTER_UPDATE_SQL =
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_AFTER_UPDATE " +
                "AFTER UPDATE OF `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob` ON `channels` " +
                "BEGIN INSERT INTO `channels_fts`(`docid`, `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob`) " +
                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`rawGroup`, NEW.`bucket`, NEW.`callSign`, NEW.`network`, NEW.`normBlob`); END"

        internal val CHANNELS_FTS_CREATE_TRIGGER_SQL = listOf(
            CHANNELS_FTS_BEFORE_UPDATE_SQL,
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_BEFORE_DELETE " +
                "BEFORE DELETE ON `channels` BEGIN DELETE FROM `channels_fts` WHERE `docid`=OLD.`rowid`; END",
            CHANNELS_FTS_AFTER_UPDATE_SQL,
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_AFTER_INSERT " +
                "AFTER INSERT ON `channels` " +
                "BEGIN INSERT INTO `channels_fts`(`docid`, `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob`) " +
                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`rawGroup`, NEW.`bucket`, NEW.`callSign`, NEW.`network`, NEW.`normBlob`); END",
        )

        internal val EPG_FTS_TRIGGER_NAMES = listOf(
            "room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE",
            "room_fts_content_sync_epg_programs_fts_BEFORE_DELETE",
            "room_fts_content_sync_epg_programs_fts_AFTER_UPDATE",
            "room_fts_content_sync_epg_programs_fts_AFTER_INSERT",
        )

        private const val EPG_FTS_BEFORE_UPDATE_SQL =
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE " +
                "BEFORE UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                "BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END"

        private const val EPG_FTS_AFTER_UPDATE_SQL =
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE " +
                "AFTER UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END"

        internal val EPG_FTS_CREATE_TRIGGER_SQL = listOf(
            EPG_FTS_BEFORE_UPDATE_SQL,
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_DELETE " +
                "BEFORE DELETE ON `epg_programs` BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END",
            EPG_FTS_AFTER_UPDATE_SQL,
            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_INSERT " +
                "AFTER INSERT ON `epg_programs` " +
                "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END",
        )

        internal fun buildSqliteConnectionPragmas(
            cacheSizeKb: Int,
            mmapSizeBytes: Long = 0L,
            busyTimeoutMs: Int = 10_000,
        ): List<String> = buildList {
            if (busyTimeoutMs > 0) add("PRAGMA busy_timeout = $busyTimeoutMs")
            add("PRAGMA synchronous = NORMAL")
            add("PRAGMA temp_store = MEMORY")
            if (cacheSizeKb != 0) {
                // SQLite treats negative cache_size as KiB and positive as 4 KiB pages; always enforce KiB semantics (P1-47).
                val kibValue = -kotlin.math.abs(cacheSizeKb.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                add("PRAGMA cache_size = $kibValue")
            }
            if (mmapSizeBytes > 0L) {
                add("PRAGMA mmap_size = $mmapSizeBytes")
            }
        }

        fun applyPerformancePragmasAndScopedFtsTriggers(
            connection: SQLiteConnection,
            cacheSizeKb: Int,
        ) {
            applyPerformancePragmasAndScopedFtsTriggersImpl(
                cacheSizeKb = cacheSizeKb,
                runPragma = { sql -> connection.prepare(sql).use { it.step() } },
                hasTable = { name ->
                    connection.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1").use { stmt ->
                        stmt.bindText(1, name)
                        stmt.step()
                    }
                },
                hasScopedUpdateTrigger = { name ->
                    connection.prepare("SELECT sql FROM sqlite_master WHERE type='trigger' AND name=? LIMIT 1").use { stmt ->
                        stmt.bindText(1, name)
                        if (!stmt.step()) false
                        else !stmt.isNull(0) && stmt.getText(0).contains("UPDATE OF", ignoreCase = true)
                    }
                },
                runInTx = { block ->
                    val startedTx = !connection.inTransaction()
                    if (startedTx) connection.execSQL("BEGIN IMMEDIATE")
                    try {
                        block { sql -> connection.execSQL(sql) }
                        if (startedTx) connection.execSQL("COMMIT")
                    } catch (t: Throwable) {
                        if (startedTx) runCatching { connection.execSQL("ROLLBACK") }
                        throw t
                    }
                },
            )
        }

        internal inline fun applyPerformancePragmasAndScopedFtsTriggersImpl(
            cacheSizeKb: Int,
            runPragma: (String) -> Unit,
            hasTable: (String) -> Boolean,
            hasScopedUpdateTrigger: (String) -> Boolean,
            runInTx: (((String) -> Unit) -> Unit) -> Unit,
        ) {
            runCatching { runPragma("PRAGMA synchronous = NORMAL") }
            runCatching { runPragma("PRAGMA temp_store = MEMORY") }
            runCatching { runPragma("PRAGMA busy_timeout = 5000") }
            if (cacheSizeKb != 0) {
                // SQLite treats negative cache_size as KiB and positive as 4 KiB pages; always enforce KiB semantics (P1-47).
                val kibValue = -kotlin.math.abs(cacheSizeKb.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                runCatching { runPragma("PRAGMA cache_size = $kibValue") }
            }
            // Scope Room's FTS4 UPDATE triggers to indexed text columns only so visibility/sortOrder/sourceId
            // updates never thrash the inverted index (Room FtsTableInfo validates only table/columns/options).
            // Inspect sqlite_master first to avoid unnecessary DDL write locks on warm opens.
            runCatching {
                val needChannelsTriggers = hasTable("channels") && hasTable("channels_fts") && (
                    !hasScopedUpdateTrigger("room_fts_content_sync_channels_fts_BEFORE_UPDATE") ||
                        !hasScopedUpdateTrigger("room_fts_content_sync_channels_fts_AFTER_UPDATE")
                    )
                val needEpgTriggers = hasTable("epg_programs") && hasTable("epg_programs_fts") && (
                    !hasScopedUpdateTrigger("room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE") ||
                        !hasScopedUpdateTrigger("room_fts_content_sync_epg_programs_fts_AFTER_UPDATE")
                    )
                if (!needChannelsTriggers && !needEpgTriggers) return@runCatching
                runInTx { execSql ->
                    if (needChannelsTriggers) {
                        execSql("DROP TRIGGER IF EXISTS room_fts_content_sync_channels_fts_BEFORE_UPDATE")
                        execSql(CHANNELS_FTS_BEFORE_UPDATE_SQL)
                        execSql("DROP TRIGGER IF EXISTS room_fts_content_sync_channels_fts_AFTER_UPDATE")
                        execSql(CHANNELS_FTS_AFTER_UPDATE_SQL)
                    }
                    if (needEpgTriggers) {
                        execSql("DROP TRIGGER IF EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE")
                        execSql(EPG_FTS_BEFORE_UPDATE_SQL)
                        execSql("DROP TRIGGER IF EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE")
                        execSql(EPG_FTS_AFTER_UPDATE_SQL)
                    }
                }
            }
        }

        /** Runs low-impact WAL maintenance + query planner optimization after background sync. */
        suspend fun runWalMaintenance(db: DialbirdDatabase, truncate: Boolean = true) {
            runSuspendCatching {
                db.useWriterConnection { transactor ->
                    val mode = if (truncate) "TRUNCATE" else "PASSIVE"
                    transactor.usePrepared("PRAGMA wal_checkpoint($mode)") { it.step() }
                    transactor.usePrepared("PRAGMA optimize") { it.step() }
                }
            }
        }

        /** Measures `(databaseBytes, freelistBytes)` from SQLite PRAGMAs safely on all KMP drivers. */
        suspend fun measureSqlitePageStats(db: DialbirdDatabase): Pair<Long, Long> =
            runSuspendCatching {
                var pageCount = 0L
                var pageSize = 4096L
                var freelistCount = 0L
                db.useReaderConnection { transactor ->
                    transactor.usePrepared("PRAGMA page_count") { stmt ->
                        if (stmt.step()) pageCount = stmt.getLong(0).coerceAtLeast(0L)
                    }
                    transactor.usePrepared("PRAGMA page_size") { stmt ->
                        if (stmt.step()) pageSize = stmt.getLong(0).coerceAtLeast(0L)
                    }
                    transactor.usePrepared("PRAGMA freelist_count") { stmt ->
                        if (stmt.step()) freelistCount = stmt.getLong(0).coerceAtLeast(0L)
                    }
                }
                (pageCount * pageSize) to (freelistCount * pageSize)
            }.getOrDefault(0L to 0L)

        fun availableRamBytes(): Long = platformAvailableRamBytes()

        /** Runs guarded `wal_checkpoint(TRUNCATE)` + `VACUUM` + `wal_checkpoint(TRUNCATE)` outside any transaction. */
        suspend fun runSafeVacuum(
            db: DialbirdDatabase,
            usableDiskBytes: Long,
            force: Boolean = false,
            availableRamBytes: Long = platformAvailableRamBytes(),
        ): StorageMaintenancePolicy.VacuumEligibility {
            val (dbBytes, freeBytes) = measureSqlitePageStats(db)
            val eligibility = StorageMaintenancePolicy.evaluateVacuumEligibility(
                databaseBytes = dbBytes,
                freelistBytes = freeBytes,
                usableDiskBytes = usableDiskBytes,
                force = force,
                availableRamBytes = availableRamBytes,
            )
            if (eligibility != StorageMaintenancePolicy.VacuumEligibility.ELIGIBLE) return eligibility
            db.useWriterConnection { transactor ->
                var prevTempStore: Long? = null
                if (platformPreferTempStoreFileForVacuum) {
                    prevTempStore = runSuspendCatching {
                        var cur: Long? = null
                        transactor.usePrepared("PRAGMA temp_store") { stmt ->
                            if (stmt.step()) cur = stmt.getLong(0)
                        }
                        if (cur != 1L) {
                            transactor.usePrepared("PRAGMA temp_store = FILE") { it.step() }
                        }
                        cur
                    }.getOrNull()
                }
                try {
                    transactor.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { it.step() }
                    transactor.usePrepared("VACUUM") { it.step() }
                    transactor.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { it.step() }
                } finally {
                    if (prevTempStore != null && prevTempStore != 1L) {
                        withContext(NonCancellable) {
                            runSuspendCatching {
                                transactor.usePrepared("PRAGMA temp_store = $prevTempStore") { it.step() }
                            }
                        }
                    }
                }
            }
            return StorageMaintenancePolicy.VacuumEligibility.ELIGIBLE
        }

        /**
         * Runs SQLite `PRAGMA quick_check` safely without throwing on corruption so callers can
         * surface diagnostics or fall back cleanly rather than silently crash-looping.
         */
        suspend fun runIntegrityQuickCheck(db: DialbirdDatabase): IntegrityCheckResult =
            runSuspendCatching {
                val rows = ArrayList<String>()
                db.useReaderConnection { transactor ->
                    transactor.usePrepared("PRAGMA quick_check") { stmt ->
                        while (stmt.step()) {
                            rows.add(stmt.getText(0))
                        }
                    }
                }
                val isOk = rows.size == 1 && rows[0].equals("ok", ignoreCase = true)
                IntegrityCheckResult(ok = isOk, messages = rows)
            }.getOrElse { err ->
                IntegrityCheckResult(
                    ok = false,
                    messages = listOf(err.message ?: err::class.simpleName ?: "quick_check_failed"),
                )
            }
    }
}

private const val PROGRAM_COLUMNS =
    "id, sourceId, tvgIdLower, startEpochSec, endEpochSec, title, subtitle, description, category, isLive, isNew, iconUrl, " +
        "normBlob, isSpecificMatchup, feedKey, catchupId, contentRating, isPreviouslyShown, isPremiere, originalAirDate, isEndTimeInferred"

/** Reads [PROGRAM_COLUMNS] by position. Room's own mapping of a raw query looks each column up again for every row. */
private fun SQLiteStatement.readProgram() = EpgProgramEntity(
    id = getLong(0),
    sourceId = getText(1),
    tvgIdLower = getText(2),
    startEpochSec = getLong(3),
    endEpochSec = getLong(4),
    title = getText(5),
    subtitle = getText(6),
    description = getText(7),
    category = getText(8),
    isLive = getLong(9) != 0L,
    isNew = getLong(10) != 0L,
    iconUrl = getText(11),
    normBlob = getText(12),
    isSpecificMatchup = getLong(13) != 0L,
    feedKey = getLong(14),
    catchupId = getText(15),
    contentRating = getText(16),
    isPreviouslyShown = getLong(17) != 0L,
    isPremiere = getLong(18) != 0L,
    originalAirDate = getText(19),
    isEndTimeInferred = getLong(20) != 0L,
)

/**
 * Single streamed pass per 900-tvg chunk for EPG LIKE fallback (`M195`), pinned to
 * `index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId` so SQLite seeks
 * directly to active (`endEpochSec >= ?`) rows and filters `sourceId` in the covering
 * index before touching the heap, with periodic cancellation checks.
 */
suspend fun DialbirdDatabase.searchWinningProgramsLikeStreamed(
    query: String,
    sourceId: String,
    tvgIdsLower: List<String>,
    minEndSec: Long,
    onMatch: (EpgProgramEntity) -> Unit,
) {
    val cleanQuery = query.trim()
    if (cleanQuery.isEmpty() || tvgIdsLower.isEmpty()) return
    val likePattern = buildString(cleanQuery.length + 8) {
        append('%')
        for (ch in cleanQuery) {
            when (ch) {
                '\\', '%', '_' -> {
                    append('\\')
                    append(ch)
                }
                else -> append(ch)
            }
        }
        append('%')
    }
    val job = currentCoroutineContext()[Job]
    val distinct = tvgIdsLower.distinct()
    for (chunk in distinct.chunked(900)) {
        currentCoroutineContext().ensureActive()
        val placeholders = List(chunk.size) { "?" }.joinToString(",")
        val sql =
            "SELECT $PROGRAM_COLUMNS FROM epg_programs e INDEXED BY index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId " +
                "WHERE e.tvgIdLower IN ($placeholders) AND e.endEpochSec >= ? AND e.sourceId = ? " +
                "AND (e.title LIKE ? ESCAPE '\\' OR e.subtitle LIKE ? ESCAPE '\\' OR e.description LIKE ? ESCAPE '\\')"
        useReaderConnection { transactor ->
            transactor.usePrepared(sql) { stmt ->
                var idx = 1
                for (tvg in chunk) {
                    stmt.bindText(idx++, tvg)
                }
                stmt.bindLong(idx++, minEndSec)
                stmt.bindText(idx++, sourceId)
                stmt.bindText(idx++, likePattern)
                stmt.bindText(idx++, likePattern)
                stmt.bindText(idx, likePattern)
                var scanned = 0
                while (stmt.step()) {
                    if ((scanned and 255) == 0 && job?.isActive == false) break
                    scanned++
                    onMatch(stmt.readProgram())
                }
            }
        }
    }
}

@Suppress("NO_ACTUAL_FOR_EXPECT", "EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect object DialbirdDatabaseConstructor : RoomDatabaseConstructor<DialbirdDatabase> {
    override fun initialize(): DialbirdDatabase
}

/** Shared Room KMP immediate write transaction replacing Android-only `androidx.room.withTransaction`. */
suspend fun <R> DialbirdDatabase.runInWriteTransaction(
    block: suspend () -> R,
): R = useWriterConnection { transactor ->
    transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
        block()
    }
}

/**
 * Runs [block] inside an immediate Room write transaction while temporarily suspending FTS4
 * content-sync triggers for [deferChannelsFts] / [deferEpgFts], then restores the scoped
 * triggers and executes a single bulk `rebuild` before committing.
 */
suspend fun <R> DialbirdDatabase.runWithDeferredFtsRebuild(
    deferChannelsFts: Boolean = false,
    deferEpgFts: Boolean = false,
    block: suspend () -> R,
): R {
    if (!deferChannelsFts && !deferEpgFts) {
        return runInWriteTransaction(block)
    }
    return useWriterConnection { transactor ->
        transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
            suspend fun hasFtsTable(name: String): Boolean =
                transactor.usePrepared("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1") { stmt ->
                    stmt.bindText(1, name)
                    stmt.step()
                }
            val dropChannelsFts = deferChannelsFts && hasFtsTable("channels_fts")
            val dropEpgFts = deferEpgFts && hasFtsTable("epg_programs_fts")
            if (dropChannelsFts) {
                for (trigger in DialbirdDatabase.CHANNELS_FTS_TRIGGER_NAMES) {
                    transactor.usePrepared("DROP TRIGGER IF EXISTS $trigger") { it.step() }
                }
            }
            if (dropEpgFts) {
                for (trigger in DialbirdDatabase.EPG_FTS_TRIGGER_NAMES) {
                    transactor.usePrepared("DROP TRIGGER IF EXISTS $trigger") { it.step() }
                }
            }
            val result = block()
            if (dropChannelsFts) {
                for (sql in DialbirdDatabase.CHANNELS_FTS_CREATE_TRIGGER_SQL) {
                    transactor.usePrepared(sql) { it.step() }
                }
                transactor.usePrepared("INSERT INTO `channels_fts`(`channels_fts`) VALUES('rebuild')") { it.step() }
            }
            if (dropEpgFts) {
                for (sql in DialbirdDatabase.EPG_FTS_CREATE_TRIGGER_SQL) {
                    transactor.usePrepared(sql) { it.step() }
                }
                transactor.usePrepared("INSERT INTO `epg_programs_fts`(`epg_programs_fts`) VALUES('rebuild')") { it.step() }
            }
            result
        }
    }
}

/** Stages the [rows] of one feed that the guide of [liveSourceId] does not hold yet, and notes the others in [unchanged]. */
suspend fun DialbirdDatabase.stageAgainstLive(
    liveSourceId: String,
    stagingSourceId: String,
    rows: List<EpgProgramEntity>,
    unchanged: UnchangedRows,
    feedKey: Long = 0L,
    liveEmpty: Boolean = false,
) {
    if (rows.isEmpty()) return
    if (liveEmpty) {
        epgProgramDao().insertStagingBatch(rows.map { it.toStaging(stagingSourceId, feedKey) })
        return
    }
    // Three variables a row (250 * 3 = 750 <= 999 on Android 9/10) and divides 500-row batches evenly for stmt cache reuse.
    for (chunk in rows.chunked(250)) {
        // A join, because SQLite before Android 11 cannot look up several rows of values in an index with IN.
        val sql = "SELECT $PROGRAM_COLUMNS FROM (VALUES " + List(chunk.size) { "(?,?,?)" }.joinToString(",") + ") CROSS JOIN epg_programs " +
            "INDEXED BY index_epg_programs_tvgIdLower_endEpochSec_startEpochSec_sourceId " +
            "ON tvgIdLower = column1 AND endEpochSec = column3 AND startEpochSec = column2 WHERE sourceId = ?"
        val liveIds = HashMap<EpgProgramEntity, Long>()
        useReaderConnection { connection ->
            connection.usePrepared(sql) { statement ->
                var index = 1
                for (row in chunk) {
                    statement.bindText(index++, row.tvgIdLower)
                    statement.bindLong(index++, row.startEpochSec)
                    statement.bindLong(index++, row.endEpochSec)
                }
                statement.bindText(index, liveSourceId)
                while (statement.step()) statement.readProgram().let { liveIds[it.copy(id = 0L, normBlob = "")] = it.id }
            }
        }
        val changed = chunk.filter { row ->
            val liveId = liveIds[row.copy(sourceId = liveSourceId, feedKey = feedKey)]
            if (liveId != null) unchanged.add(liveId, row.startEpochSec, row.endEpochSec)
            liveId == null
        }
        if (changed.isNotEmpty()) epgProgramDao().insertStagingBatch(changed.map { it.toStaging(stagingSourceId, feedKey) })
    }
}

// Above this share, rebuilding the index in one go was faster than updating it row by row.
private const val FTS_TRIGGER_MAX_PERCENT = 15L

/**
 * Runs [commit], which moves staged guide rows into [liveSourceId], and reports whether the guide changed.
 * A change is published here, so that it also shows when the rest of the refresh is cancelled.
 * [untouchedFeedKeys] are configured feeds that this refresh did not read again.
 */
suspend fun DialbirdDatabase.commitStagedGuide(
    stagingSourceId: String,
    liveSourceId: String,
    unchanged: Map<Long, UnchangedRows>,
    winStart: Long = Long.MAX_VALUE,
    untouchedFeedKeys: List<Long> = emptyList(),
    commit: suspend () -> Unit,
): Boolean {
    val dao = epgProgramDao()
    val before = dao.guideStamp(liveSourceId)
    var changed = false
    try {
        runWithScopedEpgFtsRefresh(
            sourceId = liveSourceId,
            changedRows = {
                val minStart = unchanged.values.minOfOrNull { it.minStart } ?: Long.MAX_VALUE
                dao.countRowsInCommit(stagingSourceId, liveSourceId, minStart, winStart, untouchedFeedKeys) -
                    unchanged.values.sumOf { it.count }
            },
        ) {
            commit()
            changed = dao.guideStamp(liveSourceId) != before
        }
    } finally {
        if (changed) SyncRepository.invalidateGuideProjection()
    }
    return changed
}

/**
 * P46 / P55: Scoped incremental FTS4 refresh for single-source EPG commits.
 * When [sourceId] holds `<= 35%` of `epg_programs` rows before commit (and `<= 40%` after),
 * deletes only that source's FTS docids before [block] and reinserts only that source's rows
 * after [block], avoiding full-table FTS rebuilds and WAL blow-ups on multi-source setups.
 * When [changedRows] is a small share of the guide, the row triggers index just those rows instead.
 */
suspend fun <R> DialbirdDatabase.runWithScopedEpgFtsRefresh(
    sourceId: String,
    changedRows: suspend () -> Int = { Int.MAX_VALUE },
    block: suspend () -> R,
): R = useWriterConnection { transactor ->
    transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
        val hasEpgFts = transactor.usePrepared(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='epg_programs_fts' LIMIT 1",
        ) { it.step() }
        if (!hasEpgFts) {
            return@withTransaction block()
        }
        val totalBefore = transactor.usePrepared("SELECT COUNT(*) FROM `epg_programs`") { stmt ->
            if (stmt.step()) stmt.getLong(0) else 0L
        }
        if (changedRows() * 100L <= totalBefore * FTS_TRIGGER_MAX_PERCENT) return@withTransaction block()
        val sourceBefore = transactor.usePrepared("SELECT COUNT(*) FROM `epg_programs` WHERE `sourceId` = ?") { stmt ->
            stmt.bindText(1, sourceId)
            if (stmt.step()) stmt.getLong(0) else 0L
        }
        val useScoped = totalBefore > 0L && sourceBefore * 100L <= totalBefore * 35L
        for (trigger in DialbirdDatabase.EPG_FTS_TRIGGER_NAMES) {
            transactor.usePrepared("DROP TRIGGER IF EXISTS $trigger") { it.step() }
        }
        if (useScoped && sourceBefore > 0L) {
            // External-content FTS4 requires the content rows to still exist while deleting their docids.
            transactor.usePrepared(
                "DELETE FROM `epg_programs_fts` WHERE `docid` IN (SELECT `id` FROM `epg_programs` WHERE `sourceId` = ?)",
            ) { stmt ->
                stmt.bindText(1, sourceId)
                stmt.step()
            }
        }
        val result = block()
        val sourceAfter = if (useScoped) {
            transactor.usePrepared("SELECT COUNT(*) FROM `epg_programs` WHERE `sourceId` = ?") { stmt ->
                stmt.bindText(1, sourceId)
                if (stmt.step()) stmt.getLong(0) else 0L
            }
        } else {
            0L
        }
        val estimatedTotalAfter = (totalBefore - sourceBefore + sourceAfter).coerceAtLeast(1L)
        if (useScoped && sourceAfter * 100L <= estimatedTotalAfter * 40L) {
            if (sourceAfter > 0L) {
                transactor.usePrepared(
                    "INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                        "SELECT `id`, `title`, `subtitle`, `description`, `category` FROM `epg_programs` WHERE `sourceId` = ?",
                ) { stmt ->
                    stmt.bindText(1, sourceId)
                    stmt.step()
                }
            }
        } else {
            transactor.usePrepared("INSERT INTO `epg_programs_fts`(`epg_programs_fts`) VALUES('rebuild')") { it.step() }
        }
        for (sql in DialbirdDatabase.EPG_FTS_CREATE_TRIGGER_SQL) {
            transactor.usePrepared(sql) { it.step() }
        }
        result
    }
}
