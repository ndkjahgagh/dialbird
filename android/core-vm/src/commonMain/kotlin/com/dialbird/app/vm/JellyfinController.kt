package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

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
 * Jellyfin client instance, credential/auth/session generations, Quick Connect and password
 * sign-in, phone-driven setup, the bitrate pref, disconnect, home/views/browse/search/paging,
 * detail and seasons, artwork auth, and progress/stopped reporting with the stopped-session
 * de-duplication set. Starting playback stays in the VM player core, which reads the public
 * generation counters, [jellyfinReportMutex], [jellyfinPlaybackPlanJob] and
 * [jellyfinBackgroundResumePosMs] below. Moved verbatim from MainViewModel; dispatchers,
 * the clock, the device model and the client factory are injectable with production defaults
 * equal to what the VM used.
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
) : DomainController(parent) {
    private val clientLock = SynchronizedObject()
    @Volatile var jellyfinHomeStale: Boolean = false
    private var jellyfinQuickConnectJob: Job? = null
    private var jellyfinPasswordAuthJob: Job? = null
    private var jellyfinBrowseJob: Job? = null
    private var jellyfinDetailJob: Job? = null
    /**
     * Launched by MainViewModel.openJellyfinPlayback on [playbackPlanScope] (this controller's
     * scope, so the controller owns it); cancelled here by [cancelPendingJellyfinPlaybackPlan].
     * Make it private once openJellyfinPlayback moves into this controller.
     */
    var jellyfinPlaybackPlanJob: Job? = null

    /** The scope openJellyfinPlayback launches [jellyfinPlaybackPlanJob] on. */
    val playbackPlanScope: CoroutineScope get() = scope
    val jellyfinPlaybackPlanGen = VmAtomicLong(0L)
    val jellyfinSessionGen = VmAtomicLong(0L)
    val jellyfinCredentialGen = VmAtomicLong(0L)
    val jellyfinAuthAttemptGen = VmAtomicLong(0L)
    private var jellyfinProgressJob: Job? = null
    val jellyfinReportMutex = Mutex()
    private val stoppedJellyfinSessions = LinkedHashSet<String>()
    var jellyfinBackgroundResumePosMs: Long = PlaybackConstants.TIME_UNSET
    @Volatile private var jellyfinClientInstance: JellyfinClient? = null

    /** The current client, or null when none has been created since the last disconnect/restore. */
    val client: JellyfinClient? get() = jellyfinClientInstance

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)

    // ---- Cross-domain entry points (bodies moved verbatim from their VM call sites) ----

    /** LanHost.configureJellyfin: the phone setup page submitted server + credentials. */
    suspend fun configureJellyfinFromLan(serverUrl: String, username: String, password: String): String {
        val expectedCredGen = jellyfinCredentialGen.get()
        val expectedAuthGen = jellyfinAuthAttemptGen.incrementAndGet()
        return connectJellyfinFromPhone(
            rawServerUrl = serverUrl,
            username = username,
            password = password,
            expectedCredGen = expectedCredGen,
            expectedAuthGen = expectedAuthGen,
        )
    }

    /** Parental lock (restricted): abandon any in-flight sign-in. */
    fun cancelAuthForRestriction() {
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        jellyfinAuthAttemptGen.incrementAndGet()
    }

    /** Parental lock (replays locked or groups set): drop browse/detail work and mark home stale. */
    fun invalidateBrowseForRestriction() {
        jellyfinBrowseJob?.cancel()
        jellyfinBrowseJob = null
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
        jellyfinSessionGen.incrementAndGet()
        jellyfinHomeStale = true
    }

    /** Cast handoff: stop the local progress heartbeat without reporting. */
    fun cancelProgressHeartbeat() {
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
    }

    /**
     * Backup restore with a new Jellyfin config: cancel every Jellyfin job and detach the
     * current client. Returns the old client so the caller can report/clear it.
     */
    fun swapClientForRestore(): JellyfinClient? {
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        jellyfinBrowseJob?.cancel()
        jellyfinDetailJob?.cancel()
        cancelPendingJellyfinPlaybackPlan()
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val oldJfClient = jellyfinClientInstance
        jellyfinClientInstance = null
        return oldJfClient
    }

    /** Backup restore: report the previous session stopped once (de-duplicated), then clear the old client. */
    fun reportStoppedForRestore(
        oldJfClient: JellyfinClient,
        previousJellyfinForStop: JellyfinConfig,
        prevJfTarget: ActivePlaybackTarget.JellyfinItemTarget,
        prevJfPosMs: Long,
        devName: String,
    ) {
        scope.launch(ioDispatcher) {
            jellyfinReportMutex.withLock {
                if (prevJfTarget.plan.playSessionId !in stoppedJellyfinSessions) {
                    if (stoppedJellyfinSessions.size >= 32) {
                        stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                    }
                    stoppedJellyfinSessions.add(prevJfTarget.plan.playSessionId)
                    runCatching {
                        oldJfClient.reportPlaybackStoppedAsync(
                            config = previousJellyfinForStop,
                            plan = prevJfTarget.plan,
                            positionMs = prevJfPosMs,
                            isTranscoding = prevJfTarget.usingTranscode,
                            deviceName = devName,
                        )
                    }
                }
            }
            runCatching { oldJfClient.clearCache() }
        }
    }


    fun getOrCreateJellyfinClient(): JellyfinClient {
        return jellyfinClientInstance ?: synchronized(clientLock) {
            jellyfinClientInstance ?: clientFactory().also { jellyfinClientInstance = it }
        }
    }

    fun jellyfinDeviceName(): String {
        val model = platform.deviceModel().orEmpty().trim()
        return if (model.isNotEmpty()) "Dialbird ($model)" else "Dialbird Android"
    }

    fun jellyfinConfigToUiState(cfg: JellyfinConfig, prev: JellyfinUiState = JellyfinUiState()): JellyfinUiState {
        return prev.copy(
            enabled = cfg.enabled,
            isConfigured = cfg.isConfigured,
            serverUrl = cfg.serverUrl,
            serverName = cfg.serverName,
            username = cfg.username,
            maxStreamingBitrateBps = cfg.maxStreamingBitrateBps,
        )
    }

    fun syncJellyfinArtworkAuth(cfg: JellyfinConfig) {
        if (!cfg.isConfigured) {
            platform.clearJellyfinArtworkAuth()
            return
        }
        val origin = cfg.serverUrl.trim().toParsedHttpUrlOrNull() ?: run {
            platform.clearJellyfinArtworkAuth()
            return
        }
        val authHeader = JellyfinClient.buildAuthorizationHeader(
            deviceName = jellyfinDeviceName(),
            deviceId = cfg.deviceId.ifBlank { "dialbird" },
            token = cfg.accessToken,
        )
        platform.setJellyfinArtworkAuth(origin, authHeader)
    }

    fun jellyfinServerOrigin(): ParsedHttpUrl? {
        val url = ui.value.jellyfin.serverUrl.trim()
        if (!ui.value.jellyfin.isConfigured || url.isEmpty()) return null
        return url.toParsedHttpUrlOrNull()
    }

    // ---- Optional Jellyfin Media Server ----

    fun startJellyfinQuickConnect(rawServerUrl: String) {
        jellyfinQuickConnectJob?.cancel()
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        val attemptGen = jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = jellyfinCredentialGen.get()
        ui.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    authBusy = true,
                    authError = null,
                    quickConnectCode = "",
                    quickConnectSecret = "",
                    quickConnectPolling = false,
                ),
            )
        }
        jellyfinQuickConnectJob = scope.launch {
            val normalizedUrl = runCatching { JellyfinClient.normalizeServerUrl(rawServerUrl) }.getOrElse { err ->
                ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = err.message ?: str(VmStringKey.JELLYFIN_ERR_INVALID_URL))) }
                return@launch
            }
            val existingDeviceId = withContext(ioDispatcher) { runCatching { secretStore.getJellyfinConfig().deviceId }.getOrDefault("") }
                .ifBlank { JellyfinClient.generateDeviceId() }
            val devName = jellyfinDeviceName()
            val client = getOrCreateJellyfinClient()
            val initResult = withContext(ioDispatcher) {
                runCatching {
                    val (info, canonicalUrl) = client.probeServerCanonicalAsync(normalizedUrl)
                    val enabled = client.isQuickConnectEnabledAsync(canonicalUrl)
                    if (!enabled) throw IllegalStateException(str(VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_DISABLED))
                    val qc = client.initiateQuickConnectAsync(canonicalUrl, existingDeviceId, devName)
                    Triple(info, canonicalUrl, qc)
                }
            }
            val (serverInfo, canonicalUrl, qcState) = initResult.getOrElse { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                ui.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = err.message ?: str(VmStringKey.JELLYFIN_ERR_CONNECT_FAILED)))
                }
                return@launch
            }
            ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        serverUrl = canonicalUrl,
                        serverName = serverInfo.serverName,
                        quickConnectCode = qcState.code,
                        quickConnectSecret = qcState.secret,
                        quickConnectPolling = true,
                        authBusy = false,
                        authError = null,
                    ),
                )
            }
            val deadlineMs = platform.elapsedRealtime() + 180_000L
            while (isActive && platform.elapsedRealtime() < deadlineMs) {
                delay(3_000L)
                val poll = withContext(ioDispatcher) {
                    runCatching { client.pollQuickConnectAsync(canonicalUrl, qcState.secret, existingDeviceId, devName) }
                }.getOrNull() ?: continue
                if (poll.authenticated) {
                    val authRes = withContext(ioDispatcher) {
                        runCatching { client.authenticateWithQuickConnectAsync(canonicalUrl, qcState.secret, existingDeviceId, devName) }
                    }
                    authRes.onSuccess { auth ->
                        try {
                            saveJellyfinSession(
                                serverUrl = canonicalUrl,
                                serverName = serverInfo.serverName,
                                auth = auth,
                                deviceId = existingDeviceId,
                                expectedCredGen = expectedCredGen,
                                expectedAuthGen = attemptGen,
                            )
                            showToast(str(VmStringKey.JELLYFIN_CONNECTED_TOAST, serverInfo.serverName.ifBlank { auth.user.name }))
                        } catch (c: kotlinx.coroutines.CancellationException) {
                            throw c
                        } catch (err: Exception) {
                            ui.update { cur ->
                                cur.copy(jellyfin = cur.jellyfin.copy(quickConnectPolling = false, authError = err.message ?: str(VmStringKey.ERR_SOURCE_SAVE_FAILED)))
                            }
                        }
                    }.onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        ui.update { cur ->
                            cur.copy(jellyfin = cur.jellyfin.copy(quickConnectPolling = false, authError = err.message ?: str(VmStringKey.JELLYFIN_ERR_AUTH_FAILED)))
                        }
                    }
                    return@launch
                }
            }
            ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        quickConnectPolling = false,
                        quickConnectCode = "",
                        quickConnectSecret = "",
                        authError = str(VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_EXPIRED),
                    ),
                )
            }
        }
    }

    fun cancelJellyfinQuickConnect() {
        jellyfinAuthAttemptGen.incrementAndGet()
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        ui.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    quickConnectCode = "",
                    quickConnectSecret = "",
                    quickConnectPolling = false,
                    authBusy = false,
                    authError = null,
                ),
            )
        }
    }

    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) {
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        val attemptGen = jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = jellyfinCredentialGen.get()
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(authBusy = true, authError = null)) }
        jellyfinPasswordAuthJob = scope.launch {
            val res = runCatching {
                connectJellyfinFromPhone(
                    rawServerUrl = rawServerUrl,
                    username = username,
                    password = password,
                    expectedCredGen = expectedCredGen,
                    expectedAuthGen = attemptGen,
                )
            }
            res.onSuccess { msg ->
                showToast(msg)
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                ui.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = err.message ?: str(VmStringKey.JELLYFIN_ERR_AUTH_FAILED)))
                }
            }
        }
    }

    private suspend fun connectJellyfinFromPhone(
        rawServerUrl: String,
        username: String,
        password: String,
        expectedCredGen: Long,
        expectedAuthGen: Long,
    ): String {
        val normalizedUrl = JellyfinClient.normalizeServerUrl(rawServerUrl)
        val cleanUser = username.trim()
        require(cleanUser.isNotEmpty()) { str(VmStringKey.JELLYFIN_ERR_USERNAME_REQUIRED) }
        val existingDeviceId = withContext(ioDispatcher) { secretStore.getJellyfinConfig().deviceId }
            .ifBlank { JellyfinClient.generateDeviceId() }
        val devName = jellyfinDeviceName()
        val client = getOrCreateJellyfinClient()
        val (serverInfo, canonicalUrl, auth) = withContext(ioDispatcher) {
            val (info, resolvedUrl) = client.probeServerCanonicalAsync(normalizedUrl)
            val a = client.authenticateByNameAsync(resolvedUrl, cleanUser, password, existingDeviceId, devName)
            Triple(info, resolvedUrl, a)
        }
        saveJellyfinSession(
            serverUrl = canonicalUrl,
            serverName = serverInfo.serverName,
            auth = auth,
            deviceId = existingDeviceId,
            expectedCredGen = expectedCredGen,
            expectedAuthGen = expectedAuthGen,
        )
        return str(VmStringKey.JELLYFIN_CONNECTED_TOAST, serverInfo.serverName.ifBlank { cleanUser })
    }

    private suspend fun saveJellyfinSession(
        serverUrl: String,
        serverName: String,
        auth: com.dialbird.app.jellyfin.JellyfinAuthResult,
        deviceId: String,
        expectedCredGen: Long,
        expectedAuthGen: Long,
    ) {
        val committed = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) {
            configMutex.withLock {
                check(!ui.value.parent.restricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                if (jellyfinCredentialGen.get() != expectedCredGen || jellyfinAuthAttemptGen.get() != expectedAuthGen) {
                    return@withLock null
                }
                val prev = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                val updated = JellyfinConfig(
                    enabled = true,
                    serverUrl = serverUrl,
                    serverName = serverName.ifBlank { serverUrl },
                    serverId = auth.serverId,
                    userId = auth.user.id,
                    username = auth.user.name,
                    accessToken = auth.accessToken,
                    deviceId = deviceId,
                    maxStreamingBitrateBps = prev.maxStreamingBitrateBps,
                )
                secretStore.setJellyfinConfig(updated)
                host.refreshActiveConfiguredSecrets()
                val committedCredGen = jellyfinCredentialGen.incrementAndGet()
                jellyfinSessionGen.incrementAndGet()
                updated to committedCredGen
            }
        } ?: throw kotlinx.coroutines.CancellationException("Jellyfin authentication attempt was cancelled or superseded")
        val (next, committedCredGen) = committed
        jellyfinClientInstance?.clearCache()
        withContext(mainImmediate) {
            if (jellyfinCredentialGen.get() != committedCredGen) return@withContext
            // Always flush and rotate the Jellyfin image loader on fresh login/reconnect so stale/poisoned artwork caches clear.
            platform.shutdownJellyfinImageLoader()
            syncJellyfinArtworkAuth(next)
            ui.update { cur ->
                cur.copy(
                    jellyfin = jellyfinConfigToUiState(
                        next,
                        JellyfinUiState(sessionRevision = cur.jellyfin.sessionRevision + 1),
                    ),
                )
            }
        }
    }

    fun setJellyfinMaxBitrateBps(bitrateBps: Int) {
        val preset = JellyfinQualityPreset.fromBitrateBps(bitrateBps)
        scope.launch {
            val updated = try {
                withContext(ioDispatcher) {
                    configMutex.withLock {
                        val cur = secretStore.getJellyfinConfig()
                        val next = cur.copy(maxStreamingBitrateBps = preset.maxBitrateBps)
                        secretStore.setJellyfinConfig(next)
                        next
                    }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Exception) {
                showToast(str(VmStringKey.ERR_SOURCE_SAVE_FAILED))
                return@launch
            }
            ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(maxStreamingBitrateBps = updated.maxStreamingBitrateBps)) }
            val activeJf = playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
            if (activeJf != null && ui.value.singlePlayer.isSinglePlayerOpen && !ui.value.cast.isConnected) {
                val rawPosMs = playback.slot0PositionMs()
                val restartAtZero = host.slot0Status() == SlotPlaybackStatus.READY && rawPosMs == 0L
                host.openJellyfinPlayback(
                    item = activeJf.item,
                    nextEpisode = activeJf.nextEpisode,
                    episodeQueue = activeJf.episodeQueue,
                    startOver = restartAtZero,
                    forceTranscode = preset.maxBitrateBps > 0,
                    overrideStartPositionMs = rawPosMs?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET,
                )
            }
        }
    }

    fun cancelPendingJellyfinPlaybackPlan() {
        jellyfinPlaybackPlanGen.incrementAndGet()
        jellyfinPlaybackPlanJob?.cancel()
        jellyfinPlaybackPlanJob = null
    }

    fun disconnectJellyfin() {
        val prevCastJf = host.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val prevLocalJf = playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val activeJfTarget = prevCastJf ?: prevLocalJf
        val activeJfPosMs = if (prevCastJf != null) {
            host.castPositionMs().coerceAtLeast(0L)
        } else {
            playback.slot0PositionMs()?.takeIf { it >= 0L }
                ?: jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                ?: 0L
        }
        val clientToClear = jellyfinClientInstance
        jellyfinClientInstance = null
        jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val disconnectCredGen = jellyfinCredentialGen.incrementAndGet()
        jellyfinSessionGen.incrementAndGet()
        jellyfinAuthAttemptGen.incrementAndGet()
        cancelPendingJellyfinPlaybackPlan()
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        jellyfinBrowseJob?.cancel()
        jellyfinBrowseJob = null
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        platform.shutdownJellyfinImageLoader()
        if (host.pendingCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
            host.cancelCastCredentialWarning()
        }
        if (prevCastJf != null) {
            host.disconnectCast()
        }
        if (prevLocalJf != null) {
            playback.closeSinglePlayer()
        }
        val devName = jellyfinDeviceName()
        CoroutineScope(SupervisorJob() + ioDispatcher).launch {
            val prevCfg = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                configMutex.withLock {
                    val cur = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    if (jellyfinCredentialGen.get() == disconnectCredGen) {
                        runCatching { secretStore.clearJellyfinConfig() }
                        host.refreshActiveConfiguredSecrets()
                        cur
                    } else {
                        JellyfinConfig()
                    }
                }
            }
            jellyfinReportMutex.withLock {
                if (prevCfg.isConfigured) {
                    val logoutClient = clientToClear ?: clientFactory()
                    if (activeJfTarget != null && activeJfTarget.plan.playSessionId.isNotBlank() &&
                        activeJfTarget.plan.playSessionId !in stoppedJellyfinSessions
                    ) {
                        if (stoppedJellyfinSessions.size >= 32) {
                            stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                        }
                        stoppedJellyfinSessions.add(activeJfTarget.plan.playSessionId)
                        runCatching {
                            logoutClient.reportPlaybackStoppedAsync(
                                config = prevCfg,
                                plan = activeJfTarget.plan,
                                positionMs = activeJfPosMs,
                                isTranscoding = activeJfTarget.usingTranscode,
                                deviceName = devName,
                            )
                        }
                    }
                    runCatching { logoutClient.logoutAsync(prevCfg, devName) }
                    runCatching { logoutClient.clearCache() }
                } else {
                    runCatching { clientToClear?.clearCache() }
                }
            }
        }
        ui.update { cur ->
            val updated = cur.copy(jellyfin = JellyfinUiState(sessionRevision = cur.jellyfin.sessionRevision + 1))
            val nextSection = if (updated.activeSection == NavSection.VOD_LIBRARY && !updated.showOnDemandTab) {
                NavSection.TV_GUIDE
            } else {
                updated.activeSection
            }
            updated.copy(
                activeSection = nextSection,
                selectedOnDemandSourceKey = if (cur.selectedOnDemandSourceKey == "jellyfin") "" else cur.selectedOnDemandSourceKey,
            )
        }
        showToast(str(VmStringKey.JELLYFIN_DISCONNECTED_TOAST))
    }

    fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState): String =
        item.libraryViewName
            .ifBlank { st.jellyfin.selectedDetailItem?.takeIf { it.id == item.id || it.id == item.seriesId }?.libraryViewName.orEmpty() }
            .ifBlank { st.jellyfin.views.firstOrNull { it.id == st.jellyfin.selectedViewId }?.name.orEmpty() }
            .ifBlank { if (st.jellyfin.views.size == 1) st.jellyfin.views[0].name else "" }

    fun loadJellyfinHome(forceRefresh: Boolean = false) {
        val st = ui.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        if (!forceRefresh && st.jellyfin.isLoadingHome) return
        jellyfinBrowseJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = true, homeError = null, selectedViewId = null)) }
        jellyfinBrowseJob = scope.launch {
            val res = withContext(ioDispatcher) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    if (!cfg.isConfigured) throw IllegalStateException(str(VmStringKey.JELLYFIN_NOT_CONNECTED))
                    val curRules = ui.value.parent
                    if (jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                    if (forceRefresh) client.clearCache()
                    SyncRequests.run {
                        client.fetchHomeFeedAsync(
                            config = cfg,
                            deviceName = jellyfinDeviceName(),
                            allowedViewPredicate = { view ->
                                com.dialbird.app.data.config.ParentalGate.allowsVodCategory(view.name, curRules)
                            },
                            tagMultiViewHomeItems = curRules.restricted && curRules.groups.isNotEmpty(),
                        )
                    }
                }
            }
            val postHomeSt = ui.value
            val postRules = postHomeSt.parent
            if (jellyfinSessionGen.get() != sessionGen || !postHomeSt.jellyfin.isConfigured || (postRules.restricted && postRules.lockReplays)) return@launch
            res.onSuccess { feed ->
                jellyfinHomeStale = false
                val allowedViews = feed.views.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, postRules) }
                val suppressedByPostFilter = allowedViews.size < feed.views.size
                val allowHomeItem: (JellyfinItem) -> Boolean = { item ->
                    !suppressedByPostFilter && com.dialbird.app.data.config.ParentalGate.allowsVodCategory(item.libraryViewName, postRules)
                }
                ui.update { cur ->
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            isLoadingHome = false,
                            homeError = null,
                            views = allowedViews,
                            resumeItems = feed.resumeItems.filter(allowHomeItem),
                            nextUpItems = feed.nextUpItems.filter(allowHomeItem),
                            latestItems = feed.latestItems.filter(allowHomeItem),
                        ),
                    )
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                ui.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = false, homeError = err.message ?: str(VmStringKey.JELLYFIN_ERR_LOAD_FAILED)))
                }
            }
        }
    }

    fun selectJellyfinView(viewId: String?) {
        val st = ui.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        if (viewId == null) {
            ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        selectedViewId = null,
                        searchQuery = "",
                        browseItems = emptyList(),
                        browseTotalCount = 0,
                        browseNextStartIndex = 0,
                        browseHasMore = false,
                    ),
                )
            }
            if (st.jellyfin.views.isEmpty()) loadJellyfinHome(false)
            return
        }
        val targetView = st.jellyfin.views.firstOrNull { it.id == viewId }
        if (st.parent.restricted && st.parent.groups.isNotEmpty() &&
            (targetView == null || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(targetView.name, st.parent))
        ) {
            return
        }
        ui.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    selectedViewId = viewId,
                    isLoadingItems = true,
                    homeError = null,
                    browseItems = emptyList(),
                    browseNextStartIndex = 0,
                    browseHasMore = false,
                ),
            )
        }
        fetchJellyfinBrowseItemsInternal(viewId, startIndex = 0, searchTerm = ui.value.jellyfin.searchQuery, append = false)
    }

    fun updateJellyfinSearchQuery(query: String) {
        val st = ui.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(searchQuery = query)) }
        val clean = query.trim()
        if (clean.isEmpty() && st.jellyfin.selectedViewId == null) {
            ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        browseItems = emptyList(),
                        browseTotalCount = 0,
                        browseNextStartIndex = 0,
                        browseHasMore = false,
                        isLoadingItems = false,
                    ),
                )
            }
            return
        }
        val targetParentId = st.jellyfin.selectedViewId ?: "*"
        if (targetParentId == "*" && st.parent.restricted && st.parent.groups.isNotEmpty()) {
            val anyAllowed = st.jellyfin.views.any { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, st.parent) }
            if (!anyAllowed) {
                ui.update { cur ->
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            browseItems = emptyList(),
                            browseTotalCount = 0,
                            browseNextStartIndex = 0,
                            browseHasMore = false,
                            isLoadingItems = false,
                        ),
                    )
                }
                return
            }
        }
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = true)) }
        fetchJellyfinBrowseItemsInternal(targetParentId, startIndex = 0, searchTerm = clean, append = false)
    }

    fun loadMoreJellyfinBrowseItems() {
        val st = ui.value
        val jf = st.jellyfin
        if (!jf.isConfigured || (st.parent.restricted && st.parent.lockReplays) || jf.isLoadingItems || !jf.browseHasMore) return
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = true)) }
        fetchJellyfinBrowseItemsInternal(jf.selectedViewId ?: "*", startIndex = jf.browseNextStartIndex, searchTerm = jf.searchQuery, append = true)
    }

    fun retryActiveJellyfinView() {
        val st = ui.value
        if (!st.jellyfin.isConfigured || (st.parent.restricted && st.parent.lockReplays)) return
        val jf = st.jellyfin
        val cleanQuery = jf.searchQuery.trim()
        if (jf.selectedViewId != null || cleanQuery.isNotEmpty()) {
            val targetParentId = jf.selectedViewId ?: "*"
            ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        isLoadingItems = true,
                        homeError = null,
                    ),
                )
            }
            fetchJellyfinBrowseItemsInternal(
                parentId = targetParentId,
                startIndex = 0,
                searchTerm = cleanQuery,
                append = false,
            )
        } else {
            loadJellyfinHome(forceRefresh = true)
        }
    }

    private fun fetchJellyfinBrowseItemsInternal(parentId: String, startIndex: Int, searchTerm: String, append: Boolean) {
        val initialSt = ui.value
        val initialRules = initialSt.parent
        val knownViews = initialSt.jellyfin.views
        if (initialRules.restricted && initialRules.groups.isNotEmpty()) {
            if (parentId == "*") {
                val allowedViews = knownViews.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, initialRules) }
                if (searchTerm.isBlank() || allowedViews.isEmpty()) {
                    ui.update { cur ->
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                isLoadingItems = false,
                                browseItems = if (append) cur.jellyfin.browseItems else emptyList(),
                                browseHasMore = false,
                            ),
                        )
                    }
                    return
                }
            } else {
                val targetView = knownViews.firstOrNull { it.id == parentId }
                if (targetView == null || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(targetView.name, initialRules)) {
                    ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false, browseHasMore = false)) }
                    return
                }
            }
        }
        jellyfinBrowseJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        jellyfinBrowseJob = scope.launch {
            val res = withContext(ioDispatcher) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    val curRules = ui.value.parent
                    val curViews = ui.value.jellyfin.views
                    if (cfg.isConfigured && jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                    SyncRequests.run {
                        if (parentId == "*" && curRules.restricted && curRules.groups.isNotEmpty()) {
                            val allowedViews = curViews.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, curRules) }
                            when {
                                allowedViews.isEmpty() -> com.dialbird.app.jellyfin.JellyfinItemsPage(emptyList(), 0, 0)
                                allowedViews.size == 1 -> {
                                    val onlyView = allowedViews[0]
                                    val p = client.fetchLibraryItemsAsync(
                                        config = cfg,
                                        parentId = onlyView.id,
                                        startIndex = startIndex,
                                        limit = 60,
                                        searchTerm = searchTerm,
                                        deviceName = jellyfinDeviceName(),
                                    )
                                    p.copy(items = p.items.map { it.copy(libraryViewName = onlyView.name) })
                                }
                                append -> com.dialbird.app.jellyfin.JellyfinItemsPage(emptyList(), 0, 0)
                                else -> {
                                    val scopedViews = allowedViews.take(8)
                                    val perViewLimit = (60 / scopedViews.size).coerceIn(10, 40)
                                    val combined = scopedViews.flatMap { view ->
                                        runCatching {
                                            client.fetchLibraryItemsAsync(
                                                config = cfg,
                                                parentId = view.id,
                                                startIndex = 0,
                                                limit = perViewLimit,
                                                searchTerm = searchTerm,
                                                deviceName = jellyfinDeviceName(),
                                            ).items.map { it.copy(libraryViewName = view.name) }
                                        }.getOrDefault(emptyList())
                                    }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
                                    com.dialbird.app.jellyfin.JellyfinItemsPage(
                                        items = combined,
                                        totalRecordCount = combined.size,
                                        rawRowCount = combined.size,
                                    )
                                }
                            }
                        } else {
                            val resolvedViewName = if (parentId == "*") {
                                if (curViews.size == 1) curViews[0].name else ""
                            } else {
                                curViews.firstOrNull { it.id == parentId }?.name.orEmpty()
                            }
                            if (curRules.restricted && curRules.groups.isNotEmpty() &&
                                !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, curRules)
                            ) {
                                com.dialbird.app.jellyfin.JellyfinItemsPage(emptyList(), 0, 0)
                            } else {
                                val p = client.fetchLibraryItemsAsync(
                                    config = cfg,
                                    parentId = parentId,
                                    startIndex = startIndex,
                                    limit = 60,
                                    searchTerm = searchTerm,
                                    deviceName = jellyfinDeviceName(),
                                )
                                if (resolvedViewName.isNotEmpty()) {
                                    p.copy(items = p.items.map { it.copy(libraryViewName = resolvedViewName) })
                                } else {
                                    p
                                }
                            }
                        }
                    }
                }
            }
            val postBrowseSt = ui.value
            val postRules = postBrowseSt.parent
            if (jellyfinSessionGen.get() != sessionGen || !postBrowseSt.jellyfin.isConfigured || (postRules.restricted && postRules.lockReplays)) return@launch
            res.onSuccess { page ->
                val allowedItems = page.items.filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.libraryViewName, postRules) }
                ui.update { cur ->
                    val merged = if (append) (cur.jellyfin.browseItems + allowedItems).distinctBy { it.id } else allowedItems
                    val nextStart = startIndex + page.rawRowCount
                    val hasMore = page.rawRowCount > 0 && nextStart < page.totalRecordCount
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            browseItems = merged,
                            browseTotalCount = page.totalRecordCount,
                            browseNextStartIndex = nextStart,
                            browseHasMore = hasMore,
                            isLoadingItems = false,
                            homeError = null,
                        ),
                    )
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                ui.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false, homeError = err.message ?: str(VmStringKey.JELLYFIN_ERR_LOAD_FAILED)))
                }
            }
        }
    }

    fun openJellyfinDetail(item: JellyfinItem) {
        val st = ui.value
        val resolvedViewName = resolveJellyfinViewName(item, st)
        if (!st.jellyfin.isConfigured || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, st.parent)))) {
            return
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName) item else item.copy(libraryViewName = resolvedViewName)
        ui.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    selectedDetailItem = normalizedItem,
                    detailSeasons = emptyList(),
                    selectedSeasonId = null,
                    detailEpisodes = emptyList(),
                    isLoadingDetail = true,
                ),
            )
        }
        jellyfinDetailJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        jellyfinDetailJob = scope.launch {
            val res = withContext(ioDispatcher) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    val curRules = ui.value.parent
                    if (cfg.isConfigured && jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                        syncJellyfinArtworkAuth(cfg)
                    }
                    SyncRequests.run {
                        val rawFullItem = runCatching { client.fetchItemDetailAsync(cfg, item.id, jellyfinDeviceName()) }.getOrDefault(normalizedItem)
                        val fullItem = if (rawFullItem.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) {
                            rawFullItem.copy(libraryViewName = resolvedViewName)
                        } else {
                            rawFullItem
                        }
                        if (fullItem.type.equals("Series", ignoreCase = true)) {
                            val seasons = client.fetchSeasonsAsync(cfg, fullItem.id, jellyfinDeviceName())
                            val firstSeasonId = seasons.firstOrNull()?.id.orEmpty()
                            val episodes = client.fetchEpisodesAsync(cfg, fullItem.id, firstSeasonId, jellyfinDeviceName()).map { ep ->
                                if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                            }
                            Triple(fullItem, seasons, episodes)
                        } else {
                            Triple(fullItem, emptyList(), emptyList())
                        }
                    }
                }
            }
            val postDetailSt = ui.value
            val postRules = postDetailSt.parent
            if (jellyfinSessionGen.get() != sessionGen ||
                !postDetailSt.jellyfin.isConfigured ||
                (postRules.restricted && (postRules.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, postRules)))
            ) {
                return@launch
            }
            res.onSuccess { (fullItem, seasons, episodes) ->
                ui.update { cur ->
                    if (cur.jellyfin.selectedDetailItem?.id == item.id) {
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                selectedDetailItem = fullItem,
                                detailSeasons = seasons,
                                selectedSeasonId = seasons.firstOrNull()?.id,
                                detailEpisodes = episodes,
                                isLoadingDetail = false,
                            ),
                        )
                    } else cur
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingDetail = false)) }
            }
        }
    }

    fun selectJellyfinSeason(seasonId: String) {
        val st = ui.value
        val series = st.jellyfin.selectedDetailItem ?: return
        val resolvedViewName = resolveJellyfinViewName(series, st)
        if (!st.jellyfin.isConfigured || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, st.parent)))) {
            return
        }
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(selectedSeasonId = seasonId, isLoadingDetail = true)) }
        jellyfinDetailJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        jellyfinDetailJob = scope.launch {
            val eps = withContext(ioDispatcher) {
                runCatching {
                    val cfg = secretStore.getJellyfinConfig()
                    SyncRequests.run {
                        client.fetchEpisodesAsync(cfg, series.id, seasonId, jellyfinDeviceName()).map { ep ->
                            if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                        }
                    }
                }.getOrDefault(emptyList())
            }
            val postSeasonSt = ui.value
            val postRules = postSeasonSt.parent
            if (jellyfinSessionGen.get() != sessionGen ||
                !postSeasonSt.jellyfin.isConfigured ||
                (postRules.restricted && (postRules.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(resolvedViewName, postRules)))
            ) {
                return@launch
            }
            ui.update { cur ->
                if (cur.jellyfin.selectedSeasonId == seasonId) {
                    cur.copy(jellyfin = cur.jellyfin.copy(detailEpisodes = eps, isLoadingDetail = false))
                } else cur
            }
        }
    }

    fun dismissJellyfinDetail() {
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
        ui.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    selectedDetailItem = null,
                    detailSeasons = emptyList(),
                    selectedSeasonId = null,
                    detailEpisodes = emptyList(),
                    isLoadingDetail = false,
                ),
            )
        }
    }

    fun startJellyfinProgressHeartbeat(target: ActivePlaybackTarget.JellyfinItemTarget) {
        jellyfinProgressJob?.cancel()
        if (target.plan.playSessionId.isBlank()) {
            jellyfinProgressJob = null
            return
        }
        jellyfinProgressJob = scope.launch {
            while (isActive &&
                host.isHostForeground() &&
                !ui.value.cast.isConnected &&
                ui.value.singlePlayer.isSinglePlayerOpen &&
                playback.activeTarget is ActivePlaybackTarget.JellyfinItemTarget
            ) {
                delay(15_000L)
                if (!host.isHostForeground() || ui.value.cast.isConnected) break
                val curTarget = playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget ?: break
                if (curTarget.plan.playSessionId != target.plan.playSessionId) break
                val posMs = playback.slot0PositionMs()?.takeIf { it >= 0L } ?: 0L
                val isPaused = ui.value.singlePlayer.isPaused
                reportJellyfinProgressAsync(curTarget.plan, posMs, isPaused, curTarget.usingTranscode, stopped = false)
            }
        }
    }

    fun stopActiveJellyfinSessionIfNeeded(
        target: ActivePlaybackTarget? = playback.activeTarget,
        posMs: Long? = null,
        isPaused: Boolean = true,
    ) {
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        val jfTarget = target as? ActivePlaybackTarget.JellyfinItemTarget ?: return
        if (jfTarget.plan.playSessionId.isBlank()) return
        val reportPosMs = posMs
            ?: (if (jfTarget === host.activeCastTarget || ui.value.cast.isConnected) {
                host.castPositionMs().takeIf { it > 0L }
            } else null)
            ?: playback.slot0PositionMs()?.takeIf { it >= 0L }
            ?: 0L
        reportJellyfinProgressAsync(
            plan = jfTarget.plan,
            positionMs = reportPosMs,
            isPaused = isPaused,
            isTranscoding = jfTarget.usingTranscode,
            stopped = true,
        )
    }

    fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
    ) {
        if (plan.playSessionId.isBlank()) return
        val client = jellyfinClientInstance ?: return
        val sessionGen = jellyfinSessionGen.get()
        val devName = jellyfinDeviceName()
        scope.launch(ioDispatcher) {
            jellyfinReportMutex.withLock {
                val cfg = secretStore.getJellyfinConfig()
                if (!cfg.isConfigured || jellyfinSessionGen.get() != sessionGen) return@withLock
                if (plan.playSessionId in stoppedJellyfinSessions) return@withLock
                if (stopped) {
                    if (stoppedJellyfinSessions.size >= 32) {
                        stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                    }
                    stoppedJellyfinSessions.add(plan.playSessionId)
                    client.reportPlaybackStoppedAsync(cfg, plan, positionMs, isTranscoding, devName)
                    jellyfinHomeStale = true
                } else {
                    client.reportPlaybackProgressAsync(cfg, plan, positionMs, isPaused, isTranscoding, devName)
                }
            }
        }
    }

    /**
     * The Jellyfin part of MainViewModel.onCleared, at the same position. [scope] is already
     * cancelled here, so the stopped report runs on a DETACHED scope, exactly as before.
     * [slot0PositionMs] is the raw slot-0 player position (null when there is no player).
     */
    fun onCleared(isCasting: Boolean, activeTarget: ActivePlaybackTarget?, slot0PositionMs: Long?) {
        val activeJfTarget = (activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
            ?.takeIf { !isCasting }
        val activeJfPosMs = slot0PositionMs?.takeIf { it >= 0L }
            ?: jellyfinBackgroundResumePosMs.takeIf { it > 0L }
            ?: 0L
        val existingJfClient = jellyfinClientInstance
        val devName = jellyfinDeviceName()
        jellyfinClientInstance = null
        jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        jellyfinSessionGen.incrementAndGet()
        jellyfinAuthAttemptGen.incrementAndGet()
        jellyfinQuickConnectJob?.cancel()
        jellyfinPasswordAuthJob?.cancel()
        cancelPendingJellyfinPlaybackPlan()
        if (activeJfTarget != null && existingJfClient != null) {
            CoroutineScope(SupervisorJob() + ioDispatcher).launch {
                jellyfinReportMutex.withLock {
                    if (activeJfTarget.plan.playSessionId.isBlank() ||
                        activeJfTarget.plan.playSessionId !in stoppedJellyfinSessions
                    ) {
                        if (activeJfTarget.plan.playSessionId.isNotBlank()) {
                            if (stoppedJellyfinSessions.size >= 32) {
                                stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                            }
                            stoppedJellyfinSessions.add(activeJfTarget.plan.playSessionId)
                        }
                        val cfg = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                        if (cfg.isConfigured) {
                            runCatching {
                                existingJfClient.reportPlaybackStoppedAsync(
                                    config = cfg,
                                    plan = activeJfTarget.plan,
                                    positionMs = activeJfPosMs,
                                    isTranscoding = activeJfTarget.usingTranscode,
                                    deviceName = devName,
                                )
                            }
                        }
                    }
                }
                runCatching { existingJfClient.clearCache() }
            }
        } else {
            existingJfClient?.clearCache()
        }
    }
}
