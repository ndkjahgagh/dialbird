package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.NetworkResponse
import coil3.request.CachePolicy
import coil3.request.crossfade
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okio.Path.Companion.toOkioPath
import java.io.File

object JvmArtworkLoaders : PlatformArtworkHost {
    private val cacheLock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var defaultLoaderRef: ImageLoader? = null

    @Volatile
    private var jellyfinLoaderRef: ImageLoader? = null

    @Volatile
    private var jellyfinOriginRef: HttpUrl? = null

    private fun baseCacheRoot(): File =
        File(System.getProperty("java.io.tmpdir", "."), "dialbird_jvm_cache")

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun defaultImageLoader(): ImageLoader {
        defaultLoaderRef?.let { return it }
        synchronized(cacheLock) {
            defaultLoaderRef?.let { return it }
            val cacheDir = File(baseCacheRoot(), "image_cache").apply { mkdirs() }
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
                    DiskCache.Builder()
                        .directory(cacheDir.toOkioPath())
                        .maxSizeBytes(64L * 1024L * 1024L)
                        .build()
                }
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
        val cur = jellyfinLoaderRef
        val curOrigin = jellyfinOriginRef
        if (cur != null && curOrigin != null && IptvHttpClient.sameOrigin(curOrigin, allowedOrigin)) {
            return cur
        }
        synchronized(cacheLock) {
            val lockedCur = jellyfinLoaderRef
            val lockedOrigin = jellyfinOriginRef
            if (lockedCur != null && lockedOrigin != null && IptvHttpClient.sameOrigin(lockedOrigin, allowedOrigin)) {
                return lockedCur
            }
            if (lockedCur != null) {
                runCatching { lockedCur.memoryCache?.clear() }
                runCatching { lockedCur.shutdown() }
            }
            val cacheDir = File(baseCacheRoot(), "jellyfin_image_cache_v2").apply { mkdirs() }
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
                    DiskCache.Builder()
                        .directory(cacheDir.toOkioPath())
                        .maxSizeBytes(32L * 1024L * 1024L)
                        .build()
                }
                .crossfade(false)
                .build()
            jellyfinLoaderRef = created
            jellyfinOriginRef = allowedOrigin
            return created
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    override fun evictJellyfinDiskCacheKeysAsync(keys: Collection<String>) {
        val cleanKeys = keys.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (cleanKeys.isEmpty()) return
        val loader = jellyfinLoaderRef ?: return
        for (key in cleanKeys) {
            runCatching { loader.memoryCache?.remove(MemoryCache.Key(key)) }
        }
        cleanupScope.launch {
            val disk = loader.diskCache ?: return@launch
            for (key in cleanKeys) {
                runCatching { disk.remove(key) }
            }
        }
    }
}

@Composable
actual fun rememberPlatformArtworkHost(): PlatformArtworkHost {
    val provided = LocalPlatformArtworkHost.current
    if (provided != null) return provided
    return remember { JvmArtworkLoaders }
}
