package com.dialbird.app.vm.core

import com.dialbird.app.data.config.runSuspendCatching
import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastRejectReason
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.forSource
import com.dialbird.app.vm.CastHost
import com.dialbird.app.vm.CastSessionController
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * Records live Cast watch history once the verified remote load either advances in position OR
 * remains continuously playing with zero/unknown DMR position for at least [minLiveDwellMs].
 */
internal class CastLiveHistoryGate(
    private val expected: CastTargetRef,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val minLiveDwellMs: Long = DEFAULT_LIVE_ZERO_POS_DWELL_MS,
) {
    private var lastPosition: Long? = null
    private var zeroPosPlayingSinceMs: Long? = null

    fun advanced(playing: Boolean, positionMs: Long, remote: CastTargetRef?, remoteHash: String?): Boolean {
        val previous = lastPosition
        lastPosition = null
        if (!playing || positionMs < 0L || expected.type != "live") {
            zeroPosPlayingSinceMs = null
            return false
        }
        if (remote != null && (remote.type != "live" ||
                remote.channelId.isNotBlank() && remote.channelId != expected.channelId ||
                remote.sourceId.isNotBlank() && remote.sourceId != expected.sourceId ||
                remote.contentHash.isNotBlank() && remote.contentHash != expected.contentHash)
        ) {
            zeroPosPlayingSinceMs = null
            return false
        }
        if (!remoteHash.isNullOrBlank() && remoteHash != expected.contentHash) {
            zeroPosPlayingSinceMs = null
            return false
        }
        // A conflicting nonce must win over a matching URL, e.g. two consecutive loads of one channel.
        if (!remote?.loadNonce.isNullOrBlank()) {
            if (remote?.loadNonce != expected.loadNonce) {
                zeroPosPlayingSinceMs = null
                return false
            }
        } else if (expected.contentHash.isBlank() || remoteHash != expected.contentHash) {
            zeroPosPlayingSinceMs = null
            return false
        }
        lastPosition = positionMs
        if (previous != null && positionMs > previous) {
            zeroPosPlayingSinceMs = null
            return true
        }
        if (positionMs == 0L) {
            val now = clockMs()
            val started = zeroPosPlayingSinceMs
            if (started == null) {
                zeroPosPlayingSinceMs = now
                return false
            }
            return now - started >= minLiveDwellMs
        }
        zeroPosPlayingSinceMs = null
        return false
    }

    companion object {
        internal const val DEFAULT_LIVE_ZERO_POS_DWELL_MS = 5_000L
    }
}

/**
 * Android Google Cast implementation of [CastBridge] wrapping [CastSessionController] and
 * [CastDevice]. Keeps Cast SDK / Activity / KeyEvent concerns cleanly inside `:app`.
 */
class AndroidCastBridge(
    private val ops: CastStoreOps,
    val castDevice: CastDevice,
    private val castPrefs: CastPrefs,
) : CastBridge {

    private fun MainUiState.quotaFor(id: String) =
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

    private fun buildPlexCastRequest(target: ActivePlaybackTarget.PlexItemTarget): ResolvedPlaybackRequest? {
        val plan = target.plan
        val headerToken = plan.headers.entries
            .firstOrNull { it.key.equals("X-Plex-Token", ignoreCase = true) }
            ?.value
            ?.trim()
            .orEmpty()
        val token = plan.token.trim().ifEmpty { headerToken }
        var candidateUrl = plan.fallbackUrl?.trim()?.takeIf { it.isNotEmpty() } ?: plan.primaryUrl.trim()
        if (candidateUrl.isEmpty() ||
            candidateUrl.startsWith("plexsmb://", ignoreCase = true) ||
            candidateUrl.startsWith("smb://", ignoreCase = true)
        ) {
            val baseUrl = plan.apiBaseUrl.trim()
                .ifEmpty { ops.currentPlexEndpointBaseUrl().trim() }
                .ifEmpty { ops.ui.value.plex.activeBaseUrl.trim() }
            val activePart = plan.partSpan?.partId ?: plan.activePartId
            val part = if (activePart == null) target.item.primaryPart else {
                target.item.media.asSequence().flatMap { it.parts.asSequence() }.firstOrNull { it.id == activePart }
            }
            val partKey = part?.key?.trim().orEmpty()
            if (baseUrl.isNotEmpty() && partKey.isNotEmpty()) {
                candidateUrl = PlexClient.buildDirectFileUrl(baseUrl, partKey, token)
            }
        }
        val parsed = candidateUrl.toHttpUrlOrNull() ?: return null
        val hasQueryToken = parsed.queryParameterNames.any {
            it.equals("X-Plex-Token", ignoreCase = true) && !parsed.queryParameter(it).isNullOrBlank()
        }
        val allowPrivateLan = plan.allowPrivateLan || StreamUrlResolver.isPrivateLanHostString(parsed.host)
        val allowQueryToken = parsed.isHttps || allowPrivateLan || !StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        val finalUrl = when {
            // H10: never pass a pre-existing X-Plex-Token query param over non-LAN plain HTTP when strict HTTPS is enabled.
            hasQueryToken && !allowQueryToken -> {
                val b = parsed.newBuilder()
                parsed.queryParameterNames
                    .filter { it.equals("X-Plex-Token", ignoreCase = true) }
                    .forEach { b.removeAllQueryParameters(it) }
                b.build().toString()
            }
            !hasQueryToken && token.isNotEmpty() && allowQueryToken -> parsed.newBuilder()
                .addQueryParameter("X-Plex-Token", token)
                .build()
                .toString()
            else -> parsed.toString()
        }
        return ResolvedPlaybackRequest(
            url = finalUrl,
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = emptyMap(),
            allowPrivateLan = allowPrivateLan,
        )
    }

    private val castHost = object : CastHost {
        override fun isHostForeground(): Boolean = ops.isHostForeground
        override fun stopGuidePreview() = ops.stopGuidePreview()
        override fun releaseMultiViewPlayers() = ops.releaseMultiViewPlayers()
        override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) =
            this@AndroidCastBridge.requestCastForTarget(target, startPositionMs)
        override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) =
            this@AndroidCastBridge.executeCastTarget(target, startPositionMs)
        override fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean) =
            this@AndroidCastBridge.commitCastSinglePlayerState(target, recordRecents)
        override fun bindCastProgressOwner(profileId: String?) = ops.bindCastProgressOwner(profileId)
        override fun persistCastNonLiveProgress(
            markCompleted: Boolean,
            overridePosMs: Long?,
            overrideDurMs: Long?,
            includeJellyfin: Boolean,
        ) = this@AndroidCastBridge.persistNonLiveProgress(markCompleted, overridePosMs, overrideDurMs, includeJellyfin)
        override fun persistCastNonLiveProgressWithPlexState(
            markCompleted: Boolean,
            overridePosMs: Long?,
            overrideDurMs: Long?,
            includeJellyfin: Boolean,
            plexStopped: Boolean,
            plexPaused: Boolean,
        ) = this@AndroidCastBridge.persistNonLiveProgress(
            markCompleted = markCompleted,
            overridePosMs = overridePosMs,
            overrideDurMs = overrideDurMs,
            includeJellyfin = includeJellyfin,
            plexStopped = plexStopped,
            plexPaused = plexPaused,
        )
        override fun isTargetAllowedByHost(target: ActivePlaybackTarget, rules: ParentRules): Boolean =
            ops.isTargetAllowedByRules(target, rules)
        override fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long?, isPaused: Boolean) =
            ops.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)
        override fun resumeSinglePlayerIfPaused() = ops.resumeSinglePlayerIfPaused()
        override fun clearSleepTimer() = ops.clearSleepTimer()
        override fun selectSection(section: NavSection) = ops.selectSection(section)
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = ops.allowsChannelWithPrefs(channel, rules, channelPrefs)
        override fun updateScoreAlertPolling() = ops.updateScoreAlertPolling()
        override fun hasSlot0(): Boolean = ops.hasSlot0()
        override fun hasActivePlayback(): Boolean = ops.hasActivePlayback()
        override fun rawEnabledChannelsById(): Map<String, ChannelEntity> = ops.rawEnabledChannelsById
        override fun enabledChannelsById(): Map<String, ChannelEntity> = ops.enabledChannelsById
        override fun rawReplays() = ops.rawReplays
        override fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>? =
            ops.findResidentIptvVodMatch(st, itemId)
        override fun advanceCastToNextPlexPart(target: ActivePlaybackTarget.PlexItemTarget, nextTitleStartMs: Long): Boolean {
            if (!castDevice.state.value.isConnected) return false
            return ops.advancePlexCastPart(target, nextTitleStartMs) {
                controller.onPlexPartAdvanceFailed(target)
            }
        }
    }

    val controller: CastSessionController = CastSessionController(
        parent = ops.scope,
        ui = ops.ui,
        host = castHost,
        playback = ops.playback,
        castController = castDevice,
        prefs = castPrefs,
        toasts = ops.toasts,
        strings = ops.strings,
    )

    override val castProgress: StateFlow<CastPlaybackProgress> get() = controller.castProgress
    override val activeCastTarget: ActivePlaybackTarget? get() = controller.activeCastTarget
    override var pendingCastTarget: ActivePlaybackTarget?
        get() = controller.pendingCastTarget
        set(value) { controller.pendingCastTarget = value }
    override var pendingCastStartPosMs: Long
        get() = controller.pendingCastStartPosMs
        set(value) { controller.pendingCastStartPosMs = value }
    override var castToLocalHandoffJob: Job?
        get() = controller.castToLocalHandoffJob
        set(value) { controller.castToLocalHandoffJob = value }
    override val castCapacityOwner: Any get() = controller.castCapacityOwner
    override val isConnectingOrConnected: Boolean get() = castDevice.state.value.isConnectingOrConnected

    override fun wireIfNeeded() = controller.wireCastControllerIfNeeded()

    override fun onDeviceFormFactorConfigured(isTvDevice: Boolean) {
        if (!isTvDevice) {
            controller.wireCastControllerIfNeeded()
            // H09: do NOT initialize CastContext on startup; check capability only and defer SDK init to explicit Cast tap.
            castDevice.checkSupportWithoutInit(isTvDevice = false)
            // M180: Exception — if a persisted Cast session ref from an active cast exists across
            // activity finish / process death, initialize CastContext so we reattach to the running session.
            val hasPersistedSession = !castPrefs.lastCastSessionId().isNullOrBlank() &&
                !castPrefs.lastCastRefJson().isNullOrBlank()
            if (hasPersistedSession) {
                castDevice.initializeIfAllowed(isTvDevice = false)
            }
        }
    }

    override fun rehydratePendingCastTargetIfNeeded() = controller.rehydratePendingCastTargetIfNeeded()
    override fun hasAcknowledgedCastWarning(): Boolean = controller.hasAcknowledgedCastWarning()
    override fun acknowledgeCastWarning() = controller.acknowledgeCastWarning()
    override fun confirmCastCredentialWarning() = controller.confirmCastCredentialWarning()
    override fun cancelCastCredentialWarning() = controller.cancelCastCredentialWarning()
    override fun cancelPendingCastLoad() {
        controller.castLoadJob?.cancel()
        controller.castLoadJob = null
        controller.pendingCastTarget = null
        controller.pendingCastStartPosMs = 0L
        if (ops.ui.value.showCastCredentialWarning) {
            ops.ui.update { it.copy(showCastCredentialWarning = false) }
        }
    }
    override fun toggleCastPlayPause() = controller.toggleCastPlayPause()
    override fun seekCastRelative(deltaMs: Long) {
        if (shouldForwardCastSeek(castDevice.state.value)) {
            controller.seekCastRelative(deltaMs)
        }
    }
    override fun seekCastTo(positionMs: Long) {
        if (shouldForwardCastSeek(castDevice.state.value)) {
            controller.seekCastTo(positionMs)
        }
    }
    override fun adjustCastVolume(delta: Double) = controller.adjustCastVolume(delta)
    override fun setCastVolume(volume: Double) = controller.setCastVolume(volume)
    override fun toggleCastMute() = controller.toggleCastMute()
    override fun openCastRemotePlayer() = controller.openCastRemotePlayer()
    override fun disconnectCast() = controller.disconnectCast()
    override fun stopCastingForPreemption() = controller.stopCastingForPreemption()
    override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
        controller.stopCastPlaybackIfMatches(predicate)

    override fun clearActiveCastState() {
        controller.updateActiveCastTarget(null, null)
        controller.pendingCastTarget = null
        controller.pendingCastStartPosMs = 0L
        controller.pendingResumedCastRef = null
    }

    override fun castAccountForTarget(target: ActivePlaybackTarget?): String? =
        controller.castAccountForTarget(target)

    override fun onParentalRulesChanged(rules: ParentRules) {
        if (ops.ui.value.showCastCredentialWarning) {
            cancelCastCredentialWarning()
        }
        if (ops.ui.value.cast.isConnectingOrConnected && !isTargetAllowedByRules(activeCastTarget, rules)) {
            disconnectCast()
        }
    }

    private fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean =
        if (target == null) {
            controller.isTargetAllowedByRules(null, rules)
        } else {
            ops.isTargetAllowedByRules(target, rules)
        }

    override fun onCastChannelClick(rawChannel: ChannelEntity, allowed: Boolean) {
        if (!allowed) {
            ops.selectSection(NavSection.SETTINGS)
            return
        }
        if (ops.ui.value.cast.isConnected) {
            ops.openChannelInSinglePlayer(rawChannel, emptyList(), 0, null, null)
        }
    }

    fun showCastPicker(activity: FragmentActivity, isDarkPalette: Boolean) =
        controller.showCastPicker(activity, isDarkPalette)

    fun handleCastVolumeKeyEvent(event: KeyEvent): Boolean =
        controller.handleCastVolumeKeyEvent(event)

    fun requestCastChannel(channel: ChannelEntity, activity: FragmentActivity, isDarkPalette: Boolean) {
        val st = ops.ui.value
        if (st.isTvDevice || !st.cast.isSupported) return
        val rawChannel = ops.resolveAuthoritativeChannel(channel)
        if (!ops.allowsChannelWithPrefs(rawChannel, st.effectiveParentRules, st.channelPrefs) ||
            !ops.allowsChannelWithPrefs(channel, st.effectiveParentRules, st.channelPrefs)
        ) {
            ops.selectSection(NavSection.SETTINGS)
            return
        }
        if (!st.cast.isConnected && !hasAcknowledgedCastWarning() &&
            !ParentalGate.allowsExternalHandoff(st.effectiveParentRules)
        ) {
            ops.toasts.showToast(ops.strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        if (st.cast.isConnected) {
            ops.openChannelInSinglePlayer(rawChannel, emptyList(), 0, null, null)
        } else {
            controller.pendingCastTarget = ActivePlaybackTarget.LiveChannel(rawChannel, emptyList(), 0, null, null)
            controller.pendingCastStartPosMs = 0L
            castDevice.showRoutePicker(activity, isDarkPalette)
        }
    }

    override fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean) {
        val st = ops.ui.value
        ops.activeTarget = target
        ops.clearSubtitleCues()
        when (target) {
            is ActivePlaybackTarget.LiveChannel -> {
                val ch = target.channel
                val nowSec = System.currentTimeMillis() / 1000L
                val nowProg = EpgSelectionPolicy.selectCurrentAndNext(
                    st.epgByChannelId[ch.channelId].orEmpty(),
                    nowSec,
                ).first
                val displayTitle = ops.resolveDisplayChannelTitle(ch, st)
                val canStartOver = ch.hasCatchup && nowProg != null &&
                    StreamUrlResolver.isCatchupAvailable(ch, nowProg, nowSec) &&
                    !(st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays)
                ops.clearSavedPlayerChannelId()
                ops.ui.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        lastReturnedChannelId = ch.channelId,
                        lastReturnedGameId = target.gameId,
                        lastReturnedTeamKey = target.originTeamKey,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = displayTitle,
                            subtitle = nowProg?.title.orEmpty(),
                            activeChannelId = ch.channelId,
                            activeSourceId = ch.sourceId,
                            isLiveStream = true,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            canStartOverCurrentProgram = canStartOver,
                            feedOptions = target.feedOptions,
                            activeFeedIndex = target.activeFeedIdx,
                            gameId = target.gameId,
                            aspectMode = cur.singlePlayer.aspectMode,
                            currentProgramTitle = nowProg?.title.orEmpty(),
                            currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                            currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val displayTitle = ops.resolveDisplayChannelTitle(target.channel, st)
                ops.clearSavedPlayerChannelId()
                ops.ui.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        lastReturnedChannelId = target.channel.channelId,
                        lastReturnedGameId = target.gameId,
                        lastReturnedTeamKey = target.originTeamKey,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = target.program.title,
                            subtitle = ops.strings.str(VmStringKey.PLAYER_CATCHUP_SUBTITLE, displayTitle),
                            activeChannelId = target.channel.channelId,
                            activeSourceId = target.channel.sourceId,
                            isLiveStream = false,
                            isCatchupPlayback = true,
                            isReplayPlayback = false,
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                            currentProgramTitle = target.program.title,
                            currentProgramStartSec = target.program.startEpochSec,
                            currentProgramEndSec = target.program.endEpochSec,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.ReplayVod -> {
                ops.clearSavedPlayerChannelId()
                ops.ui.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        lastReturnedGameId = target.gameId,
                        lastReturnedTeamKey = target.originTeamKey,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = target.replay.title,
                            subtitle = ops.strings.str(VmStringKey.PLAYER_REPLAY_SUBTITLE, target.replay.categoryName),
                            activeChannelId = target.replay.replayId,
                            activeSourceId = target.replay.sourceId,
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = true,
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                ops.clearSavedPlayerChannelId()
                val title = target.episode?.let { "${target.item.title} · S${it.seasonNumber}E${it.episodeNumber}" } ?: target.item.title
                val subtitle = target.episode?.title?.takeIf { it != target.item.title } ?: target.item.categoryName
                ops.ui.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = title,
                            subtitle = subtitle,
                            activeChannelId = target.episode?.id ?: target.item.id,
                            activeSourceId = target.item.sourceId,
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isIptvVodPlayback = true,
                            hasNextEpisode = target.nextEpisode != null,
                            nextEpisodeTitle = target.nextEpisode?.let { "S${it.seasonNumber}E${it.episodeNumber} · ${it.title}" }.orEmpty(),
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                ops.clearSavedPlayerChannelId()
                val epPrefix = if (target.item.seasonNumber != null && target.item.episodeNumber != null) {
                    "S${target.item.seasonNumber}E${target.item.episodeNumber} · "
                } else ""
                ops.ui.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = if (target.item.seriesName.isNotBlank()) "${target.item.seriesName}: $epPrefix${target.item.name}" else target.item.name,
                            subtitle = cur.jellyfin.serverName.ifBlank { ops.strings.str(VmStringKey.JELLYFIN_LABEL) },
                            activeChannelId = target.item.id,
                            activeSourceId = "jellyfin",
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isJellyfinPlayback = true,
                            isJellyfinTranscoding = target.usingTranscode,
                            hasNextEpisode = target.nextEpisode != null,
                            nextEpisodeTitle = target.nextEpisode?.name.orEmpty(),
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                ops.clearSavedPlayerChannelId()
                val epPrefix = if (target.item.parentIndex != null && target.item.index != null) {
                    "S${target.item.parentIndex}E${target.item.index} · "
                } else ""
                val title = if (target.item.grandparentTitle.isNotBlank()) {
                    "${target.item.grandparentTitle}: $epPrefix${target.item.title}"
                } else {
                    target.item.title
                }
                ops.ui.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        canReturnToMultiView = false,
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = title,
                            subtitle = cur.plex.serverName.ifBlank { ops.strings.str(VmStringKey.PLEX_LABEL) },
                            activeChannelId = target.item.ratingKey,
                            activeSourceId = "plex",
                            isLiveStream = false,
                            isCatchupPlayback = false,
                            isReplayPlayback = false,
                            isPlexPlayback = true,
                            hasNextEpisode = target.nextEpisode != null,
                            nextEpisodeTitle = target.nextEpisode?.title.orEmpty(),
                            isBuffering = false,
                            errorCode = PlaybackErrorCode.NONE,
                            playbackSpeed = 1.0f,
                            aspectMode = cur.singlePlayer.aspectMode,
                        ),
                    )
                }
            }
            is ActivePlaybackTarget.LocalMediaItem -> {
                // Local device files cannot be cast directly without a streaming server (G01).
                ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_REJECT_LOCAL_RECORDING))
            }
        }
        ops.updateScoreAlertPolling()
    }

    override fun playCastTargetLocally() {
        val prevCastTarget = controller.activeCastTarget
        val pending = controller.pendingResumedCastRef
        if (prevCastTarget == null && pending != null && (pending.type == "catchup" || pending.type == "plex" || pending.type == "vod")) {
            // No verified local clock yet. Leave the receiver playing.
            val key = if (pending.type == "catchup") VmStringKey.ERR_ARCHIVE_UNAVAILABLE else VmStringKey.CAST_ERR_LOAD_FAILED
            ops.toasts.showToast(ops.strings.str(key))
            return
        }
        val target = prevCastTarget ?: ops.activeTarget
        if (target is ActivePlaybackTarget.IptvVodItem) {
            val state = ops.ui.value
            val sessionId = castDevice.currentSessionId()
            val id = target.episode?.id ?: target.item.id
            val resident = ops.findResidentIptvVodMatch(state, id)?.takeIf { (item, episode) ->
                item.sourceId == target.item.sourceId && item.id == target.item.id && episode?.id == target.episode?.id
            }
            val candidate = resident?.let { target.copy(item = it.first, episode = it.second) } ?: target
            val episode = candidate.episode
            val playable = if (episode != null) episode.streamRef.isNotBlank() || episode.stalkerCmd.isNotBlank()
                else candidate.item.streamRef.isNotBlank() || candidate.item.stalkerCmd.isNotBlank()
            if (!playable || !isTargetAllowedByRules(candidate, state.parent)) {
                ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_ERR_LOAD_FAILED))
                return
            }
            controller.castToLocalHandoffJob?.cancel()
            controller.castToLocalHandoffJob = ops.scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    runSuspendCatching {
                        ops.iptvVodRequest(candidate.item, candidate.episode)?.materializeAsync()?.url
                    }.getOrNull()
                }
                val current = ops.ui.value
                if (!castDevice.state.value.isConnected || castDevice.currentSessionId() != sessionId ||
                    current.activeProfile.id != state.activeProfile.id || controller.activeCastTarget !== prevCastTarget ||
                    (prevCastTarget == null && ops.activeTarget !== target)
                ) return@launch
                if (resolved.isNullOrBlank() || !isTargetAllowedByRules(candidate, current.parent)) {
                    ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_ERR_LOAD_FAILED))
                    return@launch
                }
                controller.castToLocalHandoffJob = null
                handOffVerifiedTarget(prevCastTarget, candidate)
            }
            return
        }
        if (target is ActivePlaybackTarget.CatchupProgram) {
            val sessionId = castDevice.currentSessionId()
            val profileId = ops.ui.value.activeProfile.id
            val channel = ops.resolveAuthoritativeChannel(target.channel)
            controller.castToLocalHandoffJob?.cancel()
            controller.castToLocalHandoffJob = ops.scope.launch {
                val hydrated = withContext(Dispatchers.IO) {
                    runSuspendCatching {
                        val row = if (channel.streamRef.isEmpty()) {
                            ops.dbProvider().channelDao().getById(channel.channelId)
                        } else channel
                        row?.takeIf {
                            it.sourceId == target.channel.sourceId &&
                                !ops.archiveRequest(it, target.program)?.materializeAsync()?.url.isNullOrBlank()
                        }
                    }.getOrNull()
                }
                val current = ops.ui.value
                if (!castDevice.state.value.isConnected || castDevice.currentSessionId() != sessionId ||
                    current.activeProfile.id != profileId || controller.activeCastTarget !== prevCastTarget ||
                    (prevCastTarget == null && ops.activeTarget !== target)
                ) return@launch
                if (hydrated == null || !isTargetAllowedByRules(target, current.parent) ||
                    !ParentalGate.allowsEpgProgramRating(target.program.contentRating, current.effectiveParentRules)
                ) {
                    ops.toasts.showToast(ops.strings.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE))
                    return@launch
                }
                controller.castToLocalHandoffJob = null
                handOffVerifiedTarget(prevCastTarget, target.copy(channel = hydrated))
            }
            return
        }
        handOffVerifiedTarget(prevCastTarget, target)
    }

    private fun handOffVerifiedTarget(prevCastTarget: ActivePlaybackTarget?, target: ActivePlaybackTarget?) {
        val resumePosMs = castDevice.progress.value.positionMs
        val durMs = castDevice.progress.value.durationMs
        val prevAccount = castAccountForTarget(prevCastTarget)
        val hadActiveCast = prevCastTarget != null
        persistNonLiveProgress(
            overridePosMs = resumePosMs,
            overrideDurMs = durMs,
            includeJellyfin = false,
            plexPaused = true,
        )
        if (prevCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            ops.stopActiveJellyfinSessionIfNeeded(
                target = prevCastTarget,
                posMs = resumePosMs.takeIf { it > 0L },
                isPaused = true,
            )
        }
        controller.castLoadJob?.cancel()
        controller.castLoadJob = null
        controller.castToLocalHandoffJob?.cancel()
        controller.castToLocalHandoffJob = null
        controller.updateActiveCastTarget(null, null)
        controller.pendingResumedCastRef = null
        controller.releaseCastLease()
        castDevice.stopRemoteMedia()
        castDevice.disconnect(stopCasting = true, notifyDisconnected = false)
        ops.ui.update { cur ->
            cur.copy(
                cast = castDevice.state.value,
                singlePlayer = if (target != null && cur.singlePlayer.isSinglePlayerOpen) {
                    cur.singlePlayer.copy(isBuffering = true)
                } else {
                    cur.singlePlayer
                },
            )
        }
        if (hadActiveCast) {
            ViewerTransport.remoteCastClosed(prevAccount)
        }

        if (target == null) {
            ops.playback.closeSinglePlayer()
            return
        }
        val safeOverrideStartMs = if (resumePosMs > 0L && (durMs <= 0L || resumePosMs < (durMs - 5_000L).coerceAtLeast(1L))) {
            resumePosMs
        } else {
            PlaybackConstants.TIME_UNSET
        }
        controller.castToLocalHandoffJob = ops.scope.launch {
            var localPlaybackStarted = false
            try {
                val sourceId = when (target) {
                    is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId
                    is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId
                    is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId
                    is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId
                    is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
                    is ActivePlaybackTarget.PlexItemTarget -> "plex"
                    is ActivePlaybackTarget.LocalMediaItem -> "local_media"
                }
                val quota = if (sourceId == "jellyfin" || sourceId == "plex") {
                    ProviderQuota(sourceId, ProviderQuota.DEVICE_LIMIT)
                } else {
                    ops.ui.value.quotaFor(sourceId)
                }
                val handedOff = ViewerTransport.awaitHandoff(quota.account)
                if (!handedOff) {
                    ops.toasts.showToast(ops.strings.str(VmStringKey.ERR_PREV_STREAM_CLOSING))
                    if (ops.ui.value.singlePlayer.isSinglePlayerOpen && !ops.hasActivePlayback()) {
                        ops.playback.closeSinglePlayer()
                    }
                    return@launch
                }
                if (!ops.isHostForeground || !ops.ui.value.singlePlayer.isSinglePlayerOpen || castDevice.state.value.isConnected) {
                    return@launch
                }
                if (!isTargetAllowedByRules(target, ops.ui.value.parent)) {
                    ops.playback.closeSinglePlayer()
                    ops.selectSection(NavSection.SETTINGS)
                    return@launch
                }
                localPlaybackStarted = true
                when (target) {
                    is ActivePlaybackTarget.LiveChannel -> ops.openChannelInSinglePlayer(
                        channel = target.channel,
                        feedOptions = target.feedOptions,
                        activeFeedIdx = target.activeFeedIdx,
                        gameId = target.gameId,
                        originTeamKey = target.originTeamKey,
                    )
                    is ActivePlaybackTarget.CatchupProgram -> ops.openCatchupProgram(
                        channel = target.channel,
                        program = target.program,
                        gameId = target.gameId,
                        originTeamKey = target.originTeamKey,
                        startOver = false,
                        overrideStartPositionMs = safeOverrideStartMs,
                    )
                    is ActivePlaybackTarget.ReplayVod -> ops.openSportsReplay(
                        replay = target.replay,
                        gameId = target.gameId,
                        originTeamKey = target.originTeamKey,
                        startOver = false,
                        overrideStartPositionMs = safeOverrideStartMs,
                    )
                    is ActivePlaybackTarget.IptvVodItem -> {
                        val hasPlayableRef = (target.episode?.streamRef?.isNotBlank() == true) ||
                            (target.episode?.stalkerCmd?.isNotBlank() == true) ||
                            target.item.streamRef.isNotBlank() ||
                            target.item.stalkerCmd.isNotBlank()
                        if (hasPlayableRef) {
                            ops.openIptvVodPlayback(
                                item = target.item,
                                episode = target.episode,
                                nextEpisode = target.nextEpisode,
                                episodeQueue = target.episodeQueue,
                                startOver = false,
                                overrideStartPositionMs = safeOverrideStartMs,
                            )
                        } else {
                            localPlaybackStarted = false
                            ops.selectSection(NavSection.VOD_LIBRARY)
                        }
                    }
                    is ActivePlaybackTarget.JellyfinItemTarget -> ops.openJellyfinPlayback(
                        item = target.item,
                        nextEpisode = target.nextEpisode,
                        episodeQueue = target.episodeQueue,
                        startOver = false,
                        forceTranscode = false,
                        overrideStartPositionMs = safeOverrideStartMs,
                    )
                    is ActivePlaybackTarget.PlexItemTarget -> {
                        // M55: Convert part-local receiver position back to title time before reopening locally.
                        val plexTitleStartMs = target.plan.partSpan?.let { span ->
                            if (resumePosMs >= 0L && span.titleTime(resumePosMs) < span.totalMs) {
                                span.titleTime(resumePosMs)
                            } else safeOverrideStartMs
                        } ?: safeOverrideStartMs
                        ops.openPlexPlayback(
                            item = target.item,
                            nextEpisode = target.nextEpisode,
                            episodeQueue = target.episodeQueue,
                            startOver = false,
                            overrideStartPositionMs = plexTitleStartMs,
                        )
                    }
                    is ActivePlaybackTarget.LocalMediaItem -> {
                        localPlaybackStarted = false
                        ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_REJECT_LOCAL_RECORDING))
                    }
                }
            } finally {
                if (!localPlaybackStarted && ops.ui.value.singlePlayer.isBuffering) {
                    ops.ui.update { cur ->
                        if (cur.singlePlayer.isBuffering) {
                            cur.copy(singlePlayer = cur.singlePlayer.copy(isBuffering = false))
                        } else {
                            cur
                        }
                    }
                }
            }
        }
    }

    override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) {
        if (target is ActivePlaybackTarget.LocalMediaItem) {
            ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_REJECT_LOCAL_RECORDING))
            return
        }
        val st = ops.ui.value
        if (st.isTvDevice || !castDevice.state.value.isConnected) return
        if (!isTargetAllowedByRules(target, st.parent)) {
            ops.selectSection(NavSection.SETTINGS)
            return
        }
        if (!hasAcknowledgedCastWarning()) {
            val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
            if (!ParentalGate.allowsExternalHandoff(effRules)) {
                cancelCastCredentialWarning()
                ops.toasts.showToast(ops.strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return
            }
            ops.pauseSlot0ForCastWarning()
            controller.pendingCastTarget = target
            controller.pendingCastStartPosMs = startPositionMs
            ops.ui.update { it.copy(showCastCredentialWarning = true) }
            return
        }
        executeCastTarget(target, startPositionMs)
    }

    private fun rollbackInitialCastHandoffIfNeeded() {
        if (controller.activeCastTarget == null && ops.hasSlot0() && ops.ui.value.singlePlayer.isSinglePlayerOpen) {
            castDevice.disconnect(stopCasting = false, notifyDisconnected = false)
            ops.ui.update { it.copy(cast = castDevice.state.value) }
            ops.resumeSinglePlayerIfPaused()
        }
    }

    /** Runs inside castLoadJob, so switching targets or disconnecting cancels the observer. */
    private suspend fun confirmLiveCast(target: ActivePlaybackTarget.LiveChannel, ref: CastTargetRef) {
        val sessionId = castDevice.currentSessionId()
        val gate = CastLiveHistoryGate(ref)
        val liveTickFlow = flow {
            emit(Unit)
            while (true) {
                delay(1_000L)
                emit(Unit)
            }
        }
        combine(castDevice.state, castDevice.progress, liveTickFlow) { _, _, _ -> Unit }.first {
            val remote = castDevice.state.value
            val state = ops.ui.value
            if (!remote.isConnected || remote.errorReason != CastErrorReason.NONE ||
                controller.activeCastTarget !== target || ops.activeTarget !== target ||
                state.activeProfile.id != ref.localOwnerProfileId || state.isProfileSelectionRequired ||
                (sessionId != null && castDevice.currentSessionId() != sessionId) ||
                !isTargetAllowedByRules(target, state.parent)
            ) return@first true
            val playing = remote.isLive && !remote.isPaused && !remote.isBuffering &&
                castDevice.hasActiveRemoteMedia() && !castDevice.isRemoteMediaIdle()
            if (!gate.advanced(
                    playing, castDevice.progress.value.positionMs,
                    castDevice.currentRemoteTargetRef(), castDevice.currentRemoteContentHash(),
                )
            ) return@first false
            ops.recordRecentChannelAsync(target.channel.channelId)
            true
        }
    }

    override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) {
        if (target is ActivePlaybackTarget.LocalMediaItem) {
            ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_REJECT_LOCAL_RECORDING))
            rollbackInitialCastHandoffIfNeeded()
            return
        }
        val st = ops.ui.value
        if (st.isTvDevice || !castDevice.state.value.isConnected) return
        if (!isTargetAllowedByRules(target, st.parent)) return
        val requestProfileId = st.activeProfile.id
        fun canFinishLoad(resolvedTarget: ActivePlaybackTarget): Boolean {
            val currentState = ops.ui.value
            return castDevice.state.value.isConnected &&
                currentState.activeProfile.id == requestProfileId &&
                isTargetAllowedByRules(resolvedTarget, currentState.parent)
        }

        if (controller.activeCastTarget == null) {
            ops.pauseSlot0ForCastWarning()
        }

        controller.castLoadJob?.cancel()
        controller.castToLocalHandoffJob?.cancel()
        controller.castToLocalHandoffJob = null
        controller.castLoadJob = ops.scope.launch {
            val resolvedTarget = when (target) {
                is ActivePlaybackTarget.LiveChannel -> {
                    val authoritative = ops.resolveAuthoritativeChannel(target.channel)
                    if (authoritative.streamRef.isEmpty()) {
                        val hydrated = withContext(Dispatchers.IO) {
                            ops.dbProvider().channelDao().getById(authoritative.channelId)
                        }
                        if (hydrated == null) {
                            ops.toasts.showToast(ops.strings.str(VmStringKey.ERR_CHANNEL_UNAVAILABLE_REFRESH))
                            rollbackInitialCastHandoffIfNeeded()
                            return@launch
                        }
                        target.copy(channel = hydrated)
                    } else {
                        target.copy(channel = authoritative)
                    }
                }
                is ActivePlaybackTarget.CatchupProgram -> {
                    val authoritative = ops.resolveAuthoritativeChannel(target.channel)
                    if (authoritative.streamRef.isEmpty()) {
                        val hydrated = withContext(Dispatchers.IO) {
                            ops.dbProvider().channelDao().getById(authoritative.channelId)
                        }
                        if (hydrated == null) {
                            ops.toasts.showToast(ops.strings.str(VmStringKey.ERR_ARCHIVE_UNAVAILABLE))
                            rollbackInitialCastHandoffIfNeeded()
                            return@launch
                        }
                        target.copy(channel = hydrated)
                    } else {
                        target.copy(channel = authoritative)
                    }
                }
                is ActivePlaybackTarget.ReplayVod -> target
                is ActivePlaybackTarget.IptvVodItem -> target
                is ActivePlaybackTarget.JellyfinItemTarget -> target
                is ActivePlaybackTarget.PlexItemTarget -> target
                is ActivePlaybackTarget.LocalMediaItem -> {
                    ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_REJECT_LOCAL_RECORDING))
                    rollbackInitialCastHandoffIfNeeded()
                    return@launch
                }
            }
            if (!canFinishLoad(resolvedTarget)) {
                return@launch
            }

            val sourceId = when (resolvedTarget) {
                is ActivePlaybackTarget.LiveChannel -> resolvedTarget.channel.sourceId
                is ActivePlaybackTarget.CatchupProgram -> resolvedTarget.channel.sourceId
                is ActivePlaybackTarget.ReplayVod -> resolvedTarget.replay.sourceId
                is ActivePlaybackTarget.IptvVodItem -> resolvedTarget.item.sourceId
                is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
                is ActivePlaybackTarget.PlexItemTarget -> "plex"
                is ActivePlaybackTarget.LocalMediaItem -> "local_media"
            }
            val sourceEntity = ops.ui.value.sources.firstOrNull { it.id == sourceId }
            val sourceType = sourceEntity?.let { SourceType.fromString(it.sourceType) }
            val quota = if (sourceId == "jellyfin" || sourceId == "plex") {
                ProviderQuota(sourceId, ProviderQuota.DEVICE_LIMIT)
            } else {
                ops.ui.value.quotaFor(sourceId)
            }

            val (resolvedReq, sourceSecrets) = withContext(Dispatchers.IO) {
                val secrets = if (sourceId == "jellyfin" || sourceId == "plex") null else runCatching { ops.secretStore.getSecrets(sourceId) }.getOrNull()
                val req = runSuspendCatching {
                    when (resolvedTarget) {
                        is ActivePlaybackTarget.LiveChannel -> ops.liveRequest(resolvedTarget.channel)?.materialize()
                        is ActivePlaybackTarget.CatchupProgram -> ops.archiveRequest(resolvedTarget.channel, resolvedTarget.program)?.materialize()
                        is ActivePlaybackTarget.ReplayVod -> ops.replayRequest(resolvedTarget.replay)?.materialize()
                        is ActivePlaybackTarget.IptvVodItem -> ops.iptvVodRequest(resolvedTarget.item, resolvedTarget.episode)?.materialize()
                        is ActivePlaybackTarget.JellyfinItemTarget -> ops.buildJellyfinCastRequest(resolvedTarget)
                        is ActivePlaybackTarget.PlexItemTarget -> buildPlexCastRequest(resolvedTarget)
                        is ActivePlaybackTarget.LocalMediaItem -> null
                    }
                }.getOrNull()
                req to secrets
            }
            if (!canFinishLoad(resolvedTarget)) {
                return@launch
            }
            if (resolvedReq == null) {
                ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_ERR_LOAD_FAILED))
                rollbackInitialCastHandoffIfNeeded()
                return@launch
            }

            val isLive = resolvedTarget is ActivePlaybackTarget.LiveChannel
            val title: String
            val subtitle: String
            val logoUrl: String
            val streamRefHint: String
            val chCustomUa: String
            when (resolvedTarget) {
                is ActivePlaybackTarget.LiveChannel -> {
                    val curSt = ops.ui.value
                    title = ops.resolveDisplayChannelTitle(resolvedTarget.channel, curSt)
                    subtitle = EpgSelectionPolicy.selectCurrentAndNext(
                        curSt.epgByChannelId[resolvedTarget.channel.channelId].orEmpty(),
                        System.currentTimeMillis() / 1000L,
                    ).first?.title.orEmpty()
                    logoUrl = resolvedTarget.channel.logoUrl
                    streamRefHint = resolvedTarget.channel.streamRef
                    chCustomUa = resolvedTarget.channel.streamUserAgent
                }
                is ActivePlaybackTarget.CatchupProgram -> {
                    title = resolvedTarget.program.title
                    subtitle = ops.resolveDisplayChannelTitle(resolvedTarget.channel, ops.ui.value)
                    logoUrl = resolvedTarget.channel.logoUrl
                    streamRefHint = resolvedTarget.channel.streamRef
                    chCustomUa = resolvedTarget.channel.streamUserAgent
                }
                is ActivePlaybackTarget.ReplayVod -> {
                    title = resolvedTarget.replay.title
                    subtitle = resolvedTarget.replay.categoryName
                    logoUrl = resolvedTarget.replay.iconUrl
                    streamRefHint = resolvedTarget.replay.streamRef
                    chCustomUa = ""
                }
                is ActivePlaybackTarget.IptvVodItem -> {
                    title = resolvedTarget.episode?.let { "${resolvedTarget.item.title} · S${it.seasonNumber}E${it.episodeNumber}" }
                        ?: resolvedTarget.item.title
                    subtitle = resolvedTarget.item.categoryName
                    logoUrl = resolvedTarget.episode?.posterUrl?.ifBlank { resolvedTarget.item.posterUrl }
                        ?: resolvedTarget.item.posterUrl
                    streamRefHint = resolvedTarget.episode?.streamRef?.ifBlank { resolvedTarget.item.streamRef }
                        ?: resolvedTarget.item.streamRef
                    chCustomUa = resolvedTarget.episode?.streamUserAgent?.ifBlank { resolvedTarget.item.streamUserAgent }
                        ?: resolvedTarget.item.streamUserAgent
                }
                is ActivePlaybackTarget.JellyfinItemTarget -> {
                    title = if (resolvedTarget.item.seriesName.isNotBlank()) {
                        "${resolvedTarget.item.seriesName}: ${resolvedTarget.item.name}"
                    } else {
                        resolvedTarget.item.name
                    }
                    subtitle = ops.ui.value.jellyfin.serverName.ifBlank { ops.strings.str(VmStringKey.JELLYFIN_LABEL) }
                    logoUrl = ""
                    streamRefHint = ""
                    chCustomUa = ""
                }
                is ActivePlaybackTarget.PlexItemTarget -> {
                    title = if (resolvedTarget.item.grandparentTitle.isNotBlank()) {
                        "${resolvedTarget.item.grandparentTitle}: ${resolvedTarget.item.title}"
                    } else {
                        resolvedTarget.item.title
                    }
                    subtitle = ops.ui.value.plex.serverName.ifBlank { ops.strings.str(VmStringKey.PLEX_LABEL) }
                    logoUrl = ""
                    streamRefHint = ""
                    chCustomUa = ""
                }
                is ActivePlaybackTarget.LocalMediaItem -> {
                    title = resolvedTarget.title
                    subtitle = resolvedTarget.cutLabel
                    logoUrl = ""
                    streamRefHint = ""
                    chCustomUa = ""
                }
            }

            val allowPrivateLan = when (resolvedTarget) {
                is ActivePlaybackTarget.JellyfinItemTarget -> resolvedTarget.plan.allowPrivateLan
                is ActivePlaybackTarget.PlexItemTarget -> resolvedReq.allowPrivateLan
                else -> sourceSecrets?.let {
                    if (sourceType != null) StreamUrlResolver.isSourceConfiguredOnPrivateLan(sourceType, it)
                    else StreamUrlResolver.isSourceConfiguredOnPrivateLan(it)
                } == true
            }
            val explicitCustomUa = resolvedReq.userAgent != StreamUrlResolver.DEFAULT_USER_AGENT && (
                chCustomUa.isNotBlank() ||
                    sourceEntity?.userAgent?.isNotBlank() == true ||
                    ops.ui.value.defaultUserAgent != StreamUrlResolver.DEFAULT_USER_AGENT
                )

            val targetRef = controller.buildCastTargetRef(resolvedTarget)
            // M55: startPositionMs is in title time; convert to part-local time for multi-part Plex casts.
            val castLocalStartPosMs = if (resolvedTarget is ActivePlaybackTarget.PlexItemTarget) {
                resolvedTarget.plan.partSpan?.localTime(startPositionMs) ?: startPositionMs
            } else {
                startPositionMs
            }
            val plan = CastStreamPlanner.plan(
                rawUrl = resolvedReq.url,
                sourceType = sourceType,
                isLive = isLive,
                title = title,
                subtitle = subtitle,
                logoUrl = logoUrl,
                startPositionMs = castLocalStartPosMs,
                customHeaders = resolvedReq.headers,
                streamRefHint = streamRefHint,
                allowPrivateLan = allowPrivateLan,
                hasExplicitCustomUserAgent = explicitCustomUa,
                targetRef = targetRef,
            )

            when (plan) {
                is CastPlanResult.Rejected -> {
                    val msg = when (plan.reason) {
                        CastRejectReason.HDHOMERUN_OTA -> ops.strings.str(VmStringKey.CAST_REJECT_HDHOMERUN)
                        CastRejectReason.LOCAL_OR_NAS_RECORDING -> ops.strings.str(VmStringKey.CAST_REJECT_LOCAL_RECORDING)
                        CastRejectReason.TRANSPORT_BLOCKED -> ops.strings.str(VmStringKey.CAST_REJECT_TRANSPORT)
                        CastRejectReason.UNSUPPORTED_PROTOCOL, CastRejectReason.EMPTY_URL ->
                            ops.strings.str(VmStringKey.CAST_REJECT_UNSUPPORTED)
                    }
                    ops.toasts.showToast(msg)
                    rollbackInitialCastHandoffIfNeeded()
                }
                is CastPlanResult.Ready -> {
                    val dnsCheck = withContext(Dispatchers.IO) {
                        CastStreamPlanner.verifyResolvedDestinations(
                            payload = plan.payload,
                            allowPrivateLan = allowPrivateLan,
                        )
                    }
                    if (!canFinishLoad(resolvedTarget)) {
                        return@launch
                    }
                    val verifiedPayload = when (dnsCheck) {
                        is CastPlanResult.Ready -> dnsCheck.payload
                        is CastPlanResult.Rejected -> {
                            ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_REJECT_DNS_BLOCKED))
                            rollbackInitialCastHandoffIfNeeded()
                            return@launch
                        }
                    }

                    val prevCastPosMs = castDevice.progress.value.positionMs.takeIf { it > 0L }
                    ops.persistActiveNonLiveProgress(false)
                    ops.jellyfin.cancelProgressHeartbeat()
                    // M58: Stop any active local Plex timeline heartbeat before tearing down slot 0.
                    ops.stopPlexTimelineHeartbeat()
                    val prevLocalJf = ops.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
                    val prevCast = controller.activeCastTarget
                    val prevCastJf = prevCast as? ActivePlaybackTarget.JellyfinItemTarget
                    val nextCastJf = resolvedTarget as? ActivePlaybackTarget.JellyfinItemTarget
                    if (prevCastJf != null && prevCastJf.plan.playSessionId != nextCastJf?.plan?.playSessionId) {
                        ops.stopActiveJellyfinSessionIfNeeded(prevCastJf, prevCastPosMs, true)
                    }
                    if (prevLocalJf != null &&
                        prevLocalJf !== prevCastJf &&
                        prevLocalJf.plan.playSessionId != prevCastJf?.plan?.playSessionId &&
                        prevLocalJf.plan.playSessionId != nextCastJf?.plan?.playSessionId
                    ) {
                        ops.stopActiveJellyfinSessionIfNeeded(prevLocalJf, null, true)
                    }

                    if (prevCast != null) {
                        val prevAccount = castAccountForTarget(prevCast)
                        controller.releaseCastLease()
                        castDevice.stopRemoteMedia()
                        controller.updateActiveCastTarget(null, null)
                        ViewerTransport.remoteCastClosed(prevAccount)
                    }

                    val hadLocalSlot0 = ops.hasSlot0()
                    if (hadLocalSlot0) {
                        ops.cancelSlot0LocalTimersBeforeCast()
                        ops.releaseSlot0()
                    }

                    val handedOff = ViewerTransport.awaitHandoff(quota.account)
                    if (!handedOff) {
                        ops.toasts.showToast(ops.strings.str(VmStringKey.ERR_PREV_STREAM_CLOSING))
                        if (ops.ui.value.singlePlayer.isSinglePlayerOpen && controller.activeCastTarget == null) {
                            ops.playback.closeSinglePlayer()
                        }
                        return@launch
                    }
                    if (!canFinishLoad(resolvedTarget)) {
                        if (hadLocalSlot0 && ops.ui.value.singlePlayer.isSinglePlayerOpen &&
                            controller.activeCastTarget == null && !ops.hasSlot0()
                        ) {
                            ops.playback.closeSinglePlayer()
                        }
                        return@launch
                    }

                    if (!controller.acquireCastLease(quota)) {
                        ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_CAPACITY_BUSY))
                        if (ops.ui.value.singlePlayer.isSinglePlayerOpen && controller.activeCastTarget == null) {
                            ops.playback.closeSinglePlayer()
                        }
                        return@launch
                    }
                    val stampedRef = targetRef.copy(
                        loadNonce = UUID.randomUUID().toString(),
                        contentHash = CastTargetRef.computeContentHash(verifiedPayload.url),
                        localOwnerProfileId = requestProfileId,
                    )
                    val stampedPayload = verifiedPayload.copy(targetRef = stampedRef.receiverRef())
                    controller.updateActiveCastTarget(resolvedTarget, stampedRef)
                    commitCastSinglePlayerState(resolvedTarget, recordRecents = false)
                    val loaded = castDevice.load(stampedPayload)
                    if (!loaded) {
                        ops.stopActiveJellyfinSessionIfNeeded(
                            resolvedTarget,
                            startPositionMs.takeIf { it > 0L },
                            true,
                        )
                        if (resolvedTarget is ActivePlaybackTarget.PlexItemTarget) {
                            val durFallback = resolvedTarget.plan.partSpan?.totalMs?.takeIf { it > 0L }
                                ?: resolvedTarget.item.primaryPart?.durationMs?.takeIf { it > 0L }
                                ?: resolvedTarget.item.durationMs
                            ops.reportPlexTimelineTransition(
                                item = resolvedTarget.item,
                                sessionIdentifier = resolvedTarget.plan.sessionIdentifier,
                                state = "stopped",
                                positionMs = startPositionMs.coerceAtLeast(0L),
                                durationMs = durFallback,
                                forceOffline = resolvedTarget.plan.isOffline,
                                owner = resolvedTarget.plan.owner,
                            )
                        }
                        controller.releaseCastLease()
                        controller.updateActiveCastTarget(null, null)
                        if (ops.ui.value.singlePlayer.isSinglePlayerOpen) {
                            ops.playback.closeSinglePlayer()
                        }
                    } else if (resolvedTarget is ActivePlaybackTarget.LiveChannel) {
                        confirmLiveCast(resolvedTarget, stampedRef)
                    } else if (target is ActivePlaybackTarget.CatchupProgram) {
                        // Loading can fail or be cancelled after a warning, connection or channel lookup.
                        if (controller.activeCastTarget === resolvedTarget) ops.confirmCastHandoff(target)
                    } else if (resolvedTarget is ActivePlaybackTarget.PlexItemTarget) {
                        val durFallback = resolvedTarget.plan.partSpan?.totalMs?.takeIf { it > 0L }
                            ?: resolvedTarget.item.primaryPart?.durationMs?.takeIf { it > 0L }
                            ?: resolvedTarget.item.durationMs
                        ops.reportPlexTimelineTransition(
                            item = resolvedTarget.item,
                            sessionIdentifier = resolvedTarget.plan.sessionIdentifier,
                            state = "playing",
                            positionMs = startPositionMs.coerceAtLeast(0L),
                            durationMs = durFallback,
                            forceOffline = resolvedTarget.plan.isOffline,
                            owner = resolvedTarget.plan.owner,
                        )
                    }
                }
            }
        }
    }

    override fun persistNonLiveProgress(
        markCompleted: Boolean,
        overridePosMs: Long?,
        overrideDurMs: Long?,
        includeJellyfin: Boolean,
        plexStopped: Boolean,
        plexPaused: Boolean,
    ) {
        val target = controller.activeCastTarget ?: return
        val prog = castDevice.progress.value
        val posMs = (overridePosMs ?: prog.positionMs).coerceAtLeast(0L)
        val durMs = (overrideDurMs ?: prog.durationMs).coerceAtLeast(0L)
        when (target) {
            is ActivePlaybackTarget.ReplayVod -> {
                val key = PlaybackProgressEntity.buildKey("replay", target.replay.replayId)
                if (markCompleted) {
                    ops.clearWatchProgress(key)
                } else {
                    ops.saveWatchProgressInternal(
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
                    ops.clearWatchProgress(key)
                } else {
                    val estDur = durMs.takeIf { it > 0L }
                        ?: ((target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1000L)
                    ops.saveWatchProgressInternal(
                        itemType = "catchup",
                        itemId = itemId,
                        title = target.program.title,
                        channelId = target.channel.channelId,
                        positionMs = posMs,
                        durationMs = estDur,
                    )
                }
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val key = PlaybackProgressEntity.buildKey("iptv_vod", itemId)
                val legacyKey = PlaybackProgressEntity.buildKey("vod", itemId)
                val ep = target.episode
                val formattedTitle = if (ep != null && ep.seasonNumber > 0 && ep.episodeNumber > 0) {
                    "${target.item.title} · S${ep.seasonNumber}E${ep.episodeNumber}"
                } else {
                    target.item.title
                }
                if (markCompleted) {
                    ops.clearWatchProgress(key)
                    ops.clearWatchProgress(legacyKey)
                } else {
                    ops.saveWatchProgressInternal(
                        itemType = "iptv_vod",
                        itemId = itemId,
                        title = formattedTitle,
                        channelId = target.item.categoryName.takeIf { it.isNotBlank() },
                        positionMs = posMs,
                        durationMs = durMs,
                    )
                }
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                if (includeJellyfin && !markCompleted) {
                    ops.reportJellyfinProgressAsync(
                        plan = target.plan,
                        positionMs = posMs,
                        isPaused = ops.ui.value.cast.isPaused,
                        isTranscoding = target.usingTranscode,
                        stopped = false,
                    )
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                val fallbackDurMs = target.item.primaryPart?.durationMs?.takeIf { it > 0L }
                    ?: target.item.durationMs
                val (effectivePosMs, effectiveDurMs) = computePlexCastTimelineReport(
                    span = target.plan.partSpan,
                    receiverPosMs = posMs,
                    receiverDurMs = durMs,
                    fallbackDurMs = fallbackDurMs,
                    markCompleted = markCompleted,
                )
                val stateStr = when {
                    markCompleted || plexStopped -> "stopped"
                    plexPaused || ops.ui.value.cast.isPaused -> "paused"
                    else -> "playing"
                }
                ops.reportPlexTimelineTransition(
                    item = target.item,
                    sessionIdentifier = target.plan.sessionIdentifier,
                    state = stateStr,
                    positionMs = effectivePosMs,
                    durationMs = effectiveDurMs,
                    forceOffline = target.plan.isOffline,
                    owner = target.plan.owner,
                )
            }
            is ActivePlaybackTarget.LiveChannel,
            is ActivePlaybackTarget.LocalMediaItem -> Unit
        }
    }

    override fun onCleared() = controller.onCleared()

    companion object {
        /** U03: Only forward Cast seeks when connected to an active, seekable, non-live remote stream. */
        internal fun shouldForwardCastSeek(state: com.dialbird.app.cast.CastSessionUiState): Boolean =
            state.allowsCastSeeking

        /**
         * `M55`: Converts part-local receiver progress into whole-title `(positionMs, durationMs)`
         * for multi-part Plex movies so finishing Part 1 reports Part 1's end against total title
         * duration rather than 100% completion.
         */
        internal fun computePlexCastTimelineReport(
            span: com.dialbird.app.plex.PlexPartSpan?,
            receiverPosMs: Long,
            receiverDurMs: Long,
            fallbackDurMs: Long,
            markCompleted: Boolean,
        ): Pair<Long, Long> {
            val safePos = receiverPosMs.coerceAtLeast(0L)
            if (span != null) {
                val totalDur = span.totalMs.takeIf { it > 0L } ?: span.durationMs
                val localPos = if (markCompleted) span.durationMs else safePos
                return span.titleTime(localPos) to totalDur
            }
            val effectiveDur = receiverDurMs.takeIf { it > 0L } ?: fallbackDurMs
            val effectivePos = if (markCompleted && effectiveDur > 0L) effectiveDur else safePos
            return effectivePos to effectiveDur
        }
    }
}
