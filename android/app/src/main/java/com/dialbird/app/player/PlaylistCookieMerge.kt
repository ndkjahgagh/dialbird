package com.dialbird.app.player

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Per-entry playlist `Cookie` (M3U `|Cookie=`, `cookies=`, `#EXTVLCOPT:http-cookie`) for the exact playback
 * [origin], carried as a request tag by [IptvPlayerPool.withOriginHeaders]. Never logged.
 */
internal class PlaylistCookieSeed(val origin: HttpUrl, val cookieHeader: String) {
    override fun toString(): String = "PlaylistCookieSeed(${origin.scheme}://${origin.host}:${origin.port}, [redacted])"
}

/**
 * Network interceptor (runs after OkHttp's BridgeInterceptor applied the playback cookie jar) that adds the
 * [PlaylistCookieSeed] cookies to the `Cookie` header, only on the seed's own scheme+host+port. Tags survive
 * redirects, so the origin check also keeps the playlist cookie off cross-origin redirect targets.
 */
internal object PlaylistCookieMergeInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val seed = request.tag(PlaylistCookieSeed::class.java)
        val url = request.url
        if (seed == null ||
            !seed.origin.scheme.equals(url.scheme, ignoreCase = true) ||
            !seed.origin.host.equals(url.host, ignoreCase = true) ||
            seed.origin.port != url.port
        ) {
            return chain.proceed(request)
        }
        val merged = IptvPlayerPool.mergePlaylistCookieHeader(request.header("Cookie"), seed.cookieHeader)
        if (merged.isEmpty()) return chain.proceed(request)
        return chain.proceed(request.newBuilder().header("Cookie", merged).build())
    }
}
