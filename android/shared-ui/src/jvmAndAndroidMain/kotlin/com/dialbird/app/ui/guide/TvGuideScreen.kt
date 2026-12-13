package com.dialbird.app.ui.guide

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.ScrollState
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.LocalCastChannel
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdDigitCharOrNull
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdIsLongPress
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isBackOrEscapeKey
import com.dialbird.app.ui.isChannelDownKey
import com.dialbird.app.ui.isChannelUpKey
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isInfoKey
import com.dialbird.app.ui.isMediaFastForwardKey
import com.dialbird.app.ui.isMediaRewindKey
import com.dialbird.app.ui.isMenuKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.runtime.key
import kotlin.math.roundToInt
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.focusRestorer
import com.dialbird.app.data.config.StreamUrlResolver
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import com.dialbird.app.ui.dialbirdSecondaryClick
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.MainUiState
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.DialbirdReplayGlyph
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.ChannelContextMenuDialog
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.app.ui.theme.rememberShimmerProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.TimeZone

private val GUIDE_TALL_SCRIPT_LANGS = setOf("hi", "ar")
private const val MIN_GUIDE_STEP_OFFSET = -144
private const val MAX_GUIDE_STEP_OFFSET = 96

@Composable
internal fun GuideLoadingRows(
    rows: Int,
    includeHeader: Boolean = false,
    progress: State<Float>? = rememberShimmerProgress(),
) {
    if (includeHeader) {
        DialbirdShimmerBox(Modifier.fillMaxWidth().height(48.dp), cornerRadius = 10.dp, progress = progress)
    }
    repeat(rows) {
        DialbirdShimmerBox(Modifier.fillMaxWidth().height(64.dp), cornerRadius = 10.dp, progress = progress)
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
fun TvGuideScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val isCompactKeyboardOpen = com.dialbird.app.ui.browse.rememberIsCompactKeyboardOpen(isPhoneCompact)
    val previewSurfaceMode = if (state.tvGuideGridMode) {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.GUIDE_TIME_GRID
    } else {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST
    }
    val previewVisible = GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide,
        surfaceMode = previewSurfaceMode,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    LaunchedEffect(previewVisible) { if (!previewVisible) viewModel.stopGuidePreview() }
    LaunchedEffect(state.visibleChannels, state.guidePreviewChannelId) {
        val prevId = state.guidePreviewChannelId
        if (prevId != null && state.visibleChannels.none { it.channelId == prevId }) {
            viewModel.stopGuidePreview()
        }
    }
    if (!state.hasLoadedCatalog && state.visibleChannels.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GuideLoadingRows(rows = 6, includeHeader = true)
        }
        return
    }
    if (state.sources.isEmpty() && state.visibleChannels.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 640.dp)) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.guide_connect_title),
                    body = stringResource(Res.string.guide_connect_body),
                    actionLabel = stringResource(if (state.isTvDevice) Res.string.guide_setup_from_phone_qr else Res.string.guide_add_source),
                    onAction = {
                        viewModel.selectSection(NavSection.SETTINGS)
                        if (state.isTvDevice) viewModel.startLanOnboarding()
                    },
                    secondaryActionLabel = if (state.isTvDevice) stringResource(Res.string.guide_add_source_settings) else null,
                    onSecondaryAction = { viewModel.selectSection(NavSection.SETTINGS) },
                )
            }
        }
        return
    }

    val platformUi = LocalDialbirdPlatformUi.current
    val showFavoritesOnly = state.tvGuideFavoritesOnly
    val showReplaysOnly = state.tvGuideReplaysOnly
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val allChannels = state.visibleChannels
    val offlineCount = remember(allChannels, state.unhealthyChannelIds) {
        allChannels.count { it.channelId in state.unhealthyChannelIds }
    }
    val bucketChannels = remember(allChannels, state.selectedBucket) {
        if (state.selectedBucket != null) allChannels.filter { it.bucket == state.selectedBucket } else allChannels
    }
    val healthyBucketChannels = remember(bucketChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) {
            bucketChannels
        } else {
            bucketChannels.filterNot { it.channelId in state.unhealthyChannelIds }
        }
    }
    val favoriteChannels = remember(allChannels, state.favoriteChannelIds, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        val favs = ChannelDirectoryPolicy.resolveFavoriteChannels(allChannels, state.favoriteChannelIds)
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) favs else favs.filterNot { it.channelId in state.unhealthyChannelIds }
    }
    val baseDisplayedChannels = remember(showFavoritesOnly, favoriteChannels, healthyBucketChannels) {
        if (showFavoritesOnly) favoriteChannels else healthyBucketChannels
    }
    val replayFilterResult by remember(
        showReplaysOnly,
        baseDisplayedChannels,
        state.replayWindowProgramsByChannelId,
        state.epgByChannelId,
        nowSecState,
    ) {
        derivedStateOf {
            if (!showReplaysOnly) {
                null
            } else {
                val mergedPrograms = LinkedHashMap<String, List<EpgProgramEntity>>(state.epgByChannelId.size + state.replayWindowProgramsByChannelId.size).apply {
                    putAll(state.epgByChannelId)
                    putAll(state.replayWindowProgramsByChannelId)
                }
                ReplayGuideFilterPolicy.filterCatchupChannelsAndPrograms(
                    channels = baseDisplayedChannels,
                    programsByChannelId = mergedPrograms,
                    nowEpochSec = nowSecState.value,
                    isCatchupAvailable = StreamUrlResolver::isCatchupAvailable,
                )
            }
        }
    }
    val displayedChannels = replayFilterResult?.channels ?: baseDisplayedChannels

    LaunchedEffect(displayedChannels, state.guidePreviewChannelId) {
        val prevId = state.guidePreviewChannelId
        if (prevId != null && displayedChannels.none { it.channelId == prevId }) {
            viewModel.stopGuidePreview()
        }
    }

    val listState = rememberLazyListState()
    val targetChannelId = remember(state.lastReturnedChannelId, displayedChannels) {
        state.lastReturnedChannelId?.takeIf { id -> displayedChannels.any { it.channelId == id } }
            ?: displayedChannels.firstOrNull()?.channelId
    }
    val targetFocusRequester = remember { FocusRequester() }
    val favFilterFocusRequester = remember { FocusRequester() }
    val searchBtnFocusRequester = remember { FocusRequester() }

    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    var detailTarget by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var detailReturnFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var recordingTarget by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var showGuideSearch by remember(state.activeProfile.id) { mutableStateOf(false) }
    var showDateJump by remember { mutableStateOf(false) }
    val dateJumpFocus = remember { FocusRequester() }
    val windowStep = rememberSaveable { mutableIntStateOf(0) }
    val currentlyPlayingChannelId = when {
        state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeChannelId.isNotBlank() -> state.singlePlayer.activeChannelId
        !state.guidePreviewChannelId.isNullOrBlank() -> state.guidePreviewChannelId
        else -> null
    }
    val hasLiveTvBacking = (state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.isLiveStream) ||
        !state.guidePreviewChannelId.isNullOrBlank()
    val hasAnyGuideModal = contextChannel != null || detailTarget != null || recordingTarget != null || showGuideSearch || showDateJump

    val keypad = com.dialbird.app.ui.rememberChannelNumberInput(viewModel, state.activeProfile.id, !hasAnyGuideModal)
    val keypadBuffer = keypad.display
    com.dialbird.app.ui.PlatformBackHandler(
        enabled = keypad.active && !hasAnyGuideModal && !state.singlePlayer.isSinglePlayerOpen,
    ) { keypad.cancel() }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = showDateJump,
        restoreTarget = dateJumpFocus,
        enabled = state.isTvDevice,
    )

    // Restore TV focus after closing Guide Search, Program Detail, Record, or Channel Context modals.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = showGuideSearch,
        restoreTarget = searchBtnFocusRequester,
        enabled = state.isTvDevice && detailTarget == null,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null || detailTarget != null || recordingTarget != null,
        restoreTargetProvider = { detailReturnFocus ?: if (targetChannelId != null) targetFocusRequester else favFilterFocusRequester },
        enabled = state.isTvDevice,
    )

    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    var prevGuideRestricted by remember { mutableStateOf(state.effectiveParentRules.restricted) }
    var prevGuideProfileId by remember { mutableStateOf(state.activeProfile.id) }

    LaunchedEffect(replaysLocked, state.tvGuideReplaysOnly) {
        if (replaysLocked && state.tvGuideReplaysOnly) {
            viewModel.setTvGuideReplaysOnly(false)
        }
    }

    LaunchedEffect(state.guideSearchQuery) {
        if (state.guideSearchQuery.isNotBlank() && !state.effectiveParentRules.restricted) {
            showGuideSearch = true
        }
    }

    LaunchedEffect(state.effectiveParentRules.restricted, state.activeProfile.id, state.visibleChannels, state.enabledModules.effectiveDvr) {
        val restrictedNow = state.effectiveParentRules.restricted
        val profileNow = state.activeProfile.id
        if (restrictedNow && showGuideSearch && (!prevGuideRestricted || profileNow != prevGuideProfileId)) {
            detailReturnFocus = null
            showGuideSearch = false
        }
        prevGuideRestricted = restrictedNow
        prevGuideProfileId = profileNow
        if (!state.enabledModules.effectiveDvr && recordingTarget != null) {
            recordingTarget = null
        }
        val cId = contextChannel?.channelId
        val dId = detailTarget?.first?.channelId
        val rId = recordingTarget?.first?.channelId
        if (cId != null || dId != null || rId != null) {
            var foundC = cId == null
            var foundD = dId == null
            var foundR = rId == null
            for (ch in state.visibleChannels) {
                val id = ch.channelId
                if (id == cId) foundC = true
                if (id == dId) foundD = true
                if (id == rId) foundR = true
                if (foundC && foundD && foundR) break
            }
            if (!foundC) contextChannel = null
            if (!foundD) detailTarget = null
            if (!foundR) recordingTarget = null
        }
    }

    val listItemIndex = remember(
        targetChannelId,
        displayedChannels,
        state.tvGuideGridMode,
        isPhoneCompact,
        state.previewInGuide,
        state.autoPreviewInGuide,
        state.cast.isConnectingOrConnected,
        state.guidePreviewChannelId,
    ) {
        val rowIdx = if (targetChannelId != null) displayedChannels.indexOfFirst { it.channelId == targetChannelId } else -1
        if (rowIdx < 0) {
            -1
        } else {
            val hasScrollableSpotlight = state.tvGuideGridMode &&
                !isPhoneCompact &&
                !shouldShowPinnedGuideSpotlight(
                    isPhoneCompact = isPhoneCompact,
                    previewInGuide = state.previewInGuide,
                    autoPreviewInGuide = state.autoPreviewInGuide,
                    isCastActive = state.cast.isConnectingOrConnected,
                    guidePreviewChannelId = state.guidePreviewChannelId,
                )
            rowIdx + if (hasScrollableSpotlight) 1 else 0
        }
    }
    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore && !(state.tvGuideGridMode && state.lastReturnedProgramStartSec != null),
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = listItemIndex,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = favFilterFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { ev ->
                !hasAnyGuideModal && keypad.handle(ev)
            },
    ) {
        if (state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.isLiveStream) {
            PlatformVideoSurface(
                slotId = 0,
                aspectMode = VideoAspectMode.FILL,
                useTextureView = false,
                modifier = Modifier.matchParentSize(),
            )
            Box(Modifier.matchParentSize().background(Color(0xC8070B09)))
        } else if (hasLiveTvBacking) {
            Box(Modifier.matchParentSize().background(Color(0xB8070B09)))
        }
        Column(modifier = Modifier.fillMaxSize()) {
        // UI-P1-19 & UI-P2-06: selectableGroup() + stable item keys on filter bar + Desktop mouse-wheel scroll & edge fades.
        val filterBarState = rememberLazyListState()
        val filterScrollScope = rememberCoroutineScope()
        val filterFadeBg = LocalDialbirdColors.current.canvas
        val filterIsRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(GuideBarShape)
                .border(1.dp, DialbirdCardDivider, GuideBarShape),
        ) {
            LazyRow(
                state = filterBarState,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusGroup()
                    .selectableGroup()
                    .pointerInput(filterIsRtl) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type == PointerEventType.Scroll) {
                                    val delta = event.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                                    val raw = when {
                                        kotlin.math.abs(delta.x) > 0.01f -> delta.x
                                        kotlin.math.abs(delta.y) > 0.01f -> delta.y
                                        else -> 0f
                                    }
                                    if (raw != 0f) {
                                        event.changes.forEach { it.consume() }
                                        val px = raw * 48.dp.toPx() * (if (filterIsRtl) -1f else 1f)
                                        filterScrollScope.launch { filterBarState.scrollBy(px) }
                                    }
                                }
                            }
                        }
                    },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            if (state.isTvDevice && state.tvGuideGridMode) {
                item(key = "act_now") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_now),
                        onClick = {
                            if (showReplaysOnly) viewModel.setTvGuideReplaysOnly(false)
                            windowStep.intValue = 0
                        },
                    )
                }
                item(key = "act_date_jump") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_date_time),
                        focusRequester = dateJumpFocus,
                        onClick = { showDateJump = true },
                    )
                }
            }
            item(key = "act_view_mode") {
                DialbirdActionPill(
                    label = stringResource(if (state.tvGuideGridMode) Res.string.guide_list_view else Res.string.guide_timeline_view),
                    accentTint = DialbirdGold,
                    maxLines = 1,
                    onClick = { viewModel.setTvGuideGridMode(!state.tvGuideGridMode) },
                )
            }
            item(key = "act_search") {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_search),
                    selected = showGuideSearch,
                    accentTint = DialbirdGold,
                    focusRequester = searchBtnFocusRequester,
                    maxLines = 1,
                    onClick = {
                        detailReturnFocus = null
                        showGuideSearch = true
                    },
                )
            }
            item(key = "div_guide_actions") {
                Spacer(Modifier.width(1.dp).height(22.dp).background(DialbirdCardDivider))
            }
            item(key = "flt_all") {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_all_count, allChannels.size),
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
            item(key = "flt_fav") {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_favorites_count, favoriteChannels.size),
                    selected = showFavoritesOnly,
                    selectable = true,
                    role = Role.Checkbox,
                    accentTint = DialbirdGold,
                    focusRequester = favFilterFocusRequester,
                    maxLines = 1,
                    onClick = { viewModel.setTvGuideFavoritesOnly(!showFavoritesOnly) },
                )
            }
            if (!replaysLocked) {
                item(key = "flt_replays") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_replays_filter),
                        selected = showReplaysOnly,
                        selectable = true,
                        role = Role.Checkbox,
                        accentTint = DialbirdGold,
                        maxLines = 1,
                        onClick = { viewModel.setTvGuideReplaysOnly(!showReplaysOnly) },
                    )
                }
            }
            if (offlineCount > 0 || state.showUnhealthyFeeds) {
                item(key = "flt_offline") {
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
            items(state.buckets, key = { "bkt_$it" }) { bucket ->
                DialbirdActionPill(
                    label = DialbirdStringMappers.localizedBucketLabel(bucket),
                    selected = !showFavoritesOnly && !showReplaysOnly && state.selectedBucket == bucket,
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
            if (filterBarState.canScrollBackward) {
                val startFadeColors = if (filterIsRtl) listOf(Color.Transparent, filterFadeBg) else listOf(filterFadeBg, Color.Transparent)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .width(20.dp)
                        .height(36.dp)
                        .background(Brush.horizontalGradient(startFadeColors)),
                )
            }
            if (filterBarState.canScrollForward) {
                val endFadeColors = if (filterIsRtl) listOf(filterFadeBg, Color.Transparent) else listOf(Color.Transparent, filterFadeBg)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .width(20.dp)
                        .height(36.dp)
                        .background(Brush.horizontalGradient(endFadeColors)),
                )
            }
        }
        if (state.guideHealth.shouldShowBanner) {
            Spacer(modifier = Modifier.height(8.dp))
            GuideHealthBanner(
                health = state.guideHealth,
                isSyncing = state.isSyncing,
                activeTimeZone = activeTimeZone,
                use24HourTime = state.use24HourTime,
                onSyncAll = { viewModel.syncAllSources() },
                onRetryGuide = { viewModel.syncEpgOnlyNow() },
                onOpenSettings = { viewModel.selectSection(NavSection.SETTINGS) },
            )
        }
        Spacer(modifier = Modifier.height(10.dp))

        if (displayedChannels.isEmpty()) {
            val resetFilter = showFavoritesOnly || showReplaysOnly || state.selectedBucket != null
            if (state.isSyncing && !resetFilter) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(Res.string.guide_syncing_tv_guide), color = DialbirdTextMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    GuideLoadingRows(rows = 5)
                }
                return@Column
            }
            val failingSources = state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
            val hasZeroChannelErrors = !resetFilter && !state.isSyncing && failingSources.isNotEmpty()
            val cardBody = if (hasZeroChannelErrors) {
                failingSources.joinToString("\n") { "${it.name}: ${it.lastSyncError}" }
            } else {
                stringResource(
                    when {
                        state.isSyncing -> Res.string.guide_loading_channels_title
                        showReplaysOnly -> Res.string.guide_no_replays_body
                        showFavoritesOnly -> Res.string.guide_no_favorites_body
                        resetFilter -> Res.string.guide_no_group_channels_body
                        else -> Res.string.guide_no_channels_body
                    }
                )
            }
            DialbirdInfoCard(
                title = stringResource(
                    when {
                        state.isSyncing -> Res.string.guide_loading_channels_title
                        showReplaysOnly -> Res.string.guide_no_replays_title
                        showFavoritesOnly -> Res.string.guide_no_favorites_title
                        resetFilter -> Res.string.guide_no_group_channels_title
                        else -> Res.string.guide_no_channels_title
                    }
                ),
                body = cardBody,
                actionLabel = when {
                    resetFilter -> stringResource(Res.string.guide_show_all_channels)
                    state.isSyncing -> null
                    else -> stringResource(Res.string.common_sync_now_lower)
                },
                onAction = {
                    if (resetFilter) {
                        viewModel.setTvGuideFavoritesOnly(false)
                        viewModel.setTvGuideReplaysOnly(false)
                        viewModel.selectBucket(null)
                    } else viewModel.syncAllSources()
                },
            )
            return@Column
        }

        if (state.tvGuideGridMode) {
            VirtualizedTimelineEpgView(
                state = state,
                viewModel = viewModel,
                channels = displayedChannels,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
                previewVisible = previewVisible,
                listState = listState,
                targetChannelId = targetChannelId,
                currentlyPlayingChannelId = currentlyPlayingChannelId,
                targetFocusRequester = targetFocusRequester,
                fallbackFocusRequester = favFilterFocusRequester,
                windowStep = windowStep,
                showDateJump = showDateJump,
                onCloseDateJump = { showDateJump = false },
                onOpenLive = { ch ->
                    if (!isPhoneCompact &&
                        state.previewInGuide &&
                        !state.autoPreviewInGuide &&
                        !state.cast.isConnectingOrConnected &&
                        state.guidePreviewChannelId != ch.channelId
                    ) {
                        viewModel.previewChannelInGuide(ch)
                    } else {
                        viewModel.openChannelInSinglePlayer(ch)
                    }
                },
                onOpenProgramDetail = { ch, prog, focus ->
                    detailReturnFocus = focus
                    detailTarget = ch to prog
                },
                onChannelLongClick = { ch ->
                    detailReturnFocus = null
                    contextChannel = ch
                },
                onToggleFavorite = { ch ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    viewModel.toggleFavorite(ch.channelId, ch.title)
                },
            )
        } else {
            val listPreviewController = remember { com.dialbird.app.ui.browse.ChannelListPreviewController() }
            val canShowListPreview = GuideAutoPreviewPolicy.canShowInlinePreview(
                previewInGuideEnabled = state.previewInGuide,
                surfaceMode = GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST,
                isPhoneCompact = isPhoneCompact,
                isCompactKeyboardOpen = isCompactKeyboardOpen,
                isCastActive = state.cast.isConnectingOrConnected,
            )
            com.dialbird.app.ui.browse.BindLazyListScrollPreviewEffect(
                listState = listState,
                channels = displayedChannels,
                canShowPreview = canShowListPreview,
                autoPreviewEnabled = state.autoPreviewInGuide,
                isTvDevice = state.isTvDevice,
                controller = listPreviewController,
            )
            com.dialbird.app.ui.browse.ChannelListPreviewSection(
                state = state,
                viewModel = viewModel,
                previewableChannels = displayedChannels,
                targetChannelId = targetChannelId,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
                controller = listPreviewController,
                onToggleFavorite = { ch ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    viewModel.toggleFavorite(ch.channelId, ch.title)
                },
                onRestoreFocusAfterStop = {
                    restoreChannelOrFallbackFocus(targetFocusRequester, favFilterFocusRequester)
                },
                modifier = Modifier.padding(bottom = 8.dp),
            )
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
                            isPreviewing = state.guidePreviewChannelId == ch.channelId,
                            isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                            verifiedBadge = verifiedBadge,
                            cardFocusRequester = if (ch.channelId == targetChannelId) targetFocusRequester else null,
                            onFocused = { listPreviewController.onChannelFocused(ch.channelId) },
                            onPointerEnter = {
                                listPreviewController.onChannelPointerEnter(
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
                                listPreviewController.activateChannel(
                                    channel = ch,
                                    canShowPreview = canShowListPreview,
                                    autoPreviewEnabled = state.autoPreviewInGuide,
                                    currentPreviewChannelId = state.guidePreviewChannelId,
                                    viewModel = viewModel,
                                )
                            },
                        )
                    }
                }
            }
            if (!state.isTvDevice && state.sources.any { it.enabled }) {
                PullToRefreshBox(
                    isRefreshing = state.isSyncing,
                    onRefresh = { viewModel.syncAllSources() },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) { listContent() }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth()) { listContent() }
            }
            if (state.isTvDevice) {
                Text(
                    text = stringResource(Res.string.guide_tv_options_hint),
                    color = DialbirdTextSubtle,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
    if (keypadBuffer.isNotEmpty()) {
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(18.dp)
                .clip(GuideBarShape)
                .background(Color(0xEB070C0A))
                .border(1.5.dp, DialbirdGold, GuideBarShape)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = keypadBuffer,
                color = DialbirdWhite,
                style = com.dialbird.app.ui.theme.TabularTextStyle,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(Res.string.guide_keypad_hint),
                color = DialbirdTextMuted,
                fontSize = 11.sp,
            )
        }
    }
    }

    if (state.enabledModules.effectiveDvr) {
        recordingTarget?.let { (ch, prog) ->
            com.dialbird.app.ui.recording.RecordDialog(ch, prog.title, prog.startEpochSec, prog.endEpochSec,
                activeTimeZone, viewModel) { recordingTarget = null }
        }
    }
    detailTarget?.let { (ch, prog) ->
        val canDirectArchive = StreamUrlResolver.isCatchupAvailable(ch, prog, nowSecState.value)
        val allowCatchup = !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
        val archiveCandidate = canDirectArchive && allowCatchup && prog.endEpochSec <= nowSecState.value
        var canSaveArchive by remember(ch, prog, state.activeProfile.id, archiveCandidate) { mutableStateOf(false) }
        LaunchedEffect(ch, prog, state.activeProfile.id, archiveCandidate, state.isMutationRestricted, state.vodDownloads) {
            canSaveArchive = archiveCandidate && viewModel.canSaveCatchup(ch, prog)
        }
        val syntheticCatchupEligible = allowCatchup &&
            !canDirectArchive &&
            prog.endEpochSec <= nowSecState.value &&
            viewModel.isChannelOrSourceCatchupCapable(ch, state)
        val isFollowed = prog.title.isNotBlank() && state.followedProgrammes.any { rule ->
            !rule.deleted &&
                rule.titleQuery.equals(prog.title.trim(), ignoreCase = true) &&
                (rule.channelId.isNullOrBlank() || rule.channelId == ch.channelId)
        }
        ProgramDetailDialog(
            channel = ch,
            program = prog,
            nowSec = nowSecState.value,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            reminders = state.reminders,
            showAsInspector = state.isTvDevice,
            allowCatchup = allowCatchup,
            isSyntheticCatchupEligible = syntheticCatchupEligible,
            isFollowedProgramme = isFollowed,
            canRecord = state.enabledModules.effectiveDvr,
            onRecord = { detailTarget = null; recordingTarget = ch to prog },
            onWatchLive = {
                detailTarget = null
                viewModel.openChannelInSinglePlayer(ch, guideProgramStartSec = if (state.tvGuideGridMode) prog.startEpochSec else null)
            },
            onPlayCatchup = {
                detailTarget = null
                viewModel.openCatchupProgram(ch, prog)
            },
            onSaveCatchup = if (canSaveArchive) ({
                detailTarget = null
                viewModel.saveCatchup(ch, prog)
            }) else null,
            onPlaySyntheticCatchup = {
                detailTarget = null
                viewModel.playSyntheticCatchup(ch, prog)
            },
            onToggleFollowProgramme = {
                viewModel.toggleFollowProgramme(
                    title = prog.title,
                    channelId = ch.channelId,
                    channelName = ch.title,
                )
            },
            onToggleReminder = { rem ->
                if (rem != null) {
                    viewModel.cancelReminder(rem.reminderId)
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
                detailTarget = null
                contextChannel = ch
            },
            onDismiss = { detailTarget = null },
        )
    }

    if (showGuideSearch) {
        val searchNowSec = nowSecState.value
        GuideProgramSearchDialog(
            catalog = state,
            guideStore = viewModel,
            onLibraryHit = { hit ->
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                val current = viewModel.uiState.value
                if (current.activeProfile == state.activeProfile && current.effectiveParentRules == state.effectiveParentRules &&
                    current.showOnDemandTab && !current.isProfilePickerVisible && !current.isProfileSelectionRequired &&
                    current.plex == state.plex && current.jellyfin == state.jellyfin && current.iptvVod == state.iptvVod &&
                    current.enabledModules == state.enabledModules && current.sources == state.sources
                ) hit.open(viewModel)
            },
            initialQuery = state.guideSearchQuery,
            nowSec = searchNowSec,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            channelPrefs = state.channelPrefs,
            epgByChannelId = state.epgByChannelId,
            onSearchChannels = { q -> viewModel.searchGuideChannels(q) },
            onSelectChannel = { ch ->
                detailReturnFocus = null
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                viewModel.openChannelInSinglePlayer(ch)
            },
            onJumpToGuideChannel = { ch ->
                detailReturnFocus = null
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                windowStep.intValue = 0
                viewModel.focusChannelInGuide(ch.channelId)
            },
            onSearch = { q -> viewModel.searchGuidePrograms(q) },
            onSelectHit = { hit ->
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
                val prog = hit.program
                val isLive = searchNowSec in prog.startEpochSec until prog.endEpochSec
                val allowCatchup = !replaysLocked
                val isPastCatchup = allowCatchup && prog.endEpochSec <= searchNowSec && StreamUrlResolver.isCatchupAvailable(hit.channel, prog, searchNowSec)
                when {
                    isLive -> {
                        detailReturnFocus = null
                        viewModel.openChannelInSinglePlayer(hit.channel, guideProgramStartSec = prog.startEpochSec.takeIf { state.tvGuideGridMode })
                    }
                    isPastCatchup -> {
                        detailReturnFocus = null
                        viewModel.openCatchupProgram(hit.channel, prog)
                    }
                    else -> {
                        detailReturnFocus = searchBtnFocusRequester
                        detailTarget = hit.channel to prog
                    }
                }
            },
            onDismiss = {
                detailReturnFocus = null
                showGuideSearch = false
                viewModel.clearGuideSearchQuery()
            },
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
}

@Composable
private fun <T> rememberGuideHits(query: String, scope: Any, search: suspend (String) -> List<T>): List<T>? {
    var hits by remember(query, scope) { mutableStateOf<List<T>?>(null) }
    val currentSearch by rememberUpdatedState(search)
    LaunchedEffect(query, scope) {
        if (query.isBlank()) return@LaunchedEffect
        delay(200L)
        hits = guideSearchHits { currentSearch(query) }
    }
    return hits
}

@Composable
private fun GuideProgramSearchDialog(
    catalog: MainUiState,
    guideStore: DialbirdStore,
    onLibraryHit: (GuideLibraryHit) -> Unit,
    initialQuery: String = "",
    nowSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    epgByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
    onSearchChannels: suspend (String) -> List<ChannelEntity> = { emptyList() },
    onSelectChannel: (ChannelEntity) -> Unit = {},
    onJumpToGuideChannel: ((ChannelEntity) -> Unit)? = null,
    onSearch: suspend (String) -> List<EpgSearchResult>,
    onSelectHit: (EpgSearchResult) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery) }
    val owner = catalog.activeProfile.id
    val allowSaved = guideStore.savedGuideSearches.allowed(owner)
    var saved by remember(owner, allowSaved) { mutableStateOf<SavedGuideSearch?>(null) }
    var showSaved by remember(owner, allowSaved) { mutableStateOf(false) }
    val term = query.trim()
    val tv = catalog.isTvDevice
    val libraryEnabled = tv && catalog.showOnDemandTab && !catalog.isProfilePickerVisible
    val scope = remember(
        catalog.activeProfile, catalog.effectiveParentRules, catalog.visibleChannels, saved, activeTimeZone.id,
        catalog.recordings.takeIf { saved?.excludeRecorded == true },
        catalog.dispatcharrRecordings.takeIf { saved?.excludeRecorded == true },
    ) { Any() }
    val channelHits = rememberGuideHits(term, scope) { onSearchChannels(it).distinctBy { ch -> ch.channelId } }
    val programHits = rememberGuideHits(term, scope) {
        val preset = saved
        (if (preset != null) guideStore.runSavedGuideSearch(owner, preset) else onSearch(it))
            .distinctBy { hit -> hit.channel.channelId to hit.program.startEpochSec }
    }
    val libraryScope = remember(scope, catalog.iptvVod, catalog.plex, catalog.jellyfin, catalog.enabledModules,
        catalog.sources, catalog.iptvVodEnabled, libraryEnabled) { Any() }
    val libraryHits = if (libraryEnabled) rememberGuideHits(term, libraryScope) { searchGuideLibrary(catalog, it) }
        else emptyList()
    var selectedTab by remember(libraryEnabled) { mutableStateOf(GuideSearchTab.CHANNELS) }
    val channelResults = if ((!tv && saved == null) || (tv && selectedTab == GuideSearchTab.CHANNELS)) channelHits.orEmpty() else emptyList()
    val results = if (!tv || selectedTab == GuideSearchTab.PROGRAMS) programHits.orEmpty() else emptyList()
    val library = if (selectedTab == GuideSearchTab.LIBRARY) libraryHits.orEmpty() else emptyList()
    val searching = if (!tv) channelHits == null || programHits == null else when (selectedTab) {
        GuideSearchTab.CHANNELS -> channelHits == null
        GuideSearchTab.PROGRAMS -> programHits == null
        GuideSearchTab.LIBRARY -> libraryHits == null
    }
    val searchFocus = remember { FocusRequester() }
    val positions = remember(term, scope) { GuideSearchPositions() }
    val lists = remember(term, scope) { GuideSearchTab.entries.associateWith { LazyListState() } }
    val listState = lists.getValue(selectedTab)
    val keys = remember(channelResults, results, library) {
        channelResults.map { "gs_ch_${it.channelId}" } +
            results.map { "gs_${it.channel.channelId}_${it.program.startEpochSec}" } + library.map { it.key }
    }
    var pending by remember(term, scope) { mutableStateOf<Pair<GuideSearchTab, Int>?>(null) }
    val rowTargets = remember(term, scope) { mutableMapOf<String, FocusRequester>() }
    val tabTargets = remember { GuideSearchTab.entries.associateWith { FocusRequester() } }
    val requested = pending
    val requestedIndex = requested?.takeIf { it.first == selectedTab }?.let {
        positions.target(selectedTab, keys, it.second)
    }
    val targetKey = requestedIndex?.let { keys[it] }
    fun rowModifier(id: String): Modifier = if (tv) Modifier.focusRequester(rowTargets.getOrPut(id) { FocusRequester() }) else Modifier
    LaunchedEffect(requested, selectedTab, keys, searching) {
        if (requested == null || requested.first != selectedTab || searching) return@LaunchedEffect
        if (requestedIndex != null && targetKey != null) {
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == targetKey }) listState.scrollToItem(requestedIndex)
            withFrameNanos { }
            val focused = runCatching { rowTargets[targetKey]?.requestFocus() }.getOrNull()
            if (focused != true) runCatching { tabTargets.getValue(selectedTab).requestFocus() }
        }
        pending = null
    }

    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    if (showSaved && allowSaved) {
        SavedGuideSearchDialog(
            guideStore.savedGuideSearches, owner, term, saved,
            onRun = {
                saved = it
                query = it.query
                selectedTab = GuideSearchTab.PROGRAMS
                showSaved = false
            },
            onRemoved = {
                saved = null
                showSaved = false
            },
            onDismiss = { showSaved = false },
        )
        return
    }
    AdaptiveDialogScaffold(
        title = stringResource(if (libraryEnabled) Res.string.common_search else Res.string.guide_search_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = searchFocus,
    ) {
        val voiceSearchGuideDesc = stringResource(Res.string.a11y_voice_search_guide)
        val voiceSearchGuidePrompt = stringResource(Res.string.guide_search_voice_prompt)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ClubhouseTextField(
                value = query,
                onValueChange = {
                    saved = null
                    query = it
                },
                label = { Text(stringResource(Res.string.guide_search_input_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f).focusRequester(searchFocus),
            )
            if (isVoiceAvailable && launchVoice != null) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_voice),
                    accentTint = DialbirdGold,
                    contentDescription = voiceSearchGuideDesc,
                    onClick = {
                        launchVoice(voiceSearchGuidePrompt) { spoken ->
                            saved = null
                            query = spoken
                        }
                    },
                )
            }
            if (query.isNotBlank()) {
                DialbirdActionPill(stringResource(Res.string.common_clear)) {
                    saved = null
                    query = ""
                    runCatching { searchFocus.requestFocus() }
                }
            }
        }
        if (allowSaved) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DialbirdActionPill(stringResource(Res.string.guide_saved_searches), selected = saved != null) { showSaved = true }
                saved?.let { active ->
                    DialbirdActionPill(active.name + " · " + stringResource(Res.string.common_reset)) { saved = null }
                }
            }
        }
        if (tv && term.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (tab in GuideSearchTab.entries) {
                    if (tab == GuideSearchTab.LIBRARY && !libraryEnabled) continue
                    val (label, count) = when (tab) {
                        GuideSearchTab.CHANNELS -> Res.string.nav_channels_short to channelHits?.size
                        GuideSearchTab.PROGRAMS -> Res.string.browse_matching_shows to programHits?.size
                        GuideSearchTab.LIBRARY -> Res.string.nav_on_demand_short to libraryHits?.size
                    }
                    val activate = {
                        selectedTab = tab
                        pending = tab to 0
                    }
                    DialbirdActionPill(
                        label = "${stringResource(label)} (${count ?: "…"})",
                        selected = tab == selectedTab,
                        selectable = true,
                        focusRequester = tabTargets.getValue(tab),
                        modifier = Modifier.onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown || !event.isDpadDownKey()) false
                            else { activate(); true }
                        },
                        onClick = activate,
                    )
                }
            }
            if (selectedTab == GuideSearchTab.LIBRARY) {
                Text(stringResource(Res.string.guide_library_scope), color = DialbirdTextMuted, fontSize = 12.sp)
            }
        }
        when {
            query.isBlank() -> {
                Text(
                    stringResource(Res.string.guide_search_hint),
                    color = DialbirdTextMuted,
                    fontSize = 12.sp,
                )
            }
            searching && keys.isEmpty() -> {
                Text(stringResource(if (tv) Res.string.common_loading else Res.string.guide_searching_schedule), color = DialbirdTextMuted, fontSize = 13.sp)
            }
            keys.isEmpty() -> {
                Text(stringResource(if (tv) Res.string.guide_tab_empty else Res.string.guide_search_no_results), color = DialbirdTextMuted, fontSize = 13.sp)
            }
            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).onPreviewKeyEvent { event ->
                        if (!tv || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        if (event.isBackOrEscapeKey()) {
                            pending = null
                            return@onPreviewKeyEvent runCatching { tabTargets.getValue(selectedTab).requestFocus() }.getOrDefault(false)
                        }
                        val page = (listState.layoutInfo.visibleItemsInfo.size - 1).coerceAtLeast(1)
                        val delta = when {
                            event.isPageUpKey() || event.isChannelUpKey() -> -page
                            event.isPageDownKey() || event.isChannelDownKey() -> page
                            else -> return@onPreviewKeyEvent false
                        }
                        pending = selectedTab to delta
                        true
                    },
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (channelResults.isNotEmpty()) {
                        if (!tv) item(key = "gs_hdr_channels") {
                            Text(
                                text = "${stringResource(Res.string.nav_channels_short)} (${channelResults.size})",
                                color = DialbirdAccentText,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        items(channelResults, key = { "gs_ch_${it.channelId}" }) { ch ->
                            val pref = channelPrefs[ch.channelId]
                            val dispTitle = pref?.customTitle?.takeIf { it.isNotBlank() } ?: ch.title
                            val numPrefix = ch.channelNumber?.let { "$it · " }.orEmpty()
                            val nowProg = EpgSelectionPolicy.selectCurrentAndNext(epgByChannelId[ch.channelId].orEmpty(), nowSec).first
                            val rawGroupLabel = pref?.customGroup?.takeIf { it.isNotBlank() } ?: ch.bucket.ifBlank { ch.rawGroup }
                            val groupLabel = DialbirdStringMappers.localizedBucketLabel(rawGroupLabel)
                            val subText = if (nowProg != null && nowProg.title.isNotBlank()) {
                                "$groupLabel · ${nowProg.title}"
                            } else {
                                groupLabel
                            }
                            val id = "gs_ch_${ch.channelId}"
                            DialbirdDoubleRingCard(
                                modifier = rowModifier(id),
                                onFocused = { positions.focused(selectedTab, keys, id) },
                                onClick = { onSelectChannel(ch) },
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ChannelBadgeOrLogo(ch, size = 34.dp)
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = "$numPrefix$dispTitle",
                                                color = DialbirdWhite,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                        }
                                        if (subText.isNotBlank()) {
                                            Text(
                                                text = subText,
                                                color = DialbirdTextMuted,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    if (onJumpToGuideChannel != null) {
                                        DialbirdActionPill(
                                            label = stringResource(Res.string.nav_guide_short),
                                            maxLines = 1,
                                            onClick = { onJumpToGuideChannel(ch) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    items(library, key = { it.key }) { hit ->
                        DialbirdDoubleRingCard(
                            modifier = rowModifier(hit.key),
                            onFocused = { positions.focused(selectedTab, keys, hit.key) },
                            onClick = { onLibraryHit(hit) },
                        ) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(hit.title, Modifier.weight(1f), color = DialbirdWhite, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                DialbirdMetadataTag(hit.provider, DialbirdAccentText)
                            }
                        }
                    }
                    if (!tv && results.isNotEmpty()) {
                        item(key = "gs_hdr_programs") {
                            Text(
                                text = "${stringResource(Res.string.nav_guide_short)} (${results.size})",
                                color = DialbirdAccentText,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = if (channelResults.isNotEmpty()) 6.dp else 0.dp),
                            )
                        }
                    }
                    items(results, key = { "gs_${it.channel.channelId}_${it.program.startEpochSec}" }) { hit ->
                        val prog = hit.program
                        val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
                        val isPastCatchup = prog.endEpochSec <= nowSec && StreamUrlResolver.isCatchupAvailable(hit.channel, prog, nowSec)
                        val dayStr = LocaleFormatters.formatDayDate(
                            epochMillis = prog.startEpochSec * 1000L,
                            zoneId = activeTimeZone.toZoneId(),
                            locale = activeLocale,
                        )
                        val timeRange = LocaleFormatters.bidiWrap(
                            "${formatEpochClock(prog.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                            isRtl,
                        )
                        val id = "gs_${hit.channel.channelId}_${hit.program.startEpochSec}"
                        DialbirdDoubleRingCard(
                            modifier = rowModifier(id),
                            onFocused = { positions.focused(selectedTab, keys, id) },
                            onClick = { onSelectHit(hit) },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ChannelBadgeOrLogo(hit.channel, size = 34.dp)
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = prog.title.ifBlank { hit.channel.title },
                                            color = DialbirdWhite,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        when {
                                            isLive -> DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                                            isPastCatchup -> DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdAccentText)
                                            else -> DialbirdMetadataTag(stringResource(Res.string.common_upcoming), DialbirdTextMuted)
                                        }
                                    }
                                    Text(
                                        text = "${hit.channel.title} · $dayStr · $timeRange",
                                        color = DialbirdTextMuted,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (prog.description.isNotBlank()) {
                                        Text(
                                            text = prog.description,
                                            color = DialbirdTextSubtle,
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
    }
}

@Stable
private class GuideSpotlightFocusState(
    initialChannelId: String? = null,
    initialProgramStart: Long? = null,
    initialAnchorEpoch: Long = 0L,
) {
    var focusedChannelId by mutableStateOf(initialChannelId)
    var focusedProgramStart by mutableStateOf(initialProgramStart)
    // Navigation bookkeeping fields read only in key handlers / vertical jumps (no lazy row recomposition).
    var focusedRowIndex: Int by mutableIntStateOf(0)
    var anchorTimeEpoch: Long = initialAnchorEpoch
    var isVerticalJumping: Boolean = false
}

private val GuideBarShape = RoundedCornerShape(10.dp)
private val GuideTimeHeaderShape = RoundedCornerShape(8.dp)
private val GuideSpotlightShape = RoundedCornerShape(10.dp)
private val GuidePreviewShape = RoundedCornerShape(8.dp)
private val GuideCellShape = RoundedCornerShape(6.dp)

private fun shouldShowPinnedGuideSpotlight(
    isPhoneCompact: Boolean,
    previewInGuide: Boolean,
    autoPreviewInGuide: Boolean,
    isCastActive: Boolean,
    guidePreviewChannelId: String?,
): Boolean {
    if (isPhoneCompact) return false
    val pinPermanently = GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
        isPhoneCompact = false,
        previewInGuideEnabled = previewInGuide,
        autoPreviewOnScrollEnabled = autoPreviewInGuide,
        isCastActive = isCastActive,
    )
    val hasActivePreview = previewInGuide && !isCastActive && guidePreviewChannelId != null
    return hasActivePreview || pinPermanently
}

@Composable
private fun GuideSpotlightBanner(
    spotlightState: GuideSpotlightFocusState,
    channels: List<ChannelEntity>,
    activePreview: ChannelEntity?,
    previewHasSlot: Boolean,
    previewRenderedChannelId: String?,
    guidePreviewChannelId: String?,
    autoPreviewEnabled: Boolean,
    pinSpotlightPermanently: Boolean,
    reservePreviewFrame: Boolean,
    lazyProgramSlot: (String) -> MutableState<List<EpgProgramEntity>?>,
    epgByChannelId: Map<String, List<EpgProgramEntity>>,
    favoriteChannelIds: Set<String>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    isPhoneCompact: Boolean,
    viewModel: DialbirdStore,
    onToggleFavorite: (ChannelEntity) -> Unit,
    onRestoreFocusAfterStop: (() -> Unit)? = null,
) {
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val focusedId = spotlightState.focusedChannelId
    val focusedStart = spotlightState.focusedProgramStart
    val focusedRowIdx = spotlightState.focusedRowIndex
    val explicitFocused = remember(channels, focusedId, focusedRowIdx) {
        if (focusedId == null) {
            null
        } else {
            channels.getOrNull(focusedRowIdx)?.takeIf { it.channelId == focusedId }
                ?: channels.firstOrNull { it.channelId == focusedId }
        }
    }
    val fCh = explicitFocused ?: activePreview ?: channels.firstOrNull()
    val bannerId = fCh?.channelId
    val bannerLazyPrograms = bannerId?.let { lazyProgramSlot(it).value }
    val fProg by remember(bannerId, focusedId, focusedStart, bannerLazyPrograms, epgByChannelId[bannerId], nowSecState) {
        derivedStateOf {
            val id = bannerId ?: return@derivedStateOf null
            val currentPrograms = epgByChannelId[id].orEmpty()
            val explicitStart = focusedStart?.takeIf { id == focusedId }
            val selected = explicitStart?.let { start ->
                (bannerLazyPrograms ?: currentPrograms).firstOrNull { it.startEpochSec == start }
            }
            selected ?: EpgSelectionPolicy.selectCurrentAndNext(currentPrograms, nowSecState.value).first
        }
    }
    val titleFontFamily = if (isTv || DialbirdLocales.needsSystemFont(activeLocale)) FontFamily.Default else FontFamily.Serif
    val isLiveProg by remember(fProg, nowSecState) {
        derivedStateOf {
            val cur = nowSecState.value
            val prog = fProg
            prog != null && cur in prog.startEpochSec until prog.endEpochSec
        }
    }
    val isPastCatchup by remember(fProg, fCh, nowSecState) {
        derivedStateOf {
            val cur = nowSecState.value
            val prog = fProg
            prog != null && fCh != null && prog.endEpochSec <= cur &&
                StreamUrlResolver.isCatchupAvailable(fCh, prog, cur)
        }
    }
    val timeRangeText = remember(fProg?.startEpochSec, fProg?.endEpochSec, activeTimeZone, use24HourTime, activeLocale, isRtl) {
        val prog = fProg ?: return@remember ""
        LocaleFormatters.bidiWrap(
            "${formatEpochClock(prog.startEpochSec, activeTimeZone, use24HourTime, activeLocale)} – ${formatEpochClock(prog.endEpochSec, activeTimeZone, use24HourTime, activeLocale)}",
            isRtl,
        )
    }
    val preview: @Composable () -> Unit = {
        if ((previewHasSlot || reservePreviewFrame) && !isPhoneCompact) {
            val previewW = if (isTv) 112.dp else 132.dp
            val previewH = if (isTv) 63.dp else 74.dp
            val matchingPreview = previewHasSlot && guidePreviewChannelId == bannerId
            Box(
                modifier = Modifier
                    .width(previewW)
                    .height(previewH)
                    .clip(GuidePreviewShape)
                    .border(
                        1.5.dp,
                        if (matchingPreview) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdBorderSubtle,
                        GuidePreviewShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (matchingPreview) {
                    PlatformVideoSurface(
                        slotId = 0,
                        aspectMode = VideoAspectMode.FILL,
                        useTextureView = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (!matchingPreview || previewRenderedChannelId != guidePreviewChannelId) {
                    Box(
                        modifier = Modifier.matchParentSize().background(DialbirdDrawerBlack),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (fCh != null) ChannelBadgeOrLogo(channel = fCh, size = 40.dp)
                    }
                }
            }
        } else if (fCh != null && !isPhoneCompact) {
            ChannelBadgeOrLogo(channel = fCh, size = 48.dp)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .focusGroup()
            .clip(GuideSpotlightShape)
            .drawWithCache {
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = 10.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val railW = 2.5.dp.toPx()
                val railX = if (isRtl) size.width - railW else 0f
                val fill = palette.card
                val border = palette.cardDivider
                val rail = palette.accentText.copy(alpha = 0.85f)
                onDrawBehind {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawRect(rail, topLeft = Offset(railX, 0f), size = Size(railW, size.height))
                    drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .padding(start = 14.dp, end = 12.dp, top = if (isTv) 6.dp else 10.dp, bottom = if (isTv) 6.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!isTv) preview()
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (fCh != null) {
                    fCh.channelNumber?.let { num ->
                        Text(
                            text = num.toString(),
                            color = DialbirdTextMuted,
                            style = com.dialbird.app.ui.theme.TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = fCh.title,
                        modifier = Modifier.weight(1f, fill = false),
                        color = com.dialbird.app.ui.theme.DialbirdAccentText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                fProg?.let { bannerProg ->
                    if (isLiveProg) DialbirdMetadataTag(stringResource(Res.string.common_live), DialbirdLiveGreen)
                    if (isPastCatchup) DialbirdMetadataTag(stringResource(Res.string.common_catchup), com.dialbird.app.ui.theme.DialbirdAccentText)
                    if (bannerProg.isNew) DialbirdMetadataTag(stringResource(Res.string.common_new), com.dialbird.app.ui.theme.DialbirdAccentText)
                }
            }
            Text(
                fontFamily = titleFontFamily,
                text = fProg?.title?.ifBlank { stringResource(Res.string.guide_live_broadcast) } ?: stringResource(Res.string.guide_schedule_unavailable),
                color = DialbirdWhite,
                fontSize = if (isTv) 16.sp else 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val prog = fProg
            if (prog != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = timeRangeText,
                        color = DialbirdTextMuted,
                        style = com.dialbird.app.ui.theme.TabularTextStyle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    if (isLiveProg && prog.endEpochSec > prog.startEpochSec) {
                        val trackCol = palette.cardDivider
                        val fillCol = palette.accentText
                        Spacer(
                            modifier = Modifier
                                .width(72.dp)
                                .height(3.dp)
                                .drawBehind {
                                    val dur = (prog.endEpochSec - prog.startEpochSec).coerceAtLeast(1L).toFloat()
                                    val frac = ((nowSecState.value - prog.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                    val r = CornerRadius(size.height / 2f)
                                    drawRoundRect(trackCol, cornerRadius = r)
                                    val fw = size.width * frac
                                    if (fw > 0f) {
                                        val left = if (isRtl) size.width - fw else 0f
                                        drawRoundRect(fillCol, topLeft = Offset(left, 0f), size = Size(fw, size.height), cornerRadius = r)
                                    }
                                },
                        )
                    }
                }
                if (!isTv && prog.description.isNotBlank()) {
                    Text(
                        text = prog.description,
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else if (!isTv) {
                val bucketText = fCh?.bucket?.let { DialbirdStringMappers.localizedBucketLabel(it) }.orEmpty()
                if (bucketText.isNotBlank()) {
                    Text(
                        text = bucketText,
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (fCh != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                DialbirdActionPill(stringResource(Res.string.guide_watch_live), accentTint = DialbirdLiveGreen, maxLines = 1) {
                    viewModel.openChannelInSinglePlayer(fCh, guideProgramStartSec = fProg?.startEpochSec)
                }
                DialbirdFavoritePill(
                    isFavorite = fCh.channelId in favoriteChannelIds,
                    onClick = { onToggleFavorite(fCh) },
                )
                if (!autoPreviewEnabled && guidePreviewChannelId != null) {
                    DialbirdActionPill(
                        label = "✕",
                        maxLines = 1,
                        contentDescription = stringResource(Res.string.a11y_stop_preview),
                        onClick = {
                            if (isTv && !viewModel.uiState.value.isTvDevice) {
                                onRestoreFocusAfterStop?.invoke()
                            }
                            viewModel.stopGuidePreview(restoreDirectoryFocus = isTv)
                        },
                    )
                }
            }
        }
        if (isTv) preview()
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun VirtualizedTimelineEpgView(
    state: MainUiState,
    viewModel: DialbirdStore,
    channels: List<ChannelEntity>,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    previewVisible: Boolean,
    listState: LazyListState,
    targetChannelId: String?,
    currentlyPlayingChannelId: String? = null,
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
    windowStep: MutableIntState,
    showDateJump: Boolean,
    onCloseDateJump: () -> Unit,
    onOpenLive: (ChannelEntity) -> Unit,
    onOpenProgramDetail: (ChannelEntity, EpgProgramEntity, FocusRequester?) -> Unit,
    onChannelLongClick: (ChannelEntity) -> Unit,
    onToggleFavorite: (ChannelEntity) -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Keep time labels readable as the navigation rail and window width change.
    var windowStepOffset by windowStep
    // D-58: slots align to local :00/:30 in the guide's active zone (not UTC half-hours).
    val guideZoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val slotFloorSec by remember(nowSecState, guideZoneId) {
        derivedStateOf { GuideTimeGrid.localSlotFloorSec(nowSecState.value, guideZoneId) }
    }
    // D-58: a paged (non-"Now") window keeps its absolute start when the clock crosses a slot boundary.
    val lastSlotFloor = remember { LongArray(1) { slotFloorSec } }
    LaunchedEffect(slotFloorSec) {
        val previous = lastSlotFloor[0]
        lastSlotFloor[0] = slotFloorSec
        val rebased = GuideTimeGrid.rebaseStepOffset(
            stepOffset = windowStepOffset,
            previousFloorSec = previous,
            newFloorSec = slotFloorSec,
            minStep = MIN_GUIDE_STEP_OFFSET,
            maxStep = MAX_GUIDE_STEP_OFFSET,
        )
        if (rebased != windowStepOffset) windowStepOffset = rebased
    }
    val windowStartSec = slotFloorSec + (windowStepOffset * 1800L)
    val channelColWidth = if (isPhoneCompact) (maxWidth * 0.4f).coerceIn(144.dp, 160.dp)
        else (maxWidth * 0.26f).coerceIn(148.dp, 208.dp)
    val slotCount = if (isPhoneCompact) 6 else ((maxWidth - channelColWidth) / 96.dp).toInt().coerceIn(2, 6)
    val pan = rememberScrollState()
    val gridWidth = 104.dp * slotCount
    val windowEndSec = windowStartSec + (slotCount * 1800L)

    // Isolate spotlight focus state so D-pad navigation recomposes ONLY GuideSpotlightBanner, not the grid rows.
    val spotlightState = remember {
        val initialId = state.guidePreviewChannelId?.takeIf { id -> channels.any { it.channelId == id } }
            ?: targetChannelId?.takeIf { id -> channels.any { it.channelId == id } }
            ?: channels.firstOrNull()?.channelId
        val initialRow = if (initialId != null) {
            channels.indexOfFirst { it.channelId == initialId }.coerceAtLeast(0)
        } else {
            0
        }
        GuideSpotlightFocusState(
            initialChannelId = initialId,
            initialAnchorEpoch = slotFloorSec,
        ).apply { focusedRowIndex = initialRow }
    }
    LaunchedEffect(channels, targetChannelId, state.guidePreviewChannelId) {
        val currentId = spotlightState.focusedChannelId
        if (currentId == null || channels.none { it.channelId == currentId }) {
            val seededId = state.guidePreviewChannelId?.takeIf { id -> channels.any { it.channelId == id } }
                ?: targetChannelId?.takeIf { id -> channels.any { it.channelId == id } }
                ?: channels.firstOrNull()?.channelId
            spotlightState.focusedChannelId = seededId
            spotlightState.focusedRowIndex = if (seededId != null) {
                channels.indexOfFirst { it.channelId == seededId }.coerceAtLeast(0)
            } else {
                0
            }
        }
    }
    val eligibleForGridScrollSettle = !state.isTvDevice && !isPhoneCompact && previewVisible && state.autoPreviewInGuide && channels.isNotEmpty()
    val gridScrollEntriesById = remember(channels, eligibleForGridScrollSettle) {
        if (eligibleForGridScrollSettle) {
            HashMap<String, Pair<Int, ChannelEntity>>(channels.size).apply {
                channels.forEachIndexed { idx, ch -> put(ch.channelId, idx to ch) }
            }
        } else {
            emptyMap()
        }
    }
    LaunchedEffect(listState, channels, eligibleForGridScrollSettle) {
        if (!eligibleForGridScrollSettle) return@LaunchedEffect
        var wasScrolling = listState.isScrollInProgress
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (wasScrolling && !scrolling) {
                val info = listState.layoutInfo
                val minBottom = info.viewportStartOffset
                var fallbackEntry: Pair<Int, ChannelEntity>? = null
                var settledEntry: Pair<Int, ChannelEntity>? = null
                for (item in info.visibleItemsInfo) {
                    val keyStr = item.key?.toString()
                    if (keyStr == null || keyStr == "guide_spotlight_header") continue
                    val entry = gridScrollEntriesById[keyStr] ?: continue
                    if (fallbackEntry == null) fallbackEntry = entry
                    if (item.offset + item.size / 2 >= minBottom) {
                        settledEntry = entry
                        break
                    }
                }
                val chosen = settledEntry ?: fallbackEntry
                if (chosen != null) {
                    spotlightState.focusedRowIndex = chosen.first
                    spotlightState.focusedChannelId = chosen.second.channelId
                    spotlightState.focusedProgramStart = null
                }
            }
            wasScrolling = scrolling
        }
    }
    var activeProgramRestoreStart by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(windowStepOffset) {
        if (spotlightState.anchorTimeEpoch < windowStartSec || spotlightState.anchorTimeEpoch >= windowEndSec) {
            spotlightState.anchorTimeEpoch = windowStartSec + 900L
        }
    }
    LaunchedEffect(state.tvGuideReplaysOnly) {
        if (state.tvGuideReplaysOnly && windowStepOffset >= 0 && state.lastReturnedProgramStartSec == null) {
            windowStepOffset = (-2).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET)
        }
    }
    LaunchedEffect(state.pendingDirectoryFocusRestore, state.returnToDirectoryFocusSeq, state.lastReturnedProgramStartSec) {
        val retStart = state.lastReturnedProgramStartSec
        if (state.pendingDirectoryFocusRestore && retStart != null) {
            activeProgramRestoreStart = retStart
            val wStart = slotFloorSec + (windowStepOffset * 1800L)
            val wEnd = wStart + (slotCount * 1800L)
            if (retStart < wStart || retStart >= wEnd) {
                windowStepOffset = ReplayGuideFilterPolicy.computeRestoreStepOffset(
                    programStartSec = retStart,
                    slotFloorSec = slotFloorSec,
                    minStep = MIN_GUIDE_STEP_OFFSET,
                    maxStep = MAX_GUIDE_STEP_OFFSET,
                )
            }
            if (state.lastReturnedChannelId != null) {
                spotlightState.focusedChannelId = state.lastReturnedChannelId
            }
            spotlightState.focusedProgramStart = retStart
            spotlightState.anchorTimeEpoch = retStart
        }
    }
    val guideSources = remember(state.sources) {
        state.sources.filter { it.enabled }.map { Triple(it.id, it.priority, it.epgOffsetMinutes) }
    }
    val lazyWindowPrograms = remember(state.epgRevision, guideSources, state.channelPrefs) {
        HashMap<String, MutableState<List<EpgProgramEntity>?>>()
    }
    val lazyProgramSlot: (String) -> MutableState<List<EpgProgramEntity>?> = remember(lazyWindowPrograms) {
        { channelId -> lazyWindowPrograms.getOrPut(channelId) { mutableStateOf(null) } }
    }
    val loadedRangeByChannel = remember(state.epgRevision, guideSources, state.channelPrefs) {
        HashMap<String, LongRange>()
    }
    val lruWindowCache = remember(state.epgRevision, guideSources, state.channelPrefs, lazyWindowPrograms, loadedRangeByChannel) {
        object : LinkedHashMap<String, List<EpgProgramEntity>>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<EpgProgramEntity>>?): Boolean {
                val evict = size > 180
                if (evict && eldest != null) {
                    lazyWindowPrograms.remove(eldest.key)?.value = null
                    loadedRangeByChannel.remove(eldest.key)
                }
                return evict
            }
        }
    }

    // Fetch past (< -2h) or future (> +18h) programs lazily into bounded 180-channel LRU cache
    // without clearing existing entries at :00/:30 ticks or time paging (P1-GUIDE-01).
    LaunchedEffect(windowStartSec, windowEndSec, channels, state.epgRevision, guideSources, state.channelPrefs) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            val first = (visible.firstOrNull()?.index ?: listState.firstVisibleItemIndex) - 5
            val last = (visible.lastOrNull()?.index ?: (listState.firstVisibleItemIndex + 12)) + 5
            Triple(
                first.coerceAtLeast(0),
                last.coerceAtMost(channels.lastIndex),
                spotlightState.focusedChannelId,
            )
        }
            .distinctUntilChanged()
            .collectLatest { (firstIdx, lastIdx, focusedId) ->
                val slice = if (channels.isNotEmpty() && firstIdx <= lastIdx) {
                    channels.subList(firstIdx, lastIdx + 1)
                } else {
                    emptyList()
                }
                val fChTarget = if (focusedId != null && slice.none { it.channelId == focusedId }) {
                    channels.getOrNull(spotlightState.focusedRowIndex)?.takeIf { it.channelId == focusedId }
                        ?: channels.firstOrNull { it.channelId == focusedId }
                } else {
                    null
                }
                val targetChannels = if (fChTarget != null) {
                    slice + fChTarget
                } else {
                    slice
                }
                val missing = ArrayList<ChannelEntity>()
                for (ch in targetChannels) {
                    val covered = loadedRangeByChannel[ch.channelId]
                    val cached = lruWindowCache[ch.channelId]
                    if (cached == null || covered == null || windowStartSec < covered.first || windowEndSec > covered.last) {
                        missing.add(ch)
                    }
                }
                if (missing.isNotEmpty()) {
                    val fetchFrom = windowStartSec - 1800L
                    val fetchTo = windowEndSec + 1800L
                    val loaded = try {
                        viewModel.loadProgramsForWindow(missing, fetchFrom, fetchTo)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                    if (loaded != null) {
                        for (ch in missing) {
                            val progs = loaded[ch.channelId].orEmpty()
                            loadedRangeByChannel[ch.channelId] = fetchFrom..fetchTo
                            lruWindowCache[ch.channelId] = progs
                            lazyProgramSlot(ch.channelId).value = progs
                        }
                    }
                }
            }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Spotlight Banner + Preview-in-Guide
        val activePreview = remember(state.guidePreviewChannelId, channels) {
            state.guidePreviewChannelId?.let { id -> channels.firstOrNull { it.channelId == id } }
        }
        LaunchedEffect(state.guidePreviewChannelId, activePreview?.channelId) {
            if (state.guidePreviewChannelId != null && activePreview == null) viewModel.stopGuidePreview()
        }
        val slotsMap by viewModel.playbackEngine.slots.collectAsStateMultiplatform()
        val slot0 = slotsMap[0]
        val previewHasSlot = !isPhoneCompact && state.previewInGuide && !state.cast.isConnectingOrConnected && state.guidePreviewChannelId != null && slot0 != null
        val previewRenderedChannelId = slot0?.channelId?.takeIf {
            slot0.status != SlotPlaybackStatus.ERROR && slot0.firstFrameRendered
        }
        // Debounced scroll-dwell auto-preview (avoids connection storms during rapid D-pad scrolling).
        val dwellTargetChannelId = GuideAutoPreviewPolicy.dwellTargetChannelId(
            focusedChannelId = spotlightState.focusedChannelId,
            currentPreviewChannelId = state.guidePreviewChannelId,
            previewInGuideEnabled = state.previewInGuide,
            autoPreviewOnScrollEnabled = state.autoPreviewInGuide,
            isGridMode = state.tvGuideGridMode,
            isPhoneCompact = isPhoneCompact,
            isCastActive = state.cast.isConnectingOrConnected,
            isSinglePlayerOpen = state.singlePlayer.isSinglePlayerOpen,
            isHostForeground = state.isHostForeground,
        )
        LaunchedEffect(dwellTargetChannelId, channels) {
            val id = dwellTargetChannelId ?: return@LaunchedEffect
            kotlinx.coroutines.delay(GuideAutoPreviewPolicy.DWELL_DELAY_MS)
            val ch = channels.firstOrNull { it.channelId == id } ?: return@LaunchedEffect
            viewModel.previewChannelInGuide(ch)
        }
        // UI-P1-16: Never auto-collapse a sibling above LazyColumn mid-scroll (causes 90dp jump!).
        // Keep the banner pinned while live preview plays OR while auto-preview on scroll is enabled.
        val activeLocale = rememberActiveDialbirdLocale()
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val pinSpotlightPermanently = GuideAutoPreviewPolicy.shouldPinSpotlightHeaderPermanently(
            isPhoneCompact = isPhoneCompact,
            previewInGuideEnabled = state.previewInGuide,
            autoPreviewOnScrollEnabled = state.autoPreviewInGuide,
            isCastActive = state.cast.isConnectingOrConnected,
        )
        val hasActiveGuidePreview = !isPhoneCompact &&
            state.previewInGuide &&
            !state.cast.isConnectingOrConnected &&
            state.guidePreviewChannelId != null
        val showPinnedSpotlight = shouldShowPinnedGuideSpotlight(
            isPhoneCompact = isPhoneCompact,
            previewInGuide = state.previewInGuide,
            autoPreviewInGuide = state.autoPreviewInGuide,
            isCastActive = state.cast.isConnectingOrConnected,
            guidePreviewChannelId = state.guidePreviewChannelId,
        )
        val showScrollableSpotlight = !isPhoneCompact && !showPinnedSpotlight

        if (showPinnedSpotlight) {
            GuideSpotlightBanner(
                spotlightState = spotlightState,
                channels = channels,
                activePreview = activePreview,
                previewHasSlot = previewHasSlot,
                previewRenderedChannelId = previewRenderedChannelId,
                guidePreviewChannelId = state.guidePreviewChannelId,
                autoPreviewEnabled = state.autoPreviewInGuide,
                pinSpotlightPermanently = pinSpotlightPermanently,
                reservePreviewFrame = pinSpotlightPermanently || hasActiveGuidePreview,
                lazyProgramSlot = lazyProgramSlot,
                epgByChannelId = state.epgByChannelId,
                favoriteChannelIds = state.favoriteChannelIds,
                nowSecState = nowSecState,
                activeTimeZone = activeTimeZone,
                use24HourTime = state.use24HourTime,
                isPhoneCompact = isPhoneCompact,
                viewModel = viewModel,
                onToggleFavorite = onToggleFavorite,
                onRestoreFocusAfterStop = {
                    restoreChannelOrFallbackFocus(targetFocusRequester, fallbackFocusRequester)
                },
            )
        }

        // Date Jump & 3-hour Time Window Paging Strip
        val jumpMinus2dLabel = stringResource(Res.string.guide_day_jump_minus_2d)
        val yesterdayLabel = stringResource(Res.string.common_yesterday)
        val nowLabel = stringResource(Res.string.common_now)
        val tomorrowLabel = stringResource(Res.string.common_tomorrow)
        // D-58: day pills jump by local calendar days (same local time of day; 23 h / 25 h across DST).
        val dayJumps = remember(jumpMinus2dLabel, yesterdayLabel, nowLabel, tomorrowLabel, slotFloorSec, guideZoneId) {
            listOf(
                GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, -2) to jumpMinus2dLabel,
                GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, -1) to yesterdayLabel,
                0 to nowLabel,
                GuideTimeGrid.dayJumpStep(slotFloorSec, guideZoneId, 1) to tomorrowLabel,
            ).map { (step, label) -> step.coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET) to label }
        }
        val earlier2hDesc = stringResource(Res.string.a11y_earlier_2h)
        val later2hDesc = stringResource(Res.string.a11y_later_2h)
        val currentSlotDesc = stringResource(Res.string.a11y_current_time_slot)
        val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
        val noScheduleLabel = stringResource(Res.string.guide_no_schedule_info)
        val schedulePendingLabel = stringResource(Res.string.guide_schedule_pending)
        val channelOptionsActionLabel = stringResource(Res.string.guide_channel_options)
        val gridLongPressScope = rememberCoroutineScope()
        val activeDayDateLabel = remember(windowStepOffset, windowStartSec, activeTimeZone, activeLocale) {
            if (windowStepOffset == 0) ""
            else LocaleFormatters.formatDayDate(windowStartSec * 1000L, activeTimeZone.toZoneId(), activeLocale)
        }
        val dateControls: @Composable () -> Unit = {
            LazyRow(
                modifier = Modifier.fillMaxWidth().focusGroup().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(dayJumps, key = { "day_${it.first}" }) { (step, label) ->
                    DialbirdActionPill(
                        label = label,
                        selected = if (step == 0) windowStepOffset == 0 else (windowStepOffset in (step - 12)..(step + 12)),
                        selectable = true,
                        accentTint = DialbirdGold,
                        maxLines = 1,
                        onClick = { windowStepOffset = step; if (state.isTvDevice) onCloseDateJump() },
                    )
                }
                item(key = "div_time_step") {
                    Spacer(Modifier.width(1.dp).height(22.dp).background(DialbirdCardDivider))
                }
                item(key = "time_minus_2h") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_time_jump_minus_2h),
                        contentDescription = earlier2hDesc,
                        maxLines = 1,
                    ) { windowStepOffset = (windowStepOffset - 4).coerceAtLeast(MIN_GUIDE_STEP_OFFSET); if (state.isTvDevice) onCloseDateJump() }
                }
                item(key = "time_plus_2h") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_time_jump_plus_2h),
                        contentDescription = later2hDesc,
                        maxLines = 1,
                    ) { windowStepOffset = (windowStepOffset + 4).coerceAtMost(MAX_GUIDE_STEP_OFFSET); if (state.isTvDevice) onCloseDateJump() }
                }
                if (activeDayDateLabel.isNotEmpty()) {
                    item(key = "active_day_label") {
                        Text(
                            text = activeDayDateLabel,
                            color = com.dialbird.app.ui.theme.DialbirdAccentText,
                            style = com.dialbird.app.ui.theme.TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                    }
                }
            }
        }
        if (!state.isTvDevice) {
            dateControls()
        } else if (showDateJump) {
            AdaptiveDialogScaffold(
                title = stringResource(Res.string.guide_date_time),
                onDismissRequest = onCloseDateJump,
                maxWidth = 620.dp,
                autoFocusCloseOnTv = true,
            ) {
                dateControls()
            }
        }

        // Virtualized Time Header Row
        val headerDividerColor = DialbirdCardDivider
        val headerNowAccent = DialbirdGold
        val headerPlayheadColor = DialbirdRose
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(GuideTimeHeaderShape)
                .background(DialbirdDrawerBlack)
                .border(1.dp, headerDividerColor, GuideTimeHeaderShape),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.width(channelColWidth).padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(stringResource(Res.string.guide_column_channel), color = DialbirdTextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .then(if (isPhoneCompact) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier)
                    .drawBehind {
                        if (slotFloorSec in windowStartSec until windowEndSec) {
                            val curNow = nowSecState.value
                            val frac = ((curNow - windowStartSec).toFloat() / (windowEndSec - windowStartSec).toFloat()).coerceIn(0f, 1f)
                            val tickX = if (isRtl) size.width * (1f - frac) else size.width * frac
                            val tickH = 5.dp.toPx()
                            drawLine(
                                color = headerPlayheadColor,
                                start = Offset(tickX, size.height - tickH),
                                end = Offset(tickX, size.height),
                                strokeWidth = 2.dp.toPx(),
                            )
                        }
                    },
            ) {
                for (i in 0 until slotCount) {
                    val slotSec = windowStartSec + i * 1800L
                    val isNowSlot = slotSec == slotFloorSec
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .drawBehind {
                                val sw = 1.dp.toPx()
                                val edgeX = if (isRtl) size.width - sw / 2f else sw / 2f
                                drawLine(headerDividerColor, Offset(edgeX, 0f), Offset(edgeX, size.height), strokeWidth = sw)
                                if (isNowSlot) {
                                    val barH = 2.5.dp.toPx()
                                    drawRect(headerNowAccent, Offset(0f, size.height - barH), Size(size.width, barH))
                                }
                            }
                            .padding(horizontal = 8.dp, vertical = if (state.isTvDevice) 5.dp else 8.dp),
                    ) {
                        Text(
                            text = formatEpochClock(slotSec, activeTimeZone, state.use24HourTime, activeLocale),
                            modifier = Modifier.semantics { if (isNowSlot) stateDescription = currentSlotDesc },
                            color = if (isNowSlot) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdTextMuted,
                            style = com.dialbird.app.ui.theme.TabularTextStyle,
                            fontSize = 11.sp,
                            fontWeight = if (isNowSlot) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // Virtualized Channel + Program Grid with isolated Now Line overlay
        val headerItemOffset = if (showScrollableSpotlight) 1 else 0
        LaunchedEffect(activeProgramRestoreStart, windowStartSec, windowEndSec, targetChannelId, channels.size) {
            val retStart = activeProgramRestoreStart ?: return@LaunchedEffect
            if (retStart !in windowStartSec until windowEndSec) return@LaunchedEffect
            val rowIdx = if (targetChannelId != null) channels.indexOfFirst { it.channelId == targetChannelId } else -1
            if (rowIdx >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.key == targetChannelId }) {
                listState.scrollToItem(rowIdx + headerItemOffset)
            }
            if (targetChannelId != null) {
                val targetSlot = lazyProgramSlot(targetChannelId)
                val alreadyHasTargetProgram = state.epgByChannelId[targetChannelId]?.any { it.startEpochSec == retStart } == true ||
                    state.replayWindowProgramsByChannelId[targetChannelId]?.any { it.startEpochSec == retStart } == true ||
                    targetSlot.value?.any { it.startEpochSec == retStart } == true
                if (!alreadyHasTargetProgram) {
                    withTimeoutOrNull(1_500L) {
                        snapshotFlow {
                            val covered = loadedRangeByChannel[targetChannelId]
                            targetSlot.value != null &&
                                covered != null &&
                                windowStartSec >= covered.first &&
                                windowEndSec <= covered.last
                        }.first { it }
                    }
                }
            }
            androidx.compose.runtime.withFrameNanos { }
            val focused = runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
            if (!focused) {
                androidx.compose.runtime.withFrameNanos { }
                runCatching { targetFocusRequester.requestFocus() }
            }
            activeProgramRestoreStart = null
            viewModel.consumePendingDirectoryFocusRestore()
        }
        var pendingEdgeRestore by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
        var pendingRowFocusIdx by remember { mutableStateOf<Int?>(null) }
        val edgeRestoreRequester = remember { FocusRequester() }
        val rowJumpFocusRequester = remember { FocusRequester() }
        LaunchedEffect(pendingEdgeRestore, windowStepOffset) {
            val pending = pendingEdgeRestore ?: return@LaunchedEffect
            val pendingSlot = lazyProgramSlot(pending.first)
            withTimeoutOrNull(600L) {
                snapshotFlow {
                    val covered = loadedRangeByChannel[pending.first]
                    pendingSlot.value != null &&
                        covered != null &&
                        windowStartSec >= covered.first &&
                        windowEndSec <= covered.last
                }.first { it }
            }
            delay(16L)
            runCatching { edgeRestoreRequester.requestFocus() }
            pendingEdgeRestore = null
        }
        // UI-P0-04: Transfer TV focus reliably on CH±/PG± and anchored Up/Down row hops.
        LaunchedEffect(pendingRowFocusIdx, channels.size) {
            val targetIdx = pendingRowFocusIdx ?: return@LaunchedEffect
            if (targetIdx !in channels.indices) {
                pendingRowFocusIdx = null
                return@LaunchedEffect
            }
            val listTarget = targetIdx + headerItemOffset
            val targetChannelId = channels[targetIdx].channelId
            val needsScroll = listState.layoutInfo.visibleItemsInfo.none { it.key == targetChannelId }
            if (needsScroll) {
                listState.scrollToItem(listTarget)
                delay(32L)
            }
            spotlightState.isVerticalJumping = true
            runCatching { rowJumpFocusRequester.requestFocus() }
            if (needsScroll) delay(16L)
            spotlightState.isVerticalJumping = false
            pendingRowFocusIdx = null
        }
        var horizontalWheelAccum by remember { mutableStateOf(0f) }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll) {
                                val delta = event.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                                val rawHorizontal = when {
                                    kotlin.math.abs(delta.x) > 0.01f -> delta.x
                                    event.keyboardModifiers.isShiftPressed && kotlin.math.abs(delta.y) > 0.01f -> delta.y
                                    else -> 0f
                                }
                                if (rawHorizontal != 0f) {
                                    event.changes.forEach { it.consume() }
                                    horizontalWheelAccum += rawHorizontal
                                    val steps = horizontalWheelAccum.toInt()
                                    if (steps != 0) {
                                        horizontalWheelAccum -= steps
                                        val next = (windowStepOffset + steps).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET)
                                        if (next != windowStepOffset) {
                                            windowStepOffset = next
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .focusRestorer()
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            ev.isChannelUpKey() || ev.isPageUpKey() -> {
                                val target = (spotlightState.focusedRowIndex - 6).coerceAtLeast(0)
                                spotlightState.focusedRowIndex = target
                                channels.getOrNull(target)?.let { spotlightState.focusedChannelId = it.channelId }
                                pendingRowFocusIdx = target
                                true
                            }
                            ev.isChannelDownKey() || ev.isPageDownKey() -> {
                                val target = (spotlightState.focusedRowIndex + 6).coerceAtMost(channels.lastIndex.coerceAtLeast(0))
                                spotlightState.focusedRowIndex = target
                                channels.getOrNull(target)?.let { spotlightState.focusedChannelId = it.channelId }
                                pendingRowFocusIdx = target
                                true
                            }
                            ev.isMediaFastForwardKey() -> {
                                windowStepOffset = (windowStepOffset + 2).coerceAtMost(MAX_GUIDE_STEP_OFFSET)
                                spotlightState.focusedChannelId?.let { pendingEdgeRestore = it to true }
                                true
                            }
                            ev.isMediaRewindKey() -> {
                                windowStepOffset = (windowStepOffset - 2).coerceAtLeast(MIN_GUIDE_STEP_OFFSET)
                                spotlightState.focusedChannelId?.let { pendingEdgeRestore = it to false }
                                true
                            }
                            else -> false
                        }
                    },
                verticalArrangement = Arrangement.spacedBy(if (state.isTvDevice) 2.dp else 6.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                if (showScrollableSpotlight) {
                    item(key = "guide_spotlight_header", contentType = "guide_spotlight_header") {
                        GuideSpotlightBanner(
                            spotlightState = spotlightState,
                            channels = channels,
                            activePreview = activePreview,
                            previewHasSlot = previewHasSlot,
                            previewRenderedChannelId = previewRenderedChannelId,
                            guidePreviewChannelId = state.guidePreviewChannelId,
                            autoPreviewEnabled = state.autoPreviewInGuide,
                            pinSpotlightPermanently = false,
                            lazyProgramSlot = lazyProgramSlot,
                            epgByChannelId = state.epgByChannelId,
                            favoriteChannelIds = state.favoriteChannelIds,
                            nowSecState = nowSecState,
                            activeTimeZone = activeTimeZone,
                            use24HourTime = state.use24HourTime,
                            isPhoneCompact = isPhoneCompact,
                            reservePreviewFrame = false,
                            viewModel = viewModel,
                            onToggleFavorite = onToggleFavorite,
                            onRestoreFocusAfterStop = {
                                restoreChannelOrFallbackFocus(targetFocusRequester, fallbackFocusRequester)
                            },
                        )
                    }
                }
                items(channels.size, key = { channels[it].channelId }, contentType = { "guide_channel_row" }) { rowIdx ->
                    val ch = channels[rowIdx]
                    val rowLazyPrograms = lazyProgramSlot(ch.channelId).value
                    val rawProgs = if (state.tvGuideReplaysOnly) {
                        state.replayWindowProgramsByChannelId[ch.channelId]?.takeIf { it.isNotEmpty() }
                            ?: state.epgByChannelId[ch.channelId]
                            ?: rowLazyPrograms
                            ?: emptyList()
                    } else {
                        state.epgByChannelId[ch.channelId]?.takeIf { it.isNotEmpty() }
                            ?: rowLazyPrograms?.takeIf { it.isNotEmpty() }
                            ?: state.replayWindowProgramsByChannelId[ch.channelId]
                            ?: rowLazyPrograms
                            ?: emptyList()
                    }
                    val progs by remember(rawProgs, windowStartSec, windowEndSec, state.tvGuideReplaysOnly, ch.channelId, nowSecState) {
                        derivedStateOf {
                            val curNow = if (state.tvGuideReplaysOnly) nowSecState.value else 0L
                            rawProgs.filter { prog ->
                                prog.endEpochSec > windowStartSec &&
                                    prog.startEpochSec < windowEndSec &&
                                    (!state.tvGuideReplaysOnly || StreamUrlResolver.isCatchupAvailable(ch, prog, curNow))
                            }.sortedBy { it.startEpochSec }
                        }
                    }
                    val edgeRestoreForRow = pendingEdgeRestore?.takeIf { it.first == ch.channelId }?.second
                    val isRowJumpTarget = pendingRowFocusIdx == rowIdx
                    val isTargetRow = ch.channelId == targetChannelId
                    val desiredRestoreStart = when {
                        isTargetRow && (activeProgramRestoreStart != null || (state.pendingDirectoryFocusRestore && state.lastReturnedProgramStartSec != null)) ->
                            activeProgramRestoreStart ?: state.lastReturnedProgramStartSec
                        isTargetRow && state.pendingDirectoryFocusRestore && ch.channelId == spotlightState.focusedChannelId ->
                            spotlightState.focusedProgramStart
                        else -> null
                    }
                    TimelineChannelRowVirtualized(
                        channel = ch,
                        rowIndex = rowIdx,
                        totalRows = channels.size,
                        programs = progs,
                        windowStartSec = windowStartSec,
                        windowEndSec = windowEndSec,
                        nowSecState = nowSecState,
                        anchorTimeEpoch = if (isRowJumpTarget) spotlightState.anchorTimeEpoch else windowStartSec,
                        channelColWidth = channelColWidth,
                        pan = if (isPhoneCompact) pan else null,
                        gridWidth = gridWidth,
                        // UI-P1-06: On narrow phones (<160dp channel col), omit inline "⋮" so titles don't crush (use long-press + a11y action).
                        showOptions = !state.isTvDevice && (!isPhoneCompact || channelColWidth >= 160.dp),
                        isFavorite = ch.channelId in state.favoriteChannelIds,
                        isOffline = ch.channelId in state.unhealthyChannelIds,
                        isPreviewing = state.guidePreviewChannelId == ch.channelId,
                        isNowPlaying = ch.channelId == currentlyPlayingChannelId,
                        verifiedBadge = state.verifiedStreamStats[ch.channelId]
                            ?.let(VerifiedStreamStatsFormatter::formatBadge),
                        focusRequester = if (isTargetRow) targetFocusRequester else null,
                        rowJumpFocusRequester = if (isRowJumpTarget) rowJumpFocusRequester else null,
                        restoreStart = desiredRestoreStart?.takeIf { st -> progs.any { it.startEpochSec == st } },
                        isTallScript = isTallScript,
                        noScheduleLabel = noScheduleLabel,
                        schedulePendingLabel = schedulePendingLabel,
                        channelOptionsActionLabel = channelOptionsActionLabel,
                        longPressScope = gridLongPressScope,
                        edgeRestoreFocusRequester = if (edgeRestoreForRow != null) edgeRestoreRequester else null,
                        edgeRestoreAtEnd = edgeRestoreForRow == true,
                        // UI-P0-04: Allow Left catch-up paging all the way down to MIN_GUIDE_STEP_OFFSET (-144).
                        canPageEarlier = windowStepOffset > MIN_GUIDE_STEP_OFFSET,
                        canPageLater = windowStepOffset < MAX_GUIDE_STEP_OFFSET,
                        onPageTimeWindow = { delta ->
                            val next = (windowStepOffset + delta).coerceIn(MIN_GUIDE_STEP_OFFSET, MAX_GUIDE_STEP_OFFSET)
                            if (next != windowStepOffset) {
                                windowStepOffset = next
                                pendingEdgeRestore = ch.channelId to (delta > 0)
                            }
                        },
                        onVerticalStepRow = { deltaRow ->
                            val target = rowIdx + deltaRow
                            if (target in channels.indices) {
                                spotlightState.focusedRowIndex = target
                                spotlightState.focusedChannelId = channels[target].channelId
                                pendingRowFocusIdx = target
                                true
                            } else {
                                false
                            }
                        },
                        onFocusItem = { prog, cellMidSec ->
                            val sameRow = spotlightState.focusedChannelId == ch.channelId
                            spotlightState.focusedRowIndex = rowIdx
                            spotlightState.focusedChannelId = ch.channelId
                            spotlightState.focusedProgramStart = prog?.startEpochSec
                            if (!spotlightState.isVerticalJumping && cellMidSec != null && (sameRow || prog != null)) {
                                spotlightState.anchorTimeEpoch = cellMidSec
                            }
                        },
                        onOpenLive = {
                            spotlightState.focusedRowIndex = rowIdx
                            spotlightState.focusedChannelId = ch.channelId
                            spotlightState.focusedProgramStart = null
                            onOpenLive(ch)
                        },
                        onOpenProgramDetail = { prog, focus -> onOpenProgramDetail(ch, prog, focus) },
                        onLongClickChannel = { onChannelLongClick(ch) },
                    )
                }
            }

            // Isolated Current-Time Red Line Canvas (no grid recompose on time tick!)
            if (slotFloorSec in windowStartSec until windowEndSec) {
                val colOffset = channelColWidth
                val nowLineColor = DialbirdRose.copy(alpha = 0.85f)
                val nowDotColor = DialbirdRose
                val canvasBg = DialbirdObsidian
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val currentNowSec = nowSecState.value
                    val frac = (currentNowSec - windowStartSec).toFloat() / (windowEndSec - windowStartSec).toFloat()
                    val colPx = colOffset.toPx()
                    val timelinePx = if (isPhoneCompact) gridWidth.toPx() else (size.width - colPx).coerceAtLeast(1f)
                    val panPx = if (isPhoneCompact) pan.value else 0
                    val x = if (isRtl) {
                        (size.width - colPx) - timelinePx * frac + panPx
                    } else {
                        colPx + timelinePx * frac - panPx
                    }
                    val visibleInTimeline = if (isRtl) {
                        x >= 0f && x <= (size.width - colPx)
                    } else {
                        x >= colPx && x <= size.width
                    }
                    if (!visibleInTimeline) return@Canvas
                    val visibleItems = listState.layoutInfo.visibleItemsInfo
                    val firstChannelRow = visibleItems.firstOrNull { it.key != "guide_spotlight_header" } ?: return@Canvas
                    val startY = firstChannelRow.offset.toFloat().coerceIn(0f, size.height)
                    val endY = (visibleItems.lastOrNull()?.let { it.offset + it.size } ?: 0)
                        .toFloat()
                        .coerceIn(startY, size.height)
                    if (endY <= startY) return@Canvas
                    drawLine(
                        color = nowLineColor,
                        start = Offset(x, startY),
                        end = Offset(x, endY),
                        strokeWidth = 1.75.dp.toPx(),
                    )
                    val capCenter = Offset(x, (startY + 2.5.dp.toPx()).coerceAtMost(endY))
                    drawCircle(color = canvasBg, radius = 4.5.dp.toPx(), center = capCenter)
                    drawCircle(color = nowDotColor, radius = 3.dp.toPx(), center = capCenter)
                }
            }
        }
        if (state.isTvDevice) {
            Text(
                text = stringResource(Res.string.guide_tv_options_hint),
                color = DialbirdTextSubtle,
                fontSize = 11.sp,
            )
        }
    }
}

data class TimelineCellSpec(
    val key: String,
    val startSec: Long,
    val endSec: Long,
    val title: String,
    val isLive: Boolean,
    val isPastCatchup: Boolean,
    val isPastUnplayable: Boolean = false,
    val program: EpgProgramEntity?,
)

/**
 * P1-GUIDE-01: Window-independent cell builder so focused program and filler keys survive
 * `:00/:30` boundary ticks and window shifts without dropping TV D-pad focus.
 */
fun buildTimelineCells(
    channel: ChannelEntity,
    programs: List<EpgProgramEntity>,
    windowStartSec: Long,
    windowEndSec: Long,
    nowSec: Long,
    liveBroadcastFallback: String,
    noScheduleLabel: String,
    schedulePendingLabel: String,
): List<TimelineCellSpec> = buildList {
    if (programs.isEmpty()) {
        val isLive = nowSec in windowStartSec until windowEndSec
        add(
            TimelineCellSpec(
                key = "empty_${channel.channelId}",
                startSec = windowStartSec,
                endSec = windowEndSec,
                title = liveBroadcastFallback,
                isLive = isLive,
                isPastCatchup = false,
                isPastUnplayable = !isLive && windowEndSec <= nowSec,
                program = null,
            ),
        )
    } else {
        var cursorSec = windowStartSec
        var firstAdded = true
        for (prog in programs) {
            val segStart = maxOf(prog.startEpochSec, cursorSec)
            val segEnd = minOf(prog.endEpochSec, windowEndSec)
            if (segEnd <= segStart) continue
            // Drop < 60s sub-minute program edge slivers without erasing preceding schedule gaps.
            if (segEnd - segStart < 60L) {
                if (segStart - cursorSec >= 60L) {
                    val gapLive = nowSec in cursorSec until segEnd
                    add(
                        TimelineCellSpec(
                            key = if (firstAdded && cursorSec == windowStartSec) "lead_$segStart" else "gap_before_$segStart",
                            startSec = cursorSec,
                            endSec = segEnd,
                            title = noScheduleLabel,
                            isLive = gapLive,
                            isPastCatchup = false,
                            isPastUnplayable = !gapLive && segEnd <= nowSec,
                            program = null,
                        ),
                    )
                    firstAdded = false
                    cursorSec = segEnd
                } else if (isNotEmpty()) {
                    val last = removeAt(lastIndex)
                    add(last.copy(endSec = segEnd, isPastUnplayable = !last.isLive && !last.isPastCatchup && segEnd <= nowSec))
                    cursorSec = segEnd
                }
                continue
            }
            if (segStart - cursorSec >= 60L) {
                val gapLive = nowSec in cursorSec until segStart
                add(
                    TimelineCellSpec(
                        key = if (firstAdded && cursorSec == windowStartSec) "lead_$segStart" else "gap_before_$segStart",
                        startSec = cursorSec,
                        endSec = segStart,
                        title = noScheduleLabel,
                        isLive = gapLive,
                        isPastCatchup = false,
                        isPastUnplayable = !gapLive && segStart <= nowSec,
                        program = null,
                    ),
                )
            }
            firstAdded = false
            val actualStart = if (segStart - cursorSec in 1L..59L) cursorSec else segStart
            val isLive = nowSec in prog.startEpochSec until prog.endEpochSec
            val isPast = prog.endEpochSec <= nowSec
            val canCatchup = isPast && StreamUrlResolver.isCatchupAvailable(channel, prog, nowSec)
            add(
                TimelineCellSpec(
                    key = "p_${prog.startEpochSec}_${prog.endEpochSec}",
                    startSec = actualStart,
                    endSec = segEnd,
                    title = prog.title,
                    isLive = isLive,
                    isPastCatchup = canCatchup,
                    isPastUnplayable = !isLive && !canCatchup && segEnd <= nowSec,
                    program = prog,
                ),
            )
            cursorSec = segEnd
        }
        if (windowEndSec - cursorSec >= 60L) {
            val tailLive = nowSec in cursorSec until windowEndSec
            add(
                TimelineCellSpec(
                    key = if (isEmpty()) "empty_${channel.channelId}" else "tail_$cursorSec",
                    startSec = cursorSec,
                    endSec = windowEndSec,
                    title = if (isEmpty()) liveBroadcastFallback else schedulePendingLabel,
                    isLive = tailLive,
                    isPastCatchup = false,
                    isPastUnplayable = !tailLive && windowEndSec <= nowSec,
                    program = null,
                ),
            )
        } else if (isNotEmpty() && cursorSec < windowEndSec) {
            val last = removeAt(lastIndex)
            add(last.copy(endSec = windowEndSec, isPastUnplayable = !last.isLive && !last.isPastCatchup && windowEndSec <= nowSec))
        }
    }
}

internal fun findTimelineFocusTransferIndex(
    cells: List<TimelineCellSpec>,
    lostCellKey: String?,
    lostCellMidSec: Long?,
    anchorCellIndex: Int,
    channelId: String,
): Int? {
    if (lostCellKey == null || cells.isEmpty()) return null
    if (cells.any { it.key == lostCellKey }) return null
    if (lostCellKey == "empty_$channelId") {
        return anchorCellIndex.coerceIn(0, cells.lastIndex)
    }
    val targetSec = lostCellMidSec ?: return anchorCellIndex.coerceIn(0, cells.lastIndex)
    val exact = cells.indexOfFirst { targetSec in it.startSec until it.endSec }
    if (exact >= 0) return exact
    return cells.indices.minByOrNull { idx ->
        kotlin.math.abs((cells[idx].startSec + cells[idx].endSec) / 2L - targetSec)
    }
}

@Composable
private fun TimelineChannelRowVirtualized(
    channel: ChannelEntity,
    rowIndex: Int,
    totalRows: Int,
    programs: List<EpgProgramEntity>,
    windowStartSec: Long,
    windowEndSec: Long,
    nowSecState: State<Long>,
    anchorTimeEpoch: Long,
    channelColWidth: Dp,
    pan: ScrollState?,
    gridWidth: Dp,
    showOptions: Boolean,
    isFavorite: Boolean,
    isOffline: Boolean,
    isPreviewing: Boolean,
    isNowPlaying: Boolean = false,
    verifiedBadge: String? = null,
    focusRequester: FocusRequester?,
    rowJumpFocusRequester: FocusRequester? = null,
    restoreStart: Long?,
    isTallScript: Boolean = false,
    noScheduleLabel: String = "",
    schedulePendingLabel: String = "",
    channelOptionsActionLabel: String = "",
    longPressScope: kotlinx.coroutines.CoroutineScope? = null,
    edgeRestoreFocusRequester: FocusRequester? = null,
    edgeRestoreAtEnd: Boolean = false,
    canPageEarlier: Boolean = false,
    canPageLater: Boolean = true,
    onPageTimeWindow: (Int) -> Unit = {},
    onVerticalStepRow: (Int) -> Boolean = { false },
    onFocusItem: (EpgProgramEntity?, Long?) -> Unit,
    onOpenLive: () -> Unit,
    onOpenProgramDetail: (EpgProgramEntity, FocusRequester) -> Unit,
    onLongClickChannel: () -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val titleLineHeight = if (isTallScript) 18.sp else 16.sp
    // UI-P1-07: Scale EPG row height proportionally with fontScale so 1.5x-2.0x text never clips.
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.55f)
    val rowHeight = if (pan != null) with(LocalDensity.current) {
        (titleLineHeight.toDp() * 2 + 14.sp.toDp() + 22.dp).coerceAtLeast(((if (isTallScript) 72 else 66) * fontScale).dp)
    } else {
        val baseHeight = if (isTv) {
            if (isTallScript) 58 else 44
        } else if (isTallScript) 64 else 58
        (baseHeight * fontScale).dp
    }
    val liveBroadcastFallback = stringResource(Res.string.guide_live_broadcast_channel, channel.title)
    val resolvedNoScheduleLabel = noScheduleLabel.ifEmpty { stringResource(Res.string.guide_no_schedule_info) }
    val resolvedSchedulePendingLabel = schedulePendingLabel.ifEmpty { stringResource(Res.string.guide_schedule_pending) }
    val resolvedOptionsLabel = channelOptionsActionLabel.ifEmpty { stringResource(Res.string.guide_channel_options) }

    val bucketToken by remember(programs, windowStartSec, windowEndSec, nowSecState, channel.hasCatchup, channel.catchupDays) {
        derivedStateOf {
            val cur = nowSecState.value
            var acc = when {
                cur < windowStartSec -> 0L
                cur < windowEndSec -> 1L
                else -> 2L
            }
            for (prog in programs) {
                val isLive = cur in prog.startEpochSec until prog.endEpochSec
                val isPast = prog.endEpochSec <= cur
                val canCatchup = isPast && StreamUrlResolver.isCatchupAvailable(channel, prog, cur)
                val bits = (if (isLive) 1L else 0L) or (if (isPast) 2L else 0L) or (if (canCatchup) 4L else 0L)
                acc = acc * 31L + bits + 1L
            }
            acc
        }
    }

    val cells = remember(programs, windowStartSec, windowEndSec, bucketToken, channel.channelId, channel.hasCatchup, liveBroadcastFallback, resolvedNoScheduleLabel, resolvedSchedulePendingLabel) {
        buildTimelineCells(
            channel = channel,
            programs = programs,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
            nowSec = nowSecState.value,
            liveBroadcastFallback = liveBroadcastFallback,
            noScheduleLabel = resolvedNoScheduleLabel,
            schedulePendingLabel = resolvedSchedulePendingLabel,
        )
    }

    val anchorCellIndex = remember(cells, anchorTimeEpoch) {
        val exact = cells.indexOfFirst { anchorTimeEpoch in it.startSec until it.endSec }
        if (exact >= 0) exact else cells.indices.minByOrNull { idx ->
            kotlin.math.abs((cells[idx].startSec + cells[idx].endSec) / 2L - anchorTimeEpoch)
        } ?: 0
    }

    val previewRailColor = DialbirdLiveGreen
    Row(
        modifier = Modifier.fillMaxWidth().height(rowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // UI-P1-06: Keep "⋮" as a SIBLING to the clickable channel card (never nested inside mergeDescendants=true!).
        Row(
            modifier = Modifier.width(channelColWidth).fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialbirdDoubleRingCard(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics(mergeDescendants = true) {}
                    .then(if (focusRequester != null && restoreStart == null) Modifier.focusRequester(focusRequester) else Modifier),
                onFocused = { onFocusItem(null, null) },
                onLongClick = onLongClickChannel,
                onClick = onOpenLive,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            if (isPreviewing) {
                                val rw = 3.dp.toPx()
                                val rx = if (isRtl) size.width - rw else 0f
                                drawRect(previewRailColor, Offset(rx, 0f), Size(rw, size.height))
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (pan == null) ChannelBadgeOrLogo(channel = channel, size = if (isTv) 30.dp else 34.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            channel.channelNumber?.let { num ->
                                Text(
                                    text = num.toString(),
                                    color = if (isPreviewing) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdTextSubtle,
                                    style = com.dialbird.app.ui.theme.TabularTextStyle,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                text = channel.title,
                                color = when {
                                    isOffline -> DialbirdRose
                                    isPreviewing -> com.dialbird.app.ui.theme.DialbirdAccentText
                                    else -> DialbirdWhite
                                },
                                fontSize = 12.sp,
                                lineHeight = titleLineHeight,
                                fontWeight = FontWeight.Bold,
                                maxLines = if (pan != null) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isFavorite) {
                                DialbirdFavoriteStarGlyph(filled = true, tint = com.dialbird.app.ui.theme.DialbirdAccentText, size = 11.dp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                            // UI-P1-08: Explicit OFFLINE tag in Grid mode (never rely on red title color alone!).
                            if (isOffline) {
                                DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                            }
                            if (isNowPlaying) {
                                DialbirdMetadataTag(stringResource(Res.string.guide_now_playing_badge), DialbirdLiveGreen)
                            }
                            if (isPreviewing) {
                                Box(Modifier.width(6.dp).height(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(DialbirdLiveGreen))
                            }
                            if (verifiedBadge != null) Text(
                                text = verifiedBadge,
                                color = DialbirdLiveGreen,
                                style = com.dialbird.app.ui.theme.TabularTextStyle,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            ) else if (channel.heightPx > 0) Text(
                                text = ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier),
                                color = com.dialbird.app.ui.theme.DialbirdAccentText,
                                style = com.dialbird.app.ui.theme.TabularTextStyle,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (channel.hasCatchup) {
                                Text(stringResource(Res.string.guide_catchup_badge), color = DialbirdLiveGreen, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            if (showOptions) {
                val optionsDesc = stringResource(Res.string.a11y_channel_options_for, channel.title)
                DialbirdActionPill(
                    label = "⋮",
                    maxLines = 1,
                    contentDescription = optionsDesc,
                    modifier = Modifier.width(48.dp),
                    onClick = onLongClickChannel,
                )
            }
        }

        // Exact absolute-positioned timeline Layout aligned strictly to header columns & now-line (U-G1)
        val spanSec = (windowEndSec - windowStartSec).coerceAtLeast(1L).toDouble()
        val fallbackScope = rememberCoroutineScope()
        val cellScope = longPressScope ?: fallbackScope
        var lastFocusedCellKey by remember { mutableStateOf<String?>(null) }
        var lastFocusedCellMidSec by remember { mutableStateOf<Long?>(null) }
        val cellReplacementRequester = remember { FocusRequester() }
        val latestCells by rememberUpdatedState(cells)
        val transferCellIdx = remember(
            cells,
            lastFocusedCellKey,
            lastFocusedCellMidSec,
            anchorCellIndex,
            channel.channelId,
            rowJumpFocusRequester,
            edgeRestoreFocusRequester,
        ) {
            if (rowJumpFocusRequester != null || edgeRestoreFocusRequester != null) {
                null
            } else {
                findTimelineFocusTransferIndex(
                    cells = cells,
                    lostCellKey = lastFocusedCellKey,
                    lostCellMidSec = lastFocusedCellMidSec,
                    anchorCellIndex = anchorCellIndex,
                    channelId = channel.channelId,
                )
            }
        }
        LaunchedEffect(cells, transferCellIdx) {
            if (transferCellIdx != null) {
                withFrameNanos { }
                runCatching { cellReplacementRequester.requestFocus() }
                lastFocusedCellKey = cells.getOrNull(transferCellIdx)?.key
                lastFocusedCellMidSec = cells.getOrNull(transferCellIdx)?.let { (it.startSec + it.endSec) / 2L }
            }
        }
        Layout(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .then(if (pan != null) Modifier.horizontalScroll(pan).width(gridWidth) else Modifier)
                .onFocusChanged { focusState ->
                    if (!focusState.hasFocus) {
                        val activeKey = lastFocusedCellKey
                        if (activeKey != null && latestCells.any { it.key == activeKey }) {
                            lastFocusedCellKey = null
                            lastFocusedCellMidSec = null
                        }
                    }
                },
            content = {
                cells.forEachIndexed { idx, cell ->
                    key(cell.key) {
                        val isFirst = idx == 0
                        val isLast = idx == cells.lastIndex
                        val requester = when {
                            rowJumpFocusRequester != null && idx == anchorCellIndex -> rowJumpFocusRequester
                            edgeRestoreFocusRequester != null && ((edgeRestoreAtEnd && isLast) || (!edgeRestoreAtEnd && isFirst)) -> edgeRestoreFocusRequester
                            cell.program != null && restoreStart == cell.program.startEpochSec -> focusRequester
                            transferCellIdx == idx -> cellReplacementRequester
                            else -> null
                        }
                        val cellMidSec = (cell.startSec + cell.endSec) / 2L
                        val isContinuedFromEarlier = cell.program != null && cell.program.startEpochSec < windowStartSec
                        val inspectorFocus = remember { FocusRequester() }
                        TimelineProgramCell(
                            inspectorFocus = inspectorFocus,
                            title = if (isContinuedFromEarlier) {
                                (if (isRtl) "▸ " else "◂ ") + cell.title
                            } else {
                                cell.title
                            },
                            cellRequester = requester,
                            isLive = cell.isLive,
                            isPastCatchup = cell.isPastCatchup,
                            isPastUnplayable = cell.isPastUnplayable,
                            programStartSec = cell.program?.startEpochSec ?: 0L,
                            programEndSec = cell.program?.endEpochSec ?: 0L,
                            nowSecState = nowSecState,
                            isTallScript = isTallScript,
                            channelOptionsActionLabel = resolvedOptionsLabel,
                            longPressScope = cellScope,
                            isFirstInRow = isFirst,
                            isLastInRow = isLast,
                            canStepUp = rowIndex > 0,
                            canStepDown = rowIndex < totalRows - 1,
                            isRtl = isRtl,
                            canPageEarlier = canPageEarlier,
                            canPageLater = canPageLater,
                            onPageTimeWindow = onPageTimeWindow,
                            onVerticalStepRow = onVerticalStepRow,
                            onFocused = {
                                lastFocusedCellKey = cell.key
                                lastFocusedCellMidSec = cellMidSec
                                onFocusItem(cell.program, cellMidSec)
                            },
                            onLongClick = onLongClickChannel,
                            onClick = {
                                val p = cell.program
                                if (p != null) onOpenProgramDetail(p, inspectorFocus) else onOpenLive()
                            },
                        )
                    }
                }
            },
        ) { measurables, constraints ->
            val totalW = constraints.maxWidth.coerceAtLeast(1)
            val totalH = constraints.maxHeight.coerceAtLeast(1)
            val placements = ArrayList<Pair<androidx.compose.ui.layout.Placeable, Int>>(measurables.size)
            for (i in measurables.indices) {
                val cell = cells.getOrNull(i) ?: continue
                val startFrac = ((cell.startSec - windowStartSec).toDouble() / spanSec).coerceIn(0.0, 1.0)
                val endFrac = ((cell.endSec - windowStartSec).toDouble() / spanSec).coerceIn(startFrac, 1.0)
                val xStart = (startFrac * totalW).roundToInt().coerceIn(0, totalW)
                val xEnd = (endFrac * totalW).roundToInt().coerceIn(xStart, totalW)
                val cellW = (xEnd - xStart).coerceAtLeast(1)
                val placeable = measurables[i].measure(Constraints.fixed(cellW, totalH))
                placements.add(placeable to xStart)
            }
            layout(totalW, totalH) {
                for ((placeable, xStart) in placements) {
                    placeable.placeRelative(xStart, 0)
                }
            }
        }
    }
}

private class TimelineCellKeyHoldState {
    var okDownArmed: Boolean = false
    var longConsumed: Boolean = false
    var menuKeyArmed: Boolean = false
    var longPressJob: Job? = null

    fun reset() {
        longPressJob?.cancel()
        longPressJob = null
        okDownArmed = false
        longConsumed = false
        menuKeyArmed = false
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TimelineProgramCell(
    title: String,
    inspectorFocus: FocusRequester,
    cellRequester: FocusRequester? = null,
    isLive: Boolean,
    isPastCatchup: Boolean,
    isPastUnplayable: Boolean = false,
    programStartSec: Long = 0L,
    programEndSec: Long = 0L,
    nowSecState: State<Long>? = null,
    isTallScript: Boolean = false,
    channelOptionsActionLabel: String,
    longPressScope: kotlinx.coroutines.CoroutineScope,
    isFirstInRow: Boolean = false,
    isLastInRow: Boolean = false,
    canStepUp: Boolean = false,
    canStepDown: Boolean = false,
    isRtl: Boolean = false,
    canPageEarlier: Boolean = false,
    canPageLater: Boolean = false,
    onPageTimeWindow: (Int) -> Unit = {},
    onVerticalStepRow: (Int) -> Boolean = { false },
    onFocused: () -> Unit,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val keyHold = remember { TimelineCellKeyHoldState() }
    androidx.compose.runtime.DisposableEffect(keyHold) {
        onDispose { keyHold.reset() }
    }
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current

    val bg = when {
        focused -> palette.cardFocused
        isLive -> palette.cardFocused
        isPastCatchup -> palette.card
        isPastUnplayable -> palette.card.copy(alpha = 0.62f)
        else -> palette.card
    }
    val catchupWash = if (!focused && isPastCatchup) palette.liveGreen.copy(alpha = 0.09f) else Color.Transparent
    val borderColor = when {
        focused -> palette.focusRing
        isLive -> palette.accent.copy(alpha = 0.55f)
        isPastCatchup -> palette.liveGreen.copy(alpha = 0.40f)
        else -> palette.cardDivider
    }
    val liveRailColor = palette.accent
    val liveTrackColor = palette.cardDivider.copy(alpha = 0.7f)
    val liveNowState = if (isLive && programEndSec > programStartSec) nowSecState else null
    Box(
        modifier = Modifier
            .then(if (cellRequester != null) Modifier.focusRequester(cellRequester) else Modifier)
            .focusRequester(inspectorFocus)
            .fillMaxSize()
            .semantics(mergeDescendants = true) {
                customActions = listOf(
                    CustomAccessibilityAction(channelOptionsActionLabel) {
                        currentOnLongClick()
                        true
                    },
                )
            }
            .padding(horizontal = 2.dp, vertical = 2.5.dp)
            .drawWithCache {
                val sw = if (focused) 2.5.dp.toPx() else 1.dp.toPx()
                val half = sw / 2f
                val r = 6.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val railW = 3.dp.toPx()
                val railCr = CornerRadius(railW / 2f)
                val railX = if (isRtl) size.width - railW else 0f
                val barH = 2.dp.toPx()
                val barStart = sw + 4.dp.toPx()
                val barY = size.height - barH - sw
                val barW = (size.width - barStart * 2f).coerceAtLeast(0f)
                onDrawBehind {
                    drawRoundRect(bg, cornerRadius = cr)
                    if (catchupWash != Color.Transparent) {
                        drawRoundRect(catchupWash, cornerRadius = cr)
                    }
                    if (isLive && !focused) {
                        drawRoundRect(liveRailColor, Offset(railX, 0f), Size(railW, size.height), railCr)
                    }
                    if (liveNowState != null && barW > 8f) {
                        val dur = (programEndSec - programStartSec).coerceAtLeast(1L).toFloat()
                        val frac = ((liveNowState.value - programStartSec).toFloat() / dur).coerceIn(0f, 1f)
                        drawRect(liveTrackColor, Offset(barStart, barY), Size(barW, barH))
                        val fw = barW * frac
                        val fillX = if (isRtl) barStart + (barW - fw) else barStart
                        drawRect(liveRailColor, Offset(fillX, barY), Size(fw, barH))
                    }
                    drawRoundRect(borderColor, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) keyHold.reset()
                if (it.hasFocus) onFocused()
            }
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown) {
                    val isForward = if (isRtl) ev.isDpadLeftKey() else ev.isDpadRightKey()
                    val isBackward = if (isRtl) ev.isDpadRightKey() else ev.isDpadLeftKey()
                    if (ev.isDpadUpKey() && canStepUp) {
                        if (onVerticalStepRow(-1)) return@onPreviewKeyEvent true
                    }
                    if (ev.isDpadDownKey() && canStepDown) {
                        if (onVerticalStepRow(1)) return@onPreviewKeyEvent true
                    }
                    if (isForward && isLastInRow && canPageLater) {
                        onPageTimeWindow(1)
                        return@onPreviewKeyEvent true
                    }
                    if (isBackward && isFirstInRow && canPageEarlier) {
                        onPageTimeWindow(-1)
                        return@onPreviewKeyEvent true
                    }
                }
                if (ev.isMenuKey() || ev.isInfoKey()) {
                    val repeatCount = ev.dialbirdRepeatCount
                    return@onPreviewKeyEvent when (ev.type) {
                        KeyEventType.KeyDown -> {
                            if (repeatCount == 0) keyHold.menuKeyArmed = true
                            true
                        }
                        KeyEventType.KeyUp -> {
                            val fire = keyHold.menuKeyArmed && !ev.dialbirdIsCanceled
                            keyHold.menuKeyArmed = false
                            if (fire) currentOnLongClick()
                            true
                        }
                        else -> false
                    }
                }
                if (!ev.isConfirmKeyPress()) return@onPreviewKeyEvent false
                val repeatCount = ev.dialbirdRepeatCount
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (repeatCount == 0) {
                            keyHold.okDownArmed = true
                            keyHold.longConsumed = false
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = longPressScope.launch {
                                delay(560L)
                                if (keyHold.okDownArmed && !keyHold.longConsumed) {
                                    keyHold.longConsumed = true
                                    keyHold.okDownArmed = false
                                    currentOnLongClick()
                                }
                            }
                        } else if (keyHold.okDownArmed && !keyHold.longConsumed &&
                            (ev.dialbirdIsLongPress || repeatCount >= 4)
                        ) {
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = null
                            keyHold.longConsumed = true
                            keyHold.okDownArmed = false
                            currentOnLongClick()
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        keyHold.longPressJob?.cancel()
                        keyHold.longPressJob = null
                        val shouldClick = keyHold.okDownArmed && !keyHold.longConsumed && !ev.dialbirdIsCanceled
                        keyHold.okDownArmed = false
                        keyHold.longConsumed = false
                        if (shouldClick) currentOnClick()
                        true
                    }
                    else -> false
                }
            }
            .dialbirdSecondaryClick { currentOnLongClick() }
            .combinedClickable(
                interactionSource = interactionSource,
                indication = indication,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(
                start = if (isLive) 9.dp else 7.dp,
                end = 7.dp,
                top = if (isTv) 3.dp else 5.dp,
                bottom = if (isTv) 4.dp else if (liveNowState != null) 7.dp else 5.dp,
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        // UI-P2-07: Crisp Compose replay vector instead of raw Unicode "↺" prefix.
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isPastCatchup) {
                DialbirdReplayGlyph(
                    tint = if (focused) DialbirdWhite else DialbirdLiveGreen,
                    size = 13.dp,
                )
            }
            Text(
                text = title,
                color = when {
                    focused || isLive -> DialbirdWhite
                    isPastUnplayable -> DialbirdTextSubtle
                    else -> DialbirdTextMuted
                },
                fontSize = 12.sp,
                lineHeight = if (isTallScript) 17.sp else if (isTv) 14.sp else 15.sp,
                fontWeight = if (isLive || focused) FontWeight.Bold else FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProgramDetailDialog(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    nowSec: Long,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    reminders: List<ReminderEntity>,
    onRecord: () -> Unit,
    onWatchLive: () -> Unit,
    onPlayCatchup: () -> Unit,
    onToggleReminder: (ReminderEntity?) -> Unit,
    onOpenChannelOptions: () -> Unit,
    onDismiss: () -> Unit,
    showAsInspector: Boolean = false,
    allowCatchup: Boolean = true,
    isSyntheticCatchupEligible: Boolean = false,
    isFollowedProgramme: Boolean = false,
    canRecord: Boolean = true,
    onPlaySyntheticCatchup: () -> Unit = {},
    onToggleFollowProgramme: () -> Unit = {},
    onSaveCatchup: (() -> Unit)? = null,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isTallScript = activeLocale.language.lowercase(Locale.ROOT) in GUIDE_TALL_SCRIPT_LANGS
    val isLive = nowSec in program.startEpochSec until program.endEpochSec
    val primaryFocus = remember { FocusRequester() }
    val isPast = program.endEpochSec <= nowSec
    val isFuture = program.startEpochSec > nowSec
    val canArchive = allowCatchup && StreamUrlResolver.isCatchupAvailable(channel, program, nowSec)
    val canSyntheticArchive = allowCatchup && !canArchive && isSyntheticCatchupEligible
    val existingReminder = reminders.firstOrNull {
        it.channelId == channel.channelId && it.triggerEpochSec == program.startEpochSec
    }
    // UI-P0-13: Guarantee initial TV focus across ALL program states (Live, Catch-Up, Future, Past).
    val focusOnWatchLive = isLive
    val focusOnCatchup = !isLive && canArchive
    val focusOnSyntheticCatchup = !isLive && !canArchive && canSyntheticArchive
    val focusOnReminder = !isLive && !canArchive && !canSyntheticArchive && isFuture
    val focusOnTuneFallback = !focusOnWatchLive && !focusOnCatchup && !focusOnSyntheticCatchup && !focusOnReminder

    val timeRange = LocaleFormatters.bidiWrap(
        "${formatEpochClock(program.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(program.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
        isRtl,
    )

    AdaptiveDialogScaffold(
        title = program.title.ifBlank { channel.title },
        onDismissRequest = onDismiss,
        maxWidth = if (showAsInspector) 360.dp else 520.dp,
        initialFocusRequester = primaryFocus,
        alignEnd = showAsInspector,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChannelBadgeOrLogo(channel, size = 36.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        channel.title,
                        color = com.dialbird.app.ui.theme.DialbirdAccentText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = timeRange,
                        color = DialbirdTextMuted,
                        fontSize = 11.sp,
                    )
                }
            }
            if (isPast && allowCatchup && channel.hasCatchup && !canArchive && !canSyntheticArchive) {
                Text(stringResource(Res.string.guide_outside_catchup_window), color = DialbirdTextMuted)
            }
            if (program.description.isNotBlank()) {
                Text(program.description, color = DialbirdTextMuted, fontSize = 13.sp, lineHeight = if (isTallScript) 22.sp else 19.sp)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isLive) {
                    DialbirdActionPill(
                        stringResource(Res.string.guide_watch_live_title),
                        focusRequester = if (focusOnWatchLive) primaryFocus else null,
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        onClick = onWatchLive,
                    )
                } else {
                    DialbirdActionPill(
                        stringResource(Res.string.guide_tune_channel),
                        focusRequester = if (focusOnTuneFallback) primaryFocus else null,
                        selected = !isPast && !canArchive && !isFuture,
                        accentTint = DialbirdLiveGreen,
                        onClick = onWatchLive,
                    )
                }
                if (canArchive) {
                    DialbirdActionPill(
                        label = stringResource(if (isLive) Res.string.guide_start_over_catchup else Res.string.guide_play_catchup_replay),
                        focusRequester = if (focusOnCatchup) primaryFocus else null,
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = onPlayCatchup,
                    )
                    if (isPast && onSaveCatchup != null) {
                        DialbirdActionPill(label = stringResource(Res.string.vod_download), onClick = onSaveCatchup)
                    }
                } else if (canSyntheticArchive) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_synthetic_catchup),
                        focusRequester = if (focusOnSyntheticCatchup) primaryFocus else null,
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = onPlaySyntheticCatchup,
                    )
                }
                if (isFuture) {
                    DialbirdActionPill(
                        label = stringResource(if (existingReminder != null) Res.string.guide_cancel_reminder else Res.string.guide_set_reminder),
                        focusRequester = if (focusOnReminder) primaryFocus else null,
                        selected = existingReminder != null || focusOnReminder,
                        accentTint = DialbirdGold,
                        onClick = { onToggleReminder(existingReminder) },
                    )
                }
                if (!isPast && canRecord) DialbirdActionPill(stringResource(if (isFuture) Res.string.guide_schedule_recording else Res.string.guide_record_program), onClick = onRecord)
                if (program.title.isNotBlank()) {
                    DialbirdActionPill(
                        label = stringResource(if (isFollowedProgramme) Res.string.guide_following_programme else Res.string.guide_follow_programme),
                        selected = isFollowedProgramme,
                        accentTint = com.dialbird.app.ui.theme.DialbirdAccentText,
                        onClick = onToggleFollowProgramme,
                    )
                }
                DialbirdActionPill(stringResource(Res.string.guide_channel_options), onClick = onOpenChannelOptions)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChannelGuideRow(
    channel: ChannelEntity,
    modifier: Modifier = Modifier,
    showOptions: Boolean = false,
    programs: List<EpgProgramEntity>,
    nowSec: Long = System.currentTimeMillis() / 1000L,
    nowSecState: State<Long>? = null,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    use24Hour: Boolean = false,
    isPhoneCompact: Boolean = false,
    isFavorite: Boolean = false,
    isUnhealthy: Boolean = false,
    isPreviewing: Boolean = false,
    isNowPlaying: Boolean = false,
    verifiedBadge: String? = null,
    cardFocusRequester: FocusRequester? = null,
    onFocused: () -> Unit = {},
    onPointerEnter: (() -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val programPair by remember(programs, nowSecState, nowSec) {
        derivedStateOf {
            EpgSelectionPolicy.selectCurrentAndNext(programs, nowSecState?.value ?: nowSec)
        }
    }
    val (nowProg, nextProg) = programPair
    val timeRangeLabel = remember(nowProg?.startEpochSec, nowProg?.endEpochSec, activeTimeZone, use24Hour, activeLocale, isRtl) {
        if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
            LocaleFormatters.bidiWrap(
                "${formatEpochClock(nowProg.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(nowProg.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                isRtl,
            )
        } else ""
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val currentOnPointerEnter by rememberUpdatedState(onPointerEnter)
        val hasPointerEnter = onPointerEnter != null
        val cardMod = Modifier.weight(1f)
            .let {
                if (cardFocusRequester != null) it.focusRequester(cardFocusRequester) else it
            }
            .let {
                if (!isTv && hasPointerEnter) {
                    it.pointerInput(hasPointerEnter) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                if (ev.type == PointerEventType.Enter) currentOnPointerEnter?.invoke()
                            }
                        }
                    }
                } else it
            }
    val previewRailColor = palette.liveGreen
    DialbirdDoubleRingCard(modifier = cardMod, onFocused = onFocused, onLongClick = onLongClick, onClick = onClick) {
            if (isPhoneCompact) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            if (isPreviewing) {
                                val rw = 3.dp.toPx()
                                val rx = if (isRtl) size.width - rw else 0f
                                drawRect(previewRailColor, Offset(rx, 0f), Size(rw, size.height))
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ChannelBadgeOrLogo(channel = channel, size = 36.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                channel.channelNumber?.let { num ->
                                    Text(
                                        text = num.toString(),
                                        color = if (isPreviewing) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdTextMuted,
                                        style = com.dialbird.app.ui.theme.TabularTextStyle,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                    )
                                }
                                Text(
                                    text = channel.title,
                                    color = if (isPreviewing) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (isFavorite) {
                                    DialbirdFavoriteStarGlyph(filled = true, tint = com.dialbird.app.ui.theme.DialbirdAccentText, size = 13.dp)
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isPreviewing) {
                                    Box(Modifier.width(6.dp).height(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(DialbirdLiveGreen))
                                }
                                Text(DialbirdStringMappers.localizedBucketLabel(channel.bucket), color = DialbirdTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (isNowPlaying) DialbirdMetadataTag(stringResource(Res.string.guide_now_playing_badge), DialbirdLiveGreen)
                                if (verifiedBadge != null) DialbirdMetadataTag(verifiedBadge, DialbirdLiveGreen)
                                else if (channel.heightPx > 0) DialbirdMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier), com.dialbird.app.ui.theme.DialbirdAccentText)
                                if (channel.hasCatchup) DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdLiveGreen)
                                if (isUnhealthy) DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                            }
                        }
                    }
                    Text(
                        text = nowProg?.title?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.guide_live_broadcast_title),
                        color = if (nowProg != null) DialbirdWhite else DialbirdTextMuted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val trackColor = palette.cardDivider
                            val fillColor = palette.accentText
                            Spacer(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(3.dp)
                                    .drawBehind {
                                        val cur = nowSecState?.value ?: nowSec
                                        val dur = (nowProg.endEpochSec - nowProg.startEpochSec).coerceAtLeast(1L).toFloat()
                                        val frac = ((cur - nowProg.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                        val r = CornerRadius(size.height / 2f)
                                        drawRoundRect(trackColor, cornerRadius = r)
                                        val fw = size.width * frac
                                        if (fw > 0f) {
                                            val left = if (isRtl) size.width - fw else 0f
                                            drawRoundRect(fillColor, Offset(left, 0f), Size(fw, size.height), r)
                                        }
                                    },
                            )
                            if (timeRangeLabel.isNotEmpty()) {
                                Text(
                                    text = timeRangeLabel,
                                    color = DialbirdTextSubtle,
                                    style = com.dialbird.app.ui.theme.TabularTextStyle,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    if (nextProg != null) {
                        Text(
                            text = stringResource(Res.string.guide_next_program, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                            color = DialbirdTextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            if (isPreviewing) {
                                val rw = 3.dp.toPx()
                                val rx = if (isRtl) size.width - rw else 0f
                                drawRect(previewRailColor, Offset(rx, 0f), Size(rw, size.height))
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChannelBadgeOrLogo(channel = channel, size = 44.dp)
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(0.36f).widthIn(min = 160.dp, max = 270.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            channel.channelNumber?.let { num ->
                                Text(
                                    text = num.toString(),
                                    color = if (isPreviewing) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdTextMuted,
                                    style = com.dialbird.app.ui.theme.TabularTextStyle,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                text = channel.title,
                                color = if (isPreviewing) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isFavorite) {
                                DialbirdFavoriteStarGlyph(filled = true, tint = com.dialbird.app.ui.theme.DialbirdAccentText, size = 14.dp)
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (isPreviewing) {
                                Box(Modifier.width(6.dp).height(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(DialbirdLiveGreen))
                            }
                            Text(DialbirdStringMappers.localizedBucketLabel(channel.bucket), color = DialbirdTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (isNowPlaying) DialbirdMetadataTag(stringResource(Res.string.guide_now_playing_badge), DialbirdLiveGreen)
                            if (verifiedBadge != null) DialbirdMetadataTag(verifiedBadge, DialbirdLiveGreen)
                            else if (channel.heightPx > 0) DialbirdMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(channel.heightPx, channel.fpsTier), com.dialbird.app.ui.theme.DialbirdAccentText)
                            if (channel.hasCatchup) DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdLiveGreen)
                            if (isUnhealthy) DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Spacer(modifier = Modifier.width(1.dp).height(36.dp).background(DialbirdCardDivider.copy(alpha = 0.65f)))
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(0.64f)) {
                        Text(
                            text = nowProg?.title?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.guide_live_broadcast_title),
                            color = if (nowProg != null) DialbirdWhite else DialbirdTextMuted,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
                            Spacer(modifier = Modifier.height(5.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(0.88f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val trackColor = palette.cardDivider
                                val fillColor = palette.accentText
                                Spacer(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(3.dp)
                                        .drawBehind {
                                            val cur = nowSecState?.value ?: nowSec
                                            val dur = (nowProg.endEpochSec - nowProg.startEpochSec).coerceAtLeast(1L).toFloat()
                                            val frac = ((cur - nowProg.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                                            val r = CornerRadius(size.height / 2f)
                                            drawRoundRect(trackColor, cornerRadius = r)
                                            val fw = size.width * frac
                                            if (fw > 0f) {
                                                val left = if (isRtl) size.width - fw else 0f
                                                drawRoundRect(fillColor, Offset(left, 0f), Size(fw, size.height), r)
                                            }
                                        },
                                )
                                if (timeRangeLabel.isNotEmpty()) {
                                    Text(
                                        text = timeRangeLabel,
                                        color = DialbirdTextSubtle,
                                        style = com.dialbird.app.ui.theme.TabularTextStyle,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        if (nextProg != null) {
                            Text(
                                text = stringResource(Res.string.guide_next_program, formatEpochClock(nextProg.startEpochSec, activeTimeZone, use24Hour, activeLocale), nextProg.title),
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        val channelOptionsDesc = stringResource(Res.string.a11y_channel_options_for, channel.title)
        if (isPhoneCompact && onLongClick != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onToggleFavorite != null) DialbirdFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
                DialbirdActionPill("⋮", maxLines = 1, contentDescription = channelOptionsDesc, onClick = onLongClick)
            }
        } else {
            if (showOptions && onLongClick != null) {
                DialbirdActionPill("⋮", maxLines = 1, contentDescription = channelOptionsDesc, onClick = onLongClick)
            }
            if (onToggleFavorite != null) DialbirdFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
        }
    }
}

internal fun restoreChannelOrFallbackFocus(
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
) {
    val restored = runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
    if (!restored) {
        runCatching { fallbackFocusRequester.requestFocus() }
    }
}

@Composable
fun RestoreChannelFocusEffect(
    pendingRestore: Boolean,
    focusSeq: Int,
    targetChannelId: String?,
    listItemIndex: Int,
    scrollToItem: suspend (Int) -> Unit,
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
    onConsumed: () -> Unit,
    deferRestore: Boolean = false,
) {
    val currentListItemIndex by rememberUpdatedState(listItemIndex)
    val currentScrollToItem by rememberUpdatedState(scrollToItem)
    val currentOnConsumed by rememberUpdatedState(onConsumed)
    LaunchedEffect(pendingRestore, focusSeq, targetChannelId, deferRestore) {
        if (!pendingRestore || focusSeq <= 0 || deferRestore) return@LaunchedEffect
        delay(24L)
        val idx = currentListItemIndex
        if (idx >= 0) {
            currentScrollToItem(idx)
            delay(24L)
            restoreChannelOrFallbackFocus(targetFocusRequester, fallbackFocusRequester)
        } else {
            runCatching { fallbackFocusRequester.requestFocus() }
        }
        currentOnConsumed()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuideHealthBanner(
    health: com.dialbird.app.data.ingest.GuideHealthSummary,
    isSyncing: Boolean,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    onSyncAll: () -> Unit,
    onRetryGuide: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val borderColor = when (health.status) {
        com.dialbird.app.data.ingest.GuideHealthStatus.GUIDE_STALE -> DialbirdRose.copy(alpha = 0.7f)
        com.dialbird.app.data.ingest.GuideHealthStatus.NO_CHANNELS_MATCHED,
        com.dialbird.app.data.ingest.GuideHealthStatus.NO_GUIDE_CONFIGURED -> DialbirdGold.copy(alpha = 0.7f)
        else -> DialbirdBorderSubtle
    }
    val titleColor = when (health.status) {
        com.dialbird.app.data.ingest.GuideHealthStatus.GUIDE_STALE -> DialbirdRose
        com.dialbird.app.data.ingest.GuideHealthStatus.NO_CHANNELS_MATCHED,
        com.dialbird.app.data.ingest.GuideHealthStatus.NO_GUIDE_CONFIGURED -> DialbirdGold
        else -> com.dialbird.app.ui.theme.DialbirdAccentText
    }
    val sourcesText = health.affectedSourceNames.joinToString(", ").ifBlank { "-" }
    val titleText = stringResource(
        when (health.status) {
            com.dialbird.app.data.ingest.GuideHealthStatus.IMPORTING_GUIDE -> Res.string.guide_health_importing_title
            com.dialbird.app.data.ingest.GuideHealthStatus.NO_GUIDE_CONFIGURED -> Res.string.guide_health_none_title
            com.dialbird.app.data.ingest.GuideHealthStatus.GUIDE_STALE -> Res.string.guide_health_stale_title
            com.dialbird.app.data.ingest.GuideHealthStatus.NO_CHANNELS_MATCHED -> Res.string.guide_health_unmatched_title
            com.dialbird.app.data.ingest.GuideHealthStatus.HEALTHY -> Res.string.guide_health_importing_title
        }
    )
    val displayErrorText = when {
        health.sourceErrorLines.isNotEmpty() -> health.sourceErrorLines.joinToString("\n")
        health.errorSummary.isNotBlank() -> health.errorSummary
        else -> ""
    }
    val bodyText = when (health.status) {
        com.dialbird.app.data.ingest.GuideHealthStatus.IMPORTING_GUIDE ->
            stringResource(Res.string.guide_health_importing_body)
        com.dialbird.app.data.ingest.GuideHealthStatus.NO_GUIDE_CONFIGURED ->
            stringResource(Res.string.guide_health_none_body)
        com.dialbird.app.data.ingest.GuideHealthStatus.GUIDE_STALE ->
            when {
                health.hasPlaylistSyncError && displayErrorText.isNotEmpty() -> displayErrorText
                displayErrorText.isNotEmpty() -> stringResource(Res.string.guide_health_stale_body, displayErrorText)
                else -> stringResource(Res.string.guide_health_stale_body_generic)
            }
        com.dialbird.app.data.ingest.GuideHealthStatus.NO_CHANNELS_MATCHED ->
            stringResource(Res.string.guide_health_unmatched_body, sourcesText)
        com.dialbird.app.data.ingest.GuideHealthStatus.HEALTHY -> ""
    }
    val neverLabel = stringResource(Res.string.guide_health_never)
    val zoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val playlistTimeLabel = if (health.latestPlaylistSyncEpochSec > 0L) {
        com.dialbird.app.i18n.LocaleFormatters.formatDateTimeWithZone(
            health.latestPlaylistSyncEpochSec * 1000L,
            zoneId,
            use24HourTime,
            activeLocale,
        )
    } else {
        neverLabel
    }
    val guideTimeLabel = if (health.latestGuideSyncEpochSec > 0L) {
        com.dialbird.app.i18n.LocaleFormatters.formatDateTimeWithZone(
            health.latestGuideSyncEpochSec * 1000L,
            zoneId,
            use24HourTime,
            activeLocale,
        )
    } else {
        neverLabel
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GuideBarShape)
            .background(DialbirdCardSurface)
            .border(1.dp, borderColor, GuideBarShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(titleText, color = titleColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            if (bodyText.isNotEmpty()) {
                Text(
                    text = bodyText,
                    color = if (health.hasPlaylistSyncError) DialbirdRose else DialbirdTextMuted,
                    fontSize = 12.sp,
                    maxLines = if (health.sourceErrorLines.isNotEmpty() || health.hasPlaylistSyncError) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (health.latestPlaylistSyncEpochSec > 0L || health.latestGuideSyncEpochSec > 0L) {
                Text(
                    text = stringResource(Res.string.guide_health_times, playlistTimeLabel, guideTimeLabel),
                    color = DialbirdTextSubtle,
                    style = com.dialbird.app.ui.theme.TabularTextStyle,
                    fontSize = 11.sp,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (health.status == com.dialbird.app.data.ingest.GuideHealthStatus.NO_GUIDE_CONFIGURED) {
                DialbirdActionPill(
                    label = stringResource(Res.string.guide_health_settings_btn),
                    accentTint = DialbirdGold,
                    onClick = onOpenSettings,
                )
            } else if (health.status != com.dialbird.app.data.ingest.GuideHealthStatus.IMPORTING_GUIDE) {
                if (health.hasPlaylistSyncError) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_sync_now),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !isSyncing,
                        onClick = onSyncAll,
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_health_settings_btn),
                        onClick = onOpenSettings,
                    )
                } else {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_health_retry_btn),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !isSyncing,
                        onClick = onRetryGuide,
                    )
                }
            }
        }
    }
}
