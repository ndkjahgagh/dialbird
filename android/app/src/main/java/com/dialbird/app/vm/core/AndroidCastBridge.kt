package com.dialbird.app.vm.core

import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastPlanResult
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastRejectReason
import com.dialbird.app.cast.CastStreamPlanner
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.forSource
import com.dialbird.app.vm.CastHost
import com.dialbird.app.vm.CastSessionController
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Android Google Cast implementation of [CastBridge] wrapping [CastSessionController] and
 * [CastDevice]. Keeps Cast SDK / Activity / KeyEvent concerns cleanly inside `:app`.
 */
class AndroidCastBridge(
    private val ops: CastStoreOps,
    val castDevice: CastDevice,
    castPrefs: CastPrefs,
) : CastBridge {

    private fun MainUiState.quotaFor(id: String) =
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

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
        override fun persistCastNonLiveProgress(
            markCompleted: Boolean,
            overridePosMs: Long?,
            overrideDurMs: Long?,
            includeJellyfin: Boolean,
        ) = this@AndroidCastBridge.persistNonLiveProgress(markCompleted, overridePosMs, overrideDurMs, includeJellyfin)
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
            castDevice.initializeIfAllowed(isTvDevice = false)
        }
    }

    override fun rehydratePendingCastTargetIfNeeded() = controller.rehydratePendingCastTargetIfNeeded()
    override fun hasAcknowledgedCastWarning(): Boolean = controller.hasAcknowledgedCastWarning()
    override fun acknowledgeCastWarning() = controller.acknowledgeCastWarning()
    override fun confirmCastCredentialWarning() = controller.confirmCastCredentialWarning()
    override fun cancelCastCredentialWarning() = controller.cancelCastCredentialWarning()
    override fun toggleCastPlayPause() = controller.toggleCastPlayPause()
    override fun seekCastRelative(deltaMs: Long) = controller.seekCastRelative(deltaMs)
    override fun seekCastTo(positionMs: Long) = controller.seekCastTo(positionMs)
    override fun adjustCastVolume(delta: Double) = controller.adjustCastVolume(delta)
    override fun setCastVolume(volume: Double) = controller.setCastVolume(volume)
    override fun toggleCastMute() = controller.toggleCastMute()
    override fun openCastRemotePlayer() = controller.openCastRemotePlayer()
    override fun disconnectCast() = controller.disconnectCast()
    override fun stopCastingForPreemption() = controller.stopCastingForPreemption()
    override fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) =
        controller.stopCastPlaybackIfMatches(predicate)

    override fun clearActiveCastState() {
        controller.activeCastTarget = null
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

    override fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean =
        controller.isTargetAllowedByRules(target, rules)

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
        if (!ops.allowsChannelWithPrefs(rawChannel, st.parent, st.channelPrefs) ||
            !ops.allowsChannelWithPrefs(channel, st.parent, st.channelPrefs)
        ) {
            ops.selectSection(NavSection.SETTINGS)
            return
        }
        if (!st.cast.isConnected && !hasAcknowledgedCastWarning() &&
            !ParentalGate.allowsExternalHandoff(st.parent)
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
                val prevId = st.singlePlayer.activeChannelId.takeIf { it.isNotBlank() && it != ch.channelId }
                    ?: st.lastChannelId?.takeIf { it != ch.channelId }
                if (prevId != null) ops.previousPlayedChannelId = prevId
                if (recordRecents) {
                    ops.recordRecentChannelAsync(ch.channelId)
                }
                val nowSec = System.currentTimeMillis() / 1000L
                val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(
                    st.epgByChannelId[ch.channelId].orEmpty(),
                    nowSec,
                )
                val displayTitle = ops.resolveDisplayChannelTitle(ch, st)
                val canStartOver = ch.hasCatchup && nowProg != null &&
                    StreamUrlResolver.isCatchupAvailable(ch, nowProg, nowSec) &&
                    !(st.parent.restricted && st.parent.lockReplays)
                ops.clearSavedPlayerChannelId()
                ops.ui.update { cur ->
                    cur.copy(
                        guidePreviewChannelId = null,
                        lastChannelId = ch.channelId,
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
                            nextProgramTitle = nextProg?.title.orEmpty(),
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
        }
        ops.updateScoreAlertPolling()
    }

    override fun playCastTargetLocally() {
        val prevCastTarget = controller.activeCastTarget
        val target = prevCastTarget ?: ops.activeTarget
        val resumePosMs = castDevice.progress.value.positionMs
        val durMs = castDevice.progress.value.durationMs
        val prevAccount = castAccountForTarget(prevCastTarget)
        val hadActiveCast = prevCastTarget != null
        persistNonLiveProgress(overridePosMs = resumePosMs, overrideDurMs = durMs, includeJellyfin = false)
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
        controller.activeCastTarget = null
        controller.pendingResumedCastRef = null
        controller.persistActiveCastRef(null)
        StreamCapacity.device.release(controller.castCapacityOwner)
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
            val sourceId = when (target) {
                is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId
                is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId
                is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId
                is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId
                is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
            }
            val quota = if (sourceId == "jellyfin") {
                ProviderQuota("jellyfin", ProviderQuota.DEVICE_LIMIT)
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
            }
        }
    }

    override fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long) {
        val st = ops.ui.value
        if (st.isTvDevice || !castDevice.state.value.isConnected) return
        if (!isTargetAllowedByRules(target, st.parent)) {
            ops.selectSection(NavSection.SETTINGS)
            return
        }
        if (!hasAcknowledgedCastWarning()) {
            if (!ParentalGate.allowsExternalHandoff(st.parent)) {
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

    override fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long) {
        val st = ops.ui.value
        if (st.isTvDevice || !castDevice.state.value.isConnected) return
        if (!isTargetAllowedByRules(target, st.parent)) return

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
            }
            if (!castDevice.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, ops.ui.value.parent)) {
                return@launch
            }

            val sourceId = when (resolvedTarget) {
                is ActivePlaybackTarget.LiveChannel -> resolvedTarget.channel.sourceId
                is ActivePlaybackTarget.CatchupProgram -> resolvedTarget.channel.sourceId
                is ActivePlaybackTarget.ReplayVod -> resolvedTarget.replay.sourceId
                is ActivePlaybackTarget.IptvVodItem -> resolvedTarget.item.sourceId
                is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
            }
            val sourceEntity = ops.ui.value.sources.firstOrNull { it.id == sourceId }
            val sourceType = sourceEntity?.let { SourceType.fromString(it.sourceType) }
            val quota = if (sourceId == "jellyfin") {
                ProviderQuota("jellyfin", ProviderQuota.DEVICE_LIMIT)
            } else {
                ops.ui.value.quotaFor(sourceId)
            }

            val (resolvedReq, sourceSecrets) = withContext(Dispatchers.IO) {
                val secrets = if (sourceId == "jellyfin") null else runCatching { ops.secretStore.getSecrets(sourceId) }.getOrNull()
                val req = runCatching {
                    when (resolvedTarget) {
                        is ActivePlaybackTarget.LiveChannel -> ops.liveRequest(resolvedTarget.channel)?.materialize()
                        is ActivePlaybackTarget.CatchupProgram -> ops.archiveRequest(resolvedTarget.channel, resolvedTarget.program)?.materialize()
                        is ActivePlaybackTarget.ReplayVod -> ops.replayRequest(resolvedTarget.replay)?.materialize()
                        is ActivePlaybackTarget.IptvVodItem -> ops.iptvVodRequest(resolvedTarget.item, resolvedTarget.episode)?.materialize()
                        is ActivePlaybackTarget.JellyfinItemTarget -> ops.buildJellyfinCastRequest(resolvedTarget)
                    }
                }.getOrNull()
                req to secrets
            }
            if (!castDevice.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, ops.ui.value.parent)) {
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
            }

            val allowPrivateLan = if (resolvedTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                resolvedTarget.plan.allowPrivateLan
            } else {
                sourceSecrets?.let {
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
            val plan = CastStreamPlanner.plan(
                rawUrl = resolvedReq.url,
                sourceType = sourceType,
                isLive = isLive,
                title = title,
                subtitle = subtitle,
                logoUrl = logoUrl,
                startPositionMs = startPositionMs,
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
                    if (!castDevice.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, ops.ui.value.parent)) {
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
                    ops.cancelSlot0LocalTimersBeforeCast()
                    ops.releaseSlot0()

                    if (prevCast != null) {
                        val prevAccount = castAccountForTarget(prevCast)
                        StreamCapacity.device.release(controller.castCapacityOwner)
                        castDevice.stopRemoteMedia()
                        controller.activeCastTarget = null
                        controller.persistActiveCastRef(null)
                        ViewerTransport.remoteCastClosed(prevAccount)
                    }

                    val handedOff = ViewerTransport.awaitHandoff(quota.account)
                    if (!handedOff) {
                        ops.toasts.showToast(ops.strings.str(VmStringKey.ERR_PREV_STREAM_CLOSING))
                        if (ops.ui.value.singlePlayer.isSinglePlayerOpen && controller.activeCastTarget == null) {
                            ops.playback.closeSinglePlayer()
                        }
                        return@launch
                    }
                    if (!castDevice.state.value.isConnected || !isTargetAllowedByRules(resolvedTarget, ops.ui.value.parent)) {
                        return@launch
                    }

                    val acquired = StreamCapacity.device.watch(
                        owner = controller.castCapacityOwner,
                        quota = quota,
                        isAudible = { true },
                    ) {
                        stopCastingForPreemption()
                    }
                    if (!acquired) {
                        ops.toasts.showToast(ops.strings.str(VmStringKey.CAST_CAPACITY_BUSY))
                        if (ops.ui.value.singlePlayer.isSinglePlayerOpen && controller.activeCastTarget == null) {
                            ops.playback.closeSinglePlayer()
                        }
                        return@launch
                    }
                    val stampedRef = targetRef.copy(
                        loadNonce = UUID.randomUUID().toString(),
                        contentHash = CastTargetRef.computeContentHash(verifiedPayload.url),
                    )
                    val stampedPayload = verifiedPayload.copy(targetRef = stampedRef)
                    controller.activeCastTarget = resolvedTarget
                    controller.persistActiveCastRef(stampedRef)
                    commitCastSinglePlayerState(resolvedTarget, recordRecents = true)
                    val loaded = castDevice.load(stampedPayload)
                    if (!loaded) {
                        ops.stopActiveJellyfinSessionIfNeeded(
                            resolvedTarget,
                            startPositionMs.takeIf { it > 0L },
                            true,
                        )
                        StreamCapacity.device.release(controller.castCapacityOwner)
                        controller.activeCastTarget = null
                        controller.persistActiveCastRef(null)
                        if (ops.ui.value.singlePlayer.isSinglePlayerOpen) {
                            ops.playback.closeSinglePlayer()
                        }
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
            is ActivePlaybackTarget.LiveChannel -> Unit
        }
    }

    override fun onCleared() = controller.onCleared()
}
