package com.dialbird.app.ui.vod

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.desktopTvDpadFocusFallback
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import com.dialbird.shared.ui.generated.resources.*
import com.dialbird.app.ui.theme.LocalDialbirdColors
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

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

@OptIn(ExperimentalFoundationApi::class)
private class TvJellyfinGridBringIntoViewSpec(
    private val bottomClearancePx: Float,
) : BringIntoViewSpec {
    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float {
        if (containerSize <= 0f || size <= 0f) return 0f
        if (size >= containerSize) return offset
        val maxBottom = (containerSize - bottomClearancePx).coerceAtLeast(size)
        val trailingEdge = offset + size
        return when {
            offset < 0f -> offset
            trailingEdge > maxBottom -> trailingEdge - maxBottom
            else -> 0f
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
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
    FocusLibrarySearch(searchFieldFocusRequester)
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
    val personFilteredResume = remember(jf.resumeItems, state.personFilterQuery, state.tmdbMetadataByKey, showGrid) {
        if (showGrid) emptyList()
        else filterJellyfinItemsByPerson(jf.resumeItems, state.personFilterQuery, state.tmdbMetadataByKey)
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
    val showClearPill = searchDraft.isNotBlank() || jf.searchQuery.isNotBlank()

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
                            start = navigationFocusRequester ?: FocusRequester.Default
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
            ClubhouseTextField(
                value = searchDraft,
                onValueChange = { searchDraft = it },
                onSearch = { viewModel.updateJellyfinSearchQuery(searchDraft) },
                singleLine = true,
                placeholder = { Text(stringResource(Res.string.vod_search_placeholder), color = DialbirdTextMuted, fontSize = 13.sp) },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(searchFieldFocusRequester)
                    .focusProperties {
                        start = FocusRequester.Cancel
                        up = viewFocusReturn.resolve() ?: resolvedViewRowRequester
                        down = if (jf.homeError == null && artworkHealth.bannerState == null && hasPosterBody) {
                            bodyContentEntryRequester
                        } else {
                            FocusRequester.Default
                        }
                    },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.common_search),
                accentTint = DialbirdGold,
                selected = searchDraft.isNotBlank(),
                modifier = Modifier.focusProperties {
                    up = viewFocusReturn.resolve() ?: resolvedViewRowRequester
                    end = if (showClearPill) FocusRequester.Default else FocusRequester.Cancel
                },
                onClick = { viewModel.updateJellyfinSearchQuery(searchDraft) },
            )
            if (showClearPill) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_clear),
                    modifier = Modifier.focusProperties {
                        up = viewFocusReturn.resolve() ?: resolvedViewRowRequester
                        end = FocusRequester.Cancel
                    },
                    onClick = {
                        searchDraft = ""
                        viewModel.updateJellyfinSearchQuery("")
                    },
                )
            }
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
                Text(err, color = DialbirdWhite, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                DialbirdActionPill(
                    stringResource(Res.string.common_retry),
                    modifier = Modifier.focusProperties {
                        start = FocusRequester.Cancel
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
                            plex = state.plex,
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
                            title = stringResource(Res.string.vod_continue_watching),
                            items = personFilteredResume,
                            serverUrl = serverUrl,
                            cacheAccountKey = cacheAccountKey,
                            imageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
                            focusRestore = focusRestore,
                            shelfKeyPrefix = "jf_resume",
                            rowEntryFocusRequester = if (firstShelfKey == "jf_resume") bodyContentEntryRequester else null,
                            isInWatchlist = remember(state.vodWatchlist, viewModel) {
                                { item: JellyfinItem ->
                                    val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                    viewModel.isInVodWatchlist(item.id, kind, "jellyfin")
                                }
                            },
                            onToggleWatchlist = { item ->
                                val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                val poster = jellyfinWatchlistPosterUrl(serverUrl, item)
                                viewModel.toggleVodWatchlist(item.id, kind, "jellyfin", item.seriesName.ifBlank { item.name }, posterUrl = poster, year = item.productionYear?.toString().orEmpty())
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
                            focusRestore = focusRestore,
                            shelfKeyPrefix = "jf_nextup",
                            rowEntryFocusRequester = if (firstShelfKey == "jf_nextup") bodyContentEntryRequester else null,
                            isInWatchlist = remember(state.vodWatchlist, viewModel) {
                                { item: JellyfinItem ->
                                    val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                    viewModel.isInVodWatchlist(item.id, kind, "jellyfin")
                                }
                            },
                            onToggleWatchlist = { item ->
                                val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                val poster = jellyfinWatchlistPosterUrl(serverUrl, item)
                                viewModel.toggleVodWatchlist(item.id, kind, "jellyfin", item.seriesName.ifBlank { item.name }, posterUrl = poster, year = item.productionYear?.toString().orEmpty())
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
                            focusRestore = focusRestore,
                            shelfKeyPrefix = "jf_latest",
                            rowEntryFocusRequester = if (firstShelfKey == "jf_latest") bodyContentEntryRequester else null,
                            isInWatchlist = remember(state.vodWatchlist, viewModel) {
                                { item: JellyfinItem ->
                                    val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                    viewModel.isInVodWatchlist(item.id, kind, "jellyfin")
                                }
                            },
                            onToggleWatchlist = { item ->
                                val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                val poster = jellyfinWatchlistPosterUrl(serverUrl, item)
                                viewModel.toggleVodWatchlist(item.id, kind, "jellyfin", item.seriesName.ifBlank { item.name }, posterUrl = poster, year = item.productionYear?.toString().orEmpty())
                            },
                            onPosterTerminalResult = onPosterTerminalResult,
                            onClickItem = { item ->
                                focusRestore.mark("jf_latest_${item.id}")
                                viewModel.openJellyfinDetail(item)
                            },
                        )
                    }
                    if (personFilteredResume.isEmpty() && personFilteredNextUp.isEmpty() && personFilteredLatest.isEmpty() && !jf.isLoadingHome) {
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
                val minCell = if (state.isTvDevice) 104.dp else if (isPhoneCompact) 104.dp else 132.dp
                // M260: Keep focused "Load more" pill mounted while loading and continue focus onto the first appended item.
                val browseGridState = rememberLazyGridState()
                var loadMoreFocused by remember { mutableStateOf(false) }
                var loadMoreRequestedFrom by remember { mutableStateOf<Int?>(null) }
                LaunchedEffect(jf.isLoadingItems, visibleBrowseItems.size) {
                    if (jf.isLoadingItems) return@LaunchedEffect
                    val previousSize = loadMoreRequestedFrom ?: return@LaunchedEffect
                    loadMoreRequestedFrom = null
                    if (visibleBrowseItems.isEmpty() || (visibleBrowseItems.size <= previousSize && jf.browseHasMore)) {
                        return@LaunchedEffect
                    }
                    val target = previousSize.coerceAtMost(visibleBrowseItems.lastIndex)
                    browseGridState.scrollToItem(target)
                    withFrameNanos { }
                    focusRestore.rememberRequester("jf_browse_${visibleBrowseItems[target].id}").requestFocusSafely()
                }
                val tvBottomClearancePx = with(LocalDensity.current) { 24.dp.toPx() }
                val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
                val gridBringIntoViewSpec = remember(state.isTvDevice, tvBottomClearancePx, defaultBringIntoViewSpec) {
                    if (state.isTvDevice) TvJellyfinGridBringIntoViewSpec(tvBottomClearancePx) else defaultBringIntoViewSpec
                }
                BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val gridSpacing = 10.dp
                    val columns = (((maxWidth - 8.dp + gridSpacing) / (minCell + gridSpacing)).toInt()).coerceAtLeast(1)
                    CompositionLocalProvider(LocalBringIntoViewSpec provides gridBringIntoViewSpec) {
                        LazyVerticalGrid(
                            state = browseGridState,
                            columns = GridCells.Fixed(columns),
                            horizontalArrangement = Arrangement.spacedBy(gridSpacing),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            contentPadding = PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = if (state.isTvDevice) 72.dp else 24.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .focusRequester(bodyContentEntryRequester)
                                .focusGroup(),
                        ) {
                        gridItemsIndexed(visibleBrowseItems, key = { _, it -> it.id }, contentType = { _, _ -> "jf_poster" }) { idx, item ->
                            val isFirstCol = (idx % columns) == 0
                            val isLastCol = (idx % columns) == (columns - 1) || idx == visibleBrowseItems.lastIndex
                            val itemKind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                            val inWatchlist = remember(item.id, itemKind, state.vodWatchlist) {
                                viewModel.isInVodWatchlist(item.id, itemKind, "jellyfin")
                            }
                            JellyfinPosterCard(
                                item = item,
                                serverUrl = serverUrl,
                                cacheAccountKey = cacheAccountKey,
                                imageLoader = imageLoader,
                                retryGeneration = retryGeneration,
                                isInWatchlist = inWatchlist,
                                onToggleWatchlist = {
                                    val poster = jellyfinWatchlistPosterUrl(serverUrl, item)
                                    viewModel.toggleVodWatchlist(
                                        itemId = item.id,
                                        itemKind = itemKind,
                                        sourceId = "jellyfin",
                                        title = item.seriesName.ifBlank { item.name },
                                        posterUrl = poster,
                                        year = item.productionYear?.toString().orEmpty(),
                                    )
                                },
                                onPosterTerminalResult = onPosterTerminalResult,
                                modifier = Modifier
                                    .focusRequester(focusRestore.rememberRequester("jf_browse_${item.id}"))
                                    .focusProperties {
                                        start = if (isFirstCol) FocusRequester.Cancel else FocusRequester.Default
                                        end = if (isLastCol) FocusRequester.Cancel else FocusRequester.Default
                                    },
                                onClick = {
                                    focusRestore.mark("jf_browse_${item.id}")
                                    viewModel.openJellyfinDetail(item)
                                },
                            )
                        }
                        if (jf.browseHasMore) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "jf_load_more") {
                                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                    DialbirdActionPill(
                                        label = stringResource(if (jf.isLoadingItems) Res.string.common_loading else Res.string.vod_load_more),
                                        accentTint = DialbirdGold,
                                        onPillFocusChanged = { focused ->
                                            loadMoreFocused = focused
                                            if (!focused && jf.isLoadingItems) loadMoreRequestedFrom = null
                                        },
                                        modifier = Modifier.focusProperties {
                                            start = FocusRequester.Cancel
                                            end = FocusRequester.Cancel
                                        },
                                        onClick = {
                                            if (!jf.isLoadingItems) {
                                                if (loadMoreFocused) loadMoreRequestedFrom = visibleBrowseItems.size
                                                viewModel.loadMoreJellyfinBrowseItems()
                                            }
                                        },
                                    )
                                }
                            }
                        }
                        }
                    }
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
    focusRestore: TvFocusRestoreScope,
    shelfKeyPrefix: String,
    rowEntryFocusRequester: FocusRequester? = null,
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
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
        ) {
            itemsIndexed(uniqueItems, key = { _, it -> it.id }, contentType = { _, _ -> "jf_shelf" }) { idx, item ->
                val isFirst = idx == 0
                val isLast = idx == uniqueItems.lastIndex
                JellyfinPosterCard(
                    item = item,
                    landscape = wide,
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
                            start = if (isFirst) FocusRequester.Cancel else FocusRequester.Default
                            end = if (isLast) FocusRequester.Cancel else FocusRequester.Default
                        },
                    onClick = { onClickItem(item) },
                )
            }
        }
    }
}

internal fun jellyfinWatchlistPosterUrl(serverUrl: String, item: JellyfinItem): String {
    if (serverUrl.isBlank()) return ""
    val targetId = item.primaryImageItemId.ifBlank {
        if (item.type.equals("Episode", true) && item.primaryImageTag.isBlank() && item.seriesId.isNotBlank()) {
            item.seriesId
        } else {
            item.id
        }
    }
    val imageType = item.primaryImageType.ifBlank { "Primary" }
    return JellyfinClient.buildItemImageUrl(
        serverUrl = serverUrl,
        itemId = targetId,
        imageType = imageType,
        tag = item.primaryImageTag,
        maxWidth = 360,
        allowTagless = true,
    )
}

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
    onClick: () -> Unit,
) {
    val wide = landscape
    val imageWidth = if (wide) 448 else 280
    // VP2-01: Landscape resume cards should request Backdrop artwork rather than cropping 2:3 Primary posters.
    val useBackdrop = wide && item.backdropImageTag.isNotBlank()
    val targetId = if (useBackdrop) {
        item.id
    } else {
        item.primaryImageItemId.ifBlank {
            if (item.type.equals("Episode", true) && item.primaryImageTag.isBlank() && item.seriesId.isNotBlank()) {
                item.seriesId
            } else {
                item.id
            }
        }
    }
    val imageType = if (useBackdrop) "Backdrop" else item.primaryImageType.ifBlank { "Primary" }
    val imageTag = if (useBackdrop) item.backdropImageTag else item.primaryImageTag
    val imageUrl = remember(serverUrl, targetId, imageType, imageTag, imageWidth) {
        JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = imageTag,
            maxWidth = imageWidth,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = false,
        )
    }
    val rawOriginalUrl = remember(serverUrl, targetId, imageType, imageTag, imageWidth) {
        JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = imageTag,
            maxWidth = imageWidth,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = true,
        )
    }
    val forceJpgUrl = remember(serverUrl, targetId, imageType, imageTag, imageWidth) {
        JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = imageTag,
            maxWidth = imageWidth,
            allowTagless = true,
            forceJpg = true,
            rawOriginal = false,
        )
    }
    val stableCacheKey = remember(cacheAccountKey, targetId, imageType, imageTag, imageWidth) {
        if (imageTag.isNotBlank()) {
            "jf4:$cacheAccountKey:$targetId:$imageType:$imageTag:$imageWidth"
        } else {
            "jf4:$cacheAccountKey:$targetId:$imageType:$imageWidth"
        }
    }
    val progressFrac = if (item.durationMs > 0L && item.resumePositionMs > 0L) {
        (item.resumePositionMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val subtitle = when {
        item.type.equals("Episode", true) && item.seriesName.isNotBlank() -> {
            val se = if (item.seasonNumber != null && item.episodeNumber != null) "S${item.seasonNumber}E${item.episodeNumber} · " else ""
            "$se${item.seriesName}"
        }
        item.productionYear != null -> item.productionYear.toString()
        else -> item.type
    }

    VodPosterCardBase(
        title = item.name,
        subtitle = subtitle,
        rating = item.communityRating?.let { String.format(Locale.US, "%.1f", it) }.orEmpty(),
        posterUrl = if (imageLoader != null) imageUrl else "",
        rawOriginalUrl = if (imageLoader != null) rawOriginalUrl else "",
        forceJpgUrl = if (imageLoader != null) forceJpgUrl else "",
        imageLoader = imageLoader,
        retryGeneration = retryGeneration,
        progressFraction = progressFrac,
        landscape = wide,
        remainingMs = remainingPlaybackMs(item.durationMs, item.resumePositionMs),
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
