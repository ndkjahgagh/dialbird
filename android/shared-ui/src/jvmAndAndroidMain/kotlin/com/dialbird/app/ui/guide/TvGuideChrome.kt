package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.GuideDepthMetrics
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.LogoDiagnosticsSummary
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.ui.browse.BindLazyListScrollPreviewEffect
import com.dialbird.app.ui.browse.ChannelListPreviewController
import com.dialbird.app.ui.browse.ChannelListPreviewSection
import com.dialbird.app.ui.browse.DialbirdPullToRefreshBox
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Composable
internal fun Modifier.guideRowOverflow(state: ScrollableState, background: Color): Modifier {
    val scope = rememberCoroutineScope()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return this
        .drawWithCache {
            val width = minOf(20.dp.toPx(), size.width / 2f)
            val fadeSize = Size(width, size.height)
            val left = Brush.horizontalGradient(listOf(background, Color.Transparent), endX = width)
            val right = Brush.horizontalGradient(listOf(Color.Transparent, background), endX = width)
            onDrawWithContent {
                drawContent()
                val showLeft = if (rtl) state.canScrollForward else state.canScrollBackward
                val showRight = if (rtl) state.canScrollBackward else state.canScrollForward
                if (showLeft) drawRect(left, size = fadeSize)
                if (showRight) translate(left = size.width - width) { drawRect(right, size = fadeSize) }
            }
        }
        .pointerInput(state) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type != PointerEventType.Scroll || event.changes.any { it.isConsumed }) continue
                    val delta = event.changes.firstOrNull()?.scrollDelta ?: continue
                    // Native horizontal gestures stay with the child. A vertical wheel follows
                    // list order in either direction, passing through at the ends.
                    if (kotlin.math.abs(delta.x) > 0.01f || kotlin.math.abs(delta.y) <= 0.01f) continue
                    if (if (delta.y > 0) state.canScrollForward else state.canScrollBackward) {
                        event.changes.forEach { it.consume() }
                        val px = delta.y * 48.dp.toPx()
                        scope.launch { state.scrollBy(px) }
                    }
                }
            }
        }
}

@Composable
internal fun TvGuideFilterBar(
    state: MainUiState,
    viewModel: DialbirdStore,
    allChannelsCount: Int,
    favoriteChannelsCount: Int,
    offlineCount: Int,
    distinctBuckets: List<String>,
    showFavoritesOnly: Boolean,
    showReplaysOnly: Boolean,
    replaysLocked: Boolean,
    canChooseDensity: Boolean,
    compactGuide: Boolean,
    showGuideSearch: Boolean,
    showGroupsDialog: Boolean,
    dateJumpFocus: FocusRequester,
    searchBtnFocusRequester: FocusRequester,
    filterBarEntryFocusRequester: FocusRequester,
    onFocusBelowFilterBar: () -> Boolean,
    shortWindow: Boolean,
    onShowHealth: () -> Unit,
    onJumpNow: () -> Unit,
    onOpenDateJump: (() -> Unit)?,
    onToggleCompactGuide: () -> Unit,
    onToggleViewMode: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenGroups: () -> Unit,
) {
    // UI-P1-19 & UI-P2-06: selectableGroup() + stable item keys on filter bar + Desktop mouse-wheel scroll & edge fades.
    // LazyRow restores by key. A newly inserted health message would otherwise
    // sit just offscreen before Now when the previous catalog was healthy.
    val foldFilters = shortWindow || compactGuide
    val expanded = remember(foldFilters, state.activeProfile.id) { androidx.compose.runtime.mutableStateOf(false) }
    val filterCount = listOf(showFavoritesOnly, showReplaysOnly, !showFavoritesOnly && state.selectedBucket != null,
        offlineCount > 0 && state.showUnhealthyFeeds).count { it }
    val showHealthAction = shortWindow && state.guideHealth.shouldShowBanner
    val filterBarState = androidx.compose.runtime.key(shortWindow, showHealthAction && !state.isTvDevice) {
        rememberLazyListState()
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GuideBarShape)
            .guideRowOverflow(filterBarState, LocalDialbirdColors.current.canvas),
    ) {
        LazyRow(
            state = filterBarState,
            modifier = Modifier
                .fillMaxWidth()
                // The group remains attached when All or Favorites is recycled offscreen.
                .focusRequester(filterBarEntryFocusRequester)
                .focusRestorer()
                .focusGroup()
                .selectableGroup()
                .onPreviewKeyEvent { ev ->
                    if (!state.isTvDevice || ev.type != KeyEventType.KeyDown || !ev.isDpadDownKey()) {
                        return@onPreviewKeyEvent false
                    }
                    onFocusBelowFilterBar()
                },
            contentPadding = PaddingValues(
                horizontal = 6.dp,
                vertical = if (shortWindow && !state.isTvDevice) 1.dp else 4.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showHealthAction) {
                item(key = "act_guide_health", contentType = "action") {
                    DialbirdActionPill(
                        label = guideHealthTitle(state.guideHealth.status),
                        maxLines = 1,
                        onClick = onShowHealth,
                    )
                }
            }
            if (onOpenDateJump != null) {
                item(key = "act_now", contentType = "action") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_now),
                        onClick = onJumpNow,
                    )
                }
                item(key = "act_date_jump", contentType = "action") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_date_time),
                        focusRequester = dateJumpFocus,
                        onClick = onOpenDateJump,
                    )
                }
            }
            if (canChooseDensity) {
                item(key = "act_guide_density", contentType = "action") {
                    DialbirdActionPill(
                        label = stringResource(if (compactGuide) Res.string.guide_show_preview else Res.string.guide_hide_preview),
                        maxLines = 1,
                        onClick = onToggleCompactGuide,
                    )
                }
            }
            item(key = "act_view_mode", contentType = "action") {
                DialbirdActionPill(
                    label = stringResource(if (state.tvGuideGridMode) Res.string.guide_list_view else Res.string.guide_timeline_view),
                    maxLines = 1,
                    onClick = {
                        // The Now and Date actions enter or leave the start of this row.
                        // Re-anchor on the next measure so the focused mode label stays visible.
                        if (state.isTvDevice) filterBarState.requestScrollToItem(0)
                        onToggleViewMode()
                    },
                )
            }
            item(key = "act_search", contentType = "action") {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_search),
                    selected = showGuideSearch,
                    focusRequester = searchBtnFocusRequester,
                    maxLines = 1,
                    onClick = onOpenSearch,
                )
            }
            // Keep the preview, view and search buttons mounted when filters collapse.
            // Switching density must leave the remote on the same toggle.
            if (foldFilters) {
                item(key = "act_filters", contentType = "action") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_filters_count, filterCount),
                        selected = expanded.value,
                        selectable = true,
                        onClick = { expanded.value = !expanded.value },
                    )
                }
                if (!expanded.value) return@LazyRow
            }
            item(key = "div_guide_actions", contentType = "divider") {
                Spacer(Modifier.width(1.dp).height(22.dp).background(DialbirdCardDivider))
            }
            if (!state.isMutationRestricted && state.allEnabledChannels.isNotEmpty()) {
                item(key = "act_groups", contentType = "action") {
                    DialbirdActionPill(
                        label = if (state.hiddenGroups.isEmpty()) {
                            stringResource(Res.string.browse_groups)
                        } else {
                            stringResource(Res.string.browse_groups_hidden_count, state.hiddenGroups.size)
                        },
                        selected = showGroupsDialog,
                        maxLines = 1,
                        onClick = onOpenGroups,
                    )
                }
            }
            item(key = "flt_all", contentType = "filter") {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_all_count, allChannelsCount),
                    selected = !showFavoritesOnly && !showReplaysOnly && state.selectedBucket == null,
                    selectable = true,
                    maxLines = 1,
                    onClick = {
                        viewModel.setTvGuideFavoritesOnly(false)
                        viewModel.setTvGuideReplaysOnly(false)
                        viewModel.selectBucket(null)
                    },
                )
            }
            item(key = "flt_fav", contentType = "filter") {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_favorites_count, favoriteChannelsCount),
                    selected = showFavoritesOnly,
                    selectable = true,
                    role = Role.Checkbox,
                    maxLines = 1,
                    onClick = { viewModel.setTvGuideFavoritesOnly(!showFavoritesOnly) },
                )
            }
            if (!replaysLocked) {
                item(key = "flt_replays", contentType = "filter") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_replays_filter),
                        selected = showReplaysOnly,
                        selectable = true,
                        role = Role.Checkbox,
                        maxLines = 1,
                        onClick = { viewModel.setTvGuideReplaysOnly(!showReplaysOnly) },
                    )
                }
            }
            // VP2-10: Only render the red Offline filter chip when offline channels actually exist.
            if (offlineCount > 0) {
                item(key = "flt_offline", contentType = "filter") {
                    DialbirdActionPill(
                        label = stringResource(
                            if (state.showUnhealthyFeeds) Res.string.guide_offline_shown else Res.string.guide_offline_hidden,
                            offlineCount,
                        ),
                        selected = state.showUnhealthyFeeds,
                        selectable = true,
                        role = Role.Checkbox,
                        accentTint = DialbirdRose,
                        maxLines = 1,
                        onClick = { viewModel.setShowUnhealthyFeeds(!state.showUnhealthyFeeds) },
                    )
                }
            }
            items(distinctBuckets, key = { "bkt_$it" }, contentType = { "filter" }) { bucket ->
                DialbirdActionPill(
                    label = DialbirdStringMappers.localizedBucketLabel(bucket),
                    selected = !showFavoritesOnly && state.selectedBucket == bucket,
                    selectable = true,
                    maxLines = 1,
                    onClick = {
                        viewModel.setTvGuideFavoritesOnly(false)
                        viewModel.setTvGuideReplaysOnly(false)
                        viewModel.selectBucket(bucket)
                    },
                )
            }
        }
    }
}

@Composable
internal fun TvGuideEmptyChannelsState(
    state: MainUiState,
    viewModel: DialbirdStore,
    isProjectionReady: Boolean,
    showFavoritesOnly: Boolean,
    showReplaysOnly: Boolean,
    onOpenGroups: () -> Unit,
) {
    if (!isProjectionReady) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GuideLoadingRows(rows = 5)
        }
        return
    }
    val resetFilter = showFavoritesOnly || showReplaysOnly || state.selectedBucket != null
    if (state.isSyncing && !resetFilter) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(Res.string.guide_syncing_tv_guide), color = DialbirdTextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            GuideLoadingRows(rows = 5)
        }
        return
    }
    val palette = LocalDialbirdColors.current
    val hiddenCausesEmpty = CatalogSortPolicy.hiddenCausesEmpty(
            state.hiddenGroups, state.allEnabledChannels, state.channelPrefs,
            com.dialbird.app.data.mapping.CountryFilterConfig(state.allowedCountries, state.countryFilterIncludeUntagged, state.countryFilterMode),
            state.effectiveParentRules, state.sources.associate { it.id to it.sourceType }, state.favoriteChannelIds,
        )
    val failingSources = state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
    val hasZeroChannelErrors = !resetFilter && !state.isSyncing && !hiddenCausesEmpty && failingSources.isNotEmpty()
    if (hasZeroChannelErrors) {
        val retryZeroChannelFocus = remember { FocusRequester() }
        LaunchedEffect(state.isTvDevice) {
            if (state.isTvDevice) {
                withFrameNanos { }
                runCatching { retryZeroChannelFocus.requestFocus() }
            }
        }
        val primaryCause = failingSources.first().lastSyncError.lineSequence().firstOrNull()?.trim().orEmpty()
        val summaryText = if (failingSources.size > 1) {
            stringResource(Res.string.a11y_sync_status_error, "${failingSources.size} · $primaryCause")
        } else {
            stringResource(Res.string.a11y_sync_status_error, primaryCause)
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(DialbirdShapeCard)
                .background(DialbirdCardSurface)
                .border(CinemaTokens.BorderWidthHairline, DialbirdCardDivider, DialbirdShapeCard)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(Res.string.guide_no_channels_title),
                color = DialbirdWhite,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = summaryText,
                color = DialbirdRose,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .clip(GuideTimeHeaderShape)
                    .background(palette.canvas)
                    .border(CinemaTokens.BorderWidthHairline, palette.cardDivider, GuideTimeHeaderShape)
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                failingSources.forEach { src ->
                    Text(
                        text = "${src.name}: ${src.lastSyncError}",
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_retry),
                    selected = true,
                    accentTint = DialbirdGold,
                    focusRequester = retryZeroChannelFocus,
                    onClick = { viewModel.syncAllSources() },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_health_settings_btn),
                    onClick = { viewModel.selectSection(NavSection.SETTINGS) },
                )
            }
        }
        return
    }
    val cardBody = stringResource(
        when {
            state.isSyncing -> Res.string.guide_loading_channels_title
            showReplaysOnly -> Res.string.guide_no_replays_body
            showFavoritesOnly -> Res.string.guide_no_favorites_body
            resetFilter -> Res.string.guide_no_group_channels_body
            hiddenCausesEmpty -> Res.string.browse_choose_groups_body
            else -> Res.string.guide_no_channels_body
        },
    )
    DialbirdInfoCard(
        title = stringResource(
            when {
                state.isSyncing -> Res.string.guide_loading_channels_title
                showReplaysOnly -> Res.string.guide_no_replays_title
                showFavoritesOnly -> Res.string.guide_no_favorites_title
                resetFilter -> Res.string.guide_no_group_channels_title
                hiddenCausesEmpty -> Res.string.browse_no_visible_groups
                else -> Res.string.guide_no_channels_title
            },
        ),
        body = cardBody,
        actionLabel = when {
            resetFilter -> stringResource(Res.string.guide_show_all_channels)
            state.isSyncing -> null
            hiddenCausesEmpty && !state.isMutationRestricted -> stringResource(Res.string.browse_choose_groups)
            else -> stringResource(Res.string.common_sync_now_lower)
        },
        onAction = {
            when {
                resetFilter -> {
                    viewModel.setTvGuideFavoritesOnly(false)
                    viewModel.setTvGuideReplaysOnly(false)
                    viewModel.selectBucket(null)
                }
                hiddenCausesEmpty && !state.isMutationRestricted -> onOpenGroups()
                else -> viewModel.syncAllSources()
            }
        },
    )
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ColumnScope.TvGuideChannelListBody(
    state: MainUiState,
    viewModel: DialbirdStore,
    listState: LazyListState,
    displayedChannels: List<ChannelEntity>,
    rowIndexById: Map<String, Int>,
    replayFilterResult: ReplayFilterResult?,
    showReplaysOnly: Boolean,
    hasResolvedProjectionKey: Boolean,
    targetChannelId: String?,
    playingPreviewChannelId: String?,
    currentlyPlayingChannelId: String?,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    isCompactKeyboardOpen: Boolean,
    hasOpenedChannelOptions: Boolean,
    targetFocusRequester: FocusRequester,
    favFilterFocusRequester: FocusRequester,
    onToggleFavorite: (ChannelEntity) -> Unit,
    allowListPreview: Boolean,
    onChooseReplay: (ChannelEntity, FocusRequester) -> Unit,
    onOpenChannelContext: (ChannelEntity, FocusRequester) -> Unit,
) {
    val listPreviewController = remember { ChannelListPreviewController() }
    val canShowListPreview = allowListPreview && GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide,
        surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    BindLazyListScrollPreviewEffect(
        listState = listState,
        channels = displayedChannels,
        canShowPreview = canShowListPreview,
        autoPreviewEnabled = state.autoPreviewInGuide,
        isTvDevice = state.isTvDevice,
        controller = listPreviewController,
        positions = rowIndexById,
    )
    // Until the first list is ready, a running preview would look like a channel that is not listed.
    if (hasResolvedProjectionKey && allowListPreview) ChannelListPreviewSection(
        state = state,
        viewModel = viewModel,
        previewableChannels = displayedChannels,
        targetChannelId = targetChannelId,
        nowSecState = nowSecState,
        activeTimeZone = activeTimeZone,
        isPhoneCompact = isPhoneCompact,
        controller = listPreviewController,
        onToggleFavorite = onToggleFavorite,
        onRestoreFocusAfterStop = {
            restoreChannelOrFallbackFocus(targetFocusRequester, favFilterFocusRequester)
        },
        positions = rowIndexById,
        modifier = Modifier.padding(bottom = 8.dp),
    )
    val rowLabels = rememberChannelGuideRowLabels()
    val listContent: @Composable () -> Unit = {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().focusRestorer(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            items(displayedChannels, key = { it.channelId }, contentType = { "channel_guide_row" }) { ch ->
                val progs = if (showReplaysOnly) {
                    replayFilterResult?.programsByChannelId?.get(ch.channelId).orEmpty()
                } else {
                    state.epgByChannelId[ch.channelId].orEmpty()
                }
                val verifiedBadge = state.verifiedStreamStats[ch.channelId]
                    ?.let(VerifiedStreamStatsFormatter::formatBadge)
                val rowFocus = if (ch.channelId == targetChannelId) targetFocusRequester else remember { FocusRequester() }
                ChannelGuideRow(
                    channel = ch,
                    // UI-P1-16: Consistent TV options pattern (Hold OK / MENU) across Grid and List.
                    showOptions = !state.isTvDevice,
                    programs = progs,
                    nowSecState = nowSecState,
                    activeTimeZone = activeTimeZone,
                    use24Hour = state.use24HourTime,
                    isPhoneCompact = isPhoneCompact,
                    isFavorite = ch.channelId in state.favoriteChannelIds,
                    isUnhealthy = ch.channelId in state.unhealthyChannelIds,
                    isPreviewing = playingPreviewChannelId == ch.channelId,
                    isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                    verifiedBadge = verifiedBadge,
                    labels = rowLabels,
                    cardFocusRequester = rowFocus,
                    replayList = showReplaysOnly,
                    onFocused = { if (allowListPreview) listPreviewController.onChannelFocused(ch.channelId) },
                    onPointerEnter = {
                        if (allowListPreview) listPreviewController.onChannelPointerEnter(
                            channelId = ch.channelId,
                            autoPreviewEnabled = state.autoPreviewInGuide,
                            isTvDevice = state.isTvDevice,
                            isScrollInProgress = listState.isScrollInProgress,
                        )
                    },
                    onToggleFavorite = { onToggleFavorite(ch) },
                    onLongClick = { onOpenChannelContext(ch, rowFocus) },
                    onClick = {
                        if (showReplaysOnly) {
                            if (progs.isNotEmpty()) onChooseReplay(ch, rowFocus)
                        } else {
                            listPreviewController.activateChannel(
                                channel = ch,
                                canShowPreview = canShowListPreview,
                                autoPreviewEnabled = state.autoPreviewInGuide,
                                currentPreviewChannelId = state.guidePreviewChannelId,
                                viewModel = viewModel,
                            )
                        }
                    },
                )
            }
        }
    }
    DialbirdPullToRefreshBox(
        isTvDevice = state.isTvDevice,
        sources = state.sources,
        isRefreshing = state.isSyncing,
        onRefresh = { viewModel.syncAllSources() },
        modifier = Modifier.weight(1f).fillMaxWidth(),
    ) { listContent() }
    if (state.isTvDevice && !hasOpenedChannelOptions) {
        Text(
            text = stringResource(Res.string.guide_tv_options_hint),
            color = DialbirdTextSubtle,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
internal fun BoxScope.TvGuideKeypadOverlay(
    keypadBuffer: String,
    isOverflow: Boolean,
) {
    if (keypadBuffer.isEmpty()) return
    val overlayColors = CinemaGlassDarkPalette
    Column(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .padding(18.dp)
            .clip(GuideBarShape)
            .background(overlayColors.overlayPanel)
            .border(CinemaTokens.BorderWidthSemantic, overlayColors.focusRing, GuideBarShape)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = keypadBuffer,
            color = if (isOverflow) overlayColors.overlayWarningText else overlayColors.overlayText,
            style = TabularTextStyle,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = stringResource(Res.string.guide_keypad_hint),
            color = overlayColors.overlayTextMuted,
            fontSize = 11.sp,
        )
    }
}

internal data class HeldGuideSourceNotice(
    val sourceId: String,
    val sourceName: String,
    val heldSummary: String,
    val lastSuccessEpochSec: Long,
)

/** T01: Collects enabled playlist and extra-EPG sources that currently have a held reduced guide feed. */
internal fun resolveHeldGuideNotices(state: MainUiState): List<HeldGuideSourceNotice> {
    if (state.guideHealthBySource.isEmpty()) return emptyList()
    val disabledIds = buildSet {
        state.sources.filterNot { it.enabled }.forEach { add(it.id) }
        state.extraEpgSources.filterNot { it.enabled }.forEach { ex ->
            add(ex.id)
            com.dialbird.app.data.ingest.GuideHealthStore.extraEpgKey(ex.id)?.let(::add)
        }
    }
    val namesById = buildMap {
        state.sources.forEach { put(it.id, it.name) }
        state.extraEpgSources.forEach { ex ->
            put(ex.id, ex.name)
            com.dialbird.app.data.ingest.GuideHealthStore.extraEpgKey(ex.id)?.let { put(it, ex.name) }
        }
    }
    return state.guideHealthBySource.values
        .asSequence()
        .filter { it.hasHeldGuideFeed && it.sourceId !in disabledIds }
        .map { entry ->
            val canonicalId = if (entry.sourceId.startsWith(com.dialbird.app.data.ingest.GuideHealthStore.EXTRA_EPG_KEY_PREFIX)) {
                entry.sourceId.removePrefix(com.dialbird.app.data.ingest.GuideHealthStore.EXTRA_EPG_KEY_PREFIX)
            } else {
                entry.sourceId
            }
            HeldGuideSourceNotice(
                sourceId = canonicalId,
                sourceName = entry.sourceName.ifBlank { namesById[entry.sourceId].orEmpty().ifBlank { canonicalId } },
                heldSummary = entry.heldGuideSummary,
                lastSuccessEpochSec = entry.lastGuideSuccessEpochSec,
            )
        }
        .toList()
}

/** Live Dispatcharr: Structured display values for guide schedule depth separate from raw import counts. */
internal data class GuideDepthDisplayValues(
    val onNowCount: Int,
    val hasImmediateNextCount: Int,
    val continuous24hCount: Int,
    val singleBlockStationCount: Int,
    val inferredEndCount: Int,
    val hasCaveats: Boolean,
)

internal fun resolveGuideDepthDisplay(metrics: GuideDepthMetrics): GuideDepthDisplayValues? {
    if (!metrics.hasAnyMetrics) return null
    val onNow = metrics.onNowCount.coerceAtLeast(0)
    val next = metrics.hasImmediateNextCount.coerceAtLeast(0)
    val cont24h = metrics.continuous24hCount.coerceAtLeast(0)
    val singleBlock = metrics.singleBlockStationCount.coerceAtLeast(0)
    val inferredEnd = metrics.inferredEndCount.coerceAtLeast(0)
    return GuideDepthDisplayValues(
        onNowCount = onNow,
        hasImmediateNextCount = next,
        continuous24hCount = cont24h,
        singleBlockStationCount = singleBlock,
        inferredEndCount = inferredEnd,
        hasCaveats = singleBlock > 0 || inferredEnd > 0,
    )
}

/** Live Dispatcharr: Separates missing upstream logo URLs from runtime artwork HTTP load failures. */
internal data class LogoDiagnosticsDisplayValues(
    val totalVisibleChannels: Int,
    val missingLogoUrlCount: Int,
    val logoLoadFailureCount: Int,
)

internal fun resolveLogoDiagnosticsDisplay(
    diagnostics: LogoDiagnosticsSummary,
    includeWhenZero: Boolean = false,
): LogoDiagnosticsDisplayValues? {
    val total = diagnostics.totalVisibleChannels.coerceAtLeast(0)
    val missing = diagnostics.missingLogoUrlCount.coerceAtLeast(0)
    val failed = diagnostics.logoLoadFailureCount.coerceAtLeast(0)
    if (!includeWhenZero && missing == 0 && failed == 0) return null
    if (includeWhenZero && total == 0 && missing == 0 && failed == 0) return null
    return LogoDiagnosticsDisplayValues(
        totalVisibleChannels = total,
        missingLogoUrlCount = missing,
        logoLoadFailureCount = failed,
    )
}

@Composable
internal fun GuideDepthAndLogoDiagnosticsLines(
    depthMetrics: GuideDepthMetrics,
    logoDiagnostics: LogoDiagnosticsSummary,
    includeZeroLogoDiagnostics: Boolean = false,
    fontSizeSp: Int = 11,
    textColor: Color = DialbirdTextSubtle,
    lineHeightSp: Int? = null,
) {
    val lineHeight = lineHeightSp?.sp ?: androidx.compose.ui.unit.TextUnit.Unspecified
    val depth = resolveGuideDepthDisplay(depthMetrics)
    if (depth != null) {
        Text(
            text = stringResource(
                Res.string.guide_health_depth_summary,
                depth.onNowCount,
                depth.hasImmediateNextCount,
                depth.continuous24hCount,
            ),
            color = textColor,
            style = TabularTextStyle,
            fontSize = fontSizeSp.sp,
            lineHeight = lineHeight,
        )
        if (depth.hasCaveats) {
            Text(
                text = stringResource(
                    Res.string.guide_health_depth_caveats,
                    depth.singleBlockStationCount,
                    depth.inferredEndCount,
                ),
                color = DialbirdGold,
                style = TabularTextStyle,
                fontSize = fontSizeSp.sp,
                lineHeight = lineHeight,
            )
        }
    }
    val logos = resolveLogoDiagnosticsDisplay(logoDiagnostics, includeWhenZero = includeZeroLogoDiagnostics)
    if (logos != null) {
        Text(
            text = stringResource(
                Res.string.guide_health_logo_diagnostics,
                logos.missingLogoUrlCount,
                logos.logoLoadFailureCount,
            ),
            color = if (logos.logoLoadFailureCount > 0) DialbirdRose else textColor,
            style = TabularTextStyle,
            fontSize = fontSizeSp.sp,
            lineHeight = lineHeight,
        )
    }
}

@Composable
internal fun guideHealthTitle(status: GuideHealthStatus): String = stringResource(
    when (status) {
        GuideHealthStatus.IMPORTING_GUIDE -> Res.string.guide_health_importing_title
        GuideHealthStatus.NO_GUIDE_CONFIGURED -> Res.string.guide_health_none_title
        GuideHealthStatus.GUIDE_STALE -> Res.string.guide_health_stale_title
        GuideHealthStatus.NO_CHANNELS_MATCHED -> Res.string.guide_health_unmatched_title
        GuideHealthStatus.HEALTHY -> Res.string.guide_health_importing_title
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GuideHealthBanner(
    health: GuideHealthSummary,
    isSyncing: Boolean,
    isTvDevice: Boolean,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    primaryActionFocusRequester: FocusRequester?,
    onNavigateUp: () -> Boolean,
    onNavigateDown: () -> Boolean,
    onSyncAll: () -> Unit,
    onRetryGuide: () -> Unit,
    onOpenSettings: () -> Unit,
    heldGuideNotices: List<HeldGuideSourceNotice> = emptyList(),
    onAcceptHeldGuideFeed: ((String) -> Unit)? = null,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val hasHeldFeed = health.hasHeldGuideFeed || heldGuideNotices.isNotEmpty()
    val heldSummaryText = heldGuideNotices.firstOrNull()?.heldSummary?.takeIf { it.isNotBlank() }
        ?: health.heldGuideSummary.trim()
    val borderColor = when {
        hasHeldFeed && !health.hasPlaylistSyncError -> DialbirdGold.copy(alpha = 0.78f)
        health.status == GuideHealthStatus.GUIDE_STALE -> DialbirdRose.copy(alpha = 0.7f)
        health.status == GuideHealthStatus.NO_CHANNELS_MATCHED ||
            health.status == GuideHealthStatus.NO_GUIDE_CONFIGURED -> DialbirdAccentText.copy(alpha = 0.7f)
        else -> DialbirdBorderSubtle
    }
    val titleColor = when {
        hasHeldFeed && !health.hasPlaylistSyncError -> DialbirdGold
        health.status == GuideHealthStatus.GUIDE_STALE -> DialbirdRose
        health.status == GuideHealthStatus.NO_CHANNELS_MATCHED ||
            health.status == GuideHealthStatus.NO_GUIDE_CONFIGURED -> DialbirdAccentText
        else -> DialbirdAccentText
    }
    val sourcesText = health.affectedSourceNames.joinToString(", ").ifBlank { "-" }
    val titleText = if (hasHeldFeed && !health.hasPlaylistSyncError) {
        stringResource(Res.string.guide_health_held_title)
    } else {
        guideHealthTitle(health.status)
    }
    val displayErrorText = when {
        health.sourceErrorLines.isNotEmpty() -> health.sourceErrorLines.joinToString("\n")
        health.errorSummary.isNotBlank() -> health.errorSummary
        else -> ""
    }
    val bodyText = when {
        hasHeldFeed && !health.hasPlaylistSyncError ->
            stringResource(Res.string.guide_health_held_body, heldSummaryText)
        health.status == GuideHealthStatus.IMPORTING_GUIDE ->
            stringResource(Res.string.guide_health_importing_body)
        health.status == GuideHealthStatus.NO_GUIDE_CONFIGURED ->
            stringResource(Res.string.guide_health_none_body)
        health.status == GuideHealthStatus.GUIDE_STALE ->
            when {
                health.horizonFrozen -> stringResource(Res.string.guide_health_frozen_body, sourcesText)
                health.hasPlaylistSyncError && displayErrorText.isNotEmpty() -> displayErrorText
                health.totalGuideProgramsKept == 0 && displayErrorText.isNotEmpty() -> displayErrorText
                health.totalGuideProgramsKept == 0 -> stringResource(Res.string.guide_health_none_body)
                displayErrorText.isNotEmpty() -> stringResource(Res.string.guide_health_stale_body, displayErrorText)
                else -> stringResource(Res.string.guide_health_stale_body_generic)
            }
        health.status == GuideHealthStatus.NO_CHANNELS_MATCHED ->
            stringResource(Res.string.guide_health_unmatched_body, sourcesText)
        else -> ""
    }
    val neverLabel = stringResource(Res.string.guide_health_never)
    val zoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val playlistTimeLabel = if (health.latestPlaylistSyncEpochSec > 0L) {
        LocaleFormatters.formatDateTimeWithZone(
            health.latestPlaylistSyncEpochSec * 1000L,
            zoneId,
            use24HourTime,
            activeLocale,
        )
    } else {
        neverLabel
    }
    val effectiveGuideSuccessSec = health.latestGuideSyncEpochSec.takeIf { it > 0L }
        ?: heldGuideNotices.maxOfOrNull { it.lastSuccessEpochSec }?.takeIf { it > 0L }
        ?: 0L
    val guideTimeLabel = if (effectiveGuideSuccessSec > 0L) {
        LocaleFormatters.formatDateTimeWithZone(
            effectiveGuideSuccessSec * 1000L,
            zoneId,
            use24HourTime,
            activeLocale,
        )
    } else {
        neverLabel
    }

    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GuideBarShape)
            .background(DialbirdCardSurface)
            .border(1.dp, borderColor, GuideBarShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        val details: @Composable (Modifier) -> Unit = { layout ->
            Column(modifier = layout, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(titleText, color = titleColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                if (bodyText.isNotEmpty()) {
                    Text(
                        text = bodyText,
                        color = if (health.hasPlaylistSyncError) DialbirdRose else DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = if (health.sourceErrorLines.isNotEmpty() || health.hasPlaylistSyncError) 4 else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (hasHeldFeed && health.hasPlaylistSyncError && heldSummaryText.isNotEmpty()) {
                    Text(
                        text = stringResource(Res.string.guide_health_held_body, heldSummaryText),
                        color = DialbirdGold,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (health.latestPlaylistSyncEpochSec > 0L || effectiveGuideSuccessSec > 0L) {
                    Text(
                        text = stringResource(Res.string.guide_health_times, playlistTimeLabel, guideTimeLabel),
                        color = DialbirdTextSubtle,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                }
                GuideDepthAndLogoDiagnosticsLines(
                    depthMetrics = health.depthMetrics,
                    logoDiagnostics = health.logoDiagnostics,
                )
            }
        }
        val actions: @Composable () -> Unit = {
            val syncFocus = primaryActionFocusRequester ?: remember { FocusRequester() }
            val settingsFocus = remember { FocusRequester() }
            val wrapped = remember(health.status, health.hasPlaylistSyncError, hasHeldFeed) { mutableStateOf(false) }
            val settingsFocused = remember(health.status, health.hasPlaylistSyncError, hasHeldFeed) { mutableStateOf(false) }
            FlowRow(
                modifier = Modifier
                    .focusGroup()
                    .onPreviewKeyEvent { ev ->
                        if (!isTvDevice || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        // Move between wrapped rows before leaving the banner.
                        val twoRows = !isSyncing && wrapped.value
                        when {
                            twoRows && settingsFocused.value && ev.isDpadUpKey() -> syncFocus.requestFocus()
                            twoRows && !settingsFocused.value && ev.isDpadDownKey() -> settingsFocus.requestFocus()
                            ev.isDpadUpKey() -> onNavigateUp()
                            ev.isDpadDownKey() -> onNavigateDown()
                            else -> false
                        }
                    },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (hasHeldFeed && onAcceptHeldGuideFeed != null) {
                    val acceptTargets = heldGuideNotices.ifEmpty {
                        listOf(
                            HeldGuideSourceNotice(
                                sourceId = health.affectedSourceNames.firstOrNull().orEmpty(),
                                sourceName = health.affectedSourceNames.firstOrNull().orEmpty(),
                                heldSummary = heldSummaryText,
                                lastSuccessEpochSec = effectiveGuideSuccessSec,
                            ),
                        )
                    }
                    acceptTargets.forEachIndexed { idx, notice ->
                        val acceptLabel = if (acceptTargets.size > 1 && notice.sourceName.isNotBlank()) {
                            "${stringResource(Res.string.guide_health_accept_reduced_btn)} · ${notice.sourceName}"
                        } else {
                            stringResource(Res.string.guide_health_accept_reduced_btn)
                        }
                        DialbirdActionPill(
                            label = acceptLabel,
                            selected = idx == 0 && !health.hasPlaylistSyncError,
                            accentTint = DialbirdGold,
                            enabled = !isSyncing,
                            focusRequester = if (idx == 0 && !health.hasPlaylistSyncError) syncFocus else null,
                            onClick = { onAcceptHeldGuideFeed(notice.sourceId) },
                        )
                    }
                }
                if (health.status == GuideHealthStatus.NO_GUIDE_CONFIGURED) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_health_settings_btn),
                        accentTint = DialbirdGold,
                        focusRequester = primaryActionFocusRequester,
                        onClick = onOpenSettings,
                    )
                } else if (health.status != GuideHealthStatus.IMPORTING_GUIDE) {
                    if (health.hasPlaylistSyncError) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_user_sync_now_btn),
                            selected = true,
                            accentTint = DialbirdGold,
                            enabled = !isSyncing,
                            focusRequester = if (!isSyncing) syncFocus else null,
                            onClick = onSyncAll,
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.guide_health_settings_btn),
                            modifier = Modifier.onPlaced { wrapped.value = it.positionInParent().y > 0f },
                            onPillFocusChanged = { settingsFocused.value = it },
                            focusRequester = if (isSyncing) primaryActionFocusRequester else settingsFocus,
                            onClick = onOpenSettings,
                        )
                    } else {
                        DialbirdActionPill(
                            label = stringResource(Res.string.guide_health_retry_btn),
                            selected = !hasHeldFeed,
                            accentTint = DialbirdGold,
                            enabled = !isSyncing,
                            focusRequester = if (!hasHeldFeed) primaryActionFocusRequester else null,
                            onClick = onRetryGuide,
                        )
                    }
                }
            }
        }
        if (maxWidth < 560.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                details(Modifier.fillMaxWidth())
                actions()
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                details(Modifier.weight(1f))
                actions()
            }
        }
    }
}
