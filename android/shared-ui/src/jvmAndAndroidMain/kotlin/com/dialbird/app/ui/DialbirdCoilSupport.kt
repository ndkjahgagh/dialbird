package com.dialbird.app.ui

import coil3.annotation.ExperimentalCoilApi
import coil3.memory.MemoryCache
import coil3.network.CacheStrategy
import coil3.network.ConnectivityChecker
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.Options
import okhttp3.Call

/**
 * Shared Coil 3 [CacheStrategy] ignoring origin HTTP cache headers (equivalent to Coil 2
 * `.respectCacheHeaders(false)`) so IPTV logos and Jellyfin artwork stay cached reliably offline.
 */
@OptIn(ExperimentalCoilApi::class)
object IgnoreCacheHeadersStrategy : CacheStrategy {
    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options,
    ): CacheStrategy.ReadResult = if (cacheResponse.code == 200) {
        CacheStrategy.ReadResult(cacheResponse)
    } else {
        CacheStrategy.ReadResult(networkRequest)
    }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult = if (networkResponse.code == 200) {
        CacheStrategy.WriteResult(networkResponse)
    } else {
        CacheStrategy.WriteResult.DISABLED
    }
}

/** Remove every decoded rendition, including Coil keys with size or transformation extras. */
fun MemoryCache.removeArtworkKeys(keysToRemove: Set<String>) {
    if (keysToRemove.isEmpty()) return
    for (key in keys) {
        if (key.key in keysToRemove) remove(key)
    }
}

@OptIn(ExperimentalCoilApi::class)
fun dialbirdOkHttpFetcherFactory(
    callFactory: () -> Call.Factory,
): NetworkFetcher.Factory = OkHttpNetworkFetcherFactory(
    callFactory = callFactory,
    cacheStrategy = { IgnoreCacheHeadersStrategy },
    connectivityChecker = { ConnectivityChecker.ONLINE },
)
