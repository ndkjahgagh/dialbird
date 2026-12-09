package com.dialbird.app.vm.core

import android.app.Application
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.player.VodReplayCache
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.reminder.ReminderScheduler

class AndroidSourceSyncPlatform(private val app: Application) : SourceSyncPlatform, SuspendStartupCatalogWriter {
    override fun cancelReminderAlarm(reminderId: String) = ReminderScheduler.cancelReminder(app, reminderId)

    override fun clearVodReplayCache() = VodReplayCache.clearAsync(app)

    override fun clearStartupCache() {
        StartupCatalogCache.clear(app)
    }

    override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { persistStartupCache(snapshot) }

    override suspend fun persistStartupCache(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        StartupCatalogCache.saveWithStats(app, snapshot)

    override fun schedulePeriodicSync(intervalHours: Int, enabled: Boolean, allowMetered: Boolean?, forceUpdate: Boolean) {
        PeriodicSyncWorker.schedule(
            context = app,
            intervalHours = intervalHours,
            enabled = enabled,
            allowMetered = allowMetered,
            forceUpdate = forceUpdate,
        )
    }

    override fun hasInternetCapability(): Boolean {
        val network = app.getSystemService(ConnectivityManager::class.java)
        val caps = network?.getNetworkCapabilities(network.activeNetwork)
        return !(caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
    }

    override fun isActiveNetworkMetered(): Boolean =
        app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true

    override fun isPlaybackActiveOrRecent(): Boolean = PlaybackActivityGate.isPlaybackActiveOrRecent()

    override fun hasRunningRecordings(): Boolean = RecordingService.hasRunningRecordings()
}

class SharedPrefsSyncPrefs(private val prefs: SharedPreferences) : SyncPrefs {
    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }
}
