package com.dialbird.app.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import java.io.File

/**
 * Bounded disk-backed LRU cache for long live timeshift profiles (15m / 30m / 60m).
 * Automatically caps disk usage in `cacheDir/dialbird_timeshift` (256 MB – 1 GB) and clears
 * cleanly whenever timeshift is turned off, budget shrinks, or the pool releases.
 */
@UnstableApi
object LiveTimeshiftCache {
    private const val DIR_NAME = "dialbird_timeshift"
    private val lock = Any()
    private var activeCache: SimpleCache? = null
    private var activeBudgetBytes: Long = 0L

    fun wrapLiveDataSourceFactory(
        context: Context,
        upstreamFactory: DataSource.Factory,
        timeshiftSec: Int,
    ): DataSource.Factory {
        if (!LiveTimeshiftPolicy.isDiskBacked(timeshiftSec)) {
            return upstreamFactory
        }
        val budget = LiveTimeshiftPolicy.diskCacheBudgetBytes(timeshiftSec)
        if (budget <= 0L) return upstreamFactory
        val cache = runCatching { getOrCreateCache(context.applicationContext, budget) }.getOrNull()
            ?: return upstreamFactory
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private fun getOrCreateCache(appContext: Context, budgetBytes: Long): SimpleCache? = synchronized(lock) {
        val dir = File(appContext.cacheDir, DIR_NAME)
        val usable = appContext.cacheDir.usableSpace
        // Never consume disk if device has less than 256 MB headroom beyond budget
        val safeBudget = minOf(budgetBytes, (usable - 256L * 1024L * 1024L).coerceAtLeast(0L))
        if (safeBudget < 64L * 1024L * 1024L) {
            releaseAndClearLocked(appContext)
            return@synchronized null
        }
        val existing = activeCache
        if (existing != null && activeBudgetBytes == safeBudget) {
            return@synchronized existing
        }
        releaseAndClearLocked(appContext)
        dir.mkdirs()
        val evictor = LeastRecentlyUsedCacheEvictor(safeBudget)
        val dbProvider = StandaloneDatabaseProvider(appContext)
        return@synchronized SimpleCache(dir, evictor, dbProvider).also {
            activeCache = it
            activeBudgetBytes = safeBudget
        }
    }

    fun releaseAndClear(context: Context) {
        synchronized(lock) {
            releaseAndClearLocked(context.applicationContext)
        }
    }

    private fun releaseAndClearLocked(appContext: Context) {
        val cur = activeCache
        activeCache = null
        activeBudgetBytes = 0L
        runCatching { cur?.release() }
        runCatching { File(appContext.cacheDir, DIR_NAME).deleteRecursively() }
    }
}
