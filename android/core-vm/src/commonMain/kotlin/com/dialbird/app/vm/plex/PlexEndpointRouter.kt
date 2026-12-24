package com.dialbird.app.vm.plex

import com.dialbird.app.NavSection
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.vm.hasConfiguredBaseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * Handles Plex endpoint racing (`LAN_SMB -> LAN_HTTP -> TAILSCALE -> WAN`, then the addresses Plex lists now,
 * `RELAY` last), active route tracking,
 * network-change re-racing, and reachability resolution for library/playback/outbox delegates.
 */
internal class PlexEndpointRouter(
    private val ctx: PlexControllerContext,
) {
    private var raceJob: Job? = null
    @Volatile
    private var lastSuccessfulProbeMs: Long = 0L

    /** The session and time of the last directory lookup that led nowhere. */
    @Volatile
    private var failedDirectoryRace: Pair<Long, Long>? = null

    fun cancelAllJobs() {
        raceJob?.cancel()
        raceJob = null
        ctx.activeProbe?.cancel()
        ctx.activeProbe = null
    }

    /**
     * H42: Guarded route invalidation — clears `activeEndpoint` only if its baseUrl still matches
     * the failing endpoint, and bumps `routeRevision` under `routeMutex`.
     */
    suspend fun invalidateEndpointIfMatches(staleBaseUrl: String): Boolean = ctx.routeMutex.withLock {
        if (ctx.activeEndpoint?.baseUrl == staleBaseUrl) {
            ctx.activeEndpoint = null
            lastSuccessfulProbeMs = 0L
            ctx.routeRevision.incrementAndGet()
            true
        } else {
            false
        }
    }

    /**
     * H42: Runs [block] against [initialEndpoint]; when that route is dead, invalidates it, forces a
     * single re-race, and retries once (bounded, never loops). A slow server keeps its route.
     */
    suspend fun <T> executeWithRouteRetry(
        initialEndpoint: PlexEndpointProbeResult,
        block: suspend (PlexEndpointProbeResult) -> T,
    ): Pair<PlexEndpointProbeResult, T> {
        return try {
            initialEndpoint to block(initialEndpoint)
        } catch (err: Throwable) {
            if (err is CancellationException && err !is TimeoutCancellationException) throw err
            if (!isTransportFailure(err)) throw err
            val reraced = recoverRoute(initialEndpoint, err) ?: throw err
            reraced to block(reraced)
        }
    }

    /** Replaces the route after a transport failure, unless a timed-out server still answers for itself. */
    suspend fun recoverRoute(failed: PlexEndpointProbeResult, err: Throwable): PlexEndpointProbeResult? {
        if (isTimeout(err) && isAnswering(failed)) return null
        invalidateEndpointIfMatches(failed.baseUrl)
        return raceEndpoints(forceRefresh = true)
    }

    private suspend fun isAnswering(endpoint: PlexEndpointProbeResult): Boolean = withContext(ctx.ioDispatcher) {
        runSuspendCatching { ctx.getOrCreateClient().probeIdentity(endpoint.baseUrl, token = "").machineIdentifier }
            .getOrNull() == endpoint.machineIdentifier
    }

    /** The route in use, or a race when there is none or when a relay route is due for another look at the direct ones. */
    suspend fun currentRoute(): PlexEndpointProbeResult? =
        ctx.activeEndpoint?.takeUnless(::isRelayDueForRecheck) ?: raceEndpoints(forceRefresh = false)

    /** One slow moment of a direct address may have led to relay, so relay is never kept for long unchecked. */
    private fun isRelayDueForRecheck(route: PlexEndpointProbeResult): Boolean =
        route.tier == PlexRouteTier.RELAY && ctx.clock() - lastSuccessfulProbeMs !in 0 until RELAY_RECHECK_MS

    fun raceEndpointsAsync(forceRefresh: Boolean = false) {
        if (!ctx.isPlexModuleEnabled()) return
        raceJob?.cancel()
        raceJob = ctx.scope.launch {
            raceEndpoints(forceRefresh = forceRefresh)
        }
    }

    suspend fun raceEndpoints(
        forceRefresh: Boolean = false,
        sampleServerFilePath: String? = null,
    ): PlexEndpointProbeResult? {
        val epoch = ctx.networkEpoch.get()
        val session = ctx.plexSessionGen.get()
        val requested = ctx.routeRevision.get()
        return ctx.routeMutex.withLock {
            if (epoch != ctx.networkEpoch.get() || session != ctx.plexSessionGen.get()) return@withLock null
            val curEp = ctx.activeEndpoint
            if (!forceRefresh &&
                ctx.routeRevision.get() != requested &&
                sampleServerFilePath == null &&
                curEp != null &&
                !isRelayDueForRecheck(curEp)
            ) {
                return@withLock curEp
            }
            raceCurrentEndpoints(forceRefresh, sampleServerFilePath, epoch, session)
        }
    }

    private suspend fun raceCurrentEndpoints(
        forceRefresh: Boolean,
        sampleServerFilePath: String?,
        epoch: Long,
        sessionGen: Long,
    ): PlexEndpointProbeResult? {
        if (!ctx.isPlexModuleEnabled() || ctx.ui.value.plex.homeSessionLocked) return null
        val cfg = withContext(ctx.ioDispatcher) {
            runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        if (!cfg.isConfigured || !ctx.isPlexModuleEnabled() || ctx.plexSessionGen.get() != sessionGen ||
            ctx.networkEpoch.get() != epoch || ctx.isPlexSessionLocked(cfg, ctx.ui.value)
        ) {
            return null
        }
        val current = ctx.activeEndpoint?.takeIf { !forceRefresh && ctx.isUsableRoute(cfg, it.baseUrl) }
        if (current != null && !isRelayDueForRecheck(current)) return current

        val effectiveSamplePath = sampleServerFilePath?.trim()?.takeIf { it.isNotEmpty() }
            ?: ctx.ui.value.plex.detailItem?.primaryPart?.file?.takeIf { it.isNotBlank() }
            ?: ctx.ui.value.plex.hubs.asSequence().flatMap { it.items.asSequence() }
                .firstOrNull { !it.primaryPart?.file.isNullOrBlank() }?.primaryPart?.file
            ?: cfg.smbPathMappings.firstOrNull()?.serverPathPrefix?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { "$it/probe" }

        val plexClient = ctx.getOrCreateClient()
        val racer = PlexEndpointRacer(
            plexClient = plexClient,
            smbProbe = { host, share, rel -> ctx.platform.probeSmbShare(cfg, host, share, rel) },
        )
        val winner = coroutineScope {
            val operation = async(ctx.ioDispatcher) {
                runSuspendCatching {
                    racer.raceBestEndpoint(
                        config = cfg,
                        token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers || cfg.homeSessionLocked),
                        sampleServerFilePath = effectiveSamplePath,
                    ) ?: raceDirectory(cfg, sessionGen, racer, plexClient) ?: current
                }.getOrNull()
            }
            ctx.activeProbe = operation
            try {
                if (ctx.networkEpoch.get() != epoch || ctx.plexSessionGen.get() != sessionGen) operation.cancel()
                operation.await()
            } catch (cancel: CancellationException) {
                if (!isActive) throw cancel
                null
            } finally {
                ctx.activeProbe = null
            }
        }
        if (!ctx.isPlexModuleEnabled() || ctx.plexSessionGen.get() != sessionGen) return null
        withContext(ctx.mainImmediate) {
            if (ctx.networkEpoch.get() != epoch || ctx.plexSessionGen.get() != sessionGen ||
                ctx.isPlexSessionLocked(cfg, ctx.ui.value) || !ctx.isPlexModuleEnabled()
            ) {
                return@withContext
            }
            ctx.activeEndpoint = winner
            lastSuccessfulProbeMs = if (winner != null) ctx.clock() else 0L
            ctx.routeRevision.incrementAndGet()
            if (winner != null) {
                ctx.syncPlexArtworkAuth(cfg, winner.baseUrl)
            } else {
                ctx.platform.clearPlexArtworkAuth()
            }
            ctx.ui.update { cur ->
                cur.copy(
                    plex = cur.plex.copy(
                        activeRouteTier = winner?.tier,
                        activeBaseUrl = winner?.baseUrl.orEmpty(),
                        activeRouteLatencyMs = winner?.latencyMs ?: 0L,
                    ),
                )
            }
        }
        return winner.takeIf { ctx.networkEpoch.get() == epoch && ctx.plexSessionGen.get() == sessionGen }
    }

    /**
     * No stored address answered. Plex's directory may list a newer direct one, and only when none of those answers
     * is relay tried. Every candidate must prove it is the stored server before a token is sent to it, and the
     * result stays in memory.
     */
    private suspend fun raceDirectory(
        cfg: PlexConfig,
        sessionGen: Long,
        racer: PlexEndpointRacer,
        client: PlexClient,
    ): PlexEndpointProbeResult? {
        val machineId = cfg.serverMachineId.trim()
        val failed = failedDirectoryRace
        if (machineId.isEmpty() ||
            failed != null && failed.first == sessionGen && ctx.clock() - failed.second in 0 until DIRECTORY_RETRY_MS
        ) {
            return null
        }
        suspend fun race(lan: List<String>, tailscale: List<String>, wan: List<String>) = racer.raceBestEndpoint(
            cfg.copy(lanBaseUrls = lan, tailscaleBaseUrls = tailscale, wanBaseUrls = wan, allowSmbDirectPath = false),
            token = "",
        )
        val found = withTimeoutOrNull(DIRECTORY_RACE_TIMEOUT_MS) {
            runSuspendCatching { client.fetchServerRoutes(cfg.accountToken, cfg.clientIdentifier, machineId) }.getOrNull()?.let { server ->
                race(
                    lan = server.lanBaseUrls.filterNot(cfg::hasConfiguredBaseUrl),
                    tailscale = server.tailscaleBaseUrls.filterNot(cfg::hasConfiguredBaseUrl),
                    wan = server.wanBaseUrls.filterNot(cfg::hasConfiguredBaseUrl),
                ) ?: race(emptyList(), emptyList(), server.relayBaseUrls)?.copy(tier = PlexRouteTier.RELAY)
            }
        }
        failedDirectoryRace = if (found == null) sessionGen to ctx.clock() else null
        return found?.copy(fromDirectory = true)
    }

    suspend fun requireReachableEndpoint(): Pair<PlexConfig, PlexEndpointProbeResult>? {
        val generation = ctx.plexSessionGen.get()
        val cfg = withContext(ctx.ioDispatcher) {
            runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
        }
        if (!cfg.isConfigured || generation != ctx.plexSessionGen.get()) return null
        if (ctx.isPlexSessionLocked(cfg)) {
            // Show the Home picker instead of treating missing authorization as a network outage.
            if (!cfg.homeSessionLocked && cfg.effectiveTokenForUser(strict = true).isBlank()) {
                ctx.lockHomeForMissingToken(generation, cfg)
            } else {
                withContext(ctx.mainImmediate) {
                    val current = ctx.ui.value
                    if (generation == ctx.plexSessionGen.get() && !current.plex.homeSessionLocked && ctx.isPlexSessionLocked(cfg, current)) {
                        ctx.activeProbe?.cancel()
                        ctx.platform.clearPlexArtworkAuth()
                        ctx.ui.update { with(ctx) { it.lockPlexHome() } }
                        ctx.platform.publishWatchNext(emptyList(), cfg)
                    }
                }
            }
            return null
        }
        val ep = currentRoute()
        return if (ep != null && generation == ctx.plexSessionGen.get() && !ctx.isPlexSessionLocked(cfg) &&
            ctx.isUsableRoute(cfg, ep.baseUrl)
        ) {
            cfg to ep
        } else {
            null
        }
    }

    fun onNetworkConnectivityChanged(
        onLoadHomeHubs: (Boolean) -> Unit,
        onFlushOutbox: suspend () -> Int,
        onRetryHomeUsers: () -> Unit = {},
    ) {
        val epoch = ctx.networkEpoch.incrementAndGet()
        val session = ctx.plexSessionGen.get()
        ctx.activeProbe?.cancel()
        ctx.activeEndpoint = null
        lastSuccessfulProbeMs = 0L
        failedDirectoryRace = null
        if (!ctx.ui.value.enabledModules.plex) return
        if (ctx.ui.value.plex.homeSessionLocked) {
            // H36: If locked only because the Home roster has not been hydrated yet (offline cold start), retry hydration.
            if (!ctx.ui.value.plex.homeUsersHydrated && ctx.ui.value.plex.homeUsers.isEmpty()) {
                onRetryHomeUsers()
            }
            return
        }
        ctx.scope.launch {
            val cfg = withContext(ctx.ioDispatcher) {
                runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            }
            val state = ctx.ui.value
            if (!cfg.isConfigured || !ctx.isPlexModuleEnabled(state) || ctx.isPlexSessionLocked(cfg, state)) return@launch
            val winner = raceEndpoints(forceRefresh = true)
            if (winner != null && ctx.networkEpoch.get() == epoch && ctx.plexSessionGen.get() == session) {
                // A startup network callback can cancel the very first library probe.
                // Populate the visible Home as soon as its replacement succeeds.
                val current = ctx.ui.value
                if (current.activeSection == NavSection.VOD_LIBRARY && current.isHostForeground &&
                    !current.singlePlayer.isSinglePlayerOpen && current.plex.selectedSectionKey == null &&
                    current.plex.searchQuery.isBlank() && current.plex.detailItem == null &&
                    !current.plex.isLoadingHome && (current.plex.hubs.isEmpty() || ctx.plexHomeStale)
                ) {
                    onLoadHomeHubs(false)
                }
                onFlushOutbox()
            }
        }
    }

    fun onForeground(
        onLoadHomeHubs: (Boolean) -> Unit,
        onFlushOutbox: suspend () -> Int,
        onRetryHomeUsers: () -> Unit = {},
    ) {
        if (!ctx.ui.value.enabledModules.plex) return
        if (ctx.ui.value.plex.homeSessionLocked) {
            // H36: Retry Home roster hydration when returning to foreground if still un-hydrated.
            if (!ctx.ui.value.plex.homeUsersHydrated && ctx.ui.value.plex.homeUsers.isEmpty()) {
                onRetryHomeUsers()
            }
            return
        }
        ctx.scope.launch {
            val cfg = withContext(ctx.ioDispatcher) {
                runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig())
            }
            val state = ctx.ui.value
            if (!cfg.isConfigured || !ctx.isPlexModuleEnabled(state) || ctx.isPlexSessionLocked(cfg, state)) return@launch
            val probeAgeMs = (ctx.clock() - lastSuccessfulProbeMs).coerceAtLeast(0L)
            val shouldForceRefresh = ctx.activeEndpoint == null ||
                lastSuccessfulProbeMs <= 0L ||
                probeAgeMs >= FOREGROUND_ROUTE_STALE_MS
            val winner = raceEndpoints(forceRefresh = shouldForceRefresh)
            if (winner != null) {
                onFlushOutbox()
                if (ctx.plexHomeStale) {
                    onLoadHomeHubs(true)
                }
            }
        }
    }

    companion object {
        private const val FOREGROUND_ROUTE_STALE_MS = 3L * 60_000L
        private const val RELAY_RECHECK_MS = 60_000L
        private const val DIRECTORY_RETRY_MS = 15_000L

        /** Playback waits behind this lookup, and the request to Plex alone may take 30 seconds. */
        private const val DIRECTORY_RACE_TIMEOUT_MS = 12_000L

        // OkHttp, Ktor and NSURLSession agree only on these words.
        private fun isTimeout(err: Throwable): Boolean = generateSequence(err) { it.cause }.take(8).any { cause ->
            listOf(cause::class.simpleName, cause.message).any {
                it?.contains("timeout", ignoreCase = true) == true || it?.contains("timed out", ignoreCase = true) == true
            }
        }

        internal fun isTransportFailure(err: Throwable): Boolean {
            var cur: Throwable? = err
            var depth = 0
            while (cur != null && depth++ < 8) {
                if (cur is com.dialbird.app.plex.PlexHttpException) return false
                if (cur is TimeoutCancellationException) return true
                val name = cur::class.simpleName.orEmpty()
                if (name.contains("PlexApiException", ignoreCase = true) ||
                    name.contains("HttpException", ignoreCase = true)
                ) {
                    return false
                }
                if (cur is okio.IOException ||
                    name.contains("IOException", ignoreCase = true) ||
                    name.contains("SocketTimeout", ignoreCase = true) ||
                    name.contains("ConnectException", ignoreCase = true) ||
                    name.contains("UnknownHost", ignoreCase = true) ||
                    name.contains("NoRouteToHost", ignoreCase = true) ||
                    name.contains("NetworkError", ignoreCase = true)
                ) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }
    }
}
