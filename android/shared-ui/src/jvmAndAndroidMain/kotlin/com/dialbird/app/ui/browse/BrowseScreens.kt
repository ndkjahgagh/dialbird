package com.dialbird.app.ui.browse

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalCastChannel
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.isFKey
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import com.dialbird.app.ui.guide.ChannelGuideRow
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import com.dialbird.app.ui.guide.ProgramDetailDialog
import com.dialbird.app.ui.guide.RestoreChannelFocusEffect
import com.dialbird.app.ui.guide.restoreChannelOrFallbackFocus
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.LocalIsTvDevice
import androidx.compose.ui.focus.onFocusChanged
import com.dialbird.app.ui.theme.ChannelContextMenuDialog
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.dialbirdSwitchColors
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
fun FavoritesScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val platformUi = LocalDialbirdPlatformUi.current
    val haptic = LocalHapticFeedback.current
    val allChannels = state.visibleChannels
    val byId = remember(allChannels) { allChannels.associateBy { it.channelId } }
    val recentChannels = remember(state.recentChannelIds, byId) {
        state.recentChannelIds.mapNotNull { byId[it] }.take(12)
    }
    val allFavorites = remember(allChannels, state.favoriteOrderIds, state.favoriteChannelIds) {
        val ordered = state.favoriteOrderIds.mapNotNull { byId[it] }
        val seen = ordered.map { it.channelId }.toSet()
        val extra = ChannelDirectoryPolicy.resolveFavoriteChannels(allChannels, state.favoriteChannelIds)
            .filterNot { it.channelId in seen }
        ordered + extra
    }
    val favoriteChannels = remember(allFavorites, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) allFavorites
        else allFavorites.filterNot { it.channelId in state.unhealthyChannelIds }
    }

    var reorderMode by remember { mutableStateOf(false) }
    var reorderFocusTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
    val reorderFocusRequester = remember { FocusRequester() }
    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    val listState = rememberLazyListState()
    androidx.compose.runtime.LaunchedEffect(state.isMutationRestricted, state.visibleChannels) {
        val cId = contextChannel?.channelId ?: return@LaunchedEffect
        if (state.visibleChannels.none { it.channelId == cId }) contextChannel = null
    }
    androidx.compose.runtime.LaunchedEffect(favoriteChannels, reorderFocusTarget) {
        if (reorderFocusTarget != null && reorderMode) {
            kotlinx.coroutines.delay(24L)
            runCatching { reorderFocusRequester.requestFocus() }
            reorderFocusTarget = null
        }
    }
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val targetChannelId = remember(state.lastReturnedChannelId, favoriteChannels) {
        state.lastReturnedChannelId?.takeIf { id -> favoriteChannels.any { it.channelId == id } }
            ?: favoriteChannels.firstOrNull()?.channelId
    }
    val targetListIndex = remember(targetChannelId, favoriteChannels) {
        if (targetChannelId != null) favoriteChannels.indexOfFirst { it.channelId == targetChannelId } else -1
    }
    val targetFocusRequester = remember { FocusRequester() }
    val searchBtnFocusRequester = remember { FocusRequester() }
    val favPreviewController = remember { ChannelListPreviewController() }
    val previewableFavorites = remember(favoriteChannels, recentChannels) {
        (favoriteChannels + recentChannels).distinctBy { it.channelId }
    }
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val canShowFavPreview = GuideAutoPreviewPolicy.canShowInlinePreview(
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

    // UI-P0-13: Restore TV focus after closing ChannelContextMenuDialog.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null,
        restoreTarget = if (targetChannelId != null) targetFocusRequester else searchBtnFocusRequester,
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

    val favContent: @Composable () -> Unit = {
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val palette = LocalDialbirdColors.current
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (recentChannels.isNotEmpty()) {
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
                        DialbirdDoubleRingCard(
                            modifier = if (!isTvNow && state.autoPreviewInGuide && !reorderMode) {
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
                            onFocused = { favPreviewController.onChannelFocused(ch.channelId) },
                            onLongClick = { contextChannel = ch },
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
                                            val fx = if (isRtl) size.width - fw else 0f
                                            drawRect(palette.accentText, Offset(fx, y), Size(fw, barH))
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
                                        color = if (recPreviewing) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdWhite,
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

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(Res.string.browse_saved_channels_count, favoriteChannels.size),
                    color = com.dialbird.app.ui.theme.DialbirdAccentText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.CenterVertically).semantics { heading() },
                )
                Row(
                    modifier = Modifier.align(Alignment.CenterVertically),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (favoriteChannels.size > 1) {
                        DialbirdActionPill(
                            label = stringResource(if (reorderMode) Res.string.common_done else Res.string.browse_reorder),
                            selected = reorderMode,
                            accentTint = DialbirdGold,
                            onClick = { reorderMode = !reorderMode },
                        )
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.browse_channels_btn),
                        accentTint = DialbirdGold,
                        focusRequester = searchBtnFocusRequester,
                        onClick = { viewModel.selectSection(NavSection.ALL_CHANNELS) },
                    )
                }
            }

            ChannelListPreviewSection(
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
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(5) {
                        com.dialbird.app.ui.theme.DialbirdShimmerBox(modifier = Modifier.fillMaxWidth().height(64.dp), cornerRadius = 10.dp)
                    }
                }
            } else if (favoriteChannels.isEmpty()) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.guide_no_favorites_title),
                    body = stringResource(Res.string.browse_no_favorites_body),
                    actionLabel = stringResource(Res.string.common_browse_tv_guide),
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (reorderMode) {
                                Box(
                                    modifier = Modifier
                                        .width(28.dp)
                                        .height(28.dp)
                                        .clip(BrowseDialogRowShape)
                                        .background(DialbirdCardSurface)
                                        .border(1.dp, DialbirdBorderSubtle, BrowseDialogRowShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "${idx + 1}",
                                        color = com.dialbird.app.ui.theme.DialbirdAccentText,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                    )
                                }
                            }
                            ChannelGuideRow(
                                channel = ch,
                                showOptions = !state.isTvDevice && !reorderMode,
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
                                cardFocusRequester = if (ch.channelId == targetChannelId) targetFocusRequester else null,
                                onFocused = { favPreviewController.onChannelFocused(ch.channelId) },
                                onPointerEnter = if (reorderMode) null else ({
                                    favPreviewController.onChannelPointerEnter(
                                        channelId = ch.channelId,
                                        autoPreviewEnabled = state.autoPreviewInGuide,
                                        isTvDevice = state.isTvDevice,
                                        isScrollInProgress = listState.isScrollInProgress,
                                    )
                                }),
                                onToggleFavorite = if (reorderMode) null else ({
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.toggleFavorite(ch.channelId, ch.title)
                                }),
                                onLongClick = if (reorderMode) null else ({ contextChannel = ch }),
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
                                val focusDir = reorderFocusTarget?.takeIf { it.first == ch.channelId }?.second
                                val upReq = if (focusDir != null && ((focusDir < 0 && canUp) || (focusDir > 0 && !canDown && canUp))) reorderFocusRequester else null
                                val downReq = if (focusDir != null && ((focusDir > 0 && canDown) || (focusDir < 0 && !canUp && canDown))) reorderFocusRequester else null
                                val moveButtons: @Composable () -> Unit = {
                                    // UI-P1-05: Pass contentDescription to DialbirdActionPill so TalkBack doesn't double-read "Upwards arrow".
                                    DialbirdActionPill(
                                        label = "↑",
                                        enabled = canUp,
                                        focusRequester = upReq,
                                        maxLines = 1,
                                        contentDescription = moveUpDesc,
                                    ) {
                                        reorderFocusTarget = ch.channelId to -1
                                        viewModel.moveFavoriteOrder(ch.channelId, -1)
                                    }
                                    DialbirdActionPill(
                                        label = "↓",
                                        enabled = canDown,
                                        focusRequester = downReq,
                                        maxLines = 1,
                                        contentDescription = moveDownDesc,
                                    ) {
                                        reorderFocusTarget = ch.channelId to 1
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
    // UI-P3-05: Handheld Pull-to-Refresh triggers manual sync.
    if (!state.isTvDevice && state.sources.any { it.enabled }) {
        PullToRefreshBox(
            isRefreshing = state.isSyncing,
            onRefresh = { viewModel.syncAllSources() },
            modifier = Modifier.fillMaxSize(),
        ) { favContent() }
    } else {
        favContent()
    }

    contextChannel?.let { ch ->
        val chPref = state.channelPrefs[ch.channelId]
        val castChannel = LocalCastChannel.current
        val restricted = state.isMutationRestricted
        ChannelContextMenuDialog(
            channel = ch,
            isFavorite = ch.channelId in state.favoriteChannelIds,
            pref = chPref,
            hasAcknowledgedExternalWarning = viewModel.hasAcknowledgedExternalPlayerWarning(),
            onAcknowledgeExternalWarning = { viewModel.acknowledgeExternalPlayerWarning() },
            onToggleFavorite = { viewModel.toggleFavorite(ch.channelId, ch.title) },
            onToggleHidden = if (restricted) null else ({
                val curHidden = chPref?.hidden == true
                viewModel.setChannelHidden(ch.channelId, !curHidden, ch.title)
            }),
            onSetDecoderOverride = { mode -> viewModel.setChannelDecoderOverride(ch.channelId, mode) },
            onSetEpgOffset = { offset -> viewModel.setChannelEpgOffset(ch.channelId, offset) },
            onSetAudioModeOverride = { mode -> viewModel.setChannelAudioModeOverride(ch.channelId, mode) },
            onSetAudioOffsetMs = { offsetMs -> viewModel.setChannelAudioOffsetMs(ch.channelId, offsetMs) },
            onSetCustomEpgTvgId = if (restricted) null else ({ tvgId -> viewModel.setChannelCustomEpgTvgId(ch.channelId, tvgId) }),
            currentCustomTitle = chPref?.customTitle,
            onRenameChannel = if (restricted) null else ({ customTitle -> viewModel.renameChannel(ch.channelId, customTitle) }),
            currentCustomGroup = chPref?.customGroup,
            availableCustomGroups = state.availableCustomGroups,
            onAssignCustomGroup = if (restricted) null else ({ customGroup -> viewModel.assignChannelCustomGroup(ch.channelId, customGroup) }),
            onSearchEpgChannels = if (restricted) null else ({ query -> viewModel.searchEpgChannels(query) }),
            backupCandidates = if (restricted) emptyList() else state.allEnabledChannels,
            backupSources = if (restricted) emptyList() else state.sources,
            grouping = state.channelGrouping,
            onEditGrouping = if (restricted || state.channelGroupingProfileId != state.activeProfile.id) null
                else ({ edit -> viewModel.editChannelGrouping(state.activeProfile.id, edit) }),
            onSetBackupChannelId = if (restricted) null else ({ backupId -> viewModel.setChannelBackupChannelId(ch.channelId, backupId) }),
            onCastChannel = if (!restricted && !state.effectiveParentRules.restricted && !state.isTvDevice && state.cast.isSupported && castChannel != null) ({ castChannel(ch) }) else null,
            onOpenExternal = if (restricted || state.effectiveParentRules.restricted) null else ({ platformUi.openChannelInExternalPlayer(viewModel, ch) }),
            onDismiss = { contextChannel = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AllChannelsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val platformUi = LocalDialbirdPlatformUi.current
    val haptic = LocalHapticFeedback.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    var showGroupsDialog by remember { mutableStateOf(false) }
    var reorderGroupName by remember { mutableStateOf<String?>(null) }
    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    var selectedEpgHit by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var recordingEpgHit by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var searchEditTrigger by remember { mutableIntStateOf(0) }
    val groupsBtnFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(state.isMutationRestricted, state.visibleChannels) {
        if (state.isMutationRestricted) {
            showGroupsDialog = false
            reorderGroupName = null
        }
        val cId = contextChannel?.channelId
        val dId = selectedEpgHit?.first?.channelId
        val rId = recordingEpgHit?.first?.channelId
        if (cId != null && state.visibleChannels.none { it.channelId == cId }) contextChannel = null
        if (dId != null && state.visibleChannels.none { it.channelId == dId }) selectedEpgHit = null
        if (rId != null && state.visibleChannels.none { it.channelId == rId }) recordingEpgHit = null
    }

    val baseChannels = remember(state.visibleChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) state.visibleChannels
        else state.visibleChannels.filterNot { it.channelId in state.unhealthyChannelIds }
    }
    val trimmedQuery = state.directorySearchQuery.trim()
    val canFilterInitialSync = baseChannels.size <= 5_000 || trimmedQuery.isEmpty()
    val filterKey = remember(
        baseChannels,
        state.directorySearchQuery,
        state.ftsSearchChannelIds,
        state.favoriteChannelIds,
        state.directoryFavoritesOnly,
    ) {
        DirectoryFilterKey(
            baseChannels = baseChannels,
            query = state.directorySearchQuery,
            ftsSearchChannelIds = state.ftsSearchChannelIds,
            favoriteIds = state.favoriteChannelIds,
            favoritesOnly = state.directoryFavoritesOnly,
        )
    }
    val filterState by produceState<Pair<List<ChannelEntity>, DirectoryFilterKey?>>(
        initialValue = if (canFilterInitialSync) {
            val initialList = if (trimmedQuery.isEmpty() && !state.directoryFavoritesOnly) {
                baseChannels
            } else {
                filterDirectoryChannels(
                    baseChannels = baseChannels,
                    query = state.directorySearchQuery,
                    ftsSearchChannelIds = state.ftsSearchChannelIds,
                    favoriteIds = state.favoriteChannelIds,
                    favoritesOnly = state.directoryFavoritesOnly,
                )
            }
            initialList to filterKey
        } else {
            emptyList<ChannelEntity>() to null
        },
        filterKey,
    ) {
        val q = filterKey.query.trim()
        val ftsSet = filterKey.ftsSearchChannelIds
        if (q.isEmpty() && !filterKey.favoritesOnly) {
            value = filterKey.baseChannels to filterKey
            return@produceState
        }
        if (value.second == filterKey) {
            return@produceState
        }
        if (q.isNotEmpty()) {
            delay(90L)
        }
        val result = withContext(Dispatchers.Default) {
            filterDirectoryChannels(
                baseChannels = filterKey.baseChannels,
                query = filterKey.query,
                ftsSearchChannelIds = ftsSet,
                favoriteIds = filterKey.favoriteIds,
                favoritesOnly = filterKey.favoritesOnly,
            )
        }
        value = result to filterKey
    }
    val filtered = filterState.first
    val isFilteringInFlight = filterState.second != filterKey

    val listState = rememberLazyGridState()
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val targetChannelId = remember(state.lastReturnedChannelId, filtered) {
        state.lastReturnedChannelId?.takeIf { id -> filtered.any { it.channelId == id } }
            ?: filtered.firstOrNull()?.channelId
    }
    val targetListIndex = remember(targetChannelId, filtered) {
        if (targetChannelId != null) filtered.indexOfFirst { it.channelId == targetChannelId } else -1
    }
    val targetFocusRequester = remember { FocusRequester() }
    val filterPillFocusRequester = remember { FocusRequester() }
    val allPreviewController = remember { ChannelListPreviewController() }
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val canShowAllPreview = GuideAutoPreviewPolicy.canShowInlinePreview(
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
    )

    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore,
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = targetListIndex,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = filterPillFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
        deferRestore = isFilteringInFlight,
    )

    val searchFocus = remember { FocusRequester() }

    // UI-P0-13: Restore TV focus after closing Groups, Context Menu, or Program Detail modals.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = showGroupsDialog,
        restoreTarget = groupsBtnFocus,
        enabled = state.isTvDevice,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null || selectedEpgHit != null || recordingEpgHit != null,
        restoreTarget = if (targetChannelId != null) targetFocusRequester else filterPillFocusRequester,
        enabled = state.isTvDevice,
    )

    val allContent: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxSize().onPreviewKeyEvent {
            // UI-P1-10: Ctrl+F focuses search AND enters TV Edit Mode directly.
            if (it.type == KeyEventType.KeyDown && it.isCtrlPressed && it.isFKey()) {
                runCatching { searchFocus.requestFocus() }
                searchEditTrigger++
                true
            } else false
        }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val voiceSearchChannelsDesc = stringResource(Res.string.a11y_voice_search_channels)
            val voiceSearchChannelsPrompt = stringResource(Res.string.browse_search_channels_and_shows)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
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
                // UI-P1-18: Provide one-tap / one-OK Clear button for search query (critical on TV remotes).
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
                    onClick = { viewModel.setDirectoryFavoritesOnly(!state.directoryFavoritesOnly) },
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

            if (state.directorySearchQuery.isNotBlank() && state.epgSearchResults.isNotEmpty()) {
                Text(
                    text = stringResource(Res.string.browse_matching_shows),
                    color = com.dialbird.app.ui.theme.DialbirdAccentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                LazyRow(
                    modifier = Modifier.focusRestorer(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(state.epgSearchResults, key = { idx, it -> "${it.channel.channelId}_${it.program.startEpochSec}_$idx" }, contentType = { _, _ -> "epg_search_hit" }) { _, hit ->
                        val curNowSec = nowSecState.value
                        val isPastCatchup = hit.program.endEpochSec <= curNowSec &&
                            StreamUrlResolver.isCatchupAvailable(hit.channel, hit.program, curNowSec)
                        val isFuture = hit.program.startEpochSec > curNowSec
                        DialbirdDoubleRingCard(
                            onClick = {
                                when {
                                    isFuture -> selectedEpgHit = hit.channel to hit.program
                                    isPastCatchup -> viewModel.openCatchupProgram(hit.channel, hit.program)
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
                                            isPastCatchup -> DialbirdMetadataTag(stringResource(Res.string.common_catchup), com.dialbird.app.ui.theme.DialbirdAccentText)
                                            isFuture -> DialbirdMetadataTag(stringResource(Res.string.common_upcoming), DialbirdTextMuted)
                                            else -> DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                        }
                                    }
                                    Text(
                                        text = "${hit.channel.title} · ${formatEpochClock(hit.program.startEpochSec, activeTimeZone, state.use24HourTime, activeLocale)}",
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

            ChannelListPreviewSection(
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
            )

            if (!state.hasLoadedCatalog && filtered.isEmpty() && state.epgSearchResults.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(6) {
                        com.dialbird.app.ui.theme.DialbirdShimmerBox(modifier = Modifier.fillMaxWidth().height(64.dp), cornerRadius = 10.dp)
                    }
                }
            } else if (filtered.isEmpty() && state.epgSearchResults.isEmpty()) {
                val hasFilter = state.directorySearchQuery.isNotBlank() || state.directoryFavoritesOnly
                val failingSources = state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
                val hasZeroChannelErrors = !hasFilter && !state.isSyncing && state.hiddenGroups.isEmpty() && failingSources.isNotEmpty()
                val baseBody = stringResource(
                    when {
                        hasFilter -> Res.string.browse_try_different_search
                        state.sources.isEmpty() -> Res.string.browse_connect_source_body
                        state.isSyncing -> Res.string.browse_channel_list_syncing
                        state.hiddenGroups.isNotEmpty() -> Res.string.browse_choose_groups_body
                        else -> Res.string.browse_check_source_sync
                    }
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
                            state.hiddenGroups.isNotEmpty() -> Res.string.browse_no_visible_groups
                            else -> Res.string.guide_no_channels_title
                        }
                    ),
                    body = infoBody,
                    actionLabel = when {
                        hasFilter -> stringResource(Res.string.browse_clear_filters)
                        state.isSyncing -> null
                        state.hiddenGroups.isNotEmpty() && !state.isMutationRestricted -> stringResource(Res.string.browse_choose_groups)
                        else -> stringResource(Res.string.common_open_settings)
                    },
                    onAction = {
                        when {
                            hasFilter -> {
                                viewModel.setDirectorySearchQuery("")
                                viewModel.setDirectoryFavoritesOnly(false)
                            }
                            state.hiddenGroups.isNotEmpty() && !state.isMutationRestricted -> showGroupsDialog = true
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
                    items(filtered, key = { "all_${it.channelId}" }, contentType = { "channel_guide_row" }) { ch ->
                        val progs = state.epgByChannelId[ch.channelId].orEmpty()
                        val verifiedBadge = state.verifiedStreamStats[ch.channelId]
                            ?.let(VerifiedStreamStatsFormatter::formatBadge)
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
                            cardFocusRequester = if (ch.channelId == targetChannelId) targetFocusRequester else null,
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
                            onLongClick = { contextChannel = ch },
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
    // UI-P3-05: Handheld Pull-to-Refresh triggers manual sync.
    if (!state.isTvDevice && state.sources.any { it.enabled }) {
        PullToRefreshBox(
            isRefreshing = state.isSyncing,
            onRefresh = { viewModel.syncAllSources() },
            modifier = Modifier.fillMaxSize(),
        ) { allContent() }
    } else {
        allContent()
    }

    recordingEpgHit?.let { (ch, prog) ->
        com.dialbird.app.ui.recording.RecordDialog(
            channel = ch,
            programTitle = prog.title,
            startSec = prog.startEpochSec,
            endSec = prog.endEpochSec,
            zone = activeTimeZone,
            viewModel = viewModel,
            onDismiss = { recordingEpgHit = null },
        )
    }

    selectedEpgHit?.let { (ch, prog) ->
        ProgramDetailDialog(
            channel = ch,
            program = prog,
            nowSec = nowSecState.value,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            reminders = state.reminders,
            onRecord = {
                selectedEpgHit = null
                recordingEpgHit = ch to prog
            },
            onWatchLive = {
                selectedEpgHit = null
                viewModel.openChannelInSinglePlayer(ch)
            },
            onPlayCatchup = {
                selectedEpgHit = null
                viewModel.openCatchupProgram(ch, prog)
            },
            onToggleReminder = { existing ->
                if (existing != null) {
                    viewModel.cancelReminder(existing.reminderId)
                } else {
                    viewModel.scheduleReminder(
                        title = prog.title,
                        subtitle = ch.title,
                        channelId = ch.channelId,
                        gameId = "",
                        triggerEpochSec = prog.startEpochSec,
                    )
                }
            },
            onOpenChannelOptions = {
                selectedEpgHit = null
                contextChannel = ch
            },
            onDismiss = { selectedEpgHit = null },
        )
    }

    contextChannel?.let { ch ->
        val chPref = state.channelPrefs[ch.channelId]
        val castChannel = LocalCastChannel.current
        val restricted = state.isMutationRestricted
        ChannelContextMenuDialog(
            channel = ch,
            isFavorite = ch.channelId in state.favoriteChannelIds,
            pref = chPref,
            hasAcknowledgedExternalWarning = viewModel.hasAcknowledgedExternalPlayerWarning(),
            onAcknowledgeExternalWarning = { viewModel.acknowledgeExternalPlayerWarning() },
            onToggleFavorite = { viewModel.toggleFavorite(ch.channelId, ch.title) },
            onToggleHidden = if (restricted) null else ({
                val curHidden = chPref?.hidden == true
                viewModel.setChannelHidden(ch.channelId, !curHidden, ch.title)
            }),
            onSetDecoderOverride = { mode -> viewModel.setChannelDecoderOverride(ch.channelId, mode) },
            onSetEpgOffset = { offset -> viewModel.setChannelEpgOffset(ch.channelId, offset) },
            onSetAudioModeOverride = { mode -> viewModel.setChannelAudioModeOverride(ch.channelId, mode) },
            onSetAudioOffsetMs = { offsetMs -> viewModel.setChannelAudioOffsetMs(ch.channelId, offsetMs) },
            onSetCustomEpgTvgId = if (restricted) null else ({ tvgId -> viewModel.setChannelCustomEpgTvgId(ch.channelId, tvgId) }),
            currentCustomTitle = chPref?.customTitle,
            onRenameChannel = if (restricted) null else ({ customTitle -> viewModel.renameChannel(ch.channelId, customTitle) }),
            currentCustomGroup = chPref?.customGroup,
            availableCustomGroups = state.availableCustomGroups,
            onAssignCustomGroup = if (restricted) null else ({ customGroup -> viewModel.assignChannelCustomGroup(ch.channelId, customGroup) }),
            onSearchEpgChannels = if (restricted) null else ({ query -> viewModel.searchEpgChannels(query) }),
            backupCandidates = if (restricted) emptyList() else state.allEnabledChannels,
            backupSources = if (restricted) emptyList() else state.sources,
            grouping = state.channelGrouping,
            onEditGrouping = if (restricted || state.channelGroupingProfileId != state.activeProfile.id) null
                else ({ edit -> viewModel.editChannelGrouping(state.activeProfile.id, edit) }),
            onSetBackupChannelId = if (restricted) null else ({ backupId -> viewModel.setChannelBackupChannelId(ch.channelId, backupId) }),
            onCastChannel = if (!restricted && !state.effectiveParentRules.restricted && !state.isTvDevice && state.cast.isSupported && castChannel != null) ({ castChannel(ch) }) else null,
            onOpenExternal = if (restricted || state.effectiveParentRules.restricted) null else ({ platformUi.openChannelInExternalPlayer(viewModel, ch) }),
            onDismiss = { contextChannel = null },
        )
    }

    if (showGroupsDialog && !state.isMutationRestricted) {
        val allGroupNames = remember(state.allEnabledChannels, state.buckets, state.groupPrefs, state.channelPrefs) {
            val allRawBuckets = state.allEnabledChannels
                .filter { it.visibility == "visible" }
                .map { ch -> effectiveChannelGroup(ch, state.channelPrefs) }
                .filter { it.isNotBlank() }
                .distinct()
            val visibleInOrder = state.buckets.filter { it in allRawBuckets }
            val hiddenInOrder = allRawBuckets
                .filterNot { it in visibleInOrder }
                .sortedWith(compareBy({ state.groupPrefs[it]?.sortOrder ?: Int.MAX_VALUE / 2 }, { it }))
            visibleInOrder + hiddenInOrder
        }
        val activeReorderGroup = reorderGroupName
        val dialogTitle = if (activeReorderGroup != null) {
            stringResource(Res.string.browse_reorder_group_title, DialbirdStringMappers.localizedBucketLabel(activeReorderGroup))
        } else {
            stringResource(Res.string.browse_channel_groups)
        }
        val doneFocus = remember { FocusRequester() }
        val backFocus = remember { FocusRequester() }
        val groupFocusRestore = com.dialbird.app.ui.rememberTvFocusRestoreScope()
        var prevReorderGroup by remember { mutableStateOf<String?>(null) }
        androidx.compose.runtime.LaunchedEffect(activeReorderGroup, state.isTvDevice) {
            if (state.isTvDevice && prevReorderGroup != activeReorderGroup) {
                withFrameNanos { }
                if (activeReorderGroup != null) {
                    runCatching { backFocus.requestFocus() }
                } else {
                    val target = groupFocusRestore.restoreTarget()
                    val ok = target != null && runCatching { target.requestFocus() }.isSuccess
                    if (!ok) runCatching { doneFocus.requestFocus() }
                }
            }
            prevReorderGroup = activeReorderGroup
        }
        // UI-P0-13: AdaptiveDialogScaffold gives showGroupsDialog initial TV focus & heading semantics.
        AdaptiveDialogScaffold(
            title = dialogTitle,
            onDismissRequest = {
                if (reorderGroupName != null) {
                    reorderGroupName = null
                } else {
                    showGroupsDialog = false
                }
            },
            maxWidth = 580.dp,
            initialFocusRequester = doneFocus,
            headerAction = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (activeReorderGroup != null) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_back),
                            focusRequester = backFocus,
                        ) { reorderGroupName = null }
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_done),
                        focusRequester = doneFocus,
                        onClick = {
                            reorderGroupName = null
                            showGroupsDialog = false
                        },
                    )
                }
            },
        ) {
            var dialogReorderTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
            val dialogReorderFocus = remember { FocusRequester() }
            if (activeReorderGroup != null) {
                val groupChannels = remember(state.visibleChannels, state.channelPrefs, activeReorderGroup) {
                    state.visibleChannels.filter { effectiveChannelGroup(it, state.channelPrefs) == activeReorderGroup }
                }
                androidx.compose.runtime.LaunchedEffect(groupChannels, dialogReorderTarget) {
                    if (dialogReorderTarget != null) {
                        kotlinx.coroutines.delay(24L)
                        runCatching { dialogReorderFocus.requestFocus() }
                        dialogReorderTarget = null
                    }
                }
                if (groupChannels.isEmpty()) {
                    Text(stringResource(Res.string.browse_no_visible_in_group), color = DialbirdTextMuted, fontSize = 13.sp)
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(groupChannels, key = { _, ch -> "ord_${ch.channelId}" }, contentType = { _, _ -> "group_reorder_ch" }) { idx, ch ->
                            val moveUpDesc = stringResource(Res.string.a11y_move_up, ch.title)
                            val moveDownDesc = stringResource(Res.string.a11y_move_down, ch.title)
                            val canUp = idx > 0
                            val canDown = idx < groupChannels.lastIndex
                            val fDir = dialogReorderTarget?.takeIf { it.first == ch.channelId }?.second
                            val upReq = if (fDir != null && ((fDir < 0 && canUp) || (fDir > 0 && !canDown && canUp))) dialogReorderFocus else null
                            val downReq = if (fDir != null && ((fDir > 0 && canDown) || (fDir < 0 && !canUp && canDown))) dialogReorderFocus else null
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(BrowseDialogRowShape)
                                    .background(DialbirdObsidian)
                                    .border(1.dp, DialbirdCardDivider, BrowseDialogRowShape)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ChannelBadgeOrLogo(channel = ch, size = 28.dp)
                                Text(
                                    text = buildString {
                                        ch.channelNumber?.let { append("#$it ") }
                                        append(ch.title)
                                    },
                                    color = DialbirdWhite,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                DialbirdActionPill(
                                    label = "↑",
                                    enabled = canUp,
                                    focusRequester = upReq,
                                    maxLines = 1,
                                    contentDescription = moveUpDesc,
                                ) {
                                    dialogReorderTarget = ch.channelId to -1
                                    viewModel.moveChannelOrder(ch.channelId, -1)
                                }
                                DialbirdActionPill(
                                    label = "↓",
                                    enabled = canDown,
                                    focusRequester = downReq,
                                    maxLines = 1,
                                    contentDescription = moveDownDesc,
                                ) {
                                    dialogReorderTarget = ch.channelId to 1
                                    viewModel.moveChannelOrder(ch.channelId, 1)
                                }
                            }
                        }
                    }
                }
            } else {
                androidx.compose.runtime.LaunchedEffect(state.buckets, dialogReorderTarget) {
                    if (dialogReorderTarget != null) {
                        kotlinx.coroutines.delay(24L)
                        runCatching { dialogReorderFocus.requestFocus() }
                        dialogReorderTarget = null
                    }
                }
                val groupCounts = remember(state.visibleChannels, state.channelPrefs) {
                    state.visibleChannels.groupingBy { effectiveChannelGroup(it, state.channelPrefs) }.eachCount()
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(allGroupNames, key = { it }, contentType = { "group_manage_row" }) { grp ->
                        val isHidden = grp in state.hiddenGroups
                        val groupCount = groupCounts[grp] ?: 0
                        val grpLabel = DialbirdStringMappers.localizedBucketLabel(grp)
                        val reorderDesc = stringResource(Res.string.a11y_reorder_channels_in, grpLabel)
                        val moveUpDesc = stringResource(Res.string.a11y_move_up, grpLabel)
                        val moveDownDesc = stringResource(Res.string.a11y_move_down, grpLabel)
                        val showGroupDesc = stringResource(Res.string.a11y_show_group, grpLabel)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(BrowseDialogRowShape)
                                .background(DialbirdObsidian)
                                .border(1.dp, DialbirdCardDivider, BrowseDialogRowShape)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = grpLabel,
                                color = DialbirdWhite,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!isHidden) {
                                if (groupCount > 1) {
                                    DialbirdActionPill(
                                        label = stringResource(Res.string.browse_order),
                                        focusRequester = groupFocusRestore.rememberRequester("grp_$grp"),
                                        contentDescription = reorderDesc,
                                    ) {
                                        groupFocusRestore.mark("grp_$grp")
                                        reorderGroupName = grp
                                    }
                                }
                                val bucketIdx = state.buckets.indexOf(grp)
                                val canUp = bucketIdx > 0
                                val canDown = bucketIdx in 0 until state.buckets.lastIndex
                                val fDir = dialogReorderTarget?.takeIf { it.first == grp }?.second
                                val upReq = if (fDir != null && ((fDir < 0 && canUp) || (fDir > 0 && !canDown && canUp))) dialogReorderFocus else null
                                val downReq = if (fDir != null && ((fDir > 0 && canDown) || (fDir < 0 && !canUp && canDown))) dialogReorderFocus else null
                                DialbirdActionPill("↑", enabled = canUp, focusRequester = upReq, maxLines = 1, contentDescription = moveUpDesc) {
                                    dialogReorderTarget = grp to -1
                                    viewModel.moveGroupOrder(grp, -1)
                                }
                                DialbirdActionPill("↓", enabled = canDown, focusRequester = downReq, maxLines = 1, contentDescription = moveDownDesc) {
                                    dialogReorderTarget = grp to 1
                                    viewModel.moveGroupOrder(grp, 1)
                                }
                            }
                            var swFocused by remember(grp) { mutableStateOf(false) }
                            // UI-P2-09: Unclipped focus ring + shared dialbirdSwitchColors().
                            androidx.compose.foundation.layout.Box(
                                modifier = Modifier
                                    .border(2.dp, if (swFocused) ClubhouseFocus else Color.Transparent, BrowseSwitchRingShape)
                                    .padding(2.dp),
                            ) {
                                Switch(
                                    modifier = Modifier
                                        .onFocusChanged { swFocused = it.isFocused }
                                        .semantics { contentDescription = showGroupDesc },
                                    checked = !isHidden,
                                    onCheckedChange = { viewModel.toggleGroupHidden(grp) },
                                    colors = dialbirdSwitchColors(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private class DirectoryFilterKey(
    val baseChannels: List<ChannelEntity>,
    val query: String,
    val ftsSearchChannelIds: Set<String>?,
    val favoriteIds: Set<String>,
    val favoritesOnly: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is DirectoryFilterKey &&
            baseChannels === other.baseChannels &&
            query == other.query &&
            ftsSearchChannelIds == other.ftsSearchChannelIds &&
            favoriteIds == other.favoriteIds &&
            favoritesOnly == other.favoritesOnly

    override fun hashCode(): Int {
        var result = System.identityHashCode(baseChannels)
        result = 31 * result + query.hashCode()
        result = 31 * result + (ftsSearchChannelIds?.hashCode() ?: 0)
        result = 31 * result + favoriteIds.hashCode()
        result = 31 * result + favoritesOnly.hashCode()
        return result
    }
}

private val BrowseDialogRowShape = RoundedCornerShape(8.dp)
private val BrowseSwitchRingShape = RoundedCornerShape(18.dp)

internal fun effectiveChannelGroup(
    channel: ChannelEntity,
    channelPrefs: Map<String, ChannelPrefEntity>,
): String = channelPrefs[channel.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() } ?: channel.bucket

internal fun filterDirectoryChannels(
    baseChannels: List<ChannelEntity>,
    query: String,
    ftsSearchChannelIds: Set<String>?,
    favoriteIds: Set<String>,
    favoritesOnly: Boolean,
): List<ChannelEntity> {
    val q = query.trim()
    return when {
        q.isNotEmpty() && ftsSearchChannelIds != null -> {
            baseChannels.filter { ch ->
                (!favoritesOnly || ch.channelId in favoriteIds) &&
                    ch.channelId in ftsSearchChannelIds
            }
        }
        q.isNotEmpty() -> {
            val splitRe = Regex("[\\s_./:-]+")
            val rawTokens = q.split(splitRe).map { it.trim() }.filter { it.isNotEmpty() }
            val normTokens = rawTokens.map {
                com.dialbird.app.data.mapping.SmartChannelMapper.normalizeProviderText(it).uppercase()
            }
            baseChannels.filter { ch ->
                if (favoritesOnly && ch.channelId !in favoriteIds) return@filter false
                if (ch.channelNumber?.toString() == q) return@filter true
                rawTokens.indices.all { idx ->
                    val rawTok = rawTokens[idx]
                    val normTok = normTokens.getOrElse(idx) { "" }
                    ch.title.contains(rawTok, ignoreCase = true) ||
                        ch.tvgName.contains(rawTok, ignoreCase = true) ||
                        ch.callSign.contains(rawTok, ignoreCase = true) ||
                        ch.network.contains(rawTok, ignoreCase = true) ||
                        ch.bucket.contains(rawTok, ignoreCase = true) ||
                        ch.rawGroup.contains(rawTok, ignoreCase = true) ||
                        ch.channelNumber?.toString()?.contains(rawTok, ignoreCase = true) == true ||
                        (normTok.isNotEmpty() && ch.normBlob.contains(normTok, ignoreCase = true))
                }
            }
        }
        else -> {
            ChannelDirectoryPolicy.filterChannels(
                channels = baseChannels,
                query = query,
                favoriteIds = favoriteIds,
                favoritesOnly = favoritesOnly,
            )
        }
    }
}
