package com.dialbird.app.vm.core

import com.dialbird.app.data.config.JellyfinConfig
import okhttp3.HttpUrl

/** Platform statics used by the Jellyfin controller, behind a port so it can be tested on the JVM. */
interface JellyfinPlatform {
    fun shutdownJellyfinImageLoader()
    fun clearJellyfinArtworkAuth()
    fun setJellyfinArtworkAuth(origin: HttpUrl, authHeader: String)
    fun deviceModel(): String?
    fun elapsedRealtime(): Long
}

/** The Jellyfin slice of the credential store. */
interface JellyfinSecretStore {
    fun getJellyfinConfig(): JellyfinConfig
    fun setJellyfinConfig(config: JellyfinConfig)
    fun clearJellyfinConfig()
}
