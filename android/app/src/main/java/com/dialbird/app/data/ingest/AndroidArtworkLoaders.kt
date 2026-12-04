package com.dialbird.app.data.ingest

import android.content.Context
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.request.crossfade
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.player.DeviceProfile
import com.dialbird.app.ui.dialbirdOkHttpFetcherFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okio.Path.Companion.toOkioPath
import java.io.File

/** Android Coil 3 [ImageLoader] factories and memory/disk cache management backed by [IptvHttpClient] OkHttp policies. */
object AndroidArtworkLoaders {
    private const val JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache_v2"
    private const val LEGACY_JELLYFIN_DISK_CACHE_DIR = "jellyfin_image_cache"

    @Volatile
    var isCoilImageLoaderInitialized: Boolean = false
        private set

    private val jellyfinLoaderLock = Any()
    private val diskCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var jellyfinImageLoaderRef: ImageLoader? = null

    @Volatile
    private var jellyfinPinnedOriginRef: HttpUrl? = null

    fun hasJellyfinImageLoader(): Boolean = jellyfinImageLoaderRef != null

    fun trimJellyfinImageMemoryCache(@Suppress("UNUSED_PARAMETER") level: Int) {
        jellyfinImageLoaderRef?.memoryCache?.let { cache ->
            runCatching { cache.trimToSize((cache.maxSize / 2L).coerceAtLeast(0L)) }
        }
    }

    fun clearJellyfinImageMemoryCache() {
        jellyfinImageLoaderRef?.let { loader ->
            runCatching { loader.memoryCache?.clear() }
        }
    }

    private fun rotateJellyfinDiskCacheToTrashLocked(appCtx: Context): File? {
        val cacheDir = File(appCtx.cacheDir, JELLYFIN_DISK_CACHE_DIR)
        if (!cacheDir.exists()) return null
        val trash = File(appCtx.cacheDir, "jellyfin_image_cache_trash_${System.nanoTime()}")
        if (cacheDir.renameTo(trash)) return trash
        runCatching { cacheDir.deleteRecursively() }
        return null
    }

    private fun deleteJellyfinTrashAsync(appCtx: Context, primaryTrash: File?) {
        diskCleanupScope.launch {
            if (primaryTrash != null) {
                runCatching { primaryTrash.deleteRecursively() }
            }
            val legacyDir = File(appCtx.cacheDir, LEGACY_JELLYFIN_DISK_CACHE_DIR)
            if (legacyDir.exists()) {
                runCatching { legacyDir.deleteRecursively() }
            }
            appCtx.cacheDir
                .listFiles { f -> f.isDirectory && f.name.startsWith("jellyfin_image_cache_trash_") }
                ?.forEach { leftover -> runCatching { leftover.deleteRecursively() } }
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
            .toList()
        if (cleanKeys.isEmpty()) return
        val loader = jellyfinImageLoaderRef ?: return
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
        val trashDir = synchronized(jellyfinLoaderLock) {
            IptvHttpClient.clearJellyfinArtworkAuth()
            val prev = jellyfinImageLoaderRef
            jellyfinImageLoaderRef = null
            jellyfinPinnedOriginRef = null
            if (prev != null) {
                runCatching { prev.memoryCache?.clear() }
                runCatching { prev.shutdown() }
            }
            if (appCtx != null) rotateJellyfinDiskCacheToTrashLocked(appCtx) else null
        }
        if (appCtx != null) {
            deleteJellyfinTrashAsync(appCtx, trashDir)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun jellyfinImageLoader(context: Context, allowedOrigin: HttpUrl?): ImageLoader? {
        if (allowedOrigin == null) return null
        if (!StreamUrlResolver.isSafeHttpUrl(allowedOrigin.toString())) return null
        val existing = jellyfinImageLoaderRef
        val existingOrigin = jellyfinPinnedOriginRef
        if (existing != null && existingOrigin != null && IptvHttpClient.sameOrigin(existingOrigin, allowedOrigin)) {
            return existing
        }
        val appCtx = context.applicationContext
        val trashDir: File?
        val created: ImageLoader
        synchronized(jellyfinLoaderLock) {
            val cur = jellyfinImageLoaderRef
            val curOrigin = jellyfinPinnedOriginRef
            if (cur != null && curOrigin != null && IptvHttpClient.sameOrigin(curOrigin, allowedOrigin)) {
                return cur
            }
            if (cur != null) {
                runCatching { cur.memoryCache?.clear() }
                runCatching { cur.shutdown() }
            }
            trashDir = if (cur != null) rotateJellyfinDiskCacheToTrashLocked(appCtx) else null
            val diskCapBytes = DeviceProfile.budgetedDiskCacheBytes(
                cacheDir = appCtx.cacheDir,
                maxCapBytes = 40L * 1024L * 1024L,
                minFreeBytes = 200L * 1024L * 1024L,
            )
            created = ImageLoader.Builder(appCtx)
                .components {
                    add(dialbirdOkHttpFetcherFactory { IptvHttpClient.createJellyfinArtworkHttpClient(allowedOrigin) })
                }
                .allowHardware(false)
                .allowRgb565(false)
                .fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(3))
                .decoderCoroutineContext(Dispatchers.Default.limitedParallelism(2))
                .memoryCache {
                    MemoryCache.Builder()
                        .maxSizeBytes((DeviceProfile.coilMemoryCacheBytes(appCtx) / 2).coerceAtLeast(4 * 1024 * 1024).toLong())
                        .build()
                }
                .apply {
                    if (diskCapBytes > 0L) {
                        diskCache {
                            DiskCache.Builder()
                                .directory(File(appCtx.cacheDir, JELLYFIN_DISK_CACHE_DIR).toOkioPath())
                                .maxSizeBytes(diskCapBytes)
                                .build()
                        }
                    } else {
                        diskCache { null }
                        diskCachePolicy(CachePolicy.DISABLED)
                    }
                }
                .crossfade(false)
                .build()
            jellyfinImageLoaderRef = created
            jellyfinPinnedOriginRef = allowedOrigin
        }
        deleteJellyfinTrashAsync(appCtx, trashDir)
        return created
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun createCoilImageLoader(context: Context): ImageLoader {
        isCoilImageLoaderInitialized = true
        val appCtx = context.applicationContext
        val diskCapBytes = DeviceProfile.budgetedDiskCacheBytes(
            cacheDir = appCtx.cacheDir,
            maxCapBytes = 100L * 1024L * 1024L,
            minFreeBytes = 200L * 1024L * 1024L,
        )
        return ImageLoader.Builder(appCtx)
            .components {
                add(dialbirdOkHttpFetcherFactory { IptvHttpClient.createArtworkHttpClient() })
            }
            .fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(4))
            .decoderCoroutineContext(Dispatchers.Default.limitedParallelism(2))
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(DeviceProfile.coilMemoryCacheBytes(appCtx).toLong())
                    .build()
            }
            .apply {
                if (diskCapBytes > 0L) {
                    diskCache {
                        DiskCache.Builder()
                            .directory(File(appCtx.cacheDir, "image_cache").toOkioPath())
                            .maxSizeBytes(diskCapBytes)
                            .build()
                    }
                } else {
                    diskCache { null }
                    diskCachePolicy(CachePolicy.DISABLED)
                }
            }
            .allowRgb565(true)
            .allowHardware(true)
            .crossfade(false)
            .build()
    }
}
