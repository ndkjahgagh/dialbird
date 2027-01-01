package com.dialbird.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.desktopTvDpadFocusFallback
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.rememberSaveableTvFocusRestoreScope
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import com.dialbird.app.vod.VodKind
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal val VodBannerShape = RoundedCornerShape(10.dp)
internal val VodRatingBadgeShape = RoundedCornerShape(6.dp)
internal val VodHeroPosterShape = RoundedCornerShape(10.dp)
internal val VodScrimBadgeFill = CinemaGlassDarkPalette.overlayScrim
internal val VodScrimRatingGold = Color(0xFFF3C969)
internal val VodScrimTrack = CinemaGlassDarkPalette.overlayCard

internal class RowFocusReturnTarget {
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
internal fun rememberRowItemFocusRequester(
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
    val catchupChannelById = rememberCatchupDownloadChannels(state.vodDownloads, state.allEnabledChannels)
    val accessibleDownloads = remember(
        state.vodDownloads,
        state.parent,
        state.activeProfile,
        state.plex,
        state.jellyfin,
        state.sources,
        state.unifiedContinueWatching,
        catchupChannelById,
        state.isProfileSelectionRequired,
    ) {
        state.vodDownloads
            .filter { dl ->
                (catchupChannelById != null || dl.itemKind != com.dialbird.app.vod.VodDownloadManager.CATCHUP) &&
                    OfflineDownloadPolicy.canAccess(dl, state, catchupChannelById)
            }
            .distinctBy { it.downloadId }
    }
    val showWatchlistTab = !mods.isPlexOnly && (activeWatchlist.isNotEmpty() || state.unifiedContinueWatching.isNotEmpty())
    var userSelectedDownloads by rememberSaveable { mutableStateOf(false) }
    var watchlistTabSelected by rememberSaveable { mutableStateOf(false) }
    var handledSearchRevision by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(state.onDemandSearchRevision) {
        if (state.onDemandSearchRevision != handledSearchRevision) {
            handledSearchRevision = state.onDemandSearchRevision
            userSelectedDownloads = false
            watchlistTabSelected = false
        }
    }
    // With no library source, Downloads is only a fallback. It must not be saved as the viewer's choice.
    val downloadsTabSelected = !mods.isPlexOnly && (userSelectedDownloads || (totalSources == 0 && !watchlistTabSelected))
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
    val librarySearch = LocalLibrarySearch.current
    val canSearch = when (activeKey) {
        "plex" -> showPlex && state.plex.isConfigured && !plexLibraryProfiles(state).requiresChoice
        "jellyfin" -> showJellyfin
        else -> activeKey.isNotEmpty() && state.iptvVodEnabled
    }
    DisposableEffect(librarySearch, activeKey, canSearch) {
        if (librarySearch != null && canSearch) {
            librarySearch.open = {
                userSelectedDownloads = false
                watchlistTabSelected = false
                librarySearch.pending = true
            }
        }
        onDispose {
            librarySearch?.open = null
            librarySearch?.pending = false
        }
    }
    val bodyEntryRequester = remember { FocusRequester() }
    val sourceHeaderFocusRequester = remember { FocusRequester() }
    val refreshFocusRequester = remember { FocusRequester() }
    val personFilterClearFocus = remember { FocusRequester() }
    val focusRestore = rememberSaveableTvFocusRestoreScope()
    val totalTabs = if (mods.isPlexOnly) 1 else totalSources + 1 + (if (showWatchlistTab) 1 else 0)
    val headerTakesEntry = !mods.isPlexOnly
    LaunchedEffect(mods.isPlexOnly, userSelectedDownloads, watchlistTabSelected) {
        if (mods.isPlexOnly) {
            if (userSelectedDownloads) userSelectedDownloads = false
            if (watchlistTabSelected) watchlistTabSelected = false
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
        downloadsTabSelected -> accessibleDownloads.isNotEmpty()
        activeKey == "plex" && showPlex -> true
        activeKey == "jellyfin" && showJellyfin -> true
        activeKey.isNotEmpty() && mods.iptvVod && state.iptvVodEnabled -> true
        else -> false
    }
    val hideRefreshForDisconnectedPlex =
        activeKey == "plex" && showPlex && !downloadsTabSelected && !watchlistTabSelected && !state.plex.isConfigured
    val showPersonFilterBanner =
        !downloadsTabSelected && !watchlistTabSelected && activeKey != "plex" && state.personFilterQuery.isNotBlank()
    val headerDownFocusRequester = when {
        showPersonFilterBanner -> personFilterClearFocus
        hasFocusableBody -> bodyEntryRequester
        else -> FocusRequester.Default
    }
    val effectiveBodyEntryRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester)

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
                delay(40L)
                val target = focusRestore.restoreTarget() ?: contentEntryFocusRequester ?: bodyEntryRequester
                restored = runCatching { target.requestFocus() }.getOrDefault(false)
                if (!restored) {
                    withFrameNanos { }
                    restored = runCatching { (contentEntryFocusRequester ?: refreshFocusRequester).requestFocus() }.getOrDefault(false)
                }
            }
            if (restored) {
                viewModel.catalog.consumePendingContentFocusRestore()
            } else {
                // Consume after one final frame fallback only if focusable nodes haven't mounted yet.
                withFrameNanos { }
                runCatching { (contentEntryFocusRequester ?: refreshFocusRequester).requestFocus() }
                viewModel.catalog.consumePendingContentFocusRestore()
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
    val palette = LocalDialbirdColors.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("library-content"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header + source switcher (shown when >1 VOD source is active, plus refresh pill)
        val refreshRequester = if (!hasActiveBody && !headerTakesEntry) {
            contentEntryFocusRequester ?: refreshFocusRequester
        } else {
            refreshFocusRequester
        }
        val topNav = com.dialbird.app.ui.theme.LocalTopNavigation.current
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .desktopTvDpadFocusFallback(state.isTvDevice)
                .focusGroup(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val wideHeader = LocalWindowInfo.current.containerSize.width >= with(LocalDensity.current) { 900.dp.roundToPx() }
            if (!isPhoneCompact && headerTakesEntry && (state.isTvDevice || wideHeader)) {
                Text(
                    text = stringResource(Res.string.vod_library_heading),
                    color = palette.textPrimary,
                    fontSize = if (state.isTvDevice) 25.sp else 27.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 190.dp).padding(end = 16.dp).semantics { heading() },
                )
            }
            if (headerTakesEntry) {
                // Attach up/down/edge directly on item pills because LazyRow's internal ScrollableNode owns
                // a FocusTargetNode that stops descendant fetchFocusProperties() from seeing outer focusProperties.
                LazyRow(
                    state = sourceRowState,
                    modifier = Modifier
                        .weight(1f)
                        .selectableGroup()
                        .observeLibraryEntry(primarySourceFocus)
                        .focusRequester(primarySourceFocus)
                        .focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showPlex) {
                        item(key = "src_plex") {
                            val pillReq = rememberRowItemFocusRequester(headerFocusReturn, "plex")
                            val service = stringResource(Res.string.plex_label)
                            val server = state.plex.serverName.ifBlank { service }
                            DialbirdActionPill(
                                label = if (!server.contains(service, true)) "$service · $server" else server,
                                selected = !downloadsTabSelected && !watchlistTabSelected && activeKey == "plex",
                                selectable = true,
                                role = Role.Tab,
                                accentTint = DialbirdGold,
                                focusRequester = pillReq,
                                onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "plex" },
                                modifier = Modifier.focusProperties {
                                    start = navigationFocusRequester ?: FocusRequester.Cancel
                                    if (topNav != null) up = topNav
                                    down = headerDownFocusRequester
                                },
                                onClick = {
                                    userSelectedDownloads = false
                                    watchlistTabSelected = false
                                    viewModel.selectOnDemandSource("plex")
                                },
                            )
                        }
                    }
                    if (showJellyfin) {
                        item(key = "src_jellyfin") {
                            val pillReq = rememberRowItemFocusRequester(headerFocusReturn, "jellyfin")
                            val service = stringResource(Res.string.jellyfin_label)
                            val server = state.jellyfin.serverName.ifBlank { service }
                            DialbirdActionPill(
                                label = if (!server.contains(service, true)) "$service · $server" else server,
                                selected = !downloadsTabSelected && !watchlistTabSelected && activeKey == "jellyfin",
                                selectable = true,
                                role = Role.Tab,
                                accentTint = DialbirdGold,
                                focusRequester = pillReq,
                                onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "jellyfin" },
                                modifier = Modifier.focusProperties {
                                    start = if (!showPlex) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                                    if (topNav != null) up = topNav
                                    down = headerDownFocusRequester
                                },
                                onClick = {
                                    userSelectedDownloads = false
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
                            selectable = true,
                            role = Role.Tab,
                            accentTint = DialbirdGold,
                            focusRequester = pillReq,
                            onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = src.id },
                            modifier = Modifier.focusProperties {
                                start = if (isFirstSource) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                                if (topNav != null) up = topNav
                                down = headerDownFocusRequester
                            },
                            onClick = {
                                userSelectedDownloads = false
                                watchlistTabSelected = false
                                viewModel.selectOnDemandSource(src.id)
                            },
                        )
                    }
                    item(key = "src_downloads") {
                        val pillReq = rememberRowItemFocusRequester(headerFocusReturn, "downloads")
                        DialbirdActionPill(
                            label = if (accessibleDownloads.isNotEmpty()) {
                                stringResource(Res.string.vod_downloads_tab_count, accessibleDownloads.size)
                            } else {
                                stringResource(Res.string.vod_downloads_tab)
                            },
                            selected = downloadsTabSelected && !watchlistTabSelected,
                            selectable = true,
                            role = Role.Tab,
                            accentTint = DialbirdGold,
                            focusRequester = pillReq,
                            onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "downloads" },
                            modifier = Modifier.focusProperties {
                                start = if (totalSources == 0) (navigationFocusRequester ?: FocusRequester.Cancel) else FocusRequester.Default
                                if (topNav != null) up = topNav
                                end = when {
                                    showWatchlistTab -> FocusRequester.Default
                                    !hideRefreshForDisconnectedPlex -> refreshRequester
                                    else -> FocusRequester.Cancel
                                }
                                down = headerDownFocusRequester
                            },
                            onClick = {
                                watchlistTabSelected = false
                                userSelectedDownloads = true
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
                                selectable = true,
                                role = Role.Tab,
                                accentTint = DialbirdGold,
                                focusRequester = pillReq,
                                onPillFocusChanged = { focused -> if (focused) headerFocusReturn.lastFocusedKey = "watchlist" },
                                modifier = Modifier.focusProperties {
                                    if (topNav != null) up = topNav
                                    end = if (!hideRefreshForDisconnectedPlex) refreshRequester else FocusRequester.Cancel
                                    down = headerDownFocusRequester
                                },
                                onClick = {
                                    userSelectedDownloads = false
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
            if (!hideRefreshForDisconnectedPlex) {
                Spacer(Modifier.width(8.dp))
                DialbirdActionPill(
                    label = stringResource(Res.string.common_refresh),
                    focusRequester = refreshRequester,
                    modifier = Modifier.observeLibraryEntry(refreshRequester).focusProperties {
                        start = if (headerTakesEntry) FocusRequester.Default else (navigationFocusRequester ?: FocusRequester.Cancel)
                        end = FocusRequester.Cancel
                        down = when {
                            showPersonFilterBanner -> personFilterClearFocus
                            headerTakesEntry && hasFocusableBody -> bodyEntryRequester
                            !headerTakesEntry && hasActiveBody && hasFocusableBody -> effectiveBodyEntryRequester
                            else -> refreshRequester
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
        if (showPersonFilterBanner) {
            LaunchedEffect(state.personFilterQuery, activeKey) {
                if (state.isTvDevice) runCatching { personFilterClearFocus.requestFocus() }
            }
            VodPersonFilterBanner(
                clearFocus = personFilterClearFocus,
                clearModifier = Modifier.focusProperties {
                    start = navigationFocusRequester ?: FocusRequester.Cancel
                    end = FocusRequester.Cancel
                    up = bodyUpFocusResolver?.invoke() ?: if (headerTakesEntry) primarySourceFocus else refreshRequester
                    down = if (hasFocusableBody) effectiveBodyEntryRequester else FocusRequester.Default
                },
                personQuery = state.personFilterQuery,
                isTvDevice = state.isTvDevice,
                onClear = { viewModel.filterVodByPerson("") },
            )
        }
        val effectiveBodyUpFocusRequester = if (showPersonFilterBanner) {
            personFilterClearFocus
        } else if (headerTakesEntry) {
            primarySourceFocus
        } else {
            refreshFocusRequester
        }
        val effectiveBodyUpFocusResolver: (() -> FocusRequester?)? = if (showPersonFilterBanner) {
            { personFilterClearFocus }
        } else {
            bodyUpFocusResolver
        }
        if (watchlistTabSelected) {
            VodWatchlistAndContinueBody(
                continueWatching = state.unifiedContinueWatching,
                watchlist = activeWatchlist,
                imageLoader = defaultImageLoader,
                jfImageLoader = jfImageLoader,
                retryGeneration = artworkRetryGen,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = effectiveBodyUpFocusRequester,
                upFocusResolver = effectiveBodyUpFocusResolver,
                state = state,
                onOpenContinueWatching = { viewModel.openUnifiedContinueWatchingItem(it) },
                onOpenWatchlistItem = { entry -> viewModel.openWatchlistEntry(entry) },
                onRemoveWatchlistItem = { entry -> viewModel.toggleVodWatchlist(entry) },
            )
        } else if (downloadsTabSelected) {
            VodDownloadsBody(
                directoryUsage = viewModel.vodDownloadController::directoryUsageBytes,
                subtitleWarning = viewModel.vodDownloadController::missingMandatorySubtitleWarning,
                downloads = accessibleDownloads,
                catchupChannelById = catchupChannelById,
                state = state,
                imageLoader = defaultImageLoader,
                jfImageLoader = jfImageLoader,
                retryGeneration = artworkRetryGen,
                entryFocusRequester = if (headerTakesEntry) bodyEntryRequester else (contentEntryFocusRequester ?: bodyEntryRequester),
                upFocusRequester = effectiveBodyUpFocusRequester,
                upFocusResolver = effectiveBodyUpFocusResolver,
                onChoosePlexProfile = if (showPlex) {
                    {
                        userSelectedDownloads = false
                        watchlistTabSelected = false
                        viewModel.selectOnDemandSource("plex")
                    }
                } else null,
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
                    upFocusRequester = effectiveBodyUpFocusRequester,
                    upFocusResolver = effectiveBodyUpFocusResolver,
                navigationFocusRequester = navigationFocusRequester,
                onOpenDownloadsTab = if (headerTakesEntry) ({ userSelectedDownloads = true }) else null,
            )
        } else if (activeKey == "jellyfin" && showJellyfin) {
            JellyfinLibraryBody(
                state = state,
                viewModel = viewModel,
                defaultImageLoader = defaultImageLoader,
                imageLoader = jfImageLoader,
                retryGeneration = artworkRetryGen,
                onRetryArtwork = { artworkRetryGen++ },
                isPhoneCompact = isPhoneCompact,
                focusRestore = focusRestore,
                entryFocusRequester = effectiveBodyEntryRequester,
                upFocusRequester = effectiveBodyUpFocusRequester,
                upFocusResolver = effectiveBodyUpFocusResolver,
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
                entryFocusRequester = effectiveBodyEntryRequester,
                upFocusRequester = effectiveBodyUpFocusRequester,
                upFocusResolver = effectiveBodyUpFocusResolver,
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
            onToggleWatched = { targetItem, watched ->
                viewModel.setPlexItemWatched(targetItem, watched)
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
        val jfCacheAccountKey = remember(state.activeProfile.id, state.jellyfin.serverUrl, state.jellyfin.username) {
            buildJellyfinCacheAccountKey(state.activeProfile.id, state.jellyfin.serverUrl, state.jellyfin.username)
        }
        val jfInWatchlist = remember(detailItem, state.vodWatchlist) { viewModel.isInJellyfinWatchlist(detailItem) }
        val jfWatchlistPoster = remember(state.jellyfin.serverUrl, detailItem) {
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
            watchedThresholdPercent = state.watchedThresholdPercent,
            hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
            canToggleWatched = !state.isMutationRestricted,
            onToggleWatched = { targetItem, watched -> viewModel.setJellyfinItemWatched(targetItem, watched) },
            onToggleWatchlist = { viewModel.toggleJellyfinWatchlist(detailItem, jfWatchlistPoster) },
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
            viewModel.isInVodWatchlist(detail.item.savedItemId, vodItemKind, detail.item.sourceId)
        }
        IptvVodDetailDialog(
            detail = detail,
            imageLoader = defaultImageLoader,
            retryGeneration = artworkRetryGen,
            hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
            isLoading = state.iptvVod.isLoadingDetail,
            progressByKey = state.progressByKey,
            watchedThresholdPercent = state.watchedThresholdPercent,
            tmdbMeta = vodTmdbMeta,
            downloads = state.vodDownloads,
            canDownload = !state.isMutationRestricted && OfflineDownloadPolicy.allowsEnqueue(
                categoryName = viewModel.resolveVodCategoryName(detail.item, state),
                contentRating = detail.item.rating,
                state = state,
                isAdult = detail.item.isAdult,
            ),
            isInWatchlist = vodInWatchlist,
            onToggleWatchlist = {
                viewModel.toggleVodWatchlist(
                    itemId = detail.item.savedItemId,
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

@Composable
internal fun VodPersonFilterBanner(
    personQuery: String,
    clearFocus: FocusRequester? = null,
    clearModifier: Modifier = Modifier,
    isTvDevice: Boolean = false,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(VodBannerShape)
            .background(DialbirdDrawerBlack)
            .border(1.dp, DialbirdGold.copy(alpha = 0.6f), VodBannerShape)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .desktopTvDpadFocusFallback(isTvDevice),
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
            focusRequester = clearFocus,
            modifier = clearModifier,
            onClick = onClear,
        )
    }
}

internal class LibrarySearchTarget(val entryRequester: FocusRequester? = null) {
    var open by mutableStateOf<(() -> Unit)?>(null)
    var pending by mutableStateOf(false)

    // While providers exchange controls, an absent or ambiguous target must fall
    // back to normal spatial focus search instead of forcing a stale requester.
    internal var entryCount by mutableIntStateOf(0)
    val entryAttached: Boolean get() = entryCount == 1
}

@Composable
internal fun Modifier.observeLibraryEntry(requester: FocusRequester?, enabled: Boolean = true): Modifier {
    val target = LocalLibrarySearch.current
    return if (enabled && requester != null && target != null && target.entryRequester === requester) {
        then(LibraryEntryElement(target))
    } else this
}

private data class LibraryEntryElement(val target: LibrarySearchTarget) : ModifierNodeElement<LibraryEntryNode>() {
    override fun create() = LibraryEntryNode(target)
    override fun update(node: LibraryEntryNode) = node.moveTo(target)
}

private class LibraryEntryNode(private var target: LibrarySearchTarget) : Modifier.Node() {
    override fun onAttach() { target.entryCount++ }
    override fun onDetach() { target.entryCount-- }

    fun moveTo(next: LibrarySearchTarget) {
        if (target === next) return
        if (isAttached) target.entryCount--
        target = next
        if (isAttached) target.entryCount++
    }
}

internal val LocalLibrarySearch = androidx.compose.runtime.staticCompositionLocalOf<LibrarySearchTarget?> { null }

@Composable
internal fun FocusLibrarySearch(field: FocusRequester, fallback: FocusRequester) {
    val target = LocalLibrarySearch.current ?: return
    LaunchedEffect(target, field, fallback, target.pending) {
        if (!target.pending) return@LaunchedEffect
        // Downloads can replace the field. Leave the request pending if this
        // effect is cancelled so the replacement can consume it.
        repeat(3) {
            withFrameNanos { }
            if (field.requestFocusSafely()) {
                target.pending = false
                return@LaunchedEffect
            }
        }
        fallback.requestFocusSafely()
        target.pending = false
    }
}
