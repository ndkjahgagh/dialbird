package com.dialbird.app.data.ingest

import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Size
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.player.DeviceProfile
import com.dialbird.app.ui.dialbirdOkHttpFetcherFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okio.Path.Companion.toOkioPath
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Android Coil 3 [ImageLoader] factories and memory/disk cache management backed by [IptvHttpClient] OkHttp policies. */
object AndroidArtworkLoaders {
    private const val JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache_v2"
    private const val JELLYFIN_DISK_CACHE_GEN_PREFIX = "jellyfin_image_cache_v3_g"
    private const val JELLYFIN_DISK_CACHE_SCOPED_PREFIX = "jellyfin_image_cache_v4_"
    private const val LEGACY_JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache"
    private const val MAIN_DISK_CACHE_DIR = "image_cache"
    private val jellyfinCacheGenCounter = AtomicLong(0L)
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

    private val jellyfinLoaderLock = Any()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val diskCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private class JellyfinLoaderEntry(
        val loader: ImageLoader,
        val pinnedOrigin: HttpUrl,
        val cacheDir: File,
        val userScope: String,
    )

    @Volatile
    private var pendingJellyfinCacheCleanup: Job? = null

    @Volatile
    private var jellyfinLoaderEntry: JellyfinLoaderEntry? = null

    fun hasJellyfinImageLoader(): Boolean = jellyfinLoaderEntry != null

    fun trimJellyfinImageMemoryCache(@Suppress("UNUSED_PARAMETER") level: Int) {
        jellyfinLoaderEntry?.loader?.memoryCache?.let { cache ->
            runCatching { cache.trimToSize((cache.maxSize / 2L).coerceAtLeast(0L)) }
        }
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

    fun setJellyfinUserScope(userScope: String?) {
        currentJellyfinUserScope = userScope?.trim().orEmpty()
    }

    internal fun nextJellyfinCacheDir(cacheRoot: File): File {
        val gen = jellyfinCacheGenCounter.incrementAndGet()
        val stamp = System.nanoTime()
        return File(cacheRoot, "${JELLYFIN_DISK_CACHE_GEN_PREFIX}${gen}_$stamp")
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

    private fun scheduleJellyfinCachePurgeAsync(
        appCtx: Context,
        retiredDir: File?,
        activeDirName: String? = null,
    ): Job {
        val prev = pendingJellyfinCacheCleanup
        val scheduledEntry = jellyfinLoaderEntry
        val job = diskCleanupScope.launch {
            prev?.join()
            val retiredTargets = synchronized(jellyfinLoaderLock) {
                // A newer account schedules its own purge. Keep selection and rotation
                // under the same lock as loader creation, then remove trash outside it.
                if (scheduledEntry !== jellyfinLoaderEntry) return@launch
                collectRetiredJellyfinCacheDirs(
                    cacheRoot = appCtx.cacheDir,
                    retiredDir = retiredDir,
                    activeDirName = scheduledEntry?.cacheDir?.name ?: activeDirName,
                )
            }
            for (target in retiredTargets) {
                if (target.name == jellyfinLoaderEntry?.cacheDir?.name) continue
                if (target.exists()) {
                    runCatching { target.deleteRecursively() }
                }
            }
        }
        pendingJellyfinCacheCleanup = job
        return job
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
            .toList()
        if (cleanKeys.isEmpty()) return
        val loader = jellyfinLoaderEntry?.loader ?: return
        for (k in cleanKeys) {
            runCatching { loader.memoryCache?.remove(MemoryCache.Key(k)) }
        }
        diskCleanupScope.launch {
            val disk = loader.diskCache ?: return@launch
            for (k in cleanKeys) {
                runCatching { disk.remove(k) }
            }
        }
    }

    internal fun isArtworkCacheDirName(name: String): Boolean =
        name == MAIN_DISK_CACHE_DIR || name.startsWith(LEGACY_JELLYFIN_DISK_CACHE_DIR)

    /**
     * Empties artwork caches. A disk cache that a loader has open is cleared through that loader, because deleting its
     * directory would break the cache journal until restart. Call off Main.
     */
    fun clearArtworkCaches(context: Context) {
        val appCtx = context.applicationContext
        clearLoaderCaches(SingletonImageLoader.get(appCtx), File(appCtx.cacheDir, MAIN_DISK_CACHE_DIR))
        val retired = synchronized(jellyfinLoaderLock) {
            val entry = jellyfinLoaderEntry
            if (entry != null) clearLoaderCaches(entry.loader, entry.cacheDir)
            collectRetiredJellyfinCacheDirs(
                cacheRoot = appCtx.cacheDir,
                retiredDir = null,
                activeDirName = entry?.cacheDir?.name,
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
            if (prevEntry != null) {
                runCatching { prevEntry.loader.memoryCache?.clear() }
                runCatching { prevEntry.loader.shutdown() }
            }
            if (appCtx != null) {
                scheduleJellyfinCachePurgeAsync(
                    appCtx = appCtx,
                    retiredDir = prevEntry?.cacheDir,
                    activeDirName = null,
                )
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun jellyfinImageLoader(context: Context, allowedOrigin: HttpUrl?): ImageLoader? {
        if (allowedOrigin == null) return null
        if (!StreamUrlResolver.isSafeHttpUrl(allowedOrigin.toString())) return null
        val activeScope = currentJellyfinUserScope
        val entry = jellyfinLoaderEntry
        if (entry != null &&
            entry.userScope == activeScope &&
            IptvHttpClient.sameOrigin(entry.pinnedOrigin, allowedOrigin)
        ) {
            return entry.loader
        }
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
            val newCacheDir = stableJellyfinCacheDir(appCtx.cacheDir, allowedOrigin, lockedScope)
            if (curEntry != null) {
                runCatching { curEntry.loader.memoryCache?.clear() }
                runCatching { curEntry.loader.shutdown() }
            }
            created = ImageLoader.Builder(appCtx)
                .components {
                    add(dialbirdOkHttpFetcherFactory { IptvHttpClient.createJellyfinArtworkHttpClient(allowedOrigin) })
                }
                .allowHardware(true)
                .allowRgb565(true)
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
                    if (diskCapBytes > 0L) {
                        DiskCache.Builder()
                            .directory(newCacheDir.toOkioPath())
                            .maxSizeBytes(diskCapBytes)
                            .build()
                    } else {
                        null
                    }
                }
                .crossfade(false)
                .build()
            jellyfinLoaderEntry = JellyfinLoaderEntry(created, allowedOrigin, newCacheDir, lockedScope)
            scheduleJellyfinCachePurgeAsync(
                appCtx = appCtx,
                retiredDir = curEntry?.cacheDir,
                activeDirName = newCacheDir.name,
            )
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
            .allowRgb565(true)
            .allowHardware(true)
            .precision(Precision.INEXACT)
            .maxBitmapSize(Size(MAX_DECODED_ARTWORK_WIDTH_PX, MAX_DECODED_ARTWORK_HEIGHT_PX))
            .crossfade(false)
            .build()
    }
}
