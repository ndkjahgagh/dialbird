package com.dialbird.app

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastRejectReason
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.cast.DialbirdCastController
import com.dialbird.app.player.ViewerTransport
import androidx.core.os.LocaleListCompat
import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.exoplayer.source.BehindLiveWindowException
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.BackupChannelPrefEntry
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.player.LiveTimeshiftCache
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.recording.SmbDataSourceFactory
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.config.EditorApplyResult
import com.dialbird.app.data.config.EditorCatalogPayload
import com.dialbird.app.data.config.EditorChannelItem
import com.dialbird.app.data.config.EditorChannelPatch
import com.dialbird.app.data.config.EditorExtraEpgItem
import com.dialbird.app.data.config.EditorGroupItem
import com.dialbird.app.data.config.EditorGroupPatch
import com.dialbird.app.data.config.EditorProbeTarget
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.config.WebSmbSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.RecentChannelEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.ExtraEpgInput
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsStore
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.LiveScoreAlert
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.ScoreAlertMonitor
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigBundle
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

sealed interface ActivePlaybackTarget {
    data class LiveChannel(
        val channel: ChannelEntity,
        val feedOptions: List<GameFeedOption>,
        val activeFeedIdx: Int,
        val gameId: String?,
        val originTeamKey: String?,
    ) : ActivePlaybackTarget

    data class CatchupProgram(
        val channel: ChannelEntity,
        val program: EpgProgramEntity,
        val gameId: String?,
        val originTeamKey: String?,
    ) : ActivePlaybackTarget

    data class ReplayVod(
        val replay: SportsReplayEntity,
        val gameId: String?,
        val originTeamKey: String?,
    ) : ActivePlaybackTarget

    data class IptvVodItem(
        val item: VodCatalogItem,
        val episode: VodEpisodeItem? = null,
        val nextEpisode: VodEpisodeItem? = null,
        val episodeQueue: List<VodEpisodeItem> = emptyList(),
    ) : ActivePlaybackTarget

    data class JellyfinItemTarget(
        val item: JellyfinItem,
        val plan: JellyfinPlaybackPlan,
        val usingTranscode: Boolean = false,
        val nextEpisode: JellyfinItem? = null,
        val episodeQueue: List<JellyfinItem> = emptyList(),
    ) : ActivePlaybackTarget
}

data class EpgSearchResult(
    val channel: ChannelEntity,
    val program: EpgProgramEntity,
)

data class ReminderBannerState(
    val reminder: ReminderEntity,
    val channelTitle: String,
    val secondsRemaining: Int? = 15,
)

data class ToastAction(
    val label: String,
    val onAction: () -> Unit,
)

data class ToastState(
    val message: String,
    val action: ToastAction? = null,
)

data class ActivePlaybackState(
    val isSinglePlayerOpen: Boolean = false,
    val title: String = "",
    val subtitle: String = "",
    val activeChannelId: String = "",
    val activeSourceId: String = "",
    val isLiveStream: Boolean = true,
    val isSeekable: Boolean = true,
    val isCatchupPlayback: Boolean = false,
    val isReplayPlayback: Boolean = false,
    val isPaused: Boolean = false,
    val isBuffering: Boolean = false,
    val stallDetected: Boolean = false,
    val errorMessage: String? = null,
    val errorCode: PlaybackErrorCode = PlaybackErrorCode.NONE,
    val playbackSpeed: Float = 1.0f,
    val canStartOverCurrentProgram: Boolean = false,
    val feedOptions: List<GameFeedOption> = emptyList(),
    val activeFeedIndex: Int = 0,
    val gameId: String? = null,
    val decodedWidth: Int = 0,
    val decodedHeight: Int = 0,
    val decodedFps: Int = 0,
    val decodedFpsFloat: Float = 0f,
    val displayAspectRatio: Float = 16f / 9f,
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val audioTracks: List<MediaTrackOption> = emptyList(),
    val subtitleTracks: List<MediaTrackOption> = emptyList(),
    val currentProgramTitle: String = "",
    val currentProgramStartSec: Long = 0L,
    val currentProgramEndSec: Long = 0L,
    val nextProgramTitle: String = "",
    val videoDecoderOverride: VideoDecoderMode? = null,
    val isJellyfinPlayback: Boolean = false,
    val isJellyfinTranscoding: Boolean = false,
    val isIptvVodPlayback: Boolean = false,
    val hasNextEpisode: Boolean = false,
    val nextEpisodeTitle: String = "",
)

data class MultiViewUiState(
    val layout: String = "2-split",
    val tileChannels: List<ChannelEntity> = emptyList(),
    val focusedTileIndex: Int = 0,
    val audioPlayingTileIndex: Int = 0,
    val statusNotice: String = "",
    val tileErrors: Map<Int, String> = emptyMap(),
    val tileErrorCodes: Map<Int, PlaybackErrorCode> = emptyMap(),
) {
    fun availableAudioTile(preferred: Int): Int {
        fun available(index: Int) = index in tileChannels.indices && index !in tileErrors
        return when {
            available(preferred) -> preferred
            available(audioPlayingTileIndex) -> audioPlayingTileIndex
            else -> tileChannels.indices.firstOrNull(::available) ?: -1
        }
    }
}

data class LanSetupUiState(
    val isActive: Boolean = false,
    val url: String = "",
    val pin: String = "",
    val qrBitmap: Bitmap? = null,
    val certificateFingerprint: String = "",
    val isCloneShareMode: Boolean = false,
    val cloneIncludesCredentials: Boolean = false,
)

data class SmbDvrUiState(
    val enabled: Boolean = false,
    val host: String = "",
    val share: String = "",
    val subdir: String = "Dialbird",
    val username: String = "",
    val hasPassword: Boolean = false,
    val testing: Boolean = false,
    val testResultMessage: String? = null,
    val testResultOk: Boolean? = null,
    val domain: String = "",
    val allowUnencryptedSmb2Fallback: Boolean = false,
)

data class JellyfinUiState(
    val enabled: Boolean = false,
    val isConfigured: Boolean = false,
    val sessionRevision: Int = 0,
    val serverUrl: String = "",
    val serverName: String = "",
    val username: String = "",
    val maxStreamingBitrateBps: Int = 0,
    val quickConnectCode: String = "",
    val quickConnectSecret: String = "",
    val quickConnectPolling: Boolean = false,
    val authBusy: Boolean = false,
    val authError: String? = null,
    val isLoadingHome: Boolean = false,
    val isLoadingItems: Boolean = false,
    val homeError: String? = null,
    val views: List<JellyfinLibraryView> = emptyList(),
    val selectedViewId: String? = null,
    val resumeItems: List<JellyfinItem> = emptyList(),
    val nextUpItems: List<JellyfinItem> = emptyList(),
    val latestItems: List<JellyfinItem> = emptyList(),
    val browseItems: List<JellyfinItem> = emptyList(),
    val browseTotalCount: Int = 0,
    val browseNextStartIndex: Int = 0,
    val browseHasMore: Boolean = false,
    val searchQuery: String = "",
    val selectedDetailItem: JellyfinItem? = null,
    val detailSeasons: List<JellyfinItem> = emptyList(),
    val selectedSeasonId: String? = null,
    val detailEpisodes: List<JellyfinItem> = emptyList(),
    val isLoadingDetail: Boolean = false,
)

data class IptvVodUiState(
    val selectedSourceId: String? = null,
    val selectedKind: VodKind = VodKind.MOVIE,
    val categories: List<VodCategory> = emptyList(),
    val selectedCategoryId: String? = null,
    val items: List<VodCatalogItem> = emptyList(),
    val currentPage: Int = 1,
    val hasMorePages: Boolean = false,
    val truncated: Boolean = false,
    val searchQuery: String = "",
    val isLoadingCategories: Boolean = false,
    val isLoadingItems: Boolean = false,
    val errorMessage: String? = null,
    val selectedDetail: VodDetailInfo? = null,
    val isLoadingDetail: Boolean = false,
)

data class PendingForceRemoveRecording(
    val recording: Recording,
    val storageLabel: String,
    val nasTargetMismatch: Boolean,
)

class LocalizedBackupRestoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

data class MainUiState(
    val parent: ParentRules = ParentRules(),
    val recordings: List<Recording> = emptyList(),
    val activeSection: NavSection = NavSection.TV_GUIDE,
    val activeSportsTab: SportsSubTab = SportsSubTab.GAME_HUB,
    val sources: List<PlaylistSourceEntity> = emptyList(),
    val visibleChannels: List<ChannelEntity> = emptyList(),
    val allEnabledChannels: List<ChannelEntity> = emptyList(),
    val buckets: List<String> = emptyList(),
    val selectedBucket: String? = null,
    val tvGuideGridMode: Boolean = true,
    val tvGuideFavoritesOnly: Boolean = false,
    val guidePreviewChannelId: String? = null,
    val directorySearchQuery: String = "",
    val directoryFavoritesOnly: Boolean = false,
    val ftsSearchChannelIds: Set<String>? = null,
    val epgSearchResults: List<EpgSearchResult> = emptyList(),
    val groupPrefs: Map<String, GroupPrefEntity> = emptyMap(),
    val hiddenGroups: Set<String> = emptySet(),
    val channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    val favoriteChannelIds: Set<String> = emptySet(),
    val favoriteOrderIds: List<String> = emptyList(),
    val recentChannelIds: List<String> = emptyList(),
    val epgByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
    val epgRevision: Long = 0L,
    val epgSummaryEpochSec: Long = 0L,
    val sportsReplays: List<SportsReplayEntity> = emptyList(),
    val replayCountsBySource: Map<String, Int> = emptyMap(),
    val myTeamEntities: List<MyTeamEntity> = emptyList(),
    val myTeams: List<MyTeamCard> = emptyList(),
    val availableRegions: List<String> = emptyList(),
    val availableMetros: List<MetroRegionConfig> = emptyList(),
    val availableLeagues: List<LeagueMeta> = emptyList(),
    val selectedRegions: Set<String> = emptySet(),
    val selectedMetros: Set<String> = emptySet(),
    val enabledLeagues: Set<String> = emptySet(),
    val selectedLeague: String = "all",
    val selectedSubfilter: String = "top25",
    val games: List<GameEventItem> = emptyList(),
    val providerEvents: List<GameEventItem> = emptyList(),
    val scoresStale: Boolean = false,
    val hasLoadedScoresOnce: Boolean = false,
    val lastScoresRefreshEpochSec: Double = 0.0,
    val unhealthyChannelIds: Set<String> = emptySet(),
    val showUnhealthyFeeds: Boolean = true,
    val reminders: List<ReminderEntity> = emptyList(),
    val activeReminderBanner: ReminderBannerState? = null,
    val multiViewBudget: MultiViewBudget = MultiViewBudget(0, 2, 0, false, emptyList()),
    val multiView: MultiViewUiState = MultiViewUiState(),
    val singlePlayer: ActivePlaybackState = ActivePlaybackState(),
    val lastChannelId: String? = null,
    val isTvDevice: Boolean = true,
    val supportsHandheldPip: Boolean = false,
    val isInPictureInPictureMode: Boolean = false,
    val isSyncing: Boolean = false,
    val onboardingCompleted: Boolean = false,
    val showOnboardingOverlay: Boolean = false,
    val onboardingInitialStep: Int = 0,
    val onboardingCanDismiss: Boolean = false,
    val useDeviceLocalTimezone: Boolean = true,
    val manualTimezoneId: String = "",
    val use24HourTime: Boolean = false,
    val autoResumeLastChannel: Boolean = false,
    val defaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    val multiViewDecoderCap: Int = 2,
    val bgSyncEnabled: Boolean = true,
    val bgSyncScope: BackgroundSyncScope = BackgroundSyncScope.FULL_CATALOG_AND_EPG,
    val epgRefreshIntervalHours: Int = 12,
    val syncOnLaunch: Boolean = true,
    val syncOnMetered: Boolean = false,
    val startupCatalogCacheEnabled: Boolean = true,
    val startupCacheStats: StartupCacheStats = StartupCacheStats(),
    val hasLoadedCatalog: Boolean = false,
    val afrMode: AfrMode = AfrMode.SEAMLESS_ONLY,
    val afrSwitchDelayMs: Int = 0,
    val liveBufferProfile: LiveBufferProfile = LiveBufferProfile.NORMAL,
    val audioOutputMode: AudioOutputMode = AudioOutputMode.AUTO,
    val videoDecoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
    val abrPolicy: AbrPolicy = AbrPolicy.AUTO_ABR,
    val tunneledPlayback: Boolean = false,
    val audioSyncOffsetMs: Int = 0,
    val stereoDownmix: Boolean = false,
    val previewInGuide: Boolean = false,
    val showCornerClock: Boolean = false,
    val invertChannelUpDown: Boolean = false,
    val themeMode: AppThemeMode = AppThemeMode.DARK_OLED,
    val themeLightStartMin: Int = 7 * 60,
    val themeDarkStartMin: Int = 20 * 60,
    val playerPoolRevision: Int = 0,
    val isVideoPlaying: Boolean = false,
    val lanSetup: LanSetupUiState = LanSetupUiState(),
    val lastReturnedChannelId: String? = null,
    val lastReturnedGameId: String? = null,
    val lastReturnedTeamKey: String? = null,
    val pendingDirectoryFocusRestore: Boolean = false,
    val returnToDirectoryFocusSeq: Int = 0,
    val pendingContentFocusRestore: Boolean = false,
    val returnToContentFocusSeq: Int = 0,
    val appLanguageTag: String = "",
    val dvrSafTreeUri: String? = null,
    val dvrSafFolderLabel: String? = null,
    val dvrPrePaddingMin: Int = 0,
    val dvrPostPaddingMin: Int = 15,
    val pendingOpenRecordingId: String? = null,
    val continueWatching: List<PlaybackProgressEntity> = emptyList(),
    val progressByKey: Map<String, PlaybackProgressEntity> = emptyMap(),
    val liveTimeshiftSec: Int = 0,
    val extraEpgSources: List<ExtraEpgSourceEntity> = emptyList(),
    val extraEpgDisplayHosts: Map<String, String> = emptyMap(),
    val strictHttpsCredentials: Boolean = false,
    val allowedCountries: Set<String> = emptySet(),
    val countryFilterIncludeUntagged: Boolean = true,
    val titleOptimizerEnabled: Boolean = false,
    val titleOptimizerStripCountryPrefixes: Boolean = true,
    val titleOptimizerWords: List<String> = com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_WORDS,
    val pendingForceRemoveRecording: PendingForceRemoveRecording? = null,
    val canReturnToMultiView: Boolean = false,
    val multiViewPresets: List<MultiViewPresetEntity> = emptyList(),
    val availableCustomGroups: List<String> = emptyList(),
    val remoteKeyBindings: RemoteKeyBindings = RemoteKeyBindings(),
    val captionStyle: CaptionStylePrefs = CaptionStylePrefs(),
    val showStatsForNerds: Boolean = false,
    val supportsTvPip: Boolean = false,
    val tvPipEnabled: Boolean = false,
    val bgAudioEnabled: Boolean = false,
    val biometricParentalEnabled: Boolean = false,
    val autoDvrRules: List<AutoDvrRuleEntity> = emptyList(),
    val smbDvr: SmbDvrUiState = SmbDvrUiState(),
    val commercialSkipMode: CommercialSkipMode = CommercialSkipMode.PROMPT,
    val commercialJumpSec: Int = CommercialSkipPolicy.DEFAULT_JUMP_SEC,
    val isSyncingNasLibrary: Boolean = false,
    val cast: CastSessionUiState = CastSessionUiState(),
    val showCastCredentialWarning: Boolean = false,
    val iptvVodEnabled: Boolean = false,
    val multiViewSmartScaling: Boolean = true,
    val selectedOnDemandSourceKey: String = "",
    val sourceCatchupOffsets: Map<String, Int> = emptyMap(),
    val jellyfin: JellyfinUiState = JellyfinUiState(),
    val iptvVod: IptvVodUiState = IptvVodUiState(),
    val verifiedStreamStats: Map<String, VerifiedStreamStats> = emptyMap(),
    val scoreAlertsEnabled: Boolean = false,
    val scoreAlertsSpoilerSafe: Boolean = false,
    val activeScoreAlert: LiveScoreAlert? = null,
) {
    val isPipAvailable: Boolean
        get() = supportsHandheldPip && !cast.isConnectingOrConnected

    val vodCapableSources: List<PlaylistSourceEntity>
        get() = sources.filter { it.enabled && it.sourceType != SourceType.HDHOMERUN.name }

    val showOnDemandTab: Boolean
        get() = !(parent.restricted && parent.lockReplays) &&
            (jellyfin.isConfigured || (iptvVodEnabled && vodCapableSources.isNotEmpty()))
}

class MainViewModel(
    app: Application,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val parental = ParentalControls(app)
    private var parentSession = 0L
    private var rawReplays: List<SportsReplayEntity> = emptyList()
    private var rawContinueWatching: List<PlaybackProgressEntity> = emptyList()
    private val db = DialbirdDatabase.getInstance(app)
    val secretStore = CredentialStore.getInstance(app)
    private val httpClient by lazy { IptvHttpClient() }
    private val syncRepository by lazy { SyncRepository(db, secretStore, httpClient, app.contentResolver, app) }
    private val sportsConfigLoader = SportsConfigLoader(app)
    private val espnClient by lazy { EspnClient(httpClient) }
    private val feedHealthStore = FeedHealthStore()
    val playerPool = IptvPlayerPool(app)
    private val castController = DialbirdCastController(app)
    val castProgress: StateFlow<CastPlaybackProgress> = castController.progress
    private var castControllerWired = false
    private var activeCastTarget: ActivePlaybackTarget? = null
    private var pendingCastTarget: ActivePlaybackTarget? = null
    private var pendingCastStartPosMs: Long = 0L
    private var pendingResumedCastRef: com.dialbird.app.cast.CastTargetRef? = null
    private var castLoadJob: Job? = null
    private var castToLocalHandoffJob: Job? = null
    private var guidePreviewJob: Job? = null
    private var multiViewHydrateJob: Job? = null
    private var parentFilterJob: Job? = null
    private val lanLifecycleMutex = Mutex()
    private val lanSessionSeq = AtomicLong(0L)
    private var hasLiveFavoritesFromRoom = false
    private var hasLiveRecentsFromRoom = false
    private val castCapacityOwner = Any()
    private val circuitBreaker = FailoverCircuitBreaker()
    private val searchTokenSplitRe = Regex("""[^\p{L}\p{M}\p{N}]+""")
    private val combiningMarkRe = Regex("""\p{M}""")

    // Dedicated hot StateFlows split out of 119-field MainUiState to prevent 1Hz / per-cue root recompositions (E-M6, U-P8)
    private val _subtitleCues = MutableStateFlow<List<Cue>>(emptyList())
    val subtitleCues: StateFlow<List<Cue>> = _subtitleCues.asStateFlow()

    private val _sleepTimerEndsAtMs = MutableStateFlow<Long?>(null)
    val sleepTimerEndsAtMs: StateFlow<Long?> = _sleepTimerEndsAtMs.asStateFlow()

    private val _syncStatusText = MutableStateFlow("")
    val syncStatusText: StateFlow<String> = _syncStatusText.asStateFlow()

    private val _toastState = MutableStateFlow<ToastState?>(null)
    val toastState: StateFlow<ToastState?> = _toastState.asStateFlow()

    // Conflated off-Main catalog projection & sports matching caches (E-M5, SP-M3, E-L13)
    private val configMutex = Mutex()
    private val latestRawEnabledChannels = AtomicReference<List<ChannelEntity>>(emptyList())
    @Volatile private var rawEnabledChannelsById: Map<String, ChannelEntity> = emptyMap()
    @Volatile private var rawChannelsByFeedKey: Map<String, List<ChannelEntity>> = emptyMap()
    @Volatile private var rawChannelsByNormTitle: Map<String, List<ChannelEntity>> = emptyMap()
    @Volatile private var enabledChannelsById: Map<String, ChannelEntity> = emptyMap()
    @Volatile private var cachedVisibleNavKey: Pair<List<ChannelEntity>, Set<String>>? = null
    @Volatile private var cachedFavoriteNavChannels: List<ChannelEntity> = emptyList()
    @Volatile private var cachedVisibleIndexById: Map<String, Int> = emptyMap()
    @Volatile private var jellyfinHomeStale: Boolean = false
    @Volatile private var hasLoadedRecordings: Boolean = false
    @Volatile private var hasLoadedReplays: Boolean = false
    private val catalogProjectionGen = AtomicLong(0L)
    private val epgIndexGen = AtomicLong(0L)
    private val budgetRefreshGen = AtomicLong(0L)

    private fun updateRawEnabledIndexes(channels: List<ChannelEntity>) {
        rawEnabledChannelsById = channels.associateBy { it.channelId }
        val byFeed = HashMap<String, MutableList<ChannelEntity>>()
        val byTitle = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in channels) {
            val fk = ch.canonicalKey.trim()
            if (fk.isNotEmpty()) byFeed.getOrPut(fk) { ArrayList(2) }.add(ch)
            val nt = com.dialbird.app.data.config.ParentalGate.normalizeTitleForMatch(ch.title)
            if (nt.isNotEmpty()) byTitle.getOrPut(nt) { ArrayList(2) }.add(ch)
        }
        rawChannelsByFeedKey = byFeed
        rawChannelsByNormTitle = byTitle
    }
    private data class SportsMatchEnv(
        val catalogGen: Long,
        val epgRev: Long,
        val replaysGen: Long,
        val teamsHash: Int,
        val healthSnapshot: Map<String, Pair<Int, Int>>,
    )
    private data class SportsMatchGameKey(
        val gameId: String,
        val league: String,
        val startTs: Long,
        val isCompleted: Boolean,
        val title: String,
        val shortTitle: String,
        val homeId: String,
        val homeName: String,
        val awayId: String,
        val awayName: String,
        val broadcasts: List<String>,
    )
    private val sportsReplaysGen = AtomicLong(0L)
    private val sportsMatchCacheRef = AtomicReference<Pair<SportsMatchEnv, ConcurrentHashMap<SportsMatchGameKey, SportsChannelMatcher.MatchedFeedAttachment>>?>(null)
    @Volatile private var cachedEffectiveDmaDirectory: Map<String, Map<String, List<String>>> = emptyMap()
    @Volatile private var cachedSportsMatcherKey: Int = 0
    @Volatile private var cachedSportsMatcher: SportsChannelMatcher? = null
    private var pendingRestoredMultiViewIds: List<String>? =
        savedStateHandle.get<ArrayList<String>>(KEY_MV_TILE_IDS)?.toList()?.takeIf { it.isNotEmpty() }
    private var exactAlarmReminderWarned = false

    private var sportsBundle: SportsConfigBundle = SportsConfigBundle()
    private var lastEspnSnapshot: EspnFetchSnapshot? = null
    @Volatile private var catalogIndex: SportsChannelMatcher.CatalogIndex? = null
    private val singleSessionTriedChannelIds = LinkedHashSet<String>()
    private var previousPlayedChannelId: String? = null
    private var activeTarget: ActivePlaybackTarget? = null

    private var toastJob: Job? = null
    @Volatile private var syncJob: Job? = null
    private var startupCacheSaveJob: Job? = null
    private var reclassifyJob: Job? = null
    private var budgetRefreshJob: Job? = null
    private val nasSyncing = AtomicBoolean(false)
    private var activeSyncCount = 0
    private var lanStartJob: Job? = null
    private var sportsJob: Job? = null
    private var sportsMatchJob: Job? = null
    @Volatile private var sportsForeground = true
    private val verifiedStreamStatsStore by lazy { VerifiedStreamStatsStore(getApplication()) }
    private val scoreAlertMonitor = ScoreAlertMonitor()
    private var scoreAlertDismissJob: Job? = null
    private var scoreAlertPollJob: Job? = null
    private var sustainedPlayJob: Job? = null
    private var epgReloadJob: Job? = null
    private var liveSportsTickerJob: Job? = null
    private var errorRecoveryJob: Job? = null
    private var stallWatchdogJob: Job? = null
    private var pendingZapChannelId: String? = null
    private var zapDebounceJob: Job? = null
    private var afrResyncJob: Job? = null
    private var searchJob: Job? = null
    private var reminderTickerJob: Job? = null
    private var reminderCountdownJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var watchProgressJob: Job? = null
    private var tvHomeChannelSyncJob: Job? = null
    private var tvHomeWatchNextJob: Job? = null
    private var autoDvrEvalJob: Job? = null
    private var smbTestJob: Job? = null
    private var iptvVodLoadJob: Job? = null
    private var iptvVodDetailJob: Job? = null
    private var jellyfinQuickConnectJob: Job? = null
    private var jellyfinPasswordAuthJob: Job? = null
    private var jellyfinBrowseJob: Job? = null
    private var jellyfinDetailJob: Job? = null
    private var jellyfinPlaybackPlanJob: Job? = null
    private val jellyfinPlaybackPlanGen = AtomicLong(0L)
    private val jellyfinSessionGen = AtomicLong(0L)
    private val jellyfinCredentialGen = AtomicLong(0L)
    private val jellyfinAuthAttemptGen = AtomicLong(0L)
    private var jellyfinProgressJob: Job? = null
    private val jellyfinReportMutex = Mutex()
    private val stoppedJellyfinSessions = LinkedHashSet<String>()
    private var jellyfinBackgroundResumePosMs: Long = C.TIME_UNSET
    private val shortEpgXtreamClient by lazy { com.dialbird.app.data.ingest.XtreamClient(httpClient) }
    private var multiViewStaggerJob: Job? = null
    private val shortEpgLastFetchMs = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 64
    }
    @Volatile private var iptvVodRepoInstance: IptvVodRepository? = null
    @Volatile private var jellyfinClientInstance: JellyfinClient? = null
    private val multiViewRecoveryJobs = HashMap<Int, Job>()
    private var isHostForeground = false
    private var backgroundLiveAudioActive: Boolean = false
        set(value) {
            field = value
            playerPool.isBackgroundAudioOnly = value
        }
    private var pausedByBackgroundStop = false
    private var pausedByAfrResync = false
    private var backgroundGuidePreviewChannelId: String? = null
    private var autoResumedOnce = false
    private var recommendedDecoderCap = 2

    private data class PromotedMultiViewSnapshot(
        val layout: String,
        val tileChannels: List<ChannelEntity>,
        val focusedTileIndex: Int,
        val audioPlayingTileIndex: Int,
    )
    private var promotedMultiViewSnapshot: PromotedMultiViewSnapshot? = null

    private sealed interface PendingDeepLink {
        val createdAtMs: Long
        val fromExternalLauncher: Boolean
        data class Channel(
            val channelId: String,
            val gameId: String? = null,
            val reminderId: String? = null,
            override val fromExternalLauncher: Boolean = false,
            override val createdAtMs: Long = SystemClock.elapsedRealtime(),
        ) : PendingDeepLink
        data class Replay(
            val replayId: String,
            override val fromExternalLauncher: Boolean = false,
            override val createdAtMs: Long = SystemClock.elapsedRealtime(),
        ) : PendingDeepLink
        data class Recording(
            val recordingId: String,
            override val fromExternalLauncher: Boolean = false,
            override val createdAtMs: Long = SystemClock.elapsedRealtime(),
        ) : PendingDeepLink
        data class Catchup(
            val channelId: String,
            val startEpochSec: Long,
            override val fromExternalLauncher: Boolean = false,
            override val createdAtMs: Long = SystemClock.elapsedRealtime(),
        ) : PendingDeepLink
    }
    private var pendingDeepLink: PendingDeepLink? = null

    private fun readEffectiveLanguageTag(): String {
        val appLocales = runCatching { AppCompatDelegate.getApplicationLocales() }.getOrNull()
        if (appLocales != null && !appLocales.isEmpty) {
            val tag = appLocales[0]?.toLanguageTag().orEmpty()
            val norm = DialbirdLocales.normalizeTag(tag)
            if (norm.isNotEmpty()) return norm
        }
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            AppLocaleContext.readStoredTag(getApplication())
        } else {
            DialbirdLocales.SYSTEM_TAG
        }
    }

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

    private val _uiState = MutableStateFlow(
        run {
            // Avoid synchronous MediaCodecList probing on Main thread during startup (E-M4);
            // probeRecommendedDecoderCap runs asynchronously on Dispatchers.Default in init.
            val savedCap = prefs.getInt("mv_decoder_cap", 2).coerceIn(1, 4)
            recommendedDecoderCap = savedCap
            val onboardingDone = prefs.getBoolean("onboarding_completed", false)
            val restoredSection = savedStateHandle.get<String>(KEY_NAV_SECTION)
                ?.let { saved -> NavSection.entries.firstOrNull { it.name == saved } }
                ?: NavSection.TV_GUIDE
            val restoredBucket = savedStateHandle.get<String>(KEY_SELECTED_BUCKET)
            val restoredSearch = savedStateHandle.get<String>(KEY_DIRECTORY_SEARCH).orEmpty()
            MainUiState(
                parent = parental.rules(),
                activeSection = restoredSection,
                selectedBucket = restoredBucket,
                directorySearchQuery = restoredSearch,
                tvGuideGridMode = prefs.getBoolean("tv_guide_grid_mode", true),
                onboardingCompleted = onboardingDone,
                showOnboardingOverlay = !onboardingDone,
                onboardingCanDismiss = onboardingDone,
                selectedRegions = prefs.getStringSet("selected_regions", emptySet())?.toSet() ?: emptySet(),
                selectedMetros = prefs.getStringSet("selected_metros", emptySet())?.toSet() ?: emptySet(),
                enabledLeagues = prefs.getStringSet("enabled_leagues", emptySet())?.toSet() ?: emptySet(),
                useDeviceLocalTimezone = prefs.getBoolean("use_device_local_timezone", true),
                manualTimezoneId = prefs.getString("manual_timezone_id", "").orEmpty(),
                use24HourTime = prefs.getBoolean("use_24h_time", false),
                autoResumeLastChannel = prefs.getBoolean("auto_resume_last_channel", false),
                defaultUserAgent = prefs.getString("default_user_agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                    ?: StreamUrlResolver.DEFAULT_USER_AGENT,
                multiViewDecoderCap = savedCap,
                bgSyncEnabled = prefs.getBoolean(PeriodicSyncWorker.PREF_BG_SYNC_ENABLED, true),
                bgSyncScope = BackgroundSyncScope.fromString(prefs.getString(PeriodicSyncWorker.PREF_BG_SYNC_SCOPE, null)),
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
                themeMode = AppThemeMode.fromPref(prefs.getString("theme_mode", null), isTvDefault = true),
                themeLightStartMin = prefs.getInt("theme_light_start_min", 7 * 60).coerceIn(0, 1439),
                themeDarkStartMin = prefs.getInt("theme_dark_start_min", 20 * 60).coerceIn(0, 1439),
                lastChannelId = prefs.getString("last_channel_id", null),
                appLanguageTag = readEffectiveLanguageTag(),
                dvrSafTreeUri = RecordingStorage.readSafTreeUri(app)?.toString(),
                dvrPrePaddingMin = DvrPaddingPolicy.clampPre(prefs.getInt("dvr_pre_padding_min", 0)),
                dvrPostPaddingMin = DvrPaddingPolicy.clampPost(prefs.getInt("dvr_post_padding_min", 15)),
                liveTimeshiftSec = LiveTimeshiftPolicy.clamp(prefs.getInt("live_timeshift_sec", 0)),
                remoteKeyBindings = readStoredRemoteKeyBindings(),
                captionStyle = readStoredCaptionStyle(),
                tvPipEnabled = prefs.getBoolean("tv_pip_enabled", false),
                bgAudioEnabled = prefs.getBoolean("bg_audio_enabled", false),
                biometricParentalEnabled = prefs.getBoolean("biometric_parental_enabled", false),
                commercialSkipMode = CommercialSkipMode.fromString(prefs.getString("commercial_skip_mode", CommercialSkipMode.PROMPT.name)),
                commercialJumpSec = CommercialSkipPolicy.clampJumpSec(prefs.getInt("commercial_jump_sec", CommercialSkipPolicy.DEFAULT_JUMP_SEC)),
                strictHttpsCredentials = StreamUrlResolver.hydrateStrictHttpsPref(app),
                allowedCountries = com.dialbird.app.data.mapping.CountryChannelFilter.normalizeAllowedSet(
                    prefs.getStringSet("allowed_countries", emptySet()).orEmpty()
                ),
                countryFilterIncludeUntagged = prefs.getBoolean("country_filter_include_untagged", true),
                titleOptimizerEnabled = prefs.getBoolean("title_optimizer_enabled", false),
                titleOptimizerStripCountryPrefixes = prefs.getBoolean("title_optimizer_strip_country", true),
                titleOptimizerWords = readStoredTitleOptimizerWords(),
                iptvVodEnabled = prefs.getBoolean("iptv_vod_enabled", false),
                multiViewSmartScaling = prefs.getBoolean("mv_smart_scaling", true),
                sourceCatchupOffsets = readStoredSourceCatchupOffsets(),
                scoreAlertsEnabled = prefs.getBoolean("score_alerts_enabled", false),
                scoreAlertsSpoilerSafe = prefs.getBoolean("score_alerts_spoiler_safe", false),
            )
        }
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val recommendedMultiViewDecoderCap: Int
        get() = recommendedDecoderCap

    private val lanOnboardingServer: LanOnboardingServer by lazy {
        LanOnboardingServer(
            onAddSource = { source, secrets ->
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                val gen = lanOnboardingServer.currentGeneration
                persistSource(source, secrets)
                viewModelScope.launch {
                    syncSingleSource(source.id)
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                str(R.string.source_lan_saved_sync, source.name)
            },
            onImportBackupJson = { raw ->
                val gen = lanOnboardingServer.currentGeneration
                val result = importBackupJson(raw)
                viewModelScope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                result
            },
            onImportBackupJsonWithPassphrase = { raw, passphrase ->
                val gen = lanOnboardingServer.currentGeneration
                val result = importBackupJson(raw, passphrase)
                viewModelScope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                result
            },
            onTimeoutStop = {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (!lanOnboardingServer.isRunning) {
                        _uiState.update { it.copy(lanSetup = LanSetupUiState()) }
                        showToast(str(R.string.err_lan_timer_expired))
                    }
                }
            },
            defaultLangTag = AppLocaleContext.readStoredTag(getApplication())
                .ifEmpty { DialbirdLocales.activeLocale(getApplication()).toLanguageTag() },
            onExportBackupJson = { includeCreds ->
                val gen = lanOnboardingServer.currentGeneration
                val exported = exportQuickClonePayload(includeCredentials = includeCreds)
                viewModelScope.launch {
                    delay(600L)
                    stopLanOnboardingIfGeneration(gen)
                }
                exported
            },
            onLockoutStop = {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (!lanOnboardingServer.isRunning) {
                        _uiState.update { it.copy(lanSetup = LanSetupUiState()) }
                        showToast(str(R.string.err_lan_pin_locked_session))
                    }
                }
            },
            zoneIdProvider = {
                val cur = _uiState.value
                com.dialbird.app.ui.theme.resolveDisplayTimeZone(cur.useDeviceLocalTimezone, cur.manualTimezoneId).toZoneId()
            },
            onConfigureJellyfin = { serverUrl, username, password ->
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                val gen = lanOnboardingServer.currentGeneration
                val expectedCredGen = jellyfinCredentialGen.get()
                val expectedAuthGen = jellyfinAuthAttemptGen.incrementAndGet()
                val msg = connectJellyfinFromPhone(
                    rawServerUrl = serverUrl,
                    username = username,
                    password = password,
                    expectedCredGen = expectedCredGen,
                    expectedAuthGen = expectedAuthGen,
                )
                viewModelScope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                msg
            },
            onConfigureSmb = { sub ->
                val gen = lanOnboardingServer.currentGeneration
                val msg = configureSmbFromLan(sub)
                viewModelScope.launch {
                    delay(350L)
                    stopLanOnboardingIfGeneration(gen)
                }
                msg
            },
            editorHandler = buildLanPlaylistEditorHandler(),
            editorHtmlProvider = { readAssetText("lan_editor.html") },
        )
    }

    init {
        wirePlayerCallbacks()
        viewModelScope.launch(Dispatchers.IO) {
            val loadedVerified = verifiedStreamStatsStore.load()
            if (loadedVerified.isNotEmpty()) {
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update { it.copy(verifiedStreamStats = loadedVerified) }
                }
            }
        }
        // Hydrate fast secret-free startup channel + guide summary cache immediately on IO so
        // Frame 1 shows channels before Room finishes loading full catalog rows & Keystore unlocks.
        viewModelScope.launch(Dispatchers.IO) {
            val appCtx = getApplication<Application>()
            val parentRules = parental.rules()
            val cacheEnabled = _uiState.value.startupCatalogCacheEnabled
            if (parentRules.enabled) {
                StartupCatalogCache.clear(appCtx)
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update { it.copy(startupCacheStats = StartupCacheStats()) }
                }
                return@launch
            }
            val (snap, stats) = StartupCatalogCache.readWithStats(appCtx)
            if (cacheEnabled && snap != null && catalogProjectionGen.get() == 0L && latestRawEnabledChannels.get().isEmpty()) {
                val cachedSources = StartupCatalogCache.toSourceEntities(snap)
                val cachedChannels = StartupCatalogCache.toChannelEntities(snap, parentRules)
                val cachedEpg = StartupCatalogCache.toEpgSummaryMap(snap)
                val cachedById = cachedChannels.associateBy { it.channelId }
                withContext(Dispatchers.Main.immediate) {
                    if (catalogProjectionGen.get() == 0L && latestRawEnabledChannels.get().isEmpty()) {
                        // Never populate rawEnabledChannelsById from the trimmed warm cache; Room's full
                        // catalog flow owns rawEnabledChannelsById so projection indexes never truncate.
                        enabledChannelsById = cachedById
                        _uiState.update { cur ->
                            cur.copy(
                                hasLoadedCatalog = true,
                                sources = cachedSources,
                                visibleChannels = cachedChannels,
                                allEnabledChannels = cachedChannels,
                                buckets = snap.buckets,
                                favoriteOrderIds = if (hasLiveFavoritesFromRoom) cur.favoriteOrderIds else snap.favoriteOrderIds,
                                favoriteChannelIds = if (hasLiveFavoritesFromRoom) cur.favoriteChannelIds else snap.favoriteOrderIds.toSet(),
                                recentChannelIds = if (hasLiveRecentsFromRoom) cur.recentChannelIds else snap.recentChannelIds,
                                epgByChannelId = if (cur.epgByChannelId.isEmpty()) cachedEpg else cur.epgByChannelId,
                                epgSummaryEpochSec = if (cur.epgSummaryEpochSec == 0L) snap.savedAtEpochSec else cur.epgSummaryEpochSec,
                                startupCacheStats = stats,
                            )
                        }
                        if (!_uiState.value.isSyncing) {
                            _syncStatusText.value = computeIdleSyncStatusText(cachedSources, snap.totalVisibleCount)
                        }
                    } else {
                        _uiState.update { it.copy(startupCacheStats = stats) }
                    }
                }
                return@launch
            }
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(startupCacheStats = stats) }
            }
        }
        observeDatabase()
        // Restore process-death active channel via PendingDeepLink so parental controls are re-enforced on restore (E-M7)
        savedStateHandle.get<String>(KEY_PLAYER_CHANNEL_ID)?.takeIf { it.isNotBlank() }?.let { savedChId ->
            pendingDeepLink = PendingDeepLink.Channel(channelId = savedChId)
        }
        viewModelScope.launch(Dispatchers.Default) {
            val probedCap = MultiViewBudgetPolicy.probeRecommendedDecoderCap(getApplication())
            recommendedDecoderCap = probedCap
            if (!prefs.contains("mv_decoder_cap")) {
                prefs.edit().putInt("mv_decoder_cap", probedCap).apply()
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update { it.copy(multiViewDecoderCap = probedCap) }
                    refreshProfileBudget()
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            migrateLegacyExtraEpgUrlsLocked()
            val extraHosts = buildExtraEpgDisplayHosts()
            refreshActiveConfiguredSecrets()
            val recoveredKeystore = CredentialStore.consumeCorruptionRecoveryFlag()
            val smbCfg = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            val jfCfg = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
            if (recoveredKeystore && !jfCfg.isConfigured) {
                IptvHttpClient.shutdownJellyfinImageLoader(getApplication())
            }
            syncJellyfinArtworkAuth(jfCfg)
            // Legacy smbTargetId == null rows remain unbound until corroborated by an active NAS index entry.
            val cutoffMs = System.currentTimeMillis() - 30L * 86_400_000L
            runCatching { db.playbackProgressDao().pruneOlderThan(cutoffMs) }
            val safLabel = RecordingStorage.describeConfiguredTree(getApplication())
            withContext(Dispatchers.Main.immediate) {
                _uiState.update {
                    it.copy(
                        dvrSafFolderLabel = safLabel ?: it.dvrSafFolderLabel,
                        smbDvr = smbConfigToUiState(smbCfg),
                        jellyfin = jellyfinConfigToUiState(jfCfg, it.jellyfin),
                        extraEpgDisplayHosts = extraHosts,
                    )
                }
                if (recoveredKeystore) {
                    showToast(str(R.string.err_keystore_recovered))
                }
            }
            if (smbCfg.isConfigured) {
                syncSharedNasDvrLibrary(silent = true)
            }
        }
        viewModelScope.launch {
            sportsBundle = sportsConfigLoader.ensureTeamsSeeded(db)
            cachedEffectiveDmaDirectory = withContext(Dispatchers.Default) {
                sportsConfigLoader.buildEffectiveDmaDirectory(sportsBundle)
            }
            cachedSportsMatcher = null
            val leagues = sportsBundle.scoreboards.map { LeagueMeta(it.key, it.label) }
            val regions = sportsBundle.regions.map { it.region }.filter { it.isNotBlank() }.distinct()
            val curEnabledLeagues = _uiState.value.enabledLeagues
            val effectiveLeagues = if (!prefs.contains("enabled_leagues")) {
                leagues.map { it.key }.toSet()
            } else {
                curEnabledLeagues
            }
            val defaultLeague = effectiveLeagues.firstOrNull() ?: "all"
            _uiState.update {
                it.copy(
                    availableRegions = regions,
                    availableMetros = sportsBundle.regions,
                    availableLeagues = leagues,
                    enabledLeagues = effectiveLeagues,
                    selectedLeague = if (it.selectedLeague == "all" || it.selectedLeague in effectiveLeagues) it.selectedLeague else defaultLeague,
                )
            }
            val stSnap = _uiState.value
            withContext(Dispatchers.IO) {
                PeriodicSyncWorker.schedule(
                    context = getApplication(),
                    intervalHours = stSnap.epgRefreshIntervalHours,
                    enabled = stSnap.bgSyncEnabled,
                    allowMetered = stSnap.syncOnMetered,
                    forceUpdate = false,
                )
            }
            refreshSportsData(force = false)
            maybeSyncOnLaunch()
        }
    }

    private fun currentEngineConfig(channelId: String? = null): PlayerEngineConfig {
        val st = _uiState.value
        val chPref = channelId?.let { st.channelPrefs[it] }
        val spOverride = if (channelId == st.singlePlayer.activeChannelId) st.singlePlayer.videoDecoderOverride else null
        val prefDec = spOverride
            ?: chPref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
            ?: st.videoDecoderMode
        val prefAudio = chPref?.preferredAudioMode?.takeIf { it != "AUTO" }?.let { AudioOutputMode.fromString(it) }
            ?: st.audioOutputMode
        val audioOffset = (chPref?.audioOffsetMs?.takeIf { it != 0 } ?: st.audioSyncOffsetMs).coerceIn(-1000, 1000)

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
        )
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun createSmbDataSourceFactory(
        smbRelativePath: String? = null,
        expectedTargetId: String? = null,
        isGrowingProvider: () -> Boolean = { false },
    ): androidx.media3.datasource.DataSource.Factory =
        SmbDataSourceFactory(
            configProvider = { secretStore.getSmbDvrConfig() },
            relativePath = smbRelativePath,
            expectedTargetId = expectedTargetId,
            isGrowingProvider = isGrowingProvider,
        )

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun createSavedRecordingPlayer(
        channelId: String? = null,
        smbRelativePath: String? = null,
        expectedTargetId: String? = null,
        isGrowingProvider: () -> Boolean = { false },
    ): androidx.media3.exoplayer.ExoPlayer =
        playerPool.createSavedRecordingPlayer(
            config = currentEngineConfig(channelId = channelId),
            smbDataSourceFactory = createSmbDataSourceFactory(
                smbRelativePath = smbRelativePath,
                expectedTargetId = expectedTargetId,
                isGrowingProvider = isGrowingProvider,
            ),
            isGrowingProvider = isGrowingProvider,
        )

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
        val slot0 = playerPool.getSlot(0) ?: return true
        return slot0.currentChannelId != sp.activeChannelId
    }

    private fun syncLocalPlaybackActivityGate(): Boolean {
        val playerActive = playerPool.hasActivePlayback()
        com.dialbird.app.data.sync.PlaybackActivityGate.setLocalPlaybackActive(playerActive || savedRecordingOpen)
        return playerActive
    }

    private fun wirePlayerCallbacks() {
        playerPool.updateCaptionOffsetMs(_uiState.value.captionStyle.offsetMs)
        playerPool.onPoolChanged = {
            val active = syncLocalPlaybackActivityGate()
            _uiState.update { it.copy(playerPoolRevision = it.playerPoolRevision + 1, isVideoPlaying = active) }
        }
        playerPool.onPlaybackActivityChanged = {
            val active = syncLocalPlaybackActivityGate()
            _uiState.update { it.copy(isVideoPlaying = active) }
            updateScoreAlertPolling()
        }
        playerPool.onVideoFormatChanged = { slotIdx, w, h, fps, fpsFloat, dar ->
            if (slotIdx == 0 && !isSlot0CallbackStale()) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (isSlot0CallbackStale()) return@launch
                    val curSlot = playerPool.getSlot(0)
                    val hdrFmt = curSlot?.player?.videoFormat?.let { IptvPlayerPool.detectHdrFormat(it) } ?: "SDR"
                    _uiState.update { cur ->
                        cur.copy(
                            singlePlayer = cur.singlePlayer.copy(
                                decodedWidth = w,
                                decodedHeight = h,
                                decodedFps = fps,
                                decodedFpsFloat = fpsFloat,
                                displayAspectRatio = dar,
                            )
                        )
                    }
                    refreshTrackOptions(0)
                    val spState = _uiState.value.singlePlayer
                    val liveChId = spState.activeChannelId
                    val liveTitle = rawEnabledChannelsById[liveChId]?.title ?: spState.title
                    if (spState.isLiveStream && !spState.isCatchupPlayback && !spState.isReplayPlayback &&
                        liveChId.isNotEmpty() && w > 0 && h > 0
                    ) {
                        viewModelScope.launch(Dispatchers.IO) {
                            if (verifiedStreamStatsStore.record(liveChId, liveTitle, w, h, fps, hdrFmt)) {
                                val snap = verifiedStreamStatsStore.snapshot()
                                withContext(Dispatchers.Main.immediate) {
                                    _uiState.update { it.copy(verifiedStreamStats = snap) }
                                }
                            }
                        }
                    }
                }
            }
        }
        playerPool.onFirstVideoFrame = { slotIdx, url ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (slotIdx == 0 && !isSlot0CallbackStale()) {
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
                    val gen = playerPool.getSlot(0)?.prepGen ?: -1L
                    sustainedPlayJob = viewModelScope.launch {
                        delay(8_000L)
                        val curSlot = playerPool.getSlot(0)
                        if (curSlot == null || curSlot.prepGen != gen) return@launch
                        circuitBreaker.resetChannelFailures(url)
                        if (chId.isNotEmpty()) {
                            feedHealthStore.clearChannel(chId)
                            _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
                        }
                    }
                } else if (_uiState.value.activeSection == NavSection.MULTI_VIEW) {
                    val prevAudio = _uiState.value.multiView.audioPlayingTileIndex
                    _uiState.update { cur ->
                        if (slotIdx in cur.multiView.tileErrors || slotIdx in cur.multiView.tileErrorCodes) {
                            val cleared = cur.multiView.copy(
                                tileErrors = cur.multiView.tileErrors - slotIdx,
                                tileErrorCodes = cur.multiView.tileErrorCodes - slotIdx,
                            )
                            val restoredAudio = if (cleared.audioPlayingTileIndex !in cleared.tileChannels.indices || cleared.audioPlayingTileIndex in cleared.tileErrors) {
                                cleared.availableAudioTile(cleared.focusedTileIndex)
                            } else {
                                cleared.audioPlayingTileIndex
                            }
                            cur.copy(multiView = cleared.copy(audioPlayingTileIndex = restoredAudio))
                        } else {
                            cur
                        }
                    }
                    val nextAudio = _uiState.value.multiView.audioPlayingTileIndex
                    if (nextAudio != prevAudio) {
                        playerPool.setFocusedAudioSlot(nextAudio)
                    }
                }
            }
        }
        playerPool.onPlayWhenReadyChanged = { slotIdx, playWhenReady ->
            if (slotIdx == 0 && !isSlot0CallbackStale()) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (isSlot0CallbackStale()) return@launch
                    _uiState.update { cur ->
                        cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = !playWhenReady && !pausedByAfrResync))
                    }
                    if (!playWhenReady) {
                        stallWatchdogJob?.cancel()
                    }
                    if (backgroundLiveAudioActive && !isHostForeground && MediaPlaybackService.isRunning) {
                        val sp = _uiState.value.singlePlayer
                        MediaPlaybackService.update(
                            context = getApplication(),
                            title = sp.title,
                            subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                            isPlaying = playWhenReady,
                        )
                    }
                }
            }
        }
        playerPool.onPlaybackStateChanged = { slotIdx, state ->
            if (slotIdx == 0 && !isSlot0CallbackStale()) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (isSlot0CallbackStale()) return@launch
                    val buffering = state == Player.STATE_BUFFERING
                    _uiState.update { cur ->
                        cur.copy(
                            singlePlayer = cur.singlePlayer.copy(
                                isBuffering = buffering,
                                stallDetected = if (!buffering) false else cur.singlePlayer.stallDetected,
                            )
                        )
                    }
                    if (buffering && !_uiState.value.singlePlayer.isPaused) {
                        val gen = playerPool.getSlot(0)?.prepGen ?: -1L
                        restartStallWatchdog(gen)
                    } else if (state == Player.STATE_READY) {
                        stallWatchdogJob?.cancel()
                    }
                }
            }
        }
        playerPool.onCuesChanged = { slotIdx, cues ->
            if (slotIdx == 0 && !isSlot0CallbackStale()) {
                _subtitleCues.value = cues
            }
        }
        playerPool.onSeekableChanged = { slotIdx, isSeekable ->
            if (slotIdx == 0 && !isSlot0CallbackStale()) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (!isSlot0CallbackStale()) {
                        _uiState.update { cur ->
                            if (cur.singlePlayer.isSeekable == isSeekable) cur
                            else cur.copy(singlePlayer = cur.singlePlayer.copy(isSeekable = isSeekable))
                        }
                    }
                }
            }
        }
        playerPool.onExternalPlaybackCommand = { slotIdx, wantPlay ->
            if (slotIdx == 0) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (wantPlay) resumeSinglePlayerIfPaused() else pauseSinglePlayerIfPlaying()
                }
            }
        }
        playerPool.onExternalStopCommand = { slotIdx ->
            if (slotIdx == 0) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    closeSinglePlayer()
                }
            }
        }
        playerPool.onStreamEnded = { slotIdx ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                handleSlotStreamEnded(slotIdx)
            }
        }
        playerPool.onStreamUnavailableCode = { index, code, message ->
            handleStreamUnavailable(index, code, message)
        }
        playerPool.onPlayerError = { slotIdx, error, isCodecExhausted ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                handleSlotPlayerError(slotIdx, error, isCodecExhausted)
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
            if (nextAudio != previousAudio) playerPool.setFocusedAudioSlot(nextAudio)
            if (index == 0 && backgroundLiveAudioActive && !isHostForeground) {
                backgroundLiveAudioActive = false
                MediaPlaybackService.stop(getApplication())
            }
            showToast(message)
        }
    }

    private fun restartStallWatchdog(expectedGen: Long) {
        stallWatchdogJob?.cancel()
        if (expectedGen <= 0L) return
        stallWatchdogJob = viewModelScope.launch {
            delay(14_000L)
            val slot = playerPool.getSlot(0) ?: return@launch
            val st = _uiState.value.singlePlayer
            if (slot.prepGen == expectedGen && st.isSinglePlayerOpen && st.isBuffering && !st.isPaused) {
                _uiState.update { cur ->
                    cur.copy(singlePlayer = cur.singlePlayer.copy(stallDetected = true))
                }
            }
        }
    }

    private fun readStoredTitleOptimizerWords(): List<String> {
        val raw = prefs.getString("title_optimizer_words_json", null)
            ?: return com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_WORDS
        return runCatching {
            com.dialbird.app.data.mapping.TitleOptimizer.normalizeWords(prefJson.decodeFromString<List<String>>(raw))
        }.getOrElse { com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_WORDS }
    }

    private fun applyChannelFiltersAndBuckets(
        allEnabled: List<ChannelEntity>,
        hiddenGroups: Set<String>,
        groupPrefs: Map<String, GroupPrefEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules = _uiState.value.parent,
        sources: List<PlaylistSourceEntity> = _uiState.value.sources,
    ): Pair<List<ChannelEntity>, List<String>> {
        val st = _uiState.value
        val sourceTypes = HashMap<String, String>(sources.size)
        for (src in sources) sourceTypes[src.id] = src.sourceType
        return com.dialbird.app.data.mapping.CatalogSortPolicy.filterAndSortVisible(
            allEnabled = allEnabled,
            hiddenGroups = hiddenGroups,
            groupPrefs = groupPrefs,
            channelPrefs = channelPrefs,
            parent = parent,
            countryFilter = com.dialbird.app.data.mapping.CountryFilterConfig(
                allowedCountries = st.allowedCountries,
                includeUntagged = st.countryFilterIncludeUntagged,
            ),
            titleOptimizer = com.dialbird.app.data.mapping.TitleOptimizerConfig(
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
    ): List<PlaybackProgressEntity> = com.dialbird.app.data.config.ParentalGate.filterContinueWatching(
        items = items,
        rules = parent,
        recordings = recordings,
        allEnabledChannels = allEnabledChannels,
        channelPrefs = channelPrefs,
        channelsByIdOverride = channelsByIdOverride,
        channelsByFeedKey = channelsByFeedKey,
        channelsByNormTitle = channelsByNormTitle,
    )

    private fun scheduleTvHomeChannelSync() {
        val app = getApplication<Application>()
        if (!TvHomeChannelPublisher.isTvHomeSupported(app)) return
        val snap = _uiState.value
        val rawChannels = latestRawEnabledChannels.get().ifEmpty { snap.allEnabledChannels }
        if (!snap.hasLoadedCatalog || (rawChannels.isEmpty() && snap.sources.any { it.enabled })) return
        tvHomeChannelSyncJob?.cancel()
        tvHomeChannelSyncJob = viewModelScope.launch(Dispatchers.IO) {
            delay(500L)
            val st = _uiState.value
            val latestRaw = latestRawEnabledChannels.get().ifEmpty { st.allEnabledChannels }
            if (!st.hasLoadedCatalog || (latestRaw.isEmpty() && st.sources.any { it.enabled })) return@launch
            val byId = st.visibleChannels.associateBy { it.channelId }
            val orderedFavs = st.favoriteOrderIds.mapNotNull { byId[it] }
            val favSeen = orderedFavs.map { it.channelId }.toSet()
            val extraFavs = st.visibleChannels.filter { it.channelId in st.favoriteChannelIds && it.channelId !in favSeen }
            val favChannels = orderedFavs + extraFavs
            if (st.favoriteChannelIds.isNotEmpty() && favChannels.isEmpty() && st.visibleChannels.isEmpty()) return@launch
            val liveGames = (st.games + st.providerEvents).filter { it.isLive }
            TvHomeChannelPublisher.syncHomeChannel(
                context = app,
                favoriteChannels = favChannels,
                liveGames = liveGames,
                allEnabledChannels = latestRaw,
                channelPrefs = st.channelPrefs,
            )
        }
    }

    private fun scheduleTvHomeWatchNextSync(progressItems: List<PlaybackProgressEntity>) {
        val app = getApplication<Application>()
        if (!TvHomeChannelPublisher.isTvHomeSupported(app)) return
        val snap = _uiState.value
        if (!snap.hasLoadedCatalog || !hasLoadedRecordings || !hasLoadedReplays) return
        tvHomeWatchNextJob?.cancel()
        tvHomeWatchNextJob = viewModelScope.launch(Dispatchers.IO) {
            delay(400L)
            val st = _uiState.value
            val rawChannels = latestRawEnabledChannels.get().ifEmpty { st.allEnabledChannels }
            if (!st.hasLoadedCatalog || !hasLoadedRecordings || !hasLoadedReplays) return@launch
            val useRawIndexes = latestRawEnabledChannels.get().isNotEmpty() && rawEnabledChannelsById.isNotEmpty()
            TvHomeChannelPublisher.publishWatchNext(
                context = app,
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

    private fun localizedCtx(): Context = AppLocaleContext.wrap(getApplication())

    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) localizedCtx().getString(id) else localizedCtx().getString(id, *args)

    private fun quantity(@androidx.annotation.PluralsRes label: Int, count: Int, vararg args: Any): String =
        if (args.isEmpty()) localizedCtx().resources.getQuantityString(label, count, count)
        else localizedCtx().resources.getQuantityString(label, count, *args)

    private fun computeIdleSyncStatusText(sources: List<PlaylistSourceEntity>, visibleCount: Int): String {
        val enabled = sources.filter { it.enabled }
        return when {
            enabled.isEmpty() -> str(R.string.common_no_iptv_sources_configured)
            enabled.any { it.lastSyncError.isNotBlank() } -> {
                val errSrc = enabled.first { it.lastSyncError.isNotBlank() }
                "${errSrc.name}: ${errSrc.lastSyncError}"
            }
            else -> str(
                R.string.common_source_status_pair,
                quantity(R.plurals.sources, enabled.size),
                quantity(R.plurals.channels, visibleCount),
            )
        }
    }

    private fun refreshActiveConfiguredSecrets() {
        runCatching {
            StreamUrlResolver.updateActiveConfiguredSecrets(
                allSecrets = secretStore.allSecrets().values,
                extraEpgUrls = secretStore.allExtraEpgUrls().values,
                smbDvrConfig = secretStore.getSmbDvrConfig(),
                jellyfinConfig = secretStore.getJellyfinConfig(),
            )
        }
    }

    private fun extractDisplayOrigin(rawUrl: String): String {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return ""
        return "${parsed.scheme}://${parsed.host}"
    }

    private fun buildExtraEpgDisplayHosts(): Map<String, String> {
        val urls = runCatching { secretStore.allExtraEpgUrls() }.getOrDefault(emptyMap())
        val out = HashMap<String, String>(urls.size)
        for ((id, rawUrl) in urls) {
            val origin = extractDisplayOrigin(rawUrl)
            if (origin.isNotEmpty()) out[id] = origin
        }
        return out
    }

    private suspend fun migrateLegacyExtraEpgUrlsLocked() {
        configMutex.withLock {
            runCatching {
                val all = db.extraEpgSourceDao().getAll()
                val legacy = all.filter { it.epgUrl.isNotBlank() }
                if (legacy.isEmpty()) return
                val existingEncrypted = secretStore.allExtraEpgUrls()
                val toEncrypt = LinkedHashMap<String, String>()
                for (row in legacy) {
                    val url = row.epgUrl.trim()
                    if (url.isNotEmpty() && existingEncrypted[row.id].isNullOrBlank()) {
                        toEncrypt[row.id] = url
                    }
                }
                if (toEncrypt.isNotEmpty()) {
                    secretStore.setExtraEpgUrlsBatch(toEncrypt)
                }
                // Conditional column-only scrub so concurrent toggle/delete mutations are never overwritten.
                for (row in legacy) {
                    db.extraEpgSourceDao().clearLegacyUrl(row.id)
                }
            }
        }
    }

    private fun connectionBudgetAccounts(
        enabled: List<PlaylistSourceEntity>,
    ): Map<String, String>? {
        val accounts = try {
            MultiViewBudgetPolicy.groupAccounts(enabled) { id ->
                secretStore.getSecrets(id)
            }
        } catch (_: Exception) {
            return null
        }
        refreshActiveConfiguredSecrets()
        return accounts
    }

    private fun connectionBudget(
        enabled: List<PlaylistSourceEntity>,
        decoderCap: Int,
        eligibleChannels: List<ChannelEntity>,
        visibleCount: Int,
    ): MultiViewBudget {
        val accounts = connectionBudgetAccounts(enabled)
            ?: return MultiViewBudgetPolicy.computeBudget(emptyList(), decoderCap)
        return MultiViewBudgetPolicy.computeBudget(enabled, decoderCap, accounts, eligibleChannels, maxDistinctVisibleChannels = visibleCount)
    }

    private fun refreshProfileBudget() {
        val state = _uiState.value
        enforceMultiViewBudgetOnActiveSlots(MultiViewBudgetPolicy.computeBudget(
            state.sources.filter { it.enabled },
            state.multiViewDecoderCap,
            state.multiViewBudget.accountBySource,
            state.allEnabledChannels,
            maxDistinctVisibleChannels = state.visibleChannels.size,
        ))
    }

    private fun enforceMultiViewBudgetOnActiveSlots(budget: MultiViewBudget) {
        val st = _uiState.value
        val curMv = st.multiView
        if (!budget.isMultiViewSupported) {
            if (curMv.tileChannels.isNotEmpty() || st.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            _uiState.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    activeSection = if (cur.activeSection == NavSection.MULTI_VIEW) NavSection.TV_GUIDE else cur.activeSection,
                    multiView = MultiViewUiState(),
                )
            }
            return
        }
        val nextLayout = if (curMv.layout in budget.allowedLayouts) {
            curMv.layout
        } else {
            budget.allowedLayouts.firstOrNull() ?: "2-split"
        }
        val layoutCap = budget.maxTilesForLayout(nextLayout)
        if (curMv.tileChannels.isEmpty()) {
            _uiState.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = cur.multiView.copy(layout = nextLayout),
                )
            }
            return
        }
        val enabledSourcesById = st.sources.filter { it.enabled }.associateBy { it.id }
        val enabledById = st.allEnabledChannels.associateBy { it.channelId }
        val surviving = curMv.tileChannels.mapNotNull { old ->
            enabledById[old.channelId]?.takeIf { it.sourceId in enabledSourcesById }
        }
        val audibleId = curMv.tileChannels.getOrNull(curMv.audioPlayingTileIndex)?.channelId
        val retained = MultiViewBudgetPolicy.fitSelectionToLayout(surviving, surviving.indexOfFirst { it.channelId == audibleId }, layoutCap)
        val validAssigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = retained + (surviving - retained.toSet()),
            allEnabledChannels = st.allEnabledChannels,
            sourcesById = enabledSourcesById,
            maxTiles = layoutCap,
            accountBySource = budget.accountBySource,
        )
        val changedIds = validAssigned.map { it.channelId } != curMv.tileChannels.map { it.channelId }
        if (validAssigned.isEmpty()) {
            if (st.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            _uiState.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = cur.multiView.copy(
                        layout = nextLayout,
                        tileChannels = emptyList(),
                        focusedTileIndex = 0,
                        audioPlayingTileIndex = 0,
                        tileErrors = emptyMap(),
                        tileErrorCodes = emptyMap(),
                    ),
                )
            }
        } else if (changedIds) {
            if (st.activeSection == NavSection.MULTI_VIEW) {
                // Keep previous tileChannels/tileErrors intact so assignMultiViewChannels preserves recording-paused tiles.
                _uiState.update { cur ->
                    cur.copy(
                        multiViewBudget = budget,
                        multiView = cur.multiView.copy(layout = nextLayout),
                    )
                }
                assignMultiViewChannels(validAssigned)
            } else {
                val retainedIndex = validAssigned.indexOfFirst { it.channelId == audibleId }
                val nextFocus = if (retainedIndex >= 0) retainedIndex else curMv.focusedTileIndex.coerceIn(0, validAssigned.lastIndex)
                _uiState.update { cur ->
                    cur.copy(
                        multiViewBudget = budget,
                        multiView = cur.multiView.copy(
                            layout = nextLayout,
                            tileChannels = validAssigned,
                            focusedTileIndex = nextFocus,
                            audioPlayingTileIndex = nextFocus,
                            tileErrors = emptyMap(),
                            tileErrorCodes = emptyMap(),
                        ),
                    )
                }
            }
        } else {
            _uiState.update { cur ->
                cur.copy(
                    multiViewBudget = budget,
                    multiView = cur.multiView.copy(
                        layout = nextLayout,
                        tileChannels = validAssigned,
                    ),
                )
            }
        }
    }

    private suspend fun reloadCatalogFromDb() {
        val (sources, rawAllEnabled) = withContext(Dispatchers.IO) {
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

    /**
     * Conflated, generation-gated off-Main catalog filtering, sorting, and budget computation (E-M5).
     * Eliminates O(N log N) Main-thread stalls when Room emits back-to-back source/group/channel-pref changes.
     */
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
        val effParent = snap.parent
        val effRecordings = snap.recordings
        val effContinueWatching = rawContinueWatching
        val enabled = sources.filter { it.enabled }

        val computed = withContext(Dispatchers.Default) {
            val allowed = if (!effParent.restricted) {
                rawAllEnabled
            } else {
                rawAllEnabled.filter { ch ->
                    com.dialbird.app.data.config.ParentalGate.allowsChannel(
                        channel = ch,
                        rules = effParent,
                        customGroup = effChannelPrefs[ch.channelId]?.customGroup,
                    )
                }
            }
            val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                allEnabled = allowed,
                hiddenGroups = effHiddenGroups,
                groupPrefs = effGroupPrefs,
                channelPrefs = effChannelPrefs,
                parent = effParent,
                sources = sources,
            )
            val useRawIndexes = rawAllEnabled === latestRawEnabledChannels.get() &&
                rawEnabledChannelsById.size == rawAllEnabled.size &&
                rawEnabledChannelsById.isNotEmpty()
            val allowedById = if (!effParent.restricted && useRawIndexes) {
                rawEnabledChannelsById
            } else {
                allowed.associateBy { it.channelId }
            }
            val filteredCw = filterContinueWatchingForParent(
                items = effContinueWatching,
                parent = effParent,
                recordings = effRecordings,
                allEnabledChannels = rawAllEnabled,
                channelPrefs = effChannelPrefs,
                channelsByIdOverride = if (useRawIndexes) rawEnabledChannelsById else null,
                channelsByFeedKey = if (useRawIndexes) rawChannelsByFeedKey else null,
                channelsByNormTitle = if (useRawIndexes) rawChannelsByNormTitle else null,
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
            CatalogProjectionResult(
                allowed = allowed,
                allowedById = allowedById,
                visible = visibleFiltered,
                buckets = orderedBuckets,
                continueWatching = filteredCw,
                progressByKey = progressMap,
                customGroups = customGroups,
                unhealthyIds = feedHealthStore.unhealthyChannelIds(),
                budget = fastBudget,
            )
        }

        if (catalogProjectionGen.get() != gen || _uiState.value.parent != effParent) return
        enabledChannelsById = computed.allowedById
        sportsMatchCacheRef.set(null)
        _uiState.update { cur ->
            cur.copy(
                hasLoadedCatalog = true,
                sources = sources,
                groupPrefs = effGroupPrefs,
                hiddenGroups = effHiddenGroups,
                channelPrefs = effChannelPrefs,
                allEnabledChannels = computed.allowed,
                visibleChannels = computed.visible,
                buckets = computed.buckets,
                selectedBucket = cur.selectedBucket?.takeIf { it in computed.buckets },
                availableCustomGroups = computed.customGroups,
                continueWatching = computed.continueWatching,
                progressByKey = computed.progressByKey,
                unhealthyChannelIds = computed.unhealthyIds,
            )
        }
        if (!_uiState.value.isSyncing) {
            _syncStatusText.value = computeIdleSyncStatusText(sources, computed.visible.size)
        }
        enforceMultiViewBudgetOnActiveSlots(computed.budget)
        rehydratePendingCastTargetIfNeeded()
        if (recomputeConnectionBudget) {
            val bGen = budgetRefreshGen.incrementAndGet()
            budgetRefreshJob?.cancel()
            budgetRefreshJob = viewModelScope.launch {
                val accounts = withContext(Dispatchers.IO) {
                    connectionBudgetAccounts(enabled)
                }
                if (budgetRefreshGen.get() == bGen) {
                    val cur = _uiState.value
                    val fullBudget = if (accounts != null) {
                        MultiViewBudgetPolicy.computeBudget(
                            cur.sources.filter { it.enabled },
                            cur.multiViewDecoderCap,
                            accounts,
                            cur.allEnabledChannels,
                            maxDistinctVisibleChannels = cur.visibleChannels.size,
                        )
                    } else {
                        MultiViewBudgetPolicy.computeBudget(emptyList(), cur.multiViewDecoderCap)
                    }
                    enforceMultiViewBudgetOnActiveSlots(fullBudget)
                }
            }
        }
        scheduleStartupCatalogCacheSave()
        if (rebuildEpgAndSports) {
            rebuildEpgAndSportsIndex()
            scheduleTvHomeChannelSync()
            scheduleTvHomeWatchNextSync(rawContinueWatching)
        }
        if (triggerPostLoadActions) {
            maybeRestoreProcessDeathState(computed.allowed)
            maybeExecutePendingDeepLink()
            maybeAutoResumeLastChannel(computed.visible)
        }
    }

    private data class CatalogProjectionResult(
        val allowed: List<ChannelEntity>,
        val allowedById: Map<String, ChannelEntity>,
        val visible: List<ChannelEntity>,
        val buckets: List<String>,
        val continueWatching: List<PlaybackProgressEntity>,
        val progressByKey: Map<String, PlaybackProgressEntity>,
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
        val restoredMvIds = pendingRestoredMultiViewIds ?: return
        val st = _uiState.value
        if (st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isEmpty() && st.multiViewBudget.isMultiViewSupported && !st.cast.isConnectingOrConnected) {
            pendingRestoredMultiViewIds = null
            val byId = allowedChannels.associateBy { it.channelId }
            val resolved = restoredMvIds.mapNotNull { byId[it] }.filter { allowsChannelWithPrefs(it, st.parent, st.channelPrefs) }
            if (resolved.isNotEmpty()) {
                assignMultiViewChannels(resolved)
            }
        }
    }

    private fun observeDatabase() {
        viewModelScope.launch {
            db.recordingDao().observe().collectLatest { all ->
                hasLoadedRecordings = true
                _uiState.update { cur ->
                    val rawChannels = latestRawEnabledChannels.get().ifEmpty { cur.allEnabledChannels }
                    val filteredCw = filterContinueWatchingForParent(rawContinueWatching, cur.parent, all, rawChannels, cur.channelPrefs)
                    cur.copy(
                        recordings = all,
                        continueWatching = filteredCw,
                        progressByKey = filteredCw.associateBy { it.itemKey },
                    )
                }
                maybeExecutePendingDeepLink()
            }
        }
        viewModelScope.launch {
            db.playbackProgressDao().observeRecent(30).collectLatest { items ->
                rawContinueWatching = items
                _uiState.update { cur ->
                    val rawChannels = latestRawEnabledChannels.get().ifEmpty { cur.allEnabledChannels }
                    val filteredCw = filterContinueWatchingForParent(items, cur.parent, cur.recordings, rawChannels, cur.channelPrefs)
                    cur.copy(
                        continueWatching = filteredCw,
                        progressByKey = filteredCw.associateBy { it.itemKey },
                    )
                }
                scheduleTvHomeWatchNextSync(items)
            }
        }
        viewModelScope.launch {
            db.multiViewPresetDao().observeAll().collectLatest { presets ->
                _uiState.update { it.copy(multiViewPresets = presets) }
            }
        }
        viewModelScope.launch {
            db.extraEpgSourceDao().observeAll().collectLatest { extraSources ->
                val hosts = withContext(Dispatchers.IO) {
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
        viewModelScope.launch {
            db.autoDvrRuleDao().observeAll().collectLatest { rules ->
                _uiState.update { it.copy(autoDvrRules = rules) }
            }
        }
        viewModelScope.launch {
            SyncRepository.epgRevision.collectLatest { revision ->
                _uiState.update { it.copy(epgRevision = revision) }
            }
        }
        viewModelScope.launch {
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
            combine(
                db.playlistSourceDao().observeAll(),
                db.groupPrefDao().observeAll(),
                db.channelPrefDao().observeAll(),
                SyncRepository.catalogRevision,
            ) { sources, groupPrefsList, channelPrefsList, catalogRev ->
                CombineTuple(sources, groupPrefsList, channelPrefsList, catalogRev)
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
                    withContext(Dispatchers.IO) {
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
                lastSourceKeys = curSourceKeys
                lastGroupPrefs = groupPrefsList
                lastChannelPrefsById = channelMap
                lastCatalogRev = catalogRev
                if (!needsProjection) {
                    _uiState.update { it.copy(sources = sources, channelPrefs = channelMap) }
                    if (epgPrefsChanged) rebuildEpgAndSportsIndex()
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
            }
        }

        viewModelScope.launch {
            db.favoriteDao().observeAll().collectLatest { favs ->
                hasLiveFavoritesFromRoom = true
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

        viewModelScope.launch {
            db.recentChannelDao().observeRecents(40).collectLatest { recents ->
                hasLiveRecentsFromRoom = true
                _uiState.update { it.copy(recentChannelIds = recents.map { r -> r.channelId }) }
                if (catalogProjectionGen.get() > 0L) scheduleStartupCatalogCacheSave()
            }
        }

        viewModelScope.launch {
            db.reminderDao().observePending().collectLatest { reminders ->
                _uiState.update { it.copy(reminders = reminders) }
                val activeId = _uiState.value.activeReminderBanner?.reminder?.reminderId
                if (activeId != null && reminders.none { it.reminderId == activeId }) {
                    val stillExists = withContext(Dispatchers.IO) {
                        db.reminderDao().getById(activeId) != null
                    }
                    if (!stillExists) dismissReminderBanner(acknowledge = false)
                }
            }
        }

        viewModelScope.launch {
            combine(db.sportsReplayDao().observeAll(), db.playlistSourceDao().observeAll()) { reps, srcs ->
                reps to srcs
            }.collectLatest { (reps, srcs) ->
                val (deduped, countsBySource) = withContext(Dispatchers.Default) {
                    val valid = reps.filter { com.dialbird.app.data.mapping.SportsReplayFilter.isReplayItem(it.categoryName, it.title) }
                    val counts = valid.groupingBy { it.sourceId }.eachCount()
                    val priorities = srcs.associate { it.id to it.priority }
                    com.dialbird.app.data.mapping.SportsReplayFilter.deduplicateReplays(valid, priorities) to counts
                }
                rawReplays = deduped
                hasLoadedReplays = true
                sportsReplaysGen.incrementAndGet()
                _uiState.update {
                    val visibleReplays = if (it.parent.restricted && it.parent.lockReplays) emptyList() else rawReplays
                    it.copy(
                        sportsReplays = visibleReplays,
                        replayCountsBySource = countsBySource,
                    )
                }
                catalogIndex?.replays = _uiState.value.sportsReplays
                recomputeMatchedSports()
                rehydratePendingCastTargetIfNeeded()
                maybeExecutePendingDeepLink()
            }
        }

        viewModelScope.launch {
            db.myTeamDao().observeAll().collectLatest { teams ->
                _uiState.update { it.copy(myTeamEntities = teams) }
                recomputeMatchedSports()
            }
        }
    }

    private fun startReminderWatcher() {
        reminderTickerJob?.cancel()
        reminderTickerJob = viewModelScope.launch {
            val nowSec = System.currentTimeMillis() / 1000L
            withContext(Dispatchers.IO) { db.reminderDao().pruneExpired(nowSec - 3600L) }
            while (isHostForeground && !_uiState.value.isInPictureInPictureMode) {
                val state = _uiState.value
                val now = System.currentTimeMillis() / 1000L
                if (state.activeReminderBanner == null && !savedRecordingOpen) {
                    val due = state.reminders.firstOrNull { reminder ->
                        !reminder.fired && reminder.triggerEpochSec in (now - 3600L)..(now + 15L) &&
                            (!state.parent.restricted || enabledChannelsById.containsKey(reminder.channelId))
                    }
                    if (due != null) {
                        val title = enabledChannelsById[due.channelId]?.title
                        triggerReminderBanner(due, title ?: due.subtitle, missed = due.triggerEpochSec < now - 15L)
                    }
                }
                delay(10_000L)
            }
        }
    }

    private fun syncForegroundReminderHandler() {
        val canHandle = isHostForeground && !_uiState.value.isInPictureInPictureMode && !savedRecordingOpen
        if (canHandle) {
            com.dialbird.app.reminder.ForegroundReminderCoordinator.registerForegroundEntityHandler { reminder ->
                handleForegroundAlarmReminderSync(reminder)
            }
            com.dialbird.app.reminder.ForegroundReminderCoordinator.registerForegroundHandler { reminderId ->
                handleForegroundAlarmReminderByIdSync(reminderId)
            }
        } else {
            com.dialbird.app.reminder.ForegroundReminderCoordinator.registerForegroundHandler(null)
            handoffActiveReminderBannerToNotificationIfNeeded()
        }
    }

    private fun handleForegroundAlarmReminderByIdSync(reminderId: String): Boolean {
        val rem = _uiState.value.reminders.firstOrNull { it.reminderId == reminderId } ?: return false
        return handleForegroundAlarmReminderSync(rem)
    }

    private fun handleForegroundAlarmReminderSync(reminder: ReminderEntity): Boolean {
        if (!isHostForeground || _uiState.value.isInPictureInPictureMode || savedRecordingOpen) return false
        return runCatching {
            kotlinx.coroutines.runBlocking(Dispatchers.Main.immediate) {
                kotlinx.coroutines.withTimeoutOrNull(1_500L) {
                    if (!isHostForeground || _uiState.value.isInPictureInPictureMode || savedRecordingOpen) {
                        return@withTimeoutOrNull false
                    }
                    val st = _uiState.value
                    if (st.activeReminderBanner?.reminder?.reminderId == reminder.reminderId) {
                        return@withTimeoutOrNull true
                    }
                    if (reminder.fired) return@withTimeoutOrNull false
                    if (st.parent.restricted && !enabledChannelsById.containsKey(reminder.channelId)) {
                        return@withTimeoutOrNull false
                    }
                    val title = enabledChannelsById[reminder.channelId]?.title
                    triggerReminderBanner(reminder, title ?: reminder.subtitle, missed = false)
                    _uiState.value.activeReminderBanner?.reminder?.reminderId == reminder.reminderId
                } ?: false
            }
        }.getOrDefault(false)
    }

    private fun handoffActiveReminderBannerToNotificationIfNeeded() {
        val activeBanner = _uiState.value.activeReminderBanner ?: return
        reminderCountdownJob?.cancel()
        com.dialbird.app.reminder.ForegroundReminderCoordinator.activeBannerReminderId = null
        _uiState.update { it.copy(activeReminderBanner = null) }
        val reminder = activeBanner.reminder
        if (reminder.fired) return
        viewModelScope.launch(Dispatchers.IO) {
            val appCtx = getApplication<Application>()
            val current = db.reminderDao().getById(reminder.reminderId) ?: return@launch
            if (!current.fired) {
                db.reminderDao().markFired(current.reminderId)
                val rules = ParentalControls(appCtx).rules()
                if (rules.restricted && current.channelId.isNotBlank()) {
                    val channel = db.channelDao().getById(current.channelId)
                    val customGroup = db.channelPrefDao().getById(current.channelId)?.customGroup
                    val blocked = if (channel != null) {
                        !com.dialbird.app.data.config.ParentalGate.allowsChannel(channel, rules, customGroup)
                    } else {
                        true
                    }
                    if (blocked) return@launch
                }
                com.dialbird.app.reminder.ReminderAlarmReceiver.postReminderNotificationNow(appCtx, current)
            }
        }
    }

    private fun triggerReminderBanner(reminder: ReminderEntity, channelTitle: String, missed: Boolean) {
        reminderCountdownJob?.cancel()
        com.dialbird.app.reminder.ForegroundReminderCoordinator.activeBannerReminderId = reminder.reminderId
        _uiState.update {
            it.copy(
                activeReminderBanner = ReminderBannerState(
                    reminder = reminder,
                    channelTitle = channelTitle,
                    secondsRemaining = if (missed) null else 15,
                )
            )
        }
        if (missed) return
        reminderCountdownJob = viewModelScope.launch {
            for (sec in 14 downTo 0) {
                delay(1_000L)
                val cur = _uiState.value.activeReminderBanner ?: return@launch
                if (cur.reminder.reminderId != reminder.reminderId) return@launch
                _uiState.update { it.copy(activeReminderBanner = cur.copy(secondsRemaining = sec)) }
            }
            tuneActiveReminderBanner()
        }
    }

    fun dismissReminderBanner(acknowledge: Boolean = true) {
        reminderCountdownJob?.cancel()
        val banner = _uiState.value.activeReminderBanner ?: return
        val id = banner.reminder.reminderId
        if (com.dialbird.app.reminder.ForegroundReminderCoordinator.activeBannerReminderId == id) {
            com.dialbird.app.reminder.ForegroundReminderCoordinator.activeBannerReminderId = null
        }
        _uiState.update { state ->
            state.copy(activeReminderBanner = null,
                reminders = if (acknowledge) state.reminders.filterNot { it.reminderId == id } else state.reminders)
        }
        if (acknowledge) viewModelScope.launch(Dispatchers.IO) {
            db.reminderDao().markFired(id)
            ReminderScheduler.cancelReminder(getApplication(), id)
        }
    }

    fun setSavedRecordingOpen(open: Boolean) {
        savedRecordingOpen = open
        syncLocalPlaybackActivityGate()
        syncForegroundReminderHandler()
        if (open && _uiState.value.activeReminderBanner != null) {
            dismissReminderBanner(acknowledge = false)
        }
    }

    fun tuneActiveReminderBanner() {
        if (!isHostForeground || _uiState.value.isInPictureInPictureMode || savedRecordingOpen) return
        val banner = _uiState.value.activeReminderBanner ?: return
        dismissReminderBanner()
        val ch = enabledChannelsById[banner.reminder.channelId]
        if (ch != null) {
            openChannelInSinglePlayer(ch, gameId = banner.reminder.gameId.takeIf { it.isNotBlank() })
        } else {
            showToast(str(R.string.err_reminder_toast, banner.reminder.title))
        }
    }

    fun scheduleReminder(
        title: String,
        subtitle: String,
        channelId: String,
        gameId: String,
        triggerEpochSec: Long,
    ) {
        if (channelId.isNotBlank() && !allowsChannelIdWithPrefs(channelId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val id = if (gameId.isNotBlank()) "game_$gameId" else "epg_${channelId}_$triggerEpochSec"
            val entity = ReminderEntity(
                reminderId = id,
                title = title,
                subtitle = subtitle,
                channelId = channelId,
                gameId = gameId,
                triggerEpochSec = triggerEpochSec,
                fired = false,
            )
            db.reminderDao().upsert(entity)
            val exactScheduled = ReminderScheduler.scheduleReminder(getApplication(), entity)
            withContext(Dispatchers.Main.immediate) {
                if (!exactScheduled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !exactAlarmReminderWarned) {
                    exactAlarmReminderWarned = true
                    showToast(str(R.string.recordings_alarm_permission_prompt))
                } else {
                    showToast(str(R.string.err_reminder_set, title))
                }
            }
        }
    }

    fun cancelReminder(reminderId: String) {
        if (_uiState.value.activeReminderBanner?.reminder?.reminderId == reminderId) {
            dismissReminderBanner(acknowledge = false)
        }
        viewModelScope.launch(Dispatchers.IO) {
            db.reminderDao().deleteById(reminderId)
            ReminderScheduler.cancelReminder(getApplication(), reminderId)
        }
        showToast(str(R.string.err_reminder_removed))
    }

    fun handleReminderDeepLink(reminderId: String, channelId: String, gameId: String = "") {
        if (reminderId.isNotBlank()) {
            if (_uiState.value.activeReminderBanner?.reminder?.reminderId == reminderId) {
                dismissReminderBanner(acknowledge = false)
            }
            viewModelScope.launch(Dispatchers.IO) {
                db.reminderDao().markFired(reminderId)
                ReminderScheduler.cancelReminder(getApplication(), reminderId)
            }
        }
        if (channelId.isNotBlank()) {
            pendingDeepLink = PendingDeepLink.Channel(
                channelId = channelId,
                gameId = gameId.takeIf { it.isNotBlank() },
                reminderId = reminderId.takeIf { it.isNotBlank() },
            )
            maybeExecutePendingDeepLink()
        }
    }

    fun handleDeepLinkChannel(channelId: String) {
        if (channelId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Channel(channelId = channelId, fromExternalLauncher = true)
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkReplay(replayId: String) {
        if (replayId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Replay(replayId = replayId, fromExternalLauncher = true)
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkRecording(recordingId: String) {
        if (recordingId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Recording(recordingId = recordingId, fromExternalLauncher = true)
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkCatchup(channelId: String, startEpochSec: Long) {
        if (channelId.isBlank() || startEpochSec <= 0L) return
        pendingDeepLink = PendingDeepLink.Catchup(channelId = channelId, startEpochSec = startEpochSec, fromExternalLauncher = true)
        maybeExecutePendingDeepLink()
    }

    fun consumePendingOpenRecordingId() {
        if (_uiState.value.pendingOpenRecordingId != null) {
            _uiState.update { it.copy(pendingOpenRecordingId = null) }
        }
    }

    private fun maybeExecutePendingDeepLink() {
        val pending = pendingDeepLink ?: return
        if (!isHostForeground) return
        val st = _uiState.value
        if (!st.onboardingCompleted || st.showOnboardingOverlay) return
        if (SystemClock.elapsedRealtime() - pending.createdAtMs > 15_000L) {
            pendingDeepLink = null
            showToast(str(R.string.err_channel_no_longer_available))
            return
        }
        val effectiveRules = if (pending.fromExternalLauncher) {
            com.dialbird.app.data.config.ParentalGate.forExternalLauncher(st.parent)
        } else {
            st.parent
        }
        val catalogLoaded = st.sources.isNotEmpty() && !st.isSyncing
        when (pending) {
            is PendingDeepLink.Channel -> {
                val ch = enabledChannelsById[pending.channelId]
                if (ch == null) {
                    if (catalogLoaded && st.allEnabledChannels.isNotEmpty()) {
                        pendingDeepLink = null
                        showToast(str(R.string.err_channel_no_longer_available))
                    }
                    return
                }
                pendingDeepLink = null
                if (!allowsChannelWithPrefs(ch, effectiveRules, st.channelPrefs)) {
                    selectSection(NavSection.SETTINGS)
                    return
                }
                openChannelInSinglePlayer(ch, gameId = pending.gameId)
            }
            is PendingDeepLink.Replay -> {
                if (effectiveRules.restricted && effectiveRules.lockReplays) {
                    pendingDeepLink = null
                    selectSection(NavSection.SETTINGS)
                    return
                }
                val replay = st.sportsReplays.firstOrNull { it.replayId == pending.replayId }
                    ?: return
                pendingDeepLink = null
                openSportsReplay(replay)
            }
            is PendingDeepLink.Catchup -> {
                if (effectiveRules.restricted && effectiveRules.lockReplays) {
                    pendingDeepLink = null
                    selectSection(NavSection.SETTINGS)
                    return
                }
                val ch = enabledChannelsById[pending.channelId]
                if (ch == null) {
                    if (catalogLoaded && st.allEnabledChannels.isNotEmpty()) {
                        pendingDeepLink = null
                        showToast(str(R.string.err_channel_no_longer_available))
                    }
                    return
                }
                pendingDeepLink = null
                if (!allowsChannelWithPrefs(ch, effectiveRules, st.channelPrefs)) {
                    selectSection(NavSection.SETTINGS)
                    return
                }
                viewModelScope.launch {
                    val prog = withContext(Dispatchers.IO) {
                        val candidates = queryChannelPrograms(
                            channels = listOf(ch),
                            windowStartSec = pending.startEpochSec - 3600L,
                            windowEndSec = pending.startEpochSec + 3600L,
                        )[ch.channelId].orEmpty()
                        candidates.minByOrNull {
                            minOf(
                                kotlin.math.abs(it.providerStartEpochSec() - pending.startEpochSec),
                                kotlin.math.abs(it.startEpochSec - pending.startEpochSec),
                            )
                        }?.takeIf {
                            kotlin.math.abs(it.providerStartEpochSec() - pending.startEpochSec) <= 600L ||
                                kotlin.math.abs(it.startEpochSec - pending.startEpochSec) <= 600L
                        }
                    }
                    if (prog != null) {
                        openCatchupProgram(ch, prog)
                    } else {
                        openChannelInSinglePlayer(ch)
                    }
                }
            }
            is PendingDeepLink.Recording -> {
                val rec = st.recordings.firstOrNull { it.id == pending.recordingId }
                    ?: return
                pendingDeepLink = null
                val byId = rawEnabledChannelsById.ifEmpty {
                    enabledChannelsById.ifEmpty { st.allEnabledChannels.associateBy { it.channelId } }
                }
                val useRawSecondary = rawEnabledChannelsById.isNotEmpty() && byId === rawEnabledChannelsById
                val allowed = com.dialbird.app.data.config.ParentalGate.allowsRecording(
                    recording = rec,
                    channelsById = byId,
                    rules = effectiveRules,
                    channelPrefs = st.channelPrefs,
                    channelsByFeedKey = if (useRawSecondary) rawChannelsByFeedKey else null,
                    channelsByNormTitle = if (useRawSecondary) rawChannelsByNormTitle else null,
                )
                if (!allowed) {
                    selectSection(NavSection.SETTINGS)
                    return
                }
                closeSinglePlayer()
                selectSection(NavSection.RECORDINGS)
                _uiState.update { it.copy(pendingOpenRecordingId = rec.id) }
            }
        }
    }

    private fun maybeSyncOnLaunch() {
        val st = _uiState.value
        if (!st.syncOnLaunch) return
        if (com.dialbird.app.data.sync.PlaybackActivityGate.isPlaybackActiveOrRecent()) return
        viewModelScope.launch(Dispatchers.IO) {
            val network = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
            val caps = network?.getNetworkCapabilities(network.activeNetwork)
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@launch
            if (!_uiState.value.syncOnMetered && network.isActiveNetworkMetered) return@launch
            val enabled = db.playlistSourceDao().getEnabled()
            val extraEnabled = db.extraEpgSourceDao().getEnabled()
            if (enabled.isEmpty() && extraEnabled.isEmpty()) return@launch
            val nowSec = System.currentTimeMillis() / 1000L
            val staleAgeSec = BackgroundSyncPolicy.clampIntervalHours(_uiState.value.epgRefreshIntervalHours) * 3600L
            val anyNeverSynced = enabled.any { it.lastSyncEpochSec == 0L }
            val anyPlaylistStale = enabled.any {
                it.lastSyncEpochSec == 0L || nowSec < it.lastSyncEpochSec || (nowSec - it.lastSyncEpochSec) >= staleAgeSec
            }
            val anyExtraStale = extraEnabled.any {
                it.lastSyncEpochSec == 0L || nowSec < it.lastSyncEpochSec || (nowSec - it.lastSyncEpochSec) >= staleAgeSec
            }
            if (!anyPlaylistStale && !anyExtraStale) return@launch
            val scope = _uiState.value.bgSyncScope
            withContext(Dispatchers.Main.immediate) {
                when {
                    anyNeverSynced || (anyPlaylistStale && scope == BackgroundSyncScope.FULL_CATALOG_AND_EPG) ->
                        syncAllSources()
                    anyPlaylistStale || anyExtraStale ->
                        syncEpgOnlyNow()
                }
            }
        }
    }

    private fun maybeAutoResumeLastChannel(visible: List<ChannelEntity>) {
        if (!isHostForeground || autoResumedOnce || !_uiState.value.autoResumeLastChannel || _uiState.value.singlePlayer.isSinglePlayerOpen) return
        val lastId = _uiState.value.lastChannelId ?: return
        val ch = visible.firstOrNull { it.channelId == lastId } ?: return
        autoResumedOnce = true
        openChannelInSinglePlayer(ch)
    }

    private fun rebuildEpgAndSportsIndex() {
        epgReloadJob?.cancel()
        if (!isHostForeground) return
        val expectedEpgGen = epgIndexGen.incrementAndGet()
        epgReloadJob = viewModelScope.launch(Dispatchers.IO) {
            val state = _uiState.value
            val effParent = state.parent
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
            withContext(Dispatchers.Main.immediate) {
                if (epgIndexGen.get() != expectedEpgGen || _uiState.value.parent.restricted != effParent.restricted) return@withContext
                catalogIndex = index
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
            var nextEventRefresh = 0L
            val sportsChannels = state.visibleChannels.filter(com.dialbird.app.sports.ProviderEvents::candidate)
            val maxSrcOff = enabledSources.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            while (true) {
                val published = SyncRepository.epgRevision.value
                if (published != revision) {
                    revision = published
                    cache = GuideSummaryCache(epgChannels)
                    nextEventRefresh = 0L
                }
                val now = System.currentTimeMillis() / 1000L
                val summaries = cache.refresh(now) { batch, from, to ->
                    ensureActive()
                    queryChannelPrograms(batch, from, to, sourcesByIdOverride = allSourcesById, maxSrcOffOverride = maxSrcOff)
                }
                if (summaries != null) withContext(Dispatchers.Main.immediate) {
                    if (epgIndexGen.get() != expectedEpgGen || _uiState.value.parent.restricted != effParent.restricted) return@withContext
                    _uiState.update { cur ->
                        val updatedSp = if (cur.singlePlayer.isSinglePlayerOpen && cur.singlePlayer.isLiveStream) {
                            val chId = cur.singlePlayer.activeChannelId
                            val ch = enabledChannelsById[chId]
                            val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(summaries[chId].orEmpty(), now)
                            val canStartOver = ch != null && ch.hasCatchup && nowProg != null &&
                                StreamUrlResolver.isCatchupAvailable(ch, nowProg, now) &&
                                !(cur.parent.restricted && cur.parent.lockReplays)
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
                        cur.copy(epgByChannelId = summaries, epgSummaryEpochSec = now, singlePlayer = updatedSp)
                    }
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
                                val relevant = rows.filter { now in it.startEpochSec until it.endEpochSec ||
                                    SmartChannelMapper.isNamedProviderEvent(it.title) || SmartChannelMapper.isNamedProviderEvent(it.subtitle) }
                                if (relevant.isNotEmpty()) programs[channelId] = relevant
                            }
                        }
                    }
                    val listings = com.dialbird.app.sports.ProviderEvents.discover(sportsChannels, programs, now)
                    withContext(Dispatchers.Main.immediate) {
                        if (epgIndexGen.get() == expectedEpgGen && _uiState.value.parent.restricted == effParent.restricted) {
                            _uiState.update { it.copy(providerEvents = listings) }
                        }
                    }
                    nextEventRefresh = now + 300L
                }
                if (epgChannels.isEmpty() && sportsChannels.isEmpty()) break
                val waitMs = cache.delayMillis(System.currentTimeMillis() / 1000L)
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
    ): Map<String, List<EpgProgramEntity>> = withContext(Dispatchers.IO) {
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
            if (com.dialbird.app.data.config.ParentalGate.allowsChannel(ch, rules, chPrefs[ch.channelId]?.customGroup)) {
                allowedNativeTvgs.add(tvg)
            } else {
                blockedCustomTvgs.add(tvg)
            }
        }
        if (blockedCustomTvgs.isEmpty()) return chPrefs
        var mutated = false
        val sanitized = HashMap<String, ChannelPrefEntity>(chPrefs.size)
        for ((chId, pref) in chPrefs) {
            val rawCustomTvg = pref.customEpgTvgId.trim().lowercase(Locale.US)
            if (rawCustomTvg.isNotEmpty() && rawCustomTvg in blockedCustomTvgs && rawCustomTvg !in allowedNativeTvgs) {
                sanitized[chId] = pref.copy(customEpgTvgId = "")
                mutated = true
            } else {
                sanitized[chId] = pref
            }
        }
        return if (mutated) sanitized else chPrefs
    }

    // Room reads run on IO. A sports match asks only for its candidates and kickoff window.
    private fun queryChannelPrograms(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
        sourcesByIdOverride: Map<String, PlaylistSourceEntity>? = null,
        maxSrcOffOverride: Int? = null,
    ): Map<String, List<EpgProgramEntity>> {
        if (channels.isEmpty()) return emptyMap()
        val st = _uiState.value
        val safeChPrefs = sanitizeChannelPrefsForParental(st.channelPrefs, st.parent)
        val allSourcesById = sourcesByIdOverride ?: st.sources.associateBy { it.id }
        val maxSrcOff = maxSrcOffOverride
            ?: allSourcesById.values.filter { it.enabled }.maxOfOrNull { abs(it.epgOffsetMinutes) }
            ?: 0
        var maxChOff = 0
        val tvgs = LinkedHashSet<String>(channels.size)
        for (ch in channels) {
            val pref = safeChPrefs[ch.channelId]
            val effTvg = pref?.customEpgTvgId?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
                ?: ch.tvgIdLower
            if (effTvg.isNotEmpty()) tvgs.add(effTvg)
            val off = abs(pref?.epgOffsetMinutes ?: 0)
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
        withContext(Dispatchers.IO) {
            val nowSec = System.currentTimeMillis() / 1000L
            val lookbackDays = maxOf(2, channel.catchupDays).coerceIn(1, 7)
            queryChannelPrograms(
                channels = listOf(channel),
                windowStartSec = nowSec - (lookbackDays * 86_400L),
                windowEndSec = nowSec + (48L * 3600L),
            )[channel.channelId].orEmpty()
        }

    fun configureDeviceFormFactor(isTv: Boolean, pipSupported: Boolean, tvPipSupported: Boolean = false) {
        val defaultMode = AppThemeMode.fromPref(prefs.getString("theme_mode", null), isTvDefault = isTv)
        _uiState.update {
            it.copy(
                isTvDevice = isTv,
                supportsHandheldPip = pipSupported,
                supportsTvPip = tvPipSupported,
                themeMode = defaultMode,
            )
        }
        // Strictly handheld-only: never initialize Cast SDK or MediaRouter on TV devices.
        if (!isTv) {
            wireCastControllerIfNeeded()
            castController.initializeIfAllowed(isTvDevice = false)
        }
    }

    private fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
        rawEnabledChannelsById[channel.channelId]
            ?: enabledChannelsById[channel.channelId]
            ?: channel

    private fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules = _uiState.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = _uiState.value.channelPrefs,
    ): Boolean {
        if (!rules.restricted) return true
        val raw = rawEnabledChannelsById[channel.channelId] ?: return false
        val customGroup = channelPrefs[channel.channelId]?.customGroup
        return com.dialbird.app.data.config.ParentalGate.allowsChannel(raw, rules, customGroup) &&
            com.dialbird.app.data.config.ParentalGate.allowsChannel(channel, rules, customGroup)
    }

    private fun allowsChannelIdWithPrefs(
        channelId: String,
        rules: ParentRules = _uiState.value.parent,
        channelPrefs: Map<String, ChannelPrefEntity> = _uiState.value.channelPrefs,
    ): Boolean {
        if (!rules.restricted) return true
        val raw = rawEnabledChannelsById[channelId] ?: return false
        return com.dialbird.app.data.config.ParentalGate.allowsChannel(
            channel = raw,
            rules = rules,
            customGroup = channelPrefs[channelId]?.customGroup,
        )
    }

    fun isChannelAllowedByParental(channel: ChannelEntity): Boolean =
        allowsChannelWithPrefs(channel, _uiState.value.parent, _uiState.value.channelPrefs)

    fun canEnterPictureInPicture(): Boolean {
        if (_uiState.value.cast.isConnectingOrConnected) return false
        val st = _uiState.value
        val rules = st.parent.copy(unlocked = false)
        return when (val target = activeTarget) {
            is ActivePlaybackTarget.LiveChannel -> allowsChannelWithPrefs(target.channel, rules, st.channelPrefs)
            is ActivePlaybackTarget.CatchupProgram -> allowsChannelWithPrefs(target.channel, rules, st.channelPrefs) && !(rules.restricted && rules.lockReplays)
            is ActivePlaybackTarget.ReplayVod -> !(rules.restricted && rules.lockReplays)
            is ActivePlaybackTarget.IptvVodItem -> !(rules.restricted && rules.lockReplays) &&
                com.dialbird.app.data.config.ParentalGate.allowsVodCategory(target.item.categoryName, rules)
            is ActivePlaybackTarget.JellyfinItemTarget -> !(rules.restricted && rules.lockReplays) &&
                com.dialbird.app.data.config.ParentalGate.allowsVodCategory(target.item.libraryViewName, rules)
            null -> false
        }
    }

    fun relockForPictureInPicture() {
        if (!_uiState.value.parent.enabled) return
        parentSession++
        if (!_uiState.value.parent.unlocked) return
        if (!canEnterPictureInPicture()) {
            lockParentalControls()
            return
        }
        stopLanOnboarding()
        applyParentRules(parental.rules())
    }

    fun setInPictureInPictureMode(inPip: Boolean) {
        if (_uiState.value.isInPictureInPictureMode == inPip) return
        _uiState.update { it.copy(isInPictureInPictureMode = inPip) }
        syncForegroundReminderHandler()
        setSportsForeground(isHostForeground && !inPip)
        if (inPip) {
            relockForPictureInPicture()
            reminderTickerJob?.cancel()
            dismissReminderBanner(acknowledge = false)
        } else if (isHostForeground) {
            startReminderWatcher()
        }
    }

    fun openOnboardingWizard(startStep: Int = 0) {
        if (_uiState.value.parent.restricted) return selectSection(NavSection.SETTINGS)
        _uiState.update {
            it.copy(
                showOnboardingOverlay = true,
                onboardingInitialStep = startStep.coerceIn(0, 4),
                onboardingCanDismiss = true,
            )
        }
    }

    fun finishOnboarding() {
        stopLanOnboarding()
        prefs.edit().putBoolean("onboarding_completed", true).apply()
        _uiState.update {
            it.copy(
                onboardingCompleted = true,
                showOnboardingOverlay = false,
                onboardingCanDismiss = true,
            )
        }
        reclassifyLocalChannelsAsync()
        refreshSportsData(force = false)
        maybeExecutePendingDeepLink()
    }

    fun toggleRegionSelection(region: String) {
        val current = _uiState.value.selectedRegions.toMutableSet()
        val wasSelected = region in current
        if (wasSelected) current.remove(region) else current.add(region)
        val regionMetros = _uiState.value.availableMetros.filter { it.region == region }.map { it.key }.toSet()
        val updatedMetros = _uiState.value.selectedMetros.toMutableSet()
        if (wasSelected) updatedMetros.removeAll(regionMetros) else updatedMetros.addAll(regionMetros)

        prefs.edit()
            .putStringSet("selected_regions", current.toHashSet())
            .putStringSet("selected_metros", updatedMetros.toHashSet())
            .apply()
        _uiState.update { it.copy(selectedRegions = current, selectedMetros = updatedMetros) }
        reclassifyLocalChannelsAsync()
    }

    fun toggleMetroSelection(metroKey: String) {
        val updatedMetros = _uiState.value.selectedMetros.toMutableSet()
        val added = updatedMetros.add(metroKey)
        if (!added) updatedMetros.remove(metroKey)
        val metroObj = _uiState.value.availableMetros.firstOrNull { it.key == metroKey }
        val updatedRegions = _uiState.value.selectedRegions.toMutableSet()
        if (metroObj != null && metroObj.region.isNotBlank()) {
            val regionMetros = _uiState.value.availableMetros
                .filter { it.region == metroObj.region }
                .map { it.key }
            if (added && regionMetros.all { it in updatedMetros }) {
                updatedRegions.add(metroObj.region)
            } else if (!added) {
                updatedRegions.remove(metroObj.region)
            }
        }
        prefs.edit()
            .putStringSet("selected_regions", updatedRegions.toHashSet())
            .putStringSet("selected_metros", updatedMetros.toHashSet())
            .apply()
        _uiState.update { it.copy(selectedRegions = updatedRegions, selectedMetros = updatedMetros) }
        reclassifyLocalChannelsAsync()
    }

    fun toggleLeagueSelection(leagueKey: String) {
        val updated = _uiState.value.enabledLeagues.toMutableSet()
        if (!updated.add(leagueKey)) updated.remove(leagueKey)
        setEnabledLeagues(updated)
    }

    fun setEnabledLeagues(leagues: Set<String>) {
        prefs.edit().putStringSet("enabled_leagues", leagues.toHashSet()).apply()
        _uiState.update { cur ->
            val nextSelected = if (cur.selectedLeague in leagues || cur.selectedLeague == "all") {
                cur.selectedLeague
            } else {
                leagues.firstOrNull() ?: "all"
            }
            cur.copy(enabledLeagues = leagues, selectedLeague = nextSelected)
        }
        recomputeMatchedSports()
        if (_uiState.value.activeSection == NavSection.SPORTS) refreshSportsData()
    }

    private fun reclassifyLocalChannelsAsync() {
        if (_uiState.value.sources.isEmpty()) return
        reclassifyJob?.cancel()
        reclassifyJob = viewModelScope.launch {
            delay(300L)
            syncRepository.reclassifyLocalChannelsForMarkets(buildUserMarketPrefs())
            reloadCatalogFromDb()
            refreshSportsData(force = false)
        }
    }

    suspend fun addRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = _uiState.value.dvrPrePaddingMin,
        postPaddingMin: Int = _uiState.value.dvrPostPaddingMin,
    ): String? {
        val state = _uiState.value
        val rawChannel = resolveAuthoritativeChannel(channel)
        val customGroup = state.channelPrefs[rawChannel.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
        if (!allowsChannelWithPrefs(rawChannel, state.parent, state.channelPrefs) ||
            !allowsChannelWithPrefs(channel, state.parent, state.channelPrefs)
        ) {
            return str(R.string.parental_access_required_channel)
        }
        val item = Recording(
            channelId = rawChannel.channelId,
            sourceId = rawChannel.sourceId,
            channelTitle = channel.title,
            groupKey = customGroup ?: rawChannel.bucket,
            feedKey = rawChannel.canonicalKey,
            title = title.ifBlank { channel.title },
            startMs = startMs,
            endMs = endMs,
        )
        return try {
            val scheduled = RecordingScheduler.schedule(
                context = getApplication(),
                item = item,
                prePaddingMinutes = prePaddingMin,
                postPaddingMinutes = postPaddingMin,
            )
            showToast(str(if (scheduled.startMs > System.currentTimeMillis()) R.string.err_recording_scheduled else R.string.err_recording_started))
            null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (e is IllegalArgumentException || e is IllegalStateException) e.message else str(R.string.err_recording_schedule_failed)
        }
    }

    fun setDvrSafTreeUri(uri: String?) {
        val app = getApplication<Application>()
        if (uri.isNullOrBlank()) {
            RecordingStorage.clearSafTreeUri(app)
            _uiState.update { it.copy(dvrSafTreeUri = null, dvrSafFolderLabel = null) }
            showToast(str(R.string.err_dvr_storage_reset))
            return
        }
        val parsed = runCatching { Uri.parse(uri.trim()) }.getOrNull()
        if (parsed == null || !parsed.scheme.equals("content", ignoreCase = true)) {
            showToast(str(R.string.err_dvr_folder_invalid))
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val writable = RecordingStorage.isSafTreeWritable(app, parsed) ||
                RecordingStorage.persistSafTreeUri(app, parsed)
            if (!writable) {
                showToast(str(R.string.err_dvr_folder_not_writable))
                return@launch
            }
            RecordingStorage.saveSafTreeUri(app, parsed)
            val label = RecordingStorage.describeConfiguredTree(app)
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(dvrSafTreeUri = parsed.toString(), dvrSafFolderLabel = label) }
            }
            showToast(str(R.string.err_dvr_folder_set, label ?: str(R.string.err_dvr_external_storage_label)))
        }
    }

    fun setDvrPadding(preMin: Int, postMin: Int) {
        val pre = DvrPaddingPolicy.clampPre(preMin)
        val post = DvrPaddingPolicy.clampPost(postMin)
        prefs.edit()
            .putInt("dvr_pre_padding_min", pre)
            .putInt("dvr_post_padding_min", post)
            .apply()
        _uiState.update { it.copy(dvrPrePaddingMin = pre, dvrPostPaddingMin = post) }
    }

    fun setCommercialSkipMode(mode: CommercialSkipMode) {
        prefs.edit().putString("commercial_skip_mode", mode.name).apply()
        _uiState.update { it.copy(commercialSkipMode = mode) }
    }

    fun setCommercialJumpSeconds(sec: Int) {
        val clamped = CommercialSkipPolicy.clampJumpSec(sec)
        prefs.edit().putInt("commercial_jump_sec", clamped).apply()
        _uiState.update { it.copy(commercialJumpSec = clamped) }
    }

    fun syncSharedNasDvrLibrary(silent: Boolean = false) {
        if (!nasSyncing.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val smbCfg = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                if (!smbCfg.isConfigured) {
                    if (!silent) showToast(str(R.string.recordings_nas_sync_not_configured))
                    return@launch
                }
                _uiState.update { it.copy(isSyncingNasLibrary = true) }
                val targetId = SmbRecordingStorage.computeTargetId(smbCfg)
                val canonicalSubdir = SmbRecordingStorage.sanitizeSubdir(smbCfg.subdir).orEmpty()
                // Retry any durable pending NAS manifest removals BEFORE reading the NAS index so
                // just-removed items cannot be resurrected from a pre-removal snapshot.
                val pendingRemovals = com.dialbird.app.recording.RecordingScheduler.readPendingNasManifestRemovals(getApplication())
                val excludedRemovalIds = HashSet<String>()
                if (targetId != null && pendingRemovals.isNotEmpty()) {
                    for (entry in pendingRemovals) {
                        if (entry.targetId != targetId) continue
                        excludedRemovalIds.add(entry.recordingId)
                        val removed = runCatching {
                            SmbSharedDvrIndex.removeRecording(smbCfg, entry.recordingId, subdirOverride = entry.subdir)
                        }.getOrDefault(false)
                        if (removed) {
                            com.dialbird.app.recording.RecordingScheduler.clearPendingNasManifestRemoval(getApplication(), entry)
                        }
                    }
                }
                val index = SmbSharedDvrIndex.readIndex(smbCfg)
                if (index == null) {
                    if (!silent) showToast(str(R.string.recordings_nas_sync_empty))
                    return@launch
                }
                val effectiveIndex = if (excludedRemovalIds.isEmpty()) {
                    index
                } else {
                    index.copy(entries = index.entries.filterNot { it.id in excludedRemovalIds })
                }
                val local = db.recordingDao().getAll()
                val localById = local.associateBy { it.id }
                val upserts = SmbSharedDvrIndex.planRemoteUpserts(
                    localRecordings = local,
                    index = effectiveIndex,
                    subdir = smbCfg.subdir,
                    smbTargetId = targetId,
                )
                val indexIds = effectiveIndex.entries.map { it.id }.toSet()
                val indexById = effectiveIndex.entries.associateBy { it.id }
                db.withTransaction {
                    for (rec in upserts) {
                        if (com.dialbird.app.recording.RecordingScheduler.isDeleting(rec.id)) continue
                        if (db.recordingDao().find(rec.id)?.status == Recording.DELETING) continue
                        db.recordingDao().upsert(rec)
                    }
                    if (targetId != null) {
                        // Safely bind legacy smbTargetId == null rows ONLY when corroborated by exact UUID + path in this index.
                        for (owned in local) {
                            if (owned.smbTargetId.isNullOrBlank() && !owned.smbRelativePath.isNullOrBlank()) {
                                val entry = indexById[owned.id] ?: continue
                                val expectedRel = if (canonicalSubdir.isEmpty()) entry.fileName else "$canonicalSubdir\\${entry.fileName}"
                                val ownedClean = SmbRecordingStorage.sanitizeRelativeFilePath(owned.smbRelativePath)
                                if (ownedClean != null && ownedClean.equals(expectedRel, ignoreCase = true)) {
                                    db.recordingDao().bindCorroboratedSmbTargetId(owned.id, targetId)
                                }
                            }
                        }
                        // Prune stale peer rows ONLY within the active known targetId AND canonical index directory.
                        for (stale in local) {
                            if (stale.sourceId != Recording.NAS_SHARED_SOURCE_ID) continue
                            if (stale.smbTargetId != targetId) continue
                            val staleSubdir = stale.smbRelativePath
                                ?.let(SmbRecordingStorage::sanitizeRelativeFilePath)
                                ?.substringBeforeLast('\\', "")
                                ?: continue
                            if (!staleSubdir.equals(canonicalSubdir, ignoreCase = true)) continue
                            if (stale.id !in indexIds) {
                                if (db.recordingDao().deleteSharedIndexCacheRow(stale.id) > 0) {
                                    db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("recording", stale.id))
                                }
                            }
                        }
                    }
                }
                // Self-heal stale ACTIVE NAS manifest entries owned by this device after a prior publish failure.
                for (entry in index.entries) {
                    if (entry.status != Recording.ACTIVE) continue
                    val owned = localById[entry.id] ?: continue
                    if (owned.sourceId == Recording.NAS_SHARED_SOURCE_ID) continue
                    if (com.dialbird.app.recording.RecordingService.isRunning(owned.id)) continue
                    if (targetId != null && !owned.smbTargetId.isNullOrBlank() && owned.smbTargetId != targetId) continue
                    if (owned.status == Recording.COMPLETE || owned.status == Recording.PARTIAL) {
                        val hasLocalSplit = owned.mediaParts(getApplication()).any { it.isFile && it.length() > 0L }
                        if (!hasLocalSplit && !owned.smbRelativePath.isNullOrBlank()) {
                            runCatching { SmbSharedDvrIndex.publishRecording(smbCfg, owned) }
                        } else {
                            runCatching { SmbSharedDvrIndex.removeRecording(smbCfg, owned.id) }
                        }
                    } else if (owned.status == Recording.FAILED || owned.status == Recording.SKIPPED) {
                        runCatching { SmbSharedDvrIndex.removeRecording(smbCfg, owned.id) }
                    }
                }
                if (!silent) {
                    showToast(
                        if (upserts.isEmpty()) str(R.string.recordings_nas_sync_up_to_date)
                        else quantity(R.plurals.recordings_nas_sync_merged_plural, upserts.size)
                    )
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (!silent) showToast(str(R.string.recordings_nas_sync_failed))
            } finally {
                nasSyncing.set(false)
                _uiState.update { it.copy(isSyncingNasLibrary = false) }
            }
        }
    }

    fun resolveRecordingPlaybackUris(item: Recording): List<Uri> {
        if (!canAccessRecording(item)) return emptyList()
        return item.resolvePlaybackUris(getApplication())
    }

    fun canChasePlayRecording(item: Recording): Boolean =
        canAccessRecording(item) && item.isChasePlayReady(getApplication())

    fun canAccessRecording(item: Recording): Boolean {
        val state = _uiState.value
        val byId = rawEnabledChannelsById.ifEmpty {
            enabledChannelsById.ifEmpty { state.allEnabledChannels.associateBy { it.channelId } }
        }
        val useRawSecondary = rawEnabledChannelsById.isNotEmpty() && byId === rawEnabledChannelsById
        return com.dialbird.app.data.config.ParentalGate.allowsRecording(
            recording = item,
            channelsById = byId,
            rules = state.parent,
            channelPrefs = state.channelPrefs,
            channelsByFeedKey = if (useRawSecondary) rawChannelsByFeedKey else null,
            channelsByNormTitle = if (useRawSecondary) rawChannelsByNormTitle else null,
        )
    }

    fun stopRecording(item: Recording) {
        if (canAccessRecording(item)) {
            val ctx = getApplication<Application>()
            ctx.startService(RecordingScheduler.service(ctx, RecordingScheduler.STOP, item.id))
        }
    }

    fun removeRecording(item: Recording) {
        if (!canAccessRecording(item)) return
        viewModelScope.launch {
            when (val res = RecordingScheduler.remove(getApplication(), item, forceRemoveRowOnly = false)) {
                is com.dialbird.app.recording.RecordingRemoveResult.Removed -> {
                    withContext(Dispatchers.IO) {
                        db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("recording", item.id))
                    }
                }
                is com.dialbird.app.recording.RecordingRemoveResult.BlockedActive -> {
                    showToast(str(R.string.recordings_delete_blocked_active))
                }
                is com.dialbird.app.recording.RecordingRemoveResult.NasTargetMismatch -> {
                    _uiState.update {
                        it.copy(
                            pendingForceRemoveRecording = PendingForceRemoveRecording(
                                recording = item,
                                storageLabel = "SMB",
                                nasTargetMismatch = true,
                            )
                        )
                    }
                }
                is com.dialbird.app.recording.RecordingRemoveResult.StorageDeleteFailed -> {
                    _uiState.update {
                        it.copy(
                            pendingForceRemoveRecording = PendingForceRemoveRecording(
                                recording = item,
                                storageLabel = res.storage,
                                nasTargetMismatch = false,
                            )
                        )
                    }
                }
            }
        }
    }

    fun confirmForceRemoveRecordingFromList() {
        val pending = _uiState.value.pendingForceRemoveRecording ?: return
        _uiState.update { it.copy(pendingForceRemoveRecording = null) }
        if (!canAccessRecording(pending.recording)) return
        viewModelScope.launch {
            val res = RecordingScheduler.remove(getApplication(), pending.recording, forceRemoveRowOnly = true)
            if (res is com.dialbird.app.recording.RecordingRemoveResult.Removed) {
                withContext(Dispatchers.IO) {
                    db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("recording", pending.recording.id))
                }
            } else if (res is com.dialbird.app.recording.RecordingRemoveResult.BlockedActive) {
                showToast(str(R.string.recordings_delete_blocked_active))
            }
        }
    }

    fun dismissForceRemoveRecording() {
        if (_uiState.value.pendingForceRemoveRecording != null) {
            _uiState.update { it.copy(pendingForceRemoveRecording = null) }
        }
    }

    // ==================== AUTO-DVR RULES & SMB/NAS DVR ====================

    private fun smbConfigToUiState(
        cfg: SmbDvrConfig,
        testing: Boolean = false,
        testResultMessage: String? = null,
        testResultOk: Boolean? = null,
    ): SmbDvrUiState = SmbDvrUiState(
        enabled = cfg.enabled,
        host = cfg.host,
        share = cfg.share,
        subdir = cfg.subdir,
        username = cfg.username,
        hasPassword = cfg.password.isNotEmpty(),
        testing = testing,
        testResultMessage = testResultMessage,
        testResultOk = testResultOk,
        domain = cfg.domain,
        allowUnencryptedSmb2Fallback = cfg.allowUnencryptedSmb2Fallback,
    )

    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val cleanQuery = matchQuery.trim().take(120)
        if (cleanQuery.isEmpty()) return
        val normalizedType = AutoDvrRuleTypes.normalize(ruleType)
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType == AutoDvrRuleTypes.CHANNEL_SHOW && cleanChannelId == null) return
        if (_uiState.value.autoDvrRules.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            showToast(str(R.string.err_limit_autodvr_rules, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
            return
        }
        val cleanLabel = label.trim().take(80).ifBlank { cleanQuery.take(80) }
        val rule = AutoDvrRuleEntity(
            id = "autodvr_${UUID.randomUUID().toString().take(8)}",
            label = cleanLabel,
            ruleType = normalizedType,
            matchQuery = cleanQuery,
            channelId = cleanChannelId,
            prePaddingMinutes = DvrPaddingPolicy.clampPre(prePad),
            postPaddingMinutes = DvrPaddingPolicy.clampPost(postPad),
            enabled = true,
            createdAtEpochMs = System.currentTimeMillis(),
        )
        viewModelScope.launch(Dispatchers.IO) {
            val inserted = configMutex.withLock {
                db.withTransaction {
                    val existing = db.autoDvrRuleDao().getAll()
                    if (existing.none { it.id == rule.id } && existing.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                        false
                    } else {
                        db.autoDvrRuleDao().upsert(rule)
                        true
                    }
                }
            }
            if (!inserted) {
                showToast(str(R.string.err_limit_autodvr_rules, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launch
            }
            evaluateAutoDvrRules()
        }
    }

    fun addMyTeamsAutoDvrRules() {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val enabledTeams = db.myTeamDao().getEnabled()
            if (enabledTeams.isEmpty()) return@launch
            val reachedCap = configMutex.withLock {
                db.withTransaction {
                    val existingRules = db.autoDvrRuleDao().getAll()
                    val remainingCapacity = (ConfigBackupCodec.MAX_AUTO_DVR_RULES - existingRules.size).coerceAtLeast(0)
                    if (remainingCapacity == 0) return@withTransaction true
                    val existingTeamQueries = existingRules
                        .filter { AutoDvrRuleTypes.normalize(it.ruleType) == AutoDvrRuleTypes.TEAM }
                        .map { it.matchQuery.trim().lowercase(Locale.US) }
                        .toHashSet()
                    val nowMs = System.currentTimeMillis()
                    val toInsert = enabledTeams.mapNotNull { team ->
                        val display = team.displayName.trim()
                        val short = team.shortName.trim()
                        val keyLow = team.teamKey.trim().lowercase(Locale.US)
                        if (display.isEmpty()) return@mapNotNull null
                        val alreadyExists = display.lowercase(Locale.US) in existingTeamQueries ||
                            (short.isNotEmpty() && short.lowercase(Locale.US) in existingTeamQueries) ||
                            keyLow in existingTeamQueries
                        if (alreadyExists) return@mapNotNull null
                        existingTeamQueries.add(display.lowercase(Locale.US))
                        AutoDvrRuleEntity(
                            id = "autodvr_team_${team.teamKey}",
                            label = display.take(80),
                            ruleType = AutoDvrRuleTypes.TEAM,
                            matchQuery = display,
                            channelId = null,
                            prePaddingMinutes = 2,
                            postPaddingMinutes = 30,
                            enabled = true,
                            createdAtEpochMs = nowMs,
                        )
                    }.take(remainingCapacity)
                    if (toInsert.isNotEmpty()) {
                        db.autoDvrRuleDao().upsertAll(toInsert)
                    }
                    false
                }
            }
            if (reachedCap) {
                showToast(str(R.string.err_limit_autodvr_rules, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launch
            }
            evaluateAutoDvrRules()
        }
    }

    fun toggleAutoDvrRule(id: String, enabled: Boolean) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        if (id.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.autoDvrRuleDao().setEnabled(id, enabled)
            if (enabled) {
                evaluateAutoDvrRules()
            }
        }
    }

    fun deleteAutoDvrRule(id: String) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        if (id.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.autoDvrRuleDao().deleteById(id)
        }
    }

    fun evaluateAutoDvrRules() {
        autoDvrEvalJob?.cancel()
        autoDvrEvalJob = viewModelScope.launch(Dispatchers.IO) {
            val rules = db.autoDvrRuleDao().getEnabled()
            if (rules.isEmpty()) return@launch
            val state = _uiState.value
            val nowSec = System.currentTimeMillis() / 1000L
            val channels = state.allEnabledChannels.ifEmpty { db.channelDao().getAllEnabledChannels() }
            if (channels.isEmpty()) return@launch

            val allSourcesById = state.sources.associateBy { it.id }
            val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
            val chPrefs = state.channelPrefs
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val maxChOff = chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
            val windowEndSec = nowSec + 7L * 86_400L

            val teamAliases = HashMap<String, List<String>>()
            for (team in db.myTeamDao().getAll()) {
                val aliases = runCatching { prefJson.decodeFromString<List<String>>(team.aliasesJson) }
                    .getOrDefault(emptyList())
                val allNames = (listOf(team.displayName, team.shortName) + aliases)
                    .map { it.trim() }
                    .filter { it.length >= 2 }
                    .distinct()
                if (allNames.isNotEmpty()) {
                    teamAliases[team.displayName.trim().lowercase(Locale.US)] = allNames
                    if (team.shortName.isNotBlank()) {
                        teamAliases[team.shortName.trim().lowercase(Locale.US)] = allNames
                    }
                    teamAliases[team.teamKey.trim().lowercase(Locale.US)] = allNames
                }
            }
            val (shiftedPrograms, winningSourceByChannelId) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                db = db,
                rules = rules,
                channels = channels,
                channelPrefs = chPrefs,
                allSourcesById = allSourcesById,
                enabledSourcesById = sourcesById,
                teamAliasesByQuery = teamAliases,
                windowStartSec = nowSec - padSec,
                windowEndSec = windowEndSec + padSec,
            )

            val existingRecordings = db.recordingDao().getAll()
            val matchedGames = buildList {
                addAll(state.games)
                addAll(state.providerEvents)
                for (team in state.myTeams) {
                    team.liveGame?.let(::add)
                    team.nextGame?.let(::add)
                    addAll(team.upcoming14d)
                }
            }.distinctBy { it.gameId }

            AutoDvrRuleEvaluator.evaluateAndSchedule(
                context = getApplication(),
                rules = rules,
                upcomingPrograms = shiftedPrograms,
                channels = channels,
                existingRecordings = existingRecordings,
                nowSec = nowSec,
                maxPerRule = 5,
                matchedGames = matchedGames,
                channelPrefs = chPrefs,
                parentAllows = { ch ->
                    com.dialbird.app.data.config.ParentalGate.allowsChannel(
                        channel = ch,
                        rules = state.parent,
                        customGroup = chPrefs[ch.channelId]?.customGroup,
                    )
                },
                teamAliasesByQuery = teamAliases,
                winningSourceByChannelId = winningSourceByChannelId,
            )
        }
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
    ) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val cleanHost = host.trim()
        val rawShare = share.trim()
        val rawSubdir = subdir.trim()
        val cleanUser = username.trim()
        val cleanDomain = domain.trim()
        viewModelScope.launch(Dispatchers.IO) {
            if (cleanHost.isNotEmpty() && !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update {
                        it.copy(
                            smbDvr = it.smbDvr.copy(
                                testing = false,
                                testResultOk = false,
                                testResultMessage = str(R.string.settings_dvr_smb_err_non_lan),
                            )
                        )
                    }
                }
                return@launch
            }
            val cleanShare = if (rawShare.isEmpty()) "" else {
                SmbRecordingStorage.sanitizeShareName(rawShare) ?: run {
                    withContext(Dispatchers.Main.immediate) {
                        _uiState.update {
                            it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(R.string.settings_dvr_smb_err_invalid_share)))
                        }
                    }
                    return@launch
                }
            }
            val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(rawSubdir) ?: run {
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update {
                        it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(R.string.settings_dvr_smb_err_invalid_subdir)))
                    }
                }
                return@launch
            }
            val effectiveEnabled = enabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty()
            val saveResult = runCatching {
                configMutex.withLock {
                    check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                    val effectivePassword = if (keepExistingPassword && password.isEmpty()) {
                        val existing = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                        resolveSmbPasswordSafely(
                            existing = existing,
                            cleanHost = cleanHost,
                            cleanShare = cleanShare,
                            cleanUser = cleanUser,
                            cleanDomain = cleanDomain,
                            allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                            incomingPassword = password,
                        )
                    } else {
                        password
                    }
                    val cfg = SmbDvrConfig(
                        enabled = effectiveEnabled,
                        host = cleanHost,
                        share = cleanShare,
                        subdir = cleanSubdir.ifEmpty { "Dialbird" },
                        username = cleanUser,
                        password = effectivePassword,
                        domain = cleanDomain,
                        allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                    )
                    secretStore.setSmbDvrConfig(cfg)
                    refreshActiveConfiguredSecrets()
                    cfg
                }
            }
            saveResult
                .onSuccess { nextCfg ->
                    withContext(Dispatchers.Main.immediate) {
                        _uiState.update {
                            it.copy(smbDvr = smbConfigToUiState(nextCfg, testing = false, testResultMessage = null, testResultOk = null))
                        }
                    }
                }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    withContext(Dispatchers.Main.immediate) {
                        _uiState.update {
                            it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultOk = false, testResultMessage = str(R.string.settings_dvr_smb_save_failed)))
                        }
                    }
                }
        }
    }

    fun testSmbDvrConnection(
        host: String = _uiState.value.smbDvr.host,
        share: String = _uiState.value.smbDvr.share,
        subdir: String = _uiState.value.smbDvr.subdir,
        username: String = _uiState.value.smbDvr.username,
        password: String = "",
        keepExistingPassword: Boolean = true,
        domain: String = _uiState.value.smbDvr.domain,
        allowUnencryptedSmb2Fallback: Boolean = _uiState.value.smbDvr.allowUnencryptedSmb2Fallback,
    ) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        smbTestJob?.cancel()
        _uiState.update { it.copy(smbDvr = it.smbDvr.copy(testing = true, testResultMessage = null, testResultOk = null)) }
        smbTestJob = viewModelScope.launch(Dispatchers.IO) {
            val existing = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            val cleanHost = host.trim()
            val cleanShare = SmbRecordingStorage.sanitizeShareName(share.trim()).orEmpty()
            val cleanUser = username.trim()
            val cleanDomain = domain.trim()
            val effectivePass = if (keepExistingPassword && password.isEmpty()) {
                resolveSmbPasswordSafely(
                    existing = existing,
                    cleanHost = cleanHost,
                    cleanShare = cleanShare,
                    cleanUser = cleanUser,
                    cleanDomain = cleanDomain,
                    allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
                    incomingPassword = password,
                )
            } else {
                password
            }
            val candidate = SmbDvrConfig(
                enabled = true,
                host = cleanHost,
                share = share.trim(),
                subdir = subdir.trim(),
                username = cleanUser,
                password = effectivePass,
                domain = cleanDomain,
                allowUnencryptedSmb2Fallback = allowUnencryptedSmb2Fallback,
            )
            val result = SmbRecordingStorage.testConnection(candidate)
            val localizedDetail = if (result.ok) {
                val cleanShare = SmbRecordingStorage.sanitizeShareName(candidate.share).orEmpty()
                val cleanSub = SmbRecordingStorage.sanitizeSubdir(candidate.subdir).orEmpty().replace('\\', '/')
                val displayPath = if (cleanSub.isNotEmpty()) "/$cleanShare/$cleanSub" else "/$cleanShare"
                str(if (result.encrypted) R.string.smb_connected_encrypted else R.string.smb_connected_lan, displayPath)
            } else {
                str(localizeSmbErrorRes(result.errorCode))
            }
            withContext(Dispatchers.Main.immediate) {
                _uiState.update {
                    it.copy(
                        smbDvr = it.smbDvr.copy(
                            testing = false,
                            testResultOk = result.ok,
                            testResultMessage = localizedDetail,
                        )
                    )
                }
            }
        }
    }

    private fun localizeSmbErrorRes(code: String?): Int = when (code) {
        "NON_LAN_HOST" -> R.string.settings_dvr_smb_err_non_lan
        "INVALID_SHARE" -> R.string.settings_dvr_smb_err_invalid_share
        "INVALID_SUBDIR" -> R.string.settings_dvr_smb_err_invalid_subdir
        "AUTH_FAILED" -> R.string.smb_err_auth_failed
        "ACCESS_DENIED" -> R.string.smb_err_access_denied
        "SHARE_NOT_FOUND" -> R.string.smb_err_share_not_found
        "HOST_UNRESOLVED" -> R.string.smb_err_host_unresolved
        "TIMEOUT" -> R.string.smb_err_timeout
        "UNREACHABLE" -> R.string.smb_err_unreachable
        "ENCRYPTION_REQUIRED" -> R.string.smb_err_encryption_required
        else -> R.string.smb_err_generic
    }

    fun clearSmbDvrConfig() {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        smbTestJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { secretStore.clearSmbDvrConfig() }
            refreshActiveConfiguredSecrets()
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(smbDvr = SmbDvrUiState()) }
            }
        }
    }

    suspend fun submitParentPin(pin: String, create: Boolean): String? = withContext(kotlinx.coroutines.NonCancellable) {
        val generation = parentSession
        if (create && _uiState.value.parent.enabled) return@withContext str(R.string.parental_already_enabled)
        try {
            val accepted = withContext(Dispatchers.Default) {
                if (create) { parental.setPin(pin); true } else parental.verify(pin)
            }
            if (!accepted) str(R.string.parental_incorrect_pin) else {
                applyParentRules(parental.rules(unlocked = isHostForeground && !_uiState.value.isInPictureInPictureMode && generation == parentSession))
                null
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (e is com.dialbird.app.data.config.ParentalUserMessageException && !e.message.isNullOrBlank()) {
                e.message
            } else {
                str(R.string.parental_update_failed)
            }
        }
    }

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
                com.dialbird.app.player.VodReplayCache.clearAsync(getApplication())
            }
        } else {
            scheduleStartupCatalogCacheSave()
        }
        TvHomeChannelPublisher.invalidateCache()
        scheduleTvHomeChannelSync()
        scheduleTvHomeWatchNextSync(rawContinueWatching)
        rebuildEpgAndSportsIndex()
        updateScoreAlertPolling()
    }

    fun disableParentalControls() {
        if (!_uiState.value.parent.unlocked) return
        parental.disable()
        prefs.edit().putBoolean("biometric_parental_enabled", false).apply()
        _uiState.update { it.copy(biometricParentalEnabled = false) }
        viewModelScope.launch(Dispatchers.IO) {
            com.dialbird.app.data.config.ParentalBiometricKey.deleteKey()
        }
        applyParentRules(parental.rules())
    }

    fun lockParentalControls() {
        if (!_uiState.value.parent.enabled) return
        parentSession++
        promotedMultiViewSnapshot = null
        stopLanOnboarding()
        castLoadJob?.cancel()
        castLoadJob = null
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        multiViewHydrateJob?.cancel()
        multiViewHydrateJob = null
        pendingCastTarget = null
        pendingCastStartPosMs = 0L
        _uiState.update { it.copy(showCastCredentialWarning = false) }
        val lockedRules = parental.rules(unlocked = false)
        if (_uiState.value.cast.isConnectingOrConnected && !isTargetAllowedByRules(activeCastTarget, lockedRules)) {
            disconnectCast()
        }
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
        sportsMatchJob?.cancel()
        epgReloadJob?.cancel()
        epgIndexGen.incrementAndGet()
        budgetRefreshJob?.cancel()
        val gen = catalogProjectionGen.incrementAndGet()
        catalogIndex = null
        sportsMatchCacheRef.set(null)
        if (rules.enabled) {
            clearStartupCacheSilently()
            if (rules.lockReplays) {
                com.dialbird.app.player.VodReplayCache.clearAsync(getApplication())
            }
            if (rules.restricted) {
                if (_uiState.value.showCastCredentialWarning) {
                    cancelCastCredentialWarning()
                }
                jellyfinQuickConnectJob?.cancel()
                jellyfinQuickConnectJob = null
                jellyfinPasswordAuthJob?.cancel()
                jellyfinPasswordAuthJob = null
                jellyfinAuthAttemptGen.incrementAndGet()
                if (rules.lockReplays || rules.groups.isNotEmpty()) {
                    iptvVodLoadJob?.cancel()
                    iptvVodLoadJob = null
                    iptvVodDetailJob?.cancel()
                    iptvVodDetailJob = null
                    jellyfinBrowseJob?.cancel()
                    jellyfinBrowseJob = null
                    jellyfinDetailJob?.cancel()
                    jellyfinDetailJob = null
                    jellyfinSessionGen.incrementAndGet()
                    jellyfinHomeStale = true
                    iptvVodRepoInstance?.clearAll()
                    jellyfinClientInstance?.clearCache()
                    IptvHttpClient.shutdownJellyfinImageLoader(getApplication())
                    if (!isTargetAllowedByRules(activeTarget, rules)) {
                        closeSinglePlayer()
                    }
                }
            }
        }
        val curSnap = _uiState.value
        val curCw = rawContinueWatching
        val curReplays = rawReplays
        if (rules.restricted) {
            enabledChannelsById = emptyMap()
        }
        _uiState.update { cur ->
            val lockVod = rules.restricted && rules.lockReplays
            val filterVodByGroups = rules.restricted && !rules.lockReplays && rules.groups.isNotEmpty()
            val filteredIptvVod = when {
                lockVod -> IptvVodUiState()
                filterVodByGroups -> {
                    val allowedCats = cur.iptvVod.categories.filter {
                        com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, rules)
                    }
                    val selCatAllowed = cur.iptvVod.selectedCategoryId?.let { selId ->
                        allowedCats.any { it.id == selId }
                    } ?: false
                    val allowedItems = if (selCatAllowed) {
                        cur.iptvVod.items.filter {
                            com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.categoryName, rules)
                        }
                    } else {
                        emptyList()
                    }
                    val allowedDetail = cur.iptvVod.selectedDetail?.takeIf {
                        com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.item.categoryName, rules)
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
                    views = cur.jellyfin.views.filter {
                        com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, rules)
                    },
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
            val base = cur.copy(
                parent = rules,
                activeSection = if (lockVod && cur.activeSection == NavSection.VOD_LIBRARY) NavSection.TV_GUIDE else cur.activeSection,
                selectedBucket = null,
                sportsReplays = if (lockVod) emptyList() else curReplays,
                iptvVod = filteredIptvVod,
                jellyfin = nextJellyfin,
                epgSearchResults = emptyList(),
                ftsSearchChannelIds = null,
                directorySearchQuery = "",
                games = emptyList(),
                myTeams = emptyList(),
                showOnboardingOverlay = false,
                canReturnToMultiView = false,
                pendingOpenRecordingId = null,
            )
            if (rules.restricted) {
                base.copy(
                    hasLoadedCatalog = false,
                    allEnabledChannels = emptyList(),
                    visibleChannels = emptyList(),
                    buckets = emptyList(),
                    availableCustomGroups = emptyList(),
                    continueWatching = emptyList(),
                    progressByKey = emptyMap(),
                    epgByChannelId = emptyMap(),
                    providerEvents = emptyList(),
                    activeScoreAlert = null,
                )
            } else {
                base
            }
        }
        val shouldResyncJellyfinAuth = curSnap.jellyfin.isConfigured && !(rules.restricted && rules.lockReplays)
        val resyncSessionGen = jellyfinSessionGen.get()
        parentFilterJob = viewModelScope.launch {
            if (shouldResyncJellyfinAuth) {
                launch(Dispatchers.IO) {
                    val cfg = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    val curRules = _uiState.value.parent
                    if (cfg.isConfigured &&
                        jellyfinSessionGen.get() == resyncSessionGen &&
                        !(curRules.restricted && curRules.lockReplays)
                    ) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                }
            }
            val (allowed, allowedById, visibleFiltered, orderedBuckets, filteredCw, progressMap, customGroups) =
                withContext(Dispatchers.Default) {
                    val rawCh = latestRawEnabledChannels.get().ifEmpty { curSnap.allEnabledChannels }
                    val allowedCh = if (!rules.restricted) {
                        rawCh
                    } else {
                        rawCh.filter { ch ->
                            com.dialbird.app.data.config.ParentalGate.allowsChannel(
                                channel = ch,
                                rules = rules,
                                customGroup = curSnap.channelPrefs[ch.channelId]?.customGroup,
                            )
                        }
                    }
                    val byId = allowedCh.associateBy { it.channelId }
                    val (vis, bkts) = applyChannelFiltersAndBuckets(
                        allEnabled = allowedCh,
                        hiddenGroups = curSnap.hiddenGroups,
                        groupPrefs = curSnap.groupPrefs,
                        channelPrefs = curSnap.channelPrefs,
                        parent = rules,
                    )
                    val useRawIndexes = latestRawEnabledChannels.get().isNotEmpty() && rawEnabledChannelsById.isNotEmpty()
                    val cw = filterContinueWatchingForParent(
                        items = curCw,
                        parent = rules,
                        recordings = curSnap.recordings,
                        allEnabledChannels = rawCh,
                        channelPrefs = curSnap.channelPrefs,
                        channelsByIdOverride = if (useRawIndexes) rawEnabledChannelsById else null,
                        channelsByFeedKey = if (useRawIndexes) rawChannelsByFeedKey else null,
                        channelsByNormTitle = if (useRawIndexes) rawChannelsByNormTitle else null,
                    )
                    ParentFilterResult(
                        allowed = allowedCh,
                        allowedById = byId,
                        visible = vis,
                        buckets = bkts,
                        continueWatching = cw,
                        progressByKey = cw.associateBy { it.itemKey },
                        customGroups = extractAvailableCustomGroups(curSnap.channelPrefs, rules),
                    )
                }
            if (catalogProjectionGen.get() == gen && _uiState.value.parent == rules) {
                enabledChannelsById = allowedById
                _uiState.update { cur ->
                    cur.copy(
                        hasLoadedCatalog = true,
                        allEnabledChannels = allowed,
                        visibleChannels = visibleFiltered,
                        buckets = orderedBuckets,
                        availableCustomGroups = customGroups,
                        continueWatching = filteredCw,
                        progressByKey = progressMap,
                    )
                }
                reloadCatalogFromDb()
            }
        }
        TvHomeChannelPublisher.invalidateCache()
        scheduleTvHomeChannelSync()
        scheduleTvHomeWatchNextSync(rawContinueWatching)
        rebuildEpgAndSportsIndex()
        updateScoreAlertPolling()
    }

    private data class ParentFilterResult(
        val allowed: List<ChannelEntity>,
        val allowedById: Map<String, ChannelEntity>,
        val visible: List<ChannelEntity>,
        val buckets: List<String>,
        val continueWatching: List<PlaybackProgressEntity>,
        val progressByKey: Map<String, PlaybackProgressEntity>,
        val customGroups: List<String>,
    )

    fun selectSection(section: NavSection) {
        val effectiveSection = if (section == NavSection.VOD_LIBRARY && !_uiState.value.showOnDemandTab) {
            NavSection.TV_GUIDE
        } else {
            section
        }
        savedStateHandle[KEY_NAV_SECTION] = effectiveSection.name
        val prev = _uiState.value.activeSection
        if (effectiveSection != NavSection.SETTINGS && _uiState.value.lanSetup.isActive) {
            stopLanOnboarding()
        }
        if (prev == NavSection.MULTI_VIEW && effectiveSection != NavSection.MULTI_VIEW) {
            releaseMultiViewSlotsOnly()
        }
        if (prev == NavSection.TV_GUIDE && effectiveSection != NavSection.TV_GUIDE) {
            stopGuidePreview()
        }
        _uiState.update {
            it.copy(
                activeSection = effectiveSection,
                pendingDirectoryFocusRestore = false,
                pendingContentFocusRestore = false,
            )
        }
        if (effectiveSection == NavSection.MULTI_VIEW && _uiState.value.multiView.tileChannels.isNotEmpty()) {
            assignMultiViewChannels(_uiState.value.multiView.tileChannels)
        }
        if (effectiveSection == NavSection.VOD_LIBRARY) {
            ensureOnDemandTabLoaded()
        }
        if (effectiveSection == NavSection.SPORTS) {
            refreshSportsData(force = false)
            startLiveSportsTicker()
        } else {
            liveSportsTickerJob?.cancel()
            liveSportsTickerJob = null
        }
    }

    fun selectSportsSubTab(tab: SportsSubTab) {
        _uiState.update { it.copy(activeSportsTab = tab) }
        if (tab == SportsSubTab.GAME_HUB || tab == SportsSubTab.MY_TEAMS) {
            refreshSportsData(force = false)
        }
    }

    fun selectBucket(bucket: String?) {
        savedStateHandle[KEY_SELECTED_BUCKET] = bucket
        _uiState.update { it.copy(selectedBucket = bucket) }
    }

    fun setTvGuideGridMode(gridMode: Boolean) {
        prefs.edit().putBoolean("tv_guide_grid_mode", gridMode).apply()
        _uiState.update { it.copy(tvGuideGridMode = gridMode) }
        if (!gridMode) stopGuidePreview()
    }

    fun setTvGuideFavoritesOnly(favOnly: Boolean) {
        _uiState.update { it.copy(tvGuideFavoritesOnly = favOnly) }
    }

    private fun buildFtsPrefixQuery(raw: String): String? {
        // Fall back to LIKE + in-memory match for CJK/Hangul, combining-mark scripts (e.g. Hindi/Arabic
        // on channels_fts simple tokenizer), or very short tokens where FTS4 word prefixing misses matches.
        if (combiningMarkRe.containsMatchIn(raw) || raw.any { ch ->
                val block = Character.UnicodeBlock.of(ch)
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                    block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                    block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
                    block == Character.UnicodeBlock.HIRAGANA ||
                    block == Character.UnicodeBlock.KATAKANA ||
                    block == Character.UnicodeBlock.HANGUL_SYLLABLES
            }
        ) {
            return null
        }
        val terms = raw.split(searchTokenSplitRe)
            .map { it.lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        if (terms.isEmpty() || terms.any { it.length < 2 }) return null
        return terms.joinToString(" AND ") { "$it*" }
    }

    fun setDirectorySearchQuery(q: String) {
        savedStateHandle[KEY_DIRECTORY_SEARCH] = q
        _uiState.update { it.copy(directorySearchQuery = q) }
        searchJob?.cancel()
        val trimmed = q.trim()
        if (trimmed.isBlank()) {
            _uiState.update { it.copy(ftsSearchChannelIds = null, epgSearchResults = emptyList()) }
            return
        }
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            delay(180L)
            ensureActive()
            val stSnap = _uiState.value
            val chPrefs = stSnap.channelPrefs
            val ftsExpr = buildFtsPrefixQuery(trimmed)
            val ftsHits = if (ftsExpr != null) {
                runCatching { db.channelDao().searchVisibleFts(ftsExpr, limit = 300).map { it.channelId }.toSet() }
                    .getOrNull()
            } else {
                null
            }
            ensureActive()
            // Match customTitle / customGroup plus currently visible (country-filtered & title-optimized)
            // channels in memory so SQLite LIMIT 300 never starves post-filtered results, and fold
            // diacritics via normalizeProviderText so accented/Indic titles match ASCII queries too.
            val normTrimmed = com.dialbird.app.data.mapping.SmartChannelMapper.normalizeProviderText(trimmed)
                .uppercase(Locale.US)
            fun matchesQuery(candidate: String?): Boolean {
                if (candidate.isNullOrEmpty()) return false
                if (candidate.contains(trimmed, ignoreCase = true)) return true
                if (normTrimmed.isEmpty()) return false
                return com.dialbird.app.data.mapping.SmartChannelMapper.normalizeProviderText(candidate)
                    .uppercase(Locale.US)
                    .contains(normTrimmed)
            }
            val customPrefHits = HashSet<String>()
            for ((chId, pref) in chPrefs) {
                if (matchesQuery(pref.customTitle) || matchesQuery(pref.customGroup)) {
                    customPrefHits.add(chId)
                }
            }
            for (ch in stSnap.visibleChannels) {
                if (matchesQuery(ch.title) ||
                    matchesQuery(ch.bucket) ||
                    matchesQuery(ch.rawGroup) ||
                    matchesQuery(ch.callSign) ||
                    matchesQuery(ch.network) ||
                    ch.channelNumber?.toString() == trimmed
                ) {
                    customPrefHits.add(ch.channelId)
                }
            }
            val likeHits = if (ftsHits.isNullOrEmpty()) {
                runCatching {
                    db.channelDao().searchChannelsLike(trimmed, limit = 250).map { it.channelId }.toSet()
                }.getOrDefault(emptySet())
            } else {
                emptySet()
            }
            ensureActive()
            val mergedHits: Set<String>? = when {
                ftsHits != null && ftsHits.isNotEmpty() -> ftsHits + customPrefHits
                likeHits.isNotEmpty() || customPrefHits.isNotEmpty() -> likeHits + customPrefHits
                ftsExpr != null -> emptySet()
                else -> emptySet()
            }

            val nowSec = System.currentTimeMillis() / 1000L
            val sourcesById = stSnap.sources.filter { it.enabled }.associateBy { it.id }
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val maxChOff = chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
            val epgFtsHits = if (ftsExpr != null) {
                runCatching {
                    db.epgProgramDao().searchUpcomingProgramsFts(ftsExpr, nowSec - padSec, limit = 200)
                }.getOrNull()
            } else {
                null
            }
            val epgHitsRaw = if (!epgFtsHits.isNullOrEmpty()) {
                epgFtsHits
            } else {
                runCatching {
                    db.epgProgramDao().searchUpcomingPrograms(trimmed, nowSec - padSec, limit = 200)
                }.getOrDefault(emptyList())
            }
            ensureActive()
            val safeChPrefs = sanitizeChannelPrefsForParental(chPrefs, stSnap.parent)
            val chByTvg = HashMap<String, MutableList<ChannelEntity>>()
            for (ch in stSnap.visibleChannels) {
                val customTvg = safeChPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
                val effTvg = customTvg.ifEmpty { ch.tvgIdLower }
                if (effTvg.isNotEmpty()) {
                    chByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
                }
            }
            val allSourcesById = stSnap.sources.associateBy { it.id }
            val hitTvgs = epgHitsRaw.map { it.tvgIdLower }.distinct()
            val availablePairs = if (hitTvgs.isEmpty()) emptyList() else {
                runCatching { db.epgProgramDao().getAvailableTvgSourcePairs(hitTvgs, nowSec - padSec) }.getOrDefault(emptyList())
            }
            val hitChannels = hitTvgs.flatMap { chByTvg[it].orEmpty() }.distinctBy { it.channelId }
            val winningSourceByCh = GuideSummaryCache.resolveWinningSourceByChannel(
                channels = hitChannels,
                availableTvgSources = availablePairs,
                channelPrefs = safeChPrefs,
                sourcesById = allSourcesById,
            )
            val epgMatched = epgHitsRaw.mapNotNull { rawProg ->
                val candidates = chByTvg[rawProg.tvgIdLower]
                    ?.filter { winningSourceByCh[it.channelId] == rawProg.sourceId }
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val ch = candidates.firstOrNull { it.sourceId == rawProg.sourceId } ?: candidates.first()
                val srcOffMin = sourcesById[rawProg.sourceId]?.epgOffsetMinutes ?: 0
                val chOffMin = chPrefs[ch.channelId]?.epgOffsetMinutes ?: 0
                val shifted = rawProg.withDisplayOffset(srcOffMin + chOffMin)
                if (shifted.endEpochSec <= nowSec) return@mapNotNull null
                EpgSearchResult(ch, shifted)
            }.sortedBy { it.program.startEpochSec }
                .distinctBy { it.channel.channelId to it.program.startEpochSec }
                .take(30)

            ensureActive()
            if (_uiState.value.directorySearchQuery != q) return@launch
            _uiState.update { it.copy(ftsSearchChannelIds = mergedHits, epgSearchResults = epgMatched) }
        }
    }

    suspend fun searchGuidePrograms(
        query: String,
        includeCatchupDays: Int = 7,
        limit: Int = 150,
    ): List<EpgSearchResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val nowSec = System.currentTimeMillis() / 1000L
        val stSnap = _uiState.value
        val allSourcesById = stSnap.sources.associateBy { it.id }
        val sourcesById = stSnap.sources.filter { it.enabled }.associateBy { it.id }
        val chPrefs = stSnap.channelPrefs
        val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val maxChOff = chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
        val minEndSec = nowSec - includeCatchupDays.coerceIn(0, 14) * 86_400L - padSec
        val clampedLimit = limit.coerceIn(1, 300)
        val ftsExpr = buildFtsPrefixQuery(trimmed)
        val ftsHits = if (ftsExpr != null) {
            runCatching {
                db.epgProgramDao().searchProgramsWithCatchupFts(ftsExpr, minEndSec, clampedLimit)
            }.getOrNull()
        } else {
            null
        }
        val hitsRaw = if (!ftsHits.isNullOrEmpty()) {
            ftsHits
        } else {
            runCatching {
                db.epgProgramDao().searchProgramsWithCatchup(trimmed, minEndSec, clampedLimit)
            }.getOrDefault(emptyList())
        }
        if (hitsRaw.isEmpty()) return@withContext emptyList()
        val safeChPrefs = sanitizeChannelPrefsForParental(chPrefs, stSnap.parent)
        val chByTvg = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in stSnap.visibleChannels) {
            val customTvg = safeChPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
            val effTvg = customTvg.ifEmpty { ch.tvgIdLower }
            if (effTvg.isNotEmpty()) {
                chByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
            }
        }
        val hitTvgs = hitsRaw.map { it.tvgIdLower }.distinct()
        val availablePairs = runCatching {
            db.epgProgramDao().getAvailableTvgSourcePairs(hitTvgs, minEndSec)
        }.getOrDefault(emptyList())
        val hitChannels = hitTvgs.flatMap { chByTvg[it].orEmpty() }.distinctBy { it.channelId }
        val winningSourceByCh = GuideSummaryCache.resolveWinningSourceByChannel(
            channels = hitChannels,
            availableTvgSources = availablePairs,
            channelPrefs = safeChPrefs,
            sourcesById = allSourcesById,
        )
        val lockReplays = stSnap.parent.restricted && stSnap.parent.lockReplays
        hitsRaw.mapNotNull { rawProg ->
            val candidates = chByTvg[rawProg.tvgIdLower]
                ?.filter { winningSourceByCh[it.channelId] == rawProg.sourceId }
                ?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val ch = candidates.firstOrNull { it.sourceId == rawProg.sourceId } ?: candidates.first()
            val srcOffMin = sourcesById[rawProg.sourceId]?.epgOffsetMinutes ?: 0
            val chOffMin = chPrefs[ch.channelId]?.epgOffsetMinutes ?: 0
            val shifted = rawProg.withDisplayOffset(srcOffMin + chOffMin)
            val isPast = shifted.endEpochSec <= nowSec
            if (isPast && (lockReplays || !StreamUrlResolver.isCatchupAvailable(ch, shifted, nowSec))) {
                return@mapNotNull null
            }
            EpgSearchResult(ch, shifted)
        }.sortedWith(
            compareBy<EpgSearchResult>(
                {
                    when {
                        nowSec in it.program.startEpochSec until it.program.endEpochSec -> 0
                        it.program.startEpochSec >= nowSec -> 1
                        else -> 2
                    }
                },
                { if (it.program.endEpochSec <= nowSec) -it.program.startEpochSec else it.program.startEpochSec },
            )
        ).distinctBy { it.channel.channelId to it.program.startEpochSec }
            .take(limit.coerceIn(1, 150))
    }

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> {
        if (_uiState.value.parent.restricted) return emptyList()
        return withContext(Dispatchers.IO) {
            runCatching {
                db.epgProgramDao().searchDistinctEpgChannels(query.trim(), limit.coerceIn(1, 200))
            }.getOrDefault(emptyList())
        }
    }

    fun setDirectoryFavoritesOnly(favOnly: Boolean) {
        _uiState.update { it.copy(directoryFavoritesOnly = favOnly) }
    }

    fun setShowUnhealthyFeeds(show: Boolean) {
        prefs.edit().putBoolean("show_unhealthy_feeds", show).apply()
        _uiState.update { it.copy(showUnhealthyFeeds = show) }
    }

    fun selectLeague(leagueKey: String) {
        _uiState.update { it.copy(selectedLeague = leagueKey) }
        refreshSportsData(force = false)
    }

    fun selectSubfilter(subfilter: String) {
        _uiState.update { it.copy(selectedSubfilter = subfilter) }
        recomputeMatchedSports()
    }

    fun toggleFavorite(channelId: String, channelTitle: String = "") {
        if (!allowsChannelIdWithPrefs(channelId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val removedExisting = db.withTransaction {
                val all = db.favoriteDao().getAll()
                val existing = all.firstOrNull { it.channelId == channelId }
                if (existing != null) {
                    db.favoriteDao().deleteById(channelId)
                    existing
                } else {
                    val nextSortOrder = (all.maxOfOrNull { it.sortOrder } ?: -1) + 1
                    db.favoriteDao().upsert(
                        FavoriteChannelEntity(
                            channelId = channelId,
                            addedEpochSec = System.currentTimeMillis() / 1000L,
                            sortOrder = nextSortOrder,
                        )
                    )
                    null
                }
            }
            if (channelTitle.isNotEmpty()) {
                withContext(Dispatchers.Main.immediate) {
                    if (removedExisting != null) {
                        showToast(
                            str(R.string.err_fav_removed, channelTitle),
                            action = ToastAction(str(R.string.common_undo)) {
                                if (!allowsChannelIdWithPrefs(channelId)) return@ToastAction
                                viewModelScope.launch(Dispatchers.IO) {
                                    db.favoriteDao().upsert(removedExisting)
                                }
                                showToast(str(R.string.err_fav_restored, channelTitle))
                            },
                        )
                    } else {
                        showToast(str(R.string.err_fav_added, channelTitle))
                    }
                }
            }
        }
    }

    fun moveFavoriteOrder(channelId: String, delta: Int) {
        val visibleIds = _uiState.value.visibleChannels.mapTo(HashSet()) { it.channelId }
        viewModelScope.launch(Dispatchers.IO) {
            db.withTransaction {
                val all = db.favoriteDao().getAll()
                val visibleFavs = all.filter { it.channelId in visibleIds }.toMutableList()
                val hiddenFavs = all.filterNot { it.channelId in visibleIds }
                val idx = visibleFavs.indexOfFirst { it.channelId == channelId }
                val targetIdx = idx + delta
                if (idx < 0 || targetIdx !in visibleFavs.indices) return@withTransaction
                val item = visibleFavs.removeAt(idx)
                visibleFavs.add(targetIdx, item)
                val renumbered = (visibleFavs + hiddenFavs).mapIndexed { i, fav -> fav.copy(sortOrder = i) }
                db.favoriteDao().upsertAll(renumbered)
            }
        }
    }

    fun toggleGroupHidden(groupKey: String) {
        if (_uiState.value.parent.restricted) return
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.groupPrefDao().getAll().firstOrNull { it.groupKey == groupKey }
            val nextHidden = !(existing?.hidden ?: false)
            db.groupPrefDao().upsert(
                GroupPrefEntity(
                    groupKey = groupKey,
                    hidden = nextHidden,
                    sortOrder = existing?.sortOrder ?: 0,
                )
            )
            if (nextHidden && _uiState.value.selectedBucket == groupKey) {
                _uiState.update { it.copy(selectedBucket = null) }
            }
        }
    }

    fun moveGroupOrder(groupKey: String, delta: Int) {
        if (_uiState.value.parent.restricted) return
        viewModelScope.launch(Dispatchers.IO) {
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
                GroupPrefEntity(
                    groupKey = key,
                    hidden = cur?.hidden ?: false,
                    sortOrder = i,
                )
            } + existingByKey.values
                .filter { it.groupKey !in orderedSet }
                .mapIndexed { offset, hiddenPref ->
                    hiddenPref.copy(sortOrder = ordered.size + offset)
                }
            db.groupPrefDao().upsertAll(updated)
        }
    }

    fun setChannelHidden(channelId: String, hidden: Boolean, title: String = "") {
        if (_uiState.value.parent.restricted || !allowsChannelIdWithPrefs(channelId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(hidden = hidden))
        }
        if (title.isNotEmpty()) {
            if (hidden) {
                showToast(
                    str(R.string.err_channel_hid, title),
                    action = ToastAction(str(R.string.common_undo)) { setChannelHidden(channelId, hidden = false, title = title) },
                )
            } else {
                showToast(str(R.string.err_channel_restored, title))
            }
        }
    }

    fun setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) {
        if (!allowsChannelIdWithPrefs(channelId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(preferredVideoDecoder = mode?.name ?: "AUTO"))
        }
        showToast(str(R.string.err_channel_decoder_set, mode?.let { str(it.labelRes) } ?: str(R.string.common_auto_global)))
    }

    fun setChannelEpgOffset(channelId: String, offsetMinutes: Int) {
        if (!allowsChannelIdWithPrefs(channelId)) return
        val clamped = offsetMinutes.coerceIn(-720, 720)
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(epgOffsetMinutes = clamped))
        }
        showToast(str(R.string.err_channel_epg_offset_set, clamped))
    }

    fun setChannelAudioModeOverride(channelId: String, mode: AudioOutputMode?) {
        if (!allowsChannelIdWithPrefs(channelId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(preferredAudioMode = mode?.name ?: "AUTO"))
        }
        showToast(str(R.string.err_channel_audio_set, mode?.let { str(it.labelRes) } ?: str(R.string.common_auto_global)))
    }

    fun setChannelAudioOffsetMs(channelId: String, offsetMs: Int) {
        if (!allowsChannelIdWithPrefs(channelId)) return
        val clamped = offsetMs.coerceIn(-1000, 1000)
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(audioOffsetMs = clamped))
        }
        val st = _uiState.value
        val activeSlot0 = (st.singlePlayer.isSinglePlayerOpen && st.singlePlayer.activeChannelId == channelId) ||
            (!st.singlePlayer.isSinglePlayerOpen && st.guidePreviewChannelId == channelId)
        if (activeSlot0) {
            val effective = if (clamped != 0) clamped else st.audioSyncOffsetMs
            playerPool.updateAudioSyncOffsetMs(effective)
        }
        showToast(if (clamped == 0) str(R.string.err_channel_audio_offset_global) else str(R.string.err_channel_audio_offset_ms, clamped))
    }

    fun setChannelCustomEpgTvgId(channelId: String, customTvgId: String) {
        if (_uiState.value.parent.restricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = customTvgId.trim()
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(customEpgTvgId = clean))
        }
        showToast(if (clean.isEmpty()) str(R.string.err_channel_epg_id_reset) else str(R.string.err_channel_epg_id_assigned, clean))
    }

    private fun resolveDisplayChannelTitle(
        channel: ChannelEntity,
        state: MainUiState = _uiState.value,
    ): String {
        state.channelPrefs[channel.channelId]?.customTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val visibleIdx = visibleIndexFor(state)[channel.channelId]
        if (visibleIdx != null) {
            state.visibleChannels.getOrNull(visibleIdx)?.title?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return if (state.titleOptimizerEnabled) {
            com.dialbird.app.data.mapping.TitleOptimizer.cleanSingle(
                rawTitle = channel.title,
                config = com.dialbird.app.data.mapping.TitleOptimizerConfig(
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
        if (_uiState.value.parent.restricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = customTitle?.trim()?.take(80)?.takeIf { it.isNotEmpty() }
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(customTitle = clean))
        }
        if (_uiState.value.singlePlayer.isSinglePlayerOpen &&
            _uiState.value.singlePlayer.isLiveStream &&
            _uiState.value.singlePlayer.activeChannelId == channelId
        ) {
            val st = _uiState.value
            val rawCh = rawEnabledChannelsById[channelId]
                ?: st.allEnabledChannels.firstOrNull { it.channelId == channelId }
            val fallbackTitle = if (rawCh != null && st.titleOptimizerEnabled) {
                com.dialbird.app.data.mapping.TitleOptimizer.cleanSingle(
                    rawTitle = rawCh.title,
                    config = com.dialbird.app.data.mapping.TitleOptimizerConfig(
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
        showToast(if (clean == null) str(R.string.err_channel_name_reset) else str(R.string.err_channel_renamed, clean))
    }

    fun assignChannelCustomGroup(channelId: String, customGroup: String?) {
        if (_uiState.value.parent.restricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = customGroup?.trim()?.take(60)?.takeIf { it.isNotEmpty() }
        if (clean != null && _uiState.value.parent.restricted && clean in _uiState.value.parent.groups) return
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(customGroup = clean))
        }
        showToast(if (clean == null) str(R.string.err_channel_group_reset) else str(R.string.err_channel_group_assigned, clean))
    }

    fun setChannelBackupChannelId(channelId: String, backupChannelId: String?) {
        if (_uiState.value.parent.restricted || !allowsChannelIdWithPrefs(channelId)) return
        val clean = backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId }
        if (clean != null && !allowsChannelIdWithPrefs(clean)) return
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(backupChannelId = clean))
        }
        if (clean == null) {
            showToast(str(R.string.guide_ctx_backup_cleared))
        } else {
            val backupTitle = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == clean }?.title ?: clean
            showToast(str(R.string.guide_ctx_backup_saved, backupTitle))
        }
    }

    suspend fun discoverHdHomeRunTuners(): List<DiscoveredHdHomeRunTuner> = withContext(Dispatchers.IO) {
        runCatching { HdHomeRunClient().discoverLanTuners() }.getOrDefault(emptyList())
    }

    suspend fun fetchSourceAvailableGroups(sourceId: String): List<SourceGroupSummary> = withContext(Dispatchers.IO) {
        val src = db.playlistSourceDao().getById(sourceId) ?: return@withContext emptyList()
        val sec = secretStore.getSecrets(sourceId)
        syncRepository.fetchAvailableGroupsForSource(src, sec, _uiState.value.defaultUserAgent)
    }

    fun updateSourceIncludedGroups(sourceId: String, selectedGroups: Collection<String>) {
        val encoded = SourceGroupFilter.encodeAllowedGroups(selectedGroups)
        viewModelScope.launch {
            syncJob?.cancel()
            withContext(Dispatchers.IO) {
                configMutex.withLock {
                    SyncRepository.globalSyncMutex.withLock {
                        val existing = db.playlistSourceDao().getById(sourceId) ?: return@withLock
                        db.playlistSourceDao().upsert(
                            existing.copy(
                                includedGroupsJson = encoded,
                                playlistEtag = "",
                                playlistLastModified = "",
                            )
                        )
                    }
                }
            }
            showToast(
                if (encoded == null) str(R.string.source_groups_filter_cleared)
                else quantity(R.plurals.source_groups_filter_saved_plural, selectedGroups.size)
            )
            syncSingleSource(sourceId)
        }
    }

    fun moveChannelOrder(channelId: String, delta: Int) {
        if (_uiState.value.parent.restricted) return
        val visible = _uiState.value.visibleChannels
        val target = visible.firstOrNull { it.channelId == channelId } ?: return
        val inBucket = visible.filter { it.bucket == target.bucket }.toMutableList()
        val idx = inBucket.indexOfFirst { it.channelId == channelId }
        val targetIdx = idx + delta
        if (idx < 0 || targetIdx !in inBucket.indices) return
        val moved = inBucket.removeAt(idx)
        inBucket.add(targetIdx, moved)
        viewModelScope.launch(Dispatchers.IO) {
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
            }
        }
    }

    fun addExtraEpgSource(name: String, url: String): String? {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return str(R.string.parental_access_required)
        }
        if (_uiState.value.extraEpgSources.size >= ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
            return str(R.string.err_limit_extra_epg_sources, ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES)
        }
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(cleanUrl)) {
            return str(R.string.err_epg_url_invalid)
        }
        val cleanName = name.trim().take(64).ifBlank {
            cleanUrl.toHttpUrlOrNull()?.host ?: str(R.string.settings_extra_epg_default_name)
        }
        val entity = ExtraEpgSourceEntity(
            id = "xepg_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            epgUrl = "",
            enabled = true,
        )
        viewModelScope.launch(Dispatchers.IO) {
            var blockedByParental = false
            val saved = configMutex.withLock {
                if (_uiState.value.parent.restricted) {
                    blockedByParental = true
                    return@withLock false
                }
                val atCap = db.extraEpgSourceDao().getAll().size >= ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES
                if (atCap) {
                    false
                } else {
                    try {
                        secretStore.setExtraEpgUrl(entity.id, cleanUrl)
                        db.withTransaction {
                            check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                            if (db.extraEpgSourceDao().getAll().size >= ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                                throw IllegalStateException("limit")
                            }
                            db.extraEpgSourceDao().upsert(entity)
                        }
                        true
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        runCatching { secretStore.deleteExtraEpgUrl(entity.id) }
                        if (e.message == "limit") {
                            false
                        } else if (_uiState.value.parent.restricted) {
                            blockedByParental = true
                            false
                        } else {
                            showToast(str(R.string.err_source_save_failed))
                            return@launch
                        }
                    }
                }
            }
            if (blockedByParental) {
                showToast(str(R.string.parental_access_required))
                return@launch
            }
            if (!saved) {
                showToast(str(R.string.err_limit_extra_epg_sources, ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES))
                return@launch
            }
            refreshActiveConfiguredSecrets()
            val extraHosts = buildExtraEpgDisplayHosts()
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(extraEpgDisplayHosts = extraHosts) }
            }
            val syncedErr = syncExtraEpgSourcesLocked(listOf(entity))
            withContext(Dispatchers.Main.immediate) {
                rebuildEpgAndSportsIndex()
                if (syncedErr != null) showToast(str(R.string.err_extra_epg_warning, syncedErr))
            }
        }
        showToast(str(R.string.err_extra_epg_added, cleanName))
        return null
    }

    fun toggleExtraEpgSource(id: String) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            var blockedByParental = false
            val needsSync = configMutex.withLock {
                if (_uiState.value.parent.restricted) {
                    blockedByParental = true
                    return@withLock null
                }
                val existing = db.extraEpgSourceDao().getById(id) ?: return@withLock null
                val nextEnabled = !existing.enabled
                db.extraEpgSourceDao().setEnabled(id, nextEnabled)
                if (nextEnabled && existing.programCount == 0) existing.copy(enabled = true, epgUrl = "") else null
            }
            if (blockedByParental) {
                showToast(str(R.string.parental_access_required))
                return@launch
            }
            if (needsSync != null) {
                syncExtraEpgSourcesLocked(listOf(needsSync))
            }
            withContext(Dispatchers.Main.immediate) {
                rebuildEpgAndSportsIndex()
            }
        }
    }

    fun deleteExtraEpgSource(id: String) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            var blockedByParental = false
            configMutex.withLock {
                if (_uiState.value.parent.restricted) {
                    blockedByParental = true
                    return@withLock
                }
                SyncRepository.globalSyncMutex.withLock {
                    if (db.playlistSourceDao().getById(id) == null) {
                        db.epgProgramDao().deleteBySource(id)
                    }
                    db.extraEpgSourceDao().deleteById(id)
                    runCatching { secretStore.deleteExtraEpgUrl(id) }
                    refreshActiveConfiguredSecrets()
                }
            }
            if (blockedByParental) {
                showToast(str(R.string.parental_access_required))
                return@launch
            }
            val extraHosts = buildExtraEpgDisplayHosts()
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(extraEpgDisplayHosts = extraHosts) }
                rebuildEpgAndSportsIndex()
            }
        }
        showToast(str(R.string.err_extra_epg_removed))
    }

    fun syncExtraEpgSourcesNow() {
        if (syncJob?.isActive == true) return
        syncJob = viewModelScope.launch {
            val enabled = withContext(Dispatchers.IO) { db.extraEpgSourceDao().getEnabled() }
            if (enabled.isEmpty()) return@launch
            beginSync(str(R.string.err_syncing_extra_epg))
            try {
                val err = withContext(Dispatchers.IO) { syncExtraEpgSourcesLocked(enabled) }
                rebuildEpgAndSportsIndex()
                endSync(err)
                if (err != null) showToast(str(R.string.err_extra_epg_warning, err))
                else showToast(str(R.string.err_synced_extra_epg))
                evaluateAutoDvrRules()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                endSync()
                throw cancel
            } catch (_: Exception) {
                endSync()
                showToast(str(R.string.err_extra_epg_sync_failed))
            }
        }
    }

    fun syncEpgOnlyNow() {
        if (syncJob?.isActive == true) return
        syncJob = viewModelScope.launch {
            beginSync(str(R.string.settings_bg_sync_epg_running))
            try {
                val summary = syncRepository.syncEpgOnlyEnabledSources(_uiState.value.defaultUserAgent)
                val enabledExtra = withContext(Dispatchers.IO) { db.extraEpgSourceDao().getEnabled() }
                val extraError = if (enabledExtra.isNotEmpty()) {
                    withContext(Dispatchers.IO) { syncExtraEpgSourcesLocked(enabledExtra) }
                } else {
                    null
                }
                rebuildEpgAndSportsIndex()
                val allErrors = summary.errorMessages + listOfNotNull(extraError)
                val doneStatus = if (allErrors.isEmpty()) {
                    str(R.string.settings_bg_sync_epg_done)
                } else {
                    allErrors.first()
                }
                endSync(doneStatus)
                if (allErrors.isNotEmpty()) {
                    showToast(str(R.string.err_sync_warning, allErrors.first()))
                } else {
                    showToast(str(R.string.settings_bg_sync_epg_done))
                }
                refreshSportsData(force = false)
                evaluateAutoDvrRules()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                endSync()
                throw cancel
            } catch (_: Exception) {
                endSync(str(R.string.err_sync_interrupted))
                showToast(str(R.string.err_sync_could_not_finish))
            }
        }
    }

    private suspend fun syncExtraEpgSourcesLocked(sources: List<ExtraEpgSourceEntity>): String? {
        if (sources.isEmpty()) return null
        val inputs = sources.mapNotNull { row ->
            val resolvedUrl = runCatching { secretStore.getExtraEpgUrl(row.id) }.getOrDefault("")
                .ifBlank { row.epgUrl }
                .trim()
            if (resolvedUrl.isEmpty()) null
            else ExtraEpgInput(id = row.id, name = row.name, epgUrl = resolvedUrl, etag = row.etag)
        }
        if (inputs.isEmpty()) return null
        val results = syncRepository.syncExtraEpgSources(
            sources = inputs,
            retentionHours = 48,
            globalDefaultUserAgent = _uiState.value.defaultUserAgent,
        )
        val byId = sources.associateBy { it.id }
        val nowSec = System.currentTimeMillis() / 1000L
        var firstError: String? = null
        for (res in results) {
            val prev = byId[res.id] ?: continue
            val succeeded = res.error.isNullOrBlank()
            if (firstError == null && !succeeded) {
                firstError = "${prev.name}: ${res.error}"
            }
            db.extraEpgSourceDao().updateSyncMeta(
                id = res.id,
                etag = res.etag,
                lastSyncEpochSec = if (succeeded) nowSec else prev.lastSyncEpochSec,
                programCount = if (succeeded) res.programCount else prev.programCount,
                lastError = res.error,
            )
        }
        return firstError
    }

    fun toggleMyTeamEnabled(teamKey: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            db.myTeamDao().setEnabled(teamKey, enabled)
        }
    }

    private fun beginSync(status: String) {
        activeSyncCount += 1
        _syncStatusText.value = status
        _uiState.update { it.copy(isSyncing = true) }
    }

    private fun endSync(customStatus: String? = null) {
        activeSyncCount = (activeSyncCount - 1).coerceAtLeast(0)
        val stillSyncing = activeSyncCount > 0
        _uiState.update { it.copy(isSyncing = stillSyncing) }
        if (!stillSyncing) {
            val cur = _uiState.value
            _syncStatusText.value = customStatus ?: computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size)
        }
    }

    fun setSourceCatchupOffsetMinutes(sourceId: String, offsetMinutes: Int) {
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return
        val clamped = offsetMinutes.coerceIn(-720, 720)
        _uiState.update { cur ->
            val nextMap = cur.sourceCatchupOffsets.toMutableMap()
            if (clamped == 0) nextMap.remove(cleanId) else nextMap[cleanId] = clamped
            val persisted = nextMap.toMap()
            if (persisted.isEmpty()) {
                prefs.edit().remove("source_catchup_offsets_json").apply()
            } else {
                prefs.edit().putString("source_catchup_offsets_json", prefJson.encodeToString(persisted)).apply()
            }
            cur.copy(sourceCatchupOffsets = persisted)
        }
    }

    fun syncAllSources() {
        if (syncJob?.isActive == true) return
        syncJob = viewModelScope.launch {
            beginSync(str(R.string.err_syncing_playlists_epg))
            try {
                val summary = syncRepository.syncAllEnabledSources(_uiState.value.defaultUserAgent, buildUserMarketPrefs())
                val enabledExtra = withContext(Dispatchers.IO) { db.extraEpgSourceDao().getEnabled() }
                val extraError = if (enabledExtra.isNotEmpty()) {
                    withContext(Dispatchers.IO) { syncExtraEpgSourcesLocked(enabledExtra) }
                } else {
                    null
                }
                rebuildEpgAndSportsIndex()
                val allErrors = summary.errorMessages + listOfNotNull(extraError)
                val doneStatus = if (allErrors.isEmpty()) {
                    quantity(R.plurals.common_synced_channels, summary.totalVisibleChannels)
                } else {
                    allErrors.first()
                }
                com.dialbird.app.ui.settings.FeedbackEvents.record(if (allErrors.isEmpty()) com.dialbird.app.ui.settings.FeedbackEvents.Event.SYNC_COMPLETED else com.dialbird.app.ui.settings.FeedbackEvents.Event.SYNC_FAILED)
                endSync(doneStatus)
                if (allErrors.isNotEmpty()) {
                    showToast(str(R.string.err_sync_warning, allErrors.first()))
                } else if (summary.syncedSources > 0) {
                    showToast(quantity(R.plurals.common_synced_live_channels, summary.totalVisibleChannels))
                }
                refreshSportsData(force = true)
                evaluateAutoDvrRules()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                endSync()
                throw cancel
            } catch (_: Exception) {
                endSync(str(R.string.err_sync_interrupted))
                showToast(str(R.string.err_sync_could_not_finish))
            }
        }
    }

    fun syncSingleSource(sourceId: String) {
        if (syncJob?.isActive == true) return
        syncJob = viewModelScope.launch {
            beginSync(str(R.string.err_syncing_source))
            try {
                val err = syncRepository.syncSingleSource(sourceId, _uiState.value.defaultUserAgent, buildUserMarketPrefs())
                reloadCatalogFromDb()
                com.dialbird.app.ui.settings.FeedbackEvents.record(if (err == null) com.dialbird.app.ui.settings.FeedbackEvents.Event.SYNC_COMPLETED else com.dialbird.app.ui.settings.FeedbackEvents.Event.SYNC_FAILED)
                endSync(err)
                if (err != null) {
                    showToast(str(R.string.err_sync_error, err))
                } else {
                    showToast(str(R.string.err_source_synced))
                }
                refreshSportsData(force = false)
                evaluateAutoDvrRules()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                endSync()
                throw cancel
            } catch (_: Exception) {
                endSync(str(R.string.err_sync_interrupted))
                showToast(str(R.string.err_sync_could_not_finish))
            }
        }
    }

    private suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) {
        withContext(Dispatchers.Main.immediate) { syncJob?.cancel() }
        withContext(Dispatchers.IO) {
            configMutex.withLock {
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                SyncRepository.globalSyncMutex.withLock {
                if (ConfigBackupCodec.isReservedSourceId(source.id)) {
                    throw IllegalArgumentException(str(R.string.err_backup_invalid_source_id))
                }
                if (db.extraEpgSourceDao().getById(source.id) != null) {
                    throw IllegalArgumentException(str(R.string.err_backup_id_collision))
                }
                val previous = secretStore.getSecrets(source.id)
                val existing = db.playlistSourceDao().getById(source.id)
                if (existing == null && db.playlistSourceDao().getAll().size >= ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                    throw IllegalStateException(str(R.string.err_backup_too_many_sources, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
                }
                val srcTypeEnum = SourceType.fromString(source.sourceType)
                val cleanIncomingSecrets = StreamUrlResolver.sanitizeSecretsForSourceType(srcTypeEnum, secrets)
                val sameType = existing?.sourceType == source.sourceType
                val sameXtream = existing?.sourceType == SourceType.XTREAM.name &&
                    previous.xtreamBaseUrl == cleanIncomingSecrets.xtreamBaseUrl && previous.xtreamUsername == cleanIncomingSecrets.xtreamUsername
                val samePlaylist = sameType && when (srcTypeEnum) {
                    SourceType.XTREAM -> sameXtream
                    SourceType.STALKER -> previous.portalUrl == cleanIncomingSecrets.portalUrl && previous.portalMac == cleanIncomingSecrets.portalMac
                    SourceType.M3U_PLAYLIST -> previous.playlistUrl == cleanIncomingSecrets.playlistUrl
                    SourceType.HDHOMERUN -> previous.hdhomerunHost == cleanIncomingSecrets.hdhomerunHost
                }
                val sameAuthHeaders = previous.exportHeaderName == cleanIncomingSecrets.exportHeaderName &&
                    previous.exportHeaderValue == cleanIncomingSecrets.exportHeaderValue
                val sameFilterSettings = existing != null &&
                    existing.classificationMode == source.classificationMode &&
                    existing.includeUnmatchedGroups == source.includeUnmatchedGroups &&
                    existing.includeSportsReplayVod == source.includeSportsReplayVod &&
                    existing.includedGroupsJson == source.includedGroupsJson
                val keepPlaylistCache = samePlaylist && sameFilterSettings && sameAuthHeaders
                val sameEpg = samePlaylist && sameAuthHeaders && previous.epgUrl == cleanIncomingSecrets.epgUrl
                val knownLimit = existing?.providerConnectionLimit?.takeIf { sameXtream }
                val requested = (cleanIncomingSecrets.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                val mergedSecrets = cleanIncomingSecrets.copy(
                    configuredMaxConnections = requested,
                    streamStorageKey = cleanIncomingSecrets.streamStorageKey.ifBlank { previous.streamStorageKey },
                    epgCacheScope = if (sameEpg) cleanIncomingSecrets.epgCacheScope.ifBlank { previous.epgCacheScope } else "",
                    discoveredEpgUrls = if (samePlaylist && cleanIncomingSecrets.discoveredEpgUrls.isEmpty()) previous.discoveredEpgUrls else cleanIncomingSecrets.discoveredEpgUrls,
                )
                withContext(kotlinx.coroutines.NonCancellable) {
                    check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                    secretStore.setSecrets(source.id, mergedSecrets)
                    try {
                        db.playlistSourceDao().upsert(source.copy(
                            maxConnections = if (source.sourceType == SourceType.XTREAM.name) minOf(requested, knownLimit ?: 1) else requested,
                            providerConnectionLimit = knownLimit.takeIf { source.sourceType == SourceType.XTREAM.name },
                            lastSyncEpochSec = if (samePlaylist) existing?.lastSyncEpochSec ?: 0L else 0L,
                            lastSyncReadCount = if (samePlaylist) existing?.lastSyncReadCount ?: -1 else -1,
                            lastSyncChannelCount = if (samePlaylist) existing?.lastSyncChannelCount ?: 0 else 0,
                            lastSyncEpgCount = if (samePlaylist) existing?.lastSyncEpgCount ?: 0 else 0,
                            lastSyncError = if (samePlaylist) existing?.lastSyncError.orEmpty() else "",
                            accountExpiryEpochSec = if (sameXtream) existing?.accountExpiryEpochSec else null,
                            playlistEtag = if (keepPlaylistCache) existing?.playlistEtag.orEmpty() else "",
                            playlistLastModified = if (keepPlaylistCache) existing?.playlistLastModified.orEmpty() else "",
                            epgEtag = if (sameEpg) existing?.epgEtag.orEmpty() else "",
                            epgLastModified = if (sameEpg) existing?.epgLastModified.orEmpty() else "",
                            serverTimezone = if (sameXtream) existing?.serverTimezone.orEmpty() else "",
                            manualExpiryEpochSec = com.dialbird.app.data.config.SourceExpiryPolicy.sanitizeEpochSec(source.manualExpiryEpochSec),
                        ))
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        runCatching { secretStore.setSecrets(source.id, previous) }
                            .onFailure { failure.addSuppressed(it) }
                        refreshActiveConfiguredSecrets()
                        throw failure
                    }
                    refreshActiveConfiguredSecrets()
                }
                }
            }
        }
    }

    fun saveSourceAndSync(source: PlaylistSourceEntity, secrets: SourceSecrets, onSaved: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                persistSource(source, secrets)
                onSaved(true)
                syncSingleSource(source.id)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onSaved(false)
                showToast(str(R.string.err_source_save_failed))
            }
        }
    }

    fun deleteSource(sourceId: String) {
        viewModelScope.launch {
            syncJob?.cancel()
            try {
                configMutex.withLock {
                    withContext(Dispatchers.IO) {
                        val srcChannelIds = db.channelDao().getBySource(sourceId).map { it.channelId }.toSet()
                        if (srcChannelIds.isNotEmpty()) {
                            for (rem in db.reminderDao().getPending()) {
                                if (rem.channelId in srcChannelIds) {
                                    ReminderScheduler.cancelReminder(getApplication(), rem.reminderId)
                                }
                            }
                        }
                    }
                    syncRepository.deleteSource(sourceId)
                    withContext(Dispatchers.IO) { refreshActiveConfiguredSecrets() }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                showToast(str(R.string.err_source_remove_failed))
                return@launch
            }
            if (_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.singlePlayer.activeSourceId == sourceId) {
                closeSinglePlayer()
            }
            stopCastPlaybackIfMatches { targetMatchesSource(it, sourceId) }
            iptvVodRepoInstance?.clearSource(sourceId)
            _uiState.update { cur ->
                val nextOffsets = cur.sourceCatchupOffsets - sourceId
                if (nextOffsets.isEmpty()) {
                    prefs.edit().remove("source_catchup_offsets_json").apply()
                } else {
                    prefs.edit().putString("source_catchup_offsets_json", prefJson.encodeToString(nextOffsets)).apply()
                }
                cur.copy(
                    sourceCatchupOffsets = nextOffsets,
                    iptvVod = if (cur.iptvVod.selectedSourceId == sourceId) IptvVodUiState() else cur.iptvVod,
                )
            }
            com.dialbird.app.player.VodReplayCache.clearAsync(getApplication())
            clearStartupCacheSilently()
            reloadCatalogFromDb()
            refreshSportsData(force = false)
            showToast(str(R.string.err_source_removed))
        }
    }

    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) {
        viewModelScope.launch {
            syncJob?.cancel()
            try {
                configMutex.withLock {
                    syncRepository.setSourceEnabled(source.id, enabled)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                showToast(str(R.string.err_source_change_failed))
                return@launch
            }
            if (!enabled) {
                if (_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.singlePlayer.activeSourceId == source.id) {
                    closeSinglePlayer()
                }
                stopCastPlaybackIfMatches { targetMatchesSource(it, source.id) }
                clearStartupCacheSilently()
            }
            reloadCatalogFromDb()
            refreshSportsData(force = false)
        }
    }

    private fun targetMatchesSource(target: ActivePlaybackTarget?, sourceId: String): Boolean = when (target) {
        is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId == sourceId
        is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId == sourceId
        is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId == sourceId
        is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId == sourceId
        is ActivePlaybackTarget.JellyfinItemTarget, null -> false
    }

    private fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) {
        if (predicate(pendingCastTarget)) {
            cancelCastCredentialWarning()
        }
        if (predicate(activeCastTarget)) {
            disconnectCast()
        }
    }

    private fun isScoreAlertPollingEligible(): Boolean {
        val st = _uiState.value
        return isHostForeground && st.scoreAlertsEnabled && st.singlePlayer.isSinglePlayerOpen && !st.parent.restricted
    }

    private fun updateScoreAlertPolling() {
        if (!isScoreAlertPollingEligible()) {
            scoreAlertPollJob?.cancel()
            scoreAlertPollJob = null
            if (!_uiState.value.singlePlayer.isSinglePlayerOpen) {
                scoreAlertMonitor.reset()
                if (_uiState.value.activeScoreAlert != null) {
                    _uiState.update { it.copy(activeScoreAlert = null) }
                }
            }
            return
        }
        if (scoreAlertPollJob?.isActive == true) return
        scoreAlertPollJob = viewModelScope.launch {
            while (isActive && isScoreAlertPollingEligible()) {
                refreshSportsData(force = false)
                delay(45_000L)
            }
        }
    }

    fun setScoreAlertsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("score_alerts_enabled", enabled).apply()
        scoreAlertMonitor.reset()
        scoreAlertDismissJob?.cancel()
        _uiState.update { it.copy(scoreAlertsEnabled = enabled, activeScoreAlert = null) }
        updateScoreAlertPolling()
    }

    fun setScoreAlertsSpoilerSafe(spoilerSafe: Boolean) {
        prefs.edit().putBoolean("score_alerts_spoiler_safe", spoilerSafe).apply()
        _uiState.update { it.copy(scoreAlertsSpoilerSafe = spoilerSafe) }
    }

    fun dismissScoreAlert() {
        scoreAlertDismissJob?.cancel()
        _uiState.update { it.copy(activeScoreAlert = null) }
    }

    private fun setSportsForeground(foreground: Boolean) {
        sportsForeground = foreground
        if (!foreground) {
            sportsJob?.cancel()
            sportsMatchJob?.cancel()
            liveSportsTickerJob?.cancel()
            updateScoreAlertPolling()
        } else {
            if (_uiState.value.activeSection == NavSection.SPORTS) {
                startLiveSportsTicker()
                refreshSportsData()
            }
            updateScoreAlertPolling()
        }
    }

    private fun startLiveSportsTicker() {
        if (!sportsForeground) return
        liveSportsTickerJob?.cancel()
        liveSportsTickerJob = viewModelScope.launch {
            while (true) {
                delay(60_000L)
                if (_uiState.value.activeSection == NavSection.SPORTS && !_uiState.value.singlePlayer.isSinglePlayerOpen) {
                    refreshSportsData(force = false)
                }
            }
        }
    }

    fun refreshSportsData(force: Boolean = false) {
        if (!sportsForeground && !isScoreAlertPollingEligible()) return
        sportsJob?.cancel()
        sportsJob = viewModelScope.launch {
            val enabledTeamConfigs = withContext(Dispatchers.IO) { db.myTeamDao().getEnabled() }
                .map { sportsConfigLoader.entityToConfig(it) }
            val leagueKey = _uiState.value.selectedLeague
            val enabledLeagueSet = _uiState.value.enabledLeagues
            val targetSb = if (leagueKey == "all" || isScoreAlertPollingEligible()) {
                null
            } else {
                sportsBundle.scoreboards.firstOrNull { it.key == leagueKey }
            }
            val snap = espnClient.fetchMyTeamsAndLeague(
                myTeams = enabledTeamConfigs,
                targetScoreboard = targetSb,
                allScoreboards = sportsBundle.scoreboards,
                forceRefresh = force,
                enabledLeagues = enabledLeagueSet,
            )
            ensureActive()
            lastEspnSnapshot = snap
            recomputeMatchedSports()
        }
    }

    private fun recomputeMatchedSports() {
        sportsMatchJob?.cancel()
        val snap = lastEspnSnapshot ?: return
        val idx = catalogIndex
        val teamEntities = _uiState.value.myTeamEntities.filter { it.enabled }
        val teamConfigs = teamEntities.map { sportsConfigLoader.entityToConfig(it) }

        sportsMatchJob = viewModelScope.launch(Dispatchers.IO) {
            val effDma = cachedEffectiveDmaDirectory.ifEmpty {
                sportsConfigLoader.buildEffectiveDmaDirectory(sportsBundle).also { cachedEffectiveDmaDirectory = it }
            }
            val teamsKey = teamConfigs.hashCode()
            val matcher = cachedSportsMatcher?.takeIf { cachedSportsMatcherKey == teamsKey }
                ?: SportsChannelMatcher(
                    myTeams = teamConfigs,
                    dmaDirectory = effDma,
                    feedHealthStore = feedHealthStore,
                    allMetros = sportsBundle.regions,
                ).also {
                    cachedSportsMatcherKey = teamsKey
                    cachedSportsMatcher = it
                }
            val nowMs = System.currentTimeMillis()
            val nowSec = nowMs / 1000L

            val leagueKey = _uiState.value.selectedLeague
            val enabledLeagueSet = _uiState.value.enabledLeagues
            val subfilter = _uiState.value.selectedSubfilter
            val env = SportsMatchEnv(
                catalogGen = catalogProjectionGen.get(),
                epgRev = SyncRepository.epgRevision.value,
                replaysGen = sportsReplaysGen.get(),
                teamsHash = teamsKey,
                healthSnapshot = feedHealthStore.healthSnapshot(nowMs),
            )
            val cachePair = sportsMatchCacheRef.get()
            val activeCache = if (cachePair != null && cachePair.first == env) {
                cachePair.second
            } else {
                ConcurrentHashMap<SportsMatchGameKey, SportsChannelMatcher.MatchedFeedAttachment>().also {
                    sportsMatchCacheRef.set(env to it)
                }
            }
            val matched = HashMap<String, GameEventItem>()
            fun enrich(game: GameEventItem): GameEventItem {
                ensureActive()
                if (idx == null) return game
                return matched.getOrPut(game.gameId) {
                    val gameKey = SportsMatchGameKey(
                        gameId = game.gameId,
                        league = game.league,
                        startTs = game.startTs,
                        isCompleted = game.isCompleted,
                        title = game.title,
                        shortTitle = game.shortTitle,
                        homeId = game.homeTeam.espnId,
                        homeName = game.homeTeam.name,
                        awayId = game.awayTeam.espnId,
                        awayName = game.awayTeam.name,
                        broadcasts = game.broadcastNetworks,
                    )
                    val attachment = activeCache[gameKey] ?: matcher.matchFeeds(game, idx, nowMs) { candidates ->
                        queryChannelPrograms(candidates, game.startTs - 1800L, game.startTs + 14_400L)
                    }.also { computed ->
                        if (activeCache.size > 400) activeCache.clear()
                        activeCache[gameKey] = computed
                    }
                    attachment.applyTo(game)
                }
            }
            val rawLeagueEvents = if (leagueKey == "all") {
                snap.allEvents.filter { it.league in enabledLeagueSet }
            } else {
                snap.scoreboardEventsByLeague[leagueKey].orEmpty()
            }
            val filteredEvents = rawLeagueEvents.filter { g ->
                if (g.league == "cfb") {
                    when (subfilter) {
                        "top25" -> g.isTop25
                        "sec" -> g.isSec
                        "live" -> g.isLive
                        else -> true
                    }
                } else {
                    true
                }
            }
            val enrichedGames = filteredEvents.map { g ->
                enrich(g)
            }

            val teamCards = teamConfigs.map { mt ->
                val sched = snap.teamSchedules[mt.key].orEmpty()
                val relevant = sched.filter { g ->
                    !g.isCompleted || (nowSec - g.startTs) <= 7L * 86_400L
                }.map { g ->
                    enrich(g)
                }
                val live = relevant.firstOrNull { it.isLive && !it.isCompleted }
                val upcoming = relevant.filter { !it.isLive }
                val next = upcoming.firstOrNull { !it.isCompleted } ?: upcoming.firstOrNull()
                MyTeamCard(
                    key = mt.key,
                    displayName = mt.displayName,
                    shortName = mt.shortName,
                    badgeCode = mt.badgeCode,
                    primaryColor = mt.primaryColor,
                    accentColor = mt.accentColor,
                    liveGame = live,
                    nextGame = next,
                    upcoming14d = upcoming.take(14),
                )
            }

            withContext(Dispatchers.Main.immediate) {
                val curSt = _uiState.value
                val enabledTeamKeys = teamConfigs.mapTo(HashSet()) { it.key }
                val scoreAlert = if (curSt.scoreAlertsEnabled && curSt.singlePlayer.isSinglePlayerOpen && !curSt.parent.restricted && enabledTeamKeys.isNotEmpty()) {
                    val alertCandidates = (enrichedGames + teamCards.mapNotNull { it.liveGame } + snap.allEvents).distinctBy { it.gameId }
                    scoreAlertMonitor.evaluate(
                        games = alertCandidates,
                        enabled = true,
                        myTeamKeys = enabledTeamKeys,
                        spoilerSafe = curSt.scoreAlertsSpoilerSafe,
                    )
                } else {
                    null
                }
                _uiState.update {
                    it.copy(
                        games = enrichedGames,
                        myTeams = teamCards,
                        scoresStale = snap.scoresStale,
                        hasLoadedScoresOnce = true,
                        lastScoresRefreshEpochSec = snap.lastSuccessEpochSec,
                        unhealthyChannelIds = feedHealthStore.unhealthyChannelIds(nowMs),
                        activeScoreAlert = scoreAlert ?: it.activeScoreAlert,
                    )
                }
                if (scoreAlert != null) {
                    scoreAlertDismissJob?.cancel()
                    scoreAlertDismissJob = viewModelScope.launch {
                        delay(6_000L)
                        _uiState.update { st -> if (st.activeScoreAlert === scoreAlert) st.copy(activeScoreAlert = null) else st }
                    }
                }
                scheduleTvHomeChannelSync()
            }
        }
    }

    // ==================== PREVIEW-IN-GUIDE & SINGLE PLAYER ====================

    private inline fun <T> withPlaybackSecrets(
        sourceId: String,
        preparingSinglePlayer: Boolean = false,
        resolve: (SourceSecrets) -> T,
    ): T? {
        return try {
            resolve(secretStore.getSecrets(sourceId))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                val message = str(R.string.err_source_cannot_read)
                val state = _uiState.value
                if (preparingSinglePlayer && state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeSourceId == sourceId) {
                    playerPool.releaseSlot(0)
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
        com.dialbird.app.recording.ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

    fun recordingWillInterruptViewing(channel: ChannelEntity): Boolean =
        com.dialbird.app.recording.StreamCapacity.device.willInterruptViewing(_uiState.value.quotaFor(channel.sourceId))

    private fun liveRequest(channel: ChannelEntity, backup: Boolean = false, preparingSinglePlayer: Boolean = false) =
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } || !allowsChannelWithPrefs(channel)) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            StreamUrlResolver.resolveLivePlayback(channel, state.sources.firstOrNull { it.id == channel.sourceId },
                secrets, state.defaultUserAgent, backup).copy(quota = state.quotaFor(channel.sourceId))
        }

    private fun archiveRequest(channel: ChannelEntity, program: EpgProgramEntity, backup: Boolean = false,
        preparingSinglePlayer: Boolean = false) =
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            !allowsChannelWithPrefs(channel) ||
            _uiState.value.parent.run { restricted && lockReplays }) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            StreamUrlResolver.resolveCatchupPlayback(
                channel = channel,
                program = program,
                source = state.sources.firstOrNull { it.id == channel.sourceId },
                secrets = secrets,
                globalDefaultUserAgent = state.defaultUserAgent,
                useBackupDns = backup,
                catchupOffsetMinutes = state.sourceCatchupOffsets[channel.sourceId] ?: 0,
            )?.copy(quota = state.quotaFor(channel.sourceId))
        }

    private fun replayRequest(replay: SportsReplayEntity, backup: Boolean = false, preparingSinglePlayer: Boolean = false) =
        if (_uiState.value.parent.run { restricted && lockReplays } ||
            _uiState.value.sources.none { it.id == replay.sourceId && it.enabled && it.includeSportsReplayVod } ||
            !com.dialbird.app.data.mapping.SportsReplayFilter.isReplayItem(replay.categoryName, replay.title)) null
        else withPlaybackSecrets(replay.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            StreamUrlResolver.resolveSportsReplayPlayback(replay, state.sources.firstOrNull { it.id == replay.sourceId },
                secrets, state.defaultUserAgent, backup).copy(quota = state.quotaFor(replay.sourceId))
        }

    fun previewChannelInGuide(channel: ChannelEntity) {
        if (!allowsChannelWithPrefs(channel)) return
        val st = _uiState.value
        if (!isHostForeground || st.singlePlayer.isSinglePlayerOpen || !st.previewInGuide || st.cast.isConnectingOrConnected) return
        if (st.guidePreviewChannelId == channel.channelId && playerPool.getSlot(0)?.currentChannelId == channel.channelId) {
            return
        }
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            guidePreviewJob = viewModelScope.launch {
                val hydrated = withContext(Dispatchers.IO) { db.channelDao().getById(targetId) } ?: return@launch
                val cur = _uiState.value
                if (!isHostForeground || cur.singlePlayer.isSinglePlayerOpen || !cur.previewInGuide || cur.cast.isConnectingOrConnected) return@launch
                if (!allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs)) return@launch
                startGuidePreviewPlayback(hydrated)
            }
            return
        }
        startGuidePreviewPlayback(rawChannel)
    }

    private fun startGuidePreviewPlayback(channel: ChannelEntity) {
        val req = liveRequest(channel) ?: return
        _uiState.update { it.copy(guidePreviewChannelId = channel.channelId) }
        val cfg = currentEngineConfig(channel.channelId).copy(
            liveBufferProfile = LiveBufferProfile.FAST_ZAP,
            afrMode = AfrMode.OFF,
            liveBackBufferMs = 0,
            liveTimeshiftSec = 0,
        )
        val slot = playerPool.getOrCreateSlot(
            slotIndex = 0,
            isMultiView = false,
            enableMediaSession = false,
            config = cfg,
            isLiveContent = true,
        )
        playerPool.setFocusedAudioSlot(0)
        playerPool.playStream(slot, channel.channelId, req, isLive = true)
    }

    fun stopGuidePreview() {
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        if (_uiState.value.guidePreviewChannelId == null) return
        _uiState.update { it.copy(guidePreviewChannelId = null) }
        if (!_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.activeSection != NavSection.MULTI_VIEW) {
            playerPool.releaseSlot(0)
        }
    }

    fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption> = emptyList(),
        activeFeedIdx: Int = 0,
        gameId: String? = null,
        originTeamKey: String? = null,
    ) = openChannelInSinglePlayerInternal(
        channel = channel,
        feedOptions = feedOptions,
        activeFeedIdx = activeFeedIdx,
        gameId = gameId,
        originTeamKey = originTeamKey,
        preservePromotedMultiView = false,
    )

    private fun openChannelInSinglePlayerInternal(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption>,
        activeFeedIdx: Int,
        gameId: String?,
        originTeamKey: String?,
        preservePromotedMultiView: Boolean,
    ) {
        if (_uiState.value.sources.none { it.enabled && it.id == channel.sourceId }) return showToast(str(R.string.err_source_disabled))
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(rawChannel) || !allowsChannelWithPrefs(channel)) return selectSection(NavSection.SETTINGS)

        val castState = _uiState.value.cast
        val liveTarget = ActivePlaybackTarget.LiveChannel(rawChannel, feedOptions, activeFeedIdx, gameId, originTeamKey)
        if (castState.isConnected) {
            zapDebounceJob?.cancel()
            requestCastForTarget(liveTarget)
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            zapDebounceJob?.cancel()
            pendingCastTarget = liveTarget
            pendingCastStartPosMs = 0L
            return
        }

        persistActiveNonLiveProgress(includeJellyfin = false)
        stopActiveJellyfinSessionIfNeeded()
        cancelPendingJellyfinPlaybackPlan()
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        watchProgressJob?.cancel()
        watchProgressJob = null
        zapDebounceJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        pausedByAfrResync = false
        if (!preservePromotedMultiView) {
            promotedMultiViewSnapshot = null
        }
        releaseMultiViewPlayers()
        singleSessionTriedChannelIds.clear()

        val prevId = _uiState.value.singlePlayer.activeChannelId.takeIf { it.isNotBlank() && it != channel.channelId }
            ?: _uiState.value.lastChannelId?.takeIf { it != channel.channelId }
        if (prevId != null) {
            previousPlayedChannelId = prevId
        }
        activeTarget = liveTarget

        prefs.edit().putString("last_channel_id", channel.channelId).apply()
        viewModelScope.launch(Dispatchers.IO) {
            db.recentChannelDao().upsert(RecentChannelEntity(channel.channelId, System.currentTimeMillis() / 1000L))
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val currentProgs = _uiState.value.epgByChannelId[channel.channelId].orEmpty()
        val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(
            currentProgs,
            nowSec,
        )
        val displayTitle = resolveDisplayChannelTitle(rawChannel, _uiState.value)
        val canStartOver = rawChannel.hasCatchup && nowProg != null &&
            StreamUrlResolver.isCatchupAvailable(rawChannel, nowProg, nowSec) &&
            !(_uiState.value.parent.restricted && _uiState.value.parent.lockReplays)

        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastChannelId = channel.channelId,
                lastReturnedChannelId = channel.channelId,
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
                    feedOptions = feedOptions,
                    activeFeedIndex = activeFeedIdx,
                    gameId = gameId,
                    aspectMode = cur.singlePlayer.aspectMode,
                    currentProgramTitle = nowProg?.title.orEmpty(),
                    currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                    currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                    nextProgramTitle = nextProg?.title.orEmpty(),
                ),
            )
        }
        _subtitleCues.value = emptyList()
        savedStateHandle[KEY_PLAYER_CHANNEL_ID] = channel.channelId
        if (rawChannel.streamRef.isEmpty()) {
            // Channel was tapped directly from the secret-free StartupCatalogCache before Room finished hydrating.
            val targetId = rawChannel.channelId
            viewModelScope.launch {
                val hydrated = withContext(Dispatchers.IO) { db.channelDao().getById(targetId) }
                if (_uiState.value.singlePlayer.activeChannelId != targetId || !_uiState.value.singlePlayer.isSinglePlayerOpen) return@launch
                if (hydrated == null) {
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = str(R.string.err_channel_unavailable_refresh),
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
                activeTarget = ActivePlaybackTarget.LiveChannel(hydrated, feedOptions, activeFeedIdx, gameId, originTeamKey)
                if (_uiState.value.cast.isConnected) {
                    requestCastForTarget(ActivePlaybackTarget.LiveChannel(hydrated, feedOptions, activeFeedIdx, gameId, originTeamKey))
                } else {
                    startChannelPlayback(channel = hydrated, preferExtAudio = false, forcedFormat = StreamFormat.AUTO, useBackupDns = false)
                    if (nowProg == null) {
                        maybeFetchXtreamShortEpg(hydrated)
                    }
                }
            }
        } else {
            startChannelPlayback(channel = rawChannel, preferExtAudio = false, forcedFormat = StreamFormat.AUTO, useBackupDns = false)
            if (nowProg == null) {
                maybeFetchXtreamShortEpg(rawChannel)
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
            showToast(str(R.string.err_channel_unavailable_refresh))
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
        showToast(str(R.string.err_no_live_or_replay))
    }

    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) {
        if (_uiState.value.sources.none { it.enabled && it.id == channel.sourceId }) return showToast(str(R.string.err_source_disabled))
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(rawChannel) || !allowsChannelWithPrefs(channel) ||
            _uiState.value.parent.run { restricted && lockReplays }
        ) return selectSection(NavSection.SETTINGS)
        if (!StreamUrlResolver.isCatchupAvailable(rawChannel, program, System.currentTimeMillis() / 1000L)) {
            showToast(
                if (rawChannel.hasCatchup) str(R.string.err_program_outside_catchup)
                else str(R.string.err_catchup_unavailable_on, channel.title),
            )
            return
        }

        val progressKey = catchupProgressKey(rawChannel.channelId, program)
        val resumePosMs = when {
            startOver -> C.TIME_UNSET
            overrideStartPositionMs != C.TIME_UNSET && overrideStartPositionMs > 0L -> overrideStartPositionMs
            else -> resolveResumablePositionMs(progressKey)
        }
        val catchupTarget = ActivePlaybackTarget.CatchupProgram(rawChannel, program, gameId, originTeamKey)
        val castState = _uiState.value.cast
        if (castState.isConnected) {
            requestCastForTarget(
                target = catchupTarget,
                startPositionMs = if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs,
            )
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            pendingCastTarget = catchupTarget
            pendingCastStartPosMs = if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs
            return
        }

        persistActiveNonLiveProgress(includeJellyfin = false)
        stopActiveJellyfinSessionIfNeeded()
        cancelPendingJellyfinPlaybackPlan()
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        watchProgressJob?.cancel()
        zapDebounceJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        pausedByAfrResync = false
        promotedMultiViewSnapshot = null
        releaseMultiViewPlayers()
        singleSessionTriedChannelIds.clear()
        activeTarget = catchupTarget

        val displayTitle = resolveDisplayChannelTitle(channel, _uiState.value)

        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedChannelId = channel.channelId,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = program.title,
                    subtitle = str(R.string.player_catchup_subtitle, displayTitle),
                    activeChannelId = channel.channelId,
                    activeSourceId = channel.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = true,
                    isReplayPlayback = false,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                    currentProgramTitle = program.title,
                    currentProgramStartSec = program.startEpochSec,
                    currentProgramEndSec = program.endEpochSec,
                ),
            )
        }
        _subtitleCues.value = emptyList()
        savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
        if (rawChannel.streamRef.isEmpty()) {
            val targetId = rawChannel.channelId
            viewModelScope.launch {
                val hydrated = withContext(Dispatchers.IO) { db.channelDao().getById(targetId) }
                if (_uiState.value.singlePlayer.activeChannelId != targetId || !_uiState.value.singlePlayer.isSinglePlayerOpen) return@launch
                if (hydrated == null) {
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = str(R.string.err_archive_unavailable),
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
                activeTarget = ActivePlaybackTarget.CatchupProgram(hydrated, program, gameId, originTeamKey)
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
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) {
        if (_uiState.value.parent.run { restricted && lockReplays }) return selectSection(NavSection.SETTINGS)
        val progressKey = PlaybackProgressEntity.buildKey("replay", replay.replayId)
        val resumePosMs = when {
            startOver -> C.TIME_UNSET
            overrideStartPositionMs != C.TIME_UNSET && overrideStartPositionMs > 0L -> overrideStartPositionMs
            else -> resolveResumablePositionMs(progressKey)
        }
        val replayTarget = ActivePlaybackTarget.ReplayVod(replay, gameId, originTeamKey)
        val castState = _uiState.value.cast
        if (castState.isConnected) {
            requestCastForTarget(
                target = replayTarget,
                startPositionMs = if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs,
            )
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            pendingCastTarget = replayTarget
            pendingCastStartPosMs = if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs
            return
        }

        persistActiveNonLiveProgress(includeJellyfin = false)
        stopActiveJellyfinSessionIfNeeded()
        cancelPendingJellyfinPlaybackPlan()
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        watchProgressJob?.cancel()
        zapDebounceJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        pausedByAfrResync = false
        promotedMultiViewSnapshot = null
        releaseMultiViewPlayers()
        singleSessionTriedChannelIds.clear()
        activeTarget = replayTarget

        _uiState.update { cur ->
            cur.copy(
                guidePreviewChannelId = null,
                lastReturnedGameId = gameId,
                lastReturnedTeamKey = originTeamKey,
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    title = replay.title,
                    subtitle = str(R.string.player_replay_subtitle, replay.categoryName),
                    activeChannelId = replay.replayId,
                    activeSourceId = replay.sourceId,
                    isLiveStream = false,
                    isCatchupPlayback = false,
                    isReplayPlayback = true,
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                ),
            )
        }
        _subtitleCues.value = emptyList()
        savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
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
        if (state.parent.restricted && state.parent.lockReplays) {
            showToast(str(R.string.err_start_over_parental))
            return
        }
        if (!channel.hasCatchup) {
            showToast(str(R.string.err_start_over_unsupported, sp.title))
            return
        }
        val nowSec = System.currentTimeMillis() / 1000L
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
        viewModelScope.launch {
            val programs = loadChannelCatchupPrograms(channel)
            val now = System.currentTimeMillis() / 1000L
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
                showToast(str(R.string.err_start_over_no_program))
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || sp.isLiveStream) return
        val clamped = if (speed.isFinite()) speed.coerceIn(0.75f, 2.0f) else 1.0f
        playerPool.setPlaybackSpeed(0, clamped)
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(playbackSpeed = clamped)) }
    }

    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot? =
        playerPool.captureDiagnostics(slotIndex)

    private fun catchupProgressKey(channelId: String, program: EpgProgramEntity): String =
        PlaybackProgressEntity.buildKey("catchup", "${channelId}:${program.providerStartEpochSec()}")

    private fun resolveResumablePositionMs(itemKey: String): Long {
        val saved = _uiState.value.progressByKey[itemKey] ?: return C.TIME_UNSET
        if (saved.positionMs < 5_000L) return C.TIME_UNSET
        if (saved.durationMs > 0L && (saved.positionMs * 100L) / saved.durationMs >= 95L) return C.TIME_UNSET
        return saved.positionMs
    }

    fun getSavedWatchProgress(itemType: String, itemId: String): PlaybackProgressEntity? {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val saved = _uiState.value.progressByKey[key] ?: return null
        if (saved.partIndex <= 0 && saved.positionMs < 5_000L) return null
        if (saved.durationMs > 0L && (saved.positionMs * 100L) / saved.durationMs >= 95L) return null
        return saved
    }

    fun getSavedWatchProgressMs(itemType: String, itemId: String): Long {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val pos = resolveResumablePositionMs(key)
        return if (pos == C.TIME_UNSET) 0L else pos
    }

    fun saveRecordingWatchProgress(
        recording: Recording,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int = 0,
        partPositionMs: Long = positionMs,
        isLastPart: Boolean = true,
    ) {
        saveWatchProgressInternal(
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

    fun clearWatchProgress(itemKey: String) {
        if (itemKey.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.playbackProgressDao().deleteByKey(itemKey)
        }
    }

    private fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? {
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

    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean = false) {
        val st = _uiState.value
        when (item.itemType.lowercase(Locale.ROOT)) {
            "replay" -> {
                val replay = st.sportsReplays.firstOrNull { it.replayId == item.itemId }
                if (replay != null) {
                    openSportsReplay(replay, startOver = startOver)
                } else {
                    showToast(str(R.string.err_replay_unavailable))
                }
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
                        showToast(str(R.string.err_replay_unavailable))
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
                    showToast(str(R.string.vod_err_load_failed))
                }
            }
            "recording", "dvr" -> {
                val rec = st.recordings.firstOrNull { it.id == item.itemId }
                if (rec == null) {
                    showToast(str(R.string.err_recording_unavailable))
                } else if (!canAccessRecording(rec)) {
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
                    showToast(str(R.string.err_channel_no_longer_available))
                    return
                }
                viewModelScope.launch {
                    val progs = loadChannelCatchupPrograms(ch)
                    val matched = targetStartSec?.let { ts ->
                        progs.firstOrNull { it.providerStartEpochSec() == ts || it.startEpochSec == ts }
                    }
                    if (matched != null && StreamUrlResolver.isCatchupAvailable(ch, matched, System.currentTimeMillis() / 1000L)) {
                        openCatchupProgram(ch, matched, startOver = startOver)
                    } else {
                        showToast(str(R.string.err_catchup_expired))
                    }
                }
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                val ch = st.allEnabledChannels.firstOrNull { it.channelId == chId }
                if (ch != null) openChannelInSinglePlayer(ch)
                else showToast(str(R.string.err_channel_unavailable))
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
    ) {
        if (itemId.isBlank()) return
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val safePos = positionMs.coerceAtLeast(0L)
        val safeDur = durationMs.coerceAtLeast(0L)
        val safePartIdx = partIndex.coerceAtLeast(0)
        val safePartPos = partPositionMs.coerceAtLeast(0L)
        viewModelScope.launch(Dispatchers.IO) {
            if (isLastPart && safeDur > 0L && (safePos * 100L) / safeDur >= 95L) {
                db.playbackProgressDao().deleteByKey(key)
            } else if (safePartIdx > 0 || (safeDur > 0L && safePos >= 5_000L) || (safeDur == 0L && safePos >= 10_000L)) {
                db.playbackProgressDao().upsert(
                    PlaybackProgressEntity(
                        itemKey = key,
                        itemType = itemType,
                        itemId = itemId,
                        title = title,
                        channelId = channelId,
                        positionMs = safePos,
                        durationMs = safeDur,
                        updatedAtEpochMs = System.currentTimeMillis(),
                        partIndex = safePartIdx,
                        partPositionMs = safePartPos,
                    )
                )
            }
        }
    }

    private fun persistCurrentNonLiveProgress(
        markCompleted: Boolean = false,
        includeJellyfin: Boolean = true,
    ) {
        val target = activeTarget ?: return
        val slot = playerPool.getSlot(0)
        val posMs = slot?.player?.currentPosition?.takeIf { it >= 0L } ?: 0L
        val durMs = slot?.player?.duration?.takeIf { it > 0L } ?: 0L
        when (target) {
            is ActivePlaybackTarget.ReplayVod -> {
                val key = PlaybackProgressEntity.buildKey("replay", target.replay.replayId)
                if (markCompleted) {
                    clearWatchProgress(key)
                } else {
                    saveWatchProgressInternal(
                        itemType = "replay",
                        itemId = target.replay.replayId,
                        title = target.replay.title,
                        channelId = null,
                        positionMs = posMs,
                        durationMs = durMs,
                    )
                }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val itemId = "${target.channel.channelId}:${target.program.providerStartEpochSec()}"
                val key = PlaybackProgressEntity.buildKey("catchup", itemId)
                if (markCompleted) {
                    clearWatchProgress(key)
                } else {
                    val estDur = durMs.takeIf { it > 0L }
                        ?: ((target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1000L)
                    saveWatchProgressInternal(
                        itemType = "catchup",
                        itemId = itemId,
                        title = target.program.title,
                        channelId = target.channel.channelId,
                        positionMs = posMs,
                        durationMs = estDur,
                    )
                }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val key = PlaybackProgressEntity.buildKey("iptv_vod", itemId)
                val legacyKey = PlaybackProgressEntity.buildKey("vod", itemId)
                if (markCompleted) {
                    clearWatchProgress(key)
                    clearWatchProgress(legacyKey)
                } else {
                    saveWatchProgressInternal(
                        itemType = "iptv_vod",
                        itemId = itemId,
                        title = target.episode?.let { "${target.item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: target.item.title,
                        channelId = target.item.categoryName.takeIf { it.isNotBlank() },
                        positionMs = posMs,
                        durationMs = durMs,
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
            is ActivePlaybackTarget.LiveChannel -> Unit
        }
    }

    private fun startWatchProgressTracker() {
        watchProgressJob?.cancel()
        watchProgressJob = viewModelScope.launch {
            while (_uiState.value.singlePlayer.isSinglePlayerOpen && !_uiState.value.singlePlayer.isLiveStream) {
                delay(10_000L)
                if (!_uiState.value.singlePlayer.isSinglePlayerOpen || _uiState.value.singlePlayer.isLiveStream) break
                if (!_uiState.value.singlePlayer.isPaused) {
                    persistCurrentNonLiveProgress()
                }
            }
        }
    }

    private fun maybeFetchXtreamShortEpg(channel: ChannelEntity) {
        if (!channel.streamRef.startsWith("xtream:live:")) return
        val source = _uiState.value.sources.firstOrNull { it.id == channel.sourceId && it.enabled } ?: return
        if (source.sourceType != SourceType.XTREAM.name) return
        val streamId = channel.streamRef.removePrefix("xtream:live:").substringBefore('.').trim()
        if (streamId.isEmpty()) return
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(shortEpgLastFetchMs) {
            val prev = shortEpgLastFetchMs[channel.channelId]
            if (prev != null && (nowMs - prev) < 15 * 60_000L) return
            // Brief 60s in-flight/failure backoff; overwritten to full 15m TTL only when fetch yields programs.
            shortEpgLastFetchMs[channel.channelId] = nowMs - (14 * 60_000L)
        }
        val ua = source.userAgent.ifBlank { _uiState.value.defaultUserAgent }
        val targetTvgLower = channel.tvgIdLower.ifBlank { "xtream:$streamId" }
        viewModelScope.launch {
            val programs = withContext(Dispatchers.IO) {
                runCatching {
                    val secrets = secretStore.getSecrets(source.id)
                    if (secrets.xtreamBaseUrl.isBlank() || secrets.xtreamUsername.isBlank()) return@runCatching emptyList()
                    val fetched = SyncRequests.run {
                        shortEpgXtreamClient.fetchShortEpg(source.id, secrets, streamId, ua)
                    }
                    val normalized = fetched.map { prog ->
                        if (prog.tvgIdLower == targetTvgLower) prog else prog.copy(tvgIdLower = targetTvgLower)
                    }
                    if (normalized.isNotEmpty() && channel.tvgIdLower.isNotBlank()) {
                        runCatching { db.epgProgramDao().insertBatch(normalized) }
                    }
                    normalized
                }.getOrDefault(emptyList())
            }
            if (programs.isEmpty()) return@launch
            synchronized(shortEpgLastFetchMs) {
                shortEpgLastFetchMs[channel.channelId] = SystemClock.elapsedRealtime()
            }
            val nowSec = System.currentTimeMillis() / 1000L
            val offsetSec = (source.epgOffsetMinutes.coerceIn(-720, 720) +
                (_uiState.value.channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0).coerceIn(-720, 720)) * 60L
            val shifted = if (offsetSec == 0L) {
                programs
            } else {
                programs.map { p -> p.withDisplayOffsetSeconds(offsetSec) }
            }
            val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(shifted, nowSec)
            _uiState.update { cur ->
                val mergedEpg = cur.epgByChannelId + (channel.channelId to shifted)
                val sp = cur.singlePlayer
                val nextSp = if (sp.isSinglePlayerOpen && sp.isLiveStream && sp.activeChannelId == channel.channelId && sp.currentProgramTitle.isBlank() && nowProg != null) {
                    val canStartOver = channel.hasCatchup &&
                        StreamUrlResolver.isCatchupAvailable(channel, nowProg, nowSec) &&
                        !(cur.parent.restricted && cur.parent.lockReplays)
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
    ) {
        if (!isHostForeground && !backgroundLiveAudioActive) return
        val baseReq = liveRequest(channel, useBackupDns, preparingSinglePlayer = true)
        val req = if (baseReq != null && !overrideUrl.isNullOrBlank()) baseReq.copy(url = overrideUrl) else baseReq
        if (req == null) {
            _uiState.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: str(R.string.err_channel_unavailable_refresh),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    )
                )
            }
            return
        }
        val cfg = currentEngineConfig(channel.channelId)
        val slot = playerPool.getOrCreateSlot(
            slotIndex = 0,
            isMultiView = false,
            preferExtensionAudio = preferExtAudio,
            config = cfg,
            isLiveContent = true,
        )
        playerPool.setFocusedAudioSlot(0)
        playerPool.applyLiveSettings(0, cfg, _uiState.value.singlePlayer.aspectMode)
        playerPool.playStream(slot, channel.channelId, req, isLive = true, forcedFormat = forcedFormat,
            playWhenReady = playWhenReady)
        slot.backupDnsAttempted = useBackupDns
        restartStallWatchdog(slot.prepGen)
    }

    private fun startCatchupPlayback(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = C.TIME_UNSET,
    ) {
        if (!isHostForeground) return
        val previous = playerPool.getSlot(0)?.takeIf { resume && !it.isLiveStream && it.currentChannelId == channel.channelId }
        val startPosition = previous?.player?.currentPosition?.takeIf { it > 0L } ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: previous?.player?.takeIf { it.mediaItemCount > 0 }?.playWhenReady ?: true
        val req = archiveRequest(channel, program, useBackupDns, preparingSinglePlayer = true)
        if (req == null) {
            _uiState.update {
                it.copy(
                    singlePlayer = it.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = it.singlePlayer.errorMessage ?: str(R.string.err_archive_unavailable),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    )
                )
            }
            return
        }
        val cfg = currentEngineConfig(channel.channelId)
        val slot = playerPool.getOrCreateSlot(
            slotIndex = 0,
            isMultiView = false,
            preferExtensionAudio = preferExtAudio,
            config = cfg,
            isLiveContent = false,
        )
        playerPool.setFocusedAudioSlot(0)
        playerPool.applyLiveSettings(0, cfg, _uiState.value.singlePlayer.aspectMode)
        playerPool.playStream(slot, channel.channelId, req, isLive = false, forcedFormat = forcedFormat,
            startPositionMs = startPosition, playWhenReady = wantPlay)
        val speed = _uiState.value.singlePlayer.playbackSpeed
        if (speed != 1.0f) playerPool.setPlaybackSpeed(0, speed)
        slot.backupDnsAttempted = useBackupDns
        restartStallWatchdog(slot.prepGen)
        if (wantPlay) startWatchProgressTracker()
    }

    private fun startReplayPlayback(
        replay: SportsReplayEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean = false,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = C.TIME_UNSET,
    ) {
        if (!isHostForeground) return
        val previous = playerPool.getSlot(0)?.takeIf { resume && !it.isLiveStream && it.currentChannelId == replay.replayId }
        val startPosition = previous?.player?.currentPosition?.takeIf { it > 0L } ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: previous?.player?.takeIf { it.mediaItemCount > 0 }?.playWhenReady ?: true
        val req = replayRequest(replay, useBackupDns, preparingSinglePlayer = true)
        if (req == null) {
            val msg = str(R.string.err_archive_unavailable)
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
        val slot = playerPool.getOrCreateSlot(
            slotIndex = 0,
            isMultiView = false,
            preferExtensionAudio = preferExtAudio,
            config = cfg,
            isLiveContent = false,
        )
        playerPool.setFocusedAudioSlot(0)
        playerPool.applyLiveSettings(0, cfg, _uiState.value.singlePlayer.aspectMode)
        playerPool.playStream(slot, replay.replayId, req, isLive = false, forcedFormat = forcedFormat,
            startPositionMs = startPosition, playWhenReady = wantPlay, isVodReplay = true)
        val speed = _uiState.value.singlePlayer.playbackSpeed
        if (speed != 1.0f) playerPool.setPlaybackSpeed(0, speed)
        slot.backupDnsAttempted = useBackupDns
        restartStallWatchdog(slot.prepGen)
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
        val nextIdx = if (curIdx < 0) 0 else Math.floorMod(curIdx + effectiveDelta, list.size)
        val target = list[nextIdx]
        zapDebounceJob?.cancel()
        if (target.channelId == sp.activeChannelId) {
            if (pendingZapChannelId != null) {
                pendingZapChannelId = null
                val nowSec = System.currentTimeMillis() / 1000L
                val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(st.epgByChannelId[target.channelId].orEmpty(), nowSec)
                val restoredTitle = resolveDisplayChannelTitle(target, st)
                val slotPlayer = playerPool.getSlot(0)?.player
                val stillBuffering = slotPlayer?.playbackState == Player.STATE_BUFFERING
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
        val nowSec = System.currentTimeMillis() / 1000L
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
        zapDebounceJob = viewModelScope.launch {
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
        val ch = _uiState.value.visibleChannels.firstOrNull { it.channelNumber == number }
        if (ch != null) {
            openChannelInSinglePlayer(ch)
        } else {
            showToast(str(R.string.err_channel_number_not_found, number))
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

    fun closeSinglePlayer() {
        val isCasting = _uiState.value.cast.isConnected
        val closingTarget = activeTarget
        val closingPosMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L } ?: 0L
        jellyfinBackgroundResumePosMs = C.TIME_UNSET
        persistActiveNonLiveProgress(includeJellyfin = isCasting)
        cancelPendingJellyfinPlaybackPlan()
        stopActiveJellyfinSessionIfNeeded(
            target = if (!isCasting) closingTarget else null,
            posMs = closingPosMs,
            isPaused = true,
        )
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        watchProgressJob?.cancel()
        watchProgressJob = null
        zapDebounceJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        afrResyncJob?.cancel()
        sustainedPlayJob?.cancel()
        sustainedPlayJob = null
        pausedByBackgroundStop = false
        pausedByAfrResync = false
        backgroundLiveAudioActive = false
        promotedMultiViewSnapshot = null
        MediaPlaybackService.stop(getApplication())
        activeTarget = null
        _subtitleCues.value = emptyList()
        if (!isCasting) {
            _sleepTimerEndsAtMs.value = null
            sleepTimerJob?.cancel()
        }
        savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
        playerPool.releaseSlot(0)
        _uiState.update { cur ->
            val restoreDir = cur.activeSection in setOf(NavSection.TV_GUIDE, NavSection.FAVORITES, NavSection.ALL_CHANNELS)
            val restoreContent = cur.activeSection == NavSection.SPORTS || cur.activeSection == NavSection.VOD_LIBRARY
            cur.copy(
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    aspectMode = cur.singlePlayer.aspectMode,
                ),
                pendingDirectoryFocusRestore = restoreDir,
                returnToDirectoryFocusSeq = if (restoreDir) cur.returnToDirectoryFocusSeq + 1 else cur.returnToDirectoryFocusSeq,
                pendingContentFocusRestore = restoreContent,
                returnToContentFocusSeq = if (restoreContent) cur.returnToContentFocusSeq + 1 else cur.returnToContentFocusSeq,
            )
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
            castController.togglePlayPause()
            return
        }
        if (!isHostForeground) return
        val wasAfrPaused = pausedByAfrResync
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        val player = playerPool.getSlot(0)?.player ?: return
        if (wasAfrPaused || player.isPlaying || player.playWhenReady) {
            errorRecoveryJob?.cancel()
            persistCurrentNonLiveProgress()
            player.pause()
            _uiState.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
        } else {
            resumeSinglePlayerIfPaused()
        }
    }

    fun resumeSinglePlayerIfPaused() {
        if (_uiState.value.cast.isConnected) {
            if (_uiState.value.cast.isPaused) castController.togglePlayPause()
            return
        }
        if (!isHostForeground && !backgroundLiveAudioActive) return
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        val state = _uiState.value
        if (!state.singlePlayer.isSinglePlayerOpen || (state.isInPictureInPictureMode && !canEnterPictureInPicture())) return
        val slot = playerPool.getSlot(0) ?: run {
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
        val player = slot.player
        val hasLease = com.dialbird.app.recording.StreamCapacity.device.owns(slot)
        if (hasLease && slot.portalJob?.isActive == true && slot.currentChannelId == state.singlePlayer.activeChannelId) {
            player.playWhenReady = true
            if (!state.singlePlayer.isLiveStream) startWatchProgressTracker()
            return
        }
        if (!hasLease || player.playerError != null || player.playbackState == Player.STATE_IDLE ||
            player.currentMediaItem?.mediaId != state.singlePlayer.activeChannelId) {
            retryCurrentStream(resumePlayback = true)
            return
        }
        if (player.playWhenReady) return
        if (state.singlePlayer.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) {
                if (!playerPool.jumpToLiveEdge(0)) {
                    retryCurrentStream(resumePlayback = true)
                    return
                }
            }
        } else if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0L)
        }
        player.play()
        if (!state.singlePlayer.isLiveStream) startWatchProgressTracker()
    }

    fun pauseSinglePlayerIfPlaying() {
        if (_uiState.value.cast.isConnected) {
            if (!_uiState.value.cast.isPaused) castController.togglePlayPause()
            return
        }
        errorRecoveryJob?.cancel()
        val wasAfrPaused = pausedByAfrResync
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        val player = playerPool.getSlot(0)?.player ?: return
        if (player.playWhenReady || wasAfrPaused) {
            persistCurrentNonLiveProgress()
            player.pause()
            _uiState.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
        }
    }

    fun seekToSinglePlayer(positionMs: Long) {
        if (_uiState.value.cast.isConnected) {
            castController.seekTo(positionMs)
            return
        }
        val sp = _uiState.value.singlePlayer
        val player = playerPool.getSlot(0)?.player ?: return
        if (sp.isLiveStream) {
            if (_uiState.value.liveTimeshiftSec <= 0) return
            val curPos = player.currentPosition.coerceAtLeast(0L)
            val liveOffset = player.currentLiveOffset
            val liveEdgeMs = when {
                liveOffset != C.TIME_UNSET && liveOffset >= 0L -> curPos + liveOffset
                player.duration != C.TIME_UNSET && player.duration > 0L -> player.duration
                else -> maxOf(player.bufferedPosition, curPos)
            }.coerceAtLeast(0L)
            val maxBackMs = minOf(_uiState.value.liveTimeshiftSec * 1000L, IptvPlayerPool.MAX_LIVE_BACK_BUFFER_MS.toLong())
            val minPos = (liveEdgeMs - maxBackMs).coerceAtLeast(0L)
            val target = positionMs.coerceIn(minPos, liveEdgeMs)
            if ((liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else if (player.isCurrentMediaItemSeekable) {
                player.seekTo(target)
            }
            return
        }
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        val target = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        if (player.isCurrentMediaItemSeekable) {
            player.seekTo(target)
        }
    }

    fun seekRelativeSinglePlayer(deltaMs: Long) {
        if (_uiState.value.cast.isConnected) {
            castController.seekRelative(deltaMs)
            return
        }
        val state = _uiState.value
        val sp = state.singlePlayer
        val player = playerPool.getSlot(0)?.player ?: return
        if (sp.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) return
            if (!player.isCurrentMediaItemSeekable) {
                if (deltaMs > 0L) jumpToLiveEdgeSinglePlayer()
                return
            }
            val curPos = player.currentPosition.coerceAtLeast(0L)
            val liveOffset = player.currentLiveOffset
            val liveEdgeMs = when {
                liveOffset != C.TIME_UNSET && liveOffset >= 0L -> curPos + liveOffset
                player.duration != C.TIME_UNSET && player.duration > 0L -> player.duration
                else -> maxOf(player.bufferedPosition, curPos)
            }.coerceAtLeast(0L)
            val maxBackMs = minOf(state.liveTimeshiftSec * 1000L, IptvPlayerPool.MAX_LIVE_BACK_BUFFER_MS.toLong())
            val minPos = (liveEdgeMs - maxBackMs).coerceAtLeast(0L)
            val target = (curPos + deltaMs).coerceIn(minPos, liveEdgeMs)
            if (deltaMs > 0L && (liveEdgeMs - target) <= 1_500L) {
                jumpToLiveEdgeSinglePlayer()
            } else {
                player.seekTo(target)
            }
            return
        }
        val dur = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (player.currentPosition + deltaMs).coerceIn(0L, dur)
        if (player.isCurrentMediaItemSeekable) {
            player.seekTo(target)
        }
    }

    fun jumpToLiveEdge() {
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        jumpToLiveEdgeSinglePlayer()
    }

    fun shouldContinueBackgroundLiveAudio(): Boolean {
        val st = _uiState.value
        if (st.isTvDevice || !st.bgAudioEnabled || st.cast.isConnectingOrConnected) return false
        if (st.parent.unlocked) return false
        val sp = st.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream || sp.isPaused || sp.errorMessage != null) return false
        if (!canEnterPictureInPicture()) return false
        val slot = playerPool.getSlot(0) ?: return false
        val player = slot.player
        return (player.playWhenReady || pausedByAfrResync) && player.playbackState != Player.STATE_ENDED
    }

    fun toggleBackgroundLiveAudioPause(): Boolean {
        if (!backgroundLiveAudioActive && !isHostForeground) return false
        val player = playerPool.getSlot(0)?.player ?: return false
        return if (player.isPlaying || player.playWhenReady) {
            player.pause()
            _uiState.update { cur -> cur.copy(singlePlayer = cur.singlePlayer.copy(isPaused = true)) }
            false
        } else {
            val st = _uiState.value
            if (st.singlePlayer.isLiveStream && st.liveTimeshiftSec <= 0) {
                if (!playerPool.jumpToLiveEdge(0)) {
                    retryCurrentStream(resumePlayback = true)
                    return true
                }
            }
            player.play()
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
        playerPool.applyLiveSettings(0, currentEngineConfig(_uiState.value.singlePlayer.activeChannelId), next)
        showToast(str(R.string.err_aspect_ratio_set, str(next.labelRes)))
    }

    fun refreshTrackOptions(slotIndex: Int = 0) {
        if (slotIndex != 0) return
        val audio = playerPool.getAvailableTracks(0, C.TRACK_TYPE_AUDIO)
        val subs = playerPool.getAvailableTracks(0, C.TRACK_TYPE_TEXT)
        _uiState.update {
            it.copy(singlePlayer = it.singlePlayer.copy(audioTracks = audio, subtitleTracks = subs))
        }
    }

    fun selectAudioTrack(option: MediaTrackOption) {
        playerPool.selectTrack(0, C.TRACK_TYPE_AUDIO, option)
        refreshTrackOptions(0)
        showToast(str(R.string.err_audio_track_set, option.label))
    }

    fun selectSubtitleTrack(option: MediaTrackOption?) {
        playerPool.selectTrack(0, C.TRACK_TYPE_TEXT, option)
        refreshTrackOptions(0)
        showToast(if (option == null) str(R.string.err_captions_off) else str(R.string.err_captions_track_set, option.label))
    }

    fun switchSinglePlayerDecoder(mode: VideoDecoderMode) {
        val target = activeTarget ?: return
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
        circuitBreaker.resetChannelFailures(playerPool.getSlot(0)?.currentStreamUrl)
        playerPool.resetSlotRetryFlags(0)
        val preferExt = mode == VideoDecoderMode.SOFTWARE
        when (target) {
            is ActivePlaybackTarget.LiveChannel -> startChannelPlayback(
                channel = target.channel,
                preferExtAudio = preferExt,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                playWhenReady = playerPool.getSlot(0)?.player?.playWhenReady ?: true,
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
                initialStartPositionMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it > 0L } ?: C.TIME_UNSET,
                resumePlayback = !_uiState.value.singlePlayer.isPaused,
            )
        }
        showToast(str(R.string.err_video_decoder_set, str(mode.labelRes)))
    }

    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) {
        val target = activeTarget ?: return
        val curOverride = if (forceSoftwareDecoder) VideoDecoderMode.SOFTWARE else _uiState.value.singlePlayer.videoDecoderOverride
        _uiState.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    stallDetected = false,
                    isBuffering = true,
                    videoDecoderOverride = curOverride,
                )
            )
        }
        circuitBreaker.resetChannelFailures(playerPool.getSlot(0)?.currentStreamUrl)
        playerPool.resetSlotRetryFlags(0)
        when (target) {
            is ActivePlaybackTarget.LiveChannel -> startChannelPlayback(
                channel = target.channel,
                preferExtAudio = forceSoftwareDecoder,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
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
                    .takeIf { it != C.TIME_UNSET }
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
                val bgResumePos = jellyfinBackgroundResumePosMs
                jellyfinBackgroundResumePosMs = C.TIME_UNSET
                openJellyfinPlayback(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    forceTranscode = forceSoftwareDecoder || target.usingTranscode,
                    overrideStartPositionMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it > 0L }
                        ?: bgResumePos.takeIf { it > 0L }
                        ?: target.item.resumePositionMs.takeIf { it > 0L }
                        ?: C.TIME_UNSET,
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
            showToast(str(R.string.err_no_backup_feed))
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

    private fun resolveCurrentPlaybackRequest(target: ActivePlaybackTarget?): Pair<ResolvedPlaybackRequest, String>? {
        return when (target) {
            is ActivePlaybackTarget.LiveChannel -> liveRequest(target.channel)?.let { it to target.channel.title }
            is ActivePlaybackTarget.CatchupProgram -> archiveRequest(target.channel, target.program)?.let {
                it to "${target.program.title} (${target.channel.title})"
            }
            is ActivePlaybackTarget.ReplayVod -> replayRequest(target.replay)?.let { it to target.replay.title }
            is ActivePlaybackTarget.IptvVodItem -> iptvVodRequest(target.item, target.episode)?.let {
                val label = target.episode?.let { ep -> "${target.item.title} · S${ep.seasonNumber}E${ep.episodeNumber}" } ?: target.item.title
                it to label
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> buildJellyfinPlaybackRequest(target.plan, target.usingTranscode) to target.item.name
            null -> {
                val state = _uiState.value
                val ch = state.allEnabledChannels.firstOrNull { it.channelId == state.singlePlayer.activeChannelId } ?: return null
                liveRequest(ch)?.let { it to ch.title }
            }
        }
    }

    fun hasAcknowledgedExternalPlayerWarning(): Boolean =
        prefs.getBoolean("external_player_warning_ack", false)

    fun acknowledgeExternalPlayerWarning() {
        if (!com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent)) return
        prefs.edit().putBoolean("external_player_warning_ack", true).apply()
    }

    fun openCurrentStreamInExternalPlayer(context: Context) {
        if (!com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent)) {
            showToast(str(R.string.parental_access_required))
            return
        }
        if (_uiState.value.singlePlayer.errorCode == PlaybackErrorCode.TRANSPORT_BLOCKED) {
            ExternalPlayerLauncher.Result.INSECURE_CREDENTIALS.resolveMessage(getApplication())?.let(::showToast)
            return
        }
        val target = activeTarget
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) { runCatching { resolveCurrentPlaybackRequest(target)?.let { it.first.materialize() to it.second } }.getOrNull() }
            if (!isHostForeground || activeTarget != target) return@launch
            if (resolved == null) {
                if (_uiState.value.singlePlayer.errorMessage == null) showToast(str(R.string.err_external_url_resolve))
                return@launch
            }
            val blocked = withContext(Dispatchers.IO) { ExternalPlayerLauncher.validateDestination(resolved.first) }
            if (!isHostForeground || activeTarget != target) return@launch
            if (blocked != null) {
                blocked.resolveMessage(getApplication())?.let(::showToast)
                return@launch
            }
            if (!com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent)) {
                showToast(str(R.string.parental_access_required))
                return@launch
            }
            val result = ExternalPlayerLauncher.launchExternalPlayer(context, resolved.first, resolved.second, dnsPreValidated = true)
            if (result == ExternalPlayerLauncher.Result.LAUNCHED) pauseSinglePlayerIfPlaying()
            else result.resolveMessage(getApplication())?.let(::showToast)
        }
    }

    fun openChannelInExternalPlayer(context: Context, channel: ChannelEntity) {
        if (!com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent)) {
            showToast(str(R.string.parental_access_required))
            return
        }
        viewModelScope.launch {
            val authoritative = resolveAuthoritativeChannel(channel)
            val hydrated = withContext(Dispatchers.IO) {
                if (authoritative.streamRef.isEmpty()) db.channelDao().getById(authoritative.channelId) ?: authoritative else authoritative
            }
            if (!allowsChannelWithPrefs(hydrated)) return@launch
            val req = withContext(Dispatchers.IO) { runCatching { liveRequest(hydrated)?.materialize() }.getOrNull() }
                ?: return@launch showToast(str(R.string.err_unable_open_channel))
            val blocked = withContext(Dispatchers.IO) { ExternalPlayerLauncher.validateDestination(req) }
            if (blocked != null) {
                blocked.resolveMessage(getApplication())?.let(::showToast)
                return@launch
            }
            if (isHostForeground &&
                com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent) &&
                allowsChannelWithPrefs(hydrated)
            ) {
                ExternalPlayerLauncher.launchExternalPlayer(context, req, hydrated.title, dnsPreValidated = true)
                    .resolveMessage(getApplication())
                    ?.let(::showToast)
            }
        }
    }

    fun setSleepTimerMinutes(minutes: Int?) {
        sleepTimerJob?.cancel()
        if (minutes == null || minutes <= 0) {
            _sleepTimerEndsAtMs.value = null
            showToast(str(R.string.err_sleep_timer_cleared))
            return
        }
        val durationMs = minutes * 60_000L
        val endsAtMs = SystemClock.elapsedRealtime() + durationMs
        _sleepTimerEndsAtMs.value = endsAtMs
        showToast(str(R.string.err_sleep_timer_set, minutes))
        sleepTimerJob = viewModelScope.launch {
            delay(durationMs)
            val cur = _uiState.value
            if (!cur.singlePlayer.isSinglePlayerOpen && !cur.cast.isConnected) {
                _sleepTimerEndsAtMs.value = null
                return@launch
            }
            _sleepTimerEndsAtMs.value = null
            showToast(str(R.string.err_sleep_timer_finished))
            if (cur.cast.isConnected) {
                disconnectCast()
            } else {
                closeSinglePlayer()
            }
        }
    }

    // ==================== GOOGLE CHROMECAST (HANDHELD MOBILE / TABLET ONLY) ====================

    private fun castAccountForTarget(target: ActivePlaybackTarget?): String? {
        val sourceId = when (target) {
            is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId
            is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId
            is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId
            is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId
            is ActivePlaybackTarget.JellyfinItemTarget -> return "jellyfin"
            null -> return null
        }
        return _uiState.value.quotaFor(sourceId).account
    }

    private fun persistActiveNonLiveProgress(includeJellyfin: Boolean = true) {
        if (activeCastTarget != null) {
            persistCastNonLiveProgress(includeJellyfin = includeJellyfin)
        } else {
            persistCurrentNonLiveProgress(includeJellyfin = includeJellyfin)
        }
    }

    private fun buildCastTargetRef(target: ActivePlaybackTarget): com.dialbird.app.cast.CastTargetRef = when (target) {
        is ActivePlaybackTarget.LiveChannel -> com.dialbird.app.cast.CastTargetRef(
            type = "live",
            channelId = target.channel.channelId,
            sourceId = target.channel.sourceId,
            gameId = target.gameId,
            originTeamKey = target.originTeamKey,
        )
        is ActivePlaybackTarget.CatchupProgram -> com.dialbird.app.cast.CastTargetRef(
            type = "catchup",
            channelId = target.channel.channelId,
            sourceId = target.channel.sourceId,
            programStartEpochSec = target.program.providerStartEpochSec(),
            gameId = target.gameId,
            originTeamKey = target.originTeamKey,
        )
        is ActivePlaybackTarget.ReplayVod -> com.dialbird.app.cast.CastTargetRef(
            type = "replay",
            sourceId = target.replay.sourceId,
            replayId = target.replay.replayId,
            gameId = target.gameId,
            originTeamKey = target.originTeamKey,
        )
        is ActivePlaybackTarget.IptvVodItem -> com.dialbird.app.cast.CastTargetRef(
            type = "vod",
            sourceId = target.item.sourceId,
            vodItemId = target.item.id,
            vodEpisodeId = target.episode?.id.orEmpty(),
        )
        is ActivePlaybackTarget.JellyfinItemTarget -> com.dialbird.app.cast.CastTargetRef(
            type = "jellyfin",
            sourceId = "jellyfin",
            vodItemId = target.item.id,
        )
    }

    private fun persistActiveCastRef(ref: com.dialbird.app.cast.CastTargetRef?) {
        val editor = prefs.edit()
        if (ref == null) {
            editor.remove(KEY_LAST_CAST_REF_JSON).remove(KEY_LAST_CAST_SESSION_ID)
        } else {
            val encoded = runCatching { prefJson.encodeToString(ref) }.getOrNull()
            val sid = castController.currentSessionId().orEmpty()
            if (encoded != null) {
                editor.putString(KEY_LAST_CAST_REF_JSON, encoded)
                editor.putString(KEY_LAST_CAST_SESSION_ID, sid)
            }
        }
        editor.apply()
    }

    private fun loadPersistedCastRefForSession(sessionId: String?): com.dialbird.app.cast.CastTargetRef? {
        if (sessionId.isNullOrBlank()) return null
        val savedSid = prefs.getString(KEY_LAST_CAST_SESSION_ID, null) ?: return null
        if (savedSid != sessionId) return null
        val raw = prefs.getString(KEY_LAST_CAST_REF_JSON, null) ?: return null
        return runCatching { prefJson.decodeFromString<com.dialbird.app.cast.CastTargetRef>(raw) }.getOrNull()
    }

    private fun resolveCastTargetFromRef(ref: com.dialbird.app.cast.CastTargetRef): ActivePlaybackTarget? {
        val st = _uiState.value
        val byId = rawEnabledChannelsById.ifEmpty {
            enabledChannelsById.ifEmpty { st.allEnabledChannels.associateBy { it.channelId } }
        }
        return when (ref.type) {
            "live" -> {
                val ch = byId[ref.channelId] ?: return null
                ActivePlaybackTarget.LiveChannel(
                    channel = ch,
                    feedOptions = emptyList(),
                    activeFeedIdx = 0,
                    gameId = ref.gameId,
                    originTeamKey = ref.originTeamKey,
                )
            }
            "catchup" -> {
                val ch = byId[ref.channelId] ?: return null
                val startSec = ref.programStartEpochSec.takeIf { it > 0L } ?: return null
                val title = st.cast.activeTitle.ifBlank { ch.title }
                ActivePlaybackTarget.CatchupProgram(
                    channel = ch,
                    program = EpgProgramEntity(
                        sourceId = ch.sourceId,
                        tvgIdLower = ch.tvgIdLower,
                        startEpochSec = startSec,
                        endEpochSec = startSec + 3600L,
                        title = title,
                        subtitle = "",
                        description = "",
                    ),
                    gameId = ref.gameId,
                    originTeamKey = ref.originTeamKey,
                )
            }
            "replay" -> {
                val rep = rawReplays.firstOrNull { it.replayId == ref.replayId }
                    ?: st.sportsReplays.firstOrNull { it.replayId == ref.replayId }
                    ?: return null
                ActivePlaybackTarget.ReplayVod(
                    replay = rep,
                    gameId = ref.gameId,
                    originTeamKey = ref.originTeamKey,
                )
            }
            "vod" -> {
                if (!st.iptvVodEnabled || ref.vodItemId.isBlank() || ref.sourceId.isBlank()) return null
                if (st.sources.none { it.id == ref.sourceId && it.enabled }) return null
                val targetId = ref.vodEpisodeId.ifBlank { ref.vodItemId }
                val matched = findResidentIptvVodMatch(st, targetId) ?: findResidentIptvVodMatch(st, ref.vodItemId)
                if (matched != null) {
                    ActivePlaybackTarget.IptvVodItem(item = matched.first, episode = matched.second)
                } else {
                    val carrierItem = VodCatalogItem(
                        id = ref.vodItemId,
                        sourceId = ref.sourceId,
                        kind = if (ref.vodEpisodeId.isNotBlank()) VodKind.SERIES else VodKind.MOVIE,
                        title = st.cast.activeTitle.ifBlank { ref.vodItemId },
                        categoryId = "",
                        categoryName = "",
                    )
                    val carrierEp = ref.vodEpisodeId.takeIf { it.isNotBlank() }?.let { epId ->
                        VodEpisodeItem(
                            id = epId,
                            seasonNumber = 0,
                            episodeNumber = 0,
                            title = st.cast.activeTitle,
                        )
                    }
                    ActivePlaybackTarget.IptvVodItem(item = carrierItem, episode = carrierEp)
                }
            }
            "jellyfin" -> {
                if (!st.jellyfin.isConfigured || ref.vodItemId.isBlank()) return null
                val jf = st.jellyfin
                val matched = listOf(jf.resumeItems, jf.nextUpItems, jf.latestItems, jf.browseItems, jf.detailEpisodes)
                    .asSequence()
                    .flatten()
                    .firstOrNull { it.id == ref.vodItemId }
                    ?: jf.selectedDetailItem?.takeIf { it.id == ref.vodItemId }
                    ?: JellyfinItem(
                        id = ref.vodItemId,
                        name = st.cast.activeTitle.ifBlank { ref.vodItemId },
                        type = "Movie",
                    )
                ActivePlaybackTarget.JellyfinItemTarget(
                    item = matched,
                    plan = JellyfinPlaybackPlan(
                        itemId = matched.id,
                        mediaSourceId = "",
                        playSessionId = "",
                        directPlayUrl = "",
                    ),
                )
            }
            else -> null
        }
    }

    private fun rehydrateResumedCastSession(explicitRef: com.dialbird.app.cast.CastTargetRef? = null) {
        if (!castController.state.value.isConnected) return
        val st = _uiState.value
        if (castController.isRemoteMediaIdle()) {
            com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
            activeCastTarget = null
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            return
        }
        val remoteHash = castController.currentRemoteContentHash().orEmpty()
        val directRef = (explicitRef ?: castController.currentRemoteTargetRef())?.takeIf { candidate ->
            candidate.contentHash.isEmpty() || remoteHash.isEmpty() || candidate.contentHash == remoteHash
        }
        val fallbackRef = if (directRef == null && remoteHash.isNotEmpty()) {
            loadPersistedCastRefForSession(castController.currentSessionId())?.takeIf { saved ->
                saved.contentHash.isNotEmpty() && saved.contentHash == remoteHash
            }
        } else {
            null
        }
        val ref = directRef ?: fallbackRef
        if (ref == null) {
            // Receiver is playing unverified/external media: clear any stale Dialbird ref & capacity lease,
            // and fail closed under parental controls.
            com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
            activeCastTarget = null
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            if (st.parent.restricted) {
                disconnectCast()
            }
            return
        }
        if (st.parent.restricted && ref.type in setOf("replay", "vod", "jellyfin") && st.parent.lockReplays) {
            disconnectCast()
            return
        }
        val resolved = resolveCastTargetFromRef(ref)
        if (resolved == null) {
            if (st.parent.restricted && st.hasLoadedCatalog) {
                disconnectCast()
                return
            }
            // Catalog or replays may still be hydrating after process restart; defer and enforce once loaded.
            pendingResumedCastRef = ref
            return
        }
        pendingResumedCastRef = null
        if (!isTargetAllowedByRules(resolved, st.parent)) {
            disconnectCast()
            return
        }
        val sourceId = when (resolved) {
            is ActivePlaybackTarget.LiveChannel -> resolved.channel.sourceId
            is ActivePlaybackTarget.CatchupProgram -> resolved.channel.sourceId
            is ActivePlaybackTarget.ReplayVod -> resolved.replay.sourceId
            is ActivePlaybackTarget.IptvVodItem -> resolved.item.sourceId
            is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
        }
        val quota = st.quotaFor(sourceId)
        val acquired = com.dialbird.app.recording.StreamCapacity.device.watch(
            owner = castCapacityOwner,
            quota = quota,
            isAudible = { true },
        ) {
            stopCastingForPreemption()
        }
        if (!acquired) {
            stopCastingForPreemption()
            return
        }
        activeCastTarget = resolved
        persistActiveCastRef(ref)
        if (st.singlePlayer.isSinglePlayerOpen) {
            commitCastSinglePlayerState(resolved, recordRecents = false)
        }
    }

    private fun rehydratePendingCastTargetIfNeeded() {
        val pending = pendingResumedCastRef ?: return
        if (!castController.state.value.isConnected) {
            pendingResumedCastRef = null
            return
        }
        rehydrateResumedCastSession(pending)
    }

    private fun wireCastControllerIfNeeded() {
        if (castControllerWired) return
        castControllerWired = true
        viewModelScope.launch {
            castController.state.collect { castState ->
                com.dialbird.app.data.sync.PlaybackActivityGate.setCastPlaybackActive(castState.isConnectingOrConnected)
                _uiState.update { it.copy(cast = castState) }
            }
        }
        castController.onRemoteMediaHydrated = { ref ->
            if (activeCastTarget == null && castController.state.value.isConnected) {
                rehydrateResumedCastSession(ref)
            }
        }
        castController.onSessionConnected = { deviceName, isResume ->
            stopGuidePreview()
            releaseMultiViewPlayers()
            // Sync _uiState.cast immediately before downstream guards check cast.isConnected.
            _uiState.update { it.copy(cast = castController.state.value) }
            if (isResume && castController.hasActiveRemoteMedia()) {
                // Wi-Fi blip or process reconnect: receiver has live media status, verify identity before rehydrating.
                pendingCastTarget = null
                pendingCastStartPosMs = 0L
                rehydrateResumedCastSession()
            } else if (isResume &&
                castController.isAwaitingResumeHydration() &&
                loadPersistedCastRefForSession(castController.currentSessionId()) != null
            ) {
                // Wait for receiver media status callback (onRemoteMediaHydrated) to corroborate content identity.
                pendingCastTarget = null
                pendingCastStartPosMs = 0L
            } else if (!hasAcknowledgedCastWarning() &&
                !com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent)
            ) {
                if (isResume) {
                    persistActiveCastRef(null)
                }
                cancelCastCredentialWarning()
                showToast(str(R.string.parental_access_required))
            } else {
                if (isResume) {
                    persistActiveCastRef(null)
                }
                val currentLocal = activeTarget
                val pending = pendingCastTarget
                val pendingStart = pendingCastStartPosMs
                pendingCastTarget = null
                pendingCastStartPosMs = 0L
                when {
                    pending != null -> {
                        requestCastForTarget(pending, startPositionMs = pendingStart)
                    }
                    currentLocal != null && _uiState.value.singlePlayer.isSinglePlayerOpen -> {
                        val posMs = if (currentLocal is ActivePlaybackTarget.LiveChannel) 0L
                        else playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it > 0L } ?: 0L
                        requestCastForTarget(currentLocal, startPositionMs = posMs)
                    }
                    deviceName.isNotBlank() -> {
                        showToast(str(R.string.cast_connected_toast, deviceName))
                    }
                }
            }
        }
        castController.onSessionDisconnected = { lastPosMs, lastDurMs ->
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            persistCastNonLiveProgress(overridePosMs = lastPosMs, overrideDurMs = lastDurMs, includeJellyfin = false)
            stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = lastPosMs.takeIf { it > 0L }, isPaused = true)
            castLoadJob?.cancel()
            castLoadJob = null
            castToLocalHandoffJob?.cancel()
            castToLocalHandoffJob = null
            com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
            if (prevTarget != null) {
                ViewerTransport.remoteCastClosed(prevAccount)
            }
            activeCastTarget = null
            pendingCastTarget = null
            pendingCastStartPosMs = 0L
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            _sleepTimerEndsAtMs.value = null
            sleepTimerJob?.cancel()
            _uiState.update { it.copy(cast = castController.state.value, showCastCredentialWarning = false) }
            if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
                if (prevTarget == null && playerPool.getSlot(0) != null) {
                    resumeSinglePlayerIfPaused()
                } else if (!playerPool.hasActivePlayback()) {
                    closeSinglePlayer()
                }
            }
        }
        castController.onMediaError = { reason ->
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
            if (prevTarget != null) {
                persistCastNonLiveProgress(includeJellyfin = false)
                stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = castPosMs, isPaused = true)
                com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
                ViewerTransport.remoteCastClosed(prevAccount)
                activeCastTarget = null
            }
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            val msg = when (reason) {
                CastErrorReason.NETWORK_UNREACHABLE -> str(R.string.cast_err_network)
                CastErrorReason.UNSUPPORTED_FORMAT_OR_HEADERS -> str(R.string.cast_err_format_or_headers)
                CastErrorReason.SESSION_START_FAILED -> str(R.string.cast_err_session_failed)
                CastErrorReason.LOAD_FAILED, CastErrorReason.NONE -> str(R.string.cast_err_load_failed)
            }
            showToast(msg)
        }
        castController.onMediaCanceled = { lastPosMs, lastDurMs ->
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            if (prevTarget != null) {
                persistCastNonLiveProgress(overridePosMs = lastPosMs, overrideDurMs = lastDurMs, includeJellyfin = false)
                stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = lastPosMs.takeIf { it > 0L }, isPaused = true)
                com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
                ViewerTransport.remoteCastClosed(prevAccount)
                activeCastTarget = null
            }
            pendingResumedCastRef = null
            persistActiveCastRef(null)
        }
        castController.onMediaEnded = {
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            val castProg = castController.progress.value
            val endPosMs = castProg.durationMs.takeIf { it > 0L }
                ?: castProg.positionMs.takeIf { it > 0L }
            persistCastNonLiveProgress(markCompleted = true, includeJellyfin = false)
            stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = endPosMs, isPaused = true)
            com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
            if (prevTarget != null) {
                ViewerTransport.remoteCastClosed(prevAccount)
            }
            activeCastTarget = null
            pendingResumedCastRef = null
            persistActiveCastRef(null)
        }
    }

    fun hasAcknowledgedCastWarning(): Boolean =
        prefs.getBoolean("cast_credential_warning_ack", false)

    fun acknowledgeCastWarning() {
        prefs.edit().putBoolean("cast_credential_warning_ack", true).apply()
    }

    fun showCastPicker(activity: FragmentActivity, isDarkPalette: Boolean) {
        val st = _uiState.value
        if (st.isTvDevice || !st.cast.isSupported) return
        if (!st.cast.isConnected && !hasAcknowledgedCastWarning() &&
            !com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(st.parent)
        ) {
            showToast(str(R.string.parental_access_required))
            return
        }
        castController.showRoutePicker(activity, isDarkPalette)
    }

    fun handleCastVolumeKeyEvent(event: KeyEvent): Boolean {
        if (_uiState.value.isTvDevice || !_uiState.value.cast.isConnected) return false
        return castController.handleVolumeKeyEvent(event)
    }

    fun requestCastChannel(channel: ChannelEntity, activity: FragmentActivity, isDarkPalette: Boolean) {
        val st = _uiState.value
        if (st.isTvDevice || !st.cast.isSupported) return
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(rawChannel, st.parent, st.channelPrefs) ||
            !allowsChannelWithPrefs(channel, st.parent, st.channelPrefs)
        ) {
            selectSection(NavSection.SETTINGS)
            return
        }
        if (!st.cast.isConnected && !hasAcknowledgedCastWarning() &&
            !com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(st.parent)
        ) {
            showToast(str(R.string.parental_access_required))
            return
        }
        if (st.cast.isConnected) {
            openChannelInSinglePlayer(rawChannel)
        } else {
            pendingCastTarget = ActivePlaybackTarget.LiveChannel(rawChannel, emptyList(), 0, null, null)
            pendingCastStartPosMs = 0L
            castController.showRoutePicker(activity, isDarkPalette)
        }
    }

    fun confirmCastCredentialWarning() {
        if (!isHostForeground) return
        if (!com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent)) {
            cancelCastCredentialWarning()
            showToast(str(R.string.parental_access_required))
            return
        }
        val target = pendingCastTarget
        val startPos = pendingCastStartPosMs
        if (target != null && !isTargetAllowedByRules(target, _uiState.value.parent)) {
            cancelCastCredentialWarning()
            selectSection(NavSection.SETTINGS)
            return
        }
        acknowledgeCastWarning()
        pendingCastTarget = null
        pendingCastStartPosMs = 0L
        _uiState.update { it.copy(showCastCredentialWarning = false) }
        if (target != null && castController.state.value.isConnected) {
            executeCastTarget(target, startPos)
        }
    }

    fun cancelCastCredentialWarning() {
        pendingCastTarget = null
        pendingCastStartPosMs = 0L
        _uiState.update { it.copy(showCastCredentialWarning = false) }
        if (activeCastTarget == null && castController.state.value.isConnectingOrConnected) {
            castController.disconnect(stopCasting = false, notifyDisconnected = false)
            _uiState.update { it.copy(cast = castController.state.value) }
            if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
                if (playerPool.getSlot(0) != null) {
                    resumeSinglePlayerIfPaused()
                } else {
                    closeSinglePlayer()
                }
            }
        }
    }

    fun toggleCastPlayPause() {
        if (_uiState.value.cast.isConnected) castController.togglePlayPause()
    }

    fun seekCastRelative(deltaMs: Long) {
        if (_uiState.value.cast.isConnected) castController.seekRelative(deltaMs)
    }

    fun seekCastTo(positionMs: Long) {
        if (_uiState.value.cast.isConnected) castController.seekTo(positionMs)
    }

    fun adjustCastVolume(delta: Double) {
        if (_uiState.value.cast.isConnected) castController.adjustVolume(delta)
    }

    fun setCastVolume(volume: Double) {
        if (_uiState.value.cast.isConnected) castController.setVolume(volume)
    }

    fun toggleCastMute() {
        if (_uiState.value.cast.isConnected) castController.toggleMute()
    }

    fun openCastRemotePlayer() {
        val st = _uiState.value
        if (st.isTvDevice || !st.cast.isConnected) return
        if (st.singlePlayer.isSinglePlayerOpen) return
        val target = activeCastTarget
        if (target != null) {
            commitCastSinglePlayerState(target, recordRecents = false)
        } else {
            _uiState.update { cur ->
                cur.copy(
                    singlePlayer = ActivePlaybackState(
                        isSinglePlayerOpen = true,
                        title = cur.cast.activeTitle,
                        subtitle = cur.cast.activeSubtitle,
                        isLiveStream = cur.cast.isLive,
                        isBuffering = false,
                        aspectMode = cur.singlePlayer.aspectMode,
                    ),
                )
            }
        }
        updateScoreAlertPolling()
    }

    private fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean) {
        val st = _uiState.value
        activeTarget = target
        _subtitleCues.value = emptyList()
        when (target) {
            is ActivePlaybackTarget.LiveChannel -> {
                val ch = target.channel
                val prevId = st.singlePlayer.activeChannelId.takeIf { it.isNotBlank() && it != ch.channelId }
                    ?: st.lastChannelId?.takeIf { it != ch.channelId }
                if (prevId != null) previousPlayedChannelId = prevId
                if (recordRecents) {
                    prefs.edit().putString("last_channel_id", ch.channelId).apply()
                    viewModelScope.launch(Dispatchers.IO) {
                        db.recentChannelDao().upsert(RecentChannelEntity(ch.channelId, System.currentTimeMillis() / 1000L))
                    }
                }
                val nowSec = System.currentTimeMillis() / 1000L
                val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(
                    st.epgByChannelId[ch.channelId].orEmpty(),
                    nowSec,
                )
                val displayTitle = resolveDisplayChannelTitle(ch, st)
                val canStartOver = ch.hasCatchup && nowProg != null &&
                    StreamUrlResolver.isCatchupAvailable(ch, nowProg, nowSec) &&
                    !(st.parent.restricted && st.parent.lockReplays)
                // Do not persist KEY_PLAYER_CHANNEL_ID while casting so cold restart does not launch a duplicate local player over live Cast.
                savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
                _uiState.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        lastChannelId = ch.channelId,
                        lastReturnedChannelId = ch.channelId,
                        lastReturnedGameId = target.gameId,
                        lastReturnedTeamKey = target.originTeamKey,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = displayTitle,
                            subtitle = nowProg?.title.orEmpty(),
                            activeChannelId = ch.channelId,
                            activeSourceId = ch.sourceId,
                            isLiveStream = true,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            canStartOverCurrentProgram = canStartOver,
                            feedOptions = target.feedOptions,
                            activeFeedIndex = target.activeFeedIdx,
                            gameId = target.gameId,
                            aspectMode = cur.singlePlayer.aspectMode,
                            currentProgramTitle = nowProg?.title.orEmpty(),
                            currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                            currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                            nextProgramTitle = nextProg?.title.orEmpty(),
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val displayTitle = resolveDisplayChannelTitle(target.channel, st)
                savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
                _uiState.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        lastReturnedChannelId = target.channel.channelId,
                        lastReturnedGameId = target.gameId,
                        lastReturnedTeamKey = target.originTeamKey,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = target.program.title,
                            subtitle = str(R.string.player_catchup_subtitle, displayTitle),
                            activeChannelId = target.channel.channelId,
                            activeSourceId = target.channel.sourceId,
                            isLiveStream = false,
                            isCatchupPlayback = true,
                            isReplayPlayback = false,
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                            currentProgramTitle = target.program.title,
                            currentProgramStartSec = target.program.startEpochSec,
                            currentProgramEndSec = target.program.endEpochSec,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.ReplayVod -> {
                savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
                _uiState.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        lastReturnedGameId = target.gameId,
                        lastReturnedTeamKey = target.originTeamKey,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = target.replay.title,
                            subtitle = str(R.string.player_replay_subtitle, target.replay.categoryName),
                            activeChannelId = target.replay.replayId,
                            activeSourceId = target.replay.sourceId,
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = true,
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
                val title = target.episode?.let { "${target.item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: target.item.title
                val subtitle = target.episode?.title?.takeIf { it != target.item.title } ?: target.item.categoryName
                _uiState.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = title,
                            subtitle = subtitle,
                            activeChannelId = target.episode?.id ?: target.item.id,
                            activeSourceId = target.item.sourceId,
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isIptvVodPlayback = true,
                            hasNextEpisode = target.nextEpisode != null,
                            nextEpisodeTitle = target.nextEpisode?.let { "S${it.seasonNumber}E${it.episodeNumber} · ${it.title}" }.orEmpty(),
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
                val epPrefix = if (target.item.seasonNumber != null && target.item.episodeNumber != null) {
                    "S${target.item.seasonNumber}E${target.item.episodeNumber} · "
                } else ""
                _uiState.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = if (target.item.seriesName.isNotBlank()) "${target.item.seriesName}: $epPrefix${target.item.name}" else target.item.name,
                            subtitle = cur.jellyfin.serverName.ifBlank { str(R.string.jellyfin_label) },
                            activeChannelId = target.item.id,
                            activeSourceId = "jellyfin",
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isJellyfinPlayback = true,
                            isJellyfinTranscoding = target.usingTranscode,
                            hasNextEpisode = target.nextEpisode != null,
                            nextEpisodeTitle = target.nextEpisode?.name.orEmpty(),
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                        ),
                    )
                }
            }
        }
        updateScoreAlertPolling()
    }

    fun playCastTargetLocally() {
        val prevCastTarget = activeCastTarget
        val target = prevCastTarget ?: activeTarget
        val resumePosMs = castController.progress.value.positionMs
        val durMs = castController.progress.value.durationMs
        val prevAccount = castAccountForTarget(prevCastTarget)
        val hadActiveCast = prevCastTarget != null
        persistCastNonLiveProgress(overridePosMs = resumePosMs, overrideDurMs = durMs, includeJellyfin = false)
        if (prevCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            stopActiveJellyfinSessionIfNeeded(
                target = prevCastTarget,
                posMs = resumePosMs.takeIf { it > 0L },
                isPaused = true,
            )
        }
        castLoadJob?.cancel()
        castLoadJob = null
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        activeCastTarget = null
        pendingResumedCastRef = null
        persistActiveCastRef(null)
        com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
        castController.stopRemoteMedia()
        castController.disconnect(stopCasting = true, notifyDisconnected = false)
        _uiState.update { cur ->
            cur.copy(
                cast = castController.state.value,
                singlePlayer = if (target != null && cur.singlePlayer.isSinglePlayerOpen) {
                    cur.singlePlayer.copy(isBuffering = true)
                } else {
                    cur.singlePlayer
                },
            )
        }
        if (hadActiveCast) {
            ViewerTransport.remoteCastClosed(prevAccount)
        }

        if (target == null) {
            closeSinglePlayer()
            return
        }
        val safeOverrideStartMs = if (resumePosMs > 0L && (durMs <= 0L || resumePosMs < (durMs - 5_000L).coerceAtLeast(1L))) {
            resumePosMs
        } else {
            C.TIME_UNSET
        }
        castToLocalHandoffJob = viewModelScope.launch {
            val sourceId = when (target) {
                is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId
                is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId
                is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId
                is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId
                is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
            }
            val quota = if (sourceId == "jellyfin") ProviderQuota("jellyfin", ProviderQuota.DEVICE_LIMIT) else _uiState.value.quotaFor(sourceId)
            val handedOff = ViewerTransport.awaitHandoff(quota.account)
            if (!handedOff) {
                showToast(str(R.string.err_prev_stream_closing))
                if (_uiState.value.singlePlayer.isSinglePlayerOpen && !playerPool.hasActivePlayback()) {
                    closeSinglePlayer()
                }
                return@launch
            }
            if (!isHostForeground || !_uiState.value.singlePlayer.isSinglePlayerOpen || castController.state.value.isConnected) {
                return@launch
            }
            if (!isTargetAllowedByRules(target, _uiState.value.parent)) {
                closeSinglePlayer()
                selectSection(NavSection.SETTINGS)
                return@launch
            }
            when (target) {
                is ActivePlaybackTarget.LiveChannel -> openChannelInSinglePlayer(
                    channel = target.channel,
                    feedOptions = target.feedOptions,
                    activeFeedIdx = target.activeFeedIdx,
                    gameId = target.gameId,
                    originTeamKey = target.originTeamKey,
                )
                is ActivePlaybackTarget.CatchupProgram -> openCatchupProgram(
                    channel = target.channel,
                    program = target.program,
                    gameId = target.gameId,
                    originTeamKey = target.originTeamKey,
                    startOver = false,
                    overrideStartPositionMs = safeOverrideStartMs,
                )
                is ActivePlaybackTarget.ReplayVod -> openSportsReplay(
                    replay = target.replay,
                    gameId = target.gameId,
                    originTeamKey = target.originTeamKey,
                    startOver = false,
                    overrideStartPositionMs = safeOverrideStartMs,
                )
                is ActivePlaybackTarget.IptvVodItem -> {
                    val hasPlayableRef = (target.episode?.streamRef?.isNotBlank() == true) ||
                        (target.episode?.stalkerCmd?.isNotBlank() == true) ||
                        target.item.streamRef.isNotBlank() ||
                        target.item.stalkerCmd.isNotBlank()
                    if (hasPlayableRef) {
                        openIptvVodPlayback(
                            item = target.item,
                            episode = target.episode,
                            nextEpisode = target.nextEpisode,
                            episodeQueue = target.episodeQueue,
                            startOver = false,
                            overrideStartPositionMs = safeOverrideStartMs,
                        )
                    } else {
                        selectSection(NavSection.VOD_LIBRARY)
                    }
                }
                is ActivePlaybackTarget.JellyfinItemTarget -> openJellyfinPlayback(
                    item = target.item,
                    nextEpisode = target.nextEpisode,
                    episodeQueue = target.episodeQueue,
                    startOver = false,
                    overrideStartPositionMs = safeOverrideStartMs,
                )
            }
        }
    }

    fun disconnectCast() {
        val prevTarget = activeCastTarget
        val prevAccount = castAccountForTarget(prevTarget)
        val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
        persistCastNonLiveProgress(includeJellyfin = false)
        stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = castPosMs, isPaused = true)
        castLoadJob?.cancel()
        castLoadJob = null
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        activeCastTarget = null
        pendingCastTarget = null
        pendingCastStartPosMs = 0L
        pendingResumedCastRef = null
        persistActiveCastRef(null)
        com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
        if (prevTarget != null) {
            ViewerTransport.remoteCastClosed(prevAccount)
        }
        castController.disconnect(stopCasting = true, notifyDisconnected = false)
        _uiState.update { it.copy(cast = castController.state.value, showCastCredentialWarning = false) }
        _sleepTimerEndsAtMs.value = null
        sleepTimerJob?.cancel()
        if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
            if (prevTarget == null && playerPool.getSlot(0) != null) {
                resumeSinglePlayerIfPaused()
            } else if (!playerPool.hasActivePlayback()) {
                closeSinglePlayer()
            }
        }
    }

    private fun stopCastingForPreemption() {
        val prevTarget = activeCastTarget
        val prevAccount = castAccountForTarget(prevTarget)
        val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
        persistCastNonLiveProgress(includeJellyfin = false)
        stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = castPosMs, isPaused = true)
        castLoadJob?.cancel()
        castLoadJob = null
        activeCastTarget = null
        pendingResumedCastRef = null
        persistActiveCastRef(null)
        com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
        castController.stopRemoteMedia()
        if (prevTarget != null) {
            ViewerTransport.remoteCastClosed(prevAccount)
        }
        showToast(str(R.string.cast_paused_for_recording))
    }

    private fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean {
        val chPrefs = _uiState.value.channelPrefs
        return when (target) {
            is ActivePlaybackTarget.LiveChannel -> allowsChannelWithPrefs(target.channel, rules, chPrefs)
            is ActivePlaybackTarget.CatchupProgram -> allowsChannelWithPrefs(target.channel, rules, chPrefs) && !(rules.restricted && rules.lockReplays)
            is ActivePlaybackTarget.ReplayVod -> !(rules.restricted && rules.lockReplays)
            is ActivePlaybackTarget.IptvVodItem -> !(rules.restricted && rules.lockReplays) &&
                com.dialbird.app.data.config.ParentalGate.allowsVodCategory(target.item.categoryName, rules)
            is ActivePlaybackTarget.JellyfinItemTarget -> !(rules.restricted && rules.lockReplays) &&
                com.dialbird.app.data.config.ParentalGate.allowsVodCategory(target.item.libraryViewName, rules)
            null -> !rules.restricted
        }
    }

    private fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long = 0L) {
        val st = _uiState.value
        if (st.isTvDevice || !castController.state.value.isConnected) return
        if (!isTargetAllowedByRules(target, st.parent)) {
            selectSection(NavSection.SETTINGS)
            return
        }
        if (!hasAcknowledgedCastWarning()) {
            if (!com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(st.parent)) {
                cancelCastCredentialWarning()
                showToast(str(R.string.parental_access_required))
                return
            }
            playerPool.getSlot(0)?.player?.pause()
            pendingCastTarget = target
            pendingCastStartPosMs = startPositionMs
            _uiState.update { it.copy(showCastCredentialWarning = true) }
            return
        }
        executeCastTarget(target, startPositionMs)
    }

    private fun rollbackInitialCastHandoffIfNeeded() {
        if (activeCastTarget == null && playerPool.getSlot(0) != null && _uiState.value.singlePlayer.isSinglePlayerOpen) {
            castController.disconnect(stopCasting = false, notifyDisconnected = false)
            _uiState.update { it.copy(cast = castController.state.value) }
            resumeSinglePlayerIfPaused()
        }
    }

    private fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long = 0L) {
        val st = _uiState.value
        if (st.isTvDevice || !castController.state.value.isConnected) return
        if (!isTargetAllowedByRules(target, st.parent)) return

        // Pause intact local playback during initial Local->Cast resolution so audio never bleeds
        // behind CastRemotePlayerOverlay while materialize()/planning runs.
        if (activeCastTarget == null) {
            playerPool.getSlot(0)?.player?.takeIf { it.isPlaying || it.playWhenReady }?.pause()
        }

        castLoadJob?.cancel()
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        castLoadJob = viewModelScope.launch {
            // 1. Hydrate blank streamRef from Room for BOTH LiveChannel and CatchupProgram before planning.
            val resolvedTarget = when (target) {
                is ActivePlaybackTarget.LiveChannel -> {
                    val authoritative = resolveAuthoritativeChannel(target.channel)
                    if (authoritative.streamRef.isEmpty()) {
                        val hydrated = withContext(Dispatchers.IO) { db.channelDao().getById(authoritative.channelId) }
                        if (hydrated == null) {
                            showToast(str(R.string.err_channel_unavailable_refresh))
                            rollbackInitialCastHandoffIfNeeded()
                            return@launch
                        }
                        target.copy(channel = hydrated)
                    } else target.copy(channel = authoritative)
                }
                is ActivePlaybackTarget.CatchupProgram -> {
                    val authoritative = resolveAuthoritativeChannel(target.channel)
                    if (authoritative.streamRef.isEmpty()) {
                        val hydrated = withContext(Dispatchers.IO) { db.channelDao().getById(authoritative.channelId) }
                        if (hydrated == null) {
                            showToast(str(R.string.err_archive_unavailable))
                            rollbackInitialCastHandoffIfNeeded()
                            return@launch
                        }
                        target.copy(channel = hydrated)
                    } else target.copy(channel = authoritative)
                }
                is ActivePlaybackTarget.ReplayVod -> target
                is ActivePlaybackTarget.IptvVodItem -> target
                is ActivePlaybackTarget.JellyfinItemTarget -> target
            }
            if (!castController.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, _uiState.value.parent)) {
                return@launch
            }

            val sourceId = when (resolvedTarget) {
                is ActivePlaybackTarget.LiveChannel -> resolvedTarget.channel.sourceId
                is ActivePlaybackTarget.CatchupProgram -> resolvedTarget.channel.sourceId
                is ActivePlaybackTarget.ReplayVod -> resolvedTarget.replay.sourceId
                is ActivePlaybackTarget.IptvVodItem -> resolvedTarget.item.sourceId
                is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
            }
            val sourceEntity = _uiState.value.sources.firstOrNull { it.id == sourceId }
            val sourceType = sourceEntity?.let { SourceType.fromString(it.sourceType) }
            val quota = if (sourceId == "jellyfin") ProviderQuota("jellyfin", ProviderQuota.DEVICE_LIMIT) else _uiState.value.quotaFor(sourceId)

            // 2. Resolve playback request & source secrets on IO BEFORE tearing down local slot(0) or prior Cast stream.
            val (resolvedReq, sourceSecrets) = withContext(Dispatchers.IO) {
                val secrets = if (sourceId == "jellyfin") null else runCatching { secretStore.getSecrets(sourceId) }.getOrNull()
                val req = runCatching {
                    when (resolvedTarget) {
                        is ActivePlaybackTarget.LiveChannel -> liveRequest(resolvedTarget.channel)?.materialize()
                        is ActivePlaybackTarget.CatchupProgram -> archiveRequest(resolvedTarget.channel, resolvedTarget.program)?.materialize()
                        is ActivePlaybackTarget.ReplayVod -> replayRequest(resolvedTarget.replay)?.materialize()
                        is ActivePlaybackTarget.IptvVodItem -> iptvVodRequest(resolvedTarget.item, resolvedTarget.episode)?.materialize()
                        is ActivePlaybackTarget.JellyfinItemTarget -> buildJellyfinCastRequest(resolvedTarget)
                    }
                }.getOrNull()
                req to secrets
            }
            if (!castController.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, _uiState.value.parent)) {
                return@launch
            }
            if (resolvedReq == null) {
                showToast(str(R.string.cast_err_load_failed))
                rollbackInitialCastHandoffIfNeeded()
                return@launch
            }

            val isLive = resolvedTarget is ActivePlaybackTarget.LiveChannel
            val title: String
            val subtitle: String
            val logoUrl: String
            val streamRefHint: String
            val chCustomUa: String
            when (resolvedTarget) {
                is ActivePlaybackTarget.LiveChannel -> {
                    val curSt = _uiState.value
                    title = resolveDisplayChannelTitle(resolvedTarget.channel, curSt)
                    subtitle = EpgSelectionPolicy.selectCurrentAndNext(
                        curSt.epgByChannelId[resolvedTarget.channel.channelId].orEmpty(),
                        System.currentTimeMillis() / 1000L,
                    ).first?.title.orEmpty()
                    logoUrl = resolvedTarget.channel.logoUrl
                    streamRefHint = resolvedTarget.channel.streamRef
                    chCustomUa = resolvedTarget.channel.streamUserAgent
                }
                is ActivePlaybackTarget.CatchupProgram -> {
                    title = resolvedTarget.program.title
                    subtitle = resolveDisplayChannelTitle(resolvedTarget.channel, _uiState.value)
                    logoUrl = resolvedTarget.channel.logoUrl
                    streamRefHint = resolvedTarget.channel.streamRef
                    chCustomUa = resolvedTarget.channel.streamUserAgent
                }
                is ActivePlaybackTarget.ReplayVod -> {
                    title = resolvedTarget.replay.title
                    subtitle = resolvedTarget.replay.categoryName
                    logoUrl = resolvedTarget.replay.iconUrl
                    streamRefHint = resolvedTarget.replay.streamRef
                    chCustomUa = ""
                }
                is ActivePlaybackTarget.IptvVodItem -> {
                    title = resolvedTarget.episode?.let { "${resolvedTarget.item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: resolvedTarget.item.title
                    subtitle = resolvedTarget.item.categoryName
                    logoUrl = resolvedTarget.episode?.posterUrl?.ifBlank { resolvedTarget.item.posterUrl } ?: resolvedTarget.item.posterUrl
                    streamRefHint = resolvedTarget.episode?.streamRef?.ifBlank { resolvedTarget.item.streamRef } ?: resolvedTarget.item.streamRef
                    chCustomUa = resolvedTarget.episode?.streamUserAgent?.ifBlank { resolvedTarget.item.streamUserAgent } ?: resolvedTarget.item.streamUserAgent
                }
                is ActivePlaybackTarget.JellyfinItemTarget -> {
                    title = if (resolvedTarget.item.seriesName.isNotBlank()) "${resolvedTarget.item.seriesName}: ${resolvedTarget.item.name}" else resolvedTarget.item.name
                    subtitle = _uiState.value.jellyfin.serverName.ifBlank { str(R.string.jellyfin_label) }
                    logoUrl = ""
                    streamRefHint = ""
                    chCustomUa = ""
                }
            }

            val allowPrivateLan = if (resolvedTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                resolvedTarget.plan.allowPrivateLan
            } else {
                sourceSecrets?.let {
                    if (sourceType != null) StreamUrlResolver.isSourceConfiguredOnPrivateLan(sourceType, it)
                    else StreamUrlResolver.isSourceConfiguredOnPrivateLan(it)
                } == true
            }
            val explicitCustomUa = resolvedReq.userAgent != StreamUrlResolver.DEFAULT_USER_AGENT && (
                chCustomUa.isNotBlank() ||
                    sourceEntity?.userAgent?.isNotBlank() == true ||
                    _uiState.value.defaultUserAgent != StreamUrlResolver.DEFAULT_USER_AGENT
                )

            val targetRef = buildCastTargetRef(resolvedTarget)
            val plan = CastStreamPlanner.plan(
                rawUrl = resolvedReq.url,
                sourceType = sourceType,
                isLive = isLive,
                title = title,
                subtitle = subtitle,
                logoUrl = logoUrl,
                startPositionMs = startPositionMs,
                customHeaders = resolvedReq.headers,
                streamRefHint = streamRefHint,
                allowPrivateLan = allowPrivateLan,
                hasExplicitCustomUserAgent = explicitCustomUa,
                targetRef = targetRef,
            )

            when (plan) {
                is CastPlanResult.Rejected -> {
                    val msg = when (plan.reason) {
                        CastRejectReason.HDHOMERUN_OTA -> str(R.string.cast_reject_hdhomerun)
                        CastRejectReason.LOCAL_OR_NAS_RECORDING -> str(R.string.cast_reject_local_recording)
                        CastRejectReason.TRANSPORT_BLOCKED -> str(R.string.cast_reject_transport)
                        CastRejectReason.UNSUPPORTED_PROTOCOL, CastRejectReason.EMPTY_URL -> str(R.string.cast_reject_unsupported)
                    }
                    showToast(msg)
                    rollbackInitialCastHandoffIfNeeded()
                }
                is CastPlanResult.Ready -> {
                    // Sender-side DNS destination verification before tearing down local playback.
                    val dnsCheck = withContext(Dispatchers.IO) {
                        CastStreamPlanner.verifyResolvedDestinations(
                            payload = plan.payload,
                            allowPrivateLan = allowPrivateLan,
                        )
                    }
                    if (!castController.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, _uiState.value.parent)) {
                        return@launch
                    }
                    val verifiedPayload = when (dnsCheck) {
                        is CastPlanResult.Ready -> dnsCheck.payload
                        is CastPlanResult.Rejected -> {
                            showToast(str(R.string.cast_reject_dns_blocked))
                            rollbackInitialCastHandoffIfNeeded()
                            return@launch
                        }
                    }
                    // 3. Plan validated! Persist active non-live progress, tear down local slot(0) and any
                    // prior remote Cast stream, then await connection handoff settle before acquiring & loading.
                    val prevCastPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
                    persistActiveNonLiveProgress(includeJellyfin = false)
                    jellyfinProgressJob?.cancel()
                    jellyfinProgressJob = null
                    val prevLocalJf = activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
                    val prevCast = activeCastTarget
                    val prevCastJf = prevCast as? ActivePlaybackTarget.JellyfinItemTarget
                    val nextCastJf = resolvedTarget as? ActivePlaybackTarget.JellyfinItemTarget
                    if (prevCastJf != null && prevCastJf.plan.playSessionId != nextCastJf?.plan?.playSessionId) {
                        stopActiveJellyfinSessionIfNeeded(target = prevCastJf, posMs = prevCastPosMs, isPaused = true)
                    }
                    if (prevLocalJf != null &&
                        prevLocalJf !== prevCastJf &&
                        prevLocalJf.plan.playSessionId != prevCastJf?.plan?.playSessionId &&
                        prevLocalJf.plan.playSessionId != nextCastJf?.plan?.playSessionId
                    ) {
                        stopActiveJellyfinSessionIfNeeded(target = prevLocalJf, isPaused = true)
                    }
                    errorRecoveryJob?.cancel()
                    stallWatchdogJob?.cancel()
                    afrResyncJob?.cancel()
                    sustainedPlayJob?.cancel()
                    watchProgressJob?.cancel()
                    watchProgressJob = null
                    backgroundLiveAudioActive = false
                    MediaPlaybackService.stop(getApplication())
                    playerPool.releaseSlot(0)

                    if (prevCast != null) {
                        val prevAccount = castAccountForTarget(prevCast)
                        com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
                        castController.stopRemoteMedia()
                        activeCastTarget = null
                        persistActiveCastRef(null)
                        ViewerTransport.remoteCastClosed(prevAccount)
                    }

                    val handedOff = ViewerTransport.awaitHandoff(quota.account)
                    if (!handedOff) {
                        showToast(str(R.string.err_prev_stream_closing))
                        if (_uiState.value.singlePlayer.isSinglePlayerOpen && activeCastTarget == null) {
                            closeSinglePlayer()
                        }
                        return@launch
                    }
                    if (!castController.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, _uiState.value.parent)) {
                        return@launch
                    }

                    val acquired = com.dialbird.app.recording.StreamCapacity.device.watch(
                        owner = castCapacityOwner,
                        quota = quota,
                        isAudible = { true },
                    ) {
                        stopCastingForPreemption()
                    }
                    if (!acquired) {
                        showToast(str(R.string.cast_capacity_busy))
                        if (_uiState.value.singlePlayer.isSinglePlayerOpen && activeCastTarget == null) {
                            closeSinglePlayer()
                        }
                        return@launch
                    }
                    val stampedRef = targetRef.copy(
                        loadNonce = UUID.randomUUID().toString(),
                        contentHash = com.dialbird.app.cast.CastTargetRef.computeContentHash(verifiedPayload.url),
                    )
                    val stampedPayload = verifiedPayload.copy(targetRef = stampedRef)
                    activeCastTarget = resolvedTarget
                    persistActiveCastRef(stampedRef)
                    commitCastSinglePlayerState(resolvedTarget, recordRecents = true)
                    val loaded = castController.load(stampedPayload)
                    if (!loaded) {
                        stopActiveJellyfinSessionIfNeeded(
                            target = resolvedTarget,
                            posMs = startPositionMs.takeIf { it > 0L },
                            isPaused = true,
                        )
                        com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
                        activeCastTarget = null
                        persistActiveCastRef(null)
                        if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
                            closeSinglePlayer()
                        }
                    }
                }
            }
        }
    }

    private fun persistCastNonLiveProgress(
        markCompleted: Boolean = false,
        overridePosMs: Long? = null,
        overrideDurMs: Long? = null,
        includeJellyfin: Boolean = true,
    ) {
        val target = activeCastTarget ?: return
        val prog = castController.progress.value
        val posMs = (overridePosMs ?: prog.positionMs).coerceAtLeast(0L)
        val durMs = (overrideDurMs ?: prog.durationMs).coerceAtLeast(0L)
        when (target) {
            is ActivePlaybackTarget.ReplayVod -> {
                val key = PlaybackProgressEntity.buildKey("replay", target.replay.replayId)
                if (markCompleted) {
                    clearWatchProgress(key)
                } else {
                    saveWatchProgressInternal(
                        itemType = "replay",
                        itemId = target.replay.replayId,
                        title = target.replay.title,
                        channelId = null,
                        positionMs = posMs,
                        durationMs = durMs,
                    )
                }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val itemId = "${target.channel.channelId}:${target.program.providerStartEpochSec()}"
                val key = PlaybackProgressEntity.buildKey("catchup", itemId)
                if (markCompleted) {
                    clearWatchProgress(key)
                } else {
                    val estDur = durMs.takeIf { it > 0L }
                        ?: ((target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1000L)
                    saveWatchProgressInternal(
                        itemType = "catchup",
                        itemId = itemId,
                        title = target.program.title,
                        channelId = target.channel.channelId,
                        positionMs = posMs,
                        durationMs = estDur,
                    )
                }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val key = PlaybackProgressEntity.buildKey("iptv_vod", itemId)
                val legacyKey = PlaybackProgressEntity.buildKey("vod", itemId)
                val ep = target.episode
                val formattedTitle = if (ep != null && ep.seasonNumber > 0 && ep.episodeNumber > 0) {
                    "${target.item.title} · S${ep.seasonNumber}E${ep.episodeNumber}"
                } else {
                    target.item.title
                }
                if (markCompleted) {
                    clearWatchProgress(key)
                    clearWatchProgress(legacyKey)
                } else {
                    saveWatchProgressInternal(
                        itemType = "iptv_vod",
                        itemId = itemId,
                        title = formattedTitle,
                        channelId = target.item.categoryName.takeIf { it.isNotBlank() },
                        positionMs = posMs,
                        durationMs = durMs,
                    )
                }
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                if (includeJellyfin && !markCompleted) {
                    reportJellyfinProgressAsync(
                        plan = target.plan,
                        positionMs = posMs,
                        isPaused = _uiState.value.cast.isPaused,
                        isTranscoding = target.usingTranscode,
                        stopped = false,
                    )
                }
            }
            is ActivePlaybackTarget.LiveChannel -> Unit
        }
    }

    // ==================== STREAM RECOVERY & FAILOVER ====================

    private fun attemptLivePeerFailover(ch: ChannelEntity): Boolean {
        feedHealthStore.recordFailure(ch.channelId, ch.title, nowMs = System.currentTimeMillis())
        _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
        singleSessionTriedChannelIds.add(ch.channelId)
        val peer = findNextPeer(ch) ?: return false

        val peerDisplayTitle = resolveDisplayChannelTitle(peer, _uiState.value)
        showToast(str(R.string.err_stream_failover, peerDisplayTitle))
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

    private fun handleSlotStreamEnded(slotIndex: Int) {
        val slot = playerPool.getSlot(slotIndex) ?: return
        if (!isHostForeground) {
            if (slotIndex == 0 && backgroundLiveAudioActive) {
                backgroundLiveAudioActive = false
                pausedByBackgroundStop = true
                playerPool.stopStream(slot, clearItems = false)
                MediaPlaybackService.stop(getApplication())
            }
            return
        }
        if (!slot.player.playWhenReady && !pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && pausedByAfrResync
        if (wasAfrPaused) {
            afrResyncJob?.cancel()
            pausedByAfrResync = false
            if (!_uiState.value.singlePlayer.isPaused) {
                slot.player.playWhenReady = true
            }
        }
        if (slotIndex == 0 && !_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.guidePreviewChannelId != null) {
            stopGuidePreview()
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        val (disp, delayMs) = circuitBreaker.classifyPlaybackEndingOrError(
            streamUrl = slot.currentStreamUrl,
            isLiveStream = slot.isLiveStream,
            isStreamEnded = true,
            nowMs = nowMs,
        )
        if (disp == PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY) {
            val expectedGen = slot.prepGen
            val expectedChId = slot.currentChannelId
            if (slot.isMultiViewMode && _uiState.value.activeSection == NavSection.MULTI_VIEW) {
                multiViewRecoveryJobs.remove(slotIndex)?.cancel()
                multiViewRecoveryJobs[slotIndex] = viewModelScope.launch {
                    if (delayMs > 0L) delay(delayMs)
                    val liveSlot = playerPool.getSlot(slotIndex) ?: return@launch
                    if (liveSlot.isMultiViewMode &&
                        liveSlot.prepGen == expectedGen &&
                        liveSlot.currentChannelId == expectedChId &&
                        _uiState.value.activeSection == NavSection.MULTI_VIEW
                    ) {
                        retryMultiViewTile(
                            tileIndex = slotIndex,
                            resetRecovery = false,
                            forcedFormat = liveSlot.currentFormat,
                            preferExtAudio = liveSlot.preferExtensionAudio,
                        )
                    }
                }
                return
            }
            if (slotIndex != 0 || isSlot0CallbackStale()) return
            val ch = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == expectedChId } ?: return
            errorRecoveryJob?.cancel()
            errorRecoveryJob = viewModelScope.launch {
                if (delayMs > 0L) delay(delayMs)
                val liveSlot = playerPool.getSlot(0) ?: return@launch
                if (isHostForeground &&
                    (liveSlot.player.playWhenReady || pausedByAfrResync || (wasAfrPaused && !_uiState.value.singlePlayer.isPaused)) &&
                    liveSlot.prepGen == expectedGen &&
                    liveSlot.currentChannelId == expectedChId &&
                    _uiState.value.singlePlayer.isSinglePlayerOpen
                ) {
                    startChannelPlayback(ch, liveSlot.preferExtensionAudio, liveSlot.currentFormat, liveSlot.backupDnsAttempted)
                }
            }
        } else if (slot.isMultiViewMode && _uiState.value.activeSection == NavSection.MULTI_VIEW) {
            playerPool.stopStream(slot, clearItems = false)
            val prevAudio = _uiState.value.multiView.audioPlayingTileIndex
            _uiState.update { cur ->
                val updated = cur.multiView.copy(
                    tileErrors = cur.multiView.tileErrors + (slotIndex to str(R.string.err_stream_ended)),
                    tileErrorCodes = cur.multiView.tileErrorCodes + (slotIndex to PlaybackErrorCode.UNAVAILABLE),
                )
                cur.copy(multiView = updated.copy(audioPlayingTileIndex = updated.availableAudioTile(prevAudio)))
            }
            val nextAudio = _uiState.value.multiView.audioPlayingTileIndex
            if (nextAudio != prevAudio) playerPool.setFocusedAudioSlot(nextAudio)
        } else if (slotIndex == 0 && _uiState.value.singlePlayer.isSinglePlayerOpen) {
            if (slot.isLiveStream) {
                val ch = (activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null && attemptLivePeerFailover(ch)) return
                playerPool.stopStream(slot, clearItems = false)
                if (ch != null) {
                    feedHealthStore.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = System.currentTimeMillis())
                    _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
                }
                _uiState.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = str(R.string.err_stream_ended_repeatedly),
                            errorCode = PlaybackErrorCode.UNAVAILABLE,
                        )
                    )
                }
            } else {
                persistCurrentNonLiveProgress(markCompleted = true, includeJellyfin = false)
                stopActiveJellyfinSessionIfNeeded(
                    target = activeTarget,
                    posMs = slot.player.duration.takeIf { it > 0L } ?: slot.player.currentPosition.takeIf { it >= 0L },
                    isPaused = true,
                )
                slot.player.pause()
                showToast(str(R.string.err_replay_finished))
            }
        }
    }

    private fun handleSlotPlayerError(
        slotIndex: Int,
        error: PlaybackException,
        isCodecExhausted: Boolean,
    ) {
        val slot = playerPool.getSlot(slotIndex) ?: return
        if (!isHostForeground) {
            if (slotIndex == 0 && backgroundLiveAudioActive) {
                backgroundLiveAudioActive = false
                pausedByBackgroundStop = true
                playerPool.stopStream(slot, clearItems = false)
                MediaPlaybackService.stop(getApplication())
            }
            return
        }
        if (!slot.player.playWhenReady && !pausedByAfrResync) return
        val wasAfrPaused = slotIndex == 0 && pausedByAfrResync
        if (wasAfrPaused) {
            afrResyncJob?.cancel()
            pausedByAfrResync = false
            if (!_uiState.value.singlePlayer.isPaused) {
                slot.player.playWhenReady = true
            }
        }
        val expectedGen = slot.prepGen
        val expectedChannelId = slot.currentChannelId
        val classifiedCode = IptvPlayerPool.classifyErrorCode(error)
        val transportError = com.dialbird.app.data.ingest.CredentialTransportException.find(error)
        if (transportError != null) {
            playerPool.stopStream(slot)
            handleStreamUnavailable(
                slotIndex,
                PlaybackErrorCode.TRANSPORT_BLOCKED,
                transportError.message ?: str(R.string.err_provider_https_stream),
            )
            return
        }
        if (slotIndex == 0 && !_uiState.value.singlePlayer.isSinglePlayerOpen && _uiState.value.guidePreviewChannelId != null) {
            stopGuidePreview()
            return
        }
        val isBehindLive = error.cause is BehindLiveWindowException ||
            generateSequence<Throwable>(error) { it.cause }.any { it is BehindLiveWindowException }
        val response = IptvPlayerPool.httpResponse(error)
        val httpCode = response?.responseCode
        val failureMessage = when (httpCode) {
            401, 403 -> str(R.string.err_http_refused)
            404, 410 -> str(R.string.err_http_not_found)
            429 -> str(R.string.err_http_rate_limit)
            in 500..599 -> str(R.string.err_http_server)
            else -> str(R.string.err_channel_could_not_play)
        }
        val retryAfter = response?.headerFields?.entries?.firstOrNull {
            it.key.equals("Retry-After", ignoreCase = true)
        }?.value?.firstOrNull()
        val isUnrecognizedFormat = IptvPlayerPool.isUnrecognizedFormatError(error)
        val isAudioErr = IptvPlayerPool.isAudioDecoderError(error)
        val nowMs = SystemClock.elapsedRealtime()

        val (disp, delayMs) = circuitBreaker.classifyPlaybackEndingOrError(
            streamUrl = slot.currentStreamUrl,
            isLiveStream = slot.isLiveStream,
            isStreamEnded = false,
            httpStatusCode = httpCode,
            isBehindLiveWindow = isBehindLive,
            isUnrecognizedFormat = isUnrecognizedFormat,
            formatFlipAlreadyAttempted = slot.formatFlipAttempted,
            isMultiViewTile = slot.isMultiViewMode,
            isCodecResourceExhausted = isCodecExhausted,
            codecRetryAlreadyAttempted = slot.codecRetryAttempted,
            nowMs = nowMs,
            isAudioCodecFallbackCandidate = isAudioErr,
            audioFallbackAlreadyAttempted = slot.audioExtensionRetryAttempted,
            retryAfterMs = FailoverCircuitBreaker.parseRetryAfterMs(retryAfter, System.currentTimeMillis()),
        )

        if (disp == PlaybackEventDisposition.FALLBACK_SINGLE_VIEW && slot.isMultiViewMode) {
            val chosen = _uiState.value.multiView.tileChannels.getOrNull(_uiState.value.multiView.focusedTileIndex)
                ?: _uiState.value.multiView.tileChannels.firstOrNull()
            releaseMultiViewPlayers()
            if (chosen != null) {
                showToast(str(R.string.err_tv_decoder_limit_fallback))
                openChannelInSinglePlayer(chosen)
            }
            return
        }

        if (slot.isMultiViewMode && _uiState.value.activeSection == NavSection.MULTI_VIEW) {
            if (disp == PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY ||
                disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY
            ) {
                val nextFormat = if (disp == PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY) {
                    slot.formatFlipAttempted = true
                    IptvPlayerPool.alternateLiveFormat(slot.currentFormat)
                } else {
                    slot.audioExtensionRetryAttempted = slot.audioExtensionRetryAttempted || isAudioErr
                    slot.codecRetryAttempted = slot.codecRetryAttempted || isCodecExhausted
                    slot.currentFormat
                }
                val useExt = slot.preferExtensionAudio || slot.audioExtensionRetryAttempted || isAudioErr
                multiViewRecoveryJobs.remove(slotIndex)?.cancel()
                multiViewRecoveryJobs[slotIndex] = viewModelScope.launch {
                    if (delayMs > 0L) delay(delayMs)
                    val liveSlot = playerPool.getSlot(slotIndex) ?: return@launch
                    if (liveSlot.isMultiViewMode &&
                        liveSlot.prepGen == expectedGen &&
                        liveSlot.currentChannelId == expectedChannelId &&
                        _uiState.value.activeSection == NavSection.MULTI_VIEW
                    ) {
                        retryMultiViewTile(
                            tileIndex = slotIndex,
                            resetRecovery = false,
                            forcedFormat = nextFormat,
                            preferExtAudio = useExt,
                        )
                    }
                }
                return
            }
            playerPool.stopStream(slot, clearItems = false)
            val prevAudio = _uiState.value.multiView.audioPlayingTileIndex
            _uiState.update { cur ->
                val updated = cur.multiView.copy(
                    tileErrors = cur.multiView.tileErrors + (slotIndex to failureMessage),
                    tileErrorCodes = cur.multiView.tileErrorCodes + (slotIndex to classifiedCode),
                )
                cur.copy(multiView = updated.copy(audioPlayingTileIndex = updated.availableAudioTile(prevAudio)))
            }
            val nextAudio = _uiState.value.multiView.audioPlayingTileIndex
            if (nextAudio != prevAudio) playerPool.setFocusedAudioSlot(nextAudio)
            return
        }

        if (slotIndex != 0 || !_uiState.value.singlePlayer.isSinglePlayerOpen) return
        val curTarget = activeTarget

        // Jellyfin Direct Play -> automatic server-side HLS transcode fallback ONLY on decode/format errors (P2-JF-02).
        if (curTarget is ActivePlaybackTarget.JellyfinItemTarget &&
            !curTarget.usingTranscode &&
            !slot.jellyfinTranscodeFallbackAttempted &&
            JellyfinClient.shouldFallbackToTranscode(
                errorCode = error.errorCode,
                httpCode = httpCode,
                isUnrecognizedFormat = isUnrecognizedFormat,
                isAudioErr = isAudioErr,
                audioRetryAttempted = slot.audioExtensionRetryAttempted,
            )
        ) {
            slot.jellyfinTranscodeFallbackAttempted = true
            val resumePos = slot.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET
            val expectedSessionGen = jellyfinSessionGen.get()
            val jfClient = jellyfinClientInstance
            showToast(str(R.string.jellyfin_transcode_fallback))
            viewModelScope.launch {
                val cfg = withContext(Dispatchers.IO) { secretStore.getJellyfinConfig() }
                if (!cfg.isConfigured || jellyfinSessionGen.get() != expectedSessionGen || jfClient == null) return@launch
                val ffmpegOk = playerPool.supportsJellyfinFfmpegAudio
                val transcodePlan = runCatching {
                    withContext(Dispatchers.IO) {
                        val caps = DeviceMediaCapabilities.get(getApplication())
                        SyncRequests.run {
                            jfClient.fetchPlaybackPlan(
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
                val liveSlot = playerPool.getSlot(0)
                if (transcodePlan?.transcodeHlsUrl != null &&
                    liveSlot != null &&
                    liveSlot.prepGen == expectedGen &&
                    jellyfinSessionGen.get() == expectedSessionGen &&
                    activeTarget === curTarget
                ) {
                    if (curTarget.plan.playSessionId != transcodePlan.playSessionId) {
                        stopActiveJellyfinSessionIfNeeded(
                            target = curTarget,
                            posMs = resumePos.takeIf { it != C.TIME_UNSET && it >= 0L } ?: 0L,
                            isPaused = true,
                        )
                    }
                    val upgraded = curTarget.copy(plan = transcodePlan, usingTranscode = true)
                    activeTarget = upgraded
                    _uiState.update { cur ->
                        cur.copy(singlePlayer = cur.singlePlayer.copy(isJellyfinTranscoding = true, isBuffering = true, errorMessage = null, errorCode = PlaybackErrorCode.NONE))
                    }
                    startJellyfinSlotPlayback(upgraded, preferExtAudio = true, initialStartPositionMs = resumePos)
                } else if (activeTarget === curTarget) {
                    _uiState.update {
                        it.copy(
                            singlePlayer = it.singlePlayer.copy(
                                isBuffering = false,
                                errorMessage = failureMessage,
                                errorCode = classifiedCode,
                            )
                        )
                    }
                }
            }
            return
        }

        fun launchFenced(waitMs: Long, block: (IptvPlayerPool.ManagedSlot) -> Unit) {
            errorRecoveryJob?.cancel()
            errorRecoveryJob = viewModelScope.launch {
                if (waitMs > 0L) delay(waitMs)
                val liveSlot = playerPool.getSlot(0) ?: return@launch
                if (isHostForeground &&
                    (liveSlot.player.playWhenReady || pausedByAfrResync || (wasAfrPaused && !_uiState.value.singlePlayer.isPaused)) &&
                    liveSlot.prepGen == expectedGen &&
                    liveSlot.currentChannelId == expectedChannelId &&
                    _uiState.value.singlePlayer.isSinglePlayerOpen
                ) {
                    block(liveSlot)
                }
            }
        }

        when (disp) {
            PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY -> {
                val altFmt = IptvPlayerPool.alternateLiveFormat(slot.currentFormat)
                val altUrl = if (curTarget is ActivePlaybackTarget.LiveChannel) {
                    StreamUrlResolver.alternateXtreamLiveUrl(slot.currentStreamUrl)
                } else null
                slot.formatFlipAttempted = true
                launchFenced(delayMs) { s ->
                    when (curTarget) {
                        is ActivePlaybackTarget.LiveChannel ->
                            startChannelPlayback(curTarget.channel, s.preferExtensionAudio, altFmt, s.backupDnsAttempted, overrideUrl = altUrl)
                        is ActivePlaybackTarget.CatchupProgram ->
                            startCatchupPlayback(curTarget.channel, curTarget.program, s.preferExtensionAudio, altFmt, s.backupDnsAttempted)
                        is ActivePlaybackTarget.ReplayVod ->
                            startReplayPlayback(curTarget.replay, s.preferExtensionAudio, altFmt, s.backupDnsAttempted)
                        is ActivePlaybackTarget.IptvVodItem ->
                            startIptvVodPlayback(curTarget, s.preferExtensionAudio, altFmt, s.backupDnsAttempted)
                        is ActivePlaybackTarget.JellyfinItemTarget ->
                            startJellyfinSlotPlayback(curTarget, s.preferExtensionAudio, s.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET)
                        null -> Unit
                    }
                }
            }
            PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY -> {
                val useExt = if (isAudioErr) true else slot.preferExtensionAudio
                slot.audioExtensionRetryAttempted = slot.audioExtensionRetryAttempted || isAudioErr
                slot.codecRetryAttempted = slot.codecRetryAttempted || isCodecExhausted
                launchFenced(delayMs) { s ->
                    when (curTarget) {
                        is ActivePlaybackTarget.LiveChannel ->
                            startChannelPlayback(curTarget.channel, useExt, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.CatchupProgram ->
                            startCatchupPlayback(curTarget.channel, curTarget.program, useExt, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.ReplayVod ->
                            startReplayPlayback(curTarget.replay, useExt, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.IptvVodItem ->
                            startIptvVodPlayback(curTarget, useExt, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.JellyfinItemTarget ->
                            startJellyfinSlotPlayback(curTarget, useExt, s.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET)
                        null -> Unit
                    }
                }
            }
            PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF -> {
                if (curTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                    val backoffMs = delayMs.coerceAtLeast(1_500L)
                    launchFenced(backoffMs) { s ->
                        startJellyfinSlotPlayback(
                            target = curTarget,
                            preferExtAudio = s.preferExtensionAudio,
                            initialStartPositionMs = s.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET,
                        )
                    }
                    return
                }
                val srcId = _uiState.value.singlePlayer.activeSourceId
                val hasBackup = if (srcId == "jellyfin") false else (withPlaybackSecrets(srcId) { it.xtreamBackupBaseUrl.isNotBlank() } ?: return)
                if (!slot.backupDnsAttempted && hasBackup) {
                    launchFenced(delayMs) { s ->
                        showToast(str(R.string.err_switching_backup_dns))
                        when (curTarget) {
                            is ActivePlaybackTarget.LiveChannel ->
                                startChannelPlayback(curTarget.channel, s.preferExtensionAudio, StreamFormat.AUTO, true)
                            is ActivePlaybackTarget.CatchupProgram ->
                                startCatchupPlayback(curTarget.channel, curTarget.program, s.preferExtensionAudio, StreamFormat.AUTO, true)
                            is ActivePlaybackTarget.ReplayVod ->
                                startReplayPlayback(curTarget.replay, s.preferExtensionAudio, StreamFormat.AUTO, true)
                            is ActivePlaybackTarget.IptvVodItem ->
                                startIptvVodPlayback(curTarget, s.preferExtensionAudio, StreamFormat.AUTO, true)
                            is ActivePlaybackTarget.JellyfinItemTarget -> Unit
                            null -> Unit
                        }
                    }
                    return
                }
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null) {
                    launchFenced(delayMs) { liveSlot ->
                        if (!attemptLivePeerFailover(ch)) {
                            playerPool.stopStream(liveSlot, clearItems = false)
                            _uiState.update {
                                it.copy(
                                    singlePlayer = it.singlePlayer.copy(
                                        isBuffering = false,
                                        errorMessage = failureMessage,
                                        errorCode = classifiedCode,
                                    )
                                )
                            }
                        }
                    }
                    return
                }
                playerPool.stopStream(slot, clearItems = false)
                _uiState.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = failureMessage,
                            errorCode = classifiedCode,
                        )
                    )
                }
            }
            PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT -> {
                val msg = if (httpCode == 429) {
                    str(R.string.err_rate_limit_retrying, delayMs / 1000L)
                } else {
                    str(R.string.err_stream_interrupted_retrying, delayMs / 1000L)
                }
                showToast(msg)
                launchFenced(delayMs) { s ->
                    when (curTarget) {
                        is ActivePlaybackTarget.LiveChannel ->
                            startChannelPlayback(curTarget.channel, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.CatchupProgram ->
                            startCatchupPlayback(curTarget.channel, curTarget.program, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.ReplayVod ->
                            startReplayPlayback(curTarget.replay, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.IptvVodItem ->
                            startIptvVodPlayback(curTarget, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted)
                        is ActivePlaybackTarget.JellyfinItemTarget ->
                            startJellyfinSlotPlayback(curTarget, s.preferExtensionAudio, s.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET)
                        null -> Unit
                    }
                }
            }
            PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE,
            PlaybackEventDisposition.FALLBACK_SINGLE_VIEW -> {
                playerPool.stopStream(slot, clearItems = false)
                val ch = (curTarget as? ActivePlaybackTarget.LiveChannel)?.channel
                if (ch != null && httpCode != 429) {
                    feedHealthStore.recordFailure(ch.channelId, ch.title, hardDead = true, nowMs = System.currentTimeMillis())
                    _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
                }
                _uiState.update {
                    it.copy(
                        singlePlayer = it.singlePlayer.copy(
                            isBuffering = false,
                            errorMessage = failureMessage,
                            errorCode = classifiedCode,
                        )
                    )
                }
            }
        }
    }

    private fun findNextPeer(current: ChannelEntity): ChannelEntity? {
        val state = _uiState.value
        val explicitBackupId = state.channelPrefs[current.channelId]?.backupChannelId?.trim()
        if (!explicitBackupId.isNullOrEmpty() && explicitBackupId !in singleSessionTriedChannelIds) {
            val explicitMatch = state.allEnabledChannels.firstOrNull {
                it.channelId == explicitBackupId && allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (explicitMatch != null) return explicitMatch
        }
        val sp = state.singlePlayer
        val sortedOpts = sp.feedOptions
            .filter { it.channelId !in singleSessionTriedChannelIds }
            .sortedBy { feedHealthStore.healthTier(it.channelId).first }
        for (opt in sortedOpts) {
            val match = state.allEnabledChannels.firstOrNull {
                it.channelId == opt.channelId && allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (match != null) return match
        }
        val idx = catalogIndex ?: return null
        return idx.getFailoverPeers(
            ch = current,
            triedIds = singleSessionTriedChannelIds,
            healthTiers = feedHealthStore.healthSnapshot(),
            verifiedStats = state.verifiedStreamStats,
        ).firstOrNull {
            allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
        }
    }

    // ==================== LOCAL MULTI-VIEW ====================

    fun setMultiViewLayout(layout: String) {
        val allowed = _uiState.value.multiViewBudget.allowedLayouts
        val effective = if (layout in allowed) layout else allowed.firstOrNull() ?: "2-split"
        val cap = _uiState.value.multiViewBudget.maxTilesForLayout(effective)
        val current = _uiState.value.multiView
        val fitted = if (current.tileChannels.isNotEmpty()) {
            MultiViewBudgetPolicy.fitSelectionToLayout(current.tileChannels, current.audioPlayingTileIndex, cap)
        } else {
            emptyList()
        }
        val state = _uiState.value
        val canAssignNow = isHostForeground && !state.singlePlayer.isSinglePlayerOpen &&
            !state.cast.isConnectingOrConnected && state.activeSection == NavSection.MULTI_VIEW
        _uiState.update { cur ->
            val mv = cur.multiView
            if (canAssignNow || fitted.isEmpty()) {
                cur.copy(multiView = mv.copy(layout = effective))
            } else {
                val maxIdx = fitted.lastIndex.coerceAtLeast(0)
                cur.copy(
                    multiView = mv.copy(
                        layout = effective,
                        tileChannels = fitted,
                        focusedTileIndex = mv.focusedTileIndex.coerceIn(0, maxIdx),
                        audioPlayingTileIndex = mv.audioPlayingTileIndex.coerceIn(0, maxIdx),
                        tileErrors = mv.tileErrors.filterKeys { it in fitted.indices },
                        tileErrorCodes = mv.tileErrorCodes.filterKeys { it in fitted.indices },
                    )
                )
            }
        }
        if (fitted.isNotEmpty() && canAssignNow) {
            assignMultiViewChannels(fitted)
        }
    }

    fun autoFillMultiView() {
        val state = _uiState.value
        if (state.cast.isConnectingOrConnected) return
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            showToast(str(R.string.err_multiview_requires_two))
            return
        }
        val maxTiles = budget.maxTilesForLayout(state.multiView.layout)
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
        val picked = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = state.visibleChannels.filter { allowsChannelWithPrefs(it, state.parent, state.channelPrefs) },
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            unhealthyIds = state.unhealthyChannelIds,
            accountBySource = budget.accountBySource,
            peerPool = state.allEnabledChannels.filter { allowsChannelWithPrefs(it, state.parent, state.channelPrefs) },
        )
        assignMultiViewChannels(picked, sportsOnly = true)
        if (picked.size < 2) showToast(str(R.string.err_multiview_fewer_sports))
    }

    fun assignMultiViewChannels(requested: List<ChannelEntity>) = assignMultiViewChannels(requested, sportsOnly = false)

    private fun assignMultiViewChannels(requested: List<ChannelEntity>, sportsOnly: Boolean) {
        val state = _uiState.value
        if (!isHostForeground || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW
        ) return
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            showToast(str(R.string.err_multiview_disabled_single))
            return
        }
        multiViewHydrateJob?.cancel()
        multiViewHydrateJob = null
        val maxTiles = budget.maxTilesForLayout(state.multiView.layout)
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested.filter { allowsChannelWithPrefs(it, state.parent, state.channelPrefs) },
            allEnabledChannels = state.allEnabledChannels.filter {
                allowsChannelWithPrefs(it, state.parent, state.channelPrefs) &&
                    (!sportsOnly || MultiViewBudgetPolicy.isEligibleSports(it))
            },
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            accountBySource = budget.accountBySource,
        )
        if (assigned.any { it.streamRef.isEmpty() }) {
            multiViewHydrateJob = viewModelScope.launch {
                val hydratedList = withContext(Dispatchers.IO) {
                    assigned.mapNotNull { ch ->
                        if (ch.streamRef.isEmpty()) db.channelDao().getById(ch.channelId) else ch
                    }
                }
                val cur = _uiState.value
                if (!isHostForeground || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW
                ) return@launch
                val allowedHydrated = hydratedList.filter { allowsChannelWithPrefs(it, cur.parent, cur.channelPrefs) }
                if (allowedHydrated.isNotEmpty() && allowedHydrated.none { it.streamRef.isEmpty() }) {
                    assignMultiViewChannels(allowedHydrated, sportsOnly)
                }
            }
            return
        }
        if (assigned.isEmpty()) {
            savedStateHandle.remove<ArrayList<String>>(KEY_MV_TILE_IDS)
            if (_uiState.value.multiView.tileChannels.isNotEmpty() || _uiState.value.activeSection == NavSection.MULTI_VIEW) {
                releaseMultiViewSlotsOnly()
            }
            _uiState.update {
                it.copy(
                    multiView = it.multiView.copy(
                        tileChannels = emptyList(),
                        focusedTileIndex = 0,
                        audioPlayingTileIndex = 0,
                        tileErrors = emptyMap(),
                        tileErrorCodes = emptyMap(),
                    )
                )
            }
            showToast(str(R.string.err_multiview_budget_alloc))
            return
        }
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        playerPool.releaseUnusedBeforeAllocate(assigned.indices.toSet())
        val previous = _uiState.value.multiView
        // Close replaced/stopped/errored streams before opening new connections to avoid transient per-source limit spikes.
        // Preserve tiles intentionally paused for a recording (even if shifted across indices) so they never steal freed slots.
        val prevErrorByChannelId = previous.tileErrors.entries.mapNotNull { (i, err) ->
            previous.tileChannels.getOrNull(i)?.channelId?.to(err)
        }.toMap()
        val prevCodeByChannelId = previous.tileErrorCodes.entries.mapNotNull { (i, code) ->
            previous.tileChannels.getOrNull(i)?.channelId?.to(code)
        }.toMap()
        val changedSlots = LinkedHashSet<Int>()
        val unchangedRetrySlots = LinkedHashSet<Int>()
        val preservedErrors = LinkedHashMap<Int, String>()
        val preservedCodes = LinkedHashMap<Int, PlaybackErrorCode>()
        for ((idx, ch) in assigned.withIndex()) {
            val existing = playerPool.getSlot(idx)
            val prevError = previous.tileErrors[idx]
            val prevCode = previous.tileErrorCodes[idx]
            val prevChannelErr = prevErrorByChannelId[ch.channelId]
            val prevChannelCode = prevCodeByChannelId[ch.channelId]
            val sameChannel = existing != null && existing.isMultiViewMode && existing.currentChannelId == ch.channelId
            if (!sameChannel) {
                if (existing != null) playerPool.stopStream(existing)
                val handoffMsg = str(R.string.err_recording_handoff)
                if (prevChannelCode == PlaybackErrorCode.RECORDING_HANDOFF ||
                    prevChannelErr == IptvPlayerPool.RECORDING_HANDOFF ||
                    prevChannelErr == handoffMsg
                ) {
                    preservedErrors[idx] = prevChannelErr ?: handoffMsg
                    preservedCodes[idx] = PlaybackErrorCode.RECORDING_HANDOFF
                } else {
                    changedSlots.add(idx)
                }
            } else {
                val pState = existing.player.playbackState
                val isConnecting = existing.portalJob?.isActive == true
                val isPausedWithError = prevError != null && !isConnecting && (pState == Player.STATE_IDLE || pState == Player.STATE_ENDED)
                if (isPausedWithError) {
                    preservedErrors[idx] = prevError
                    if (prevCode != null) preservedCodes[idx] = prevCode
                } else if (!isConnecting && (existing.player.playerError != null || pState == Player.STATE_IDLE || pState == Player.STATE_ENDED)) {
                    unchangedRetrySlots.add(idx)
                    playerPool.stopStream(existing)
                }
            }
        }
        val baseCfg = currentEngineConfig(null).copy(multiViewTileCount = assigned.size)
        val audibleId = previous.tileChannels.getOrNull(previous.audioPlayingTileIndex)?.channelId
        val retainedIndex = assigned.indexOfFirst { it.channelId == audibleId }
        val focusedIdx = if (retainedIndex >= 0) retainedIndex else previous.focusedTileIndex.coerceIn(0, assigned.lastIndex)
        val updatedMulti = previous.copy(
            tileChannels = assigned,
            focusedTileIndex = focusedIdx,
            audioPlayingTileIndex = focusedIdx,
            tileErrors = preservedErrors,
            tileErrorCodes = preservedCodes,
            statusNotice = when {
                assigned.size < minOf(requested.size, maxTiles) -> quantity(R.plurals.multiview_limited_tiles_notice, assigned.size)
                requested.size > maxTiles -> quantity(R.plurals.multiview_layout_supports_tiles, maxTiles)
                else -> ""
            },
        )
        val effectiveAudioIdx = updatedMulti.availableAudioTile(focusedIdx)
        playerPool.setFocusedAudioSlot(effectiveAudioIdx)
        assigned.getOrNull(effectiveAudioIdx)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }

        _uiState.update {
            it.copy(multiView = updatedMulti.copy(audioPlayingTileIndex = effectiveAudioIdx))
        }
        savedStateHandle[KEY_MV_TILE_IDS] = ArrayList(assigned.map { it.channelId })
        multiViewStaggerJob?.cancel()
        multiViewStaggerJob = null
        // Start focused/first tile immediately and stagger subsequent concurrent decoders by 50ms to cut decode/DNS burst.
        val orderedIndices = (changedSlots + unchangedRetrySlots).distinct()
        val deferredIndices = ArrayList<Int>(orderedIndices.size)
        for ((orderPos, idx) in orderedIndices.withIndex()) {
            if (orderPos == 0 || idx == effectiveAudioIdx) {
                startMultiViewTileSlot(idx, assigned, baseCfg)
            } else {
                deferredIndices.add(idx)
            }
        }
        applyMultiViewTileVideoCaps()
        if (deferredIndices.isNotEmpty()) {
            multiViewStaggerJob = viewModelScope.launch {
                for (idx in deferredIndices) {
                    delay(50L)
                    if (!isHostForeground || _uiState.value.activeSection != NavSection.MULTI_VIEW) break
                    startMultiViewTileSlot(idx, assigned, baseCfg)
                    applyMultiViewTileVideoCaps()
                }
            }
        }
    }

    private fun startMultiViewTileSlot(
        idx: Int,
        assigned: List<ChannelEntity>,
        baseCfg: PlayerEngineConfig,
    ) {
        val ch = assigned.getOrNull(idx) ?: return
        val req = liveRequest(ch)
        if (req == null) {
            playerPool.releaseSlot(idx)
            val prevAudio = _uiState.value.multiView.audioPlayingTileIndex
            _uiState.update { cur ->
                val errMv = cur.multiView.copy(
                    tileErrors = cur.multiView.tileErrors + (idx to str(R.string.err_source_creds_unavailable)),
                    tileErrorCodes = cur.multiView.tileErrorCodes + (idx to PlaybackErrorCode.UNAVAILABLE),
                )
                cur.copy(multiView = errMv.copy(audioPlayingTileIndex = errMv.availableAudioTile(prevAudio)))
            }
            val nextAudio = _uiState.value.multiView.audioPlayingTileIndex
            if (nextAudio != prevAudio) playerPool.setFocusedAudioSlot(nextAudio)
            return
        }
        val slot = playerPool.getOrCreateSlot(idx, isMultiView = true, config = baseCfg, isLiveContent = true)
        playerPool.playStream(slot, ch.channelId, req, isLive = true)
    }

    fun retryMultiViewTile(
        tileIndex: Int,
        resetRecovery: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        preferExtAudio: Boolean = false,
    ) {
        val state = _uiState.value
        if (!isHostForeground || state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW) return
        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        val ch = state.multiView.tileChannels.getOrNull(tileIndex) ?: return
        if (ch.streamRef.isEmpty()) {
            viewModelScope.launch {
                val hydrated = withContext(Dispatchers.IO) { db.channelDao().getById(ch.channelId) } ?: return@launch
                val cur = _uiState.value
                if (!isHostForeground || cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW) return@launch
                if (!allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs)) return@launch
                val tiles = cur.multiView.tileChannels.toMutableList()
                if (tileIndex !in tiles.indices || tiles[tileIndex].channelId != hydrated.channelId) return@launch
                tiles[tileIndex] = hydrated
                _uiState.update { it.copy(multiView = it.multiView.copy(tileChannels = tiles)) }
                retryMultiViewTile(tileIndex, resetRecovery, forcedFormat, preferExtAudio)
            }
            return
        }
        if (resetRecovery) {
            circuitBreaker.resetChannelFailures(playerPool.getSlot(tileIndex)?.currentStreamUrl)
            playerPool.resetSlotRetryFlags(tileIndex)
        }
        val req = liveRequest(ch) ?: return
        val cfg = currentEngineConfig(null).copy(multiViewTileCount = _uiState.value.multiView.tileChannels.size)
        val slot = playerPool.getOrCreateSlot(
            slotIndex = tileIndex,
            isMultiView = true,
            preferExtensionAudio = if (resetRecovery) false else preferExtAudio,
            config = cfg,
            isLiveContent = true,
        )
        _uiState.update {
            it.copy(
                multiView = it.multiView.copy(
                    tileErrors = it.multiView.tileErrors - tileIndex,
                    tileErrorCodes = it.multiView.tileErrorCodes - tileIndex,
                )
            )
        }
        playerPool.playStream(
            slot = slot,
            channelId = ch.channelId,
            request = req,
            forcedFormat = if (resetRecovery) StreamFormat.AUTO else forcedFormat,
            isLive = true,
        )
        focusMultiViewTile(_uiState.value.multiView.focusedTileIndex)
    }

    private fun isSameMultiViewFeed(a: ChannelEntity, b: ChannelEntity): Boolean =
        a.channelId == b.channelId ||
            (a.canonicalKey.isNotEmpty() && a.canonicalKey == b.canonicalKey) ||
            (a.sourceId == b.sourceId && a.streamRef.isNotEmpty() && a.streamRef == b.streamRef)

    fun swapMultiViewTile(tileIndex: Int, newChannel: ChannelEntity) {
        val state = _uiState.value
        if (!isHostForeground || state.singlePlayer.isSinglePlayerOpen ||
            state.cast.isConnectingOrConnected || state.activeSection != NavSection.MULTI_VIEW
        ) return
        if (!allowsChannelWithPrefs(newChannel, state.parent, state.channelPrefs)) return
        if (newChannel.streamRef.isEmpty()) {
            viewModelScope.launch {
                val hydrated = withContext(Dispatchers.IO) { db.channelDao().getById(newChannel.channelId) } ?: return@launch
                val cur = _uiState.value
                if (!isHostForeground || cur.singlePlayer.isSinglePlayerOpen ||
                    cur.cast.isConnectingOrConnected || cur.activeSection != NavSection.MULTI_VIEW
                ) return@launch
                if (!allowsChannelWithPrefs(hydrated, cur.parent, cur.channelPrefs)) return@launch
                swapMultiViewTile(tileIndex, hydrated)
            }
            return
        }
        val cur = state.multiView.tileChannels.toMutableList()
        if (tileIndex !in cur.indices) return
        val dupIndex = cur.indexOfFirst { existing -> isSameMultiViewFeed(existing, newChannel) }
        if (dupIndex >= 0 && dupIndex != tileIndex) {
            focusMultiViewTile(dupIndex)
            showToast(str(R.string.err_multiview_already_on_tile, newChannel.title, dupIndex + 1))
            return
        }
        // Resolve newChannel against remaining active tiles AND active recording leases in StreamCapacity.device
        // so source limits & peer failover are honored without mutating or reconnecting non-swapped tiles.
        val accountBySource = state.multiViewBudget.accountBySource
        fun accountFor(sourceId: String): String = accountBySource[sourceId] ?: sourceId
        val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }

        val others = cur.filterIndexed { i, _ -> i != tileIndex }
        val reservedByAccount = HashMap<String, Int>()
        val handoffMsg = str(R.string.err_recording_handoff)
        for (i in cur.indices) {
            if (i == tileIndex) continue
            val handoffPaused = state.multiView.tileErrorCodes[i] == PlaybackErrorCode.RECORDING_HANDOFF ||
                state.multiView.tileErrors[i] == IptvPlayerPool.RECORDING_HANDOFF ||
                state.multiView.tileErrors[i] == handoffMsg
            if (!handoffPaused) {
                val acct = accountFor(cur[i].sourceId)
                reservedByAccount[acct] = (reservedByAccount[acct] ?: 0) + 1
            }
        }
        for (rec in state.recordings) {
            if (rec.status == Recording.ACTIVE && rec.sourceId != Recording.NAS_SHARED_SOURCE_ID) {
                val acct = accountFor(rec.sourceId)
                reservedByAccount[acct] = (reservedByAccount[acct] ?: 0) + 1
            }
        }
        // Cross-check live StreamCapacity.device leases per account (catches recordings whose lease is already
        // active before Room emits status == ACTIVE) without mutating any existing viewer/recording lease.
        val currentSlot = playerPool.getSlot(tileIndex)
        val currentTileOwnsLease = currentSlot != null && com.dialbird.app.recording.StreamCapacity.device.owns(currentSlot)
        val currentTileAccount = if (currentTileOwnsLease) accountFor(cur[tileIndex].sourceId) else null
        val knownActiveLeases = reservedByAccount.values.sum() + if (currentTileOwnsLease) 1 else 0
        if (knownActiveLeases < ProviderQuota.DEVICE_LIMIT) {
            val probedAccounts = HashSet<String>()
            for (src in sourcesById.values) {
                val quota = state.quotaFor(src.id)
                if (!probedAccounts.add(quota.account)) continue
                if (quota.account == currentTileAccount) continue
                val probeOwner = Any()
                val acquired = try {
                    com.dialbird.app.recording.StreamCapacity.device.watch(probeOwner, quota) {}
                } finally {
                    com.dialbird.app.recording.StreamCapacity.device.release(probeOwner)
                }
                if (!acquired) {
                    val prev = reservedByAccount[quota.account] ?: 0
                    if (quota.limit > prev) {
                        reservedByAccount[quota.account] = quota.limit
                    }
                }
            }
        }

        val eligiblePeers = state.allEnabledChannels.filter { cand ->
            allowsChannelWithPrefs(cand, state.parent, state.channelPrefs) &&
                others.none { other -> isSameMultiViewFeed(other, cand) }
        }
        val resolvedChannel = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = listOf(newChannel),
            allEnabledChannels = eligiblePeers,
            sourcesById = sourcesById,
            maxTiles = 1,
            accountBySource = accountBySource,
            reservedByAccount = reservedByAccount,
        ).firstOrNull()
        if (resolvedChannel == null) {
            showToast(str(R.string.err_multiview_account_limit, newChannel.title))
            return
        }

        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        playerPool.getSlot(tileIndex)?.let { existing ->
            playerPool.stopStream(existing)
        }
        cur[tileIndex] = resolvedChannel
        val nextErrors = state.multiView.tileErrors - tileIndex
        val nextErrorCodes = state.multiView.tileErrorCodes - tileIndex
        val prevAudio = state.multiView.audioPlayingTileIndex
        val nextMulti = state.multiView.copy(
            tileChannels = cur,
            focusedTileIndex = tileIndex,
            tileErrors = nextErrors,
            tileErrorCodes = nextErrorCodes,
        )
        val nextAudio = nextMulti.availableAudioTile(if (prevAudio == tileIndex) tileIndex else prevAudio)
        _uiState.update { it.copy(multiView = nextMulti.copy(audioPlayingTileIndex = nextAudio)) }
        playerPool.setFocusedAudioSlot(nextAudio)
        cur.getOrNull(nextAudio)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }

        val req = liveRequest(resolvedChannel)
        if (req == null) {
            playerPool.releaseSlot(tileIndex)
            val errPrevAudio = _uiState.value.multiView.audioPlayingTileIndex
            _uiState.update { curSt ->
                val errMv = curSt.multiView.copy(
                    tileErrors = curSt.multiView.tileErrors + (tileIndex to str(R.string.err_source_creds_unavailable)),
                    tileErrorCodes = curSt.multiView.tileErrorCodes + (tileIndex to PlaybackErrorCode.UNAVAILABLE),
                )
                curSt.copy(multiView = errMv.copy(audioPlayingTileIndex = errMv.availableAudioTile(errPrevAudio)))
            }
            val errNextAudio = _uiState.value.multiView.audioPlayingTileIndex
            if (errNextAudio != errPrevAudio) playerPool.setFocusedAudioSlot(errNextAudio)
            return
        }
        val cfg = currentEngineConfig(null).copy(multiViewTileCount = cur.size)
        val slot = playerPool.getOrCreateSlot(tileIndex, isMultiView = true, config = cfg, isLiveContent = true)
        playerPool.playStream(slot, resolvedChannel.channelId, req, isLive = true)
        applyMultiViewTileVideoCaps()
    }

    fun focusMultiViewTile(tileIndex: Int) {
        val mv = _uiState.value.multiView
        if (tileIndex !in mv.tileChannels.indices) return
        val audio = mv.availableAudioTile(tileIndex)
        _uiState.update {
            it.copy(
                multiView = it.multiView.copy(
                    focusedTileIndex = tileIndex,
                    audioPlayingTileIndex = audio,
                )
            )
        }
        playerPool.setFocusedAudioSlot(audio)
        applyMultiViewTileVideoCaps()
        mv.tileChannels.getOrNull(audio)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }
    }

    private fun applyMultiViewTileVideoCaps() {
        val st = _uiState.value
        val mv = st.multiView
        if (mv.tileChannels.isEmpty()) return
        playerPool.updateMultiViewTileVideoCaps(
            layout = mv.layout,
            focusedSlotIndex = mv.focusedTileIndex,
            tileCount = mv.tileChannels.size,
            smartScalingEnabled = st.multiViewSmartScaling,
        )
    }

    fun setMultiViewSmartScaling(enabled: Boolean) {
        prefs.edit().putBoolean("mv_smart_scaling", enabled).apply()
        _uiState.update { it.copy(multiViewSmartScaling = enabled) }
        if (_uiState.value.activeSection == NavSection.MULTI_VIEW) {
            applyMultiViewTileVideoCaps()
        }
    }

    private fun releaseMultiViewSlotsOnly() {
        multiViewStaggerJob?.cancel()
        multiViewStaggerJob = null
        multiViewHydrateJob?.cancel()
        multiViewHydrateJob = null
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        playerPool.releaseMultiViewSlots()
    }

    fun releaseMultiViewPlayers() {
        releaseMultiViewSlotsOnly()
        _uiState.update { it.copy(multiView = MultiViewUiState(layout = it.multiView.layout)) }
    }

    fun promoteMultiViewTileToFullscreen(tileIndex: Int) {
        val state = _uiState.value
        val mv = state.multiView
        val chosen = mv.tileChannels.getOrNull(tileIndex) ?: return
        val rawChosen = resolveAuthoritativeChannel(chosen)
        if (!allowsChannelWithPrefs(rawChosen, state.parent, state.channelPrefs) ||
            !allowsChannelWithPrefs(chosen, state.parent, state.channelPrefs)
        ) {
            selectSection(NavSection.SETTINGS)
            return
        }
        promotedMultiViewSnapshot = PromotedMultiViewSnapshot(
            layout = mv.layout,
            tileChannels = mv.tileChannels,
            focusedTileIndex = tileIndex,
            audioPlayingTileIndex = tileIndex,
        )
        openChannelInSinglePlayerInternal(
            channel = chosen,
            feedOptions = emptyList(),
            activeFeedIdx = 0,
            gameId = null,
            originTeamKey = null,
            preservePromotedMultiView = true,
        )
    }

    fun returnToMultiView() {
        val snap = promotedMultiViewSnapshot ?: return
        promotedMultiViewSnapshot = null
        if (!_uiState.value.multiViewBudget.isMultiViewSupported) {
            closeSinglePlayer()
            showToast(str(R.string.err_multiview_unavailable))
            return
        }
        closeSinglePlayer()
        val allowed = _uiState.value.multiViewBudget.allowedLayouts
        val targetLayout = if (snap.layout in allowed) snap.layout else allowed.firstOrNull() ?: "2-split"
        _uiState.update { cur ->
            cur.copy(
                activeSection = NavSection.MULTI_VIEW,
                canReturnToMultiView = false,
                multiView = cur.multiView.copy(
                    layout = targetLayout,
                    focusedTileIndex = snap.focusedTileIndex.coerceIn(0, snap.tileChannels.lastIndex.coerceAtLeast(0)),
                    audioPlayingTileIndex = snap.audioPlayingTileIndex.coerceIn(0, snap.tileChannels.lastIndex.coerceAtLeast(0)),
                ),
            )
        }
        assignMultiViewChannels(snap.tileChannels)
    }

    fun saveCurrentMultiViewPreset(name: String) {
        val st = _uiState.value
        if (st.parent.restricted) return
        val mv = st.multiView
        if (mv.tileChannels.isEmpty()) {
            showToast(str(R.string.err_multiview_add_before_preset))
            return
        }
        if (st.multiViewPresets.size >= ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
            showToast(str(R.string.err_limit_multiview_presets, ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS))
            return
        }
        val cleanName = name.trim().take(60).ifBlank { str(R.string.multiview_default_preset_name, mv.tileChannels.size) }
        val idsJson = prefJson.encodeToString(mv.tileChannels.map { it.channelId })
        val entity = MultiViewPresetEntity(
            id = "mvp_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            layoutMode = mv.layout,
            channelIdsJson = idsJson,
            createdAtEpochMs = System.currentTimeMillis(),
        )
        viewModelScope.launch(Dispatchers.IO) {
            val saved = configMutex.withLock {
                db.withTransaction {
                    val existing = db.multiViewPresetDao().getAll()
                    if (existing.none { it.id == entity.id } && existing.size >= ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
                        false
                    } else {
                        db.multiViewPresetDao().upsert(entity)
                        true
                    }
                }
            }
            if (!saved) {
                showToast(str(R.string.err_limit_multiview_presets, ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS))
                return@launch
            }
            showToast(str(R.string.err_multiview_preset_saved, cleanName))
        }
    }

    fun loadMultiViewPreset(preset: MultiViewPresetEntity) {
        val state = _uiState.value
        val budget = state.multiViewBudget
        if (!budget.isMultiViewSupported) {
            showToast(str(R.string.err_multiview_requires_two))
            return
        }
        val ids = runCatching { prefJson.decodeFromString<List<String>>(preset.channelIdsJson) }
            .getOrDefault(emptyList())
        val byId = state.allEnabledChannels
            .filter { allowsChannelWithPrefs(it, state.parent, state.channelPrefs) }
            .associateBy { it.channelId }
        val resolved = ids.mapNotNull { byId[it] }
        if (resolved.isEmpty()) {
            showToast(str(R.string.err_multiview_preset_empty, preset.name))
            return
        }
        if (state.singlePlayer.isSinglePlayerOpen) {
            closeSinglePlayer()
        }
        val targetLayout = if (preset.layoutMode in budget.allowedLayouts) {
            preset.layoutMode
        } else {
            budget.allowedLayouts.firstOrNull() ?: "2-split"
        }
        if (_uiState.value.activeSection != NavSection.MULTI_VIEW) {
            selectSection(NavSection.MULTI_VIEW)
        }
        _uiState.update { cur ->
            cur.copy(multiView = cur.multiView.copy(layout = targetLayout))
        }
        assignMultiViewChannels(resolved)
        showToast(str(R.string.err_multiview_preset_loaded, preset.name))
    }

    fun deleteMultiViewPreset(id: String) {
        if (_uiState.value.parent.restricted || id.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.multiViewPresetDao().deleteById(id)
        }
        showToast(str(R.string.err_multiview_preset_removed))
    }

    // ==================== SETTINGS, QR SETUP & BACKUP ====================

    fun setUseDeviceLocalTimezone(useLocal: Boolean) {
        prefs.edit().putBoolean("use_device_local_timezone", useLocal).apply()
        _uiState.update { it.copy(useDeviceLocalTimezone = useLocal) }
    }

    fun setManualTimezoneId(tzId: String) {
        prefs.edit().putString("manual_timezone_id", tzId).apply()
        _uiState.update { it.copy(manualTimezoneId = tzId) }
    }

    fun setUse24HourTime(use24h: Boolean) {
        prefs.edit().putBoolean("use_24h_time", use24h).apply()
        _uiState.update { it.copy(use24HourTime = use24h) }
    }

    fun setAutoResumeLastChannel(enabled: Boolean) {
        prefs.edit().putBoolean("auto_resume_last_channel", enabled).apply()
        _uiState.update { it.copy(autoResumeLastChannel = enabled) }
    }

    fun setDefaultUserAgent(ua: String) {
        val clean = ua.trim().ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        prefs.edit().putString("default_user_agent", clean).apply()
        _uiState.update { it.copy(defaultUserAgent = clean) }
        showToast(str(R.string.err_default_ua_updated))
    }

    fun setMultiViewDecoderCap(cap: Int) {
        val safe = cap.coerceIn(1, 4)
        prefs.edit().putInt("mv_decoder_cap", safe).apply()
        _uiState.update { it.copy(multiViewDecoderCap = safe) }
        refreshProfileBudget()
    }

    private fun reschedulePeriodicSyncAsync(forceUpdate: Boolean = true) {
        val st = _uiState.value
        viewModelScope.launch(Dispatchers.IO) {
            PeriodicSyncWorker.schedule(
                context = getApplication(),
                intervalHours = st.epgRefreshIntervalHours,
                enabled = st.bgSyncEnabled,
                allowMetered = st.syncOnMetered,
                forceUpdate = forceUpdate,
            )
        }
    }

    fun setBgSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(PeriodicSyncWorker.PREF_BG_SYNC_ENABLED, enabled).apply()
        _uiState.update { it.copy(bgSyncEnabled = enabled) }
        reschedulePeriodicSyncAsync(forceUpdate = true)
        showToast(
            str(
                if (enabled) R.string.settings_bg_sync_enabled_toast
                else R.string.settings_bg_sync_disabled_toast,
            ),
        )
    }

    fun setBgSyncScope(scope: BackgroundSyncScope) {
        prefs.edit().putString(PeriodicSyncWorker.PREF_BG_SYNC_SCOPE, scope.name).apply()
        _uiState.update { it.copy(bgSyncScope = scope) }
    }

    fun setSyncOnLaunch(enabled: Boolean) {
        prefs.edit().putBoolean("sync_on_launch", enabled).apply()
        _uiState.update { it.copy(syncOnLaunch = enabled) }
    }

    fun setSyncOnMetered(enabled: Boolean) {
        prefs.edit().putBoolean("sync_on_metered", enabled).apply()
        _uiState.update { it.copy(syncOnMetered = enabled) }
        reschedulePeriodicSyncAsync(forceUpdate = true)
    }

    fun setEpgRefreshIntervalHours(hours: Int) {
        val safe = BackgroundSyncPolicy.clampIntervalHours(hours)
        prefs.edit().putInt("epg_refresh_hours", safe).apply()
        _uiState.update { it.copy(epgRefreshIntervalHours = safe) }
        reschedulePeriodicSyncAsync(forceUpdate = true)
        showToast(str(R.string.err_bg_refresh_set, safe))
    }

    fun setStartupCatalogCacheEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(StartupCatalogCache.PREF_ENABLED, enabled).apply()
        _uiState.update { it.copy(startupCatalogCacheEnabled = enabled) }
        if (!enabled) {
            clearStartupCacheSilently()
        } else {
            scheduleStartupCatalogCacheSave()
        }
    }

    fun clearStartupCatalogCache() {
        startupCacheSaveJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            StartupCatalogCache.clear(getApplication())
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(startupCacheStats = StartupCacheStats()) }
                showToast(str(R.string.settings_startup_cache_cleared))
            }
        }
    }

    private fun clearStartupCacheSilently() {
        startupCacheSaveJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            StartupCatalogCache.clear(getApplication())
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(startupCacheStats = StartupCacheStats()) }
            }
        }
    }

    private fun scheduleStartupCatalogCacheSave() {
        startupCacheSaveJob?.cancel()
        startupCacheSaveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(1_500L)
            val appCtx = getApplication<Application>()
            val st = _uiState.value
            if (st.parent.enabled || !st.startupCatalogCacheEnabled || st.sources.isEmpty()) {
                StartupCatalogCache.clear(appCtx)
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update { it.copy(startupCacheStats = StartupCacheStats()) }
                }
                return@launch
            }
            if (!st.hasLoadedCatalog || catalogProjectionGen.get() == 0L) return@launch
            val snapshot = StartupCatalogCache.buildSnapshot(
                sources = st.sources,
                visibleChannels = st.visibleChannels,
                buckets = st.buckets,
                favoriteOrderIds = st.favoriteOrderIds,
                recentChannelIds = st.recentChannelIds,
                epgByChannelId = st.epgByChannelId,
            )
            val (_, stats) = StartupCatalogCache.saveWithStats(appCtx, snapshot)
            withContext(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(startupCacheStats = stats) }
            }
        }
    }

    fun setAfrMode(mode: AfrMode) {
        prefs.edit().putString("afr_mode", mode.name).apply()
        _uiState.update { it.copy(afrMode = mode) }
        if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
            playerPool.applyLiveSettings(0, currentEngineConfig(_uiState.value.singlePlayer.activeChannelId), _uiState.value.singlePlayer.aspectMode)
        }
    }

    fun setAfrSwitchDelayMs(delayMs: Int) {
        val safe = delayMs.coerceIn(0, 3000)
        prefs.edit().putInt("afr_switch_delay_ms", safe).apply()
        _uiState.update { it.copy(afrSwitchDelayMs = safe) }
    }

    fun setLiveBufferProfile(profile: LiveBufferProfile) {
        prefs.edit().putString("live_buffer_profile", profile.name).apply()
        _uiState.update { it.copy(liveBufferProfile = profile) }
    }

    fun setAudioOutputMode(mode: AudioOutputMode) {
        prefs.edit().putString("audio_output_mode", mode.name).apply()
        _uiState.update { it.copy(audioOutputMode = mode) }
    }

    fun setVideoDecoderMode(mode: VideoDecoderMode) {
        prefs.edit().putString("video_decoder_mode", mode.name).apply()
        _uiState.update { it.copy(videoDecoderMode = mode) }
    }

    fun setAbrPolicy(policy: AbrPolicy) {
        prefs.edit().putString("abr_policy", policy.name).apply()
        _uiState.update { it.copy(abrPolicy = policy) }
        if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
            playerPool.applyLiveSettings(0, currentEngineConfig(_uiState.value.singlePlayer.activeChannelId), _uiState.value.singlePlayer.aspectMode)
        }
    }

    fun setTunneledPlayback(enabled: Boolean) {
        prefs.edit().putBoolean("tunneled_playback", enabled).apply()
        _uiState.update { it.copy(tunneledPlayback = enabled) }
        if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
            playerPool.applyLiveSettings(0, currentEngineConfig(_uiState.value.singlePlayer.activeChannelId), _uiState.value.singlePlayer.aspectMode)
        }
    }

    fun setAudioSyncOffsetMs(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(-1000, 1000)
        prefs.edit().putInt("audio_sync_offset_ms", clamped).apply()
        _uiState.update { it.copy(audioSyncOffsetMs = clamped) }
        val st = _uiState.value
        val activeChannelId = when {
            st.singlePlayer.isSinglePlayerOpen -> st.singlePlayer.activeChannelId
            st.guidePreviewChannelId != null -> st.guidePreviewChannelId
            st.activeSection == NavSection.MULTI_VIEW -> st.multiView.tileChannels.getOrNull(st.multiView.audioPlayingTileIndex)?.channelId
            else -> null
        }
        playerPool.updateAudioSyncOffsetMs(currentEngineConfig(activeChannelId).audioSyncOffsetMs)
    }

    fun setStereoDownmix(enabled: Boolean) {
        prefs.edit().putBoolean("stereo_downmix", enabled).apply()
        _uiState.update { it.copy(stereoDownmix = enabled) }
    }

    fun setPreviewInGuide(enabled: Boolean) {
        prefs.edit().putBoolean("preview_in_guide", enabled).apply()
        _uiState.update { it.copy(previewInGuide = enabled) }
        if (!enabled) stopGuidePreview()
    }

    fun setShowCornerClock(enabled: Boolean) {
        prefs.edit().putBoolean("show_corner_clock", enabled).apply()
        _uiState.update { it.copy(showCornerClock = enabled) }
    }

    fun setInvertChannelUpDown(enabled: Boolean) {
        prefs.edit().putBoolean("invert_ch_up_down", enabled).apply()
        _uiState.update { it.copy(invertChannelUpDown = enabled) }
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.edit().putString("theme_mode", mode.prefValue).apply()
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun setThemeLightStartMin(minuteOfDay: Int) {
        val clamped = ((minuteOfDay % 1440) + 1440) % 1440
        prefs.edit().putInt("theme_light_start_min", clamped).apply()
        _uiState.update { it.copy(themeLightStartMin = clamped) }
    }

    fun setThemeDarkStartMin(minuteOfDay: Int) {
        val clamped = ((minuteOfDay % 1440) + 1440) % 1440
        prefs.edit().putInt("theme_dark_start_min", clamped).apply()
        _uiState.update { it.copy(themeDarkStartMin = clamped) }
    }

    fun setAppLanguage(tag: String) {
        val app = getApplication<Application>()
        val normalized = DialbirdLocales.normalizeTag(tag)
        AppLocaleContext.writeStoredTag(app, normalized)
        _uiState.update { cur ->
            cur.copy(appLanguageTag = normalized)
        }
        if (!_uiState.value.isSyncing) {
            val cur = _uiState.value
            _syncStatusText.value = computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size)
        }
        lanOnboardingServer.setDefaultLanguage(
            normalized.ifEmpty { DialbirdLocales.activeLocale(app).toLanguageTag() }
        )
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val locales = if (normalized.isEmpty()) {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(normalized)
            }
            runCatching { AppCompatDelegate.setApplicationLocales(locales) }
        }
        scheduleTvHomeChannelSync()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun setLiveTimeshiftSeconds(sec: Int) {
        val clamped = LiveTimeshiftPolicy.clamp(sec)
        prefs.edit().putInt("live_timeshift_sec", clamped).apply()
        LiveTimeshiftCache.releaseAndClear(getApplication())
        _uiState.update { it.copy(liveTimeshiftSec = clamped) }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun getLiveBehindOffsetMs(): Long = playerPool.liveBehindOffsetMs(0)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun jumpToLiveEdgeSinglePlayer() {
        val handled = playerPool.jumpToLiveEdge(0)
        if (!handled) {
            retryCurrentStream(resumePlayback = true)
        }
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(isPaused = false)) }
    }

    fun setRemoteKeyBindings(bindings: RemoteKeyBindings) {
        val encoded = prefJson.encodeToString(bindings)
        prefs.edit().putString("remote_key_bindings_json", encoded).apply()
        _uiState.update { it.copy(remoteKeyBindings = bindings) }
    }

    fun resetRemoteKeyBindings() {
        setRemoteKeyBindings(RemoteKeyBindings())
    }

    fun setCaptionStyle(style: CaptionStylePrefs) {
        val normalized = style.normalized()
        val encoded = prefJson.encodeToString(normalized)
        prefs.edit().putString("caption_style_json", encoded).apply()
        playerPool.updateCaptionOffsetMs(normalized.offsetMs)
        _uiState.update { it.copy(captionStyle = normalized) }
    }

    fun resetCaptionStyle() {
        setCaptionStyle(CaptionStylePrefs())
    }

    fun setShowStatsForNerds(show: Boolean) {
        _uiState.update { it.copy(showStatsForNerds = show) }
    }

    fun toggleStatsForNerds() {
        _uiState.update { it.copy(showStatsForNerds = !it.showStatsForNerds) }
    }

    fun setTvPipEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("tv_pip_enabled", enabled).apply()
        _uiState.update { it.copy(tvPipEnabled = enabled) }
    }

    fun setBgAudioEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("bg_audio_enabled", enabled).apply()
        _uiState.update { it.copy(bgAudioEnabled = enabled) }
        if (!enabled && MediaPlaybackService.isRunning) {
            backgroundLiveAudioActive = false
            MediaPlaybackService.stop(getApplication())
        }
    }

    fun setBiometricParentalEnabled(enabled: Boolean) {
        if (_uiState.value.parent.restricted) return
        if (!enabled) {
            prefs.edit().putBoolean("biometric_parental_enabled", false).apply()
            _uiState.update { it.copy(biometricParentalEnabled = false) }
            viewModelScope.launch(Dispatchers.IO) {
                com.dialbird.app.data.config.ParentalBiometricKey.deleteKey()
            }
            return
        }
        viewModelScope.launch {
            val enrolled = withContext(Dispatchers.IO) {
                com.dialbird.app.data.config.ParentalBiometricKey.enrollOrResetKey()
            }
            if (_uiState.value.parent.restricted) return@launch
            if (enrolled) {
                prefs.edit().putBoolean("biometric_parental_enabled", true).apply()
                _uiState.update { it.copy(biometricParentalEnabled = true) }
            } else {
                prefs.edit().putBoolean("biometric_parental_enabled", false).apply()
                _uiState.update { it.copy(biometricParentalEnabled = false) }
                showToast(str(R.string.parental_biometric_unavailable))
            }
        }
    }

    fun handleBiometricKeyInvalidated() {
        prefs.edit().putBoolean("biometric_parental_enabled", false).apply()
        _uiState.update { it.copy(biometricParentalEnabled = false) }
        viewModelScope.launch(Dispatchers.IO) {
            com.dialbird.app.data.config.ParentalBiometricKey.deleteKey()
        }
    }

    fun setStrictHttpsCredentials(enabled: Boolean) {
        if (_uiState.value.parent.restricted) return
        prefs.edit().putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, enabled).apply()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(enabled)
        _uiState.update { it.copy(strictHttpsCredentials = enabled) }
    }

    private fun reprojectForDisplaySettings() {
        val st = _uiState.value
        val raw = latestRawEnabledChannels.get().ifEmpty { st.allEnabledChannels }
        viewModelScope.launch {
            projectCatalogOffMain(
                sources = st.sources,
                rawAllEnabled = raw,
                rebuildEpgAndSports = true,
            )
        }
    }

    fun setAllowedCountries(codes: Set<String>) {
        val normalized = com.dialbird.app.data.mapping.CountryChannelFilter.normalizeAllowedSet(codes)
        prefs.edit().putStringSet("allowed_countries", HashSet(normalized)).apply()
        _uiState.update { it.copy(allowedCountries = normalized) }
        reprojectForDisplaySettings()
    }

    fun toggleAllowedCountry(code: String) {
        val norm = com.dialbird.app.data.mapping.CountryChannelFilter.normalizeCode(code) ?: return
        val cur = _uiState.value.allowedCountries
        val next = if (norm in cur) cur - norm else cur + norm
        setAllowedCountries(next)
    }

    fun setCountryFilterIncludeUntagged(include: Boolean) {
        prefs.edit().putBoolean("country_filter_include_untagged", include).apply()
        _uiState.update { it.copy(countryFilterIncludeUntagged = include) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("title_optimizer_enabled", enabled).apply()
        _uiState.update { it.copy(titleOptimizerEnabled = enabled) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerStripCountryPrefixes(strip: Boolean) {
        prefs.edit().putBoolean("title_optimizer_strip_country", strip).apply()
        _uiState.update { it.copy(titleOptimizerStripCountryPrefixes = strip) }
        reprojectForDisplaySettings()
    }

    fun setTitleOptimizerWords(words: List<String>) {
        val normalized = com.dialbird.app.data.mapping.TitleOptimizer.normalizeWords(words)
        prefs.edit().putString("title_optimizer_words_json", prefJson.encodeToString(normalized)).apply()
        _uiState.update { it.copy(titleOptimizerWords = normalized) }
        reprojectForDisplaySettings()
    }

    fun resetTitleOptimizerWords() {
        prefs.edit().remove("title_optimizer_words_json").apply()
        _uiState.update { it.copy(titleOptimizerWords = com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_WORDS) }
        reprojectForDisplaySettings()
    }

    private fun isLoopbackIpString(ip: String): Boolean {
        val clean = ip.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return true
        return runCatching { java.net.InetAddress.getByName(clean).isLoopbackAddress }.getOrDefault(false)
    }

    private fun readAssetText(assetName: String): String =
        getApplication<Application>().assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private suspend fun configureSmbFromLan(sub: WebSmbSubmission): String {
        val cleanHost = sub.host.trim()
        val cleanShare = com.dialbird.app.recording.SmbRecordingStorage.sanitizeShareName(sub.share.trim()).orEmpty()
        val cleanSubdir = com.dialbird.app.recording.SmbRecordingStorage.sanitizeSubdir(sub.subdir).orEmpty().ifEmpty { "Dialbird" }
        require(cleanHost.isEmpty() || com.dialbird.app.recording.SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            str(R.string.settings_dvr_smb_err_non_lan)
        }
        val nextCfg = configMutex.withLock {
            check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
            val existingPass = if (sub.password.isEmpty()) {
                val existing = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                resolveSmbPasswordSafely(
                    existing = existing,
                    cleanHost = cleanHost,
                    cleanShare = cleanShare,
                    cleanUser = sub.username.trim(),
                    cleanDomain = sub.domain.trim(),
                    allowUnencryptedSmb2Fallback = sub.allowUnencryptedSmb2Fallback,
                    incomingPassword = sub.password,
                )
            } else {
                sub.password
            }
            val cfg = SmbDvrConfig(
                enabled = sub.enabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty(),
                host = cleanHost,
                share = cleanShare,
                subdir = cleanSubdir,
                username = sub.username.trim(),
                password = existingPass,
                domain = sub.domain.trim(),
                allowUnencryptedSmb2Fallback = sub.allowUnencryptedSmb2Fallback,
            )
            secretStore.setSmbDvrConfig(cfg)
            refreshActiveConfiguredSecrets()
            cfg
        }
        withContext(Dispatchers.Main.immediate) {
            _uiState.update { it.copy(smbDvr = smbConfigToUiState(nextCfg, testing = false, testResultMessage = null, testResultOk = null)) }
        }
        return str(R.string.settings_smb_saved_toast)
    }

    private fun buildLanPlaylistEditorHandler(): LanPlaylistEditorHandler = LanPlaylistEditorHandler(
        isParentalRestricted = { _uiState.value.parent.restricted },
        loadCatalogSnapshot = {
            withContext(Dispatchers.IO) {
                val sourcesById = db.playlistSourceDao().getAll().associateBy { it.id }
                val rawChannels = db.channelDao().getAllEnabledChannels()
                val chPrefsById = db.channelPrefDao().getAll().associateBy { it.channelId }
                val groupPrefsByKey = db.groupPrefDao().getAll().associateBy { it.groupKey }
                val favIds = db.favoriteDao().getAllIds().toHashSet()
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
                        ?.let(VerifiedStreamStatsStore::formatBadge)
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
                val allGroupKeys = (groupCounts.keys + groupPrefsByKey.keys).toSortedSet()
                val editorGroups = allGroupKeys.map { gk ->
                    val gp = groupPrefsByKey[gk]
                    EditorGroupItem(
                        groupKey = gk,
                        channelCount = groupCounts[gk] ?: 0,
                        hidden = gp?.hidden == true,
                        sortOrder = gp?.sortOrder ?: 0,
                    )
                }.sortedWith(compareBy({ it.sortOrder }, { it.groupKey }))
                EditorCatalogPayload(
                    channels = editorChannels,
                    groups = editorGroups,
                    extraEpgs = extraEpgs,
                )
            }
        },
        applyChannelEdits = { patches ->
            withContext(Dispatchers.IO) {
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                var epgTouched = false
                db.withTransaction {
                    check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                    val prefDao = db.channelPrefDao()
                    val favDao = db.favoriteDao()
                    val nextPrefs = ArrayList<ChannelPrefEntity>(patches.size)
                    val curFavIds = favDao.getAllIds().toHashSet()
                    var favOrderNext = (favDao.getAll().maxOfOrNull { it.sortOrder } ?: -1) + 1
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
                        if (p.favorite == true && p.channelId !in curFavIds) {
                            curFavIds.add(p.channelId)
                            favDao.upsert(FavoriteChannelEntity(channelId = p.channelId, addedEpochSec = System.currentTimeMillis() / 1000L, sortOrder = favOrderNext++))
                        } else if (p.favorite == false && p.channelId in curFavIds) {
                            curFavIds.remove(p.channelId)
                            favDao.deleteById(p.channelId)
                        }
                    }
                    if (nextPrefs.isNotEmpty()) prefDao.upsertAll(nextPrefs)
                }
                val curSp = _uiState.value.singlePlayer
                if (curSp.isSinglePlayerOpen && curSp.isLiveStream) {
                    val patchForActive = patches.lastOrNull { it.channelId == curSp.activeChannelId }
                    if (patchForActive?.customTitle != null) {
                        val newTitle = patchForActive.customTitle.trim().take(120)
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
                    withContext(Dispatchers.Main.immediate) { rebuildEpgAndSportsIndex() }
                }
                EditorApplyResult(ok = true, updated = patches.size, message = str(R.string.common_done))
            }
        },
        applyGroupEdits = { patches ->
            withContext(Dispatchers.IO) {
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                db.withTransaction {
                    check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                    val dao = db.groupPrefDao()
                    val existingByKey = dao.getAll().associateBy { it.groupKey }
                    val next = patches.mapNotNull { p ->
                        val key = p.groupKey.trim().take(120)
                        if (key.isEmpty()) return@mapNotNull null
                        val cur = existingByKey[key]
                        GroupPrefEntity(
                            groupKey = key,
                            hidden = p.hidden ?: cur?.hidden ?: false,
                            sortOrder = p.sortOrder ?: cur?.sortOrder ?: 0,
                        )
                    }
                    if (next.isNotEmpty()) dao.upsertAll(next)
                }
                SyncRepository.bumpCatalogRevision()
                EditorApplyResult(ok = true, updated = patches.size, message = str(R.string.common_done))
            }
        },
        addExtraEpg = { name, url ->
            withContext(Dispatchers.IO) {
                val cleanUrl = url.trim()
                require(StreamUrlResolver.isSafeHttpUrl(cleanUrl)) { str(R.string.err_epg_url_invalid) }
                val cleanName = name.trim().take(64).ifBlank {
                    cleanUrl.toHttpUrlOrNull()?.host ?: str(R.string.settings_extra_epg_default_name)
                }
                val entity = ExtraEpgSourceEntity(
                    id = "xepg_${UUID.randomUUID().toString().take(8)}",
                    name = cleanName,
                    epgUrl = "",
                    enabled = true,
                )
                configMutex.withLock {
                    require(db.extraEpgSourceDao().getAll().size < ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                        str(R.string.err_limit_extra_epg_sources, ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES)
                    }
                    secretStore.setExtraEpgUrl(entity.id, cleanUrl)
                    db.extraEpgSourceDao().upsert(entity)
                }
                refreshActiveConfiguredSecrets()
                val hosts = buildExtraEpgDisplayHosts()
                withContext(Dispatchers.Main.immediate) { _uiState.update { it.copy(extraEpgDisplayHosts = hosts) } }
                val syncErr = syncExtraEpgSourcesLocked(listOf(entity))
                withContext(Dispatchers.Main.immediate) { rebuildEpgAndSportsIndex() }
                syncErr?.let { str(R.string.err_extra_epg_warning, it) } ?: str(R.string.err_extra_epg_added, cleanName)
            }
        },
        toggleExtraEpg = { id ->
            toggleExtraEpgSource(id)
        },
        removeExtraEpg = { id ->
            deleteExtraEpgSource(id)
        },
        triggerEpgSync = {
            withContext(Dispatchers.IO) {
                val summary = syncRepository.syncEpgOnlyEnabledSources(_uiState.value.defaultUserAgent)
                val extraEnabled = db.extraEpgSourceDao().getEnabled()
                val extraErr = if (extraEnabled.isNotEmpty()) syncExtraEpgSourcesLocked(extraEnabled) else null
                withContext(Dispatchers.Main.immediate) { rebuildEpgAndSportsIndex() }
                (summary.errorMessages + listOfNotNull(extraErr)).firstOrNull() ?: str(R.string.settings_bg_sync_epg_done)
            }
        },
        resolveProbeTargets = { channelIds ->
            withContext(Dispatchers.IO) {
                val state = _uiState.value
                val sourcesById = db.playlistSourceDao().getAll().associateBy { it.id }
                val secretsMap = runCatching { secretStore.allSecrets() }.getOrDefault(emptyMap())
                val out = HashMap<String, EditorProbeTarget>(channelIds.size)
                for (id in channelIds) {
                    val ch = rawEnabledChannelsById[id] ?: db.channelDao().getById(id) ?: continue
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
        baseHttpClient = IptvHttpClient.sharedBaseClient,
    )

    fun startLanOnboarding(
        cloneShareMode: Boolean = false,
        cloneIncludeCredentials: Boolean = false,
    ) {
        if (_uiState.value.parent.restricted) return selectSection(NavSection.SETTINGS)
        val mySeq = lanSessionSeq.incrementAndGet()
        lanStartJob?.cancel()
        lanStartJob = viewModelScope.launch(Dispatchers.IO) {
            lanLifecycleMutex.withLock {
                if (!isActive || lanSessionSeq.get() != mySeq) return@withLock
                val ip = LanOnboardingServer.resolveLocalLanIp(getApplication())
                if (ip.isBlank() || isLoopbackIpString(ip)) {
                    showToast(str(R.string.err_lan_connect_wifi))
                    return@withLock
                }
                val effectiveLang = _uiState.value.appLanguageTag
                    .ifEmpty { DialbirdLocales.activeLocale(getApplication()).toLanguageTag() }
                val port = runCatching {
                    lanOnboardingServer.start(
                        viewModelScope,
                        bindHostIp = ip,
                        langTag = effectiveLang,
                        cloneExportMode = cloneShareMode,
                        cloneIncludeCredentials = cloneShareMode && cloneIncludeCredentials,
                    )
                }.getOrNull()
                val serverGen = lanOnboardingServer.currentGeneration
                if (!isActive || lanSessionSeq.get() != mySeq) {
                    lanOnboardingServer.stopIfGeneration(serverGen, notifyTimeout = false)
                    return@withLock
                }
                val actualIp = lanOnboardingServer.boundHostIp
                if (port == null || actualIp.isBlank() || isLoopbackIpString(actualIp)) {
                    lanOnboardingServer.stopIfGeneration(serverGen, notifyTimeout = false)
                    showToast(str(R.string.err_lan_server_open_failed, ip))
                    return@withLock
                }
                val host = if (':' in actualIp) "[$actualIp]" else actualIp
                val url = "https://$host:$port"
                val qr = LanOnboardingServer.generateQrBitmap(url, 320)
                if (!isActive || lanSessionSeq.get() != mySeq) {
                    lanOnboardingServer.stopIfGeneration(serverGen, notifyTimeout = false)
                    return@withLock
                }
                _uiState.update {
                    it.copy(
                        lanSetup = LanSetupUiState(
                            isActive = true,
                            url = url,
                            pin = lanOnboardingServer.activePin,
                            certificateFingerprint = lanOnboardingServer.certificateFingerprint,
                            qrBitmap = qr,
                            isCloneShareMode = cloneShareMode,
                            cloneIncludesCredentials = cloneShareMode && cloneIncludeCredentials,
                        )
                    )
                }
            }
        }
    }

    suspend fun discoverLanCloneTvs(): List<DiscoveredCloneTv> = withContext(Dispatchers.IO) {
        runCatching { LanTvCloneClient.discoverSharingTvs() }.getOrDefault(emptyList())
    }

    suspend fun probeLanCloneFingerprint(host: String, port: Int): String {
        return try {
            withContext(Dispatchers.IO) {
                LanTvCloneClient.probeServerCertificateFingerprint(host, port)
            }
        } catch (err: com.dialbird.app.data.config.CloneClientException) {
            val localized = when (err.code) {
                com.dialbird.app.data.config.CloneClientErrorCode.INVALID_HOST -> str(R.string.tv_clone_err_host)
                com.dialbird.app.data.config.CloneClientErrorCode.INVALID_PORT -> str(R.string.tv_clone_err_port)
                com.dialbird.app.data.config.CloneClientErrorCode.FINGERPRINT_MISMATCH -> str(R.string.tv_clone_err_mismatch)
                else -> str(R.string.tv_clone_err_network)
            }
            throw IllegalStateException(localized, err)
        }
    }

    suspend fun pullLanCloneAndImport(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String {
        check(!_uiState.value.parent.restricted) { str(R.string.parental_unlock_before_export) }
        val rawJson = try {
            withContext(Dispatchers.IO) {
                LanTvCloneClient.pullBackupJson(
                    host = host,
                    port = port,
                    pin = pin,
                    expectedFingerprintPrefix = expectedFingerprintPrefix,
                )
            }
        } catch (err: com.dialbird.app.data.config.CloneClientException) {
            val localized = when (err.code) {
                com.dialbird.app.data.config.CloneClientErrorCode.INVALID_HOST -> str(R.string.tv_clone_err_host)
                com.dialbird.app.data.config.CloneClientErrorCode.INVALID_PORT -> str(R.string.tv_clone_err_port)
                com.dialbird.app.data.config.CloneClientErrorCode.INVALID_PIN -> str(R.string.tv_clone_err_pin)
                com.dialbird.app.data.config.CloneClientErrorCode.INVALID_FINGERPRINT ->
                    str(R.string.tv_clone_err_fingerprint, LanTvCloneClient.MIN_FINGERPRINT_HEX_CHARS)
                com.dialbird.app.data.config.CloneClientErrorCode.FINGERPRINT_MISMATCH -> str(R.string.tv_clone_err_mismatch)
                com.dialbird.app.data.config.CloneClientErrorCode.RESPONSE_TOO_LARGE -> str(R.string.tv_clone_err_too_large)
                com.dialbird.app.data.config.CloneClientErrorCode.EMPTY_RESPONSE -> str(R.string.tv_clone_err_empty)
                com.dialbird.app.data.config.CloneClientErrorCode.NETWORK_ERROR -> str(R.string.tv_clone_err_network)
                com.dialbird.app.data.config.CloneClientErrorCode.SERVER_REJECTED ->
                    err.message?.takeIf { it.isNotBlank() } ?: str(R.string.tv_clone_err_failed)
            }
            throw IllegalStateException(localized, err)
        }
        return importBackupJson(rawJson, allowPlaintextCredentials = true)
    }

    fun stopLanOnboarding() {
        val stopSeq = lanSessionSeq.incrementAndGet()
        lanStartJob?.cancel()
        lanStartJob = null
        _uiState.update { it.copy(lanSetup = LanSetupUiState()) }
        viewModelScope.launch(Dispatchers.IO) {
            lanLifecycleMutex.withLock {
                if (lanSessionSeq.get() == stopSeq) {
                    lanOnboardingServer.stop(notifyTimeout = false)
                }
            }
        }
    }

    private fun stopLanOnboardingIfGeneration(expectedGen: Long) {
        if (expectedGen <= 0L) return
        viewModelScope.launch(Dispatchers.IO) {
            lanLifecycleMutex.withLock {
                if (lanOnboardingServer.currentGeneration == expectedGen) {
                    lanOnboardingServer.stopIfGeneration(expectedGen, notifyTimeout = false)
                    withContext(Dispatchers.Main.immediate) {
                        if (lanOnboardingServer.currentGeneration == expectedGen && !lanOnboardingServer.isRunning) {
                            _uiState.update { it.copy(lanSetup = LanSetupUiState()) }
                        }
                    }
                }
            }
        }
    }

    suspend fun exportBackupJson(includeCredentials: Boolean, passphrase: String? = null): String = withContext(Dispatchers.IO) {
        val st = _uiState.value
        if (includeCredentials) {
            check(!st.parent.restricted) { str(R.string.parental_unlock_before_export) }
            require(!passphrase.isNullOrBlank()) {
                str(R.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
            }
        }
        exportBackupPayloadInternal(includeCredentials = includeCredentials, passphrase = passphrase)
    }

    private suspend fun exportQuickClonePayload(includeCredentials: Boolean): String = withContext(Dispatchers.IO) {
        val st = _uiState.value
        if (includeCredentials) {
            check(!st.parent.restricted) { str(R.string.parental_unlock_before_export) }
        }
        exportBackupPayloadInternal(includeCredentials = includeCredentials, passphrase = null)
    }

    private suspend fun exportBackupPayloadInternal(includeCredentials: Boolean, passphrase: String?): String {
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
            titleOptimizerEnabled = st.titleOptimizerEnabled,
            titleOptimizerStripCountryPrefixes = st.titleOptimizerStripCountryPrefixes,
            titleOptimizerWords = st.titleOptimizerWords,
            multiViewSmartScaling = st.multiViewSmartScaling,
            iptvVodEnabled = st.iptvVodEnabled,
        )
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
                smbDvrConfig = secretStore.getSmbDvrConfig(),
                jellyfinConfig = secretStore.getJellyfinConfig(),
                sourceCatchupOffsets = st.sourceCatchupOffsets,
            )
        } else {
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
                smbDvrConfig = secretStore.getSmbDvrConfig(),
                jellyfinConfig = secretStore.getJellyfinConfig(),
                sourceCatchupOffsets = st.sourceCatchupOffsets,
            )
        }
    }

    private fun failBackupValidation(msg: String, cause: Throwable? = null): Nothing {
        throw LocalizedBackupRestoreException(msg, cause)
    }

    private fun mapBackupValidationError(err: com.dialbird.app.data.config.BackupValidationException): String = when (err.code) {
        com.dialbird.app.data.config.BackupValidationError.TOO_LARGE -> str(R.string.err_backup_too_large)
        com.dialbird.app.data.config.BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED -> str(R.string.err_backup_plaintext_creds_blocked)
        com.dialbird.app.data.config.BackupValidationError.INVALID_SOURCE_ID -> str(R.string.err_backup_invalid_source_id)
        com.dialbird.app.data.config.BackupValidationError.INVALID_PRESET_ID -> str(R.string.err_backup_invalid_preset_id)
        com.dialbird.app.data.config.BackupValidationError.INVALID_EXTRA_EPG_ID -> str(R.string.err_backup_invalid_extra_epg_id)
        com.dialbird.app.data.config.BackupValidationError.INVALID_RULE_ID -> str(R.string.err_backup_invalid_autodvr)
        com.dialbird.app.data.config.BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID -> str(R.string.err_backup_id_collision)
        com.dialbird.app.data.config.BackupValidationError.INVALID_FORMAT,
        com.dialbird.app.data.config.BackupValidationError.UNSUPPORTED_VERSION,
        com.dialbird.app.data.config.BackupValidationError.INCOMPLETE -> str(R.string.err_backup_invalid_json)
    }

    suspend fun importBackupJson(
        rawJson: String,
        passphrase: String? = null,
        allowPlaintextCredentials: Boolean = false,
    ): String {
        if (_uiState.value.parent.restricted) {
            failBackupValidation(str(R.string.parental_unlock_before_export))
        }
        val payload = withContext(Dispatchers.Default) {
            val decoded = try {
                ConfigBackupCodec.decodeJson(
                    rawJson = rawJson,
                    passphrase = passphrase,
                    allowPlaintextCredentials = allowPlaintextCredentials,
                )
            } catch (e: com.dialbird.app.data.config.EncryptedBackupPassphraseRequiredException) {
                failBackupValidation(str(R.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH), e)
            } catch (e: com.dialbird.app.data.config.InvalidBackupPassphraseException) {
                failBackupValidation(str(R.string.settings_backup_passphrase_invalid), e)
            } catch (e: com.dialbird.app.data.config.BackupValidationException) {
                failBackupValidation(mapBackupValidationError(e), e)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                failBackupValidation(str(R.string.err_backup_invalid_json), e)
            }
            if (!decoded.includesCredentials && decoded.sources.any { it.secrets != null }) {
                failBackupValidation(str(R.string.err_backup_sanitized_creds))
            }
            if (!decoded.includesCredentials && (decoded.settings.smbPassword.isNotBlank() || decoded.settings.smbUsername.isNotBlank() || decoded.settings.jellyfinAccessToken.isNotBlank())) {
                failBackupValidation(str(R.string.err_backup_sanitized_creds))
            }
            val effectiveRestoredStrictHttps = decoded.settings.strictHttpsCredentials ?: _uiState.value.strictHttpsCredentials
            if (decoded.includesCredentials && decoded.settings.jellyfinServerUrl.isNotBlank()) {
                if (runCatching {
                        JellyfinClient.normalizeServerUrl(
                            decoded.settings.jellyfinServerUrl,
                            requireHttps = effectiveRestoredStrictHttps,
                        )
                    }.isFailure
                ) {
                    failBackupValidation(str(R.string.err_backup_unsafe_playlist_url))
                }
            }
            if (decoded.autoDvrRules.size > ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                failBackupValidation(str(R.string.err_backup_too_many_autodvr))
            }
            for (rule in decoded.autoDvrRules) {
                if (rule.id.isBlank() || rule.matchQuery.isBlank()) {
                    failBackupValidation(str(R.string.err_backup_invalid_autodvr))
                }
            }
            if (decoded.settings.smbHost.isNotBlank()) {
                val lanAllowed = withContext(Dispatchers.IO) {
                    SmbRecordingStorage.isAllowedLanSmbHost(decoded.settings.smbHost)
                }
                if (!lanAllowed) failBackupValidation(str(R.string.err_backup_unsafe_smb_host))
            }
            if (decoded.settings.smbShare.isNotBlank() && SmbRecordingStorage.sanitizeShareName(decoded.settings.smbShare) == null) {
                failBackupValidation(str(R.string.err_backup_invalid_smb_share))
            }
            if (decoded.settings.smbSubdir.isNotBlank() && SmbRecordingStorage.sanitizeSubdir(decoded.settings.smbSubdir) == null) {
                failBackupValidation(str(R.string.err_backup_invalid_smb_subdir))
            }
            if (decoded.myTeams.size > ConfigBackupCodec.MAX_MY_TEAMS) {
                failBackupValidation(str(R.string.err_backup_too_many_teams))
            }
            if (decoded.multiViewPresets.size > ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
                failBackupValidation(str(R.string.err_backup_too_many_presets))
            }
            for (preset in decoded.multiViewPresets) {
                val chArr = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(preset.channelIdsJson) }.getOrNull()
                    as? kotlinx.serialization.json.JsonArray
                if (chArr == null || chArr.size > 16) failBackupValidation(str(R.string.err_backup_invalid_preset_channels))
                for (elem in chArr) {
                    val prim = elem as? kotlinx.serialization.json.JsonPrimitive
                    if (prim == null || !prim.isString || prim.content.isBlank()) {
                        failBackupValidation(str(R.string.err_backup_invalid_preset_channel_id))
                    }
                }
            }
            if (decoded.extraEpgSources.size > ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                failBackupValidation(str(R.string.err_backup_too_many_extra_epg))
            }
            if (decoded.sources.size > ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                failBackupValidation(str(R.string.err_backup_too_many_sources, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
            }
            for (epg in decoded.extraEpgSources) {
                if (ConfigBackupCodec.isReservedSourceId(epg.id)) {
                    failBackupValidation(str(R.string.err_backup_invalid_extra_epg_id))
                }
                if (epg.epgUrl.isNotBlank()) {
                    if (!StreamUrlResolver.isSafeHttpUrl(epg.epgUrl)) {
                        failBackupValidation(str(R.string.err_backup_unsafe_extra_epg_url))
                    }
                    if (!decoded.includesCredentials && ConfigBackupCodec.urlMayContainCredentials(epg.epgUrl)) {
                        failBackupValidation(str(R.string.err_backup_sanitized_auth_epg))
                    }
                }
            }
            for (team in decoded.myTeams) {
                val leaguesElem = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(team.leaguesJson) }.getOrNull()
                val arr = leaguesElem as? kotlinx.serialization.json.JsonArray
                if (arr == null || arr.size > 16) failBackupValidation(str(R.string.err_backup_invalid_team_leagues))
                for (item in arr) {
                    val obj = item as? kotlinx.serialization.json.JsonObject
                        ?: failBackupValidation(str(R.string.err_backup_invalid_team_league_entry))
                    val sportPath = (
                        (obj["sport_path"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                            ?: (obj["sportPath"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                        ).orEmpty()
                    val espnId = (
                        (obj["espn_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                            ?: (obj["espnId"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                        ).orEmpty()
                    if (!EspnClient.SAFE_SPORT_PATH_RE.matches(sportPath) || !EspnClient.SAFE_ESPN_ID_RE.matches(espnId)) {
                        failBackupValidation(str(R.string.err_backup_unsafe_team_endpoint))
                    }
                }
            }
            for (s in decoded.sources) {
                if (ConfigBackupCodec.isReservedSourceId(s.id)) {
                    failBackupValidation(str(R.string.err_backup_invalid_source_id))
                }
                s.secrets?.let { sec ->
                    if (sec.playlistUrl.startsWith("content://")) {
                        val uri = android.net.Uri.parse(sec.playlistUrl)
                        if (getApplication<Application>().contentResolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) {
                            failBackupValidation(str(R.string.err_backup_select_local_doc))
                        }
                    } else if (sec.playlistUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.playlistUrl)) {
                        failBackupValidation(str(R.string.err_backup_unsafe_playlist_url))
                    }
                    if (sec.epgUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.epgUrl)) {
                        failBackupValidation(str(R.string.err_backup_unsafe_epg_url))
                    }
                    if (sec.xtreamBaseUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.xtreamBaseUrl)) {
                        failBackupValidation(str(R.string.err_backup_unsafe_xtream_url))
                    }
                    if (sec.xtreamBackupBaseUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(sec.xtreamBackupBaseUrl)) {
                        failBackupValidation(str(R.string.err_backup_unsafe_xtream_backup_url))
                    }
                    if (sec.portalUrl.isNotBlank() && runCatching { com.dialbird.app.data.ingest.StalkerPortal.endpoints(sec.portalUrl) }.isFailure) {
                        failBackupValidation(str(R.string.err_backup_unsafe_portal_url))
                    }
                    if (sec.portalMac.isNotBlank() && !com.dialbird.app.data.ingest.StalkerPortal.validMac(sec.portalMac)) {
                        failBackupValidation(str(R.string.err_backup_invalid_portal_mac))
                    }
                    if (sec.hdhomerunHost.isNotBlank()) {
                        val hdhrLanOk = withContext(Dispatchers.IO) {
                            com.dialbird.app.data.ingest.HdHomeRunClient.isValidLanHost(sec.hdhomerunHost)
                        }
                        if (!hdhrLanOk) failBackupValidation(str(R.string.err_backup_unsafe_hdhr_host))
                    }
                    if (sec.exportHeaderName.isNotBlank() && !StreamUrlResolver.isValidCustomHeaderName(sec.exportHeaderName)) {
                        failBackupValidation(str(R.string.err_backup_invalid_header_name))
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
        syncJob?.cancel()
        withContext(Dispatchers.IO) {
            configMutex.withLock {
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                SyncRepository.globalSyncMutex.withLock {
                val existingPlaylistIds = db.playlistSourceDao().getAll().map { it.id }.toSet()
                val existingExtraEpgIds = db.extraEpgSourceDao().getAll().map { it.id }.toSet()
                val incomingSourceIds = payload.sources.map { it.id }.toSet()
                val incomingExtraEpgIds = payload.extraEpgSources.map { it.id }.toSet()
                if (incomingSourceIds.any { it in incomingExtraEpgIds || it in existingExtraEpgIds } ||
                    incomingExtraEpgIds.any { it in existingPlaylistIds }
                ) {
                    failBackupValidation(str(R.string.err_backup_id_collision))
                }

                val replacements = if (!payload.includesCredentials) emptyMap() else payload.sources.mapNotNull { source ->
                    source.secrets?.let { secret ->
                        val sType = SourceType.fromString(source.sourceType)
                        val cleanSec = StreamUrlResolver.sanitizeSecretsForSourceType(sType, secret)
                        val requestedConn = (cleanSec.configuredMaxConnections ?: source.maxConnections)
                            .coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                        val preservedStorageKey = runCatching { secretStore.getSecrets(source.id).streamStorageKey }.getOrDefault("")
                        val normalizedHdhr = if (sType == SourceType.HDHOMERUN && cleanSec.hdhomerunHost.isNotBlank()) {
                            com.dialbird.app.data.ingest.HdHomeRunClient.normalizeHost(cleanSec.hdhomerunHost)
                        } else {
                            ""
                        }
                        source.id to cleanSec.copy(
                            configuredMaxConnections = requestedConn,
                            exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(cleanSec.exportHeaderValue),
                            hdhomerunHost = normalizedHdhr,
                            streamStorageKey = preservedStorageKey,
                            epgCacheScope = "",
                            discoveredEpgUrls = cleanSec.discoveredEpgUrls.filter(StreamUrlResolver::isSafeHttpUrl),
                        )
                    }
                }.toMap()
                val rawSecretSnapshotBefore = secretStore.rawSecretSnapshot(replacements.keys)

                val existingExtraUrls = secretStore.allExtraEpgUrls()
                val extraEpgReplacements = LinkedHashMap<String, String>()
                for (e in payload.extraEpgSources) {
                    val clean = e.epgUrl.trim()
                    if (clean.isNotEmpty()) {
                        extraEpgReplacements[e.id] = clean
                    }
                }
                val previousExtraExisting = extraEpgReplacements.keys
                    .filter { it in existingExtraUrls }
                    .associateWith { existingExtraUrls[it].orEmpty() }
                val newlyAddedExtraKeys = extraEpgReplacements.keys.filter { it !in existingExtraUrls }

                val previousSmb = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                val previousJellyfin = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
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
                        allowUnencryptedSmb2Fallback = if (preserveSanitizedSecurity) {
                            previousSmb.allowUnencryptedSmb2Fallback
                        } else {
                            stCfg.smbAllowUnencryptedSmb2Fallback
                        },
                    )
                } else {
                    null
                }
                withContext(kotlinx.coroutines.NonCancellable) {
                    check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                    try {
                        db.withTransaction {
                            restoreDatabaseRows(payload, existingExtraUrls)
                            secretStore.setSecretsBatch(replacements)
                            if (extraEpgReplacements.isNotEmpty()) {
                                secretStore.setExtraEpgUrlsBatch(extraEpgReplacements)
                            }
                            if (nextSmb != null) {
                                secretStore.setSmbDvrConfig(nextSmb)
                            }
                            if (nextJellyfin != null) {
                                secretStore.setJellyfinConfig(nextJellyfin)
                            }
                        }
                        restoredSmbConfig = nextSmb
                        restoredJellyfinConfig = nextJellyfin
                        if (nextJellyfin != null) {
                            restoredJfCredGen = jellyfinCredentialGen.incrementAndGet()
                            jellyfinSessionGen.incrementAndGet()
                            jellyfinAuthAttemptGen.incrementAndGet()
                        }
                        previousJellyfinForStop = previousJellyfin
                        updatedExtraHosts = buildExtraEpgDisplayHosts()
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        if (rawSecretSnapshotBefore.isNotEmpty()) {
                            runCatching { secretStore.restoreRawSecretSnapshot(rawSecretSnapshotBefore) }
                                .onFailure { failure.addSuppressed(it) }
                        }
                        if (previousExtraExisting.isNotEmpty()) {
                            runCatching { secretStore.setExtraEpgUrlsBatch(previousExtraExisting) }
                                .onFailure { failure.addSuppressed(it) }
                        }
                        for (newExtraKey in newlyAddedExtraKeys) {
                            runCatching { secretStore.deleteExtraEpgUrl(newExtraKey) }
                                .onFailure { failure.addSuppressed(it) }
                        }
                        if (nextSmb != null) {
                            runCatching { secretStore.setSmbDvrConfig(previousSmb) }
                                .onFailure { failure.addSuppressed(it) }
                        }
                        if (nextJellyfin != null) {
                            runCatching { secretStore.setJellyfinConfig(previousJellyfin) }
                                .onFailure { failure.addSuppressed(it) }
                        }
                        refreshActiveConfiguredSecrets()
                        throw failure
                    }
                    refreshActiveConfiguredSecrets()
                }
            }
            }
        }
        val st = payload.settings
        withContext(kotlinx.coroutines.NonCancellable) {
            withContext(Dispatchers.IO) { StartupCatalogCache.clear(getApplication()) }
            withContext(Dispatchers.Main.immediate) {
            val curState = _uiState.value
            val safeUa = StreamUrlResolver.sanitizeHeaderValue(st.defaultUserAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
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
            val safeBio = if (payload.schemaVersion >= 4 && !curState.parent.restricted) st.biometricParentalEnabled else curState.biometricParentalEnabled
            val safeKeys = if (payload.schemaVersion >= 4) st.remoteKeyBindings else curState.remoteKeyBindings
            val safeCaps = if (payload.schemaVersion >= 4) st.captionStyle.normalized() else curState.captionStyle
            val safeSkipMode = if (payload.schemaVersion >= 5) CommercialSkipMode.fromString(st.commercialSkipMode) else curState.commercialSkipMode
            val safeSkipJump = if (payload.schemaVersion >= 5) CommercialSkipPolicy.clampJumpSec(st.commercialJumpSec) else curState.commercialJumpSec
            val safeStrictHttps = st.strictHttpsCredentials ?: curState.strictHttpsCredentials
            val safeAllowedCountries = if (payload.schemaVersion >= 6) {
                com.dialbird.app.data.mapping.CountryChannelFilter.normalizeAllowedSet(st.allowedCountries)
            } else {
                curState.allowedCountries
            }
            val safeIncludeUntagged = if (payload.schemaVersion >= 6) st.countryFilterIncludeUntagged else curState.countryFilterIncludeUntagged
            val safeTitleOptEnabled = if (payload.schemaVersion >= 6) st.titleOptimizerEnabled else curState.titleOptimizerEnabled
            val safeTitleOptStripCountry = if (payload.schemaVersion >= 6) st.titleOptimizerStripCountryPrefixes else curState.titleOptimizerStripCountryPrefixes
            val safeTitleOptWords = if (payload.schemaVersion >= 6) {
                st.titleOptimizerWords?.let(com.dialbird.app.data.mapping.TitleOptimizer::normalizeWords)
                    ?: com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_WORDS
            } else {
                curState.titleOptimizerWords
            }
            val safeMultiViewSmartScaling = if (payload.schemaVersion >= 7) st.multiViewSmartScaling else curState.multiViewSmartScaling
            val safeIptvVodEnabled = if (payload.schemaVersion >= 7) st.iptvVodEnabled else curState.iptvVodEnabled
            val onboardingDone = st.onboardingCompleted || payload.sources.isNotEmpty()

            StreamUrlResolver.setStrictHttpsCredentialsEnabled(safeStrictHttps)
            val restoredOffsets = buildMap {
                putAll(curState.sourceCatchupOffsets)
                for (src in payload.sources) {
                    val clampedOff = src.catchupOffsetMinutes.coerceIn(-720, 720)
                    if (clampedOff == 0) remove(src.id) else put(src.id, clampedOff)
                }
            }
            prefs.edit().apply {
                putBoolean("use_device_local_timezone", st.useDeviceLocalTimezone)
                putString("manual_timezone_id", st.manualTimezoneId.trim())
                putBoolean("use_24h_time", st.use24HourTime)
                putBoolean("auto_resume_last_channel", st.autoResumeLastChannel)
                putString("default_user_agent", safeUa)
                putInt("mv_decoder_cap", safeCap)
                putBoolean(PeriodicSyncWorker.PREF_BG_SYNC_ENABLED, st.bgSyncEnabled)
                putString(PeriodicSyncWorker.PREF_BG_SYNC_SCOPE, safeScope.name)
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
                putString("remote_key_bindings_json", prefJson.encodeToString(safeKeys))
                putString("caption_style_json", prefJson.encodeToString(safeCaps))
                putString("commercial_skip_mode", safeSkipMode.name)
                putInt("commercial_jump_sec", safeSkipJump)
                putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, safeStrictHttps)
                putStringSet("allowed_countries", HashSet(safeAllowedCountries))
                putBoolean("country_filter_include_untagged", safeIncludeUntagged)
                putBoolean("title_optimizer_enabled", safeTitleOptEnabled)
                putBoolean("title_optimizer_strip_country", safeTitleOptStripCountry)
                putBoolean("mv_smart_scaling", safeMultiViewSmartScaling)
                putBoolean("iptv_vod_enabled", safeIptvVodEnabled)
                if (safeTitleOptWords == com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_WORDS) {
                    remove("title_optimizer_words_json")
                } else {
                    putString("title_optimizer_words_json", prefJson.encodeToString(safeTitleOptWords))
                }
                putStringSet("selected_regions", st.selectedRegions.toHashSet())
                putStringSet("selected_metros", st.selectedMetros.toHashSet())
                putStringSet("enabled_leagues", st.enabledLeagues.toHashSet())
                putBoolean("onboarding_completed", onboardingDone)
                if (restoredOffsets.isEmpty()) {
                    remove("source_catchup_offsets_json")
                } else {
                    putString("source_catchup_offsets_json", prefJson.encodeToString(restoredOffsets))
                }
            }.apply()

            playerPool.updateAudioSyncOffsetMs(safeAudioOffset)
            playerPool.updateCaptionOffsetMs(safeCaps.offsetMs)
            if (restoredJellyfinConfig != null && jellyfinCredentialGen.get() == restoredJfCredGen) {
                val prevCastJf = activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
                val prevLocalJf = activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
                val prevJfTarget = prevCastJf ?: prevLocalJf
                val prevJfPosMs = if (prevCastJf != null) {
                    castController.progress.value.positionMs.coerceAtLeast(0L)
                } else {
                    playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L }
                        ?: jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                        ?: 0L
                }
                jellyfinQuickConnectJob?.cancel()
                jellyfinQuickConnectJob = null
                jellyfinPasswordAuthJob?.cancel()
                jellyfinPasswordAuthJob = null
                jellyfinBrowseJob?.cancel()
                jellyfinDetailJob?.cancel()
                cancelPendingJellyfinPlaybackPlan()
                jellyfinProgressJob?.cancel()
                jellyfinProgressJob = null
                jellyfinBackgroundResumePosMs = C.TIME_UNSET
                val oldJfClient = jellyfinClientInstance
                jellyfinClientInstance = null
                stopCastPlaybackIfMatches { it is ActivePlaybackTarget.JellyfinItemTarget }
                if (_uiState.value.singlePlayer.isSinglePlayerOpen && activeTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                    closeSinglePlayer()
                }
                if (oldJfClient != null && prevJfTarget != null && prevJfTarget.plan.playSessionId.isNotBlank() &&
                    previousJellyfinForStop.isConfigured
                ) {
                    val devName = jellyfinDeviceName()
                    viewModelScope.launch(Dispatchers.IO) {
                        jellyfinReportMutex.withLock {
                            if (prevJfTarget.plan.playSessionId !in stoppedJellyfinSessions) {
                                if (stoppedJellyfinSessions.size >= 32) {
                                    stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                                }
                                stoppedJellyfinSessions.add(prevJfTarget.plan.playSessionId)
                                runCatching {
                                    oldJfClient.reportPlaybackStopped(
                                        config = previousJellyfinForStop,
                                        plan = prevJfTarget.plan,
                                        positionMs = prevJfPosMs,
                                        isTranscoding = prevJfTarget.usingTranscode,
                                        deviceName = devName,
                                    )
                                }
                            }
                        }
                        runCatching { oldJfClient.clearCache() }
                    }
                } else {
                    oldJfClient?.clearCache()
                }
                IptvHttpClient.shutdownJellyfinImageLoader(getApplication())
                restoredJellyfinConfig
                    ?.takeIf { restoredJfCredGen >= 0L && jellyfinCredentialGen.get() == restoredJfCredGen }
                    ?.let(::syncJellyfinArtworkAuth)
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
                    titleOptimizerEnabled = safeTitleOptEnabled,
                    titleOptimizerStripCountryPrefixes = safeTitleOptStripCountry,
                    titleOptimizerWords = safeTitleOptWords,
                    multiViewSmartScaling = safeMultiViewSmartScaling,
                    iptvVodEnabled = safeIptvVodEnabled,
                    iptvVod = if (safeIptvVodEnabled) it.iptvVod else IptvVodUiState(),
                    extraEpgDisplayHosts = updatedExtraHosts.ifEmpty { it.extraEpgDisplayHosts },
                    selectedRegions = st.selectedRegions.toSet(),
                    selectedMetros = st.selectedMetros.toSet(),
                    enabledLeagues = st.enabledLeagues.toSet(),
                    selectedLeague = it.selectedLeague.takeIf(st.enabledLeagues::contains) ?: "all",
                    onboardingCompleted = onboardingDone,
                    showOnboardingOverlay = !onboardingDone,
                    smbDvr = restoredSmbConfig?.let { restored -> smbConfigToUiState(restored) } ?: it.smbDvr,
                    jellyfin = restoredJellyfinConfig
                        ?.takeIf { restoredJfCredGen >= 0L && jellyfinCredentialGen.get() == restoredJfCredGen }
                        ?.let { restored ->
                            jellyfinConfigToUiState(restored, JellyfinUiState(sessionRevision = it.jellyfin.sessionRevision + 1))
                        } ?: it.jellyfin,
                    sourceCatchupOffsets = restoredOffsets,
                )
            }
            if (!safeIptvVodEnabled) {
                iptvVodLoadJob?.cancel()
                iptvVodLoadJob = null
                iptvVodRepoInstance?.clearAll()
                iptvVodRepoInstance = null
                if (_uiState.value.singlePlayer.isSinglePlayerOpen && activeTarget is ActivePlaybackTarget.IptvVodItem) {
                    closeSinglePlayer()
                }
                stopCastPlaybackIfMatches { it is ActivePlaybackTarget.IptvVodItem }
            }
            refreshProfileBudget()
            reprojectForDisplaySettings()
            reschedulePeriodicSyncAsync(forceUpdate = true)
            if (payload.schemaVersion >= 4) {
                val normalizedLang = DialbirdLocales.normalizeTag(st.appLanguageTag)
                if (normalizedLang != curState.appLanguageTag) {
                    setAppLanguage(normalizedLang)
                }
            }
            if (payload.includesCredentials && payload.sources.any { it.enabled }) {
                syncJob?.cancel()
                syncAllSources()
            } else if (payload.autoDvrRules.isNotEmpty()) {
                evaluateAutoDvrRules()
            }
            }
        }
        return if (payload.includesCredentials) {
            str(
                R.string.settings_backup_restored_with_creds,
                quantity(R.plurals.sources, payload.sources.size),
                quantity(R.plurals.favorites, payload.favoriteChannelIds.size),
            )
        } else {
            quantity(R.plurals.settings_backup_restored_sanitized, payload.sources.size)
        }
    }

    private suspend fun restoreDatabaseRows(
        payload: com.dialbird.app.data.config.DialbirdBackupPayload,
        existingExtraUrls: Map<String, String> = emptyMap(),
    ) {
        // Enforce post-merge distinct collection caps atomically inside the restore transaction.
        val mergedSourceCount = (db.playlistSourceDao().getAll().mapTo(HashSet()) { it.id } + payload.sources.map { it.id }).size
        if (mergedSourceCount > ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
            failBackupValidation(str(R.string.err_backup_too_many_sources, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
        }
        val mergedPresetCount = (db.multiViewPresetDao().getAll().mapTo(HashSet()) { it.id } + payload.multiViewPresets.map { it.id }).size
        if (mergedPresetCount > ConfigBackupCodec.MAX_MULTI_VIEW_PRESETS) {
            failBackupValidation(str(R.string.err_backup_too_many_presets))
        }
        val mergedExtraEpgCount = (db.extraEpgSourceDao().getAll().mapTo(HashSet()) { it.id } + payload.extraEpgSources.map { it.id }).size
        if (mergedExtraEpgCount > ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
            failBackupValidation(str(R.string.err_backup_too_many_extra_epg))
        }
        val mergedTeamsCount = (db.myTeamDao().getAllKeys().toHashSet() + payload.myTeams.map { it.teamKey }).size
        if (mergedTeamsCount > ConfigBackupCodec.MAX_MY_TEAMS) {
            failBackupValidation(str(R.string.err_backup_too_many_teams))
        }
        val mergedAutoDvrCount = (db.autoDvrRuleDao().getAll().mapTo(HashSet()) { it.id } + payload.autoDvrRules.map { it.id }).size
        if (mergedAutoDvrCount > ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            failBackupValidation(str(R.string.err_backup_too_many_autodvr))
        }

        for (s in payload.sources) {
            val existing = db.playlistSourceDao().getById(s.id)
            val sType = SourceType.fromString(s.sourceType)
            val preserveExistingMeta = !payload.includesCredentials && existing != null && existing.sourceType == sType.name
            val knownLimit = if (sType == SourceType.XTREAM && preserveExistingMeta) {
                existing?.providerConnectionLimit?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            } else {
                null
            }
            val requested = (s.secrets?.configuredMaxConnections ?: s.maxConnections)
                .coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            val effectiveMax = if (sType == SourceType.XTREAM) minOf(requested, knownLimit ?: 1) else requested
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = s.id,
                    name = s.name.trim().ifBlank { "Restored Source" },
                    sourceType = sType.name,
                    classificationMode = ClassificationMode.fromString(s.classificationMode).name,
                    priority = s.priority.coerceIn(0, 100),
                    maxConnections = effectiveMax,
                    providerConnectionLimit = knownLimit,
                    includeUnmatchedGroups = s.includeUnmatchedGroups,
                    includeSportsReplayVod = s.includeSportsReplayVod,
                    userAgent = s.userAgent.trim(),
                    epgOffsetMinutes = s.epgOffsetMinutes.coerceIn(-720, 720),
                    enabled = s.enabled,
                    lastSyncEpochSec = if (preserveExistingMeta) existing?.lastSyncEpochSec ?: 0L else 0L,
                    lastSyncReadCount = if (preserveExistingMeta) existing?.lastSyncReadCount ?: -1 else -1,
                    lastSyncChannelCount = if (preserveExistingMeta) existing?.lastSyncChannelCount ?: 0 else 0,
                    lastSyncEpgCount = if (preserveExistingMeta) existing?.lastSyncEpgCount ?: 0 else 0,
                    lastSyncError = if (preserveExistingMeta) existing?.lastSyncError.orEmpty() else "",
                    accountExpiryEpochSec = if (preserveExistingMeta) existing?.accountExpiryEpochSec else null,
                    playlistEtag = if (preserveExistingMeta) existing?.playlistEtag.orEmpty() else "",
                    playlistLastModified = if (preserveExistingMeta) existing?.playlistLastModified.orEmpty() else "",
                    epgEtag = if (preserveExistingMeta) existing?.epgEtag.orEmpty() else "",
                    epgLastModified = if (preserveExistingMeta) existing?.epgLastModified.orEmpty() else "",
                    serverTimezone = if (preserveExistingMeta) existing?.serverTimezone.orEmpty() else "",
                    includedGroupsJson = s.includedGroupsJson,
                    manualExpiryEpochSec = com.dialbird.app.data.config.SourceExpiryPolicy.sanitizeEpochSec(s.manualExpiryEpochSec),
                )
            )
        }
        if (payload.groupPrefs.isNotEmpty()) {
            db.groupPrefDao().upsertAll(
                payload.groupPrefs.map { GroupPrefEntity(it.groupKey, it.hidden, it.sortOrder) }
            )
        }
        if (payload.resetChannelPrefIds.isNotEmpty()) {
            for (chunk in payload.resetChannelPrefIds.distinct().chunked(450)) {
                db.channelPrefDao().deleteByIds(chunk)
            }
        }
        if (payload.channelPrefs.isNotEmpty()) {
            db.channelPrefDao().upsertAll(
                payload.channelPrefs.map { c: BackupChannelPrefEntry ->
                    ChannelPrefEntity(
                        channelId = c.channelId,
                        hidden = c.hidden,
                        customEpgTvgId = c.customEpgTvgId,
                        epgOffsetMinutes = c.epgOffsetMinutes.coerceIn(-720, 720),
                        preferredVideoDecoder = c.preferredVideoDecoder,
                        preferredAudioMode = c.preferredAudioMode,
                        audioOffsetMs = c.audioOffsetMs.coerceIn(-1000, 1000),
                        customSortOrder = c.customSortOrder,
                        customTitle = c.customTitle?.trim()?.take(80)?.takeIf { it.isNotEmpty() },
                        customGroup = c.customGroup?.trim()?.take(60)?.takeIf { it.isNotEmpty() },
                        backupChannelId = c.backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != c.channelId },
                    )
                }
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
                val effectiveUrl = e.epgUrl.trim().ifBlank {
                    if (!payload.includesCredentials) prevUrl else ""
                }
                if (effectiveUrl.isBlank()) return@mapNotNull null
                val sameUrl = prevUrl == effectiveUrl
                ExtraEpgSourceEntity(
                    id = e.id,
                    name = e.name.trim().take(64).ifBlank { str(R.string.settings_extra_epg_default_name) },
                    epgUrl = "",
                    enabled = e.enabled,
                    etag = if (sameUrl) existing?.etag else null,
                    lastSyncEpochSec = if (sameUrl) existing?.lastSyncEpochSec ?: 0L else 0L,
                    programCount = if (sameUrl) existing?.programCount ?: 0 else 0,
                    lastError = null,
                )
            }
            if (restoredExtras.isNotEmpty()) {
                db.extraEpgSourceDao().upsertAll(restoredExtras)
            }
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
        if (payload.favoriteChannelIds.isNotEmpty()) {
            db.favoriteDao().upsertAll(
                payload.favoriteChannelIds.mapIndexed { idx, cid ->
                    FavoriteChannelEntity(cid, System.currentTimeMillis() / 1000L, idx)
                }
            )
        }
    }

    @Volatile
    private var savedRecordingOpen: Boolean = false
    private var toastSeq: Long = 0L
    private var toastDismissPaused: Boolean = false

    fun setToastDismissPaused(paused: Boolean) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            toastDismissPaused = paused
            val activeToast = _toastState.value
            if (!paused && activeToast != null) {
                val seq = toastSeq
                val durationMs = if (activeToast.action != null) 4_000L else 2_500L
                toastJob?.cancel()
                toastJob = viewModelScope.launch(Dispatchers.Main.immediate) {
                    delay(durationMs)
                    if (!toastDismissPaused && toastSeq == seq) {
                        _toastState.value = null
                    }
                }
            }
        }
    }

    fun showToast(msg: String, action: ToastAction? = null) {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            toastJob?.cancel()
            toastDismissPaused = false
            val seq = ++toastSeq
            _toastState.value = ToastState(msg, action)
            val durationMs = if (action != null) 6_000L else 3_200L
            toastJob = viewModelScope.launch(Dispatchers.Main.immediate) {
                delay(durationMs)
                if (!toastDismissPaused && toastSeq == seq) {
                    _toastState.value = null
                }
            }
        }
    }

    fun invokeToastAction() {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val act = _toastState.value?.action ?: return@launch
            toastJob?.cancel()
            toastDismissPaused = false
            toastSeq++
            _toastState.value = null
            act.onAction()
        }
    }

    fun dismissToast() {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            toastJob?.cancel()
            toastDismissPaused = false
            toastSeq++
            _toastState.value = null
        }
    }

    fun completeAfrResyncPauseNow() {
        if (!pausedByAfrResync) return
        afrResyncJob?.cancel()
        afrResyncJob = null
        pausedByAfrResync = false
        val liveSlot = playerPool.getSlot(0) ?: return
        if (_uiState.value.singlePlayer.isSinglePlayerOpen && liveSlot.currentChannelId.isNotEmpty()) {
            resumeSinglePlayerIfPaused()
        }
    }

    fun applyAfrResyncPause(delayMs: Int) {
        val waitMs = delayMs.coerceIn(0, 3000).toLong()
        if (waitMs <= 0L) return
        val slot = playerPool.getSlot(0) ?: return
        val player = slot.player
        val expectedGen = slot.prepGen
        val expectedCh = slot.currentChannelId
        if ((!player.playWhenReady && !pausedByAfrResync) || (_uiState.value.singlePlayer.isPaused && !pausedByAfrResync)) return
        afrResyncJob?.cancel()
        pausedByAfrResync = true
        if (player.playWhenReady) {
            player.pause()
        }
        afrResyncJob = viewModelScope.launch {
            delay(waitMs)
            if (!pausedByAfrResync) return@launch
            pausedByAfrResync = false
            val liveSlot = playerPool.getSlot(0) ?: return@launch
            if (liveSlot.prepGen == expectedGen &&
                liveSlot.currentChannelId == expectedCh &&
                _uiState.value.singlePlayer.isSinglePlayerOpen
            ) {
                resumeSinglePlayerIfPaused()
            }
        }
    }

    fun onForegroundStart() {
        isHostForeground = true
        syncForegroundReminderHandler()
        val wasBgAudio = backgroundLiveAudioActive
        backgroundLiveAudioActive = false
        val effectiveLang = readEffectiveLanguageTag()
        if (effectiveLang != _uiState.value.appLanguageTag) {
            _uiState.update { cur -> cur.copy(appLanguageTag = effectiveLang) }
            if (!_uiState.value.isSyncing) {
                val cur = _uiState.value
                _syncStatusText.value = computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size)
            }
        }
        lanOnboardingServer.setDefaultLanguage(
            effectiveLang.ifEmpty { DialbirdLocales.activeLocale(getApplication()).toLanguageTag() }
        )
        viewModelScope.launch {
            RecordingScheduler.reconcile(getApplication())
            ReminderScheduler.rescheduleAll(getApplication())
        }
        rebuildEpgAndSportsIndex()
        val st = _uiState.value
        setSportsForeground(!st.isInPictureInPictureMode)
        if (!st.isInPictureInPictureMode) startReminderWatcher()
        val sp = st.singlePlayer
        if (sp.isSinglePlayerOpen && wasBgAudio) {
            // Stream stayed alive in handheld background audio; restore video surface smoothly.
            if (!sp.isLiveStream) startWatchProgressTracker()
        } else if (sp.isSinglePlayerOpen && pausedByBackgroundStop) {
            pausedByBackgroundStop = false
            val resumeJf = (activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
                ?.takeIf { !st.cast.isConnectingOrConnected }
            if (resumeJf != null) {
                val resumePos = jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                    ?: resumeJf.item.resumePositionMs.takeIf { it > 0L }
                    ?: C.TIME_UNSET
                jellyfinBackgroundResumePosMs = C.TIME_UNSET
                openJellyfinPlayback(
                    item = resumeJf.item,
                    nextEpisode = resumeJf.nextEpisode,
                    episodeQueue = resumeJf.episodeQueue,
                    startOver = false,
                    forceTranscode = resumeJf.usingTranscode,
                    overrideStartPositionMs = resumePos,
                )
            } else {
                resumeSinglePlayerIfPaused()
                if (!sp.isLiveStream) startWatchProgressTracker()
            }
        } else if (st.cast.isConnectingOrConnected) {
            // Keep remote Cast session active without starting local Multi-View, guide preview, or auto-resume.
            backgroundGuidePreviewChannelId = null
        } else if (st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isNotEmpty()) {
            assignMultiViewChannels(st.multiView.tileChannels)
        } else if (st.activeSection == NavSection.TV_GUIDE && st.previewInGuide && backgroundGuidePreviewChannelId != null) {
            val prevId = backgroundGuidePreviewChannelId
            backgroundGuidePreviewChannelId = null
            val ch = st.allEnabledChannels.firstOrNull { it.channelId == prevId }
            if (ch != null) previewChannelInGuide(ch)
        } else {
            backgroundGuidePreviewChannelId = null
            maybeExecutePendingDeepLink()
            maybeAutoResumeLastChannel(st.visibleChannels)
        }
        maybeExecutePendingDeepLink()
    }

    fun onBackgroundStop(keepLiveAudioAlive: Boolean = false) {
        parentSession++
        isHostForeground = false
        syncForegroundReminderHandler()
        persistActiveNonLiveProgress(includeJellyfin = _uiState.value.cast.isConnected)
        val bgPosMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L }
        if (activeTarget is ActivePlaybackTarget.JellyfinItemTarget && bgPosMs != null && bgPosMs > 0L) {
            jellyfinBackgroundResumePosMs = bgPosMs
        }
        cancelPendingJellyfinPlaybackPlan()
        stopActiveJellyfinSessionIfNeeded(
            target = if (!_uiState.value.cast.isConnected) activeTarget else null,
            posMs = bgPosMs,
            isPaused = true,
        )
        watchProgressJob?.cancel()
        watchProgressJob = null
        if (_uiState.value.parent.unlocked) lockParentalControls()
        epgReloadJob?.cancel()
        setSportsForeground(false)
        reminderTickerJob?.cancel()
        dismissReminderBanner(acknowledge = false)
        stopLanOnboarding()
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
                backgroundLiveAudioActive = true
                pausedByBackgroundStop = false
                if (wasAfrPaused) {
                    playerPool.getSlot(0)?.player?.play()
                }
            } else {
                backgroundLiveAudioActive = false
                MediaPlaybackService.stop(getApplication())
                val slot = playerPool.getSlot(0)
                if (slot != null) {
                    val player = slot.player
                    pausedByBackgroundStop = (player.playWhenReady || wasAfrPaused) &&
                        (state.singlePlayer.errorMessage == null || wasRecovering) &&
                        (player.playbackState != Player.STATE_ENDED || wasRecovering)
                    playerPool.stopStream(slot, clearItems = false)
                } else {
                    pausedByBackgroundStop = !state.cast.isConnectingOrConnected &&
                        !state.singlePlayer.isPaused &&
                        (state.singlePlayer.errorMessage == null || wasRecovering)
                }
            }
            releaseMultiViewSlotsOnly()
        } else {
            backgroundLiveAudioActive = false
            MediaPlaybackService.stop(getApplication())
            backgroundGuidePreviewChannelId = state.guidePreviewChannelId
            stopGuidePreview()
            releaseMultiViewSlotsOnly()
            playerPool.releaseAll()
        }
    }

    // ==================== OPTIONAL ON-DEMAND VOD (IPTV + JELLYFIN) ====================

    private fun getOrCreateIptvVodRepo(): IptvVodRepository {
        return iptvVodRepoInstance ?: synchronized(this) {
            iptvVodRepoInstance ?: IptvVodRepository(getApplication(), httpClient).also { iptvVodRepoInstance = it }
        }
    }

    private fun getOrCreateJellyfinClient(): JellyfinClient {
        return jellyfinClientInstance ?: synchronized(this) {
            jellyfinClientInstance ?: JellyfinClient().also { jellyfinClientInstance = it }
        }
    }

    private fun jellyfinDeviceName(): String {
        val model = Build.MODEL.orEmpty().trim()
        return if (model.isNotEmpty()) "Dialbird ($model)" else "Dialbird Android"
    }

    private fun jellyfinConfigToUiState(cfg: JellyfinConfig, prev: JellyfinUiState = JellyfinUiState()): JellyfinUiState {
        return prev.copy(
            enabled = cfg.enabled,
            isConfigured = cfg.isConfigured,
            serverUrl = cfg.serverUrl,
            serverName = cfg.serverName,
            username = cfg.username,
            maxStreamingBitrateBps = cfg.maxStreamingBitrateBps,
        )
    }

    private fun syncJellyfinArtworkAuth(cfg: JellyfinConfig) {
        if (!cfg.isConfigured) {
            IptvHttpClient.clearJellyfinArtworkAuth()
            return
        }
        val origin = cfg.serverUrl.trim().toHttpUrlOrNull() ?: run {
            IptvHttpClient.clearJellyfinArtworkAuth()
            return
        }
        val authHeader = JellyfinClient.buildAuthorizationHeader(
            deviceName = jellyfinDeviceName(),
            deviceId = cfg.deviceId.ifBlank { "dialbird" },
            token = cfg.accessToken,
        )
        IptvHttpClient.setJellyfinArtworkAuth(origin, authHeader)
    }

    fun jellyfinServerOrigin(): okhttp3.HttpUrl? {
        val url = _uiState.value.jellyfin.serverUrl.trim()
        if (!_uiState.value.jellyfin.isConfigured || url.isEmpty()) return null
        return url.toHttpUrlOrNull()
    }

    fun setIptvVodEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("iptv_vod_enabled", enabled).apply()
        if (!enabled) {
            iptvVodLoadJob?.cancel()
            iptvVodLoadJob = null
            iptvVodDetailJob?.cancel()
            iptvVodDetailJob = null
            iptvVodRepoInstance?.clearAll()
            iptvVodRepoInstance = null
            if (activeTarget is ActivePlaybackTarget.IptvVodItem) {
                closeSinglePlayer()
            }
            stopCastPlaybackIfMatches { it is ActivePlaybackTarget.IptvVodItem }
        }
        _uiState.update { cur ->
            val updated = cur.copy(
                iptvVodEnabled = enabled,
                iptvVod = if (enabled) cur.iptvVod else IptvVodUiState(),
            )
            val nextSection = if (updated.activeSection == NavSection.VOD_LIBRARY && !updated.showOnDemandTab) {
                NavSection.TV_GUIDE
            } else {
                updated.activeSection
            }
            updated.copy(activeSection = nextSection)
        }
    }

    fun selectOnDemandSource(sourceKey: String) {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        _uiState.update { it.copy(selectedOnDemandSourceKey = sourceKey) }
        if (sourceKey == "jellyfin") {
            if (st.jellyfin.isConfigured && (st.jellyfin.views.isEmpty() || jellyfinHomeStale) && !st.jellyfin.isLoadingHome) {
                loadJellyfinHome(forceRefresh = false)
            }
        } else {
            selectIptvVodSource(sourceKey)
        }
    }

    fun ensureOnDemandTabLoaded() {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        val desiredKey = st.selectedOnDemandSourceKey.takeIf { key ->
            (key == "jellyfin" && st.jellyfin.isConfigured) ||
                (st.iptvVodEnabled && st.vodCapableSources.any { it.id == key })
        } ?: when {
            st.jellyfin.isConfigured -> "jellyfin"
            st.iptvVodEnabled -> st.vodCapableSources.firstOrNull()?.id.orEmpty()
            else -> ""
        }
        if (desiredKey.isEmpty()) return
        if (desiredKey != st.selectedOnDemandSourceKey) {
            _uiState.update { it.copy(selectedOnDemandSourceKey = desiredKey) }
        }
        if (desiredKey == "jellyfin") {
            if ((jellyfinHomeStale || (st.jellyfin.views.isEmpty() && st.jellyfin.resumeItems.isEmpty() && st.jellyfin.latestItems.isEmpty())) &&
                !st.jellyfin.isLoadingHome
            ) {
                loadJellyfinHome(forceRefresh = false)
            }
        } else {
            val curVod = st.iptvVod
            if (curVod.selectedSourceId != desiredKey || (curVod.categories.isEmpty() && !curVod.isLoadingCategories)) {
                selectIptvVodSource(desiredKey)
            }
        }
    }

    // ---- Lazy IPTV Provider VOD ----

    fun selectIptvVodSource(sourceId: String) {
        val st = _uiState.value
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays)) return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val kind = st.iptvVod.selectedKind
        _uiState.update { cur ->
            cur.copy(
                selectedOnDemandSourceKey = sourceId,
                iptvVod = IptvVodUiState(
                    selectedSourceId = sourceId,
                    selectedKind = kind,
                    isLoadingCategories = true,
                ),
            )
        }
        loadIptvVodCategoriesInternal(source, kind, forceRefresh = false)
    }

    fun selectIptvVodKind(kind: VodKind) {
        val st = _uiState.value
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays)) return
        val sourceId = st.iptvVod.selectedSourceId ?: st.vodCapableSources.firstOrNull()?.id ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        _uiState.update { cur ->
            cur.copy(
                iptvVod = cur.iptvVod.copy(
                    selectedSourceId = sourceId,
                    selectedKind = kind,
                    categories = emptyList(),
                    selectedCategoryId = null,
                    items = emptyList(),
                    currentPage = 1,
                    hasMorePages = false,
                    truncated = false,
                    searchQuery = "",
                    isLoadingCategories = true,
                    isLoadingItems = false,
                    errorMessage = null,
                    selectedDetail = null,
                ),
            )
        }
        loadIptvVodCategoriesInternal(source, kind, forceRefresh = false)
    }

    fun refreshActiveOnDemand() {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        if (st.selectedOnDemandSourceKey == "jellyfin" || (st.selectedOnDemandSourceKey.isEmpty() && st.jellyfin.isConfigured)) {
            loadJellyfinHome(forceRefresh = true)
            return
        }
        val sourceId = st.iptvVod.selectedSourceId ?: st.vodCapableSources.firstOrNull()?.id ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        iptvVodRepoInstance?.clearSource(sourceId)
        _uiState.update { cur ->
            cur.copy(iptvVod = cur.iptvVod.copy(isLoadingCategories = true, errorMessage = null))
        }
        loadIptvVodCategoriesInternal(source, st.iptvVod.selectedKind, forceRefresh = true)
    }

    private fun loadIptvVodCategoriesInternal(source: PlaylistSourceEntity, kind: VodKind, forceRefresh: Boolean) {
        iptvVodLoadJob?.cancel()
        val repo = getOrCreateIptvVodRepo()
        iptvVodLoadJob = viewModelScope.launch {
            val defaultUa = _uiState.value.defaultUserAgent
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getCategories(source, secrets, kind, defaultUa, forceRefresh = forceRefresh)
                    }
                }
            }
            val afterSt = _uiState.value
            if (!afterSt.iptvVodEnabled || (afterSt.parent.restricted && afterSt.parent.lockReplays)) return@launch
            result.onSuccess { rawCats ->
                val cats = rawCats.distinctBy { it.id }
                    .filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, _uiState.value.parent) }
                val firstCat = cats.firstOrNull()
                _uiState.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            categories = cats,
                            selectedCategoryId = firstCat?.id,
                            isLoadingCategories = false,
                            errorMessage = null,
                        ),
                    )
                }
                if (firstCat != null) {
                    selectIptvVodCategory(firstCat.id, firstCat.name)
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                _uiState.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            isLoadingCategories = false,
                            errorMessage = err.message ?: str(R.string.vod_err_load_failed),
                        ),
                    )
                }
            }
        }
    }

    fun selectIptvVodCategory(categoryId: String, categoryName: String) {
        val st = _uiState.value
        if (!st.iptvVodEnabled || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(categoryName, st.parent)))) return
        val sourceId = st.iptvVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val kind = st.iptvVod.selectedKind
        val query = st.iptvVod.searchQuery
        _uiState.update { cur ->
            cur.copy(
                iptvVod = cur.iptvVod.copy(
                    selectedCategoryId = categoryId,
                    items = emptyList(),
                    currentPage = 1,
                    hasMorePages = false,
                    truncated = false,
                    isLoadingItems = true,
                    errorMessage = null,
                ),
            )
        }
        loadIptvVodItemsPageInternal(source, kind, categoryId, categoryName, page = 1, searchQuery = query, append = false)
    }

    fun updateIptvVodSearchQuery(query: String) {
        val st = _uiState.value
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays)) return
        val curVod = st.iptvVod
        _uiState.update { it.copy(iptvVod = it.iptvVod.copy(searchQuery = query)) }
        val sourceId = curVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val catId = curVod.selectedCategoryId ?: return
        val catName = curVod.categories.firstOrNull { it.id == catId }?.name.orEmpty()
        if (!com.dialbird.app.data.config.ParentalGate.allowsVodCategory(catName, st.parent)) return
        loadIptvVodItemsPageInternal(source, curVod.selectedKind, catId, catName, page = 1, searchQuery = query, append = false)
    }

    fun loadMoreIptvVodItems() {
        val st = _uiState.value
        val curVod = st.iptvVod
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays) || curVod.isLoadingItems || !curVod.hasMorePages) return
        val sourceId = curVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val catId = curVod.selectedCategoryId ?: return
        val catName = curVod.categories.firstOrNull { it.id == catId }?.name.orEmpty()
        if (!com.dialbird.app.data.config.ParentalGate.allowsVodCategory(catName, st.parent)) return
        _uiState.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingItems = true)) }
        loadIptvVodItemsPageInternal(
            source = source,
            kind = curVod.selectedKind,
            categoryId = catId,
            categoryName = catName,
            page = curVod.currentPage + 1,
            searchQuery = curVod.searchQuery,
            append = true,
        )
    }

    private fun loadIptvVodItemsPageInternal(
        source: PlaylistSourceEntity,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        page: Int,
        searchQuery: String,
        append: Boolean,
    ) {
        iptvVodLoadJob?.cancel()
        val repo = getOrCreateIptvVodRepo()
        iptvVodLoadJob = viewModelScope.launch {
            val defaultUa = _uiState.value.defaultUserAgent
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getItems(
                            source = source,
                            secrets = secrets,
                            kind = kind,
                            categoryId = categoryId,
                            categoryName = categoryName,
                            page = page,
                            searchQuery = searchQuery,
                            globalDefaultUserAgent = defaultUa,
                        )
                    }
                }
            }
            val postSt = _uiState.value
            if (!postSt.iptvVodEnabled || (postSt.parent.restricted && (postSt.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(categoryName, postSt.parent)))) return@launch
            result.onSuccess { pageRes ->
                val filteredItems = pageRes.items.filter { item ->
                    com.dialbird.app.data.config.ParentalGate.allowsVodCategory(
                        item.categoryName.ifBlank { categoryName },
                        _uiState.value.parent,
                    )
                }
                _uiState.update { cur ->
                    val merged = if (append) (cur.iptvVod.items + filteredItems).distinctBy { it.id } else filteredItems.distinctBy { it.id }
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            items = merged,
                            currentPage = page,
                            hasMorePages = pageRes.hasMore,
                            truncated = pageRes.truncated,
                            isLoadingItems = false,
                            errorMessage = null,
                        ),
                    )
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                _uiState.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            isLoadingItems = false,
                            errorMessage = err.message ?: str(R.string.vod_err_load_failed),
                        ),
                    )
                }
            }
        }
    }

    private fun resolveVodCategoryName(item: VodCatalogItem, st: MainUiState): String =
        item.categoryName
            .ifBlank { st.iptvVod.selectedDetail?.item?.takeIf { it.id == item.id }?.categoryName.orEmpty() }
            .ifBlank { st.iptvVod.categories.firstOrNull { it.id == item.categoryId || it.id == st.iptvVod.selectedCategoryId }?.name.orEmpty() }

    fun openIptvVodDetail(item: VodCatalogItem) {
        val st = _uiState.value
        val effectiveCategory = resolveVodCategoryName(item, st)
        if (!st.iptvVodEnabled || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(effectiveCategory, st.parent)))) {
            return
        }
        val normalizedItem = if (item.categoryName == effectiveCategory) item else item.copy(categoryName = effectiveCategory)
        val source = st.vodCapableSources.firstOrNull { it.id == item.sourceId } ?: return
        _uiState.update { cur ->
            cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = VodDetailInfo(item = normalizedItem), isLoadingDetail = true))
        }
        iptvVodDetailJob?.cancel()
        val repo = getOrCreateIptvVodRepo()
        iptvVodDetailJob = viewModelScope.launch {
            val defaultUa = _uiState.value.defaultUserAgent
            val detail = withContext(Dispatchers.IO) {
                try {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getDetail(source, secrets, normalizedItem, defaultUa)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    VodDetailInfo(item = normalizedItem)
                }
            }
            val finalCategory = detail.item.categoryName.ifBlank { effectiveCategory }
            val normalizedDetail = if (detail.item.categoryName == finalCategory) {
                detail
            } else {
                detail.copy(item = detail.item.copy(categoryName = finalCategory))
            }
            val afterDetailSt = _uiState.value
            if (!afterDetailSt.iptvVodEnabled || (afterDetailSt.parent.restricted && (afterDetailSt.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(finalCategory, afterDetailSt.parent)))) {
                return@launch
            }
            _uiState.update { cur ->
                if (cur.iptvVod.selectedDetail?.item?.id == item.id) {
                    cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = normalizedDetail, isLoadingDetail = false))
                } else {
                    cur
                }
            }
        }
    }

    fun dismissIptvVodDetail() {
        iptvVodDetailJob?.cancel()
        iptvVodDetailJob = null
        _uiState.update { cur -> cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = null, isLoadingDetail = false)) }
    }

    fun openIptvVodPlayback(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        nextEpisode: VodEpisodeItem? = null,
        episodeQueue: List<VodEpisodeItem> = emptyList(),
        startOver: Boolean = false,
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) {
        val st = _uiState.value
        val effectiveCategory = resolveVodCategoryName(item, st)
        if (!st.iptvVodEnabled || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(effectiveCategory, st.parent)))) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val normalizedItem = if (item.categoryName == effectiveCategory) item else item.copy(categoryName = effectiveCategory)
        val itemId = episode?.id ?: item.id
        val resumePosMs = when {
            startOver -> C.TIME_UNSET
            overrideStartPositionMs != C.TIME_UNSET && overrideStartPositionMs > 0L -> overrideStartPositionMs
            else -> resolveResumablePositionMs(PlaybackProgressEntity.buildKey("iptv_vod", itemId))
                .takeIf { it != C.TIME_UNSET }
                ?: resolveResumablePositionMs(PlaybackProgressEntity.buildKey("vod", itemId))
        }
        val effectiveQueue = episodeQueue.ifEmpty {
            st.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
        }
        val target = ActivePlaybackTarget.IptvVodItem(
            item = normalizedItem,
            episode = episode,
            nextEpisode = nextEpisode,
            episodeQueue = effectiveQueue,
        )
        val castState = st.cast
        if (castState.isConnected) {
            requestCastForTarget(target, if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs)
            return
        }
        if (castState.connectionState == CastConnectionState.CONNECTING) {
            pendingCastTarget = target
            pendingCastStartPosMs = if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs
            return
        }

        persistActiveNonLiveProgress(includeJellyfin = false)
        stopActiveJellyfinSessionIfNeeded()
        cancelPendingJellyfinPlaybackPlan()
        castToLocalHandoffJob?.cancel()
        watchProgressJob?.cancel()
        zapDebounceJob?.cancel()
        errorRecoveryJob?.cancel()
        stallWatchdogJob?.cancel()
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        pausedByAfrResync = false
        promotedMultiViewSnapshot = null
        releaseMultiViewPlayers()
        singleSessionTriedChannelIds.clear()
        activeTarget = target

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
                    hasNextEpisode = nextEpisode != null,
                    nextEpisodeTitle = nextEpisode?.let { "S${it.seasonNumber}E${it.episodeNumber} · ${it.title}" }.orEmpty(),
                    isBuffering = true,
                    errorCode = PlaybackErrorCode.NONE,
                    playbackSpeed = 1.0f,
                    aspectMode = cur.singlePlayer.aspectMode,
                ),
            )
        }
        _subtitleCues.value = emptyList()
        savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
        startIptvVodPlayback(
            target = target,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            resumePlayback = true,
            initialStartPositionMs = resumePosMs,
        )
    }

    private fun iptvVodRequest(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        useBackupDns: Boolean = false,
    ): ResolvedPlaybackRequest? {
        val source = _uiState.value.sources.firstOrNull { it.id == item.sourceId && it.enabled } ?: return null
        val secrets = withPlaybackSecrets(source.id) { it } ?: return null
        val req = getOrCreateIptvVodRepo().resolvePlayback(
            source = source,
            secrets = secrets,
            item = item,
            episode = episode,
            globalDefaultUserAgent = _uiState.value.defaultUserAgent,
            useBackupDns = useBackupDns,
        )
        return req.copy(quota = _uiState.value.quotaFor(source.id))
    }

    private fun startIptvVodPlayback(
        target: ActivePlaybackTarget.IptvVodItem,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        resume: Boolean = true,
        resumePlayback: Boolean? = null,
        initialStartPositionMs: Long = C.TIME_UNSET,
    ) {
        if (!isHostForeground) return
        val req = iptvVodRequest(target.item, target.episode, useBackupDns) ?: run {
            _uiState.update { cur ->
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        isBuffering = false,
                        errorMessage = str(R.string.err_source_creds_unavailable),
                        errorCode = PlaybackErrorCode.UNAVAILABLE,
                    ),
                )
            }
            return
        }
        val itemId = target.episode?.id ?: target.item.id
        val previous = playerPool.getSlot(0)?.takeIf { resume && !it.isLiveStream && it.currentChannelId == itemId }
        val startPosition = previous?.player?.currentPosition?.takeIf { it > 0L } ?: initialStartPositionMs
        val wantPlay = resumePlayback ?: previous?.player?.takeIf { it.mediaItemCount > 0 }?.playWhenReady ?: true
        val cfg = currentEngineConfig(channelId = null)
        playerPool.setFocusedAudioSlot(0)
        val slot = playerPool.getOrCreateSlot(
            slotIndex = 0,
            isMultiView = false,
            preferExtensionAudio = preferExtAudio,
            config = cfg,
            isLiveContent = false,
            enableMediaSession = true,
        )
        playerPool.applyLiveSettings(0, cfg, _uiState.value.singlePlayer.aspectMode)
        slot.backupDnsAttempted = useBackupDns
        playerPool.playStream(
            slot = slot,
            channelId = itemId,
            request = req,
            isLive = false,
            forcedFormat = forcedFormat,
            playWhenReady = wantPlay,
            startPositionMs = startPosition,
            isVodReplay = true,
            bypassVodDiskCache = true,
        )
        val speed = _uiState.value.singlePlayer.playbackSpeed
        if (speed != 1.0f) playerPool.setPlaybackSpeed(0, speed)
        restartStallWatchdog(slot.prepGen)
        if (wantPlay) startWatchProgressTracker()
    }

    // ---- Optional Jellyfin Media Server ----

    fun startJellyfinQuickConnect(rawServerUrl: String) {
        jellyfinQuickConnectJob?.cancel()
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        val attemptGen = jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = jellyfinCredentialGen.get()
        _uiState.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    authBusy = true,
                    authError = null,
                    quickConnectCode = "",
                    quickConnectSecret = "",
                    quickConnectPolling = false,
                ),
            )
        }
        jellyfinQuickConnectJob = viewModelScope.launch {
            val normalizedUrl = runCatching { JellyfinClient.normalizeServerUrl(rawServerUrl) }.getOrElse { err ->
                _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = err.message ?: str(R.string.jellyfin_err_invalid_url))) }
                return@launch
            }
            val existingDeviceId = withContext(Dispatchers.IO) { runCatching { secretStore.getJellyfinConfig().deviceId }.getOrDefault("") }
                .ifBlank { JellyfinClient.generateDeviceId() }
            val devName = jellyfinDeviceName()
            val client = getOrCreateJellyfinClient()
            val initResult = withContext(Dispatchers.IO) {
                runCatching {
                    val (info, canonicalUrl) = client.probeServerCanonical(normalizedUrl)
                    val enabled = client.isQuickConnectEnabled(canonicalUrl)
                    if (!enabled) throw IllegalStateException(str(R.string.jellyfin_err_quick_connect_disabled))
                    val qc = client.initiateQuickConnect(canonicalUrl, existingDeviceId, devName)
                    Triple(info, canonicalUrl, qc)
                }
            }
            val (serverInfo, canonicalUrl, qcState) = initResult.getOrElse { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                _uiState.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = err.message ?: str(R.string.jellyfin_err_connect_failed)))
                }
                return@launch
            }
            _uiState.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        serverUrl = canonicalUrl,
                        serverName = serverInfo.serverName,
                        quickConnectCode = qcState.code,
                        quickConnectSecret = qcState.secret,
                        quickConnectPolling = true,
                        authBusy = false,
                        authError = null,
                    ),
                )
            }
            val deadlineMs = SystemClock.elapsedRealtime() + 180_000L
            while (isActive && SystemClock.elapsedRealtime() < deadlineMs) {
                delay(3_000L)
                val poll = withContext(Dispatchers.IO) {
                    runCatching { client.pollQuickConnect(canonicalUrl, qcState.secret, existingDeviceId, devName) }
                }.getOrNull() ?: continue
                if (poll.authenticated) {
                    val authRes = withContext(Dispatchers.IO) {
                        runCatching { client.authenticateWithQuickConnect(canonicalUrl, qcState.secret, existingDeviceId, devName) }
                    }
                    authRes.onSuccess { auth ->
                        try {
                            saveJellyfinSession(
                                serverUrl = canonicalUrl,
                                serverName = serverInfo.serverName,
                                auth = auth,
                                deviceId = existingDeviceId,
                                expectedCredGen = expectedCredGen,
                                expectedAuthGen = attemptGen,
                            )
                            showToast(str(R.string.jellyfin_connected_toast, serverInfo.serverName.ifBlank { auth.user.name }))
                        } catch (c: kotlinx.coroutines.CancellationException) {
                            throw c
                        } catch (err: Exception) {
                            _uiState.update { cur ->
                                cur.copy(jellyfin = cur.jellyfin.copy(quickConnectPolling = false, authError = err.message ?: str(R.string.err_source_save_failed)))
                            }
                        }
                    }.onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        _uiState.update { cur ->
                            cur.copy(jellyfin = cur.jellyfin.copy(quickConnectPolling = false, authError = err.message ?: str(R.string.jellyfin_err_auth_failed)))
                        }
                    }
                    return@launch
                }
            }
            _uiState.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        quickConnectPolling = false,
                        quickConnectCode = "",
                        quickConnectSecret = "",
                        authError = str(R.string.jellyfin_err_quick_connect_expired),
                    ),
                )
            }
        }
    }

    fun cancelJellyfinQuickConnect() {
        jellyfinAuthAttemptGen.incrementAndGet()
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        _uiState.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    quickConnectCode = "",
                    quickConnectSecret = "",
                    quickConnectPolling = false,
                    authBusy = false,
                    authError = null,
                ),
            )
        }
    }

    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) {
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        val attemptGen = jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = jellyfinCredentialGen.get()
        _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(authBusy = true, authError = null)) }
        jellyfinPasswordAuthJob = viewModelScope.launch {
            val res = runCatching {
                connectJellyfinFromPhone(
                    rawServerUrl = rawServerUrl,
                    username = username,
                    password = password,
                    expectedCredGen = expectedCredGen,
                    expectedAuthGen = attemptGen,
                )
            }
            res.onSuccess { msg ->
                showToast(msg)
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                _uiState.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = err.message ?: str(R.string.jellyfin_err_auth_failed)))
                }
            }
        }
    }

    private suspend fun connectJellyfinFromPhone(
        rawServerUrl: String,
        username: String,
        password: String,
        expectedCredGen: Long,
        expectedAuthGen: Long,
    ): String {
        val normalizedUrl = JellyfinClient.normalizeServerUrl(rawServerUrl)
        val cleanUser = username.trim()
        require(cleanUser.isNotEmpty()) { str(R.string.jellyfin_err_username_required) }
        val existingDeviceId = withContext(Dispatchers.IO) { secretStore.getJellyfinConfig().deviceId }
            .ifBlank { JellyfinClient.generateDeviceId() }
        val devName = jellyfinDeviceName()
        val client = getOrCreateJellyfinClient()
        val (serverInfo, canonicalUrl, auth) = withContext(Dispatchers.IO) {
            val (info, resolvedUrl) = client.probeServerCanonical(normalizedUrl)
            val a = client.authenticateByName(resolvedUrl, cleanUser, password, existingDeviceId, devName)
            Triple(info, resolvedUrl, a)
        }
        saveJellyfinSession(
            serverUrl = canonicalUrl,
            serverName = serverInfo.serverName,
            auth = auth,
            deviceId = existingDeviceId,
            expectedCredGen = expectedCredGen,
            expectedAuthGen = expectedAuthGen,
        )
        return str(R.string.jellyfin_connected_toast, serverInfo.serverName.ifBlank { cleanUser })
    }

    private suspend fun saveJellyfinSession(
        serverUrl: String,
        serverName: String,
        auth: com.dialbird.app.jellyfin.JellyfinAuthResult,
        deviceId: String,
        expectedCredGen: Long,
        expectedAuthGen: Long,
    ) {
        val committed = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            configMutex.withLock {
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                if (jellyfinCredentialGen.get() != expectedCredGen || jellyfinAuthAttemptGen.get() != expectedAuthGen) {
                    return@withLock null
                }
                val prev = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                val updated = JellyfinConfig(
                    enabled = true,
                    serverUrl = serverUrl,
                    serverName = serverName.ifBlank { serverUrl },
                    serverId = auth.serverId,
                    userId = auth.user.id,
                    username = auth.user.name,
                    accessToken = auth.accessToken,
                    deviceId = deviceId,
                    maxStreamingBitrateBps = prev.maxStreamingBitrateBps,
                )
                secretStore.setJellyfinConfig(updated)
                refreshActiveConfiguredSecrets()
                val committedCredGen = jellyfinCredentialGen.incrementAndGet()
                jellyfinSessionGen.incrementAndGet()
                updated to committedCredGen
            }
        } ?: throw kotlinx.coroutines.CancellationException("Jellyfin authentication attempt was cancelled or superseded")
        val (next, committedCredGen) = committed
        jellyfinClientInstance?.clearCache()
        withContext(Dispatchers.Main.immediate) {
            if (jellyfinCredentialGen.get() != committedCredGen) return@withContext
            // Always flush and rotate the Jellyfin image loader on fresh login/reconnect so stale/poisoned artwork caches clear.
            IptvHttpClient.shutdownJellyfinImageLoader(getApplication())
            syncJellyfinArtworkAuth(next)
            _uiState.update { cur ->
                cur.copy(
                    jellyfin = jellyfinConfigToUiState(
                        next,
                        JellyfinUiState(sessionRevision = cur.jellyfin.sessionRevision + 1),
                    ),
                )
            }
        }
    }

    fun setJellyfinMaxBitrateBps(bitrateBps: Int) {
        val preset = JellyfinQualityPreset.fromBitrateBps(bitrateBps)
        viewModelScope.launch {
            val updated = try {
                withContext(Dispatchers.IO) {
                    configMutex.withLock {
                        val cur = secretStore.getJellyfinConfig()
                        val next = cur.copy(maxStreamingBitrateBps = preset.maxBitrateBps)
                        secretStore.setJellyfinConfig(next)
                        next
                    }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Exception) {
                showToast(str(R.string.err_source_save_failed))
                return@launch
            }
            _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(maxStreamingBitrateBps = updated.maxStreamingBitrateBps)) }
            val activeJf = activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
            if (activeJf != null && _uiState.value.singlePlayer.isSinglePlayerOpen && !_uiState.value.cast.isConnected) {
                val slotPlayer = playerPool.getSlot(0)?.player
                val rawPosMs = slotPlayer?.currentPosition
                val restartAtZero = slotPlayer?.playbackState == Player.STATE_READY && rawPosMs == 0L
                openJellyfinPlayback(
                    item = activeJf.item,
                    nextEpisode = activeJf.nextEpisode,
                    episodeQueue = activeJf.episodeQueue,
                    startOver = restartAtZero,
                    forceTranscode = preset.maxBitrateBps > 0,
                    overrideStartPositionMs = rawPosMs?.takeIf { it > 0L } ?: C.TIME_UNSET,
                )
            }
        }
    }

    private fun cancelPendingJellyfinPlaybackPlan() {
        jellyfinPlaybackPlanGen.incrementAndGet()
        jellyfinPlaybackPlanJob?.cancel()
        jellyfinPlaybackPlanJob = null
    }

    fun disconnectJellyfin() {
        val prevCastJf = activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val prevLocalJf = activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val activeJfTarget = prevCastJf ?: prevLocalJf
        val activeJfPosMs = if (prevCastJf != null) {
            castController.progress.value.positionMs.coerceAtLeast(0L)
        } else {
            playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L }
                ?: jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                ?: 0L
        }
        val clientToClear = jellyfinClientInstance
        jellyfinClientInstance = null
        jellyfinBackgroundResumePosMs = C.TIME_UNSET
        val disconnectCredGen = jellyfinCredentialGen.incrementAndGet()
        jellyfinSessionGen.incrementAndGet()
        jellyfinAuthAttemptGen.incrementAndGet()
        cancelPendingJellyfinPlaybackPlan()
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        jellyfinBrowseJob?.cancel()
        jellyfinBrowseJob = null
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        IptvHttpClient.shutdownJellyfinImageLoader(getApplication())
        if (pendingCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            cancelCastCredentialWarning()
        }
        if (prevCastJf != null) {
            disconnectCast()
        }
        if (prevLocalJf != null) {
            closeSinglePlayer()
        }
        val devName = jellyfinDeviceName()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val prevCfg = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                configMutex.withLock {
                    val cur = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    if (jellyfinCredentialGen.get() == disconnectCredGen) {
                        runCatching { secretStore.clearJellyfinConfig() }
                        refreshActiveConfiguredSecrets()
                        cur
                    } else {
                        JellyfinConfig()
                    }
                }
            }
            jellyfinReportMutex.withLock {
                if (prevCfg.isConfigured) {
                    val logoutClient = clientToClear ?: JellyfinClient()
                    if (activeJfTarget != null && activeJfTarget.plan.playSessionId.isNotBlank() &&
                        activeJfTarget.plan.playSessionId !in stoppedJellyfinSessions
                    ) {
                        if (stoppedJellyfinSessions.size >= 32) {
                            stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                        }
                        stoppedJellyfinSessions.add(activeJfTarget.plan.playSessionId)
                        runCatching {
                            logoutClient.reportPlaybackStopped(
                                config = prevCfg,
                                plan = activeJfTarget.plan,
                                positionMs = activeJfPosMs,
                                isTranscoding = activeJfTarget.usingTranscode,
                                deviceName = devName,
                            )
                        }
                    }
                    runCatching { logoutClient.logout(prevCfg, devName) }
                    runCatching { logoutClient.clearCache() }
                } else {
                    runCatching { clientToClear?.clearCache() }
                }
            }
        }
        _uiState.update { cur ->
            val updated = cur.copy(jellyfin = JellyfinUiState(sessionRevision = cur.jellyfin.sessionRevision + 1))
            val nextSection = if (updated.activeSection == NavSection.VOD_LIBRARY && !updated.showOnDemandTab) {
                NavSection.TV_GUIDE
            } else {
                updated.activeSection
            }
            updated.copy(
                activeSection = nextSection,
                selectedOnDemandSourceKey = if (cur.selectedOnDemandSourceKey == "jellyfin") "" else cur.selectedOnDemandSourceKey,
            )
        }
        showToast(str(R.string.jellyfin_disconnected_toast))
    }

    private fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState): String =
        item.libraryViewName
            .ifBlank { st.jellyfin.selectedDetailItem?.takeIf { it.id == item.id || it.id == item.seriesId }?.libraryViewName.orEmpty() }
            .ifBlank { st.jellyfin.views.firstOrNull { it.id == st.jellyfin.selectedViewId }?.name.orEmpty() }
            .ifBlank { if (st.jellyfin.views.size == 1) st.jellyfin.views[0].name else "" }

    fun loadJellyfinHome(forceRefresh: Boolean = false) {
        val st = _uiState.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        if (!forceRefresh && st.jellyfin.isLoadingHome) return
        jellyfinBrowseJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = true, homeError = null, selectedViewId = null)) }
        jellyfinBrowseJob = viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    if (!cfg.isConfigured) throw IllegalStateException(str(R.string.jellyfin_not_connected))
                    val curRules = _uiState.value.parent
                    if (jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                    if (forceRefresh) client.clearCache()
                    SyncRequests.run {
                        client.fetchHomeFeed(
                            config = cfg,
                            deviceName = jellyfinDeviceName(),
                            allowedViewPredicate = { view ->
                                com.dialbird.app.data.config.ParentalGate.allowsVodCategory(view.name, curRules)
                            },
                            tagMultiViewHomeItems = curRules.restricted && curRules.groups.isNotEmpty(),
                        )
                    }
                }
            }
            val postHomeSt = _uiState.value
            val postRules = postHomeSt.parent
            if (jellyfinSessionGen.get() != sessionGen || !postHomeSt.jellyfin.isConfigured || (postRules.restricted && postRules.lockReplays)) return@launch
            res.onSuccess { feed ->
                jellyfinHomeStale = false
                val allowedViews = feed.views.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, postRules) }
                val suppressedByPostFilter = allowedViews.size < feed.views.size
                val allowHomeItem: (JellyfinItem) -> Boolean = { item ->
                    !suppressedByPostFilter && com.dialbird.app.data.config.ParentalGate.allowsVodCategory(item.libraryViewName, postRules)
                }
                _uiState.update { cur ->
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            isLoadingHome = false,
                            homeError = null,
                            views = allowedViews,
                            resumeItems = feed.resumeItems.filter(allowHomeItem),
                            nextUpItems = feed.nextUpItems.filter(allowHomeItem),
                            latestItems = feed.latestItems.filter(allowHomeItem),
                        ),
                    )
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                _uiState.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = false, homeError = err.message ?: str(R.string.jellyfin_err_load_failed)))
                }
            }
        }
    }

    fun selectJellyfinView(viewId: String?) {
        val st = _uiState.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        if (viewId == null) {
            _uiState.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        selectedViewId = null,
                        searchQuery = "",
                        browseItems = emptyList(),
                        browseTotalCount = 0,
                        browseNextStartIndex = 0,
                        browseHasMore = false,
                    ),
                )
            }
            if (st.jellyfin.views.isEmpty()) loadJellyfinHome(false)
            return
        }
        val targetView = st.jellyfin.views.firstOrNull { it.id == viewId }
        if (st.parent.restricted && st.parent.groups.isNotEmpty() &&
            (targetView == null || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(targetView.name, st.parent))
        ) {
            return
        }
        _uiState.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    selectedViewId = viewId,
                    isLoadingItems = true,
                    homeError = null,
                    browseItems = emptyList(),
                    browseNextStartIndex = 0,
                    browseHasMore = false,
                ),
            )
        }
        fetchJellyfinBrowseItemsInternal(viewId, startIndex = 0, searchTerm = _uiState.value.jellyfin.searchQuery, append = false)
    }

    fun updateJellyfinSearchQuery(query: String) {
        val st = _uiState.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(searchQuery = query)) }
        val clean = query.trim()
        if (clean.isEmpty() && st.jellyfin.selectedViewId == null) {
            _uiState.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        browseItems = emptyList(),
                        browseTotalCount = 0,
                        browseNextStartIndex = 0,
                        browseHasMore = false,
                        isLoadingItems = false,
                    ),
                )
            }
            return
        }
        val targetParentId = st.jellyfin.selectedViewId ?: "*"
        if (targetParentId == "*" && st.parent.restricted && st.parent.groups.isNotEmpty()) {
            val anyAllowed = st.jellyfin.views.any { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, st.parent) }
            if (!anyAllowed) {
                _uiState.update { cur ->
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            browseItems = emptyList(),
                            browseTotalCount = 0,
                            browseNextStartIndex = 0,
                            browseHasMore = false,
                            isLoadingItems = false,
                        ),
                    )
                }
                return
            }
        }
        _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = true)) }
        fetchJellyfinBrowseItemsInternal(targetParentId, startIndex = 0, searchTerm = clean, append = false)
    }

    fun loadMoreJellyfinBrowseItems() {
        val st = _uiState.value
        val jf = st.jellyfin
        if (!jf.isConfigured || (st.parent.restricted && st.parent.lockReplays) || jf.isLoadingItems || !jf.browseHasMore) return
        _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = true)) }
        fetchJellyfinBrowseItemsInternal(jf.selectedViewId ?: "*", startIndex = jf.browseNextStartIndex, searchTerm = jf.searchQuery, append = true)
    }

    fun retryActiveJellyfinView() {
        val st = _uiState.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        val jf = st.jellyfin
        val cleanQuery = jf.searchQuery.trim()
        if (jf.selectedViewId != null || cleanQuery.isNotEmpty()) {
            val targetParentId = jf.selectedViewId ?: "*"
            _uiState.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        isLoadingItems = true,
                        homeError = null,
                    ),
                )
            }
            fetchJellyfinBrowseItemsInternal(
                parentId = targetParentId,
                startIndex = 0,
                searchTerm = cleanQuery,
                append = false,
            )
        } else {
            loadJellyfinHome(forceRefresh = true)
        }
    }

    private fun fetchJellyfinBrowseItemsInternal(parentId: String, startIndex: Int, searchTerm: String, append: Boolean) {
        val initialSt = _uiState.value
        val initialRules = initialSt.parent
        val knownViews = initialSt.jellyfin.views
        if (initialRules.restricted && initialRules.groups.isNotEmpty()) {
            if (parentId == "*") {
                val allowedViews = knownViews.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, initialRules) }
                if (searchTerm.isBlank() || allowedViews.isEmpty()) {
                    _uiState.update { cur ->
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                isLoadingItems = false,
                                browseItems = if (append) cur.jellyfin.browseItems else emptyList(),
                                browseHasMore = false,
                            ),
                        )
                    }
                    return
                }
            } else {
                val targetView = knownViews.firstOrNull { it.id == parentId }
                if (targetView == null || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(targetView.name, initialRules)) {
                    _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false, browseHasMore = false)) }
                    return
                }
            }
        }
        jellyfinBrowseJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        jellyfinBrowseJob = viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    val curRules = _uiState.value.parent
                    val curViews = _uiState.value.jellyfin.views
                    if (cfg.isConfigured && jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                    SyncRequests.run {
                        if (parentId == "*" && curRules.restricted && curRules.groups.isNotEmpty()) {
                            val allowedViews = curViews.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, curRules) }
                            when {
                                allowedViews.isEmpty() -> com.dialbird.app.jellyfin.JellyfinItemsPage(emptyList(), 0, 0)
                                allowedViews.size == 1 -> {
                                    val onlyView = allowedViews[0]
                                    val p = client.fetchLibraryItems(
                                        config = cfg,
                                        parentId = onlyView.id,
                                        startIndex = startIndex,
                                        limit = 60,
                                        searchTerm = searchTerm,
                                        deviceName = jellyfinDeviceName(),
                                    )
                                    p.copy(items = p.items.map { it.copy(libraryViewName = onlyView.name) })
                                }
                                append -> com.dialbird.app.jellyfin.JellyfinItemsPage(emptyList(), 0, 0)
                                else -> {
                                    val scopedViews = allowedViews.take(8)
                                    val perViewLimit = (60 / scopedViews.size).coerceIn(10, 40)
                                    val combined = scopedViews.flatMap { view ->
                                        runCatching {
                                            client.fetchLibraryItems(
                                                config = cfg,
                                                parentId = view.id,
                                                startIndex = 0,
                                                limit = perViewLimit,
                                                searchTerm = searchTerm,
                                                deviceName = jellyfinDeviceName(),
                                            ).items.map { it.copy(libraryViewName = view.name) }
                                        }.getOrDefault(emptyList())
                                    }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
                                    com.dialbird.app.jellyfin.JellyfinItemsPage(
                                        items = combined,
                                        totalRecordCount = combined.size,
                                        rawRowCount = combined.size,
                                    )
                                }
                            }
                        } else {
                            val resolvedViewName = if (parentId == "*") {
                                if (curViews.size == 1) curViews[0].name else ""
                            } else {
                                curViews.firstOrNull { it.id == parentId }?.name.orEmpty()
                            }
                            if (curRules.restricted && curRules.groups.isNotEmpty() &&
                                !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, curRules)
                            ) {
                                com.dialbird.app.jellyfin.JellyfinItemsPage(emptyList(), 0, 0)
                            } else {
                                val p = client.fetchLibraryItems(
                                    config = cfg,
                                    parentId = parentId,
                                    startIndex = startIndex,
                                    limit = 60,
                                    searchTerm = searchTerm,
                                    deviceName = jellyfinDeviceName(),
                                )
                                if (resolvedViewName.isNotEmpty()) {
                                    p.copy(items = p.items.map { it.copy(libraryViewName = resolvedViewName) })
                                } else {
                                    p
                                }
                            }
                        }
                    }
                }
            }
            val postBrowseSt = _uiState.value
            val postRules = postBrowseSt.parent
            if (jellyfinSessionGen.get() != sessionGen || !postBrowseSt.jellyfin.isConfigured || (postRules.restricted && postRules.lockReplays)) return@launch
            res.onSuccess { page ->
                val allowedItems = page.items.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.libraryViewName, postRules) }
                _uiState.update { cur ->
                    val merged = if (append) (cur.jellyfin.browseItems + allowedItems).distinctBy { it.id } else allowedItems
                    val nextStart = startIndex + page.rawRowCount
                    val hasMore = page.rawRowCount > 0 && nextStart < page.totalRecordCount
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            browseItems = merged,
                            browseTotalCount = page.totalRecordCount,
                            browseNextStartIndex = nextStart,
                            browseHasMore = hasMore,
                            isLoadingItems = false,
                            homeError = null,
                        ),
                    )
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                _uiState.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false, homeError = err.message ?: str(R.string.jellyfin_err_load_failed)))
                }
            }
        }
    }

    fun openJellyfinDetail(item: JellyfinItem) {
        val st = _uiState.value
        val resolvedViewName = resolveJellyfinViewName(item, st)
        if (!st.jellyfin.isConfigured || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, st.parent)))) {
            return
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName) item else item.copy(libraryViewName = resolvedViewName)
        _uiState.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    selectedDetailItem = normalizedItem,
                    detailSeasons = emptyList(),
                    selectedSeasonId = null,
                    detailEpisodes = emptyList(),
                    isLoadingDetail = true,
                ),
            )
        }
        jellyfinDetailJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        jellyfinDetailJob = viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    val curRules = _uiState.value.parent
                    if (cfg.isConfigured && jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                    SyncRequests.run {
                        val rawFullItem = runCatching { client.fetchItemDetail(cfg, item.id, jellyfinDeviceName()) }.getOrDefault(normalizedItem)
                        val fullItem = if (rawFullItem.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) {
                            rawFullItem.copy(libraryViewName = resolvedViewName)
                        } else {
                            rawFullItem
                        }
                        if (fullItem.type.equals("Series", ignoreCase = true)) {
                            val seasons = client.fetchSeasons(cfg, fullItem.id, jellyfinDeviceName())
                            val firstSeasonId = seasons.firstOrNull()?.id.orEmpty()
                            val episodes = client.fetchEpisodes(cfg, fullItem.id, firstSeasonId, jellyfinDeviceName()).map { ep ->
                                if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                            }
                            Triple(fullItem, seasons, episodes)
                        } else {
                            Triple(fullItem, emptyList(), emptyList())
                        }
                    }
                }
            }
            val postDetailSt = _uiState.value
            val postRules = postDetailSt.parent
            if (jellyfinSessionGen.get() != sessionGen ||
                !postDetailSt.jellyfin.isConfigured ||
                (postRules.restricted && (postRules.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, postRules)))
            ) {
                return@launch
            }
            res.onSuccess { (fullItem, seasons, episodes) ->
                _uiState.update { cur ->
                    if (cur.jellyfin.selectedDetailItem?.id == item.id) {
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                selectedDetailItem = fullItem,
                                detailSeasons = seasons,
                                selectedSeasonId = seasons.firstOrNull()?.id,
                                detailEpisodes = episodes,
                                isLoadingDetail = false,
                            ),
                        )
                    } else cur
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingDetail = false)) }
            }
        }
    }

    fun selectJellyfinSeason(seasonId: String) {
        val st = _uiState.value
        val series = st.jellyfin.selectedDetailItem ?: return
        val resolvedViewName = resolveJellyfinViewName(series, st)
        if (!st.jellyfin.isConfigured || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, st.parent)))) {
            return
        }
        _uiState.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(selectedSeasonId = seasonId, isLoadingDetail = true)) }
        jellyfinDetailJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        jellyfinDetailJob = viewModelScope.launch {
            val eps = withContext(Dispatchers.IO) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    SyncRequests.run {
                        client.fetchEpisodes(cfg, series.id, seasonId, jellyfinDeviceName()).map { ep ->
                            if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                        }
                    }
                }.getOrDefault(emptyList())
            }
            val postSeasonSt = _uiState.value
            val postRules = postSeasonSt.parent
            if (jellyfinSessionGen.get() != sessionGen ||
                !postSeasonSt.jellyfin.isConfigured ||
                (postRules.restricted && (postRules.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, postRules)))
            ) {
                return@launch
            }
            _uiState.update { cur ->
                if (cur.jellyfin.selectedSeasonId == seasonId) {
                    cur.copy(jellyfin = cur.jellyfin.copy(detailEpisodes = eps, isLoadingDetail = false))
                } else cur
            }
        }
    }

    fun dismissJellyfinDetail() {
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
        _uiState.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    selectedDetailItem = null,
                    detailSeasons = emptyList(),
                    selectedSeasonId = null,
                    detailEpisodes = emptyList(),
                    isLoadingDetail = false,
                ),
            )
        }
    }

    fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem? = null,
        episodeQueue: List<JellyfinItem> = emptyList(),
        startOver: Boolean = false,
        forceTranscode: Boolean = false,
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) {
        val st = _uiState.value
        val resolvedViewName = resolveJellyfinViewName(item, st)
        if (!st.jellyfin.isConfigured || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, st.parent)))) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName) item else item.copy(libraryViewName = resolvedViewName)
        jellyfinPlaybackPlanJob?.cancel()
        jellyfinBackgroundResumePosMs = C.TIME_UNSET
        val planGen = jellyfinPlaybackPlanGen.incrementAndGet()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        val initialQueue = episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }.map { ep ->
            if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
        }
        val ffmpegOk = playerPool.supportsJellyfinFfmpegAudio
        jellyfinPlaybackPlanJob = viewModelScope.launch {
            val cfg = withContext(Dispatchers.IO) { secretStore.getJellyfinConfig() }
            if (!cfg.isConfigured || jellyfinSessionGen.get() != sessionGen) return@launch
            var resolvedQueue = initialQueue
            var resolvedNextEpisode = nextEpisode?.let { ne ->
                if (ne.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ne.copy(libraryViewName = resolvedViewName) else ne
            }
            val planResult = withContext(Dispatchers.IO) {
                runCatching {
                    val caps = DeviceMediaCapabilities.get(getApplication())
                    SyncRequests.run {
                        if (resolvedQueue.isEmpty() && normalizedItem.type.equals("Episode", true) && normalizedItem.seriesId.isNotBlank()) {
                            val seasonEps = runCatching {
                                client.fetchEpisodes(cfg, normalizedItem.seriesId, normalizedItem.seasonId, jellyfinDeviceName()).map { ep ->
                                    if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                                }
                            }.getOrDefault(emptyList())
                            if (seasonEps.isNotEmpty()) {
                                resolvedQueue = seasonEps
                            }
                        }
                        client.fetchPlaybackPlan(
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
            if (resolvedNextEpisode == null && resolvedQueue.isNotEmpty()) {
                val idx = resolvedQueue.indexOfFirst { it.id == normalizedItem.id }
                if (idx >= 0) resolvedNextEpisode = resolvedQueue.getOrNull(idx + 1)
            }
            val curState = _uiState.value
            val curRules = curState.parent
            if (jellyfinPlaybackPlanGen.get() != planGen ||
                jellyfinSessionGen.get() != sessionGen ||
                !curState.jellyfin.isConfigured ||
                (curRules.restricted && (curRules.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, curRules)))
            ) {
                return@launch
            }
            val plan = planResult.getOrElse { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                showToast(err.message ?: str(R.string.jellyfin_err_playback_failed))
                return@launch
            }
            val useTranscode = (forceTranscode || !plan.supportsDirectPlay || cfg.maxStreamingBitrateBps > 0) &&
                plan.transcodeHlsUrl != null
            val target = ActivePlaybackTarget.JellyfinItemTarget(
                item = normalizedItem,
                plan = plan,
                usingTranscode = useTranscode,
                nextEpisode = resolvedNextEpisode,
                episodeQueue = resolvedQueue,
            )
            val resumePosMs = when {
                startOver -> C.TIME_UNSET
                overrideStartPositionMs != C.TIME_UNSET && overrideStartPositionMs > 0L -> overrideStartPositionMs
                item.resumePositionMs >= 5_000L && (item.durationMs <= 0L || item.resumePositionMs < (item.durationMs - 10_000L)) -> item.resumePositionMs
                else -> C.TIME_UNSET
            }
            val castState = _uiState.value.cast
            if (castState.isConnected) {
                requestCastForTarget(target, if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs)
                return@launch
            }
            if (castState.connectionState == CastConnectionState.CONNECTING) {
                pendingCastTarget = target
                pendingCastStartPosMs = if (resumePosMs == C.TIME_UNSET) 0L else resumePosMs
                return@launch
            }
            if (!isHostForeground) return@launch

            persistActiveNonLiveProgress(includeJellyfin = false)
            stopActiveJellyfinSessionIfNeeded()
            castToLocalHandoffJob?.cancel()
            watchProgressJob?.cancel()
            zapDebounceJob?.cancel()
            errorRecoveryJob?.cancel()
            stallWatchdogJob?.cancel()
            afrResyncJob?.cancel()
            pausedByBackgroundStop = false
            pausedByAfrResync = false
            promotedMultiViewSnapshot = null
            releaseMultiViewPlayers()
            singleSessionTriedChannelIds.clear()
            activeTarget = target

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
                        subtitle = cur.jellyfin.serverName.ifBlank { str(R.string.jellyfin_label) },
                        activeChannelId = item.id,
                        activeSourceId = "jellyfin",
                        isLiveStream = false,
                        isCatchupPlayback = false,
                        isReplayPlayback = false,
                        isJellyfinPlayback = true,
                        isJellyfinTranscoding = useTranscode,
                        hasNextEpisode = resolvedNextEpisode != null,
                        nextEpisodeTitle = resolvedNextEpisode?.name.orEmpty(),
                        isBuffering = true,
                        errorCode = PlaybackErrorCode.NONE,
                        playbackSpeed = 1.0f,
                        aspectMode = cur.singlePlayer.aspectMode,
                    ),
                )
            }
            _subtitleCues.value = emptyList()
            savedStateHandle.remove<String>(KEY_PLAYER_CHANNEL_ID)
            startJellyfinSlotPlayback(target, preferExtAudio = false, initialStartPositionMs = resumePosMs)
        }
    }

    fun playNextEpisode() {
        when (val target = activeTarget) {
            is ActivePlaybackTarget.IptvVodItem -> {
                val nextEp = target.nextEpisode ?: return
                val allEps = target.episodeQueue.ifEmpty {
                    _uiState.value.iptvVod.selectedDetail?.seasons?.entries?.sortedBy { it.key }?.flatMap { it.value }.orEmpty()
                }
                val idx = allEps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) allEps.getOrNull(idx + 1) else null
                openIptvVodPlayback(target.item, episode = nextEp, nextEpisode = following, episodeQueue = allEps, startOver = true)
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val nextEp = target.nextEpisode ?: return
                val eps = target.episodeQueue.ifEmpty { _uiState.value.jellyfin.detailEpisodes }
                val idx = eps.indexOfFirst { it.id == nextEp.id }
                val following = if (idx >= 0) eps.getOrNull(idx + 1) else null
                openJellyfinPlayback(nextEp, nextEpisode = following, episodeQueue = eps, startOver = true)
            }
            else -> Unit
        }
    }

    private fun buildJellyfinPlaybackRequest(plan: JellyfinPlaybackPlan, usingTranscode: Boolean): ResolvedPlaybackRequest {
        val url = if (usingTranscode && !plan.transcodeHlsUrl.isNullOrBlank()) plan.transcodeHlsUrl else plan.directPlayUrl
        val headers = if (plan.authHeaderValue.isNotBlank()) mapOf("Authorization" to plan.authHeaderValue) else emptyMap()
        return ResolvedPlaybackRequest(
            url = url,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = headers,
            allowPrivateLan = plan.allowPrivateLan,
        )
    }

    private fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget): ResolvedPlaybackRequest? {
        val cfg = secretStore.getJellyfinConfig()
        if (!cfg.isConfigured) return null
        val baseUrl = if (target.usingTranscode && !target.plan.transcodeHlsUrl.isNullOrBlank()) {
            target.plan.transcodeHlsUrl
        } else {
            target.plan.directPlayUrl
        }
        val parsed = baseUrl.toHttpUrlOrNull() ?: return null
        val castUrl = parsed.newBuilder()
            .setQueryParameter("api_key", cfg.accessToken)
            .build()
            .toString()
        return ResolvedPlaybackRequest(
            url = castUrl,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            allowPrivateLan = target.plan.allowPrivateLan,
        )
    }

    private fun startJellyfinSlotPlayback(
        target: ActivePlaybackTarget.JellyfinItemTarget,
        preferExtAudio: Boolean,
        initialStartPositionMs: Long,
        resumePlayback: Boolean = true,
    ) {
        if (!isHostForeground) return
        val req = buildJellyfinPlaybackRequest(target.plan, target.usingTranscode)
        val subConfigs = target.plan.externalSubtitles.mapNotNull { sub ->
            runCatching {
                val flags = (if (sub.isDefault) C.SELECTION_FLAG_DEFAULT else 0) or
                    (if (sub.isForced) C.SELECTION_FLAG_FORCED else 0)
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.deliveryUrl))
                    .setMimeType(sub.mimeType)
                    .setLanguage(sub.language.ifBlank { null })
                    .setLabel(sub.displayTitle)
                    .setSelectionFlags(flags)
                    .build()
            }.getOrNull()
        }
        val cfg = currentEngineConfig(channelId = null)
        playerPool.setFocusedAudioSlot(0)
        val slot = playerPool.getOrCreateSlot(
            slotIndex = 0,
            isMultiView = false,
            preferExtensionAudio = preferExtAudio,
            config = cfg,
            isLiveContent = false,
            enableMediaSession = true,
        )
        playerPool.applyLiveSettings(0, cfg, _uiState.value.singlePlayer.aspectMode)
        val fmt = if (target.usingTranscode && !target.plan.transcodeHlsUrl.isNullOrBlank()) {
            StreamFormat.HLS
        } else {
            StreamFormat.AUTO
        }
        playerPool.playStream(
            slot = slot,
            channelId = target.item.id,
            request = req,
            isLive = false,
            forcedFormat = fmt,
            playWhenReady = resumePlayback,
            startPositionMs = initialStartPositionMs,
            isVodReplay = false,
            subtitleConfigurations = subConfigs,
            bypassVodDiskCache = true,
        )
        val speed = _uiState.value.singlePlayer.playbackSpeed
        if (speed != 1.0f) playerPool.setPlaybackSpeed(0, speed)
        restartStallWatchdog(slot.prepGen)
        val jfClient = jellyfinClientInstance
        val sessionGen = jellyfinSessionGen.get()
        if (jfClient != null && target.plan.playSessionId.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                val jfCfg = secretStore.getJellyfinConfig()
                if (!jfCfg.isConfigured || jellyfinSessionGen.get() != sessionGen) return@launch
                jellyfinReportMutex.withLock {
                    SyncRequests.run {
                        jfClient.reportPlaybackStart(
                            config = jfCfg,
                            plan = target.plan,
                            positionMs = initialStartPositionMs.coerceAtLeast(0L),
                            isTranscoding = target.usingTranscode,
                            deviceName = jellyfinDeviceName(),
                        )
                    }
                }
            }
        }
        startJellyfinProgressHeartbeat(target)
    }

    private fun startJellyfinProgressHeartbeat(target: ActivePlaybackTarget.JellyfinItemTarget) {
        jellyfinProgressJob?.cancel()
        if (target.plan.playSessionId.isBlank()) {
            jellyfinProgressJob = null
            return
        }
        jellyfinProgressJob = viewModelScope.launch {
            while (isActive &&
                isHostForeground &&
                !_uiState.value.cast.isConnected &&
                _uiState.value.singlePlayer.isSinglePlayerOpen &&
                activeTarget is ActivePlaybackTarget.JellyfinItemTarget
            ) {
                delay(15_000L)
                if (!isHostForeground || _uiState.value.cast.isConnected) break
                val curTarget = activeTarget as? ActivePlaybackTarget.JellyfinItemTarget ?: break
                if (curTarget.plan.playSessionId != target.plan.playSessionId) break
                val posMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L } ?: 0L
                val isPaused = _uiState.value.singlePlayer.isPaused
                reportJellyfinProgressAsync(curTarget.plan, posMs, isPaused, curTarget.usingTranscode, stopped = false)
            }
        }
    }

    private fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ) {
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        val jfTarget = target as? ActivePlaybackTarget.JellyfinItemTarget ?: return
        if (jfTarget.plan.playSessionId.isBlank()) return
        val reportPosMs = posMs
            ?: (if (jfTarget === activeCastTarget || _uiState.value.cast.isConnected) {
                castController.progress.value.positionMs.takeIf { it > 0L }
            } else null)
            ?: playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L }
            ?: 0L
        reportJellyfinProgressAsync(
            plan = jfTarget.plan,
            positionMs = reportPosMs,
            isPaused = isPaused,
            isTranscoding = jfTarget.usingTranscode,
            stopped = true,
        )
    }

    private fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
    ) {
        if (plan.playSessionId.isBlank()) return
        val client = jellyfinClientInstance ?: return
        val sessionGen = jellyfinSessionGen.get()
        val devName = jellyfinDeviceName()
        viewModelScope.launch(Dispatchers.IO) {
            jellyfinReportMutex.withLock {
                val cfg = secretStore.getJellyfinConfig()
                if (!cfg.isConfigured || jellyfinSessionGen.get() != sessionGen) return@withLock
                if (plan.playSessionId in stoppedJellyfinSessions) return@withLock
                if (stopped) {
                    if (stoppedJellyfinSessions.size >= 32) {
                        stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                    }
                    stoppedJellyfinSessions.add(plan.playSessionId)
                    client.reportPlaybackStopped(cfg, plan, positionMs, isTranscoding, devName)
                    jellyfinHomeStale = true
                } else {
                    client.reportPlaybackProgress(cfg, plan, positionMs, isPaused, isTranscoding, devName)
                }
            }
        }
    }

    override fun onCleared() {
        val isCasting = _uiState.value.cast.isConnected
        val activeJfTarget = (activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
            ?.takeIf { !isCasting }
        val activeJfPosMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L }
            ?: jellyfinBackgroundResumePosMs.takeIf { it > 0L }
            ?: 0L
        val existingJfClient = jellyfinClientInstance
        val devName = jellyfinDeviceName()
        jellyfinClientInstance = null
        jellyfinBackgroundResumePosMs = C.TIME_UNSET
        jellyfinSessionGen.incrementAndGet()
        jellyfinAuthAttemptGen.incrementAndGet()
        jellyfinQuickConnectJob?.cancel()
        jellyfinPasswordAuthJob?.cancel()
        cancelPendingJellyfinPlaybackPlan()
        if (activeJfTarget != null && existingJfClient != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                jellyfinReportMutex.withLock {
                    if (activeJfTarget.plan.playSessionId.isBlank() ||
                        activeJfTarget.plan.playSessionId !in stoppedJellyfinSessions
                    ) {
                        if (activeJfTarget.plan.playSessionId.isNotBlank()) {
                            if (stoppedJellyfinSessions.size >= 32) {
                                stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                            }
                            stoppedJellyfinSessions.add(activeJfTarget.plan.playSessionId)
                        }
                        val cfg = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                        if (cfg.isConfigured) {
                            runCatching {
                                existingJfClient.reportPlaybackStopped(
                                    config = cfg,
                                    plan = activeJfTarget.plan,
                                    positionMs = activeJfPosMs,
                                    isTranscoding = activeJfTarget.usingTranscode,
                                    deviceName = devName,
                                )
                            }
                        }
                    }
                }
                runCatching { existingJfClient.clearCache() }
            }
        } else {
            existingJfClient?.clearCache()
        }
        com.dialbird.app.reminder.ForegroundReminderCoordinator.registerForegroundHandler(null)
        com.dialbird.app.reminder.ForegroundReminderCoordinator.activeBannerReminderId = null
        parentFilterJob?.cancel()
        startupCacheSaveJob?.cancel()
        reclassifyJob?.cancel()
        budgetRefreshJob?.cancel()
        watchProgressJob?.cancel()
        tvHomeChannelSyncJob?.cancel()
        tvHomeWatchNextJob?.cancel()
        autoDvrEvalJob?.cancel()
        smbTestJob?.cancel()
        iptvVodLoadJob?.cancel()
        iptvVodDetailJob?.cancel()
        jellyfinQuickConnectJob?.cancel()
        jellyfinBrowseJob?.cancel()
        jellyfinDetailJob?.cancel()
        jellyfinProgressJob?.cancel()
        multiViewStaggerJob?.cancel()
        iptvVodRepoInstance?.clearAll()
        iptvVodRepoInstance = null
        sleepTimerJob?.cancel()
        searchJob?.cancel()
        sportsJob?.cancel()
        sportsMatchJob?.cancel()
        liveSportsTickerJob?.cancel()
        scoreAlertPollJob?.cancel()
        scoreAlertDismissJob?.cancel()
        epgReloadJob?.cancel()
        reminderTickerJob?.cancel()
        reminderCountdownJob?.cancel()
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        lanStartJob?.cancel()
        castLoadJob?.cancel()
        castToLocalHandoffJob?.cancel()
        guidePreviewJob?.cancel()
        multiViewHydrateJob?.cancel()
        com.dialbird.app.recording.StreamCapacity.device.release(castCapacityOwner)
        castController.release()
        pausedByAfrResync = false
        pausedByBackgroundStop = false
        backgroundLiveAudioActive = false
        promotedMultiViewSnapshot = null
        afrResyncJob?.cancel()
        MediaPlaybackService.stop(getApplication())
        lanOnboardingServer.stop(notifyTimeout = false)
        playerPool.releaseAll()
        super.onCleared()
    }

    companion object {
        private const val KEY_NAV_SECTION = "nav_section"
        private const val KEY_SELECTED_BUCKET = "selected_bucket"
        private const val KEY_DIRECTORY_SEARCH = "directory_search"
        private const val KEY_PLAYER_CHANNEL_ID = "player_channel_id"
        private const val KEY_MV_TILE_IDS = "mv_tile_ids"
        private const val KEY_LAST_CAST_REF_JSON = "last_cast_target_ref_json"
        private const val KEY_LAST_CAST_SESSION_ID = "last_cast_session_id"

        internal fun resolveSmbPasswordSafely(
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
