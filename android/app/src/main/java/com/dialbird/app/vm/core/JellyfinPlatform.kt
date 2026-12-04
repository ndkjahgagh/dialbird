package com.dialbird.app.vm.core

import android.app.Application
import android.os.Build
import android.os.SystemClock
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import okhttp3.HttpUrl

/** Android statics used by the Jellyfin controller, behind a port so it can be tested on the JVM. */
interface JellyfinPlatform {
    /** IptvHttpClient.shutdownJellyfinImageLoader(app) */
    fun shutdownJellyfinImageLoader()
    /** IptvHttpClient.clearJellyfinArtworkAuth() */
    fun clearJellyfinArtworkAuth()
    /** IptvHttpClient.setJellyfinArtworkAuth(origin, authHeader) */
    fun setJellyfinArtworkAuth(origin: HttpUrl, authHeader: String)
    /** Build.MODEL */
    fun deviceModel(): String?
    /** SystemClock.elapsedRealtime() */
    fun elapsedRealtime(): Long
}

/** Production [JellyfinPlatform]: makes exactly the static calls MainViewModel made. */
class AndroidJellyfinPlatform(private val app: Application) : JellyfinPlatform {
    override fun shutdownJellyfinImageLoader() = AndroidArtworkLoaders.shutdownJellyfinImageLoader(app)
    override fun clearJellyfinArtworkAuth() = IptvHttpClient.clearJellyfinArtworkAuth()
    override fun setJellyfinArtworkAuth(origin: HttpUrl, authHeader: String) =
        IptvHttpClient.setJellyfinArtworkAuth(origin, authHeader)
    override fun deviceModel(): String? = Build.MODEL
    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()
}

/** The Jellyfin slice of the credential store. */
interface JellyfinSecretStore {
    fun getJellyfinConfig(): JellyfinConfig
    fun setJellyfinConfig(config: JellyfinConfig)
    fun clearJellyfinConfig()
}

class CredentialJellyfinSecretStore(private val store: CredentialStore) : JellyfinSecretStore {
    override fun getJellyfinConfig(): JellyfinConfig = store.getJellyfinConfig()
    override fun setJellyfinConfig(config: JellyfinConfig) = store.setJellyfinConfig(config)
    override fun clearJellyfinConfig() = store.clearJellyfinConfig()
}
