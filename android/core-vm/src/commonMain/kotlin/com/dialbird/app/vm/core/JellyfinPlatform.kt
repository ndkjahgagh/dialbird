package com.dialbird.app.vm.core

import com.dialbird.app.data.net.ParsedHttpUrl

/** Platform statics used by the Jellyfin controller, behind a port so it can run across KMP targets. */
interface JellyfinPlatform {
    fun shutdownJellyfinImageLoader()
    fun clearJellyfinArtworkAuth()
    fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String)
    fun deviceModel(): String?
    fun elapsedRealtime(): Long
}

/** The Jellyfin slice of the credential store. */
typealias JellyfinSecretStore = com.dialbird.app.data.config.JellyfinSecretStore
