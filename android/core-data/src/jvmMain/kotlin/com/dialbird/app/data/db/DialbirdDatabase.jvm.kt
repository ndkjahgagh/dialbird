package com.dialbird.app.data.db

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import kotlinx.coroutines.Dispatchers

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DialbirdDatabaseCompanionBase {
    fun buildJvmDatabase(
        dbFile: File,
        cacheSizeKb: Int = -8_000,
    ): DialbirdDatabase {
        dbFile.parentFile?.mkdirs()
        return Room.databaseBuilder<DialbirdDatabase>(name = dbFile.absolutePath)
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
    }

    fun buildJvmInMemoryDatabase(cacheSizeKb: Int = -8_000): DialbirdDatabase =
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
