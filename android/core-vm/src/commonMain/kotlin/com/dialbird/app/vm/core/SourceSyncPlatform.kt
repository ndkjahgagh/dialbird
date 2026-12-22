package com.dialbird.app.vm.core

import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.ingest.DispatcharrChangeCheckResult
import com.dialbird.app.sports.UserMarketPrefs

object SyncPreferenceKeys {
    const val PREF_BG_SYNC_ENABLED = "bg_sync_enabled"
    const val PREF_BG_SYNC_SCOPE = "bg_sync_scope"
}

/**
 * Foreground Dispatcharr fingerprint check seam.
 */
fun interface DispatcharrChangeChecker {
    suspend fun check(
        globalDefaultUserAgent: String,
        marketPrefs: UserMarketPrefs,
        isBusy: () -> Boolean,
    ): DispatcharrChangeCheckResult
}

interface SuspendStartupCatalogWriter {
    suspend fun persistStartupCache(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats>
}

interface SourceSyncPlatform {
    fun cancelReminderAlarm(reminderId: String)
    fun cancelRecordingAlarm(recordingId: String) = Unit
    fun clearVodReplayCache()
    fun clearStartupCache()
    fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats>
    fun schedulePeriodicSync(intervalHours: Int, enabled: Boolean, allowMetered: Boolean?, forceUpdate: Boolean)
    fun hasInternetCapability(): Boolean
    fun isActiveNetworkMetered(): Boolean
    fun isPlaybackActiveOrRecent(): Boolean
    fun hasRunningRecordings(): Boolean
}

/** Persistent sync preference writes used by [com.dialbird.app.vm.SourceSyncController]. */
interface SyncPrefs {
    fun getString(key: String): String? = null
    fun remove(key: String)
    fun putString(key: String, value: String)
    fun putBoolean(key: String, value: Boolean)
    fun putInt(key: String, value: Int)
}
