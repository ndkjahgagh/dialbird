package com.dialbird.app.vm.jellyfin

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.jellyfin.JellyfinAuthResult
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinDiscoveredServer
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * Handles Jellyfin Quick Connect, password sign-in, LAN phone onboarding, bitrate configuration,
 * and account disconnect with strict parental/profile mutation guards and attempt-generation fencing.
 */
internal class JellyfinAuthDelegate(
    private val ctx: JellyfinControllerContext,
    private val onCancelNonAuthJobs: () -> Unit,
    private val safeReportPosition: (String, Long?) -> Long?,
    private val onReportStopped: (JellyfinClient, JellyfinConfig, ActivePlaybackTarget.JellyfinItemTarget, Long, String) -> Unit,
) {
    private var jellyfinQuickConnectJob: Job? = null
    private var jellyfinPasswordAuthJob: Job? = null
    @Volatile private var quickConnectSecret: String = ""

    fun cancelAllJobs() {
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        quickConnectSecret = ""
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
    }

    /**
     * Servers that answered a LAN broadcast. The replies are unauthenticated, so callers may only offer them
     * for the user to pick: nothing here contacts them, and sign-in still needs its own confirmation.
     */
    suspend fun discoverServers(): List<JellyfinDiscoveredServer> {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return emptyList()
        val found = withContext(ctx.ioDispatcher) {
            runSuspendCatching { ctx.serverDiscovery() }.getOrDefault(emptyList()).distinctBy { it.address }
        }
        return if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) emptyList() else found
    }

    fun cancelAuthForRestriction() {
        abandonPendingAuth()
    }

    /** Cancelled jobs never publish, so whoever abandons an attempt also clears what it was showing. */
    private fun abandonPendingAuth(): Long {
        val attemptGen = ctx.jellyfinAuthAttemptGen.incrementAndGet()
        cancelAllJobs()
        clearPendingAuth(attemptGen)
        return attemptGen
    }

    private fun clearPendingAuth(attemptGen: Long) {
        ctx.ui.update { cur ->
            if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    quickConnectCode = "",
                    authBusy = false,
                    authError = null,
                ),
            )
        }
    }

    suspend fun configureJellyfinFromLan(serverUrl: String, username: String, password: String): String {
        val expectedCredGen = ctx.jellyfinCredentialGen.get()
        val expectedAuthGen = abandonPendingAuth()
        return connectJellyfinFromPhone(
            rawServerUrl = serverUrl,
            username = username,
            password = password,
            expectedCredGen = expectedCredGen,
            expectedAuthGen = expectedAuthGen,
        )
    }

    fun startJellyfinQuickConnect(rawServerUrl: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        jellyfinQuickConnectJob?.cancel()
        jellyfinPasswordAuthJob?.cancel()
        jellyfinPasswordAuthJob = null
        quickConnectSecret = ""
        val attemptGen = ctx.jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = ctx.jellyfinCredentialGen.get()
        ctx.ui.update { cur ->
            if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
            cur.copy(
                jellyfin = cur.jellyfin.copy(
                    authBusy = true,
                    authError = null,
                    quickConnectCode = "",
                ),
            )
        }
        jellyfinQuickConnectJob = ctx.scope.launch {
            val normalizedUrl = runCatching { JellyfinClient.normalizeServerUrl(rawServerUrl) }.getOrElse { err ->
                ctx.ui.update { cur ->
                    if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            authBusy = false,
                            authError = ctx.scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_INVALID_URL),
                        ),
                    )
                }
                return@launch
            }
            if (ctx.jellyfinAuthAttemptGen.get() != attemptGen || ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                clearPendingAuth(attemptGen)
                return@launch
            }
            val existingDeviceId = withContext(ctx.ioDispatcher) {
                runCatching { ctx.secretStore.getJellyfinConfig().deviceId }.getOrDefault("")
            }.ifBlank { JellyfinClient.generateDeviceId() }
            val devName = ctx.jellyfinDeviceName()
            val client = ctx.getOrCreateJellyfinClient()
            val initResult = withContext(ctx.ioDispatcher) {
                runSuspendCatching {
                    val (info, canonicalUrl) = client.probeServerCanonicalAsync(normalizedUrl)
                    val enabled = client.isQuickConnectEnabledAsync(canonicalUrl)
                    if (!enabled) throw IllegalStateException(ctx.str(VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_DISABLED))
                    val qc = client.initiateQuickConnectAsync(canonicalUrl, existingDeviceId, devName)
                    Triple(info, canonicalUrl, qc)
                }
            }
            val (serverInfo, canonicalUrl, qcState) = initResult.getOrElse { err ->
                if (err is CancellationException) throw err
                ctx.ui.update { cur ->
                    if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            authBusy = false,
                            authError = ctx.scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_CONNECT_FAILED),
                        ),
                    )
                }
                return@launch
            }
            if (ctx.jellyfinAuthAttemptGen.get() != attemptGen || ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                clearPendingAuth(attemptGen)
                return@launch
            }
            quickConnectSecret = qcState.secret
            ctx.ui.update { cur ->
                if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        quickConnectCode = qcState.code,
                        authBusy = false,
                        authError = null,
                    ),
                )
            }
            val deadlineMs = ctx.platform.elapsedRealtime() + 180_000L
            while (isActive &&
                ctx.jellyfinAuthAttemptGen.get() == attemptGen &&
                !ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) &&
                ctx.platform.elapsedRealtime() < deadlineMs
            ) {
                delay(3_000L)
                if (!isActive || ctx.jellyfinAuthAttemptGen.get() != attemptGen || ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                    clearPendingAuth(attemptGen)
                    return@launch
                }
                val secret = quickConnectSecret.ifBlank { qcState.secret }
                val poll = withContext(ctx.ioDispatcher) {
                    runSuspendCatching { client.pollQuickConnectAsync(canonicalUrl, secret, existingDeviceId, devName) }
                }.getOrNull() ?: continue
                if (poll.authenticated) {
                    val authRes = withContext(ctx.ioDispatcher) {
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
                                fallbackServerId = serverInfo.id,
                            )
                            if (ctx.jellyfinAuthAttemptGen.get() == attemptGen) {
                                quickConnectSecret = ""
                                ctx.showToast(ctx.str(VmStringKey.JELLYFIN_CONNECTED_TOAST, serverInfo.serverName.ifBlank { auth.user.name }))
                            }
                        } catch (c: CancellationException) {
                            throw c
                        } catch (err: Exception) {
                            if (ctx.jellyfinAuthAttemptGen.get() == attemptGen) {
                                quickConnectSecret = ""
                            }
                            ctx.ui.update { cur ->
                                if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
                                cur.copy(
                                    jellyfin = cur.jellyfin.copy(
                                        quickConnectCode = "",
                                        authError = ctx.scrubErrorMessage(err.message, VmStringKey.ERR_SOURCE_SAVE_FAILED),
                                    ),
                                )
                            }
                        }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        if (ctx.jellyfinAuthAttemptGen.get() == attemptGen) {
                            quickConnectSecret = ""
                        }
                        ctx.ui.update { cur ->
                            if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
                            cur.copy(
                                jellyfin = cur.jellyfin.copy(
                                    quickConnectCode = "",
                                    authError = ctx.scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_AUTH_FAILED),
                                ),
                            )
                        }
                    }
                    return@launch
                }
            }
            if (!isActive || ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@launch
            quickConnectSecret = ""
            ctx.ui.update { cur ->
                if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        quickConnectCode = "",
                        authError = ctx.str(VmStringKey.JELLYFIN_ERR_QUICK_CONNECT_EXPIRED),
                    ),
                )
            }
        }
    }

    fun cancelJellyfinQuickConnect() {
        abandonPendingAuth()
    }

    fun signInJellyfinWithPassword(rawServerUrl: String, username: String, password: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        jellyfinQuickConnectJob?.cancel()
        jellyfinQuickConnectJob = null
        quickConnectSecret = ""
        jellyfinPasswordAuthJob?.cancel()
        val attemptGen = ctx.jellyfinAuthAttemptGen.incrementAndGet()
        val expectedCredGen = ctx.jellyfinCredentialGen.get()
        ctx.ui.update { cur ->
            if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
            cur.copy(jellyfin = cur.jellyfin.copy(
                authBusy = true,
                authError = null,
                quickConnectCode = "",
            ))
        }
        jellyfinPasswordAuthJob = ctx.scope.launch {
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
                if (ctx.jellyfinAuthAttemptGen.get() == attemptGen) {
                    ctx.showToast(msg)
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                ctx.ui.update { cur ->
                    if (ctx.jellyfinAuthAttemptGen.get() != attemptGen) return@update cur
                    cur.copy(
                        jellyfin = cur.jellyfin.copy(
                            authBusy = false,
                            authError = ctx.scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_AUTH_FAILED),
                        ),
                    )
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
        check(!ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) { ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
        val normalizedUrl = JellyfinClient.normalizeServerUrl(rawServerUrl)
        val cleanUser = username.trim()
        require(cleanUser.isNotEmpty()) { ctx.str(VmStringKey.JELLYFIN_ERR_USERNAME_REQUIRED) }
        val existingDeviceId = withContext(ctx.ioDispatcher) { ctx.secretStore.getJellyfinConfig().deviceId }
            .ifBlank { JellyfinClient.generateDeviceId() }
        val devName = ctx.jellyfinDeviceName()
        val client = ctx.getOrCreateJellyfinClient()
        val (serverInfo, canonicalUrl, auth) = withContext(ctx.ioDispatcher) {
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
            fallbackServerId = serverInfo.id,
        )
        return ctx.str(VmStringKey.JELLYFIN_CONNECTED_TOAST, serverInfo.serverName.ifBlank { cleanUser })
    }

    private class RetiredPlayback(
        val config: JellyfinConfig,
        val target: ActivePlaybackTarget.JellyfinItemTarget?,
        val positionMs: Long,
        val sessionIds: List<String>,
    )

    private fun isSameUser(a: JellyfinConfig, b: JellyfinConfig): Boolean {
        val sameServer = if (a.serverId.isNotBlank() && b.serverId.isNotBlank()) {
            a.serverId.trim().equals(b.serverId.trim(), ignoreCase = true)
        } else {
            a.serverUrl.trim().trimEnd('/').equals(b.serverUrl.trim().trimEnd('/'), ignoreCase = true)
        }
        return a.isConfigured && b.isConfigured && sameServer && a.userId.trim() == b.userId.trim()
    }

    /** Must run before the next user's credentials are saved, so no report can pair this session with them. */
    private fun retireActivePlayback(config: JellyfinConfig): RetiredPlayback {
        val cast = ctx.host.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val local = ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val target = cast ?: local
        val observedPosMs = if (cast != null) {
            ctx.host.castPositionMs().coerceAtLeast(0L)
        } else {
            ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
                ?: ctx.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                ?: 0L
        }
        val positionMs = target?.let { safeReportPosition(it.plan.playSessionId, observedPosMs) } ?: observedPosMs
        val sessionIds = listOfNotNull(cast?.plan?.playSessionId, local?.plan?.playSessionId)
        sessionIds.forEach { ctx.setSessionRetired(it, true) }
        return RetiredPlayback(config, target, positionMs, sessionIds)
    }

    private fun closeRetiredPlayback(retired: RetiredPlayback) {
        onCancelNonAuthJobs()
        if (ctx.host.pendingCastTarget is ActivePlaybackTarget.JellyfinItemTarget) ctx.host.cancelCastCredentialWarning()
        if (ctx.host.activeCastTarget is ActivePlaybackTarget.JellyfinItemTarget) ctx.host.disconnectCast()
        if (ctx.playback.activeTarget is ActivePlaybackTarget.JellyfinItemTarget) ctx.playback.closeSinglePlayer()
        ctx.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
        val target = retired.target ?: return
        if (!retired.config.isConfigured || target.plan.playSessionId.isBlank()) return
        onReportStopped(ctx.getOrCreateJellyfinClient(), retired.config, target, retired.positionMs, ctx.jellyfinDeviceName())
    }

    private suspend fun saveJellyfinSession(
        serverUrl: String,
        serverName: String,
        auth: JellyfinAuthResult,
        deviceId: String,
        expectedCredGen: Long,
        expectedAuthGen: Long,
        fallbackServerId: String = "",
    ) {
        fun isAttemptCurrent(): Boolean {
            check(!ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
            }
            return ctx.jellyfinCredentialGen.get() == expectedCredGen && ctx.jellyfinAuthAttemptGen.get() == expectedAuthGen
        }
        val committed = withContext(NonCancellable + ctx.ioDispatcher) {
            var retired: RetiredPlayback? = null
            val saved = ctx.configMutex.withLock {
                if (!isAttemptCurrent()) return@withLock null
                val prev = runCatching { ctx.secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                val resolvedServerId = auth.serverId.trim().ifBlank { fallbackServerId.trim() }
                val updated = JellyfinConfig(
                    enabled = true,
                    serverUrl = serverUrl,
                    serverName = serverName.ifBlank { serverUrl },
                    serverId = resolvedServerId,
                    userId = auth.user.id,
                    username = auth.user.name,
                    accessToken = auth.accessToken,
                    deviceId = deviceId,
                    maxStreamingBitrateBps = prev.maxStreamingBitrateBps,
                )
                val sameUserSession = isSameUser(prev, updated)
                if (!sameUserSession) {
                    retired = withContext(ctx.mainImmediate) { retireActivePlayback(prev) }
                }
                var stored = false
                try {
                    if (!isAttemptCurrent()) return@withLock null
                    ctx.secretStore.setJellyfinConfig(updated)
                    stored = true
                } finally {
                    if (!stored) retired?.sessionIds?.forEach { ctx.setSessionRetired(it, false) }
                }
                ctx.updateActiveServerId(updated.serverId)
                // P03: Migrate legacy URL-keyed outbox rows ONLY after verifying serverId + userId match.
                // Unpinned legacy rows (blank providerServerId) are migrated ONLY when continuity with the
                // previous verified serverId is proven (same serverId & userId across URL rotation).
                val db = ctx.dbProvider?.invoke()
                val provenSameVerifiedServer = prev.serverId.isNotBlank() &&
                    prev.serverId.trim().equals(updated.serverId.trim(), ignoreCase = true)
                if (db != null &&
                    sameUserSession &&
                    updated.serverId.isNotBlank() &&
                    (prev.serverId.isBlank() || provenSameVerifiedServer)
                ) {
                    runSuspendCatching {
                        PlexOfflineOutboxSyncer.migrateJellyfinOutboxScope(
                            db = db,
                            previousServerUrl = prev.serverUrl,
                            serverId = updated.serverId,
                            userId = updated.userId,
                            allowUnpinnedLegacy = provenSameVerifiedServer,
                        )
                    }
                }
                ctx.host.refreshActiveConfiguredSecrets()
                val committedCredGen = ctx.jellyfinCredentialGen.incrementAndGet()
                ctx.jellyfinSessionGen.incrementAndGet()
                updated to committedCredGen
            }
            val replaced = retired
            if (saved != null && replaced != null) {
                withContext(ctx.mainImmediate) { closeRetiredPlayback(replaced) }
            }
            if (saved != null && replaced?.config?.isConfigured == true) {
                // The old account stays signed in on its server, so signing in does not wait for this.
                ctx.scope.launch { ctx.host.closeLiveTv() }
            } else if (saved != null) {
                withContext(ctx.mainImmediate) { ctx.host.refreshLiveTv() }
            }
            saved
        } ?: throw CancellationException("Jellyfin authentication attempt was cancelled or superseded")
        val (next, committedCredGen) = committed
        ctx.jellyfinClientInstance?.clearCache()
        withContext(ctx.mainImmediate) {
            if (ctx.jellyfinCredentialGen.get() != committedCredGen) return@withContext
            // Always flush and rotate the Jellyfin image loader on fresh login/reconnect so stale/poisoned artwork caches clear.
            ctx.platform.shutdownJellyfinImageLoader()
            ctx.platform.clearJellyfinArtworkAuth()
            ctx.syncJellyfinArtworkAuth(next)
            ctx.ui.update { cur ->
                cur.copy(
                    jellyfin = ctx.jellyfinConfigToUiState(
                        next,
                        JellyfinUiState(sessionRevision = cur.jellyfin.sessionRevision + 1),
                    ),
                )
            }
        }
    }

    fun setJellyfinMaxBitrateBps(bitrateBps: Int) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return
        val preset = JellyfinQualityPreset.fromBitrateBps(bitrateBps)
        persistAndApplyBitrateBps(preset.maxBitrateBps, usePresetClamp = true)
    }

    private fun persistAndApplyBitrateBps(bitrateBps: Int, usePresetClamp: Boolean) {
        val normalizedBps = if (usePresetClamp) {
            JellyfinQualityPreset.fromBitrateBps(bitrateBps).maxBitrateBps
        } else {
            bitrateBps.coerceAtLeast(0)
        }
        ctx.scope.launch {
            val updated = try {
                withContext(ctx.ioDispatcher) {
                    ctx.configMutex.withLock {
                        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@withLock null
                        val cur = ctx.secretStore.getJellyfinConfig()
                        val next = cur.copy(maxStreamingBitrateBps = normalizedBps)
                        ctx.secretStore.setJellyfinConfig(next)
                        withContext(ctx.mainImmediate) {
                            ctx.ui.update { state -> state.copy(jellyfin = state.jellyfin.copy(maxStreamingBitrateBps = next.maxStreamingBitrateBps)) }
                        }
                        next
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                ctx.showToast(ctx.str(VmStringKey.ERR_SOURCE_SAVE_FAILED))
                return@launch
            } ?: return@launch
            val activeJf = ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
            if (activeJf != null && ctx.ui.value.singlePlayer.isSinglePlayerOpen && !ctx.ui.value.cast.isConnected) {
                val rawPosMs = ctx.playback.slot0PositionMs()
                val restartAtZero = ctx.host.slot0Status() == SlotPlaybackStatus.READY && rawPosMs == 0L
                ctx.host.openJellyfinPlayback(
                    item = activeJf.item,
                    nextEpisode = activeJf.nextEpisode,
                    episodeQueue = activeJf.episodeQueue,
                    startOver = restartAtZero,
                    forceTranscode = false,
                    overrideStartPositionMs = rawPosMs?.takeIf { it > 0L } ?: PlaybackConstants.TIME_UNSET,
                )
            }
        }
    }

    fun disconnectJellyfin() {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val prevCastJf = ctx.host.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val prevLocalJf = ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
        val activeJfTarget = prevCastJf ?: prevLocalJf
        val observedPosMs = if (prevCastJf != null) {
            ctx.host.castPositionMs().coerceAtLeast(0L)
        } else {
            ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
                ?: ctx.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                ?: 0L
        }
        val activeJfPosMs = activeJfTarget?.let { safeReportPosition(it.plan.playSessionId, observedPosMs) } ?: observedPosMs
        val disconnectCredGen = ctx.jellyfinCredentialGen.get()
        val devName = ctx.jellyfinDeviceName()
        ctx.scope.launch(ctx.ioDispatcher) {
            val clearOutcome = withContext(NonCancellable) {
                ctx.configMutex.withLock {
                    if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) ||
                        ctx.jellyfinCredentialGen.get() != disconnectCredGen
                    ) {
                        return@withLock Result.success(null)
                    }
                    val cur = runCatching { ctx.secretStore.getJellyfinConfig() }.getOrDefault(JellyfinConfig())
                    runCatching { ctx.secretStore.clearJellyfinConfig() }
                        .map { cur }
                        .also { res ->
                            if (res.isSuccess) {
                                ctx.updateActiveServerId("")
                                ctx.jellyfinCredentialGen.incrementAndGet()
                                ctx.jellyfinSessionGen.incrementAndGet()
                                ctx.jellyfinAuthAttemptGen.incrementAndGet()
                                ctx.host.refreshActiveConfiguredSecrets()
                            }
                        }
                }
            }
            val prevCfg = clearOutcome.getOrElse {
                withContext(ctx.mainImmediate) {
                    ctx.showToast(ctx.str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                }
                return@launch
            } ?: return@launch

            var stopTarget: ActivePlaybackTarget.JellyfinItemTarget? = activeJfTarget
            var stopPosMs: Long = activeJfPosMs
            val clientToClear = withContext(NonCancellable + ctx.mainImmediate) {
                val existingClient = ctx.jellyfinClientInstance
                val liveCastJf = ctx.host.activeCastTarget as? ActivePlaybackTarget.JellyfinItemTarget
                val liveLocalJf = ctx.playback.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget
                val liveTarget = liveCastJf ?: liveLocalJf
                if (liveTarget != null) {
                    stopTarget = liveTarget
                    val liveObsPosMs = if (liveCastJf != null) {
                        ctx.host.castPositionMs().coerceAtLeast(0L)
                    } else {
                        ctx.playback.slot0PositionMs()?.takeIf { it >= 0L }
                            ?: ctx.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                            ?: 0L
                    }
                    stopPosMs = safeReportPosition(liveTarget.plan.playSessionId, liveObsPosMs) ?: liveObsPosMs
                }
                ctx.jellyfinClientInstance = null
                ctx.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                cancelAllJobs()
                onCancelNonAuthJobs()
                ctx.platform.shutdownJellyfinImageLoader()
                ctx.platform.clearJellyfinArtworkAuth()
                if (ctx.host.pendingCastTarget is ActivePlaybackTarget.JellyfinItemTarget) {
                    ctx.host.cancelCastCredentialWarning()
                }
                if (liveCastJf != null) {
                    ctx.host.disconnectCast()
                }
                if (liveLocalJf != null) {
                    ctx.playback.closeSinglePlayer()
                }
                ctx.ui.update { cur ->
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
                ctx.showToast(ctx.str(VmStringKey.JELLYFIN_DISCONNECTED_TOAST))
                existingClient
            }

            // Before the token below is given up, because closing a tuner needs it.
            ctx.host.closeLiveTv()
            ctx.jellyfinReportMutex.withLock {
                if (prevCfg.isConfigured) {
                    val logoutClient = clientToClear ?: ctx.clientFactory()
                    val finalTarget = stopTarget
                    if (finalTarget != null && finalTarget.plan.playSessionId.isNotBlank() &&
                        ctx.markSessionStopped(finalTarget.plan.playSessionId)
                    ) {
                        runSuspendCatching {
                            logoutClient.reportPlaybackStoppedAsync(
                                config = prevCfg,
                                plan = finalTarget.plan,
                                positionMs = stopPosMs,
                                isTranscoding = finalTarget.usingTranscode,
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
}
