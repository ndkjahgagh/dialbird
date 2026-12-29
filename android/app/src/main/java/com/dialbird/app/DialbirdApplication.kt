package com.dialbird.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration as AndroidConfiguration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.tvhome.TvPosterCache
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.VodReplayCache
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.ui.settings.FeedbackEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class DialbirdApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    // Workers and memory callbacks can request artwork before the first activity exists.
    override fun newImageLoader(context: Context): ImageLoader =
        AndroidArtworkLoaders.createCoilImageLoader(context.applicationContext)

    private val networkCallbackRegistered = AtomicBoolean(false)
    private val lastDnsNetworkFingerprint = AtomicReference<NetworkStateFingerprint?>(null)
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
        // Apply credential & DoH policies synchronously before workers, alarms, or activities can make requests (H05).
        val prefStore = AndroidSharedPreferencesStore(prefs)
        StreamUrlResolver.hydrateStrictHttpsPref(prefStore)
        PublicDohResolver.hydrateFromPrefs(prefStore)
        appInitScope.launch {
            runCatching {
                val store = CredentialStore.getInstance(this@DialbirdApplication)
                store.allSecrets()
                store.getSmbDvrConfig()
                store.getJellyfinConfig()
            }
        }
        // Defer stale backup export & VOD replay orphan sweeps off the cold-start critical path.
        appInitScope.launch {
            delay(BACKUP_EXPORT_SWEEP_DELAY_MS)
            runCatching { com.dialbird.app.ui.sweepStaleBackupExports(cacheDir) }
            sweepVodReplayOrphans()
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
                    val handle = network.networkHandle
                    val prev = lastDnsNetworkFingerprint.get()
                    val next = NetworkStateFingerprint(
                        networkHandle = handle,
                        transportMask = if (prev != null && prev.networkHandle == handle) prev.transportMask else TRANSPORT_MASK_UNKNOWN,
                        hasInternet = true,
                        validated = false,
                    )
                    lastDnsNetworkFingerprint.set(next)
                    invalidateDnsCaches(prev, next)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val next = NetworkStateFingerprint(
                        networkHandle = network.networkHandle,
                        transportMask = extractTransportMask(networkCapabilities),
                        hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    )
                    val prev = lastDnsNetworkFingerprint.getAndSet(next)
                    invalidateDnsCaches(prev, next)
                }

                override fun onLost(network: Network) {
                    val handle = network.networkHandle
                    lastDnsNetworkFingerprint.updateAndGet { cur ->
                        if (cur != null && cur.networkHandle == handle) {
                            cur.copy(hasInternet = false, validated = false)
                        } else {
                            cur
                        }
                    }
                }
            })
        }
    }

    @OptIn(UnstableApi::class)
    private fun sweepVodReplayOrphans() {
        runCatching { VodReplayCache.sweepOrphanCacheFilesAsync(cacheDir) }
    }

    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {
        super.onConfigurationChanged(newConfig)
        AppLocaleContext.invalidateCache()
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

    internal data class NetworkStateFingerprint(
        val networkHandle: Long,
        val transportMask: Int,
        val hasInternet: Boolean,
        val validated: Boolean,
    )

    companion object {
        internal const val BACKUP_EXPORT_SWEEP_DELAY_MS = 10_000L
        internal const val TRANSPORT_MASK_UNKNOWN = -1

        internal fun extractTransportMask(caps: NetworkCapabilities): Int {
            var mask = 0
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or (1 shl 0)
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or (1 shl 1)
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or (1 shl 2)
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask = mask or (1 shl 3)
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) mask = mask or (1 shl 4)
            return mask
        }

        /**
         * Avoids flushing negative DNS cache on cold-start registration callbacks or frequent
         * Wi-Fi RSSI/bandwidth `onCapabilitiesChanged` ticks where network handle, transport,
         * internet reachability, and validation state are unchanged.
         */
        internal fun shouldFlushNegativeDnsCache(
            previous: NetworkStateFingerprint?,
            next: NetworkStateFingerprint,
        ): Boolean {
            if (previous == null || !next.hasInternet) return false
            // Initial onCapabilitiesChanged completing the first onAvailable for the same network.
            if (previous.transportMask == TRANSPORT_MASK_UNKNOWN &&
                previous.networkHandle == next.networkHandle &&
                previous.hasInternet
            ) {
                return false
            }
            if (isDifferentNetwork(previous, next)) return true
            if (!previous.hasInternet) return true
            if (!previous.validated && next.validated) return true
            return false
        }

        private fun isDifferentNetwork(
            previous: NetworkStateFingerprint,
            next: NetworkStateFingerprint,
        ): Boolean = previous.networkHandle != next.networkHandle ||
            (
                previous.transportMask != next.transportMask &&
                    previous.transportMask != TRANSPORT_MASK_UNKNOWN &&
                    next.transportMask != TRANSPORT_MASK_UNKNOWN
                )

        /** Resolved addresses survive a reconnect to the same network but not a move to another one. */
        internal fun invalidateDnsCaches(previous: NetworkStateFingerprint?, next: NetworkStateFingerprint) {
            if (previous == null || !shouldFlushNegativeDnsCache(previous, next)) return
            TvPosterCache.clearPosterFailures()
            if (isDifferentNetwork(previous, next)) {
                IptvHttpClient.clearDnsCaches()
            } else {
                IptvHttpClient.clearNegativeDnsCache()
            }
        }

        // Android 14+ (API 34+) active trim levels (non-deprecated).
        internal const val TRIM_LEVEL_UI_HIDDEN = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        internal const val TRIM_LEVEL_BACKGROUND = ComponentCallbacks2.TRIM_MEMORY_BACKGROUND

        // Legacy API 29-33 trim levels retained for pre-Android 14 devices.
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_RUNNING_MODERATE = ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_RUNNING_LOW = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        @Suppress("DEPRECATION")
        internal const val TRIM_LEVEL_RUNNING_CRITICAL = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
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
