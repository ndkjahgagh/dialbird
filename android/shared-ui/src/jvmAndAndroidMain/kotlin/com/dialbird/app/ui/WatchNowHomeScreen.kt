package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.vod.JellyfinPosterCard
import com.dialbird.app.ui.vod.PlexPosterCard
import com.dialbird.app.ui.vod.PlexShelfKind
import com.dialbird.app.ui.vod.VodPosterCardBase
import com.dialbird.app.ui.vod.rememberUnifiedContinueArtwork
import com.dialbird.app.ui.vod.episodeCaption
import com.dialbird.app.ui.vod.hasResumePosition
import com.dialbird.app.ui.vod.plexHomeShelves
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.jellyfinServerHttpOrigin
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Shared Home screen access policy ensuring Watchlist and Continue Watching shelves enforce the same
 * module gating, Plex Home PIN lock, ParentalGate, and ProfileController rules as playback entry points.
 */
internal object HomeVodAccessPolicy {
    fun filterWatchlist(
        state: MainUiState,
        showPlex: Boolean,
        showJellyfin: Boolean,
    ): List<VodWatchlistItem> {
        val effRules = state.effectiveParentRules
        if (effRules.restricted && effRules.lockReplays) return emptyList()
        if (!DialbirdNavPolicy.canShowVodLibrary(state)) return emptyList()
        val hasRatingCeiling = effRules.restricted && !effRules.maxRating.isNullOrBlank()
        val hasGroupGate = (effRules.restricted && effRules.groups.isNotEmpty()) ||
            !state.activeProfile.allowedGroupsJson.isNullOrBlank()
        val activeServer = state.plex.serverMachineId.trim()
        val activeUser = state.plex.activeHomeUserUuid.trim()
        return state.vodWatchlist.filter { entry ->
            if (entry.deleted) return@filter false
            if (entry.profileId.isNotBlank() && entry.profileId != state.activeProfile.id) return@filter false
            val kindLower = entry.itemKind.lowercase()
            val isPlex = "plex" in kindLower || entry.sourceId == "plex"
            val isJellyfin = !isPlex && ("jellyfin" in kindLower || entry.sourceId == "jellyfin")
            when {
                isPlex -> {
                    if (!showPlex || state.plex.homeSessionLocked) return@filter false
                    val entryServer = entry.serverIdentity.trim()
                    val entryUser = entry.userIdentity.trim()
                    if (entryServer.isNotEmpty() && activeServer.isNotEmpty() && entryServer != activeServer) {
                        return@filter false
                    }
                    if (entryUser.isNotEmpty()) {
                        if (!entryUser.equals(activeUser, ignoreCase = true)) return@filter false
                    } else if (entryServer.isNotEmpty() && activeUser.isNotEmpty()) {
                        return@filter false
                    }
                }
                isJellyfin -> if (!showJellyfin) return@filter false
                else -> if (!state.enabledModules.iptvVod) return@filter false
            }
            val itemRating = entry.contentRating.trim()
            val itemCategory = entry.categoryName.trim()
            if (effRules.restricted) {
                if (hasRatingCeiling && itemRating.isEmpty()) return@filter false
                if (itemRating.isNotEmpty()) {
                    if (!ParentalGate.allowsRating(itemRating, effRules)) return@filter false
                    if (effRules.blockAdult && ParentalGate.isAdultCategory(itemRating)) return@filter false
                }
                if (effRules.blockAdult && ParentalGate.isAdultCategory(entry.title)) return@filter false
            }
            if (hasGroupGate || itemCategory.isNotEmpty()) {
                if (!ParentalGate.allowsVodCategory(itemCategory, effRules, itemRating.ifEmpty { null }) ||
                    !ProfileController.allowsVodCategory(itemCategory, state.activeProfile)
                ) {
                    return@filter false
                }
            }
            true
        }
    }

    fun filterLocalProgress(
        state: MainUiState,
        showIptv: Boolean,
        showPlex: Boolean,
        showJellyfin: Boolean,
        canPromote: (PlaybackProgressEntity) -> Boolean,
    ): List<PlaybackProgressEntity> {
        val effRules = state.effectiveParentRules
        val vodParentalLocked = effRules.restricted && effRules.lockReplays
        if (!showIptv || vodParentalLocked || state.continueWatching.isEmpty()) return emptyList()
        val restrictedOrScoped = effRules.restricted ||
            state.activeProfile.isKidsProfile ||
            !state.activeProfile.allowedGroupsJson.isNullOrBlank()
        val channelsById by lazy(LazyThreadSafetyMode.NONE) {
            state.visibleChannels.associateBy { it.channelId }
        }
        return state.continueWatching.asSequence()
            .filter { item ->
                if (item.itemType.equals("live", ignoreCase = true) || item.positionMs <= 0L) return@filter false
                if (item.profileId.isNotBlank() && item.profileId != state.activeProfile.id) return@filter false
                val typeLower = item.itemType.lowercase()
                val moduleAllowed = when {
                    "plex" in typeLower -> showPlex && !state.plex.homeSessionLocked
                    "jellyfin" in typeLower -> showJellyfin
                    typeLower == "recording" || typeLower == "dvr" -> state.enabledModules.effectiveDvr
                    typeLower == "offline_vod" -> showPlex && !state.plex.homeSessionLocked
                    typeLower == "iptv_vod" -> state.enabledModules.iptvVod && state.showOnDemandTab
                    typeLower == "replay" -> state.enabledModules.effectiveSports && !vodParentalLocked
                    typeLower == "vod" -> (state.enabledModules.iptvVod || state.enabledModules.effectiveSports) && !vodParentalLocked
                    else -> showIptv
                }
                if (!moduleAllowed) return@filter false
                if (effRules.restricted && effRules.blockAdult && ParentalGate.isAdultCategory(item.title)) {
                    return@filter false
                }
                val chId = item.channelId?.trim().orEmpty()
                if (chId.isNotEmpty()) {
                    val ch = channelsById[chId]
                    if (ch != null) {
                        if (!ParentalGate.allowsChannel(ch, effRules) ||
                            !ProfileController.allowsChannel(ch, state.activeProfile)
                        ) {
                            return@filter false
                        }
                    } else if (restrictedOrScoped) {
                        return@filter false
                    }
                }
                if (restrictedOrScoped) {
                    if (!canPromote(item)) return@filter false
                }
                true
            }
            .take(10)
            .toList()
    }
}

@Composable
fun WatchNowHomeScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    entryFocus: FocusRequester,
    onEntryAttachedChanged: (Boolean) -> Unit = {},
) {
    val palette = LocalDialbirdColors.current
    val mods = state.enabledModules
    val showIptv = mods.iptvLive
    val showSports = mods.effectiveSports
    val showDvr = mods.effectiveDvr
    val canShowVod = DialbirdNavPolicy.canShowVodLibrary(state)
    val vodParentalLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    val showPlex = mods.plex && !vodParentalLocked && !state.plex.homeSessionLocked
    val showJellyfin = mods.jellyfin && state.jellyfin.enabled && state.jellyfin.isConfigured && !vodParentalLocked

    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val available = remember(showIptv, state.visibleChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (!showIptv) emptyList()
        else if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) state.visibleChannels
        else state.visibleChannels.filterNot { it.channelId in state.unhealthyChannelIds }
    }
    val favorites = remember(available, state.favoriteChannelIds) {
        ChannelDirectoryPolicy.resolveFavoriteChannels(available, state.favoriteChannelIds, limit = 12)
    }
    val live = favorites.ifEmpty { available.take(12) }

    val plexShelves = remember(showPlex, state.plex.hubs, state.effectiveParentRules, state.activeProfile) {
        if (!showPlex) emptyList()
        else plexHomeShelves(state.plex.hubs) {
            ParentalGate.allowsVodCategory(it.librarySectionTitle, state.effectiveParentRules, it.contentRating) &&
                ProfileController.allowsVodCategory(it.librarySectionTitle, state.activeProfile)
        }
    }
    val plexDownloads = remember(
        showPlex,
        state.vodDownloads,
        state.effectiveParentRules,
        state.activeProfile,
        state.plex,
        state.unifiedContinueWatching,
    ) {
        if (!showPlex) emptyList()
        else state.vodDownloads.filter { dl ->
            dl.sourceId == "plex" &&
                dl.status == VodDownloadEntity.STATUS_COMPLETED &&
                OfflineDownloadPolicy.canAccess(dl, state)
        }.take(12)
    }
    val plexResume = plexShelves.firstOrNull { it.kind == PlexShelfKind.CONTINUE }
        ?.items?.firstOrNull(PlexMediaItem::availableForHomeResume)

    val jellyfinItems = remember(showJellyfin, state.jellyfin.resumeItems, state.effectiveParentRules, state.activeProfile) {
        if (showJellyfin) {
            state.jellyfin.resumeItems.asSequence()
                .filter {
                    it.resumePositionMs > 0 &&
                        ParentalGate.allowsVodCategory(it.libraryViewName, state.effectiveParentRules, it.officialRating) &&
                        ProfileController.allowsVodCategory(it.libraryViewName, state.activeProfile)
                }
                .take(10).toList()
        } else emptyList()
    }
    val resume = jellyfinItems.firstOrNull()
    val otherProgress = remember(
        showIptv,
        showPlex,
        showJellyfin,
        vodParentalLocked,
        state.continueWatching,
        state.effectiveParentRules,
        state.activeProfile,
        state.visibleChannels,
        state.enabledModules,
        state.showOnDemandTab,
        state.plex.homeSessionLocked,
        state.recordings,
        state.sportsReplays,
        state.vodDownloads,
    ) {
        HomeVodAccessPolicy.filterLocalProgress(
            state = state,
            showIptv = showIptv,
            showPlex = showPlex,
            showJellyfin = showJellyfin,
            canPromote = viewModel::canPromoteHomeResume,
        )
    }
    val localResume = if (plexResume == null && resume == null) {
        otherProgress.firstOrNull(viewModel::canPromoteHomeResume)
    } else null
    val featuredChannel = if (showIptv && plexResume == null && resume == null && localResume == null) {
        favorites.firstOrNull()
    } else null
    val hasHero = plexResume != null || resume != null || localResume != null || featuredChannel != null
    val hasEnabledSource = showIptv && state.sources.any { it.enabled }

    val artworkHost = rememberPlatformArtworkHost()
    val defaultImageLoader = remember(artworkHost) { artworkHost.defaultImageLoader() }
    val session = state.jellyfin.sessionRevision
    val server = state.jellyfin.serverUrl
    val jfImageLoader = remember(artworkHost, server, showJellyfin, session) {
        if (showJellyfin) artworkHost.getOrCreateJellyfinImageLoader(viewModel.jellyfinServerHttpOrigin()) else null
    }
    LaunchedEffect(showJellyfin, session) {
        if (showJellyfin && state.jellyfin.views.isEmpty()) viewModel.loadJellyfinHome()
    }
    LaunchedEffect(showPlex, state.plex.isConfigured, state.plex.sessionRevision) {
        if (showPlex && state.plex.isConfigured && !state.plex.isLoadingHome) {
            viewModel.loadPlexHomeHubs(forceRefresh = false)
        }
    }

    val reimagined = !state.simpleTvMode
    val owner = listOf(state.activeProfile.id, state.plex.serverMachineId, state.plex.activeHomeUserUuid,
        state.jellyfin.serverUrl.hashCode(), state.jellyfin.username.hashCode())
    var lastFocusedKey by rememberSaveable(owner, reimagined) { mutableStateOf<String?>(null) }
    var lastFocusedScrollIndex by rememberSaveable(owner, reimagined) { mutableStateOf(0) }
    val requesters = rememberTvFocusRestoreScope()
    val listState = androidx.compose.runtime.key(owner, reimagined) { rememberLazyListState() }
    // Restore the entire feature, including its source and live badge, when entering from the header.
    LaunchedEffect(lastFocusedKey, reimagined, state.isTvDevice) {
        if (reimagined && state.isTvDevice && lastFocusedKey == "hero") {
            listState.scrollToItem(0)
        }
    }
    LaunchedEffect(state.pendingContentFocusRestore, state.returnToContentFocusSeq) {
        if (state.pendingContentFocusRestore) {
            withFrameNanos { }
            var restored = lastFocusedKey?.let {
                requesters.rememberRequester(it).requestFocusSafely()
            } == true
            if (!restored && lastFocusedKey != null) {
                val totalItems = listState.layoutInfo.totalItemsCount
                if (totalItems > 0) {
                    val targetIdx = lastFocusedScrollIndex.coerceIn(0, totalItems - 1)
                    listState.scrollToItem(targetIdx)
                    withFrameNanos { }
                    restored = lastFocusedKey?.let {
                        requesters.rememberRequester(it).requestFocusSafely()
                    } == true
                }
            }
            if (!restored) {
                if (listState.firstVisibleItemIndex > 0) {
                    listState.scrollToItem(0)
                    withFrameNanos { }
                }
                entryFocus.requestFocusSafely()
            }
            viewModel.consumePendingContentFocusRestore()
        }
    }
    fun Modifier.homeFocus(key: String): Modifier =
        focusRequester(requesters.rememberRequester(key)).onFocusChanged {
            if (it.isFocused) {
                lastFocusedKey = key
                lastFocusedScrollIndex = listState.firstVisibleItemIndex
            }
        }

    val activeWatchlist = remember(
        state.vodWatchlist,
        state.effectiveParentRules,
        state.activeProfile,
        state.enabledModules,
        state.showOnDemandTab,
        state.plex.homeSessionLocked,
        state.plex.serverMachineId,
        state.plex.activeHomeUserUuid,
        showPlex,
        showJellyfin,
    ) {
        HomeVodAccessPolicy.filterWatchlist(
            state = state,
            showPlex = showPlex,
            showJellyfin = showJellyfin,
        )
    }
    val smartContinueItems = remember(state.unifiedContinueWatching, showPlex, showJellyfin, vodParentalLocked, state.effectiveParentRules, state.activeProfile) {
        if (vodParentalLocked) {
            emptyList()
        } else {
            state.unifiedContinueWatching.filter { item ->
                val pItem = item.plexItem
                val jItem = item.jellyfinItem
                when {
                    item.source == ContinueWatchingSource.PLEX && !showPlex -> false
                    item.source == ContinueWatchingSource.JELLYFIN && !showJellyfin -> false
                    pItem != null ->
                        ParentalGate.allowsVodCategory(pItem.librarySectionTitle, state.effectiveParentRules, pItem.contentRating) &&
                            ProfileController.allowsVodCategory(pItem.librarySectionTitle, state.activeProfile)
                    jItem != null ->
                        ParentalGate.allowsVodCategory(jItem.libraryViewName, state.effectiveParentRules, jItem.officialRating) &&
                            ProfileController.allowsVodCategory(jItem.libraryViewName, state.activeProfile)
                    else -> true
                }
            }
        }
    }
    val failingSources = remember(state.sources) {
        state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
    }
    val topGames = remember(state.games) { state.games.take(10) }
    val topRecordings = remember(state.recordings, state.trashedRecordingIds) {
        state.recordings
            .filterNot { it.id in state.trashedRecordingIds }
            .filter(::isDirectlyOpenableHomeRecording)
            .take(8)
    }
    val smartContinuePreview12 = remember(smartContinueItems) { smartContinueItems.take(12) }
    val smartContinuePreview15 = remember(smartContinueItems) { smartContinueItems.take(15) }
    val activeWatchlistPreview12 = remember(activeWatchlist) { activeWatchlist.take(12) }
    val activeWatchlistPreview15 = remember(activeWatchlist) { activeWatchlist.take(15) }
    val featuredLive = if (reimagined) remember(favorites, available, state.lastChannelId) {
        favorites.firstOrNull() ?: available.firstOrNull { it.channelId == state.lastChannelId }
            ?: available.firstOrNull()
    } else null
    val newHome = if (reimagined) remember(
        owner, plexShelves, jellyfinItems, smartContinuePreview15, otherProgress, localResume,
        featuredLive, available, favorites, state.watchedThresholdPercent, viewModel,
    ) {
        buildHomeFeed(
            viewModel, plexShelves, jellyfinItems, smartContinuePreview15, otherProgress,
            localResume, featuredLive, available.take(12), favorites, state.watchedThresholdPercent,
        )
    } else null
    val newHomeHasEntry = newHome != null && (
        newHome.hero != null || newHome.continuing.isNotEmpty() || newHome.live.isNotEmpty() ||
            newHome.recent.isNotEmpty() || newHome.favorites.isNotEmpty() || (showDvr && topRecordings.isNotEmpty())
        )
    val firstFocusableKey = remember(
        newHomeHasEntry,
        state.simpleTvMode,
        showIptv,
        canShowVod,
        smartContinueItems,
        activeWatchlist,
        hasHero,
        showPlex,
        state.plex.isConfigured,
        plexShelves,
        plexDownloads,
        showSports,
        state.games,
        showDvr,
        state.recordings,
        jellyfinItems,
        otherProgress,
    ) {
        if (state.simpleTvMode) {
            when {
                showIptv -> "simple_live"
                canShowVod -> "simple_watchlist"
                smartContinueItems.isNotEmpty() -> "simple_ucw:${smartContinueItems.first().key}"
                activeWatchlist.isNotEmpty() -> "simple_wl:${activeWatchlist.first().itemKey}"
                else -> null
            }
        } else {
            when {
                newHomeHasEntry -> null // The redesigned hero or first row owns the entry requester.
                hasHero -> "hero"
                showPlex && !state.plex.isConfigured -> "home_plex_setup"
                plexShelves.isNotEmpty() -> plexShelves.first().let { it.cardKey(it.items.first()) }
                showPlex && plexDownloads.isNotEmpty() -> "plex_dl:${plexDownloads.first().downloadId}"
                showIptv -> "guide"
                showSports && state.games.isNotEmpty() -> "sports_nav"
                showDvr && state.recordings.isNotEmpty() -> "rec_nav"
                smartContinueItems.isNotEmpty() -> "ucw:${smartContinueItems.first().key}"
                jellyfinItems.isNotEmpty() -> "jellyfin:${jellyfinItems.first().id}"
                otherProgress.isNotEmpty() -> "progress:${otherProgress.first().itemKey}"
                activeWatchlist.isNotEmpty() -> "wl:${activeWatchlist.first().itemKey}"
                else -> null
            }
        }
    }
    fun Modifier.assignEntryFocusIfFirst(key: String): Modifier =
        then(if (key == firstFocusableKey) Modifier.focusRequester(entryFocus) else Modifier)
            .homeFocus(key)

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (state.simpleTvMode) {
            item(key = "simple_tv_quick_actions") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (showIptv) {
                        val quickChannel = featuredChannel ?: live.firstOrNull()
                        item(key = "simple_live_tv") {
                            SimpleTvHomeCard(
                                title = stringResource(Res.string.bucket_live_tv),
                                subtitle = quickChannel?.title ?: stringResource(Res.string.guide_watch_live_title),
                                badge = stringResource(Res.string.common_live),
                                badgeColor = DialbirdLiveGreen,
                                modifier = Modifier.width(236.dp).assignEntryFocusIfFirst("simple_live"),
                                onClick = {
                                    if (quickChannel != null) viewModel.openChannelInSinglePlayer(quickChannel)
                                    else viewModel.selectSection(NavSection.TV_GUIDE)
                                },
                            )
                        }
                        item(key = "simple_guide") {
                            SimpleTvHomeCard(
                                title = stringResource(Res.string.nav_tv_guide),
                                subtitle = stringResource(Res.string.common_browse_tv_guide),
                                badge = "${available.size}",
                                badgeColor = DialbirdAccentText,
                                modifier = Modifier.width(236.dp).assignEntryFocusIfFirst("simple_guide"),
                                onClick = { viewModel.selectSection(NavSection.TV_GUIDE) },
                            )
                        }
                    }
                    if (canShowVod) {
                        item(key = "simple_watchlist") {
                            SimpleTvHomeCard(
                                title = stringResource(Res.string.vod_watchlist_title),
                                subtitle = stringResource(DialbirdNavPolicy.navLabelRes(NavSection.VOD_LIBRARY, mods)),
                                badge = if (activeWatchlist.isNotEmpty()) "${activeWatchlist.size}" else null,
                                badgeColor = DialbirdGold,
                                modifier = Modifier.width(236.dp).assignEntryFocusIfFirst("simple_watchlist"),
                                onClick = { viewModel.selectSection(NavSection.VOD_LIBRARY) },
                            )
                        }
                    }
                    if (showIptv && favorites.isNotEmpty()) {
                        item(key = "simple_favorites") {
                            SimpleTvHomeCard(
                                title = stringResource(Res.string.nav_favorites),
                                subtitle = stringResource(Res.string.guide_favorites_count, favorites.size),
                                badge = "★",
                                badgeColor = DialbirdGold,
                                modifier = Modifier.width(236.dp).assignEntryFocusIfFirst("simple_favs"),
                                onClick = { viewModel.selectSection(NavSection.FAVORITES) },
                            )
                        }
                    }
                }
            }
            if (smartContinueItems.isNotEmpty()) {
                item(key = "simple_continue_watching") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(Res.string.vod_smart_continue_watching),
                            Modifier.padding(horizontal = 4.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(smartContinuePreview12, key = { "simple_ucw:${it.key}" }) { item ->
                                val episode = item.plexItem?.episodeCaption()
                                val (resolvedPosterUrl, resolvedCacheKey) = rememberUnifiedContinueArtwork(item, state.plex)
                                VodPosterCardBase(
                                    title = episode?.title ?: item.title,
                                    subtitle = episode?.subtitle ?: item.subtitle,
                                    rating = "",
                                    posterUrl = resolvedPosterUrl,
                                    imageLoader = if (item.source == ContinueWatchingSource.JELLYFIN) jfImageLoader ?: defaultImageLoader else defaultImageLoader,
                                    cacheKey = resolvedCacheKey,
                                    retryGeneration = 0,
                                    progressFraction = (item.completionPercent / 100f).coerceIn(0f, 1f),
                                    modifier = Modifier.width(148.dp).assignEntryFocusIfFirst("simple_ucw:${item.key}"),
                                    onClick = { viewModel.openUnifiedContinueWatchingItem(item) },
                                )
                            }
                        }
                    }
                }
            }
            if (activeWatchlist.isNotEmpty()) {
                item(key = "simple_watchlist_shelf") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(Res.string.vod_watchlist_title),
                            Modifier.padding(horizontal = 4.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(activeWatchlistPreview12, key = { "simple_wl:${it.itemKey}" }) { entry ->
                                VodPosterCardBase(
                                    title = entry.title,
                                    subtitle = entry.year.ifBlank { DialbirdStringMappers.localizedWatchlistKind(entry.itemKind) },
                                    rating = "",
                                    posterUrl = entry.posterUrl,
                                    imageLoader = if (entry.sourceId == "jellyfin") jfImageLoader ?: defaultImageLoader else defaultImageLoader,
                                    retryGeneration = 0,
                                    progressFraction = 0f,
                                    isInWatchlist = true,
                                    onToggleWatchlist = { viewModel.toggleVodWatchlist(entry) },
                                    modifier = Modifier.width(148.dp).assignEntryFocusIfFirst("simple_wl:${entry.itemKey}"),
                                    onClick = { viewModel.openWatchlistEntry(entry) },
                                )
                            }
                        }
                    }
                }
            }
            if (showIptv && live.isNotEmpty()) {
                item(key = "simple_live_channels") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(if (favorites.isEmpty()) Res.string.home_on_now else Res.string.home_on_now_favorites),
                            Modifier.padding(horizontal = 4.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(live.take(8), key = { "simple_ch:${it.channelId}" }) { channel ->
                                DialbirdDoubleRingCard(
                                    modifier = Modifier.width(220.dp).homeFocus("simple_ch:${channel.channelId}"),
                                    onClick = { viewModel.openChannelInSinglePlayer(channel) },
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(14.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ChannelBadgeOrLogo(channel, size = 48.dp)
                                        Text(
                                            channel.title,
                                            color = palette.textPrimary,
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return@LazyColumn
        }

        if (newHome != null) {
            reimaginedHomeItems(
                feed = newHome,
                state = state,
                store = viewModel,
                now = nowSecState,
                imageLoader = defaultImageLoader,
                jellyfinLoader = jfImageLoader,
                entryFocus = entryFocus,
                focusFor = { Modifier.homeFocus(it) },
                canShowVod = canShowVod,
                onEntryAttachedChanged = onEntryAttachedChanged,
            )
            if (!newHomeHasEntry && firstFocusableKey == null) {
                item("home_empty") {
                    DisposableEffect(Unit) {
                        onEntryAttachedChanged(true)
                        onDispose { onEntryAttachedChanged(false) }
                    }
                    DialbirdActionPill(
                        label = stringResource(
                            if (canShowVod) DialbirdNavPolicy.navLabelRes(NavSection.VOD_LIBRARY, mods)
                            else Res.string.common_open_settings,
                        ),
                        modifier = Modifier.focusRequester(entryFocus).homeFocus("home_empty"),
                        onClick = { viewModel.selectSection(if (canShowVod) NavSection.VOD_LIBRARY else NavSection.SETTINGS) },
                    )
                }
            }
        } else if (hasHero) {
            item(key = "home_featured") {
                val featuredPrograms = featuredChannel?.let { state.epgByChannelId[it.channelId].orEmpty() }.orEmpty()
                val featuredProgram by remember(featuredChannel?.channelId, featuredPrograms, nowSecState) {
                    derivedStateOf {
                        if (featuredChannel == null) null
                        else EpgSelectionPolicy.selectCurrentAndNext(featuredPrograms, nowSecState.value).first
                    }
                }
                val hasResume = plexResume != null || resume != null || localResume != null
                val heroBackdrop = remember(plexResume, state.plex.activeBaseUrl, resume, server, jfImageLoader) {
                    when {
                        plexResume != null && state.plex.activeBaseUrl.isNotBlank() -> {
                            val artPath = plexResume.art.ifBlank { plexResume.grandparentArt }.ifBlank { plexResume.thumb }
                            if (artPath.isNotBlank()) {
                                PlexClient.buildImageUrl(
                                    baseUrl = state.plex.activeBaseUrl,
                                    thumbOrArtPath = artPath,
                                    token = "",
                                    maxWidth = 960,
                                    maxHeight = 540,
                                )
                            } else ""
                        }
                        resume != null && jfImageLoader != null && resume.backdropImageTag.isNotBlank() -> {
                            JellyfinClient.buildItemImageUrl(
                                serverUrl = server,
                                itemId = resume.id,
                                imageType = "Backdrop",
                                tag = resume.backdropImageTag,
                                maxWidth = 720,
                            )
                        }
                        else -> ""
                    }
                }
                val heroImageLoader = if (plexResume != null) defaultImageLoader else jfImageLoader
                val episode = plexResume?.episodeCaption()
                CinemaHomeHero(
                    title = episode?.title ?: plexResume?.title ?: resume?.name ?: localResume?.title
                        ?: featuredProgram?.title?.ifBlank { featuredChannel?.title.orEmpty() }
                        ?: featuredChannel?.title.orEmpty(),
                    subtitle = when {
                        episode != null && episode.subtitle.isNotBlank() -> episode.subtitle
                        plexResume != null -> plexResume.grandparentTitle.ifBlank {
                            stringResource(Res.string.home_plex_continue_watching)
                        }
                        resume != null || localResume != null ->
                            resume?.seriesName?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.vod_continue_watching)
                        else -> featuredChannel?.title.orEmpty()
                    },
                    actionLabel = stringResource(
                        when {
                            !hasResume && featuredChannel != null -> Res.string.guide_watch_live
                            plexResume != null && !plexResume.hasResumePosition(state.watchedThresholdPercent) -> Res.string.common_play
                            else -> Res.string.common_resume
                        },
                    ),
                    backdropUrl = heroBackdrop,
                    channel = if (hasResume) null else featuredChannel,
                    imageLoader = heroImageLoader,
                    modifier = Modifier.assignEntryFocusIfFirst("hero"),
                    onClick = {
                        when {
                            plexResume != null -> viewModel.openPlexPlayback(plexResume)
                            resume != null -> viewModel.openJellyfinPlayback(resume)
                            localResume != null -> viewModel.openContinueWatchingItem(localResume)
                            featuredChannel != null -> viewModel.openChannelInSinglePlayer(featuredChannel)
                        }
                    },
                )
            }
        }

        // Plex Shelves (when Plex module enabled)
        if (showPlex) {
            if (!state.plex.isConfigured) {
                val plexSetupRequester = if ("home_plex_setup" == firstFocusableKey) entryFocus else requesters.rememberRequester("home_plex_setup")
                item(key = "home_plex_setup") {
                    Box(
                        modifier = Modifier.onFocusChanged {
                            if (it.hasFocus) {
                                lastFocusedKey = "home_plex_setup"
                                lastFocusedScrollIndex = listState.firstVisibleItemIndex
                            }
                        },
                    ) {
                        DialbirdInfoCard(
                            title = stringResource(Res.string.home_plex_setup_title),
                            body = stringResource(Res.string.home_plex_setup_subtitle),
                            actionLabel = stringResource(Res.string.home_plex_open_btn),
                            actionFocusRequester = plexSetupRequester,
                            onAction = {
                                viewModel.selectOnDemandSource("plex")
                                viewModel.selectSection(NavSection.VOD_LIBRARY)
                            },
                        )
                    }
                }
            }
            items(if (reimagined) plexShelves.filter { it.kind == PlexShelfKind.HISTORY } else plexShelves,
                key = { "home_${it.kind.key}" }) { shelf ->
                val headingRes = when (shelf.kind) {
                    PlexShelfKind.CONTINUE -> Res.string.home_plex_continue_watching
                    PlexShelfKind.HISTORY -> Res.string.home_plex_watch_history
                    PlexShelfKind.RECENT -> Res.string.home_plex_recently_added
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(headingRes),
                            Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        if (shelf.kind == PlexShelfKind.RECENT) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.home_plex_open_btn),
                                accentTint = DialbirdGold,
                                modifier = Modifier.homeFocus("plex_open"),
                                onClick = {
                                    viewModel.selectOnDemandSource("plex")
                                    viewModel.selectSection(NavSection.VOD_LIBRARY)
                                },
                            )
                        }
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(shelf.items, key = shelf::cardKey) { item ->
                            PlexPosterCard(
                                item = item,
                                plex = state.plex,
                                imageLoader = defaultImageLoader,
                                modifier = Modifier.width(136.dp).assignEntryFocusIfFirst(shelf.cardKey(item)),
                                seriesFirst = shelf.kind != PlexShelfKind.RECENT,
                                onClick = {
                                    if (shelf.kind == PlexShelfKind.CONTINUE) {
                                        viewModel.openPlexPlayback(item)
                                    } else {
                                        viewModel.selectOnDemandSource("plex")
                                        viewModel.selectSection(NavSection.VOD_LIBRARY)
                                        viewModel.openPlexItemDetail(item)
                                    }
                                },
                            )
                        }
                    }
                }
            }
            if (plexDownloads.isNotEmpty()) {
                item(key = "home_plex_downloads") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(Res.string.home_plex_downloads),
                            Modifier.padding(horizontal = 4.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(plexDownloads, key = { "plex_dl:${it.downloadId}" }) { dl ->
                                DialbirdDoubleRingCard(
                                    modifier = Modifier.width(168.dp).assignEntryFocusIfFirst("plex_dl:${dl.downloadId}"),
                                    onClick = { viewModel.playOfflineDownload(dl.downloadId) },
                                ) {
                                    Column(
                                        Modifier.fillMaxWidth().heightIn(min = 96.dp).padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
                                    ) {
                                        Text(
                                            dl.title,
                                            color = palette.textPrimary,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            stringResource(Res.string.vod_download_play_offline),
                                            color = DialbirdLiveGreen,
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // IPTV Live Shelves (strictly gated by enabledModules.iptvLive)
        if (showIptv && (!reimagined || available.isEmpty())) {
            item(key = "home_live_heading") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(if (favorites.isEmpty()) Res.string.home_on_now else Res.string.home_on_now_favorites),
                        Modifier.weight(1f).semantics { heading() },
                        color = palette.textPrimary,
                        style = MaterialTheme.typography.titleLarge,
                    )
                    DialbirdActionPill(
                        label = stringResource(if (hasEnabledSource || live.isNotEmpty()) Res.string.nav_tv_guide else Res.string.guide_add_source),
                        modifier = Modifier.assignEntryFocusIfFirst("guide"),
                        onClick = { viewModel.selectSection(if (hasEnabledSource || live.isNotEmpty()) NavSection.TV_GUIDE else NavSection.SETTINGS) },
                    )
                    if (live.isNotEmpty()) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.nav_all_channels),
                            modifier = Modifier.homeFocus("channels"),
                            onClick = { viewModel.selectSection(NavSection.ALL_CHANNELS) },
                        )
                    }
                }
            }
            if (live.isNotEmpty()) {
                item(key = "home_live_shelf") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(live, key = { it.channelId }) { channel ->
                            val channelPrograms = state.epgByChannelId[channel.channelId].orEmpty()
                            val program by remember(channel.channelId, channelPrograms, nowSecState) {
                                derivedStateOf {
                                    EpgSelectionPolicy.selectCurrentAndNext(channelPrograms, nowSecState.value).first
                                }
                            }
                            DialbirdDoubleRingCard(
                                modifier = Modifier.width(192.dp).homeFocus("live:${channel.channelId}"),
                                onClick = { viewModel.openChannelInSinglePlayer(channel) },
                            ) {
                                Column {
                                    Box(
                                        Modifier.fillMaxWidth().aspectRatio(16f / 7).background(
                                            Brush.linearGradient(listOf(palette.cardFocused, palette.drawer)),
                                        ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        ChannelBadgeOrLogo(channel, size = 47.dp)
                                    }
                                    Column(
                                        Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        Text(
                                            program?.title?.ifBlank { channel.title } ?: channel.title,
                                            color = palette.textPrimary,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            if (program != null) channel.title else stringResource(Res.string.bucket_live_tv),
                                            color = palette.textMuted,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                item(key = "home_live_empty") {
                    if (!state.isSyncing && hasEnabledSource && failingSources.isNotEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(DialbirdRose.copy(alpha = 0.10f))
                                .border(1.dp, DialbirdRose.copy(alpha = 0.38f), RoundedCornerShape(10.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = failingSources.joinToString("\n") { "${it.name}: ${it.lastSyncError}" },
                                color = DialbirdRose,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_open_settings),
                                accentTint = DialbirdGold,
                                onClick = { viewModel.selectSection(NavSection.SETTINGS) },
                            )
                        }
                    } else {
                        Text(
                            stringResource(when {
                                state.isSyncing -> Res.string.guide_loading_channels_title
                                !hasEnabledSource -> Res.string.common_no_sources_configured
                                else -> Res.string.guide_no_group_channels_title
                            }),
                            Modifier.padding(horizontal = 4.dp),
                            color = palette.textMuted,
                        )
                    }
                }
            }
        }

        // Sports Hub Shelf (gated by effectiveSports)
        if (showSports && topGames.isNotEmpty()) {
            item(key = "home_sports_shelf") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(Res.string.home_sports_heading),
                            Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.nav_sports),
                            modifier = Modifier.assignEntryFocusIfFirst("sports_nav"),
                            onClick = { viewModel.selectSection(NavSection.SPORTS) },
                        )
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(topGames, key = { "sport:${it.gameId}" }) { game ->
                            DialbirdDoubleRingCard(
                                modifier = Modifier.width(204.dp).homeFocus("sport:${game.gameId}"),
                                onClick = { viewModel.selectSection(NavSection.SPORTS) },
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        game.shortTitle.ifBlank { game.title },
                                        color = palette.textPrimary,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val localizedGameStatus = DialbirdStringMappers.localizedEspnStatusDetail(game.statusDetail)
                                        .ifBlank { DialbirdStringMappers.localizedLeagueLabel(game.league, game.league) }
                                    Text(
                                        localizedGameStatus,
                                        color = palette.textMuted,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Recordings Shelf (gated by effectiveDvr)
        if (!reimagined && showDvr && topRecordings.isNotEmpty()) {
            item(key = "home_recordings_shelf") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(Res.string.home_recordings_heading),
                            Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.nav_recordings),
                            modifier = Modifier.assignEntryFocusIfFirst("rec_nav"),
                            onClick = { viewModel.selectSection(NavSection.RECORDINGS) },
                        )
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(topRecordings, key = { "rec:${it.id}" }) { rec ->
                            DialbirdDoubleRingCard(
                                modifier = Modifier.width(188.dp).homeFocus("rec:${rec.id}"),
                                onClick = { viewModel.openRecording(rec.id) },
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        rec.title,
                                        color = palette.textPrimary,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val recStatus = stringResource(DialbirdStringMappers.recordingStatusLabelRes(rec))
                                    Text(
                                        listOf(recStatus, rec.channelTitle).filter(String::isNotBlank).joinToString(" · "),
                                        color = palette.textMuted,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Smart Continue Watching Shelf (unified across IPTV VOD, Plex, Jellyfin, DVR, Offline)
        if (!reimagined && smartContinueItems.isNotEmpty()) {
            item(key = "home_smart_continue_watching") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(Res.string.vod_smart_continue_watching),
                        Modifier.padding(horizontal = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.textPrimary,
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(smartContinuePreview15, key = { "ucw:${it.key}" }) { item ->
                            val episode = item.plexItem?.episodeCaption()
                            val (resolvedPosterUrl, resolvedCacheKey) = rememberUnifiedContinueArtwork(item, state.plex)
                            VodPosterCardBase(
                                title = episode?.title ?: item.title,
                                subtitle = episode?.subtitle ?: item.subtitle,
                                rating = "",
                                posterUrl = resolvedPosterUrl,
                                imageLoader = if (item.source == ContinueWatchingSource.JELLYFIN) jfImageLoader ?: defaultImageLoader else defaultImageLoader,
                                cacheKey = resolvedCacheKey,
                                retryGeneration = 0,
                                progressFraction = (item.completionPercent / 100f).coerceIn(0f, 1f),
                                modifier = Modifier.width(124.dp).assignEntryFocusIfFirst("ucw:${item.key}"),
                                onClick = { viewModel.openUnifiedContinueWatchingItem(item) },
                            )
                        }
                    }
                }
            }
        } else if (!reimagined && (jellyfinItems.isNotEmpty() || otherProgress.isNotEmpty())) {
            item(key = "home_continue_watching") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(Res.string.vod_continue_watching),
                        Modifier.padding(horizontal = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.textPrimary,
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(jellyfinItems, key = { "jellyfin:${it.id}" }) { item ->
                            val itemKind = if (item.type.equals("Series", true) || item.type.equals("Episode", true)) "jellyfin_series" else "jellyfin_movie"
                            val inWatchlist = remember(item.id, itemKind, state.vodWatchlist) {
                                viewModel.isInVodWatchlist(item.id, itemKind, "jellyfin")
                            }
                            JellyfinPosterCard(
                                item = item,
                                serverUrl = server,
                                cacheAccountKey = "${server.hashCode()}:${state.jellyfin.username.hashCode()}",
                                imageLoader = jfImageLoader,
                                retryGeneration = 0,
                                isInWatchlist = inWatchlist,
                                onToggleWatchlist = {
                                    val posterUrl = com.dialbird.app.ui.vod.jellyfinWatchlistPosterUrl(server, item)
                                    viewModel.toggleVodWatchlist(
                                        itemId = item.id,
                                        itemKind = itemKind,
                                        sourceId = "jellyfin",
                                        title = item.seriesName.ifBlank { item.name },
                                        posterUrl = posterUrl,
                                        year = item.productionYear?.toString().orEmpty(),
                                    )
                                },
                                modifier = Modifier.width(116.dp).assignEntryFocusIfFirst("jellyfin:${item.id}"),
                                onClick = { viewModel.openJellyfinPlayback(item) },
                            )
                        }
                        items(otherProgress, key = { "progress:${it.itemKey}" }) { item ->
                            DialbirdDoubleRingCard(
                                modifier = Modifier.width(160.dp).assignEntryFocusIfFirst("progress:${item.itemKey}"),
                                onClick = { viewModel.openContinueWatchingItem(item) },
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().heightIn(min = 105.dp).padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
                                ) {
                                    Text(
                                        item.title,
                                        color = palette.textPrimary,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.durationMs > 0L) {
                                        val progress = (item.positionMs.toFloat() / item.durationMs).coerceIn(0f, 1f)
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .height(4.dp)
                                                    .clip(CircleShape)
                                                    .background(CinemaGlassDarkPalette.overlayCard)
                                                    .semantics { progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f) },
                                            ) {
                                                Box(Modifier.fillMaxWidth(progress).height(4.dp).background(CinemaGlassDarkPalette.accent))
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

        // Synced VOD Watchlist Shelf
        if (activeWatchlist.isNotEmpty()) {
            item(key = "home_vod_watchlist") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(Res.string.vod_watchlist_title),
                            Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        if (canShowVod) {
                            DialbirdActionPill(
                                label = stringResource(DialbirdNavPolicy.navLabelRes(NavSection.VOD_LIBRARY, mods)),
                                accentTint = DialbirdGold,
                                onClick = { viewModel.selectSection(NavSection.VOD_LIBRARY) },
                            )
                        }
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(activeWatchlistPreview15, key = { "wl:${it.itemKey}" }) { entry ->
                            VodPosterCardBase(
                                title = entry.title,
                                subtitle = entry.year.ifBlank { DialbirdStringMappers.localizedWatchlistKind(entry.itemKind) },
                                rating = "",
                                posterUrl = entry.posterUrl,
                                imageLoader = if (entry.sourceId == "jellyfin") jfImageLoader ?: defaultImageLoader else defaultImageLoader,
                                retryGeneration = 0,
                                progressFraction = 0f,
                                isInWatchlist = true,
                                onToggleWatchlist = { viewModel.toggleVodWatchlist(entry) },
                                modifier = Modifier.width(124.dp).assignEntryFocusIfFirst("wl:${entry.itemKey}"),
                                onClick = { viewModel.openWatchlistEntry(entry) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CinemaHomeHero(
    title: String,
    subtitle: String,
    actionLabel: String,
    backdropUrl: String,
    channel: ChannelEntity?,
    imageLoader: ImageLoader?,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalDialbirdColors.current
    DialbirdDoubleRingCard(modifier.fillMaxWidth(), onClick = onClick) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 132.dp).clip(RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (backdropUrl.isNotBlank() && imageLoader != null) {
                AsyncImage(
                    model = backdropUrl,
                    contentDescription = null,
                    imageLoader = imageLoader,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
                Box(Modifier.matchParentSize().background(Color(0xC9081322)))
            } else {
                Box(Modifier.matchParentSize().background(Brush.linearGradient(listOf(palette.card, palette.cardFocused))))
            }
            val textColor = if (backdropUrl.isBlank()) palette.textPrimary else Color(0xFFF2F6FB)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (subtitle.isNotBlank() && subtitle != title) {
                        Text(subtitle, color = textColor, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    }
                    Text(
                        title,
                        color = textColor,
                        style = MaterialTheme.typography.headlineMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        actionLabel,
                        Modifier.clip(CircleShape).background(palette.accent).padding(horizontal = 12.dp, vertical = 4.dp),
                        color = palette.onAccent,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (channel != null) ChannelBadgeOrLogo(channel, size = 65.dp)
            }
        }
    }
}

@Composable
private fun SimpleTvHomeCard(
    title: String,
    subtitle: String,
    badge: String?,
    badgeColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalDialbirdColors.current
    DialbirdDoubleRingCard(modifier = modifier, onClick = onClick) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(min = 122.dp).padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            if (!badge.isNullOrBlank()) {
                DialbirdMetadataTag(badge, badgeColor)
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    color = palette.textPrimary,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    color = palette.textMuted,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
