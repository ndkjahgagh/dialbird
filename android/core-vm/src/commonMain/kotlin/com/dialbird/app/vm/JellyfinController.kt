package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.JellyfinTrickplayInfo
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.JellyfinPlatform
import com.dialbird.app.vm.core.JellyfinSecretStore
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.vmIoDispatcher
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    private val prefs: PreferencesStore? = null,
) : DomainController(parent) {
    private val clientLock = SynchronizedObject()
    @Volatile var jellyfinHomeStale: Boolean = false
    private var jellyfinQuickConnectJob: Job? = null
    private var jellyfinPasswordAuthJob: Job? = null
    private var jellyfinBrowseJob: Job? = null
    private var jellyfinDetailJob: Job? = null
    @Volatile private var quickConnectSecret: String = ""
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
    private val homeLoadGen = VmAtomicLong(0L)
    private val browseLoadGen = VmAtomicLong(0L)
    private val detailLoadGen = VmAtomicLong(0L)
    private var jellyfinProgressJob: Job? = null
    private var jellyfinSegmentsJob: Job? = null
    val jellyfinReportMutex = Mutex()
    private val stoppedJellyfinSessions = LinkedHashSet<String>()
    var jellyfinBackgroundResumePosMs: Long = PlaybackConstants.TIME_UNSET
    @Volatile private var jellyfinClientInstance: JellyfinClient? = null

    private val autoSkippedSegmentIds = LinkedHashSet<String>()
    private val segmentSkipLock = SynchronizedObject()

    private data class PendingStopSnapshot(
        val client: JellyfinClient,
        val plan: JellyfinPlaybackPlan,
        val positionMs: Long,
        val isTranscoding: Boolean,
        val deviceName: String,
        val playMethod: JellyfinPlayMethod,
    )

    init {
        hydrateSkipSegmentMode()
    }

    /** The current client, or null when none has been created since the last disconnect/restore. */
    val client: JellyfinClient? get() = jellyfinClientInstance

    val activeMediaSegments: List<JellyfinMediaSegment>
        get() = ui.value.singlePlayer.activeMediaSegments

    fun activeSkipSegment(positionMs: Long): JellyfinMediaSegment? {
        if (positionMs < 0L) return null
        val segments = ui.value.singlePlayer.activeMediaSegments
        if (segments.isEmpty()) return null
        return segments.firstOrNull { seg ->
            seg.type.isSkippable && positionMs >= seg.startMs && positionMs < seg.endMs
        }
    }

    fun hydrateSkipSegmentMode() {
        val raw = prefs?.getString(PREF_JELLYFIN_SKIP_MODE, null)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val parsed = JellyfinSkipSegmentMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: return
        if (ui.value.jellyfinSkipMode != parsed) {
            ui.update { it.copy(jellyfinSkipMode = parsed) }
        }
    }

    fun setSkipSegmentMode(mode: JellyfinSkipSegmentMode) {
        ui.update { it.copy(jellyfinSkipMode = mode) }
        prefs?.edit { putString(PREF_JELLYFIN_SKIP_MODE, mode.name) }
    }

    /**
     * Builds a [JellyfinTrickplayTileSpec] (sheet URL, row/col coordinates, auth header) for
     * [positionMs] against a Jellyfin 10.9+ Trickplay sprite sheet.
     */
    private fun buildTrickplayTileSpec(
        trickplay: JellyfinTrickplayInfo,
        positionMs: Long,
        serverUrl: String,
        authHeaderValue: String,
        allowPrivateLan: Boolean,
    ): JellyfinTrickplayTileSpec? {
        val cleanBase = serverUrl.trim().trimEnd('/')
        if (cleanBase.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(cleanBase)) return null
        if (!allowPrivateLan && !StreamUrlResolver.isPublicNonLanHttpUrl(cleanBase)) return null
        if (trickplay.itemId.isBlank() || trickplay.width <= 0 || trickplay.height <= 0) return null

        val cols = trickplay.tileWidth.coerceAtLeast(1)
        val rows = trickplay.tileHeight.coerceAtLeast(1)
        val perSheet = cols * rows
        val interval = trickplay.intervalMs.coerceAtLeast(1000L)
        val maxThumbIdx = (trickplay.thumbnailCount - 1).coerceAtLeast(0)
        val rawThumbIdx = (positionMs.coerceAtLeast(0L) / interval).toInt()
        val thumbIdx = if (trickplay.thumbnailCount > 0) rawThumbIdx.coerceIn(0, maxThumbIdx) else rawThumbIdx
        val tileIndex = thumbIdx / perSheet
        val indexInTile = thumbIdx % perSheet
        val row = indexInTile / cols
        val column = indexInTile % cols
        val mediaSrcQuery = trickplay.mediaSourceId.trim().takeIf { it.isNotEmpty() }
            ?.let { "?mediaSourceId=${urlEncodeFormUtf8(it)}" }
            .orEmpty()
        val imageUrl = "$cleanBase/Videos/${urlEncodeFormUtf8(trickplay.itemId)}/Trickplay/${trickplay.width}/$tileIndex.jpg$mediaSrcQuery"
        return JellyfinTrickplayTileSpec(
            imageUrl = imageUrl,
            authHeaderValue = authHeaderValue,
            allowPrivateLan = allowPrivateLan,
            tileIndex = tileIndex,
            row = row,
            column = column,
            tileWidthPx = trickplay.width,
            tileHeightPx = trickplay.height,
            gridColumns = cols,
            gridRows = rows,
            offsetInTileMs = positionMs.coerceAtLeast(0L) % interval,
        )
    }

    /** Convenience helper using the active Jellyfin playback target & stored server URL. */
    fun buildActiveTrickplayTileSpec(positionMs: Long): JellyfinTrickplayTileSpec? {
        val trickplay = ui.value.singlePlayer.jellyfinTrickplay ?: return null
        val jfTarget = playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val serverUrl = ui.value.jellyfin.serverUrl
        val authHeader = jfTarget?.plan?.authHeaderValue.orEmpty()
        val allowLan = jfTarget?.plan?.allowPrivateLan ?: StreamUrlResolver.isPrivateLanHostString(
            serverUrl.toParsedHttpUrlOrNull()?.host.orEmpty(),
        )
        return buildTrickplayTileSpec(
            trickplay = trickplay,
            positionMs = positionMs,
            serverUrl = serverUrl,
            authHeaderValue = authHeader,
            allowPrivateLan = allowLan,
        )
    }

    /** Evaluates auto-skip at a single discrete playback position callback (no polling loop). */
    fun evaluateAutoSkipAtPosition(
        positionMs: Long,
        seekTo: (Long) -> Unit,
    ): JellyfinMediaSegment? {
        if (ui.value.jellyfinSkipMode != JellyfinSkipSegmentMode.AUTO_SKIP) return null
        val seg = activeSkipSegment(positionMs) ?: return null
        val alreadySkipped = synchronized(segmentSkipLock) {
            !autoSkippedSegmentIds.add(seg.id)
        }
        if (alreadySkipped) return null
        seekTo(seg.endMs)
        return seg
    }

    private fun allowsViewOrItem(
        viewName: String,
        state: MainUiState = ui.value,
        contentRating: String? = ParentalGate.CATEGORY_ONLY_RATING,
    ): Boolean {
        val effectiveRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        return ParentalGate.allowsVodCategory(viewName, effectiveRules, contentRating = contentRating) &&
            ProfileController.allowsVodCategory(viewName, state.activeProfile)
    }

    private fun scrubErrorMessage(raw: String?, fallbackKey: VmStringKey): String {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return str(fallbackKey)
        return PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(clean)
            .take(240)
            .ifBlank { str(fallbackKey) }
    }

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
        quickConnectSecret = ""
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
        quickConnectSecret = ""
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        jellyfinBrowseJob?.cancel()
        jellyfinDetailJob?.cancel()
        cancelPendingJellyfinPlaybackPlan()
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        clearMediaSegments()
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
        val effectiveMethod = JellyfinClient.resolveEffectivePlayMethod(prevJfTarget.plan, prevJfTarget.usingTranscode)
        scope.launch(ioDispatcher) {
            jellyfinReportMutex.withLock {
                if (prevJfTarget.plan.playSessionId !in stoppedJellyfinSessions) {
                    if (stoppedJellyfinSessions.size >= 32) {
                        stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                    }
                    stoppedJellyfinSessions.add(prevJfTarget.plan.playSessionId)
                    runSuspendCatching {
                        oldJfClient.reportPlaybackStoppedAsync(
                            config = previousJellyfinForStop,
                            plan = prevJfTarget.plan,
                            positionMs = prevJfPosMs,
                            isTranscoding = prevJfTarget.usingTranscode,
                            deviceName = devName,
                            playMethod = effectiveMethod,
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
            userId = cfg.userId,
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
        quickConnectSecret = ""
        val attemptGen = jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = jellyfinCredentialGen.get()
        ui.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    authBusy = true,
                    authError = null,
                    quickConnectCode = "",
                    quickConnectPolling = false,
                ),
            )
        }
        jellyfinQuickConnectJob = scope.launch {
            val normalizedUrl = runCatching { JellyfinClient.normalizeServerUrl(rawServerUrl) }.getOrElse { err ->
                ui.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_INVALID_URL)))
                }
                return@launch
            }
            val existingDeviceId = withContext(ioDispatcher) { runCatching { secretStore.getJellyfinConfig().deviceId }.getOrDefault("") }
                .ifBlank { JellyfinClient.generateDeviceId() }
            val devName = jellyfinDeviceName()
            val client = getOrCreateJellyfinClient()
            val initResult = withContext(ioDispatcher) {
                runSuspendCatching {
                    val (info, canonicalUrl) = client.probeServerCanonicalAsync(normalizedUrl)
                    val enabled = client.isQuickConnectEnabledAsync(canonicalUrl)
                    if (!enabled) throw IllegalStateException(str(VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_DISABLED))
                    val qc = client.initiateQuickConnectAsync(canonicalUrl, existingDeviceId, devName)
                    Triple(info, canonicalUrl, qc)
                }
            }
            val (serverInfo, canonicalUrl, qcState) = initResult.getOrElse { err ->
                if (err is CancellationException) throw err
                ui.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_CONNECT_FAILED)))
                }
                return@launch
            }
            quickConnectSecret = qcState.secret
            ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        serverUrl = canonicalUrl,
                        serverName = serverInfo.serverName,
                        quickConnectCode = qcState.code,
                        quickConnectPolling = true,
                        authBusy = false,
                        authError = null,
                    ),
                )
            }
            val deadlineMs = platform.elapsedRealtime() + 180_000L
            while (isActive && platform.elapsedRealtime() < deadlineMs) {
                delay(3_000L)
                val secret = quickConnectSecret.ifBlank { qcState.secret }
                val poll = withContext(ioDispatcher) {
                    runSuspendCatching { client.pollQuickConnectAsync(canonicalUrl, secret, existingDeviceId, devName) }
                }.getOrNull() ?: continue
                if (poll.authenticated) {
                    val authRes = withContext(ioDispatcher) {
                        runSuspendCatching { client.authenticateWithQuickConnectAsync(canonicalUrl, secret, existingDeviceId, devName) }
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
                            quickConnectSecret = ""
                            showToast(str(VmStringKey.JELLYFIN_CONNECTED_TOAST, serverInfo.serverName.ifBlank { auth.user.name }))
                        } catch (c: CancellationException) {
                            throw c
                        } catch (err: Exception) {
                            quickConnectSecret = ""
                            ui.update { cur ->
                                cur.copy(jellyfin = cur.jellyfin.copy(quickConnectPolling = false, authError = scrubErrorMessage(err.message, VmStringKey.ERR_SOURCE_SAVE_FAILED)))
                            }
                        }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        quickConnectSecret = ""
                        ui.update { cur ->
                            cur.copy(jellyfin = cur.jellyfin.copy(quickConnectPolling = false, authError = scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_AUTH_FAILED)))
                        }
                    }
                    return@launch
                }
            }
            if (!isActive || jellyfinAuthAttemptGen.get() != attemptGen) return@launch
            quickConnectSecret = ""
            ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        quickConnectPolling = false,
                        quickConnectCode = "",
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
        quickConnectSecret = ""
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        ui.update { cur ->
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    quickConnectCode = "",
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
        quickConnectSecret = ""
        jellyfinPasswordAuthJob?.cancel()
        val attemptGen = jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = jellyfinCredentialGen.get()
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(authBusy = true, authError = null)) }
        jellyfinPasswordAuthJob = scope.launch {
            val res = runSuspendCatching {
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
                if (err is CancellationException) throw err
                ui.update { cur ->
                    cur.copy(jellyfin = cur.jellyfin.copy(authBusy = false, authError = scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_AUTH_FAILED)))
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
                check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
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
        platform.clearJellyfinArtworkAuth()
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
        if (ui.value.isMutationRestricted) return
        val preset = JellyfinQualityPreset.fromBitrateBps(bitrateBps)
        persistAndApplyBitrateBps(preset.maxBitrateBps, usePresetClamp = true)
    }

    private fun persistAndApplyBitrateBps(bitrateBps: Int, usePresetClamp: Boolean) {
        val normalizedBps = if (usePresetClamp) {
            JellyfinQualityPreset.fromBitrateBps(bitrateBps).maxBitrateBps
        } else {
            bitrateBps.coerceAtLeast(0)
        }
        scope.launch {
            val updated = try {
                withContext(ioDispatcher) {
                    configMutex.withLock {
                        val cur = secretStore.getJellyfinConfig()
                        val next = cur.copy(maxStreamingBitrateBps = normalizedBps)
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
                    forceTranscode = normalizedBps > 0,
                    overrideStartPositionMs = rawPosMs?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET,
                )
            }
        }
    }

    fun cancelPendingJellyfinPlaybackPlan() {
        jellyfinPlaybackPlanGen.incrementAndGet()
        jellyfinPlaybackPlanJob?.cancel()
        jellyfinPlaybackPlanJob = null
        clearMediaSegments()
    }

    fun loadMediaSegmentsForPlayback(itemId: String) {
        jellyfinSegmentsJob?.cancel()
        jellyfinSegmentsJob = null
        ui.update { cur ->
            if (cur.singlePlayer.activeMediaSegments.isEmpty()) cur
            else cur.copy(singlePlayer = cur.singlePlayer.copy(activeMediaSegments = emptyList()))
        }
        val cleanId = itemId.trim()
        if (cleanId.isEmpty() || !ui.value.jellyfin.isConfigured) return
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        jellyfinSegmentsJob = scope.launch {
            val segments = withContext(ioDispatcher) {
                val cfg = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                if (!cfg.isConfigured || jellyfinSessionGen.get() != sessionGen) {
                    emptyList()
                } else {
                    runSuspendCatching {
                        SyncRequests.run {
                            client.fetchMediaSegments(cfg, cleanId, jellyfinDeviceName())
                        }
                    }.getOrDefault(emptyList())
                }
            }
            withContext(mainImmediate) {
                val st = ui.value
                if (jellyfinSessionGen.get() != sessionGen) return@withContext
                if (st.singlePlayer.isSinglePlayerOpen &&
                    st.singlePlayer.isJellyfinPlayback &&
                    st.singlePlayer.activeChannelId == cleanId
                ) {
                    ui.update { cur ->
                        cur.copy(singlePlayer = cur.singlePlayer.copy(activeMediaSegments = segments))
                    }
                }
            }
        }
    }

    fun clearMediaSegments() {
        jellyfinSegmentsJob?.cancel()
        jellyfinSegmentsJob = null
        synchronized(segmentSkipLock) {
            autoSkippedSegmentIds.clear()
        }
        ui.update { cur ->
            if (cur.singlePlayer.activeMediaSegments.isEmpty() &&
                cur.singlePlayer.jellyfinChapters.isEmpty() &&
                cur.singlePlayer.jellyfinTrickplay == null
            ) {
                cur
            } else {
                cur.copy(
                    singlePlayer = cur.singlePlayer.copy(
                        activeMediaSegments = emptyList(),
                        jellyfinChapters = emptyList(),
                        jellyfinTrickplay = null,
                    ),
                )
            }
        }
    }

    fun disconnectJellyfin() {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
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
        val disconnectCredGen = jellyfinCredentialGen.get()
        val devName = jellyfinDeviceName()
        scope.launch(ioDispatcher) {
            val clearOutcome = withContext(NonCancellable) {
                configMutex.withLock {
                    if (jellyfinCredentialGen.get() != disconnectCredGen) {
                        return@withLock Result.success(null)
                    }
                    val cur = runCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    runCatching { secretStore.clearJellyfinConfig() }
                        .map { cur }
                        .also { res ->
                            if (res.isSuccess) {
                                jellyfinCredentialGen.incrementAndGet()
                                jellyfinSessionGen.incrementAndGet()
                                jellyfinAuthAttemptGen.incrementAndGet()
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

            val clientToClear = withContext(NonCancellable + mainImmediate) {
                val existingClient = jellyfinClientInstance
                jellyfinClientInstance = null
                jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                cancelPendingJellyfinPlaybackPlan()
                jellyfinQuickConnectJob?.cancel()
                jellyfinQuickConnectJob = null
                quickConnectSecret = ""
                jellyfinPasswordAuthJob?.cancel()
                jellyfinPasswordAuthJob = null
                jellyfinBrowseJob?.cancel()
                jellyfinBrowseJob = null
                jellyfinDetailJob?.cancel()
                jellyfinDetailJob = null
                jellyfinProgressJob?.cancel()
                jellyfinProgressJob = null
                platform.shutdownJellyfinImageLoader()
                platform.clearJellyfinArtworkAuth()
                if (host.pendingCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                    host.cancelCastCredentialWarning()
                }
                if (prevCastJf != null) {
                    host.disconnectCast()
                }
                if (prevLocalJf != null) {
                    playback.closeSinglePlayer()
                }
                ui.update { cur ->
                    val updated = cur.copy(jellyfin = JellyfinUiState(sessionRevision = cur.jellyfin.sessionRevision + 1))
                    val nextSection = if (updated.activeSection == NavSection.VOD_LIBRARY && !updated.showOnDemandTab) {
                        if (updated.enabledModules.iptvLive) NavSection.TV_GUIDE else NavSection.HOME
                    } else {
                        updated.activeSection
                    }
                    updated.copy(
                        activeSection = nextSection,
                        selectedOnDemandSourceKey = if (cur.selectedOnDemandSourceKey == "jellyfin") "" else cur.selectedOnDemandSourceKey,
                    )
                }
                showToast(str(VmStringKey.JELLYFIN_DISCONNECTED_TOAST))
                existingClient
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
                        runSuspendCatching {
                            logoutClient.reportPlaybackStoppedAsync(
                                config = prevCfg,
                                plan = activeJfTarget.plan,
                                positionMs = activeJfPosMs,
                                isTranscoding = activeJfTarget.usingTranscode,
                                deviceName = devName,
                            )
                        }
                    }
                    runSuspendCatching { logoutClient.logoutAsync(prevCfg, devName) }
                    runCatching { logoutClient.clearCache() }
                } else {
                    runCatching { clientToClear?.clearCache() }
                }
            }
        }
    }

    /**
     * Immediately halts all active Jellyfin jobs and clears transient UI state & artwork auth
     * when the Jellyfin module is disabled, while preserving saved credentials in [secretStore].
     */
    fun shutdownForModuleDisabled() {
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        quickConnectSecret = ""
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        jellyfinBrowseJob?.cancel()
        jellyfinBrowseJob = null
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        cancelPendingJellyfinPlaybackPlan()
        jellyfinAuthAttemptGen.incrementAndGet()
        jellyfinSessionGen.incrementAndGet()
        jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        jellyfinHomeStale = false
        platform.shutdownJellyfinImageLoader()
        platform.clearJellyfinArtworkAuth()
        platform.clearJellyfinArtworkAuth()
        jellyfinClientInstance?.clearCache()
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

    fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState): String =
        item.libraryViewName
            .ifBlank { st.jellyfin.selectedDetailItem?.takeIf { it.id == item.id || it.id == item.seriesId }?.libraryViewName.orEmpty() }
            .ifBlank { st.jellyfin.views.firstOrNull { it.id == st.jellyfin.selectedViewId }?.name.orEmpty() }
            .ifBlank { if (st.jellyfin.views.size == 1) st.jellyfin.views[0].name else "" }

    private fun clearLoadingHomeIfCurrent(loadGen: Long) {
        if (homeLoadGen.get() == loadGen) {
            ui.update { cur ->
                if (cur.jellyfin.isLoadingHome) {
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = false))
                } else {
                    cur
                }
            }
        }
    }

    fun loadJellyfinHome(forceRefresh: Boolean = false) {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
        if (!forceRefresh && st.jellyfin.isLoadingHome) return
        val loadGen = homeLoadGen.incrementAndGet()
        jellyfinBrowseJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = true, homeError = null, selectedViewId = null)) }
        val job = scope.launch {
            try {
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        val cfg = secretStore.getJellyfinConfig()
                        if (!cfg.isConfigured) throw IllegalStateException(str(VmStringKey.JELLYFIN_NOT_CONNECTED))
                        val curSt = ui.value
                        val curRules = ParentalGate.effectiveRules(curSt.parent, curSt.activeProfile)
                        val curProfile = curSt.activeProfile
                        if (jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                            syncJellyfinArtworkAuth(cfg)
                        }
                        if (forceRefresh) client.clearCache()
                        SyncRequests.run {
                            client.fetchHomeFeedAsync(
                                config = cfg,
                                deviceName = jellyfinDeviceName(),
                                allowedViewPredicate = { view ->
                                    ParentalGate.allowsVodCategory(view.name, curRules) &&
                                        ProfileController.allowsVodCategory(view.name, curProfile)
                                },
                                tagMultiViewHomeItems = (curRules.restricted && curRules.groups.isNotEmpty()) ||
                                    !curProfile.allowedGroupsJson.isNullOrBlank(),
                            )
                        }
                    }
                }
                coroutineContext.ensureActive()
                val postHomeSt = ui.value
                val postRules = ParentalGate.effectiveRules(postHomeSt.parent, postHomeSt.activeProfile)
                if (homeLoadGen.get() != loadGen ||
                    jellyfinSessionGen.get() != sessionGen ||
                    !postHomeSt.jellyfin.isConfigured ||
                    (postRules.restricted && postRules.lockReplays)
                ) {
                    return@launch
                }
                res.onSuccess { feed ->
                    jellyfinHomeStale = false
                    val allowedViews = feed.views.filter { allowsViewOrItem(it.name, postHomeSt) }
                    val suppressedByPostFilter = allowedViews.size < feed.views.size
                    val allowHomeItem: (JellyfinItem) -> Boolean = { item ->
                        !suppressedByPostFilter && allowsViewOrItem(item.libraryViewName, postHomeSt, item.officialRating)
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
                    if (err is CancellationException) throw err
                    ui.update { cur ->
                        cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = false, homeError = scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_LOAD_FAILED)))
                    }
                }
            } finally {
                clearLoadingHomeIfCurrent(loadGen)
            }
        }
        job.invokeOnCompletion { clearLoadingHomeIfCurrent(loadGen) }
        jellyfinBrowseJob = job
    }

    fun selectJellyfinView(viewId: String?) {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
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
        val hasGroupGate = (effRules.restricted && effRules.groups.isNotEmpty()) ||
            !st.activeProfile.allowedGroupsJson.isNullOrBlank()
        if (hasGroupGate && (targetView == null || !allowsViewOrItem(targetView.name, st))) {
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
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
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
        if (targetParentId == "*" && effRules.restricted && effRules.groups.isNotEmpty()) {
            val anyAllowed = st.jellyfin.views.any { ParentalGate.allowsVodCategory(it.name, effRules) }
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
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!jf.isConfigured || (effRules.restricted && effRules.lockReplays) || jf.isLoadingItems || !jf.browseHasMore) return
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = true)) }
        fetchJellyfinBrowseItemsInternal(jf.selectedViewId ?: "*", startIndex = jf.browseNextStartIndex, searchTerm = jf.searchQuery, append = true)
    }

    fun retryActiveJellyfinView() {
        val st = ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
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

    private fun clearLoadingItemsIfCurrent(loadGen: Long) {
        if (browseLoadGen.get() == loadGen) {
            ui.update { cur ->
                if (cur.jellyfin.isLoadingItems) {
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false))
                } else {
                    cur
                }
            }
        }
    }

    private fun clearLoadingDetailIfCurrent(loadGen: Long) {
        if (detailLoadGen.get() == loadGen) {
            ui.update { cur ->
                if (cur.jellyfin.isLoadingDetail) {
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingDetail = false))
                } else {
                    cur
                }
            }
        }
    }

    private fun fetchJellyfinBrowseItemsInternal(parentId: String, startIndex: Int, searchTerm: String, append: Boolean) {
        val initialSt = ui.value
        val initialRules = ParentalGate.effectiveRules(initialSt.parent, initialSt.activeProfile)
        val knownViews = initialSt.jellyfin.views
        val initialGroupGate = (initialRules.restricted && initialRules.groups.isNotEmpty()) ||
            !initialSt.activeProfile.allowedGroupsJson.isNullOrBlank()
        if (initialGroupGate) {
            if (parentId == "*") {
                val allowedViews = knownViews.filter { allowsViewOrItem(it.name, initialSt) }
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
                if (targetView == null || !allowsViewOrItem(targetView.name, initialSt)) {
                    ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false, browseHasMore = false)) }
                    return
                }
            }
        }
        val loadGen = browseLoadGen.incrementAndGet()
        jellyfinBrowseJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        val job = scope.launch {
            try {
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        val cfg = secretStore.getJellyfinConfig()
                        val curSt = ui.value
                        val curRules = ParentalGate.effectiveRules(curSt.parent, curSt.activeProfile)
                        val curViews = curSt.jellyfin.views
                        val hasGroupGate = (curRules.restricted && curRules.groups.isNotEmpty()) ||
                            !curSt.activeProfile.allowedGroupsJson.isNullOrBlank()
                        if (cfg.isConfigured && jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                            syncJellyfinArtworkAuth(cfg)
                        }
                        SyncRequests.run {
                            if (parentId == "*" && hasGroupGate) {
                                val allowedViews = curViews.filter { allowsViewOrItem(it.name, curSt) }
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
                                            runSuspendCatching {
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
                                if (hasGroupGate && !allowsViewOrItem(resolvedViewName, curSt)) {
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
                val postRules = ParentalGate.effectiveRules(postBrowseSt.parent, postBrowseSt.activeProfile)
                if (browseLoadGen.get() != loadGen ||
                    jellyfinSessionGen.get() != sessionGen ||
                    !postBrowseSt.jellyfin.isConfigured ||
                    (postRules.restricted && postRules.lockReplays)
                ) {
                    return@launch
                }
                res.onSuccess { page ->
                    val allowedItems = page.items.filter { allowsViewOrItem(it.libraryViewName, postBrowseSt, it.officialRating) }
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
                    if (err is CancellationException) throw err
                    ui.update { cur ->
                        cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false, homeError = scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_LOAD_FAILED)))
                    }
                }
            } finally {
                clearLoadingItemsIfCurrent(loadGen)
            }
        }
        job.invokeOnCompletion { clearLoadingItemsIfCurrent(loadGen) }
        jellyfinBrowseJob = job
    }

    private fun findResidentSeriesRating(item: JellyfinItem, state: MainUiState): String {
        val seriesId = item.seriesId.trim()
        if (seriesId.isEmpty()) return ""
        val candidates = sequenceOf(state.jellyfin.selectedDetailItem).filterNotNull() +
            state.jellyfin.browseItems.asSequence() +
            state.jellyfin.resumeItems.asSequence() +
            state.jellyfin.nextUpItems.asSequence() +
            state.jellyfin.latestItems.asSequence()
        return candidates.firstOrNull { it.id == seriesId && it.officialRating.isNotBlank() }?.officialRating.orEmpty()
    }

    fun openJellyfinDetail(item: JellyfinItem) {
        val st = ui.value
        val resolvedViewName = resolveJellyfinViewName(item, st)
        val inheritedRating = ParentalGate.effectiveItemRating(item.officialRating, findResidentSeriesRating(item, st))
        if (!st.jellyfin.isConfigured || !allowsViewOrItem(resolvedViewName, st, inheritedRating)) {
            return
        }
        val normalizedItem = if (item.libraryViewName == resolvedViewName && item.officialRating == inheritedRating) {
            item
        } else {
            item.copy(
                libraryViewName = resolvedViewName,
                officialRating = if (item.officialRating.isBlank()) inheritedRating else item.officialRating,
            )
        }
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
        val loadGen = detailLoadGen.incrementAndGet()
        jellyfinDetailJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        val job = scope.launch {
            try {
                val res = withContext(ioDispatcher) {
                    runSuspendCatching {
                        val cfg = secretStore.getJellyfinConfig()
                        val curSt = ui.value
                        val curRules = ParentalGate.effectiveRules(curSt.parent, curSt.activeProfile)
                        if (cfg.isConfigured && jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                            syncJellyfinArtworkAuth(cfg)
                        }
                        SyncRequests.run {
                            val rawFullItem = runSuspendCatching { client.fetchItemDetailAsync(cfg, item.id, jellyfinDeviceName()) }.getOrDefault(normalizedItem)
                            val effFullRating = ParentalGate.effectiveItemRating(rawFullItem.officialRating, normalizedItem.officialRating)
                            val effFullView = rawFullItem.libraryViewName.ifBlank { resolvedViewName }
                            val fullItem = if (rawFullItem.libraryViewName == effFullView && rawFullItem.officialRating == effFullRating) {
                                rawFullItem
                            } else {
                                rawFullItem.copy(libraryViewName = effFullView, officialRating = effFullRating)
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
                if (detailLoadGen.get() != loadGen ||
                    jellyfinSessionGen.get() != sessionGen ||
                    !postDetailSt.jellyfin.isConfigured ||
                    !allowsViewOrItem(resolvedViewName, postDetailSt)
                ) {
                    return@launch
                }
                res.onSuccess { (fullItem, seasons, episodes) ->
                    val fullViewName = fullItem.libraryViewName.ifBlank { resolvedViewName }
                    val itemAllowed = allowsViewOrItem(fullViewName, postDetailSt, fullItem.officialRating)
                    ui.update { cur ->
                        if (cur.jellyfin.selectedDetailItem?.id != item.id) {
                            cur
                        } else if (!itemAllowed) {
                            cur.copy(
                                jellyfin = cur.jellyfin.copy(
                                    selectedDetailItem = null,
                                    detailSeasons = emptyList(),
                                    selectedSeasonId = null,
                                    detailEpisodes = emptyList(),
                                    isLoadingDetail = false,
                                ),
                            )
                        } else {
                            cur.copy(
                                jellyfin = cur.jellyfin.copy(
                                    selectedDetailItem = fullItem,
                                    detailSeasons = seasons.map { season ->
                                        val effSeasonView = season.libraryViewName.ifBlank { fullViewName }
                                        val effSeasonRating = ParentalGate.effectiveItemRating(season.officialRating, fullItem.officialRating)
                                        if (season.libraryViewName == effSeasonView && season.officialRating == effSeasonRating) {
                                            season
                                        } else {
                                            season.copy(libraryViewName = effSeasonView, officialRating = effSeasonRating)
                                        }
                                    },
                                    selectedSeasonId = seasons.firstOrNull()?.id,
                                    detailEpisodes = episodes.mapNotNull { ep ->
                                        val effEpView = ep.libraryViewName.ifBlank { fullViewName }
                                        val effEpRating = ParentalGate.effectiveItemRating(ep.officialRating, fullItem.officialRating)
                                        if (!allowsViewOrItem(effEpView, postDetailSt, effEpRating)) {
                                            null
                                        } else if (ep.libraryViewName == effEpView && ep.officialRating == effEpRating) {
                                            ep
                                        } else {
                                            ep.copy(libraryViewName = effEpView, officialRating = effEpRating)
                                        }
                                    },
                                    isLoadingDetail = false,
                                ),
                            )
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingDetail = false)) }
                }
            } finally {
                clearLoadingDetailIfCurrent(loadGen)
            }
        }
        job.invokeOnCompletion { clearLoadingDetailIfCurrent(loadGen) }
        jellyfinDetailJob = job
    }

    fun selectJellyfinSeason(seasonId: String) {
        val st = ui.value
        val series = st.jellyfin.selectedDetailItem ?: return
        val resolvedViewName = resolveJellyfinViewName(series, st)
        if (!st.jellyfin.isConfigured || !allowsViewOrItem(resolvedViewName, st, series.officialRating)) {
            return
        }
        ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(selectedSeasonId = seasonId, isLoadingDetail = true)) }
        val loadGen = detailLoadGen.incrementAndGet()
        jellyfinDetailJob?.cancel()
        val sessionGen = jellyfinSessionGen.get()
        val client = getOrCreateJellyfinClient()
        val job = scope.launch {
            try {
                val eps = withContext(ioDispatcher) {
                    runSuspendCatching {
                        val cfg = secretStore.getJellyfinConfig()
                        SyncRequests.run {
                            client.fetchEpisodesAsync(cfg, series.id, seasonId, jellyfinDeviceName()).map { ep ->
                                if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                            }
                        }
                    }.getOrDefault(emptyList())
                }
                val postSeasonSt = ui.value
                if (detailLoadGen.get() != loadGen ||
                    jellyfinSessionGen.get() != sessionGen ||
                    !postSeasonSt.jellyfin.isConfigured ||
                    !allowsViewOrItem(resolvedViewName, postSeasonSt, series.officialRating)
                ) {
                    return@launch
                }
                val filteredEps = eps.mapNotNull { ep ->
                    val effEpView = ep.libraryViewName.ifBlank { resolvedViewName }
                    val effEpRating = ParentalGate.effectiveItemRating(ep.officialRating, series.officialRating)
                    if (!allowsViewOrItem(effEpView, postSeasonSt, effEpRating)) {
                        null
                    } else if (ep.libraryViewName == effEpView && ep.officialRating == effEpRating) {
                        ep
                    } else {
                        ep.copy(libraryViewName = effEpView, officialRating = effEpRating)
                    }
                }
                ui.update { cur ->
                    if (cur.jellyfin.selectedSeasonId == seasonId) {
                        cur.copy(jellyfin = cur.jellyfin.copy(detailEpisodes = filteredEps, isLoadingDetail = false))
                    } else cur
                }
            } finally {
                clearLoadingDetailIfCurrent(loadGen)
            }
        }
        job.invokeOnCompletion { clearLoadingDetailIfCurrent(loadGen) }
        jellyfinDetailJob = job
    }

    fun dismissJellyfinDetail() {
        detailLoadGen.incrementAndGet()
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

    fun onPlaybackPauseChanged(isPaused: Boolean, positionMs: Long? = null) {
        val jfTarget = (playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)
            ?: (host.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget)
            ?: return
        val activePlan = jfTarget.plan
        if (activePlan.playSessionId.isBlank()) return
        val posMs = positionMs
            ?: (if (jfTarget === host.activeCastTarget || ui.value.cast.isConnected) {
                host.castPositionMs().takeIf { it >= 0L }
            } else null)
            ?: playback.slot0PositionMs()?.takeIf { it >= 0L }
            ?: 0L
        reportJellyfinProgressAsync(
            plan = activePlan,
            positionMs = posMs,
            isPaused = isPaused,
            isTranscoding = jfTarget.usingTranscode,
            stopped = false,
            playMethod = JellyfinClient.resolveEffectivePlayMethod(activePlan, jfTarget.usingTranscode),
            audioStreamIndex = activePlan.selectedAudioStreamIndex,
            subtitleStreamIndex = activePlan.selectedSubtitleStreamIndex,
        )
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
                delay(PROGRESS_HEARTBEAT_INTERVAL_MS)
                if (!isActive || !host.isHostForeground() || ui.value.cast.isConnected) break
                val curTarget = playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget ?: break
                if (curTarget.plan.playSessionId != target.plan.playSessionId) break
                if (host.slot0Status() == SlotPlaybackStatus.ENDED) {
                    val endPosMs = playback.slot0PositionMs()?.takeIf { it >= 0L }
                        ?: curTarget.item.durationMs.takeIf { it > 0L }
                        ?: 0L
                    stopActiveJellyfinSessionIfNeeded(curTarget, posMs = endPosMs, isPaused = true)
                    break
                }
                if (ui.value.singlePlayer.upNextCountdownSec > 0 || ui.value.singlePlayer.isPaused) {
                    continue
                }
                val posMs = playback.slot0PositionMs()?.takeIf { it >= 0L } ?: 0L
                val activePlan = curTarget.plan
                val method = JellyfinClient.resolveEffectivePlayMethod(activePlan, curTarget.usingTranscode)
                reportJellyfinProgressAsync(
                    plan = activePlan,
                    positionMs = posMs,
                    isPaused = false,
                    isTranscoding = curTarget.usingTranscode,
                    stopped = false,
                    playMethod = method,
                    audioStreamIndex = activePlan.selectedAudioStreamIndex,
                    subtitleStreamIndex = activePlan.selectedSubtitleStreamIndex,
                )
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
        clearMediaSegments()
        val jfTarget = target as? ActivePlaybackTarget.JellyfinItemTarget ?: return
        val activePlan = jfTarget.plan
        if (activePlan.playSessionId.isBlank()) return
        val reportPosMs = posMs
            ?: (if (jfTarget === host.activeCastTarget || ui.value.cast.isConnected) {
                host.castPositionMs().takeIf { it > 0L }
            } else null)
            ?: playback.slot0PositionMs()?.takeIf { it >= 0L }
            ?: jellyfinBackgroundResumePosMs.takeIf { it > 0L }
            ?: 0L
        reportJellyfinProgressAsync(
            plan = activePlan,
            positionMs = reportPosMs,
            isPaused = isPaused,
            isTranscoding = jfTarget.usingTranscode,
            stopped = true,
            playMethod = JellyfinClient.resolveEffectivePlayMethod(activePlan, jfTarget.usingTranscode),
            audioStreamIndex = activePlan.selectedAudioStreamIndex,
            subtitleStreamIndex = activePlan.selectedSubtitleStreamIndex,
        )
    }

    fun reportJellyfinProgressAsync(
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        stopped: Boolean,
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ) {
        if (plan.playSessionId.isBlank()) return
        val client = jellyfinClientInstance ?: return
        val sessionGen = jellyfinSessionGen.get()
        val devName = jellyfinDeviceName()
        val effectiveMethod = JellyfinClient.resolveEffectivePlayMethod(plan, isTranscoding, playMethod)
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
                    client.reportPlaybackStoppedAsync(
                        config = cfg,
                        plan = plan,
                        positionMs = positionMs,
                        isTranscoding = isTranscoding,
                        deviceName = devName,
                        playMethod = effectiveMethod,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                    )
                    jellyfinHomeStale = true
                } else {
                    client.reportPlaybackProgressAsync(
                        config = cfg,
                        plan = plan,
                        positionMs = positionMs,
                        isPaused = isPaused,
                        isTranscoding = isTranscoding,
                        deviceName = devName,
                        playMethod = effectiveMethod,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                    )
                }
            }
        }
    }

    private fun prepareShutdownStopSnapshot(
        isCasting: Boolean,
        activeTarget: ActivePlaybackTarget?,
        slot0PositionMs: Long?,
    ): PendingStopSnapshot? {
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
        jellyfinQuickConnectJob = null
        quickConnectSecret = ""
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        jellyfinBrowseJob?.cancel()
        jellyfinBrowseJob = null
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
        jellyfinProgressJob?.cancel()
        jellyfinProgressJob = null
        jellyfinSegmentsJob?.cancel()
        jellyfinSegmentsJob = null
        cancelPendingJellyfinPlaybackPlan()
        if (activeJfTarget == null || existingJfClient == null) {
            existingJfClient?.clearCache()
            return null
        }
        val activePlan = activeJfTarget.plan
        val effectiveMethod = JellyfinClient.resolveEffectivePlayMethod(activePlan, activeJfTarget.usingTranscode)
        return PendingStopSnapshot(
            client = existingJfClient,
            plan = activePlan,
            positionMs = activeJfPosMs,
            isTranscoding = activeJfTarget.usingTranscode,
            deviceName = devName,
            playMethod = effectiveMethod,
        )
    }

    private suspend fun executeShutdownStopSnapshot(snapshot: PendingStopSnapshot) {
        withContext(NonCancellable + ioDispatcher) {
            withTimeoutOrNull(SHUTDOWN_STOP_TIMEOUT_MS) {
                jellyfinReportMutex.withLock {
                    if (snapshot.plan.playSessionId.isBlank() ||
                        snapshot.plan.playSessionId !in stoppedJellyfinSessions
                    ) {
                        if (snapshot.plan.playSessionId.isNotBlank()) {
                            if (stoppedJellyfinSessions.size >= 32) {
                                stoppedJellyfinSessions.iterator().let { it.next(); it.remove() }
                            }
                            stoppedJellyfinSessions.add(snapshot.plan.playSessionId)
                        }
                        val cfg = runSuspendCatching { secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                        if (cfg.isConfigured) {
                            runSuspendCatching {
                                snapshot.client.reportPlaybackStoppedAsync(
                                    config = cfg,
                                    plan = snapshot.plan,
                                    positionMs = snapshot.positionMs,
                                    isTranscoding = snapshot.isTranscoding,
                                    deviceName = snapshot.deviceName,
                                    playMethod = snapshot.playMethod,
                                    audioStreamIndex = snapshot.plan.selectedAudioStreamIndex,
                                    subtitleStreamIndex = snapshot.plan.selectedSubtitleStreamIndex,
                                )
                            }
                        }
                    }
                }
            }
            runCatching { snapshot.client.clearCache() }
        }
    }

    /**
     * Bounded flush of any active Jellyfin stop/transcode report; safe to invoke synchronously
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

    /**
     * The Jellyfin part of MainViewModel.onCleared, flushing any final stopped report on a
     * non-cancelled shutdown scope so cancelling `viewModelScope` never drops remote stops.
     */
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
        private const val PREF_JELLYFIN_SKIP_MODE = "jellyfin_skip_mode"
        private const val PROGRESS_HEARTBEAT_INTERVAL_MS = 15_000L
        private const val SHUTDOWN_STOP_TIMEOUT_MS = 2_500L
    }
}
