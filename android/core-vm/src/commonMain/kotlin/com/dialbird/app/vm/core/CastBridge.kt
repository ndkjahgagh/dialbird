package com.dialbird.app.vm.core

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexSessionOwner
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.vm.JellyfinController
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Operations exposed by [com.dialbird.app.DialbirdStore] to platform [CastBridge]
 * implementations (`AndroidCastBridge` in `:app`).
 */
interface CastStoreOps {
    val scope: CoroutineScope
    val ui: UiStateAccess
    val playback: PlaybackHost
    val prefs: PreferencesStore
    val secretStore: SourceSecretProvider
    val dbProvider: () -> DialbirdDatabase
    val toasts: ToastController
    val strings: Strings
    val jellyfin: JellyfinController
    val isHostForeground: Boolean
    var activeTarget: ActivePlaybackTarget?
    var previousPlayedChannelId: String?
    val rawEnabledChannelsById: Map<String, ChannelEntity>
    val enabledChannelsById: Map<String, ChannelEntity>
    val rawReplays: List<SportsReplayEntity>

    fun clearSubtitleCues()
    fun clearSavedPlayerChannelId()
    fun clearSleepTimer()
    fun hasSlot0(): Boolean
    fun hasActivePlayback(): Boolean
    fun pauseSlot0ForCastWarning()
    fun cancelSlot0LocalTimersBeforeCast()
    fun releaseSlot0()
    fun stopGuidePreview()
    fun releaseMultiViewPlayers()
    fun selectSection(section: NavSection)
    fun updateScoreAlertPolling()
    fun resumeSinglePlayerIfPaused()
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String
    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): Boolean
    fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean
    fun currentPlexEndpointBaseUrl(): String
    fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>?
    fun liveRequest(channel: ChannelEntity): ResolvedPlaybackRequest?
    fun archiveRequest(channel: ChannelEntity, program: EpgProgramEntity): ResolvedPlaybackRequest?
    fun replayRequest(replay: SportsReplayEntity): ResolvedPlaybackRequest?
    fun iptvVodRequest(item: VodCatalogItem, episode: VodEpisodeItem?): ResolvedPlaybackRequest?
    fun buildJellyfinCastRequest(target: ActivePlaybackTarget.JellyfinItemTarget): ResolvedPlaybackRequest?
    fun persistActiveNonLiveProgress(includeJellyfin: Boolean)
    fun stopPlexTimelineHeartbeat() {}
    fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean)
    fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
    )
    fun bindCastProgressOwner(profileId: String?) {}
    fun recordRecentChannelAsync(channelId: String)
    fun saveWatchProgressInternal(
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
    )
    fun clearWatchProgress(itemKey: String)
    fun openChannelInSinglePlayer(
        channel: ChannelEntity,
        feedOptions: List<GameFeedOption>,
        activeFeedIdx: Int,
        gameId: String?,
        originTeamKey: String?,
    )
    fun openCatchupProgram(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        gameId: String?,
        originTeamKey: String?,
        startOver: Boolean,
        overrideStartPositionMs: Long,
    )
    fun openSportsReplay(
        replay: SportsReplayEntity,
        gameId: String?,
        originTeamKey: String?,
        startOver: Boolean,
        overrideStartPositionMs: Long,
    )
    fun openIptvVodPlayback(
        item: VodCatalogItem,
        episode: VodEpisodeItem?,
        nextEpisode: VodEpisodeItem?,
        episodeQueue: List<VodEpisodeItem>,
        startOver: Boolean,
        overrideStartPositionMs: Long,
    )
    fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem?,
        episodeQueue: List<JellyfinItem>,
        startOver: Boolean,
        forceTranscode: Boolean,
        overrideStartPositionMs: Long,
    )
    fun advancePlexCastPart(
        target: ActivePlaybackTarget.PlexItemTarget,
        titleStartMs: Long,
        onFailure: () -> Unit,
    ): Boolean = false

    fun openPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem? = null,
        episodeQueue: List<PlexMediaItem> = emptyList(),
        startOver: Boolean = false,
        modeOverride: PlexPlaybackMode? = null,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    )
    fun reportPlexTimelineTransition(
        item: PlexMediaItem,
        sessionIdentifier: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        forceOffline: Boolean = false,
        owner: PlexSessionOwner?,
    )
}

/**
 * Pure integration port for optional platform Cast support (Google Cast on Android handhelds).
 * Non-Android hosts use [NoOp].
 */
interface CastBridge {
    val castProgress: StateFlow<CastPlaybackProgress>
    val activeCastTarget: ActivePlaybackTarget?
    var pendingCastTarget: ActivePlaybackTarget?
    var pendingCastStartPosMs: Long
    var castToLocalHandoffJob: Job?
    val castCapacityOwner: Any
    val isConnectingOrConnected: Boolean

    fun wireIfNeeded()
    fun onDeviceFormFactorConfigured(isTvDevice: Boolean) {}
    fun rehydratePendingCastTargetIfNeeded()
    fun hasAcknowledgedCastWarning(): Boolean
    fun acknowledgeCastWarning()
    fun confirmCastCredentialWarning()
    fun cancelCastCredentialWarning()
    fun cancelPendingCastLoad() {}
    fun toggleCastPlayPause()
    fun seekCastRelative(deltaMs: Long)
    fun seekCastTo(positionMs: Long)
    fun adjustCastVolume(delta: Double)
    fun setCastVolume(volume: Double)
    fun toggleCastMute()
    fun openCastRemotePlayer()
    fun disconnectCast()
    fun stopCastingForPreemption()
    fun playCastTargetLocally()
    fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean)
    fun persistNonLiveProgress(
        markCompleted: Boolean = false,
        overridePosMs: Long? = null,
        overrideDurMs: Long? = null,
        includeJellyfin: Boolean = true,
        plexStopped: Boolean = false,
        plexPaused: Boolean = false,
    )
    fun persistNonLiveIfActive(includeJellyfin: Boolean = true) {
        if (activeCastTarget != null) {
            persistNonLiveProgress(includeJellyfin = includeJellyfin)
        }
    }
    fun clearActiveCastState()
    fun castAccountForTarget(target: ActivePlaybackTarget?): String?
    fun onParentalRulesChanged(rules: ParentRules)
    fun onCastChannelClick(rawChannel: ChannelEntity, allowed: Boolean)
    fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long = 0L)
    fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long = 0L)
    fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean = true)
    fun onCleared()

    companion object {
        val NoOp: CastBridge = NoOpCastBridge
    }
}

private object NoOpCastBridge : CastBridge {
    private val emptyProgress = MutableStateFlow(CastPlaybackProgress())
    override val castProgress: StateFlow<CastPlaybackProgress> = emptyProgress.asStateFlow()
    override val activeCastTarget: ActivePlaybackTarget? = null
    override var pendingCastTarget: ActivePlaybackTarget? = null
    override var pendingCastStartPosMs: Long = 0L
    override var castToLocalHandoffJob: Job? = null
    override val castCapacityOwner: Any = Any()
    override val isConnectingOrConnected: Boolean = false

    override fun wireIfNeeded() = Unit
    override fun onDeviceFormFactorConfigured(isTvDevice: Boolean) = Unit
    override fun rehydratePendingCastTargetIfNeeded() = Unit
    override fun hasAcknowledgedCastWarning(): Boolean = false
    override fun acknowledgeCastWarning() = Unit
    override fun confirmCastCredentialWarning() = Unit
    override fun cancelCastCredentialWarning() = Unit
    override fun toggleCastPlayPause() = Unit
    override fun seekCastRelative(deltaMs: Long) = Unit
    override fun seekCastTo(positionMs: Long) = Unit
    override fun adjustCastVolume(delta: Double) = Unit
    override fun setCastVolume(volume: Double) = Unit
    override fun toggleCastMute() = Unit
    override fun openCastRemotePlayer() = Unit
    override fun disconnectCast() = Unit
    override fun stopCastingForPreemption() = Unit
    override fun playCastTargetLocally() = Unit
    override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) = Unit
    override fun persistNonLiveProgress(
        markCompleted: Boolean,
        overridePosMs: Long?,
        overrideDurMs: Long?,
        includeJellyfin: Boolean,
        plexStopped: Boolean,
        plexPaused: Boolean,
    ) = Unit
    override fun clearActiveCastState() = Unit
    override fun castAccountForTarget(target: ActivePlaybackTarget?): String? = null
    override fun onParentalRulesChanged(rules: ParentRules) = Unit
    override fun onCastChannelClick(rawChannel: ChannelEntity, allowed: Boolean) = Unit
    override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) = Unit
    override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) = Unit
    override fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean) = Unit
    override fun onCleared() = Unit
}
