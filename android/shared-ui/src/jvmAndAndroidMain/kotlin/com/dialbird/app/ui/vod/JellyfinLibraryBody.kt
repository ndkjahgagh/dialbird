package com.dialbird.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.desktopTvDpadFocusFallback
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import com.dialbird.shared.ui.generated.resources.*
import com.dialbird.app.ui.theme.LocalDialbirdColors
import org.jetbrains.compose.resources.stringResource

internal fun matchesPersonFilter(
    kind: VodKind,
    title: String,
    year: String,
    personFilterQuery: String,
    tmdbMetadataByKey: Map<String, VodMetadataCacheEntity>,
): Boolean {
    val q = personFilterQuery.trim()
    if (q.isEmpty()) return true
    val cached = findCachedTmdbMetadata(tmdbMetadataByKey, kind, title, year) ?: return false
    return VodMetadataEnricher.matchesPerson(cached, q)
}

internal fun filterJellyfinItemsByPerson(
    items: List<JellyfinItem>,
    personFilterQuery: String,
    tmdbMetadataByKey: Map<String, VodMetadataCacheEntity>,
): List<JellyfinItem> {
    if (personFilterQuery.isBlank()) return items
    return items.filter { item ->
        val kind = if (item.type.equals("Series", ignoreCase = true) ||
            item.type.equals("Episode", ignoreCase = true)
        ) {
            VodKind.SERIES
        } else {
            VodKind.MOVIE
        }
        matchesPersonFilter(
            kind = kind,
            title = item.seriesName.ifBlank { item.name },
            year = item.productionYear?.toString().orEmpty(),
            personFilterQuery = personFilterQuery,
            tmdbMetadataByKey = tmdbMetadataByKey,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun JellyfinLibraryBody(
    state: MainUiState,
    viewModel: DialbirdStore,
    defaultImageLoader: ImageLoader,
    imageLoader: ImageLoader?,
    retryGeneration: Int,
    onRetryArtwork: () -> Unit,
    isPhoneCompact: Boolean,
    focusRestore: TvFocusRestoreScope,
    entryFocusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
    upFocusResolver: (() -> FocusRequester?)? = null,
    navigationFocusRequester: FocusRequester? = null,
) {
    val jf = state.jellyfin
    val serverUrl = jf.serverUrl
    val cacheAccountKey = remember(state.activeProfile.id, serverUrl, jf.username) {
        buildJellyfinCacheAccountKey(state.activeProfile.id, serverUrl, jf.username)
    }
    var searchDraft by remember(jf.searchQuery) { mutableStateOf(jf.searchQuery) }
    val viewRowState = rememberLazyListState()
    val homeScrollState = rememberScrollState()
    val viewFocusReturn = remember { RowFocusReturnTarget() }
    val fallbackViewRowRequester = remember { FocusRequester() }
    val resolvedViewRowRequester = entryFocusRequester ?: fallbackViewRowRequester
    val searchFieldFocusRequester = remember { FocusRequester() }
    FocusLibrarySearch(searchFieldFocusRequester, resolvedViewRowRequester)
    val bodyContentEntryRequester = remember { FocusRequester() }
    val uniqueViews = remember(jf.views) { jf.views.distinctBy { it.id } }
    val activeViewIndex = remember(jf.selectedViewId, uniqueViews) {
        val idx = uniqueViews.indexOfFirst { it.id == jf.selectedViewId }
        if (idx >= 0) idx + 1 else 0
    }
    val activeViewKey = if (jf.selectedViewId != null && uniqueViews.any { it.id == jf.selectedViewId }) {
        "jf_view_${jf.selectedViewId}"
    } else {
        "jf_home"
    }
    val entryViewKey = viewFocusReturn.lastFocusedKey
        ?.takeIf { viewFocusReturn.attached.containsKey(it) }
        ?: activeViewKey
    val attachEntryToRow = viewFocusReturn.attached.isNotEmpty() && !viewFocusReturn.attached.containsKey(entryViewKey)
    LaunchedEffect(activeViewIndex, uniqueViews.size) {
        viewRowState.scrollToItem(activeViewIndex.coerceIn(0, uniqueViews.size))
    }
    val artworkHealth = remember(jf.selectedViewId, jf.searchQuery, jf.sessionRevision, retryGeneration) {
        JellyfinArtworkHealthState()
    }
    val onPosterTerminalResult: (String, Boolean, String?, String?) -> Unit = remember(artworkHealth) {
        { itemKey, success, errorCode, cacheKey ->
            artworkHealth.recordResult(itemKey, success, errorCode, cacheKey)
        }
    }
    val showGrid = jf.selectedViewId != null || jf.searchQuery.isNotBlank()
    val homeShowingSpinner = jf.isLoadingHome && jf.resumeItems.isEmpty() && jf.latestItems.isEmpty()
    val activeWatchlist = remember(state.vodWatchlist) { state.vodWatchlist.filter { !it.deleted } }
    val watchlistIndex = rememberVodWatchlistIndex(state.vodWatchlist)
    val isJellyfinInWatchlist: (JellyfinItem) -> Boolean = remember(watchlistIndex) {
        { item -> watchlistIndex.containsJellyfin(item) }
    }
    val personFilteredResume = remember(
        jf.resumeItems, state.unifiedContinueWatching, state.personFilterQuery, state.tmdbMetadataByKey, showGrid,
    ) {
        if (showGrid) emptyList() else {
            val presented = state.unifiedContinueWatching.mapNotNullTo(HashSet()) { it.jellyfinItem?.id }
            filterJellyfinItemsByPerson(jf.resumeItems, state.personFilterQuery, state.tmdbMetadataByKey)
                .filterNot { it.id in presented }
        }
    }
    val personFilteredNextUp = remember(jf.nextUpItems, state.personFilterQuery, state.tmdbMetadataByKey, showGrid) {
        if (showGrid) emptyList()
        else filterJellyfinItemsByPerson(jf.nextUpItems, state.personFilterQuery, state.tmdbMetadataByKey)
    }
    val personFilteredLatest = remember(jf.latestItems, state.personFilterQuery, state.tmdbMetadataByKey, showGrid) {
        if (showGrid) emptyList()
        else filterJellyfinItemsByPerson(jf.latestItems, state.personFilterQuery, state.tmdbMetadataByKey)
    }
    val visibleBrowseItems = remember(jf.browseItems, state.personFilterQuery, state.tmdbMetadataByKey, showGrid) {
        if (!showGrid) emptyList()
        else filterJellyfinItemsByPerson(jf.browseItems, state.personFilterQuery, state.tmdbMetadataByKey).distinctBy { it.id }
    }
    val firstShelfKey = if (!showGrid && !homeShowingSpinner) {
        when {
            state.unifiedContinueWatching.isNotEmpty() -> "jf_ucw"
            activeWatchlist.isNotEmpty() -> "jf_watchlist"
            personFilteredResume.isNotEmpty() -> "jf_resume"
            personFilteredNextUp.isNotEmpty() -> "jf_nextup"
            personFilteredLatest.isNotEmpty() -> "jf_latest"
            else -> null
        }
    } else {
        null
    }
    val hasPosterBody = if (!showGrid) {
        firstShelfKey != null
    } else {
        !(jf.isLoadingItems && jf.browseItems.isEmpty()) && visibleBrowseItems.isNotEmpty()
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (state.isTvDevice) 8.dp else 10.dp)) {
        // Folder views + quality selector row
        LazyRow(
            state = viewRowState,
            modifier = Modifier
                .selectableGroup()
                .then(if (attachEntryToRow) Modifier.focusRequester(resolvedViewRowRequester) else Modifier)
                .desktopTvDpadFocusFallback(state.isTvDevice)
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "jf_home") {
                val pillReq = rememberRowItemFocusRequester(viewFocusReturn, "jf_home")
                DialbirdActionPill(
                    label = stringResource(Res.string.vod_home),
                    selected = jf.selectedViewId == null && jf.searchQuery.isBlank(),
                    selectable = true,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    focusRequester = pillReq,
                    onPillFocusChanged = { focused -> if (focused) viewFocusReturn.lastFocusedKey = "jf_home" },
                    modifier = Modifier
                        .then(if (!attachEntryToRow && entryViewKey == "jf_home") Modifier.focusRequester(resolvedViewRowRequester) else Modifier)
                        .focusProperties {
                            start = navigationFocusRequester ?: FocusRequester.Cancel
                            up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                            down = searchFieldFocusRequester
                        },
                    onClick = { viewModel.selectJellyfinView(null) },
                )
            }
            items(uniqueViews, key = { "jf_view_${it.id}" }) { view ->
                val viewKey = "jf_view_${view.id}"
                val pillReq = rememberRowItemFocusRequester(viewFocusReturn, viewKey)
                DialbirdActionPill(
                    label = view.name,
                    selected = jf.selectedViewId == view.id,
                    selectable = true,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    focusRequester = pillReq,
                    onPillFocusChanged = { focused -> if (focused) viewFocusReturn.lastFocusedKey = viewKey },
                    modifier = Modifier
                        .then(if (!attachEntryToRow && entryViewKey == viewKey) Modifier.focusRequester(resolvedViewRowRequester) else Modifier)
                        .focusProperties {
                            up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                            down = searchFieldFocusRequester
                        },
                    onClick = { viewModel.selectJellyfinView(view.id) },
                )
            }
            item(key = "jf_quality_cycle") {
                val preset = JellyfinQualityPreset.fromBitrateBps(jf.maxStreamingBitrateBps)
                val nextPreset = JellyfinQualityPreset.entries[(preset.ordinal + 1) % JellyfinQualityPreset.entries.size]
                val pillReq = rememberRowItemFocusRequester(viewFocusReturn, "jf_quality")
                DialbirdActionPill(
                    label = stringResource(Res.string.jellyfin_quality_pill, jellyfinPresetLabel(preset)),
                    accentTint = DialbirdLiveGreen,
                    selected = preset != JellyfinQualityPreset.AUTO_DIRECT,
                    focusRequester = pillReq,
                    onPillFocusChanged = { focused -> if (focused) viewFocusReturn.lastFocusedKey = "jf_quality" },
                    modifier = Modifier
                        .then(if (!attachEntryToRow && entryViewKey == "jf_quality") Modifier.focusRequester(resolvedViewRowRequester) else Modifier)
                        .focusProperties {
                            end = FocusRequester.Cancel
                            up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                            down = searchFieldFocusRequester
                        },
                    onClick = { viewModel.setJellyfinMaxBitrateBps(nextPreset.maxBitrateBps) },
                )
            }
        }

        // Compact search bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LibrarySearchControls(
                draft = searchDraft,
                query = jf.searchQuery,
                onDraft = { searchDraft = it },
                onSubmit = viewModel::updateJellyfinSearchQuery,
                fieldFocusRequester = searchFieldFocusRequester,
                up = { viewFocusReturn.resolve() ?: resolvedViewRowRequester },
                down = {
                    if (jf.homeError == null && artworkHealth.bannerState == null && hasPosterBody) {
                        bodyContentEntryRequester
                    } else {
                        FocusRequester.Default
                    }
                },
                fieldStart = navigationFocusRequester ?: FocusRequester.Cancel,
            )
        }

        jf.homeError?.let { err ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(VodBannerShape)
                    .background(DialbirdRose.copy(alpha = 0.14f))
                    .border(1.dp, DialbirdRose.copy(alpha = 0.5f), VodBannerShape)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    err, color = DialbirdWhite, fontSize = 13.sp,
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                )
                Spacer(Modifier.width(8.dp))
                DialbirdActionPill(
                    stringResource(Res.string.common_retry),
                    modifier = Modifier.focusProperties {
                        start = navigationFocusRequester ?: FocusRequester.Cancel
                        end = FocusRequester.Cancel
                    },
                    onClick = {
                        onRetryArtwork()
                        viewModel.retryActiveJellyfinView()
                    },
                )
            }
        }

        JellyfinArtworkBannerSlot(
            artworkHealth = artworkHealth,
            sessionRevision = jf.sessionRevision,
            onRetryArtwork = onRetryArtwork,
        )

        if (!showGrid) {
            if (homeShowingSpinner) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DialbirdAccentText)
                }
            } else {
                // Keep the Home shelves mounted in a verticalScroll Column (each shelf
                // itself remains a lazy LazyRow) so DPAD_UP never hits a recycled shelf boundary.
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(homeScrollState)
                        .padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (state.unifiedContinueWatching.isNotEmpty()) {
                        UnifiedContinueWatchingShelf(
                            items = state.unifiedContinueWatching,
                            imageLoader = defaultImageLoader,
                            jfImageLoader = imageLoader,
                            state = state,
                            focusRestore = focusRestore,
                            upFocus = searchFieldFocusRequester,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
                            rowEntryFocusRequester = if (firstShelfKey == "jf_ucw") bodyContentEntryRequester else null,
                            onOpenItem = { viewModel.openUnifiedContinueWatchingItem(it) },
                        )
                    }
                    if (activeWatchlist.isNotEmpty()) {
                        VodWatchlistShelf(
                            items = activeWatchlist,
                            state = state,
                            focusRestore = focusRestore,
                            upFocus = if (firstShelfKey == "jf_watchlist") searchFieldFocusRequester else null,
                            imageLoader = defaultImageLoader,
                            jfImageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
                            rowEntryFocusRequester = if (firstShelfKey == "jf_watchlist") bodyContentEntryRequester else null,
                            onOpenItem = { entry -> viewModel.openWatchlistEntry(entry) },
                            onToggleWatchlist = { entry -> viewModel.toggleVodWatchlist(entry) },
                        )
                    }
                    if (personFilteredResume.isNotEmpty()) {
                        JellyfinShelfRow(
                            title = if (state.unifiedContinueWatching.isEmpty()) stringResource(Res.string.vod_continue_watching)
                            else stringResource(Res.string.jellyfin_label) + " · " + stringResource(Res.string.vod_continue_watching),
                            items = personFilteredResume,
                            serverUrl = serverUrl,
                            cacheAccountKey = cacheAccountKey,
                            imageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
                            hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
                            focusRestore = focusRestore,
                            shelfKeyPrefix = "jf_resume",
                            rowEntryFocusRequester = if (firstShelfKey == "jf_resume") bodyContentEntryRequester else null,
                            navigationFocusRequester = navigationFocusRequester,
                            isInWatchlist = isJellyfinInWatchlist,
                            onToggleWatchlist = { item ->
                                viewModel.toggleJellyfinWatchlist(item, jellyfinWatchlistPosterUrl(serverUrl, item))
                            },
                            onPosterTerminalResult = onPosterTerminalResult,
                            onClickItem = { item ->
                                focusRestore.mark("jf_resume_${item.id}")
                                viewModel.openJellyfinDetail(item)
                            },
                        )
                    }
                    if (personFilteredNextUp.isNotEmpty()) {
                        JellyfinShelfRow(
                            title = stringResource(Res.string.jellyfin_next_up),
                            items = personFilteredNextUp,
                            serverUrl = serverUrl,
                            cacheAccountKey = cacheAccountKey,
                            imageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
                            hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
                            focusRestore = focusRestore,
                            shelfKeyPrefix = "jf_nextup",
                            rowEntryFocusRequester = if (firstShelfKey == "jf_nextup") bodyContentEntryRequester else null,
                            navigationFocusRequester = navigationFocusRequester,
                            isInWatchlist = isJellyfinInWatchlist,
                            onToggleWatchlist = { item ->
                                viewModel.toggleJellyfinWatchlist(item, jellyfinWatchlistPosterUrl(serverUrl, item))
                            },
                            onPosterTerminalResult = onPosterTerminalResult,
                            onClickItem = { item ->
                                focusRestore.mark("jf_nextup_${item.id}")
                                viewModel.openJellyfinDetail(item)
                            },
                        )
                    }
                    if (personFilteredLatest.isNotEmpty()) {
                        JellyfinShelfRow(
                            title = stringResource(Res.string.jellyfin_recently_added),
                            items = personFilteredLatest,
                            serverUrl = serverUrl,
                            cacheAccountKey = cacheAccountKey,
                            imageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
                            hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
                            focusRestore = focusRestore,
                            shelfKeyPrefix = "jf_latest",
                            rowEntryFocusRequester = if (firstShelfKey == "jf_latest") bodyContentEntryRequester else null,
                            navigationFocusRequester = navigationFocusRequester,
                            isInWatchlist = isJellyfinInWatchlist,
                            onToggleWatchlist = { item ->
                                viewModel.toggleJellyfinWatchlist(item, jellyfinWatchlistPosterUrl(serverUrl, item))
                            },
                            onPosterTerminalResult = onPosterTerminalResult,
                            onClickItem = { item ->
                                focusRestore.mark("jf_latest_${item.id}")
                                viewModel.openJellyfinDetail(item)
                            },
                        )
                    }
                    if (firstShelfKey == null && !jf.isLoadingHome) {
                        Box(Modifier.fillMaxWidth().padding(top = 12.dp), contentAlignment = Alignment.Center) {
                            Box(Modifier.widthIn(max = 520.dp)) {
                                DialbirdInfoCard(
                                    title = stringResource(Res.string.vod_no_items_found),
                                    body = stringResource(Res.string.vod_search_placeholder),
                                    actionLabel = stringResource(Res.string.common_refresh),
                                    onAction = {
                                        onRetryArtwork()
                                        viewModel.loadJellyfinHome(forceRefresh = true)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        } else {
            if (jf.isLoadingItems && jf.browseItems.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DialbirdAccentText)
                }
            } else if (visibleBrowseItems.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.widthIn(max = 520.dp),
                    ) {
                        DialbirdInfoCard(
                            title = stringResource(Res.string.vod_no_items_found),
                            body = stringResource(Res.string.vod_search_placeholder),
                        )
                        if (jf.browseHasMore && !jf.isLoadingItems) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_load_more),
                                enabled = !jf.isLoadingItems,
                                accentTint = DialbirdGold,
                                onClick = { viewModel.loadMoreJellyfinBrowseItems() },
                            )
                        }
                    }
                }
            } else {
                val minCell = if (state.isTvDevice) 144.dp else if (isPhoneCompact) 104.dp else 132.dp
                VodPosterGridScaffold(
                    items = visibleBrowseItems,
                    itemKey = { it.id },
                    itemFocusKey = { "jf_browse_${it.id}" },
                    itemContentType = "jf_poster",
                    isTvDevice = state.isTvDevice,
                    minCellWidth = minCell,
                    hasMore = jf.browseHasMore,
                    isLoading = jf.isLoadingItems,
                    loadMoreKey = "jf_load_more",
                    onLoadMore = { viewModel.loadMoreJellyfinBrowseItems() },
                    focusRestore = focusRestore,
                    entryFocusRequester = bodyContentEntryRequester,
                    navigationFocusRequester = navigationFocusRequester,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) { _, item, itemModifier ->
                    JellyfinPosterCard(
                        item = item,
                        serverUrl = serverUrl,
                        cacheAccountKey = cacheAccountKey,
                        imageLoader = imageLoader,
                        retryGeneration = retryGeneration,
                        hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
                        isInWatchlist = watchlistIndex.containsJellyfin(item),
                        onToggleWatchlist = {
                            viewModel.toggleJellyfinWatchlist(item, jellyfinWatchlistPosterUrl(serverUrl, item))
                        },
                        onPosterTerminalResult = onPosterTerminalResult,
                        modifier = itemModifier,
                        onClick = {
                            focusRestore.mark("jf_browse_${item.id}")
                            viewModel.openJellyfinDetail(item)
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun JellyfinShelfRow(
    title: String,
    items: List<JellyfinItem>,
    serverUrl: String,
    cacheAccountKey: String,
    imageLoader: ImageLoader?,
    retryGeneration: Int,
    isTvDevice: Boolean,
    isPhoneCompact: Boolean,
    hideUnstartedEpisodeSpoilers: Boolean = false,
    focusRestore: TvFocusRestoreScope,
    shelfKeyPrefix: String,
    rowEntryFocusRequester: FocusRequester? = null,
    navigationFocusRequester: FocusRequester? = null,
    isInWatchlist: (JellyfinItem) -> Boolean = { false },
    onToggleWatchlist: ((JellyfinItem) -> Unit)? = null,
    onPosterTerminalResult: ((String, Boolean, String?, String?) -> Unit)? = null,
    onClickItem: (JellyfinItem) -> Unit,
) {
    val uniqueItems = remember(items) { items.distinctBy { it.id } }
    val palette = LocalDialbirdColors.current
    val wide = shelfKeyPrefix == "jf_resume"
    val cardWidth = when {
        wide -> if (isPhoneCompact) 196.dp else 224.dp
        isTvDevice -> 144.dp
        isPhoneCompact -> 108.dp
        else -> 132.dp
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            color = palette.textPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        LazyRow(
            modifier = Modifier
                .then(if (rowEntryFocusRequester != null) Modifier.focusRequester(rowEntryFocusRequester) else Modifier)
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = if (isTvDevice) 10.dp else 4.dp),
        ) {
            itemsIndexed(uniqueItems, key = { _, it -> it.id }, contentType = { _, _ -> "jf_shelf" }) { idx, item ->
                val isFirst = idx == 0
                val isLast = idx == uniqueItems.lastIndex
                JellyfinPosterCard(
                    item = item,
                    landscape = wide,
                    isNextUpShelf = shelfKeyPrefix == "jf_nextup",
                    hideUnstartedEpisodeSpoilers = hideUnstartedEpisodeSpoilers,
                    serverUrl = serverUrl,
                    cacheAccountKey = cacheAccountKey,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    isInWatchlist = isInWatchlist(item),
                    onToggleWatchlist = onToggleWatchlist?.let { toggle -> { toggle(item) } },
                    onPosterTerminalResult = onPosterTerminalResult,
                    modifier = Modifier
                        .width(cardWidth)
                        .focusRequester(focusRestore.rememberRequester("${shelfKeyPrefix}_${item.id}"))
                        .focusProperties {
                            start = if (isFirst) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                            end = if (isLast) FocusRequester.Cancel else FocusRequester.Default
                        },
                    onClick = { onClickItem(item) },
                )
            }
        }
    }
}

internal data class JellyfinArtworkTarget(val itemId: String, val type: String, val tag: String) {
    fun url(serverUrl: String, width: Int, rawOriginal: Boolean = false, forceJpg: Boolean = false): String =
        if (itemId.isBlank() || serverUrl.isBlank()) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl, itemId = itemId, imageType = type, tag = tag,
            maxWidth = width, allowTagless = true, rawOriginal = rawOriginal, forceJpg = forceJpg,
        )

    fun cacheKey(account: String, width: Int): String =
        if (tag.isBlank()) "jf4:$account:$itemId:$type:$width" else "jf4:$account:$itemId:$type:$tag:$width"
}

/** Choose the owner before creating a request or fallback. Jellyfin may have
 * resolved the primary image to the episode itself when its series lacks art.
 */
internal fun JellyfinItem.artworkTarget(wide: Boolean, hideSpoilers: Boolean): JellyfinArtworkTarget? {
    val episode = type.equals("Episode", ignoreCase = true)
    val hidden = hideSpoilers && episode && !played && resumePositionMs <= 0L
    fun String.isParent() = isNotBlank() && !equals(id, ignoreCase = true)
    if (wide && episode && !hidden && episodeStillImageTag.isNotBlank()) {
        return JellyfinArtworkTarget(id, "Primary", episodeStillImageTag)
    }
    if (wide && backdropImageTag.isNotBlank() && (!hidden || backdropImageItemId.isParent())) {
        return JellyfinArtworkTarget(backdropImageItemId.ifBlank { id }, "Backdrop", backdropImageTag)
    }
    if (hidden && !primaryImageItemId.isParent()) {
        return seriesId.takeIf { it.isParent() }?.let { JellyfinArtworkTarget(it, "Primary", "") }
    }
    val owner = primaryImageItemId.ifBlank {
        if (episode && primaryImageTag.isBlank() && seriesId.isNotBlank()) seriesId else id
    }
    return JellyfinArtworkTarget(owner, primaryImageType.ifBlank { "Primary" }, primaryImageTag)
}

// Persist series art for watchlist rows even when spoilers are currently enabled.
// A saved episode still must not reappear after the preference changes.
internal fun jellyfinWatchlistPosterUrl(serverUrl: String, item: JellyfinItem): String =
    item.artworkTarget(wide = false, hideSpoilers = true)?.url(serverUrl, 360).orEmpty()

@Composable
fun JellyfinPosterCard(
    item: JellyfinItem,
    serverUrl: String,
    cacheAccountKey: String,
    imageLoader: ImageLoader?,
    retryGeneration: Int,
    modifier: Modifier = Modifier,
    isInWatchlist: Boolean = false,
    onToggleWatchlist: (() -> Unit)? = null,
    onPosterTerminalResult: ((String, Boolean, String?, String?) -> Unit)? = null,
    landscape: Boolean = false,
    isNextUpShelf: Boolean = false,
    hideUnstartedEpisodeSpoilers: Boolean = false,
    onClick: () -> Unit,
) {
    val wide = landscape
    val imageWidth = if (wide) 448 else 280
    val isEp = item.type.equals("Episode", ignoreCase = true)
    val target = remember(item, wide, hideUnstartedEpisodeSpoilers) {
        item.artworkTarget(wide, hideUnstartedEpisodeSpoilers)
    }
    val hasLoader = imageLoader != null
    val imageUrl = remember(serverUrl, target, imageWidth) { target?.url(serverUrl, imageWidth).orEmpty() }
    val rawOriginalUrlProvider: (() -> String)? = remember(serverUrl, target, imageWidth) {
        target?.let { art -> { art.url(serverUrl, imageWidth, rawOriginal = true) } }
    }
    val forceJpgUrlProvider: (() -> String)? = remember(serverUrl, target, imageWidth) {
        target?.let { art -> { art.url(serverUrl, imageWidth, forceJpg = true) } }
    }
    val stableCacheKey = remember(cacheAccountKey, target, imageWidth) { target?.cacheKey(cacheAccountKey, imageWidth) }
    val progressFrac = if (item.durationMs > 0L && item.resumePositionMs > 0L) {
        (item.resumePositionMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val activeLocale = rememberActiveDialbirdLocale()
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val subtitle = when {
        item.type.equals("Episode", true) && item.seriesName.isNotBlank() -> {
            val se = if (item.seasonNumber != null && item.episodeNumber != null) {
                "${LocaleFormatters.isolateLtr("S${item.seasonNumber}E${item.episodeNumber}", isRtl)} · "
            } else {
                ""
            }
            "$se${item.seriesName}"
        }
        item.productionYear != null -> item.productionYear.toString()
        item.type.equals("Movie", true) -> stringResource(Res.string.watchlist_kind_movie)
        item.type.equals("Series", true) || item.type.equals("Episode", true) -> stringResource(Res.string.watchlist_kind_series)
        else -> ""
    }

    val isContainer = item.type.equals("Series", true) || item.type.equals("Season", true)
    val unwatchedBadge = if (isContainer && (item.unwatchedItemCount ?: 0) > 0) {
        stringResource(Res.string.plex_unwatched_count, item.unwatchedItemCount ?: 0)
    } else null
    VodPosterCardBase(
        title = item.name,
        subtitle = subtitle,
        rating = item.communityRating?.let { String.format(numberLocale, "%.1f", it) }.orEmpty(),
        posterUrl = if (hasLoader) imageUrl else "",
        rawOriginalUrlProvider = rawOriginalUrlProvider,
        forceJpgUrlProvider = forceJpgUrlProvider,
        imageLoader = imageLoader,
        retryGeneration = retryGeneration,
        progressFraction = if (item.played) 0f else progressFrac,
        landscape = wide,
        remainingMs = remainingPlaybackMs(item.durationMs, item.resumePositionMs),
        showWatchedTick = item.played,
        showNextUpBadge = isNextUpShelf && isEp && !item.played && item.resumePositionMs <= 0L,
        badgeText = unwatchedBadge,
        decodeWidthPx = imageWidth,
        decodeHeightPx = if (wide) 252 else 420,
        cacheKey = stableCacheKey,
        itemKey = item.id,
        isInWatchlist = isInWatchlist,
        onToggleWatchlist = onToggleWatchlist,
        onTerminalLoadResult = onPosterTerminalResult,
        isJellyfinArtwork = true,
        modifier = modifier,
        onClick = onClick,
    )
}

@Composable
fun jellyfinPresetLabel(preset: JellyfinQualityPreset): String = when (preset) {
    JellyfinQualityPreset.AUTO_DIRECT -> stringResource(Res.string.jellyfin_quality_auto)
    JellyfinQualityPreset.HD_1080P_10M -> stringResource(Res.string.jellyfin_quality_1080p)
    JellyfinQualityPreset.HD_720P_4M -> stringResource(Res.string.jellyfin_quality_720p)
    JellyfinQualityPreset.SD_480P_1_5M -> stringResource(Res.string.jellyfin_quality_480p)
}
