package com.dialbird.app.ui.vod

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.Extras
import coil3.ImageLoader
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.network.HttpException
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.NonImageArtworkResponseException
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformLogging
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.configureSoftwareArgb8888
import com.dialbird.app.ui.extractBadgeCode
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.rememberSaveableTvFocusRestoreScope
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import java.util.Locale

private val VodBannerShape = RoundedCornerShape(10.dp)
private val VodRatingBadgeShape = RoundedCornerShape(6.dp)
private val VodHeroPosterShape = RoundedCornerShape(10.dp)
private val VodScrimBadgeFill = Color(0xD40A110E)
private val VodScrimRatingGold = Color(0xFFF3C969)
private val VodScrimProgressGreen = Color(0xFF4ADE80)
private val VodScrimTrack = Color(0x88000000)

private class RowFocusReturnTarget {
    var lastFocusedKey: String? = null
    val attached = HashMap<String, FocusRequester>()

    fun resolve(fallbackKey: String? = null): FocusRequester? {
        val last = lastFocusedKey
        if (last != null) {
            attached[last]?.let { return it }
        }
        return if (fallbackKey != null) attached[fallbackKey] else null
    }
}

@Composable
private fun rememberRowItemFocusRequester(
    target: RowFocusReturnTarget,
    itemKey: String,
): FocusRequester {
    val requester = remember(itemKey) { FocusRequester() }
    DisposableEffect(target, itemKey, requester) {
        target.attached[itemKey] = requester
        onDispose {
            if (target.attached[itemKey] === requester) {
                target.attached.remove(itemKey)
            }
        }
    }
    return requester
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun OnDemandScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    isPhoneCompact: Boolean,
    contentEntryFocusRequester: FocusRequester? = null,
    navigationFocusRequester: FocusRequester? = null,
) {
    LaunchedEffect(
        state.enabledModules,
        state.plex.isConfigured,
        state.jellyfin.isConfigured,
        state.iptvVodEnabled,
        state.sources.size,
    ) {
        viewModel.ensureOnDemandTabLoaded()
    }

    val artworkHost = rememberPlatformArtworkHost()
    val mods = state.enabledModules
    val showPlex = mods.plex
    val vodSources = remember(state.sources, state.iptvVodEnabled, mods.iptvVod) {
        if (mods.iptvVod && state.iptvVodEnabled) state.vodCapableSources else emptyList()
    }
    val showJellyfin = mods.jellyfin && state.jellyfin.isConfigured
    val totalSources = (if (showPlex) 1 else 0) + (if (showJellyfin) 1 else 0) + vodSources.size
    val activeWatchlist = remember(state.vodWatchlist) { state.vodWatchlist.filter { !it.deleted } }
    val showWatchlistTab = !mods.isPlexOnly && (activeWatchlist.isNotEmpty() || state.unifiedContinueWatching.isNotEmpty())
    var downloadsTabSelected by remember { mutableStateOf(false) }
    var watchlistTabSelected by remember { mutableStateOf(false) }
    LaunchedEffect(showWatchlistTab) {
        if (!showWatchlistTab && watchlistTabSelected) watchlistTabSelected = false
    }
    val activeKey = state.selectedOnDemandSourceKey.takeIf { key ->
        (key == "plex" && showPlex) ||
            (key == "jellyfin" && showJellyfin) ||
            vodSources.any { it.id == key }
    } ?: when {
        showPlex -> "plex"
        showJellyfin -> "jellyfin"
        else -> vodSources.firstOrNull()?.id.orEmpty()
    }
    val bodyEntryRequester = remember { FocusRequester() }
    val sourceHeaderFocusRequester = remember { FocusRequester() }
    val refreshFocusRequester = remember { FocusRequester() }
    val focusRestore = rememberSaveableTvFocusRestoreScope()
    val totalTabs = if (mods.isPlexOnly) 1 else totalSources + 1 + (if (showWatchlistTab) 1 else 0)
    val headerTakesEntry = !mods.isPlexOnly
    LaunchedEffect(mods.isPlexOnly, totalSources, downloadsTabSelected, watchlistTabSelected) {
        if (mods.isPlexOnly) {
            if (downloadsTabSelected) downloadsTabSelected = false
            if (watchlistTabSelected) watchlistTabSelected = false
        } else if (totalSources == 0 && !downloadsTabSelected && !watchlistTabSelected) {
            downloadsTabSelected = true
        }
    }
    val headerFocusReturn = remember { RowFocusReturnTarget() }
    val primarySourceFocus = contentEntryFocusRequester ?: sourceHeaderFocusRequester
    val hasActiveBody = downloadsTabSelected || watchlistTabSelected ||
        (activeKey == "plex" && showPlex) ||
        (activeKey == "jellyfin" && showJellyfin) ||
        (activeKey.isNotEmpty() && mods.iptvVod && state.iptvVodEnabled)
    val hasFocusableBody = when {
        watchlistTabSelected -> state.unifiedContinueWatching.isNotEmpty() || activeWatchlist.isNotEmpty()
        downloadsTabSelected -> state.vodDownloads.isNotEmpty()
        activeKey == "plex" && showPlex -> true
        activeKey == "jellyfin" && showJellyfin -> true
        activeKey.isNotEmpty() && mods.iptvVod && state.iptvVodEnabled -> true
        else -> false
    }

    var artworkRetryGen by remember { mutableIntStateOf(0) }
    var lastSeenSessionRevision by remember { mutableIntStateOf(state.jellyfin.sessionRevision) }
    LaunchedEffect(state.jellyfin.sessionRevision) {
        if (state.jellyfin.sessionRevision != lastSeenSessionRevision) {
            lastSeenSessionRevision = state.jellyfin.sessionRevision
            artworkRetryGen++
        }
    }

    val sourceRowState = rememberLazyListState()
    val activeSourceIndex = remember(activeKey, showPlex, showJellyfin, vodSources, downloadsTabSelected, watchlistTabSelected, showWatchlistTab) {
        when {
            watchlistTabSelected && showWatchlistTab -> totalSources + 1
            downloadsTabSelected -> totalSources
            showPlex && activeKey == "plex" -> 0
            showJellyfin && activeKey == "jellyfin" -> if (showPlex) 1 else 0
            else -> {
                val vodIdx = vodSources.indexOfFirst { it.id == activeKey }
                val offset = (if (showPlex) 1 else 0) + (if (showJellyfin) 1 else 0)
                if (vodIdx >= 0) vodIdx + offset else 0
            }
        }
    }
    LaunchedEffect(headerTakesEntry, activeSourceIndex, totalTabs) {
        if (headerTakesEntry && totalTabs > 0) {
            sourceRowState.scrollToItem(activeSourceIndex.coerceIn(0, totalTabs - 1))
        }
    }

    val detailModalOpen = state.plex.detailItem != null ||
        state.jellyfin.selectedDetailItem != null ||
        state.iptvVod.selectedDetail != null
    RestoreFocusOnOverlayDismiss(
        overlayOpen = detailModalOpen,
        restoreTargetProvider = { focusRestore.restoreTarget() ?: contentEntryFocusRequester ?: bodyEntryRequester },
        fallbackTargetProvider = { if (hasActiveBody) (contentEntryFocusRequester ?: bodyEntryRequester) else refreshFocusRequester },
        enabled = state.isTvDevice,
    )
    LaunchedEffect(state.pendingContentFocusRestore, state.returnToContentFocusSeq, state.isTvDevice) {
        if (state.pendingContentFocusRestore) {
            var restored = !state.isTvDevice
            if (state.isTvDevice) {
                kotlinx.coroutines.delay(40L)
                val target = focusRestore.restoreTarget() ?: contentEntryFocusRequester ?: bodyEntryRequester
                restored = runCatching { target.requestFocus() }.getOrDefault(false)
                if (!restored) {
                    androidx.compose.runtime.withFrameNanos { }
                    restored = runCatching { (contentEntryFocusRequester ?: refreshFocusRequester).requestFocus() }.getOrDefault(false)
                }
            }
            if (restored) {
                viewModel.consumePendingContentFocusRestore()
            } else {
                // Consume after one final frame fallback only if focusable nodes haven't mounted yet.
                androidx.compose.runtime.withFrameNanos { }
                runCatching { (contentEntryFocusRequester ?: refreshFocusRequester).requestFocus() }
                viewModel.consumePendingContentFocusRestore()
            }
        }
    }

    val jfOrigin: okhttp3.HttpUrl? = remember(state.jellyfin.serverUrl, state.jellyfin.isConfigured, state.jellyfin.sessionRevision, showJellyfin) {
        if (showJellyfin) viewModel.jellyfinServerHttpOrigin() else null
    }
    val jfImageLoader = remember(artworkHost, jfOrigin, state.jellyfin.sessionRevision, showJellyfin) {
        if (showJellyfin) artworkHost.getOrCreateJellyfinImageLoader(jfOrigin) else null
    }
    val defaultImageLoader = remember(artworkHost) { artworkHost.defaultImageLoader() }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header + source switcher (shown when >1 VOD source is active, plus refresh pill)
        val refreshRequester = if (!hasActiveBody && !headerTakesEntry) {
            contentEntryFocusRequester ?: refreshFocusRequester
        } else {
            refreshFocusRequester
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (headerTakesEntry) {
                // Attach up/down/edge directly on item pills because LazyRow's internal ScrollableNode owns
                // a FocusTargetNode that stops descendant fetchFocusProperties() from seeing outer focusProperties.
                LazyRow(
                    state = sourceRowState,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(primarySourceFocus)
                        .focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showPlex) {
                        item(key = "src_plex") {
                            val pillReq = rememberRowItemFocusRequester(headerFocusReturn, "plex")
                            DialbirdActionPill(
                                label = state.plex.serverName.ifBlank { stringResource(Res.string.plex_label) },
                                selected = !downloadsTabSelected && !watchlistTabSelected && activeKey == "plex",
                                accentTint = DialbirdGold,
                                focusRequester = pillReq,
                                onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "plex" },
                                modifier = Modifier.focusProperties {
                                    start = navigationFocusRequester ?: FocusRequester.Cancel
                                    down = if (hasFocusableBody) bodyEntryRequester else FocusRequester.Default
                                },
                                onClick = {
                                    downloadsTabSelected = false
                                    watchlistTabSelected = false
                                    viewModel.selectOnDemandSource("plex")
                                },
                            )
                        }
                    }
                    if (showJellyfin) {
                        item(key = "src_jellyfin") {
                            val pillReq = rememberRowItemFocusRequester(headerFocusReturn, "jellyfin")
                            DialbirdActionPill(
                                label = state.jellyfin.serverName.ifBlank { stringResource(Res.string.jellyfin_label) },
                                selected = !downloadsTabSelected && !watchlistTabSelected && activeKey == "jellyfin",
                                accentTint = DialbirdGold,
                                focusRequester = pillReq,
                                onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "jellyfin" },
                                modifier = Modifier.focusProperties {
                                    start = if (!showPlex) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                                    down = if (hasFocusableBody) bodyEntryRequester else FocusRequester.Default
                                },
                                onClick = {
                                    downloadsTabSelected = false
                                    watchlistTabSelected = false
                                    viewModel.selectOnDemandSource("jellyfin")
                                },
                            )
                        }
                    }
                    itemsIndexed(vodSources, key = { _, src -> "src_${src.id}" }) { idx, src ->
                        val isFirstSource = !showPlex && !showJellyfin && idx == 0
                        val pillReq = rememberRowItemFocusRequester(headerFocusReturn, src.id)
                        DialbirdActionPill(
                            label = src.name,
                            selected = !downloadsTabSelected && !watchlistTabSelected && activeKey == src.id,
                            accentTint = DialbirdGold,
                            focusRequester = pillReq,
                            onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = src.id },
                            modifier = Modifier.focusProperties {
                                start = if (isFirstSource) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                                down = if (hasFocusableBody) bodyEntryRequester else FocusRequester.Default
                            },
                            onClick = {
                                downloadsTabSelected = false
                                watchlistTabSelected = false
                                viewModel.selectOnDemandSource(src.id)
                            },
                        )
                    }
                    item(key = "src_downloads") {
                        val pillReq = rememberRowItemFocusRequester(headerFocusReturn, "downloads")
                        DialbirdActionPill(
                            label = if (state.vodDownloads.isNotEmpty()) {
                                stringResource(Res.string.vod_downloads_tab_count, state.vodDownloads.size)
                            } else {
                                stringResource(Res.string.vod_downloads_tab)
                            },
                            selected = downloadsTabSelected && !watchlistTabSelected,
                            accentTint = DialbirdLiveGreen,
                            focusRequester = pillReq,
                            onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "downloads" },
                            modifier = Modifier.focusProperties {
                                start = if (totalSources == 0) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                                end = if (showWatchlistTab) FocusRequester.Default else refreshRequester
                                down = if (hasFocusableBody) bodyEntryRequester else FocusRequester.Default
                            },
                            onClick = {
                                watchlistTabSelected = false
                                downloadsTabSelected = true
                            },
                        )
                    }
                    if (showWatchlistTab) {
                        item(key = "src_watchlist") {
                            val pillReq = rememberRowItemFocusRequester(headerFocusReturn, "watchlist")
                            val wlTitle = stringResource(Res.string.vod_watchlist_title)
                            DialbirdActionPill(
                                label = if (activeWatchlist.isNotEmpty()) "$wlTitle (${activeWatchlist.size})" else wlTitle,
                                selected = watchlistTabSelected,
                                accentTint = DialbirdGold,
                                focusRequester = pillReq,
                                onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "watchlist" },
                                modifier = Modifier.focusProperties {
                                    end = refreshRequester
                                    down = if (hasFocusableBody) bodyEntryRequester else FocusRequester.Default
                                },
                                onClick = {
                                    downloadsTabSelected = false
                                    watchlistTabSelected = true
                                },
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = when (activeKey) {
                        "plex" -> state.plex.serverName.ifBlank { stringResource(Res.string.plex_label) }
                        "jellyfin" -> state.jellyfin.serverName.ifBlank { stringResource(Res.string.jellyfin_label) }
                        else -> vodSources.firstOrNull()?.name ?: stringResource(Res.string.nav_on_demand)
                    },
                    color = DialbirdWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.width(8.dp))
            DialbirdActionPill(
                label = stringResource(Res.string.common_refresh),
                focusRequester = refreshRequester,
                modifier = Modifier.focusProperties {
                    start = if (headerTakesEntry) FocusRequester.Default else (navigationFocusRequester ?: FocusRequester.Cancel)
                    end = FocusRequester.Cancel
                    down = if (headerTakesEntry && hasFocusableBody) {
                        bodyEntryRequester
                    } else if (!headerTakesEntry && hasActiveBody && hasFocusableBody) {
                        contentEntryFocusRequester ?: bodyEntryRequester
                    } else {
                        refreshRequester
                    }
                },
                onClick = {
                    artworkRetryGen++
                    val plex = state.plex
                    val section = plex.selectedSectionKey
                    val refreshPlex = activeKey == "plex" && !downloadsTabSelected && !watchlistTabSelected &&
                        plex.isConfigured && !plex.homeSessionLocked
                    when {
                        refreshPlex && plex.searchQuery.isNotBlank() -> viewModel.searchPlex(plex.searchQuery)
                        refreshPlex && section != null -> viewModel.loadPlexSectionItems(section, offset = 0)
                        else -> viewModel.refreshActiveOnDemand()
                    }
                },
            )
        }

        if (!downloadsTabSelected && !watchlistTabSelected && state.personFilterQuery.isNotBlank()) {
            VodPersonFilterBanner(
                personQuery = state.personFilterQuery,
                onClear = { viewModel.filterVodByPerson("") },
            )
        }

        val bodyUpFocusResolver: (() -> FocusRequester?)? = if (headerTakesEntry) {
            {
                val key = when {
                    watchlistTabSelected -> "watchlist"
                    downloadsTabSelected -> "downloads"
                    else -> activeKey
                }
                headerFocusReturn.resolve(key) ?: primarySourceFocus
            }
        } else {
            null
        }
        if (watchlistTabSelected) {
            VodWatchlistAndContinueBody(
                continueWatching = state.unifiedContinueWatching,
                watchlist = activeWatchlist,
                imageLoader = defaultImageLoader,
                jfImageLoader = jfImageLoader,
                retryGeneration = artworkRetryGen,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = if (headerTakesEntry) primarySourceFocus else refreshFocusRequester,
                onOpenContinueWatching = { viewModel.openUnifiedContinueWatchingItem(it) },
                onOpenWatchlistItem = { entry -> viewModel.openWatchlistEntry(entry) },
                onRemoveWatchlistItem = { entry -> viewModel.toggleVodWatchlist(entry) },
            )
        } else if (downloadsTabSelected) {
            VodDownloadsBody(
                downloads = state.vodDownloads,
                state = state,
                imageLoader = defaultImageLoader,
                jfImageLoader = jfImageLoader,
                retryGeneration = artworkRetryGen,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = if (headerTakesEntry) primarySourceFocus else refreshFocusRequester,
                onPause = viewModel::pauseVodDownload,
                onResume = viewModel::resumeVodDownload,
                onPlayOffline = viewModel::playOfflineDownload,
                onDelete = viewModel::deleteVodDownload,
            )
        } else if (activeKey == "plex" && showPlex) {
            PlexLibraryBody(
                state = state,
                viewModel = viewModel,
                imageLoader = defaultImageLoader,
                retryGeneration = artworkRetryGen,
                isPhoneCompact = isPhoneCompact,
                focusRestore = focusRestore,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = if (headerTakesEntry) primarySourceFocus else refreshFocusRequester,
                navigationFocusRequester = navigationFocusRequester,
                onOpenDownloadsTab = if (headerTakesEntry) ({ downloadsTabSelected = true }) else null,
            )
        } else if (activeKey == "jellyfin" && showJellyfin) {
            JellyfinLibraryBody(
                state = state,
                viewModel = viewModel,
                imageLoader = jfImageLoader,
                retryGeneration = artworkRetryGen,
                onRetryArtwork = { artworkRetryGen++ },
                isPhoneCompact = isPhoneCompact,
                focusRestore = focusRestore,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = if (headerTakesEntry) primarySourceFocus else refreshFocusRequester,
                upFocusResolver = bodyUpFocusResolver,
                navigationFocusRequester = navigationFocusRequester,
            )
        } else if (activeKey.isNotEmpty() && state.iptvVodEnabled) {
            IptvVodLibraryBody(
                state = state,
                viewModel = viewModel,
                defaultImageLoader = defaultImageLoader,
                jfImageLoader = jfImageLoader,
                retryGeneration = artworkRetryGen,
                isPhoneCompact = isPhoneCompact,
                focusRestore = focusRestore,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = if (headerTakesEntry) primarySourceFocus else refreshFocusRequester,
                upFocusResolver = bodyUpFocusResolver,
                navigationFocusRequester = navigationFocusRequester,
            )
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(modifier = Modifier.widthIn(max = 520.dp)) {
                    DialbirdInfoCard(
                        title = stringResource(Res.string.nav_on_demand),
                        body = stringResource(Res.string.vod_empty_disabled_hint),
                    )
                }
            }
        }
    }

    val vodActionScope = rememberCoroutineScope()
    // Plex item detail modal
    state.plex.detailItem?.let { plexDetail ->
        PlexDetailDialog(
            viewModel = viewModel,
            item = plexDetail,
            state = state,
            imageLoader = defaultImageLoader,
            retryGeneration = artworkRetryGen,
            onLoadChildren = viewModel::loadPlexChildren,
            onPlay = { targetItem, nextEp, queue, startOver, modeOverride, audioId, subId, autoSubs ->
                viewModel.dismissPlexDetail()
                viewModel.openPlexPlayback(
                    item = targetItem,
                    nextEpisode = nextEp,
                    episodeQueue = queue,
                    startOver = startOver,
                    modeOverride = modeOverride,
                    // Use the exact timestamp on the action. The store applies the profile's rewind once.
                    overrideStartPositionMs = targetItem.detailResumeMs(state.watchedThresholdPercent, startOver)
                        ?: PlaybackConstants.TIME_UNSET,
                    selectedAudioStreamId = audioId,
                    selectedSubtitleStreamId = subId,
                    automaticSubtitles = autoSubs,
                )
            },
            onDownload = { targetItem, dlMode ->
                viewModel.enqueuePlexDownload(targetItem, dlMode)
            },
            onToggleSmartRule = { rule, enable ->
                vodActionScope.launch {
                    if (enable && rule != null) {
                        viewModel.upsertPlexSmartRule(rule)
                    } else if (!enable) {
                        val sKey = when {
                            plexDetail.type.equals("show", ignoreCase = true) -> plexDetail.ratingKey
                            plexDetail.grandparentRatingKey.isNotBlank() -> plexDetail.grandparentRatingKey
                            else -> plexDetail.parentRatingKey
                        }
                        if (sKey.isNotBlank() && state.plex.serverMachineId.isNotBlank()) {
                            viewModel.deletePlexSmartRule(
                                serverMachineId = state.plex.serverMachineId,
                                seriesRatingKey = sKey,
                            )
                        }
                    }
                }
            },
            onDismiss = viewModel::dismissPlexDetail,
        )
    }

    // Jellyfin item detail modal
    state.jellyfin.selectedDetailItem?.let { detailItem ->
        val jfKind = if (detailItem.type.equals("Series", ignoreCase = true) ||
            detailItem.type.equals("Episode", ignoreCase = true)
        ) {
            VodKind.SERIES
        } else {
            VodKind.MOVIE
        }
        val jfTitle = detailItem.seriesName.ifBlank { detailItem.name }
        val jfYear = detailItem.productionYear?.toString().orEmpty()
        LaunchedEffect(detailItem.id, state.tmdbConfigured) {
            if (state.tmdbConfigured) {
                viewModel.enrichVodMetadata(jfKind, jfTitle, jfYear)
            }
        }
        val jfTmdbMeta = findCachedTmdbMetadata(state.tmdbMetadataByKey, jfKind, jfTitle, jfYear)
        val jfCacheAccountKey = remember(state.jellyfin.serverUrl, state.jellyfin.username) {
            "${state.jellyfin.serverUrl.hashCode()}:${state.jellyfin.username.hashCode()}"
        }
        val jfItemKind = if (jfKind == VodKind.SERIES) "jellyfin_series" else "jellyfin_movie"
        val jfInWatchlist = remember(detailItem.id, jfItemKind, state.vodWatchlist) {
            viewModel.isInVodWatchlist(detailItem.id, jfItemKind, "jellyfin")
        }
        val jfWatchlistPoster = remember(
            state.jellyfin.serverUrl,
            detailItem.id,
            detailItem.primaryImageItemId,
            detailItem.primaryImageType,
            detailItem.primaryImageTag,
        ) {
            jellyfinWatchlistPosterUrl(state.jellyfin.serverUrl, detailItem)
        }
        JellyfinDetailDialog(
            item = detailItem,
            serverUrl = state.jellyfin.serverUrl,
            cacheAccountKey = jfCacheAccountKey,
            imageLoader = jfImageLoader,
            retryGeneration = artworkRetryGen,
            seasons = state.jellyfin.detailSeasons,
            selectedSeasonId = state.jellyfin.selectedSeasonId,
            episodes = state.jellyfin.detailEpisodes,
            isLoading = state.jellyfin.isLoadingDetail,
            tmdbMeta = jfTmdbMeta,
            downloads = state.vodDownloads,
            canDownloadItem = { targetItem ->
                !state.isMutationRestricted && OfflineDownloadPolicy.allowsEnqueue(
                    categoryName = viewModel.resolveJellyfinViewName(targetItem, state),
                    contentRating = targetItem.officialRating,
                    state = state,
                )
            },
            isInWatchlist = jfInWatchlist,
            onToggleWatchlist = {
                viewModel.toggleVodWatchlist(
                    itemId = detailItem.id,
                    itemKind = jfItemKind,
                    sourceId = "jellyfin",
                    title = jfTitle,
                    posterUrl = jfWatchlistPoster,
                    year = jfYear,
                )
            },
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
            onDownloadItem = { targetItem -> viewModel.enqueueJellyfinDownload(targetItem) },
            onFilterPerson = { personName ->
                viewModel.filterVodByPerson(personName)
                viewModel.dismissJellyfinDetail()
            },
            onDismiss = viewModel::dismissJellyfinDetail,
        )
    }

    // IPTV VOD item detail modal
    state.iptvVod.selectedDetail?.let { detail ->
        LaunchedEffect(detail.item.id, state.tmdbConfigured) {
            if (state.tmdbConfigured) {
                viewModel.enrichVodMetadata(detail.item.kind, detail.item.title, detail.item.year)
            }
        }
        val vodTmdbMeta = findCachedTmdbMetadata(
            state.tmdbMetadataByKey,
            detail.item.kind,
            detail.item.title,
            detail.item.year,
        )
        val vodItemKind = if (detail.item.kind == VodKind.SERIES) "iptv_series" else "iptv_movie"
        val vodInWatchlist = remember(detail.item.id, vodItemKind, detail.item.sourceId, state.vodWatchlist) {
            viewModel.isInVodWatchlist(detail.item.id, vodItemKind, detail.item.sourceId)
        }
        IptvVodDetailDialog(
            detail = detail,
            imageLoader = defaultImageLoader,
            retryGeneration = artworkRetryGen,
            isLoading = state.iptvVod.isLoadingDetail,
            progressByKey = state.progressByKey,
            tmdbMeta = vodTmdbMeta,
            downloads = state.vodDownloads,
            canDownload = !state.isMutationRestricted && OfflineDownloadPolicy.allowsEnqueue(
                categoryName = viewModel.resolveVodCategoryName(detail.item, state),
                contentRating = detail.item.rating,
                state = state,
            ),
            isInWatchlist = vodInWatchlist,
            onToggleWatchlist = {
                viewModel.toggleVodWatchlist(
                    itemId = detail.item.id,
                    itemKind = vodItemKind,
                    sourceId = detail.item.sourceId,
                    title = detail.item.title,
                    posterUrl = detail.item.posterUrl,
                    year = detail.item.year,
                )
            },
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
            onDownloadMovie = { viewModel.enqueueIptvVodDownload(detail.item) },
            onDownloadEpisode = { ep -> viewModel.enqueueIptvVodDownload(detail.item, ep) },
            onFilterPerson = { personName ->
                viewModel.filterVodByPerson(personName)
                viewModel.dismissIptvVodDetail()
            },
            onDismiss = viewModel::dismissIptvVodDetail,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun JellyfinLibraryBody(
    state: MainUiState,
    viewModel: DialbirdStore,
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
    val cacheAccountKey = remember(serverUrl, jf.username) { "${serverUrl.hashCode()}:${jf.username.hashCode()}" }
    var searchDraft by remember(jf.searchQuery) { mutableStateOf(jf.searchQuery) }
    val viewRowState = rememberLazyListState()
    val homeScrollState = rememberScrollState()
    val viewFocusReturn = remember { RowFocusReturnTarget() }
    val fallbackViewRowRequester = remember { FocusRequester() }
    val resolvedViewRowRequester = entryFocusRequester ?: fallbackViewRowRequester
    val searchFieldFocusRequester = remember { FocusRequester() }
    val bodyContentEntryRequester = remember { FocusRequester() }
    val activeViewIndex = remember(jf.selectedViewId, jf.views) {
        val idx = jf.views.indexOfFirst { it.id == jf.selectedViewId }
        if (idx >= 0) idx + 1 else 0
    }
    LaunchedEffect(activeViewIndex, jf.views.size) {
        viewRowState.scrollToItem(activeViewIndex.coerceIn(0, jf.views.size))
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
    val hasPosterBody = if (!showGrid) {
        !homeShowingSpinner && (jf.resumeItems.isNotEmpty() || jf.nextUpItems.isNotEmpty() || jf.latestItems.isNotEmpty())
    } else {
        !(jf.isLoadingItems && jf.browseItems.isEmpty()) && jf.browseItems.isNotEmpty()
    }
    val showClearPill = searchDraft.isNotBlank() || jf.searchQuery.isNotBlank()

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (state.isTvDevice) 8.dp else 10.dp)) {
        // Folder views + quality selector row
        LazyRow(
            state = viewRowState,
            modifier = Modifier
                .focusRequester(resolvedViewRowRequester)
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "jf_home") {
                val pillReq = rememberRowItemFocusRequester(viewFocusReturn, "jf_home")
                DialbirdActionPill(
                    label = stringResource(Res.string.vod_home),
                    selected = jf.selectedViewId == null && jf.searchQuery.isBlank(),
                    accentTint = DialbirdGold,
                    focusRequester = pillReq,
                    onPillFocusChanged = { focused -> if (focused) viewFocusReturn.lastFocusedKey = "jf_home" },
                    modifier = Modifier.focusProperties {
                        start = navigationFocusRequester ?: FocusRequester.Default
                        up = upFocusResolver?.invoke() ?: upFocusRequester ?: FocusRequester.Default
                        down = searchFieldFocusRequester
                    },
                    onClick = { viewModel.selectJellyfinView(null) },
                )
            }
            items(jf.views, key = { "jf_view_${it.id}" }) { view ->
                val viewKey = "jf_view_${view.id}"
                val pillReq = rememberRowItemFocusRequester(viewFocusReturn, viewKey)
                DialbirdActionPill(
                    label = view.name,
                    selected = jf.selectedViewId == view.id,
                    accentTint = DialbirdGold,
                    focusRequester = pillReq,
                    onPillFocusChanged = { focused -> if (focused) viewFocusReturn.lastFocusedKey = viewKey },
                    modifier = Modifier.focusProperties {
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
                    modifier = Modifier.focusProperties {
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
                    CircularProgressIndicator(color = DialbirdGold)
                }
            } else {
                // Keep the at-most-3 Home shelves mounted in a verticalScroll Column (each shelf
                // itself remains a lazy LazyRow) so DPAD_UP never hits a recycled shelf boundary.
                val personFilteredResume = remember(jf.resumeItems, state.personFilterQuery, state.tmdbMetadataByKey) {
                    if (state.personFilterQuery.isBlank()) jf.resumeItems
                    else jf.resumeItems.filter { it ->
                        val kind = if (it.type.equals("Series", true) || it.type.equals("Episode", true)) VodKind.SERIES else VodKind.MOVIE
                        viewModel.vodMatchesPersonFilter(kind, it.seriesName.ifBlank { it.name }, it.productionYear?.toString().orEmpty())
                    }
                }
                val personFilteredNextUp = remember(jf.nextUpItems, state.personFilterQuery, state.tmdbMetadataByKey) {
                    if (state.personFilterQuery.isBlank()) jf.nextUpItems
                    else jf.nextUpItems.filter { it ->
                        val kind = if (it.type.equals("Series", true) || it.type.equals("Episode", true)) VodKind.SERIES else VodKind.MOVIE
                        viewModel.vodMatchesPersonFilter(kind, it.seriesName.ifBlank { it.name }, it.productionYear?.toString().orEmpty())
                    }
                }
                val personFilteredLatest = remember(jf.latestItems, state.personFilterQuery, state.tmdbMetadataByKey) {
                    if (state.personFilterQuery.isBlank()) jf.latestItems
                    else jf.latestItems.filter { it ->
                        val kind = if (it.type.equals("Series", true) || it.type.equals("Episode", true)) VodKind.SERIES else VodKind.MOVIE
                        viewModel.vodMatchesPersonFilter(kind, it.seriesName.ifBlank { it.name }, it.productionYear?.toString().orEmpty())
                    }
                }
                val activeWatchlist = remember(state.vodWatchlist) { state.vodWatchlist.filter { !it.deleted } }
                val firstShelfKey = when {
                    personFilteredResume.isNotEmpty() -> "jf_resume"
                    personFilteredNextUp.isNotEmpty() -> "jf_nextup"
                    personFilteredLatest.isNotEmpty() -> "jf_latest"
                    else -> null
                }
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
                            imageLoader = rememberPlatformArtworkHost().defaultImageLoader(),
                            jfImageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
                            onOpenItem = { viewModel.openUnifiedContinueWatchingItem(it) },
                        )
                    }
                    if (activeWatchlist.isNotEmpty()) {
                        VodWatchlistShelf(
                            items = activeWatchlist,
                            imageLoader = rememberPlatformArtworkHost().defaultImageLoader(),
                            jfImageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            isTvDevice = state.isTvDevice,
                            isPhoneCompact = isPhoneCompact,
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
                            isInWatchlist = { item ->
                                val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                viewModel.isInVodWatchlist(item.id, kind, "jellyfin")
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
                            isInWatchlist = { item ->
                                val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                viewModel.isInVodWatchlist(item.id, kind, "jellyfin")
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
                            isInWatchlist = { item ->
                                val kind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                                viewModel.isInVodWatchlist(item.id, kind, "jellyfin")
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
            val visibleBrowseItems = remember(jf.browseItems, state.personFilterQuery, state.tmdbMetadataByKey) {
                viewModel.filteredJellyfinBrowseItems().distinctBy { it.id }
            }
            if (jf.isLoadingItems && jf.browseItems.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DialbirdGold)
                }
            } else if (visibleBrowseItems.isEmpty()) {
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
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        horizontalArrangement = Arrangement.spacedBy(gridSpacing),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = 24.dp),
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
                                        enabled = !jf.isLoadingItems,
                                        accentTint = DialbirdGold,
                                        modifier = Modifier.focusProperties {
                                            start = FocusRequester.Cancel
                                            end = FocusRequester.Cancel
                                        },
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
    val cardWidth = if (isTvDevice) 114.dp else if (isPhoneCompact) 108.dp else 132.dp
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            color = DialbirdWhite,
            fontSize = 15.sp,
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
    val imageUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag) {
        JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = false,
        )
    }
    val rawOriginalUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag) {
        JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = true,
        )
    }
    val forceJpgUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag) {
        JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = true,
            rawOriginal = false,
        )
    }
    val stableCacheKey = remember(cacheAccountKey, targetId, imageType, item.primaryImageTag) {
        if (item.primaryImageTag.isNotBlank()) {
            "jf4:$cacheAccountKey:$targetId:$imageType:${item.primaryImageTag}:280"
        } else {
            "jf4:$cacheAccountKey:$targetId:$imageType:280"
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
        rating = item.communityRating?.let { String.format(java.util.Locale.US, "%.1f", it) }.orEmpty(),
        posterUrl = if (imageLoader != null) imageUrl else "",
        rawOriginalUrl = if (imageLoader != null) rawOriginalUrl else "",
        forceJpgUrl = if (imageLoader != null) forceJpgUrl else "",
        imageLoader = imageLoader,
        retryGeneration = retryGeneration,
        progressFraction = progressFrac,
        decodeWidthPx = 280,
        decodeHeightPx = 420,
        cacheKey = stableCacheKey,
        itemKey = item.id,
        isInWatchlist = isInWatchlist,
        onToggleWatchlist = onToggleWatchlist,
        onTerminalLoadResult = onPosterTerminalResult,
        modifier = modifier,
        onClick = onClick,
    )
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun IptvVodLibraryBody(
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
    val categoryRowFocusRequester = remember { FocusRequester() }
    val gridEntryFocusRequester = remember { FocusRequester() }
    val showClearPill = searchDraft.isNotBlank() || vod.searchQuery.isNotBlank()
    val hasCategories = vod.categories.isNotEmpty()
    val hasGridItems = vod.items.isNotEmpty()

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (state.isTvDevice) 8.dp else 10.dp)) {
        // Row 1: Movies / Series toggle (keeps DPAD_UP routing to source header/refresh and DPAD_DOWN to search cleanly).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.vod_movies),
                selected = vod.selectedKind == VodKind.MOVIE,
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

        // Lazy Category Chips
        if (vod.isLoadingCategories && vod.categories.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(color = DialbirdGold, modifier = Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                Text(stringResource(Res.string.vod_loading_categories), color = DialbirdTextMuted, fontSize = 13.sp)
            }
        } else if (hasCategories) {
            LazyRow(
                modifier = Modifier
                    .focusRequester(categoryRowFocusRequester)
                    .focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(vod.categories, key = { _, cat -> "vod_cat_${cat.id}_${cat.kind.name}" }) { idx, cat ->
                    val isFirstCat = idx == 0
                    val isLastCat = idx == vod.categories.lastIndex
                    DialbirdActionPill(
                        label = cat.name,
                        selected = vod.selectedCategoryId == cat.id,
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

        val visibleVodItems = remember(vod.items, state.personFilterQuery, state.tmdbMetadataByKey) {
            viewModel.filteredIptvVodItems().distinctBy { it.id }
        }
        if (vod.isLoadingItems && vod.items.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = DialbirdGold)
            }
        } else if (visibleVodItems.isEmpty() && !vod.isLoadingCategories) {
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
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    horizontalArrangement = Arrangement.spacedBy(gridSpacing),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(start = 4.dp, top = 4.dp, end = 4.dp, bottom = 24.dp),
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
                        VodPosterCardBase(
                            title = item.title,
                            subtitle = item.year.ifBlank { item.categoryName },
                            rating = item.rating,
                            posterUrl = item.posterUrl,
                            imageLoader = defaultImageLoader,
                            retryGeneration = retryGeneration,
                            progressFraction = frac,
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
                            modifier = Modifier
                                .focusRequester(focusRestore.rememberRequester("vod_${item.id}"))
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
                                    enabled = !vod.isLoadingItems,
                                    accentTint = DialbirdGold,
                                    modifier = Modifier.focusProperties {
                                        start = FocusRequester.Cancel
                                        end = FocusRequester.Cancel
                                    },
                                    onClick = { viewModel.loadMoreIptvVodItems() },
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

private val ALLOWED_ARTWORK_MIME_TYPES = setOf("text", "application", "image", "audio", "video", "multipart")
private val ALLOWED_ARTWORK_MIME_SUBTYPE_RE = Regex("^[a-z][a-z0-9.+_-]{0,31}$")
private const val MAX_TRACKED_ARTWORK_OUTCOMES = 64
private val reportedArtworkBannerKeys = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

internal fun sanitizeMimeToken(raw: String): String {
    val normalized = raw.substringBefore(';').trim().lowercase(java.util.Locale.US)
    if (normalized == "empty") return "empty"
    val slash = normalized.indexOf('/')
    if (slash <= 0 || slash != normalized.lastIndexOf('/')) return "unknown"
    val type = normalized.substring(0, slash)
    val subtype = normalized.substring(slash + 1)
    return if (type in ALLOWED_ARTWORK_MIME_TYPES && ALLOWED_ARTWORK_MIME_SUBTYPE_RE.matches(subtype)) {
        "$type/$subtype"
    } else {
        "unknown"
    }
}

private fun classifySingleArtworkThrowable(t: Throwable): String? = when (t) {
    is HttpException -> when (val code = t.response.code) {
        504 -> "HTTP 504 (offline)"
        401 -> "HTTP 401"
        403 -> "HTTP 403"
        404 -> "HTTP 404"
        500 -> "HTTP 500"
        else -> "HTTP $code"
    }
    is NonImageArtworkResponseException -> "non-image (${sanitizeMimeToken(t.mimeType)})"
    is okhttp3.internal.http2.StreamResetException,
    is okhttp3.internal.http2.ConnectionShutdownException,
    -> "http2-reset"
    is java.io.EOFException -> "stream-eof"
    is javax.net.ssl.SSLException -> "tls-error"
    is java.net.SocketTimeoutException -> "timeout"
    is java.net.UnknownHostException -> "dns-error"
    is IllegalStateException -> "decode-failed"
    is java.io.IOException -> {
        val msg = t.message.orEmpty()
        when {
            msg.contains("cross-origin", ignoreCase = true) -> "cross-origin-blocked"
            msg.contains("private LAN", ignoreCase = true) || msg.contains("LAN-only", ignoreCase = true) -> "lan-zone-blocked"
            msg.contains("special address", ignoreCase = true) -> "special-ip-blocked"
            msg.contains("Too many redirects", ignoreCase = true) -> "too-many-redirects"
            msg.contains("redirect", ignoreCase = true) -> "redirect-blocked"
            msg.contains("unsafe", ignoreCase = true) -> "unsafe-url-blocked"
            msg.contains("NXDOMAIN", ignoreCase = true) -> "dns-nxdomain"
            else -> null
        }
    }
    else -> null
}

fun classifyArtworkFailure(t: Throwable): String {
    var cur: Throwable? = t
    var depth = 0
    while (cur != null && depth < 4) {
        classifySingleArtworkThrowable(cur)?.let { return it }
        val next = cur.cause
        cur = if (next === cur) null else next
        depth++
    }
    return "load-error"
}

fun safeArtworkFailureDetail(t: Throwable): String =
    classifyArtworkFailure(t).takeUnless { it == "load-error" }.orEmpty()

private fun mapArtworkFailureToFeedbackReason(code: String): FeedbackEvents.ArtworkFailureReason = when {
    code == "HTTP 504 (offline)" -> FeedbackEvents.ArtworkFailureReason.HTTP_504_OFFLINE
    code == "HTTP 401" -> FeedbackEvents.ArtworkFailureReason.HTTP_401
    code == "HTTP 403" -> FeedbackEvents.ArtworkFailureReason.HTTP_403
    code == "HTTP 404" -> FeedbackEvents.ArtworkFailureReason.HTTP_404
    code == "HTTP 500" -> FeedbackEvents.ArtworkFailureReason.HTTP_500
    code.startsWith("HTTP ") -> FeedbackEvents.ArtworkFailureReason.HTTP_OTHER
    code.startsWith("non-image") -> FeedbackEvents.ArtworkFailureReason.NON_IMAGE
    code == "http2-reset" -> FeedbackEvents.ArtworkFailureReason.HTTP2_RESET
    code == "stream-eof" -> FeedbackEvents.ArtworkFailureReason.STREAM_EOF
    code == "tls-error" -> FeedbackEvents.ArtworkFailureReason.TLS_ERROR
    code == "timeout" -> FeedbackEvents.ArtworkFailureReason.TIMEOUT
    code == "dns-error" -> FeedbackEvents.ArtworkFailureReason.DNS_ERROR
    code == "decode-failed" -> FeedbackEvents.ArtworkFailureReason.DECODE_FAILED
    code == "cross-origin-blocked" -> FeedbackEvents.ArtworkFailureReason.CROSS_ORIGIN_BLOCKED
    code == "lan-zone-blocked" -> FeedbackEvents.ArtworkFailureReason.LAN_ZONE_BLOCKED
    code == "special-ip-blocked" -> FeedbackEvents.ArtworkFailureReason.SPECIAL_IP_BLOCKED
    code == "too-many-redirects" -> FeedbackEvents.ArtworkFailureReason.TOO_MANY_REDIRECTS
    code == "redirect-blocked" -> FeedbackEvents.ArtworkFailureReason.REDIRECT_BLOCKED
    code == "unsafe-url-blocked" -> FeedbackEvents.ArtworkFailureReason.UNSAFE_URL_BLOCKED
    code == "dns-nxdomain" -> FeedbackEvents.ArtworkFailureReason.DNS_NXDOMAIN
    else -> FeedbackEvents.ArtworkFailureReason.LOAD_ERROR
}

private data class JellyfinArtworkBannerState(
    val reason: String,
    val failedCount: Int,
)

@Stable
private class JellyfinArtworkHealthState {
    private val loadedKeys = LinkedHashSet<String>()
    private val failedByKey = LinkedHashMap<String, String>()
    private val failedCacheKeys = LinkedHashSet<String>()
    var bannerState by mutableStateOf<JellyfinArtworkBannerState?>(null)
        private set

    fun recordResult(itemKey: String, success: Boolean, errorCode: String?, cacheKey: String?) {
        if (success) {
            failedByKey.remove(itemKey)
            if (!cacheKey.isNullOrBlank()) {
                failedCacheKeys.remove(cacheKey)
            }
            if (loadedKeys.size < MAX_TRACKED_ARTWORK_OUTCOMES) {
                loadedKeys.add(itemKey)
            }
        } else if (itemKey !in loadedKeys) {
            if (failedByKey.size < MAX_TRACKED_ARTWORK_OUTCOMES || itemKey in failedByKey) {
                failedByKey[itemKey] = errorCode ?: "load-error"
            }
            if (!cacheKey.isNullOrBlank() && failedCacheKeys.size < MAX_TRACKED_ARTWORK_OUTCOMES) {
                failedCacheKeys.add(cacheKey)
            }
        }
        val loadedCount = loadedKeys.size
        val failedCount = failedByKey.size
        val non404FailedCount = failedByKey.values.count { it != "HTTP 404" }
        val next = if (loadedCount == 0 && (non404FailedCount >= 2 || failedCount >= 3)) {
            val non404Counts = failedByKey.values.filter { it != "HTTP 404" }.groupingBy { it }.eachCount()
            val counts = if (non404Counts.isNotEmpty()) non404Counts else failedByKey.values.groupingBy { it }.eachCount()
            val primaryReason = counts.maxByOrNull { it.value }?.key ?: "load-error"
            JellyfinArtworkBannerState(reason = primaryReason, failedCount = failedCount)
        } else {
            null
        }
        if (bannerState != next) {
            bannerState = next
        }
    }

    fun snapshotFailedCacheKeys(): List<String> = failedCacheKeys.toList()
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun JellyfinArtworkBannerSlot(
    artworkHealth: JellyfinArtworkHealthState,
    sessionRevision: Int,
    onRetryArtwork: () -> Unit,
) {
    val banner = artworkHealth.bannerState ?: return
    val artworkHost = rememberPlatformArtworkHost()
    LaunchedEffect(sessionRevision, banner.reason) {
        val reason = mapArtworkFailureToFeedbackReason(banner.reason)
        val dedupeKey = "$sessionRevision:${reason.name}"
        val shouldRecord = synchronized(reportedArtworkBannerKeys) {
            if (reportedArtworkBannerKeys.size >= 32) {
                reportedArtworkBannerKeys.clear()
            }
            reportedArtworkBannerKeys.add(dedupeKey)
        }
        if (shouldRecord) {
            FeedbackEvents.recordArtworkFailure(reason)
        }
    }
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
            text = pluralStringResource(Res.plurals.jellyfin_artwork_load_failed, banner.failedCount, banner.reason, banner.failedCount),
            color = DialbirdWhite,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        DialbirdActionPill(
            label = stringResource(Res.string.jellyfin_retry_artwork),
            modifier = Modifier.focusProperties {
                start = FocusRequester.Cancel
                end = FocusRequester.Cancel
            },
            onClick = {
                val keys = artworkHealth.snapshotFailedCacheKeys()
                if (keys.isNotEmpty()) {
                    artworkHost.evictJellyfinDiskCacheKeysAsync(keys)
                }
                onRetryArtwork()
            },
        )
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
            color = DialbirdTextMuted,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
internal fun VodPosterArtwork(
    title: String,
    posterUrl: String,
    imageLoader: ImageLoader?,
    decodeWidthPx: Int,
    decodeHeightPx: Int,
    cacheKey: String?,
    modifier: Modifier = Modifier,
    rawOriginalUrl: String = "",
    forceJpgUrl: String = "",
    retryGeneration: Int = 0,
    itemKey: String? = null,
    onTerminalLoadResult: ((itemKey: String, success: Boolean, errorCode: String?, cacheKey: String?) -> Unit)? = null,
) {
    val platformCtx = LocalPlatformContext.current
    val artworkHost = rememberPlatformArtworkHost()
    val retryExtraKey = remember { Extras.Key(default = 0) }
    // 0 = primary, 1 = rawOriginal (on HTTP 500), 2 = forceJpg (on decode failure); max 1 automatic fallback step per card.
    var fallbackMode by remember(posterUrl, retryGeneration) { mutableIntStateOf(0) }
    val latestItemKey by rememberUpdatedState(itemKey)
    val latestOnTerminalResult by rememberUpdatedState(onTerminalLoadResult)
    val activeUrl = when (fallbackMode) {
        1 -> rawOriginalUrl.ifBlank { posterUrl }
        2 -> forceJpgUrl.ifBlank { posterUrl }
        else -> posterUrl
    }
    val activeCacheKey = remember(cacheKey, fallbackMode) {
        if (cacheKey.isNullOrBlank()) {
            null
        } else {
            when (fallbackMode) {
                1 -> "$cacheKey:raw"
                2 -> "$cacheKey:jpg"
                else -> cacheKey
            }
        }
    }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (activeUrl.isNotBlank()) {
            val effectiveLoader = imageLoader ?: artworkHost.defaultImageLoader()
            val req = remember(platformCtx, activeUrl, decodeWidthPx, decodeHeightPx, activeCacheKey, retryGeneration) {
                ImageRequest.Builder(platformCtx)
                    .data(activeUrl)
                    .size(decodeWidthPx, decodeHeightPx)
                    .precision(Precision.INEXACT)
                    .configureSoftwareArgb8888()
                    .apply {
                        extras[retryExtraKey] = retryGeneration
                        if (!activeCacheKey.isNullOrBlank()) {
                            memoryCacheKey(activeCacheKey)
                            diskCacheKey(activeCacheKey)
                        }
                    }
                    .crossfade(false)
                    .build()
            }
            key(effectiveLoader, activeUrl, retryGeneration) {
                val painter = rememberAsyncImagePainter(
                    model = req,
                    imageLoader = effectiveLoader,
                    contentScale = ContentScale.Crop,
                    onSuccess = {
                        latestItemKey?.let { keyId ->
                            latestOnTerminalResult?.invoke(keyId, true, null, activeCacheKey)
                        }
                    },
                    onError = { err ->
                        val t = err.result.throwable
                        val httpCode = (t as? HttpException)?.response?.code
                        val code = classifyArtworkFailure(t)
                        val isDecodeFailure = t is IllegalStateException
                        if (isDecodeFailure && !activeCacheKey.isNullOrBlank()) {
                            artworkHost.evictJellyfinDiskCacheKeysAsync(listOf(activeCacheKey))
                        }
                        val canFallbackRaw = fallbackMode == 0 && httpCode == 500 && rawOriginalUrl.isNotBlank() && rawOriginalUrl != activeUrl
                        val canFallbackJpg = fallbackMode == 0 && isDecodeFailure && forceJpgUrl.isNotBlank() && forceJpgUrl != activeUrl
                        if (canFallbackRaw) {
                            PlatformLogging.warn("DialbirdArtwork", "Poster load failed ($code); retrying raw original")
                            fallbackMode = 1
                        } else if (canFallbackJpg) {
                            PlatformLogging.warn("DialbirdArtwork", "Poster load failed ($code); retrying jpg fallback")
                            fallbackMode = 2
                        } else {
                            PlatformLogging.warn("DialbirdArtwork", "Poster load failed ($code)")
                            latestItemKey?.let { keyId ->
                                latestOnTerminalResult?.invoke(keyId, false, code, activeCacheKey)
                            }
                        }
                    },
                )
                val painterState by painter.state.collectAsState()
                if (painterState is AsyncImagePainter.State.Success) {
                    Image(
                        painter = painter,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    PosterMonogramPlaceholder(title)
                }
            }
        } else {
            PosterMonogramPlaceholder(title)
        }
    }
}

@Composable
internal fun VodPosterCardBase(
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
    rawOriginalUrl: String = "",
    forceJpgUrl: String = "",
    retryGeneration: Int = 0,
    itemKey: String? = null,
    isInWatchlist: Boolean = false,
    onToggleWatchlist: (() -> Unit)? = null,
    onTerminalLoadResult: ((itemKey: String, success: Boolean, errorCode: String?, cacheKey: String?) -> Unit)? = null,
    onClick: () -> Unit,
) {
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    DialbirdDoubleRingCard(
        modifier = modifier,
        onLongClick = onToggleWatchlist,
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
                    rawOriginalUrl = rawOriginalUrl,
                    forceJpgUrl = forceJpgUrl,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    decodeWidthPx = decodeWidthPx,
                    decodeHeightPx = decodeHeightPx,
                    cacheKey = cacheKey,
                    itemKey = itemKey,
                    onTerminalLoadResult = onTerminalLoadResult,
                    modifier = Modifier.fillMaxSize(),
                )
                if (isInWatchlist) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .clip(VodRatingBadgeShape)
                            .background(VodScrimBadgeFill)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "★",
                            color = VodScrimRatingGold,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (!isTv && rating.isNotBlank()) {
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
                                        drawRect(if (isTv) palette.accent else VodScrimProgressGreen, size = Size(w, size.height))
                                    }
                                },
                        )
                    }
                }
            }
            // Transparent over DialbirdDoubleRingCard's own surface so TV cardFocused elevation shines through with zero overdraw.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = DialbirdWhite,
                    fontSize = if (isTv) 13.sp else 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    minLines = if (isTv) 2 else 1,
                    maxLines = if (isTv) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (isTv && rating.isNotBlank()) {
                        listOfNotNull(subtitle.takeIf { it.isNotBlank() }, "★ " + rating).joinToString(" · ")
                    } else subtitle.ifBlank { " " },
                    color = DialbirdTextMuted,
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun JellyfinDetailDialog(
    item: JellyfinItem,
    serverUrl: String,
    cacheAccountKey: String,
    imageLoader: ImageLoader?,
    retryGeneration: Int = 0,
    seasons: List<JellyfinItem>,
    selectedSeasonId: String?,
    episodes: List<JellyfinItem>,
    isLoading: Boolean,
    tmdbMeta: VodMetadataCacheEntity? = null,
    downloads: List<VodDownloadEntity> = emptyList(),
    canDownloadItem: (JellyfinItem) -> Boolean = { true },
    isInWatchlist: Boolean = false,
    onToggleWatchlist: () -> Unit = {},
    onSelectSeason: (String) -> Unit,
    onPlayItem: (JellyfinItem, JellyfinItem?, List<JellyfinItem>, Boolean) -> Unit,
    onDownloadItem: (JellyfinItem) -> Unit = {},
    onFilterPerson: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val isSeries = item.type.equals("Series", ignoreCase = true)
    val distinctSeasons = remember(seasons) { seasons.distinctBy { it.id } }
    val distinctEpisodes = remember(episodes) { episodes.distinctBy { it.id } }
    val primaryActionFocus = remember { FocusRequester() }
    val seasonRowState = rememberLazyListState()
    val effectiveSeasonId = remember(distinctSeasons, selectedSeasonId) {
        selectedSeasonId?.takeIf { id -> distinctSeasons.any { it.id == id } } ?: distinctSeasons.firstOrNull()?.id
    }
    val effectiveSeasonIdx = remember(distinctSeasons, effectiveSeasonId) {
        distinctSeasons.indexOfFirst { it.id == effectiveSeasonId }.coerceAtLeast(0)
    }
    val hasPrimaryTarget = !isSeries || distinctSeasons.isNotEmpty() || (!isLoading && distinctEpisodes.isNotEmpty())
    val isTvDialog = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val isKeyboardDialog = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard
    LaunchedEffect(isSeries, effectiveSeasonIdx, distinctSeasons.size, isTvDialog, isKeyboardDialog) {
        if (isSeries && distinctSeasons.isNotEmpty()) {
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
    val heroPosterUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, imageLoader) {
        if (imageLoader == null) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = false,
        )
    }
    val heroRawOriginalUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, imageLoader) {
        if (imageLoader == null) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = true,
        )
    }
    val heroForceJpgUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, imageLoader) {
        if (imageLoader == null) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = true,
            rawOriginal = false,
        )
    }
    val heroCacheKey = remember(cacheAccountKey, targetId, imageType, item.primaryImageTag) {
        if (item.primaryImageTag.isNotBlank()) {
            "jf4:$cacheAccountKey:$targetId:$imageType:${item.primaryImageTag}:280"
        } else {
            "jf4:$cacheAccountKey:$targetId:$imageType:280"
        }
    }

    val downloadsByItem = remember(downloads) {
        downloads.asReversed().filter { it.sourceId == "jellyfin" }.associateBy { it.itemId }
    }
    val movieFooter: (@Composable () -> Unit)? = if (!isSeries) {
        {
            val hasResume = item.resumePositionMs >= 5_000L
            val existingDl = downloadsByItem[item.id]
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(if (hasResume) Res.string.vod_resume else Res.string.common_play),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    focusRequester = primaryActionFocus,
                    modifier = Modifier.focusProperties {
                        start = FocusRequester.Cancel
                    },
                    onClick = { onPlayItem(item, null, emptyList(), false) },
                )
                if (hasResume) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_play_from_start),
                        accentTint = DialbirdGold,
                        onClick = { onPlayItem(item, null, emptyList(), true) },
                    )
                }
                if (canDownloadItem(item)) {
                    DialbirdActionPill(
                        label = if (existingDl != null) {
                            vodDownloadStatusLabel(existingDl.status)
                        } else {
                            stringResource(Res.string.vod_download)
                        },
                        selected = existingDl?.status == VodDownloadEntity.STATUS_COMPLETED,
                        accentTint = DialbirdAccentText,
                        enabled = existingDl == null || existingDl.status == VodDownloadEntity.STATUS_FAILED || existingDl.status == VodDownloadEntity.STATUS_CANCELLED,
                        onClick = { onDownloadItem(item) },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(if (isInWatchlist) Res.string.vod_watchlist_remove else Res.string.vod_watchlist_add),
                    selected = isInWatchlist,
                    accentTint = DialbirdGold,
                    onClick = onToggleWatchlist,
                )
            }
        }
    } else {
        null
    }

    AdaptiveDialogScaffold(
        title = item.name,
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryTarget },
        autoFocusCloseOnTv = true,
        footer = movieFooter,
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
                        rawOriginalUrl = heroRawOriginalUrl,
                        forceJpgUrl = heroForceJpgUrl,
                        imageLoader = imageLoader,
                        retryGeneration = retryGeneration,
                        decodeWidthPx = 280,
                        decodeHeightPx = 420,
                        cacheKey = heroCacheKey,
                        modifier = Modifier
                            .width(84.dp)
                            .height(126.dp)
                            .clip(VodHeroPosterShape)
                            .border(1.dp, DialbirdCardDivider, VodHeroPosterShape),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            item.productionYear?.let { DialbirdMetadataTag(it.toString(), DialbirdAccentText) }
                            item.officialRating.takeIf { it.isNotBlank() }?.let { DialbirdMetadataTag(it, DialbirdTextMuted) }
                            item.communityRating?.let { DialbirdMetadataTag(String.format(java.util.Locale.US, "★ %.1f", it), DialbirdAccentText) }
                            if (item.durationMs > 0L) {
                                DialbirdMetadataTag(stringResource(Res.string.common_minutes_short, (item.durationMs / 60_000L).toInt().coerceAtLeast(1)), DialbirdLiveGreen)
                            }
                        }
                        if (item.genres.isNotEmpty()) {
                            Text(item.genres.joinToString(" · "), color = DialbirdTextMuted, fontSize = 12.sp)
                        }
                        if (item.overview.isNotBlank()) {
                            Text(
                                text = item.overview,
                                color = DialbirdWhite,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                maxLines = if (isSeries) 5 else Int.MAX_VALUE,
                                overflow = if (isSeries) TextOverflow.Ellipsis else TextOverflow.Clip,
                            )
                        }
                        if (tmdbMeta != null) {
                            VodTmdbMetadataSection(
                                meta = tmdbMeta,
                                showOverview = item.overview.isBlank(),
                                onSelectPerson = onFilterPerson,
                            )
                        }
                        if (isSeries) {
                            DialbirdActionPill(
                                label = stringResource(if (isInWatchlist) Res.string.vod_watchlist_remove else Res.string.vod_watchlist_add),
                                selected = isInWatchlist,
                                accentTint = DialbirdGold,
                                onClick = onToggleWatchlist,
                            )
                        }
                    }
                }
            }
            if (isSeries) {
                if (distinctSeasons.isNotEmpty()) {
                    item(key = "seasons", contentType = "jf_seasons_row") {
                        LazyRow(state = seasonRowState, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(distinctSeasons, key = { _, s -> s.id }, contentType = { _, _ -> "jf_season" }) { idx, season ->
                                val isPrimarySeason = season.id == effectiveSeasonId
                                val isFirstSeason = idx == 0
                                val isLastSeason = idx == distinctSeasons.lastIndex
                                DialbirdActionPill(
                                    label = season.name,
                                    selected = season.id == effectiveSeasonId,
                                    accentTint = DialbirdGold,
                                    focusRequester = if (isPrimarySeason) primaryActionFocus else null,
                                    modifier = Modifier.focusProperties {
                                        start = if (isFirstSeason) FocusRequester.Cancel else FocusRequester.Default
                                        end = if (isLastSeason) FocusRequester.Cancel else FocusRequester.Default
                                    },
                                    onClick = { onSelectSeason(season.id) },
                                )
                            }
                        }
                    }
                }
                if (isLoading) {
                    item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = DialbirdGold)
                        }
                    }
                } else {
                    itemsIndexed(distinctEpisodes, key = { _, ep -> ep.id }, contentType = { _, _ -> "jf_episode" }) { idx, ep ->
                        val nextEp = distinctEpisodes.getOrNull(idx + 1)
                        val epCode = if (ep.seasonNumber != null && ep.episodeNumber != null) {
                            "S${ep.seasonNumber}E${ep.episodeNumber} · "
                        } else ""
                        val epFrac = if (ep.durationMs > 0L && ep.resumePositionMs >= 5_000L) {
                            (ep.resumePositionMs.toFloat() / ep.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val epDl = downloadsByItem[ep.id]
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(DialbirdShapeCard)
                                .background(DialbirdCardSurface)
                                .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "$epCode${ep.name}",
                                    color = DialbirdWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (ep.durationMs > 0L) {
                                    Text(
                                        text = stringResource(Res.string.common_minutes_short, (ep.durationMs / 60_000L).toInt().coerceAtLeast(1)),
                                        color = DialbirdTextMuted,
                                        style = TabularTextStyle,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                    )
                                }
                                if (ep.played) {
                                    DialbirdMetadataTag(stringResource(Res.string.vod_watched), DialbirdLiveGreen)
                                } else if (ep.resumePositionMs >= 5_000L) {
                                    DialbirdMetadataTag(stringResource(Res.string.vod_resume), DialbirdAccentText)
                                }
                            }
                            if (ep.overview.isNotBlank()) {
                                Text(ep.overview, color = DialbirdTextMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            if (epFrac > 0.01f && !ep.played) {
                                val barTrack = DialbirdCardDivider
                                val barFill = DialbirdLiveGreen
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
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                DialbirdActionPill(
                                    label = stringResource(if (ep.resumePositionMs >= 5_000L) Res.string.vod_resume else Res.string.common_play),
                                    selected = true,
                                    accentTint = DialbirdLiveGreen,
                                    focusRequester = if (distinctSeasons.isEmpty() && idx == 0) primaryActionFocus else null,
                                    modifier = Modifier.focusProperties { start = FocusRequester.Cancel },
                                    onClick = { onPlayItem(ep, nextEp, distinctEpisodes, false) },
                                )
                                if (canDownloadItem(ep)) {
                                    DialbirdActionPill(
                                        label = if (epDl != null) vodDownloadStatusLabel(epDl.status) else stringResource(Res.string.vod_download),
                                        selected = epDl?.status == VodDownloadEntity.STATUS_COMPLETED,
                                        accentTint = DialbirdAccentText,
                                        enabled = epDl == null || epDl.status == VodDownloadEntity.STATUS_FAILED || epDl.status == VodDownloadEntity.STATUS_CANCELLED,
                                        modifier = Modifier.focusProperties { end = FocusRequester.Cancel },
                                        onClick = { onDownloadItem(ep) },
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun IptvVodDetailDialog(
    detail: VodDetailInfo,
    imageLoader: ImageLoader,
    retryGeneration: Int = 0,
    isLoading: Boolean,
    progressByKey: Map<String, PlaybackProgressEntity>,
    tmdbMeta: VodMetadataCacheEntity? = null,
    downloads: List<VodDownloadEntity> = emptyList(),
    canDownload: Boolean = true,
    isInWatchlist: Boolean = false,
    onToggleWatchlist: () -> Unit = {},
    onPlayMovie: (startOver: Boolean) -> Unit,
    onPlayEpisode: (VodEpisodeItem, VodEpisodeItem?, List<VodEpisodeItem>, Boolean) -> Unit,
    onDownloadMovie: () -> Unit = {},
    onDownloadEpisode: (VodEpisodeItem) -> Unit = {},
    onFilterPerson: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val item = detail.item
    val isMovie = item.kind == VodKind.MOVIE
    val sortedSeasons = remember(detail.seasons) { detail.seasons.keys.sorted() }
    var selectedSeason by remember(sortedSeasons) { mutableStateOf(sortedSeasons.firstOrNull() ?: 1) }
    val allFlat = remember(detail.seasons) { detail.seasons.entries.sortedBy { it.key }.flatMap { it.value }.distinctBy { it.id } }
    val nextByEpisodeId = remember(allFlat) {
        buildMap(allFlat.size) {
            for (i in 0 until allFlat.size - 1) {
                put(allFlat[i].id, allFlat[i + 1])
            }
        }
    }
    val primaryActionFocus = remember { FocusRequester() }
    val seasonRowState = rememberLazyListState()
    val hasPrimaryTarget = isMovie || sortedSeasons.isNotEmpty()
    val effectiveSeason = if (selectedSeason in sortedSeasons) selectedSeason else (sortedSeasons.firstOrNull() ?: selectedSeason)
    val effectiveSeasonIdx = remember(sortedSeasons, effectiveSeason) {
        sortedSeasons.indexOf(effectiveSeason).coerceAtLeast(0)
    }
    val isTvDialog = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val isKeyboardDialog = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard
    LaunchedEffect(!isMovie, effectiveSeasonIdx, sortedSeasons.size, isTvDialog, isKeyboardDialog) {
        if (!isMovie && sortedSeasons.isNotEmpty()) {
            seasonRowState.scrollToItem(effectiveSeasonIdx)
            if (isTvDialog || isKeyboardDialog) {
                androidx.compose.runtime.withFrameNanos { }
                runCatching { primaryActionFocus.requestFocus() }
            }
        }
    }

    val downloadsByItem = remember(downloads, item.sourceId) {
        downloads.asReversed().filter { it.sourceId == item.sourceId }.associateBy { it.itemId }
    }
    val movieFooter: (@Composable () -> Unit)? = if (isMovie) {
        {
            val prog = findIptvVodProgress(progressByKey, item.id)
            val hasResume = prog != null && prog.positionMs >= 5_000L
            val existingDl = downloadsByItem[item.id]
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(if (hasResume) Res.string.vod_resume else Res.string.common_play),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    focusRequester = primaryActionFocus,
                    modifier = Modifier.focusProperties {
                        start = FocusRequester.Cancel
                    },
                    onClick = { onPlayMovie(false) },
                )
                if (hasResume) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_play_from_start),
                        accentTint = DialbirdGold,
                        onClick = { onPlayMovie(true) },
                    )
                }
                if (canDownload) {
                    DialbirdActionPill(
                        label = if (existingDl != null) vodDownloadStatusLabel(existingDl.status) else stringResource(Res.string.vod_download),
                        selected = existingDl?.status == VodDownloadEntity.STATUS_COMPLETED,
                        accentTint = DialbirdAccentText,
                        enabled = existingDl == null || existingDl.status == VodDownloadEntity.STATUS_FAILED || existingDl.status == VodDownloadEntity.STATUS_CANCELLED,
                        onClick = onDownloadMovie,
                    )
                }
                DialbirdActionPill(
                    label = stringResource(if (isInWatchlist) Res.string.vod_watchlist_remove else Res.string.vod_watchlist_add),
                    selected = isInWatchlist,
                    accentTint = DialbirdGold,
                    onClick = onToggleWatchlist,
                )
            }
        }
    } else {
        null
    }

    AdaptiveDialogScaffold(
        title = item.title,
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryTarget },
        autoFocusCloseOnTv = true,
        footer = movieFooter,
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
                        retryGeneration = retryGeneration,
                        decodeWidthPx = 280,
                        decodeHeightPx = 420,
                        cacheKey = null,
                        modifier = Modifier
                            .width(84.dp)
                            .height(126.dp)
                            .clip(VodHeroPosterShape)
                            .border(1.dp, DialbirdCardDivider, VodHeroPosterShape),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            item.year.takeIf { it.isNotBlank() }?.let { DialbirdMetadataTag(it, DialbirdAccentText) }
                            item.rating.takeIf { it.isNotBlank() }?.let { DialbirdMetadataTag("★ $it", DialbirdAccentText) }
                            if (detail.durationSec > 0) {
                                DialbirdMetadataTag(stringResource(Res.string.common_minutes_short, (detail.durationSec / 60).coerceAtLeast(1)), DialbirdLiveGreen)
                            }
                        }
                        if (detail.genre.isNotBlank()) {
                            Text(detail.genre, color = DialbirdTextMuted, fontSize = 12.sp)
                        }
                        if (detail.plot.isNotBlank()) {
                            Text(
                                text = detail.plot,
                                color = DialbirdWhite,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                maxLines = if (isMovie) Int.MAX_VALUE else 5,
                                overflow = if (isMovie) TextOverflow.Clip else TextOverflow.Ellipsis,
                            )
                        }
                        if (tmdbMeta != null) {
                            VodTmdbMetadataSection(
                                meta = tmdbMeta,
                                showOverview = detail.plot.isBlank(),
                                onSelectPerson = onFilterPerson,
                            )
                        } else {
                            val fallbackDirectors = remember(detail.director) {
                                detail.director.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(4)
                            }
                            val fallbackCast = remember(detail.cast) {
                                detail.cast.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(8)
                            }
                            if (fallbackDirectors.isNotEmpty() || fallbackCast.isNotEmpty()) {
                                VodPersonChipsGroup(
                                    directors = fallbackDirectors,
                                    cast = fallbackCast,
                                    onSelectPerson = onFilterPerson,
                                )
                            }
                        }
                        if (!isMovie) {
                            DialbirdActionPill(
                                label = stringResource(if (isInWatchlist) Res.string.vod_watchlist_remove else Res.string.vod_watchlist_add),
                                selected = isInWatchlist,
                                accentTint = DialbirdGold,
                                onClick = onToggleWatchlist,
                            )
                        }
                    }
                }
            }

            if (!isMovie) {
                if (isLoading && sortedSeasons.isEmpty()) {
                    item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = DialbirdGold)
                        }
                    }
                } else if (sortedSeasons.isNotEmpty()) {
                    item(key = "seasons") {
                        LazyRow(state = seasonRowState, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(sortedSeasons, key = { _, seasonNum -> "season_$seasonNum" }, contentType = { _, _ -> "vod_season" }) { idx, seasonNum ->
                                val isFirstSeason = idx == 0
                                val isLastSeason = idx == sortedSeasons.lastIndex
                                DialbirdActionPill(
                                    label = stringResource(Res.string.vod_season_label, seasonNum),
                                    selected = effectiveSeason == seasonNum,
                                    accentTint = DialbirdGold,
                                    focusRequester = if (effectiveSeason == seasonNum) primaryActionFocus else null,
                                    modifier = Modifier.focusProperties {
                                        start = if (isFirstSeason) FocusRequester.Cancel else FocusRequester.Default
                                        end = if (isLastSeason) FocusRequester.Cancel else FocusRequester.Default
                                    },
                                    onClick = { selectedSeason = seasonNum },
                                )
                            }
                        }
                    }
                    val episodes = detail.seasons[effectiveSeason].orEmpty().distinctBy { it.id }
                    items(episodes, key = { it.id }, contentType = { "vod_episode" }) { ep ->
                        val nextEp = nextByEpisodeId[ep.id]
                        val epProg = findIptvVodProgress(progressByKey, ep.id)
                        val epFrac = if (epProg != null && epProg.durationMs > 0L && epProg.positionMs >= 5_000L) {
                            (epProg.positionMs.toFloat() / epProg.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val epDl = downloadsByItem[ep.id]
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(DialbirdShapeCard)
                                .background(DialbirdCardSurface)
                                .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "S${ep.seasonNumber}E${ep.episodeNumber} · ${ep.title}",
                                    color = DialbirdWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (ep.durationSec > 0) {
                                    Text(
                                        text = stringResource(Res.string.common_minutes_short, (ep.durationSec / 60).coerceAtLeast(1)),
                                        color = DialbirdTextMuted,
                                        style = TabularTextStyle,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                    )
                                }
                                if (epProg != null && epProg.positionMs >= 5_000L) {
                                    DialbirdMetadataTag(stringResource(Res.string.vod_resume), DialbirdAccentText)
                                }
                            }
                            if (ep.overview.isNotBlank()) {
                                Text(ep.overview, color = DialbirdTextMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            if (epFrac > 0.01f) {
                                val barTrack = DialbirdCardDivider
                                val barFill = DialbirdLiveGreen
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
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                DialbirdActionPill(
                                    label = stringResource(if (epProg != null && epProg.positionMs >= 5_000L) Res.string.vod_resume else Res.string.common_play),
                                    selected = true,
                                    accentTint = DialbirdLiveGreen,
                                    modifier = Modifier.focusProperties { start = FocusRequester.Cancel },
                                    onClick = { onPlayEpisode(ep, nextEp, allFlat, false) },
                                )
                                if (canDownload) {
                                    DialbirdActionPill(
                                        label = if (epDl != null) vodDownloadStatusLabel(epDl.status) else stringResource(Res.string.vod_download),
                                        selected = epDl?.status == VodDownloadEntity.STATUS_COMPLETED,
                                        accentTint = DialbirdAccentText,
                                        enabled = epDl == null || epDl.status == VodDownloadEntity.STATUS_FAILED || epDl.status == VodDownloadEntity.STATUS_CANCELLED,
                                        modifier = Modifier.focusProperties { end = FocusRequester.Cancel },
                                        onClick = { onDownloadEpisode(ep) },
                                    )
                                }
                            }
                        }
                    }
                } else {
                    item(key = "no_episodes") {
                        Text(stringResource(Res.string.vod_no_episodes_found), color = DialbirdTextMuted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
fun jellyfinPresetLabel(preset: JellyfinQualityPreset): String = when (preset) {
    JellyfinQualityPreset.AUTO_DIRECT -> stringResource(Res.string.jellyfin_quality_auto)
    JellyfinQualityPreset.HD_1080P_10M -> stringResource(Res.string.jellyfin_quality_1080p)
    JellyfinQualityPreset.HD_720P_4M -> stringResource(Res.string.jellyfin_quality_720p)
    JellyfinQualityPreset.SD_480P_1_5M -> stringResource(Res.string.jellyfin_quality_480p)
}

internal fun findCachedTmdbMetadata(
    cache: Map<String, VodMetadataCacheEntity>,
    kind: VodKind,
    title: String,
    year: String = "",
): VodMetadataCacheEntity? {
    val exact = VodMetadataEnricher.buildCacheKey(kind, title, year)
    return cache[exact] ?: cache[VodMetadataEnricher.buildCacheKey(kind, title, "")]
}

@Composable
internal fun vodDownloadStatusLabel(status: String): String = when (status) {
    VodDownloadEntity.STATUS_QUEUED -> stringResource(Res.string.vod_download_status_queued)
    VodDownloadEntity.STATUS_DOWNLOADING -> stringResource(Res.string.vod_download_status_downloading)
    VodDownloadEntity.STATUS_PAUSED -> stringResource(Res.string.vod_download_status_paused)
    VodDownloadEntity.STATUS_COMPLETED -> stringResource(Res.string.vod_download_status_completed)
    VodDownloadEntity.STATUS_FAILED -> stringResource(Res.string.vod_download_status_failed)
    VodDownloadEntity.STATUS_CANCELLED -> stringResource(Res.string.vod_download_status_cancelled)
    else -> status
}

internal fun formatDownloadBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
        b >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824.0)
        b >= 1_048_576L -> String.format(Locale.US, "%.1f MB", b / 1_048_576.0)
        b >= 1_024L -> String.format(Locale.US, "%.0f KB", b / 1_024.0)
        else -> "$b B"
    }
}

@Composable
internal fun VodPersonFilterBanner(
    personQuery: String,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(VodBannerShape)
            .background(DialbirdDrawerBlack)
            .border(1.dp, DialbirdGold.copy(alpha = 0.6f), VodBannerShape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.vod_person_filter_active, personQuery),
            color = DialbirdAccentText,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        DialbirdActionPill(
            label = stringResource(Res.string.common_clear),
            accentTint = DialbirdGold,
            onClick = onClear,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VodTmdbMetadataSection(
    meta: VodMetadataCacheEntity,
    showOverview: Boolean,
    onSelectPerson: (String) -> Unit,
) {
    val directors = remember(meta.directorsJson) { VodMetadataEnricher.directorNames(meta) }
    val cast = remember(meta.castJson) { VodMetadataEnricher.castNames(meta) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (meta.ratingVoteAvg > 0.0) {
            DialbirdMetadataTag(
                text = stringResource(Res.string.vod_tmdb_rating_badge, String.format(Locale.US, "%.1f", meta.ratingVoteAvg)),
                tint = DialbirdGold,
            )
        }
        if (showOverview && meta.overview.isNotBlank()) {
            Text(
                text = meta.overview,
                color = DialbirdWhite,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
        if (directors.isNotEmpty() || cast.isNotEmpty()) {
            VodPersonChipsGroup(
                directors = directors,
                cast = cast,
                onSelectPerson = onSelectPerson,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VodPersonChipsGroup(
    directors: List<String>,
    cast: List<String>,
    onSelectPerson: (String) -> Unit,
) {
    if (directors.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.vod_director_label), color = DialbirdTextMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                directors.forEach { person ->
                    DialbirdActionPill(
                        label = person,
                        accentTint = DialbirdGold,
                        onClick = { onSelectPerson(person) },
                    )
                }
            }
        }
    }
    if (cast.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.vod_cast_label), color = DialbirdTextMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                cast.forEach { person ->
                    DialbirdActionPill(
                        label = person,
                        accentTint = DialbirdAccentText,
                        onClick = { onSelectPerson(person) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VodDownloadsBody(
    downloads: List<VodDownloadEntity>,
    imageLoader: ImageLoader,
    state: MainUiState? = null,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int = 0,
    entryFocusRequester: FocusRequester? = null,
    upFocusRequester: FocusRequester? = null,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onPlayOffline: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    if (downloads.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 520.dp)) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.vod_downloads_empty_title),
                    body = stringResource(Res.string.vod_downloads_empty_body),
                )
            }
        }
        return
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .let { if (entryFocusRequester != null) it.focusRequester(entryFocusRequester) else it }
            .focusGroup(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        itemsIndexed(downloads, key = { _, dl -> dl.downloadId }, contentType = { _, _ -> "vod_download" }) { idx, dl ->
            val statusColor = when (dl.status) {
                VodDownloadEntity.STATUS_COMPLETED -> DialbirdLiveGreen
                VodDownloadEntity.STATUS_FAILED -> DialbirdRose
                VodDownloadEntity.STATUS_DOWNLOADING -> DialbirdGold
                else -> DialbirdAccentText
            }
            val progressText = if (dl.totalBytes > 0L) {
                val pct = ((dl.bytesDownloaded * 100L) / dl.totalBytes).coerceIn(0L, 100L)
                "${formatDownloadBytes(dl.bytesDownloaded)} / ${formatDownloadBytes(dl.totalBytes)} · $pct%"
            } else if (dl.bytesDownloaded > 0L) {
                formatDownloadBytes(dl.bytesDownloaded)
            } else {
                ""
            }
            val progressFraction = if (dl.totalBytes > 0L) {
                (dl.bytesDownloaded.toFloat() / dl.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DialbirdShapeCard)
                    .background(DialbirdCardSurface)
                    .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (dl.posterUrl.isNotBlank()) {
                    VodPosterArtwork(
                        title = dl.title,
                        posterUrl = dl.posterUrl,
                        imageLoader = if (dl.sourceId == "jellyfin") jfImageLoader ?: imageLoader else imageLoader,
                        retryGeneration = retryGeneration,
                        decodeWidthPx = 120,
                        decodeHeightPx = 180,
                        cacheKey = null,
                        modifier = Modifier
                            .width(52.dp)
                            .height(78.dp)
                            .clip(VodHeroPosterShape),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = dl.title,
                            color = DialbirdWhite,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        DialbirdMetadataTag(
                            text = vodDownloadStatusLabel(dl.status),
                            tint = statusColor,
                        )
                    }
                    if (dl.subtitle.isNotBlank()) {
                        Text(
                            text = dl.subtitle,
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (progressText.isNotBlank()) {
                        Text(
                            text = progressText,
                            color = DialbirdTextSubtle,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                        )
                    }
                    if (dl.totalBytes > 0L) {
                        val trackColor = DialbirdCardDivider
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .drawBehind {
                                        val r = size.height / 2f
                                        drawRoundRect(trackColor, cornerRadius = CornerRadius(r, r))
                                        if (progressFraction > 0f) {
                                            drawRoundRect(statusColor, size = Size(size.width * progressFraction, size.height), cornerRadius = CornerRadius(r, r))
                                        }
                                    },
                            )
                        }
                    }
                    if (dl.status == VodDownloadEntity.STATUS_FAILED && dl.errorDetail.isNotBlank()) {
                        Text(
                            text = dl.errorDetail,
                            color = DialbirdRose,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val firstUpModifier = if (idx == 0 && upFocusRequester != null) {
                            Modifier.focusProperties { up = upFocusRequester }
                        } else {
                            Modifier
                        }
                        val canMutateDl = state == null || OfflineDownloadPolicy.canMutate(dl, state)
                        val canDeleteOrPauseDl = state == null || OfflineDownloadPolicy.canDeleteOrPause(dl, state)
                        if (dl.status == VodDownloadEntity.STATUS_COMPLETED) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_download_play_offline),
                                selected = true,
                                accentTint = DialbirdLiveGreen,
                                modifier = firstUpModifier,
                                onClick = { onPlayOffline(dl.downloadId) },
                            )
                        }
                        if (canDeleteOrPauseDl &&
                            (dl.status == VodDownloadEntity.STATUS_DOWNLOADING || dl.status == VodDownloadEntity.STATUS_QUEUED)
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_download_pause),
                                accentTint = DialbirdGold,
                                modifier = firstUpModifier,
                                onClick = { onPause(dl.downloadId) },
                            )
                        }
                        if (canMutateDl &&
                            (dl.status == VodDownloadEntity.STATUS_PAUSED ||
                                dl.status == VodDownloadEntity.STATUS_FAILED ||
                                dl.status == VodDownloadEntity.STATUS_CANCELLED)
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.vod_download_resume),
                                accentTint = DialbirdGold,
                                modifier = firstUpModifier,
                                onClick = { onResume(dl.downloadId) },
                            )
                        }
                        if (canDeleteOrPauseDl) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_delete),
                                accentTint = DialbirdRose,
                                onClick = { onDelete(dl.downloadId) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun UnifiedContinueWatchingShelf(
    items: List<UnifiedContinueWatchingItem>,
    imageLoader: ImageLoader,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int,
    isTvDevice: Boolean,
    isPhoneCompact: Boolean,
    onOpenItem: (UnifiedContinueWatchingItem) -> Unit,
) {
    if (items.isEmpty()) return
    val cardWidth = if (isTvDevice) 118.dp else if (isPhoneCompact) 108.dp else 132.dp
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(Res.string.vod_smart_continue_watching),
            color = DialbirdWhite,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
        ) {
            items(items, key = { "ucw_${it.key}" }) { item ->
                val frac = (item.completionPercent / 100f).coerceIn(0f, 1f)
                VodPosterCardBase(
                    title = item.title,
                    subtitle = item.subtitle,
                    rating = "",
                    posterUrl = item.posterUrl,
                    imageLoader = if (item.source == ContinueWatchingSource.JELLYFIN) jfImageLoader ?: imageLoader else imageLoader,
                    retryGeneration = retryGeneration,
                    progressFraction = frac,
                    modifier = Modifier.width(cardWidth),
                    onClick = { onOpenItem(item) },
                )
            }
        }
    }
}

@Composable
internal fun VodWatchlistShelf(
    items: List<VodWatchlistItem>,
    imageLoader: ImageLoader,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int,
    isTvDevice: Boolean,
    isPhoneCompact: Boolean,
    onOpenItem: (VodWatchlistItem) -> Unit,
    onToggleWatchlist: (VodWatchlistItem) -> Unit,
) {
    val active = remember(items) { items.filter { !it.deleted } }
    if (active.isEmpty()) return
    val cardWidth = if (isTvDevice) 118.dp else if (isPhoneCompact) 108.dp else 132.dp
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(Res.string.vod_watchlist_title),
            color = DialbirdWhite,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
        ) {
            items(active, key = { "wl_${it.itemKey}" }) { entry ->
                VodPosterCardBase(
                    title = entry.title,
                    subtitle = entry.year.ifBlank { DialbirdStringMappers.localizedWatchlistKind(entry.itemKind) },
                    rating = "",
                    posterUrl = entry.posterUrl,
                    imageLoader = if (entry.sourceId == "jellyfin") jfImageLoader ?: imageLoader else imageLoader,
                    retryGeneration = retryGeneration,
                    progressFraction = 0f,
                    isInWatchlist = true,
                    onToggleWatchlist = { onToggleWatchlist(entry) },
                    modifier = Modifier.width(cardWidth),
                    onClick = { onOpenItem(entry) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VodWatchlistAndContinueBody(
    continueWatching: List<UnifiedContinueWatchingItem>,
    watchlist: List<VodWatchlistItem>,
    imageLoader: ImageLoader,
    jfImageLoader: ImageLoader? = null,
    retryGeneration: Int,
    entryFocusRequester: FocusRequester,
    upFocusRequester: FocusRequester,
    onOpenContinueWatching: (UnifiedContinueWatchingItem) -> Unit,
    onOpenWatchlistItem: (VodWatchlistItem) -> Unit,
    onRemoveWatchlistItem: (VodWatchlistItem) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(entryFocusRequester),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        if (continueWatching.isNotEmpty()) {
            item(key = "wl_tab_continue") {
                Text(
                    text = stringResource(Res.string.vod_smart_continue_watching),
                    color = DialbirdWhite,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            itemsIndexed(continueWatching, key = { _, it -> "wl_cw_${it.key}" }) { idx, item ->
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let { mod ->
                        if (idx == 0) mod.focusProperties { up = upFocusRequester } else mod
                    },
                    onClick = { onOpenContinueWatching(item) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = item.title,
                                color = DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.subtitle.isNotBlank()) {
                                Text(
                                    text = item.subtitle,
                                    color = DialbirdTextMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        DialbirdMetadataTag("${item.completionPercent}%", DialbirdLiveGreen)
                    }
                }
            }
        }
        if (watchlist.isNotEmpty()) {
            item(key = "wl_tab_watchlist") {
                Text(
                    text = stringResource(Res.string.vod_watchlist_title),
                    color = DialbirdWhite,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            itemsIndexed(watchlist, key = { _, it -> "wl_item_${it.itemKey}" }) { idx, entry ->
                val itemLoader = if (entry.sourceId == "jellyfin") jfImageLoader ?: imageLoader else imageLoader
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialbirdDoubleRingCard(
                        modifier = Modifier.weight(1f).let { mod ->
                            if (continueWatching.isEmpty() && idx == 0) mod.focusProperties { up = upFocusRequester } else mod
                        },
                        onClick = { onOpenWatchlistItem(entry) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (entry.posterUrl.isNotBlank()) {
                                VodPosterArtwork(
                                    title = entry.title,
                                    posterUrl = entry.posterUrl,
                                    imageLoader = itemLoader,
                                    retryGeneration = retryGeneration,
                                    decodeWidthPx = 96,
                                    decodeHeightPx = 144,
                                    cacheKey = null,
                                    modifier = Modifier
                                        .width(36.dp)
                                        .height(54.dp)
                                        .clip(VodHeroPosterShape),
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = entry.title,
                                    color = DialbirdWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val kindLabel = DialbirdStringMappers.localizedWatchlistKind(entry.itemKind)
                                val sub = listOf(entry.year, kindLabel).filter { it.isNotBlank() }.joinToString(" · ")
                                if (sub.isNotBlank()) {
                                    Text(
                                        text = sub,
                                        color = DialbirdTextMuted,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            DialbirdMetadataTag(stringResource(Res.string.common_watch), DialbirdGold)
                        }
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_watchlist_remove),
                        accentTint = DialbirdRose,
                        onClick = { onRemoveWatchlistItem(entry) },
                    )
                }
            }
        }
    }
}
