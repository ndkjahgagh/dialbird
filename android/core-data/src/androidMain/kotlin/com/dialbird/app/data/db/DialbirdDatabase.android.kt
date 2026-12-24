package com.dialbird.app.data.db

import android.app.ActivityManager
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dialbird.app.player.DeviceProfile

@Volatile
internal var cachedAppContext: Context? = null

internal actual fun platformAvailableRamBytes(): Long = runCatching {
    val ctx = cachedAppContext ?: return@runCatching -1L
    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching -1L
    val info = ActivityManager.MemoryInfo()
    am.getMemoryInfo(info)
    if (info.availMem > 0L) info.availMem else -1L
}.getOrDefault(-1L)

internal actual val platformPreferTempStoreFileForVacuum: Boolean = true

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DialbirdDatabaseCompanionBase {
    fun applyPerformancePragmasAndScopedFtsTriggers(
        db: SupportSQLiteDatabase,
        cacheSizeKb: Int,
        mmapSizeBytes: Long = 0L,
    ) {
        DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggersImpl(
            cacheSizeKb = cacheSizeKb,
            runPragma = { sql -> db.query(sql).use { it.moveToFirst() } },
            hasTable = { name ->
                db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1", arrayOf(name))
                    .use { it.moveToFirst() }
            },
            hasScopedUpdateTrigger = { name ->
                db.query("SELECT sql FROM sqlite_master WHERE type='trigger' AND name=? LIMIT 1", arrayOf(name))
                    .use { cursor ->
                        if (!cursor.moveToFirst()) false
                        else cursor.getString(0)?.contains("UPDATE OF", ignoreCase = true) == true
                    }
            },
            runInTx = { block ->
                val startedTx = !db.inTransaction()
                if (startedTx) db.beginTransactionNonExclusive()
                try {
                    block { sql -> db.execSQL(sql) }
                    if (startedTx) db.setTransactionSuccessful()
                } finally {
                    if (startedTx) db.endTransaction()
                }
            },
        )
        if (mmapSizeBytes > 0L) {
            runCatching { db.query("PRAGMA mmap_size = $mmapSizeBytes").use { it.moveToFirst() } }
        }
    }

    @Volatile
    private var instance: DialbirdDatabase? = null

    fun getInstance(context: Context): DialbirdDatabase {
        val appCtx = context.applicationContext
        cachedAppContext = appCtx
        return instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                appCtx,
                DialbirdDatabase::class.java,
                "dialbird.db",
            )
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(*DialbirdDatabase.ALL_MIGRATIONS)
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        applyPerformancePragmasAndScopedFtsTriggers(
                            db = db,
                            cacheSizeKb = DeviceProfile.sqliteCacheSizeKb(appCtx),
                            mmapSizeBytes = DeviceProfile.sqliteMmapSizeBytes(appCtx),
                        )
                    }
                })
                .build()
                .also { instance = it }
        }
    }
}
