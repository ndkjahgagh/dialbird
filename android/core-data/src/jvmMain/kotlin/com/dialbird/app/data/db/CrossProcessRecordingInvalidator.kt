package com.dialbird.app.data.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.recording.Recording
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * D-05: Room's InvalidationTracker on JVM only sees writes made through the same [DialbirdDatabase] instance
 * (it relies on TEMP triggers on that instance's writer connection). On Desktop every capture runs in the
 * out-of-process DVR agent, which opens its own Room database on the same file, so the GUI's
 * `recordingDao().observe()` would never re-emit SCHEDULED -> ACTIVE -> COMPLETE transitions.
 *
 * This monitor polls `PRAGMA data_version` on a dedicated read connection (the value changes whenever any
 * *other* connection, in this process or another, commits). A persistent trigger increments a single
 * desktop bookkeeping row alongside writes to recordings. If its revision changes, the monitor replays
 * a net-zero write (sentinel upsert + delete in one
 * transaction) through this process's Room writer so Room's own triggers invalidate every in-process observer
 * (Recordings screen, tray counts, taskbar progress, chase play). The sentinel never becomes visible to any
 * reader because it is inserted and removed inside the same transaction.
 */
class CrossProcessRecordingInvalidator internal constructor(
    private val db: DialbirdDatabase,
    private val dbFile: File,
    private val pollIntervalMs: Long,
    private val driver: SQLiteDriver,
    /** Test seam replacing [nudgeRoomObservers]; null in production. */
    private val nudgeOverride: (suspend () -> Unit)?,
) : AutoCloseable {
    constructor(
        db: DialbirdDatabase,
        dbFile: File,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        driver: SQLiteDriver = BundledSQLiteDriver(),
    ) : this(db, dbFile, pollIntervalMs, driver, nudgeOverride = null)

    private val lifecycleLock = Any()
    private val mutex = Mutex()
    private var connection: SQLiteConnection? = null
    private var lastDataVersion: Long? = null
    private var lastRevision: Long? = null

    @Volatile
    private var closed = false

    @Volatile
    private var job: Job? = null

    /** Starts polling on [scope] (IO dispatcher) until [close] or scope cancellation. */
    fun start(scope: CoroutineScope): Job = synchronized(lifecycleLock) {
        if (closed) {
            return@synchronized Job().apply { cancel() }
        }
        job?.let { if (it.isActive) return@synchronized it }
        scope.launch(Dispatchers.IO) {
            try {
                while (isActive && !closed) {
                    runSuspendCatching { pollOnce() }
                    delay(pollIntervalMs)
                }
            } finally {
                withContext(NonCancellable) { mutex.withLock { closeConnectionLocked() } }
            }
        }.also { job = it }
    }

    /**
     * Runs one poll. Returns true when an external change to `recordings` was detected and pushed into this
     * process's Room invalidation. The first successful poll only records the baseline.
     *
     * The baseline ([lastDataVersion]/[lastRevision]) only advances once the change was fully handled: a transient
     * failure (SQLITE_BUSY/locked while reading the table or replaying the nudge) leaves it untouched, so the next
     * poll sees the same change again instead of silently swallowing that invalidation.
     */
    suspend fun pollOnce(): Boolean {
        mutex.withLock {
            if (closed) {
                closeConnectionLocked()
                return false
            }
            try {
                val conn = connection ?: openConnectionLocked() ?: return false
                val version = try {
                    readDataVersion(conn)
                } catch (t: Throwable) {
                    closeConnectionLocked()
                    throw t
                } ?: return false
                if (version == lastDataVersion) return false
                // Unreadable right now (another writer holds the lock past busy_timeout): retry on the next poll.
                val revision = readRecordingsRevision(conn) ?: return false
                val previous = lastRevision
                val changed = previous != null && previous != revision
                if (changed) {
                    // Held under the mutex so a concurrent poll cannot record this change as seen before it is replayed.
                    val override = nudgeOverride
                    if (override != null) override() else nudgeRoomObservers()
                }
                // Commits racing with the nudge must still trigger the next scan.
                // A self-nudge has the same revision and will not recurse.
                lastDataVersion = version
                lastRevision = revision
                return changed
            } finally {
                if (closed) {
                    closeConnectionLocked()
                }
            }
        }
    }

    private fun readDataVersion(conn: SQLiteConnection): Long? =
        conn.prepare("PRAGMA data_version").use { stmt -> if (stmt.step()) stmt.getLong(0) else null }

    private fun openConnectionLocked(): SQLiteConnection? {
        // Never create the database file here: Room owns creation, migrations and journal mode.
        if (!dbFile.isFile) return null
        val conn = driver.open(dbFile.absolutePath)
        try {
            conn.prepare("PRAGMA busy_timeout = 10000").use { it.step() }
            installRevisionTriggers(conn)
        } catch (t: Throwable) {
            conn.close()
            throw t
        }
        connection = conn
        return conn
    }

    private fun closeConnectionLocked() {
        runCatching { connection?.close() }
        connection = null
        lastDataVersion = null
    }

    // Persistent (not TEMP) triggers run on the agent's connections too. The counter rolls back
    // with the writer transaction. Exclude our own sentinel so a nudge cannot generate a poll loop.
    private fun installRevisionTriggers(conn: SQLiteConnection) {
        fun execute(sql: String) = conn.prepare(sql).use { it.step() }
        execute("BEGIN IMMEDIATE")
        try {
            execute("CREATE TABLE IF NOT EXISTS desktop_dvr_revision (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)")
            execute("INSERT OR IGNORE INTO desktop_dvr_revision (id, revision) VALUES (1, 0)")
            for (event in listOf("INSERT", "UPDATE", "DELETE")) {
                val row = if (event == "DELETE") "OLD" else "NEW"
                execute(
                    "CREATE TRIGGER IF NOT EXISTS desktop_dvr_$event AFTER $event ON recordings " +
                        "WHEN $row.id <> '$SENTINEL_ID' BEGIN " +
                        "UPDATE desktop_dvr_revision SET revision = revision + 1 WHERE id = 1; END",
                )
            }
            execute("COMMIT")
        } catch (error: Throwable) {
            runCatching { execute("ROLLBACK") }
            throw error
        }
    }

    private fun readRecordingsRevision(conn: SQLiteConnection): Long? =
        conn.prepare("SELECT revision FROM desktop_dvr_revision WHERE id = 1").use { stmt ->
            if (stmt.step()) stmt.getLong(0) else null
        }

    /** Fires this process's Room triggers on `recordings` without leaving any visible change behind. */
    private suspend fun nudgeRoomObservers() {
        val dao = db.recordingDao()
        db.runInWriteTransaction {
            dao.upsert(SENTINEL)
            dao.deleteIdle(SENTINEL.id)
        }
        db.invalidationTracker.refreshAsync()
    }

    override fun close() {
        val running = synchronized(lifecycleLock) {
            closed = true
            val current = job
            job = null
            current
        }
        if (running != null && running.isActive) {
            // The polling loop's finally block closes the dedicated connection once the poll in flight ends.
            running.cancel()
        } else if (mutex.tryLock()) {
            try {
                closeConnectionLocked()
            } finally {
                mutex.unlock()
            }
        }
        // If mutex.tryLock() returned false, an in-flight pollOnce() holds mutex and will see `closed == true`
        // inside its finally block and close the connection deterministically.
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 1_500L
        internal const val SENTINEL_ID = "__dialbird_cross_process_invalidation__"
        private val SENTINEL = Recording(
            id = SENTINEL_ID,
            channelId = SENTINEL_ID,
            sourceId = SENTINEL_ID,
            channelTitle = "",
            groupKey = "",
            feedKey = "",
            title = "",
            startMs = Long.MIN_VALUE,
            endMs = Long.MIN_VALUE,
            status = Recording.SKIPPED,
        )
    }
}
