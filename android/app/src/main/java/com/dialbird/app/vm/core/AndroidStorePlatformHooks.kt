package com.dialbird.app.vm.core

import kotlinx.coroutines.withContext
import android.app.ActivityManager
import android.app.Application
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.BuildConfig
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentalBiometricKey
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.activeLocale
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.LiveTimeshiftCache
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsStore
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.player.VodTrackPreferenceStore
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.settings.redactFeedbackText
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodDownloadService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AndroidPlaybackServiceHook(
    private val app: Application,
) : PlaybackServiceHook {
    override val isRunning: Boolean
        get() = MediaPlaybackService.isRunning

    override fun update(title: String, subtitle: String, isPlaying: Boolean) {
        MediaPlaybackService.update(
            context = app,
            title = title,
            subtitle = subtitle,
            isPlaying = isPlaying,
        )
    }

    override fun stop() {
        MediaPlaybackService.stop(app)
    }

    override fun setOnStartPromotionFailedListener(listener: ((Long) -> Unit)?) {
        MediaPlaybackService.onStartPromotionFailed = listener
    }
}

class AndroidTvHomeHook(
    private val app: Application,
) : TvHomeHook {
    override val isSupported: Boolean
        get() = TvHomeChannelPublisher.isTvHomeSupported(app)

    override fun invalidateCache() {
        TvHomeChannelPublisher.invalidateCache()
    }

    override suspend fun syncHomeChannel(
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
        allEnabledChannels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ) {
        TvHomeChannelPublisher.syncHomeChannel(
            context = app,
            favoriteChannels = favoriteChannels,
            liveGames = liveGames,
            allEnabledChannels = allEnabledChannels,
            channelPrefs = channelPrefs,
        )
    }

    override suspend fun publishWatchNext(
        progressItems: List<PlaybackProgressEntity>,
        recordings: List<Recording>,
        allEnabledChannels: List<ChannelEntity>,
        liveReplayIds: Set<String>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        channelsByIdOverride: Map<String, ChannelEntity>?,
        channelsByFeedKey: Map<String, List<ChannelEntity>>?,
        channelsByNormTitle: Map<String, List<ChannelEntity>>?,
    ) {
        TvHomeChannelPublisher.publishWatchNext(
            context = app,
            progressItems = progressItems,
            recordings = recordings,
            allEnabledChannels = allEnabledChannels,
            liveReplayIds = liveReplayIds,
            channelPrefs = channelPrefs,
            channelsByIdOverride = channelsByIdOverride,
            channelsByFeedKey = channelsByFeedKey,
            channelsByNormTitle = channelsByNormTitle,
        )
    }
}

class AndroidLocaleHost(
    private val app: Application,
    private val scope: CoroutineScope,
) : LocaleHost {
    override fun readEffectiveLanguageTag(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val platformLocales = runCatching {
                app.getSystemService(LocaleManager::class.java)?.applicationLocales
            }.getOrNull()
            if (platformLocales != null && !platformLocales.isEmpty) {
                val tag = platformLocales[0]?.toLanguageTag().orEmpty()
                val norm = DialbirdLocales.normalizeTag(tag)
                if (norm.isNotEmpty()) return norm
            }
        }
        val appLocales = runCatching { AppCompatDelegate.getApplicationLocales() }.getOrNull()
        if (appLocales != null && !appLocales.isEmpty) {
            val tag = appLocales[0]?.toLanguageTag().orEmpty()
            val norm = DialbirdLocales.normalizeTag(tag)
            if (norm.isNotEmpty()) return norm
        }
        return AppLocaleContext.readStoredTag(app)
    }

    override fun readStoredLanguageTag(): String = AppLocaleContext.readStoredTag(app)

    override fun writeStoredLanguageTag(normalizedTag: String) {
        AppLocaleContext.writeStoredTag(app, normalizedTag)
    }

    override fun normalizeLanguageTag(tag: String): String = DialbirdLocales.normalizeTag(tag)

    override fun activeLocaleTag(): String = DialbirdLocales.activeLocale(app).toLanguageTag()

    override fun applyApplicationLocale(normalizedTag: String) {
        scope.launch(Dispatchers.Main.immediate) {
            val locales = if (normalizedTag.isEmpty()) {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(normalizedTag)
            }
            runCatching { AppCompatDelegate.setApplicationLocales(locales) }
        }
    }

    override fun systemTimeZone(): TimeZone = TimeZone.currentSystemDefault()
}

@OptIn(UnstableApi::class)
class AndroidStorePlatformHost(
    private val app: Application,
    private val savedStateHandle: SavedStateHandle,
) : StorePlatformHost, SuspendStartupCatalogReader {
    private val verifiedStreamStatsStore by lazy {
        VerifiedStreamStatsStore(java.io.File(app.filesDir, VerifiedStreamStatsStore.FILE_NAME), asyncPersist = true)
    }
    private val vodTrackPrefStore by lazy {
        VodTrackPreferenceStore(java.io.File(app.filesDir, VodTrackPreferenceStore.FILE_NAME), asyncPersist = true)
    }

    private val cachedIsTvDevice: Boolean by lazy {
        runCatching {
            val uiModeTv = app.getSystemService(UiModeManager::class.java)?.currentModeType ==
                Configuration.UI_MODE_TYPE_TELEVISION
            val pm = app.packageManager
            val hasLeanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
            @Suppress("DEPRECATION")
            val hasLegacyTv = pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
            val noTouchscreen = !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
            uiModeTv || hasLeanback || hasLegacyTv || (noTouchscreen && app.resources.configuration.navigation == Configuration.NAVIGATION_DPAD)
        }.getOrDefault(false)
    }

    private val cachedSupportsHandheldPip: Boolean by lazy {
        !isTvDevice() && runCatching {
            app.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        }.getOrDefault(false)
    }

    override fun isTvDevice(): Boolean = cachedIsTvDevice
    override fun supportsHandheldPip(): Boolean = cachedSupportsHandheldPip
    override fun appVersionName(): String = BuildConfig.VERSION_NAME
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    override fun bootCount(): Int = runCatching {
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)
    override fun currentTimeMs(): Long = System.currentTimeMillis()

    override fun savedStateGetString(key: String): String? = savedStateHandle.get<String>(key)

    override fun savedStateSetString(key: String, value: String?) {
        if (value == null) savedStateHandle.remove<String>(key) else savedStateHandle[key] = value
    }

    override fun savedStateGetStringList(key: String): List<String>? =
        savedStateHandle.get<ArrayList<String>>(key)?.toList()

    override fun savedStateSetStringList(key: String, value: List<String>?) {
        if (value == null) savedStateHandle.remove<ArrayList<String>>(key)
        else savedStateHandle[key] = ArrayList(value)
    }

    override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
        kotlinx.coroutines.runBlocking(Dispatchers.IO) { readStartupCatalog(enabled, parentalEnabled) }

    override suspend fun readStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
        StartupCatalogCache.readWithStats(app)

    override fun clearStartupCatalogCache() {
        StartupCatalogCache.clear(app)
    }

    override fun clearArtworkCache() {
        runCatching {
            val cache = app.cacheDir ?: return@runCatching
            cache.listFiles()?.forEach { child ->
                val n = child.name
                if (n == "image_cache" || n == "jellyfin_image_cache_v2" || n.startsWith("v3_g") || n.startsWith("v4_")) {
                    child.deleteRecursively()
                }
            }
        }
    }

    override fun measureStorageDirSizes(): StorePlatformHost.StorageDirSizes {
        fun dirBytes(dir: File?): Long = runCatching {
            if (dir == null || !dir.exists()) return@runCatching 0L
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
        val dbFile = app.getDatabasePath("dialbird.db")
        val walFile = File("${dbFile.absolutePath}-wal")
        val walBytes = runCatching { if (walFile.isFile) walFile.length() else 0L }.getOrDefault(0L)
        val artworkBytes = runCatching {
            val cache = app.cacheDir ?: return@runCatching 0L
            cache.listFiles()?.filter { f ->
                val n = f.name
                n == "image_cache" || n == "jellyfin_image_cache_v2" || n.startsWith("v3_g") || n.startsWith("v4_")
            }?.sumOf { dirBytes(it) } ?: 0L
        }.getOrDefault(0L)
        val downloadsDir = resolveAppDownloadsDir(app)
        val recordingsDir = File(app.noBackupFilesDir, "recordings")
        val usable = runCatching { dbFile.parentFile?.usableSpace ?: -1L }.getOrDefault(-1L)
        return StorePlatformHost.StorageDirSizes(
            walBytes = walBytes,
            artworkCacheBytes = artworkBytes,
            offlineDownloadsBytes = dirBytes(downloadsDir),
            recordingsBytes = dirBytes(recordingsDir),
            usableDiskBytes = usable,
        )
    }

    override fun readVerifiedStreamStats(): Map<String, VerifiedStreamStats> =
        verifiedStreamStatsStore.load()

    override fun recordVerifiedStreamStats(
        channelId: String,
        title: String,
        width: Int,
        height: Int,
        fps: Int,
        hdrFormat: String,
    ): Boolean = verifiedStreamStatsStore.record(channelId, title, width, height, fps, hdrFormat)

    override fun snapshotVerifiedStreamStats(): Map<String, VerifiedStreamStats> =
        verifiedStreamStatsStore.snapshot()

    override fun formatVerifiedBadge(stats: VerifiedStreamStats): String =
        VerifiedStreamStatsStore.formatBadge(stats)

    override fun getVodTrackPref(scopeKey: String): VodTrackPreferenceEntry? =
        vodTrackPrefStore.get(scopeKey)

    override fun saveVodAudioPref(scopeKey: String, option: MediaTrackOption) {
        vodTrackPrefStore.saveAudio(scopeKey, option)
    }

    override fun saveVodSubtitlePref(scopeKey: String, option: MediaTrackOption?) {
        vodTrackPrefStore.saveSubtitle(scopeKey, option)
    }

    override fun resetVodSubtitlePref(scopeKey: String) = vodTrackPrefStore.resetSubtitle(scopeKey)

    override fun deviceCapabilities(): DeviceCapabilitySnapshot = DeviceMediaCapabilities.get(app)

    override fun onLocalPlaybackActiveChanged(active: Boolean) {
        PlaybackActivityGate.setLocalPlaybackActive(active)
    }

    override fun consumeCredentialStoreCorruptionRecoveryFlag(): Boolean =
        CredentialStore.consumeCorruptionRecoveryFlag()

    override fun hasPersistedReadUriPermission(uriString: String): Boolean {
        val parsed = runCatching { uriString.toUri() }.getOrNull() ?: return false
        return runCatching {
            app.contentResolver.persistedUriPermissions.any { it.uri == parsed && it.isReadPermission }
        }.getOrDefault(false)
    }

    override suspend fun reconcileAlarmsAndRecordings() {
        RecordingScheduler.reconcile(app)
        reconcileReminderAlarms()
    }

    override suspend fun reconcileReminderAlarms() {
        try {
            ReminderScheduler.rescheduleAll(app)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            ReminderScheduler.enqueueReschedule(app)
        }
    }

    override fun hydrateStrictHttpsPref(): Boolean = StreamUrlResolver.hydrateStrictHttpsPref(app)

    override fun syncStrictHttpsPref(enabled: Boolean) {
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(enabled)
    }

    override fun clearLiveTimeshiftCache() {
        LiveTimeshiftCache.releaseAndClear(app)
    }

    override fun shutdownJellyfinImageLoader() {
        AndroidArtworkLoaders.shutdownJellyfinImageLoader(app)
    }

    override fun enrollBiometricKey(): Boolean = ParentalBiometricKey.enrollOrResetKey()

    override fun deleteBiometricKey() {
        ParentalBiometricKey.deleteKey()
    }

    override fun recordSyncFeedbackEvent(completed: Boolean) {
        FeedbackEvents.record(
            if (completed) FeedbackEvents.Event.SYNC_COMPLETED else FeedbackEvents.Event.SYNC_FAILED,
        )
    }

    override fun redactDiagnosticText(raw: String): String = redactFeedbackText(raw)

    override fun formatRedactedPlaybackDiagnostics(
        appVersion: String,
        category: PlaybackFailureCategory,
        errorCode: PlaybackErrorCode,
        httpStatusCode: Int?,
        errorSummary: String?,
        diag: StreamDiagnosticsSnapshot?,
        fallbackDecoderMode: String,
        audioOutputMode: String,
        loudnessMode: String,
    ): String = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
        appVersion = appVersion,
        category = category,
        errorCode = errorCode,
        httpStatusCode = httpStatusCode,
        errorSummary = errorSummary,
        diag = diag,
        fallbackDecoderMode = fallbackDecoderMode,
        audioOutputMode = audioOutputMode,
        loudnessMode = loudnessMode,
        redactor = ::redactFeedbackText,
    )

    override fun createSyncRepository(
        db: DialbirdDatabase,
        secretProvider: SourceSecretProvider,
        httpClient: IptvHttpClient,
    ): SyncRepository = SyncRepository(
        db = db,
        secretProvider = secretProvider,
        httpClient = httpClient,
        contentResolver = app.contentResolver,
        context = app,
    )

    override fun createVodRepository(httpClient: IptvHttpClient): IptvVodRepository =
        IptvVodRepository(appContext = app, httpClient = httpClient)

    override fun createSportsConfigLoader(prefs: com.dialbird.app.data.config.PreferencesStore): SportsConfigLoader =
        SportsConfigLoader(
            rawConfigProvider = {
                app.assets.open("default_sports_config.json").bufferedReader().use { it.readText() }
            },
            prefs = prefs,
            seedVersion = BuildConfig.VERSION_CODE,
            onDecodeFailure = { exc ->
                runCatching { android.util.Log.e("SportsConfigLoader", "Failed to decode default_sports_config.json", exc) }
            },
        )

    override fun onEnabledAppModulesChanged(modules: EnabledAppModules) =
        onEnabledAppModulesChanged(modules, schedulePeriodicSync = true)

    override fun onEnabledAppModulesChanged(modules: EnabledAppModules, schedulePeriodicSync: Boolean) {
        val prefs = app.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        prefs.edit {
            putBoolean(PeriodicSyncWorker.PREF_MODULE_IPTV_LIVE, modules.iptvLive)
            putBoolean(PeriodicSyncWorker.PREF_MODULE_SPORTS, modules.effectiveSports)
            putBoolean(PeriodicSyncWorker.PREF_MODULE_DVR, modules.effectiveDvr)
            putBoolean(PeriodicSyncWorker.PREF_MODULE_PLEX, modules.plex)
            putBoolean(PeriodicSyncWorker.PREF_MODULE_JELLYFIN, modules.jellyfin)
        }
        if (!modules.plex && TvHomeChannelPublisher.isTvHomeSupported(app)) {
            tvHomePublishScope.launch {
                TvHomeChannelPublisher.clearPlexWatchNext(app)
            }
        }
        // M181: Clear Home preview channel cards and IPTV/DVR Watch Next rows when Live TV is turned off.
        if (!modules.iptvLive && TvHomeChannelPublisher.isTvHomeSupported(app)) {
            tvHomePublishScope.launch {
                TvHomeChannelPublisher.syncHomeChannel(app, emptyList(), emptyList(), emptyList())
                TvHomeChannelPublisher.publishWatchNext(app, emptyList())
            }
        }
        if (!schedulePeriodicSync) return
        val needsPeriodicWork = modules.iptvLive || modules.plex
        if (!needsPeriodicWork) {
            PeriodicSyncWorker.cancel(app)
        } else if (prefs.getBoolean(PeriodicSyncWorker.PREF_BG_SYNC_ENABLED, true)) {
            val intervalHours = prefs.getInt(
                "epg_refresh_hours",
                prefs.getInt("epg_refresh_interval_hours", BackgroundSyncPolicy.DEFAULT_INTERVAL_HOURS),
            )
            val allowMetered = prefs.getBoolean("sync_on_metered", false)
            PeriodicSyncWorker.schedule(
                context = app,
                intervalHours = intervalHours,
                enabled = true,
                allowMetered = allowMetered,
                forceUpdate = false,
            )
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private val tvHomePublishScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

internal fun isWifiOrUnmeteredNetwork(context: Context): Boolean {
    val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return false
    val active = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(active) ?: return false
    return isUnmeteredNetworkCapabilities(
        hasNotMeteredCapability = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        isActiveNetworkMetered = cm.isActiveNetworkMetered,
    )
}

internal fun isUnmeteredNetworkCapabilities(
    hasNotMeteredCapability: Boolean,
    isActiveNetworkMetered: Boolean,
): Boolean = hasNotMeteredCapability && !isActiveNetworkMetered

internal fun resolveAppDownloadsDir(context: Context): File {
    val appCtx = context.applicationContext
    val base = runCatching { appCtx.getExternalFilesDir("downloads") }.getOrNull()
        ?: File(appCtx.filesDir, "downloads")
    return base.also { runCatching { it.mkdirs() } }
}

internal fun readMaxOfflineStorageBytes(context: Context): Long {
    val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
    val explicitBytes = prefs.getLong("plex_offline_max_storage_bytes", 0L)
    if (explicitBytes > 0L) return explicitBytes
    val gb = prefs.getInt("plex_offline_max_storage_gb", 0)
    return if (gb > 0) gb.toLong() * 1024L * 1024L * 1024L else 0L
}

/** Production [PlexPlatform]: Android artwork auth, Build.MODEL, elapsedRealtime, and read-only SMB share probe. */
class AndroidPlexPlatform(private val app: Application) : PlexPlatform {
    override fun clearPlexArtworkAuth() = AndroidArtworkLoaders.clearPlexArtworkAuth()

    override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) =
        AndroidArtworkLoaders.setPlexArtworkAuth(origin, token)

    override fun deviceModel(): String? = Build.MODEL

    override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()

    override suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
    ): Boolean = probeSmbShare(
        config = config,
        host = host,
        shareName = shareName,
        relativePath = relativePath,
        isConnectivityProbe = relativePath.trim().isEmpty(),
    )

    override suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
        isConnectivityProbe: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        val cleanShare = shareName.trim().trim('/', '\\')
        if (cleanHost.isEmpty() || cleanShare.isEmpty()) return@withContext false
        val smbCfg = SmbDvrConfig(
            enabled = true,
            host = cleanHost,
            share = cleanShare,
            subdir = "",
            username = config.smbUsername,
            password = config.smbPassword,
            domain = config.smbDomain,
            allowUnencryptedSmb2Fallback = config.smbAllowUnencryptedSmb2Fallback,
        )
        val trimmedRel = relativePath.trim()
        val probePath = if (isConnectivityProbe || trimmedRel.isEmpty()) ".dialbird_smb_probe" else trimmedRel
        val res = runCatching {
            SmbRecordingStorage.recordingSizeResult(smbCfg, probePath)
        }.getOrDefault(SmbSizeResult.Unreachable)
        interpretSmbProbeResult(res = res, relativePath = trimmedRel, isConnectivityProbe = isConnectivityProbe)
    }

    companion object {
        internal fun interpretSmbProbeResult(
            res: SmbSizeResult,
            relativePath: String,
            isConnectivityProbe: Boolean,
        ): Boolean = if (isConnectivityProbe || relativePath.trim().isEmpty()) {
            res is SmbSizeResult.Found || res is SmbSizeResult.NotFound
        } else {
            res is SmbSizeResult.Found
        }
    }

    override fun publishWatchNext(items: List<PlexMediaItem>, plexConfig: PlexConfig, activeBaseUrl: String) {
        if (!TvHomeChannelPublisher.isTvHomeSupported(app)) return
        tvHomePublishScope.launch {
            TvHomeChannelPublisher.publishPlexWatchNext(
                context = app,
                items = items,
                plexConfig = plexConfig,
                activeBaseUrl = activeBaseUrl,
            )
        }
    }
}

class CredentialPlexSecretStore(private val storeProvider: () -> CredentialStore) : PlexSecretStore {
    constructor(store: CredentialStore) : this({ store })
    constructor(app: Application) : this({ CredentialStore.getInstance(app) })

    override fun getPlexConfig(): PlexConfig = storeProvider().getPlexConfig()
    override fun setPlexConfig(config: PlexConfig) = storeProvider().setPlexConfig(config)
    override fun clearPlexConfig() = storeProvider().clearPlexConfig()
}

internal fun isAppProcessInForeground(): Boolean = runCatching {
    val procInfo = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(procInfo)
    procInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
}.getOrDefault(false)

class AndroidVodDownloadPlatformHost(
    private val app: Application,
    private val isAppForegroundProvider: () -> Boolean = ::isAppProcessInForeground,
) : VodDownloadPlatformHost {

    private val resolvedDownloadsDir: File by lazy { resolveAppDownloadsDir(app) }
    private companion object {
        val previousActiveCount = AtomicInteger(0)
        val sharedTransfers by lazy {
            com.dialbird.app.vm.VodTransferRegistry(
                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            ).also { registry ->
                VodDownloadService.registerTimeoutListener { _, _ -> registry.timeoutHandler?.invoke() }
            }
        }
    }

    override val transferRegistry get() = sharedTransfers

    override fun downloadsDirPath(): String? = resolvedDownloadsDir.absolutePath

    override fun isWifiConnected(): Boolean = isWifiOrUnmeteredNetwork(app)

    override fun maxOfflineStorageBytes(): Long = readMaxOfflineStorageBytes(app)

    override fun onDownloadActiveChanged(activeCount: Int, activeTitle: String?) {
        val normalizedCount = activeCount.coerceAtLeast(0)
        val prevCount = previousActiveCount.getAndSet(normalizedCount)
        if (normalizedCount > 0) {
            if (prevCount == 0 && isAppForegroundProvider()) {
                VodDownloadService.resetSessionTimeoutForNewUserDownload()
            }
            VodDownloadService.startOrUpdate(app, normalizedCount, activeTitle)
        } else {
            VodDownloadService.stop(app)
        }
    }

    override fun deleteLocalFile(path: String): Boolean {
        val clean = path.trim()
        if (clean.isEmpty()) return false
        return runCatching {
            val rootPath = resolvedDownloadsDir.canonicalFile.toPath().normalize()
            val targetPath = File(clean).canonicalFile.toPath().normalize()
            if (targetPath == rootPath || !targetPath.startsWith(rootPath)) {
                return@runCatching false
            }
            val file = targetPath.toFile()
            !file.exists() || file.delete()
        }.getOrDefault(false)
    }
}
