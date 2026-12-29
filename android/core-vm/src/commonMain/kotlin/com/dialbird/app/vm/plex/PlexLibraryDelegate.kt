package com.dialbird.app.vm.plex

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.PlexUiState
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PlexCollectionRoute
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.buildPlexHomeRows
import com.dialbird.app.plex.fetchWatchHistory
import com.dialbird.app.plex.observeRemoteStops
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles Plex library discovery and browsing: Home hubs (with dedicated [homeLoadJob] isolated
 * from [browseJob]), sections/paging, detail/children, deep links, debounced search, and SSE
 * activity observation with healthy-connection backoff reset.
 */
internal class PlexLibraryDelegate(
    private val ctx: PlexControllerContext,
    private val router: PlexEndpointRouter,
) {
    private var homeLoadJob: Job? = null
    private var browseJob: Job? = null
    private var detailJob: Job? = null

    internal var searchDebounceMs: Long = DEFAULT_SEARCH_DEBOUNCE_MS

    fun cancelHomeLoadJob(clearLoadingFlag: Boolean = true) {
        ctx.homeLoadSeq.incrementAndGet()
        homeLoadJob?.cancel()
        homeLoadJob = null
        if (clearLoadingFlag) {
            ctx.ui.update { cur ->
                if (!cur.plex.isLoadingHome) cur
                else cur.copy(plex = cur.plex.copy(isLoadingHome = false))
            }
        }
    }

    fun cancelBrowseAndDetailJobs(clearLoadingFlags: Boolean = true) {
        ctx.browseLoadSeq.incrementAndGet()
        ctx.detailLoadSeq.incrementAndGet()
        browseJob?.cancel()
        browseJob = null
        detailJob?.cancel()
        detailJob = null
        if (clearLoadingFlags) {
            ctx.ui.update { cur ->
                if (!cur.plex.isLoadingItems && !cur.plex.isLoadingDetail) cur
                else cur.copy(plex = cur.plex.copy(isLoadingItems = false, isLoadingDetail = false))
            }
        }
    }

    fun cancelAllJobs(clearLoadingFlags: Boolean = true) {
        cancelHomeLoadJob(clearLoadingFlag = clearLoadingFlags)
        cancelBrowseAndDetailJobs(clearLoadingFlags = clearLoadingFlags)
    }

    private class LoadRequest(val client: PlexClient, val baseUrl: String, val token: String, val clientId: String)

    /**
     * Runs one list or detail request on the reachable route and publishes it only while it is still the newest
     * request of the same session. Both list and detail failures surface a non-destructive error message.
     */
    private fun <T> launchLoad(
        detail: Boolean,
        ready: suspend () -> Boolean = { true },
        request: suspend LoadRequest.() -> T,
        publish: PlexUiState.(result: T, state: MainUiState) -> PlexUiState,
    ) {
        val seq = if (detail) ctx.detailLoadSeq else ctx.browseLoadSeq
        val mySeq = seq.incrementAndGet()
        (if (detail) detailJob else browseJob)?.cancel()
        val sessionGen = ctx.plexSessionGen.get()
        fun isCurrent() = seq.get() == mySeq && ctx.plexSessionGen.get() == sessionGen && ctx.isPlexModuleEnabled()
        fun PlexUiState.loading(active: Boolean) =
            if (detail) copy(isLoadingDetail = active) else copy(isLoadingItems = active)
        fun clearLoading() {
            if (seq.get() == mySeq) ctx.ui.update { cur -> cur.copy(plex = cur.plex.loading(false)) }
        }
        fun fail(message: String) {
            if (seq.get() == mySeq && ctx.plexSessionGen.get() == sessionGen) {
                ctx.ui.update { cur -> cur.copy(plex = cur.plex.loading(false).copy(errorMessage = message)) }
            }
        }
        ctx.ui.update { cur ->
            cur.copy(plex = cur.plex.loading(true).copy(errorMessage = null))
        }
        val job = ctx.scope.launch {
            try {
                if (!ready() || !isCurrent()) return@launch
                val plexClient = ctx.getOrCreateClient()
                val pair = router.requireReachableEndpoint()
                if (!isCurrent()) return@launch
                val (cfg, ep) = pair ?: return@launch fail(ctx.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE))
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) return@launch ctx.lockHomeForMissingToken(sessionGen, cfg)
                val res = withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        router.executeWithRouteRetry(ep) { activeEp ->
                            SyncRequests.run { LoadRequest(plexClient, activeEp.baseUrl, token, cfg.clientIdentifier).request() }
                        }.second
                    }
                }
                if (!isCurrent()) return@launch
                res.onSuccess { result ->
                    ctx.ui.update { cur ->
                        // A concurrent profile change can retry this update. Filter the page
                        // against the state being committed and never reuse an earlier snapshot.
                        if (cur.plex.homeSessionLocked || !isCurrent()) return@update cur
                        cur.copy(plex = cur.plex.publish(result, cur).loading(false))
                    }
                }.onFailure { fail(ctx.scrubErrorMessage(it.message, VmStringKey.VOD_ERR_LOAD_FAILED)) }
            } finally {
                clearLoading()
            }
        }
        job.invokeOnCompletion { clearLoading() }
        if (detail) detailJob = job else browseJob = job
    }

    private fun PlexMediaItem.inheriting(rating: String?, section: String) = copy(
        contentRating = ParentalGate.effectiveItemRating(contentRating, rating),
        librarySectionTitle = librarySectionTitle.ifBlank { section },
    )

    private fun visibleChildren(children: List<PlexMediaItem>, parent: PlexMediaItem?, state: MainUiState) = children
        .map { it.inheriting(parent?.contentRating, parent?.librarySectionTitle.orEmpty()) }
        .filter { ctx.allowsCategory(it.librarySectionTitle, state, it.contentRating) }

    private fun visibleHomeRows(
        state: MainUiState,
        hubs: List<PlexHub>,
        history: List<PlexMediaItem>,
    ): List<PlexHub> {
        fun visible(item: PlexMediaItem) = ctx.allowsCategory(item.librarySectionTitle, state, item.contentRating)
        val filtered = hubs.mapNotNull { hub ->
            val items = hub.items.filter(::visible)
            if (items.isEmpty()) null else hub.copy(items = items)
        }
        return buildPlexHomeRows(filtered, history.filter(::visible))
    }

    // The visible Home composition owns the socket. Refresh with the active user's
    // credentials instead of applying positions or titles from other sessions.
    suspend fun observeVisibleHome() = coroutineScope {
        val initial = ctx.ui.value
        val endpoint = ctx.activeEndpoint ?: return@coroutineScope
        val generation = ctx.plexSessionGen.get()
        fun stillVisible(): Boolean {
            val current = ctx.ui.value
            return current.isHostForeground && current.isHostWindowVisible && !current.singlePlayer.isSinglePlayerOpen &&
                current.plex.selectedSectionKey == null && current.plex.searchQuery.isBlank() &&
                !current.isProfileSelectionRequired && !current.plex.homeSessionLocked &&
                current.activeProfile.id == initial.activeProfile.id &&
                current.plex.activeHomeUserUuid == initial.plex.activeHomeUserUuid &&
                current.plex.serverMachineId == initial.plex.serverMachineId &&
                ctx.activeEndpoint?.baseUrl == endpoint.baseUrl && ctx.plexSessionGen.get() == generation &&
                ctx.isPlexModuleEnabled(current)
        }
        if (!stillVisible()) return@coroutineScope
        val changes = Channel<Unit>(Channel.CONFLATED)
        val client = ctx.getOrCreateClient()
        val listener = launch(ctx.ioDispatcher) {
            var retry = SSE_INITIAL_RETRY_MS
            while (isActive && stillVisible()) {
                val cfg = runSuspendCatching { ctx.secretStore.getPlexConfig() }.getOrNull() ?: break
                if (!ctx.isUsableRoute(cfg, endpoint.baseUrl) || ctx.isPlexSessionLocked(cfg) ||
                    cfg.activeHomeUserUuid != initial.plex.activeHomeUserUuid ||
                    cfg.serverMachineId != endpoint.machineIdentifier || !stillVisible()
                ) {
                    break
                }
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) break
                val startedClockMs = ctx.clock()
                val startedElapsedMs = ctx.platform.elapsedRealtime()
                val streamResult = runSuspendCatching {
                    client.observeRemoteStops(
                        baseUrl = endpoint.baseUrl,
                        token = token,
                        clientId = cfg.clientIdentifier,
                        onConnected = { ctx.sseHealthy = true },
                    ) {
                        changes.trySend(Unit)
                    }
                }
                ctx.sseHealthy = false
                if (streamResult.exceptionOrNull() is CancellationException) {
                    throw streamResult.exceptionOrNull()!!
                }
                // P2-13: reset exponential backoff when an SSE connection stayed healthy > 30s.
                val elapsedByClock = (ctx.clock() - startedClockMs).coerceAtLeast(0L)
                val elapsedByMonotonic = (ctx.platform.elapsedRealtime() - startedElapsedMs).coerceAtLeast(0L)
                if (maxOf(elapsedByClock, elapsedByMonotonic) > SSE_HEALTHY_RESET_MS) {
                    retry = SSE_INITIAL_RETRY_MS
                }
                delay(retry)
                retry = (retry * 2).coerceAtMost(SSE_MAX_RETRY_MS)
            }
        }
        try {
            while (isActive && stillVisible()) {
                val waitTtlMs = if (ctx.sseHealthy) {
                    PlexControllerContext.HOME_ACTIVITY_TTL_SSE_HEALTHY_MS
                } else {
                    PlexControllerContext.HOME_ACTIVITY_TTL_MS
                }
                val event = withTimeoutOrNull(waitTtlMs) { changes.receive() } != null
                if (event) {
                    delay(1_000)
                    changes.tryReceive()
                }
                if (!stillVisible()) break
                if (event) ctx.homeRevision.incrementAndGet()
                if (ctx.plexHomeStale) loadHomeHubs(forceRefresh = false)
            }
        } finally {
            ctx.sseHealthy = false
            listener.cancel()
            changes.close()
        }
    }

    internal suspend fun fetchEpisodeSeasonQueueAsync(parentRatingKey: String): List<PlexMediaItem> {
        val cleanKey = parentRatingKey.trim()
        if (cleanKey.isEmpty()) return emptyList()
        val st = ctx.ui.value
        val ep = ctx.activeEndpoint ?: return emptyList()
        if (!ctx.isPlexModuleEnabled(st) || st.plex.homeSessionLocked) return emptyList()
        val cfg = runSuspendCatching { ctx.secretStore.getPlexConfig() }.getOrNull() ?: return emptyList()
        val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
        if (token.isBlank()) return emptyList()
        val plexClient = ctx.getOrCreateClient()
        return runSuspendCatching {
            plexClient.fetchChildren(
                baseUrl = ep.baseUrl,
                token = token,
                clientIdentifier = cfg.clientIdentifier,
                ratingKey = cleanKey,
            )
        }.getOrDefault(emptyList())
    }

    fun loadHomeHubs(forceRefresh: Boolean = false) {
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!ctx.isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        if (!forceRefresh && st.plex.isLoadingHome) return
        val myHomeSeq = ctx.homeLoadSeq.incrementAndGet()
        // P1-22: Home refresh owns its own homeLoadJob so it never leaks or cancels browseJob.
        homeLoadJob?.cancel()
        val requestedRevision = ctx.homeRevision.get()
        val refreshActivity = forceRefresh || ctx.plexHomeStale
        val sessionGen = ctx.plexSessionGen.get()
        val plexClient = ctx.getOrCreateClient()
        fun canPublish(current: MainUiState): Boolean {
            if (ctx.homeLoadSeq.get() != myHomeSeq || ctx.plexSessionGen.get() != sessionGen ||
                current.activeProfile.id != st.activeProfile.id || current.plex.homeSessionLocked ||
                !ctx.isPlexModuleEnabled(current)
            ) {
                return false
            }
            val rules = ParentalGate.effectiveRules(current.parent, current.activeProfile)
            return !rules.restricted || !rules.lockReplays
        }
        ctx.ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    isLoadingHome = true,
                    errorMessage = if (cur.plex.selectedSectionKey == null) null else cur.plex.errorMessage,
                ),
            )
        }
        val job = ctx.scope.launch {
            try {
                val pair = router.requireReachableEndpoint()
                if (pair == null) {
                    if (canPublish(ctx.ui.value)) {
                        ctx.ui.update { cur ->
                            if (!canPublish(cur)) return@update cur
                            cur.copy(
                                plex = cur.plex.copy(
                                    isLoadingHome = false,
                                    errorMessage = ctx.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE),
                                ),
                            )
                        }
                    }
                    return@launch
                }
                val (cfg, ep) = pair
                val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
                if (token.isBlank()) {
                    if (ctx.plexSessionGen.get() == sessionGen && ctx.isPlexModuleEnabled()) {
                        ctx.lockHomeForMissingToken(sessionGen, cfg)
                    }
                    return@launch
                }
                val res = withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        if (forceRefresh) plexClient.clearCache()
                        router.executeWithRouteRetry(ep) { activeEp ->
                            SyncRequests.run {
                                val sections = plexClient.fetchSections(
                                    baseUrl = activeEp.baseUrl,
                                    token = token,
                                    clientIdentifier = cfg.clientIdentifier,
                                    forceRefresh = forceRefresh,
                                )
                                coroutineScope {
                                    val history = async {
                                        plexClient.fetchWatchHistory(
                                            baseUrl = activeEp.baseUrl,
                                            token = token,
                                            clientIdentifier = cfg.clientIdentifier,
                                            sections = sections.filter { ctx.allowsCategory(it.title, st) },
                                        )
                                    }
                                    val hubs = plexClient.fetchHomeHubs(
                                        baseUrl = activeEp.baseUrl,
                                        token = token,
                                        clientIdentifier = cfg.clientIdentifier,
                                        forceRefresh = refreshActivity,
                                    )
                                    // Avoid blocking a cold start on slow history sections.
                                    // Publish once on a fast connection, then enrich only if needed.
                                    val recent = withTimeoutOrNull(HISTORY_GRACE_MS) { history.await() }
                                    if (recent == null && st.plex.hubs.isEmpty()) {
                                        ctx.ui.update { cur ->
                                            if (!canPublish(cur) || cur.plex.hubs.isNotEmpty()) return@update cur
                                            cur.copy(
                                                plex = cur.plex.copy(
                                                    sections = sections.filter { ctx.allowsCategory(it.title, cur) },
                                                    hubs = visibleHomeRows(cur, hubs, emptyList()),
                                                ),
                                            )
                                        }
                                    }
                                    Triple(sections, hubs, recent ?: history.await())
                                }
                            }
                        }
                    }
                }
                val postSt = ctx.ui.value
                if (!canPublish(postSt)) return@launch
                res.onSuccess { (usedEp, data) ->
                    val (sections, hubs, history) = data
                    val allowedSections = sections.filter { ctx.allowsCategory(it.title, postSt) }
                    val allowedHubs = visibleHomeRows(postSt, hubs, history)
                    val continueItems = allowedHubs.firstOrNull { it.hubIdentifier == PLEX_CONTINUE_WATCHING_HUB_ID }
                        ?.items.orEmpty()
                    ctx.loadedHomeRevision.set(requestedRevision)
                    ctx.homeLoadedAtMs.set(ctx.clock())
                    ctx.platform.publishWatchNext(continueItems, cfg, usedEp.baseUrl)
                    var published = false
                    ctx.ui.update { cur ->
                        if (!canPublish(cur)) {
                            published = false
                            return@update cur
                        }
                        published = true
                        cur.copy(
                            plex = cur.plex.copy(
                                isLoadingHome = false,
                                sections = allowedSections,
                                hubs = allowedHubs,
                                errorMessage = if (cur.plex.selectedSectionKey == null) null else cur.plex.errorMessage,
                            ),
                        )
                    }
                    if (!published) return@onSuccess
                    // PU-R5: Do not stamp smart-download throttle timestamp while on Relay, where smart downloads are skipped.
                    if (usedEp.tier != PlexRouteTier.RELAY) {
                        val nowMs = ctx.clock()
                        val lastSmartSync = ctx.lastHomeSmartDownloadSyncAtMs.get()
                        if (forceRefresh || lastSmartSync == 0L || (nowMs - lastSmartSync) >= PlexControllerContext.HOME_SMART_DOWNLOAD_THROTTLE_MS) {
                            ctx.lastHomeSmartDownloadSyncAtMs.set(nowMs)
                            ctx.onSmartDownloadSyncRequested?.invoke(cfg, usedEp.baseUrl, usedEp.tier)
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ctx.ui.update { cur ->
                        if (!canPublish(cur)) return@update cur
                        cur.copy(
                            plex = cur.plex.copy(
                                isLoadingHome = false,
                                errorMessage = ctx.scrubErrorMessage(err.message, VmStringKey.VOD_ERR_LOAD_FAILED),
                            ),
                        )
                    }
                }
            } finally {
                if (ctx.homeLoadSeq.get() == myHomeSeq) {
                    ctx.ui.update { cur ->
                        if (!cur.plex.isLoadingHome) cur
                        else cur.copy(plex = cur.plex.copy(isLoadingHome = false))
                    }
                }
            }
        }
        job.invokeOnCompletion {
            if (ctx.homeLoadSeq.get() == myHomeSeq) {
                ctx.ui.update { cur ->
                    if (!cur.plex.isLoadingHome) cur
                    else cur.copy(plex = cur.plex.copy(isLoadingHome = false))
                }
            }
        }
        homeLoadJob = job
    }

    fun selectSection(sectionKey: String?) {
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!ctx.isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        if (sectionKey == null) {
            if (st.plex.isLoadingHome && st.plex.selectedSectionKey == null) return
            ctx.browseLoadSeq.incrementAndGet()
            browseJob?.cancel()
            browseJob = null
            ctx.ui.update { cur ->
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
            if (st.plex.hubs.isEmpty() || ctx.plexHomeStale) loadHomeHubs(forceRefresh = false)
            return
        }
        val baseSection = PlexCollectionRoute.section(sectionKey)
        val target = st.plex.sections.firstOrNull { it.key == baseSection }
        if (baseSection != null && sectionKey != baseSection && target == null) return
        if (target != null && !ctx.allowsCategory(target.title, st)) return
        ctx.ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    selectedSectionKey = sectionKey,
                    searchQuery = "",
                    searchResults = emptyList(),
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
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!ctx.isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        val clampedLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        launchLoad(
            detail = false,
            request = {
                client.fetchSectionListing(
                    baseUrl = baseUrl,
                    token = token,
                    clientIdentifier = clientId,
                    sectionKey = sectionKey,
                    start = safeOffset,
                    size = clampedLimit,
                )
            },
            publish = { page, state ->
                val section = state.plex.sections.firstOrNull { it.key == PlexCollectionRoute.section(sectionKey) }
                val allowed = page.items.mapNotNull { item ->
                    val title = item.librarySectionTitle.ifBlank { section?.title.orEmpty() }
                    if (!ctx.allowsCategory(title, state, item.contentRating)) return@mapNotNull null
                    if (PlexCollectionRoute.isIndex(sectionKey) && !item.type.equals("collection", true)) return@mapNotNull null
                    if (PlexCollectionRoute.isMembers(sectionKey) &&
                        item.type.lowercase() !in setOf("movie", "show", "season", "episode")
                    ) {
                        return@mapNotNull null
                    }
                    if (section == null || (item.librarySectionTitle.isNotBlank() && item.librarySectionId.isNotBlank())) item
                    else item.copy(librarySectionTitle = title, librarySectionId = item.librarySectionId.ifBlank { section.key })
                }
                copy(
                    sectionItems = if (append) (sectionItems + allowed).distinctBy { it.ratingKey } else allowed,
                    sectionHasMore = page.hasMore,
                    sectionNextOffset = page.nextOffset,
                    errorMessage = null,
                )
            },
        )
    }

    fun loadChildren(ratingKey: String) {
        val st = ctx.ui.value
        val cleanKey = ratingKey.trim()
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (cleanKey.isEmpty() || !ctx.isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked) return
        if (effRules.restricted && effRules.lockReplays) return
        launchLoad(
            detail = true,
            request = { client.fetchChildren(baseUrl, token, clientId, cleanKey) },
            publish = { children, state -> copy(detailChildren = visibleChildren(children, detailItem, state)) },
        )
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
        val st = ctx.ui.value
        val residentAncestor = findResidentAncestor(item, st)
        val inheritedRating = ParentalGate.effectiveItemRating(
            item.contentRating,
            residentAncestor?.contentRating,
        )
        val inheritedSection = item.librarySectionTitle.ifBlank { residentAncestor?.librarySectionTitle.orEmpty() }
        if (!ctx.isPlexModuleEnabled(st) ||
            !st.plex.isConfigured ||
            st.plex.homeSessionLocked ||
            !ctx.allowsCategory(inheritedSection, st, inheritedRating)
        ) {
            return
        }
        if (item.type.equals("collection", ignoreCase = true)) {
            val origin = st.plex.selectedSectionKey.takeIf { st.plex.searchQuery.isBlank() }
            val route = PlexCollectionRoute.members(origin, item.ratingKey) ?: return
            selectSection(route)
            return
        }
        val normalizedItem = item.inheriting(inheritedRating, inheritedSection)
        ctx.ui.update { cur ->
            cur.copy(
                plex = cur.plex.copy(
                    detailItem = normalizedItem,
                    detailChildren = emptyList(),
                    isLoadingDetail = true,
                ),
            )
        }
        fun hasChildren(candidate: PlexMediaItem) = candidate.type.lowercase() in setOf("show", "season")
        launchLoad(
            detail = true,
            request = {
                coroutineScope {
                    suspend fun children() = client.fetchChildren(baseUrl, token, clientId, normalizedItem.ratingKey)
                    val early = if (hasChildren(normalizedItem)) async { children() } else null
                    var fullItem = client.fetchMetadataDetail(baseUrl, token, clientId, normalizedItem.ratingKey, forceRefresh = true)
                        ?.inheriting(normalizedItem.contentRating, normalizedItem.librarySectionTitle)
                        ?: normalizedItem
                    val ancestorKey = fullItem.grandparentRatingKey.ifBlank { fullItem.parentRatingKey }
                    if (fullItem.contentRating.isBlank() && ancestorKey.isNotBlank() && ancestorKey != fullItem.ratingKey) {
                        runSuspendCatching {
                            client.fetchMetadataDetail(baseUrl, token, clientId, ancestorKey, forceRefresh = false)
                        }.getOrNull()?.let { fullItem = fullItem.inheriting(it.contentRating, it.librarySectionTitle) }
                    }
                    fullItem to if (hasChildren(fullItem)) early?.await() ?: children() else emptyList()
                }
            },
            publish = { (fullItem, children), state ->
                when {
                    detailItem?.ratingKey != normalizedItem.ratingKey -> this
                    !ctx.allowsCategory(fullItem.librarySectionTitle, state, fullItem.contentRating) ->
                        copy(detailItem = null, detailChildren = emptyList())
                    else -> copy(detailItem = fullItem, detailChildren = visibleChildren(children, fullItem, state))
                }
            },
        )
    }

    suspend fun openDeepLinkItem(
        serverMachineId: String,
        ratingKey: String,
        parentalRules: ParentRules,
        onReady: (PlexMediaItem) -> Unit,
    ) {
        val st = ctx.ui.value
        if (!ctx.isPlexModuleEnabled(st) || (parentalRules.restricted && parentalRules.lockReplays)) return
        val session = ctx.plexSessionGen.get()
        fun current(): Boolean {
            val now = ctx.ui.value
            return ctx.plexSessionGen.get() == session && ctx.isPlexModuleEnabled(now) && !now.plex.homeSessionLocked &&
                now.activeProfile == st.activeProfile && now.parent == st.parent &&
                now.plex.serverMachineId == st.plex.serverMachineId && now.plex.activeHomeUserUuid == st.plex.activeHomeUserUuid
        }
        if (!current()) return
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return
        val cfg = withContext(ctx.ioDispatcher) { runCatching { ctx.secretStore.getPlexConfig() }.getOrDefault(PlexConfig()) }
        val cleanServer = serverMachineId.trim()
        if (cleanServer.isNotEmpty() && cfg.serverMachineId.isNotEmpty() && cleanServer != cfg.serverMachineId) {
            return
        }

        val profileId = st.activeProfile.id
        val effectiveServerId = cleanServer.ifBlank { cfg.serverMachineId }
        val offlineDl = withContext(ctx.ioDispatcher) {
            listOf("plex_episode", "plex_movie").firstNotNullOfOrNull { kind ->
                VodDownloadManager.findScopedPlexDownload(
                    candidates = ctx.db.vodDownloadDao().findAllByItem(kind, cleanKey, profileId)
                        .filter { it.status == VodDownloadEntity.STATUS_COMPLETED && it.localPath.isNotBlank() },
                    serverMachineId = effectiveServerId,
                    plexUserUuid = cfg.activeHomeUserUuid,
                )
            }
        }

        val pair = if (cfg.isConfigured && !st.plex.homeSessionLocked) router.requireReachableEndpoint() else null
        if (!current()) return
        val remoteItem = if (pair != null) {
            val (latestCfg, ep) = pair
            if (latestCfg.serverMachineId != cfg.serverMachineId || latestCfg.activeHomeUserUuid != cfg.activeHomeUserUuid) return
            val token = latestCfg.effectiveTokenForUser(strict = latestCfg.hasTrackedHomeUsers)
            if (token.isNotBlank()) {
                val plexClient = ctx.getOrCreateClient()
                withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        val (usedEp, fetched) = router.executeWithRouteRetry(ep) { activeEp ->
                            plexClient.fetchMetadataDetail(
                                baseUrl = activeEp.baseUrl,
                                token = token,
                                clientIdentifier = latestCfg.clientIdentifier,
                                ratingKey = cleanKey,
                                forceRefresh = true,
                            )
                        }
                        var item = fetched ?: return@runSuspendCatching null
                        if (item.contentRating.isBlank()) {
                            val ancestorKeys = listOf(item.grandparentRatingKey.trim(), item.parentRatingKey.trim())
                                .filter { it.isNotEmpty() && it != item.ratingKey }
                                .distinct()
                            for (ancestorKey in ancestorKeys) {
                                val ancestor = runSuspendCatching {
                                    plexClient.fetchMetadataDetail(
                                        baseUrl = usedEp.baseUrl,
                                        token = token,
                                        clientIdentifier = latestCfg.clientIdentifier,
                                        ratingKey = ancestorKey,
                                        forceRefresh = false,
                                    )
                                }.getOrNull()
                                if (ancestor != null) {
                                    item = item.inheriting(ancestor.contentRating, ancestor.librarySectionTitle)
                                    if (item.contentRating.isNotBlank()) break
                                }
                            }
                        }
                        item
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

        if (!current()) return
        if (resolved == null) {
            ctx.showToast(ctx.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE))
            return
        }
        val curSt = ctx.ui.value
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
        withContext(ctx.mainImmediate) {
            if (current()) onReady(resolved)
        }
    }

    fun dismissDetail() {
        ctx.detailLoadSeq.incrementAndGet()
        detailJob?.cancel()
        detailJob = null
        ctx.ui.update { cur ->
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
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!ctx.isPlexModuleEnabled(st) || !st.plex.isConfigured || st.plex.homeSessionLocked || (effRules.restricted && effRules.lockReplays)) return
        ctx.ui.update { cur -> cur.copy(plex = cur.plex.copy(searchQuery = query)) }
        val clean = query.trim()
        if (clean.isEmpty()) {
            ctx.browseLoadSeq.incrementAndGet()
            browseJob?.cancel()
            browseJob = null
            ctx.ui.update { cur -> cur.copy(plex = cur.plex.copy(searchResults = emptyList(), isLoadingItems = false)) }
            return
        }
        launchLoad(
            detail = false,
            ready = {
                delay(searchDebounceMs)
                val current = ctx.ui.value
                val rules = ParentalGate.effectiveRules(current.parent, current.activeProfile)
                !current.plex.homeSessionLocked && !(rules.restricted && rules.lockReplays)
            },
            request = { client.search(baseUrl, token, clientId, clean) },
            publish = { results, state ->
                copy(
                    searchResults = results.filter { ctx.allowsCategory(it.librarySectionTitle, state, it.contentRating) },
                    errorMessage = null,
                )
            },
        )
    }

    companion object {
        private const val HISTORY_GRACE_MS = 250L
        internal const val DEFAULT_SEARCH_DEBOUNCE_MS = 250L
        internal const val SSE_INITIAL_RETRY_MS = 5_000L
        internal const val SSE_MAX_RETRY_MS = 120_000L
        internal const val SSE_HEALTHY_RESET_MS = 30_000L
    }
}
