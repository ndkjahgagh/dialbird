package com.dialbird.app

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.exoplayer.source.BehindLiveWindowException
import com.dialbird.app.data.config.BackupChannelPrefEntry
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.LiveTimeshiftPolicy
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
import com.dialbird.app.recording.RecordingService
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
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AudioOutputMode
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
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.sports.SportsConfigBundle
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

data class ActivePlaybackState(
    val isSinglePlayerOpen: Boolean = false,
    val title: String = "",
    val subtitle: String = "",
    val activeChannelId: String = "",
    val activeSourceId: String = "",
    val isLiveStream: Boolean = true,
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
    val activeCues: List<Cue> = emptyList(),
    val currentProgramTitle: String = "",
    val currentProgramStartSec: Long = 0L,
    val currentProgramEndSec: Long = 0L,
    val nextProgramTitle: String = "",
    val videoDecoderOverride: VideoDecoderMode? = null,
    val sleepTimerRemainingSec: Int? = null,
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
    val domain: String = "",
)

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
    val syncStatusText: String = "",
    val toastMessage: String? = null,
    val toastAction: ToastAction? = null,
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
    val epgRefreshIntervalHours: Int = 12,
    val syncOnMetered: Boolean = false,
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
) {
    val isPipAvailable: Boolean
        get() = supportsHandheldPip || (supportsTvPip && tvPipEnabled)
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val parental = ParentalControls(app)
    private var parentSession = 0L
    private var rawReplays: List<SportsReplayEntity> = emptyList()
    private var rawContinueWatching: List<PlaybackProgressEntity> = emptyList()
    private val db = DialbirdDatabase.getInstance(app)
    val secretStore = CredentialStore.getInstance(app)
    private val httpClient = IptvHttpClient()
    private val syncRepository = SyncRepository(db, secretStore, httpClient, app.contentResolver, app)
    private val sportsConfigLoader = SportsConfigLoader(app)
    private val espnClient = EspnClient(httpClient)
    private val feedHealthStore = FeedHealthStore()
    val playerPool = IptvPlayerPool(app)
    private val circuitBreaker = FailoverCircuitBreaker()

    private var sportsBundle: SportsConfigBundle = SportsConfigBundle()
    private var lastEspnSnapshot: EspnFetchSnapshot? = null
    @Volatile private var catalogIndex: SportsChannelMatcher.CatalogIndex? = null
    private val singleSessionTriedChannelIds = LinkedHashSet<String>()
    private var previousPlayedChannelId: String? = null
    private var activeTarget: ActivePlaybackTarget? = null

    private var toastJob: Job? = null
    private var syncJob: Job? = null
    private var activeSyncCount = 0
    private var lanStartJob: Job? = null
    private var sportsJob: Job? = null
    private var sportsMatchJob: Job? = null
    @Volatile private var sportsForeground = true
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
    private val multiViewRecoveryJobs = HashMap<Int, Job>()
    private var isHostForeground = false
    private var backgroundLiveAudioActive = false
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
        data class Channel(
            val channelId: String,
            val gameId: String? = null,
            val reminderId: String? = null,
            override val createdAtMs: Long = SystemClock.elapsedRealtime(),
        ) : PendingDeepLink
        data class Replay(
            val replayId: String,
            override val createdAtMs: Long = SystemClock.elapsedRealtime(),
        ) : PendingDeepLink
        data class Recording(
            val recordingId: String,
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

    private val _uiState = MutableStateFlow(
        run {
            val probedCap = MultiViewBudgetPolicy.probeRecommendedDecoderCap(app)
            recommendedDecoderCap = probedCap
            val savedCap = if (prefs.contains("mv_decoder_cap")) {
                prefs.getInt("mv_decoder_cap", probedCap).coerceIn(1, 4)
            } else {
                prefs.edit().putInt("mv_decoder_cap", probedCap).apply()
                probedCap
            }
            val onboardingDone = prefs.getBoolean("onboarding_completed", false)
            MainUiState(
                parent = parental.rules(),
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
                syncOnMetered = prefs.getBoolean("sync_on_metered", false),
                epgRefreshIntervalHours = prefs.getInt("epg_refresh_hours", 12).coerceIn(6, 24),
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
            )
        }
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val recommendedMultiViewDecoderCap: Int
        get() = recommendedDecoderCap

    private val lanOnboardingServer = LanOnboardingServer(
        onAddSource = { source, secrets ->
            persistSource(source, secrets)
            viewModelScope.launch {
                syncSingleSource(source.id)
                delay(350L)
                stopLanOnboarding()
            }
            str(R.string.source_lan_saved_sync, source.name)
        },
        onImportBackupJson = { raw ->
            val result = importBackupJson(raw)
            viewModelScope.launch {
                delay(350L)
                stopLanOnboarding()
            }
            result
        },
        onTimeoutStop = {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                _uiState.update { it.copy(lanSetup = LanSetupUiState()) }
                showToast(str(R.string.err_lan_timer_expired))
            }
        },
        defaultLangTag = AppLocaleContext.readStoredTag(app)
            .ifEmpty { DialbirdLocales.activeLocale(app).toLanguageTag() },
        onExportBackupJson = { includeCreds ->
            val exported = exportBackupJson(includeCredentials = includeCreds)
            viewModelScope.launch {
                delay(600L)
                stopLanOnboarding()
            }
            exported
        },
    )

    init {
        wirePlayerCallbacks()
        observeDatabase()
        viewModelScope.launch(Dispatchers.IO) {
            refreshActiveConfiguredSecrets()
            val smbCfg = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            val cutoffMs = System.currentTimeMillis() - 30L * 86_400_000L
            runCatching { db.playbackProgressDao().pruneOlderThan(cutoffMs) }
            val safLabel = RecordingStorage.describeConfiguredTree(getApplication())
            withContext(Dispatchers.Main.immediate) {
                _uiState.update {
                    it.copy(
                        dvrSafFolderLabel = safLabel ?: it.dvrSafFolderLabel,
                        smbDvr = smbConfigToUiState(smbCfg),
                    )
                }
            }
            if (smbCfg.isConfigured) {
                syncSharedNasDvrLibrary(silent = true)
            }
        }
        viewModelScope.launch {
            sportsBundle = sportsConfigLoader.ensureTeamsSeeded(db)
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
            PeriodicSyncWorker.schedule(getApplication(), _uiState.value.epgRefreshIntervalHours)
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
    fun createSmbDataSourceFactory(smbRelativePath: String? = null): androidx.media3.datasource.DataSource.Factory =
        SmbDataSourceFactory(
            configProvider = { secretStore.getSmbDvrConfig() },
            relativePath = smbRelativePath,
        )

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun createSavedRecordingPlayer(
        channelId: String? = null,
        smbRelativePath: String? = null,
    ): androidx.media3.exoplayer.ExoPlayer =
        playerPool.createSavedRecordingPlayer(
            config = currentEngineConfig(channelId = channelId),
            smbDataSourceFactory = createSmbDataSourceFactory(smbRelativePath),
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

    private fun wirePlayerCallbacks() {
        playerPool.onPoolChanged = {
            _uiState.update { it.copy(playerPoolRevision = it.playerPoolRevision + 1,
                isVideoPlaying = playerPool.hasActivePlayback()) }
        }
        playerPool.onPlaybackActivityChanged = {
            _uiState.update { it.copy(isVideoPlaying = playerPool.hasActivePlayback()) }
        }
        playerPool.onVideoFormatChanged = { slotIdx, w, h, fps, fpsFloat, dar ->
            if (slotIdx == 0 && !isSlot0CallbackStale()) {
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (isSlot0CallbackStale()) return@launch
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
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (isSlot0CallbackStale()) return@launch
                    _uiState.update { cur ->
                        cur.copy(singlePlayer = cur.singlePlayer.copy(activeCues = cues))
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

    private fun applyChannelFiltersAndBuckets(
        allEnabled: List<ChannelEntity>,
        hiddenGroups: Set<String>,
        groupPrefs: Map<String, GroupPrefEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules = _uiState.value.parent,
    ): Pair<List<ChannelEntity>, List<String>> {
        val visible = allEnabled
            .mapNotNull { ch ->
                if (ch.visibility != "visible") return@mapNotNull null
                val pref = channelPrefs[ch.channelId]
                if (pref?.hidden == true) return@mapNotNull null
                val effTitle = pref?.customTitle?.trim()?.takeIf { it.isNotEmpty() } ?: ch.title
                val effBucket = pref?.customGroup?.trim()?.takeIf { it.isNotEmpty() } ?: ch.bucket
                if (parent.blocks(ch.channelId, effBucket, ch.canonicalKey)) return@mapNotNull null
                if (effBucket in hiddenGroups) return@mapNotNull null
                if (effTitle != ch.title || effBucket != ch.bucket) {
                    ch.copy(title = effTitle, bucket = effBucket)
                } else {
                    ch
                }
            }
            .sortedWith(
                compareBy<ChannelEntity>(
                    { groupPrefs[it.bucket]?.sortOrder ?: Int.MAX_VALUE / 2 },
                    { channelPrefs[it.channelId]?.customSortOrder?.takeIf { o -> o != 0 } ?: (Int.MAX_VALUE / 2) },
                    { it.channelNumber ?: Int.MAX_VALUE },
                    { it.sortOrder },
                    { it.title },
                )
            )
        // Visible channels are already sorted by group preference. Within a priority, the
        // first visible channel determines where its bucket appears in the guide.
        val orderedBuckets = LinkedHashSet<String>()
        for (channel in visible) {
            if (channel.bucket.isNotEmpty()) orderedBuckets.add(channel.bucket)
        }
        return visible to orderedBuckets.toList()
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
    ): List<PlaybackProgressEntity> {
        if (!parent.restricted) return items
        val chById = allEnabledChannels.associateBy { it.channelId }
        val recById = recordings.associateBy { it.id }
        return items.filter { item ->
            when (item.itemType.lowercase(Locale.ROOT)) {
                "replay", "vod", "catchup" -> {
                    if (parent.lockReplays) return@filter false
                    val chId = item.channelId
                    if (!chId.isNullOrBlank()) {
                        val ch = chById[chId]
                        if (ch != null) parent.allows(ch) else !parent.blocks(chId, "", "")
                    } else {
                        true
                    }
                }
                "recording", "dvr" -> {
                    val rec = recById[item.itemId]
                    if (rec != null) {
                        !parent.blocks(rec.channelId, rec.groupKey, rec.feedKey) &&
                            (chById[rec.channelId]?.let(parent::allows) ?: false)
                    } else {
                        val chId = item.channelId
                        !chId.isNullOrBlank() && chById[chId]?.let(parent::allows) == true
                    }
                }
                else -> {
                    val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                    val ch = chById[chId]
                    if (ch != null) parent.allows(ch) else !parent.blocks(chId, "", "")
                }
            }
        }
    }

    private fun scheduleTvHomeChannelSync() {
        val app = getApplication<Application>()
        if (!TvHomeChannelPublisher.isTvHomeSupported(app)) return
        tvHomeChannelSyncJob?.cancel()
        tvHomeChannelSyncJob = viewModelScope.launch(Dispatchers.IO) {
            delay(500L)
            val st = _uiState.value
            val byId = st.visibleChannels.associateBy { it.channelId }
            val orderedFavs = st.favoriteOrderIds.mapNotNull { byId[it] }
            val favSeen = orderedFavs.map { it.channelId }.toSet()
            val extraFavs = st.visibleChannels.filter { it.channelId in st.favoriteChannelIds && it.channelId !in favSeen }
            val favChannels = orderedFavs + extraFavs
            val liveGames = (st.games + st.providerEvents).filter { it.isLive }
            TvHomeChannelPublisher.syncHomeChannel(app, favChannels, liveGames)
        }
    }

    private fun scheduleTvHomeWatchNextSync(progressItems: List<PlaybackProgressEntity>) {
        val app = getApplication<Application>()
        if (!TvHomeChannelPublisher.isTvHomeSupported(app)) return
        tvHomeWatchNextJob?.cancel()
        tvHomeWatchNextJob = viewModelScope.launch(Dispatchers.IO) {
            delay(400L)
            TvHomeChannelPublisher.publishWatchNext(app, progressItems)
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
        runCatching { StreamUrlResolver.updateActiveConfiguredSecrets(secretStore.allSecrets().values) }
    }

    private fun connectionBudget(
        enabled: List<PlaylistSourceEntity>,
        decoderCap: Int,
        eligibleChannels: List<ChannelEntity>,
        visibleCount: Int,
    ): MultiViewBudget {
        val loadedSecrets = ArrayList<SourceSecrets>(enabled.size)
        val accounts = try {
            MultiViewBudgetPolicy.groupAccounts(enabled) { id ->
                secretStore.getSecrets(id).also(loadedSecrets::add)
            }
        } catch (_: Exception) {
            return MultiViewBudgetPolicy.computeBudget(emptyList(), decoderCap)
        }
        StreamUrlResolver.updateActiveConfiguredSecrets(loadedSecrets)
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
        val sources = withContext(Dispatchers.IO) { db.playlistSourceDao().getAll() }
        val enabled = sources.filter { it.enabled }
        val rawAllEnabled = withContext(Dispatchers.IO) { db.channelDao().getAllEnabledChannels() }
        val stSnapshot = _uiState.value
        val initialAllowed = rawAllEnabled.filter(stSnapshot.parent::allows)
        val (initialVisible, _) = applyChannelFiltersAndBuckets(
            allEnabled = initialAllowed,
            hiddenGroups = stSnapshot.hiddenGroups,
            groupPrefs = stSnapshot.groupPrefs,
            channelPrefs = stSnapshot.channelPrefs,
        )
        val budget = withContext(Dispatchers.IO) { connectionBudget(enabled, stSnapshot.multiViewDecoderCap, initialAllowed, initialVisible.size) }
        feedHealthStore.reconcileCatalogTitles(initialAllowed.associateBy { it.channelId })
        _uiState.update { cur ->
            val allowed = rawAllEnabled.filter(cur.parent::allows)
            val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                allEnabled = allowed,
                hiddenGroups = cur.hiddenGroups,
                groupPrefs = cur.groupPrefs,
                channelPrefs = cur.channelPrefs,
            )
            cur.copy(
                sources = sources,
                allEnabledChannels = allowed,
                visibleChannels = visibleFiltered,
                buckets = orderedBuckets,
                unhealthyChannelIds = feedHealthStore.unhealthyChannelIds(),
                syncStatusText = if (cur.isSyncing) cur.syncStatusText else computeIdleSyncStatusText(sources, visibleFiltered.size),
            )
        }
        val latest = _uiState.value
        val finalBudget = MultiViewBudgetPolicy.computeBudget(
            enabledSources = latest.sources.filter { it.enabled },
            deviceDecoderCap = latest.multiViewDecoderCap,
            accountBySource = budget.accountBySource,
            eligibleChannels = latest.allEnabledChannels,
            maxDistinctVisibleChannels = latest.visibleChannels.size,
        )
        enforceMultiViewBudgetOnActiveSlots(finalBudget)
        rebuildEpgAndSportsIndex()
        scheduleTvHomeChannelSync()
    }

    private fun observeDatabase() {
        viewModelScope.launch {
            db.recordingDao().observe().collectLatest { all ->
                _uiState.update { cur ->
                    val filteredCw = filterContinueWatchingForParent(rawContinueWatching, cur.parent, all, cur.allEnabledChannels)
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
                    val filteredCw = filterContinueWatchingForParent(items, cur.parent, cur.recordings, cur.allEnabledChannels)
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
                _uiState.update { it.copy(extraEpgSources = extraSources) }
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
            db.playlistSourceDao().observeAll().collectLatest { sources ->
                val enabled = sources.filter { it.enabled }
                val rawAllEnabled = withContext(Dispatchers.IO) { db.channelDao().getAllEnabledChannels() }
                val stSnapshot = _uiState.value
                val initialAllowed = rawAllEnabled.filter(stSnapshot.parent::allows)
                val (initialVisible, _) = applyChannelFiltersAndBuckets(
                    allEnabled = initialAllowed,
                    hiddenGroups = stSnapshot.hiddenGroups,
                    groupPrefs = stSnapshot.groupPrefs,
                    channelPrefs = stSnapshot.channelPrefs,
                    parent = stSnapshot.parent,
                )

                val budget = withContext(Dispatchers.IO) { connectionBudget(enabled, stSnapshot.multiViewDecoderCap, initialAllowed, initialVisible.size) }
                feedHealthStore.reconcileCatalogTitles(initialAllowed.associateBy { it.channelId })

                _uiState.update { cur ->
                    val allowed = rawAllEnabled.filter(cur.parent::allows)
                    val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                        allEnabled = allowed,
                        hiddenGroups = cur.hiddenGroups,
                        groupPrefs = cur.groupPrefs,
                        channelPrefs = cur.channelPrefs,
                        parent = cur.parent,
                    )
                    val filteredCw = filterContinueWatchingForParent(rawContinueWatching, cur.parent, cur.recordings, allowed)
                    cur.copy(
                        sources = sources,
                        allEnabledChannels = allowed,
                        visibleChannels = visibleFiltered,
                        buckets = orderedBuckets,
                        continueWatching = filteredCw,
                        progressByKey = filteredCw.associateBy { it.itemKey },
                        unhealthyChannelIds = feedHealthStore.unhealthyChannelIds(),
                        syncStatusText = when {
                            cur.isSyncing -> cur.syncStatusText
                            else -> computeIdleSyncStatusText(sources, visibleFiltered.size)
                        },
                    )
                }
                val latest = _uiState.value
                val finalBudget = MultiViewBudgetPolicy.computeBudget(
                    enabledSources = latest.sources.filter { it.enabled },
                    deviceDecoderCap = latest.multiViewDecoderCap,
                    accountBySource = budget.accountBySource,
                    eligibleChannels = latest.allEnabledChannels,
                    maxDistinctVisibleChannels = latest.visibleChannels.size,
                )
                enforceMultiViewBudgetOnActiveSlots(finalBudget)
                rebuildEpgAndSportsIndex()
                scheduleTvHomeChannelSync()
                maybeExecutePendingDeepLink()
                maybeAutoResumeLastChannel(latest.visibleChannels)
            }
        }

        viewModelScope.launch {
            db.favoriteDao().observeAll().collectLatest { favs ->
                _uiState.update {
                    it.copy(
                        favoriteChannelIds = favs.map { f -> f.channelId }.toSet(),
                        favoriteOrderIds = favs.map { f -> f.channelId },
                    )
                }
                scheduleTvHomeChannelSync()
            }
        }

        viewModelScope.launch {
            db.recentChannelDao().observeRecents(40).collectLatest { recents ->
                _uiState.update { it.copy(recentChannelIds = recents.map { r -> r.channelId }) }
            }
        }

        viewModelScope.launch {
            db.groupPrefDao().observeAll().collectLatest { prefsList ->
                val map = prefsList.associateBy { it.groupKey }
                val hidden = prefsList.filter { it.hidden }.map { it.groupKey }.toSet()
                _uiState.update { cur ->
                    val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                        allEnabled = cur.allEnabledChannels,
                        hiddenGroups = hidden,
                        groupPrefs = map,
                        channelPrefs = cur.channelPrefs,
                        parent = cur.parent,
                    )
                    cur.copy(
                        groupPrefs = map,
                        hiddenGroups = hidden,
                        visibleChannels = visibleFiltered,
                        buckets = orderedBuckets,
                    )
                }
                refreshProfileBudget()
            }
        }

        viewModelScope.launch {
            db.channelPrefDao().observeAll().collectLatest { prefsList ->
                val map = prefsList.associateBy { it.channelId }
                _uiState.update { cur ->
                    val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                        allEnabled = cur.allEnabledChannels,
                        hiddenGroups = cur.hiddenGroups,
                        groupPrefs = cur.groupPrefs,
                        channelPrefs = map,
                        parent = cur.parent,
                    )
                    cur.copy(
                        channelPrefs = map,
                        visibleChannels = visibleFiltered,
                        buckets = orderedBuckets,
                        availableCustomGroups = extractAvailableCustomGroups(map, cur.parent),
                    )
                }
                refreshProfileBudget()
                rebuildEpgAndSportsIndex()
                scheduleTvHomeChannelSync()
            }
        }

        viewModelScope.launch {
            db.reminderDao().observePending().collectLatest { reminders ->
                _uiState.update { it.copy(reminders = reminders) }
                val activeId = _uiState.value.activeReminderBanner?.reminder?.reminderId
                if (activeId != null && reminders.none { it.reminderId == activeId }) dismissReminderBanner(acknowledge = false)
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
                _uiState.update {
                    val visibleReplays = if (it.parent.restricted && it.parent.lockReplays) emptyList() else rawReplays
                    it.copy(
                        sportsReplays = visibleReplays,
                        replayCountsBySource = countsBySource,
                    )
                }
                catalogIndex?.replays = _uiState.value.sportsReplays
                recomputeMatchedSports()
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
                            (!state.parent.restricted || state.allEnabledChannels.any { it.channelId == reminder.channelId })
                    }
                    if (due != null) {
                        val title = state.allEnabledChannels.firstOrNull { it.channelId == due.channelId }?.title
                        triggerReminderBanner(due, title ?: due.subtitle, missed = due.triggerEpochSec < now - 15L)
                    }
                }
                delay(10_000L)
            }
        }
    }

    private fun triggerReminderBanner(reminder: ReminderEntity, channelTitle: String, missed: Boolean) {
        reminderCountdownJob?.cancel()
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
        if (open && _uiState.value.activeReminderBanner != null) {
            dismissReminderBanner(acknowledge = false)
        }
    }

    fun tuneActiveReminderBanner() {
        if (!isHostForeground || _uiState.value.isInPictureInPictureMode || savedRecordingOpen) return
        val banner = _uiState.value.activeReminderBanner ?: return
        dismissReminderBanner()
        val ch = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == banner.reminder.channelId }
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
            ReminderScheduler.scheduleReminder(getApplication(), entity)
        }
        showToast(str(R.string.err_reminder_set, title))
    }

    fun cancelReminder(reminderId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            db.reminderDao().deleteById(reminderId)
            ReminderScheduler.cancelReminder(getApplication(), reminderId)
        }
        showToast(str(R.string.err_reminder_removed))
    }

    fun handleReminderDeepLink(reminderId: String, channelId: String, gameId: String = "") {
        if (reminderId.isNotBlank()) {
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
        pendingDeepLink = PendingDeepLink.Channel(channelId = channelId)
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkReplay(replayId: String) {
        if (replayId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Replay(replayId = replayId)
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkRecording(recordingId: String) {
        if (recordingId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Recording(recordingId = recordingId)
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
            return
        }
        when (pending) {
            is PendingDeepLink.Channel -> {
                val ch = st.allEnabledChannels.firstOrNull { it.channelId == pending.channelId }
                    ?: return
                pendingDeepLink = null
                openChannelInSinglePlayer(ch, gameId = pending.gameId)
            }
            is PendingDeepLink.Replay -> {
                if (st.parent.restricted && st.parent.lockReplays) {
                    pendingDeepLink = null
                    selectSection(NavSection.SETTINGS)
                    return
                }
                val replay = st.sportsReplays.firstOrNull { it.replayId == pending.replayId }
                    ?: return
                pendingDeepLink = null
                openSportsReplay(replay)
            }
            is PendingDeepLink.Recording -> {
                val rec = st.recordings.firstOrNull { it.id == pending.recordingId }
                    ?: return
                pendingDeepLink = null
                if (!canAccessRecording(rec)) {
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
        viewModelScope.launch(Dispatchers.IO) {
            val network = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
            if (!_uiState.value.syncOnMetered && network.isActiveNetworkMetered) return@launch
            val enabled = db.playlistSourceDao().getEnabled()
            if (enabled.isEmpty()) return@launch
            val nowSec = System.currentTimeMillis() / 1000L
            val staleAgeSec = _uiState.value.epgRefreshIntervalHours * 3600L
            val needsSync = enabled.any {
                it.lastSyncEpochSec == 0L || (nowSec - it.lastSyncEpochSec) >= staleAgeSec
            }
            if (needsSync) {
                syncAllSources()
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
        epgReloadJob = viewModelScope.launch(Dispatchers.IO) {
            val state = _uiState.value
            val index = SportsChannelMatcher.CatalogIndex(
                channels = state.allEnabledChannels,
                sourcesById = state.sources.filter { it.enabled }.associateBy { it.id },
                epgBySourceAndTvgIdLower = emptyMap(),
                epgByTvgIdLower = emptyMap(),
                replays = state.sportsReplays,
                queryProgramsOnDemand = true,
            )
            withContext(Dispatchers.Main.immediate) {
                catalogIndex = index
                recomputeMatchedSports()
            }
            var revision = SyncRepository.epgRevision.value
            var cache = GuideSummaryCache(state.allEnabledChannels)
            var nextEventRefresh = 0L
            val sportsChannels = state.visibleChannels.filter(com.dialbird.app.sports.ProviderEvents::candidate)
            while (true) {
                val published = SyncRepository.epgRevision.value
                if (published != revision) {
                    revision = published
                    cache = GuideSummaryCache(state.allEnabledChannels)
                    nextEventRefresh = 0L
                }
                val now = System.currentTimeMillis() / 1000L
                val summaries = cache.refresh(now) { batch, from, to ->
                    ensureActive()
                    queryChannelPrograms(batch, from, to)
                }
                if (summaries != null) withContext(Dispatchers.Main.immediate) {
                    _uiState.update { cur ->
                        val updatedSp = if (cur.singlePlayer.isSinglePlayerOpen && cur.singlePlayer.isLiveStream) {
                            val chId = cur.singlePlayer.activeChannelId
                            val ch = cur.allEnabledChannels.firstOrNull { it.channelId == chId }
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
                            queryChannelPrograms(chunk, now - days * 86_400L, now + 86_400L).forEach { (channelId, rows) ->
                                val relevant = rows.filter { now in it.startEpochSec until it.endEpochSec ||
                                    SmartChannelMapper.isNamedProviderEvent(it.title) || SmartChannelMapper.isNamedProviderEvent(it.subtitle) }
                                if (relevant.isNotEmpty()) programs[channelId] = relevant
                            }
                        }
                    }
                    val listings = com.dialbird.app.sports.ProviderEvents.discover(sportsChannels, programs, now)
                    withContext(Dispatchers.Main.immediate) { _uiState.update { it.copy(providerEvents = listings) } }
                    nextEventRefresh = now + 300L
                }
                if (state.allEnabledChannels.isEmpty()) break
                delay(cache.delayMillis(System.currentTimeMillis() / 1000L))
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

    // Room reads run on IO. A sports match asks only for its candidates and kickoff window.
    private fun queryChannelPrograms(
        channels: List<ChannelEntity>, windowStartSec: Long, windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> {
        if (channels.isEmpty()) return emptyMap()
        val st = _uiState.value
        val chPrefs = st.channelPrefs
        val sourcesById = st.sources.filter { it.enabled }.associateBy { it.id }
        val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val maxChOff = channels.maxOfOrNull { abs(chPrefs[it.channelId]?.epgOffsetMinutes ?: 0) } ?: 0
        val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L

        val tvgByChannel = HashMap<String, String>(channels.size)
        for (ch in channels) {
            val custom = chPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
            val eff = custom.ifEmpty { ch.tvgIdLower }
            if (eff.isNotEmpty()) tvgByChannel[ch.channelId] = eff
        }
        val allTvgs = tvgByChannel.values.distinct()
        if (allTvgs.isEmpty()) return emptyMap()

        val rows = db.epgProgramDao().getProgramsForTvgsInWindow(
            tvgIdsLower = allTvgs,
            windowStartSec = windowStartSec - padSec,
            windowEndSec = windowEndSec + padSec,
        )
        val bySrcTvg = HashMap<Pair<String, String>, MutableList<EpgProgramEntity>>()
        val byTvgWinner = HashMap<String, String>()
        val byTvg = HashMap<String, MutableList<EpgProgramEntity>>()
        for (p in rows) {
            bySrcTvg.getOrPut(p.sourceId to p.tvgIdLower) { mutableListOf() }.add(p)
            val winner = byTvgWinner.getOrPut(p.tvgIdLower) { p.sourceId }
            if (winner == p.sourceId) {
                byTvg.getOrPut(p.tvgIdLower) { mutableListOf() }.add(p)
            }
        }

        val out = HashMap<String, List<EpgProgramEntity>>(channels.size)
        for (ch in channels) {
            val eff = tvgByChannel[ch.channelId] ?: continue
            val raw = bySrcTvg[ch.sourceId to eff] ?: byTvg[eff] ?: continue
            val chOffMin = chPrefs[ch.channelId]?.epgOffsetMinutes ?: 0
            val shifted = raw.mapNotNull { prog ->
                val srcOffMin = sourcesById[prog.sourceId]?.epgOffsetMinutes ?: 0
                val candidate = prog.withDisplayOffset(srcOffMin + chOffMin)
                if (candidate.endEpochSec > windowStartSec && candidate.startEpochSec < windowEndSec) candidate else null
            }
            if (shifted.isNotEmpty()) out[ch.channelId] = shifted
        }
        return out
    }

    suspend fun loadChannelCatchupPrograms(channel: ChannelEntity): List<EpgProgramEntity> =
        withContext(Dispatchers.IO) {
            val st = _uiState.value
            val chPref = st.channelPrefs[channel.channelId]
            val effectiveTvg = chPref?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty().ifEmpty { channel.tvgIdLower }
            if (effectiveTvg.isEmpty()) return@withContext emptyList()
            val sourcesById = st.sources.filter { it.enabled }.associateBy { it.id }
            val chOffMin = chPref?.epgOffsetMinutes ?: 0
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val padSec = ((maxSrcOff + abs(chOffMin)).coerceAtMost(24 * 60)) * 60L
            val nowSec = System.currentTimeMillis() / 1000L
            val lookbackDays = maxOf(2, channel.catchupDays).coerceIn(1, 7)
            val winStart = nowSec - (lookbackDays * 86_400L) - padSec
            val winEnd = nowSec + (48L * 3600L) + padSec
            val sourceRows = db.epgProgramDao().getProgramsForSourceChannelInWindow(channel.sourceId, effectiveTvg, winStart, winEnd)
            val rows = sourceRows.ifEmpty { db.epgProgramDao().getProgramsForTvgInWindow(effectiveTvg, winStart, winEnd) }
            rows.map { prog ->
                val srcOffMin = sourcesById[prog.sourceId]?.epgOffsetMinutes ?: 0
                prog.withDisplayOffset(srcOffMin + chOffMin)
            }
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
    }

    fun canEnterPictureInPicture(): Boolean {
        val rules = _uiState.value.parent.copy(unlocked = false)
        return when (val target = activeTarget) {
            is ActivePlaybackTarget.LiveChannel -> rules.allows(target.channel)
            is ActivePlaybackTarget.CatchupProgram -> rules.allows(target.channel) && !(rules.restricted && rules.lockReplays)
            is ActivePlaybackTarget.ReplayVod -> !(rules.restricted && rules.lockReplays)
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
        viewModelScope.launch {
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
        val rawChannel = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == channel.channelId } ?: channel
        if (!_uiState.value.parent.allows(rawChannel) || !_uiState.value.parent.allows(channel)) {
            return str(R.string.parental_access_required_channel)
        }
        val item = Recording(
            channelId = rawChannel.channelId,
            sourceId = rawChannel.sourceId,
            channelTitle = channel.title,
            groupKey = rawChannel.bucket,
            feedKey = rawChannel.canonicalKey,
            title = title.ifBlank { channel.title },
            startMs = startMs,
            endMs = endMs,
        )
        return try {
            RecordingScheduler.schedule(
                context = getApplication(),
                item = item,
                prePaddingMinutes = prePaddingMin,
                postPaddingMinutes = postPaddingMin,
            )
            showToast(str(if (startMs > System.currentTimeMillis()) R.string.err_recording_scheduled else R.string.err_recording_started))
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
        if (_uiState.value.isSyncingNasLibrary) return
        viewModelScope.launch(Dispatchers.IO) {
            val smbCfg = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            if (!smbCfg.isConfigured) {
                if (!silent) showToast(str(R.string.recordings_nas_sync_not_configured))
                return@launch
            }
            _uiState.update { it.copy(isSyncingNasLibrary = true) }
            try {
                val index = SmbSharedDvrIndex.readIndex(smbCfg)
                if (index == null) {
                    if (!silent) showToast(str(R.string.recordings_nas_sync_empty))
                    return@launch
                }
                val local = db.recordingDao().getAll()
                val upserts = SmbSharedDvrIndex.planRemoteUpserts(local, index, smbCfg.subdir)
                for (rec in upserts) {
                    db.recordingDao().upsert(rec)
                }
                if (!silent) {
                    showToast(
                        if (upserts.isEmpty()) str(R.string.recordings_nas_sync_up_to_date)
                        else str(R.string.recordings_nas_sync_merged, upserts.size)
                    )
                }
            } catch (_: Exception) {
                if (!silent) showToast(str(R.string.recordings_nas_sync_failed))
            } finally {
                _uiState.update { it.copy(isSyncingNasLibrary = false) }
            }
        }
    }

    fun resolveRecordingPlaybackUri(item: Recording): Uri? {
        if (!canAccessRecording(item)) return null
        return item.resolvePlaybackUri(getApplication())
    }

    fun resolveRecordingPlaybackUris(item: Recording): List<Uri> {
        if (!canAccessRecording(item)) return emptyList()
        return item.resolvePlaybackUris(getApplication())
    }

    fun canChasePlayRecording(item: Recording): Boolean =
        canAccessRecording(item) && item.isChasePlayReady(getApplication())

    fun canAccessRecording(item: Recording): Boolean {
        val state = _uiState.value
        if (state.parent.blocks(item.channelId, item.groupKey, item.feedKey)) return false
        return !state.parent.restricted || state.allEnabledChannels.any { it.channelId == item.channelId && state.parent.allows(it) }
    }

    fun stopRecording(item: Recording) {
        if (canAccessRecording(item)) {
            val ctx = getApplication<Application>()
            ctx.startService(RecordingScheduler.service(ctx, RecordingScheduler.STOP, item.id))
        }
    }

    fun removeRecording(item: Recording) {
        if (canAccessRecording(item)) {
            viewModelScope.launch {
                RecordingScheduler.remove(getApplication(), item)
                withContext(Dispatchers.IO) {
                    db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("recording", item.id))
                }
            }
        }
    }

    // ==================== AUTO-DVR RULES & SMB/NAS DVR ====================

    private fun smbConfigToUiState(
        cfg: SmbDvrConfig,
        testing: Boolean = false,
        testResultMessage: String? = null,
    ): SmbDvrUiState = SmbDvrUiState(
        enabled = cfg.enabled,
        host = cfg.host,
        share = cfg.share,
        subdir = cfg.subdir,
        username = cfg.username,
        hasPassword = cfg.password.isNotEmpty(),
        testing = testing,
        testResultMessage = testResultMessage,
        domain = cfg.domain,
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
            db.autoDvrRuleDao().upsert(rule)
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
            val existingRules = db.autoDvrRuleDao().getAll()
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
            }
            if (toInsert.isNotEmpty()) {
                db.autoDvrRuleDao().upsertAll(toInsert)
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

            val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
            val chPrefs = state.channelPrefs
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val maxChOff = chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
            val windowEndSec = nowSec + 7L * 86_400L

            val rawPrograms = db.epgProgramDao().getAllProgramsInWindow(nowSec - padSec, windowEndSec + padSec)
            val shiftedPrograms = rawPrograms.map { prog ->
                val srcOff = sourcesById[prog.sourceId]?.epgOffsetMinutes ?: 0
                if (srcOff != 0) prog.withDisplayOffset(srcOff) else prog
            }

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
                parentAllows = state.parent::allows,
                teamAliasesByQuery = teamAliases,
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
                                testResultMessage = "Only private LAN IP addresses or local hostnames are allowed for SMB/NAS.",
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
                            it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultMessage = "Invalid share name."))
                        }
                    }
                    return@launch
                }
            }
            val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(rawSubdir) ?: run {
                withContext(Dispatchers.Main.immediate) {
                    _uiState.update {
                        it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultMessage = "Invalid subfolder path."))
                    }
                }
                return@launch
            }
            val effectiveEnabled = enabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty()
            val previous = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            val effectivePassword = if (keepExistingPassword && password.isEmpty()) {
                previous.password
            } else {
                password
            }
            val nextCfg = SmbDvrConfig(
                enabled = effectiveEnabled,
                host = cleanHost,
                share = cleanShare,
                subdir = cleanSubdir.ifEmpty { "Dialbird" },
                username = cleanUser,
                password = effectivePassword,
                domain = cleanDomain,
            )
            runCatching { secretStore.setSmbDvrConfig(nextCfg) }
                .onSuccess {
                    withContext(Dispatchers.Main.immediate) {
                        _uiState.update {
                            it.copy(smbDvr = smbConfigToUiState(nextCfg, testing = false, testResultMessage = null))
                        }
                    }
                }
                .onFailure {
                    withContext(Dispatchers.Main.immediate) {
                        _uiState.update {
                            it.copy(smbDvr = it.smbDvr.copy(testing = false, testResultMessage = "Could not save SMB/NAS settings."))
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
    ) {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        smbTestJob?.cancel()
        _uiState.update { it.copy(smbDvr = it.smbDvr.copy(testing = true, testResultMessage = null)) }
        smbTestJob = viewModelScope.launch(Dispatchers.IO) {
            val existing = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
            val effectivePass = if (keepExistingPassword && password.isEmpty()) existing.password else password
            val candidate = SmbDvrConfig(
                enabled = true,
                host = host.trim(),
                share = share.trim(),
                subdir = subdir.trim(),
                username = username.trim(),
                password = effectivePass,
                domain = domain.trim(),
            )
            val result = SmbRecordingStorage.testConnection(candidate)
            withContext(Dispatchers.Main.immediate) {
                _uiState.update {
                    it.copy(
                        smbDvr = it.smbDvr.copy(
                            testing = false,
                            testResultMessage = result.detail,
                        )
                    )
                }
            }
        }
    }

    fun clearSmbDvrConfig() {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return
        }
        smbTestJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { secretStore.clearSmbDvrConfig() }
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
        _uiState.update { it.copy(parent = parental.rules(true)) }
    }

    fun disableParentalControls() {
        if (!_uiState.value.parent.unlocked) return
        parental.disable()
        applyParentRules(parental.rules())
    }

    fun lockParentalControls() {
        if (!_uiState.value.parent.enabled) return
        parentSession++
        promotedMultiViewSnapshot = null
        stopLanOnboarding()
        closeSinglePlayer()
        stopGuidePreview()
        releaseMultiViewPlayers()
        dismissReminderBanner(acknowledge = false)
        selectSection(NavSection.TV_GUIDE)
        applyParentRules(parental.rules())
    }

    private fun applyParentRules(rules: ParentRules) {
        searchJob?.cancel()
        sportsMatchJob?.cancel()
        epgReloadJob?.cancel()
        catalogIndex = null
        _uiState.update { cur ->
            val allowed = cur.allEnabledChannels.filter(rules::allows)
            val (visibleFiltered, orderedBuckets) = applyChannelFiltersAndBuckets(
                allEnabled = allowed,
                hiddenGroups = cur.hiddenGroups,
                groupPrefs = cur.groupPrefs,
                channelPrefs = cur.channelPrefs,
                parent = rules,
            )
            val filteredCw = filterContinueWatchingForParent(rawContinueWatching, rules, cur.recordings, allowed)
            cur.copy(
                parent = rules,
                allEnabledChannels = allowed,
                visibleChannels = visibleFiltered,
                buckets = orderedBuckets,
                availableCustomGroups = extractAvailableCustomGroups(cur.channelPrefs, rules),
                selectedBucket = null,
                sportsReplays = if (rules.restricted && rules.lockReplays) emptyList() else rawReplays,
                continueWatching = filteredCw,
                progressByKey = filteredCw.associateBy { it.itemKey },
                epgSearchResults = emptyList(),
                ftsSearchChannelIds = null,
                directorySearchQuery = "",
                games = emptyList(),
                myTeams = emptyList(),
                showOnboardingOverlay = false,
                canReturnToMultiView = false,
                pendingOpenRecordingId = null,
            )
        }
        viewModelScope.launch { reloadCatalogFromDb() }
        scheduleTvHomeChannelSync()
        scheduleTvHomeWatchNextSync(rawContinueWatching)
    }

    fun selectSection(section: NavSection) {
        val prev = _uiState.value.activeSection
        if (section != NavSection.SETTINGS && _uiState.value.lanSetup.isActive) {
            stopLanOnboarding()
        }
        if (prev == NavSection.MULTI_VIEW && section != NavSection.MULTI_VIEW) {
            releaseMultiViewSlotsOnly()
        }
        if (prev == NavSection.TV_GUIDE && section != NavSection.TV_GUIDE) {
            stopGuidePreview()
        }
        _uiState.update {
            it.copy(
                activeSection = section,
                pendingDirectoryFocusRestore = false,
                pendingContentFocusRestore = false,
            )
        }
        if (section == NavSection.MULTI_VIEW && _uiState.value.multiView.tileChannels.isNotEmpty()) {
            assignMultiViewChannels(_uiState.value.multiView.tileChannels)
        }
        if (section == NavSection.SPORTS) {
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

    fun setDirectorySearchQuery(q: String) {
        _uiState.update { it.copy(directorySearchQuery = q) }
        searchJob?.cancel()
        val trimmed = q.trim()
        if (trimmed.isBlank()) {
            _uiState.update { it.copy(ftsSearchChannelIds = null, epgSearchResults = emptyList()) }
            return
        }
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            delay(180L)
            val terms = trimmed.split(Regex("""\s+"""))
                .map { it.replace(Regex("""[^\p{L}\p{N}]"""), "").lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
            val ftsHits = if (terms.isNotEmpty()) {
                val ftsExpr = terms.joinToString(" AND ") { "$it*" }
                runCatching { db.channelDao().searchVisibleFts(ftsExpr, limit = 300).map { it.channelId }.toSet() }
                    .getOrNull()
            } else {
                null
            }
            val likeHits = runCatching {
                db.channelDao().searchChannelsLike(trimmed, limit = 250).map { it.channelId }.toSet()
            }.getOrDefault(emptySet())
            val mergedHits: Set<String>? = when {
                ftsHits != null -> ftsHits + likeHits
                likeHits.isNotEmpty() -> likeHits
                terms.isNotEmpty() -> emptySet()
                else -> null
            }

            val nowSec = System.currentTimeMillis() / 1000L
            val stSnap = _uiState.value
            val sourcesById = stSnap.sources.filter { it.enabled }.associateBy { it.id }
            val chPrefs = stSnap.channelPrefs
            val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val maxChOff = chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
            val epgHitsRaw = runCatching {
                db.epgProgramDao().searchProgramsWithCatchup(trimmed, nowSec - padSec, limit = 200)
            }.getOrDefault(emptyList())
            val chByTvg = HashMap<String, MutableList<ChannelEntity>>()
            for (ch in stSnap.visibleChannels) {
                val customTvg = chPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
                val effTvg = customTvg.ifEmpty { ch.tvgIdLower }
                if (effTvg.isNotEmpty()) {
                    chByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
                }
            }
            val epgMatched = epgHitsRaw.mapNotNull { rawProg ->
                val candidates = chByTvg[rawProg.tvgIdLower] ?: return@mapNotNull null
                val ch = candidates.firstOrNull { it.sourceId == rawProg.sourceId } ?: candidates.first()
                val srcOffMin = sourcesById[rawProg.sourceId]?.epgOffsetMinutes ?: 0
                val chOffMin = chPrefs[ch.channelId]?.epgOffsetMinutes ?: 0
                val shifted = rawProg.withDisplayOffset(srcOffMin + chOffMin)
                if (shifted.endEpochSec <= nowSec) return@mapNotNull null
                EpgSearchResult(ch, shifted)
            }.sortedBy { it.program.startEpochSec }
                .distinctBy { it.channel.channelId to it.program.startEpochSec }
                .take(30)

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
        val sourcesById = stSnap.sources.filter { it.enabled }.associateBy { it.id }
        val chPrefs = stSnap.channelPrefs
        val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val maxChOff = chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
        val minEndSec = nowSec - includeCatchupDays.coerceIn(0, 14) * 86_400L - padSec
        val hitsRaw = runCatching {
            db.epgProgramDao().searchProgramsWithCatchup(trimmed, minEndSec, limit.coerceIn(1, 300))
        }.getOrDefault(emptyList())
        if (hitsRaw.isEmpty()) return@withContext emptyList()
        val chByTvg = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in stSnap.visibleChannels) {
            val customTvg = chPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
            val effTvg = customTvg.ifEmpty { ch.tvgIdLower }
            if (effTvg.isNotEmpty()) {
                chByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
            }
        }
        val lockReplays = stSnap.parent.restricted && stSnap.parent.lockReplays
        hitsRaw.mapNotNull { rawProg ->
            val candidates = chByTvg[rawProg.tvgIdLower] ?: return@mapNotNull null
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

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> =
        withContext(Dispatchers.IO) {
            runCatching {
                db.epgProgramDao().searchDistinctEpgChannels(query.trim(), limit.coerceIn(1, 200))
            }.getOrDefault(emptyList())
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
        viewModelScope.launch(Dispatchers.IO) {
            val all = db.favoriteDao().getAll()
            val existing = all.firstOrNull { it.channelId == channelId }
            if (existing != null) {
                db.favoriteDao().deleteById(channelId)
                if (channelTitle.isNotEmpty()) {
                    showToast(
                        str(R.string.err_fav_removed, channelTitle),
                        action = ToastAction(str(R.string.common_undo)) {
                            viewModelScope.launch(Dispatchers.IO) {
                                db.favoriteDao().upsert(existing)
                            }
                            showToast(str(R.string.err_fav_restored, channelTitle))
                        },
                    )
                }
            } else {
                val nextSortOrder = (all.maxOfOrNull { it.sortOrder } ?: -1) + 1
                db.favoriteDao().upsert(
                    FavoriteChannelEntity(
                        channelId = channelId,
                        addedEpochSec = System.currentTimeMillis() / 1000L,
                        sortOrder = nextSortOrder,
                    )
                )
                if (channelTitle.isNotEmpty()) showToast(str(R.string.err_fav_added, channelTitle))
            }
        }
    }

    fun moveFavoriteOrder(channelId: String, delta: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val all = db.favoriteDao().getAll().toMutableList()
            val idx = all.indexOfFirst { it.channelId == channelId }
            val targetIdx = idx + delta
            if (idx < 0 || targetIdx !in all.indices) return@launch
            val item = all.removeAt(idx)
            all.add(targetIdx, item)
            val renumbered = all.mapIndexed { i, fav -> fav.copy(sortOrder = i) }
            db.favoriteDao().upsertAll(renumbered)
        }
    }

    fun toggleGroupHidden(groupKey: String) {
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
        viewModelScope.launch(Dispatchers.IO) {
            val ordered = _uiState.value.buckets.toMutableList()
            val idx = ordered.indexOf(groupKey)
            val targetIdx = idx + delta
            if (idx < 0 || targetIdx !in ordered.indices) return@launch
            val moved = ordered.removeAt(idx)
            ordered.add(targetIdx, moved)
            val existingByKey = db.groupPrefDao().getAll().associateBy { it.groupKey }
            val updated = ordered.mapIndexed { i, key ->
                val cur = existingByKey[key]
                GroupPrefEntity(
                    groupKey = key,
                    hidden = cur?.hidden ?: false,
                    sortOrder = i,
                )
            } + existingByKey.values
                .filter { it.groupKey !in ordered }
                .mapIndexed { offset, hiddenPref ->
                    hiddenPref.copy(sortOrder = ordered.size + offset)
                }
            db.groupPrefDao().upsertAll(updated)
        }
    }

    fun setChannelHidden(channelId: String, hidden: Boolean, title: String = "") {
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
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(preferredVideoDecoder = mode?.name ?: "AUTO"))
        }
        showToast(str(R.string.err_channel_decoder_set, mode?.let { str(it.labelRes) } ?: str(R.string.common_auto_global)))
    }

    fun setChannelEpgOffset(channelId: String, offsetMinutes: Int) {
        val clamped = offsetMinutes.coerceIn(-720, 720)
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(epgOffsetMinutes = clamped))
        }
        showToast(str(R.string.err_channel_epg_offset_set, clamped))
    }

    fun setChannelAudioModeOverride(channelId: String, mode: AudioOutputMode?) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(preferredAudioMode = mode?.name ?: "AUTO"))
        }
        showToast(str(R.string.err_channel_audio_set, mode?.let { str(it.labelRes) } ?: str(R.string.common_auto_global)))
    }

    fun setChannelAudioOffsetMs(channelId: String, offsetMs: Int) {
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
        val clean = customTvgId.trim()
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(customEpgTvgId = clean))
        }
        showToast(if (clean.isEmpty()) str(R.string.err_channel_epg_id_reset) else str(R.string.err_channel_epg_id_assigned, clean))
    }

    fun renameChannel(channelId: String, customTitle: String?) {
        val clean = customTitle?.trim()?.take(80)?.takeIf { it.isNotEmpty() }
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(customTitle = clean))
        }
        if (_uiState.value.singlePlayer.isSinglePlayerOpen &&
            _uiState.value.singlePlayer.isLiveStream &&
            _uiState.value.singlePlayer.activeChannelId == channelId
        ) {
            val fallbackTitle = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == channelId }?.title.orEmpty()
            _uiState.update { cur ->
                cur.copy(singlePlayer = cur.singlePlayer.copy(title = clean ?: fallbackTitle))
            }
        }
        showToast(if (clean == null) str(R.string.err_channel_name_reset) else str(R.string.err_channel_renamed, clean))
    }

    fun assignChannelCustomGroup(channelId: String, customGroup: String?) {
        val clean = customGroup?.trim()?.take(60)?.takeIf { it.isNotEmpty() }
        viewModelScope.launch(Dispatchers.IO) {
            val existing = db.channelPrefDao().getById(channelId) ?: ChannelPrefEntity(channelId = channelId)
            db.channelPrefDao().upsert(existing.copy(customGroup = clean))
        }
        showToast(if (clean == null) str(R.string.err_channel_group_reset) else str(R.string.err_channel_group_assigned, clean))
    }

    fun setChannelBackupChannelId(channelId: String, backupChannelId: String?) {
        val clean = backupChannelId?.trim()?.takeIf { it.isNotEmpty() && it != channelId }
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
            withContext(Dispatchers.IO) {
                val existing = db.playlistSourceDao().getById(sourceId) ?: return@withContext
                db.playlistSourceDao().upsert(
                    existing.copy(
                        includedGroupsJson = encoded,
                        playlistEtag = "",
                        playlistLastModified = "",
                    )
                )
            }
            showToast(
                if (encoded == null) str(R.string.source_groups_filter_cleared)
                else str(R.string.source_groups_filter_saved, selectedGroups.size)
            )
            syncSingleSource(sourceId)
        }
    }

    fun moveChannelOrder(channelId: String, delta: Int) {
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
            val updated = inBucket.mapIndexed { i, ch ->
                val cur = existingById[ch.channelId] ?: ChannelPrefEntity(channelId = ch.channelId)
                cur.copy(customSortOrder = i + 1)
            }
            db.channelPrefDao().upsertAll(updated)
        }
    }

    fun addExtraEpgSource(name: String, url: String): String? {
        if (_uiState.value.parent.restricted) {
            selectSection(NavSection.SETTINGS)
            return str(R.string.parental_access_required)
        }
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(cleanUrl)) {
            return str(R.string.err_epg_url_invalid)
        }
        if (!StreamUrlResolver.isCredentialSafeTransport(cleanUrl, credentialed = false)) {
            return str(R.string.err_epg_url_https_creds)
        }
        val cleanName = name.trim().take(64).ifBlank {
            cleanUrl.toHttpUrlOrNull()?.host ?: str(R.string.settings_extra_epg_default_name)
        }
        val entity = ExtraEpgSourceEntity(
            id = "xepg_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            epgUrl = cleanUrl,
            enabled = true,
        )
        viewModelScope.launch(Dispatchers.IO) {
            db.extraEpgSourceDao().upsert(entity)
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
            val existing = db.extraEpgSourceDao().getAll().firstOrNull { it.id == id } ?: return@launch
            val updated = existing.copy(enabled = !existing.enabled)
            db.extraEpgSourceDao().upsert(updated)
            if (updated.enabled && updated.programCount == 0) {
                syncExtraEpgSourcesLocked(listOf(updated))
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
            db.epgProgramDao().deleteBySource(id)
            db.extraEpgSourceDao().deleteById(id)
            withContext(Dispatchers.Main.immediate) {
                rebuildEpgAndSportsIndex()
            }
        }
        showToast(str(R.string.err_extra_epg_removed))
    }

    fun syncExtraEpgSourcesNow() {
        viewModelScope.launch {
            val enabled = withContext(Dispatchers.IO) { db.extraEpgSourceDao().getEnabled() }
            if (enabled.isEmpty()) return@launch
            beginSync(str(R.string.err_syncing_extra_epg))
            try {
                val err = withContext(Dispatchers.IO) { syncExtraEpgSourcesLocked(enabled) }
                reloadCatalogFromDb()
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

    private suspend fun syncExtraEpgSourcesLocked(sources: List<ExtraEpgSourceEntity>): String? {
        if (sources.isEmpty()) return null
        val inputs = sources.map { ExtraEpgInput(id = it.id, name = it.name, epgUrl = it.epgUrl, etag = it.etag) }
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
            if (firstError == null && !res.error.isNullOrBlank()) {
                firstError = "${prev.name}: ${res.error}"
            }
            db.extraEpgSourceDao().upsert(
                prev.copy(
                    etag = res.etag,
                    lastSyncEpochSec = nowSec,
                    programCount = res.programCount,
                    lastError = res.error,
                )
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
        _uiState.update { it.copy(isSyncing = true, syncStatusText = status) }
    }

    private fun endSync(customStatus: String? = null) {
        activeSyncCount = (activeSyncCount - 1).coerceAtLeast(0)
        val stillSyncing = activeSyncCount > 0
        _uiState.update { cur ->
            val nextText = if (stillSyncing) {
                cur.syncStatusText
            } else {
                customStatus ?: computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size)
            }
            cur.copy(isSyncing = stillSyncing, syncStatusText = nextText)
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
                reloadCatalogFromDb()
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
        viewModelScope.launch {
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
        withContext(Dispatchers.IO) {
            SyncRepository.globalSyncMutex.withLock {
                val previous = secretStore.getSecrets(source.id)
                val existing = db.playlistSourceDao().getById(source.id)
                val sameType = existing?.sourceType == source.sourceType
                val sameXtream = existing?.sourceType == SourceType.XTREAM.name &&
                    previous.xtreamBaseUrl == secrets.xtreamBaseUrl && previous.xtreamUsername == secrets.xtreamUsername
                val samePlaylist = sameType && when (SourceType.fromString(source.sourceType)) {
                    SourceType.XTREAM -> sameXtream
                    SourceType.STALKER -> previous.portalUrl == secrets.portalUrl && previous.portalMac == secrets.portalMac
                    SourceType.M3U_PLAYLIST -> previous.playlistUrl == secrets.playlistUrl
                    SourceType.HDHOMERUN -> previous.hdhomerunHost == secrets.hdhomerunHost
                }
                val sameAuthHeaders = previous.exportHeaderName == secrets.exportHeaderName &&
                    previous.exportHeaderValue == secrets.exportHeaderValue
                val sameFilterSettings = existing != null &&
                    existing.classificationMode == source.classificationMode &&
                    existing.includeUnmatchedGroups == source.includeUnmatchedGroups &&
                    existing.includeSportsReplayVod == source.includeSportsReplayVod &&
                    existing.includedGroupsJson == source.includedGroupsJson
                val keepPlaylistCache = samePlaylist && sameFilterSettings && sameAuthHeaders
                val sameEpg = samePlaylist && sameAuthHeaders && previous.epgUrl == secrets.epgUrl
                val knownLimit = existing?.providerConnectionLimit?.takeIf { sameXtream }
                val requested = (secrets.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                val mergedSecrets = secrets.copy(
                    configuredMaxConnections = requested,
                    streamStorageKey = secrets.streamStorageKey.ifBlank { previous.streamStorageKey },
                    epgCacheScope = if (sameEpg) secrets.epgCacheScope.ifBlank { previous.epgCacheScope } else "",
                    discoveredEpgUrls = if (samePlaylist && secrets.discoveredEpgUrls.isEmpty()) previous.discoveredEpgUrls else secrets.discoveredEpgUrls,
                )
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
                    ))
                } catch (failure: Exception) {
                    runCatching { secretStore.setSecrets(source.id, previous) }
                        .onFailure { failure.addSuppressed(it) }
                    refreshActiveConfiguredSecrets()
                    throw failure
                }
                refreshActiveConfiguredSecrets()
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
            try {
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
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                showToast(str(R.string.err_source_remove_failed))
                return@launch
            }
            reloadCatalogFromDb()
            refreshSportsData(force = false)
            showToast(str(R.string.err_source_removed))
        }
    }

    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) {
        viewModelScope.launch {
            try {
                syncRepository.setSourceEnabled(source.id, enabled)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                showToast(str(R.string.err_source_change_failed))
                return@launch
            }
            reloadCatalogFromDb()
            refreshSportsData(force = false)
        }
    }

    private fun setSportsForeground(foreground: Boolean) {
        sportsForeground = foreground
        if (!foreground) {
            sportsJob?.cancel()
            sportsMatchJob?.cancel()
            liveSportsTickerJob?.cancel()
        } else if (_uiState.value.activeSection == NavSection.SPORTS) {
            startLiveSportsTicker()
            refreshSportsData()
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
        if (!sportsForeground) return
        sportsJob?.cancel()
        sportsJob = viewModelScope.launch {
            val enabledTeamConfigs = withContext(Dispatchers.IO) { db.myTeamDao().getEnabled() }
                .map { sportsConfigLoader.entityToConfig(it) }
            val leagueKey = _uiState.value.selectedLeague
            val enabledLeagueSet = _uiState.value.enabledLeagues
            val targetSb = if (leagueKey == "all") {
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
            val matcher = SportsChannelMatcher(
                myTeams = teamConfigs,
                dmaDirectory = sportsConfigLoader.buildEffectiveDmaDirectory(sportsBundle),
                feedHealthStore = feedHealthStore,
                allMetros = sportsBundle.regions,
            )
            val nowMs = System.currentTimeMillis()
            val nowSec = nowMs / 1000L

            val leagueKey = _uiState.value.selectedLeague
            val enabledLeagueSet = _uiState.value.enabledLeagues
            val subfilter = _uiState.value.selectedSubfilter
            val matched = HashMap<String, GameEventItem>()
            fun enrich(game: GameEventItem): GameEventItem {
                ensureActive()
                if (idx == null) return game
                return matched.getOrPut(game.gameId) {
                    matcher.attachFeedsToGame(game, idx, nowMs) { candidates ->
                        queryChannelPrograms(candidates, game.startTs - 1800L, game.startTs + 14_400L)
                    }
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
                _uiState.update {
                    it.copy(
                        games = enrichedGames,
                        myTeams = teamCards,
                        scoresStale = snap.scoresStale,
                        hasLoadedScoresOnce = true,
                        lastScoresRefreshEpochSec = snap.lastSuccessEpochSec,
                        unhealthyChannelIds = feedHealthStore.unhealthyChannelIds(nowMs),
                    )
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
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } || !_uiState.value.parent.allows(channel)) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            StreamUrlResolver.resolveLivePlayback(channel, state.sources.firstOrNull { it.id == channel.sourceId },
                secrets, state.defaultUserAgent, backup).copy(quota = state.quotaFor(channel.sourceId))
        }

    private fun archiveRequest(channel: ChannelEntity, program: EpgProgramEntity, backup: Boolean = false,
        preparingSinglePlayer: Boolean = false) =
        if (_uiState.value.sources.none { it.id == channel.sourceId && it.enabled } ||
            _uiState.value.parent.run { !allows(channel) || (restricted && lockReplays) }) null else withPlaybackSecrets(channel.sourceId, preparingSinglePlayer) { secrets ->
            val state = _uiState.value
            StreamUrlResolver.resolveCatchupPlayback(channel, program, state.sources.firstOrNull { it.id == channel.sourceId },
                secrets, state.defaultUserAgent, useBackupDns = backup)?.copy(quota = state.quotaFor(channel.sourceId))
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
        if (!_uiState.value.parent.allows(channel)) return
        val st = _uiState.value
        if (!isHostForeground || st.singlePlayer.isSinglePlayerOpen || !st.previewInGuide) return
        if (st.guidePreviewChannelId == channel.channelId && playerPool.getSlot(0)?.currentChannelId == channel.channelId) {
            return
        }
        val req = liveRequest(channel) ?: return
        _uiState.update { it.copy(guidePreviewChannelId = channel.channelId) }
        val cfg = currentEngineConfig(channel.channelId).copy(
            liveBufferProfile = LiveBufferProfile.FAST_ZAP,
            afrMode = AfrMode.OFF,
            liveBackBufferMs = 0,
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
        val rawChannel = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == channel.channelId } ?: channel
        if (!_uiState.value.parent.allows(rawChannel) || !_uiState.value.parent.allows(channel)) return selectSection(NavSection.SETTINGS)
        persistCurrentNonLiveProgress()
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
        activeTarget = ActivePlaybackTarget.LiveChannel(rawChannel, feedOptions, activeFeedIdx, gameId, originTeamKey)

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
        val displayTitle = _uiState.value.channelPrefs[channel.channelId]?.customTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: channel.title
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
                    sleepTimerRemainingSec = cur.singlePlayer.sleepTimerRemainingSec,
                ),
            )
        }
        startChannelPlayback(channel = rawChannel, preferExtAudio = false, forcedFormat = StreamFormat.AUTO, useBackupDns = false)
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
    ) {
        if (_uiState.value.sources.none { it.enabled && it.id == channel.sourceId }) return showToast(str(R.string.err_source_disabled))
        val rawChannel = _uiState.value.allEnabledChannels.firstOrNull { it.channelId == channel.channelId } ?: channel
        if (_uiState.value.parent.run { !allows(rawChannel) || !allows(channel) || (restricted && lockReplays) }) return selectSection(NavSection.SETTINGS)
        if (!StreamUrlResolver.isCatchupAvailable(rawChannel, program, System.currentTimeMillis() / 1000L)) {
            showToast(
                if (rawChannel.hasCatchup) str(R.string.err_program_outside_catchup)
                else str(R.string.err_catchup_unavailable_on, channel.title),
            )
            return
        }
        persistCurrentNonLiveProgress()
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
        activeTarget = ActivePlaybackTarget.CatchupProgram(rawChannel, program, gameId, originTeamKey)

        val progressKey = catchupProgressKey(rawChannel.channelId, program)
        val resumePosMs = if (startOver) {
            C.TIME_UNSET
        } else {
            resolveResumablePositionMs(progressKey)
        }
        val displayTitle = _uiState.value.channelPrefs[channel.channelId]?.customTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: channel.title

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
                    sleepTimerRemainingSec = cur.singlePlayer.sleepTimerRemainingSec,
                ),
            )
        }
        startCatchupPlayback(
            channel = rawChannel,
            program = program,
            preferExtAudio = false,
            forcedFormat = StreamFormat.AUTO,
            useBackupDns = false,
            resume = false,
            initialStartPositionMs = resumePosMs,
        )
        startWatchProgressTracker()
    }

    fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String? = null,
        originTeamKey: String? = null,
        startOver: Boolean = false,
    ) {
        if (_uiState.value.parent.run { restricted && lockReplays }) return selectSection(NavSection.SETTINGS)
        persistCurrentNonLiveProgress()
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
        activeTarget = ActivePlaybackTarget.ReplayVod(replay, gameId, originTeamKey)

        val progressKey = PlaybackProgressEntity.buildKey("replay", replay.replayId)
        val resumePosMs = if (startOver) {
            C.TIME_UNSET
        } else {
            resolveResumablePositionMs(progressKey)
        }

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
                    sleepTimerRemainingSec = cur.singlePlayer.sleepTimerRemainingSec,
                ),
            )
        }
        startReplayPlayback(
            replay = replay,
            preferExtAudio = false,
            forcedFormat = StreamFormat.PROGRESSIVE_GENERIC,
            useBackupDns = false,
            resume = false,
            initialStartPositionMs = resumePosMs,
        )
        startWatchProgressTracker()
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

    fun getSavedWatchProgressMs(itemType: String, itemId: String): Long {
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val pos = resolveResumablePositionMs(key)
        return if (pos == C.TIME_UNSET) 0L else pos
    }

    fun saveRecordingWatchProgress(recording: Recording, positionMs: Long, durationMs: Long) {
        saveWatchProgressInternal(
            itemType = "recording",
            itemId = recording.id,
            title = recording.title.ifBlank { recording.channelTitle },
            channelId = recording.channelId,
            positionMs = positionMs,
            durationMs = durationMs,
        )
    }

    fun clearWatchProgress(itemKey: String) {
        if (itemKey.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.playbackProgressDao().deleteByKey(itemKey)
        }
    }

    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean = false) {
        val st = _uiState.value
        when (item.itemType.lowercase(Locale.ROOT)) {
            "replay", "vod" -> {
                val replay = st.sportsReplays.firstOrNull { it.replayId == item.itemId }
                if (replay != null) {
                    openSportsReplay(replay, startOver = startOver)
                } else {
                    showToast(str(R.string.err_replay_unavailable))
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
    ) {
        if (itemId.isBlank()) return
        val key = PlaybackProgressEntity.buildKey(itemType, itemId)
        val safePos = positionMs.coerceAtLeast(0L)
        val safeDur = durationMs.coerceAtLeast(0L)
        viewModelScope.launch(Dispatchers.IO) {
            if (safeDur > 0L && (safePos * 100L) / safeDur >= 95L) {
                db.playbackProgressDao().deleteByKey(key)
            } else if ((safeDur > 0L && safePos >= 5_000L) || (safeDur == 0L && safePos >= 10_000L)) {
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
                    )
                )
            }
        }
    }

    private fun persistCurrentNonLiveProgress(markCompleted: Boolean = false) {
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

    private fun startChannelPlayback(
        channel: ChannelEntity,
        preferExtAudio: Boolean,
        forcedFormat: StreamFormat,
        useBackupDns: Boolean,
        playWhenReady: Boolean = true,
    ) {
        if (!isHostForeground) return
        val req = liveRequest(channel, useBackupDns, preparingSinglePlayer = true) ?: return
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
        val req = replayRequest(replay, useBackupDns, preparingSinglePlayer = true) ?: return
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
            startPositionMs = startPosition, playWhenReady = wantPlay)
        val speed = _uiState.value.singlePlayer.playbackSpeed
        if (speed != 1.0f) playerPool.setPlaybackSpeed(0, speed)
        slot.backupDnsAttempted = useBackupDns
        restartStallWatchdog(slot.prepGen)
    }

    fun zapChannel(delta: Int) {
        val effectiveDelta = if (_uiState.value.invertChannelUpDown) -delta else delta
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        val list = getActiveChannelNavigationList()
        if (list.isEmpty()) return
        val cursor = pendingZapChannelId.takeIf { zapDebounceJob?.isActive == true } ?: sp.activeChannelId
        val curIdx = list.indexOfFirst { it.channelId == cursor }
        val nextIdx = if (curIdx < 0) 0 else Math.floorMod(curIdx + effectiveDelta, list.size)
        val target = list[nextIdx]
        zapDebounceJob?.cancel()
        if (target.channelId == sp.activeChannelId) return
        pendingZapChannelId = target.channelId
        zapDebounceJob = viewModelScope.launch {
            delay(250L)
            if (_uiState.value.singlePlayer.isSinglePlayerOpen) {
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
        val base = if (st.tvGuideFavoritesOnly || st.activeSection == NavSection.FAVORITES) {
            ChannelDirectoryPolicy.resolveFavoriteChannels(st.visibleChannels, st.favoriteChannelIds)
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
        persistCurrentNonLiveProgress()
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
        playerPool.releaseSlot(0)
        _uiState.update { cur ->
            val restoreDir = cur.activeSection in setOf(NavSection.TV_GUIDE, NavSection.FAVORITES, NavSection.ALL_CHANNELS)
            val restoreContent = cur.activeSection == NavSection.SPORTS
            cur.copy(
                canReturnToMultiView = false,
                singlePlayer = ActivePlaybackState(
                    aspectMode = cur.singlePlayer.aspectMode,
                    sleepTimerRemainingSec = null,
                ),
                pendingDirectoryFocusRestore = restoreDir,
                returnToDirectoryFocusSeq = if (restoreDir) cur.returnToDirectoryFocusSeq + 1 else cur.returnToDirectoryFocusSeq,
                pendingContentFocusRestore = restoreContent,
                returnToContentFocusSeq = if (restoreContent) cur.returnToContentFocusSeq + 1 else cur.returnToContentFocusSeq,
            )
        }
        sleepTimerJob?.cancel()
    }

    fun consumePendingDirectoryFocusRestore() {
        _uiState.update { it.copy(pendingDirectoryFocusRestore = false) }
    }

    fun consumePendingContentFocusRestore() {
        _uiState.update { it.copy(pendingContentFocusRestore = false) }
    }

    fun togglePauseSinglePlayer() {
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
        if (!isHostForeground) return
        pausedByAfrResync = false
        afrResyncJob?.cancel()
        pausedByBackgroundStop = false
        val state = _uiState.value
        if (!state.singlePlayer.isSinglePlayerOpen || (state.isInPictureInPictureMode && !canEnterPictureInPicture())) return
        val slot = playerPool.getSlot(0) ?: return
        val player = slot.player
        val hasLease = com.dialbird.app.recording.StreamCapacity.device.owns(slot)
        if (hasLease && slot.portalJob?.isActive == true && slot.currentChannelId == state.singlePlayer.activeChannelId) {
            player.playWhenReady = true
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
                player.seekToDefaultPosition()
            }
        } else if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0L)
        }
        player.play()
    }

    fun pauseSinglePlayerIfPlaying() {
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

    fun seekRelativeSinglePlayer(deltaMs: Long) {
        val state = _uiState.value
        val sp = state.singlePlayer
        val player = playerPool.getSlot(0)?.player ?: return
        if (sp.isLiveStream) {
            if (state.liveTimeshiftSec <= 0) return
            val maxPos = maxOf(player.bufferedPosition, player.currentPosition)
            val minPos = (maxPos - state.liveTimeshiftSec * 1000L).coerceAtLeast(0L)
            val target = (player.currentPosition + deltaMs).coerceIn(minPos, maxPos)
            player.seekTo(target)
            return
        }
        val dur = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (player.currentPosition + deltaMs).coerceIn(0L, dur)
        player.seekTo(target)
    }

    fun jumpToLiveEdge() {
        val sp = _uiState.value.singlePlayer
        if (!sp.isSinglePlayerOpen || !sp.isLiveStream) return
        val player = playerPool.getSlot(0)?.player ?: return
        player.seekToDefaultPosition()
        if (!player.playWhenReady) {
            player.play()
        }
    }

    fun shouldContinueBackgroundLiveAudio(): Boolean {
        val st = _uiState.value
        if (st.isTvDevice || !st.bgAudioEnabled) return false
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
                player.seekToDefaultPosition()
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
            )
            is ActivePlaybackTarget.ReplayVod -> startReplayPlayback(
                replay = target.replay,
                preferExtAudio = forceSoftwareDecoder,
                forcedFormat = StreamFormat.AUTO,
                useBackupDns = false,
                resumePlayback = resumePlayback,
            )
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
        activeTarget = ActivePlaybackTarget.LiveChannel(
            peer,
            sp.feedOptions,
            nextFeedIdx,
            sp.gameId,
            _uiState.value.lastReturnedTeamKey,
        )
        val peerDisplayTitle = _uiState.value.channelPrefs[peer.channelId]?.customTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: peer.title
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
        prefs.edit().putBoolean("external_player_warning_ack", true).apply()
    }

    fun openCurrentStreamInExternalPlayer(context: Context) {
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
            if (!StreamUrlResolver.isCredentialSafeTransport(
                    resolved.first.url,
                    StreamUrlResolver.hasPrivateHeaders(resolved.first.headers),
                    StreamUrlResolver.activeConfiguredSecrets(),
                )
            ) {
                ExternalPlayerLauncher.Result.INSECURE_CREDENTIALS.resolveMessage(getApplication())?.let(::showToast)
                return@launch
            }
            val result = ExternalPlayerLauncher.launchExternalPlayer(context, resolved.first, resolved.second)
            if (result == ExternalPlayerLauncher.Result.LAUNCHED) pauseSinglePlayerIfPlaying()
            else result.resolveMessage(getApplication())?.let(::showToast)
        }
    }

    fun openChannelInExternalPlayer(context: Context, channel: ChannelEntity) {
        viewModelScope.launch {
            val req = withContext(Dispatchers.IO) { runCatching { liveRequest(channel)?.materialize() }.getOrNull() }
                ?: return@launch showToast(str(R.string.err_unable_open_channel))
            if (!StreamUrlResolver.isCredentialSafeTransport(
                    req.url,
                    StreamUrlResolver.hasPrivateHeaders(req.headers),
                    StreamUrlResolver.activeConfiguredSecrets(),
                )
            ) {
                ExternalPlayerLauncher.Result.INSECURE_CREDENTIALS.resolveMessage(getApplication())?.let(::showToast)
                return@launch
            }
            if (isHostForeground && _uiState.value.parent.allows(channel)) {
                ExternalPlayerLauncher.launchExternalPlayer(context, req, channel.title)
                    .resolveMessage(getApplication())
                    ?.let(::showToast)
            }
        }
    }

    fun setSleepTimerMinutes(minutes: Int?) {
        sleepTimerJob?.cancel()
        if (minutes == null || minutes <= 0) {
            _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(sleepTimerRemainingSec = null)) }
            showToast(str(R.string.err_sleep_timer_cleared))
            return
        }
        val totalSec = minutes * 60
        _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(sleepTimerRemainingSec = totalSec)) }
        showToast(str(R.string.err_sleep_timer_set, minutes))
        sleepTimerJob = viewModelScope.launch {
            var remaining = totalSec
            while (remaining > 0) {
                delay(1_000L)
                remaining -= 1
                if (!_uiState.value.singlePlayer.isSinglePlayerOpen) return@launch
                _uiState.update { it.copy(singlePlayer = it.singlePlayer.copy(sleepTimerRemainingSec = remaining)) }
            }
            showToast(str(R.string.err_sleep_timer_finished))
            closeSinglePlayer()
        }
    }

    // ==================== STREAM RECOVERY & FAILOVER ====================

    private fun attemptLivePeerFailover(ch: ChannelEntity): Boolean {
        feedHealthStore.recordFailure(ch.channelId, ch.title, nowMs = System.currentTimeMillis())
        _uiState.update { it.copy(unhealthyChannelIds = feedHealthStore.unhealthyChannelIds()) }
        singleSessionTriedChannelIds.add(ch.channelId)
        val peer = findNextPeer(ch) ?: return false

        showToast(str(R.string.err_stream_failover, peer.title))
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
        val peerDisplayTitle = _uiState.value.channelPrefs[peer.channelId]?.customTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: peer.title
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
                persistCurrentNonLiveProgress(markCompleted = true)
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
                slot.formatFlipAttempted = true
                launchFenced(delayMs) { s ->
                    when (curTarget) {
                        is ActivePlaybackTarget.LiveChannel ->
                            startChannelPlayback(curTarget.channel, s.preferExtensionAudio, altFmt, s.backupDnsAttempted)
                        is ActivePlaybackTarget.CatchupProgram ->
                            startCatchupPlayback(curTarget.channel, curTarget.program, s.preferExtensionAudio, altFmt, s.backupDnsAttempted)
                        is ActivePlaybackTarget.ReplayVod ->
                            startReplayPlayback(curTarget.replay, s.preferExtensionAudio, altFmt, s.backupDnsAttempted)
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
                        null -> Unit
                    }
                }
            }
            PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF -> {
                val srcId = _uiState.value.singlePlayer.activeSourceId
                val hasBackup = withPlaybackSecrets(srcId) { it.xtreamBackupBaseUrl.isNotBlank() } ?: return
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
                it.channelId == explicitBackupId && state.parent.allows(it)
            }
            if (explicitMatch != null) return explicitMatch
        }
        val sp = state.singlePlayer
        for (opt in sp.feedOptions) {
            if (opt.channelId !in singleSessionTriedChannelIds) {
                val match = state.allEnabledChannels.firstOrNull { it.channelId == opt.channelId && state.parent.allows(it) }
                if (match != null) return match
            }
        }
        val idx = catalogIndex ?: return null
        return idx.getFailoverPeers(current, singleSessionTriedChannelIds).firstOrNull { state.parent.allows(it) }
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
        val canAssignNow = isHostForeground && !state.singlePlayer.isSinglePlayerOpen && state.activeSection == NavSection.MULTI_VIEW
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
        val budget = _uiState.value.multiViewBudget
        if (!budget.isMultiViewSupported) {
            showToast(str(R.string.err_multiview_requires_two))
            return
        }
        val maxTiles = budget.maxTilesForLayout(_uiState.value.multiView.layout)
        val sourcesById = _uiState.value.sources.filter { it.enabled }.associateBy { it.id }
        val picked = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = _uiState.value.visibleChannels.filter(_uiState.value.parent::allows),
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            unhealthyIds = _uiState.value.unhealthyChannelIds,
            accountBySource = budget.accountBySource,
            peerPool = _uiState.value.allEnabledChannels.filter(_uiState.value.parent::allows),
        )
        assignMultiViewChannels(picked, sportsOnly = true)
        if (picked.size < 2) showToast(str(R.string.err_multiview_fewer_sports))
    }

    fun assignMultiViewChannels(requested: List<ChannelEntity>) = assignMultiViewChannels(requested, sportsOnly = false)

    private fun assignMultiViewChannels(requested: List<ChannelEntity>, sportsOnly: Boolean) {
        val state = _uiState.value
        if (!isHostForeground || state.singlePlayer.isSinglePlayerOpen || state.activeSection != NavSection.MULTI_VIEW) return
        val budget = _uiState.value.multiViewBudget
        if (!budget.isMultiViewSupported) {
            showToast(str(R.string.err_multiview_disabled_single))
            return
        }
        val maxTiles = budget.maxTilesForLayout(_uiState.value.multiView.layout)
        val sourcesById = _uiState.value.sources.filter { it.enabled }.associateBy { it.id }
        val assigned = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(
            requestedChannels = requested.filter(state.parent::allows),
            allEnabledChannels = state.allEnabledChannels.filter { state.parent.allows(it) && (!sportsOnly || MultiViewBudgetPolicy.isEligibleSports(it)) },
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            accountBySource = budget.accountBySource,
        )
        if (assigned.isEmpty()) {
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
        // Start newly requested/changed tiles first so unchanged errored tiles can never steal capacity from them.
        for (idx in (changedSlots + unchangedRetrySlots)) {
            val ch = assigned.getOrNull(idx) ?: continue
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
                continue
            }
            val slot = playerPool.getOrCreateSlot(idx, isMultiView = true, config = baseCfg, isLiveContent = true)
            playerPool.playStream(slot, ch.channelId, req, isLive = true)
        }
    }

    fun retryMultiViewTile(
        tileIndex: Int,
        resetRecovery: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        preferExtAudio: Boolean = false,
    ) {
        if (!isHostForeground || _uiState.value.activeSection != NavSection.MULTI_VIEW) return
        multiViewRecoveryJobs.remove(tileIndex)?.cancel()
        val ch = _uiState.value.multiView.tileChannels.getOrNull(tileIndex) ?: return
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
        if (!isHostForeground || state.singlePlayer.isSinglePlayerOpen || state.activeSection != NavSection.MULTI_VIEW) return
        if (!state.parent.allows(newChannel)) return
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
            if (rec.status == Recording.ACTIVE) {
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
            state.parent.allows(cand) && others.none { other -> isSameMultiViewFeed(other, cand) }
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
        mv.tileChannels.getOrNull(audio)?.let { audCh ->
            playerPool.updateAudioSyncOffsetMs(currentEngineConfig(audCh.channelId).audioSyncOffsetMs)
        }
    }

    private fun releaseMultiViewSlotsOnly() {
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
        val rawChosen = state.allEnabledChannels.firstOrNull { it.channelId == chosen.channelId } ?: chosen
        if (!state.parent.allows(rawChosen) || !state.parent.allows(chosen)) {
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
        val mv = _uiState.value.multiView
        if (mv.tileChannels.isEmpty()) {
            showToast(str(R.string.err_multiview_add_before_preset))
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
            db.multiViewPresetDao().upsert(entity)
        }
        showToast(str(R.string.err_multiview_preset_saved, cleanName))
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
        val byId = state.allEnabledChannels.filter(state.parent::allows).associateBy { it.channelId }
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
        if (id.isBlank()) return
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
        val st = _uiState.value
        val enabled = st.sources.filter { it.enabled }
        val budget = connectionBudget(enabled, safe, st.allEnabledChannels, st.visibleChannels.size)
        _uiState.update { it.copy(multiViewDecoderCap = safe) }
        enforceMultiViewBudgetOnActiveSlots(budget)
    }

    fun setSyncOnMetered(enabled: Boolean) {
        prefs.edit().putBoolean("sync_on_metered", enabled).apply()
        _uiState.update { it.copy(syncOnMetered = enabled) }
        PeriodicSyncWorker.schedule(getApplication(), _uiState.value.epgRefreshIntervalHours)
    }

    fun setEpgRefreshIntervalHours(hours: Int) {
        val safe = hours.coerceIn(6, 24)
        prefs.edit().putInt("epg_refresh_hours", safe).apply()
        _uiState.update { it.copy(epgRefreshIntervalHours = safe) }
        PeriodicSyncWorker.schedule(getApplication(), safe)
        showToast(str(R.string.err_bg_refresh_set, safe))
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
            cur.copy(
                appLanguageTag = normalized,
                syncStatusText = if (cur.isSyncing) cur.syncStatusText else computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size),
            )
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
        if (!LiveTimeshiftPolicy.isDiskBacked(clamped)) {
            LiveTimeshiftCache.releaseAndClear(getApplication())
        }
        _uiState.update { it.copy(liveTimeshiftSec = clamped) }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun getLiveBehindOffsetMs(): Long = playerPool.liveBehindOffsetMs(0)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun jumpToLiveEdgeSinglePlayer() {
        playerPool.jumpToLiveEdge(0)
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
        prefs.edit().putBoolean("biometric_parental_enabled", enabled).apply()
        _uiState.update { it.copy(biometricParentalEnabled = enabled) }
    }

    fun startLanOnboarding(
        cloneShareMode: Boolean = false,
        cloneIncludeCredentials: Boolean = false,
    ) {
        if (_uiState.value.parent.restricted) return selectSection(NavSection.SETTINGS)
        lanStartJob?.cancel()
        lanStartJob = viewModelScope.launch(Dispatchers.IO) {
            val ip = LanOnboardingServer.resolveLocalLanIp(getApplication())
            if (ip.isBlank() || ip == "127.0.0.1" || ip == "::1") {
                showToast(str(R.string.err_lan_connect_wifi))
                return@launch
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
            if (!isActive) return@launch
            val actualIp = lanOnboardingServer.boundHostIp
            if (port == null || actualIp.isBlank() || actualIp == "127.0.0.1" || actualIp == "::1") {
                lanOnboardingServer.stop(notifyTimeout = false)
                showToast(str(R.string.err_lan_server_open_failed, ip))
                return@launch
            }
            val host = if (':' in actualIp) "[$actualIp]" else actualIp
            val url = "https://$host:$port"
            val qr = LanOnboardingServer.generateQrBitmap(url, 320)
            if (!isActive) {
                lanOnboardingServer.stop(notifyTimeout = false)
                return@launch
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

    suspend fun discoverLanCloneTvs(): List<DiscoveredCloneTv> = withContext(Dispatchers.IO) {
        runCatching { LanTvCloneClient.discoverSharingTvs() }.getOrDefault(emptyList())
    }

    suspend fun pullLanCloneAndImport(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String {
        val rawJson = withContext(Dispatchers.IO) {
            LanTvCloneClient.pullBackupJson(
                host = host,
                port = port,
                pin = pin,
                expectedFingerprintPrefix = expectedFingerprintPrefix,
            )
        }
        return importBackupJson(rawJson)
    }

    fun stopLanOnboarding() {
        lanStartJob?.cancel()
        lanStartJob = null
        lanOnboardingServer.stop(notifyTimeout = false)
        _uiState.update { it.copy(lanSetup = LanSetupUiState()) }
    }

    suspend fun exportBackupJson(includeCredentials: Boolean): String = withContext(Dispatchers.IO) {
        val st = _uiState.value
        if (includeCredentials) {
            check(!st.parent.restricted) { str(R.string.parental_unlock_before_export) }
        }
        ConfigBackupCodec.exportJson(
            sources = db.playlistSourceDao().getAll(),
            secretProvider = secretStore,
            favoriteIds = db.favoriteDao().getAllIds(),
            groupPrefs = db.groupPrefDao().getAll(),
            channelPrefs = db.channelPrefDao().getAll(),
            myTeams = db.myTeamDao().getAll(),
            settings = BackupPlaybackSettings(
                useDeviceLocalTimezone = st.useDeviceLocalTimezone,
                manualTimezoneId = st.manualTimezoneId,
                use24HourTime = st.use24HourTime,
                autoResumeLastChannel = st.autoResumeLastChannel,
                defaultUserAgent = st.defaultUserAgent,
                multiViewDecoderCap = st.multiViewDecoderCap,
                epgRefreshIntervalHours = st.epgRefreshIntervalHours,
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
            ),
            includeCredentials = includeCredentials,
            multiViewPresets = db.multiViewPresetDao().getAll(),
            extraEpgSources = db.extraEpgSourceDao().getAll(),
            autoDvrRules = db.autoDvrRuleDao().getAll(),
            smbDvrConfig = secretStore.getSmbDvrConfig(),
        )
    }

    suspend fun importBackupJson(rawJson: String): String {
        val payload = ConfigBackupCodec.decodeJson(rawJson)
        require(payload.includesCredentials || payload.sources.none { it.secrets != null }) {
            str(R.string.err_backup_sanitized_creds)
        }
        require(payload.includesCredentials || (payload.settings.smbPassword.isBlank() && payload.settings.smbUsername.isBlank())) {
            str(R.string.err_backup_sanitized_creds)
        }
        require(payload.autoDvrRules.size <= 200) { "Backup contains too many Auto-DVR rules" }
        for (rule in payload.autoDvrRules) {
            require(rule.id.isNotBlank() && rule.matchQuery.isNotBlank()) { "Invalid Auto-DVR rule in backup" }
        }
        if (payload.settings.smbHost.isNotBlank()) {
            val lanAllowed = withContext(Dispatchers.IO) {
                SmbRecordingStorage.isAllowedLanSmbHost(payload.settings.smbHost)
            }
            require(lanAllowed) { "Backup SMB host must be a private LAN address or local hostname" }
        }
        if (payload.settings.smbShare.isNotBlank()) {
            require(SmbRecordingStorage.sanitizeShareName(payload.settings.smbShare) != null) {
                "Invalid SMB share name in backup"
            }
        }
        if (payload.settings.smbSubdir.isNotBlank()) {
            require(SmbRecordingStorage.sanitizeSubdir(payload.settings.smbSubdir) != null) {
                "Invalid SMB subfolder in backup"
            }
        }
        require(payload.myTeams.size <= 500) { str(R.string.err_backup_too_many_teams) }
        require(payload.multiViewPresets.size <= 100) { str(R.string.err_backup_too_many_presets) }
        for (preset in payload.multiViewPresets) {
            val chArr = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(preset.channelIdsJson) }.getOrNull()
                as? kotlinx.serialization.json.JsonArray
            require(chArr != null && chArr.size <= 16) { str(R.string.err_backup_invalid_preset_channels) }
            for (elem in chArr) {
                val prim = elem as? kotlinx.serialization.json.JsonPrimitive
                require(prim != null && prim.isString && prim.content.isNotBlank()) {
                    str(R.string.err_backup_invalid_preset_channel_id)
                }
            }
        }
        require(payload.extraEpgSources.size <= 50) { str(R.string.err_backup_too_many_extra_epg) }
        for (epg in payload.extraEpgSources) {
            require(epg.id.isNotBlank() && "__staging" !in epg.id && !epg.id.startsWith("__stg__")) {
                str(R.string.err_backup_invalid_extra_epg_id)
            }
            if (epg.epgUrl.isNotBlank()) {
                require(
                    StreamUrlResolver.isSafeHttpUrl(epg.epgUrl) &&
                        StreamUrlResolver.isCredentialSafeTransport(epg.epgUrl, credentialed = false),
                ) {
                    str(R.string.err_backup_unsafe_extra_epg_url)
                }
                require(payload.includesCredentials || !ConfigBackupCodec.urlMayContainCredentials(epg.epgUrl)) {
                    str(R.string.err_backup_sanitized_auth_epg)
                }
            }
        }
        for (team in payload.myTeams) {
            val leaguesElem = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(team.leaguesJson) }.getOrNull()
            val arr = leaguesElem as? kotlinx.serialization.json.JsonArray
            require(arr != null && arr.size <= 16) { str(R.string.err_backup_invalid_team_leagues) }
            for (item in arr) {
                val obj = item as? kotlinx.serialization.json.JsonObject
                require(obj != null) { str(R.string.err_backup_invalid_team_league_entry) }
                val sportPath = (obj["sportPath"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                val espnId = (obj["espnId"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                require(EspnClient.SAFE_SPORT_PATH_RE.matches(sportPath) && EspnClient.SAFE_ESPN_ID_RE.matches(espnId)) {
                    str(R.string.err_backup_unsafe_team_endpoint)
                }
            }
        }
        for (s in payload.sources) {
            require(s.id.isNotBlank() && "__staging" !in s.id && !s.id.startsWith("__stg__")) {
                str(R.string.err_backup_invalid_source_id)
            }
            s.secrets?.let { sec ->
                val cleanHeaderVal = StreamUrlResolver.sanitizeHeaderValue(sec.exportHeaderValue)
                val hasCustomHeader = cleanHeaderVal.isNotBlank()
                if (sec.playlistUrl.startsWith("content://")) {
                    val uri = android.net.Uri.parse(sec.playlistUrl)
                    require(getApplication<Application>().contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
                        str(R.string.err_backup_select_local_doc)
                    }
                } else if (sec.playlistUrl.isNotBlank()) {
                    require(StreamUrlResolver.isSafeHttpUrl(sec.playlistUrl) &&
                        StreamUrlResolver.isCredentialSafeTransport(sec.playlistUrl, credentialed = hasCustomHeader)) {
                        str(R.string.err_backup_unsafe_playlist_url)
                    }
                }
                if (sec.epgUrl.isNotBlank()) {
                    require(StreamUrlResolver.isSafeHttpUrl(sec.epgUrl) &&
                        StreamUrlResolver.isCredentialSafeTransport(sec.epgUrl, credentialed = hasCustomHeader)) {
                        str(R.string.err_backup_unsafe_epg_url)
                    }
                }
                if (sec.xtreamBaseUrl.isNotBlank()) {
                    require(StreamUrlResolver.isSafeHttpUrl(sec.xtreamBaseUrl) &&
                        StreamUrlResolver.isCredentialSafeTransport(sec.xtreamBaseUrl, credentialed = true)) {
                        str(R.string.err_backup_unsafe_xtream_url)
                    }
                }
                if (sec.xtreamBackupBaseUrl.isNotBlank()) {
                    require(StreamUrlResolver.isSafeHttpUrl(sec.xtreamBackupBaseUrl) &&
                        StreamUrlResolver.isCredentialSafeTransport(sec.xtreamBackupBaseUrl, credentialed = true)) {
                        str(R.string.err_backup_unsafe_xtream_backup_url)
                    }
                }
                if (sec.portalUrl.isNotBlank()) {
                    require(runCatching { com.dialbird.app.data.ingest.StalkerPortal.endpoints(sec.portalUrl) }.isSuccess) {
                        str(R.string.err_backup_unsafe_portal_url)
                    }
                }
                if (sec.portalMac.isNotBlank()) {
                    require(com.dialbird.app.data.ingest.StalkerPortal.validMac(sec.portalMac)) {
                        str(R.string.err_backup_invalid_portal_mac)
                    }
                }
                if (sec.hdhomerunHost.isNotBlank()) {
                    val hdhrLanOk = withContext(Dispatchers.IO) {
                        SmbRecordingStorage.isAllowedLanSmbHost(sec.hdhomerunHost)
                    }
                    require(hdhrLanOk) { "Backup HDHomeRun host must be a private LAN address or local hostname" }
                }
                if (sec.exportHeaderName.isNotBlank()) require(StreamUrlResolver.isValidCustomHeaderName(sec.exportHeaderName)) { str(R.string.err_backup_invalid_header_name) }
            }
        }

        var restoredSmbConfig: SmbDvrConfig? = null
        withContext(Dispatchers.IO) {
            SyncRepository.globalSyncMutex.withLock {
                val replacements = if (!payload.includesCredentials) emptyMap() else payload.sources.mapNotNull { source ->
                    source.secrets?.let { secret ->
                        val requestedConn = (secret.configuredMaxConnections ?: source.maxConnections)
                            .coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                        source.id to secret.copy(
                            configuredMaxConnections = requestedConn,
                            exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(secret.exportHeaderValue),
                            streamStorageKey = "",
                            epgCacheScope = "",
                            discoveredEpgUrls = secret.discoveredEpgUrls.filter(StreamUrlResolver::isSafeHttpUrl),
                        )
                    }
                }.toMap()
                val existingSecretKeys = secretStore.allSecrets().keys
                val previousExisting = replacements.keys.filter { it in existingSecretKeys }.associateWith(secretStore::getSecrets)
                val newlyAddedSecretKeys = replacements.keys.filter { it !in existingSecretKeys }
                val previousSmb = runCatching { secretStore.getSmbDvrConfig() }.getOrDefault(SmbDvrConfig())
                val stCfg = payload.settings
                val shouldUpdateSmb = payload.schemaVersion >= 4 &&
                    (stCfg.smbEnabled || stCfg.smbHost.isNotBlank() || stCfg.smbShare.isNotBlank())
                val nextSmb = if (shouldUpdateSmb) {
                    val cleanHost = stCfg.smbHost.trim()
                    val cleanShare = SmbRecordingStorage.sanitizeShareName(stCfg.smbShare).orEmpty()
                    val cleanSubdir = SmbRecordingStorage.sanitizeSubdir(stCfg.smbSubdir)?.ifEmpty { "Dialbird" } ?: "Dialbird"
                    val sameTarget = previousSmb.host.equals(cleanHost, ignoreCase = true) &&
                        previousSmb.share.equals(cleanShare, ignoreCase = true)
                    SmbDvrConfig(
                        enabled = stCfg.smbEnabled && cleanHost.isNotEmpty() && cleanShare.isNotEmpty(),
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
                        domain = stCfg.smbDomain.trim(),
                    )
                } else {
                    null
                }
                try {
                    db.withTransaction {
                        restoreDatabaseRows(payload)
                        secretStore.setSecretsBatch(replacements)
                        if (nextSmb != null) {
                            secretStore.setSmbDvrConfig(nextSmb)
                        }
                    }
                    restoredSmbConfig = nextSmb
                } catch (failure: Exception) {
                    if (previousExisting.isNotEmpty()) {
                        runCatching { secretStore.setSecretsBatch(previousExisting) }
                            .onFailure { failure.addSuppressed(it) }
                    }
                    for (newKey in newlyAddedSecretKeys) {
                        runCatching { secretStore.deleteSecrets(newKey) }
                            .onFailure { failure.addSuppressed(it) }
                    }
                    if (nextSmb != null) {
                        runCatching { secretStore.setSmbDvrConfig(previousSmb) }
                            .onFailure { failure.addSuppressed(it) }
                    }
                    refreshActiveConfiguredSecrets()
                    throw failure
                }
                refreshActiveConfiguredSecrets()
            }
        }
        val st = payload.settings
        withContext(Dispatchers.Main.immediate) {
            setUseDeviceLocalTimezone(st.useDeviceLocalTimezone)
            setManualTimezoneId(st.manualTimezoneId)
            setUse24HourTime(st.use24HourTime)
            setAutoResumeLastChannel(st.autoResumeLastChannel)
            setDefaultUserAgent(st.defaultUserAgent)
            setMultiViewDecoderCap(st.multiViewDecoderCap)
            setSyncOnMetered(st.syncOnMetered)
            setEpgRefreshIntervalHours(st.epgRefreshIntervalHours)
            setShowUnhealthyFeeds(st.showUnhealthyFeeds)
            setAfrMode(AfrMode.fromString(st.afrMode))
            setAfrSwitchDelayMs(st.afrSwitchDelayMs)
            setLiveBufferProfile(LiveBufferProfile.fromString(st.liveBufferProfile))
            setAudioOutputMode(AudioOutputMode.fromString(st.audioOutputMode))
            setVideoDecoderMode(VideoDecoderMode.fromString(st.videoDecoderMode))
            setAbrPolicy(AbrPolicy.fromString(st.abrPolicy))
            setTunneledPlayback(st.tunneledPlayback)
            setAudioSyncOffsetMs(st.audioSyncOffsetMs)
            setStereoDownmix(st.stereoDownmix)
            setPreviewInGuide(st.previewInGuide)
            setShowCornerClock(st.showCornerClock)
            setInvertChannelUpDown(st.invertChannelUpDown)
            if (st.themeMode.isNotBlank()) {
                setThemeMode(AppThemeMode.fromPref(st.themeMode, isTvDefault = _uiState.value.isTvDevice))
                setThemeLightStartMin(st.themeLightStartMin)
                setThemeDarkStartMin(st.themeDarkStartMin)
            }
            if (payload.schemaVersion >= 4) {
                setDvrPadding(st.dvrPrePaddingMin, st.dvrPostPaddingMin)
                setLiveTimeshiftSeconds(st.liveTimeshiftSec)
                setTvPipEnabled(st.tvPipEnabled)
                setBgAudioEnabled(st.bgAudioEnabled)
                if (!_uiState.value.parent.restricted) {
                    setBiometricParentalEnabled(st.biometricParentalEnabled)
                }
                setRemoteKeyBindings(st.remoteKeyBindings)
                setCaptionStyle(st.captionStyle)
                val normalizedLang = DialbirdLocales.normalizeTag(st.appLanguageTag)
                if (normalizedLang != _uiState.value.appLanguageTag) {
                    setAppLanguage(normalizedLang)
                }
            }
            if (payload.schemaVersion >= 5) {
                setCommercialSkipMode(CommercialSkipMode.fromString(st.commercialSkipMode))
                setCommercialJumpSeconds(st.commercialJumpSec)
            }
            prefs.edit()
                .putStringSet("selected_regions", st.selectedRegions.toHashSet())
                .putStringSet("selected_metros", st.selectedMetros.toHashSet())
                .putStringSet("enabled_leagues", st.enabledLeagues.toHashSet())
                .putBoolean("onboarding_completed", st.onboardingCompleted || payload.sources.isNotEmpty())
                .apply()
            _uiState.update {
                it.copy(
                    selectedRegions = st.selectedRegions.toSet(),
                    selectedMetros = st.selectedMetros.toSet(),
                    enabledLeagues = st.enabledLeagues.toSet(),
                    selectedLeague = it.selectedLeague.takeIf(st.enabledLeagues::contains) ?: "all",
                    onboardingCompleted = st.onboardingCompleted || payload.sources.isNotEmpty(),
                    showOnboardingOverlay = !(st.onboardingCompleted || payload.sources.isNotEmpty()),
                    smbDvr = restoredSmbConfig?.let { restored -> smbConfigToUiState(restored) } ?: it.smbDvr,
                )
            }
            if (payload.includesCredentials && payload.sources.any { it.enabled }) {
                syncJob?.cancel()
                syncAllSources()
            } else if (payload.autoDvrRules.isNotEmpty()) {
                evaluateAutoDvrRules()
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

    private suspend fun restoreDatabaseRows(payload: com.dialbird.app.data.config.DialbirdBackupPayload) {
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
                )
            )
        }
        if (payload.groupPrefs.isNotEmpty()) {
            db.groupPrefDao().upsertAll(
                payload.groupPrefs.map { GroupPrefEntity(it.groupKey, it.hidden, it.sortOrder) }
            )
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
                val effectiveUrl = e.epgUrl.trim().ifBlank {
                    if (!payload.includesCredentials) existing?.epgUrl.orEmpty() else ""
                }
                if (effectiveUrl.isBlank()) return@mapNotNull null
                ExtraEpgSourceEntity(
                    id = e.id,
                    name = e.name.trim().take(64).ifBlank { str(R.string.settings_extra_epg_default_name) },
                    epgUrl = effectiveUrl,
                    enabled = e.enabled,
                    etag = if (existing?.epgUrl == effectiveUrl) existing.etag else null,
                    lastSyncEpochSec = if (existing?.epgUrl == effectiveUrl) existing.lastSyncEpochSec else 0L,
                    programCount = if (existing?.epgUrl == effectiveUrl) existing.programCount else 0,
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
            if (!paused && _uiState.value.toastMessage != null) {
                val seq = toastSeq
                val durationMs = if (_uiState.value.toastAction != null) 4_000L else 2_500L
                toastJob?.cancel()
                toastJob = viewModelScope.launch(Dispatchers.Main.immediate) {
                    delay(durationMs)
                    if (!toastDismissPaused && toastSeq == seq) {
                        _uiState.update { it.copy(toastMessage = null, toastAction = null) }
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
            _uiState.update { it.copy(toastMessage = msg, toastAction = action) }
            val durationMs = if (action != null) 6_000L else 3_200L
            toastJob = viewModelScope.launch(Dispatchers.Main.immediate) {
                delay(durationMs)
                if (!toastDismissPaused && toastSeq == seq) {
                    _uiState.update { it.copy(toastMessage = null, toastAction = null) }
                }
            }
        }
    }

    fun invokeToastAction() {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val act = _uiState.value.toastAction ?: return@launch
            toastJob?.cancel()
            toastDismissPaused = false
            toastSeq++
            _uiState.update { it.copy(toastMessage = null, toastAction = null) }
            act.onAction()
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
        val wasBgAudio = backgroundLiveAudioActive
        backgroundLiveAudioActive = false
        val effectiveLang = readEffectiveLanguageTag()
        if (effectiveLang != _uiState.value.appLanguageTag) {
            _uiState.update { cur ->
                cur.copy(
                    appLanguageTag = effectiveLang,
                    syncStatusText = if (cur.isSyncing) cur.syncStatusText else computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size),
                )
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
            resumeSinglePlayerIfPaused()
            if (!sp.isLiveStream) startWatchProgressTracker()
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
        persistCurrentNonLiveProgress()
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
                playerPool.getSlot(0)?.let { slot ->
                    val player = slot.player
                    pausedByBackgroundStop = (player.playWhenReady || wasAfrPaused) &&
                        (state.singlePlayer.errorMessage == null || wasRecovering) && player.playbackState != Player.STATE_ENDED
                    playerPool.stopStream(slot, clearItems = false)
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

    override fun onCleared() {
        watchProgressJob?.cancel()
        tvHomeChannelSyncJob?.cancel()
        tvHomeWatchNextJob?.cancel()
        autoDvrEvalJob?.cancel()
        smbTestJob?.cancel()
        multiViewRecoveryJobs.values.forEach { it.cancel() }
        multiViewRecoveryJobs.clear()
        lanStartJob?.cancel()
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
}
