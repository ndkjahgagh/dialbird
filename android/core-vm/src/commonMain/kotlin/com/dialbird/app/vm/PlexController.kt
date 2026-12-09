package com.dialbird.app.vm

import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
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
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.PlexSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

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
 * Plex Media Server domain controller mirroring [JellyfinController]:
 * OAuth PIN + QR sign-in, server resource discovery, Plex Home user & 4-digit PIN switching,
 * manual server / SMB mapping configuration, priority-cascading endpoint racing
 * (`LAN_SMB -> LAN_HTTP -> TAILSCALE -> WAN`), library/hub browsing, detail & markers,
 * 4-mode playback planning, 10s `/:/timeline` heartbeat + 90% `/:/scrobble`, and conflict-safe
 * offline progress outbox reconciliation.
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
) : DomainController(parent) {

    private val clientLock = SynchronizedObject()
    private val db: DialbirdDatabase get() = dbProvider()

    @Volatile private var plexClientInstance: PlexClient? = null
    @Volatile private var activeEndpoint: PlexEndpointProbeResult? = null
    @Volatile var plexHomeStale: Boolean = false

    private var pinAuthJob: Job? = null
    private var raceJob: Job? = null
    private var browseJob: Job? = null
    private var detailJob: Job? = null
    private var heartbeatJob: Job? = null

    /** Launched by DialbirdStore.openPlexPlayback on [playbackPlanScope]. */
    var plexPlaybackPlanJob: Job? = null
    val playbackPlanScope: CoroutineScope get() = scope

    val plexCredentialGen = VmAtomicLong(0L)
    val plexSessionGen = VmAtomicLong(0L)
    private val homeLoadSeq = VmAtomicLong(0L)
    private val browseLoadSeq = VmAtomicLong(0L)
    private val detailLoadSeq = VmAtomicLong(0L)
    val plexAuthAttemptGen = VmAtomicLong(0L)
    val plexPlaybackPlanGen = VmAtomicLong(0L)
    private val profileSwitchGen = VmAtomicLong(0L)
    val plexReportMutex = Mutex()

    private val stoppedSessions = LinkedHashSet<String>()
    private val scrobbledSessions = LinkedHashSet<Pair<String, String>>()
    private val transcodeSessionLock = SynchronizedObject()
    private val stoppedTranscodeSessions = LinkedHashSet<String>()
    private val sessionPlaybackIds = LinkedHashMap<String, String>()
    private val selectedPartIdsByRatingKey = LinkedHashMap<String, Long>()
    private val explicitSelectedPartIds = LinkedHashMap<String, Long>()
    private val selectedStreamsByPartId = LinkedHashMap<Long, Pair<Long?, Long?>>()
    @Volatile private var activePlaybackPartId: Long? = null
    @Volatile private var activePlaybackRatingKey: String? = null
    @Volatile private var activeTranscodeSession: ActiveTranscodeSession? = null
    private var lastOutboxWallClockMs: Long = Long.MIN_VALUE
    private var lastOutboxRevisionMs: Long = Long.MIN_VALUE
    var plexBackgroundResumePosMs: Long = PlaybackConstants.TIME_UNSET

    private data class ActiveTranscodeSession(
        val sessionIdentifier: String,
        val baseUrl: String,
        val token: String,
        val clientIdentifier: String,
        val playbackId: String = "",
    )

    private data class PendingShutdownStopSnapshot(
        val client: PlexClient,
        val activeTarget: ActivePlaybackTarget.PlexItemTarget?,
        val positionMs: Long,
        val fallbackBaseUrl: String,
        val transcodeSession: ActiveTranscodeSession?,
    )

    val client: PlexClient? get() = plexClientInstance
    val currentEndpoint: PlexEndpointProbeResult? get() = activeEndpoint

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)

    private fun scrubErrorMessage(raw: String?, fallbackKey: VmStringKey): String {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return str(fallbackKey)
        return PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(clean)
            .take(240)
            .ifBlank { str(fallbackKey) }
    }

    private fun isPlexModuleEnabled(state: MainUiState = ui.value): Boolean =
        state.enabledModules.plex

    private fun MainUiState.lockPlexHome(): MainUiState {
        val remainingDownloads = vodDownloads.filterNot { it.sourceId == "plex" }
        val remainingIds = remainingDownloads.mapTo(HashSet()) { it.downloadId }
        fun visibleProgress(row: PlaybackProgressEntity): Boolean =
            !row.itemType.startsWith("plex", ignoreCase = true) &&
                (!row.itemType.equals("offline_vod", true) || row.itemId in remainingIds)
        return copy(
            plex = plex.copy(
                homeSessionLocked = true,
                sections = emptyList(), selectedSectionKey = null, hubs = emptyList(), sectionItems = emptyList(),
                sectionHasMore = false, sectionNextOffset = 0, detailItem = null, detailChildren = emptyList(),
                searchQuery = "", searchResults = emptyList(),
                isLoadingHome = false, isLoadingItems = false, isLoadingDetail = false,
                errorMessage = str(VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED),
            ),
            vodDownloads = remainingDownloads,
            vodWatchlist = vodWatchlist.filterNot { it.sourceId == "plex" || it.itemKind.contains("plex", true) },
            continueWatching = continueWatching.filter(::visibleProgress),
            progressByKey = progressByKey.filterValues(::visibleProgress),
            unifiedContinueWatching = unifiedContinueWatching.filter { item ->
                item.source != ContinueWatchingSource.PLEX &&
                    (item.source != ContinueWatchingSource.OFFLINE_VOD || item.progressEntity?.itemId in remainingIds)
            },
        )
    }

    private suspend fun lockHomeForMissingToken(expectedSession: Long, cfg: PlexConfig) {
        configMutex.withLock {
            val current = withContext(ioDispatcher) { runCatching { secretStore.getPlexConfig() }.getOrNull() }
            if (current != null && current != cfg) return
            val lockedCfg = if (current != null && (!current.homeSessionLocked || current.activeHomeUserUuid.isNotEmpty() || current.activeHomeUserTitle.isNotEmpty())) {
                val next = current.copy(
                    activeHomeUserUuid = "",
                    activeHomeUserTitle = "",
                    homeSessionLocked = true,
                )
                runCatching { secretStore.setPlexConfig(next) }
                host.refreshActiveConfiguredSecrets()
                plexCredentialGen.incrementAndGet()
                next
            } else {
                current ?: cfg
            }
            withContext(mainImmediate) {
                if (plexSessionGen.get() != expectedSession || !isPlexModuleEnabled()) return@withContext
                plexSessionGen.incrementAndGet()
                plexHomeStale = true
                plexClientInstance?.clearCache()
                clearTrackedPartAndStreamSelections()
                platform.clearPlexArtworkAuth()
                ui.update { it.lockPlexHome() }
                platform.publishWatchNext(emptyList(), lockedCfg)
            }
        }
    }

    private fun allowsCategory(
        categoryTitle: String,
        state: MainUiState = ui.value,
        contentRating: String? = ParentalGate.CATEGORY_ONLY_RATING,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        return ParentalGate.allowsVodCategory(categoryTitle, effRules, contentRating = contentRating) &&
            ProfileController.allowsVodCategory(categoryTitle, state.activeProfile)
    }

    fun getOrCreateClient(): PlexClient {
        return plexClientInstance ?: synchronized(clientLock) {
            plexClientInstance ?: clientFactory().also { plexClientInstance = it }
        }
    }

    fun plexPlatformName(): String =
        platform.platformName().trim().ifBlank { PlexClient.PLEX_PLATFORM }

    fun plexPlatformVersion(): String =
        platform.platformVersion().trim()

    fun plexDevice(): String =
        platform.deviceModel().orEmpty().trim().ifBlank { plexPlatformName() }

    fun plexDeviceName(): String {
        val model = platform.deviceModel().orEmpty().trim()
        return if (model.isNotEmpty()) "Dialbird ($model)" else "Dialbird"
    }

    private fun rememberPlaybackId(sessionIdentifier: String, playbackId: String) {
        val cleanSess = sessionIdentifier.trim()
        val cleanPlayId = playbackId.trim()
        if (cleanSess.isEmpty() || cleanPlayId.isEmpty()) return
        synchronized(transcodeSessionLock) {
            if (sessionPlaybackIds.size >= MAX_STOPPED_SESSIONS && cleanSess !in sessionPlaybackIds) {
                sessionPlaybackIds.entries.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            }
            sessionPlaybackIds[cleanSess] = cleanPlayId
        }
    }

    private fun lookupPlaybackId(sessionIdentifier: String): String? {
        val cleanSess = sessionIdentifier.trim()
        if (cleanSess.isEmpty()) return null
        return synchronized(transcodeSessionLock) { sessionPlaybackIds[cleanSess] }
    }

    private fun <K, V> putBounded(map: LinkedHashMap<K, V>, key: K, value: V, maxSize: Int = MAX_TRACKED_PART_SELECTIONS) {
        if (map.size >= maxSize && key !in map) {
            map.entries.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
        }
        map[key] = value
    }

    private fun clearTrackedPartAndStreamSelections() {
        synchronized(transcodeSessionLock) {
            selectedPartIdsByRatingKey.clear()
            explicitSelectedPartIds.clear()
            selectedStreamsByPartId.clear()
            activePlaybackPartId = null
            activePlaybackRatingKey = null
        }
    }

    private fun recordSelectedPart(ratingKey: String, partId: Long, explicit: Boolean) {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty() || partId <= 0L) return
        synchronized(transcodeSessionLock) {
            putBounded(selectedPartIdsByRatingKey, cleanKey, partId)
            if (explicit) {
                putBounded(explicitSelectedPartIds, cleanKey, partId)
            }
            activePlaybackRatingKey = cleanKey
            activePlaybackPartId = partId
        }
    }

    private fun recordSelectedStreams(partId: Long, audioStreamId: Long?, subtitleStreamId: Long?) {
        if (partId <= 0L) return
        val validAudio = audioStreamId?.takeIf { it > 0L }
        val validSub = subtitleStreamId?.takeIf { it >= 0L }
        if (validAudio == null && validSub == null) return
        synchronized(transcodeSessionLock) {
            val prev = selectedStreamsByPartId[partId]
            val merged = (validAudio ?: prev?.first) to (validSub ?: prev?.second)
            putBounded(selectedStreamsByPartId, partId, merged)
        }
    }

    fun selectPlaybackPart(ratingKey: String, partId: Long) {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty() || partId <= 0L) return
        recordSelectedPart(cleanKey, partId, explicit = true)
        applySelectionToDetailItem(ratingKey = cleanKey, partId = partId, audioStreamId = null, subtitleStreamId = null)
    }

    fun clearSelectedPart(ratingKey: String) {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return
        synchronized(transcodeSessionLock) {
            explicitSelectedPartIds.remove(cleanKey)
            selectedPartIdsByRatingKey.remove(cleanKey)
            if (activePlaybackRatingKey == cleanKey) {
                activePlaybackPartId = null
            }
        }
    }

    fun selectedPartIdFor(ratingKey: String): Long? {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return null
        return synchronized(transcodeSessionLock) {
            explicitSelectedPartIds[cleanKey] ?: selectedPartIdsByRatingKey[cleanKey]
        }
    }

    fun activeSelectedPartId(): Long? = activePlaybackPartId

    fun selectedAudioStreamIdFor(partId: Long): Long? {
        if (partId <= 0L) return null
        return synchronized(transcodeSessionLock) { selectedStreamsByPartId[partId]?.first }
    }

    fun selectedSubtitleStreamIdFor(partId: Long): Long? {
        if (partId <= 0L) return null
        return synchronized(transcodeSessionLock) { selectedStreamsByPartId[partId]?.second }
    }

    private fun applySelectionToDetailItem(
        ratingKey: String?,
        partId: Long,
        audioStreamId: Long?,
        subtitleStreamId: Long?,
    ) {
        val validAudio = audioStreamId?.takeIf { it > 0L }
        val validSub = subtitleStreamId?.takeIf { it >= 0L }
        ui.update { cur ->
            val detail = cur.plex.detailItem ?: return@update cur
            if (!ratingKey.isNullOrBlank() && detail.ratingKey != ratingKey) return@update cur
            val updated = applySelectionToMediaItem(detail, partId, validAudio, validSub)
            if (updated == detail) cur else cur.copy(plex = cur.plex.copy(detailItem = updated))
        }
    }

    private fun applySelectionToMediaItem(
        item: PlexMediaItem,
        partId: Long,
        audioStreamId: Long?,
        subtitleStreamId: Long?,
    ): PlexMediaItem {
        if (partId <= 0L || item.media.isEmpty()) return item
        val hasTargetPart = item.media.any { v -> v.parts.any { it.id == partId } }
        if (!hasTargetPart) return item
        val nextMedia = item.media.map { version ->
            val containsPart = version.parts.any { it.id == partId }
            val nextParts = if (!containsPart || (audioStreamId == null && subtitleStreamId == null)) {
                version.parts
            } else {
                version.parts.map { p ->
                    if (p.id != partId) {
                        p
                    } else {
                        val nextStreams = p.streams.map { st ->
                            when {
                                st.isAudio && audioStreamId != null -> st.copy(selected = st.id == audioStreamId)
                                st.isSubtitle && subtitleStreamId != null -> st.copy(selected = subtitleStreamId > 0L && st.id == subtitleStreamId)
                                else -> st
                            }
                        }
                        p.copy(streams = nextStreams)
                    }
                }
            }
            version.copy(selected = containsPart, parts = nextParts)
        }
        return item.copy(media = nextMedia)
    }

    private fun takeActiveTranscodeSession(matchingSessionId: String?): ActiveTranscodeSession? =
        synchronized(transcodeSessionLock) {
            val cur = activeTranscodeSession ?: return@synchronized null
            if (matchingSessionId != null && cur.sessionIdentifier != matchingSessionId) {
                return@synchronized null
            }
            activeTranscodeSession = null
            cur
        }

    private fun replaceActiveTranscodeSession(next: ActiveTranscodeSession?): ActiveTranscodeSession? =
        synchronized(transcodeSessionLock) {
            val prev = activeTranscodeSession
            activeTranscodeSession = next
            if (prev != null && prev.sessionIdentifier != next?.sessionIdentifier) prev else null
        }

    private fun markTranscodeSessionStopping(sessionIdentifier: String): Boolean {
        val clean = sessionIdentifier.trim()
        if (clean.isEmpty()) return false
        return synchronized(transcodeSessionLock) {
            if (clean in stoppedTranscodeSessions) return@synchronized false
            if (stoppedTranscodeSessions.size >= MAX_STOPPED_SESSIONS) {
                stoppedTranscodeSessions.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            }
            stoppedTranscodeSessions.add(clean)
            true
        }
    }

    private suspend fun stopTranscodeSessionBestEffort(
        plexClient: PlexClient,
        session: ActiveTranscodeSession,
    ): Boolean {
        if (session.baseUrl.isBlank() || session.sessionIdentifier.isBlank()) return false
        if (!markTranscodeSessionStopping(session.sessionIdentifier)) return false
        return runSuspendCatching {
            plexClient.stopTranscodeSession(
                baseUrl = session.baseUrl,
                token = session.token,
                clientIdentifier = session.clientIdentifier,
                sessionIdentifier = session.sessionIdentifier,
                platform = plexPlatformName(),
                platformVersion = plexPlatformVersion(),
                device = plexDevice(),
                deviceName = plexDeviceName(),
            )
            true
        }.getOrDefault(false)
    }

    /** Stops the currently tracked Direct Stream / Transcode session on PMS if active. */
    suspend fun stopTranscodeSessionIfActive(sessionIdentifier: String? = null): Boolean {
        val session = takeActiveTranscodeSession(sessionIdentifier?.trim()?.takeIf { it.isNotEmpty() }) ?: return false
        val plexClient = plexClientInstance ?: return false
        return withContext(ioDispatcher) {
            stopTranscodeSessionBestEffort(plexClient, session)
        }
    }

    fun plexConfigToUiState(cfg: PlexConfig, prev: PlexUiState = PlexUiState()): PlexUiState =
        prev.copy(
            isConfigured = cfg.isConfigured,
            username = cfg.username,
            serverName = cfg.serverName,
            serverMachineId = cfg.serverMachineId,
            activeHomeUserUuid = cfg.activeHomeUserUuid,
            activeHomeUserTitle = cfg.activeHomeUserTitle,
            homeSessionLocked = cfg.homeSessionLocked,
            smbMappings = cfg.smbPathMappings,
            allowSmbDirectPath = cfg.allowSmbDirectPath,
            smbHostOverride = cfg.smbHostOverride,
            smbUsername = cfg.smbUsername,
            hasSmbPassword = cfg.smbPassword.isNotBlank(),
            smbDomain = cfg.smbDomain,
            smbAllowUnencryptedSmb2Fallback = cfg.smbAllowUnencryptedSmb2Fallback,
            preferredPlaybackMode = cfg.preferredPlaybackMode,
            remoteMaxBitrateKbps = cfg.remoteMaxBitrateKbps,
            transcodeMaxBitrateKbps = cfg.transcodeMaxBitrateKbps,
        )

    private fun isVerifiedUnboundHomeOwner(cfg: PlexConfig, profile: UserProfileEntity, roster: PlexUiState): Boolean {
        val owner = cfg.ownerUserUuid.trim()
        val user = roster.homeUsers.singleOrNull() ?: return false
        return !profile.isKidsProfile &&
            profile.plexHomeUserUuid.isNullOrBlank() &&
            owner.isNotEmpty() &&
            user.uuid.equals(owner, ignoreCase = true) &&
            !user.protected && !user.restricted &&
            cfg.homeUserTokens.keys.all { it.equals(owner, ignoreCase = true) }
    }

    private fun mustLockStoredHomeSession(cfg: PlexConfig, profile: UserProfileEntity, roster: PlexUiState): Boolean {
        if (!cfg.isConfigured) return false
        if (cfg.homeSessionLocked) return true
        val boundUser = profile.plexHomeUserUuid?.trim().orEmpty()
        if (!cfg.hasTrackedHomeUsers && boundUser.isEmpty()) return false
        val activeUser = cfg.activeHomeUserUuid.trim()
        return cfg.effectiveTokenForUser(strict = true).isBlank() ||
            if (boundUser.isNotEmpty()) {
                !activeUser.equals(boundUser, ignoreCase = true)
            } else {
                !activeUser.equals(cfg.ownerUserUuid.trim(), ignoreCase = true) ||
                    !isVerifiedUnboundHomeOwner(cfg, profile, roster)
            }
    }

    private fun isPlexSessionLocked(cfg: PlexConfig, state: MainUiState = ui.value): Boolean =
        state.plex.homeSessionLocked ||
            cfg.homeSessionLocked ||
            mustLockStoredHomeSession(cfg, state.activeProfile, state.plex)

    /** Initial state is exposed before Plex initialization can validate and rebind the saved session. */
    fun plexConfigToStartupUiState(cfg: PlexConfig, previous: PlexUiState): PlexUiState {
        val next = plexConfigToUiState(cfg, previous)
        if (!mustLockStoredHomeSession(cfg, ui.value.activeProfile, previous)) return next
        return next.copy(activeHomeUserUuid = "", activeHomeUserTitle = "", homeSessionLocked = true)
    }

    fun syncPlexArtworkAuth(cfg: PlexConfig, baseUrl: String? = activeEndpoint?.baseUrl) {
        if (!cfg.isConfigured || !isPlexModuleEnabled() || cfg.homeSessionLocked) {
            platform.clearPlexArtworkAuth()
            return
        }
        val candidateUrl = baseUrl?.trim()?.takeIf { cfg.hasConfiguredBaseUrl(it) }
            ?: cfg.lanBaseUrls.firstOrNull()
            ?: cfg.tailscaleBaseUrls.firstOrNull()
            ?: cfg.wanBaseUrls.firstOrNull()
        val origin = candidateUrl?.toParsedHttpUrlOrNull()
        val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers || cfg.homeSessionLocked)
        if (origin == null || token.isBlank()) {
            platform.clearPlexArtworkAuth()
            return
        }
        platform.setPlexArtworkAuth(origin, token)
    }

    /** Hydrate Plex state, race endpoints, and replay pending offline outbox when module is enabled. */
    suspend fun initializeFromStore() {
        if (!isPlexModuleEnabled()) return
        val expectedCredGen = plexCredentialGen.get()
        val expectedSession = plexSessionGen.get()
        val profile = ui.value.activeProfile
        val (cfg, smartRules) = withContext(ioDispatcher) {
            val loadedCfg = runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            val rules = runSuspendCatching {
                db.plexDownloadRuleDao().getForProfile(profile.id)
            }.getOrDefault(emptyList())
            loadedCfg to rules
        }
        val sessionValid = withContext(mainImmediate) {
            val state = ui.value
            if (!isPlexModuleEnabled(state) || plexCredentialGen.get() != expectedCredGen ||
                plexSessionGen.get() != expectedSession || state.activeProfile != profile
            ) return@withContext null
            val needsLock = mustLockStoredHomeSession(cfg, profile, state.plex)
            val initialPlex = plexConfigToStartupUiState(cfg, state.plex).copy(smartRules = smartRules)
            ui.update { cur ->
                val loaded = cur.copy(plex = initialPlex)
                if (needsLock) loaded.lockPlexHome() else loaded
            }
            if (needsLock) platform.clearPlexArtworkAuth() else syncPlexArtworkAuth(cfg)
            !needsLock
        } ?: return
        if (!sessionValid) {
            lockHomeForMissingToken(expectedSession, cfg)
            if (ui.value.plex.homeSessionLocked) loadHomeUsers()
            return
        }
        if (cfg.isConfigured) {
            if (!ui.value.plex.homeUsersHydrated || ui.value.plex.homeUsers.isEmpty()) {
                loadHomeUsers()
            }
            val winner = raceEndpoints(forceRefresh = false)
            if (winner != null) {
                flushOfflineProgressOutbox()
                if (ui.value.activeSection == NavSection.VOD_LIBRARY || ui.value.enabledModules.isPlexOnly) {
                    loadHomeHubs(forceRefresh = false)
                }
            }
        }
    }

    // ---- OAuth PIN + QR Sign-In ----

    fun startPinAuth() {
        if (!isPlexModuleEnabled()) return
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        pinAuthJob?.cancel()
        val attemptGen = plexAuthAttemptGen.incrementAndGet()
        val expectedCredGen = plexCredentialGen.get()
        ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    isSigningIn = true,
                    pinId = 0L,
                    pinCode = "",
                    pinExpiresAtEpochSec = 0L,
                    pinExpiresAtText = "",
                    errorMessage = null,
                ),
            )
        }
        pinAuthJob = scope.launch {
            val existingCfg = withContext(ioDispatcher) {
                runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            }
            val clientId = existingCfg.clientIdentifier.ifBlank { PlexClient.generateClientIdentifier() }
            val plexClient = getOrCreateClient()
            val pinRes = withContext(ioDispatcher) {
                runSuspendCatching {
                    plexClient.createPin(
                        clientIdentifier = clientId,
                        product = PlexClient.PLEX_PRODUCT,
                        platform = plexPlatformName(),
                        platformVersion = plexPlatformVersion(),
                        device = plexDevice(),
                        deviceName = plexDeviceName(),
                    )
                }
            }
            val pin = pinRes.getOrElse { err ->
                if (err is CancellationException) throw err
                if (plexAuthAttemptGen.get() == attemptGen) {
                    ui.update { cur ->
                        cur.copy(
                            plex = cur.plex.copy(
                                isSigningIn = false,
                                errorMessage = scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_AUTH_FAILED),
                            ),
                        )
                    }
                }
                return@launch
            }
            if (plexAuthAttemptGen.get() != attemptGen || !isPlexModuleEnabled()) return@launch
            val expiresEpochSec = parseIsoEpochSec(pin.expiresAt) ?: ((clock() / 1000L) + 900L)
            ui.update { cur ->
                cur.copy(
                    plex = cur.plex.copy(
                        isSigningIn = true,
                        pinId = pin.id,
                        pinCode = pin.code,
                        pinLinkUrl = pin.linkUrl,
                        pinExpiresAtEpochSec = expiresEpochSec,
                        pinExpiresAtText = pin.expiresAt,
                        errorMessage = null,
                    ),
                )
            }
            val deadlineMs = platform.elapsedRealtime() + PIN_TIMEOUT_MS
            var attempts = 0
            while (isActive &&
                plexAuthAttemptGen.get() == attemptGen &&
                isPlexModuleEnabled() &&
                platform.elapsedRealtime() < deadlineMs &&
                attempts++ < MAX_PIN_POLL_ATTEMPTS
            ) {
                delay(pinPollIntervalMs)
                if (!isActive || plexAuthAttemptGen.get() != attemptGen || !isPlexModuleEnabled()) return@launch
                val polled = withContext(ioDispatcher) {
                    runSuspendCatching {
                        plexClient.pollPin(
                            pinId = pin.id,
                            clientIdentifier = clientId,
                            product = PlexClient.PLEX_PRODUCT,
                            platform = plexPlatformName(),
                            platformVersion = plexPlatformVersion(),
                            device = plexDevice(),
                            deviceName = plexDeviceName(),
                        )
                    }
                }.getOrNull() ?: continue
                if (polled.isAuthorized) {
                    val discoveryRes = withContext(ioDispatcher) {
                        runSuspendCatching {
                            val servers = plexClient.fetchResources(
                                accountToken = polled.authToken,
                                clientIdentifier = clientId,
                                product = PlexClient.PLEX_PRODUCT,
                                platform = plexPlatformName(),
                                platformVersion = plexPlatformVersion(),
                                device = plexDevice(),
                                deviceName = plexDeviceName(),
                            )
                            val users = runSuspendCatching {
                                plexClient.fetchHomeUsers(
                                    accountToken = polled.authToken,
                                    clientIdentifier = clientId,
                                    product = PlexClient.PLEX_PRODUCT,
                                    platform = plexPlatformName(),
                                    platformVersion = plexPlatformVersion(),
                                    device = plexDevice(),
                                    deviceName = plexDeviceName(),
                                )
                            }.getOrDefault(emptyList())
                            servers to users
                        }
                    }
                    val (servers, users) = discoveryRes.getOrElse { err ->
                        if (err is CancellationException) throw err
                        if (plexAuthAttemptGen.get() == attemptGen) {
                            ui.update { cur ->
                                cur.copy(
                                    plex = cur.plex.copy(
                                        isSigningIn = false,
                                        pinCode = "",
                                        errorMessage = scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_AUTH_FAILED),
                                    ),
                                )
                            }
                        }
                        return@launch
                    }
                    val primaryServer = servers.firstOrNull { it.owned && it.connections.isNotEmpty() }
                        ?: servers.firstOrNull { it.connections.isNotEmpty() }
                        ?: servers.firstOrNull()
                    if (primaryServer == null) {
                        if (plexAuthAttemptGen.get() == attemptGen) {
                            ui.update { cur ->
                                cur.copy(
                                    plex = cur.plex.copy(
                                        isSigningIn = false,
                                        pinCode = "",
                                        errorMessage = str(VmStringKey.PLEX_ERR_NO_SERVER_FOUND),
                                    ),
                                )
                            }
                        }
                        return@launch
                    }
                    val adminUser = users.firstOrNull { it.admin } ?: users.firstOrNull()
                    val committed = withContext(NonCancellable + ioDispatcher) {
                        configMutex.withLock {
                            if (plexCredentialGen.get() != expectedCredGen ||
                                plexAuthAttemptGen.get() != attemptGen ||
                                !isPlexModuleEnabled()
                            ) {
                                return@withLock null
                            }
                            val prev = runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                            val oauthResetSmb = prev.isConfigured && (
                                prev.accountToken.trim() != polled.authToken.trim() ||
                                    (prev.serverMachineId.isNotBlank() && !prev.serverMachineId.equals(primaryServer.clientIdentifier, ignoreCase = true))
                                )
                            val updated = prev.copy(
                                enabled = true,
                                accountToken = polled.authToken,
                                clientIdentifier = clientId,
                                username = adminUser?.username?.ifBlank { adminUser.title } ?: prev.username,
                                serverName = primaryServer.name,
                                serverMachineId = primaryServer.clientIdentifier,
                                serverAccessToken = primaryServer.accessToken.ifBlank { polled.authToken },
                                ownerUserUuid = adminUser?.uuid.orEmpty(),
                                activeHomeUserUuid = adminUser?.uuid.orEmpty(),
                                activeHomeUserTitle = adminUser?.title.orEmpty(),
                                homeUserTokens = emptyMap(),
                                homeSessionLocked = false,
                                lanBaseUrls = primaryServer.lanBaseUrls,
                                tailscaleBaseUrls = primaryServer.tailscaleBaseUrls,
                                wanBaseUrls = primaryServer.wanBaseUrls,
                                smbPathMappings = if (oauthResetSmb) emptyList() else prev.smbPathMappings,
                                smbHostOverride = if (oauthResetSmb) "" else prev.smbHostOverride,
                                smbUsername = if (oauthResetSmb) "" else prev.smbUsername,
                                smbPassword = if (oauthResetSmb) "" else prev.smbPassword,
                                smbDomain = if (oauthResetSmb) "" else prev.smbDomain,
                                smbAllowUnencryptedSmb2Fallback = if (oauthResetSmb) false else prev.smbAllowUnencryptedSmb2Fallback,
                            )
                            secretStore.setPlexConfig(updated)
                            host.refreshActiveConfiguredSecrets()
                            val committedCredGen = plexCredentialGen.incrementAndGet()
                            plexSessionGen.incrementAndGet()
                            updated to committedCredGen
                        }
                    } ?: return@launch

                    val (savedCfg, committedCredGen) = committed
                    plexClient.clearCache()
                    activeEndpoint = null
                    withContext(mainImmediate) {
                        if (plexCredentialGen.get() != committedCredGen) return@withContext
                        syncPlexArtworkAuth(savedCfg)
                        ui.update { cur ->
                            cur.copy(
                                plex = plexConfigToUiState(savedCfg, cur.plex).copy(
                                    isSigningIn = false,
                                    pinId = 0L,
                                    pinCode = "",
                                    pinExpiresAtEpochSec = 0L,
                                    pinExpiresAtText = "",
                                    homeUsers = users,
                                    homeUsersHydrated = users.isNotEmpty(),
                                    errorMessage = null,
                                    homeSessionLocked = false,
                                    sessionRevision = cur.plex.sessionRevision + 1,
                                ),
                            )
                        }
                        showToast(str(VmStringKey.PLEX_CONNECTED_TOAST, savedCfg.serverName.ifBlank { savedCfg.username }))
                    }
                    val winner = raceEndpoints(forceRefresh = true)
                    if (winner != null) {
                        loadHomeHubs(forceRefresh = true)
                    }
                    return@launch
                }
            }
            if (plexAuthAttemptGen.get() == attemptGen && isPlexModuleEnabled()) {
                ui.update { cur ->
                    cur.copy(
                        plex = cur.plex.copy(
                            isSigningIn = false,
                            pinId = 0L,
                            pinCode = "",
                            pinExpiresAtEpochSec = 0L,
                            pinExpiresAtText = "",
                            errorMessage = str(VmStringKey.PLEX_ERR_PIN_EXPIRED),
                        ),
                    )
                }
            }
        }
    }

    fun cancelAuth() {
        plexAuthAttemptGen.incrementAndGet()
        pinAuthJob?.cancel()
        pinAuthJob = null
        ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    isSigningIn = false,
                    pinId = 0L,
                    pinCode = "",
                    pinExpiresAtEpochSec = 0L,
                    pinExpiresAtText = "",
                    errorMessage = null,
                ),
            )
        }
    }

    // ---- Plex Home Users & 4-Digit PIN Switching ----

    fun loadHomeUsers() {
        if (!isPlexModuleEnabled()) return
        val sessionGen = plexSessionGen.get()
        val plexClient = getOrCreateClient()
        scope.launch {
            val usersRes = withContext(ioDispatcher) {
                runSuspendCatching {
                    val cfg = secretStore.getPlexConfig()
                    if (!cfg.isConfigured) return@runSuspendCatching emptyList()
                    plexClient.fetchHomeUsers(
                        accountToken = cfg.accountToken,
                        clientIdentifier = cfg.clientIdentifier,
                        platform = plexPlatformName(),
                        platformVersion = plexPlatformVersion(),
                        device = plexDevice(),
                        deviceName = plexDeviceName(),
                    )
                }
            }
            if (!isPlexModuleEnabled() || plexSessionGen.get() != sessionGen) return@launch
            usersRes.onSuccess { users ->
                val cfg = withContext(ioDispatcher) { runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig()) }
                if (!isPlexModuleEnabled() || plexSessionGen.get() != sessionGen) return@launch
                var reevaluateProfile: UserProfileEntity? = null
                withContext(mainImmediate) {
                    ui.update { cur ->
                        val hydrated = users.isNotEmpty()
                        val nextState = cur.copy(
                            plex = cur.plex.copy(
                                homeUsers = users,
                                homeUsersHydrated = hydrated || cur.plex.homeUsersHydrated,
                            ),
                        )
                        if (hydrated) {
                            val prof = nextState.activeProfile
                            val boundUuid = prof.plexHomeUserUuid?.trim().orEmpty()
                            val activeUuid = cfg.activeHomeUserUuid.trim()
                            val isSingletonOwner = isVerifiedUnboundHomeOwner(cfg, prof, nextState.plex)
                            val shouldReevaluate = boundUuid.isEmpty() && when {
                                nextState.plex.homeSessionLocked -> isSingletonOwner
                                users.size > 1 || users.any { it.protected || it.restricted } -> true
                                cfg.hasTrackedHomeUsers ->
                                    !isSingletonOwner || !activeUuid.equals(cfg.ownerUserUuid.trim(), ignoreCase = true)
                                else -> false
                            }
                            if (shouldReevaluate) reevaluateProfile = prof
                        }
                        nextState
                    }
                }
                reevaluateProfile?.let { onAppProfileSwitched(it) }
            }
        }
    }

    suspend fun switchHomeUser(userUuid: String, pin: String? = null): Boolean =
        switchHomeUserInternal(userUuid = userUuid, pin = pin, showErrorFeedback = true)

    /**
     * @param profileBindingSwitch true only for the internal profile-switch flow that rebinds to the
     *   new Dialbird profile's own bound Plex Home user; every other caller is gated by
     *   [MainUiState.allowsPlexHomeSwitchTo] before any network call and again under [configMutex].
     */
    private suspend fun switchHomeUserInternal(
        userUuid: String,
        pin: String? = null,
        showErrorFeedback: Boolean = true,
        profileBindingSwitch: Boolean = false,
    ): Boolean {
        val cleanUuid = userUuid.trim()
        if (cleanUuid.isEmpty() || !isPlexModuleEnabled()) return false
        val gateProfileId = ui.value.activeProfile.id
        fun switchAllowed(): Boolean {
            if (profileBindingSwitch) return true
            val st = ui.value
            return st.activeProfile.id == gateProfileId && st.allowsPlexHomeSwitchTo(cleanUuid)
        }
        val allowedUpFront = profileBindingSwitch || configMutex.withLock { switchAllowed() }
        if (!allowedUpFront) {
            if (showErrorFeedback) {
                withContext(mainImmediate) { showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED)) }
            }
            return false
        }
        val sessionGen = plexSessionGen.get()
        val plexClient = getOrCreateClient()
        withContext(mainImmediate) {
            ui.update { cur -> cur.copy(plex = cur.plex.copy(isBusy = true, errorMessage = null)) }
        }
        val savedCfg = try {
            val switchRes = withContext(ioDispatcher) {
                runSuspendCatching {
                    val cfg = secretStore.getPlexConfig()
                    if (!cfg.isConfigured) throw IllegalStateException(str(VmStringKey.PLEX_NOT_CONNECTED))
                    val (switchedUser, userToken) = plexClient.switchHomeUser(
                        accountToken = cfg.accountToken,
                        userUuid = cleanUuid,
                        clientIdentifier = cfg.clientIdentifier,
                        pin = pin,
                        platform = plexPlatformName(),
                        platformVersion = plexPlatformVersion(),
                        device = plexDevice(),
                        deviceName = plexDeviceName(),
                    )
                    configMutex.withLock {
                        if (plexSessionGen.get() != sessionGen || !isPlexModuleEnabled() || !switchAllowed()) {
                            return@withLock null
                        }
                        val latest = secretStore.getPlexConfig()
                        val next = latest.copy(
                            ownerUserUuid = if (switchedUser.admin && latest.ownerUserUuid.isBlank()) switchedUser.uuid else latest.ownerUserUuid,
                            activeHomeUserUuid = switchedUser.uuid,
                            activeHomeUserTitle = switchedUser.title,
                            homeUserTokens = latest.homeUserTokens + (switchedUser.uuid to userToken),
                            homeSessionLocked = false,
                        )
                        secretStore.setPlexConfig(next)
                        host.refreshActiveConfiguredSecrets()
                        plexCredentialGen.incrementAndGet()
                        plexSessionGen.incrementAndGet()
                        next
                    }
                }
            }
            switchRes.getOrElse { err ->
                if (err is CancellationException) throw err
                if (showErrorFeedback) {
                    withContext(mainImmediate) {
                        val msg = scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED)
                        ui.update { cur -> cur.copy(plex = cur.plex.copy(isBusy = false, errorMessage = msg)) }
                        showToast(msg)
                    }
                }
                return false
            } ?: return false
        } finally {
            withContext(NonCancellable + mainImmediate) {
                ui.update { cur ->
                    if (!cur.plex.isBusy) cur else cur.copy(plex = cur.plex.copy(isBusy = false))
                }
            }
        }
        plexClient.clearCache()
        clearTrackedPartAndStreamSelections()
        plexHomeStale = true
        withContext(mainImmediate) {
            syncPlexArtworkAuth(savedCfg)
            ui.update { cur ->
                cur.copy(
                    plex = plexConfigToUiState(savedCfg, cur.plex).copy(
                        isBusy = false,
                        errorMessage = null,
                        homeSessionLocked = false,
                        hubs = emptyList(),
                        sections = emptyList(),
                        selectedSectionKey = null,
                        sectionItems = emptyList(),
                        sectionHasMore = false,
                        sectionNextOffset = 0,
                        detailItem = null,
                        detailChildren = emptyList(),
                        searchResults = emptyList(),
                        sessionRevision = cur.plex.sessionRevision + 1,
                    ),
                )
            }
        }
        if (activeEndpoint == null) {
            raceEndpoints(forceRefresh = false)
        }
        if (activeEndpoint != null) {
            loadHomeHubs(forceRefresh = true)
        }
        return true
    }

    /** Called by [ProfileController] via [ProfileHost.onProfileSwitched] when the Dialbird profile changes. */
    suspend fun onAppProfileSwitched(next: UserProfileEntity) {
        if (!isPlexModuleEnabled()) return
        val switchGen = profileSwitchGen.incrementAndGet()
        val entryActiveProfileId = ui.value.activeProfile.id
        fun isProfileSwitchSuperseded(): Boolean {
            val cur = ui.value
            return profileSwitchGen.get() != switchGen ||
                !isPlexModuleEnabled(cur) ||
                (cur.activeProfile.id != next.id && cur.activeProfile.id != entryActiveProfileId) ||
                (cur.activeProfile.isKidsProfile && !next.isKidsProfile)
        }
        val smartRules = withContext(ioDispatcher) {
            runSuspendCatching { db.plexDownloadRuleDao().getForProfile(next.id) }.getOrDefault(emptyList())
        }
        if (isProfileSwitchSuperseded()) return
        withContext(mainImmediate) {
            ui.update { cur -> cur.copy(plex = cur.plex.copy(smartRules = smartRules)) }
        }
        val cfg = withContext(ioDispatcher) {
            runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        if (!cfg.isConfigured || isProfileSwitchSuperseded()) return

        val targetHomeUuid = next.plexHomeUserUuid?.trim()?.takeIf { it.isNotEmpty() }
        val curHomeUuid = cfg.activeHomeUserUuid.trim()
        val hasTargetToken = targetHomeUuid != null &&
            cfg.effectiveTokenForUser(targetHomeUuid, strict = cfg.hasTrackedHomeUsers).isNotBlank()
        if (targetHomeUuid != null && curHomeUuid.equals(targetHomeUuid, ignoreCase = true) && hasTargetToken) {
            var shouldLoadHubs = false
            withContext(mainImmediate) {
                ui.update { cur ->
                    val nextSt = cur.copy(activeProfile = next)
                    val effRules = ParentalGate.effectiveRules(cur.parent, next)
                    val lockVod = effRules.restricted && effRules.lockReplays
                    val filteredSections = if (lockVod) emptyList() else cur.plex.sections.filter { allowsCategory(it.title, nextSt) }
                    val keptSectionKey = cur.plex.selectedSectionKey?.takeIf { k -> filteredSections.any { it.key == k } }
                    val filteredDetail = if (lockVod) null else cur.plex.detailItem?.takeIf {
                        allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                    }
                    val filteredHubs = if (lockVod) emptyList() else cur.plex.hubs.mapNotNull { hub ->
                        val items = hub.items.filter { allowsCategory(it.librarySectionTitle, nextSt, it.contentRating) }
                        if (items.isEmpty()) null else hub.copy(items = items)
                    }
                    shouldLoadHubs = !lockVod && (filteredSections.isEmpty() || filteredHubs.isEmpty())
                    cur.copy(
                        plex = cur.plex.copy(
                            homeSessionLocked = false,
                            errorMessage = null,
                            sections = filteredSections,
                            selectedSectionKey = keptSectionKey,
                            hubs = filteredHubs,
                            sectionItems = if (lockVod) emptyList() else cur.plex.sectionItems.filter {
                                allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                            },
                            detailItem = filteredDetail,
                            detailChildren = if (filteredDetail == null) emptyList() else cur.plex.detailChildren.filter {
                                allowsCategory(it.librarySectionTitle.ifBlank { filteredDetail.librarySectionTitle }, nextSt, ParentalGate.effectiveItemRating(it.contentRating, filteredDetail.contentRating))
                            },
                            searchResults = if (lockVod) emptyList() else cur.plex.searchResults.filter {
                                allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                            },
                        ),
                    )
                }
            }
            if (shouldLoadHubs && activeEndpoint != null) {
                loadHomeHubs(forceRefresh = false)
            }
            return
        }

        val currentPlexUi = ui.value.plex
        val rosterHydrated = currentPlexUi.homeUsersHydrated || currentPlexUi.homeUsers.isNotEmpty()
        val isSingleUserAdultOwner = isVerifiedUnboundHomeOwner(cfg, next, currentPlexUi) &&
            (curHomeUuid.isEmpty() || curHomeUuid.equals(cfg.ownerUserUuid.trim(), ignoreCase = true))
        if (isSingleUserAdultOwner) {
            val restoredResult = withContext(NonCancellable + ioDispatcher) {
                configMutex.withLock {
                    if (isProfileSwitchSuperseded()) return@withLock null
                    val latest = secretStore.getPlexConfig()
                    val cleanOwnerUuid = latest.ownerUserUuid.trim()
                    val latestActive = latest.activeHomeUserUuid.trim()
                    val nextCfg = if (cleanOwnerUuid.isNotEmpty() &&
                        (latest.homeSessionLocked || !latestActive.equals(cleanOwnerUuid, ignoreCase = true))
                    ) {
                        latest.copy(
                            activeHomeUserUuid = cleanOwnerUuid,
                            activeHomeUserTitle = latest.activeHomeUserTitle.ifBlank { latest.username },
                            homeSessionLocked = false,
                        ).also {
                            secretStore.setPlexConfig(it)
                            host.refreshActiveConfiguredSecrets()
                            plexCredentialGen.incrementAndGet()
                        }
                    } else {
                        latest
                    }
                    val tokenOk = nextCfg.effectiveTokenForUser(cleanOwnerUuid, strict = nextCfg.hasTrackedHomeUsers).isNotBlank()
                    if (!tokenOk) return@withLock null
                    val expectedSessionGen = plexSessionGen.incrementAndGet()
                    nextCfg to expectedSessionGen
                }
            }
            if (restoredResult != null) {
                val (restoredCfg, expectedSessionGen) = restoredResult
                var shouldLoadHubs = false
                withContext(mainImmediate) {
                    if (isProfileSwitchSuperseded() || plexSessionGen.get() != expectedSessionGen) return@withContext
                    syncPlexArtworkAuth(restoredCfg)
                    ui.update { cur ->
                        val nextSt = cur.copy(activeProfile = next)
                        val effRules = ParentalGate.effectiveRules(cur.parent, next)
                        val lockVod = effRules.restricted && effRules.lockReplays
                        val filteredSections = if (lockVod) emptyList() else cur.plex.sections.filter { allowsCategory(it.title, nextSt) }
                        val keptSectionKey = cur.plex.selectedSectionKey?.takeIf { k -> filteredSections.any { it.key == k } }
                        val filteredDetail = if (lockVod) null else cur.plex.detailItem?.takeIf {
                            allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                        }
                        shouldLoadHubs = !lockVod && (filteredSections.isEmpty() || cur.plex.hubs.isEmpty())
                        cur.copy(
                            plex = plexConfigToUiState(restoredCfg, cur.plex).copy(
                                homeSessionLocked = false,
                                sections = filteredSections,
                                selectedSectionKey = keptSectionKey,
                                hubs = if (lockVod) emptyList() else cur.plex.hubs.mapNotNull { hub ->
                                    val items = hub.items.filter { allowsCategory(it.librarySectionTitle, nextSt, it.contentRating) }
                                    if (items.isEmpty()) null else hub.copy(items = items)
                                },
                                sectionItems = if (lockVod) emptyList() else cur.plex.sectionItems.filter {
                                    allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                                },
                                detailItem = filteredDetail,
                                detailChildren = if (filteredDetail == null) emptyList() else cur.plex.detailChildren.filter {
                                    allowsCategory(it.librarySectionTitle.ifBlank { filteredDetail.librarySectionTitle }, nextSt, ParentalGate.effectiveItemRating(it.contentRating, filteredDetail.contentRating))
                                },
                                searchResults = if (lockVod) emptyList() else cur.plex.searchResults.filter {
                                    allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                                },
                                errorMessage = null,
                                sessionRevision = cur.plex.sessionRevision + 1,
                            ),
                        )
                    }
                    if (shouldLoadHubs) {
                        loadHomeHubs(forceRefresh = false)
                    }
                }
                return
            }
        }

        // Clear the active Home user session, cached responses, artwork auth, and UI slices BEFORE
        // attempting any Home user switch so the next profile never inherits the previous member's identity.
        browseJob?.cancel()
        detailJob?.cancel()
        plexClientInstance?.clearCache()
        clearTrackedPartAndStreamSelections()
        plexHomeStale = true
        val shouldLockUnbound = targetHomeUuid != null ||
            !rosterHydrated ||
            currentPlexUi.homeUsers.size > 1 ||
            currentPlexUi.homeUsers.any { it.protected || it.restricted } ||
            cfg.homeUserTokens.isNotEmpty() ||
            cfg.ownerUserUuid.isNotBlank()
        val clearedResult = withContext(NonCancellable + ioDispatcher) {
            configMutex.withLock {
                if (isProfileSwitchSuperseded()) return@withLock null
                val latest = secretStore.getPlexConfig()
                val nextCleared = latest.copy(
                    activeHomeUserUuid = "",
                    activeHomeUserTitle = "",
                    homeSessionLocked = shouldLockUnbound,
                )
                if (nextCleared != latest) {
                    secretStore.setPlexConfig(nextCleared)
                    host.refreshActiveConfiguredSecrets()
                    plexCredentialGen.incrementAndGet()
                }
                val expectedSessionGen = plexSessionGen.incrementAndGet()
                nextCleared to expectedSessionGen
            }
        } ?: return
        val (clearedCfg, expectedSessionGen) = clearedResult
        withContext(mainImmediate) {
            if (isProfileSwitchSuperseded() || plexSessionGen.get() != expectedSessionGen) return@withContext
            platform.clearPlexArtworkAuth()
            ui.update { cur ->
                cur.copy(
                    plex = plexConfigToUiState(clearedCfg, cur.plex).copy(
                        hubs = emptyList(),
                        sections = emptyList(),
                        selectedSectionKey = null,
                        sectionItems = emptyList(),
                        sectionHasMore = false,
                        sectionNextOffset = 0,
                        detailItem = null,
                        detailChildren = emptyList(),
                        searchResults = emptyList(),
                        isLoadingHome = false,
                        isLoadingItems = false,
                        isLoadingDetail = false,
                        errorMessage = null,
                        homeSessionLocked = shouldLockUnbound,
                        sessionRevision = cur.plex.sessionRevision + 1,
                    ),
                ).let { if (shouldLockUnbound) it.lockPlexHome() else it }
            }
            if (shouldLockUnbound) platform.publishWatchNext(emptyList(), clearedCfg)
        }

        if (targetHomeUuid == null) {
            if (!rosterHydrated && clearedCfg.isConfigured) {
                loadHomeUsers()
            }
            return
        }
        if (isProfileSwitchSuperseded() || plexSessionGen.get() != expectedSessionGen) return

        val cachedOfflineToken = clearedCfg.homeUserTokens.entries
            .firstOrNull { it.key.equals(targetHomeUuid, ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val switchedOnline = switchHomeUserInternal(
            userUuid = targetHomeUuid,
            pin = null,
            showErrorFeedback = cachedOfflineToken == null,
            profileBindingSwitch = true,
        )
        if (!switchedOnline) {
            if (isProfileSwitchSuperseded() || plexSessionGen.get() != expectedSessionGen) return
            if (cachedOfflineToken != null) {
                val cachedUpdated = withContext(NonCancellable + ioDispatcher) {
                    configMutex.withLock {
                        if (isProfileSwitchSuperseded() || plexSessionGen.get() != expectedSessionGen) {
                            return@withLock null
                        }
                        val latest = secretStore.getPlexConfig()
                        val matchedTitle = ui.value.plex.homeUsers
                            .firstOrNull { it.uuid.equals(targetHomeUuid, ignoreCase = true) }
                            ?.title
                            .orEmpty()
                        val matchedUuid = latest.homeUserTokens.keys
                            .firstOrNull { it.equals(targetHomeUuid, ignoreCase = true) }
                            ?: targetHomeUuid
                        val nextCfg = latest.copy(
                            activeHomeUserUuid = matchedUuid,
                            activeHomeUserTitle = matchedTitle.ifBlank { latest.activeHomeUserTitle },
                            homeSessionLocked = false,
                        )
                        secretStore.setPlexConfig(nextCfg)
                        host.refreshActiveConfiguredSecrets()
                        plexCredentialGen.incrementAndGet()
                        plexSessionGen.incrementAndGet()
                        nextCfg
                    }
                } ?: return
                plexClientInstance?.clearCache()
                withContext(mainImmediate) {
                    if (isProfileSwitchSuperseded()) return@withContext
                    syncPlexArtworkAuth(cachedUpdated)
                    ui.update { cur ->
                        cur.copy(
                            plex = plexConfigToUiState(cachedUpdated, cur.plex).copy(
                                hubs = emptyList(),
                                sections = emptyList(),
                                sectionItems = emptyList(),
                                detailItem = null,
                                detailChildren = emptyList(),
                                searchResults = emptyList(),
                                homeSessionLocked = false,
                                errorMessage = null,
                                sessionRevision = cur.plex.sessionRevision + 1,
                            ),
                        )
                    }
                }
            } else {
                // Fail closed: keep cleared/locked Plex state with error/PIN prompt rather than leaking previous user.
                withContext(mainImmediate) {
                    if (isProfileSwitchSuperseded() || plexSessionGen.get() != expectedSessionGen) return@withContext
                    platform.clearPlexArtworkAuth()
                    ui.update { cur ->
                        cur.copy(
                            plex = cur.plex.copy(
                                activeHomeUserUuid = "",
                                activeHomeUserTitle = "",
                                hubs = emptyList(),
                                sections = emptyList(),
                                selectedSectionKey = null,
                                sectionItems = emptyList(),
                                sectionHasMore = false,
                                sectionNextOffset = 0,
                                detailItem = null,
                                detailChildren = emptyList(),
                                searchResults = emptyList(),
                                homeSessionLocked = true,
                                errorMessage = cur.plex.errorMessage ?: str(VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED),
                            ),
                        )
                    }
                }
            }
        }
    }

    // ---- Manual Server / SMB Mappings / Preferences / Disconnect ----

    suspend fun configurePlexServerManually(
        serverUrl: String,
        token: String,
        serverName: String = "",
        serverMachineId: String = "",
        allowSmbDirectPath: Boolean? = null,
        smbHostOverride: String? = null,
    ): Boolean {
        if (!isPlexModuleEnabled()) return false
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) {
            ui.update { cur -> cur.copy(plex = cur.plex.copy(errorMessage = str(VmStringKey.PLEX_ERR_AUTH_FAILED))) }
            return false
        }
        val normalizedUrl = runCatching { PlexClient.normalizeServerBaseUrl(serverUrl) }.getOrElse { err ->
            ui.update { cur -> cur.copy(plex = cur.plex.copy(errorMessage = scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_AUTH_FAILED))) }
            return false
        }
        val plexClient = getOrCreateClient()
        val probe = withContext(ioDispatcher) {
            runSuspendCatching { plexClient.probeIdentity(normalizedUrl, cleanToken) }.getOrNull()
        }
        val resolvedMachineId = serverMachineId.trim().ifBlank { probe?.machineIdentifier.orEmpty() }
        val tier = probe?.tier ?: PlexClient.classifyConnectionTier(
            uri = normalizedUrl,
            address = normalizedUrl.toParsedHttpUrlOrNull()?.host.orEmpty(),
            local = false,
        )
        val saveResult = withContext(NonCancellable + ioDispatcher) {
            configMutex.withLock {
                if (ui.value.isMutationRestricted) return@withLock null
                val prev = runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                val clientId = prev.clientIdentifier.ifBlank { PlexClient.generateClientIdentifier() }
                val prevAcctTok = prev.accountToken.trim()
                val prevSrvTok = prev.serverAccessToken.trim()
                val tokenChanged = cleanToken != prevAcctTok && (prevSrvTok.isEmpty() || cleanToken != prevSrvTok)
                val prevMachineId = prev.serverMachineId.trim()
                val prevPrimaryUrl = prev.lanBaseUrls.firstOrNull()
                    ?: prev.tailscaleBaseUrls.firstOrNull()
                    ?: prev.wanBaseUrls.firstOrNull()
                val prevHost = prevPrimaryUrl?.toParsedHttpUrlOrNull()?.host.orEmpty()
                val newHost = normalizedUrl.toParsedHttpUrlOrNull()?.host.orEmpty()
                val machineIdChanged = prevMachineId.isNotEmpty() &&
                    resolvedMachineId.isNotEmpty() &&
                    !prevMachineId.equals(resolvedMachineId, ignoreCase = true)
                val fallbackHostChanged = (prevMachineId.isEmpty() || resolvedMachineId.isEmpty()) &&
                    prevPrimaryUrl != null &&
                    !prevHost.equals(newHost, ignoreCase = true)
                val serverChanged = machineIdChanged || fallbackHostChanged
                val resetIdentityAndRoutes = prev.isConfigured && (tokenChanged || serverChanged)
                val requestedHostOverride = smbHostOverride?.trim()
                val effectivePrevSmbHost = prev.smbHostOverride.trim().ifBlank { prevHost }
                val effectiveNextSmbHost = when {
                    requestedHostOverride != null -> requestedHostOverride.ifBlank { newHost }
                    resetIdentityAndRoutes -> newHost
                    else -> prev.smbHostOverride.trim().ifBlank { newHost }
                }
                val smbTargetChanged = (requestedHostOverride != null && requestedHostOverride != prev.smbHostOverride.trim()) ||
                    (effectivePrevSmbHost.isNotEmpty() && !effectivePrevSmbHost.equals(effectiveNextSmbHost, ignoreCase = true))
                val clearSmbCredsAndMappings = resetIdentityAndRoutes || smbTargetChanged
                val effectiveAllowSmb = allowSmbDirectPath ?: prev.allowSmbDirectPath
                val effectiveHostOverride = when {
                    requestedHostOverride != null -> requestedHostOverride
                    resetIdentityAndRoutes -> ""
                    else -> prev.smbHostOverride
                }
                val updated = prev.copy(
                    enabled = true,
                    accountToken = if (tokenChanged || prevAcctTok.isEmpty()) cleanToken else prev.accountToken,
                    clientIdentifier = clientId,
                    username = if (tokenChanged) "" else prev.username,
                    email = if (tokenChanged) "" else prev.email,
                    serverName = serverName.trim().ifBlank {
                        if (resetIdentityAndRoutes) "Plex Server" else prev.serverName.ifBlank { "Plex Server" }
                    },
                    serverMachineId = resolvedMachineId,
                    serverAccessToken = cleanToken,
                    ownerUserUuid = if (resetIdentityAndRoutes) "" else prev.ownerUserUuid,
                    activeHomeUserUuid = if (resetIdentityAndRoutes) "" else prev.activeHomeUserUuid,
                    activeHomeUserTitle = if (resetIdentityAndRoutes) "" else prev.activeHomeUserTitle,
                    homeUserTokens = if (resetIdentityAndRoutes) emptyMap() else prev.homeUserTokens,
                    homeSessionLocked = false,
                    lanBaseUrls = if (tier == PlexRouteTier.LAN_HTTP) listOf(normalizedUrl) else if (resetIdentityAndRoutes) emptyList() else prev.lanBaseUrls,
                    tailscaleBaseUrls = if (tier == PlexRouteTier.TAILSCALE) listOf(normalizedUrl) else if (resetIdentityAndRoutes) emptyList() else prev.tailscaleBaseUrls,
                    wanBaseUrls = if (tier == PlexRouteTier.WAN) listOf(normalizedUrl) else if (resetIdentityAndRoutes) emptyList() else prev.wanBaseUrls,
                    allowSmbDirectPath = effectiveAllowSmb,
                    smbHostOverride = effectiveHostOverride,
                    smbPathMappings = if (clearSmbCredsAndMappings) emptyList() else prev.smbPathMappings,
                    smbUsername = if (clearSmbCredsAndMappings) "" else prev.smbUsername,
                    smbPassword = if (clearSmbCredsAndMappings) "" else prev.smbPassword,
                    smbDomain = if (clearSmbCredsAndMappings) "" else prev.smbDomain,
                    smbAllowUnencryptedSmb2Fallback = if (clearSmbCredsAndMappings) false else prev.smbAllowUnencryptedSmb2Fallback,
                )
                secretStore.setPlexConfig(updated)
                host.refreshActiveConfiguredSecrets()
                plexCredentialGen.incrementAndGet()
                plexSessionGen.incrementAndGet()
                updated to resetIdentityAndRoutes
            }
        } ?: run {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val (savedCfg, resetIdentityAndRoutes) = saveResult
        plexClient.clearCache()
        if (resetIdentityAndRoutes) {
            clearTrackedPartAndStreamSelections()
            plexHomeStale = true
        }
        activeEndpoint = probe
        withContext(mainImmediate) {
            syncPlexArtworkAuth(savedCfg, probe?.baseUrl ?: normalizedUrl)
            ui.update { cur ->
                val basePlex = plexConfigToUiState(savedCfg, cur.plex)
                cur.copy(
                    plex = basePlex.copy(
                        homeUsers = if (resetIdentityAndRoutes) emptyList() else basePlex.homeUsers,
                        homeUsersHydrated = if (resetIdentityAndRoutes) false else basePlex.homeUsersHydrated,
                        hubs = if (resetIdentityAndRoutes) emptyList() else basePlex.hubs,
                        sections = if (resetIdentityAndRoutes) emptyList() else basePlex.sections,
                        selectedSectionKey = if (resetIdentityAndRoutes) null else basePlex.selectedSectionKey,
                        sectionItems = if (resetIdentityAndRoutes) emptyList() else basePlex.sectionItems,
                        sectionHasMore = if (resetIdentityAndRoutes) false else basePlex.sectionHasMore,
                        sectionNextOffset = if (resetIdentityAndRoutes) 0 else basePlex.sectionNextOffset,
                        detailItem = if (resetIdentityAndRoutes) null else basePlex.detailItem,
                        detailChildren = if (resetIdentityAndRoutes) emptyList() else basePlex.detailChildren,
                        searchResults = if (resetIdentityAndRoutes) emptyList() else basePlex.searchResults,
                        activeRouteTier = probe?.tier ?: tier,
                        activeBaseUrl = probe?.baseUrl ?: normalizedUrl,
                        activeRouteLatencyMs = probe?.latencyMs ?: 0L,
                        errorMessage = null,
                        homeSessionLocked = false,
                        sessionRevision = cur.plex.sessionRevision + 1,
                    ),
                )
            }
            showToast(str(VmStringKey.PLEX_CONNECTED_TOAST, savedCfg.serverName))
        }
        raceEndpointsAsync(forceRefresh = true)
        loadHomeHubs(forceRefresh = true)
        return true
    }

    /**
     * Performs a serialized read-modify-write on [secretStore] under [configMutex].
     * Aborts (returns `null`) if reading or writing [PlexConfig] throws, or if [requireMutationAllowed]
     * fails under [MainUiState.isMutationRestricted], so transient secret-store errors never overwrite
     * stored Plex credentials with a blank [PlexConfig].
     */
    private suspend fun mutatePlexConfig(
        requireMutationAllowed: Boolean = false,
        bumpSessionGen: Boolean = false,
        refreshSecrets: Boolean = false,
        transform: (PlexConfig) -> PlexConfig,
    ): PlexConfig? = withContext(ioDispatcher) {
        configMutex.withLock {
            if (requireMutationAllowed && ui.value.isMutationRestricted) {
                return@withLock null
            }
            val cur = try {
                secretStore.getPlexConfig()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                return@withLock null
            }
            val next = transform(cur)
            if (next != cur) {
                try {
                    secretStore.setPlexConfig(next)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    return@withLock null
                }
                if (refreshSecrets) {
                    host.refreshActiveConfiguredSecrets()
                }
                if (bumpSessionGen) {
                    plexSessionGen.incrementAndGet()
                }
            }
            next
        }
    }

    fun upsertSmbMapping(mapping: PlexSmbPathMapping) {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val cleanPrefix = mapping.serverPathPrefix.trim()
        val cleanShare = mapping.smbShare.trim().trim('/', '\\')
        if (cleanPrefix.isEmpty() || cleanShare.isEmpty()) return
        val normalizedMapping = mapping.copy(
            id = mapping.id.trim().ifBlank { "smb_${PlatformCrypto.generateUuid().replace("-", "").take(10)}" },
            serverPathPrefix = cleanPrefix,
            smbShare = cleanShare,
            smbSubdir = mapping.smbSubdir.trim().trim('/', '\\'),
        )
        scope.launch {
            val updated = mutatePlexConfig(
                requireMutationAllowed = true,
                bumpSessionGen = true,
            ) { cur ->
                val nextList = cur.smbPathMappings.filterNot {
                    it.id == normalizedMapping.id || it.serverPathPrefix.equals(cleanPrefix, ignoreCase = true)
                } + normalizedMapping
                cur.copy(smbPathMappings = nextList)
            } ?: return@launch
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(plex = plexConfigToUiState(updated, cur.plex)) }
            }
            if (isPlexModuleEnabled() && updated.isConfigured) {
                raceEndpoints(forceRefresh = true)
            }
        }
    }

    fun removeSmbMapping(mappingIdOrPrefix: String) {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val clean = mappingIdOrPrefix.trim()
        if (clean.isEmpty()) return
        scope.launch {
            val updated = mutatePlexConfig(
                requireMutationAllowed = true,
                bumpSessionGen = true,
            ) { cur ->
                cur.copy(
                    smbPathMappings = cur.smbPathMappings.filterNot {
                        it.id == clean || it.serverPathPrefix.equals(clean, ignoreCase = true)
                    },
                )
            } ?: return@launch
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(plex = plexConfigToUiState(updated, cur.plex)) }
            }
            if (isPlexModuleEnabled() && updated.isConfigured) {
                raceEndpoints(forceRefresh = true)
            }
        }
    }

    fun updateSmbCredentials(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ) {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        scope.launch {
            val updated = mutatePlexConfig(
                requireMutationAllowed = true,
                bumpSessionGen = true,
                refreshSecrets = true,
            ) { cur ->
                val cleanHost = smbHostOverride.trim()
                val cleanUser = smbUsername.trim()
                val cleanDomain = smbDomain.trim()
                val sameEndpoint = cur.smbHostOverride.trim().equals(cleanHost, ignoreCase = true) &&
                    cur.smbUsername.trim() == cleanUser &&
                    cur.smbDomain.trim() == cleanDomain
                val downgradeEncryption = !cur.smbAllowUnencryptedSmb2Fallback && smbAllowUnencryptedSmb2Fallback
                val resolvedPass = if (keepExistingPassword && smbPassword.isEmpty() && sameEndpoint && !downgradeEncryption) {
                    cur.smbPassword
                } else {
                    smbPassword
                }
                cur.copy(
                    allowSmbDirectPath = allowSmbDirectPath,
                    smbHostOverride = cleanHost,
                    smbUsername = cleanUser,
                    smbPassword = resolvedPass,
                    smbDomain = cleanDomain,
                    smbAllowUnencryptedSmb2Fallback = smbAllowUnencryptedSmb2Fallback,
                )
            } ?: return@launch
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(plex = plexConfigToUiState(updated, cur.plex)) }
            }
            if (isPlexModuleEnabled() && updated.isConfigured) {
                raceEndpoints(forceRefresh = true)
            }
        }
    }

    fun setPreferredPlaybackMode(mode: PlexPlaybackMode) {
        if (ui.value.isMutationRestricted) return
        scope.launch {
            val updated = mutatePlexConfig { cur ->
                cur.copy(preferredPlaybackMode = mode)
            } ?: return@launch
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(plex = cur.plex.copy(preferredPlaybackMode = updated.preferredPlaybackMode)) }
            }
        }
    }

    fun setRemoteMaxBitrateKbps(kbps: Int) {
        if (ui.value.isMutationRestricted) return
        val clamped = kbps.coerceAtLeast(0)
        scope.launch {
            val updated = mutatePlexConfig { cur ->
                cur.copy(remoteMaxBitrateKbps = clamped)
            } ?: return@launch
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(plex = cur.plex.copy(remoteMaxBitrateKbps = updated.remoteMaxBitrateKbps)) }
            }
        }
    }

    fun setTranscodeMaxBitrateKbps(kbps: Int) {
        if (ui.value.isMutationRestricted) return
        val clamped = kbps.coerceAtLeast(0)
        scope.launch {
            val updated = mutatePlexConfig { cur ->
                cur.copy(transcodeMaxBitrateKbps = clamped)
            } ?: return@launch
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(plex = cur.plex.copy(transcodeMaxBitrateKbps = updated.transcodeMaxBitrateKbps)) }
            }
        }
    }

    fun disconnectPlex() {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val prevCastPlex = host.activeCastTarget as? ActivePlaybackTarget.PlexItemTarget
        val prevLocalPlex = playback.activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val activeTarget = prevCastPlex ?: prevLocalPlex
        val activePosMs = if (prevCastPlex != null) {
            host.castPositionMs().coerceAtLeast(0L)
        } else {
            playback.slot0PositionMs()?.takeIf { it >= 0L }
                ?: plexBackgroundResumePosMs.takeIf { it > 0L }
                ?: 0L
        }
        val disconnectCredGen = plexCredentialGen.get()
        scope.launch(ioDispatcher) {
            val clearOutcome = withContext(NonCancellable) {
                configMutex.withLock {
                    if (plexCredentialGen.get() != disconnectCredGen) {
                        return@withLock Result.success(null)
                    }
                    val cur = runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                    runCatching { secretStore.clearPlexConfig() }
                        .map { cur }
                        .also { res ->
                            if (res.isSuccess) {
                                plexCredentialGen.incrementAndGet()
                                plexSessionGen.incrementAndGet()
                                plexAuthAttemptGen.incrementAndGet()
                                host.refreshActiveConfiguredSecrets()
                            }
                        }
                }
            }
            val prevCfg = clearOutcome.getOrElse {
                withContext(mainImmediate) {
                    showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                }
                return@launch
            } ?: return@launch

            val teardown = withContext(NonCancellable + mainImmediate) {
                val clientToClear = plexClientInstance
                val prevEndpoint = activeEndpoint
                val prevTranscode = takeActiveTranscodeSession(null)
                plexClientInstance = null
                activeEndpoint = null
                clearTrackedPartAndStreamSelections()
                plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                cancelPendingPlaybackPlan()
                pinAuthJob?.cancel()
                pinAuthJob = null
                raceJob?.cancel()
                raceJob = null
                browseJob?.cancel()
                browseJob = null
                detailJob?.cancel()
                detailJob = null
                heartbeatJob?.cancel()
                heartbeatJob = null
                platform.clearPlexArtworkAuth()
                if (host.pendingCastTarget is ActivePlaybackTarget.PlexItemTarget) {
                    host.cancelCastCredentialWarning()
                }
                if (prevCastPlex != null) host.disconnectCast()
                if (prevLocalPlex != null) playback.closeSinglePlayer()

                ui.update { cur ->
                    val updated = cur.copy(
                        plex = PlexUiState(
                            smartRules = cur.plex.smartRules,
                            sessionRevision = cur.plex.sessionRevision + 1,
                        ),
                        selectedOnDemandSourceKey = if (cur.selectedOnDemandSourceKey == "plex") "" else cur.selectedOnDemandSourceKey,
                    )
                    val nextSection = if (updated.activeSection == NavSection.VOD_LIBRARY && !updated.showOnDemandTab) {
                        if (updated.enabledModules.iptvLive) NavSection.TV_GUIDE else NavSection.HOME
                    } else {
                        updated.activeSection
                    }
                    updated.copy(activeSection = nextSection)
                }
                showToast(str(VmStringKey.PLEX_DISCONNECTED_TOAST))
                Triple(clientToClear, prevEndpoint, prevTranscode)
            }
            val (clientToClear, prevEndpoint, prevTranscode) = teardown
            if (prevCfg.isConfigured && activeTarget != null && clientToClear != null) {
                reportStoppedSafely(
                    plexClient = clientToClear,
                    cfg = prevCfg,
                    item = activeTarget.item,
                    plan = activeTarget.plan,
                    positionMs = activePosMs,
                    fallbackBaseUrl = prevEndpoint?.baseUrl.orEmpty(),
                )
            }
            if (prevTranscode != null && clientToClear != null) {
                stopTranscodeSessionBestEffort(clientToClear, prevTranscode)
            }
            runCatching { clientToClear?.clearCache() }
        }
    }

    // ---- Optimal Path Racing & Network-Change Re-Racing ----

    fun raceEndpointsAsync(forceRefresh: Boolean = false) {
        if (!isPlexModuleEnabled()) return
        raceJob?.cancel()
        raceJob = scope.launch {
            raceEndpoints(forceRefresh = forceRefresh)
        }
    }

    suspend fun raceEndpoints(
        forceRefresh: Boolean = false,
        sampleServerFilePath: String? = null,
    ): PlexEndpointProbeResult? {
        if (!isPlexModuleEnabled()) return null
        if (!forceRefresh) {
            activeEndpoint?.let { return it }
        }
        val sessionGen = plexSessionGen.get()
        val cfg = withContext(ioDispatcher) {
            runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        if (!cfg.isConfigured || !isPlexModuleEnabled() || plexSessionGen.get() != sessionGen) return null

        withContext(mainImmediate) {
            ui.update { cur -> cur.copy(plex = cur.plex.copy(isRacingEndpoint = true)) }
        }
        return try {
            val effectiveSamplePath = sampleServerFilePath?.trim()?.takeIf { it.isNotEmpty() }
                ?: ui.value.plex.detailItem?.primaryPart?.file?.takeIf { it.isNotBlank() }
                ?: ui.value.plex.hubs.asSequence().flatMap { it.items.asSequence() }
                    .firstOrNull { !it.primaryPart?.file.isNullOrBlank() }?.primaryPart?.file
                ?: cfg.smbPathMappings.firstOrNull()?.serverPathPrefix?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { "$it/probe" }

            val plexClient = getOrCreateClient()
            val racer = PlexEndpointRacer(
                plexClient = plexClient,
                smbProbe = { host, share, rel -> platform.probeSmbShare(cfg, host, share, rel) },
            )
            val winner = withContext(ioDispatcher) {
                runSuspendCatching {
                    racer.raceBestEndpoint(
                        config = cfg,
                        token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers || cfg.homeSessionLocked),
                        sampleServerFilePath = effectiveSamplePath,
                    )
                }.getOrNull()
            }
            if (!isPlexModuleEnabled() || plexSessionGen.get() != sessionGen) return null
            activeEndpoint = winner
            withContext(mainImmediate) {
                if (winner != null) {
                    syncPlexArtworkAuth(cfg, winner.baseUrl)
                } else {
                    platform.clearPlexArtworkAuth()
                }
                ui.update { cur ->
                    cur.copy(
                        plex = cur.plex.copy(
                            isRacingEndpoint = false,
                            activeRouteTier = winner?.tier,
                            activeBaseUrl = winner?.baseUrl.orEmpty(),
                            activeRouteLatencyMs = winner?.latencyMs ?: 0L,
                        ),
                    )
                }
            }
            winner
        } finally {
            withContext(NonCancellable + mainImmediate) {
                ui.update { cur ->
                    if (!cur.plex.isRacingEndpoint) cur else cur.copy(plex = cur.plex.copy(isRacingEndpoint = false))
                }
            }
        }
    }

    fun onNetworkConnectivityChanged() {
        if (!ui.value.enabledModules.plex || ui.value.plex.homeSessionLocked) return
        scope.launch {
            val cfg = withContext(ioDispatcher) {
                runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            }
            val state = ui.value
            if (!cfg.isConfigured || !isPlexModuleEnabled(state) || isPlexSessionLocked(cfg, state)) return@launch
            val winner = raceEndpoints(forceRefresh = true)
            if (winner != null) {
                flushOfflineProgressOutbox()
            }
        }
    }

    fun onForeground() {
        if (!ui.value.enabledModules.plex || ui.value.plex.homeSessionLocked) return
        scope.launch {
            val cfg = withContext(ioDispatcher) {
                runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            }
            val state = ui.value
            if (!cfg.isConfigured || !isPlexModuleEnabled(state) || isPlexSessionLocked(cfg, state)) return@launch
            val winner = raceEndpoints(forceRefresh = activeEndpoint == null)
            if (winner != null) {
                flushOfflineProgressOutbox()
                if (plexHomeStale) {
                    loadHomeHubs(forceRefresh = true)
                }
            }
        }
    }

    // ---- Browsing, Detail, Markers & Playback ----

    private suspend fun requireReachableEndpoint(): Pair<PlexConfig, PlexEndpointProbeResult>? {
        val cfg = withContext(ioDispatcher) {
            runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        if (!cfg.isConfigured) return null
        val ep = activeEndpoint ?: raceEndpoints(forceRefresh = false)
        return if (ep != null && cfg.hasConfiguredBaseUrl(ep.baseUrl)) cfg to ep else null
    }

    private fun clearLoadingItemsIfCurrent(loadSeq: Long) {
        if (browseLoadSeq.get() == loadSeq) {
            ui.update { cur ->
                if (!cur.plex.isLoadingItems) cur
                else cur.copy(plex = cur.plex.copy(isLoadingItems = false))
            }
        }
    }

    private fun clearLoadingDetailIfCurrent(loadSeq: Long) {
        if (detailLoadSeq.get() == loadSeq) {
            ui.update { cur ->
                if (!cur.plex.isLoadingDetail) cur
                else cur.copy(plex = cur.plex.copy(isLoadingDetail = false))
            }
        }
    }

    fun loadHomeHubs(forceRefresh: Boolean = false) {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        if (!forceRefresh && st.plex.isLoadingHome) return
        val myHomeSeq = homeLoadSeq.incrementAndGet()
        browseLoadSeq.incrementAndGet()
        browseJob?.cancel()
        val sessionGen = plexSessionGen.get()
        val plexClient = getOrCreateClient()
        ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    isLoadingHome = true,
                    isLoadingItems = false,
                    errorMessage = null,
                    selectedSectionKey = null,
                ),
            )
        }
        val job = scope.launch {
            try {
                val pair = requireReachableEndpoint()
                if (pair == null) {
                    if (plexSessionGen.get() == sessionGen && isPlexModuleEnabled()) {
                        ui.update { cur ->
                            cur.copy(
                                plex = cur.plex.copy(
                                    isLoadingHome = false,
                                    errorMessage = str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE),
                                ),
                            )
                        }
                    }
                    return@launch
                }
                val (cfg, ep) = pair
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) {
                    if (plexSessionGen.get() == sessionGen && isPlexModuleEnabled()) {
                        lockHomeForMissingToken(sessionGen, cfg)
                    }
                    return@launch
                }
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        if (forceRefresh) plexClient.clearCache()
                        SyncRequests.run {
                            val sections = plexClient.fetchSections(
                                baseUrl = ep.baseUrl,
                                token = token,
                                clientIdentifier = cfg.clientIdentifier,
                                forceRefresh = forceRefresh,
                            )
                            val hubs = plexClient.fetchHomeHubs(
                                baseUrl = ep.baseUrl,
                                token = token,
                                clientIdentifier = cfg.clientIdentifier,
                                forceRefresh = forceRefresh,
                            )
                            sections to hubs
                        }
                    }
                }
                val postSt = ui.value
                val postEffRules = ParentalGate.effectiveRules(postSt.parent, postSt.activeProfile)
                if (plexSessionGen.get() != sessionGen || postSt.plex.homeSessionLocked || !isPlexModuleEnabled(postSt) || (postEffRules.restricted && postEffRules.lockReplays)) {
                    return@launch
                }
                res.onSuccess { (sections, hubs) ->
                    plexHomeStale = false
                    val allowedSections = sections.filter { allowsCategory(it.title, postSt) }
                    val allowedHubs = hubs.mapNotNull { hub ->
                        val filteredItems = hub.items.filter { allowsCategory(it.librarySectionTitle, postSt, it.contentRating) }
                        if (filteredItems.isEmpty()) null else hub.copy(items = filteredItems)
                    }
                    val continueItems = allowedHubs.firstOrNull {
                        it.hubIdentifier.contains("continue", ignoreCase = true) ||
                            it.hubIdentifier.contains("onDeck", ignoreCase = true)
                    }?.items.orEmpty()
                    platform.publishWatchNext(continueItems, cfg)
                    ui.update { cur ->
                        if (cur.plex.homeSessionLocked || plexSessionGen.get() != sessionGen) return@update cur
                        cur.copy(
                            plex = cur.plex.copy(
                                isLoadingHome = false,
                                sections = allowedSections,
                                hubs = allowedHubs,
                                errorMessage = null,
                            ),
                        )
                    }
                    onSmartDownloadSyncRequested?.invoke(cfg, ep.baseUrl, ep.tier)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ui.update { cur ->
                        cur.copy(
                            plex = cur.plex.copy(
                                isLoadingHome = false,
                                errorMessage = scrubErrorMessage(err.message, VmStringKey.VOD_ERR_LOAD_FAILED),
                            ),
                        )
                    }
                }
            } finally {
                if (homeLoadSeq.get() == myHomeSeq) {
                    ui.update { cur ->
                        if (!cur.plex.isLoadingHome) cur
                        else cur.copy(plex = cur.plex.copy(isLoadingHome = false))
                    }
                }
            }
        }
        job.invokeOnCompletion {
            if (homeLoadSeq.get() == myHomeSeq) {
                ui.update { cur ->
                    if (!cur.plex.isLoadingHome) cur
                    else cur.copy(plex = cur.plex.copy(isLoadingHome = false))
                }
            }
        }
        browseJob = job
    }

    fun selectSection(sectionKey: String?) {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        if (sectionKey == null) {
            browseLoadSeq.incrementAndGet()
            browseJob?.cancel()
            ui.update { cur ->
                cur.copy(
                    plex = cur.plex.copy(
                        selectedSectionKey = null,
                        sectionItems = emptyList(),
                        sectionHasMore = false,
                        sectionNextOffset = 0,
                        isLoadingItems = false,
                    ),
                )
            }
            if (st.plex.hubs.isEmpty()) loadHomeHubs(forceRefresh = false)
            return
        }
        val target = st.plex.sections.firstOrNull { it.key == sectionKey }
        if (target != null && !allowsCategory(target.title, st)) return
        ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    selectedSectionKey = sectionKey,
                    sectionItems = emptyList(),
                    sectionHasMore = false,
                    sectionNextOffset = 0,
                ),
            )
        }
        loadSectionItems(sectionKey, limit = 60, offset = 0, append = false)
    }

    fun loadSectionItems(
        sectionKey: String,
        limit: Int = 60,
        offset: Int = 0,
        append: Boolean = offset > 0,
    ) {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        val myBrowseSeq = browseLoadSeq.incrementAndGet()
        browseJob?.cancel()
        val sessionGen = plexSessionGen.get()
        val plexClient = getOrCreateClient()
        ui.update { cur ->
            cur.copy(plex = cur.plex.copy(isLoadingItems = true, errorMessage = null))
        }
        val job = scope.launch {
            try {
                val pair = requireReachableEndpoint()
                if (pair == null) {
                    if (browseLoadSeq.get() == myBrowseSeq && plexSessionGen.get() == sessionGen && isPlexModuleEnabled()) {
                        ui.update { cur ->
                            cur.copy(
                                plex = cur.plex.copy(
                                    isLoadingItems = false,
                                    errorMessage = str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE),
                                ),
                            )
                        }
                    }
                    return@launch
                }
                val (cfg, ep) = pair
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) {
                    if (browseLoadSeq.get() == myBrowseSeq && plexSessionGen.get() == sessionGen && isPlexModuleEnabled()) {
                        lockHomeForMissingToken(sessionGen, cfg)
                    }
                    return@launch
                }
                val clampedLimit = limit.coerceIn(1, 200)
                val safeOffset = offset.coerceAtLeast(0)
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        SyncRequests.run {
                            plexClient.fetchSectionItems(
                                baseUrl = ep.baseUrl,
                                token = token,
                                clientIdentifier = cfg.clientIdentifier,
                                sectionKey = sectionKey,
                                start = safeOffset,
                                size = clampedLimit,
                            )
                        }
                    }
                }
                val postSt = ui.value
                if (browseLoadSeq.get() != myBrowseSeq || plexSessionGen.get() != sessionGen || !isPlexModuleEnabled(postSt)) return@launch
                res.onSuccess { items ->
                    val allowed = items.filter { allowsCategory(it.librarySectionTitle, postSt, it.contentRating) }
                    ui.update { cur ->
                        if (cur.plex.homeSessionLocked || plexSessionGen.get() != sessionGen) return@update cur
                        val merged = if (append) (cur.plex.sectionItems + allowed).distinctBy { it.ratingKey } else allowed
                        cur.copy(
                            plex = cur.plex.copy(
                                sectionItems = merged,
                                sectionHasMore = items.size >= clampedLimit,
                                sectionNextOffset = safeOffset + items.size,
                                isLoadingItems = false,
                                errorMessage = null,
                            ),
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ui.update { cur ->
                        cur.copy(
                            plex = cur.plex.copy(
                                isLoadingItems = false,
                                errorMessage = scrubErrorMessage(err.message, VmStringKey.VOD_ERR_LOAD_FAILED),
                            ),
                        )
                    }
                }
            } finally {
                clearLoadingItemsIfCurrent(myBrowseSeq)
            }
        }
        job.invokeOnCompletion { clearLoadingItemsIfCurrent(myBrowseSeq) }
        browseJob = job
    }

    fun loadChildren(ratingKey: String) {
        val st = ui.value
        val cleanKey = ratingKey.trim()
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (cleanKey.isEmpty() || !isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked) return
        if (effRules.restricted && effRules.lockReplays) return
        val myDetailSeq = detailLoadSeq.incrementAndGet()
        detailJob?.cancel()
        val sessionGen = plexSessionGen.get()
        val plexClient = getOrCreateClient()
        ui.update { cur -> cur.copy(plex = cur.plex.copy(isLoadingDetail = true)) }
        val job = scope.launch {
            try {
                val pair = requireReachableEndpoint() ?: return@launch
                val (cfg, ep) = pair
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) {
                    if (detailLoadSeq.get() == myDetailSeq) {
                        lockHomeForMissingToken(sessionGen, cfg)
                    }
                    return@launch
                }
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        SyncRequests.run {
                            plexClient.fetchChildren(
                                baseUrl = ep.baseUrl,
                                token = token,
                                clientIdentifier = cfg.clientIdentifier,
                                ratingKey = cleanKey,
                            )
                        }
                    }
                }
                val postSt = ui.value
                if (detailLoadSeq.get() != myDetailSeq || plexSessionGen.get() != sessionGen || !isPlexModuleEnabled(postSt)) return@launch
                res.onSuccess { children ->
                    ui.update { cur ->
                        if (cur.plex.homeSessionLocked || plexSessionGen.get() != sessionGen) return@update cur
                        val parentSection = cur.plex.detailItem?.librarySectionTitle.orEmpty()
                        val parentRating = cur.plex.detailItem?.contentRating.orEmpty()
                        cur.copy(
                            plex = cur.plex.copy(
                                detailChildren = children.mapNotNull { child ->
                                    val effSection = child.librarySectionTitle.ifBlank { parentSection }
                                    val effRating = ParentalGate.effectiveItemRating(child.contentRating, parentRating)
                                    if (!allowsCategory(effSection, postSt, effRating)) {
                                        null
                                    } else if (child.contentRating == effRating && child.librarySectionTitle == effSection) {
                                        child
                                    } else {
                                        child.copy(librarySectionTitle = effSection, contentRating = effRating)
                                    }
                                },
                                isLoadingDetail = false,
                            ),
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ui.update { cur -> cur.copy(plex = cur.plex.copy(isLoadingDetail = false)) }
                }
            } finally {
                clearLoadingDetailIfCurrent(myDetailSeq)
            }
        }
        job.invokeOnCompletion { clearLoadingDetailIfCurrent(myDetailSeq) }
        detailJob = job
    }

    private fun findResidentAncestor(item: PlexMediaItem, state: MainUiState): PlexMediaItem? {
        val parentKey = item.parentRatingKey.trim()
        val grandparentKey = item.grandparentRatingKey.trim()
        if (parentKey.isEmpty() && grandparentKey.isEmpty()) return null
        val candidates = sequenceOf(state.plex.detailItem).filterNotNull() +
            state.plex.detailChildren.asSequence() +
            state.plex.sectionItems.asSequence() +
            state.plex.searchResults.asSequence() +
            state.plex.hubs.asSequence().flatMap { it.items.asSequence() }
        return candidates.firstOrNull { candidate ->
            val rk = candidate.ratingKey.trim()
            rk.isNotEmpty() &&
                candidate.contentRating.isNotBlank() &&
                (rk == grandparentKey || rk == parentKey)
        }
    }

    fun openItemDetail(item: PlexMediaItem) {
        val st = ui.value
        // Seasons/episodes usually carry no rating of their own: inherit the resident parent show/season
        // detail rating so the parental ceiling (which fails closed on blank) can evaluate them.
        val residentAncestor = findResidentAncestor(item, st)
        val inheritedRating = ParentalGate.effectiveItemRating(
            item.contentRating,
            residentAncestor?.contentRating,
        )
        val inheritedSection = item.librarySectionTitle.ifBlank { residentAncestor?.librarySectionTitle.orEmpty() }
        if (!isPlexModuleEnabled(st) ||
            !st.plex.isConfigured ||
            st.plex.homeSessionLocked ||
            !allowsCategory(inheritedSection, st, inheritedRating)
        ) return
        val item = if ((item.contentRating.isBlank() && inheritedRating.isNotBlank()) ||
            (item.librarySectionTitle.isBlank() && inheritedSection.isNotBlank())
        ) {
            item.copy(
                contentRating = if (item.contentRating.isBlank()) inheritedRating else item.contentRating,
                librarySectionTitle = inheritedSection,
            )
        } else {
            item
        }
        ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    detailItem = item,
                    detailChildren = emptyList(),
                    isLoadingDetail = true,
                ),
            )
        }
        val myDetailSeq = detailLoadSeq.incrementAndGet()
        detailJob?.cancel()
        val sessionGen = plexSessionGen.get()
        val plexClient = getOrCreateClient()
        val job = scope.launch {
            try {
                val pair = requireReachableEndpoint() ?: return@launch
                val (cfg, ep) = pair
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) {
                    if (detailLoadSeq.get() == myDetailSeq) {
                        lockHomeForMissingToken(sessionGen, cfg)
                    }
                    return@launch
                }
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        SyncRequests.run {
                            var fullItem = plexClient.fetchMetadataDetail(
                                baseUrl = ep.baseUrl,
                                token = token,
                                clientIdentifier = cfg.clientIdentifier,
                                ratingKey = item.ratingKey,
                                forceRefresh = true,
                            )?.let { fetched ->
                                val effRating = ParentalGate.effectiveItemRating(fetched.contentRating, item.contentRating)
                                val effSection = fetched.librarySectionTitle.ifBlank { item.librarySectionTitle }
                                if (fetched.contentRating == effRating && fetched.librarySectionTitle == effSection) {
                                    fetched
                                } else {
                                    fetched.copy(contentRating = effRating, librarySectionTitle = effSection)
                                }
                            } ?: item
                            if (fullItem.contentRating.isBlank()) {
                                val ancestorKey = fullItem.grandparentRatingKey.ifBlank { fullItem.parentRatingKey }
                                if (ancestorKey.isNotBlank() && ancestorKey != fullItem.ratingKey) {
                                    val ancestor = runSuspendCatching {
                                        plexClient.fetchMetadataDetail(
                                            baseUrl = ep.baseUrl,
                                            token = token,
                                            clientIdentifier = cfg.clientIdentifier,
                                            ratingKey = ancestorKey,
                                            forceRefresh = false,
                                        )
                                    }.getOrNull()
                                    if (ancestor != null && (ancestor.contentRating.isNotBlank() || ancestor.librarySectionTitle.isNotBlank())) {
                                        fullItem = fullItem.copy(
                                            contentRating = ParentalGate.effectiveItemRating(fullItem.contentRating, ancestor.contentRating),
                                            librarySectionTitle = fullItem.librarySectionTitle.ifBlank { ancestor.librarySectionTitle },
                                        )
                                    }
                                }
                            }
                            val children = if (fullItem.type.equals("show", ignoreCase = true) ||
                                fullItem.type.equals("season", ignoreCase = true)
                            ) {
                                plexClient.fetchChildren(
                                    baseUrl = ep.baseUrl,
                                    token = token,
                                    clientIdentifier = cfg.clientIdentifier,
                                    ratingKey = fullItem.ratingKey,
                                )
                            } else {
                                emptyList()
                            }
                            fullItem to children
                        }
                    }
                }
                val postSt = ui.value
                if (detailLoadSeq.get() != myDetailSeq || plexSessionGen.get() != sessionGen || !isPlexModuleEnabled(postSt)) return@launch
                res.onSuccess { (fullItem, children) ->
                    val itemAllowed = allowsCategory(fullItem.librarySectionTitle, postSt, fullItem.contentRating)
                    ui.update { cur ->
                        if (cur.plex.homeSessionLocked || plexSessionGen.get() != sessionGen || cur.plex.detailItem?.ratingKey != item.ratingKey) {
                            cur
                        } else if (!itemAllowed) {
                            cur.copy(
                                plex = cur.plex.copy(
                                    detailItem = null,
                                    detailChildren = emptyList(),
                                    isLoadingDetail = false,
                                ),
                            )
                        } else {
                            cur.copy(
                                plex = cur.plex.copy(
                                    detailItem = fullItem,
                                    detailChildren = children.mapNotNull { child ->
                                        val effSection = child.librarySectionTitle.ifBlank { fullItem.librarySectionTitle }
                                        val effRating = ParentalGate.effectiveItemRating(child.contentRating, fullItem.contentRating)
                                        if (!allowsCategory(effSection, postSt, effRating)) {
                                            null
                                        } else if (child.contentRating == effRating && child.librarySectionTitle == effSection) {
                                            child
                                        } else {
                                            child.copy(librarySectionTitle = effSection, contentRating = effRating)
                                        }
                                    },
                                    isLoadingDetail = false,
                                ),
                            )
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ui.update { cur -> cur.copy(plex = cur.plex.copy(isLoadingDetail = false)) }
                }
            } finally {
                clearLoadingDetailIfCurrent(myDetailSeq)
            }
        }
        job.invokeOnCompletion { clearLoadingDetailIfCurrent(myDetailSeq) }
        detailJob = job
    }

    /**
     * Resolves a Plex deep link (`dialbird://plex/<serverMachineId>/<ratingKey>`), preferring
     * remote metadata detail when reachable and falling back to any completed offline download.
     */
    suspend fun openDeepLinkItem(
        serverMachineId: String,
        ratingKey: String,
        parentalRules: ParentRules,
        onReady: (PlexMediaItem) -> Unit,
    ) {
        val st = ui.value
        if (!isPlexModuleEnabled(st) || (parentalRules.restricted && parentalRules.lockReplays)) return
        val session = plexSessionGen.get()
        fun current(): Boolean {
            val now = ui.value
            return plexSessionGen.get() == session && isPlexModuleEnabled(now) && !now.plex.homeSessionLocked &&
                now.activeProfile == st.activeProfile && now.parent == st.parent &&
                now.plex.serverMachineId == st.plex.serverMachineId && now.plex.activeHomeUserUuid == st.plex.activeHomeUserUuid
        }
        if (!current()) return
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return
        val cfg = withContext(ioDispatcher) { runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig()) }
        val cleanServer = serverMachineId.trim()
        if (cleanServer.isNotEmpty() && cfg.serverMachineId.isNotEmpty() && cleanServer != cfg.serverMachineId) {
            return
        }

        val profileId = st.activeProfile.id
        val effectiveServerId = cleanServer.ifBlank { cfg.serverMachineId }
        val offlineDl = withContext(ioDispatcher) {
            listOf("plex_episode", "plex_movie").firstNotNullOfOrNull { kind ->
                VodDownloadManager.findScopedPlexDownload(
                    candidates = db.vodDownloadDao().findAllByItem(kind, cleanKey, profileId)
                        .filter { it.status == VodDownloadEntity.STATUS_COMPLETED && it.localPath.isNotBlank() },
                    serverMachineId = effectiveServerId,
                    plexUserUuid = cfg.activeHomeUserUuid,
                )
            }
        }

        val pair = if (cfg.isConfigured && !st.plex.homeSessionLocked) requireReachableEndpoint() else null
        if (!current()) return
        val remoteItem = if (pair != null) {
            val (latestCfg, ep) = pair
            if (latestCfg.serverMachineId != cfg.serverMachineId || latestCfg.activeHomeUserUuid != cfg.activeHomeUserUuid) return
            val token = latestCfg.effectiveTokenForUser(strict = latestCfg.hasTrackedHomeUsers)
            if (token.isNotBlank()) {
                val plexClient = getOrCreateClient()
                withContext(ioDispatcher) {
                    runSuspendCatching {
                        plexClient.fetchMetadataDetail(
                            baseUrl = ep.baseUrl,
                            token = token,
                            clientIdentifier = latestCfg.clientIdentifier,
                            ratingKey = cleanKey,
                            forceRefresh = true,
                        )
                    }.getOrNull()
                }
            } else {
                null
            }
        } else {
            null
        }

        val resolved = remoteItem ?: offlineDl?.let { dl ->
            val env = OfflineDownloadMetadataCodec.decode(dl.markersJson)
            PlexMediaItem(
                ratingKey = dl.itemId,
                key = "/library/metadata/${dl.itemId}",
                type = if (dl.itemKind == "plex_episode") "episode" else "movie",
                title = dl.title,
                grandparentRatingKey = dl.seriesId.orEmpty(),
                parentIndex = dl.seasonNumber.takeIf { it > 0 },
                index = dl.episodeNumber.takeIf { it > 0 },
                librarySectionTitle = dl.subtitle,
                contentRating = env.contentRating,
                markers = env.markers,
            )
        }

        if (resolved == null) {
            showToast(str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE))
            return
        }
        val curSt = ui.value
        val effRules = ParentalGate.effectiveRules(parentalRules, curSt.activeProfile)
        if (remoteItem == null && offlineDl != null &&
            !OfflineDownloadPolicy.canAccess(offlineDl, curSt.copy(parent = parentalRules))
        ) {
            return
        }
        if (!ParentalGate.allowsVodCategory(resolved.librarySectionTitle, effRules, resolved.contentRating) ||
            !ProfileController.allowsVodCategory(resolved.librarySectionTitle, curSt.activeProfile)
        ) {
            return
        }
        withContext(mainImmediate) {
            if (current()) onReady(resolved)
        }
    }

    fun dismissDetail() {
        detailLoadSeq.incrementAndGet()
        detailJob?.cancel()
        detailJob = null
        ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    detailItem = null,
                    detailChildren = emptyList(),
                    isLoadingDetail = false,
                ),
            )
        }
    }

    fun search(query: String) {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        ui.update { cur -> cur.copy(plex = cur.plex.copy(searchQuery = query)) }
        val clean = query.trim()
        if (clean.isEmpty()) {
            browseLoadSeq.incrementAndGet()
            browseJob?.cancel()
            ui.update { cur -> cur.copy(plex = cur.plex.copy(searchResults = emptyList(), isLoadingItems = false)) }
            return
        }
        val myBrowseSeq = browseLoadSeq.incrementAndGet()
        browseJob?.cancel()
        val sessionGen = plexSessionGen.get()
        val plexClient = getOrCreateClient()
        ui.update { cur -> cur.copy(plex = cur.plex.copy(isLoadingItems = true, errorMessage = null)) }
        val job = scope.launch {
            try {
                val pair = requireReachableEndpoint()
                if (pair == null) {
                    if (browseLoadSeq.get() == myBrowseSeq) {
                        ui.update { cur ->
                            cur.copy(
                                plex = cur.plex.copy(
                                    isLoadingItems = false,
                                    errorMessage = str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE),
                                ),
                            )
                        }
                    }
                    return@launch
                }
                val (cfg, ep) = pair
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) {
                    if (browseLoadSeq.get() == myBrowseSeq) {
                        lockHomeForMissingToken(sessionGen, cfg)
                    }
                    return@launch
                }
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        SyncRequests.run {
                            plexClient.search(
                                baseUrl = ep.baseUrl,
                                token = token,
                                clientIdentifier = cfg.clientIdentifier,
                                query = clean,
                            )
                        }
                    }
                }
                val postSt = ui.value
                if (browseLoadSeq.get() != myBrowseSeq || plexSessionGen.get() != sessionGen || !isPlexModuleEnabled(postSt)) return@launch
                res.onSuccess { results ->
                    ui.update { cur ->
                        if (cur.plex.homeSessionLocked || plexSessionGen.get() != sessionGen) return@update cur
                        cur.copy(
                            plex = cur.plex.copy(
                                searchResults = results.filter { allowsCategory(it.librarySectionTitle, postSt, it.contentRating) },
                                isLoadingItems = false,
                                errorMessage = null,
                            ),
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ui.update { cur ->
                        cur.copy(
                            plex = cur.plex.copy(
                                isLoadingItems = false,
                                errorMessage = scrubErrorMessage(err.message, VmStringKey.VOD_ERR_LOAD_FAILED),
                            ),
                        )
                    }
                }
            } finally {
                clearLoadingItemsIfCurrent(myBrowseSeq)
            }
        }
        job.invokeOnCompletion { clearLoadingItemsIfCurrent(myBrowseSeq) }
        browseJob = job
    }

    /** Maps Plex `"intro"` / `"credits"` / `"commercial"` markers into Dialbird's Skip segment model. */
    fun markersToMediaSegments(markers: List<PlexMarker>, itemId: String = ""): List<JellyfinMediaSegment> =
        markers.mapNotNull { marker ->
            val segType = when (marker.type.trim().lowercase()) {
                "intro" -> MediaSegmentType.INTRO
                "credits", "outro" -> MediaSegmentType.OUTRO
                "commercial" -> MediaSegmentType.COMMERCIAL
                else -> null
            } ?: return@mapNotNull null
            if (marker.endTimeOffsetMs <= marker.startTimeOffsetMs) return@mapNotNull null
            JellyfinMediaSegment(
                id = if (marker.id != 0L) "plex_${marker.id}" else "plex_${marker.type}_${marker.startTimeOffsetMs}",
                type = segType,
                startMs = marker.startTimeOffsetMs,
                endMs = marker.endTimeOffsetMs,
            )
        }

    fun offlineMarkersToSegments(markersJson: String, itemId: String = ""): List<JellyfinMediaSegment> =
        markersToMediaSegments(decodeOfflineMarkers(markersJson), itemId)

    /** Persists audio and/or subtitle stream selection back to PMS via `PUT /library/parts/{partId}`. */
    @Throws(Exception::class)
    suspend fun persistSelectedPartStreams(
        partId: Long,
        audioStreamId: Long? = null,
        subtitleStreamId: Long? = null,
        allParts: Boolean = true,
    ): Boolean {
        if (!isPlexModuleEnabled() || partId <= 0L) return false
        val validAudio = audioStreamId?.takeIf { it > 0L }
        val validSub = subtitleStreamId?.takeIf { it >= 0L }
        if (validAudio == null && validSub == null) {
            return false
        }
        recordSelectedStreams(partId = partId, audioStreamId = validAudio, subtitleStreamId = validSub)
        applySelectionToDetailItem(ratingKey = null, partId = partId, audioStreamId = validAudio, subtitleStreamId = validSub)
        val pair = requireReachableEndpoint() ?: return false
        val (cfg, ep) = pair
        val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
        if (token.isBlank()) return false
        val plexClient = getOrCreateClient()
        return withContext(ioDispatcher) {
            runSuspendCatching {
                plexClient.selectPartStreams(
                    baseUrl = ep.baseUrl,
                    token = token,
                    clientIdentifier = cfg.clientIdentifier,
                    partId = partId,
                    audioStreamId = validAudio,
                    subtitleStreamId = validSub,
                    allParts = allParts,
                    platform = plexPlatformName(),
                    platformVersion = plexPlatformVersion(),
                    device = plexDevice(),
                    deviceName = plexDeviceName(),
                )
                true
            }.getOrDefault(false)
        }
    }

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
    ): Boolean {
        selectPlaybackPart(ratingKey, partId)
        if ((audioStreamId == null || audioStreamId <= 0L) && (subtitleStreamId == null || subtitleStreamId < 0L)) {
            return true
        }
        return persistSelectedPartStreams(
            partId = partId,
            audioStreamId = audioStreamId,
            subtitleStreamId = subtitleStreamId,
            allParts = allParts,
        )
    }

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
    ): Boolean {
        val resolvedPartId = partId?.takeIf { it > 0L }
            ?: ratingKey?.let { selectedPartIdFor(it) }
            ?: activePlaybackPartId?.takeIf { it > 0L }
            ?: ui.value.plex.detailItem?.takeIf { ratingKey == null || it.ratingKey == ratingKey }?.primaryPart?.id
            ?: return false
        return persistSelectedPartStreams(
            partId = resolvedPartId,
            audioStreamId = audioStreamId,
            subtitleStreamId = subtitleStreamId,
            allParts = allParts,
        )
    }

    private fun resolveTargetPart(
        item: PlexMediaItem,
        resolvedItem: PlexMediaItem,
        explicitPartParam: PlexMediaPart?,
    ): PlexMediaPart? {
        val allResolvedParts = resolvedItem.media.asSequence().flatMap { it.parts.asSequence() }.toList()
        val (explicitSelectedId, rememberedId) = synchronized(transcodeSessionLock) {
            explicitSelectedPartIds[item.ratingKey] to selectedPartIdsByRatingKey[item.ratingKey]
        }
        val paramIsDifferentFromDefaultPrimary = explicitPartParam != null &&
            (explicitPartParam.id <= 0L || explicitPartParam.id != item.primaryPart?.id)

        val chosenId = when {
            paramIsDifferentFromDefaultPrimary -> explicitPartParam!!.id
            explicitSelectedId != null -> explicitSelectedId
            explicitPartParam != null -> explicitPartParam.id
            rememberedId != null -> rememberedId
            else -> null
        }
        if (chosenId != null && chosenId > 0L) {
            allResolvedParts.firstOrNull { it.id == chosenId }?.let { return it }
        }
        if (explicitPartParam != null) {
            if (explicitPartParam.key.isNotBlank()) {
                allResolvedParts.firstOrNull { it.key == explicitPartParam.key }?.let { return it }
            }
            return explicitPartParam
        }
        return resolvedItem.primaryPart
    }

    fun cancelPendingPlaybackPlan() {
        plexPlaybackPlanGen.incrementAndGet()
        plexPlaybackPlanJob?.cancel()
        plexPlaybackPlanJob = null
    }

    /**
     * Resolves a full [PlexMediaItem] (including markers/chapters/streams if missing) and builds a
     * [PlexPlaybackPlan] via [PlexPlaybackPlanner], honoring offline downloads, SMB direct path,
     * and fail-closed `FORCE_DIRECT_STREAM`.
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
    ): Pair<PlexMediaItem, PlexPlaybackPlan> {
        val cfg = withContext(ioDispatcher) { secretStore.getPlexConfig() }
        val profileId = ui.value.activeProfile.id
        val offlineDl = withContext(ioDispatcher) {
            val kinds = if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                listOf("plex_episode", "plex_movie")
            } else {
                listOf("plex_movie", "plex_episode")
            }
            kinds.firstNotNullOfOrNull { k ->
                VodDownloadManager.findScopedPlexDownload(
                    candidates = db.vodDownloadDao().findAllByItem(k, item.ratingKey, profileId)
                        .filter { it.status == VodDownloadEntity.STATUS_COMPLETED && it.localPath.isNotBlank() },
                    serverMachineId = cfg.serverMachineId,
                    plexUserUuid = cfg.activeHomeUserUuid,
                )
            }
        }
        val plexClient = getOrCreateClient()
        val planner = PlexPlaybackPlanner(plexClient)
        if (offlineDl != null) {
            val sidecars = decodeOfflineSidecars(offlineDl.subtitleSidecarsJson)
            val offlineMarkers = decodeOfflineMarkers(offlineDl.markersJson)
            val mergedItem = if (item.markers.isEmpty() && offlineMarkers.isNotEmpty()) {
                item.copy(markers = offlineMarkers)
            } else {
                item
            }
            val offlinePart = resolveTargetPart(item, mergedItem, part)
            if (offlinePart != null && offlinePart.id > 0L) {
                recordSelectedPart(mergedItem.ratingKey, offlinePart.id, explicit = false)
            }
            val (rememberedAudio, rememberedSub) = synchronized(transcodeSessionLock) {
                offlinePart?.id?.takeIf { it > 0L }?.let { selectedStreamsByPartId[it] } ?: (null to null)
            }
            val effAudio = selectedAudioStreamId ?: rememberedAudio
            val effSub = selectedSubtitleStreamId ?: rememberedSub
            val plan = planner.planPlayback(
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                config = cfg,
                item = mergedItem,
                part = offlinePart,
                route = activeEndpoint,
                modeOverride = modeOverride,
                localOfflinePath = offlineDl.localPath,
                offlineExternalSubtitles = sidecars,
                selectedAudioStreamId = effAudio,
                selectedSubtitleStreamId = effSub,
                canDirectPlay = true,
                userUuid = cfg.activeHomeUserUuid.takeIf { it.isNotBlank() },
                platform = plexPlatformName(),
                platformVersion = plexPlatformVersion(),
                device = plexDevice(),
                deviceName = plexDeviceName(),
            )
            if (registerActiveSession) {
                rememberPlaybackId(plan.sessionIdentifier, plan.playbackId)
                val prevTranscode = replaceActiveTranscodeSession(null)
                if (prevTranscode != null) {
                    withContext(ioDispatcher) { stopTranscodeSessionBestEffort(plexClient, prevTranscode) }
                }
            }
            val updatedOfflineItem = if (offlinePart != null && offlinePart.id > 0L) {
                applySelectionToMediaItem(mergedItem, offlinePart.id, effAudio, effSub)
            } else {
                mergedItem
            }
            return updatedOfflineItem to plan
        }

        if (!cfg.isConfigured) {
            throw IllegalStateException(str(VmStringKey.PLEX_NOT_CONNECTED))
        }
        val baseRoute = (activeEndpoint ?: raceEndpoints(forceRefresh = false))
            ?.takeIf { cfg.hasConfiguredBaseUrl(it.baseUrl) }
            ?: throw IllegalStateException(str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE))
        val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
        if (token.isBlank()) {
            throw IllegalStateException(str(VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED))
        }
        val resolvedItem = if (item.primaryPart == null || item.markers.isEmpty()) {
            withContext(ioDispatcher) {
                val fetched = runSuspendCatching {
                    plexClient.fetchMetadataDetail(
                        baseUrl = baseRoute.baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        ratingKey = item.ratingKey,
                        forceRefresh = false,
                    )
                }.getOrNull()
                when {
                    fetched == null -> item
                    fetched.media.isEmpty() && item.media.isNotEmpty() -> fetched.copy(media = item.media)
                    else -> fetched
                }
            }
        } else {
            item
        }
        val targetPart = resolveTargetPart(item, resolvedItem, part)
        if (targetPart != null && targetPart.id > 0L) {
            val partDiffersFromPrimary = part != null && part.id > 0L && part.id != item.primaryPart?.id
            recordSelectedPart(resolvedItem.ratingKey, targetPart.id, explicit = partDiffersFromPrimary)
        }
        val (rememberedAudio, rememberedSub) = synchronized(transcodeSessionLock) {
            targetPart?.id?.takeIf { it > 0L }?.let { selectedStreamsByPartId[it] } ?: (null to null)
        }
        val effAudio = selectedAudioStreamId ?: rememberedAudio
        val effSub = selectedSubtitleStreamId ?: rememberedSub
        val hasExplicitStreamChange = (selectedAudioStreamId != null && selectedAudioStreamId > 0L) ||
            (selectedSubtitleStreamId != null && selectedSubtitleStreamId >= 0L)
        if (hasExplicitStreamChange && targetPart != null && targetPart.id > 0L) {
            recordSelectedStreams(targetPart.id, selectedAudioStreamId, selectedSubtitleStreamId)
            withContext(ioDispatcher) {
                runSuspendCatching {
                    plexClient.selectPartStreams(
                        baseUrl = baseRoute.baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        partId = targetPart.id,
                        audioStreamId = selectedAudioStreamId?.takeIf { it > 0L },
                        subtitleStreamId = selectedSubtitleStreamId?.takeIf { it >= 0L },
                        allParts = true,
                        platform = plexPlatformName(),
                        platformVersion = plexPlatformVersion(),
                        device = plexDevice(),
                        deviceName = plexDeviceName(),
                    )
                }
            }
        }
        val effectiveRoute = if (baseRoute.tier == PlexRouteTier.LAN_HTTP &&
            cfg.allowSmbDirectPath &&
            targetPart != null &&
            targetPart.file.isNotBlank()
        ) {
            val smbTarget = PlexEndpointRacer.resolveSmbTarget(cfg, baseRoute.baseUrl, targetPart.file)
            if (smbTarget != null && withContext(ioDispatcher) {
                    runSuspendCatching { platform.probeSmbShare(cfg, smbTarget.host, smbTarget.share, smbTarget.relativePath) }
                        .getOrDefault(false)
                }
            ) {
                baseRoute.copy(
                    tier = PlexRouteTier.LAN_SMB,
                    smbPath = smbTarget.plexSmbUri,
                    smbShare = smbTarget.share,
                    smbRelativePath = smbTarget.relativePath,
                )
            } else {
                baseRoute
            }
        } else {
            baseRoute
        }

        val plan = withContext(ioDispatcher) {
            planner.planPlayback(
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                config = cfg,
                item = resolvedItem,
                part = targetPart,
                route = effectiveRoute,
                modeOverride = modeOverride,
                selectedAudioStreamId = effAudio,
                selectedSubtitleStreamId = effSub,
                canDirectPlay = canDirectPlay,
                userUuid = cfg.activeHomeUserUuid.takeIf { it.isNotBlank() },
                platform = plexPlatformName(),
                platformVersion = plexPlatformVersion(),
                device = plexDevice(),
                deviceName = plexDeviceName(),
            )
        }
        if (registerActiveSession) {
            rememberPlaybackId(plan.sessionIdentifier, plan.playbackId)
            val nextTranscodeSession = if ((plan.isDirectStream || plan.isTranscode) &&
                !plan.isOffline &&
                plan.sessionIdentifier.isNotBlank() &&
                plan.apiBaseUrl.isNotBlank()
            ) {
                ActiveTranscodeSession(
                    sessionIdentifier = plan.sessionIdentifier,
                    baseUrl = plan.apiBaseUrl,
                    token = plan.token.ifBlank { token },
                    clientIdentifier = cfg.clientIdentifier,
                    playbackId = plan.playbackId,
                )
            } else {
                null
            }
            val prevTranscode = replaceActiveTranscodeSession(nextTranscodeSession)
            if (prevTranscode != null) {
                withContext(ioDispatcher) { stopTranscodeSessionBestEffort(plexClient, prevTranscode) }
            }
        }
        val finalItem = if (targetPart != null && targetPart.id > 0L) {
            applySelectionToMediaItem(resolvedItem, targetPart.id, effAudio, effSub)
        } else {
            resolvedItem
        }
        return finalItem to plan
    }

    // ---- Real-Time Timeline Heartbeat, 90% Scrobble & Conflict-Safe Offline Outbox ----

    fun startTimelineHeartbeat(
        item: PlexMediaItem,
        part: PlexMediaPart? = item.primaryPart,
        positionMsProvider: () -> Long,
        durationMsProvider: () -> Long,
        pausedProvider: () -> Boolean,
        sessionIdentifier: String = PlatformCrypto.generateUuid(),
    ) {
        heartbeatJob?.cancel()
        val sessionGen = plexSessionGen.get()
        val durationFallback = part?.durationMs?.takeIf { it > 0L } ?: item.durationMs
        heartbeatJob = scope.launch {
            while (isActive &&
                isPlexModuleEnabled() &&
                plexSessionGen.get() == sessionGen
            ) {
                delay(timelineHeartbeatIntervalMs)
                if (!isActive || !isPlexModuleEnabled() || plexSessionGen.get() != sessionGen) break
                val posMs = positionMsProvider().coerceAtLeast(0L)
                val durMs = durationMsProvider().takeIf { it > 0L } ?: durationFallback
                val paused = pausedProvider()
                val stateStr = if (paused) "paused" else "playing"
                reportTimelineOrQueueInternal(
                    item = item,
                    sessionIdentifier = sessionIdentifier,
                    state = stateStr,
                    positionMs = posMs,
                    durationMs = durMs,
                    forceOffline = false,
                )
            }
        }
    }

    fun stopTimelineHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    fun reportTimelineTransition(
        item: PlexMediaItem,
        sessionIdentifier: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        forceOffline: Boolean = false,
    ) {
        if (!isPlexModuleEnabled()) return
        val sessionGen = plexSessionGen.get()
        scope.launch(ioDispatcher) {
            if (plexSessionGen.get() != sessionGen || !isPlexModuleEnabled()) return@launch
            reportTimelineOrQueueInternal(
                item = item,
                sessionIdentifier = sessionIdentifier,
                state = state,
                positionMs = positionMs,
                durationMs = durationMs,
                forceOffline = forceOffline,
            )
        }
    }

    private suspend fun reportTimelineOrQueueInternal(
        item: PlexMediaItem,
        sessionIdentifier: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        forceOffline: Boolean,
    ) {
        val safeDur = durationMs.coerceAtLeast(0L)
        val safePos = if (safeDur > 0L) positionMs.coerceIn(0L, safeDur) else positionMs.coerceAtLeast(0L)
        val normalizedState = state.trim().lowercase()
        val thresholdPercent = ui.value.watchedThresholdPercent.coerceIn(75, 98)
        val scrobbleKey = sessionIdentifier to item.ratingKey
        val reachedThreshold = safeDur > 0L && (safePos * 100.0 >= safeDur.toDouble() * thresholdPercent)
        val cfg = runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        if (!cfg.isConfigured) return
        val ep = activeEndpoint?.takeIf { cfg.hasConfiguredBaseUrl(it.baseUrl) }
        val plexClient = getOrCreateClient()
        var terminatedToastMessage: String? = null

        plexReportMutex.withLock {
            if (normalizedState == "stopped" && sessionIdentifier.isNotBlank()) {
                if (sessionIdentifier in stoppedSessions) return@withLock
                if (stoppedSessions.size >= MAX_STOPPED_SESSIONS) {
                    stoppedSessions.iterator().let { it.next(); it.remove() }
                }
                stoppedSessions.add(sessionIdentifier)
            }
            val transcodeToStopOnStopped = if (normalizedState == "stopped") {
                takeActiveTranscodeSession(sessionIdentifier.takeIf { it.isNotBlank() })
            } else {
                null
            }
            if (forceOffline || ep == null) {
                queueOfflineProgressLocked(
                    cfg = cfg,
                    ratingKey = item.ratingKey,
                    positionMs = safePos,
                    durationMs = safeDur,
                    markedWatched = reachedThreshold,
                )
                return@withLock
            }
            val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
            if (token.isBlank()) {
                queueOfflineProgressLocked(
                    cfg = cfg,
                    ratingKey = item.ratingKey,
                    positionMs = safePos,
                    durationMs = safeDur,
                    markedWatched = reachedThreshold,
                )
                return@withLock
            }
            val timelineResult = runSuspendCatching {
                plexClient.reportTimeline(
                    baseUrl = ep.baseUrl,
                    token = token,
                    clientIdentifier = cfg.clientIdentifier,
                    sessionIdentifier = sessionIdentifier,
                    ratingKey = item.ratingKey,
                    state = normalizedState,
                    timeMs = safePos,
                    durationMs = safeDur,
                    platform = plexPlatformName(),
                    platformVersion = plexPlatformVersion(),
                    device = plexDevice(),
                    deviceName = plexDeviceName(),
                    playbackId = lookupPlaybackId(sessionIdentifier),
                )
            }
            if (timelineResult.isFailure) {
                if (transcodeToStopOnStopped != null) {
                    stopTranscodeSessionBestEffort(plexClient, transcodeToStopOnStopped)
                }
                queueOfflineProgressLocked(
                    cfg = cfg,
                    ratingKey = item.ratingKey,
                    positionMs = safePos,
                    durationMs = safeDur,
                    markedWatched = reachedThreshold,
                )
                return@withLock
            }
            val timelineResp = timelineResult.getOrThrow()
            if (timelineResp.isTerminated) {
                if (sessionIdentifier.isNotBlank() && sessionIdentifier !in stoppedSessions) {
                    if (stoppedSessions.size >= MAX_STOPPED_SESSIONS) {
                        stoppedSessions.iterator().let { it.next(); it.remove() }
                    }
                    stoppedSessions.add(sessionIdentifier)
                }
                val termTranscode = transcodeToStopOnStopped
                    ?: takeActiveTranscodeSession(sessionIdentifier.takeIf { it.isNotBlank() })
                if (termTranscode != null) {
                    withContext(NonCancellable) {
                        stopTranscodeSessionBestEffort(plexClient, termTranscode)
                    }
                }
                plexHomeStale = true
                terminatedToastMessage = timelineResp.terminationText.ifBlank {
                    "Playback stopped by Plex server (code ${timelineResp.terminationCode ?: 0})"
                }
                return@withLock
            }
            if (transcodeToStopOnStopped != null) {
                stopTranscodeSessionBestEffort(plexClient, transcodeToStopOnStopped)
            }
            var triggerEpisodeSmartSync = false
            if (reachedThreshold && scrobbleKey !in scrobbledSessions) {
                val scrobbleOk = runSuspendCatching {
                    plexClient.scrobble(
                        baseUrl = ep.baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        ratingKey = item.ratingKey,
                    )
                }.isSuccess
                if (scrobbleOk) {
                    if (scrobbledSessions.size >= MAX_SCROBBLED_KEYS) {
                        scrobbledSessions.iterator().let { it.next(); it.remove() }
                    }
                    scrobbledSessions.add(scrobbleKey)
                    plexHomeStale = true
                    if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                        triggerEpisodeSmartSync = true
                    }
                } else {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = safeDur,
                        markedWatched = true,
                    )
                }
            }
            if (normalizedState == "stopped") {
                plexHomeStale = true
            }
            if (triggerEpisodeSmartSync) {
                onSmartDownloadSyncRequested?.invoke(cfg, ep.baseUrl, ep.tier)
            }
        }

        val termMsg = terminatedToastMessage
        if (termMsg != null) {
            withContext(NonCancellable + mainImmediate) {
                showToast(termMsg)
                if (host.activeCastTarget is ActivePlaybackTarget.PlexItemTarget) {
                    host.disconnectCast()
                }
                if (playback.activeTarget is ActivePlaybackTarget.PlexItemTarget) {
                    playback.closeSinglePlayer()
                }
            }
            heartbeatJob?.cancel()
            heartbeatJob = null
        }
    }

    @Throws(Exception::class)
    suspend fun queueOfflineProgress(
        ratingKey: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        expectedProfileId: String? = null,
        serverMachineIdOverride: String? = null,
        userUuidOverride: String? = null,
    ) {
        val cfg = withContext(ioDispatcher) {
            runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        withContext(ioDispatcher) {
            plexReportMutex.withLock {
                queueOfflineProgressLocked(
                    cfg = cfg,
                    ratingKey = ratingKey,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    markedWatched = markedWatched,
                    expectedProfileId = expectedProfileId,
                    serverMachineIdOverride = serverMachineIdOverride,
                    userUuidOverride = userUuidOverride,
                )
            }
        }
    }

    private suspend fun queueOfflineProgressLocked(
        cfg: PlexConfig,
        ratingKey: String,
        positionMs: Long,
        durationMs: Long,
        markedWatched: Boolean,
        expectedProfileId: String? = null,
        serverMachineIdOverride: String? = null,
        userUuidOverride: String? = null,
    ) {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return
        val profileId = expectedProfileId?.trim()?.takeIf { it.isNotEmpty() } ?: ui.value.activeProfile.id
        val userUuid = userUuidOverride?.trim() ?: cfg.activeHomeUserUuid.trim()
        val machineId = serverMachineIdOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: cfg.serverMachineId.trim().ifBlank { activeEndpoint?.machineIdentifier?.trim().orEmpty() }
        val wallNowMs = clock()
        val revisionMs = when {
            lastOutboxWallClockMs == Long.MIN_VALUE -> {
                lastOutboxWallClockMs = wallNowMs
                lastOutboxRevisionMs = wallNowMs
                wallNowMs
            }
            wallNowMs == lastOutboxWallClockMs -> {
                val bumped = lastOutboxRevisionMs + 1L
                lastOutboxRevisionMs = bumped
                bumped
            }
            wallNowMs > lastOutboxWallClockMs -> {
                val nextRev = maxOf(wallNowMs, lastOutboxRevisionMs + 1L)
                lastOutboxWallClockMs = wallNowMs
                lastOutboxRevisionMs = nextRev
                nextRev
            }
            else -> wallNowMs // Backwards / stale clock sample -> do not promote
        }
        val dao = db.plexOfflineProgressOutboxDao()
        dao.upsertIfNewer(
            PlexOfflineProgressOutboxEntity(
                profileId = profileId,
                plexUserUuid = userUuid,
                serverMachineId = machineId,
                ratingKey = cleanKey,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                markedWatched = markedWatched,
                updatedAtEpochMs = revisionMs,
                syncedAtEpochMs = null,
                retryCount = 0,
                lastError = "",
            ),
        )
    }

    /**
     * Replays pending [PlexOfflineProgressOutboxEntity] items on reconnect / foreground when
     * `enabledModules.plex == true`, keeping newest timestamps and preserving watched status
     * if either local or server already marked the item watched (`!isWatched && existingWatched -> keep`).
     */
    @Throws(Exception::class)
    suspend fun flushOfflineProgressOutbox(): Int {
        if (!ui.value.enabledModules.plex || ui.value.plex.homeSessionLocked) return 0
        val cfg = withContext(ioDispatcher) {
            runCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        val state = ui.value
        if (!cfg.isConfigured || !isPlexModuleEnabled(state) || isPlexSessionLocked(cfg, state)) return 0
        val ep = activeEndpoint ?: raceEndpoints(forceRefresh = false) ?: return 0
        if (!cfg.hasConfiguredBaseUrl(ep.baseUrl) || isPlexSessionLocked(cfg, ui.value)) return 0
        val configuredServerId = cfg.serverMachineId.trim()
        val endpointServerId = ep.machineIdentifier.trim()
        if (configuredServerId.isNotEmpty() && endpointServerId.isNotEmpty() && configuredServerId != endpointServerId) {
            return 0
        }
        val expectedServerId = configuredServerId.ifBlank { endpointServerId }
        val plexClient = getOrCreateClient()
        val flushedCount = withContext(ioDispatcher) {
            plexReportMutex.withLock {
                PlexOfflineOutboxSyncer.flushPending(
                    db = db,
                    plexClient = plexClient,
                    config = cfg,
                    baseUrl = ep.baseUrl,
                    deviceName = plexPlatformName(),
                    nowEpochMs = clock,
                    shouldContinue = {
                        val cur = ui.value
                        cur.enabledModules.plex && !isPlexSessionLocked(cfg, cur)
                    },
                    expectedServerMachineId = expectedServerId,
                )
            }
        }
        if (flushedCount > 0) {
            plexHomeStale = true
            onOutboxFlushed?.invoke()
            onSmartDownloadSyncRequested?.invoke(cfg, ep.baseUrl, ep.tier)
        }
        return flushedCount
    }

    private suspend fun reportStoppedSafely(
        plexClient: PlexClient,
        cfg: PlexConfig,
        item: PlexMediaItem,
        plan: PlexPlaybackPlan,
        positionMs: Long,
        fallbackBaseUrl: String = "",
    ) {
        val dur = item.durationMs.takeIf { it > 0L } ?: item.primaryPart?.durationMs ?: 0L
        val safePos = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        val thresholdPercent = ui.value.watchedThresholdPercent.coerceIn(75, 98)
        val scrobbleKey = plan.sessionIdentifier to item.ratingKey
        val reachedThreshold = dur > 0L && (safePos * 100.0 >= dur.toDouble() * thresholdPercent)
        // Keep a session's token paired with its original server, including while disconnecting.
        val capturedBase = plan.apiBaseUrl.takeIf { it.isNotBlank() && plan.token.isNotBlank() }
        val resolvedBaseUrl = capturedBase ?: fallbackBaseUrl.takeIf { cfg.hasConfiguredBaseUrl(it) }
        plexReportMutex.withLock {
            if (plan.sessionIdentifier.isNotBlank()) {
                if (plan.sessionIdentifier in stoppedSessions) return@withLock
                if (stoppedSessions.size >= MAX_STOPPED_SESSIONS) {
                    stoppedSessions.iterator().let { it.next(); it.remove() }
                }
                stoppedSessions.add(plan.sessionIdentifier)
            }
            val baseUrl = resolvedBaseUrl
            val token = if (capturedBase != null) plan.token else cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
            if (baseUrl == null || token.isBlank()) {
                if (cfg.isConfigured) {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = dur,
                        markedWatched = reachedThreshold,
                    )
                }
                return@withLock
            }
            val transcodeSession = if (plan.isDirectStream || plan.isTranscode) {
                takeActiveTranscodeSession(plan.sessionIdentifier.takeIf { it.isNotBlank() })
                    ?: ActiveTranscodeSession(
                        sessionIdentifier = plan.sessionIdentifier,
                        baseUrl = baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        playbackId = plan.playbackId,
                    )
            } else {
                null
            }
            val timelineResult = runSuspendCatching {
                plexClient.reportTimeline(
                    baseUrl = baseUrl,
                    token = token,
                    clientIdentifier = cfg.clientIdentifier,
                    sessionIdentifier = plan.sessionIdentifier,
                    ratingKey = item.ratingKey,
                    state = "stopped",
                    timeMs = safePos,
                    durationMs = dur,
                    platform = plexPlatformName(),
                    platformVersion = plexPlatformVersion(),
                    device = plexDevice(),
                    deviceName = plexDeviceName(),
                    playbackId = plan.playbackId.ifBlank { lookupPlaybackId(plan.sessionIdentifier).orEmpty() }.takeIf { it.isNotBlank() },
                )
            }
            if (timelineResult.isFailure) {
                if (transcodeSession != null) {
                    stopTranscodeSessionBestEffort(plexClient, transcodeSession)
                }
                queueOfflineProgressLocked(
                    cfg = cfg,
                    ratingKey = item.ratingKey,
                    positionMs = safePos,
                    durationMs = dur,
                    markedWatched = reachedThreshold,
                )
                return@withLock
            }
            if (transcodeSession != null) {
                stopTranscodeSessionBestEffort(plexClient, transcodeSession)
            }
            if (reachedThreshold && scrobbleKey !in scrobbledSessions) {
                val scrobbleResult = runSuspendCatching {
                    plexClient.scrobble(
                        baseUrl = baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        ratingKey = item.ratingKey,
                    )
                }
                if (scrobbleResult.isSuccess) {
                    if (scrobbledSessions.size >= MAX_SCROBBLED_KEYS) {
                        scrobbledSessions.iterator().let { it.next(); it.remove() }
                    }
                    scrobbledSessions.add(scrobbleKey)
                    if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                        if (cfg.hasConfiguredBaseUrl(baseUrl)) onSmartDownloadSyncRequested?.invoke(cfg, baseUrl, plan.routeTier)
                    }
                } else {
                    queueOfflineProgressLocked(
                        cfg = cfg,
                        ratingKey = item.ratingKey,
                        positionMs = safePos,
                        durationMs = dur,
                        markedWatched = true,
                    )
                }
            }
        }
    }

    /**
     * Immediately halts all active Plex jobs, clears transient UI state & artwork auth,
     * while preserving saved credentials/config in [PlexSecretStore].
     */
    fun shutdownForModuleDisabled() {
        val prevTranscode = takeActiveTranscodeSession(null)
        val existingClient = plexClientInstance
        pinAuthJob?.cancel()
        pinAuthJob = null
        raceJob?.cancel()
        raceJob = null
        browseLoadSeq.incrementAndGet()
        detailLoadSeq.incrementAndGet()
        browseJob?.cancel()
        browseJob = null
        detailJob?.cancel()
        detailJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        cancelPendingPlaybackPlan()
        clearTrackedPartAndStreamSelections()
        plexAuthAttemptGen.incrementAndGet()
        plexSessionGen.incrementAndGet()
        plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        activeEndpoint = null
        plexHomeStale = false
        platform.clearPlexArtworkAuth()
        if (prevTranscode != null && existingClient != null) {
            scope.launch(ioDispatcher) {
                stopTranscodeSessionBestEffort(existingClient, prevTranscode)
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

    private fun prepareShutdownStopSnapshot(
        isCasting: Boolean,
        activeTarget: ActivePlaybackTarget?,
        slot0PositionMs: Long?,
    ): PendingShutdownStopSnapshot? {
        val activePlexTarget = (activeTarget as? ActivePlaybackTarget.PlexItemTarget)
            ?.takeIf { !isCasting }
        val activePosMs = slot0PositionMs?.takeIf { it >= 0L }
            ?: plexBackgroundResumePosMs.takeIf { it > 0L }
            ?: 0L
        val existingClient = plexClientInstance
        val prevEndpoint = activeEndpoint
        val prevTranscode = takeActiveTranscodeSession(null)
        plexClientInstance = null
        plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        plexSessionGen.incrementAndGet()
        plexAuthAttemptGen.incrementAndGet()
        browseLoadSeq.incrementAndGet()
        detailLoadSeq.incrementAndGet()
        pinAuthJob?.cancel()
        raceJob?.cancel()
        browseJob?.cancel()
        detailJob?.cancel()
        heartbeatJob?.cancel()
        cancelPendingPlaybackPlan()
        val hasStopWork = existingClient != null && (
            (activePlexTarget != null && (prevEndpoint != null || activePlexTarget.plan.apiBaseUrl.isNotBlank())) ||
                prevTranscode != null
            )
        if (!hasStopWork) {
            existingClient?.clearCache()
            return null
        }
        return PendingShutdownStopSnapshot(
            client = existingClient!!,
            activeTarget = activePlexTarget,
            positionMs = activePosMs,
            fallbackBaseUrl = prevEndpoint?.baseUrl.orEmpty(),
            transcodeSession = prevTranscode,
        )
    }

    private suspend fun executeShutdownStopSnapshot(snapshot: PendingShutdownStopSnapshot) {
        withContext(NonCancellable + ioDispatcher) {
            withTimeoutOrNull(SHUTDOWN_STOP_TIMEOUT_MS) {
                val cfg = runSuspendCatching { secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
                if (cfg.isConfigured && snapshot.activeTarget != null) {
                    reportStoppedSafely(
                        plexClient = snapshot.client,
                        cfg = cfg,
                        item = snapshot.activeTarget.item,
                        plan = snapshot.activeTarget.plan,
                        positionMs = snapshot.positionMs,
                        fallbackBaseUrl = snapshot.fallbackBaseUrl,
                    )
                }
                if (snapshot.transcodeSession != null) {
                    stopTranscodeSessionBestEffort(snapshot.client, snapshot.transcodeSession)
                }
            }
            runCatching { snapshot.client.clearCache() }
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
        val snapshot = prepareShutdownStopSnapshot(isCasting, activeTarget, slot0PositionMs) ?: return
        executeShutdownStopSnapshot(snapshot)
    }

    fun onCleared(isCasting: Boolean, activeTarget: ActivePlaybackTarget?, slot0PositionMs: Long?) {
        val snapshot = prepareShutdownStopSnapshot(isCasting, activeTarget, slot0PositionMs)
        super.onCleared()
        if (snapshot == null) return
        val shutdownScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        shutdownScope.launch {
            try {
                executeShutdownStopSnapshot(snapshot)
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
        private const val SHUTDOWN_STOP_TIMEOUT_MS = 2_500L
        private const val MAX_STOPPED_SESSIONS = 32
        private const val MAX_SCROBBLED_KEYS = 64
        private const val MAX_TRACKED_PART_SELECTIONS = 128

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        private fun parseIsoEpochSec(raw: String): Long? {
            val clean = raw.trim()
            if (clean.isEmpty()) return null
            return runCatching { Instant.parse(clean).epochSeconds }.getOrNull()
        }

        internal fun decodeOfflineSidecars(rawJson: String): List<com.dialbird.app.plex.PlexExternalSubtitle> {
            val clean = rawJson.trim()
            if (clean.isEmpty() || clean == "[]") return emptyList()
            return runCatching {
                json.decodeFromString<List<com.dialbird.app.plex.PlexExternalSubtitle>>(clean)
            }.getOrDefault(emptyList())
        }

        private fun decodeOfflineMarkers(rawJson: String): List<PlexMarker> =
            OfflineDownloadMetadataCodec.decodeMarkers(rawJson)
    }
}
