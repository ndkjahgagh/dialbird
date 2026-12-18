package com.dialbird.app.vm.core

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.plex.PlexMediaItem

/** Platform statics used by [com.dialbird.app.vm.PlexController], behind a port so it runs across KMP targets. */
interface PlexPlatform {
    fun clearPlexArtworkAuth() {}
    fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) {}
    fun deviceModel(): String? = null
    fun platformName(): String = "Android"
    fun platformVersion(): String = ""
    fun elapsedRealtime(): Long = vmElapsedRealtimeMs()
    suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
    ): Boolean = false

    suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
        isConnectivityProbe: Boolean,
    ): Boolean = probeSmbShare(
        config = config,
        host = host,
        shareName = shareName,
        relativePath = if (isConnectivityProbe && relativePath.isBlank()) "probe" else relativePath,
    )
    fun publishWatchNext(items: List<PlexMediaItem>, plexConfig: PlexConfig, activeBaseUrl: String = "") {}

    companion object {
        val NoOp: PlexPlatform = NoOpPlexPlatform
    }
}

private object NoOpPlexPlatform : PlexPlatform

/** The Plex slice of the credential store. */
typealias PlexSecretStore = com.dialbird.app.data.config.PlexSecretStore
