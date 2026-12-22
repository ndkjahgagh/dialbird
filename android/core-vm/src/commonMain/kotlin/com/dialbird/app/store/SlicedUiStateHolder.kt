package com.dialbird.app.store

import com.dialbird.app.CatalogUiState
import com.dialbird.app.DiagnosticsUiState
import com.dialbird.app.EpgUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.PlaybackUiState
import com.dialbird.app.SecurityProfileUiState
import com.dialbird.app.SettingsUiState
import com.dialbird.app.VodHubUiState
import com.dialbird.app.toCatalogUiState
import com.dialbird.app.toDiagnosticsUiState
import com.dialbird.app.toEpgUiState
import com.dialbird.app.toPlaybackUiState
import com.dialbird.app.toSecurityProfileUiState
import com.dialbird.app.toSettingsUiState
import com.dialbird.app.toVodHubUiState
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns the canonical [MainUiState] `MutableStateFlow` and maintains 7 focused domain `StateFlow`
 * slices (`P2-02`) without extra coroutines or redundant allocations on high-frequency updates.
 */
internal class SlicedUiStateHolder(initial: MainUiState) {
    private val updateLock = SynchronizedObject()
    private val _uiState = MutableStateFlow(initial)
    val raw: MutableStateFlow<MainUiState> get() = _uiState
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var _catalogState: MutableStateFlow<CatalogUiState>? = null
    val catalogState: StateFlow<CatalogUiState>
        get() = synchronized(updateLock) {
            (_catalogState ?: MutableStateFlow(value.toCatalogUiState()).also { _catalogState = it }).asStateFlow()
        }

    private var _playbackState: MutableStateFlow<PlaybackUiState>? = null
    val playbackState: StateFlow<PlaybackUiState>
        get() = synchronized(updateLock) {
            (_playbackState ?: MutableStateFlow(value.toPlaybackUiState()).also { _playbackState = it }).asStateFlow()
        }

    private var _epgState: MutableStateFlow<EpgUiState>? = null
    val epgState: StateFlow<EpgUiState>
        get() = synchronized(updateLock) {
            (_epgState ?: MutableStateFlow(value.toEpgUiState()).also { _epgState = it }).asStateFlow()
        }

    private var _vodHubState: MutableStateFlow<VodHubUiState>? = null
    val vodHubState: StateFlow<VodHubUiState>
        get() = synchronized(updateLock) {
            (_vodHubState ?: MutableStateFlow(value.toVodHubUiState()).also { _vodHubState = it }).asStateFlow()
        }

    private var _securityProfileState: MutableStateFlow<SecurityProfileUiState>? = null
    val securityProfileState: StateFlow<SecurityProfileUiState>
        get() = synchronized(updateLock) {
            (_securityProfileState ?: MutableStateFlow(value.toSecurityProfileUiState()).also { _securityProfileState = it }).asStateFlow()
        }

    private var _settingsState: MutableStateFlow<SettingsUiState>? = null
    val settingsState: StateFlow<SettingsUiState>
        get() = synchronized(updateLock) {
            (_settingsState ?: MutableStateFlow(value.toSettingsUiState()).also { _settingsState = it }).asStateFlow()
        }

    private var _diagnosticsState: MutableStateFlow<DiagnosticsUiState>? = null
    val diagnosticsState: StateFlow<DiagnosticsUiState>
        get() = synchronized(updateLock) {
            (_diagnosticsState ?: MutableStateFlow(value.toDiagnosticsUiState()).also { _diagnosticsState = it }).asStateFlow()
        }

    var value: MainUiState
        get() = _uiState.value
        set(next) {
            synchronized(updateLock) {
                val prev = _uiState.value
                if (prev == next) return
                next.inheritCatalogCaches(prev)
                _uiState.value = next
                publishChangedSlices(prev, next)
            }
        }

    fun update(transform: (MainUiState) -> MainUiState) {
        synchronized(updateLock) {
            val prev = _uiState.value
            val next = transform(prev)
            if (prev === next || prev == next) return
            next.inheritCatalogCaches(prev)
            _uiState.value = next
            publishChangedSlices(prev, next)
        }
    }

    fun updateAndGet(transform: (MainUiState) -> MainUiState): MainUiState =
        synchronized(updateLock) {
            val prev = _uiState.value
            val next = transform(prev)
            if (prev !== next && prev != next) {
                next.inheritCatalogCaches(prev)
                _uiState.value = next
                publishChangedSlices(prev, next)
            }
            _uiState.value
        }

    private fun publishChangedSlices(prev: MainUiState, next: MainUiState) {
        if (_catalogState != null && catalogChanged(prev, next)) {
            _catalogState?.value = next.toCatalogUiState()
        }
        if (_playbackState != null && playbackChanged(prev, next)) {
            _playbackState?.value = next.toPlaybackUiState()
        }
        if (_epgState != null && epgChanged(prev, next)) {
            _epgState?.value = next.toEpgUiState()
        }
        if (_vodHubState != null && vodHubChanged(prev, next)) {
            _vodHubState?.value = next.toVodHubUiState()
        }
        if (_securityProfileState != null && securityProfileChanged(prev, next)) {
            _securityProfileState?.value = next.toSecurityProfileUiState()
        }
        if (_settingsState != null && settingsChanged(prev, next)) {
            _settingsState?.value = next.toSettingsUiState()
        }
        if (_diagnosticsState != null && diagnosticsChanged(prev, next)) {
            _diagnosticsState?.value = next.toDiagnosticsUiState()
        }
    }

    private fun catalogChanged(a: MainUiState, b: MainUiState): Boolean =
        a.sources !== b.sources ||
            a.visibleChannels !== b.visibleChannels ||
            a.catalogRevision != b.catalogRevision ||
            a.allEnabledChannels !== b.allEnabledChannels ||
            a.buckets !== b.buckets ||
            a.selectedBucket != b.selectedBucket ||
            a.groupPrefs !== b.groupPrefs ||
            a.hiddenGroups !== b.hiddenGroups ||
            a.channelPrefs !== b.channelPrefs ||
            a.channelGrouping != b.channelGrouping ||
            a.favoriteChannelIds !== b.favoriteChannelIds ||
            a.favoriteOrderIds !== b.favoriteOrderIds ||
            a.recentChannelIds !== b.recentChannelIds ||
            a.availableCustomGroups !== b.availableCustomGroups ||
            a.hasLoadedCatalog != b.hasLoadedCatalog ||
            a.isSyncing != b.isSyncing ||
            a.unhealthyChannelIds !== b.unhealthyChannelIds ||
            a.showUnhealthyFeeds != b.showUnhealthyFeeds ||
            a.verifiedStreamStats !== b.verifiedStreamStats

    private fun playbackChanged(a: MainUiState, b: MainUiState): Boolean =
        a.singlePlayer !== b.singlePlayer ||
            a.multiView !== b.multiView ||
            a.multiViewBudget !== b.multiViewBudget ||
            a.canReturnToMultiView != b.canReturnToMultiView ||
            a.cast !== b.cast ||
            a.showCastCredentialWarning != b.showCastCredentialWarning ||
            a.isInPictureInPictureMode != b.isInPictureInPictureMode ||
            a.supportsHandheldPip != b.supportsHandheldPip ||
            a.supportsTvPip != b.supportsTvPip ||
            a.playerEngineUnavailable != b.playerEngineUnavailable ||
            a.audioGainPercent != b.audioGainPercent ||
            a.playbackEnginePreference != b.playbackEnginePreference ||
            a.showStatsForNerds != b.showStatsForNerds ||
            a.showFormatBadges != b.showFormatBadges

    private fun epgChanged(a: MainUiState, b: MainUiState): Boolean =
        a.epgByChannelId !== b.epgByChannelId ||
            a.epgRevision != b.epgRevision ||
            a.epgSummaryEpochSec != b.epgSummaryEpochSec ||
            a.replayWindowProgramsByChannelId !== b.replayWindowProgramsByChannelId ||
            a.liveNowSearchResults !== b.liveNowSearchResults ||
            a.epgSearchResults !== b.epgSearchResults ||
            a.guideSearchQuery != b.guideSearchQuery ||
            a.tvGuideGridMode != b.tvGuideGridMode ||
            a.tvGuideFavoritesOnly != b.tvGuideFavoritesOnly ||
            a.tvGuideReplaysOnly != b.tvGuideReplaysOnly ||
            a.guidePreviewChannelId != b.guidePreviewChannelId ||
            a.guideHealth !== b.guideHealth ||
            a.guideHealthBySource !== b.guideHealthBySource ||
            a.catchupDiagnostics !== b.catchupDiagnostics

    private fun vodHubChanged(a: MainUiState, b: MainUiState): Boolean =
        a.iptvVod !== b.iptvVod ||
            a.jellyfin !== b.jellyfin ||
            a.plex !== b.plex ||
            a.vodDownloads !== b.vodDownloads ||
            a.vodWatchlist !== b.vodWatchlist ||
            a.unifiedContinueWatching !== b.unifiedContinueWatching ||
            a.continueWatching !== b.continueWatching ||
            a.progressByKey !== b.progressByKey ||
            a.tmdbConfigured != b.tmdbConfigured ||
            a.tmdbMetadataByKey !== b.tmdbMetadataByKey ||
            a.personFilterQuery != b.personFilterQuery ||
            a.selectedOnDemandSourceKey != b.selectedOnDemandSourceKey ||
            a.iptvVodEnabled != b.iptvVodEnabled ||
            a.enabledModules != b.enabledModules ||
            a.modulesConfigured != b.modulesConfigured ||
            a.sources !== b.sources ||
            a.parent != b.parent ||
            a.activeProfile != b.activeProfile

    private fun securityProfileChanged(a: MainUiState, b: MainUiState): Boolean =
        a.parent != b.parent ||
            a.activeProfile != b.activeProfile ||
            a.profiles !== b.profiles ||
            a.showProfilePicker != b.showProfilePicker ||
            a.kidsSettingsUnlocked != b.kidsSettingsUnlocked ||
            a.biometricParentalEnabled != b.biometricParentalEnabled ||
            a.parentalIdleRelockMinutes != b.parentalIdleRelockMinutes

    private fun settingsChanged(a: MainUiState, b: MainUiState): Boolean =
        a.enabledModules != b.enabledModules ||
            a.modulesConfigured != b.modulesConfigured ||
            a.appLanguageTag != b.appLanguageTag ||
            a.themeMode != b.themeMode ||
            a.themeLightStartMin != b.themeLightStartMin ||
            a.themeDarkStartMin != b.themeDarkStartMin ||
            a.useDeviceLocalTimezone != b.useDeviceLocalTimezone ||
            a.manualTimezoneId != b.manualTimezoneId ||
            a.use24HourTime != b.use24HourTime ||
            a.autoResumeLastChannel != b.autoResumeLastChannel ||
            a.defaultUserAgent != b.defaultUserAgent ||
            a.bgSyncEnabled != b.bgSyncEnabled ||
            a.bgSyncScope != b.bgSyncScope ||
            a.epgRefreshIntervalHours != b.epgRefreshIntervalHours ||
            a.syncOnLaunch != b.syncOnLaunch ||
            a.syncOnMetered != b.syncOnMetered ||
            a.startupCatalogCacheEnabled != b.startupCatalogCacheEnabled ||
            a.afrMode != b.afrMode ||
            a.afrScope != b.afrScope ||
            a.afrSwitchDelayMs != b.afrSwitchDelayMs ||
            a.liveBufferProfile != b.liveBufferProfile ||
            a.audioOutputMode != b.audioOutputMode ||
            a.videoDecoderMode != b.videoDecoderMode ||
            a.abrPolicy != b.abrPolicy ||
            a.tunneledPlayback != b.tunneledPlayback ||
            a.audioSyncOffsetMs != b.audioSyncOffsetMs ||
            a.stereoDownmix != b.stereoDownmix ||
            a.broadcastLoudnessMode != b.broadcastLoudnessMode ||
            a.liveTimeshiftSec != b.liveTimeshiftSec ||
            a.strictHttpsCredentials != b.strictHttpsCredentials ||
            a.allowedCountries !== b.allowedCountries ||
            a.countryFilterIncludeUntagged != b.countryFilterIncludeUntagged ||
            a.countryFilterMode != b.countryFilterMode ||
            a.titleOptimizerEnabled != b.titleOptimizerEnabled ||
            a.titleOptimizerStripCountryPrefixes != b.titleOptimizerStripCountryPrefixes ||
            a.titleOptimizerWords !== b.titleOptimizerWords ||
            a.remoteKeyBindings != b.remoteKeyBindings ||
            a.captionStyle != b.captionStyle ||
            a.tvPipEnabled != b.tvPipEnabled ||
            a.bgAudioEnabled != b.bgAudioEnabled ||
            a.dohEnabled != b.dohEnabled ||
            a.dohProvider != b.dohProvider ||
            a.introDbEnabled != b.introDbEnabled ||
            a.jellyfinSkipMode != b.jellyfinSkipMode ||
            a.offlineMaxStorageGb != b.offlineMaxStorageGb ||
            a.doviProfile7Mode != b.doviProfile7Mode ||
            a.pgsHdrBrightnessPercent != b.pgsHdrBrightnessPercent ||
            a.useLibassForAss != b.useLibassForAss ||
            a.forceTrueHdPassthrough != b.forceTrueHdPassthrough ||
            a.plexAudioPassthroughCodecs !== b.plexAudioPassthroughCodecs ||
            a.plexSubtitlePolicy != b.plexSubtitlePolicy ||
            a.simpleTvMode != b.simpleTvMode ||
            a.rewindOnResumeSec != b.rewindOnResumeSec ||
            a.watchedThresholdPercent != b.watchedThresholdPercent ||
            a.autoPlayNextEpisode != b.autoPlayNextEpisode ||
            a.preferredVodAudioLang != b.preferredVodAudioLang ||
            a.preferredVodSubtitleLang != b.preferredVodSubtitleLang ||
            a.userSyncConfig != b.userSyncConfig ||
            a.userSyncStatus != b.userSyncStatus

    private fun diagnosticsChanged(a: MainUiState, b: MainUiState): Boolean =
        a.speedTest !== b.speedTest ||
            a.channelDiagnostics30s !== b.channelDiagnostics30s ||
            a.startupCacheStats !== b.startupCacheStats ||
            a.lanSetup !== b.lanSetup ||
            a.isHostForeground != b.isHostForeground ||
            a.playerEngineUnavailable != b.playerEngineUnavailable
}
