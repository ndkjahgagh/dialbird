package com.dialbird.app.data.db

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.sizeOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal const val APPLE_DEFAULT_CACHE_SIZE_KB = -32_000
internal const val APPLE_MMAP_SIZE_BYTES_64BIT = 67_108_864L // 64 MiB
private const val APPLE_BUSY_TIMEOUT_MS = 10_000

@OptIn(ExperimentalForeignApi::class)
internal fun appleSqliteMmapSizeBytes(): Long =
    if (sizeOf<COpaquePointerVar>() >= 8L) APPLE_MMAP_SIZE_BYTES_64BIT else 0L

private class AppleSqliteDriver(
    private val cacheSizeKb: Int,
    private val mmapSizeBytes: Long,
    private val delegate: SQLiteDriver = BundledSQLiteDriver(),
) : SQLiteDriver by delegate {
    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        try {
            connection.prepare("PRAGMA busy_timeout = $APPLE_BUSY_TIMEOUT_MS").use { it.step() }
            val effectiveMmap = if (fileName == ":memory:" || fileName.isBlank()) 0L else mmapSizeBytes
            for (sql in DialbirdDatabase.buildSqliteConnectionPragmas(
                cacheSizeKb = cacheSizeKb,
                mmapSizeBytes = effectiveMmap,
                busyTimeoutMs = 0,
            )) {
                runCatching { connection.prepare(sql).use { it.step() } }
            }
            return connection
        } catch (error: Throwable) {
            connection.close()
            throw error
        }
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DialbirdDatabaseCompanionBase {
    fun buildAppleDatabase(
        dbPath: String,
        cacheSizeKb: Int = APPLE_DEFAULT_CACHE_SIZE_KB,
    ): DialbirdDatabase =
        Room.databaseBuilder<DialbirdDatabase>(name = dbPath)
            .setDriver(
                AppleSqliteDriver(
                    cacheSizeKb = cacheSizeKb,
                    mmapSizeBytes = appleSqliteMmapSizeBytes(),
                ),
            )
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .setQueryCoroutineContext(Dispatchers.IO)
            .addMigrations(*DialbirdDatabase.ALL_MIGRATIONS)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(connection: SQLiteConnection) {
                    super.onOpen(connection)
                    DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggers(
                        connection = connection,
                        cacheSizeKb = cacheSizeKb,
                    )
                    connection.prepare("PRAGMA busy_timeout = $APPLE_BUSY_TIMEOUT_MS").use { it.step() }
                }
            })
            .build()

    fun buildAppleInMemoryDatabase(cacheSizeKb: Int = APPLE_DEFAULT_CACHE_SIZE_KB): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(
                AppleSqliteDriver(
                    cacheSizeKb = cacheSizeKb,
                    mmapSizeBytes = 0L,
                ),
            )
            .setQueryCoroutineContext(Dispatchers.IO)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(connection: SQLiteConnection) {
                    super.onOpen(connection)
                    DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggers(
                        connection = connection,
                        cacheSizeKb = cacheSizeKb,
                    )
                    connection.prepare("PRAGMA busy_timeout = $APPLE_BUSY_TIMEOUT_MS").use { it.step() }
                }
            })
            .build()
}
