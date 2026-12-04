package com.dialbird.app

import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.LiveScoreAlert
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind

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

data class EpgSearchResult(
    val channel: ChannelEntity,
    val program: EpgProgramEntity,
)

data class ReminderBannerState(
    val reminder: ReminderEntity,
    val channelTitle: String,
    /** True when the reminder was already past due (no auto-tune countdown). The live countdown
     *  is NOT stored here: it lives on DialbirdStore/ReminderController, so the 1 Hz tick does not
     *  republish MainUiState. */
    val missed: Boolean = false,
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
    val qrMatrix: QrMatrix? = null,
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
    val titleOptimizerWords: List<String> = TitleOptimizer.DEFAULT_WORDS,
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
