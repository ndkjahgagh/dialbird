package com.dialbird.app.vm

import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.forSource
import com.dialbird.app.vm.core.CastDevice
import com.dialbird.app.vm.core.CastPrefs
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * What the cast session controller needs from the parts of MainViewModel that stay there: the
 * cast execute/commit/handoff core (step 10b, kept in the VM), the player core, parental channel
 * checks, catalogue lookups for resume rehydration, and the sleep timer.
 */
interface CastHost {
    fun isHostForeground(): Boolean
    fun stopGuidePreview()
    fun releaseMultiViewPlayers()
    fun requestCastForTarget(target: ActivePlaybackTarget, startPositionMs: Long = 0L)
    fun executeCastTarget(target: ActivePlaybackTarget, startPositionMs: Long = 0L)
    fun commitCastSinglePlayerState(target: ActivePlaybackTarget, recordRecents: Boolean)
    fun persistCastNonLiveProgress(
        markCompleted: Boolean = false,
        overridePosMs: Long? = null,
        overrideDurMs: Long? = null,
        includeJellyfin: Boolean = true,
    )
    fun stopActiveJellyfinSessionIfNeeded(target: ActivePlaybackTarget?, posMs: Long? = null, isPaused: Boolean = true)
    fun resumeSinglePlayerIfPaused()
    /** `_sleepTimerEndsAtMs.value = null` then `sleepTimerJob?.cancel()`. */
    fun clearSleepTimer()
    fun selectSection(section: NavSection)
    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): Boolean
    fun updateScoreAlertPolling()
    /** playerPool.getSlot(0) != null */
    fun hasSlot0(): Boolean
    fun hasActivePlayback(): Boolean
    fun rawEnabledChannelsById(): Map<String, ChannelEntity>
    fun enabledChannelsById(): Map<String, ChannelEntity>
    fun rawReplays(): List<SportsReplayEntity>
    fun findResidentIptvVodMatch(st: MainUiState, itemId: String): Pair<VodCatalogItem, VodEpisodeItem?>?
}

/**
 * Cast session (step 10a): the DialbirdCastController wiring, the persisted cast target ref and
 * resume rehydration, the credential/parental warning flow, transport controls, disconnect,
 * preemption and the parental target check.
 *
 * Code moved verbatim from MainViewModel; viewModelScope became [scope] and the player-core calls
 * go through [host] / [playback]. The cast execute/commit/local-handoff core
 * (executeCastTarget, commitCastSinglePlayerState, playCastTargetLocally, requestCastForTarget,
 * requestCastChannel, rollbackInitialCastHandoffIfNeeded, persistCastNonLiveProgress) stays in the
 * VM: it reads and writes the session fields below through VM property delegates.
 */
class CastSessionController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: CastHost,
    private val playback: PlaybackHost,
    val castController: CastDevice,
    private val prefs: CastPrefs,
    private val toasts: ToastController,
    private val strings: Strings,
) : DomainController(parent) {
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val castProgress: StateFlow<CastPlaybackProgress> = castController.progress
    private var castControllerWired = false
    var activeCastTarget: ActivePlaybackTarget? = null
    var pendingCastTarget: ActivePlaybackTarget? = null
    var pendingCastStartPosMs: Long = 0L
    var pendingResumedCastRef: CastTargetRef? = null
    /** Launched by the VM's executeCastTarget (on viewModelScope); stored here with the session. */
    var castLoadJob: Job? = null
    /** Launched by the VM's playCastTargetLocally (on viewModelScope); stored here with the session. */
    var castToLocalHandoffJob: Job? = null
    val castCapacityOwner = Any()

    private fun MainUiState.quotaFor(id: String) =
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

    fun persistActiveCastRef(ref: CastTargetRef?) {
        if (ref == null) {
            prefs.clearLastCastRef()
        } else {
            val encoded = runCatching { prefJson.encodeToString(ref) }.getOrNull()
            val sid = castController.currentSessionId().orEmpty()
            if (encoded != null) {
                prefs.putLastCastRef(encoded, sid)
            }
        }
    }

    private fun loadPersistedCastRefForSession(sessionId: String?): CastTargetRef? {
        if (sessionId.isNullOrBlank()) return null
        val savedSid = prefs.lastCastSessionId() ?: return null
        if (savedSid != sessionId) return null
        val raw = prefs.lastCastRefJson() ?: return null
        return runCatching { prefJson.decodeFromString<CastTargetRef>(raw) }.getOrNull()
    }

    fun hasAcknowledgedCastWarning(): Boolean =
        prefs.isCastWarningAcknowledged()

    fun acknowledgeCastWarning() {
        prefs.acknowledgeCastWarning()
    }

    fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean) {
        if (predicate(pendingCastTarget)) {
            cancelCastCredentialWarning()
        }
        if (predicate(activeCastTarget)) {
            disconnectCast()
        }
    }

    fun castAccountForTarget(target: ActivePlaybackTarget?): String? {
        val sourceId = when (target) {
            is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId
            is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId
            is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId
            is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId
            is ActivePlaybackTarget.JellyfinItemTarget -> return "jellyfin"
            null -> return null
        }
        return ui.value.quotaFor(sourceId).account
    }

    fun buildCastTargetRef(target: ActivePlaybackTarget): CastTargetRef = when (target) {
        is ActivePlaybackTarget.LiveChannel -> CastTargetRef(
            type = "live",
            channelId = target.channel.channelId,
            sourceId = target.channel.sourceId,
            gameId = target.gameId,
            originTeamKey = target.originTeamKey,
        )
        is ActivePlaybackTarget.CatchupProgram -> CastTargetRef(
            type = "catchup",
            channelId = target.channel.channelId,
            sourceId = target.channel.sourceId,
            programStartEpochSec = target.program.providerStartEpochSec(),
            gameId = target.gameId,
            originTeamKey = target.originTeamKey,
        )
        is ActivePlaybackTarget.ReplayVod -> CastTargetRef(
            type = "replay",
            sourceId = target.replay.sourceId,
            replayId = target.replay.replayId,
            gameId = target.gameId,
            originTeamKey = target.originTeamKey,
        )
        is ActivePlaybackTarget.IptvVodItem -> CastTargetRef(
            type = "vod",
            sourceId = target.item.sourceId,
            vodItemId = target.item.id,
            vodEpisodeId = target.episode?.id.orEmpty(),
        )
        is ActivePlaybackTarget.JellyfinItemTarget -> CastTargetRef(
            type = "jellyfin",
            sourceId = "jellyfin",
            vodItemId = target.item.id,
        )
    }

    private fun resolveCastTargetFromRef(ref: CastTargetRef): ActivePlaybackTarget? {
        val st = ui.value
        val byId = host.rawEnabledChannelsById().ifEmpty {
            host.enabledChannelsById().ifEmpty { st.allEnabledChannels.associateBy { it.channelId } }
        }
        return when (ref.type) {
            "live" -> {
                val ch = byId[ref.channelId] ?: return null
                ActivePlaybackTarget.LiveChannel(
                    channel = ch,
                    feedOptions = emptyList(),
                    activeFeedIdx = 0,
                    gameId = ref.gameId,
                    originTeamKey = ref.originTeamKey,
                )
            }
            "catchup" -> {
                val ch = byId[ref.channelId] ?: return null
                val startSec = ref.programStartEpochSec.takeIf { it > 0L } ?: return null
                val title = st.cast.activeTitle.ifBlank { ch.title }
                ActivePlaybackTarget.CatchupProgram(
                    channel = ch,
                    program = EpgProgramEntity(
                        sourceId = ch.sourceId,
                        tvgIdLower = ch.tvgIdLower,
                        startEpochSec = startSec,
                        endEpochSec = startSec + 3600L,
                        title = title,
                        subtitle = "",
                        description = "",
                    ),
                    gameId = ref.gameId,
                    originTeamKey = ref.originTeamKey,
                )
            }
            "replay" -> {
                val rep = host.rawReplays().firstOrNull { it.replayId == ref.replayId }
                    ?: st.sportsReplays.firstOrNull { it.replayId == ref.replayId }
                    ?: return null
                ActivePlaybackTarget.ReplayVod(
                    replay = rep,
                    gameId = ref.gameId,
                    originTeamKey = ref.originTeamKey,
                )
            }
            "vod" -> {
                if (!st.iptvVodEnabled || ref.vodItemId.isBlank() || ref.sourceId.isBlank()) return null
                if (st.sources.none { it.id == ref.sourceId && it.enabled }) return null
                val targetId = ref.vodEpisodeId.ifBlank { ref.vodItemId }
                val matched = host.findResidentIptvVodMatch(st, targetId) ?: host.findResidentIptvVodMatch(st, ref.vodItemId)
                if (matched != null) {
                    ActivePlaybackTarget.IptvVodItem(item = matched.first, episode = matched.second)
                } else {
                    val carrierItem = VodCatalogItem(
                        id = ref.vodItemId,
                        sourceId = ref.sourceId,
                        kind = if (ref.vodEpisodeId.isNotBlank()) VodKind.SERIES else VodKind.MOVIE,
                        title = st.cast.activeTitle.ifBlank { ref.vodItemId },
                        categoryId = "",
                        categoryName = "",
                    )
                    val carrierEp = ref.vodEpisodeId.takeIf { it.isNotBlank() }?.let { epId ->
                        VodEpisodeItem(
                            id = epId,
                            seasonNumber = 0,
                            episodeNumber = 0,
                            title = st.cast.activeTitle,
                        )
                    }
                    ActivePlaybackTarget.IptvVodItem(item = carrierItem, episode = carrierEp)
                }
            }
            "jellyfin" -> {
                if (!st.jellyfin.isConfigured || ref.vodItemId.isBlank()) return null
                val jf = st.jellyfin
                val matched = listOf(jf.resumeItems, jf.nextUpItems, jf.latestItems, jf.browseItems, jf.detailEpisodes)
                    .asSequence()
                    .flatten()
                    .firstOrNull { it.id == ref.vodItemId }
                    ?: jf.selectedDetailItem?.takeIf { it.id == ref.vodItemId }
                    ?: JellyfinItem(
                        id = ref.vodItemId,
                        name = st.cast.activeTitle.ifBlank { ref.vodItemId },
                        type = "Movie",
                    )
                ActivePlaybackTarget.JellyfinItemTarget(
                    item = matched,
                    plan = JellyfinPlaybackPlan(
                        itemId = matched.id,
                        mediaSourceId = "",
                        playSessionId = "",
                        directPlayUrl = "",
                    ),
                )
            }
            else -> null
        }
    }

    private fun rehydrateResumedCastSession(explicitRef: CastTargetRef? = null) {
        if (!castController.state.value.isConnected) return
        val st = ui.value
        if (castController.isRemoteMediaIdle()) {
            StreamCapacity.device.release(castCapacityOwner)
            activeCastTarget = null
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            return
        }
        val remoteHash = castController.currentRemoteContentHash().orEmpty()
        val directRef = (explicitRef ?: castController.currentRemoteTargetRef())?.takeIf { candidate ->
            candidate.contentHash.isEmpty() || remoteHash.isEmpty() || candidate.contentHash == remoteHash
        }
        val fallbackRef = if (directRef == null && remoteHash.isNotEmpty()) {
            loadPersistedCastRefForSession(castController.currentSessionId())?.takeIf { saved ->
                saved.contentHash.isNotEmpty() && saved.contentHash == remoteHash
            }
        } else {
            null
        }
        val ref = directRef ?: fallbackRef
        if (ref == null) {
            // Receiver is playing unverified/external media: clear any stale Dialbird ref & capacity lease,
            // and fail closed under parental controls.
            StreamCapacity.device.release(castCapacityOwner)
            activeCastTarget = null
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            if (st.parent.restricted) {
                disconnectCast()
            }
            return
        }
        if (st.parent.restricted && ref.type in setOf("replay", "vod", "jellyfin") && st.parent.lockReplays) {
            disconnectCast()
            return
        }
        val resolved = resolveCastTargetFromRef(ref)
        if (resolved == null) {
            if (st.parent.restricted && st.hasLoadedCatalog) {
                disconnectCast()
                return
            }
            // Catalog or replays may still be hydrating after process restart; defer and enforce once loaded.
            pendingResumedCastRef = ref
            return
        }
        pendingResumedCastRef = null
        if (!isTargetAllowedByRules(resolved, st.parent)) {
            disconnectCast()
            return
        }
        val sourceId = when (resolved) {
            is ActivePlaybackTarget.LiveChannel -> resolved.channel.sourceId
            is ActivePlaybackTarget.CatchupProgram -> resolved.channel.sourceId
            is ActivePlaybackTarget.ReplayVod -> resolved.replay.sourceId
            is ActivePlaybackTarget.IptvVodItem -> resolved.item.sourceId
            is ActivePlaybackTarget.JellyfinItemTarget -> "jellyfin"
        }
        val quota = st.quotaFor(sourceId)
        val acquired = StreamCapacity.device.watch(
            owner = castCapacityOwner,
            quota = quota,
            isAudible = { true },
        ) {
            stopCastingForPreemption()
        }
        if (!acquired) {
            stopCastingForPreemption()
            return
        }
        activeCastTarget = resolved
        persistActiveCastRef(ref)
        if (st.singlePlayer.isSinglePlayerOpen) {
            host.commitCastSinglePlayerState(resolved, recordRecents = false)
        }
    }

    fun rehydratePendingCastTargetIfNeeded() {
        val pending = pendingResumedCastRef ?: return
        if (!castController.state.value.isConnected) {
            pendingResumedCastRef = null
            return
        }
        rehydrateResumedCastSession(pending)
    }

    fun wireCastControllerIfNeeded() {
        if (castControllerWired) return
        castControllerWired = true
        scope.launch {
            castController.state.collect { castState ->
                PlaybackActivityGate.setCastPlaybackActive(castState.isConnectingOrConnected)
                ui.update { it.copy(cast = castState) }
            }
        }
        castController.onRemoteMediaHydrated = { ref ->
            if (activeCastTarget == null && castController.state.value.isConnected) {
                rehydrateResumedCastSession(ref)
            }
        }
        castController.onSessionConnected = { deviceName, isResume ->
            host.stopGuidePreview()
            host.releaseMultiViewPlayers()
            // Sync _uiState.cast immediately before downstream guards check cast.isConnected.
            ui.update { it.copy(cast = castController.state.value) }
            if (isResume && castController.hasActiveRemoteMedia()) {
                // Wi-Fi blip or process reconnect: receiver has live media status, verify identity before rehydrating.
                pendingCastTarget = null
                pendingCastStartPosMs = 0L
                rehydrateResumedCastSession()
            } else if (isResume &&
                castController.isAwaitingResumeHydration() &&
                loadPersistedCastRefForSession(castController.currentSessionId()) != null
            ) {
                // Wait for receiver media status callback (onRemoteMediaHydrated) to corroborate content identity.
                pendingCastTarget = null
                pendingCastStartPosMs = 0L
            } else if (!hasAcknowledgedCastWarning() &&
                !ParentalGate.allowsExternalHandoff(ui.value.parent)
            ) {
                if (isResume) {
                    persistActiveCastRef(null)
                }
                cancelCastCredentialWarning()
                toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            } else {
                if (isResume) {
                    persistActiveCastRef(null)
                }
                val currentLocal = playback.activeTarget
                val pending = pendingCastTarget
                val pendingStart = pendingCastStartPosMs
                pendingCastTarget = null
                pendingCastStartPosMs = 0L
                when {
                    pending != null -> {
                        host.requestCastForTarget(pending, startPositionMs = pendingStart)
                    }
                    currentLocal != null && ui.value.singlePlayer.isSinglePlayerOpen -> {
                        val posMs = if (currentLocal is ActivePlaybackTarget.LiveChannel) 0L
                        else playback.slot0PositionMs()?.takeIf { it > 0L } ?: 0L
                        host.requestCastForTarget(currentLocal, startPositionMs = posMs)
                    }
                    deviceName.isNotBlank() -> {
                        toasts.showToast(strings.str(VmStringKey.CAST_CONNECTED_TOAST, deviceName))
                    }
                }
            }
        }
        castController.onSessionDisconnected = { lastPosMs, lastDurMs ->
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            host.persistCastNonLiveProgress(overridePosMs = lastPosMs, overrideDurMs = lastDurMs, includeJellyfin = false)
            host.stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = lastPosMs.takeIf { it > 0L }, isPaused = true)
            castLoadJob?.cancel()
            castLoadJob = null
            castToLocalHandoffJob?.cancel()
            castToLocalHandoffJob = null
            StreamCapacity.device.release(castCapacityOwner)
            if (prevTarget != null) {
                ViewerTransport.remoteCastClosed(prevAccount)
            }
            activeCastTarget = null
            pendingCastTarget = null
            pendingCastStartPosMs = 0L
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            host.clearSleepTimer()
            ui.update { it.copy(cast = castController.state.value, showCastCredentialWarning = false) }
            if (ui.value.singlePlayer.isSinglePlayerOpen) {
                if (prevTarget == null && host.hasSlot0()) {
                    host.resumeSinglePlayerIfPaused()
                } else if (!host.hasActivePlayback()) {
                    playback.closeSinglePlayer()
                }
            }
        }
        castController.onMediaError = { reason ->
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
            if (prevTarget != null) {
                host.persistCastNonLiveProgress(includeJellyfin = false)
                host.stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = castPosMs, isPaused = true)
                StreamCapacity.device.release(castCapacityOwner)
                ViewerTransport.remoteCastClosed(prevAccount)
                activeCastTarget = null
            }
            pendingResumedCastRef = null
            persistActiveCastRef(null)
            val msg = when (reason) {
                CastErrorReason.NETWORK_UNREACHABLE -> strings.str(VmStringKey.CAST_ERR_NETWORK)
                CastErrorReason.UNSUPPORTED_FORMAT_OR_HEADERS -> strings.str(VmStringKey.CAST_ERR_FORMAT_OR_HEADERS)
                CastErrorReason.SESSION_START_FAILED -> strings.str(VmStringKey.CAST_ERR_SESSION_FAILED)
                CastErrorReason.LOAD_FAILED, CastErrorReason.NONE -> strings.str(VmStringKey.CAST_ERR_LOAD_FAILED)
            }
            toasts.showToast(msg)
        }
        castController.onMediaCanceled = { lastPosMs, lastDurMs ->
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            if (prevTarget != null) {
                host.persistCastNonLiveProgress(overridePosMs = lastPosMs, overrideDurMs = lastDurMs, includeJellyfin = false)
                host.stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = lastPosMs.takeIf { it > 0L }, isPaused = true)
                StreamCapacity.device.release(castCapacityOwner)
                ViewerTransport.remoteCastClosed(prevAccount)
                activeCastTarget = null
            }
            pendingResumedCastRef = null
            persistActiveCastRef(null)
        }
        castController.onMediaEnded = {
            val prevTarget = activeCastTarget
            val prevAccount = castAccountForTarget(prevTarget)
            val castProg = castController.progress.value
            val endPosMs = castProg.durationMs.takeIf { it > 0L }
                ?: castProg.positionMs.takeIf { it > 0L }
            host.persistCastNonLiveProgress(markCompleted = true, includeJellyfin = false)
            host.stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = endPosMs, isPaused = true)
            StreamCapacity.device.release(castCapacityOwner)
            if (prevTarget != null) {
                ViewerTransport.remoteCastClosed(prevAccount)
            }
            activeCastTarget = null
            pendingResumedCastRef = null
            persistActiveCastRef(null)
        }
    }

    fun showCastPicker(activity: FragmentActivity, isDarkPalette: Boolean) {
        val st = ui.value
        if (st.isTvDevice || !st.cast.isSupported) return
        if (!st.cast.isConnected && !hasAcknowledgedCastWarning() &&
            !ParentalGate.allowsExternalHandoff(st.parent)
        ) {
            toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        castController.showRoutePicker(activity, isDarkPalette)
    }

    fun handleCastVolumeKeyEvent(event: KeyEvent): Boolean {
        if (ui.value.isTvDevice || !ui.value.cast.isConnected) return false
        return castController.handleVolumeKeyEvent(event)
    }

    fun confirmCastCredentialWarning() {
        if (!host.isHostForeground()) return
        if (!ParentalGate.allowsExternalHandoff(ui.value.parent)) {
            cancelCastCredentialWarning()
            toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val target = pendingCastTarget
        val startPos = pendingCastStartPosMs
        if (target != null && !isTargetAllowedByRules(target, ui.value.parent)) {
            cancelCastCredentialWarning()
            host.selectSection(NavSection.SETTINGS)
            return
        }
        acknowledgeCastWarning()
        pendingCastTarget = null
        pendingCastStartPosMs = 0L
        ui.update { it.copy(showCastCredentialWarning = false) }
        if (target != null && castController.state.value.isConnected) {
            host.executeCastTarget(target, startPos)
        }
    }

    fun cancelCastCredentialWarning() {
        pendingCastTarget = null
        pendingCastStartPosMs = 0L
        ui.update { it.copy(showCastCredentialWarning = false) }
        if (activeCastTarget == null && castController.state.value.isConnectingOrConnected) {
            castController.disconnect(stopCasting = false, notifyDisconnected = false)
            ui.update { it.copy(cast = castController.state.value) }
            if (ui.value.singlePlayer.isSinglePlayerOpen) {
                if (host.hasSlot0()) {
                    host.resumeSinglePlayerIfPaused()
                } else {
                    playback.closeSinglePlayer()
                }
            }
        }
    }

    fun toggleCastPlayPause() {
        if (ui.value.cast.isConnected) castController.togglePlayPause()
    }

    fun seekCastRelative(deltaMs: Long) {
        if (ui.value.cast.isConnected) castController.seekRelative(deltaMs)
    }

    fun seekCastTo(positionMs: Long) {
        if (ui.value.cast.isConnected) castController.seekTo(positionMs)
    }

    fun adjustCastVolume(delta: Double) {
        if (ui.value.cast.isConnected) castController.adjustVolume(delta)
    }

    fun setCastVolume(volume: Double) {
        if (ui.value.cast.isConnected) castController.setVolume(volume)
    }

    fun toggleCastMute() {
        if (ui.value.cast.isConnected) castController.toggleMute()
    }

    fun openCastRemotePlayer() {
        val st = ui.value
        if (st.isTvDevice || !st.cast.isConnected) return
        if (st.singlePlayer.isSinglePlayerOpen) return
        val target = activeCastTarget
        if (target != null) {
            host.commitCastSinglePlayerState(target, recordRecents = false)
        } else {
            ui.update { cur ->
                cur.copy(
                    singlePlayer = ActivePlaybackState(
                        isSinglePlayerOpen = true,
                        title = cur.cast.activeTitle,
                        subtitle = cur.cast.activeSubtitle,
                        isLiveStream = cur.cast.isLive,
                        isBuffering = false,
                        aspectMode = cur.singlePlayer.aspectMode,
                    ),
                )
            }
        }
        host.updateScoreAlertPolling()
    }

    fun disconnectCast() {
        val prevTarget = activeCastTarget
        val prevAccount = castAccountForTarget(prevTarget)
        val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
        host.persistCastNonLiveProgress(includeJellyfin = false)
        host.stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = castPosMs, isPaused = true)
        castLoadJob?.cancel()
        castLoadJob = null
        castToLocalHandoffJob?.cancel()
        castToLocalHandoffJob = null
        activeCastTarget = null
        pendingCastTarget = null
        pendingCastStartPosMs = 0L
        pendingResumedCastRef = null
        persistActiveCastRef(null)
        StreamCapacity.device.release(castCapacityOwner)
        if (prevTarget != null) {
            ViewerTransport.remoteCastClosed(prevAccount)
        }
        castController.disconnect(stopCasting = true, notifyDisconnected = false)
        ui.update { it.copy(cast = castController.state.value, showCastCredentialWarning = false) }
        host.clearSleepTimer()
        if (ui.value.singlePlayer.isSinglePlayerOpen) {
            if (prevTarget == null && host.hasSlot0()) {
                host.resumeSinglePlayerIfPaused()
            } else if (!host.hasActivePlayback()) {
                playback.closeSinglePlayer()
            }
        }
    }

    fun stopCastingForPreemption() {
        val prevTarget = activeCastTarget
        val prevAccount = castAccountForTarget(prevTarget)
        val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
        host.persistCastNonLiveProgress(includeJellyfin = false)
        host.stopActiveJellyfinSessionIfNeeded(target = prevTarget, posMs = castPosMs, isPaused = true)
        castLoadJob?.cancel()
        castLoadJob = null
        activeCastTarget = null
        pendingResumedCastRef = null
        persistActiveCastRef(null)
        StreamCapacity.device.release(castCapacityOwner)
        castController.stopRemoteMedia()
        if (prevTarget != null) {
            ViewerTransport.remoteCastClosed(prevAccount)
        }
        toasts.showToast(strings.str(VmStringKey.CAST_PAUSED_FOR_RECORDING))
    }

    fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean {
        val chPrefs = ui.value.channelPrefs
        return when (target) {
            is ActivePlaybackTarget.LiveChannel -> host.allowsChannelWithPrefs(target.channel, rules, chPrefs)
            is ActivePlaybackTarget.CatchupProgram -> host.allowsChannelWithPrefs(target.channel, rules, chPrefs) && !(rules.restricted && rules.lockReplays)
            is ActivePlaybackTarget.ReplayVod -> !(rules.restricted && rules.lockReplays)
            is ActivePlaybackTarget.IptvVodItem -> !(rules.restricted && rules.lockReplays) &&
                ParentalGate.allowsVodCategory(target.item.categoryName, rules)
            is ActivePlaybackTarget.JellyfinItemTarget -> !(rules.restricted && rules.lockReplays) &&
                ParentalGate.allowsVodCategory(target.item.libraryViewName, rules)
            null -> !rules.restricted
        }
    }

    /** The cast half of the VM's onCleared: release the capacity lease, then the Cast SDK. */
    override fun onCleared() {
        StreamCapacity.device.release(castCapacityOwner)
        castController.release()
    }
}
