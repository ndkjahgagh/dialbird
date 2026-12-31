import Foundation
import DialbirdCore

/// Domain-scoped `@Observable` Equatable slices published by `AppModel` with equality guards (`A-PERF-1`)
/// so SwiftUI views subscribe strictly to their own domain instead of all 213+ `MainUiState` emissions.

struct AppleShellSlice: Equatable {
    let themeMode: AppThemeMode
    let themeLightStartMin: Int32
    let themeDarkStartMin: Int32
    let useDeviceLocalTimezone: Bool
    let manualTimezoneId: String
    let use24HourTime: Bool
    let isTvDevice: Bool
    let showOnboardingOverlay: Bool
    let isSinglePlayerOpen: Bool
    let activeSection: NavSection
    let enabledModules: EnabledAppModules
    let showOnDemandTab: Bool
    let isMultiViewSupported: Bool
    let activeProfile: UserProfileEntity
    let profilesCount: Int
    let showProfilePicker: Bool
    let isProfileSelectionRequired: Bool
    let isKidsModeRestricted: Bool
    let isMutationRestricted: Bool
    let activeReminderBanner: ReminderBannerState?
    let activeScoreAlert: LiveScoreAlert?
    let simpleTvMode: Bool
    let isSyncing: Bool
    let pendingPlexOfflineAlternatePrompt: PlexOfflineAlternatePrompt?
    let backgroundPipEndedRevision: Int32
    let waitingForPreviousTuner: Bool
    let liveSeekableRangeMs: SeekableRangeMs?
    let confirmedPositionMs: Int64?
    let pendingSeekPositionMs: Int64?
    let tuneTiming: TuneTimingBreakdown?

    init(state st: MainUiState) {
        self.themeMode = st.themeMode
        self.themeLightStartMin = st.themeLightStartMin
        self.themeDarkStartMin = st.themeDarkStartMin
        self.useDeviceLocalTimezone = st.useDeviceLocalTimezone
        self.manualTimezoneId = st.manualTimezoneId
        self.use24HourTime = st.use24HourTime
        self.isTvDevice = st.isTvDevice
        self.showOnboardingOverlay = st.showOnboardingOverlay
        self.isSinglePlayerOpen = st.singlePlayer.isSinglePlayerOpen
        self.activeSection = st.activeSection
        self.enabledModules = st.enabledModules
        self.showOnDemandTab = st.showOnDemandTab
        self.isMultiViewSupported = st.multiViewBudget.isMultiViewSupported
        self.activeProfile = st.activeProfile
        self.profilesCount = st.profiles.count
        self.showProfilePicker = st.showProfilePicker
        self.isProfileSelectionRequired = st.isProfileSelectionRequired
        self.isKidsModeRestricted = st.isKidsModeRestricted
        self.isMutationRestricted = st.isMutationRestricted
        self.activeReminderBanner = st.activeReminderBanner
        self.activeScoreAlert = st.activeScoreAlert
        self.simpleTvMode = st.simpleTvMode
        self.isSyncing = st.isSyncing
        self.pendingPlexOfflineAlternatePrompt = st.pendingPlexOfflineAlternatePrompt
        self.backgroundPipEndedRevision = st.backgroundPipEndedRevision
        self.waitingForPreviousTuner = st.waitingForPreviousTuner
        self.liveSeekableRangeMs = st.singlePlayer.liveSeekableRangeMs
        self.confirmedPositionMs = st.singlePlayer.confirmedPositionMs?.int64Value
        self.pendingSeekPositionMs = st.singlePlayer.pendingSeekPositionMs?.int64Value
        self.tuneTiming = st.singlePlayer.tuneTiming
    }
}

struct AppleCatalogSlice: Equatable {
    let catalogRevision: Int64
    let visibleChannelCount: Int32
    let enabledChannelCount: Int32
    let hasLoadedCatalog: Bool
    let activeSection: NavSection
    let favoriteChannelIds: Set<String>
    let favoriteOrderIds: [String]
    let recentChannelIds: [String]
    let selectedBucket: String?
    let buckets: [String]
    let tvGuideGridMode: Bool
    let tvGuideFavoritesOnly: Bool
    let tvGuideReplaysOnly: Bool
    let directorySearchQuery: String
    let ftsSearchChannelIds: Set<String>?
    let autoPreviewInGuide: Bool
    let previewInGuide: Bool
    let guidePreviewChannelId: String?
    let simpleTvMode: Bool
    let activeProfileId: String
    let isMutationRestricted: Bool
    let effectiveParentRules: ParentRules
    let guideHealth: GuideHealthSummary
    let upcomingFollowedMatches: [FollowedProgrammeMatch]
    let activeSingleChannelId: String
    let isSinglePlayerOpen: Bool
    let isCastConnectingOrConnected: Bool
    let channelGrouping: ChannelGrouping
    let enabledModules: EnabledAppModules
    let useDeviceLocalTimezone: Bool
    let manualTimezoneId: String
    let use24HourTime: Bool
    let unifiedContinueWatching: [UnifiedContinueWatchingItem]
    let continueWatching: [PlaybackProgressEntity]
    let vodWatchlist: [VodWatchlistItem]
    let liveGames: [GameEventItem]
    let hiddenUnhealthy: Set<String>
    let scoreAlertsSpoilerSafe: Bool
    let isSyncing: Bool
    let reminders: [ReminderEntity]
    let recordingsCount: Int
    let sources: [PlaylistSourceEntity]
    let hiddenGroups: Set<String>
    // A sync can edit or soft-delete a rule without changing the number of rows.
    let followedProgrammes: [FollowedProgrammeRule]
    let pendingDirectoryFocusRestore: Bool
    let returnToDirectoryFocusSeq: Int32
    let lastReturnedChannelId: String?
    let lastReturnedProgramStartSec: Int64?
    let downloadIds: Set<String>
    let unifiedWorkCopyGroups: [UnifiedWorkCopyGroup]
    let heldGuideSourceIds: [String]
    let guideDepthMetrics: GuideDepthMetrics
    let logoDiagnostics: LogoDiagnosticsSummary

    init(state st: MainUiState) {
        self.catalogRevision = st.catalogRevision
        self.visibleChannelCount = st.visibleChannelCount
        self.enabledChannelCount = st.enabledChannelCount
        self.hasLoadedCatalog = st.hasLoadedCatalog
        self.activeSection = st.activeSection
        self.favoriteChannelIds = st.favoriteChannelIds
        self.favoriteOrderIds = st.favoriteOrderIds
        self.recentChannelIds = st.recentChannelIds
        self.selectedBucket = st.selectedBucket
        self.buckets = st.buckets
        self.tvGuideGridMode = st.tvGuideGridMode
        self.tvGuideFavoritesOnly = st.tvGuideFavoritesOnly
        self.tvGuideReplaysOnly = st.tvGuideReplaysOnly
        self.directorySearchQuery = st.directorySearchQuery
        self.ftsSearchChannelIds = st.ftsSearchChannelIds
        self.autoPreviewInGuide = st.autoPreviewInGuide
        self.previewInGuide = st.previewInGuide
        self.guidePreviewChannelId = st.guidePreviewChannelId
        self.simpleTvMode = st.simpleTvMode
        self.activeProfileId = st.activeProfile.id
        self.isMutationRestricted = st.isMutationRestricted
        self.effectiveParentRules = st.effectiveParentRules
        self.guideHealth = st.guideHealth
        self.upcomingFollowedMatches = st.upcomingFollowedMatches
        self.activeSingleChannelId = st.singlePlayer.activeChannelId
        self.isSinglePlayerOpen = st.singlePlayer.isSinglePlayerOpen
        self.isCastConnectingOrConnected = st.cast.isConnectingOrConnected
        self.channelGrouping = st.channelGrouping
        self.enabledModules = st.enabledModules
        self.useDeviceLocalTimezone = st.useDeviceLocalTimezone
        self.manualTimezoneId = st.manualTimezoneId
        self.use24HourTime = st.use24HourTime
        self.unifiedContinueWatching = st.unifiedContinueWatching
        self.continueWatching = st.continueWatching
        self.vodWatchlist = st.vodWatchlist
        self.liveGames = Array(st.games.lazy.filter { $0.isLive }.prefix(8))
        self.hiddenUnhealthy = st.showUnhealthyFeeds ? [] : st.unhealthyChannelIds
        self.scoreAlertsSpoilerSafe = st.scoreAlertsSpoilerSafe
        self.isSyncing = st.isSyncing
        self.reminders = st.reminders
        self.recordingsCount = st.recordings.count
        self.sources = st.sources
        self.hiddenGroups = st.hiddenGroups
        self.followedProgrammes = st.followedProgrammes
        self.pendingDirectoryFocusRestore = st.pendingDirectoryFocusRestore
        self.returnToDirectoryFocusSeq = st.returnToDirectoryFocusSeq
        self.lastReturnedChannelId = st.lastReturnedChannelId
        self.lastReturnedProgramStartSec = st.lastReturnedProgramStartSec?.int64Value
        self.downloadIds = Set(st.vodDownloads.lazy.map(\.downloadId))
        self.unifiedWorkCopyGroups = st.unifiedWorkCopyGroups
        self.heldGuideSourceIds = st.guideHealthBySource
            .filter { $0.value.hasHeldGuideFeed }
            .map(\.key)
            .sorted()
        self.guideDepthMetrics = st.guideHealth.depthMetrics
        self.logoDiagnostics = st.guideHealth.logoDiagnostics
    }
}

struct AppleEpgSlice: Equatable {
    let epgRevision: Int64
    let guideMappingRevision: Int32

    init(state st: MainUiState) {
        self.epgRevision = st.epgRevision
        self.guideMappingRevision = st.guideMappingRevision
    }
}

struct ApplePlayerSlice: Equatable {
    let singlePlayer: ActivePlaybackState
    let hasEpisodeChoices: Bool
    let showCornerClock: Bool
    let showStatsForNerds: Bool
    let showFormatBadges: Bool
    let jellyfinSkipMode: JellyfinSkipSegmentMode
    let introDbEnabled: Bool
    let doviProfile7Mode: DoviProfile7Mode
    let captionStyle: CaptionStylePrefs
    let isMutationRestricted: Bool
    let activeProfileId: String
    let useDeviceLocalTimezone: Bool
    let manualTimezoneId: String
    let use24HourTime: Bool
    let isActiveChannelFavorite: Bool
    let canReturnToMultiView: Bool
    let isPipAvailable: Bool
    let pictureAdjustments: PictureAdjustments
    let pictureCompareOriginal: Bool
    let subUseMargins: Bool
    let jellyfinMaxBitrateBps: Int32
    let catalogRevision: Int64
    let catchupDiagnostics: CatchupDiagnosticsState
    let lastChannelId: String?
    let effectiveParentRules: ParentRules
    let playbackEnginePreference: PlaybackEnginePreference
    let plexPreferredPlaybackMode: PlexPlaybackMode
    let pgsHdrBrightnessPercent: Int32
    let useLibassForAss: Bool
    let supportsHandheldPip: Bool
    let iptvLiveEnabled: Bool
    let commercialSkipMode: CommercialSkipMode
    let commercialJumpSec: Int32
    let backgroundPipEndedRevision: Int32
    let waitingForPreviousTuner: Bool
    let liveSeekableRangeMs: SeekableRangeMs?
    let confirmedPositionMs: Int64?
    let pendingSeekPositionMs: Int64?
    let tuneTiming: TuneTimingBreakdown?

    init(state st: MainUiState) {
        self.singlePlayer = st.singlePlayer
        self.hasEpisodeChoices = AppleModelBuilders.shared.hasEpisodeChoices(state: st)
        self.showCornerClock = st.showCornerClock
        self.showStatsForNerds = st.showStatsForNerds
        self.showFormatBadges = st.showFormatBadges
        self.jellyfinSkipMode = st.jellyfinSkipMode
        self.introDbEnabled = st.introDbEnabled
        self.doviProfile7Mode = st.doviProfile7Mode
        self.captionStyle = st.captionStyle
        self.isMutationRestricted = st.isMutationRestricted
        self.activeProfileId = st.activeProfile.id
        self.useDeviceLocalTimezone = st.useDeviceLocalTimezone
        self.manualTimezoneId = st.manualTimezoneId
        self.use24HourTime = st.use24HourTime
        let activeId = st.singlePlayer.activeChannelId
        self.isActiveChannelFavorite = !activeId.isEmpty && st.favoriteChannelIds.contains(activeId)
        self.canReturnToMultiView = st.canReturnToMultiView
        self.isPipAvailable = st.isPipAvailable
        self.pictureAdjustments = st.pictureAdjustments
        self.pictureCompareOriginal = st.pictureCompareOriginal
        self.subUseMargins = st.subUseMargins
        self.jellyfinMaxBitrateBps = st.jellyfin.maxStreamingBitrateBps
        self.catalogRevision = st.catalogRevision
        self.catchupDiagnostics = st.catchupDiagnostics
        self.lastChannelId = st.lastChannelId
        self.effectiveParentRules = st.effectiveParentRules
        self.playbackEnginePreference = st.playbackEnginePreference
        self.plexPreferredPlaybackMode = st.plex.preferredPlaybackMode
        self.pgsHdrBrightnessPercent = st.pgsHdrBrightnessPercent
        self.useLibassForAss = st.useLibassForAss
        self.supportsHandheldPip = st.supportsHandheldPip
        self.iptvLiveEnabled = st.enabledModules.iptvLive
        self.commercialSkipMode = st.commercialSkipMode
        self.commercialJumpSec = st.commercialJumpSec
        self.backgroundPipEndedRevision = st.backgroundPipEndedRevision
        self.waitingForPreviousTuner = st.waitingForPreviousTuner
        self.liveSeekableRangeMs = st.singlePlayer.liveSeekableRangeMs
        self.confirmedPositionMs = st.singlePlayer.confirmedPositionMs?.int64Value
        self.pendingSeekPositionMs = st.singlePlayer.pendingSeekPositionMs?.int64Value
        self.tuneTiming = st.singlePlayer.tuneTiming
    }
}

struct AppleSyncSlice: Equatable {
    let isSyncing: Bool
    let sources: [PlaylistSourceEntity]
    let extraEpgSources: [ExtraEpgSourceEntity]
    let guideHealth: GuideHealthSummary
    let guideDepthMetrics: GuideDepthMetrics
    let logoDiagnostics: LogoDiagnosticsSummary
    let bgSyncEnabled: Bool
    let syncOnLaunch: Bool
    let epgRefreshIntervalHours: Int32

    init(state st: MainUiState) {
        self.isSyncing = st.isSyncing
        self.sources = st.sources
        self.extraEpgSources = st.extraEpgSources
        self.guideHealth = st.guideHealth
        self.guideDepthMetrics = st.guideHealth.depthMetrics
        self.logoDiagnostics = st.guideHealth.logoDiagnostics
        self.bgSyncEnabled = st.bgSyncEnabled
        self.syncOnLaunch = st.syncOnLaunch
        self.epgRefreshIntervalHours = st.epgRefreshIntervalHours
    }
}

struct ApplePlexSlice: Equatable {
    let enabled: Bool
    let plex: PlexUiState
    let vodDownloads: [VodDownloadEntity]
    let vodWatchlist: [VodWatchlistItem]
    let hideUnstartedEpisodeSpoilers: Bool
    let watchedThresholdPercent: Int32
    let isMutationRestricted: Bool
    let effectiveParentRules: ParentRules
    let activeProfileId: String

    init(state st: MainUiState) {
        self.enabled = st.enabledModules.plex
        self.plex = st.plex
        self.vodDownloads = st.vodDownloads
        self.vodWatchlist = st.vodWatchlist
        self.hideUnstartedEpisodeSpoilers = st.hideUnstartedEpisodeSpoilers
        self.watchedThresholdPercent = st.watchedThresholdPercent
        self.isMutationRestricted = st.isMutationRestricted
        self.effectiveParentRules = st.effectiveParentRules
        self.activeProfileId = st.activeProfile.id
    }
}

struct AppleJellyfinSlice: Equatable {
    let enabledModules: EnabledAppModules
    let jellyfin: JellyfinUiState
    let iptvVod: IptvVodUiState
    let selectedOnDemandSourceKey: String
    let vodDownloads: [VodDownloadEntity]
    let vodWatchlist: [VodWatchlistItem]
    let hideUnstartedEpisodeSpoilers: Bool
    let watchedThresholdPercent: Int32
    let isMutationRestricted: Bool
    let effectiveParentRules: ParentRules
    let activeProfileId: String
    let personFilterQuery: String
    let tmdbConfigured: Bool
    let tmdbMetadata: [String: VodMetadataCacheEntity]
    let iptvVodEnabled: Bool
    let vodCapableSourceIds: [String]

    init(state st: MainUiState) {
        self.enabledModules = st.enabledModules
        self.jellyfin = st.jellyfin
        self.iptvVod = st.iptvVod
        self.selectedOnDemandSourceKey = st.selectedOnDemandSourceKey
        self.vodDownloads = st.vodDownloads
        self.vodWatchlist = st.vodWatchlist
        self.hideUnstartedEpisodeSpoilers = st.hideUnstartedEpisodeSpoilers
        self.watchedThresholdPercent = st.watchedThresholdPercent
        self.isMutationRestricted = st.isMutationRestricted
        self.effectiveParentRules = st.effectiveParentRules
        self.activeProfileId = st.activeProfile.id
        self.personFilterQuery = st.personFilterQuery
        self.tmdbConfigured = st.tmdbConfigured
        self.tmdbMetadata = st.tmdbMetadataByKey
        self.iptvVodEnabled = st.iptvVodEnabled
        self.vodCapableSourceIds = st.vodCapableSources.map(\.id)
    }
}

struct AppleSettingsSlice: Equatable {
    let activeProfile: UserProfileEntity
    let profilesCount: Int
    let isKidsModeRestricted: Bool
    let isMutationRestricted: Bool
    let isProfileSelectionRequired: Bool
    let parent: ParentRules
    let enabledModules: EnabledAppModules
    let sources: [PlaylistSourceEntity]
    let extraEpgSourcesCount: Int
    let visibleChannelCount: Int32
    let enabledChannelCount: Int32
    let activeSingleChannelId: String
    let lastChannelId: String?
    let plex: PlexUiState
    let jellyfinConfigured: Bool
    let jellyfinServerName: String
    let jellyfinMaxBitrateBps: Int32
    let smbDvr: SmbDvrUiState
    let userSyncConfig: UserSyncConfig
    let userSyncStatus: UserSyncStatus
    let speedTest: SpeedTestUiState
    let channelDiagnostics30s: ChannelDiagnostics30sState
    let guideHealth: GuideHealthSummary
    let isSyncing: Bool
    let bgSyncEnabled: Bool
    let syncOnLaunch: Bool
    let syncOnMetered: Bool
    let epgRefreshIntervalHours: Int32
    let startupCatalogCacheEnabled: Bool
    let startupCacheStats: StartupCacheStats
    let themeMode: AppThemeMode
    let themeLightStartMin: Int32
    let themeDarkStartMin: Int32
    let useDeviceLocalTimezone: Bool
    let manualTimezoneId: String
    let use24HourTime: Bool
    let autoResumeLastChannel: Bool
    let simpleTvMode: Bool
    let previewInGuide: Bool
    let autoPreviewInGuide: Bool
    let showCornerClock: Bool
    let showStatsForNerds: Bool
    let showFormatBadges: Bool
    let invertChannelUpDown: Bool
    let bgAudioEnabled: Bool
    let liveBufferProfile: LiveBufferProfile
    let liveTimeshiftSec: Int32
    let videoDecoderMode: VideoDecoderMode
    let playbackEnginePreference: PlaybackEnginePreference
    let audioGainPercent: Int32
    let audioSyncOffsetMs: Int32
    let stereoDownmix: Bool
    let broadcastLoudnessMode: BroadcastLoudnessMode
    let abrPolicy: AbrPolicy
    let afrMode: AfrMode
    let afrScope: AfrScope
    let afrSwitchDelayMs: Int32
    let doviProfile7Mode: DoviProfile7Mode
    let pgsHdrBrightnessPercent: Int32
    let useLibassForAss: Bool
    let subUseMargins: Bool
    let plexSubtitlePolicy: PlexSubtitlePolicy
    let captionStyle: CaptionStylePrefs
    let preferredVodAudioLang: String
    let preferredVodSubtitleLang: String
    let autoPlayNextEpisode: Bool
    let hideUnstartedEpisodeSpoilers: Bool
    let rewindOnResumeSec: Int32
    let watchedThresholdPercent: Int32
    let iptvVodEnabled: Bool
    let introDbEnabled: Bool
    let jellyfinSkipMode: JellyfinSkipSegmentMode
    let tmdbConfigured: Bool
    let offlineMaxStorageGb: Int32
    let dvrPrePaddingMin: Int32
    let dvrPostPaddingMin: Int32
    let commercialSkipMode: CommercialSkipMode
    let commercialJumpSec: Int32
    let strictHttpsCredentials: Bool
    let dohEnabled: Bool
    let dohProvider: DohProvider
    let defaultUserAgent: String
    let allowedCountries: Set<String>
    let countryFilterMode: CountryFilterMode
    let titleOptimizerEnabled: Bool
    let titleOptimizerStripCountryPrefixes: Bool
    let scoreAlertsEnabled: Bool
    let scoreAlertsSpoilerSafe: Bool
    let showUnhealthyFeeds: Bool
    let multiViewSmartScaling: Bool
    let multiViewDecoderCap: Int32
    let multiViewMaxTiles: Int32
    let multiViewSourceSum: Int32
    let vodDownloadsCount: Int
    let jellyfinLiveTvEnabled: Bool
    let parentalIdleRelockMinutes: Int32
    let biometricParentalEnabled: Bool
    let appLanguageTag: String
    let personalizationHealth: PersonalizationHealthState
    let canKeepRecoverableBase: Bool
    let outboxSyncStatus: OutboxSyncStatus
    let heldGuideSourceIds: [String]
    let guideDepthMetrics: GuideDepthMetrics
    let logoDiagnostics: LogoDiagnosticsSummary
    let pendingDispatcharrBookings: [DispatcharrPendingBookingEntity]
    let autoDvrRuleExplanations: [AutoDvrRuleExplanation]

    init(state st: MainUiState) {
        self.activeProfile = st.activeProfile
        self.profilesCount = st.profiles.count
        self.isKidsModeRestricted = st.isKidsModeRestricted
        self.isMutationRestricted = st.isMutationRestricted
        self.isProfileSelectionRequired = st.isProfileSelectionRequired
        self.parent = st.parent
        self.enabledModules = st.enabledModules
        self.sources = st.sources
        self.extraEpgSourcesCount = st.extraEpgSources.count
        self.visibleChannelCount = st.visibleChannelCount
        self.enabledChannelCount = st.enabledChannelCount
        self.activeSingleChannelId = st.singlePlayer.activeChannelId
        self.lastChannelId = st.lastChannelId
        self.plex = st.plex
        self.jellyfinConfigured = st.jellyfin.isConfigured
        self.jellyfinServerName = st.jellyfin.serverName
        self.jellyfinMaxBitrateBps = st.jellyfin.maxStreamingBitrateBps
        self.smbDvr = st.smbDvr
        self.userSyncConfig = st.userSyncConfig
        self.userSyncStatus = st.userSyncStatus
        self.speedTest = st.speedTest
        self.channelDiagnostics30s = st.channelDiagnostics30s
        self.guideHealth = st.guideHealth
        self.isSyncing = st.isSyncing
        self.bgSyncEnabled = st.bgSyncEnabled
        self.syncOnLaunch = st.syncOnLaunch
        self.syncOnMetered = st.syncOnMetered
        self.epgRefreshIntervalHours = st.epgRefreshIntervalHours
        self.startupCatalogCacheEnabled = st.startupCatalogCacheEnabled
        self.startupCacheStats = st.startupCacheStats
        self.themeMode = st.themeMode
        self.themeLightStartMin = st.themeLightStartMin
        self.themeDarkStartMin = st.themeDarkStartMin
        self.useDeviceLocalTimezone = st.useDeviceLocalTimezone
        self.manualTimezoneId = st.manualTimezoneId
        self.use24HourTime = st.use24HourTime
        self.autoResumeLastChannel = st.autoResumeLastChannel
        self.simpleTvMode = st.simpleTvMode
        self.previewInGuide = st.previewInGuide
        self.autoPreviewInGuide = st.autoPreviewInGuide
        self.showCornerClock = st.showCornerClock
        self.showStatsForNerds = st.showStatsForNerds
        self.showFormatBadges = st.showFormatBadges
        self.invertChannelUpDown = st.invertChannelUpDown
        self.bgAudioEnabled = st.bgAudioEnabled
        self.liveBufferProfile = st.liveBufferProfile
        self.liveTimeshiftSec = st.liveTimeshiftSec
        self.videoDecoderMode = st.videoDecoderMode
        self.playbackEnginePreference = st.playbackEnginePreference
        self.audioGainPercent = st.audioGainPercent
        self.audioSyncOffsetMs = st.audioSyncOffsetMs
        self.stereoDownmix = st.stereoDownmix
        self.broadcastLoudnessMode = st.broadcastLoudnessMode
        self.abrPolicy = st.abrPolicy
        self.afrMode = st.afrMode
        self.afrScope = st.afrScope
        self.afrSwitchDelayMs = st.afrSwitchDelayMs
        self.doviProfile7Mode = st.doviProfile7Mode
        self.pgsHdrBrightnessPercent = st.pgsHdrBrightnessPercent
        self.useLibassForAss = st.useLibassForAss
        self.subUseMargins = st.subUseMargins
        self.plexSubtitlePolicy = st.plexSubtitlePolicy
        self.captionStyle = st.captionStyle
        self.preferredVodAudioLang = st.preferredVodAudioLang
        self.preferredVodSubtitleLang = st.preferredVodSubtitleLang
        self.autoPlayNextEpisode = st.autoPlayNextEpisode
        self.hideUnstartedEpisodeSpoilers = st.hideUnstartedEpisodeSpoilers
        self.rewindOnResumeSec = st.rewindOnResumeSec
        self.watchedThresholdPercent = st.watchedThresholdPercent
        self.iptvVodEnabled = st.iptvVodEnabled
        self.introDbEnabled = st.introDbEnabled
        self.jellyfinSkipMode = st.jellyfinSkipMode
        self.tmdbConfigured = st.tmdbConfigured
        self.offlineMaxStorageGb = st.offlineMaxStorageGb
        self.dvrPrePaddingMin = st.dvrPrePaddingMin
        self.dvrPostPaddingMin = st.dvrPostPaddingMin
        self.commercialSkipMode = st.commercialSkipMode
        self.commercialJumpSec = st.commercialJumpSec
        self.strictHttpsCredentials = st.strictHttpsCredentials
        self.dohEnabled = st.dohEnabled
        self.dohProvider = st.dohProvider
        self.defaultUserAgent = st.defaultUserAgent
        self.allowedCountries = st.allowedCountries
        self.countryFilterMode = st.countryFilterMode
        self.titleOptimizerEnabled = st.titleOptimizerEnabled
        self.titleOptimizerStripCountryPrefixes = st.titleOptimizerStripCountryPrefixes
        self.scoreAlertsEnabled = st.scoreAlertsEnabled
        self.scoreAlertsSpoilerSafe = st.scoreAlertsSpoilerSafe
        self.showUnhealthyFeeds = st.showUnhealthyFeeds
        self.multiViewSmartScaling = st.multiViewSmartScaling
        self.multiViewDecoderCap = st.multiViewDecoderCap
        self.multiViewMaxTiles = st.multiViewBudget.maxConcurrentTiles
        self.multiViewSourceSum = st.multiViewBudget.sourceConnectionSum
        self.vodDownloadsCount = st.vodDownloads.count
        self.jellyfinLiveTvEnabled = st.jellyfinLiveTvEnabled
        self.parentalIdleRelockMinutes = st.parentalIdleRelockMinutes
        self.biometricParentalEnabled = st.biometricParentalEnabled
        self.appLanguageTag = st.appLanguageTag
        self.personalizationHealth = st.personalizationHealth
        self.canKeepRecoverableBase = st.personalizationHealth.canKeepRecoverableBase
        self.outboxSyncStatus = st.outboxSyncStatus
        self.heldGuideSourceIds = st.guideHealthBySource
            .filter { $0.value.hasHeldGuideFeed }
            .map(\.key)
            .sorted()
        self.guideDepthMetrics = st.guideHealth.depthMetrics
        self.logoDiagnostics = st.guideHealth.logoDiagnostics
        self.pendingDispatcharrBookings = st.pendingDispatcharrBookings
        self.autoDvrRuleExplanations = st.autoDvrRuleExplanations
    }
}

struct AppleLocalMediaSlice: Equatable {
    let localMedia: LocalMediaUiState
    let activeProfileId: String
    let isMutationRestricted: Bool
    let useDeviceLocalTimezone: Bool
    let manualTimezoneId: String
    let use24HourTime: Bool

    var roots: [LocalMediaRootEntity] { localMedia.roots }
    var editions: [LocalMediaEditionWithDetails] { localMedia.editions }
    var activeScan: LocalMediaScanProgress? { localMedia.activeScan }
    var lastCompletedScan: LocalMediaScanProgress? { localMedia.lastCompletedScan }
    var supportsFolderPicker: Bool { localMedia.supportsFolderPicker }
    var supportsSingleFilePicker: Bool { localMedia.supportsSingleFilePicker }
    var statusMessage: String? { localMedia.statusMessage }
    var errorMessage: String? { localMedia.errorMessage }

    init(state st: MainUiState) {
        self.localMedia = st.localMedia
        self.activeProfileId = st.activeProfile.id
        self.isMutationRestricted = st.isMutationRestricted
        self.useDeviceLocalTimezone = st.useDeviceLocalTimezone
        self.manualTimezoneId = st.manualTimezoneId
        self.use24HourTime = st.use24HourTime
    }
}

struct ApplePlaybackDiagnosticsSlice: Equatable {
    let routeSummary: PlaybackRouteSummary?
    let viewerExplanation: String
    let recoveryEvents: [PlaybackRecoveryEvent]

    init(state: PlaybackDiagnosticsUiState = PlaybackDiagnosticsUiState(routeSummary: nil, viewerExplanation: "", recoveryEvents: [])) {
        self.routeSummary = state.routeSummary
        self.viewerExplanation = state.viewerExplanation
        self.recoveryEvents = state.recoveryEvents
    }
}

// MARK: - Ergonomic KMP Entity Copy Helpers (`A-MOD-2`)

extension EnabledAppModules {
    func updating(
        iptvLive: Bool? = nil,
        sportsHub: Bool? = nil,
        dvrRecordings: Bool? = nil,
        iptvVod: Bool? = nil,
        plex: Bool? = nil,
        jellyfin: Bool? = nil,
        pinPlexRail: Bool? = nil,
        localMedia: Bool? = nil
    ) -> EnabledAppModules {
        EnabledAppModules(
            iptvLive: iptvLive ?? self.iptvLive,
            sportsHub: sportsHub ?? self.sportsHub,
            dvrRecordings: dvrRecordings ?? self.dvrRecordings,
            iptvVod: iptvVod ?? self.iptvVod,
            plex: plex ?? self.plex,
            jellyfin: jellyfin ?? self.jellyfin,
            pinPlexRail: pinPlexRail ?? self.pinPlexRail,
            localMedia: localMedia ?? self.localMedia
        )
    }
}

extension ParentRules {
    func updating(
        enabled: Bool? = nil,
        unlocked: Bool? = nil,
        channels: Set<String>? = nil,
        groups: Set<String>? = nil,
        lockReplays: Bool? = nil,
        blockAdult: Bool? = nil,
        maxRating: String?? = nil
    ) -> ParentRules {
        ParentRules(
            enabled: enabled ?? self.enabled,
            unlocked: unlocked ?? self.unlocked,
            channels: channels ?? self.channels,
            groups: groups ?? self.groups,
            lockReplays: lockReplays ?? self.lockReplays,
            blockAdult: blockAdult ?? self.blockAdult,
            maxRating: maxRating ?? self.maxRating
        )
    }
}

extension CaptionStylePrefs {
    func updating(
        textScalePercent: Int32? = nil,
        textColorArgb: Int32? = nil,
        bgAlphaPercent: Int32? = nil,
        edgeType: Int32? = nil,
        offsetMs: Int64? = nil
    ) -> CaptionStylePrefs {
        CaptionStylePrefs(
            textScalePercent: textScalePercent ?? self.textScalePercent,
            textColorArgb: textColorArgb ?? self.textColorArgb,
            bgAlphaPercent: bgAlphaPercent ?? self.bgAlphaPercent,
            edgeType: edgeType ?? self.edgeType,
            offsetMs: offsetMs ?? self.offsetMs
        )
    }
}
