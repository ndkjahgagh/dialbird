package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.LocalDesktopDirectorySearch
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.browse.BrowseChannelContextMenuHost
import com.dialbird.app.ui.browse.BrowseGroupsAndOrderDialog
import com.dialbird.app.ui.browse.rememberIsCompactKeyboardOpen
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.isDesktopRefreshShortcut
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.rememberChannelNumberInput
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    val haptic = LocalHapticFeedback.current
    val canChooseDensity = state.tvGuideGridMode && !isPhoneCompact
    var compactSelected by rememberSaveable(state.activeProfile.id) { mutableStateOf(false) }
    val compactGuide = canChooseDensity && compactSelected
    val isCompactKeyboardOpen = rememberIsCompactKeyboardOpen(isPhoneCompact)
    val previewSurfaceMode = if (state.tvGuideGridMode) {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.GUIDE_TIME_GRID
    } else {
        GuideAutoPreviewPolicy.PreviewSurfaceMode.CHANNEL_LIST
    }
    val previewVisible = GuideAutoPreviewPolicy.canShowInlinePreview(
        previewInGuideEnabled = state.previewInGuide && !compactGuide,
        surfaceMode = previewSurfaceMode,
        isPhoneCompact = isPhoneCompact,
        isCompactKeyboardOpen = isCompactKeyboardOpen,
        isCastActive = state.cast.isConnectingOrConnected,
    )
    // Also stop a late preview completion after the compact switch cancelled dwell.
    LaunchedEffect(previewVisible, if (compactGuide) state.guidePreviewChannelId else null) {
        if (!previewVisible) viewModel.stopGuidePreview()
    }
    LaunchedEffect(state.visibleChannels, state.guidePreviewChannelId) {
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
            Box(modifier = Modifier.widthIn(max = 640.dp)) {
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
            Box(modifier = Modifier.widthIn(max = 640.dp)) {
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
        favoriteChannelIds = state.favoriteChannelIds,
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

    LaunchedEffect(isProjectionReady, rowIndexById, state.guidePreviewChannelId) {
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
    val favFilterFocusRequester = remember { FocusRequester() }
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
    var showDateJump by remember { mutableStateOf(false) }
    val dateJumpFocus = remember { FocusRequester() }
    val windowStep = rememberSaveable { mutableIntStateOf(0) }
    val canQueryPreviewSlot = previewVisible && !state.singlePlayer.isSinglePlayerOpen && state.guidePreviewChannelId != null
    val playingPreviewChannelId = if (canQueryPreviewSlot) {
        remember(viewModel.playbackEngine) {
            viewModel.playbackEngine.slots
                .map { slots -> mapGuidePreviewSlotVisualState(slots[0]).renderedChannelId }
                .distinctUntilChanged()
        }.collectAsStateMultiplatform(initial = null).value
    } else null
    val currentlyPlayingChannelId = when {
        state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.activeChannelId.isNotBlank() -> state.singlePlayer.activeChannelId
        playingPreviewChannelId != null -> playingPreviewChannelId
        else -> null
    }
    val hasFullscreenLiveVideo = state.singlePlayer.isSinglePlayerOpen && state.singlePlayer.isLiveStream
    val hasAnyGuideModal = contextChannel != null || detailTarget != null || recordingTarget != null || showGuideSearch || showGroupsDialog || showDateJump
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
        enabled = state.isTvDevice && !(state.tvGuideGridMode && modalRestoreTarget != null),
    )

    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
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
        state.visibleChannels,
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

    val listItemIndex = remember(targetChannelId, rowIndexById) {
        targetChannelId?.let(rowIndexById::get) ?: -1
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
                    if (guideRefreshShortcutAvailable) {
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
        val isSpotlightVisible = state.tvGuideGridMode && !compactGuide && !isPhoneCompact
        val hasFocusableHealthBanner = state.guideHealth.shouldShowBanner &&
            state.guideHealth.status != GuideHealthStatus.IMPORTING_GUIDE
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
                GuideFocusBand.GRID -> runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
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
                    favFilterFocusRequester = favFilterFocusRequester,
                    onFocusBelowFilterBar = {
                        focusAdjacentGuideBand(verticalFocusBands, GuideFocusBand.FILTER_BAR, +1, focusGuideBand)
                    },
                    onJumpNow = {
                        if (showReplaysOnly) viewModel.setTvGuideReplaysOnly(false)
                        windowStep.intValue = 0
                    },
                    onOpenDateJump = { showDateJump = true },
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
                if (state.guideHealth.shouldShowBanner) {
                    Spacer(modifier = Modifier.height(8.dp))
                    GuideHealthBanner(
                        health = state.guideHealth,
                        isSyncing = state.isSyncing,
                        isTvDevice = state.isTvDevice,
                        activeTimeZone = activeTimeZone,
                        use24HourTime = state.use24HourTime,
                        primaryActionFocusRequester = if (hasFocusableHealthBanner) healthBannerFocusRequester else null,
                        onNavigateUp = {
                            focusAdjacentGuideBand(verticalFocusBands, GuideFocusBand.HEALTH_BANNER, -1, focusGuideBand)
                        },
                        onNavigateDown = {
                            focusAdjacentGuideBand(verticalFocusBands, GuideFocusBand.HEALTH_BANNER, +1, focusGuideBand)
                        },
                        onSyncAll = { viewModel.syncAllSources() },
                        onRetryGuide = { viewModel.syncEpgOnlyNow() },
                        onOpenSettings = { viewModel.selectSection(NavSection.SETTINGS) },
                    )
                }
                Spacer(modifier = Modifier.height(if (state.isTvDevice && canChooseDensity) 2.dp else 10.dp))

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
                        fallbackFocusRequester = favFilterFocusRequester,
                        filterBarFocusRequester = filterBarEntryFocusRequester,
                        healthBannerFocusRequester = if (hasFocusableHealthBanner) healthBannerFocusRequester else null,
                        spotlightActionFocusRequester = spotlightActionFocusRequester,
                        modalRestoreTarget = modalRestoreTarget,
                        modalRestoreSeq = modalRestoreSeq,
                        onModalRestoreConsumed = { modalRestoreTarget = null },
                        showTvOptionsHint = state.isTvDevice && !hasOpenedChannelOptions,
                        windowStep = windowStep,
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
                        favFilterFocusRequester = favFilterFocusRequester,
                        onToggleFavorite = toggleFavoriteChannel,
                        onOpenChannelContext = { ch ->
                            detailReturnFocus = null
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
            ) { recordingTarget = null }
        }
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

    if (showGroupsDialog) {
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
            onResetWindowStep = { windowStep.intValue = 0 },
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
        onSearchChannels = { q -> viewModel.searchGuideChannels(q) },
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
