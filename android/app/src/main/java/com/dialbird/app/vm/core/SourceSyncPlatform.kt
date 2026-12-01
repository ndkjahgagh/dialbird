package com.dialbird.app.vm.core

import android.app.Application
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.ingest.DispatcharrChangeCheckResult
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.player.VodReplayCache
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.sports.UserMarketPrefs

/** Android statics the source/sync controller calls; the production implementation makes the same calls the VM made. */
/**
 * The foreground Dispatcharr fingerprint check. Production uses
 * SyncRepository.checkDispatcharrSourcesForChanges; the seam lets JVM tests drive the watcher
 * (including the busy/deferral predicate) without Room or the network.
 */
fun interface DispatcharrChangeChecker {
    suspend fun check(
        globalDefaultUserAgent: String,
        marketPrefs: UserMarketPrefs,
        isBusy: () -> Boolean,
    ): DispatcharrChangeCheckResult
}

interface SourceSyncPlatform {
    /** ReminderScheduler.cancelReminder(app, reminderId) */
    fun cancelReminderAlarm(reminderId: String)
    /** VodReplayCache.clearAsync(app) */
    fun clearVodReplayCache()
    /** StartupCatalogCache.clear(app) */
    fun clearStartupCache()
    /** StartupCatalogCache.saveWithStats(app, snapshot) */
    fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats>
    /** PeriodicSyncWorker.schedule(app, ...) */
    fun schedulePeriodicSync(intervalHours: Int, enabled: Boolean, allowMetered: Boolean?, forceUpdate: Boolean)
    /** The active network exists and has NET_CAPABILITY_INTERNET. */
    fun hasInternetCapability(): Boolean
    /** ConnectivityManager.isActiveNetworkMetered */
    fun isActiveNetworkMetered(): Boolean
    /** PlaybackActivityGate.isPlaybackActiveOrRecent() */
    fun isPlaybackActiveOrRecent(): Boolean
    /** RecordingService.hasRunningRecordings() */
    fun hasRunningRecordings(): Boolean
}

class AndroidSourceSyncPlatform(private val app: Application) : SourceSyncPlatform {
    override fun cancelReminderAlarm(reminderId: String) = ReminderScheduler.cancelReminder(app, reminderId)

    override fun clearVodReplayCache() = VodReplayCache.clearAsync(app)

    override fun clearStartupCache() {
        StartupCatalogCache.clear(app)
    }

    override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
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

/** "dialbird_prefs" writes made by the source/sync controller; each is one edit()...apply(). */
interface SyncPrefs {
    fun remove(key: String)
    fun putString(key: String, value: String)
    fun putBoolean(key: String, value: Boolean)
    fun putInt(key: String, value: Int)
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
