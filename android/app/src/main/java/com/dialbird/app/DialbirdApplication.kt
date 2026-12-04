package com.dialbird.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.Configuration
import coil3.SingletonImageLoader
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.DeviceProfile
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.ui.settings.FeedbackEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class DialbirdApplication : Application(), Configuration.Provider {
    private val networkCallbackRegistered = AtomicBoolean(false)
    private val appInitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        FeedbackEvents.appVersionName = BuildConfig.VERSION_NAME
        SyncRepository.hasRunningRecordingsHook = RecordingService::hasRunningRecordings
        SmbSharedDvrIndex.isDeletingHook = RecordingScheduler::isDeleting
        SmbSharedDvrIndex.isActivelyRecordingHook = RecordingService::isRunning
        StreamUrlResolver.hydrateStrictHttpsPref(this)
        // Warm DeviceMemoryTier & hardware media capability snapshot off Main thread once on startup.
        DeviceMediaCapabilities.prewarm(this)
        // P2-CFG-02: Prewarm Keystore / EncryptedSharedPreferences off Main thread so first tune never blocks.
        appInitScope.launch {
            runCatching {
                val store = CredentialStore.getInstance(this@DialbirdApplication)
                store.allSecrets()
                store.getSmbDvrConfig()
                store.getJellyfinConfig()
            }
        }
        registerDnsInvalidationCallback()
    }

    private fun registerDnsInvalidationCallback() {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    IptvHttpClient.clearNegativeDnsCache()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        IptvHttpClient.clearNegativeDnsCache()
                    }
                }
            })
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Soft pre-eviction on moderate pressure before RUNNING_LOW forces a full bitmap purge.
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            if (AndroidArtworkLoaders.isCoilImageLoaderInitialized) {
                SingletonImageLoader.get(this).memoryCache?.let { cache ->
                    runCatching { cache.trimToSize((cache.maxSize / 2L).coerceAtLeast(0L)) }
                }
            }
            AndroidArtworkLoaders.trimJellyfinImageMemoryCache(level)
            return
        }
        // Strictly release RAM caches ONLY on memory pressure; never delete disk caches here.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            if (AndroidArtworkLoaders.isCoilImageLoaderInitialized) {
                runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
            }
            AndroidArtworkLoaders.clearJellyfinImageMemoryCache()
        }
    }
}
