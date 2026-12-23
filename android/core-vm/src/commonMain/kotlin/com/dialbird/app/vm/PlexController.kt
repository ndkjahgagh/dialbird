package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.db.DialbirdDatabase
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
    private val timelineDelegate = PlexTimelineAndOutboxDelegate(ctx, endpointRouter)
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

    fun getOrCreateClient(): PlexClient = ctx.getOrCreateClient()

    fun plexPlatformName(): String = ctx.plexPlatformName()

    fun plexPlatformVersion(): String = ctx.plexPlatformVersion()

    fun plexDevice(): String = ctx.plexDevice()

    fun plexDeviceName(): String = ctx.plexDeviceName()

    // ---- Track / Part / Transcode Session State ----

    fun selectPlaybackPart(ratingKey: String, partId: Long) =
        playbackDelegate.selectPlaybackPart(ratingKey, partId)

    fun clearSelectedPart(ratingKey: String) =
        playbackDelegate.clearSelectedPart(ratingKey)

    fun selectedPartIdFor(ratingKey: String): Long? =
        playbackDelegate.selectedPartIdFor(ratingKey)

    fun activeSelectedPartId(): Long? =
        playbackDelegate.activeSelectedPartId()

    fun selectedAudioStreamIdFor(partId: Long): Long? =
        playbackDelegate.selectedAudioStreamIdFor(partId)

    fun selectedSubtitleStreamIdFor(partId: Long): Long? =
        playbackDelegate.selectedSubtitleStreamIdFor(partId)

    /** A native track change is local. Null clears one old selection, 0 means captions Off. */
    internal fun rememberLocalTrackChoice(partId: Long, subtitles: Boolean, streamId: Long?) =
        playbackDelegate.rememberLocalTrackChoice(partId, subtitles, streamId)

    /** Stops the currently tracked Direct Stream / Transcode session on PMS if active. */
    suspend fun stopTranscodeSessionIfActive(sessionIdentifier: String? = null): Boolean =
        playbackDelegate.stopTranscodeSessionIfActive(sessionIdentifier)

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
        ctx.plexSessionGen.incrementAndGet()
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
        allParts: Boolean = true,
    ): Boolean = playbackDelegate.persistSelectedPartStreams(partId, audioStreamId, subtitleStreamId, allParts)

    /**
     * Selects a multi-version [partId] for [ratingKey] and optionally persists audio/subtitle
     * tracks to PMS via [persistSelectedPartStreams].
     */
    suspend fun selectPlaybackPartAndPersist(
        ratingKey: String,
        partId: Long,
        audioStreamId: Long? = null,
        subtitleStreamId: Long? = null,
        allParts: Boolean = true,
    ): Boolean = playbackDelegate.selectPlaybackPartAndPersist(
        ratingKey = ratingKey,
        partId = partId,
        audioStreamId = audioStreamId,
        subtitleStreamId = subtitleStreamId,
        allParts = allParts,
    )

    /**
     * Persists audio and/or subtitle stream changes during active Plex playback using the
     * tracked selected [partId] (supporting multi-version parts across Android & Desktop).
     */
    suspend fun persistActivePartStreams(
        ratingKey: String? = null,
        partId: Long? = null,
        audioStreamId: Long? = null,
        subtitleStreamId: Long? = null,
        allParts: Boolean = true,
    ): Boolean = playbackDelegate.persistActivePartStreams(
        ratingKey = ratingKey,
        partId = partId,
        audioStreamId = audioStreamId,
        subtitleStreamId = subtitleStreamId,
        allParts = allParts,
    )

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
    ) = timelineDelegate.startTimelineHeartbeat(
        item = item,
        part = part,
        positionMsProvider = positionMsProvider,
        durationMsProvider = durationMsProvider,
        pausedProvider = pausedProvider,
        sessionIdentifier = sessionIdentifier,
        owner = owner,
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
    ) = timelineDelegate.reportTimelineTransition(
        item = item,
        sessionIdentifier = sessionIdentifier,
        state = state,
        positionMs = positionMs,
        durationMs = durationMs,
        forceOffline = forceOffline,
        owner = owner,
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
    ) = timelineDelegate.queueOfflineProgress(
        ratingKey = ratingKey,
        positionMs = positionMs,
        durationMs = durationMs,
        markedWatched = markedWatched,
        expectedProfileId = expectedProfileId,
        serverMachineIdOverride = serverMachineIdOverride,
        userUuidOverride = userUuidOverride,
    )

    /**
     * Replays pending [com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity] items on reconnect /
     * foreground when `enabledModules.plex == true`, keeping newest timestamps and preserving watched
     * status if either local or server already marked the item watched.
     */
    @Throws(Exception::class)
    suspend fun flushOfflineProgressOutbox(): Int = timelineDelegate.flushOfflineProgressOutbox()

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
        ctx.plexSessionGen.incrementAndGet()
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
        shutdownScope.launch {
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
        const val SCROBBLE_THRESHOLD_RATIO = 0.90
        internal const val DEFAULT_SEARCH_DEBOUNCE_MS = PlexLibraryDelegate.DEFAULT_SEARCH_DEBOUNCE_MS

        internal fun decodeOfflineSidecars(rawJson: String): List<PlexExternalSubtitle> =
            PlexPlaybackDelegate.decodeOfflineSidecars(rawJson)
    }
}
