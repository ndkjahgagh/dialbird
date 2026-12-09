package com.dialbird.app.vm.core

import com.dialbird.app.data.net.ParsedHttpUrl

/** Platform statics used by the Jellyfin controller, behind a port so it can run across KMP targets. */
interface JellyfinPlatform {
    fun shutdownJellyfinImageLoader()
    fun clearJellyfinArtworkAuth()
    fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String)
    fun deviceModel(): String?
    fun elapsedRealtime(): Long
    /**
     * Returns true when the device is on a local LAN-capable transport (Wi-Fi/Ethernet),
     * false when on a metered/WAN-only transport (Cellular), or null when unknown.
     */
    fun isOnLocalLanNetwork(): Boolean? = null
}

/** The Jellyfin slice of the credential store. */
typealias JellyfinSecretStore = com.dialbird.app.data.config.JellyfinSecretStore
