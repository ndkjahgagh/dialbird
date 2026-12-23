package com.dialbird.app.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Asynchronously sweeps any leftover legacy timeshift cache or session ring directories off Main
 * onto [Dispatchers.IO].
 */
@UnstableApi
object LiveTimeshiftCache {
    private const val LEGACY_DIR_NAME = "dialbird_timeshift"
    private const val LEGACY_SESSION_DIR_NAME = "dialbird_timeshift_sessions"
    private const val LEGACY_MPV_DIR_NAME = "mpv_timeshift"
    private val lock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleaned = AtomicBoolean(false)

    /**
     * Dispatches one-time legacy timeshift directory + orphan ring-file cleanup unconditionally
     * onto [Dispatchers.IO] so caller/Main startup is never blocked by flash I/O.
     */
    fun releaseAndClear(context: Context) {
        if (cleaned.get()) return
        val appContext = context.applicationContext
        cleanupScope.launch(Dispatchers.IO) {
            synchronized(lock) {
                if (cleaned.compareAndSet(false, true)) {
                    releaseLegacyDirLocked(appContext)
                }
            }
        }
    }

    /**
     * Asynchronously sweeps orphaned `timeshift_*.bin` ring files under [cacheRoot] on
     * [dispatcher] (defaulting to [Dispatchers.IO]).
     */
    internal fun sweepOrphanSessionFilesAsync(
        cacheRoot: File,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Job = CoroutineScope(SupervisorJob() + dispatcher).launch {
        synchronized(lock) {
            sweepOrphanSessionFiles(cacheRoot)
        }
    }

    internal fun sweepOrphanSessionFiles(cacheRoot: File) {
        runCatching { File(cacheRoot, LEGACY_MPV_DIR_NAME).deleteRecursively() }
        val sessionDir = File(cacheRoot, LEGACY_SESSION_DIR_NAME)
        if (!sessionDir.exists() || !sessionDir.isDirectory) return
        sessionDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("timeshift_") && f.name.endsWith(".bin")) {
                runCatching { f.delete() }
            }
        }
        if (sessionDir.listFiles().isNullOrEmpty()) {
            runCatching { sessionDir.delete() }
        }
    }

    private fun releaseLegacyDirLocked(appContext: Context) {
        val dir = File(appContext.cacheDir, LEGACY_DIR_NAME)
        if (dir.exists()) {
            val dbProvider = StandaloneDatabaseProvider(appContext)
            try {
                runCatching { SimpleCache.delete(dir, dbProvider) }
            } finally {
                runCatching { dbProvider.close() }
            }
            runCatching { dir.deleteRecursively() }
        }
        sweepOrphanSessionFiles(appContext.cacheDir)
    }
}
