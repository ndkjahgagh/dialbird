package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.LiveHandoffBookmark
import com.dialbird.app.data.config.ParentalGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalTopNavigation
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.vod.PlexPosterCard
import com.dialbird.app.ui.vod.PlexShelfKind
import com.dialbird.app.ui.vod.VodPosterCardBase
import com.dialbird.app.ui.vod.rememberUnifiedContinueArtwork
import com.dialbird.app.ui.vod.rememberWatchlistPoster
import com.dialbird.app.ui.vod.episodeCaption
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
        visibleChannel: (String) -> ChannelEntity? = { id -> state.visibleChannels.firstOrNull { it.channelId == id } },
        canPromote: (PlaybackProgressEntity) -> Boolean,
    ): List<PlaybackProgressEntity> {
        val effRules = state.effectiveParentRules
        val vodParentalLocked = effRules.restricted && effRules.lockReplays
        if (vodParentalLocked || state.continueWatching.isEmpty()) return emptyList()
        val restrictedOrScoped = effRules.restricted ||
            state.activeProfile.isKidsProfile ||
            !state.activeProfile.allowedGroupsJson.isNullOrBlank()
        return state.continueWatching.asSequence()
            .filter { item ->
                if (item.itemType.equals("live", ignoreCase = true) || item.positionMs <= 0L) return@filter false
                if (item.profileId.isNotBlank() && item.profileId != state.activeProfile.id) return@filter false
                val typeLower = item.itemType.lowercase()
                val moduleAllowed = when {
                    "plex" in typeLower -> showPlex && !state.plex.homeSessionLocked
                    "jellyfin" in typeLower -> showJellyfin
                    typeLower == "recording" || typeLower == "dvr" -> state.enabledModules.effectiveDvr
                    typeLower == "offline_vod" -> when (state.vodDownloads.firstOrNull { it.downloadId == item.itemId }?.sourceId?.lowercase()) {
                        "plex" -> showPlex && !state.plex.homeSessionLocked
                        "jellyfin" -> showJellyfin
                        null -> false
                        else -> canPromote(item)
                    }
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
                    val ch = visibleChannel(chId)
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
    val visiblePositions = remember(viewModel, showIptv, SnapshotKey(state.visibleChannels)) {
        if (!showIptv) emptyMap() else viewModel.visiblePositions(state.visibleChannels)
    }
    val hideUnhealthy = !state.showUnhealthyFeeds && state.unhealthyChannelIds.isNotEmpty()
    val availableCount = remember(showIptv, SnapshotKey(state.visibleChannels), SnapshotKey(visiblePositions), SnapshotKey(state.unhealthyChannelIds), hideUnhealthy) {
        if (!showIptv) {
            0
        } else if (!hideUnhealthy) {
            state.visibleChannels.size
        } else {
            (state.visibleChannels.size - state.unhealthyChannelIds.count { it in visiblePositions }).coerceAtLeast(0)
        }
    }
    val availablePreview12 = remember(showIptv, SnapshotKey(state.visibleChannels), SnapshotKey(state.unhealthyChannelIds), hideUnhealthy) {
        if (!showIptv) {
            emptyList()
        } else if (!hideUnhealthy) {
            state.visibleChannels.take(12)
        } else {
            buildList(12) {
                for (ch in state.visibleChannels) {
                    if (ch.channelId !in state.unhealthyChannelIds) {
                        add(ch)
                        if (size >= 12) break
                    }
                }
            }
        }
    }
    val hasAvailableLive = availablePreview12.isNotEmpty()
    // AND-PERF-3: Resolve up to 12 favorites in O(|favorites|) via visiblePositions preserving favoriteChannelIds order.
    val (favorites, eligibleFavoriteCount) = remember(
        showIptv, SnapshotKey(state.visibleChannels), SnapshotKey(visiblePositions), state.favoriteOrderIds, SnapshotKey(state.favoriteChannelIds), SnapshotKey(state.unhealthyChannelIds), hideUnhealthy,
    ) {
        var count = 0
        val preview = buildList(12) {
            if (showIptv) for (id in com.dialbird.app.ui.guide.guideFavoriteOrder(state.favoriteOrderIds, state.favoriteChannelIds)) {
                if (hideUnhealthy && id in state.unhealthyChannelIds) continue
                val idx = visiblePositions[id] ?: continue
                val ch = state.visibleChannels.getOrNull(idx) ?: continue
                count++
                if (size < 12) add(ch)
            }
        }
        preview to count
    }
    val live = favorites.ifEmpty { availablePreview12 }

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
            visibleChannel = { viewModel.visibleChannel(it, state) },
            canPromote = viewModel.playback::canPromoteHomeResume,
        )
    }
    val localResume = if (plexResume == null && resume == null) {
        otherProgress.firstOrNull(viewModel.playback::canPromoteHomeResume)
    } else null
    val featuredChannel = if (showIptv && plexResume == null && resume == null && localResume == null) {
        favorites.firstOrNull()
    } else null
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
        if (reimagined && state.isTvDevice && (lastFocusedKey == "hero" || lastFocusedKey == "hero_secondary")) {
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
            viewModel.catalog.consumePendingContentFocusRestore()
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
        ).distinctBy { it.itemKey }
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
            }.distinctBy { it.source to it.key }
        }
    }
    val failingSources = remember(state.sources) {
        state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
    }
    val topGames = remember(state.games) { state.games.take(10) }
    val plexHistory = remember(plexShelves) { plexShelves.filter { it.kind == PlexShelfKind.HISTORY } }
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
    val displayedWatchlist = if (reimagined) activeWatchlistPreview15 else activeWatchlistPreview12
    val watchlistPrefix = if (reimagined) "wl:" else "simple_wl:"
    var removing by remember(owner, reimagined) { mutableStateOf<Pair<String, Int>?>(null) }
    fun removeWatchlistEntry(entry: VodWatchlistItem) {
        if (state.isTvDevice && lastFocusedKey == watchlistPrefix + entry.itemKey) {
            removing = entry.itemKey to displayedWatchlist.indexOfFirst { it.itemKey == entry.itemKey }
        }
        viewModel.toggleVodWatchlist(entry)
    }
    LaunchedEffect(removing, displayedWatchlist, lastFocusedKey) {
        val pending = removing ?: return@LaunchedEffect
        if (lastFocusedKey != watchlistPrefix + pending.first) {
            removing = null
            return@LaunchedEffect
        }
        if (displayedWatchlist.any { it.itemKey == pending.first }) return@LaunchedEffect
        val neighbor = displayedWatchlist.getOrNull(pending.second.coerceAtMost(displayedWatchlist.lastIndex))
        withFrameNanos { }
        val target = neighbor?.let { requesters.rememberRequester(watchlistPrefix + it.itemKey) }
        if (target?.requestFocusSafely() != true) entryFocus.requestFocusSafely()
        removing = null
    }
    val featuredLive = if (reimagined) remember(
        showIptv, favorites, availablePreview12, visiblePositions, state.visibleChannels,
        state.unhealthyChannelIds, hideUnhealthy, state.lastChannelId,
    ) {
        if (!showIptv) {
            null
        } else {
            favorites.firstOrNull()
                ?: state.lastChannelId
                    ?.takeIf { !hideUnhealthy || it !in state.unhealthyChannelIds }
                    ?.let { visiblePositions[it]?.let(state.visibleChannels::getOrNull) }
                ?: availablePreview12.firstOrNull()
        }
    } else null
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val homeScope = rememberCoroutineScope()
    // Invalidate cards immediately on an account, source or policy change. Snapshot reads
    // run off the UI thread and never start a network request or create an IPTV repository.
    val episodeOwner = episodeScope(state)
    var newEpisodes by remember(viewModel, episodeOwner) { mutableStateOf(emptyList<HomeEpisode>()) }
    LaunchedEffect(viewModel, episodeOwner) {
        if (!canShowVod || state.isProfileSelectionRequired || state.singlePlayer.isSinglePlayerOpen) return@LaunchedEffect
        val cards = withContext(Dispatchers.IO) {
            val cached = if (mods.iptvVod && state.iptvVodEnabled) viewModel.vod.repo?.cachedSeriesForHome() else null
            NewEpisodeDiscovery.scan(state, viewModel.prefs, cached.orEmpty()) {
                episodeScope(viewModel.uiState.value) == episodeOwner
            }
        }
        if (episodeScope(viewModel.uiState.value) == episodeOwner) newEpisodes = cards
    }
    fun LazyListScope.newEpisodeShelf() {
        if (newEpisodes.isEmpty()) return
        item(key = "new_since_watched", contentType = "home_poster_shelf") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(Res.string.home_new_since_watched),
                    Modifier.padding(horizontal = 4.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.textPrimary,
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(newEpisodes, key = { it.key }) { episode ->
                        SimpleTvHomeCard(
                            title = episode.title,
                            subtitle = LocaleFormatters.isolateLtr("S${episode.season}E${episode.number}", isRtl),
                            badge = episode.source,
                            badgeColor = DialbirdGold,
                            modifier = Modifier.width(236.dp).homeFocus("new_episode:${episode.key}"),
                            onClick = {
                                if (episodeScope(viewModel.uiState.value) == episodeOwner) episode.play(viewModel)
                            },
                        )
                    }
                }
            }
        }
    }
    // G02: Keep unified Work Copy Chooser groups fresh automatically on Home, including owner and content changes.
    LaunchedEffect(
        state.activeProfile.id,
        state.isProfileSelectionRequired,
        state.effectiveParentRules,
        state.enabledModules,
        state.localMedia.editions,
        state.plex.hubs,
        state.plex.sessionRevision,
        state.plex.accountScope,
        state.plex.activeHomeUserUuid,
        state.plex.homeSessionLocked,
        state.jellyfin.resumeItems,
        state.jellyfin.sessionRevision,
        state.jellyfin.serverId,
        state.jellyfin.serverUrl,
        state.jellyfin.userId,
        state.vodDownloads,
    ) {
        viewModel.refreshUnifiedWorkCopyGroups()
    }
    var activeCopyChooserGroupKey by remember(owner) { mutableStateOf<String?>(null) }
    var isCopyChooserBusy by remember(owner) { mutableStateOf(false) }
    val copyChooserActionError = stringResource(
        Res.string.common_error_prefix,
        stringResource(Res.string.work_copies_choose_btn),
    )
    val activeCopyChooserGroup = remember(activeCopyChooserGroupKey, state.unifiedWorkCopyGroups) {
        activeCopyChooserGroupKey?.let { key ->
            state.unifiedWorkCopyGroups.firstOrNull { it.workGroupKey == key }
        }
    }
    val newHome = if (reimagined) remember(
        owner, plexShelves, jellyfinItems, smartContinuePreview15, otherProgress, localResume,
        featuredLive, availablePreview12, favorites, state.watchedThresholdPercent, state.unifiedWorkCopyGroups, viewModel, isRtl,
    ) {
        buildHomeFeed(
            viewModel, plexShelves, jellyfinItems, smartContinuePreview15, otherProgress,
            localResume, featuredLive, availablePreview12, favorites, state.watchedThresholdPercent, isRtl,
            workCopyGroups = state.unifiedWorkCopyGroups,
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
        showPlex,
        state.plex.isConfigured,
        plexShelves,
        plexDownloads,
        showSports,
        state.games,
    ) {
        if (state.simpleTvMode) {
            when {
                showIptv -> "simple_live"
                canShowVod -> "simple_watchlist"
                smartContinueItems.isNotEmpty() -> smartContinueItems.first().let { "simple_ucw:${it.source}:${it.key}" }
                activeWatchlist.isNotEmpty() -> "simple_wl:${activeWatchlist.first().itemKey}"
                else -> null
            }
        } else {
            when {
                newHomeHasEntry -> null // The redesigned hero or first row owns the entry requester.
                showPlex && !state.plex.isConfigured -> "home_plex_setup"
                plexHistory.isNotEmpty() -> plexHistory.first().let { it.cardKey(it.items.first()) }
                showPlex && plexDownloads.isNotEmpty() -> "plex_dl:${plexDownloads.first().downloadId}"
                showIptv -> "guide"
                showSports && state.games.isNotEmpty() -> "sports_nav"
                activeWatchlist.isNotEmpty() -> "wl:${activeWatchlist.first().itemKey}"
                else -> null
            }
        }
    }
    val attachedEntryTokens = remember { HashSet<Any>() }
    val setEntryAttached: (Any, Boolean) -> Unit = remember(onEntryAttachedChanged) {
        { token, attached ->
            if (attached) {
                if (attachedEntryTokens.add(token) && attachedEntryTokens.size == 1) {
                    onEntryAttachedChanged(true)
                }
            } else {
                if (attachedEntryTokens.remove(token) && attachedEntryTokens.isEmpty()) {
                    onEntryAttachedChanged(false)
                }
            }
        }
    }
    @Composable
    fun Modifier.assignEntryFocusIfFirst(key: String): Modifier {
        val isEntry = key == firstFocusableKey
        if (isEntry) {
            DisposableEffect(key, entryFocus, setEntryAttached) {
                setEntryAttached(key, true)
                onDispose { setEntryAttached(key, false) }
            }
        }
        return then(if (isEntry) Modifier.focusRequester(entryFocus) else Modifier)
            .homeFocus(key)
    }

    val handoffState = remember(
        viewModel, showIptv, state.activeProfile, state.effectiveParentRules, state.isProfileSelectionRequired,
    ) {
        // A new profile or eligibility snapshot must never show the previous bookmark while loading.
        mutableStateOf<LiveHandoffBookmark?>(null)
    }
    var liveHandoff by handoffState
    LaunchedEffect(
        handoffState,
        state.catalogRevision,
        state.sources,
        state.channelPrefs,
        state.epgSummaryEpochSec,
        state.epgByChannelId,
        state.isHostForeground,
        state.singlePlayer.isSinglePlayerOpen,
    ) {
        if (showIptv && !state.isProfileSelectionRequired && state.isHostForeground && !state.singlePlayer.isSinglePlayerOpen) {
            liveHandoff = withContext(Dispatchers.IO) { viewModel.playback.loadFreshLiveHandoff() }
        }
    }
    var restoreAfterDismiss by remember(owner) { mutableStateOf(false) }
    val navigation = LocalTopNavigation.current
    LaunchedEffect(restoreAfterDismiss) {
        if (!restoreAfterDismiss) return@LaunchedEffect
        withFrameNanos { }
        if (!entryFocus.requestFocusSafely()) {
            if (listState.layoutInfo.totalItemsCount > 0) listState.scrollToItem(0)
            withFrameNanos { }
            if (!entryFocus.requestFocusSafely()) navigation?.requestFocusSafely()
        }
        restoreAfterDismiss = false
    }
    var liveHandoffAttached by remember { mutableStateOf(false) }
    val resumeHandoffFocus = if (liveHandoff != null && liveHandoffAttached) {
        requesters.rememberRequester("resume_live_handoff")
    } else {
        null
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        liveHandoff?.let { bookmark ->
            item("resume_live_handoff", contentType = "home_handoff") {
                DisposableEffect(bookmark) {
                    liveHandoffAttached = true
                    onDispose { liveHandoffAttached = false }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_resume) + " · " + bookmark.programTitle,
                        modifier = Modifier.weight(1f, fill = false).homeFocus("resume_live_handoff"),
                        onClick = {
                            viewModel.playback.resumeLiveHandoff()
                            liveHandoff = null
                        },
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_dismiss),
                        modifier = Modifier.homeFocus("dismiss_live_handoff"),
                        onClick = {
                            viewModel.playback.dismissLiveHandoff()
                            restoreAfterDismiss = state.isTvDevice
                            liveHandoff = null
                        },
                    )
                }
            }
        }
        if (state.simpleTvMode) {
            item(key = "simple_tv_quick_actions", contentType = "simple_quick_actions") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (showIptv) {
                        val quickChannel = featuredChannel ?: live.firstOrNull()
                        item(key = "simple_live_tv", contentType = "simple_quick_card") {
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
                        item(key = "simple_guide", contentType = "simple_quick_card") {
                            SimpleTvHomeCard(
                                title = stringResource(Res.string.nav_tv_guide),
                                subtitle = stringResource(Res.string.common_browse_tv_guide),
                                badge = "$availableCount",
                                badgeColor = DialbirdAccentText,
                                modifier = Modifier.width(236.dp).assignEntryFocusIfFirst("simple_guide"),
                                onClick = { viewModel.selectSection(NavSection.TV_GUIDE) },
                            )
                        }
                    }
                    if (canShowVod) {
                        item(key = "simple_watchlist", contentType = "simple_quick_card") {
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
                        item(key = "simple_favorites", contentType = "simple_quick_card") {
                            SimpleTvHomeCard(
                                title = stringResource(Res.string.nav_favorites),
                                subtitle = stringResource(Res.string.guide_favorites_count, eligibleFavoriteCount),
                                badge = "★\uFE0E",
                                badgeColor = DialbirdGold,
                                modifier = Modifier.width(236.dp).assignEntryFocusIfFirst("simple_favs"),
                                onClick = { viewModel.selectSection(NavSection.FAVORITES) },
                            )
                        }
                    }
                }
            }
            if (smartContinueItems.isNotEmpty()) {
                item(key = "simple_continue_watching", contentType = "home_poster_shelf") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(Res.string.vod_continue_watching),
                            Modifier.padding(horizontal = 4.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = palette.textPrimary,
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(smartContinuePreview12, key = { "simple_ucw:${it.source}:${it.key}" }, contentType = { "vod_poster" }) { item ->
                                val episode = item.plexItem?.episodeCaption(isRtl = isRtl)
                                val wide = episode != null || item.jellyfinItem?.type.equals("Episode", true)
                                val (resolvedPosterUrl, resolvedCacheKey) = rememberUnifiedContinueArtwork(item, state)
                                val copyGroup = remember(state.unifiedWorkCopyGroups, item) {
                                    findMatchingWorkCopyGroup(
                                        groups = state.unifiedWorkCopyGroups,
                                        unifiedKey = item.key,
                                        plexRatingKey = item.plexItem?.ratingKey,
                                        jellyfinItemId = item.jellyfinItem?.id,
                                        recordingId = item.recording?.id,
                                    )
                                }
                                val multiCopyGroup = copyGroup?.takeIf { it.hasMultipleCopies }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    VodPosterCardBase(
                                        title = episode?.title ?: item.title,
                                        subtitle = episode?.subtitle ?: item.subtitle,
                                        rating = multiCopyGroup?.let {
                                            stringResource(Res.string.work_copies_badge_count, it.copies.size)
                                        }.orEmpty(),
                                        posterUrl = resolvedPosterUrl,
                                        imageLoader = if (item.source == ContinueWatchingSource.JELLYFIN) jfImageLoader else defaultImageLoader,
                                        isJellyfinArtwork = item.source == ContinueWatchingSource.JELLYFIN,
                                        landscape = wide,
                                        cacheKey = resolvedCacheKey,
                                        retryGeneration = 0,
                                        progressFraction = (item.completionPercent / 100f).coerceIn(0f, 1f),
                                        modifier = Modifier.width(if (wide) 224.dp else 148.dp)
                                            .assignEntryFocusIfFirst("simple_ucw:${item.source}:${item.key}"),
                                        onClick = { viewModel.openUnifiedContinueWatchingItem(item) },
                                    )
                                    HomeWorkCopyAction(
                                        group = copyGroup,
                                        allGroups = state.unifiedWorkCopyGroups,
                                        modifier = Modifier.widthIn(max = if (wide) 224.dp else 148.dp),
                                    ) { activeCopyChooserGroupKey = it.workGroupKey }
                                }
                            }
                        }
                    }
                }
            }
            newEpisodeShelf()
            if (activeWatchlist.isNotEmpty()) {
                item(key = "simple_watchlist_shelf", contentType = "home_poster_shelf") {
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
                            items(activeWatchlistPreview12, key = { "simple_wl:${it.itemKey}" }, contentType = { "vod_poster" }) { entry ->
                                VodPosterCardBase(
                                    title = entry.title,
                                    subtitle = entry.year.ifBlank { DialbirdStringMappers.localizedWatchlistKind(entry.itemKind) },
                                    rating = "",
                                    posterUrl = rememberWatchlistPoster(entry, state),
                                    imageLoader = if (entry.sourceId == "jellyfin") jfImageLoader else defaultImageLoader,
                                    isJellyfinArtwork = entry.sourceId == "jellyfin",
                                    retryGeneration = 0,
                                    progressFraction = 0f,
                                    isInWatchlist = true,
                                    onToggleWatchlist = { removeWatchlistEntry(entry) },
                                    modifier = Modifier.width(148.dp).assignEntryFocusIfFirst("simple_wl:${entry.itemKey}"),
                                    onClick = { viewModel.openWatchlistEntry(entry) },
                                )
                            }
                        }
                    }
                }
            }
            if (showIptv && live.isNotEmpty()) {
                item(key = "simple_live_channels", contentType = "home_channel_shelf") {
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
                            items(live.take(8), key = { "simple_ch:${it.channelId}" }, contentType = { "simple_channel_card" }) { channel ->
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
                onEntryAttachedChanged = setEntryAttached,
                resumeHandoffFocus = resumeHandoffFocus,
                topRecordings = topRecordings,
                onOpenCopyChooser = { group -> activeCopyChooserGroupKey = group.workGroupKey },
            )
            if (!newHomeHasEntry && firstFocusableKey == null) {
                item("home_empty", contentType = "home_empty") {
                    DisposableEffect(setEntryAttached) {
                        setEntryAttached("home_empty", true)
                        onDispose { setEntryAttached("home_empty", false) }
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
        }

        newEpisodeShelf()
        // Plex Shelves (when Plex module enabled)
        if (showPlex) {
            if (!state.plex.isConfigured) {
                val isPlexSetupEntry = "home_plex_setup" == firstFocusableKey
                val plexSetupRequester = if (isPlexSetupEntry) entryFocus else requesters.rememberRequester("home_plex_setup")
                item(key = "home_plex_setup", contentType = "home_info_card") {
                    if (isPlexSetupEntry) {
                        DisposableEffect(entryFocus, setEntryAttached) {
                            setEntryAttached("home_plex_setup", true)
                            onDispose { setEntryAttached("home_plex_setup", false) }
                        }
                    }
                    Box(
                        modifier = Modifier.then(
                            if (isPlexSetupEntry) Modifier.focusRequester(requesters.rememberRequester("home_plex_setup")) else Modifier,
                        ).onFocusChanged {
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
            items(
                plexHistory,
                key = { "home_${it.kind.key}" },
                contentType = { "home_poster_shelf" },
            ) { shelf ->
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
                        items(shelf.items, key = shelf::cardKey, contentType = { "plex_poster" }) { item ->
                            PlexPosterCard(
                                item = item,
                                plex = state.plex,
                                imageLoader = defaultImageLoader,
                                modifier = Modifier.width(124.dp).assignEntryFocusIfFirst(shelf.cardKey(item)),
                                seriesFirst = shelf.kind != PlexShelfKind.RECENT,
                                hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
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
                item(key = "home_plex_downloads", contentType = "home_downloads_shelf") {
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
                            items(plexDownloads, key = { "plex_dl:${it.downloadId}" }, contentType = { "plex_download" }) { dl ->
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
        if (showIptv && !hasAvailableLive) {
            item(key = "home_live_heading", contentType = "home_heading") {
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
                        label = stringResource(if (hasEnabledSource) Res.string.nav_tv_guide else Res.string.guide_add_source),
                        modifier = Modifier.assignEntryFocusIfFirst("guide"),
                        onClick = { if (hasEnabledSource) viewModel.selectSection(NavSection.TV_GUIDE) else viewModel.settings.openSourcesInSettings() },
                    )
                }
            }
            item(key = "home_live_empty", contentType = "home_empty") {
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

        // Sports Hub Shelf (gated by effectiveSports)
        if (showSports && topGames.isNotEmpty()) {
            item(key = "home_sports_shelf", contentType = "home_sports_shelf") {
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
                        items(topGames, key = { "sport:${it.gameId}" }, contentType = { "sport_card" }) { game ->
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

        // Synced VOD Watchlist Shelf
        if (activeWatchlist.isNotEmpty()) {
            item(key = "home_vod_watchlist", contentType = "home_poster_shelf") {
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
                        items(activeWatchlistPreview15, key = { "wl:${it.itemKey}" }, contentType = { "vod_poster" }) { entry ->
                            VodPosterCardBase(
                                title = entry.title,
                                subtitle = entry.year.ifBlank { DialbirdStringMappers.localizedWatchlistKind(entry.itemKind) },
                                rating = "",
                                posterUrl = rememberWatchlistPoster(entry, state),
                                imageLoader = if (entry.sourceId == "jellyfin") jfImageLoader else defaultImageLoader,
                                isJellyfinArtwork = entry.sourceId == "jellyfin",
                                retryGeneration = 0,
                                progressFraction = 0f,
                                isInWatchlist = true,
                                onToggleWatchlist = { removeWatchlistEntry(entry) },
                                modifier = Modifier.width(124.dp).assignEntryFocusIfFirst("wl:${entry.itemKey}"),
                                onClick = { viewModel.openWatchlistEntry(entry) },
                            )
                        }
                    }
                }
            }
        }
    }

    activeCopyChooserGroup?.let { group ->
        WorkCopyChooserDialog(
            group = group,
            allWorkCopyGroups = state.unifiedWorkCopyGroups,
            isBusy = isCopyChooserBusy,
            onPlayCopy = { copy, startOver ->
                activeCopyChooserGroupKey = null
                viewModel.openUnifiedContinueWatchingCopy(copy, startOver)
            },
            onLinkCopies = { copyKeys, targetGroupId ->
                if (isCopyChooserBusy) return@WorkCopyChooserDialog
                val originKey = group.workGroupKey
                isCopyChooserBusy = true
                homeScope.launch {
                    try {
                        viewModel.groupWorkCopies(copyKeys, targetGroupId)
                        if (activeCopyChooserGroupKey == originKey) {
                            val updatedGroups = viewModel.uiState.value.unifiedWorkCopyGroups
                            activeCopyChooserGroupKey = updatedGroups.firstOrNull { it.workGroupKey == targetGroupId }?.workGroupKey
                                ?: updatedGroups.firstOrNull { g -> g.copies.any { it.copyKey in copyKeys } }?.workGroupKey
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        viewModel.showToast(copyChooserActionError)
                    } finally {
                        isCopyChooserBusy = false
                    }
                }
            },
            onUngroupCopy = { copyKey ->
                if (isCopyChooserBusy) return@WorkCopyChooserDialog
                val originKey = group.workGroupKey
                val remainingKeys = group.copies.map { it.copyKey }.filter { it != copyKey }.toSet()
                isCopyChooserBusy = true
                homeScope.launch {
                    try {
                        viewModel.ungroupWorkCopy(copyKey)
                        if (activeCopyChooserGroupKey == originKey) {
                            val updatedGroups = viewModel.uiState.value.unifiedWorkCopyGroups
                            activeCopyChooserGroupKey = updatedGroups.firstOrNull { it.workGroupKey == originKey }?.workGroupKey
                                ?: updatedGroups.firstOrNull { g -> g.copies.any { it.copyKey in remainingKeys } }?.workGroupKey
                                ?: updatedGroups.firstOrNull { g -> g.copies.any { it.copyKey == copyKey } }?.workGroupKey
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        viewModel.showToast(copyChooserActionError)
                    } finally {
                        isCopyChooserBusy = false
                    }
                }
            },
            onResetGrouping = { copyKey ->
                if (isCopyChooserBusy) return@WorkCopyChooserDialog
                val originKey = group.workGroupKey
                val memberKeys = group.copies.map { it.copyKey }.toSet()
                isCopyChooserBusy = true
                homeScope.launch {
                    try {
                        viewModel.resetWorkCopyGroupingOverride(copyKey)
                        if (activeCopyChooserGroupKey == originKey) {
                            val updatedGroups = viewModel.uiState.value.unifiedWorkCopyGroups
                            activeCopyChooserGroupKey = updatedGroups.firstOrNull { it.workGroupKey == originKey }?.workGroupKey
                                ?: updatedGroups.firstOrNull { g -> g.copies.any { it.copyKey == copyKey } }?.workGroupKey
                                ?: updatedGroups.firstOrNull { g -> g.copies.any { it.copyKey in memberKeys } }?.workGroupKey
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        viewModel.showToast(copyChooserActionError)
                    } finally {
                        isCopyChooserBusy = false
                    }
                }
            },
            onDismiss = { activeCopyChooserGroupKey = null },
        )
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
