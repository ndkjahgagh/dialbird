package com.dialbird.app.apple

import com.dialbird.app.MainUiState
import com.dialbird.app.NativeScreenDiff

/** One bridge call for screen invalidations. Neither state is retained. */
class AppleScreenChanges(previous: MainUiState, current: MainUiState) {
    val profilePicker: Boolean = NativeScreenDiff.profilePicker(previous, current)
    val onboarding: Boolean = NativeScreenDiff.onboarding(previous, current)
    val sports: Boolean = NativeScreenDiff.sports(previous, current)
    val multiView: Boolean = NativeScreenDiff.multiView(previous, current)

    val recordings: Boolean =
        previous.activeProfile != current.activeProfile ||
        previous.parent != current.parent ||
        previous.isProfileSelectionRequired != current.isProfileSelectionRequired ||
        previous.isMutationRestricted != current.isMutationRestricted ||
        previous.enabledModules != current.enabledModules ||
        previous.catalogRevision != current.catalogRevision ||
        previous.useDeviceLocalTimezone != current.useDeviceLocalTimezone ||
        previous.manualTimezoneId != current.manualTimezoneId ||
        previous.use24HourTime != current.use24HourTime ||
        previous.dispatcharrRecordings != current.dispatcharrRecordings ||
        previous.sources != current.sources ||
        previous.recordings != current.recordings ||
        previous.autoDvrRules != current.autoDvrRules ||
        previous.dvrPrePaddingMin != current.dvrPrePaddingMin ||
        previous.dvrPostPaddingMin != current.dvrPostPaddingMin ||
        previous.pendingOpenRecordingId != current.pendingOpenRecordingId ||
        previous.pendingForceRemoveRecording != current.pendingForceRemoveRecording ||
        previous.smbDvr != current.smbDvr ||
        previous.isSyncingNasLibrary != current.isSyncingNasLibrary ||
        previous.isSyncingDispatcharrDvr != current.isSyncingDispatcharrDvr ||
        previous.dispatcharrDvrPrivilegesBySource != current.dispatcharrDvrPrivilegesBySource

    val homePlex: Boolean =
        previous.plex.homeSessionLocked != current.plex.homeSessionLocked ||
        previous.plex.isConfigured != current.plex.isConfigured ||
        previous.plex.serverName != current.plex.serverName ||
        previous.plex.sessionRevision != current.plex.sessionRevision ||
        previous.plex.activeBaseUrl != current.plex.activeBaseUrl ||
        previous.plex.serverMachineId != current.plex.serverMachineId ||
        previous.plex.activeHomeUserUuid != current.plex.activeHomeUserUuid ||
        previous.plex.isLoadingHome != current.plex.isLoadingHome ||
        previous.plex.hubs != current.plex.hubs ||
        previous.plex.detailItem != current.plex.detailItem ||
        previous.hideUnstartedEpisodeSpoilers != current.hideUnstartedEpisodeSpoilers

    val sourceSettings: Boolean =
        previous.countryFilterMode != current.countryFilterMode ||
        previous.countryFilterIncludeUntagged != current.countryFilterIncludeUntagged ||
        previous.allowedCountries != current.allowedCountries ||
        previous.sources != current.sources ||
        previous.guideHealthBySource != current.guideHealthBySource ||
        previous.isMutationRestricted != current.isMutationRestricted ||
        previous.useDeviceLocalTimezone != current.useDeviceLocalTimezone ||
        previous.manualTimezoneId != current.manualTimezoneId ||
        previous.isSyncing != current.isSyncing ||
        previous.activeProfile != current.activeProfile
}
