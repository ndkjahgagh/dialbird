package com.dialbird.app.vm.plex

import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexOwnership
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.vm.PlexHost
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.PlexSecretStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.hasConfiguredBaseUrl
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * Shared dependencies, state, generation tokens, locks, and cross-delegate helpers for the
 * decomposed Plex domain delegates under `com.dialbird.app.vm.plex`.
 */
internal class PlexControllerContext(
    val scope: CoroutineScope,
    val ui: UiStateAccess,
    val host: PlexHost,
    val playback: PlaybackHost,
    val platform: PlexPlatform,
    val secretStore: PlexSecretStore,
    val dbProvider: () -> DialbirdDatabase,
    val configMutex: Mutex,
    val toasts: ToastController,
    val strings: Strings,
    val clientFactory: () -> PlexClient,
    val ioDispatcher: CoroutineDispatcher,
    val mainImmediate: CoroutineDispatcher,
    val clock: () -> Long,
    val pinPollIntervalMs: Long,
    val timelineHeartbeatIntervalMs: Long,
    val onOutboxFlushed: (() -> Unit)?,
    val onSmartDownloadSyncRequested: ((PlexConfig, String, PlexRouteTier) -> Unit)?,
    val onAccountReplaced: (() -> Unit)?,
    val resolveOfflineDownload: (VodDownloadEntity) -> VodDownloadEntity?,
) {
    val clientLock = SynchronizedObject()
    val db: DialbirdDatabase get() = dbProvider()

    @Volatile var plexClientInstance: PlexClient? = null
    @Volatile var activeEndpoint: PlexEndpointProbeResult? = null
    val routeMutex = Mutex()
    @Volatile var activeProbe: Job? = null

    val networkEpoch = VmAtomicLong(0L)
    val routeRevision = VmAtomicLong(0L)
    val homeRevision = VmAtomicLong(0L)
    val loadedHomeRevision = VmAtomicLong(0L)
    val homeLoadedAtMs = VmAtomicLong(0L)
    val lastHomeSmartDownloadSyncAtMs = VmAtomicLong(0L)
    @Volatile var sseHealthy: Boolean = false

    var plexPlaybackPlanJob: Job? = null

    val plexCredentialGen = VmAtomicLong(0L)
    val plexSessionGen = VmAtomicLong(0L)

    /** A route race belongs to the session it started in, so it ends here too. */
    fun nextPlexSession(): Long = plexSessionGen.incrementAndGet().also { activeProbe?.cancel() }

    val homeLoadSeq = VmAtomicLong(0L)
    val browseLoadSeq = VmAtomicLong(0L)
    val detailLoadSeq = VmAtomicLong(0L)
    val plexAuthAttemptGen = VmAtomicLong(0L)
    val plexPlaybackPlanGen = VmAtomicLong(0L)
    val profileSwitchGen = VmAtomicLong(0L)
    val plexReportMutex = Mutex()

    val transcodeSessionLock = SynchronizedObject()
    val stoppedTranscodeSessions = LinkedHashSet<String>()
    val sessionPlaybackIds = LinkedHashMap<String, String>()
    val selectedPartIdsByRatingKey = LinkedHashMap<String, Long>()
    val explicitSelectedPartIds = LinkedHashMap<String, Long>()
    val selectedStreamsByPartId = LinkedHashMap<Long, Pair<Long?, Long?>>()
    @Volatile var activeTranscodeSession: ActiveTranscodeSession? = null

    private val retiredSessions = LinkedHashSet<String>()

    /** Main-confined. Set while a replaced account's playback closes, so a session without an ID is not reported as the new one. */
    var closingRetiredPlayback: Boolean = false

    /** A session opened by an account that is being replaced. Its late reports must not be sent as the next account. */
    fun setSessionRetired(sessionIdentifier: String, retired: Boolean) {
        if (sessionIdentifier.isBlank()) return
        synchronized(clientLock) {
            if (!retired) {
                retiredSessions.remove(sessionIdentifier)
            } else {
                if (retiredSessions.size >= MAX_STOPPED_SESSIONS) retiredSessions.iterator().let { it.next(); it.remove() }
                retiredSessions.add(sessionIdentifier)
            }
        }
    }

    fun isSessionRetired(sessionIdentifier: String): Boolean = synchronized(clientLock) { sessionIdentifier in retiredSessions }

    var plexBackgroundResumePosMs: Long = PlaybackConstants.TIME_UNSET

    // Both device linking and an explicit Home user switch authenticate a live session.
    // Never persist the grant or accept a stored token as a substitute on cold start.
    internal data class InteractiveHomeSession(
        val profileId: String,
        val generation: Long,
        val serverId: String,
        val homeUser: String,
        val explicitSwitch: Boolean = false,
    )

    internal data class ActiveTranscodeSession(
        val sessionIdentifier: String,
        val baseUrl: String,
        val token: String,
        val clientIdentifier: String,
        val playbackId: String = "",
    )

    @Volatile var interactiveHomeSession: InteractiveHomeSession? = null

    private val artworkSession = PlatformCrypto.generateUuid()

    val plexHomeStale: Boolean
        get() {
            val last = homeLoadedAtMs.get()
            val ttlMs = if (sseHealthy) HOME_ACTIVITY_TTL_SSE_HEALTHY_MS else HOME_ACTIVITY_TTL_MS
            return homeRevision.get() != loadedHomeRevision.get() ||
                (last != 0L && clock() - last >= ttlMs)
        }

    fun showToast(msg: String) = toasts.showToast(msg)
    fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)

    fun scrubErrorMessage(raw: String?, fallbackKey: VmStringKey): String {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return str(fallbackKey)
        return PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(clean)
            .take(240)
            .ifBlank { str(fallbackKey) }
    }

    fun isPlexModuleEnabled(state: MainUiState = ui.value): Boolean =
        state.enabledModules.plex

    fun allowsCategory(
        categoryTitle: String,
        state: MainUiState = ui.value,
        contentRating: String? = ParentalGate.CATEGORY_ONLY_RATING,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false
        return ParentalGate.allowsVodCategory(categoryTitle, effRules, contentRating = contentRating) &&
            ProfileController.allowsVodCategory(categoryTitle, state.activeProfile)
    }

    fun getOrCreateClient(): PlexClient =
        plexClientInstance ?: synchronized(clientLock) {
            plexClientInstance ?: clientFactory().also { plexClientInstance = it }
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

    fun serverMachineId(cfg: PlexConfig): String =
        cfg.serverMachineId.trim().ifBlank { activeEndpoint?.machineIdentifier?.trim().orEmpty() }

    /**
     * A stored address, or the one in use when Plex's directory supplied it and this very server answered there.
     * Plex does not allow downloads over relay.
     */
    fun isUsableRoute(cfg: PlexConfig, url: String, forDownload: Boolean = false): Boolean = cfg.hasConfiguredBaseUrl(url) ||
        activeEndpoint?.let {
            it.fromDirectory && !(forDownload && it.tier == PlexRouteTier.RELAY) && it.baseUrl == url.trim().trimEnd('/') &&
                it.machineIdentifier.equals(cfg.serverMachineId.trim(), ignoreCase = true)
        } == true

    fun plexConfigToUiState(cfg: PlexConfig, prev: PlexUiState = PlexUiState()): PlexUiState =
        prev.copy(
            accountScope = PlexOwnership.account(cfg),
            artworkScope = PlexOwnership.account(cfg) ?: artworkSession,
            artworkProfileId = ui.value.activeProfile.id,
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

    fun isVerifiedUnboundHomeOwner(cfg: PlexConfig, profile: UserProfileEntity, roster: PlexUiState): Boolean {
        val owner = cfg.ownerUserUuid.trim()
        if (profile.isKidsProfile || !profile.plexHomeUserUuid.isNullOrBlank() || owner.isEmpty()) return false
        if (!cfg.homeUserTokens.keys.all { it.equals(owner, ignoreCase = true) }) return false
        val user = roster.homeUsers.singleOrNull()
        if (user != null) {
            return user.uuid.equals(owner, ignoreCase = true) && !user.protected && !user.restricted
        }
        // H36: On offline cold start before the Home roster is hydrated, accept a previously verified
        // single-unprotected-owner marker so offline Plex downloads and LAN playback remain accessible.
        return !roster.homeUsersHydrated &&
            roster.homeUsers.isEmpty() &&
            cfg.verifiedSingleUnprotectedOwnerUuid.equals(owner, ignoreCase = true)
    }

    fun mustLockStoredHomeSession(cfg: PlexConfig, profile: UserProfileEntity, roster: PlexUiState): Boolean {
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

    fun hasInteractiveSession(cfg: PlexConfig, state: MainUiState): Boolean {
        val session = interactiveHomeSession ?: return false
        val profile = state.activeProfile
        return session.generation == plexSessionGen.get() && session.profileId == profile.id &&
            !state.isProfileSelectionRequired &&
            (if (session.explicitSwitch) state.allowsPlexHomeSwitchTo(session.homeUser)
            else !profile.isKidsProfile && profile.plexHomeUserUuid.isNullOrBlank()) &&
            !state.plex.homeSessionLocked && !cfg.homeSessionLocked &&
            session.serverId.isNotBlank() && cfg.serverMachineId == session.serverId &&
            state.plex.serverMachineId == session.serverId && session.homeUser.isNotBlank() &&
            cfg.activeHomeUserUuid == session.homeUser && state.plex.activeHomeUserUuid == session.homeUser &&
            cfg.effectiveTokenForUser(strict = true).isNotBlank()
    }

    fun isPlexSessionLocked(cfg: PlexConfig, state: MainUiState = ui.value): Boolean {
        if (state.plex.homeSessionLocked || cfg.homeSessionLocked) return true
        if (hasInteractiveSession(cfg, state)) return false
        return mustLockStoredHomeSession(cfg, state.activeProfile, state.plex)
    }

    fun plexConfigToStartupUiState(cfg: PlexConfig, previous: PlexUiState): PlexUiState {
        val next = plexConfigToUiState(cfg, previous)
        val state = ui.value
        if (hasInteractiveSession(cfg, state) || !mustLockStoredHomeSession(cfg, state.activeProfile, previous)) return next
        return next.copy(activeHomeUserUuid = "", activeHomeUserTitle = "", homeSessionLocked = true)
    }

    fun syncPlexArtworkAuth(cfg: PlexConfig, baseUrl: String? = activeEndpoint?.baseUrl) {
        if (!cfg.isConfigured || !isPlexModuleEnabled() || cfg.homeSessionLocked) {
            platform.clearPlexArtworkAuth()
            return
        }
        val candidateUrl = baseUrl?.trim()?.takeIf { isUsableRoute(cfg, it) }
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

    fun MainUiState.lockPlexHome(): MainUiState {
        val remainingDownloads = vodDownloads.filterNot { it.sourceId == "plex" }
        val remainingIds = remainingDownloads.mapTo(HashSet()) { it.downloadId }
        fun visibleProgress(row: PlaybackProgressEntity): Boolean =
            !row.itemType.startsWith("plex", ignoreCase = true) &&
                (!row.itemType.equals("offline_vod", true) || row.itemId in remainingIds)
        return copy(
            plex = plex.copy(
                homeSessionLocked = true,
                sections = emptyList(),
                selectedSectionKey = null,
                hubs = emptyList(),
                sectionItems = emptyList(),
                sectionHasMore = false,
                sectionNextOffset = 0,
                detailItem = null,
                detailChildren = emptyList(),
                searchQuery = "",
                searchResults = emptyList(),
                isLoadingHome = false,
                isLoadingItems = false,
                isLoadingDetail = false,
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

    suspend fun lockHomeForMissingToken(expectedSession: Long, cfg: PlexConfig) {
        configMutex.withLock {
            val current = withContext(ioDispatcher) { runCatching { secretStore.getPlexConfig() }.getOrNull() }
            if (plexSessionGen.get() != expectedSession || !isPlexModuleEnabled()) return
            if (current != null && current != cfg) return
            val lockedCfg = if (current != null && (!current.homeSessionLocked || current.activeHomeUserUuid.isNotEmpty() || current.activeHomeUserTitle.isNotEmpty())) {
                val next = current.copy(
                    activeHomeUserUuid = "",
                    activeHomeUserTitle = "",
                    homeSessionLocked = true,
                )
                runCatching { secretStore.setPlexConfig(next) }.onSuccess {
                    host.refreshActiveConfiguredSecrets()
                    plexCredentialGen.incrementAndGet()
                }.onFailure {
                    withContext(mainImmediate) { showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED)) }
                }
                next
            } else {
                current ?: cfg
            }
            withContext(mainImmediate) {
                if (plexSessionGen.get() != expectedSession || !isPlexModuleEnabled()) return@withContext
                nextPlexSession()
                homeRevision.incrementAndGet()
                plexClientInstance?.clearCache()
                clearTrackedPartAndStreamSelections()
                platform.clearPlexArtworkAuth()
                ui.update { it.lockPlexHome() }
                platform.publishWatchNext(emptyList(), lockedCfg)
            }
        }
    }

    fun <K, V> putBounded(map: LinkedHashMap<K, V>, key: K, value: V, maxSize: Int = MAX_TRACKED_PART_SELECTIONS) {
        if (map.size >= maxSize && key !in map) {
            map.entries.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
        }
        map[key] = value
    }

    fun rememberPlaybackId(sessionIdentifier: String, playbackId: String) {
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

    fun lookupPlaybackId(sessionIdentifier: String): String? {
        val cleanSess = sessionIdentifier.trim()
        if (cleanSess.isEmpty()) return null
        return synchronized(transcodeSessionLock) { sessionPlaybackIds[cleanSess] }
    }

    fun clearTrackedPartAndStreamSelections() {
        synchronized(transcodeSessionLock) {
            selectedPartIdsByRatingKey.clear()
            explicitSelectedPartIds.clear()
            selectedStreamsByPartId.clear()
        }
    }

    fun recordSelectedPart(ratingKey: String, partId: Long, explicit: Boolean) {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty() || partId <= 0L) return
        synchronized(transcodeSessionLock) {
            putBounded(selectedPartIdsByRatingKey, cleanKey, partId)
            if (explicit) {
                putBounded(explicitSelectedPartIds, cleanKey, partId)
            }
        }
    }

    fun recordSelectedStreams(partId: Long, audioStreamId: Long?, subtitleStreamId: Long?) {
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

    fun applySelectionToDetailItem(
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

    fun applySelectionToMediaItem(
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

    fun takeActiveTranscodeSession(matchingSessionId: String?): ActiveTranscodeSession? =
        synchronized(transcodeSessionLock) {
            val cur = activeTranscodeSession ?: return@synchronized null
            if (matchingSessionId != null && cur.sessionIdentifier != matchingSessionId) {
                return@synchronized null
            }
            activeTranscodeSession = null
            cur
        }

    fun replaceActiveTranscodeSession(next: ActiveTranscodeSession?): ActiveTranscodeSession? =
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

    suspend fun stopTranscodeSessionBestEffort(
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

    companion object {
        internal const val HOME_ACTIVITY_TTL_MS = 60_000L
        internal const val HOME_ACTIVITY_TTL_SSE_HEALTHY_MS = 12L * 60_000L
        internal const val HOME_SMART_DOWNLOAD_THROTTLE_MS = 15L * 60_000L
        internal const val MAX_STOPPED_SESSIONS = 32
        internal const val MAX_TRACKED_PART_SELECTIONS = 128
    }
}
