package com.dialbird.app.data.db

import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.room.Transactor
import androidx.room.migration.Migration
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class DialbirdDatabaseCompanionBase()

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
        val MIGRATION_1_2: Migration = RECORDING_MIGRATION
        val MIGRATION_2_3: Migration = SOURCE_CAPABILITIES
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
                connection.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE " +
                        "BEFORE UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                        "BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END",
                )
                connection.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_DELETE " +
                        "BEFORE DELETE ON `epg_programs` " +
                        "BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END",
                )
                connection.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE " +
                        "AFTER UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                        "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                        "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END",
                )
                connection.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_INSERT " +
                        "AFTER INSERT ON `epg_programs` " +
                        "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                        "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END",
                )
                connection.execSQL("INSERT INTO `epg_programs_fts`(`epg_programs_fts`) VALUES('rebuild')")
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
        )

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
            runCatching {
                runPragma("PRAGMA synchronous = NORMAL")
                runPragma("PRAGMA temp_store = MEMORY")
                runPragma("PRAGMA busy_timeout = 5000")
                if (cacheSizeKb < 0) {
                    runPragma("PRAGMA cache_size = $cacheSizeKb")
                }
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
                        execSql(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_BEFORE_UPDATE " +
                                "BEFORE UPDATE OF `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob` ON `channels` " +
                                "BEGIN DELETE FROM `channels_fts` WHERE `docid`=OLD.`rowid`; END",
                        )
                        execSql("DROP TRIGGER IF EXISTS room_fts_content_sync_channels_fts_AFTER_UPDATE")
                        execSql(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_channels_fts_AFTER_UPDATE " +
                                "AFTER UPDATE OF `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob` ON `channels` " +
                                "BEGIN INSERT INTO `channels_fts`(`docid`, `title`, `rawGroup`, `bucket`, `callSign`, `network`, `normBlob`) " +
                                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`rawGroup`, NEW.`bucket`, NEW.`callSign`, NEW.`network`, NEW.`normBlob`); END",
                        )
                    }
                    if (needEpgTriggers) {
                        execSql("DROP TRIGGER IF EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE")
                        execSql(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_BEFORE_UPDATE " +
                                "BEFORE UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                                "BEGIN DELETE FROM `epg_programs_fts` WHERE `docid`=OLD.`rowid`; END",
                        )
                        execSql("DROP TRIGGER IF EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE")
                        execSql(
                            "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_epg_programs_fts_AFTER_UPDATE " +
                                "AFTER UPDATE OF `title`, `subtitle`, `description`, `category` ON `epg_programs` " +
                                "BEGIN INSERT INTO `epg_programs_fts`(`docid`, `title`, `subtitle`, `description`, `category`) " +
                                "VALUES (NEW.`rowid`, NEW.`title`, NEW.`subtitle`, NEW.`description`, NEW.`category`); END",
                        )
                    }
                }
            }
        }

        /** Runs low-impact WAL maintenance + query planner optimization after background sync. */
        suspend fun runWalMaintenance(db: DialbirdDatabase, truncate: Boolean = true) {
            runCatching {
                db.useWriterConnection { transactor ->
                    val mode = if (truncate) "TRUNCATE" else "PASSIVE"
                    transactor.usePrepared("PRAGMA wal_checkpoint($mode)") { it.step() }
                    transactor.usePrepared("PRAGMA optimize") { it.step() }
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
