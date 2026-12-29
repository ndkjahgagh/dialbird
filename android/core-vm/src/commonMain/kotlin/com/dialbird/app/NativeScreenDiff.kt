package com.dialbird.app

/**
 * Compare immutable snapshots before crossing the native bridge. Unchanged lists are normally
 * shared, and equality still observes edits that leave a collection's size unchanged.
 * Keep the selectors aligned with the fields read by each SwiftUI screen.
 */
internal object NativeScreenDiff {
    private fun accessChanged(old: MainUiState, new: MainUiState): Boolean =
        old.activeProfile != new.activeProfile ||
            old.parent != new.parent ||
            old.isProfileSelectionRequired != new.isProfileSelectionRequired ||
            old.isKidsModeRestricted != new.isKidsModeRestricted ||
            old.isMutationRestricted != new.isMutationRestricted ||
            old.appLanguageTag != new.appLanguageTag

    fun profilePicker(old: MainUiState, new: MainUiState): Boolean =
        accessChanged(old, new) ||
            old.profiles != new.profiles ||
            old.buckets != new.buckets ||
            old.availableCustomGroups != new.availableCustomGroups

    fun onboarding(old: MainUiState, new: MainUiState): Boolean =
        accessChanged(old, new) ||
            old.enabledModules != new.enabledModules ||
            old.showProfilePicker != new.showProfilePicker ||
            old.singlePlayer.isSinglePlayerOpen != new.singlePlayer.isSinglePlayerOpen ||
            old.multiView.tileChannels.isEmpty() != new.multiView.tileChannels.isEmpty() ||
            old.onboardingCanDismiss != new.onboardingCanDismiss ||
            old.modulesConfigured != new.modulesConfigured ||
            old.onboardingInitialStepKind != new.onboardingInitialStepKind ||
            old.onboardingInitialStep != new.onboardingInitialStep ||
            old.jellyfin != new.jellyfin ||
            old.plex != new.plex ||
            old.countryFilterMode != new.countryFilterMode ||
            old.allowedCountries != new.allowedCountries ||
            old.availableRegions != new.availableRegions ||
            old.selectedRegions != new.selectedRegions ||
            old.sources != new.sources ||
            old.visibleChannelCount != new.visibleChannelCount

    fun sports(old: MainUiState, new: MainUiState): Boolean =
        accessChanged(old, new) ||
            old.enabledModules != new.enabledModules ||
            old.activeSportsTab != new.activeSportsTab ||
            old.scoreAlertsSpoilerSafe != new.scoreAlertsSpoilerSafe ||
            old.games != new.games ||
            old.availableLeagues != new.availableLeagues ||
            old.selectedLeague != new.selectedLeague ||
            old.useDeviceLocalTimezone != new.useDeviceLocalTimezone ||
            old.manualTimezoneId != new.manualTimezoneId ||
            old.reminders != new.reminders ||
            old.use24HourTime != new.use24HourTime ||
            old.myTeams != new.myTeams ||
            old.myTeamEntities != new.myTeamEntities ||
            old.sportsReplays != new.sportsReplays ||
            old.sports != new.sports ||
            old.providerEvents != new.providerEvents

    fun multiView(old: MainUiState, new: MainUiState): Boolean =
        accessChanged(old, new) ||
            old.enabledModules != new.enabledModules ||
            old.multiView != new.multiView ||
            old.multiViewBudget != new.multiViewBudget ||
            old.multiViewSmartScaling != new.multiViewSmartScaling ||
            old.catalogRevision != new.catalogRevision ||
            old.showUnhealthyFeeds != new.showUnhealthyFeeds ||
            old.unhealthyChannelIds != new.unhealthyChannelIds ||
            old.games != new.games ||
            old.scoreAlertsSpoilerSafe != new.scoreAlertsSpoilerSafe ||
            old.multiViewPresets != new.multiViewPresets ||
            old.titleOptimizerEnabled != new.titleOptimizerEnabled ||
            old.titleOptimizerStripCountryPrefixes != new.titleOptimizerStripCountryPrefixes ||
            old.titleOptimizerWords != new.titleOptimizerWords ||
            old.channelPrefs != new.channelPrefs ||
            old.visibleChannels != new.visibleChannels
}
