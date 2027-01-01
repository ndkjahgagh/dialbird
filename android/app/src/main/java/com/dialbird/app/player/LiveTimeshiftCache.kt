package com.dialbird.app.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.SimpleCache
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
    private val cleanup = Cleanup()

    fun releaseAndClear(context: Context) {
        cleanup.schedule(context)
    }

    internal class Cleanup {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val scheduled = AtomicBoolean(false)

        fun schedule(context: Context): Job? {
            if (!scheduled.compareAndSet(false, true)) return null
            val appContext = context.applicationContext
            return scope.launch { releaseLegacyDirectory(appContext) }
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

    private fun releaseLegacyDirectory(appContext: Context) {
        val root = appContext.cacheDir
        val dir = File(root, LEGACY_DIR_NAME)
        if (dir.exists()) {
            val dbProvider = StandaloneDatabaseProvider(appContext)
            try {
                runCatching { SimpleCache.delete(dir, dbProvider) }
            } finally {
                runCatching { dbProvider.close() }
            }
            runCatching { dir.deleteRecursively() }
        }
        sweepOrphanSessionFiles(root)
    }
}
