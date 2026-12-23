package com.dialbird.app.vm.jellyfin

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinItemsPage
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Handles Jellyfin Home feed loading, library view browsing/paging, debounced search,
 * and fail-closed item detail/seasons/episodes loading.
 */
internal class JellyfinLibraryDelegate(
    private val ctx: JellyfinControllerContext,
) {
    // Home owns its own job so a search or library selection never cancels it, or the reverse.
    private var jellyfinHomeJob: Job? = null
    private var jellyfinBrowseJob: Job? = null
    private var jellyfinDetailJob: Job? = null
    private val homeLoadGen = VmAtomicLong(0L)
    private val browseLoadGen = VmAtomicLong(0L)
    // Negative cursors denote exhausted views. Keep independent offsets since
    // servers may return fewer rows than requested in just one library.
    private var libraryCursors = emptyMap<String, Int>()
    private val detailLoadGen = VmAtomicLong(0L)

    internal var searchDebounceMs: Long = DEFAULT_SEARCH_DEBOUNCE_MS

    fun cancelAllJobs() {
        jellyfinHomeJob?.cancel()
        jellyfinHomeJob = null
        jellyfinBrowseJob?.cancel()
        jellyfinBrowseJob = null
        jellyfinDetailJob?.cancel()
        jellyfinDetailJob = null
    }

    fun invalidateBrowseForRestriction() {
        cancelAllJobs()
        ctx.jellyfinSessionGen.incrementAndGet()
        ctx.jellyfinHomeStale = true
        // Clear the flag now: the cancelled job may still be unwinding, and a reload that
        // sees isLoadingHome would be skipped.
        clearLoadingHomeIfCurrent(homeLoadGen.incrementAndGet())
    }

    fun resolveJellyfinViewName(item: JellyfinItem, st: MainUiState): String =
        item.libraryViewName
            .ifBlank { st.jellyfin.selectedDetailItem?.takeIf { it.id == item.id || it.id == item.seriesId }?.libraryViewName.orEmpty() }
            .ifBlank { st.jellyfin.views.firstOrNull { it.id == st.jellyfin.selectedViewId }?.name.orEmpty() }
            .ifBlank { if (st.jellyfin.views.size == 1) st.jellyfin.views[0].name else "" }

    private fun clearLoadingHomeIfCurrent(loadGen: Long) {
        if (homeLoadGen.get() == loadGen) {
            ctx.ui.update { cur ->
                if (cur.jellyfin.isLoadingHome) {
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = false))
                } else {
                    cur
                }
            }
        }
    }

    fun loadJellyfinHome(forceRefresh: Boolean = false) {
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
        if (!forceRefresh && st.jellyfin.isLoadingHome) return
        val loadGen = homeLoadGen.incrementAndGet()
        jellyfinHomeJob?.cancel()
        val browseGenAtStart = browseLoadGen.get()
        val sessionGen = ctx.jellyfinSessionGen.get()
        val client = ctx.getOrCreateJellyfinClient()
        ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingHome = true, homeError = null)) }
        val job = ctx.scope.launch {
            try {
                val res = withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        val cfg = ctx.secretStore.getJellyfinConfig()
                        if (!cfg.isConfigured) throw IllegalStateException(ctx.str(VmStringKey.JELLYFIN_NOT_CONNECTED))
                        val curSt = ctx.ui.value
                        val curRules = ParentalGate.effectiveRules(curSt.parent, curSt.activeProfile)
                        val curProfile = curSt.activeProfile
                        if (ctx.jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                            ctx.syncJellyfinArtworkAuth(cfg)
                        }
                        if (forceRefresh) client.clearCache()
                        SyncRequests.run {
                            client.fetchHomeFeedAsync(
                                config = cfg,
                                deviceName = ctx.jellyfinDeviceName(),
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
                val postHomeSt = ctx.ui.value
                val postRules = ParentalGate.effectiveRules(postHomeSt.parent, postHomeSt.activeProfile)
                if (homeLoadGen.get() != loadGen ||
                    ctx.jellyfinSessionGen.get() != sessionGen ||
                    !postHomeSt.jellyfin.isConfigured ||
                    (postRules.restricted && postRules.lockReplays)
                ) {
                    return@launch
                }
                res.onSuccess { feed ->
                    ctx.jellyfinHomeStale = false
                    val allowedViews = feed.views.filter { ctx.allowsViewOrItem(it.name, postHomeSt) }
                    val suppressedByPostFilter = allowedViews.size < feed.views.size
                    val allowHomeItem: (JellyfinItem) -> Boolean = { item ->
                        !suppressedByPostFilter && ctx.allowsViewOrItem(item.libraryViewName, postHomeSt, item.officialRating)
                    }
                    ctx.ui.update { cur ->
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                isLoadingHome = false,
                                homeError = null,
                                views = allowedViews,
                                selectedViewId = cur.jellyfin.selectedViewId?.takeIf { id -> allowedViews.any { it.id == id } },
                                resumeItems = feed.resumeItems.filter(allowHomeItem),
                                nextUpItems = feed.nextUpItems.filter(allowHomeItem),
                                latestItems = feed.latestItems.filter(allowHomeItem),
                            ),
                        )
                    }
                    val current = ctx.ui.value.jellyfin
                    val selectedViewId = current.selectedViewId
                    val hasGroupGate = (postRules.restricted && postRules.groups.isNotEmpty()) ||
                        !postHomeSt.activeProfile.allowedGroupsJson.isNullOrBlank()
                    if (selectedViewId != null) {
                        // A browse that started after this load is already current.
                        if (browseLoadGen.get() == browseGenAtStart) selectJellyfinView(selectedViewId)
                    } else if (hasGroupGate && postHomeSt.jellyfin.views.isEmpty() && current.searchQuery.isNotBlank()) {
                        // A gated search cannot run until the allowed libraries are known.
                        updateJellyfinSearchQuery(current.searchQuery)
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    ctx.ui.update { cur ->
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                isLoadingHome = false,
                                homeError = ctx.scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_LOAD_FAILED),
                            ),
                        )
                    }
                }
            } finally {
                clearLoadingHomeIfCurrent(loadGen)
            }
        }
        job.invokeOnCompletion { clearLoadingHomeIfCurrent(loadGen) }
        jellyfinHomeJob = job
    }

    private fun reloadHomeIfNeeded() {
        if (ctx.ui.value.jellyfin.views.isEmpty() || ctx.jellyfinHomeStale) loadJellyfinHome(false)
    }

    fun selectJellyfinView(viewId: String?) {
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
        if (viewId == null) {
            browseLoadGen.incrementAndGet()
            jellyfinBrowseJob?.cancel()
            jellyfinBrowseJob = null
            libraryCursors = emptyMap()
            ctx.ui.update { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        selectedViewId = null,
                        isLoadingItems = false,
                        homeError = null,
                        searchQuery = "",
                        browseItems = emptyList(),
                        browseTotalCount = 0,
                        browseNextStartIndex = 0,
                        browseHasMore = false,
                    ),
                )
            }
            reloadHomeIfNeeded()
            return
        }
        val targetView = st.jellyfin.views.firstOrNull { it.id == viewId }
        val hasGroupGate = (effRules.restricted && effRules.groups.isNotEmpty()) ||
            !st.activeProfile.allowedGroupsJson.isNullOrBlank()
        if (hasGroupGate && (targetView == null || !ctx.allowsViewOrItem(targetView.name, st))) {
            return
        }
        ctx.ui.update { cur ->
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
        fetchJellyfinBrowseItemsInternal(viewId, startIndex = 0, searchTerm = ctx.ui.value.jellyfin.searchQuery, append = false)
    }

    fun updateJellyfinSearchQuery(query: String) {
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
        ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(searchQuery = query)) }
        val clean = query.trim()
        if (clean.isEmpty() && st.jellyfin.selectedViewId == null) {
            browseLoadGen.incrementAndGet()
            jellyfinBrowseJob?.cancel()
            jellyfinBrowseJob = null
            ctx.ui.update { cur ->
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
            reloadHomeIfNeeded()
            return
        }
        val targetParentId = st.jellyfin.selectedViewId ?: "*"
        if (targetParentId == "*" && effRules.restricted && effRules.groups.isNotEmpty()) {
            val anyAllowed = st.jellyfin.views.any { ParentalGate.allowsVodCategory(it.name, effRules) }
            if (!anyAllowed) {
                browseLoadGen.incrementAndGet()
                jellyfinBrowseJob?.cancel()
                jellyfinBrowseJob = null
                ctx.ui.update { cur ->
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
        ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = true)) }
        fetchJellyfinBrowseItemsInternal(
            parentId = targetParentId,
            startIndex = 0,
            searchTerm = clean,
            append = false,
            debounceMs = if (clean.isEmpty()) 0L else searchDebounceMs,
        )
    }

    fun loadMoreJellyfinBrowseItems() {
        val st = ctx.ui.value
        val jf = st.jellyfin
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!jf.isConfigured || (effRules.restricted && effRules.lockReplays) || jf.isLoadingItems || !jf.browseHasMore) return
        ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = true)) }
        fetchJellyfinBrowseItemsInternal(jf.selectedViewId ?: "*", startIndex = jf.browseNextStartIndex, searchTerm = jf.searchQuery, append = true)
    }

    fun retryActiveJellyfinView() {
        val st = ctx.ui.value
        val effRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        if (!st.jellyfin.isConfigured || (effRules.restricted && effRules.lockReplays)) return
        val jf = st.jellyfin
        val cleanQuery = jf.searchQuery.trim()
        if (jf.selectedViewId != null || cleanQuery.isNotEmpty()) {
            val targetParentId = jf.selectedViewId ?: "*"
            ctx.ui.update { cur ->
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
            ctx.ui.update { cur ->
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
            ctx.ui.update { cur ->
                if (cur.jellyfin.isLoadingDetail) {
                    cur.copy(jellyfin = cur.jellyfin.copy(isLoadingDetail = false))
                } else {
                    cur
                }
            }
        }
    }

    private fun fetchJellyfinBrowseItemsInternal(
        parentId: String,
        startIndex: Int,
        searchTerm: String,
        append: Boolean,
        debounceMs: Long = 0L,
    ) {
        val initialSt = ctx.ui.value
        val initialRules = ParentalGate.effectiveRules(initialSt.parent, initialSt.activeProfile)
        val knownViews = initialSt.jellyfin.views
        val initialGroupGate = (initialRules.restricted && initialRules.groups.isNotEmpty()) ||
            !initialSt.activeProfile.allowedGroupsJson.isNullOrBlank()
        if (initialGroupGate) {
            if (parentId == "*") {
                val allowedViews = knownViews.filter { ctx.allowsViewOrItem(it.name, initialSt) }
                if (searchTerm.isBlank() || allowedViews.isEmpty()) {
                    ctx.ui.update { cur ->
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
                if (targetView == null || !ctx.allowsViewOrItem(targetView.name, initialSt)) {
                    ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingItems = false, browseHasMore = false)) }
                    return
                }
            }
        }
        val loadGen = browseLoadGen.incrementAndGet()
        jellyfinBrowseJob?.cancel()
        val sessionGen = ctx.jellyfinSessionGen.get()
        val job = ctx.scope.launch {
            try {
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                val preFetchSt = ctx.ui.value
                val preFetchRules = ParentalGate.effectiveRules(preFetchSt.parent, preFetchSt.activeProfile)
                if (browseLoadGen.get() != loadGen ||
                    ctx.jellyfinSessionGen.get() != sessionGen ||
                    !preFetchSt.jellyfin.isConfigured ||
                    (preFetchRules.restricted && preFetchRules.lockReplays)
                ) {
                    return@launch
                }
                val client = ctx.getOrCreateJellyfinClient()
                val offsets = (if (append) libraryCursors else emptyMap()).toMutableMap()
                var cursorStart = startIndex
                var pagesScanned = 0
                var lastPage: JellyfinItemsPage? = null
                var allowedItems: List<JellyfinItem> = emptyList()
                var failure: Throwable? = null
                while (pagesScanned < MAX_EMPTY_FILTERED_PAGES) {
                    val iterPreSt = ctx.ui.value
                    val iterPreRules = ParentalGate.effectiveRules(iterPreSt.parent, iterPreSt.activeProfile)
                    if (browseLoadGen.get() != loadGen ||
                        ctx.jellyfinSessionGen.get() != sessionGen ||
                        !iterPreSt.jellyfin.isConfigured ||
                        (iterPreRules.restricted && iterPreRules.lockReplays)
                    ) {
                        return@launch
                    }
                    val pageStart = cursorStart
                    var scopedFailure: Throwable? = null
                    val res = withContext(ctx.ioDispatcher) {
                        runSuspendCatching {
                            val cfg = ctx.secretStore.getJellyfinConfig()
                            val curSt = ctx.ui.value
                            val curRules = ParentalGate.effectiveRules(curSt.parent, curSt.activeProfile)
                            val curViews = curSt.jellyfin.views
                            val hasGroupGate = (curRules.restricted && curRules.groups.isNotEmpty()) ||
                                !curSt.activeProfile.allowedGroupsJson.isNullOrBlank()
                            if (pagesScanned == 0 && cfg.isConfigured && ctx.jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                                ctx.syncJellyfinArtworkAuth(cfg)
                            }
                            SyncRequests.run {
                                if (parentId == "*" && hasGroupGate) {
                                    val allowedViews = curViews.filter { ctx.allowsViewOrItem(it.name, curSt) }
                                    when {
                                        allowedViews.isEmpty() -> JellyfinItemsPage(emptyList(), 0, 0)
                                        allowedViews.size == 1 -> {
                                            val onlyView = allowedViews[0]
                                            val p = client.fetchLibraryItemsAsync(
                                                config = cfg,
                                                parentId = onlyView.id,
                                                startIndex = pageStart,
                                                limit = 60,
                                                searchTerm = searchTerm,
                                                deviceName = ctx.jellyfinDeviceName(),
                                                collectionType = onlyView.collectionType,
                                            )
                                            p.copy(items = p.items.map { it.copy(libraryViewName = onlyView.name) })
                                        }
                                        else -> {
                                            // Visit new libraries before requesting another page of an
                                            // already scanned one so a ninth view cannot be starved.
                                            val views = allowedViews.filter { (offsets[it.id] ?: 0) >= 0 }
                                                .sortedBy { offsets[it.id] ?: 0 }.take(8)
                                            val limit = (60 / views.size.coerceAtLeast(1)).coerceIn(10, 40)
                                            val sem = Semaphore(4)
                                            val pages = coroutineScope {
                                                views.map { view ->
                                                    async {
                                                        sem.withPermit {
                                                            runSuspendCatching {
                                                                client.fetchLibraryItemsAsync(
                                                                    config = cfg, parentId = view.id,
                                                                    startIndex = offsets[view.id] ?: 0,
                                                                    limit = limit, searchTerm = searchTerm,
                                                                    deviceName = ctx.jellyfinDeviceName(),
                                                                    collectionType = view.collectionType,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }.awaitAll()
                                            }
                                            val combined = mutableListOf<JellyfinItem>()
                                            var raw = 0
                                            for ((view, result) in views.zip(pages)) {
                                                val page = result.getOrNull()
                                                if (page == null) {
                                                    scopedFailure = result.exceptionOrNull()
                                                    offsets[view.id] = -1
                                                    continue
                                                }
                                                val next = (offsets[view.id] ?: 0) + page.rawRowCount
                                                offsets[view.id] = if (page.rawRowCount > 0 && next < page.totalRecordCount) next else -1
                                                raw += page.rawRowCount
                                                combined += page.items.map { it.copy(libraryViewName = view.name) }
                                            }
                                            val more = allowedViews.any { (offsets[it.id] ?: 0) >= 0 }
                                            val consumed = if (more) raw.coerceAtLeast(1) else raw
                                            JellyfinItemsPage(
                                                items = combined.distinctBy { it.id }.sortedBy { it.name.lowercase() },
                                                totalRecordCount = pageStart + consumed + if (more) 1 else 0,
                                                rawRowCount = consumed,
                                            )
                                        }
                                    }
                                } else {
                                    val matchedView = if (parentId == "*") {
                                        if (curViews.size == 1) curViews[0] else null
                                    } else {
                                        curViews.firstOrNull { it.id == parentId }
                                    }
                                    val resolvedViewName = matchedView?.name.orEmpty()
                                    if (hasGroupGate && !ctx.allowsViewOrItem(resolvedViewName, curSt)) {
                                        JellyfinItemsPage(emptyList(), 0, 0)
                                    } else {
                                        val p = client.fetchLibraryItemsAsync(
                                            config = cfg,
                                            parentId = parentId,
                                            startIndex = pageStart,
                                            limit = 60,
                                            searchTerm = searchTerm,
                                            deviceName = ctx.jellyfinDeviceName(),
                                            collectionType = matchedView?.collectionType.orEmpty(),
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
                    val postBrowseSt = ctx.ui.value
                    val postRules = ParentalGate.effectiveRules(postBrowseSt.parent, postBrowseSt.activeProfile)
                    if (browseLoadGen.get() != loadGen ||
                        ctx.jellyfinSessionGen.get() != sessionGen ||
                        !postBrowseSt.jellyfin.isConfigured ||
                        (postRules.restricted && postRules.lockReplays)
                    ) {
                        return@launch
                    }
                    val err = res.exceptionOrNull()
                    if (err != null) {
                        if (err is CancellationException) throw err
                        failure = err
                        break
                    }
                    val page = res.getOrThrow()
                    if (scopedFailure != null) failure = scopedFailure
                    libraryCursors = offsets.toMap()
                    val filtered = page.items.filter { ctx.allowsViewOrItem(it.libraryViewName, postBrowseSt, it.officialRating) }
                    lastPage = page
                    cursorStart = pageStart + page.rawRowCount
                    pagesScanned += 1
                    val pageHasMore = page.rawRowCount > 0 && cursorStart < page.totalRecordCount
                    if (filtered.isNotEmpty() || !pageHasMore) {
                        allowedItems = filtered
                        break
                    }
                }
                val finalPage = lastPage
                val finalErr = failure
                if (finalPage != null) {
                    ctx.ui.update { cur ->
                        val merged = if (append) (cur.jellyfin.browseItems + allowedItems).distinctBy { it.id } else allowedItems
                        val hasMore = finalPage.rawRowCount > 0 && cursorStart < finalPage.totalRecordCount
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                browseItems = merged,
                                browseTotalCount = finalPage.totalRecordCount,
                                browseNextStartIndex = cursorStart,
                                browseHasMore = hasMore,
                                isLoadingItems = false,
                                homeError = when {
                                    finalErr != null -> ctx.scrubErrorMessage(finalErr.message, VmStringKey.JELLYFIN_ERR_LOAD_FAILED)
                                    append -> cur.jellyfin.homeError
                                    else -> null
                                },
                            ),
                        )
                    }
                } else if (finalErr != null) {
                    ctx.ui.update { cur ->
                        cur.copy(
                            jellyfin = cur.jellyfin.copy(
                                isLoadingItems = false,
                                homeError = ctx.scrubErrorMessage(finalErr.message, VmStringKey.JELLYFIN_ERR_LOAD_FAILED),
                            ),
                        )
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

    private fun isSessionRestrictedForUnknownView(state: MainUiState): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        return effRules.restricted || !state.activeProfile.allowedGroupsJson.isNullOrBlank()
    }

    /** The season holding the viewer's resume episode, or else their next-up episode, for [seriesId]. */
    private fun watchedJellyfinSeasonId(seriesId: String, state: MainUiState): String? =
        (
            state.jellyfin.resumeItems.filter { it.seriesId == seriesId }.maxByOrNull { it.lastPlayedEpochMs }
                ?: state.jellyfin.nextUpItems.firstOrNull { it.seriesId == seriesId }
            )?.seasonId

    fun openJellyfinDetail(item: JellyfinItem) {
        val st = ctx.ui.value
        val watchedSeasonId = watchedJellyfinSeasonId(item.id, st)
        val resolvedViewName = resolveJellyfinViewName(item, st)
        val inheritedRating = ParentalGate.effectiveItemRating(item.officialRating, findResidentSeriesRating(item, st))
        if (!st.jellyfin.isConfigured) return
        // P2-17: fail closed before entering isLoadingDetail = true when restricted and view name is unknown.
        if (isSessionRestrictedForUnknownView(st) && resolvedViewName.isBlank()) return
        if (!ctx.allowsViewOrItem(resolvedViewName, st, inheritedRating)) return
        val normalizedItem = if (item.libraryViewName == resolvedViewName && item.officialRating == inheritedRating) {
            item
        } else {
            item.copy(
                libraryViewName = resolvedViewName,
                officialRating = if (item.officialRating.isBlank()) inheritedRating else item.officialRating,
            )
        }
        ctx.ui.update { cur ->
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
        val sessionGen = ctx.jellyfinSessionGen.get()
        val client = ctx.getOrCreateJellyfinClient()
        val job = ctx.scope.launch {
            try {
                val res = withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        val cfg = ctx.secretStore.getJellyfinConfig()
                        val curSt = ctx.ui.value
                        val curRules = ParentalGate.effectiveRules(curSt.parent, curSt.activeProfile)
                        if (cfg.isConfigured && ctx.jellyfinSessionGen.get() == sessionGen && !(curRules.restricted && curRules.lockReplays)) {
                            ctx.syncJellyfinArtworkAuth(cfg)
                        }
                        SyncRequests.run {
                            val rawFullItem = runSuspendCatching {
                                client.fetchItemDetailAsync(cfg, item.id, ctx.jellyfinDeviceName())
                            }.getOrDefault(normalizedItem)
                            val effFullRating = ParentalGate.effectiveItemRating(rawFullItem.officialRating, normalizedItem.officialRating)
                            val effFullView = rawFullItem.libraryViewName.ifBlank { resolvedViewName }
                            val fullItem = if (rawFullItem.libraryViewName == effFullView && rawFullItem.officialRating == effFullRating) {
                                rawFullItem
                            } else {
                                rawFullItem.copy(libraryViewName = effFullView, officialRating = effFullRating)
                            }
                            if (fullItem.type.equals("Series", ignoreCase = true)) {
                                val seasons = client.fetchSeasonsAsync(cfg, fullItem.id, ctx.jellyfinDeviceName())
                                val initialSeason = seasons.firstOrNull { it.id == watchedSeasonId } ?: seasons.firstOrNull()
                                val episodes = client.fetchEpisodesAsync(cfg, fullItem.id, initialSeason?.id.orEmpty(), ctx.jellyfinDeviceName()).map { ep ->
                                    if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                                }
                                Triple(fullItem, seasons, episodes)
                            } else {
                                Triple(fullItem, emptyList(), emptyList())
                            }
                        }
                    }
                }
                val postDetailSt = ctx.ui.value
                if (detailLoadGen.get() != loadGen ||
                    ctx.jellyfinSessionGen.get() != sessionGen ||
                    !postDetailSt.jellyfin.isConfigured ||
                    !ctx.allowsViewOrItem(resolvedViewName, postDetailSt)
                ) {
                    return@launch
                }
                res.onSuccess { (fullItem, seasons, episodes) ->
                    val fullViewName = fullItem.libraryViewName.ifBlank { resolvedViewName }
                    val itemAllowed = !(isSessionRestrictedForUnknownView(postDetailSt) && fullViewName.isBlank()) &&
                        ctx.allowsViewOrItem(fullViewName, postDetailSt, fullItem.officialRating)
                    ctx.ui.update { cur ->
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
                                    selectedSeasonId = (seasons.firstOrNull { it.id == watchedSeasonId } ?: seasons.firstOrNull())?.id,
                                    detailEpisodes = episodes.mapNotNull { ep ->
                                        val effEpView = ep.libraryViewName.ifBlank { fullViewName }
                                        val effEpRating = ParentalGate.effectiveItemRating(ep.officialRating, fullItem.officialRating)
                                        if (!ctx.allowsViewOrItem(effEpView, postDetailSt, effEpRating)) {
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
                    ctx.showToast(ctx.scrubErrorMessage(err.message, VmStringKey.JELLYFIN_ERR_LOAD_FAILED))
                    ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(isLoadingDetail = false)) }
                }
            } finally {
                clearLoadingDetailIfCurrent(loadGen)
            }
        }
        job.invokeOnCompletion { clearLoadingDetailIfCurrent(loadGen) }
        jellyfinDetailJob = job
    }

    fun selectJellyfinSeason(seasonId: String) {
        val st = ctx.ui.value
        val series = st.jellyfin.selectedDetailItem ?: return
        val resolvedViewName = resolveJellyfinViewName(series, st)
        if (!st.jellyfin.isConfigured ||
            (isSessionRestrictedForUnknownView(st) && resolvedViewName.isBlank()) ||
            !ctx.allowsViewOrItem(resolvedViewName, st, series.officialRating)
        ) {
            return
        }
        ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(selectedSeasonId = seasonId, isLoadingDetail = true)) }
        val loadGen = detailLoadGen.incrementAndGet()
        jellyfinDetailJob?.cancel()
        val sessionGen = ctx.jellyfinSessionGen.get()
        val client = ctx.getOrCreateJellyfinClient()
        val job = ctx.scope.launch {
            try {
                val episodeResult = withContext(ctx.ioDispatcher) {
                    runSuspendCatching {
                        val cfg = ctx.secretStore.getJellyfinConfig()
                        SyncRequests.run {
                            client.fetchEpisodesAsync(cfg, series.id, seasonId, ctx.jellyfinDeviceName()).map { ep ->
                                if (ep.libraryViewName.isBlank() && resolvedViewName.isNotBlank()) ep.copy(libraryViewName = resolvedViewName) else ep
                            }
                        }
                    }
                }
                val postSeasonSt = ctx.ui.value
                if (detailLoadGen.get() != loadGen ||
                    ctx.jellyfinSessionGen.get() != sessionGen ||
                    !postSeasonSt.jellyfin.isConfigured ||
                    !ctx.allowsViewOrItem(resolvedViewName, postSeasonSt, series.officialRating)
                ) {
                    return@launch
                }
                val eps = episodeResult.getOrElse { failure ->
                    ctx.ui.update { cur -> cur.copy(jellyfin = cur.jellyfin.copy(
                        selectedSeasonId = st.jellyfin.selectedSeasonId, isLoadingDetail = false,
                    )) }
                    ctx.showToast(ctx.scrubErrorMessage(failure.message, VmStringKey.JELLYFIN_ERR_LOAD_FAILED))
                    return@launch
                }
                val filteredEps = eps.mapNotNull { ep ->
                    val effEpView = ep.libraryViewName.ifBlank { resolvedViewName }
                    val effEpRating = ParentalGate.effectiveItemRating(ep.officialRating, series.officialRating)
                    if (!ctx.allowsViewOrItem(effEpView, postSeasonSt, effEpRating)) {
                        null
                    } else if (ep.libraryViewName == effEpView && ep.officialRating == effEpRating) {
                        ep
                    } else {
                        ep.copy(libraryViewName = effEpView, officialRating = effEpRating)
                    }
                }
                ctx.ui.update { cur ->
                    if (cur.jellyfin.selectedSeasonId == seasonId) {
                        cur.copy(jellyfin = cur.jellyfin.copy(detailEpisodes = filteredEps, isLoadingDetail = false))
                    } else {
                        cur
                    }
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
        ctx.ui.update { cur ->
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

    companion object {
        internal const val DEFAULT_SEARCH_DEBOUNCE_MS = 250L
        internal const val MAX_EMPTY_FILTERED_PAGES = 10
    }
}
