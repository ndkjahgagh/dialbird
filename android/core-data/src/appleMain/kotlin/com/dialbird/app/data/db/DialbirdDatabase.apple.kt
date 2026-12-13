package com.dialbird.app.data.db

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

private class AppleSqliteDriver(
    private val delegate: SQLiteDriver = BundledSQLiteDriver(),
) : SQLiteDriver by delegate {
    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        try {
            connection.prepare("PRAGMA busy_timeout = 10000").use { it.step() }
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
        cacheSizeKb: Int = -8_000,
    ): DialbirdDatabase =
        Room.databaseBuilder<DialbirdDatabase>(name = dbPath)
            .setDriver(AppleSqliteDriver())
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
                    connection.prepare("PRAGMA busy_timeout = 10000").use { it.step() }
                }
            })
            .build()

    fun buildAppleInMemoryDatabase(cacheSizeKb: Int = -8_000): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(AppleSqliteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(connection: SQLiteConnection) {
                    super.onOpen(connection)
                    DialbirdDatabase.applyPerformancePragmasAndScopedFtsTriggers(
                        connection = connection,
                        cacheSizeKb = cacheSizeKb,
                    )
                    connection.prepare("PRAGMA busy_timeout = 10000").use { it.step() }
                }
            })
            .build()
}
