package com.dialbird.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.ui.settings.FeedbackEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class DialbirdApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    // Workers and memory callbacks can request artwork before the first activity exists.
    override fun newImageLoader(context: Context): ImageLoader =
        AndroidArtworkLoaders.createCoilImageLoader(context.applicationContext)

    private val networkCallbackRegistered = AtomicBoolean(false)
    private val appInitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        // Let Android load the preferences XML while the startup hooks initialize.
        val prefs = getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        FeedbackEvents.appVersionName = BuildConfig.VERSION_NAME
        SyncRepository.hasRunningRecordingsHook = RecordingService::hasRunningRecordings
        SmbSharedDvrIndex.isDeletingHook = RecordingScheduler::isDeleting
        SmbSharedDvrIndex.isActivelyRecordingHook = RecordingService::isRunning
        // Apply the credential policy synchronously before workers or activities can make requests.
        StreamUrlResolver.hydrateStrictHttpsPref(AndroidSharedPreferencesStore(prefs))
        appInitScope.launch {
            runCatching {
                val store = CredentialStore.getInstance(this@DialbirdApplication)
                store.allSecrets()
                store.getSmbDvrConfig()
                store.getJellyfinConfig()
            }
            // Keep cache maintenance behind first-tune warmup and isolate failures in either task.
            runCatching { com.dialbird.app.ui.sweepStaleBackupExports(cacheDir) }
        }
        // Registration involves Binder calls and need not wait for the Keystore.
        appInitScope.launch { registerDnsInvalidationCallback() }
        DeviceMediaCapabilities.prewarm(this)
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Soft pre-eviction on moderate pressure before RUNNING_LOW forces a full bitmap purge.
        if (shouldTrimHalfImageCache(level)) {
            if (AndroidArtworkLoaders.isCoilImageLoaderInitialized) {
                SingletonImageLoader.get(this).memoryCache?.let { cache ->
                    runCatching { cache.trimToSize((cache.maxSize / 2L).coerceAtLeast(0L)) }
                }
            }
            AndroidArtworkLoaders.trimJellyfinImageMemoryCache(level)
            return
        }
        // Strictly release RAM caches ONLY on memory pressure; never delete disk caches here.
        if (shouldClearImageCaches(level)) {
            if (AndroidArtworkLoaders.isCoilImageLoaderInitialized) {
                runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }
            }
            AndroidArtworkLoaders.clearJellyfinImageMemoryCache()
        }
        if (shouldNotifyMediaBufferTrim(level)) {
            runCatching { IptvPlayerPool.notifyTrimMemory(level) }
            runCatching { AndroidMpvPlaybackEngine.notifyTrimMemory(level) }
        }
    }

    companion object {
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_RUNNING_MODERATE = ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_RUNNING_LOW = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_RUNNING_CRITICAL = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        internal const val TRIM_LEVEL_UI_HIDDEN = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_BACKGROUND = ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_MODERATE = ComponentCallbacks2.TRIM_MEMORY_MODERATE
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_COMPLETE = ComponentCallbacks2.TRIM_MEMORY_COMPLETE

        internal fun shouldTrimHalfImageCache(level: Int): Boolean =
            level == TRIM_LEVEL_RUNNING_MODERATE || level == TRIM_LEVEL_UI_HIDDEN

        internal fun shouldClearImageCaches(level: Int): Boolean = when (level) {
            TRIM_LEVEL_RUNNING_LOW,
            TRIM_LEVEL_RUNNING_CRITICAL,
            TRIM_LEVEL_BACKGROUND,
            TRIM_LEVEL_MODERATE,
            TRIM_LEVEL_COMPLETE,
            -> true
            else -> level > TRIM_LEVEL_COMPLETE
        }

        internal fun shouldNotifyMediaBufferTrim(level: Int): Boolean = when (level) {
            TRIM_LEVEL_RUNNING_LOW,
            TRIM_LEVEL_RUNNING_CRITICAL,
            TRIM_LEVEL_BACKGROUND,
            TRIM_LEVEL_MODERATE,
            TRIM_LEVEL_COMPLETE,
            -> true
            else -> level > TRIM_LEVEL_COMPLETE
        }
    }
}
