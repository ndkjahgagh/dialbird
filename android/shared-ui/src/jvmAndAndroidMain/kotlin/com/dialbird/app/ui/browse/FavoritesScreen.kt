package com.dialbird.app.ui.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.SnapshotKey
import com.dialbird.app.ui.guide.ChannelGuideRow
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import com.dialbird.app.ui.guide.RestoreChannelFocusEffect
import com.dialbird.app.ui.guide.rememberChannelGuideRowLabels
import com.dialbird.app.ui.guide.restoreChannelOrFallbackFocus
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.theme.rememberShimmerProgress
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun FavoritesScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val allChannels = state.visibleChannels
    // AND-PERF-3: O(|recents| + |favorites|) lookup via pre-indexed visiblePositions instead of scanning 20k channels.
    val wantedById = remember(viewModel, SnapshotKey(allChannels), state.recentChannelIds, state.favoriteOrderIds, SnapshotKey(state.favoriteChannelIds)) {
        val wantedIds = HashSet<String>(
            state.recentChannelIds.size + state.favoriteOrderIds.size + state.favoriteChannelIds.size,
        )
        wantedIds.addAll(state.recentChannelIds)
        wantedIds.addAll(state.favoriteOrderIds)
        wantedIds.addAll(state.favoriteChannelIds)
        if (wantedIds.isEmpty()) {
            emptyMap()
        } else {
            val positions = viewModel.visiblePositions(allChannels)
            val found = HashMap<String, ChannelEntity>(wantedIds.size * 2)
            if (positions.size == allChannels.size) {
                for (id in wantedIds) {
                    positions[id]?.let(allChannels::getOrNull)?.let { found[id] = it }
                }
            } else {
                for (ch in allChannels) {
                    if (ch.channelId in wantedIds) {
                        found[ch.channelId] = ch
                    }
                }
            }
            found
        }
    }
    val recentChannels = remember(state.recentChannelIds, wantedById) {
        state.recentChannelIds.mapNotNull { wantedById[it] }.take(12)
    }
    val allFavorites = remember(wantedById, state.favoriteOrderIds, state.favoriteChannelIds) {
        val ordered = state.favoriteOrderIds.mapNotNull { wantedById[it] }
        val seen = ordered.mapTo(HashSet(ordered.size * 2)) { it.channelId }
        val extra = state.favoriteChannelIds
            .asSequence()
            .filter { it !in seen }
            .mapNotNull { wantedById[it] }
            .toList()
        ordered + extra
    }
    val favoriteChannels = remember(allFavorites, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) allFavorites
        else allFavorites.filterNot { it.channelId in state.unhealthyChannelIds }
    }
    val orderedFavoriteIds = remember(favoriteChannels) { favoriteChannels.map { it.channelId } }

    var reorderMode by remember { mutableStateOf(false) }
    LaunchedEffect(favoriteChannels.size, state.isMutationRestricted) {
        if (state.isMutationRestricted || favoriteChannels.size < 2) reorderMode = false
    }
    var reorderFocusTarget by remember { mutableStateOf<ReorderFocusTarget?>(null) }
    val reorderFocusRequester = remember { FocusRequester() }
    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    val contextFocusRestore = rememberTvFocusRestoreScope()
    val listState = rememberLazyListState()
    val searchBtnFocusRequester = remember { FocusRequester() }
    LaunchedEffect(state.isMutationRestricted, SnapshotKey(state.visibleChannels)) {
        val cId = contextChannel?.channelId ?: return@LaunchedEffect
        if (cId !in viewModel.visiblePositions(state.visibleChannels)) contextChannel = null
    }
    BindReorderFocusEffect(
        orderedKeys = orderedFavoriteIds,
        target = reorderFocusTarget,
        focusRequester = reorderFocusRequester,
        enabled = reorderMode,
        fallback = searchBtnFocusRequester,
        reveal = { index -> listState.revealReorderedRow(index, "fav_${orderedFavoriteIds[index]}") },
        onConsumed = { reorderFocusTarget = null },
    )
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val targetChannelId = remember(state.lastReturnedChannelId, favoriteChannels) {
        state.lastReturnedChannelId?.takeIf { id -> favoriteChannels.any { it.channelId == id } }
            ?: favoriteChannels.firstOrNull()?.channelId
    }
    val targetListIndex = remember(targetChannelId, favoriteChannels) {
        if (targetChannelId != null) favoriteChannels.indexOfFirst { it.channelId == targetChannelId } else -1
    }
    val targetFocusRequester = remember { FocusRequester() }
    val favPreviewController = remember { ChannelListPreviewController() }
    val previewableFavorites = remember(favoriteChannels, recentChannels) {
        (favoriteChannels + recentChannels).distinctBy { it.channelId }
    }
    val density = LocalDensity.current
    var availableHeight by remember(density) { mutableStateOf(0.dp) }
    var toolbarHeight by remember(density) { mutableStateOf(0.dp) }
    var recentHeight by remember(density) { mutableStateOf(0.dp) }
    val afterTools = availableHeight - toolbarHeight
    val allowShelves = toolbarHeight > 0.dp && afterTools >= browsePreviewBudget(density.fontScale)
    val showRecent = !reorderMode && allowShelves && recentChannels.isNotEmpty()
    val allowPreview = !reorderMode && allowShelves && (!showRecent ||
        (recentHeight > 0.dp && afterTools - recentHeight - 10.dp >= browsePreviewBudget(density.fontScale)))
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val canShowFavPreview = allowPreview && GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide,
        surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isReorderMode = reorderMode,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    val currentlyPlayingChannelId = when {
        state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeChannelId.isNotBlank() -> state.singlePlayer.activeChannelId
        !state.guidePreviewChannelId.isNullOrBlank() -> state.guidePreviewChannelId
        else -> null
    }
    BindLazyListScrollPreviewEffect(
        listState = listState,
        channels = favoriteChannels,
        canShowPreview = canShowFavPreview,
        autoPreviewEnabled = state.autoPreviewInGuide,
        isTvDevice = state.isTvDevice,
        controller = favPreviewController,
    )

    // UI-SH-P1-07: Restore TV focus to the specific row whose context menu opened, with visible fallback.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null,
        restoreTargetProvider = {
            contextFocusRestore.restoreTarget()
                ?: if (targetChannelId != null) targetFocusRequester else searchBtnFocusRequester
        },
        fallbackTarget = searchBtnFocusRequester,
        enabled = state.isTvDevice,
    )

    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore,
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = targetListIndex,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = searchBtnFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
    )

    val rowLabels = rememberChannelGuideRowLabels()
    val favContent: @Composable () -> Unit = {
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val palette = LocalDialbirdColors.current
        Column(modifier = Modifier.fillMaxSize().onSizeChanged { availableHeight = with(density) { it.height.toDp() } }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (showRecent) {
                Column(
                    modifier = Modifier.fillMaxWidth().onSizeChanged { recentHeight = with(density) { it.height.toDp() } },
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        stringResource(Res.string.browse_recently_watched),
                        color = DialbirdWhite,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    LazyRow(
                        modifier = Modifier.focusRestorer(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(recentChannels, key = { "rec_${it.channelId}" }, contentType = { "recent_channel" }) { ch ->
                            val recProgs = state.epgByChannelId[ch.channelId].orEmpty()
                            val recNowProg by remember(recProgs, nowSecState) {
                                derivedStateOf { EpgSelectionPolicy.selectCurrentAndNext(recProgs, nowSecState.value).first }
                            }
                            val recSub = recNowProg?.title?.takeIf { it.isNotBlank() } ?: DialbirdStringMappers.localizedBucketLabel(ch.bucket)
                            val recPreviewing = state.guidePreviewChannelId == ch.channelId
                            val isTvNow = LocalIsTvDevice.current
                            val recFocus = contextFocusRestore.rememberRequester("rec_${ch.channelId}")
                            DialbirdDoubleRingCard(
                                modifier = Modifier
                                    .focusRequester(recFocus)
                                    .then(
                                        if (!isTvNow && state.autoPreviewInGuide && !reorderMode) {
                                            Modifier.pointerInput(ch.channelId, state.autoPreviewInGuide, reorderMode) {
                                                awaitPointerEventScope {
                                                    while (true) {
                                                        val ev = awaitPointerEvent()
                                                        if (ev.type == PointerEventType.Enter) {
                                                            favPreviewController.onChannelPointerEnter(
                                                                channelId = ch.channelId,
                                                                autoPreviewEnabled = state.autoPreviewInGuide,
                                                                isTvDevice = isTvNow,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        } else {
                                            Modifier
                                        },
                                    ),
                                onFocused = { favPreviewController.onChannelFocused(ch.channelId) },
                                onLongClick = {
                                    contextFocusRestore.mark("rec_${ch.channelId}")
                                    contextChannel = ch
                                },
                                onClick = {
                                    favPreviewController.activateChannel(
                                        channel = ch,
                                        canShowPreview = canShowFavPreview,
                                        autoPreviewEnabled = state.autoPreviewInGuide,
                                        currentPreviewChannelId = state.guidePreviewChannelId,
                                        viewModel = viewModel,
                                    )
                                },
                            ) {
                                val previewRailColor = palette.liveGreen
                                Row(
                                    modifier = Modifier
                                        .widthIn(min = 176.dp, max = 248.dp)
                                        .drawBehind {
                                            if (recPreviewing) {
                                                val rw = 3.dp.toPx()
                                                val rx = if (isRtl) size.width - rw else 0f
                                                drawRect(previewRailColor, Offset(rx, 0f), Size(rw, size.height))
                                            }
                                            val prog = recNowProg
                                            if (prog != null && prog.endEpochSec > prog.startEpochSec) {
                                                val dur = (prog.endEpochSec - prog.startEpochSec).coerceAtLeast(1L).toFloat()
                                                val frac = ((nowSecState.value - prog.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                                val barH = 2.dp.toPx()
                                                val y = size.height - barH
                                                drawRect(palette.cardDivider.copy(alpha = 0.65f), Offset(0f, y), Size(size.width, barH))
                                                val fw = size.width * frac
                                                drawRect(palette.accentText, Offset(0f, y), Size(fw, barH))
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    ChannelBadgeOrLogo(channel = ch, size = 32.dp)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = viewModel.resolveDisplayChannelTitle(ch, state),
                                            color = if (recPreviewing) DialbirdAccentText else DialbirdWhite,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(recSub, color = DialbirdTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth().onSizeChanged { toolbarHeight = with(density) { it.height.toDp() } },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(Res.string.browse_saved_channels_count, favoriteChannels.size),
                    color = DialbirdAccentText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.CenterVertically).semantics { heading() },
                )
                FlowRow(
                    modifier = Modifier.align(Alignment.CenterVertically),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!state.isMutationRestricted && favoriteChannels.size > 1) {
                        DialbirdActionPill(
                            label = stringResource(if (reorderMode) Res.string.common_done else Res.string.browse_reorder),
                            selected = reorderMode,
                            accentTint = DialbirdGold,
                            onClick = { reorderMode = !reorderMode },
                        )
                    }
                    val isTv = LocalIsTvDevice.current
                    if (!(isTv && state.hasLoadedCatalog && favoriteChannels.isEmpty() && allFavorites.isEmpty())) {
                        DialbirdActionPill(
                            label = stringResource(if (isTv) Res.string.common_browse_tv_guide else Res.string.browse_channels_btn),
                            accentTint = DialbirdGold,
                            focusRequester = searchBtnFocusRequester,
                            onClick = { viewModel.selectSection(if (isTv) NavSection.TV_GUIDE else NavSection.ALL_CHANNELS) },
                        )
                    }
                }
            }

            if (toolbarHeight > 0.dp) ChannelListPreviewSection(
                layoutAllowsPreview = allowPreview,
                state = state,
                viewModel = viewModel,
                previewableChannels = previewableFavorites,
                defaultBannerChannels = favoriteChannels.ifEmpty { recentChannels },
                targetChannelId = targetChannelId,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
                controller = favPreviewController,
                onToggleFavorite = { favCh ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    viewModel.toggleFavorite(favCh.channelId, favCh.title)
                },
                isReorderMode = reorderMode,
                onRestoreFocusAfterStop = {
                    restoreChannelOrFallbackFocus(targetFocusRequester, searchBtnFocusRequester)
                },
            )

            if (!state.hasLoadedCatalog && favoriteChannels.isEmpty()) {
                val shimmer = rememberShimmerProgress()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(5) {
                        DialbirdShimmerBox(
                            modifier = Modifier.fillMaxWidth().height(64.dp),
                            cornerRadius = 10.dp,
                            progress = shimmer,
                        )
                    }
                }
            } else if (favoriteChannels.isEmpty() && allFavorites.isNotEmpty()) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.favorites_hidden_count, allFavorites.size),
                    body = stringResource(Res.string.guide_offline_hidden, allFavorites.size),
                    actionLabel = stringResource(Res.string.common_show),
                    onAction = { viewModel.setShowUnhealthyFeeds(true) },
                )
            } else if (favoriteChannels.isEmpty()) {
                val isTv = LocalIsTvDevice.current
                DialbirdInfoCard(
                    title = stringResource(Res.string.guide_no_favorites_title),
                    body = stringResource(Res.string.browse_no_favorites_body),
                    actionLabel = stringResource(Res.string.common_browse_tv_guide),
                    actionFocusRequester = if (isTv) searchBtnFocusRequester else null,
                    onAction = { viewModel.selectSection(NavSection.TV_GUIDE) },
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.focusRestorer(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(favoriteChannels, key = { _, ch -> "fav_${ch.channelId}" }, contentType = { _, _ -> "channel_guide_row" }) { idx, ch ->
                        val progs = state.epgByChannelId[ch.channelId].orEmpty()
                        val verifiedBadge = state.verifiedStreamStats[ch.channelId]
                            ?.let(VerifiedStreamStatsFormatter::formatBadge)
                        val rowFocus = if (ch.channelId == targetChannelId) {
                            targetFocusRequester
                        } else {
                            contextFocusRestore.rememberRequester("fav_${ch.channelId}")
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (reorderMode) {
                                Box(
                                    modifier = Modifier
                                        .widthIn(min = 28.dp)
                                        .heightIn(min = 28.dp)
                                        .clip(BrowseDialogRowShape)
                                        .background(DialbirdCardSurface)
                                        .border(1.dp, DialbirdBorderSubtle, BrowseDialogRowShape)
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "${idx + 1}",
                                        color = DialbirdAccentText,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                    )
                                }
                                Text(
                                    text = viewModel.resolveDisplayChannelTitle(ch, state),
                                    modifier = Modifier.weight(1f),
                                    color = DialbirdWhite,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else ChannelGuideRow(
                                channel = ch,
                                showOptions = !state.isTvDevice,
                                modifier = Modifier.weight(1f),
                                programs = progs,
                                nowSecState = nowSecState,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                isPhoneCompact = isPhoneCompact,
                                isFavorite = true,
                                isUnhealthy = ch.channelId in state.unhealthyChannelIds,
                                isPreviewing = state.guidePreviewChannelId == ch.channelId,
                                isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                                verifiedBadge = verifiedBadge,
                                labels = rowLabels,
                                cardFocusRequester = rowFocus,
                                onFocused = { favPreviewController.onChannelFocused(ch.channelId) },
                                onPointerEnter = {
                                    favPreviewController.onChannelPointerEnter(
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
                                    contextFocusRestore.record(rowFocus)
                                    contextChannel = ch
                                },
                                onClick = {
                                    favPreviewController.activateChannel(
                                        channel = ch,
                                        canShowPreview = canShowFavPreview,
                                        autoPreviewEnabled = state.autoPreviewInGuide,
                                        currentPreviewChannelId = state.guidePreviewChannelId,
                                        viewModel = viewModel,
                                    )
                                },
                            )
                            if (reorderMode) {
                                val moveUpDesc = stringResource(Res.string.a11y_move_up, ch.title)
                                val moveDownDesc = stringResource(Res.string.a11y_move_down, ch.title)
                                val canUp = idx > 0
                                val canDown = idx < favoriteChannels.lastIndex
                                val focusDir = reorderFocusTarget?.takeIf { it.itemKey == ch.channelId }?.direction
                                val upReq = if (focusDir != null && ((focusDir < 0 && canUp) || (focusDir > 0 && !canDown && canUp))) reorderFocusRequester else null
                                val downReq = if (focusDir != null && ((focusDir > 0 && canDown) || (focusDir < 0 && !canUp && canDown))) reorderFocusRequester else null
                                val moveButtons: @Composable () -> Unit = {
                                    DialbirdActionPill(
                                        label = "↑",
                                        enabled = canUp,
                                        focusRequester = upReq,
                                        maxLines = 1,
                                        contentDescription = moveUpDesc,
                                    ) {
                                        reorderFocusTarget = ReorderFocusTarget(ch.channelId, -1, idx)
                                        viewModel.moveFavoriteOrder(ch.channelId, -1)
                                    }
                                    DialbirdActionPill(
                                        label = "↓",
                                        enabled = canDown,
                                        focusRequester = downReq,
                                        maxLines = 1,
                                        contentDescription = moveDownDesc,
                                    ) {
                                        reorderFocusTarget = ReorderFocusTarget(ch.channelId, 1, idx)
                                        viewModel.moveFavoriteOrder(ch.channelId, 1)
                                    }
                                }
                                if (isPhoneCompact) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) { moveButtons() }
                                } else {
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { moveButtons() }
                                }
                            }
                        }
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
    ) { favContent() }

    contextChannel?.let { ch ->
        BrowseChannelContextMenuHost(
            channel = ch,
            state = state,
            viewModel = viewModel,
            onDismiss = { contextChannel = null },
        )
    }
}
