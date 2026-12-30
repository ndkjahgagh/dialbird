package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.MainUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmElapsedRealtimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vm.ux.FollowAndWatchlistDelegate
import com.dialbird.app.vm.ux.NetworkAndChannelDiagnosticsDelegate
import com.dialbird.app.vm.ux.UnifiedContinueWatchingProjector
import com.dialbird.app.vm.ux.UxPreferencesDelegate
import com.dialbird.app.vm.ux.UxSharedContext
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow

/** Host callbacks required by [UxPersonalizationAndDiagnosticsController]. */
interface UxPersonalizationHost {
    suspend fun registerFollowAlert(entity: com.dialbird.app.data.db.ReminderEntity) {}
    fun cancelFollowAlert(id: String) {}
    fun forgetFollowAlerts(ruleId: String) {}
    val activeTarget: ActivePlaybackTarget?
    fun isHostForeground(): Boolean
    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): Boolean
    fun compileChannelPredicate(
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): (ChannelEntity) -> Boolean = { ch -> allowsChannelWithPrefs(ch, rules, channelPrefs) }
    /** The profile's channel with this id, or null when it is unknown or blocked. */
    fun enabledChannel(channelId: String, state: MainUiState): ChannelEntity? =
        state.allEnabledChannels.firstOrNull { it.channelId == channelId }
    /** Memoized sparse effective guide-id overrides (VM-1). */
    suspend fun ensureEffectiveGuideIds(state: MainUiState): Map<String, String> = state.effectiveGuideIds
    fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    suspend fun scheduleFollowedProgrammeRecording(
        channel: ChannelEntity,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
    ): Boolean
    suspend fun scheduleFollowedProgrammeRecording(
        channel: ChannelEntity,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
        existingRecordings: List<Recording>?,
    ): Boolean = scheduleFollowedProgrammeRecording(channel, title, startEpochSec, endEpochSec)
    fun canAccessRecording(recording: Recording): Boolean
    fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String
    fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String
    fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean)
    fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean)
    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean)
    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot?
    // M240: Open the requested channel in single player when 30 s diagnostics is launched from Settings.
    fun openChannelForDiagnostics(channel: ChannelEntity) {}
    fun getVodCaptionOffsetMs(scopeKey: String): Int?
    fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int)
    fun updateCaptionOffsetMs(offsetMs: Long)
    fun activeVodCaptionScopeKey(): String?
    fun readGlobalCaptionStyle(): CaptionStylePrefs
    fun republishWatchNextForPreferenceChange() {}
}

/**
 * Domain controller coordinating UX preferences, VOD watchlist & followed programmes,
 * unified continue watching, and network/channel diagnostics via cohesive delegates.
 */
class UxPersonalizationAndDiagnosticsController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    prefs: PreferencesStore,
    dbProvider: () -> DialbirdDatabase,
    secretStore: SourceSecretProvider,
    tmdbSecretStore: TmdbSecretStore,
    httpClient: IptvHttpClient,
    host: UxPersonalizationHost,
    toasts: ToastController,
    strings: Strings,
    ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    nowMs: () -> Long = { vmCurrentTimeMs() },
    elapsedMs: () -> Long = { vmElapsedRealtimeMs() },
    introDbClientOverride: IntroDbClient? = null,
    speedTestRunnerOverride: (suspend (String?, String?) -> SpeedTestHistoryEntry?)? = null,
    defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : DomainController(parent) {
    private val shared = UxSharedContext(
        scope = scope,
        ui = ui,
        prefs = prefs,
        dbProvider = dbProvider,
        secretStore = secretStore,
        tmdbSecretStore = tmdbSecretStore,
        httpClient = httpClient,
        host = host,
        toasts = toasts,
        strings = strings,
        ioDispatcher = ioDispatcher,
        defaultDispatcher = defaultDispatcher,
        mainImmediate = mainImmediate,
        nowMs = nowMs,
        elapsedMs = elapsedMs,
    )
    private val continueWatching = UnifiedContinueWatchingProjector(shared)
    private val uxPrefs = UxPreferencesDelegate(shared, continueWatching, introDbClientOverride)
    private val followWatchlist = FollowAndWatchlistDelegate(shared)
    private val diagnostics = NetworkAndChannelDiagnosticsDelegate(shared, speedTestRunnerOverride)

    val channelDiagnostics30sFlow: StateFlow<ChannelDiagnostics30sState>
        get() = diagnostics.channelDiagnostics30sFlow

    // ==================== OPT-IN TMDB ENRICHMENT & CAST FILTER ====================

    internal suspend fun refreshTmdbConfiguration() = uxPrefs.refreshTmdbConfiguration()

    fun setTmdbReadToken(token: String) = uxPrefs.setTmdbReadToken(token)

    fun cancelTmdbEnrichment() = uxPrefs.cancelTmdbEnrichment()

    fun enrichVodMetadata(kind: VodKind, title: String, year: String = "") =
        uxPrefs.enrichVodMetadata(kind, title, year)

    suspend fun enrichVodMetadataNow(
        kind: VodKind,
        title: String,
        year: String = "",
    ): VodMetadataCacheEntity? = uxPrefs.enrichVodMetadataNow(kind, title, year)

    fun filterVodByPerson(personName: String) = uxPrefs.filterVodByPerson(personName)

    fun vodMatchesPersonFilter(
        kind: VodKind,
        title: String,
        year: String = "",
        castCsv: String = "",
        directorCsv: String = "",
    ): Boolean = uxPrefs.vodMatchesPersonFilter(kind, title, year, castCsv, directorCsv)

    fun filteredIptvVodItems(): List<VodCatalogItem> = uxPrefs.filteredIptvVodItems()

    fun filteredJellyfinBrowseItems(): List<JellyfinItem> = uxPrefs.filteredJellyfinBrowseItems()

    // ==================== SYNCED UX SETTINGS & PROFILE PREFS ====================

    fun setShowFormatBadges(enabled: Boolean) = uxPrefs.setShowFormatBadges(enabled)

    fun setSubUseMargins(enabled: Boolean) = uxPrefs.setSubUseMargins(enabled)

    fun setSimpleTvMode(enabled: Boolean) = uxPrefs.setSimpleTvMode(enabled)

    fun setRewindOnResumeSec(seconds: Int) = uxPrefs.setRewindOnResumeSec(seconds)

    fun setWatchedThresholdPercent(percent: Int) = uxPrefs.setWatchedThresholdPercent(percent)

    fun setDohSettings(enabled: Boolean, provider: DohProvider) = uxPrefs.setDohSettings(enabled, provider)

    fun setDohSettings(enabled: Boolean, providerId: String) =
        uxPrefs.setDohSettings(enabled, DohProvider.fromId(providerId))

    fun setIntroDbEnabled(enabled: Boolean) = uxPrefs.setIntroDbEnabled(enabled)

    fun setHideUnstartedEpisodeSpoilers(enabled: Boolean) = uxPrefs.setHideUnstartedEpisodeSpoilers(enabled)

    internal fun reconcileFollowAlerts() = followWatchlist.reconcileFollowAlerts()

    fun reloadUxAndProfilePrefs(profileId: String) {
        uxPrefs.reloadUxAndProfilePrefs(profileId)
        // This is also the post-sync and backup restore path. Profile projection
        // may already have replaced the UI rules before this call.
        followWatchlist.reconcileFollowAlerts()
        followWatchlist.evaluateFollowedProgrammesAsync()
    }

    // ==================== VOD WATCHLIST ====================

    fun buildVodWatchlistKey(itemId: String, kind: String, sourceId: String = ""): String =
        followWatchlist.buildVodWatchlistKey(itemId, kind, sourceId)

    fun isInVodWatchlist(itemId: String, kind: String, sourceId: String = ""): Boolean =
        followWatchlist.isInVodWatchlist(itemId, kind, sourceId)

    fun isInVodWatchlist(itemKey: String): Boolean = followWatchlist.isInVodWatchlist(itemKey)

    fun toggleVodWatchlist(item: VodWatchlistItem): Boolean = followWatchlist.toggleVodWatchlist(item)

    fun toggleVodWatchlist(
        itemId: String,
        itemKind: String,
        sourceId: String = "",
        title: String = "",
        posterUrl: String = "",
        year: String = "",
    ): Boolean = followWatchlist.toggleVodWatchlist(
        VodWatchlistItem(
            profileId = ui.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID },
            itemKey = buildVodWatchlistKey(itemId, itemKind, sourceId),
            itemKind = itemKind,
            itemId = itemId,
            sourceId = sourceId,
            title = title,
            posterUrl = posterUrl,
            year = year,
        ),
    )

    // ==================== FOLLOW-A-PROGRAMME & AUTO-DVR HOOK ====================

    fun toggleFollowProgramme(
        title: String,
        channelId: String? = null,
        channelName: String? = null,
        notifyBeforeMinutes: Int = 10,
        notifyEnabled: Boolean = true,
        autoRecord: Boolean = false,
    ): FollowedProgrammeRule? = followWatchlist.toggleFollowProgramme(
        title = title,
        channelId = channelId,
        channelName = channelName,
        notifyBeforeMinutes = notifyBeforeMinutes,
        notifyEnabled = notifyEnabled,
        autoRecord = autoRecord,
    )

    fun removeFollowedProgramme(id: String) = followWatchlist.removeFollowedProgramme(id)

    fun evaluateFollowedProgrammesAsync() = followWatchlist.evaluateFollowedProgrammesAsync()

    fun cancelFollowedEvaluation() = followWatchlist.cancelFollowedEvaluation()

    // ==================== UNIFIED CONTINUE WATCHING ====================

    fun computeUnifiedContinueWatching(state: MainUiState = ui.value): List<UnifiedContinueWatchingItem> =
        continueWatching.computeUnifiedContinueWatching(state)

    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> =
        continueWatching.refreshUnifiedContinueWatching()

    fun openUnifiedContinueWatchingItem(item: UnifiedContinueWatchingItem, startOver: Boolean = false) =
        continueWatching.openUnifiedContinueWatchingItem(item, startOver)

    // ==================== OPT-IN INTRODB SEGMENT LOOKUP ====================

    fun launchIntroDbLookupIfEnabled(item: VodCatalogItem, episode: VodEpisodeItem? = null) =
        uxPrefs.launchIntroDbLookupIfEnabled(item, episode)

    fun cancelIntroDbLookup() = uxPrefs.cancelIntroDbLookup()

    suspend fun lookupIntroDbSegmentsForIptvVod(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        imdbId: String? = null,
        tmdbId: Int? = null,
    ): List<IntroDbSegment> = uxPrefs.lookupIntroDbSegmentsForIptvVod(item, episode, imdbId, tmdbId)

    // ==================== CATCH-UP READINESS & DIAGNOSTICS ====================

    fun runCatchupDiagnostics(channel: ChannelEntity) = diagnostics.runCatchupDiagnostics(channel)

    fun dismissCatchupDiagnostics() = diagnostics.dismissCatchupDiagnostics()

    fun runNetworkSpeedTest(
        targetUrl: String? = null,
        targetLabel: String? = null,
    ): Job = diagnostics.runNetworkSpeedTest(targetUrl, targetLabel)

    fun cancelNetworkSpeedTest() = diagnostics.cancelNetworkSpeedTest()

    fun clearSpeedTestHistory() = diagnostics.clearSpeedTestHistory()

    fun runChannelDiagnostics30s(
        channelId: String,
        durationSec: Int = 30,
        sampleIntervalMs: Long = 1_000L,
    ): Job = diagnostics.runChannelDiagnostics30s(channelId, durationSec, sampleIntervalMs)

    fun cancelChannelDiagnostics30s() = diagnostics.cancelChannelDiagnostics30s()

    fun dismissChannelDiagnostics30s() = diagnostics.dismissChannelDiagnostics30s()

    // ==================== PER-VOD CAPTION OFFSET PERSISTENCE ====================

    fun warmCaptionOffsetsOnIo() = uxPrefs.warmCaptionOffsetsOnIo()

    fun setCaptionStyle(style: CaptionStylePrefs) = uxPrefs.setCaptionStyle(style)

    fun setVodCaptionOffsetMs(offsetMs: Long) = uxPrefs.setVodCaptionOffsetMs(offsetMs)

    fun resetCaptionStyle() = uxPrefs.resetCaptionStyle()

    fun syncCaptionOffsetForActiveTarget() = uxPrefs.syncCaptionOffsetForActiveTarget()

    override fun onCleared() {
        super.onCleared()
        uxPrefs.onCleared()
        followWatchlist.onCleared()
        diagnostics.onCleared()
    }

    companion object {
        fun hasReachedWatchedThreshold(
            positionMs: Long,
            durationMs: Long,
            thresholdPercent: Int,
        ): Boolean = UnifiedContinueWatchingProjector.hasReachedWatchedThreshold(
            positionMs = positionMs,
            durationMs = durationMs,
            thresholdPercent = thresholdPercent,
        )

        fun applyRewindOnResume(
            resumePositionMs: Long,
            rewindSec: Int,
        ): Long = UnifiedContinueWatchingProjector.applyRewindOnResume(
            resumePositionMs = resumePositionMs,
            rewindSec = rewindSec,
        )
    }
}
