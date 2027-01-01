package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.OutboxSyncStatus
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexSessionOwner
import com.dialbird.app.plex.PlexSubtitleMatch
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.PlexSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vm.plex.PlexAuthAndHomeDelegate
import com.dialbird.app.vm.plex.PlexControllerContext
import com.dialbird.app.vm.plex.PlexEndpointRouter
import com.dialbird.app.vm.plex.PlexLibraryDelegate
import com.dialbird.app.vm.plex.PlexPlaybackDelegate
import com.dialbird.app.vm.plex.PlexTimelineAndOutboxDelegate
import com.dialbird.app.vm.plex.RetiredPlexPlayback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun PlexConfig.hasConfiguredBaseUrl(url: String): Boolean {
    val base = url.trim().trimEnd('/')
    return base.isNotEmpty() && listOf(lanBaseUrls, tailscaleBaseUrls, wanBaseUrls)
        .any { urls -> urls.any { it.trim().trimEnd('/') == base } }
}

/** What the Plex domain needs from the rest of [com.dialbird.app.DialbirdStore]. Never called from construction. */
interface PlexHost {
    fun isHostForeground(): Boolean
    val activeCastTarget: ActivePlaybackTarget?
    val pendingCastTarget: ActivePlaybackTarget?
    fun castPositionMs(): Long
    fun slot0Status(): SlotPlaybackStatus?
    fun refreshActiveConfiguredSecrets()
    fun cancelCastCredentialWarning()
    fun disconnectCast()
    fun openPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem? = null,
        episodeQueue: List<PlexMediaItem> = emptyList(),
        startOver: Boolean = false,
        modeOverride: PlexPlaybackMode? = null,
        overrideStartPositionMs: Long = PlaybackConstants.TIME_UNSET,
    )
}

/**
 * Plex Media Server domain coordinator delegating authentication & Home user management, endpoint
 * racing, library browsing/search/SSE, playback planning/subtitles, and timeline/outbox sync to
 * focused internal delegates under `com.dialbird.app.vm.plex`. Preserves 100% of the public and
 * internal API contract.
 */
class PlexController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: PlexHost,
    private val playback: PlaybackHost,
    private val platform: PlexPlatform,
    private val secretStore: PlexSecretStore,
    private val dbProvider: () -> DialbirdDatabase,
    private val configMutex: Mutex,
    private val toasts: ToastController,
    private val strings: Strings,
    private val clientFactory: () -> PlexClient = { PlexClient() },
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clock: () -> Long = { vmCurrentTimeMs() },
    private val pinPollIntervalMs: Long = DEFAULT_PIN_POLL_INTERVAL_MS,
    private val timelineHeartbeatIntervalMs: Long = DEFAULT_TIMELINE_HEARTBEAT_MS,
    private val onOutboxFlushed: (() -> Unit)? = null,
    private val onSmartDownloadSyncRequested: ((PlexConfig, String, PlexRouteTier) -> Unit)? = null,
    private val onAccountReplaced: (() -> Unit)? = null,
    /** Maps a finished download to its current files, or null when they are gone. */
    private val resolveOfflineDownload: (VodDownloadEntity) -> VodDownloadEntity? = { it },
    private val onFlushJellyfinOutbox: (suspend () -> Unit)? = null,
) : DomainController(parent) {

    private val ctx = PlexControllerContext(
        scope = scope,
        ui = ui,
        host = host,
        playback = playback,
        platform = platform,
        secretStore = secretStore,
        dbProvider = dbProvider,
        configMutex = configMutex,
        toasts = toasts,
        strings = strings,
        clientFactory = clientFactory,
        ioDispatcher = ioDispatcher,
        mainImmediate = mainImmediate,
        clock = clock,
        pinPollIntervalMs = pinPollIntervalMs,
        timelineHeartbeatIntervalMs = timelineHeartbeatIntervalMs,
        onOutboxFlushed = onOutboxFlushed,
        onSmartDownloadSyncRequested = onSmartDownloadSyncRequested,
        onAccountReplaced = onAccountReplaced,
        resolveOfflineDownload = resolveOfflineDownload,
    )

    private val endpointRouter = PlexEndpointRouter(ctx)
    private val libraryDelegate = PlexLibraryDelegate(ctx, endpointRouter)
    private val playbackDelegate = PlexPlaybackDelegate(ctx, endpointRouter)
    private val timelineDelegate = PlexTimelineAndOutboxDelegate(
        ctx = ctx,
        router = endpointRouter,
        onFlushJellyfin = onFlushJellyfinOutbox,
    )
    private val authAndHomeDelegate = PlexAuthAndHomeDelegate(
        ctx = ctx,
        router = endpointRouter,
        onLoadHomeHubs = { forceRefresh -> libraryDelegate.loadHomeHubs(forceRefresh) },
        onFlushOutbox = { timelineDelegate.flushOfflineProgressOutbox() },
        onCancelHomeLoadJob = { libraryDelegate.cancelHomeLoadJob() },
        onCancelLibraryJobs = { libraryDelegate.cancelAllJobs() },
        onCancelAllNonAuthJobs = {
            playbackDelegate.cancelPendingPlaybackPlan()
            endpointRouter.cancelAllJobs()
            libraryDelegate.cancelAllJobs()
            timelineDelegate.stopTimelineHeartbeat()
        },
        onReportStoppedSafely = { plexClient, cfg, item, plan, posMs, fallbackBaseUrl ->
            timelineDelegate.reportStoppedSafely(
                plexClient = plexClient,
                cfg = cfg,
                item = item,
                plan = plan,
                positionMs = posMs,
                fallbackBaseUrl = fallbackBaseUrl,
            )
        },
    )

    val plexHomeStale: Boolean get() = ctx.plexHomeStale

    /** Launched by DialbirdStore.openPlexPlayback on [playbackPlanScope]. */
    var plexPlaybackPlanJob: Job?
        get() = ctx.plexPlaybackPlanJob
        set(value) {
            ctx.plexPlaybackPlanJob = value
        }

    val playbackPlanScope: CoroutineScope get() = scope
    val plexCredentialGen: VmAtomicLong get() = ctx.plexCredentialGen
    val plexSessionGen: VmAtomicLong get() = ctx.plexSessionGen
    val plexAuthAttemptGen: VmAtomicLong get() = ctx.plexAuthAttemptGen
    val plexPlaybackPlanGen: VmAtomicLong get() = ctx.plexPlaybackPlanGen
    val plexReportMutex: Mutex get() = ctx.plexReportMutex

    var plexBackgroundResumePosMs: Long
        get() = ctx.plexBackgroundResumePosMs
        set(value) {
            ctx.plexBackgroundResumePosMs = value
        }

    internal var searchDebounceMs: Long
        get() = libraryDelegate.searchDebounceMs
        set(value) {
            libraryDelegate.searchDebounceMs = value
        }

    val client: PlexClient? get() = ctx.plexClientInstance
    val currentEndpoint: PlexEndpointProbeResult? get() = ctx.activeEndpoint
    internal fun isDownloadRoute(cfg: PlexConfig, url: String): Boolean = ctx.isUsableRoute(cfg, url, forDownload = true)

    fun getOrCreateClient(): PlexClient = ctx.getOrCreateClient()

    fun plexPlatformName(): String = ctx.plexPlatformName()

    fun plexPlatformVersion(): String = ctx.plexPlatformVersion()

    fun plexDevice(): String = ctx.plexDevice()

    fun plexDeviceName(): String = ctx.plexDeviceName()

    // ---- Track / Part / Transcode Session State ----

    /**
     * Makes the version of [item] that starts with [partId] the one that plays and downloads during this session.
     * False when the viewer may not open the title or the part does not start a selectable version.
     */
    fun selectPlaybackPart(item: PlexMediaItem, partId: Long): Boolean =
        playbackDelegate.selectPlaybackPart(item, partId)

    fun selectedPartIdFor(ratingKey: String): Long? =
        playbackDelegate.selectedPartIdFor(ratingKey)

    /** A native track change is local. Null clears one old selection, 0 means captions Off. */
    internal fun rememberLocalTrackChoice(partId: Long, subtitles: Boolean, streamId: Long?) =
        playbackDelegate.rememberLocalTrackChoice(partId, subtitles, streamId)

    // ---- Config / Artwork / Startup / Home Auth ----

    fun plexConfigToUiState(cfg: PlexConfig, prev: PlexUiState = PlexUiState()): PlexUiState =
        ctx.plexConfigToUiState(cfg, prev)

    /** Drop a temporary parent-authorized Home selection as soon as that access ends. */
    suspend fun onParentAccessRevoked() = authAndHomeDelegate.onParentAccessRevoked()

    /** Initial state is exposed before Plex initialization can validate and rebind the saved session. */
    fun plexConfigToStartupUiState(cfg: PlexConfig, previous: PlexUiState): PlexUiState =
        ctx.plexConfigToStartupUiState(cfg, previous)

    fun syncPlexArtworkAuth(cfg: PlexConfig, baseUrl: String? = ctx.activeEndpoint?.baseUrl) =
        ctx.syncPlexArtworkAuth(cfg, baseUrl)

    /** Hydrate Plex state, race endpoints, and replay pending offline outbox when module is enabled. */
    suspend fun initializeFromStore() = authAndHomeDelegate.initializeFromStore()

    /** Main thread, before a restored account is saved. Pair with [releaseRetiredPlayback] or [adoptRestoredAccount]. */
    internal fun retireActivePlayback(config: PlexConfig): RetiredPlexPlayback =
        authAndHomeDelegate.retireActivePlayback(config)

    internal fun releaseRetiredPlayback(retired: RetiredPlexPlayback) =
        authAndHomeDelegate.releaseRetiredPlayback(retired)

    /** Rejects work started before a restore saved [PlexConfig] over the previous account. */
    internal fun onRestoredAccountSaved(identityChanged: Boolean) {
        ctx.plexCredentialGen.incrementAndGet()
        ctx.plexAuthAttemptGen.incrementAndGet()
        // An unlocked Home session belongs to its generation, so the same user keeps both.
        if (!identityChanged) return
        ctx.interactiveHomeSession = null
        ctx.nextPlexSession()
    }

    /** Main thread, before the restored account is shown and initialized. */
    internal fun adoptRestoredAccount(retired: RetiredPlexPlayback, identityChanged: Boolean) {
        authAndHomeDelegate.cancelAuth()
        authAndHomeDelegate.closeRetiredPlayback(retired)
        if (!identityChanged) return
        authAndHomeDelegate.cancelAllJobs()
        timelineDelegate.cancelDebouncedOutboxFlush()
        ctx.plexClientInstance?.clearCache()
        ctx.clearTrackedPartAndStreamSelections()
        ctx.activeEndpoint = null
        ctx.homeRevision.incrementAndGet()
        platform.publishWatchNext(emptyList(), PlexConfig())
    }

    // ---- OAuth PIN + QR Sign-In ----

    fun startPinAuth() = authAndHomeDelegate.startPinAuth()

    fun cancelAuth() = authAndHomeDelegate.cancelAuth()

    // ---- Plex Home Users & 4-Digit PIN Switching ----

    fun loadHomeUsers() = authAndHomeDelegate.loadHomeUsers()

    suspend fun switchHomeUser(userUuid: String, pin: String? = null): Boolean =
        authAndHomeDelegate.switchHomeUser(userUuid = userUuid, pin = pin)

    /** Called by [ProfileController] via [ProfileHost.onProfileSwitched] when the Dialbird profile changes. */
    suspend fun onAppProfileSwitched(next: UserProfileEntity) =
        authAndHomeDelegate.onAppProfileSwitched(next)

    // ---- Manual Server / SMB Mappings / Preferences / Disconnect ----

    suspend fun configurePlexServerManually(
        serverUrl: String,
        token: String,
        serverName: String = "",
        serverMachineId: String = "",
        allowSmbDirectPath: Boolean? = null,
        smbHostOverride: String? = null,
    ): Boolean = authAndHomeDelegate.configurePlexServerManually(
        serverUrl = serverUrl,
        token = token,
        serverName = serverName,
        serverMachineId = serverMachineId,
        allowSmbDirectPath = allowSmbDirectPath,
        smbHostOverride = smbHostOverride,
    )

    fun upsertSmbMapping(mapping: PlexSmbPathMapping) =
        authAndHomeDelegate.upsertSmbMapping(mapping)

    fun removeSmbMapping(mappingIdOrPrefix: String) =
        authAndHomeDelegate.removeSmbMapping(mappingIdOrPrefix)

    fun updateSmbCredentials(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ) = authAndHomeDelegate.updateSmbCredentials(
        allowSmbDirectPath = allowSmbDirectPath,
        smbHostOverride = smbHostOverride,
        smbUsername = smbUsername,
        smbPassword = smbPassword,
        keepExistingPassword = keepExistingPassword,
        smbDomain = smbDomain,
        smbAllowUnencryptedSmb2Fallback = smbAllowUnencryptedSmb2Fallback,
    )

    suspend fun updateSmbCredentialsAndGet(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ): PlexConfig? = authAndHomeDelegate.updateSmbCredentialsAndGet(
        allowSmbDirectPath = allowSmbDirectPath,
        smbHostOverride = smbHostOverride,
        smbUsername = smbUsername,
        smbPassword = smbPassword,
        keepExistingPassword = keepExistingPassword,
        smbDomain = smbDomain,
        smbAllowUnencryptedSmb2Fallback = smbAllowUnencryptedSmb2Fallback,
    )

    fun setPreferredPlaybackMode(mode: PlexPlaybackMode) =
        authAndHomeDelegate.setPreferredPlaybackMode(mode)

    fun setRemoteMaxBitrateKbps(kbps: Int) =
        authAndHomeDelegate.setRemoteMaxBitrateKbps(kbps)

    fun setTranscodeMaxBitrateKbps(kbps: Int) =
        authAndHomeDelegate.setTranscodeMaxBitrateKbps(kbps)

    fun disconnectPlex() = authAndHomeDelegate.disconnectPlex()

    // ---- Optimal Path Racing & Network-Change Re-Racing ----

    fun raceEndpointsAsync(forceRefresh: Boolean = false) =
        endpointRouter.raceEndpointsAsync(forceRefresh)

    suspend fun raceEndpoints(
        forceRefresh: Boolean = false,
        sampleServerFilePath: String? = null,
    ): PlexEndpointProbeResult? = endpointRouter.raceEndpoints(forceRefresh, sampleServerFilePath)

    fun onNetworkConnectivityChanged() = endpointRouter.onNetworkConnectivityChanged(
        onLoadHomeHubs = { forceRefresh -> libraryDelegate.loadHomeHubs(forceRefresh) },
        onFlushOutbox = { timelineDelegate.flushOfflineProgressOutbox() },
        onRetryHomeUsers = { authAndHomeDelegate.loadHomeUsers(forceRefresh = true) },
    )

    fun onForeground() = endpointRouter.onForeground(
        onLoadHomeHubs = { forceRefresh -> libraryDelegate.loadHomeHubs(forceRefresh) },
        onFlushOutbox = { timelineDelegate.flushOfflineProgressOutbox() },
        onRetryHomeUsers = { authAndHomeDelegate.loadHomeUsers(forceRefresh = true) },
    )

    // ---- Browsing, Detail, Markers & Subtitles ----

    suspend fun observeVisibleHome() = libraryDelegate.observeVisibleHome()

    fun loadHomeHubs(forceRefresh: Boolean = false) = libraryDelegate.loadHomeHubs(forceRefresh)

    fun selectSection(sectionKey: String?) = libraryDelegate.selectSection(sectionKey)

    fun loadSectionItems(
        sectionKey: String,
        limit: Int = 60,
        offset: Int = 0,
        append: Boolean = offset > 0,
    ) = libraryDelegate.loadSectionItems(sectionKey, limit, offset, append)

    fun loadChildren(ratingKey: String) = libraryDelegate.loadChildren(ratingKey)

    fun openItemDetail(item: PlexMediaItem) = libraryDelegate.openItemDetail(item)

    /**
     * Resolves a Plex deep link (`dialbird://plex/<serverMachineId>/<ratingKey>`), preferring
     * remote metadata detail when reachable and falling back to any completed offline download.
     */
    suspend fun openDeepLinkItem(
        serverMachineId: String,
        ratingKey: String,
        parentalRules: ParentRules,
        onReady: (PlexMediaItem) -> Unit,
    ) = libraryDelegate.openDeepLinkItem(serverMachineId, ratingKey, parentalRules, onReady)

    fun dismissDetail() = libraryDelegate.dismissDetail()

    fun canFindSubtitles(item: PlexMediaItem): Boolean = playbackDelegate.canFindSubtitles(item)

    class SubtitleOffer internal constructor(
        val match: PlexSubtitleMatch,
        internal val session: Long,
        internal val route: Long,
        internal val profile: String,
        internal val issued: Long,
    )

    suspend fun findSubtitles(
        item: PlexMediaItem,
        language: String,
        forced: Boolean,
        sdh: Boolean,
    ): List<SubtitleOffer> = playbackDelegate.findSubtitles(item, language, forced, sdh)

    /** One explicit mutation. When the PUT fails, aborts without polling or poisoning subtitleClaims. */
    suspend fun addSubtitle(item: PlexMediaItem, partId: Long?, offer: SubtitleOffer): Pair<PlexMediaItem, Long> =
        playbackDelegate.addSubtitle(item, partId, offer)

    fun search(query: String) = libraryDelegate.search(query)

    /** Maps Plex `"intro"` / `"credits"` / `"commercial"` markers into Dialbird's Skip segment model. */
    fun markersToMediaSegments(markers: List<PlexMarker>, itemId: String = ""): List<JellyfinMediaSegment> =
        playbackDelegate.markersToMediaSegments(markers, itemId)

    fun offlineMarkersToSegments(markersJson: String, itemId: String = ""): List<JellyfinMediaSegment> =
        playbackDelegate.offlineMarkersToSegments(markersJson, itemId)

    /** Persists audio and/or subtitle stream selection back to PMS via `PUT /library/parts/{partId}`. */
    @Throws(Exception::class)
    suspend fun persistSelectedPartStreams(
        partId: Long,
        audioStreamId: Long? = null,
        subtitleStreamId: Long? = null,
        allParts: Boolean = false,
    ): Boolean = playbackDelegate.persistSelectedPartStreams(partId, audioStreamId, subtitleStreamId, allParts)

    fun cancelPendingPlaybackPlan() = playbackDelegate.cancelPendingPlaybackPlan()

    /**
     * Resolves a full [PlexMediaItem] (including markers/chapters/streams if missing) and builds a
     * [PlexPlaybackPlan] via [com.dialbird.app.plex.PlexPlaybackPlanner], honoring offline downloads,
     * SMB direct path, and fail-closed `FORCE_DIRECT_STREAM`.
     */
    suspend fun planPlayback(
        item: PlexMediaItem,
        part: PlexMediaPart? = null,
        modeOverride: PlexPlaybackMode? = null,
        selectedAudioStreamId: Long? = null,
        selectedSubtitleStreamId: Long? = null,
        canDirectPlay: Boolean = true,
        registerActiveSession: Boolean = true,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        positionForItem: ((PlexMediaItem) -> Long?)? = null,
        savedTracks: VodTrackPreferenceEntry? = null,
        automaticSubtitles: Boolean = false,
        previousPart: PlexMediaPart? = null,
        ignoreOffline: Boolean = false,
        allowAlternateOfflineDownloadId: String? = null,
    ): Pair<PlexMediaItem, PlexPlaybackPlan> = playbackDelegate.planPlayback(
        item = item,
        part = part,
        modeOverride = modeOverride,
        selectedAudioStreamId = selectedAudioStreamId,
        selectedSubtitleStreamId = selectedSubtitleStreamId,
        canDirectPlay = canDirectPlay,
        registerActiveSession = registerActiveSession,
        deviceCapabilities = deviceCapabilities,
        ffmpegAudioAvailable = ffmpegAudioAvailable,
        positionForItem = positionForItem,
        savedTracks = savedTracks,
        automaticSubtitles = automaticSubtitles,
        previousPart = previousPart,
        ignoreOffline = ignoreOffline,
        allowAlternateOfflineDownloadId = allowAlternateOfflineDownloadId,
    )

    /** Only the store may adopt a prepared session, after its profile and handoff checks. */
    internal fun settlePlayback(plan: PlexPlaybackPlan, accept: Boolean, audioPick: Long?, subtitlePick: Long?) =
        playbackDelegate.settlePlayback(plan, accept, audioPick, subtitlePick)

    // ---- Real-Time Timeline Heartbeat, 90% Scrobble & Conflict-Safe Offline Outbox ----

    fun startTimelineHeartbeat(
        item: PlexMediaItem,
        part: PlexMediaPart? = item.primaryPart,
        positionMsProvider: () -> Long,
        durationMsProvider: () -> Long,
        pausedProvider: () -> Boolean,
        sessionIdentifier: String = PlatformCrypto.generateUuid(),
        owner: PlexSessionOwner? = null,
        explicitRestart: Boolean = false,
    ) = timelineDelegate.startTimelineHeartbeat(
        item = item,
        part = part,
        positionMsProvider = positionMsProvider,
        durationMsProvider = durationMsProvider,
        pausedProvider = pausedProvider,
        sessionIdentifier = sessionIdentifier,
        owner = owner,
        explicitRestart = explicitRestart,
    )

    fun stopTimelineHeartbeat() = timelineDelegate.stopTimelineHeartbeat()

    fun reportTimelineTransition(
        item: PlexMediaItem,
        sessionIdentifier: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        forceOffline: Boolean = false,
        owner: PlexSessionOwner? = null,
        explicitRestart: Boolean = false,
    ) = timelineDelegate.reportTimelineTransition(
        item = item,
        sessionIdentifier = sessionIdentifier,
        state = state,
        positionMs = positionMs,
        durationMs = durationMs,
        forceOffline = forceOffline,
        owner = owner,
        explicitRestart = explicitRestart,
    )

    @Throws(Exception::class)
    suspend fun queueOfflineProgress(
        ratingKey: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        expectedProfileId: String? = null,
        serverMachineIdOverride: String? = null,
        userUuidOverride: String? = null,
        actionType: String? = null,
        baselineKnown: Boolean? = null,
        baselineWatched: Boolean = false,
        baselinePositionMs: Long = 0L,
        baselineLastPlayedMs: Long = 0L,
        lastConfirmedPositionMs: Long? = null,
        lastConfirmedEpochMs: Long? = null,
    ) = timelineDelegate.queueOfflineProgress(
        ratingKey = ratingKey,
        positionMs = positionMs,
        durationMs = durationMs,
        markedWatched = markedWatched,
        expectedProfileId = expectedProfileId,
        serverMachineIdOverride = serverMachineIdOverride,
        userUuidOverride = userUuidOverride,
        actionType = actionType,
        baselineKnown = baselineKnown,
        baselineWatched = baselineWatched,
        baselinePositionMs = baselinePositionMs,
        baselineLastPlayedMs = baselineLastPlayedMs,
        lastConfirmedPositionMs = lastConfirmedPositionMs,
        lastConfirmedEpochMs = lastConfirmedEpochMs,
    )

    /**
     * Replays pending [com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity] items on reconnect /
     * foreground when `enabledModules.plex == true`, keeping newest timestamps and preserving watched
     * status if either local or server already marked the item watched.
     */
    @Throws(Exception::class)
    suspend fun flushOfflineProgressOutbox(): Int = timelineDelegate.flushOfflineProgressOutbox()

    suspend fun refreshOutboxSyncStatus(
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): OutboxSyncStatus = timelineDelegate.refreshOutboxSyncStatus(jellyfinConfig, allowJellyfinUiFallback)

    suspend fun getOutboxConflicts(
        serverMachineId: String? = null,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): List<PlexOfflineProgressOutboxEntity> =
        timelineDelegate.getOutboxConflicts(serverMachineId, jellyfinConfig, allowJellyfinUiFallback)

    suspend fun getOutboxBlocked(
        serverMachineId: String? = null,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): List<PlexOfflineProgressOutboxEntity> =
        timelineDelegate.getOutboxBlocked(serverMachineId, jellyfinConfig, allowJellyfinUiFallback)

    suspend fun getOutboxActionable(
        serverMachineId: String? = null,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): List<PlexOfflineProgressOutboxEntity> =
        timelineDelegate.getOutboxActionable(serverMachineId, jellyfinConfig, allowJellyfinUiFallback)

    suspend fun resolveOutboxConflictUseLocal(
        entry: PlexOfflineProgressOutboxEntity,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): Boolean = timelineDelegate.resolveOutboxConflictUseLocal(entry, jellyfinConfig, allowJellyfinUiFallback)

    suspend fun resolveOutboxConflictUseServer(
        entry: PlexOfflineProgressOutboxEntity,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): Boolean = timelineDelegate.resolveOutboxConflictUseServer(entry, jellyfinConfig, allowJellyfinUiFallback)

    suspend fun retryBlockedOutboxEntry(
        entry: PlexOfflineProgressOutboxEntity,
        jellyfinConfig: JellyfinConfig? = null,
        allowJellyfinUiFallback: Boolean = true,
    ): Boolean = timelineDelegate.retryBlockedOutboxEntry(entry, jellyfinConfig, allowJellyfinUiFallback)

    fun bumpHomeRevision() {
        ctx.homeRevision.incrementAndGet()
    }

    internal suspend fun fetchEpisodeSeasonQueueAsync(parentRatingKey: String): List<PlexMediaItem> =
        libraryDelegate.fetchEpisodeSeasonQueueAsync(parentRatingKey)

    /**
     * Immediately halts all active Plex jobs, clears transient UI state & artwork auth,
     * while preserving saved credentials/config in [PlexSecretStore].
     */
    fun shutdownForModuleDisabled() {
        val prevTranscode = ctx.takeActiveTranscodeSession(null)
        val existingClient = ctx.plexClientInstance
        authAndHomeDelegate.cancelAllJobs()
        endpointRouter.cancelAllJobs()
        libraryDelegate.cancelAllJobs(clearLoadingFlags = false)
        timelineDelegate.stopTimelineHeartbeat()
        timelineDelegate.cancelDebouncedOutboxFlush()
        playbackDelegate.cancelPendingPlaybackPlan()
        ctx.clearTrackedPartAndStreamSelections()
        ctx.interactiveHomeSession = null
        ctx.plexAuthAttemptGen.incrementAndGet()
        ctx.nextPlexSession()
        ctx.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        ctx.activeEndpoint = null
        ctx.loadedHomeRevision.set(ctx.homeRevision.get())
        ctx.homeLoadedAtMs.set(0L)
        platform.clearPlexArtworkAuth()
        if (prevTranscode != null && existingClient != null) {
            scope.launch(ioDispatcher) {
                ctx.stopTranscodeSessionBestEffort(existingClient, prevTranscode)
                runCatching { existingClient.clearCache() }
            }
        } else {
            existingClient?.clearCache()
        }
        if (host.pendingCastTarget is ActivePlaybackTarget.PlexItemTarget) {
            host.cancelCastCredentialWarning()
        }
        if (host.activeCastTarget is ActivePlaybackTarget.PlexItemTarget) {
            host.disconnectCast()
        }
        if (playback.activeTarget is ActivePlaybackTarget.PlexItemTarget) {
            playback.closeSinglePlayer()
        }
        ui.update { cur ->
            cur.copy(
                plex = PlexUiState(
                    smartRules = cur.plex.smartRules,
                    sessionRevision = cur.plex.sessionRevision + 1,
                ),
            )
        }
    }

    /**
     * Bounded flush of any active Plex stop/transcode-kill HTTP calls; safe to invoke synchronously
     * before `parentScope.cancel()` or from [onCleared] on a non-cancelled shutdown scope.
     */
    suspend fun flushActiveSessionStops(
        isCasting: Boolean,
        activeTarget: ActivePlaybackTarget?,
        slot0PositionMs: Long?,
    ) {
        val snapshot = timelineDelegate.prepareShutdownStopSnapshot(
            isCasting = isCasting,
            activeTarget = activeTarget,
            slot0PositionMs = slot0PositionMs,
            cancelOtherJobs = {
                authAndHomeDelegate.cancelAllJobs()
                endpointRouter.cancelAllJobs()
                libraryDelegate.cancelAllJobs(clearLoadingFlags = false)
                playbackDelegate.cancelPendingPlaybackPlan()
            },
        ) ?: return
        timelineDelegate.executeShutdownStopSnapshot(snapshot)
    }

    /**
     * B5: Mark a Plex movie, episode, season, or show as watched or unwatched.
     * Flushes waiting offline progress first, sends the new mark, retires leftover outbox rows
     * (including older offline watched marks so Unwatched sticks), clears local download positions,
     * and updates visible Plex lists in place.
     */
    suspend fun setItemWatched(item: PlexMediaItem, watched: Boolean): Boolean {
        val st = ui.value
        if (!st.enabledModules.plex || st.isMutationRestricted || st.plex.homeSessionLocked) return false
        val key = item.ratingKey.trim()
        if (key.isEmpty()) return false
        val entryProfileId = st.activeProfile.id
        val entrySessionGen = ctx.plexSessionGen.get()
        fun isCurrent(): Boolean {
            val cur = ui.value
            return ctx.plexSessionGen.get() == entrySessionGen &&
                cur.activeProfile.id == entryProfileId &&
                cur.enabledModules.plex &&
                !cur.isMutationRestricted &&
                !cur.plex.homeSessionLocked
        }
        val isTargetContainer = item.type.equals("show", true) || item.type.equals("season", true)
        val loadedChildKeys = if (isTargetContainer) {
            val p = st.plex
            buildSet {
                (p.detailChildren + p.hubs.flatMap { it.items } + p.sectionItems + p.searchResults).forEach { candidate ->
                    if (candidate.ratingKey.isNotBlank() && (candidate.parentRatingKey == key || candidate.grandparentRatingKey == key)) {
                        add(candidate.ratingKey)
                    }
                }
            }
        } else {
            emptySet()
        }
        val nowMs = clock()
        // 1. Flush any waiting offline progress first so older offline events cannot overwrite this mark later.
        runSuspendCatching { timelineDelegate.flushOfflineProgressOutbox() }
        if (!isCurrent()) return false
        val cfg = kotlinx.coroutines.withContext(ioDispatcher) {
            runSuspendCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        if (!isCurrent() || !cfg.isConfigured || ctx.isPlexSessionLocked(cfg, ui.value)) return false
        val token = cfg.effectiveTokenForUser(cfg.activeHomeUserUuid, strict = cfg.hasTrackedHomeUsers)
        if (token.isBlank()) return false
        val ep = endpointRouter.currentRoute() ?: return false
        if (!isCurrent() || ctx.isPlexSessionLocked(cfg, ui.value)) return false
        val client = ctx.getOrCreateClient()
        var usedEp: PlexEndpointProbeResult = ep
        val ok = try {
            kotlinx.coroutines.withContext(ioDispatcher) {
                ctx.plexReportMutex.withLock {
                    if (!isCurrent() || ctx.isPlexSessionLocked(cfg, ui.value)) return@withLock false
                    val (resolvedEp, sent) = endpointRouter.executeWithRouteRetry(ep) { activeEp ->
                        if (!isCurrent() || ctx.isPlexSessionLocked(cfg, ui.value)) return@executeWithRouteRetry false
                        if (watched) {
                            client.scrobble(activeEp.baseUrl, token, cfg.clientIdentifier, key)
                        } else {
                            client.unscrobble(activeEp.baseUrl, token, cfg.clientIdentifier, key)
                        }
                        true
                    }
                    if (!sent || !isCurrent()) return@withLock false
                    usedEp = resolvedEp
                    val serverId = cfg.serverMachineId.trim().ifBlank { resolvedEp.machineIdentifier.trim() }
                    val userUuid = cfg.activeHomeUserUuid.trim()
                    val isOwnerOrUnbound = userUuid.isEmpty() ||
                        !cfg.hasTrackedHomeUsers ||
                        (cfg.ownerUserUuid.isNotBlank() && userUuid.equals(cfg.ownerUserUuid.trim(), ignoreCase = true))
                    val retireCutoffMs = maxOf(clock(), nowMs)
                    val db = dbProvider()
                    val matchingDls = db.vodDownloadDao().getForProfile(entryProfileId).filter { dl ->
                        if (dl.sourceId != "plex") return@filter false
                        val matchesUser = when {
                            userUuid.isBlank() -> true
                            dl.plexUserUuid.isBlank() -> isOwnerOrUnbound
                            else -> dl.plexUserUuid.trim().equals(userUuid, ignoreCase = true)
                        }
                        val matchesScope = (dl.plexServerMachineId.isBlank() || serverId.isBlank() ||
                            dl.plexServerMachineId.trim().equals(serverId, ignoreCase = true)) && matchesUser
                        if (!matchesScope) return@filter false
                        when {
                            dl.itemId == key -> true
                            item.type.equals("show", true) && dl.seriesId == key -> true
                            item.type.equals("season", true) &&
                                item.parentRatingKey.isNotBlank() &&
                                item.index != null &&
                                dl.seriesId == item.parentRatingKey &&
                                dl.seasonNumber == item.index -> true
                            else -> false
                        }
                    }
                    val keysToClean = buildSet {
                        add(key)
                        addAll(loadedChildKeys)
                        matchingDls.forEach { if (it.itemId.isNotBlank()) add(it.itemId) }
                    }
                    for (rk in keysToClean) {
                        db.plexOfflineProgressOutboxDao().retireAllForItem(
                            plexUserUuid = userUuid,
                            serverMachineId = serverId,
                            ratingKey = rk,
                            upToEpochMs = retireCutoffMs,
                            syncedAtEpochMs = retireCutoffMs,
                            includeLegacyBlankOwner = isOwnerOrUnbound,
                        )
                        db.playbackProgressDao().deleteByKey("plex:$rk", entryProfileId)
                    }
                    for (dl in matchingDls) {
                        db.playbackProgressDao().deleteByKey(PlaybackProgressEntity.buildKey("offline_vod", dl.downloadId), entryProfileId)
                    }
                    true
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
        if (!ok || !isCurrent()) return false

        fun updateItem(it: PlexMediaItem): PlexMediaItem {
            val isDirect = it.ratingKey == key
            val isChild = isTargetContainer && (it.parentRatingKey == key || it.grandparentRatingKey == key)
            if (!isDirect && !isChild) {
                val isParentOfEpisode = !isTargetContainer &&
                    item.isWatched != watched &&
                    (it.type.equals("show", true) || it.type.equals("season", true)) &&
                    it.leafCount > 0 &&
                    (it.ratingKey == item.parentRatingKey || it.ratingKey == item.grandparentRatingKey)
                return if (isParentOfEpisode) {
                    val nextViewed = (it.viewedLeafCount + if (watched) 1 else -1).coerceIn(0, it.leafCount)
                    it.copy(
                        viewedLeafCount = nextViewed,
                        viewCount = if (nextViewed >= it.leafCount) maxOf(1, it.viewCount) else 0,
                    )
                } else {
                    it
                }
            }
            val isContainer = (it.type.equals("show", true) || it.type.equals("season", true)) && it.leafCount > 0
            return if (isContainer) {
                it.copy(
                    viewCount = if (watched) maxOf(1, it.viewCount) else 0,
                    viewOffsetMs = 0L,
                    viewedLeafCount = if (watched) it.leafCount else 0,
                )
            } else {
                it.copy(
                    viewCount = if (watched) maxOf(1, it.viewCount) else 0,
                    viewOffsetMs = 0L,
                )
            }
        }
        var continueItems: List<PlexMediaItem> = emptyList()
        var applied = false
        kotlinx.coroutines.withContext(mainImmediate) {
            if (!isCurrent()) return@withContext
            applied = true
            ui.update { cur ->
                if (ctx.plexSessionGen.get() != entrySessionGen ||
                    cur.activeProfile.id != entryProfileId ||
                    !cur.enabledModules.plex ||
                    cur.isMutationRestricted ||
                    cur.plex.homeSessionLocked
                ) {
                    applied = false
                    return@update cur
                }
                val p = cur.plex
                val nextHubs = p.hubs.map { hub ->
                    if (!watched && hub.hubIdentifier == com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID) {
                        hub.copy(items = hub.items.map(::updateItem))
                    } else if (watched && hub.hubIdentifier == com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID) {
                        hub.copy(
                            items = hub.items.filterNot {
                                it.ratingKey == key || (isTargetContainer && (it.parentRatingKey == key || it.grandparentRatingKey == key))
                            },
                        )
                    } else {
                        hub.copy(items = hub.items.map(::updateItem))
                    }
                }
                continueItems = nextHubs.firstOrNull { it.hubIdentifier == com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID }
                    ?.items.orEmpty()
                cur.copy(
                    plex = p.copy(
                        hubs = nextHubs,
                        sectionItems = p.sectionItems.map(::updateItem),
                        searchResults = p.searchResults.map(::updateItem),
                        detailItem = p.detailItem?.let(::updateItem),
                        detailChildren = p.detailChildren.map(::updateItem),
                    ),
                )
            }
        }
        if (!applied) return false
        ctx.homeRevision.incrementAndGet()
        ctx.platform.publishWatchNext(continueItems, cfg, usedEp.baseUrl)
        if (watched && ctx.isUsableRoute(cfg, usedEp.baseUrl, forDownload = true)) {
            ctx.onSmartDownloadSyncRequested?.invoke(cfg, usedEp.baseUrl, usedEp.tier)
        }
        return true
    }

    private val lastShutdownJob = kotlinx.atomicfu.atomic<kotlinx.coroutines.Job?>(null)

    internal suspend fun awaitShutdownStop() {
        lastShutdownJob.value?.join()
    }

    fun onCleared(isCasting: Boolean, activeTarget: ActivePlaybackTarget?, slot0PositionMs: Long?) {
        val snapshot = timelineDelegate.prepareShutdownStopSnapshot(
            isCasting = isCasting,
            activeTarget = activeTarget,
            slot0PositionMs = slot0PositionMs,
            cancelOtherJobs = {
                authAndHomeDelegate.cancelAllJobs()
                endpointRouter.cancelAllJobs()
                libraryDelegate.cancelAllJobs(clearLoadingFlags = false)
                playbackDelegate.cancelPendingPlaybackPlan()
            },
        )
        super.onCleared()
        if (snapshot == null) return
        val shutdownScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        lastShutdownJob.value = shutdownScope.launch {
            try {
                timelineDelegate.executeShutdownStopSnapshot(snapshot)
            } finally {
                shutdownScope.cancel()
            }
        }
    }

    companion object {
        const val DEFAULT_PIN_POLL_INTERVAL_MS = 2_000L
        const val DEFAULT_TIMELINE_HEARTBEAT_MS = 10_000L
        const val PIN_TIMEOUT_MS = 300_000L
        const val MAX_PIN_POLL_ATTEMPTS = 300
        internal const val DEFAULT_SEARCH_DEBOUNCE_MS = PlexLibraryDelegate.DEFAULT_SEARCH_DEBOUNCE_MS

        internal fun decodeOfflineSidecars(rawJson: String): List<PlexExternalSubtitle> =
            PlexPlaybackDelegate.decodeOfflineSidecars(rawJson)
    }
}
