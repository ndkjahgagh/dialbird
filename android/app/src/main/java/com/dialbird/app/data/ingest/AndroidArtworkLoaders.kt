package com.dialbird.app.data.ingest

import android.content.Context
import coil3.ImageLoader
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

/** Android Coil 3 [ImageLoader] factories and memory/disk cache management backed by [IptvHttpClient] OkHttp policies. */
object AndroidArtworkLoaders {
    private const val JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache_v2"
    private const val LEGACY_JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache"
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

    private fun rotateJellyfinCacheDirsForAsyncPurge(appCtx: Context): List<File> {
        val trashDirs = ArrayList<File>(2)
        val stamp = System.nanoTime()
        listOf(
            File(appCtx.cacheDir, JELLYFIN_DISK_CACHE_DIR),
            File(appCtx.cacheDir, LEGACY_JELLYFIN_DISK_CACHE_DIR),
        ).forEachIndexed { idx, dir ->
            if (dir.exists()) {
                val trash = File(appCtx.cacheDir, "jellyfin_image_cache_trash_${stamp}_$idx")
                if (dir.renameTo(trash)) {
                    trashDirs.add(trash)
                } else {
                    trashDirs.add(dir)
                }
            }
        }
        return trashDirs
    }

    private fun scheduleJellyfinCachePurgeAsync(
        appCtx: Context,
        preRotatedTargets: List<File> = emptyList(),
    ): Job {
        val prev = pendingJellyfinCacheCleanup
        val job = diskCleanupScope.launch {
            prev?.join()
            for (target in preRotatedTargets) {
                if (target.exists()) {
                    runCatching { target.deleteRecursively() }
                }
            }
            val cacheDir = File(appCtx.cacheDir, JELLYFIN_DISK_CACHE_DIR)
            if (preRotatedTargets.isEmpty() && cacheDir.exists()) {
                runCatching { cacheDir.deleteRecursively() }
            }
            val legacyDir = File(appCtx.cacheDir, LEGACY_JELLYFIN_DISK_CACHE_DIR)
            if (preRotatedTargets.isEmpty() && legacyDir.exists()) {
                runCatching { legacyDir.deleteRecursively() }
            }
            appCtx.cacheDir
                .listFiles { f -> f.isDirectory && f.name.startsWith("jellyfin_image_cache_trash_") }
                ?.forEach { leftover -> runCatching { leftover.deleteRecursively() } }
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

    fun shutdownJellyfinImageLoader(context: Context? = null) {
        val appCtx = context?.applicationContext
        synchronized(jellyfinLoaderLock) {
            IptvHttpClient.clearJellyfinArtworkAuth()
            val prev = jellyfinLoaderEntry?.loader
            jellyfinLoaderEntry = null
            if (prev != null) {
                runCatching { prev.memoryCache?.clear() }
                runCatching { prev.shutdown() }
            }
            if (appCtx != null) {
                val rotated = rotateJellyfinCacheDirsForAsyncPurge(appCtx)
                scheduleJellyfinCachePurgeAsync(appCtx, rotated)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun jellyfinImageLoader(context: Context, allowedOrigin: HttpUrl?): ImageLoader? {
        if (allowedOrigin == null) return null
        if (!StreamUrlResolver.isSafeHttpUrl(allowedOrigin.toString())) return null
        val entry = jellyfinLoaderEntry
        if (entry != null && IptvHttpClient.sameOrigin(entry.pinnedOrigin, allowedOrigin)) {
            return entry.loader
        }
        val appCtx = context.applicationContext
        val created: ImageLoader
        synchronized(jellyfinLoaderLock) {
            val curEntry = jellyfinLoaderEntry
            if (curEntry != null && IptvHttpClient.sameOrigin(curEntry.pinnedOrigin, allowedOrigin)) {
                return curEntry.loader
            }
            if (curEntry != null) {
                runCatching { curEntry.loader.memoryCache?.clear() }
                runCatching { curEntry.loader.shutdown() }
                val rotated = rotateJellyfinCacheDirsForAsyncPurge(appCtx)
                scheduleJellyfinCachePurgeAsync(appCtx, rotated)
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
                            .directory(File(appCtx.cacheDir, JELLYFIN_DISK_CACHE_DIR).toOkioPath())
                            .maxSizeBytes(diskCapBytes)
                            .build()
                    } else {
                        null
                    }
                }
                .crossfade(false)
                .build()
            jellyfinLoaderEntry = JellyfinLoaderEntry(created, allowedOrigin)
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
                        .directory(File(appCtx.cacheDir, "image_cache").toOkioPath())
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
