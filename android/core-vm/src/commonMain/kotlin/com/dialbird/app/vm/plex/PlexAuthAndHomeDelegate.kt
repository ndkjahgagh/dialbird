package com.dialbird.app.vm.plex

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.choosePlexServer
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.hasConfiguredBaseUrl
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class PlexCredentialReadStatus {
    OK,
    CORRUPT,
    UNAVAILABLE,
}

internal data class PlexCredentialReadResult(
    val status: PlexCredentialReadStatus,
    val config: PlexConfig? = null,
)

/** The playback getter must remain non-throwing across Swift. Mutations need to
 * distinguish an unavailable credential from a corrupt payload or a genuinely new connection. */
internal interface CheckedPlexSecretStore : PlexSecretStore {
    fun readPlexConfigOrNull(): PlexConfig?

    fun readPlexConfigChecked(): PlexCredentialReadResult =
        readPlexConfigOrNull()?.let { PlexCredentialReadResult(PlexCredentialReadStatus.OK, it) }
            ?: PlexCredentialReadResult(PlexCredentialReadStatus.UNAVAILABLE, null)
}

/**
 * Handles Plex OAuth PIN sign-in, Home user switching & PIN locking, Dialbird profile rebinding,
 * manual server/SMB configuration, serialized `mutatePlexConfig`, and account disconnect.
 */
/** Both configs are configured and address the same server as the same Plex user. */
internal fun isSamePlexIdentity(a: PlexConfig, b: PlexConfig): Boolean {
    if (!a.isConfigured || !b.isConfigured) return false
    val aServer = a.serverMachineId.trim()
    val bServer = b.serverMachineId.trim()
    val sameServer = if (aServer.isNotEmpty() && bServer.isNotEmpty()) {
        aServer.equals(bServer, ignoreCase = true)
    } else {
        (a.lanBaseUrls + a.tailscaleBaseUrls + a.wanBaseUrls).any(b::hasConfiguredBaseUrl)
    }
    val aUser = a.activeHomeUserUuid.trim()
    if (!sameServer || !aUser.equals(b.activeHomeUserUuid.trim(), ignoreCase = true)) return false
    return aUser.isNotEmpty() ||
        (a.accountToken.trim() == b.accountToken.trim() && a.serverAccessToken.trim() == b.serverAccessToken.trim())
}

/** What was playing when its Plex account was replaced, with everything needed to stop it as that account. */
internal class RetiredPlexPlayback(
    val config: PlexConfig,
    val target: ActivePlaybackTarget.PlexItemTarget?,
    val positionMs: Long,
    val sessionIds: List<String>,
    val fallbackBaseUrl: String,
)

internal class PlexAuthAndHomeDelegate(
    private val ctx: PlexControllerContext,
    private val router: PlexEndpointRouter,
    private val onLoadHomeHubs: (Boolean) -> Unit,
    private val onFlushOutbox: suspend () -> Int,
    private val onCancelHomeLoadJob: () -> Unit,
    private val onCancelLibraryJobs: () -> Unit,
    private val onCancelAllNonAuthJobs: () -> Unit,
    private val onReportStoppedSafely: suspend (PlexClient, PlexConfig, PlexMediaItem, PlexPlaybackPlan, Long, String) -> Unit,
) {
    private var pinAuthJob: Job? = null
    private val rosterLock = SynchronizedObject()
    private var rosterRequestSession: Long? = null
    private var rosterJob: Job? = null
    private var rosterRequestGen: Long = 0L

    private suspend fun readCredentials(
        pinAttempt: Long? = null,
        recoverCorruptAsEmpty: Boolean = false,
    ): PlexConfig? {
        val store = ctx.secretStore
        val result = runSuspendCatching {
            if (store is CheckedPlexSecretStore) {
                store.readPlexConfigChecked()
            } else {
                PlexCredentialReadResult(PlexCredentialReadStatus.OK, store.getPlexConfig())
            }
        }.getOrNull()
        val config = when {
            result == null -> null
            result.status == PlexCredentialReadStatus.OK -> result.config
            recoverCorruptAsEmpty && result.status == PlexCredentialReadStatus.CORRUPT -> PlexConfig()
            else -> null
        }
        if (config == null) reportCredentialFailure(pinAttempt)
        return config
    }

    private suspend fun saveCredentials(config: PlexConfig, pinAttempt: Long? = null): Boolean {
        val saved = runSuspendCatching { ctx.secretStore.setPlexConfig(config) }.isSuccess
        if (!saved) reportCredentialFailure(pinAttempt)
        return saved
    }

    private suspend fun reportCredentialFailure(pinAttempt: Long? = null) = withContext(ctx.mainImmediate) {
        if (pinAttempt != null && ctx.plexAuthAttemptGen.get() != pinAttempt) return@withContext
        val message = ctx.str(VmStringKey.ERR_SOURCE_CHANGE_FAILED)
        ctx.ui.update { current ->
            val plex = current.plex.copy(errorMessage = message)
            current.copy(plex = if (pinAttempt == null) plex else plex.copy(isSigningIn = false, pinCode = ""))
        }
        ctx.showToast(message)
    }

    private fun cancelPendingPlaybackPlan() {
        ctx.plexPlaybackPlanGen.incrementAndGet()
        ctx.plexPlaybackPlanJob?.cancel()
        ctx.plexPlaybackPlanJob = null
    }

    fun cancelAllJobs() {
        pinAuthJob?.cancel()
        pinAuthJob = null
        synchronized(rosterLock) {
            rosterJob?.cancel()
            rosterJob = null
            rosterRequestSession = null
            rosterRequestGen++
        }
    }

    /**
     * Resolves whole-title position for an active Plex target. `plexBackgroundResumePosMs` is already
     * stored in whole-title time by `HostLifecycleCoordinator`, so `partSpan.titleTime(...)` must only
     * be applied to part-relative player/Cast positions.
     */
    private fun currentTitlePositionMs(
        cast: ActivePlaybackTarget.PlexItemTarget?,
        local: ActivePlaybackTarget.PlexItemTarget?,
    ): Long {
        val target = cast ?: local
        val partSpan = target?.plan?.partSpan
        return if (cast != null) {
            val castPos = ctx.host.castPositionMs().coerceAtLeast(0L)
            partSpan?.titleTime(castPos) ?: castPos
        } else {
            val slotPos = ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
            when {
                slotPos != null && slotPos > 0L -> partSpan?.titleTime(slotPos) ?: slotPos
                ctx.plexBackgroundResumePosMs > 0L -> ctx.plexBackgroundResumePosMs
                slotPos != null -> partSpan?.titleTime(slotPos) ?: slotPos
                else -> 0L
            }
        }.coerceAtLeast(0L)
    }

    /** Main thread. Must run before the next account is saved, so no report can pair this session with it. */
    fun retireActivePlayback(config: PlexConfig): RetiredPlexPlayback {
        val cast = ctx.host.activeCastTarget as? ActivePlaybackTarget.PlexItemTarget
        val local = ctx.playback.activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val target = cast ?: local
        val sessionIds = listOfNotNull(cast?.plan?.sessionIdentifier, local?.plan?.sessionIdentifier)
        sessionIds.forEach { ctx.setSessionRetired(it, true) }
        return RetiredPlexPlayback(
            config = config,
            target = target,
            positionMs = currentTitlePositionMs(cast, local),
            sessionIds = sessionIds,
            fallbackBaseUrl = ctx.activeEndpoint?.baseUrl.orEmpty(),
        )
    }

    /** The replacement was not saved, so the session goes on reporting as before. */
    fun releaseRetiredPlayback(retired: RetiredPlexPlayback) {
        retired.sessionIds.forEach { ctx.setSessionRetired(it, false) }
    }

    /** Main thread, after the next account is saved. */
    fun closeRetiredPlayback(retired: RetiredPlexPlayback) {
        val client = ctx.getOrCreateClient()
        val transcode = ctx.takeActiveTranscodeSession(null)
        onCancelAllNonAuthJobs()
        ctx.closingRetiredPlayback = true
        try {
            if (ctx.host.pendingCastTarget is ActivePlaybackTarget.PlexItemTarget) ctx.host.cancelCastCredentialWarning()
            if (ctx.host.activeCastTarget is ActivePlaybackTarget.PlexItemTarget) ctx.host.disconnectCast()
            if (ctx.playback.activeTarget is ActivePlaybackTarget.PlexItemTarget) ctx.playback.closeSinglePlayer()
        } finally {
            ctx.closingRetiredPlayback = false
        }
        ctx.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val target = retired.target?.takeIf { retired.config.isConfigured }
        if (target == null && transcode == null) return
        ctx.scope.launch(ctx.ioDispatcher) {
            if (target != null) {
                onReportStoppedSafely(
                    client,
                    retired.config,
                    target.item,
                    target.plan,
                    retired.positionMs,
                    retired.fallbackBaseUrl,
                )
            }
            if (transcode != null) ctx.stopTranscodeSessionBestEffort(client, transcode)
        }
    }

    suspend fun onParentAccessRevoked() {
        val session = ctx.interactiveHomeSession ?: return
        val state = ctx.ui.value
        if (!session.explicitSwitch || session.generation != ctx.plexSessionGen.get() ||
            session.profileId != state.activeProfile.id || !ctx.isPlexModuleEnabled(state) ||
            state.allowsPlexHomeSwitchTo(session.homeUser)
        ) {
            return
        }
        val cfg = withContext(ctx.ioDispatcher) { runCatching { ctx.secretStore.getPlexConfig() }.getOrNull() }
        if (session != ctx.interactiveHomeSession || ctx.ui.value.allowsPlexHomeSwitchTo(session.homeUser)) return
        if (cfg != null) {
            ctx.lockHomeForMissingToken(session.generation, cfg)
        } else {
            withContext(ctx.mainImmediate) {
                if (session.generation != ctx.plexSessionGen.get()) return@withContext
                ctx.interactiveHomeSession = null
                ctx.nextPlexSession()
                ctx.platform.clearPlexArtworkAuth()
                // M19: Clear previous account's Plex Continue Watching rows from the Android TV launcher.
                ctx.platform.publishWatchNext(emptyList(), PlexConfig())
                ctx.ui.update { with(ctx) { it.lockPlexHome() } }
            }
        }
    }

    suspend fun initializeFromStore() {
        if (!ctx.isPlexModuleEnabled()) return
        val expectedCredGen = ctx.plexCredentialGen.get()
        val expectedSession = ctx.plexSessionGen.get()
        val profile = ctx.ui.value.activeProfile
        val (cfg, smartRules) = withContext(ctx.ioDispatcher) {
            val loadedCfg = readCredentials() ?: return@withContext null
            val rules = runSuspendCatching {
                ctx.db.plexDownloadRuleDao().getForProfile(profile.id)
            }.getOrDefault(emptyList())
            loadedCfg to rules
        } ?: return
        val sessionValid = withContext(ctx.mainImmediate) {
            val state = ctx.ui.value
            if (!ctx.isPlexModuleEnabled(state) || ctx.plexCredentialGen.get() != expectedCredGen ||
                ctx.plexSessionGen.get() != expectedSession || state.activeProfile != profile
            ) {
                return@withContext null
            }
            val initialPlex = ctx.plexConfigToStartupUiState(cfg, state.plex).copy(smartRules = smartRules, errorMessage = null)
            val needsLock = initialPlex.homeSessionLocked
            ctx.ui.update { cur ->
                val loaded = cur.copy(plex = initialPlex)
                if (needsLock) with(ctx) { loaded.lockPlexHome() } else loaded
            }
            if (needsLock) ctx.platform.clearPlexArtworkAuth() else ctx.syncPlexArtworkAuth(cfg)
            !needsLock
        } ?: return
        if (!sessionValid) {
            ctx.lockHomeForMissingToken(expectedSession, cfg)
            if (ctx.ui.value.plex.homeSessionLocked) loadHomeUsers()
            return
        }
        if (cfg.isConfigured) {
            if (!ctx.ui.value.plex.homeUsersHydrated || ctx.ui.value.plex.homeUsers.isEmpty()) {
                loadHomeUsers()
            }
            val winner = router.raceEndpoints(forceRefresh = false)
            if (winner != null) {
                onFlushOutbox()
                if (ctx.ui.value.activeSection == NavSection.VOD_LIBRARY || ctx.ui.value.enabledModules.isPlexOnly) {
                    onLoadHomeHubs(false)
                }
            }
        }
    }

    // ---- OAuth PIN + QR Sign-In ----

    fun startPinAuth() {
        if (!ctx.isPlexModuleEnabled()) return
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        pinAuthJob?.cancel()
        val attemptGen = ctx.plexAuthAttemptGen.incrementAndGet()
        val requestingProfile = ctx.ui.value.activeProfile.id
        val expectedCredGen = ctx.plexCredentialGen.get()
        ctx.ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    isSigningIn = true,
                    pinCode = "",
                    pinExpiresAtText = "",
                    errorMessage = null,
                ),
            )
        }
        pinAuthJob = ctx.scope.launch {
            val existingCfg = withContext(ctx.ioDispatcher) {
                readCredentials(attemptGen, recoverCorruptAsEmpty = true)
            } ?: return@launch
            val clientId = existingCfg.clientIdentifier.ifBlank { PlexClient.generateClientIdentifier() }
            val plexClient = ctx.getOrCreateClient()
            val pinRes = withContext(ctx.ioDispatcher) {
                runSuspendCatching {
                    plexClient.createPin(
                        clientIdentifier = clientId,
                        product = PlexClient.PLEX_PRODUCT,
                        platform = ctx.plexPlatformName(),
                        platformVersion = ctx.plexPlatformVersion(),
                        device = ctx.plexDevice(),
                        deviceName = ctx.plexDeviceName(),
                    )
                }
            }
            val pin = pinRes.getOrElse { err ->
                if (err is CancellationException) throw err
                if (ctx.plexAuthAttemptGen.get() == attemptGen) {
                    ctx.ui.update { cur ->
                        cur.copy(
                            plex = cur.plex.copy(
                                isSigningIn = false,
                                errorMessage = ctx.scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_AUTH_FAILED),
                            ),
                        )
                    }
                }
                return@launch
            }
            if (ctx.plexAuthAttemptGen.get() != attemptGen || !ctx.isPlexModuleEnabled()) return@launch
            ctx.ui.update { cur ->
                cur.copy(
                    plex = cur.plex.copy(
                        isSigningIn = true,
                        pinCode = pin.code,
                        pinLinkUrl = pin.linkUrl,
                        pinExpiresAtText = pin.expiresAt,
                        errorMessage = null,
                    ),
                )
            }
            val deadlineMs = ctx.platform.elapsedRealtime() + PlexController.PIN_TIMEOUT_MS
            var attempts = 0
            while (isActive &&
                ctx.plexAuthAttemptGen.get() == attemptGen &&
                ctx.isPlexModuleEnabled() &&
                ctx.platform.elapsedRealtime() < deadlineMs &&
                attempts++ < PlexController.MAX_PIN_POLL_ATTEMPTS
            ) {
                delay(ctx.pinPollIntervalMs)
                if (!isActive || ctx.plexAuthAttemptGen.get() != attemptGen || !ctx.isPlexModuleEnabled()) return@launch
                val polled = withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        plexClient.pollPin(
                            pinId = pin.id,
                            clientIdentifier = clientId,
                            product = PlexClient.PLEX_PRODUCT,
                            platform = ctx.plexPlatformName(),
                            platformVersion = ctx.plexPlatformVersion(),
                            device = ctx.plexDevice(),
                            deviceName = ctx.plexDeviceName(),
                        )
                    }
                }.getOrNull() ?: continue
                if (polled.isAuthorized) {
                    val discoveryRes = withContext(ctx.ioDispatcher) {
                        runSuspendCatching {
                            val servers = plexClient.fetchResources(
                                accountToken = polled.authToken,
                                clientIdentifier = clientId,
                                product = PlexClient.PLEX_PRODUCT,
                                platform = ctx.plexPlatformName(),
                                platformVersion = ctx.plexPlatformVersion(),
                                device = ctx.plexDevice(),
                                deviceName = ctx.plexDeviceName(),
                            )
                            val users = runSuspendCatching {
                                plexClient.fetchHomeUsers(
                                    accountToken = polled.authToken,
                                    clientIdentifier = clientId,
                                    product = PlexClient.PLEX_PRODUCT,
                                    platform = ctx.plexPlatformName(),
                                    platformVersion = ctx.plexPlatformVersion(),
                                    device = ctx.plexDevice(),
                                    deviceName = ctx.plexDeviceName(),
                                )
                            }.getOrDefault(emptyList())
                            servers to users
                        }
                    }
                    val (servers, users) = discoveryRes.getOrElse { err ->
                        if (err is CancellationException) throw err
                        if (ctx.plexAuthAttemptGen.get() == attemptGen) {
                            ctx.ui.update { cur ->
                                cur.copy(
                                    plex = cur.plex.copy(
                                        isSigningIn = false,
                                        pinCode = "",
                                        errorMessage = ctx.scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_AUTH_FAILED),
                                    ),
                                )
                            }
                        }
                        return@launch
                    }
                    val adminUser = users.firstOrNull { it.admin }
                    val sameAccount = existingCfg.ownerUserUuid.isNotBlank() &&
                        existingCfg.ownerUserUuid == adminUser?.uuid
                    val primaryServer = choosePlexServer(servers, existingCfg.serverMachineId, sameAccount)
                    if (primaryServer == null) {
                        if (ctx.plexAuthAttemptGen.get() == attemptGen) {
                            ctx.ui.update { cur ->
                                cur.copy(
                                    plex = cur.plex.copy(
                                        isSigningIn = false,
                                        pinCode = "",
                                        errorMessage = ctx.str(VmStringKey.PLEX_ERR_NO_SERVER_FOUND),
                                    ),
                                )
                            }
                        }
                        return@launch
                    }
                    if (existingCfg.isConfigured) {
                        val routes = existingCfg.copy(
                            serverMachineId = primaryServer.clientIdentifier,
                            lanBaseUrls = primaryServer.lanBaseUrls,
                            tailscaleBaseUrls = primaryServer.tailscaleBaseUrls,
                            wanBaseUrls = primaryServer.wanBaseUrls,
                            allowSmbDirectPath = false,
                        )
                        val verified = withContext(ctx.ioDispatcher) {
                            runSuspendCatching {
                                PlexEndpointRacer(plexClient).raceBestEndpoint(routes)
                            }.getOrNull()
                        }
                        if (verified == null || !verified.machineIdentifier.equals(primaryServer.clientIdentifier, true)) {
                            if (ctx.plexAuthAttemptGen.get() == attemptGen) {
                                ctx.ui.update { cur ->
                                    cur.copy(
                                        plex = cur.plex.copy(
                                            isSigningIn = false,
                                            pinCode = "",
                                            errorMessage = ctx.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE),
                                        ),
                                    )
                                }
                            }
                            return@launch
                        }
                    }
                    fun isAttemptCurrent() = ctx.plexCredentialGen.get() == expectedCredGen &&
                        ctx.plexAuthAttemptGen.get() == attemptGen &&
                        ctx.ui.value.activeProfile.id == requestingProfile &&
                        !ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) &&
                        ctx.isPlexModuleEnabled()
                    val committed = withContext(NonCancellable + ctx.ioDispatcher) {
                        var retired: RetiredPlexPlayback? = null
                        val saved = ctx.configMutex.withLock {
                            if (!isAttemptCurrent()) return@withLock null
                            val prev = readCredentials(attemptGen, recoverCorruptAsEmpty = true) ?: return@withLock null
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
                                verifiedSingleUnprotectedOwnerUuid = if (
                                    users.size == 1 &&
                                    adminUser != null &&
                                    !adminUser.protected &&
                                    !adminUser.restricted
                                ) adminUser.uuid else "",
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
                            // A new link to the same account keeps what is playing, even though its token changed.
                            if (prev.isConfigured && !isSamePlexIdentity(prev, updated)) {
                                retired = withContext(ctx.mainImmediate) { retireActivePlayback(prev) }
                            }
                            if (!isAttemptCurrent() || !saveCredentials(updated, attemptGen)) {
                                retired?.let(::releaseRetiredPlayback)
                                return@withLock null
                            }
                            ctx.host.refreshActiveConfiguredSecrets()
                            val committedCredGen = ctx.plexCredentialGen.incrementAndGet()
                            ctx.interactiveHomeSession = PlexControllerContext.InteractiveHomeSession(
                                requestingProfile,
                                ctx.nextPlexSession(),
                                updated.serverMachineId,
                                updated.activeHomeUserUuid,
                            )
                            updated to committedCredGen
                        }
                        val replaced = retired
                        if (saved != null && replaced != null) {
                            withContext(ctx.mainImmediate) {
                                closeRetiredPlayback(replaced)
                                ctx.platform.publishWatchNext(emptyList(), PlexConfig())
                            }
                        }
                        saved
                    } ?: return@launch

                    val (savedCfg, committedCredGen) = committed
                    plexClient.clearCache()
                    ctx.clearTrackedPartAndStreamSelections()
                    ctx.activeEndpoint = null
                    withContext(ctx.mainImmediate) {
                        if (ctx.plexCredentialGen.get() != committedCredGen) return@withContext
                        onCancelLibraryJobs()
                        ctx.homeRevision.incrementAndGet()
                        ctx.syncPlexArtworkAuth(savedCfg)
                        ctx.ui.update { cur ->
                            cur.copy(
                                // Never carry a previous account's library into a new OAuth session.
                                plex = ctx.plexConfigToUiState(savedCfg).copy(
                                    smartRules = cur.plex.smartRules,
                                    isSigningIn = false,
                                    pinCode = "",
                                    pinExpiresAtText = "",
                                    homeUsers = users,
                                    homeUsersHydrated = users.isNotEmpty(),
                                    errorMessage = null,
                                    homeSessionLocked = false,
                                    sessionRevision = cur.plex.sessionRevision + 1,
                                ),
                            )
                        }
                        ctx.onAccountReplaced?.invoke()
                        ctx.showToast(ctx.str(VmStringKey.PLEX_CONNECTED_TOAST, savedCfg.serverName.ifBlank { savedCfg.username }))
                    }
                    val winner = router.raceEndpoints(forceRefresh = true)
                    if (winner != null) {
                        onLoadHomeHubs(true)
                    }
                    return@launch
                }
            }
            if (ctx.plexAuthAttemptGen.get() == attemptGen && ctx.isPlexModuleEnabled()) {
                ctx.ui.update { cur ->
                    cur.copy(
                        plex = cur.plex.copy(
                            isSigningIn = false,
                            pinCode = "",
                            pinExpiresAtText = "",
                            errorMessage = ctx.str(VmStringKey.PLEX_ERR_PIN_EXPIRED),
                        ),
                    )
                }
            }
        }
    }

    fun cancelAuth() {
        ctx.plexAuthAttemptGen.incrementAndGet()
        pinAuthJob?.cancel()
        pinAuthJob = null
        ctx.ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    isSigningIn = false,
                    pinCode = "",
                    pinExpiresAtText = "",
                    errorMessage = null,
                ),
            )
        }
    }

    // ---- Plex Home Users & 4-Digit PIN Switching ----

    fun loadHomeUsers(forceRefresh: Boolean = false) {
        if (!ctx.isPlexModuleEnabled()) return
        val sessionGen = ctx.plexSessionGen.get()
        val plexClient = ctx.getOrCreateClient()
        val acquired: Pair<Long, Job?> = synchronized(rosterLock) {
            if (ctx.plexSessionGen.get() != sessionGen) return
            if (!forceRefresh && rosterRequestSession == sessionGen) return
            val prior = if (forceRefresh) rosterJob else null
            val gen = ++rosterRequestGen
            rosterRequestSession = sessionGen
            gen to prior
        }
        val (myGen, priorJob) = acquired
        priorJob?.cancel()
        val launched = ctx.scope.launch {
            val usersRes = try {
                withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        val cfg = ctx.secretStore.getPlexConfig()
                        if (!cfg.isConfigured) return@runSuspendCatching emptyList()
                        plexClient.fetchHomeUsers(
                            accountToken = cfg.accountToken,
                            clientIdentifier = cfg.clientIdentifier,
                            platform = ctx.plexPlatformName(),
                            platformVersion = ctx.plexPlatformVersion(),
                            device = ctx.plexDevice(),
                            deviceName = ctx.plexDeviceName(),
                        )
                    }
                }
            } finally {
                synchronized(rosterLock) {
                    if (rosterRequestGen == myGen) {
                        rosterRequestSession = null
                        rosterJob = null
                    }
                }
            }
            if (!ctx.isPlexModuleEnabled() || ctx.plexSessionGen.get() != sessionGen) return@launch
            usersRes.onSuccess { users ->
                // H36: Persist or clear the verified single-unprotected-owner marker BEFORE publishing
                // hydrated state so observers and subsequent loadHomeUsers() calls see the updated config.
                val cfg = if (users.isNotEmpty() && ctx.plexSessionGen.get() == sessionGen) {
                    withContext(NonCancellable + ctx.ioDispatcher) {
                        ctx.configMutex.withLock {
                            val latest = readCredentials() ?: return@withLock null
                            if (latest.isConfigured) {
                                val owner = latest.ownerUserUuid.trim()
                                val singleUser = users.singleOrNull()
                                val verifiedOwner = if (
                                    owner.isNotEmpty() &&
                                    singleUser != null &&
                                    singleUser.uuid.equals(owner, ignoreCase = true) &&
                                    !singleUser.protected && !singleUser.restricted &&
                                    latest.homeUserTokens.keys.all { it.equals(owner, ignoreCase = true) }
                                ) owner else ""
                                if (latest.verifiedSingleUnprotectedOwnerUuid != verifiedOwner) {
                                    val updated = latest.copy(verifiedSingleUnprotectedOwnerUuid = verifiedOwner)
                                    if (saveCredentials(updated)) updated else latest
                                } else {
                                    latest
                                }
                            } else {
                                latest
                            }
                        }
                    }
                } else {
                    withContext(ctx.ioDispatcher) { runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig()) }
                }
                if (cfg == null || !ctx.isPlexModuleEnabled() || ctx.plexSessionGen.get() != sessionGen) return@launch
                var reevaluateProfile: UserProfileEntity? = null
                withContext(ctx.mainImmediate) {
                    ctx.ui.update { cur ->
                        if (ctx.plexSessionGen.get() != sessionGen || !ctx.isPlexModuleEnabled(cur)) return@update cur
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
                            val isSingletonOwner = ctx.isVerifiedUnboundHomeOwner(cfg, prof, nextState.plex)
                            val stillAuthorized = ctx.hasInteractiveSession(cfg, nextState) &&
                                users.any { it.uuid.equals(activeUuid, ignoreCase = true) }
                            val shouldReevaluate = boundUuid.isEmpty() && !stillAuthorized && when {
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
                reevaluateProfile?.let {
                    if (ctx.plexSessionGen.get() == sessionGen && ctx.ui.value.activeProfile.id == it.id) onAppProfileSwitched(it)
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                withContext(ctx.mainImmediate) {
                    ctx.ui.update { cur ->
                        if (ctx.plexSessionGen.get() != sessionGen || !ctx.isPlexModuleEnabled(cur)) return@update cur
                        if (!cur.plex.homeSessionLocked || cur.plex.homeUsersHydrated) return@update cur
                        cur.copy(
                            plex = cur.plex.copy(
                                errorMessage = ctx.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE),
                            ),
                        )
                    }
                }
            }
        }
        synchronized(rosterLock) {
            if (rosterRequestGen == myGen) rosterJob = launched
        }
        launched.invokeOnCompletion {
            synchronized(rosterLock) {
                if (rosterRequestGen == myGen) {
                    rosterRequestSession = null
                    rosterJob = null
                }
            }
        }
    }

    private enum class HomeSwitchOutcome { SUCCESS, TRANSPORT_FAILURE, REJECTED }

    suspend fun switchHomeUser(userUuid: String, pin: String? = null): Boolean =
        switchHomeUserInternal(userUuid = userUuid, pin = pin, showErrorFeedback = true) == HomeSwitchOutcome.SUCCESS

    private suspend fun switchHomeUserInternal(
        userUuid: String,
        pin: String? = null,
        showErrorFeedback: Boolean = true,
        profileBindingSwitch: Boolean = false,
    ): HomeSwitchOutcome {
        val cleanUuid = userUuid.trim()
        if (cleanUuid.isEmpty() || !ctx.isPlexModuleEnabled()) return HomeSwitchOutcome.REJECTED
        val gateProfileId = ctx.ui.value.activeProfile.id
        val profileGeneration = ctx.profileSwitchGen.get()
        fun switchAllowed(): Boolean {
            if (ctx.profileSwitchGen.get() != profileGeneration) return false
            if (profileBindingSwitch) return true
            val st = ctx.ui.value
            return !st.isProfileSelectionRequired && st.activeProfile.id == gateProfileId && st.allowsPlexHomeSwitchTo(cleanUuid)
        }
        val allowedUpFront = profileBindingSwitch || ctx.configMutex.withLock { switchAllowed() }
        if (!allowedUpFront) {
            if (showErrorFeedback) {
                withContext(ctx.mainImmediate) { ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)) }
            }
            return HomeSwitchOutcome.REJECTED
        }
        val sessionGen = ctx.plexSessionGen.get()
        val plexClient = ctx.getOrCreateClient()
        withContext(ctx.mainImmediate) {
            ctx.ui.update { cur -> cur.copy(plex = cur.plex.copy(isBusy = true, errorMessage = null)) }
        }
        val (savedCfg, committedSession) = try {
            val switchRes = withContext(ctx.ioDispatcher) {
                runSuspendCatching {
                    val cfg = readCredentials() ?: return@runSuspendCatching null
                    if (!cfg.isConfigured) throw IllegalStateException(ctx.str(VmStringKey.PLEX_NOT_CONNECTED))
                    val (switchedUser, userToken) = plexClient.switchHomeUser(
                        accountToken = cfg.accountToken,
                        userUuid = cleanUuid,
                        clientIdentifier = cfg.clientIdentifier,
                        pin = pin,
                        platform = ctx.plexPlatformName(),
                        platformVersion = ctx.plexPlatformVersion(),
                        device = ctx.plexDevice(),
                        deviceName = ctx.plexDeviceName(),
                    )
                    check(switchedUser.uuid.equals(cleanUuid, ignoreCase = true) && userToken.isNotBlank()) {
                        ctx.str(VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED)
                    }
                    withContext(NonCancellable) {
                        var retired: RetiredPlexPlayback? = null
                        val saved = ctx.configMutex.withLock {
                            if (ctx.plexSessionGen.get() != sessionGen || !ctx.isPlexModuleEnabled() || !switchAllowed()) {
                                return@withLock null
                            }
                            val latest = readCredentials() ?: return@withLock null
                            val resolvedOwner = if (switchedUser.admin && latest.ownerUserUuid.isBlank()) switchedUser.uuid else latest.ownerUserUuid
                            val updatedTokens = latest.homeUserTokens + (switchedUser.uuid to userToken)
                            val clearVerifiedOwner = !switchedUser.uuid.equals(resolvedOwner.trim(), ignoreCase = true) ||
                                switchedUser.protected ||
                                switchedUser.restricted ||
                                !updatedTokens.keys.all { it.equals(resolvedOwner.trim(), ignoreCase = true) }
                            val next = latest.copy(
                                ownerUserUuid = resolvedOwner,
                                activeHomeUserUuid = switchedUser.uuid,
                                activeHomeUserTitle = switchedUser.title.ifBlank {
                                    ctx.ui.value.plex.homeUsers.firstOrNull { it.uuid.equals(cleanUuid, ignoreCase = true) }?.title.orEmpty()
                                },
                                homeUserTokens = updatedTokens,
                                verifiedSingleUnprotectedOwnerUuid = if (clearVerifiedOwner) "" else latest.verifiedSingleUnprotectedOwnerUuid,
                                homeSessionLocked = false,
                            )
                            if (latest.isConfigured && !isSamePlexIdentity(latest, next)) {
                                retired = withContext(ctx.mainImmediate) { retireActivePlayback(latest) }
                            }
                            if (!saveCredentials(next)) {
                                retired?.let(::releaseRetiredPlayback)
                                return@withLock null
                            }
                            ctx.host.refreshActiveConfiguredSecrets()
                            ctx.plexCredentialGen.incrementAndGet()
                            val committed = ctx.nextPlexSession()
                            ctx.interactiveHomeSession = if (profileBindingSwitch) null else PlexControllerContext.InteractiveHomeSession(
                                gateProfileId,
                                committed,
                                next.serverMachineId,
                                next.activeHomeUserUuid,
                                explicitSwitch = true,
                            )
                            next to committed
                        }
                        val replaced = retired
                        if (saved != null && replaced != null) {
                            withContext(ctx.mainImmediate) {
                                closeRetiredPlayback(replaced)
                            }
                        }
                        saved
                    }
                }
            }
            switchRes.getOrElse { err ->
                if (err is CancellationException) throw err
                val isTransport = PlexEndpointRouter.isTransportFailure(err)
                if (showErrorFeedback || !isTransport) {
                    withContext(ctx.mainImmediate) {
                        val msg = ctx.scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED)
                        ctx.ui.update { cur -> cur.copy(plex = cur.plex.copy(isBusy = false, errorMessage = msg)) }
                        ctx.showToast(msg)
                    }
                }
                return if (isTransport) HomeSwitchOutcome.TRANSPORT_FAILURE else HomeSwitchOutcome.REJECTED
            } ?: return HomeSwitchOutcome.REJECTED
        } finally {
            withContext(NonCancellable + ctx.mainImmediate) {
                ctx.ui.update { cur ->
                    if (!cur.plex.isBusy) cur else cur.copy(plex = cur.plex.copy(isBusy = false))
                }
            }
        }
        fun stillCurrent() = ctx.plexSessionGen.get() == committedSession && ctx.isPlexModuleEnabled() && switchAllowed()
        val published = withContext(ctx.mainImmediate) {
            if (!stillCurrent()) return@withContext false
            // A member change invalidates launcher rows before the replacement library can fail.
            ctx.platform.publishWatchNext(emptyList(), savedCfg)
            cancelPendingPlaybackPlan()
            onCancelLibraryJobs()
            plexClient.clearCache()
            ctx.clearTrackedPartAndStreamSelections()
            ctx.homeRevision.incrementAndGet()
            ctx.syncPlexArtworkAuth(savedCfg)
            ctx.ui.update { cur ->
                cur.copy(
                    plex = ctx.plexConfigToUiState(savedCfg, cur.plex).copy(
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
                        searchQuery = "",
                        searchResults = emptyList(),
                        sessionRevision = cur.plex.sessionRevision + 1,
                    ),
                )
            }
            true
        }
        if (!published) return HomeSwitchOutcome.REJECTED
        if (ctx.activeEndpoint == null) {
            router.raceEndpoints(forceRefresh = false)
        }
        if (!stillCurrent()) return HomeSwitchOutcome.REJECTED
        if (ctx.activeEndpoint != null) {
            onLoadHomeHubs(true)
        }
        return HomeSwitchOutcome.SUCCESS
    }

    /**
     * Launcher cards outlive the app's own state, so every profile change republishes what the next
     * profile may see, before any reload that could fail.
     */
    private fun publishWatchNextForProfile(vodLocked: Boolean, cfg: PlexConfig) {
        if (vodLocked) {
            ctx.platform.publishWatchNext(emptyList(), PlexConfig())
            return
        }
        val allowed = ctx.ui.value.plex.hubs
            .firstOrNull { it.hubIdentifier == com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID }
            ?.items
            .orEmpty()
        ctx.platform.publishWatchNext(allowed, cfg, ctx.activeEndpoint?.baseUrl.orEmpty())
    }

    suspend fun onAppProfileSwitched(next: UserProfileEntity) {
        cancelPendingPlaybackPlan()
        if (!ctx.isPlexModuleEnabled()) return
        ctx.interactiveHomeSession = null
        onCancelHomeLoadJob()
        ctx.clearTrackedPartAndStreamSelections()
        val switchGen = ctx.profileSwitchGen.incrementAndGet()
        val entryActiveProfileId = ctx.ui.value.activeProfile.id
        fun isProfileSwitchSuperseded(): Boolean {
            val cur = ctx.ui.value
            return ctx.profileSwitchGen.get() != switchGen ||
                !ctx.isPlexModuleEnabled(cur) ||
                (cur.activeProfile.id != next.id && cur.activeProfile.id != entryActiveProfileId) ||
                (cur.activeProfile.isKidsProfile && !next.isKidsProfile)
        }
        val smartRules = withContext(ctx.ioDispatcher) {
            runSuspendCatching { ctx.db.plexDownloadRuleDao().getForProfile(next.id) }.getOrDefault(emptyList())
        }
        if (isProfileSwitchSuperseded()) return
        withContext(ctx.mainImmediate) {
            ctx.ui.update { cur ->
                cur.copy(
                    plex = cur.plex.copy(
                        smartRules = smartRules,
                        artworkScope = cur.plex.accountScope ?: PlatformCrypto.generateUuid(),
                        artworkProfileId = next.id,
                    ),
                )
            }
        }
        val cfg = withContext(ctx.ioDispatcher) { readCredentials() } ?: return
        if (!cfg.isConfigured || isProfileSwitchSuperseded()) return

        val targetHomeUuid = next.plexHomeUserUuid?.trim()?.takeIf { it.isNotEmpty() }
        val curHomeUuid = cfg.activeHomeUserUuid.trim()
        val hasTargetToken = targetHomeUuid != null &&
            cfg.effectiveTokenForUser(targetHomeUuid, strict = cfg.hasTrackedHomeUsers).isNotBlank()
        if (targetHomeUuid != null && curHomeUuid.equals(targetHomeUuid, ignoreCase = true) && hasTargetToken) {
            var shouldLoadHubs = false
            var shouldClearWatchNext = false
            withContext(ctx.mainImmediate) {
                ctx.ui.update { cur ->
                    val nextSt = cur.copy(activeProfile = next)
                    val effRules = ParentalGate.effectiveRules(cur.parent, next)
                    val lockVod = effRules.restricted && effRules.lockReplays
                    shouldClearWatchNext = lockVod
                    val filteredSections = if (lockVod) emptyList() else cur.plex.sections.filter { ctx.allowsCategory(it.title, nextSt) }
                    val keptSectionKey = cur.plex.selectedSectionKey?.takeIf { k -> filteredSections.any { it.key == k } }
                    val filteredDetail = if (lockVod) null else cur.plex.detailItem?.takeIf {
                        ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                    }
                    val filteredHubs = if (lockVod) emptyList() else cur.plex.hubs.mapNotNull { hub ->
                        val items = hub.items.filter { ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating) }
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
                                ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                            },
                            detailItem = filteredDetail,
                            detailChildren = if (filteredDetail == null) emptyList() else cur.plex.detailChildren.filter {
                                ctx.allowsCategory(
                                    it.librarySectionTitle.ifBlank { filteredDetail.librarySectionTitle },
                                    nextSt,
                                    ParentalGate.effectiveItemRating(it.contentRating, filteredDetail.contentRating),
                                )
                            },
                            searchResults = if (lockVod) emptyList() else cur.plex.searchResults.filter {
                                ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                            },
                        ),
                    )
                }
            }
            publishWatchNextForProfile(vodLocked = shouldClearWatchNext, cfg = cfg)
            if (shouldLoadHubs && ctx.activeEndpoint != null) {
                onLoadHomeHubs(false)
            }
            return
        }

        val currentPlexUi = ctx.ui.value.plex
        val rosterHydrated = currentPlexUi.homeUsersHydrated || currentPlexUi.homeUsers.isNotEmpty()
        val isSingleUserAdultOwner = ctx.isVerifiedUnboundHomeOwner(cfg, next, currentPlexUi) &&
            (curHomeUuid.isEmpty() || curHomeUuid.equals(cfg.ownerUserUuid.trim(), ignoreCase = true))
        if (isSingleUserAdultOwner) {
            val restoredResult = withContext(NonCancellable + ctx.ioDispatcher) {
                ctx.configMutex.withLock {
                    if (isProfileSwitchSuperseded()) return@withLock null
                    val latest = readCredentials() ?: return@withLock null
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
                            if (!saveCredentials(it)) return@withLock null
                            ctx.host.refreshActiveConfiguredSecrets()
                            ctx.plexCredentialGen.incrementAndGet()
                        }
                    } else {
                        latest
                    }
                    val tokenOk = nextCfg.effectiveTokenForUser(cleanOwnerUuid, strict = nextCfg.hasTrackedHomeUsers).isNotBlank()
                    if (!tokenOk) return@withLock null
                    val expectedSessionGen = ctx.nextPlexSession()
                    nextCfg to expectedSessionGen
                }
            }
            if (restoredResult != null) {
                val (restoredCfg, expectedSessionGen) = restoredResult
                var shouldLoadHubs = false
                var vodLocked = false
                withContext(ctx.mainImmediate) {
                    if (isProfileSwitchSuperseded() || ctx.plexSessionGen.get() != expectedSessionGen) return@withContext
                    ctx.syncPlexArtworkAuth(restoredCfg)
                    ctx.ui.update { cur ->
                        val nextSt = cur.copy(activeProfile = next)
                        val effRules = ParentalGate.effectiveRules(cur.parent, next)
                        val lockVod = effRules.restricted && effRules.lockReplays
                        val filteredSections = if (lockVod) emptyList() else cur.plex.sections.filter { ctx.allowsCategory(it.title, nextSt) }
                        val keptSectionKey = cur.plex.selectedSectionKey?.takeIf { k -> filteredSections.any { it.key == k } }
                        val filteredDetail = if (lockVod) null else cur.plex.detailItem?.takeIf {
                            ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                        }
                        vodLocked = lockVod
                        val filteredHubs = if (lockVod) emptyList() else cur.plex.hubs.mapNotNull { hub ->
                            val items = hub.items.filter { ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating) }
                            if (items.isEmpty()) null else hub.copy(items = items)
                        }
                        shouldLoadHubs = !lockVod && (filteredSections.isEmpty() || filteredHubs.isEmpty())
                        cur.copy(
                            plex = ctx.plexConfigToUiState(restoredCfg, cur.plex).copy(
                                homeSessionLocked = false,
                                sections = filteredSections,
                                selectedSectionKey = keptSectionKey,
                                hubs = filteredHubs,
                                sectionItems = if (lockVod) emptyList() else cur.plex.sectionItems.filter {
                                    ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                                },
                                detailItem = filteredDetail,
                                detailChildren = if (filteredDetail == null) emptyList() else cur.plex.detailChildren.filter {
                                    ctx.allowsCategory(
                                        it.librarySectionTitle.ifBlank { filteredDetail.librarySectionTitle },
                                        nextSt,
                                        ParentalGate.effectiveItemRating(it.contentRating, filteredDetail.contentRating),
                                    )
                                },
                                searchResults = if (lockVod) emptyList() else cur.plex.searchResults.filter {
                                    ctx.allowsCategory(it.librarySectionTitle, nextSt, it.contentRating)
                                },
                                errorMessage = null,
                                sessionRevision = cur.plex.sessionRevision + 1,
                            ),
                        )
                    }
                    publishWatchNextForProfile(vodLocked = vodLocked, cfg = restoredCfg)
                    if (shouldLoadHubs) {
                        onLoadHomeHubs(false)
                    }
                }
                return
            }
        }

        // Clear the active Home user session, cached responses, artwork auth, and UI slices BEFORE
        // attempting any Home user switch so the next profile never inherits the previous member's identity.
        onCancelLibraryJobs()
        ctx.plexClientInstance?.clearCache()
        ctx.clearTrackedPartAndStreamSelections()
        ctx.homeRevision.incrementAndGet()
        val shouldLockUnbound = targetHomeUuid != null ||
            !rosterHydrated ||
            currentPlexUi.homeUsers.size > 1 ||
            currentPlexUi.homeUsers.any { it.protected || it.restricted } ||
            cfg.homeUserTokens.isNotEmpty() ||
            cfg.ownerUserUuid.isNotBlank()
        val clearedResult = withContext(NonCancellable + ctx.ioDispatcher) {
            ctx.configMutex.withLock {
                if (isProfileSwitchSuperseded()) return@withLock null
                val latest = readCredentials() ?: return@withLock null
                val nextCleared = latest.copy(
                    activeHomeUserUuid = "",
                    activeHomeUserTitle = "",
                    homeSessionLocked = shouldLockUnbound,
                )
                if (nextCleared != latest) {
                    if (!saveCredentials(nextCleared)) {
                        // A profile change must still revoke the previous user's access.
                        ctx.nextPlexSession()
                        withContext(ctx.mainImmediate) {
                            ctx.platform.clearPlexArtworkAuth()
                            ctx.ui.update { with(ctx) { it.lockPlexHome() } }
                        }
                        return@withLock null
                    }
                    ctx.host.refreshActiveConfiguredSecrets()
                    ctx.plexCredentialGen.incrementAndGet()
                }
                val expectedSessionGen = ctx.nextPlexSession()
                nextCleared to expectedSessionGen
            }
        } ?: return
        val (clearedCfg, expectedSessionGen) = clearedResult
        withContext(ctx.mainImmediate) {
            if (isProfileSwitchSuperseded() || ctx.plexSessionGen.get() != expectedSessionGen) return@withContext
            ctx.platform.clearPlexArtworkAuth()
            ctx.ui.update { cur ->
                cur.copy(
                    plex = ctx.plexConfigToUiState(clearedCfg, cur.plex).copy(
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
                ).let { if (shouldLockUnbound) with(ctx) { it.lockPlexHome() } else it }
            }
            if (shouldLockUnbound) ctx.platform.publishWatchNext(emptyList(), clearedCfg)
        }

        if (targetHomeUuid == null) {
            if (!rosterHydrated && clearedCfg.isConfigured) {
                loadHomeUsers()
            }
            return
        }
        if (isProfileSwitchSuperseded() || ctx.plexSessionGen.get() != expectedSessionGen) return

        val cachedOfflineToken = clearedCfg.homeUserTokens.entries
            .firstOrNull { it.key.equals(targetHomeUuid, ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val switchOutcome = switchHomeUserInternal(
            userUuid = targetHomeUuid,
            pin = null,
            showErrorFeedback = cachedOfflineToken == null,
            profileBindingSwitch = true,
        )
        if (switchOutcome != HomeSwitchOutcome.SUCCESS) {
            if (isProfileSwitchSuperseded() || ctx.plexSessionGen.get() != expectedSessionGen) return
            // P12-01: Only fall back to the cached Home token on offline/transport failures,
            // never when Plex explicitly rejects the switch online.
            if (cachedOfflineToken != null && switchOutcome == HomeSwitchOutcome.TRANSPORT_FAILURE) {
                val cachedUpdated = withContext(NonCancellable + ctx.ioDispatcher) {
                    ctx.configMutex.withLock {
                        if (isProfileSwitchSuperseded() || ctx.plexSessionGen.get() != expectedSessionGen) {
                            return@withLock null
                        }
                        val latest = readCredentials() ?: return@withLock null
                        val matchedTitle = ctx.ui.value.plex.homeUsers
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
                        if (!saveCredentials(nextCfg)) return@withLock null
                        ctx.host.refreshActiveConfiguredSecrets()
                        ctx.plexCredentialGen.incrementAndGet()
                        ctx.nextPlexSession()
                        nextCfg
                    }
                } ?: return
                ctx.plexClientInstance?.clearCache()
                withContext(ctx.mainImmediate) {
                    if (isProfileSwitchSuperseded()) return@withContext
                    ctx.syncPlexArtworkAuth(cachedUpdated)
                    ctx.ui.update { cur ->
                        cur.copy(
                            plex = ctx.plexConfigToUiState(cachedUpdated, cur.plex).copy(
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
                withContext(ctx.mainImmediate) {
                    if (isProfileSwitchSuperseded() || ctx.plexSessionGen.get() != expectedSessionGen) return@withContext
                    ctx.platform.clearPlexArtworkAuth()
                // M19: Clear previous account's Plex Continue Watching rows from the Android TV launcher.
                ctx.platform.publishWatchNext(emptyList(), PlexConfig())
                    ctx.ui.update { cur ->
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
                                errorMessage = cur.plex.errorMessage ?: ctx.str(VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED),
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
        if (!ctx.isPlexModuleEnabled()) return false
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) {
            ctx.ui.update { cur -> cur.copy(plex = cur.plex.copy(errorMessage = ctx.str(VmStringKey.PLEX_ERR_AUTH_FAILED))) }
            return false
        }
        val normalizedUrl = runCatching { PlexClient.normalizeServerBaseUrl(serverUrl) }.getOrElse { err ->
            ctx.ui.update { cur ->
                cur.copy(plex = cur.plex.copy(errorMessage = ctx.scrubErrorMessage(err.message, VmStringKey.PLEX_ERR_AUTH_FAILED)))
            }
            return false
        }
        val plexClient = ctx.getOrCreateClient()
        val probe = withContext(ctx.ioDispatcher) {
            runSuspendCatching { plexClient.probeIdentity(normalizedUrl, "") }.getOrNull()
        }
        val resolvedMachineId = serverMachineId.trim().ifBlank { probe?.machineIdentifier.orEmpty() }
        val tier = probe?.tier ?: PlexClient.classifyConnectionTier(
            uri = normalizedUrl,
            address = normalizedUrl.toParsedHttpUrlOrNull()?.host.orEmpty(),
            local = false,
        )
        // M87: When already configured and the change would reset identity/routes, verify reachability AND
        // token authentication BEFORE overwriting the working Plex configuration and SMB credentials.
        val preCheckPrev = withContext(ctx.ioDispatcher) {
            readCredentials(recoverCorruptAsEmpty = true)
        } ?: return false
        if (preCheckPrev.isConfigured) {
            val preTokenChanged = cleanToken != preCheckPrev.accountToken.trim() &&
                (preCheckPrev.serverAccessToken.trim().isEmpty() || cleanToken != preCheckPrev.serverAccessToken.trim())
            val preMachineId = preCheckPrev.serverMachineId.trim()
            val prePrimaryUrl = preCheckPrev.lanBaseUrls.firstOrNull()
                ?: preCheckPrev.tailscaleBaseUrls.firstOrNull()
                ?: preCheckPrev.wanBaseUrls.firstOrNull()
            val preHost = prePrimaryUrl?.toParsedHttpUrlOrNull()?.host.orEmpty()
            val newHostPre = normalizedUrl.toParsedHttpUrlOrNull()?.host.orEmpty()
            val preServerChanged = (preMachineId.isNotEmpty() && resolvedMachineId.isNotEmpty() &&
                !preMachineId.equals(resolvedMachineId, ignoreCase = true)) ||
                ((preMachineId.isEmpty() || resolvedMachineId.isEmpty()) &&
                    prePrimaryUrl != null && !preHost.equals(newHostPre, ignoreCase = true))
            if (preTokenChanged || preServerChanged) {
                if (probe == null) {
                    ctx.ui.update { cur ->
                        cur.copy(plex = cur.plex.copy(errorMessage = ctx.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE)))
                    }
                    return false
                }
                val verifyClientId = preCheckPrev.clientIdentifier.ifBlank { PlexClient.generateClientIdentifier() }
                val authOk = withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        plexClient.fetchSections(normalizedUrl, cleanToken, verifyClientId)
                        true
                    }.getOrDefault(false)
                }
                if (!authOk) {
                    ctx.ui.update { cur ->
                        cur.copy(plex = cur.plex.copy(errorMessage = ctx.str(VmStringKey.PLEX_ERR_AUTH_FAILED)))
                    }
                    return false
                }
            }
        }
        val saveResult = withContext(NonCancellable + ctx.ioDispatcher) {
            var retired: RetiredPlexPlayback? = null
            val saved = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                    withContext(ctx.mainImmediate) { ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)) }
                    return@withLock null
                }
                val prev = readCredentials(recoverCorruptAsEmpty = true) ?: return@withLock null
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
                val finalMachineId = resolvedMachineId.ifBlank {
                    if (resetIdentityAndRoutes) "" else prev.serverMachineId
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
                    serverMachineId = finalMachineId,
                    serverAccessToken = cleanToken,
                    ownerUserUuid = if (resetIdentityAndRoutes) "" else prev.ownerUserUuid,
                    activeHomeUserUuid = if (resetIdentityAndRoutes) "" else prev.activeHomeUserUuid,
                    activeHomeUserTitle = if (resetIdentityAndRoutes) "" else prev.activeHomeUserTitle,
                    homeUserTokens = if (resetIdentityAndRoutes) emptyMap() else prev.homeUserTokens,
                    verifiedSingleUnprotectedOwnerUuid = if (resetIdentityAndRoutes) "" else prev.verifiedSingleUnprotectedOwnerUuid,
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
                if (resetIdentityAndRoutes) {
                    retired = withContext(ctx.mainImmediate) { retireActivePlayback(prev) }
                }
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) || !saveCredentials(updated)) {
                    retired?.let(::releaseRetiredPlayback)
                    return@withLock null
                }
                ctx.host.refreshActiveConfiguredSecrets()
                val committedCredGen = ctx.plexCredentialGen.incrementAndGet()
                // P1-22: preserve interactiveHomeSession generation when identity/routes did not reset; clear on reset.
                val preservedSession = if (resetIdentityAndRoutes) {
                    null
                } else {
                    ctx.interactiveHomeSession?.takeIf { ctx.hasInteractiveSession(prev, ctx.ui.value) }
                }
                val newGen = ctx.nextPlexSession()
                ctx.interactiveHomeSession = preservedSession?.copy(generation = newGen)
                Triple(updated, resetIdentityAndRoutes, committedCredGen)
            }
            val replaced = retired
            if (saved != null && replaced != null) {
                withContext(ctx.mainImmediate) {
                    closeRetiredPlayback(replaced)
                    ctx.platform.publishWatchNext(emptyList(), PlexConfig())
                }
            }
            saved
        } ?: return false
        val (savedCfg, resetIdentityAndRoutes, committedCredGen) = saveResult
        val published = withContext(ctx.mainImmediate) {
            if (ctx.plexCredentialGen.get() != committedCredGen) return@withContext false
            plexClient.clearCache()
            if (resetIdentityAndRoutes) {
                ctx.clearTrackedPartAndStreamSelections()
                ctx.homeRevision.incrementAndGet()
                onCancelLibraryJobs()
            }
            ctx.activeEndpoint = probe
            ctx.syncPlexArtworkAuth(savedCfg, probe?.baseUrl ?: normalizedUrl)
            ctx.ui.update { cur ->
                val previous = if (resetIdentityAndRoutes) PlexUiState(smartRules = cur.plex.smartRules) else cur.plex
                val basePlex = ctx.plexConfigToUiState(savedCfg, previous)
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
            if (resetIdentityAndRoutes) ctx.onAccountReplaced?.invoke()
            ctx.showToast(ctx.str(VmStringKey.PLEX_CONNECTED_TOAST, savedCfg.serverName))
            true
        }
        if (!published || ctx.plexCredentialGen.get() != committedCredGen) return false
        router.raceEndpointsAsync(forceRefresh = true)
        onLoadHomeHubs(true)
        return true
    }

    /**
     * Performs a serialized read-modify-write on [secretStore] under [configMutex], enforcing
     * [ControllerAccessPolicy.isMutationBlocked] both upfront and inside the lock, and publishing
     * [uiUpdate] on [mainImmediate] while holding [configMutex] so concurrent mutations cannot
     * apply UI state updates out of order (P1-22).
     */
    private suspend fun mutatePlexConfig(
        requireMutationAllowed: Boolean = true,
        bumpSessionGen: Boolean = false,
        refreshSecrets: Boolean = false,
        uiUpdate: ((MainUiState, PlexConfig) -> MainUiState)? = null,
        transform: (PlexConfig) -> PlexConfig,
    ): PlexConfig? {
        if (requireMutationAllowed && ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            return null
        }
        return withContext(ctx.ioDispatcher) {
            ctx.configMutex.withLock {
                if (requireMutationAllowed && ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                    return@withLock null
                }
                val cur = readCredentials() ?: return@withLock null
                val next = transform(cur)
                if (next != cur) {
                    if (!saveCredentials(next)) return@withLock null
                    if (refreshSecrets) {
                        ctx.host.refreshActiveConfiguredSecrets()
                    }
                    if (bumpSessionGen) {
                        val grant = ctx.interactiveHomeSession?.takeIf {
                            ctx.hasInteractiveSession(cur, ctx.ui.value) && cur.serverMachineId == next.serverMachineId &&
                                cur.activeHomeUserUuid == next.activeHomeUserUuid && !next.homeSessionLocked &&
                                cur.effectiveTokenForUser(strict = true) == next.effectiveTokenForUser(strict = true)
                        }
                        val generation = ctx.nextPlexSession()
                        ctx.interactiveHomeSession = grant?.copy(generation = generation)
                    }
                }
                if (uiUpdate != null) {
                    withContext(ctx.mainImmediate) {
                        ctx.ui.update { state -> uiUpdate(state, next) }
                    }
                }
                next
            }
        }
    }

    fun upsertSmbMapping(mapping: PlexSmbPathMapping) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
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
        ctx.scope.launch {
            val updated = mutatePlexConfig(
                requireMutationAllowed = true,
                bumpSessionGen = true,
                uiUpdate = { cur, next -> cur.copy(plex = ctx.plexConfigToUiState(next, cur.plex)) },
            ) { cur ->
                val nextList = cur.smbPathMappings.filterNot {
                    it.id == normalizedMapping.id || it.serverPathPrefix.equals(cleanPrefix, ignoreCase = true)
                } + normalizedMapping
                cur.copy(smbPathMappings = nextList)
            } ?: return@launch
            if (ctx.isPlexModuleEnabled() && updated.isConfigured) {
                router.raceEndpoints(forceRefresh = true)
            }
        }
    }

    fun removeSmbMapping(mappingIdOrPrefix: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val clean = mappingIdOrPrefix.trim()
        if (clean.isEmpty()) return
        ctx.scope.launch {
            val updated = mutatePlexConfig(
                requireMutationAllowed = true,
                bumpSessionGen = true,
                uiUpdate = { cur, next -> cur.copy(plex = ctx.plexConfigToUiState(next, cur.plex)) },
            ) { cur ->
                cur.copy(
                    smbPathMappings = cur.smbPathMappings.filterNot {
                        it.id == clean || it.serverPathPrefix.equals(clean, ignoreCase = true)
                    },
                )
            } ?: return@launch
            if (ctx.isPlexModuleEnabled() && updated.isConfigured) {
                router.raceEndpoints(forceRefresh = true)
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
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        ctx.scope.launch {
            updateSmbCredentialsAndGet(
                allowSmbDirectPath = allowSmbDirectPath,
                smbHostOverride = smbHostOverride,
                smbUsername = smbUsername,
                smbPassword = smbPassword,
                keepExistingPassword = keepExistingPassword,
                smbDomain = smbDomain,
                smbAllowUnencryptedSmb2Fallback = smbAllowUnencryptedSmb2Fallback,
            )
        }
    }

    /** M140: Saves Plex SMB credentials and returns the persisted [PlexConfig] so Save & Test uses fresh values. */
    suspend fun updateSmbCredentialsAndGet(
        allowSmbDirectPath: Boolean,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Boolean = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Boolean = false,
    ): PlexConfig? {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return null
        }
        val updated = mutatePlexConfig(
            requireMutationAllowed = true,
            bumpSessionGen = true,
            refreshSecrets = true,
            uiUpdate = { cur, next -> cur.copy(plex = ctx.plexConfigToUiState(next, cur.plex)) },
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
        } ?: return null
        if (ctx.isPlexModuleEnabled() && updated.isConfigured) {
            router.raceEndpoints(forceRefresh = true)
        }
        return updated
    }

    fun setPreferredPlaybackMode(mode: PlexPlaybackMode) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        ctx.scope.launch {
            mutatePlexConfig(
                requireMutationAllowed = true,
                uiUpdate = { cur, next -> cur.copy(plex = cur.plex.copy(preferredPlaybackMode = next.preferredPlaybackMode)) },
            ) { cur ->
                cur.copy(preferredPlaybackMode = mode)
            }
        }
    }

    fun setRemoteMaxBitrateKbps(kbps: Int) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        val clamped = kbps.coerceAtLeast(0)
        ctx.scope.launch {
            mutatePlexConfig(
                requireMutationAllowed = true,
                uiUpdate = { cur, next -> cur.copy(plex = cur.plex.copy(remoteMaxBitrateKbps = next.remoteMaxBitrateKbps)) },
            ) { cur ->
                cur.copy(remoteMaxBitrateKbps = clamped)
            }
        }
    }

    fun setTranscodeMaxBitrateKbps(kbps: Int) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        val clamped = kbps.coerceAtLeast(0)
        ctx.scope.launch {
            mutatePlexConfig(
                requireMutationAllowed = true,
                uiUpdate = { cur, next -> cur.copy(plex = cur.plex.copy(transcodeMaxBitrateKbps = next.transcodeMaxBitrateKbps)) },
            ) { cur ->
                cur.copy(transcodeMaxBitrateKbps = clamped)
            }
        }
    }

    fun disconnectPlex() {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val prevCastPlex = ctx.host.activeCastTarget as? ActivePlaybackTarget.PlexItemTarget
        val prevLocalPlex = ctx.playback.activeTarget as? ActivePlaybackTarget.PlexItemTarget
        val activeTarget = prevCastPlex ?: prevLocalPlex
        val activePosMs = currentTitlePositionMs(prevCastPlex, prevLocalPlex)
        val disconnectCredGen = ctx.plexCredentialGen.get()
        ctx.scope.launch(ctx.ioDispatcher) {
            val clearOutcome = withContext(NonCancellable) {
                ctx.configMutex.withLock {
                    if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) ||
                        ctx.plexCredentialGen.get() != disconnectCredGen
                    ) {
                        return@withLock Result.success(null)
                    }
                    // Allow explicit disconnect to clear corrupt/unreadable credentials too (VM-H-14).
                    val cur = runSuspendCatching {
                        val store = ctx.secretStore
                        if (store is CheckedPlexSecretStore) store.readPlexConfigOrNull() else store.getPlexConfig()
                    }.getOrNull() ?: PlexConfig()
                    runSuspendCatching { ctx.secretStore.clearPlexConfig() }
                        .map { cur }
                        .also { res ->
                            if (res.isSuccess) {
                                ctx.interactiveHomeSession = null
                                ctx.plexCredentialGen.incrementAndGet()
                                ctx.nextPlexSession()
                                ctx.plexAuthAttemptGen.incrementAndGet()
                                ctx.host.refreshActiveConfiguredSecrets()
                            }
                        }
                }
            }
            val prevCfg = clearOutcome.getOrElse {
                reportCredentialFailure()
                return@launch
            } ?: return@launch

            var stopTarget: ActivePlaybackTarget.PlexItemTarget? = activeTarget
            var stopPosMs: Long = activePosMs
            val teardown = withContext(NonCancellable + ctx.mainImmediate) {
                val clientToClear = ctx.plexClientInstance
                val prevEndpoint = ctx.activeEndpoint
                val prevTranscode = ctx.takeActiveTranscodeSession(null)
                val liveCastPlex = ctx.host.activeCastTarget as? ActivePlaybackTarget.PlexItemTarget
                val liveLocalPlex = ctx.playback.activeTarget as? ActivePlaybackTarget.PlexItemTarget
                val liveTarget = liveCastPlex ?: liveLocalPlex
                if (liveTarget != null) {
                    stopTarget = liveTarget
                    stopPosMs = currentTitlePositionMs(liveCastPlex, liveLocalPlex)
                }
                ctx.plexClientInstance = null
                ctx.activeEndpoint = null
                ctx.clearTrackedPartAndStreamSelections()
                ctx.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                cancelAllJobs()
                onCancelAllNonAuthJobs()
                ctx.platform.clearPlexArtworkAuth()
                // M19: Clear previous account's Plex Continue Watching rows from the Android TV launcher.
                ctx.platform.publishWatchNext(emptyList(), PlexConfig())
                if (ctx.host.pendingCastTarget is ActivePlaybackTarget.PlexItemTarget) {
                    ctx.host.cancelCastCredentialWarning()
                }
                if (liveCastPlex != null) ctx.host.disconnectCast()
                if (liveLocalPlex != null) ctx.playback.closeSinglePlayer()

                ctx.ui.update { cur ->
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
                // After the state update, so an evaluation that starts now already sees no account.
                ctx.onAccountReplaced?.invoke()
                ctx.showToast(ctx.str(VmStringKey.PLEX_DISCONNECTED_TOAST))
                Triple(clientToClear, prevEndpoint, prevTranscode)
            }
            val (clientToClear, prevEndpoint, prevTranscode) = teardown
            val finalTarget = stopTarget
            if (prevCfg.isConfigured && finalTarget != null && clientToClear != null) {
                onReportStoppedSafely(
                    clientToClear,
                    prevCfg,
                    finalTarget.item,
                    finalTarget.plan,
                    stopPosMs,
                    prevEndpoint?.baseUrl.orEmpty(),
                )
            }
            if (prevTranscode != null && clientToClear != null) {
                ctx.stopTranscodeSessionBestEffort(clientToClear, prevTranscode)
            }
            runCatching { clientToClear?.clearCache() }
        }
    }
}
