package com.dialbird.app.vm

import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastArchiveWindow
import com.dialbird.app.cast.CastPlexPosition
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastLease
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.CastTargetRef
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.recording.ProviderQuota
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    fun bindCastProgressOwner(profileId: String?) {}
    fun persistCastNonLiveProgress(
        markCompleted: Boolean = false,
        overridePosMs: Long? = null,
        overrideDurMs: Long? = null,
        includeJellyfin: Boolean = true,
    )
    fun persistCastNonLiveProgressWithPlexState(
        markCompleted: Boolean = false,
        overridePosMs: Long? = null,
        overrideDurMs: Long? = null,
        includeJellyfin: Boolean = true,
        plexStopped: Boolean = false,
        plexPaused: Boolean = false,
    ) = persistCastNonLiveProgress(markCompleted, overridePosMs, overrideDurMs, includeJellyfin)
    fun isTargetAllowedByHost(target: ActivePlaybackTarget, rules: ParentRules): Boolean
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
    /** `M55`: Advances an active multi-part Plex cast to the next part starting at [nextTitleStartMs]. */
    fun advanceCastToNextPlexPart(target: ActivePlaybackTarget.PlexItemTarget, nextTitleStartMs: Long): Boolean = false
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
    private val castProgressIntervalMs: Long = 10_000L,
    private val castLease: CastLease = CastLease.device,
) : DomainController(parent) {
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val castProgress: StateFlow<CastPlaybackProgress> = castController.progress
    private var castControllerWired = false
    private var castProgressTickerJob: Job? = null
    var activeCastTarget: ActivePlaybackTarget? = null
    private var activeCastTargetRef: CastTargetRef? = null
    var pendingCastTarget: ActivePlaybackTarget? = null
    var pendingCastStartPosMs: Long = 0L
    var pendingResumedCastRef: CastTargetRef? = null
    /** Launched by the VM's executeCastTarget (on viewModelScope); stored here with the session. */
    var castLoadJob: Job? = null
    /** Launched by the VM's playCastTargetLocally (on viewModelScope); stored here with the session. */
    var castToLocalHandoffJob: Job? = null
    val castCapacityOwner: Any get() = castLease.owner

    fun acquireCastLease(quota: ProviderQuota): Boolean =
        castLease.acquire(this, quota) { stopCastingForPreemption() }

    fun releaseCastLease() = castLease.release(this)

    private fun MainUiState.quotaFor(id: String) =
        ProviderQuota.forSource(id, sources, multiViewBudget.accountBySource)

    fun updateActiveCastTarget(target: ActivePlaybackTarget?, ref: CastTargetRef?) {
        activeCastTarget = target
        activeCastTargetRef = ref
        host.bindCastProgressOwner(ref?.localOwnerProfileId)
        persistActiveCastRef(ref)
        syncCastProgressTicker(target)
    }

    // M57: Periodically persist non-live cast progress (Continue Watching + Jellyfin/Plex timelines)
    // every 10 s while connected so process death during a cast never loses the whole movie.
    private fun syncCastProgressTicker(target: ActivePlaybackTarget?) {
        castProgressTickerJob?.cancel()
        castProgressTickerJob = null
        if (target == null || target is ActivePlaybackTarget.LiveChannel || castProgressIntervalMs <= 0L) return
        castProgressTickerJob = scope.launch {
            while (isActive) {
                delay(castProgressIntervalMs)
                val curTarget = activeCastTarget
                if (curTarget == null || curTarget is ActivePlaybackTarget.LiveChannel) break
                val st = castController.state.value
                if (!st.isConnected) break
                // Only Plex and Jellyfin hold a server session that a silent pause would end.
                val reportsWhilePaused = curTarget is ActivePlaybackTarget.PlexItemTarget ||
                    curTarget is ActivePlaybackTarget.JellyfinItemTarget
                if ((!st.isPaused || reportsWhilePaused) && !st.isBuffering && st.errorReason == CastErrorReason.NONE) {
                    host.persistCastNonLiveProgress(
                        markCompleted = false,
                        overridePosMs = null,
                        overrideDurMs = null,
                        includeJellyfin = true,
                    )
                }
            }
        }
    }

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

    internal fun castWarningScopeKey(
        state: MainUiState = ui.value,
        device: com.dialbird.app.cast.CastSessionUiState = castController.state.value,
    ): String? {
        val profileId = state.activeProfile.id.ifBlank { com.dialbird.app.data.db.UserProfileEntity.DEFAULT_ID }
        val receiverId = device.deviceId.trim().ifBlank { castController.currentDeviceId()?.trim().orEmpty() }
        if (receiverId.isEmpty()) return null
        return "$profileId|$receiverId"
    }

    fun hasAcknowledgedCastWarning(): Boolean {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!ParentalGate.allowsExternalHandoff(effRules)) return false
        val scopeKey = castWarningScopeKey(st, castController.state.value) ?: return false
        return prefs.isCastWarningAcknowledged(scopeKey)
    }

    fun acknowledgeCastWarning() {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!ParentalGate.allowsExternalHandoff(effRules)) return
        val scopeKey = castWarningScopeKey(st, castController.state.value) ?: return
        prefs.acknowledgeCastWarning(scopeKey)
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
            is ActivePlaybackTarget.PlexItemTarget -> return "plex"
            is ActivePlaybackTarget.LocalMediaItem,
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
            localArchive = CastArchiveWindow(
                endEpochSec = target.program.providerEndEpochSec(),
                catchupId = target.program.catchupId,
                contentRating = target.program.contentRating,
                displayOffsetSec = target.program.startEpochSec - target.program.providerStartEpochSec(),
                manual = target.isManualArchive,
            ),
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
        is ActivePlaybackTarget.PlexItemTarget -> CastTargetRef(
            type = "plex",
            sourceId = "plex",
            vodItemId = target.item.ratingKey,
            localPlexPosition = ui.value.plex.let { px ->
                CastPlexPosition(
                    serverId = px.serverMachineId,
                    user = px.activeHomeUserUuid.ifBlank { px.username },
                    partId = target.plan.partSpan?.partId ?: target.plan.activePartId,
                    span = target.plan.partSpan,
                )
            },
        )
        is ActivePlaybackTarget.LocalMediaItem -> CastTargetRef(
            type = "local_media",
            sourceId = "local_media",
            vodItemId = target.editionId,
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
                val ch = byId[ref.channelId]?.takeIf { it.sourceId == ref.sourceId } ?: return null
                val program = ref.restoreProgram(
                    guide = st.epgByChannelId[ch.channelId].orEmpty(),
                    tvgIdLower = ch.tvgIdLower,
                    title = st.cast.activeTitle.ifBlank { ch.title },
                ) ?: return null
                ActivePlaybackTarget.CatchupProgram(
                    channel = ch,
                    program = program,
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
                val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
                val targetId = ref.vodEpisodeId.ifBlank { ref.vodItemId }
                val matched = host.findResidentIptvVodMatch(st, targetId)?.takeIf { (item, episode) ->
                    item.sourceId == ref.sourceId && item.id == ref.vodItemId &&
                        (episode?.id ?: "") == ref.vodEpisodeId
                }
                if (matched != null) {
                    ActivePlaybackTarget.IptvVodItem(item = matched.first, episode = matched.second)
                } else if (effRules.restricted || !st.activeProfile.allowedGroupsJson.isNullOrBlank()) {
                    null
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
                val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
                val jf = st.jellyfin
                val matched = listOf(jf.resumeItems, jf.nextUpItems, jf.latestItems, jf.browseItems, jf.detailEpisodes)
                    .asSequence()
                    .flatten()
                    .firstOrNull { it.id == ref.vodItemId }
                    ?: jf.selectedDetailItem?.takeIf { it.id == ref.vodItemId }
                    ?: if (effRules.restricted || !st.activeProfile.allowedGroupsJson.isNullOrBlank()) {
                        return null
                    } else {
                        JellyfinItem(
                            id = ref.vodItemId,
                            name = st.cast.activeTitle.ifBlank { ref.vodItemId },
                            type = "Movie",
                        )
                    }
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
            "plex" -> {
                if (!st.enabledModules.plex || !st.plex.isConfigured || ref.vodItemId.isBlank()) return null
                val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
                val px = st.plex
                val matched = sequenceOf(
                    px.hubs.asSequence().flatMap { it.items.asSequence() },
                    px.sectionItems.asSequence(),
                    px.searchResults.asSequence(),
                    px.detailChildren.asSequence(),
                    listOfNotNull(px.detailItem).asSequence(),
                ).flatten().firstOrNull { it.ratingKey == ref.vodItemId }
                    ?: if (effRules.restricted || !st.activeProfile.allowedGroupsJson.isNullOrBlank()) {
                        return null
                    } else {
                        PlexMediaItem(
                            ratingKey = ref.vodItemId,
                            key = "/library/metadata/${ref.vodItemId}",
                            type = "movie",
                            title = st.cast.activeTitle.ifBlank { ref.vodItemId },
                        )
                    }
                val position = ref.localPlexPosition ?: return null
                if (ref.localOwnerProfileId != st.activeProfile.id ||
                    !position.isValidFor(px.serverMachineId, px.activeHomeUserUuid.ifBlank { px.username })
                ) return null
                // A full library entry can reject a stale or replaced version. Sparse
                // search results can instead use the verified sender clock until playback replans.
                val span = position.span
                val parts = matched.media.flatMap { it.parts }
                if (parts.isNotEmpty()) {
                    val part = parts.firstOrNull { it.id == position.partId }
                    if (position.partId != null && part == null) return null
                    val resolved = com.dialbird.app.plex.PlexPartSpan.resolve(matched, part, null)
                    if (resolved != null && resolved != span) return null
                    if (span == null && matched.media.any { it.parts.size > 1 && (part == null || part in it.parts) }) return null
                }
                ActivePlaybackTarget.PlexItemTarget(
                    item = matched,
                    plan = PlexPlaybackPlan(
                        ratingKey = matched.ratingKey,
                        sessionIdentifier = "",
                        playbackMode = PlexPlaybackMode.AUTO,
                        routeTier = px.activeRouteTier ?: PlexRouteTier.LAN_HTTP,
                        primaryUrl = "",
                        apiBaseUrl = px.activeBaseUrl,
                        activePartId = position.partId,
                        partSpan = span,
                        owner = com.dialbird.app.plex.PlexSessionOwner(
                            profileId = st.activeProfile.id,
                            homeUserUuid = px.activeHomeUserUuid.trim(),
                            serverMachineId = px.serverMachineId.trim(),
                        ),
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
            releaseCastLease()
            updateActiveCastTarget(null, null)
            pendingResumedCastRef = null
            return
        }
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!ParentalGate.allowsExternalHandoff(effRules)) {
            disconnectCast()
            return
        }
        val remoteHash = castController.currentRemoteContentHash().orEmpty()
        val directRef = (explicitRef ?: castController.currentRemoteTargetRef())?.takeIf { candidate ->
            if (remoteHash.isNotEmpty()) {
                candidate.contentHash.isNotEmpty() && candidate.contentHash == remoteHash
            } else {
                candidate.contentHash.isEmpty()
            }
        }
        val localRef = if (remoteHash.isNotEmpty()) {
            loadPersistedCastRefForSession(castController.currentSessionId())?.takeIf { saved ->
                saved.contentHash.isNotEmpty() && saved.contentHash == remoteHash
            }
        } else {
            null
        }
        val ref = (directRef ?: localRef)?.withVerifiedLocalData(localRef)
        if (ref == null) {
            // Receiver is playing unverified/external media: clear any stale Dialbird ref & capacity lease,
            // and fail closed under parental controls.
            releaseCastLease()
            updateActiveCastTarget(null, null)
            pendingResumedCastRef = null
            if (effRules.restricted) {
                disconnectCast()
            }
            return
        }
        if (effRules.restricted && ref.type in setOf("replay", "vod", "jellyfin", "plex") && effRules.lockReplays) {
            disconnectCast()
            return
        }
        // M54: On a transient Wi-Fi drop (onSessionResumed) where our rich in-memory activeCastTarget
        // still matches the verified receiver ref (loadNonce + contentHash), keep the rich target
        // instead of overwriting it with a blank-id stub from resolveCastTargetFromRef().
        val existingTarget = activeCastTarget
        val existingRef = activeCastTargetRef
        val sameInMemoryTarget = existingTarget != null &&
            existingRef != null &&
            ref.loadNonce.isNotEmpty() &&
            existingRef.loadNonce == ref.loadNonce &&
            existingRef.receiverRef() == ref.receiverRef()
        val resolved = if (sameInMemoryTarget) {
            existingTarget
        } else {
            resolveCastTargetFromRef(ref)
        }
        if (resolved == null) {
            if (effRules.restricted && st.hasLoadedCatalog) {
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
            is ActivePlaybackTarget.PlexItemTarget -> "plex"
            is ActivePlaybackTarget.LocalMediaItem -> {
                disconnectCast()
                return
            }
        }
        val quota = st.quotaFor(sourceId)
        if (!acquireCastLease(quota)) {
            stopCastingForPreemption()
            return
        }
        updateActiveCastTarget(resolved, ref)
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
        castLease.attach(this)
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
        // M180: If CastContext was initialized because of a persisted session ref from a prior
        // process death and no session is actually connected, clear the stale ref so future cold
        // starts keep H09 lazy-init intact.
        castController.onInitializedWithoutConnectedSession = {
            val previousSession = prefs.lastCastSessionId()
            val previousRef = prefs.lastCastRefJson()
            if (previousRef != null) scope.launch {
                // CastContext initialization can precede onSessionResuming.
                delay(30_000L)
                if (activeCastTarget == null && !castController.state.value.isConnectingOrConnected &&
                    previousSession == prefs.lastCastSessionId() && previousRef == prefs.lastCastRefJson()
                ) {
                    prefs.clearLastCastRef()
                }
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
            } else if (!ParentalGate.allowsExternalHandoff(ui.value.effectiveParentRules)) {
                if (isResume) {
                    updateActiveCastTarget(null, null)
                }
                cancelCastCredentialWarning()
                toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            } else {
                if (isResume) {
                    updateActiveCastTarget(null, null)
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
                    isResume && !host.hasSlot0() -> {
                        // Receiver is idle and no local player can be handed off.
                        prefs.clearLastCastRef()
                        if (ui.value.singlePlayer.isSinglePlayerOpen) playback.closeSinglePlayer()
                    }
                    currentLocal != null && ui.value.singlePlayer.isSinglePlayerOpen -> {
                        val rawPosMs = playback.slot0PositionMs()?.takeIf { it > 0L } ?: 0L
                        // M55: Always pass title time to requestCastForTarget for multi-part Plex titles.
                        val posMs = when (currentLocal) {
                            is ActivePlaybackTarget.LiveChannel -> 0L
                            is ActivePlaybackTarget.PlexItemTarget -> currentLocal.plan.partSpan?.titleTime(rawPosMs) ?: rawPosMs
                            else -> rawPosMs
                        }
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
            teardownRemotePlayback(
                target = prevTarget,
                overridePosMs = lastPosMs,
                overrideDurMs = lastDurMs,
                plexStopped = true,
                cancelLoadJob = true,
                cancelHandoffJob = true,
                clearPendingTarget = true,
                alwaysPersistAndRelease = true,
            )
            host.clearSleepTimer()
            ui.update { it.copy(cast = castController.state.value, showCastCredentialWarning = false) }
            restoreLocalPlaybackAfterCastDisconnect(prevTarget)
        }
        castController.onMediaError = { reason ->
            val prevTarget = activeCastTarget
            val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
            // M146: On SESSION_START_FAILED, clear pendingCastTarget and reopen it locally instead of
            // leaving a stale target parked for the next Cast connect.
            val isSessionStartFailed = reason == CastErrorReason.SESSION_START_FAILED
            teardownRemotePlayback(
                target = prevTarget,
                jellyfinPosMs = castPosMs,
                plexStopped = true,
                clearPendingTarget = isSessionStartFailed,
            )
            val msg = when (reason) {
                CastErrorReason.NETWORK_UNREACHABLE -> strings.str(VmStringKey.CAST_ERR_NETWORK)
                CastErrorReason.UNSUPPORTED_FORMAT_OR_HEADERS -> strings.str(VmStringKey.CAST_ERR_FORMAT_OR_HEADERS)
                CastErrorReason.SESSION_START_FAILED -> strings.str(VmStringKey.CAST_ERR_SESSION_FAILED)
                CastErrorReason.LOAD_FAILED, CastErrorReason.NONE -> strings.str(VmStringKey.CAST_ERR_LOAD_FAILED)
            }
            toasts.showToast(msg)
            if (isSessionStartFailed && prevTarget == null) {
                restoreLocalPlaybackAfterCastDisconnect(null)
            }
        }
        castController.onMediaCanceled = { lastPosMs, lastDurMs ->
            teardownRemotePlayback(
                target = activeCastTarget,
                overridePosMs = lastPosMs,
                overrideDurMs = lastDurMs,
                plexStopped = true,
            )
        }
        castController.onMediaEnded = {
            val curTarget = activeCastTarget
            val plexTarget = curTarget as? ActivePlaybackTarget.PlexItemTarget
            val span = plexTarget?.plan?.partSpan
            val castProg = castController.progress.value
            val durationMs = castProg.durationMs.takeIf { it > 0L } ?: span?.durationMs ?: 0L
            if (castProg.positionMs > 0L && durationMs > 0L &&
                !UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(castProg.positionMs, durationMs, ui.value.watchedThresholdPercent)
            ) {
                teardownRemotePlayback(
                    target = curTarget,
                    overridePosMs = castProg.positionMs,
                    overrideDurMs = castProg.durationMs,
                    plexStopped = true,
                    alwaysPersistAndRelease = true,
                )
            } else if (plexTarget != null && span != null && span.endMs < span.totalMs) {
                // M55: Part 1..N-1 of a multi-part Plex movie ended — never mark the movie watched;
                // persist intermediate progress and advance the cast to the next part.
                host.persistCastNonLiveProgressWithPlexState(
                    markCompleted = false,
                    overridePosMs = span.durationMs,
                    overrideDurMs = span.durationMs,
                    includeJellyfin = false,
                    plexStopped = false,
                    plexPaused = false,
                )
                if (!host.advanceCastToNextPlexPart(plexTarget, nextTitleStartMs = span.endMs)) {
                    onPlexPartAdvanceFailed(plexTarget)
                }
            } else {
                val endPosMs = castProg.durationMs.takeIf { it > 0L }
                    ?: castProg.positionMs.takeIf { it > 0L }
                teardownRemotePlayback(
                    target = curTarget,
                    markCompleted = true,
                    jellyfinPosMs = endPosMs,
                    alwaysPersistAndRelease = true,
                )
            }
        }
    }

    fun showCastPicker(activity: FragmentActivity, isDarkPalette: Boolean) {
        val st = ui.value
        if (st.isTvDevice || !st.cast.isSupported) return
        if (!st.cast.isConnected && !ParentalGate.allowsExternalHandoff(st.effectiveParentRules)) {
            toasts.showToast(strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        // M145: Clear any stale pending channel from an earlier dismissed picker when DISCONNECTED
        // (preserve pendingCastTarget while CONNECTING so in-flight routing completes).
        if (st.cast.connectionState == com.dialbird.app.cast.CastConnectionState.DISCONNECTED) {
            pendingCastTarget = null
            pendingCastStartPosMs = 0L
        }
        castController.showRoutePicker(activity, isDarkPalette)
    }

    fun handleCastVolumeKeyEvent(event: KeyEvent): Boolean {
        if (ui.value.isTvDevice || !ui.value.cast.isConnected) return false
        return castController.handleVolumeKeyEvent(event)
    }

    fun confirmCastCredentialWarning() {
        if (!host.isHostForeground()) return
        if (!ParentalGate.allowsExternalHandoff(ui.value.effectiveParentRules)) {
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

    private fun restoreLocalPlaybackAfterCastDisconnect(prevTarget: ActivePlaybackTarget?) {
        if (ui.value.singlePlayer.isSinglePlayerOpen) {
            if (prevTarget == null && host.hasSlot0()) {
                host.resumeSinglePlayerIfPaused()
            } else if (!host.hasActivePlayback()) {
                playback.closeSinglePlayer()
            }
        }
    }

    private fun teardownRemotePlayback(
        target: ActivePlaybackTarget?,
        markCompleted: Boolean = false,
        overridePosMs: Long? = null,
        overrideDurMs: Long? = null,
        jellyfinPosMs: Long? = overridePosMs?.takeIf { it > 0L },
        plexStopped: Boolean = false,
        plexPaused: Boolean = false,
        cancelLoadJob: Boolean = false,
        cancelHandoffJob: Boolean = false,
        clearPendingTarget: Boolean = false,
        stopRemoteMediaFirst: Boolean = false,
        disconnectDevice: Boolean = false,
        alwaysPersistAndRelease: Boolean = false,
    ) {
        val prevAccount = castAccountForTarget(target)
        if (target != null || alwaysPersistAndRelease) {
            host.persistCastNonLiveProgressWithPlexState(
                markCompleted = markCompleted,
                overridePosMs = overridePosMs,
                overrideDurMs = overrideDurMs,
                includeJellyfin = false,
                plexStopped = plexStopped,
                plexPaused = plexPaused,
            )
            host.stopActiveJellyfinSessionIfNeeded(target = target, posMs = jellyfinPosMs, isPaused = true)
        }
        if (cancelLoadJob) {
            castLoadJob?.cancel()
            castLoadJob = null
        }
        if (cancelHandoffJob) {
            castToLocalHandoffJob?.cancel()
            castToLocalHandoffJob = null
        }
        updateActiveCastTarget(null, null)
        if (clearPendingTarget) {
            pendingCastTarget = null
            pendingCastStartPosMs = 0L
        }
        pendingResumedCastRef = null
        if (target != null || alwaysPersistAndRelease) {
            releaseCastLease()
        }
        if (stopRemoteMediaFirst) {
            castController.stopRemoteMedia()
        }
        if (disconnectDevice) {
            castController.disconnect(stopCasting = true, notifyDisconnected = false)
        }
        if (target != null) {
            ViewerTransport.remoteCastClosed(prevAccount)
        }
    }

    fun disconnectCast() {
        val prevTarget = activeCastTarget
        val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
        teardownRemotePlayback(
            target = prevTarget,
            jellyfinPosMs = castPosMs,
            plexStopped = true,
            cancelLoadJob = true,
            cancelHandoffJob = true,
            clearPendingTarget = true,
            disconnectDevice = true,
            alwaysPersistAndRelease = true,
        )
        ui.update { it.copy(cast = castController.state.value, showCastCredentialWarning = false) }
        host.clearSleepTimer()
        restoreLocalPlaybackAfterCastDisconnect(prevTarget)
    }

    fun stopCastingForPreemption() {
        val prevTarget = activeCastTarget
        val castPosMs = castController.progress.value.positionMs.takeIf { it > 0L }
        teardownRemotePlayback(
            target = prevTarget,
            jellyfinPosMs = castPosMs,
            plexPaused = true,
            cancelLoadJob = true,
            stopRemoteMediaFirst = true,
            alwaysPersistAndRelease = true,
        )
        toasts.showToast(strings.str(VmStringKey.CAST_PAUSED_FOR_RECORDING))
    }

    fun isTargetAllowedByRules(target: ActivePlaybackTarget?, rules: ParentRules): Boolean =
        if (target == null) !ParentalGate.effectiveRules(rules, ui.value.activeProfile).restricted
        else host.isTargetAllowedByHost(target, rules)

    fun onPlexPartAdvanceFailed(target: ActivePlaybackTarget.PlexItemTarget) {
        if (activeCastTarget !== target) return
        val span = target.plan.partSpan ?: return
        teardownRemotePlayback(
            target = target,
            overridePosMs = span.durationMs,
            overrideDurMs = span.durationMs,
            plexStopped = true,
            alwaysPersistAndRelease = true,
        )
    }

    /** The cast half of the VM's onCleared: hand over or release the capacity lease, then release the Cast SDK. */
    override fun onCleared() {
        super.onCleared()
        castProgressTickerJob?.cancel()
        castProgressTickerJob = null
        // The receiver keeps streaming without us, so a running cast must keep its connection counted.
        val ref = activeCastTargetRef ?: pendingResumedCastRef
        castLease.detach(
            controller = this,
            fallbackQuota = ref?.let { ui.value.quotaFor(it.sourceId) },
            onSessionEnded = prefs::clearLastCastRef,
        ) { onFinished ->
            if (ref != null && castController.state.value.isConnectingOrConnected) {
                castController.watchUnattended(ref, onFinished)
            } else {
                null
            }
        }
        castController.release()
    }
}
