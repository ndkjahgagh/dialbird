package com.dialbird.app.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest

/**
 * Storage-budgeted VOD-only disk cache (`SimpleCache`) strictly for progressive Sports Replay VOD.
 *
 * Security & lifecycle invariants:
 *  - NEVER wraps live TV, catch-up, HLS/DASH manifests, or saved recordings (`B-H1`).
 *  - Uses opaque secret-free cache keys (`vod_replay:<replayId>` with SHA-256 fallback) and wraps
 *    upstream with [UriHidingDataSource] so Media3 never persists raw provider URLs, credentials,
 *    or `exo_redir` redirected URLs into unencrypted `exoplayer_internal.db` / `cached_content_index.exi`.
 *  - All filesystem / `/proc/self/fd` / SQLite cache opens run off the Main thread via [acquireCacheOffMain].
 *  - Storage cap is `min(128 MiB, 5% usableSpace)` and bypassed below 200 MiB free or high FD pressure.
 */
@UnstableApi
object VodReplayCache {
    private const val DIR_NAME = "media3_vod_cache"
    private const val MAX_CACHE_BYTES = 128L * 1024L * 1024L
    private const val FRAGMENT_SIZE_BYTES = 2L * 1024L * 1024L

    private val lock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cache: SimpleCache? = null
    private var dbProvider: StandaloneDatabaseProvider? = null

    internal val SECRET_FREE_CACHE_KEY_FACTORY = CacheKeyFactory { dataSpec ->
        dataSpec.key?.takeIf { it.isNotBlank() } ?: sha256CacheKey(dataSpec.uri.toString())
    }

    internal fun sha256CacheKey(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return "vod_sha256:$hex"
    }

    private const val HEX_CHARS = "0123456789abcdef"

    /**
     * Prevents [CacheDataSource] from observing a redirected upstream URI and persisting it into
     * `ContentMetadata.KEY_REDIRECTED_URI` (`exo_redir`) inside unencrypted `SimpleCache` metadata.
     * Safe for progressive single-file VOD streams (which have no relative manifest sub-URLs).
     */
    internal class UriHidingDataSource(
        private val upstream: DataSource,
    ) : DataSource {
        private var requestedUri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            requestedUri = dataSpec.uri
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            upstream.read(buffer, offset, length)

        override fun getUri(): Uri? = requestedUri ?: upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        override fun close() {
            requestedUri = null
            upstream.close()
        }
    }

    /** Call ONLY on a background/IO thread (performs `/proc/self/fd`, `usableSpace`, and SQLite init). */
    fun acquireCacheOffMain(context: Context): SimpleCache? {
        if (DeviceProfile.isFdPressureHigh()) return null
        cache?.let { return it }
        val appCtx = context.applicationContext
        val maxBytes = DeviceProfile.budgetedDiskCacheBytes(
            cacheDir = appCtx.cacheDir,
            maxCapBytes = MAX_CACHE_BYTES,
            minFreeBytes = 200L * 1024L * 1024L,
        )
        if (maxBytes <= 0L) return null
        return synchronized(lock) {
            cache?.let { return@synchronized it }
            val provider = StandaloneDatabaseProvider(appCtx)
            runCatching {
                val dir = File(appCtx.cacheDir, DIR_NAME)
                if (!dir.exists()) dir.mkdirs()
                SimpleCache(
                    dir,
                    LeastRecentlyUsedCacheEvictor(maxBytes),
                    provider,
                ).also {
                    cache = it
                    dbProvider = provider
                }
            }.onFailure {
                runCatching { provider.close() }
            }.getOrNull()
        }
    }

    /** Wraps [upstreamFactory] synchronously on Main using a pre-acquired [simpleCache] (zero disk I/O). */
    fun wrapVodDataSourceFactory(
        simpleCache: SimpleCache?,
        upstreamFactory: DataSource.Factory,
    ): DataSource.Factory {
        if (simpleCache == null) return upstreamFactory
        val hidingUpstream = DataSource.Factory { UriHidingDataSource(upstreamFactory.createDataSource()) }
        val sinkFactory = CacheDataSink.Factory()
            .setCache(simpleCache)
            .setFragmentSize(FRAGMENT_SIZE_BYTES)
        return CacheDataSource.Factory()
            .setCache(simpleCache)
            .setCacheKeyFactory(SECRET_FREE_CACHE_KEY_FACTORY)
            .setUpstreamDataSourceFactory(hidingUpstream)
            .setCacheWriteDataSinkFactory(sinkFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /** Clears all cached VOD fragments and metadata on disk. Must be called off Main thread. */
    fun clear(context: Context) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            runCatching { cache?.release() }
            cache = null
            runCatching { dbProvider?.close() }
            dbProvider = null
            val dir = File(appCtx.cacheDir, DIR_NAME)
            val deleteDb = StandaloneDatabaseProvider(appCtx)
            try {
                runCatching { SimpleCache.delete(dir, deleteDb) }
            } finally {
                runCatching { deleteDb.close() }
            }
            runCatching { dir.deleteRecursively() }
        }
    }

    fun clearAsync(context: Context) {
        val appCtx = context.applicationContext
        cleanupScope.launch { clear(appCtx) }
    }

    fun release() {
        synchronized(lock) {
            runCatching { cache?.release() }
            cache = null
            runCatching { dbProvider?.close() }
            dbProvider = null
        }
    }
}
