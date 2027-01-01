package com.dialbird.app.apple

import com.dialbird.app.MainUiState
import com.dialbird.app.NativeScreenDiff

/** One bridge call for screen invalidations. Neither state is retained. */
class AppleScreenChanges(previous: MainUiState, current: MainUiState) {
    val profilePicker: Boolean
    val onboarding: Boolean
    val sports: Boolean
    val multiView: Boolean
    val recordings: Boolean
    val homePlex: Boolean
    val sourceSettings: Boolean
    val sideGuide: Boolean
    val shelfSports: Boolean
    // Mirror the inputs in AppModelSlices.swift before Kotlin collections cross the Swift bridge.
    // Compare counts where only a count is displayed, and the source list for lazy VOD projections.
    val catalogProjection: Boolean
    val syncProjection: Boolean
    val plexProjection: Boolean
    val jellyfinProjection: Boolean
    val settingsProjection: Boolean
    val localMediaProjection: Boolean

    init {
        val profileChanged = previous.activeProfile != current.activeProfile
        val parentChanged = previous.parent != current.parent
        val profileSelectionChanged = previous.isProfileSelectionRequired != current.isProfileSelectionRequired
        val kidsModeChanged = previous.isKidsModeRestricted != current.isKidsModeRestricted
        val mutationRestrictedChanged = previous.isMutationRestricted != current.isMutationRestricted
        val appLanguageChanged = previous.appLanguageTag != current.appLanguageTag
        val accessChanged = profileChanged || parentChanged || profileSelectionChanged ||
            kidsModeChanged || mutationRestrictedChanged || appLanguageChanged

        val modulesChanged = previous.enabledModules != current.enabledModules
        val sourcesChanged = previous.sources != current.sources
        val catalogRevisionChanged = previous.catalogRevision != current.catalogRevision
        val visibleChannelCountChanged = previous.visibleChannelCount != current.visibleChannelCount
        val enabledChannelCountChanged = previous.enabledChannelCount != current.enabledChannelCount
        val activeChannelIdChanged = previous.singlePlayer.activeChannelId != current.singlePlayer.activeChannelId
        val isSinglePlayerOpenChanged = previous.singlePlayer.isSinglePlayerOpen != current.singlePlayer.isSinglePlayerOpen
        val isSyncingChanged = previous.isSyncing != current.isSyncing
        val guideHealthChanged = previous.guideHealth != current.guideHealth
        val guideHealthBySourceChanged = previous.guideHealthBySource != current.guideHealthBySource
        val timezoneChanged = previous.useDeviceLocalTimezone != current.useDeviceLocalTimezone ||
            previous.manualTimezoneId != current.manualTimezoneId
        val timePrefsChanged = timezoneChanged || previous.use24HourTime != current.use24HourTime
        val gamesChanged = previous.games != current.games
        val spoilerSafeChanged = previous.scoreAlertsSpoilerSafe != current.scoreAlertsSpoilerSafe
        val showUnhealthyFeedsChanged = previous.showUnhealthyFeeds != current.showUnhealthyFeeds
        val unhealthyChanged = showUnhealthyFeedsChanged || previous.unhealthyChannelIds != current.unhealthyChannelIds
        val bucketsChanged = previous.buckets != current.buckets
        val remindersChanged = previous.reminders != current.reminders
        val plexChanged = previous.plex != current.plex
        val jellyfinChanged = previous.jellyfin != current.jellyfin
        val smbDvrChanged = previous.smbDvr != current.smbDvr
        val recordingsChanged = previous.recordings != current.recordings
        val vodDownloadsChanged = previous.vodDownloads != current.vodDownloads
        val vodWatchlistChanged = previous.vodWatchlist != current.vodWatchlist
        val hideSpoilersChanged = previous.hideUnstartedEpisodeSpoilers != current.hideUnstartedEpisodeSpoilers
        val watchedThresholdChanged = previous.watchedThresholdPercent != current.watchedThresholdPercent
        val iptvVodEnabledChanged = previous.iptvVodEnabled != current.iptvVodEnabled
        val tmdbConfiguredChanged = previous.tmdbConfigured != current.tmdbConfigured
        val simpleTvModeChanged = previous.simpleTvMode != current.simpleTvMode
        val previewPrefsChanged = previous.autoPreviewInGuide != current.autoPreviewInGuide ||
            previous.previewInGuide != current.previewInGuide
        val dvrPaddingChanged = previous.dvrPrePaddingMin != current.dvrPrePaddingMin ||
            previous.dvrPostPaddingMin != current.dvrPostPaddingMin
        val countryFilterChanged = previous.countryFilterMode != current.countryFilterMode ||
            previous.allowedCountries != current.allowedCountries
        val titleOptimizerChanged = previous.titleOptimizerEnabled != current.titleOptimizerEnabled ||
            previous.titleOptimizerStripCountryPrefixes != current.titleOptimizerStripCountryPrefixes
        val multiViewBudgetChanged = previous.multiViewBudget != current.multiViewBudget
        val multiViewSmartScalingChanged = previous.multiViewSmartScaling != current.multiViewSmartScaling
        val extraEpgSourcesChanged = previous.extraEpgSources != current.extraEpgSources
        val pendingDispatcharrBookingsChanged = previous.pendingDispatcharrBookings != current.pendingDispatcharrBookings
        val autoDvrRuleExplanationsChanged = previous.autoDvrRuleExplanations != current.autoDvrRuleExplanations

        var visibleChannelsDiff: Boolean? = null
        fun visibleChannelsChanged(): Boolean =
            visibleChannelsDiff ?: (previous.visibleChannels != current.visibleChannels).also { visibleChannelsDiff = it }

        val syncCommonChanged = isSyncingChanged || sourcesChanged || guideHealthChanged ||
            previous.bgSyncEnabled != current.bgSyncEnabled ||
            previous.syncOnLaunch != current.syncOnLaunch ||
            previous.epgRefreshIntervalHours != current.epgRefreshIntervalHours

        val vodSharedChanged = modulesChanged || vodDownloadsChanged || vodWatchlistChanged ||
            hideSpoilersChanged || watchedThresholdChanged || mutationRestrictedChanged ||
            parentChanged || profileChanged

        profilePicker = NativeScreenDiff.profilePicker(previous, current, accessChanged, bucketsChanged)
        onboarding = NativeScreenDiff.onboarding(
            previous, current, accessChanged, modulesChanged, isSinglePlayerOpenChanged,
            jellyfinChanged, plexChanged, countryFilterChanged, sourcesChanged, visibleChannelCountChanged,
        )
        sports = NativeScreenDiff.sports(
            previous, current, accessChanged, modulesChanged, spoilerSafeChanged,
            gamesChanged, timePrefsChanged, remindersChanged,
        )
        multiView = NativeScreenDiff.multiView(
            previous, current, accessChanged, modulesChanged, multiViewBudgetChanged, multiViewSmartScalingChanged,
            catalogRevisionChanged, unhealthyChanged, gamesChanged, spoilerSafeChanged,
            titleOptimizerChanged, ::visibleChannelsChanged,
        )

        recordings = profileChanged || parentChanged || profileSelectionChanged || mutationRestrictedChanged ||
            modulesChanged || catalogRevisionChanged || timePrefsChanged || sourcesChanged ||
            recordingsChanged || dvrPaddingChanged || smbDvrChanged ||
            pendingDispatcharrBookingsChanged || autoDvrRuleExplanationsChanged ||
            previous.dispatcharrRecordings != current.dispatcharrRecordings ||
            previous.autoDvrRules != current.autoDvrRules ||
            previous.pendingOpenRecordingId != current.pendingOpenRecordingId ||
            previous.pendingForceRemoveRecording != current.pendingForceRemoveRecording ||
            previous.isSyncingNasLibrary != current.isSyncingNasLibrary ||
            previous.isSyncingDispatcharrDvr != current.isSyncingDispatcharrDvr ||
            previous.dispatcharrDvrPrivilegesBySource != current.dispatcharrDvrPrivilegesBySource

        homePlex = hideSpoilersChanged || (plexChanged && (
            previous.plex.homeSessionLocked != current.plex.homeSessionLocked ||
                previous.plex.isConfigured != current.plex.isConfigured ||
                previous.plex.serverName != current.plex.serverName ||
                previous.plex.sessionRevision != current.plex.sessionRevision ||
                previous.plex.activeBaseUrl != current.plex.activeBaseUrl ||
                previous.plex.serverMachineId != current.plex.serverMachineId ||
                previous.plex.activeHomeUserUuid != current.plex.activeHomeUserUuid ||
                previous.plex.isLoadingHome != current.plex.isLoadingHome ||
                previous.plex.hubs != current.plex.hubs ||
                previous.plex.detailItem != current.plex.detailItem
            ))

        sourceSettings = countryFilterChanged || sourcesChanged || guideHealthChanged || guideHealthBySourceChanged ||
            mutationRestrictedChanged || timezoneChanged || isSyncingChanged || profileChanged ||
            previous.countryFilterIncludeUntagged != current.countryFilterIncludeUntagged

        sideGuide = catalogRevisionChanged || (profileChanged && previous.activeProfile.id != current.activeProfile.id) ||
            activeChannelIdChanged || unhealthyChanged || visibleChannelsChanged()

        shelfSports = previous.lastScoresRefreshEpochSec != current.lastScoresRefreshEpochSec ||
            gamesChanged || modulesChanged || profileChanged || parentChanged || spoilerSafeChanged || appLanguageChanged

        catalogProjection = catalogRevisionChanged || visibleChannelCountChanged || enabledChannelCountChanged ||
            bucketsChanged || previewPrefsChanged || simpleTvModeChanged || profileChanged ||
            mutationRestrictedChanged || parentChanged || guideHealthChanged || activeChannelIdChanged ||
            isSinglePlayerOpenChanged || modulesChanged || timePrefsChanged || vodWatchlistChanged ||
            gamesChanged || unhealthyChanged || spoilerSafeChanged || isSyncingChanged || remindersChanged ||
            sourcesChanged || vodDownloadsChanged || guideHealthBySourceChanged ||
            (recordingsChanged && previous.recordings.size != current.recordings.size) ||
            previous.hasLoadedCatalog != current.hasLoadedCatalog ||
            previous.activeSection != current.activeSection ||
            previous.favoriteChannelIds != current.favoriteChannelIds ||
            previous.favoriteOrderIds != current.favoriteOrderIds ||
            previous.recentChannelIds != current.recentChannelIds ||
            previous.selectedBucket != current.selectedBucket ||
            previous.tvGuideGridMode != current.tvGuideGridMode ||
            previous.tvGuideFavoritesOnly != current.tvGuideFavoritesOnly ||
            previous.tvGuideReplaysOnly != current.tvGuideReplaysOnly ||
            previous.directorySearchQuery != current.directorySearchQuery ||
            previous.ftsSearchChannelIds != current.ftsSearchChannelIds ||
            previous.guidePreviewChannelId != current.guidePreviewChannelId ||
            previous.upcomingFollowedMatches != current.upcomingFollowedMatches ||
            previous.cast.isConnectingOrConnected != current.cast.isConnectingOrConnected ||
            previous.channelGrouping != current.channelGrouping ||
            previous.unifiedContinueWatching != current.unifiedContinueWatching ||
            previous.continueWatching != current.continueWatching ||
            previous.hiddenGroups != current.hiddenGroups ||
            previous.followedProgrammes != current.followedProgrammes ||
            previous.pendingDirectoryFocusRestore != current.pendingDirectoryFocusRestore ||
            previous.returnToDirectoryFocusSeq != current.returnToDirectoryFocusSeq ||
            previous.lastReturnedChannelId != current.lastReturnedChannelId ||
            previous.lastReturnedProgramStartSec != current.lastReturnedProgramStartSec ||
            previous.unifiedWorkCopyGroups != current.unifiedWorkCopyGroups

        syncProjection = syncCommonChanged || extraEpgSourcesChanged

        plexProjection = vodSharedChanged || plexChanged

        jellyfinProjection = vodSharedChanged || jellyfinChanged || sourcesChanged ||
            iptvVodEnabledChanged || tmdbConfiguredChanged ||
            previous.iptvVod != current.iptvVod ||
            previous.selectedOnDemandSourceKey != current.selectedOnDemandSourceKey ||
            previous.personFilterQuery != current.personFilterQuery ||
            previous.tmdbMetadataByKey != current.tmdbMetadataByKey

        settingsProjection = accessChanged || modulesChanged || syncCommonChanged ||
            visibleChannelCountChanged || enabledChannelCountChanged || activeChannelIdChanged ||
            plexChanged || jellyfinChanged || smbDvrChanged || timePrefsChanged ||
            simpleTvModeChanged || previewPrefsChanged || hideSpoilersChanged || watchedThresholdChanged ||
            iptvVodEnabledChanged || tmdbConfiguredChanged || dvrPaddingChanged ||
            countryFilterChanged || titleOptimizerChanged || spoilerSafeChanged || showUnhealthyFeedsChanged ||
            multiViewSmartScalingChanged || multiViewBudgetChanged || guideHealthBySourceChanged ||
            pendingDispatcharrBookingsChanged || autoDvrRuleExplanationsChanged ||
            (extraEpgSourcesChanged && previous.extraEpgSources.size != current.extraEpgSources.size) ||
            (vodDownloadsChanged && previous.vodDownloads.size != current.vodDownloads.size) ||
            previous.lastChannelId != current.lastChannelId ||
            previous.userSyncConfig != current.userSyncConfig ||
            previous.userSyncStatus != current.userSyncStatus ||
            previous.speedTest != current.speedTest ||
            previous.channelDiagnostics30s != current.channelDiagnostics30s ||
            previous.themeMode != current.themeMode ||
            previous.themeLightStartMin != current.themeLightStartMin ||
            previous.themeDarkStartMin != current.themeDarkStartMin ||
            previous.autoResumeLastChannel != current.autoResumeLastChannel ||
            previous.showCornerClock != current.showCornerClock ||
            previous.showStatsForNerds != current.showStatsForNerds ||
            previous.showFormatBadges != current.showFormatBadges ||
            previous.invertChannelUpDown != current.invertChannelUpDown ||
            previous.bgAudioEnabled != current.bgAudioEnabled ||
            previous.liveBufferProfile != current.liveBufferProfile ||
            previous.liveTimeshiftSec != current.liveTimeshiftSec ||
            previous.videoDecoderMode != current.videoDecoderMode ||
            previous.playbackEnginePreference != current.playbackEnginePreference ||
            previous.audioGainPercent != current.audioGainPercent ||
            previous.audioSyncOffsetMs != current.audioSyncOffsetMs ||
            previous.stereoDownmix != current.stereoDownmix ||
            previous.broadcastLoudnessMode != current.broadcastLoudnessMode ||
            previous.abrPolicy != current.abrPolicy ||
            previous.afrMode != current.afrMode ||
            previous.afrScope != current.afrScope ||
            previous.afrSwitchDelayMs != current.afrSwitchDelayMs ||
            previous.doviProfile7Mode != current.doviProfile7Mode ||
            previous.pgsHdrBrightnessPercent != current.pgsHdrBrightnessPercent ||
            previous.useLibassForAss != current.useLibassForAss ||
            previous.subUseMargins != current.subUseMargins ||
            previous.plexSubtitlePolicy != current.plexSubtitlePolicy ||
            previous.captionStyle != current.captionStyle ||
            previous.preferredVodAudioLang != current.preferredVodAudioLang ||
            previous.preferredVodSubtitleLang != current.preferredVodSubtitleLang ||
            previous.autoPlayNextEpisode != current.autoPlayNextEpisode ||
            previous.rewindOnResumeSec != current.rewindOnResumeSec ||
            previous.introDbEnabled != current.introDbEnabled ||
            previous.jellyfinSkipMode != current.jellyfinSkipMode ||
            previous.offlineMaxStorageGb != current.offlineMaxStorageGb ||
            previous.commercialSkipMode != current.commercialSkipMode ||
            previous.commercialJumpSec != current.commercialJumpSec ||
            previous.strictHttpsCredentials != current.strictHttpsCredentials ||
            previous.dohEnabled != current.dohEnabled ||
            previous.dohProvider != current.dohProvider ||
            previous.defaultUserAgent != current.defaultUserAgent ||
            previous.scoreAlertsEnabled != current.scoreAlertsEnabled ||
            previous.multiViewDecoderCap != current.multiViewDecoderCap ||
            previous.parentalIdleRelockMinutes != current.parentalIdleRelockMinutes ||
            previous.personalizationHealth != current.personalizationHealth ||
            previous.outboxSyncStatus != current.outboxSyncStatus

        localMediaProjection = previous.localMedia != current.localMedia ||
            profileChanged || mutationRestrictedChanged || timePrefsChanged
    }
}
