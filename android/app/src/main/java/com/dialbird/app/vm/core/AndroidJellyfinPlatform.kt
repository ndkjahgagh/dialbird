package com.dialbird.app.vm.core

import android.app.Application
import android.os.Build
import android.os.SystemClock
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl

/** Production [JellyfinPlatform]: Android artwork loader shutdown, Build.MODEL, elapsedRealtime. */
class AndroidJellyfinPlatform(private val app: Application) : JellyfinPlatform {
    override fun shutdownJellyfinImageLoader() = AndroidArtworkLoaders.shutdownJellyfinImageLoader(app)
    override fun clearJellyfinArtworkAuth() = IptvHttpClient.clearJellyfinArtworkAuth()
    override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) =
        IptvHttpClient.setJellyfinArtworkAuth(origin.toString(), authHeader)
    override fun deviceModel(): String? = Build.MODEL
    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()
}

class CredentialJellyfinSecretStore(private val store: CredentialStore) : JellyfinSecretStore {
    override fun getJellyfinConfig(): JellyfinConfig = store.getJellyfinConfig()
    override fun setJellyfinConfig(config: JellyfinConfig) = store.setJellyfinConfig(config)
    override fun clearJellyfinConfig() = store.clearJellyfinConfig()
}
