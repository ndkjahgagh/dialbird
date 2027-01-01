package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.DialbirdBuildConstants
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
import com.dialbird.app.data.db.WorkCopyGroupingOverrideEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.localmedia.LocalMediaEditionWithDetails
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.PlaybackRecoveryEvent
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmAtomicReference
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmElapsedRealtimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vm.ux.FollowAndWatchlistDelegate
import com.dialbird.app.vm.ux.NetworkAndChannelDiagnosticsDelegate
import com.dialbird.app.vm.ux.UnifiedContinueWatchingProjector
import com.dialbird.app.vm.ux.UnifiedWorkCopyGroup
import com.dialbird.app.vm.ux.UxPreferencesDelegate
import com.dialbird.app.vm.ux.UxSharedContext
import com.dialbird.app.vm.ux.WorkCopyGroupingService
import com.dialbird.app.vm.ux.WorkCopyOption
import com.dialbird.app.vm.ux.WorkCopySourceKind
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Immutable UI state for active playback route explanation and bounded recovery diagnostics (G03).
 * Published on a dedicated [StateFlow] separate from 1 Hz playback progress to avoid churning [MainUiState].
 */
data class PlaybackDiagnosticsUiState(
    val routeSummary: PlaybackRouteSummary? = null,
    val viewerExplanation: String = "",
    val recoveryEvents: List<PlaybackRecoveryEvent> = emptyList(),
)

/**
 * Thread-safe, bounded ring buffer of playback recovery events paired with the current
 * confirmed-facts-only route summary and viewer explanation (G03).
 */
class PlaybackDiagnosticsLog(
    private val maxEvents: Int = DEFAULT_MAX_EVENTS,
) {
    private val lock = SynchronizedObject()
    private val ring = ArrayDeque<PlaybackRecoveryEvent>()
    private val _state = MutableStateFlow(PlaybackDiagnosticsUiState())
    val state: StateFlow<PlaybackDiagnosticsUiState> = _state.asStateFlow()

    fun updateRouteSummary(summary: PlaybackRouteSummary) {
        val explanation = PlaybackDiagnosticsClipboardFormatter.formatViewerExplanation(summary)
        synchronized(lock) {
            _state.value = _state.value.copy(
                routeSummary = summary,
                viewerExplanation = explanation,
            )
        }
    }

    /** Atomically transforms the current route summary under [lock] to prevent lost concurrent updates (C-M5). */
    fun updateRouteSummary(transform: (PlaybackRouteSummary) -> PlaybackRouteSummary?) {
        synchronized(lock) {
            val cur = _state.value.routeSummary ?: return
            val next = transform(cur) ?: return
            if (next == cur) return
            val explanation = PlaybackDiagnosticsClipboardFormatter.formatViewerExplanation(next)
            _state.value = _state.value.copy(
                routeSummary = next,
                viewerExplanation = explanation,
            )
        }
    }

    fun recordRecoveryEvent(
        sessionId: String,
        selectionRevision: Long,
        action: PlaybackRecoveryAction,
        detailCode: String = "",
        timestampMs: Long = vmCurrentTimeMs(),
    ) {
        val cleanSession = sessionId.trim()
        val cleanDetail = detailCode.trim()
        synchronized(lock) {
            val prev = ring.lastOrNull()
            if (prev != null &&
                prev.sessionId == cleanSession &&
                prev.selectionRevision == selectionRevision &&
                prev.action == action &&
                prev.detailCode == cleanDetail
            ) {
                ring.removeLast()
                ring.addLast(
                    prev.copy(
                        timestampMs = maxOf(prev.timestampMs, timestampMs),
                        repeatCount = prev.repeatCount + 1,
                    ),
                )
            } else {
                val cap = maxEvents.coerceAtLeast(1)
                while (ring.size >= cap) {
                    ring.removeFirst()
                }
                ring.addLast(
                    PlaybackRecoveryEvent(
                        sessionId = cleanSession,
                        selectionRevision = selectionRevision,
                        action = action,
                        detailCode = cleanDetail,
                        timestampMs = timestampMs,
                        repeatCount = 1,
                    ),
                )
            }
            _state.value = _state.value.copy(recoveryEvents = ring.toList())
        }
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            _state.value = PlaybackDiagnosticsUiState()
        }
    }

    companion object {
        const val DEFAULT_MAX_EVENTS: Int = 64
    }
}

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
    fun openLocalMediaEdition(editionId: String, startOver: Boolean) {}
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

    val playbackDiagnosticsLog: PlaybackDiagnosticsLog = PlaybackDiagnosticsLog()
    val playbackDiagnosticsFlow: StateFlow<PlaybackDiagnosticsUiState>
        get() = playbackDiagnosticsLog.state

    private val workCopyProfileGen = VmAtomicLong(0L)
    private val lastLoadedProfileIdRef = VmAtomicReference<String?>(null)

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
        val cleanProfileId = profileId.trim().ifBlank { UserProfileEntity.DEFAULT_ID }
        val prevProfileId = lastLoadedProfileIdRef.get()
        lastLoadedProfileIdRef.set(cleanProfileId)
        workCopyProfileGen.incrementAndGet()
        if (prevProfileId != null && prevProfileId != cleanProfileId) {
            clearPlaybackDiagnostics()
        }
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

    fun computeUnifiedWorkCopyGroups(
        state: MainUiState = ui.value,
        localEditions: List<LocalMediaEditionWithDetails> = emptyList(),
        overrides: List<WorkCopyGroupingOverrideEntity> = emptyList(),
        preferredSourceOrder: List<WorkCopySourceKind> = emptyList(),
        allowsCopy: (WorkCopyOption) -> Boolean = { true },
    ): List<UnifiedWorkCopyGroup> = continueWatching.computeUnifiedWorkCopyGroups(
        state = state,
        localEditions = localEditions,
        overrides = overrides,
        preferredSourceOrder = preferredSourceOrder,
        allowsCopy = allowsCopy,
    )

    /**
     * Loads persisted copy-grouping overrides on IO and computes grouped Continue Watching copy
     * choices, returning `null` if the active profile changed while the lookup was in flight (G02).
     */
    suspend fun computeUnifiedWorkCopyGroupsWithOverrides(
        state: MainUiState = ui.value,
        localEditions: List<LocalMediaEditionWithDetails> = emptyList(),
        preferredSourceOrder: List<WorkCopySourceKind> = emptyList(),
        allowsCopy: (WorkCopyOption) -> Boolean = { true },
    ): List<UnifiedWorkCopyGroup>? {
        val startGen = workCopyProfileGen.get()
        val startProfileId = state.activeProfile.id
        val overrides = withContext(shared.ioDispatcher) {
            shared.db.workCopyGroupingDao().getAll()
        }
        if (workCopyProfileGen.get() != startGen || ui.value.activeProfile.id != startProfileId) {
            return null
        }
        return continueWatching.computeUnifiedWorkCopyGroups(
            state = state,
            localEditions = localEditions,
            overrides = overrides,
            preferredSourceOrder = preferredSourceOrder,
            allowsCopy = allowsCopy,
        )
    }

    fun openUnifiedContinueWatchingCopy(copy: WorkCopyOption, startOver: Boolean = false): Boolean =
        continueWatching.openUnifiedContinueWatchingCopy(copy, startOver)

    suspend fun groupWorkCopies(copyKeys: List<String>, targetGroupId: String) {
        withContext(shared.ioDispatcher) {
            WorkCopyGroupingService.groupWorkCopies(
                dao = shared.db.workCopyGroupingDao(),
                copyKeys = copyKeys,
                targetGroupId = targetGroupId,
                nowMs = shared.nowMs(),
            )
        }
    }

    suspend fun ungroupWorkCopy(copyKey: String) {
        withContext(shared.ioDispatcher) {
            WorkCopyGroupingService.ungroupWorkCopy(
                dao = shared.db.workCopyGroupingDao(),
                copyKey = copyKey,
                nowMs = shared.nowMs(),
            )
        }
    }

    suspend fun resetWorkCopyGroupingOverride(copyKey: String) {
        withContext(shared.ioDispatcher) {
            WorkCopyGroupingService.resetGroupingOverride(
                dao = shared.db.workCopyGroupingDao(),
                copyKey = copyKey,
            )
        }
    }

    // ==================== PLAYBACK ROUTE & RECOVERY DIAGNOSTICS (G03) ====================

    fun updateRouteSummary(summary: PlaybackRouteSummary) =
        playbackDiagnosticsLog.updateRouteSummary(summary)

    fun updateRouteSummary(transform: (PlaybackRouteSummary) -> PlaybackRouteSummary?) =
        playbackDiagnosticsLog.updateRouteSummary(transform)

    fun recordRecoveryEvent(
        sessionId: String,
        selectionRevision: Long,
        action: PlaybackRecoveryAction,
        detailCode: String = "",
        timestampMs: Long = shared.nowMs(),
    ) = playbackDiagnosticsLog.recordRecoveryEvent(
        sessionId = sessionId,
        selectionRevision = selectionRevision,
        action = action,
        detailCode = detailCode,
        timestampMs = timestampMs,
    )

    fun clearPlaybackDiagnostics() = playbackDiagnosticsLog.clear()

    fun buildRedactedSupportExport(
        snapshot: StreamDiagnosticsSnapshot? = null,
        appVersion: String = DialbirdBuildConstants.VERSION_NAME,
        category: PlaybackFailureCategory? = null,
        errorCode: PlaybackErrorCode? = null,
        httpStatusCode: Int? = null,
        errorSummary: String? = null,
        redactor: (String) -> String = DomainController::redactControllerError,
    ): String {
        val st = ui.value
        val sp = st.singlePlayer
        val effDiag = snapshot ?: shared.host.captureCurrentDiagnostics(0)
        val effErrorCode = errorCode ?: sp.errorCode
        val effHttpStatus = httpStatusCode ?: sp.lastFailureHttpCode
        val effCategory = category ?: PlaybackRecoveryPolicy.classifyFailure(
            errorCode = effErrorCode,
            httpStatusCode = effHttpStatus,
            isDecoderFailure = sp.isDecoderFailure,
        )
        val effSummary = errorSummary ?: sp.errorMessage
        val effDecoderMode = (sp.videoDecoderOverride ?: st.videoDecoderMode).name
        val diagState = playbackDiagnosticsLog.state.value
        return PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = appVersion,
            category = effCategory,
            errorCode = effErrorCode,
            httpStatusCode = effHttpStatus,
            errorSummary = effSummary,
            diag = effDiag,
            fallbackDecoderMode = effDecoderMode,
            audioOutputMode = st.audioOutputMode.name,
            loudnessMode = st.broadcastLoudnessMode.name,
            nowMs = shared.nowMs(),
            redactor = redactor,
            routeSummary = diagState.routeSummary,
            recoveryEvents = diagState.recoveryEvents,
        )
    }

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
        playbackDiagnosticsLog.clear()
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
