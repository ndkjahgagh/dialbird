package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.SyncRequests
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
    private var iptvVodLoadJob: Job? = null
    private var iptvVodDetailJob: Job? = null
    @Volatile private var iptvVodRepoInstance: IptvVodRepository? = null

    /** The repository if one was created; null otherwise (cache clears are then no-ops). */
    val repo: IptvVodRepository? get() = iptvVodRepoInstance

    /** iptvVodRepoInstance?.clearSource(sourceId) (source delete, refreshActiveOnDemand). */
    fun clearSourceCache(sourceId: String) {
        iptvVodRepoInstance?.clearSource(sourceId)
    }

    /** First half of the parental-lock invalidation: cancels the load and detail jobs. */
    fun cancelJobsForRestriction() {
        iptvVodLoadJob?.cancel()
        iptvVodLoadJob = null
        iptvVodDetailJob?.cancel()
        iptvVodDetailJob = null
    }

    /** Second half of the parental-lock invalidation: clears the repo caches (keeps the instance). */
    fun clearRepoCacheForRestriction() {
        iptvVodRepoInstance?.clearAll()
    }

    /** Backup restore with VOD disabled (verbatim from importBackupJson). */
    fun resetForDisabled() {
        iptvVodLoadJob?.cancel()
        iptvVodLoadJob = null
        iptvVodRepoInstance?.clearAll()
        iptvVodRepoInstance = null
        if (playback.isSinglePlayerOpen() && playback.activeTarget is ActivePlaybackTarget.IptvVodItem) {
            playback.closeSinglePlayer()
        }
        playback.stopCastPlaybackIfMatches { it is ActivePlaybackTarget.IptvVodItem }
    }

    override fun onCleared() {
        iptvVodRepoInstance?.clearAll()
        iptvVodRepoInstance = null
    }

    fun getOrCreateIptvVodRepo(): IptvVodRepository {
        return iptvVodRepoInstance ?: synchronized(repoLock) {
            iptvVodRepoInstance ?: repoFactory().also { iptvVodRepoInstance = it }
        }
    }

    fun setIptvVodEnabled(enabled: Boolean) {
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
            val updated = cur.copy(
                iptvVodEnabled = enabled,
                iptvVod = if (enabled) cur.iptvVod else IptvVodUiState(),
            )
            val nextSection = if (updated.activeSection == NavSection.VOD_LIBRARY && !updated.showOnDemandTab) {
                NavSection.TV_GUIDE
            } else {
                updated.activeSection
            }
            updated.copy(activeSection = nextSection)
        }
    }

    fun selectIptvVodSource(sourceId: String) {
        val st = ui.value
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays)) return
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
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays)) return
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
        iptvVodLoadJob?.cancel()
        val repo = getOrCreateIptvVodRepo()
        iptvVodLoadJob = scope.launch {
            val defaultUa = ui.value.defaultUserAgent
            val result = withContext(ioDispatcher) {
                runCatching {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getCategoriesAsync(source, secrets, kind, defaultUa, forceRefresh = forceRefresh)
                    }
                }
            }
            val afterSt = ui.value
            if (!afterSt.iptvVodEnabled || (afterSt.parent.restricted && afterSt.parent.lockReplays)) return@launch
            result.onSuccess { rawCats ->
                val cats = rawCats.distinctBy { it.id }
                    .filter { com.dialbird.app.data.config.ParentalGate.allowsVodCategory(it.name, ui.value.parent) }
                val firstCat = cats.firstOrNull()
                ui.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            categories = cats,
                            selectedCategoryId = firstCat?.id,
                            isLoadingCategories = false,
                            errorMessage = null,
                        ),
                    )
                }
                if (firstCat != null) {
                    selectIptvVodCategory(firstCat.id, firstCat.name)
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                ui.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            isLoadingCategories = false,
                            errorMessage = err.message ?: strings.str(VmStringKey.VOD_ERR_LOAD_FAILED),
                        ),
                    )
                }
            }
        }
    }

    fun selectIptvVodCategory(categoryId: String, categoryName: String) {
        val st = ui.value
        if (!st.iptvVodEnabled || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(categoryName, st.parent)))) return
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
                    isLoadingItems = true,
                    errorMessage = null,
                ),
            )
        }
        loadIptvVodItemsPageInternal(source, kind, categoryId, categoryName, page = 1, searchQuery = query, append = false)
    }

    fun updateIptvVodSearchQuery(query: String) {
        val st = ui.value
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays)) return
        val curVod = st.iptvVod
        ui.update { it.copy(iptvVod = it.iptvVod.copy(searchQuery = query)) }
        val sourceId = curVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val catId = curVod.selectedCategoryId ?: return
        val catName = curVod.categories.firstOrNull { it.id == catId }?.name.orEmpty()
        if (!com.dialbird.app.data.config.ParentalGate.allowsVodCategory(catName, st.parent)) return
        loadIptvVodItemsPageInternal(source, curVod.selectedKind, catId, catName, page = 1, searchQuery = query, append = false)
    }

    fun loadMoreIptvVodItems() {
        val st = ui.value
        val curVod = st.iptvVod
        if (!st.iptvVodEnabled || (st.parent.restricted && st.parent.lockReplays) || curVod.isLoadingItems || !curVod.hasMorePages) return
        val sourceId = curVod.selectedSourceId ?: return
        val source = st.vodCapableSources.firstOrNull { it.id == sourceId } ?: return
        val catId = curVod.selectedCategoryId ?: return
        val catName = curVod.categories.firstOrNull { it.id == catId }?.name.orEmpty()
        if (!com.dialbird.app.data.config.ParentalGate.allowsVodCategory(catName, st.parent)) return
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
    ) {
        iptvVodLoadJob?.cancel()
        val repo = getOrCreateIptvVodRepo()
        iptvVodLoadJob = scope.launch {
            val defaultUa = ui.value.defaultUserAgent
            val result = withContext(ioDispatcher) {
                runCatching {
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
            if (!postSt.iptvVodEnabled || (postSt.parent.restricted && (postSt.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(categoryName, postSt.parent)))) return@launch
            result.onSuccess { pageRes ->
                val filteredItems = pageRes.items.filter { item ->
                    com.dialbird.app.data.config.ParentalGate.allowsVodCategory(
                        item.categoryName.ifBlank { categoryName },
                        ui.value.parent,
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
                ui.update { cur ->
                    cur.copy(
                        iptvVod = cur.iptvVod.copy(
                            isLoadingItems = false,
                            errorMessage = err.message ?: strings.str(VmStringKey.VOD_ERR_LOAD_FAILED),
                        ),
                    )
                }
            }
        }
    }

    fun resolveVodCategoryName(item: VodCatalogItem, st: MainUiState): String =
        item.categoryName
            .ifBlank { st.iptvVod.selectedDetail?.item?.takeIf { it.id == item.id }?.categoryName.orEmpty() }
            .ifBlank { st.iptvVod.categories.firstOrNull { it.id == item.categoryId || it.id == st.iptvVod.selectedCategoryId }?.name.orEmpty() }

    fun openIptvVodDetail(item: VodCatalogItem) {
        val st = ui.value
        val effectiveCategory = resolveVodCategoryName(item, st)
        if (!st.iptvVodEnabled || (st.parent.restricted && (st.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(effectiveCategory, st.parent)))) {
            return
        }
        val normalizedItem = if (item.categoryName == effectiveCategory) item else item.copy(categoryName = effectiveCategory)
        val source = st.vodCapableSources.firstOrNull { it.id == item.sourceId } ?: return
        ui.update { cur ->
            cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = VodDetailInfo(item = normalizedItem), isLoadingDetail = true))
        }
        iptvVodDetailJob?.cancel()
        val repo = getOrCreateIptvVodRepo()
        iptvVodDetailJob = scope.launch {
            val defaultUa = ui.value.defaultUserAgent
            val detail = withContext(ioDispatcher) {
                try {
                    val secrets = secretStore.getSecrets(source.id)
                    SyncRequests.run {
                        repo.getDetailAsync(source, secrets, normalizedItem, defaultUa)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    VodDetailInfo(item = normalizedItem)
                }
            }
            val finalCategory = detail.item.categoryName.ifBlank { effectiveCategory }
            val normalizedDetail = if (detail.item.categoryName == finalCategory) {
                detail
            } else {
                detail.copy(item = detail.item.copy(categoryName = finalCategory))
            }
            val afterDetailSt = ui.value
            if (!afterDetailSt.iptvVodEnabled || (afterDetailSt.parent.restricted && (afterDetailSt.parent.lockReplays || !com.dialbird.app.data.config.ParentalGate.allowsVodCategory(finalCategory, afterDetailSt.parent)))) {
                return@launch
            }
            ui.update { cur ->
                if (cur.iptvVod.selectedDetail?.item?.id == item.id) {
                    cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = normalizedDetail, isLoadingDetail = false))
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
}
