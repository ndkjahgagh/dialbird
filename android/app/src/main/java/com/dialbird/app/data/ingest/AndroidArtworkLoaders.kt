package com.dialbird.app.data.ingest

import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.memoryCacheMaxSizePercentWhileInBackground
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Size
import com.dialbird.app.DialbirdApplication
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.player.DeviceProfile
import com.dialbird.app.ui.dialbirdOkHttpFetcherFactory
import com.dialbird.app.ui.removeArtworkKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okio.Path.Companion.toOkioPath
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** Android Coil 3 [ImageLoader] factories and memory/disk cache management backed by [IptvHttpClient] OkHttp policies. */
object AndroidArtworkLoaders {
    private const val JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache_v2"
    private const val JELLYFIN_DISK_CACHE_GEN_PREFIX = "jellyfin_image_cache_v3_g"
    private const val JELLYFIN_DISK_CACHE_SCOPED_PREFIX = "jellyfin_image_cache_v4_"
    private const val LEGACY_JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache"
    private const val MAIN_DISK_CACHE_DIR = "image_cache"
    @Volatile
    private var currentJellyfinUserScope: String = ""
    internal const val MIN_MAIN_COIL_RAM_BYTES = 4L * 1024L * 1024L
    internal const val MIN_JELLYFIN_COIL_RAM_BYTES = 2L * 1024L * 1024L
    internal const val MAX_DECODED_ARTWORK_WIDTH_PX = 1920
    internal const val MAX_DECODED_ARTWORK_HEIGHT_PX = 1080

    /** Halves the baseline Coil RAM budget to avoid TV OOMs alongside 4K video decode buffers. */
    internal fun halvedCoilMemoryCacheBytes(baseBudgetBytes: Int): Long =
        (baseBudgetBytes.toLong().coerceAtLeast(0L) / 2L).coerceAtLeast(MIN_MAIN_COIL_RAM_BYTES)

    /** Secondary Jellyfin artwork loader budget is halved alongside the primary Coil cache. */
    internal fun halvedJellyfinMemoryCacheBytes(baseBudgetBytes: Int): Long =
        (halvedCoilMemoryCacheBytes(baseBudgetBytes) / 2L).coerceAtLeast(MIN_JELLYFIN_COIL_RAM_BYTES)

    @Volatile
    var isCoilImageLoaderInitialized: Boolean = false
        private set

    // Account publication and disk I/O never share a lock. In particular, a slow
    // journal clear or directory scan must not stall UI calls to jellyfinImageLoader.
    private val jellyfinLoaderLock = Any()
    private val jellyfinDiskLock = Any()
    private var lastJellyfinCacheRoot: File? = null
    private var openJellyfinDisk: Pair<Any, DiskCache>? = null
    @OptIn(ExperimentalCoroutinesApi::class)
    private val diskCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private class JellyfinLoaderEntry(
        val loader: ImageLoader,
        val pinnedOrigin: HttpUrl,
        val cacheDir: File,
        val userScope: String,
        val identity: Any,
    )


    @Volatile
    private var jellyfinLoaderEntry: JellyfinLoaderEntry? = null

    internal fun imageTrimTarget(level: Int, maxSize: Long): Long? = when {
        DialbirdApplication.shouldClearImageCaches(level) -> 0L
        DialbirdApplication.shouldTrimHalfImageCache(level) -> maxSize.coerceAtLeast(0L) / 2L
        else -> null
    }

    fun trimJellyfinImageMemoryCache(level: Int) {
        val cache = jellyfinLoaderEntry?.loader?.memoryCache ?: return
        val target = imageTrimTarget(level, cache.maxSize) ?: return
        if (target == 0L) cache.clear() else cache.trimToSize(target)
    }

    fun clearJellyfinImageMemoryCache() {
        jellyfinLoaderEntry?.loader?.let { loader ->
            runCatching { loader.memoryCache?.clear() }
        }
    }

    fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) {
        IptvHttpClient.setPlexArtworkAuth(origin.toString(), token)
    }

    fun clearPlexArtworkAuth() {
        IptvHttpClient.clearPlexArtworkAuth()
    }

    fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) {
        synchronized(jellyfinLoaderLock) {
            IptvHttpClient.setJellyfinArtworkAuth(origin.toString(), authHeader)
            val nextScope = authHeader.trim()
            val previous = jellyfinLoaderEntry
            currentJellyfinUserScope = nextScope
            if (previous != null && (previous.userScope != nextScope ||
                    IptvHttpClient.resolveJellyfinArtworkAuthHeader(previous.pinnedOrigin.toString()) != nextScope)
            ) {
                jellyfinLoaderEntry = null
                previous.loader.shutdown()
                scheduleJellyfinCachePurgeAsync(previous.cacheDir.parentFile ?: return, previous.cacheDir)
            }
        }
    }

    /**
     * `P60`: Deterministic origin+user-scoped Jellyfin disk cache directory so artwork persists
     * across cold starts for the same server origin & user while still isolating different
     * origins/users and rotating cleanly on sign-out or server change.
     */
    internal fun stableJellyfinCacheDir(
        cacheRoot: File,
        allowedOrigin: HttpUrl,
        userScope: String = currentJellyfinUserScope,
    ): File {
        val canonicalOrigin = "${allowedOrigin.scheme.lowercase(Locale.US)}://${allowedOrigin.host.lowercase(Locale.US)}:${allowedOrigin.port}"
        val scopeInput = "$canonicalOrigin|${userScope.trim()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(scopeInput.toByteArray(Charsets.UTF_8))
        val hex = digest.take(12).joinToString("") { "%02x".format(Locale.US, it) }
        return File(cacheRoot, "${JELLYFIN_DISK_CACHE_SCOPED_PREFIX}$hex")
    }

    internal fun collectRetiredJellyfinCacheDirs(
        cacheRoot: File,
        retiredDir: File?,
        activeDirName: String?,
    ): List<File> {
        val targets = LinkedHashMap<String, File>()
        val stamp = System.nanoTime()
        fun addOrRotate(dir: File, idx: Int) {
            if (dir.name == activeDirName) return
            if (!dir.exists()) return
            val trash = File(cacheRoot, "jellyfin_image_cache_trash_${stamp}_$idx")
            // Never hand an unrotated directory to the asynchronous delete loop.
            if (dir.renameTo(trash)) targets[trash.name] = trash
        }
        var idx = 0
        if (retiredDir != null && retiredDir.name != activeDirName) {
            addOrRotate(retiredDir, idx++)
        }
        cacheRoot.listFiles { f ->
            f.isDirectory &&
                f.name != activeDirName &&
                (f.name == JELLYFIN_DISK_CACHE_DIR ||
                    f.name == LEGACY_JELLYFIN_DISK_CACHE_DIR ||
                    f.name.startsWith(JELLYFIN_DISK_CACHE_GEN_PREFIX) ||
                    f.name.startsWith(JELLYFIN_DISK_CACHE_SCOPED_PREFIX) ||
                    f.name.startsWith("jellyfin_image_cache_trash_"))
        }?.forEach { leftover ->
            if (leftover.name.startsWith("jellyfin_image_cache_trash_")) {
                targets[leftover.name] = leftover
            } else {
                addOrRotate(leftover, idx++)
            }
        }
        return targets.values.toList()
    }

    // Called under jellyfinDiskLock, before opening a directory or rotating it away.
    // Coil 3's ImageLoader.shutdown() cancels work but does not close its DiskCache.
    private fun closeRetiredDisk() {
        val (owner, disk) = openJellyfinDisk ?: return
        if (owner !== jellyfinLoaderEntry?.identity) {
            disk.shutdown()
            openJellyfinDisk = null
        }
    }

    private fun scheduleJellyfinCachePurgeAsync(cacheRoot: File, retiredDir: File?) {
        diskCleanupScope.launch {
            val targets = synchronized(jellyfinDiskLock) {
                closeRetiredDisk()
                collectRetiredJellyfinCacheDirs(
                    cacheRoot = cacheRoot,
                    retiredDir = retiredDir,
                    activeDirName = jellyfinLoaderEntry?.cacheDir?.name,
                )
            }
            // Only uniquely rotated trash paths can reach this asynchronous delete.
            for (target in targets) runCatching { target.deleteRecursively() }
        }
    }


    @OptIn(ExperimentalCoilApi::class)
    fun evictJellyfinDiskCacheKeysAsync(
        @Suppress("UNUSED_PARAMETER") context: Context,
        keys: Collection<String>,
    ) {
        val cleanKeys = keys.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toSet()
        if (cleanKeys.isEmpty()) return
        val entry = jellyfinLoaderEntry ?: return
        entry.loader.memoryCache?.removeArtworkKeys(cleanKeys)
        diskCleanupScope.launch {
            val disk = entry.loader.diskCache ?: return@launch
            synchronized(jellyfinDiskLock) {
                if (entry !== jellyfinLoaderEntry) return@launch
                for (key in cleanKeys) runCatching { disk.remove(key) }
            }
        }
    }

    internal fun isArtworkCacheDirName(name: String): Boolean =
        name == MAIN_DISK_CACHE_DIR || name.startsWith(LEGACY_JELLYFIN_DISK_CACHE_DIR)

    /**
     * Empties artwork caches. A disk cache that a loader has open is cleared through that loader, because deleting its
     * directory would break the cache journal until restart. Call off Main.
     */
    @OptIn(ExperimentalCoilApi::class)
    fun clearArtworkCaches(context: Context) {
        val appCtx = context.applicationContext
        clearLoaderCaches(SingletonImageLoader.get(appCtx), File(appCtx.cacheDir, MAIN_DISK_CACHE_DIR))
        val entry = jellyfinLoaderEntry
        // Initialize the lazy cache outside our disk lock to avoid opposing lock order.
        val disk = entry?.loader?.diskCache
        val retired = synchronized(jellyfinDiskLock) {
            closeRetiredDisk()
            if (entry != null && entry === jellyfinLoaderEntry) {
                entry.loader.memoryCache?.clear()
                if (disk != null) disk.clear() else entry.cacheDir.deleteRecursively()
            }
            collectRetiredJellyfinCacheDirs(
                cacheRoot = appCtx.cacheDir,
                retiredDir = null,
                activeDirName = jellyfinLoaderEntry?.cacheDir?.name,
            )
        }
        for (dir in retired) runCatching { dir.deleteRecursively() }
    }

    @OptIn(ExperimentalCoilApi::class)
    internal fun clearLoaderCaches(loader: ImageLoader, cacheDir: File) {
        runCatching { loader.memoryCache?.clear() }
        val disk = loader.diskCache
        // Loaders skip the disk cache when space is low, which leaves older files behind with nothing holding them.
        if (disk != null) runCatching { disk.clear() } else runCatching { cacheDir.deleteRecursively() }
    }

    fun shutdownJellyfinImageLoader(context: Context? = null) {
        val appCtx = context?.applicationContext
        synchronized(jellyfinLoaderLock) {
            IptvHttpClient.clearJellyfinArtworkAuth()
            currentJellyfinUserScope = ""
            val prevEntry = jellyfinLoaderEntry
            jellyfinLoaderEntry = null
            prevEntry?.loader?.shutdown()
            val root = appCtx?.cacheDir ?: prevEntry?.cacheDir?.parentFile ?: lastJellyfinCacheRoot
            if (root != null) scheduleJellyfinCachePurgeAsync(root, prevEntry?.cacheDir)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun jellyfinImageLoader(context: Context, allowedOrigin: HttpUrl?): ImageLoader? {
        if (allowedOrigin == null) return null
        if (!StreamUrlResolver.isSafeHttpUrl(allowedOrigin.toString())) return null

        val appCtx = context.applicationContext
        val created: ImageLoader
        synchronized(jellyfinLoaderLock) {
            val lockedScope = currentJellyfinUserScope
            val curEntry = jellyfinLoaderEntry
            if (curEntry != null &&
                curEntry.userScope == lockedScope &&
                IptvHttpClient.sameOrigin(curEntry.pinnedOrigin, allowedOrigin)
            ) {
                return curEntry.loader
            }
            lastJellyfinCacheRoot = appCtx.cacheDir
            val identity = Any()
            val newCacheDir = stableJellyfinCacheDir(appCtx.cacheDir, allowedOrigin, lockedScope)
            if (curEntry != null) {
                runCatching { curEntry.loader.memoryCache?.clear() }
                runCatching { curEntry.loader.shutdown() }
            }
            created = ImageLoader.Builder(appCtx)
                .components {
                    add(dialbirdOkHttpFetcherFactory {
                        IptvHttpClient.createJellyfinArtworkHttpClient(allowedOrigin, authHeaderProvider = {
                            synchronized(jellyfinLoaderLock) {
                                if (identity !== jellyfinLoaderEntry?.identity) throw IOException("Retired artwork loader")
                                IptvHttpClient.resolveJellyfinArtworkAuthHeader(allowedOrigin.toString())
                            }
                        })
                    })
                }
                .allowHardware(true)
                .allowRgb565(false)
                .memoryCacheMaxSizePercentWhileInBackground(0.25)
                .precision(Precision.INEXACT)
                .maxBitmapSize(Size(MAX_DECODED_ARTWORK_WIDTH_PX, MAX_DECODED_ARTWORK_HEIGHT_PX))
                .fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(3))
                .decoderCoroutineContext(Dispatchers.Default.limitedParallelism(2))
                .memoryCache {
                    MemoryCache.Builder()
                        .maxSizeBytes(halvedJellyfinMemoryCacheBytes(DeviceProfile.coilMemoryCacheBytes(appCtx)))
                        .build()
                }
                .diskCache {
                    val diskCapBytes = DeviceProfile.budgetedDiskCacheBytes(
                        cacheDir = appCtx.cacheDir,
                        maxCapBytes = 40L * 1024L * 1024L,
                        minFreeBytes = 200L * 1024L * 1024L,
                    )
                    synchronized(jellyfinDiskLock) {
                        closeRetiredDisk()
                        if (diskCapBytes <= 0L || identity !== jellyfinLoaderEntry?.identity) null
                        else DiskCache.Builder()
                            .directory(newCacheDir.toOkioPath())
                            .maxSizeBytes(diskCapBytes)
                            .build()
                            .also { openJellyfinDisk = identity to it }
                    }
                }
                .crossfade(false)
                .build()
            jellyfinLoaderEntry = JellyfinLoaderEntry(created, allowedOrigin, newCacheDir, lockedScope, identity)
            scheduleJellyfinCachePurgeAsync(appCtx.cacheDir, curEntry?.cacheDir)
        }
        return created
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun createCoilImageLoader(context: Context): ImageLoader {
        isCoilImageLoaderInitialized = true
        val appCtx = context.applicationContext
        return ImageLoader.Builder(appCtx)
            .components {
                add(dialbirdOkHttpFetcherFactory { IptvHttpClient.createArtworkHttpClient() })
            }
            .fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(4))
            .decoderCoroutineContext(Dispatchers.Default.limitedParallelism(2))
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(halvedCoilMemoryCacheBytes(DeviceProfile.coilMemoryCacheBytes(appCtx)))
                    .build()
            }
            .diskCache {
                val diskCapBytes = DeviceProfile.budgetedDiskCacheBytes(
                    cacheDir = appCtx.cacheDir,
                    maxCapBytes = 100L * 1024L * 1024L,
                    minFreeBytes = 200L * 1024L * 1024L,
                )
                if (diskCapBytes > 0L) {
                    DiskCache.Builder()
                        .directory(File(appCtx.cacheDir, MAIN_DISK_CACHE_DIR).toOkioPath())
                        .maxSizeBytes(diskCapBytes)
                        .build()
                } else {
                    null
                }
            }
            .allowRgb565(false)
            .allowHardware(true)
            .memoryCacheMaxSizePercentWhileInBackground(0.25)
            .precision(Precision.INEXACT)
            .maxBitmapSize(Size(MAX_DECODED_ARTWORK_WIDTH_PX, MAX_DECODED_ARTWORK_HEIGHT_PX))
            .crossfade(false)
            .build()
    }
}
