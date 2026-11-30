package com.dialbird.app.ui.vod

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.Coil
import coil.ImageLoader
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import coil.size.Precision
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.extractBadgeCode
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.PlexAccentText
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexCardDivider
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexDoubleRingCard
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexInfoCard
import com.dialbird.app.ui.theme.PlexLiveGreen
import com.dialbird.app.ui.theme.PlexMetadataTag
import com.dialbird.app.ui.theme.PlexObsidian
import com.dialbird.app.ui.theme.PlexRose
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind

private val VodBannerShape = RoundedCornerShape(10.dp)
private val VodRatingBadgeShape = RoundedCornerShape(6.dp)
private val VodHeroPosterShape = RoundedCornerShape(10.dp)
private val VodScrimBadgeFill = Color(0xD40A110E)
private val VodScrimRatingGold = Color(0xFFF3C969)
private val VodScrimProgressGreen = Color(0xFF4ADE80)
private val VodScrimTrack = Color(0x88000000)

@Composable
fun OnDemandScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    isPhoneCompact: Boolean,
    contentEntryFocusRequester: FocusRequester? = null,
    topTabFocusRequester: FocusRequester? = null,
) {
    LaunchedEffect(state.jellyfin.isConfigured, state.iptvVodEnabled, state.sources.size) {
        viewModel.ensureOnDemandTabLoaded()
    }

    val context = LocalContext.current
    val vodSources = remember(state.sources, state.iptvVodEnabled) {
        if (state.iptvVodEnabled) state.vodCapableSources else emptyList()
    }
    val showJellyfin = state.jellyfin.isConfigured
    val totalSources = (if (showJellyfin) 1 else 0) + vodSources.size
    val activeKey = state.selectedOnDemandSourceKey.takeIf { key ->
        (key == "jellyfin" && showJellyfin) || vodSources.any { it.id == key }
    } ?: when {
        showJellyfin -> "jellyfin"
        else -> vodSources.firstOrNull()?.id.orEmpty()
    }
    val bodyEntryRequester = remember { FocusRequester() }
    val sourceHeaderFocusRequester = remember { FocusRequester() }
    val refreshFocusRequester = remember { FocusRequester() }
    val focusRestore = rememberTvFocusRestoreScope()
    val headerTakesEntry = totalSources > 1
    val primarySourceFocus = contentEntryFocusRequester ?: sourceHeaderFocusRequester
    val hasActiveBody = (activeKey == "jellyfin" && showJellyfin) || (activeKey.isNotEmpty() && state.iptvVodEnabled)

    val detailModalOpen = state.jellyfin.selectedDetailItem != null || state.iptvVod.selectedDetail != null
    RestoreFocusOnOverlayDismiss(
        overlayOpen = detailModalOpen,
        restoreTargetProvider = { focusRestore.restoreTarget() ?: contentEntryFocusRequester ?: bodyEntryRequester },
        enabled = state.isTvDevice,
    )
    LaunchedEffect(state.pendingContentFocusRestore, state.returnToContentFocusSeq, state.isTvDevice) {
        if (state.pendingContentFocusRestore) {
            if (state.isTvDevice) {
                kotlinx.coroutines.delay(40L)
                val target = focusRestore.restoreTarget() ?: contentEntryFocusRequester ?: bodyEntryRequester
                val ok = runCatching { target.requestFocus() }.isSuccess
                if (!ok) runCatching { (contentEntryFocusRequester ?: refreshFocusRequester).requestFocus() }
            }
            viewModel.consumePendingContentFocusRestore()
        }
    }

    val jfOrigin: okhttp3.HttpUrl? = remember(state.jellyfin.serverUrl, state.jellyfin.isConfigured, state.jellyfin.sessionRevision, showJellyfin) {
        if (showJellyfin) viewModel.jellyfinServerOrigin() else null
    }
    val jfImageLoader = remember(context, jfOrigin, state.jellyfin.sessionRevision, showJellyfin) {
        if (showJellyfin) IptvHttpClient.jellyfinImageLoader(context, jfOrigin) else null
    }
    val defaultImageLoader = remember(context) { Coil.imageLoader(context) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header + source switcher (shown when >1 VOD source is active, plus refresh pill)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .then(if (topTabFocusRequester != null) Modifier.focusProperties { up = topTabFocusRequester } else Modifier),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (headerTakesEntry) {
                LazyRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showJellyfin) {
                        item(key = "src_jellyfin") {
                            PlexActionPill(
                                label = state.jellyfin.serverName.ifBlank { stringResource(R.string.jellyfin_label) },
                                selected = activeKey == "jellyfin",
                                accentTint = PlexGold,
                                focusRequester = if (activeKey == "jellyfin") primarySourceFocus else null,
                                modifier = Modifier.focusProperties { down = bodyEntryRequester },
                                onClick = { viewModel.selectOnDemandSource("jellyfin") },
                            )
                        }
                    }
                    itemsIndexed(vodSources, key = { _, src -> "src_${src.id}" }) { _, src ->
                        PlexActionPill(
                            label = src.name,
                            selected = activeKey == src.id,
                            accentTint = PlexGold,
                            focusRequester = if (activeKey == src.id) primarySourceFocus else null,
                            modifier = Modifier.focusProperties { down = bodyEntryRequester },
                            onClick = { viewModel.selectOnDemandSource(src.id) },
                        )
                    }
                }
            } else {
                Text(
                    text = if (activeKey == "jellyfin") {
                        state.jellyfin.serverName.ifBlank { stringResource(R.string.jellyfin_label) }
                    } else {
                        vodSources.firstOrNull()?.name ?: stringResource(R.string.nav_on_demand)
                    },
                    color = PlexWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.width(8.dp))
            PlexActionPill(
                label = stringResource(R.string.common_refresh),
                focusRequester = if (!hasActiveBody && !headerTakesEntry) {
                    contentEntryFocusRequester ?: refreshFocusRequester
                } else {
                    refreshFocusRequester
                },
                modifier = Modifier.focusProperties {
                    down = if (headerTakesEntry) {
                        bodyEntryRequester
                    } else if (hasActiveBody) {
                        contentEntryFocusRequester ?: bodyEntryRequester
                    } else {
                        refreshFocusRequester
                    }
                },
                onClick = { viewModel.refreshActiveOnDemand() },
            )
        }

        if (activeKey == "jellyfin" && showJellyfin) {
            JellyfinLibraryBody(
                state = state,
                viewModel = viewModel,
                imageLoader = jfImageLoader,
                isPhoneCompact = isPhoneCompact,
                focusRestore = focusRestore,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = if (headerTakesEntry) primarySourceFocus else refreshFocusRequester,
            )
        } else if (activeKey.isNotEmpty() && state.iptvVodEnabled) {
            IptvVodLibraryBody(
                state = state,
                viewModel = viewModel,
                defaultImageLoader = defaultImageLoader,
                isPhoneCompact = isPhoneCompact,
                focusRestore = focusRestore,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = if (headerTakesEntry) primarySourceFocus else refreshFocusRequester,
            )
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(modifier = Modifier.widthIn(max = 520.dp)) {
                    PlexInfoCard(
                        title = stringResource(R.string.nav_on_demand),
                        body = stringResource(R.string.vod_empty_disabled_hint),
                    )
                }
            }
        }
    }

    // Jellyfin item detail modal
    state.jellyfin.selectedDetailItem?.let { detailItem ->
        val jfCacheAccountKey = remember(state.jellyfin.serverUrl, state.jellyfin.username) {
            "${state.jellyfin.serverUrl.hashCode()}:${state.jellyfin.username.hashCode()}"
        }
        JellyfinDetailDialog(
            item = detailItem,
            serverUrl = state.jellyfin.serverUrl,
            cacheAccountKey = jfCacheAccountKey,
            imageLoader = jfImageLoader,
            seasons = state.jellyfin.detailSeasons,
            selectedSeasonId = state.jellyfin.selectedSeasonId,
            episodes = state.jellyfin.detailEpisodes,
            isLoading = state.jellyfin.isLoadingDetail,
            onSelectSeason = viewModel::selectJellyfinSeason,
            onPlayItem = { targetItem, nextEp, queue, startOver ->
                viewModel.dismissJellyfinDetail()
                viewModel.openJellyfinPlayback(
                    targetItem,
                    nextEpisode = nextEp,
                    episodeQueue = queue,
                    startOver = startOver,
                )
            },
            onDismiss = viewModel::dismissJellyfinDetail,
        )
    }

    // IPTV VOD item detail modal
    state.iptvVod.selectedDetail?.let { detail ->
        IptvVodDetailDialog(
            detail = detail,
            imageLoader = defaultImageLoader,
            isLoading = state.iptvVod.isLoadingDetail,
            progressByKey = state.progressByKey,
            onPlayMovie = { startOver ->
                viewModel.dismissIptvVodDetail()
                viewModel.openIptvVodPlayback(detail.item, startOver = startOver)
            },
            onPlayEpisode = { ep, nextEp, queue, startOver ->
                viewModel.dismissIptvVodDetail()
                viewModel.openIptvVodPlayback(
                    detail.item,
                    episode = ep,
                    nextEpisode = nextEp,
                    episodeQueue = queue,
                    startOver = startOver,
                )
            },
            onDismiss = viewModel::dismissIptvVodDetail,
        )
    }
}

@Composable
private fun JellyfinLibraryBody(
    state: MainUiState,
    viewModel: MainViewModel,
    imageLoader: ImageLoader?,
    isPhoneCompact: Boolean,
    focusRestore: TvFocusRestoreScope,
    entryFocusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
) {
    val jf = state.jellyfin
    val serverUrl = jf.serverUrl
    val cacheAccountKey = remember(serverUrl, jf.username) { "${serverUrl.hashCode()}:${jf.username.hashCode()}" }
    var searchDraft by remember(jf.searchQuery) { mutableStateOf(jf.searchQuery) }
    val selectedViewExists = jf.selectedViewId != null && jf.views.any { it.id == jf.selectedViewId }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (state.isTvDevice) 8.dp else 10.dp)) {
        // Folder views + quality selector row
        LazyRow(
            modifier = Modifier
                .focusGroup()
                .then(if (upFocusRequester != null) Modifier.focusProperties { up = upFocusRequester } else Modifier),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "jf_home") {
                PlexActionPill(
                    label = stringResource(R.string.vod_home),
                    selected = jf.selectedViewId == null && jf.searchQuery.isBlank(),
                    accentTint = PlexGold,
                    focusRequester = if (!selectedViewExists) entryFocusRequester else null,
                    onClick = { viewModel.selectJellyfinView(null) },
                )
            }
            items(jf.views, key = { "jf_view_${it.id}" }) { view ->
                PlexActionPill(
                    label = view.name,
                    selected = jf.selectedViewId == view.id,
                    accentTint = PlexGold,
                    focusRequester = if (jf.selectedViewId == view.id) entryFocusRequester else null,
                    onClick = { viewModel.selectJellyfinView(view.id) },
                )
            }
            item(key = "jf_quality_cycle") {
                val preset = JellyfinQualityPreset.fromBitrateBps(jf.maxStreamingBitrateBps)
                val nextPreset = JellyfinQualityPreset.entries[(preset.ordinal + 1) % JellyfinQualityPreset.entries.size]
                PlexActionPill(
                    label = stringResource(R.string.jellyfin_quality_pill, jellyfinPresetLabel(preset)),
                    accentTint = PlexLiveGreen,
                    selected = preset != JellyfinQualityPreset.AUTO_DIRECT,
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
                singleLine = true,
                placeholder = { Text(stringResource(R.string.vod_search_placeholder), color = PlexTextMuted, fontSize = 13.sp) },
                modifier = Modifier.weight(1f),
            )
            PlexActionPill(
                label = stringResource(R.string.common_search),
                accentTint = PlexGold,
                selected = searchDraft.isNotBlank(),
                onClick = { viewModel.updateJellyfinSearchQuery(searchDraft) },
            )
            if (searchDraft.isNotBlank() || jf.searchQuery.isNotBlank()) {
                PlexActionPill(
                    label = stringResource(R.string.common_clear),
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
                    .background(PlexRose.copy(alpha = 0.14f))
                    .border(1.dp, PlexRose.copy(alpha = 0.5f), VodBannerShape)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(err, color = PlexWhite, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                PlexActionPill(stringResource(R.string.common_retry), onClick = { viewModel.loadJellyfinHome(forceRefresh = true) })
            }
        }

        val showGrid = jf.selectedViewId != null || jf.searchQuery.isNotBlank()
        if (!showGrid) {
            if (jf.isLoadingHome && jf.resumeItems.isEmpty() && jf.latestItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = PlexGold)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    if (jf.resumeItems.isNotEmpty()) {
                        item(key = "jf_sec_resume") {
                            JellyfinShelfRow(
                                title = stringResource(R.string.vod_continue_watching),
                                items = jf.resumeItems,
                                serverUrl = serverUrl,
                                cacheAccountKey = cacheAccountKey,
                                imageLoader = imageLoader,
                                isTvDevice = state.isTvDevice,
                                isPhoneCompact = isPhoneCompact,
                                focusRestore = focusRestore,
                                shelfKeyPrefix = "jf_resume",
                                onClickItem = { item ->
                                    focusRestore.mark("jf_resume_${item.id}")
                                    viewModel.openJellyfinDetail(item)
                                },
                            )
                        }
                    }
                    if (jf.nextUpItems.isNotEmpty()) {
                        item(key = "jf_sec_nextup") {
                            JellyfinShelfRow(
                                title = stringResource(R.string.jellyfin_next_up),
                                items = jf.nextUpItems,
                                serverUrl = serverUrl,
                                cacheAccountKey = cacheAccountKey,
                                imageLoader = imageLoader,
                                isTvDevice = state.isTvDevice,
                                isPhoneCompact = isPhoneCompact,
                                focusRestore = focusRestore,
                                shelfKeyPrefix = "jf_nextup",
                                onClickItem = { item ->
                                    focusRestore.mark("jf_nextup_${item.id}")
                                    viewModel.openJellyfinDetail(item)
                                },
                            )
                        }
                    }
                    if (jf.latestItems.isNotEmpty()) {
                        item(key = "jf_sec_latest") {
                            JellyfinShelfRow(
                                title = stringResource(R.string.jellyfin_recently_added),
                                items = jf.latestItems,
                                serverUrl = serverUrl,
                                cacheAccountKey = cacheAccountKey,
                                imageLoader = imageLoader,
                                isTvDevice = state.isTvDevice,
                                isPhoneCompact = isPhoneCompact,
                                focusRestore = focusRestore,
                                shelfKeyPrefix = "jf_latest",
                                onClickItem = { item ->
                                    focusRestore.mark("jf_latest_${item.id}")
                                    viewModel.openJellyfinDetail(item)
                                },
                            )
                        }
                    }
                    if (jf.resumeItems.isEmpty() && jf.nextUpItems.isEmpty() && jf.latestItems.isEmpty() && !jf.isLoadingHome) {
                        item(key = "jf_empty") {
                            Box(Modifier.fillMaxWidth().padding(top = 12.dp), contentAlignment = Alignment.Center) {
                                Box(Modifier.widthIn(max = 520.dp)) {
                                    PlexInfoCard(
                                        title = stringResource(R.string.vod_no_items_found),
                                        body = stringResource(R.string.vod_search_placeholder),
                                        actionLabel = stringResource(R.string.common_refresh),
                                        onAction = { viewModel.loadJellyfinHome(forceRefresh = true) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            if (jf.isLoadingItems && jf.browseItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = PlexGold)
                }
            } else if (jf.browseItems.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(Modifier.widthIn(max = 520.dp)) {
                        PlexInfoCard(
                            title = stringResource(R.string.vod_no_items_found),
                            body = stringResource(R.string.vod_search_placeholder),
                        )
                    }
                }
            } else {
                val minCell = if (state.isTvDevice) 118.dp else if (isPhoneCompact) 104.dp else 132.dp
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minCell),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = 24.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(jf.browseItems, key = { it.id }, contentType = { "jf_poster" }) { item ->
                        JellyfinPosterCard(
                            item = item,
                            serverUrl = serverUrl,
                            cacheAccountKey = cacheAccountKey,
                            imageLoader = imageLoader,
                            modifier = Modifier.focusRequester(focusRestore.rememberRequester("jf_browse_${item.id}")),
                            onClick = {
                                focusRestore.mark("jf_browse_${item.id}")
                                viewModel.openJellyfinDetail(item)
                            },
                        )
                    }
                    if (jf.browseHasMore) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "jf_load_more") {
                            Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                PlexActionPill(
                                    label = stringResource(if (jf.isLoadingItems) R.string.common_loading else R.string.vod_load_more),
                                    enabled = !jf.isLoadingItems,
                                    accentTint = PlexGold,
                                    onClick = { viewModel.loadMoreJellyfinBrowseItems() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JellyfinShelfRow(
    title: String,
    items: List<JellyfinItem>,
    serverUrl: String,
    cacheAccountKey: String,
    imageLoader: ImageLoader?,
    isTvDevice: Boolean,
    isPhoneCompact: Boolean,
    focusRestore: TvFocusRestoreScope,
    shelfKeyPrefix: String,
    onClickItem: (JellyfinItem) -> Unit,
) {
    val cardWidth = if (isTvDevice) 114.dp else if (isPhoneCompact) 108.dp else 132.dp
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            color = PlexWhite,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
        ) {
            items(items, key = { it.id }, contentType = { "jf_shelf" }) { item ->
                JellyfinPosterCard(
                    item = item,
                    serverUrl = serverUrl,
                    cacheAccountKey = cacheAccountKey,
                    imageLoader = imageLoader,
                    modifier = Modifier
                        .width(cardWidth)
                        .focusRequester(focusRestore.rememberRequester("${shelfKeyPrefix}_${item.id}")),
                    onClick = { onClickItem(item) },
                )
            }
        }
    }
}

@Composable
private fun JellyfinPosterCard(
    item: JellyfinItem,
    serverUrl: String,
    cacheAccountKey: String,
    imageLoader: ImageLoader?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val targetId = item.primaryImageItemId.ifBlank {
        if (item.type.equals("Episode", true) && item.primaryImageTag.isBlank() && item.seriesId.isNotBlank()) {
            item.seriesId
        } else {
            item.id
        }
    }
    val imageType = item.primaryImageType.ifBlank { "Primary" }
    val allowTagless = item.type.equals("Episode", ignoreCase = true) && item.seriesId.isNotBlank()
    val imageUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, allowTagless) {
        JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = allowTagless,
        )
    }
    val stableCacheKey = remember(cacheAccountKey, targetId, imageType, item.primaryImageTag) {
        if (item.primaryImageTag.isNotBlank()) "jf3:$cacheAccountKey:$targetId:$imageType:${item.primaryImageTag}:280" else "jf3:$cacheAccountKey:$targetId:$imageType:280"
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
        rating = item.communityRating?.let { String.format(java.util.Locale.US, "%.1f", it) }.orEmpty(),
        posterUrl = if (imageLoader != null) imageUrl else "",
        imageLoader = imageLoader,
        progressFraction = progressFrac,
        decodeWidthPx = 280,
        decodeHeightPx = 420,
        cacheKey = stableCacheKey,
        modifier = modifier,
        onClick = onClick,
    )
}

@Composable
private fun IptvVodLibraryBody(
    state: MainUiState,
    viewModel: MainViewModel,
    defaultImageLoader: ImageLoader,
    isPhoneCompact: Boolean,
    focusRestore: TvFocusRestoreScope,
    entryFocusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
) {
    val vod = state.iptvVod
    var searchDraft by remember(vod.searchQuery) { mutableStateOf(vod.searchQuery) }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (state.isTvDevice) 8.dp else 10.dp)) {
        // Row 1: Movies / Series toggle (keeps DPAD_UP routing to source header/refresh cleanly).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .then(if (upFocusRequester != null) Modifier.focusProperties { up = upFocusRequester } else Modifier),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlexActionPill(
                label = stringResource(R.string.vod_movies),
                selected = vod.selectedKind == VodKind.MOVIE,
                accentTint = PlexGold,
                focusRequester = entryFocusRequester,
                onClick = { viewModel.selectIptvVodKind(VodKind.MOVIE) },
            )
            PlexActionPill(
                label = stringResource(R.string.vod_series),
                selected = vod.selectedKind == VodKind.SERIES,
                accentTint = PlexGold,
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
                singleLine = true,
                placeholder = { Text(stringResource(R.string.vod_search_placeholder), color = PlexTextMuted, fontSize = 13.sp) },
                modifier = Modifier.weight(1f),
            )
            PlexActionPill(
                label = stringResource(R.string.common_search),
                accentTint = PlexGold,
                selected = searchDraft.isNotBlank(),
                onClick = { viewModel.updateIptvVodSearchQuery(searchDraft) },
            )
            if (searchDraft.isNotBlank() || vod.searchQuery.isNotBlank()) {
                PlexActionPill(
                    label = stringResource(R.string.common_clear),
                    onClick = {
                        searchDraft = ""
                        viewModel.updateIptvVodSearchQuery("")
                    },
                )
            }
        }

        // Lazy Category Chips
        if (vod.isLoadingCategories && vod.categories.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(color = PlexGold, modifier = Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.vod_loading_categories), color = PlexTextMuted, fontSize = 13.sp)
            }
        } else if (vod.categories.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(vod.categories, key = { "vod_cat_${it.id}_${it.kind.name}" }) { cat ->
                    PlexActionPill(
                        label = cat.name,
                        selected = vod.selectedCategoryId == cat.id,
                        accentTint = PlexGold,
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
                    .background(PlexRose.copy(alpha = 0.14f))
                    .border(1.dp, PlexRose.copy(alpha = 0.5f), VodBannerShape)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(err, color = PlexWhite, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                PlexActionPill(stringResource(R.string.common_retry), onClick = { viewModel.refreshActiveOnDemand() })
            }
        }

        if (vod.isLoadingItems && vod.items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = PlexGold)
            }
        } else if (vod.items.isEmpty() && !vod.isLoadingCategories) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(Modifier.widthIn(max = 520.dp)) {
                    PlexInfoCard(
                        title = stringResource(R.string.vod_no_items_found),
                        body = stringResource(R.string.vod_search_placeholder),
                    )
                }
            }
        } else {
            val minCell = if (state.isTvDevice) 118.dp else if (isPhoneCompact) 104.dp else 132.dp
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minCell),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = 24.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(vod.items, key = { it.id }, contentType = { "iptv_vod_poster" }) { item ->
                    val prog = findIptvVodProgress(state.progressByKey, item.id)
                    val frac = if (prog != null && prog.durationMs > 0L && prog.positionMs > 0L) {
                        (prog.positionMs.toFloat() / prog.durationMs.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    VodPosterCardBase(
                        title = item.title,
                        subtitle = item.year.ifBlank { item.categoryName },
                        rating = item.rating,
                        posterUrl = item.posterUrl,
                        imageLoader = defaultImageLoader,
                        progressFraction = frac,
                        modifier = Modifier.focusRequester(focusRestore.rememberRequester("vod_${item.id}")),
                        onClick = {
                            focusRestore.mark("vod_${item.id}")
                            viewModel.openIptvVodDetail(item)
                        },
                    )
                }
                if (vod.hasMorePages) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "vod_load_more") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                            PlexActionPill(
                                label = stringResource(if (vod.isLoadingItems) R.string.common_loading else R.string.vod_load_more),
                                enabled = !vod.isLoadingItems,
                                accentTint = PlexGold,
                                onClick = { viewModel.loadMoreIptvVodItems() },
                            )
                        }
                    }
                }
                if (vod.truncated) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "vod_truncated_note") {
                        Text(
                            text = stringResource(R.string.vod_category_cap_note),
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

internal fun safeArtworkFailureDetail(t: Throwable): String {
    val msg = t.message.orEmpty()
    return when {
        msg.contains("cross-origin", ignoreCase = true) -> "cross-origin-blocked"
        msg.contains("private LAN", ignoreCase = true) || msg.contains("LAN-only", ignoreCase = true) -> "lan-zone-blocked"
        msg.contains("special address", ignoreCase = true) -> "special-ip-blocked"
        msg.contains("Too many redirects", ignoreCase = true) -> "too-many-redirects"
        msg.contains("redirect", ignoreCase = true) -> "redirect-blocked"
        msg.contains("unsafe", ignoreCase = true) -> "unsafe-url-blocked"
        msg.contains("NXDOMAIN", ignoreCase = true) -> "dns-nxdomain"
        t is javax.net.ssl.SSLException -> "tls-error"
        t is java.net.SocketTimeoutException -> "timeout"
        t is java.net.UnknownHostException -> "dns-error"
        else -> ""
    }
}

@Composable
private fun PosterMonogramPlaceholder(title: String) {
    val palette = LocalDialbirdColors.current
    val monogram = remember(title) { extractBadgeCode(title, maxGraphemes = 2, fallback = "TV") }
    val topColor = if (palette.isDark) Color(0xFF172420) else palette.pillIdle
    val botColor = if (palette.isDark) Color(0xFF0C1411) else palette.card
    val rimColor = palette.cardDivider
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawWithCache {
                val bgBrush = Brush.linearGradient(
                    colors = listOf(topColor, botColor),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                )
                val sw = 1.dp.toPx()
                val inset = 6.dp.toPx()
                val frameSize = Size((size.width - inset * 2f).coerceAtLeast(0f), (size.height - inset * 2f).coerceAtLeast(0f))
                val frameCr = CornerRadius(6.dp.toPx())
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRect(bgBrush)
                    if (frameSize.width > 0f && frameSize.height > 0f) {
                        drawRoundRect(rimColor, Offset(inset, inset), frameSize, frameCr, style = stroke)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = monogram,
            color = PlexTextMuted,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun VodPosterArtwork(
    title: String,
    posterUrl: String,
    imageLoader: ImageLoader?,
    decodeWidthPx: Int,
    decodeHeightPx: Int,
    cacheKey: String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (posterUrl.isNotBlank()) {
            val effectiveLoader = imageLoader ?: remember(context) { Coil.imageLoader(context) }
            val req = remember(context, posterUrl, decodeWidthPx, decodeHeightPx, cacheKey) {
                ImageRequest.Builder(context)
                    .data(posterUrl)
                    .size(decodeWidthPx, decodeHeightPx)
                    .precision(Precision.INEXACT)
                    .bitmapConfig(Bitmap.Config.ARGB_8888)
                    .allowHardware(false)
                    .allowRgb565(false)
                    .apply {
                        if (!cacheKey.isNullOrBlank()) {
                            memoryCacheKey(cacheKey)
                            diskCacheKey(cacheKey)
                        }
                    }
                    .crossfade(false)
                    .build()
            }
            val painter = rememberAsyncImagePainter(
                model = req,
                imageLoader = effectiveLoader,
                contentScale = ContentScale.Crop,
                onError = { err ->
                    val t = err.result.throwable
                    val httpCode = (t as? coil.network.HttpException)?.response?.code
                    val safeDetail = safeArtworkFailureDetail(t)
                    Log.w(
                        "DialbirdArtwork",
                        "Poster load failed (${t.javaClass.simpleName}${if (httpCode != null) " HTTP $httpCode" else ""}${if (safeDetail.isNotEmpty()) ": $safeDetail" else ""})",
                    )
                },
            )
            if (painter.state is AsyncImagePainter.State.Success) {
                Image(
                    painter = painter,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                PosterMonogramPlaceholder(title)
            }
        } else {
            PosterMonogramPlaceholder(title)
        }
    }
}

@Composable
private fun VodPosterCardBase(
    title: String,
    subtitle: String,
    rating: String,
    posterUrl: String,
    imageLoader: ImageLoader?,
    progressFraction: Float,
    modifier: Modifier = Modifier,
    decodeWidthPx: Int = 280,
    decodeHeightPx: Int = 420,
    cacheKey: String? = null,
    onClick: () -> Unit,
) {
    PlexDoubleRingCard(
        modifier = modifier,
        onClick = onClick,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f),
                contentAlignment = Alignment.Center,
            ) {
                VodPosterArtwork(
                    title = title,
                    posterUrl = posterUrl,
                    imageLoader = imageLoader,
                    decodeWidthPx = decodeWidthPx,
                    decodeHeightPx = decodeHeightPx,
                    cacheKey = cacheKey,
                    modifier = Modifier.fillMaxSize(),
                )
                if (rating.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .clip(VodRatingBadgeShape)
                            .background(VodScrimBadgeFill)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "★ $rating",
                            color = VodScrimRatingGold,
                            style = TabularTextStyle,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (progressFraction > 0.01f) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .height(4.dp)
                                .drawBehind {
                                    drawRect(VodScrimTrack)
                                    val w = (size.width * progressFraction.coerceIn(0f, 1f)).coerceAtLeast(0f)
                                    if (w > 0f) {
                                        drawRect(VodScrimProgressGreen, size = Size(w, size.height))
                                    }
                                },
                        )
                    }
                }
            }
            // Transparent over PlexDoubleRingCard's own surface so TV cardFocused elevation shines through with zero overdraw.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = PlexWhite,
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle.ifBlank { " " },
                    color = PlexTextMuted,
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun findIptvVodProgress(
    progressByKey: Map<String, PlaybackProgressEntity>,
    itemId: String,
): PlaybackProgressEntity? =
    progressByKey[PlaybackProgressEntity.buildKey("iptv_vod", itemId)]
        ?: progressByKey[PlaybackProgressEntity.buildKey("vod", itemId)]

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JellyfinDetailDialog(
    item: JellyfinItem,
    serverUrl: String,
    cacheAccountKey: String,
    imageLoader: ImageLoader?,
    seasons: List<JellyfinItem>,
    selectedSeasonId: String?,
    episodes: List<JellyfinItem>,
    isLoading: Boolean,
    onSelectSeason: (String) -> Unit,
    onPlayItem: (JellyfinItem, JellyfinItem?, List<JellyfinItem>, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val isSeries = item.type.equals("Series", ignoreCase = true)
    val primaryActionFocus = remember { FocusRequester() }
    val seasonRowState = androidx.compose.foundation.lazy.rememberLazyListState()
    val effectiveSeasonId = remember(seasons, selectedSeasonId) {
        selectedSeasonId?.takeIf { id -> seasons.any { it.id == id } } ?: seasons.firstOrNull()?.id
    }
    val effectiveSeasonIdx = remember(seasons, effectiveSeasonId) {
        seasons.indexOfFirst { it.id == effectiveSeasonId }.coerceAtLeast(0)
    }
    val hasPrimaryTarget = !isSeries || seasons.isNotEmpty() || (!isLoading && episodes.isNotEmpty())
    val isTvDialog = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val isKeyboardDialog = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard
    LaunchedEffect(isSeries, effectiveSeasonIdx, seasons.size, isTvDialog, isKeyboardDialog) {
        if (isSeries && seasons.isNotEmpty()) {
            seasonRowState.scrollToItem(effectiveSeasonIdx)
            if (isTvDialog || isKeyboardDialog) {
                androidx.compose.runtime.withFrameNanos { }
                runCatching { primaryActionFocus.requestFocus() }
            }
        }
    }
    val targetId = item.primaryImageItemId.ifBlank {
        if (item.type.equals("Episode", true) && item.primaryImageTag.isBlank() && item.seriesId.isNotBlank()) item.seriesId else item.id
    }
    val imageType = item.primaryImageType.ifBlank { "Primary" }
    val allowTagless = item.type.equals("Episode", ignoreCase = true) && item.seriesId.isNotBlank()
    val heroPosterUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, allowTagless, imageLoader) {
        if (imageLoader == null) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = allowTagless,
        )
    }
    val heroCacheKey = remember(cacheAccountKey, targetId, imageType, item.primaryImageTag) {
        if (item.primaryImageTag.isNotBlank()) "jf3:$cacheAccountKey:$targetId:$imageType:${item.primaryImageTag}:280" else "jf3:$cacheAccountKey:$targetId:$imageType:280"
    }

    AdaptiveDialogScaffold(
        title = item.name,
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryTarget },
        autoFocusCloseOnTv = true,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "hero_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    VodPosterArtwork(
                        title = item.name,
                        posterUrl = heroPosterUrl,
                        imageLoader = imageLoader,
                        decodeWidthPx = 280,
                        decodeHeightPx = 420,
                        cacheKey = heroCacheKey,
                        modifier = Modifier
                            .width(84.dp)
                            .height(126.dp)
                            .clip(VodHeroPosterShape)
                            .border(1.dp, PlexCardDivider, VodHeroPosterShape),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            item.productionYear?.let { PlexMetadataTag(it.toString(), PlexAccentText) }
                            item.officialRating.takeIf { it.isNotBlank() }?.let { PlexMetadataTag(it, PlexTextMuted) }
                            item.communityRating?.let { PlexMetadataTag(String.format(java.util.Locale.US, "★ %.1f", it), PlexAccentText) }
                            if (item.durationMs > 0L) {
                                PlexMetadataTag(stringResource(R.string.common_minutes_short, (item.durationMs / 60_000L).toInt().coerceAtLeast(1)), PlexLiveGreen)
                            }
                        }
                        if (item.genres.isNotEmpty()) {
                            Text(item.genres.joinToString(" · "), color = PlexTextMuted, fontSize = 12.sp)
                        }
                        if (item.overview.isNotBlank()) {
                            Text(item.overview, color = PlexWhite, fontSize = 13.sp, lineHeight = 19.sp)
                        }
                    }
                }
            }
            if (!isSeries) {
                item(key = "movie_actions") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val hasResume = item.resumePositionMs >= 5_000L
                        PlexActionPill(
                            label = stringResource(if (hasResume) R.string.vod_resume else R.string.common_play),
                            selected = true,
                            accentTint = PlexLiveGreen,
                            focusRequester = primaryActionFocus,
                            onClick = { onPlayItem(item, null, emptyList(), false) },
                        )
                        if (hasResume) {
                            PlexActionPill(
                                label = stringResource(R.string.vod_play_from_start),
                                accentTint = PlexGold,
                                onClick = { onPlayItem(item, null, emptyList(), true) },
                            )
                        }
                    }
                }
            } else {
                if (seasons.isNotEmpty()) {
                    item(key = "seasons", contentType = "jf_seasons_row") {
                        LazyRow(state = seasonRowState, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(seasons, key = { _, s -> s.id }, contentType = { _, _ -> "jf_season" }) { _, season ->
                                val isPrimarySeason = season.id == effectiveSeasonId
                                PlexActionPill(
                                    label = season.name,
                                    selected = season.id == effectiveSeasonId,
                                    accentTint = PlexGold,
                                    focusRequester = if (isPrimarySeason) primaryActionFocus else null,
                                    onClick = { onSelectSeason(season.id) },
                                )
                            }
                        }
                    }
                }
                if (isLoading) {
                    item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = PlexGold)
                        }
                    }
                } else {
                    itemsIndexed(episodes, key = { _, ep -> ep.id }, contentType = { _, _ -> "jf_episode" }) { idx, ep ->
                        val nextEp = episodes.getOrNull(idx + 1)
                        val epCode = if (ep.seasonNumber != null && ep.episodeNumber != null) {
                            "S${ep.seasonNumber}E${ep.episodeNumber} · "
                        } else ""
                        val epFrac = if (ep.durationMs > 0L && ep.resumePositionMs >= 5_000L) {
                            (ep.resumePositionMs.toFloat() / ep.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        PlexDoubleRingCard(
                            modifier = Modifier.fillMaxWidth().let {
                                if (seasons.isEmpty() && idx == 0) it.focusRequester(primaryActionFocus) else it
                            },
                            onClick = { onPlayItem(ep, nextEp, episodes, false) },
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "$epCode${ep.name}",
                                        color = PlexWhite,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (ep.durationMs > 0L) {
                                        Text(
                                            text = stringResource(R.string.common_minutes_short, (ep.durationMs / 60_000L).toInt().coerceAtLeast(1)),
                                            color = PlexTextMuted,
                                            style = TabularTextStyle,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                        )
                                    }
                                    if (ep.played) {
                                        PlexMetadataTag(stringResource(R.string.vod_watched), PlexLiveGreen)
                                    } else if (ep.resumePositionMs >= 5_000L) {
                                        PlexMetadataTag(stringResource(R.string.vod_resume), PlexAccentText)
                                    }
                                }
                                if (ep.overview.isNotBlank()) {
                                    Text(ep.overview, color = PlexTextMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                if (epFrac > 0.01f && !ep.played) {
                                    val barTrack = PlexCardDivider
                                    val barFill = PlexLiveGreen
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(3.dp)
                                                .drawBehind {
                                                    val r = size.height / 2f
                                                    drawRoundRect(barTrack, cornerRadius = CornerRadius(r, r))
                                                    drawRoundRect(barFill, size = Size(size.width * epFrac, size.height), cornerRadius = CornerRadius(r, r))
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IptvVodDetailDialog(
    detail: VodDetailInfo,
    imageLoader: ImageLoader,
    isLoading: Boolean,
    progressByKey: Map<String, PlaybackProgressEntity>,
    onPlayMovie: (startOver: Boolean) -> Unit,
    onPlayEpisode: (VodEpisodeItem, VodEpisodeItem?, List<VodEpisodeItem>, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val item = detail.item
    val sortedSeasons = remember(detail.seasons) { detail.seasons.keys.sorted() }
    var selectedSeason by remember(sortedSeasons) { mutableStateOf(sortedSeasons.firstOrNull() ?: 1) }
    val allFlat = remember(detail.seasons) { detail.seasons.entries.sortedBy { it.key }.flatMap { it.value } }
    val nextByEpisodeId = remember(allFlat) {
        buildMap(allFlat.size) {
            for (i in 0 until allFlat.size - 1) {
                put(allFlat[i].id, allFlat[i + 1])
            }
        }
    }
    val primaryActionFocus = remember { FocusRequester() }
    val hasPrimaryTarget = item.kind == VodKind.MOVIE || sortedSeasons.isNotEmpty()
    val effectiveSeason = if (selectedSeason in sortedSeasons) selectedSeason else (sortedSeasons.firstOrNull() ?: selectedSeason)

    AdaptiveDialogScaffold(
        title = item.title,
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryTarget },
        autoFocusCloseOnTv = true,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "hero_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    VodPosterArtwork(
                        title = item.title,
                        posterUrl = item.posterUrl,
                        imageLoader = imageLoader,
                        decodeWidthPx = 280,
                        decodeHeightPx = 420,
                        cacheKey = null,
                        modifier = Modifier
                            .width(84.dp)
                            .height(126.dp)
                            .clip(VodHeroPosterShape)
                            .border(1.dp, PlexCardDivider, VodHeroPosterShape),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            item.year.takeIf { it.isNotBlank() }?.let { PlexMetadataTag(it, PlexAccentText) }
                            item.rating.takeIf { it.isNotBlank() }?.let { PlexMetadataTag("★ $it", PlexAccentText) }
                            if (detail.durationSec > 0) {
                                PlexMetadataTag(stringResource(R.string.common_minutes_short, (detail.durationSec / 60).coerceAtLeast(1)), PlexLiveGreen)
                            }
                        }
                        if (detail.genre.isNotBlank()) {
                            Text(detail.genre, color = PlexTextMuted, fontSize = 12.sp)
                        }
                        if (detail.plot.isNotBlank()) {
                            Text(detail.plot, color = PlexWhite, fontSize = 13.sp, lineHeight = 19.sp)
                        }
                        if (detail.cast.isNotBlank()) {
                            Text(detail.cast, color = PlexTextMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            if (item.kind == VodKind.MOVIE) {
                item(key = "movie_actions") {
                    val prog = findIptvVodProgress(progressByKey, item.id)
                    val hasResume = prog != null && prog.positionMs >= 5_000L
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PlexActionPill(
                            label = stringResource(if (hasResume) R.string.vod_resume else R.string.common_play),
                            selected = true,
                            accentTint = PlexLiveGreen,
                            focusRequester = primaryActionFocus,
                            onClick = { onPlayMovie(false) },
                        )
                        if (hasResume) {
                            PlexActionPill(
                                label = stringResource(R.string.vod_play_from_start),
                                accentTint = PlexGold,
                                onClick = { onPlayMovie(true) },
                            )
                        }
                    }
                }
            } else {
                if (isLoading && sortedSeasons.isEmpty()) {
                    item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = PlexGold)
                        }
                    }
                } else if (sortedSeasons.isNotEmpty()) {
                    item(key = "seasons") {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(sortedSeasons, key = { _, seasonNum -> "season_$seasonNum" }, contentType = { _, _ -> "vod_season" }) { _, seasonNum ->
                                PlexActionPill(
                                    label = stringResource(R.string.vod_season_label, seasonNum),
                                    selected = effectiveSeason == seasonNum,
                                    accentTint = PlexGold,
                                    focusRequester = if (effectiveSeason == seasonNum) primaryActionFocus else null,
                                    onClick = { selectedSeason = seasonNum },
                                )
                            }
                        }
                    }
                    val episodes = detail.seasons[effectiveSeason].orEmpty()
                    items(episodes, key = { it.id }, contentType = { "vod_episode" }) { ep ->
                        val nextEp = nextByEpisodeId[ep.id]
                        val epProg = findIptvVodProgress(progressByKey, ep.id)
                        val epFrac = if (epProg != null && epProg.durationMs > 0L && epProg.positionMs >= 5_000L) {
                            (epProg.positionMs.toFloat() / epProg.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        PlexDoubleRingCard(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { onPlayEpisode(ep, nextEp, allFlat, false) },
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "S${ep.seasonNumber}E${ep.episodeNumber} · ${ep.title}",
                                        color = PlexWhite,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (ep.durationSec > 0) {
                                        Text(
                                            text = stringResource(R.string.common_minutes_short, (ep.durationSec / 60).coerceAtLeast(1)),
                                            color = PlexTextMuted,
                                            style = TabularTextStyle,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                        )
                                    }
                                    if (epProg != null && epProg.positionMs >= 5_000L) {
                                        PlexMetadataTag(stringResource(R.string.vod_resume), PlexAccentText)
                                    }
                                }
                                if (ep.overview.isNotBlank()) {
                                    Text(ep.overview, color = PlexTextMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                if (epFrac > 0.01f) {
                                    val barTrack = PlexCardDivider
                                    val barFill = PlexLiveGreen
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(3.dp)
                                                .drawBehind {
                                                    val r = size.height / 2f
                                                    drawRoundRect(barTrack, cornerRadius = CornerRadius(r, r))
                                                    drawRoundRect(barFill, size = Size(size.width * epFrac, size.height), cornerRadius = CornerRadius(r, r))
                                                },
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    item(key = "no_episodes") {
                        Text(stringResource(R.string.vod_no_episodes_found), color = PlexTextMuted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
fun jellyfinPresetLabel(preset: JellyfinQualityPreset): String = when (preset) {
    JellyfinQualityPreset.AUTO_DIRECT -> stringResource(R.string.jellyfin_quality_auto)
    JellyfinQualityPreset.HD_1080P_10M -> stringResource(R.string.jellyfin_quality_1080p)
    JellyfinQualityPreset.HD_720P_4M -> stringResource(R.string.jellyfin_quality_720p)
    JellyfinQualityPreset.SD_480P_1_5M -> stringResource(R.string.jellyfin_quality_480p)
}
