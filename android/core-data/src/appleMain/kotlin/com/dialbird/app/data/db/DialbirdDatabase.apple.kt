package com.dialbird.app.data.db

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DialbirdDatabaseCompanionBase {
    fun buildAppleDatabase(
        dbPath: String,
        cacheSizeKb: Int = -8_000,
    ): DialbirdDatabase =
        Room.databaseBuilder<DialbirdDatabase>(name = dbPath)
            .setDriver(BundledSQLiteDriver())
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
            .fallbackToDestructiveMigrationOnDowngrade(true)
            .build()

    fun buildAppleInMemoryDatabase(cacheSizeKb: Int = -8_000): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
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
