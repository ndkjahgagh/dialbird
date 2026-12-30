package com.dialbird.app.vm.core

import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbTestResult
import kotlin.concurrent.Volatile

class PreferencesSyncPrefs(private val prefs: PreferencesStore) : SyncPrefs {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun remove(key: String) {
        prefs.edit { remove(key) }
    }

    override fun putString(key: String, value: String) {
        prefs.edit { putString(key, value) }
    }

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit { putBoolean(key, value) }
    }

    override fun putInt(key: String, value: Int) {
        prefs.edit { putInt(key, value) }
    }
}

class PreferencesSportsPrefs(private val prefs: PreferencesStore) : SportsPrefs {
    override fun hasEnabledLeagues(): Boolean = prefs.contains("enabled_leagues")

    override fun putScoreAlertsEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("score_alerts_enabled", enabled) }
    }

    override fun putScoreAlertsSpoilerSafe(spoilerSafe: Boolean) {
        prefs.edit { putBoolean("score_alerts_spoiler_safe", spoilerSafe) }
    }

    override fun putRegionsAndMetros(regions: Set<String>, metros: Set<String>) {
        prefs.edit {
            putStringSet("selected_regions", regions.toHashSet())
            putStringSet("selected_metros", metros.toHashSet())
        }
    }

    override fun putEnabledLeagues(leagues: Set<String>) {
        prefs.edit { putStringSet("enabled_leagues", leagues.toHashSet()) }
    }

    override fun repairEmptyEnabledLeaguesOnce(): Boolean {
        if (prefs.getBoolean(SportsPrefKeys.EMPTY_LEAGUES_REPAIR_DONE, false)) return false
        val poisoned = prefs.contains(SportsPrefKeys.ENABLED_LEAGUES) &&
            prefs.getStringSet(SportsPrefKeys.ENABLED_LEAGUES, emptySet()).isEmpty()
        prefs.edit {
            if (poisoned) remove(SportsPrefKeys.ENABLED_LEAGUES)
            putBoolean(SportsPrefKeys.EMPTY_LEAGUES_REPAIR_DONE, true)
        }
        return poisoned
    }
}

class JvmSourceSyncPlatform(
    private val playbackActiveProvider: () -> Boolean = { false },
    private val runningRecordingsProvider: () -> Boolean = { false },
) : SourceSyncPlatform {
    override fun cancelReminderAlarm(reminderId: String) = Unit
    override fun clearVodReplayCache() = Unit
    override fun clearStartupCache() = Unit
    override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        false to StartupCacheStats()
    override fun schedulePeriodicSync(
        intervalHours: Int,
        enabled: Boolean,
        allowMetered: Boolean?,
        forceUpdate: Boolean,
    ) = Unit
    override fun hasInternetCapability(): Boolean = true
    override fun isActiveNetworkMetered(): Boolean = false
    override fun isPlaybackActiveOrRecent(): Boolean = playbackActiveProvider()
    override fun hasRunningRecordings(): Boolean = runningRecordingsProvider()
}

class JvmMultiViewPlatform(
    private val prefs: PreferencesStore,
    private val storePlatform: StorePlatformHost,
    private val playbackEngine: PlaybackEngine,
) : MultiViewPlatform {
    override fun probeRecommendedDecoderCap(): Int = playbackEngine.recommendedMaxMultiViewSlots()
    override fun hasDecoderCapPref(): Boolean = prefs.contains("mv_decoder_cap")
    override fun putDecoderCap(cap: Int) {
        prefs.edit { putInt("mv_decoder_cap", cap) }
    }
    override fun putSmartScaling(enabled: Boolean) {
        prefs.edit { putBoolean("mv_smart_scaling", enabled) }
    }
    override fun readSavedTileIds(): List<String>? =
        storePlatform.savedStateGetStringList(DialbirdStoreKeys.KEY_MV_TILE_IDS)
    override fun saveTileIds(ids: ArrayList<String>) {
        storePlatform.savedStateSetStringList(DialbirdStoreKeys.KEY_MV_TILE_IDS, ids)
    }
    override fun clearSavedTileIds() {
        storePlatform.savedStateSetStringList(DialbirdStoreKeys.KEY_MV_TILE_IDS, null)
    }
}

class JvmDvrPlatform(
    private val prefs: PreferencesStore,
) : DvrPlatform {
    private var safTree: String? = null

    override fun putDvrPadding(pre: Int, post: Int) {
        prefs.edit {
            putInt("dvr_pre_padding_min", pre)
            putInt("dvr_post_padding_min", post)
        }
    }

    override fun putCommercialSkipMode(mode: CommercialSkipMode) {
        prefs.edit { putString("commercial_skip_mode", mode.name) }
    }

    override fun putCommercialJumpSec(sec: Int) {
        prefs.edit { putInt("commercial_jump_sec", sec) }
    }

    override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording = item
    override suspend fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ) = Unit
    override fun stopRecordingService(recordingId: String) = Unit
    override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult =
        RecordingRemoveResult.Removed
    override fun clearSafTreeUri() { safTree = null }
    override fun readConfiguredSafTreeUri(): String? = safTree
    override fun isSafTreeWritable(treeUri: String): Boolean = safTree == treeUri
    override fun persistSafTreeUri(treeUri: String): Boolean {
        safTree = treeUri
        return true
    }
    override fun saveSafTreeUri(treeUri: String) { safTree = treeUri }
    override fun describeConfiguredTree(): String? = safTree
    override fun resolvePlaybackUris(item: Recording): List<String> = emptyList()
    override fun isChasePlayReady(item: Recording): Boolean = false
    override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult =
        SmbTestResult(ok = false, encrypted = false, detail = "", errorCode = "UNSUPPORTED")
}

class JvmJellyfinPlatform(
    private val storePlatform: StorePlatformHost,
) : JellyfinPlatform {
    override fun shutdownJellyfinImageLoader() = storePlatform.shutdownJellyfinImageLoader()
    override fun clearJellyfinArtworkAuth() = IptvHttpClient.clearJellyfinArtworkAuth()
    override fun setJellyfinArtworkAuth(origin: ParsedHttpUrl, authHeader: String) =
        IptvHttpClient.setJellyfinArtworkAuth(origin.toString(), authHeader)
    override fun deviceModel(): String? = "JVM"
    override fun elapsedRealtime(): Long = storePlatform.elapsedRealtimeMs()
}

class JvmPlexPlatform(
    private val storePlatform: StorePlatformHost,
) : PlexPlatform {
    override fun platformName(): String = runtimePlatformName
    override fun clearPlexArtworkAuth() = IptvHttpClient.clearPlexArtworkAuth()
    override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) =
        IptvHttpClient.setPlexArtworkAuth(origin.toString(), token)
    override fun deviceModel(): String? = "JVM"
    override fun elapsedRealtime(): Long = storePlatform.elapsedRealtimeMs()
}

class JvmReminderAlarms(
    private val parental: ParentalControls,
) : ReminderAlarms {
    override var activeBannerReminderId: String? = null
    override fun schedule(reminder: ReminderEntity): Boolean = false
    override fun cancel(reminderId: String) = Unit
    override fun postNotificationNow(reminder: ReminderEntity): Boolean = false
    override fun parentRules(): ParentRules = parental.rules()
    override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit
    override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
}

class LazyRoomReminderStore(
    private val dbProvider: () -> DialbirdDatabase,
) : ReminderStore {
    override suspend fun pruneExpired(cutoffSec: Long) = dbProvider().reminderDao().pruneExpired(cutoffSec)
    override suspend fun getById(reminderId: String): ReminderEntity? = dbProvider().reminderDao().getById(reminderId)
    override suspend fun upsert(reminder: ReminderEntity) = dbProvider().reminderDao().upsert(reminder)
    override suspend fun markFired(reminderId: String) = dbProvider().reminderDao().markFired(reminderId)
    override suspend fun markFiredIfTriggerMatches(reminderId: String, expectedTriggerEpochSec: Long): Int =
        dbProvider().reminderDao().markFiredIfTriggerMatches(reminderId, expectedTriggerEpochSec)
    override suspend fun deleteById(reminderId: String) = dbProvider().reminderDao().deleteById(reminderId)
    override suspend fun channelById(channelId: String): ChannelEntity? = dbProvider().channelDao().getById(channelId)
    override suspend fun customGroupFor(channelId: String): String? =
        dbProvider().channelPrefDao().getById(channelId)?.customGroup
}

class JvmLanPlatform(
    private val localeHost: LocaleHost,
) : LanPlatform {
    override fun resolveLocalLanIp(): String = "127.0.0.1"
    override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? = null
    override fun readAssetText(assetName: String): String = ""
    override fun storedLanguageTag(): String = localeHost.readStoredLanguageTag()
    override fun activeLocaleTag(): String = localeHost.activeLocaleTag()
    override fun discoverSharingTvs(): List<DiscoveredCloneTv> = emptyList()
    override fun probeServerCertificateFingerprint(host: String, port: Int): String = ""
    override fun pullBackupJson(host: String, port: Int, pin: String, expectedFingerprintPrefix: String): String = ""
}

class InMemorySecretStore :
    SourceSecretProvider,
    SmbDvrSecretStore,
    JellyfinSecretStore,
    PlexSecretStore,
    TmdbSecretStore,
    UserSyncSecretStore {
    private val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val secrets = SynchronizedVmMap<String, SourceSecrets>()
    private val extraEpgUrls = SynchronizedVmMap<String, String>()
    private val pendingDelete = SynchronizedVmSet<String>()
    @Volatile private var smbConfig = SmbDvrConfig()
    @Volatile private var jellyfinConfig = JellyfinConfig()
    @Volatile private var plexConfig = PlexConfig()
    @Volatile private var tmdbConfig = TmdbConfig()
    @Volatile private var userSyncConfig = UserSyncConfig()

    override fun getSecrets(sourceId: String): SourceSecrets = secrets[sourceId] ?: SourceSecrets()
    override fun setSecrets(sourceId: String, secrets: SourceSecrets) { this.secrets[sourceId] = secrets }
    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> =
        sourceIds.associateWith { id -> secrets[id]?.let { json.encodeToString(SourceSecrets.serializer(), it) } }
    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) {
        for ((id, raw) in snapshot) {
            if (raw == null) {
                secrets.remove(id)
            } else {
                secrets[id] = json.decodeFromString(SourceSecrets.serializer(), raw)
            }
        }
    }
    override fun deleteSecrets(sourceId: String) { secrets.remove(sourceId) }
    override fun allSecrets(): Map<String, SourceSecrets> = secrets.snapshot()
    override fun getExtraEpgUrl(id: String): String = extraEpgUrls[id].orEmpty()
    override fun setExtraEpgUrl(id: String, url: String) { extraEpgUrls[id] = url }
    override fun deleteExtraEpgUrl(id: String) { extraEpgUrls.remove(id) }
    override fun allExtraEpgUrls(): Map<String, String> = extraEpgUrls.snapshot()
    override fun markPendingDeletion(id: String) { pendingDelete.add(id) }
    override fun pendingDeletions(): Set<String> = pendingDelete.snapshot()
    override fun clearPendingDeletion(id: String) { pendingDelete.remove(id) }
    override fun getSmbDvrConfig(): SmbDvrConfig = smbConfig
    override fun setSmbDvrConfig(config: SmbDvrConfig) { smbConfig = config }
    override fun clearSmbDvrConfig() { smbConfig = SmbDvrConfig() }
    override fun getJellyfinConfig(): JellyfinConfig = jellyfinConfig
    override fun setJellyfinConfig(config: JellyfinConfig) { jellyfinConfig = config }
    override fun clearJellyfinConfig() { jellyfinConfig = JellyfinConfig() }
    override fun getPlexConfig(): PlexConfig = plexConfig
    override fun setPlexConfig(config: PlexConfig) { plexConfig = config }
    override fun clearPlexConfig() { plexConfig = PlexConfig() }
    override fun getTmdbConfig(): TmdbConfig = tmdbConfig
    override fun setTmdbConfig(config: TmdbConfig) { tmdbConfig = config }
    override fun clearTmdbConfig() { tmdbConfig = TmdbConfig() }
    @kotlin.concurrent.Volatile private var backupExtensions: String? = null
    override fun readBackupExtensions(): String? = backupExtensions
    override fun writeBackupExtensions(value: String?) { backupExtensions = value }
    override fun getUserSyncConfig(): UserSyncConfig = userSyncConfig
    override fun setUserSyncConfig(config: UserSyncConfig) { userSyncConfig = config }
    override fun clearUserSyncConfig() { userSyncConfig = UserSyncConfig() }
}
