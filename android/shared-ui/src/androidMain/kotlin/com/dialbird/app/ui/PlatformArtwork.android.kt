package com.dialbird.app.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.ImageLoader
import coil3.SingletonImageLoader
import okhttp3.HttpUrl

private class FallbackAndroidArtworkHost(
    private val appContext: Context,
) : PlatformArtworkHost {
    override fun defaultImageLoader(): ImageLoader = SingletonImageLoader.get(appContext)
    override fun getOrCreateJellyfinImageLoader(allowedOrigin: HttpUrl?): ImageLoader? {
        if (allowedOrigin != null) {
            PlatformLogging.warn(
                "FallbackAndroidArtwork",
                "LocalPlatformArtworkHost not provided; Jellyfin origin-pinned ImageLoader unavailable.",
            )
        }
        return null
    }
}

@Composable
actual fun rememberPlatformArtworkHost(): PlatformArtworkHost {
    val provided = LocalPlatformArtworkHost.current
    if (provided != null) return provided
    val appContext = LocalContext.current.applicationContext
    return remember(appContext) { FallbackAndroidArtworkHost(appContext) }
}
