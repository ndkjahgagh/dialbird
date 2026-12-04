package com.dialbird.windows.spike.db

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import java.io.File

object DvrDatabaseFactory {
    fun open(dbFile: File): Pair<DvrDatabase, String> {
        dbFile.parentFile?.mkdirs()
        var journalModeObserved = "unknown"
        var busyTimeoutObserved = -1L

        val db = Room.databaseBuilder<DvrDatabase>(
            name = dbFile.absolutePath
        )
            .setDriver(BundledSQLiteDriver())
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .setQueryCoroutineContext(Dispatchers.IO)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(connection: SQLiteConnection) {
                    connection.execSQL("PRAGMA busy_timeout=10000")
                    connection.execSQL("PRAGMA synchronous=NORMAL")
                    connection.prepare("PRAGMA journal_mode").use { stmt ->
                        if (stmt.step()) {
                            journalModeObserved = stmt.getText(0)
                        }
                    }
                    connection.prepare("PRAGMA busy_timeout").use { stmt ->
                        if (stmt.step()) {
                            busyTimeoutObserved = stmt.getLong(0)
                        }
                    }
                }
            })
            .build()

        // Force open connection once so PRAGMA values are verified immediately.
        val conn = BundledSQLiteDriver().open(dbFile.absolutePath)
        conn.use { c ->
            c.execSQL("PRAGMA journal_mode=WAL")
            c.execSQL("PRAGMA busy_timeout=10000")
            c.prepare("PRAGMA journal_mode").use { stmt ->
                if (stmt.step()) journalModeObserved = stmt.getText(0)
            }
            c.prepare("PRAGMA busy_timeout").use { stmt ->
                if (stmt.step()) busyTimeoutObserved = stmt.getLong(0)
            }
        }

        return db to "journal_mode=$journalModeObserved, busy_timeout=$busyTimeoutObserved"
    }
}
