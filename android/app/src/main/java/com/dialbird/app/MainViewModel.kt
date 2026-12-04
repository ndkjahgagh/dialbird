package com.dialbird.app

import androidx.compose.runtime.Immutable
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastRejectReason
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.cast.DialbirdCastController
import com.dialbird.app.vm.CastHost
import com.dialbird.app.vm.CastSessionController
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.DialbirdCastDevice
import com.dialbird.app.vm.core.SharedPrefsCastPrefs
import com.dialbird.app.player.ViewerTransport
import androidx.core.os.LocaleListCompat
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import kotlinx.coroutines.sync.withLock
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.sync.Mutex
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
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vm.IptvVodController
import com.dialbird.app.vm.MultiViewController
import com.dialbird.app.vm.MultiViewHost
import com.dialbird.app.vm.core.AndroidMultiViewPlatform
import com.dialbird.app.vm.core.PoolTilePlayback
import com.dialbird.app.vm.core.RoomMultiViewStore
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.app.vm.SourceSyncHost
import com.dialbird.app.vm.SportsController
import com.dialbird.app.vm.core.AndroidSourceSyncPlatform
import com.dialbird.app.vm.core.SharedPrefsSyncPrefs
import com.dialbird.app.vm.SportsHost
import com.dialbird.app.vm.core.LazyEspnFetcher
import com.dialbird.app.vm.core.RoomSportsTeamStore
import com.dialbird.app.vm.core.SharedPrefsSportsPrefs
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.player.LiveTimeshiftCache
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.ui.settings.redactFeedbackText
import com.dialbird.app.vm.DvrController
import com.dialbird.app.vm.DvrHost
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.JellyfinHost
import com.dialbird.app.vm.core.AndroidJellyfinPlatform
import com.dialbird.app.vm.core.CredentialJellyfinSecretStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.AndroidDvrPlatform
import com.dialbird.app.vm.core.CredentialSmbDvrSecretStore
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.forSource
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
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.vm.AndroidLanPlatform
import com.dialbird.app.vm.LanHost
import com.dialbird.app.vm.LanOnboardingController
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.AndroidReminderAlarms
import com.dialbird.app.vm.core.RoomReminderStore
import com.dialbird.app.vm.core.AndroidStrings
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.ChannelQualityPeerPolicy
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
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.SubtitleApplyDecision
import com.dialbird.app.player.UpNextPlaybackPolicy
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsStore
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.player.VodTrackPreferenceStore
import com.dialbird.app.player.VodTrackScope
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.FeedHealthStore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.LiveScoreAlert
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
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
        val nextProgram: EpgProgramEntity? = null,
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

@Immutable
data class EpgSearchResult(
    val channel: ChannelEntity,
    val program: EpgProgramEntity,
)

@Immutable
data class ReminderBannerState(
    val reminder: ReminderEntity,
    val channelTitle: String,
    /** True when the reminder was already past due (no auto-tune countdown). The live countdown
     *  is NOT stored here: it is MainViewModel.reminderCountdown, so the 1 Hz tick does not
     *  republish MainUiState. */
    val missed: Boolean = false,
)

@Immutable
data class ToastAction(
    val label: String,
    val onAction: () -> Unit,
)

@Immutable
data class ToastState(
    val message: String,
    val action: ToastAction? = null,
)

@Immutable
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
    val isDecoderFailure: Boolean = false,
    val lastFailureHttpCode: Int? = null,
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
    val upNextCountdownSec: Int = 0,
    val upNextIsCatchup: Boolean = false,
)

@Immutable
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

@Immutable
data class LanSetupUiState(
    val isActive: Boolean = false,
    val url: String = "",
    val pin: String = "",
    val qrBitmap: Bitmap? = null,
    val certificateFingerprint: String = "",
    val isCloneShareMode: Boolean = false,
    val cloneIncludesCredentials: Boolean = false,
)

@Immutable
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

@Immutable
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

@Immutable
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

@Immutable
data class PendingForceRemoveRecording(
    val recording: Recording,
    val storageLabel: String,
    val nasTargetMismatch: Boolean,
)

class LocalizedBackupRestoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

@Immutable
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
    val countryFilterMode: CountryFilterMode = CountryFilterMode.INCLUDE_ONLY,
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
    val autoPreviewInGuide: Boolean = false,
    val afrScope: AfrScope = AfrScope.ALL,
    val broadcastLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF,
    val autoPlayNextEpisode: Boolean = true,
    val preferredVodAudioLang: String = "",
    val preferredVodSubtitleLang: String = "",
    val guideHealth: GuideHealthSummary = GuideHealthSummary(),
    val guideHealthBySource: Map<String, SourceGuideHealthEntry> = emptyMap(),
    val dispatcharrRecordings: List<DispatcharrServerRecording> = emptyList(),
    val dispatcharrDvrPrivilegesBySource: Map<String, DispatcharrDvrPrivilege> = emptyMap(),
    val isSyncingDispatcharrDvr: Boolean = false,
    val tvGuideReplaysOnly: Boolean = false,
    val lastReturnedProgramStartSec: Long? = null,
    val replayWindowProgramsByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
) {
    val isPipAvailable: Boolean
        get() = supportsHandheldPip && !cast.isConnectingOrConnected

    val vodCapableSources: List<PlaylistSourceEntity>
        get() = sources.filter {
            it.enabled && it.sourceType != SourceType.HDHOMERUN.name && it.sourceType != SourceType.DISPATCHARR.name
        }

    val showOnDemandTab: Boolean
        get() = !(parent.restricted && parent.lockReplays) &&
            (jellyfin.isConfigured || (iptvVodEnabled && vodCapableSources.isNotEmpty()))
}

class MainViewModel(
    app: Application,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
    private val strings: Strings = AndroidStrings(app)
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val parental = ParentalControls(app)
    private var parentSession = 0L
    private var rawReplays: List<SportsReplayEntity> = emptyList()
    private var rawContinueWatching: List<PlaybackProgressEntity> = emptyList()
    private val db = DialbirdDatabase.getInstance(app)
    val secretStore = CredentialStore.getInstance(app)
    private val httpClient by lazy { IptvHttpClient() }
    private val syncRepository: SyncRepository get() = sync.syncRepository
    private val sportsConfigLoader = SportsConfigLoader(app)
    private val feedHealthStore = FeedHealthStore()
    val playerPool = IptvPlayerPool(app)
    /** Built at the old castController position (same construction order); owned by [cast]. */
    private val castDevice: CastDevice = DialbirdCastDevice(DialbirdCastController(app))
    private val castController: CastDevice get() = cast.castController
    val castProgress: StateFlow<CastPlaybackProgress> get() = cast.castProgress
    private var activeCastTarget: ActivePlaybackTarget?
        get() = cast.activeCastTarget
        set(value) { cast.activeCastTarget = value }
    private var pendingCastTarget: ActivePlaybackTarget?
        get() = cast.pendingCastTarget
        set(value) { cast.pendingCastTarget = value }
    private var pendingCastStartPosMs: Long
        get() = cast.pendingCastStartPosMs
        set(value) { cast.pendingCastStartPosMs = value }
    private var pendingResumedCastRef: com.dialbird.app.cast.CastTargetRef?
        get() = cast.pendingResumedCastRef
        set(value) { cast.pendingResumedCastRef = value }
    private var castLoadJob: Job?
        get() = cast.castLoadJob
        set(value) { cast.castLoadJob = value }
    private var castToLocalHandoffJob: Job?
        get() = cast.castToLocalHandoffJob
        set(value) { cast.castToLocalHandoffJob = value }
    private var guidePreviewJob: Job? = null
    private var parentFilterJob: Job? = null
    private var hasLiveFavoritesFromRoom = false
    private var hasLiveRecentsFromRoom = false
    private val castCapacityOwner: Any get() = cast.castCapacityOwner
    private val circuitBreaker = FailoverCircuitBreaker()
    private val searchTokenSplitRe = Regex("""[^\p{L}\p{M}\p{N}]+""")
    private val combiningMarkRe = Regex("""\p{M}""")

    // Dedicated hot StateFlows split out of 119-field MainUiState to prevent 1Hz / per-cue root recompositions (E-M6, U-P8)
    private val _subtitleCues = MutableStateFlow<List<Cue>>(emptyList())
    val subtitleCues: StateFlow<List<Cue>> = _subtitleCues.asStateFlow()

    private val _sleepTimerEndsAtMs = MutableStateFlow<Long?>(null)
    val sleepTimerEndsAtMs: StateFlow<Long?> = _sleepTimerEndsAtMs.asStateFlow()

    val syncStatusText: StateFlow<String> get() = sync.syncStatusText

    // State slicing P1: playerPool.onPoolChanged / onPlaybackActivityChanged fire on every prepare,
    // release, play and pause. Publishing them through MainUiState recomposed the root and every
    // screen each time, so they live in their own flows and only their readers collect them.
    private val _playbackActive = MutableStateFlow(false)
    /** True while any pooled player is actively playing video (MainActivity keepScreenOn / PiP auto-enter). */
    val playbackActive: StateFlow<Boolean> = _playbackActive.asStateFlow()

    private val _playerPoolRevision = MutableStateFlow(0)
    /** Bumped whenever the pool's slots are created/released; leaf composables re-fetch their slot on change. */
    val playerPoolRevision: StateFlow<Int> = _playerPoolRevision.asStateFlow()

    private val toasts = ToastController(viewModelScope)
    val toastState: StateFlow<ToastState?> get() = toasts.state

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
    @Volatile private var hasLoadedRecordings: Boolean = false
    @Volatile private var hasLoadedReplays: Boolean = false
    private val catalogProjectionGen = AtomicLong(0L)
    private val epgIndexGen = AtomicLong(0L)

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

    private val singleSessionTriedChannelIds = LinkedHashSet<String>()
    private var previousPlayedChannelId: String? = null
    private var activeTarget: ActivePlaybackTarget? = null

    private var reclassifyJob: Job? = null
    private val verifiedStreamStatsStore by lazy { VerifiedStreamStatsStore(getApplication()) }
    private val vodTrackPrefStore by lazy { VodTrackPreferenceStore(getApplication()) }
    private var upNextCountdownJob: Job? = null
    private var appliedVodAudioPrepGen: Long = -1L
    private var appliedVodSubPrepGen: Long = -1L
    private var sustainedPlayJob: Job? = null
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
    private val shortEpgXtreamClient by lazy { com.dialbird.app.data.ingest.XtreamClient(httpClient) }
    private val shortEpgLastFetchMs = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 64
    }
    private var isHostForeground = false
    private var activeBgHandoffAttemptId: Long = 0L
    private var backgroundLiveAudioActive: Boolean = false
        set(value) {
            field = value
            playerPool.isBackgroundAudioOnly = value
        }
    private var pausedByBackgroundStop = false
    private var pausedByAfrResync = false
    private var backgroundGuidePreviewChannelId: String? = null
    private var autoResumedOnce = false
    private var promotedMultiViewSnapshot: MultiViewController.PromotedMultiViewSnapshot?
        get() = multiView.promotedMultiViewSnapshot
        set(value) { multiView.promotedMultiViewSnapshot = value }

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
            )
        }
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    /** Controller-facing accessor over the single [_uiState] flow (see vm/core/UiStateAccess). */
    private val uiStateAccess: UiStateAccess = object : UiStateAccess {
        override val value: MainUiState get() = _uiState.value
        override fun update(transform: (MainUiState) -> MainUiState) = _uiState.update(transform)
    }

    private val reminders = ReminderController(
        parent = viewModelScope,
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
        },
        store = RoomReminderStore(db),
        alarms = AndroidReminderAlarms(app),
        toasts = toasts,
        strings = strings,
    )

    private val dvr = DvrController(
        parent = viewModelScope,
        ui = uiStateAccess,
        host = object : DvrHost {
            override fun openSettings() = selectSection(NavSection.SETTINGS)
            override fun refreshActiveConfiguredSecrets() = this@MainViewModel.refreshActiveConfiguredSecrets()
            override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
                this@MainViewModel.resolveAuthoritativeChannel(channel)
            override fun allowsChannelWithPrefs(
                channel: ChannelEntity,
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ): Boolean = this@MainViewModel.allowsChannelWithPrefs(channel, rules, channelPrefs)
            override fun rawEnabledChannelsById(): Map<String, ChannelEntity> = rawEnabledChannelsById
            override fun enabledChannelsById(): Map<String, ChannelEntity> = enabledChannelsById
            override fun rawChannelsByFeedKey(): Map<String, List<ChannelEntity>> = rawChannelsByFeedKey
            override fun rawChannelsByNormTitle(): Map<String, List<ChannelEntity>> = rawChannelsByNormTitle
        },
        platform = AndroidDvrPlatform(app, prefs),
        secretStore = CredentialSmbDvrSecretStore(secretStore),
        dbProvider = { db },
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        sourceSecretProvider = secretStore,
    )

    val recommendedMultiViewDecoderCap: Int
        get() = multiView.recommendedDecoderCap

    /** VM-side view of the player core for controllers (see vm/core/PlaybackHost). */
    private val playbackHost: PlaybackHost = object : PlaybackHost {
        override val activeTarget: ActivePlaybackTarget? get() = this@MainViewModel.activeTarget
        override fun isSinglePlayerOpen(): Boolean = _uiState.value.singlePlayer.isSinglePlayerOpen
        override fun closeSinglePlayer() = this@MainViewModel.closeSinglePlayer()
        override fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?) {
            this@MainViewModel.openChannelInSinglePlayer(channel, gameId = gameId)
        }
        override fun slot0PositionMs(): Long? = playerPool.getSlot(0)?.player?.currentPosition
        override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
            this@MainViewModel.stopCastPlaybackIfMatches(predicate)
    }

    private val jellyfin = JellyfinController(
        parent = viewModelScope,
        ui = uiStateAccess,
        host = object : JellyfinHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override val activeCastTarget: ActivePlaybackTarget? get() = this@MainViewModel.activeCastTarget
            override val pendingCastTarget: ActivePlaybackTarget? get() = this@MainViewModel.pendingCastTarget
            override fun castPositionMs(): Long = castController.progress.value.positionMs
            override fun slot0PlaybackState(): Int? = playerPool.getSlot(0)?.player?.playbackState
            override fun refreshActiveConfiguredSecrets() = this@MainViewModel.refreshActiveConfiguredSecrets()
            override fun cancelCastCredentialWarning() = this@MainViewModel.cancelCastCredentialWarning()
            override fun disconnectCast() = this@MainViewModel.disconnectCast()
            override fun openJellyfinPlayback(
                item: JellyfinItem,
                nextEpisode: JellyfinItem?,
                episodeQueue: List<JellyfinItem>,
                startOver: Boolean,
                forceTranscode: Boolean,
                overrideStartPositionMs: Long,
            ) = this@MainViewModel.openJellyfinPlayback(
                item = item,
                nextEpisode = nextEpisode,
                episodeQueue = episodeQueue,
                startOver = startOver,
                forceTranscode = forceTranscode,
                overrideStartPositionMs = overrideStartPositionMs,
            )
        },
        playback = playbackHost,
        platform = AndroidJellyfinPlatform(app),
        secretStore = CredentialJellyfinSecretStore(secretStore),
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
    )

    private val vod = IptvVodController(
        parent = viewModelScope,
        ui = uiStateAccess,
        playback = playbackHost,
        secretStore = secretStore,
        strings = strings,
        persistEnabled = { enabled -> prefs.edit().putBoolean("iptv_vod_enabled", enabled).apply() },
        repoFactory = { IptvVodRepository(getApplication<Application>(), httpClient) },
    )

    private val sports = SportsController(
        parent = viewModelScope,
        ui = uiStateAccess,
        host = object : SportsHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override fun catalogGen(): Long = catalogProjectionGen.get()
            override fun queryChannelPrograms(
                channels: List<ChannelEntity>,
                windowStartSec: Long,
                windowEndSec: Long,
            ): Map<String, List<EpgProgramEntity>> =
                this@MainViewModel.queryChannelPrograms(channels, windowStartSec, windowEndSec)
            override fun scheduleTvHomeChannelSync() = this@MainViewModel.scheduleTvHomeChannelSync()
            override fun reclassifyLocalChannelsAsync() = this@MainViewModel.reclassifyLocalChannelsAsync()
        },
        sportsConfigLoader = sportsConfigLoader,
        feedHealthStore = feedHealthStore,
        store = RoomSportsTeamStore({ db }, sportsConfigLoader),
        prefs = SharedPrefsSportsPrefs(prefs),
        espnClient = LazyEspnFetcher { EspnClient(httpClient) },
    )

    private val sync: SourceSyncController = SourceSyncController(
        parent = viewModelScope,
        ui = uiStateAccess,
        host = object : SourceSyncHost {
            override fun openSettings() = selectSection(NavSection.SETTINGS)
            override fun isHostForeground(): Boolean = isHostForeground
            override fun catalogGen(): Long = catalogProjectionGen.get()
            override fun buildUserMarketPrefs(): UserMarketPrefs = this@MainViewModel.buildUserMarketPrefs()
            override suspend fun reloadCatalogFromDb() = this@MainViewModel.reloadCatalogFromDb()
            override fun rebuildEpgAndSportsIndex() = this@MainViewModel.rebuildEpgAndSportsIndex()
            override fun refreshSportsData(force: Boolean) = this@MainViewModel.refreshSportsData(force = force)
            override fun evaluateAutoDvrRules() = dvr.evaluateAutoDvrRules()
            override fun clearVodSourceCache(sourceId: String) = vod.clearSourceCache(sourceId)
            override fun onGuideHealthUpdated() = this@MainViewModel.refreshGuideHealth()
        },
        playback = playbackHost,
        platform = AndroidSourceSyncPlatform(app),
        prefs = SharedPrefsSyncPrefs(prefs),
        secretStore = secretStore,
        dbProvider = { db },
        syncRepositoryFactory = { SyncRepository(db, secretStore, httpClient, app.contentResolver, app) },
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
    )

    private val multiView = MultiViewController(
        parent = viewModelScope,
        ui = uiStateAccess,
        host = object : MultiViewHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override fun allowsChannelWithPrefs(
                channel: ChannelEntity,
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ): Boolean = this@MainViewModel.allowsChannelWithPrefs(channel, rules, channelPrefs)
            override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity =
                this@MainViewModel.resolveAuthoritativeChannel(channel)
            override fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest? =
                this@MainViewModel.liveRequest(channel)
            override fun currentEngineConfig(channelId: String?): PlayerEngineConfig =
                this@MainViewModel.currentEngineConfig(channelId)
            override fun selectSection(section: NavSection) {
                this@MainViewModel.selectSection(section)
            }
            override fun openPromotedTile(channel: ChannelEntity) {
                openChannelInSinglePlayerInternal(
                    channel = channel,
                    feedOptions = emptyList(),
                    activeFeedIdx = 0,
                    gameId = null,
                    originTeamKey = null,
                    preservePromotedMultiView = true,
                )
            }
            override fun refreshActiveConfiguredSecrets() = this@MainViewModel.refreshActiveConfiguredSecrets()
        },
        playback = playbackHost,
        playerPool = PoolTilePlayback(playerPool),
        platform = AndroidMultiViewPlatform(app, prefs, savedStateHandle, KEY_MV_TILE_IDS),
        store = RoomMultiViewStore { db },
        secretStore = secretStore,
        circuitBreaker = circuitBreaker,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        initialDecoderCap = _uiState.value.multiViewDecoderCap,
    )

    private val cast = CastSessionController(
        parent = viewModelScope,
        ui = uiStateAccess,
        host = object : CastHost {
            override fun isHostForeground(): Boolean = isHostForeground
            override fun stopGuidePreview() = this@MainViewModel.stopGuidePreview()
            override fun releaseMultiViewPlayers() = this@MainViewModel.releaseMultiViewPlayers()
            override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) =
                this@MainViewModel.requestCastForTarget(target, startPositionMs = startPositionMs)
            override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) =
                this@MainViewModel.executeCastTarget(target, startPositionMs)
            override fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean) =
                this@MainViewModel.commitCastSinglePlayerState(target, recordRecents = recordRecents)
            override fun persistCastNonLiveProgress(
                markCompleted: Boolean,
                overridePosMs: Long?,
                overrideDurMs: Long?,
                includeJellyfin: Boolean,
            ) = this@MainViewModel.persistCastNonLiveProgress(
                markCompleted = markCompleted,
                overridePosMs = overridePosMs,
                overrideDurMs = overrideDurMs,
                includeJellyfin = includeJellyfin,
            )
            override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) =
                this@MainViewModel.stopActiveJellyfinSessionIfNeeded(target = target, posMs = posMs, isPaused = isPaused)
            override fun resumeSinglePlayerIfPaused() = this@MainViewModel.resumeSinglePlayerIfPaused()
            override fun clearSleepTimer() {
                _sleepTimerEndsAtMs.value = null
                sleepTimerJob?.cancel()
            }
            override fun selectSection(section: NavSection) = this@MainViewModel.selectSection(section)
            override fun allowsChannelWithPrefs(
                channel: ChannelEntity,
                rules: ParentRules,
                channelPrefs: Map<String, ChannelPrefEntity>,
            ): Boolean = this@MainViewModel.allowsChannelWithPrefs(channel, rules, channelPrefs)
            override fun updateScoreAlertPolling() = this@MainViewModel.updateScoreAlertPolling()
            override fun hasSlot0(): Boolean = playerPool.getSlot(0) != null
            override fun hasActivePlayback(): Boolean = playerPool.hasActivePlayback()
            override fun rawEnabledChannelsById(): Map<String, ChannelEntity> = rawEnabledChannelsById
            override fun enabledChannelsById(): Map<String, ChannelEntity> = enabledChannelsById
            override fun rawReplays(): List<SportsReplayEntity> = rawReplays
            override fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? =
                this@MainViewModel.findResidentIptvVodMatch(st, itemId)
        },
        playback = playbackHost,
        castController = castDevice,
        prefs = SharedPrefsCastPrefs(prefs),
        toasts = toasts,
        strings = strings,
    )

    private val lan = LanOnboardingController(
        parent = viewModelScope,
        ui = uiStateAccess,
        host = object : LanHost {
            override fun openSettings() = selectSection(NavSection.SETTINGS)
            override suspend fun persistSource(source: PlaylistSourceEntity, secrets: SourceSecrets) =
                this@MainViewModel.persistSource(source, secrets)
            override fun syncSingleSource(sourceId: String) = this@MainViewModel.syncSingleSource(sourceId)
            override suspend fun importBackupJson(raw: String, passphrase: String?, allowPlaintextCredentials: Boolean): String =
                this@MainViewModel.importBackupJson(raw, passphrase, allowPlaintextCredentials)
            override suspend fun exportQuickClonePayload(includeCredentials: Boolean): String =
                this@MainViewModel.exportQuickClonePayload(includeCredentials = includeCredentials)
            override suspend fun configureJellyfin(serverUrl: String, username: String, password: String): String =
                jellyfin.configureJellyfinFromLan(serverUrl, username, password)
            override suspend fun configureSmb(sub: WebSmbSubmission): String = dvr.configureSmbFromLan(sub)
            override fun zoneId(): java.time.ZoneId {
                val cur = _uiState.value
                return com.dialbird.app.ui.theme.resolveDisplayTimeZone(cur.useDeviceLocalTimezone, cur.manualTimezoneId).toZoneId()
            }
        },
        platform = AndroidLanPlatform(app),
        toasts = toasts,
        strings = strings,
        editorHandlerFactory = { buildLanPlaylistEditorHandler() },
    )

    init {
        wirePlayerCallbacks()
        viewModelScope.launch(Dispatchers.IO) {
            vodTrackPrefStore.get("__warmup__")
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
                            sync.publishSyncStatusText(computeIdleSyncStatusText(cachedSources, snap.totalVisibleCount))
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
        multiView.startDecoderCapProbe()
        viewModelScope.launch(Dispatchers.IO) {
            migrateLegacyExtraEpgUrlsLocked()
            val extraHosts = buildExtraEpgDisplayHosts()
            refreshActiveConfiguredSecrets()
            val recoveredKeystore = CredentialStore.consumeCorruptionRecoveryFlag()
            val smbCfg = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            val jfCfg = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
            if (recoveredKeystore && !jfCfg.isConfigured) {
                AndroidArtworkLoaders.shutdownJellyfinImageLoader(getApplication())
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
                        smbDvr = dvr.smbConfigToUiState(smbCfg),
                        jellyfin = jellyfinConfigToUiState(jfCfg, it.jellyfin),
                        extraEpgDisplayHosts = extraHosts,
                    )
                }
                if (recoveredKeystore) {
                    showToast(str(R.string.err_keystore_recovered))
                }
            }
            if (smbCfg.isConfigured) {
                dvr.syncSharedNasDvrLibrary(silent = true)
            }
        }
        viewModelScope.launch {
            sports.bootstrap()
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
            broadcastLoudnessMode = st.broadcastLoudnessMode,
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
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
    ): androidx.media3.exoplayer.ExoPlayer =
        playerPool.createSavedRecordingPlayer(
            config = currentEngineConfig(channelId = channelId),
            smbDataSourceFactory = createSmbDataSourceFactory(
                smbRelativePath = smbRelativePath,
                expectedTargetId = expectedTargetId,
                isGrowingProvider = isGrowingProvider,
            ),
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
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
        playerPool.updateBroadcastLoudnessMode(_uiState.value.broadcastLoudnessMode)
        playerPool.onPoolChanged = {
            val active = syncLocalPlaybackActivityGate()
            _playbackActive.value = active
            _playerPoolRevision.update { it + 1 }
        }
        playerPool.onPlaybackActivityChanged = {
            val active = syncLocalPlaybackActivityGate()
            _playbackActive.value = active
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
                    multiView.onTileFirstFrame(slotIdx)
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
                        maybeRestoreSavedVodTracksAndRefresh(0)
                    }
                }
            }
        }
        playerPool.onTracksChanged = { slotIdx ->
            if (slotIdx == 0 && !isSlot0CallbackStale()) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    maybeRestoreSavedVodTracksAndRefresh(0)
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
        com.dialbird.app.player.MediaPlaybackService.onStartPromotionFailed = { failedAttemptId ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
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
                mode = st.countryFilterMode,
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

    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any): String = strings.str(id, *args)

    private fun quantity(@androidx.annotation.PluralsRes label: Int, count: Int, vararg args: Any): String =
        strings.quantity(label, count, *args)

    private fun computeIdleSyncStatusText(sources: List<PlaylistSourceEntity>, visibleCount: Int): String =
        sync.computeIdleSyncStatusText(sources, visibleCount)

    private fun refreshActiveConfiguredSecrets(): Unit = sync.refreshActiveConfiguredSecrets()

    private fun extractDisplayOrigin(rawUrl: String): String = sync.extractDisplayOrigin(rawUrl)

    private fun buildExtraEpgDisplayHosts(): Map<String, String> = sync.buildExtraEpgDisplayHosts()

    private suspend fun migrateLegacyExtraEpgUrlsLocked() = sync.migrateLegacyExtraEpgUrlsLocked()

    private fun refreshProfileBudget() = multiView.refreshProfileBudget()

    private fun enforceMultiViewBudgetOnActiveSlots(budget: MultiViewBudget) =
        multiView.enforceMultiViewBudgetOnActiveSlots(budget)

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
        sports.invalidateMatchCache()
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
        multiView.maybeRestorePendingTiles(allowedChannels)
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
                sports.bumpReplaysGen()
                _uiState.update {
                    val visibleReplays = if (it.parent.restricted && it.parent.lockReplays) emptyList() else rawReplays
                    it.copy(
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

        viewModelScope.launch {
            db.myTeamDao().observeAll().collectLatest { teams ->
                _uiState.update { it.copy(myTeamEntities = teams) }
                recomputeMatchedSports()
            }
        }
    }

    /** Seconds left on the reminder banner's auto-tune countdown (null = missed / none). Collected only by the banner headline. */
    val reminderCountdown: StateFlow<Int?> get() = reminders.countdown

    fun dismissReminderBanner(acknowledge: Boolean = true) = reminders.dismissReminderBanner(acknowledge)

    fun setSavedRecordingOpen(open: Boolean) {
        savedRecordingOpen = open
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

    private fun maybeSyncOnLaunch() = sync.maybeSyncOnLaunch()

    private fun maybeAutoResumeLastChannel(visible: List<ChannelEntity>) {
        if (!isHostForeground || autoResumedOnce || !_uiState.value.autoResumeLastChannel || _uiState.value.singlePlayer.isSinglePlayerOpen) return
        val lastId = _uiState.value.lastChannelId ?: return
        val ch = visible.firstOrNull { it.channelId == lastId } ?: return
        autoResumedOnce = true
        openChannelInSinglePlayer(ch)
    }

    private fun rebuildEpgAndSportsIndex() {
        refreshGuideHealth()
        if (_uiState.value.tvGuideReplaysOnly) {
            loadReplayWindowProgramsAsync()
        }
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
        val rows = kotlinx.coroutines.runBlocking {
            if (allTvgs.size <= 450) {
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
                activeSection = when {
                    isTv && savedStateHandle.get<String>(KEY_NAV_SECTION) == null && it.activeSection == NavSection.TV_GUIDE ->
                        NavSection.HOME
                    !isTv && it.activeSection == NavSection.HOME -> NavSection.TV_GUIDE
                    else -> it.activeSection
                },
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
        lan.stopLanOnboarding()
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

    fun toggleRegionSelection(region: String) = sports.toggleRegionSelection(region)

    fun toggleMetroSelection(metroKey: String) = sports.toggleMetroSelection(metroKey)

    fun toggleLeagueSelection(leagueKey: String) = sports.toggleLeagueSelection(leagueKey)

    fun setEnabledLeagues(leagues: Set<String>) = sports.setEnabledLeagues(leagues)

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
    ): String? = dvr.addRecording(channel, title, startMs, endMs, prePaddingMin, postPaddingMin)

    fun setDvrSafTreeUri(uri: String?) = dvr.setDvrSafTreeUri(uri)

    fun setDvrPadding(preMin: Int, postMin: Int) = dvr.setDvrPadding(preMin, postMin)

    fun setCommercialSkipMode(mode: CommercialSkipMode) = dvr.setCommercialSkipMode(mode)

    fun setCommercialJumpSeconds(sec: Int) = dvr.setCommercialJumpSeconds(sec)

    fun syncSharedNasDvrLibrary(silent: Boolean = false) = dvr.syncSharedNasDvrLibrary(silent)

    fun resolveRecordingPlaybackUris(item: Recording): List<Uri> = dvr.resolveRecordingPlaybackUris(item)

    fun canChasePlayRecording(item: Recording): Boolean = dvr.canChasePlayRecording(item)

    fun canAccessRecording(item: Recording): Boolean = dvr.canAccessRecording(item)

    fun stopRecording(item: Recording) = dvr.stopRecording(item)

    fun removeRecording(item: Recording) = dvr.removeRecording(item)

    fun confirmForceRemoveRecordingFromList() = dvr.confirmForceRemoveRecordingFromList()

    fun dismissForceRemoveRecording() = dvr.dismissForceRemoveRecording()

    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean = dvr.canRecordOnDispatcharr(channel)

    fun refreshDispatcharrDvr(silent: Boolean = true) = dvr.refreshDispatcharrDvr(silent)

    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int = _uiState.value.dvrPrePaddingMin,
        postPaddingMin: Int = _uiState.value.dvrPostPaddingMin,
    ): String? = dvr.scheduleDispatcharrRecording(channel, title, startMs, endMs, prePaddingMin, postPaddingMin)

    fun stopDispatcharrRecording(rec: DispatcharrServerRecording) = dvr.stopDispatcharrRecording(rec)

    fun deleteDispatcharrRecording(rec: DispatcharrServerRecording) = dvr.deleteDispatcharrRecording(rec)

    suspend fun resolveDispatcharrRecordingPlayback(
        rec: DispatcharrServerRecording,
    ): Triple<Uri, Map<String, String>, String>? = dvr.resolveDispatcharrRecordingPlayback(rec)

    // ==================== AUTO-DVR RULES & SMB/NAS DVR (vm/DvrController) ====================

    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String? = null,
        prePad: Int = 2,
        postPad: Int = 30,
    ) = dvr.addAutoDvrRule(label, ruleType, matchQuery, channelId, prePad, postPad)

    fun addMyTeamsAutoDvrRules() = dvr.addMyTeamsAutoDvrRules()

    fun toggleAutoDvrRule(id: String, enabled: Boolean) = dvr.toggleAutoDvrRule(id, enabled)

    fun deleteAutoDvrRule(id: String) = dvr.deleteAutoDvrRule(id)

    fun evaluateAutoDvrRules() = dvr.evaluateAutoDvrRules()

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

    fun clearSmbDvrConfig() = dvr.clearSmbDvrConfig()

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
        lan.stopLanOnboarding()
        castLoadJob?.cancel()
        castLoadJob = null
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        guidePreviewJob?.cancel()
        guidePreviewJob = null
        multiView.cancelHydrate()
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
        sports.cancelMatchJob()
        epgReloadJob?.cancel()
        epgIndexGen.incrementAndGet()
        multiView.cancelBudgetRefresh()
        val gen = catalogProjectionGen.incrementAndGet()
        sports.catalogIndex = null
        sports.invalidateMatchCache()
        if (rules.enabled) {
            clearStartupCacheSilently()
            if (rules.lockReplays) {
                com.dialbird.app.player.VodReplayCache.clearAsync(getApplication())
            }
            if (rules.restricted) {
                if (_uiState.value.showCastCredentialWarning) {
                    cancelCastCredentialWarning()
                }
                jellyfin.cancelAuthForRestriction()
                if (rules.lockReplays || rules.groups.isNotEmpty()) {
                    vod.cancelJobsForRestriction()
                    jellyfin.invalidateBrowseForRestriction()
                    vod.clearRepoCacheForRestriction()
                    jellyfin.client?.clearCache()
                    AndroidArtworkLoaders.shutdownJellyfinImageLoader(getApplication())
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
        val resyncSessionGen = jellyfin.jellyfinSessionGen.get()
        parentFilterJob = viewModelScope.launch {
            if (shouldResyncJellyfinAuth) {
                launch(Dispatchers.IO) {
                    val cfg = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    val curRules = _uiState.value.parent
                    if (cfg.isConfigured &&
                        jellyfin.jellyfinSessionGen.get() == resyncSessionGen &&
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

    fun selectSection(section: NavSection) = selectSection(section, multiViewChannels = null)

    private fun selectSection(section: NavSection, multiViewChannels: List<ChannelEntity>?) {
        val effectiveSection = if (section == NavSection.VOD_LIBRARY && !_uiState.value.showOnDemandTab) {
            NavSection.TV_GUIDE
        } else {
            section
        }
        savedStateHandle[KEY_NAV_SECTION] = effectiveSection.name
        val prev = _uiState.value.activeSection
        if (effectiveSection != NavSection.SETTINGS && _uiState.value.lanSetup.isActive) {
            lan.stopLanOnboarding()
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
        savedStateHandle[KEY_SELECTED_BUCKET] = bucket
        _uiState.update { it.copy(selectedBucket = bucket) }
    }

    fun setTvGuideGridMode(gridMode: Boolean) {
        prefs.edit().putBoolean("tv_guide_grid_mode", gridMode).apply()
        _uiState.update { it.copy(tvGuideGridMode = gridMode) }
        if (!gridMode) stopGuidePreview()
    }

    private var guideHealthJob: Job? = null
    private var replayGuideLoadJob: Job? = null

    fun refreshGuideHealth() {
        guideHealthJob?.cancel()
        guideHealthJob = viewModelScope.launch(Dispatchers.IO) {
            val snapshot = runCatching { sync.readGuideHealthSnapshot() }.getOrDefault(emptyMap())
            val st = _uiState.value
            val enabledSources = st.sources.filter { it.enabled }
            val extraSources = runCatching { db.extraEpgSourceDao().getAll() }.getOrDefault(st.extraEpgSources)
            val totalPrograms = (enabledSources.sumOf { it.lastSyncEpgCount.coerceAtLeast(0) } +
                extraSources.filter { it.enabled }.sumOf { it.programCount.coerceAtLeast(0) })
                .coerceAtLeast(snapshot.values.sumOf { it.programsKept.coerceAtLeast(0) })
            val summary = GuideHealthPolicy.evaluate(
                enabledSources = enabledSources,
                entriesBySourceId = snapshot,
                extraEpgSources = extraSources,
                totalVisibleChannels = st.visibleChannels.size,
                totalGuidePrograms = totalPrograms,
                isSyncing = st.isSyncing,
            )
            withContext(Dispatchers.Main.immediate) {
                _uiState.update {
                    it.copy(
                        guideHealth = summary,
                        guideHealthBySource = snapshot,
                    )
                }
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
        replayGuideLoadJob = viewModelScope.launch(Dispatchers.IO) {
            val st = _uiState.value
            val catchupChannels = st.visibleChannels.filter { it.hasCatchup }
            if (catchupChannels.isEmpty()) {
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update { it.copy(replayWindowProgramsByChannelId = emptyMap()) }
                }
                return@launch
            }
            val nowSec = System.currentTimeMillis() / 1000L
            val maxDays = catchupChannels.maxOfOrNull { it.catchupDays.coerceIn(1, 14) } ?: 7
            val winStart = nowSec - (maxDays * 86_400L) - 3600L
            val winEnd = nowSec + 1800L
            val loaded = queryChannelPrograms(catchupChannels, winStart, winEnd)
            ensureActive()
            withContext(Dispatchers.Main.immediate) {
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
            supportsSoftwareDecoding = playerPool.supportsSoftwareVideoOrAudioDecoding,
        )
    }

    fun buildRedactedPlaybackDetailsText(): String {
        val st = _uiState.value
        val sp = st.singlePlayer
        val diag = playerPool.captureDiagnostics(0)
        val category = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
        val effDecMode = (sp.videoDecoderOverride ?: st.videoDecoderMode).name
        return PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = BuildConfig.VERSION_NAME,
            category = category,
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            errorSummary = sp.errorMessage,
            diag = diag,
            fallbackDecoderMode = effDecMode,
            audioOutputMode = st.audioOutputMode.name,
            loudnessMode = st.broadcastLoudnessMode.name,
            redactor = ::redactFeedbackText,
        )
    }

    fun copyPlaybackDetails(context: Context) {
        val clean = buildRedactedPlaybackDetailsText()
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        if (cb != null) {
            cb.setPrimaryClip(android.content.ClipData.newPlainText("Dialbird Playback Details", clean))
            showToast(str(R.string.player_details_copied))
        }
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

    fun selectLeague(leagueKey: String) = sports.selectLeague(leagueKey)

    fun selectSubfilter(subfilter: String) = sports.selectSubfilter(subfilter)

    fun toggleFavorite(channelId: String, channelTitle: String = "") {
        if (!allowsChannelIdWithPrefs(channelId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val removedExisting = db.runInWriteTransaction {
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
            db.runInWriteTransaction {
                val all = db.favoriteDao().getAll()
                val visibleFavs = all.filter { it.channelId in visibleIds }.toMutableList()
                val hiddenFavs = all.filterNot { it.channelId in visibleIds }
                val idx = visibleFavs.indexOfFirst { it.channelId == channelId }
                val targetIdx = idx + delta
                if (idx < 0 || targetIdx !in visibleFavs.indices) return@runInWriteTransaction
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
        showToast(str(R.string.err_channel_decoder_set, mode?.let { str(it.labelRes()) } ?: str(R.string.common_auto_global)))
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
        showToast(str(R.string.err_channel_audio_set, mode?.let { str(it.labelRes()) } ?: str(R.string.common_auto_global)))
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

    suspend fun discoverHdHomeRunTuners(): List<DiscoveredHdHomeRunTuner> = sync.discoverHdHomeRunTuners()

    /** Source editor "Test connection" for a Dispatcharr server (never throws except cancellation). */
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

    suspend fun fetchSourceAvailableGroups(sourceId: String): List<SourceGroupSummary> =
        sync.fetchSourceAvailableGroups(sourceId)

    fun updateSourceIncludedGroups(sourceId: String, selectedGroups: Collection<String>) =
        sync.updateSourceIncludedGroups(sourceId, selectedGroups)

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
        cast.stopCastPlaybackIfMatches(predicate)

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
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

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
    ) {
        if (_uiState.value.sources.none { it.enabled && it.id == channel.sourceId }) return showToast(str(R.string.err_source_disabled))
        val rawChannel = resolveAuthoritativeChannel(channel)
        if (!allowsChannelWithPrefs(rawChannel) || !allowsChannelWithPrefs(channel)) return selectSection(NavSection.SETTINGS)

        val stSnapshot = _uiState.value
        val (resolvedFeedOptions, resolvedActiveFeedIdx) = if (feedOptions.isEmpty() && gameId == null) {
            val sourceTypeById = stSnapshot.sources.associate { it.id to it.sourceType }
            val explicitBackupId = stSnapshot.channelPrefs[rawChannel.channelId]?.backupChannelId?.trim().orEmpty()
            val explicitBackup = explicitBackupId.takeIf { it.isNotEmpty() }?.let { bId ->
                rawEnabledChannelsById[bId] ?: stSnapshot.allEnabledChannels.firstOrNull { it.channelId == bId }
            }
            val canonKey = rawChannel.canonicalKey.trim()
            val sameKeyPeers = if (canonKey.isNotEmpty()) rawChannelsByFeedKey[canonKey].orEmpty() else emptyList()
            val normTitle = com.dialbird.app.data.config.ParentalGate.normalizeTitleForMatch(rawChannel.title)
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
        resetSessionTrackAndUpNextState()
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
            val tuningFromGuidePlayer = cur.activeSection == NavSection.TV_GUIDE && cur.singlePlayer.isSinglePlayerOpen
            cur.copy(
                guidePreviewChannelId = null,
                lastChannelId = channel.channelId,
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
                activeTarget = ActivePlaybackTarget.LiveChannel(hydrated, resolvedFeedOptions, resolvedActiveFeedIdx, gameId, originTeamKey)
                if (_uiState.value.cast.isConnected) {
                    requestCastForTarget(ActivePlaybackTarget.LiveChannel(hydrated, resolvedFeedOptions, resolvedActiveFeedIdx, gameId, originTeamKey))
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
        val nowCatchupEpochSec = System.currentTimeMillis() / 1000L
        val nextCatchup = UpNextPlaybackPolicy.findNextCatchupProgram(
            channelPrograms = _uiState.value.epgByChannelId[rawChannel.channelId].orEmpty(),
            current = program,
            nowEpochSec = nowCatchupEpochSec,
            isCatchupAvailable = { StreamUrlResolver.isCatchupAvailable(rawChannel, it, nowCatchupEpochSec) },
        )
        val catchupTarget = ActivePlaybackTarget.CatchupProgram(
            channel = rawChannel,
            program = program,
            gameId = gameId,
            originTeamKey = originTeamKey,
            nextProgram = nextCatchup,
        )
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
        resetSessionTrackAndUpNextState()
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
                lastReturnedProgramStartSec = program.startEpochSec,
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
                    hasNextEpisode = nextCatchup != null,
                    nextEpisodeTitle = nextCatchup?.title.orEmpty(),
                    upNextIsCatchup = nextCatchup != null,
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
        resetSessionTrackAndUpNextState()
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

    internal fun canPromoteHomeResume(item: PlaybackProgressEntity): Boolean {
        val state = _uiState.value
        return when (item.itemType.lowercase(Locale.ROOT)) {
            "iptv_vod" -> state.iptvVodEnabled && findResidentIptvVodMatch(state, item.itemId) != null
            "replay" -> state.sportsReplays.any { it.replayId == item.itemId }
            "vod" -> state.sportsReplays.any { it.replayId == item.itemId } ||
                (state.iptvVodEnabled && findResidentIptvVodMatch(state, item.itemId) != null)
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
        preserveTrackOverrides: Boolean = false,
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
        playerPool.playStream(
            slot = slot,
            channelId = channel.channelId,
            request = req,
            isLive = true,
            forcedFormat = forcedFormat,
            playWhenReady = playWhenReady,
            preserveTrackOverrides = preserveTrackOverrides,
        )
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
        preserveTrackOverrides: Boolean = false,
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
        playerPool.playStream(
            slot = slot,
            channelId = channel.channelId,
            request = req,
            isLive = false,
            forcedFormat = forcedFormat,
            startPositionMs = startPosition,
            playWhenReady = wantPlay,
            preserveTrackOverrides = preserveTrackOverrides,
        )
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
        preserveTrackOverrides: Boolean = false,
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
        playerPool.playStream(
            slot = slot,
            channelId = replay.replayId,
            request = req,
            isLive = false,
            forcedFormat = forcedFormat,
            startPositionMs = startPosition,
            playWhenReady = wantPlay,
            isVodReplay = true,
            preserveTrackOverrides = preserveTrackOverrides,
        )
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
        val snapBeforeClose = _uiState.value
        val isCasting = snapBeforeClose.cast.isConnected
        val closingTarget = activeTarget
        val closedLiveChannel = (closingTarget as? ActivePlaybackTarget.LiveChannel)?.channel
        val closedCleanly = snapBeforeClose.singlePlayer.errorMessage == null &&
            snapBeforeClose.singlePlayer.errorCode == PlaybackErrorCode.NONE
        val closingPosMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L } ?: 0L
        jellyfin.jellyfinBackgroundResumePosMs = C.TIME_UNSET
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
        resetSessionTrackAndUpNextState()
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
            val restoreContent = cur.activeSection == NavSection.HOME || cur.activeSection == NavSection.SPORTS ||
                cur.activeSection == NavSection.VOD_LIBRARY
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
        val stAfter = _uiState.value
        if (closedLiveChannel != null &&
            closedCleanly &&
            !isCasting &&
            isHostForeground &&
            stAfter.isTvDevice &&
            stAfter.activeSection == NavSection.TV_GUIDE &&
            stAfter.tvGuideGridMode &&
            stAfter.previewInGuide &&
            !stAfter.parent.restricted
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
        val sp = st.singlePlayer
        val slot = playerPool.getSlot(0)
        return com.dialbird.app.player.BackgroundPlaybackPolicy.shouldContinueInBackground(
            com.dialbird.app.player.BackgroundPlaybackPolicy.Inputs(
                isTvDevice = st.isTvDevice,
                backgroundAudioEnabled = st.bgAudioEnabled,
                castActive = st.cast.isConnectingOrConnected,
                parentalUnlocked = st.parent.unlocked,
                singlePlayerOpen = sp.isSinglePlayerOpen,
                isLiveStream = sp.isLiveStream,
                isPaused = sp.isPaused,
                hasError = sp.errorMessage != null,
                contentAllowedWhileLocked = canEnterPictureInPicture(),
                hasLocalPlayer = slot != null,
                hasMediaSession = slot?.mediaSession != null,
                playWhenReady = slot != null && (slot.player.playWhenReady || pausedByAfrResync),
                playbackEnded = slot?.player?.playbackState == Player.STATE_ENDED,
            )
        )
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
        showToast(str(R.string.err_aspect_ratio_set, str(next.labelRes())))
    }

    fun refreshTrackOptions(slotIndex: Int = 0) {
        if (slotIndex != 0) return
        val audio = playerPool.getAvailableTracks(0, C.TRACK_TYPE_AUDIO)
        val subs = playerPool.getAvailableTracks(0, C.TRACK_TYPE_TEXT)
        _uiState.update {
            it.copy(singlePlayer = it.singlePlayer.copy(audioTracks = audio, subtitleTracks = subs))
        }
    }

    private fun activeVodTrackScopeKey(): String? = when (val t = activeTarget) {
        is ActivePlaybackTarget.JellyfinItemTarget -> VodTrackScope.jellyfinKey(t.item.id, t.item.seriesId)
        is ActivePlaybackTarget.IptvVodItem -> VodTrackScope.iptvVodKey(
            sourceId = t.item.sourceId,
            itemId = t.item.id,
            isSeries = t.episode != null || t.item.kind == VodKind.SERIES,
        )
        is ActivePlaybackTarget.ReplayVod -> VodTrackScope.replayKey(t.replay.replayId)
        is ActivePlaybackTarget.CatchupProgram -> VodTrackScope.catchupKey(t.channel.channelId, t.program.title)
        is ActivePlaybackTarget.LiveChannel, null -> null
    }

    private fun resetSessionTrackAndUpNextState() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        appliedVodAudioPrepGen = -1L
        appliedVodSubPrepGen = -1L
    }

    private fun maybeRestoreSavedVodTracksAndRefresh(slotIndex: Int = 0) {
        if (slotIndex != 0 || isSlot0CallbackStale()) return
        refreshTrackOptions(0)
        val slot = playerPool.getSlot(0) ?: return
        val prepGen = slot.prepGen
        val scopeKey = activeVodTrackScopeKey() ?: return
        if (appliedVodAudioPrepGen == prepGen && appliedVodSubPrepGen == prepGen) return
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val savedPref = withContext(Dispatchers.IO) { vodTrackPrefStore.get(scopeKey) }
            val liveSlot = playerPool.getSlot(0) ?: return@launch
            if (liveSlot.prepGen != prepGen || isSlot0CallbackStale() || activeVodTrackScopeKey() != scopeKey) {
                return@launch
            }
            val stNow = _uiState.value
            val audioOptions = playerPool.getAvailableTracks(0, C.TRACK_TYPE_AUDIO)
            val subOptions = playerPool.getAvailableTracks(0, C.TRACK_TYPE_TEXT)

            if (appliedVodAudioPrepGen != prepGen && audioOptions.isNotEmpty()) {
                val audioMatch = VodTrackMatcher.matchAudioTrack(
                    options = audioOptions,
                    saved = savedPref?.audio,
                    globalPreferredLang = stNow.preferredVodAudioLang,
                )
                if (audioMatch != null && !audioMatch.isSelected) {
                    playerPool.selectTrack(0, C.TRACK_TYPE_AUDIO, audioMatch)
                }
                appliedVodAudioPrepGen = prepGen
            }

            if (appliedVodSubPrepGen != prepGen) {
                when (
                    val subDecision = VodTrackMatcher.resolveSubtitleDecision(
                        options = subOptions,
                        savedPref = savedPref,
                        globalPreferredSubtitleLang = stNow.preferredVodSubtitleLang,
                    )
                ) {
                    SubtitleApplyDecision.TurnOff -> {
                        playerPool.selectTrack(0, C.TRACK_TYPE_TEXT, null)
                        appliedVodSubPrepGen = prepGen
                    }
                    is SubtitleApplyDecision.Select -> {
                        playerPool.selectTrack(0, C.TRACK_TYPE_TEXT, subDecision.option)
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

    fun selectAudioTrack(option: MediaTrackOption) {
        appliedVodAudioPrepGen = playerPool.getSlot(0)?.prepGen ?: -1L
        playerPool.selectTrack(0, C.TRACK_TYPE_AUDIO, option)
        refreshTrackOptions(0)
        activeVodTrackScopeKey()?.let { scopeKey ->
            viewModelScope.launch(Dispatchers.IO) { vodTrackPrefStore.saveAudio(scopeKey, option) }
        }
        showToast(str(R.string.err_audio_track_set, option.label))
    }

    fun selectSubtitleTrack(option: MediaTrackOption?) {
        appliedVodSubPrepGen = playerPool.getSlot(0)?.prepGen ?: -1L
        playerPool.selectTrack(0, C.TRACK_TYPE_TEXT, option)
        refreshTrackOptions(0)
        activeVodTrackScopeKey()?.let { scopeKey ->
            viewModelScope.launch(Dispatchers.IO) { vodTrackPrefStore.saveSubtitle(scopeKey, option) }
        }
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
        showToast(str(R.string.err_video_decoder_set, str(mode.labelRes())))
    }

    fun retryCurrentStream(forceSoftwareDecoder: Boolean = false, resumePlayback: Boolean = true) {
        val target = activeTarget ?: return
        val curOverride = if (forceSoftwareDecoder) VideoDecoderMode.SOFTWARE else _uiState.value.singlePlayer.videoDecoderOverride
        _uiState.update { cur ->
            cur.copy(
                singlePlayer = cur.singlePlayer.copy(
                    errorMessage = null,
                    errorCode = PlaybackErrorCode.NONE,
                    isDecoderFailure = false,
                    lastFailureHttpCode = null,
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
                val bgResumePos = jellyfin.jellyfinBackgroundResumePosMs
                jellyfin.jellyfinBackgroundResumePosMs = C.TIME_UNSET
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
        prefs.getBoolean(com.dialbird.app.player.ExternalPlayerLauncher.PREF_DISCLOSURE_ACK, false)

    fun acknowledgeExternalPlayerWarning() {
        if (!com.dialbird.app.data.config.ParentalGate.allowsExternalHandoff(_uiState.value.parent)) return
        prefs.edit().putBoolean(com.dialbird.app.player.ExternalPlayerLauncher.PREF_DISCLOSURE_ACK, true).apply()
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

    private fun castAccountForTarget(target: ActivePlaybackTarget?): String? = cast.castAccountForTarget(target)

    private fun persistActiveNonLiveProgress(includeJellyfin: Boolean = true) {
        if (activeCastTarget != null) {
            persistCastNonLiveProgress(includeJellyfin = includeJellyfin)
        } else {
            persistCurrentNonLiveProgress(includeJellyfin = includeJellyfin)
        }
    }

    private fun buildCastTargetRef(target: ActivePlaybackTarget): com.dialbird.app.cast.CastTargetRef =
        cast.buildCastTargetRef(target)

    private fun persistActiveCastRef(ref: com.dialbird.app.cast.CastTargetRef?) = cast.persistActiveCastRef(ref)

    private fun rehydratePendingCastTargetIfNeeded() = cast.rehydratePendingCastTargetIfNeeded()

    private fun wireCastControllerIfNeeded() = cast.wireCastControllerIfNeeded()

    fun hasAcknowledgedCastWarning(): Boolean = cast.hasAcknowledgedCastWarning()

    fun acknowledgeCastWarning() = cast.acknowledgeCastWarning()

    fun showCastPicker(activity: FragmentActivity, isDarkPalette: Boolean) = cast.showCastPicker(activity, isDarkPalette)

    fun handleCastVolumeKeyEvent(event: KeyEvent): Boolean = cast.handleCastVolumeKeyEvent(event)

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

    fun confirmCastCredentialWarning() = cast.confirmCastCredentialWarning()

    fun cancelCastCredentialWarning() = cast.cancelCastCredentialWarning()

    fun toggleCastPlayPause() = cast.toggleCastPlayPause()

    fun seekCastRelative(deltaMs: Long) = cast.seekCastRelative(deltaMs)

    fun seekCastTo(positionMs: Long) = cast.seekCastTo(positionMs)

    fun adjustCastVolume(delta: Double) = cast.adjustCastVolume(delta)

    fun setCastVolume(volume: Double) = cast.setCastVolume(volume)

    fun toggleCastMute() = cast.toggleCastMute()

    fun openCastRemotePlayer() = cast.openCastRemotePlayer()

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

    fun disconnectCast() = cast.disconnectCast()

    private fun stopCastingForPreemption() = cast.stopCastingForPreemption()

    private fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean =
        cast.isTargetAllowedByRules(target, rules)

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
                    jellyfin.cancelProgressHeartbeat()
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
                multiView.scheduleTileReloadAfterEnd(slotIndex, delayMs, expectedGen, expectedChId)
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
                    startChannelPlayback(
                        ch,
                        liveSlot.preferExtensionAudio,
                        liveSlot.currentFormat,
                        liveSlot.backupDnsAttempted,
                        preserveTrackOverrides = true,
                    )
                }
            }
        } else if (slot.isMultiViewMode && _uiState.value.activeSection == NavSection.MULTI_VIEW) {
            multiView.markTileFailed(slot, slotIndex, str(R.string.err_stream_ended), PlaybackErrorCode.UNAVAILABLE)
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
                val finishedTarget = activeTarget
                val resolvedTarget: ActivePlaybackTarget? = when (finishedTarget) {
                    is ActivePlaybackTarget.CatchupProgram -> {
                        val nowEpochSec = System.currentTimeMillis() / 1000L
                        val nextCu = finishedTarget.nextProgram ?: UpNextPlaybackPolicy.findNextCatchupProgram(
                            channelPrograms = _uiState.value.epgByChannelId[finishedTarget.channel.channelId].orEmpty(),
                            current = finishedTarget.program,
                            nowEpochSec = nowEpochSec,
                            isCatchupAvailable = {
                                StreamUrlResolver.isCatchupAvailable(finishedTarget.channel, it, nowEpochSec)
                            },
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
                        } else {
                            finishedTarget
                        }
                    }
                    else -> finishedTarget
                }
                val hasUpNext = when (resolvedTarget) {
                    is ActivePlaybackTarget.IptvVodItem -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.JellyfinItemTarget -> resolvedTarget.nextEpisode != null
                    is ActivePlaybackTarget.CatchupProgram -> resolvedTarget.nextProgram != null
                    else -> false
                }
                val isUpNextCapable = resolvedTarget is ActivePlaybackTarget.IptvVodItem ||
                    resolvedTarget is ActivePlaybackTarget.JellyfinItemTarget ||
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
                    showToast(str(R.string.err_replay_finished))
                }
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
        val decoderFailure = isCodecExhausted || isAudioErr || IptvPlayerPool.isDecoderFailure(error)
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
            multiView.fallbackToSingleView()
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
                multiView.scheduleTileRetryAfterError(slotIndex, delayMs, expectedGen, expectedChannelId, nextFormat, useExt)
                return
            }
            multiView.markTileFailed(slot, slotIndex, failureMessage, classifiedCode)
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
            val expectedSessionGen = jellyfin.jellyfinSessionGen.get()
            val jfClient = jellyfin.client
            showToast(str(R.string.jellyfin_transcode_fallback))
            viewModelScope.launch {
                val cfg = withContext(Dispatchers.IO) { secretStore.getJellyfinConfig() }
                if (!cfg.isConfigured || jellyfin.jellyfinSessionGen.get() != expectedSessionGen || jfClient == null) return@launch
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
                    jellyfin.jellyfinSessionGen.get() == expectedSessionGen &&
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
                            startChannelPlayback(curTarget.channel, s.preferExtensionAudio, altFmt, s.backupDnsAttempted, overrideUrl = altUrl, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.CatchupProgram ->
                            startCatchupPlayback(curTarget.channel, curTarget.program, s.preferExtensionAudio, altFmt, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.ReplayVod ->
                            startReplayPlayback(curTarget.replay, s.preferExtensionAudio, altFmt, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.IptvVodItem ->
                            startIptvVodPlayback(curTarget, s.preferExtensionAudio, altFmt, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.JellyfinItemTarget ->
                            startJellyfinSlotPlayback(curTarget, s.preferExtensionAudio, s.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET, preserveTrackOverrides = true)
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
                            startChannelPlayback(curTarget.channel, useExt, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.CatchupProgram ->
                            startCatchupPlayback(curTarget.channel, curTarget.program, useExt, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.ReplayVod ->
                            startReplayPlayback(curTarget.replay, useExt, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.IptvVodItem ->
                            startIptvVodPlayback(curTarget, useExt, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.JellyfinItemTarget ->
                            startJellyfinSlotPlayback(curTarget, useExt, s.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET, preserveTrackOverrides = true)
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
                                        isDecoderFailure = decoderFailure,
                                        lastFailureHttpCode = httpCode,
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
                            isDecoderFailure = decoderFailure,
                            lastFailureHttpCode = httpCode,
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
                            startChannelPlayback(curTarget.channel, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.CatchupProgram ->
                            startCatchupPlayback(curTarget.channel, curTarget.program, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.ReplayVod ->
                            startReplayPlayback(curTarget.replay, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.IptvVodItem ->
                            startIptvVodPlayback(curTarget, s.preferExtensionAudio, s.currentFormat, s.backupDnsAttempted, preserveTrackOverrides = true)
                        is ActivePlaybackTarget.JellyfinItemTarget ->
                            startJellyfinSlotPlayback(curTarget, s.preferExtensionAudio, s.player.currentPosition.takeIf { it > 0L } ?: C.TIME_UNSET, preserveTrackOverrides = true)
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
        val explicitBackupId = state.channelPrefs[current.channelId]?.backupChannelId?.trim()
        if (!explicitBackupId.isNullOrEmpty() && explicitBackupId !in singleSessionTriedChannelIds) {
            val explicitMatch = state.allEnabledChannels.firstOrNull {
                it.channelId == explicitBackupId && allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (explicitMatch != null) return explicitMatch
        }
        // Dispatcharr already failed over between its own provider streams; never hop between its channels
        // (an explicit user-chosen backup above is still honored).
        val sourceTypeById = state.sources.associate { it.id to it.sourceType }
        val sp = state.singlePlayer
        val sortedOpts = sp.feedOptions
            .filter { it.channelId !in singleSessionTriedChannelIds }
            .sortedBy { feedHealthStore.healthTier(it.channelId).first }
        for (opt in sortedOpts) {
            val match = state.allEnabledChannels.firstOrNull {
                it.channelId == opt.channelId && allowsChannelWithPrefs(it, state.parent, state.channelPrefs)
            }
            if (match != null && !DispatcharrFailoverPolicy.isRedundantHop(current, match, sourceTypeById)) return match
        }
        val idx = sports.catalogIndex ?: return null
        return idx.getFailoverPeers(
            ch = current,
            triedIds = singleSessionTriedChannelIds,
            healthTiers = feedHealthStore.healthSnapshot(),
            verifiedStats = state.verifiedStreamStats,
        ).firstOrNull {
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
        if (tiles.size >= maxTiles) return showToast(str(R.string.sports_multiview_full))
        val requested = tiles + channel
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested,
            allEnabledChannels = state.allEnabledChannels.filter { it.channelId !in state.unhealthyChannelIds && allowsChannelWithPrefs(it) },
            sourcesById = state.sources.filter { it.enabled }.associateBy { it.id },
            maxTiles = maxTiles,
            accountBySource = state.multiViewBudget.accountBySource,
        )
        if (assigned.size != requested.size) return showToast(str(R.string.err_multiview_budget_alloc))
        selectSection(NavSection.MULTI_VIEW, assigned)
    }

    fun retryMultiViewTile(
        tileIndex: Int,
        resetRecovery: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        preferExtAudio: Boolean = false,
    ) = multiView.retryMultiViewTile(tileIndex, resetRecovery, forcedFormat, preferExtAudio)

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

    fun setBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        prefs.edit().putString("broadcast_loudness_mode", mode.name).apply()
        _uiState.update { it.copy(broadcastLoudnessMode = mode) }
        playerPool.updateBroadcastLoudnessMode(mode)
    }

    fun setAfrScope(scope: AfrScope) {
        prefs.edit().putString("afr_scope", scope.name).apply()
        _uiState.update { it.copy(afrScope = scope) }
    }

    fun setAutoPlayNextEpisode(enabled: Boolean) {
        prefs.edit().putBoolean("auto_play_next_episode", enabled).apply()
        _uiState.update { it.copy(autoPlayNextEpisode = enabled) }
        if (!enabled) cancelUpNextCountdown()
    }

    fun setPreferredVodAudioLang(langCode: String) {
        val norm = VodTrackMatcher.normalizeLanguageCode(langCode)
        prefs.edit().putString("preferred_vod_audio_lang", norm).apply()
        _uiState.update { it.copy(preferredVodAudioLang = norm) }
    }

    fun setPreferredVodSubtitleLang(langCode: String) {
        val norm = VodTrackMatcher.normalizeLanguageCode(langCode)
        prefs.edit().putString("preferred_vod_subtitle_lang", norm).apply()
        _uiState.update { it.copy(preferredVodSubtitleLang = norm) }
    }

    fun setPreviewInGuide(enabled: Boolean) {
        prefs.edit().putBoolean("preview_in_guide", enabled).apply()
        _uiState.update { it.copy(previewInGuide = enabled) }
        if (!enabled) stopGuidePreview()
    }

    fun setAutoPreviewInGuide(enabled: Boolean) {
        prefs.edit().putBoolean("auto_preview_in_guide", enabled).apply()
        _uiState.update { it.copy(autoPreviewInGuide = enabled) }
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
            sync.publishSyncStatusText(computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size))
        }
        lan.setDefaultLanguage(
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

    fun setCountryFilterMode(mode: CountryFilterMode) {
        prefs.edit().putString("country_filter_mode", mode.name).apply()
        _uiState.update { it.copy(countryFilterMode = mode) }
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
                db.runInWriteTransaction {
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
                    withContext(Dispatchers.Main.immediate) { rebuildEpgAndSportsIndex() }
                }
                EditorApplyResult(ok = true, updated = patches.size, message = str(R.string.common_done))
            }
        },
        applyGroupEdits = { patches ->
            withContext(Dispatchers.IO) {
                check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                db.runInWriteTransaction {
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
    ) = lan.startLanOnboarding(cloneShareMode, cloneIncludeCredentials)

    suspend fun discoverLanCloneTvs(): List<DiscoveredCloneTv> = lan.discoverLanCloneTvs()

    suspend fun probeLanCloneFingerprint(host: String, port: Int): String = lan.probeLanCloneFingerprint(host, port)

    suspend fun pullLanCloneAndImport(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String = lan.pullLanCloneAndImport(host, port, pin, expectedFingerprintPrefix)

    fun stopLanOnboarding() = lan.stopLanOnboarding()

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
                            HdHomeRunClient.isValidLanBase(sec.hdhomerunHost)
                        }
                        if (!hdhrLanOk) failBackupValidation(str(R.string.err_backup_unsafe_hdhr_host))
                    }
                    if (sec.dispatcharrUrl.isNotBlank() && DispatcharrUrls.normalizeBaseUrl(sec.dispatcharrUrl) == null) {
                        failBackupValidation(str(R.string.err_backup_unsafe_dispatcharr_url))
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
        var preparedCommit: (suspend () -> Unit)? = null
        sync.cancelSyncJob()
        withContext(Dispatchers.IO) {
            runAtomicBackupCommit(
                withLocks = { block ->
                    configMutex.withLock {
                        SyncRepository.globalSyncMutex.withLock {
                            block()
                        }
                    }
                },
                validateUnderLocks = {
                    check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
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
                            val isDispatcharrSrc = sType == SourceType.DISPATCHARR
                            // DISPATCHARR keeps null = Auto (follow Dispatcharr's TunerCount).
                            val requestedConn = if (isDispatcharrSrc) {
                                cleanSec.configuredMaxConnections?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                            } else {
                                (cleanSec.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                            }
                            val preservedStorageKey = runCatching { secretStore.getSecrets(source.id).streamStorageKey }.getOrDefault("")
                            val normalizedHdhr = if (sType == SourceType.HDHOMERUN && cleanSec.hdhomerunHost.isNotBlank()) {
                                HdHomeRunClient.normalizeBase(cleanSec.hdhomerunHost)
                            } else {
                                ""
                            }
                            val normalizedDispatcharr = if (isDispatcharrSrc && cleanSec.dispatcharrUrl.isNotBlank()) {
                                DispatcharrUrls.normalizeBaseUrl(cleanSec.dispatcharrUrl)
                            } else {
                                null
                            }
                            source.id to cleanSec.copy(
                                configuredMaxConnections = requestedConn,
                                exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(cleanSec.exportHeaderValue),
                                hdhomerunHost = normalizedHdhr,
                                dispatcharrUrl = normalizedDispatcharr?.baseUrl.orEmpty(),
                                dispatcharrProfile = cleanSec.dispatcharrProfile.trim()
                                    .ifEmpty { normalizedDispatcharr?.profileFromPath.orEmpty() },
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
                    preparedCommit = {
                        check(!_uiState.value.parent.restricted) { str(R.string.parental_access_required) }
                        try {
                            db.runInWriteTransaction {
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
                                restoredJfCredGen = jellyfin.jellyfinCredentialGen.incrementAndGet()
                                jellyfin.jellyfinSessionGen.incrementAndGet()
                                jellyfin.jellyfinAuthAttemptGen.incrementAndGet()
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
                        StartupCatalogCache.clear(getApplication())
                        withContext(Dispatchers.Main.immediate) {
                            val st = payload.settings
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
                            val safeCountryFilterMode = if (payload.schemaVersion >= 6) {
                                CountryFilterMode.fromString(st.countryFilterMode)
                            } else {
                                curState.countryFilterMode
                            }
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
                            val safeAutoPreviewInGuide = if (payload.schemaVersion >= 8) st.autoPreviewInGuide else curState.autoPreviewInGuide
                            val safeAfrScope = if (payload.schemaVersion >= 8) AfrScope.fromString(st.afrScope) else curState.afrScope
                            val safeLoudnessMode = if (payload.schemaVersion >= 8) BroadcastLoudnessMode.fromString(st.broadcastLoudnessMode) else curState.broadcastLoudnessMode
                            val safeAutoPlayNextEpisode = if (payload.schemaVersion >= 8) st.autoPlayNextEpisode else curState.autoPlayNextEpisode
                            val safeVodAudioLang = if (payload.schemaVersion >= 8) VodTrackMatcher.normalizeLanguageCode(st.preferredVodAudioLang) else curState.preferredVodAudioLang
                            val safeVodSubLang = if (payload.schemaVersion >= 8) VodTrackMatcher.normalizeLanguageCode(st.preferredVodSubtitleLang) else curState.preferredVodSubtitleLang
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
                            playerPool.updateBroadcastLoudnessMode(safeLoudnessMode)
                            if (restoredJellyfinConfig != null && jellyfin.jellyfinCredentialGen.get() == restoredJfCredGen) {
                                val prevCastJf = activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
                                val prevLocalJf = activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
                                val prevJfTarget = prevCastJf ?: prevLocalJf
                                val prevJfPosMs = if (prevCastJf != null) {
                                    castController.progress.value.positionMs.coerceAtLeast(0L)
                                } else {
                                    playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L }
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
                                    val devName = jellyfinDeviceName()
                                    jellyfin.reportStoppedForRestore(
                                        oldJfClient = oldJfClient,
                                        previousJellyfinForStop = previousJellyfinForStop,
                                        prevJfTarget = prevJfTarget,
                                        prevJfPosMs = prevJfPosMs,
                                        devName = devName,
                                    )
                                } else {
                                    oldJfClient?.clearCache()
                                }
                                AndroidArtworkLoaders.shutdownJellyfinImageLoader(getApplication())
                                restoredJellyfinConfig
                                    ?.takeIf { restoredJfCredGen >= 0L && jellyfin.jellyfinCredentialGen.get() == restoredJfCredGen }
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
                                    countryFilterMode = safeCountryFilterMode,
                                    titleOptimizerEnabled = safeTitleOptEnabled,
                                    titleOptimizerStripCountryPrefixes = safeTitleOptStripCountry,
                                    titleOptimizerWords = safeTitleOptWords,
                                    multiViewSmartScaling = safeMultiViewSmartScaling,
                                    iptvVodEnabled = safeIptvVodEnabled,
                                    autoPreviewInGuide = safeAutoPreviewInGuide,
                                    afrScope = safeAfrScope,
                                    broadcastLoudnessMode = safeLoudnessMode,
                                    autoPlayNextEpisode = safeAutoPlayNextEpisode,
                                    preferredVodAudioLang = safeVodAudioLang,
                                    preferredVodSubtitleLang = safeVodSubLang,
                                    iptvVod = if (safeIptvVodEnabled) it.iptvVod else IptvVodUiState(),
                                    extraEpgDisplayHosts = updatedExtraHosts.ifEmpty { it.extraEpgDisplayHosts },
                                    selectedRegions = st.selectedRegions.toSet(),
                                    selectedMetros = st.selectedMetros.toSet(),
                                    enabledLeagues = st.enabledLeagues.toSet(),
                                    selectedLeague = it.selectedLeague.takeIf(st.enabledLeagues::contains) ?: "all",
                                    onboardingCompleted = onboardingDone,
                                    showOnboardingOverlay = !onboardingDone,
                                    smbDvr = restoredSmbConfig?.let { restored -> dvr.smbConfigToUiState(restored) } ?: it.smbDvr,
                                    jellyfin = restoredJellyfinConfig
                                        ?.takeIf { restoredJfCredGen >= 0L && jellyfin.jellyfinCredentialGen.get() == restoredJfCredGen }
                                        ?.let { restored ->
                                            jellyfinConfigToUiState(restored, JellyfinUiState(sessionRevision = it.jellyfin.sessionRevision + 1))
                                        } ?: it.jellyfin,
                                    sourceCatchupOffsets = restoredOffsets,
                                )
                            }
                            if (!safeIptvVodEnabled) {
                                vod.resetForDisabled()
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
                                viewModelScope.launch {
                                    sync.cancelSyncJob()
                                    syncAllSources()
                                }
                            } else if (payload.autoDvrRules.isNotEmpty()) {
                                viewModelScope.launch {
                                    dvr.evaluateAutoDvrRules()
                                }
                            }
                        }
                    }
                },
                commitUnderLocks = {
                    preparedCommit?.invoke()
                },
            )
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
            val isDispatcharrSrc = sType == SourceType.DISPATCHARR
            val effectiveMax = when {
                // Auto (null override) uses the backup's last effective value until the next sync reads TunerCount.
                isDispatcharrSrc -> DispatcharrConnectionBudget.effective(s.secrets?.configuredMaxConnections, null, s.maxConnections)
                sType == SourceType.XTREAM -> minOf(requested, knownLimit ?: 1)
                else -> requested
            }
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = s.id,
                    name = s.name.trim().ifBlank { "Restored Source" },
                    sourceType = sType.name,
                    classificationMode = if (isDispatcharrSrc) {
                        ClassificationMode.CURATED_PASSTHROUGH.name
                    } else {
                        ClassificationMode.fromString(s.classificationMode).name
                    },
                    priority = if (isDispatcharrSrc) 0 else s.priority.coerceIn(0, 100),
                    maxConnections = effectiveMax,
                    providerConnectionLimit = if (isDispatcharrSrc && preserveExistingMeta) {
                        existing?.providerConnectionLimit?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                    } else {
                        knownLimit
                    },
                    includeUnmatchedGroups = if (isDispatcharrSrc) true else s.includeUnmatchedGroups,
                    includeSportsReplayVod = if (isDispatcharrSrc) false else s.includeSportsReplayVod,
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
                    includedGroupsJson = if (isDispatcharrSrc) null else s.includedGroupsJson,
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
    fun setToastDismissPaused(paused: Boolean) = toasts.setToastDismissPaused(paused)

    fun showToast(msg: String, action: ToastAction? = null) = toasts.showToast(msg, action)

    fun invokeToastAction() = toasts.invokeToastAction()

    fun dismissToast() = toasts.dismissToast()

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
        activeBgHandoffAttemptId = 0L
        sync.startDispatcharrWatcherIfNeeded()
        reminders.syncForegroundReminderHandler()
        val wasBgAudio = backgroundLiveAudioActive
        backgroundLiveAudioActive = false
        val effectiveLang = readEffectiveLanguageTag()
        if (effectiveLang != _uiState.value.appLanguageTag) {
            _uiState.update { cur -> cur.copy(appLanguageTag = effectiveLang) }
            if (!_uiState.value.isSyncing) {
                val cur = _uiState.value
                sync.publishSyncStatusText(computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size))
            }
        }
        lan.setDefaultLanguage(
            effectiveLang.ifEmpty { DialbirdLocales.activeLocale(getApplication()).toLanguageTag() }
        )
        viewModelScope.launch {
            RecordingScheduler.reconcile(getApplication())
            ReminderScheduler.rescheduleAll(getApplication())
        }
        rebuildEpgAndSportsIndex()
        val st = _uiState.value
        setSportsForeground(!st.isInPictureInPictureMode)
        if (!st.isInPictureInPictureMode) reminders.startReminderWatcher()
        val sp = st.singlePlayer
        if (sp.isSinglePlayerOpen && wasBgAudio) {
            // Stream stayed alive in handheld background audio; restore video surface smoothly.
            if (!sp.isLiveStream) startWatchProgressTracker()
        } else if (sp.isSinglePlayerOpen && pausedByBackgroundStop) {
            pausedByBackgroundStop = false
            val resumeJf = (activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
                ?.takeIf { !st.cast.isConnectingOrConnected }
            if (resumeJf != null) {
                val resumePos = jellyfin.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                    ?: resumeJf.item.resumePositionMs.takeIf { it > 0L }
                    ?: C.TIME_UNSET
                jellyfin.jellyfinBackgroundResumePosMs = C.TIME_UNSET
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

    fun onBackgroundStop(keepLiveAudioAlive: Boolean = false, bgHandoffAttemptId: Long = 0L) {
        parentSession++
        isHostForeground = false
        sync.stopDispatcharrWatcher()
        reminders.syncForegroundReminderHandler()
        persistActiveNonLiveProgress(includeJellyfin = _uiState.value.cast.isConnected)
        val bgPosMs = playerPool.getSlot(0)?.player?.currentPosition?.takeIf { it >= 0L }
        if (activeTarget is ActivePlaybackTarget.JellyfinItemTarget && bgPosMs != null && bgPosMs > 0L) {
            jellyfin.jellyfinBackgroundResumePosMs = bgPosMs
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
                if (wasAfrPaused) {
                    playerPool.getSlot(0)?.player?.play()
                }
            } else {
                activeBgHandoffAttemptId = 0L
                suspendSlot0ForBackgroundStop(state, wasRecovering = wasRecovering, wasAfrPaused = wasAfrPaused)
            }
            releaseMultiViewSlotsOnly()
        } else {
            activeBgHandoffAttemptId = 0L
            backgroundLiveAudioActive = false
            MediaPlaybackService.stop(getApplication())
            backgroundGuidePreviewChannelId = state.guidePreviewChannelId
            stopGuidePreview()
            releaseMultiViewSlotsOnly()
            playerPool.releaseAll()
        }
    }

    internal fun onBackgroundFgsPromotionFailed(failedAttemptId: Long) {
        if (!com.dialbird.app.player.BackgroundPlaybackPolicy.shouldFallbackOnPromotionFailure(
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

    // ==================== OPTIONAL ON-DEMAND VOD (IPTV + JELLYFIN) ====================

    private fun getOrCreateIptvVodRepo(): IptvVodRepository = vod.getOrCreateIptvVodRepo()

    private fun getOrCreateJellyfinClient(): JellyfinClient = jellyfin.getOrCreateJellyfinClient()

    private fun jellyfinDeviceName(): String = jellyfin.jellyfinDeviceName()

    private fun jellyfinConfigToUiState(cfg: JellyfinConfig, prev: JellyfinUiState = JellyfinUiState()): JellyfinUiState =
        jellyfin.jellyfinConfigToUiState(cfg, prev)

    private fun syncJellyfinArtworkAuth(cfg: JellyfinConfig) = jellyfin.syncJellyfinArtworkAuth(cfg)

    fun jellyfinServerOrigin(): okhttp3.HttpUrl? = jellyfin.jellyfinServerOrigin()

    fun setIptvVodEnabled(enabled: Boolean) = vod.setIptvVodEnabled(enabled)

    fun selectOnDemandSource(sourceKey: String) {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        _uiState.update { it.copy(selectedOnDemandSourceKey = sourceKey) }
        if (sourceKey == "jellyfin") {
            if (st.jellyfin.isConfigured && (st.jellyfin.views.isEmpty() || jellyfin.jellyfinHomeStale) && !st.jellyfin.isLoadingHome) {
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
            if ((jellyfin.jellyfinHomeStale || (st.jellyfin.views.isEmpty() && st.jellyfin.resumeItems.isEmpty() && st.jellyfin.latestItems.isEmpty())) &&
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

    fun selectIptvVodSource(sourceId: String) = vod.selectIptvVodSource(sourceId)

    fun selectIptvVodKind(kind: VodKind) = vod.selectIptvVodKind(kind)

    fun refreshActiveOnDemand() {
        val st = _uiState.value
        if (!st.showOnDemandTab) return
        if (st.selectedOnDemandSourceKey == "jellyfin" || (st.selectedOnDemandSourceKey.isEmpty() && st.jellyfin.isConfigured)) {
            loadJellyfinHome(forceRefresh = true)
            return
        }
        val sourceId = st.iptvVod.selectedSourceId ?: st.vodCapableSources.firstOrNull()?.id ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        vod.clearSourceCache(sourceId)
        _uiState.update { cur ->
            cur.copy(iptvVod = cur.iptvVod.copy(isLoadingCategories = true, errorMessage = null))
        }
        vod.loadIptvVodCategoriesInternal(source, st.iptvVod.selectedKind, forceRefresh = true)
    }

    fun selectIptvVodCategory(categoryId: String, categoryName: String) =
        vod.selectIptvVodCategory(categoryId, categoryName)

    fun updateIptvVodSearchQuery(query: String) = vod.updateIptvVodSearchQuery(query)

    fun loadMoreIptvVodItems() = vod.loadMoreIptvVodItems()

    private fun resolveVodCategoryName(item: VodCatalogItem, st: MainUiState): String =
        vod.resolveVodCategoryName(item, st)

    fun openIptvVodDetail(item: VodCatalogItem) = vod.openIptvVodDetail(item)

    fun dismissIptvVodDetail() = vod.dismissIptvVodDetail()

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
        resetSessionTrackAndUpNextState()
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
        preserveTrackOverrides: Boolean = false,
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
            preserveTrackOverrides = preserveTrackOverrides,
        )
        val speed = _uiState.value.singlePlayer.playbackSpeed
        if (speed != 1.0f) playerPool.setPlaybackSpeed(0, speed)
        restartStallWatchdog(slot.prepGen)
        if (wantPlay) startWatchProgressTracker()
    }

    // ---- Optional Jellyfin Media Server ----

    fun startJellyfinQuickConnect(rawServerUrl: String) = jellyfin.startJellyfinQuickConnect(rawServerUrl)

    fun cancelJellyfinQuickConnect() = jellyfin.cancelJellyfinQuickConnect()

    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) =
        jellyfin.signInJellyfinWithPassword(rawServerUrl, username, password)

    fun setJellyfinMaxBitrateBps(bitrateBps: Int) = jellyfin.setJellyfinMaxBitrateBps(bitrateBps)

    private fun cancelPendingJellyfinPlaybackPlan() = jellyfin.cancelPendingJellyfinPlaybackPlan()

    fun disconnectJellyfin() = jellyfin.disconnectJellyfin()

    private fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState): String =
        jellyfin.resolveJellyfinViewName(item, st)

    fun loadJellyfinHome(forceRefresh: Boolean = false) = jellyfin.loadJellyfinHome(forceRefresh)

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
        overrideStartPositionMs: Long = C.TIME_UNSET,
    ) {
        val st = _uiState.value
        val resolvedViewName = resolveJellyfinViewName(item, st)
        if (!st.jellyfin.isConfigured || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, st.parent)))) {
            selectSection(NavSection.SETTINGS)
            return
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName) item else item.copy(libraryViewName = resolvedViewName)
        jellyfin.jellyfinPlaybackPlanJob?.cancel()
        jellyfin.jellyfinBackgroundResumePosMs = C.TIME_UNSET
        val planGen = jellyfin.jellyfinPlaybackPlanGen.incrementAndGet()
        val sessionGen = jellyfin.jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        val initialQueue = episodeQueue.ifEmpty { st.jellyfin.detailEpisodes }.map { ep ->
            if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
        }
        val ffmpegOk = playerPool.supportsJellyfinFfmpegAudio
        jellyfin.jellyfinPlaybackPlanJob = jellyfin.playbackPlanScope.launch {
            val cfg = withContext(Dispatchers.IO) { secretStore.getJellyfinConfig() }
            if (!cfg.isConfigured || jellyfin.jellyfinSessionGen.get() != sessionGen) return@launch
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
            if (jellyfin.jellyfinPlaybackPlanGen.get() != planGen ||
                jellyfin.jellyfinSessionGen.get() != sessionGen ||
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
            resetSessionTrackAndUpNextState()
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

    private fun startUpNextCountdown(expectedTarget: ActivePlaybackTarget?) {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = viewModelScope.launch {
            for (sec in UpNextPlaybackPolicy.COUNTDOWN_SEC downTo 1) {
                if (!isHostForeground || activeTarget !== expectedTarget || !_uiState.value.singlePlayer.isSinglePlayerOpen) {
                    _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
                    return@launch
                }
                _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = sec)) }
                delay(1_000L)
            }
            _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
            if (isHostForeground && activeTarget === expectedTarget && _uiState.value.singlePlayer.isSinglePlayerOpen) {
                playNextEpisode()
            }
        }
    }

    fun confirmUpNextNow() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
        playNextEpisode()
    }

    fun cancelUpNextCountdown() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(upNextCountdownSec = 0)) }
    }

    fun playNextEpisode() {
        upNextCountdownJob?.cancel()
        upNextCountdownJob = null
        _uiState.update { cur ->
            if (cur.singlePlayer.upNextCountdownSec == 0) cur
            else cur.copy(singlePlayer = cur.singlePlayer.copy(upNextCountdownSec = 0))
        }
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
            is ActivePlaybackTarget.CatchupProgram -> {
                val nowEpochSec = System.currentTimeMillis() / 1000L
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
        val txUrl = plan.transcodeHlsUrl
        val url = if (usingTranscode && !txUrl.isNullOrBlank()) txUrl else plan.directPlayUrl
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
        val txUrl = target.plan.transcodeHlsUrl
        val baseUrl = if (target.usingTranscode && !txUrl.isNullOrBlank()) {
            txUrl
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
        preserveTrackOverrides: Boolean = false,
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
            preserveTrackOverrides = preserveTrackOverrides,
        )
        val speed = _uiState.value.singlePlayer.playbackSpeed
        if (speed != 1.0f) playerPool.setPlaybackSpeed(0, speed)
        restartStallWatchdog(slot.prepGen)
        val jfClient = jellyfin.client
        val sessionGen = jellyfin.jellyfinSessionGen.get()
        if (jfClient != null && target.plan.playSessionId.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                val jfCfg = secretStore.getJellyfinConfig()
                if (!jfCfg.isConfigured || jellyfin.jellyfinSessionGen.get() != sessionGen) return@launch
                jellyfin.jellyfinReportMutex.withLock {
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

    private fun startJellyfinProgressHeartbeat(target: ActivePlaybackTarget.JellyfinItemTarget) =
        jellyfin.startJellyfinProgressHeartbeat(target)

    private fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ): Unit = jellyfin.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)

    private fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
    ) = jellyfin.reportJellyfinProgressAsync(plan, positionMs, isPaused, isTranscoding, stopped)

    override fun onCleared() {
        jellyfin.onCleared(
            isCasting = _uiState.value.cast.isConnected,
            activeTarget = activeTarget,
            slot0PositionMs = playerPool.getSlot(0)?.player?.currentPosition,
        )
        reminders.onCleared()
        parentFilterJob?.cancel()
        reclassifyJob?.cancel()
        watchProgressJob?.cancel()
        tvHomeChannelSyncJob?.cancel()
        tvHomeWatchNextJob?.cancel()
        multiView.onCleared()
        vod.onCleared()
        sleepTimerJob?.cancel()
        searchJob?.cancel()
        epgReloadJob?.cancel()
        castLoadJob?.cancel()
        castToLocalHandoffJob?.cancel()
        guidePreviewJob?.cancel()
        cast.onCleared()
        activeBgHandoffAttemptId = 0L
        com.dialbird.app.player.MediaPlaybackService.onStartPromotionFailed = null
        pausedByAfrResync = false
        pausedByBackgroundStop = false
        backgroundLiveAudioActive = false
        promotedMultiViewSnapshot = null
        afrResyncJob?.cancel()
        resetSessionTrackAndUpNextState()
        MediaPlaybackService.stop(getApplication())
        lan.onCleared()
        playerPool.releaseAll()
        super.onCleared()
    }

    companion object {
        private const val KEY_NAV_SECTION = "nav_section"
        private const val KEY_SELECTED_BUCKET = "selected_bucket"
        private const val KEY_DIRECTORY_SEARCH = "directory_search"
        private const val KEY_PLAYER_CHANNEL_ID = "player_channel_id"
        private const val KEY_MV_TILE_IDS = "mv_tile_ids"

        internal suspend fun runAtomicBackupCommit(
            withLocks: suspend (suspend () -> Unit) -> Unit,
            validateUnderLocks: suspend () -> Unit,
            commitUnderLocks: suspend () -> Unit,
        ) {
            withLocks {
                validateUnderLocks()
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    commitUnderLocks()
                }
            }
        }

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
