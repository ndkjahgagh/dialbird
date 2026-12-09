package com.dialbird.app.vm.core

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
    override fun isOnLocalLanNetwork(): Boolean? = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
        val network = cm.activeNetwork ?: return@runCatching null
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching null
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> true
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> false
            else -> null
        }
    }.getOrNull()
}

class CredentialJellyfinSecretStore(private val store: CredentialStore) : JellyfinSecretStore {
    override fun getJellyfinConfig(): JellyfinConfig = store.getJellyfinConfig()
    override fun setJellyfinConfig(config: JellyfinConfig) = store.setJellyfinConfig(config)
    override fun clearJellyfinConfig() = store.clearJellyfinConfig()
}
