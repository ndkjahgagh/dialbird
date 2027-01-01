package com.dialbird.app

/**
 * Compare immutable snapshots before crossing the native bridge. Unchanged lists are normally
 * shared, and equality still observes edits that leave a collection's size unchanged.
 * Keep the selectors aligned with the fields read by each SwiftUI screen.
 */
internal object NativeScreenDiff {
    internal fun accessChanged(old: MainUiState, new: MainUiState): Boolean =
        old.activeProfile != new.activeProfile ||
            old.parent != new.parent ||
            old.isProfileSelectionRequired != new.isProfileSelectionRequired ||
            old.isKidsModeRestricted != new.isKidsModeRestricted ||
            old.isMutationRestricted != new.isMutationRestricted ||
            old.appLanguageTag != new.appLanguageTag

    fun profilePicker(
        old: MainUiState,
        new: MainUiState,
        accessChanged: Boolean = accessChanged(old, new),
        bucketsChanged: Boolean = old.buckets != new.buckets,
    ): Boolean =
        accessChanged ||
            old.profiles != new.profiles ||
            bucketsChanged ||
            old.availableCustomGroups != new.availableCustomGroups

    fun onboarding(
        old: MainUiState,
        new: MainUiState,
        accessChanged: Boolean = accessChanged(old, new),
        modulesChanged: Boolean = old.enabledModules != new.enabledModules,
        isSinglePlayerOpenChanged: Boolean = old.singlePlayer.isSinglePlayerOpen != new.singlePlayer.isSinglePlayerOpen,
        jellyfinChanged: Boolean = old.jellyfin != new.jellyfin,
        plexChanged: Boolean = old.plex != new.plex,
        countryFilterChanged: Boolean =
            old.countryFilterMode != new.countryFilterMode || old.allowedCountries != new.allowedCountries,
        sourcesChanged: Boolean = old.sources != new.sources,
        visibleChannelCountChanged: Boolean = old.visibleChannelCount != new.visibleChannelCount,
    ): Boolean =
        accessChanged ||
            modulesChanged ||
            old.showProfilePicker != new.showProfilePicker ||
            isSinglePlayerOpenChanged ||
            old.multiView.tileChannels.isEmpty() != new.multiView.tileChannels.isEmpty() ||
            old.onboardingCanDismiss != new.onboardingCanDismiss ||
            old.modulesConfigured != new.modulesConfigured ||
            old.onboardingInitialStepKind != new.onboardingInitialStepKind ||
            old.onboardingInitialStep != new.onboardingInitialStep ||
            jellyfinChanged ||
            plexChanged ||
            countryFilterChanged ||
            old.availableRegions != new.availableRegions ||
            old.selectedRegions != new.selectedRegions ||
            sourcesChanged ||
            visibleChannelCountChanged

    fun sports(
        old: MainUiState,
        new: MainUiState,
        accessChanged: Boolean = accessChanged(old, new),
        modulesChanged: Boolean = old.enabledModules != new.enabledModules,
        spoilerSafeChanged: Boolean = old.scoreAlertsSpoilerSafe != new.scoreAlertsSpoilerSafe,
        gamesChanged: Boolean = old.games != new.games,
        timePrefsChanged: Boolean =
            old.useDeviceLocalTimezone != new.useDeviceLocalTimezone ||
                old.manualTimezoneId != new.manualTimezoneId ||
                old.use24HourTime != new.use24HourTime,
        remindersChanged: Boolean = old.reminders != new.reminders,
    ): Boolean =
        accessChanged ||
            modulesChanged ||
            old.activeSportsTab != new.activeSportsTab ||
            spoilerSafeChanged ||
            gamesChanged ||
            old.availableLeagues != new.availableLeagues ||
            old.selectedLeague != new.selectedLeague ||
            timePrefsChanged ||
            remindersChanged ||
            old.myTeams != new.myTeams ||
            old.myTeamEntities != new.myTeamEntities ||
            old.sportsReplays != new.sportsReplays ||
            old.sports != new.sports ||
            old.providerEvents != new.providerEvents

    fun multiView(
        old: MainUiState,
        new: MainUiState,
        accessChanged: Boolean = accessChanged(old, new),
        modulesChanged: Boolean = old.enabledModules != new.enabledModules,
        multiViewBudgetChanged: Boolean = old.multiViewBudget != new.multiViewBudget,
        multiViewSmartScalingChanged: Boolean = old.multiViewSmartScaling != new.multiViewSmartScaling,
        catalogRevisionChanged: Boolean = old.catalogRevision != new.catalogRevision,
        unhealthyChanged: Boolean =
            old.showUnhealthyFeeds != new.showUnhealthyFeeds || old.unhealthyChannelIds != new.unhealthyChannelIds,
        gamesChanged: Boolean = old.games != new.games,
        spoilerSafeChanged: Boolean = old.scoreAlertsSpoilerSafe != new.scoreAlertsSpoilerSafe,
        titleOptimizerChanged: Boolean =
            old.titleOptimizerEnabled != new.titleOptimizerEnabled ||
                old.titleOptimizerStripCountryPrefixes != new.titleOptimizerStripCountryPrefixes,
        visibleChannelsChanged: () -> Boolean = { old.visibleChannels != new.visibleChannels },
    ): Boolean =
        accessChanged ||
            modulesChanged ||
            old.multiView != new.multiView ||
            multiViewBudgetChanged ||
            multiViewSmartScalingChanged ||
            catalogRevisionChanged ||
            unhealthyChanged ||
            gamesChanged ||
            spoilerSafeChanged ||
            old.multiViewPresets != new.multiViewPresets ||
            titleOptimizerChanged ||
            old.titleOptimizerWords != new.titleOptimizerWords ||
            old.channelPrefs != new.channelPrefs ||
            visibleChannelsChanged()
}
