package com.dialbird.app.ui

import kotlinx.coroutines.cancelChildren
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.crossfade
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Size
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okio.Path.Companion.toOkioPath
import java.io.File

open class JvmPlatformArtworkHost internal constructor(
    private val cacheRootDir: File?,
    cleanupDispatcher: CoroutineDispatcher,
    private val retireDirectory: (File, File) -> Boolean,
) : PlatformArtworkHost {
    constructor(cacheRootDir: File? = null) : this(cacheRootDir, Dispatchers.IO, File::renameTo)

    private val cacheLock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + cleanupDispatcher)

    @Volatile
    private var defaultLoaderRef: ImageLoader? = null

    @Volatile
    private var jellyfinLoaderRef: ImageLoader? = null

    @Volatile
    private var jellyfinOriginRef: HttpUrl? = null

    @Volatile
    private var jellyfinCacheDirRef: File? = null

    private var jellyfinCacheGeneration: Long = 0L
    private val retiring = mutableSetOf<File>()

    companion object {
        private const val JELLYFIN_CACHE_DIR_NAME = "jellyfin_image_cache_v2"
        private const val DEFAULT_CACHE_DIR_NAME = "image_cache"

        fun isArtworkCacheDirName(name: String): Boolean =
            name == DEFAULT_CACHE_DIR_NAME || name.startsWith(JELLYFIN_CACHE_DIR_NAME)
    }

    private fun baseCacheRoot(): File {
        cacheRootDir?.let { return it }
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val userHome = System.getProperty("user.home").orEmpty()
        if (osName.contains("win")) {
            val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            if (localAppData != null) {
                return File(localAppData, "Dialbird/cache/artwork")
            }
        }
        if (userHome.isNotBlank()) {
            return when {
                osName.contains("mac") -> File(userHome, "Library/Caches/Dialbird/artwork")
                else -> {
                    val xdg = System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
                    val base = if (xdg != null) File(xdg) else File(userHome, ".cache")
                    File(base, "dialbird/artwork")
                }
            }
        }
        val userTag = System.getProperty("user.name").orEmpty().replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "user" }
        return File(System.getProperty("java.io.tmpdir", "."), "dialbird_jvm_cache_$userTag")
    }

    private fun purgeDirectoryAsync(dir: File): Boolean {
        if (dir in retiring) return false
        if (!dir.exists()) return true
        val parent = dir.parentFile ?: return false
        val staged = File(parent, "${dir.name}_purge_${System.nanoTime()}")
        val renamed = retireDirectory(dir, staged)
        val targetToDelete = if (renamed) staged else dir
        // A failed rename leaves a deletion targeting the live path. Reserve it
        // across shutdown/reconnect, even while the last file is being removed.
        if (!renamed) retiring.add(dir)
        cleanupScope.launch {
            runCatching { targetToDelete.deleteRecursively() }
        }.invokeOnCompletion {
            if (!renamed) synchronized(cacheLock) {
                if (!dir.exists()) retiring.remove(dir)
            }
        }
        return renamed
    }

    private fun deleteDirectorySyncBestEffort(dir: File) {
        if (!dir.exists()) return
        val parent = dir.parentFile
        val targetToDelete = if (parent != null) {
            val staged = File(parent, "${dir.name}_purge_${System.nanoTime()}")
            if (dir.renameTo(staged)) staged else dir
        } else {
            dir
        }
        runCatching { targetToDelete.deleteRecursively() }
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun closeOwnedLoader(loader: ImageLoader) {
        runCatching { loader.memoryCache?.clear() }
        runCatching { loader.shutdown() }
        // Coil allows shared disk caches and leaves them open. This host creates
        // a private cache per loader. Close its journal before a Windows rename.
        runCatching { loader.diskCache?.shutdown() }
    }

    private fun sweepStalePurgeDirsAsync(base: File, keepDirName: String? = null) {
        cleanupScope.launch {
            runCatching {
                // A new generation is published under this same lock. Observe
                // its owner together with the directory listing before deleting.
                val candidates = synchronized(cacheLock) {
                    base.listFiles()?.filterNot { it == jellyfinCacheDirRef }.orEmpty()
                }
                candidates.forEach { child ->
                    if (child.name == keepDirName || child == jellyfinCacheDirRef) return@forEach
                    if (child.name.startsWith("${JELLYFIN_CACHE_DIR_NAME}_purge_") ||
                        child.name.startsWith("${JELLYFIN_CACHE_DIR_NAME}_g")
                    ) {
                        runCatching { child.deleteRecursively() }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun defaultImageLoader(): ImageLoader {
        defaultLoaderRef?.let { return it }
        synchronized(cacheLock) {
            defaultLoaderRef?.let { return it }
            val cacheDir = File(baseCacheRoot(), DEFAULT_CACHE_DIR_NAME)
            val loader = ImageLoader.Builder(PlatformContext.INSTANCE)
                .components {
                    add(dialbirdOkHttpFetcherFactory { IptvHttpClient.createArtworkHttpClient() })
                }
                .fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(4))
                .decoderCoroutineContext(Dispatchers.Default.limitedParallelism(2))
                .memoryCache {
                    MemoryCache.Builder()
                        .maxSizeBytes(32L * 1024L * 1024L)
                        .build()
                }
                .diskCache {
                    cacheDir.mkdirs()
                    DiskCache.Builder()
                        .directory(cacheDir.toOkioPath())
                        .maxSizeBytes(64L * 1024L * 1024L)
                        .build()
                }
                .maxBitmapSize(Size(1920, 1080))
                .precision(Precision.INEXACT)
                .crossfade(false)
                .build()
            defaultLoaderRef = loader
            return loader
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getOrCreateJellyfinImageLoader(allowedOrigin: HttpUrl?): ImageLoader? {
        if (allowedOrigin == null) return null
        if (!StreamUrlResolver.isSafeHttpUrl(allowedOrigin.toString())) return null
        synchronized(cacheLock) {
            val lockedCur = jellyfinLoaderRef
            val lockedOrigin = jellyfinOriginRef
            if (lockedCur != null && lockedOrigin != null && IptvHttpClient.sameOrigin(lockedOrigin, allowedOrigin)) {
                return lockedCur
            }
            val baseRoot = baseCacheRoot()
            val defaultCacheDir = File(baseRoot, JELLYFIN_CACHE_DIR_NAME)
            val previousCacheDir = jellyfinCacheDirRef ?: defaultCacheDir
            val cacheDir = if (lockedCur != null) {
                closeOwnedLoader(lockedCur)
                val previousMovedAway = purgeDirectoryAsync(previousCacheDir)
                val defaultMovedAway = if (previousCacheDir != defaultCacheDir) {
                    purgeDirectoryAsync(defaultCacheDir)
                } else {
                    previousMovedAway
                }
                // Only reuse defaultCacheDir if it was cleanly renamed away so async deletion
                // never races with the new DiskCache; otherwise allocate a unique generation dir.
                if (defaultMovedAway && !defaultCacheDir.exists()) {
                    defaultCacheDir
                } else {
                    File(baseRoot, "${JELLYFIN_CACHE_DIR_NAME}_g${++jellyfinCacheGeneration}_${System.nanoTime()}")
                }
            } else {
                sweepStalePurgeDirsAsync(baseRoot, keepDirName = defaultCacheDir.name)
                if (defaultCacheDir in retiring) {
                    File(baseRoot, "${JELLYFIN_CACHE_DIR_NAME}_g${++jellyfinCacheGeneration}_${System.nanoTime()}")
                } else defaultCacheDir
            }
            val created = ImageLoader.Builder(PlatformContext.INSTANCE)
                .components {
                    add(dialbirdOkHttpFetcherFactory { IptvHttpClient.createJellyfinArtworkHttpClient(allowedOrigin) })
                }
                .fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(3))
                .decoderCoroutineContext(Dispatchers.Default.limitedParallelism(2))
                .memoryCache {
                    MemoryCache.Builder()
                        .maxSizeBytes(16L * 1024L * 1024L)
                        .build()
                }
                .diskCache {
                    cacheDir.mkdirs()
                    DiskCache.Builder()
                        .directory(cacheDir.toOkioPath())
                        .maxSizeBytes(32L * 1024L * 1024L)
                        .build()
                }
                .maxBitmapSize(Size(1920, 1080))
                .precision(Precision.INEXACT)
                .crossfade(false)
                .build()
            jellyfinLoaderRef = created
            jellyfinOriginRef = allowedOrigin
            jellyfinCacheDirRef = cacheDir
            return created
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    override fun evictJellyfinDiskCacheKeysAsync(keys: Collection<String>) {
        val cleanKeys = keys.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toSet()
        if (cleanKeys.isEmpty()) return
        val loader = jellyfinLoaderRef ?: return
        loader.memoryCache?.removeArtworkKeys(cleanKeys)
        cleanupScope.launch {
            synchronized(cacheLock) {
                if (loader !== jellyfinLoaderRef) return@launch
                val disk = loader.diskCache ?: return@launch
                for (key in cleanKeys) runCatching { disk.remove(key) }
            }
        }
    }

    /**
     * Empties artwork caches. A disk cache that a loader has open is cleared through that loader, because deleting its
     * directory would break the cache journal until restart. Blocking; call off the UI thread.
     */
    @OptIn(ExperimentalCoilApi::class)
    fun clearArtworkCaches() {
        synchronized(cacheLock) {
            val openDirs = mutableSetOf<String>()
            defaultLoaderRef?.let { loader ->
                runCatching { loader.memoryCache?.clear() }
                runCatching { loader.diskCache?.clear() }
                openDirs += DEFAULT_CACHE_DIR_NAME
            }
            jellyfinLoaderRef?.let { loader ->
                runCatching { loader.memoryCache?.clear() }
                runCatching { loader.diskCache?.clear() }
                jellyfinCacheDirRef?.let { openDirs += it.name }
            }
            baseCacheRoot().listFiles()?.forEach { child ->
                if (isArtworkCacheDirName(child.name) && child.name !in openDirs) {
                    runCatching { child.deleteRecursively() }
                }
            }
        }
    }

    fun shutdownJellyfinImageLoader() {
        shutdownJellyfinImageLoader(syncCleanup = false)
    }

    private fun shutdownJellyfinImageLoader(syncCleanup: Boolean) {
        synchronized(cacheLock) {
            val cur = jellyfinLoaderRef
            val activeDir = jellyfinCacheDirRef
            jellyfinLoaderRef = null
            jellyfinOriginRef = null
            jellyfinCacheDirRef = null
            if (cur != null) closeOwnedLoader(cur)
            val baseRoot = baseCacheRoot()
            val defaultDir = File(baseRoot, JELLYFIN_CACHE_DIR_NAME)
            if (syncCleanup) {
                if (activeDir != null) deleteDirectorySyncBestEffort(activeDir)
                if (activeDir == null || activeDir != defaultDir) deleteDirectorySyncBestEffort(defaultDir)
                runCatching {
                    baseRoot.listFiles()?.forEach { child ->
                        if (child.name.startsWith("${JELLYFIN_CACHE_DIR_NAME}_purge_") ||
                            child.name.startsWith("${JELLYFIN_CACHE_DIR_NAME}_g")
                        ) {
                            runCatching { child.deleteRecursively() }
                        }
                    }
                }
            } else {
                if (activeDir != null) purgeDirectoryAsync(activeDir)
                if (activeDir == null || activeDir != defaultDir) purgeDirectoryAsync(defaultDir)
            }
        }
    }

    fun shutdown() {
        synchronized(cacheLock) {
            // JvmArtworkLoaders is also reused across root recreation. Cancel the work
            // from this session without permanently disabling the next loader's eviction.
            cleanupScope.coroutineContext.cancelChildren()
            shutdownJellyfinImageLoader(syncCleanup = true)
            val cur = defaultLoaderRef
            defaultLoaderRef = null
            if (cur != null) closeOwnedLoader(cur)
        }
    }
}

object JvmArtworkLoaders : JvmPlatformArtworkHost(cacheRootDir = null)

@Composable
actual fun rememberPlatformArtworkHost(): PlatformArtworkHost {
    val provided = LocalPlatformArtworkHost.current
    if (provided != null) return provided
    return remember { JvmArtworkLoaders }
}
