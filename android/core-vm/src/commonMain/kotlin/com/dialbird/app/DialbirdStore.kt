package com.dialbird.app

import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModuleUpgradeSignals
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.store.BackupRestoreService
import com.dialbird.app.store.CatalogProjectionCoordinator
import com.dialbird.app.store.CompositeJobRegistry
import com.dialbird.app.store.DeepLinkCoordinator
import com.dialbird.app.store.EpgGuideCoordinator
import com.dialbird.app.store.HostLifecycleCoordinator
import com.dialbird.app.store.LanEditorCoordinator
import com.dialbird.app.store.ParentalSessionCoordinator
import com.dialbird.app.store.SettingsCoordinator
import com.dialbird.app.store.SinglePlaybackCoordinator
import com.dialbird.app.store.SlicedUiStateHolder
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.IptvVodController
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.LanOnboardingController
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.MultiViewHost
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProfileHost
import com.dialbird.app.vm.ProviderDiagnostics
import com.dialbird.app.vm.ProviderReliability
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.app.vm.SourceSyncHost
import com.dialbird.app.vm.SportsController
import com.dialbird.app.vm.SportsHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.UserSyncController
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.UxPersonalizationHost
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.core.CastBridge
import com.dialbird.app.vm.core.CastStoreOps
import com.dialbird.app.vm.core.DispatcharrChangeChecker
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.InMemorySecretStore
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.JvmDvrPlatform
import com.dialbird.app.vm.core.JvmJellyfinPlatform
import com.dialbird.app.vm.core.JvmLanPlatform
import com.dialbird.app.vm.core.JvmMultiViewPlatform
import com.dialbird.app.vm.core.JvmPlexPlatform
import com.dialbird.app.vm.core.JvmReminderAlarms
import com.dialbird.app.vm.core.JvmSourceSyncPlatform
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.LanHost
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LazyEspnFetcher
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.MultiViewPlatform
import com.dialbird.app.vm.core.MultiViewStore
import com.dialbird.app.vm.core.PlaybackEngineTilePlayback
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlaybackServiceHook
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.PlexSecretStore
import com.dialbird.app.vm.core.PreferencesSportsPrefs
import com.dialbird.app.vm.core.PreferencesSyncPrefs
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.RoomMultiViewStore
import com.dialbird.app.vm.core.RoomSportsTeamStore
import com.dialbird.app.vm.core.SmbDvrSecretStore
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.SportsPrefs
import com.dialbird.app.vm.core.SportsTeamStore
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.SyncPreferenceKeys
import com.dialbird.app.vm.core.SyncPrefs
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

object DialbirdStoreKeys {
    const val KEY_NAV_SECTION = "nav_section"
    const val KEY_SELECTED_BUCKET = "selected_bucket"
    const val KEY_DIRECTORY_SEARCH = "directory_search"
    const val KEY_PLAYER_CHANNEL_ID = "player_channel_id"
    const val KEY_MV_TILE_IDS = "mv_tile_ids"
    const val PREF_EXTERNAL_PLAYER_DISCLOSURE_ACK = "external_player_warning_ack"
    const val PLEX_SMB_FALLBACK_URL_HEADER = "X-Dialbird-Smb-Fallback-Url"
}

enum class CustomSeedBootstrapState {
    NONE_OR_DONE,
    FAILED,
}

data class CustomSeedBootstrapResult(
    val state: CustomSeedBootstrapState = CustomSeedBootstrapState.NONE_OR_DONE,
    val errorMessage: String? = null,
    val seedPresent: Boolean = false,
    val recoveryRequired: Boolean = false,
)

/**
 * Shared KMP application store facade over modular coordinators in `com.dialbird.app.store` and
 * domain controllers in `com.dialbird.app.vm`. Preserves the full public/SKIE API surface while
 * delegating catalog projection, EPG/search, playback pipelines, parental/session gating,
 * settings, backup/restore, host lifecycle, LAN editor, and deep-link handling.
 */
class DialbirdStore(
    val parentScope: CoroutineScope,
    val prefs: PreferencesStore = InMemoryPreferencesStore(),
    val parental: ParentalControls = ParentalControls(prefs),
    val secretStore: SourceSecretProvider = InMemorySecretStore(),
    val smbSecretStore: SmbDvrSecretStore = (secretStore as? SmbDvrSecretStore) ?: InMemorySecretStore(),
    val jellyfinSecretStore: JellyfinSecretStore = (secretStore as? JellyfinSecretStore) ?: InMemorySecretStore(),
    val dbProvider: () -> DialbirdDatabase,
    val playbackEngine: PlaybackEngine,
    val storePlatform: StorePlatformHost = JvmStorePlatformHost(),
    val playbackServiceHook: PlaybackServiceHook = PlaybackServiceHook.NoOp,
    val tvHomeHook: TvHomeHook = TvHomeHook.NoOp,
    val localeHost: LocaleHost = LocaleHost.Default,
    dvrPlatform: DvrPlatform? = null,
    jellyfinPlatform: JellyfinPlatform? = null,
    sourceSyncPlatform: SourceSyncPlatform? = null,
    syncPrefs: SyncPrefs? = null,
    tilePlayback: TilePlayback? = null,
    multiViewPlatform: MultiViewPlatform? = null,
    multiViewStore: MultiViewStore? = null,
    reminderAlarms: ReminderAlarms? = null,
    reminderStore: ReminderStore? = null,
    sportsPrefs: SportsPrefs? = null,
    sportsTeamStore: SportsTeamStore? = null,
    espnFetcher: EspnFetcher? = null,
    lanPlatform: LanPlatform? = null,
    val strings: Strings = KeyTokenStrings,
    val httpClient: IptvHttpClient = IptvHttpClient(),
    castBridgeFactory: (CastStoreOps) -> CastBridge = { CastBridge.NoOp },
    internal val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    internal val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    internal val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    dispatcharrChangeCheckerOverride: DispatcharrChangeChecker? = null,
    autoStartStartupLoads: Boolean = true,
    val tmdbSecretStore: TmdbSecretStore = (secretStore as? TmdbSecretStore) ?: InMemorySecretStore(),
    val userSyncSecretStore: UserSyncSecretStore = (secretStore as? UserSyncSecretStore) ?: InMemorySecretStore(),
    vodDownloadPlatform: VodDownloadPlatformHost? = null,
    userSyncTransport: WebDavSyncTransport = WebDavSyncTransport(httpClient),
    val plexSecretStore: PlexSecretStore = (secretStore as? PlexSecretStore) ?: InMemorySecretStore(),
    plexPlatform: PlexPlatform? = null,
    introDbClientOverride: IntroDbClient? = null,
    private val speedTestRunnerOverride: (suspend (String?, String?) -> SpeedTestHistoryEntry?)? = null,
    private val initialCustomSeedPresent: Boolean = false,
    private val runCustomSeedBootstrap: (suspend () -> CustomSeedBootstrapResult)? = null,
) {
    internal val db: DialbirdDatabase get() = dbProvider()
    internal val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    internal val configMutex = Mutex()
    internal val groupPrefMutex = Mutex()
    internal val channelPrefMutex = Mutex()
    internal val jobs = CompositeJobRegistry()

    private val circuitBreaker = FailoverCircuitBreaker()
    private val feedHealthStore = FeedHealthStore()
    private val reliability = ProviderReliability(storePlatform::elapsedRealtimeMs)
    internal val diagnostics = ProviderDiagnostics(
        parentScope, mainImmediate, ioDispatcher, secretStore, httpClient, reliability, storePlatform::elapsedRealtimeMs,
    )
    val providerHealth = reliability.snapshots

    internal val circuitBreakerInternal: FailoverCircuitBreaker get() = circuitBreaker
    internal val feedHealthStoreInternal: FeedHealthStore get() = feedHealthStore
    internal val reliabilityInternal: ProviderReliability get() = reliability
    internal val stringsInternal: Strings get() = strings
    internal val smbSecretStoreInternal: SmbDvrSecretStore get() = smbSecretStore
    internal val tmdbSecretStoreInternal: TmdbSecretStore get() = tmdbSecretStore
    internal val userSyncSecretStoreInternal: UserSyncSecretStore get() = userSyncSecretStore

    private val shortEpgXtreamClient by lazy { XtreamClient(httpClient) }
    internal val shortEpgXtreamClientInternal: XtreamClient get() = shortEpgXtreamClient

    private val sportsConfigLoader = storePlatform.createSportsConfigLoader(prefs)
    internal val syncRepository: SyncRepository by lazy {
        storePlatform.createSyncRepository(db, secretStore, httpClient)
    }

    private val _subtitleCues = MutableStateFlow<List<TextCue>>(emptyList())
    val subtitleCues: StateFlow<List<TextCue>> = _subtitleCues.asStateFlow()

    private val _sleepTimerEndsAtMs = MutableStateFlow<Long?>(null)
    val sleepTimerEndsAtMs: StateFlow<Long?> = _sleepTimerEndsAtMs.asStateFlow()

    private val _playbackActive = MutableStateFlow(false)
    val playbackActive: StateFlow<Boolean> = _playbackActive.asStateFlow()

    private val _playerPoolRevision = MutableStateFlow(0)
    val playerPoolRevision: StateFlow<Int> = _playerPoolRevision.asStateFlow()

    private val _upNextCountdownSecFlow = MutableStateFlow(0)
    val upNextCountdownSecFlow: StateFlow<Int> = _upNextCountdownSecFlow.asStateFlow()

    val toasts = ToastController(parentScope, mainImmediate = mainImmediate)
    val toastState: StateFlow<ToastState?> get() = toasts.state

    var activeTarget: ActivePlaybackTarget? = null
        internal set

    private val resolvedDvrPlatform: DvrPlatform = dvrPlatform ?: JvmDvrPlatform(prefs)

    internal val parentalSession = ParentalSessionCoordinator(this)

    internal val uiStateHolder: SlicedUiStateHolder = SlicedUiStateHolder(
        run {
            val isTv = storePlatform.isTvDevice()
            val savedCap = prefs.getInt("mv_decoder_cap", 2).coerceIn(1, 4)
            val onboardingDone = prefs.getBoolean("onboarding_completed", false)
            val modulesConfiguredPref = prefs.getBoolean("modules_configured", false)
            val initialModules = readStoredEnabledAppModules()
            val restoredSectionRaw = storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_NAV_SECTION)
                ?.let { saved -> NavSection.entries.firstOrNull { it.name == saved } }
                ?: if (modulesConfiguredPref && initialModules.isPlexOnly) NavSection.VOD_LIBRARY else NavSection.TV_GUIDE
            val restoredSection = if (modulesConfiguredPref) {
                resolveEnabledSection(restoredSectionRaw, initialModules, showOnDemandTab = initialModules.hasAnyVod)
            } else {
                restoredSectionRaw
            }
            val restoredBucket = storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_SELECTED_BUCKET)
            val restoredSearch = storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_DIRECTORY_SEARCH).orEmpty()
            val initialUx = UxPreferencesStore.readUxSettings(prefs)
            val initialWatchlist = if (autoStartStartupLoads) emptyList() else
                UxPreferencesStore.readVodWatchlist(prefs, profileId = UserProfileEntity.DEFAULT_ID)
            val initialFollowed = if (autoStartStartupLoads) emptyList() else
                UxPreferencesStore.readFollowedProgrammes(prefs, profileId = UserProfileEntity.DEFAULT_ID)
            val initialSpeedHistory = if (autoStartStartupLoads) emptyList() else UxPreferencesStore.readSpeedTestHistory(prefs)
            val pendingCustomSeed = initialCustomSeedPresent && runCustomSeedBootstrap != null
            MainUiState(
                parent = parental.rules(),
                activeSection = restoredSection,
                selectedBucket = restoredBucket,
                directorySearchQuery = restoredSearch,
                tvGuideGridMode = prefs.getBoolean("tv_guide_grid_mode", true),
                isTvDevice = isTv,
                supportsHandheldPip = storePlatform.supportsHandheldPip(),
                onboardingCompleted = onboardingDone,
                showOnboardingOverlay = !onboardingDone || pendingCustomSeed,
                customSeedImportPending = pendingCustomSeed,
                customSeedImportError = null,
                onboardingCanDismiss = onboardingDone,
                selectedRegions = prefs.getStringSet("selected_regions", emptySet()).orEmpty().toSet(),
                selectedMetros = prefs.getStringSet("selected_metros", emptySet()).orEmpty().toSet(),
                enabledLeagues = prefs.getStringSet("enabled_leagues", emptySet()).orEmpty().toSet(),
                useDeviceLocalTimezone = prefs.getBoolean("use_device_local_timezone", true),
                manualTimezoneId = prefs.getString("manual_timezone_id", "").orEmpty(),
                use24HourTime = prefs.getBoolean("use_24h_time", false),
                autoResumeLastChannel = prefs.getBoolean("auto_resume_last_channel", false),
                defaultUserAgent = UserAgentPresets.normalizeUpgradedUserAgent(
                    prefs.getString("default_user_agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                        ?: StreamUrlResolver.DEFAULT_USER_AGENT,
                ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT },
                multiViewDecoderCap = savedCap,
                bgSyncEnabled = prefs.getBoolean(SyncPreferenceKeys.PREF_BG_SYNC_ENABLED, true),
                bgSyncScope = BackgroundSyncScope.fromString(prefs.getString(SyncPreferenceKeys.PREF_BG_SYNC_SCOPE, null)),
                syncOnLaunch = prefs.getBoolean("sync_on_launch", true),
                syncOnMetered = prefs.getBoolean("sync_on_metered", false),
                epgRefreshIntervalHours = BackgroundSyncPolicy.clampIntervalHours(prefs.getInt("epg_refresh_hours", 12)),
                startupCatalogCacheEnabled = prefs.getBoolean(StartupCatalogCache.PREF_ENABLED, true),
                showUnhealthyFeeds = prefs.getBoolean("show_unhealthy_feeds", true),
                afrMode = AfrMode.fromString(prefs.getString("afr_mode", AfrMode.SEAMLESS_ONLY.name)),
                afrSwitchDelayMs = prefs.getInt("afr_switch_delay_ms", 0).coerceIn(0, 3000),
                liveBufferProfile = LiveBufferProfile.fromString(prefs.getString("live_buffer_profile", LiveBufferProfile.NORMAL.name)),
                audioOutputMode = AudioOutputMode.fromString(prefs.getString("audio_output_mode", AudioOutputMode.AUTO.name)),
                videoDecoderMode = VideoDecoderMode.fromString(prefs.getString("video_decoder_mode", VideoDecoderMode.HARDWARE.name)),
                abrPolicy = AbrPolicy.fromString(prefs.getString("abr_policy", AbrPolicy.AUTO_ABR.name)),
                tunneledPlayback = prefs.getBoolean("tunneled_playback", false),
                audioSyncOffsetMs = prefs.getInt("audio_sync_offset_ms", 0).coerceIn(-1000, 1000),
                stereoDownmix = prefs.getBoolean("stereo_downmix", false),
                previewInGuide = prefs.getBoolean("preview_in_guide", false),
                showCornerClock = prefs.getBoolean("show_corner_clock", false),
                invertChannelUpDown = prefs.getBoolean("invert_ch_up_down", false),
                themeMode = AppThemeMode.fromPref(prefs.getString("theme_mode", null), isTvDefault = isTv),
                themeLightStartMin = prefs.getInt("theme_light_start_min", 7 * 60).coerceIn(0, 1439),
                themeDarkStartMin = prefs.getInt("theme_dark_start_min", 20 * 60).coerceIn(0, 1439),
                lastChannelId = null,
                appLanguageTag = localeHost.readEffectiveLanguageTag(),
                dvrSafTreeUri = resolvedDvrPlatform.readConfiguredSafTreeUri(),
                dvrPrePaddingMin = DvrPaddingPolicy.clampPre(prefs.getInt("dvr_pre_padding_min", 0)),
                dvrPostPaddingMin = DvrPaddingPolicy.clampPost(prefs.getInt("dvr_post_padding_min", 15)),
                liveTimeshiftSec = LiveTimeshiftPolicy.clamp(prefs.getInt("live_timeshift_sec", 0)),
                remoteKeyBindings = readStoredRemoteKeyBindings(),
                captionStyle = readStoredCaptionStyle(),
                tvPipEnabled = prefs.getBoolean("tv_pip_enabled", false),
                bgAudioEnabled = prefs.getBoolean("bg_audio_enabled", false),
                biometricParentalEnabled = prefs.getBoolean("biometric_parental_enabled", false),
                parentalIdleRelockMinutes = ParentalIdleRelockPolicy.clamp(
                    prefs.getInt(ParentalIdleRelockPolicy.PREF_KEY, ParentalIdleRelockPolicy.DEFAULT_MINUTES),
                ),
                commercialSkipMode = CommercialSkipMode.fromString(prefs.getString("commercial_skip_mode", CommercialSkipMode.PROMPT.name)),
                commercialJumpSec = CommercialSkipPolicy.clampJumpSec(prefs.getInt("commercial_jump_sec", CommercialSkipPolicy.DEFAULT_JUMP_SEC)),
                strictHttpsCredentials = storePlatform.hydrateStrictHttpsPref(),
                allowedCountries = CountryChannelFilter.normalizeAllowedSet(
                    prefs.getStringSet("allowed_countries", emptySet()).orEmpty(),
                ),
                countryFilterIncludeUntagged = prefs.getBoolean("country_filter_include_untagged", true),
                countryFilterMode = CountryFilterMode.fromString(
                    prefs.getString("country_filter_mode", CountryFilterMode.INCLUDE_ONLY.name),
                ),
                titleOptimizerEnabled = prefs.getBoolean("title_optimizer_enabled", false),
                titleOptimizerStripCountryPrefixes = prefs.getBoolean("title_optimizer_strip_country", true),
                titleOptimizerWords = readStoredTitleOptimizerWords(),
                iptvVodEnabled = prefs.getBoolean("iptv_vod_enabled", false),
                multiViewSmartScaling = prefs.getBoolean("mv_smart_scaling", true),
                sourceCatchupOffsets = readStoredSourceCatchupOffsets(),
                scoreAlertsEnabled = prefs.getBoolean("score_alerts_enabled", false),
                scoreAlertsSpoilerSafe = prefs.getBoolean("score_alerts_spoiler_safe", false),
                autoPreviewInGuide = prefs.getBoolean("auto_preview_in_guide", false),
                afrScope = AfrScope.fromString(prefs.getString("afr_scope", AfrScope.ALL.name)),
                broadcastLoudnessMode = BroadcastLoudnessMode.fromString(
                    prefs.getString("broadcast_loudness_mode", BroadcastLoudnessMode.OFF.name),
                ),
                autoPlayNextEpisode = prefs.getBoolean("auto_play_next_episode", true),
                preferredVodAudioLang = VodTrackMatcher.normalizeLanguageCode(prefs.getString("preferred_vod_audio_lang", "")),
                preferredVodSubtitleLang = VodTrackMatcher.normalizeLanguageCode(prefs.getString("preferred_vod_subtitle_lang", "")),
                audioGainPercent = PlaybackConstants.clampAudioGainPercent(
                    prefs.getInt("audio_gain_percent", PlaybackConstants.MIN_AUDIO_GAIN_PERCENT),
                ),
                playbackEnginePreference = PlaybackEnginePreference.fromString(
                    prefs.getString("playback_engine_preference", PlaybackEnginePreference.AUTO.name),
                ),
                enabledModules = initialModules,
                modulesConfigured = modulesConfiguredPref,
                doviProfile7Mode = DoviProfile7Mode.fromString(
                    prefs.getString("dovi_profile7_mode", DoviProfile7Mode.CONVERT_TO_8_1.name),
                ),
                pgsHdrBrightnessPercent = prefs.getInt("pgs_hdr_brightness_percent", 70)
                    .coerceIn(PlayerEngineConfig.MIN_PGS_HDR_BRIGHTNESS_PERCENT, PlayerEngineConfig.MAX_PGS_HDR_BRIGHTNESS_PERCENT),
                useLibassForAss = prefs.getBoolean("use_libass_for_ass", true),
                forceTrueHdPassthrough = prefs.getBoolean("force_truehd_passthrough", false),
                plexAudioPassthroughCodecs = readStoredPlexPassthroughCodecs(),
                plexSubtitlePolicy = PlexSubtitlePolicy.fromString(
                    prefs.getString("plex_subtitle_policy", PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN.name),
                ),
                showFormatBadges = initialUx.showFormatBadges,
                subUseMargins = initialUx.subUseMargins,
                simpleTvMode = initialUx.simpleTvMode,
                rewindOnResumeSec = initialUx.rewindOnResumeSec,
                watchedThresholdPercent = initialUx.watchedThresholdPercent,
                dohEnabled = initialUx.dohEnabled,
                dohProvider = DohProvider.fromId(initialUx.dohProvider),
                vodWatchlist = initialWatchlist,
                followedProgrammes = initialFollowed,
                introDbEnabled = prefs.getBoolean("introdb_enabled", false),
                jellyfinSkipMode = prefs.getString("jellyfin_skip_mode", null)?.let { raw ->
                    JellyfinSkipSegmentMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                } ?: JellyfinSkipSegmentMode.PROMPT,
                speedTest = SpeedTestUiState(
                    lastResult = initialSpeedHistory.firstOrNull(),
                    history = initialSpeedHistory,
                ),
            ).let { initialState ->
                initialState.copy(vodWatchlist = parentalSession.filterVodWatchlistForState(initialWatchlist, initialState))
            }
        },
    )

    /** Exposed for instrumentation reflection compatibility via `MainViewModel._uiState`. */
    val mutableUiState: MutableStateFlow<MainUiState> get() = uiStateHolder.raw
    val uiState: StateFlow<MainUiState> = uiStateHolder.uiState

    /** Focused domain-sliced UI StateFlows (`P2-02`) backed by [SlicedUiStateHolder]. */
    val catalogState: StateFlow<CatalogUiState> = uiStateHolder.catalogState
    val playbackState: StateFlow<PlaybackUiState> = uiStateHolder.playbackState
    val epgState: StateFlow<EpgUiState> = uiStateHolder.epgState
    val vodHubState: StateFlow<VodHubUiState> = uiStateHolder.vodHubState
    val securityProfileState: StateFlow<SecurityProfileUiState> = uiStateHolder.securityProfileState
    val settingsState: StateFlow<SettingsUiState> = uiStateHolder.settingsState
    val diagnosticsState: StateFlow<DiagnosticsUiState> = uiStateHolder.diagnosticsState

    val uiStateAccess: UiStateAccess = object : UiStateAccess {
        override val value: MainUiState get() = uiStateHolder.value
        override fun update(transform: (MainUiState) -> MainUiState) = uiStateHolder.update(transform)
    }

    internal val hostLifecycle = HostLifecycleCoordinator(
        store = this,
        initialSeedBootstrapGateComplete = runCustomSeedBootstrap == null,
    )
    // H37: Defer cold-start Plex deep links until startup profile & Plex state hydration complete.
    @kotlin.concurrent.Volatile
    internal var startupStateHydrated: Boolean = !autoStartStartupLoads
    val isHostForeground: Boolean get() = hostLifecycle.isHostForeground
    val isBackgroundInitActive: Boolean get() = jobs.isActive(HostLifecycleCoordinator.JOB_BACKGROUND_INIT)

    internal val settings = SettingsCoordinator(this)
    internal val catalogProjection = CatalogProjectionCoordinator(this)
    internal val epgGuide = EpgGuideCoordinator(this)
    internal val deepLinks = DeepLinkCoordinator(this)
    internal val lanEditor = LanEditorCoordinator(this)
    internal val backupRestore = BackupRestoreService(this)
    internal val singlePlayback = SinglePlaybackCoordinator(this)

    val savedGuideSearches: SavedGuideSearches get() = epgGuide.savedGuideSearches

    internal val resolvedSourceSyncPlatform: SourceSyncPlatform = sourceSyncPlatform ?: JvmSourceSyncPlatform(
        playbackActiveProvider = { _playbackActive.value },
        runningRecordingsProvider = { uiStateHolder.value.recordings.any { it.status == Recording.ACTIVE } },
    )
    private val resolvedSyncPrefs: SyncPrefs = syncPrefs ?: PreferencesSyncPrefs(prefs)
    private val resolvedTilePlayback: TilePlayback = tilePlayback
        ?: PlaybackEngineTilePlayback(playbackEngine, parentScope, mainImmediate)
    internal val resolvedTilePlaybackInternal: TilePlayback get() = resolvedTilePlayback
    private val resolvedMultiViewPlatform: MultiViewPlatform = multiViewPlatform
        ?: JvmMultiViewPlatform(prefs, storePlatform, playbackEngine)
    private val resolvedMultiViewStore: MultiViewStore = multiViewStore ?: RoomMultiViewStore(dbProvider)
    private val resolvedJellyfinPlatform: JellyfinPlatform = jellyfinPlatform ?: JvmJellyfinPlatform(storePlatform)
    internal val resolvedJellyfinPlatformInternal: JellyfinPlatform get() = resolvedJellyfinPlatform
    internal val resolvedPlexPlatform: PlexPlatform = plexPlatform ?: JvmPlexPlatform(storePlatform)
    private val resolvedReminderAlarms: ReminderAlarms = reminderAlarms ?: JvmReminderAlarms(parental)
    private val resolvedReminderStore: ReminderStore = reminderStore ?: LazyRoomReminderStore(dbProvider)
    private val resolvedSportsPrefs: SportsPrefs = sportsPrefs ?: PreferencesSportsPrefs(prefs)
    private val resolvedSportsTeamStore: SportsTeamStore = sportsTeamStore ?: RoomSportsTeamStore(dbProvider, sportsConfigLoader)
    private val resolvedEspnFetcher: EspnFetcher = espnFetcher ?: LazyEspnFetcher { EspnClient(httpClient) }
    private val resolvedLanPlatform: LanPlatform = lanPlatform ?: JvmLanPlatform(localeHost)
    private val resolvedVodDownloadPlatform: VodDownloadPlatformHost = vodDownloadPlatform ?: VodDownloadPlatformHost.NoOp

    internal fun slotState0Internal(): PlayerSlotState? = playbackEngine.slots.value[0]
    internal fun slot0HandleInternal(): PlayerSlotHandle = playbackEngine.acquireSlot(0)
    internal fun setPlaybackActiveInternal(active: Boolean) { _playbackActive.value = active }
    internal fun bumpPlayerPoolRevisionInternal() { _playerPoolRevision.update { it + 1 } }
    internal fun setSubtitleCuesInternal(cues: List<TextCue>) { _subtitleCues.value = cues }
    internal fun clearSubtitleCuesInternal() { _subtitleCues.value = emptyList() }
    internal fun setSleepTimerEndsAtMsInternal(endsAtMs: Long?) { _sleepTimerEndsAtMs.value = endsAtMs }
    internal fun setUpNextCountdownSecInternal(sec: Int) { _upNextCountdownSecFlow.value = sec }
    internal fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
    internal fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String = strings.quantity(key, count, *args)
    internal fun refreshActiveConfiguredSecretsInternal() {
        dvr.invalidateDispatcharrCredentialCache()
        sync.refreshActiveConfiguredSecrets()
    }
    internal fun rehydratePendingCastTargetIfNeededInternal() = castBridge.rehydratePendingCastTargetIfNeeded()
    internal fun cancelPendingPlexDownloadResolveJobsInternal() =
        singlePlayback.mediaPipelines.cancelPendingPlexDownloadResolveJobs()

    // ==================== DOMAIN CONTROLLERS ====================

    val uxPersonalization: UxPersonalizationAndDiagnosticsController = UxPersonalizationAndDiagnosticsController(
        parent = parentScope,
        ui = uiStateAccess,
        prefs = prefs,
        dbProvider = dbProvider,
        secretStore = secretStore,
        tmdbSecretStore = tmdbSecretStore,
        httpClient = httpClient,
        host = object : UxPersonalizationHost {
            override val activeTarget: ActivePlaybackTarget? get() = this@DialbirdStore.activeTarget
            override fun isHostForeground(): Boolean = isHostForeground
            override fun allowsChannelWithPrefs(
                channel: ChannelEntity,
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ): Boolean = this@DialbirdStore.allowsChannelWithPrefs(channel, rules, channelPrefs)
            override fun compileChannelPredicate(
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ): (ChannelEntity) -> Boolean = parentalSession.compileChannelPredicate(rules, channelPrefs)
            override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String =
                this@DialbirdStore.resolveDisplayChannelTitle(channel, state)
            override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
                this@DialbirdStore.resolveAuthoritativeChannel(channel)
            override suspend fun scheduleFollowedProgrammeRecording(
                channel: ChannelEntity,
                title: String,
                startEpochSec: Long,
                endEpochSec: Long,
            ): Boolean = dvr.scheduleFollowedProgrammeRecording(channel, title, startEpochSec, endEpochSec)
            override suspend fun scheduleFollowedProgrammeRecording(
                channel: ChannelEntity,
                title: String,
                startEpochSec: Long,
                endEpochSec: Long,
                existingRecordings: List<Recording>?,
            ): Boolean = dvr.scheduleFollowedProgrammeRecordingWithExisting(
                channel = channel,
                title = title,
                startEpochSec = startEpochSec,
                endEpochSec = endEpochSec,
                existingRecordings = existingRecordings,
            )
            override fun canAccessRecording(recording: Recording): Boolean = dvr.canAccessRecording(recording)
            override fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String =
                this@DialbirdStore.resolveVodCategoryName(item, state)
            override fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String =
                this@DialbirdStore.resolveJellyfinViewName(item, state)
            override fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean) =
                this@DialbirdStore.openPlexPlayback(item, startOver = startOver)
            override fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean) =
                this@DialbirdStore.openJellyfinPlayback(item, startOver = startOver)
            override fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean) =
                this@DialbirdStore.openContinueWatchingItem(item, startOver = startOver)
            override fun captureCurrentDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? =
                this@DialbirdStore.captureCurrentDiagnostics(slotIndex)
            override fun getVodCaptionOffsetMs(scopeKey: String): Int? =
                storePlatform.getVodCaptionOffsetMs(scopeKey)
            override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) =
                storePlatform.saveVodCaptionOffsetMs(scopeKey, offsetMs)
            override fun updateCaptionOffsetMs(offsetMs: Long) =
                playbackEngine.updateCaptionOffsetMs(offsetMs)
            override fun activeVodCaptionScopeKey(): String? =
                singlePlayback.activeVodTrackScopeKey()
                    ?: singlePlayback.activeOfflineDownload?.let { "offline_vod:${it.downloadId}" }
            override fun readGlobalCaptionStyle(): CaptionStylePrefs = readStoredCaptionStyle()
        },
        toasts = toasts,
        strings = strings,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        nowMs = storePlatform::currentTimeMs,
        elapsedMs = storePlatform::elapsedRealtimeMs,
        introDbClientOverride = introDbClientOverride,
        speedTestRunnerOverride = speedTestRunnerOverride,
    )
    val channelDiagnostics30sFlow: StateFlow<ChannelDiagnostics30sState>
        get() = uxPersonalization.channelDiagnostics30sFlow

    val userSync: UserSyncController = UserSyncController(
        strings = strings,
        deleteDownloadFile = resolvedVodDownloadPlatform::deleteLocalFile,
        parent = parentScope,
        ui = uiStateAccess,
        dbProvider = dbProvider,
        prefs = prefs,
        secretProvider = secretStore,
        userSyncSecretStore = userSyncSecretStore,
        smbSecretStore = smbSecretStore,
        toasts = toasts,
        httpClient = httpClient,
        webDavTransport = userSyncTransport,
        onSyncApplied = {
            profileController.reloadProfiles()
            catalogProjection.reloadProfileScopedState(uiState.value.activeProfile.id)
            reloadUxAndProfilePrefs(uiState.value.activeProfile.id)
            applyUserSyncModuleInference()
        },
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
    )

    val profileController: ProfileController = ProfileController(
        strings = strings,
        parent = parentScope,
        ui = uiStateAccess,
        prefs = prefs,
        parental = parental,
        dbProvider = dbProvider,
        host = object : ProfileHost {
            override suspend fun onBeforeProfileSwitchCommitted(previous: UserProfileEntity, next: UserProfileEntity) {
                withContext(mainImmediate) {
                    // P1-30: Stop LAN onboarding server when switching into Kids or locked profile.
                    if (next.isKidsProfile || next.id == ProfileController.LOCKED_PROFILE_ID) {
                        lan.stopLanOnboarding()
                    }
                    // H04: Switching into a Kids profile must relock any unlocked Parental Controls session.
                    if (next.isKidsProfile && uiStateHolder.value.parent.unlocked) {
                        parentalSession.parentSession++
                        uiStateHolder.update { it.copy(parent = parental.rules(unlocked = false)) }
                    }
                    // VP2-05: Clear profile-scoped projection caches before activeProfile publishes.
                    uxPersonalization.cancelFollowedEvaluation()
                    catalogProjection.enabledChannelsById = emptyMap()
                    catalogProjection.manualFeedGroups = emptyMap()
                    singlePlayback.previousPlayedChannelId = null
                    castBridge.cancelPendingCastLoad()
                    val outgoingCastTarget = castBridge.activeCastTarget
                    if (activeTarget != null ||
                        singlePlayback.activeOfflineDownload != null ||
                        uiStateHolder.value.singlePlayer.isSinglePlayerOpen
                    ) {
                        closeSinglePlayer(resumeGuidePreview = false)
                    }
                    stopGuidePreview()
                    // A profile change can dismiss the picker before the new catalog is ready.
                    // Stop prohibited live pictures before publishing the incoming identity.
                    val outgoing = uiStateHolder.value
                    val containsBlockedTile = outgoing.multiView.tileChannels.any { channel ->
                        !allowsChannelWithPrefs(channel, outgoing.parent, outgoing.channelPrefs, next)
                    }
                    if (containsBlockedTile) releaseMultiViewPlayers()
                    if (outgoingCastTarget != null) {
                        castBridge.persistNonLiveProgress(includeJellyfin = true)
                        if (outgoingCastTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                            outgoingCastTarget is ActivePlaybackTarget.PlexItemTarget ||
                            !parentalSession.isTargetAllowedByRules(
                                outgoingCastTarget,
                                uiStateHolder.value.parent,
                                uiStateHolder.value.channelPrefs,
                                next,
                            )
                        ) {
                            castBridge.stopCastPlaybackIfMatches { true }
                            singlePlayback.activeCastOwnerProfileId = null
                        }
                    }
                }
                singlePlayback.awaitPendingWatchProgressWrites()
            }

            override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) {
                if (uiStateHolder.value.activeProfile != next) return
                uxPersonalization.cancelFollowedEvaluation()
                epgGuide.epgIndexGen.incrementAndGet()
                jobs.cancel(ParentalSessionCoordinator.JOB_EPG_RELOAD)
                jobs.cancel(ParentalSessionCoordinator.JOB_SEARCH)
                cancelPendingPlexDownloadResolveJobsInternal()
                catalogProjection.reloadProfileScopedState(next.id)
                if (uiStateHolder.value.activeProfile != next) return
                reloadUxAndProfilePrefs(next.id)
                val active = activeTarget
                val curOffline = singlePlayback.activeOfflineDownload
                val curSt = uiStateHolder.value
                val effRules = ParentalGate.effectiveRules(curSt.parent, next)
                val activeAllowed = parentalSession.isTargetAllowedByRules(active, curSt.parent, curSt.channelPrefs, next)
                val offlineAllowed = curOffline == null || canAccessOfflineDownload(curOffline, curSt.copy(activeProfile = next))
                if (!activeAllowed || !offlineAllowed) {
                    withContext(mainImmediate) { closeSinglePlayer() }
                }
                val previewId = curSt.guidePreviewChannelId
                if (previewId != null && !parentalSession.allowsChannelIdWithPrefs(previewId, effRules, curSt.channelPrefs, next)) {
                    withContext(mainImmediate) { stopGuidePreview() }
                }
                if (curSt.multiView.tileChannels.any { !allowsChannelWithPrefs(it, effRules, curSt.channelPrefs, next) }) {
                    withContext(mainImmediate) { releaseMultiViewPlayers() }
                }
                castBridge.stopCastPlaybackIfMatches { castTarget ->
                    !parentalSession.isTargetAllowedByRules(castTarget, curSt.parent, curSt.channelPrefs, next)
                }
                if (next.isKidsProfile || !next.allowedGroupsJson.isNullOrBlank() || !next.countryFilterJson.isNullOrBlank()) {
                    sync.clearStartupCacheSilently()
                } else if (previous.id == ProfileController.LOCKED_PROFILE_ID && uiStateHolder.value.enabledModules.iptvLive) {
                    catalogProjection.launchStartupCatalogCacheLoad()
                }
                vod.clearRepoCacheForRestriction()
                jellyfin.invalidateBrowseForRestriction()
                val lockVod = effRules.restricted && effRules.lockReplays
                val rawRecs = catalogProjection.rawRecordings
                val rawDls = catalogProjection.rawVodDownloads
                val rawReps = catalogProjection.rawReplays
                val watchlistRaw = UxPreferencesStore.readVodWatchlist(prefs, profileId = next.id)
                withContext(mainImmediate) {
                    uiStateHolder.update { cur ->
                        if (cur.activeProfile != next) return@update cur
                        val filteredRecs = parentalSession.filterRecordingsForState(rawRecs, cur)
                        val filteredDls = rawDls.filter { canAccessOfflineDownload(it, cur.copy(activeProfile = next)) }
                        val filteredWatchlist = parentalSession.filterVodWatchlistForState(watchlistRaw, cur.copy(activeProfile = next))
                        val filteredDispatcharr = dvr.visibleDispatcharrRecordings(cur.copy(activeProfile = next))
                        val filteredReplays = when {
                            lockVod -> emptyList()
                            else -> rawReps.filter {
                                ParentalGate.allowsVodCategory(it.categoryName, effRules) &&
                                    ProfileController.allowsVodCategory(it.categoryName, next)
                            }
                        }
                        val nextJellyfin = if (lockVod) {
                            cur.jellyfin.copy(
                                views = emptyList(),
                                selectedViewId = null,
                                resumeItems = emptyList(),
                                nextUpItems = emptyList(),
                                latestItems = emptyList(),
                                browseItems = emptyList(),
                                browseTotalCount = 0,
                                searchQuery = "",
                                selectedDetailItem = null,
                                detailSeasons = emptyList(),
                                selectedSeasonId = null,
                                detailEpisodes = emptyList(),
                                sessionRevision = cur.jellyfin.sessionRevision + 1,
                            )
                        } else {
                            // P0-04: Fail closed on multi-view / restricted Jellyfin caches so
                            // cross-library items from another profile can never survive a switch.
                            val allowedViews = cur.jellyfin.views.filter {
                                ParentalGate.allowsVodCategory(it.name, effRules) &&
                                    ProfileController.allowsVodCategory(it.name, next)
                            }
                            val keptViewId = cur.jellyfin.selectedViewId?.takeIf { sel ->
                                allowedViews.any { it.id == sel }
                            }
                            val restrictedOrPartialViews = effRules.restricted || next.isKidsProfile ||
                                !next.allowedGroupsJson.isNullOrBlank() ||
                                allowedViews.size < cur.jellyfin.views.size
                            val failClosedMultiView = cur.jellyfin.views.size > 1 && restrictedOrPartialViews
                            if (failClosedMultiView) {
                                cur.jellyfin.copy(
                                    views = allowedViews,
                                    selectedViewId = keptViewId,
                                    resumeItems = emptyList(),
                                    nextUpItems = emptyList(),
                                    latestItems = emptyList(),
                                    browseItems = emptyList(),
                                    browseTotalCount = 0,
                                    searchQuery = "",
                                    selectedDetailItem = null,
                                    detailSeasons = emptyList(),
                                    selectedSeasonId = null,
                                    detailEpisodes = emptyList(),
                                    sessionRevision = cur.jellyfin.sessionRevision + 1,
                                )
                            } else {
                                fun allowsCachedJfItem(item: JellyfinItem, fallbackView: String = ""): Boolean {
                                    val view = item.libraryViewName.ifBlank { fallbackView }
                                    if (restrictedOrPartialViews && view.isBlank()) return false
                                    return ParentalGate.allowsVodCategory(view, effRules, contentRating = item.officialRating) &&
                                        ProfileController.allowsVodCategory(view, next)
                                }
                                val keptJfDetail = cur.jellyfin.selectedDetailItem?.takeIf { allowsCachedJfItem(it) }
                                cur.jellyfin.copy(
                                    views = allowedViews,
                                    selectedViewId = keptViewId,
                                    resumeItems = cur.jellyfin.resumeItems.filter { allowsCachedJfItem(it) },
                                    nextUpItems = cur.jellyfin.nextUpItems.filter { allowsCachedJfItem(it) },
                                    latestItems = cur.jellyfin.latestItems.filter { allowsCachedJfItem(it) },
                                    browseItems = cur.jellyfin.browseItems.filter { allowsCachedJfItem(it) },
                                    selectedDetailItem = keptJfDetail,
                                    detailSeasons = if (keptJfDetail == null) emptyList() else cur.jellyfin.detailSeasons,
                                    selectedSeasonId = if (keptJfDetail == null) null else cur.jellyfin.selectedSeasonId,
                                    detailEpisodes = if (keptJfDetail == null) emptyList() else cur.jellyfin.detailEpisodes.filter { ep ->
                                        val view = ep.libraryViewName.ifBlank { keptJfDetail.libraryViewName }
                                        if (restrictedOrPartialViews && view.isBlank()) {
                                            false
                                        } else {
                                            ParentalGate.allowsVodCategory(
                                                view,
                                                effRules,
                                                contentRating = ParentalGate.effectiveItemRating(ep.officialRating, keptJfDetail.officialRating),
                                            ) && ProfileController.allowsVodCategory(view, next)
                                        }
                                    },
                                )
                            }
                        }
                        val projected = cur.copy(
                            recordings = filteredRecs,
                            vodDownloads = filteredDls,
                            vodWatchlist = filteredWatchlist,
                            dispatcharrRecordings = filteredDispatcharr,
                            sportsReplays = filteredReplays,
                            epgSearchResults = emptyList(),
                            ftsSearchChannelIds = null,
                            iptvVod = if (lockVod) {
                                IptvVodUiState()
                            } else {
                                val allowedCats = cur.iptvVod.categories.filter {
                                    ParentalGate.allowsVodCategory(it.name, effRules) &&
                                        ProfileController.allowsVodCategory(it.name, next)
                                }
                                val keptCatId = cur.iptvVod.selectedCategoryId?.takeIf { sel ->
                                    allowedCats.any { it.id == sel }
                                }
                                val keptDetail = cur.iptvVod.selectedDetail?.takeIf {
                                    ParentalGate.allowsVodCategory(it.item.categoryName, effRules, contentRating = it.item.rating) &&
                                        ProfileController.allowsVodCategory(it.item.categoryName, next)
                                }
                                cur.iptvVod.copy(
                                    categories = allowedCats,
                                    selectedCategoryId = keptCatId,
                                    items = cur.iptvVod.items.filter {
                                        ParentalGate.allowsVodCategory(it.categoryName, effRules, contentRating = it.rating) &&
                                            ProfileController.allowsVodCategory(it.categoryName, next)
                                    },
                                    selectedDetail = keptDetail,
                                    isLoadingDetail = if (keptDetail == null) false else cur.iptvVod.isLoadingDetail,
                                )
                            },
                            jellyfin = nextJellyfin,
                        )
                        catalogProjection.projectWatchProgress(projected, catalogProjection.rawContinueWatching)
                    }
                }
                if (uiStateHolder.value.activeProfile != next) return
                if (curSt.enabledModules.plex) {
                    plexController.onAppProfileSwitched(next)
                    vodDownloadController.refreshPlexSmartRules(next.id)
                }
                if (curSt.enabledModules.iptvLive) {
                    val rawAll = catalogProjection.latestRawEnabledChannels.get()
                    if (rawAll.isNotEmpty()) {
                        catalogProjection.projectCatalogOffMain(
                            sources = curSt.sources,
                            rawAllEnabled = rawAll,
                            recomputeConnectionBudget = false,
                            rebuildEpgAndSports = true,
                            triggerPostLoadActions = false,
                        )
                    } else if (curSt.hasLoadedCatalog && curSt.sources.isNotEmpty()) {
                        // The startup cache contains only the previous profile's projection.
                        catalogProjection.reloadCatalogFromDb()
                    }
                }
            }

            override fun onProfileMutated(profileId: String, deleted: Boolean) {
                if (deleted) jobs.launchTracked(parentScope, ioDispatcher) {
                    catalogProjection.channelGroupingMutex.withLock { ChannelGrouping.EMPTY.save(prefs, profileId) }
                }
                userSync.recordProfileChange(profileId, deleted)
            }

            override suspend fun onPurgeProfileDownloads(profileId: String) {
                vodDownloadController.deleteAllForProfile(profileId)
            }
        },
        toasts = toasts,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        nowMs = storePlatform::currentTimeMs,
        defaultDispatcher = defaultDispatcher,
        elapsedMs = storePlatform::elapsedRealtimeMs,
        bootCount = storePlatform::bootCount,
    )

    val playbackHost: PlaybackHost = object : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? get() = this@DialbirdStore.activeTarget
        override fun isSinglePlayerOpen(): Boolean = uiStateHolder.value.singlePlayer.isSinglePlayerOpen
        override fun closeSinglePlayer() = this@DialbirdStore.closeSinglePlayer()
        override fun stopGuidePreviewIfMatches(predicate: (ChannelEntity?) -> Boolean) =
            singlePlayback.stopGuidePreviewIfMatchesInternal(predicate)
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) {
            this@DialbirdStore.openChannelInSinglePlayer(channel, gameId = gameId)
        }
        override fun slot0PositionMs(): Long? =
            if (playbackEngine.hasSlot(0)) slot0HandleInternal().currentPositionMs() else null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
            castBridge.stopCastPlaybackIfMatches(predicate)
    }

    val vodDownloadController: VodDownloadController = VodDownloadController(
        strings = strings,
        parent = parentScope,
        ui = uiStateAccess,
        dbProvider = dbProvider,
        secretStore = secretStore,
        httpClient = httpClient,
        platform = resolvedVodDownloadPlatform,
        toasts = toasts,
        playback = playbackHost,
        openOfflineFile = { entity -> singlePlayback.mediaPipelines.openOfflineDownloadInPlayer(entity) },
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        plexConfigProvider = { plexSecretStore.getPlexConfig() },
        plexRouteProvider = { plexController.currentEndpoint?.let { it.baseUrl to it.tier } },
        filterAccessibleDownloads = { rows, st -> rows.filter { canAccessOfflineDownload(it, st) } },
        onRawDownloadsRefreshed = { rows ->
            catalogProjection.rawVodDownloads = rows
            catalogProjection.hasLoadedVodDownloads = true
        },
    )

    val reminders = ReminderController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : ReminderHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override fun isSavedRecordingOpen(): Boolean = hostLifecycle.savedRecordingOpen
            override fun enabledChannel(channelId: String): ChannelEntity? = catalogProjection.enabledChannelsById[channelId]
            override fun hasEnabledChannel(channelId: String): Boolean = catalogProjection.enabledChannelsById.containsKey(channelId)
            override fun allowsChannelId(channelId: String): Boolean = parentalSession.allowsChannelIdWithPrefs(channelId)
            override fun tune(channel: ChannelEntity, gameId: String?) {
                openChannelInSinglePlayer(channel, gameId = gameId)
            }
            override fun isHostWindowHidden(): Boolean = hostLifecycle.hostWindowHidden
        },
        store = resolvedReminderStore,
        alarms = resolvedReminderAlarms,
        toasts = toasts,
        strings = strings,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        nowMs = storePlatform::currentTimeMs,
    )
    val reminderCountdown: StateFlow<Int?> get() = reminders.countdown

    val dvr = DvrController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : DvrHost {
            override fun openSettings() = selectSection(NavSection.SETTINGS)
            override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
            override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
                this@DialbirdStore.resolveAuthoritativeChannel(channel)
            override fun allowsChannelWithPrefs(
                channel: ChannelEntity,
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
                profile: UserProfileEntity,
            ): Boolean = this@DialbirdStore.allowsChannelWithPrefs(channel, rules, channelPrefs, profile)
            override fun rawEnabledChannelsById(): Map<String, ChannelEntity> = catalogProjection.rawEnabledChannelsById
            override fun enabledChannelsById(): Map<String, ChannelEntity> = catalogProjection.enabledChannelsById
            override fun rawChannelsByFeedKey(): Map<String, List<ChannelEntity>> = catalogProjection.rawChannelsByFeedKey
            override fun rawChannelsByNormTitle(): Map<String, List<ChannelEntity>> = catalogProjection.rawChannelsByNormTitle
        },
        platform = resolvedDvrPlatform,
        secretStore = smbSecretStore,
        dbProvider = dbProvider,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        nowMs = storePlatform::currentTimeMs,
        sourceSecretProvider = secretStore,
    )

    val jellyfin = JellyfinController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : JellyfinHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override val activeCastTarget: ActivePlaybackTarget? get() = castBridge.activeCastTarget
            override val pendingCastTarget: ActivePlaybackTarget? get() = castBridge.pendingCastTarget
            override fun castPositionMs(): Long = castBridge.castProgress.value.positionMs
            override fun slot0Status(): SlotPlaybackStatus? = slotState0Internal()?.status
            override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
            override fun cancelCastCredentialWarning() = castBridge.cancelCastCredentialWarning()
            override fun disconnectCast() = this@DialbirdStore.disconnectCast()
            override fun openJellyfinPlayback(
                item: JellyfinItem,
                nextEpisode: JellyfinItem?,
                episodeQueue: List<JellyfinItem>,
                startOver: Boolean,
                forceTranscode: Boolean,
                overrideStartPositionMs: Long,
            ) = this@DialbirdStore.openJellyfinPlayback(
                item = item,
                nextEpisode = nextEpisode,
                episodeQueue = episodeQueue,
                startOver = startOver,
                forceTranscode = forceTranscode,
                overrideStartPositionMs = overrideStartPositionMs,
            )
        },
        playback = playbackHost,
        platform = resolvedJellyfinPlatform,
        secretStore = jellyfinSecretStore,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        clientFactory = { JellyfinClient(httpClient = httpClient) },
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        prefs = prefs,
    )

    val plexController = PlexController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : PlexHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override val activeCastTarget: ActivePlaybackTarget? get() = castBridge.activeCastTarget
            override val pendingCastTarget: ActivePlaybackTarget? get() = castBridge.pendingCastTarget
            override fun castPositionMs(): Long = castBridge.castProgress.value.positionMs
            override fun slot0Status(): SlotPlaybackStatus? = slotState0Internal()?.status
            override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
            override fun cancelCastCredentialWarning() = castBridge.cancelCastCredentialWarning()
            override fun disconnectCast() = this@DialbirdStore.disconnectCast()
            override fun openPlexPlayback(
                item: PlexMediaItem,
                nextEpisode: PlexMediaItem?,
                episodeQueue: List<PlexMediaItem>,
                startOver: Boolean,
                modeOverride: PlexPlaybackMode?,
                overrideStartPositionMs: Long,
            ) = this@DialbirdStore.openPlexPlayback(
                item = item,
                nextEpisode = nextEpisode,
                episodeQueue = episodeQueue,
                startOver = startOver,
                modeOverride = modeOverride,
                overrideStartPositionMs = overrideStartPositionMs,
            )
        },
        playback = playbackHost,
        platform = resolvedPlexPlatform,
        secretStore = plexSecretStore,
        dbProvider = dbProvider,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        clientFactory = { PlexClient(httpClient = httpClient) },
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        clock = storePlatform::currentTimeMs,
        onOutboxFlushed = {
            jobs.launchTracked(parentScope) {
                if (!uiStateHolder.value.enabledModules.plex) return@launchTracked
                vodDownloadController.pruneWatchedPlexDownloadsIfSynced(
                    profileId = uiStateHolder.value.activeProfile.id,
                )
            }
        },
        onSmartDownloadSyncRequested = { cfg, baseUrl, tier ->
            jobs.launchTracked(parentScope) {
                if (!uiStateHolder.value.enabledModules.plex) return@launchTracked
                vodDownloadController.evaluatePlexSmartRules(cfg, baseUrl, tier)
            }
        },
    )

    val vod = IptvVodController(
        parent = parentScope,
        ui = uiStateAccess,
        playback = playbackHost,
        secretStore = secretStore,
        strings = strings,
        persistEnabled = { enabled ->
            ModuleGatingPolicy.persistModules(
                prefs,
                uiStateHolder.value.enabledModules.copy(iptvVod = enabled),
                configured = true,
            )
        },
        repoFactory = { storePlatform.createVodRepository(httpClient) },
        ioDispatcher = ioDispatcher,
    )

    val sports = SportsController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : SportsHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override fun catalogGen(): Long = catalogProjection.catalogProjectionGen.get()
            override suspend fun queryChannelProgramsAsync(
                channels: List<ChannelEntity>,
                windowStartSec: Long,
                windowEndSec: Long,
            ): Map<String, List<EpgProgramEntity>> =
                epgGuide.queryChannelPrograms(channels, windowStartSec, windowEndSec)
            override fun scheduleTvHomeChannelSync() = catalogProjection.scheduleTvHomeChannelSync()
            override fun reclassifyLocalChannelsAsync() = catalogProjection.reclassifyLocalChannelsAsync()
        },
        sportsConfigLoader = sportsConfigLoader,
        feedHealthStore = feedHealthStore,
        store = resolvedSportsTeamStore,
        prefs = resolvedSportsPrefs,
        espnClient = resolvedEspnFetcher,
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        mainImmediate = mainImmediate,
        clock = storePlatform::currentTimeMs,
    )

    val sync: SourceSyncController = SourceSyncController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : SourceSyncHost {
            override fun openSettings() = selectSection(NavSection.SETTINGS)
            override fun isHostForeground(): Boolean = isHostForeground
            override fun catalogGen(): Long = catalogProjection.catalogProjectionGen.get()
            override fun buildUserMarketPrefs(): UserMarketPrefs = this@DialbirdStore.buildUserMarketPrefs()
            override suspend fun reloadCatalogFromDb() = catalogProjection.reloadCatalogFromDb()
            override fun rebuildEpgAndSportsIndex() = epgGuide.rebuildEpgAndSportsIndex()
            override fun refreshSportsData(force: Boolean) = this@DialbirdStore.refreshSportsData(force = force)
            override fun evaluateAutoDvrRules() {
                if (uiStateHolder.value.enabledModules.effectiveDvr) dvr.evaluateAutoDvrRules()
                uxPersonalization.evaluateFollowedProgrammesAsync()
            }
            override fun clearVodSourceCache(sourceId: String) = vod.clearSourceCache(sourceId)
            override fun onGuideHealthUpdated() = this@DialbirdStore.refreshGuideHealth()
            override fun recordSyncEvent(completed: Boolean) = storePlatform.recordSyncFeedbackEvent(completed)
        },
        playback = playbackHost,
        platform = resolvedSourceSyncPlatform,
        prefs = resolvedSyncPrefs,
        secretStore = secretStore,
        dbProvider = dbProvider,
        syncRepositoryFactory = { syncRepository },
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        nowMs = storePlatform::currentTimeMs,
        httpClient = httpClient,
        dispatcharrChangeCheckerOverride = dispatcharrChangeCheckerOverride,
    )
    val syncStatusText: StateFlow<String> get() = sync.syncStatusText

    val multiView: MultiViewController = MultiViewController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : MultiViewHost {
            override fun providerPenalty(sourceId: String) = reliability.penalty(sourceId)
            override fun isHostForeground(): Boolean = isHostForeground
            override fun allowsChannelWithPrefs(
                channel: ChannelEntity,
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ): Boolean = this@DialbirdStore.allowsChannelWithPrefs(channel, rules, channelPrefs)
            override fun compileChannelPredicate(
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ): (ChannelEntity) -> Boolean = parentalSession.compileChannelPredicate(rules, channelPrefs)
            override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
                this@DialbirdStore.resolveAuthoritativeChannel(channel)
            override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? =
                this@DialbirdStore.liveRequest(channel)
            override fun liveRequestAtDnsIndex(channel: ChannelEntity, backupDnsIndex: Int): ResolvedPlaybackRequest? =
                this@DialbirdStore.liveRequestAtDnsIndex(channel, backupDnsIndex)
            override fun xtreamDnsCandidateCount(sourceId: String): Int =
                (singlePlayback.withPlaybackSecrets(sourceId) { StreamUrlResolver.resolveXtreamBaseCandidates(it).size } ?: 1)
                    .coerceAtLeast(1)
            override fun currentEngineConfig(channelId: String?): PlayerEngineConfig =
                this@DialbirdStore.currentEngineConfig(channelId)
            override fun selectSection(section: NavSection) {
                this@DialbirdStore.selectSection(section)
            }
            override fun openPromotedTile(channel: ChannelEntity) =
                openPromotedTile(channel, preferredDnsIndex = 0)
            override fun openPromotedTile(channel: ChannelEntity, preferredDnsIndex: Int) {
                singlePlayback.openChannelInSinglePlayerInternal(
                    channel = channel,
                    feedOptions = emptyList(),
                    activeFeedIdx = 0,
                    gameId = null,
                    originTeamKey = null,
                    preservePromotedMultiView = true,
                    preferredDnsIndex = preferredDnsIndex,
                )
            }
            override fun refreshActiveConfiguredSecrets() = refreshActiveConfiguredSecretsInternal()
        },
        playback = playbackHost,
        playerPool = resolvedTilePlayback,
        platform = resolvedMultiViewPlatform,
        store = resolvedMultiViewStore,
        secretStore = secretStore,
        circuitBreaker = circuitBreaker,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        initialDecoderCap = uiStateHolder.value.multiViewDecoderCap,
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        mainImmediate = mainImmediate,
        nowMs = storePlatform::currentTimeMs,
    )
    val recommendedMultiViewDecoderCap: Int get() = multiView.recommendedDecoderCap

    val lan = LanOnboardingController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : LanHost {
            override fun openSettings() = selectSection(NavSection.SETTINGS)
            override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) {
                check(!uiStateHolder.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                sync.persistSource(source, secrets)
            }
            override fun syncSingleSource(sourceId: String) = this@DialbirdStore.syncSingleSource(sourceId)
            override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean): String =
                this@DialbirdStore.importBackupJson(raw, passphrase, allowPlaintextCredentials)
            override suspend fun exportQuickClonePayload(includeCredentials: Boolean): String =
                backupRestore.exportQuickClonePayload(includeCredentials = includeCredentials)
            override suspend fun configureJellyfin(serverUrl: String, username: String, password: String): String {
                check(!uiStateHolder.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                return jellyfin.configureJellyfinFromLan(serverUrl, username, password)
            }
            override suspend fun configureSmb(sub: WebSmbSubmission): String {
                check(!uiStateHolder.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                return dvr.configureSmbFromLan(sub)
            }
            override fun timeZone(): kotlinx.datetime.TimeZone {
                val cur = uiStateHolder.value
                return localeHost.displayTimeZone(cur.useDeviceLocalTimezone, cur.manualTimezoneId)
            }
        },
        platform = resolvedLanPlatform,
        toasts = toasts,
        strings = strings,
        editorHandlerFactory = { lanEditor.buildHandler() },
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
    )

    val castStoreOps: CastStoreOps = object : CastStoreOps {
        override val scope: CoroutineScope get() = parentScope
        override val ui: UiStateAccess get() = uiStateAccess
        override val playback: PlaybackHost get() = playbackHost
        override val prefs: PreferencesStore get() = this@DialbirdStore.prefs
        override val secretStore: SourceSecretProvider get() = this@DialbirdStore.secretStore
        override val dbProvider: () -> DialbirdDatabase get() = this@DialbirdStore.dbProvider
        override val toasts: ToastController get() = this@DialbirdStore.toasts
        override val strings: Strings get() = this@DialbirdStore.strings
        override val jellyfin: JellyfinController get() = this@DialbirdStore.jellyfin
        override val isHostForeground: Boolean get() = this@DialbirdStore.isHostForeground
        override var activeTarget: ActivePlaybackTarget?
            get() = this@DialbirdStore.activeTarget
            set(value) { this@DialbirdStore.activeTarget = value }
        override var previousPlayedChannelId: String?
            get() = singlePlayback.previousPlayedChannelId
            set(value) { singlePlayback.previousPlayedChannelId = value }
        override val rawEnabledChannelsById: Map<String, ChannelEntity> get() = catalogProjection.rawEnabledChannelsById
        override val enabledChannelsById: Map<String, ChannelEntity> get() = catalogProjection.enabledChannelsById
        override val rawReplays: List<SportsReplayEntity> get() = catalogProjection.rawReplays

        override fun clearSubtitleCues() = clearSubtitleCuesInternal()
        override fun clearSavedPlayerChannelId() = storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        override fun clearSleepTimer() {
            setSleepTimerEndsAtMsInternal(null)
            jobs.cancel(HostLifecycleCoordinator.JOB_SLEEP_TIMER)
        }
        override fun hasSlot0(): Boolean = playbackEngine.hasSlot(0)
        override fun hasActivePlayback(): Boolean = playbackEngine.hasActivePlayback()
        override fun pauseSlot0ForCastWarning() {
            if (playbackEngine.hasSlot(0)) {
                slot0HandleInternal().pause()
            }
        }
        override fun cancelSlot0LocalTimersBeforeCast() {
            jobs.cancel(SettingsCoordinator.JOB_ERROR_RECOVERY)
            jobs.cancel(SettingsCoordinator.JOB_STALL_WATCHDOG)
            jobs.cancel(HostLifecycleCoordinator.JOB_AFR_RESYNC)
            jobs.cancel(HostLifecycleCoordinator.JOB_SUSTAINED_PLAY)
            jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_PROGRESS)
            hostLifecycle.backgroundLiveAudioActive = false
            playbackServiceHook.stop()
        }
        override fun releaseSlot0() { playbackEngine.releaseSlot(0) }
        override fun stopGuidePreview() = this@DialbirdStore.stopGuidePreview()
        override fun releaseMultiViewPlayers() = this@DialbirdStore.releaseMultiViewPlayers()
        override fun selectSection(section: NavSection) = this@DialbirdStore.selectSection(section)
        override fun updateScoreAlertPolling() = sports.updateScoreAlertPolling()
        override fun resumeSinglePlayerIfPaused() = this@DialbirdStore.resumeSinglePlayerIfPaused()
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
            this@DialbirdStore.resolveAuthoritativeChannel(channel)
        override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String =
            this@DialbirdStore.resolveDisplayChannelTitle(channel, state)
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = this@DialbirdStore.allowsChannelWithPrefs(channel, rules, channelPrefs)
        override fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean =
            this@DialbirdStore.isTargetAllowedByRules(target, rules)
        override fun currentPlexEndpointBaseUrl(): String =
            plexController.currentEndpoint?.baseUrl.orEmpty().trim()
        override fun findResidentIptvVodMatch(st: MainUiState, itemId: String) =
            this@DialbirdStore.findResidentIptvVodMatch(st, itemId)
        override fun liveRequest(channel: ChannelEntity) = this@DialbirdStore.liveRequest(channel)
        override fun archiveRequest(channel: ChannelEntity, program: EpgProgramEntity) =
            singlePlayback.archiveRequest(channel, program)
        override fun replayRequest(replay: SportsReplayEntity) = singlePlayback.replayRequest(replay)
        override fun iptvVodRequest(item: VodCatalogItem, episode: VodEpisodeItem?) =
            singlePlayback.mediaPipelines.iptvVodRequest(item, episode)
        override fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget) =
            singlePlayback.mediaPipelines.buildJellyfinCastRequest(target)
        override fun persistActiveNonLiveProgress(includeJellyfin: Boolean) =
            singlePlayback.persistActiveNonLiveProgress(includeJellyfin)
        override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) =
            singlePlayback.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)
        override fun reportJellyfinProgressAsync(
            plan: JellyfinPlaybackPlan,
            positionMs: Long,
            isPaused: Boolean,
            isTranscoding: Boolean,
            stopped: Boolean,
        ) = singlePlayback.mediaPipelines.reportJellyfinProgressAsync(plan, positionMs, isPaused, isTranscoding, stopped)
        override fun bindCastProgressOwner(profileId: String?) {
            singlePlayback.activeCastOwnerProfileId = profileId
        }
        override fun recordRecentChannelAsync(channelId: String) {
            val profileId = singlePlayback.activeCastOwnerProfileId ?: return
            if (profileId == uiStateHolder.value.activeProfile.id && profileId != ProfileController.LOCKED_PROFILE_ID) {
                singlePlayback.recordConfirmedChannel(profileId, channelId)
            }
        }
        override fun saveWatchProgressInternal(
            itemType: String,
            itemId: String,
            title: String,
            channelId: String?,
            positionMs: Long,
            durationMs: Long,
        ) {
            val owner = singlePlayback.activeCastOwnerProfileId ?: return
            singlePlayback.saveWatchProgressInternal(itemType, itemId, title, channelId, positionMs, durationMs, profileId = owner)
        }
        override fun clearWatchProgress(itemKey: String) {
            val owner = singlePlayback.activeCastOwnerProfileId ?: return
            singlePlayback.clearWatchProgress(itemKey, owner)
        }
        override fun openChannelInSinglePlayer(
            channel: ChannelEntity,
            feedOptions: List<GameFeedOption>,
            activeFeedIdx: Int,
            gameId: String?,
            originTeamKey: String?,
        ) = this@DialbirdStore.openChannelInSinglePlayer(channel, feedOptions, activeFeedIdx, gameId, originTeamKey)
        override fun openCatchupProgram(
            channel: ChannelEntity,
            program: EpgProgramEntity,
            gameId: String?,
            originTeamKey: String?,
            startOver: Boolean,
            overrideStartPositionMs: Long,
        ) = this@DialbirdStore.openCatchupProgram(channel, program, gameId, originTeamKey, startOver, overrideStartPositionMs)
        override fun openSportsReplay(
            replay: SportsReplayEntity,
            gameId: String?,
            originTeamKey: String?,
            startOver: Boolean,
            overrideStartPositionMs: Long,
        ) = this@DialbirdStore.openSportsReplay(replay, gameId, originTeamKey, startOver, overrideStartPositionMs)
        override fun openIptvVodPlayback(
            item: VodCatalogItem,
            episode: VodEpisodeItem?,
            nextEpisode: VodEpisodeItem?,
            episodeQueue: List<VodEpisodeItem>,
            startOver: Boolean,
            overrideStartPositionMs: Long,
        ) = this@DialbirdStore.openIptvVodPlayback(item, episode, nextEpisode, episodeQueue, startOver, overrideStartPositionMs)
        override fun openJellyfinPlayback(
            item: JellyfinItem,
            nextEpisode: JellyfinItem?,
            episodeQueue: List<JellyfinItem>,
            startOver: Boolean,
            forceTranscode: Boolean,
            overrideStartPositionMs: Long,
        ) = this@DialbirdStore.openJellyfinPlayback(
            item = item,
            nextEpisode = nextEpisode,
            episodeQueue = episodeQueue,
            startOver = startOver,
            forceTranscode = forceTranscode,
            overrideStartPositionMs = overrideStartPositionMs,
        )
        override fun openPlexPlayback(
            item: PlexMediaItem,
            nextEpisode: PlexMediaItem?,
            episodeQueue: List<PlexMediaItem>,
            startOver: Boolean,
            modeOverride: PlexPlaybackMode?,
            overrideStartPositionMs: Long,
        ) = this@DialbirdStore.openPlexPlayback(
            item = item,
            nextEpisode = nextEpisode,
            episodeQueue = episodeQueue,
            startOver = startOver,
            modeOverride = modeOverride,
            overrideStartPositionMs = overrideStartPositionMs,
        )
        override fun reportPlexTimelineTransition(
            item: PlexMediaItem,
            sessionIdentifier: String,
            state: String,
            positionMs: Long,
            durationMs: Long,
            forceOffline: Boolean,
        ) = plexController.reportTimelineTransition(
            item = item,
            sessionIdentifier = sessionIdentifier,
            state = state,
            positionMs = positionMs,
            durationMs = durationMs,
            forceOffline = forceOffline,
        )
    }

    val castBridge: CastBridge = castBridgeFactory(castStoreOps)
    val castProgress: StateFlow<CastPlaybackProgress> get() = castBridge.castProgress

    init {
        IptvHttpClient.hydrateDohPrefs(prefs)
        singlePlayback.wirePlayerCallbacks()
        if (autoStartStartupLoads) {
            startBackgroundInitialization()
        }
        storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { savedChId ->
                deepLinks.pendingDeepLink = DeepLinkCoordinator.PendingDeepLink.Channel(
                    channelId = savedChId,
                    createdAtMs = storePlatform.elapsedRealtimeMs(),
                )
            }
    }

    // ==================== INITIALIZATION & BOOTSTRAP ====================

    private fun readStoredRemoteKeyBindings(): RemoteKeyBindings {
        val raw = prefs.getString("remote_key_bindings_json", null)?.takeIf { it.isNotBlank() }
            ?: return RemoteKeyBindings()
        return runCatching { prefJson.decodeFromString<RemoteKeyBindings>(raw) }.getOrDefault(RemoteKeyBindings())
    }

    private fun readStoredCaptionStyle(): CaptionStylePrefs {
        val raw = prefs.getString("caption_style_json", null)?.takeIf { it.isNotBlank() }
            ?: return CaptionStylePrefs()
        return runCatching { prefJson.decodeFromString<CaptionStylePrefs>(raw).normalized() }
            .getOrDefault(CaptionStylePrefs())
    }

    private fun readStoredSourceCatchupOffsets(): Map<String, Int> {
        val raw = prefs.getString("source_catchup_offsets_json", null)?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        return runCatching {
            prefJson.decodeFromString<Map<String, Int>>(raw)
                .mapValues { (_, v) -> v.coerceIn(-720, 720) }
                .filterValues { it != 0 }
        }.getOrDefault(emptyMap())
    }

    private fun readStoredTitleOptimizerWords(): List<String> {
        val raw = prefs.getString("title_optimizer_words_json", null)
            ?: return TitleOptimizer.DEFAULT_WORDS
        return runCatching {
            TitleOptimizer.normalizeWords(prefJson.decodeFromString<List<String>>(raw))
        }.getOrElse { TitleOptimizer.DEFAULT_WORDS }
    }

    private fun readStoredEnabledAppModules(): EnabledAppModules =
        ModuleGatingPolicy.readPersistedModulesOrNull(prefs) ?: EnabledAppModules()

    private fun readStoredPlexPassthroughCodecs(): Set<PlexAudioPassthroughCodec> {
        if (!prefs.contains("plex_audio_passthrough_codecs")) {
            return PlayerEngineConfig.DEFAULT_PLEX_PASSTHROUGH_CODECS
        }
        return prefs.getStringSet("plex_audio_passthrough_codecs", emptySet())
            .mapNotNull { PlexAudioPassthroughCodec.fromStringOrNull(it) }
            .toSet()
    }

    fun retryCustomSeedBootstrap() {
        if (runCustomSeedBootstrap == null) return
        val cur = uiStateHolder.value
        if (cur.customSeedImportError == null || cur.customSeedImportPending) return
        hostLifecycle.hasCompletedSeedBootstrapGate = false
        uiStateHolder.update { it.copy(customSeedImportPending = true, customSeedImportError = null) }
        startBackgroundInitialization(skipCustomSeed = false)
    }

    fun continueAfterCustomSeedFailure() {
        val cur = uiStateHolder.value
        if (cur.customSeedImportError == null || cur.customSeedRecoveryRequired || cur.customSeedImportPending) return
        uiStateHolder.update { it.copy(customSeedImportPending = false, customSeedImportError = null) }
        startBackgroundInitialization(skipCustomSeed = true)
    }

    private fun startBackgroundInitialization(skipCustomSeed: Boolean = false) {
        val initialSnap = uiStateHolder.value
        val initialUiSaf = initialSnap.dvrSafFolderLabel
        val initialUiSmb = initialSnap.smbDvr
        val initialUiExtra = initialSnap.extraEpgDisplayHosts
        if (runCustomSeedBootstrap == null || skipCustomSeed) {
            if (initialSnap.enabledModules.iptvLive) {
                multiView.startDecoderCapProbe()
                jobs.launchTracked(parentScope, ioDispatcher) {
                    storePlatform.getVodTrackPref("__warmup__")
                    val loadedVerified = storePlatform.readVerifiedStreamStats()
                    if (loadedVerified.isNotEmpty()) {
                        withContext(mainImmediate) {
                            uiStateHolder.update { it.copy(verifiedStreamStats = loadedVerified + it.verifiedStreamStats) }
                        }
                    }
                }
            } else {
                jobs.launchTracked(parentScope, ioDispatcher) {
                    storePlatform.getVodTrackPref("__warmup__")
                }
            }
        }
        jobs.launchKeyed(parentScope, HostLifecycleCoordinator.JOB_BACKGROUND_INIT, ioDispatcher) {
            try {
            if (!skipCustomSeed && runCustomSeedBootstrap != null) {
                val seedOutcome = runCustomSeedBootstrap.invoke()
                if (seedOutcome.state == CustomSeedBootstrapState.FAILED) {
                    val errMsg = seedOutcome.errorMessage?.takeIf { it.isNotBlank() }
                        ?: str(VmStringKey.ERR_SOURCE_CHANGE_FAILED)
                    withContext(mainImmediate) {
                        uiStateHolder.update {
                            it.copy(
                                customSeedImportPending = false,
                                customSeedImportError = errMsg,
                                customSeedRecoveryRequired = seedOutcome.recoveryRequired,
                            )
                        }
                    }
                    return@launchKeyed
                }
                val modulesConfiguredAfterSeed = prefs.getBoolean("modules_configured", false)
                val onboardingDoneAfterSeed = prefs.getBoolean("onboarding_completed", false)
                val modulesAfterSeed = readStoredEnabledAppModules()
                withContext(mainImmediate) {
                    uiStateHolder.update { cur ->
                        val resolvedSectionAfterSeed = if (modulesConfiguredAfterSeed) {
                            resolveEnabledSection(cur.activeSection, modulesAfterSeed, showOnDemandTab = modulesAfterSeed.hasAnyVod)
                        } else {
                            cur.activeSection
                        }
                        cur.copy(
                            customSeedImportPending = false,
                            customSeedImportError = null,
                            customSeedRecoveryRequired = false,
                            onboardingCompleted = onboardingDoneAfterSeed,
                            showOnboardingOverlay = !onboardingDoneAfterSeed,
                            onboardingCanDismiss = onboardingDoneAfterSeed,
                            modulesConfigured = modulesConfiguredAfterSeed,
                            enabledModules = modulesAfterSeed,
                            iptvVodEnabled = modulesAfterSeed.iptvVod,
                            activeSection = resolvedSectionAfterSeed,
                            startupCatalogCacheEnabled = prefs.getBoolean(StartupCatalogCache.PREF_ENABLED, cur.startupCatalogCacheEnabled),
                            syncOnLaunch = prefs.getBoolean("sync_on_launch", cur.syncOnLaunch),
                            syncOnMetered = prefs.getBoolean("sync_on_metered", cur.syncOnMetered),
                            epgRefreshIntervalHours = BackgroundSyncPolicy.clampIntervalHours(prefs.getInt("epg_refresh_hours", cur.epgRefreshIntervalHours)),
                        )
                    }
                }
                storePlatform.getVodTrackPref("__warmup__")
                if (modulesAfterSeed.iptvLive) {
                    multiView.startDecoderCapProbe()
                    val loadedVerified = storePlatform.readVerifiedStreamStats()
                    if (loadedVerified.isNotEmpty()) {
                        withContext(mainImmediate) {
                            uiStateHolder.update { it.copy(verifiedStreamStats = loadedVerified + it.verifiedStreamStats) }
                        }
                    }
                }
            }
            val prevColdProfile = uiStateHolder.value.activeProfile
            runSuspendCatching { profileController.initialize() }
            val resolvedColdProfile = uiStateHolder.value.activeProfile
            // H35: Probe Room once after profile initialization so a broken/disk-full DB never crashes
            // the background init coroutine or Room Flow collectors on every launch.
            val dbReachable = runSuspendCatching {
                db.userProfileDao().getAll()
                true
            }.getOrDefault(false)
            if (!dbReachable) {
                runSuspendCatching { reloadUxAndProfilePrefs(resolvedColdProfile.id) }
                withContext(mainImmediate) {
                    showToast(str(VmStringKey.ERR_DATABASE_INTEGRITY_WARNING, "Database unavailable (check device storage)"))
                }
                return@launchKeyed
            }
            if (resolvedColdProfile != prevColdProfile) {
                runSuspendCatching { catalogProjection.reloadProfileScopedState(resolvedColdProfile.id) }
                runSuspendCatching { reloadUxAndProfilePrefs(resolvedColdProfile.id) }
                if (uiStateHolder.value.enabledModules.plex && !uiStateHolder.value.isProfileSelectionRequired) {
                    runSuspendCatching { plexController.onAppProfileSwitched(resolvedColdProfile) }
                }
            } else {
                runSuspendCatching { reloadUxAndProfilePrefs(resolvedColdProfile.id) }
            }
            uxPersonalization.warmCaptionOffsetsOnIo()
            if (uiStateHolder.value.enabledModules.iptvLive) {
                catalogProjection.launchStartupCatalogCacheLoad()
            }
            withContext(mainImmediate) {
                catalogProjection.observeDatabase()
            }
            sync.migrateLegacyExtraEpgUrlsLocked()
            runSuspendCatching { sync.migrateDispatcharrConnections() }
            var startupCredGen = -1L
            var startupPlexCredGen = -1L
            var extraHosts: Map<String, String> = emptyMap()
            var recoveredKeystore = false
            var smbCfg = SmbDvrConfig()
            var jfCfg = JellyfinConfig()
            var plexCfg = PlexConfig()
            var tmdbCfg = TmdbConfig()
            var safLabel: String? = null
            configMutex.withLock {
                startupCredGen = jellyfin.jellyfinCredentialGen.get()
                startupPlexCredGen = plexController.plexCredentialGen.get()
                extraHosts = sync.buildExtraEpgDisplayHosts()
                refreshActiveConfiguredSecretsInternal()
                recoveredKeystore = storePlatform.consumeCredentialStoreCorruptionRecoveryFlag()
                smbCfg = runCatching { smbSecretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                jfCfg = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                plexCfg = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                tmdbCfg = runCatching { tmdbSecretStore.getTmdbConfig() }.getOrDefault(TmdbConfig())
                safLabel = resolvedDvrPlatform.describeConfiguredTree()
            }

            val curBeforeInfer = uiStateHolder.value
            val (effectiveModules, effectiveConfigured) = resolveStartupModules(
                prefs = prefs,
                currentModules = curBeforeInfer.enabledModules,
                modulesAlreadyConfigured = curBeforeInfer.modulesConfigured,
            ) {
                val hasIptvSources = runSuspendCatching { db.playlistSourceDao().getAll().isNotEmpty() }.getOrDefault(false)
                val hasDvrData = smbCfg.isConfigured ||
                    runSuspendCatching { db.recordingDao().getAll().isNotEmpty() || db.autoDvrRuleDao().getAll().isNotEmpty() }.getOrDefault(false)
                val hasMyTeams = runSuspendCatching { db.myTeamDao().getEnabled().isNotEmpty() }.getOrDefault(false)
                ModuleUpgradeSignals(
                    onboardingCompleted = curBeforeInfer.onboardingCompleted,
                    hasIptvSources = hasIptvSources,
                    hasDvrData = hasDvrData,
                    hasMyTeams = hasMyTeams,
                    iptvVodConfigured = curBeforeInfer.iptvVodEnabled,
                    plexConfigured = plexCfg.isConfigured,
                    jellyfinConfigured = jfCfg.isConfigured,
                )
            }
            if (effectiveConfigured && (!curBeforeInfer.modulesConfigured || effectiveModules != curBeforeInfer.enabledModules)) {
                settings.persistEnabledAppModules(effectiveModules, configured = true)
                withContext(mainImmediate) {
                    uiStateHolder.update { cur ->
                        val provisional = cur.copy(
                            enabledModules = effectiveModules,
                            modulesConfigured = true,
                            iptvVodEnabled = effectiveModules.iptvVod,
                            jellyfin = if (effectiveModules.jellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                                jellyfin.jellyfinConfigToUiState(jfCfg, cur.jellyfin)
                            } else {
                                cur.jellyfin
                            },
                            plex = if (effectiveModules.plex && plexController.plexCredentialGen.get() == startupPlexCredGen) {
                                plexController.plexConfigToStartupUiState(plexCfg, cur.plex)
                            } else {
                                cur.plex
                            },
                        )
                        provisional.copy(
                            activeSection = resolveEnabledSection(
                                provisional.activeSection,
                                effectiveModules,
                                showOnDemandTab = provisional.showOnDemandTab,
                            ),
                        )
                    }
                }
            } else if (effectiveConfigured) {
                settings.persistEnabledAppModules(effectiveModules, configured = true)
            }
            if (effectiveModules.iptvLive && !initialSnap.enabledModules.iptvLive) {
                multiView.startDecoderCapProbe()
                catalogProjection.launchStartupCatalogCacheLoad()
            }
            storePlatform.onEnabledAppModulesChanged(effectiveModules)

            // P1-20: Open the deferred foreground-start gate ONLY AFTER profile initialization,
            // Room observers, and startup module resolution have all completed.
            withContext(mainImmediate) {
                hostLifecycle.hasCompletedSeedBootstrapGate = true
                if (hostLifecycle.deferredForegroundStartPending && hostLifecycle.isHostForeground) {
                    hostLifecycle.deferredForegroundStartPending = false
                    hostLifecycle.onForegroundStart()
                }
            }

            val shouldHydrateJellyfin = effectiveModules.jellyfin
            userSync.initialize()
            if (shouldHydrateJellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                if (recoveredKeystore && !jfCfg.isConfigured) {
                    storePlatform.shutdownJellyfinImageLoader()
                }
                jellyfin.syncJellyfinArtworkAuth(jfCfg)
            }
            val cutoffMs = storePlatform.currentTimeMs() - 30L * 86_400_000L
            runSuspendCatching { db.playbackProgressDao().pruneOlderThan(cutoffMs) }
            withContext(mainImmediate) {
                uiStateHolder.update { cur ->
                    cur.copy(
                        dvrSafFolderLabel = if (cur.dvrSafFolderLabel == initialUiSaf) (safLabel ?: cur.dvrSafFolderLabel) else cur.dvrSafFolderLabel,
                        smbDvr = if (cur.smbDvr == initialUiSmb) dvr.smbConfigToUiState(smbCfg) else cur.smbDvr,
                        jellyfin = if (shouldHydrateJellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                            jellyfin.jellyfinConfigToUiState(jfCfg, cur.jellyfin)
                        } else {
                            cur.jellyfin
                        },
                        plex = if (effectiveModules.plex && plexController.plexCredentialGen.get() == startupPlexCredGen) {
                            plexController.plexConfigToStartupUiState(plexCfg, cur.plex)
                        } else {
                            cur.plex
                        },
                        tmdbConfigured = tmdbCfg.isConfigured,
                        extraEpgDisplayHosts = if (cur.extraEpgDisplayHosts == initialUiExtra) extraHosts else cur.extraEpgDisplayHosts,
                    )
                }
                if (recoveredKeystore) {
                    showToast(str(VmStringKey.ERR_KEYSTORE_RECOVERED))
                }
                // H37: Startup profile & Plex state are now hydrated; release any held cold-start Plex deep link.
                startupStateHydrated = true
                deepLinks.maybeExecutePendingDeepLink()
            }
            if (effectiveModules.effectiveDvr && smbCfg.isConfigured && uiStateHolder.value.smbDvr.enabled) {
                dvr.syncSharedNasDvrLibrary(silent = true)
            }
            if (effectiveModules.plex) {
                plexController.initializeFromStore()
                vodDownloadController.refreshPlexSmartRules(uiStateHolder.value.activeProfile.id)
            }
            if (effectiveModules.effectiveSports) {
                withContext(mainImmediate) {
                    sports.bootstrap()
                }
            }
            val stSnap = uiStateHolder.value
            resolvedSourceSyncPlatform.schedulePeriodicSync(
                intervalHours = stSnap.epgRefreshIntervalHours,
                enabled = stSnap.bgSyncEnabled && (effectiveModules.iptvLive || effectiveModules.plex),
                allowMetered = stSnap.syncOnMetered,
                forceUpdate = false,
            )
            withContext(mainImmediate) {
                if (effectiveModules.effectiveSports) {
                    refreshSportsData(force = false)
                }
                if (effectiveModules.iptvLive) {
                    sync.maybeSyncOnLaunch()
                }
            }
            val dbCheck = runSuspendCatching { db.runIntegrityQuickCheck() }.getOrNull()
            if (dbCheck != null && !dbCheck.ok) {
                withContext(mainImmediate) {
                    showToast(str(VmStringKey.ERR_DATABASE_INTEGRITY_WARNING, dbCheck.messages.firstOrNull().orEmpty()))
                }
            }
            } finally {
                withContext(mainImmediate) {
                    if (!hostLifecycle.hasCompletedSeedBootstrapGate) {
                        hostLifecycle.hasCompletedSeedBootstrapGate = true
                        if (hostLifecycle.deferredForegroundStartPending && hostLifecycle.isHostForeground) {
                            hostLifecycle.deferredForegroundStartPending = false
                            hostLifecycle.onForegroundStart()
                        }
                    }
                    if (!startupStateHydrated) {
                        startupStateHydrated = true
                        deepLinks.maybeExecutePendingDeepLink()
                    }
                }
            }
        }
    }

    private suspend fun applyUserSyncModuleInference() {
        val cur = uiStateHolder.value
        if (cur.modulesConfigured) return
        val signals = withContext(ioDispatcher) {
            val smb = runCatching { smbSecretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            val jf = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
            val plex = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            val hasSources = runSuspendCatching { db.playlistSourceDao().getAll().isNotEmpty() }.getOrDefault(false)
            val hasDvr = smb.isConfigured ||
                runSuspendCatching { db.recordingDao().getAll().isNotEmpty() || db.autoDvrRuleDao().getAll().isNotEmpty() }.getOrDefault(false)
            val hasTeams = runSuspendCatching { db.myTeamDao().getEnabled().isNotEmpty() }.getOrDefault(false)
            ModuleUpgradeSignals(
                onboardingCompleted = cur.onboardingCompleted,
                hasIptvSources = hasSources,
                hasDvrData = hasDvr,
                hasMyTeams = hasTeams,
                iptvVodConfigured = cur.iptvVodEnabled,
                plexConfigured = plex.isConfigured,
                jellyfinConfigured = jf.isConfigured,
            )
        }
        val (resolved, configured) = ModuleGatingPolicy.resolveModulesForUpgradeOrRestore(
            prefs = prefs,
            currentModules = cur.enabledModules,
            modulesAlreadyConfigured = cur.modulesConfigured,
            signals = signals,
        )
        if (!configured) return
        val prev = uiStateHolder.value.enabledModules
        settings.persistEnabledAppModules(resolved, configured = true)
        withContext(mainImmediate) {
            uiStateHolder.update { state ->
                val provisional = state.copy(
                    enabledModules = resolved,
                    modulesConfigured = true,
                    iptvVodEnabled = resolved.iptvVod,
                )
                provisional.copy(
                    activeSection = resolveEnabledSection(
                        provisional.activeSection,
                        resolved,
                        showOnDemandTab = provisional.showOnDemandTab,
                    ),
                )
            }
            storePlatform.onEnabledAppModulesChanged(resolved)
            settings.applyModuleTransitionEffects(prev = prev, normalized = resolved)
        }
    }

    private fun reloadUxAndProfilePrefs(profileId: String) {
        uxPersonalization.reloadUxAndProfilePrefs(profileId)
        uiStateHolder.update { cur ->
            val filteredWatchlist = parentalSession.filterVodWatchlistForState(cur.vodWatchlist, cur)
            val next = if (filteredWatchlist === cur.vodWatchlist) cur else cur.copy(vodWatchlist = filteredWatchlist)
            val unified = computeUnifiedContinueWatching(next)
            if (unified == next.unifiedContinueWatching && next === cur) cur else next.copy(unifiedContinueWatching = unified)
        }
    }

    // ==================== DIAGNOSTICS & ENGINE CONFIG ====================

    fun checkProvider(sourceId: String) {
        val state = uiStateHolder.value
        if (state.effectiveParentRules.restricted || state.activeProfile.id == ProfileController.LOCKED_PROFILE_ID) return
        val source = state.sources.firstOrNull { it.id == sourceId && it.enabled } ?: return
        diagnostics.check(source, state.defaultUserAgent)
    }

    fun clearProviderHealth() = diagnostics.clear()

    fun recordingAvailability(sourceId: String) =
        StreamCapacity.device.recordingAvailability(singlePlayback.quotaFor(uiStateHolder.value, sourceId))

    fun currentEngineConfig(channelId: String? = null): PlayerEngineConfig {
        val st = uiStateHolder.value
        val chPref = channelId?.let { st.channelPrefs[it] }
        val spOverride = if (channelId == st.singlePlayer.activeChannelId) st.singlePlayer.videoDecoderOverride else null
        val prefDec = spOverride
            ?: chPref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
            ?: st.videoDecoderMode
        val prefAudio = chPref?.preferredAudioMode?.takeIf { it != "AUTO" }?.let { AudioOutputMode.fromString(it) }
            ?: st.audioOutputMode
        val audioOffset = (chPref?.audioOffsetMs?.takeIf { it != 0 } ?: st.audioSyncOffsetMs).coerceIn(-1000, 1000)
        val audioGain = settings.resolveEffectiveAudioGainPercent(channelId, st)
        val enginePref = settings.resolveChannelPreferredEngine(channelId, st)
        return PlayerEngineConfig(
            liveBufferProfile = st.liveBufferProfile,
            audioOutputMode = prefAudio,
            videoDecoderMode = prefDec,
            abrPolicy = st.abrPolicy,
            tunneledPlayback = st.tunneledPlayback,
            stereoDownmix = st.stereoDownmix,
            afrMode = st.afrMode,
            audioSyncOffsetMs = audioOffset,
            multiViewTileCount = st.multiView.tileChannels.size.coerceAtLeast(1),
            liveBackBufferMs = if (st.liveTimeshiftSec > 0) minOf(st.liveTimeshiftSec, LiveTimeshiftPolicy.RAM_MAX_SEC) * 1000 else 0,
            liveTimeshiftSec = st.liveTimeshiftSec,
            broadcastLoudnessMode = st.broadcastLoudnessMode,
            audioGainPercent = audioGain,
            playbackEnginePreference = enginePref,
            doviProfile7Mode = st.doviProfile7Mode,
            pgsHdrBrightnessPercent = st.pgsHdrBrightnessPercent,
            useLibassForAss = st.useLibassForAss,
            forceTrueHdPassthrough = st.forceTrueHdPassthrough,
            plexAudioPassthroughCodecs = st.plexAudioPassthroughCodecs,
            plexSubtitlePolicy = st.plexSubtitlePolicy,
        )
    }

    fun buildUserMarketPrefs(): UserMarketPrefs {
        val st = uiStateHolder.value
        return UserMarketPrefs(
            primaryMetroKeys = st.selectedMetros,
            enabledRegions = st.selectedRegions,
            allMetros = st.availableMetros,
        )
    }

    fun canOfferSoftwareDecodingForCurrentError(): Boolean {
        val st = uiStateHolder.value
        val sp = st.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.errorMessage == null) return false
        val category = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
        return PlaybackRecoveryPolicy.shouldOfferSoftwareDecoding(
            category = category,
            currentDecoderOverride = sp.videoDecoderOverride,
            defaultDecoderMode = st.videoDecoderMode,
            supportsSoftwareDecoding = playbackEngine.supportsSoftwareVideoOrAudioDecoding(),
        )
    }

    fun buildRedactedPlaybackDetailsText(): String {
        val st = uiStateHolder.value
        val sp = st.singlePlayer
        val diag = captureCurrentDiagnostics(0)
        val category = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
        val effDecMode = (sp.videoDecoderOverride ?: st.videoDecoderMode).name
        return storePlatform.formatRedactedPlaybackDiagnostics(
            appVersion = storePlatform.appVersionName(),
            category = category,
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            errorSummary = sp.errorMessage,
            diag = diag,
            fallbackDecoderMode = effDecMode,
            audioOutputMode = st.audioOutputMode.name,
            loudnessMode = st.broadcastLoudnessMode.name,
        )
    }

    // ==================== REMINDERS, DEEP LINKS & FORM FACTOR ====================

    fun dismissReminderBanner(acknowledge: Boolean = true) = reminders.dismissReminderBanner(acknowledge)

    fun setSavedRecordingOpen(open: Boolean) {
        hostLifecycle.savedRecordingOpen = open
        if (open) stopGuidePreview()
        singlePlayback.syncLocalPlaybackActivityGate()
        reminders.syncForegroundReminderHandler()
        if (open && uiStateHolder.value.activeReminderBanner != null) {
            dismissReminderBanner(acknowledge = false)
        }
    }

    fun tuneActiveReminderBanner() = reminders.tuneActiveReminderBanner()

    fun scheduleReminder(
        title: String,
        subtitle: String,
        channelId: String,
        gameId: String,
        triggerEpochSec: Long,
    ) = reminders.scheduleReminder(title, subtitle, channelId, gameId, triggerEpochSec)

    fun cancelReminder(reminderId: String) = reminders.cancelReminder(reminderId)

    fun handleReminderDeepLink(reminderId: String, channelId: String, gameId: String = "") =
        deepLinks.handleReminderDeepLink(reminderId, channelId, gameId)
    fun handleDeepLinkChannel(channelId: String) = deepLinks.handleDeepLinkChannel(channelId)
    fun handleDeepLinkReplay(replayId: String) = deepLinks.handleDeepLinkReplay(replayId)
    fun handleDeepLinkRecording(recordingId: String) = deepLinks.handleDeepLinkRecording(recordingId)
    fun handleDeepLinkCatchup(channelId: String, startEpochSec: Long) = deepLinks.handleDeepLinkCatchup(channelId, startEpochSec)
    fun openPlexDeepLink(serverMachineId: String, ratingKey: String) = deepLinks.openPlexDeepLink(serverMachineId, ratingKey)
    fun handleDeepLinkOfflineVod(downloadId: String) = deepLinks.handleDeepLinkOfflineVod(downloadId)
    fun consumePendingOpenRecordingId() = deepLinks.consumePendingOpenRecordingId()

    fun configureDeviceFormFactor(isTv: Boolean, pipSupported: Boolean, tvPipSupported: Boolean = false) {
        val defaultMode = AppThemeMode.fromPref(prefs.getString("theme_mode", null), isTvDefault = isTv)
        val savedNav = storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_NAV_SECTION)
        uiStateHolder.update { cur ->
            val rawSection = when {
                isTv && savedNav == null && cur.activeSection == NavSection.TV_GUIDE -> NavSection.HOME
                !isTv && cur.activeSection == NavSection.HOME -> NavSection.TV_GUIDE
                else -> cur.activeSection
            }
            val effectiveSection = if (cur.modulesConfigured) {
                resolveEnabledSection(rawSection, cur.enabledModules, showOnDemandTab = cur.showOnDemandTab)
            } else {
                rawSection
            }
            cur.copy(
                isTvDevice = isTv,
                activeSection = effectiveSection,
                supportsHandheldPip = pipSupported,
                supportsTvPip = tvPipSupported,
                themeMode = defaultMode,
            )
        }
        castBridge.onDeviceFormFactorConfigured(isTv)
    }

    // ==================== NAVIGATION, ONBOARDING & PARENTAL SESSION ====================

    fun selectSection(section: NavSection) = selectSection(section, multiViewChannels = null)

    private fun selectSection(section: NavSection, multiViewChannels: List<ChannelEntity>?) {
        if (section != NavSection.RECORDINGS) jobs.cancel(HostLifecycleCoordinator.JOB_WATCH_RECORDING)
        val snap = uiStateHolder.value
        val effectiveSection = if (snap.modulesConfigured) {
            resolveEnabledSection(section, snap.enabledModules, showOnDemandTab = snap.showOnDemandTab)
        } else if (section == NavSection.VOD_LIBRARY && !snap.showOnDemandTab) {
            NavSection.TV_GUIDE
        } else {
            section
        }
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_NAV_SECTION, effectiveSection.name)
        val prev = uiStateHolder.value.activeSection
        if (effectiveSection != NavSection.SETTINGS && uiStateHolder.value.lanSetup.isActive) {
            lan.stopLanOnboarding()
        }
        if (prev == NavSection.MULTI_VIEW && effectiveSection != NavSection.MULTI_VIEW) {
            multiView.releaseMultiViewSlotsOnly()
        }
        if (prev != effectiveSection) {
            stopGuidePreview()
        }
        uiStateHolder.update {
            it.copy(
                activeSection = effectiveSection,
                pendingDirectoryFocusRestore = false,
                pendingContentFocusRestore = false,
            )
        }
        if (effectiveSection == NavSection.MULTI_VIEW) {
            val requested = multiViewChannels ?: uiStateHolder.value.multiView.tileChannels
            if (requested.isNotEmpty()) assignMultiViewChannels(requested)
        }
        if (effectiveSection == NavSection.VOD_LIBRARY) {
            ensureOnDemandTabLoaded()
        }
        if (effectiveSection == NavSection.SPORTS) {
            refreshSportsData(force = false)
            sports.startLiveSportsTicker()
        } else {
            sports.stopLiveTicker()
        }
    }

    fun selectSportsSubTab(tab: SportsSubTab) {
        uiStateHolder.update { it.copy(activeSportsTab = tab) }
        if (tab == SportsSubTab.GAME_HUB || tab == SportsSubTab.MY_TEAMS) {
            refreshSportsData(force = false)
        }
    }

    fun selectBucket(bucket: String?) {
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_SELECTED_BUCKET, bucket)
        uiStateHolder.update { it.copy(selectedBucket = bucket) }
    }

    fun setTvGuideGridMode(gridMode: Boolean) {
        prefs.edit { putBoolean("tv_guide_grid_mode", gridMode) }
        uiStateHolder.update { it.copy(tvGuideGridMode = gridMode) }
    }

    fun setTvGuideFavoritesOnly(favOnly: Boolean) {
        uiStateHolder.update { it.copy(tvGuideFavoritesOnly = favOnly) }
    }

    fun setDirectoryFavoritesOnly(favOnly: Boolean) {
        uiStateHolder.update { it.copy(directoryFavoritesOnly = favOnly) }
    }

    fun setShowUnhealthyFeeds(show: Boolean) {
        prefs.edit { putBoolean("show_unhealthy_feeds", show) }
        uiStateHolder.update { it.copy(showUnhealthyFeeds = show) }
    }

    fun consumePendingDirectoryFocusRestore() {
        uiStateHolder.update { it.copy(pendingDirectoryFocusRestore = false) }
    }

    fun consumePendingContentFocusRestore() {
        uiStateHolder.update { it.copy(pendingContentFocusRestore = false) }
    }

    fun openOnboardingWizard(startStep: Int = 0) {
        if (uiStateHolder.value.isMutationRestricted) return selectSection(NavSection.SETTINGS)
        stopGuidePreview()
        uiStateHolder.update {
            it.copy(
                showOnboardingOverlay = true,
                onboardingInitialStep = startStep.coerceIn(0, 7),
                onboardingInitialStepKind = null,
                onboardingCanDismiss = true,
            )
        }
    }

    fun openOnboardingWizard(step: OnboardingStepKind) {
        val st = uiStateHolder.value
        if (st.isMutationRestricted) return selectSection(NavSection.SETTINGS)
        stopGuidePreview()
        val steps = resolveOnboardingSteps(st.enabledModules)
        val resolvedIdx = steps.indexOf(step).let { if (it >= 0) it else 0 }
        uiStateHolder.update {
            it.copy(
                showOnboardingOverlay = true,
                onboardingInitialStep = resolvedIdx,
                onboardingInitialStepKind = step,
                onboardingCanDismiss = true,
            )
        }
    }

    fun openChannelSearch(query: String) {
        val trimmed = query.trim()
        setDirectorySearchQuery(trimmed)
        uiStateHolder.update {
            it.copy(
                guideSearchQuery = trimmed,
                guideSearchRequestSeq = it.guideSearchRequestSeq + 1L,
            )
        }
        selectSection(NavSection.TV_GUIDE)
    }

    /** VP1-01: Opens TV Guide search modal unconditionally even when the query is blank. */
    fun openGuideSearchModal() {
        val seed = uiStateHolder.value.guideSearchQuery.ifBlank { uiStateHolder.value.directorySearchQuery }
        openChannelSearch(seed)
    }

    fun clearGuideSearchQuery() {
        if (uiStateHolder.value.guideSearchQuery.isNotEmpty()) {
            uiStateHolder.update { it.copy(guideSearchQuery = "") }
        }
    }

    /** H58: Marks the current guide-search open request as consumed so re-entering Guide does not reopen the modal. */
    fun consumeGuideSearchRequest() {
        val st = uiStateHolder.value
        if (st.guideSearchConsumedSeq < st.guideSearchRequestSeq) {
            uiStateHolder.update { it.copy(guideSearchConsumedSeq = it.guideSearchRequestSeq) }
        }
    }

    fun focusChannelInGuide(channelId: String) {
        val cleanId = channelId.trim()
        if (cleanId.isEmpty()) return
        uiStateHolder.update { cur ->
            val target = cur.visibleChannels.firstOrNull { it.channelId == cleanId } ?: return@update cur
            val effBucket = cur.channelPrefs[cleanId]?.customGroup?.takeIf { it.isNotBlank() } ?: target.bucket
            val clearBucket = cur.selectedBucket != null && cur.selectedBucket != effBucket
            val clearFavs = cur.tvGuideFavoritesOnly && cleanId !in cur.favoriteChannelIds
            cur.copy(
                selectedBucket = if (clearBucket) null else cur.selectedBucket,
                tvGuideFavoritesOnly = if (clearFavs) false else cur.tvGuideFavoritesOnly,
                tvGuideReplaysOnly = false,
                replayWindowProgramsByChannelId = if (cur.tvGuideReplaysOnly) emptyMap() else cur.replayWindowProgramsByChannelId,
                lastReturnedChannelId = cleanId,
                lastReturnedProgramStartSec = null,
                pendingDirectoryFocusRestore = true,
                returnToDirectoryFocusSeq = cur.returnToDirectoryFocusSeq + 1,
            )
        }
    }

    fun finishOnboarding() {
        lan.stopLanOnboarding()
        prefs.edit { putBoolean("onboarding_completed", true) }
        uiStateHolder.update { cur ->
            val nextSection = resolveEnabledSection(cur.activeSection, cur.enabledModules, showOnDemandTab = cur.showOnDemandTab)
            cur.copy(
                onboardingCompleted = true,
                showOnboardingOverlay = false,
                onboardingCanDismiss = true,
                activeSection = nextSection,
            )
        }
        val mods = uiStateHolder.value.enabledModules
        if (mods.iptvLive) {
            catalogProjection.reclassifyLocalChannelsAsync()
        }
        if (mods.effectiveSports) {
            refreshSportsData(force = false)
        }
        deepLinks.maybeExecutePendingDeepLink()
    }

    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
        catalogProjection.rawEnabledChannelsById[channel.channelId]
            ?: catalogProjection.enabledChannelsById[channel.channelId]
            ?: channel

    internal fun canAccessOfflineDownload(
        entry: VodDownloadEntity,
        state: MainUiState = uiStateHolder.value,
    ): Boolean = parentalSession.canAccessOfflineDownload(entry, state)

    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules = uiStateHolder.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = uiStateHolder.value.channelPrefs,
        profile: UserProfileEntity = uiStateHolder.value.activeProfile,
    ): Boolean = parentalSession.allowsChannelWithPrefs(channel, rules, channelPrefs, profile)

    fun isChannelAllowedByParental(channel: ChannelEntity): Boolean =
        allowsChannelWithPrefs(channel, uiStateHolder.value.parent, uiStateHolder.value.channelPrefs, uiStateHolder.value.activeProfile)

    fun isTargetAllowedByRules(
        target: ActivePlaybackTarget?,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = uiStateHolder.value.channelPrefs,
        profile: UserProfileEntity = uiStateHolder.value.activeProfile,
    ): Boolean = parentalSession.isTargetAllowedByRules(target, rules, channelPrefs, profile)

    fun canEnterPictureInPicture(): Boolean = parentalSession.canEnterPictureInPicture()
    fun relockOnHostDeactivated() = parentalSession.relockOnHostDeactivated()
    fun relockForPictureInPicture() = parentalSession.relockForPictureInPicture()
    fun setInPictureInPictureMode(inPip: Boolean) = parentalSession.setInPictureInPictureMode(inPip)
    fun openWatchlistEntry(entry: VodWatchlistItem) = parentalSession.openWatchlistEntry(entry)

    @Throws(Exception::class)
    suspend fun submitParentPin(pin: String, create: Boolean): String? = parentalSession.submitParentPin(pin, create)
    fun isParentalStoreIntegrityFailed(): Boolean = parental.integrityFailed()
    fun unlockParentalWithBiometric() = parentalSession.unlockParentalWithBiometric()
    fun changeParentRules(rules: ParentRules) = parentalSession.changeParentRules(rules)
    fun disableParentalControls() = parentalSession.disableParentalControls()
    fun lockParentalControls() = parentalSession.lockParentalControls()

    // ==================== EPG, GUIDE & SEARCH ====================

    @Throws(Exception::class)
    suspend fun loadProgramsForWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = epgGuide.loadProgramsForWindow(channels, windowStartSec, windowEndSec)

    suspend fun loadChannelCatchupPrograms(channel: ChannelEntity): List<EpgProgramEntity> =
        epgGuide.loadChannelCatchupPrograms(channel)

    fun refreshGuideHealth() = epgGuide.refreshGuideHealth()
    fun setTvGuideReplaysOnly(replaysOnly: Boolean) = epgGuide.setTvGuideReplaysOnly(replaysOnly)
    fun setDirectorySearchQuery(q: String) = epgGuide.setDirectorySearchQuery(q)

    suspend fun runSavedGuideSearch(owner: String, search: SavedGuideSearch, limit: Int = 150): List<EpgSearchResult> =
        epgGuide.runSavedGuideSearch(owner, search, limit)

    @Throws(Exception::class)
    suspend fun searchGuidePrograms(
        query: String,
        includeCatchupDays: Int = 7,
        limit: Int = 150,
    ): List<EpgSearchResult> = epgGuide.searchGuidePrograms(query, includeCatchupDays, limit)

    suspend fun searchLiveNowMatches(
        query: String,
        limit: Int = 60,
    ): List<LiveNowSearchHit> = epgGuide.searchLiveNowMatches(query, limit)

    suspend fun searchGuideChannels(query: String, limit: Int = 80): List<ChannelEntity> =
        epgGuide.searchGuideChannels(query, limit)

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> =
        epgGuide.searchEpgChannels(query, limit)

    // ==================== CATALOG, FAVORITES & CHANNEL PREFS ====================

    fun toggleFavorite(channelId: String, channelTitle: String = "") =
        catalogProjection.toggleFavorite(channelId, channelTitle)
    fun moveFavoriteOrder(channelId: String, delta: Int) = catalogProjection.moveFavoriteOrder(channelId, delta)
    fun toggleGroupHidden(groupKey: String) = catalogProjection.toggleGroupHidden(groupKey)
    fun moveGroupOrder(groupKey: String, delta: Int) = catalogProjection.moveGroupOrder(groupKey, delta)
    fun setChannelHidden(channelId: String, hidden: Boolean, title: String = "") =
        catalogProjection.setChannelHidden(channelId, hidden, title)
    fun setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) =
        catalogProjection.setChannelDecoderOverride(channelId, mode)
    fun setChannelEpgOffset(channelId: String, offsetMinutes: Int) =
        catalogProjection.setChannelEpgOffset(channelId, offsetMinutes)
    fun setChannelAudioModeOverride(channelId: String, mode: AudioOutputMode?) =
        catalogProjection.setChannelAudioModeOverride(channelId, mode)
    fun setChannelAudioOffsetMs(channelId: String, offsetMs: Int) =
        catalogProjection.setChannelAudioOffsetMs(channelId, offsetMs)
    fun setChannelCustomEpgTvgId(channelId: String, customTvgId: String) =
        catalogProjection.setChannelCustomEpgTvgId(channelId, customTvgId)
    fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState = uiStateHolder.value): String =
        catalogProjection.resolveDisplayChannelTitle(channel, state)
    fun renameChannel(channelId: String, customTitle: String?) = catalogProjection.renameChannel(channelId, customTitle)
    fun assignChannelCustomGroup(channelId: String, customGroup: String?) =
        catalogProjection.assignChannelCustomGroup(channelId, customGroup)
    fun editChannelGrouping(profileId: String, edit: ChannelGrouping.Edit) =
        catalogProjection.editChannelGrouping(profileId, edit)
    fun setChannelBackupChannelId(channelId: String, backupChannelId: String?) =
        catalogProjection.setChannelBackupChannelId(channelId, backupChannelId)
    fun moveChannelOrder(channelId: String, delta: Int) = catalogProjection.moveChannelOrder(channelId, delta)

    // ==================== SOURCES, SYNC & SPORTS ====================

    suspend fun discoverHdHomeRunTuners(): List<DiscoveredHdHomeRunTuner> = sync.discoverHdHomeRunTuners()
    suspend fun testDispatcharrConnection(
        rawUrl: String,
        profile: String,
        username: String,
        password: String,
        apiUsername: String = "",
        apiPassword: String = "",
        apiToken: String = "",
    ): DispatcharrProbeResult = sync.testDispatcharrConnection(
        rawUrl = rawUrl,
        profile = profile,
        username = username,
        password = password,
        apiUsername = apiUsername,
        apiPassword = apiPassword,
        apiToken = apiToken,
    )
    suspend fun discoverDispatcharrServers(): List<DiscoveredDispatcharr> = sync.discoverDispatcharrServers()
    suspend fun probeHdHomeRunBase(rawBase: String): HdHomeRunDiscoverInfo? = sync.probeHdHomeRunBase(rawBase)
    @Throws(Exception::class)
    suspend fun fetchSourceAvailableGroups(sourceId: String): List<SourceGroupSummary> = sync.fetchSourceAvailableGroups(sourceId)
    fun updateSourceIncludedGroups(sourceId: String, selectedGroups: Collection<String>) =
        sync.updateSourceIncludedGroups(sourceId, selectedGroups)
    fun addExtraEpgSource(name: String, url: String): String? = sync.addExtraEpgSource(name, url)
    fun toggleExtraEpgSource(id: String) = sync.toggleExtraEpgSource(id)
    fun deleteExtraEpgSource(id: String) = sync.deleteExtraEpgSource(id)
    fun syncExtraEpgSourcesNow() = sync.syncExtraEpgSourcesNow()
    fun syncEpgOnlyNow() = sync.syncEpgOnlyNow()
    fun setSourceCatchupOffsetMinutes(sourceId: String, offsetMinutes: Int) =
        sync.setSourceCatchupOffsetMinutes(sourceId, offsetMinutes)
    fun syncAllSources() = sync.syncAllSources()
    fun syncSingleSource(sourceId: String) = sync.syncSingleSource(sourceId)
    fun saveSourceAndSync(source: PlaylistSourceEntity, secrets: SourceSecrets, onSaved: (Boolean) -> Unit = {}) =
        sync.saveSourceAndSync(source, secrets, onSaved)
    fun deleteSource(sourceId: String) = sync.deleteSource(sourceId)
    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) = sync.toggleSourceEnabled(source, enabled)

    fun toggleRegionSelection(region: String) = sports.toggleRegionSelection(region)
    fun toggleMetroSelection(metroKey: String) = sports.toggleMetroSelection(metroKey)
    fun toggleLeagueSelection(leagueKey: String) = sports.toggleLeagueSelection(leagueKey)
    fun setEnabledLeagues(leagues: Set<String>) = sports.setEnabledLeagues(leagues)
    fun selectLeague(leagueKey: String) = sports.selectLeague(leagueKey)
    fun selectSubfilter(subfilter: String) = sports.selectSubfilter(subfilter)
    fun toggleMyTeamEnabled(teamKey: String, enabled: Boolean) = sports.toggleMyTeamEnabled(teamKey, enabled)
    fun setScoreAlertsEnabled(enabled: Boolean) = sports.setScoreAlertsEnabled(enabled)
    fun setScoreAlertsSpoilerSafe(spoilerSafe: Boolean) = sports.setScoreAlertsSpoilerSafe(spoilerSafe)
    fun dismissScoreAlert() = sports.dismissScoreAlert()
    fun refreshSportsData(force: Boolean = false) = sports.refreshSportsData(force)
    fun loadLeagueStandings(
        sportSlug: String,
        leagueSlug: String,
        forceRefresh: Boolean = false,
    ): Job? = sports.loadLeagueStandings(sportSlug, leagueSlug, forceRefresh)
    fun loadGameBoxScore(
        sportSlug: String,
        leagueSlug: String,
        eventId: String,
        forceRefresh: Boolean = false,
    ): Job? = sports.loadGameBoxScore(sportSlug, leagueSlug, eventId, forceRefresh)

    // ==================== DVR & RECORDINGS ====================

    @Throws(Exception::class)
    suspend fun addRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = uiStateHolder.value.dvrPrePaddingMin,
        postPaddingMin: Int = uiStateHolder.value.dvrPostPaddingMin,
    ): String? {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return str(VmStringKey.ERR_DVR_MODULE_DISABLED)
        return dvr.addRecording(channel, title, startMs, endMs, prePaddingMin, postPaddingMin)
    }

    fun canRecordAndWatch(channel: ChannelEntity, desktop: Boolean): Boolean =
        singlePlayback.canRecordAndWatch(channel, desktop)

    fun recordAndWatch(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        postPadding: Int,
        desktop: Boolean,
        unavailableMessage: String,
    ) = singlePlayback.recordAndWatch(channel, title, startMs, endMs, postPadding, desktop, unavailableMessage)

    fun setDvrSafTreeUri(uri: String?) = dvr.setDvrSafTreeUri(uri)
    fun setDvrPadding(preMin: Int, postMin: Int) = dvr.setDvrPadding(preMin, postMin)
    fun setCommercialSkipMode(mode: CommercialSkipMode) = dvr.setCommercialSkipMode(mode)
    fun setCommercialJumpSeconds(sec: Int) = dvr.setCommercialJumpSeconds(sec)
    fun syncSharedNasDvrLibrary(silent: Boolean = false) {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return
        dvr.syncSharedNasDvrLibrary(silent)
    }
    fun resolveRecordingPlaybackUriStrings(item: Recording): List<String> = dvr.resolveRecordingPlaybackUris(item)
    fun canChasePlayRecording(item: Recording): Boolean = dvr.canChasePlayRecording(item)
    fun canAccessRecording(item: Recording): Boolean = dvr.canAccessRecording(item)
    fun canAccessDispatcharrRecording(item: DispatcharrServerRecording): Boolean = dvr.canAccessDispatcharrRecording(item)
    fun stopRecording(item: Recording) = dvr.stopRecording(item)
    fun removeRecording(item: Recording) = dvr.removeRecording(item)
    fun confirmForceRemoveRecordingFromList() = dvr.confirmForceRemoveRecordingFromList()
    fun dismissForceRemoveRecording() = dvr.dismissForceRemoveRecording()
    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean =
        uiStateHolder.value.enabledModules.effectiveDvr && dvr.canRecordOnDispatcharr(channel)
    fun refreshDispatcharrDvr(silent: Boolean = true) {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return
        dvr.refreshDispatcharrDvr(silent)
    }
    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = uiStateHolder.value.dvrPrePaddingMin,
        postPaddingMin: Int = uiStateHolder.value.dvrPostPaddingMin,
    ): String? {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return str(VmStringKey.ERR_DVR_MODULE_DISABLED)
        return dvr.scheduleDispatcharrRecording(channel, title, startMs, endMs, prePaddingMin, postPaddingMin)
    }
    fun stopDispatcharrRecording(rec: DispatcharrServerRecording) = dvr.stopDispatcharrRecording(rec)
    fun deleteDispatcharrRecording(rec: DispatcharrServerRecording) = dvr.deleteDispatcharrRecording(rec)
    @Throws(Exception::class)
    suspend fun resolveDispatcharrRecordingPlayback(
        rec: DispatcharrServerRecording,
    ): Triple<String, Map<String, String>, String>? = dvr.resolveDispatcharrRecordingPlayback(rec)
    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return
        dvr.addAutoDvrRule(label, ruleType, matchQuery, channelId, prePad, postPad)
    }
    fun addMyTeamsAutoDvrRules() {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return
        dvr.addMyTeamsAutoDvrRules()
    }
    fun toggleAutoDvrRule(id: String, enabled: Boolean) = dvr.toggleAutoDvrRule(id, enabled)
    fun deleteAutoDvrRule(id: String) = dvr.deleteAutoDvrRule(id)
    fun evaluateAutoDvrRules() {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return
        dvr.evaluateAutoDvrRules()
    }
    fun saveSmbDvrConfig(
        enabled: Boolean,
        host: String,
        share: String,
        subdir: String,
        username: String,
        password: String,
        keepExistingPassword: Boolean,
        domain: String = "",
        allowUnencryptedSmb2Fallback: Boolean = false,
    ) = dvr.saveSmbDvrConfig(
        enabled = enabled,
        host = host,
        share = share,
        subdir = subdir,
        username = username,
        password = password,
        keepExistingPassword = keepExistingPassword,
        domain = domain,
        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
    )
    fun testSmbDvrConnection(
        host: String = uiStateHolder.value.smbDvr.host,
        share: String = uiStateHolder.value.smbDvr.share,
        subdir: String = uiStateHolder.value.smbDvr.subdir,
        username: String = uiStateHolder.value.smbDvr.username,
        password: String = "",
        keepExistingPassword: Boolean = true,
        domain: String = uiStateHolder.value.smbDvr.domain,
        allowUnencryptedSmb2Fallback: Boolean = uiStateHolder.value.smbDvr.allowUnencryptedSmb2Fallback,
    ) = dvr.testSmbDvrConnection(
        host = host,
        share = share,
        subdir = subdir,
        username = username,
        password = password,
        keepExistingPassword = keepExistingPassword,
        domain = domain,
        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
    )
    fun clearSmbDvrConfig(onCleared: (Boolean) -> Unit = {}) = dvr.clearSmbDvrConfig(onCleared)

    // ==================== SINGLE PLAYER, PREVIEW & WATCH PROGRESS ====================

    fun recordingWillInterruptViewing(channel: ChannelEntity): Boolean =
        singlePlayback.recordingWillInterruptViewing(channel)
    fun liveRequest(channel: ChannelEntity, backup: Boolean = false, preparingSinglePlayer: Boolean = false): ResolvedPlaybackRequest? =
        singlePlayback.liveRequest(channel, backup, preparingSinglePlayer)
    fun liveRequestCandidates(
        channel: ChannelEntity,
        preferredDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): List<ResolvedPlaybackRequest> = singlePlayback.liveRequestCandidates(channel, preferredDnsIndex, preparingSinglePlayer)
    fun liveRequestAtDnsIndex(
        channel: ChannelEntity,
        backupDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? = singlePlayback.liveRequestAtDnsIndex(channel, backupDnsIndex, preparingSinglePlayer)

    fun previewChannelInGuide(channel: ChannelEntity) = singlePlayback.previewChannelInGuide(channel)
    fun stopGuidePreview() = singlePlayback.stopGuidePreview(restoreDirectoryFocus = false)
    fun stopGuidePreview(restoreDirectoryFocus: Boolean) = singlePlayback.stopGuidePreview(restoreDirectoryFocus)

    fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption> = emptyList(),
        activeFeedIdx: Int = 0,
        gameId: String? = null,
        originTeamKey: String? = null,
        guideProgramStartSec: Long? = null,
    ) = singlePlayback.openChannelInSinglePlayer(channel, feedOptions, activeFeedIdx, gameId, originTeamKey, guideProgramStartSec)

    fun openGameInSinglePlayer(
        game: GameEventItem,
        feedIndex: Int = 0,
        originTeamKey: String? = null,
    ) = singlePlayback.openGameInSinglePlayer(game, feedIndex, originTeamKey)

    fun openGameReplayIfAvailable(game: GameEventItem, originTeamKey: String? = null) =
        singlePlayback.openGameReplayIfAvailable(game, originTeamKey)

    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) = singlePlayback.openCatchupProgram(channel, program, gameId, originTeamKey, startOver, overrideStartPositionMs)

    fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) = singlePlayback.openSportsReplay(replay, gameId, originTeamKey, startOver, overrideStartPositionMs)

    fun startOverCurrentProgram() = singlePlayback.startOverCurrentProgram()
    fun setPlaybackSpeed(speed: Float) = singlePlayback.setPlaybackSpeed(speed)
    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot? =
        singlePlayback.captureCurrentDiagnostics(slotIndex)

    internal fun hasReachedWatchedThreshold(
        positionMs: Long,
        durationMs: Long,
        thresholdPercent: Int = uiStateHolder.value.watchedThresholdPercent,
    ): Boolean = singlePlayback.hasReachedWatchedThreshold(positionMs, durationMs, thresholdPercent)

    internal fun applyRewindOnResume(
        resumePositionMs: Long,
        rewindSec: Int = uiStateHolder.value.rewindOnResumeSec,
    ): Long = singlePlayback.applyRewindOnResume(resumePositionMs, rewindSec)

    fun computeEffectiveResumePositionMs(
        resumePositionMs: Long,
        durationMs: Long = 0L,
    ): Long = singlePlayback.computeEffectiveResumePositionMs(resumePositionMs, durationMs)

    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? =
        singlePlayback.getSavedWatchProgress(itemType, itemId)
    fun getSavedWatchProgressMs(itemType: String, itemId: String): Long =
        singlePlayback.getSavedWatchProgressMs(itemType, itemId)

    fun saveRecordingWatchProgress(
        recording: Recording,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
        profileId: String = uiStateHolder.value.activeProfile.id,
    ) = singlePlayback.saveRecordingWatchProgress(recording, positionMs, durationMs, partIndex, partPositionMs, isLastPart, profileId)

    /** Persists external-player return progress on [ioDispatcher] (`APP-P2-7`). */
    fun recordExternalWatchProgress(
        profileId: String,
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean,
        legacyKey: String? = null,
    ) = singlePlayback.recordExternalWatchProgress(
        profileId = profileId,
        itemType = itemType,
        itemId = itemId,
        title = title,
        channelId = channelId,
        positionMs = positionMs,
        durationMs = durationMs,
        completed = completed,
        legacyKey = legacyKey,
    )

    fun clearWatchProgress(itemKey: String, profileId: String = uiStateHolder.value.activeProfile.id) =
        singlePlayback.clearWatchProgress(itemKey, profileId)

    fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? =
        singlePlayback.mediaPipelines.findResidentIptvVodMatch(st, itemId)

    fun canPromoteHomeResume(item: PlaybackProgressEntity): Boolean = singlePlayback.canPromoteHomeResume(item)
    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean = false) =
        singlePlayback.openContinueWatchingItem(item, startOver)

    fun zapChannel(delta: Int) = singlePlayback.zapChannel(delta)
    fun recallLastChannel() = singlePlayback.recallLastChannel()
    fun jumpToChannelNumber(number: Int) { singlePlayback.jumpToChannelNumber(number.toString()) }
    fun jumpToChannelNumber(numberStr: String): ChannelEntity? = singlePlayback.jumpToChannelNumber(numberStr)
    fun channelNumberMatches(numberStr: String): List<ChannelEntity> = singlePlayback.channelNumberMatches(numberStr)
    fun getActiveChannelNavigationList(): List<ChannelEntity> = singlePlayback.getActiveChannelNavigationList()
    fun switchFeedInPlayer(feedIndex: Int) = singlePlayback.switchFeedInPlayer(feedIndex)
    fun closeSinglePlayer() = singlePlayback.closeSinglePlayer(resumeGuidePreview = false)
    fun closeSinglePlayer(resumeGuidePreview: Boolean) = singlePlayback.closeSinglePlayer(resumeGuidePreview)
    fun togglePauseSinglePlayer() = singlePlayback.togglePauseSinglePlayer()
    fun resumeSinglePlayerIfPaused() = singlePlayback.resumeSinglePlayerIfPaused()
    fun pauseSinglePlayerIfPlaying() = singlePlayback.pauseSinglePlayerIfPlaying()
    fun playerTitlePosition(local: Long): Long = singlePlayback.playerTitlePosition(local)
    fun playerTitleDuration(local: Long): Long = singlePlayback.playerTitleDuration(local)
    fun seekToSinglePlayer(positionMs: Long) = singlePlayback.seekToSinglePlayer(positionMs)
    fun seekRelativeSinglePlayer(deltaMs: Long) = singlePlayback.seekRelativeSinglePlayer(deltaMs)
    fun jumpToLiveEdge() = singlePlayback.jumpToLiveEdge()
    fun getLiveBehindOffsetMs(): Long = singlePlayback.getLiveBehindOffsetMs()
    fun jumpToLiveEdgeSinglePlayer() = singlePlayback.jumpToLiveEdgeSinglePlayer()
    fun shouldContinueBackgroundLiveAudio(): Boolean = singlePlayback.shouldContinueBackgroundLiveAudio()
    fun toggleBackgroundLiveAudioPause(): Boolean = singlePlayback.toggleBackgroundLiveAudioPause()
    fun stopBackgroundLiveAudio() = singlePlayback.stopBackgroundLiveAudio()
    fun cycleAspectMode() = singlePlayback.cycleAspectMode()
    fun refreshTrackOptions(slotIndex: Int = 0) = singlePlayback.refreshTrackOptions(slotIndex)
    fun selectAudioTrack(option: MediaTrackOption) = singlePlayback.selectAudioTrack(option)
    fun activateAddedPlexSubtitle(item: PlexMediaItem, streamId: Long, session: String) =
        singlePlayback.activateAddedPlexSubtitle(item, streamId, session)
    fun selectSubtitleTrack(option: MediaTrackOption?) = singlePlayback.selectSubtitleTrack(option)
    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) = singlePlayback.switchSinglePlayerDecoder(mode)
    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) =
        singlePlayback.retryCurrentStream(forceSoftwareDecoder, resumePlayback)
    fun tryNextBackupFeed() = singlePlayback.tryNextBackupFeed()
    fun resolveCurrentPlaybackRequestCandidates(
        target: ActivePlaybackTarget?,
    ): Pair<List<ResolvedPlaybackRequest>, String>? = singlePlayback.resolveCurrentPlaybackRequestCandidates(target)
    fun resolveCurrentPlaybackRequest(target: ActivePlaybackTarget?): Pair<ResolvedPlaybackRequest, String>? =
        singlePlayback.resolveCurrentPlaybackRequest(target)

    fun hasAcknowledgedExternalPlayerWarning(): Boolean =
        prefs.getBoolean(DialbirdStoreKeys.PREF_EXTERNAL_PLAYER_DISCLOSURE_ACK, false)

    fun acknowledgeExternalPlayerWarning() {
        if (!ParentalGate.allowsExternalHandoff(uiStateHolder.value.effectiveParentRules)) return
        prefs.edit { putBoolean(DialbirdStoreKeys.PREF_EXTERNAL_PLAYER_DISCLOSURE_ACK, true) }
    }

    fun playManualCatchup(
        channel: ChannelEntity,
        startEpochSec: Long,
        durationMinutes: Int = 120,
    ) = singlePlayback.playManualCatchup(channel, startEpochSec, durationMinutes)

    fun isChannelOrSourceCatchupCapable(channel: ChannelEntity, state: MainUiState = uiStateHolder.value): Boolean =
        singlePlayback.isChannelOrSourceCatchupCapable(channel, state)

    fun resolveCatchupWithSyntheticFallback(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        nowEpochSec: Long = storePlatform.currentTimeMs() / 1000L,
        useBackupDns: Boolean = false,
        catchupOffsetMinutes: Int = 0,
    ): ResolvedPlaybackRequest? = singlePlayback.resolveCatchupWithSyntheticFallback(
        channel, program, source, secrets, nowEpochSec, useBackupDns, catchupOffsetMinutes,
    )

    fun resolveCatchupWithSyntheticFallbackAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        nowEpochSec: Long = storePlatform.currentTimeMs() / 1000L,
        backupDnsIndex: Int = 0,
        catchupOffsetMinutes: Int = 0,
    ): ResolvedPlaybackRequest? = singlePlayback.resolveCatchupWithSyntheticFallbackAtDnsIndex(
        channel, program, source, secrets, nowEpochSec, backupDnsIndex, catchupOffsetMinutes,
    )

    fun playSyntheticCatchup(
        channel: ChannelEntity,
        program: EpgProgramEntity? = null,
        startEpochSec: Long = (storePlatform.currentTimeMs() / 1000L) - 3600L,
        durationMinutes: Int = 60,
    ) = singlePlayback.playSyntheticCatchup(channel, program, startEpochSec, durationMinutes)

    fun buildChannelStreamVariants(
        channel: ChannelEntity,
        state: MainUiState = uiStateHolder.value,
    ): List<StreamVariantOption> = singlePlayback.buildChannelStreamVariants(channel, state)

    fun switchActiveChannelStreamVariant(variantKeyOrUrl: String): Boolean =
        singlePlayback.switchActiveChannelStreamVariant(variantKeyOrUrl)

    fun getAdjacentSeriesEpisodes(): List<ActiveSeriesEpisodeOption> = singlePlayback.getAdjacentSeriesEpisodes()
    fun switchActiveSeriesEpisode(episode: ActiveSeriesEpisodeOption): Boolean =
        singlePlayback.switchActiveSeriesEpisode(episode.episodeId)
    fun switchActiveSeriesEpisode(episode: VodEpisodeItem): Boolean =
        singlePlayback.switchActiveSeriesEpisode(episode.id)
    fun switchActiveSeriesEpisode(episodeId: String): Boolean =
        singlePlayback.switchActiveSeriesEpisode(episodeId)

    fun confirmUpNextNow() = singlePlayback.confirmUpNextNow()
    fun cancelUpNextCountdown() = singlePlayback.cancelUpNextCountdown()
    fun playNextEpisode() = singlePlayback.playNextEpisode()

    fun activeSkipSegment(positionMs: Long): JellyfinMediaSegment? = jellyfin.activeSkipSegment(positionMs)
    fun skipActiveMediaSegment() = singlePlayback.skipActiveMediaSegment()
    fun buildActivePlexSeekPreview(positionMs: Long): JellyfinTrickplayTileSpec? =
        singlePlayback.buildActivePlexSeekPreview(positionMs)
    fun buildActiveJellyfinTrickplayTileSpec(positionMs: Long): JellyfinTrickplayTileSpec? =
        jellyfin.buildActiveTrickplayTileSpec(positionMs)
    fun setJellyfinSkipSegmentMode(mode: JellyfinSkipSegmentMode) = jellyfin.setSkipSegmentMode(mode)
    fun evaluateJellyfinAutoSkipAtPosition(positionMs: Long): JellyfinMediaSegment? =
        singlePlayback.evaluateJellyfinAutoSkipAtPosition(positionMs)

    // ==================== CAST DELEGATION ====================

    fun hasAcknowledgedCastWarning(): Boolean = castBridge.hasAcknowledgedCastWarning()
    fun acknowledgeCastWarning() = castBridge.acknowledgeCastWarning()
    fun confirmCastCredentialWarning() = castBridge.confirmCastCredentialWarning()
    fun cancelCastCredentialWarning() = castBridge.cancelCastCredentialWarning()
    fun toggleCastPlayPause() = castBridge.toggleCastPlayPause()
    fun seekCastRelative(deltaMs: Long) = castBridge.seekCastRelative(deltaMs)
    fun seekCastTo(positionMs: Long) = castBridge.seekCastTo(positionMs)
    fun adjustCastVolume(delta: Double) = castBridge.adjustCastVolume(delta)
    fun setCastVolume(volume: Double) = castBridge.setCastVolume(volume)
    fun toggleCastMute() = castBridge.toggleCastMute()
    fun openCastRemotePlayer() = castBridge.openCastRemotePlayer()
    fun playCastTargetLocally() = castBridge.playCastTargetLocally()
    fun disconnectCast() {
        castBridge.disconnectCast()
        singlePlayback.activeCastOwnerProfileId = null
    }

    // ==================== MULTI-VIEW ====================

    fun setMultiViewLayout(layout: String) = multiView.setMultiViewLayout(layout)
    fun autoFillMultiView() = multiView.autoFillMultiView()
    fun assignMultiViewChannels(requested: List<ChannelEntity>) = multiView.assignMultiViewChannels(requested)

    fun addGameToMultiView(game: GameEventItem, feedIndex: Int) {
        val state = uiStateHolder.value
        if (!game.isLive || !state.multiViewBudget.isMultiViewSupported || state.cast.isConnectingOrConnected) return
        val channelId = game.feeds.getOrNull(feedIndex)?.channelId ?: return
        val channel = state.allEnabledChannels.firstOrNull { it.channelId == channelId } ?: return
        if (channelId in state.unhealthyChannelIds || !allowsChannelWithPrefs(channel)) return
        val tiles = state.multiView.tileChannels
        if (tiles.any { it.channelId == channelId }) {
            selectSection(NavSection.MULTI_VIEW)
            return
        }
        val maxTiles = state.multiViewBudget.maxTilesForLayout(state.multiView.layout)
        if (tiles.size >= maxTiles) return showToast(str(VmStringKey.SPORTS_MULTIVIEW_FULL))
        val requested = tiles + channel
        val allows = parentalSession.compileChannelPredicate(state.parent, state.channelPrefs, state.activeProfile, state.sources)
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested,
            allEnabledChannels = state.allEnabledChannels.filter { it.channelId !in state.unhealthyChannelIds && allows(it) },
            sourcesById = state.sources.filter { it.enabled }.associateBy { it.id },
            maxTiles = maxTiles,
            accountBySource = state.multiViewBudget.accountBySource,
        )
        if (assigned.size != requested.size) return showToast(str(VmStringKey.ERR_MULTIVIEW_BUDGET_ALLOC))
        selectSection(NavSection.MULTI_VIEW, assigned)
    }

    fun retryMultiViewTile(
        tileIndex: Int,
        resetRecovery: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        preferExtAudio: Boolean = false,
    ) = multiView.retryMultiViewTile(tileIndex, resetRecovery, forcedFormat, preferExtAudio)
    fun addOrSwapMultiViewTile(tileIndex: Int, newChannel: ChannelEntity) = multiView.addOrSwapMultiViewTile(tileIndex, newChannel)
    fun swapMultiViewTile(tileIndex: Int, newChannel: ChannelEntity) = multiView.swapMultiViewTile(tileIndex, newChannel)
    fun focusMultiViewTile(tileIndex: Int) = multiView.focusMultiViewTile(tileIndex)
    fun setMultiViewSmartScaling(enabled: Boolean) = multiView.setMultiViewSmartScaling(enabled)
    fun releaseMultiViewPlayers() = multiView.releaseMultiViewPlayers()
    fun promoteMultiViewTileToFullscreen(tileIndex: Int) = multiView.promoteMultiViewTileToFullscreen(tileIndex)
    fun returnToMultiView() = multiView.returnToMultiView()
    fun saveCurrentMultiViewPreset(name: String) = multiView.saveCurrentMultiViewPreset(name)
    fun loadMultiViewPreset(preset: MultiViewPresetEntity) = multiView.loadMultiViewPreset(preset)
    fun deleteMultiViewPreset(id: String) = multiView.deleteMultiViewPreset(id)
    fun availableMultiViewLayoutPresets(
        budget: MultiViewBudget = uiStateHolder.value.multiViewBudget,
    ): List<MultiViewLayoutPreset> = multiView.availableLayoutPresets(budget)
    fun effectiveMultiViewMaxTiles(
        budget: MultiViewBudget = uiStateHolder.value.multiViewBudget,
        layout: String = uiStateHolder.value.multiView.layout,
    ): Int = budget.maxTilesForLayout(layout)
    fun setMultiViewLayoutPreset(preset: MultiViewLayoutPreset) = multiView.setMultiViewLayoutPreset(preset)
    fun focusAndZoomTileZeroRebuffer(tileIndex: Int, toggleZoom: Boolean = true) =
        multiView.focusAndZoomTileZeroRebuffer(tileIndex, toggleZoom)
    fun swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int) =
        multiView.swapFocusBetweenTilesZeroRebuffer(targetTileIndex)
    fun clearTileZoomZeroRebuffer() = multiView.clearTileZoomZeroRebuffer()
    fun liveMatchOptionsForTilePicker(): List<GameEventItem> = multiView.liveMatchOptionsForTilePicker()
    fun assignLiveMatchToTile(slotIndex: Int, game: GameEventItem, feedIndex: Int = 0): Boolean =
        multiView.assignLiveMatchToTile(slotIndex, game, feedIndex)
    fun assignChannelToTile(slotIndex: Int, channel: ChannelEntity): Boolean =
        multiView.assignChannelToTile(slotIndex, channel)

    // ==================== SETTINGS, LAN ONBOARDING & BACKUP ====================

    fun setUseDeviceLocalTimezone(useLocal: Boolean) = settings.setUseDeviceLocalTimezone(useLocal)
    fun setManualTimezoneId(tzId: String) = settings.setManualTimezoneId(tzId)
    fun setUse24HourTime(use24h: Boolean) = settings.setUse24HourTime(use24h)
    fun setAutoResumeLastChannel(enabled: Boolean) = settings.setAutoResumeLastChannel(enabled)
    fun setDefaultUserAgent(ua: String) = settings.setDefaultUserAgent(ua)
    fun setMultiViewDecoderCap(cap: Int) = multiView.setMultiViewDecoderCap(cap)
    fun setBgSyncEnabled(enabled: Boolean) = sync.setBgSyncEnabled(enabled)
    fun setBgSyncScope(scope: BackgroundSyncScope) = sync.setBgSyncScope(scope)
    fun setSyncOnLaunch(enabled: Boolean) = sync.setSyncOnLaunch(enabled)
    fun setSyncOnMetered(enabled: Boolean) = sync.setSyncOnMetered(enabled)
    fun setEpgRefreshIntervalHours(hours: Int) = sync.setEpgRefreshIntervalHours(hours)
    fun setStartupCatalogCacheEnabled(enabled: Boolean) = sync.setStartupCatalogCacheEnabled(enabled)
    fun clearStartupCatalogCache() = sync.clearStartupCatalogCache()
    fun setAfrMode(mode: AfrMode) = settings.setAfrMode(mode)
    fun setAfrSwitchDelayMs(delayMs: Int) = settings.setAfrSwitchDelayMs(delayMs)
    fun setLiveBufferProfile(profile: LiveBufferProfile) = settings.setLiveBufferProfile(profile)
    fun setAudioOutputMode(mode: AudioOutputMode) = settings.setAudioOutputMode(mode)
    fun setVideoDecoderMode(mode: VideoDecoderMode) = settings.setVideoDecoderMode(mode)
    fun setAbrPolicy(policy: AbrPolicy) = settings.setAbrPolicy(policy)
    fun setTunneledPlayback(enabled: Boolean) = settings.setTunneledPlayback(enabled)
    fun setAudioSyncOffsetMs(offsetMs: Int) = settings.setAudioSyncOffsetMs(offsetMs)
    fun setStereoDownmix(enabled: Boolean) = settings.setStereoDownmix(enabled)
    fun setBroadcastLoudnessMode(mode: BroadcastLoudnessMode) = settings.setBroadcastLoudnessMode(mode)
    fun setAfrScope(scope: AfrScope) = settings.setAfrScope(scope)
    fun setAutoPlayNextEpisode(enabled: Boolean) = settings.setAutoPlayNextEpisode(enabled)
    fun setPreferredVodAudioLang(langCode: String) = settings.setPreferredVodAudioLang(langCode)
    fun setPreferredVodSubtitleLang(langCode: String) = settings.setPreferredVodSubtitleLang(langCode)
    fun setEnabledAppModules(next: EnabledAppModules) = settings.setEnabledAppModules(next)
    fun setDoviProfile7Mode(mode: DoviProfile7Mode) = settings.setDoviProfile7Mode(mode)
    fun setPgsHdrBrightnessPercent(percent: Int) = settings.setPgsHdrBrightnessPercent(percent)
    fun setUseLibassForAss(enabled: Boolean) = settings.setUseLibassForAss(enabled)
    fun setForceTrueHdPassthrough(enabled: Boolean) = settings.setForceTrueHdPassthrough(enabled)
    fun setPlexAudioPassthroughCodecs(codecs: Set<PlexAudioPassthroughCodec>) =
        settings.setPlexAudioPassthroughCodecs(codecs)
    fun setPlexSubtitlePolicy(policy: PlexSubtitlePolicy) = settings.setPlexSubtitlePolicy(policy)
    fun setPreviewInGuide(enabled: Boolean) = settings.setPreviewInGuide(enabled)
    fun setAutoPreviewInGuide(enabled: Boolean) = settings.setAutoPreviewInGuide(enabled)
    fun setShowCornerClock(enabled: Boolean) = settings.setShowCornerClock(enabled)
    fun setInvertChannelUpDown(enabled: Boolean) = settings.setInvertChannelUpDown(enabled)
    fun setThemeMode(mode: AppThemeMode) = settings.setThemeMode(mode)
    fun setThemeLightStartMin(minuteOfDay: Int) = settings.setThemeLightStartMin(minuteOfDay)
    fun setThemeDarkStartMin(minuteOfDay: Int) = settings.setThemeDarkStartMin(minuteOfDay)
    fun setAppLanguage(tag: String) = settings.setAppLanguage(tag)
    fun setLiveTimeshiftSeconds(sec: Int) = settings.setLiveTimeshiftSeconds(sec)
    fun setRemoteKeyBindings(bindings: RemoteKeyBindings) = settings.setRemoteKeyBindings(bindings)
    fun resetRemoteKeyBindings() = setRemoteKeyBindings(RemoteKeyBindings())
    fun setCaptionStyle(style: CaptionStylePrefs) = uxPersonalization.setCaptionStyle(style)
    fun setVodCaptionOffsetMs(offsetMs: Long) = uxPersonalization.setVodCaptionOffsetMs(offsetMs)
    fun resetCaptionStyle() = uxPersonalization.resetCaptionStyle()
    fun setShowStatsForNerds(show: Boolean) { uiStateHolder.update { it.copy(showStatsForNerds = show) } }
    fun toggleStatsForNerds() { uiStateHolder.update { it.copy(showStatsForNerds = !it.showStatsForNerds) } }
    fun setTvPipEnabled(enabled: Boolean) = settings.setTvPipEnabled(enabled)
    fun setBgAudioEnabled(enabled: Boolean) = settings.setBgAudioEnabled(enabled)
    fun setParentalIdleRelockMinutes(minutes: Int) = settings.setParentalIdleRelockMinutes(minutes)
    fun setBiometricParentalEnabled(enabled: Boolean) = settings.setBiometricParentalEnabled(enabled)
    fun handleBiometricKeyInvalidated() = settings.handleBiometricKeyInvalidated()
    fun setStrictHttpsCredentials(enabled: Boolean) = settings.setStrictHttpsCredentials(enabled)
    fun setAllowedCountries(codes: Set<String>) = settings.setAllowedCountries(codes)
    fun toggleAllowedCountry(code: String) = settings.toggleAllowedCountry(code)
    fun setCountryFilterIncludeUntagged(include: Boolean) = settings.setCountryFilterIncludeUntagged(include)
    fun setCountryFilterMode(mode: CountryFilterMode) = settings.setCountryFilterMode(mode)
    fun setTitleOptimizerEnabled(enabled: Boolean) = settings.setTitleOptimizerEnabled(enabled)
    fun setTitleOptimizerStripCountryPrefixes(strip: Boolean) = settings.setTitleOptimizerStripCountryPrefixes(strip)
    fun setTitleOptimizerWords(words: List<String>) = settings.setTitleOptimizerWords(words)
    fun resetTitleOptimizerWords() = settings.resetTitleOptimizerWords()
    fun setAudioGainPercent(percent: Int, channelId: String? = null) = settings.setAudioGainPercent(percent, channelId)
    fun setPlaybackEnginePreference(pref: PlaybackEnginePreference, channelId: String? = null) =
        settings.setPlaybackEnginePreference(pref, channelId)

    fun startLanOnboarding(
        cloneShareMode: Boolean = false,
        cloneIncludeCredentials: Boolean = false,
    ) = lan.startLanOnboarding(cloneShareMode, cloneIncludeCredentials)
    @Throws(Exception::class)
    suspend fun discoverLanCloneTvs(): List<DiscoveredCloneTv> = lan.discoverLanCloneTvs()
    @Throws(Exception::class)
    suspend fun probeLanCloneFingerprint(host: String, port: Int): String = lan.probeLanCloneFingerprint(host, port)
    @Throws(Exception::class)
    suspend fun pullLanCloneAndImport(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String = lan.pullLanCloneAndImport(host, port, pin, expectedFingerprintPrefix)

    @Throws(Exception::class)
    suspend fun pullLanCloneAndImportVerified(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
        typedVerificationCode: String,
    ): String = lan.pullLanCloneAndImport(host, port, pin, expectedFingerprintPrefix, typedVerificationCode)
    fun stopLanOnboarding() = lan.stopLanOnboarding()

    @Throws(Exception::class)
    suspend fun exportBackupJson(includeCredentials: Boolean, passphrase: String? = null): String =
        backupRestore.exportBackupJson(includeCredentials, passphrase)

    @Throws(Exception::class)
    suspend fun importBackupJson(
        rawJson: String,
        passphrase: String? = null,
        allowPlaintextCredentials: Boolean = false,
    ): String = backupRestore.importBackupJson(rawJson, passphrase, allowPlaintextCredentials)

    // ==================== TOASTS & HOST LIFECYCLE ====================

    fun setToastDismissPaused(paused: Boolean) = toasts.setToastDismissPaused(paused)
    fun showToast(msg: String, action: ToastAction? = null) = toasts.showToast(msg, action)
    fun invokeToastAction() = toasts.invokeToastAction()
    fun dismissToast() = toasts.dismissToast()

    fun setSleepTimerMinutes(minutes: Int?) = hostLifecycle.setSleepTimerMinutes(minutes)
    fun setPlayerEngineUnavailable(unavailable: Boolean) = hostLifecycle.setPlayerEngineUnavailable(unavailable)
    fun completeAfrResyncPauseNow() = hostLifecycle.completeAfrResyncPauseNow()
    fun applyAfrResyncPause(delayMs: Int) = hostLifecycle.applyAfrResyncPause(delayMs)
    fun onForegroundStart() = hostLifecycle.onForegroundStart()
    fun onBackgroundStop(
        keepLiveAudioAlive: Boolean = false,
        bgHandoffAttemptId: Long = 0L,
        keepPictureInPicture: Boolean = false,
    ) = hostLifecycle.onBackgroundStop(keepLiveAudioAlive, bgHandoffAttemptId, keepPictureInPicture)

    fun onPictureInPictureStoppedWhileBackgrounded() = hostLifecycle.onPictureInPictureStoppedWhileBackgrounded()

    /** H42: Desktop window focus hook to re-race stale Plex routes after roaming/sleep without full foreground reset. */
    fun onHostWindowRefocused() {
        plexController.onForeground()
    }
    fun setHostWindowHidden(hidden: Boolean) = hostLifecycle.setHostWindowHidden(hidden)
    fun onHostWindowHiddenToTray(playbackVisibleElsewhere: Boolean = false): Boolean =
        hostLifecycle.onHostWindowHiddenToTray(playbackVisibleElsewhere)
    fun onHostWindowShownFromTray() = hostLifecycle.onHostWindowShownFromTray()
    suspend fun runInProcessPeriodicRefresh(allowWhileBusy: Boolean): PeriodicRefreshOutcome =
        hostLifecycle.runInProcessPeriodicRefresh(allowWhileBusy)
    fun onBackgroundFgsPromotionFailed(failedAttemptId: Long) = hostLifecycle.onBackgroundFgsPromotionFailed(failedAttemptId)
    suspend fun flushShutdownStopReports(timeoutMs: Long = 1_500L) = hostLifecycle.flushShutdownStopReports(timeoutMs)
    fun onCleared() = hostLifecycle.onCleared()

    // ==================== ON-DEMAND: IPTV VOD, JELLYFIN & PLEX ====================

    fun jellyfinServerOrigin(): ParsedHttpUrl? = jellyfin.jellyfinServerOrigin()
    fun setIptvVodEnabled(enabled: Boolean) =
        settings.setEnabledAppModules(uiStateHolder.value.enabledModules.copy(iptvVod = enabled))
    fun selectOnDemandSource(sourceKey: String) = singlePlayback.mediaPipelines.selectOnDemandSource(sourceKey)
    fun ensureOnDemandTabLoaded() = singlePlayback.mediaPipelines.ensureOnDemandTabLoaded()
    fun selectIptvVodSource(sourceId: String) = vod.selectIptvVodSource(sourceId)
    fun selectIptvVodKind(kind: VodKind) = vod.selectIptvVodKind(kind)
    fun refreshActiveOnDemand() = singlePlayback.mediaPipelines.refreshActiveOnDemand()
    fun selectIptvVodCategory(categoryId: String, categoryName: String) = vod.selectIptvVodCategory(categoryId, categoryName)
    fun updateIptvVodSearchQuery(query: String) = vod.updateIptvVodSearchQuery(query)
    fun loadMoreIptvVodItems() = vod.loadMoreIptvVodItems()
    fun resolveVodCategoryName(item: VodCatalogItem, st: MainUiState = uiStateHolder.value): String =
        vod.resolveVodCategoryName(item, st)
    fun openIptvVodDetail(item: VodCatalogItem) = vod.openIptvVodDetail(item)
    fun dismissIptvVodDetail() = vod.dismissIptvVodDetail()

    fun openIptvVodPlayback(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        nextEpisode: VodEpisodeItem? = null,
        episodeQueue: List<VodEpisodeItem> = emptyList(),
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) = singlePlayback.mediaPipelines.openIptvVodPlayback(
        item, episode, nextEpisode, episodeQueue, startOver, overrideStartPositionMs,
    )

    fun startJellyfinQuickConnect(rawServerUrl: String) {
        if (!uiStateHolder.value.enabledModules.jellyfin) return
        jellyfin.startJellyfinQuickConnect(rawServerUrl)
    }
    fun cancelJellyfinQuickConnect() = jellyfin.cancelJellyfinQuickConnect()
    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) {
        if (!uiStateHolder.value.enabledModules.jellyfin) return
        jellyfin.signInJellyfinWithPassword(rawServerUrl, username, password)
    }
    fun setJellyfinMaxBitrateBps(bitrateBps: Int) = jellyfin.setJellyfinMaxBitrateBps(bitrateBps)
    fun disconnectJellyfin() {
        if (!parentalSession.requireUnlockedMutation()) return
        jellyfin.disconnectJellyfin()
    }
    fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState = uiStateHolder.value): String =
        jellyfin.resolveJellyfinViewName(item, st)
    fun loadJellyfinHome(forceRefresh: Boolean = false) {
        if (!uiStateHolder.value.enabledModules.jellyfin) return
        jellyfin.loadJellyfinHome(forceRefresh)
    }
    fun selectJellyfinView(viewId: String?) = jellyfin.selectJellyfinView(viewId)
    fun updateJellyfinSearchQuery(query: String) = jellyfin.updateJellyfinSearchQuery(query)
    fun loadMoreJellyfinBrowseItems() = jellyfin.loadMoreJellyfinBrowseItems()
    fun retryActiveJellyfinView() = jellyfin.retryActiveJellyfinView()
    fun openJellyfinDetail(item: JellyfinItem) = jellyfin.openJellyfinDetail(item)
    fun selectJellyfinSeason(seasonId: String) = jellyfin.selectJellyfinSeason(seasonId)
    fun dismissJellyfinDetail() = jellyfin.dismissJellyfinDetail()

    fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem? = null,
        episodeQueue: List<JellyfinItem> = emptyList(),
        startOver: Boolean = false,
        forceTranscode: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) = singlePlayback.mediaPipelines.openJellyfinPlayback(
        item, nextEpisode, episodeQueue, startOver, forceTranscode, overrideStartPositionMs,
    )

    fun startPlexPinAuth() {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.startPinAuth()
    }
    fun cancelPlexAuth() = plexController.cancelAuth()
    fun loadPlexHomeUsers() {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.loadHomeUsers()
    }

    @Throws(Exception::class)
    suspend fun switchPlexHomeUser(userUuid: String, pin: String? = null): Boolean {
        val st = uiStateHolder.value
        if (!st.enabledModules.plex) return false
        if (!st.allowsPlexHomeSwitchTo(userUuid)) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        return plexController.switchHomeUser(userUuid, pin)
    }

    fun switchPlexHomeUserAsync(userUuid: String, pin: String? = null) {
        val st = uiStateHolder.value
        if (!st.enabledModules.plex) return
        if (!st.allowsPlexHomeSwitchTo(userUuid)) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        jobs.launchTracked(parentScope) { plexController.switchHomeUser(userUuid, pin) }
    }

    @Throws(Exception::class)
    suspend fun configurePlexServerManually(
        baseUrl: String,
        token: String,
        serverName: String = "",
        machineId: String = "",
        allowSmbDirectPath: Boolean? = null,
        smbHostOverride: String? = null,
    ): Boolean = plexController.configurePlexServerManually(
        serverUrl = baseUrl,
        token = token,
        serverName = serverName,
        serverMachineId = machineId,
        allowSmbDirectPath = allowSmbDirectPath,
        smbHostOverride = smbHostOverride,
    )

    fun upsertPlexSmbMapping(mapping: PlexSmbPathMapping) = plexController.upsertSmbMapping(mapping)
    fun removePlexSmbMapping(mappingIdOrPrefix: String) = plexController.removeSmbMapping(mappingIdOrPrefix)
    fun updatePlexSmbCredentials(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ) = plexController.updateSmbCredentials(
        allowSmbDirectPath = allowSmbDirectPath,
        smbHostOverride = smbHostOverride,
        smbUsername = smbUsername,
        smbPassword = smbPassword,
        keepExistingPassword = keepExistingPassword,
        smbDomain = smbDomain,
        smbAllowUnencryptedSmb2Fallback = smbAllowUnencryptedSmb2Fallback,
    )

    fun setPlexPreferredPlaybackMode(mode: PlexPlaybackMode) = plexController.setPreferredPlaybackMode(mode)
    fun setPlexRemoteMaxBitrateKbps(kbps: Int) = plexController.setRemoteMaxBitrateKbps(kbps)
    fun setPlexTranscodeMaxBitrateKbps(kbps: Int) = plexController.setTranscodeMaxBitrateKbps(kbps)
    fun disconnectPlex() {
        if (!parentalSession.requireUnlockedMutation()) return
        plexController.disconnectPlex()
    }
    fun generateQrMatrix(url: String, sizePx: Int = 240): QrMatrix? =
        resolvedLanPlatform.generateQrMatrix(url, sizePx)
    fun racePlexEndpoints(forceRefresh: Boolean = false) {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.raceEndpointsAsync(forceRefresh)
    }
    fun onNetworkConnectivityChanged() {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.onNetworkConnectivityChanged()
    }
    suspend fun observeVisiblePlexHome() = plexController.observeVisibleHome()
    fun loadPlexHomeHubs(forceRefresh: Boolean = false) {
        if (!uiStateHolder.value.enabledModules.plex) return
        if (!forceRefresh && uiStateHolder.value.plex.hubs.isNotEmpty() && !plexController.plexHomeStale) return
        plexController.loadHomeHubs(forceRefresh)
    }
    fun selectPlexSection(sectionKey: String?) {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.selectSection(sectionKey)
    }
    fun loadPlexSectionItems(sectionKey: String, limit: Int = 60, offset: Int = 0) {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.loadSectionItems(sectionKey, limit, offset)
    }
    fun loadPlexChildren(ratingKey: String) {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.loadChildren(ratingKey)
    }
    fun openPlexItemDetail(item: PlexMediaItem) {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.openItemDetail(item)
    }
    fun dismissPlexDetail() = plexController.dismissDetail()
    fun searchPlex(query: String) {
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.search(query)
    }

    fun enqueuePlexDownload(
        item: PlexMediaItem,
        mode: PlexDownloadMode = PlexDownloadMode.ORIGINAL,
    ) = singlePlayback.mediaPipelines.enqueuePlexDownload(item, mode)

    @Throws(Exception::class)
    suspend fun upsertPlexSmartRule(rule: PlexDownloadRuleEntity) = vodDownloadController.upsertPlexSmartRule(rule)

    @Throws(Exception::class)
    suspend fun deletePlexSmartRule(
        profileId: String = uiStateHolder.value.activeProfile.id,
        serverMachineId: String,
        seriesRatingKey: String,
    ) = vodDownloadController.deletePlexSmartRule(profileId, serverMachineId, seriesRatingKey)

    fun openPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem? = null,
        episodeQueue: List<PlexMediaItem> = emptyList(),
        startOver: Boolean = false,
        modeOverride: PlexPlaybackMode? = null,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        selectedAudioStreamId: Long? = null,
        selectedSubtitleStreamId: Long? = null,
        automaticSubtitles: Boolean = false,
    ) = singlePlayback.mediaPipelines.openPlexPlayback(
        item = item,
        nextEpisode = nextEpisode,
        episodeQueue = episodeQueue,
        startOver = startOver,
        modeOverride = modeOverride,
        overrideStartPositionMs = overrideStartPositionMs,
        selectedAudioStreamId = selectedAudioStreamId,
        selectedSubtitleStreamId = selectedSubtitleStreamId,
        automaticSubtitles = automaticSubtitles,
    )

    internal fun buildPlexPlaybackRequest(plan: PlexPlaybackPlan, ratingKey: String): ResolvedPlaybackRequest =
        singlePlayback.mediaPipelines.buildPlexPlaybackRequest(plan, ratingKey)

    // ==================== USER PROFILES ====================

    fun openProfilePicker() {
        profileController.openProfilePicker()
        if (uiStateHolder.value.isProfilePickerVisible) stopGuidePreview()
    }

    fun dismissProfilePicker() {
        profileController.dismissProfilePicker()
        deepLinks.maybeResumeAfterProfilePicker()
    }

    suspend fun switchProfile(profileId: String, pinInput: String? = null, targetPinInput: String? = null): Boolean {
        // The picker leaves composition when the identity is published. Its caller may stop
        // waiting then, but the store must finish reloading restrictions and held launches.
        val caller = currentCoroutineContext()[Job]
        caller?.ensureActive()
        val handover = parentScope.async(mainImmediate, start = CoroutineStart.LAZY) {
            val ok = profileController.switchProfileIfActive(profileId, pinInput, targetPinInput) {
                caller?.ensureActive()
            }
            if (ok && uiStateHolder.value.activeProfile.id == profileId.trim()) {
                deepLinks.maybeResumeAfterProfilePicker()
            }
            ok
        }
        jobs.track(handover)
        return handover.await()
    }

    fun switchProfileAsync(profileId: String, pinInput: String? = null, targetPinInput: String? = null) {
        jobs.launchTracked(parentScope) { switchProfile(profileId, pinInput, targetPinInput) }
    }

    suspend fun createProfile(
        name: String,
        avatarColor: String = "#38BDF8",
        isKidsProfile: Boolean = false,
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
        pin: String? = null,
        plexHomeUserUuid: String? = null,
    ): UserProfileEntity = profileController.createProfile(
        name = name,
        avatarColor = avatarColor,
        isKidsProfile = isKidsProfile,
        allowedGroupsJson = allowedGroupsJson,
        countryFilterJson = countryFilterJson,
        pin = pin,
        plexHomeUserUuid = plexHomeUserUuid,
    )

    suspend fun updateProfile(
        profileId: String,
        name: String? = null,
        avatarColor: String? = null,
        isKidsProfile: Boolean? = null,
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
        pin: String? = null,
        clearPin: Boolean = false,
        clearAllowedGroups: Boolean = false,
        clearCountryFilter: Boolean = false,
        plexHomeUserUuid: String? = null,
        clearPlexHomeUserUuid: Boolean = false,
        authPin: String? = null,
    ): UserProfileEntity? = profileController.updateProfile(
        profileId = profileId,
        name = name,
        avatarColor = avatarColor,
        isKidsProfile = isKidsProfile,
        allowedGroupsJson = allowedGroupsJson,
        countryFilterJson = countryFilterJson,
        pin = pin,
        clearPin = clearPin,
        clearAllowedGroups = clearAllowedGroups,
        clearCountryFilter = clearCountryFilter,
        plexHomeUserUuid = plexHomeUserUuid,
        clearPlexHomeUserUuid = clearPlexHomeUserUuid,
        authPin = authPin,
    )

    suspend fun deleteProfile(profileId: String, authPin: String? = null): Boolean =
        profileController.deleteProfile(profileId, authPin)
    suspend fun unlockKidsSettings(pinInput: String?): Boolean = profileController.unlockKidsSettings(pinInput)
    suspend fun verifyKidsExitPin(pinInput: String?): Boolean = profileController.verifyKidsExitPin(pinInput)
    suspend fun pinLockoutRemainingSeconds(gate: ProfileController.PinGate): Int? =
        profileController.pinLockoutRemainingSeconds(gate)
    fun lockKidsSettings() = parentalSession.lockKidsSettings()

    // ==================== OFFLINE DOWNLOADS, TMDB, USER SYNC & UX ====================

    suspend fun canSaveCatchup(channel: ChannelEntity, program: EpgProgramEntity): Boolean =
        vodDownloadController.canSaveCatchup(channel, program)
    fun saveCatchup(channel: ChannelEntity, program: EpgProgramEntity) =
        vodDownloadController.saveCatchup(channel, program)
    fun enqueueVodDownload(
        sourceId: String,
        itemKind: String,
        itemId: String,
        title: String,
        streamRef: String,
        subtitle: String = "",
        posterUrl: String = "",
        seriesId: String? = null,
        seasonNumber: Int = 0,
        episodeNumber: Int = 0,
        containerExt: String = "mp4",
    ): String = vodDownloadController.enqueueVodDownload(
        sourceId = sourceId,
        itemKind = itemKind,
        itemId = itemId,
        title = title,
        streamRef = streamRef,
        subtitle = subtitle,
        posterUrl = posterUrl,
        seriesId = seriesId,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        containerExt = containerExt,
    )
    fun enqueueIptvVodDownload(item: VodCatalogItem, episode: VodEpisodeItem? = null): String =
        singlePlayback.mediaPipelines.enqueueIptvVodDownload(item, episode)
    fun downloadActiveIptvVodItem(): Boolean {
        val target = activeTarget as? ActivePlaybackTarget.IptvVodItem ?: return false
        return enqueueIptvVodDownload(target.item, target.episode).isNotBlank()
    }
    fun enqueueJellyfinDownload(item: JellyfinItem) = singlePlayback.mediaPipelines.enqueueJellyfinDownload(item)
    fun enqueueJellyfinDownload(
        item: JellyfinItem,
        streamUrl: String,
        authHeaders: Map<String, String> = emptyMap(),
        allowPrivateLan: Boolean = false,
        posterUrl: String = "",
        containerExt: String = "mp4",
    ): String = singlePlayback.mediaPipelines.enqueueJellyfinDownload(
        item, streamUrl, authHeaders, allowPrivateLan, posterUrl, containerExt,
    )
    fun pauseVodDownload(downloadId: String) = vodDownloadController.pauseVodDownload(downloadId)
    fun resumeVodDownload(downloadId: String) = vodDownloadController.resumeVodDownload(downloadId)
    fun deleteVodDownload(downloadId: String) = vodDownloadController.deleteVodDownload(downloadId)
    fun cancelSmartSyncDownloadsForServiceTimeout() = vodDownloadController.cancelSmartSyncForServiceTimeout()
    fun playOfflineDownload(downloadId: String) = vodDownloadController.playOfflineDownload(downloadId)

    fun setTmdbReadToken(token: String) = uxPersonalization.setTmdbReadToken(token)
    suspend fun setTmdbReadTokenOnIo(token: String) = withContext(ioDispatcher) { uxPersonalization.setTmdbReadToken(token) }
    fun enrichVodMetadata(kind: VodKind, title: String, year: String = "") =
        uxPersonalization.enrichVodMetadata(kind, title, year)
    suspend fun enrichVodMetadataNow(
        kind: VodKind,
        title: String,
        year: String = "",
    ): VodMetadataCacheEntity? = uxPersonalization.enrichVodMetadataNow(kind, title, year)
    fun filterVodByPerson(personName: String) = uxPersonalization.filterVodByPerson(personName)
    fun vodMatchesPersonFilter(
        kind: VodKind,
        title: String,
        year: String = "",
        castCsv: String = "",
        directorCsv: String = "",
    ): Boolean = uxPersonalization.vodMatchesPersonFilter(kind, title, year, castCsv, directorCsv)
    fun filteredIptvVodItems(): List<VodCatalogItem> = uxPersonalization.filteredIptvVodItems()
    fun filteredJellyfinBrowseItems(): List<JellyfinItem> = uxPersonalization.filteredJellyfinBrowseItems()

    suspend fun saveUserSyncConfig(
        config: UserSyncConfig,
        passwordOrToken: String? = null,
        passphrase: String? = null,
    ): Boolean = withContext(ioDispatcher) { userSync.saveUserSyncConfig(config, passwordOrToken, passphrase) }
    fun clearUserSyncConfig() = userSync.clearUserSyncConfig()
    suspend fun clearUserSyncConfigOnIo() = withContext(ioDispatcher) { userSync.clearUserSyncConfig() }
    fun testUserSyncConnection() = userSync.testUserSyncConnection()
    suspend fun testUserSyncConnectionNow(): Boolean = userSync.testUserSyncConnectionNow()
    fun syncNowWithUserRemote() = userSync.syncNowWithUserRemote()
    suspend fun syncNowWithUserRemoteAsync(): UserSyncResult = userSync.syncNowWithUserRemoteAsync()

    fun setShowFormatBadges(enabled: Boolean) = uxPersonalization.setShowFormatBadges(enabled)
    fun setSubUseMargins(enabled: Boolean) = uxPersonalization.setSubUseMargins(enabled)
    fun setSimpleTvMode(enabled: Boolean) = uxPersonalization.setSimpleTvMode(enabled)
    fun setRewindOnResumeSec(seconds: Int) = uxPersonalization.setRewindOnResumeSec(seconds)
    fun setWatchedThresholdPercent(percent: Int) = uxPersonalization.setWatchedThresholdPercent(percent)
    fun setDohSettings(enabled: Boolean, provider: DohProvider) = uxPersonalization.setDohSettings(enabled, provider)
    fun setDohSettings(enabled: Boolean, providerId: String) = uxPersonalization.setDohSettings(enabled, providerId)
    fun setIntroDbEnabled(enabled: Boolean) = uxPersonalization.setIntroDbEnabled(enabled)
    fun runCatchupDiagnostics(channel: ChannelEntity) = uxPersonalization.runCatchupDiagnostics(channel)
    fun dismissCatchupDiagnostics() = uxPersonalization.dismissCatchupDiagnostics()
    fun runNetworkSpeedTest(targetUrl: String? = null, targetLabel: String? = null): Job =
        uxPersonalization.runNetworkSpeedTest(targetUrl, targetLabel)
    fun cancelNetworkSpeedTest() = uxPersonalization.cancelNetworkSpeedTest()
    fun clearSpeedTestHistory() = uxPersonalization.clearSpeedTestHistory()
    fun runChannelDiagnostics30s(
        channelId: String,
        durationSec: Int = 30,
        sampleIntervalMs: Long = 1_000L,
    ): Job = uxPersonalization.runChannelDiagnostics30s(channelId, durationSec, sampleIntervalMs)
    fun cancelChannelDiagnostics30s() = uxPersonalization.cancelChannelDiagnostics30s()
    fun dismissChannelDiagnostics30s() = uxPersonalization.dismissChannelDiagnostics30s()
    suspend fun lookupIntroDbSegmentsForIptvVod(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        imdbId: String? = null,
        tmdbId: Int? = null,
    ): List<IntroDbSegment> = uxPersonalization.lookupIntroDbSegmentsForIptvVod(item, episode, imdbId, tmdbId)

    // ---- Watchlist, Follow-a-Programme & Unified Continue Watching ----

    fun buildVodWatchlistKey(itemId: String, kind: String, sourceId: String = ""): String =
        uxPersonalization.buildVodWatchlistKey(itemId, kind, sourceId)
    fun isInVodWatchlist(itemId: String, kind: String, sourceId: String = ""): Boolean =
        uxPersonalization.isInVodWatchlist(itemId, kind, sourceId)
    fun isInVodWatchlist(itemKey: String): Boolean = uxPersonalization.isInVodWatchlist(itemKey)

    fun toggleVodWatchlist(item: VodWatchlistItem): Boolean {
        val st = uiStateHolder.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (effRules.restricted && effRules.lockReplays) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val alreadyListed = isInVodWatchlist(item.itemKey) || isInVodWatchlist(item.itemId, item.itemKind, item.sourceId)
        val enriched = enrichWatchlistItem(item, st)
        if (!alreadyListed &&
            (enriched.categoryName.isNotBlank() || enriched.contentRating.isNotBlank() ||
                (effRules.restricted && (!effRules.maxRating.isNullOrBlank() || effRules.groups.isNotEmpty())) ||
                !st.activeProfile.allowedGroupsJson.isNullOrBlank()) &&
            !OfflineDownloadPolicy.allowsEnqueue(enriched.categoryName, enriched.contentRating, st)
        ) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val toggled = uxPersonalization.toggleVodWatchlist(enriched)
        uiStateHolder.update { cur ->
            val filtered = parentalSession.filterVodWatchlistForState(cur.vodWatchlist, cur)
            if (filtered.size == cur.vodWatchlist.size) cur else cur.copy(vodWatchlist = filtered)
        }
        return toggled
    }

    private fun enrichWatchlistItem(item: VodWatchlistItem, st: MainUiState): VodWatchlistItem {
        val kindLower = item.itemKind.lowercase()
        val isPlex = "plex" in kindLower || item.sourceId == "plex"
        val isJellyfin = !isPlex && ("jellyfin" in kindLower || item.sourceId == "jellyfin")
        return when {
            isPlex -> {
                val plexItem = (sequenceOf(st.plex.detailItem).filterNotNull() +
                    st.plex.detailChildren +
                    st.plex.hubs.asSequence().flatMap { it.items } +
                    st.plex.sectionItems +
                    st.plex.searchResults).firstOrNull { it.ratingKey == item.itemId }
                item.copy(
                    serverIdentity = item.serverIdentity.ifBlank { st.plex.serverMachineId.trim() },
                    userIdentity = item.userIdentity.ifBlank { st.plex.activeHomeUserUuid.trim() },
                    contentRating = item.contentRating.ifBlank { plexItem?.let { singlePlayback.plexParentalRating(it, st) }.orEmpty() },
                    categoryName = item.categoryName.ifBlank { plexItem?.librarySectionTitle.orEmpty() },
                )
            }
            isJellyfin -> {
                val jfItem = (sequenceOf(st.jellyfin.selectedDetailItem).filterNotNull() +
                    st.jellyfin.browseItems +
                    st.jellyfin.resumeItems +
                    st.jellyfin.nextUpItems +
                    st.jellyfin.latestItems +
                    st.jellyfin.detailEpisodes).firstOrNull { it.id == item.itemId }
                item.copy(
                    serverIdentity = item.serverIdentity.ifBlank {
                        OfflineDownloadMetadataCodec.canonicalizeServerUrl(st.jellyfin.serverUrl)
                    },
                    userIdentity = item.userIdentity.ifBlank { st.jellyfin.userId.trim() },
                    contentRating = item.contentRating.ifBlank { jfItem?.let { singlePlayback.jellyfinParentalRating(it, st) }.orEmpty() },
                    categoryName = item.categoryName.ifBlank { jfItem?.let { resolveJellyfinViewName(it, st) }.orEmpty() },
                )
            }
            else -> {
                val vodMatch = findResidentIptvVodMatch(st, item.itemId)?.first
                    ?: (sequenceOf(st.iptvVod.selectedDetail?.item).filterNotNull() + st.iptvVod.items)
                        .firstOrNull {
                            (it.id == item.itemId || it.providerItemId == item.itemId) &&
                                (item.sourceId.isBlank() || it.sourceId == item.sourceId)
                        }
                item.copy(
                    contentRating = item.contentRating.ifBlank { vodMatch?.let { singlePlayback.iptvVodParentalRating(it, st) }.orEmpty() },
                    categoryName = item.categoryName.ifBlank { vodMatch?.let { resolveVodCategoryName(it, st) }.orEmpty() },
                )
            }
        }
    }

    fun toggleVodWatchlist(
        itemId: String,
        itemKind: String,
        sourceId: String = "",
        title: String = "",
        posterUrl: String = "",
        year: String = "",
    ): Boolean {
        val st = uiStateHolder.value
        val resolvedPoster = posterUrl.ifBlank {
            if (itemKind.contains("jellyfin", ignoreCase = true) && st.jellyfin.serverUrl.isNotBlank()) {
                val jf = (st.jellyfin.browseItems.asSequence() + st.jellyfin.resumeItems + st.jellyfin.nextUpItems + st.jellyfin.latestItems + st.jellyfin.detailEpisodes)
                    .firstOrNull { it.id == itemId }
                if (jf != null) {
                    JellyfinClient.buildItemImageUrl(
                        serverUrl = st.jellyfin.serverUrl,
                        itemId = jf.primaryImageItemId.ifBlank { jf.id },
                        imageType = jf.primaryImageType.ifBlank { "Primary" },
                        tag = jf.primaryImageTag,
                    )
                } else ""
            } else ""
        }
        return toggleVodWatchlist(
            VodWatchlistItem(
                profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID },
                itemKey = buildVodWatchlistKey(itemId, itemKind, sourceId),
                itemKind = itemKind,
                itemId = itemId,
                sourceId = sourceId,
                title = title,
                posterUrl = resolvedPoster,
                year = year,
            ),
        )
    }

    fun toggleFollowProgramme(
        title: String,
        channelId: String? = null,
        channelName: String? = null,
        notifyBeforeMinutes: Int = 10,
        notifyEnabled: Boolean = true,
        autoRecord: Boolean = false,
    ): FollowedProgrammeRule? = uxPersonalization.toggleFollowProgramme(
        title = title,
        channelId = channelId,
        channelName = channelName,
        notifyBeforeMinutes = notifyBeforeMinutes,
        notifyEnabled = notifyEnabled,
        autoRecord = autoRecord,
    )
    fun removeFollowedProgramme(id: String) = uxPersonalization.removeFollowedProgramme(id)

    fun computeUnifiedContinueWatching(state: MainUiState = uiStateHolder.value): List<UnifiedContinueWatchingItem> =
        catalogProjection.computeUnifiedContinueWatching(state)
    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> =
        catalogProjection.refreshUnifiedContinueWatching()
    fun openUnifiedContinueWatchingItem(item: UnifiedContinueWatchingItem, startOver: Boolean = false) =
        uxPersonalization.openUnifiedContinueWatchingItem(item, startOver)

    companion object {

        fun resolveEnabledSection(
            requested: NavSection,
            modules: EnabledAppModules,
            showOnDemandTab: Boolean,
        ): NavSection {
            val allowed = when (requested) {
                NavSection.HOME -> modules.iptvLive || modules.hasAnyVod
                NavSection.TV_GUIDE,
                NavSection.FAVORITES,
                NavSection.ALL_CHANNELS,
                NavSection.MULTI_VIEW -> modules.iptvLive
                NavSection.SPORTS -> modules.effectiveSports
                NavSection.RECORDINGS -> modules.effectiveDvr
                NavSection.VOD_LIBRARY -> showOnDemandTab && modules.hasAnyVod
                NavSection.SETTINGS -> true
            }
            if (allowed) return requested
            return when {
                modules.isPlexOnly && showOnDemandTab -> NavSection.VOD_LIBRARY
                modules.iptvLive -> NavSection.HOME
                showOnDemandTab && modules.hasAnyVod -> NavSection.VOD_LIBRARY
                modules.effectiveDvr -> NavSection.RECORDINGS
                else -> NavSection.SETTINGS
            }
        }

        suspend fun runAtomicBackupCommit(
            withLocks: suspend (suspend () -> Unit) -> Unit,
            validateUnderLocks: suspend () -> Unit,
            commitUnderLocks: suspend () -> Unit,
        ) {
            withLocks {
                validateUnderLocks()
                withContext(NonCancellable) {
                    commitUnderLocks()
                }
            }
        }

        fun resolveSmbPasswordSafely(
            existing: SmbDvrConfig,
            cleanHost: String,
            cleanShare: String,
            cleanUser: String,
            cleanDomain: String,
            allowUnencryptedSmb2Fallback: Boolean,
            incomingPassword: String,
        ): String {
            if (incomingPassword.isNotEmpty()) return incomingPassword
            val sameEndpoint = existing.host.equals(cleanHost, ignoreCase = true) &&
                existing.share.equals(cleanShare, ignoreCase = true) &&
                existing.username == cleanUser &&
                existing.domain == cleanDomain
            val downgradeEncryption = !existing.allowUnencryptedSmb2Fallback && allowUnencryptedSmb2Fallback
            return if (sameEndpoint && !downgradeEncryption) existing.password else ""
        }
    }
}
