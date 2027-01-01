package com.dialbird.app.ui.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.ui.LocalDesktopDirectorySearch
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.guide.ChannelGuideRow
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import com.dialbird.app.ui.guide.ProgramDetailHost
import com.dialbird.app.ui.guide.RestoreChannelFocusEffect
import com.dialbird.app.ui.guide.rememberChannelGuideRowLabels
import com.dialbird.app.ui.guide.restoreChannelOrFallbackFocus
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isDesktopRefreshShortcut
import com.dialbird.app.ui.isDirectoryFindShortcut
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.guide.SnapshotKey
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.theme.rememberShimmerProgress
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

/** Channels for one filter [key], with each channel's position in that same list. A null key means not filtered yet. */
internal class DirectoryResult(val channels: List<ChannelEntity>, val positions: Map<String, Int>, val key: DirectoryFilterKey?)

// The store has already merged direct, preference and indexed hits. Null means still searching.
internal fun filterDirectoryChannels(
    filterKey: DirectoryFilterKey,
    positions: Map<String, Int>,
    checkActive: () -> Unit = {},
): DirectoryResult? {
    val hits = filterKey.ftsSearchChannelIds
    if (filterKey.query.isNotBlank() && hits == null) return null
    val base = filterKey.baseChannels

    val channels = ArrayList<ChannelEntity>()
    val resultPositions = HashMap<String, Int>()
    fun append(channel: ChannelEntity) {
        val id = channel.channelId
        if (filterKey.favoritesOnly && id !in filterKey.favoriteIds) return
        if (!filterKey.showUnhealthyFeeds && id in filterKey.unhealthyChannelIds) return
        resultPositions[id] = channels.size
        channels.add(channel)
    }
    if (hits != null && hits.size < base.size / 8) {
        val indices = hits.mapNotNull { positions[it] }.sorted()
        for (i in indices) {
            checkActive()
            append(base[i])
        }
    } else {
        for ((i, ch) in base.withIndex()) {
            if (i % 256 == 0) checkActive()
            if (hits == null || ch.channelId in hits) append(ch)
        }
    }
    return DirectoryResult(channels, resultPositions, filterKey)
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun AllChannelsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val requestNotifyPermission = rememberPlatformNotificationPermissionRequester()
    val activeLocale = rememberActiveDialbirdLocale()
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    var showGroupsDialog by remember(state.activeProfile.id) { mutableStateOf(false) }
    var reorderGroupName by remember(state.activeProfile.id) { mutableStateOf<String?>(null) }
    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    var selectedEpgHit by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var recordingEpgHit by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var searchEditTrigger by remember { mutableIntStateOf(0) }
    val groupsBtnFocus = remember { FocusRequester() }
    val overlayFocusRestore = rememberTvFocusRestoreScope()
    val allowCatchup = !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
    LaunchedEffect(state.isMutationRestricted, state.enabledModules.effectiveDvr, SnapshotKey(state.visibleChannels)) {
        if (state.isMutationRestricted) {
            showGroupsDialog = false
            reorderGroupName = null
            recordingEpgHit = null
        }
        if (!state.enabledModules.effectiveDvr) {
            recordingEpgHit = null
        }
        val cId = contextChannel?.channelId
        val dId = selectedEpgHit?.first?.channelId
        val rId = recordingEpgHit?.first?.channelId
        if (cId != null || dId != null || rId != null) {
            val visiblePos = viewModel.visiblePositions(state.visibleChannels)
            if (cId != null && cId !in visiblePos) contextChannel = null
            if (dId != null && dId !in visiblePos) selectedEpgHit = null
            if (rId != null && rId !in visiblePos) recordingEpgHit = null
        }
    }

    val filterKey = remember(
        SnapshotKey(state.visibleChannels),
        state.directorySearchQuery,
        SnapshotKey(state.ftsSearchChannelIds),
        SnapshotKey(state.favoriteChannelIds),
        state.directoryFavoritesOnly,
        SnapshotKey(state.unhealthyChannelIds),
        state.showUnhealthyFeeds,
    ) {
        DirectoryFilterKey(
            baseChannels = state.visibleChannels,
            query = state.directorySearchQuery,
            ftsSearchChannelIds = state.ftsSearchChannelIds,
            favoriteIds = state.favoriteChannelIds,
            favoritesOnly = state.directoryFavoritesOnly,
            unhealthyChannelIds = state.unhealthyChannelIds,
            showUnhealthyFeeds = state.showUnhealthyFeeds,
        )
    }
    val noFilterNeeded = filterKey.query.isBlank() && !filterKey.favoritesOnly &&
        (filterKey.showUnhealthyFeeds || filterKey.unhealthyChannelIds.isEmpty())
    fun unfiltered() = DirectoryResult(filterKey.baseChannels, viewModel.visiblePositions(filterKey.baseChannels), filterKey)
    // Key teardown strictly on profile/parental rules so visibleChannels updates keep the previous
    // filtered result mounted during async recomputation instead of flashing empty and dropping TV focus.
    var filterState by remember(state.activeProfile.id, state.effectiveParentRules) {
        mutableStateOf(if (noFilterNeeded) unfiltered() else DirectoryResult(emptyList(), emptyMap(), null))
    }
    LaunchedEffect(state.activeProfile.id, state.effectiveParentRules, filterKey) {
        if (filterState.key == filterKey) return@LaunchedEffect
        if (noFilterNeeded) {
            filterState = unfiltered()
            return@LaunchedEffect
        }
        filterState = withContext(Dispatchers.Default) {
            filterDirectoryChannels(filterKey, viewModel.visiblePositions(filterKey.baseChannels)) { ensureActive() }
        } ?: return@LaunchedEffect
    }
    val activeFilterState = if (noFilterNeeded) remember(filterKey, viewModel) { unfiltered() } else filterState
    val filtered = activeFilterState.channels
    val isFilteringInFlight = activeFilterState.key != filterKey

    val listState = rememberLazyGridState()
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val targetChannelId = state.lastReturnedChannelId?.takeIf { it in activeFilterState.positions } ?: filtered.firstOrNull()?.channelId
    val targetListIndex = targetChannelId?.let(activeFilterState.positions::get) ?: -1
    val targetFocusRequester = remember { FocusRequester() }
    val filterPillFocusRequester = remember { FocusRequester() }
    val allPreviewController = remember { ChannelListPreviewController() }
    val density = LocalDensity.current
    var availableHeight by remember(density) { mutableStateOf(0.dp) }
    var toolbarHeight by remember(density) { mutableStateOf(0.dp) }
    fun eligibleShelfChannel(id: String): Boolean =
        (!filterKey.favoritesOnly || id in filterKey.favoriteIds) &&
            (filterKey.showUnhealthyFeeds || id !in filterKey.unhealthyChannelIds)
    val liveResults = remember(state.liveNowSearchResults, filterKey) {
        // Plain channel-name hits are already present in the grid.
        state.liveNowSearchResults.filterNot { it.matchKind == com.dialbird.app.LiveSearchMatchKind.CHANNEL_NAME }
            .filter { eligibleShelfChannel(it.channel.channelId) }
            .distinctBy { it.channel.channelId }
    }
    val showResults = remember(state.epgSearchResults, filterKey) {
        state.epgSearchResults.filter { eligibleShelfChannel(it.channel.channelId) }
            .distinctBy { it.channel.channelId to it.program.startEpochSec }
    }
    val searching = state.directorySearchQuery.isNotBlank()
    val hasLive = searching && liveResults.isNotEmpty()
    val hasShows = searching && showResults.isNotEmpty()
    val shelfCount = (if (hasLive) 1 else 0) + (if (hasShows) 1 else 0)
    // Reserve a preview and one usable channel row after the actual wrapping toolbar.
    val afterTools = availableHeight - toolbarHeight
    val allowPreview = toolbarHeight > 0.dp && afterTools >= browsePreviewBudget(density.fontScale) &&
        (shelfCount == 0 || afterTools >= browsePreviewBudget(density.fontScale) + 140.dp * shelfCount)
    LaunchedEffect(state.directorySearchQuery, shelfCount) {
        if (searching && shelfCount > 0 && !state.pendingDirectoryFocusRestore) listState.scrollToItem(0)
    }
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val canShowAllPreview = allowPreview && GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide,
        surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    val currentlyPlayingChannelId = when {
        state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeChannelId.isNotBlank() -> state.singlePlayer.activeChannelId
        !state.guidePreviewChannelId.isNullOrBlank() -> state.guidePreviewChannelId
        else -> null
    }
    BindLazyGridScrollPreviewEffect(
        gridState = listState,
        channels = filtered,
        canShowPreview = canShowAllPreview,
        autoPreviewEnabled = state.autoPreviewInGuide,
        isTvDevice = state.isTvDevice,
        controller = allPreviewController,
        positions = activeFilterState.positions,
    )

    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore,
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = targetListIndex,
        scrollToItem = { listState.scrollToItem(it + shelfCount) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = filterPillFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
        deferRestore = isFilteringInFlight,
    )

    val hasEnabledSources = remember(state.sources) { state.sources.any { it.enabled } }
    val searchFocus = remember { FocusRequester() }
    val desktopSearch = LocalDesktopDirectorySearch.current
    val searchAvailable = !showGroupsDialog && contextChannel == null && selectedEpgHit == null &&
        recordingEpgHit == null && !state.isProfilePickerVisible && !state.isProfileSelectionRequired
    val refreshShortcutAvailable = searchAvailable && hasEnabledSources && !state.isSyncing
    if (desktopSearch != null) {
        val targetForSearch = if (searchAvailable) searchFocus else null
        val refreshAction = remember(refreshShortcutAvailable, viewModel) {
            if (refreshShortcutAvailable) {
                { viewModel.syncAllSources() }
            } else {
                null
            }
        }
        DisposableEffect(desktopSearch, targetForSearch, refreshAction) {
            desktopSearch.target = targetForSearch
            desktopSearch.onRefresh = refreshAction
            onDispose {
                if (targetForSearch != null && desktopSearch.target === targetForSearch) desktopSearch.target = null
                if (refreshAction != null && desktopSearch.onRefresh === refreshAction) desktopSearch.onRefresh = null
            }
        }
    }

    // UI-SH-P1-07: Restore TV focus to the specific scrolled row or EPG hit that opened the modal, with visible fallback.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = showGroupsDialog,
        restoreTarget = groupsBtnFocus,
        fallbackTarget = filterPillFocusRequester,
        enabled = state.isTvDevice,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null || selectedEpgHit != null || recordingEpgHit != null,
        restoreTargetProvider = {
            overlayFocusRestore.restoreTarget()
                ?: if (targetChannelId != null) targetFocusRequester else filterPillFocusRequester
        },
        fallbackTarget = filterPillFocusRequester,
        enabled = state.isTvDevice,
    )

    val rowLabels = rememberChannelGuideRowLabels()
    val allContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier.fillMaxSize().onSizeChanged { availableHeight = with(density) { it.height.toDp() } }.onPreviewKeyEvent {
                if (searchAvailable && it.isDesktopRefreshShortcut()) {
                    if (refreshShortcutAvailable && it.dialbirdRepeatCount == 0) {
                        viewModel.syncAllSources()
                    }
                    return@onPreviewKeyEvent refreshShortcutAvailable
                }
                // UI-P1-10: Ctrl+F / Cmd+F focuses search AND enters TV Edit Mode directly.
                if (desktopSearch == null && searchAvailable && it.isDirectoryFindShortcut()) {
                    if (it.dialbirdRepeatCount == 0) {
                        searchFocus.requestFocusSafely()
                        searchEditTrigger++
                    }
                    true
                } else false
            },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val voiceSearchChannelsDesc = stringResource(Res.string.a11y_voice_search_channels)
            val voiceSearchChannelsPrompt = stringResource(Res.string.browse_search_channels_and_shows)
            FlowRow(
                modifier = Modifier.fillMaxWidth()
                    .heightIn(max = (availableHeight - 108.dp).coerceAtLeast(64.dp))
                    .onSizeChanged { toolbarHeight = with(density) { it.height.toDp() } }
                    .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ClubhouseTextField(
                    value = state.directorySearchQuery,
                    onValueChange = viewModel::setDirectorySearchQuery,
                    label = { Text(stringResource(Res.string.browse_search_channels_and_shows)) },
                    singleLine = true,
                    editTrigger = searchEditTrigger,
                    modifier = (if (isPhoneCompact) Modifier.fillMaxWidth() else Modifier.widthIn(min = 220.dp, max = 400.dp))
                        .align(Alignment.CenterVertically)
                        .focusRequester(searchFocus),
                )
                if (state.directorySearchQuery.isNotBlank()) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        onClick = { viewModel.setDirectorySearchQuery("") },
                    )
                }
                if (isVoiceAvailable && launchVoice != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_voice),
                        accentTint = DialbirdGold,
                        contentDescription = voiceSearchChannelsDesc,
                        onClick = {
                            launchVoice(voiceSearchChannelsPrompt) { spoken ->
                                viewModel.setDirectorySearchQuery(spoken)
                            }
                        },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.browse_favorites_only),
                    selected = state.directoryFavoritesOnly,
                    selectable = true,
                    role = Role.Checkbox,
                    accentTint = DialbirdGold,
                    focusRequester = filterPillFocusRequester,
                    onClick = { viewModel.catalog.setDirectoryFavoritesOnly(!state.directoryFavoritesOnly) },
                )
                if (!state.isMutationRestricted) {
                    DialbirdActionPill(
                        label = if (state.hiddenGroups.isEmpty()) stringResource(Res.string.browse_groups) else stringResource(Res.string.browse_groups_hidden_count, state.hiddenGroups.size),
                        selected = showGroupsDialog,
                        focusRequester = groupsBtnFocus,
                        onClick = {
                            reorderGroupName = null
                            showGroupsDialog = true
                        },
                    )
                }
                if (state.directorySearchQuery.isNotBlank() || state.directoryFavoritesOnly) {
                    Text(
                        text = stringResource(Res.string.guide_all_count, filtered.size),
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.align(Alignment.CenterVertically).padding(horizontal = 4.dp),
                    )
                }
            }

            // Until the first filtered list is ready, a running preview would look like a channel that is not listed.
            if (toolbarHeight > 0.dp && activeFilterState.key != null) ChannelListPreviewSection(
                layoutAllowsPreview = allowPreview,
                state = state,
                viewModel = viewModel,
                previewableChannels = filtered,
                targetChannelId = targetChannelId,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
                controller = allPreviewController,
                onToggleFavorite = { ch ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    viewModel.toggleFavorite(ch.channelId, ch.title)
                },
                onRestoreFocusAfterStop = {
                    restoreChannelOrFallbackFocus(targetFocusRequester, filterPillFocusRequester)
                },
                positions = activeFilterState.positions,
            )

            if ((!state.hasLoadedCatalog || isFilteringInFlight) && filtered.isEmpty() && shelfCount == 0) {
                val shimmer = rememberShimmerProgress()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(6) {
                        DialbirdShimmerBox(
                            modifier = Modifier.fillMaxWidth().height(64.dp),
                            cornerRadius = 10.dp,
                            progress = shimmer,
                        )
                    }
                }
            } else if (filtered.isEmpty() && shelfCount == 0) {
                val hasFilter = state.directorySearchQuery.isNotBlank() || state.directoryFavoritesOnly
                val failingSources = remember(state.sources) {
                    state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
                }
                val hiddenCausesEmpty = !hasFilter && remember(
                    state.hiddenGroups, state.allEnabledChannels, state.channelPrefs,
                    state.allowedCountries, state.countryFilterIncludeUntagged, state.countryFilterMode,
                    state.effectiveParentRules, state.sources, state.favoriteChannelIds,
                ) {
                    com.dialbird.app.data.mapping.CatalogSortPolicy.hiddenCausesEmpty(
                        state.hiddenGroups, state.allEnabledChannels, state.channelPrefs,
                        com.dialbird.app.data.mapping.CountryFilterConfig(
                            state.allowedCountries, state.countryFilterIncludeUntagged, state.countryFilterMode,
                        ),
                        state.effectiveParentRules, state.sources.associate { it.id to it.sourceType }, state.favoriteChannelIds,
                    )
                }
                val hasZeroChannelErrors = !hasFilter && !state.isSyncing && !hiddenCausesEmpty && failingSources.isNotEmpty()
                val baseBody = stringResource(
                    when {
                        hasFilter -> Res.string.browse_try_different_search
                        state.sources.isEmpty() -> Res.string.browse_connect_source_body
                        state.isSyncing -> Res.string.browse_channel_list_syncing
                        hiddenCausesEmpty -> Res.string.browse_choose_groups_body
                        else -> Res.string.browse_check_source_sync
                    },
                )
                val infoBody = if (hasZeroChannelErrors) {
                    failingSources.joinToString("\n") { "${it.name}: ${it.lastSyncError}" }
                } else {
                    baseBody
                }
                DialbirdInfoCard(
                    title = stringResource(
                        when {
                            hasFilter -> Res.string.browse_no_matching_channels
                            state.sources.isEmpty() -> Res.string.browse_add_first_source
                            state.isSyncing -> Res.string.guide_loading_channels_title
                            hiddenCausesEmpty -> Res.string.browse_no_visible_groups
                            else -> Res.string.guide_no_channels_title
                        },
                    ),
                    body = infoBody,
                    actionLabel = when {
                        hasFilter -> stringResource(Res.string.browse_clear_filters)
                        state.isSyncing -> null
                        hiddenCausesEmpty && !state.isMutationRestricted -> stringResource(Res.string.browse_choose_groups)
                        else -> stringResource(Res.string.common_open_settings)
                    },
                    onAction = {
                        when {
                            hasFilter -> {
                                viewModel.setDirectorySearchQuery("")
                                viewModel.catalog.setDirectoryFavoritesOnly(false)
                            }
                            hiddenCausesEmpty && !state.isMutationRestricted -> showGroupsDialog = true
                            else -> viewModel.selectSection(NavSection.SETTINGS)
                        }
                    },
                )
            } else {
                LazyVerticalGrid(
                    columns = if (state.isTvDevice || isPhoneCompact) GridCells.Fixed(1) else GridCells.Adaptive(480.dp),
                    state = listState,
                    modifier = Modifier.focusRestorer(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    if (hasLive) {
                        item(
                            key = "directory-live",
                            span = { GridItemSpan(maxLineSpan) },
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "${stringResource(Res.string.search_live_now_section)} (${liveResults.size})",
                                    color = DialbirdLiveGreen,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.semantics { heading() },
                                )
                                LazyRow(
                                    modifier = Modifier.focusRestorer(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    itemsIndexed(
                                        liveResults,
                                        key = { _, hit -> "live_now_${hit.channel.channelId}" },
                                        contentType = { _, _ -> "live_now_search_hit" },
                                    ) { _, hit ->
                                        val ch = hit.channel
                                        val qualityTag = when {
                                            ch.heightPx >= 2160 -> "4K"
                                            ch.heightPx >= 720 -> "HD"
                                            ch.heightPx in 1..719 -> "SD"
                                            else -> null
                                        }
                                        val channelTitle = viewModel.resolveDisplayChannelTitle(ch, state)
                                        val headline = hit.verifiedGameLabel.ifBlank { hit.program?.title.orEmpty() }.ifBlank { channelTitle }
                                        val hitFocusKey = "live_now_${ch.channelId}"
                                        val hitFocus = overlayFocusRestore.rememberRequester(hitFocusKey)
                                        DialbirdDoubleRingCard(
                                            modifier = Modifier.focusRequester(hitFocus),
                                            onClick = { viewModel.openChannelInSinglePlayer(ch) },
                                        ) {
                                            Row(
                                                modifier = Modifier.widthIn(min = 220.dp, max = 300.dp).padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                                            ) {
                                                ChannelBadgeOrLogo(channel = ch, size = 30.dp)
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                                ) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Text(
                                                            text = channelTitle,
                                                            color = DialbirdWhite,
                                                            fontSize = 12.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            modifier = Modifier.weight(1f, fill = false),
                                                        )
                                                        if (qualityTag != null) {
                                                            DialbirdMetadataTag(qualityTag, DialbirdAccentText)
                                                        }
                                                        DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                                        if (hit.isVerifiedLiveGame) {
                                                            DialbirdMetadataTag(stringResource(Res.string.search_verified_game_badge), DialbirdGold)
                                                        }
                                                    }
                                                    val timePart = hit.program?.let {
                                                        " · ${formatEpochClock(it.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}"
                                                    }.orEmpty()
                                                    Text(
                                                        text = "$headline$timePart",
                                                        color = DialbirdTextMuted,
                                                        style = TabularTextStyle,
                                                        fontSize = 11.sp,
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
                    }
                    if (hasShows) {
                        item(
                            key = "directory-shows",
                            span = { GridItemSpan(maxLineSpan) },
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(Res.string.browse_matching_shows),
                                    color = DialbirdAccentText,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.semantics { heading() },
                                )
                                LazyRow(
                                    modifier = Modifier.focusRestorer(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    itemsIndexed(
                                        showResults,
                                        key = { _, hit -> "epg_${hit.channel.channelId}_${hit.program.startEpochSec}" },
                                        contentType = { _, _ -> "epg_search_hit" },
                                    ) { _, hit ->
                                        val curNowSec = nowSecState.value
                                        val isEnded = hit.program.endEpochSec <= curNowSec
                                        val isPastCatchup = allowCatchup && isEnded &&
                                            StreamUrlResolver.isCatchupAvailable(hit.channel, hit.program, curNowSec)
                                        val isFuture = hit.program.startEpochSec > curNowSec
                                        val hitFocusKey = "epg_${hit.channel.channelId}_${hit.program.startEpochSec}"
                                        val hitFocus = overlayFocusRestore.rememberRequester(hitFocusKey)
                                        DialbirdDoubleRingCard(
                                            modifier = Modifier.focusRequester(hitFocus),
                                            onClick = {
                                                when {
                                                    isFuture -> {
                                                        overlayFocusRestore.mark(hitFocusKey)
                                                        selectedEpgHit = hit.channel to hit.program
                                                    }
                                                    isPastCatchup -> viewModel.openCatchupProgram(hit.channel, hit.program)
                                                    isEnded -> {
                                                        overlayFocusRestore.mark(hitFocusKey)
                                                        selectedEpgHit = hit.channel to hit.program
                                                    }
                                                    else -> viewModel.openChannelInSinglePlayer(hit.channel)
                                                }
                                            },
                                        ) {
                                            Row(
                                                modifier = Modifier.widthIn(min = 215.dp, max = 285.dp).padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                                            ) {
                                                ChannelBadgeOrLogo(channel = hit.channel, size = 30.dp)
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                                ) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Text(
                                                            text = hit.program.title,
                                                            color = DialbirdWhite,
                                                            fontSize = 12.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            modifier = Modifier.weight(1f, fill = false),
                                                        )
                                                        when {
                                                            isPastCatchup -> DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdAccentText)
                                                            isEnded -> DialbirdMetadataTag(stringResource(Res.string.common_ended), DialbirdTextMuted)
                                                            isFuture -> DialbirdMetadataTag(stringResource(Res.string.common_upcoming), DialbirdTextMuted)
                                                            else -> DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                                        }
                                                    }
                                                    Text(
                                                        text = "${viewModel.resolveDisplayChannelTitle(hit.channel, state)} · ${formatEpochClock(hit.program.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}",
                                                        color = DialbirdTextMuted,
                                                        style = TabularTextStyle,
                                                        fontSize = 11.sp,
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
                    }
                    items(filtered, key = { "all_${it.channelId}" }, contentType = { "channel_guide_row" }) { ch ->
                        val progs = state.epgByChannelId[ch.channelId].orEmpty()
                        val verifiedBadge = state.verifiedStreamStats[ch.channelId]
                            ?.let(VerifiedStreamStatsFormatter::formatBadge)
                        val rowFocus = if (ch.channelId == targetChannelId) {
                            targetFocusRequester
                        } else {
                            overlayFocusRestore.rememberRequester("all_${ch.channelId}")
                        }
                        ChannelGuideRow(
                            channel = ch,
                            showOptions = !state.isTvDevice,
                            programs = progs,
                            nowSecState = nowSecState,
                            activeTimeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            isPhoneCompact = isPhoneCompact,
                            isFavorite = ch.channelId in state.favoriteChannelIds,
                            isUnhealthy = ch.channelId in state.unhealthyChannelIds,
                            isPreviewing = state.guidePreviewChannelId == ch.channelId,
                            isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                            verifiedBadge = verifiedBadge,
                            labels = rowLabels,
                            cardFocusRequester = rowFocus,
                            onFocused = { allPreviewController.onChannelFocused(ch.channelId) },
                            onPointerEnter = {
                                allPreviewController.onChannelPointerEnter(
                                    channelId = ch.channelId,
                                    autoPreviewEnabled = state.autoPreviewInGuide,
                                    isTvDevice = state.isTvDevice,
                                    isScrollInProgress = listState.isScrollInProgress,
                                )
                            },
                            onToggleFavorite = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                viewModel.toggleFavorite(ch.channelId, ch.title)
                            },
                            onLongClick = {
                                overlayFocusRestore.record(rowFocus)
                                contextChannel = ch
                            },
                            onClick = {
                                allPreviewController.activateChannel(
                                    channel = ch,
                                    canShowPreview = canShowAllPreview,
                                    autoPreviewEnabled = state.autoPreviewInGuide,
                                    currentPreviewChannelId = state.guidePreviewChannelId,
                                    viewModel = viewModel,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
    DialbirdPullToRefreshBox(
        isTvDevice = state.isTvDevice,
        sources = state.sources,
        isRefreshing = state.isSyncing,
        onRefresh = { viewModel.syncAllSources() },
        modifier = Modifier.fillMaxSize(),
    ) { allContent() }

    if (state.enabledModules.effectiveDvr && !state.isMutationRestricted) {
        recordingEpgHit?.let { (ch, prog) ->
            com.dialbird.app.ui.recording.RecordDialog(
                channel = ch,
                programTitle = prog.title,
                startSec = prog.startEpochSec,
                endSec = prog.endEpochSec,
                zone = activeTimeZone,
                viewModel = viewModel,
                isEndTimeInferred = prog.isEndTimeInferred,
                onDismiss = { recordingEpgHit = null },
            )
        }
    }

    selectedEpgHit?.let { (ch, prog) ->
        ProgramDetailHost(
            channel = ch,
            program = prog,
            state = state,
            viewModel = viewModel,
            nowSec = nowSecState.value,
            activeTimeZone = activeTimeZone,
            allowCatchup = allowCatchup,
            requestNotifyPermission = requestNotifyPermission,
            onRecord = { recordingEpgHit = ch to prog },
            onWatchLive = { viewModel.openChannelInSinglePlayer(ch) },
            onOpenChannelOptions = { contextChannel = ch },
            onDismiss = { selectedEpgHit = null },
        )
    }

    contextChannel?.let { ch ->
        BrowseChannelContextMenuHost(
            channel = ch,
            state = state,
            viewModel = viewModel,
            onDismiss = { contextChannel = null },
        )
    }

    if (showGroupsDialog && !state.isMutationRestricted) {
        BrowseGroupsAndOrderDialog(
            state = state,
            viewModel = viewModel,
            reorderGroupName = reorderGroupName,
            onChangeReorderGroup = { reorderGroupName = it },
            onDismiss = { showGroupsDialog = false },
        )
    }
}
