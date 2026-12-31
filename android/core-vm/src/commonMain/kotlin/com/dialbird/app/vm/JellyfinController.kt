package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinDiscoveredServer
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vm.jellyfin.JellyfinAuthDelegate
import com.dialbird.app.vm.jellyfin.JellyfinControllerContext
import com.dialbird.app.vm.jellyfin.JellyfinLibraryDelegate
import com.dialbird.app.vm.jellyfin.JellyfinPlaybackSessionDelegate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/** What the Jellyfin domain needs from the rest of MainViewModel. Never called from construction. */
interface JellyfinHost {
    fun isHostForeground(): Boolean
    val activeCastTarget: ActivePlaybackTarget?
    val pendingCastTarget: ActivePlaybackTarget?
    /** castController.progress.value.positionMs */
    fun castPositionMs(): Long
    /** playerPool.getSlot(0)?.player?.playbackState */
    fun slot0Status(): SlotPlaybackStatus?
    fun refreshActiveConfiguredSecrets()
    fun cancelCastCredentialWarning()
    fun disconnectCast()
    /** Gives back the tuners of the account that is about to be signed out, and turns its live TV off. */
    suspend fun closeLiveTv() {}
    /** Called after the same account signed in again. */
    fun refreshLiveTv() {}
    /** MainViewModel.openJellyfinPlayback (the player core stays in the VM). */
    fun openJellyfinPlayback(
        item: JellyfinItem,
        nextEpisode: JellyfinItem?,
        episodeQueue: List<JellyfinItem>,
        startOver: Boolean,
        forceTranscode: Boolean,
        overrideStartPositionMs: Long,
    )
}

/**
 * Jellyfin domain coordinator delegating authentication/session management, library browsing/search,
 * and playback session/segment/progress reporting to focused internal delegates under
 * `com.dialbird.app.vm.jellyfin`. Preserves the full public API and generation/mutex contracts.
 */
class JellyfinController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: JellyfinHost,
    private val playback: PlaybackHost,
    private val platform: JellyfinPlatform,
    private val secretStore: JellyfinSecretStore,
    private val configMutex: Mutex,
    private val toasts: ToastController,
    private val strings: Strings,
    private val clientFactory: () -> JellyfinClient = { JellyfinClient() },
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val prefs: PreferencesStore? = null,
    private val dbProvider: (() -> DialbirdDatabase)? = null,
    private val serverDiscovery: suspend () -> List<JellyfinDiscoveredServer> = { JellyfinClient.discoverServersAsync() },
) : DomainController(parent) {

    private val ctx = JellyfinControllerContext(
        scope = scope,
        ui = ui,
        host = host,
        playback = playback,
        platform = platform,
        secretStore = secretStore,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        clientFactory = clientFactory,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        prefs = prefs,
        dbProvider = dbProvider,
        serverDiscovery = serverDiscovery,
    )

    private val libraryDelegate = JellyfinLibraryDelegate(ctx)
    private val playbackDelegate = JellyfinPlaybackSessionDelegate(ctx)
    private val authDelegate = JellyfinAuthDelegate(
        safeReportPosition = playbackDelegate::resolveSafeReportPositionMs,
        ctx = ctx,
        onCancelNonAuthJobs = {
            libraryDelegate.cancelAllJobs()
            playbackDelegate.cancelAllJobs()
        },
        onReportStopped = playbackDelegate::reportStoppedForRestore,
    )

    var jellyfinHomeStale: Boolean
        get() = ctx.jellyfinHomeStale
        set(value) {
            ctx.jellyfinHomeStale = value
        }

    /**
     * Launched by MainViewModel.openJellyfinPlayback on [playbackPlanScope] (this controller's
     * scope, so the controller owns it); cancelled here by [cancelPendingJellyfinPlaybackPlan].
     */
    var jellyfinPlaybackPlanJob: Job?
        get() = ctx.jellyfinPlaybackPlanJob
        set(value) {
            ctx.jellyfinPlaybackPlanJob = value
        }

    /**
     * Adds a late season list to the item already playing. Backgrounding does not cancel it, because
     * picture-in-picture keeps that item playing; see [cancelPendingEpisodeQueue].
     */
    var jellyfinEpisodeQueueJob: Job?
        get() = ctx.jellyfinEpisodeQueueJob
        set(value) {
            ctx.jellyfinEpisodeQueueJob = value
        }

    /** The scope openJellyfinPlayback launches [jellyfinPlaybackPlanJob] on. */
    val playbackPlanScope: CoroutineScope get() = scope
    val jellyfinPlaybackPlanGen: VmAtomicLong get() = ctx.jellyfinPlaybackPlanGen
    val jellyfinSessionGen: VmAtomicLong get() = ctx.jellyfinSessionGen
    val jellyfinCredentialGen: VmAtomicLong get() = ctx.jellyfinCredentialGen
    val jellyfinAuthAttemptGen: VmAtomicLong get() = ctx.jellyfinAuthAttemptGen

    var jellyfinBackgroundResumePosMs: Long
        get() = ctx.jellyfinBackgroundResumePosMs
        set(value) {
            ctx.jellyfinBackgroundResumePosMs = value
        }

    internal var searchDebounceMs: Long
        get() = libraryDelegate.searchDebounceMs
        set(value) {
            libraryDelegate.searchDebounceMs = value
        }

    init {
        hydrateSkipSegmentMode()
    }

    /** The current client, or null when none has been created since the last disconnect/restore. */
    val client: JellyfinClient? get() = ctx.jellyfinClientInstance

    val activeMediaSegments: List<JellyfinMediaSegment>
        get() = playbackDelegate.activeMediaSegments

    fun activeSkipSegment(positionMs: Long): JellyfinMediaSegment? =
        playbackDelegate.activeSkipSegment(positionMs)

    fun hydrateSkipSegmentMode() = playbackDelegate.hydrateSkipSegmentMode()

    fun setSkipSegmentMode(mode: JellyfinSkipSegmentMode) =
        playbackDelegate.setSkipSegmentMode(mode)

    /** Convenience helper using the active Jellyfin playback target & stored server URL. */
    fun buildActiveTrickplayTileSpec(positionMs: Long): JellyfinTrickplayTileSpec? =
        playbackDelegate.buildActiveTrickplayTileSpec(positionMs)

    /** Evaluates auto-skip at a single discrete playback position callback (no polling loop). */
    fun evaluateAutoSkipAtPosition(
        positionMs: Long,
        seekTo: (Long) -> Unit,
    ): JellyfinMediaSegment? = playbackDelegate.evaluateAutoSkipAtPosition(positionMs, seekTo)

    // ---- Cross-domain entry points ----

    /** LanHost.configureJellyfin: the phone setup page submitted server + credentials. */
    suspend fun configureJellyfinFromLan(serverUrl: String, username: String, password: String): String =
        authDelegate.configureJellyfinFromLan(serverUrl, username, password)

    /** Parental lock (restricted): abandon any in-flight sign-in. */
    fun cancelAuthForRestriction() = authDelegate.cancelAuthForRestriction()

    /** Parental lock (replays locked or groups set): drop browse/detail work and mark home stale. */
    fun invalidateBrowseForRestriction() = libraryDelegate.invalidateBrowseForRestriction()

    /** Cast handoff: stop the local progress heartbeat without reporting. */
    fun cancelProgressHeartbeat() = playbackDelegate.cancelProgressHeartbeat()

    fun recordSessionStartPosition(playSessionId: String, requestedStartPosMs: Long) =
        playbackDelegate.recordSessionStartPosition(playSessionId, requestedStartPosMs)

    fun currentSessionStartPositionMs(playSessionId: String): Long? =
        playbackDelegate.currentSessionStartPositionMs(playSessionId)

    internal fun resolveSafeReportPositionMs(playSessionId: String, observedPosMs: Long?): Long? =
        playbackDelegate.resolveSafeReportPositionMs(playSessionId, observedPosMs)

    /**
     * Backup restore with a new Jellyfin config: cancel every Jellyfin job and detach the
     * current client. Returns the old client so the caller can report/clear it.
     */
    fun swapClientForRestore(): JellyfinClient? {
        authDelegate.cancelAllJobs()
        libraryDelegate.cancelAllJobs()
        playbackDelegate.cancelAllJobs()
        ctx.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val oldJfClient = ctx.jellyfinClientInstance
        ctx.jellyfinClientInstance = null
        return oldJfClient
    }

    /** Backup restore: report the previous session stopped once (de-duplicated), then clear the old client. */
    fun reportStoppedForRestore(
        oldJfClient: JellyfinClient,
        previousJellyfinForStop: JellyfinConfig,
        prevJfTarget: ActivePlaybackTarget.JellyfinItemTarget,
        prevJfPosMs: Long,
        devName: String,
    ) = playbackDelegate.reportStoppedForRestore(
        oldJfClient = oldJfClient,
        previousJellyfinForStop = previousJellyfinForStop,
        prevJfTarget = prevJfTarget,
        prevJfPosMs = prevJfPosMs,
        devName = devName,
    )

    fun getOrCreateJellyfinClient(): JellyfinClient = ctx.getOrCreateJellyfinClient()

    fun jellyfinDeviceName(): String = ctx.jellyfinDeviceName()

    fun jellyfinConfigToUiState(cfg: JellyfinConfig, prev: JellyfinUiState = JellyfinUiState()): JellyfinUiState =
        ctx.jellyfinConfigToUiState(cfg, prev)

    fun syncJellyfinArtworkAuth(cfg: JellyfinConfig) = ctx.syncJellyfinArtworkAuth(cfg)

    fun jellyfinServerOrigin(): ParsedHttpUrl? = ctx.jellyfinServerOrigin()

    // ---- Auth & Config ----

    /** Unauthenticated LAN replies for the sign-in form to offer; see [JellyfinAuthDelegate.discoverServers]. */
    suspend fun discoverServers(): List<JellyfinDiscoveredServer> = authDelegate.discoverServers()

    fun startJellyfinQuickConnect(rawServerUrl: String) =
        authDelegate.startJellyfinQuickConnect(rawServerUrl)

    fun cancelJellyfinQuickConnect() = authDelegate.cancelJellyfinQuickConnect()

    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) =
        authDelegate.signInJellyfinWithPassword(rawServerUrl, username, password)

    fun setJellyfinMaxBitrateBps(bitrateBps: Int) =
        authDelegate.setJellyfinMaxBitrateBps(bitrateBps)

    fun cancelPendingJellyfinPlaybackPlan() = playbackDelegate.cancelPendingJellyfinPlaybackPlan()
    internal fun cancelPlanOnly() = playbackDelegate.cancelPlanOnly()

    fun cancelPendingEpisodeQueue() = playbackDelegate.cancelPendingEpisodeQueue()

    fun loadMediaSegmentsForPlayback(itemId: String) =
        playbackDelegate.loadMediaSegmentsForPlayback(itemId)

    fun loadSeekMetadataForPlayback(target: ActivePlaybackTarget.JellyfinItemTarget) =
        playbackDelegate.loadSeekMetadataForPlayback(target)

    fun clearMediaSegments() = playbackDelegate.clearMediaSegments()

    fun disconnectJellyfin() = authDelegate.disconnectJellyfin()

    /**
     * Immediately halts all active Jellyfin jobs and clears transient UI state & artwork auth
     * when the Jellyfin module is disabled, while preserving saved credentials in [secretStore].
     */
    fun shutdownForModuleDisabled() {
        authDelegate.cancelAllJobs()
        libraryDelegate.cancelAllJobs()
        playbackDelegate.cancelAllJobs()
        ctx.jellyfinAuthAttemptGen.incrementAndGet()
        ctx.jellyfinSessionGen.incrementAndGet()
        ctx.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        ctx.jellyfinHomeStale = false
        platform.shutdownJellyfinImageLoader()
        platform.clearJellyfinArtworkAuth()
        ctx.jellyfinClientInstance?.clearCache()
        if (host.pendingCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            host.cancelCastCredentialWarning()
        }
        if (host.activeCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            host.disconnectCast()
        }
        if (playback.activeTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            playback.closeSinglePlayer()
        }
        ui.update { cur ->
            cur.copy(
                jellyfin = JellyfinUiState(sessionRevision = cur.jellyfin.sessionRevision + 1),
                selectedOnDemandSourceKey = if (cur.selectedOnDemandSourceKey == "jellyfin") "" else cur.selectedOnDemandSourceKey,
            )
        }
    }

    // ---- Library, Search & Detail ----

    fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState): String =
        libraryDelegate.resolveJellyfinViewName(item, st)

    fun loadJellyfinHome(forceRefresh: Boolean = false) =
        libraryDelegate.loadJellyfinHome(forceRefresh)

    fun selectJellyfinView(viewId: String?) = libraryDelegate.selectJellyfinView(viewId)

    fun updateJellyfinSearchQuery(query: String) = libraryDelegate.updateJellyfinSearchQuery(query)

    fun loadMoreJellyfinBrowseItems() = libraryDelegate.loadMoreJellyfinBrowseItems()

    fun retryActiveJellyfinView() = libraryDelegate.retryActiveJellyfinView()

    fun openJellyfinDetail(item: JellyfinItem) = libraryDelegate.openJellyfinDetail(item)

    fun selectJellyfinSeason(seasonId: String) = libraryDelegate.selectJellyfinSeason(seasonId)

    fun dismissJellyfinDetail() = libraryDelegate.dismissJellyfinDetail()

    // ---- Playback Progress & Lifecycle Shutdown ----

    fun onPlaybackPauseChanged(isPaused: Boolean, positionMs: Long? = null) =
        playbackDelegate.onPlaybackPauseChanged(isPaused, positionMs)

    fun reportPlaybackStart(target: ActivePlaybackTarget.JellyfinItemTarget, positionMs: Long) =
        playbackDelegate.reportPlaybackStart(target, positionMs)

    fun discardPlaybackPlan(plan: JellyfinPlaybackPlan) = playbackDelegate.discardPlaybackPlan(plan)

    suspend fun queueOfflineProgress(
        profileId: String,
        serverUrl: String,
        userId: String,
        itemId: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        serverId: String = "",
        mediaSourceId: String = "",
    ) = playbackDelegate.queueOfflineProgress(
        profileId = profileId,
        serverUrl = serverUrl,
        userId = userId,
        itemId = itemId,
        positionMs = positionMs,
        durationMs = durationMs,
        markedWatched = markedWatched,
        serverId = serverId,
        mediaSourceId = mediaSourceId,
    )

    suspend fun getOutboxConflicts(serverMachineId: String? = null): List<PlexOfflineProgressOutboxEntity> =
        playbackDelegate.getOutboxConflicts(serverMachineId)

    suspend fun getOutboxBlocked(serverMachineId: String? = null): List<PlexOfflineProgressOutboxEntity> =
        playbackDelegate.getOutboxBlocked(serverMachineId)

    suspend fun getOutboxActionable(serverMachineId: String? = null): List<PlexOfflineProgressOutboxEntity> =
        playbackDelegate.getOutboxActionable(serverMachineId)

    suspend fun resolveOutboxConflictUseLocal(entry: PlexOfflineProgressOutboxEntity): Boolean =
        playbackDelegate.resolveOutboxConflictUseLocal(entry)

    suspend fun resolveOutboxConflictUseServer(entry: PlexOfflineProgressOutboxEntity): Boolean =
        playbackDelegate.resolveOutboxConflictUseServer(entry)

    suspend fun retryBlockedOutboxEntry(entry: PlexOfflineProgressOutboxEntity): Boolean =
        playbackDelegate.retryBlockedOutboxEntry(entry)

    fun flushOfflineProgress() = playbackDelegate.flushOfflineProgress()

    fun startJellyfinProgressHeartbeat(target: ActivePlaybackTarget.JellyfinItemTarget) =
        playbackDelegate.startJellyfinProgressHeartbeat(target)

    fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = playback.activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ) = playbackDelegate.stopActiveJellyfinSessionIfNeeded(target, posMs, isPaused)

    fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
        handoffStartPositionMs: Long? = null,
    ) = playbackDelegate.reportJellyfinProgressAsync(
        plan = plan,
        positionMs = positionMs,
        isPaused = isPaused,
        isTranscoding = isTranscoding,
        stopped = stopped,
        playMethod = playMethod,
        audioStreamIndex = audioStreamIndex,
        subtitleStreamIndex = subtitleStreamIndex,
        handoffStartPositionMs = handoffStartPositionMs,
    )

    /**
     * Bounded flush of any active Jellyfin stop/transcode report; safe to invoke synchronously
     * before `parentScope.cancel()` or from [onCleared] on a non-cancelled shutdown scope.
     */
    suspend fun flushActiveSessionStops(
        isCasting: Boolean,
        activeTarget: ActivePlaybackTarget?,
        slot0PositionMs: Long?,
    ) {
        val snapshot = playbackDelegate.prepareShutdownStopSnapshot(
            isCasting = isCasting,
            activeTarget = activeTarget,
            slot0PositionMs = slot0PositionMs,
            cancelOtherJobs = {
                authDelegate.cancelAllJobs()
                libraryDelegate.cancelAllJobs()
            },
        ) ?: return
        playbackDelegate.executeShutdownStopSnapshot(snapshot)
    }

    /**
     * B5: Mark a Jellyfin movie, episode, season, or series as watched or unwatched,
     * clear any local resume position, and update visible lists in place.
     */
    suspend fun setItemWatched(item: JellyfinItem, watched: Boolean): Boolean {
        val st = ui.value
        if (!st.enabledModules.jellyfin || st.isMutationRestricted) return false
        val id = item.id.trim()
        if (id.isEmpty()) return false
        val entryProfileId = st.activeProfile.id
        val entrySessionGen = ctx.jellyfinSessionGen.get()
        fun isCurrent(): Boolean {
            val cur = ui.value
            return ctx.jellyfinSessionGen.get() == entrySessionGen &&
                cur.activeProfile.id == entryProfileId &&
                cur.enabledModules.jellyfin &&
                !cur.isMutationRestricted
        }
        val isContainer = item.type.equals("Series", ignoreCase = true) || item.type.equals("Season", ignoreCase = true)
        val loadedChildIds = if (isContainer) {
            val jf = st.jellyfin
            buildSet {
                (jf.resumeItems + jf.nextUpItems + jf.latestItems + jf.browseItems + jf.detailSeasons + jf.detailEpisodes)
                    .forEach { candidate ->
                        if (candidate.id.isNotBlank() && (candidate.seriesId == id || candidate.seasonId == id)) {
                            add(candidate.id)
                        }
                    }
            }
        } else {
            emptySet()
        }
        val cfg = kotlinx.coroutines.withContext(ioDispatcher) {
            runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
        }
        if (!isCurrent() || !cfg.isConfigured) return false
        val client = ctx.getOrCreateJellyfinClient()
        val ok = try {
            kotlinx.coroutines.withContext(ioDispatcher) {
                playbackDelegate.setWatchedAndRetireProgress(cfg, entryProfileId, item, loadedChildIds) {
                    if (!isCurrent()) return@setWatchedAndRetireProgress false
                    if (watched) client.markPlayedAsync(cfg, id) else client.markUnplayedAsync(cfg, id)
                    true
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
        if (!ok || !isCurrent()) return false

        fun updateItem(it: JellyfinItem): JellyfinItem {
            val isDirect = it.id == id
            val isChild = isContainer && (it.seriesId == id || it.seasonId == id)
            if (!isDirect && !isChild) return it
            return it.copy(
                played = watched,
                playbackPositionTicks = 0L,
                unwatchedItemCount = if (it.unwatchedItemCount != null) {
                    if (watched) 0 else (it.childCount ?: it.unwatchedItemCount)
                } else null,
            )
        }
        var applied = false
        kotlinx.coroutines.withContext(mainImmediate) {
            if (!isCurrent()) return@withContext
            applied = true
            ui.update { cur ->
                if (ctx.jellyfinSessionGen.get() != entrySessionGen ||
                    cur.activeProfile.id != entryProfileId ||
                    !cur.enabledModules.jellyfin ||
                    cur.isMutationRestricted
                ) {
                    applied = false
                    return@update cur
                }
                val jf = cur.jellyfin
                val isTargetOrChild: (JellyfinItem) -> Boolean = {
                    it.id == id || (isContainer && (it.seriesId == id || it.seasonId == id))
                }
                val nextResume = if (watched) {
                    jf.resumeItems.filterNot(isTargetOrChild)
                } else {
                    jf.resumeItems.map(::updateItem).filterNot { it.playbackPositionTicks <= 0L && isTargetOrChild(it) }
                }
                cur.copy(
                    jellyfin = jf.copy(
                        resumeItems = nextResume,
                        nextUpItems = if (watched) jf.nextUpItems.filterNot(isTargetOrChild) else jf.nextUpItems.map(::updateItem),
                        latestItems = jf.latestItems.map(::updateItem),
                        browseItems = jf.browseItems.map(::updateItem),
                        selectedDetailItem = jf.selectedDetailItem?.let(::updateItem),
                        detailSeasons = jf.detailSeasons.map(::updateItem),
                        detailEpisodes = jf.detailEpisodes.map(::updateItem),
                    ),
                )
            }
        }
        return applied
    }

    /**
     * The Jellyfin part of MainViewModel.onCleared, flushing any final stopped report on a
     * non-cancelled shutdown scope so cancelling `viewModelScope` never drops remote stops.
     */
    private val lastShutdownJob = kotlinx.atomicfu.atomic<kotlinx.coroutines.Job?>(null)

    internal suspend fun awaitShutdownStop() {
        lastShutdownJob.value?.join()
    }

    fun onCleared(isCasting: Boolean, activeTarget: ActivePlaybackTarget?, slot0PositionMs: Long?) {
        val snapshot = playbackDelegate.prepareShutdownStopSnapshot(
            isCasting = isCasting,
            activeTarget = activeTarget,
            slot0PositionMs = slot0PositionMs,
            cancelOtherJobs = {
                authDelegate.cancelAllJobs()
                libraryDelegate.cancelAllJobs()
            },
        )
        super.onCleared()
        if (snapshot == null) return
        val shutdownScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        lastShutdownJob.value = shutdownScope.launch {
            try {
                playbackDelegate.executeShutdownStopSnapshot(snapshot)
            } finally {
                shutdownScope.cancel()
            }
        }
    }

    companion object {
        internal const val DEFAULT_SEARCH_DEBOUNCE_MS = JellyfinLibraryDelegate.DEFAULT_SEARCH_DEBOUNCE_MS
    }
}
