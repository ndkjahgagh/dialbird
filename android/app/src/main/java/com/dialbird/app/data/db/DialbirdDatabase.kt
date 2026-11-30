package com.dialbird.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dialbird.app.player.DeviceProfile
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao

@Database(
    entities = [
        PlaylistSourceEntity::class,
        ChannelEntity::class,
        ChannelFtsEntity::class,
        EpgProgramEntity::class,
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
    ],
    version = 8,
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
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `playlist_sources` ADD COLUMN `manualExpiryEpochSec` INTEGER")
            }
        }
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `recordings` ADD COLUMN `smbTargetId` TEXT")
                db.execSQL("ALTER TABLE `playback_progress` ADD COLUMN `partIndex` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `playback_progress` ADD COLUMN `partPositionMs` INTEGER NOT NULL DEFAULT 0")
            }
        }
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `epg_programs_fts` USING FTS4(" +
                        "`title` TEXT NOT NULL, `subtitle` TEXT NOT NULL, `description` TEXT NOT NULL, `category` TEXT NOT NULL, " +
                        "tokenize=unicode61, content=`epg_programs`)"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE " +
                        "BEFORE UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                        "BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_DELETE " +
                        "BEFORE DELETE ON `epg_programs` " +
                        "BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE " +
                        "AFTER UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                        "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                        "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_INSERT " +
                        "AFTER INSERT ON `epg_programs` " +
                        "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                        "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END"
                )
                db.execSQL("INSERT INTO `epg_programs_fts`(`epg_programs_fts`) VALUES('rebuild')")
            }
        }

        internal fun applyPerformancePragmasAndScopedFtsTriggers(
            db: SupportSQLiteDatabase,
            cacheSizeKb: Int,
        ) {
            runCatching {
                db.query("PRAGMA synchronous = NORMAL").use { it.moveToFirst() }
                db.query("PRAGMA temp_store = MEMORY").use { it.moveToFirst() }
                db.query("PRAGMA busy_timeout = 5000").use { it.moveToFirst() }
                if (cacheSizeKb < 0) {
                    db.query("PRAGMA cache_size = $cacheSizeKb").use { it.moveToFirst() }
                }
            }
            // Scope Room's FTS4 UPDATE triggers to indexed text columns only so visibility/sortOrder/sourceId
            // updates never thrash the inverted index (Room FtsTableInfo validates only table/columns/options).
            // Inspect sqlite_master first to avoid unnecessary DDL write locks on warm opens.
            runCatching {
                val needChannelsTriggers = hasTable(db, "channels") && hasTable(db, "channels_fts") && (
                    !hasScopedUpdateTrigger(db, "room_fts_content_sync_channels_fts_BEFORE_UPDATE") ||
                        !hasScopedUpdateTrigger(db, "room_fts_content_sync_channels_fts_AFTER_UPDATE")
                    )
                val needEpgTriggers = hasTable(db, "epg_programs") && hasTable(db, "epg_programs_fts") && (
                    !hasScopedUpdateTrigger(db, "room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE") ||
                        !hasScopedUpdateTrigger(db, "room_fts_content_sync_epg_programs_fts_AFTER_UPDATE")
                    )
                if (!needChannelsTriggers && !needEpgTriggers) return@runCatching
                db.beginTransaction()
                try {
                    if (needChannelsTriggers) {
                        db.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_channels_fts_BEFORE_UPDATE")
                        db.execSQL(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_BEFORE_UPDATE " +
                                "BEFORE UPDATE OF `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob` ON `channels` " +
                                "BEGIN DELETE FROM `channels_fts` WHERE `docid`=OLD.`rowid`; END"
                        )
                        db.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_channels_fts_AFTER_UPDATE")
                        db.execSQL(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_AFTER_UPDATE " +
                                "AFTER UPDATE OF `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob` ON `channels` " +
                                "BEGIN INSERT INTO `channels_fts`(`docid`, `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob`) " +
                                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`rawGroup`, NEW.`bucket`, NEW.`callSign`, NEW.`network`, NEW.`normBlob`); END"
                        )
                    }
                    if (needEpgTriggers) {
                        db.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE")
                        db.execSQL(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE " +
                                "BEFORE UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                                "BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END"
                        )
                        db.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE")
                        db.execSQL(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE " +
                                "AFTER UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                                "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END"
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }

        private fun hasScopedUpdateTrigger(db: SupportSQLiteDatabase, name: String): Boolean =
            db.query("SELECT sql FROM sqlite_master WHERE type='trigger' AND name=? LIMIT 1", arrayOf(name))
                .use { cursor ->
                    if (!cursor.moveToFirst()) false
                    else cursor.getString(0)?.contains("UPDATE OF", ignoreCase = true) == true
                }

        private fun hasTable(db: SupportSQLiteDatabase, name: String): Boolean =
            db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1", arrayOf(name))
                .use { it.moveToFirst() }

        /** Runs low-impact WAL maintenance + query planner optimization after background sync. */
        fun runWalMaintenance(db: DialbirdDatabase, truncate: Boolean = true) {
            runCatching {
                val sqlDb = db.openHelper.writableDatabase
                val mode = if (truncate) "TRUNCATE" else "PASSIVE"
                sqlDb.query("PRAGMA wal_checkpoint($mode)").use { it.moveToFirst() }
                sqlDb.query("PRAGMA optimize").use { it.moveToFirst() }
            }
        }

        @Volatile
        private var instance: DialbirdDatabase? = null

        fun getInstance(context: Context): DialbirdDatabase {
            return instance ?: synchronized(this) {
                val appCtx = context.applicationContext
                instance ?: Room.databaseBuilder(
                    appCtx,
                    DialbirdDatabase::class.java,
                    "dialbird.db",
                )
                    .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(
                        RECORDING_MIGRATION,
                        SOURCE_CAPABILITIES,
                        MIGRATION_3_4,
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                    )
                    .addCallback(object : RoomDatabase.Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            applyPerformancePragmasAndScopedFtsTriggers(
                                db = db,
                                cacheSizeKb = DeviceProfile.sqliteCacheSizeKb(appCtx),
                            )
                        }
                    })
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                    .also { instance = it }
            }
        }
    }
}
