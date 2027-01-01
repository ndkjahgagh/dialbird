package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalDesktopDirectorySearch
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.browse.BrowseChannelContextMenuHost
import com.dialbird.app.ui.browse.BrowseGroupsAndOrderDialog
import com.dialbird.app.ui.browse.rememberIsCompactKeyboardOpen
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isDesktopRefreshShortcut
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.rememberChannelNumberInput
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

internal val GUIDE_TALL_SCRIPT_LANGS = setOf("hi", "ar")
internal const val MIN_GUIDE_STEP_OFFSET = -144
internal const val MAX_GUIDE_STEP_OFFSET = 336

internal val GuideBarShape = RoundedCornerShape(CinemaTokens.RadiusControl)
internal val GuideTimeHeaderShape = RoundedCornerShape(CinemaTokens.RadiusGuideCell)
internal val GuideSpotlightShape = RoundedCornerShape(CinemaTokens.RadiusControl)
internal val GuidePreviewShape = RoundedCornerShape(CinemaTokens.RadiusGuideCell)

@Composable
fun TvGuideScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Budget inside the app's rails, system insets and bottom navigation.
        val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 2.5f)
        // Preserve a full grid on short windows. The viewer can opt back into preview.
        val requiredHeight = if (state.isTvDevice) 212.dp + 82.dp * fontScale else 240.dp + 200.dp * fontScale
        val shortWindow = maxHeight < requiredHeight
        GuideContent(state, viewModel, activeTimeZone, isPhoneCompact, shortWindow, state.isTvDevice && maxHeight < 490.dp * fontScale)
    }
}

@Composable
private fun GuideContent(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    shortWindow: Boolean,
    preferCompact: Boolean,
) {
    val haptic = LocalHapticFeedback.current
    val canChooseDensity = state.tvGuideGridMode && !isPhoneCompact && !shortWindow
    var compactSelected by rememberSaveable(state.activeProfile.id, preferCompact) { mutableStateOf(preferCompact) }
    val compactGuide = shortWindow || (canChooseDensity && compactSelected)
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val previewSurfaceMode = if (state.tvGuideGridMode) {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.GUIDE_TIME_GRID
    } else {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST
    }
    val previewVisible = GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide && !compactGuide && (state.tvGuideGridMode || !state.tvGuideReplaysOnly),
        surfaceMode = previewSurfaceMode,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    // Also stop a late preview completion after the compact switch cancelled dwell.
    LaunchedEffect(previewVisible, if (compactGuide) state.guidePreviewChannelId else null) {
        if (!previewVisible) viewModel.stopGuidePreview()
    }
    LaunchedEffect(SnapshotKey(state.visibleChannels), state.guidePreviewChannelId) {
        val prevId = state.guidePreviewChannelId
        if (prevId != null && prevId !in viewModel.visiblePositions(state.visibleChannels)) {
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
    if (state.sources.isNotEmpty() && state.sources.none { it.enabled } && state.visibleChannels.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 640.dp).verticalScroll(rememberScrollState())) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.guide_all_sources_disabled_title),
                    body = stringResource(Res.string.guide_all_sources_disabled_body),
                    actionLabel = stringResource(Res.string.common_open_settings),
                    onAction = { viewModel.settings.openSourcesInSettings() },
                )
            }
        }
        return
    }
    if (state.sources.isEmpty() && state.visibleChannels.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 640.dp).verticalScroll(rememberScrollState())) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.guide_connect_title),
                    body = stringResource(Res.string.guide_connect_body),
                    actionLabel = stringResource(if (state.isTvDevice) Res.string.guide_setup_from_phone_qr else Res.string.guide_add_source),
                    onAction = {
                        if (state.isTvDevice) {
                            viewModel.selectSection(NavSection.SETTINGS)
                            viewModel.startLanOnboarding()
                        } else {
                            viewModel.settings.openSourcesInSettings()
                        }
                    },
                    secondaryActionLabel = if (state.isTvDevice) stringResource(Res.string.guide_add_source_settings) else null,
                    onSecondaryAction = { viewModel.settings.openSourcesInSettings() },
                )
            }
        }
        return
    }

    val showFavoritesOnly = state.tvGuideFavoritesOnly
    val showReplaysOnly = state.tvGuideReplaysOnly
    val nowSecState = rememberEpgNowBucketSecState(state.epgSummaryEpochSec)
    val allChannels = state.visibleChannels
    val resolvedProjection = rememberGuideChannelProjection(
        allChannels = allChannels,
        selectedBucket = state.selectedBucket,
        unhealthyChannelIds = state.unhealthyChannelIds,
        showUnhealthyFeeds = state.showUnhealthyFeeds,
        favoriteOrderIds = remember(SnapshotKey(state.favoriteOrderIds), SnapshotKey(state.favoriteChannelIds)) {
            guideFavoriteOrder(state.favoriteOrderIds, state.favoriteChannelIds)
        },
        showFavoritesOnly = showFavoritesOnly,
        showReplaysOnly = showReplaysOnly,
        nowSecState = nowSecState,
        epgByChannelId = state.epgByChannelId,
        replayWindowProgramsByChannelId = state.replayWindowProgramsByChannelId,
        viewModel = viewModel,
    )
    val isProjectionReady = resolvedProjection.isProjectionReady
    val offlineCount = resolvedProjection.projection.offlineCount
    val favoriteChannels = resolvedProjection.projection.favoriteChannels
    val replayFilterResult = resolvedProjection.projection.replayFilterResult
    val displayedChannels = resolvedProjection.projection.displayedChannels
    val rowIndexById = resolvedProjection.projection.rowIndexById
    val distinctBuckets = remember(state.buckets) { state.buckets.distinct() }

    LaunchedEffect(isProjectionReady, SnapshotKey(rowIndexById), state.guidePreviewChannelId) {
        if (!isProjectionReady) return@LaunchedEffect
        val prevId = state.guidePreviewChannelId
        if (prevId != null && prevId !in rowIndexById) {
            viewModel.stopGuidePreview()
        }
    }

    val listState = rememberLazyListState()
    val requestNotifyPermission = rememberPlatformNotificationPermissionRequester()
    val targetChannelId = state.lastReturnedChannelId?.takeIf { it in rowIndexById } ?: displayedChannels.firstOrNull()?.channelId
    val targetFocusRequester = remember { FocusRequester() }
    val gridEntryFocusRequester = remember { FocusRequester() }
    val filterBarEntryFocusRequester = remember { FocusRequester() }
    val healthBannerFocusRequester = remember { FocusRequester() }
    val spotlightActionFocusRequester = remember { FocusRequester() }
    val searchBtnFocusRequester = remember { FocusRequester() }

    var contextChannel by remember(state.activeProfile.id) { mutableStateOf<ChannelEntity?>(null) }
    var hasOpenedChannelOptions by rememberSaveable(state.activeProfile.id) { mutableStateOf(false) }
    var detailTarget by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var detailReturnFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var recordingTarget by remember { mutableStateOf<Pair<ChannelEntity, EpgProgramEntity>?>(null) }
    var modalRestoreTarget by remember { mutableStateOf<GuideFocusRestoreTarget?>(null) }
    var modalRestoreSeq by remember { mutableIntStateOf(0) }
    var showGuideSearch by remember(state.activeProfile.id) { mutableStateOf(false) }
    var showGroupsDialog by remember(state.activeProfile.id) { mutableStateOf(false) }
    var groupsReorderName by remember(state.activeProfile.id) { mutableStateOf<String?>(null) }
    // The grid owns the picker. A filtered-out grid must not keep modal or keypad state.
    val canJumpDate = state.tvGuideGridMode && (state.isTvDevice || shortWindow) && displayedChannels.isNotEmpty()
    var showDateJump by remember(canJumpDate, state.activeProfile.id) { mutableStateOf(false) }
    val dateJumpFocus = remember { FocusRequester() }
    val gridDialogs = remember(
        state.activeProfile.id, state.effectiveParentRules, state.tvGuideGridMode, displayedChannels.isEmpty(),
    ) { GuideGridDialogs() }
    val windowStep = rememberSaveable { mutableIntStateOf(0) }
    val timePan = rememberScrollState()
    val jumpScope = rememberCoroutineScope()
    val jumpToStep: (Int) -> Unit = { step ->
        if (step == 0 && showReplaysOnly) viewModel.setTvGuideReplaysOnly(false)
        windowStep.intValue = step
        // An explicit jump must also cancel a fling when the step is already zero.
        jumpScope.launch { timePan.scrollTo(0) }
    }
    var showHealth by remember(shortWindow, state.guideHealth.shouldShowBanner) { mutableStateOf(false) }
    var replayChannelId by remember(state.activeProfile.id, showReplaysOnly, state.tvGuideGridMode) {
        mutableStateOf<String?>(null)
    }
    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    val replayChannel = if (replaysLocked) null else replayChannelId?.let { id ->
        rowIndexById[id]?.let(displayedChannels::getOrNull)
    }
    val replayChoices = replayChannel?.let { replayFilterResult?.programsByChannelId?.get(it.channelId) }.orEmpty()
    LaunchedEffect(replayChannelId, isProjectionReady, replayChoices.isEmpty(), replaysLocked) {
        if (replaysLocked || (isProjectionReady && replayChoices.isEmpty())) replayChannelId = null
    }
    val canQueryPreviewSlot = previewVisible && !state.singlePlayer.isSinglePlayerOpen && state.guidePreviewChannelId != null
    val playingPreviewChannelId = if (canQueryPreviewSlot) {
        val initialPreviewChannelId = remember(viewModel.playbackEngine) {
            mapGuidePreviewSlotVisualState(viewModel.playbackEngine.slots.value[0]).renderedChannelId
        }
        remember(viewModel.playbackEngine) {
            viewModel.playbackEngine.slots
                .map { slots -> mapGuidePreviewSlotVisualState(slots[0]).renderedChannelId }
                .distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = initialPreviewChannelId).value
    } else null
    val currentlyPlayingChannelId = when {
        state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeChannelId.isNotBlank() -> state.singlePlayer.activeChannelId
        playingPreviewChannelId != null -> playingPreviewChannelId
        else -> null
    }
    val hasFullscreenLiveVideo = state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.isLiveStream
    val hasAnyGuideModal = gridDialogs.isOpen || contextChannel != null || detailTarget != null || recordingTarget != null || showGuideSearch || showGroupsDialog || showDateJump || showHealth || replayChannelId != null
    var prevModalOpen by remember { mutableStateOf(false) }
    LaunchedEffect(hasAnyGuideModal) {
        if (prevModalOpen && !hasAnyGuideModal && modalRestoreTarget != null) {
            modalRestoreSeq++
        }
        prevModalOpen = hasAnyGuideModal
    }

    val keypad = rememberChannelNumberInput(viewModel, state.activeProfile.id, !hasAnyGuideModal)
    val keypadBuffer = keypad.display
    PlatformBackHandler(
        enabled = keypad.active && !hasAnyGuideModal && !state.singlePlayer.isSinglePlayerOpen,
    ) { keypad.cancel() }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = showDateJump,
        restoreTarget = dateJumpFocus,
        enabled = state.isTvDevice && canJumpDate,
    )

    RestoreFocusOnOverlayDismiss(
        overlayOpen = showGroupsDialog || showHealth,
        restoreTarget = filterBarEntryFocusRequester,
        enabled = state.isTvDevice && !hasAnyGuideModal,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = gridDialogs.isOpen,
        restoreTarget = gridEntryFocusRequester,
        fallbackTarget = filterBarEntryFocusRequester,
        enabled = state.isTvDevice && !hasAnyGuideModal && modalRestoreTarget == null,
    )

    // Restore TV focus after closing Guide Search, Program Detail, Record, or Channel Context modals.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = showGuideSearch,
        restoreTarget = searchBtnFocusRequester,
        enabled = state.isTvDevice && detailTarget == null,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = contextChannel != null || detailTarget != null || recordingTarget != null || replayChannelId != null,
        restoreTargetProvider = { detailReturnFocus ?: if (targetChannelId != null) targetFocusRequester else filterBarEntryFocusRequester },
        fallbackTarget = filterBarEntryFocusRequester,
        enabled = state.isTvDevice && !(state.tvGuideGridMode && modalRestoreTarget != null),
    )

    var prevGuideRestricted by remember { mutableStateOf(state.effectiveParentRules.restricted) }
    var prevGuideProfileId by remember { mutableStateOf(state.activeProfile.id) }

    LaunchedEffect(replaysLocked, state.tvGuideReplaysOnly) {
        if (replaysLocked && state.tvGuideReplaysOnly) {
            viewModel.setTvGuideReplaysOnly(false)
        }
    }

    LaunchedEffect(state.guideSearchQuery, state.guideSearchRequestSeq, state.guideSearchConsumedSeq) {
        if ((state.guideSearchQuery.isNotBlank() || state.guideSearchRequestSeq > state.guideSearchConsumedSeq) &&
            !state.effectiveParentRules.restricted
        ) {
            showGuideSearch = true
            viewModel.consumeGuideSearchRequest()
        }
    }

    LaunchedEffect(
        state.effectiveParentRules.restricted,
        state.isMutationRestricted,
        state.activeProfile.id,
        SnapshotKey(state.visibleChannels),
        state.enabledModules.effectiveDvr,
    ) {
        val restrictedNow = state.effectiveParentRules.restricted
        val profileNow = state.activeProfile.id
        if (restrictedNow && showGuideSearch && (!prevGuideRestricted || profileNow != prevGuideProfileId)) {
            detailReturnFocus = null
            showGuideSearch = false
        }
        prevGuideRestricted = restrictedNow
        prevGuideProfileId = profileNow
        if (state.isMutationRestricted) {
            showGroupsDialog = false
            groupsReorderName = null
        }
        if ((!state.enabledModules.effectiveDvr || state.isMutationRestricted) && recordingTarget != null) {
            recordingTarget = null
        }
        val cId = contextChannel?.channelId
        val dId = detailTarget?.first?.channelId
        val rId = recordingTarget?.first?.channelId
        if (cId != null || dId != null || rId != null) {
            val visiblePos = viewModel.visiblePositions(state.visibleChannels)
            if (cId != null && cId !in visiblePos) contextChannel = null
            if (dId != null && dId !in visiblePos) detailTarget = null
            if (rId != null && rId !in visiblePos) recordingTarget = null
        }
    }

    val listItemIndex = remember(targetChannelId, SnapshotKey(rowIndexById)) {
        targetChannelId?.let(rowIndexById::get) ?: -1
    }
    RestoreChannelFocusEffect(
        pendingRestore = state.pendingDirectoryFocusRestore && !(state.tvGuideGridMode && state.lastReturnedProgramStartSec != null),
        focusSeq = state.returnToDirectoryFocusSeq,
        targetChannelId = targetChannelId,
        listItemIndex = listItemIndex,
        scrollToItem = { listState.scrollToItem(it) },
        targetFocusRequester = targetFocusRequester,
        fallbackFocusRequester = filterBarEntryFocusRequester,
        onConsumed = viewModel::consumePendingDirectoryFocusRestore,
        deferRestore = !isProjectionReady,
    )

    val hasEnabledSources = remember(state.sources) { state.sources.any { it.enabled } }
    val desktopSearch = LocalDesktopDirectorySearch.current
    val guideSearchShortcutAvailable = !hasAnyGuideModal &&
        !state.effectiveParentRules.restricted &&
        !state.isProfilePickerVisible &&
        !state.isProfileSelectionRequired
    val guideRefreshShortcutAvailable = !hasAnyGuideModal &&
        hasEnabledSources &&
        !state.isSyncing &&
        !state.isProfilePickerVisible &&
        !state.isProfileSelectionRequired
    if (desktopSearch != null) {
        val openSearchAction = remember(guideSearchShortcutAvailable) {
            if (guideSearchShortcutAvailable) {
                {
                    detailReturnFocus = null
                    showGuideSearch = true
                }
            } else {
                null
            }
        }
        val refreshAction = remember(guideRefreshShortcutAvailable, viewModel) {
            if (guideRefreshShortcutAvailable) {
                { viewModel.syncAllSources() }
            } else {
                null
            }
        }
        DisposableEffect(desktopSearch, openSearchAction, refreshAction) {
            desktopSearch.onOpenSearch = openSearchAction
            desktopSearch.onRefresh = refreshAction
            onDispose {
                if (desktopSearch.onOpenSearch === openSearchAction) desktopSearch.onOpenSearch = null
                if (desktopSearch.onRefresh === refreshAction) desktopSearch.onRefresh = null
            }
        }
    }

    val toggleFavoriteChannel: (ChannelEntity) -> Unit = { ch ->
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        viewModel.toggleFavorite(ch.channelId, ch.title)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { ev ->
                if (!hasAnyGuideModal && ev.isDesktopRefreshShortcut()) {
                    if (guideRefreshShortcutAvailable && ev.dialbirdRepeatCount == 0) {
                        viewModel.syncAllSources()
                    }
                    return@onPreviewKeyEvent guideRefreshShortcutAvailable
                }
                !hasAnyGuideModal && keypad.handle(ev)
            },
    ) {
        val ambientPalette = LocalDialbirdColors.current
        if (hasFullscreenLiveVideo) {
            PlatformVideoSurface(
                slotId = 0,
                aspectMode = VideoAspectMode.FILL,
                useTextureView = false,
                modifier = Modifier.matchParentSize(),
            )
            Box(Modifier.matchParentSize().background(CinemaGlassDarkPalette.overlayScrim))
        }
        val contentPalette = if (hasFullscreenLiveVideo) CinemaGlassDarkPalette else ambientPalette
        val heldGuideNotices = remember(state.guideHealthBySource, state.sources, state.extraEpgSources) {
            resolveHeldGuideNotices(state)
        }
        val showGuideHealthBanner = state.guideHealth.shouldShowBanner || heldGuideNotices.isNotEmpty()
        val isSpotlightVisible = state.tvGuideGridMode && !compactGuide && !isPhoneCompact
        val hasFocusableHealthBanner = !shortWindow && showGuideHealthBanner &&
            state.guideHealth.status != GuideHealthStatus.IMPORTING_GUIDE &&
            (!state.isSyncing || state.guideHealth.hasPlaylistSyncError ||
                state.guideHealth.status == GuideHealthStatus.NO_GUIDE_CONFIGURED ||
                heldGuideNotices.isNotEmpty())
        val verticalFocusBands = remember(hasFocusableHealthBanner, isSpotlightVisible) {
            resolveGuideVerticalFocusBands(
                hasFocusableHealthBanner = hasFocusableHealthBanner,
                isSpotlightVisible = isSpotlightVisible,
            )
        }
        val focusGuideBand: (GuideFocusBand) -> Boolean = { band ->
            when (band) {
                GuideFocusBand.FILTER_BAR -> runCatching { filterBarEntryFocusRequester.requestFocus() }.getOrDefault(false)
                GuideFocusBand.HEALTH_BANNER -> runCatching { healthBannerFocusRequester.requestFocus() }.getOrDefault(false)
                GuideFocusBand.SPOTLIGHT -> runCatching { spotlightActionFocusRequester.requestFocus() }.getOrDefault(false)
                GuideFocusBand.GRID -> if (state.tvGuideGridMode) {
                    runCatching { gridEntryFocusRequester.requestFocus() }.getOrDefault(false)
                } else false // Let normal focus search enter the list preview before its rows.
            }
        }
        CompositionLocalProvider(
            LocalDialbirdColors provides contentPalette,
            LocalVideoOverlaySurface provides hasFullscreenLiveVideo,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                TvGuideFilterBar(
                    state = state,
                    viewModel = viewModel,
                    allChannelsCount = allChannels.size,
                    favoriteChannelsCount = favoriteChannels.size,
                    offlineCount = offlineCount,
                    distinctBuckets = distinctBuckets,
                    showFavoritesOnly = showFavoritesOnly,
                    showReplaysOnly = showReplaysOnly,
                    replaysLocked = replaysLocked,
                    canChooseDensity = canChooseDensity,
                    compactGuide = compactGuide,
                    showGuideSearch = showGuideSearch,
                    showGroupsDialog = showGroupsDialog,
                    dateJumpFocus = dateJumpFocus,
                    searchBtnFocusRequester = searchBtnFocusRequester,
                    filterBarEntryFocusRequester = filterBarEntryFocusRequester,
                    onFocusBelowFilterBar = {
                        focusAdjacentGuideBand(verticalFocusBands, GuideFocusBand.FILTER_BAR, +1, focusGuideBand)
                    },
                    shortWindow = shortWindow,
                    onShowHealth = { showHealth = true },
                    onJumpNow = { jumpToStep(0) },
                    onOpenDateJump = if (canJumpDate) ({ showDateJump = true }) else null,
                    onToggleCompactGuide = { compactSelected = !compactSelected },
                    onToggleViewMode = {
                        modalRestoreTarget = null
                        viewModel.setTvGuideGridMode(!state.tvGuideGridMode)
                    },
                    onOpenSearch = {
                        detailReturnFocus = null
                        showGuideSearch = true
                    },
                    onOpenGroups = {
                        groupsReorderName = null
                        showGroupsDialog = true
                    },
                )
                val healthBanner: @Composable () -> Unit = {
                    GuideHealthBanner(
                        health = state.guideHealth,
                        isSyncing = state.isSyncing,
                        isTvDevice = state.isTvDevice,
                        activeTimeZone = activeTimeZone,
                        use24HourTime = state.use24HourTime,
                        primaryActionFocusRequester = if (hasFocusableHealthBanner) healthBannerFocusRequester else null,
                        onNavigateUp = {
                            !shortWindow && focusAdjacentGuideBand(verticalFocusBands, GuideFocusBand.HEALTH_BANNER, -1, focusGuideBand)
                        },
                        onNavigateDown = {
                            !shortWindow && focusAdjacentGuideBand(verticalFocusBands, GuideFocusBand.HEALTH_BANNER, +1, focusGuideBand)
                        },
                        onSyncAll = {
                            if (hasFocusableHealthBanner && state.isTvDevice) focusGuideBand(GuideFocusBand.FILTER_BAR)
                            viewModel.syncAllSources()
                        },
                        onRetryGuide = {
                            if (hasFocusableHealthBanner && state.isTvDevice) focusGuideBand(GuideFocusBand.FILTER_BAR)
                            viewModel.syncEpgOnlyNow()
                        },
                        onOpenSettings = { viewModel.selectSection(NavSection.SETTINGS) },
                        heldGuideNotices = heldGuideNotices,
                        onAcceptHeldGuideFeed = if (!state.isMutationRestricted) {
                            { sourceId ->
                                if (hasFocusableHealthBanner && state.isTvDevice) focusGuideBand(GuideFocusBand.FILTER_BAR)
                                jumpScope.launch { viewModel.acceptHeldGuideFeed(sourceId) }
                            }
                        } else null,
                    )
                }
                if (showHealth) {
                    AdaptiveDialogScaffold(
                        title = guideHealthTitle(state.guideHealth.status),
                        onDismissRequest = { showHealth = false },
                        maxWidth = 580.dp,
                        autoFocusCloseOnTv = true,
                    ) {
                        Box(Modifier.verticalScroll(rememberScrollState())) { healthBanner() }
                    }
                } else if (!shortWindow && showGuideHealthBanner) {
                    Spacer(modifier = Modifier.height(8.dp))
                    healthBanner()
                }
                Spacer(modifier = Modifier.height(if (shortWindow || (state.isTvDevice && canChooseDensity)) 2.dp else 10.dp))

                if (displayedChannels.isEmpty()) {
                    TvGuideEmptyChannelsState(
                        state = state,
                        viewModel = viewModel,
                        isProjectionReady = isProjectionReady,
                        showFavoritesOnly = showFavoritesOnly,
                        showReplaysOnly = showReplaysOnly,
                        onOpenGroups = {
                            groupsReorderName = null
                            showGroupsDialog = true
                        },
                    )
                } else if (state.tvGuideGridMode) {
                    VirtualizedTimelineEpgView(
                        dialogs = gridDialogs,
                        gridEntryFocusRequester = gridEntryFocusRequester,
                        isProjectionReady = isProjectionReady,
                        state = state,
                        viewModel = viewModel,
                        channels = displayedChannels,
                        rowIndexById = rowIndexById,
                        nowSecState = nowSecState,
                        activeTimeZone = activeTimeZone,
                        isPhoneCompact = isPhoneCompact,
                        previewVisible = previewVisible,
                        compactGuide = compactGuide,
                        onRecordProgram = if (state.enabledModules.effectiveDvr && !state.isMutationRestricted) {
                            { channel, program ->
                                modalRestoreTarget = GuideFocusRestoreTarget(
                                    channelId = channel.channelId,
                                    programStartSec = program.startEpochSec,
                                    originType = GuideFocusOriginType.PROGRAM,
                                )
                                recordingTarget = channel to program
                            }
                        } else null,
                        onToggleReminder = if (!state.isMutationRestricted) {
                            { ch, prog, rem ->
                                if (rem != null) {
                                    viewModel.cancelReminder(rem.reminderId)
                                } else {
                                    requestNotifyPermission()
                                    viewModel.scheduleReminder(
                                        title = prog.title,
                                        subtitle = ch.title,
                                        channelId = ch.channelId,
                                        gameId = "",
                                        triggerEpochSec = prog.startEpochSec,
                                    )
                                }
                            }
                        } else null,
                        listState = listState,
                        targetChannelId = targetChannelId,
                        currentlyPlayingChannelId = currentlyPlayingChannelId,
                        playingPreviewChannelId = playingPreviewChannelId,
                        targetFocusRequester = targetFocusRequester,
                        fallbackFocusRequester = filterBarEntryFocusRequester,
                        filterBarFocusRequester = filterBarEntryFocusRequester,
                        healthBannerFocusRequester = if (hasFocusableHealthBanner) healthBannerFocusRequester else null,
                        spotlightActionFocusRequester = spotlightActionFocusRequester,
                        modalRestoreTarget = modalRestoreTarget,
                        modalRestoreSeq = modalRestoreSeq,
                        onModalRestoreConsumed = { modalRestoreTarget = null },
                        showTvOptionsHint = state.isTvDevice && !hasOpenedChannelOptions,
                        windowStep = windowStep,
                        pan = timePan,
                        onTimeJump = jumpToStep,
                        shortWindow = shortWindow,
                        showDateJump = showDateJump,
                        onCloseDateJump = { showDateJump = false },
                        onOpenLive = remember(viewModel, isPhoneCompact, compactGuide) {
                            { ch ->
                                val cur = viewModel.uiState.value
                                if (!isPhoneCompact && !compactGuide &&
                                    cur.previewInGuide &&
                                    !cur.autoPreviewInGuide &&
                                    !cur.cast.isConnectingOrConnected &&
                                    cur.guidePreviewChannelId != ch.channelId
                                ) {
                                    viewModel.previewChannelInGuide(ch)
                                } else {
                                    viewModel.openChannelInSinglePlayer(ch)
                                }
                            }
                        },
                        onOpenProgramDetail = { ch, prog, focus ->
                            detailReturnFocus = focus
                            modalRestoreTarget = GuideFocusRestoreTarget(
                                channelId = ch.channelId,
                                programStartSec = prog.startEpochSec,
                                originType = GuideFocusOriginType.PROGRAM,
                            )
                            detailTarget = ch to prog
                        },
                        onChannelLongClick = { ch, originType, progStart, gapStart ->
                            hasOpenedChannelOptions = true
                            detailReturnFocus = null
                            modalRestoreTarget = GuideFocusRestoreTarget(
                                channelId = ch.channelId,
                                programStartSec = progStart,
                                gapStartSec = gapStart,
                                originType = originType,
                            )
                            contextChannel = ch
                        },
                        onToggleFavorite = toggleFavoriteChannel,
                    )
                } else {
                    TvGuideChannelListBody(
                        state = state,
                        viewModel = viewModel,
                        listState = listState,
                        displayedChannels = displayedChannels,
                        rowIndexById = rowIndexById,
                        replayFilterResult = replayFilterResult,
                        showReplaysOnly = showReplaysOnly,
                        hasResolvedProjectionKey = resolvedProjection.hasResolvedKey,
                        targetChannelId = targetChannelId,
                        playingPreviewChannelId = playingPreviewChannelId,
                        currentlyPlayingChannelId = currentlyPlayingChannelId,
                        nowSecState = nowSecState,
                        activeTimeZone = activeTimeZone,
                        isPhoneCompact = isPhoneCompact,
                        isCompactKeyboardOpen = isCompactKeyboardOpen,
                        hasOpenedChannelOptions = hasOpenedChannelOptions,
                        targetFocusRequester = targetFocusRequester,
                        favFilterFocusRequester = filterBarEntryFocusRequester,
                        onToggleFavorite = toggleFavoriteChannel,
                        allowListPreview = !shortWindow && !showReplaysOnly && !state.singlePlayer.isSinglePlayerOpen,
                        onChooseReplay = { ch, focus ->
                            if (!replaysLocked) {
                                detailReturnFocus = focus
                                replayChannelId = ch.channelId
                            }
                        },
                        onOpenChannelContext = { ch, focus ->
                            detailReturnFocus = focus
                            hasOpenedChannelOptions = true
                            contextChannel = ch
                        },
                    )
                }
            }
        }
        TvGuideKeypadOverlay(
            keypadBuffer = keypadBuffer,
            isOverflow = keypad.isOverflow,
        )
    }

    if (state.enabledModules.effectiveDvr && !state.isMutationRestricted) {
        recordingTarget?.let { (ch, prog) ->
            RecordDialog(
                ch, prog.title, prog.startEpochSec, prog.endEpochSec,
                activeTimeZone, viewModel,
                isEndTimeInferred = prog.isEndTimeInferred,
            ) { recordingTarget = null }
        }
    }
    if (replayChannel != null && replayChoices.isNotEmpty()) {
        GuideGroupedProgramsDialog(
            channel = replayChannel,
            programs = replayChoices.asReversed(),
            nowSecState = nowSecState,
            activeTimeZone = activeTimeZone,
            use24HourTime = state.use24HourTime,
            activeLocale = rememberActiveDialbirdLocale(),
            isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl,
            allowCatchup = !replaysLocked,
            catchupCapableSourceIds = state.catchupCapableSourceIds,
            onDismiss = { replayChannelId = null },
            onOpenProgramDetail = { channel, program, _ ->
                detailTarget = channel to program
            },
        )
    }
    detailTarget?.let { (ch, prog) ->
        TvGuideProgramDetailModalHost(
            channel = ch,
            program = prog,
            state = state,
            viewModel = viewModel,
            nowSecState = nowSecState,
            activeTimeZone = activeTimeZone,
            requestNotifyPermission = requestNotifyPermission,
            onRecord = { recordingTarget = ch to prog },
            onOpenChannelOptions = { contextChannel = ch },
            onDismiss = { detailTarget = null },
        )
    }

    if (showGroupsDialog && !state.isMutationRestricted) {
        BrowseGroupsAndOrderDialog(
            state = state,
            viewModel = viewModel,
            reorderGroupName = groupsReorderName,
            onChangeReorderGroup = { groupsReorderName = it },
            onDismiss = {
                groupsReorderName = null
                showGroupsDialog = false
            },
        )
    }

    if (showGuideSearch) {
        TvGuideSearchModalHost(
            state = state,
            viewModel = viewModel,
            nowSecState = nowSecState,
            activeTimeZone = activeTimeZone,
            replaysLocked = replaysLocked,
            onCloseSearch = { showGuideSearch = false },
            onClearReturnFocus = { detailReturnFocus = null },
            onClearModalRestore = { modalRestoreTarget = null },
            onResetWindowStep = { jumpToStep(0) },
            onOpenDetailFromSearch = { ch, prog ->
                detailReturnFocus = searchBtnFocusRequester
                modalRestoreTarget = null
                detailTarget = ch to prog
            },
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
}

@Composable
private fun TvGuideProgramDetailModalHost(
    channel: ChannelEntity,
    program: EpgProgramEntity,
    state: MainUiState,
    viewModel: DialbirdStore,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    requestNotifyPermission: () -> Unit,
    onRecord: () -> Unit,
    onOpenChannelOptions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val nowSec = nowSecState.value
    val canDirectArchive = StreamUrlResolver.isCatchupAvailable(channel, program, nowSec)
    val allowCatchup = !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)
    val canMutate = !state.isMutationRestricted
    val archiveCandidate = canDirectArchive && allowCatchup && canMutate && program.endEpochSec <= nowSec
    val hasMatchingDownload = remember(state.vodDownloads, state.activeProfile.id, channel.sourceId, channel.channelId, program.startEpochSec) {
        state.vodDownloads.any {
            it.profileId == state.activeProfile.id &&
                it.sourceId == channel.sourceId &&
                it.itemKind == com.dialbird.app.vod.VodDownloadManager.CATCHUP &&
                it.itemId.startsWith("${channel.channelId}:") &&
                it.itemId.endsWith(":${program.startEpochSec}")
        }
    }
    var canSaveArchive by remember(channel, program, state.activeProfile.id, archiveCandidate) { mutableStateOf(false) }
    LaunchedEffect(channel, program, state.activeProfile.id, archiveCandidate, state.isMutationRestricted, hasMatchingDownload) {
        canSaveArchive = archiveCandidate && viewModel.canSaveCatchup(channel, program)
    }
    val syntheticCatchupEligible = allowCatchup &&
        !canDirectArchive &&
        program.endEpochSec <= nowSec &&
        isProgramSyntheticCatchupEligible(channel, program, nowSec, state.catchupCapableSourceIds)
    ProgramDetailHost(
        channel = channel,
        program = program,
        state = state,
        viewModel = viewModel,
        nowSec = nowSec,
        activeTimeZone = activeTimeZone,
        allowCatchup = allowCatchup,
        requestNotifyPermission = requestNotifyPermission,
        onRecord = onRecord,
        onWatchLive = {
            viewModel.openChannelInSinglePlayer(channel, guideProgramStartSec = if (state.tvGuideGridMode) program.startEpochSec else null)
        },
        onOpenChannelOptions = onOpenChannelOptions,
        onDismiss = onDismiss,
        showAsInspector = state.isTvDevice,
        isSyntheticCatchupEligible = syntheticCatchupEligible,
        canSaveCatchup = canSaveArchive,
    )
}

@Composable
private fun TvGuideSearchModalHost(
    state: MainUiState,
    viewModel: DialbirdStore,
    nowSecState: State<Long>,
    activeTimeZone: TimeZone,
    replaysLocked: Boolean,
    onCloseSearch: () -> Unit,
    onClearReturnFocus: () -> Unit,
    onClearModalRestore: () -> Unit,
    onResetWindowStep: () -> Unit,
    onOpenDetailFromSearch: (ChannelEntity, EpgProgramEntity) -> Unit,
) {
    val searchNowSec = nowSecState.value
    GuideProgramSearchDialog(
        catalog = state,
        guideStore = viewModel,
        onLibraryHit = { hit ->
            onCloseSearch()
            viewModel.clearGuideSearchQuery()
            val current = viewModel.uiState.value
            if (canOpenGuideLibraryHit(snapshot = state, current = current, hit = hit)) {
                hit.open(viewModel)
            }
        },
        initialQuery = state.guideSearchQuery,
        nowSec = searchNowSec,
        activeTimeZone = activeTimeZone,
        use24Hour = state.use24HourTime,
        channelPrefs = state.channelPrefs,
        epgByChannelId = state.epgByChannelId,
        onSearchChannels = { q -> viewModel.browseGuideChannels(q) },
        onSelectChannel = { ch ->
            onClearReturnFocus()
            onCloseSearch()
            viewModel.clearGuideSearchQuery()
            viewModel.openChannelInSinglePlayer(ch)
        },
        onJumpToGuideChannel = { ch ->
            onClearReturnFocus()
            onCloseSearch()
            viewModel.clearGuideSearchQuery()
            onResetWindowStep()
            viewModel.focusChannelInGuide(ch.channelId)
        },
        onSelectHit = { hit ->
            onCloseSearch()
            viewModel.clearGuideSearchQuery()
            val prog = hit.program
            val isLive = searchNowSec in prog.startEpochSec until prog.endEpochSec
            val allowCatchup = !replaysLocked
            val syntheticEligible = isProgramSyntheticCatchupEligible(
                channel = hit.channel,
                program = prog,
                nowSec = searchNowSec,
                catchupCapableSourceIds = state.catchupCapableSourceIds,
            )
            val replayEligibility = resolveGuideProgramReplayEligibility(
                channel = hit.channel,
                program = prog,
                nowSec = searchNowSec,
                allowCatchup = allowCatchup,
                isSyntheticCatchupEligible = syntheticEligible,
            )
            when {
                isLive -> {
                    onClearReturnFocus()
                    onClearModalRestore()
                    viewModel.openChannelInSinglePlayer(hit.channel, guideProgramStartSec = prog.startEpochSec.takeIf { state.tvGuideGridMode })
                }
                replayEligibility == GuideProgramReplayEligibility.DIRECT -> {
                    onClearReturnFocus()
                    onClearModalRestore()
                    viewModel.openCatchupProgram(hit.channel, prog)
                }
                replayEligibility == GuideProgramReplayEligibility.SYNTHETIC -> {
                    onClearReturnFocus()
                    onClearModalRestore()
                    viewModel.playSyntheticCatchup(hit.channel, prog)
                }
                else -> {
                    onOpenDetailFromSearch(hit.channel, prog)
                }
            }
        },
        onDismiss = {
            onClearReturnFocus()
            onCloseSearch()
            viewModel.clearGuideSearchQuery()
        },
    )
}
