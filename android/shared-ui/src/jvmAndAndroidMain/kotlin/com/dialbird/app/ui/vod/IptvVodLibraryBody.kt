package com.dialbird.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

internal fun findIptvVodProgress(
    progressByKey: Map<String, PlaybackProgressEntity>,
    itemId: String,
): PlaybackProgressEntity? =
    progressByKey[PlaybackProgressEntity.buildKey("iptv_vod", itemId)]
        ?: progressByKey[PlaybackProgressEntity.buildKey("vod", itemId)]

internal fun filterIptvVodItemsByPerson(
    items: List<VodCatalogItem>,
    personFilterQuery: String,
    tmdbMetadataByKey: Map<String, VodMetadataCacheEntity>,
): List<VodCatalogItem> {
    if (personFilterQuery.isBlank()) return items
    return items.filter { item ->
        matchesPersonFilter(
            kind = item.kind,
            title = item.title,
            year = item.year,
            personFilterQuery = personFilterQuery,
            tmdbMetadataByKey = tmdbMetadataByKey,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun IptvVodLibraryBody(
    state: MainUiState,
    viewModel: DialbirdStore,
    defaultImageLoader: ImageLoader,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int = 0,
    isPhoneCompact: Boolean,
    focusRestore: TvFocusRestoreScope,
    entryFocusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
    upFocusResolver: (() -> FocusRequester?)? = null,
    navigationFocusRequester: FocusRequester? = null,
) {
    val vod = state.iptvVod
    var searchDraft by remember(vod.searchQuery) { mutableStateOf(vod.searchQuery) }
    val fallbackKindRequester = remember { FocusRequester() }
    val resolvedKindRequester = entryFocusRequester ?: fallbackKindRequester
    val searchFieldFocusRequester = remember { FocusRequester() }
    FocusLibrarySearch(searchFieldFocusRequester)
    val categoryRowFocusRequester = remember { FocusRequester() }
    val gridEntryFocusRequester = remember { FocusRequester() }
    val showClearPill = searchDraft.isNotBlank() || vod.searchQuery.isNotBlank()
    val uniqueCategories = remember(vod.categories) {
        vod.categories.distinctBy { "${it.id}:${it.kind.name}" }
    }
    val visibleVodItems = remember(vod.items, state.personFilterQuery, state.tmdbMetadataByKey) {
        filterIptvVodItemsByPerson(vod.items, state.personFilterQuery, state.tmdbMetadataByKey).distinctBy { it.id }
    }
    val hasCategories = uniqueCategories.isNotEmpty()
    val hasGridItems = !(vod.isLoadingItems && vod.items.isEmpty()) && visibleVodItems.isNotEmpty()

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (state.isTvDevice) 6.dp else 10.dp)) {
        // AND-04: On TV/wide screens, combine Movies/Series toggles and Search onto one compact row
        // so the poster grid and its 2-line titles stay unclipped at 1080p 320 dpi.
        if (!isPhoneCompact) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_movies),
                        selected = vod.selectedKind == VodKind.MOVIE,
                        selectable = true,
                        role = Role.Tab,
                        accentTint = DialbirdGold,
                        focusRequester = resolvedKindRequester,
                        modifier = Modifier.focusProperties {
                            start = navigationFocusRequester ?: FocusRequester.Cancel
                            up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                            down = when {
                                hasCategories -> categoryRowFocusRequester
                                vod.errorMessage == null && hasGridItems -> gridEntryFocusRequester
                                else -> FocusRequester.Default
                            }
                        },
                        onClick = { viewModel.selectIptvVodKind(VodKind.MOVIE) },
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_series),
                        selected = vod.selectedKind == VodKind.SERIES,
                        selectable = true,
                        role = Role.Tab,
                        accentTint = DialbirdGold,
                        modifier = Modifier.focusProperties {
                            up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                            down = when {
                                hasCategories -> categoryRowFocusRequester
                                vod.errorMessage == null && hasGridItems -> gridEntryFocusRequester
                                else -> FocusRequester.Default
                            }
                        },
                        onClick = { viewModel.selectIptvVodKind(VodKind.SERIES) },
                    )
                }
                ClubhouseTextField(
                    value = searchDraft,
                    onValueChange = { searchDraft = it },
                    onSearch = { viewModel.updateIptvVodSearchQuery(searchDraft) },
                    singleLine = true,
                    placeholder = { Text(stringResource(Res.string.vod_search_placeholder), color = DialbirdTextMuted, fontSize = 13.sp) },
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(searchFieldFocusRequester)
                        .focusProperties {
                            up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                            down = when {
                                hasCategories -> categoryRowFocusRequester
                                vod.errorMessage == null && hasGridItems -> gridEntryFocusRequester
                                else -> FocusRequester.Default
                            }
                        },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.common_search),
                    accentTint = DialbirdGold,
                    selected = searchDraft.isNotBlank(),
                    modifier = Modifier.focusProperties {
                        up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                        end = if (showClearPill) FocusRequester.Default else FocusRequester.Cancel
                    },
                    onClick = { viewModel.updateIptvVodSearchQuery(searchDraft) },
                )
                if (showClearPill) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        modifier = Modifier.focusProperties {
                            up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                            end = FocusRequester.Cancel
                        },
                        onClick = {
                            searchDraft = ""
                            viewModel.updateIptvVodSearchQuery("")
                        },
                    )
                }
            }
        } else {
        // Row 1: Movies / Series toggle (keeps DPAD_UP routing to source header/refresh and DPAD_DOWN to search cleanly).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.vod_movies),
                selected = vod.selectedKind == VodKind.MOVIE,
                selectable = true,
                role = Role.Tab,
                accentTint = DialbirdGold,
                focusRequester = resolvedKindRequester,
                modifier = Modifier.focusProperties {
                    start = navigationFocusRequester ?: FocusRequester.Default
                    up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                    down = searchFieldFocusRequester
                },
                onClick = { viewModel.selectIptvVodKind(VodKind.MOVIE) },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.vod_series),
                selected = vod.selectedKind == VodKind.SERIES,
                selectable = true,
                role = Role.Tab,
                accentTint = DialbirdGold,
                modifier = Modifier.focusProperties {
                    end = FocusRequester.Cancel
                    up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                    down = searchFieldFocusRequester
                },
                onClick = { viewModel.selectIptvVodKind(VodKind.SERIES) },
            )
        }

        // Row 2: Dedicated search bar so compact phones / 200% font scale never crush search to 0dp.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ClubhouseTextField(
                value = searchDraft,
                onValueChange = { searchDraft = it },
                onSearch = { viewModel.updateIptvVodSearchQuery(searchDraft) },
                singleLine = true,
                placeholder = { Text(stringResource(Res.string.vod_search_placeholder), color = DialbirdTextMuted, fontSize = 13.sp) },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(searchFieldFocusRequester)
                    .focusProperties {
                        start = FocusRequester.Cancel
                        up = resolvedKindRequester
                        down = when {
                            hasCategories -> categoryRowFocusRequester
                            vod.errorMessage == null && hasGridItems -> gridEntryFocusRequester
                            else -> FocusRequester.Default
                        }
                    },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.common_search),
                accentTint = DialbirdGold,
                selected = searchDraft.isNotBlank(),
                modifier = Modifier.focusProperties {
                    up = resolvedKindRequester
                    end = if (showClearPill) FocusRequester.Default else FocusRequester.Cancel
                },
                onClick = { viewModel.updateIptvVodSearchQuery(searchDraft) },
            )
            if (showClearPill) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_clear),
                    modifier = Modifier.focusProperties {
                        up = resolvedKindRequester
                        end = FocusRequester.Cancel
                    },
                    onClick = {
                        searchDraft = ""
                        viewModel.updateIptvVodSearchQuery("")
                    },
                )
            }
        }
        }

        // Lazy Category Chips
        if (vod.isLoadingCategories && uniqueCategories.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(color = DialbirdAccentText, modifier = Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                Text(stringResource(Res.string.vod_loading_categories), color = DialbirdTextMuted, fontSize = 13.sp)
            }
        } else if (hasCategories) {
            LazyRow(
                modifier = Modifier
                    .selectableGroup()
                    .focusRequester(categoryRowFocusRequester)
                    .focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(uniqueCategories, key = { _, cat -> "vod_cat_${cat.id}_${cat.kind.name}" }) { idx, cat ->
                    val isFirstCat = idx == 0
                    val isLastCat = idx == uniqueCategories.lastIndex
                    DialbirdActionPill(
                        label = cat.name,
                        selected = vod.selectedCategoryId == cat.id,
                        selectable = true,
                        role = Role.Tab,
                        accentTint = DialbirdGold,
                        modifier = Modifier.focusProperties {
                            start = if (isFirstCat) FocusRequester.Cancel else FocusRequester.Default
                            end = if (isLastCat) FocusRequester.Cancel else FocusRequester.Default
                            up = searchFieldFocusRequester
                            down = if (vod.errorMessage == null && hasGridItems) {
                                gridEntryFocusRequester
                            } else {
                                FocusRequester.Default
                            }
                        },
                        onClick = { viewModel.selectIptvVodCategory(cat.id, cat.name) },
                    )
                }
            }
        }

        vod.errorMessage?.let { err ->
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
                Text(err, color = DialbirdWhite, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                DialbirdActionPill(
                    stringResource(Res.string.common_retry),
                    modifier = Modifier.focusProperties {
                        start = FocusRequester.Cancel
                        end = FocusRequester.Cancel
                    },
                    onClick = { viewModel.refreshActiveOnDemand() },
                )
            }
        }

        if (vod.isLoadingItems && vod.items.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = DialbirdAccentText)
            }
        } else if (visibleVodItems.isEmpty() && !vod.isLoadingCategories && !vod.hasMorePages) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.widthIn(max = 520.dp)) {
                    DialbirdInfoCard(
                        title = stringResource(Res.string.vod_no_items_found),
                        body = stringResource(Res.string.vod_search_placeholder),
                    )
                }
            }
        } else {
            val minCell = if (state.isTvDevice) 118.dp else if (isPhoneCompact) 104.dp else 132.dp
            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                val gridSpacing = 10.dp
                val columns = (((maxWidth - 8.dp + gridSpacing) / (minCell + gridSpacing)).toInt()).coerceAtLeast(1)
                val activeWatchlist = remember(state.vodWatchlist) { state.vodWatchlist.filter { !it.deleted } }
                val gridState = rememberLazyGridState()
                // M260: Keep focused "Load more" pill mounted while loading and continue focus onto the first appended item.
                var loadMoreFocused by remember { mutableStateOf(false) }
                var loadMoreRequestedFrom by remember { mutableStateOf<Int?>(null) }
                val leadingShelfItems = (if (vod.searchQuery.isBlank() && state.unifiedContinueWatching.isNotEmpty()) 1 else 0) +
                    (if (vod.searchQuery.isBlank() && activeWatchlist.isNotEmpty()) 1 else 0)
                LaunchedEffect(vod.isLoadingItems, visibleVodItems.size) {
                    if (vod.isLoadingItems) return@LaunchedEffect
                    val previousSize = loadMoreRequestedFrom ?: return@LaunchedEffect
                    loadMoreRequestedFrom = null
                    if (visibleVodItems.isEmpty() || (visibleVodItems.size <= previousSize && vod.hasMorePages)) {
                        return@LaunchedEffect
                    }
                    val target = previousSize.coerceAtMost(visibleVodItems.lastIndex)
                    gridState.scrollToItem(target + leadingShelfItems)
                    withFrameNanos { }
                    focusRestore.rememberRequester("vod_${visibleVodItems[target].id}").requestFocusSafely()
                }
                val gridScope = rememberCoroutineScope()
                val tvBottomClearancePx = with(LocalDensity.current) { 24.dp.toPx() }
                val leadingFullSpanItems =
                    (if (vod.searchQuery.isBlank() && state.unifiedContinueWatching.isNotEmpty()) 1 else 0) +
                    (if (vod.searchQuery.isBlank() && activeWatchlist.isNotEmpty()) 1 else 0)
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(columns),
                    horizontalArrangement = Arrangement.spacedBy(gridSpacing),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = if (state.isTvDevice) 72.dp else 24.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .focusRequester(gridEntryFocusRequester)
                        .focusGroup(),
                ) {
                    if (vod.searchQuery.isBlank() && state.unifiedContinueWatching.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "vod_smart_cw") {
                            UnifiedContinueWatchingShelf(
                                items = state.unifiedContinueWatching,
                                imageLoader = defaultImageLoader,
                                jfImageLoader = jfImageLoader,
                                plex = state.plex,
                                retryGeneration = retryGeneration,
                                isTvDevice = state.isTvDevice,
                                isPhoneCompact = isPhoneCompact,
                                onOpenItem = { viewModel.openUnifiedContinueWatchingItem(it) },
                            )
                        }
                    }
                    if (vod.searchQuery.isBlank() && activeWatchlist.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "vod_watchlist_shelf") {
                            VodWatchlistShelf(
                                items = activeWatchlist,
                                imageLoader = defaultImageLoader,
                                jfImageLoader = jfImageLoader,
                                retryGeneration = retryGeneration,
                                isTvDevice = state.isTvDevice,
                                isPhoneCompact = isPhoneCompact,
                                onOpenItem = { entry -> viewModel.openWatchlistEntry(entry) },
                                onToggleWatchlist = { entry -> viewModel.toggleVodWatchlist(entry) },
                            )
                        }
                    }
                    gridItemsIndexed(visibleVodItems, key = { _, it -> it.id }, contentType = { _, _ -> "iptv_vod_poster" }) { idx, item ->
                        val isFirstCol = (idx % columns) == 0
                        val isLastCol = (idx % columns) == (columns - 1) || idx == visibleVodItems.lastIndex
                        val prog = findIptvVodProgress(state.progressByKey, item.id)
                        val frac = if (prog != null && prog.durationMs > 0L && prog.positionMs > 0L) {
                            (prog.positionMs.toFloat() / prog.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val itemKind = if (item.kind == VodKind.SERIES) "iptv_series" else "iptv_movie"
                        val inWatchlist = remember(item.id, itemKind, item.sourceId, state.vodWatchlist) {
                            viewModel.isInVodWatchlist(item.id, itemKind, item.sourceId)
                        }
                        val wasFocusedRef = remember(item.id) { booleanArrayOf(false) }
                        VodPosterCardBase(
                            title = item.title,
                            subtitle = item.year.ifBlank { item.categoryName },
                            rating = item.rating,
                            posterUrl = item.posterUrl,
                            imageLoader = defaultImageLoader,
                            retryGeneration = retryGeneration,
                            progressFraction = frac,
                            remainingMs = prog?.let { remainingPlaybackMs(it.durationMs, it.positionMs) },
                            isInWatchlist = inWatchlist,
                            onToggleWatchlist = {
                                viewModel.toggleVodWatchlist(
                                    itemId = item.id,
                                    itemKind = itemKind,
                                    sourceId = item.sourceId,
                                    title = item.title,
                                    posterUrl = item.posterUrl,
                                    year = item.year,
                                )
                            },
                            isJellyfinArtwork = false,
                            modifier = Modifier
                                .focusRequester(focusRestore.rememberRequester("vod_${item.id}"))
                                .onFocusChanged { focusState ->
                                    val nowFocused = focusState.isFocused
                                    if (state.isTvDevice && nowFocused && !wasFocusedRef[0]) {
                                        wasFocusedRef[0] = true
                                        val gridIndex = leadingFullSpanItems + idx
                                        gridScope.launch {
                                            val layoutInfo = gridState.layoutInfo
                                            val visible = layoutInfo.visibleItemsInfo.firstOrNull { it.index == gridIndex }
                                            if (visible != null) {
                                                val itemBottom = visible.offset.y + visible.size.height
                                                val maxVisibleBottom = layoutInfo.viewportEndOffset - tvBottomClearancePx
                                                val overflow = itemBottom - maxVisibleBottom
                                                if (overflow > 1f) {
                                                    gridState.scrollBy(overflow)
                                                }
                                            }
                                        }
                                    } else if (!nowFocused) {
                                        wasFocusedRef[0] = false
                                    }
                                }
                                .focusProperties {
                                    start = if (isFirstCol) FocusRequester.Cancel else FocusRequester.Default
                                    end = if (isLastCol) FocusRequester.Cancel else FocusRequester.Default
                                },
                            onClick = {
                                focusRestore.mark("vod_${item.id}")
                                viewModel.openIptvVodDetail(item)
                            },
                        )
                    }
                    if (vod.hasMorePages) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "vod_load_more") {
                            Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                DialbirdActionPill(
                                    label = stringResource(if (vod.isLoadingItems) Res.string.common_loading else Res.string.vod_load_more),
                                    accentTint = DialbirdGold,
                                    onPillFocusChanged = { focused ->
                                        loadMoreFocused = focused
                                        if (!focused && vod.isLoadingItems) loadMoreRequestedFrom = null
                                    },
                                    modifier = Modifier.focusProperties {
                                        start = FocusRequester.Cancel
                                        end = FocusRequester.Cancel
                                    },
                                    onClick = {
                                        if (!vod.isLoadingItems) {
                                            if (loadMoreFocused) loadMoreRequestedFrom = visibleVodItems.size
                                            viewModel.loadMoreIptvVodItems()
                                        }
                                    },
                                )
                            }
                        }
                    }
                    if (vod.truncated) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "vod_truncated_note") {
                            Text(
                                text = stringResource(Res.string.vod_category_cap_note),
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
