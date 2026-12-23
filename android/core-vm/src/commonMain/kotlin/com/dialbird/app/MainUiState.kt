package com.dialbird.app

import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CatchupDiagnosticReport
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.VodWatchlistItem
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
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexLibrarySection
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameBoxScore
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.LeagueStandings
import com.dialbird.app.sports.LiveScoreAlert
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind

val NavSection.supportsLiveChannelPreview: Boolean
    get() = this == NavSection.TV_GUIDE || this == NavSection.ALL_CHANNELS || this == NavSection.FAVORITES

/** Ordered onboarding wizard steps resolved dynamically from [EnabledAppModules]. */
enum class OnboardingStepKind {
    WELCOME,
    MODULES,
    MARKETS,
    LEAGUES,
    TEAMS,
    PLEX_SIGN_IN,
    JELLYFIN_SIGN_IN,
    PLAYLIST,
}

/** Returns the active onboarding step sequence for [modules] in canonical wizard order. */
fun resolveOnboardingSteps(modules: EnabledAppModules): List<OnboardingStepKind> = buildList {
    add(OnboardingStepKind.WELCOME)
    add(OnboardingStepKind.MODULES)
    if (modules.effectiveSports) {
        add(OnboardingStepKind.MARKETS)
        add(OnboardingStepKind.LEAGUES)
        add(OnboardingStepKind.TEAMS)
    }
    if (modules.plex) {
        add(OnboardingStepKind.PLEX_SIGN_IN)
    }
    if (modules.jellyfin) {
        add(OnboardingStepKind.JELLYFIN_SIGN_IN)
    }
    if (modules.iptvLive || modules.iptvVod) {
        add(OnboardingStepKind.PLAYLIST)
    }
}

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
        val isManualArchive: Boolean = false,
        val manualStartEpochSec: Long = 0L,
        val manualDurationMinutes: Int = 0,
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
        // Filled in place when the season list lands after playback has started. Recovery, Up Next and
        // Cast compare targets by identity, so replacing the active target would cancel them.
        var nextEpisode: JellyfinItem? = null,
        var episodeQueue: List<JellyfinItem> = emptyList(),
    ) : ActivePlaybackTarget

    data class PlexItemTarget(
        val item: PlexMediaItem,
        val plan: PlexPlaybackPlan,
        val nextEpisode: PlexMediaItem? = null,
        val episodeQueue: List<PlexMediaItem> = emptyList(),
    ) : ActivePlaybackTarget
}

data class EpgSearchResult(
    val channel: ChannelEntity,
    val program: EpgProgramEntity,
)

enum class LiveSearchMatchKind {
    EPG_LIVE,
    CHANNEL_NAME,
    SPORTS_VERIFIED_LIVE,
}

data class LiveNowSearchHit(
    val channel: ChannelEntity,
    val program: EpgProgramEntity? = null,
    val matchKind: LiveSearchMatchKind,
    val verifiedGameLabel: String = "",
    val isVerifiedLiveGame: Boolean = false,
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

data class StreamVariantOption(
    val variantId: String,
    val label: String,
    val streamUrl: String,
    val channelId: String = "",
    val isDispatcharr: Boolean = false,
    val priority: Int = 0,
)

data class ActiveSeriesEpisodeOption(
    val episodeId: String,
    val title: String,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val isCurrent: Boolean = false,
)

data class JellyfinChapterInfo(
    val index: Int,
    val name: String,
    val startMs: Long,
    val imageTag: String = "",
)

data class JellyfinTrickplayInfo(
    val itemId: String,
    val mediaSourceId: String,
    val width: Int,
    val height: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val thumbnailCount: Int,
    val intervalMs: Long,
) {
    val tilesPerSheet: Int
        get() = (tileWidth.coerceAtLeast(1) * tileHeight.coerceAtLeast(1))
}

data class JellyfinTrickplayTileSpec(
    val imageUrl: String,
    val authHeaderValue: String,
    val allowPrivateLan: Boolean,
    val tileIndex: Int,
    val row: Int,
    val column: Int,
    val tileWidthPx: Int,
    val tileHeightPx: Int,
    val gridColumns: Int,
    val gridRows: Int,
    val offsetInTileMs: Long,
    val sessionOnly: Boolean = false,
)

enum class JellyfinSkipSegmentMode {
    OFF,
    PROMPT,
    AUTO_SKIP,
}

enum class MultiViewLayoutPreset(val wireId: String, val maxTiles: Int) {
    TWO_SIDE_BY_SIDE("TWO_SIDE_BY_SIDE", 2),
    PIP("PIP", 2),
    GRID_2X2("2x2", 4),
    FOCUS_1_PLUS_3("1+3", 4),
    ;

    companion object {
        fun fromLayoutId(raw: String?): MultiViewLayoutPreset = when (raw?.trim()?.uppercase()) {
            "TWO_SIDE_BY_SIDE", "1+1", "2-SPLIT" -> TWO_SIDE_BY_SIDE
            "PIP", "PICTURE_IN_PICTURE" -> PIP
            "2X2", "QUAD" -> GRID_2X2
            "1+3", "FOCUS" -> FOCUS_1_PLUS_3
            else -> TWO_SIDE_BY_SIDE
        }
    }
}

data class FollowedProgrammeMatch(
    val ruleId: String,
    val ruleTitleQuery: String,
    val channelId: String,
    val channelTitle: String,
    val programTitle: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val autoRecordScheduled: Boolean = false,
)

enum class ContinueWatchingSource {
    IPTV_VOD,
    PLEX,
    JELLYFIN,
    DVR_RECORDING,
    OFFLINE_VOD,
    REPLAY,
    CATCHUP,
}

data class UnifiedContinueWatchingItem(
    val key: String,
    val source: ContinueWatchingSource,
    val title: String,
    val subtitle: String = "",
    val posterUrl: String = "",
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtEpochMs: Long,
    val completionPercent: Int,
    val progressEntity: PlaybackProgressEntity? = null,
    val plexItem: PlexMediaItem? = null,
    val jellyfinItem: JellyfinItem? = null,
    val recording: Recording? = null,
)

data class SpeedTestUiState(
    val isRunning: Boolean = false,
    val lastResult: SpeedTestHistoryEntry? = null,
    val history: List<SpeedTestHistoryEntry> = emptyList(),
    val error: String? = null,
)

data class ChannelDiagnostics30sSample(
    val elapsedSec: Int,
    val bitrateKbps: Int,
    val bufferedMs: Long,
    val rebufferCount: Int,
    val fps: Float,
    val audioUnderrunCount: Int,
)

data class ChannelDiagnostics30sReport(
    val channelId: String,
    val channelTitle: String,
    val durationSec: Int,
    val completed: Boolean,
    val avgBitrateKbps: Int,
    val minBitrateKbps: Int,
    val maxBitrateKbps: Int,
    val avgBufferedMs: Long,
    val minBufferedMs: Long,
    val totalRebuffers: Int,
    val avgFps: Float,
    val totalAudioUnderruns: Int,
    val bufferStabilityScore: Int,
    val samples: List<ChannelDiagnostics30sSample> = emptyList(),
)

data class ChannelDiagnostics30sState(
    val isRunning: Boolean = false,
    val channelId: String = "",
    val channelTitle: String = "",
    val elapsedSec: Int = 0,
    val totalDurationSec: Int = 30,
    val samples: List<ChannelDiagnostics30sSample> = emptyList(),
    val report: ChannelDiagnostics30sReport? = null,
    val error: String? = null,
)

data class SportsHubUiState(
    val standingsByLeague: Map<String, LeagueStandings> = emptyMap(),
    val activeStandings: LeagueStandings? = null,
    val isLoadingStandings: Boolean = false,
    val standingsError: String? = null,
    val boxScoresByEventId: Map<String, GameBoxScore> = emptyMap(),
    val activeBoxScore: GameBoxScore? = null,
    val isLoadingBoxScore: Boolean = false,
    val boxScoreError: String? = null,
) {
    internal fun invalidateFinishedGames(games: List<GameEventItem>): SportsHubUiState {
        if (boxScoresByEventId.isEmpty() && activeBoxScore == null) return this
        val finished = games.filter { it.isCompleted }.mapTo(HashSet()) { it.gameId }
        if (finished.isEmpty()) return this
        fun expired(box: GameBoxScore) = box.gameId in finished && !box.isFinal
        val retained = boxScoresByEventId.filterValues { !expired(it) }
        val active = activeBoxScore?.takeUnless(::expired)
        if (retained.size == boxScoresByEventId.size && active === activeBoxScore) return this
        return copy(boxScoresByEventId = retained, activeBoxScore = active)
    }
}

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
    val isPlexPlayback: Boolean = false,
    val activePlexPlayMethod: String = "",
    val activePlexRouteTier: String = "",
    val activePlexAudioDecision: String = "",
    val activePlexVideoDecision: String = "",
    val hasNextEpisode: Boolean = false,
    val nextEpisodeTitle: String = "",
    val upNextCountdownSec: Int = 0,
    val upNextIsCatchup: Boolean = false,
    val audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
    val activeEngineBackend: String = "",
    val activeMediaSegments: List<JellyfinMediaSegment> = emptyList(),
    val isOfflinePlayback: Boolean = false,
    val streamVariants: List<StreamVariantOption> = emptyList(),
    val activeStreamVariantId: String? = null,
    val adjacentEpisodes: List<ActiveSeriesEpisodeOption> = emptyList(),
    val activeEpisodeId: String = "",
    val activeIntroDbSegments: List<IntroDbSegment> = emptyList(),
    val jellyfinChapters: List<JellyfinChapterInfo> = emptyList(),
    val jellyfinTrickplay: JellyfinTrickplayInfo? = null,
) {
    val supportsSkipSegments: Boolean
        get() = isJellyfinPlayback || isPlexPlayback || (isIptvVodPlayback && activeIntroDbSegments.isNotEmpty())

    fun activeSkipSegment(positionMs: Long): JellyfinMediaSegment? {
        if (positionMs < 0L || activeMediaSegments.isEmpty()) return null
        return activeMediaSegments.firstOrNull { seg ->
            seg.type.isSkippable &&
                positionMs >= seg.startMs &&
                positionMs < seg.endMs
        }
    }
}

data class CatchupDiagnosticsState(
    val isLoading: Boolean = false,
    val channelId: String = "",
    val channelTitle: String = "",
    val report: CatchupDiagnosticReport? = null,
    val error: String? = null,
)

data class UserSyncStatus(
    val isSyncing: Boolean = false,
    val isTesting: Boolean = false,
    val isConfigured: Boolean = false,
    val hasPassword: Boolean = false,
    val hasPassphrase: Boolean = false,
    val lastSyncEpochMs: Long = 0L,
    val lastSyncSummary: String = "",
    val lastSyncError: String? = null,
    val testOk: Boolean? = null,
    val testMessage: String? = null,
    val pendingParentalRelaxations: List<com.dialbird.app.data.config.SyncParentalRelaxation> = emptyList(),
    val pendingParentalReviewId: Long = 0L,
)

data class MultiViewUiState(
    val layout: String = "2-split",
    val tileChannels: List<ChannelEntity> = emptyList(),
    val focusedTileIndex: Int = 0,
    val audioPlayingTileIndex: Int = 0,
    val statusNotice: String = "",
    val tileErrors: Map<Int, String> = emptyMap(),
    val tileErrorCodes: Map<Int, PlaybackErrorCode> = emptyMap(),
    val primaryTileIndex: Int = 0,
    val zoomedTileIndex: Int? = null,
) {
    val layoutPreset: MultiViewLayoutPreset
        get() = MultiViewLayoutPreset.fromLayoutId(layout)

    fun effectiveMaxTiles(budget: MultiViewBudget): Int = budget.maxTilesForLayout(layout)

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
    // Advances after persistence even if only the concealed password changed.
    val saveRevision: Long = 0L,
)

data class JellyfinUiState(
    val enabled: Boolean = false,
    val isConfigured: Boolean = false,
    val sessionRevision: Int = 0,
    val serverUrl: String = "",
    val serverName: String = "",
    val username: String = "",
    val userId: String = "",
    val maxStreamingBitrateBps: Int = 0,
    val quickConnectCode: String = "",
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

data class PlexUiState(
    val isSigningIn: Boolean = false,
    val pinId: Long = 0L,
    val pinCode: String = "",
    val pinLinkUrl: String = "https://plex.tv/link",
    val pinExpiresAtEpochSec: Long = 0L,
    val pinExpiresAtText: String = "",
    val isConfigured: Boolean = false,
    val sessionRevision: Int = 0,
    val username: String = "",
    val serverName: String = "",
    val serverMachineId: String = "",
    val activeRouteTier: PlexRouteTier? = null,
    val activeBaseUrl: String = "",
    val activeRouteLatencyMs: Long = 0L,
    val homeUsers: List<PlexHomeUser> = emptyList(),
    val homeUsersHydrated: Boolean = false,
    val activeHomeUserUuid: String = "",
    val activeHomeUserTitle: String = "",
    val homeSessionLocked: Boolean = false,
    val sections: List<PlexLibrarySection> = emptyList(),
    val selectedSectionKey: String? = null,
    val hubs: List<PlexHub> = emptyList(),
    val sectionItems: List<PlexMediaItem> = emptyList(),
    val sectionHasMore: Boolean = false,
    val sectionNextOffset: Int = 0,
    val detailItem: PlexMediaItem? = null,
    val detailChildren: List<PlexMediaItem> = emptyList(),
    val searchQuery: String = "",
    val searchResults: List<PlexMediaItem> = emptyList(),
    val smartRules: List<PlexDownloadRuleEntity> = emptyList(),
    val smbMappings: List<PlexSmbPathMapping> = emptyList(),
    val allowSmbDirectPath: Boolean = true,
    val smbHostOverride: String = "",
    val smbUsername: String = "",
    val hasSmbPassword: Boolean = false,
    val smbDomain: String = "",
    val smbAllowUnencryptedSmb2Fallback: Boolean = false,
    val preferredPlaybackMode: PlexPlaybackMode = PlexPlaybackMode.AUTO,
    val remoteMaxBitrateKbps: Int = 20_000,
    val transcodeMaxBitrateKbps: Int = 12_000,
    val isLoadingHome: Boolean = false,
    val isLoadingItems: Boolean = false,
    val isLoadingDetail: Boolean = false,
    val isRacingEndpoint: Boolean = false,
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val accountScope: String? = null,
    val artworkScope: String = "",
    val artworkProfileId: String = "",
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

data class GuideCombinedSearchResult(
    val programHits: List<EpgSearchResult> = emptyList(),
    val liveNowHits: List<LiveNowSearchHit> = emptyList(),
)

data class MainUiState(
    val parent: ParentRules = ParentRules(),
    val recordings: List<Recording> = emptyList(),
    val activeSection: NavSection = NavSection.TV_GUIDE,
    val activeSportsTab: SportsSubTab = SportsSubTab.GAME_HUB,
    val catalogRevision: Long = 0L,
    val epgRevision: Long = 0L,
    val epgSummaryEpochSec: Long = 0L,
    val isHostWindowVisible: Boolean = true,
    val sources: List<PlaylistSourceEntity> = emptyList(),
    val visibleChannels: List<ChannelEntity> = emptyList(),
    val allEnabledChannels: List<ChannelEntity> = emptyList(),
    val buckets: List<String> = emptyList(),
    val selectedBucket: String? = null,
    val tvGuideGridMode: Boolean = true,
    val tvGuideFavoritesOnly: Boolean = false,
    val guidePreviewChannelId: String? = null,
    val directorySearchQuery: String = "",
    val guideSearchQuery: String = "",
    val guideSearchRequestSeq: Long = 0L,
    val guideSearchConsumedSeq: Long = 0L,
    val directoryFavoritesOnly: Boolean = false,
    val ftsSearchChannelIds: Set<String>? = null,
    val epgSearchResults: List<EpgSearchResult> = emptyList(),
    val liveNowSearchResults: List<LiveNowSearchHit> = emptyList(),
    val groupPrefs: Map<String, GroupPrefEntity> = emptyMap(),
    val hiddenGroups: Set<String> = emptySet(),
    val channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    val channelGrouping: ChannelGrouping = ChannelGrouping.EMPTY,
    val channelGroupingProfileId: String? = null,
    val favoriteChannelIds: Set<String> = emptySet(),
    val favoriteOrderIds: List<String> = emptyList(),
    val recentChannelIds: List<String> = emptyList(),
    val epgByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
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
    val sportsRefreshing: Boolean = false,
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
    val customSeedImportPending: Boolean = false,
    val customSeedImportError: String? = null,
    val customSeedRecoveryRequired: Boolean = false,
    val onboardingInitialStep: Int = 0,
    val onboardingInitialStepKind: OnboardingStepKind? = null,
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
    // M120: Distinguishes full Room catalog projection from the capped 2,500-channel startup cache,
    // and tracks when startup Plex/Jellyfin credentials have been hydrated into UI state.
    val catalogFromDatabase: Boolean = false,
    val startupCredentialsHydrated: Boolean = false,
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
    val titleOptimizerEnabled: Boolean = TitleOptimizer.DEFAULT_ENABLED,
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
    /** D-20 (Desktop): minutes without input before an unlocked parental/Kids-settings session re-locks; 0 = off. */
    val parentalIdleRelockMinutes: Int = com.dialbird.app.vm.ParentalIdleRelockPolicy.DEFAULT_MINUTES,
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
    val activeProfile: UserProfileEntity = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
    val profiles: List<UserProfileEntity> = listOf(activeProfile),
    val showProfilePicker: Boolean = false,
    val kidsSettingsUnlocked: Boolean = false,
    val catchupDiagnostics: CatchupDiagnosticsState = CatchupDiagnosticsState(),
    val audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
    val playbackEnginePreference: PlaybackEnginePreference = PlaybackEnginePreference.AUTO,
    val vodDownloads: List<VodDownloadEntity> = emptyList(),
    val tmdbConfigured: Boolean = false,
    val tmdbMetadataByKey: Map<String, VodMetadataCacheEntity> = emptyMap(),
    val personFilterQuery: String = "",
    val userSyncConfig: UserSyncConfig = UserSyncConfig(),
    val userSyncStatus: UserSyncStatus = UserSyncStatus(),
    val enabledModules: EnabledAppModules = EnabledAppModules(),
    val modulesConfigured: Boolean = false,
    val plex: PlexUiState = PlexUiState(),
    val doviProfile7Mode: DoviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
    val pgsHdrBrightnessPercent: Int = 70,
    val useLibassForAss: Boolean = true,
    val forceTrueHdPassthrough: Boolean = false,
    val plexAudioPassthroughCodecs: Set<PlexAudioPassthroughCodec> = PlayerEngineConfig.DEFAULT_PLEX_PASSTHROUGH_CODECS,
    val plexSubtitlePolicy: PlexSubtitlePolicy = PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN,
    val showFormatBadges: Boolean = true,
    val subUseMargins: Boolean = false,
    val simpleTvMode: Boolean = false,
    val rewindOnResumeSec: Int = 0,
    val watchedThresholdPercent: Int = 90,
    val dohEnabled: Boolean = false,
    val dohProvider: DohProvider = DohProvider.CLOUDFLARE,
    val vodWatchlist: List<VodWatchlistItem> = emptyList(),
    val followedProgrammes: List<FollowedProgrammeRule> = emptyList(),
    val upcomingFollowedMatches: List<FollowedProgrammeMatch> = emptyList(),
    val unifiedContinueWatching: List<UnifiedContinueWatchingItem> = emptyList(),
    val introDbEnabled: Boolean = false,
    val jellyfinSkipMode: JellyfinSkipSegmentMode = JellyfinSkipSegmentMode.PROMPT,
    val offlineMaxStorageGb: Int = 0,
    val speedTest: SpeedTestUiState = SpeedTestUiState(),
    val channelDiagnostics30s: ChannelDiagnostics30sState = ChannelDiagnostics30sState(),
    val sports: SportsHubUiState = SportsHubUiState(),
    val isHostForeground: Boolean = true,
    /**
     * D-25: the native video engine (Desktop libmpv) is missing, quarantined or failed to start. Drives a
     * persistent banner until playback succeeds again; never set on platforms without a loadable engine library.
     */
    val playerEngineUnavailable: Boolean = false,
    /** M18: Recording IDs trashed for the active profile; excluded from Continue Watching, Watch Next, Home rails & deep links. */
    val trashedRecordingIds: Set<String> = emptySet(),
    /** v3.6.0: Session-scoped live libmpv picture adjustments & compare-original toggle. */
    val pictureAdjustments: com.dialbird.app.player.PictureAdjustments = com.dialbird.app.player.PictureAdjustments.DEFAULT,
    val pictureCompareOriginal: Boolean = false,
) {
    val effectiveParentRules: ParentRules get() = ParentalGate.effectiveRules(parent, activeProfile)

    /** The locked cold-start placeholder (D-17) stays restricted even if a Kids-settings unlock slipped through. */
    val isKidsModeRestricted: Boolean
        get() = activeProfile.isKidsProfile && (!kidsSettingsUnlocked || isProfileSelectionRequired)

    val isMutationRestricted: Boolean
        get() = parent.restricted || isKidsModeRestricted

    /**
     * M106: True while a fullscreen blocking overlay (seed import, onboarding wizard, or profile picker)
     * hides the reminder banner; suppresses in-app banner creation and pauses/defers auto-tune countdowns.
     */
    val isReminderPresentationBlocked: Boolean
        get() = customSeedImportPending ||
            customSeedImportError != null ||
            showOnboardingOverlay ||
            isProfileSelectionRequired ||
            isProfilePickerVisible

    /**
     * D-17: cold start restored a PIN-protected profile, so a locked placeholder is active and the profile
     * picker must stay open (non-dismissible) until a profile is picked and its PIN entered.
     */
    val isProfileSelectionRequired: Boolean
        get() = activeProfile.id == com.dialbird.app.vm.ProfileController.LOCKED_PROFILE_ID

    /** Whether the profile picker overlay is presented (it needs another profile to pick, unless required). */
    val isProfilePickerVisible: Boolean
        get() = showProfilePicker && (profiles.size > 1 || isProfileSelectionRequired)

    /**
     * Parent PIN verified this session: parental controls are enabled and unlocked, or a Kids
     * profile's settings were unlocked with the admin PIN. Always false while D-17 locked startup
     * profile selection is required.
     */
    val isParentPinVerified: Boolean
        get() = !isProfileSelectionRequired && (
            (parent.enabled && parent.unlocked) ||
                (activeProfile.isKidsProfile && kidsSettingsUnlocked)
            )

    /**
     * Whether the active profile may switch Plex Home to [targetUuid]. Switching to the profile's own
     * bound Plex Home user is always allowed. Otherwise mutation-restricted profiles are rejected, and
     * Kids profiles or profiles bound to a different Plex Home user need the parent PIN verified.
     */
    fun allowsPlexHomeSwitchTo(targetUuid: String): Boolean {
        val target = targetUuid.trim()
        if (target.isEmpty()) return false
        val bound = activeProfile.plexHomeUserUuid?.trim().orEmpty()
        if (bound.isNotEmpty() && target.equals(bound, ignoreCase = true)) return true
        if (isMutationRestricted) return false
        val needsParentPin = activeProfile.isKidsProfile || bound.isNotEmpty()
        return !needsParentPin || isParentPinVerified
    }

    /** UI flag: true when the Plex Home switcher may offer users other than the profile's bound one. */
    val canSwitchPlexHomeUser: Boolean
        get() = !isMutationRestricted &&
            (!(activeProfile.isKidsProfile || !activeProfile.plexHomeUserUuid.isNullOrBlank()) || isParentPinVerified)

    val isPipAvailable: Boolean
        get() = supportsHandheldPip && !cast.isConnectingOrConnected

    val vodCapableSources: List<PlaylistSourceEntity> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        sources.filter {
            it.enabled && it.sourceType != SourceType.HDHOMERUN.name && it.sourceType != SourceType.DISPATCHARR.name
        }
    }

    @kotlin.concurrent.Volatile
    private var cachedCatchupIds: Set<String>? = null

    internal fun inheritCatalogCaches(previous: MainUiState) {
        if (allEnabledChannels === previous.allEnabledChannels && sources === previous.sources) {
            cachedCatchupIds = previous.cachedCatchupIds
        }
    }

    val catchupCapableSourceIds: Set<String>
        get() = cachedCatchupIds ?: computeCatchupSourceIds().also { cachedCatchupIds = it }

    private fun computeCatchupSourceIds(): Set<String> {
        val eligibleSourceIds = sources
            .asSequence()
            .filter { it.enabled && it.sourceType != SourceType.STALKER.name }
            .mapTo(HashSet()) { it.id }
        return if (eligibleSourceIds.isEmpty()) {
            emptySet()
        } else {
            buildSet {
                for (ch in allEnabledChannels) {
                    if (ch.hasCatchup && ch.sourceId in eligibleSourceIds) add(ch.sourceId)
                }
            }
        }
    }

    val showOnDemandTab: Boolean
        get() {
            if (effectiveParentRules.restricted && effectiveParentRules.lockReplays) return false
            return if (modulesConfigured) {
                enabledModules.hasAnyVod && (
                    enabledModules.plex ||
                        (enabledModules.jellyfin && (jellyfin.isConfigured || !enabledModules.iptvLive)) ||
                        (enabledModules.iptvVod && iptvVodEnabled && vodCapableSources.isNotEmpty())
                    )
            } else {
                (enabledModules.plex && plex.isConfigured) ||
                    jellyfin.isConfigured ||
                    (iptvVodEnabled && vodCapableSources.isNotEmpty())
            }
        }
}

/** Focused domain UI state slices (P2-02) to minimize Compose/SwiftUI recomposition churn. */
data class CatalogUiState(
    val sources: List<PlaylistSourceEntity> = emptyList(),
    val visibleChannels: List<ChannelEntity> = emptyList(),
    val allEnabledChannels: List<ChannelEntity> = emptyList(),
    val catalogRevision: Long = 0L,
    val buckets: List<String> = emptyList(),
    val selectedBucket: String? = null,
    val groupPrefs: Map<String, GroupPrefEntity> = emptyMap(),
    val hiddenGroups: Set<String> = emptySet(),
    val channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    val channelGrouping: ChannelGrouping = ChannelGrouping.EMPTY,
    val favoriteChannelIds: Set<String> = emptySet(),
    val favoriteOrderIds: List<String> = emptyList(),
    val recentChannelIds: List<String> = emptyList(),
    val availableCustomGroups: List<String> = emptyList(),
    val hasLoadedCatalog: Boolean = false,
    val isSyncing: Boolean = false,
    val unhealthyChannelIds: Set<String> = emptySet(),
    val showUnhealthyFeeds: Boolean = true,
    val verifiedStreamStats: Map<String, VerifiedStreamStats> = emptyMap(),
    val vodCapableSources: List<PlaylistSourceEntity> = emptyList(),
    val catchupCapableSourceIds: Set<String> = emptySet(),
)

data class PlaybackUiState(
    val singlePlayer: ActivePlaybackState = ActivePlaybackState(),
    val multiView: MultiViewUiState = MultiViewUiState(),
    val multiViewBudget: MultiViewBudget = MultiViewBudget(0, 2, 0, false, emptyList()),
    val canReturnToMultiView: Boolean = false,
    val cast: CastSessionUiState = CastSessionUiState(),
    val showCastCredentialWarning: Boolean = false,
    val isInPictureInPictureMode: Boolean = false,
    val supportsHandheldPip: Boolean = false,
    val supportsTvPip: Boolean = false,
    val playerEngineUnavailable: Boolean = false,
    val audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
    val playbackEnginePreference: PlaybackEnginePreference = PlaybackEnginePreference.AUTO,
    val showStatsForNerds: Boolean = false,
    val showFormatBadges: Boolean = true,
)

data class EpgUiState(
    val epgByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
    val epgRevision: Long = 0L,
    val epgSummaryEpochSec: Long = 0L,
    val replayWindowProgramsByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
    val epgSearchResults: List<EpgSearchResult> = emptyList(),
    val liveNowSearchResults: List<LiveNowSearchHit> = emptyList(),
    val guideSearchQuery: String = "",
    val tvGuideGridMode: Boolean = true,
    val tvGuideFavoritesOnly: Boolean = false,
    val tvGuideReplaysOnly: Boolean = false,
    val guidePreviewChannelId: String? = null,
    val guideHealth: GuideHealthSummary = GuideHealthSummary(),
    val guideHealthBySource: Map<String, SourceGuideHealthEntry> = emptyMap(),
    val catchupDiagnostics: CatchupDiagnosticsState = CatchupDiagnosticsState(),
)

data class VodHubUiState(
    val iptvVod: IptvVodUiState = IptvVodUiState(),
    val jellyfin: JellyfinUiState = JellyfinUiState(),
    val plex: PlexUiState = PlexUiState(),
    val vodDownloads: List<VodDownloadEntity> = emptyList(),
    val vodWatchlist: List<VodWatchlistItem> = emptyList(),
    val unifiedContinueWatching: List<UnifiedContinueWatchingItem> = emptyList(),
    val continueWatching: List<PlaybackProgressEntity> = emptyList(),
    val progressByKey: Map<String, PlaybackProgressEntity> = emptyMap(),
    val tmdbConfigured: Boolean = false,
    val tmdbMetadataByKey: Map<String, VodMetadataCacheEntity> = emptyMap(),
    val personFilterQuery: String = "",
    val selectedOnDemandSourceKey: String = "",
    val iptvVodEnabled: Boolean = false,
    val showOnDemandTab: Boolean = false,
)

data class SecurityProfileUiState(
    val parent: ParentRules = ParentRules(),
    val activeProfile: UserProfileEntity = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
    val profiles: List<UserProfileEntity> = listOf(activeProfile),
    val showProfilePicker: Boolean = false,
    val kidsSettingsUnlocked: Boolean = false,
    val biometricParentalEnabled: Boolean = false,
    val parentalIdleRelockMinutes: Int = com.dialbird.app.vm.ParentalIdleRelockPolicy.DEFAULT_MINUTES,
    val effectiveParentRules: ParentRules = ParentRules(),
    val isKidsModeRestricted: Boolean = false,
    val isMutationRestricted: Boolean = false,
    val isProfileSelectionRequired: Boolean = false,
    val isProfilePickerVisible: Boolean = false,
    val isParentPinVerified: Boolean = false,
    val canSwitchPlexHomeUser: Boolean = true,
)

data class SettingsUiState(
    val enabledModules: EnabledAppModules = EnabledAppModules(),
    val modulesConfigured: Boolean = false,
    val appLanguageTag: String = "",
    val themeMode: AppThemeMode = AppThemeMode.DARK_OLED,
    val themeLightStartMin: Int = 7 * 60,
    val themeDarkStartMin: Int = 20 * 60,
    val useDeviceLocalTimezone: Boolean = true,
    val manualTimezoneId: String = "",
    val use24HourTime: Boolean = false,
    val autoResumeLastChannel: Boolean = false,
    val defaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    val bgSyncEnabled: Boolean = true,
    val bgSyncScope: BackgroundSyncScope = BackgroundSyncScope.FULL_CATALOG_AND_EPG,
    val epgRefreshIntervalHours: Int = 12,
    val syncOnLaunch: Boolean = true,
    val syncOnMetered: Boolean = false,
    val startupCatalogCacheEnabled: Boolean = true,
    val afrMode: AfrMode = AfrMode.SEAMLESS_ONLY,
    val afrScope: AfrScope = AfrScope.ALL,
    val afrSwitchDelayMs: Int = 0,
    val liveBufferProfile: LiveBufferProfile = LiveBufferProfile.NORMAL,
    val audioOutputMode: AudioOutputMode = AudioOutputMode.AUTO,
    val videoDecoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
    val abrPolicy: AbrPolicy = AbrPolicy.AUTO_ABR,
    val tunneledPlayback: Boolean = false,
    val audioSyncOffsetMs: Int = 0,
    val stereoDownmix: Boolean = false,
    val broadcastLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF,
    val liveTimeshiftSec: Int = 0,
    val strictHttpsCredentials: Boolean = false,
    val allowedCountries: Set<String> = emptySet(),
    val countryFilterIncludeUntagged: Boolean = true,
    val countryFilterMode: CountryFilterMode = CountryFilterMode.INCLUDE_ONLY,
    val titleOptimizerEnabled: Boolean = TitleOptimizer.DEFAULT_ENABLED,
    val titleOptimizerStripCountryPrefixes: Boolean = true,
    val titleOptimizerWords: List<String> = TitleOptimizer.DEFAULT_WORDS,
    val remoteKeyBindings: RemoteKeyBindings = RemoteKeyBindings(),
    val captionStyle: CaptionStylePrefs = CaptionStylePrefs(),
    val tvPipEnabled: Boolean = false,
    val bgAudioEnabled: Boolean = false,
    val dohEnabled: Boolean = false,
    val dohProvider: DohProvider = DohProvider.CLOUDFLARE,
    val introDbEnabled: Boolean = false,
    val jellyfinSkipMode: JellyfinSkipSegmentMode = JellyfinSkipSegmentMode.PROMPT,
    val offlineMaxStorageGb: Int = 0,
    val doviProfile7Mode: DoviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
    val pgsHdrBrightnessPercent: Int = 70,
    val useLibassForAss: Boolean = true,
    val forceTrueHdPassthrough: Boolean = false,
    val plexAudioPassthroughCodecs: Set<PlexAudioPassthroughCodec> = PlayerEngineConfig.DEFAULT_PLEX_PASSTHROUGH_CODECS,
    val plexSubtitlePolicy: PlexSubtitlePolicy = PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN,
    val simpleTvMode: Boolean = false,
    val rewindOnResumeSec: Int = 0,
    val watchedThresholdPercent: Int = 90,
    val autoPlayNextEpisode: Boolean = true,
    val preferredVodAudioLang: String = "",
    val preferredVodSubtitleLang: String = "",
    val userSyncConfig: UserSyncConfig = UserSyncConfig(),
    val userSyncStatus: UserSyncStatus = UserSyncStatus(),
)

data class DiagnosticsUiState(
    val speedTest: SpeedTestUiState = SpeedTestUiState(),
    val channelDiagnostics30s: ChannelDiagnostics30sState = ChannelDiagnostics30sState(),
    val startupCacheStats: StartupCacheStats = StartupCacheStats(),
    val lanSetup: LanSetupUiState = LanSetupUiState(),
    val isHostForeground: Boolean = true,
    val playerEngineUnavailable: Boolean = false,
)

fun MainUiState.toCatalogUiState(): CatalogUiState = CatalogUiState(
    sources = sources,
    visibleChannels = visibleChannels,
    allEnabledChannels = allEnabledChannels,
    catalogRevision = catalogRevision,
    buckets = buckets,
    selectedBucket = selectedBucket,
    groupPrefs = groupPrefs,
    hiddenGroups = hiddenGroups,
    channelPrefs = channelPrefs,
    channelGrouping = channelGrouping,
    favoriteChannelIds = favoriteChannelIds,
    favoriteOrderIds = favoriteOrderIds,
    recentChannelIds = recentChannelIds,
    availableCustomGroups = availableCustomGroups,
    hasLoadedCatalog = hasLoadedCatalog,
    isSyncing = isSyncing,
    unhealthyChannelIds = unhealthyChannelIds,
    showUnhealthyFeeds = showUnhealthyFeeds,
    verifiedStreamStats = verifiedStreamStats,
    vodCapableSources = vodCapableSources,
    catchupCapableSourceIds = catchupCapableSourceIds,
)

fun MainUiState.toPlaybackUiState(): PlaybackUiState = PlaybackUiState(
    singlePlayer = singlePlayer,
    multiView = multiView,
    multiViewBudget = multiViewBudget,
    canReturnToMultiView = canReturnToMultiView,
    cast = cast,
    showCastCredentialWarning = showCastCredentialWarning,
    isInPictureInPictureMode = isInPictureInPictureMode,
    supportsHandheldPip = supportsHandheldPip,
    supportsTvPip = supportsTvPip,
    playerEngineUnavailable = playerEngineUnavailable,
    audioGainPercent = audioGainPercent,
    playbackEnginePreference = playbackEnginePreference,
    showStatsForNerds = showStatsForNerds,
    showFormatBadges = showFormatBadges,
)

fun MainUiState.toEpgUiState(): EpgUiState = EpgUiState(
    epgByChannelId = epgByChannelId,
    epgRevision = epgRevision,
    epgSummaryEpochSec = epgSummaryEpochSec,
    replayWindowProgramsByChannelId = replayWindowProgramsByChannelId,
    epgSearchResults = epgSearchResults,
    liveNowSearchResults = liveNowSearchResults,
    guideSearchQuery = guideSearchQuery,
    tvGuideGridMode = tvGuideGridMode,
    tvGuideFavoritesOnly = tvGuideFavoritesOnly,
    tvGuideReplaysOnly = tvGuideReplaysOnly,
    guidePreviewChannelId = guidePreviewChannelId,
    guideHealth = guideHealth,
    guideHealthBySource = guideHealthBySource,
    catchupDiagnostics = catchupDiagnostics,
)

fun MainUiState.toVodHubUiState(): VodHubUiState = VodHubUiState(
    iptvVod = iptvVod,
    jellyfin = jellyfin,
    plex = plex,
    vodDownloads = vodDownloads,
    vodWatchlist = vodWatchlist,
    unifiedContinueWatching = unifiedContinueWatching,
    continueWatching = continueWatching,
    progressByKey = progressByKey,
    tmdbConfigured = tmdbConfigured,
    tmdbMetadataByKey = tmdbMetadataByKey,
    personFilterQuery = personFilterQuery,
    selectedOnDemandSourceKey = selectedOnDemandSourceKey,
    iptvVodEnabled = iptvVodEnabled,
    showOnDemandTab = showOnDemandTab,
)

fun MainUiState.toSecurityProfileUiState(): SecurityProfileUiState = SecurityProfileUiState(
    parent = parent,
    activeProfile = activeProfile,
    profiles = profiles,
    showProfilePicker = showProfilePicker,
    kidsSettingsUnlocked = kidsSettingsUnlocked,
    biometricParentalEnabled = biometricParentalEnabled,
    parentalIdleRelockMinutes = parentalIdleRelockMinutes,
    effectiveParentRules = effectiveParentRules,
    isKidsModeRestricted = isKidsModeRestricted,
    isMutationRestricted = isMutationRestricted,
    isProfileSelectionRequired = isProfileSelectionRequired,
    isProfilePickerVisible = isProfilePickerVisible,
    isParentPinVerified = isParentPinVerified,
    canSwitchPlexHomeUser = canSwitchPlexHomeUser,
)

fun MainUiState.toSettingsUiState(): SettingsUiState = SettingsUiState(
    enabledModules = enabledModules,
    modulesConfigured = modulesConfigured,
    appLanguageTag = appLanguageTag,
    themeMode = themeMode,
    themeLightStartMin = themeLightStartMin,
    themeDarkStartMin = themeDarkStartMin,
    useDeviceLocalTimezone = useDeviceLocalTimezone,
    manualTimezoneId = manualTimezoneId,
    use24HourTime = use24HourTime,
    autoResumeLastChannel = autoResumeLastChannel,
    defaultUserAgent = defaultUserAgent,
    bgSyncEnabled = bgSyncEnabled,
    bgSyncScope = bgSyncScope,
    epgRefreshIntervalHours = epgRefreshIntervalHours,
    syncOnLaunch = syncOnLaunch,
    syncOnMetered = syncOnMetered,
    startupCatalogCacheEnabled = startupCatalogCacheEnabled,
    afrMode = afrMode,
    afrScope = afrScope,
    afrSwitchDelayMs = afrSwitchDelayMs,
    liveBufferProfile = liveBufferProfile,
    audioOutputMode = audioOutputMode,
    videoDecoderMode = videoDecoderMode,
    abrPolicy = abrPolicy,
    tunneledPlayback = tunneledPlayback,
    audioSyncOffsetMs = audioSyncOffsetMs,
    stereoDownmix = stereoDownmix,
    broadcastLoudnessMode = broadcastLoudnessMode,
    liveTimeshiftSec = liveTimeshiftSec,
    strictHttpsCredentials = strictHttpsCredentials,
    allowedCountries = allowedCountries,
    countryFilterIncludeUntagged = countryFilterIncludeUntagged,
    countryFilterMode = countryFilterMode,
    titleOptimizerEnabled = titleOptimizerEnabled,
    titleOptimizerStripCountryPrefixes = titleOptimizerStripCountryPrefixes,
    titleOptimizerWords = titleOptimizerWords,
    remoteKeyBindings = remoteKeyBindings,
    captionStyle = captionStyle,
    tvPipEnabled = tvPipEnabled,
    bgAudioEnabled = bgAudioEnabled,
    dohEnabled = dohEnabled,
    dohProvider = dohProvider,
    introDbEnabled = introDbEnabled,
    jellyfinSkipMode = jellyfinSkipMode,
    offlineMaxStorageGb = offlineMaxStorageGb,
    doviProfile7Mode = doviProfile7Mode,
    pgsHdrBrightnessPercent = pgsHdrBrightnessPercent,
    useLibassForAss = useLibassForAss,
    forceTrueHdPassthrough = forceTrueHdPassthrough,
    plexAudioPassthroughCodecs = plexAudioPassthroughCodecs,
    plexSubtitlePolicy = plexSubtitlePolicy,
    simpleTvMode = simpleTvMode,
    rewindOnResumeSec = rewindOnResumeSec,
    watchedThresholdPercent = watchedThresholdPercent,
    autoPlayNextEpisode = autoPlayNextEpisode,
    preferredVodAudioLang = preferredVodAudioLang,
    preferredVodSubtitleLang = preferredVodSubtitleLang,
    userSyncConfig = userSyncConfig,
    userSyncStatus = userSyncStatus,
)

fun MainUiState.toDiagnosticsUiState(): DiagnosticsUiState = DiagnosticsUiState(
    speedTest = speedTest,
    channelDiagnostics30s = channelDiagnostics30s,
    startupCacheStats = startupCacheStats,
    lanSetup = lanSetup,
    isHostForeground = isHostForeground,
    playerEngineUnavailable = playerEngineUnavailable,
)
