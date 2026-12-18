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
    override fun clearJellyfinArtworkAuth() {
        IptvHttpClient.clearJellyfinArtworkAuth()
        AndroidArtworkLoaders.setJellyfinUserScope(null)
    }
    override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) {
        IptvHttpClient.setJellyfinArtworkAuth(origin.toString(), authHeader)
        AndroidArtworkLoaders.setJellyfinUserScope(authHeader)
    }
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

class CredentialJellyfinSecretStore(private val storeProvider: () -> CredentialStore) : JellyfinSecretStore {
    constructor(store: CredentialStore) : this({ store })

    override fun getJellyfinConfig(): JellyfinConfig = storeProvider().getJellyfinConfig()
    override fun setJellyfinConfig(config: JellyfinConfig) = storeProvider().setJellyfinConfig(config)
    override fun clearJellyfinConfig() = storeProvider().clearJellyfinConfig()
}
