package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * IPTV provider VOD catalogue (Xtream, Stalker, M3U): the lazy repository instance, the enabled
 * toggle, source/kind/category selection, search, paging and the detail sheet. Cross-provider
 * On Demand orchestration (selectOnDemandSource, ensureOnDemandTabLoaded, refreshActiveOnDemand)
 * and starting playback stay in MainViewModel. Moved verbatim from MainViewModel; the IO
 * dispatcher, the repository factory and the enabled-pref write are injectable with production
 * defaults equal to what the VM used.
 */
class IptvVodController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val playback: PlaybackHost,
    private val secretStore: SourceSecretProvider,
    private val strings: Strings,
    /** prefs.edit().putBoolean("iptv_vod_enabled", enabled).apply() */
    private val persistEnabled: (Boolean) -> Unit,
    /** IptvVodRepository(getApplication(), httpClient) */
    private val repoFactory: () -> IptvVodRepository,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
) : DomainController(parent) {
    private val repoLock = SynchronizedObject()
    @Volatile private var iptvVodLoadJob: Job? = null
    @Volatile private var iptvVodDetailJob: Job? = null
    @Volatile private var loadSourceId: String? = null
    @Volatile private var detailSourceId: String? = null
    @Volatile private var iptvVodRepoInstance: IptvVodRepository? = null
    internal var searchDebounceMs: Long = DEFAULT_SEARCH_DEBOUNCE_MS

    private fun launchVodRequest(sourceId: String, detail: Boolean = false, block: suspend CoroutineScope.() -> Unit) {
        val previous = if (detail) iptvVodDetailJob else iptvVodLoadJob
        val job = scope.launch(start = CoroutineStart.LAZY, block = block)
        if (detail) {
            detailSourceId = sourceId
            iptvVodDetailJob = job
        } else {
            loadSourceId = sourceId
            iptvVodLoadJob = job
        }
        previous?.cancel()
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                ui.update { state ->
                    when {
                        detail && iptvVodDetailJob === job -> state.copy(iptvVod = state.iptvVod.copy(isLoadingDetail = false))
                        !detail && iptvVodLoadJob === job -> state.copy(
                            iptvVod = state.iptvVod.copy(isLoadingCategories = false, isLoadingItems = false),
                        )
                        else -> state
                    }
                }
            }
        }
        job.start()
    }

    /** The repository if one was created; null otherwise (cache clears are then no-ops). */
    val repo: IptvVodRepository? get() = iptvVodRepoInstance

    private fun allowsVodCategory(
        categoryName: String,
        state: MainUiState = ui.value,
        contentRating: String? = ParentalGate.CATEGORY_ONLY_RATING,
        isAdult: Boolean = false,
    ): Boolean =
        ParentalGate.allowsVodItem(
            categoryName,
            ParentalGate.effectiveRules(state.parent, state.activeProfile),
            contentRating = contentRating,
            isAdult = isAdult,
        ) && ProfileController.allowsVodCategory(categoryName, state.activeProfile)

    private fun isVodRestricted(st: MainUiState): Boolean {
        val eff = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        return !st.iptvVodEnabled || (eff.restricted && eff.lockReplays)
    }

    /** Also stops the requests of [sourceId], which may still use its previous credentials. */
    fun clearSourceCache(sourceId: String) {
        val load = iptvVodLoadJob?.takeIf { loadSourceId == sourceId }
        val detail = iptvVodDetailJob?.takeIf { detailSourceId == sourceId }
        if (load != null) iptvVodLoadJob = null
        if (detail != null) iptvVodDetailJob = null
        load?.cancel()
        detail?.cancel()
        if (load != null || detail != null) {
            ui.update { cur ->
                val vod = cur.iptvVod
                cur.copy(
                    iptvVod = vod.copy(
                        isLoadingCategories = vod.isLoadingCategories && load == null,
                        isLoadingItems = vod.isLoadingItems && load == null,
                        isLoadingDetail = vod.isLoadingDetail && detail == null,
                    ),
                )
            }
        }
        iptvVodRepoInstance?.clearSource(sourceId)
    }

    /** First half of the parental-lock invalidation: cancels the load and detail jobs. */
    fun cancelJobsForRestriction() {
        iptvVodLoadJob?.cancel()
        iptvVodLoadJob = null
        iptvVodDetailJob?.cancel()
        iptvVodDetailJob = null
        ui.update { cur -> cur.copy(iptvVod = cur.iptvVod.copy(isLoadingCategories = false, isLoadingItems = false, isLoadingDetail = false)) }
    }

    /** Second half of the parental-lock invalidation: clears the repo caches (keeps the instance). */
    fun clearRepoCacheForRestriction() {
        iptvVodRepoInstance?.clearAll()
    }

    /** Backup restore with VOD disabled (verbatim from importBackupJson). */
    fun resetForDisabled() {
        cancelJobsForRestriction()
        iptvVodRepoInstance?.clearAll()
        iptvVodRepoInstance = null
        if (playback.isSinglePlayerOpen() && playback.activeTarget is ActivePlaybackTarget.IptvVodItem) {
            playback.closeSinglePlayer()
        }
        playback.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.IptvVodItem }
    }

    override fun onCleared() {
        super.onCleared()
        iptvVodRepoInstance?.clearAll()
        iptvVodRepoInstance = null
    }

    fun getOrCreateIptvVodRepo(): IptvVodRepository {
        return iptvVodRepoInstance ?: synchronized(repoLock) {
            iptvVodRepoInstance ?: repoFactory().also { iptvVodRepoInstance = it }
        }
    }

    fun setIptvVodEnabled(enabled: Boolean) {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return
        persistEnabled(enabled)
        if (!enabled) {
            iptvVodLoadJob?.cancel()
            iptvVodLoadJob = null
            iptvVodDetailJob?.cancel()
            iptvVodDetailJob = null
            iptvVodRepoInstance?.clearAll()
            iptvVodRepoInstance = null
            if (playback.activeTarget is ActivePlaybackTarget.IptvVodItem) {
                playback.closeSinglePlayer()
            }
            playback.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.IptvVodItem }
        }
        ui.update { cur ->
            val nextModules = cur.enabledModules.copy(iptvVod = enabled).ensureValidSelection()
            val updated = cur.copy(
                iptvVodEnabled = nextModules.iptvVod,
                enabledModules = nextModules,
                iptvVod = if (nextModules.iptvVod) cur.iptvVod else IptvVodUiState(),
            )
            val nextSection = if (updated.activeSection == NavSection.VOD_LIBRARY && !updated.showOnDemandTab) {
                if (updated.enabledModules.iptvLive) NavSection.TV_GUIDE else NavSection.HOME
            } else {
                updated.activeSection
            }
            updated.copy(activeSection = nextSection)
        }
    }

    fun selectIptvVodSource(sourceId: String) {
        val st = ui.value
        if (isVodRestricted(st)) return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val kind = st.iptvVod.selectedKind
        ui.update { cur ->
            cur.copy(
                selectedOnDemandSourceKey = sourceId,
                iptvVod = IptvVodUiState(
                    selectedSourceId = sourceId,
                    selectedKind = kind,
                    isLoadingCategories = true,
                ),
            )
        }
        loadIptvVodCategoriesInternal(source, kind, forceRefresh = false)
    }

    fun selectIptvVodKind(kind: VodKind) {
        val st = ui.value
        if (isVodRestricted(st)) return
        val sourceId = st.iptvVod.selectedSourceId ?: st.vodCapableSources.firstOrNull()?.id ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        ui.update { cur ->
            cur.copy(
                iptvVod = cur.iptvVod.copy(
                    selectedSourceId = sourceId,
                    selectedKind = kind,
                    categories = emptyList(),
                    selectedCategoryId = null,
                    items = emptyList(),
                    currentPage = 1,
                    hasMorePages = false,
                    truncated = false,
                    searchQuery = "",
                    isLoadingCategories = true,
                    isLoadingItems = false,
                    errorMessage = null,
                    selectedDetail = null,
                ),
            )
        }
        loadIptvVodCategoriesInternal(source, kind, forceRefresh = false)
    }

    fun loadIptvVodCategoriesInternal(source: PlaylistSourceEntity, kind: VodKind, forceRefresh: Boolean) {
        val repo = getOrCreateIptvVodRepo()
        launchVodRequest(source.id) {
            val defaultUa = ui.value.defaultUserAgent
            val result = withContext(ioDispatcher) {
                runSuspendCatching {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getCategoriesAsync(source, secrets, kind, defaultUa, forceRefresh = forceRefresh)
                    }
                }
            }
            val afterSt = ui.value
            if (isVodRestricted(afterSt)) {
                ui.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingCategories = false)) }
                return@launchVodRequest
            }
            result.onSuccess { rawCats ->
                val curSt = ui.value
                val cats = rawCats.distinctBy { it.id }
                    .filter { allowsVodCategory(it.name, curSt) }
                // Source and kind changes clear the selection, so only a refresh keeps it.
                val category = cats.firstOrNull { it.id == curSt.iptvVod.selectedCategoryId } ?: cats.firstOrNull()
                ui.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            categories = cats,
                            selectedCategoryId = category?.id,
                            isLoadingCategories = false,
                            errorMessage = null,
                        ),
                    )
                }
                if (category != null) {
                    selectIptvVodCategory(category.id, category.name)
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                val safeError = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(err.message.orEmpty())
                    .ifBlank { strings.str(VmStringKey.VOD_ERR_LOAD_FAILED) }
                ui.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            isLoadingCategories = false,
                            errorMessage = safeError,
                        ),
                    )
                }
            }
        }
    }

    fun selectIptvVodCategory(categoryId: String, categoryName: String) {
        val st = ui.value
        if (isVodRestricted(st) || !allowsVodCategory(categoryName, st)) return
        val sourceId = st.iptvVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val kind = st.iptvVod.selectedKind
        val query = st.iptvVod.searchQuery
        ui.update { cur ->
            cur.copy(
                iptvVod = cur.iptvVod.copy(
                    selectedCategoryId = categoryId,
                    items = emptyList(),
                    currentPage = 1,
                    hasMorePages = false,
                    truncated = false,
                    isLoadingCategories = false,
                    isLoadingItems = true,
                    errorMessage = null,
                ),
            )
        }
        loadIptvVodItemsPageInternal(source, kind, categoryId, categoryName, page = 1, searchQuery = query, append = false)
    }

    fun updateIptvVodSearchQuery(query: String) {
        val st = ui.value
        if (isVodRestricted(st)) return
        val curVod = st.iptvVod
        ui.update { it.copy(iptvVod = it.iptvVod.copy(searchQuery = query)) }
        val sourceId = curVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val catId = curVod.selectedCategoryId ?: return
        val catName = curVod.categories.firstOrNull { it.id == catId }?.name.orEmpty()
        if (!allowsVodCategory(catName, st)) return
        val debounceMs = if (query.isBlank()) 0L else searchDebounceMs
        ui.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingItems = true, errorMessage = null)) }
        loadIptvVodItemsPageInternal(
            source = source,
            kind = curVod.selectedKind,
            categoryId = catId,
            categoryName = catName,
            page = 1,
            searchQuery = query,
            append = false,
            debounceMs = debounceMs,
        )
    }

    fun loadMoreIptvVodItems() {
        val st = ui.value
        val curVod = st.iptvVod
        if (isVodRestricted(st) || curVod.isLoadingItems || !curVod.hasMorePages) return
        val sourceId = curVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val catId = curVod.selectedCategoryId ?: return
        val catName = curVod.categories.firstOrNull { it.id == catId }?.name.orEmpty()
        if (!allowsVodCategory(catName, st)) return
        ui.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingItems = true)) }
        loadIptvVodItemsPageInternal(
            source = source,
            kind = curVod.selectedKind,
            categoryId = catId,
            categoryName = catName,
            page = curVod.currentPage + 1,
            searchQuery = curVod.searchQuery,
            append = true,
        )
    }

    private fun loadIptvVodItemsPageInternal(
        source: PlaylistSourceEntity,
        kind: VodKind,
        categoryId: String,
        categoryName: String,
        page: Int,
        searchQuery: String,
        append: Boolean,
        debounceMs: Long = 0L,
    ) {
        launchVodRequest(source.id) {
            ui.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingCategories = false)) }
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val preSt = ui.value
            if (isVodRestricted(preSt) || !allowsVodCategory(categoryName, preSt)) {
                ui.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingItems = false)) }
                return@launchVodRequest
            }
            val repo = getOrCreateIptvVodRepo()
            val defaultUa = preSt.defaultUserAgent
            val result = withContext(ioDispatcher) {
                runSuspendCatching {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getItemsAsync(
                            source = source,
                            secrets = secrets,
                            kind = kind,
                            categoryId = categoryId,
                            categoryName = categoryName,
                            page = page,
                            searchQuery = searchQuery,
                            globalDefaultUserAgent = defaultUa,
                        )
                    }
                }
            }
            val postSt = ui.value
            if (isVodRestricted(postSt) || !allowsVodCategory(categoryName, postSt)) {
                ui.update { it.copy(iptvVod = it.iptvVod.copy(isLoadingItems = false)) }
                return@launchVodRequest
            }
            result.onSuccess { pageRes ->
                val filteredItems = pageRes.items.filter { item ->
                    allowsVodCategory(
                        item.categoryName.ifBlank { categoryName },
                        postSt,
                        contentRating = item.rating,
                        isAdult = item.isAdult,
                    )
                }
                ui.update { cur ->
                    val merged = if (append) (cur.iptvVod.items + filteredItems).distinctBy { it.id } else filteredItems.distinctBy { it.id }
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            items = merged,
                            currentPage = page,
                            hasMorePages = pageRes.hasMore,
                            truncated = pageRes.truncated,
                            isLoadingItems = false,
                            errorMessage = null,
                        ),
                    )
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                val safeError = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(err.message.orEmpty())
                    .ifBlank { strings.str(VmStringKey.VOD_ERR_LOAD_FAILED) }
                ui.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            isLoadingItems = false,
                            errorMessage = safeError,
                        ),
                    )
                }
            }
        }
    }

    fun resolveVodCategoryName(item: VodCatalogItem, st: MainUiState): String {
        if (item.categoryName.isNotBlank()) return item.categoryName
        val vod = st.iptvVod
        val detail = vod.selectedDetail?.item
        if (detail != null && detail.sourceId == item.sourceId && detail.kind == item.kind &&
            detail.id == item.id && detail.categoryName.isNotBlank()
        ) return detail.categoryName
        if (vod.selectedSourceId != null && vod.selectedSourceId != item.sourceId) return ""
        val category = vod.categories.firstOrNull { it.kind == item.kind && it.id == item.categoryId }
            ?: vod.categories.firstOrNull { item.categoryId.isBlank() && it.kind == item.kind && it.id == vod.selectedCategoryId }
        return category?.name.orEmpty()
    }

    fun openSavedItem(sourceId: String, itemId: String, kind: VodKind, title: String) {
        val initial = ui.value
        val source = initial.vodCapableSources.singleOrNull { it.id == sourceId } ?: return
        if (isVodRestricted(initial)) return
        val repo = getOrCreateIptvVodRepo()
        ui.update { cur -> cur.copy(iptvVod = cur.iptvVod.copy(isLoadingDetail = true, errorMessage = null)) }
        launchVodRequest(sourceId, detail = true) {
            val match = withContext(ioDispatcher) {
                com.dialbird.app.data.config.runSuspendCatching {
                    val secrets = secretStore.getSecrets(sourceId)
                    SyncRequests.run {
                        val query = if (source.sourceType == "STALKER") title else ""
                        if (source.sourceType == "XTREAM") {
                            return@run repo.findXtreamItem(source, secrets, kind, itemId, initial.defaultUserAgent)
                                ?: repo.findCachedItemOrEpisode(
                                    sourceId = sourceId,
                                    itemKind = if (kind == VodKind.SERIES) "iptv_series" else "iptv_movie",
                                    itemId = itemId,
                                    seriesId = null,
                                )?.first
                        }
                        repo.getItemsAsync(source, secrets, kind, "*", "", searchQuery = query,
                            globalDefaultUserAgent = initial.defaultUserAgent).items.firstOrNull {
                            it.sourceId == sourceId && it.kind == kind && (it.id == itemId || it.providerItemId == itemId)
                        }
                    }
                }.getOrNull()
            }
            val current = ui.value
            val sourceSwitchedAway = current.iptvVod.selectedSourceId != initial.iptvVod.selectedSourceId &&
                current.iptvVod.selectedSourceId != sourceId
            if (initial.activeProfile != current.activeProfile || sourceSwitchedAway ||
                !current.enabledModules.iptvVod || isVodRestricted(current)
            ) {
                ui.update { cur ->
                    if (cur.iptvVod.selectedDetail == null) cur.copy(iptvVod = cur.iptvVod.copy(isLoadingDetail = false)) else cur
                }
                return@launchVodRequest
            }
            if (match == null || !allowsVodCategory(resolveVodCategoryName(match, current), current,
                    contentRating = match.rating, isAdult = match.isAdult)) {
                ui.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            isLoadingDetail = if (cur.iptvVod.selectedDetail == null) false else cur.iptvVod.isLoadingDetail,
                            errorMessage = strings.str(VmStringKey.VOD_ERR_LOAD_FAILED),
                        ),
                    )
                }
                return@launchVodRequest
            }
            openIptvVodDetail(match)
        }
    }

    fun openIptvVodDetail(item: VodCatalogItem) {
        val st = ui.value
        val effectiveCategory = resolveVodCategoryName(item, st)
        if (isVodRestricted(st) || !allowsVodCategory(effectiveCategory, st, contentRating = item.rating, isAdult = item.isAdult)) {
            return
        }
        val normalizedItem = if (item.categoryName == effectiveCategory) item else item.copy(categoryName = effectiveCategory)
        val source = st.vodCapableSources.firstOrNull { it.id == item.sourceId } ?: return
        ui.update { cur ->
            cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = VodDetailInfo(item = normalizedItem), isLoadingDetail = true, errorMessage = null))
        }
        val repo = getOrCreateIptvVodRepo()
        launchVodRequest(source.id, detail = true) {
            val defaultUa = ui.value.defaultUserAgent
            val fetched = withContext(ioDispatcher) {
                try {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getDetailAsync(source, secrets, normalizedItem, defaultUa)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            val detail = fetched ?: VodDetailInfo(item = normalizedItem)
            val finalCategory = detail.item.categoryName.ifBlank { effectiveCategory }
            val normalizedDetail = if (detail.item.categoryName == finalCategory) {
                detail
            } else {
                detail.copy(item = detail.item.copy(categoryName = finalCategory))
            }
            val afterDetailSt = ui.value
            if (isVodRestricted(afterDetailSt) ||
                !allowsVodCategory(
                    finalCategory,
                    afterDetailSt,
                    contentRating = normalizedDetail.item.rating,
                    isAdult = normalizedDetail.item.isAdult || item.isAdult,
                )
            ) {
                ui.update { cur ->
                    if (cur.iptvVod.selectedDetail?.item?.id == item.id) {
                        cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = null, isLoadingDetail = false))
                    } else {
                        cur
                    }
                }
                return@launchVodRequest
            }
            ui.update { cur ->
                if (cur.iptvVod.selectedDetail?.item?.id == item.id) {
                    cur.copy(iptvVod = cur.iptvVod.copy(
                        selectedDetail = normalizedDetail,
                        isLoadingDetail = false,
                        errorMessage = if (fetched == null) strings.str(VmStringKey.VOD_ERR_LOAD_FAILED) else null,
                    ))
                } else {
                    cur
                }
            }
        }
    }

    fun dismissIptvVodDetail() {
        iptvVodDetailJob?.cancel()
        iptvVodDetailJob = null
        ui.update { cur -> cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = null, isLoadingDetail = false)) }
    }

    companion object {
        internal const val DEFAULT_SEARCH_DEBOUNCE_MS = 250L
    }
}
