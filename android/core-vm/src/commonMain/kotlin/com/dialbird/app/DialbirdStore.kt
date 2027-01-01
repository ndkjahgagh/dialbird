package com.dialbird.app

import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CorruptPersonalizationStoreException
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PersonalizationReadResult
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
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncSecretStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.WebDavSyncTransport
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.StorageMaintenancePolicy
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
import com.dialbird.app.data.ingest.LogoDiagnosticsSummary
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinDiscoveredServer
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.store.*
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vm.DispatcharrPlayback
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.IptvVodController
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.LanOnboardingController
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.PlaybackDiagnosticsUiState
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProviderDiagnostics
import com.dialbird.app.vm.ProviderReliability
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.app.vm.SportsController
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.UserSyncController
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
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
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LazyEspnFetcher
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.MultiViewPlatform
import com.dialbird.app.vm.core.MultiViewStore
import com.dialbird.app.vm.core.NoOpLocalMediaPlatform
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
import com.dialbird.app.vm.core.SyncPrefs
import com.dialbird.app.vm.core.TilePlayback
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vm.localmedia.LocalMediaController
import com.dialbird.app.vm.ux.UnifiedWorkCopyGroup
import com.dialbird.app.vm.ux.WorkCopyOption
import com.dialbird.app.vm.ux.WorkCopyProjectionOwner
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

object DialbirdStoreKeys {
    const val KEY_NAV_SECTION = "nav_section"
    const val KEY_SELECTED_BUCKET = "selected_bucket"
    const val KEY_DIRECTORY_SEARCH = "directory_search"
    const val KEY_PLAYER_CHANNEL_ID = "player_channel_id"
    const val KEY_MV_TILE_IDS = "mv_tile_ids"
    const val PREF_EXTERNAL_PLAYER_DISCLOSURE_ACK = "external_player_warning_ack"
    const val PLEX_SMB_FALLBACK_URL_HEADER = com.dialbird.app.player.PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER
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
    internal val dispatcharrChangeCheckerOverride: DispatcharrChangeChecker? = null,
    autoStartStartupLoads: Boolean = true,
    val tmdbSecretStore: TmdbSecretStore = (secretStore as? TmdbSecretStore) ?: InMemorySecretStore(),
    val userSyncSecretStore: UserSyncSecretStore = (secretStore as? UserSyncSecretStore) ?: InMemorySecretStore(),
    vodDownloadPlatform: VodDownloadPlatformHost? = null,
    internal val userSyncTransport: WebDavSyncTransport = WebDavSyncTransport(httpClient),
    val plexSecretStore: PlexSecretStore = (secretStore as? PlexSecretStore) ?: InMemorySecretStore(),
    plexPlatform: PlexPlatform? = null,
    internal val introDbClientOverride: IntroDbClient? = null,
    internal val speedTestRunnerOverride: (suspend (String?, String?) -> SpeedTestHistoryEntry?)? = null,
    private val initialCustomSeedPresent: Boolean = false,
    internal val runCustomSeedBootstrap: (suspend () -> CustomSeedBootstrapResult)? = null,
    localMediaPlatform: LocalMediaPlatform = NoOpLocalMediaPlatform,
) {
    internal val bootstrap = StoreBootstrapCoordinator(this)
    internal val db: DialbirdDatabase get() = dbProvider()
    internal val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    internal val configMutex = Mutex()
    internal val groupPrefMutex = Mutex()
    internal val channelPrefMutex = Mutex()
    internal val jobs = CompositeJobRegistry()

    internal val circuitBreaker = FailoverCircuitBreaker()
    internal val feedHealthStore = FeedHealthStore()
    internal val streamFormatHintCache = StreamFormatHintCache(clockMs = storePlatform::currentTimeMs)
    internal val reliability = ProviderReliability(storePlatform::elapsedRealtimeMs)
    internal val diagnostics = ProviderDiagnostics(
        parentScope, mainImmediate, ioDispatcher, secretStore, httpClient, reliability, storePlatform::elapsedRealtimeMs,
    )
    val providerHealth = reliability.snapshots

    internal val shortEpgXtreamClient by lazy { XtreamClient(httpClient) }

    internal val sportsConfigLoader = storePlatform.createSportsConfigLoader(prefs)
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

    internal val resolvedDvrPlatform: DvrPlatform = dvrPlatform ?: JvmDvrPlatform(prefs)

    internal val parentalSession = ParentalSessionCoordinator(this)

    internal val uiStateHolder: UiStateHolder = UiStateHolder(
        bootstrap.buildInitialUiState(
            autoStartStartupLoads = autoStartStartupLoads,
            initialCustomSeedPresent = initialCustomSeedPresent,
            hasCustomSeedBootstrap = runCustomSeedBootstrap != null,
        ),
    )

    /** Exposed for instrumentation reflection compatibility via `MainViewModel._uiState`. */
    val mutableUiState: MutableStateFlow<MainUiState> get() = uiStateHolder.raw
    val uiState: StateFlow<MainUiState> = uiStateHolder.uiState

    @kotlin.concurrent.Volatile
    private var storeInitialized: Boolean = false
    private val workCopyRefreshGen = VmAtomicLong(0L)
    private val logoFailureLock = SynchronizedObject()
    private val failedLogoChannelIdsBySource = LinkedHashMap<String, LinkedHashSet<String>>()
    private var trackedLogoFailureChannelCount: Int = 0

    val uiStateAccess: UiStateAccess = object : UiStateAccess {
        override val value: MainUiState get() = uiStateHolder.value
        override fun update(transform: (MainUiState) -> MainUiState) {
            val before = uiStateHolder.value
            var ownerChanged = false
            val after = uiStateHolder.updateAndGet { cur ->
                val next = transform(cur)
                if (next === cur || next == cur) {
                    ownerChanged = false
                    return@updateAndGet cur
                }
                val changed = captureWorkCopyProjectionOwner(cur) != captureWorkCopyProjectionOwner(next)
                ownerChanged = changed
                if (changed && next.unifiedWorkCopyGroups.isNotEmpty()) {
                    next.copy(unifiedWorkCopyGroups = emptyList())
                } else {
                    next
                }
            }
            if (!storeInitialized || after === before) return
            if (ownerChanged) {
                workCopyRefreshGen.incrementAndGet()
            }
            val copyInputsChanged = before.plex.hubs !== after.plex.hubs ||
                before.jellyfin.resumeItems !== after.jellyfin.resumeItems ||
                before.localMedia.editions !== after.localMedia.editions ||
                before.vodDownloads !== after.vodDownloads ||
                before.unifiedContinueWatching !== after.unifiedContinueWatching ||
                before.continueWatching !== after.continueWatching ||
                before.recordings !== after.recordings ||
                before.watchedThresholdPercent != after.watchedThresholdPercent ||
                before.plex.isConfigured != after.plex.isConfigured ||
                before.plex.serverMachineId != after.plex.serverMachineId ||
                before.plex.activeBaseUrl != after.plex.activeBaseUrl ||
                before.jellyfin.isConfigured != after.jellyfin.isConfigured ||
                before.jellyfin.serverUrl != after.jellyfin.serverUrl
            if ((ownerChanged || copyInputsChanged) &&
                !after.isProfileSelectionRequired &&
                (hasPotentialWorkCopyInputs(after) || after.unifiedWorkCopyGroups.isNotEmpty())
            ) {
                scheduleUnifiedWorkCopyGroupsRefresh()
            }
        }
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

    val settings: SettingsCoordinator = SettingsCoordinator(this)
    internal val catalogProjection = CatalogProjectionCoordinator(this)
    internal val epgGuide = EpgGuideCoordinator(this)
    internal val deepLinks = DeepLinkCoordinator(this)
    internal val lanEditor = LanEditorCoordinator(this)
    internal val backupRestore = BackupRestoreService(this)
    internal val singlePlayback = SinglePlaybackCoordinator(this)
    internal val navigation = StoreNavigationCoordinator(this)
    internal val watchlist = StoreWatchlistCoordinator(this)

    // ==================== PUBLIC DOMAIN FACADES ====================
    val catalog: StoreCatalogFacade = StoreCatalogFacade(this)
    val epg: StoreEpgFacade = StoreEpgFacade(this)
    val playback: StorePlaybackFacade = StorePlaybackFacade(this)
    val plex: StorePlexFacade = StorePlexFacade(this)

    val savedGuideSearches: SavedGuideSearches get() = epgGuide.savedGuideSearches

    internal val resolvedSourceSyncPlatform: SourceSyncPlatform = sourceSyncPlatform ?: JvmSourceSyncPlatform(
        playbackActiveProvider = { _playbackActive.value },
        runningRecordingsProvider = { uiStateHolder.value.recordings.any { it.status == Recording.ACTIVE } },
    )
    internal val resolvedSyncPrefs: SyncPrefs = syncPrefs ?: PreferencesSyncPrefs(prefs)
    internal val resolvedTilePlayback: TilePlayback = tilePlayback
        ?: PlaybackEngineTilePlayback(playbackEngine, parentScope, mainImmediate)
    internal val resolvedMultiViewPlatform: MultiViewPlatform = multiViewPlatform
        ?: JvmMultiViewPlatform(prefs, storePlatform, playbackEngine)
    internal val resolvedMultiViewStore: MultiViewStore = multiViewStore ?: RoomMultiViewStore(dbProvider)
    internal val resolvedJellyfinPlatform: JellyfinPlatform = jellyfinPlatform ?: JvmJellyfinPlatform(storePlatform)
    internal val resolvedPlexPlatform: PlexPlatform = plexPlatform ?: JvmPlexPlatform(storePlatform)
    internal val resolvedReminderAlarms: ReminderAlarms = reminderAlarms ?: JvmReminderAlarms(parental)
    internal val resolvedReminderStore: ReminderStore = reminderStore ?: LazyRoomReminderStore(dbProvider)
    internal val resolvedSportsPrefs: SportsPrefs = sportsPrefs ?: PreferencesSportsPrefs(prefs)
    internal val resolvedSportsTeamStore: SportsTeamStore = sportsTeamStore ?: RoomSportsTeamStore(dbProvider, sportsConfigLoader)
    internal val resolvedEspnFetcher: EspnFetcher = espnFetcher ?: LazyEspnFetcher { EspnClient(httpClient) }
    internal val resolvedLanPlatform: LanPlatform = lanPlatform ?: JvmLanPlatform(localeHost)
    internal val resolvedVodDownloadPlatform: VodDownloadPlatformHost = vodDownloadPlatform ?: VodDownloadPlatformHost.NoOp
    internal val resolvedLocalMediaPlatform: LocalMediaPlatform = localMediaPlatform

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

    // ==================== DOMAIN CONTROLLERS (wired via StoreControllerWiring.kt) ====================
    internal val jellyfinLiveTuner: JellyfinLiveTuner = createJellyfinLiveTuner()
    val uxPersonalization: UxPersonalizationAndDiagnosticsController = createUxPersonalization()
    val localMediaController: LocalMediaController = createLocalMediaController()
    val playbackDiagnosticsFlow: StateFlow<PlaybackDiagnosticsUiState>
        get() = uxPersonalization.playbackDiagnosticsFlow
    val channelDiagnostics30sFlow: StateFlow<ChannelDiagnostics30sState>
        get() = uxPersonalization.channelDiagnostics30sFlow

    val userSync: UserSyncController = createUserSync()
    val profileController: ProfileController = createProfileController()
    val playbackHost: PlaybackHost = createPlaybackHost()
    val vodDownloadController: VodDownloadController = createVodDownloadController()
    val reminders: ReminderController = createReminders()
    val reminderCountdown: StateFlow<Int?> get() = reminders.countdown

    val dvr: DvrController = createDvr()
    val jellyfin: JellyfinController = createJellyfin()
    val plexController: PlexController = createPlexController()
    val vod: IptvVodController = createVod()
    val sports: SportsController = createSports()
    val sync: SourceSyncController = createSync()
    val syncStatusText: StateFlow<String> get() = sync.syncStatusText

    val multiView: MultiViewController = createMultiView()
    val recommendedMultiViewDecoderCap: Int get() = multiView.recommendedDecoderCap

    val lan: LanOnboardingController = createLan()
    val castStoreOps: CastStoreOps = createCastStoreOps()

    val castBridge: CastBridge = castBridgeFactory(castStoreOps)
    val castProgress: StateFlow<CastPlaybackProgress> get() = castBridge.castProgress

    init {
        IptvHttpClient.hydrateDohPrefs(prefs)
        epgGuide.attachGuideInvalidationListener()
        singlePlayback.wirePlayerCallbacks()
        if (autoStartStartupLoads) {
            bootstrap.startBackgroundInitialization()
            // Kept under autoStartStartupLoads so unit tests with manual refresh calls remain deterministic (NIT-34).
            jobs.launchTracked(parentScope, mainImmediate) {
                localMediaController.state
                    .map { it.editions }
                    .distinctUntilChanged()
                    .collect {
                        publishLocalMediaStateSnapshot()
                        val st = uiStateHolder.value
                        if (!st.isProfileSelectionRequired && st.enabledModules.localMedia) {
                            scheduleUnifiedWorkCopyGroupsRefresh()
                        }
                    }
            }
        }
        storePlatform.savedStateGetString(DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { savedChId ->
                deepLinks.pendingDeepLink = DeepLinkCoordinator.PendingDeepLink.Channel(
                    channelId = savedChId,
                    createdAtMs = storePlatform.elapsedRealtimeMs(),
                )
            }
        storeInitialized = true
    }


    // ==================== INITIALIZATION & BOOTSTRAP (delegated to StoreBootstrapCoordinator) ====================

    fun retryCustomSeedBootstrap() = bootstrap.retryCustomSeedBootstrap()
    fun continueAfterCustomSeedFailure() = bootstrap.continueAfterCustomSeedFailure()
    internal fun startBackgroundInitialization(skipCustomSeed: Boolean = false) = bootstrap.startBackgroundInitialization(skipCustomSeed)
    internal fun reloadUxAndProfilePrefs(profileId: String) = bootstrap.reloadUxAndProfilePrefs(profileId)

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

    fun currentEngineConfig(channelId: String? = null): PlayerEngineConfig = playback.currentEngineConfig(channelId)

    fun buildUserMarketPrefs(): UserMarketPrefs = uiStateHolder.value.let { st ->
        UserMarketPrefs(
            primaryMetroKeys = st.selectedMetros,
            enabledRegions = st.selectedRegions,
            allMetros = st.availableMetros,
        )
    }

    fun canOfferSoftwareDecodingForCurrentError(): Boolean = playback.canOfferSoftwareDecodingForCurrentError()
    fun buildRedactedPlaybackDetailsText(): String = playback.buildRedactedPlaybackDetailsText()

    // ==================== REMINDERS, DEEP LINKS & FORM FACTOR ====================

    fun dismissReminderBanner(acknowledge: Boolean = true) = reminders.dismissReminderBanner(acknowledge)

    fun setSavedRecordingOpen(open: Boolean) {
        hostLifecycle.savedRecordingOpen = open
        if (!open) hostLifecycle.setSavedRecordingPlaying(false)
        if (open) stopGuidePreview()
        singlePlayback.syncLocalPlaybackActivityGate()
        reminders.syncForegroundReminderHandler()
        if (open && uiStateHolder.value.activeReminderBanner != null) {
            dismissReminderBanner(acknowledge = false)
        }
    }

    /**
     * U02: Begins a saved-recording playback session and returns the monotonic opaque PiP owner
     * token owned by [HostLifecycleCoordinator]. Native hosts (e.g. Swift AVPlayer PiP delegates)
     * echo this exact token into [onPictureInPictureStoppedWhileBackgrounded].
     */
    fun beginSavedRecordingPipSession(): Long {
        val token = hostLifecycle.beginSavedRecordingSession()
        stopGuidePreview()
        singlePlayback.syncLocalPlaybackActivityGate()
        reminders.syncForegroundReminderHandler()
        if (uiStateHolder.value.activeReminderBanner != null) {
            dismissReminderBanner(acknowledge = false)
        }
        return token
    }

    /** U02: Returns the active opaque saved-recording PiP owner token, or `0L` when inactive. */
    fun currentSavedRecordingPipToken(): Long = hostLifecycle.currentSavedRecordingPipToken()

    val savedRecordingPlaying: StateFlow<Boolean> get() = hostLifecycle.savedRecordingPlaying

    fun setSavedRecordingPlaying(playing: Boolean) = hostLifecycle.setSavedRecordingPlaying(playing)

    fun tuneActiveReminderBanner() = reminders.tuneActiveReminderBanner()

    fun scheduleReminder(
        title: String,
        subtitle: String,
        channelId: String,
        gameId: String,
        triggerEpochSec: Long,
    ) = reminders.scheduleReminder(title, subtitle, channelId, gameId, triggerEpochSec)

    fun cancelReminder(reminderId: String) = reminders.cancelReminder(reminderId)

    fun handleReminderDeepLink(
        reminderId: String,
        channelId: String = "",
        gameId: String = "",
        expectedTriggerEpochSec: Long? = null,
    ) = deepLinks.handleReminderDeepLink(reminderId, channelId, gameId, expectedTriggerEpochSec)
    fun handleDeepLinkChannel(channelId: String) = deepLinks.handleDeepLinkChannel(channelId)
    fun handleDeepLinkReplay(replayId: String) = deepLinks.handleDeepLinkReplay(replayId)
    fun handleDeepLinkRecording(recordingId: String) = deepLinks.handleDeepLinkRecording(recordingId)
    fun handleDeepLinkCatchup(channelId: String, startEpochSec: Long) = deepLinks.handleDeepLinkCatchup(channelId, startEpochSec)
    fun openPlexDeepLink(serverMachineId: String, ratingKey: String) = deepLinks.openPlexDeepLink(serverMachineId, ratingKey)
    fun handleDeepLinkOfflineVod(downloadId: String) = deepLinks.handleDeepLinkOfflineVod(downloadId)

    fun configureDeviceFormFactor(isTv: Boolean, pipSupported: Boolean) = navigation.configureDeviceFormFactor(isTv, pipSupported)

    // ==================== NAVIGATION, ONBOARDING & PARENTAL SESSION ====================

    fun selectSection(section: NavSection) {
        navigation.selectSection(section, multiViewChannels = null)
        if (section == NavSection.HOME) {
            val st = uiStateHolder.value
            if (!st.isProfileSelectionRequired && (hasPotentialWorkCopyInputs(st) || st.enabledModules.localMedia)) {
                scheduleUnifiedWorkCopyGroupsRefresh()
            }
        }
    }
    internal fun selectSection(section: NavSection, multiViewChannels: List<ChannelEntity>?) =
        navigation.selectSection(section, multiViewChannels)
    fun selectSportsSubTab(tab: SportsSubTab) = navigation.selectSportsSubTab(tab)
    fun selectBucket(bucket: String?) = navigation.selectBucket(bucket)
    fun setTvGuideGridMode(gridMode: Boolean) = navigation.setTvGuideGridMode(gridMode)
    fun setTvGuideFavoritesOnly(favOnly: Boolean) = navigation.setTvGuideFavoritesOnly(favOnly)
    fun setShowUnhealthyFeeds(show: Boolean) = navigation.setShowUnhealthyFeeds(show)
    fun consumePendingDirectoryFocusRestore() = navigation.consumePendingDirectoryFocusRestore()
    fun openOnboardingWizard(startStep: Int = 0) = navigation.openOnboardingWizard(startStep)
    fun openOnboardingWizard(step: OnboardingStepKind) = navigation.openOnboardingWizard(step)
    fun openChannelSearch(query: String) = navigation.openChannelSearch(query)
    fun clearGuideSearchQuery() = navigation.clearGuideSearchQuery()
    fun consumeGuideSearchRequest() = navigation.consumeGuideSearchRequest()
    fun focusChannelInGuide(channelId: String) = navigation.focusChannelInGuide(channelId)
    fun finishOnboarding() = navigation.finishOnboarding()

    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity = catalog.resolveAuthoritativeChannel(channel)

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

    /** Whether a reminder for this channel may be shown to the active profile under the current rules. */
    fun isReminderChannelAllowed(channelId: String): Boolean = parentalSession.allowsChannelIdWithPrefs(channelId)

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
    fun unlockParentalWithBiometric() = parentalSession.unlockParentalWithBiometric()
    fun changeParentRules(rules: ParentRules) = parentalSession.changeParentRules(rules)
    fun disableParentalControls() = parentalSession.disableParentalControls()
    fun lockParentalControls() = parentalSession.lockParentalControls()
    internal fun lockParentalControls(preserveAllowedPlayback: Boolean = false) =
        parentalSession.lockParentalControls(preserveAllowedPlayback)

    // ==================== EPG, GUIDE & SEARCH ====================

    @Throws(Exception::class)
    suspend fun loadProgramsForWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = epgGuide.loadProgramsForWindow(channels, windowStartSec, windowEndSec)

    fun refreshGuideHealth() = epgGuide.refreshGuideHealth()

    /**
     * Records a runtime artwork HTTP/decode failure for a channel logo, deduplicated per
     * `channelId` for the current session so repeated Compose/SwiftUI recompositions never
     * inflate [LogoDiagnosticsSummary.logoLoadFailureCount].
     */
    fun onChannelLogoLoadFailed(channelId: String, sourceId: String = "") {
        val cleanChannelId = channelId.trim()
        val resolvedSourceId = sourceId.trim().ifBlank {
            catalogProjection.enabledChannelsById[cleanChannelId]?.sourceId
                ?: uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == cleanChannelId }?.sourceId
                ?: ""
        }
        val dedupKey = cleanChannelId.ifBlank { "__source__:$resolvedSourceId" }
        if (dedupKey.isBlank()) return
        val added = synchronized(logoFailureLock) {
            val bucket = failedLogoChannelIdsBySource.getOrPut(resolvedSourceId) { LinkedHashSet() }
            if (dedupKey in bucket || trackedLogoFailureChannelCount >= MAX_TRACKED_LOGO_FAILURE_CHANNELS) {
                false
            } else {
                bucket.add(dedupKey)
                trackedLogoFailureChannelCount += 1
                true
            }
        }
        if (added) {
            applySessionLogoLoadFailuresToUiState()
        }
    }

    /** Alias for source-first callers recording a deduplicated channel logo HTTP/decode failure. */
    fun recordChannelLogoLoadFailure(sourceId: String, channelId: String = "") {
        onChannelLogoLoadFailed(channelId = channelId, sourceId = sourceId)
    }

    fun sessionLogoLoadFailureCount(sourceId: String? = null): Int = synchronized(logoFailureLock) {
        if (sourceId == null) {
            trackedLogoFailureChannelCount
        } else {
            failedLogoChannelIdsBySource[sourceId.trim()]?.size ?: 0
        }
    }

    private fun applySessionLogoLoadFailuresToUiState() {
        val (countsBySource, totalFailures) = synchronized(logoFailureLock) {
            failedLogoChannelIdsBySource.mapValues { it.value.size } to trackedLogoFailureChannelCount
        }
        if (totalFailures <= 0) return
        uiStateHolder.update { cur ->
            var bySourceChanged = false
            val nextBySource = LinkedHashMap(cur.guideHealthBySource)
            for ((srcId, count) in countsBySource) {
                if (srcId.isBlank() || count <= 0) continue
                val existing = nextBySource[srcId]
                val prevDiag = existing?.logoDiagnostics ?: LogoDiagnosticsSummary()
                if (count > prevDiag.logoLoadFailureCount) {
                    val base = existing ?: SourceGuideHealthEntry(
                        sourceId = srcId,
                        sourceName = cur.sources.firstOrNull { it.id == srcId }?.name.orEmpty(),
                    )
                    nextBySource[srcId] = base.copy(
                        logoDiagnostics = prevDiag.copy(logoLoadFailureCount = count),
                    )
                    bySourceChanged = true
                }
            }
            val enabledSourceIds = cur.sources.asSequence().filter { it.enabled }.map { it.id }.toSet()
            val summedBySource = if (enabledSourceIds.isEmpty()) {
                nextBySource.values.sumOf { it.logoDiagnostics.logoLoadFailureCount }
            } else {
                nextBySource.entries
                    .filter { it.key in enabledSourceIds }
                    .sumOf { it.value.logoDiagnostics.logoLoadFailureCount }
            }
            val aggregateFailures = maxOf(
                cur.guideHealth.logoDiagnostics.logoLoadFailureCount,
                summedBySource,
                totalFailures,
            )
            val nextGuideHealth = if (aggregateFailures != cur.guideHealth.logoDiagnostics.logoLoadFailureCount) {
                cur.guideHealth.copy(
                    logoDiagnostics = cur.guideHealth.logoDiagnostics.copy(
                        logoLoadFailureCount = aggregateFailures,
                    ),
                )
            } else {
                cur.guideHealth
            }
            if (!bySourceChanged && nextGuideHealth == cur.guideHealth) {
                cur
            } else {
                cur.copy(
                    guideHealth = nextGuideHealth,
                    guideHealthBySource = if (bySourceChanged) nextBySource else cur.guideHealthBySource,
                )
            }
        }
    }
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

    suspend fun searchGuideProgramsAndLiveNow(
        query: String,
        includeCatchupDays: Int = 7,
        programLimit: Int = 150,
        liveLimit: Int = 60,
    ): GuideCombinedSearchResult = epgGuide.searchGuideProgramsAndLiveNow(query, includeCatchupDays, programLimit, liveLimit)

    suspend fun searchGuideChannels(query: String, limit: Int = 80): List<ChannelEntity> =
        epgGuide.searchGuideChannels(query, limit)

    suspend fun browseGuideChannels(query: String): List<ChannelEntity> = epgGuide.browseGuideChannels(query)

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> =
        epgGuide.searchEpgChannels(query, limit)

    // ==================== CATALOG, FAVORITES & CHANNEL PREFS ====================

    fun toggleFavorite(channelId: String, channelTitle: String = "") =
        catalogProjection.toggleFavorite(channelId, channelTitle)
    fun moveFavoriteOrder(channelId: String, delta: Int) = catalogProjection.moveFavoriteOrder(channelId, delta)
    fun toggleGroupHidden(groupKey: String) = catalogProjection.toggleGroupHidden(groupKey)
    fun setGroupsHidden(groupKeys: Set<String>, hidden: Boolean) = catalogProjection.setGroupsHidden(groupKeys, hidden)
    fun restoreGroupPrefsSnapshot(snapshot: Map<String, GroupPrefEntity>) = catalogProjection.restoreGroupPrefsSnapshot(snapshot)
    fun acceptSuggestedEpgOffset(sourceId: String, offsetMinutes: Int) = sync.acceptSuggestedEpgOffset(sourceId, offsetMinutes)
    fun dismissSuggestedEpgOffset(sourceId: String) = sync.dismissSuggestedEpgOffset(sourceId)
    fun moveGroupOrder(groupKey: String, delta: Int) = catalogProjection.moveGroupOrder(groupKey, delta)
    suspend fun showHiddenChannels(profileId: String, channelIds: List<String>): List<String> =
        catalogProjection.showHiddenChannels(profileId, channelIds)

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
    fun getSourceFilterDsl(sourceId: String): String = sync.sourceFilterExpression(sourceId)
    fun getUdpxyBaseUrl(): String = settings.getUdpxyBaseUrl()
    fun setUdpxyBaseUrl(rawUrl: String): Boolean = settings.setUdpxyBaseUrl(rawUrl)
    fun isDummyEpgFallbackEnabled(): Boolean = settings.isDummyEpgFallbackEnabled()
    fun setDummyEpgFallbackEnabled(enabled: Boolean) = settings.setDummyEpgFallbackEnabled(enabled)
    suspend fun measureStorageBreakdown(): StorageMaintenancePolicy.StorageBreakdown? = settings.measureStorageBreakdown()
    suspend fun quickCleanCaches(): StorageMaintenancePolicy.QuickCleanResult? = settings.quickCleanCaches()
    suspend fun runSafeVacuum(force: Boolean = false): StorageMaintenancePolicy.VacuumEligibility? = settings.runSafeVacuum(force)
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
    ): DispatcharrProbeResult =
        sync.testDispatcharrConnection(rawUrl, profile, username, password, apiUsername, apiPassword, apiToken)
    suspend fun discoverDispatcharrServers(): List<DiscoveredDispatcharr> = sync.discoverDispatcharrServers()
    suspend fun probeHdHomeRunBase(rawBase: String): HdHomeRunDiscoverInfo? = sync.probeHdHomeRunBase(rawBase)
    @Throws(Exception::class)
    suspend fun fetchSourceAvailableGroups(sourceId: String): List<SourceGroupSummary> = sync.fetchSourceAvailableGroups(sourceId)

    /** Discover groups without persisting a draft or starting the first sync. */
    @Throws(Exception::class)
    suspend fun fetchDraftSourceGroups(source: PlaylistSourceEntity, secrets: SourceSecrets): List<SourceGroupSummary> {
        val state = uiStateHolder.value
        check(!state.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
        val type = SourceType.fromString(source.sourceType)
        require(type != SourceType.DISPATCHARR)
        return syncRepository.fetchAvailableGroupsForSource(
            source,
            StreamUrlResolver.sanitizeSecretsForSourceType(type, secrets),
            state.defaultUserAgent,
        )
    }

    fun sourceWithIncludedGroups(source: PlaylistSourceEntity, groups: List<String>): PlaylistSourceEntity =
        source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(groups))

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
    fun saveSourceWithFilterAndSync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        filterExpression: String,
        onSaved: (Boolean) -> Unit,
    ) = sync.saveSourceWithFilterAndSync(source, secrets, filterExpression, onSaved)
    fun deleteSource(sourceId: String) = sync.deleteSource(sourceId)
    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) = sync.toggleSourceEnabled(source, enabled)

    /** Adds the tuner channels of the signed-in Jellyfin server as a source, or turns that source off. */
    fun setJellyfinLiveTvEnabled(enabled: Boolean) =
        sync.setJellyfinLiveTvEnabled(enabled, serverName = uiStateHolder.value.jellyfin.serverName)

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
    suspend fun openDispatcharrPlayback(
        rec: DispatcharrServerRecording,
        profileId: String,
        restart: Boolean,
    ): DispatcharrPlayback? = dvr.openDispatcharrPlayback(rec, profileId, restart)
    fun saveDispatcharrProgress(
        session: DispatcharrPlayback,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
        restart: Boolean = false,
    ) = dvr.saveDispatcharrProgress(session, positionMs, durationMs, ended, restart)
    fun isDispatcharrPlaybackCurrent(session: DispatcharrPlayback): Boolean =
        dvr.isDispatcharrPlaybackCurrent(session)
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
    fun updateAutoDvrRule(
        id: String,
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return
        dvr.updateAutoDvrRule(id, label, ruleType, matchQuery, channelId, prePad, postPad)
    }
    fun saveRecurringRule(
        id: String?,
        label: String,
        channelId: String,
        recurrenceRules: List<String>,
        startMinutes: Int,
        durationMinutes: Int,
        prePad: Int,
        postPad: Int,
    ) {
        if (!uiStateHolder.value.enabledModules.effectiveDvr) return
        dvr.saveRecurringRule(id, label, channelId, recurrenceRules, startMinutes, durationMinutes, prePad, postPad)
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
    ) = dvr.saveSmbDvrConfig(enabled, host, share, subdir, username, password, keepExistingPassword, domain, allowUnencryptedSmb2Fallback)
    fun testSmbDvrConnection(
        host: String = uiStateHolder.value.smbDvr.host,
        share: String = uiStateHolder.value.smbDvr.share,
        subdir: String = uiStateHolder.value.smbDvr.subdir,
        username: String = uiStateHolder.value.smbDvr.username,
        password: String = "",
        keepExistingPassword: Boolean = true,
        domain: String = uiStateHolder.value.smbDvr.domain,
        allowUnencryptedSmb2Fallback: Boolean = uiStateHolder.value.smbDvr.allowUnencryptedSmb2Fallback,
    ) = dvr.testSmbDvrConnection(host, share, subdir, username, password, keepExistingPassword, domain, allowUnencryptedSmb2Fallback)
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

    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? =
        singlePlayback.getSavedWatchProgress(itemType, itemId)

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
    fun jumpToLiveEdgeSinglePlayer() = singlePlayback.jumpToLiveEdgeSinglePlayer()
    fun shouldContinueBackgroundLiveAudio(): Boolean = singlePlayback.shouldContinueBackgroundLiveAudio()
    fun toggleBackgroundLiveAudioPause(): Boolean = singlePlayback.toggleBackgroundLiveAudioPause()
    fun stopBackgroundLiveAudio() = singlePlayback.stopBackgroundLiveAudio()
    fun cycleAspectMode() = singlePlayback.cycleAspectMode()
    fun refreshTrackOptions(slotIndex: Int = 0) = singlePlayback.refreshTrackOptions(slotIndex)
    fun selectAudioTrack(option: MediaTrackOption) = singlePlayback.selectAudioTrack(option)
    fun selectSubtitleTrack(option: MediaTrackOption?) = singlePlayback.selectSubtitleTrack(option)
    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) = singlePlayback.switchSinglePlayerDecoder(mode)
    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) =
        singlePlayback.retryCurrentStream(forceSoftwareDecoder, resumePlayback)
    fun onConnectivityRestored() = singlePlayback.recovery.onConnectivityRestored()
    fun tryNextBackupFeed() = singlePlayback.tryNextBackupFeed()
    fun resolveCurrentPlaybackRequestCandidates(
        target: ActivePlaybackTarget?,
    ): Pair<List<ResolvedPlaybackRequest>, String>? = singlePlayback.resolveCurrentPlaybackRequestCandidates(target)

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

    fun addGameToMultiView(game: GameEventItem, feedIndex: Int) = playback.addGameToMultiView(game, feedIndex)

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
    fun setMultiViewLayoutPreset(preset: MultiViewLayoutPreset) = multiView.setMultiViewLayoutPreset(preset)
    fun focusAndZoomTileZeroRebuffer(tileIndex: Int, toggleZoom: Boolean = true) =
        multiView.focusAndZoomTileZeroRebuffer(tileIndex, toggleZoom)
    fun swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int) =
        multiView.swapFocusBetweenTilesZeroRebuffer(targetTileIndex)
    fun clearTileZoomZeroRebuffer() = multiView.clearTileZoomZeroRebuffer()
    fun visiblePositions(channels: List<ChannelEntity>): Map<String, Int> = catalogProjection.visiblePositions(channels)
    fun visibleChannel(channelId: String, state: MainUiState): ChannelEntity? = catalogProjection.visibleChannel(channelId, state)
    fun lookupEnabledChannelById(channelId: String): ChannelEntity? =
        catalogProjection.rawEnabledChannelsById[channelId]
            ?: catalogProjection.enabledChannelsById[channelId]
            ?: uiStateHolder.value.allEnabledChannels.firstOrNull { it.channelId == channelId }

    fun liveMatchOptionsForTilePicker(): List<GameEventItem> = multiView.liveMatchOptionsForTilePicker()
    fun assignLiveMatchToTile(slotIndex: Int, game: GameEventItem, feedIndex: Int = 0): Boolean =
        multiView.assignLiveMatchToTile(slotIndex, game, feedIndex)
    fun pickLiveMatchToTile(slotIndex: Int, game: GameEventItem, feedIndex: Int, onAccepted: () -> Unit) =
        multiView.pickLiveMatchToTile(slotIndex, game, feedIndex, onAccepted)
    fun pickChannelToTile(slotIndex: Int, channel: ChannelEntity, onAccepted: () -> Unit) =
        multiView.pickChannelToTile(slotIndex, channel, onAccepted)
    fun cancelTilePick(slotIndex: Int) = multiView.cancelTilePick(slotIndex)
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
    fun setCaptionStyle(style: CaptionStylePrefs) = uxPersonalization.setCaptionStyle(style)
    fun setVodCaptionOffsetMs(offsetMs: Long) = uxPersonalization.setVodCaptionOffsetMs(offsetMs)
    fun resetCaptionStyle() = uxPersonalization.resetCaptionStyle()
    fun setShowStatsForNerds(show: Boolean) = settings.setShowStatsForNerds(show)
    fun toggleStatsForNerds() = settings.toggleStatsForNerds()
    fun setBgAudioEnabled(enabled: Boolean) = settings.setBgAudioEnabled(enabled)
    fun setParentalIdleRelockMinutes(minutes: Int) = settings.setParentalIdleRelockMinutes(minutes)
    fun setBiometricParentalEnabled(enabled: Boolean) = settings.setBiometricParentalEnabled(enabled)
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
    fun setPlaybackEnginePreference(pref: PlaybackEnginePreference, channelId: String? = null) {
        settings.setPlaybackEnginePreference(pref, channelId)
    }
    fun changePlaybackEnginePreference(pref: PlaybackEnginePreference, channelId: String?): Boolean =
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
    fun startPhoneRemote() = lan.startPhoneRemote()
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

    @Throws(Exception::class)
    suspend fun importDecodedBackup(
        decoded: DialbirdBackupPayload,
        allowPlaintextCredentials: Boolean = false,
    ): String = backupRestore.importDecodedBackup(decoded, allowPlaintextCredentials)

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

    fun onPictureInPictureStoppedWhileBackgrounded(generation: Long? = null) =
        hostLifecycle.onPictureInPictureStoppedWhileBackgrounded(generation)

    /** H42: Desktop window focus hook to re-race stale Plex routes after roaming/sleep without full foreground reset. */
    fun onHostWindowRefocused() {
        jellyfin.flushOfflineProgress()
        plexController.onForeground()
    }
    fun setHostWindowHidden(hidden: Boolean, playbackVisibleElsewhere: Boolean = false) =
        hostLifecycle.setHostWindowHidden(hidden, playbackVisibleElsewhere)
    fun onHostWindowHiddenToTray(playbackVisibleElsewhere: Boolean = false): Boolean =
        hostLifecycle.onHostWindowHiddenToTray(playbackVisibleElsewhere)
    fun onHostWindowShownFromTray() = hostLifecycle.onHostWindowShownFromTray()
    suspend fun runInProcessPeriodicRefresh(allowWhileBusy: Boolean): PeriodicRefreshOutcome =
        hostLifecycle.runInProcessPeriodicRefresh(allowWhileBusy)
    suspend fun flushShutdownWatchProgress(timeoutMs: Long = 1_500L) {
        withContext(mainImmediate) {
            singlePlayback.persistActiveNonLiveProgress()
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { singlePlayback.awaitPendingWatchProgressWrites() }
        }
    }

    suspend fun flushShutdownStopReports(timeoutMs: Long = 1_500L) = hostLifecycle.flushShutdownStopReports(timeoutMs)
    fun onCleared() = hostLifecycle.onCleared()

    internal suspend fun awaitDetachedShutdownWork() {
        jellyfin.awaitShutdownStop()
        plexController.awaitShutdownStop()
    }

    // ==================== ON-DEMAND: IPTV VOD, JELLYFIN & PLEX ====================

    fun jellyfinServerOrigin(): ParsedHttpUrl? = jellyfin.jellyfinServerOrigin()
    /** Select the searched source even when a different provider or local shelf is still open. */
    fun openOnDemandSearch(query: String): Boolean {
        val st = uiStateHolder.value
        if (!st.showOnDemandTab || query.isBlank()) return false
        val sourceKey = when {
            st.enabledModules.plex && st.plex.isConfigured -> "plex"
            st.enabledModules.jellyfin && st.jellyfin.isConfigured -> "jellyfin"
            st.enabledModules.iptvVod && st.iptvVodEnabled ->
                st.vodCapableSources.firstOrNull { it.id == st.iptvVod.selectedSourceId }?.id
                    ?: st.vodCapableSources.firstOrNull()?.id ?: return false
            else -> return false
        }
        selectOnDemandSource(sourceKey)
        selectSection(NavSection.VOD_LIBRARY)
        when (sourceKey) {
            "plex" -> searchPlex(query)
            "jellyfin" -> updateJellyfinSearchQuery(query)
            else -> updateIptvVodSearchQuery(query)
        }
        uiStateHolder.update { it.copy(onDemandSearchRevision = it.onDemandSearchRevision + 1) }
        return true
    }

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

    /** LAN servers to offer in the sign-in form. Picking one only fills in its address. */
    @Throws(Exception::class)
    suspend fun discoverJellyfinServers(): List<JellyfinDiscoveredServer> {
        if (!uiStateHolder.value.enabledModules.jellyfin) return emptyList()
        return jellyfin.discoverServers()
    }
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

    fun startPlexPinAuth() = plex.startPinAuth()
    fun cancelPlexAuth() = plex.cancelAuth()
    fun loadPlexHomeUsers() = plex.loadHomeUsers()

    @Throws(Exception::class)
    suspend fun switchPlexHomeUser(userUuid: String, pin: String? = null): Boolean =
        plex.switchHomeUser(userUuid, pin)

    @Throws(Exception::class)
    suspend fun configurePlexServerManually(
        baseUrl: String,
        token: String,
        serverName: String = "",
        machineId: String = "",
        allowSmbDirectPath: Boolean? = null,
        smbHostOverride: String? = null,
    ): Boolean = plex.configureServerManually(baseUrl, token, serverName, machineId, allowSmbDirectPath, smbHostOverride)

    fun upsertPlexSmbMapping(mapping: PlexSmbPathMapping) = plex.upsertSmbMapping(mapping)
    fun removePlexSmbMapping(mappingIdOrPrefix: String) = plex.removeSmbMapping(mappingIdOrPrefix)

    @Throws(Exception::class)
    suspend fun updatePlexSmbCredentialsAndGet(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ): PlexConfig? = plex.updateSmbCredentialsAndGet(
        allowSmbDirectPath, smbHostOverride, smbUsername, smbPassword,
        keepExistingPassword, smbDomain, smbAllowUnencryptedSmb2Fallback,
    )

    fun setPlexPreferredPlaybackMode(mode: PlexPlaybackMode) = plex.setPreferredPlaybackMode(mode)
    fun setPlexRemoteMaxBitrateKbps(kbps: Int) = plex.setRemoteMaxBitrateKbps(kbps)
    fun setPlexTranscodeMaxBitrateKbps(kbps: Int) = plex.setTranscodeMaxBitrateKbps(kbps)
    fun disconnectPlex() = plex.disconnect()
    fun generateQrMatrix(url: String, sizePx: Int = 240): QrMatrix? =
        resolvedLanPlatform.generateQrMatrix(url, sizePx)
    fun racePlexEndpoints(forceRefresh: Boolean = false) = plex.raceEndpoints(forceRefresh)
    fun onNetworkConnectivityChanged() {
        IptvHttpClient.clearDnsCaches()
        jellyfin.flushOfflineProgress()
        if (!uiStateHolder.value.enabledModules.plex) return
        plexController.onNetworkConnectivityChanged()
    }
    suspend fun observeVisiblePlexHome() = plex.observeVisibleHome()
    fun loadPlexHomeHubs(forceRefresh: Boolean = false) = plex.loadHomeHubs(forceRefresh)
    fun selectPlexSection(sectionKey: String?) = plex.selectSection(sectionKey)
    fun loadPlexSectionItems(sectionKey: String, limit: Int = 60, offset: Int = 0) = plex.loadSectionItems(sectionKey, limit, offset)
    fun loadPlexChildren(ratingKey: String) = plex.loadChildren(ratingKey)
    fun openPlexItemDetail(item: PlexMediaItem) = plex.openItemDetail(item)
    fun dismissPlexDetail() = plex.dismissDetail()
    fun searchPlex(query: String) = plex.search(query)

    @Throws(Exception::class)
    suspend fun setJellyfinItemWatched(item: JellyfinItem, watched: Boolean): Boolean =
        jellyfin.setItemWatched(item, watched)

    @Throws(Exception::class)
    suspend fun setPlexItemWatched(item: PlexMediaItem, watched: Boolean): Boolean =
        plex.setItemWatched(item, watched)

    fun enqueuePlexDownload(
        item: PlexMediaItem,
        mode: PlexDownloadMode = PlexDownloadMode.ORIGINAL,
        onSettled: () -> Unit = {},
    ) = plex.enqueueDownload(item, mode, onSettled)

    @Throws(Exception::class)
    suspend fun upsertPlexSmartRule(rule: PlexDownloadRuleEntity) = plex.upsertSmartRule(rule)

    @Throws(Exception::class)
    suspend fun deletePlexSmartRule(
        profileId: String = uiStateHolder.value.activeProfile.id,
        serverMachineId: String,
        seriesRatingKey: String,
    ) = plex.deleteSmartRule(profileId, serverMachineId, seriesRatingKey)

    fun changeActivePlexPlaybackMode(mode: PlexPlaybackMode) = plex.changeActivePlaybackMode(mode)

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
    ) = plex.openPlayback(
        item, nextEpisode, episodeQueue, startOver, modeOverride,
        overrideStartPositionMs, selectedAudioStreamId, selectedSubtitleStreamId, automaticSubtitles,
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

    suspend fun createProfile(
        name: String,
        avatarColor: String = "#38BDF8",
        isKidsProfile: Boolean = false,
        allowedGroupsJson: String? = null,
        countryFilterJson: String? = null,
        pin: String? = null,
        plexHomeUserUuid: String? = null,
    ): UserProfileEntity =
        profileController.createProfile(name, avatarColor, isKidsProfile, allowedGroupsJson, countryFilterJson, pin, plexHomeUserUuid)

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
    ): UserProfileEntity? {
        val caller = currentCoroutineContext()[Job]
        caller?.ensureActive()
        val handover = parentScope.async(mainImmediate, start = CoroutineStart.LAZY) {
            caller?.ensureActive()
            profileController.updateProfile(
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
        }
        jobs.track(handover)
        return handover.await()
    }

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
        sourceId, itemKind, itemId, title, streamRef, subtitle, posterUrl, seriesId, seasonNumber, episodeNumber, containerExt,
    )
    fun enqueueIptvVodDownload(item: VodCatalogItem, episode: VodEpisodeItem? = null): String =
        singlePlayback.mediaPipelines.enqueueIptvVodDownload(item, episode)
    fun downloadActiveIptvVodItem(): Boolean = singlePlayback.mediaPipelines.downloadActiveIptvVodItem()
    fun enqueueJellyfinDownload(item: JellyfinItem) = singlePlayback.mediaPipelines.enqueueJellyfinDownload(item)
    fun pauseVodDownload(downloadId: String) = vodDownloadController.pauseVodDownload(downloadId, userInitiated = true)
    fun resumeVodDownload(downloadId: String) = vodDownloadController.resumeVodDownload(downloadId)
    fun deleteVodDownload(downloadId: String) = vodDownloadController.deleteVodDownload(downloadId)
    fun playOfflineDownload(downloadId: String) = vodDownloadController.playOfflineDownload(downloadId)

    fun setTmdbReadToken(token: String) = uxPersonalization.setTmdbReadToken(token)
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
    suspend fun testUserSyncConnectionNow(): Boolean = userSync.testUserSyncConnectionNow()
    fun syncNowWithUserRemote() = userSync.syncNowWithUserRemote()
    suspend fun syncNowWithUserRemoteAsync(): UserSyncResult = userSync.syncNowWithUserRemoteAsync()
    suspend fun confirmPendingParentalRelaxationSync(
        authPin: String? = null,
        reviewId: Long = uiState.value.userSyncStatus.pendingParentalReviewId,
    ): UserSyncResult = userSync.confirmPendingParentalRelaxationSync(authPin, reviewId)
    fun dismissPendingParentalRelaxationSync(reviewId: Long) = userSync.dismissPendingParentalRelaxationSync(reviewId)

    fun setShowFormatBadges(enabled: Boolean) = uxPersonalization.setShowFormatBadges(enabled)
    fun setSubUseMargins(enabled: Boolean) = uxPersonalization.setSubUseMargins(enabled)
    fun setSimpleTvMode(enabled: Boolean) = uxPersonalization.setSimpleTvMode(enabled)
    fun setRewindOnResumeSec(seconds: Int) = uxPersonalization.setRewindOnResumeSec(seconds)
    fun setWatchedThresholdPercent(percent: Int) = uxPersonalization.setWatchedThresholdPercent(percent)
    fun setHideUnstartedEpisodeSpoilers(enabled: Boolean) = uxPersonalization.setHideUnstartedEpisodeSpoilers(enabled)
    fun setDohSettings(enabled: Boolean, provider: DohProvider) = uxPersonalization.setDohSettings(enabled, provider)
    fun setDohSettings(enabled: Boolean, providerId: String) = uxPersonalization.setDohSettings(enabled, providerId)
    fun setIntroDbEnabled(enabled: Boolean) = uxPersonalization.setIntroDbEnabled(enabled)
    fun setOfflineMaxStorageGb(gb: Int) = settings.setOfflineMaxStorageGb(gb)
    fun setPictureAdjustments(adjustments: PictureAdjustments) = settings.setPictureAdjustments(adjustments)
    fun setPictureCompareOriginal(compare: Boolean) = settings.setPictureCompareOriginal(compare)
    fun resetPictureAdjustments() = settings.resetPictureAdjustments()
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

    fun isInVodWatchlist(itemId: String, kind: String, sourceId: String = ""): Boolean =
        uxPersonalization.isInVodWatchlist(itemId, kind, sourceId)
    fun isInVodWatchlist(itemKey: String): Boolean = uxPersonalization.isInVodWatchlist(itemKey)
    fun toggleVodWatchlist(item: VodWatchlistItem): Boolean = watchlist.toggleVodWatchlist(item)
    fun isInJellyfinWatchlist(item: JellyfinItem): Boolean = watchlist.isInJellyfinWatchlist(item)
    fun toggleJellyfinWatchlist(item: JellyfinItem, posterUrl: String): Boolean = watchlist.toggleJellyfinWatchlist(item, posterUrl)
    fun toggleVodWatchlist(
        itemId: String,
        itemKind: String,
        sourceId: String = "",
        title: String = "",
        posterUrl: String = "",
        year: String = "",
    ): Boolean = watchlist.toggleVodWatchlist(itemId, itemKind, sourceId, title, posterUrl, year)

    fun toggleFollowProgramme(
        title: String,
        channelId: String? = null,
        channelName: String? = null,
        notifyBeforeMinutes: Int = 10,
        notifyEnabled: Boolean = true,
        autoRecord: Boolean = false,
    ): FollowedProgrammeRule? =
        uxPersonalization.toggleFollowProgramme(title, channelId, channelName, notifyBeforeMinutes, notifyEnabled, autoRecord)
    fun removeFollowedProgramme(id: String) = uxPersonalization.removeFollowedProgramme(id)

    fun computeUnifiedContinueWatching(state: MainUiState = uiStateHolder.value): List<UnifiedContinueWatchingItem> =
        catalogProjection.computeUnifiedContinueWatching(state)
    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> {
        val items = catalogProjection.refreshUnifiedContinueWatching()
        val st = uiStateHolder.value
        if (!st.isProfileSelectionRequired && (hasPotentialWorkCopyInputs(st) || st.unifiedWorkCopyGroups.isNotEmpty())) {
            scheduleUnifiedWorkCopyGroupsRefresh()
        }
        return items
    }
    fun openUnifiedContinueWatchingItem(item: UnifiedContinueWatchingItem, startOver: Boolean = false) =
        uxPersonalization.openUnifiedContinueWatchingItem(item, startOver)

    // ==================== WAVE 2B HUB INTEGRATIONS (T01, P01, D01, S01, S03/S04/P03, G01, G02) ====================

    /** T01: Accepts a guide feed that was held by the shrink guard so future syncs adopt the new baseline. */
    @Throws(Exception::class)
    suspend fun acceptHeldGuideFeed(sourceId: String, feedKey: String = "*") =
        sync.acceptHeldGuideFeed(sourceId, feedKey)

    /** P01: Confirms playing the downloaded alternate Plex version without changing the pinned edition. */
    fun confirmPlayPlexOfflineAlternate() =
        singlePlayback.mediaPipelines.confirmPlayPlexOfflineAlternate()

    /** P01: Dismisses the pending offline alternate Plex version prompt. */
    fun dismissPlexOfflineAlternatePrompt() =
        singlePlayback.mediaPipelines.dismissPlexOfflineAlternatePrompt()

    /** S01: Reads personalization store health and publishes damage / recoverable counts into [MainUiState]. */
    fun refreshPersonalizationHealth(): PersonalizationHealthState {
        val watchResult = UxPreferencesStore.readVodWatchlistResult(prefs)
        val followResult = UxPreferencesStore.readFollowedProgrammesResult(prefs)
        val watchDamaged = watchResult.isDamaged
        val followDamaged = followResult.isDamaged
        val watchRecoverable = watchResult.recoverableItemCount
        val followRecoverable = followResult.recoverableItemCount
        val canKeepWatchlist = watchResult.canKeepRecoverableBase
        val canKeepFollowed = followResult.canKeepRecoverableBase
        val parts = buildList {
            if (watchDamaged) {
                add(
                    if (watchRecoverable > 0) "Watchlist damaged ($watchRecoverable recoverable)"
                    else "Watchlist data damaged",
                )
            }
            if (followDamaged) {
                add(
                    if (followRecoverable > 0) "Followed programmes damaged ($followRecoverable recoverable)"
                    else "Followed programmes data damaged",
                )
            }
        }
        val health = PersonalizationHealthState(
            watchlistDamaged = watchDamaged,
            watchlistRecoverableCount = watchRecoverable,
            followedDamaged = followDamaged,
            followedRecoverableCount = followRecoverable,
            message = parts.joinToString("; "),
            canKeepRecoverableWatchlist = canKeepWatchlist,
            canKeepRecoverableFollowed = canKeepFollowed,
            watchlistRecoveryTruncated = UxPreferencesStore.isVodWatchlistRecoveryTruncated(prefs),
            followedRecoveryTruncated = UxPreferencesStore.isFollowedProgrammesRecoveryTruncated(prefs),
        )
        uiStateHolder.update { cur ->
            if (cur.personalizationHealth == health) cur else cur.copy(personalizationHealth = health)
        }
        return health
    }

    /**
     * S01: Explicitly repairs damaged watchlist and/or followed-programme stores independently per store
     * so keeping a readable base on one store can never wipe an unreadable base on the other.
     */
    fun repairPersonalizationPerStore(
        repairWatchlist: Boolean,
        keepWatchlistBase: Boolean,
        repairFollowed: Boolean,
        keepFollowedBase: Boolean,
    ): PersonalizationHealthState {
        if (uiStateHolder.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return uiStateHolder.value.personalizationHealth
        }
        var repairedAny = false
        var refusedUnreadable = false
        if (repairWatchlist) {
            try {
                UxPreferencesStore.repairVodWatchlistStore(prefs, keepRecoverableBase = keepWatchlistBase)
                repairedAny = true
            } catch (_: CorruptPersonalizationStoreException) {
                refusedUnreadable = true
            }
        }
        if (repairFollowed) {
            try {
                UxPreferencesStore.repairFollowedProgrammesStore(prefs, keepRecoverableBase = keepFollowedBase)
                repairedAny = true
            } catch (_: CorruptPersonalizationStoreException) {
                refusedUnreadable = true
            }
        }
        if (repairedAny) {
            bootstrap.reloadUxAndProfilePrefs(uiStateHolder.value.activeProfile.id)
        } else if (refusedUnreadable) {
            val latestHealth = refreshPersonalizationHealth()
            showToast(latestHealth.message.ifBlank { str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH) })
            return latestHealth
        }
        return refreshPersonalizationHealth()
    }

    /**
     * S01: Backwards-compatible repair wrapper delegating safely to [repairPersonalizationPerStore].
     * When [keepRecoverableBase] is `true`, only stores with a readable base are repaired; unreadable
     * stores are left untouched rather than silently wiped to empty.
     */
    fun repairPersonalizationStore(
        watchlist: Boolean,
        followed: Boolean,
        keepRecoverableBase: Boolean,
    ): PersonalizationHealthState {
        val health = refreshPersonalizationHealth()
        return if (keepRecoverableBase) {
            repairPersonalizationPerStore(
                repairWatchlist = watchlist && health.canKeepRecoverableWatchlist,
                keepWatchlistBase = true,
                repairFollowed = followed && health.canKeepRecoverableFollowed,
                keepFollowedBase = true,
            )
        } else {
            repairPersonalizationPerStore(
                repairWatchlist = watchlist,
                keepWatchlistBase = false,
                repairFollowed = followed,
                keepFollowedBase = false,
            )
        }
    }

    private suspend fun readActiveJellyfinConfigOrNull(): JellyfinConfig? =
        withContext(ioDispatcher) {
            runCatching { jellyfinSecretStore.getJellyfinConfig() }
                .getOrNull()
                ?.takeIf { it.isConfigured }
        }

    /** S03 / S04 / P03: Refreshes profile- and server-scoped Plex + Jellyfin offline outbox entries into [MainUiState]. */
    @Throws(Exception::class)
    suspend fun refreshOutboxSyncStatus(): OutboxSyncStatus {
        val jfConfig = readActiveJellyfinConfigOrNull()
        return plexController.refreshOutboxSyncStatus(jfConfig, allowJellyfinUiFallback = false)
    }

    @Throws(Exception::class)
    suspend fun resolveOutboxConflictUseLocal(entry: PlexOfflineProgressOutboxEntity): Boolean {
        val jfConfig = readActiveJellyfinConfigOrNull()
        val ok = plexController.resolveOutboxConflictUseLocal(entry, jfConfig, allowJellyfinUiFallback = false)
        refreshOutboxSyncStatus()
        return ok
    }

    @Throws(Exception::class)
    suspend fun resolveOutboxConflictUseServer(entry: PlexOfflineProgressOutboxEntity): Boolean {
        val jfConfig = readActiveJellyfinConfigOrNull()
        val ok = plexController.resolveOutboxConflictUseServer(entry, jfConfig, allowJellyfinUiFallback = false)
        refreshOutboxSyncStatus()
        return ok
    }

    @Throws(Exception::class)
    suspend fun retryBlockedOutboxEntry(entry: PlexOfflineProgressOutboxEntity): Boolean {
        val jfConfig = readActiveJellyfinConfigOrNull()
        val ok = plexController.retryBlockedOutboxEntry(entry, jfConfig, allowJellyfinUiFallback = false)
        refreshOutboxSyncStatus()
        return ok
    }

    /** D01: Explicitly dismisses a pending/checking/ambiguous Dispatcharr booking from review. */
    @Throws(Exception::class)
    suspend fun dismissPendingDispatcharrBooking(requestId: String) {
        dvr.dismissPendingDispatcharrBooking(requestId)
        val latest = dvr.pendingDispatcharrBookings.value
        withContext(mainImmediate) {
            uiStateHolder.update { cur ->
                if (cur.pendingDispatcharrBookings == latest) cur else cur.copy(pendingDispatcharrBookings = latest)
            }
        }
    }

    /** D01: Explicitly reconciles and retries a pending Dispatcharr booking. */
    @Throws(Exception::class)
    suspend fun retryPendingDispatcharrBooking(requestId: String): String? {
        val err = dvr.retryPendingDispatcharrBooking(requestId)
        val latest = dvr.pendingDispatcharrBookings.value
        withContext(mainImmediate) {
            uiStateHolder.update { cur ->
                if (cur.pendingDispatcharrBookings == latest) cur else cur.copy(pendingDispatcharrBookings = latest)
            }
        }
        return err
    }

    /** D01: Reconciles persisted pending Dispatcharr booking intents against server recordings. */
    @Throws(Exception::class)
    suspend fun reconcilePendingDispatcharrBookings(sourceId: String? = null) {
        dvr.reconcilePendingDispatcharrBookings(sourceId)
        val latest = dvr.pendingDispatcharrBookings.value
        withContext(mainImmediate) {
            uiStateHolder.update { cur ->
                if (cur.pendingDispatcharrBookings == latest) cur else cur.copy(pendingDispatcharrBookings = latest)
            }
        }
    }

    // ---- Local Media Library (G01) ----

    private fun publishLocalMediaStateSnapshot() {
        val snap = localMediaController.state.value
        uiStateHolder.update { cur ->
            if (cur.localMedia == snap) cur else cur.copy(localMedia = snap)
        }
    }

    internal fun onLocalMediaStateUpdated() {
        publishLocalMediaStateSnapshot()
        scheduleUnifiedWorkCopyGroupsRefresh()
    }

    @Throws(Exception::class)
    suspend fun openLocalMediaSingleFile(
        platformAccessRef: String,
        displayName: String? = null,
    ): Boolean {
        val profileId = uiStateHolder.value.activeProfile.id
        val req = localMediaController.openSingleFile(
            platformAccessRef = platformAccessRef,
            displayName = displayName,
            profileId = profileId,
        )
        withContext(mainImmediate) {
            publishLocalMediaStateSnapshot()
            if (req != null) {
                singlePlayback.mediaPipelines.openLocalMediaRequest(req, startOver = false)
            }
        }
        runSuspendCatching { refreshUnifiedWorkCopyGroups() }
        return req != null
    }

    @Throws(Exception::class)
    suspend fun addLocalMediaRoot(
        platformAccessRef: String,
        displayName: String,
    ): LocalMediaRootEntity {
        val root = localMediaController.addLibraryRootAndScan(
            platformAccessRef = platformAccessRef,
            displayName = displayName,
            profileId = uiStateHolder.value.activeProfile.id,
        )
        withContext(mainImmediate) { publishLocalMediaStateSnapshot() }
        runSuspendCatching { refreshUnifiedWorkCopyGroups() }
        return root
    }

    fun scanLocalMediaRoot(rootId: String): Job =
        localMediaController.startScanRoot(rootId = rootId, profileId = uiStateHolder.value.activeProfile.id).also { job ->
            job.invokeOnCompletion {
                if (parentScope.isActive) {
                    jobs.launchTracked(parentScope, mainImmediate) {
                        onLocalMediaStateUpdated()
                    }
                }
            }
        }

    fun cancelLocalMediaScan() {
        localMediaController.cancelActiveScan()
        publishLocalMediaStateSnapshot()
    }

    @Throws(Exception::class)
    suspend fun reconnectLocalMediaRoot(
        rootId: String,
        newPlatformAccessRef: String,
        newDisplayName: String? = null,
    ): Boolean {
        val ok = localMediaController.reconnectRoot(
            rootId = rootId,
            newPlatformAccessRef = newPlatformAccessRef,
            newDisplayName = newDisplayName,
            profileId = uiStateHolder.value.activeProfile.id,
        )
        withContext(mainImmediate) { publishLocalMediaStateSnapshot() }
        runSuspendCatching { refreshUnifiedWorkCopyGroups() }
        return ok
    }

    @Throws(Exception::class)
    suspend fun forgetLocalMediaRoot(
        rootId: String,
        clearProgress: Boolean = false,
    ) {
        val activeLocal = activeTarget as? ActivePlaybackTarget.LocalMediaItem
        if (activeLocal?.rootId == rootId) {
            withContext(mainImmediate) { closeSinglePlayer(resumeGuidePreview = false) }
        }
        localMediaController.forgetRoot(
            rootId = rootId,
            profileId = uiStateHolder.value.activeProfile.id,
            clearProgress = clearProgress,
        )
        withContext(mainImmediate) { publishLocalMediaStateSnapshot() }
        runSuspendCatching { refreshUnifiedWorkCopyGroups() }
    }

    fun playLocalMediaEdition(editionId: String, startOver: Boolean = false) {
        singlePlayback.mediaPipelines.openLocalMediaEdition(editionId = editionId, startOver = startOver)
    }

    // ---- Cross-Provider Work Copy Chooser (G02) ----

    fun openUnifiedContinueWatchingCopy(copy: WorkCopyOption, startOver: Boolean = false): Boolean =
        uxPersonalization.openUnifiedContinueWatchingCopy(copy, startOver)

    @Throws(Exception::class)
    suspend fun groupWorkCopies(copyKeys: List<String>, targetGroupId: String) {
        uxPersonalization.groupWorkCopies(copyKeys, targetGroupId)
        refreshUnifiedWorkCopyGroups()
    }

    @Throws(Exception::class)
    suspend fun ungroupWorkCopy(copyKey: String) {
        uxPersonalization.ungroupWorkCopy(copyKey)
        refreshUnifiedWorkCopyGroups()
    }

    @Throws(Exception::class)
    suspend fun resetWorkCopyGroupingOverride(copyKey: String) {
        uxPersonalization.resetWorkCopyGroupingOverride(copyKey)
        refreshUnifiedWorkCopyGroups()
    }

    internal fun captureWorkCopyProjectionOwner(state: MainUiState = uiStateHolder.value): WorkCopyProjectionOwner =
        WorkCopyProjectionOwner(
            profileId = state.activeProfile.id,
            parentRules = state.effectiveParentRules,
            enabledModules = state.enabledModules,
            plexSessionRevision = state.plex.sessionRevision,
            plexAccountScope = state.plex.accountScope,
            plexActiveHomeUserUuid = state.plex.activeHomeUserUuid,
            plexHomeSessionLocked = state.plex.homeSessionLocked,
            jellyfinSessionRevision = state.jellyfin.sessionRevision,
            jellyfinServerId = state.jellyfin.serverId,
            jellyfinServerUrl = state.jellyfin.serverUrl,
            jellyfinUserId = state.jellyfin.userId,
            isProfileSelectionRequired = state.isProfileSelectionRequired,
            plexServerMachineId = state.plex.serverMachineId,
            plexActiveBaseUrl = state.plex.activeBaseUrl,
        )

    private fun hasPotentialWorkCopyInputs(state: MainUiState): Boolean =
        state.unifiedContinueWatching.isNotEmpty() ||
            state.continueWatching.isNotEmpty() ||
            state.vodDownloads.isNotEmpty() ||
            state.localMedia.editions.isNotEmpty() ||
            state.plex.hubs.any { it.items.isNotEmpty() } ||
            state.jellyfin.resumeItems.isNotEmpty()

    internal fun scheduleUnifiedWorkCopyGroupsRefresh() {
        jobs.launchKeyed(parentScope, JOB_WORK_COPY_GROUPS_REFRESH, ioDispatcher) {
            runSuspendCatching { refreshUnifiedWorkCopyGroups() }
        }
    }

    @Throws(Exception::class)
    suspend fun refreshUnifiedWorkCopyGroups(): List<UnifiedWorkCopyGroup> {
        val state = uiStateHolder.value
        val owner = captureWorkCopyProjectionOwner(state)
        val reqGen = workCopyRefreshGen.incrementAndGet()
        if (state.isProfileSelectionRequired) {
            withContext(mainImmediate) {
                uiStateHolder.update { cur ->
                    if (workCopyRefreshGen.get() != reqGen || captureWorkCopyProjectionOwner(cur) != owner) {
                        cur
                    } else if (cur.unifiedWorkCopyGroups.isEmpty()) {
                        cur
                    } else {
                        cur.copy(unifiedWorkCopyGroups = emptyList())
                    }
                }
            }
            return emptyList()
        }

        var localEditions = localMediaController.state.value.editions.ifEmpty { state.localMedia.editions }
        if (localEditions.isEmpty() && state.enabledModules.localMedia) {
            val hasLocalRoots = withContext(ioDispatcher) {
                runSuspendCatching { db.localMediaDao().getAllRoots().isNotEmpty() }.getOrDefault(false)
            }
            if (hasLocalRoots) {
                if (workCopyRefreshGen.get() != reqGen || captureWorkCopyProjectionOwner(uiStateHolder.value) != owner) {
                    return uiStateHolder.value.unifiedWorkCopyGroups
                }
                runSuspendCatching { localMediaController.refreshIfProfileMatches(state.activeProfile.id) }
                if (workCopyRefreshGen.get() != reqGen || captureWorkCopyProjectionOwner(uiStateHolder.value) != owner) {
                    return uiStateHolder.value.unifiedWorkCopyGroups
                }
                localEditions = localMediaController.state.value.editions
                withContext(mainImmediate) {
                    if (workCopyRefreshGen.get() == reqGen && captureWorkCopyProjectionOwner(uiStateHolder.value) == owner) {
                        publishLocalMediaStateSnapshot()
                    }
                }
            }
        }

        val effectiveState = if (state.vodDownloads.isEmpty()) {
            val dbDownloads = withContext(ioDispatcher) {
                runSuspendCatching {
                    db.vodDownloadDao()
                        .getForProfile(state.activeProfile.id)
                        .filter { canAccessOfflineDownload(it, state) }
                }.getOrDefault(emptyList())
            }
            if (dbDownloads.isEmpty()) state else state.copy(vodDownloads = dbDownloads)
        } else {
            state
        }

        if (workCopyRefreshGen.get() != reqGen || captureWorkCopyProjectionOwner(uiStateHolder.value) != owner) {
            return uiStateHolder.value.unifiedWorkCopyGroups
        }

        // C-M7: Never fall back to override-free grouping on DB errors (would silently re-merge unlinked copies).
        val computed = runSuspendCatching {
            uxPersonalization.computeUnifiedWorkCopyGroupsWithOverrides(
                state = effectiveState,
                localEditions = localEditions,
            )
        }.getOrNull() ?: return uiStateHolder.value.unifiedWorkCopyGroups

        var published = false
        withContext(mainImmediate) {
            uiStateHolder.update { cur ->
                if (workCopyRefreshGen.get() != reqGen || captureWorkCopyProjectionOwner(cur) != owner) {
                    return@update cur
                }
                published = true
                if (cur.unifiedWorkCopyGroups == computed) cur else cur.copy(unifiedWorkCopyGroups = computed)
            }
        }
        return if (published) computed else uiStateHolder.value.unifiedWorkCopyGroups
    }

    companion object {
        internal const val PREF_OFFLINE_MAX_STORAGE_GB = "plex_offline_max_storage_gb"
        internal const val PREF_OFFLINE_MAX_STORAGE_BYTES = "plex_offline_max_storage_bytes"
        private const val JOB_WORK_COPY_GROUPS_REFRESH = "work_copy_groups_refresh"
        private const val MAX_TRACKED_LOGO_FAILURE_CHANNELS = 4_096

        fun readStoredOfflineMaxStorageGb(prefs: PreferencesStore): Int {
            val gb = prefs.getInt(PREF_OFFLINE_MAX_STORAGE_GB, 0)
            if (gb > 0) return gb.coerceIn(0, 1024)
            val explicitBytes = prefs.getLong(PREF_OFFLINE_MAX_STORAGE_BYTES, 0L)
            if (explicitBytes <= 0L) return 0
            return (explicitBytes / (1024L * 1024L * 1024L)).toInt().coerceIn(0, 1024)
        }

        fun readStoredOfflineMaxStorageBytes(prefs: PreferencesStore): Long {
            val explicitBytes = prefs.getLong(PREF_OFFLINE_MAX_STORAGE_BYTES, 0L)
            if (explicitBytes > 0L) return explicitBytes
            val gb = prefs.getInt(PREF_OFFLINE_MAX_STORAGE_GB, 0)
            return if (gb > 0) gb.toLong() * 1024L * 1024L * 1024L else 0L
        }

        fun resolveEnabledSection(
            requested: NavSection,
            modules: EnabledAppModules,
            showOnDemandTab: Boolean,
        ): NavSection {
            val allowed = when (requested) {
                NavSection.HOME -> modules.hasAnyPrimaryModule
                NavSection.TV_GUIDE,
                NavSection.FAVORITES,
                NavSection.ALL_CHANNELS,
                NavSection.MULTI_VIEW -> modules.iptvLive
                NavSection.SPORTS -> modules.effectiveSports
                NavSection.RECORDINGS -> modules.effectiveDvr
                NavSection.VOD_LIBRARY -> showOnDemandTab && modules.hasAnyVod
                NavSection.LOCAL_LIBRARY -> modules.localMedia
                NavSection.SETTINGS -> true
            }
            if (allowed) return requested
            return when {
                modules.isPlexOnly && showOnDemandTab -> NavSection.VOD_LIBRARY
                modules.isLocalMediaOnly -> NavSection.LOCAL_LIBRARY
                modules.iptvLive -> NavSection.HOME
                showOnDemandTab && modules.hasAnyVod -> NavSection.VOD_LIBRARY
                modules.localMedia -> NavSection.LOCAL_LIBRARY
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
