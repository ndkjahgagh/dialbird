package com.dialbird.app.data.db

import androidx.sqlite.SQLiteDriver
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import kotlinx.coroutines.Dispatchers

internal const val DESKTOP_DEFAULT_CACHE_SIZE_KB = -64_000
internal const val DESKTOP_MMAP_SIZE_BYTES_64BIT = 268_435_456L // 256 MiB
private const val DESKTOP_BUSY_TIMEOUT_MS = 10_000

internal fun isMacOs(osName: String = System.getProperty("os.name").orEmpty()): Boolean {
    val norm = osName.trim().lowercase()
    return norm.contains("mac") || norm.contains("darwin")
}

internal fun jvmAvailableRamBytes(
    osName: String = System.getProperty("os.name").orEmpty(),
    freePhysicalBytes: () -> Long = {
        val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        (osBean as? com.sun.management.OperatingSystemMXBean)?.freeMemorySize ?: -1L
    },
): Long = runCatching {
    // OpenJDK 17 on macOS reports only unallocated free_count * page_size, excluding reclaimable inactive cache pages.
    if (isMacOs(osName)) return@runCatching -1L
    val free = freePhysicalBytes()
    if (free > 0L) {
        free
    } else {
        val rt = Runtime.getRuntime()
        val heapHeadroom = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        if (heapHeadroom > 0L) heapHeadroom else -1L
    }
}.getOrDefault(-1L)

internal actual fun platformAvailableRamBytes(): Long = jvmAvailableRamBytes()

internal actual val platformPreferTempStoreFileForVacuum: Boolean = false

internal fun is64BitJvmArch(osArch: String = System.getProperty("os.arch").orEmpty()): Boolean {
    val norm = osArch.trim().lowercase()
    return norm.contains("64") || norm == "amd64" || norm == "aarch64" || norm == "arm64"
}

internal fun desktopSqliteMmapSizeBytes(osArch: String = System.getProperty("os.arch").orEmpty()): Long =
    if (is64BitJvmArch(osArch)) DESKTOP_MMAP_SIZE_BYTES_64BIT else 0L

private class DesktopSqliteDriver(
    private val cacheSizeKb: Int,
    private val mmapSizeBytes: Long,
    private val delegate: SQLiteDriver = BundledSQLiteDriver(),
) : SQLiteDriver by delegate {
    override fun open(fileName: String): SQLiteConnection {
        val connection = delegate.open(fileName)
        try {
            connection.prepare("PRAGMA busy_timeout = $DESKTOP_BUSY_TIMEOUT_MS").use { it.step() }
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
    fun buildJvmDatabase(
        dbFile: File,
        cacheSizeKb: Int = DESKTOP_DEFAULT_CACHE_SIZE_KB,
    ): DialbirdDatabase {
        dbFile.parentFile?.mkdirs()
        return Room.databaseBuilder<DialbirdDatabase>(name = dbFile.absolutePath)
            .setDriver(
                DesktopSqliteDriver(
                    cacheSizeKb = cacheSizeKb,
                    mmapSizeBytes = desktopSqliteMmapSizeBytes(),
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
                    // The shared initialization above applies the mobile timeout to this connection.
                    connection.prepare("PRAGMA busy_timeout = $DESKTOP_BUSY_TIMEOUT_MS").use { it.step() }
                }
            })
            .build()
    }

    fun buildJvmInMemoryDatabase(cacheSizeKb: Int = DESKTOP_DEFAULT_CACHE_SIZE_KB): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(
                DesktopSqliteDriver(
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
                    // The shared initialization above applies the mobile timeout to this connection.
                    connection.prepare("PRAGMA busy_timeout = $DESKTOP_BUSY_TIMEOUT_MS").use { it.step() }
                }
            })
            .build()
}
