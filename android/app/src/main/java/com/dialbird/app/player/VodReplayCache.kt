package com.dialbird.app.player

import android.content.Context
import android.net.Uri
import android.os.Looper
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 *  - Tracks active `CacheDataSource` reader refcounts so [clear] and [release] NEVER tear down a
 *    live `SimpleCache` or wipe its directory under active readers; while readers are active, cached
 *    keys are evicted safely in-place and full release/wipe is deferred asynchronously onto
 *    [Dispatchers.IO] once the reader refcount returns to zero.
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
    private var activeReaders: Int = 0
    private var deferredClearContext: Context? = null
    private var deferredReleasePending: Boolean = false

    /**
     * Pure lifecycle coordinator for refcount-safe cache eviction vs teardown, testable on JVM
     * without instantiating Android SQLite / `SimpleCache`.
     */
    internal class ActiveCacheLifecycleCoordinator {
        enum class ClearAction {
            EVICT_KEYS_AND_DEFER_WIPE,
            RELEASE_AND_WIPE_NOW,
        }

        private val guard = Any()
        private var readerCount: Int = 0
        private var wipePending: Boolean = false
        private var releasePending: Boolean = false

        fun activeReaderCount(): Int = synchronized(guard) { readerCount }

        fun isWipeDeferred(): Boolean = synchronized(guard) { wipePending }

        fun onReaderOpened() {
            synchronized(guard) {
                readerCount++
            }
        }

        /**
         * Decrements reader count and returns whether a deferred wipe or release should now run
         * (`Pair(shouldWipe, shouldRelease)`).
         */
        fun onReaderClosed(): Pair<Boolean, Boolean> = synchronized(guard) {
            if (readerCount > 0) readerCount--
            if (readerCount == 0) {
                val shouldWipe = wipePending
                val shouldRelease = releasePending
                wipePending = false
                releasePending = false
                shouldWipe to shouldRelease
            } else {
                false to false
            }
        }

        fun requestClear(hasLiveCache: Boolean): ClearAction = synchronized(guard) {
            if (hasLiveCache && readerCount > 0) {
                wipePending = true
                ClearAction.EVICT_KEYS_AND_DEFER_WIPE
            } else {
                wipePending = false
                releasePending = false
                ClearAction.RELEASE_AND_WIPE_NOW
            }
        }

        fun requestRelease(): Boolean = synchronized(guard) {
            if (readerCount > 0) {
                releasePending = true
                false
            } else {
                releasePending = false
                true
            }
        }

        fun resetForTest() {
            synchronized(guard) {
                readerCount = 0
                wipePending = false
                releasePending = false
            }
        }
    }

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

    /**
     * Reference-counting [DataSource] wrapper around `CacheDataSource` so [VodReplayCache] knows
     * whenever any live playback reader holds an open handle against `SimpleCache`.
     */
    internal class RefCountedCacheDataSource(
        private val cached: DataSource.Factory,
        private val upstream: DataSource.Factory,
        private val onAcquireReader: () -> Boolean,
        private val onReleaseReader: () -> Unit,
    ) : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var delegate: DataSource? = null
        private var readerHeld = false

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
            delegate?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long = openInternal { it.open(dataSpec) }

        internal fun openInternal(openAction: (DataSource) -> Long): Long {
            check(delegate == null) { "DataSource already open" }
            // A seek can reopen the same source after another playlist cleared the cache.
            readerHeld = onAcquireReader()
            return try {
                val source = (if (readerHeld) cached else upstream).createDataSource()
                delegate = source
                listeners.forEach(source::addTransferListener)
                openAction(source)
            } catch (t: Throwable) {
                runCatching { close() }
                throw t
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            checkNotNull(delegate).read(buffer, offset, length)

        override fun getUri(): Uri? = delegate?.uri

        override fun getResponseHeaders(): Map<String, List<String>> = delegate?.responseHeaders.orEmpty()

        override fun close() {
            try {
                delegate?.close()
            } finally {
                delegate = null
                if (readerHeld) {
                    readerHeld = false
                    onReleaseReader()
                }
            }
        }
    }

    private fun tryPinCache(expected: SimpleCache): Boolean = synchronized(lock) {
        if (cache !== expected || deferredClearContext != null || deferredReleasePending) return@synchronized false
        activeReaders++
        true
    }

    private fun onCacheReaderReleased() {
        val deferredCtx: Context?
        val shouldReleaseOnly: Boolean
        synchronized(lock) {
            if (activeReaders > 0) activeReaders--
            if (activeReaders == 0) {
                // Keep the cache unpinnable until the IO task has actually released it.
                deferredCtx = deferredClearContext
                shouldReleaseOnly = deferredCtx == null && deferredReleasePending
            } else {
                deferredCtx = null
                shouldReleaseOnly = false
            }
        }
        if (deferredCtx != null) {
            cleanupScope.launch { clearOffMain(deferredCtx) }
        } else if (shouldReleaseOnly) {
            cleanupScope.launch { releaseIfIdle() }
        }
    }

    internal fun activeReaderCountForTest(): Int = synchronized(lock) { activeReaders }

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
                    deferredClearContext = null
                    deferredReleasePending = false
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
        val cacheFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setCacheKeyFactory(SECRET_FREE_CACHE_KEY_FACTORY)
            .setUpstreamDataSourceFactory(hidingUpstream)
            .setCacheWriteDataSinkFactory(sinkFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return DataSource.Factory {
            RefCountedCacheDataSource(
                cached = cacheFactory,
                upstream = upstreamFactory,
                onAcquireReader = { tryPinCache(simpleCache) },
                onReleaseReader = ::onCacheReaderReleased,
            )
        }
    }

    /**
     * Clears cached VOD fragments and metadata.
     *
     * - If invoked on Android's Main thread, dispatches asynchronously onto [Dispatchers.IO] so
     *   caller/Main thread is never blocked by flash/SQLite I/O.
     * - If live [CacheDataSource] readers are active, evicts cached resources in-place without
     *   releasing [SimpleCache] or deleting the directory, deferring full teardown until the last
     *   active reader closes.
     */
    fun clear(context: Context) {
        val appCtx = context.applicationContext
        if (isMainThread()) {
            clearAsync(appCtx)
            return
        }
        clearOffMain(appCtx)
    }

    private fun clearOffMain(appCtx: Context) {
        val activeCacheToEvict: SimpleCache? = synchronized(lock) {
            val liveCache = cache
            if (liveCache != null && activeReaders > 0) {
                deferredClearContext = appCtx
                liveCache
            } else {
                deferredClearContext = null
                deferredReleasePending = false
                runCatching { liveCache?.release() }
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
                null
            }
        }
        if (activeCacheToEvict != null) {
            val keys = runCatching { activeCacheToEvict.keys.toList() }.getOrDefault(emptyList())
            for (key in keys) {
                runCatching { activeCacheToEvict.removeResource(key) }
            }
        }
    }

    fun clearAsync(context: Context) {
        val appCtx = context.applicationContext
        cleanupScope.launch { clearOffMain(appCtx) }
    }

    /**
     * Asynchronously sweeps orphaned temporary files under [cacheRoot]`/media3_vod_cache` on
     * [dispatcher] (defaulting to [Dispatchers.IO]) without touching active cache instances.
     */
    internal fun sweepOrphanCacheFilesAsync(
        cacheRoot: File,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Job = CoroutineScope(SupervisorJob() + dispatcher).launch {
        synchronized(lock) {
            if (cache != null || activeReaders > 0) return@launch
            val dir = File(cacheRoot, DIR_NAME)
            if (!dir.exists() || !dir.isDirectory) return@launch
            dir.listFiles()?.forEach { child ->
                if (child.name.endsWith(".tmp") || child.name.endsWith(".orphan")) {
                    runCatching { child.deleteRecursively() }
                }
            }
        }
    }

    fun release() {
        val shouldReleaseNow = synchronized(lock) {
            if (activeReaders > 0) {
                deferredReleasePending = true
                false
            } else {
                deferredReleasePending = false
                true
            }
        }
        if (shouldReleaseNow) {
            if (isMainThread()) {
                cleanupScope.launch { releaseIfIdle() }
            } else {
                releaseIfIdle()
            }
        }
    }

    private fun releaseIfIdle() {
        synchronized(lock) {
            if (activeReaders > 0) {
                deferredReleasePending = true
                return
            }
            runCatching { cache?.release() }
            cache = null
            runCatching { dbProvider?.close() }
            dbProvider = null
            deferredReleasePending = false
        }
    }

    private fun isMainThread(): Boolean = runCatching {
        val mainLooper = Looper.getMainLooper()
        mainLooper != null && Looper.myLooper() === mainLooper
    }.getOrDefault(false)
}
