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
import java.lang.ref.WeakReference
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
 *  - Tracks active `CacheDataSource` reader refcounts so [clear] NEVER tears down a
 *    live `SimpleCache` or wipe its directory under active readers; while readers are active, cached
 *    keys are evicted safely in-place and full release/wipe is deferred asynchronously onto
 *    [Dispatchers.IO] once the reader refcount returns to zero.
 *  - Storage cap is `min(128 MiB, 5% usableSpace)` and bypassed below 200 MiB free or high FD pressure.
 */
@UnstableApi
object VodReplayCache {
    internal const val DIR_NAME = "media3_vod_cache"
    private const val MAX_CACHE_BYTES = 128L * 1024L * 1024L
    private const val FRAGMENT_SIZE_BYTES = 2L * 1024L * 1024L

    private val lock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cache: SimpleCache? = null
    private var cacheBudget = 0L
    private var dbProvider: StandaloneDatabaseProvider? = null
    private val lifecycle = ActiveCacheLifecycleCoordinator()
    private var deferredClearContextRef: WeakReference<Context>? = null
    private var deferredClearDir: File? = null

    /**
     * Reader count and pending-teardown state for the live cache, testable on JVM without
     * instantiating Android SQLite / `SimpleCache`. Not thread-safe: callers hold [lock].
     */
    internal class ActiveCacheLifecycleCoordinator {
        enum class ClearAction {
            EVICT_KEYS_AND_DEFER_WIPE,
            RELEASE_AND_WIPE_NOW,
        }

        enum class DeferredTeardown {
            NONE,
            RELEASE,
            WIPE,
        }

        var activeReaderCount: Int = 0
            private set
        private var wipePending: Boolean = false
        private var releasePending: Boolean = false

        /** Refuses new readers from the moment a teardown is requested until it has actually run. */
        fun tryOpenReader(): Boolean {
            if (wipePending || releasePending) return false
            activeReaderCount++
            return true
        }

        /**
         * Returns the teardown to run now. It stays pending, keeping the cache unpinnable, until
         * [requestRelease] succeeds or [onTeardownComplete] is called.
         */
        fun onReaderClosed(): DeferredTeardown {
            if (activeReaderCount > 0) activeReaderCount--
            return when {
                activeReaderCount > 0 -> DeferredTeardown.NONE
                wipePending -> DeferredTeardown.WIPE
                releasePending -> DeferredTeardown.RELEASE
                else -> DeferredTeardown.NONE
            }
        }

        fun requestClear(hasLiveCache: Boolean): ClearAction =
            if (hasLiveCache && activeReaderCount > 0) {
                wipePending = true
                ClearAction.EVICT_KEYS_AND_DEFER_WIPE
            } else {
                ClearAction.RELEASE_AND_WIPE_NOW
            }

        /** Returns true when the caller may release now; otherwise the release waits for the last reader. */
        fun requestRelease(): Boolean {
            releasePending = activeReaderCount > 0
            return !releasePending
        }

        fun onTeardownComplete() {
            wipePending = false
            releasePending = false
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
        cache === expected && lifecycle.tryOpenReader()
    }

    private fun onCacheReaderReleased() {
        val teardown: ActiveCacheLifecycleCoordinator.DeferredTeardown
        val deferredCtx: Context?
        val deferredDir: File?
        synchronized(lock) {
            teardown = lifecycle.onReaderClosed()
            deferredCtx = deferredClearContextRef?.get()
            deferredDir = deferredClearDir
        }
        when (teardown) {
            ActiveCacheLifecycleCoordinator.DeferredTeardown.NONE -> Unit
            ActiveCacheLifecycleCoordinator.DeferredTeardown.RELEASE -> cleanupScope.launch { releaseIfIdle() }
            ActiveCacheLifecycleCoordinator.DeferredTeardown.WIPE ->
                when {
                    deferredCtx != null -> cleanupScope.launch { clearOffMain(deferredCtx) }
                    deferredDir != null -> cleanupScope.launch { runCatching { deferredDir.deleteRecursively() } }
                }
        }
    }

    /** Call ONLY on a background/IO thread (performs `/proc/self/fd`, `usableSpace`, and SQLite init). */
    fun acquireCacheOffMain(context: Context): SimpleCache? {
        if (DeviceProfile.isFdPressureHigh()) return null
        val appCtx = context.applicationContext
        val maxBytes = DeviceProfile.budgetedDiskCacheBytes(
            cacheDir = appCtx.cacheDir,
            maxCapBytes = MAX_CACHE_BYTES,
            minFreeBytes = 200L * 1024L * 1024L,
        )
        return synchronized(lock) {
            cache?.let {
                if (cacheBudget <= maxBytes) return@synchronized it
                // Never resize while pinned. Block further opens until the old
                // reader drains, then rebuild lazily under the smaller budget.
                releaseIfIdle()
                if (cache != null) return@synchronized null
            }
            if (maxBytes <= 0L) return@synchronized null
            val provider = StandaloneDatabaseProvider(appCtx)
            runCatching {
                val dir = File(appCtx.cacheDir, DIR_NAME)
                if (!dir.exists()) {
                    dir.mkdirs()
                } else if (lifecycle.activeReaderCount == 0) {
                    sweepOrphanFilesInDirLocked(dir)
                }
                SimpleCache(
                    dir,
                    LeastRecentlyUsedCacheEvictor(maxBytes),
                    provider,
                ).also {
                    cache = it
                    cacheBudget = maxBytes
                    dbProvider = provider
                    deferredClearContextRef = null
                    deferredClearDir = null
                    lifecycle.onTeardownComplete()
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
            val action = lifecycle.requestClear(hasLiveCache = liveCache != null)
            if (action == ActiveCacheLifecycleCoordinator.ClearAction.EVICT_KEYS_AND_DEFER_WIPE) {
                deferredClearContextRef = WeakReference(appCtx)
                deferredClearDir = File(appCtx.cacheDir, DIR_NAME)
                liveCache
            } else {
                deferredClearContextRef = null
                deferredClearDir = null
                runCatching { liveCache?.release() }
                cache = null
                lifecycle.onTeardownComplete()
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

    private fun sweepOrphanFilesInDirLocked(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            if (child.name.endsWith(".tmp") || child.name.endsWith(".orphan")) {
                runCatching { child.deleteRecursively() }
            }
        }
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
            if (cache != null || lifecycle.activeReaderCount > 0) return@launch
            sweepOrphanFilesInDirLocked(File(cacheRoot, DIR_NAME))
        }
    }

    private fun releaseIfIdle() {
        synchronized(lock) {
            if (!lifecycle.requestRelease()) return
            runCatching { cache?.release() }
            cache = null
            runCatching { dbProvider?.close() }
            dbProvider = null
        }
    }

    private fun isMainThread(): Boolean = runCatching {
        val mainLooper = Looper.getMainLooper()
        mainLooper != null && Looper.myLooper() === mainLooper
    }.getOrDefault(false)
}
