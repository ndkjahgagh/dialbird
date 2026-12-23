package com.dialbird.app.vm.core

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.vod.IptvVodRepository
import kotlinx.datetime.TimeZone

/** Narrow host hooks for background foreground-service audio (Android handhelds). */
interface PlaybackServiceHook {
    val isRunning: Boolean
    fun update(title: String, subtitle: String, isPlaying: Boolean)
    fun stop()
    fun setOnStartPromotionFailedListener(listener: ((Long) -> Unit)?)

    companion object {
        val NoOp: PlaybackServiceHook = NoOpPlaybackServiceHook
    }
}

private object NoOpPlaybackServiceHook : PlaybackServiceHook {
    override val isRunning: Boolean = false
    override fun update(title: String, subtitle: String, isPlaying: Boolean) = Unit
    override fun stop() = Unit
    override fun setOnStartPromotionFailedListener(listener: ((Long) -> Unit)?) = Unit
}

/** Narrow host hooks for Android TV Home Channel & Watch Next publishing. */
interface TvHomeHook {
    val isSupported: Boolean
    fun invalidateCache()
    suspend fun syncHomeChannel(
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
        allEnabledChannels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
    )
    suspend fun syncHomeChannel(
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
        allEnabledChannels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        channelsByIdOverride: Map<String, ChannelEntity>?,
    ) = syncHomeChannel(favoriteChannels, liveGames, allEnabledChannels, channelPrefs)
    suspend fun publishWatchNext(
        progressItems: List<PlaybackProgressEntity>,
        recordings: List<Recording>,
        allEnabledChannels: List<ChannelEntity>,
        liveReplayIds: Set<String>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        channelsByIdOverride: Map<String, ChannelEntity>?,
        channelsByFeedKey: Map<String, List<ChannelEntity>>?,
        channelsByNormTitle: Map<String, List<ChannelEntity>>?,
    )

    companion object {
        val NoOp: TvHomeHook = NoOpTvHomeHook
    }
}

private object NoOpTvHomeHook : TvHomeHook {
    override val isSupported: Boolean = false
    override fun invalidateCache() = Unit
    override suspend fun syncHomeChannel(
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
        allEnabledChannels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ) = Unit
    override suspend fun publishWatchNext(
        progressItems: List<PlaybackProgressEntity>,
        recordings: List<Recording>,
        allEnabledChannels: List<ChannelEntity>,
        liveReplayIds: Set<String>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        channelsByIdOverride: Map<String, ChannelEntity>?,
        channelsByFeedKey: Map<String, List<ChannelEntity>>?,
        channelsByNormTitle: Map<String, List<ChannelEntity>>?,
    ) = Unit
}

/** Narrow locale / timezone adapter so language sync works on Android and headless JVM. */
interface LocaleHost {
    fun readEffectiveLanguageTag(): String = readStoredLanguageTag()
    fun readStoredLanguageTag(): String = ""
    fun writeStoredLanguageTag(normalizedTag: String) {}
    fun normalizeLanguageTag(tag: String): String = tag.trim()
    fun activeLocaleTag(): String = platformActiveLocaleTag()
    fun applyApplicationLocale(normalizedTag: String) {}
    fun systemTimeZone(): TimeZone = TimeZone.currentSystemDefault()
    fun displayTimeZone(useDeviceLocal: Boolean, manualTimezoneId: String): TimeZone =
        if (useDeviceLocal || manualTimezoneId.isBlank()) {
            systemTimeZone()
        } else {
            runCatching { TimeZone.of(manualTimezoneId.trim()) }.getOrElse { TimeZone.UTC }
        }

    companion object {
        val Default: LocaleHost = DefaultLocaleHost
    }
}

private object DefaultLocaleHost : LocaleHost

/**
 * Platform adapter implemented by Android (`AndroidStorePlatformHost`) and defaulted for JVM/Desktop/Apple.
 */
interface SuspendStartupCatalogReader {
    suspend fun readStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats>
}

interface StorePlatformHost {
    fun isTvDevice(): Boolean = false
    fun supportsHandheldPip(): Boolean = false
    fun appVersionName(): String = DialbirdBuildConstants.VERSION_NAME
    fun elapsedRealtimeMs(): Long = vmElapsedRealtimeMs()
    /** Non-negative OS boot counter matching [elapsedRealtimeMs], or -1 when unavailable (P0-01). */
    fun bootCount(): Int = -1
    fun currentTimeMs(): Long = vmCurrentTimeMs()

    fun savedStateGetString(key: String): String? = null
    fun savedStateSetString(key: String, value: String?) {}
    fun savedStateGetStringList(key: String): List<String>? = null
    fun savedStateSetStringList(key: String, value: List<String>?) {}

    fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
        null to StartupCacheStats()
    fun clearStartupCatalogCache() {}

    fun readVerifiedStreamStats(): Map<String, VerifiedStreamStats> = emptyMap()
    fun recordVerifiedStreamStats(
        channelId: String,
        title: String,
        width: Int,
        height: Int,
        fps: Int,
        hdrFormat: String,
    ): Boolean = false
    fun snapshotVerifiedStreamStats(): Map<String, VerifiedStreamStats> = emptyMap()
    fun formatVerifiedBadge(stats: VerifiedStreamStats): String = ""

    fun getVodTrackPref(scopeKey: String): VodTrackPreferenceEntry? = null
    fun saveVodAudioPref(scopeKey: String, option: MediaTrackOption) {}
    fun saveVodSubtitlePref(scopeKey: String, option: MediaTrackOption?) {}
    fun resetVodSubtitlePref(scopeKey: String) {}
    fun getVodCaptionOffsetMs(scopeKey: String): Int? = null
    fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) {}

    fun deviceCapabilities(): DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(
        videoCodecs = setOf("h264", "hevc", "vp9"),
        supportsDolbyVisionDisplay = false,
        passthroughAudioCodecs = emptySet(),
    )

    fun onLocalPlaybackActiveChanged(active: Boolean) {}
    fun consumeCredentialStoreCorruptionRecoveryFlag(): Boolean = false
    /**
     * Restore-time check for a local playlist reference from an untrusted backup (file or LAN `/api/restore`): true
     * only when the user already chose that exact document on this device. Implementations must not probe arbitrary
     * file-system paths for references the user never picked or typed.
     */
    fun hasPersistedReadUriPermission(uriString: String): Boolean = false

    /**
     * Restore-time pre-check, answered WITHOUT any file-system access: true when the user explicitly picked or typed
     * exactly [uriString] as a playlist location on this device. A restored backup may reference a remote share
     * (UNC / `file://host` path) only when this is true; otherwise it is refused before
     * [hasPersistedReadUriPermission] could open an SMB session to the named host. Platforms that never record such
     * choices keep the default and refuse every remote share.
     */
    fun hasRecordedLocalDocumentChoice(uriString: String): Boolean = false
    suspend fun reconcileAlarmsAndRecordings() {}
    suspend fun reconcileReminderAlarms() {}
    fun hydrateStrictHttpsPref(): Boolean = false
    fun syncStrictHttpsPref(enabled: Boolean) {}
    fun clearLiveTimeshiftCache() {}
    fun shutdownJellyfinImageLoader() {}
    /** Blocking. Empties artwork caches through any loader that has them open. */
    fun clearArtworkCache() {}
    /** Blocking. Removes temporary playback files; call only when no player has media open. */
    fun clearPlaybackCache() = clearLiveTimeshiftCache()
    /** Blocking. Walks whole directories; use [usableDiskBytes] when only free space is needed. */
    fun measureStorageDirSizes(): StorageDirSizes = StorageDirSizes()
    /** Free space on the volume that holds the database, or -1 when unknown. */
    fun usableDiskBytes(): Long = -1L

    data class StorageDirSizes(
        val walBytes: Long = 0L,
        val artworkCacheBytes: Long = 0L,
        val playbackCacheBytes: Long = 0L,
        val offlineDownloadsBytes: Long = 0L,
        val recordingsBytes: Long = 0L,
    )

    fun enrollBiometricKey(): Boolean = false
    fun deleteBiometricKey() {}

    fun recordSyncFeedbackEvent(completed: Boolean) {}

    fun redactDiagnosticText(raw: String): String {
        var out = StreamUrlResolver.redactSecretsForLog(
            PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(raw),
            SourceSecrets(),
        )
        for (rawSecret in StreamUrlResolver.activeConfiguredSecrets()) {
            val secret = rawSecret.trim()
            if (secret.length < 3) continue
            out = if (secret.length < 5) {
                Regex("(?<![A-Za-z0-9])${Regex.escape(secret)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
                    .replace(out, "[redacted]")
            } else {
                out.replace(secret, "[redacted]", ignoreCase = true)
            }
        }
        return out
    }

    fun formatRedactedPlaybackDiagnostics(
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
        redactor = ::redactDiagnosticText,
    )

    fun createSyncRepository(
        db: DialbirdDatabase,
        secretProvider: com.dialbird.app.data.config.SourceSecretProvider,
        httpClient: IptvHttpClient,
    ): SyncRepository = SyncRepository(db = db, secretProvider = secretProvider, httpClient = httpClient)

    fun createVodRepository(httpClient: IptvHttpClient): IptvVodRepository =
        IptvVodRepository(httpClient = httpClient)

    /**
     * The single platform seam for the bundled sports/markets config (regions, metros, leagues, teams, DMA
     * directory). Every platform that ships the JSON must override this with a raw-config provider and its app
     * version code as `seedVersion`; the provider-less default yields an empty bundle (reported once through
     * `onDecodeFailure`).
     */
    fun createSportsConfigLoader(prefs: com.dialbird.app.data.config.PreferencesStore): SportsConfigLoader =
        SportsConfigLoader(prefs = prefs, seedVersion = DialbirdBuildConstants.VERSION_CODE)

    fun onEnabledAppModulesChanged(modules: EnabledAppModules) {}
    /** P69: Allows cold-start bootstrap to persist module prefs/TV Home cleanup without duplicate PeriodicSyncWorker scheduling. */
    fun onEnabledAppModulesChanged(modules: EnabledAppModules, schedulePeriodicSync: Boolean) {
        onEnabledAppModulesChanged(modules)
    }

    /** Flushes any asynchronous local preference/stats persistence before store teardown. */
    fun flushPlatformStores() {}
}

class JvmStorePlatformHost : StorePlatformHost {
    override fun elapsedRealtimeMs(): Long = platformOsElapsedRealtimeMs()
    override fun bootCount(): Int = platformOsBootCount()
}
