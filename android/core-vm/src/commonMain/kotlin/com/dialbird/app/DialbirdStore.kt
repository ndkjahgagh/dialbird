package com.dialbird.app

import com.dialbird.app.vm.core.SuspendStartupCatalogReader
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.BackupParentalContentLimits
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.EditorApplyResult
import com.dialbird.app.data.config.EditorCatalogPayload
import com.dialbird.app.data.config.EditorChannelItem
import com.dialbird.app.data.config.EditorExtraEpgItem
import com.dialbird.app.data.config.EditorGroupItem
import com.dialbird.app.data.config.EditorProbeTarget
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.EncryptedBackupPassphraseRequiredException
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InvalidBackupPassphraseException
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModuleUpgradeSignals
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.ParentalUserMessageException
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.FtsQuerySanitizer
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.ingest.withDispatcharrConnectionPolicy
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BackgroundAudioPolicy
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.ChannelQualityPeerPolicy
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.SubtitleApplyDecision
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.UpNextPlaybackPolicy
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.VodTrackScope
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexForceDirectStreamRejectedException
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.seekPreviewPath
import com.dialbird.app.player.alternateLiveFormat
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.RecordingHandoff
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.forSource
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.ProviderEvents
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.IptvVodController
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.LanOnboardingController
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.recoverableTileTransport
import com.dialbird.app.vm.LiveHistoryGate
import com.dialbird.app.vm.MultiViewHost
import com.dialbird.app.vm.ProviderDiagnostics
import com.dialbird.app.vm.ProviderReliability
import com.dialbird.app.vm.StreamOutcome
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProfileHost
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.app.vm.SourceSyncHost
import com.dialbird.app.vm.SportsController
import com.dialbird.app.vm.SportsHost
import com.dialbird.app.vm.SportsSelectionSanitizer
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.UserSyncController
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.UxPersonalizationHost
import com.dialbird.app.vm.VodDownloadController
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.VodDownloadPlatformHost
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
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.aspectLabel
import com.dialbird.app.vm.core.audioOutputLabel
import com.dialbird.app.vm.core.decoderLabel
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.math.abs

object DialbirdStoreKeys {
    const val KEY_NAV_SECTION = "nav_section"
    const val KEY_SELECTED_BUCKET = "selected_bucket"
    const val KEY_DIRECTORY_SEARCH = "directory_search"
    const val KEY_PLAYER_CHANNEL_ID = "player_channel_id"
    const val KEY_MV_TILE_IDS = "mv_tile_ids"
    const val PREF_EXTERNAL_PLAYER_DISCLOSURE_ACK = "external_player_warning_ack"
    const val PLEX_SMB_FALLBACK_URL_HEADER = "X-Dialbird-Smb-Fallback-Url"
}

/**
 * Structured Plex SMB + HTTP fallback resolution metadata produced by [DialbirdStore].
 * Carries both the direct SMB share coordinates/URI and the HTTP server base / direct-file
 * fallback URL so Android (`IptvPlayerPool`) and Desktop (`LibMpvPlaybackEngine`) can fail over
 * transparently without stalling the UI thread.
 */
data class PlexSmbPlaybackMetadata(
    val serverBaseUrl: String,
    val httpFallbackUrl: String?,
    val smbUri: String?,
    val smbHost: String?,
    val smbShare: String?,
    val smbRelativePath: String?,
    val smbUsername: String,
    val smbDomain: String,
    val hasSmbPassword: Boolean,
    val usesSmb: Boolean,
    val request: ResolvedPlaybackRequest,
)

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
 * Shared KMP application store holding [MainUiState], domain controllers, Room catalog/EPG
 * projection, single-player orchestration over [PlaybackEngine], and settings/backup intents.
 * Runs identically on Android TV/handheld (`MainViewModel` wraps one instance) and headless JVM.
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
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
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
    private val db: DialbirdDatabase get() = dbProvider()
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val searchTokenSplitRe = Regex("[\\s_./:-]+")

    private val configMutex = Mutex()
    private val channelGroupingMutex = Mutex()
    private val channelPrefMutex = Mutex()
    private val circuitBreaker = FailoverCircuitBreaker()
    private val feedHealthStore = FeedHealthStore()
    private val liveHistory = LiveHistoryGate()
    private val reliability = ProviderReliability(storePlatform::elapsedRealtimeMs)
    private val diagnostics = ProviderDiagnostics(
        parentScope, mainImmediate, ioDispatcher, secretStore, httpClient, reliability, storePlatform::elapsedRealtimeMs,
    )
    val providerHealth = reliability.snapshots

    fun checkProvider(sourceId: String) {
        val state = _uiState.value
        if (state.effectiveParentRules.restricted || state.activeProfile.id == ProfileController.LOCKED_PROFILE_ID) return
        val source = state.sources.firstOrNull { it.id == sourceId && it.enabled } ?: return
        diagnostics.check(source, state.defaultUserAgent)
    }

    fun clearProviderHealth() = diagnostics.clear()

    fun recordingAvailability(sourceId: String) =
        com.dialbird.app.recording.StreamCapacity.device.recordingAvailability(_uiState.value.quotaFor(sourceId))


    private val sportsConfigLoader = storePlatform.createSportsConfigLoader(prefs)
    private val syncRepository: SyncRepository by lazy {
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

    @Volatile private var rawContinueWatching: List<PlaybackProgressEntity> = emptyList()
    @Volatile private var rawReplays: List<SportsReplayEntity> = emptyList()
    @Volatile private var rawRecordings: List<Recording> = emptyList()
    @Volatile private var rawVodDownloads: List<VodDownloadEntity> = emptyList()
    @Volatile private var hasLoadedRecordings = false
    @Volatile private var hasLoadedReplays = false
    @Volatile private var hasLoadedVodDownloads = false
    @Volatile private var hasLoadedFavoritesFromRoom = false
    @Volatile private var hasLoadedRecentsFromRoom = false

    private val catalogProjectionGen = VmAtomicLong(0L)
    private val epgIndexGen = VmAtomicLong(0L)
    private val latestRawEnabledChannels = VmAtomicReference<List<ChannelEntity>>(emptyList())
    private var parentFilterJob: Job? = null
    @Volatile private var parentSession = 0L

    @Volatile private var enabledChannelsById: Map<String, ChannelEntity> = emptyMap()
    @Volatile private var manualFeedGroups: Map<String, List<ChannelEntity>> = emptyMap()
    @Volatile private var rawEnabledChannelsById: Map<String, ChannelEntity> = emptyMap()
    @Volatile private var rawChannelsByFeedKey: Map<String, List<ChannelEntity>> = emptyMap()
    @Volatile private var rawChannelsByNormTitle: Map<String, List<ChannelEntity>> = emptyMap()
    @Volatile private var rawChannelsByTvgIdLower: Map<String, List<ChannelEntity>> = emptyMap()

    private var cachedVisibleNavKey: Pair<List<ChannelEntity>, Set<String>>? = null
    private var cachedVisibleIndexById: Map<String, Int> = emptyMap()
    private var cachedFavoriteNavChannels: List<ChannelEntity> = emptyList()

    private val singleSessionTriedChannelIds = LinkedHashSet<String>()
    private var previousPlayedChannelId: String? = null
    var activeTarget: ActivePlaybackTarget? = null
        private set
    @Volatile private var singlePlayerTargetSeq: Long = 0L
    @Volatile private var singlePlayerBackupDnsIndex: Int = 0
    @Volatile private var activePlaybackOwnerProfileId: String? = null
    @Volatile private var activeCastOwnerProfileId: String? = null
    private val activeWatchProgressLock = SynchronizedObject()
    private val activeWatchProgressJobs = HashSet<Job>()
    @Volatile private var activeOfflineDownload: VodDownloadEntity? = null
    @Volatile private var activePlexSessionId: String? = null
    private var handledVodEnd: Pair<Long, Long>? = null
    private var plexEndRetryUsed = false
    private var interruptedPosition: Pair<Long, Long>? = null

    private var reclassifyJob: Job? = null
    private var upNextCountdownJob: Job? = null
    private var appliedVodAudioPrepGen: Long = -1L
    private var appliedVodSubPrepGen: Long = -1L
    private var sustainedPlayJob: Job? = null
    private var openSlot0Job: Job? = null
    private val openSlot0Gen = VmAtomicLong(0L)
    private var epgReloadJob: Job? = null
    private var errorRecoveryJob: Job? = null
    private var stallWatchdogJob: Job? = null
    private var pendingZapChannelId: String? = null
    private var zapDebounceJob: Job? = null
    private var afrResyncJob: Job? = null
    private var searchJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var watchProgressJob: Job? = null
    private var tvHomeChannelSyncJob: Job? = null
    private var tvHomeWatchNextJob: Job? = null
    private var guidePreviewJob: Job? = null
    private var guideHealthJob: Job? = null
    private var replayGuideLoadJob: Job? = null
    private var slotObserverJob: Job? = null
    private var backgroundInitJob: Job? = null
    private var dbObserverJobs: List<Job> = emptyList()
    private val plexDownloadResolveJobs = SynchronizedVmMap<String, Job>()

    private val shortEpgXtreamClient by lazy { XtreamClient(httpClient) }
    private val shortEpgLock = SynchronizedObject()
    private val shortEpgLastFetchMs = LinkedHashMap<String, Long>(64)

    @Volatile var isHostForeground = false
        private set
    @Volatile private var hasCompletedSeedBootstrapGate: Boolean = runCustomSeedBootstrap == null
    @Volatile private var deferredForegroundStartPending: Boolean = false
    private var deferredLangSyncStatusUpdate: Boolean = false

    private fun isGatedByCustomSeedBootstrap(): Boolean =
        !hasCompletedSeedBootstrapGate ||
            _uiState.value.let { it.customSeedImportPending || it.customSeedImportError != null }
    private var activeBgHandoffAttemptId: Long = 0L
    private var backgroundLiveAudioActive: Boolean = false
        set(value) {
            field = value
            playbackEngine.setBackgroundAudioOnly(value)
        }
    private var pausedByBackgroundStop = false
    /** Desktop: main window hidden to the tray or minimized while the process keeps running (see [setHostWindowHidden]). */
    @Volatile private var hostWindowHidden = false
    /** Desktop: [onHostWindowHiddenToTray] ran and [onHostWindowShownFromTray] has not yet undone it. */
    private var hostWindowTrayHidden = false
    /** Desktop: hide-to-tray released the main-window Multi-View slots; re-assign them when the window returns. */
    private var multiViewReleasedByTrayHide = false
    /** Desktop: startup auto-resume was skipped because the window started hidden in the tray. */
    private var autoResumeDeferredByTrayHide = false
    /** D-17: startup auto-resume waits until the profile picker closes on a verified profile. */
    private var autoResumeDeferredByProfilePicker = false
    private var multiViewRestoreDeferredByProfilePicker = false
    private var pausedByAfrResync = false
    private var backgroundGuidePreviewChannelId: String? = null
    private var autoResumedOnce = false
    @Volatile private var savedRecordingOpen: Boolean = false

    private sealed interface PendingDeepLink {
        val createdAtMs: Long
        val fromExternalLauncher: Boolean

        data class Channel(
            val channelId: String,
            val gameId: String? = null,
            val reminderId: String? = null,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Replay(
            val replayId: String,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Recording(
            val recordingId: String,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Catchup(
            val channelId: String,
            val startEpochSec: Long,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Plex(
            val serverMachineId: String,
            val ratingKey: String,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        fun withCreatedAt(nowMs: Long): PendingDeepLink = when (this) {
            is Channel -> copy(createdAtMs = nowMs)
            is Replay -> copy(createdAtMs = nowMs)
            is Recording -> copy(createdAtMs = nowMs)
            is Catchup -> copy(createdAtMs = nowMs)
            is Plex -> copy(createdAtMs = nowMs)
        }
    }
    private var pendingDeepLink: PendingDeepLink? = null

    /** AND-1: the pending deep link waited behind the mandatory (D-17) profile picker; its age restarts once released. */
    private var deepLinkHeldByProfilePicker = false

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

    private val resolvedDvrPlatform: DvrPlatform = dvrPlatform ?: JvmDvrPlatform(prefs)

    private val _uiState: MutableStateFlow<MainUiState> = MutableStateFlow(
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
            // Normal startup loads these lists on IO for the resolved profile. Avoid decoding
            // them twice or showing the default user's rows before profile selection.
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
                // D-42: per-profile; filled by ProfileController.initialize() once the active profile is known.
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
                    prefs.getStringSet("allowed_countries", emptySet()).orEmpty()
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
                    prefs.getString("broadcast_loudness_mode", BroadcastLoudnessMode.OFF.name)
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
                initialState.copy(vodWatchlist = filterVodWatchlistForState(initialWatchlist, initialState))
            }
        }
    )

    /** Exposed for instrumentation reflection compatibility via `MainViewModel._uiState`. */
    val mutableUiState: MutableStateFlow<MainUiState> get() = _uiState
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val uiStateAccess: UiStateAccess = object : UiStateAccess {
        override val value: MainUiState get() = _uiState.value
        override fun update(transform: (MainUiState) -> MainUiState) = _uiState.update(transform)
    }

    private fun slotState0(): PlayerSlotState? = playbackEngine.slots.value[0]
    private fun slot0Handle(): PlayerSlotHandle = playbackEngine.acquireSlot(0)

    private val resolvedSourceSyncPlatform: SourceSyncPlatform = sourceSyncPlatform ?: JvmSourceSyncPlatform(
        playbackActiveProvider = { _playbackActive.value },
        runningRecordingsProvider = { _uiState.value.recordings.any { it.status == Recording.ACTIVE } },
    )
    private val resolvedSyncPrefs: SyncPrefs = syncPrefs ?: PreferencesSyncPrefs(prefs)
    private val resolvedTilePlayback: TilePlayback = tilePlayback
        ?: PlaybackEngineTilePlayback(playbackEngine, parentScope, mainImmediate)
    private val resolvedMultiViewPlatform: MultiViewPlatform = multiViewPlatform
        ?: JvmMultiViewPlatform(prefs, storePlatform, playbackEngine)
    private val resolvedMultiViewStore: MultiViewStore = multiViewStore ?: RoomMultiViewStore(dbProvider)
    private val resolvedJellyfinPlatform: JellyfinPlatform = jellyfinPlatform ?: JvmJellyfinPlatform(storePlatform)
    private val resolvedPlexPlatform: PlexPlatform = plexPlatform ?: JvmPlexPlatform(storePlatform)
    private val resolvedReminderAlarms: ReminderAlarms = reminderAlarms ?: JvmReminderAlarms(parental)
    private val resolvedReminderStore: ReminderStore = reminderStore ?: LazyRoomReminderStore(dbProvider)
    private val resolvedSportsPrefs: SportsPrefs = sportsPrefs ?: PreferencesSportsPrefs(prefs)
    private val resolvedSportsTeamStore: SportsTeamStore = sportsTeamStore ?: RoomSportsTeamStore(dbProvider, sportsConfigLoader)
    private val resolvedEspnFetcher: EspnFetcher = espnFetcher ?: LazyEspnFetcher { EspnClient(httpClient) }
    private val resolvedLanPlatform: LanPlatform = lanPlatform ?: JvmLanPlatform(localeHost)
    private val resolvedVodDownloadPlatform: VodDownloadPlatformHost = vodDownloadPlatform ?: VodDownloadPlatformHost.NoOp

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
                activeVodTrackScopeKey() ?: activeOfflineDownload?.let { "offline_vod:${it.downloadId}" }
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
            reloadProfileScopedState(uiState.value.activeProfile.id)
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
                    // D-42: "previous channel" recall belongs to the outgoing profile.
                    previousPlayedChannelId = null
                    castBridge.cancelPendingCastLoad()
                    val outgoingCastTarget = castBridge.activeCastTarget
                    if (activeTarget != null || activeOfflineDownload != null || _uiState.value.singlePlayer.isSinglePlayerOpen) {
                        closeSinglePlayer(resumeGuidePreview = false)
                    }
                    stopGuidePreview()
                    if (outgoingCastTarget != null) {
                        castBridge.persistNonLiveProgress(includeJellyfin = true)
                        if (outgoingCastTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                            outgoingCastTarget is ActivePlaybackTarget.PlexItemTarget ||
                            !isTargetAllowedForProfileAndParent(outgoingCastTarget, _uiState.value.parent, _uiState.value.channelPrefs, next)
                        ) {
                            castBridge.stopCastPlaybackIfMatches { true }
                            activeCastOwnerProfileId = null
                        }
                    }
                }
                awaitPendingWatchProgressWrites()
            }

            override suspend fun onProfileSwitched(previous: UserProfileEntity, next: UserProfileEntity) {
                epgIndexGen.incrementAndGet()
                epgReloadJob?.cancel()
                searchJob?.cancel()
                searchJob = null
                cancelPendingPlexDownloadResolveJobs()
                reloadProfileScopedState(next.id)
                if (_uiState.value.activeProfile != next) return
                reloadUxAndProfilePrefs(next.id)
                val active = activeTarget
                val curOffline = activeOfflineDownload
                val curSt = _uiState.value
                val effRules = ParentalGate.effectiveRules(curSt.parent, next)
                val activeAllowed = isTargetAllowedForProfileAndParent(active, curSt.parent, curSt.channelPrefs, next)
                val offlineAllowed = curOffline == null || canAccessOfflineDownload(curOffline, curSt.copy(activeProfile = next))
                if (!activeAllowed || !offlineAllowed) {
                    withContext(mainImmediate) { closeSinglePlayer() }
                }
                val previewId = curSt.guidePreviewChannelId
                if (previewId != null && !allowsChannelIdWithPrefs(previewId, effRules, curSt.channelPrefs, next)) {
                    withContext(mainImmediate) { stopGuidePreview() }
                }
                if (curSt.multiView.tileChannels.any { !allowsChannelWithPrefs(it, effRules, curSt.channelPrefs, next) }) {
                    withContext(mainImmediate) { releaseMultiViewPlayers() }
                }
                castBridge.stopCastPlaybackIfMatches { castTarget ->
                    !isTargetAllowedForProfileAndParent(castTarget, curSt.parent, curSt.channelPrefs, next)
                }
                if (next.isKidsProfile || !next.allowedGroupsJson.isNullOrBlank() || !next.countryFilterJson.isNullOrBlank()) {
                    clearStartupCacheSilently()
                } else if (previous.id == ProfileController.LOCKED_PROFILE_ID && _uiState.value.enabledModules.iptvLive) {
                    // PAR-01: the cold-start cache load was held behind the locked placeholder; run it now.
                    launchStartupCatalogCacheLoad()
                }
                vod.clearRepoCacheForRestriction()
                jellyfin.invalidateBrowseForRestriction()
                val lockVod = effRules.restricted && effRules.lockReplays
                val rawRecs = rawRecordings
                val rawDls = rawVodDownloads
                val rawReps = rawReplays
                val watchlistRaw = UxPreferencesStore.readVodWatchlist(prefs, profileId = next.id)
                withContext(mainImmediate) {
                    _uiState.update { cur ->
                        if (cur.activeProfile != next) return@update cur
                        val filteredRecs = filterRecordingsForState(rawRecs, cur)
                        val filteredDls = rawDls.filter { canAccessOfflineDownload(it, cur.copy(activeProfile = next)) }
                        val filteredWatchlist = filterVodWatchlistForState(watchlistRaw, cur.copy(activeProfile = next))
                        val filteredDispatcharr = dvr.visibleDispatcharrRecordings(cur.copy(activeProfile = next))
                        val filteredReplays = when {
                            lockVod -> emptyList()
                            else -> rawReps.filter {
                                ParentalGate.allowsVodCategory(it.categoryName, effRules) &&
                                    ProfileController.allowsVodCategory(it.categoryName, next)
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
                            jellyfin = if (lockVod) {
                                cur.jellyfin.copy(
                                    views = emptyList(),
                                    selectedViewId = null,
                                    resumeItems = emptyList(),
                                    nextUpItems = emptyList(),
                                    latestItems = emptyList(),
                                    browseItems = emptyList(),
                                    selectedDetailItem = null,
                                    detailSeasons = emptyList(),
                                    selectedSeasonId = null,
                                    detailEpisodes = emptyList(),
                                )
                            } else {
                                val allowedViews = cur.jellyfin.views.filter {
                                    ParentalGate.allowsVodCategory(it.name, effRules) &&
                                        ProfileController.allowsVodCategory(it.name, next)
                                }
                                val keptViewId = cur.jellyfin.selectedViewId?.takeIf { sel ->
                                    allowedViews.any { it.id == sel }
                                }
                                val keptJfDetail = cur.jellyfin.selectedDetailItem?.takeIf {
                                    ParentalGate.allowsVodCategory(it.libraryViewName, effRules, contentRating = it.officialRating) &&
                                        ProfileController.allowsVodCategory(it.libraryViewName, next)
                                }
                                cur.jellyfin.copy(
                                    views = allowedViews,
                                    selectedViewId = keptViewId,
                                    resumeItems = cur.jellyfin.resumeItems.filter {
                                        ParentalGate.allowsVodCategory(it.libraryViewName, effRules, contentRating = it.officialRating) &&
                                            ProfileController.allowsVodCategory(it.libraryViewName, next)
                                    },
                                    nextUpItems = cur.jellyfin.nextUpItems.filter {
                                        ParentalGate.allowsVodCategory(it.libraryViewName, effRules, contentRating = it.officialRating) &&
                                            ProfileController.allowsVodCategory(it.libraryViewName, next)
                                    },
                                    latestItems = cur.jellyfin.latestItems.filter {
                                        ParentalGate.allowsVodCategory(it.libraryViewName, effRules, contentRating = it.officialRating) &&
                                            ProfileController.allowsVodCategory(it.libraryViewName, next)
                                    },
                                    browseItems = cur.jellyfin.browseItems.filter {
                                        ParentalGate.allowsVodCategory(it.libraryViewName, effRules, contentRating = it.officialRating) &&
                                            ProfileController.allowsVodCategory(it.libraryViewName, next)
                                    },
                                    selectedDetailItem = keptJfDetail,
                                    detailSeasons = if (keptJfDetail == null) emptyList() else cur.jellyfin.detailSeasons,
                                    selectedSeasonId = if (keptJfDetail == null) null else cur.jellyfin.selectedSeasonId,
                                    detailEpisodes = if (keptJfDetail == null) emptyList() else cur.jellyfin.detailEpisodes.filter {
                                        ParentalGate.allowsVodCategory(it.libraryViewName.ifBlank { keptJfDetail.libraryViewName }, effRules, contentRating = ParentalGate.effectiveItemRating(it.officialRating, keptJfDetail.officialRating)) &&
                                            ProfileController.allowsVodCategory(it.libraryViewName.ifBlank { keptJfDetail.libraryViewName }, next)
                                    },
                                )
                            },
                        )
                        projectWatchProgress(projected, rawContinueWatching)
                    }
                }
                if (_uiState.value.activeProfile != next) return
                if (curSt.enabledModules.plex) {
                    plexController.onAppProfileSwitched(next)
                    vodDownloadController.refreshPlexSmartRules(next.id)
                }
                if (curSt.enabledModules.iptvLive) {
                    val rawAll = latestRawEnabledChannels.get().ifEmpty { curSt.allEnabledChannels }
                    if (rawAll.isNotEmpty() || curSt.hasLoadedCatalog) {
                        projectCatalogOffMain(
                            sources = curSt.sources,
                            rawAllEnabled = rawAll,
                            recomputeConnectionBudget = false,
                            rebuildEpgAndSports = true,
                            triggerPostLoadActions = false,
                        )
                    }
                }
            }

            override fun onProfileMutated(profileId: String, deleted: Boolean) {
                if (deleted) parentScope.launch(ioDispatcher) {
                    channelGroupingMutex.withLock { ChannelGrouping.EMPTY.save(prefs, profileId) }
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
    )

    val vodDownloadController: VodDownloadController = VodDownloadController(
        strings = strings,
        parent = parentScope,
        ui = uiStateAccess,
        dbProvider = dbProvider,
        secretStore = secretStore,
        httpClient = httpClient,
        platform = resolvedVodDownloadPlatform,
        toasts = toasts,
        playback = object : PlaybackHost {
            override val activeTarget: ActivePlaybackTarget? get() = this@DialbirdStore.activeTarget
            override fun isSinglePlayerOpen(): Boolean = _uiState.value.singlePlayer.isSinglePlayerOpen
            override fun closeSinglePlayer() = this@DialbirdStore.closeSinglePlayer()
            override fun stopGuidePreviewIfMatches(predicate: (ChannelEntity?) -> Boolean) =
                this@DialbirdStore.stopGuidePreviewIfMatchesInternal(predicate)
            override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) =
                this@DialbirdStore.openChannelInSinglePlayer(channel, gameId = gameId)
            override fun slot0PositionMs(): Long? =
                if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() else null
            override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
                this@DialbirdStore.stopCastPlaybackIfMatches(predicate)
        },
        openOfflineFile = { entity -> openOfflineDownloadInPlayer(entity) },
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        plexConfigProvider = { plexSecretStore.getPlexConfig() },
        plexRouteProvider = { plexController.currentEndpoint?.let { it.baseUrl to it.tier } },
        filterAccessibleDownloads = { rows, st -> rows.filter { canAccessOfflineDownload(it, st) } },
        onRawDownloadsRefreshed = { rows ->
            rawVodDownloads = rows
            hasLoadedVodDownloads = true
        },
    )

    val reminders = ReminderController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : ReminderHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override fun isSavedRecordingOpen(): Boolean = savedRecordingOpen
            override fun enabledChannel(channelId: String): ChannelEntity? = enabledChannelsById[channelId]
            override fun hasEnabledChannel(channelId: String): Boolean = enabledChannelsById.containsKey(channelId)
            override fun allowsChannelId(channelId: String): Boolean = allowsChannelIdWithPrefs(channelId)
            override fun tune(channel: ChannelEntity, gameId: String?) {
                openChannelInSinglePlayer(channel, gameId = gameId)
            }
            override fun isHostWindowHidden(): Boolean = hostWindowHidden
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
            override fun refreshActiveConfiguredSecrets() = this@DialbirdStore.refreshActiveConfiguredSecrets()
            override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
                this@DialbirdStore.resolveAuthoritativeChannel(channel)
            override fun allowsChannelWithPrefs(
                channel: ChannelEntity,
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
                profile: UserProfileEntity,
            ): Boolean = this@DialbirdStore.allowsChannelWithPrefs(channel, rules, channelPrefs, profile)
            override fun rawEnabledChannelsById(): Map<String, ChannelEntity> = rawEnabledChannelsById
            override fun enabledChannelsById(): Map<String, ChannelEntity> = enabledChannelsById
            override fun rawChannelsByFeedKey(): Map<String, List<ChannelEntity>> = rawChannelsByFeedKey
            override fun rawChannelsByNormTitle(): Map<String, List<ChannelEntity>> = rawChannelsByNormTitle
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

    val playbackHost: PlaybackHost = object : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? get() = this@DialbirdStore.activeTarget
        override fun isSinglePlayerOpen(): Boolean = _uiState.value.singlePlayer.isSinglePlayerOpen
        override fun closeSinglePlayer() = this@DialbirdStore.closeSinglePlayer()
        override fun stopGuidePreviewIfMatches(predicate: (ChannelEntity?) -> Boolean) =
            this@DialbirdStore.stopGuidePreviewIfMatchesInternal(predicate)
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) {
            this@DialbirdStore.openChannelInSinglePlayer(channel, gameId = gameId)
        }
        override fun slot0PositionMs(): Long? =
            if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() else null
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
            this@DialbirdStore.stopCastPlaybackIfMatches(predicate)
    }

    val jellyfin = JellyfinController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : JellyfinHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override val activeCastTarget: ActivePlaybackTarget? get() = castBridge.activeCastTarget
            override val pendingCastTarget: ActivePlaybackTarget? get() = castBridge.pendingCastTarget
            override fun castPositionMs(): Long = castBridge.castProgress.value.positionMs
            override fun slot0Status(): SlotPlaybackStatus? = slotState0()?.status
            override fun refreshActiveConfiguredSecrets() = this@DialbirdStore.refreshActiveConfiguredSecrets()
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
            override fun slot0Status(): SlotPlaybackStatus? = slotState0()?.status
            override fun refreshActiveConfiguredSecrets() = this@DialbirdStore.refreshActiveConfiguredSecrets()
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
            parentScope.launch {
                if (!_uiState.value.enabledModules.plex) return@launch
                vodDownloadController.pruneWatchedPlexDownloadsIfSynced(
                    profileId = _uiState.value.activeProfile.id,
                )
            }
        },
        onSmartDownloadSyncRequested = { cfg, baseUrl, tier ->
            parentScope.launch {
                if (!_uiState.value.enabledModules.plex) return@launch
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
        persistEnabled = { enabled -> prefs.edit { putBoolean("iptv_vod_enabled", enabled) } },
        repoFactory = { storePlatform.createVodRepository(httpClient) },
        ioDispatcher = ioDispatcher,
    )

    val sports = SportsController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : SportsHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override fun catalogGen(): Long = catalogProjectionGen.get()
            override suspend fun queryChannelProgramsAsync(
                channels: List<ChannelEntity>,
                windowStartSec: Long,
                windowEndSec: Long,
            ): Map<String, List<EpgProgramEntity>> =
                this@DialbirdStore.queryChannelPrograms(channels, windowStartSec, windowEndSec)
            override fun scheduleTvHomeChannelSync() = this@DialbirdStore.scheduleTvHomeChannelSync()
            override fun reclassifyLocalChannelsAsync() = this@DialbirdStore.reclassifyLocalChannelsAsync()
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
            override fun catalogGen(): Long = catalogProjectionGen.get()
            override fun buildUserMarketPrefs(): UserMarketPrefs = this@DialbirdStore.buildUserMarketPrefs()
            override suspend fun reloadCatalogFromDb() = this@DialbirdStore.reloadCatalogFromDb()
            override fun rebuildEpgAndSportsIndex() = this@DialbirdStore.rebuildEpgAndSportsIndex()
            override fun refreshSportsData(force: Boolean) = this@DialbirdStore.refreshSportsData(force = force)
            override fun evaluateAutoDvrRules() {
                if (_uiState.value.enabledModules.effectiveDvr) dvr.evaluateAutoDvrRules()
                evaluateFollowedProgrammesAsync()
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
            override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
                this@DialbirdStore.resolveAuthoritativeChannel(channel)
            override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? =
                this@DialbirdStore.liveRequest(channel)
            override fun liveRequestAtDnsIndex(channel: ChannelEntity, backupDnsIndex: Int): ResolvedPlaybackRequest? =
                this@DialbirdStore.liveRequestAtDnsIndex(channel, backupDnsIndex)
            override fun xtreamDnsCandidateCount(sourceId: String): Int =
                (withPlaybackSecrets(sourceId) { StreamUrlResolver.resolveXtreamBaseCandidates(it).size } ?: 1).coerceAtLeast(1)
            override fun currentEngineConfig(channelId: String?): PlayerEngineConfig =
                this@DialbirdStore.currentEngineConfig(channelId)
            override fun selectSection(section: NavSection) {
                this@DialbirdStore.selectSection(section)
            }
            override fun openPromotedTile(channel: ChannelEntity) =
                openPromotedTile(channel, preferredDnsIndex = 0)
            override fun openPromotedTile(channel: ChannelEntity, preferredDnsIndex: Int) {
                openChannelInSinglePlayerInternal(
                    channel = channel,
                    feedOptions = emptyList(),
                    activeFeedIdx = 0,
                    gameId = null,
                    originTeamKey = null,
                    preservePromotedMultiView = true,
                    preferredDnsIndex = preferredDnsIndex,
                )
            }
            override fun refreshActiveConfiguredSecrets() = this@DialbirdStore.refreshActiveConfiguredSecrets()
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
        initialDecoderCap = _uiState.value.multiViewDecoderCap,
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        mainImmediate = mainImmediate,
        nowMs = storePlatform::currentTimeMs,
    )
    val recommendedMultiViewDecoderCap: Int get() = multiView.recommendedDecoderCap

    private var promotedMultiViewSnapshot: MultiViewController.PromotedMultiViewSnapshot?
        get() = multiView.promotedMultiViewSnapshot
        set(value) { multiView.promotedMultiViewSnapshot = value }

    val lan = LanOnboardingController(
        parent = parentScope,
        ui = uiStateAccess,
        host = object : LanHost {
            override fun openSettings() = selectSection(NavSection.SETTINGS)
            override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) {
                check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                this@DialbirdStore.persistSource(source, secrets)
            }
            override fun syncSingleSource(sourceId: String) = this@DialbirdStore.syncSingleSource(sourceId)
            override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean): String =
                this@DialbirdStore.importBackupJson(raw, passphrase, allowPlaintextCredentials)
            override suspend fun exportQuickClonePayload(includeCredentials: Boolean): String =
                this@DialbirdStore.exportQuickClonePayload(includeCredentials = includeCredentials)
            override suspend fun configureJellyfin(serverUrl: String, username: String, password: String): String {
                check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                return jellyfin.configureJellyfinFromLan(serverUrl, username, password)
            }
            override suspend fun configureSmb(sub: WebSmbSubmission): String {
                check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                return dvr.configureSmbFromLan(sub)
            }
            override fun timeZone(): kotlinx.datetime.TimeZone {
                val cur = _uiState.value
                return localeHost.displayTimeZone(cur.useDeviceLocalTimezone, cur.manualTimezoneId)
            }
        },
        platform = resolvedLanPlatform,
        toasts = toasts,
        strings = strings,
        editorHandlerFactory = { buildLanPlaylistEditorHandler() },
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
            get() = this@DialbirdStore.previousPlayedChannelId
            set(value) { this@DialbirdStore.previousPlayedChannelId = value }
        override val rawEnabledChannelsById: Map<String, ChannelEntity> get() = this@DialbirdStore.rawEnabledChannelsById
        override val enabledChannelsById: Map<String, ChannelEntity> get() = this@DialbirdStore.enabledChannelsById
        override val rawReplays: List<SportsReplayEntity> get() = this@DialbirdStore.rawReplays

        override fun clearSubtitleCues() { _subtitleCues.value = emptyList() }
        override fun clearSavedPlayerChannelId() = storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        override fun clearSleepTimer() {
            _sleepTimerEndsAtMs.value = null
            sleepTimerJob?.cancel()
        }
        override fun hasSlot0(): Boolean = playbackEngine.hasSlot(0)
        override fun hasActivePlayback(): Boolean = playbackEngine.hasActivePlayback()
        override fun pauseSlot0ForCastWarning() {
            if (playbackEngine.hasSlot(0)) {
                slot0Handle().pause()
            }
        }
        override fun cancelSlot0LocalTimersBeforeCast() {
            errorRecoveryJob?.cancel()
            stallWatchdogJob?.cancel()
            afrResyncJob?.cancel()
            sustainedPlayJob?.cancel()
            watchProgressJob?.cancel()
            watchProgressJob = null
            backgroundLiveAudioActive = false
            playbackServiceHook.stop()
        }
        override fun releaseSlot0() { playbackEngine.releaseSlot(0) }
        override fun stopGuidePreview() = this@DialbirdStore.stopGuidePreview()
        override fun releaseMultiViewPlayers() = this@DialbirdStore.releaseMultiViewPlayers()
        override fun selectSection(section: NavSection) = this@DialbirdStore.selectSection(section)
        override fun updateScoreAlertPolling() = this@DialbirdStore.updateScoreAlertPolling()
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
            this@DialbirdStore.archiveRequest(channel, program)
        override fun replayRequest(replay: SportsReplayEntity) = this@DialbirdStore.replayRequest(replay)
        override fun iptvVodRequest(item: VodCatalogItem, episode: VodEpisodeItem?) =
            this@DialbirdStore.iptvVodRequest(item, episode)
        override fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget) =
            this@DialbirdStore.buildJellyfinCastRequest(target)
        override fun persistActiveNonLiveProgress(includeJellyfin: Boolean) =
            this@DialbirdStore.persistActiveNonLiveProgress(includeJellyfin)
        override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) =
            this@DialbirdStore.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)
        override fun reportJellyfinProgressAsync(
            plan: JellyfinPlaybackPlan,
            positionMs: Long,
            isPaused: Boolean,
            isTranscoding: Boolean,
            stopped: Boolean,
        ) = this@DialbirdStore.reportJellyfinProgressAsync(plan, positionMs, isPaused, isTranscoding, stopped)
        override fun bindCastProgressOwner(profileId: String?) {
            activeCastOwnerProfileId = profileId
        }
        override fun recordRecentChannelAsync(channelId: String) {
            val profileId = activeCastOwnerProfileId ?: return
            if (profileId == _uiState.value.activeProfile.id && profileId != ProfileController.LOCKED_PROFILE_ID) {
                recordConfirmedChannel(profileId, channelId)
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
            val owner = activeCastOwnerProfileId ?: return
            this@DialbirdStore.saveWatchProgressInternal(itemType, itemId, title, channelId, positionMs, durationMs, profileId = owner)
        }
        override fun clearWatchProgress(itemKey: String) {
            val owner = activeCastOwnerProfileId ?: return
            this@DialbirdStore.clearWatchProgress(itemKey, owner)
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

    private fun recordConfirmedChannel(profileId: String, channelId: String) {
        val last = _uiState.value.lastChannelId
        if (last != null && last != channelId) previousPlayedChannelId = last
        prefs.edit { putString(ProfileController.lastChannelPrefKey(profileId), channelId) }
        _uiState.update { it.copy(lastChannelId = channelId) }
        val watchedAt = storePlatform.currentTimeMs() / 1000L
        parentScope.launch(ioDispatcher) {
            db.recentChannelDao().upsert(
                RecentChannelEntity(channelId = channelId, lastWatchedEpochSec = watchedAt, profileId = profileId),
            )
        }
    }

    /** A queued callback from an old preparation must not affect a replacement tile or tune. */
    private fun isCurrentSlot(slot: PlayerSlotState): Boolean {
        val current = playbackEngine.slots.value[slot.slotId] ?: return false
        return current.prepGen == slot.prepGen && current.channelId == slot.channelId
    }

    private fun observeLiveSlot(slot: PlayerSlotState, outcome: StreamOutcome?) {
        if (!slot.isLive || slot.channelId.isBlank() || !isCurrentSlot(slot)) return
        val state = _uiState.value
        if (state.activeProfile.id == ProfileController.LOCKED_PROFILE_ID || state.cast.isConnectingOrConnected) return
        val channel = if (slot.isMultiView) {
            if (state.activeSection != NavSection.MULTI_VIEW) return
            state.multiView.tileChannels.getOrNull(slot.slotId) ?: return
        } else {
            if (slot.slotId != 0 || isSlot0CallbackStale() || activePlaybackOwnerProfileId != state.activeProfile.id) return
            (activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel ?: return
        }
        if (channel.channelId != slot.channelId) return
        if (outcome == null) {
            reliability.begin(slot.slotId, slot.prepGen, slot.channelId, channel.sourceId)
            return
        }
        reliability.observe(
            slot.slotId, slot.prepGen, slot.channelId, channel.sourceId, outcome,
            backend = slot.activeEngineBackend,
            bytesRead = playbackEngine.mediaBytesRead(slot.slotId, slot.prepGen),
        )
        if ((outcome == StreamOutcome.PICTURE || outcome == StreamOutcome.AUDIO) && !slot.isMultiView && isHostForeground &&
            liveHistory.confirm(singlePlayerTargetSeq, slot.channelId, activePlaybackOwnerProfileId, state.activeProfile.id)
        ) recordConfirmedChannel(state.activeProfile.id, slot.channelId)
    }

    private val engineListener = object : PlaybackEngineListener {
        override fun onPoolChanged() {
            val active = syncLocalPlaybackActivityGate()
            _playbackActive.value = active
            _playerPoolRevision.update { it + 1 }
        }

        override fun onPlaybackActivityChanged() {
            val active = syncLocalPlaybackActivityGate()
            _playbackActive.value = active
            updateScoreAlertPolling()
        }

        override fun onVideoFormatChanged(
            slotId: Int,
            width: Int,
            height: Int,
            fps: Int,
            fpsFloat: Float,
            displayAspectRatio: Float,
            hdrFormat: String,
        ) {
            if (slotId != 0 || isSlot0CallbackStale()) return
            parentScope.launch(mainImmediate) {
                if (isSlot0CallbackStale()) return@launch
                _uiState.update { cur ->
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            decodedWidth = width,
                            decodedHeight = height,
                            decodedFps = fps,
                            decodedFpsFloat = fpsFloat,
                            displayAspectRatio = displayAspectRatio,
                        )
                    )
                }
                refreshTrackOptions(0)
                val spState = _uiState.value.singlePlayer
                val liveChId = spState.activeChannelId
                val liveTitle = rawEnabledChannelsById[liveChId]?.title ?: spState.title
                if (spState.isLiveStream && !spState.isCatchupPlayback && !spState.isReplayPlayback &&
                    liveChId.isNotEmpty() && width > 0 && height > 0
                ) {
                    parentScope.launch(ioDispatcher) {
                        if (storePlatform.recordVerifiedStreamStats(liveChId, liveTitle, width, height, fps, hdrFormat)) {
                            val snap = storePlatform.snapshotVerifiedStreamStats()
                            withContext(mainImmediate) {
                                _uiState.update { it.copy(verifiedStreamStats = snap) }
                            }
                        }
                    }
                }
            }
        }

        override fun onVideoStall(slotId: Int, channelId: String) {
            val slot = playbackEngine.slots.value[slotId]?.takeIf { it.channelId == channelId } ?: return
            parentScope.launch(mainImmediate) {
                if (!isCurrentSlot(slot)) return@launch
                observeLiveSlot(slot, StreamOutcome.STALLED)
                if (slot.isMultiView && slot.isLive && isHostForeground &&
                    _uiState.value.activeSection == NavSection.MULTI_VIEW
                ) {
                    val tile = resolvedTilePlayback.getSlot(slotId) ?: return@launch
                    multiView.handleTerminalTileError(tile, slot.prepGen, channelId, null,
                        str(VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY), PlaybackErrorCode.UNAVAILABLE, transportFailure = true)
                }
            }
        }

        override fun onFirstVideoFrame(slotId: Int, streamUrl: String) {
            val slot = playbackEngine.slots.value[slotId] ?: return
            if (streamUrl.isNotBlank() && slot.currentStreamUrl.isNotBlank() && slot.currentStreamUrl != streamUrl) return
            parentScope.launch(mainImmediate) {
                if (!isCurrentSlot(slot)) return@launch
                observeLiveSlot(slot, StreamOutcome.PICTURE)
                if (slotId == 0 && !isSlot0CallbackStale()) {
                    stallWatchdogJob?.cancel()
                    refreshTrackOptions(0)
                    _uiState.update { cur ->
                        cur.copy(
                            singlePlayer = cur.singlePlayer.copy(
                                isBuffering = false,
                                stallDetected = false,
                                errorMessage = null,
                                errorCode = PlaybackErrorCode.NONE,
                            )
                        )
                    }
                    sustainedPlayJob?.cancel()
                    val chId = _uiState.value.singlePlayer.activeChannelId
                    val gen = slotState0()?.prepGen ?: -1L
                    sustainedPlayJob = parentScope.launch {
                        delay(8_000L)
                        val curState = slotState0()
                        if (!playbackEngine.hasSlot(0) || curState == null || curState.prepGen != gen) return@launch
                        circuitBreaker.resetChannelFailures(streamUrl)
                        if (chId.isNotEmpty()) {
                            feedHealthStore.clearChannel(chId)
                            _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
                        }
                    }
                } else if (_uiState.value.activeSection == NavSection.MULTI_VIEW) {
                    multiView.onTileFirstFrame(slotId)
                }
            }
        }

        override fun onPlayWhenReadyChanged(slotId: Int, playWhenReady: Boolean) {
            if (slotId != 0 || isSlot0CallbackStale()) return
            parentScope.launch(mainImmediate) {
                if (isSlot0CallbackStale()) return@launch
                _uiState.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = !playWhenReady && !pausedByAfrResync))
                }
                if (!playWhenReady) {
                    stallWatchdogJob?.cancel()
                }
                val plexTarget = activeTarget as? ActivePlaybackTarget.PlexItemTarget
                if (plexTarget != null) {
                    reportPlexTimelineTransition(
                        target = plexTarget,
                        state = if (playWhenReady) "playing" else "paused",
                    )
                }
                if (backgroundLiveAudioActive && !isHostForeground && playbackServiceHook.isRunning) {
                    val sp = _uiState.value.singlePlayer
                    playbackServiceHook.update(
                        title = sp.title,
                        subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                        isPlaying = playWhenReady,
                    )
                }
            }
        }

        override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
            if (status == SlotPlaybackStatus.BUFFERING) {
                playbackEngine.slots.value[slotId]?.let { slot ->
                    parentScope.launch(mainImmediate) { observeLiveSlot(slot, null) }
                }
            }
            if (slotId != 0 && status == SlotPlaybackStatus.READY && _uiState.value.playerEngineUnavailable) {
                // Any slot (multi-view tile, preview) playing proves the engine library loads again.
                parentScope.launch(mainImmediate) { setPlayerEngineUnavailable(false) }
            }
            if (slotId != 0 || isSlot0CallbackStale()) return
            parentScope.launch(mainImmediate) {
                if (isSlot0CallbackStale()) return@launch
                val buffering = status == SlotPlaybackStatus.BUFFERING
                _uiState.update { cur ->
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            isBuffering = buffering,
                            stallDetected = if (!buffering) false else cur.singlePlayer.stallDetected,
                        )
                    )
                }
                if (buffering && !_uiState.value.singlePlayer.isPaused) {
                    val gen = slotState0()?.prepGen ?: -1L
                    restartStallWatchdog(gen)
                } else if (status == SlotPlaybackStatus.READY) {
                    stallWatchdogJob?.cancel()
                    // The engine demonstrably works again (e.g. libmpv restored and a retry succeeded).
                    setPlayerEngineUnavailable(false)
                    maybeRestoreSavedVodTracksAndRefresh(0)
                }
            }
        }

        override fun onTracksChanged(slotId: Int) {
            if (slotId == 0 && !isSlot0CallbackStale()) {
                parentScope.launch(mainImmediate) {
                    maybeRestoreSavedVodTracksAndRefresh(0)
                }
            }
        }

        override fun onCuesChanged(slotId: Int, cues: List<TextCue>) {
            if (slotId == 0 && !isSlot0CallbackStale()) {
                _subtitleCues.value = cues
            }
        }

        override fun onSeekableChanged(slotId: Int, isSeekable: Boolean) {
            if (slotId != 0 || isSlot0CallbackStale()) return
            parentScope.launch(mainImmediate) {
                if (!isSlot0CallbackStale()) {
                    _uiState.update { cur ->
                        if (cur.singlePlayer.isSeekable == isSeekable) cur
                        else cur.copy(singlePlayer = cur.singlePlayer.copy(isSeekable = isSeekable))
                    }
                }
            }
        }

        override fun onExternalPlaybackCommand(slotId: Int, wantPlay: Boolean) {
            if (slotId == 0) {
                parentScope.launch(mainImmediate) {
                    if (wantPlay) resumeSinglePlayerIfPaused() else pauseSinglePlayerIfPlaying()
                }
            }
        }

        override fun onExternalStopCommand(slotId: Int) {
            if (slotId == 0) {
                parentScope.launch(mainImmediate) {
                    closeSinglePlayer()
                }
            }
        }

        override fun onStreamEnded(slotId: Int) {
            val slot = playbackEngine.slots.value[slotId]
            parentScope.launch(mainImmediate) {
                if (slot != null) {
                    if (!isCurrentSlot(slot)) return@launch
                    observeLiveSlot(slot, StreamOutcome.INTERRUPTED)
                }
                handleSlotStreamEnded(slotId)
            }
        }

        override fun onStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
            parentScope.launch(mainImmediate) {
                handleStreamUnavailable(slotId, errorCode, message)
            }
        }

        override fun onSlotError(slotId: Int, event: SlotErrorEvent) {
            val slot = playbackEngine.slots.value[slotId]
            parentScope.launch(mainImmediate) {
                if (slot != null) {
                    if (!isCurrentSlot(slot)) return@launch
                    ProviderReliability.classify(event)?.let { observeLiveSlot(slot, it) }
                }
                handleSlotPlayerError(slotId, event)
            }
        }
    }

    init {
        IptvHttpClient.hydrateDohPrefs(prefs)
        wirePlayerCallbacks()
        if (autoStartStartupLoads) {
            startBackgroundInitialization()
        }
        storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { savedChId ->
                pendingDeepLink = PendingDeepLink.Channel(
                    channelId = savedChId,
                    createdAtMs = storePlatform.elapsedRealtimeMs(),
                )
            }
    }

    private fun launchStartupCatalogCacheLoad() {
        parentScope.launch(ioDispatcher) {
            val stSnap = _uiState.value
            if (!stSnap.enabledModules.iptvLive) return@launch
            // PAR-01: behind the locked placeholder the cache is neither shown nor deleted (it belongs to the
            // restored profile and is applied once that profile's PIN is verified).
            if (stSnap.isProfileSelectionRequired) return@launch
            val parentRules = parental.rules()
            val activeProf = stSnap.activeProfile
            val profileCacheDisallowed = activeProf.isKidsProfile ||
                !ChannelGrouping.read(prefs, activeProf.id).isEmpty ||
                !activeProf.allowedGroupsJson.isNullOrBlank() ||
                !activeProf.countryFilterJson.isNullOrBlank()
            val cacheEnabled = stSnap.startupCatalogCacheEnabled
            if (parentRules.enabled || profileCacheDisallowed) {
                storePlatform.clearStartupCatalogCache()
                withContext(mainImmediate) {
                    _uiState.update { it.copy(startupCacheStats = StartupCacheStats()) }
                }
                return@launch
            }
            val (snap, stats) = if (storePlatform is SuspendStartupCatalogReader) {
                storePlatform.readStartupCatalog(cacheEnabled, parentRules.enabled)
            } else {
                storePlatform.loadStartupCatalog(cacheEnabled, parentRules.enabled)
            }
            if (snap != null && !snap.profileId.equals(activeProf.id, ignoreCase = false)) {
                storePlatform.clearStartupCatalogCache()
                withContext(mainImmediate) {
                    _uiState.update { it.copy(startupCacheStats = StartupCacheStats()) }
                }
                return@launch
            }
            if (cacheEnabled && snap != null && catalogProjectionGen.get() == 0L && latestRawEnabledChannels.get().isEmpty()) {
                val cachedSources = StartupCatalogCache.toSourceEntities(snap)
                    .map { it.withDispatcharrConnectionPolicy(secretStore::getSecrets) }
                val cachedChannels = StartupCatalogCache.toChannelEntities(snap, parentRules, activeProfile = activeProf)
                val cachedEpg = StartupCatalogCache.toEpgSummaryMap(snap)
                val cachedById = cachedChannels.associateBy { it.channelId }
                withContext(mainImmediate) {
                    if (catalogProjectionGen.get() == 0L && latestRawEnabledChannels.get().isEmpty()) {
                        if (_uiState.value.activeProfile != activeProf || _uiState.value.effectiveParentRules.enabled) return@withContext
                        enabledChannelsById = cachedById
                        _uiState.update { cur ->
                            cur.copy(
                                hasLoadedCatalog = true,
                                sources = cachedSources,
                                visibleChannels = cachedChannels,
                                allEnabledChannels = cachedChannels,
                                buckets = snap.buckets,
                                favoriteOrderIds = if (hasLoadedFavoritesFromRoom) cur.favoriteOrderIds else snap.favoriteOrderIds,
                                favoriteChannelIds = if (hasLoadedFavoritesFromRoom) cur.favoriteChannelIds else snap.favoriteOrderIds.toSet(),
                                recentChannelIds = if (hasLoadedRecentsFromRoom) cur.recentChannelIds else snap.recentChannelIds,
                                epgByChannelId = if (cur.epgByChannelId.isEmpty()) cachedEpg else cur.epgByChannelId,
                                epgSummaryEpochSec = if (cur.epgSummaryEpochSec == 0L) snap.savedAtEpochSec else cur.epgSummaryEpochSec,
                                startupCacheStats = stats,
                            )
                        }
                        if (!_uiState.value.isSyncing) {
                            sync.publishSyncStatusText(computeIdleSyncStatusText(cachedSources, snap.totalVisibleCount))
                        }
                    } else {
                        _uiState.update { it.copy(startupCacheStats = stats) }
                    }
                }
                return@launch
            }
            withContext(mainImmediate) {
                _uiState.update { it.copy(startupCacheStats = stats) }
            }
        }
    }

    fun retryCustomSeedBootstrap() {
        if (runCustomSeedBootstrap == null) return
        val cur = _uiState.value
        if (cur.customSeedImportError == null || cur.customSeedImportPending) return
        hasCompletedSeedBootstrapGate = false
        _uiState.update { it.copy(customSeedImportPending = true, customSeedImportError = null) }
        startBackgroundInitialization(skipCustomSeed = false)
    }

    fun continueAfterCustomSeedFailure() {
        val cur = _uiState.value
        if (cur.customSeedImportError == null || cur.customSeedRecoveryRequired || cur.customSeedImportPending) return
        _uiState.update { it.copy(customSeedImportPending = false, customSeedImportError = null) }
        startBackgroundInitialization(skipCustomSeed = true)
    }

    private fun startBackgroundInitialization(skipCustomSeed: Boolean = false) {
        backgroundInitJob?.cancel()
        val initialSnap = _uiState.value
        val initialUiSaf = initialSnap.dvrSafFolderLabel
        val initialUiSmb = initialSnap.smbDvr
        val initialUiExtra = initialSnap.extraEpgDisplayHosts
        if (runCustomSeedBootstrap == null || skipCustomSeed) {
            if (initialSnap.enabledModules.iptvLive) {
                multiView.startDecoderCapProbe()
                parentScope.launch(ioDispatcher) {
                    storePlatform.getVodTrackPref("__warmup__")
                    val loadedVerified = storePlatform.readVerifiedStreamStats()
                    if (loadedVerified.isNotEmpty()) {
                        withContext(mainImmediate) {
                            _uiState.update { it.copy(verifiedStreamStats = loadedVerified + it.verifiedStreamStats) }
                        }
                    }
                }
            } else {
                parentScope.launch(ioDispatcher) {
                    storePlatform.getVodTrackPref("__warmup__")
                }
            }
        }
        backgroundInitJob = parentScope.launch(ioDispatcher) {
            if (!skipCustomSeed && runCustomSeedBootstrap != null) {
                val seedOutcome = runCustomSeedBootstrap.invoke()
                if (seedOutcome.state == CustomSeedBootstrapState.FAILED) {
                    val errMsg = seedOutcome.errorMessage?.takeIf { it.isNotBlank() }
                        ?: str(VmStringKey.ERR_SOURCE_CHANGE_FAILED)
                    withContext(mainImmediate) {
                        _uiState.update {
                            it.copy(
                                customSeedImportPending = false,
                                customSeedImportError = errMsg,
                                customSeedRecoveryRequired = seedOutcome.recoveryRequired,
                            )
                        }
                    }
                    return@launch
                }
                val modulesConfiguredAfterSeed = prefs.getBoolean("modules_configured", false)
                val onboardingDoneAfterSeed = prefs.getBoolean("onboarding_completed", false)
                val modulesAfterSeed = readStoredEnabledAppModules()
                withContext(mainImmediate) {
                    _uiState.update { cur ->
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
                            _uiState.update { it.copy(verifiedStreamStats = loadedVerified + it.verifiedStreamStats) }
                        }
                    }
                }
            }
            withContext(mainImmediate) {
                hasCompletedSeedBootstrapGate = true
                if (deferredForegroundStartPending && isHostForeground) {
                    deferredForegroundStartPending = false
                    onForegroundStart()
                }
            }
            val prevColdProfile = _uiState.value.activeProfile
            runSuspendCatching { profileController.initialize() }
            val resolvedColdProfile = _uiState.value.activeProfile
            if (resolvedColdProfile != prevColdProfile) {
                reloadProfileScopedState(resolvedColdProfile.id)
                reloadUxAndProfilePrefs(resolvedColdProfile.id)
                // D-17: the locked placeholder has no Plex Home binding; Plex follows the verified pick instead.
                if (_uiState.value.enabledModules.plex && !_uiState.value.isProfileSelectionRequired) {
                    plexController.onAppProfileSwitched(resolvedColdProfile)
                }
            } else {
                reloadUxAndProfilePrefs(resolvedColdProfile.id)
            }
            uxPersonalization.warmCaptionOffsetsOnIo()
            if (_uiState.value.enabledModules.iptvLive) {
                launchStartupCatalogCacheLoad()
            }
            withContext(mainImmediate) {
                observeDatabase()
            }
            migrateLegacyExtraEpgUrlsLocked()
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
                extraHosts = buildExtraEpgDisplayHosts()
                refreshActiveConfiguredSecrets()
                recoveredKeystore = storePlatform.consumeCredentialStoreCorruptionRecoveryFlag()
                smbCfg = runCatching { smbSecretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                jfCfg = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                plexCfg = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                tmdbCfg = runCatching { tmdbSecretStore.getTmdbConfig() }.getOrDefault(TmdbConfig())
                safLabel = resolvedDvrPlatform.describeConfiguredTree()
            }

            // v3.3.0 -> v3.4.0 upgrade inference: preserve saved IPTV, Plex, Jellyfin, and DVR setups when module toggles weren't persisted yet.
            val curBeforeInfer = _uiState.value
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
                persistEnabledAppModules(effectiveModules, configured = true)
                withContext(mainImmediate) {
                    _uiState.update { cur ->
                        val provisional = cur.copy(
                            enabledModules = effectiveModules,
                            modulesConfigured = true,
                            iptvVodEnabled = effectiveModules.iptvVod,
                            jellyfin = if (effectiveModules.jellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                                jellyfinConfigToUiState(jfCfg, cur.jellyfin)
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
                persistEnabledAppModules(effectiveModules, configured = true)
            }
            if (effectiveModules.iptvLive && !initialSnap.enabledModules.iptvLive) {
                multiView.startDecoderCapProbe()
                launchStartupCatalogCacheLoad()
            }
            storePlatform.onEnabledAppModulesChanged(effectiveModules)

            val shouldHydrateJellyfin = effectiveModules.jellyfin
            userSync.initialize()
            if (shouldHydrateJellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                if (recoveredKeystore && !jfCfg.isConfigured) {
                    storePlatform.shutdownJellyfinImageLoader()
                }
                syncJellyfinArtworkAuth(jfCfg)
            }
            val cutoffMs = storePlatform.currentTimeMs() - 30L * 86_400_000L
            runSuspendCatching { db.playbackProgressDao().pruneOlderThan(cutoffMs) }
            withContext(mainImmediate) {
                _uiState.update { cur ->
                    cur.copy(
                        dvrSafFolderLabel = if (cur.dvrSafFolderLabel == initialUiSaf) (safLabel ?: cur.dvrSafFolderLabel) else cur.dvrSafFolderLabel,
                        smbDvr = if (cur.smbDvr == initialUiSmb) dvr.smbConfigToUiState(smbCfg) else cur.smbDvr,
                        jellyfin = if (shouldHydrateJellyfin && jellyfin.jellyfinCredentialGen.get() == startupCredGen) {
                            jellyfinConfigToUiState(jfCfg, cur.jellyfin)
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
            }
            if (effectiveModules.effectiveDvr && smbCfg.isConfigured && _uiState.value.smbDvr.enabled) {
                dvr.syncSharedNasDvrLibrary(silent = true)
            }
            if (effectiveModules.plex) {
                plexController.initializeFromStore()
                vodDownloadController.refreshPlexSmartRules(_uiState.value.activeProfile.id)
            }

            if (effectiveModules.effectiveSports) {
                withContext(mainImmediate) {
                    sports.bootstrap()
                }
            }
            val stSnap = _uiState.value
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
                    maybeSyncOnLaunch()
                }
            }
            // The integrity scan is advisory. Let the first library and guide requests start
            // before it walks the database, especially on TVs with a large saved EPG.
            val dbCheck = runSuspendCatching { db.runIntegrityQuickCheck() }.getOrNull()
            if (dbCheck != null && !dbCheck.ok) {
                withContext(mainImmediate) {
                    showToast(str(VmStringKey.ERR_DATABASE_INTEGRITY_WARNING, dbCheck.messages.firstOrNull().orEmpty()))
                }
            }
        }
    }

    /**
     * Re-evaluates module inference after user sync applies remote state when the user has not
     * explicitly configured module toggles yet. Preserves all explicit `false` choices once configured.
     */
    private suspend fun applyUserSyncModuleInference() {
        val cur = _uiState.value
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
        val prev = _uiState.value.enabledModules
        persistEnabledAppModules(resolved, configured = true)
        withContext(mainImmediate) {
            _uiState.update { state ->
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
            applyModuleTransitionEffects(prev = prev, normalized = resolved)
        }
    }

    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
    private fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String = strings.quantity(key, count, *args)

    private fun updateRawEnabledIndexes(channels: List<ChannelEntity>) {
        rawEnabledChannelsById = channels.associateBy { it.channelId }
        val byFeed = HashMap<String, MutableList<ChannelEntity>>()
        val byTitle = HashMap<String, MutableList<ChannelEntity>>()
        val byTvg = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in channels) {
            val fk = ch.canonicalKey.trim()
            if (fk.isNotEmpty()) byFeed.getOrPut(fk) { ArrayList(2) }.add(ch)
            val nt = ParentalGate.normalizeTitleForMatch(ch.title)
            if (nt.isNotEmpty()) byTitle.getOrPut(nt) { ArrayList(2) }.add(ch)
            if (ch.tvgIdLower.isNotEmpty()) byTvg.getOrPut(ch.tvgIdLower) { ArrayList(2) }.add(ch)
        }
        rawChannelsByFeedKey = byFeed
        rawChannelsByNormTitle = byTitle
        rawChannelsByTvgIdLower = byTvg
    }

    private fun resolveEffectiveAudioGainPercent(channelId: String? = null, state: MainUiState = _uiState.value): Int {
        val chGain = channelId?.let { state.channelPrefs[it]?.audioGainPercent }
            ?.takeIf { it != PlaybackConstants.MIN_AUDIO_GAIN_PERCENT }
        return PlaybackConstants.clampAudioGainPercent(chGain ?: state.audioGainPercent)
    }

    private fun resolveChannelPreferredEngine(channelId: String? = null, state: MainUiState = _uiState.value): PlaybackEnginePreference {
        val chPref = channelId?.let { state.channelPrefs[it]?.preferredEngine }
            ?.takeIf { !it.equals(PlaybackEnginePreference.AUTO.name, ignoreCase = true) }
            ?.let { PlaybackEnginePreference.fromString(it) }
        return chPref ?: state.playbackEnginePreference
    }

    fun currentEngineConfig(channelId: String? = null): PlayerEngineConfig {
        val st = _uiState.value
        val chPref = channelId?.let { st.channelPrefs[it] }
        val spOverride = if (channelId == st.singlePlayer.activeChannelId) st.singlePlayer.videoDecoderOverride else null
        val prefDec = spOverride
            ?: chPref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
            ?: st.videoDecoderMode
        val prefAudio = chPref?.preferredAudioMode?.takeIf { it != "AUTO" }?.let { AudioOutputMode.fromString(it) }
            ?: st.audioOutputMode
        val audioOffset = (chPref?.audioOffsetMs?.takeIf { it != 0 } ?: st.audioSyncOffsetMs).coerceIn(-1000, 1000)
        val audioGain = resolveEffectiveAudioGainPercent(channelId, st)
        val enginePref = resolveChannelPreferredEngine(channelId, st)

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
        val st = _uiState.value
        return UserMarketPrefs(
            primaryMetroKeys = st.selectedMetros,
            enabledRegions = st.selectedRegions,
            allMetros = st.availableMetros,
        )
    }

    private fun isSlot0CallbackStale(): Boolean {
        if (zapDebounceJob?.isActive == true) return true
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen) return true
        val slot0 = slotState0() ?: return true
        return slot0.channelId != sp.activeChannelId
    }

    private fun syncLocalPlaybackActivityGate(): Boolean {
        val playerActive = playbackEngine.hasActivePlayback()
        storePlatform.onLocalPlaybackActiveChanged(playerActive || savedRecordingOpen)
        return playerActive
    }

    private fun wirePlayerCallbacks() {
        playbackEngine.updateCaptionOffsetMs(_uiState.value.captionStyle.offsetMs)
        playbackEngine.updateBroadcastLoudnessMode(_uiState.value.broadcastLoudnessMode)
        playbackEngine.addListener(engineListener)
        slotObserverJob?.cancel()
        slotObserverJob = parentScope.launch(mainImmediate) {
            playbackEngine.slots.collectLatest { slotsMap ->
                for (slot in slotsMap.values) {
                    if (slot.isRadio && slot.isPlaying && !slot.firstFrameRendered && !slot.isBuffering) {
                        observeLiveSlot(slot, StreamOutcome.AUDIO)
                    }
                }
                val slot0 = slotsMap[0] ?: return@collectLatest
                if (isSlot0CallbackStale()) return@collectLatest
                val backend = slot0.activeEngineBackend
                val gain = slot0.clampedAudioGainPercent
                _uiState.update { cur ->
                    val sp = cur.singlePlayer
                    if (!sp.isSinglePlayerOpen || (sp.activeEngineBackend == backend && sp.audioGainPercent == gain)) {
                        cur
                    } else {
                        cur.copy(singlePlayer = sp.copy(activeEngineBackend = backend, audioGainPercent = gain))
                    }
                }
            }
        }
        playbackServiceHook.setOnStartPromotionFailedListener { failedAttemptId ->
            parentScope.launch(mainImmediate) {
                onBackgroundFgsPromotionFailed(failedAttemptId)
            }
        }
    }

    private fun handleStreamUnavailable(index: Int, code: PlaybackErrorCode, message: String) {
        val stNow = _uiState.value
        if (index == 0 && !stNow.singlePlayer.isSinglePlayerOpen && stNow.guidePreviewChannelId != null) {
            stopGuidePreview()
            if (code != PlaybackErrorCode.RECORDING_HANDOFF) showToast(message)
        } else {
            val previousAudio = stNow.multiView.audioPlayingTileIndex
            _uiState.update { state ->
                when {
                    index == 0 && state.singlePlayer.isSinglePlayerOpen -> state.copy(
                        singlePlayer = state.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = message,
                            errorCode = code,
                        )
                    )
                    state.activeSection == NavSection.MULTI_VIEW -> {
                        val updated = state.multiView.copy(
                            tileErrors = state.multiView.tileErrors + (index to message),
                            tileErrorCodes = state.multiView.tileErrorCodes + (index to code),
                        )
                        state.copy(multiView = updated.copy(audioPlayingTileIndex = updated.availableAudioTile(previousAudio)))
                    }
                    else -> state
                }
            }
            val nextAudio = _uiState.value.multiView.audioPlayingTileIndex
            if (nextAudio != previousAudio) resolvedTilePlayback.setFocusedAudioSlot(nextAudio)
            if (index == 0 && backgroundLiveAudioActive && !isHostForeground) {
                backgroundLiveAudioActive = false
                playbackServiceHook.stop()
            }
            showToast(message)
        }
    }

    private fun restartStallWatchdog(expectedGen: Long) {
        stallWatchdogJob?.cancel()
        if (expectedGen <= 0L) return
        stallWatchdogJob = parentScope.launch {
            delay(14_000L)
            val slot = slotState0() ?: return@launch
            val st = _uiState.value.singlePlayer
            if (slot.prepGen == expectedGen && st.isSinglePlayerOpen && st.isBuffering && !st.isPaused) {
                _uiState.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(stallDetected = true))
                }
            }
        }
    }

    private fun applyChannelFiltersAndBuckets(
        allEnabled: List<ChannelEntity>,
        hiddenGroups: Set<String>,
        groupPrefs: Map<String, GroupPrefEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules = _uiState.value.parent,
        sources: List<PlaylistSourceEntity> = _uiState.value.sources,
        activeProfile: UserProfileEntity = _uiState.value.activeProfile,
    ): Pair<List<ChannelEntity>, List<String>> {
        val st = _uiState.value
        val sourceTypes = HashMap<String, String>(sources.size)
        for (src in sources) sourceTypes[src.id] = src.sourceType
        val effectiveCountryFilter = ProfileController.effectiveCountryFilter(
            CountryFilterConfig(
                allowedCountries = st.allowedCountries,
                includeUntagged = st.countryFilterIncludeUntagged,
                mode = st.countryFilterMode,
            ),
            activeProfile,
        )
        return CatalogSortPolicy.filterAndSortVisible(
            allEnabled = allEnabled,
            hiddenGroups = hiddenGroups,
            groupPrefs = groupPrefs,
            channelPrefs = channelPrefs,
            parent = parent,
            countryFilter = effectiveCountryFilter,
            titleOptimizer = TitleOptimizerConfig(
                enabled = st.titleOptimizerEnabled,
                stripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
                words = st.titleOptimizerWords,
            ),
            sourceTypeBySourceId = sourceTypes,
        )
    }

    private fun extractAvailableCustomGroups(
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules,
    ): List<String> = channelPrefs.values
        .mapNotNull { it.customGroup?.trim()?.takeIf { g -> g.isNotEmpty() } }
        .filterNot { g -> parent.restricted && g in parent.groups }
        .distinct()
        .sorted()

    private fun requireUnlockedMutation(): Boolean {
        if (!_uiState.value.isMutationRestricted) return true
        showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
        selectSection(NavSection.SETTINGS)
        return false
    }

    internal fun canAccessOfflineDownload(
        entry: VodDownloadEntity,
        state: MainUiState = _uiState.value,
    ): Boolean = OfflineDownloadPolicy.canAccess(entry, state)

    private fun filterRecordingsForState(
        recordings: List<Recording>,
        state: MainUiState,
        channelsByIdOverride: Map<String, ChannelEntity>? = null,
    ): List<Recording> {
        if (recordings.isEmpty()) return emptyList()
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val hasProfileGroupFilter = !state.activeProfile.allowedGroupsJson.isNullOrBlank()
        val hasProfileCountryFilter = ProfileController.parseCountryFilter(state.activeProfile.countryFilterJson)?.isActive == true
        if (!effRules.restricted && !hasProfileGroupFilter && !hasProfileCountryFilter) return recordings
        val byId = channelsByIdOverride
            ?: rawEnabledChannelsById.ifEmpty { enabledChannelsById.ifEmpty { state.allEnabledChannels.associateBy { it.channelId } } }
        val useRawSecondary = rawEnabledChannelsById.isNotEmpty() && byId === rawEnabledChannelsById
        val sourceTypesById = if (hasProfileCountryFilter) state.sources.associate { it.id to it.sourceType } else emptyMap()
        return recordings.filter { rec ->
            if (effRules.restricted && !ParentalGate.allowsRecording(
                    recording = rec,
                    channelsById = byId,
                    rules = effRules,
                    channelPrefs = state.channelPrefs,
                    channelsByFeedKey = if (useRawSecondary) rawChannelsByFeedKey else null,
                    channelsByNormTitle = if (useRawSecondary) rawChannelsByNormTitle else null,
                )
            ) {
                return@filter false
            }
            if (hasProfileGroupFilter || hasProfileCountryFilter) {
                val ch = byId[rec.channelId]
                if (ch != null) {
                    ProfileController.allowsChannel(
                        channel = ch,
                        profile = state.activeProfile,
                        customGroup = state.channelPrefs[ch.channelId]?.customGroup,
                        sourceType = sourceTypesById[ch.sourceId],
                    )
                } else if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
                    !hasProfileCountryFilter &&
                        (!hasProfileGroupFilter || ProfileController.allowsVodCategory(rec.groupKey, state.activeProfile))
                } else {
                    false
                }
            } else {
                true
            }
        }
    }

    private fun filterVodWatchlistForState(
        items: List<VodWatchlistItem>,
        state: MainUiState,
    ): List<VodWatchlistItem> {
        if (items.isEmpty()) return emptyList()
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return emptyList()
        val profileId = state.activeProfile.id
        val hasGroupGate = (effRules.restricted && effRules.groups.isNotEmpty()) ||
            !state.activeProfile.allowedGroupsJson.isNullOrBlank()
        val hasRatingCeiling = effRules.restricted && !effRules.maxRating.isNullOrBlank()
        return items.filter { item ->
            if (item.deleted) return@filter false
            if (item.profileId.isNotBlank() && item.profileId != profileId) return@filter false
            val itemRating = item.contentRating.trim()
            val itemCategory = item.categoryName.trim()
            if (effRules.restricted) {
                if (hasRatingCeiling && itemRating.isEmpty()) return@filter false
                if (itemRating.isNotEmpty()) {
                    if (!ParentalGate.allowsRating(itemRating, effRules)) return@filter false
                    if (effRules.blockAdult && ParentalGate.isAdultCategory(itemRating)) return@filter false
                }
            }
            if (hasGroupGate || itemCategory.isNotEmpty()) {
                if (!ParentalGate.allowsVodCategory(itemCategory, effRules, itemRating.ifEmpty { null }) ||
                    !ProfileController.allowsVodCategory(itemCategory, state.activeProfile)
                ) {
                    return@filter false
                }
            }
            val kindLower = item.itemKind.lowercase()
            val entryServer = item.serverIdentity.trim()
            val entryUser = item.userIdentity.trim()
            when {
                "plex" in kindLower || item.sourceId == "plex" -> {
                    if (state.plex.homeSessionLocked) return@filter false
                    if (state.modulesConfigured && !state.enabledModules.plex) return@filter false
                    val activeServer = state.plex.serverMachineId.trim()
                    if (entryServer.isNotEmpty() && activeServer.isNotEmpty() && entryServer != activeServer) return@filter false
                    val activeUser = state.plex.activeHomeUserUuid.trim()
                    if (entryUser.isNotEmpty()) {
                        if (!entryUser.equals(activeUser, ignoreCase = true)) return@filter false
                    } else if (entryServer.isNotEmpty() && activeUser.isNotEmpty()) {
                        return@filter false
                    }
                }
                "jellyfin" in kindLower || item.sourceId == "jellyfin" -> {
                    if (state.modulesConfigured && !state.enabledModules.jellyfin) return@filter false
                    if (entryServer.isNotEmpty()) {
                        if (!state.jellyfin.isConfigured) return@filter false
                        val activeServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(state.jellyfin.serverUrl)
                        if (OfflineDownloadMetadataCodec.canonicalizeServerUrl(entryServer) != activeServer) return@filter false
                    }
                    val activeUser = state.jellyfin.userId.trim()
                    if (entryUser.isNotEmpty() && !entryUser.equals(activeUser, ignoreCase = true)) return@filter false
                }
                else -> {
                    if (state.modulesConfigured && !state.enabledModules.iptvVod) return@filter false
                }
            }
            true
        }
    }

    private fun filterContinueWatchingForParent(
        items: List<PlaybackProgressEntity>,
        parent: ParentRules,
        recordings: List<Recording>,
        allEnabledChannels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByIdOverride: Map<String, ChannelEntity>? = rawEnabledChannelsById.takeIf { it.isNotEmpty() }
            ?: enabledChannelsById.takeIf { it.isNotEmpty() },
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = rawChannelsByFeedKey.takeIf { it.isNotEmpty() },
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = rawChannelsByNormTitle.takeIf { it.isNotEmpty() },
        activeProfile: UserProfileEntity = _uiState.value.activeProfile,
        vodDownloads: List<VodDownloadEntity> = rawVodDownloads.ifEmpty { _uiState.value.vodDownloads },
        stateForOfflineCheck: MainUiState = _uiState.value.copy(parent = parent, activeProfile = activeProfile),
    ): List<PlaybackProgressEntity> {
        val effRules = ParentalGate.effectiveRules(parent, activeProfile)
        val parentFiltered = ParentalGate.filterContinueWatching(
            items = items,
            rules = effRules,
            recordings = recordings,
            allEnabledChannels = allEnabledChannels,
            channelPrefs = channelPrefs,
            channelsByIdOverride = channelsByIdOverride,
            channelsByFeedKey = channelsByFeedKey,
            channelsByNormTitle = channelsByNormTitle,
        )
        val hasProfileGroupFilter = !activeProfile.allowedGroupsJson.isNullOrBlank()
        val hasProfileCountryFilter = ProfileController.parseCountryFilter(activeProfile.countryFilterJson)?.isActive == true
        val downloadsById = if (vodDownloads.isNotEmpty()) vodDownloads.associateBy { it.downloadId } else emptyMap()
        val chById = channelsByIdOverride ?: allEnabledChannels.associateBy { it.channelId }
        return parentFiltered.filter { item ->
            if (item.profileId != activeProfile.id) return@filter false
            val typeLower = item.itemType.lowercase()
            when {
                typeLower == "offline_vod" -> {
                    val dl = downloadsById[item.itemId]
                    dl != null && canAccessOfflineDownload(dl, stateForOfflineCheck)
                }
                typeLower == "iptv_vod" -> {
                    if (effRules.hasRatingCeiling) {
                        val vodMatch = findResidentIptvVodMatch(stateForOfflineCheck, item.itemId) ?: return@filter false
                        if (!ParentalGate.allowsRating(iptvVodParentalRating(vodMatch.first, stateForOfflineCheck), effRules)) {
                            return@filter false
                        }
                    }
                    val cat = item.channelId?.trim().orEmpty()
                    !hasProfileGroupFilter || ProfileController.allowsVodCategory(cat, activeProfile)
                }
                item.channelId != null -> {
                    if (!hasProfileGroupFilter && !hasProfileCountryFilter) return@filter true
                    val ch = chById[item.channelId] ?: return@filter false
                    ProfileController.allowsChannel(ch, activeProfile, channelPrefs[ch.channelId]?.customGroup, stateForOfflineCheck.sources.firstOrNull { it.id == ch.sourceId }?.sourceType)
                }
                else -> !hasProfileGroupFilter
            }
        }
    }

    private fun scheduleTvHomeChannelSync() {
        if (!tvHomeHook.isSupported || !_uiState.value.enabledModules.iptvLive) return
        // AND-4: the locked placeholder's empty favorites must not wipe the launcher row; re-synced after the switch.
        if (_uiState.value.isProfileSelectionRequired) return
        val snap = _uiState.value
        val rawChannels = latestRawEnabledChannels.get().ifEmpty { snap.allEnabledChannels }
        if (!snap.hasLoadedCatalog || (rawChannels.isEmpty() && snap.sources.any { it.enabled })) return
        tvHomeChannelSyncJob?.cancel()
        tvHomeChannelSyncJob = parentScope.launch(ioDispatcher) {
            delay(500L)
            val st = _uiState.value
            if (st.isProfileSelectionRequired) return@launch
            val latestRaw = latestRawEnabledChannels.get().ifEmpty { st.allEnabledChannels }
            if (!st.hasLoadedCatalog || (latestRaw.isEmpty() && st.sources.any { it.enabled })) return@launch
            val byId = st.visibleChannels.associateBy { it.channelId }
            val orderedFavs = st.favoriteOrderIds.mapNotNull { byId[it] }
            val favSeen = orderedFavs.map { it.channelId }.toSet()
            val extraFavs = st.visibleChannels.filter { it.channelId in st.favoriteChannelIds && it.channelId !in favSeen }
            val favChannels = orderedFavs + extraFavs
            if (st.favoriteChannelIds.isNotEmpty() && favChannels.isEmpty() && st.visibleChannels.isEmpty()) return@launch
            val liveGames = (st.games + st.providerEvents).filter { it.isLive }
            tvHomeHook.syncHomeChannel(
                favoriteChannels = favChannels,
                liveGames = liveGames,
                allEnabledChannels = latestRaw,
                channelPrefs = st.channelPrefs,
            )
        }
    }

    private fun scheduleTvHomeWatchNextSync(progressItems: List<PlaybackProgressEntity>) {
        if (!tvHomeHook.isSupported || !_uiState.value.enabledModules.iptvLive) return
        // AND-4: never delete the Watch Next rows for the locked placeholder's empty progress list.
        if (_uiState.value.isProfileSelectionRequired) return
        val snap = _uiState.value
        if (!snap.hasLoadedCatalog || !hasLoadedRecordings || !hasLoadedReplays) return
        tvHomeWatchNextJob?.cancel()
        tvHomeWatchNextJob = parentScope.launch(ioDispatcher) {
            delay(400L)
            val st = _uiState.value
            if (st.isProfileSelectionRequired) return@launch
            val rawChannels = latestRawEnabledChannels.get().ifEmpty { st.allEnabledChannels }
            if (!st.hasLoadedCatalog || !hasLoadedRecordings || !hasLoadedReplays) return@launch
            val useRawIndexes = latestRawEnabledChannels.get().isNotEmpty() && rawEnabledChannelsById.isNotEmpty()
            tvHomeHook.publishWatchNext(
                progressItems = progressItems,
                recordings = st.recordings,
                allEnabledChannels = rawChannels,
                liveReplayIds = st.sportsReplays.map { it.replayId }.toSet(),
                channelPrefs = st.channelPrefs,
                channelsByIdOverride = if (useRawIndexes) rawEnabledChannelsById else null,
                channelsByFeedKey = if (useRawIndexes) rawChannelsByFeedKey else null,
                channelsByNormTitle = if (useRawIndexes) rawChannelsByNormTitle else null,
            )
        }
    }

    private fun computeIdleSyncStatusText(sources: List<PlaylistSourceEntity>, visibleCount: Int): String =
        sync.computeIdleSyncStatusText(sources, visibleCount)

    private fun refreshActiveConfiguredSecrets() {
        dvr.invalidateDispatcharrCredentialCache()
        sync.refreshActiveConfiguredSecrets()
    }
    private fun extractDisplayOrigin(rawUrl: String): String = sync.extractDisplayOrigin(rawUrl)
    private fun buildExtraEpgDisplayHosts(): Map<String, String> = sync.buildExtraEpgDisplayHosts()
    private suspend fun migrateLegacyExtraEpgUrlsLocked() = sync.migrateLegacyExtraEpgUrlsLocked()
    private fun refreshProfileBudget() = multiView.refreshProfileBudget()
    private fun enforceMultiViewBudgetOnActiveSlots(budget: MultiViewBudget) =
        multiView.enforceMultiViewBudgetOnActiveSlots(budget)

    private suspend fun reloadCatalogFromDb() {
        val (sources, rawAllEnabled) = withContext(ioDispatcher) {
            val srcs = db.playlistSourceDao().getAll()
            val raw = db.channelDao().getAllEnabledChannels()
            latestRawEnabledChannels.set(raw)
            updateRawEnabledIndexes(raw)
            srcs to raw
        }
        projectCatalogOffMain(
            sources = sources,
            rawAllEnabled = rawAllEnabled,
            recomputeConnectionBudget = true,
            rebuildEpgAndSports = true,
            triggerPostLoadActions = false,
        )
    }

    private suspend fun projectCatalogOffMain(
        sources: List<PlaylistSourceEntity>,
        rawAllEnabled: List<ChannelEntity>,
        groupPrefsOverride: Map<String, GroupPrefEntity>? = null,
        hiddenGroupsOverride: Set<String>? = null,
        channelPrefsOverride: Map<String, ChannelPrefEntity>? = null,
        recomputeConnectionBudget: Boolean = false,
        rebuildEpgAndSports: Boolean = false,
        triggerPostLoadActions: Boolean = false,
    ) {
        val gen = catalogProjectionGen.incrementAndGet()
        val snap = _uiState.value
        val effGroupPrefs = groupPrefsOverride ?: snap.groupPrefs
        val effHiddenGroups = hiddenGroupsOverride ?: snap.hiddenGroups
        val effChannelPrefs = channelPrefsOverride ?: snap.channelPrefs
        val effParent = ParentalGate.effectiveRules(snap.parent, snap.activeProfile)
        val effProfile = snap.activeProfile
        val hasProfileGroupFilter = !effProfile.allowedGroupsJson.isNullOrBlank()
        val hasProfileCountryFilter = ProfileController.parseCountryFilter(effProfile.countryFilterJson)?.isActive == true
        val hasProfileFilter = hasProfileGroupFilter || hasProfileCountryFilter
        val effRecordings = snap.recordings
        val effContinueWatching = rawContinueWatching
        val effVodDownloads = rawVodDownloads.ifEmpty { snap.vodDownloads }
        val enabled = sources.filter { it.enabled }

        val computed = withContext(defaultDispatcher) {
            val sourceTypesById = if (hasProfileCountryFilter) {
                sources.associate { it.id to it.sourceType }
            } else {
                emptyMap()
            }
            val permitted = if (!effParent.restricted && !hasProfileFilter) {
                rawAllEnabled
            } else {
                rawAllEnabled.filter { ch ->
                    val customGroup = effChannelPrefs[ch.channelId]?.customGroup
                    (!effParent.restricted || ParentalGate.allowsChannel(
                        channel = ch,
                        rules = effParent,
                        customGroup = customGroup,
                    )) && (!hasProfileFilter || ProfileController.allowsChannel(
                        channel = ch,
                        profile = effProfile,
                        customGroup = customGroup,
                        sourceType = sourceTypesById[ch.sourceId],
                    ))
                }
            }
            val grouping = ChannelGrouping.read(prefs, effProfile.id)
            val allowed = grouping.project(permitted, enabled)
            val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                allEnabled = allowed,
                hiddenGroups = effHiddenGroups,
                groupPrefs = effGroupPrefs,
                channelPrefs = effChannelPrefs,
                parent = effParent,
                sources = sources,
                activeProfile = effProfile,
            )
            val useRawIndexes = rawAllEnabled === latestRawEnabledChannels.get() &&
                rawEnabledChannelsById.size == rawAllEnabled.size &&
                rawEnabledChannelsById.isNotEmpty()
            val allowedById = if (allowed === rawAllEnabled && useRawIndexes) {
                rawEnabledChannelsById
            } else {
                allowed.associateBy { it.channelId }
            }
            val filteredCw = filterContinueWatchingForParent(
                items = effContinueWatching,
                parent = snap.parent,
                recordings = effRecordings,
                allEnabledChannels = rawAllEnabled,
                channelPrefs = effChannelPrefs,
                channelsByIdOverride = if (useRawIndexes) rawEnabledChannelsById else null,
                channelsByFeedKey = if (useRawIndexes) rawChannelsByFeedKey else null,
                channelsByNormTitle = if (useRawIndexes) rawChannelsByNormTitle else null,
                activeProfile = effProfile,
                vodDownloads = effVodDownloads,
                stateForOfflineCheck = snap,
            )
            val progressMap = filteredCw.associateBy { it.itemKey }
            val customGroups = extractAvailableCustomGroups(effChannelPrefs, effParent)
            if (recomputeConnectionBudget) {
                feedHealthStore.reconcileCatalogTitles(allowedById)
            }
            val fastBudget = MultiViewBudgetPolicy.computeBudget(
                enabledSources = enabled,
                deviceDecoderCap = snap.multiViewDecoderCap,
                accountBySource = snap.multiViewBudget.accountBySource,
                eligibleChannels = allowed,
                maxDistinctVisibleChannels = visibleFiltered.size,
            )
            val previewState = snap.copy(
                hasLoadedCatalog = true,
                sources = sources,
                groupPrefs = effGroupPrefs,
                hiddenGroups = effHiddenGroups,
                channelPrefs = effChannelPrefs,
                allEnabledChannels = allowed,
                visibleChannels = visibleFiltered,
                buckets = orderedBuckets,
                selectedBucket = snap.selectedBucket?.takeIf { it in orderedBuckets },
                availableCustomGroups = customGroups,
                continueWatching = filteredCw,
                progressByKey = progressMap,
            )
            val unifiedCw = computeUnifiedContinueWatching(previewState)
            CatalogProjectionResult(
                grouping = grouping,
                manualGroups = if (allowed === permitted) emptyMap() else allowed.asSequence()
                    .filter { ChannelGrouping.isManualKey(it.canonicalKey) }.groupBy { it.canonicalKey },
                allowed = allowed,
                allowedById = allowedById,
                visible = visibleFiltered,
                buckets = orderedBuckets,
                continueWatching = filteredCw,
                progressByKey = progressMap,
                unifiedContinueWatching = unifiedCw,
                customGroups = customGroups,
                unhealthyIds = feedHealthStore.unhealthyChannelIds(),
                budget = fastBudget,
            )
        }

        if (catalogProjectionGen.get() != gen || _uiState.value.parent != snap.parent || _uiState.value.activeProfile != effProfile) return
        diagnostics.retainSources(enabled.mapTo(mutableSetOf()) { it.id })
        enabledChannelsById = computed.allowedById
        manualFeedGroups = computed.manualGroups
        sports.invalidateMatchCache()
        _uiState.update { cur ->
            cur.copy(
                hasLoadedCatalog = true,
                sources = sources,
                groupPrefs = effGroupPrefs,
                hiddenGroups = effHiddenGroups,
                channelPrefs = effChannelPrefs,
                channelGrouping = computed.grouping,
                channelGroupingProfileId = effProfile.id,
                allEnabledChannels = computed.allowed,
                visibleChannels = computed.visible,
                buckets = computed.buckets,
                selectedBucket = cur.selectedBucket?.takeIf { it in computed.buckets },
                availableCustomGroups = computed.customGroups,
                continueWatching = computed.continueWatching,
                progressByKey = computed.progressByKey,
                unifiedContinueWatching = computed.unifiedContinueWatching,
                unhealthyChannelIds = computed.unhealthyIds,
            )
        }
        if (!_uiState.value.isSyncing) {
            sync.publishSyncStatusText(computeIdleSyncStatusText(sources, computed.visible.size))
        }
        enforceMultiViewBudgetOnActiveSlots(computed.budget)
        rehydratePendingCastTargetIfNeeded()
        if (recomputeConnectionBudget) {
            multiView.refreshConnectionBudgetAsync(enabled)
        }
        scheduleStartupCatalogCacheSave()
        refreshGuideHealth()
        if (rebuildEpgAndSports) {
            rebuildEpgAndSportsIndex()
            scheduleTvHomeChannelSync()
            scheduleTvHomeWatchNextSync(rawContinueWatching)
        }
        if (triggerPostLoadActions) {
            maybeRestoreProcessDeathState(computed.allowed)
            val deepLinkConsumed = maybeExecutePendingDeepLink()
            if (!deepLinkConsumed && pendingDeepLink == null) {
                maybeAutoResumeLastChannel(computed.visible)
            }
        }
    }

    private data class CatalogProjectionResult(
        val grouping: ChannelGrouping,
        val manualGroups: Map<String, List<ChannelEntity>>,
        val allowed: List<ChannelEntity>,
        val allowedById: Map<String, ChannelEntity>,
        val visible: List<ChannelEntity>,
        val buckets: List<String>,
        val continueWatching: List<PlaybackProgressEntity>,
        val progressByKey: Map<String, PlaybackProgressEntity>,
        val unifiedContinueWatching: List<UnifiedContinueWatchingItem>,
        val customGroups: List<String>,
        val unhealthyIds: Set<String>,
        val budget: MultiViewBudget,
    )

    private fun maybeRestoreProcessDeathState(allowedChannels: List<ChannelEntity>) {
        if (allowedChannels.isEmpty()) return
        val restoredSearch = _uiState.value.directorySearchQuery
        if (restoredSearch.isNotBlank() && _uiState.value.ftsSearchChannelIds == null && searchJob == null) {
            setDirectorySearchQuery(restoredSearch)
        }
        // D-17: keep restored Multi-View tiles pending until a PIN-verified profile replaces the locked placeholder.
        if (_uiState.value.isProfileSelectionRequired) {
            multiViewRestoreDeferredByProfilePicker = true
            return
        }
        multiView.maybeRestorePendingTiles(allowedChannels)
    }

    private fun sameDownloadAccess(a: List<VodDownloadEntity>, b: List<VodDownloadEntity>): Boolean =
        a === b || (a.size == b.size && a.indices.all { i ->
            val left = a[i]
            val right = b[i]
            left.downloadId == right.downloadId && left.profileId == right.profileId &&
                left.sourceId == right.sourceId && left.itemId == right.itemId && left.status == right.status &&
                left.subtitle == right.subtitle && left.markersJson == right.markersJson &&
                left.plexUserUuid == right.plexUserUuid && left.plexServerMachineId == right.plexServerMachineId
        })

    private fun projectWatchProgress(state: MainUiState, items: List<PlaybackProgressEntity>): MainUiState {
        val progress = filterContinueWatchingForParent(
            items = items.filter { it.profileId == state.activeProfile.id },
            parent = state.parent, recordings = state.recordings,
            allEnabledChannels = latestRawEnabledChannels.get().ifEmpty { state.allEnabledChannels },
            channelPrefs = state.channelPrefs, activeProfile = state.activeProfile,
            vodDownloads = state.vodDownloads, stateForOfflineCheck = state,
        )
        val projected = state.copy(continueWatching = progress, progressByKey = progress.associateBy { it.itemKey })
        return projected.copy(unifiedContinueWatching = computeUnifiedContinueWatching(projected))
    }

    private fun sameProjectionSessionGuard(cur: MainUiState, snap: MainUiState): Boolean =
        cur.parent == snap.parent &&
            cur.activeProfile == snap.activeProfile &&
            cur.plex.homeSessionLocked == snap.plex.homeSessionLocked &&
            cur.plex.activeHomeUserUuid == snap.plex.activeHomeUserUuid &&
            cur.plex.serverMachineId == snap.plex.serverMachineId &&
            cur.jellyfin.isConfigured == snap.jellyfin.isConfigured &&
            cur.jellyfin.serverUrl == snap.jellyfin.serverUrl &&
            cur.jellyfin.userId == snap.jellyfin.userId

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeDatabase() {
        dbObserverJobs.forEach { it.cancel() }
        dbObserverJobs = emptyList()
        data class RecordingProjection(
            val recs: List<Recording>,
            val cw: List<PlaybackProgressEntity>,
            val progressMap: Map<String, PlaybackProgressEntity>,
            val unifiedCw: List<UnifiedContinueWatchingItem>,
        )
        data class DownloadProjection(
            val downloads: List<VodDownloadEntity>,
            val cw: List<PlaybackProgressEntity>,
            val progressMap: Map<String, PlaybackProgressEntity>,
            val unifiedCw: List<UnifiedContinueWatchingItem>,
        )
        data class PlexSessionProjection(
            val downloads: List<VodDownloadEntity>,
            val watchlist: List<VodWatchlistItem>,
            val cw: List<PlaybackProgressEntity>,
            val progressMap: Map<String, PlaybackProgressEntity>,
            val unifiedCw: List<UnifiedContinueWatchingItem>,
        )
        val jobs = mutableListOf<Job>()
        val activeProfileIds = _uiState.map { it.activeProfile.id }.distinctUntilChanged()
        val iptvLiveEnabled = _uiState.map { it.enabledModules.iptvLive }.distinctUntilChanged()
        jobs += parentScope.launch {
            db.recordingDao().observe().collectLatest { all ->
                rawRecordings = all
                hasLoadedRecordings = true
                val snap = _uiState.value
                val projection = withContext(defaultDispatcher) {
                    val rawChannels = latestRawEnabledChannels.get().ifEmpty { snap.allEnabledChannels }
                    val recs = filterRecordingsForState(all, snap)
                    val cw = filterContinueWatchingForParent(
                        items = rawContinueWatching,
                        parent = snap.parent,
                        recordings = recs,
                        allEnabledChannels = rawChannels,
                        channelPrefs = snap.channelPrefs,
                        activeProfile = snap.activeProfile,
                        vodDownloads = rawVodDownloads.ifEmpty { snap.vodDownloads },
                        stateForOfflineCheck = snap,
                    )
                    val map = cw.associateBy { it.itemKey }
                    val ucw = computeUnifiedContinueWatching(
                        snap.copy(recordings = recs, continueWatching = cw, progressByKey = map),
                    )
                    RecordingProjection(recs, cw, map, ucw)
                }
                _uiState.update { cur ->
                    val usePrecomputed = sameProjectionSessionGuard(cur, snap)
                    if (!usePrecomputed) return@update projectWatchProgress(
                        cur.copy(recordings = filterRecordingsForState(all, cur)), rawContinueWatching,
                    )
                    cur.copy(
                        recordings = projection.recs,
                        continueWatching = projection.cw,
                        progressByKey = projection.progressMap,
                        unifiedContinueWatching = projection.unifiedCw,
                    )
                }
                scheduleTvHomeWatchNextSync(rawContinueWatching)
                maybeExecutePendingDeepLink()
            }
        }
        jobs += parentScope.launch {
            activeProfileIds.flatMapLatest { pid ->
                db.playbackProgressDao().observeRecent(30, pid)
            }.collectLatest { items ->
                rawContinueWatching = items
                val snap = _uiState.value
                val (filteredCw, progressMap, unifiedCw) = withContext(defaultDispatcher) {
                    val rawChannels = latestRawEnabledChannels.get().ifEmpty { snap.allEnabledChannels }
                    val cw = filterContinueWatchingForParent(
                        items = items,
                        parent = snap.parent,
                        recordings = snap.recordings,
                        allEnabledChannels = rawChannels,
                        channelPrefs = snap.channelPrefs,
                        activeProfile = snap.activeProfile,
                        vodDownloads = rawVodDownloads.ifEmpty { snap.vodDownloads },
                        stateForOfflineCheck = snap,
                    )
                    val map = cw.associateBy { it.itemKey }
                    val ucw = computeUnifiedContinueWatching(
                        snap.copy(continueWatching = cw, progressByKey = map),
                    )
                    Triple(cw, map, ucw)
                }
                _uiState.update { cur ->
                    if (!sameProjectionSessionGuard(cur, snap) || !sameDownloadAccess(cur.vodDownloads, snap.vodDownloads)) {
                        projectWatchProgress(cur, items)
                    } else {
                        cur.copy(
                            continueWatching = filteredCw,
                            progressByKey = progressMap,
                            unifiedContinueWatching = unifiedCw,
                        )
                    }
                }
                scheduleTvHomeWatchNextSync(items)
            }
        }
        jobs += parentScope.launch {
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else db.multiViewPresetDao().observeAll()
            }.collectLatest { presets ->
                _uiState.update { it.copy(multiViewPresets = presets) }
            }
        }
        jobs += parentScope.launch {
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else db.extraEpgSourceDao().observeAll()
            }.collectLatest { extraSources ->
                val hosts = withContext(ioDispatcher) {
                    val encHosts = buildExtraEpgDisplayHosts()
                    val merged = HashMap<String, String>(extraSources.size)
                    for (src in extraSources) {
                        val origin = encHosts[src.id]?.takeIf { it.isNotBlank() }
                            ?: extractDisplayOrigin(src.epgUrl)
                        if (origin.isNotEmpty()) merged[src.id] = origin
                    }
                    merged
                }
                _uiState.update { it.copy(extraEpgSources = extraSources, extraEpgDisplayHosts = hosts) }
            }
        }
        jobs += parentScope.launch {
            db.autoDvrRuleDao().observeAll().collectLatest { rules ->
                _uiState.update { it.copy(autoDvrRules = rules) }
            }
        }
        jobs += parentScope.launch {
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else SyncRepository.epgRevision
            }.collectLatest { revision ->
                _uiState.update { it.copy(epgRevision = revision) }
            }
        }
        jobs += parentScope.launch {
            data class CatalogSourceKey(
                val id: String,
                val enabled: Boolean,
                val priority: Int,
                val name: String,
                val sourceType: String,
                val classificationMode: String,
                val maxConnections: Int,
                val providerConnectionLimit: Int?,
                val includeUnmatchedGroups: Boolean,
                val includeSportsReplayVod: Boolean,
                val includedGroupsJson: String,
                val epgOffsetMinutes: Int,
                val userAgent: String,
                val serverTimezone: String,
            )
            data class CombineTuple(
                val sources: List<PlaylistSourceEntity>,
                val groupPrefs: List<GroupPrefEntity>,
                val channelPrefs: List<ChannelPrefEntity>,
                val catalogRev: Long,
            )
            var lastSourceKeys: List<CatalogSourceKey>? = null
            var lastChannelPrefsById: Map<String, ChannelPrefEntity>? = null
            var lastGroupPrefs: List<GroupPrefEntity>? = null
            var lastCatalogRev: Long = -1L
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) {
                    lastSourceKeys = null
                    lastChannelPrefsById = null
                    lastGroupPrefs = null
                    lastCatalogRev = -1L
                    emptyFlow()
                } else {
                    combine(
                        db.playlistSourceDao().observeAll(),
                        db.groupPrefDao().observeAll(),
                        db.channelPrefDao().observeAll(),
                        SyncRepository.catalogRevision,
                    ) { sources, groupPrefsList, channelPrefsList, catalogRev ->
                        CombineTuple(sources, groupPrefsList, channelPrefsList, catalogRev)
                    }
                }
            }.collectLatest { (sources, groupPrefsList, channelPrefsList, catalogRev) ->
                val curSourceKeys = sources.map {
                    CatalogSourceKey(
                        id = it.id,
                        enabled = it.enabled,
                        priority = it.priority,
                        name = it.name,
                        sourceType = it.sourceType,
                        classificationMode = it.classificationMode,
                        maxConnections = it.maxConnections,
                        providerConnectionLimit = it.providerConnectionLimit,
                        includeUnmatchedGroups = it.includeUnmatchedGroups,
                        includeSportsReplayVod = it.includeSportsReplayVod,
                        includedGroupsJson = it.includedGroupsJson.orEmpty(),
                        epgOffsetMinutes = it.epgOffsetMinutes,
                        userAgent = it.userAgent.orEmpty(),
                        serverTimezone = it.serverTimezone,
                    )
                }
                val sourcesCatalogChanged = lastSourceKeys != curSourceKeys || lastCatalogRev != catalogRev
                val groupPrefsChanged = lastGroupPrefs != groupPrefsList
                val channelMap = channelPrefsList.associateBy { it.channelId }
                val prevChMap = lastChannelPrefsById
                var visibilityPrefsChanged = prevChMap == null
                var epgPrefsChanged = prevChMap == null
                if (prevChMap != null) {
                    if (prevChMap.size != channelMap.size) {
                        for (k in prevChMap.keys) {
                            if (k !in channelMap) {
                                val old = prevChMap.getValue(k)
                                if (old.hidden || old.customTitle != null || old.customGroup != null || old.customSortOrder != 0) visibilityPrefsChanged = true
                                if (old.customEpgTvgId.isNotEmpty() || old.epgOffsetMinutes != 0) epgPrefsChanged = true
                            }
                        }
                    }
                    for ((k, nextP) in channelMap) {
                        val prevP = prevChMap[k]
                        if (prevP == null) {
                            if (nextP.hidden || nextP.customTitle != null || nextP.customGroup != null || nextP.customSortOrder != 0) visibilityPrefsChanged = true
                            if (nextP.customEpgTvgId.isNotEmpty() || nextP.epgOffsetMinutes != 0) epgPrefsChanged = true
                        } else if (prevP != nextP) {
                            if (prevP.hidden != nextP.hidden ||
                                prevP.customTitle != nextP.customTitle ||
                                prevP.customGroup != nextP.customGroup ||
                                prevP.customSortOrder != nextP.customSortOrder
                            ) visibilityPrefsChanged = true
                            if (prevP.customEpgTvgId != nextP.customEpgTvgId ||
                                prevP.epgOffsetMinutes != nextP.epgOffsetMinutes
                            ) epgPrefsChanged = true
                        }
                    }
                }
                val rawAllEnabled = if (sourcesCatalogChanged) {
                    withContext(ioDispatcher) {
                        db.channelDao().getAllEnabledChannels().also {
                            latestRawEnabledChannels.set(it)
                            updateRawEnabledIndexes(it)
                        }
                    }
                } else {
                    latestRawEnabledChannels.get()
                }
                val groupMap = groupPrefsList.associateBy { it.groupKey }
                val hiddenSet = groupPrefsList.filter { it.hidden }.map { it.groupKey }.toSet()
                val needsProjection = sourcesCatalogChanged || groupPrefsChanged || visibilityPrefsChanged || lastSourceKeys == null
                if (!needsProjection || !_uiState.value.enabledModules.iptvLive) {
                    _uiState.update { it.copy(sources = sources, channelPrefs = channelMap) }
                    if (epgPrefsChanged && _uiState.value.enabledModules.iptvLive) rebuildEpgAndSportsIndex()
                    if (_uiState.value.enabledModules.iptvLive) {
                        lastSourceKeys = curSourceKeys
                        lastGroupPrefs = groupPrefsList
                        lastChannelPrefsById = channelMap
                        lastCatalogRev = catalogRev
                    }
                    return@collectLatest
                }
                projectCatalogOffMain(
                    sources = sources,
                    rawAllEnabled = rawAllEnabled,
                    groupPrefsOverride = groupMap,
                    hiddenGroupsOverride = hiddenSet,
                    channelPrefsOverride = channelMap,
                    recomputeConnectionBudget = sourcesCatalogChanged,
                    rebuildEpgAndSports = sourcesCatalogChanged || groupPrefsChanged || epgPrefsChanged || visibilityPrefsChanged,
                    triggerPostLoadActions = sourcesCatalogChanged,
                )
                lastSourceKeys = curSourceKeys
                lastGroupPrefs = groupPrefsList
                lastChannelPrefsById = channelMap
                lastCatalogRev = catalogRev
            }
        }
        jobs += parentScope.launch {
            combine(iptvLiveEnabled, activeProfileIds) { enabled, pid -> enabled to pid }
                .distinctUntilChanged()
                .flatMapLatest { (enabled, pid) ->
                    if (!enabled) emptyFlow() else db.favoriteDao().observeAll(pid)
                }.collectLatest { favs ->
                    hasLoadedFavoritesFromRoom = true
                    _uiState.update {
                        it.copy(
                            favoriteChannelIds = favs.map { f -> f.channelId }.toSet(),
                            favoriteOrderIds = favs.map { f -> f.channelId },
                        )
                    }
                    scheduleTvHomeChannelSync()
                    if (catalogProjectionGen.get() > 0L) scheduleStartupCatalogCacheSave()
                }
        }
        jobs += parentScope.launch {
            combine(iptvLiveEnabled, activeProfileIds) { enabled, pid -> enabled to pid }
                .distinctUntilChanged()
                .flatMapLatest { (enabled, pid) ->
                    if (!enabled) emptyFlow() else db.recentChannelDao().observeRecents(40, pid)
                }.collectLatest { recents ->
                    hasLoadedRecentsFromRoom = true
                    _uiState.update { it.copy(recentChannelIds = recents.map { r -> r.channelId }) }
                    if (catalogProjectionGen.get() > 0L) scheduleStartupCatalogCacheSave()
                }
        }
        jobs += parentScope.launch {
            activeProfileIds.flatMapLatest { pid ->
                db.vodDownloadDao().observeForProfile(pid)
            }.collectLatest { downloads ->
                hasLoadedVodDownloads = true
                rawVodDownloads = downloads
                val snap = _uiState.value
                val projection = withContext(defaultDispatcher) {
                    val dls = downloads.filter { canAccessOfflineDownload(it, snap) }
                    val rawChannels = latestRawEnabledChannels.get().ifEmpty { snap.allEnabledChannels }
                    val cw = filterContinueWatchingForParent(
                        items = rawContinueWatching,
                        parent = snap.parent,
                        recordings = snap.recordings,
                        allEnabledChannels = rawChannels,
                        channelPrefs = snap.channelPrefs,
                        activeProfile = snap.activeProfile,
                        vodDownloads = downloads,
                        stateForOfflineCheck = snap,
                    )
                    val map = cw.associateBy { it.itemKey }
                    val ucw = computeUnifiedContinueWatching(
                        snap.copy(vodDownloads = dls, continueWatching = cw, progressByKey = map),
                    )
                    DownloadProjection(dls, cw, map, ucw)
                }
                _uiState.update { cur ->
                    val sameGuard = sameProjectionSessionGuard(cur, snap)
                    if (!sameGuard) return@update projectWatchProgress(
                        cur.copy(vodDownloads = downloads.filter { canAccessOfflineDownload(it, cur) }), rawContinueWatching,
                    )
                    cur.copy(
                        vodDownloads = projection.downloads,
                        continueWatching = projection.cw,
                        progressByKey = projection.progressMap,
                        unifiedContinueWatching = projection.unifiedCw,
                    )
                }
            }
        }
        jobs += parentScope.launch {
            iptvLiveEnabled.flatMapLatest { enabled ->
                if (!enabled) emptyFlow() else db.reminderDao().observePending()
            }.collectLatest { pendingReminders ->
                _uiState.update { it.copy(reminders = pendingReminders) }
                val activeId = _uiState.value.activeReminderBanner?.reminder?.reminderId
                if (activeId != null && pendingReminders.none { it.reminderId == activeId }) {
                    val stillExists = withContext(ioDispatcher) {
                        db.reminderDao().getById(activeId) != null
                    }
                    if (!stillExists) dismissReminderBanner(acknowledge = false)
                }
            }
        }
        jobs += parentScope.launch {
            combine(db.sportsReplayDao().observeAll(), db.playlistSourceDao().observeAll()) { reps, srcs ->
                reps to srcs
            }.collectLatest { (reps, srcs) ->
                val (deduped, countsBySource) = withContext(defaultDispatcher) {
                    val valid = reps.filter { SportsReplayFilter.isReplayItem(it.categoryName, it.title) }
                    val counts = valid.groupingBy { it.sourceId }.eachCount()
                    val priorities = srcs.associate { it.id to it.priority }
                    SportsReplayFilter.deduplicateReplays(valid, priorities) to counts
                }
                rawReplays = deduped
                hasLoadedReplays = true
                sports.bumpReplaysGen()
                _uiState.update { cur ->
                    val effRules = ParentalGate.effectiveRules(cur.parent, cur.activeProfile)
                    val visibleReplays = if (effRules.restricted && effRules.lockReplays) {
                        emptyList()
                    } else {
                        rawReplays.filter {
                            ParentalGate.allowsVodCategory(it.categoryName, effRules) &&
                                ProfileController.allowsVodCategory(it.categoryName, cur.activeProfile)
                        }
                    }
                    cur.copy(
                        sportsReplays = visibleReplays,
                        replayCountsBySource = countsBySource,
                    )
                }
                sports.catalogIndex?.replays = _uiState.value.sportsReplays
                recomputeMatchedSports()
                rehydratePendingCastTargetIfNeeded()
                maybeExecutePendingDeepLink()
            }
        }
        jobs += parentScope.launch {
            db.myTeamDao().observeAll().collectLatest { teams ->
                _uiState.update { it.copy(myTeamEntities = teams) }
                recomputeMatchedSports()
            }
        }
        jobs += parentScope.launch {
            _uiState
                .map { Triple(it.plex.hubs, it.jellyfin.resumeItems, it.enabledModules) }
                .distinctUntilChanged()
                .collectLatest {
                    withContext(defaultDispatcher) { refreshUnifiedContinueWatching() }
                }
        }
        jobs += parentScope.launch {
            _uiState.map { it.isParentPinVerified }.distinctUntilChanged().collect { verified ->
                if (!verified) plexController.onParentAccessRevoked()
            }
        }
        jobs += parentScope.launch {
            data class PlexSessionKey(
                val locked: Boolean,
                val homeUserUuid: String,
                val serverMachineId: String,
                val configured: Boolean,
                val jellyfinServer: String,
                val jellyfinUser: String,
                val jellyfinConfigured: Boolean,
                val profileId: String,
            )
            _uiState
                .map { PlexSessionKey(it.plex.homeSessionLocked, it.plex.activeHomeUserUuid, it.plex.serverMachineId, it.plex.isConfigured,
                    it.jellyfin.serverUrl, it.jellyfin.userId, it.jellyfin.isConfigured, it.activeProfile.id) }
                .distinctUntilChanged()
                .collectLatest { session ->
                    val curOffline = activeOfflineDownload
                    val curTarget = activeTarget
                    val snap = _uiState.value
                    if (curOffline != null && !canAccessOfflineDownload(curOffline, snap)) {
                        closeSinglePlayer()
                    } else if (curTarget is ActivePlaybackTarget.PlexItemTarget &&
                        (session.locked || !session.configured || !isTargetAllowedByRules(curTarget, snap.parent))
                    ) {
                        closeSinglePlayer()
                    } else if (curTarget is ActivePlaybackTarget.JellyfinItemTarget &&
                        (!session.jellyfinConfigured || !isTargetAllowedByRules(curTarget, snap.parent))
                    ) {
                        closeSinglePlayer()
                    }
                    castBridge.stopCastPlaybackIfMatches { castTarget ->
                        (castTarget is ActivePlaybackTarget.PlexItemTarget &&
                            (session.locked || !session.configured || !isTargetAllowedByRules(castTarget, snap.parent))) ||
                            (castTarget is ActivePlaybackTarget.JellyfinItemTarget &&
                                (!session.jellyfinConfigured || !isTargetAllowedByRules(castTarget, snap.parent)))
                    }
                    val rawDls = rawVodDownloads
                    val watchlistForProfile = withContext(ioDispatcher) {
                        UxPreferencesStore.readVodWatchlist(prefs, profileId = snap.activeProfile.id)
                    }
                    val projection = withContext(defaultDispatcher) {
                        val dls = rawDls.filter { canAccessOfflineDownload(it, snap) }
                        val wl = filterVodWatchlistForState(watchlistForProfile, snap)
                        val rawChannels = latestRawEnabledChannels.get().ifEmpty { snap.allEnabledChannels }
                        val cw = filterContinueWatchingForParent(
                            items = rawContinueWatching,
                            parent = snap.parent,
                            recordings = snap.recordings,
                            allEnabledChannels = rawChannels,
                            channelPrefs = snap.channelPrefs,
                            activeProfile = snap.activeProfile,
                            vodDownloads = rawDls,
                            stateForOfflineCheck = snap,
                        )
                        val map = cw.associateBy { it.itemKey }
                        val ucw = computeUnifiedContinueWatching(
                            snap.copy(vodDownloads = dls, vodWatchlist = wl, continueWatching = cw, progressByKey = map),
                        )
                        PlexSessionProjection(dls, wl, cw, map, ucw)
                    }
                    _uiState.update { cur ->
                        if (!sameProjectionSessionGuard(cur, snap)) {
                            projectWatchProgress(cur.copy(vodDownloads = rawDls.filter { canAccessOfflineDownload(it, cur) }), rawContinueWatching)
                        } else {
                            cur.copy(
                                vodDownloads = projection.downloads,
                                vodWatchlist = projection.watchlist,
                                continueWatching = projection.cw,
                                progressByKey = projection.progressMap,
                                unifiedContinueWatching = projection.unifiedCw,
                            )
                        }
                    }
                }
        }
        dbObserverJobs = jobs
    }

    private suspend fun reloadProfileScopedState(profileId: String) {
        val cleanPid = profileId.trim().ifEmpty { UserProfileEntity.DEFAULT_ID }
        val (favs, recents, progressItems, downloads) = withContext(ioDispatcher) {
            val f = db.favoriteDao().getAll(cleanPid)
            val r = db.recentChannelDao().getRecents(40, cleanPid)
            val p = db.playbackProgressDao().getAll(cleanPid).take(30)
            val d = db.vodDownloadDao().getForProfile(cleanPid)
            listOf(f, r, p, d)
        }
        @Suppress("UNCHECKED_CAST")
        val typedFavs = favs as List<FavoriteChannelEntity>
        @Suppress("UNCHECKED_CAST")
        val typedRecents = recents as List<RecentChannelEntity>
        @Suppress("UNCHECKED_CAST")
        val typedProgress = progressItems as List<PlaybackProgressEntity>
        @Suppress("UNCHECKED_CAST")
        val typedDownloads = downloads as List<VodDownloadEntity>

        val watchlistForProfile = withContext(ioDispatcher) {
            UxPreferencesStore.readVodWatchlist(prefs, profileId = cleanPid)
        }
        val followedForProfile = withContext(ioDispatcher) {
            UxPreferencesStore.readFollowedProgrammes(prefs, profileId = cleanPid)
        }
        val snap = _uiState.value
        if (snap.activeProfile.id != cleanPid) return
        val (filteredDls, filteredWl, filteredCw, progressMap, unifiedCw) = withContext(defaultDispatcher) {
            val rawChannels = latestRawEnabledChannels.get().ifEmpty { snap.allEnabledChannels }
            val dls = typedDownloads.filter { canAccessOfflineDownload(it, snap) }
            val wl = filterVodWatchlistForState(watchlistForProfile, snap)
            val cw = filterContinueWatchingForParent(
                items = typedProgress,
                parent = snap.parent,
                recordings = snap.recordings,
                allEnabledChannels = rawChannels,
                channelPrefs = snap.channelPrefs,
                activeProfile = snap.activeProfile,
                vodDownloads = typedDownloads,
                stateForOfflineCheck = snap,
            )
            val map = cw.associateBy { it.itemKey }
            val preview = snap.copy(
                favoriteChannelIds = typedFavs.map { it.channelId }.toSet(),
                favoriteOrderIds = typedFavs.map { it.channelId },
                recentChannelIds = typedRecents.map { it.channelId },
                continueWatching = cw,
                progressByKey = map,
                vodDownloads = dls,
                vodWatchlist = wl,
                followedProgrammes = followedForProfile,
            )
            val ucw = computeUnifiedContinueWatching(preview)
            listOf(dls, wl, cw, map, ucw)
        }
        @Suppress("UNCHECKED_CAST")
        val finalDls = filteredDls as List<VodDownloadEntity>
        @Suppress("UNCHECKED_CAST")
        val finalWl = filteredWl as List<VodWatchlistItem>
        @Suppress("UNCHECKED_CAST")
        val finalCw = filteredCw as List<PlaybackProgressEntity>
        @Suppress("UNCHECKED_CAST")
        val finalMap = progressMap as Map<String, PlaybackProgressEntity>
        @Suppress("UNCHECKED_CAST")
        val finalUcw = unifiedCw as List<UnifiedContinueWatchingItem>
        withContext(mainImmediate) {
            if (_uiState.value.activeProfile != snap.activeProfile) return@withContext
            rawContinueWatching = typedProgress
            rawVodDownloads = typedDownloads
            hasLoadedVodDownloads = true
            hasLoadedFavoritesFromRoom = true
            hasLoadedRecentsFromRoom = true
            _uiState.update { cur ->
                if (cur.activeProfile != snap.activeProfile) return@update cur
                if (!sameProjectionSessionGuard(cur, snap)) {
                    val latest = cur.copy(
                        favoriteChannelIds = typedFavs.map { it.channelId }.toSet(),
                        favoriteOrderIds = typedFavs.map { it.channelId },
                        recentChannelIds = typedRecents.map { it.channelId },
                        vodDownloads = typedDownloads.filter { canAccessOfflineDownload(it, cur) },
                        vodWatchlist = filterVodWatchlistForState(watchlistForProfile, cur),
                        followedProgrammes = followedForProfile,
                    )
                    return@update projectWatchProgress(latest, typedProgress)
                }
                cur.copy(
                    favoriteChannelIds = typedFavs.map { it.channelId }.toSet(),
                    favoriteOrderIds = typedFavs.map { it.channelId },
                    recentChannelIds = typedRecents.map { it.channelId },
                    continueWatching = finalCw,
                    progressByKey = finalMap,
                    vodDownloads = finalDls,
                    vodWatchlist = finalWl,
                    followedProgrammes = followedForProfile,
                    unifiedContinueWatching = finalUcw,
                )
            }
        }
    }

    fun dismissReminderBanner(acknowledge: Boolean = true) = reminders.dismissReminderBanner(acknowledge)

    fun setSavedRecordingOpen(open: Boolean) {
        savedRecordingOpen = open
        if (open) stopGuidePreview()
        syncLocalPlaybackActivityGate()
        reminders.syncForegroundReminderHandler()
        if (open && _uiState.value.activeReminderBanner != null) {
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

    fun handleReminderDeepLink(reminderId: String, channelId: String, gameId: String = "") {
        reminders.acknowledgeFromDeepLink(reminderId)
        if (channelId.isNotBlank()) {
            pendingDeepLink = PendingDeepLink.Channel(
                channelId = channelId,
                gameId = gameId.takeIf { it.isNotBlank() },
                reminderId = reminderId.takeIf { it.isNotBlank() },
                createdAtMs = storePlatform.elapsedRealtimeMs(),
            )
            maybeExecutePendingDeepLink()
        }
    }

    fun handleDeepLinkChannel(channelId: String) {
        if (channelId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Channel(
            channelId = channelId,
            createdAtMs = storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkReplay(replayId: String) {
        if (replayId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Replay(
            replayId = replayId,
            createdAtMs = storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkRecording(recordingId: String) {
        if (recordingId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Recording(
            recordingId = recordingId,
            createdAtMs = storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkCatchup(channelId: String, startEpochSec: Long) {
        if (channelId.isBlank() || startEpochSec <= 0L) return
        pendingDeepLink = PendingDeepLink.Catchup(
            channelId = channelId,
            startEpochSec = startEpochSec,
            createdAtMs = storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun openPlexDeepLink(serverMachineId: String, ratingKey: String) {
        if (ratingKey.isBlank()) return
        pendingDeepLink = PendingDeepLink.Plex(
            serverMachineId = serverMachineId.trim(),
            ratingKey = ratingKey.trim(),
            createdAtMs = storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun consumePendingOpenRecordingId() {
        if (_uiState.value.pendingOpenRecordingId != null) {
            _uiState.update { it.copy(pendingOpenRecordingId = null) }
        }
    }

    private fun maybeExecutePendingDeepLink(): Boolean {
        val queued = pendingDeepLink ?: return false
        if (!isHostForeground) return false
        val st = _uiState.value
        if (!st.onboardingCompleted || st.showOnboardingOverlay) return false
        // D-17: hold launches until a PIN-verified profile replaces the locked startup placeholder.
        if (st.isProfileSelectionRequired) {
            deepLinkHeldByProfilePicker = true
            return false
        }
        // AND-1: the 15 s freshness window must not count the time spent picking a profile and typing its PIN.
        val pending = if (deepLinkHeldByProfilePicker) {
            deepLinkHeldByProfilePicker = false
            queued.withCreatedAt(storePlatform.elapsedRealtimeMs()).also { pendingDeepLink = it }
        } else {
            queued
        }
        if (storePlatform.elapsedRealtimeMs() - pending.createdAtMs > 15_000L) {
            pendingDeepLink = null
            showToast(str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
            return false
        }
        val baseRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        val effectiveRules = if (pending.fromExternalLauncher) {
            ParentalGate.forExternalLauncher(baseRules)
        } else {
            baseRules
        }
        val catalogLoaded = st.sources.isNotEmpty() && !st.isSyncing
        when (pending) {
            is PendingDeepLink.Channel -> {
                val ch = enabledChannelsById[pending.channelId]
                if (ch == null) {
                    if (catalogLoaded && st.allEnabledChannels.isNotEmpty()) {
                        pendingDeepLink = null
                        showToast(str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    }
                    return false
                }
                pendingDeepLink = null
                if (!allowsChannelWithPrefs(ch, effectiveRules, st.channelPrefs)) {
                    selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                openChannelInSinglePlayer(ch, gameId = pending.gameId)
                return true
            }
            is PendingDeepLink.Replay -> {
                if (effectiveRules.restricted && effectiveRules.lockReplays) {
                    pendingDeepLink = null
                    selectSection(NavSection.SETTINGS)
                    return true
                }
                val replay = st.sportsReplays.firstOrNull { it.replayId == pending.replayId }
                    ?: return false
                pendingDeepLink = null
                if (!ParentalGate.allowsVodCategory(replay.categoryName, effectiveRules) ||
                    !ProfileController.allowsVodCategory(replay.categoryName, st.activeProfile)
                ) {
                    selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                openSportsReplay(replay)
                return true
            }
            is PendingDeepLink.Catchup -> {
                if (effectiveRules.restricted && effectiveRules.lockReplays) {
                    pendingDeepLink = null
                    selectSection(NavSection.SETTINGS)
                    return true
                }
                val ch = enabledChannelsById[pending.channelId]
                if (ch == null) {
                    if (catalogLoaded && st.allEnabledChannels.isNotEmpty()) {
                        pendingDeepLink = null
                        showToast(str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    }
                    return false
                }
                pendingDeepLink = null
                if (!allowsChannelWithPrefs(ch, effectiveRules, st.channelPrefs)) {
                    selectSection(NavSection.SETTINGS)
                    return true
                }
                // Catch-up always ends in playback (the programme, or the live channel as a fallback).
                dismissOptionalProfilePickerForLaunch()
                parentScope.launch {
                    val prog = withContext(ioDispatcher) {
                        val candidates = queryChannelPrograms(
                            channels = listOf(ch),
                            windowStartSec = pending.startEpochSec - 3600L,
                            windowEndSec = pending.startEpochSec + 3600L,
                        )[ch.channelId].orEmpty()
                        candidates.minByOrNull {
                            minOf(
                                abs(it.providerStartEpochSec() - pending.startEpochSec),
                                abs(it.startEpochSec - pending.startEpochSec),
                            )
                        }?.takeIf {
                            abs(it.providerStartEpochSec() - pending.startEpochSec) <= 600L ||
                                abs(it.startEpochSec - pending.startEpochSec) <= 600L
                        }
                    }
                    if (prog != null) {
                        openCatchupProgram(ch, prog)
                    } else {
                        openChannelInSinglePlayer(ch)
                    }
                }
                return true
            }
            is PendingDeepLink.Recording -> {
                val rec = st.recordings.firstOrNull { it.id == pending.recordingId }
                    ?: return false
                pendingDeepLink = null
                val byId = rawEnabledChannelsById.ifEmpty {
                    enabledChannelsById.ifEmpty { st.allEnabledChannels.associateBy { it.channelId } }
                }
                val useRawSecondary = rawEnabledChannelsById.isNotEmpty() && byId === rawEnabledChannelsById
                val allowed = ParentalGate.allowsRecording(
                    recording = rec,
                    channelsById = byId,
                    rules = effectiveRules,
                    channelPrefs = st.channelPrefs,
                    channelsByFeedKey = if (useRawSecondary) rawChannelsByFeedKey else null,
                    channelsByNormTitle = if (useRawSecondary) rawChannelsByNormTitle else null,
                )
                if (!allowed) {
                    selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                closeSinglePlayer()
                selectSection(NavSection.RECORDINGS)
                _uiState.update { it.copy(pendingOpenRecordingId = rec.id) }
                return true
            }
            is PendingDeepLink.Plex -> {
                if (!st.enabledModules.plex || st.plex.homeSessionLocked || (effectiveRules.restricted && effectiveRules.lockReplays)) {
                    pendingDeepLink = null
                    selectSection(NavSection.SETTINGS)
                    return true
                }
                pendingDeepLink = null
                parentScope.launch {
                    plexController.openDeepLinkItem(
                        serverMachineId = pending.serverMachineId,
                        ratingKey = pending.ratingKey,
                        parentalRules = effectiveRules,
                    ) { item ->
                        // Only once the item resolved: a missing item leaves the picker and its deferred resume alone.
                        dismissOptionalProfilePickerForLaunch()
                        openPlexPlayback(item)
                    }
                }
                return true
            }
        }
    }

    /**
     * AND-7: an explicit launch that is about to start playback confirms the restored profile, so the optional
     * startup picker closes instead of the player running behind it (the deferred startup auto-resume is
     * superseded by the launch). Called only from the branches that actually open something, so a deep link that
     * waits for the catalog, or is dropped as unavailable, keeps the picker and the deferred auto-resume.
     */
    private fun dismissOptionalProfilePickerForLaunch() {
        val st = _uiState.value
        if (!st.isProfilePickerVisible || st.isProfileSelectionRequired) return
        profileController.dismissProfilePicker()
        autoResumeDeferredByProfilePicker = false
    }

    private fun maybeSyncOnLaunch() = sync.maybeSyncOnLaunch()

    private fun maybeAutoResumeLastChannel(visible: List<ChannelEntity>) {
        if (pendingDeepLink != null) return
        if (!isHostForeground || autoResumedOnce || !_uiState.value.autoResumeLastChannel || _uiState.value.singlePlayer.isSinglePlayerOpen) return
        // Desktop started minimized to the tray: resume once the window is shown, never into the hidden window.
        if (hostWindowTrayHidden) {
            autoResumeDeferredByTrayHide = true
            return
        }
        // D-17: never start playback behind the profile picker; resume once a profile is confirmed.
        if (_uiState.value.isProfileSelectionRequired || _uiState.value.isProfilePickerVisible) {
            autoResumeDeferredByProfilePicker = true
            return
        }
        val lastId = _uiState.value.lastChannelId ?: return
        val ch = visible.firstOrNull { it.channelId == lastId } ?: return
        autoResumedOnce = true
        openChannelInSinglePlayer(ch)
    }

    /** D-17: runs the startup auto-resume that the profile picker deferred, once the picker has closed. */
    private fun maybeResumeAfterProfilePicker() {
        if (_uiState.value.isProfileSelectionRequired) return
        if (multiViewRestoreDeferredByProfilePicker) {
            multiViewRestoreDeferredByProfilePicker = false
            // Tiles are re-checked against the verified profile's rules inside maybeRestorePendingTiles.
            multiView.maybeRestorePendingTiles(_uiState.value.allEnabledChannels)
        }
        if (pendingDeepLink != null && maybeExecutePendingDeepLink()) {
            autoResumeDeferredByProfilePicker = false
            return
        }
        if (!autoResumeDeferredByProfilePicker) return
        val st = _uiState.value
        if (st.isProfilePickerVisible) return
        autoResumeDeferredByProfilePicker = false
        if (st.enabledModules.iptvLive && pendingDeepLink == null) {
            maybeAutoResumeLastChannel(st.visibleChannels)
        }
    }

    private fun rebuildEpgAndSportsIndex() {
        if (!_uiState.value.enabledModules.iptvLive) return
        refreshGuideHealth()
        if (_uiState.value.tvGuideReplaysOnly) {
            loadReplayWindowProgramsAsync()
        }
        epgReloadJob?.cancel()
        if (!isHostForeground) return
        val expectedEpgGen = epgIndexGen.incrementAndGet()
        epgReloadJob = parentScope.launch(ioDispatcher) {
            val state = _uiState.value
            val effParent = state.effectiveParentRules
            val enabledSources = state.sources.filter { it.enabled }
            val sourcesById = enabledSources.associateBy { it.id }
            val allSourcesById = state.sources.associateBy { it.id }
            val index = SportsChannelMatcher.CatalogIndex(
                channels = state.allEnabledChannels,
                sourcesById = sourcesById,
                epgBySourceAndTvgIdLower = emptyMap(),
                epgByTvgIdLower = emptyMap(),
                replays = state.sportsReplays,
                queryProgramsOnDemand = true,
            )
            withContext(mainImmediate) {
                if (epgIndexGen.get() != expectedEpgGen || _uiState.value.activeProfile.id != state.activeProfile.id || _uiState.value.effectiveParentRules != effParent) return@withContext
                sports.catalogIndex = index
                recomputeMatchedSports()
            }
            val prioritySummaryIds = HashSet<String>(state.favoriteChannelIds).apply {
                state.multiView.tileChannels.forEach { add(it.channelId) }
                if (state.singlePlayer.activeChannelId.isNotEmpty()) add(state.singlePlayer.activeChannelId)
            }
            val safeChPrefs = sanitizeChannelPrefsForParental(state.channelPrefs, effParent)
            val epgChannels = state.visibleChannels.filterTo(ArrayList(state.visibleChannels.size)) { ch ->
                ch.tvgIdLower.isNotEmpty() || !safeChPrefs[ch.channelId]?.customEpgTvgId.isNullOrBlank()
            }.also { list ->
                val seen = list.mapTo(HashSet(list.size)) { it.channelId }
                for (ch in state.allEnabledChannels) {
                    if (ch.channelId in prioritySummaryIds && ch.channelId !in seen &&
                        (ch.tvgIdLower.isNotEmpty() || !safeChPrefs[ch.channelId]?.customEpgTvgId.isNullOrBlank())
                    ) {
                        list.add(ch)
                        seen.add(ch.channelId)
                    }
                }
            }
            var revision = SyncRepository.epgRevision.value
            var cache = GuideSummaryCache(epgChannels)
            val epgChannelIdSet = epgChannels.mapTo(HashSet(epgChannels.size)) { it.channelId }
            val summaryRefreshTimes = HashMap<String, Long>((epgChannels.size * 4) / 3 + 1)
            var nextSummaryRefresh = Long.MIN_VALUE
            var lastSummaryClock = Long.MIN_VALUE
            var nextEventRefresh = 0L
            val sportsChannels = state.visibleChannels.filter(ProviderEvents::candidate)
            val maxSrcOff = enabledSources.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            while (true) {
                val published = SyncRepository.epgRevision.value
                if (published != revision) {
                    revision = published
                    cache = GuideSummaryCache(epgChannels)
                    summaryRefreshTimes.clear()
                    nextSummaryRefresh = Long.MIN_VALUE
                    lastSummaryClock = Long.MIN_VALUE
                    nextEventRefresh = 0L
                }
                val now = storePlatform.currentTimeMs() / 1000L
                val clockMovedBack = now < lastSummaryClock
                lastSummaryClock = now
                val summaries = if (clockMovedBack || now >= nextSummaryRefresh) {
                    val dueChannels = if (clockMovedBack || nextSummaryRefresh == Long.MIN_VALUE) {
                        epgChannels
                    } else {
                        epgChannels.filter { (summaryRefreshTimes[it.channelId] ?: Long.MIN_VALUE) <= now }
                    }
                    val prefetched = HashMap<String, List<EpgProgramEntity>>(dueChannels.size * 2)
                    for (batch in dueChannels.chunked(96)) {
                        ensureActive()
                        val rows = queryChannelPrograms(
                            channels = batch,
                            windowStartSec = now,
                            windowEndSec = now + GuideSummaryCache.SEARCH_HORIZON,
                            sourcesByIdOverride = allSourcesById,
                            maxSrcOffOverride = maxSrcOff,
                        )
                        prefetched.putAll(rows)
                        for (ch in batch) {
                            val (cur, nxt) = EpgSelectionPolicy.selectCurrentAndNext(rows[ch.channelId].orEmpty(), now)
                            val boundary = cur?.endEpochSec ?: nxt?.startEpochSec ?: Long.MAX_VALUE
                            summaryRefreshTimes[ch.channelId] = if (nxt == null) minOf(now + 3600L, boundary) else boundary
                        }
                    }
                    nextSummaryRefresh = summaryRefreshTimes.values.minOrNull() ?: Long.MAX_VALUE
                    cache.refresh(now) { _, _, _ -> prefetched }
                } else {
                    null
                }
                if (summaries != null) withContext(mainImmediate) {
                    if (epgIndexGen.get() != expectedEpgGen || _uiState.value.activeProfile.id != state.activeProfile.id || _uiState.value.effectiveParentRules != effParent) return@withContext
                    _uiState.update { cur ->
                        val preservedShortEpg = cur.epgByChannelId.filter { (chId, progs) ->
                            chId !in epgChannelIdSet &&
                                chId in enabledChannelsById &&
                                progs.any { p -> p.endEpochSec > now }
                        }
                        val mergedSummaries = if (preservedShortEpg.isEmpty()) summaries else preservedShortEpg + summaries
                        val updatedSp = if (cur.singlePlayer.isSinglePlayerOpen && cur.singlePlayer.isLiveStream) {
                            val chId = cur.singlePlayer.activeChannelId
                            val ch = enabledChannelsById[chId]
                            val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(mergedSummaries[chId].orEmpty(), now)
                            val canStartOver = ch != null && ch.hasCatchup && nowProg != null &&
                                StreamUrlResolver.isCatchupAvailable(ch, nowProg, now) &&
                                !(cur.effectiveParentRules.restricted && cur.effectiveParentRules.lockReplays)
                            cur.singlePlayer.copy(
                                subtitle = nowProg?.title.orEmpty(),
                                currentProgramTitle = nowProg?.title.orEmpty(),
                                currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                                currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                                nextProgramTitle = nextProg?.title.orEmpty(),
                                canStartOverCurrentProgram = canStartOver,
                            )
                        } else {
                            cur.singlePlayer
                        }
                        cur.copy(epgByChannelId = mergedSummaries, epgSummaryEpochSec = now, singlePlayer = updatedSp)
                    }
                    evaluateFollowedProgrammesAsync()
                }
                if (now >= nextEventRefresh) {
                    val programs = mutableMapOf<String, List<EpgProgramEntity>>()
                    for ((days, members) in sportsChannels.groupBy { if (it.hasCatchup) it.catchupDays.coerceIn(0, 14) else 0 }) {
                        for (chunk in members.chunked(160)) {
                            ensureActive()
                            queryChannelPrograms(
                                chunk,
                                now - days * 86_400L,
                                now + 86_400L,
                                sourcesByIdOverride = allSourcesById,
                                maxSrcOffOverride = maxSrcOff,
                            ).forEach { (channelId, rows) ->
                                val relevant = rows.filter {
                                    now in it.startEpochSec until it.endEpochSec ||
                                        SmartChannelMapper.isNamedProviderEvent(it.title) ||
                                        SmartChannelMapper.isNamedProviderEvent(it.subtitle)
                                }
                                if (relevant.isNotEmpty()) programs[channelId] = relevant
                            }
                        }
                    }
                    val listings = ProviderEvents.discover(sportsChannels, programs, now)
                    withContext(mainImmediate) {
                        if (epgIndexGen.get() == expectedEpgGen && _uiState.value.activeProfile.id == state.activeProfile.id && _uiState.value.effectiveParentRules == effParent) {
                            _uiState.update { it.copy(providerEvents = listings) }
                        }
                    }
                    nextEventRefresh = now + 300L
                }
                if (epgChannels.isEmpty() && sportsChannels.isEmpty()) break
                val waitMs = cache.delayMillis(storePlatform.currentTimeMs() / 1000L)
                withTimeoutOrNull(waitMs) {
                    SyncRepository.epgRevision.first { it != revision }
                }
            }
        }
    }

    suspend fun loadProgramsForWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = withContext(ioDispatcher) {
        queryChannelPrograms(channels, windowStartSec, windowEndSec)
    }

    private fun sanitizeChannelPrefsForParental(
        chPrefs: Map<String, ChannelPrefEntity>,
        rules: ParentRules,
    ): Map<String, ChannelPrefEntity> {
        if (!rules.restricted || chPrefs.isEmpty() || chPrefs.values.none { it.customEpgTvgId.isNotBlank() }) {
            return chPrefs
        }
        val rawChannels = latestRawEnabledChannels.get().ifEmpty { rawEnabledChannelsById.values.toList() }
        if (rawChannels.isEmpty()) {
            val sanitized = HashMap<String, ChannelPrefEntity>(chPrefs.size)
            for ((chId, pref) in chPrefs) {
                sanitized[chId] = if (pref.customEpgTvgId.isNotBlank()) pref.copy(customEpgTvgId = "") else pref
            }
            return sanitized
        }
        val blockedCustomTvgs = HashSet<String>()
        val allowedNativeTvgs = HashSet<String>()
        for (ch in rawChannels) {
            val tvg = ch.tvgIdLower
            if (tvg.isEmpty()) continue
            if (ParentalGate.allowsChannel(ch, rules, chPrefs[ch.channelId]?.customGroup)) {
                allowedNativeTvgs.add(tvg)
            } else {
                blockedCustomTvgs.add(tvg)
            }
        }
        if (blockedCustomTvgs.isEmpty()) return chPrefs
        var mutated = false
        val sanitized = HashMap<String, ChannelPrefEntity>(chPrefs.size)
        for ((chId, pref) in chPrefs) {
            val rawCustomTvg = pref.customEpgTvgId.trim().lowercase()
            if (rawCustomTvg.isNotEmpty() && rawCustomTvg in blockedCustomTvgs && rawCustomTvg !in allowedNativeTvgs) {
                sanitized[chId] = pref.copy(customEpgTvgId = "")
                mutated = true
            } else {
                sanitized[chId] = pref
            }
        }
        return if (mutated) sanitized else chPrefs
    }

    private suspend fun queryChannelPrograms(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
        sourcesByIdOverride: Map<String, PlaylistSourceEntity>? = null,
        maxSrcOffOverride: Int? = null,
    ): Map<String, List<EpgProgramEntity>> {
        if (channels.isEmpty()) return emptyMap()
        val st = _uiState.value
        val safeChPrefs = sanitizeChannelPrefsForParental(st.channelPrefs, st.effectiveParentRules)
        val allSourcesById = sourcesByIdOverride ?: st.sources.associateBy { it.id }
        val maxSrcOff = maxSrcOffOverride
            ?: allSourcesById.values.filter { it.enabled }.maxOfOrNull { abs(it.epgOffsetMinutes) }
            ?: 0
        var maxChOff = 0
        val tvgs = LinkedHashSet<String>(channels.size)
        for (ch in channels) {
            val pref = safeChPrefs[ch.channelId]
            val effTvg = pref?.customEpgTvgId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: ch.tvgIdLower
            if (effTvg.isNotEmpty()) tvgs.add(effTvg)
            val off = abs((pref?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes)
            if (off > maxChOff) maxChOff = off
        }
        if (tvgs.isEmpty()) return emptyMap()
        val padSec = (maxSrcOff + maxChOff) * 60L
        val allTvgs = tvgs.toList()
        val rows = if (allTvgs.size <= 450) {
            db.epgProgramDao().getProgramsForTvgsInWindow(
                tvgIdsLower = allTvgs,
                windowStartSec = windowStartSec - padSec,
                windowEndSec = windowEndSec + padSec,
            )
        } else {
            val acc = ArrayList<EpgProgramEntity>()
            for (chunk in allTvgs.chunked(450)) {
                acc.addAll(
                    db.epgProgramDao().getProgramsForTvgsInWindow(
                        tvgIdsLower = chunk,
                        windowStartSec = windowStartSec - padSec,
                        windowEndSec = windowEndSec + padSec,
                    )
                )
            }
            acc
        }
        if (rows.isEmpty()) return emptyMap()
        return GuideSummaryCache.resolveProgramsByChannel(
            channels = channels,
            programs = rows,
            channelPrefs = safeChPrefs,
            sourcesById = allSourcesById,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
        )
    }

    suspend fun loadChannelCatchupPrograms(channel: ChannelEntity): List<EpgProgramEntity> =
        withContext(ioDispatcher) {
            val nowSec = storePlatform.currentTimeMs() / 1000L
            val days = channel.catchupDays.coerceIn(1, 14)
            queryChannelPrograms(
                channels = listOf(channel),
                windowStartSec = nowSec - (days * 86_400L) - 3600L,
                windowEndSec = nowSec + 3600L,
            )[channel.channelId].orEmpty()
        }

    fun configureDeviceFormFactor(isTv: Boolean, pipSupported: Boolean, tvPipSupported: Boolean = false) {
        val defaultMode = AppThemeMode.fromPref(prefs.getString("theme_mode", null), isTvDefault = isTv)
        val savedNav = storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_NAV_SECTION)
        _uiState.update { cur ->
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

    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
        rawEnabledChannelsById[channel.channelId]
            ?: enabledChannelsById[channel.channelId]
            ?: channel

    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules = _uiState.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = _uiState.value.channelPrefs,
        profile: UserProfileEntity = _uiState.value.activeProfile,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(rules, profile)
        val customGroup = channelPrefs[channel.channelId]?.customGroup
        if (effRules.restricted && !ParentalGate.allowsChannel(
                channel = channel,
                rules = effRules,
                customGroup = customGroup,
            )
        ) {
            return false
        }
        if (!profile.allowedGroupsJson.isNullOrBlank() || !profile.countryFilterJson.isNullOrBlank()) {
            val sourceType = _uiState.value.sources.firstOrNull { it.id == channel.sourceId }?.sourceType
            if (!ProfileController.allowsChannel(channel, profile, customGroup, sourceType)) return false
        }
        return true
    }

    private fun allowsChannelIdWithPrefs(
        channelId: String,
        rules: ParentRules = _uiState.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = _uiState.value.channelPrefs,
        profile: UserProfileEntity = _uiState.value.activeProfile,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(rules, profile)
        val hasProfileFilter = !profile.allowedGroupsJson.isNullOrBlank() || !profile.countryFilterJson.isNullOrBlank()
        if (!effRules.restricted && !hasProfileFilter) return true
        val raw = rawEnabledChannelsById[channelId] ?: return false
        return allowsChannelWithPrefs(raw, effRules, channelPrefs, profile)
    }

    private fun isTargetAllowedForProfileAndParent(
        target: ActivePlaybackTarget?,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
        profile: UserProfileEntity,
    ): Boolean = isTargetAllowedByRules(target, rules, channelPrefs, profile)

    fun isChannelAllowedByParental(channel: ChannelEntity): Boolean =
        allowsChannelWithPrefs(channel, _uiState.value.parent, _uiState.value.channelPrefs, _uiState.value.activeProfile)

    fun canEnterPictureInPicture(): Boolean {
        if (_uiState.value.cast.isConnectingOrConnected) return false
        val st = _uiState.value
        val lockedRules = ParentalGate.effectiveRules(st.parent, st.activeProfile).copy(unlocked = false)
        val target = activeTarget
        if (target == null) {
            val offline = activeOfflineDownload ?: return false
            return canAccessOfflineDownload(offline, st.copy(parent = lockedRules))
        }
        return isTargetAllowedByRules(target, lockedRules, st.channelPrefs, st.activeProfile)
    }

    /**
     * Desktop (D-20): the main window was minimized or the OS session was locked while Dialbird keeps running.
     * Re-locks Kids settings and an unlocked parental session like [onBackgroundStop] does on Android, but without
     * stopping playback the locked rules still allow; restricted playback (single player, guide preview, Multi-View
     * tiles, cast) is stopped by [applyParentRules]. Reminders, LAN onboarding (unless a parental session is
     * re-locked), periodic sync and EPG refresh keep running.
     */
    fun relockOnHostDeactivated() {
        lockKidsSettings()
        if (!_uiState.value.parent.enabled) return
        parentSession++
        if (!_uiState.value.parent.unlocked) return
        promotedMultiViewSnapshot = null
        lan.stopLanOnboarding()
        castBridge.castToLocalHandoffJob?.cancel()
        castBridge.castToLocalHandoffJob = null
        castBridge.pendingCastTarget = null
        castBridge.pendingCastStartPosMs = 0L
        // The promoted Multi-View snapshot was taken while unlocked and may hold now-restricted tiles.
        _uiState.update { it.copy(showCastCredentialWarning = false, canReturnToMultiView = false) }
        applyParentRules(parental.rules(unlocked = false))
    }

    fun relockForPictureInPicture() {
        lockKidsSettings()
        if (!_uiState.value.parent.enabled) return
        parentSession++
        if (!_uiState.value.parent.unlocked) return
        if (!canEnterPictureInPicture()) {
            lockParentalControls()
            return
        }
        lan.stopLanOnboarding()
        applyParentRules(parental.rules())
    }

    fun setInPictureInPictureMode(inPip: Boolean) {
        if (_uiState.value.isInPictureInPictureMode == inPip) return
        _uiState.update { it.copy(isInPictureInPictureMode = inPip) }
        reminders.syncForegroundReminderHandler()
        setSportsForeground(isHostForeground && !inPip)
        if (inPip) {
            relockForPictureInPicture()
            reminders.stopWatcher()
            dismissReminderBanner(acknowledge = false)
        } else if (isHostForeground) {
            reminders.startReminderWatcher()
        }
    }

    fun openOnboardingWizard(startStep: Int = 0) {
        if (_uiState.value.isMutationRestricted) return selectSection(NavSection.SETTINGS)
        stopGuidePreview()
        _uiState.update {
            it.copy(
                showOnboardingOverlay = true,
                onboardingInitialStep = startStep.coerceIn(0, 7),
                onboardingInitialStepKind = null,
                onboardingCanDismiss = true,
            )
        }
    }

    fun openOnboardingWizard(step: OnboardingStepKind) {
        val st = _uiState.value
        if (st.isMutationRestricted) return selectSection(NavSection.SETTINGS)
        stopGuidePreview()
        val steps = resolveOnboardingSteps(st.enabledModules)
        val resolvedIdx = steps.indexOf(step).let { if (it >= 0) it else 0 }
        _uiState.update {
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
        _uiState.update { it.copy(guideSearchQuery = trimmed) }
        selectSection(NavSection.TV_GUIDE)
    }

    fun clearGuideSearchQuery() {
        if (_uiState.value.guideSearchQuery.isNotEmpty()) {
            _uiState.update { it.copy(guideSearchQuery = "") }
        }
    }

    fun focusChannelInGuide(channelId: String) {
        val cleanId = channelId.trim()
        if (cleanId.isEmpty()) return
        _uiState.update { cur ->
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

    fun openWatchlistEntry(entry: VodWatchlistItem) {
        val st = _uiState.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (effRules.restricted && effRules.lockReplays) {
            selectSection(NavSection.SETTINGS)
            return
        }
        if (!st.showOnDemandTab) return
        if (entry.profileId.isNotBlank() && entry.profileId != st.activeProfile.id) return
        val itemRating = entry.contentRating.trim()
        val itemCategory = entry.categoryName.trim()
        val hasRatingCeiling = effRules.restricted && !effRules.maxRating.isNullOrBlank()
        val hasGroupGate = (effRules.restricted && effRules.groups.isNotEmpty()) ||
            !st.activeProfile.allowedGroupsJson.isNullOrBlank()
        if (effRules.restricted) {
            if (hasRatingCeiling && itemRating.isEmpty()) return
            if (itemRating.isNotEmpty()) {
                if (!ParentalGate.allowsRating(itemRating, effRules)) return
                if (effRules.blockAdult && ParentalGate.isAdultCategory(itemRating)) return
            }
            if (effRules.blockAdult && ParentalGate.isAdultCategory(entry.title)) return
        }
        if (hasGroupGate || itemCategory.isNotEmpty()) {
            if (!ParentalGate.allowsVodCategory(itemCategory, effRules, itemRating.ifEmpty { null }) ||
                !ProfileController.allowsVodCategory(itemCategory, st.activeProfile)
            ) {
                return
            }
        }
        val kindLower = entry.itemKind.lowercase()
        val isPlex = "plex" in kindLower || entry.sourceId == "plex"
        val isJellyfin = !isPlex && ("jellyfin" in kindLower || entry.sourceId == "jellyfin")
        val entryServer = entry.serverIdentity.trim()
        val entryUser = entry.userIdentity.trim()
        when {
            isPlex -> {
                if (st.plex.homeSessionLocked) return
                val activeServer = st.plex.serverMachineId.trim()
                if (entryServer.isNotEmpty() && activeServer.isNotEmpty() && entryServer != activeServer) return
                val activeUser = st.plex.activeHomeUserUuid.trim()
                if (entryUser.isNotEmpty()) {
                    if (!entryUser.equals(activeUser, ignoreCase = true)) return
                } else if (entryServer.isNotEmpty() && activeUser.isNotEmpty()) {
                    return
                }
                val plexItem = st.plex.hubs.asSequence().flatMap { it.items.asSequence() }
                    .plus(st.plex.sectionItems.asSequence())
                    .plus(st.plex.searchResults.asSequence())
                    .firstOrNull { it.ratingKey == entry.itemId }
                if (plexItem != null) {
                    if (!ParentalGate.allowsVodCategory(plexItem.librarySectionTitle, effRules, plexItem.contentRating) ||
                        !ProfileController.allowsVodCategory(plexItem.librarySectionTitle, st.activeProfile)
                    ) return
                    selectOnDemandSource("plex")
                    selectSection(NavSection.VOD_LIBRARY)
                    openPlexItemDetail(plexItem)
                } else {
                    selectOnDemandSource("plex")
                    selectSection(NavSection.VOD_LIBRARY)
                    searchPlex(entry.title)
                }
            }
            isJellyfin -> {
                if (entryServer.isNotEmpty()) {
                    if (!st.jellyfin.isConfigured) return
                    val activeServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(st.jellyfin.serverUrl)
                    if (OfflineDownloadMetadataCodec.canonicalizeServerUrl(entryServer) != activeServer) return
                }
                val activeUser = st.jellyfin.userId.trim()
                if (entryUser.isNotEmpty() && !entryUser.equals(activeUser, ignoreCase = true)) return
                val jfItem = (st.jellyfin.resumeItems + st.jellyfin.nextUpItems + st.jellyfin.latestItems + st.jellyfin.browseItems)
                    .firstOrNull { it.id == entry.itemId }
                if (jfItem != null) {
                    val viewName = resolveJellyfinViewName(jfItem, st)
                    if (!ParentalGate.allowsVodCategory(viewName, effRules, jfItem.officialRating) ||
                        !ProfileController.allowsVodCategory(viewName, st.activeProfile)
                    ) return
                    selectOnDemandSource("jellyfin")
                    selectSection(NavSection.VOD_LIBRARY)
                    openJellyfinDetail(jfItem)
                } else {
                    selectOnDemandSource("jellyfin")
                    selectSection(NavSection.VOD_LIBRARY)
                    updateJellyfinSearchQuery(entry.title)
                }
            }
            else -> {
                val vodMatch = st.iptvVod.items.firstOrNull {
                    (it.id == entry.itemId || it.providerItemId == entry.itemId) &&
                        (entry.sourceId.isBlank() || it.sourceId == entry.sourceId)
                }
                if (vodMatch != null) {
                    val effCat = resolveVodCategoryName(vodMatch, st)
                    if (!ParentalGate.allowsVodCategory(effCat, effRules, vodMatch.rating) ||
                        !ProfileController.allowsVodCategory(effCat, st.activeProfile)
                    ) return
                    selectOnDemandSource(vodMatch.sourceId)
                    selectSection(NavSection.VOD_LIBRARY)
                    openIptvVodDetail(vodMatch)
                } else {
                    if (entry.sourceId.isNotBlank()) {
                        selectOnDemandSource(entry.sourceId)
                    }
                    selectSection(NavSection.VOD_LIBRARY)
                    val syntheticItem = VodCatalogItem(
                        id = entry.itemId,
                        sourceId = entry.sourceId.ifBlank { st.iptvVod.selectedSourceId.orEmpty() },
                        kind = if ("series" in kindLower) VodKind.SERIES else VodKind.MOVIE,
                        title = entry.title,
                        categoryId = "",
                        categoryName = entry.categoryName,
                        posterUrl = entry.posterUrl,
                        rating = entry.contentRating,
                        year = entry.year,
                    )
                    openIptvVodDetail(syntheticItem)
                }
            }
        }
    }

    fun finishOnboarding() {
        lan.stopLanOnboarding()
        prefs.edit { putBoolean("onboarding_completed", true) }
        _uiState.update { cur ->
            val nextSection = resolveEnabledSection(cur.activeSection, cur.enabledModules, showOnDemandTab = cur.showOnDemandTab)
            cur.copy(
                onboardingCompleted = true,
                showOnboardingOverlay = false,
                onboardingCanDismiss = true,
                activeSection = nextSection,
            )
        }
        val mods = _uiState.value.enabledModules
        if (mods.iptvLive) {
            reclassifyLocalChannelsAsync()
        }
        if (mods.effectiveSports) {
            refreshSportsData(force = false)
        }
        maybeExecutePendingDeepLink()
    }

    fun toggleRegionSelection(region: String) = sports.toggleRegionSelection(region)
    fun toggleMetroSelection(metroKey: String) = sports.toggleMetroSelection(metroKey)
    fun toggleLeagueSelection(leagueKey: String) = sports.toggleLeagueSelection(leagueKey)
    fun setEnabledLeagues(leagues: Set<String>) = sports.setEnabledLeagues(leagues)

    private fun reclassifyLocalChannelsAsync() {
        if (!_uiState.value.enabledModules.iptvLive || _uiState.value.sources.isEmpty()) return
        reclassifyJob?.cancel()
        reclassifyJob = parentScope.launch {
            delay(300L)
            syncRepository.reclassifyLocalChannelsForMarkets(buildUserMarketPrefs())
            reloadCatalogFromDb()
            refreshSportsData(force = false)
        }
    }

    @Throws(Exception::class)
    suspend fun addRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = _uiState.value.dvrPrePaddingMin,
        postPaddingMin: Int = _uiState.value.dvrPostPaddingMin,
    ): String? {
        if (!_uiState.value.enabledModules.effectiveDvr) return str(VmStringKey.ERR_DVR_MODULE_DISABLED)
        return dvr.addRecording(channel, title, startMs, endMs, prePaddingMin, postPaddingMin)
    }

    private var watchRecordingJob: Job? = null

    fun canRecordAndWatch(channel: ChannelEntity, desktop: Boolean): Boolean {
        val state = _uiState.value
        val slot = slotState0() ?: return false
        if (slot.channelId != channel.channelId || slot.isRadio || !slot.firstFrameRendered) return false
        val raw = resolveAuthoritativeChannel(channel)
        if (!RecordingHandoff.eligible(state, raw) || !allowsChannelWithPrefs(channel) ||
            state.recordings.any { it.channelId == channel.channelId && it.status == Recording.ACTIVE }) return false
        return RecordingHandoff.supportedInput(desktop, slot.activeEngineBackend, liveRequest(raw)?.url ?: return false)
    }

    /** Release the viewer first. Only the recorder reopens the upstream, even with a one-slot provider. */
    fun recordAndWatch(
        channel: ChannelEntity, title: String, startMs: Long, endMs: Long, postPadding: Int,
        desktop: Boolean, unavailableMessage: String,
    ) {
        if (!canRecordAndWatch(channel, desktop)) return showToast(str(VmStringKey.ERR_RECORDING_UNAVAILABLE))
        val profile = _uiState.value.activeProfile.id
        val generation = parentSession
        closeSinglePlayer()
        selectSection(NavSection.RECORDINGS)
        // Scheduling outlives the dialog. Only the wait for a readable file is replaceable.
        parentScope.launch(mainImmediate) {
            var scheduled: Recording? = null
            val failure = dvr.addRecording(channel, title, startMs, endMs, 0, postPadding) { scheduled = it }
            if (failure != null) {
                showToast(failure)
                return@launch
            }
            val capture = scheduled ?: return@launch
            watchRecordingJob?.cancel()
            watchRecordingJob = launch {
                fun stillWatching(state: MainUiState) =
                    state.activeProfile.id == profile && parentSession == generation && isHostForeground &&
                        state.activeSection == NavSection.RECORDINGS && !savedRecordingOpen &&
                        !state.singlePlayer.isSinglePlayerOpen && state.pendingOpenRecordingId == null &&
                        RecordingHandoff.allowed(state)

                val opened = withTimeoutOrNull(25_000L) {
                    while (stillWatching(_uiState.value)) {
                        val item = _uiState.value.recordings.firstOrNull { it.id == capture.id }
                        if (item != null && item.status != Recording.SCHEDULED && item.status != Recording.ACTIVE) break
                        if (item != null && RecordingHandoff.matches(item, capture) &&
                            withContext(ioDispatcher) { dvr.canChasePlayRecording(item) }) {
                            _uiState.update { state ->
                                val current = state.recordings.firstOrNull { it.id == capture.id }
                                if (stillWatching(state) && current != null && RecordingHandoff.matches(current, capture) &&
                                    dvr.canAccessRecording(current)) state.copy(pendingOpenRecordingId = capture.id) else state
                            }
                            return@withTimeoutOrNull _uiState.value.pendingOpenRecordingId == capture.id
                        }
                        delay(350L)
                    }
                    false
                }
                if (opened != true && stillWatching(_uiState.value)) showToast(unavailableMessage)
            }
        }
    }

    fun setDvrSafTreeUri(uri: String?) = dvr.setDvrSafTreeUri(uri)
    fun setDvrPadding(preMin: Int, postMin: Int) = dvr.setDvrPadding(preMin, postMin)
    fun setCommercialSkipMode(mode: CommercialSkipMode) = dvr.setCommercialSkipMode(mode)
    fun setCommercialJumpSeconds(sec: Int) = dvr.setCommercialJumpSeconds(sec)
    fun syncSharedNasDvrLibrary(silent: Boolean = false) {
        if (!_uiState.value.enabledModules.effectiveDvr) return
        dvr.syncSharedNasDvrLibrary(silent)
    }
    fun resolveRecordingPlaybackUriStrings(item: Recording): List<String> = dvr.resolveRecordingPlaybackUris(item)
    fun canChasePlayRecording(item: Recording): Boolean = dvr.canChasePlayRecording(item)
    fun canAccessRecording(item: Recording): Boolean = dvr.canAccessRecording(item)
    fun canAccessDispatcharrRecording(item: com.dialbird.app.data.ingest.DispatcharrServerRecording): Boolean =
        dvr.canAccessDispatcharrRecording(item)
    fun stopRecording(item: Recording) = dvr.stopRecording(item)
    fun removeRecording(item: Recording) = dvr.removeRecording(item)
    fun confirmForceRemoveRecordingFromList() = dvr.confirmForceRemoveRecordingFromList()
    fun dismissForceRemoveRecording() = dvr.dismissForceRemoveRecording()
    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean =
        _uiState.value.enabledModules.effectiveDvr && dvr.canRecordOnDispatcharr(channel)
    fun refreshDispatcharrDvr(silent: Boolean = true) {
        if (!_uiState.value.enabledModules.effectiveDvr) return
        dvr.refreshDispatcharrDvr(silent)
    }
    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = _uiState.value.dvrPrePaddingMin,
        postPaddingMin: Int = _uiState.value.dvrPostPaddingMin,
    ): String? {
        if (!_uiState.value.enabledModules.effectiveDvr) return str(VmStringKey.ERR_DVR_MODULE_DISABLED)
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
        if (!_uiState.value.enabledModules.effectiveDvr) return
        dvr.addAutoDvrRule(label, ruleType, matchQuery, channelId, prePad, postPad)
    }
    fun addMyTeamsAutoDvrRules() {
        if (!_uiState.value.enabledModules.effectiveDvr) return
        dvr.addMyTeamsAutoDvrRules()
    }
    fun toggleAutoDvrRule(id: String, enabled: Boolean) = dvr.toggleAutoDvrRule(id, enabled)
    fun deleteAutoDvrRule(id: String) = dvr.deleteAutoDvrRule(id)
    fun evaluateAutoDvrRules() {
        if (!_uiState.value.enabledModules.effectiveDvr) return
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
        host: String = _uiState.value.smbDvr.host,
        share: String = _uiState.value.smbDvr.share,
        subdir: String = _uiState.value.smbDvr.subdir,
        username: String = _uiState.value.smbDvr.username,
        password: String = "",
        keepExistingPassword: Boolean = true,
        domain: String = _uiState.value.smbDvr.domain,
        allowUnencryptedSmb2Fallback: Boolean = _uiState.value.smbDvr.allowUnencryptedSmb2Fallback,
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

    @Throws(Exception::class)
    suspend fun submitParentPin(pin: String, create: Boolean): String? = withContext(NonCancellable) {
        val generation = parentSession
        if (create && _uiState.value.parent.enabled) return@withContext str(VmStringKey.PARENTAL_ALREADY_ENABLED)
        // A locked Kids profile must never create the parental PIN (it would lock the parent out).
        if (create && _uiState.value.isKidsModeRestricted) return@withContext str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
        try {
            val accepted = withContext(defaultDispatcher) {
                if (create) { parental.setPin(pin); true } else parental.verify(pin)
            }
            if (!accepted) str(VmStringKey.PARENTAL_INCORRECT_PIN) else {
                applyParentRules(parental.rules(unlocked = isHostForeground && !_uiState.value.isInPictureInPictureMode && generation == parentSession))
                null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is ParentalUserMessageException && !e.message.isNullOrBlank()) {
                e.message
            } else {
                str(VmStringKey.PARENTAL_UPDATE_FAILED)
            }
        }
    }

    /**
     * D-43: the desktop parental store failed closed (sealed file missing, moved to another Windows user/PC,
     * or modified), so no PIN can unlock it until the documented reset. Reads the parental store; call off main.
     */
    fun isParentalStoreIntegrityFailed(): Boolean = parental.integrityFailed()

    fun unlockParentalWithBiometric() {
        val st = _uiState.value
        if (!st.parent.enabled || !st.biometricParentalEnabled) return
        if (!isHostForeground || st.isInPictureInPictureMode) return
        applyParentRules(parental.rules(unlocked = true))
    }

    fun changeParentRules(rules: ParentRules) {
        if (!_uiState.value.parent.unlocked) return
        parental.save(rules)
        val saved = parental.rules(true)
        _uiState.update { it.copy(parent = saved) }
        if (saved.enabled) {
            clearStartupCacheSilently()
            if (saved.lockReplays) {
                resolvedSourceSyncPlatform.clearVodReplayCache()
            }
        } else {
            scheduleStartupCatalogCacheSave()
        }
        tvHomeHook.invalidateCache()
        scheduleTvHomeChannelSync()
        scheduleTvHomeWatchNextSync(rawContinueWatching)
        rebuildEpgAndSportsIndex()
        updateScoreAlertPolling()
    }

    fun disableParentalControls() {
        if (!_uiState.value.parent.unlocked) return
        parental.disable()
        prefs.edit { putBoolean("biometric_parental_enabled", false) }
        _uiState.update { it.copy(biometricParentalEnabled = false) }
        parentScope.launch(ioDispatcher) {
            storePlatform.deleteBiometricKey()
        }
        applyParentRules(parental.rules())
    }

    fun lockParentalControls() {
        lockKidsSettings()
        if (!_uiState.value.parent.enabled) return
        parentSession++
        promotedMultiViewSnapshot = null
        lan.stopLanOnboarding()
        castBridge.castToLocalHandoffJob?.cancel()
        castBridge.castToLocalHandoffJob = null
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        multiView.cancelHydrate()
        castBridge.pendingCastTarget = null
        castBridge.pendingCastStartPosMs = 0L
        _uiState.update { it.copy(showCastCredentialWarning = false) }
        val lockedRules = parental.rules(unlocked = false)
        castBridge.onParentalRulesChanged(lockedRules)
        closeSinglePlayer()
        stopGuidePreview()
        releaseMultiViewPlayers()
        dismissReminderBanner(acknowledge = false)
        selectSection(NavSection.TV_GUIDE)
        applyParentRules(lockedRules)
    }

    private fun applyParentRules(rules: ParentRules) {
        parentFilterJob?.cancel()
        searchJob?.cancel()
        sports.cancelMatchJob()
        epgReloadJob?.cancel()
        epgIndexGen.incrementAndGet()
        multiView.cancelBudgetRefresh()
        val gen = catalogProjectionGen.incrementAndGet()
        sports.catalogIndex = null
        sports.invalidateMatchCache()
        val curSnap = _uiState.value
        val effRules = ParentalGate.effectiveRules(rules, curSnap.activeProfile)
        if (effRules.enabled) {
            clearStartupCacheSilently()
            if (effRules.lockReplays) {
                resolvedSourceSyncPlatform.clearVodReplayCache()
            }
            if (effRules.restricted) {
                castBridge.onParentalRulesChanged(effRules)
                castBridge.stopCastPlaybackIfMatches { castTarget ->
                    !isTargetAllowedByRules(castTarget, rules, curSnap.channelPrefs, curSnap.activeProfile)
                }
                jellyfin.cancelAuthForRestriction()
                plexController.cancelAuth()
                if (effRules.lockReplays || effRules.groups.isNotEmpty() || effRules.blockAdult || effRules.maxRating != null) {
                    vod.cancelJobsForRestriction()
                    jellyfin.invalidateBrowseForRestriction()
                    vod.clearRepoCacheForRestriction()
                    jellyfin.client?.clearCache()
                    plexController.getOrCreateClient().clearCache()
                    storePlatform.shutdownJellyfinImageLoader()
                    resolvedPlexPlatform.clearPlexArtworkAuth()
                }
                val activeOfflineDisallowed = activeOfflineDownload?.let {
                    !canAccessOfflineDownload(it, curSnap.copy(parent = rules))
                } == true
                if (!isTargetAllowedByRules(activeTarget, rules, curSnap.channelPrefs, curSnap.activeProfile) || activeOfflineDisallowed) {
                    closeSinglePlayer(resumeGuidePreview = false)
                }
                val previewId = _uiState.value.guidePreviewChannelId
                val curAfterClose = _uiState.value
                if (guidePreviewJob != null ||
                    (previewId != null && !allowsChannelIdWithPrefs(previewId, effRules, curAfterClose.channelPrefs, curAfterClose.activeProfile))
                ) {
                    stopGuidePreview()
                }
                if (curSnap.multiView.tileChannels.any { !allowsChannelWithPrefs(it, effRules, curSnap.channelPrefs, curSnap.activeProfile) }) {
                    releaseMultiViewPlayers()
                }
            }
        }
        val curReplays = rawReplays
        val curRecs = rawRecordings
        val curDownloads = rawVodDownloads
        val restoredWatchlist = if (!(effRules.restricted && effRules.lockReplays) && curSnap.vodWatchlist.isEmpty()) {
            UxPreferencesStore.readVodWatchlist(prefs, profileId = curSnap.activeProfile.id)
        } else {
            curSnap.vodWatchlist
        }
        if (effRules.restricted) {
            enabledChannelsById = emptyMap()
        }
        _uiState.update { cur ->
            val lockVod = effRules.restricted && effRules.lockReplays
            val filterVodByGroups = effRules.restricted && !effRules.lockReplays &&
                (effRules.groups.isNotEmpty() || effRules.blockAdult || effRules.maxRating != null)
            val filteredIptvVod = when {
                lockVod -> IptvVodUiState()
                filterVodByGroups -> {
                    val allowedCats = cur.iptvVod.categories.filter {
                        ParentalGate.allowsVodCategory(it.name, effRules) &&
                            ProfileController.allowsVodCategory(it.name, cur.activeProfile)
                    }
                    val selCatAllowed = cur.iptvVod.selectedCategoryId?.let { selId -> allowedCats.any { it.id == selId } } ?: false
                    val allowedItems = if (cur.iptvVod.selectedCategoryId == null || selCatAllowed) {
                        cur.iptvVod.items.filter {
                            ParentalGate.allowsVodCategory(it.categoryName, effRules, contentRating = it.rating) &&
                                ProfileController.allowsVodCategory(it.categoryName, cur.activeProfile)
                        }
                    } else emptyList()
                    val allowedDetail = cur.iptvVod.selectedDetail?.takeIf {
                        ParentalGate.allowsVodCategory(it.item.categoryName, effRules, contentRating = it.item.rating) &&
                            ProfileController.allowsVodCategory(it.item.categoryName, cur.activeProfile)
                    }
                    cur.iptvVod.copy(
                        categories = allowedCats,
                        selectedCategoryId = if (selCatAllowed) cur.iptvVod.selectedCategoryId else null,
                        items = allowedItems,
                        isLoadingCategories = false,
                        isLoadingItems = false,
                        selectedDetail = allowedDetail,
                        isLoadingDetail = if (allowedDetail == null) false else cur.iptvVod.isLoadingDetail,
                    )
                }
                else -> cur.iptvVod
            }
            val nextJellyfin = when {
                lockVod -> cur.jellyfin.copy(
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
                filterVodByGroups -> cur.jellyfin.copy(
                    views = cur.jellyfin.views.filter { ParentalGate.allowsVodCategory(it.name, effRules) },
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
                else -> cur.jellyfin
            }
            val nextPlex = when {
                lockVod -> cur.plex.copy(
                    sections = emptyList(),
                    selectedSectionKey = null,
                    hubs = emptyList(),
                    sectionItems = emptyList(),
                    detailItem = null,
                    detailChildren = emptyList(),
                    searchQuery = "",
                    searchResults = emptyList(),
                    sessionRevision = cur.plex.sessionRevision + 1,
                )
                filterVodByGroups -> cur.plex.copy(
                    sections = cur.plex.sections.filter { ParentalGate.allowsVodCategory(it.title, effRules) },
                    selectedSectionKey = null,
                    hubs = emptyList(),
                    sectionItems = emptyList(),
                    detailItem = null,
                    detailChildren = emptyList(),
                    searchQuery = "",
                    searchResults = emptyList(),
                    sessionRevision = cur.plex.sessionRevision + 1,
                )
                else -> cur.plex
            }
            val stateWithRules = cur.copy(parent = rules)
            val filteredRecs = filterRecordingsForState(curRecs.ifEmpty { cur.recordings }, stateWithRules)
            val filteredDownloads = curDownloads.filter { canAccessOfflineDownload(it, stateWithRules) }
            val filteredWatchlist = filterVodWatchlistForState(restoredWatchlist, stateWithRules)
            val filteredDispatcharr = dvr.visibleDispatcharrRecordings(stateWithRules)
            val base = cur.copy(
                parent = rules,
                activeSection = if (lockVod && cur.activeSection == NavSection.VOD_LIBRARY) {
                    resolveEnabledSection(NavSection.TV_GUIDE, cur.enabledModules, showOnDemandTab = false)
                } else {
                    cur.activeSection
                },
                selectedBucket = null,
                recordings = filteredRecs,
                vodDownloads = filteredDownloads,
                vodWatchlist = filteredWatchlist,
                sportsReplays = when {
                    lockVod -> emptyList()
                    else -> curReplays.filter {
                        ParentalGate.allowsVodCategory(it.categoryName, effRules) &&
                            ProfileController.allowsVodCategory(it.categoryName, cur.activeProfile)
                    }
                },
                iptvVod = filteredIptvVod,
                jellyfin = nextJellyfin,
                plex = nextPlex,
                dispatcharrRecordings = filteredDispatcharr,
                epgSearchResults = emptyList(),
                ftsSearchChannelIds = null,
                directorySearchQuery = "",
                guideSearchQuery = "",
                games = emptyList(),
                myTeams = emptyList(),
                showOnboardingOverlay = if (cur.onboardingCompleted) false else cur.showOnboardingOverlay,
                canReturnToMultiView = false,
                pendingOpenRecordingId = null,
            )
            if (effRules.restricted) {
                base.copy(
                    hasLoadedCatalog = false,
                    allEnabledChannels = emptyList(),
                    visibleChannels = emptyList(),
                    buckets = emptyList(),
                    availableCustomGroups = emptyList(),
                    continueWatching = emptyList(),
                    progressByKey = emptyMap(),
                    unifiedContinueWatching = emptyList(),
                    epgByChannelId = emptyMap(),
                    providerEvents = emptyList(),
                    activeScoreAlert = null,
                )
            } else {
                base
            }
        }
        val shouldResyncJellyfinAuth = curSnap.enabledModules.jellyfin && curSnap.jellyfin.isConfigured && !(effRules.restricted && effRules.lockReplays)
        val shouldResyncPlexAuth = curSnap.enabledModules.plex && curSnap.plex.isConfigured && !(effRules.restricted && effRules.lockReplays)
        val resyncSessionGen = jellyfin.jellyfinSessionGen.get()
        val resyncPlexGen = plexController.plexSessionGen.get()
        parentFilterJob = parentScope.launch {
            if (shouldResyncJellyfinAuth) {
                launch(ioDispatcher) {
                    val cfg = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    val curRules = _uiState.value.effectiveParentRules
                    if (cfg.isConfigured &&
                        jellyfin.jellyfinSessionGen.get() == resyncSessionGen &&
                        !(curRules.restricted && curRules.lockReplays)
                    ) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                }
            }
            if (shouldResyncPlexAuth) {
                launch(ioDispatcher) {
                    val pCfg = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                    val curRules = _uiState.value.effectiveParentRules
                    if (pCfg.isConfigured &&
                        plexController.plexSessionGen.get() == resyncPlexGen &&
                        !(curRules.restricted && curRules.lockReplays)
                    ) {
                        plexController.syncPlexArtworkAuth(pCfg)
                    }
                }
            }
            if (catalogProjectionGen.get() != gen || _uiState.value.parent != rules) return@launch
            if (!_uiState.value.enabledModules.iptvLive) {
                val cwItems = rawContinueWatching
                withContext(mainImmediate) {
                    _uiState.update { cur -> projectWatchProgress(cur, cwItems) }
                }
                return@launch
            }
            val cachedRaw = latestRawEnabledChannels.get()
            when {
                cachedRaw.isNotEmpty() -> {
                    projectCatalogOffMain(
                        sources = _uiState.value.sources,
                        rawAllEnabled = cachedRaw,
                        recomputeConnectionBudget = true,
                        rebuildEpgAndSports = true,
                        triggerPostLoadActions = false,
                    )
                }
                curSnap.allEnabledChannels.isNotEmpty() -> {
                    projectCatalogOffMain(
                        sources = curSnap.sources,
                        rawAllEnabled = curSnap.allEnabledChannels,
                        recomputeConnectionBudget = true,
                        rebuildEpgAndSports = true,
                        triggerPostLoadActions = false,
                    )
                }
                else -> reloadCatalogFromDb()
            }
        }
        tvHomeHook.invalidateCache()
        updateScoreAlertPolling()
    }

    fun selectSection(section: NavSection) = selectSection(section, multiViewChannels = null)

    private fun selectSection(section: NavSection, multiViewChannels: List<ChannelEntity>?) {
        if (section != NavSection.RECORDINGS) watchRecordingJob?.cancel()
        val snap = _uiState.value
        val effectiveSection = if (snap.modulesConfigured) {
            resolveEnabledSection(section, snap.enabledModules, showOnDemandTab = snap.showOnDemandTab)
        } else if (section == NavSection.VOD_LIBRARY && !snap.showOnDemandTab) {
            NavSection.TV_GUIDE
        } else {
            section
        }
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_NAV_SECTION, effectiveSection.name)
        val prev = _uiState.value.activeSection
        if (effectiveSection != NavSection.SETTINGS && _uiState.value.lanSetup.isActive) {
            lan.stopLanOnboarding()
        }
        if (prev == NavSection.MULTI_VIEW && effectiveSection != NavSection.MULTI_VIEW) {
            releaseMultiViewSlotsOnly()
        }
        if (prev != effectiveSection) {
            stopGuidePreview()
        }
        _uiState.update {
            it.copy(
                activeSection = effectiveSection,
                pendingDirectoryFocusRestore = false,
                pendingContentFocusRestore = false,
            )
        }
        if (effectiveSection == NavSection.MULTI_VIEW) {
            val requested = multiViewChannels ?: _uiState.value.multiView.tileChannels
            if (requested.isNotEmpty()) assignMultiViewChannels(requested)
        }
        if (effectiveSection == NavSection.VOD_LIBRARY) {
            ensureOnDemandTabLoaded()
        }
        if (effectiveSection == NavSection.SPORTS) {
            refreshSportsData(force = false)
            startLiveSportsTicker()
        } else {
            sports.stopLiveTicker()
        }
    }

    fun selectSportsSubTab(tab: SportsSubTab) {
        _uiState.update { it.copy(activeSportsTab = tab) }
        if (tab == SportsSubTab.GAME_HUB || tab == SportsSubTab.MY_TEAMS) {
            refreshSportsData(force = false)
        }
    }

    fun selectBucket(bucket: String?) {
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_SELECTED_BUCKET, bucket)
        _uiState.update { it.copy(selectedBucket = bucket) }
    }

    fun setTvGuideGridMode(gridMode: Boolean) {
        prefs.edit { putBoolean("tv_guide_grid_mode", gridMode) }
        _uiState.update { it.copy(tvGuideGridMode = gridMode) }
    }

    fun refreshGuideHealth() {
        if (!_uiState.value.enabledModules.iptvLive) return
        guideHealthJob?.cancel()
        guideHealthJob = parentScope.launch(ioDispatcher) {
            val snapshot = runSuspendCatching { sync.readGuideHealthSnapshot() }.getOrDefault(emptyMap())
            val st = _uiState.value
            val enabledSources = st.sources.filter { it.enabled }
            val extraSources = runSuspendCatching { db.extraEpgSourceDao().getAll() }.getOrDefault(st.extraEpgSources)
            val totalPrograms = (enabledSources.sumOf { it.lastSyncEpgCount.coerceAtLeast(0) } +
                extraSources.filter { it.enabled }.sumOf { it.programCount.coerceAtLeast(0) })
                .coerceAtLeast(snapshot.values.sumOf { it.programsKept.coerceAtLeast(0) })
            val summary = com.dialbird.app.data.ingest.GuideHealthPolicy.evaluate(
                enabledSources = enabledSources,
                entriesBySourceId = snapshot,
                extraEpgSources = extraSources,
                totalVisibleChannels = st.visibleChannels.size,
                totalGuidePrograms = totalPrograms,
                isSyncing = st.isSyncing,
            )
            withContext(mainImmediate) {
                _uiState.update { it.copy(guideHealth = summary, guideHealthBySource = snapshot) }
            }
        }
    }

    fun setTvGuideFavoritesOnly(favOnly: Boolean) {
        _uiState.update { it.copy(tvGuideFavoritesOnly = favOnly) }
    }

    fun setTvGuideReplaysOnly(replaysOnly: Boolean) {
        _uiState.update {
            it.copy(
                tvGuideReplaysOnly = replaysOnly,
                replayWindowProgramsByChannelId = if (!replaysOnly) emptyMap() else it.replayWindowProgramsByChannelId,
            )
        }
        if (replaysOnly) {
            loadReplayWindowProgramsAsync()
        } else {
            replayGuideLoadJob?.cancel()
        }
    }

    private fun loadReplayWindowProgramsAsync() {
        replayGuideLoadJob?.cancel()
        replayGuideLoadJob = parentScope.launch(ioDispatcher) {
            val st = _uiState.value
            val catchupChannels = st.visibleChannels.filter { it.hasCatchup }
            if (catchupChannels.isEmpty()) {
                withContext(mainImmediate) {
                    _uiState.update { it.copy(replayWindowProgramsByChannelId = emptyMap()) }
                }
                return@launch
            }
            val nowSec = storePlatform.currentTimeMs() / 1000L
            val maxDays = catchupChannels.maxOfOrNull { it.catchupDays.coerceIn(1, 14) } ?: 7
            val winStart = nowSec - (maxDays * 86_400L) - 3600L
            val winEnd = nowSec + 1800L
            val loaded = queryChannelPrograms(catchupChannels, winStart, winEnd)
            ensureActive()
            withContext(mainImmediate) {
                if (_uiState.value.tvGuideReplaysOnly) {
                    _uiState.update { it.copy(replayWindowProgramsByChannelId = loaded) }
                }
            }
        }
    }

    fun canOfferSoftwareDecodingForCurrentError(): Boolean {
        val st = _uiState.value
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
        val st = _uiState.value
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

    private fun buildFtsPrefixQuery(raw: String): String? {
        if (raw.length < 2 || raw.any {
                it in charArrayOf('"', '*', '(', ')', '-', '+', '^', ':', '{', '}', '[', ']', '~') ||
                    it.code < 0x20 || it.code == 0x7F
            }
        ) {
            return null
        }
        val terms = FtsQuerySanitizer.sanitize(raw)?.split(" AND ") ?: return null
        if (terms.isEmpty() || terms.any { it.length < 2 }) return null
        return terms.joinToString(" AND ") { "$it*" }
    }

    private fun matchesQueryTerm(candidate: String?, rawTrimmed: String, normTrimmed: String): Boolean {
        if (candidate.isNullOrEmpty()) return false
        if (candidate.contains(rawTrimmed, ignoreCase = true)) return true
        if (normTrimmed.isEmpty()) return false
        return SmartChannelMapper.normalizeProviderText(candidate).uppercase().contains(normTrimmed)
    }

    private fun matchesDirectoryToken(
        ch: ChannelEntity,
        pref: ChannelPrefEntity?,
        token: String,
        normToken: String,
    ): Boolean {
        if (ch.title.contains(token, ignoreCase = true) ||
            ch.tvgName.contains(token, ignoreCase = true) ||
            ch.callSign.contains(token, ignoreCase = true) ||
            ch.network.contains(token, ignoreCase = true) ||
            ch.bucket.contains(token, ignoreCase = true) ||
            ch.rawGroup.contains(token, ignoreCase = true) ||
            ch.channelNumber?.toString()?.contains(token, ignoreCase = true) == true ||
            pref?.customTitle?.contains(token, ignoreCase = true) == true ||
            pref?.customGroup?.contains(token, ignoreCase = true) == true
        ) {
            return true
        }
        if (normToken.isEmpty()) return false
        if (ch.normBlob.contains(normToken, ignoreCase = true)) return true
        return matchesQueryTerm(pref?.customTitle, token, normToken) ||
            matchesQueryTerm(pref?.customGroup, token, normToken)
    }

    private fun matchesDirectoryQuery(
        ch: ChannelEntity,
        pref: ChannelPrefEntity?,
        trimmed: String,
        normTrimmed: String,
        rawTokens: List<String>,
        normTokens: List<String>,
    ): Boolean {
        if (ch.channelNumber?.toString() == trimmed) return true
        if (rawTokens.isEmpty()) {
            return matchesDirectoryToken(ch, pref, trimmed, normTrimmed)
        }
        return rawTokens.indices.all { idx ->
            val rawTok = rawTokens[idx]
            val normTok = normTokens.getOrElse(idx) { "" }
            matchesDirectoryToken(ch, pref, rawTok, normTok)
        }
    }

    fun setDirectorySearchQuery(q: String) {
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_DIRECTORY_SEARCH, q)
        searchJob?.cancel()
        _uiState.update {
            it.copy(directorySearchQuery = q, ftsSearchChannelIds = null, epgSearchResults = emptyList())
        }
        val trimmed = q.trim()
        if (trimmed.isBlank()) return
        searchJob = parentScope.launch(ioDispatcher) {
            delay(180L)
            ensureActive()
            val stSnap = _uiState.value
            val chPrefs = stSnap.channelPrefs
            val safeChPrefs = sanitizeChannelPrefsForParental(chPrefs, stSnap.effectiveParentRules)
            val visibleIds = stSnap.visibleChannels.mapTo(HashSet()) { it.channelId }
            val ftsExpr = buildFtsPrefixQuery(trimmed)
            val ftsHits = if (ftsExpr != null) {
                runSuspendCatching { db.channelDao().searchAllVisibleFtsIds(ftsExpr, visibleIds) }.getOrNull()
            } else null
            ensureActive()
            val normTrimmed = SmartChannelMapper.normalizeProviderText(trimmed).uppercase()
            val rawTokens = trimmed.split(searchTokenSplitRe).map { it.trim() }.filter { it.isNotEmpty() }
            val normTokens = rawTokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
            val directAndPrefHits = HashSet<String>()
            for ((chId, pref) in safeChPrefs) {
                if (chId !in visibleIds) continue
                if (rawTokens.size <= 1) {
                    if (matchesQueryTerm(pref.customTitle, trimmed, normTrimmed) || matchesQueryTerm(pref.customGroup, trimmed, normTrimmed)) {
                        directAndPrefHits.add(chId)
                    }
                }
            }
            for (ch in stSnap.visibleChannels) {
                val pref = safeChPrefs[ch.channelId]
                if (matchesDirectoryQuery(ch, pref, trimmed, normTrimmed, rawTokens, normTokens)) {
                    directAndPrefHits.add(ch.channelId)
                }
            }
            val likeHits = if (directAndPrefHits.isEmpty() && ftsHits.isNullOrEmpty()) {
                runSuspendCatching { db.channelDao().searchChannelsLike(trimmed, limit = 250).map { it.channelId }.toSet() }.getOrDefault(emptySet())
            } else emptySet()
            ensureActive()
            val mergedHits: Set<String> = directAndPrefHits + ftsHits.orEmpty() + likeHits

            val epgMatched = collectEligibleGuideMatches(stSnap, trimmed, includeCatchupDays = 0, limit = 30)

            ensureActive()
            _uiState.update { current ->
                if (current.directorySearchQuery == q) {
                    current.copy(ftsSearchChannelIds = mergedHits, epgSearchResults = epgMatched)
                } else current
            }
        }
    }

    private fun buildChannelByTvgIndex(
        channels: List<ChannelEntity>,
        safeChPrefs: Map<String, ChannelPrefEntity>,
    ): Map<String, List<ChannelEntity>> {
        val chByTvg = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in channels) {
            val customTvg = safeChPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase().orEmpty()
            val effTvg = customTvg.ifEmpty { ch.tvgIdLower }
            if (effTvg.isNotEmpty()) chByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
        }
        return chByTvg
    }

    val savedGuideSearches = SavedGuideSearches(prefs) { _uiState.value }

    suspend fun runSavedGuideSearch(owner: String, search: SavedGuideSearch, limit: Int = 150): List<EpgSearchResult> =
        withContext(ioDispatcher) {
            val state = _uiState.value
            if (state.activeProfile.id != owner || !savedGuideSearches.allowed(owner) || !search.valid()) {
                return@withContext emptyList()
            }
            val zone = localeHost.displayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
            val filter = GuideProgramFilter(
                search, zone, state,
                localAllowed = ::canAccessRecording,
                serverAllowed = ::canAccessDispatcharrRecording,
            )
            val hits = collectEligibleGuideMatches(state, search.query.trim(), 7, limit.coerceIn(1, 150), filter)
            val current = _uiState.value
            if (!savedGuideSearches.allowed(owner) || current.activeProfile != state.activeProfile ||
                current.effectiveParentRules != state.effectiveParentRules || current.visibleChannels != state.visibleChannels
            ) emptyList() else hits
        }

    @Throws(Exception::class)
    suspend fun searchGuidePrograms(
        query: String,
        includeCatchupDays: Int = 7,
        limit: Int = 150,
    ): List<EpgSearchResult> = withContext(ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        collectEligibleGuideMatches(_uiState.value, trimmed, includeCatchupDays, limit.coerceIn(1, 150))
    }

    suspend fun searchGuideChannels(query: String, limit: Int = 80): List<ChannelEntity> = withContext(ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val state = _uiState.value
        val safePrefs = sanitizeChannelPrefsForParental(state.channelPrefs, state.effectiveParentRules)
        val normalized = SmartChannelMapper.normalizeProviderText(trimmed).uppercase()
        val tokens = trimmed.split(searchTokenSplitRe).filter { it.isNotBlank() }
        val normalizedTokens = tokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
        state.visibleChannels.mapNotNull { channel ->
            val pref = safePrefs[channel.channelId]
            if (!matchesDirectoryQuery(channel, pref, trimmed, normalized, tokens, normalizedTokens)) {
                return@mapNotNull null
            }
            val title = pref?.customTitle?.takeIf { it.isNotBlank() } ?: channel.title
            val rank = when {
                channel.channelNumber?.toString() == trimmed -> 0
                title.equals(trimmed, ignoreCase = true) || channel.callSign.equals(trimmed, ignoreCase = true) -> 1
                channel.callSign.startsWith(trimmed, ignoreCase = true) -> 2
                title.startsWith(trimmed, ignoreCase = true) || channel.tvgName.startsWith(trimmed, ignoreCase = true) -> 3
                matchesQueryTerm(title, trimmed, normalized) ||
                    matchesQueryTerm(channel.tvgName, trimmed, normalized) -> 4
                else -> 5
            }
            Triple(rank, title, channel)
        }.sortedWith(
            compareBy({ it.first }, { it.second.lowercase() }, { it.third.channelId }),
        ).take(limit.coerceIn(1, 150)).map { it.third }
    }

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> {
        val st = _uiState.value
        if (st.isMutationRestricted || st.effectiveParentRules.restricted) return emptyList()
        return withContext(ioDispatcher) {
            runSuspendCatching {
                db.epgProgramDao().searchDistinctEpgChannels(query.trim(), limit.coerceIn(1, 200))
            }.getOrDefault(emptyList())
        }
    }

    private suspend fun collectEligibleGuideMatches(
        state: MainUiState,
        query: String,
        includeCatchupDays: Int,
        limit: Int,
        savedFilter: GuideProgramFilter? = null,
    ): List<EpgSearchResult> {
        val nowSec = storePlatform.currentTimeMs() / 1000L
        val allSources = state.sources.associateBy { it.id }
        val enabledSources = allSources.filterValues { it.enabled }
        val channelPrefs = state.channelPrefs
        val safePrefs = sanitizeChannelPrefsForParental(channelPrefs, state.effectiveParentRules)
        val channelsByTvg = buildChannelByTvgIndex(state.visibleChannels, safePrefs)
        if (channelsByTvg.isEmpty()) return emptyList()
        val sourceOffset = enabledSources.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val channelOffset = (channelPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0) +
            (state.visibleChannels.maxOfOrNull { abs(it.tvgShiftMinutes) } ?: 0)
        val offsetPaddingSec = ((sourceOffset + channelOffset).coerceAtMost(24 * 60)) * 60L
        val lockReplays = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        val catchupDays = if (lockReplays) 0 else includeCatchupDays.coerceIn(0, 14)
        val minDisplayEnd = nowSec - catchupDays * 86_400L
        val minDatabaseEnd = minDisplayEnd - offsetPaddingSec
        val epgDao = db.epgProgramDao()
        val availablePairs = runSuspendCatching {
            epgDao.getAvailableTvgSourcePairs(channelsByTvg.keys.toList(), minDatabaseEnd)
        }.getOrDefault(emptyList())
        val winnerByChannel = GuideSummaryCache.resolveWinningSourceByChannel(
            channels = state.visibleChannels,
            availableTvgSources = availablePairs,
            channelPrefs = safePrefs,
            sourcesById = allSources,
        )
        val selectedChannels = linkedMapOf<String, MutableMap<String, MutableList<ChannelEntity>>>()
        for ((tvgId, channels) in channelsByTvg) {
            for (channel in channels) {
                val sourceId = winnerByChannel[channel.channelId] ?: continue
                val tvgs = selectedChannels.getOrPut(sourceId) { linkedMapOf() }
                tvgs.getOrPut(tvgId) { mutableListOf() }.add(channel)
            }
        }
        val order = compareBy<EpgSearchResult>(
            {
                when {
                    nowSec in it.program.startEpochSec until it.program.endEpochSec -> 0
                    it.program.startEpochSec >= nowSec -> 1
                    else -> 2
                }
            },
            { if (it.program.endEpochSec <= nowSec) -it.program.startEpochSec else it.program.startEpochSec },
            { it.channel.channelId },
            { it.program.id },
        )
        suspend fun collect(ftsQuery: String?): List<EpgSearchResult> {
            var best: List<EpgSearchResult> = emptyList()
            val pageSize = 512
            for ((sourceId, tvgs) in selectedChannels) {
                val channelOptions = tvgs.mapValues { (_, channels) -> channels.sortedBy { it.sourceId != sourceId } }
                for (tvgsChunk in channelOptions.keys.chunked(900)) {
                    var afterId = Long.MIN_VALUE
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val page = runSuspendCatching {
                            if (ftsQuery != null) {
                                epgDao.searchWinningProgramsFtsPage(ftsQuery, sourceId, tvgsChunk, minDatabaseEnd, afterId, pageSize)
                            } else {
                                epgDao.searchWinningProgramsLikePage(query, sourceId, tvgsChunk, minDatabaseEnd, afterId, pageSize)
                            }
                        }.getOrDefault(emptyList())
                        val matches = page.mapNotNull { rawProgram ->
                            channelOptions[rawProgram.tvgIdLower].orEmpty().firstNotNullOfOrNull { channel ->
                                val sourceShift = enabledSources[sourceId]?.epgOffsetMinutes ?: 0
                                val channelShift = (channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes
                                val display = rawProgram.withDisplayOffset(sourceShift + channelShift)
                                val eligible = display.endEpochSec > nowSec ||
                                    (catchupDays > 0 && display.endEpochSec >= minDisplayEnd &&
                                        StreamUrlResolver.isCatchupAvailable(channel, display, nowSec))
                                if (eligible && savedFilter?.accepts(channel, display) != false) EpgSearchResult(channel, display) else null
                            }
                        }
                        if (matches.isNotEmpty()) {
                            best = (best + matches).sortedWith(order)
                                .distinctBy { savedFilter?.airingKey(it) ?: (it.channel.channelId to it.program.startEpochSec) }
                                .take(limit)
                        }
                        if (page.size < pageSize) break
                        afterId = page.last().id
                    }
                }
            }
            return best
        }

        val fts = buildFtsPrefixQuery(query)?.let(FtsQuerySanitizer::sanitize)
        if (fts != null) {
            val matches = collect(fts)
            if (matches.isNotEmpty()) return matches
        }
        return collect(ftsQuery = null)
    }

    fun setDirectoryFavoritesOnly(favOnly: Boolean) {
        _uiState.update { it.copy(directoryFavoritesOnly = favOnly) }
    }

    fun setShowUnhealthyFeeds(show: Boolean) {
        prefs.edit { putBoolean("show_unhealthy_feeds", show) }
        _uiState.update { it.copy(showUnhealthyFeeds = show) }
    }

    fun selectLeague(leagueKey: String) = sports.selectLeague(leagueKey)
    fun selectSubfilter(subfilter: String) = sports.selectSubfilter(subfilter)

    fun toggleFavorite(channelId: String, channelTitle: String = "") {
        if (!allowsChannelIdWithPrefs(channelId)) return
        val profileId = _uiState.value.activeProfile.id
        parentScope.launch(ioDispatcher) {
            val removedExisting = db.runInWriteTransaction {
                val all = db.favoriteDao().getAll(profileId)
                val existing = all.firstOrNull { it.channelId == channelId }
                if (existing != null) {
                    db.favoriteDao().deleteById(channelId, profileId)
                    existing
                } else {
                    val nextSortOrder = (all.maxOfOrNull { it.sortOrder } ?: -1) + 1
                    db.favoriteDao().upsert(
                        FavoriteChannelEntity(
                            profileId = profileId,
                            channelId = channelId,
                            addedEpochSec = storePlatform.currentTimeMs() / 1000L,
                            sortOrder = nextSortOrder,
                        )
                    )
                    null
                }
            }
            userSync.recordFavoriteChange(profileId, channelId, deleted = removedExisting != null)
            if (channelTitle.isNotEmpty()) {
                withContext(mainImmediate) {
                    if (removedExisting != null) {
                        showToast(
                            str(VmStringKey.ERR_FAV_REMOVED, channelTitle),
                            action = ToastAction(str(VmStringKey.COMMON_UNDO)) {
                                if (!allowsChannelIdWithPrefs(channelId)) return@ToastAction
                                parentScope.launch(ioDispatcher) {
                                    db.favoriteDao().upsert(removedExisting)
                                    userSync.recordFavoriteChange(profileId, channelId, deleted = false)
                                }
                                showToast(str(VmStringKey.ERR_FAV_RESTORED, channelTitle))
                            },
                        )
                    } else {
                        showToast(str(VmStringKey.ERR_FAV_ADDED, channelTitle))
                    }
                }
            }
        }
    }

    fun moveFavoriteOrder(channelId: String, delta: Int) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        val profileId = _uiState.value.activeProfile.id
        val visibleIds = _uiState.value.visibleChannels.mapTo(HashSet()) { it.channelId }
        parentScope.launch(ioDispatcher) {
            var changed = false
            db.runInWriteTransaction {
                val all = db.favoriteDao().getAll(profileId)
                val visibleFavs = all.filter { it.channelId in visibleIds }.toMutableList()
                val hiddenFavs = all.filterNot { it.channelId in visibleIds }
                val idx = visibleFavs.indexOfFirst { it.channelId == channelId }
                val targetIdx = idx + delta
                if (idx < 0 || targetIdx !in visibleFavs.indices) return@runInWriteTransaction
                val item = visibleFavs.removeAt(idx)
                visibleFavs.add(targetIdx, item)
                val renumbered = (visibleFavs + hiddenFavs).mapIndexed { i, fav -> fav.copy(sortOrder = i) }
                db.favoriteDao().upsertAll(renumbered)
                changed = true
            }
            if (changed) {
                userSync.recordFavoriteChange(profileId, channelId, deleted = false)
            }
        }
    }

    fun toggleGroupHidden(groupKey: String) {
        if (_uiState.value.isMutationRestricted) return
        parentScope.launch(ioDispatcher) {
            val existing = db.groupPrefDao().getAll().firstOrNull { it.groupKey == groupKey }
            val nextHidden = !(existing?.hidden ?: false)
            db.groupPrefDao().upsert(
                GroupPrefEntity(
                    groupKey = groupKey,
                    hidden = nextHidden,
                    sortOrder = existing?.sortOrder ?: 0,
                )
            )
            userSync.recordGroupPrefUpdated(groupKey)
            if (nextHidden && _uiState.value.selectedBucket == groupKey) {
                _uiState.update { it.copy(selectedBucket = null) }
            }
        }
    }

    fun moveGroupOrder(groupKey: String, delta: Int) {
        if (_uiState.value.isMutationRestricted) return
        parentScope.launch(ioDispatcher) {
            val ordered = _uiState.value.buckets.toMutableList()
            val idx = ordered.indexOf(groupKey)
            val targetIdx = idx + delta
            if (idx < 0 || targetIdx !in ordered.indices) return@launch
            val moved = ordered.removeAt(idx)
            ordered.add(targetIdx, moved)
            val existingByKey = db.groupPrefDao().getAll().associateBy { it.groupKey }
            val orderedSet = ordered.toHashSet()
            val updated = ordered.mapIndexed { i, key ->
                val cur = existingByKey[key]
                GroupPrefEntity(groupKey = key, hidden = cur?.hidden ?: false, sortOrder = i)
            } + existingByKey.values.filter { it.groupKey !in orderedSet }.mapIndexed { offset, hiddenPref ->
                hiddenPref.copy(sortOrder = ordered.size + offset)
            }
            db.groupPrefDao().upsertAll(updated)
            updated.forEach { userSync.recordGroupPrefUpdated(it.groupKey) }
        }
    }

    private fun updateChannelPrefAsync(
        channelId: String,
        transform: (ChannelPrefEntity) -> ChannelPrefEntity,
    ) {
        parentScope.launch(ioDispatcher) {
            channelPrefMutex.withLock {
                val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
                db.channelPrefDao().upsert(transform(existing))
                userSync.recordChannelPrefUpdated(channelId)
            }
        }
    }

    fun setChannelHidden(channelId: String, hidden: Boolean, title: String = "") {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        updateChannelPrefAsync(channelId) { it.copy(hidden = hidden) }
        if (title.isNotEmpty()) {
            if (hidden) {
                showToast(
                    str(VmStringKey.ERR_CHANNEL_HID, title),
                    action = ToastAction(str(VmStringKey.COMMON_UNDO)) { setChannelHidden(channelId, hidden = false, title = title) },
                )
            } else {
                showToast(str(VmStringKey.ERR_CHANNEL_RESTORED, title))
            }
        }
    }

    fun setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        updateChannelPrefAsync(channelId) { it.copy(preferredVideoDecoder = mode?.name ?: "AUTO") }
        showToast(str(VmStringKey.ERR_CHANNEL_DECODER_SET, mode?.let { strings.decoderLabel(it) } ?: str(VmStringKey.COMMON_AUTO_GLOBAL)))
    }

    fun setChannelEpgOffset(channelId: String, offsetMinutes: Int) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        val clamped = offsetMinutes.coerceIn(-720, 720)
        updateChannelPrefAsync(channelId) { it.copy(epgOffsetMinutes = clamped) }
        showToast(str(VmStringKey.ERR_CHANNEL_EPG_OFFSET_SET, clamped))
    }

    fun setChannelAudioModeOverride(channelId: String, mode: AudioOutputMode?) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        updateChannelPrefAsync(channelId) { it.copy(preferredAudioMode = mode?.name ?: "AUTO") }
        showToast(str(VmStringKey.ERR_CHANNEL_AUDIO_SET, mode?.let { strings.audioOutputLabel(it) } ?: str(VmStringKey.COMMON_AUTO_GLOBAL)))
    }

    fun setChannelAudioOffsetMs(channelId: String, offsetMs: Int) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        val clamped = offsetMs.coerceIn(-1000, 1000)
        updateChannelPrefAsync(channelId) { it.copy(audioOffsetMs = clamped) }
        val st = _uiState.value
        val activeSlot0 = (st.singlePlayer.isSinglePlayerOpen && st.singlePlayer.activeChannelId == channelId) ||
            (!st.singlePlayer.isSinglePlayerOpen && st.guidePreviewChannelId == channelId)
        if (activeSlot0) {
            val effective = if (clamped != 0) clamped else st.audioSyncOffsetMs
            playbackEngine.updateAudioSyncOffsetMs(effective)
        }
        showToast(if (clamped == 0) str(VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_GLOBAL) else str(VmStringKey.ERR_CHANNEL_AUDIO_OFFSET_MS, clamped))
    }

    fun setChannelCustomEpgTvgId(channelId: String, customTvgId: String) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = customTvgId.trim()
        updateChannelPrefAsync(channelId) { it.copy(customEpgTvgId = clean) }
        showToast(if (clean.isEmpty()) str(VmStringKey.ERR_CHANNEL_EPG_ID_RESET) else str(VmStringKey.ERR_CHANNEL_EPG_ID_ASSIGNED, clean))
    }

    fun resolveDisplayChannelTitle(
        channel: ChannelEntity,
        state: MainUiState = _uiState.value,
    ): String {
        state.channelPrefs[channel.channelId]?.customTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val visibleIdx = visibleIndexFor(state)[channel.channelId]
        if (visibleIdx != null) {
            state.visibleChannels.getOrNull(visibleIdx)?.title?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return if (state.titleOptimizerEnabled) {
            TitleOptimizer.cleanSingle(
                rawTitle = channel.title,
                config = TitleOptimizerConfig(
                    enabled = true,
                    stripCountryPrefixes = state.titleOptimizerStripCountryPrefixes,
                    words = state.titleOptimizerWords,
                ),
            )
        } else {
            channel.title
        }
    }

    fun renameChannel(channelId: String, customTitle: String?) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = customTitle?.trim()?.take(80)?.takeIf { it.isNotEmpty() }
        updateChannelPrefAsync(channelId) { it.copy(customTitle = clean) }
        if (_uiState.value.singlePlayer.isSinglePlayerOpen &&
            _uiState.value.singlePlayer.isLiveStream &&
            _uiState.value.singlePlayer.activeChannelId == channelId
        ) {
            val st = _uiState.value
            val rawCh = rawEnabledChannelsById[channelId]
                ?: st.allEnabledChannels.firstOrNull { it.channelId == channelId }
            val fallbackTitle = if (rawCh != null && st.titleOptimizerEnabled) {
                TitleOptimizer.cleanSingle(
                    rawTitle = rawCh.title,
                    config = TitleOptimizerConfig(
                        enabled = true,
                        stripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
                        words = st.titleOptimizerWords,
                    ),
                )
            } else {
                rawCh?.title.orEmpty()
            }
            _uiState.update { cur ->
                cur.copy(singlePlayer = cur.singlePlayer.copy(title = clean ?: fallbackTitle))
            }
        }
        showToast(if (clean == null) str(VmStringKey.ERR_CHANNEL_NAME_RESET) else str(VmStringKey.ERR_CHANNEL_RENAMED, clean))
    }

    fun assignChannelCustomGroup(channelId: String, customGroup: String?) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = customGroup?.trim()?.take(60)?.takeIf { it.isNotEmpty() }
        if (clean != null && _uiState.value.effectiveParentRules.restricted && clean in _uiState.value.effectiveParentRules.groups) return
        updateChannelPrefAsync(channelId) { it.copy(customGroup = clean) }
        showToast(if (clean == null) str(VmStringKey.ERR_CHANNEL_GROUP_RESET) else str(VmStringKey.ERR_CHANNEL_GROUP_ASSIGNED, clean))
    }

    fun editChannelGrouping(profileId: String, edit: ChannelGrouping.Edit) {
        if (!requireUnlockedMutation()) return
        parentScope.launch {
            channelGroupingMutex.withLock {
                val state = _uiState.value
                if (state.activeProfile.id != profileId || state.channelGroupingProfileId != profileId ||
                    state.isMutationRestricted || state.isProfileSelectionRequired ||
                    !state.enabledModules.iptvLive || latestRawEnabledChannels.get().isEmpty()
                ) return@withLock
                val changed = state.channelGrouping.edited(
                    edit, enabledChannelsById, ChannelGrouping.eligibleSources(state.sources),
                ) ?: return@withLock
                val saved = withContext(ioDispatcher) {
                    val latest = _uiState.value
                    if (latest.activeProfile.id != profileId || latest.isMutationRestricted ||
                        ChannelGrouping.read(prefs, profileId) != state.channelGrouping
                    ) return@withContext false
                    try {
                        changed.save(prefs, profileId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }
                val current = _uiState.value
                if (current.activeProfile.id != profileId) return@withLock
                if (!saved) {
                    showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                    return@withLock
                }
                projectCatalogOffMain(
                    sources = current.sources,
                    rawAllEnabled = latestRawEnabledChannels.get(),
                    rebuildEpgAndSports = true,
                )
            }
        }
    }

    fun setChannelBackupChannelId(channelId: String, backupChannelId: String?) {
        if (_uiState.value.isMutationRestricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId }
        if (clean != null && !allowsChannelIdWithPrefs(clean)) return
        updateChannelPrefAsync(channelId) { it.copy(backupChannelId = clean) }
        if (clean == null) {
            showToast(str(VmStringKey.GUIDE_CTX_BACKUP_CLEARED))
        } else {
            val backupTitle = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == clean }?.title ?: clean
            showToast(str(VmStringKey.GUIDE_CTX_BACKUP_SAVED, backupTitle))
        }
    }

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

    fun moveChannelOrder(channelId: String, delta: Int) {
        if (_uiState.value.isMutationRestricted) return
        val visible = _uiState.value.visibleChannels
        val target = visible.firstOrNull { it.channelId == channelId } ?: return
        val inBucket = visible.filter { it.bucket == target.bucket }.toMutableList()
        val idx = inBucket.indexOfFirst { it.channelId == channelId }
        val targetIdx = idx + delta
        if (idx < 0 || targetIdx !in inBucket.indices) return
        val moved = inBucket.removeAt(idx)
        inBucket.add(targetIdx, moved)
        parentScope.launch(ioDispatcher) {
            channelPrefMutex.withLock {
                val existingById = db.channelPrefDao().getAll().associateBy { it.channelId }
                val maxExistingOrderedIdx = inBucket.indexOfLast {
                    (existingById[it.channelId]?.customSortOrder ?: 0) != 0
                }
                val writeLimit = maxOf(idx, targetIdx, maxExistingOrderedIdx).coerceAtMost(inBucket.lastIndex)
                val updated = ArrayList<ChannelPrefEntity>(writeLimit + 1)
                for (i in 0..writeLimit) {
                    val ch = inBucket[i]
                    val cur = existingById[ch.channelId] ?: ChannelPrefEntity(channelId = ch.channelId)
                    val nextOrder = i + 1
                    if (cur.customSortOrder != nextOrder) {
                        updated.add(cur.copy(customSortOrder = nextOrder))
                    }
                }
                if (updated.isNotEmpty()) {
                    db.channelPrefDao().upsertAll(updated)
                    updated.forEach { userSync.recordChannelPrefUpdated(it.channelId) }
                }
            }
        }
    }

    fun addExtraEpgSource(name: String, url: String): String? = sync.addExtraEpgSource(name, url)
    fun toggleExtraEpgSource(id: String) = sync.toggleExtraEpgSource(id)
    fun deleteExtraEpgSource(id: String) = sync.deleteExtraEpgSource(id)
    fun syncExtraEpgSourcesNow() = sync.syncExtraEpgSourcesNow()
    fun syncEpgOnlyNow() = sync.syncEpgOnlyNow()
    private suspend fun syncExtraEpgSourcesLocked(sources: List<ExtraEpgSourceEntity>): String? =
        sync.syncExtraEpgSourcesLocked(sources)
    fun toggleMyTeamEnabled(teamKey: String, enabled: Boolean) = sports.toggleMyTeamEnabled(teamKey, enabled)
    fun setSourceCatchupOffsetMinutes(sourceId: String, offsetMinutes: Int) =
        sync.setSourceCatchupOffsetMinutes(sourceId, offsetMinutes)
    fun syncAllSources() = sync.syncAllSources()
    fun syncSingleSource(sourceId: String) = sync.syncSingleSource(sourceId)
    private suspend fun persistSource(rawSource: PlaylistSourceEntity, secrets: SourceSecrets) =
        sync.persistSource(rawSource, secrets)
    fun saveSourceAndSync(source: PlaylistSourceEntity, secrets: SourceSecrets, onSaved: (Boolean) -> Unit = {}) =
        sync.saveSourceAndSync(source, secrets, onSaved)
    fun deleteSource(sourceId: String) = sync.deleteSource(sourceId)
    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) = sync.toggleSourceEnabled(source, enabled)

    private fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
        castBridge.stopCastPlaybackIfMatches(predicate)
    private fun updateScoreAlertPolling() = sports.updateScoreAlertPolling()
    fun setScoreAlertsEnabled(enabled: Boolean) = sports.setScoreAlertsEnabled(enabled)
    fun setScoreAlertsSpoilerSafe(spoilerSafe: Boolean) = sports.setScoreAlertsSpoilerSafe(spoilerSafe)
    fun dismissScoreAlert() = sports.dismissScoreAlert()
    private fun setSportsForeground(foreground: Boolean) = sports.setSportsForeground(foreground)
    private fun startLiveSportsTicker() = sports.startLiveSportsTicker()
    fun refreshSportsData(force: Boolean = false) = sports.refreshSportsData(force)
    private fun recomputeMatchedSports() = sports.recomputeMatchedSports()

    // ==================== PREVIEW-IN-GUIDE & SINGLE PLAYER ====================

    private inline fun <T> withPlaybackSecrets(
        sourceId: String,
        preparingSinglePlayer: Boolean = false,
        resolve: (SourceSecrets) -> T,
    ): T? {
        return try {
            resolve(secretStore.getSecrets(sourceId))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            parentScope.launch(mainImmediate) {
                val message = str(VmStringKey.ERR_SOURCE_CANNOT_READ)
                val state = _uiState.value
                if (preparingSinglePlayer && state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeSourceId == sourceId) {
                    playbackEngine.releaseSlot(0)
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = message,
                                errorCode = PlaybackErrorCode.UNAVAILABLE,
                            )
                        )
                    }
                }
                showToast(message)
            }
            null
        }
    }

    private fun MainUiState.quotaFor(id: String) =
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

    fun recordingWillInterruptViewing(channel: ChannelEntity): Boolean =
        com.dialbird.app.recording.StreamCapacity.device.willInterruptViewing(_uiState.value.quotaFor(channel.sourceId))

    fun liveRequest(channel: ChannelEntity, backup: Boolean = false, preparingSinglePlayer: Boolean = false): ResolvedPlaybackRequest? =
        liveRequestAtDnsIndex(channel, backupDnsIndex = if (backup) 1 else 0, preparingSinglePlayer = preparingSinglePlayer)

    private fun orderedDnsIndices(candidateCount: Int, preferredDnsIndex: Int): List<Int> {
        if (candidateCount <= 1) return listOf(0)
        val start = preferredDnsIndex.coerceIn(0, candidateCount - 1)
        return buildList(candidateCount) {
            add(start)
            for (idx in 0 until candidateCount) {
                if (idx != start) add(idx)
            }
        }
    }

    fun liveRequestCandidates(
        channel: ChannelEntity,
        preferredDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): List<ResolvedPlaybackRequest> {
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } || !allowsChannelWithPrefs(channel)) {
            return emptyList()
        }
        return withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            val source = state.sources.firstOrNull { it.id == channel.sourceId }
            val quota = state.quotaFor(channel.sourceId)
            val preferredEngine = resolveChannelPreferredEngine(channel.channelId, state)
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
                val req = StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                    channel,
                    source,
                    secrets,
                    state.defaultUserAgent,
                    dnsIdx,
                )
                if (req.url.isBlank() || !seenUrls.add(req.url)) null
                else req.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    fun liveRequestAtDnsIndex(
        channel: ChannelEntity,
        backupDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? =
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } || !allowsChannelWithPrefs(channel)) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                channel,
                state.sources.firstOrNull { it.id == channel.sourceId },
                secrets,
                state.defaultUserAgent,
                backupDnsIndex,
            ).copy(
                quota = state.quotaFor(channel.sourceId),
                preferredEngine = resolveChannelPreferredEngine(channel.channelId, state),
            )
        }

    private fun archiveRequest(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        backup: Boolean = false,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? = archiveRequestAtDnsIndex(
        channel = channel,
        program = program,
        backupDnsIndex = if (backup) 1 else 0,
        preparingSinglePlayer = preparingSinglePlayer,
    )

    private fun archiveRequestAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        backupDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? =
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            !allowsChannelWithPrefs(channel) ||
            _uiState.value.effectiveParentRules.run { restricted && lockReplays }
        ) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            val source = state.sources.firstOrNull { it.id == channel.sourceId }
            val catchupOffsetMin = state.sourceCatchupOffsets[channel.sourceId] ?: 0
            val activeCatchup = (activeTarget as? ActivePlaybackTarget.CatchupProgram)
                ?.takeIf { it.isManualArchive && it.channel.channelId == channel.channelId && it.program.id == program.id }
            val resolved = if (activeCatchup != null || (program.id == 0L && program.tvgIdLower == "__manual_archive__")) {
                val startSec = activeCatchup?.manualStartEpochSec?.takeIf { it > 0L } ?: program.providerStartEpochSec()
                val durationMin = activeCatchup?.manualDurationMinutes?.takeIf { it > 0 }
                    ?: (((program.endEpochSec - program.startEpochSec).coerceAtLeast(60L) / 60L).toInt().coerceIn(1, 720))
                StreamUrlResolver.resolveManualArchivePlaybackAtDnsIndex(
                    channel = channel,
                    source = source,
                    secrets = secrets,
                    startEpochSec = startSec,
                    durationMinutes = durationMin,
                    globalDefaultUserAgent = state.defaultUserAgent,
                    nowEpochSec = storePlatform.currentTimeMs() / 1000L,
                    backupDnsIndex = backupDnsIndex,
                    catchupOffsetMinutes = catchupOffsetMin,
                )
            } else {
                resolveCatchupWithSyntheticFallbackAtDnsIndex(
                    channel = channel,
                    program = program,
                    source = source,
                    secrets = secrets,
                    nowEpochSec = storePlatform.currentTimeMs() / 1000L,
                    backupDnsIndex = backupDnsIndex,
                    catchupOffsetMinutes = catchupOffsetMin,
                )
            }
            resolved?.copy(
                quota = state.quotaFor(channel.sourceId),
                preferredEngine = resolveChannelPreferredEngine(channel.channelId, state),
            )
        }

    private fun replayRequest(
        replay: SportsReplayEntity,
        backup: Boolean = false,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? = replayRequestAtDnsIndex(
        replay = replay,
        backupDnsIndex = if (backup) 1 else 0,
        preparingSinglePlayer = preparingSinglePlayer,
    )

    private fun replayRequestAtDnsIndex(
        replay: SportsReplayEntity,
        backupDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): ResolvedPlaybackRequest? =
        if (_uiState.value.effectiveParentRules.run { restricted && lockReplays } ||
            !ParentalGate.allowsVodCategory(replay.categoryName, _uiState.value.effectiveParentRules) ||
            !ProfileController.allowsVodCategory(replay.categoryName, _uiState.value.activeProfile) ||
            _uiState.value.sources.none { it.id == replay.sourceId && it.enabled && it.includeSportsReplayVod } ||
            !SportsReplayFilter.isReplayItem(replay.categoryName, replay.title)
        ) null else withPlaybackSecrets(replay.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            StreamUrlResolver.resolveSportsReplayPlaybackAtDnsIndex(
                replay,
                state.sources.firstOrNull { it.id == replay.sourceId },
                secrets,
                state.defaultUserAgent,
                backupDnsIndex,
            ).copy(
                quota = state.quotaFor(replay.sourceId),
                preferredEngine = resolveChannelPreferredEngine(replay.replayId, state),
            )
        }

    private fun canRunGuidePreview(st: MainUiState): Boolean =
        isHostForeground &&
            !savedRecordingOpen &&
            // D-17 / AND-2: no live preview (audio, provider connection) behind the profile picker.
            !st.isProfileSelectionRequired &&
            !st.isProfilePickerVisible &&
            st.enabledModules.iptvLive &&
            !st.showOnboardingOverlay &&
            st.activeSection.supportsLiveChannelPreview &&
            !st.singlePlayer.isSinglePlayerOpen &&
            st.previewInGuide &&
            !st.cast.isConnectingOrConnected

    fun previewChannelInGuide(channel: ChannelEntity) {
        if (!canRunGuidePreview(_uiState.value)) return
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(channel) || !allowsChannelWithPrefs(rawChannel)) return
        val st = _uiState.value
        if (st.guidePreviewChannelId == rawChannel.channelId && slotState0()?.channelId == rawChannel.channelId) {
            return
        }
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            guidePreviewJob = parentScope.launch {
                val hydrated = withContext(ioDispatcher) { db.channelDao().getById(targetId) } ?: return@launch
                val cur = _uiState.value
                if (!canRunGuidePreview(cur)) return@launch
                if (!allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs, cur.activeProfile)) return@launch
                startGuidePreviewPlayback(hydrated)
            }
            return
        }
        startGuidePreviewPlayback(rawChannel)
    }

    private fun startGuidePreviewPlayback(channel: ChannelEntity) {
        val stNow = _uiState.value
        if (!canRunGuidePreview(stNow) ||
            !allowsChannelWithPrefs(channel, stNow.parent, stNow.channelPrefs, stNow.activeProfile)
        ) {
            return
        }
        val req = liveRequest(channel) ?: return
        _uiState.update { it.copy(guidePreviewChannelId = channel.channelId) }
        val cfg = currentEngineConfig(channel.channelId).copy(
            liveBufferProfile = LiveBufferProfile.FAST_ZAP,
            afrMode = AfrMode.OFF,
            liveBackBufferMs = 0,
            liveTimeshiftSec = 0,
        )
        openSlot0(
            request = req,
            config = SlotPlaybackConfig(
                channelId = channel.channelId,
                isLive = true,
                isMultiView = false,
                playWhenReady = true,
                enableMediaSession = false,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = cfg.videoDecoderMode,
                loudnessMode = cfg.broadcastLoudnessMode,
            ),
            desiredSpeed = 1.0f,
            startWatchdog = false,
        )
    }

    private fun cancelPendingSlot0Open() {
        openSlot0Gen.incrementAndGet()
        openSlot0Job?.cancel()
        openSlot0Job = null
    }

    fun stopGuidePreview() = stopGuidePreview(restoreDirectoryFocus = false)

    fun stopGuidePreview(restoreDirectoryFocus: Boolean) {
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        if (_uiState.value.guidePreviewChannelId == null) return
        cancelPendingSlot0Open()
        _uiState.update { cur ->
            val stoppedId = cur.guidePreviewChannelId
            val restoreDir = restoreDirectoryFocus &&
                cur.isTvDevice &&
                cur.activeSection in setOf(NavSection.TV_GUIDE, NavSection.FAVORITES, NavSection.ALL_CHANNELS)
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = if (restoreDir && !stoppedId.isNullOrBlank()) stoppedId else cur.lastReturnedChannelId,
                lastReturnedProgramStartSec = if (restoreDir) null else cur.lastReturnedProgramStartSec,
                pendingDirectoryFocusRestore = if (restoreDir) true else cur.pendingDirectoryFocusRestore,
                returnToDirectoryFocusSeq = if (restoreDir) cur.returnToDirectoryFocusSeq + 1 else cur.returnToDirectoryFocusSeq,
            )
        }
        if (!_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.activeSection != NavSection.MULTI_VIEW) {
            playbackEngine.releaseSlot(0)
        }
    }

    private fun stopGuidePreviewIfMatchesInternal(predicate: (ChannelEntity?) -> Boolean) {
        val st = _uiState.value
        val activeId = st.guidePreviewChannelId
        if (activeId == null && guidePreviewJob == null) return
        val ch = activeId?.let { id ->
            rawEnabledChannelsById[id] ?: st.allEnabledChannels.firstOrNull { it.channelId == id }
        }
        if (activeId == null || predicate(ch)) {
            stopGuidePreview()
        }
    }

    private fun openSlot0(
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        desiredSpeed: Float = 1.0f,
        startWatchdog: Boolean = true,
    ) {
        val gen = openSlot0Gen.incrementAndGet()
        openSlot0Job?.cancel()
        openSlot0Job = parentScope.launch(mainImmediate) {
            if (openSlot0Gen.get() != gen) return@launch
            playbackEngine.setFocusedAudioSlot(0)
            val handle = slot0Handle()
            handle.open(request, config)
            ensureActive()
            if (openSlot0Gen.get() != gen) return@launch
            val liveSlot = slotState0()
            if (liveSlot != null && liveSlot.channelId.isNotEmpty() && liveSlot.channelId != config.channelId) {
                return@launch
            }
            if (!config.isLive && desiredSpeed != 1.0f) {
                handle.setPlaybackSpeed(desiredSpeed)
            }
            if (startWatchdog) {
                restartStallWatchdog(liveSlot?.prepGen ?: 0L)
            }
        }
    }

    private fun prepareLocalPlaybackTargetChange(preservePromotedMultiView: Boolean = false) {
        singlePlayerTargetSeq++
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        cancelPendingSlot0Open()
        persistActiveNonLiveProgress(includeJellyfin = false)
        activePlaybackOwnerProfileId = null
        stopActiveJellyfinSessionIfNeeded()
        cancelPendingJellyfinPlaybackPlan()
        stopActivePlexSessionIfNeeded()
        plexController.cancelPendingPlaybackPlan()
        jellyfin.clearMediaSegments()
        activeOfflineDownload = null
        castBridge.castToLocalHandoffJob?.cancel()
        castBridge.castToLocalHandoffJob = null
        watchProgressJob?.cancel()
        watchProgressJob = null
        zapDebounceJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        afrResyncJob?.cancel()
        resetSessionTrackAndUpNextState()
        pausedByBackgroundStop = false
        pausedByAfrResync = false
        if (!preservePromotedMultiView) {
            promotedMultiViewSnapshot = null
        }
        releaseMultiViewPlayers()
        singleSessionTriedChannelIds.clear()
        singlePlayerBackupDnsIndex = 0
    }

    fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption> = emptyList(),
        activeFeedIdx: Int = 0,
        gameId: String? = null,
        originTeamKey: String? = null,
        guideProgramStartSec: Long? = null,
    ) = openChannelInSinglePlayerInternal(
        channel = channel,
        feedOptions = feedOptions,
        activeFeedIdx = activeFeedIdx,
        gameId = gameId,
        originTeamKey = originTeamKey,
        preservePromotedMultiView = false,
        guideProgramStartSec = guideProgramStartSec,
    )

    private fun openChannelInSinglePlayerInternal(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption>,
        activeFeedIdx: Int,
        gameId: String?,
        originTeamKey: String?,
        preservePromotedMultiView: Boolean,
        guideProgramStartSec: Long? = null,
        preferredDnsIndex: Int = 0,
    ) {
        // D-17: nothing (reminder auto-tune, host tune, restore) may start playback behind the mandatory picker.
        if (_uiState.value.isProfileSelectionRequired) return
        if (_uiState.value.sources.none { it.enabled && it.id == channel.sourceId }) return showToast(str(VmStringKey.ERR_SOURCE_DISABLED))
        val rawChannel = enabledChannelsById[channel.channelId] ?: resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(rawChannel) || !allowsChannelWithPrefs(channel)) return selectSection(NavSection.SETTINGS)

        val stSnapshot = _uiState.value
        val (resolvedFeedOptions, resolvedActiveFeedIdx) = if (feedOptions.isEmpty() && gameId == null) {
            val sourceTypeById = stSnapshot.sources.associate { it.id to it.sourceType }
            val explicitBackupId = stSnapshot.channelPrefs[rawChannel.channelId]?.backupChannelId?.trim().orEmpty()
            val explicitBackup = explicitBackupId.takeIf { it.isNotEmpty() }?.let { bId ->
                enabledChannelsById[bId] ?: stSnapshot.allEnabledChannels.firstOrNull { it.channelId == bId }
            }
            val canonKey = rawChannel.canonicalKey.trim()
            val sameKeyPeers = manualFeedGroups[canonKey] ?: rawChannelsByFeedKey[canonKey].orEmpty()
            val normTitle = ParentalGate.normalizeTitleForMatch(rawChannel.title)
            val sameTitlePeers = if (normTitle.isNotEmpty()) rawChannelsByNormTitle[normTitle].orEmpty() else emptyList()
            ChannelQualityPeerPolicy.buildLiveFeedOptions(
                current = rawChannel,
                sameKeyPeers = sameKeyPeers,
                sameTitlePeers = sameTitlePeers,
                explicitBackup = explicitBackup,
                sourceTypeBySourceId = sourceTypeById,
                healthTiers = feedHealthStore.healthSnapshot(),
                verifiedStats = stSnapshot.verifiedStreamStats,
                allowsChannel = { cand ->
                    stSnapshot.sources.any { it.enabled && it.id == cand.sourceId } &&
                        (cand.channelId == explicitBackupId || ChannelGrouping.allowsAutomaticPeer(
                            rawChannel, enabledChannelsById[cand.channelId] ?: cand,
                        )) &&
                        allowsChannelWithPrefs(cand, stSnapshot.parent, stSnapshot.channelPrefs)
                },
            )
        } else {
            feedOptions to activeFeedIdx
        }

        val castState = stSnapshot.cast
        val liveTarget = ActivePlaybackTarget.LiveChannel(
            rawChannel,
            resolvedFeedOptions,
            resolvedActiveFeedIdx,
            gameId,
            originTeamKey,
        )
        if (castState.isConnected) {
            zapDebounceJob?.cancel()
            requestCastForTarget(liveTarget)
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            zapDebounceJob?.cancel()
            castBridge.pendingCastTarget = liveTarget
            castBridge.pendingCastStartPosMs = 0L
            return
        }

        val playbackOwnerProfileId = stSnapshot.activeProfile.id
        prepareLocalPlaybackTargetChange(preservePromotedMultiView = preservePromotedMultiView)

        activeTarget = liveTarget
        activePlaybackOwnerProfileId = playbackOwnerProfileId
        syncCaptionOffsetForActiveTarget()

        val channelVariants = buildChannelStreamVariants(rawChannel, stSnapshot)
        val activeVariantId = channelVariants.firstOrNull { it.channelId == rawChannel.channelId }?.variantId
            ?: channelVariants.firstOrNull()?.variantId

        val nowSec = storePlatform.currentTimeMs() / 1000L
        val currentProgs = _uiState.value.epgByChannelId[channel.channelId].orEmpty()
        val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(currentProgs, nowSec)
        val displayTitle = resolveDisplayChannelTitle(rawChannel, _uiState.value)
        val canStartOver = rawChannel.hasCatchup && nowProg != null &&
            StreamUrlResolver.isCatchupAvailable(rawChannel, nowProg, nowSec) &&
            !(_uiState.value.effectiveParentRules.restricted && _uiState.value.effectiveParentRules.lockReplays)

        _uiState.update { cur ->
            val tuningFromGuidePlayer = cur.activeSection == NavSection.TV_GUIDE && cur.singlePlayer.isSinglePlayerOpen
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = if (tuningFromGuidePlayer) cur.lastReturnedChannelId else channel.channelId,
                lastReturnedProgramStartSec = if (tuningFromGuidePlayer) cur.lastReturnedProgramStartSec else guideProgramStartSec,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = preservePromotedMultiView && promotedMultiViewSnapshot != null,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = displayTitle,
                    subtitle = nowProg?.title.orEmpty(),
                    activeChannelId = channel.channelId,
                    activeSourceId = channel.sourceId,
                    isLiveStream = true,
                    isCatchupPlayback = false,
                    isReplayPlayback = false,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    canStartOverCurrentProgram = canStartOver,
                    feedOptions = resolvedFeedOptions,
                    activeFeedIndex = resolvedActiveFeedIdx,
                    gameId = gameId,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = resolveEffectiveAudioGainPercent(channel.channelId, cur),
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    nextProgramTitle = nextProg?.title.orEmpty(),
                    streamVariants = channelVariants,
                    activeStreamVariantId = activeVariantId,
                ),
            )
        }
        _subtitleCues.value = emptyList()
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, channel.channelId)
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            val hydrateSeq = singlePlayerTargetSeq
            parentScope.launch {
                val hydrated = withContext(ioDispatcher) { db.channelDao().getById(targetId) }
                if (singlePlayerTargetSeq != hydrateSeq ||
                    _uiState.value.singlePlayer.activeChannelId != targetId ||
                    !_uiState.value.singlePlayer.isSinglePlayerOpen
                ) return@launch
                if (hydrated == null) {
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = str(VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH),
                                errorCode = PlaybackErrorCode.UNAVAILABLE,
                            ),
                        )
                    }
                    return@launch
                }
                if (!allowsChannelWithPrefs(hydrated)) {
                    closeSinglePlayer()
                    selectSection(NavSection.SETTINGS)
                    return@launch
                }
                activeTarget = ActivePlaybackTarget.LiveChannel(hydrated, resolvedFeedOptions, resolvedActiveFeedIdx, gameId, originTeamKey)
                if (_uiState.value.cast.isConnected) {
                    requestCastForTarget(ActivePlaybackTarget.LiveChannel(hydrated, resolvedFeedOptions, resolvedActiveFeedIdx, gameId, originTeamKey))
                } else {
                    startChannelPlaybackAtDnsIndex(
                        channel = hydrated,
                        preferExtAudio = false,
                        forcedFormat = StreamFormat.AUTO,
                        backupDnsIndex = preferredDnsIndex,
                    )
                    if (nowProg == null) {
                        maybeFetchXtreamShortEpg(hydrated, preferredDnsIndex = preferredDnsIndex)
                    }
                }
            }
        } else {
            startChannelPlaybackAtDnsIndex(
                channel = rawChannel,
                preferExtAudio = false,
                forcedFormat = StreamFormat.AUTO,
                backupDnsIndex = preferredDnsIndex,
            )
            if (nowProg == null) {
                maybeFetchXtreamShortEpg(rawChannel, preferredDnsIndex = preferredDnsIndex)
            }
        }
    }

    fun openGameInSinglePlayer(
        game: GameEventItem,
        feedIndex: Int = 0,
        originTeamKey: String? = null,
    ) {
        val chosen = game.feeds.getOrNull(feedIndex) ?: game.feeds.firstOrNull()
        if (chosen == null) {
            openGameReplayIfAvailable(game, originTeamKey)
            return
        }
        val channel = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == chosen.channelId }
        if (channel == null) {
            showToast(str(VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH))
            return
        }
        openChannelInSinglePlayer(
            channel = channel,
            feedOptions = game.feeds,
            activeFeedIdx = feedIndex.coerceIn(0, game.feeds.lastIndex),
            gameId = game.gameId,
            originTeamKey = originTeamKey,
        )
    }

    fun openGameReplayIfAvailable(game: GameEventItem, originTeamKey: String? = null) {
        val replay = game.matchedReplay
        if (replay != null) {
            openSportsReplay(replay, game.gameId, originTeamKey)
            return
        }
        val cId = game.catchupChannelId
        val cProg = game.catchupProgram
        if (cId != null && cProg != null) {
            val ch = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == cId }
            if (ch != null) {
                openCatchupProgram(ch, cProg, game.gameId, originTeamKey)
                return
            }
        }
        showToast(str(VmStringKey.ERR_NO_LIVE_OR_REPLAY))
    }

    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) {
        if (_uiState.value.sources.none { it.enabled && it.id == channel.sourceId }) return showToast(str(VmStringKey.ERR_SOURCE_DISABLED))
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(rawChannel) || !allowsChannelWithPrefs(channel) ||
            _uiState.value.effectiveParentRules.run { restricted && lockReplays }
        ) return selectSection(NavSection.SETTINGS)
        val nowCatchupEpochSec = storePlatform.currentTimeMs() / 1000L
        val directAvailable = StreamUrlResolver.isCatchupAvailable(rawChannel, program, nowCatchupEpochSec)
        val syntheticAvailable = !directAvailable && isSyntheticCatchupEligible(rawChannel, program, nowCatchupEpochSec)
        if (!directAvailable && !syntheticAvailable) {
            showToast(
                if (rawChannel.hasCatchup) str(VmStringKey.ERR_PROGRAM_OUTSIDE_CATCHUP)
                else str(VmStringKey.ERR_CATCHUP_UNAVAILABLE_ON, channel.title),
            )
            return
        }

        val progressKey = catchupProgressKey(rawChannel.channelId, program)
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                applyRewindOnResume(overrideStartPositionMs)
            else -> resolveResumablePositionMs(progressKey)
        }
        val nextCatchup = UpNextPlaybackPolicy.findNextCatchupProgram(
            channelPrograms = _uiState.value.epgByChannelId[rawChannel.channelId].orEmpty(),
            current = program,
            nowEpochSec = nowCatchupEpochSec,
            isCatchupAvailable = { cand ->
                StreamUrlResolver.isCatchupAvailable(rawChannel, cand, nowCatchupEpochSec) ||
                    isSyntheticCatchupEligible(rawChannel, cand, nowCatchupEpochSec)
            },
        )
        val catchupTarget = ActivePlaybackTarget.CatchupProgram(
            channel = rawChannel,
            program = program,
            gameId = gameId,
            originTeamKey = originTeamKey,
            nextProgram = nextCatchup,
            isManualArchive = syntheticAvailable && program.endEpochSec <= program.startEpochSec,
            manualStartEpochSec = if (syntheticAvailable && program.endEpochSec <= program.startEpochSec) program.providerStartEpochSec() else 0L,
            manualDurationMinutes = if (syntheticAvailable && program.endEpochSec <= program.startEpochSec) 60 else 0,
        )
        val castState = _uiState.value.cast
        if (castState.isConnected) {
            requestCastForTarget(
                target = catchupTarget,
                startPositionMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs,
            )
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            castBridge.pendingCastTarget = catchupTarget
            castBridge.pendingCastStartPosMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
            return
        }

        val playbackOwnerProfileId = _uiState.value.activeProfile.id
        prepareLocalPlaybackTargetChange()
        activeTarget = catchupTarget
        activePlaybackOwnerProfileId = playbackOwnerProfileId
        syncCaptionOffsetForActiveTarget()

        val displayTitle = resolveDisplayChannelTitle(channel, _uiState.value)

        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = channel.channelId,
                lastReturnedProgramStartSec = program.startEpochSec,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = program.title,
                    subtitle = str(VmStringKey.PLAYER_CATCHUP_SUBTITLE, displayTitle),
                    activeChannelId = channel.channelId,
                    activeSourceId = channel.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = true,
                    isReplayPlayback = false,
                    hasNextEpisode = nextCatchup != null,
                    nextEpisodeTitle = nextCatchup?.title.orEmpty(),
                    upNextIsCatchup = nextCatchup != null,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = resolveEffectiveAudioGainPercent(rawChannel.channelId, cur),
                    currentProgramTitle = program.title,
                    currentProgramStartSec = program.startEpochSec,
                    currentProgramEndSec = program.endEpochSec,
                ),
            )
        }
        _subtitleCues.value = emptyList()
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            val hydrateSeq = singlePlayerTargetSeq
            parentScope.launch {
                val hydrated = withContext(ioDispatcher) { db.channelDao().getById(targetId) }
                if (singlePlayerTargetSeq != hydrateSeq ||
                    _uiState.value.singlePlayer.activeChannelId != targetId ||
                    !_uiState.value.singlePlayer.isSinglePlayerOpen
                ) return@launch
                if (hydrated == null) {
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE),
                                errorCode = PlaybackErrorCode.UNAVAILABLE,
                            ),
                        )
                    }
                    return@launch
                }
                if (!allowsChannelWithPrefs(hydrated) ||
                    _uiState.value.effectiveParentRules.run { restricted && lockReplays }
                ) {
                    closeSinglePlayer()
                    selectSection(NavSection.SETTINGS)
                    return@launch
                }
                activeTarget = ActivePlaybackTarget.CatchupProgram(hydrated, program, gameId, originTeamKey, nextProgram = nextCatchup)
                startCatchupPlayback(
                    channel = hydrated,
                    program = program,
                    preferExtAudio = false,
                    forcedFormat = StreamFormat.AUTO,
                    useBackupDns = false,
                    resume = false,
                    initialStartPositionMs = resumePosMs,
                )
            }
        } else {
            startCatchupPlayback(
                channel = rawChannel,
                program = program,
                preferExtAudio = false,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resume = false,
                initialStartPositionMs = resumePosMs,
            )
        }
    }

    fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) {
        val st = _uiState.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if ((effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodCategory(replay.categoryName, effRules) ||
            !ProfileController.allowsVodCategory(replay.categoryName, st.activeProfile)
        ) {
            return selectSection(NavSection.SETTINGS)
        }
        val progressKey = PlaybackProgressEntity.buildKey("replay", replay.replayId)
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                applyRewindOnResume(overrideStartPositionMs)
            else -> resolveResumablePositionMs(progressKey)
        }
        val replayTarget = ActivePlaybackTarget.ReplayVod(replay, gameId, originTeamKey)
        val castState = _uiState.value.cast
        if (castState.isConnected) {
            requestCastForTarget(
                target = replayTarget,
                startPositionMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs,
            )
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            castBridge.pendingCastTarget = replayTarget
            castBridge.pendingCastStartPosMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
            return
        }

        val playbackOwnerProfileId = st.activeProfile.id
        prepareLocalPlaybackTargetChange()
        activeTarget = replayTarget
        activePlaybackOwnerProfileId = playbackOwnerProfileId
        syncCaptionOffsetForActiveTarget()

        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = replay.title,
                    subtitle = str(VmStringKey.PLAYER_REPLAY_SUBTITLE, replay.categoryName),
                    activeChannelId = replay.replayId,
                    activeSourceId = replay.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = true,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = resolveEffectiveAudioGainPercent(replay.replayId, cur),
                ),
            )
        }
        _subtitleCues.value = emptyList()
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        startReplayPlayback(
            replay = replay,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            initialStartPositionMs = resumePosMs,
        )
    }

    fun startOverCurrentProgram() {
        val state = _uiState.value
        val sp = state.singlePlayer
        if (!sp.isSinglePlayerOpen) return
        val liveTarget = activeTarget as? ActivePlaybackTarget.LiveChannel
        val catchupTarget = activeTarget as? ActivePlaybackTarget.CatchupProgram
        if (catchupTarget != null) {
            openCatchupProgram(
                channel = catchupTarget.channel,
                program = catchupTarget.program,
                gameId = catchupTarget.gameId,
                originTeamKey = catchupTarget.originTeamKey,
                startOver = true,
            )
            return
        }
        val channel = liveTarget?.channel
            ?: state.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId }
            ?: return
        if (state.effectiveParentRules.run { restricted && lockReplays }) {
            showToast(str(VmStringKey.ERR_START_OVER_PARENTAL))
            return
        }
        if (!channel.hasCatchup) {
            showToast(str(VmStringKey.ERR_START_OVER_UNSUPPORTED, sp.title))
            return
        }
        val nowSec = storePlatform.currentTimeMs() / 1000L
        val cached = EpgSelectionPolicy.selectCurrentAndNext(
            state.epgByChannelId[channel.channelId].orEmpty(),
            nowSec,
        ).first
        if (cached != null && StreamUrlResolver.isCatchupAvailable(channel, cached, nowSec)) {
            openCatchupProgram(
                channel = channel,
                program = cached,
                gameId = sp.gameId,
                originTeamKey = state.lastReturnedTeamKey,
                startOver = true,
            )
            return
        }
        val startSeq = singlePlayerTargetSeq
        parentScope.launch {
            val programs = loadChannelCatchupPrograms(channel)
            if (singlePlayerTargetSeq != startSeq ||
                !_uiState.value.singlePlayer.isSinglePlayerOpen ||
                _uiState.value.singlePlayer.activeChannelId != channel.channelId ||
                !allowsChannelWithPrefs(channel)
            ) {
                return@launch
            }
            val now = storePlatform.currentTimeMs() / 1000L
            val currentProg = EpgSelectionPolicy.selectCurrentAndNext(programs, now).first
            if (currentProg != null && StreamUrlResolver.isCatchupAvailable(channel, currentProg, now)) {
                openCatchupProgram(
                    channel = channel,
                    program = currentProg,
                    gameId = sp.gameId,
                    originTeamKey = _uiState.value.lastReturnedTeamKey,
                    startOver = true,
                )
            } else {
                showToast(str(VmStringKey.ERR_START_OVER_NO_PROGRAM))
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.isLiveStream) return
        val clamped = if (speed.isFinite()) speed.coerceIn(0.75f, 2.0f) else 1.0f
        if (playbackEngine.hasSlot(0)) {
            slot0Handle().setPlaybackSpeed(clamped)
        }
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(playbackSpeed = clamped)) }
    }

    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot? =
        if (playbackEngine.hasSlot(slotIndex)) playbackEngine.acquireSlot(slotIndex).snapshotDiagnostics() else null

    private fun catchupProgressKey(channelId: String, program: EpgProgramEntity): String =
        PlaybackProgressEntity.buildKey("catchup", "${channelId}:${program.providerStartEpochSec()}")

    internal fun hasReachedWatchedThreshold(
        positionMs: Long,
        durationMs: Long,
        thresholdPercent: Int = _uiState.value.watchedThresholdPercent,
    ): Boolean = UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(
        positionMs = positionMs,
        durationMs = durationMs,
        thresholdPercent = thresholdPercent,
    )

    internal fun applyRewindOnResume(
        resumePositionMs: Long,
        rewindSec: Int = _uiState.value.rewindOnResumeSec,
    ): Long = UxPersonalizationAndDiagnosticsController.applyRewindOnResume(
        resumePositionMs = resumePositionMs,
        rewindSec = rewindSec,
    )

    fun computeEffectiveResumePositionMs(
        resumePositionMs: Long,
        durationMs: Long = 0L,
    ): Long {
        if (resumePositionMs <= 0L || resumePositionMs == PlaybackConstants.TIME_UNSET) return 0L
        if (durationMs > 0L && hasReachedWatchedThreshold(resumePositionMs, durationMs)) return 0L
        return applyRewindOnResume(resumePositionMs)
    }

    private fun resolveResumablePositionMs(itemKey: String): Long {
        val saved = _uiState.value.progressByKey[itemKey] ?: return PlaybackConstants.TIME_UNSET
        if (saved.positionMs < 5_000L) return PlaybackConstants.TIME_UNSET
        if (hasReachedWatchedThreshold(saved.positionMs, saved.durationMs)) return PlaybackConstants.TIME_UNSET
        return applyRewindOnResume(saved.positionMs)
    }

    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val saved = _uiState.value.progressByKey[key] ?: return null
        if (saved.partIndex <= 0 && saved.positionMs < 5_000L) return null
        if (hasReachedWatchedThreshold(saved.positionMs, saved.durationMs)) return null
        val rewoundPos = applyRewindOnResume(saved.positionMs)
        val rewoundPartPos = if (saved.partPositionMs > 0L) applyRewindOnResume(saved.partPositionMs) else saved.partPositionMs
        return if (rewoundPos != saved.positionMs || rewoundPartPos != saved.partPositionMs) {
            saved.copy(positionMs = rewoundPos, partPositionMs = rewoundPartPos)
        } else {
            saved
        }
    }

    fun getSavedWatchProgressMs(itemType: String, itemId: String): Long {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val pos = resolveResumablePositionMs(key)
        return if (pos == PlaybackConstants.TIME_UNSET) 0L else pos
    }

    fun saveRecordingWatchProgress(
        recording: Recording,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
        profileId: String = _uiState.value.activeProfile.id,
    ) {
        saveWatchProgressInternal(
            profileId = profileId,
            itemType = "recording",
            itemId = recording.id,
            title = recording.title.ifBlank { recording.channelTitle },
            channelId = recording.channelId,
            positionMs = positionMs,
            durationMs = durationMs,
            partIndex = partIndex,
            partPositionMs = partPositionMs,
            isLastPart = isLastPart,
        )
    }

    private fun launchTrackedWatchProgressJob(block: suspend CoroutineScope.() -> Unit) {
        val job = parentScope.launch(ioDispatcher) {
            block()
        }
        synchronized(activeWatchProgressLock) {
            activeWatchProgressJobs.add(job)
        }
        job.invokeOnCompletion {
            synchronized(activeWatchProgressLock) {
                activeWatchProgressJobs.remove(job)
            }
        }
    }

    private suspend fun awaitPendingWatchProgressWrites() {
        val snapshot = synchronized(activeWatchProgressLock) { activeWatchProgressJobs.toList() }
        for (job in snapshot) {
            runCatching { job.join() }
        }
    }

    fun clearWatchProgress(itemKey: String, profileId: String = _uiState.value.activeProfile.id) {
        if (itemKey.isBlank()) return
        launchTrackedWatchProgressJob {
            db.playbackProgressDao().deleteByKey(itemKey, profileId)
            userSync.recordProgressDeleted(profileId, itemKey)
        }
    }

    fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? {
        val detail = st.iptvVod.selectedDetail
        if (detail != null) {
            if (detail.item.id == itemId) return detail.item to null
            for (eps in detail.seasons.values) {
                val ep = eps.firstOrNull { it.id == itemId }
                if (ep != null) return detail.item to ep
            }
        }
        val listItem = st.iptvVod.items.firstOrNull { it.id == itemId }
        if (listItem != null) return listItem to null
        return null
    }

    fun canPromoteHomeResume(item: PlaybackProgressEntity): Boolean {
        val state = _uiState.value
        return when (item.itemType.lowercase()) {
            "iptv_vod" -> state.iptvVodEnabled && findResidentIptvVodMatch(state, item.itemId) != null
            "replay" -> state.sportsReplays.any { it.replayId == item.itemId }
            "vod" -> state.sportsReplays.any { it.replayId == item.itemId } ||
                (state.iptvVodEnabled && findResidentIptvVodMatch(state, item.itemId) != null)
            "offline_vod" -> state.vodDownloads.any {
                it.downloadId == item.itemId &&
                    it.status == VodDownloadEntity.STATUS_COMPLETED &&
                    canAccessOfflineDownload(it, state)
            }
            "recording", "dvr" -> state.recordings.any { recording ->
                recording.id == item.itemId &&
                    (recording.status == Recording.COMPLETE || recording.status == Recording.PARTIAL) &&
                    dvr.canAccessRecording(recording)
            }
            else -> false
        }
    }

    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean = false) {
        val st = _uiState.value
        when (item.itemType.lowercase()) {
            "replay" -> {
                val replay = st.sportsReplays.firstOrNull { it.replayId == item.itemId }
                if (replay != null) openSportsReplay(replay, startOver = startOver)
                else showToast(str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
            }
            "vod" -> {
                val replay = st.sportsReplays.firstOrNull { it.replayId == item.itemId }
                if (replay != null) {
                    openSportsReplay(replay, startOver = startOver)
                } else {
                    val vodMatch = findResidentIptvVodMatch(st, item.itemId)
                    if (vodMatch != null) {
                        openIptvVodPlayback(vodMatch.first, episode = vodMatch.second, startOver = startOver)
                    } else if (st.iptvVodEnabled && st.vodCapableSources.isNotEmpty()) {
                        closeSinglePlayer()
                        selectSection(NavSection.VOD_LIBRARY)
                    } else {
                        showToast(str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
                    }
                }
            }
            "iptv_vod" -> {
                val vodMatch = findResidentIptvVodMatch(st, item.itemId)
                if (vodMatch != null) {
                    openIptvVodPlayback(vodMatch.first, episode = vodMatch.second, startOver = startOver)
                } else if (st.iptvVodEnabled && st.vodCapableSources.isNotEmpty()) {
                    closeSinglePlayer()
                    selectSection(NavSection.VOD_LIBRARY)
                } else {
                    showToast(str(VmStringKey.VOD_ERR_LOAD_FAILED))
                }
            }
            "recording", "dvr" -> {
                val rec = st.recordings.firstOrNull { it.id == item.itemId }
                if (rec == null) {
                    showToast(str(VmStringKey.ERR_RECORDING_UNAVAILABLE))
                } else if (!dvr.canAccessRecording(rec)) {
                    selectSection(NavSection.SETTINGS)
                } else {
                    if (startOver) clearWatchProgress(item.itemKey)
                    closeSinglePlayer()
                    selectSection(NavSection.RECORDINGS)
                    _uiState.update { it.copy(pendingOpenRecordingId = rec.id) }
                }
            }
            "catchup" -> {
                val chId = item.channelId ?: item.itemId.substringBefore(':')
                val targetStartSec = item.itemId.substringAfter(':', "").toLongOrNull()
                val ch = st.allEnabledChannels.firstOrNull { it.channelId == chId }
                if (ch == null) {
                    showToast(str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    return
                }
                parentScope.launch {
                    val progs = loadChannelCatchupPrograms(ch)
                    val matched = targetStartSec?.let { ts ->
                        progs.firstOrNull { it.providerStartEpochSec() == ts || it.startEpochSec == ts }
                    }
                    if (matched != null && StreamUrlResolver.isCatchupAvailable(ch, matched, storePlatform.currentTimeMs() / 1000L)) {
                        openCatchupProgram(ch, matched, startOver = startOver)
                    } else {
                        showToast(str(VmStringKey.ERR_CATCHUP_EXPIRED))
                    }
                }
            }
            "offline_vod" -> {
                val dl = st.vodDownloads.firstOrNull { it.downloadId == item.itemId }
                    ?: rawVodDownloads.firstOrNull { it.downloadId == item.itemId }
                if (dl != null) {
                    openOfflineDownloadInPlayer(dl, startOver = startOver)
                } else {
                    showToast(str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
                }
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                val ch = st.allEnabledChannels.firstOrNull { it.channelId == chId }
                if (ch != null) openChannelInSinglePlayer(ch)
                else showToast(str(VmStringKey.ERR_CHANNEL_UNAVAILABLE))
            }
        }
    }

    private fun saveWatchProgressInternal(
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
        profileId: String = _uiState.value.activeProfile.id,
    ) {
        if (itemId.isBlank()) return
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val safePos = positionMs.coerceAtLeast(0L)
        val safeDur = durationMs.coerceAtLeast(0L)
        val safePartIdx = partIndex.coerceAtLeast(0)
        val safePartPos = partPositionMs.coerceAtLeast(0L)
        val watchedThreshold = _uiState.value.watchedThresholdPercent
        launchTrackedWatchProgressJob {
            if (isLastPart && hasReachedWatchedThreshold(safePos, safeDur, watchedThreshold)) {
                db.playbackProgressDao().deleteByKey(key, profileId)
                userSync.recordProgressDeleted(profileId, key)
            } else if (safePartIdx > 0 || (safeDur > 0L && safePos >= 5_000L) || (safeDur == 0L && safePos >= 10_000L)) {
                db.playbackProgressDao().upsert(
                    PlaybackProgressEntity(
                        profileId = profileId,
                        itemKey = key,
                        itemType = itemType,
                        itemId = itemId,
                        title = title,
                        channelId = channelId,
                        positionMs = safePos,
                        durationMs = safeDur,
                        updatedAtEpochMs = storePlatform.currentTimeMs(),
                        partIndex = safePartIdx,
                        partPositionMs = safePartPos,
                    )
                )
            }
        }
    }

    private fun persistActiveNonLiveProgress(includeJellyfin: Boolean = true) {
        if (castBridge.activeCastTarget != null) {
            castBridge.persistNonLiveProgress(includeJellyfin = includeJellyfin)
        }
        if (activeTarget != null || activeOfflineDownload != null || castBridge.activeCastTarget == null) {
            persistCurrentNonLiveProgress(includeJellyfin = includeJellyfin)
        }
    }

    private fun persistCurrentNonLiveProgress(
        markCompleted: Boolean = false,
        includeJellyfin: Boolean = true,
        profileIdOverride: String? = null,
    ) {
        val ownerProfileId = profileIdOverride ?: activePlaybackOwnerProfileId ?: _uiState.value.activeProfile.id
        val offline = activeOfflineDownload
        val slot = if (playbackEngine.hasSlot(0)) slot0Handle() else null
        val posMs = slot?.currentPositionMs()?.takeIf { it >= 0L } ?: 0L
        val durMs = slot?.durationMs()?.takeIf { it > 0L } ?: 0L
        if (offline != null && activeTarget == null) {
            val offlineKey = PlaybackProgressEntity.buildKey("offline_vod", offline.downloadId)
            if (markCompleted) {
                clearWatchProgress(offlineKey, offline.profileId)
            } else {
                saveWatchProgressInternal("offline_vod", offline.downloadId, offline.title, null, posMs, durMs, profileId = offline.profileId)
            }
            if (offline.sourceId == "plex") {
                val reachedThreshold = markCompleted || hasReachedWatchedThreshold(posMs, durMs)
                val pinnedProfileId = offline.profileId
                val pinnedMachineId = offline.plexServerMachineId
                val pinnedUserUuid = offline.plexUserUuid
                parentScope.launch {
                    plexController.queueOfflineProgress(
                        ratingKey = offline.itemId,
                        positionMs = if (markCompleted && durMs > 0L) durMs else posMs,
                        durationMs = durMs,
                        markedWatched = reachedThreshold,
                        expectedProfileId = pinnedProfileId,
                        serverMachineIdOverride = pinnedMachineId,
                        userUuidOverride = pinnedUserUuid,
                    )
                }
            }
            return
        }
        val target = activeTarget ?: return
        when (target) {
            is ActivePlaybackTarget.ReplayVod -> {
                val key = PlaybackProgressEntity.buildKey("replay", target.replay.replayId)
                if (markCompleted) {
                    clearWatchProgress(key, ownerProfileId)
                } else {
                    saveWatchProgressInternal("replay", target.replay.replayId, target.replay.title, null, posMs, durMs, profileId = ownerProfileId)
                }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val itemId = "${target.channel.channelId}:${target.program.providerStartEpochSec()}"
                val key = PlaybackProgressEntity.buildKey("catchup", itemId)
                if (markCompleted) {
                    clearWatchProgress(key, ownerProfileId)
                } else {
                    val estDur = durMs.takeIf { it > 0L }
                        ?: ((target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1000L)
                    saveWatchProgressInternal("catchup", itemId, target.program.title, target.channel.channelId, posMs, estDur, profileId = ownerProfileId)
                }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val key = PlaybackProgressEntity.buildKey("iptv_vod", itemId)
                val legacyKey = PlaybackProgressEntity.buildKey("vod", itemId)
                if (markCompleted) {
                    clearWatchProgress(key, ownerProfileId)
                    clearWatchProgress(legacyKey, ownerProfileId)
                } else {
                    saveWatchProgressInternal(
                        itemType = "iptv_vod",
                        itemId = itemId,
                        title = target.episode?.let { "${target.item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: target.item.title,
                        channelId = target.item.categoryName.takeIf { it.isNotBlank() },
                        positionMs = posMs,
                        durationMs = durMs,
                        profileId = ownerProfileId,
                    )
                }
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                if (includeJellyfin && !markCompleted) {
                    reportJellyfinProgressAsync(
                        plan = target.plan,
                        positionMs = posMs,
                        isPaused = _uiState.value.singlePlayer.isPaused,
                        isTranscoding = target.usingTranscode,
                        stopped = false,
                    )
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                if (!markCompleted) {
                    reportPlexTimelineTransition(
                        target = target,
                        state = if (_uiState.value.singlePlayer.isPaused) "paused" else "playing",
                        overridePositionMs = posMs,
                    )
                }
            }
            is ActivePlaybackTarget.LiveChannel -> Unit
        }
    }

    private fun startWatchProgressTracker() {
        watchProgressJob?.cancel()
        watchProgressJob = parentScope.launch {
            while (_uiState.value.singlePlayer.isSinglePlayerOpen && !_uiState.value.singlePlayer.isLiveStream) {
                delay(10_000L)
                if (!_uiState.value.singlePlayer.isSinglePlayerOpen || _uiState.value.singlePlayer.isLiveStream) break
                if (!_uiState.value.singlePlayer.isPaused) {
                    persistCurrentNonLiveProgress()
                }
            }
        }
    }

    private fun maybeFetchXtreamShortEpg(channel: ChannelEntity, preferredDnsIndex: Int = singlePlayerBackupDnsIndex) {
        if (!channel.streamRef.startsWith("xtream:live:")) return
        val source = _uiState.value.sources.firstOrNull { it.id == channel.sourceId && it.enabled } ?: return
        if (source.sourceType != SourceType.XTREAM.name) return
        val streamId = channel.streamRef.removePrefix("xtream:live:").substringBefore('.').trim()
        if (streamId.isEmpty()) return
        val nowMs = storePlatform.elapsedRealtimeMs()
        synchronized(shortEpgLock) {
            val prev = shortEpgLastFetchMs[channel.channelId]
            if (prev != null && (nowMs - prev) < 15 * 60_000L) return
            shortEpgLastFetchMs.remove(channel.channelId)
            if (shortEpgLastFetchMs.size >= 64) {
                shortEpgLastFetchMs.keys.firstOrNull()?.let { shortEpgLastFetchMs.remove(it) }
            }
            shortEpgLastFetchMs[channel.channelId] = nowMs - (14 * 60_000L)
        }
        val ua = source.userAgent.ifBlank { _uiState.value.defaultUserAgent }
        val targetTvgLower = channel.tvgIdLower.ifBlank { "xtream:$streamId" }
        val resolvedPreferredDns = preferredDnsIndex.coerceAtLeast(0)
        parentScope.launch {
            val programs = withContext(ioDispatcher) {
                runSuspendCatching {
                    val secrets = secretStore.getSecrets(source.id)
                    if (secrets.xtreamUsername.isBlank() || StreamUrlResolver.resolveXtreamBaseCandidates(secrets).isEmpty()) {
                        return@runSuspendCatching emptyList()
                    }
                    val fetched = SyncRequests.run {
                        shortEpgXtreamClient.fetchShortEpgWithFailoverAsync(
                            sourceId = source.id,
                            secrets = secrets,
                            streamId = streamId,
                            userAgent = ua,
                            preferredDnsIndex = resolvedPreferredDns,
                        )
                    }
                    val normalized = fetched.map { prog ->
                        if (prog.tvgIdLower == targetTvgLower) prog else prog.copy(tvgIdLower = targetTvgLower)
                    }
                    if (normalized.isNotEmpty() && channel.tvgIdLower.isNotBlank()) {
                        runSuspendCatching { db.epgProgramDao().insertBatch(normalized) }
                    }
                    normalized
                }.getOrDefault(emptyList())
            }
            if (programs.isEmpty()) return@launch
            synchronized(shortEpgLock) {
                shortEpgLastFetchMs.remove(channel.channelId)
                if (shortEpgLastFetchMs.size >= 64) {
                    shortEpgLastFetchMs.keys.firstOrNull()?.let { shortEpgLastFetchMs.remove(it) }
                }
                shortEpgLastFetchMs[channel.channelId] = storePlatform.elapsedRealtimeMs()
            }
            val nowSec = storePlatform.currentTimeMs() / 1000L
            val offsetSec = (source.epgOffsetMinutes.coerceIn(-720, 720) +
                (_uiState.value.channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0).coerceIn(-720, 720) +
                channel.tvgShiftMinutes.coerceIn(-1440, 1440)) * 60L
            val shifted = if (offsetSec == 0L) programs else programs.map { p -> p.withDisplayOffsetSeconds(offsetSec) }
            val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(shifted, nowSec)
            _uiState.update { cur ->
                val mergedEpg = cur.epgByChannelId + (channel.channelId to shifted)
                val sp = cur.singlePlayer
                val nextSp = if (sp.isSinglePlayerOpen && sp.isLiveStream && sp.activeChannelId == channel.channelId && sp.currentProgramTitle.isBlank() && nowProg != null) {
                    val canStartOver = channel.hasCatchup &&
                        StreamUrlResolver.isCatchupAvailable(channel, nowProg, nowSec) &&
                        !(cur.effectiveParentRules.restricted && cur.effectiveParentRules.lockReplays)
                    sp.copy(
                        subtitle = nowProg.title,
                        currentProgramTitle = nowProg.title,
                        currentProgramStartSec = nowProg.startEpochSec,
                        currentProgramEndSec = nowProg.endEpochSec,
                        nextProgramTitle = nextProg?.title.orEmpty(),
                        canStartOverCurrentProgram = canStartOver,
                    )
                } else {
                    sp
                }
                cur.copy(epgByChannelId = mergedEpg, singlePlayer = nextSp)
            }
        }
    }

    private fun startChannelPlayback(
        channel: ChannelEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        playWhenReady: Boolean = true,
        overrideUrl: String? = null,
        preserveTrackOverrides: Boolean = false,
    ) = startChannelPlaybackAtDnsIndex(
        channel = channel,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        playWhenReady = playWhenReady,
        overrideUrl = overrideUrl,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    private fun startChannelPlaybackAtDnsIndex(
        channel: ChannelEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        playWhenReady: Boolean = true,
        overrideUrl: String? = null,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!isHostForeground && !backgroundLiveAudioActive) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        val baseReq = liveRequestAtDnsIndex(channel, backupDnsIndex, preparingSinglePlayer = true)
        val req = if (baseReq != null && !overrideUrl.isNullOrBlank()) baseReq.copy(url = overrideUrl) else baseReq
        if (req == null) {
            _uiState.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: str(VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    )
                )
            }
            return
        }
        val cfg = currentEngineConfig(channel.channelId)
        openSlot0(
            request = req,
            config = SlotPlaybackConfig(
                channelId = channel.channelId,
                isLive = true,
                isMultiView = false,
                forcedFormat = forcedFormat,
                playWhenReady = playWhenReady,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtensionAudio = preferExtAudio,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
                backupDnsAttempted = backupDnsIndex > 0,
            ),
            desiredSpeed = 1.0f,
            startWatchdog = true,
        )
        if (backupDnsIndex > 0 && _uiState.value.singlePlayer.currentProgramTitle.isBlank()) {
            maybeFetchXtreamShortEpg(channel, preferredDnsIndex = backupDnsIndex)
        }
    }

    private fun startCatchupPlayback(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) = startCatchupPlaybackAtDnsIndex(
        channel = channel,
        program = program,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        resume = resume,
        resumePlayback = resumePlayback,
        initialStartPositionMs = initialStartPositionMs,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    private fun startCatchupPlaybackAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!isHostForeground) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        val prevState = slotState0()?.takeIf { resume && !it.isLive && it.channelId == channel.channelId }
        val prevPos = if (prevState != null && playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs()?.takeIf { it > 0L } else null
        val startPosition = prevPos ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: prevState?.takeIf { it.hasMediaItem }?.playWhenReady ?: true
        val req = archiveRequestAtDnsIndex(channel, program, backupDnsIndex, preparingSinglePlayer = true)
        if (req == null) {
            _uiState.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    )
                )
            }
            return
        }
        val cfg = currentEngineConfig(channel.channelId)
        val speed = _uiState.value.singlePlayer.playbackSpeed
        openSlot0(
            request = req,
            config = SlotPlaybackConfig(
                channelId = channel.channelId,
                isLive = false,
                isMultiView = false,
                forcedFormat = forcedFormat,
                playWhenReady = wantPlay,
                startPositionMs = startPosition,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtensionAudio = preferExtAudio,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
                backupDnsAttempted = backupDnsIndex > 0,
            ),
            desiredSpeed = speed,
            startWatchdog = true,
        )
        if (wantPlay) startWatchProgressTracker()
    }

    private fun startReplayPlayback(
        replay: SportsReplayEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean = false,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) = startReplayPlaybackAtDnsIndex(
        replay = replay,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        resume = resume,
        resumePlayback = resumePlayback,
        initialStartPositionMs = initialStartPositionMs,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    private fun startReplayPlaybackAtDnsIndex(
        replay: SportsReplayEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int = 0,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!isHostForeground) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        val prevState = slotState0()?.takeIf { resume && !it.isLive && it.channelId == replay.replayId }
        val prevPos = if (prevState != null && playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs()?.takeIf { it > 0L } else null
        val startPosition = prevPos ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: prevState?.takeIf { it.hasMediaItem }?.playWhenReady ?: true
        val req = replayRequestAtDnsIndex(replay, backupDnsIndex, preparingSinglePlayer = true)
        if (req == null) {
            val msg = str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE)
            _uiState.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: msg,
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    )
                )
            }
            showToast(msg)
            return
        }
        val cfg = currentEngineConfig(replay.replayId)
        val speed = _uiState.value.singlePlayer.playbackSpeed
        openSlot0(
            request = req,
            config = SlotPlaybackConfig(
                channelId = replay.replayId,
                isLive = false,
                isMultiView = false,
                forcedFormat = forcedFormat,
                playWhenReady = wantPlay,
                startPositionMs = startPosition,
                isVodReplay = true,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtensionAudio = preferExtAudio,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
                backupDnsAttempted = backupDnsIndex > 0,
            ),
            desiredSpeed = speed,
            startWatchdog = true,
        )
        if (wantPlay) startWatchProgressTracker()
    }

    private fun visibleIndexFor(state: MainUiState): Map<String, Int> {
        val prevKey = cachedVisibleNavKey
        if (prevKey != null && prevKey.first === state.visibleChannels && prevKey.second === state.favoriteChannelIds) {
            return cachedVisibleIndexById
        }
        val idxMap = HashMap<String, Int>(state.visibleChannels.size)
        for (i in state.visibleChannels.indices) {
            idxMap[state.visibleChannels[i].channelId] = i
        }
        val favList = ChannelDirectoryPolicy.resolveFavoriteChannels(state.visibleChannels, state.favoriteChannelIds)
        cachedVisibleIndexById = idxMap
        cachedFavoriteNavChannels = favList
        cachedVisibleNavKey = state.visibleChannels to state.favoriteChannelIds
        return idxMap
    }

    fun zapChannel(delta: Int) {
        val effectiveDelta = if (_uiState.value.invertChannelUpDown) -delta else delta
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        val list = getActiveChannelNavigationList()
        if (list.isEmpty()) return
        val cursor = pendingZapChannelId.takeIf { zapDebounceJob?.isActive == true } ?: sp.activeChannelId
        val st = _uiState.value
        val curIdx = if (list === st.visibleChannels) {
            visibleIndexFor(st)[cursor] ?: -1
        } else {
            list.indexOfFirst { it.channelId == cursor }
        }
        val nextIdx = if (curIdx < 0) 0 else ((curIdx + effectiveDelta) % list.size + list.size) % list.size
        val target = list[nextIdx]
        zapDebounceJob?.cancel()
        if (target.channelId == sp.activeChannelId) {
            if (pendingZapChannelId != null) {
                pendingZapChannelId = null
                val nowSec = storePlatform.currentTimeMs() / 1000L
                val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[target.channelId].orEmpty(), nowSec)
                val restoredTitle = resolveDisplayChannelTitle(target, st)
                val stillBuffering = slotState0()?.status == SlotPlaybackStatus.BUFFERING
                _uiState.update { cur ->
                    if (!cur.singlePlayer.isSinglePlayerOpen || !cur.singlePlayer.isLiveStream || cur.singlePlayer.activeChannelId != target.channelId) {
                        return@update cur
                    }
                    cur.copy(
                        singlePlayer = cur.singlePlayer.copy(
                            title = restoredTitle,
                            subtitle = nowProg?.title.orEmpty(),
                            currentProgramTitle = nowProg?.title.orEmpty(),
                            currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                            currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                            nextProgramTitle = nextProg?.title.orEmpty(),
                            isBuffering = stillBuffering,
                            errorMessage = null,
                            errorCode = PlaybackErrorCode.NONE,
                        ),
                    )
                }
            }
            return
        }
        pendingZapChannelId = target.channelId
        val nowSec = storePlatform.currentTimeMs() / 1000L
        val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[target.channelId].orEmpty(), nowSec)
        val previewTitle = resolveDisplayChannelTitle(target, st)
        _uiState.update { cur ->
            if (!cur.singlePlayer.isSinglePlayerOpen || !cur.singlePlayer.isLiveStream) return@update cur
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    title = previewTitle,
                    subtitle = nowProg?.title.orEmpty(),
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    nextProgramTitle = nextProg?.title.orEmpty(),
                    isBuffering = true,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                )
            )
        }
        zapDebounceJob = parentScope.launch {
            delay(130L)
            if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
                pendingZapChannelId = null
                openChannelInSinglePlayer(target)
            }
        }
    }

    fun recallLastChannel() {
        val curId = _uiState.value.singlePlayer.activeChannelId
        val prevId = previousPlayedChannelId?.takeIf { it != curId }
            ?: _uiState.value.recentChannelIds.firstOrNull { it != curId }
            ?: return
        val target = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == prevId } ?: return
        openChannelInSinglePlayer(target)
    }

    fun jumpToChannelNumber(number: Int) {
        jumpToChannelNumber(number.toString())
    }

    /**
     * Tunes directly to a channel matching [numberStr] (1–6 digit keypad entry), preferring exact
     * channel number matches before prefix / normalized title-number fallback.
     */
    fun jumpToChannelNumber(numberStr: String): ChannelEntity? {
        val match = channelNumberMatches(numberStr).singleOrNull()
        if (match != null) openChannelInSinglePlayer(match)
        else showToast(str(VmStringKey.ERR_CHANNEL_NUMBER_NOT_FOUND, numberStr.toIntOrNull() ?: 0))
        return match
    }

    /** Use the same visibility and preference gates for the guide and the player. */
    fun channelNumberMatches(numberStr: String): List<ChannelEntity> {
        val digits = numberStr.trim()
        if (digits.length !in 1..6 || digits.any { it !in '0'..'9' }) return emptyList()
        val targetNum = digits.toInt()
        val st = _uiState.value
        if (st.isProfileSelectionRequired) return emptyList()
        val pool = st.visibleChannels.filter {
            st.channelPrefs[it.channelId]?.hidden != true && allowsChannelWithPrefs(it, st.parent, st.channelPrefs)
        }
        pool.filter { it.channelNumber == targetNum }.takeIf { it.isNotEmpty() }?.let { return it }
        pool.filter { it.channelNumber?.toString()?.startsWith(digits) == true }
            .takeIf { it.isNotEmpty() }?.let { return it.sortedBy { ch -> ch.channelNumber } }
        return pool.filter { ch ->
            val leadingDigits = ch.title.trimStart().takeWhile { it.isDigit() }
            leadingDigits.isNotEmpty() && (leadingDigits.toIntOrNull() == targetNum || leadingDigits.startsWith(digits))
        }
    }

    fun getActiveChannelNavigationList(): List<ChannelEntity> {
        val st = _uiState.value
        visibleIndexFor(st)
        val base = if (st.tvGuideFavoritesOnly || st.activeSection == NavSection.FAVORITES) {
            cachedFavoriteNavChannels
        } else {
            val bucket = st.selectedBucket
            if (bucket != null) st.visibleChannels.filter { it.bucket == bucket } else st.visibleChannels
        }
        return if (st.showUnhealthyFeeds) base else base.filterNot { it.channelId != st.singlePlayer.activeChannelId && it.channelId in st.unhealthyChannelIds }
    }

    fun switchFeedInPlayer(feedIndex: Int) {
        val sp = _uiState.value.singlePlayer
        val chosen = sp.feedOptions.getOrNull(feedIndex) ?: return
        val ch = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == chosen.channelId } ?: return
        openChannelInSinglePlayer(
            channel = ch,
            feedOptions = sp.feedOptions,
            activeFeedIdx = feedIndex,
            gameId = sp.gameId,
            originTeamKey = _uiState.value.lastReturnedTeamKey,
        )
    }

    fun closeSinglePlayer() = closeSinglePlayer(resumeGuidePreview = false)

    fun closeSinglePlayer(resumeGuidePreview: Boolean) {
        val snapBeforeClose = _uiState.value
        val isCasting = snapBeforeClose.cast.isConnected
        val closingTarget = activeTarget
        val closedLiveChannel = (closingTarget as? ActivePlaybackTarget.LiveChannel)?.channel
        val closedCleanly = snapBeforeClose.singlePlayer.errorMessage == null &&
            snapBeforeClose.singlePlayer.errorCode == PlaybackErrorCode.NONE
        val closingPosMs = if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() ?: 0L else 0L
        jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        persistActiveNonLiveProgress(includeJellyfin = isCasting)
        activePlaybackOwnerProfileId = null
        cancelPendingJellyfinPlaybackPlan()
        plexController.cancelPendingPlaybackPlan()
        jellyfin.clearMediaSegments()
        uxPersonalization.cancelIntroDbLookup()
        activeOfflineDownload = null
        stopActiveJellyfinSessionIfNeeded(
            target = if (!isCasting) closingTarget else null,
            posMs = closingPosMs,
            isPaused = true,
        )
        stopActivePlexSessionIfNeeded(
            target = if (!isCasting) closingTarget else null,
            posMs = closingPosMs,
        )
        castBridge.castToLocalHandoffJob?.cancel()
        castBridge.castToLocalHandoffJob = null
        cancelPendingSlot0Open()
        watchProgressJob?.cancel()
        watchProgressJob = null
        zapDebounceJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        afrResyncJob?.cancel()
        resetSessionTrackAndUpNextState()
        sustainedPlayJob?.cancel()
        sustainedPlayJob = null
        pausedByBackgroundStop = false
        pausedByAfrResync = false
        backgroundLiveAudioActive = false
        promotedMultiViewSnapshot = null
        playbackServiceHook.stop()
        activeTarget = null
        syncCaptionOffsetForActiveTarget()
        _subtitleCues.value = emptyList()
        if (!isCasting) {
            _sleepTimerEndsAtMs.value = null
            sleepTimerJob?.cancel()
        }
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        playbackEngine.releaseSlot(0)
        _uiState.update { cur ->
            val restoreDir = cur.activeSection in setOf(NavSection.TV_GUIDE, NavSection.FAVORITES, NavSection.ALL_CHANNELS)
            val restoreContent = cur.activeSection == NavSection.HOME || cur.activeSection == NavSection.SPORTS ||
                cur.activeSection == NavSection.VOD_LIBRARY
            cur.copy(
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(aspectMode = cur.singlePlayer.aspectMode),
                pendingDirectoryFocusRestore = restoreDir,
                returnToDirectoryFocusSeq = if (restoreDir) cur.returnToDirectoryFocusSeq + 1 else cur.returnToDirectoryFocusSeq,
                pendingContentFocusRestore = restoreContent,
                returnToContentFocusSeq = if (restoreContent) cur.returnToContentFocusSeq + 1 else cur.returnToContentFocusSeq,
            )
        }
        val stAfter = _uiState.value
        if (resumeGuidePreview &&
            closedLiveChannel != null &&
            closedCleanly &&
            !isCasting &&
            isHostForeground &&
            stAfter.isTvDevice &&
            canRunGuidePreview(stAfter) &&
            allowsChannelWithPrefs(closedLiveChannel, stAfter.parent, stAfter.channelPrefs, stAfter.activeProfile) &&
            stAfter.visibleChannels.any { it.channelId == closedLiveChannel.channelId }
        ) {
            startGuidePreviewPlayback(closedLiveChannel)
        }
        updateScoreAlertPolling()
    }

    fun consumePendingDirectoryFocusRestore() {
        _uiState.update { it.copy(pendingDirectoryFocusRestore = false) }
    }

    fun consumePendingContentFocusRestore() {
        _uiState.update { it.copy(pendingContentFocusRestore = false) }
    }

    fun togglePauseSinglePlayer() {
        if (_uiState.value.cast.isConnected) {
            castBridge.toggleCastPlayPause()
            return
        }
        if (!isHostForeground) return
        val wasAfrPaused = pausedByAfrResync
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        val state0 = slotState0() ?: return
        if (!playbackEngine.hasSlot(0)) return
        val slot0 = slot0Handle()
        if (wasAfrPaused || state0.isPlaying || state0.playWhenReady) {
            errorRecoveryJob?.cancel()
            slot0.pause()
            _uiState.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
            persistCurrentNonLiveProgress()
        } else {
            resumeSinglePlayerIfPaused()
        }
    }

    fun resumeSinglePlayerIfPaused() {
        if (_uiState.value.cast.isConnected) {
            if (_uiState.value.cast.isPaused) castBridge.toggleCastPlayPause()
            return
        }
        if (!isHostForeground && !backgroundLiveAudioActive) return
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        val state = _uiState.value
        if (!state.singlePlayer.isSinglePlayerOpen || (state.isInPictureInPictureMode && !canEnterPictureInPicture())) return
        val state0 = slotState0()
        if (!playbackEngine.hasSlot(0) || state0 == null) {
            val pendingLive = activeTarget as? ActivePlaybackTarget.LiveChannel
            if (pendingLive != null && pendingLive.channel.streamRef.isEmpty()) {
                openChannelInSinglePlayer(
                    channel = pendingLive.channel,
                    feedOptions = pendingLive.feedOptions,
                    activeFeedIdx = pendingLive.activeFeedIdx,
                    gameId = pendingLive.gameId,
                    originTeamKey = pendingLive.originTeamKey,
                )
            } else {
                retryCurrentStream(resumePlayback = true)
            }
            return
        }
        val slot0 = slot0Handle()
        val hasLease = slot0.ownsCapacityLease()
        if (hasLease && state0.isConnecting && state0.channelId == state.singlePlayer.activeChannelId) {
            slot0.setPlayWhenReady(true)
            if (!state.singlePlayer.isLiveStream) startWatchProgressTracker()
            return
        }
        if (!hasLease ||
            state0.status == SlotPlaybackStatus.ERROR ||
            state0.status == SlotPlaybackStatus.IDLE ||
            !state0.hasMediaItem ||
            state0.channelId != state.singlePlayer.activeChannelId
        ) {
            retryCurrentStream(resumePlayback = true)
            return
        }
        if (state0.playWhenReady) return
        if (state.singlePlayer.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) {
                if (!slot0.jumpToLiveEdge()) {
                    retryCurrentStream(resumePlayback = true)
                    return
                }
            }
        } else if (state0.status == SlotPlaybackStatus.ENDED) {
            val interrupted = interruptedPosition?.takeIf { it.first == singlePlayerTargetSeq }
            val plex = activeTarget as? ActivePlaybackTarget.PlexItemTarget
            if (plex != null && (interrupted != null || plex.plan.partSpan != null)) {
                reopenPlexAt(plex, interrupted?.second ?: 0L, resume = true)
                return
            }
            handledVodEnd = null
            slot0.seekTo(0L)
        }
        slot0.play()
        if (!state.singlePlayer.isLiveStream) startWatchProgressTracker()
    }

    fun pauseSinglePlayerIfPlaying() {
        if (_uiState.value.cast.isConnected) {
            if (!_uiState.value.cast.isPaused) castBridge.toggleCastPlayPause()
            return
        }
        errorRecoveryJob?.cancel()
        val wasAfrPaused = pausedByAfrResync
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        val state0 = slotState0() ?: return
        if (!playbackEngine.hasSlot(0)) return
        if (state0.playWhenReady || wasAfrPaused) {
            persistCurrentNonLiveProgress()
            slot0Handle().pause()
            _uiState.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
        }
    }

    /** Returns `(minPosMs, liveEdgeMs)` for live DVR timeshift seeking. */
    private fun resolveLiveSeekBounds(slot0: PlayerSlotHandle, liveTimeshiftSec: Int): Pair<Long, Long> {
        val curPos = (slot0.currentPositionMs() ?: 0L).coerceAtLeast(0L)
        val liveOffset = slot0.currentLiveOffsetMs()
        val dur = slot0.durationMs()
        val liveEdgeMs = when {
            liveOffset != null && liveOffset >= 0L -> curPos + liveOffset
            dur != null && dur > 0L -> dur
            else -> maxOf(slot0.bufferedPositionMs(), curPos)
        }.coerceAtLeast(0L)
        val maxBackMs = minOf(liveTimeshiftSec * 1000L, PlaybackConstants.MAX_LIVE_BACK_BUFFER_MS.toLong())
        val minPos = (liveEdgeMs - maxBackMs).coerceAtLeast(0L)
        return minPos to liveEdgeMs
    }

    private fun activePlexSpan() = (activeTarget as? ActivePlaybackTarget.PlexItemTarget)?.plan?.partSpan

    fun playerTitlePosition(local: Long): Long = activePlexSpan()?.titleTime(local) ?: local
    fun playerTitleDuration(local: Long): Long = activePlexSpan()?.totalMs ?: local

    private fun reopenPlexAt(target: ActivePlaybackTarget.PlexItemTarget, titleMs: Long, resume: Boolean) {
        planPlexPlayback(
            item = target.item, nextEpisode = target.nextEpisode, episodeQueue = target.episodeQueue,
            startOver = false, modeOverride = target.plan.playbackMode, overrideStartPositionMs = titleMs,
            selectedAudioStreamId = null, selectedSubtitleStreamId = null, replacingSession = target,
            exactPosition = titleMs, resumeAfterEnd = resume,
        )
    }

    fun seekToSinglePlayer(positionMs: Long) {
        if (_uiState.value.cast.isConnected) {
            castBridge.seekCastTo(positionMs)
            return
        }
        val st = _uiState.value
        val state0 = slotState0() ?: return
        if (!playbackEngine.hasSlot(0)) return
        val slot0 = slot0Handle()
        if (st.singlePlayer.isLiveStream) {
            if (st.liveTimeshiftSec <= 0) return
            val (minPos, liveEdgeMs) = resolveLiveSeekBounds(slot0, st.liveTimeshiftSec)
            val target = positionMs.coerceIn(minPos, liveEdgeMs)
            if ((liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else if (state0.isSeekable) {
                slot0.seekTo(target)
            }
            return
        }
        val duration = slot0.durationMs()?.takeIf { it > 0L } ?: 0L
        val plex = activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val span = plex?.plan?.partSpan
        if (span != null) {
            val titleTime = positionMs.coerceIn(0L, span.totalMs)
            if (!span.contains(titleTime)) {
                reopenPlexAt(plex, titleTime, resume = false)
            } else if (state0.isSeekable) {
                val local = span.localTime(titleTime)
                slot0.seekTo(local)
                reportPlexTimelineTransition(plex, if (st.singlePlayer.isPaused) "paused" else "playing", local)
            }
            return
        }
        val target = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        if (state0.isSeekable) {
            slot0.seekTo(target)
            val plexTarget = activeTarget as? ActivePlaybackTarget.PlexItemTarget
            if (plexTarget != null) {
                reportPlexTimelineTransition(
                    target = plexTarget,
                    state = if (st.singlePlayer.isPaused) "paused" else "playing",
                    overridePositionMs = target,
                )
            }
        }
    }

    fun seekRelativeSinglePlayer(deltaMs: Long) {
        if (_uiState.value.cast.isConnected) {
            castBridge.seekCastRelative(deltaMs)
            return
        }
        val state = _uiState.value
        val state0 = slotState0() ?: return
        if (!playbackEngine.hasSlot(0)) return
        val slot0 = slot0Handle()
        if (state.singlePlayer.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) return
            if (!state0.isSeekable) {
                if (deltaMs > 0L) jumpToLiveEdgeSinglePlayer()
                return
            }
            val curPos = (slot0.currentPositionMs() ?: 0L).coerceAtLeast(0L)
            val (minPos, liveEdgeMs) = resolveLiveSeekBounds(slot0, state.liveTimeshiftSec)
            val target = (curPos + deltaMs).coerceIn(minPos, liveEdgeMs)
            if (deltaMs > 0L && (liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else {
                slot0.seekTo(target)
            }
            return
        }
        if (activePlexSpan() != null) {
            seekToSinglePlayer(playerTitlePosition(slot0.currentPositionMs() ?: 0L) + deltaMs)
            return
        }
        val dur = slot0.durationMs()?.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = ((slot0.currentPositionMs() ?: 0L) + deltaMs).coerceIn(0L, dur)
        if (state0.isSeekable) {
            slot0.seekTo(target)
            val plexTarget = activeTarget as? ActivePlaybackTarget.PlexItemTarget
            if (plexTarget != null) {
                reportPlexTimelineTransition(
                    target = plexTarget,
                    state = if (state.singlePlayer.isPaused) "paused" else "playing",
                    overridePositionMs = target,
                )
            }
        }
    }

    fun jumpToLiveEdge() {
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        jumpToLiveEdgeSinglePlayer()
    }

    fun shouldContinueBackgroundLiveAudio(): Boolean {
        val st = _uiState.value
        val sp = st.singlePlayer
        val state0 = slotState0()
        return BackgroundAudioPolicy.shouldContinueInBackground(
            BackgroundAudioPolicy.Inputs(
                isTvDevice = st.isTvDevice,
                backgroundAudioEnabled = st.bgAudioEnabled,
                castActive = st.cast.isConnectingOrConnected,
                parentalUnlocked = st.parent.unlocked,
                singlePlayerOpen = sp.isSinglePlayerOpen,
                isLiveStream = sp.isLiveStream,
                isPaused = sp.isPaused,
                hasError = sp.errorMessage != null,
                contentAllowedWhileLocked = canEnterPictureInPicture(),
                hasLocalPlayer = playbackEngine.hasSlot(0) && state0 != null,
                hasMediaSession = state0?.hasMediaSession == true,
                playWhenReady = state0 != null && (state0.playWhenReady || pausedByAfrResync),
                playbackEnded = state0?.status == SlotPlaybackStatus.ENDED,
            )
        )
    }

    fun toggleBackgroundLiveAudioPause(): Boolean {
        if (!backgroundLiveAudioActive && !isHostForeground) return false
        val state0 = slotState0() ?: return false
        if (!playbackEngine.hasSlot(0)) return false
        val slot0 = slot0Handle()
        return if (state0.isPlaying || state0.playWhenReady) {
            slot0.pause()
            _uiState.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
            false
        } else {
            val st = _uiState.value
            if (st.singlePlayer.isLiveStream && st.liveTimeshiftSec <= 0) {
                if (!slot0.jumpToLiveEdge()) {
                    retryCurrentStream(resumePlayback = true)
                    return true
                }
            }
            slot0.play()
            _uiState.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = false)) }
            true
        }
    }

    fun stopBackgroundLiveAudio() {
        backgroundLiveAudioActive = false
        pausedByBackgroundStop = false
        closeSinglePlayer()
    }

    fun cycleAspectMode() {
        val modes = VideoAspectMode.entries
        val cur = _uiState.value.singlePlayer.aspectMode
        val next = modes[(modes.indexOf(cur) + 1) % modes.size]
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(aspectMode = next)) }
        playbackEngine.applyLiveSettings(0, currentEngineConfig(_uiState.value.singlePlayer.activeChannelId), next)
        showToast(str(VmStringKey.ERR_ASPECT_RATIO_SET, strings.aspectLabel(next)))
    }

    fun refreshTrackOptions(slotIndex: Int = 0) {
        if (slotIndex != 0) return
        val state0 = slotState0()
        val audio = state0?.audioTracks.orEmpty()
        val plex = activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val subs = if (plex != null && plex.plan.subtitlesBurnedIn) {
            // The active caption is part of the video until the user asks for another plan.
            val stream = plex.item.media.asSequence().flatMap { it.parts.asSequence() }
                .flatMap { it.streams.asSequence() }
                .firstOrNull { it.isSubtitle && it.id == plex.plan.selectedSubtitleStreamId }
            listOf(MediaTrackOption(
                groupIndex = -1, trackIndex = -1, isSelected = true, trackType = 3,
                label = stream?.displayTitle.orEmpty().ifBlank { stream?.language.orEmpty() }.ifBlank { "Plex" },
                language = stream?.languageCode.orEmpty(), isForced = true,
                isHearingImpaired = stream?.hearingImpaired == true,
            ))
        } else {
            val nativeTracks = state0?.subtitleTracks.orEmpty()
            if (plex == null) nativeTracks else nativeTracks + deferredPlexSubtitles(plex, nativeTracks)
        }
        _uiState.update {
            it.copy(singlePlayer = it.singlePlayer.copy(audioTracks = audio, subtitleTracks = subs))
        }
    }

    private fun activeVodTrackScopeKey(): String? = when (val t = activeTarget) {
        is ActivePlaybackTarget.JellyfinItemTarget -> VodTrackScope.jellyfinKey(t.item.id, t.item.seriesId)
        is ActivePlaybackTarget.PlexItemTarget -> t.plan.trackScope
        is ActivePlaybackTarget.IptvVodItem -> VodTrackScope.iptvVodKey(
            sourceId = t.item.sourceId,
            itemId = t.item.id,
            isSeries = t.episode != null || t.item.kind == VodKind.SERIES,
        )
        is ActivePlaybackTarget.ReplayVod -> VodTrackScope.replayKey(t.replay.replayId)
        is ActivePlaybackTarget.CatchupProgram -> VodTrackScope.catchupKey(t.channel.channelId, t.program.title)
        is ActivePlaybackTarget.LiveChannel -> null
        null -> activeOfflineDownload?.let { "offline_vod:${it.downloadId}" }
    }

    private fun resetSessionTrackAndUpNextState() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _upNextCountdownSecFlow.value = 0
        appliedVodAudioPrepGen = -1L
        appliedVodSubPrepGen = -1L
    }

    private fun maybeRestoreSavedVodTracksAndRefresh(slotIndex: Int = 0) {
        if (slotIndex != 0 || isSlot0CallbackStale()) return
        refreshTrackOptions(0)
        val prepGen = slotState0()?.prepGen ?: return
        val scopeKey = activeVodTrackScopeKey()
        if (scopeKey == null && activeTarget !is ActivePlaybackTarget.PlexItemTarget) return
        if (appliedVodAudioPrepGen == prepGen && appliedVodSubPrepGen == prepGen) return
        parentScope.launch(mainImmediate) {
            val savedPref = scopeKey?.let { withContext(ioDispatcher) { storePlatform.getVodTrackPref(it) } }
            val liveState = slotState0() ?: return@launch
            if (!playbackEngine.hasSlot(0) || liveState.prepGen != prepGen || isSlot0CallbackStale() || activeVodTrackScopeKey() != scopeKey) {
                return@launch
            }
            val slot0 = slot0Handle()
            val stNow = _uiState.value
            val audioOptions = liveState.audioTracks
            val subOptions = liveState.subtitleTracks
            val plex = activeTarget as? ActivePlaybackTarget.PlexItemTarget

            if (appliedVodAudioPrepGen != prepGen && audioOptions.isNotEmpty()) {
                val audioMatch = if (plex != null && plex.plan.explicitAudioSelection) {
                    PlexTrackMatcher.match(plex.item, plex.plan.selectedAudioStreamId, audioOptions, subtitles = false)
                } else VodTrackMatcher.matchAudioTrack(
                    options = audioOptions,
                    saved = savedPref?.audio,
                    globalPreferredLang = stNow.preferredVodAudioLang,
                )
                if (audioMatch != null && !audioMatch.isSelected) {
                    slot0.selectTrack(TrackType.AUDIO, audioMatch.trackId)
                }
                appliedVodAudioPrepGen = prepGen
            }

            if (appliedVodSubPrepGen != prepGen && plex != null &&
                (plex.plan.clientSubtitlesDisabled || plex.plan.explicitSubtitleSelection)
            ) {
                if (plex.plan.clientSubtitlesDisabled) {
                    appliedVodSubPrepGen = prepGen
                    if (subOptions.any { it.isSelected }) slot0.selectTrack(TrackType.TEXT, null)
                } else {
                    val selection = PlexTrackMatcher.match(
                        plex.item, plex.plan.selectedSubtitleStreamId, subOptions, subtitles = true,
                    )
                    if (selection != null) {
                        appliedVodSubPrepGen = prepGen
                        if (!selection.isSelected) slot0.selectTrack(TrackType.TEXT, selection.trackId)
                    }
                }
            } else if (plex?.plan?.automaticSubtitles == true) {
                appliedVodSubPrepGen = prepGen
            } else if (appliedVodSubPrepGen != prepGen) {
                when (
                    val subDecision = VodTrackMatcher.resolveSubtitleDecision(
                        options = subOptions,
                        savedPref = savedPref,
                        globalPreferredSubtitleLang = stNow.preferredVodSubtitleLang,
                    )
                ) {
                    SubtitleApplyDecision.TurnOff -> {
                        slot0.selectTrack(TrackType.TEXT, null)
                        appliedVodSubPrepGen = prepGen
                    }
                    is SubtitleApplyDecision.Select -> {
                        slot0.selectTrack(TrackType.TEXT, subDecision.option.trackId)
                        appliedVodSubPrepGen = prepGen
                    }
                    SubtitleApplyDecision.NoAction -> {
                        if (VodTrackMatcher.isSubtitlePreferenceSatisfied(
                                options = subOptions,
                                savedPref = savedPref,
                                globalPreferredSubtitleLang = stNow.preferredVodSubtitleLang,
                            )
                        ) {
                            appliedVodSubPrepGen = prepGen
                        }
                    }
                }
            }
            refreshTrackOptions(0)
        }
    }

    private fun selectedPlexPart(target: ActivePlaybackTarget.PlexItemTarget): PlexMediaPart? {
        val selectedPartId = target.plan.activePartId ?: plexController.selectedPartIdFor(target.item.ratingKey)
        return target.item.media.asSequence().flatMap { it.parts.asSequence() }
            .firstOrNull { it.id == selectedPartId } ?: target.item.primaryPart
    }

    private fun deferredPlexSubtitles(
        target: ActivePlaybackTarget.PlexItemTarget,
        nativeTracks: List<MediaTrackOption>,
    ) = PlexTrackMatcher.deferredSubtitles(target.plan, selectedPlexPart(target), nativeTracks, singlePlayerTargetSeq)

    private fun rememberPlexTrackChange(option: MediaTrackOption?, subtitles: Boolean) {
        val target = activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return
        val part = selectedPlexPart(target)
        val slot = slotState0()
        val options = if (subtitles) slot?.subtitleTracks.orEmpty() else slot?.audioTracks.orEmpty()
        val plan = PlexTrackMatcher.afterSelection(target, part, option, options, subtitles)
        activeTarget = target.copy(plan = plan)
        if (part != null) {
            val streamId = if (subtitles) plan.selectedSubtitleStreamId else plan.selectedAudioStreamId
            plexController.rememberLocalTrackChoice(part.id, subtitles, streamId)
        }
    }

    fun selectAudioTrack(option: MediaTrackOption) {
        appliedVodAudioPrepGen = slotState0()?.prepGen ?: -1L
        if (playbackEngine.hasSlot(0)) {
            rememberPlexTrackChange(option, subtitles = false)
            slot0Handle().selectTrack(TrackType.AUDIO, option.trackId)
        }
        refreshTrackOptions(0)
        activeVodTrackScopeKey()?.let { scopeKey ->
            parentScope.launch(ioDispatcher) { storePlatform.saveVodAudioPref(scopeKey, option) }
        }
        showToast(str(VmStringKey.ERR_AUDIO_TRACK_SET, option.label))
    }

    fun activateAddedPlexSubtitle(item: PlexMediaItem, streamId: Long, session: String) {
        val plex = activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return
        if (plex.item.ratingKey != item.ratingKey || plex.plan.sessionIdentifier != session ||
            activePlexSessionId != session || !playbackEngine.hasSlot(0) || !isHostForeground ||
            !plexController.canFindSubtitles(item) || _uiState.value.cast.isConnectingOrConnected) return
        planPlexPlayback(
            item = item, nextEpisode = plex.nextEpisode, episodeQueue = plex.episodeQueue,
            modeOverride = plex.plan.playbackMode, selectedSubtitleStreamId = streamId,
            overrideStartPositionMs = playerTitlePosition(slot0Handle().currentPositionMs() ?: 0L),
            startOver = false, selectedAudioStreamId = null, replacingSession = plex,
        )
    }

    fun selectSubtitleTrack(option: MediaTrackOption?) {
        val plex = activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val deferred = option != null && PlexTrackMatcher.isDeferred(option)
        if (deferred || plex?.plan?.subtitlesBurnedIn == true) {
            if (plex == null || !playbackEngine.hasSlot(0)) return
            val streamId = when {
                option == null -> 0L
                deferred -> deferredPlexSubtitles(plex, slotState0()?.subtitleTracks.orEmpty())
                    .singleOrNull { it == option }?.externalStreamId ?: return
                else -> return
            }
            // The controller reuses the active part's audio choice. Only the subtitle changes.
            planPlexPlayback(
                item = plex.item, nextEpisode = plex.nextEpisode, episodeQueue = plex.episodeQueue,
                modeOverride = plex.plan.playbackMode, selectedSubtitleStreamId = streamId,
                overrideStartPositionMs = playerTitlePosition(slot0Handle().currentPositionMs() ?: 0L),
                startOver = false, selectedAudioStreamId = null, replacingSession = plex,
            )
            return
        }
        appliedVodSubPrepGen = slotState0()?.prepGen ?: -1L
        if (playbackEngine.hasSlot(0)) {
            rememberPlexTrackChange(option, subtitles = true)
            slot0Handle().selectTrack(TrackType.TEXT, option?.trackId)
        }
        refreshTrackOptions(0)
        activeVodTrackScopeKey()?.let { scopeKey ->
            parentScope.launch(ioDispatcher) { storePlatform.saveVodSubtitlePref(scopeKey, option) }
        }
        showToast(if (option == null) str(VmStringKey.ERR_CAPTIONS_OFF) else str(VmStringKey.ERR_CAPTIONS_TRACK_SET, option.label))
    }

    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) {
        val target = activeTarget
        val offlineDl = activeOfflineDownload
        if (target == null && offlineDl == null) return
        _uiState.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    stallDetected = false,
                    isBuffering = true,
                    videoDecoderOverride = mode,
                )
            )
        }
        circuitBreaker.resetChannelFailures(slotState0()?.currentStreamUrl)
        if (playbackEngine.hasSlot(0)) {
            slot0Handle().resetRetryFlags()
        }
        val preferExt = mode == VideoDecoderMode.SOFTWARE
        val currentPlayWhenReady = slotState0()?.playWhenReady ?: true
        val currentPos = (if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() else null)?.takeIf { it > 0L }
            ?: PlaybackConstants.TIME_UNSET
        if (target == null && offlineDl != null) {
            openOfflineDownloadInPlayer(
                download = offlineDl,
                preferExtAudio = preferExt,
                playWhenReady = currentPlayWhenReady,
                overrideStartPositionMs = currentPos,
                preserveDecoderOverride = mode,
            )
            showToast(str(VmStringKey.ERR_VIDEO_DECODER_SET, strings.decoderLabel(mode)))
            return
        }
        when (target!!) {
            is ActivePlaybackTarget.LiveChannel -> startChannelPlayback(
                channel = target.channel,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                playWhenReady = currentPlayWhenReady,
            )
            is ActivePlaybackTarget.CatchupProgram -> startCatchupPlayback(
                channel = target.channel,
                program = target.program,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
            )
            is ActivePlaybackTarget.ReplayVod -> startReplayPlayback(
                replay = target.replay,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
            )
            is ActivePlaybackTarget.IptvVodItem -> startIptvVodPlayback(
                target = target,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = !_uiState.value.singlePlayer.isPaused,
            )
            is ActivePlaybackTarget.JellyfinItemTarget -> startJellyfinSlotPlayback(
                target = target,
                preferExtAudio = preferExt,
                initialStartPositionMs = currentPos,
                resumePlayback = !_uiState.value.singlePlayer.isPaused,
            )
            is ActivePlaybackTarget.PlexItemTarget -> startPlexSlotPlayback(
                target = target,
                preferExtAudio = preferExt,
                initialStartPositionMs = currentPos,
                resumePlayback = !_uiState.value.singlePlayer.isPaused,
            )
        }
        showToast(str(VmStringKey.ERR_VIDEO_DECODER_SET, strings.decoderLabel(mode)))
    }

    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) {
        val target = activeTarget
        val offlineDl = activeOfflineDownload
        if (target == null && offlineDl == null) return
        val curOfflinePos = if (target == null && offlineDl != null && playbackEngine.hasSlot(0)) {
            slot0Handle().currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET
        } else {
            PlaybackConstants.TIME_UNSET
        }
        val nextDecoderOverride = if (forceSoftwareDecoder) {
            VideoDecoderMode.SOFTWARE
        } else {
            _uiState.value.singlePlayer.videoDecoderOverride
        }
        _uiState.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    stallDetected = false,
                    isBuffering = true,
                    videoDecoderOverride = nextDecoderOverride,
                )
            )
        }
        circuitBreaker.resetChannelFailures(slotState0()?.currentStreamUrl)
        if (playbackEngine.hasSlot(0)) {
            slot0Handle().resetRetryFlags()
        }
        if (target == null && offlineDl != null) {
            openOfflineDownloadInPlayer(
                download = offlineDl,
                preferExtAudio = forceSoftwareDecoder || nextDecoderOverride == VideoDecoderMode.SOFTWARE,
                playWhenReady = resumePlayback,
                overrideStartPositionMs = curOfflinePos,
                preserveDecoderOverride = nextDecoderOverride,
            )
            return
        }
        when (target!!) {
            is ActivePlaybackTarget.LiveChannel -> startChannelPlayback(
                channel = target.channel,
                preferExtAudio = forceSoftwareDecoder,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                playWhenReady = resumePlayback,
            )
            is ActivePlaybackTarget.CatchupProgram -> startCatchupPlayback(
                channel = target.channel,
                program = target.program,
                preferExtAudio = forceSoftwareDecoder,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = resumePlayback,
                initialStartPositionMs = resolveResumablePositionMs(catchupProgressKey(target.channel.channelId, target.program)),
            )
            is ActivePlaybackTarget.ReplayVod -> startReplayPlayback(
                replay = target.replay,
                preferExtAudio = forceSoftwareDecoder,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = resumePlayback,
                initialStartPositionMs = resolveResumablePositionMs(PlaybackProgressEntity.buildKey("replay", target.replay.replayId)),
            )
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val resumePos = resolveResumablePositionMs(PlaybackProgressEntity.buildKey("iptv_vod", itemId))
                    .takeIf { it != PlaybackConstants.TIME_UNSET }
                    ?: resolveResumablePositionMs(PlaybackProgressEntity.buildKey("vod", itemId))
                startIptvVodPlayback(
                    target = target,
                    preferExtAudio = forceSoftwareDecoder,
                    forcedFormat = StreamFormat.AUTO,
                    useBackupDns = false,
                    resume = true,
                    resumePlayback = resumePlayback,
                    initialStartPositionMs = resumePos,
                )
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val bgResumePos = jellyfin.jellyfinBackgroundResumePosMs
                jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                val curPos = if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs()?.takeIf { it > 0L } else null
                openJellyfinPlayback(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    forceTranscode = forceSoftwareDecoder || target.usingTranscode,
                    overrideStartPositionMs = curPos
                        ?: bgResumePos.takeIf { it > 0L }
                        ?: target.item.resumePositionMs.takeIf { it > 0L }
                        ?: PlaybackConstants.TIME_UNSET,
                )
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val bgResumePos = plexController.plexBackgroundResumePosMs
                plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                val curPos = if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs()?.let(::playerTitlePosition)?.takeIf { it > 0L } else null
                openPlexPlayback(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    modeOverride = if (forceSoftwareDecoder) PlexPlaybackMode.CONTROLLED_TRANSCODE else target.plan.playbackMode,
                    overrideStartPositionMs = curPos
                        ?: bgResumePos.takeIf { it > 0L }
                        ?: target.item.viewOffsetMs.takeIf { it > 0L }
                        ?: PlaybackConstants.TIME_UNSET,
                )
            }
        }
    }

    fun tryNextBackupFeed() {
        val sp = _uiState.value.singlePlayer
        if (!sp.isLiveStream) {
            retryCurrentStream(forceSoftwareDecoder = false)
            return
        }
        val current = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == sp.activeChannelId } ?: return
        singleSessionTriedChannelIds.add(current.channelId)
        val peer = findNextPeer(current)
        if (peer == null) {
            showToast(str(VmStringKey.ERR_NO_BACKUP_FEED))
            return
        }
        val nextFeedIdx = sp.feedOptions.indexOfFirst { it.channelId == peer.channelId }.let { if (it >= 0) it else sp.activeFeedIndex }
        val peerTarget = ActivePlaybackTarget.LiveChannel(
            peer,
            sp.feedOptions,
            nextFeedIdx,
            sp.gameId,
            _uiState.value.lastReturnedTeamKey,
        )
        if (_uiState.value.cast.isConnected) {
            requestCastForTarget(peerTarget)
            return
        }
        activeTarget = peerTarget
        val peerDisplayTitle = resolveDisplayChannelTitle(peer, _uiState.value)
        _uiState.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    title = peerDisplayTitle,
                    activeChannelId = peer.channelId,
                    activeSourceId = peer.sourceId,
                    activeFeedIndex = nextFeedIdx,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    stallDetected = false,
                    isBuffering = true,
                )
            )
        }
        startChannelPlayback(peer, preferExtAudio = false, forcedFormat = StreamFormat.AUTO, useBackupDns = false)
    }

    private fun archiveRequestCandidates(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        preferredDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): List<ResolvedPlaybackRequest> {
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            !allowsChannelWithPrefs(channel) ||
            _uiState.value.effectiveParentRules.run { restricted && lockReplays }
        ) return emptyList()
        return withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            val source = state.sources.firstOrNull { it.id == channel.sourceId }
            val catchupOffsetMin = state.sourceCatchupOffsets[channel.sourceId] ?: 0
            val activeCatchup = (activeTarget as? ActivePlaybackTarget.CatchupProgram)
                ?.takeIf { it.isManualArchive && it.channel.channelId == channel.channelId && it.program.id == program.id }
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val nowSec = storePlatform.currentTimeMs() / 1000L
            val quota = state.quotaFor(channel.sourceId)
            val preferredEngine = resolveChannelPreferredEngine(channel.channelId, state)
            orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
                val resolved = if (activeCatchup != null || (program.id == 0L && program.tvgIdLower == "__manual_archive__")) {
                    val startSec = activeCatchup?.manualStartEpochSec?.takeIf { it > 0L } ?: program.providerStartEpochSec()
                    val durationMin = activeCatchup?.manualDurationMinutes?.takeIf { it > 0 }
                        ?: (((program.endEpochSec - program.startEpochSec).coerceAtLeast(60L) / 60L).toInt().coerceIn(1, 720))
                    StreamUrlResolver.resolveManualArchivePlaybackAtDnsIndex(
                        channel = channel,
                        source = source,
                        secrets = secrets,
                        startEpochSec = startSec,
                        durationMinutes = durationMin,
                        globalDefaultUserAgent = state.defaultUserAgent,
                        nowEpochSec = nowSec,
                        backupDnsIndex = dnsIdx,
                        catchupOffsetMinutes = catchupOffsetMin,
                    )
                } else {
                    resolveCatchupWithSyntheticFallbackAtDnsIndex(
                        channel = channel,
                        program = program,
                        source = source,
                        secrets = secrets,
                        nowEpochSec = nowSec,
                        backupDnsIndex = dnsIdx,
                        catchupOffsetMinutes = catchupOffsetMin,
                    )
                } ?: return@mapNotNull null
                if (resolved.url.isBlank() || !seenUrls.add(resolved.url)) null
                else resolved.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    private fun replayRequestCandidates(
        replay: SportsReplayEntity,
        preferredDnsIndex: Int = 0,
        preparingSinglePlayer: Boolean = false,
    ): List<ResolvedPlaybackRequest> {
        if (_uiState.value.effectiveParentRules.run { restricted && lockReplays } ||
            !ParentalGate.allowsVodCategory(replay.categoryName, _uiState.value.effectiveParentRules) ||
            !ProfileController.allowsVodCategory(replay.categoryName, _uiState.value.activeProfile) ||
            _uiState.value.sources.none { it.id == replay.sourceId && it.enabled && it.includeSportsReplayVod } ||
            !SportsReplayFilter.isReplayItem(replay.categoryName, replay.title)
        ) return emptyList()
        return withPlaybackSecrets(replay.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            val source = state.sources.firstOrNull { it.id == replay.sourceId }
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val quota = state.quotaFor(replay.sourceId)
            val preferredEngine = resolveChannelPreferredEngine(replay.replayId, state)
            orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
                val resolved = StreamUrlResolver.resolveSportsReplayPlaybackAtDnsIndex(
                    replay,
                    source,
                    secrets,
                    state.defaultUserAgent,
                    dnsIdx,
                )
                if (resolved.url.isBlank() || !seenUrls.add(resolved.url)) null
                else resolved.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    private fun iptvVodRequestCandidates(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        preferredDnsIndex: Int = 0,
    ): List<ResolvedPlaybackRequest> {
        val state = _uiState.value
        val source = state.sources.firstOrNull { it.id == item.sourceId && it.enabled } ?: return emptyList()
        return withPlaybackSecrets(source.id) { secrets ->
            val candCount = StreamUrlResolver.resolveXtreamBaseCandidates(secrets).size.coerceAtLeast(1)
            val seenUrls = HashSet<String>()
            val quota = state.quotaFor(source.id)
            val chId = episode?.id ?: item.id
            val preferredEngine = resolveChannelPreferredEngine(chId, state)
            orderedDnsIndices(candCount, preferredDnsIndex).mapNotNull { dnsIdx ->
                val req = getOrCreateIptvVodRepo().resolvePlaybackAtDnsIndex(
                    source = source,
                    secrets = secrets,
                    item = item,
                    episode = episode,
                    globalDefaultUserAgent = state.defaultUserAgent,
                    backupDnsIndex = dnsIdx,
                )
                if (req.url.isBlank() || !seenUrls.add(req.url)) null
                else req.copy(quota = quota, preferredEngine = preferredEngine)
            }
        }.orEmpty()
    }

    fun resolveCurrentPlaybackRequestCandidates(
        target: ActivePlaybackTarget?,
    ): Pair<List<ResolvedPlaybackRequest>, String>? {
        val snapshot = _uiState.value
        if (!ParentalGate.allowsExternalHandoff(snapshot.effectiveParentRules) ||
            !isTargetAllowedByRules(target, snapshot.effectiveParentRules, snapshot.channelPrefs, snapshot.activeProfile)
        ) return null
        val preferredDns = singlePlayerBackupDnsIndex.coerceAtLeast(0)
        return when (target) {
            is ActivePlaybackTarget.LiveChannel -> {
                val dnsIdx = if ((activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel?.channelId == target.channel.channelId) {
                    preferredDns
                } else {
                    0
                }
                liveRequestCandidates(target.channel, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to target.channel.title }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val curCatchup = activeTarget as? ActivePlaybackTarget.CatchupProgram
                val dnsIdx = if (curCatchup?.channel?.channelId == target.channel.channelId &&
                    curCatchup.program.providerStartEpochSec() == target.program.providerStartEpochSec()
                ) {
                    preferredDns
                } else {
                    0
                }
                archiveRequestCandidates(target.channel, target.program, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to "${target.program.title} (${target.channel.title})" }
            }
            is ActivePlaybackTarget.ReplayVod -> {
                val dnsIdx = if ((activeTarget as? ActivePlaybackTarget.ReplayVod)?.replay?.replayId == target.replay.replayId) {
                    preferredDns
                } else {
                    0
                }
                replayRequestCandidates(target.replay, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to target.replay.title }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val curVod = activeTarget as? ActivePlaybackTarget.IptvVodItem
                val itemId = target.episode?.id ?: target.item.id
                val curItemId = curVod?.episode?.id ?: curVod?.item?.id
                val dnsIdx = if (itemId == curItemId) preferredDns else 0
                val label = target.episode?.let { ep -> "${target.item.title} · S${ep.seasonNumber}E${ep.episodeNumber}" } ?: target.item.title
                iptvVodRequestCandidates(target.item, target.episode, preferredDnsIndex = dnsIdx)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to label }
            }
            is ActivePlaybackTarget.JellyfinItemTarget ->
                listOf(buildJellyfinPlaybackRequest(target.plan, target.usingTranscode)) to target.item.name
            is ActivePlaybackTarget.PlexItemTarget ->
                listOf(buildPlexPlaybackRequest(target.plan, target.item.ratingKey)) to target.item.title
            null -> {
                val state = _uiState.value
                val ch = state.allEnabledChannels.firstOrNull { it.channelId == state.singlePlayer.activeChannelId } ?: return null
                liveRequestCandidates(ch, preferredDnsIndex = preferredDns)
                    .takeIf { it.isNotEmpty() }
                    ?.let { it to ch.title }
            }
        }
    }

    fun resolveCurrentPlaybackRequest(target: ActivePlaybackTarget?): Pair<ResolvedPlaybackRequest, String>? =
        resolveCurrentPlaybackRequestCandidates(target)?.let { (candidates, label) ->
            candidates.firstOrNull()?.let { it to label }
        }

    fun hasAcknowledgedExternalPlayerWarning(): Boolean =
        prefs.getBoolean(DialbirdStoreKeys.PREF_EXTERNAL_PLAYER_DISCLOSURE_ACK, false)

    fun acknowledgeExternalPlayerWarning() {
        if (!ParentalGate.allowsExternalHandoff(_uiState.value.effectiveParentRules)) return
        prefs.edit { putBoolean(DialbirdStoreKeys.PREF_EXTERNAL_PLAYER_DISCLOSURE_ACK, true) }
    }

    fun setSleepTimerMinutes(minutes: Int?) {
        sleepTimerJob?.cancel()
        if (minutes == null || minutes <= 0) {
            _sleepTimerEndsAtMs.value = null
            showToast(str(VmStringKey.ERR_SLEEP_TIMER_CLEARED))
            return
        }
        val durationMs = minutes * 60_000L
        val endsAtMs = storePlatform.elapsedRealtimeMs() + durationMs
        _sleepTimerEndsAtMs.value = endsAtMs
        showToast(str(VmStringKey.ERR_SLEEP_TIMER_SET, minutes))
        sleepTimerJob = parentScope.launch {
            delay(durationMs)
            val cur = _uiState.value
            if (!cur.singlePlayer.isSinglePlayerOpen && !cur.cast.isConnected) {
                _sleepTimerEndsAtMs.value = null
                return@launch
            }
            _sleepTimerEndsAtMs.value = null
            showToast(str(VmStringKey.ERR_SLEEP_TIMER_FINISHED))
            if (cur.cast.isConnected) {
                disconnectCast()
            } else {
                closeSinglePlayer()
            }
        }
    }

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
        activeCastOwnerProfileId = null
    }
    private fun rehydratePendingCastTargetIfNeeded() = castBridge.rehydratePendingCastTargetIfNeeded()
    fun isTargetAllowedByRules(
        target: ActivePlaybackTarget?,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = _uiState.value.channelPrefs,
        profile: UserProfileEntity = _uiState.value.activeProfile,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(rules, profile)
        if (target == null) return true
        val st = _uiState.value
        return when (target) {
            is ActivePlaybackTarget.LiveChannel ->
                allowsChannelWithPrefs(target.channel, effRules, channelPrefs, profile)
            is ActivePlaybackTarget.CatchupProgram ->
                !(effRules.restricted && effRules.lockReplays) &&
                    allowsChannelWithPrefs(target.channel, effRules, channelPrefs, profile)
            is ActivePlaybackTarget.ReplayVod ->
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(target.replay.categoryName, effRules) &&
                    ProfileController.allowsVodCategory(target.replay.categoryName, profile)
            is ActivePlaybackTarget.IptvVodItem -> {
                val cat = resolveVodCategoryName(target.item, st)
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(cat, effRules, contentRating = iptvVodParentalRating(target.item, st)) &&
                    ProfileController.allowsVodCategory(cat, profile)
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val viewName = resolveJellyfinViewName(target.item, st)
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(viewName, effRules, contentRating = jellyfinParentalRating(target.item, st)) &&
                    ProfileController.allowsVodCategory(viewName, profile)
            }
            is ActivePlaybackTarget.PlexItemTarget ->
                !st.plex.homeSessionLocked &&
                    !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(target.item.librarySectionTitle, effRules, contentRating = plexParentalRating(target.item, st)) &&
                    ProfileController.allowsVodCategory(target.item.librarySectionTitle, profile)
        }
    }
    private fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long = 0L) =
        castBridge.requestCastForTarget(target, startPositionMs)

    // ==================== STREAM RECOVERY & FAILOVER ====================

    private fun attemptLivePeerFailover(ch: ChannelEntity): Boolean {
        feedHealthStore.recordFailure(ch.channelId, ch.title, nowMs = storePlatform.currentTimeMs())
        _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
        singleSessionTriedChannelIds.add(ch.channelId)
        val peer = findNextPeer(ch) ?: return false

        val peerDisplayTitle = resolveDisplayChannelTitle(peer, _uiState.value)
        showToast(str(VmStringKey.ERR_STREAM_FAILOVER, peerDisplayTitle))
        val nextIdx = _uiState.value.singlePlayer.feedOptions
            .indexOfFirst { it.channelId == peer.channelId }
            .let { if (it >= 0) it else _uiState.value.singlePlayer.activeFeedIndex }
        activeTarget = ActivePlaybackTarget.LiveChannel(
            peer,
            _uiState.value.singlePlayer.feedOptions,
            nextIdx,
            _uiState.value.singlePlayer.gameId,
            _uiState.value.lastReturnedTeamKey,
        )
        _uiState.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    activeChannelId = peer.channelId,
                    activeSourceId = peer.sourceId,
                    title = peerDisplayTitle,
                    activeFeedIndex = nextIdx,
                    isBuffering = true,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                )
            )
        }
        startChannelPlayback(peer, false, StreamFormat.AUTO, false)
        return true
    }

    private fun startTargetPlayback(
        target: ActivePlaybackTarget?,
        state: PlayerSlotState,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        preserveTrackOverrides: Boolean,
        overrideUrl: String? = null,
    ) = startTargetPlaybackAtDnsIndex(
        target = target,
        state = state,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        preserveTrackOverrides = preserveTrackOverrides,
        overrideUrl = overrideUrl,
    )

    private fun startTargetPlaybackAtDnsIndex(
        target: ActivePlaybackTarget?,
        state: PlayerSlotState,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        preserveTrackOverrides: Boolean,
        overrideUrl: String? = null,
    ) {
        val handle = if (playbackEngine.hasSlot(0)) slot0Handle() else null
        when (target) {
            is ActivePlaybackTarget.LiveChannel ->
                startChannelPlaybackAtDnsIndex(
                    channel = target.channel,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    overrideUrl = overrideUrl,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.CatchupProgram ->
                startCatchupPlaybackAtDnsIndex(
                    channel = target.channel,
                    program = target.program,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.ReplayVod ->
                startReplayPlaybackAtDnsIndex(
                    replay = target.replay,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.IptvVodItem ->
                startIptvVodPlaybackAtDnsIndex(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    forcedFormat = forcedFormat,
                    backupDnsIndex = backupDnsIndex,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.JellyfinItemTarget ->
                startJellyfinSlotPlayback(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    initialStartPositionMs = handle?.currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            is ActivePlaybackTarget.PlexItemTarget ->
                startPlexSlotPlayback(
                    target = target,
                    preferExtAudio = preferExtAudio,
                    initialStartPositionMs = handle?.currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET,
                    preserveTrackOverrides = preserveTrackOverrides,
                )
            null -> {
                val offlineDl = activeOfflineDownload
                if (offlineDl != null) {
                    val curPos = handle?.currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET
                    openOfflineDownloadInPlayer(
                        download = offlineDl,
                        preferExtAudio = preferExtAudio,
                        playWhenReady = true,
                        overrideStartPositionMs = curPos,
                        preserveDecoderOverride = if (preferExtAudio) {
                            VideoDecoderMode.SOFTWARE
                        } else {
                            _uiState.value.singlePlayer.videoDecoderOverride
                        },
                    )
                }
            }
        }
    }

    private fun handleSlotStreamEnded(slotIndex: Int) {
        val state = playbackEngine.slots.value[slotIndex]
        val tileSlot = resolvedTilePlayback.getSlot(slotIndex)?.takeIf { it.isMultiViewMode }
        if (state == null && tileSlot == null) return
        val hasSlot0 = slotIndex == 0 && playbackEngine.hasSlot(0)
        if (!isHostForeground) {
            if (slotIndex == 0 && backgroundLiveAudioActive) {
                backgroundLiveAudioActive = false
                pausedByBackgroundStop = true
                if (hasSlot0) slot0Handle().stop(clearItems = false)
                playbackServiceHook.stop()
            }
            return
        }
        val playWhenReady = state?.playWhenReady ?: true
        if (!playWhenReady && !pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && pausedByAfrResync
        if (wasAfrPaused) {
            afrResyncJob?.cancel()
            pausedByAfrResync = false
            if (!_uiState.value.singlePlayer.isPaused && hasSlot0) {
                slot0Handle().setPlayWhenReady(true)
            }
        }
        if (slotIndex == 0 && !_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.guidePreviewChannelId != null) {
            stopGuidePreview()
            return
        }
        val streamUrl = state?.currentStreamUrl ?: tileSlot?.currentStreamUrl.orEmpty()
        val isLive = state?.isLive ?: true
        val isMultiView = state?.isMultiView == true || tileSlot != null
        val expectedGen = state?.prepGen ?: tileSlot?.prepGen ?: 0L
        val expectedChId = state?.channelId ?: tileSlot?.currentChannelId.orEmpty()
        val nowMs = storePlatform.elapsedRealtimeMs()
        val (disp, delayMs) = circuitBreaker.classifyPlaybackEndingOrError(
            streamUrl = streamUrl,
            isLiveStream = isLive,
            isStreamEnded = true,
            isMultiViewTile = isMultiView,
            nowMs = nowMs,
        )
        val noTileOutput = isMultiView && state != null && !state.firstFrameRendered && !state.isRadio
        if (disp == PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY && !noTileOutput) {
            if (isMultiView && _uiState.value.activeSection == NavSection.MULTI_VIEW) {
                multiView.scheduleTileReloadAfterEnd(slotIndex, delayMs, expectedGen, expectedChId)
                return
            }
            if (slotIndex != 0 || isSlot0CallbackStale()) return
            val ch = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == expectedChId } ?: return
            val prefExt = state?.preferExtensionAudio ?: false
            val curFmt = state?.format ?: StreamFormat.AUTO
            val curBackupDnsIdx = singlePlayerBackupDnsIndex.takeIf { it > 0 }
                ?: if (state?.backupDnsAttempted == true) 1 else 0
            errorRecoveryJob?.cancel()
            errorRecoveryJob = parentScope.launch {
                if (delayMs > 0L) delay(delayMs)
                val liveState = slotState0() ?: return@launch
                if (isHostForeground &&
                    playbackEngine.hasSlot(0) &&
                    (liveState.playWhenReady || pausedByAfrResync || (wasAfrPaused && !_uiState.value.singlePlayer.isPaused)) &&
                    liveState.prepGen == expectedGen &&
                    liveState.channelId == expectedChId &&
                    _uiState.value.singlePlayer.isSinglePlayerOpen
                ) {
                    val preservedUrl = if (liveState.formatFlipAttempted) {
                        liveState.currentStreamUrl.takeIf { it.isNotBlank() }
                    } else null
                    startChannelPlaybackAtDnsIndex(ch, prefExt, curFmt, curBackupDnsIdx, overrideUrl = preservedUrl, preserveTrackOverrides = true)
                }
            }
        } else if (isMultiView && _uiState.value.activeSection == NavSection.MULTI_VIEW) {
            tileSlot?.let {
                multiView.handleTerminalTileError(it, expectedGen, expectedChId, null,
                    str(VmStringKey.ERR_STREAM_ENDED), PlaybackErrorCode.UNAVAILABLE, transportFailure = true)
            }
        } else if (slotIndex == 0 && _uiState.value.singlePlayer.isSinglePlayerOpen) {
            if (isLive) {
                val ch = (activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null && attemptLivePeerFailover(ch)) return
                if (hasSlot0) slot0Handle().stop(clearItems = false)
                if (ch != null) {
                    feedHealthStore.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = storePlatform.currentTimeMs())
                    _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
                }
                _uiState.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = str(VmStringKey.ERR_STREAM_ENDED_REPEATEDLY),
                            errorCode = PlaybackErrorCode.UNAVAILABLE,
                        )
                    )
                }
            } else {
                if (!hasSlot0 || isSlot0CallbackStale()) return
                val event = singlePlayerTargetSeq to expectedGen
                if (handledVodEnd == event) return
                handledVodEnd = event
                val slot = slot0Handle()
                val endPosMs = slot.currentPositionMs()?.takeIf { it >= 0L }
                val plex = activeTarget as? ActivePlaybackTarget.PlexItemTarget
                val span = plex?.plan?.partSpan
                val duration = maxOf(slot.durationMs() ?: 0L, plex?.item?.durationMs ?: 0L)
                val online = plex != null && !plex.plan.isOffline && activePlexSessionId == plex.plan.sessionIdentifier
                val missingParts = span == null && plex?.plan?.isOffline == false &&
                    (plex.item.primaryMedia?.parts?.size ?: 0) > 1
                val decision = if (missingParts) PlexEndDecision.INTERRUPTED else PlexEndDecision.classify(endPosMs, duration, span,
                    transportInterrupted = online && (state?.isBuffering == true || slot.snapshotDiagnostics().rebufferCount > 0),
                    retryAvailable = !plexEndRetryUsed && !_uiState.value.singlePlayer.isPaused)
                watchProgressJob?.cancel()
                watchProgressJob = null
                if (decision != PlexEndDecision.FINISH && plex != null) {
                    val titlePosition = playerTitlePosition(endPosMs ?: 0L)
                    interruptedPosition = singlePlayerTargetSeq to titlePosition
                    if (decision == PlexEndDecision.NEXT_PART || decision == PlexEndDecision.RETRY) {
                        if (decision == PlexEndDecision.RETRY) plexEndRetryUsed = true
                        val nextPosition = if (decision == PlexEndDecision.NEXT_PART) span!!.endMs else titlePosition
                        reopenPlexAt(plex, nextPosition, resume = true)
                        return
                    }
                }
                slot.pause()
                _uiState.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true, isBuffering = false))
                }
                val complete = decision == PlexEndDecision.FINISH
                if (endPosMs != null) persistCurrentNonLiveProgress(markCompleted = complete, includeJellyfin = false)
                stopActiveJellyfinSessionIfNeeded(target = activeTarget, posMs = endPosMs, isPaused = true)
                stopActivePlexSessionIfNeeded(target = activeTarget, posMs = endPosMs)
                if (!complete) {
                    showToast(str(VmStringKey.ERR_STREAM_ENDED))
                    return
                }
                val finishedTarget = activeTarget
                val resolvedTarget: ActivePlaybackTarget? = when (finishedTarget) {
                    is ActivePlaybackTarget.CatchupProgram -> {
                        val nowEpochSec = storePlatform.currentTimeMs() / 1000L
                        val nextCu = finishedTarget.nextProgram ?: UpNextPlaybackPolicy.findNextCatchupProgram(
                            channelPrograms = _uiState.value.epgByChannelId[finishedTarget.channel.channelId].orEmpty(),
                            current = finishedTarget.program,
                            nowEpochSec = nowEpochSec,
                            isCatchupAvailable = { StreamUrlResolver.isCatchupAvailable(finishedTarget.channel, it, nowEpochSec) },
                        )
                        if (nextCu != null && finishedTarget.nextProgram == null) {
                            val updated = finishedTarget.copy(nextProgram = nextCu)
                            activeTarget = updated
                            _uiState.update { cur ->
                                cur.copy(
                                    singlePlayer = cur.singlePlayer.copy(
                                        hasNextEpisode = true,
                                        nextEpisodeTitle = nextCu.title,
                                        upNextIsCatchup = true,
                                    )
                                )
                            }
                            updated
                        } else finishedTarget
                    }
                    else -> finishedTarget
                }
                val hasUpNext = when (resolvedTarget) {
                    is ActivePlaybackTarget.IptvVodItem -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.JellyfinItemTarget -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.PlexItemTarget -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.CatchupProgram -> resolvedTarget.nextProgram != null
                    else -> false
                }
                val isUpNextCapable = resolvedTarget is ActivePlaybackTarget.IptvVodItem ||
                    resolvedTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                    resolvedTarget is ActivePlaybackTarget.PlexItemTarget ||
                    resolvedTarget is ActivePlaybackTarget.CatchupProgram
                if (UpNextPlaybackPolicy.shouldStartEpisodeCountdown(
                        autoPlayNextEpisodeEnabled = _uiState.value.autoPlayNextEpisode,
                        isVodOrJellyfinTarget = isUpNextCapable,
                        hasNextEpisode = hasUpNext,
                        isHostForeground = isHostForeground,
                        isSinglePlayerOpen = _uiState.value.singlePlayer.isSinglePlayerOpen,
                    )
                ) {
                    startUpNextCountdown(resolvedTarget)
                } else {
                    showToast(str(VmStringKey.ERR_REPLAY_FINISHED))
                }
            }
        }
    }

    private fun preservedFlippedLiveUrl(
        target: ActivePlaybackTarget?,
        state: PlayerSlotState,
    ): String? {
        if (target !is ActivePlaybackTarget.LiveChannel) return null
        if (!state.formatFlipAttempted) return null
        return state.currentStreamUrl.takeIf { it.isNotBlank() }
    }

    private fun handleSlotPlayerError(slotIndex: Int, event: SlotErrorEvent) {
        // Recorded even for background/stale slots: a library that cannot be loaded fails every later open too.
        // A transient per-instance init failure (e.g. render-context timeout) stays a per-slot error only.
        if (event.isEngineLibraryUnavailable) setPlayerEngineUnavailable(true)
        val state = playbackEngine.slots.value[slotIndex]
        val tileSlot = resolvedTilePlayback.getSlot(slotIndex)?.takeIf { it.isMultiViewMode }
        if (state == null && tileSlot == null) return
        val hasSlot0 = slotIndex == 0 && playbackEngine.hasSlot(0)
        if (!isHostForeground) {
            if (slotIndex == 0 && backgroundLiveAudioActive) {
                backgroundLiveAudioActive = false
                pausedByBackgroundStop = true
                if (hasSlot0) slot0Handle().stop(clearItems = false)
                playbackServiceHook.stop()
            }
            return
        }
        if (event.isDrmUnsupported || event.isEngineUnavailable) {
            // Terminal, non-retryable open failures: failover/backoff would only repeat the same failure,
            // so stop the slot and show a specific localized reason instead of the generic playback error.
            if (tileSlot != null) {
                resolvedTilePlayback.stopStream(tileSlot)
            } else if (playbackEngine.hasSlot(slotIndex)) {
                playbackEngine.acquireSlot(slotIndex).stop()
            }
            handleStreamUnavailable(
                slotIndex,
                PlaybackErrorCode.UNAVAILABLE,
                str(if (event.isDrmUnsupported) VmStringKey.ERR_DRM_UNSUPPORTED else VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE),
            )
            return
        }
        val playWhenReady = state?.playWhenReady ?: true
        if (!playWhenReady && !pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && pausedByAfrResync
        if (wasAfrPaused) {
            afrResyncJob?.cancel()
            pausedByAfrResync = false
            if (!_uiState.value.singlePlayer.isPaused && hasSlot0) {
                slot0Handle().setPlayWhenReady(true)
            }
        }
        val expectedGen = state?.prepGen ?: tileSlot?.prepGen ?: 0L
        val expectedChannelId = state?.channelId ?: tileSlot?.currentChannelId.orEmpty()
        val classifiedCode = if (event.errorCode == PlaybackErrorCode.NONE) PlaybackErrorCode.UNAVAILABLE else event.errorCode
        if (event.transportErrorMessage != null) {
            if (tileSlot != null) resolvedTilePlayback.stopStream(tileSlot) else if (playbackEngine.hasSlot(slotIndex)) playbackEngine.acquireSlot(slotIndex).stop()
            handleStreamUnavailable(
                slotIndex,
                PlaybackErrorCode.TRANSPORT_BLOCKED,
                event.transportErrorMessage.orEmpty().ifBlank {
                    str(
                        if (event.isBlockedByNetworkPolicy) {
                            VmStringKey.ERR_STREAM_TARGET_BLOCKED
                        } else {
                            VmStringKey.ERR_PROVIDER_HTTPS_STREAM
                        },
                    )
                },
            )
            return
        }
        if (slotIndex == 0 && !_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.guidePreviewChannelId != null) {
            stopGuidePreview()
            return
        }
        val httpCode = event.httpStatusCode
        val failureCategory = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = classifiedCode,
            httpStatusCode = httpCode,
            isDecoderFailure = event.isDecoderFailure,
        )
        val recoveryHint = PlaybackRecoveryPolicy.resolveRecoveryHint(
            category = failureCategory,
            httpStatusCode = httpCode,
        )
        val failureMessage = when (recoveryHint) {
            PlaybackRecoveryHint.AUTH_HTTP_403,
            PlaybackRecoveryHint.AUTH,
            PlaybackRecoveryHint.PROVIDER_HTTP_456,
            -> str(VmStringKey.ERR_HTTP_REFUSED)
            PlaybackRecoveryHint.NOT_FOUND -> str(VmStringKey.ERR_HTTP_NOT_FOUND)
            PlaybackRecoveryHint.RATE_LIMIT -> str(VmStringKey.ERR_HTTP_RATE_LIMIT)
            PlaybackRecoveryHint.SERVER -> str(VmStringKey.ERR_HTTP_SERVER)
            PlaybackRecoveryHint.TRANSPORT_BLOCKED -> str(VmStringKey.ERR_PROVIDER_HTTPS_STREAM)
            PlaybackRecoveryHint.DECODER,
            PlaybackRecoveryHint.NETWORK,
            PlaybackRecoveryHint.NONE,
            -> str(VmStringKey.ERR_CHANNEL_COULD_NOT_PLAY)
        }
        val isUnrecognizedFormat = event.isUnrecognizedFormat
        val isAudioErr = event.isAudioDecoderError
        val decoderFailure = event.isDecoderFailure
        val nowMs = storePlatform.elapsedRealtimeMs()
        val streamUrl = state?.currentStreamUrl ?: tileSlot?.currentStreamUrl.orEmpty()
        val isLive = state?.isLive ?: true
        val isMultiView = state?.isMultiView == true || tileSlot != null
        val curFormat = state?.format ?: tileSlot?.currentFormat ?: StreamFormat.AUTO
        val preferExtAudio = state?.preferExtensionAudio ?: tileSlot?.preferExtensionAudio ?: false
        val formatFlipAttempted = state?.formatFlipAttempted ?: false
        val codecRetryAttempted = state?.codecRetryAttempted ?: false
        val audioExtRetryAttempted = state?.audioExtensionRetryAttempted ?: false
        val tileTransport = isMultiView && event.recoverableTileTransport(
            state?.firstFrameRendered == true || state?.isRadio == true,
            playbackEngine.mediaBytesRead(slotIndex, expectedGen),
        )

        val (disp, delayMs) = circuitBreaker.classifyPlaybackEndingOrError(
            streamUrl = streamUrl,
            isLiveStream = isLive,
            isStreamEnded = false,
            httpStatusCode = httpCode,
            isBehindLiveWindow = event.isBehindLiveWindow,
            isUnrecognizedFormat = isUnrecognizedFormat && !tileTransport && (!isMultiView || httpCode == null),
            formatFlipAlreadyAttempted = formatFlipAttempted,
            isMultiViewTile = isMultiView,
            isCodecResourceExhausted = event.isCodecResourceExhausted,
            codecRetryAlreadyAttempted = codecRetryAttempted,
            nowMs = nowMs,
            isAudioCodecFallbackCandidate = isAudioErr,
            audioFallbackAlreadyAttempted = audioExtRetryAttempted,
            retryAfterMs = FailoverCircuitBreaker.parseRetryAfterMs(event.retryAfterHeader, storePlatform.currentTimeMs()),
        )

        if (disp == PlaybackEventDisposition.FALLBACK_SINGLE_VIEW && isMultiView) {
            multiView.fallbackToSingleView()
            return
        }

        if (isMultiView && _uiState.value.activeSection == NavSection.MULTI_VIEW) {
            if (disp == PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY ||
                disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY ||
                disp == PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT
            ) {
                val handle = playbackEngine.acquireSlot(slotIndex)
                val nextFormat = if (disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY) {
                    handle.markFormatFlipAttempted()
                    curFormat.alternateLiveFormat()
                } else {
                    if (isAudioErr) handle.markAudioExtensionRetryAttempted()
                    if (event.isCodecResourceExhausted) handle.markCodecRetryAttempted()
                    curFormat
                }
                val altUrl = if (disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY) {
                    StreamUrlResolver.alternateXtreamLiveUrl(streamUrl)
                } else {
                    null
                }
                val useExt = preferExtAudio || audioExtRetryAttempted || isAudioErr
                if (disp == PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT) {
                    val msg = if (httpCode == 429) {
                        str(VmStringKey.ERR_RATE_LIMIT_RETRYING, delayMs / 1000L)
                    } else {
                        str(VmStringKey.ERR_STREAM_INTERRUPTED_RETRYING, delayMs / 1000L)
                    }
                    showToast(msg)
                }
                multiView.scheduleTileRetryAfterError(
                    slotIndex = slotIndex,
                    delayMs = delayMs,
                    expectedGen = expectedGen,
                    expectedChannelId = expectedChannelId,
                    nextFormat = nextFormat,
                    useExt = useExt,
                    overrideUrl = altUrl,
                )
                return
            }
            tileSlot?.let {
                multiView.handleTerminalTileError(
                    it, expectedGen, expectedChannelId, httpCode, failureMessage, classifiedCode, tileTransport,
                )
            }
            return
        }

        if (slotIndex != 0 || !_uiState.value.singlePlayer.isSinglePlayerOpen || state == null || !hasSlot0) return
        val curTarget = activeTarget
        val slot0 = slot0Handle()

        if (curTarget is ActivePlaybackTarget.JellyfinItemTarget &&
            !curTarget.usingTranscode &&
            !state.jellyfinTranscodeFallbackAttempted &&
            JellyfinClient.shouldFallbackToTranscode(
                errorCode = event.rawErrorCode,
                httpCode = httpCode,
                isUnrecognizedFormat = isUnrecognizedFormat,
                isAudioErr = isAudioErr,
                audioRetryAttempted = state.audioExtensionRetryAttempted,
            )
        ) {
            slot0.markJellyfinTranscodeFallbackAttempted()
            val resumePos = slot0.currentPositionMs()?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET
            val expectedSessionGen = jellyfin.jellyfinSessionGen.get()
            val jfClient = jellyfin.client
            showToast(str(VmStringKey.JELLYFIN_TRANSCODE_FALLBACK))
            parentScope.launch {
                val cfg = withContext(ioDispatcher) { jellyfinSecretStore.getJellyfinConfig() }
                if (!cfg.isConfigured || jellyfin.jellyfinSessionGen.get() != expectedSessionGen || jfClient == null) return@launch
                val ffmpegOk = playbackEngine.supportsJellyfinFfmpegAudio()
                val transcodePlan = runSuspendCatching {
                    withContext(ioDispatcher) {
                        val caps = storePlatform.deviceCapabilities()
                        SyncRequests.run {
                            jfClient.fetchPlaybackPlanAsync(
                                config = cfg,
                                itemId = curTarget.item.id,
                                forceTranscode = true,
                                deviceName = jellyfinDeviceName(),
                                deviceCapabilities = caps,
                                ffmpegAudioAvailable = ffmpegOk,
                            )
                        }
                    }
                }.getOrNull()
                val liveState = slotState0()
                if (transcodePlan?.transcodeHlsUrl != null &&
                    liveState != null &&
                    liveState.prepGen == expectedGen &&
                    jellyfin.jellyfinSessionGen.get() == expectedSessionGen &&
                    activeTarget === curTarget
                ) {
                    if (curTarget.plan.playSessionId != transcodePlan.playSessionId) {
                        stopActiveJellyfinSessionIfNeeded(
                            target = curTarget,
                            posMs = resumePos.takeIf { it != PlaybackConstants.TIME_UNSET && it >= 0L } ?: 0L,
                            isPaused = true,
                        )
                    }
                    val upgraded = curTarget.copy(plan = transcodePlan, usingTranscode = true)
                    activeTarget = upgraded
                    _uiState.update { cur ->
                        cur.copy(singlePlayer = cur.singlePlayer.copy(isJellyfinTranscoding = true, isBuffering = true, errorMessage = null, errorCode = PlaybackErrorCode.NONE))
                    }
                    startJellyfinSlotPlayback(
                        upgraded,
                        preferExtAudio = true,
                        initialStartPositionMs = resumePos,
                        preserveTrackOverrides = true,
                    )
                } else if (activeTarget === curTarget) {
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = failureMessage,
                                errorCode = classifiedCode,
                                isDecoderFailure = decoderFailure,
                                lastFailureHttpCode = httpCode,
                            )
                        )
                    }
                }
            }
            return
        }

        fun launchFenced(waitMs: Long, block: (PlayerSlotState) -> Unit) {
            errorRecoveryJob?.cancel()
            errorRecoveryJob = parentScope.launch {
                if (waitMs > 0L) delay(waitMs)
                val liveState = slotState0() ?: return@launch
                if (isHostForeground &&
                    playbackEngine.hasSlot(0) &&
                    (liveState.playWhenReady || pausedByAfrResync || (wasAfrPaused && !_uiState.value.singlePlayer.isPaused)) &&
                    liveState.prepGen == expectedGen &&
                    liveState.channelId == expectedChannelId &&
                    _uiState.value.singlePlayer.isSinglePlayerOpen
                ) {
                    block(liveState)
                }
            }
        }

        when (disp) {
            PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY -> {
                val altFmt = state.format.alternateLiveFormat()
                val altUrl = if (curTarget is ActivePlaybackTarget.LiveChannel) {
                    StreamUrlResolver.alternateXtreamLiveUrl(state.currentStreamUrl)
                } else null
                slot0.markFormatFlipAttempted()
                val keepDnsIdx = singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, s, s.preferExtensionAudio, altFmt, keepDnsIdx, true, altUrl)
                }
            }
            PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY -> {
                val useExt = if (isAudioErr) true else state.preferExtensionAudio
                if (isAudioErr) slot0.markAudioExtensionRetryAttempted()
                if (event.isCodecResourceExhausted) slot0.markCodecRetryAttempted()
                val keepDnsIdx = singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, s, useExt, s.format, keepDnsIdx, true, preservedFlippedLiveUrl(curTarget, s))
                }
            }
            PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF -> {
                if (curTarget is ActivePlaybackTarget.JellyfinItemTarget ||
                    curTarget is ActivePlaybackTarget.PlexItemTarget ||
                    curTarget is ActivePlaybackTarget.CatchupProgram ||
                    curTarget is ActivePlaybackTarget.ReplayVod ||
                    curTarget is ActivePlaybackTarget.IptvVodItem
                ) {
                    if (curTarget !is ActivePlaybackTarget.JellyfinItemTarget &&
                        curTarget !is ActivePlaybackTarget.PlexItemTarget
                    ) {
                        val srcId = _uiState.value.singlePlayer.activeSourceId
                        val candidates = withPlaybackSecrets(srcId) { StreamUrlResolver.resolveXtreamBaseCandidates(it) }
                        if (candidates == null) {
                            if (playbackEngine.hasSlot(0)) slot0Handle().stop(clearItems = false)
                            _uiState.update {
                                it.copy(
                                    singlePlayer = it.singlePlayer.copy(
                                        isBuffering = false,
                                        errorMessage = failureMessage,
                                        errorCode = classifiedCode,
                                        isDecoderFailure = decoderFailure,
                                    )
                                )
                            }
                            return
                        }
                        val nextDnsIndex = singlePlayerBackupDnsIndex + 1
                        if (nextDnsIndex < candidates.size) {
                            launchFenced(delayMs) { s ->
                                showToast(str(VmStringKey.ERR_SWITCHING_BACKUP_DNS))
                                startTargetPlaybackAtDnsIndex(curTarget, s, s.preferExtensionAudio, StreamFormat.AUTO, nextDnsIndex, false)
                            }
                            return
                        }
                    }
                    val backoffMs = delayMs.coerceAtLeast(1_500L)
                    val keepDnsIdx = singlePlayerBackupDnsIndex
                    launchFenced(backoffMs) { s ->
                        startTargetPlaybackAtDnsIndex(
                            target = curTarget,
                            state = s,
                            preferExtAudio = s.preferExtensionAudio,
                            forcedFormat = s.format,
                            backupDnsIndex = keepDnsIdx,
                            preserveTrackOverrides = curTarget !is ActivePlaybackTarget.JellyfinItemTarget &&
                                curTarget !is ActivePlaybackTarget.PlexItemTarget,
                        )
                    }
                    return
                }
                val srcId = _uiState.value.singlePlayer.activeSourceId
                val candidates = if (srcId == "jellyfin" || srcId == "plex") {
                    emptyList()
                } else {
                    withPlaybackSecrets(srcId) { StreamUrlResolver.resolveXtreamBaseCandidates(it) }
                }
                if (candidates == null) {
                    if (playbackEngine.hasSlot(0)) slot0Handle().stop(clearItems = false)
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = failureMessage,
                                errorCode = classifiedCode,
                                isDecoderFailure = decoderFailure,
                            )
                        )
                    }
                    return
                }
                val nextDnsIndex = singlePlayerBackupDnsIndex + 1
                if (nextDnsIndex < candidates.size) {
                    launchFenced(delayMs) { s ->
                        showToast(str(VmStringKey.ERR_SWITCHING_BACKUP_DNS))
                        startTargetPlaybackAtDnsIndex(curTarget, s, s.preferExtensionAudio, StreamFormat.AUTO, nextDnsIndex, false)
                    }
                    return
                }
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null) {
                    launchFenced(delayMs) {
                        if (!attemptLivePeerFailover(ch)) {
                            if (playbackEngine.hasSlot(0)) slot0Handle().stop(clearItems = false)
                            _uiState.update {
                                it.copy(
                                    singlePlayer = it.singlePlayer.copy(
                                        isBuffering = false,
                                        errorMessage = failureMessage,
                                        errorCode = classifiedCode,
                                        isDecoderFailure = decoderFailure,
                                        lastFailureHttpCode = httpCode,
                                    )
                                )
                            }
                        }
                    }
                    return
                }
                slot0.stop(clearItems = false)
                _uiState.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = failureMessage,
                            errorCode = classifiedCode,
                            isDecoderFailure = decoderFailure,
                            lastFailureHttpCode = httpCode,
                        )
                    )
                }
            }
            PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT -> {
                val srcId = _uiState.value.singlePlayer.activeSourceId
                if (httpCode != 429 &&
                    curTarget != null &&
                    curTarget !is ActivePlaybackTarget.JellyfinItemTarget &&
                    curTarget !is ActivePlaybackTarget.PlexItemTarget &&
                    srcId != "jellyfin" &&
                    srcId != "plex"
                ) {
                    val candidates = withPlaybackSecrets(srcId) {
                        StreamUrlResolver.resolveXtreamBaseCandidates(it)
                    }.orEmpty()
                    val nextDnsIndex = singlePlayerBackupDnsIndex + 1
                    if (nextDnsIndex < candidates.size) {
                        launchFenced(delayMs) { s ->
                            showToast(str(VmStringKey.ERR_SWITCHING_BACKUP_DNS))
                            startTargetPlaybackAtDnsIndex(curTarget, s, s.preferExtensionAudio, StreamFormat.AUTO, nextDnsIndex, false)
                        }
                        return
                    }
                }
                val msg = if (httpCode == 429) {
                    str(VmStringKey.ERR_RATE_LIMIT_RETRYING, delayMs / 1000L)
                } else {
                    str(VmStringKey.ERR_STREAM_INTERRUPTED_RETRYING, delayMs / 1000L)
                }
                showToast(msg)
                val keepDnsIdx = singlePlayerBackupDnsIndex
                launchFenced(delayMs) { s ->
                    startTargetPlaybackAtDnsIndex(curTarget, s, s.preferExtensionAudio, s.format, keepDnsIdx, true, preservedFlippedLiveUrl(curTarget, s))
                }
            }
            PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE,
            PlaybackEventDisposition.FALLBACK_SINGLE_VIEW -> {
                slot0.stop(clearItems = false)
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null && httpCode != 429) {
                    feedHealthStore.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = storePlatform.currentTimeMs())
                    _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
                }
                _uiState.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = failureMessage,
                            errorCode = classifiedCode,
                            isDecoderFailure = decoderFailure,
                            lastFailureHttpCode = httpCode,
                        )
                    )
                }
            }
        }
    }

    private fun findNextPeer(current: ChannelEntity): ChannelEntity? {
        val state = _uiState.value
        val projected = enabledChannelsById[current.channelId] ?: current
        val explicitBackupId = state.channelPrefs[current.channelId]?.backupChannelId?.trim().orEmpty()
        if (explicitBackupId.isNotEmpty() && explicitBackupId !in singleSessionTriedChannelIds) {
            val explicitMatch = state.allEnabledChannels.firstOrNull {
                it.channelId == explicitBackupId && allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (explicitMatch != null) return explicitMatch
        }
        val sourceTypeById = state.sources.associate { it.id to it.sourceType }
        val sp = state.singlePlayer
        val sortedOpts = sp.feedOptions
            .filter { it.channelId !in singleSessionTriedChannelIds }
            .sortedWith(compareBy<GameFeedOption>(
                { feedHealthStore.healthTier(it.channelId).first },
                { sp.gameId == null && enabledChannelsById[it.channelId]?.canonicalKey != projected.canonicalKey },
                { enabledChannelsById[it.channelId]?.let { ch -> reliability.penalty(ch.sourceId) } ?: 0 },
            ))
        for (opt in sortedOpts) {
            val match = state.allEnabledChannels.firstOrNull {
                it.channelId == opt.channelId && allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (match != null && ChannelGrouping.allowsAutomaticPeer(projected, match) &&
                !DispatcharrFailoverPolicy.isRedundantHop(current, match, sourceTypeById)
            ) return match
        }
        val idx = sports.catalogIndex ?: return null
        return idx.getFailoverPeers(
            ch = projected,
            triedIds = singleSessionTriedChannelIds,
            providerPenalties = providerHealth.value.mapValues { it.value.penalty },
            healthTiers = feedHealthStore.healthSnapshot(),
            verifiedStats = state.verifiedStreamStats,
        ).mapNotNull { enabledChannelsById[it.channelId] }.firstOrNull {
            ChannelGrouping.allowsAutomaticPeer(projected, it) &&
            allowsChannelWithPrefs(it, state.parent, state.channelPrefs) &&
                !DispatcharrFailoverPolicy.isRedundantHop(current, it, sourceTypeById)
        }
    }

    // ==================== LOCAL MULTI-VIEW ====================

    fun setMultiViewLayout(layout: String) = multiView.setMultiViewLayout(layout)
    fun autoFillMultiView() = multiView.autoFillMultiView()
    fun assignMultiViewChannels(requested: List<ChannelEntity>) = multiView.assignMultiViewChannels(requested)

    fun addGameToMultiView(game: GameEventItem, feedIndex: Int) {
        val state = _uiState.value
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
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested,
            allEnabledChannels = state.allEnabledChannels.filter { it.channelId !in state.unhealthyChannelIds && allowsChannelWithPrefs(it) },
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
    private fun releaseMultiViewSlotsOnly() = multiView.releaseMultiViewSlotsOnly()
    fun releaseMultiViewPlayers() = multiView.releaseMultiViewPlayers()
    fun promoteMultiViewTileToFullscreen(tileIndex: Int) = multiView.promoteMultiViewTileToFullscreen(tileIndex)
    fun returnToMultiView() = multiView.returnToMultiView()
    fun saveCurrentMultiViewPreset(name: String) = multiView.saveCurrentMultiViewPreset(name)
    fun loadMultiViewPreset(preset: MultiViewPresetEntity) = multiView.loadMultiViewPreset(preset)
    fun deleteMultiViewPreset(id: String) = multiView.deleteMultiViewPreset(id)

    // ==================== SETTINGS, QR SETUP & BACKUP ====================

    fun setUseDeviceLocalTimezone(useLocal: Boolean) {
        prefs.edit { putBoolean("use_device_local_timezone", useLocal) }
        _uiState.update { it.copy(useDeviceLocalTimezone = useLocal) }
    }

    fun setManualTimezoneId(tzId: String) {
        prefs.edit { putString("manual_timezone_id", tzId) }
        _uiState.update { it.copy(manualTimezoneId = tzId) }
    }

    fun setUse24HourTime(use24h: Boolean) {
        prefs.edit { putBoolean("use_24h_time", use24h) }
        _uiState.update { it.copy(use24HourTime = use24h) }
    }

    fun setAutoResumeLastChannel(enabled: Boolean) {
        prefs.edit { putBoolean("auto_resume_last_channel", enabled) }
        _uiState.update { it.copy(autoResumeLastChannel = enabled) }
    }

    fun setDefaultUserAgent(ua: String) {
        val sanitized = StreamUrlResolver.sanitizeHeaderValue(ua).trim()
        val clean = if (sanitized.isBlank()) {
            StreamUrlResolver.DEFAULT_USER_AGENT
        } else {
            UserAgentPresets.normalizeUpgradedUserAgent(sanitized)
        }
        prefs.edit { putString("default_user_agent", clean) }
        _uiState.update { it.copy(defaultUserAgent = clean) }
        showToast(str(VmStringKey.ERR_DEFAULT_UA_UPDATED))
    }

    fun setMultiViewDecoderCap(cap: Int) = multiView.setMultiViewDecoderCap(cap)
    private fun reschedulePeriodicSyncAsync(forceUpdate: Boolean = true) = sync.reschedulePeriodicSyncAsync(forceUpdate)
    fun setBgSyncEnabled(enabled: Boolean) = sync.setBgSyncEnabled(enabled)
    fun setBgSyncScope(scope: BackgroundSyncScope) = sync.setBgSyncScope(scope)
    fun setSyncOnLaunch(enabled: Boolean) = sync.setSyncOnLaunch(enabled)
    fun setSyncOnMetered(enabled: Boolean) = sync.setSyncOnMetered(enabled)
    fun setEpgRefreshIntervalHours(hours: Int) = sync.setEpgRefreshIntervalHours(hours)
    fun setStartupCatalogCacheEnabled(enabled: Boolean) = sync.setStartupCatalogCacheEnabled(enabled)
    fun clearStartupCatalogCache() = sync.clearStartupCatalogCache()
    private fun clearStartupCacheSilently() = sync.clearStartupCacheSilently()
    private fun scheduleStartupCatalogCacheSave() = sync.scheduleStartupCatalogCacheSave()

    fun setAfrMode(mode: AfrMode) {
        prefs.edit { putString("afr_mode", mode.name) }
        _uiState.update { it.copy(afrMode = mode) }
        val activeCh = _uiState.value.singlePlayer.activeChannelId.takeIf { it.isNotEmpty() }
        if (playbackEngine.hasSlot(0)) {
            playbackEngine.applyLiveSettings(0, currentEngineConfig(activeCh), _uiState.value.singlePlayer.aspectMode)
        }
    }

    fun setAfrSwitchDelayMs(delayMs: Int) {
        val safe = delayMs.coerceIn(0, 3000)
        prefs.edit { putInt("afr_switch_delay_ms", safe) }
        _uiState.update { it.copy(afrSwitchDelayMs = safe) }
    }

    fun setLiveBufferProfile(profile: LiveBufferProfile) {
        prefs.edit { putString("live_buffer_profile", profile.name) }
        _uiState.update { it.copy(liveBufferProfile = profile) }
    }

    fun setAudioOutputMode(mode: AudioOutputMode) {
        prefs.edit { putString("audio_output_mode", mode.name) }
        _uiState.update { it.copy(audioOutputMode = mode) }
    }

    fun setVideoDecoderMode(mode: VideoDecoderMode) {
        prefs.edit { putString("video_decoder_mode", mode.name) }
        _uiState.update { it.copy(videoDecoderMode = mode) }
    }

    fun setAbrPolicy(policy: AbrPolicy) {
        prefs.edit { putString("abr_policy", policy.name) }
        _uiState.update { it.copy(abrPolicy = policy) }
        val activeCh = _uiState.value.singlePlayer.activeChannelId.takeIf { it.isNotEmpty() }
        if (playbackEngine.hasSlot(0)) {
            playbackEngine.applyLiveSettings(0, currentEngineConfig(activeCh), _uiState.value.singlePlayer.aspectMode)
        }
    }

    fun setTunneledPlayback(enabled: Boolean) {
        prefs.edit { putBoolean("tunneled_playback", enabled) }
        _uiState.update { it.copy(tunneledPlayback = enabled) }
        val activeCh = _uiState.value.singlePlayer.activeChannelId.takeIf { it.isNotEmpty() }
        if (playbackEngine.hasSlot(0)) {
            playbackEngine.applyLiveSettings(0, currentEngineConfig(activeCh), _uiState.value.singlePlayer.aspectMode)
        }
    }

    fun setAudioSyncOffsetMs(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(-1000, 1000)
        prefs.edit { putInt("audio_sync_offset_ms", clamped) }
        _uiState.update { it.copy(audioSyncOffsetMs = clamped) }
        val st = _uiState.value
        val activeCh = when {
            st.singlePlayer.isSinglePlayerOpen -> st.singlePlayer.activeChannelId
            st.guidePreviewChannelId != null -> st.guidePreviewChannelId
            else -> null
        }
        val chOverride = activeCh?.let { st.channelPrefs[it]?.audioOffsetMs }?.takeIf { it != 0 }
        playbackEngine.updateAudioSyncOffsetMs(chOverride ?: clamped)
    }

    fun setStereoDownmix(enabled: Boolean) {
        prefs.edit { putBoolean("stereo_downmix", enabled) }
        _uiState.update { it.copy(stereoDownmix = enabled) }
    }

    fun setBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        prefs.edit { putString("broadcast_loudness_mode", mode.name) }
        playbackEngine.updateBroadcastLoudnessMode(mode)
        _uiState.update { it.copy(broadcastLoudnessMode = mode) }
    }

    fun setAfrScope(scope: AfrScope) {
        prefs.edit { putString("afr_scope", scope.name) }
        _uiState.update { it.copy(afrScope = scope) }
    }

    fun setAutoPlayNextEpisode(enabled: Boolean) {
        prefs.edit { putBoolean("auto_play_next_episode", enabled) }
        _uiState.update { it.copy(autoPlayNextEpisode = enabled) }
    }

    fun setPreferredVodAudioLang(langCode: String) {
        val norm = VodTrackMatcher.normalizeLanguageCode(langCode)
        prefs.edit { putString("preferred_vod_audio_lang", norm) }
        _uiState.update { it.copy(preferredVodAudioLang = norm) }
    }

    fun setPreferredVodSubtitleLang(langCode: String) {
        val norm = VodTrackMatcher.normalizeLanguageCode(langCode)
        prefs.edit { putString("preferred_vod_subtitle_lang", norm) }
        _uiState.update { it.copy(preferredVodSubtitleLang = norm) }
    }

    private fun persistEnabledAppModules(modules: EnabledAppModules, configured: Boolean = true) {
        ModuleGatingPolicy.persistModules(prefs, modules, configured)
    }

    fun setEnabledAppModules(next: EnabledAppModules) {
        if (_uiState.value.isMutationRestricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val normalized = next.ensureValidSelection()
        if (normalized != next) {
            showToast(str(VmStringKey.MODULES_AT_LEAST_ONE_REQUIRED))
        }
        val prev = _uiState.value.enabledModules
        persistEnabledAppModules(normalized, configured = true)
        _uiState.update { cur ->
            val provisionallyUpdated = cur.copy(
                enabledModules = normalized,
                modulesConfigured = true,
                iptvVodEnabled = normalized.iptvVod,
            )
            val showVod = provisionallyUpdated.showOnDemandTab
            val nextSection = resolveEnabledSection(cur.activeSection, normalized, showOnDemandTab = showVod)
            val nextOnDemandKey = when {
                !showVod -> ""
                cur.selectedOnDemandSourceKey == "plex" && !normalized.plex -> ""
                cur.selectedOnDemandSourceKey == "jellyfin" && !normalized.jellyfin -> ""
                cur.selectedOnDemandSourceKey.isNotBlank() &&
                    cur.selectedOnDemandSourceKey != "plex" &&
                    cur.selectedOnDemandSourceKey != "jellyfin" &&
                    !normalized.iptvVod -> ""
                else -> cur.selectedOnDemandSourceKey
            }
            provisionallyUpdated.copy(
                activeSection = nextSection,
                selectedOnDemandSourceKey = nextOnDemandKey,
            )
        }
        storePlatform.onEnabledAppModulesChanged(normalized)
        applyModuleTransitionEffects(prev = prev, normalized = normalized)
    }

    private fun applyModuleTransitionEffects(
        prev: EnabledAppModules,
        normalized: EnabledAppModules,
    ) {
        val curActiveTarget = activeTarget
        if (!normalized.iptvLive && prev.iptvLive) {
            sync.shutdownForModuleDisabled()
            releaseMultiViewPlayers()
            stopGuidePreview()
            epgReloadJob?.cancel()
            epgReloadJob = null
            guideHealthJob?.cancel()
            guideHealthJob = null
            replayGuideLoadJob?.cancel()
            replayGuideLoadJob = null
            reclassifyJob?.cancel()
            reclassifyJob = null
            uxPersonalization.dismissCatchupDiagnostics()
            tvHomeChannelSyncJob?.cancel()
            tvHomeChannelSyncJob = null
            tvHomeWatchNextJob?.cancel()
            tvHomeWatchNextJob = null
            zapDebounceJob?.cancel()
            zapDebounceJob = null
            errorRecoveryJob?.cancel()
            errorRecoveryJob = null
            stallWatchdogJob?.cancel()
            stallWatchdogJob = null
            reminders.stopWatcher()
            if (curActiveTarget is ActivePlaybackTarget.LiveChannel ||
                curActiveTarget is ActivePlaybackTarget.CatchupProgram ||
                curActiveTarget is ActivePlaybackTarget.ReplayVod
            ) {
                closeSinglePlayer()
            }
        }
        if (!normalized.effectiveSports && prev.effectiveSports) {
            sports.shutdownForModuleDisabled()
        }
        if (!normalized.effectiveDvr && prev.effectiveDvr) {
            dvr.shutdownForModuleDisabled()
        }
        if (!normalized.iptvVod && prev.iptvVod) {
            vod.resetForDisabled()
            uxPersonalization.cancelTmdbEnrichment()
            if (curActiveTarget is ActivePlaybackTarget.IptvVodItem) {
                closeSinglePlayer()
            }
        }
        if (!normalized.jellyfin && prev.jellyfin) {
            jellyfin.shutdownForModuleDisabled()
            if (curActiveTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                closeSinglePlayer()
            }
        }
        if (!normalized.plex && prev.plex) {
            cancelPendingPlexDownloadResolveJobs()
            plexController.shutdownForModuleDisabled()
            if (curActiveTarget is ActivePlaybackTarget.PlexItemTarget) {
                closeSinglePlayer()
            }
        }

        if (normalized.iptvLive && !prev.iptvLive) {
            multiView.startDecoderCapProbe()
            launchStartupCatalogCacheLoad()
            sync.startDispatcharrWatcherIfNeeded()
            parentScope.launch {
                reloadCatalogFromDb()
                maybeSyncOnLaunch()
            }
        }
        if (normalized.effectiveSports && !prev.effectiveSports) {
            parentScope.launch {
                sports.bootstrap()
                refreshSportsData(force = false)
            }
        }
        if (normalized.effectiveDvr && !prev.effectiveDvr) {
            parentScope.launch(ioDispatcher) {
                val smbCfg = runCatching { smbSecretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                if (smbCfg.isConfigured && _uiState.value.smbDvr.enabled) {
                    dvr.syncSharedNasDvrLibrary(silent = true)
                }
            }
        }
        if (normalized.jellyfin && !prev.jellyfin) {
            parentScope.launch(ioDispatcher) {
                val cfg = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                withContext(mainImmediate) {
                    _uiState.update { it.copy(jellyfin = jellyfinConfigToUiState(cfg, it.jellyfin)) }
                }
                syncJellyfinArtworkAuth(cfg)
            }
        }
        if (normalized.plex && !prev.plex) {
            parentScope.launch(ioDispatcher) {
                plexController.initializeFromStore()
                vodDownloadController.refreshPlexSmartRules(_uiState.value.activeProfile.id)
            }
        }
        reschedulePeriodicSyncAsync(forceUpdate = true)
    }

    private fun applyLiveAvEngineSettingsIfOpen() {
        val st = _uiState.value
        if (st.singlePlayer.isSinglePlayerOpen && playbackEngine.hasSlot(0)) {
            playbackEngine.applyLiveSettings(
                slotId = 0,
                config = currentEngineConfig(st.singlePlayer.activeChannelId),
                aspectMode = st.singlePlayer.aspectMode,
            )
        }
    }

    fun setDoviProfile7Mode(mode: DoviProfile7Mode) {
        prefs.edit { putString("dovi_profile7_mode", mode.name) }
        _uiState.update { it.copy(doviProfile7Mode = mode) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPgsHdrBrightnessPercent(percent: Int) {
        val clamped = percent.coerceIn(
            PlayerEngineConfig.MIN_PGS_HDR_BRIGHTNESS_PERCENT,
            PlayerEngineConfig.MAX_PGS_HDR_BRIGHTNESS_PERCENT,
        )
        prefs.edit { putInt("pgs_hdr_brightness_percent", clamped) }
        _uiState.update { it.copy(pgsHdrBrightnessPercent = clamped) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setUseLibassForAss(enabled: Boolean) {
        prefs.edit { putBoolean("use_libass_for_ass", enabled) }
        _uiState.update { it.copy(useLibassForAss = enabled) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setForceTrueHdPassthrough(enabled: Boolean) {
        prefs.edit { putBoolean("force_truehd_passthrough", enabled) }
        _uiState.update { it.copy(forceTrueHdPassthrough = enabled) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPlexAudioPassthroughCodecs(codecs: Set<PlexAudioPassthroughCodec>) {
        val encoded = codecs.map { it.name }.toSet()
        prefs.edit { putStringSet("plex_audio_passthrough_codecs", encoded) }
        _uiState.update { it.copy(plexAudioPassthroughCodecs = codecs.toSet()) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPlexSubtitlePolicy(policy: PlexSubtitlePolicy) {
        prefs.edit { putString("plex_subtitle_policy", policy.name) }
        _uiState.update { it.copy(plexSubtitlePolicy = policy) }
        applyLiveAvEngineSettingsIfOpen()
    }

    fun setPreviewInGuide(enabled: Boolean) {
        prefs.edit { putBoolean("preview_in_guide", enabled) }
        _uiState.update { it.copy(previewInGuide = enabled) }
        if (!enabled) stopGuidePreview()
    }

    fun setAutoPreviewInGuide(enabled: Boolean) {
        prefs.edit { putBoolean("auto_preview_in_guide", enabled) }
        _uiState.update { it.copy(autoPreviewInGuide = enabled) }
    }

    fun setShowCornerClock(enabled: Boolean) {
        prefs.edit { putBoolean("show_corner_clock", enabled) }
        _uiState.update { it.copy(showCornerClock = enabled) }
    }

    fun setInvertChannelUpDown(enabled: Boolean) {
        prefs.edit { putBoolean("invert_ch_up_down", enabled) }
        _uiState.update { it.copy(invertChannelUpDown = enabled) }
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit { putString("theme_mode", mode.prefValue) }
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun setThemeLightStartMin(minuteOfDay: Int) {
        val clamped = ((minuteOfDay % 1440) + 1440) % 1440
        prefs.edit { putInt("theme_light_start_min", clamped) }
        _uiState.update { it.copy(themeLightStartMin = clamped) }
    }

    fun setThemeDarkStartMin(minuteOfDay: Int) {
        val clamped = ((minuteOfDay % 1440) + 1440) % 1440
        prefs.edit { putInt("theme_dark_start_min", clamped) }
        _uiState.update { it.copy(themeDarkStartMin = clamped) }
    }

    fun setAppLanguage(tag: String) {
        val normalized = localeHost.normalizeLanguageTag(tag)
        localeHost.writeStoredLanguageTag(normalized)
        _uiState.update { cur -> cur.copy(appLanguageTag = normalized) }
        if (!_uiState.value.isSyncing) {
            val cur = _uiState.value
            sync.publishSyncStatusText(computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size))
        }
        lan.setDefaultLanguage(normalized.ifEmpty { localeHost.activeLocaleTag() })
        localeHost.applyApplicationLocale(normalized)
        scheduleTvHomeChannelSync()
    }

    fun setLiveTimeshiftSeconds(sec: Int) {
        val clamped = LiveTimeshiftPolicy.clamp(sec)
        prefs.edit { putInt("live_timeshift_sec", clamped) }
        storePlatform.clearLiveTimeshiftCache()
        _uiState.update { it.copy(liveTimeshiftSec = clamped) }
    }

    fun getLiveBehindOffsetMs(): Long =
        if (playbackEngine.hasSlot(0)) slot0Handle().liveBehindOffsetMs() else 0L

    fun jumpToLiveEdgeSinglePlayer() {
        val handled = playbackEngine.hasSlot(0) && slot0Handle().jumpToLiveEdge()
        if (!handled) {
            retryCurrentStream(resumePlayback = true)
        }
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(isPaused = false)) }
    }

    fun setRemoteKeyBindings(bindings: RemoteKeyBindings) {
        val encoded = prefJson.encodeToString(bindings)
        prefs.edit { putString("remote_key_bindings_json", encoded) }
        _uiState.update { it.copy(remoteKeyBindings = bindings) }
    }

    fun resetRemoteKeyBindings() = setRemoteKeyBindings(RemoteKeyBindings())

    fun setCaptionStyle(style: CaptionStylePrefs) = uxPersonalization.setCaptionStyle(style)
    fun setVodCaptionOffsetMs(offsetMs: Long) = uxPersonalization.setVodCaptionOffsetMs(offsetMs)
    fun resetCaptionStyle() = uxPersonalization.resetCaptionStyle()

    fun setShowStatsForNerds(show: Boolean) {
        _uiState.update { it.copy(showStatsForNerds = show) }
    }

    fun toggleStatsForNerds() {
        _uiState.update { it.copy(showStatsForNerds = !it.showStatsForNerds) }
    }

    fun setTvPipEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("tv_pip_enabled", enabled) }
        _uiState.update { it.copy(tvPipEnabled = enabled) }
    }

    fun setBgAudioEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("bg_audio_enabled", enabled) }
        _uiState.update { it.copy(bgAudioEnabled = enabled) }
        if (!enabled && playbackServiceHook.isRunning) {
            backgroundLiveAudioActive = false
            playbackServiceHook.stop()
        }
    }

    /** D-20 (Desktop): inactivity re-lock delay in minutes ([ParentalIdleRelockPolicy.OPTIONS_MIN]; 0 = off). */
    fun setParentalIdleRelockMinutes(minutes: Int) {
        if (_uiState.value.isMutationRestricted) return
        val clean = ParentalIdleRelockPolicy.clamp(minutes)
        prefs.edit { putInt(ParentalIdleRelockPolicy.PREF_KEY, clean) }
        _uiState.update { it.copy(parentalIdleRelockMinutes = clean) }
    }

    fun setBiometricParentalEnabled(enabled: Boolean) {
        if (_uiState.value.isMutationRestricted) return
        if (!enabled) {
            prefs.edit { putBoolean("biometric_parental_enabled", false) }
            _uiState.update { it.copy(biometricParentalEnabled = false) }
            parentScope.launch(ioDispatcher) { storePlatform.deleteBiometricKey() }
            return
        }
        parentScope.launch {
            val enrolled = withContext(ioDispatcher) { storePlatform.enrollBiometricKey() }
            if (_uiState.value.isMutationRestricted) return@launch
            if (enrolled) {
                prefs.edit { putBoolean("biometric_parental_enabled", true) }
                _uiState.update { it.copy(biometricParentalEnabled = true) }
            } else {
                prefs.edit { putBoolean("biometric_parental_enabled", false) }
                _uiState.update { it.copy(biometricParentalEnabled = false) }
                showToast(str(VmStringKey.PARENTAL_BIOMETRIC_UNAVAILABLE))
            }
        }
    }

    fun handleBiometricKeyInvalidated() {
        prefs.edit { putBoolean("biometric_parental_enabled", false) }
        _uiState.update { it.copy(biometricParentalEnabled = false) }
        parentScope.launch(ioDispatcher) { storePlatform.deleteBiometricKey() }
    }

    fun setStrictHttpsCredentials(enabled: Boolean) {
        if (_uiState.value.isMutationRestricted) return
        prefs.edit { putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, enabled) }
        storePlatform.syncStrictHttpsPref(enabled)
        _uiState.update { it.copy(strictHttpsCredentials = enabled) }
    }

    private fun reprojectForDisplaySettings() {
        val st = _uiState.value
        val raw = latestRawEnabledChannels.get().ifEmpty { st.allEnabledChannels }
        parentScope.launch {
            projectCatalogOffMain(
                sources = st.sources,
                rawAllEnabled = raw,
                rebuildEpgAndSports = true,
            )
        }
    }

    fun setAllowedCountries(codes: Set<String>) {
        val normalized = CountryChannelFilter.normalizeAllowedSet(codes)
        prefs.edit { putStringSet("allowed_countries", HashSet(normalized)) }
        _uiState.update { it.copy(allowedCountries = normalized) }
        reprojectForDisplaySettings()
    }

    fun toggleAllowedCountry(code: String) {
        val norm = code.trim().uppercase()
        if (norm.isEmpty()) return
        val cur = _uiState.value.allowedCountries
        val next = if (norm in cur) cur - norm else cur + norm
        setAllowedCountries(next)
    }

    fun setCountryFilterIncludeUntagged(include: Boolean) {
        prefs.edit { putBoolean("country_filter_include_untagged", include) }
        _uiState.update { it.copy(countryFilterIncludeUntagged = include) }
        reprojectForDisplaySettings()
    }

    fun setCountryFilterMode(mode: CountryFilterMode) {
        prefs.edit { putString("country_filter_mode", mode.name) }
        _uiState.update { it.copy(countryFilterMode = mode) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("title_optimizer_enabled", enabled) }
        _uiState.update { it.copy(titleOptimizerEnabled = enabled) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerStripCountryPrefixes(strip: Boolean) {
        prefs.edit { putBoolean("title_optimizer_strip_country", strip) }
        _uiState.update { it.copy(titleOptimizerStripCountryPrefixes = strip) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerWords(words: List<String>) {
        val normalized = TitleOptimizer.normalizeWords(words)
        prefs.edit { putString("title_optimizer_words_json", prefJson.encodeToString(normalized)) }
        _uiState.update { it.copy(titleOptimizerWords = normalized) }
        reprojectForDisplaySettings()
    }

    fun resetTitleOptimizerWords() {
        prefs.edit { remove("title_optimizer_words_json") }
        _uiState.update { it.copy(titleOptimizerWords = TitleOptimizer.DEFAULT_WORDS) }
        reprojectForDisplaySettings()
    }

    private fun buildLanPlaylistEditorHandler(): LanPlaylistEditorHandler = LanPlaylistEditorHandler(
        isParentalRestricted = { _uiState.value.isMutationRestricted },
        loadCatalogSnapshot = {
            withContext(ioDispatcher) {
                val activeProfileId = _uiState.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
                val sourcesById = db.playlistSourceDao().getAll().associateBy { it.id }
                val rawChannels = db.channelDao().getAllEnabledChannels()
                val chPrefsById = db.channelPrefDao().getAll().associateBy { it.channelId }
                val groupPrefsByKey = db.groupPrefDao().getAll().associateBy { it.groupKey }
                val favIds = db.favoriteDao().getAllIds(activeProfileId).toHashSet()
                val verifiedMap = _uiState.value.verifiedStreamStats
                val extraHosts = buildExtraEpgDisplayHosts()
                val extraEpgs = db.extraEpgSourceDao().getAll().map { e ->
                    EditorExtraEpgItem(
                        id = e.id,
                        name = e.name,
                        displayHost = extraHosts[e.id].orEmpty(),
                        enabled = e.enabled,
                        programCount = e.programCount,
                        lastError = e.lastError.orEmpty(),
                    )
                }
                val editorChannels = rawChannels.map { ch ->
                    val cp = chPrefsById[ch.channelId]
                    val badge = verifiedMap[ch.channelId]
                        ?.takeIf { it.titleHash == ch.title.hashCode() }
                        ?.let(storePlatform::formatVerifiedBadge)
                        .orEmpty()
                    EditorChannelItem(
                        channelId = ch.channelId,
                        sourceId = ch.sourceId,
                        sourceName = sourcesById[ch.sourceId]?.name ?: ch.sourceId,
                        title = ch.title,
                        rawGroup = ch.rawGroup,
                        bucket = ch.bucket,
                        tvgId = ch.tvgId,
                        canonicalKey = ch.canonicalKey,
                        hidden = cp?.hidden == true,
                        favorite = ch.channelId in favIds,
                        customTitle = cp?.customTitle.orEmpty(),
                        customGroup = cp?.customGroup.orEmpty(),
                        customTvgId = cp?.customEpgTvgId.orEmpty(),
                        backupChannelId = cp?.backupChannelId.orEmpty(),
                        heightPx = ch.heightPx,
                        fpsTier = ch.fpsTier,
                        verifiedBadge = badge,
                    )
                }
                val groupCounts = HashMap<String, Int>()
                for (ch in editorChannels) {
                    val gk = ch.customGroup.ifBlank { ch.bucket.ifBlank { ch.rawGroup } }
                    if (gk.isNotBlank()) groupCounts[gk] = (groupCounts[gk] ?: 0) + 1
                }
                val allGroupKeys = (groupCounts.keys + groupPrefsByKey.keys).sorted()
                val editorGroups = allGroupKeys.map { gk ->
                    val gp = groupPrefsByKey[gk]
                    EditorGroupItem(
                        groupKey = gk,
                        channelCount = groupCounts[gk] ?: 0,
                        hidden = gp?.hidden == true,
                        sortOrder = gp?.sortOrder ?: 0,
                    )
                }.sortedWith(compareBy({ it.sortOrder }, { it.groupKey }))
                EditorCatalogPayload(channels = editorChannels, groups = editorGroups, extraEpgs = extraEpgs)
            }
        },
        applyChannelEdits = { patches ->
            withContext(ioDispatcher) {
                check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                val activeProfileId = _uiState.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
                var epgTouched = false
                val updatedPrefChannelIds = ArrayList<String>(patches.size)
                val addedFavIds = ArrayList<String>()
                val removedFavIds = ArrayList<String>()
                db.runInWriteTransaction {
                    check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    val prefDao = db.channelPrefDao()
                    val favDao = db.favoriteDao()
                    val nextPrefs = ArrayList<ChannelPrefEntity>(patches.size)
                    val curFavIds = favDao.getAllIds(activeProfileId).toHashSet()
                    var favOrderNext = (favDao.getAll(activeProfileId).maxOfOrNull { it.sortOrder } ?: -1) + 1
                    for (p in patches) {
                        val existing = prefDao.getById(p.channelId) ?: ChannelPrefEntity(channelId = p.channelId)
                        val updatedTvg = p.customTvgId?.trim()?.take(160) ?: existing.customEpgTvgId
                        if (updatedTvg != existing.customEpgTvgId) epgTouched = true
                        nextPrefs.add(
                            existing.copy(
                                hidden = p.hidden ?: existing.hidden,
                                customTitle = p.customTitle?.trim()?.take(120)?.takeIf { it.isNotEmpty() } ?: if (p.customTitle != null) null else existing.customTitle,
                                customGroup = p.customGroup?.trim()?.take(80)?.takeIf { it.isNotEmpty() } ?: if (p.customGroup != null) null else existing.customGroup,
                                customEpgTvgId = updatedTvg,
                                backupChannelId = p.backupChannelId?.trim()?.take(128)?.takeIf { it.isNotEmpty() } ?: if (p.backupChannelId != null) null else existing.backupChannelId,
                            )
                        )
                        updatedPrefChannelIds.add(p.channelId)
                        if (p.favorite == true && p.channelId !in curFavIds) {
                            curFavIds.add(p.channelId)
                            favDao.upsert(
                                FavoriteChannelEntity(
                                    channelId = p.channelId,
                                    addedEpochSec = storePlatform.currentTimeMs() / 1000L,
                                    sortOrder = favOrderNext++,
                                    profileId = activeProfileId,
                                )
                            )
                            addedFavIds.add(p.channelId)
                        } else if (p.favorite == false && p.channelId in curFavIds) {
                            curFavIds.remove(p.channelId)
                            favDao.deleteById(p.channelId, activeProfileId)
                            removedFavIds.add(p.channelId)
                        }
                    }
                    if (nextPrefs.isNotEmpty()) prefDao.upsertAll(nextPrefs)
                }
                for (cid in updatedPrefChannelIds) userSync.recordChannelPrefUpdated(cid)
                for (cid in addedFavIds) userSync.recordFavoriteChange(activeProfileId, cid, deleted = false)
                for (cid in removedFavIds) userSync.recordFavoriteChange(activeProfileId, cid, deleted = true)
                val curSp = _uiState.value.singlePlayer
                if (curSp.isSinglePlayerOpen && curSp.isLiveStream) {
                    val patchForActive = patches.lastOrNull { it.channelId == curSp.activeChannelId }
                    val rawPatchTitle = patchForActive?.customTitle
                    if (rawPatchTitle != null) {
                        val newTitle = rawPatchTitle.trim().take(120)
                        if (newTitle.isNotEmpty()) {
                            _uiState.update { cur ->
                                if (cur.singlePlayer.activeChannelId == curSp.activeChannelId) {
                                    cur.copy(singlePlayer = cur.singlePlayer.copy(title = newTitle))
                                } else cur
                            }
                        }
                    }
                }
                SyncRepository.bumpCatalogRevision()
                if (epgTouched) {
                    withContext(mainImmediate) { rebuildEpgAndSportsIndex() }
                }
                EditorApplyResult(ok = true, updated = patches.size, message = str(VmStringKey.COMMON_DONE))
            }
        },
        applyGroupEdits = { patches ->
            withContext(ioDispatcher) {
                check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                var updatedGroupKeys: List<String> = emptyList()
                db.runInWriteTransaction {
                    check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    val dao = db.groupPrefDao()
                    val existingByKey = dao.getAll().associateBy { it.groupKey }
                    val next = patches.mapNotNull { p ->
                        val key = p.groupKey.trim().take(120)
                        if (key.isEmpty()) return@mapNotNull null
                        val cur = existingByKey[key]
                        GroupPrefEntity(groupKey = key, hidden = p.hidden ?: cur?.hidden ?: false, sortOrder = p.sortOrder ?: cur?.sortOrder ?: 0)
                    }
                    if (next.isNotEmpty()) {
                        dao.upsertAll(next)
                        updatedGroupKeys = next.map { it.groupKey }
                    }
                }
                for (gk in updatedGroupKeys) userSync.recordGroupPrefUpdated(gk)
                SyncRepository.bumpCatalogRevision()
                EditorApplyResult(ok = true, updated = patches.size, message = str(VmStringKey.COMMON_DONE))
            }
        },
        addExtraEpg = { name, url ->
            withContext(ioDispatcher) {
                check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                val cleanUrl = url.trim()
                require(StreamUrlResolver.isSafeHttpUrl(cleanUrl)) { str(VmStringKey.ERR_EPG_URL_INVALID) }
                val cleanName = name.trim().take(64).ifBlank {
                    cleanUrl.toParsedHttpUrlOrNull()?.host ?: str(VmStringKey.SETTINGS_EXTRA_EPG_DEFAULT_NAME)
                }
                val entity = ExtraEpgSourceEntity(
                    id = "xepg_${PlatformCrypto.generateUuid().take(8)}",
                    name = cleanName,
                    epgUrl = "",
                    enabled = true,
                )
                configMutex.withLock {
                    check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    require(db.extraEpgSourceDao().getAll().size < ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                        str(VmStringKey.ERR_LIMIT_EXTRA_EPG_SOURCES, ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES)
                    }
                    secretStore.setExtraEpgUrl(entity.id, cleanUrl)
                    db.extraEpgSourceDao().upsert(entity)
                }
                refreshActiveConfiguredSecrets()
                val hosts = buildExtraEpgDisplayHosts()
                withContext(mainImmediate) { _uiState.update { it.copy(extraEpgDisplayHosts = hosts) } }
                val syncErr = syncExtraEpgSourcesLocked(listOf(entity))
                withContext(mainImmediate) { rebuildEpgAndSportsIndex() }
                syncErr?.let { str(VmStringKey.ERR_EXTRA_EPG_WARNING, it) } ?: str(VmStringKey.ERR_EXTRA_EPG_ADDED, cleanName)
            }
        },
        toggleExtraEpg = { id ->
            if (_uiState.value.isMutationRestricted) {
                throw IllegalStateException(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            }
            toggleExtraEpgSource(id)
        },
        removeExtraEpg = { id ->
            if (_uiState.value.isMutationRestricted) {
                throw IllegalStateException(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            }
            deleteExtraEpgSource(id)
        },
        triggerEpgSync = {
            withContext(ioDispatcher) {
                val summary = syncRepository.syncEpgOnlyEnabledSources(_uiState.value.defaultUserAgent)
                val extraEnabled = db.extraEpgSourceDao().getEnabled()
                val extraErr = if (extraEnabled.isNotEmpty()) syncExtraEpgSourcesLocked(extraEnabled) else null
                withContext(mainImmediate) { rebuildEpgAndSportsIndex() }
                (summary.errorMessages + listOfNotNull(extraErr)).firstOrNull() ?: str(VmStringKey.SETTINGS_BG_SYNC_EPG_DONE)
            }
        },
        resolveProbeTargets = { channelIds ->
            withContext(ioDispatcher) {
                val state = _uiState.value
                if (state.isMutationRestricted) return@withContext emptyMap()
                val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
                val sourcesById = db.playlistSourceDao().getAll().associateBy { it.id }
                val secretsMap = runSuspendCatching { secretStore.allSecrets() }.getOrDefault(emptyMap())
                val out = HashMap<String, EditorProbeTarget>(channelIds.size)
                for (id in channelIds) {
                    val ch = rawEnabledChannelsById[id] ?: db.channelDao().getById(id) ?: continue
                    if (!allowsChannelWithPrefs(ch, effRules, state.channelPrefs, state.activeProfile)) continue
                    val src = sourcesById[ch.sourceId]
                    val secrets = secretsMap[ch.sourceId] ?: SourceSecrets(streamStorageKey = ch.sourceId)
                    val resolved = runCatching {
                        StreamUrlResolver.resolveLivePlayback(ch, src, secrets, state.defaultUserAgent).materialize()
                    }.getOrNull() ?: continue
                    if (resolved.url.isNotBlank()) {
                        out[id] = EditorProbeTarget(
                            channelId = id,
                            url = resolved.url,
                            headers = resolved.headers + ("User-Agent" to resolved.userAgent),
                            allowPrivateLan = resolved.allowPrivateLan,
                        )
                    }
                }
                out
            }
        },
    )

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
    fun stopLanOnboarding() = lan.stopLanOnboarding()

    @Throws(Exception::class)
    suspend fun exportBackupJson(includeCredentials: Boolean, passphrase: String? = null): String = withContext(ioDispatcher) {
        val st = _uiState.value
        if (includeCredentials) {
            check(!st.isMutationRestricted) { str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT) }
            require(!passphrase.isNullOrBlank()) {
                str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
            }
        }
        exportBackupPayloadInternal(
            includeCredentials = includeCredentials,
            passphrase = passphrase,
            allowPlaintextForPinnedLanClone = false,
        )
    }

    private suspend fun exportQuickClonePayload(includeCredentials: Boolean): String = withContext(ioDispatcher) {
        val st = _uiState.value
        if (includeCredentials) {
            check(!st.isMutationRestricted) { str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT) }
        }
        exportBackupPayloadInternal(
            includeCredentials = includeCredentials,
            passphrase = null,
            allowPlaintextForPinnedLanClone = includeCredentials,
        )
    }

    private suspend fun exportBackupPayloadInternal(
        includeCredentials: Boolean,
        passphrase: String?,
        allowPlaintextForPinnedLanClone: Boolean = false,
    ): String {
        val st = _uiState.value
        val settingsPayload = BackupPlaybackSettings(
            useDeviceLocalTimezone = st.useDeviceLocalTimezone,
            manualTimezoneId = st.manualTimezoneId,
            use24HourTime = st.use24HourTime,
            autoResumeLastChannel = st.autoResumeLastChannel,
            defaultUserAgent = st.defaultUserAgent,
            multiViewDecoderCap = st.multiViewDecoderCap,
            epgRefreshIntervalHours = st.epgRefreshIntervalHours,
            bgSyncEnabled = st.bgSyncEnabled,
            bgSyncScope = st.bgSyncScope.name,
            syncOnLaunch = st.syncOnLaunch,
            startupCatalogCacheEnabled = st.startupCatalogCacheEnabled,
            syncOnMetered = st.syncOnMetered,
            showUnhealthyFeeds = st.showUnhealthyFeeds,
            afrMode = st.afrMode.name,
            afrSwitchDelayMs = st.afrSwitchDelayMs,
            liveBufferProfile = st.liveBufferProfile.name,
            audioOutputMode = st.audioOutputMode.name,
            videoDecoderMode = st.videoDecoderMode.name,
            abrPolicy = st.abrPolicy.name,
            tunneledPlayback = st.tunneledPlayback,
            audioSyncOffsetMs = st.audioSyncOffsetMs,
            stereoDownmix = st.stereoDownmix,
            previewInGuide = st.previewInGuide,
            showCornerClock = st.showCornerClock,
            invertChannelUpDown = st.invertChannelUpDown,
            themeMode = st.themeMode.prefValue,
            themeLightStartMin = st.themeLightStartMin,
            themeDarkStartMin = st.themeDarkStartMin,
            onboardingCompleted = st.onboardingCompleted,
            selectedRegions = st.selectedRegions.toList(),
            selectedMetros = st.selectedMetros.toList(),
            enabledLeagues = st.enabledLeagues.toList(),
            appLanguageTag = st.appLanguageTag,
            dvrPrePaddingMin = st.dvrPrePaddingMin,
            dvrPostPaddingMin = st.dvrPostPaddingMin,
            liveTimeshiftSec = st.liveTimeshiftSec,
            tvPipEnabled = st.tvPipEnabled,
            bgAudioEnabled = st.bgAudioEnabled,
            biometricParentalEnabled = st.biometricParentalEnabled,
            remoteKeyBindings = st.remoteKeyBindings,
            captionStyle = st.captionStyle.normalized(),
            commercialSkipMode = st.commercialSkipMode.name,
            commercialJumpSec = st.commercialJumpSec,
            strictHttpsCredentials = st.strictHttpsCredentials,
            allowedCountries = st.allowedCountries.toList().sorted(),
            countryFilterIncludeUntagged = st.countryFilterIncludeUntagged,
            countryFilterMode = st.countryFilterMode.name,
            titleOptimizerEnabled = st.titleOptimizerEnabled,
            titleOptimizerStripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
            titleOptimizerWords = st.titleOptimizerWords,
            multiViewSmartScaling = st.multiViewSmartScaling,
            iptvVodEnabled = st.iptvVodEnabled,
            autoPreviewInGuide = st.autoPreviewInGuide,
            afrScope = st.afrScope.name,
            broadcastLoudnessMode = st.broadcastLoudnessMode.name,
            autoPlayNextEpisode = st.autoPlayNextEpisode,
            preferredVodAudioLang = st.preferredVodAudioLang,
            preferredVodSubtitleLang = st.preferredVodSubtitleLang,
            enabledModules = if (st.modulesConfigured) st.enabledModules else null,
            dohEnabled = st.dohEnabled,
            dohProvider = st.dohProvider.name,
            showFormatBadges = st.showFormatBadges,
            subUseMargins = st.subUseMargins,
            simpleTvMode = st.simpleTvMode,
            rewindOnResumeSec = st.rewindOnResumeSec,
            watchedThresholdPercent = st.watchedThresholdPercent,
            jellyfinSkipMode = st.jellyfinSkipMode.name,
        )
        val allProfileFavorites = db.favoriteDao().getAllAcrossProfiles()
        val allProfiles = db.userProfileDao().getAll()
        val plexConfigForBackup = runCatching { plexSecretStore.getPlexConfig() }.getOrNull()
        val tmdbConfigForBackup = runCatching { tmdbSecretStore.getTmdbConfig() }.getOrNull()
        val userSyncConfigForBackup = runCatching { userSyncSecretStore.getUserSyncConfig() }.getOrNull()
        val uxSettingsForBackup = UxPreferencesStore.readUxSettings(prefs)
        val vodWatchlistForBackup = UxPreferencesStore.readVodWatchlist(prefs, profileId = null, includeDeleted = false)
        val followedForBackup = UxPreferencesStore.readFollowedProgrammes(prefs, profileId = null, includeDeleted = false)
        // D-44: only a PIN-protected device carries content limits, so restoring a backup from an unprotected one
        // never clears another device's limits. The PIN, locked channels and locked groups are never exported.
        val parentalLimitsForBackup = st.parent.takeIf { it.enabled }?.let {
            BackupParentalContentLimits(blockAdult = it.blockAdult, maxRating = it.maxRating)
        }
        return if (includeCredentials && !passphrase.isNullOrBlank()) {
            ConfigBackupCodec.exportEncryptedJson(
                sources = db.playlistSourceDao().getAll(),
                secretProvider = secretStore,
                favoriteIds = db.favoriteDao().getAllIds(),
                groupPrefs = db.groupPrefDao().getAll(),
                channelPrefs = db.channelPrefDao().getAll(),
                myTeams = db.myTeamDao().getAll(),
                settings = settingsPayload,
                passphrase = passphrase,
                multiViewPresets = db.multiViewPresetDao().getAll(),
                extraEpgSources = db.extraEpgSourceDao().getAll(),
                autoDvrRules = db.autoDvrRuleDao().getAll(),
                smbDvrConfig = smbSecretStore.getSmbDvrConfig(),
                jellyfinConfig = jellyfinSecretStore.getJellyfinConfig(),
                sourceCatchupOffsets = st.sourceCatchupOffsets,
                profileFavorites = allProfileFavorites,
                profiles = allProfiles,
                plexConfig = plexConfigForBackup,
                tmdbConfig = tmdbConfigForBackup,
                userSyncConfig = userSyncConfigForBackup,
                uxSettings = uxSettingsForBackup,
                vodWatchlist = vodWatchlistForBackup,
                followedProgrammes = followedForBackup,
                parentalContentLimits = parentalLimitsForBackup,
            )
        } else {
            if (includeCredentials) {
                check(allowPlaintextForPinnedLanClone) {
                    str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                }
            }
            ConfigBackupCodec.exportJson(
                sources = db.playlistSourceDao().getAll(),
                secretProvider = secretStore,
                favoriteIds = db.favoriteDao().getAllIds(),
                groupPrefs = db.groupPrefDao().getAll(),
                channelPrefs = db.channelPrefDao().getAll(),
                myTeams = db.myTeamDao().getAll(),
                settings = settingsPayload,
                includeCredentials = includeCredentials,
                multiViewPresets = db.multiViewPresetDao().getAll(),
                extraEpgSources = db.extraEpgSourceDao().getAll(),
                autoDvrRules = db.autoDvrRuleDao().getAll(),
                smbDvrConfig = smbSecretStore.getSmbDvrConfig(),
                jellyfinConfig = jellyfinSecretStore.getJellyfinConfig(),
                sourceCatchupOffsets = st.sourceCatchupOffsets,
                profileFavorites = allProfileFavorites,
                profiles = allProfiles,
                plexConfig = plexConfigForBackup,
                tmdbConfig = tmdbConfigForBackup,
                userSyncConfig = userSyncConfigForBackup,
                uxSettings = uxSettingsForBackup,
                vodWatchlist = vodWatchlistForBackup,
                followedProgrammes = followedForBackup,
                parentalContentLimits = parentalLimitsForBackup,
            )
        }
    }

    private fun failBackupValidation(msg: String, cause: Throwable? = null): Nothing {
        throw LocalizedBackupRestoreException(msg, cause)
    }

    private fun mapBackupValidationError(err: BackupValidationException): String = when (err.code) {
        BackupValidationError.TOO_LARGE -> str(VmStringKey.ERR_BACKUP_TOO_LARGE)
        BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED -> str(VmStringKey.ERR_BACKUP_PLAINTEXT_CREDS_BLOCKED)
        BackupValidationError.INVALID_SOURCE_ID -> str(VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID)
        BackupValidationError.INVALID_PRESET_ID -> str(VmStringKey.ERR_BACKUP_INVALID_PRESET_ID)
        BackupValidationError.INVALID_EXTRA_EPG_ID -> str(VmStringKey.ERR_BACKUP_INVALID_EXTRA_EPG_ID)
        BackupValidationError.INVALID_RULE_ID -> str(VmStringKey.ERR_BACKUP_INVALID_AUTODVR)
        BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID -> str(VmStringKey.ERR_BACKUP_ID_COLLISION)
        BackupValidationError.INVALID_FORMAT,
        BackupValidationError.UNSUPPORTED_VERSION,
        BackupValidationError.INCOMPLETE -> str(VmStringKey.ERR_BACKUP_INVALID_JSON)
    }

    @Throws(Exception::class)
    suspend fun importBackupJson(
        rawJson: String,
        passphrase: String? = null,
        allowPlaintextCredentials: Boolean = false,
    ): String {
        if (_uiState.value.isMutationRestricted) {
            failBackupValidation(str(VmStringKey.PARENTAL_UNLOCK_BEFORE_EXPORT))
        }
        val payload = withContext(defaultDispatcher) {
            val decoded = try {
                ConfigBackupCodec.decodeJson(
                    rawJson = rawJson,
                    passphrase = passphrase,
                    allowPlaintextCredentials = allowPlaintextCredentials,
                )
            } catch (e: EncryptedBackupPassphraseRequiredException) {
                failBackupValidation(str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_REQUIRED, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH), e)
            } catch (e: InvalidBackupPassphraseException) {
                failBackupValidation(str(VmStringKey.SETTINGS_BACKUP_PASSPHRASE_INVALID), e)
            } catch (e: BackupValidationException) {
                failBackupValidation(mapBackupValidationError(e), e)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_JSON), e)
            }
            if (!decoded.includesCredentials && decoded.sources.any { it.secrets != null }) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_SANITIZED_CREDS))
            }
            if (!decoded.includesCredentials && (decoded.settings.smbPassword.isNotBlank() || decoded.settings.smbUsername.isNotBlank() || decoded.settings.jellyfinAccessToken.isNotBlank())) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_SANITIZED_CREDS))
            }
            if (!decoded.includesCredentials && (
                    decoded.plexConfig?.let { pc ->
                        pc.accountToken.isNotBlank() || pc.serverAccessToken.isNotBlank() ||
                            pc.homeUserTokens.values.any { it.isNotBlank() } ||
                            pc.smbUsername.isNotBlank() || pc.smbPassword.isNotBlank()
                    } == true ||
                        decoded.tmdbConfig?.apiReadAccessToken?.isNotBlank() == true ||
                        decoded.userSyncConfig?.let { uc ->
                            uc.webDavUsername.isNotBlank() || uc.webDavPassword.isNotBlank() || uc.syncPassphrase.isNotBlank()
                        } == true
                    )
            ) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_SANITIZED_CREDS))
            }
            decoded.userSyncConfig?.webDavBaseUrl?.trim()?.takeIf { it.isNotBlank() }?.let { url ->
                if (!StreamUrlResolver.isSafeHttpUrl(url)) {
                    failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                }
            }
            decoded.plexConfig?.let { pc ->
                if ((pc.lanBaseUrls + pc.tailscaleBaseUrls + pc.wanBaseUrls).any { it.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(it) }) {
                    failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                }
                if (pc.smbHostOverride.isNotBlank()) {
                    val plexSmbOk = withContext(ioDispatcher) { SmbRecordingStorage.isAllowedLanSmbHost(pc.smbHostOverride) }
                    if (!plexSmbOk) failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_SMB_HOST))
                }
            }
            val effectiveRestoredStrictHttps = decoded.settings.strictHttpsCredentials ?: _uiState.value.strictHttpsCredentials
            if (decoded.includesCredentials && decoded.settings.jellyfinServerUrl.isNotBlank()) {
                if (runCatching { JellyfinClient.normalizeServerUrl(decoded.settings.jellyfinServerUrl, requireHttps = effectiveRestoredStrictHttps) }.isFailure) {
                    failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                }
            }
            if (decoded.autoDvrRules.size > ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_AUTODVR))
            }
            for (rule in decoded.autoDvrRules) {
                if (rule.id.isBlank() || rule.matchQuery.isBlank()) {
                    failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_AUTODVR))
                }
            }
            if (decoded.settings.smbHost.isNotBlank()) {
                val lanAllowed = withContext(ioDispatcher) { SmbRecordingStorage.isAllowedLanSmbHost(decoded.settings.smbHost) }
                if (!lanAllowed) failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_SMB_HOST))
            }
            if (decoded.settings.smbShare.isNotBlank() && SmbRecordingStorage.sanitizeShareName(decoded.settings.smbShare) == null) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_SMB_SHARE))
            }
            if (decoded.settings.smbSubdir.isNotBlank() && SmbRecordingStorage.sanitizeSubdir(decoded.settings.smbSubdir) == null) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_SMB_SUBDIR))
            }
            if (decoded.myTeams.size > ConfigBackupCodec.MAX_MY_TEAMS) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_TEAMS))
            }
            if (decoded.multiViewPresets.size > ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_PRESETS))
            }
            for (preset in decoded.multiViewPresets) {
                val chArr = runCatching { Json.parseToJsonElement(preset.channelIdsJson) }.getOrNull() as? JsonArray
                if (chArr == null || chArr.size > 16) failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNELS))
                for (elem in chArr) {
                    val prim = elem as? JsonPrimitive
                    if (prim == null || !prim.isString || prim.content.isBlank()) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_PRESET_CHANNEL_ID))
                    }
                }
            }
            if (decoded.extraEpgSources.size > ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_EXTRA_EPG))
            }
            if (decoded.sources.size > ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
            }
            for (epg in decoded.extraEpgSources) {
                if (ConfigBackupCodec.isReservedSourceId(epg.id)) {
                    failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_EXTRA_EPG_ID))
                }
                if (epg.epgUrl.isNotBlank()) {
                    if (!StreamUrlResolver.isSafeHttpUrl(epg.epgUrl)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_EXTRA_EPG_URL))
                    }
                    if (!decoded.includesCredentials && ConfigBackupCodec.urlMayContainCredentials(epg.epgUrl)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_SANITIZED_AUTH_EPG))
                    }
                }
            }
            for (team in decoded.myTeams) {
                val arr = runCatching { Json.parseToJsonElement(team.leaguesJson) }.getOrNull() as? JsonArray
                if (arr == null || arr.size > 16) failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUES))
                for (item in arr) {
                    val obj = item as? JsonObject ?: failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_TEAM_LEAGUE_ENTRY))
                    val sportPath = ((obj["sport_path"] as? JsonPrimitive)?.content ?: (obj["sportPath"] as? JsonPrimitive)?.content).orEmpty()
                    val espnId = ((obj["espn_id"] as? JsonPrimitive)?.content ?: (obj["espnId"] as? JsonPrimitive)?.content).orEmpty()
                    if (!EspnClient.SAFE_SPORT_PATH_RE.matches(sportPath) || !EspnClient.SAFE_ESPN_ID_RE.matches(espnId)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_TEAM_ENDPOINT))
                    }
                }
            }
            for (s in decoded.sources) {
                if (ConfigBackupCodec.isReservedSourceId(s.id)) {
                    failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID))
                }
                s.secrets?.let { sec ->
                    if (LocalPlaylistReference.isLocal(sec.playlistUrl)) {
                        val localRef = sec.playlistUrl.trim()
                        // A backup is untrusted input: never resolve a UNC / file://host reference (that
                        // would open an SMB session to the named host; percent-encoded forms included) unless the user
                        // chose exactly that network-share playlist on this device (checked without file-system
                        // access); otherwise the user must pick or type the file again in the source editor.
                        if (LocalPlaylistReference.isRemoteShare(localRef)) {
                            val chosen = withContext(ioDispatcher) { storePlatform.hasRecordedLocalDocumentChoice(localRef) }
                            if (!chosen) failBackupValidation(str(VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC))
                        }
                        // Only a document the user already picked/typed on this device passes (Android: persisted
                        // SAF grant; Desktop: recorded editor choice, then a stat that can block on mapped drives).
                        // Unknown references are refused without probing the file system.
                        val readable = withContext(ioDispatcher) { storePlatform.hasPersistedReadUriPermission(localRef) }
                        if (!readable) {
                            failBackupValidation(str(VmStringKey.ERR_BACKUP_SELECT_LOCAL_DOC))
                        }
                    } else if (sec.playlistUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.playlistUrl)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_PLAYLIST_URL))
                    }
                    if (sec.epgUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.epgUrl)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_EPG_URL))
                    }
                    if (sec.xtreamBaseUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.xtreamBaseUrl)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_URL))
                    }
                    if (sec.xtreamBackupBaseUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.xtreamBackupBaseUrl)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_BACKUP_URL))
                    }
                    if (sec.xtreamFallbackBaseUrls.any { it.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(it) }) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_XTREAM_BACKUP_URL))
                    }
                    if (sec.portalUrl.isNotBlank() && runCatching { StalkerPortal.endpointsParsed(sec.portalUrl) }.isFailure) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_PORTAL_URL))
                    }
                    if (sec.portalMac.isNotBlank() && !StalkerPortal.validMac(sec.portalMac)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_PORTAL_MAC))
                    }
                    if (sec.hdhomerunHost.isNotBlank()) {
                        val hdhrLanOk = withContext(ioDispatcher) { HdHomeRunClient.isValidLanBase(sec.hdhomerunHost) }
                        if (!hdhrLanOk) failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_HDHR_HOST))
                    }
                    if (sec.dispatcharrUrl.isNotBlank() && DispatcharrUrls.normalizeBaseUrl(sec.dispatcharrUrl) == null) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_UNSAFE_DISPATCHARR_URL))
                    }
                    if (sec.exportHeaderName.isNotBlank() && !StreamUrlResolver.isValidCustomHeaderName(sec.exportHeaderName)) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_INVALID_HEADER_NAME))
                    }
                }
            }
            decoded
        }

        var restoredSmbConfig: SmbDvrConfig? = null
        var restoredJellyfinConfig: JellyfinConfig? = null
        var restoredJfCredGen = -1L
        var previousJellyfinForStop = JellyfinConfig()
        var updatedExtraHosts: Map<String, String> = emptyMap()
        var preparedCommit: (suspend () -> Unit)? = null
        var shouldReloadProfilesAfterCommit = false
        var shouldReinitUserSyncAfterCommit = false
        sync.cancelSyncJob()
        withContext(ioDispatcher) {
            runAtomicBackupCommit(
                withLocks = { block ->
                    configMutex.withLock {
                        SyncRepository.globalSyncMutex.withLock {
                            block()
                        }
                    }
                },
                validateUnderLocks = {
                    check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    val existingPlaylistSources = db.playlistSourceDao().getAll()
                    val existingPlaylistById = existingPlaylistSources.associateBy { it.id }
                    val existingPlaylistIds = existingPlaylistById.keys
                    val existingExtraEpgIds = db.extraEpgSourceDao().getAll().map { it.id }.toSet()
                    val incomingSourceIds = payload.sources.map { it.id }.toSet()
                    val incomingExtraEpgIds = payload.extraEpgSources.map { it.id }.toSet()
                    if (incomingSourceIds.any { it in incomingExtraEpgIds || it in existingExtraEpgIds } ||
                        incomingExtraEpgIds.any { it in existingPlaylistIds }
                    ) {
                        failBackupValidation(str(VmStringKey.ERR_BACKUP_ID_COLLISION))
                    }

                    val preserveMetaAndValidatorsIds = HashSet<String>()
                    val replacements = if (payload.includesCredentials) {
                        payload.sources.mapNotNull { source ->
                            source.secrets?.let { secret ->
                                val sType = SourceType.fromString(source.sourceType)
                                val cleanSec = StreamUrlResolver.sanitizeSecretsForSourceType(sType, secret)
                                val isDispatcharrSrc = sType == SourceType.DISPATCHARR
                                val requestedConn = if (isDispatcharrSrc) {
                                    cleanSec.configuredMaxConnections?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                                } else {
                                    (cleanSec.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                                }
                                val preservedStorageKey = runCatching { secretStore.getSecrets(source.id).streamStorageKey }.getOrDefault("")
                                val normalizedHdhr = if (sType == SourceType.HDHOMERUN && cleanSec.hdhomerunHost.isNotBlank()) {
                                    HdHomeRunClient.normalizeBase(cleanSec.hdhomerunHost)
                                } else ""
                                val normalizedDispatcharr = if (isDispatcharrSrc && cleanSec.dispatcharrUrl.isNotBlank()) {
                                    DispatcharrUrls.normalizeBaseUrl(cleanSec.dispatcharrUrl)
                                } else null
                                val existing = existingPlaylistById[source.id]
                                val existingSec = runCatching { secretStore.getSecrets(source.id) }.getOrNull()
                                val targetClassification = if (isDispatcharrSrc) ClassificationMode.CURATED_PASSTHROUGH else ClassificationMode.fromString(source.classificationMode)
                                val targetUnmatched = if (isDispatcharrSrc) true else source.includeUnmatchedGroups
                                val targetReplays = if (isDispatcharrSrc) false else source.includeSportsReplayVod
                                val targetIncludedJson = if (isDispatcharrSrc) null else source.includedGroupsJson
                                val sameAllFilters = existing != null &&
                                    existing.sourceType == sType.name &&
                                    ClassificationMode.fromString(existing.classificationMode) == targetClassification &&
                                    existing.includeUnmatchedGroups == targetUnmatched &&
                                    existing.includeSportsReplayVod == targetReplays &&
                                    SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(targetIncludedJson)
                                val sameEpgIdentity = existingSec != null &&
                                    existingSec.playlistUrl.trim() == cleanSec.playlistUrl.trim() &&
                                    existingSec.epgUrl.trim() == cleanSec.epgUrl.trim() &&
                                    existingSec.xtreamBaseUrl.trim().trimEnd('/') == cleanSec.xtreamBaseUrl.trim().trimEnd('/') &&
                                    existingSec.xtreamUsername.trim() == cleanSec.xtreamUsername.trim() &&
                                    existingSec.xtreamPassword == cleanSec.xtreamPassword &&
                                    existingSec.portalUrl.trim().trimEnd('/') == cleanSec.portalUrl.trim().trimEnd('/') &&
                                    existingSec.portalMac.trim().equals(cleanSec.portalMac.trim(), ignoreCase = true) &&
                                    existingSec.hdhomerunHost.trim().trimEnd('/') == normalizedHdhr.trimEnd('/') &&
                                    existingSec.dispatcharrUrl.trim().trimEnd('/') == normalizedDispatcharr?.baseUrl.orEmpty().trimEnd('/') &&
                                    existingSec.dispatcharrProfile.trim() == cleanSec.dispatcharrProfile.trim().ifEmpty { normalizedDispatcharr?.profileFromPath.orEmpty() }
                                val resolvedScope = if (sameAllFilters && sameEpgIdentity) {
                                    preserveMetaAndValidatorsIds.add(source.id)
                                    existingSec!!.epgCacheScope
                                } else ""
                                source.id to cleanSec.copy(
                                    configuredMaxConnections = requestedConn,
                                    exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(cleanSec.exportHeaderValue),
                                    hdhomerunHost = normalizedHdhr,
                                    dispatcharrUrl = normalizedDispatcharr?.baseUrl.orEmpty(),
                                    dispatcharrProfile = cleanSec.dispatcharrProfile.trim().ifEmpty { normalizedDispatcharr?.profileFromPath.orEmpty() },
                                    streamStorageKey = preservedStorageKey,
                                    epgCacheScope = resolvedScope,
                                    discoveredEpgUrls = cleanSec.discoveredEpgUrls.filter(StreamUrlResolver::isSafeHttpUrl),
                                )
                            }
                        }.toMap()
                    } else {
                        payload.sources.mapNotNull { s ->
                            val existing = existingPlaylistById[s.id] ?: return@mapNotNull null
                            val sType = SourceType.fromString(s.sourceType)
                            if (existing.sourceType != sType.name) return@mapNotNull null
                            val isDispatcharrSrc = sType == SourceType.DISPATCHARR
                            val targetClassification = if (isDispatcharrSrc) ClassificationMode.CURATED_PASSTHROUGH else ClassificationMode.fromString(s.classificationMode)
                            val targetUnmatched = if (isDispatcharrSrc) true else s.includeUnmatchedGroups
                            val targetReplays = if (isDispatcharrSrc) false else s.includeSportsReplayVod
                            val targetIncludedJson = if (isDispatcharrSrc) null else s.includedGroupsJson
                            val sameAllFilters = ClassificationMode.fromString(existing.classificationMode) == targetClassification &&
                                existing.includeUnmatchedGroups == targetUnmatched &&
                                existing.includeSportsReplayVod == targetReplays &&
                                SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(targetIncludedJson)
                            if (sameAllFilters) return@mapNotNull null
                            val existingSec = runCatching { secretStore.getSecrets(s.id) }.getOrNull() ?: return@mapNotNull null
                            if (existingSec.epgCacheScope.isEmpty()) return@mapNotNull null
                            s.id to existingSec.copy(epgCacheScope = "")
                        }.toMap()
                    }
                    val rawSecretSnapshotBefore = secretStore.rawSecretSnapshot(replacements.keys)
                    val previousParsedSecrets = replacements.keys.associateWith { id ->
                        runCatching { secretStore.getSecrets(id) }.getOrNull()
                    }

                    val existingExtraUrls = secretStore.allExtraEpgUrls()
                    val extraEpgReplacements = LinkedHashMap<String, String>()
                    for (e in payload.extraEpgSources) {
                        val clean = e.epgUrl.trim()
                        if (clean.isNotEmpty()) extraEpgReplacements[e.id] = clean
                    }
                    val previousExtraExisting = extraEpgReplacements.keys.filter { it in existingExtraUrls }.associateWith { existingExtraUrls[it].orEmpty() }
                    val newlyAddedExtraKeys = extraEpgReplacements.keys.filter { it !in existingExtraUrls }

                    val previousSmb = runCatching { smbSecretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                    val previousJellyfin = runCatching { jellyfinSecretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    val previousPlex = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                    val previousTmdb = runCatching { tmdbSecretStore.getTmdbConfig() }.getOrDefault(TmdbConfig())
                    val previousUserSync = runCatching { userSyncSecretStore.getUserSyncConfig() }.getOrDefault(UserSyncConfig())
                    val nextPlex = payload.plexConfig?.let { pc ->
                        val safeLan = pc.lanBaseUrls.filter(StreamUrlResolver::isSafeHttpUrl)
                        val safeTs = pc.tailscaleBaseUrls.filter(StreamUrlResolver::isSafeHttpUrl)
                        val safeWan = pc.wanBaseUrls.filter(StreamUrlResolver::isSafeHttpUrl)
                        if (payload.includesCredentials) {
                            pc.copy(
                                clientIdentifier = pc.clientIdentifier.ifBlank { previousPlex.clientIdentifier },
                                lanBaseUrls = safeLan,
                                tailscaleBaseUrls = safeTs,
                                wanBaseUrls = safeWan,
                                smbHostOverride = pc.smbHostOverride.trim(),
                            )
                        } else {
                            val sameServer = previousPlex.serverMachineId.isNotBlank() &&
                                pc.serverMachineId.isNotBlank() &&
                                previousPlex.serverMachineId == pc.serverMachineId
                            val preserveAuthorizedOrigins = sameServer && (
                                previousPlex.accountToken.isNotBlank() ||
                                    previousPlex.serverAccessToken.isNotBlank() ||
                                    previousPlex.homeUserTokens.isNotEmpty() ||
                                    previousPlex.smbPassword.isNotBlank()
                                )
                            pc.copy(
                                enabled = if (sameServer) previousPlex.enabled && pc.enabled else false,
                                accountToken = if (sameServer) previousPlex.accountToken else "",
                                clientIdentifier = previousPlex.clientIdentifier.ifBlank { pc.clientIdentifier },
                                serverAccessToken = if (sameServer) previousPlex.serverAccessToken else "",
                                activeHomeUserUuid = if (sameServer) previousPlex.activeHomeUserUuid else "",
                                activeHomeUserTitle = if (sameServer) previousPlex.activeHomeUserTitle else "",
                                homeUserTokens = if (sameServer) previousPlex.homeUserTokens else emptyMap(),
                                smbUsername = if (sameServer) previousPlex.smbUsername else "",
                                smbPassword = if (sameServer) previousPlex.smbPassword else "",
                                lanBaseUrls = if (preserveAuthorizedOrigins) previousPlex.lanBaseUrls else safeLan,
                                tailscaleBaseUrls = if (preserveAuthorizedOrigins) previousPlex.tailscaleBaseUrls else safeTs,
                                wanBaseUrls = if (preserveAuthorizedOrigins) previousPlex.wanBaseUrls else safeWan,
                                smbHostOverride = if (preserveAuthorizedOrigins) previousPlex.smbHostOverride else pc.smbHostOverride.trim(),
                            )
                        }
                    }
                    val nextTmdb = payload.tmdbConfig?.let { tc ->
                        if (payload.includesCredentials) {
                            tc
                        } else {
                            tc.copy(
                                enabled = tc.enabled && previousTmdb.apiReadAccessToken.isNotBlank(),
                                apiReadAccessToken = previousTmdb.apiReadAccessToken,
                            )
                        }
                    }
                    val nextUserSync = payload.userSyncConfig?.let { uc ->
                        if (payload.includesCredentials) {
                            uc
                        } else {
                            val sameEndpoint = previousUserSync.backend == uc.backend &&
                                previousUserSync.webDavBaseUrl == uc.webDavBaseUrl &&
                                previousUserSync.smbRelativePath == uc.smbRelativePath
                            uc.copy(
                                enabled = if (sameEndpoint) uc.enabled && previousUserSync.syncPassphrase.length >= 8 else false,
                                webDavUsername = if (sameEndpoint) previousUserSync.webDavUsername else "",
                                webDavPassword = if (sameEndpoint) previousUserSync.webDavPassword else "",
                                syncPassphrase = if (sameEndpoint) previousUserSync.syncPassphrase else "",
                            )
                        }
                    }
                    val stCfg = payload.settings
                    val restoredStrictHttpsForUrl = stCfg.strictHttpsCredentials ?: _uiState.value.strictHttpsCredentials
                    val shouldUpdateJellyfin = payload.schemaVersion >= 7 &&
                        payload.includesCredentials &&
                        (stCfg.jellyfinEnabled || stCfg.jellyfinServerUrl.isNotBlank() || stCfg.jellyfinAccessToken.isNotBlank())
                    val restoredJfBitrate = JellyfinQualityPreset.fromBitrateBps(stCfg.jellyfinMaxStreamingBitrateBps).maxBitrateBps
                    val nextJellyfin = when {
                        shouldUpdateJellyfin -> {
                            val cleanJfUrl = runCatching {
                                JellyfinClient.normalizeServerUrl(stCfg.jellyfinServerUrl, requireHttps = restoredStrictHttpsForUrl)
                            }.getOrDefault("")
                            JellyfinConfig(
                                enabled = stCfg.jellyfinEnabled && cleanJfUrl.isNotEmpty() && stCfg.jellyfinAccessToken.isNotBlank() && stCfg.jellyfinUserId.isNotBlank(),
                                serverUrl = cleanJfUrl,
                                serverName = stCfg.jellyfinServerName.trim(),
                                serverId = stCfg.jellyfinServerId.trim(),
                                userId = stCfg.jellyfinUserId.trim(),
                                username = stCfg.jellyfinUsername.trim(),
                                accessToken = stCfg.jellyfinAccessToken.trim(),
                                deviceId = previousJellyfin.deviceId.ifBlank { JellyfinClient.generateDeviceId() },
                                maxStreamingBitrateBps = restoredJfBitrate,
                            )
                        }
                        !payload.includesCredentials && payload.schemaVersion >= 7 && previousJellyfin.isConfigured &&
                            previousJellyfin.maxStreamingBitrateBps != restoredJfBitrate -> {
                            previousJellyfin.copy(maxStreamingBitrateBps = restoredJfBitrate)
                        }
                        else -> null
                    }
                    val shouldUpdateSmb = payload.schemaVersion >= 4 &&
                        (stCfg.smbEnabled || stCfg.smbHost.isNotBlank() || stCfg.smbShare.isNotBlank())
                    val nextSmb = if (shouldUpdateSmb) {
                        val cleanHost = stCfg.smbHost.trim()
                        val cleanShare = SmbRecordingStorage.sanitizeShareName(stCfg.smbShare).orEmpty()
                        val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(stCfg.smbSubdir)?.ifEmpty { "Dialbird" } ?: "Dialbird"
                        val sameTarget = previousSmb.host.equals(cleanHost, ignoreCase = true) &&
                            previousSmb.share.equals(cleanShare, ignoreCase = true)
                        val preserveSanitizedSecurity = !payload.includesCredentials && sameTarget && previousSmb.password.isNotEmpty()
                        SmbDvrConfig(
                            enabled = if (preserveSanitizedSecurity) previousSmb.enabled else (stCfg.smbEnabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty()),
                            host = cleanHost,
                            share = cleanShare,
                            subdir = cleanSubdir,
                            username = when {
                                payload.includesCredentials -> stCfg.smbUsername.trim()
                                sameTarget -> previousSmb.username
                                else -> ""
                            },
                            password = when {
                                payload.includesCredentials -> stCfg.smbPassword
                                sameTarget -> previousSmb.password
                                else -> ""
                            },
                            domain = if (preserveSanitizedSecurity) previousSmb.domain else stCfg.smbDomain.trim(),
                            allowUnencryptedSmb2Fallback = if (preserveSanitizedSecurity) previousSmb.allowUnencryptedSmb2Fallback else stCfg.smbAllowUnencryptedSmb2Fallback,
                        )
                    } else null

                    preparedCommit = {
                        check(!_uiState.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                        try {
                            secretStore.setSecretsBatch(replacements)
                            if (extraEpgReplacements.isNotEmpty()) secretStore.setExtraEpgUrlsBatch(extraEpgReplacements)
                            if (nextSmb != null) smbSecretStore.setSmbDvrConfig(nextSmb)
                            if (nextJellyfin != null) jellyfinSecretStore.setJellyfinConfig(nextJellyfin)
                            if (nextPlex != null) plexSecretStore.setPlexConfig(nextPlex)
                            if (nextTmdb != null) tmdbSecretStore.setTmdbConfig(nextTmdb)
                            if (nextUserSync != null) userSyncSecretStore.setUserSyncConfig(nextUserSync)
                            db.runInWriteTransaction {
                                restoreDatabaseRows(payload, existingExtraUrls, preserveMetaAndValidatorsIds)
                            }
                            restoredSmbConfig = nextSmb
                            restoredJellyfinConfig = nextJellyfin
                            if (nextJellyfin != null) {
                                restoredJfCredGen = jellyfin.jellyfinCredentialGen.incrementAndGet()
                                jellyfin.jellyfinSessionGen.incrementAndGet()
                                jellyfin.jellyfinAuthAttemptGen.incrementAndGet()
                            }
                            previousJellyfinForStop = previousJellyfin
                            updatedExtraHosts = buildExtraEpgDisplayHosts()
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            if (rawSecretSnapshotBefore.isNotEmpty()) {
                                runCatching { secretStore.restoreRawSecretSnapshot(rawSecretSnapshotBefore) }.onFailure { failure.addSuppressed(it) }
                            } else {
                                for ((id, prevSec) in previousParsedSecrets) {
                                    runCatching {
                                        if (prevSec != null) secretStore.setSecrets(id, prevSec) else secretStore.deleteSecrets(id)
                                    }.onFailure { failure.addSuppressed(it) }
                                }
                            }
                            if (previousExtraExisting.isNotEmpty()) {
                                runCatching { secretStore.setExtraEpgUrlsBatch(previousExtraExisting) }.onFailure { failure.addSuppressed(it) }
                            }
                            for (newExtraKey in newlyAddedExtraKeys) {
                                runCatching { secretStore.deleteExtraEpgUrl(newExtraKey) }.onFailure { failure.addSuppressed(it) }
                            }
                            if (nextSmb != null) runCatching { smbSecretStore.setSmbDvrConfig(previousSmb) }.onFailure { failure.addSuppressed(it) }
                            if (nextJellyfin != null) runCatching { jellyfinSecretStore.setJellyfinConfig(previousJellyfin) }.onFailure { failure.addSuppressed(it) }
                            if (nextPlex != null) runCatching { plexSecretStore.setPlexConfig(previousPlex) }.onFailure { failure.addSuppressed(it) }
                            if (nextTmdb != null) runCatching { tmdbSecretStore.setTmdbConfig(previousTmdb) }.onFailure { failure.addSuppressed(it) }
                            if (nextUserSync != null) runCatching { userSyncSecretStore.setUserSyncConfig(previousUserSync) }.onFailure { failure.addSuppressed(it) }
                            refreshActiveConfiguredSecrets()
                            throw failure
                        }
                        refreshActiveConfiguredSecrets()
                        storePlatform.clearStartupCatalogCache()
                        val st = payload.settings
                        val curState = _uiState.value
                        val sanitizedUa = StreamUrlResolver.sanitizeHeaderValue(st.defaultUserAgent)
                        val safeUa = if (sanitizedUa.isBlank()) {
                            StreamUrlResolver.DEFAULT_USER_AGENT
                        } else {
                            UserAgentPresets.normalizeUpgradedUserAgent(sanitizedUa)
                        }
                        val safeCap = st.multiViewDecoderCap.coerceIn(1, 4)
                        val safeRefresh = BackgroundSyncPolicy.clampIntervalHours(st.epgRefreshIntervalHours)
                        val safeScope = BackgroundSyncScope.fromString(st.bgSyncScope)
                        val safeAfrMode = AfrMode.fromString(st.afrMode)
                        val safeAfrDelay = st.afrSwitchDelayMs.coerceIn(0, 3000)
                        val safeBuf = LiveBufferProfile.fromString(st.liveBufferProfile)
                        val safeAudio = AudioOutputMode.fromString(st.audioOutputMode)
                        val safeVideo = VideoDecoderMode.fromString(st.videoDecoderMode)
                        val safeAbr = AbrPolicy.fromString(st.abrPolicy)
                        val safeAudioOffset = st.audioSyncOffsetMs.coerceIn(-1000, 1000)
                        val safeThemeMode = if (st.themeMode.isNotBlank()) AppThemeMode.fromPref(st.themeMode, isTvDefault = curState.isTvDevice) else curState.themeMode
                        val safeLightStart = if (st.themeMode.isNotBlank()) st.themeLightStartMin.coerceIn(0, 1439) else curState.themeLightStartMin
                        val safeDarkStart = if (st.themeMode.isNotBlank()) st.themeDarkStartMin.coerceIn(0, 1439) else curState.themeDarkStartMin
                        val safePrePad = if (payload.schemaVersion >= 4) DvrPaddingPolicy.clampPre(st.dvrPrePaddingMin) else curState.dvrPrePaddingMin
                        val safePostPad = if (payload.schemaVersion >= 4) DvrPaddingPolicy.clampPost(st.dvrPostPaddingMin) else curState.dvrPostPaddingMin
                        val safeTimeshift = if (payload.schemaVersion >= 4) LiveTimeshiftPolicy.clamp(st.liveTimeshiftSec) else curState.liveTimeshiftSec
                        val safeTvPip = if (payload.schemaVersion >= 4) st.tvPipEnabled else curState.tvPipEnabled
                        val safeBgAudio = if (payload.schemaVersion >= 4) st.bgAudioEnabled else curState.bgAudioEnabled
                        val safeBio = if (payload.schemaVersion >= 4 && !curState.isMutationRestricted) st.biometricParentalEnabled else curState.biometricParentalEnabled
                        val safeKeys = if (payload.schemaVersion >= 4) st.remoteKeyBindings else curState.remoteKeyBindings
                        val safeCaps = if (payload.schemaVersion >= 4) st.captionStyle.normalized() else curState.captionStyle
                        val safeSkipMode = if (payload.schemaVersion >= 5) CommercialSkipMode.fromString(st.commercialSkipMode) else curState.commercialSkipMode
                        val safeSkipJump = if (payload.schemaVersion >= 5) CommercialSkipPolicy.clampJumpSec(st.commercialJumpSec) else curState.commercialJumpSec
                        val safeStrictHttps = st.strictHttpsCredentials ?: curState.strictHttpsCredentials
                        val safeAllowedCountries = if (payload.schemaVersion >= 6) CountryChannelFilter.normalizeAllowedSet(st.allowedCountries) else curState.allowedCountries
                        val safeIncludeUntagged = if (payload.schemaVersion >= 6) st.countryFilterIncludeUntagged else curState.countryFilterIncludeUntagged
                        val safeCountryFilterMode = if (payload.schemaVersion >= 6) CountryFilterMode.fromString(st.countryFilterMode) else curState.countryFilterMode
                        val safeTitleOptEnabled = if (payload.schemaVersion >= 6) st.titleOptimizerEnabled else curState.titleOptimizerEnabled
                        val safeTitleOptStripCountry = if (payload.schemaVersion >= 6) st.titleOptimizerStripCountryPrefixes else curState.titleOptimizerStripCountryPrefixes
                        val safeTitleOptWords = if (payload.schemaVersion >= 6) {
                            st.titleOptimizerWords?.let(TitleOptimizer::normalizeWords) ?: TitleOptimizer.DEFAULT_WORDS
                        } else curState.titleOptimizerWords
                        val safeMultiViewSmartScaling = if (payload.schemaVersion >= 7) st.multiViewSmartScaling else curState.multiViewSmartScaling
                        val safeIptvVodEnabled = if (payload.schemaVersion >= 7) st.iptvVodEnabled else curState.iptvVodEnabled
                        val safeAutoPreviewInGuide = if (payload.schemaVersion >= 8) st.autoPreviewInGuide else curState.autoPreviewInGuide
                        val safeAfrScope = if (payload.schemaVersion >= 8) AfrScope.fromString(st.afrScope) else curState.afrScope
                        val safeLoudnessMode = if (payload.schemaVersion >= 8) BroadcastLoudnessMode.fromString(st.broadcastLoudnessMode) else curState.broadcastLoudnessMode
                        val safeAutoPlayNextEpisode = if (payload.schemaVersion >= 8) st.autoPlayNextEpisode else curState.autoPlayNextEpisode
                        val safeVodAudioLang = if (payload.schemaVersion >= 8) VodTrackMatcher.normalizeLanguageCode(st.preferredVodAudioLang) else curState.preferredVodAudioLang
                        val safeVodSubLang = if (payload.schemaVersion >= 8) VodTrackMatcher.normalizeLanguageCode(st.preferredVodSubtitleLang) else curState.preferredVodSubtitleLang
                        val safeJellyfinSkipMode = JellyfinSkipSegmentMode.entries.firstOrNull {
                            it.name.equals(st.jellyfinSkipMode.trim(), ignoreCase = true)
                        } ?: curState.jellyfinSkipMode
                        val onboardingDone = st.onboardingCompleted || payload.sources.isNotEmpty()
                        val plexCfgAfterRestore = runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                        val hasDbSourcesAfterRestore = runSuspendCatching { db.playlistSourceDao().getAll().isNotEmpty() }.getOrDefault(false)
                        val hasDbDvrAfterRestore = runSuspendCatching {
                            db.recordingDao().getAll().isNotEmpty() || db.autoDvrRuleDao().getAll().isNotEmpty()
                        }.getOrDefault(false)
                        val (effectiveRestoredModules, restoredModulesConfigured) = ModuleGatingPolicy.resolveModulesForUpgradeOrRestore(
                            prefs = prefs,
                            currentModules = curState.enabledModules,
                            modulesAlreadyConfigured = curState.modulesConfigured,
                            signals = ModuleUpgradeSignals(
                                onboardingCompleted = onboardingDone,
                                hasIptvSources = payload.sources.isNotEmpty() || hasDbSourcesAfterRestore,
                                hasDvrData = payload.autoDvrRules.isNotEmpty() ||
                                    (restoredSmbConfig?.enabled == true) ||
                                    hasDbDvrAfterRestore,
                                hasMyTeams = payload.myTeams.isNotEmpty(),
                                iptvVodConfigured = safeIptvVodEnabled,
                                plexConfigured = !curState.modulesConfigured && plexCfgAfterRestore.isConfigured,
                                jellyfinConfigured = restoredJellyfinConfig?.isConfigured
                                    ?: (!curState.modulesConfigured && previousJellyfinForStop.isConfigured),
                                explicitModulesOverride = st.enabledModules?.ensureValidSelection(),
                                isPreToggleBackupRestore = st.enabledModules == null,
                            ),
                        )
                        val prevModulesBeforeRestore = curState.enabledModules

                        storePlatform.syncStrictHttpsPref(safeStrictHttps)
                        val restoredOffsets = buildMap {
                            putAll(curState.sourceCatchupOffsets)
                            for (src in payload.sources) {
                                val clampedOff = src.catchupOffsetMinutes.coerceIn(-720, 720)
                                if (clampedOff == 0) remove(src.id) else put(src.id, clampedOff)
                            }
                        }
                        val encodedKeys = prefJson.encodeToString(safeKeys)
                        val encodedCaps = prefJson.encodeToString(safeCaps)
                        val encodedTitleWords = if (safeTitleOptWords == TitleOptimizer.DEFAULT_WORDS) null else prefJson.encodeToString(safeTitleOptWords)
                        val encodedOffsets = if (restoredOffsets.isEmpty()) null else prefJson.encodeToString(restoredOffsets)
                        val allowedCountriesCopy = HashSet(safeAllowedCountries)
                        val restoredMarkets = SportsSelectionSanitizer.sanitizeImported(
                            selectedRegions = st.selectedRegions,
                            selectedMetros = st.selectedMetros,
                            enabledLeagues = st.enabledLeagues,
                            availableMetros = curState.availableMetros,
                            availableLeagues = curState.availableLeagues,
                        )
                        val regionsCopy = restoredMarkets.selectedRegions.toHashSet()
                        val metrosCopy = restoredMarkets.selectedMetros.toHashSet()
                        val leaguesCopy = restoredMarkets.enabledLeagues?.toHashSet()
                        prefs.edit {
                            putBoolean("use_device_local_timezone", st.useDeviceLocalTimezone)
                            putString("manual_timezone_id", st.manualTimezoneId.trim())
                            putBoolean("use_24h_time", st.use24HourTime)
                            putBoolean("auto_resume_last_channel", st.autoResumeLastChannel)
                            putString("default_user_agent", safeUa)
                            putInt("mv_decoder_cap", safeCap)
                            putBoolean(SyncPreferenceKeys.PREF_BG_SYNC_ENABLED, st.bgSyncEnabled)
                            putString(SyncPreferenceKeys.PREF_BG_SYNC_SCOPE, safeScope.name)
                            putBoolean("sync_on_launch", st.syncOnLaunch)
                            putBoolean(StartupCatalogCache.PREF_ENABLED, st.startupCatalogCacheEnabled)
                            putBoolean("sync_on_metered", st.syncOnMetered)
                            putInt("epg_refresh_hours", safeRefresh)
                            putBoolean("show_unhealthy_feeds", st.showUnhealthyFeeds)
                            putString("afr_mode", safeAfrMode.name)
                            putInt("afr_switch_delay_ms", safeAfrDelay)
                            putString("live_buffer_profile", safeBuf.name)
                            putString("audio_output_mode", safeAudio.name)
                            putString("video_decoder_mode", safeVideo.name)
                            putString("abr_policy", safeAbr.name)
                            putBoolean("tunneled_playback", st.tunneledPlayback)
                            putInt("audio_sync_offset_ms", safeAudioOffset)
                            putBoolean("stereo_downmix", st.stereoDownmix)
                            putBoolean("preview_in_guide", st.previewInGuide)
                            putBoolean("show_corner_clock", st.showCornerClock)
                            putBoolean("invert_ch_up_down", st.invertChannelUpDown)
                            putString("theme_mode", safeThemeMode.prefValue)
                            putInt("theme_light_start_min", safeLightStart)
                            putInt("theme_dark_start_min", safeDarkStart)
                            putInt("dvr_pre_padding_min", safePrePad)
                            putInt("dvr_post_padding_min", safePostPad)
                            putInt("live_timeshift_sec", safeTimeshift)
                            putBoolean("tv_pip_enabled", safeTvPip)
                            putBoolean("bg_audio_enabled", safeBgAudio)
                            putBoolean("biometric_parental_enabled", safeBio)
                            putString("remote_key_bindings_json", encodedKeys)
                            putString("caption_style_json", encodedCaps)
                            putString("commercial_skip_mode", safeSkipMode.name)
                            putInt("commercial_jump_sec", safeSkipJump)
                            putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, safeStrictHttps)
                            putStringSet("allowed_countries", allowedCountriesCopy)
                            putBoolean("country_filter_include_untagged", safeIncludeUntagged)
                            putString("country_filter_mode", safeCountryFilterMode.name)
                            putBoolean("title_optimizer_enabled", safeTitleOptEnabled)
                            putBoolean("title_optimizer_strip_country", safeTitleOptStripCountry)
                            putBoolean("mv_smart_scaling", safeMultiViewSmartScaling)
                            putBoolean("iptv_vod_enabled", safeIptvVodEnabled)
                            putBoolean("auto_preview_in_guide", safeAutoPreviewInGuide)
                            putString("afr_scope", safeAfrScope.name)
                            putString("broadcast_loudness_mode", safeLoudnessMode.name)
                            putBoolean("auto_play_next_episode", safeAutoPlayNextEpisode)
                            putString("preferred_vod_audio_lang", safeVodAudioLang)
                            putString("preferred_vod_subtitle_lang", safeVodSubLang)
                            putString("jellyfin_skip_mode", safeJellyfinSkipMode.name)
                            if (encodedTitleWords == null) remove("title_optimizer_words_json")
                            else putString("title_optimizer_words_json", encodedTitleWords)
                            putStringSet("selected_regions", regionsCopy)
                            putStringSet("selected_metros", metrosCopy)
                            // An empty/absent league list (older or desktop backups) means "default to all leagues",
                            // never "no leagues": persisting an empty set would disable every league permanently.
                            if (leaguesCopy == null) remove("enabled_leagues") else putStringSet("enabled_leagues", leaguesCopy)
                            putBoolean("onboarding_completed", onboardingDone)
                            if (encodedOffsets == null) remove("source_catchup_offsets_json")
                            else putString("source_catchup_offsets_json", encodedOffsets)
                        }
                        payload.uxSettings?.normalized()?.let { ux ->
                            UxPreferencesStore.writeUxSettings(prefs, ux, storePlatform.currentTimeMs())
                        }
                        if (payload.vodWatchlist.isNotEmpty()) {
                            val existingWatchlist = UxPreferencesStore.readVodWatchlist(prefs, profileId = null, includeDeleted = true)
                            val mergedWatchlist = LinkedHashMap<Pair<String, String>, VodWatchlistItem>()
                            for (item in existingWatchlist) {
                                mergedWatchlist[item.profileId.ifBlank { UserProfileEntity.DEFAULT_ID } to item.itemKey] = item
                            }
                            for (item in payload.vodWatchlist) {
                                if (!item.deleted && item.itemKey.isNotBlank()) {
                                    val pid = item.profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
                                    mergedWatchlist[pid to item.itemKey] = item.copy(profileId = pid)
                                }
                            }
                            UxPreferencesStore.replaceVodWatchlistAll(prefs, mergedWatchlist.values.toList())
                        }
                        if (payload.followedProgrammes.isNotEmpty()) {
                            val existingFollowed = UxPreferencesStore.readFollowedProgrammes(prefs, profileId = null, includeDeleted = true)
                            val mergedFollowed = LinkedHashMap<Pair<String, String>, FollowedProgrammeRule>()
                            for (rule in existingFollowed) {
                                mergedFollowed[rule.profileId.ifBlank { UserProfileEntity.DEFAULT_ID } to rule.id] = rule
                            }
                            for (rule in payload.followedProgrammes) {
                                if (!rule.deleted && rule.id.isNotBlank() && rule.titleQuery.isNotBlank()) {
                                    val pid = rule.profileId.ifBlank { UserProfileEntity.DEFAULT_ID }
                                    mergedFollowed[pid to rule.id] = rule.copy(profileId = pid)
                                }
                            }
                            UxPreferencesStore.replaceFollowedProgrammesAll(prefs, mergedFollowed.values.toList())
                        }
                        if (restoredModulesConfigured) {
                            persistEnabledAppModules(effectiveRestoredModules, configured = true)
                        }
                        if (payload.profiles.isNotEmpty()) {
                            shouldReloadProfilesAfterCommit = true
                        }
                        if (nextUserSync != null) {
                            shouldReinitUserSyncAfterCommit = true
                        }

                        withContext(mainImmediate) {

                            playbackEngine.updateAudioSyncOffsetMs(safeAudioOffset)
                            playbackEngine.updateCaptionOffsetMs(safeCaps.offsetMs)
                            playbackEngine.updateBroadcastLoudnessMode(safeLoudnessMode)
                            if (restoredJellyfinConfig != null && jellyfin.jellyfinCredentialGen.get() == restoredJfCredGen) {
                                val prevCastJf = castBridge.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
                                val prevLocalJf = activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
                                val prevJfTarget = prevCastJf ?: prevLocalJf
                                val prevJfPosMs = if (prevCastJf != null) {
                                    castBridge.castProgress.value.positionMs.coerceAtLeast(0L)
                                } else {
                                    (if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() else null)?.takeIf { it >= 0L }
                                        ?: jellyfin.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                                        ?: 0L
                                }
                                val oldJfClient = jellyfin.swapClientForRestore()
                                stopCastPlaybackIfMatches { it is ActivePlaybackTarget.JellyfinItemTarget }
                                if (_uiState.value.singlePlayer.isSinglePlayerOpen && activeTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                                    closeSinglePlayer()
                                }
                                if (oldJfClient != null && prevJfTarget != null && prevJfTarget.plan.playSessionId.isNotBlank() &&
                                    previousJellyfinForStop.isConfigured
                                ) {
                                    jellyfin.reportStoppedForRestore(
                                        oldJfClient = oldJfClient,
                                        previousJellyfinForStop = previousJellyfinForStop,
                                        prevJfTarget = prevJfTarget,
                                        prevJfPosMs = prevJfPosMs,
                                        devName = jellyfinDeviceName(),
                                    )
                                } else {
                                    oldJfClient?.clearCache()
                                }
                                storePlatform.shutdownJellyfinImageLoader()
                                if (effectiveRestoredModules.jellyfin) {
                                    restoredJellyfinConfig
                                        ?.takeIf { restoredJfCredGen >= 0L && jellyfin.jellyfinCredentialGen.get() == restoredJfCredGen }
                                        ?.let(::syncJellyfinArtworkAuth)
                                } else {
                                    resolvedJellyfinPlatform.clearJellyfinArtworkAuth()
                                }
                            }
                            if (nextPlex != null || !effectiveRestoredModules.plex) {
                                stopCastPlaybackIfMatches { it is ActivePlaybackTarget.PlexItemTarget }
                                if (_uiState.value.singlePlayer.isSinglePlayerOpen && activeTarget is ActivePlaybackTarget.PlexItemTarget) {
                                    closeSinglePlayer()
                                }
                                resolvedPlexPlatform.clearPlexArtworkAuth()
                            }
                            _uiState.update {
                                it.copy(
                                    useDeviceLocalTimezone = st.useDeviceLocalTimezone,
                                    manualTimezoneId = st.manualTimezoneId.trim(),
                                    use24HourTime = st.use24HourTime,
                                    autoResumeLastChannel = st.autoResumeLastChannel,
                                    defaultUserAgent = safeUa,
                                    multiViewDecoderCap = safeCap,
                                    bgSyncEnabled = st.bgSyncEnabled,
                                    bgSyncScope = safeScope,
                                    syncOnLaunch = st.syncOnLaunch,
                                    startupCatalogCacheEnabled = st.startupCatalogCacheEnabled,
                                    startupCacheStats = StartupCacheStats(),
                                    syncOnMetered = st.syncOnMetered,
                                    epgRefreshIntervalHours = safeRefresh,
                                    showUnhealthyFeeds = st.showUnhealthyFeeds,
                                    afrMode = safeAfrMode,
                                    afrSwitchDelayMs = safeAfrDelay,
                                    liveBufferProfile = safeBuf,
                                    audioOutputMode = safeAudio,
                                    videoDecoderMode = safeVideo,
                                    abrPolicy = safeAbr,
                                    tunneledPlayback = st.tunneledPlayback,
                                    audioSyncOffsetMs = safeAudioOffset,
                                    stereoDownmix = st.stereoDownmix,
                                    previewInGuide = st.previewInGuide,
                                    showCornerClock = st.showCornerClock,
                                    invertChannelUpDown = st.invertChannelUpDown,
                                    themeMode = safeThemeMode,
                                    themeLightStartMin = safeLightStart,
                                    themeDarkStartMin = safeDarkStart,
                                    dvrPrePaddingMin = safePrePad,
                                    dvrPostPaddingMin = safePostPad,
                                    liveTimeshiftSec = safeTimeshift,
                                    tvPipEnabled = safeTvPip,
                                    bgAudioEnabled = safeBgAudio,
                                    biometricParentalEnabled = safeBio,
                                    remoteKeyBindings = safeKeys,
                                    captionStyle = safeCaps,
                                    commercialSkipMode = safeSkipMode,
                                    commercialJumpSec = safeSkipJump,
                                    strictHttpsCredentials = safeStrictHttps,
                                    allowedCountries = safeAllowedCountries,
                                    countryFilterIncludeUntagged = safeIncludeUntagged,
                                    countryFilterMode = safeCountryFilterMode,
                                    titleOptimizerEnabled = safeTitleOptEnabled,
                                    titleOptimizerStripCountryPrefixes = safeTitleOptStripCountry,
                                    titleOptimizerWords = safeTitleOptWords,
                                    multiViewSmartScaling = safeMultiViewSmartScaling,
                                    iptvVodEnabled = effectiveRestoredModules.iptvVod,
                                    autoPreviewInGuide = safeAutoPreviewInGuide,
                                    afrScope = safeAfrScope,
                                    broadcastLoudnessMode = safeLoudnessMode,
                                    autoPlayNextEpisode = safeAutoPlayNextEpisode,
                                    preferredVodAudioLang = safeVodAudioLang,
                                    preferredVodSubtitleLang = safeVodSubLang,
                                    enabledModules = effectiveRestoredModules,
                                    modulesConfigured = restoredModulesConfigured,
                                    iptvVod = if (effectiveRestoredModules.iptvVod) it.iptvVod else IptvVodUiState(),
                                    extraEpgDisplayHosts = updatedExtraHosts.ifEmpty { it.extraEpgDisplayHosts },
                                    selectedRegions = restoredMarkets.selectedRegions,
                                    selectedMetros = restoredMarkets.selectedMetros,
                                    enabledLeagues = restoredMarkets.effectiveEnabledLeagues,
                                    selectedLeague = it.selectedLeague.takeIf(restoredMarkets.effectiveEnabledLeagues::contains) ?: "all",
                                    onboardingCompleted = onboardingDone,
                                    showOnboardingOverlay = !onboardingDone,
                                    smbDvr = restoredSmbConfig?.let { restored -> dvr.smbConfigToUiState(restored) } ?: it.smbDvr,
                                    jellyfin = if (!effectiveRestoredModules.jellyfin) {
                                        JellyfinUiState(sessionRevision = it.jellyfin.sessionRevision + 1)
                                    } else {
                                        restoredJellyfinConfig
                                            ?.takeIf { restoredJfCredGen >= 0L && jellyfin.jellyfinCredentialGen.get() == restoredJfCredGen }
                                            ?.let { restored ->
                                                jellyfinConfigToUiState(restored, JellyfinUiState(sessionRevision = it.jellyfin.sessionRevision + 1))
                                            } ?: it.jellyfin
                                    },
                                    jellyfinSkipMode = safeJellyfinSkipMode,
                                    plex = if (!effectiveRestoredModules.plex) {
                                        PlexUiState()
                                    } else if (nextPlex != null) {
                                        plexController.plexConfigToUiState(nextPlex, it.plex)
                                    } else {
                                        it.plex
                                    },
                                    tmdbConfigured = nextTmdb?.isConfigured ?: it.tmdbConfigured,
                                    sourceCatchupOffsets = restoredOffsets,
                                )
                            }
                            if (!effectiveRestoredModules.iptvVod) vod.resetForDisabled()
                            reloadUxAndProfilePrefs(_uiState.value.activeProfile.id)
                            restoreParentalContentLimits(payload.parentalContentLimits)
                            if (effectiveRestoredModules.plex && nextPlex != null) {
                                parentScope.launch { plexController.initializeFromStore() }
                            }
                            _uiState.update { cur ->
                                val showVod = cur.showOnDemandTab
                                val nextSection = if (cur.modulesConfigured) {
                                    resolveEnabledSection(cur.activeSection, effectiveRestoredModules, showOnDemandTab = showVod)
                                } else {
                                    cur.activeSection
                                }
                                if (nextSection == cur.activeSection) cur else cur.copy(activeSection = nextSection)
                            }
                            storePlatform.onEnabledAppModulesChanged(effectiveRestoredModules)
                            applyModuleTransitionEffects(prev = prevModulesBeforeRestore, normalized = effectiveRestoredModules)
                            refreshProfileBudget()
                            reprojectForDisplaySettings()
                            reschedulePeriodicSyncAsync(forceUpdate = true)
                            if (payload.schemaVersion >= 4) {
                                val normalizedLang = localeHost.normalizeLanguageTag(st.appLanguageTag)
                                if (normalizedLang != curState.appLanguageTag) setAppLanguage(normalizedLang)
                            }
                            val finalMods = _uiState.value.enabledModules
                            if (finalMods.iptvLive && payload.includesCredentials && payload.sources.any { it.enabled }) {
                                parentScope.launch {
                                    sync.cancelSyncJob()
                                    syncAllSources()
                                }
                            } else if (finalMods.effectiveDvr && payload.autoDvrRules.isNotEmpty()) {
                                parentScope.launch { dvr.evaluateAutoDvrRules() }
                            }
                        }
                    }
                },
                commitUnderLocks = { preparedCommit?.invoke() },
            )
        }
        if (shouldReloadProfilesAfterCommit) {
            profileController.reloadProfiles()
        }
        if (shouldReinitUserSyncAfterCommit) {
            userSync.initialize()
        }
        return if (payload.includesCredentials) {
            str(
                VmStringKey.SETTINGS_BACKUP_RESTORED_WITH_CREDS,
                quantity(VmPluralKey.SOURCES, payload.sources.size),
                quantity(VmPluralKey.FAVORITES, payload.favoriteChannelIds.size),
            )
        } else {
            quantity(VmPluralKey.SETTINGS_BACKUP_RESTORED_SANITIZED, payload.sources.size)
        }
    }

    /**
     * D-44: applies backed-up Block adult content / Maximum rating. Never while restricted (locked parental session
     * or Kids mode; the import itself is refused then). With an unlocked PIN session the limits replace the current
     * ones; with Parental Controls off they are stored for when a PIN is set and enforced from then on.
     */
    private fun restoreParentalContentLimits(limits: BackupParentalContentLimits?) {
        limits ?: return
        val st = _uiState.value
        if (st.isMutationRestricted) return
        val current = st.parent
        val next = current.copy(
            blockAdult = limits.blockAdult,
            maxRating = ParentalGate.normalizeMaxRatingChoice(limits.maxRating),
        )
        if (next.blockAdult == current.blockAdult && next.maxRating == current.maxRating) return
        if (current.unlocked) {
            changeParentRules(next)
            return
        }
        if (current.enabled) return
        parental.save(next)
        _uiState.update { it.copy(parent = parental.rules(unlocked = false)) }
    }

    private suspend fun restoreDatabaseRows(
        payload: DialbirdBackupPayload,
        existingExtraUrls: Map<String, String> = emptyMap(),
        preserveMetaAndValidatorsIds: Set<String> = emptySet(),
    ) {
        val mergedPresetCount = (db.multiViewPresetDao().getAll().mapTo(HashSet()) { it.id } + payload.multiViewPresets.map { it.id }).size
        if (mergedPresetCount > ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
            failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_PRESETS))
        }
        val mergedExtraEpgCount = (db.extraEpgSourceDao().getAll().mapTo(HashSet()) { it.id } + payload.extraEpgSources.map { it.id }).size
        if (mergedExtraEpgCount > ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
            failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_EXTRA_EPG))
        }
        val mergedTeamsCount = (db.myTeamDao().getAllKeys().toHashSet() + payload.myTeams.map { it.teamKey }).size
        if (mergedTeamsCount > ConfigBackupCodec.MAX_MY_TEAMS) {
            failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_TEAMS))
        }
        val mergedAutoDvrCount = (db.autoDvrRuleDao().getAll().mapTo(HashSet()) { it.id } + payload.autoDvrRules.map { it.id }).size
        if (mergedAutoDvrCount > ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            failBackupValidation(str(VmStringKey.ERR_BACKUP_TOO_MANY_AUTODVR))
        }

        for (s in payload.sources) {
            val existing = db.playlistSourceDao().getById(s.id)
            val sType = SourceType.fromString(s.sourceType)
            val isDispatcharrSrc = sType == SourceType.DISPATCHARR
            val targetClassification = if (isDispatcharrSrc) ClassificationMode.CURATED_PASSTHROUGH else ClassificationMode.fromString(s.classificationMode)
            val targetUnmatched = if (isDispatcharrSrc) true else s.includeUnmatchedGroups
            val targetReplays = if (isDispatcharrSrc) false else s.includeSportsReplayVod
            val targetIncludedJson = if (isDispatcharrSrc) null else s.includedGroupsJson
            val preserveExistingMeta = existing != null &&
                existing.sourceType == sType.name &&
                (!payload.includesCredentials || s.id in preserveMetaAndValidatorsIds)
            val sameAllImportFilters = preserveExistingMeta && existing != null &&
                ClassificationMode.fromString(existing.classificationMode) == targetClassification &&
                existing.includeUnmatchedGroups == targetUnmatched &&
                existing.includeSportsReplayVod == targetReplays &&
                SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(targetIncludedJson)
            val preservePlaylistValidators = preserveExistingMeta && sameAllImportFilters
            val knownLimit = if (sType == SourceType.XTREAM && preserveExistingMeta) {
                existing?.providerConnectionLimit?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            } else null
            val requested = (s.secrets?.configuredMaxConnections ?: s.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            val effectiveMax = when {
                isDispatcharrSrc -> {
                    // A credentials-free restore keeps this device's manual selection, if any.
                    val override = when {
                        payload.includesCredentials -> s.secrets?.configuredMaxConnections
                        preserveExistingMeta -> secretStore.getSecrets(s.id).configuredMaxConnections
                        else -> null
                    }
                    DispatcharrConnectionBudget.effective(override)
                }
                sType == SourceType.XTREAM -> minOf(requested, knownLimit ?: 1)
                else -> requested
            }
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = s.id,
                    name = s.name.trim().ifBlank { "Restored Source" },
                    sourceType = sType.name,
                    classificationMode = targetClassification.name,
                    priority = if (isDispatcharrSrc) 0 else s.priority.coerceIn(0, 100),
                    maxConnections = effectiveMax,
                    providerConnectionLimit = knownLimit,
                    includeUnmatchedGroups = targetUnmatched,
                    includeSportsReplayVod = targetReplays,
                    userAgent = s.userAgent.trim(),
                    epgOffsetMinutes = s.epgOffsetMinutes.coerceIn(-720, 720),
                    enabled = s.enabled,
                    lastSyncEpochSec = if (preserveExistingMeta) existing?.lastSyncEpochSec ?: 0L else 0L,
                    lastSyncReadCount = if (preserveExistingMeta) existing?.lastSyncReadCount ?: -1 else -1,
                    lastSyncChannelCount = if (preserveExistingMeta) existing?.lastSyncChannelCount ?: 0 else 0,
                    lastSyncEpgCount = if (preserveExistingMeta) existing?.lastSyncEpgCount ?: 0 else 0,
                    lastSyncError = if (preserveExistingMeta) existing?.lastSyncError.orEmpty() else "",
                    accountExpiryEpochSec = if (preserveExistingMeta) existing?.accountExpiryEpochSec else null,
                    playlistEtag = if (preservePlaylistValidators) existing?.playlistEtag.orEmpty() else "",
                    playlistLastModified = if (preservePlaylistValidators) existing?.playlistLastModified.orEmpty() else "",
                    epgEtag = if (preservePlaylistValidators) existing?.epgEtag.orEmpty() else "",
                    epgLastModified = if (preservePlaylistValidators) existing?.epgLastModified.orEmpty() else "",
                    serverTimezone = if (preserveExistingMeta) existing?.serverTimezone.orEmpty() else "",
                    includedGroupsJson = targetIncludedJson,
                    manualExpiryEpochSec = SourceExpiryPolicy.sanitizeEpochSec(s.manualExpiryEpochSec),
                )
            )
        }
        if (payload.groupPrefs.isNotEmpty()) {
            db.groupPrefDao().upsertAll(payload.groupPrefs.map { GroupPrefEntity(it.groupKey, it.hidden, it.sortOrder) })
        }
        if (payload.resetChannelPrefIds.isNotEmpty()) {
            val resetIds = payload.resetChannelPrefIds.distinct()
            db.channelPrefDao().deleteByIdsChunked(resetIds)
            resetIds.forEach { userSync.recordChannelPrefDeleted(it) }
        }
        if (payload.channelPrefs.isNotEmpty()) {
            db.channelPrefDao().upsertAll(
                payload.channelPrefs.map { it.toEntity() }
            )
        }
        if (payload.multiViewPresets.isNotEmpty()) {
            db.multiViewPresetDao().upsertAll(
                payload.multiViewPresets.map { p ->
                    MultiViewPresetEntity(
                        id = p.id,
                        name = p.name.trim().take(60).ifBlank { "Multi-View Preset" },
                        layoutMode = p.layoutMode.trim().ifBlank { "2-split" },
                        channelIdsJson = p.channelIdsJson,
                        createdAtEpochMs = p.createdAtEpochMs.coerceAtLeast(0L),
                    )
                }
            )
        }
        if (payload.extraEpgSources.isNotEmpty()) {
            val existingExtraById = db.extraEpgSourceDao().getAll().associateBy { it.id }
            val restoredExtras = payload.extraEpgSources.mapNotNull { e ->
                val existing = existingExtraById[e.id]
                val prevUrl = existingExtraUrls[e.id]?.takeIf { it.isNotBlank() } ?: existing?.epgUrl.orEmpty()
                val effectiveUrl = e.epgUrl.trim().ifBlank { if (!payload.includesCredentials) prevUrl else "" }
                if (effectiveUrl.isBlank()) return@mapNotNull null
                val sameUrl = prevUrl == effectiveUrl
                ExtraEpgSourceEntity(
                    id = e.id,
                    name = e.name.trim().take(64).ifBlank { str(VmStringKey.SETTINGS_EXTRA_EPG_DEFAULT_NAME) },
                    epgUrl = "",
                    enabled = e.enabled,
                    etag = if (sameUrl) existing?.etag else null,
                    lastSyncEpochSec = if (sameUrl) existing?.lastSyncEpochSec ?: 0L else 0L,
                    programCount = if (sameUrl) existing?.programCount ?: 0 else 0,
                    lastError = null,
                )
            }
            if (restoredExtras.isNotEmpty()) db.extraEpgSourceDao().upsertAll(restoredExtras)
        }
        if (payload.myTeams.isNotEmpty()) {
            db.myTeamDao().upsertAll(
                payload.myTeams.map {
                    MyTeamEntity(
                        teamKey = it.teamKey,
                        displayName = it.displayName,
                        shortName = it.shortName,
                        badgeCode = it.badgeCode,
                        primaryColor = it.primaryColor,
                        accentColor = it.accentColor,
                        aliasesJson = it.aliasesJson,
                        homeDmaCitiesJson = it.homeDmaCitiesJson,
                        homeDmaCallSignsJson = it.homeDmaCallSignsJson,
                        rsnKeywordsJson = it.rsnKeywordsJson,
                        leaguesJson = it.leaguesJson,
                        enabled = it.enabled,
                        sortOrder = it.sortOrder,
                    )
                }
            )
        }
        if (payload.autoDvrRules.isNotEmpty()) {
            db.autoDvrRuleDao().upsertAll(
                payload.autoDvrRules.map { r ->
                    AutoDvrRuleEntity(
                        id = r.id.trim(),
                        label = r.label.trim().take(80).ifBlank { r.matchQuery.trim().take(80) },
                        ruleType = AutoDvrRuleTypes.normalize(r.ruleType),
                        matchQuery = r.matchQuery.trim().take(120),
                        channelId = r.channelId?.trim()?.takeIf { it.isNotEmpty() },
                        prePaddingMinutes = DvrPaddingPolicy.clampPre(r.prePaddingMinutes),
                        postPaddingMinutes = DvrPaddingPolicy.clampPost(r.postPaddingMinutes),
                        enabled = r.enabled,
                        createdAtEpochMs = r.createdAtEpochMs.coerceAtLeast(0L),
                    )
                }
            )
        }
        val restoredFavs = payload.resolvedFavoriteEntities(defaultAddedEpochSec = storePlatform.currentTimeMs() / 1000L)
        if (restoredFavs.isNotEmpty()) {
            db.favoriteDao().upsertAll(restoredFavs)
        }
        if (payload.profiles.isNotEmpty()) {
            val existingProfilesById = db.userProfileDao().getAll().associateBy { it.id }
            val restoredProfiles = payload.profiles.map { p ->
                val entity = p.toEntity()
                val existing = existingProfilesById[entity.id]
                if (!payload.includesCredentials && existing != null && entity.pinHash.isBlank()) {
                    entity.copy(pinHash = existing.pinHash)
                } else {
                    entity
                }
            }
            db.userProfileDao().upsertAll(restoredProfiles)
        }
    }

    fun setToastDismissPaused(paused: Boolean) = toasts.setToastDismissPaused(paused)
    fun showToast(msg: String, action: ToastAction? = null) = toasts.showToast(msg, action)
    fun invokeToastAction() = toasts.invokeToastAction()
    fun dismissToast() = toasts.dismissToast()

    /** D-25: sets/clears the persistent "video engine unavailable" status (Desktop libmpv load/init failure). */
    fun setPlayerEngineUnavailable(unavailable: Boolean) {
        if (_uiState.value.playerEngineUnavailable == unavailable) return
        _uiState.update { it.copy(playerEngineUnavailable = unavailable) }
    }

    fun completeAfrResyncPauseNow() {
        if (!pausedByAfrResync) return
        afrResyncJob?.cancel()
        afrResyncJob = null
        pausedByAfrResync = false
        val liveState = slotState0() ?: return
        if (playbackEngine.hasSlot(0) && _uiState.value.singlePlayer.isSinglePlayerOpen && liveState.channelId.isNotEmpty()) {
            resumeSinglePlayerIfPaused()
        }
    }

    fun applyAfrResyncPause(delayMs: Int) {
        val waitMs = delayMs.coerceIn(0, 3000).toLong()
        if (waitMs <= 0L) return
        val state0 = slotState0() ?: return
        if (!playbackEngine.hasSlot(0)) return
        val expectedGen = state0.prepGen
        val expectedCh = state0.channelId
        if ((!state0.playWhenReady && !pausedByAfrResync) || (_uiState.value.singlePlayer.isPaused && !pausedByAfrResync)) return
        afrResyncJob?.cancel()
        pausedByAfrResync = true
        if (state0.playWhenReady) {
            slot0Handle().pause()
        }
        afrResyncJob = parentScope.launch {
            delay(waitMs)
            if (!pausedByAfrResync) return@launch
            pausedByAfrResync = false
            val liveState = slotState0() ?: return@launch
            if (playbackEngine.hasSlot(0) &&
                liveState.prepGen == expectedGen &&
                liveState.channelId == expectedCh &&
                _uiState.value.singlePlayer.isSinglePlayerOpen
            ) {
                resumeSinglePlayerIfPaused()
            }
        }
    }

    fun onForegroundStart() {
        isHostForeground = true
        activeBgHandoffAttemptId = 0L
        val effectiveLang = localeHost.readEffectiveLanguageTag()
        val langChanged = effectiveLang != _uiState.value.appLanguageTag
        _uiState.update { cur ->
            if (!cur.isHostForeground || langChanged) {
                cur.copy(isHostForeground = true, appLanguageTag = effectiveLang)
            } else {
                cur
            }
        }
        lan.setDefaultLanguage(effectiveLang.ifEmpty { localeHost.activeLocaleTag() })
        if (isGatedByCustomSeedBootstrap()) {
            deferredForegroundStartPending = true
            if (langChanged) deferredLangSyncStatusUpdate = true
            return
        }
        deferredForegroundStartPending = false
        val shouldRefreshLangSyncStatus = langChanged || deferredLangSyncStatusUpdate
        deferredLangSyncStatusUpdate = false
        val mods = _uiState.value.enabledModules
        if (mods.iptvLive) {
            sync.startDispatcharrWatcherIfNeeded()
            rebuildEpgAndSportsIndex()
            reminders.syncForegroundReminderHandler()
        }
        if (mods.plex) {
            plexController.onForeground()
        }
        val wasBgAudio = backgroundLiveAudioActive
        backgroundLiveAudioActive = false
        if (shouldRefreshLangSyncStatus && !_uiState.value.isSyncing) {
            val cur = _uiState.value
            sync.publishSyncStatusText(computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size))
        }
        if (mods.effectiveDvr) {
            parentScope.launch { storePlatform.reconcileAlarmsAndRecordings() }
        }
        val st = _uiState.value
        setSportsForeground(mods.effectiveSports && !st.isInPictureInPictureMode)
        if (mods.iptvLive && !st.isInPictureInPictureMode) reminders.startReminderWatcher()
        val sp = st.singlePlayer
        if (sp.isSinglePlayerOpen && wasBgAudio) {
            if (!sp.isLiveStream) startWatchProgressTracker()
        } else if (sp.isSinglePlayerOpen && pausedByBackgroundStop) {
            pausedByBackgroundStop = false
            val resumeJf = (activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)?.takeIf { mods.jellyfin && !st.cast.isConnectingOrConnected }
            val resumePlex = (activeTarget as? ActivePlaybackTarget.PlexItemTarget)?.takeIf { mods.plex && !st.cast.isConnectingOrConnected }
            if (resumeJf != null) {
                val resumePos = jellyfin.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                    ?: resumeJf.item.resumePositionMs.takeIf { it > 0L }
                    ?: PlaybackConstants.TIME_UNSET
                jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                openJellyfinPlayback(
                    item = resumeJf.item,
                    nextEpisode = resumeJf.nextEpisode,
                    episodeQueue = resumeJf.episodeQueue,
                    startOver = false,
                    forceTranscode = resumeJf.usingTranscode,
                    overrideStartPositionMs = resumePos,
                )
            } else if (resumePlex != null) {
                val resumePos = plexController.plexBackgroundResumePosMs.takeIf { it > 0L }
                    ?: resumePlex.item.viewOffsetMs.takeIf { it > 0L }
                    ?: PlaybackConstants.TIME_UNSET
                plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                openPlexPlayback(
                    item = resumePlex.item,
                    nextEpisode = resumePlex.nextEpisode,
                    episodeQueue = resumePlex.episodeQueue,
                    startOver = false,
                    modeOverride = resumePlex.plan.playbackMode,
                    overrideStartPositionMs = resumePos,
                )
            } else {
                resumeSinglePlayerIfPaused()
                if (!sp.isLiveStream) startWatchProgressTracker()
            }
        } else if (st.cast.isConnectingOrConnected) {
            backgroundGuidePreviewChannelId = null
        } else if (mods.iptvLive && st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isNotEmpty()) {
            assignMultiViewChannels(st.multiView.tileChannels)
        } else if (mods.iptvLive && st.activeSection.supportsLiveChannelPreview && st.previewInGuide && backgroundGuidePreviewChannelId != null) {
            val prevId = backgroundGuidePreviewChannelId
            backgroundGuidePreviewChannelId = null
            val ch = st.allEnabledChannels.firstOrNull { it.channelId == prevId }
            if (ch != null) previewChannelInGuide(ch)
        } else {
            backgroundGuidePreviewChannelId = null
            val consumedDeepLink = maybeExecutePendingDeepLink()
            if (mods.iptvLive && !consumedDeepLink && pendingDeepLink == null) {
                maybeAutoResumeLastChannel(st.visibleChannels)
            }
        }
        maybeExecutePendingDeepLink()
    }

    fun onBackgroundStop(keepLiveAudioAlive: Boolean = false, bgHandoffAttemptId: Long = 0L) {
        parentSession++
        isHostForeground = false
        deferredForegroundStartPending = false
        _uiState.update { cur -> if (cur.isHostForeground) cur.copy(isHostForeground = false) else cur }
        sync.stopDispatcharrWatcher()
        reminders.syncForegroundReminderHandler()
        persistActiveNonLiveProgress(includeJellyfin = _uiState.value.cast.isConnected)
        val bgPosMs = if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs()?.takeIf { it >= 0L } else null
        if (activeTarget is ActivePlaybackTarget.JellyfinItemTarget && bgPosMs != null && bgPosMs > 0L) {
            jellyfin.jellyfinBackgroundResumePosMs = bgPosMs
        }
        if (activeTarget is ActivePlaybackTarget.PlexItemTarget && bgPosMs != null && bgPosMs > 0L) {
            plexController.plexBackgroundResumePosMs = playerTitlePosition(bgPosMs)
        }
        cancelPendingJellyfinPlaybackPlan()
        plexController.cancelPendingPlaybackPlan()
        stopActiveJellyfinSessionIfNeeded(
            target = if (!_uiState.value.cast.isConnected) activeTarget else null,
            posMs = bgPosMs,
            isPaused = true,
        )
        stopActivePlexSessionIfNeeded(
            target = if (!_uiState.value.cast.isConnected) activeTarget else null,
            posMs = bgPosMs,
        )
        watchProgressJob?.cancel()
        watchProgressJob = null
        if (_uiState.value.parent.unlocked) lockParentalControls() else lockKidsSettings()
        epgReloadJob?.cancel()
        setSportsForeground(false)
        reminders.stopWatcher()
        dismissReminderBanner(acknowledge = false)
        lan.stopLanOnboarding()
        val wasRecovering = errorRecoveryJob?.isActive == true
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        zapDebounceJob?.cancel()
        sustainedPlayJob?.cancel()
        val wasAfrPaused = pausedByAfrResync
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        val state = _uiState.value
        if (state.singlePlayer.isSinglePlayerOpen) {
            val canKeepBgAudio = keepLiveAudioAlive &&
                !state.isTvDevice &&
                state.bgAudioEnabled &&
                state.singlePlayer.isLiveStream &&
                !state.singlePlayer.isPaused &&
                canEnterPictureInPicture()
            if (canKeepBgAudio) {
                activeBgHandoffAttemptId = bgHandoffAttemptId
                backgroundLiveAudioActive = true
                pausedByBackgroundStop = false
                if (wasAfrPaused && playbackEngine.hasSlot(0)) {
                    slot0Handle().play()
                }
            } else {
                activeBgHandoffAttemptId = 0L
                suspendSlot0ForBackgroundStop(state, wasRecovering = wasRecovering, wasAfrPaused = wasAfrPaused)
            }
            releaseMultiViewSlotsOnly()
        } else {
            activeBgHandoffAttemptId = 0L
            backgroundLiveAudioActive = false
            playbackServiceHook.stop()
            backgroundGuidePreviewChannelId = state.guidePreviewChannelId
            stopGuidePreview()
            releaseMultiViewSlotsOnly()
            playbackEngine.releaseAll()
        }
    }

    /**
     * Desktop: the main window is hidden (tray) or minimized while the process keeps running. Unlike
     * [onBackgroundStop] this keeps the reminder watcher, LAN onboarding, the Dispatcharr watcher, periodic sync and
     * EPG refresh running; due reminders are re-routed to OS notifications and never auto-tune into the hidden window.
     */
    fun setHostWindowHidden(hidden: Boolean) {
        if (hostWindowHidden == hidden) return
        hostWindowHidden = hidden
        reminders.syncForegroundReminderHandler()
    }

    /**
     * Desktop hide-to-tray. Whether live audio keeps playing is decided only by [shouldContinueBackgroundLiveAudio]
     * (the Background Live Audio toggle, live-only, not paused, no cast, parental lock and content still allowed
     * while locked). Otherwise live playback is stopped (releasing the provider connection) and on-demand playback
     * paused until [onHostWindowShownFromTray]. Parental controls and Kids settings are re-locked; locking an
     * unlocked parental session closes the player, so restricted channels never keep playing in the tray.
     *
     * Returns true when the caller should keep slot 0 audio running with video rendering paused.
     *
     * @param playbackVisibleElsewhere popped-out Multi-View windows stay on screen, so their playback is left alone.
     */
    fun onHostWindowHiddenToTray(playbackVisibleElsewhere: Boolean = false): Boolean {
        // Evaluate before re-locking: the policy never keeps audio for an unlocked parental session.
        val keepLiveAudio = !playbackVisibleElsewhere && shouldContinueBackgroundLiveAudio()
        hostWindowTrayHidden = true
        setHostWindowHidden(true)
        stopGuidePreview()
        if (_uiState.value.parent.unlocked) lockParentalControls() else lockKidsSettings()
        if (playbackVisibleElsewhere) return false
        val st = _uiState.value
        if (st.cast.isConnectingOrConnected) return false
        if (st.singlePlayer.isSinglePlayerOpen) {
            if (keepLiveAudio) return true
            if (st.singlePlayer.isLiveStream) {
                val wasRecovering = errorRecoveryJob?.isActive == true
                errorRecoveryJob?.cancel()
                stallWatchdogJob?.cancel()
                zapDebounceJob?.cancel()
                sustainedPlayJob?.cancel()
                val wasAfrPaused = pausedByAfrResync
                pausedByAfrResync = false
                afrResyncJob?.cancel()
                suspendSlot0ForBackgroundStop(st, wasRecovering = wasRecovering, wasAfrPaused = wasAfrPaused)
            } else {
                val state0 = slotState0()
                val wasPlaying = playbackEngine.hasSlot(0) && state0 != null &&
                    (state0.playWhenReady || pausedByAfrResync) && state0.status != SlotPlaybackStatus.ENDED
                pauseSinglePlayerIfPlaying()
                pausedByBackgroundStop = wasPlaying
            }
            return false
        }
        if (st.enabledModules.iptvLive && st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isNotEmpty()) {
            releaseMultiViewSlotsOnly()
            multiViewReleasedByTrayHide = true
        }
        return false
    }

    /** Desktop: the main window is shown again after [onHostWindowHiddenToTray]; resumes what hiding suspended. */
    fun onHostWindowShownFromTray() {
        if (!hostWindowTrayHidden) return
        hostWindowTrayHidden = false
        setHostWindowHidden(false)
        val mvReleased = multiViewReleasedByTrayHide
        multiViewReleasedByTrayHide = false
        if (!isHostForeground) return
        val st = _uiState.value
        if (st.singlePlayer.isSinglePlayerOpen) {
            if (pausedByBackgroundStop && !st.cast.isConnectingOrConnected) resumeSinglePlayerIfPaused()
        } else if (mvReleased && st.enabledModules.iptvLive && st.activeSection == NavSection.MULTI_VIEW &&
            st.multiView.tileChannels.isNotEmpty()
        ) {
            assignMultiViewChannels(st.multiView.tileChannels)
        } else if (autoResumeDeferredByTrayHide && st.enabledModules.iptvLive && pendingDeepLink == null) {
            autoResumeDeferredByTrayHide = false
            maybeAutoResumeLastChannel(st.visibleChannels)
        }
    }

    /** Desktop in-process periodic playlist/EPG refresh check (see [SourceSyncController.runPeriodicRefresh]). */
    suspend fun runInProcessPeriodicRefresh(allowWhileBusy: Boolean): PeriodicRefreshOutcome {
        if (isGatedByCustomSeedBootstrap()) return PeriodicRefreshOutcome.DISABLED
        return sync.runPeriodicRefresh(allowWhileBusy)
    }

    fun onBackgroundFgsPromotionFailed(failedAttemptId: Long) {
        if (!BackgroundAudioPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = failedAttemptId,
                activeAttemptId = activeBgHandoffAttemptId,
                isHostForeground = isHostForeground,
                backgroundLiveAudioActive = backgroundLiveAudioActive,
            )
        ) {
            return
        }
        activeBgHandoffAttemptId = 0L
        suspendSlot0ForBackgroundStop(_uiState.value, wasRecovering = false, wasAfrPaused = false)
    }

    private fun suspendSlot0ForBackgroundStop(
        state: MainUiState,
        wasRecovering: Boolean,
        wasAfrPaused: Boolean,
    ) {
        backgroundLiveAudioActive = false
        playbackServiceHook.stop()
        val state0 = slotState0()
        if (playbackEngine.hasSlot(0) && state0 != null) {
            pausedByBackgroundStop = (state0.playWhenReady || wasAfrPaused) &&
                (state.singlePlayer.errorMessage == null || wasRecovering) &&
                (state0.status != SlotPlaybackStatus.ENDED || wasRecovering)
            slot0Handle().stop(clearItems = false)
        } else {
            pausedByBackgroundStop = false
        }
    }

    // ==================== OPTIONAL ON-DEMAND VOD (IPTV + JELLYFIN) ====================

    private fun getOrCreateIptvVodRepo(): IptvVodRepository = vod.getOrCreateIptvVodRepo()
    private fun getOrCreateJellyfinClient(): JellyfinClient = jellyfin.getOrCreateJellyfinClient()
    private fun jellyfinDeviceName(): String = jellyfin.jellyfinDeviceName()
    private fun jellyfinConfigToUiState(cfg: JellyfinConfig, prev: JellyfinUiState = JellyfinUiState()): JellyfinUiState =
        jellyfin.jellyfinConfigToUiState(cfg, prev)
    private fun syncJellyfinArtworkAuth(cfg: JellyfinConfig) = jellyfin.syncJellyfinArtworkAuth(cfg)
    fun jellyfinServerOrigin(): ParsedHttpUrl? = jellyfin.jellyfinServerOrigin()
    fun setIptvVodEnabled(enabled: Boolean) = vod.setIptvVodEnabled(enabled)

    fun selectOnDemandSource(sourceKey: String) {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        _uiState.update { it.copy(selectedOnDemandSourceKey = sourceKey) }
        when (sourceKey) {
            "plex" -> {
                if (st.enabledModules.plex && st.plex.isConfigured &&
                    (st.plex.sections.isEmpty() || plexController.plexHomeStale) &&
                    !st.plex.isLoadingHome
                ) {
                    plexController.loadHomeHubs(forceRefresh = false)
                }
            }
            "jellyfin" -> {
                if (st.enabledModules.jellyfin && st.jellyfin.isConfigured &&
                    (st.jellyfin.views.isEmpty() || jellyfin.jellyfinHomeStale) &&
                    !st.jellyfin.isLoadingHome
                ) {
                    loadJellyfinHome(forceRefresh = false)
                }
            }
            else -> if (st.enabledModules.iptvVod && st.iptvVodEnabled) selectIptvVodSource(sourceKey)
        }
    }

    fun ensureOnDemandTabLoaded() {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        val mods = st.enabledModules
        val desiredKey = st.selectedOnDemandSourceKey.takeIf { key ->
            (key == "plex" && mods.plex) ||
                (key == "jellyfin" && mods.jellyfin && st.jellyfin.isConfigured) ||
                (mods.iptvVod && st.iptvVodEnabled && st.vodCapableSources.any { it.id == key })
        } ?: when {
            mods.plex -> "plex"
            mods.jellyfin && st.jellyfin.isConfigured -> "jellyfin"
            mods.iptvVod && st.iptvVodEnabled -> st.vodCapableSources.firstOrNull()?.id.orEmpty()
            else -> ""
        }
        if (desiredKey.isEmpty()) return
        if (desiredKey != st.selectedOnDemandSourceKey) {
            _uiState.update { it.copy(selectedOnDemandSourceKey = desiredKey) }
        }
        when (desiredKey) {
            "plex" -> {
                if (st.plex.isConfigured &&
                    (plexController.plexHomeStale || (st.plex.sections.isEmpty() && st.plex.hubs.isEmpty())) &&
                    !st.plex.isLoadingHome
                ) {
                    plexController.loadHomeHubs(forceRefresh = false)
                }
            }
            "jellyfin" -> {
                if ((jellyfin.jellyfinHomeStale || (st.jellyfin.views.isEmpty() && st.jellyfin.resumeItems.isEmpty() && st.jellyfin.latestItems.isEmpty())) &&
                    !st.jellyfin.isLoadingHome
                ) {
                    loadJellyfinHome(forceRefresh = false)
                }
            }
            else -> {
                val curVod = st.iptvVod
                if (curVod.selectedSourceId != desiredKey || (curVod.categories.isEmpty() && !curVod.isLoadingCategories)) {
                    selectIptvVodSource(desiredKey)
                }
            }
        }
    }

    fun selectIptvVodSource(sourceId: String) = vod.selectIptvVodSource(sourceId)
    fun selectIptvVodKind(kind: VodKind) = vod.selectIptvVodKind(kind)

    fun refreshActiveOnDemand() {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        if (st.selectedOnDemandSourceKey == "plex" || (st.selectedOnDemandSourceKey.isEmpty() && st.enabledModules.plex)) {
            if (st.plex.isConfigured) plexController.loadHomeHubs(forceRefresh = true)
            return
        }
        if (st.selectedOnDemandSourceKey == "jellyfin" || (st.selectedOnDemandSourceKey.isEmpty() && st.enabledModules.jellyfin && st.jellyfin.isConfigured)) {
            if (st.enabledModules.jellyfin) loadJellyfinHome(forceRefresh = true)
            return
        }
        val sourceId = st.iptvVod.selectedSourceId ?: st.vodCapableSources.firstOrNull()?.id ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        vod.clearSourceCache(sourceId)
        _uiState.update { cur -> cur.copy(iptvVod = cur.iptvVod.copy(isLoadingCategories = true, errorMessage = null)) }
        vod.loadIptvVodCategoriesInternal(source, st.iptvVod.selectedKind, forceRefresh = true)
    }

    fun selectIptvVodCategory(categoryId: String, categoryName: String) = vod.selectIptvVodCategory(categoryId, categoryName)
    fun updateIptvVodSearchQuery(query: String) = vod.updateIptvVodSearchQuery(query)
    fun loadMoreIptvVodItems() = vod.loadMoreIptvVodItems()
    fun resolveVodCategoryName(item: VodCatalogItem, st: MainUiState = _uiState.value): String = vod.resolveVodCategoryName(item, st)
    fun openIptvVodDetail(item: VodCatalogItem) = vod.openIptvVodDetail(item)
    fun dismissIptvVodDetail() = vod.dismissIptvVodDetail()

    fun openIptvVodPlayback(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        nextEpisode: VodEpisodeItem? = null,
        episodeQueue: List<VodEpisodeItem> = emptyList(),
        startOver: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) {
        val st = _uiState.value
        val effectiveCategory = resolveVodCategoryName(item, st)
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.enabledModules.iptvVod ||
            !st.iptvVodEnabled ||
            (effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodCategory(effectiveCategory, effRules) ||
            !ParentalGate.allowsRating(item.rating, effRules) ||
            !ProfileController.allowsVodCategory(effectiveCategory, st.activeProfile)
        ) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val normalizedItem = if (item.categoryName == effectiveCategory) item else item.copy(categoryName = effectiveCategory)
        val itemId = episode?.id ?: item.id
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                applyRewindOnResume(overrideStartPositionMs)
            else -> resolveResumablePositionMs(PlaybackProgressEntity.buildKey("iptv_vod", itemId))
                .takeIf { it != PlaybackConstants.TIME_UNSET }
                ?: resolveResumablePositionMs(PlaybackProgressEntity.buildKey("vod", itemId))
        }
        val effectiveQueue = episodeQueue.ifEmpty {
            st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
        }
        val resolvedNextEpisode = nextEpisode ?: if (effectiveQueue.isNotEmpty()) {
            val epIdx = effectiveQueue.indexOfFirst { it.id == itemId }
            if (epIdx >= 0) effectiveQueue.getOrNull(epIdx + 1) else null
        } else {
            null
        }
        val target = ActivePlaybackTarget.IptvVodItem(
            item = normalizedItem,
            episode = episode,
            nextEpisode = resolvedNextEpisode,
            episodeQueue = effectiveQueue,
        )
        val castState = st.cast
        if (castState.isConnected) {
            requestCastForTarget(target, if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs)
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            castBridge.pendingCastTarget = target
            castBridge.pendingCastStartPosMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
            return
        }

        val playbackOwnerProfileId = st.activeProfile.id
        prepareLocalPlaybackTargetChange()
        activeTarget = target
        activePlaybackOwnerProfileId = playbackOwnerProfileId
        syncCaptionOffsetForActiveTarget()

        val adjacentEps = effectiveQueue.map { ep ->
            ActiveSeriesEpisodeOption(
                episodeId = ep.id,
                title = "S${ep.seasonNumber}E${ep.episodeNumber} · ${ep.title}",
                seasonNumber = ep.seasonNumber,
                episodeNumber = ep.episodeNumber,
                isCurrent = ep.id == itemId,
            )
        }
        val displayTitle = episode?.let { "${item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: item.title
        val subtitle = episode?.title?.takeIf { it.isNotBlank() && it != item.title } ?: item.categoryName
        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = displayTitle,
                    subtitle = subtitle,
                    activeChannelId = itemId,
                    activeSourceId = item.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = false,
                    isIptvVodPlayback = true,
                    hasNextEpisode = resolvedNextEpisode != null,
                    nextEpisodeTitle = resolvedNextEpisode?.let { "S${it.seasonNumber}E${it.episodeNumber} · ${it.title}" }.orEmpty(),
                    adjacentEpisodes = adjacentEps,
                    activeEpisodeId = episode?.id.orEmpty(),
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = resolveEffectiveAudioGainPercent(itemId, cur),
                ),
            )
        }
        _subtitleCues.value = emptyList()
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        startIptvVodPlayback(
            target = target,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            resumePlayback = true,
            initialStartPositionMs = resumePosMs,
        )
        uxPersonalization.launchIntroDbLookupIfEnabled(normalizedItem, episode)
    }

    private fun iptvVodRequest(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest? = iptvVodRequestAtDnsIndex(
        item = item,
        episode = episode,
        backupDnsIndex = if (useBackupDns) 1 else 0,
    )

    private fun iptvVodRequestAtDnsIndex(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        backupDnsIndex: Int = 0,
    ): ResolvedPlaybackRequest? {
        val state = _uiState.value
        val source = state.sources.firstOrNull { it.id == item.sourceId && it.enabled } ?: return null
        val secrets = withPlaybackSecrets(source.id) { it } ?: return null
        val req = getOrCreateIptvVodRepo().resolvePlaybackAtDnsIndex(
            source = source,
            secrets = secrets,
            item = item,
            episode = episode,
            globalDefaultUserAgent = state.defaultUserAgent,
            backupDnsIndex = backupDnsIndex,
        )
        val chId = episode?.id ?: item.id
        return req.copy(
            quota = state.quotaFor(source.id),
            preferredEngine = resolveChannelPreferredEngine(chId, state),
        )
    }

    private fun startIptvVodPlayback(
        target: ActivePlaybackTarget.IptvVodItem,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) = startIptvVodPlaybackAtDnsIndex(
        target = target,
        preferExtAudio = preferExtAudio,
        forcedFormat = forcedFormat,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        resume = resume,
        resumePlayback = resumePlayback,
        initialStartPositionMs = initialStartPositionMs,
        preserveTrackOverrides = preserveTrackOverrides,
    )

    private fun startIptvVodPlaybackAtDnsIndex(
        target: ActivePlaybackTarget.IptvVodItem,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        backupDnsIndex: Int,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!isHostForeground) return
        singlePlayerBackupDnsIndex = backupDnsIndex
        val req = iptvVodRequestAtDnsIndex(target.item, target.episode, backupDnsIndex) ?: run {
            _uiState.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = str(VmStringKey.ERR_SOURCE_CREDS_UNAVAILABLE),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    ),
                )
            }
            return
        }
        val itemId = target.episode?.id ?: target.item.id
        val prevState = slotState0()?.takeIf { resume && !it.isLive && it.channelId == itemId }
        val prevPos = if (prevState != null && playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs()?.takeIf { it > 0L } else null
        val startPosition = prevPos ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: prevState?.takeIf { it.hasMediaItem }?.playWhenReady ?: true
        val cfg = currentEngineConfig(channelId = null)
        val speed = _uiState.value.singlePlayer.playbackSpeed
        openSlot0(
            request = req,
            config = SlotPlaybackConfig(
                channelId = itemId,
                isLive = false,
                isMultiView = false,
                forcedFormat = forcedFormat,
                playWhenReady = wantPlay,
                startPositionMs = startPosition,
                isVodReplay = true,
                bypassVodDiskCache = true,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtensionAudio = preferExtAudio,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
                backupDnsAttempted = backupDnsIndex > 0,
            ),
            desiredSpeed = speed,
            startWatchdog = true,
        )
        if (wantPlay) startWatchProgressTracker()
    }

    fun startJellyfinQuickConnect(rawServerUrl: String) {
        if (!_uiState.value.enabledModules.jellyfin) return
        jellyfin.startJellyfinQuickConnect(rawServerUrl)
    }
    fun cancelJellyfinQuickConnect() = jellyfin.cancelJellyfinQuickConnect()
    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) {
        if (!_uiState.value.enabledModules.jellyfin) return
        jellyfin.signInJellyfinWithPassword(rawServerUrl, username, password)
    }
    fun setJellyfinMaxBitrateBps(bitrateBps: Int) = jellyfin.setJellyfinMaxBitrateBps(bitrateBps)
    private fun cancelPendingJellyfinPlaybackPlan() = jellyfin.cancelPendingJellyfinPlaybackPlan()
    fun disconnectJellyfin() {
        if (!requireUnlockedMutation()) return
        jellyfin.disconnectJellyfin()
    }
    fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState = _uiState.value): String = jellyfin.resolveJellyfinViewName(item, st)
    fun loadJellyfinHome(forceRefresh: Boolean = false) {
        if (!_uiState.value.enabledModules.jellyfin) return
        jellyfin.loadJellyfinHome(forceRefresh)
    }
    fun selectJellyfinView(viewId: String?) = jellyfin.selectJellyfinView(viewId)
    fun updateJellyfinSearchQuery(query: String) = jellyfin.updateJellyfinSearchQuery(query)
    fun loadMoreJellyfinBrowseItems() = jellyfin.loadMoreJellyfinBrowseItems()
    fun retryActiveJellyfinView() = jellyfin.retryActiveJellyfinView()
    fun openJellyfinDetail(item: JellyfinItem) = jellyfin.openJellyfinDetail(item)
    fun selectJellyfinSeason(seasonId: String) = jellyfin.selectJellyfinSeason(seasonId)
    fun dismissJellyfinDetail() = jellyfin.dismissJellyfinDetail()

    /**
     * Item rating for the parental ceiling. Episodes often carry no rating of their own, so a blank
     * rating inherits the series rating when that series is resident in state.
     */
    private fun jellyfinParentalRating(item: JellyfinItem, state: MainUiState): String {
        if (item.officialRating.isNotBlank()) return item.officialRating.trim()
        val seriesId = item.seriesId.trim()
        if (seriesId.isEmpty()) return ""
        val candidates = sequenceOf(state.jellyfin.selectedDetailItem).filterNotNull() +
            state.jellyfin.browseItems.asSequence() +
            state.jellyfin.resumeItems.asSequence() +
            state.jellyfin.nextUpItems.asSequence() +
            state.jellyfin.latestItems.asSequence()
        return ParentalGate.effectiveItemRating(
            item.officialRating,
            candidates.firstOrNull { it.id == seriesId && it.officialRating.isNotBlank() }?.officialRating,
        )
    }

    /** Plex counterpart of [jellyfinParentalRating]: blank episode/season ratings inherit resident show/season metadata. */
    private fun plexParentalRating(item: PlexMediaItem, state: MainUiState): String {
        if (item.contentRating.isNotBlank()) return item.contentRating.trim()
        val gpKey = item.grandparentRatingKey.trim()
        val pKey = item.parentRatingKey.trim()
        if (gpKey.isEmpty() && pKey.isEmpty()) return ""
        val candidates = sequenceOf(state.plex.detailItem).filterNotNull() +
            state.plex.detailChildren.asSequence() +
            state.plex.sectionItems.asSequence() +
            state.plex.searchResults.asSequence() +
            state.plex.hubs.asSequence().flatMap { it.items.asSequence() }
        return ParentalGate.effectiveItemRating(
            item.contentRating,
            candidates.firstOrNull { candidate ->
                val rk = candidate.ratingKey.trim()
                rk.isNotEmpty() &&
                    candidate.contentRating.isNotBlank() &&
                    (rk == gpKey || rk == pKey)
            }?.contentRating,
        )
    }

    private fun iptvVodParentalRating(item: VodCatalogItem, state: MainUiState): String =
        ParentalGate.effectiveItemRating(
            item.rating,
            state.iptvVod.selectedDetail?.item
                ?.takeIf { it.id == item.id && it.rating.isNotBlank() }
                ?.rating
                ?: state.iptvVod.items.firstOrNull { it.id == item.id && it.rating.isNotBlank() }?.rating,
        )

    private fun isJellyfinEpisodeAllowed(
        episode: JellyfinItem,
        fallbackViewName: String,
        state: MainUiState = _uiState.value,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        val viewName = episode.libraryViewName.ifBlank { fallbackViewName }
        val rating = jellyfinParentalRating(episode, state)
        return ParentalGate.allowsVodCategory(viewName, effRules, contentRating = rating) &&
            ParentalGate.allowsRating(rating, effRules) &&
            ProfileController.allowsVodCategory(viewName, state.activeProfile)
    }

    private fun isPlexEpisodeAllowed(
        episode: PlexMediaItem,
        fallbackSectionTitle: String,
        state: MainUiState = _uiState.value,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        val sectionTitle = episode.librarySectionTitle.ifBlank { fallbackSectionTitle }
        val rating = plexParentalRating(episode, state)
        return ParentalGate.allowsVodCategory(sectionTitle, effRules, contentRating = rating) &&
            ParentalGate.allowsRating(rating, effRules) &&
            ProfileController.allowsVodCategory(sectionTitle, state.activeProfile)
    }

    private fun isIptvVodItemAllowed(
        item: VodCatalogItem,
        state: MainUiState = _uiState.value,
    ): Boolean {
        val effectiveCategory = resolveVodCategoryName(item, state)
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        val rating = iptvVodParentalRating(item, state)
        return ParentalGate.allowsVodCategory(effectiveCategory, effRules, contentRating = rating) &&
            ParentalGate.allowsRating(rating, effRules) &&
            ProfileController.allowsVodCategory(effectiveCategory, state.activeProfile)
    }

    fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem? = null,
        episodeQueue: List<JellyfinItem> = emptyList(),
        startOver: Boolean = false,
        forceTranscode: Boolean = false,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    ) {
        val st = _uiState.value
        val playbackOwnerProfileId = st.activeProfile.id
        val resolvedViewName = resolveJellyfinViewName(item, st)
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        val initialRating = jellyfinParentalRating(item, st)
        if (!st.enabledModules.jellyfin ||
            !st.jellyfin.isConfigured ||
            (effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodCategory(resolvedViewName, effRules) ||
            !ParentalGate.allowsRating(initialRating, effRules) ||
            !ProfileController.allowsVodCategory(resolvedViewName, st.activeProfile)
        ) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName && item.officialRating == initialRating) {
            item
        } else {
            item.copy(
                libraryViewName = resolvedViewName,
                officialRating = if (item.officialRating.isBlank()) initialRating else item.officialRating,
            )
        }
        jellyfin.jellyfinPlaybackPlanJob?.cancel()
        jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val planGen = jellyfin.jellyfinPlaybackPlanGen.incrementAndGet()
        val sessionGen = jellyfin.jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        val initialQueue = episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }.map { ep ->
            if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
        }
        val ffmpegOk = playbackEngine.supportsJellyfinFfmpegAudio()
        jellyfin.jellyfinPlaybackPlanJob = jellyfin.playbackPlanScope.launch {
            val cfg = withContext(ioDispatcher) { jellyfinSecretStore.getJellyfinConfig() }
            if (!cfg.isConfigured || jellyfin.jellyfinSessionGen.get() != sessionGen) return@launch
            var resolvedQueue = initialQueue
            var resolvedNextEpisode = nextEpisode?.let { ne ->
                if (ne.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ne.copy(libraryViewName = resolvedViewName) else ne
            }
            val planResult = withContext(ioDispatcher) {
                runSuspendCatching {
                    val caps = storePlatform.deviceCapabilities()
                    SyncRequests.run {
                        if (resolvedQueue.isEmpty() && normalizedItem.type.equals("Episode", true) && normalizedItem.seriesId.isNotBlank()) {
                            val seasonEps = runSuspendCatching {
                                client.fetchEpisodesAsync(cfg, normalizedItem.seriesId, normalizedItem.seasonId, jellyfinDeviceName()).map { ep ->
                                    if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                                }
                            }.getOrDefault(emptyList())
                            if (seasonEps.isNotEmpty()) resolvedQueue = seasonEps
                        }
                        client.fetchPlaybackPlanAsync(
                            config = cfg,
                            itemId = normalizedItem.id,
                            forceTranscode = forceTranscode,
                            deviceName = jellyfinDeviceName(),
                            deviceCapabilities = caps,
                            ffmpegAudioAvailable = ffmpegOk,
                        )
                    }
                }
            }
            val curState = _uiState.value
            val curEffRules = ParentalGate.effectiveRules(curState.parent, curState.activeProfile)
            if (jellyfin.jellyfinPlaybackPlanGen.get() != planGen ||
                jellyfin.jellyfinSessionGen.get() != sessionGen ||
                curState.activeProfile.id != playbackOwnerProfileId ||
                !curState.enabledModules.jellyfin ||
                !curState.jellyfin.isConfigured ||
                (curEffRules.restricted && curEffRules.lockReplays) ||
                !ParentalGate.allowsVodCategory(resolvedViewName, curEffRules) ||
                !ParentalGate.allowsRating(jellyfinParentalRating(normalizedItem, curState), curEffRules) ||
                !ProfileController.allowsVodCategory(resolvedViewName, curState.activeProfile)
            ) {
                return@launch
            }
            val allowedQueue = resolvedQueue.filter { ep ->
                isJellyfinEpisodeAllowed(ep, resolvedViewName, curState)
            }
            resolvedNextEpisode = resolvedNextEpisode?.takeIf { ne ->
                isJellyfinEpisodeAllowed(ne, resolvedViewName, curState)
            } ?: if (allowedQueue.isNotEmpty()) {
                val idx = allowedQueue.indexOfFirst { it.id == normalizedItem.id }
                if (idx >= 0) allowedQueue.getOrNull(idx + 1) else null
            } else {
                null
            }
            val plan = planResult.getOrElse { err ->
                if (err is CancellationException) throw err
                val safeErr = err.message?.let(PlaybackDiagnosticsClipboardFormatter::scrubEndpointsAndCredentials)
                    ?.takeIf { it.isNotBlank() }
                    ?: str(VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED)
                showToast(safeErr)
                return@launch
            }
            val useTranscode = (forceTranscode ||
                plan.playMethod == JellyfinPlayMethod.TRANSCODE ||
                (!plan.supportsDirectPlay && plan.playMethod != JellyfinPlayMethod.DIRECT_STREAM)) &&
                plan.transcodeHlsUrl != null
            val target = ActivePlaybackTarget.JellyfinItemTarget(
                item = normalizedItem,
                plan = plan,
                usingTranscode = useTranscode,
                nextEpisode = resolvedNextEpisode,
                episodeQueue = allowedQueue,
            )
            val resumePosMs = when {
                startOver -> PlaybackConstants.TIME_UNSET
                overrideStartPositionMs != PlaybackConstants.TIME_UNSET && overrideStartPositionMs > 0L ->
                    applyRewindOnResume(overrideStartPositionMs)
                item.resumePositionMs >= 5_000L && (item.durationMs <= 0L || !hasReachedWatchedThreshold(item.resumePositionMs, item.durationMs)) ->
                    applyRewindOnResume(item.resumePositionMs)
                else -> PlaybackConstants.TIME_UNSET
            }
            val castState = _uiState.value.cast
            if (castState.isConnected) {
                requestCastForTarget(target, if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs)
                return@launch
            }
            if (castState.connectionState == CastConnectionState.CONNECTING) {
                castBridge.pendingCastTarget = target
                castBridge.pendingCastStartPosMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
                return@launch
            }
            if (!isHostForeground) return@launch

            prepareLocalPlaybackTargetChange()
            activeTarget = target
            activePlaybackOwnerProfileId = playbackOwnerProfileId
            syncCaptionOffsetForActiveTarget()

            val adjacentEps = allowedQueue.map { ep ->
                val sNum = ep.seasonNumber ?: 0
                val eNum = ep.episodeNumber ?: 0
                ActiveSeriesEpisodeOption(
                    episodeId = ep.id,
                    title = if (sNum > 0 || eNum > 0) "S${sNum}E${eNum} · ${ep.name}" else ep.name,
                    seasonNumber = sNum,
                    episodeNumber = eNum,
                    isCurrent = ep.id == item.id,
                )
            }
            val epPrefix = if (item.seasonNumber != null && item.episodeNumber != null) {
                "S${item.seasonNumber}E${item.episodeNumber} · "
            } else ""
            val title = if (item.seriesName.isNotBlank()) "${item.seriesName}: $epPrefix${item.name}" else item.name
            _uiState.update { cur ->
                cur.copy(
                    guidePreviewChannelId = null,
                    canReturnToMultiView = false,
                    singlePlayer = ActivePlaybackState(
                        isSinglePlayerOpen = true,
                        title = title,
                        subtitle = cur.jellyfin.serverName.ifBlank { str(VmStringKey.JELLYFIN_LABEL) },
                        activeChannelId = item.id,
                        activeSourceId = "jellyfin",
                        isLiveStream = false,
                        isCatchupPlayback = false,
                        isReplayPlayback = false,
                        isJellyfinPlayback = true,
                        isJellyfinTranscoding = useTranscode,
                        hasNextEpisode = resolvedNextEpisode != null,
                        nextEpisodeTitle = resolvedNextEpisode?.name.orEmpty(),
                        adjacentEpisodes = adjacentEps,
                        activeEpisodeId = if (allowedQueue.isNotEmpty()) item.id else "",
                        isBuffering = true,
                        errorCode = PlaybackErrorCode.NONE,
                        playbackSpeed = 1.0f,
                        aspectMode = cur.singlePlayer.aspectMode,
                        audioGainPercent = resolveEffectiveAudioGainPercent(item.id, cur),
                    ),
                )
            }
            _subtitleCues.value = emptyList()
            storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
            startJellyfinSlotPlayback(target, preferExtAudio = false, initialStartPositionMs = resumePosMs)
        }
    }

    private fun startUpNextCountdown(expectedTarget: ActivePlaybackTarget?) {
        upNextCountdownJob?.cancel()
        val initialSec = UpNextPlaybackPolicy.COUNTDOWN_SEC
        _upNextCountdownSecFlow.value = initialSec
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = initialSec)) }
        upNextCountdownJob = parentScope.launch {
            for (sec in initialSec downTo 1) {
                if (!isHostForeground || activeTarget !== expectedTarget || !_uiState.value.singlePlayer.isSinglePlayerOpen) {
                    _upNextCountdownSecFlow.value = 0
                    _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
                    return@launch
                }
                _upNextCountdownSecFlow.value = sec
                delay(1_000L)
            }
            _upNextCountdownSecFlow.value = 0
            _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
            if (isHostForeground && activeTarget === expectedTarget && _uiState.value.singlePlayer.isSinglePlayerOpen) {
                playNextEpisode()
            }
        }
    }

    fun confirmUpNextNow() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _upNextCountdownSecFlow.value = 0
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
        playNextEpisode()
    }

    fun cancelUpNextCountdown() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _upNextCountdownSecFlow.value = 0
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
    }

    fun playNextEpisode() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _upNextCountdownSecFlow.value = 0
        _uiState.update { cur ->
            if (cur.singlePlayer.upNextCountdownSec == 0) cur
            else cur.copy(singlePlayer = cur.singlePlayer.copy(upNextCountdownSec = 0))
        }
        when (val target = activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                val st = _uiState.value
                if (!isIptvVodItemAllowed(target.item, st)) return
                val nextEp = target.nextEpisode ?: return
                val allEps = target.episodeQueue.ifEmpty {
                    st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
                }
                val idx = allEps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) allEps.getOrNull(idx + 1) else null
                openIptvVodPlayback(target.item, episode = nextEp, nextEpisode = following, episodeQueue = allEps, startOver = true)
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val st = _uiState.value
                val rawEps = target.episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }
                val allowedEps = rawEps.filter { isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                val nextEp = target.nextEpisode?.takeIf { isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                    ?: run {
                        val curIdx = allowedEps.indexOfFirst { it.id == target.item.id }
                        if (curIdx >= 0) allowedEps.getOrNull(curIdx + 1) else null
                    }
                    ?: return
                val idx = allowedEps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) allowedEps.getOrNull(idx + 1) else null
                openJellyfinPlayback(nextEp, nextEpisode = following, episodeQueue = allowedEps, startOver = true)
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val st = _uiState.value
                val rawEps = target.episodeQueue.ifEmpty { st.plex.detailChildren }
                val allowedEps = rawEps.filter { isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                val nextEp = target.nextEpisode?.takeIf { isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                    ?: run {
                        val curIdx = allowedEps.indexOfFirst { it.ratingKey == target.item.ratingKey }
                        if (curIdx >= 0) allowedEps.getOrNull(curIdx + 1) else null
                    }
                    ?: return
                val idx = allowedEps.indexOfFirst { it.ratingKey == nextEp.ratingKey }
                val following = if (idx >= 0) allowedEps.getOrNull(idx + 1) else null
                openPlexPlayback(nextEp, nextEpisode = following, episodeQueue = allowedEps, startOver = true)
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val nowEpochSec = storePlatform.currentTimeMs() / 1000L
                val nextCu = target.nextProgram ?: UpNextPlaybackPolicy.findNextCatchupProgram(
                    channelPrograms = _uiState.value.epgByChannelId[target.channel.channelId].orEmpty(),
                    current = target.program,
                    nowEpochSec = nowEpochSec,
                    isCatchupAvailable = { StreamUrlResolver.isCatchupAvailable(target.channel, it, nowEpochSec) },
                ) ?: return
                openCatchupProgram(
                    channel = target.channel,
                    program = nextCu,
                    gameId = target.gameId,
                    originTeamKey = target.originTeamKey,
                    startOver = true,
                )
            }
            else -> Unit
        }
    }

    private fun buildJellyfinPlaybackRequest(plan: JellyfinPlaybackPlan, usingTranscode: Boolean): ResolvedPlaybackRequest {
        val url = plan.effectiveStreamUrl(forceTranscode = usingTranscode)
        val headers = if (plan.authHeaderValue.isNotBlank()) mapOf("Authorization" to plan.authHeaderValue) else emptyMap()
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = plan.allowPrivateLan,
            preferredEngine = resolveChannelPreferredEngine(plan.itemId, _uiState.value),
        )
    }

    private fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget): ResolvedPlaybackRequest? {
        val cfg = jellyfinSecretStore.getJellyfinConfig()
        if (!cfg.isConfigured) return null
        val baseUrl = target.plan.effectiveStreamUrl(forceTranscode = target.usingTranscode)
        val parsed = baseUrl.toParsedHttpUrlOrNull() ?: return null
        val authHeader = target.plan.authHeaderValue.trim()
        if (authHeader.isEmpty()) return null
        val cleanUrl = parsed.newBuilder().removeAllQueryParameters("api_key").build().toString()
        val headers = mapOf("Authorization" to authHeader)
        return ResolvedPlaybackRequest(
            url = cleanUrl,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = target.plan.allowPrivateLan,
        )
    }

    private fun startJellyfinSlotPlayback(
        target: ActivePlaybackTarget.JellyfinItemTarget,
        preferExtAudio: Boolean,
        initialStartPositionMs: Long,
        resumePlayback: Boolean = true,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!isHostForeground) return
        val req = buildJellyfinPlaybackRequest(target.plan, target.usingTranscode)
        val extSubs = target.plan.externalSubtitles.map { sub ->
            ExternalSubtitleConfig(
                url = sub.deliveryUrl,
                mimeType = sub.mimeType,
                language = sub.language,
                label = sub.displayTitle,
                isDefault = sub.isDefault,
                isForced = sub.isForced,
            )
        }
        val cfg = currentEngineConfig(channelId = target.item.id)
        val fmt = if (target.usingTranscode && !target.plan.transcodeHlsUrl.isNullOrBlank()) StreamFormat.HLS else StreamFormat.AUTO
        val speed = _uiState.value.singlePlayer.playbackSpeed
        openSlot0(
            request = req,
            config = SlotPlaybackConfig(
                channelId = target.item.id,
                isLive = false,
                isMultiView = false,
                forcedFormat = fmt,
                playWhenReady = resumePlayback,
                startPositionMs = initialStartPositionMs,
                isVodReplay = false,
                bypassVodDiskCache = true,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtensionAudio = preferExtAudio,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
                externalSubtitles = extSubs,
            ),
            desiredSpeed = speed,
            startWatchdog = true,
        )
        jellyfin.loadMediaSegmentsForPlayback(target.item.id)
        val jfClient = jellyfin.client
        val sessionGen = jellyfin.jellyfinSessionGen.get()
        if (jfClient != null && target.plan.playSessionId.isNotBlank()) {
            parentScope.launch(ioDispatcher) {
                try {
                    val jfCfg = jellyfinSecretStore.getJellyfinConfig()
                    if (!jfCfg.isConfigured || jellyfin.jellyfinSessionGen.get() != sessionGen) return@launch
                    jellyfin.jellyfinReportMutex.withLock {
                        SyncRequests.run {
                            jfClient.reportPlaybackStartAsync(
                                config = jfCfg,
                                plan = target.plan,
                                positionMs = initialStartPositionMs.coerceAtLeast(0L),
                                isTranscoding = target.usingTranscode,
                                deviceName = jellyfinDeviceName(),
                            )
                        }
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                }
            }
        }
        startJellyfinProgressHeartbeat(target)
    }

    private fun startJellyfinProgressHeartbeat(target: ActivePlaybackTarget.JellyfinItemTarget) =
        jellyfin.startJellyfinProgressHeartbeat(target)

    private fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ) = jellyfin.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)

    private fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
    ) = jellyfin.reportJellyfinProgressAsync(plan, positionMs, isPaused, isTranscoding, stopped)

    // ==================== PLEX MEDIA SERVER ====================

    fun startPlexPinAuth() {
        if (!_uiState.value.enabledModules.plex) return
        plexController.startPinAuth()
    }
    fun cancelPlexAuth() = plexController.cancelAuth()
    fun loadPlexHomeUsers() {
        if (!_uiState.value.enabledModules.plex) return
        plexController.loadHomeUsers()
    }
    /**
     * User-initiated Plex Home switch. Rejected for mutation-restricted, Kids and Plex-Home-bound
     * profiles (unless switching to the bound user or the parent PIN is verified), see
     * [MainUiState.allowsPlexHomeSwitchTo]; [PlexController.switchHomeUser] re-checks under its config lock.
     */
    @Throws(Exception::class)
    suspend fun switchPlexHomeUser(userUuid: String, pin: String? = null): Boolean {
        val st = _uiState.value
        if (!st.enabledModules.plex) return false
        if (!st.allowsPlexHomeSwitchTo(userUuid)) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        return plexController.switchHomeUser(userUuid, pin)
    }
    fun switchPlexHomeUserAsync(userUuid: String, pin: String? = null) {
        val st = _uiState.value
        if (!st.enabledModules.plex) return
        if (!st.allowsPlexHomeSwitchTo(userUuid)) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        parentScope.launch { plexController.switchHomeUser(userUuid, pin) }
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
        if (!requireUnlockedMutation()) return
        plexController.disconnectPlex()
    }
    fun generateQrMatrix(url: String, sizePx: Int = 240): QrMatrix? =
        resolvedLanPlatform.generateQrMatrix(url, sizePx)

    fun racePlexEndpoints(forceRefresh: Boolean = false) {
        if (!_uiState.value.enabledModules.plex) return
        plexController.raceEndpointsAsync(forceRefresh)
    }
    fun onNetworkConnectivityChanged() {
        if (!_uiState.value.enabledModules.plex) return
        plexController.onNetworkConnectivityChanged()
    }
    suspend fun observeVisiblePlexHome() = plexController.observeVisibleHome()

    fun loadPlexHomeHubs(forceRefresh: Boolean = false) {
        if (!_uiState.value.enabledModules.plex) return
        if (!forceRefresh && _uiState.value.plex.hubs.isNotEmpty() && !plexController.plexHomeStale) return
        plexController.loadHomeHubs(forceRefresh)
    }
    fun selectPlexSection(sectionKey: String?) {
        if (!_uiState.value.enabledModules.plex) return
        plexController.selectSection(sectionKey)
    }
    fun loadPlexSectionItems(sectionKey: String, limit: Int = 60, offset: Int = 0) {
        if (!_uiState.value.enabledModules.plex) return
        plexController.loadSectionItems(sectionKey, limit, offset)
    }
    fun loadPlexChildren(ratingKey: String) {
        if (!_uiState.value.enabledModules.plex) return
        plexController.loadChildren(ratingKey)
    }
    fun openPlexItemDetail(item: PlexMediaItem) {
        if (!_uiState.value.enabledModules.plex) return
        plexController.openItemDetail(item)
    }
    fun dismissPlexDetail() = plexController.dismissDetail()
    fun searchPlex(query: String) {
        if (!_uiState.value.enabledModules.plex) return
        plexController.search(query)
    }

    private fun cancelPendingPlexDownloadResolveJobs() {
        for (job in plexDownloadResolveJobs.snapshot().values) {
            job.cancel()
        }
        plexDownloadResolveJobs.clear()
    }

    fun enqueuePlexDownload(
        item: PlexMediaItem,
        mode: PlexDownloadMode = PlexDownloadMode.ORIGINAL,
    ) {
        val st = _uiState.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        val preFlightRating = plexParentalRating(item, st).ifBlank { effRules.maxRating.orEmpty() }
        if (!st.enabledModules.plex ||
            st.plex.homeSessionLocked ||
            !OfflineDownloadPolicy.allowsEnqueue(item.librarySectionTitle, preFlightRating, st)
        ) {
            return selectSection(NavSection.SETTINGS)
        }
        val initialProfileId = st.activeProfile.id
        val initialServerMachineId = st.plex.serverMachineId.trim()
        val initialHomeUserUuid = st.plex.activeHomeUserUuid.trim()
        val initialCredGen = plexController.plexCredentialGen.get()
        val jobKey = item.ratingKey.ifBlank { item.key }
        lateinit var job: Job
        job = parentScope.launch {
            try {
                val planResult = withContext(ioDispatcher) {
                    runSuspendCatching {
                        plexController.planPlayback(
                            deviceCapabilities = storePlatform.deviceCapabilities(),
                            ffmpegAudioAvailable = playbackEngine.supportsJellyfinFfmpegAudio(),
                            item = item,
                            part = item.primaryPart,
                            modeOverride = if (mode != PlexDownloadMode.ORIGINAL) {
                                PlexPlaybackMode.CONTROLLED_TRANSCODE
                            } else {
                                PlexPlaybackMode.FORCE_DIRECT_PLAY
                            },
                            registerActiveSession = false,
                        )
                    }
                }
                val (resolvedItem, plan) = planResult.getOrElse { err ->
                    if (err is CancellationException) throw err
                    val safeErr = err.message?.let(PlaybackDiagnosticsClipboardFormatter::scrubEndpointsAndCredentials)
                        ?.takeIf { it.isNotBlank() }
                        ?: str(VmStringKey.PLEX_ERR_PLAYBACK_FAILED)
                    showToast(safeErr)
                    return@launch
                }
                val cfg = withContext(ioDispatcher) { runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig()) }
                val curState = _uiState.value
                val effectiveSection = resolvedItem.librarySectionTitle.ifBlank { item.librarySectionTitle }
                val effectiveRating = ParentalGate.effectiveItemRating(
                    resolvedItem.contentRating.ifBlank { item.contentRating },
                    plexParentalRating(resolvedItem, curState).ifBlank { plexParentalRating(item, curState) },
                )
                if (!curState.enabledModules.plex ||
                    plexController.plexCredentialGen.get() != initialCredGen ||
                    curState.plex.homeSessionLocked ||
                    curState.activeProfile.id != initialProfileId ||
                    curState.plex.serverMachineId.trim() != initialServerMachineId ||
                    !curState.plex.activeHomeUserUuid.trim().equals(initialHomeUserUuid, ignoreCase = true) ||
                    !OfflineDownloadPolicy.allowsEnqueue(effectiveSection, effectiveRating, curState)
                ) {
                    return@launch
                }
                val originalPart = resolvedItem.primaryPart
                val request = if (mode == PlexDownloadMode.ORIGINAL) {
                    val httpUrl = if (plan.apiBaseUrl.isNotBlank() && originalPart != null && originalPart.key.isNotBlank()) {
                        PlexClient.buildDirectFileUrl(plan.apiBaseUrl, originalPart.key, plan.token, download = true)
                    } else {
                        plan.fallbackUrl?.takeIf { it.isNotBlank() } ?: plan.primaryUrl
                    }
                    ResolvedPlaybackRequest(
                        url = httpUrl,
                        userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                        headers = plan.headers,
                        allowPrivateLan = plan.allowPrivateLan,
                        preferredEngine = resolveChannelPreferredEngine(resolvedItem.ratingKey, curState),
                    )
                } else {
                    null
                }
                val markersJson = runCatching { prefJson.encodeToString(resolvedItem.markers) }.getOrDefault("[]")
                val sidecarsJson = runCatching { prefJson.encodeToString(plan.externalSubtitles) }.getOrDefault("[]")
                val normalizedResolvedItem = if (resolvedItem.librarySectionTitle == effectiveSection &&
                    resolvedItem.contentRating == effectiveRating
                ) {
                    resolvedItem
                } else {
                    resolvedItem.copy(
                        librarySectionTitle = effectiveSection,
                        contentRating = effectiveRating,
                    )
                }
                vodDownloadController.enqueuePlexDownload(
                    item = normalizedResolvedItem,
                    mode = mode,
                    subtitleSidecarsJson = sidecarsJson,
                    markersJson = markersJson,
                    resolvedRequest = request,
                    serverMachineId = initialServerMachineId,
                    plexUserUuid = initialHomeUserUuid,
                    plexConfig = cfg,
                    plexBaseUrl = plan.apiBaseUrl,
                    routeTier = plan.routeTier,
                )
            } finally {
                plexDownloadResolveJobs.remove(jobKey, job)
            }
        }
        plexDownloadResolveJobs.replace(jobKey, job)?.cancel()
    }

    @Throws(Exception::class)
    suspend fun upsertPlexSmartRule(rule: PlexDownloadRuleEntity) = vodDownloadController.upsertPlexSmartRule(rule)
    @Throws(Exception::class)
    suspend fun deletePlexSmartRule(
        profileId: String = _uiState.value.activeProfile.id,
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
    ) = planPlexPlayback(
        item, nextEpisode, episodeQueue, startOver, modeOverride, overrideStartPositionMs,
        selectedAudioStreamId, selectedSubtitleStreamId, replacingSession = null,
        automaticSubtitles = automaticSubtitles,
    )

    private fun planPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem?,
        episodeQueue: List<PlexMediaItem>,
        startOver: Boolean,
        modeOverride: PlexPlaybackMode?,
        overrideStartPositionMs: Long,
        selectedAudioStreamId: Long?,
        selectedSubtitleStreamId: Long?,
        replacingSession: ActivePlaybackTarget.PlexItemTarget?,
        automaticSubtitles: Boolean = false,
        exactPosition: Long? = null,
        resumeAfterEnd: Boolean = false,
    ) {
        val st = _uiState.value
        val playbackOwnerProfileId = st.activeProfile.id
        if (!st.enabledModules.plex) return
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (st.plex.homeSessionLocked ||
            (effRules.restricted && effRules.lockReplays) ||
            !ParentalGate.allowsVodCategory(item.librarySectionTitle, effRules) ||
            !ParentalGate.allowsRating(plexParentalRating(item, st), effRules) ||
            !ProfileController.allowsVodCategory(item.librarySectionTitle, st.activeProfile)
        ) {
            selectSection(NavSection.SETTINGS)
            return
        }
        plexController.plexPlaybackPlanJob?.cancel()
        plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val planGen = plexController.plexPlaybackPlanGen.incrementAndGet()
        val sessionGen = plexController.plexSessionGen.get()
        val initialQueue = episodeQueue.ifEmpty {
            if (item.type.equals("episode", ignoreCase = true) && item.grandparentRatingKey.isNotBlank()) {
                st.plex.detailChildren
            } else {
                emptyList()
            }
        }

        val trackScope = PlexOwnership.tracks(playbackOwnerProfileId, st.plex, item)
        fun startAt(media: PlexMediaItem): Long = when {
            exactPosition != null -> exactPosition
            replacingSession != null -> overrideStartPositionMs
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs > 0L -> applyRewindOnResume(overrideStartPositionMs)
            media.viewOffsetMs >= 5_000L && (media.durationMs <= 0L ||
                !hasReachedWatchedThreshold(media.viewOffsetMs, media.durationMs)) -> applyRewindOnResume(media.viewOffsetMs)
            else -> PlaybackConstants.TIME_UNSET
        }
        val priorPart = replacingSession?.let(::selectedPlexPart)
        plexController.plexPlaybackPlanJob = plexController.playbackPlanScope.launch {
            var candidate: PlexPlaybackPlan? = null
            try {
                val planResult = withContext(ioDispatcher) {
                    runSuspendCatching {
                        plexController.planPlayback(
                            deviceCapabilities = storePlatform.deviceCapabilities(),
                            ffmpegAudioAvailable = playbackEngine.supportsJellyfinFfmpegAudio(),
                            item = item,
                            part = item.primaryPart,
                            modeOverride = modeOverride,
                            selectedAudioStreamId = selectedAudioStreamId ?: replacingSession?.plan?.selectedAudioStreamId,
                            selectedSubtitleStreamId = selectedSubtitleStreamId ?: replacingSession?.plan?.selectedSubtitleStreamId,
                            registerActiveSession = false,
                            positionForItem = { startAt(it).coerceAtLeast(0L) },
                            previousPart = priorPart,
                            savedTracks = trackScope?.let { storePlatform.getVodTrackPref(it) },
                            automaticSubtitles = automaticSubtitles,
                        ).also { candidate = it.second }
                    }
                }
                val curState = _uiState.value
                val curEffRules = ParentalGate.effectiveRules(curState.parent, curState.activeProfile)
                if (plexController.plexPlaybackPlanGen.get() != planGen ||
                    plexController.plexSessionGen.get() != sessionGen ||
                    !curState.enabledModules.plex ||
                    curState.plex.homeSessionLocked ||
                    (curEffRules.restricted && curEffRules.lockReplays) ||
                    !ParentalGate.allowsVodCategory(item.librarySectionTitle, curEffRules) ||
                    !ParentalGate.allowsRating(plexParentalRating(item, curState), curEffRules) ||
                    !ProfileController.allowsVodCategory(item.librarySectionTitle, curState.activeProfile)
                ) {
                    return@launch
                }
                val (resolvedItem, stagedPlan) = planResult.getOrElse { err ->
                    if (err is CancellationException) throw err
                    val msg = when (err) {
                        is PlexForceDirectStreamRejectedException -> str(VmStringKey.PLEX_ERR_DIRECT_STREAM_REJECTED)
                        else -> err.message?.let(PlaybackDiagnosticsClipboardFormatter::scrubEndpointsAndCredentials)
                            ?.takeIf { it.isNotBlank() }
                            ?: str(VmStringKey.PLEX_ERR_PLAYBACK_FAILED)
                    }
                    showToast(msg)
                    return@launch
                }
                val plan = stagedPlan.copy(trackScope = trackScope)
                val effectiveSection = resolvedItem.librarySectionTitle.ifBlank { item.librarySectionTitle }
                val effectiveRating = ParentalGate.effectiveItemRating(
                    resolvedItem.contentRating.ifBlank { item.contentRating },
                    plexParentalRating(resolvedItem, _uiState.value).ifBlank { plexParentalRating(item, _uiState.value) },
                )
                val latestState = _uiState.value
                val latestEffRules = ParentalGate.effectiveRules(latestState.parent, latestState.activeProfile)
                val latestEffectiveRating = ParentalGate.effectiveItemRating(effectiveRating, plexParentalRating(item, latestState))
                if (latestState.activeProfile.id != playbackOwnerProfileId ||
                    !latestState.enabledModules.plex ||
                    latestState.plex.homeSessionLocked ||
                    (latestEffRules.restricted && latestEffRules.lockReplays) ||
                    !ParentalGate.allowsVodCategory(effectiveSection, latestEffRules) ||
                    !ParentalGate.allowsRating(latestEffectiveRating, latestEffRules) ||
                    !ProfileController.allowsVodCategory(effectiveSection, latestState.activeProfile)
                ) {
                    return@launch
                }
                val allowedQueue = initialQueue.filter { ep ->
                    isPlexEpisodeAllowed(ep, effectiveSection, latestState)
                }
                val resolvedNextEpisode = nextEpisode?.takeIf { ne ->
                    isPlexEpisodeAllowed(ne, effectiveSection, latestState)
                } ?: if (allowedQueue.isNotEmpty()) {
                    val idx = allowedQueue.indexOfFirst { it.ratingKey == resolvedItem.ratingKey }
                    if (idx >= 0) allowedQueue.getOrNull(idx + 1) else null
                } else {
                    null
                }
                val targetItem = if (resolvedItem.librarySectionTitle == effectiveSection &&
                    resolvedItem.contentRating == latestEffectiveRating
                ) {
                    resolvedItem
                } else {
                    resolvedItem.copy(
                        librarySectionTitle = effectiveSection,
                        contentRating = latestEffectiveRating,
                    )
                }
                val target = ActivePlaybackTarget.PlexItemTarget(
                    item = targetItem,
                    plan = plan,
                    nextEpisode = resolvedNextEpisode,
                    episodeQueue = allowedQueue,
                )
                // Planning may take time. Sample the current playback clock and pause state at handoff.
                val handoff = if (replacingSession != null) {
                    if (!isHostForeground || latestState.cast.isConnectingOrConnected) return@launch
                    PlexTrackHandoff.capture(
                        previous = replacingSession,
                        current = activeTarget,
                        player = latestState.singlePlayer,
                        currentPositionMs = if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs()?.let(::playerTitlePosition) else null,
                        originalPositionMs = overrideStartPositionMs,
                    ) ?: return@launch
                } else null
                val incomplete = !plan.isOffline && plan.partSpan == null && (resolvedItem.primaryMedia?.parts?.size ?: 0) > 1
                val resumePosMs = exactPosition ?: handoff?.positionMs ?:
                    if (incomplete) PlaybackConstants.TIME_UNSET else startAt(resolvedItem)
                if (plan.partSpan?.contains(resumePosMs.coerceAtLeast(0L)) == false) return@launch
                val paused = !resumeAfterEnd && handoff?.paused == true
                val castState = _uiState.value.cast
                if (castState.isConnected) {
                    candidate = null
                    requestCastForTarget(target, if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs)
                    return@launch
                }
                if (castState.connectionState == CastConnectionState.CONNECTING) {
                    candidate = null
                    castBridge.pendingCastTarget = target
                    castBridge.pendingCastStartPosMs = if (resumePosMs == PlaybackConstants.TIME_UNSET) 0L else resumePosMs
                    return@launch
                }
                if (!isHostForeground) return@launch

                prepareLocalPlaybackTargetChange()
                val audioPick = selectedAudioStreamId?.let { plan.selectedAudioStreamId }
                val subtitlePick = selectedSubtitleStreamId?.let { plan.selectedSubtitleStreamId }
                plexController.settlePlayback(plan, true, audioPick, subtitlePick)
                candidate = null
                activeTarget = target
                activePlaybackOwnerProfileId = playbackOwnerProfileId
                activePlexSessionId = plan.sessionIdentifier
                if (replacingSession == null) plexEndRetryUsed = false
                interruptedPosition = null
                syncCaptionOffsetForActiveTarget()

                val adjacentEps = allowedQueue.map { ep ->
                    val sNum = ep.parentIndex ?: 0
                    val eNum = ep.index ?: 0
                    ActiveSeriesEpisodeOption(
                        episodeId = ep.ratingKey,
                        title = if (sNum > 0 || eNum > 0) "S${sNum}E${eNum} · ${ep.title}" else ep.title,
                        seasonNumber = sNum,
                        episodeNumber = eNum,
                        isCurrent = ep.ratingKey == resolvedItem.ratingKey,
                    )
                }

                val epPrefix = if (resolvedItem.parentIndex != null && resolvedItem.index != null) {
                    "S${resolvedItem.parentIndex}E${resolvedItem.index} · "
                } else ""
                val title = if (resolvedItem.grandparentTitle.isNotBlank()) {
                    "${resolvedItem.grandparentTitle}: $epPrefix${resolvedItem.title}"
                } else {
                    resolvedItem.title
                }
                val playMethodLabel = when {
                    plan.isOffline -> "OFFLINE"
                    plan.isDirectPlay -> "DIRECT_PLAY"
                    plan.isDirectStream -> "DIRECT_STREAM"
                    else -> "TRANSCODE"
                }
                val videoDecisionLabel = when {
                    plan.isOffline || plan.isDirectPlay || plan.isDirectStream -> "copy"
                    else -> "transcode"
                }
                val segments = plexController.markersToMediaSegments(resolvedItem.markers, resolvedItem.ratingKey)
                _uiState.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = title,
                            subtitle = cur.plex.serverName.ifBlank { str(VmStringKey.PLEX_LABEL) },
                            activeChannelId = resolvedItem.ratingKey,
                            activeSourceId = "plex",
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isPlexPlayback = true,
                            activePlexPlayMethod = playMethodLabel,
                            activePlexRouteTier = plan.routeTier.name,
                            activePlexAudioDecision = if (plan.isDirectPlay) "direct" else if (plan.isDirectStream) "direct_stream" else "transcode",
                            activePlexVideoDecision = videoDecisionLabel,
                            isOfflinePlayback = plan.isOffline,
                            activeMediaSegments = segments,
                            hasNextEpisode = resolvedNextEpisode != null,
                            nextEpisodeTitle = resolvedNextEpisode?.title.orEmpty(),
                            adjacentEpisodes = adjacentEps,
                            activeEpisodeId = if (initialQueue.isNotEmpty()) resolvedItem.ratingKey else "",
                            isBuffering = true,
                            errorCode = PlaybackErrorCode.NONE,
                            isPaused = paused,
                            playbackSpeed = handoff?.speed ?: 1.0f,
                            videoDecoderOverride = handoff?.decoder,
                            aspectMode = cur.singlePlayer.aspectMode,
                            audioGainPercent = resolveEffectiveAudioGainPercent(resolvedItem.ratingKey, cur),
                        ),
                    )
                }
                _subtitleCues.value = emptyList()
                storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
                startPlexSlotPlayback(
                    target, preferExtAudio = handoff?.decoder == VideoDecoderMode.SOFTWARE,
                    initialStartPositionMs = plan.partSpan?.localTime(resumePosMs) ?: resumePosMs,
                    resumePlayback = !paused,
                )
                if (trackScope != null && (audioPick != null || subtitlePick != null || automaticSubtitles)) {
                    val streams = selectedPlexPart(target)?.streams.orEmpty()
                    parentScope.launch(ioDispatcher) {
                        streams.firstOrNull { it.isAudio && it.id == audioPick }?.let {
                            storePlatform.saveVodAudioPref(trackScope, PlexTrackMatcher.descriptor(it))
                        }
                        when {
                            automaticSubtitles -> storePlatform.resetVodSubtitlePref(trackScope)
                            subtitlePick == 0L -> storePlatform.saveVodSubtitlePref(trackScope, null)
                            subtitlePick != null -> streams.firstOrNull { it.isSubtitle && it.id == subtitlePick }?.let {
                                storePlatform.saveVodSubtitlePref(trackScope, PlexTrackMatcher.descriptor(it))
                            }
                        }
                    }
                }
            } finally {
                candidate?.let { plexController.settlePlayback(it, false, null, null) }
            }
        }
    }

    private fun toLocalOrRemoteUri(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() ||
            trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("file://", ignoreCase = true)
        ) {
            return trimmed
        }
        val cleanPath = trimmed.replace('\\', '/')
        return if (cleanPath.startsWith("/")) "file://$cleanPath" else "file:///$cleanPath"
    }

    private fun toExternalSubtitleConfigs(subs: List<PlexExternalSubtitle>): List<ExternalSubtitleConfig> =
        subs.mapNotNull { sub ->
            val resolvedUrl = toLocalOrRemoteUri(sub.url)
            if (resolvedUrl.isEmpty()) return@mapNotNull null
            val mimeType = when (sub.codec.trim().lowercase()) {
                "vtt", "webvtt" -> "text/vtt"
                "ass", "ssa" -> "text/x-ssa"
                "pgs", "hdmv_pgs_subtitle" -> "application/pgs"
                "dvd_subtitle", "vobsub" -> "application/vobsub"
                else -> "application/x-subrip"
            }
            ExternalSubtitleConfig(
                url = resolvedUrl,
                mimeType = mimeType,
                language = sub.languageCode.ifBlank { sub.language },
                label = sub.displayTitle,
                isDefault = sub.isDefault,
                isForced = sub.isForced,
                isHearingImpaired = sub.isHearingImpaired,
                streamId = sub.streamId,
            )
        }

    internal fun buildPlexPlaybackRequest(plan: PlexPlaybackPlan, ratingKey: String): ResolvedPlaybackRequest {
        val smbUri = plan.smbPath?.trim()?.takeIf { it.isNotEmpty() && !plan.isOffline }
        val httpFallbackUrl = if (smbUri != null) {
            resolvePlexHttpFallbackUrl(plan)
        } else {
            null
        }
        val rawUrl = smbUri ?: plan.primaryUrl
        val url = if (plan.isOffline) toLocalOrRemoteUri(rawUrl) else rawUrl
        val effectiveHeaders = buildMap {
            putAll(plan.headers)
            if (smbUri != null && httpFallbackUrl != null) {
                put(DialbirdStoreKeys.PLEX_SMB_FALLBACK_URL_HEADER, httpFallbackUrl)
            } else {
                remove(DialbirdStoreKeys.PLEX_SMB_FALLBACK_URL_HEADER)
            }
        }
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = effectiveHeaders,
            allowPrivateLan = plan.allowPrivateLan,
            preferredEngine = resolveChannelPreferredEngine(ratingKey, _uiState.value),
        )
    }

    private fun resolvePlexHttpFallbackUrl(plan: PlexPlaybackPlan): String? =
        plan.fallbackUrl?.trim()?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: plan.primaryUrl.trim().takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }

    private fun parsePlexSmbShareAndPath(smbUri: String): Pair<String, String>? {
        val trimmed = smbUri.trim()
        if (!trimmed.startsWith("plexsmb://", ignoreCase = true)) return null
        val rest = trimmed.substring("plexsmb://".length).trimStart('/')
        val slashIdx = rest.indexOf('/')
        if (slashIdx <= 0 || slashIdx >= rest.lastIndex) return null
        val share = rest.substring(0, slashIdx).trim()
        val relPath = rest.substring(slashIdx + 1).trimStart('/')
        if (share.isEmpty() || relPath.isEmpty()) return null
        return share to relPath
    }

    private fun resolveLanHostFromBaseUrl(baseUrl: String): String? {
        val parsedHost = baseUrl.trim().toParsedHttpUrlOrNull()?.host.orEmpty()
        if (parsedHost.isEmpty()) return null
        val plexDirectIp = LanHostAddressPolicy.parsePlexDirectIpBytes(parsedHost)
        val candidate = if (plexDirectIp != null && plexDirectIp.size == 4) {
            plexDirectIp.joinToString(".") { (it.toInt() and 0xFF).toString() }
        } else {
            parsedHost
        }
        return candidate.takeIf { LanHostAddressPolicy.isAllowedLanHostString(it) }
    }

    /**
     * Resolves structured Plex SMB + HTTP fallback metadata strictly off the main thread on
     * [ioDispatcher]. When [probeSmbIfNeeded] is enabled, probes SMB reachability with a short
     * bounded timeout and fails over gracefully to the direct HTTP fallback URL on miss/timeout.
     */
    internal suspend fun resolvePlexSmbPlaybackMetadata(
        plan: PlexPlaybackPlan,
        ratingKey: String,
        probeSmbIfNeeded: Boolean = false,
        configOverride: PlexConfig? = null,
        smbProbeOverride: (suspend (PlexConfig, String, String, String) -> Boolean)? = null,
    ): PlexSmbPlaybackMetadata = withContext(ioDispatcher) {
        val cfg = configOverride ?: runCatching { plexSecretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        val rawSmbUri = plan.smbPath?.trim()?.takeIf { it.isNotEmpty() && !plan.isOffline }
        val httpFallbackUrl = resolvePlexHttpFallbackUrl(plan)
        val parsedSmb = rawSmbUri?.let(::parsePlexSmbShareAndPath)
        val smbShare = parsedSmb?.first
        val smbRelPath = parsedSmb?.second
        val smbHost = cfg.smbHostOverride.trim().takeIf {
            it.isNotEmpty() && LanHostAddressPolicy.isAllowedLanHostString(it)
        } ?: resolveLanHostFromBaseUrl(plan.apiBaseUrl)

        var useSmb = rawSmbUri != null && smbShare != null && smbRelPath != null
        if (useSmb && probeSmbIfNeeded) {
            val canProbe = cfg.allowSmbDirectPath && !smbHost.isNullOrBlank()
            val probeOk = if (canProbe) {
                withTimeoutOrNull(PlexEndpointRacer.SMB_PROBE_TIMEOUT_MS) {
                    try {
                        val probeFn = smbProbeOverride ?: resolvedPlexPlatform::probeSmbShare
                        probeFn(cfg, smbHost!!, smbShare!!, smbRelPath!!)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        false
                    }
                } == true
            } else {
                false
            }
            if (!probeOk && httpFallbackUrl != null) {
                useSmb = false
            }
        } else if (useSmb && rawSmbUri != null && (smbShare == null || smbRelPath == null) && httpFallbackUrl != null) {
            useSmb = false
        }

        val effectivePlan = if (useSmb || rawSmbUri == null || httpFallbackUrl == null) {
            plan
        } else {
            plan.copy(
                routeTier = if (plan.routeTier == PlexRouteTier.LAN_SMB) PlexRouteTier.LAN_HTTP else plan.routeTier,
                primaryUrl = httpFallbackUrl,
                fallbackUrl = null,
                smbPath = null,
            )
        }
        val req = buildPlexPlaybackRequest(effectivePlan, ratingKey)
        PlexSmbPlaybackMetadata(
            serverBaseUrl = plan.apiBaseUrl,
            httpFallbackUrl = httpFallbackUrl,
            smbUri = if (useSmb) rawSmbUri else null,
            smbHost = if (useSmb) smbHost else null,
            smbShare = if (useSmb) smbShare else null,
            smbRelativePath = if (useSmb) smbRelPath else null,
            smbUsername = cfg.smbUsername,
            smbDomain = cfg.smbDomain,
            hasSmbPassword = cfg.smbPassword.isNotEmpty(),
            usesSmb = useSmb,
            request = req,
        )
    }

    private fun startPlexSlotPlayback(
        target: ActivePlaybackTarget.PlexItemTarget,
        preferExtAudio: Boolean,
        initialStartPositionMs: Long,
        resumePlayback: Boolean = true,
        preserveTrackOverrides: Boolean = false,
    ) {
        if (!isHostForeground) return
        val req = buildPlexPlaybackRequest(target.plan, target.item.ratingKey)
        val extSubs = if (target.plan.clientSubtitlesDisabled) emptyList()
            else toExternalSubtitleConfigs(target.plan.externalSubtitles)
        val cfg = currentEngineConfig(channelId = target.item.ratingKey)
        val fmt = if (target.plan.isDirectStream || target.plan.isTranscode) StreamFormat.HLS else StreamFormat.AUTO
        val speed = _uiState.value.singlePlayer.playbackSpeed
        openSlot0(
            request = req,
            config = SlotPlaybackConfig(
                channelId = target.item.ratingKey,
                isLive = false,
                isMultiView = false,
                forcedFormat = fmt,
                playWhenReady = resumePlayback,
                startPositionMs = initialStartPositionMs,
                isVodReplay = false,
                bypassVodDiskCache = true,
                preserveTrackOverrides = preserveTrackOverrides,
                preferExtensionAudio = preferExtAudio,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
                externalSubtitles = extSubs,
                subtitlesDisabled = target.plan.clientSubtitlesDisabled,
            ),
            desiredSpeed = speed,
            startWatchdog = !target.plan.isOffline,
        )
        val span = target.plan.partSpan
        val durationFallback = span?.totalMs ?: plexReportDuration(target, null)
        plexController.reportTimelineTransition(
            item = target.item,
            sessionIdentifier = target.plan.sessionIdentifier,
            state = if (resumePlayback) "playing" else "paused",
            positionMs = span?.titleTime(initialStartPositionMs) ?: initialStartPositionMs.coerceAtLeast(0L),
            durationMs = durationFallback,
            forceOffline = target.plan.isOffline,
        )
        plexController.startTimelineHeartbeat(
            item = target.item,
            part = target.item.primaryPart,
            positionMsProvider = {
                val local = if (playbackEngine.hasSlot(0)) (slot0Handle().currentPositionMs() ?: 0L).coerceAtLeast(0L) else 0L
                span?.titleTime(local) ?: local
            },
            durationMsProvider = {
                plexReportDuration(target, if (playbackEngine.hasSlot(0)) slot0Handle().durationMs() else null)
            },
            pausedProvider = { _uiState.value.singlePlayer.isPaused },
            sessionIdentifier = target.plan.sessionIdentifier,
        )
    }

    private fun plexReportDuration(target: ActivePlaybackTarget.PlexItemTarget, local: Long?): Long {
        target.plan.partSpan?.let { return it.totalMs }
        // Unknown file boundaries must not turn a partial file into a completed movie.
        if (!target.plan.isOffline && (target.item.primaryMedia?.parts?.size ?: 0) > 1) return 0L
        return maxOf(local ?: 0L, target.item.primaryPart?.durationMs ?: 0L, target.item.durationMs)
    }

    private fun reportPlexTimelineTransition(
        target: ActivePlaybackTarget.PlexItemTarget,
        state: String,
        overridePositionMs: Long? = null,
    ) {
        val posMs = overridePositionMs
            ?: if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() ?: 0L else 0L
        val durMs = (if (playbackEngine.hasSlot(0)) slot0Handle().durationMs() else null)
            ?.takeIf { it > 0L }
            ?: target.item.primaryPart?.durationMs?.takeIf { it > 0L }
            ?: target.item.durationMs
        plexController.reportTimelineTransition(
            item = target.item,
            sessionIdentifier = target.plan.sessionIdentifier,
            state = state,
            positionMs = target.plan.partSpan?.titleTime(posMs) ?: posMs.coerceAtLeast(0L),
            durationMs = plexReportDuration(target, durMs),
            forceOffline = target.plan.isOffline,
        )
    }

    private fun stopActivePlexSessionIfNeeded(
        target: ActivePlaybackTarget? = activeTarget,
        posMs: Long? = null,
    ) {
        plexController.stopTimelineHeartbeat()
        val plexTarget = target as? ActivePlaybackTarget.PlexItemTarget ?: return
        if (activePlexSessionId == null) return
        activePlexSessionId = null
        val finalPosMs = (posMs ?: if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() ?: 0L else 0L).coerceAtLeast(0L)
        val durMs = (if (playbackEngine.hasSlot(0)) slot0Handle().durationMs() else null)
            ?.takeIf { it > 0L }
            ?: plexTarget.item.primaryPart?.durationMs?.takeIf { it > 0L }
            ?: plexTarget.item.durationMs
        plexController.reportTimelineTransition(
            item = plexTarget.item,
            sessionIdentifier = plexTarget.plan.sessionIdentifier,
            state = "stopped",
            positionMs = plexTarget.plan.partSpan?.titleTime(finalPosMs) ?: finalPosMs,
            durationMs = plexReportDuration(plexTarget, durMs),
            forceOffline = plexTarget.plan.isOffline,
        )
    }

    // ==================== HOUSEHOLD PROFILES & KIDS MODE ====================

    fun openProfilePicker() {
        profileController.openProfilePicker()
        if (_uiState.value.isProfilePickerVisible) stopGuidePreview()
    }
    fun dismissProfilePicker() {
        profileController.dismissProfilePicker()
        maybeResumeAfterProfilePicker()
    }

    /**
     * [pinInput]: Kids-exit (parent/admin) PIN when leaving Kids Mode, else the target's PIN.
     * [targetPinInput]: D-19 second step, the target profile's own PIN while leaving Kids Mode.
     */
    suspend fun switchProfile(profileId: String, pinInput: String? = null, targetPinInput: String? = null): Boolean {
        val ok = profileController.switchProfile(profileId, pinInput, targetPinInput)
        withContext(mainImmediate) { maybeResumeAfterProfilePicker() }
        return ok
    }

    fun switchProfileAsync(profileId: String, pinInput: String? = null, targetPinInput: String? = null) {
        parentScope.launch { switchProfile(profileId, pinInput, targetPinInput) }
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
    /** D-19 step 1: verifies the Kids-exit (parent/admin) PIN without switching profiles. */
    suspend fun verifyKidsExitPin(pinInput: String?): Boolean = profileController.verifyKidsExitPin(pinInput)
    suspend fun pinLockoutRemainingSeconds(gate: ProfileController.PinGate): Int? =
        profileController.pinLockoutRemainingSeconds(gate)
    fun lockKidsSettings() = profileController.lockKidsSettings()

    // ==================== MANUAL ARCHIVE CATCH-UP & DIAGNOSTICS ====================

    fun playManualCatchup(
        channel: ChannelEntity,
        startEpochSec: Long,
        durationMinutes: Int = 120,
    ) {
        val st = _uiState.value
        val source = st.sources.firstOrNull { it.enabled && it.id == channel.sourceId }
            ?: return showToast(str(VmStringKey.ERR_SOURCE_DISABLED))
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(rawChannel) ||
            !allowsChannelWithPrefs(channel) ||
            (st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays)
        ) {
            return selectSection(NavSection.SETTINGS)
        }
        if (!rawChannel.hasCatchup) {
            showToast(str(VmStringKey.ERR_CATCHUP_UNAVAILABLE_ON, resolveDisplayChannelTitle(rawChannel, st)))
            return
        }
        val nowSec = storePlatform.currentTimeMs() / 1000L
        val clampedDuration = durationMinutes.coerceIn(1, 720)
        val clampedStart = startEpochSec.coerceIn(1L, (nowSec - 60L).coerceAtLeast(1L))
        val secrets = withPlaybackSecrets(rawChannel.sourceId, preparingSinglePlayer = false) { it } ?: return
        val probeReq = StreamUrlResolver.resolveManualArchivePlayback(
            channel = rawChannel,
            source = source,
            secrets = secrets,
            startEpochSec = clampedStart,
            durationMinutes = clampedDuration,
            globalDefaultUserAgent = st.defaultUserAgent,
            nowEpochSec = nowSec,
            useBackupDns = false,
            catchupOffsetMinutes = st.sourceCatchupOffsets[rawChannel.sourceId] ?: 0,
        )
        if (probeReq == null) {
            showToast(str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE))
            return
        }

        val endSec = (clampedStart + clampedDuration.toLong() * 60L).coerceAtMost(nowSec).coerceAtLeast(clampedStart + 60L)
        val displayTitle = resolveDisplayChannelTitle(rawChannel, st)
        val syntheticProgram = EpgProgramEntity(
            id = 0L,
            sourceId = rawChannel.sourceId,
            tvgIdLower = "__manual_archive__",
            startEpochSec = clampedStart,
            endEpochSec = endSec,
            title = "Archive · $displayTitle",
            subtitle = "Manual Catch-Up",
            category = "Manual Archive",
        )
        val catchupTarget = ActivePlaybackTarget.CatchupProgram(
            channel = rawChannel,
            program = syntheticProgram,
            gameId = null,
            originTeamKey = null,
            isManualArchive = true,
            manualStartEpochSec = clampedStart,
            manualDurationMinutes = clampedDuration,
        )

        if (st.cast.isConnected) {
            requestCastForTarget(target = catchupTarget, startPositionMs = 0L)
            return
        }
        if (st.cast.connectionState == CastConnectionState.CONNECTING) {
            castBridge.pendingCastTarget = catchupTarget
            castBridge.pendingCastStartPosMs = 0L
            return
        }

        val playbackOwnerProfileId = _uiState.value.activeProfile.id
        prepareLocalPlaybackTargetChange()
        activeTarget = catchupTarget
        activePlaybackOwnerProfileId = playbackOwnerProfileId
        syncCaptionOffsetForActiveTarget()

        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = rawChannel.channelId,
                lastReturnedProgramStartSec = clampedStart,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = syntheticProgram.title,
                    subtitle = str(VmStringKey.PLAYER_CATCHUP_SUBTITLE, displayTitle),
                    activeChannelId = rawChannel.channelId,
                    activeSourceId = rawChannel.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = true,
                    isReplayPlayback = false,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    audioGainPercent = resolveEffectiveAudioGainPercent(rawChannel.channelId, cur),
                    currentProgramTitle = syntheticProgram.title,
                    currentProgramStartSec = clampedStart,
                    currentProgramEndSec = endSec,
                ),
            )
        }
        _subtitleCues.value = emptyList()
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        startCatchupPlayback(
            channel = rawChannel,
            program = syntheticProgram,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            initialStartPositionMs = PlaybackConstants.TIME_UNSET,
        )
    }

    fun runCatchupDiagnostics(channel: ChannelEntity) = uxPersonalization.runCatchupDiagnostics(channel)
    fun dismissCatchupDiagnostics() = uxPersonalization.dismissCatchupDiagnostics()

    // ==================== AUDIO BOOST & ENGINE PREFERENCE ====================

    fun setAudioGainPercent(percent: Int, channelId: String? = null) {
        val clamped = PlaybackConstants.clampAudioGainPercent(percent)
        if (channelId != null) {
            if (!allowsChannelIdWithPrefs(channelId)) return
            updateChannelPrefAsync(channelId) { it.copy(audioGainPercent = clamped) }
            val st = _uiState.value
            val activeSlot0 = (st.singlePlayer.isSinglePlayerOpen && st.singlePlayer.activeChannelId == channelId) ||
                (!st.singlePlayer.isSinglePlayerOpen && st.guidePreviewChannelId == channelId)
            if (activeSlot0) {
                val effective = if (clamped != PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) clamped else st.audioGainPercent
                _uiState.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(audioGainPercent = effective))
                }
                if (playbackEngine.hasSlot(0)) {
                    slot0Handle().setAudioGainPercent(effective)
                }
            }
            return
        }

        prefs.edit { putInt("audio_gain_percent", clamped) }
        val activeChannelId = _uiState.value.singlePlayer.activeChannelId
        _uiState.update { cur ->
            val updated = cur.copy(audioGainPercent = clamped)
            val effective = resolveEffectiveAudioGainPercent(activeChannelId, updated)
            updated.copy(
                singlePlayer = updated.singlePlayer.copy(audioGainPercent = effective),
            )
        }
        if (playbackEngine.hasSlot(0)) {
            val effective = resolveEffectiveAudioGainPercent(activeChannelId, _uiState.value)
            slot0Handle().setAudioGainPercent(effective)
        }
    }

    fun setPlaybackEnginePreference(pref: PlaybackEnginePreference, channelId: String? = null) {
        if (channelId != null) {
            if (!allowsChannelIdWithPrefs(channelId)) return
            updateChannelPrefAsync(channelId) { it.copy(preferredEngine = pref.name) }
            return
        }
        prefs.edit { putString("playback_engine_preference", pref.name) }
        _uiState.update { it.copy(playbackEnginePreference = pref) }
    }

    // ==================== JELLYFIN MEDIA SEGMENTS ====================

    fun activeSkipSegment(positionMs: Long): JellyfinMediaSegment? =
        jellyfin.activeSkipSegment(positionMs)

    fun skipActiveMediaSegment() {
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.isLiveStream || !playbackEngine.hasSlot(0)) return
        val handle = slot0Handle()
        val posMs = handle.currentPositionMs() ?: 0L
        val segment = jellyfin.activeSkipSegment(posMs) ?: return
        val targetMs = segment.endMs.coerceAtLeast(posMs)
        handle.seekTo(targetMs)
    }

    // ==================== OFFLINE VOD DOWNLOADS ====================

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

    fun enqueueIptvVodDownload(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
    ): String {
        val st = _uiState.value
        if (!st.enabledModules.iptvVod || !st.iptvVodEnabled) return ""
        val effectiveCategory = resolveVodCategoryName(item, st)
        val effectiveRating = iptvVodParentalRating(item, st)
        if (!OfflineDownloadPolicy.allowsEnqueue(effectiveCategory, effectiveRating, st)) {
            showToast(str(VmStringKey.ERR_VOD_DOWNLOADS_PARENTAL))
            return ""
        }
        val normalizedItem = if (item.categoryName == effectiveCategory && item.rating == effectiveRating) {
            item
        } else {
            item.copy(categoryName = effectiveCategory, rating = effectiveRating)
        }
        val req = iptvVodRequest(normalizedItem, episode)
        return vodDownloadController.enqueueIptvVodDownload(normalizedItem, episode, req)
    }

    fun enqueueJellyfinDownload(item: JellyfinItem) {
        val st = _uiState.value
        val resolvedViewName = resolveJellyfinViewName(item, st)
        val initialRating = jellyfinParentalRating(item, st)
        if (!st.enabledModules.jellyfin ||
            !st.jellyfin.isConfigured ||
            !OfflineDownloadPolicy.allowsEnqueue(resolvedViewName, initialRating, st)
        ) {
            return selectSection(NavSection.SETTINGS)
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName && item.officialRating == initialRating) {
            item
        } else {
            item.copy(
                libraryViewName = resolvedViewName,
                officialRating = if (item.officialRating.isBlank()) initialRating else item.officialRating,
            )
        }
        val initialProfileId = st.activeProfile.id
        val initialSession = jellyfin.jellyfinSessionGen.get()
        val initialServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(st.jellyfin.serverUrl)
        val initialUser = st.jellyfin.userId.trim()
        val client = getOrCreateJellyfinClient()
        parentScope.launch {
            val resolved = withContext(ioDispatcher) {
                runSuspendCatching {
                    val cfg = jellyfinSecretStore.getJellyfinConfig()
                    if (!cfg.isConfigured || jellyfin.jellyfinSessionGen.get() != initialSession ||
                        OfflineDownloadMetadataCodec.canonicalizeServerUrl(cfg.serverUrl) != initialServer ||
                        !cfg.userId.trim().equals(initialUser, ignoreCase = true)
                    ) return@runSuspendCatching null
                    val plan = SyncRequests.run {
                        client.fetchPlaybackPlanAsync(
                            config = cfg,
                            itemId = normalizedItem.id,
                            forceTranscode = false,
                            deviceName = jellyfinDeviceName(),
                            deviceCapabilities = storePlatform.deviceCapabilities(),
                            ffmpegAudioAvailable = playbackEngine.supportsJellyfinFfmpegAudio(),
                        )
                    }
                    val headers = if (plan.authHeaderValue.isNotBlank()) {
                        mapOf("Authorization" to plan.authHeaderValue)
                    } else {
                        emptyMap()
                    }
                    Triple(plan.directPlayUrl, headers, plan.allowPrivateLan)
                }.getOrNull()
            }
            if (resolved == null || resolved.first.isBlank()) {
                showToast(str(VmStringKey.JELLYFIN_ERR_PLAYBACK_FAILED))
                return@launch
            }
            val curState = _uiState.value
            val curEffRules = ParentalGate.effectiveRules(curState.parent, curState.activeProfile)
            val curViewName = resolveJellyfinViewName(normalizedItem, curState)
            val curRating = jellyfinParentalRating(normalizedItem, curState)
            if (jellyfin.jellyfinSessionGen.get() != initialSession ||
                OfflineDownloadMetadataCodec.canonicalizeServerUrl(curState.jellyfin.serverUrl) != initialServer ||
                !curState.jellyfin.userId.trim().equals(initialUser, ignoreCase = true) ||
                !curState.enabledModules.jellyfin ||
                !curState.jellyfin.isConfigured ||
                curState.activeProfile.id != initialProfileId ||
                (curEffRules.restricted && curEffRules.lockReplays) ||
                !ParentalGate.allowsVodCategory(curViewName, curEffRules) ||
                !ParentalGate.allowsRating(curRating, curEffRules) ||
                !ProfileController.allowsVodCategory(curViewName, curState.activeProfile)
            ) {
                return@launch
            }
            val posterUrl = if (curState.jellyfin.serverUrl.isNotBlank()) {
                JellyfinClient.buildItemImageUrl(
                    serverUrl = curState.jellyfin.serverUrl,
                    itemId = normalizedItem.primaryImageItemId.ifBlank { normalizedItem.id },
                    imageType = normalizedItem.primaryImageType.ifBlank { "Primary" },
                    tag = normalizedItem.primaryImageTag,
                )
            } else {
                ""
            }
            val itemForEnqueue = if (normalizedItem.libraryViewName == curViewName && normalizedItem.officialRating == curRating) {
                normalizedItem
            } else {
                normalizedItem.copy(libraryViewName = curViewName, officialRating = curRating)
            }
            vodDownloadController.enqueueJellyfinDownload(
                item = itemForEnqueue,
                streamUrl = resolved.first,
                authHeaders = resolved.second,
                allowPrivateLan = resolved.third,
                posterUrl = posterUrl,
            )
        }
    }

    fun enqueueJellyfinDownload(
        item: JellyfinItem,
        streamUrl: String,
        authHeaders: Map<String, String> = emptyMap(),
        allowPrivateLan: Boolean = false,
        posterUrl: String = "",
        containerExt: String = "mp4",
    ): String {
        val st = _uiState.value
        if (!st.enabledModules.jellyfin) return ""
        val resolvedViewName = resolveJellyfinViewName(item, st)
        val resolvedRating = jellyfinParentalRating(item, st)
        val normalizedItem = if (item.libraryViewName == resolvedViewName && item.officialRating == resolvedRating) {
            item
        } else {
            item.copy(libraryViewName = resolvedViewName, officialRating = resolvedRating)
        }
        return vodDownloadController.enqueueJellyfinDownload(
            item = normalizedItem,
            streamUrl = streamUrl,
            authHeaders = authHeaders,
            allowPrivateLan = allowPrivateLan,
            posterUrl = posterUrl,
            containerExt = containerExt,
        )
    }

    fun pauseVodDownload(downloadId: String) = vodDownloadController.pauseVodDownload(downloadId)
    fun resumeVodDownload(downloadId: String) = vodDownloadController.resumeVodDownload(downloadId)
    fun deleteVodDownload(downloadId: String) = vodDownloadController.deleteVodDownload(downloadId)
    fun cancelSmartSyncDownloadsForServiceTimeout() = vodDownloadController.cancelSmartSyncForServiceTimeout()
    fun playOfflineDownload(downloadId: String) = vodDownloadController.playOfflineDownload(downloadId)

    private fun openOfflineDownloadInPlayer(
        download: VodDownloadEntity,
        startOver: Boolean = false,
        preferExtAudio: Boolean = false,
        playWhenReady: Boolean = true,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
        preserveDecoderOverride: VideoDecoderMode? = null,
    ) {
        val st = _uiState.value
        if (!canAccessOfflineDownload(download, st)) {
            showToast(str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
            return selectSection(NavSection.SETTINGS)
        }
        val cleanPath = download.localPath.replace('\\', '/')
        val fileUrl = when {
            cleanPath.startsWith("file://", ignoreCase = true) -> cleanPath
            cleanPath.startsWith("/") -> "file://$cleanPath"
            else -> "file:///$cleanPath"
        }
        val progressKey = PlaybackProgressEntity.buildKey("offline_vod", download.downloadId)
        val resumePosMs = when {
            startOver -> PlaybackConstants.TIME_UNSET
            overrideStartPositionMs != PlaybackConstants.TIME_UNSET -> overrideStartPositionMs
            else -> resolveResumablePositionMs(progressKey)
        }

        prepareLocalPlaybackTargetChange()
        activeTarget = null
        activePlaybackOwnerProfileId = download.profileId
        activeOfflineDownload = download
        syncCaptionOffsetForActiveTarget()

        val isPlexOffline = download.sourceId == "plex"
        val offlineSegments = if (isPlexOffline) {
            plexController.offlineMarkersToSegments(download.markersJson, download.itemId)
        } else {
            emptyList()
        }
        val offlineSubtitles = if (isPlexOffline) {
            toExternalSubtitleConfigs(PlexController.decodeOfflineSidecars(download.subtitleSidecarsJson))
        } else {
            emptyList()
        }

        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = download.title,
                    subtitle = download.subtitle.ifBlank { "Offline Download" },
                    activeChannelId = download.downloadId,
                    activeSourceId = download.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = false,
                    isOfflinePlayback = true,
                    isPlexPlayback = isPlexOffline,
                    activePlexPlayMethod = if (isPlexOffline) "OFFLINE" else "",
                    activePlexRouteTier = if (isPlexOffline) PlexRouteTier.OFFLINE.name else "",
                    activeMediaSegments = offlineSegments,
                    isBuffering = true,
                    isPaused = !playWhenReady,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    videoDecoderOverride = preserveDecoderOverride,
                    audioGainPercent = resolveEffectiveAudioGainPercent(download.downloadId, cur),
                ),
            )
        }
        _subtitleCues.value = emptyList()
        storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID, null)
        val cfg = currentEngineConfig(download.downloadId)
        openSlot0(
            request = ResolvedPlaybackRequest(
                url = fileUrl,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                allowPrivateLan = false,
                preferredEngine = resolveChannelPreferredEngine(download.downloadId, _uiState.value),
            ),
            config = SlotPlaybackConfig(
                channelId = download.downloadId,
                isLive = false,
                isMultiView = false,
                forcedFormat = StreamFormat.AUTO,
                playWhenReady = playWhenReady,
                preferExtensionAudio = preferExtAudio,
                startPositionMs = resumePosMs,
                isVodReplay = true,
                bypassVodDiskCache = true,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
                externalSubtitles = offlineSubtitles,
            ),
            desiredSpeed = _uiState.value.singlePlayer.playbackSpeed,
            startWatchdog = false,
        )
        startWatchProgressTracker()
    }

    // ==================== OPT-IN TMDB ENRICHMENT & CAST FILTER ====================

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

    // ==================== SELF-HOSTED ENCRYPTED USER SYNC ====================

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

    // ==================== WAVE 7B UX SETTINGS, WATCHLIST, FOLLOW-A-PROGRAMME & DIAGNOSTICS ====================

    fun setShowFormatBadges(enabled: Boolean) = uxPersonalization.setShowFormatBadges(enabled)
    fun setSubUseMargins(enabled: Boolean) = uxPersonalization.setSubUseMargins(enabled)
    fun setSimpleTvMode(enabled: Boolean) = uxPersonalization.setSimpleTvMode(enabled)
    fun setRewindOnResumeSec(seconds: Int) = uxPersonalization.setRewindOnResumeSec(seconds)
    fun setWatchedThresholdPercent(percent: Int) = uxPersonalization.setWatchedThresholdPercent(percent)
    fun setDohSettings(enabled: Boolean, provider: DohProvider) = uxPersonalization.setDohSettings(enabled, provider)
    fun setDohSettings(enabled: Boolean, providerId: String) = uxPersonalization.setDohSettings(enabled, providerId)
    fun setIntroDbEnabled(enabled: Boolean) = uxPersonalization.setIntroDbEnabled(enabled)
    private fun reloadUxAndProfilePrefs(profileId: String) {
        uxPersonalization.reloadUxAndProfilePrefs(profileId)
        _uiState.update { cur ->
            val filteredWatchlist = filterVodWatchlistForState(cur.vodWatchlist, cur)
            val next = if (filteredWatchlist === cur.vodWatchlist) cur else cur.copy(vodWatchlist = filteredWatchlist)
            val unified = computeUnifiedContinueWatching(next)
            if (unified == next.unifiedContinueWatching && next === cur) cur else next.copy(unifiedContinueWatching = unified)
        }
    }

    // ---- VOD Watchlist ----

    fun buildVodWatchlistKey(itemId: String, kind: String, sourceId: String = ""): String =
        uxPersonalization.buildVodWatchlistKey(itemId, kind, sourceId)
    fun isInVodWatchlist(itemId: String, kind: String, sourceId: String = ""): Boolean =
        uxPersonalization.isInVodWatchlist(itemId, kind, sourceId)
    fun isInVodWatchlist(itemKey: String): Boolean = uxPersonalization.isInVodWatchlist(itemKey)
    fun toggleVodWatchlist(item: VodWatchlistItem): Boolean {
        val st = _uiState.value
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
        _uiState.update { cur ->
            val filtered = filterVodWatchlistForState(cur.vodWatchlist, cur)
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
                    contentRating = item.contentRating.ifBlank { plexItem?.let { plexParentalRating(it, st) }.orEmpty() },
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
                    contentRating = item.contentRating.ifBlank { jfItem?.let { jellyfinParentalRating(it, st) }.orEmpty() },
                    categoryName = item.categoryName.ifBlank {
                        jfItem?.let { resolveJellyfinViewName(it, st) }.orEmpty()
                    },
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
                    contentRating = item.contentRating.ifBlank { vodMatch?.let { iptvVodParentalRating(it, st) }.orEmpty() },
                    categoryName = item.categoryName.ifBlank {
                        vodMatch?.let { resolveVodCategoryName(it, st) }.orEmpty()
                    },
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
        val st = _uiState.value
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

    // ---- Follow-a-Programme & Auto-DVR Hook ----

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
    private fun evaluateFollowedProgrammesAsync() = uxPersonalization.evaluateFollowedProgrammesAsync()

    // ---- Smart Continue Watching Ordering ----

    fun computeUnifiedContinueWatching(state: MainUiState = _uiState.value): List<UnifiedContinueWatchingItem> {
        val raw = uxPersonalization.computeUnifiedContinueWatching(state)
        if (raw.isEmpty()) return raw
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val downloadsById = (rawVodDownloads.ifEmpty { state.vodDownloads }).associateBy { it.downloadId }
        val hasGroupFilter = !state.activeProfile.allowedGroupsJson.isNullOrBlank()
        var needsResyncSort = false
        val filteredAndEnriched = raw.mapNotNull { item ->
            when (item.source) {
                ContinueWatchingSource.OFFLINE_VOD -> {
                    val dlId = item.progressEntity?.itemId ?: return@mapNotNull null
                    val dl = downloadsById[dlId]
                    val allowed = dl != null && canAccessOfflineDownload(dl, state)
                    if (!allowed) return@mapNotNull null
                    item
                }
                ContinueWatchingSource.PLEX -> {
                    if (state.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return@mapNotNull null
                    val px = item.plexItem
                    if (px != null && (
                            !ParentalGate.allowsVodCategory(px.librarySectionTitle, effRules) ||
                                !ParentalGate.allowsRating(plexParentalRating(px, state), effRules) ||
                                !ProfileController.allowsVodCategory(px.librarySectionTitle, state.activeProfile)
                            )
                    ) {
                        return@mapNotNull null
                    }
                    item
                }
                ContinueWatchingSource.JELLYFIN -> {
                    if (effRules.restricted && effRules.lockReplays) return@mapNotNull null
                    val jf = item.jellyfinItem
                    if (jf != null) {
                        val vn = resolveJellyfinViewName(jf, state)
                        if (!ParentalGate.allowsVodCategory(vn, effRules) ||
                            !ParentalGate.allowsRating(jellyfinParentalRating(jf, state), effRules) ||
                            !ProfileController.allowsVodCategory(vn, state.activeProfile)
                        ) {
                            return@mapNotNull null
                        }
                    }
                    val enrichedPoster = item.posterUrl.ifBlank {
                        if (jf != null && state.jellyfin.serverUrl.isNotBlank()) {
                            JellyfinClient.buildItemImageUrl(
                                serverUrl = state.jellyfin.serverUrl,
                                itemId = jf.primaryImageItemId.ifBlank { jf.id },
                                imageType = jf.primaryImageType.ifBlank { "Primary" },
                                tag = jf.primaryImageTag,
                            )
                        } else {
                            ""
                        }
                    }
                    val enrichedUpdated = if (item.updatedAtEpochMs > 0L) {
                        item.updatedAtEpochMs
                    } else {
                        state.progressByKey[item.key]?.updatedAtEpochMs ?: 0L
                    }
                    if (enrichedUpdated != item.updatedAtEpochMs) needsResyncSort = true
                    if (enrichedPoster != item.posterUrl || enrichedUpdated != item.updatedAtEpochMs) {
                        item.copy(posterUrl = enrichedPoster, updatedAtEpochMs = enrichedUpdated)
                    } else {
                        item
                    }
                }
                ContinueWatchingSource.IPTV_VOD -> {
                    if (effRules.restricted && effRules.lockReplays) return@mapNotNull null
                    if (effRules.hasRatingCeiling) {
                        val prog = item.progressEntity ?: return@mapNotNull null
                        val isLegacySportsReplay = prog.itemType.equals("vod", ignoreCase = true) &&
                            state.sportsReplays.any { it.replayId == prog.itemId }
                        if (!isLegacySportsReplay) {
                            val vodMatch = findResidentIptvVodMatch(state, prog.itemId) ?: return@mapNotNull null
                            if (!ParentalGate.allowsRating(iptvVodParentalRating(vodMatch.first, state), effRules)) {
                                return@mapNotNull null
                            }
                        }
                    }
                    val cat = item.progressEntity?.channelId?.trim().orEmpty()
                    if (!ParentalGate.allowsVodCategory(cat, effRules) ||
                        !ProfileController.allowsVodCategory(cat, state.activeProfile)
                    ) {
                        return@mapNotNull null
                    }
                    item
                }
                ContinueWatchingSource.REPLAY,
                ContinueWatchingSource.CATCHUP -> {
                    if (effRules.restricted && effRules.lockReplays) return@mapNotNull null
                    val chId = item.progressEntity?.channelId
                    if (chId != null && !allowsChannelIdWithPrefs(chId, effRules, state.channelPrefs, state.activeProfile)) {
                        return@mapNotNull null
                    }
                    item
                }
                ContinueWatchingSource.DVR_RECORDING -> {
                    if (item.recording != null && !dvr.canAccessRecording(item.recording)) return@mapNotNull null
                    item
                }
            }
        }
        if (!needsResyncSort) return filteredAndEnriched
        val threshold = state.watchedThresholdPercent.coerceIn(75, 98)
        return filteredAndEnriched.sortedWith(
            compareByDescending<UnifiedContinueWatchingItem> { it.updatedAtEpochMs }
                .thenByDescending { it.completionPercent in 1 until threshold }
                .thenByDescending { it.completionPercent },
        )
    }

    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> =
        _uiState.updateAndGet { cur ->
            val computed = computeUnifiedContinueWatching(cur)
            if (computed == cur.unifiedContinueWatching) cur else cur.copy(unifiedContinueWatching = computed)
        }.unifiedContinueWatching
    fun openUnifiedContinueWatchingItem(item: UnifiedContinueWatchingItem, startOver: Boolean = false) =
        uxPersonalization.openUnifiedContinueWatchingItem(item, startOver)

    // ---- Synthetic Catch-Up Fallback ----

    fun isChannelOrSourceCatchupCapable(channel: ChannelEntity, state: MainUiState = _uiState.value): Boolean {
        if (channel.hasCatchup || channel.catchupDays > 0 || channel.catchupSource.isNotBlank() || channel.catchupType.isNotBlank()) {
            return true
        }
        val source = state.sources.firstOrNull { it.id == channel.sourceId && it.enabled } ?: return false
        if (source.sourceType == SourceType.STALKER.name) return false
        return state.allEnabledChannels.any { peer ->
            peer.sourceId == source.id && peer.hasCatchup
        }
    }

    private fun isSyntheticCatchupEligible(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        nowEpochSec: Long,
        state: MainUiState = _uiState.value,
    ): Boolean {
        if (!isChannelOrSourceCatchupCapable(channel, state)) return false
        val startSec = program.providerStartEpochSec()
        if (startSec <= 0L || program.startEpochSec >= nowEpochSec || startSec >= nowEpochSec) return false
        val maxDays = channel.catchupDays.takeIf { it > 0 } ?: 7
        val effectiveEnd = if (program.providerEndEpochSec() > startSec) program.providerEndEpochSec() else startSec + 3600L
        return (nowEpochSec - effectiveEnd) <= maxDays * 86_400L
    }

    fun resolveCatchupWithSyntheticFallback(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        nowEpochSec: Long = storePlatform.currentTimeMs() / 1000L,
        useBackupDns: Boolean = false,
        catchupOffsetMinutes: Int = 0,
    ): ResolvedPlaybackRequest? = resolveCatchupWithSyntheticFallbackAtDnsIndex(
        channel = channel,
        program = program,
        source = source,
        secrets = secrets,
        nowEpochSec = nowEpochSec,
        backupDnsIndex = if (useBackupDns) 1 else 0,
        catchupOffsetMinutes = catchupOffsetMinutes,
    )

    fun resolveCatchupWithSyntheticFallbackAtDnsIndex(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        nowEpochSec: Long = storePlatform.currentTimeMs() / 1000L,
        backupDnsIndex: Int = 0,
        catchupOffsetMinutes: Int = 0,
    ): ResolvedPlaybackRequest? {
        val state = _uiState.value
        StreamUrlResolver.resolveCatchupPlaybackAtDnsIndex(
            channel = channel,
            program = program,
            source = source,
            secrets = secrets,
            globalDefaultUserAgent = state.defaultUserAgent,
            nowEpochSec = nowEpochSec,
            backupDnsIndex = backupDnsIndex,
            catchupOffsetMinutes = catchupOffsetMinutes,
        )?.let { return it }

        if (!isSyntheticCatchupEligible(channel, program, nowEpochSec, state)) return null
        val isXtream = source?.sourceType == SourceType.XTREAM.name ||
            channel.streamRef.startsWith("xtream:live:")
        val syntheticChannel = channel.copy(
            hasCatchup = true,
            catchupType = channel.catchupType.ifBlank { if (isXtream) "xc" else "shift" },
            catchupDays = channel.catchupDays.takeIf { it > 0 } ?: 7,
        )
        return if (program.endEpochSec > program.startEpochSec) {
            StreamUrlResolver.resolveCatchupPlaybackAtDnsIndex(
                channel = syntheticChannel,
                program = program,
                source = source,
                secrets = secrets,
                globalDefaultUserAgent = state.defaultUserAgent,
                nowEpochSec = nowEpochSec,
                backupDnsIndex = backupDnsIndex,
                catchupOffsetMinutes = catchupOffsetMinutes,
            )
        } else {
            StreamUrlResolver.resolveManualArchivePlaybackAtDnsIndex(
                channel = syntheticChannel,
                source = source,
                secrets = secrets,
                startEpochSec = program.providerStartEpochSec(),
                durationMinutes = 60,
                globalDefaultUserAgent = state.defaultUserAgent,
                nowEpochSec = nowEpochSec,
                backupDnsIndex = backupDnsIndex,
                catchupOffsetMinutes = catchupOffsetMinutes,
            )
        }
    }

    fun playSyntheticCatchup(
        channel: ChannelEntity,
        program: EpgProgramEntity? = null,
        startEpochSec: Long = (storePlatform.currentTimeMs() / 1000L) - 3600L,
        durationMinutes: Int = 60,
    ) {
        val effProg = program ?: EpgProgramEntity(
            sourceId = channel.sourceId,
            tvgIdLower = channel.tvgIdLower,
            startEpochSec = startEpochSec,
            endEpochSec = startEpochSec + durationMinutes.coerceIn(1, 720) * 60L,
            title = resolveDisplayChannelTitle(channel, _uiState.value),
        )
        openCatchupProgram(channel = channel, program = effProg)
    }

    // ---- Dispatcharr Alternative Stream Switcher ----

    fun buildChannelStreamVariants(
        channel: ChannelEntity,
        state: MainUiState = _uiState.value,
    ): List<StreamVariantOption> {
        val sourceTypeById = state.sources.associate { it.id to it.sourceType }
        val isDispatcharr = SourceType.fromString(sourceTypeById[channel.sourceId]) == SourceType.DISPATCHARR
        val out = LinkedHashMap<String, StreamVariantOption>()
        out["ch:${channel.channelId}"] = StreamVariantOption(
            variantId = "ch:${channel.channelId}",
            label = channel.title,
            streamUrl = "",
            channelId = channel.channelId,
            isDispatcharr = isDispatcharr,
            priority = 0,
        )
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val normTitle = ParentalGate.normalizeTitleForMatch(channel.title)
        val candidatePool: Collection<ChannelEntity> = if (rawEnabledChannelsById.isNotEmpty()) {
            val seen = LinkedHashMap<String, ChannelEntity>()
            if (channel.canonicalKey.isNotEmpty()) {
                for (c in rawChannelsByFeedKey[channel.canonicalKey].orEmpty()) seen[c.channelId] = c
            }
            if (channel.tvgIdLower.isNotEmpty()) {
                for (c in rawChannelsByTvgIdLower[channel.tvgIdLower].orEmpty()) seen[c.channelId] = c
            }
            if (normTitle.isNotEmpty()) {
                for (c in rawChannelsByNormTitle[normTitle].orEmpty()) seen[c.channelId] = c
            }
            seen.values
        } else {
            state.allEnabledChannels
        }
        val peers = candidatePool.filter { cand ->
            cand.channelId != channel.channelId &&
                ChannelGrouping.allowsAutomaticPeer(
                    enabledChannelsById[channel.channelId] ?: channel, enabledChannelsById[cand.channelId] ?: cand,
                ) &&
                allowsChannelWithPrefs(cand, effRules, state.channelPrefs, state.activeProfile) &&
                (
                    (cand.sourceId == channel.sourceId &&
                        ((channel.canonicalKey.isNotEmpty() && cand.canonicalKey == channel.canonicalKey) ||
                            (channel.tvgIdLower.isNotEmpty() && cand.tvgIdLower == channel.tvgIdLower) ||
                            (normTitle.isNotEmpty() && ParentalGate.normalizeTitleForMatch(cand.title) == normTitle))) ||
                        (channel.canonicalKey.isNotEmpty() && cand.canonicalKey == channel.canonicalKey &&
                            SourceType.fromString(sourceTypeById[cand.sourceId]) == SourceType.DISPATCHARR)
                    )
        }
        peers.forEachIndexed { idx, peer ->
            val vId = "ch:${peer.channelId}"
            if (vId !in out) {
                out[vId] = StreamVariantOption(
                    variantId = vId,
                    label = peer.title,
                    streamUrl = "",
                    channelId = peer.channelId,
                    isDispatcharr = SourceType.fromString(sourceTypeById[peer.sourceId]) == SourceType.DISPATCHARR,
                    priority = idx + 1,
                )
            }
        }
        return out.values.sortedBy { it.priority }
    }

    fun switchActiveChannelStreamVariant(variantKeyOrUrl: String): Boolean {
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return false
        if (!isHostForeground && !backgroundLiveAudioActive) return false
        val key = variantKeyOrUrl.trim()
        if (key.isEmpty()) return false
        val curLive = activeTarget as? ActivePlaybackTarget.LiveChannel ?: return false
        val currentChannel = curLive.channel
        val variants = sp.streamVariants.ifEmpty { buildChannelStreamVariants(currentChannel) }
        val matched = variants.firstOrNull {
            it.variantId == key || it.channelId == key || (it.streamUrl.isNotEmpty() && it.streamUrl == key)
        }
        if (matched != null && matched.channelId.isNotEmpty() && matched.channelId != currentChannel.channelId) {
            val targetCh = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == matched.channelId }
                ?: return false
            if (!allowsChannelWithPrefs(targetCh)) return false
            openChannelInSinglePlayer(targetCh, feedOptions = sp.feedOptions, activeFeedIdx = sp.activeFeedIndex, gameId = sp.gameId)
            return true
        }
        val candidateUrl = matched?.streamUrl?.takeIf { it.isNotBlank() } ?: key
        if (!StreamUrlResolver.isSafeHttpUrl(candidateUrl)) return false
        val baseReq = liveRequest(currentChannel) ?: return false
        if (!baseReq.allowPrivateLan && !StreamUrlResolver.isPublicNonLanHttpUrl(candidateUrl)) return false
        val sameOrigin = IptvHttpSecurity.sameOriginUrl(baseReq.url, candidateUrl)
        val overrideReq = baseReq.copy(
            url = candidateUrl,
            headers = if (sameOrigin) baseReq.headers else emptyMap(),
        )
        val cfg = currentEngineConfig(currentChannel.channelId)
        val chosenVariantId = matched?.variantId ?: candidateUrl
        val updatedVariants = if (matched != null) {
            variants
        } else {
            variants + StreamVariantOption(
                variantId = chosenVariantId,
                label = "Alternate Stream",
                streamUrl = candidateUrl,
                channelId = currentChannel.channelId,
                isDispatcharr = true,
                priority = variants.size,
            )
        }
        _uiState.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    isBuffering = true,
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    streamVariants = updatedVariants,
                    activeStreamVariantId = chosenVariantId,
                ),
            )
        }
        openSlot0(
            request = overrideReq,
            config = SlotPlaybackConfig(
                channelId = currentChannel.channelId,
                isLive = true,
                isMultiView = false,
                forcedFormat = StreamFormat.AUTO,
                playWhenReady = true,
                enableMediaSession = true,
                engineConfig = cfg,
                aspectMode = _uiState.value.singlePlayer.aspectMode,
                videoDecoderOverride = _uiState.value.singlePlayer.videoDecoderOverride,
                loudnessMode = cfg.broadcastLoudnessMode,
            ),
            desiredSpeed = 1.0f,
            startWatchdog = true,
        )
        return true
    }

    // ---- Multi-View Wave 7B Helpers ----

    fun availableMultiViewLayoutPresets(
        budget: MultiViewBudget = _uiState.value.multiViewBudget,
    ): List<MultiViewLayoutPreset> = multiView.availableLayoutPresets(budget)

    fun effectiveMultiViewMaxTiles(
        budget: MultiViewBudget = _uiState.value.multiViewBudget,
        layout: String = _uiState.value.multiView.layout,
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

    // ---- In-Player Episode Switcher & Opt-In IntroDB ----

    fun getAdjacentSeriesEpisodes(): List<ActiveSeriesEpisodeOption> {
        val st = _uiState.value
        val options = st.singlePlayer.adjacentEpisodes
        if (options.isEmpty()) return emptyList()
        return when (val target = activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                if (!isIptvVodItemAllowed(target.item, st)) emptyList() else options
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val allowedIds = target.episodeQueue
                    .filter { isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                    .mapTo(HashSet()) { it.id }
                if (allowedIds.isEmpty()) {
                    val allowedFallback = st.jellyfin.detailEpisodes
                        .filter { isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                        .mapTo(HashSet()) { it.id }
                    options.filter { it.episodeId in allowedFallback }
                } else {
                    options.filter { it.episodeId in allowedIds }
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val allowedIds = target.episodeQueue
                    .filter { isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                    .mapTo(HashSet()) { it.ratingKey }
                if (allowedIds.isEmpty()) {
                    val allowedFallback = st.plex.detailChildren
                        .filter { isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                        .mapTo(HashSet()) { it.ratingKey }
                    options.filter { it.episodeId in allowedFallback }
                } else {
                    options.filter { it.episodeId in allowedIds }
                }
            }
            else -> options
        }
    }

    fun switchActiveSeriesEpisode(episode: ActiveSeriesEpisodeOption): Boolean =
        switchActiveSeriesEpisode(episode.episodeId)

    fun switchActiveSeriesEpisode(episode: VodEpisodeItem): Boolean =
        switchActiveSeriesEpisode(episode.id)

    fun switchActiveSeriesEpisode(episodeId: String): Boolean {
        val cleanId = episodeId.trim()
        if (cleanId.isEmpty()) return false
        val st = _uiState.value
        return when (val target = activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                if (!isIptvVodItemAllowed(target.item, st)) return false
                val eps = target.episodeQueue.ifEmpty {
                    st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
                }
                val idx = eps.indexOfFirst { it.id == cleanId }
                if (idx < 0) return false
                openIptvVodPlayback(
                    item = target.item,
                    episode = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val eps = target.episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }
                    .filter { isJellyfinEpisodeAllowed(it, target.item.libraryViewName, st) }
                val idx = eps.indexOfFirst { it.id == cleanId }
                if (idx < 0) return false
                openJellyfinPlayback(
                    item = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val eps = target.episodeQueue.ifEmpty { st.plex.detailChildren }
                    .filter { isPlexEpisodeAllowed(it, target.item.librarySectionTitle, st) }
                val idx = eps.indexOfFirst { it.ratingKey == cleanId }
                if (idx < 0) return false
                openPlexPlayback(
                    item = eps[idx],
                    nextEpisode = eps.getOrNull(idx + 1),
                    episodeQueue = eps,
                    startOver = false,
                )
                true
            }
            else -> false
        }
    }

    suspend fun lookupIntroDbSegmentsForIptvVod(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        imdbId: String? = null,
        tmdbId: Int? = null,
    ): List<IntroDbSegment> = uxPersonalization.lookupIntroDbSegmentsForIptvVod(item, episode, imdbId, tmdbId)

    // ---- Jellyfin Trickplay / Skip Forwarding ----

    /** Reuse the image renderer as a single tile. The origin-bound artwork loader supplies auth. */
    fun buildActivePlexSeekPreview(positionMs: Long): JellyfinTrickplayTileSpec? {
        val target = activeTarget as? ActivePlaybackTarget.PlexItemTarget ?: return null
        val state = _uiState.value
        if (!state.enabledModules.plex || state.plex.homeSessionLocked || target.plan.isOffline) return null
        val base = state.plex.activeBaseUrl.trimEnd('/')
        if (base.isBlank() || base != target.plan.apiBaseUrl.trimEnd('/')) return null
        val path = target.item.primaryMedia?.seekPreviewPath(positionMs) ?: return null
        return JellyfinTrickplayTileSpec(
            imageUrl = base + path, authHeaderValue = "", allowPrivateLan = target.plan.allowPrivateLan,
            tileIndex = 0, row = 0, column = 0, tileWidthPx = 160, tileHeightPx = 90,
            gridColumns = 1, gridRows = 1, offsetInTileMs = 0, sessionOnly = true,
        )
    }

    fun buildActiveJellyfinTrickplayTileSpec(positionMs: Long): JellyfinTrickplayTileSpec? =
        jellyfin.buildActiveTrickplayTileSpec(positionMs)

    fun setJellyfinSkipSegmentMode(mode: JellyfinSkipSegmentMode) =
        jellyfin.setSkipSegmentMode(mode)

    fun evaluateJellyfinAutoSkipAtPosition(positionMs: Long): JellyfinMediaSegment? =
        if (playbackEngine.hasSlot(0)) {
            jellyfin.evaluateAutoSkipAtPosition(positionMs) { targetMs ->
                slot0Handle().seekTo(targetMs)
            }
        } else {
            null
        }

    // ---- Sports Hub Standings & Box Scores ----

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

    // ---- Network Speed Test & 30s Channel Diagnostics Runner ----

    fun runNetworkSpeedTest(
        targetUrl: String? = null,
        targetLabel: String? = null,
    ): Job = uxPersonalization.runNetworkSpeedTest(targetUrl, targetLabel)

    fun cancelNetworkSpeedTest() = uxPersonalization.cancelNetworkSpeedTest()
    fun clearSpeedTestHistory() = uxPersonalization.clearSpeedTestHistory()

    fun runChannelDiagnostics30s(
        channelId: String,
        durationSec: Int = 30,
        sampleIntervalMs: Long = 1_000L,
    ): Job = uxPersonalization.runChannelDiagnostics30s(channelId, durationSec, sampleIntervalMs)

    fun cancelChannelDiagnostics30s() = uxPersonalization.cancelChannelDiagnostics30s()
    fun dismissChannelDiagnostics30s() = uxPersonalization.dismissChannelDiagnostics30s()

    // ---- Per-VOD captionOffsetMs Persistence ----

    private fun syncCaptionOffsetForActiveTarget() = uxPersonalization.syncCaptionOffsetForActiveTarget()

    suspend fun flushShutdownStopReports(timeoutMs: Long = 1_500L) {
        val isCasting = _uiState.value.cast.isConnected
        val target = activeTarget
        val posMs = if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() else null
        withTimeoutOrNull(timeoutMs.coerceAtLeast(100L)) {
            coroutineScope {
                val jfJob = async {
                    runSuspendCatching {
                        jellyfin.flushActiveSessionStops(
                            isCasting = isCasting,
                            activeTarget = target,
                            slot0PositionMs = posMs,
                        )
                    }
                }
                val pxJob = async {
                    runSuspendCatching {
                        plexController.flushActiveSessionStops(
                            isCasting = isCasting,
                            activeTarget = target,
                            slot0PositionMs = posMs,
                        )
                    }
                }
                jfJob.await()
                pxJob.await()
            }
        }
    }

    fun onCleared() {
        val posMs = if (playbackEngine.hasSlot(0)) slot0Handle().currentPositionMs() else null
        jellyfin.onCleared(
            isCasting = _uiState.value.cast.isConnected,
            activeTarget = activeTarget,
            slot0PositionMs = posMs,
        )
        plexController.onCleared(
            isCasting = _uiState.value.cast.isConnected,
            activeTarget = activeTarget,
            slot0PositionMs = posMs,
        )
        reminders.onCleared()
        cancelPendingPlexDownloadResolveJobs()
        parentFilterJob?.cancel()
        reclassifyJob?.cancel()
        watchProgressJob?.cancel()
        tvHomeChannelSyncJob?.cancel()
        tvHomeWatchNextJob?.cancel()
        uxPersonalization.onCleared()
        slotObserverJob?.cancel()
        vodDownloadController.onCleared()
        userSync.onCleared()
        profileController.onCleared()
        multiView.onCleared()
        vod.onCleared()
        sync.onCleared()
        dvr.onCleared()
        sports.onCleared()
        toasts.onCleared()
        sleepTimerJob?.cancel()
        searchJob?.cancel()
        epgReloadJob?.cancel()
        guideHealthJob?.cancel()
        replayGuideLoadJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        zapDebounceJob?.cancel()
        sustainedPlayJob?.cancel()
        cancelPendingSlot0Open()
        guidePreviewJob?.cancel()
        backgroundInitJob?.cancel()
        dbObserverJobs.forEach { it.cancel() }
        castBridge.onCleared()
        activeBgHandoffAttemptId = 0L
        playbackServiceHook.setOnStartPromotionFailedListener(null)
        pausedByAfrResync = false
        pausedByBackgroundStop = false
        backgroundLiveAudioActive = false
        promotedMultiViewSnapshot = null
        afrResyncJob?.cancel()
        resetSessionTrackAndUpNextState()
        activePlaybackOwnerProfileId = null
        activeCastOwnerProfileId = null
        playbackServiceHook.stop()
        lan.onCleared()
        playbackEngine.removeListener(engineListener)
        playbackEngine.releaseAll()
    }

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
