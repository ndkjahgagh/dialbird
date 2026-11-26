package com.dialbird.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao

@Database(
    entities = [
        PlaylistSourceEntity::class,
        ChannelEntity::class,
        ChannelFtsEntity::class,
        EpgProgramEntity::class,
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
    ],
    version = 5,
    exportSchema = true,
)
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

    companion object {
        val RECORDING_MIGRATION = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS recordings (
                    id TEXT NOT NULL PRIMARY KEY, channelId TEXT NOT NULL, sourceId TEXT NOT NULL,
                    channelTitle TEXT NOT NULL, groupKey TEXT NOT NULL, feedKey TEXT NOT NULL, title TEXT NOT NULL,
                    startMs INTEGER NOT NULL, endMs INTEGER NOT NULL, status TEXT NOT NULL, detail TEXT NOT NULL)""")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_recordings_channelId_startMs ON recordings(channelId,startMs)")
            }
        }
        val SOURCE_CAPABILITIES = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlist_sources ADD COLUMN lastSyncReadCount INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE playlist_sources ADD COLUMN providerConnectionLimit INTEGER")
            }
        }
        val MIGRATION_1_2: Migration = RECORDING_MIGRATION
        val MIGRATION_2_3: Migration = SOURCE_CAPABILITIES
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playback_progress` (" +
                        "`itemKey` TEXT NOT NULL, `itemType` TEXT NOT NULL, `itemId` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `channelId` TEXT, `positionMs` INTEGER NOT NULL, " +
                        "`durationMs` INTEGER NOT NULL, `updatedAtEpochMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`itemKey`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playback_progress_updatedAtEpochMs` ON `playback_progress` (`updatedAtEpochMs`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `multiview_presets` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `layoutMode` TEXT NOT NULL, " +
                        "`channelIdsJson` TEXT NOT NULL, `createdAtEpochMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `extra_epg_sources` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `epgUrl` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, `etag` TEXT, `lastSyncEpochSec` INTEGER NOT NULL, " +
                        "`programCount` INTEGER NOT NULL, `lastError` TEXT, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `customTitle` TEXT")
                db.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `customGroup` TEXT")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `safDocumentUri` TEXT")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `prePaddingMinutes` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `postPaddingMinutes` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `detailCode` TEXT")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `smbRelativePath` TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `auto_dvr_rules` (" +
                        "`id` TEXT NOT NULL, `label` TEXT NOT NULL, `ruleType` TEXT NOT NULL, " +
                        "`matchQuery` TEXT NOT NULL, `channelId` TEXT, `prePaddingMinutes` INTEGER NOT NULL, " +
                        "`postPaddingMinutes` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, " +
                        "`createdAtEpochMs` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `playlist_sources` ADD COLUMN `includedGroupsJson` TEXT")
                db.execSQL("ALTER TABLE `channel_prefs` ADD COLUMN `backupChannelId` TEXT")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `adMarkersJson` TEXT")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `failoverCount` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `originDevice` TEXT")
            }
        }
        @Volatile
        private var instance: DialbirdDatabase? = null

        fun getInstance(context: Context): DialbirdDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    DialbirdDatabase::class.java,
                    "dialbird.db",
                )
                    .addMigrations(RECORDING_MIGRATION, SOURCE_CAPABILITIES, MIGRATION_3_4, MIGRATION_4_5)
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                    .also { instance = it }
            }
        }
    }
}
