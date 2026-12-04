package com.dialbird.app.vm.core

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.BuildConfig
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.ParentalBiometricKey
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
import com.dialbird.app.data.ingest.SyncRepository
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
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.settings.redactFeedbackText
import com.dialbird.app.vod.IptvVodRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone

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
        val appLocales = runCatching { AppCompatDelegate.getApplicationLocales() }.getOrNull()
        if (appLocales != null && !appLocales.isEmpty) {
            val tag = appLocales[0]?.toLanguageTag().orEmpty()
            val norm = DialbirdLocales.normalizeTag(tag)
            if (norm.isNotEmpty()) return norm
        }
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            AppLocaleContext.readStoredTag(app)
        } else {
            DialbirdLocales.SYSTEM_TAG
        }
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
) : StorePlatformHost {
    private val verifiedStreamStatsStore by lazy { VerifiedStreamStatsStore(app) }
    private val vodTrackPrefStore by lazy { VodTrackPreferenceStore(app) }

    override fun isTvDevice(): Boolean = true
    override fun supportsHandheldPip(): Boolean = false
    override fun appVersionName(): String = BuildConfig.VERSION_NAME
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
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
        StartupCatalogCache.readWithStats(app)

    override fun clearStartupCatalogCache() {
        StartupCatalogCache.clear(app)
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

    override fun deviceCapabilities(): DeviceCapabilitySnapshot = DeviceMediaCapabilities.get(app)

    override fun onLocalPlaybackActiveChanged(active: Boolean) {
        PlaybackActivityGate.setLocalPlaybackActive(active)
    }

    override fun consumeCredentialStoreCorruptionRecoveryFlag(): Boolean =
        CredentialStore.consumeCorruptionRecoveryFlag()

    override fun hasPersistedReadUriPermission(uriString: String): Boolean {
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return runCatching {
            app.contentResolver.persistedUriPermissions.any { it.uri == parsed && it.isReadPermission }
        }.getOrDefault(false)
    }

    override suspend fun reconcileAlarmsAndRecordings() {
        RecordingScheduler.reconcile(app)
        ReminderScheduler.rescheduleAll(app)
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

    override fun loadSportsConfigBundle(): SportsConfigBundle =
        SportsConfigLoader(app).loadBundledConfig()
}
