package com.dialbird.app.ui.multiview

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.isBackOrEscapeKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isVolumeKey
import com.dialbird.app.ui.rememberAccessibilityRecommendedTimeoutMs
import com.dialbird.app.ui.rememberPlatformFoldingState
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.player.awaitKeepAliveOrDelay
import com.dialbird.app.ui.player.rememberVideoPalette
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.ProvideSharedShimmerPhase
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import com.dialbird.app.ui.guide.SnapshotKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private val MvToolbarShapeTv = RoundedCornerShape(12.dp)
private val MvToolbarGroupShape = RoundedCornerShape(10.dp)
private val MvHudBackdrop = CinemaGlassDarkPalette.overlayCard
private val MvHudDivider = CinemaGlassDarkPalette.overlayDivider
private val MvHudFadeLeft = Brush.horizontalGradient(listOf(MvHudBackdrop, Color.Transparent))
private val MvHudFadeRight = Brush.horizontalGradient(listOf(Color.Transparent, MvHudBackdrop))
private val MvNoticeBackdrop = CinemaGlassDarkPalette.warning.copy(alpha = 0.14f)
private val MvNoticeBorder = CinemaGlassDarkPalette.warning.copy(alpha = 0.33f)

@Composable
internal fun BoxScope.MultiViewHudScrollFades(
    canScrollBackward: Boolean,
    canScrollForward: Boolean,
    isRtl: Boolean,
) {
    Box(Modifier.matchParentSize()) {
        if (canScrollBackward) {
            Box(
                Modifier.align(Alignment.CenterStart).width(24.dp).fillMaxHeight()
                    .background(if (isRtl) MvHudFadeRight else MvHudFadeLeft),
            )
        }
        if (canScrollForward) {
            Box(
                Modifier.align(Alignment.CenterEnd).width(24.dp).fillMaxHeight()
                    .background(if (isRtl) MvHudFadeLeft else MvHudFadeRight),
            )
        }
    }
}

private class MultiViewBookkeepingState(
    var prevHasTiles: Boolean,
    var hadReminderBanner: Boolean,
) {
    var suppressHudOnNextTileFocus: Boolean = false
}

/**
 * UI-PB-P1-4: Ignore KeyUp, Back/Escape, Volume/Mute, and Left/Right tile navigation when HUD is hidden.
 */
internal fun shouldWakeMultiViewHud(ev: KeyEvent, showControlsHud: Boolean): Boolean {
    if (ev.type != KeyEventType.KeyDown) return false
    if (ev.isBackOrEscapeKey() || ev.isVolumeKey() || ev.key == Key.VolumeMute) return false
    if (!showControlsHud && (ev.isDpadLeftKey() || ev.isDpadRightKey())) return false
    return true
}

/**
 * UI-PB-P1-3: Never auto-swap an errored PiP inset to fullscreen when navigating to its Retry pill.
 */
internal fun shouldAutoSwapPipTileOnFocus(
    isPipSecondary: Boolean,
    tileIndex: Int,
    tileErrors: Map<Int, String>,
): Boolean = isPipSecondary && tileIndex !in tileErrors

/**
 * U01: Resolve the Multi-View focus target consistently across all focus-restoration effects so an
 * active zoomed tile never drifts after grid edits, swaps, clears, or replacements.
 */
internal fun resolveMultiViewFocusTargetIndex(
    tileCount: Int,
    focusedTileIndex: Int,
    zoomedTileIndex: Int?,
): Int {
    if (tileCount <= 0) return 0
    return zoomedTileIndex?.takeIf { it in 0 until tileCount }
        ?: focusedTileIndex.coerceIn(0, tileCount - 1)
}

/**
 * UI-PB-P1-4: Honor `focusedTileIndex` on `1+3` Swap when a secondary tile is focused.
 */
internal fun resolveMultiViewSwapTarget(
    preset: MultiViewLayoutPreset,
    primaryTileIndex: Int,
    focusedTileIndex: Int,
    renderedCount: Int,
): Int {
    if (renderedCount <= 1) return 0
    val safePrimary = primaryTileIndex.coerceIn(0, renderedCount - 1)
    if (preset == MultiViewLayoutPreset.FOCUS_1_PLUS_3 &&
        focusedTileIndex in 0 until renderedCount &&
        focusedTileIndex != safePrimary
    ) {
        return focusedTileIndex
    }
    return (safePrimary + 1) % renderedCount
}

/** Sports matching can finish after the network refresh flag has cleared. */
internal suspend fun awaitCompanionGame(availability: Flow<Boolean>, timeoutMs: Long = 2_500L): Boolean =
    withTimeoutOrNull(timeoutMs) { availability.first { it } } == true

@Composable
fun MultiViewScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
) {
    val fold = rememberPlatformFoldingState()?.takeIf { it.isSeparating }
    val budget = state.multiViewBudget
    val mv = state.multiView
    val videoPalette = rememberVideoPalette()
    val toolbarFill = videoPalette.overlayCard
    val toolbarBorder = videoPalette.overlayBorder
    var showChannelPicker by remember(state.activeProfile.id, state.effectiveParentRules) { mutableStateOf(false) }
    var showPresetsDialog by remember(state.activeProfile.id, state.effectiveParentRules) { mutableStateOf(false) }
    var swapTargetTileIndex by remember(state.activeProfile.id, state.effectiveParentRules) { mutableStateOf<Int?>(null) }
    var liveMatchTargetTileIndex by remember(state.activeProfile.id, state.effectiveParentRules) { mutableStateOf<Int?>(null) }
    var showControlsHud by remember { mutableStateOf(true) }
    var showTileNavigation by remember { mutableStateOf(false) }
    val hudKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
    fun bumpHudTimer() { hudKeepAlive.trySend(Unit) }
    val toolbarScroll = rememberScrollState()
    var toolbarHasFocus by remember { mutableStateOf(false) }
    val toolbarFocus = remember { FocusRequester() }
    var focusToolbar by remember { mutableStateOf(false) }
    val tileFocus = remember { List(4) { FocusRequester() } }
    val emptyChooseFocus = remember { FocusRequester() }
    var restoreTileFocus by remember { mutableStateOf(false) }
    val effectiveMaxTiles = remember(budget.maxConcurrentTiles, mv.layout) {
        mv.effectiveMaxTiles(budget)
    }
    val availablePresets = remember(budget) {
        viewModel.availableMultiViewLayoutPresets(budget)
    }
    // UI-PB-P2-1 / AND-PERF-4: Defer O(20k) live-match scan until HUD/tile-picker is open or empty state is shown.
    val needLiveMatches = showControlsHud || liveMatchTargetTileIndex != null || mv.tileChannels.isEmpty()
    val sportsEnabled = state.enabledModules.effectiveSports && !state.effectiveParentRules.restricted
    val matchInput = remember(
        needLiveMatches, SnapshotKey(state.games), SnapshotKey(state.myTeams), state.enabledModules,
        SnapshotKey(state.allEnabledChannels), SnapshotKey(state.unhealthyChannelIds),
        state.effectiveParentRules, state.activeProfile, SnapshotKey(state.sources),
        SnapshotKey(state.channelPrefs), mv.tileChannels,
    ) { Any() }
    var availableMatches by remember(matchInput) { mutableStateOf(emptyList<GameEventItem>()) }
    LaunchedEffect(matchInput, viewModel) {
        if (needLiveMatches && sportsEnabled) {
            availableMatches = withContext(Dispatchers.Default) { viewModel.liveMatchOptionsForTilePicker() }
        }
    }
    val canAddGame = mv.tileChannels.size < effectiveMaxTiles && availableMatches.isNotEmpty()
    LaunchedEffect(viewModel, state.activeProfile.id, sportsEnabled) {
        if (sportsEnabled) viewModel.refreshSportsData(force = false)
    }
    val latestCanAddGame by androidx.compose.runtime.rememberUpdatedState(canAddGame)
    val offerAllowed = state.isHostForeground && state.activeSection == NavSection.MULTI_VIEW &&
        !state.isProfileSelectionRequired && !state.cast.isConnectingOrConnected &&
        !state.singlePlayer.isSinglePlayerOpen && effectiveMaxTiles > 1 &&
        showControlsHud && !showChannelPicker && !showPresetsDialog &&
        liveMatchTargetTileIndex == null && swapTargetTileIndex == null && mv.zoomedTileIndex == null
    LaunchedEffect(mv.tileChannels.singleOrNull()?.channelId, state.activeProfile.id, offerAllowed, sportsEnabled) {
        if (mv.tileChannels.size != 1 || !offerAllowed || !viewModel.multiView.consumeLiveCompanionOffer()) {
            return@LaunchedEffect
        }
        // Explicit navigation or a modal cancels this one-shot wait. The manual picker remains accessible.
        if (sportsEnabled && awaitCompanionGame(snapshotFlow { latestCanAddGame })) {
            liveMatchTargetTileIndex = 1
        } else {
            showChannelPicker = true
        }
    }
    val mvFlags = remember {
        MultiViewBookkeepingState(
            prevHasTiles = mv.tileChannels.isNotEmpty(),
            hadReminderBanner = state.activeReminderBanner != null,
        )
    }
    LaunchedEffect(mv.tileChannels.isNotEmpty(), state.isTvDevice) {
        val hasTiles = mv.tileChannels.isNotEmpty()
        val transitioned = hasTiles != mvFlags.prevHasTiles
        // UI-PB-P1-4: Update bookkeeping synchronously BEFORE suspending so rapid cancellation never desyncs state.
        mvFlags.prevHasTiles = hasTiles
        if (state.isTvDevice && transitioned) {
            delay(40L)
            if (hasTiles && liveMatchTargetTileIndex == null && !showChannelPicker) {
                val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
                if (renderedCount > 0) {
                    val focusTargetIndex = resolveMultiViewFocusTargetIndex(
                        tileCount = renderedCount,
                        focusedTileIndex = mv.focusedTileIndex,
                        zoomedTileIndex = mv.zoomedTileIndex,
                    )
                    runCatching { tileFocus[focusTargetIndex].requestFocus() }
                }
            } else if (!hasTiles) {
                runCatching { emptyChooseFocus.requestFocus() }
            }
        }
    }
    val activeFocusTargetIndex = resolveMultiViewFocusTargetIndex(
        tileCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size),
        focusedTileIndex = mv.focusedTileIndex,
        zoomedTileIndex = mv.zoomedTileIndex,
    )
    val focusedTileHasError = mv.tileErrors[activeFocusTargetIndex] != null
    suspend fun requestFocusedTileWhenReady(shouldAbort: () -> Boolean = { false }): Boolean {
        val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
        if (renderedCount <= 0) return false
        val focusTargetIndex = resolveMultiViewFocusTargetIndex(
            tileCount = renderedCount,
            focusedTileIndex = mv.focusedTileIndex,
            zoomedTileIndex = mv.zoomedTileIndex,
        )
        val target = tileFocus[focusTargetIndex]
        repeat(5) {
            withFrameNanos { }
            if (shouldAbort()) return false
            if (target.requestFocusSafely()) return true
        }
        return false
    }
    LaunchedEffect(mv.focusedTileIndex, mv.zoomedTileIndex, focusedTileHasError, state.isTvDevice) {
        if (state.isTvDevice && mv.tileChannels.isNotEmpty() && !toolbarHasFocus &&
            !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null && liveMatchTargetTileIndex == null
        ) {
            requestFocusedTileWhenReady {
                toolbarHasFocus || showChannelPicker || showPresetsDialog ||
                    swapTargetTileIndex != null || liveMatchTargetTileIndex != null
            }
        }
    }
    LaunchedEffect(state.activeReminderBanner != null, state.isTvDevice) {
        val hasBanner = state.activeReminderBanner != null
        val bannerDismissed = mvFlags.hadReminderBanner && !hasBanner
        // UI-PB-P1-4: Update bookkeeping synchronously BEFORE suspending.
        mvFlags.hadReminderBanner = hasBanner
        if (bannerDismissed && state.isTvDevice && mv.tileChannels.isNotEmpty() &&
            !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null && liveMatchTargetTileIndex == null
        ) {
            val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
            if (renderedCount > 0) {
                val focusTargetIndex = resolveMultiViewFocusTargetIndex(
                    tileCount = renderedCount,
                    focusedTileIndex = mv.focusedTileIndex,
                    zoomedTileIndex = mv.zoomedTileIndex,
                )
                withFrameNanos { }
                runCatching { tileFocus[focusTargetIndex].requestFocus() }
            }
        }
    }
    LaunchedEffect(restoreTileFocus, showChannelPicker, showPresetsDialog, swapTargetTileIndex, liveMatchTargetTileIndex, mv.tileChannels, mv.layout, mv.zoomedTileIndex) {
        if (restoreTileFocus && !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null && liveMatchTargetTileIndex == null) {
            restoreTileFocus = false
            val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
            if (renderedCount > 0 && state.isTvDevice) {
                val focusTargetIndex = resolveMultiViewFocusTargetIndex(
                    tileCount = renderedCount,
                    focusedTileIndex = mv.focusedTileIndex,
                    zoomedTileIndex = mv.zoomedTileIndex,
                )
                withFrameNanos { }
                val focused = runCatching { tileFocus[focusTargetIndex].requestFocus() }.isSuccess
                if (focused) {
                    withFrameNanos { }
                }
            }
            mvFlags.suppressHudOnNextTileFocus = false
        }
    }

    // M01: Use the player's accessibility-adjusted timeout and suspend auto-hide while ANY toolbar
    // control (including pinned Stop) has focus.
    val hudTimeoutMs = rememberAccessibilityRecommendedTimeoutMs(5_000)
    LaunchedEffect(
        showControlsHud,
        showTileNavigation,
        toolbarHasFocus,
        toolbarScroll.isScrollInProgress,
        mv.tileChannels.size,
        showChannelPicker,
        showPresetsDialog,
        swapTargetTileIndex,
        liveMatchTargetTileIndex,
        hudTimeoutMs,
    ) {
        if ((showControlsHud || showTileNavigation) && !toolbarHasFocus && !toolbarScroll.isScrollInProgress &&
            mv.tileChannels.isNotEmpty() && !showChannelPicker && !showPresetsDialog &&
            swapTargetTileIndex == null && liveMatchTargetTileIndex == null
        ) {
            while (hudKeepAlive.tryReceive().isSuccess) { }
            while (true) {
                val signal = awaitKeepAliveOrDelay(hudTimeoutMs, hudKeepAlive)
                if (signal == null) {
                    showControlsHud = false
                    showTileNavigation = false
                    break
                }
            }
        }
    }

    // UI-P0-09: Pressing Back dismisses toolbar HUD or clears zoomed tile zero-rebuffer instead of exiting Multi-View.
    val noMvModalOpen = !showChannelPicker && !showPresetsDialog &&
        swapTargetTileIndex == null && liveMatchTargetTileIndex == null
    PlatformBackHandler(
        enabled = mv.tileChannels.isNotEmpty() && noMvModalOpen &&
            (showControlsHud || mv.zoomedTileIndex != null),
    ) {
        when {
            showControlsHud && toolbarHasFocus -> {
                mvFlags.suppressHudOnNextTileFocus = true
                // Keep Escape routed to this screen when the focused desktop toolbar disappears.
                if (!state.isTvDevice && PlatformSystemInfo.sdkInt == 0) {
                    val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
                    val visibleTile = resolveMultiViewFocusTargetIndex(renderedCount, mv.focusedTileIndex, mv.zoomedTileIndex)
                    tileFocus.getOrNull(visibleTile)?.requestFocusSafely()
                }
                showControlsHud = false
                restoreTileFocus = true
            }
            mv.zoomedTileIndex != null -> {
                viewModel.clearTileZoomZeroRebuffer()
                mvFlags.suppressHudOnNextTileFocus = true
                showControlsHud = false
                restoreTileFocus = true
            }
            else -> {
                mvFlags.suppressHudOnNextTileFocus = true
                showControlsHud = false
                restoreTileFocus = true
            }
        }
    }

    if (!state.hasLoadedCatalog && !budget.isMultiViewSupported) {
        ProvideSharedShimmerPhase {
            Column(
                modifier = Modifier.fillMaxSize().padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                DialbirdShimmerBox(modifier = Modifier.fillMaxWidth().height(48.dp), cornerRadius = CinemaTokens.RadiusControl)
                DialbirdShimmerBox(modifier = Modifier.fillMaxWidth().weight(1f), cornerRadius = CinemaTokens.RadiusCard)
            }
        }
        return
    }
    if (!budget.isMultiViewSupported) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 620.dp)) {
                DialbirdInfoCard(
                    title = stringResource(Res.string.multiview_needs_two_title),
                    body = stringResource(
                        if (budget.deviceDecoderCap < 2) Res.string.multiview_decoder_limit_body
                        else Res.string.multiview_connections_limit_body,
                    ),
                    actionLabel = stringResource(Res.string.common_browse_tv_guide),
                    onAction = { viewModel.selectSection(NavSection.TV_GUIDE) },
                    secondaryActionLabel = stringResource(Res.string.common_open_settings),
                    onSecondaryAction = { viewModel.selectSection(NavSection.SETTINGS) },
                )
            }
        }
        return
    }

    // UI-PB-P2-1: Offload preset JSON parsing and O(20k) allowed-channel scan to Dispatchers.Default.
    // Keyed so a session that becomes restricted never shows the previous unfiltered list.
    val visiblePresets by key(state.isMutationRestricted) {
        produceState(
            initialValue = emptyList<MultiViewPresetEntity>(),
            state.multiViewPresets,
            state.activeProfile,
            state.effectiveParentRules,
            state.allEnabledChannels,
            state.sources,
            state.channelPrefs,
        ) {
            value = withContext(Dispatchers.Default) {
                filterVisibleMultiViewPresets(
                    presets = state.multiViewPresets,
                    isRestricted = state.isMutationRestricted,
                    activeProfile = state.activeProfile,
                    effectiveParentRules = state.effectiveParentRules,
                    allEnabledChannels = state.allEnabledChannels,
                    sources = state.sources,
                    channelPrefs = state.channelPrefs,
                )
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(
                when {
                    mv.tileChannels.isEmpty() -> Modifier.background(DialbirdCardSurface)
                    !state.isTvDevice -> Modifier.background(Color.Black)
                    else -> Modifier
                },
            )
            .pointerInput(hudKeepAlive, noMvModalOpen) {
                if (!noMvModalOpen) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        // Desktop relayout after Escape can emit a stationary pointer move.
                        val moved = event.type == PointerEventType.Move &&
                            event.changes.any { it.position != it.previousPosition }
                        if (moved || event.type == PointerEventType.Scroll) {
                            showControlsHud = true
                            bumpHudTimer()
                        }
                    }
                }
            }
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown && !showControlsHud && (ev.isDpadLeftKey() || ev.isDpadRightKey())) {
                    // Reveal tile focus without opening the toolbar on horizontal navigation.
                    showTileNavigation = true
                    bumpHudTimer()
                }
                if (shouldWakeMultiViewHud(ev, showControlsHud)) {
                    mvFlags.suppressHudOnNextTileFocus = false
                    showControlsHud = true
                    bumpHudTimer()
                }
                false
            },
    ) {
        if (mv.tileChannels.isEmpty()) {
            // UI-P1-18: Place empty-state toolbar and info card in one vertical layout so they never collide in short landscape.
            BoxWithConstraints(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (availablePresets.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(DialbirdObsidian.copy(alpha = 0.72f))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .selectableGroup()
                                .clip(MvToolbarGroupShape)
                                .background(DialbirdCardSurface)
                                .border(1.dp, DialbirdCardDivider, MvToolbarGroupShape)
                                .padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            availablePresets.forEach { preset ->
                                DialbirdActionPill(
                                    label = friendlyMultiViewPresetLabel(preset),
                                    selected = mv.layoutPreset == preset,
                                    selectable = true,
                                    maxLines = 1,
                                    onClick = { viewModel.setMultiViewLayoutPreset(preset) },
                                )
                            }
                        }
                    }
                }
                // Let the card measure at its natural height inside the scroll
                // container. Only the space around it may collapse on short screens.
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier.widthIn(max = 440.dp).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val maxTiles = effectiveMaxTiles
                        DialbirdInfoCard(
                            title = stringResource(Res.string.multiview_watch_together_title),
                            body = pluralStringResource(Res.plurals.multiview_choose_up_to_channels, maxTiles, maxTiles),
                            actionLabel = stringResource(Res.string.multiview_choose_channels),
                            onAction = { showChannelPicker = true },
                            secondaryActionLabel = stringResource(Res.string.multiview_autofill_sports),
                            onSecondaryAction = viewModel::autoFillMultiView,
                            actionFocusRequester = emptyChooseFocus,
                        )
                        if (availableMatches.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.multiview_add_live_game),
                                accentTint = DialbirdLiveGreen,
                                onClick = { liveMatchTargetTileIndex = 0 },
                            )
                        }
                        if (visiblePresets.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.multiview_load_saved_preset, visiblePresets.size),
                                accentTint = DialbirdGold,
                                onClick = { showPresetsDialog = true },
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
            }
            }
        } else {
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            CompositionLocalProvider(
                LocalDialbirdColors provides videoPalette,
                LocalVideoOverlaySurface provides true,
            ) {
                var tileContainerOrigin by remember { mutableStateOf(IntOffset.Zero) }
                val containerPositionedMod = if (fold != null) {
                    Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { coordinates ->
                            val point = coordinates.positionInWindow()
                            val next = IntOffset(point.x.roundToInt(), point.y.roundToInt())
                            if (next != tileContainerOrigin) tileContainerOrigin = next
                        }
                } else {
                    Modifier.fillMaxSize()
                }
                BoxWithConstraints(containerPositionedMod) {
                    val tvSafeX = if (state.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
                    val tvSafeY = if (state.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
                    val density = LocalDensity.current
                    val capacity = minOf(effectiveMaxTiles, tileFocus.size)
                    val tileCount = minOf(mv.tileChannels.size, capacity)
                    val primaryIdx = mv.primaryTileIndex.coerceIn(0, (tileCount - 1).coerceAtLeast(0))
                    val pipPair = mv.layoutPreset == MultiViewLayoutPreset.PIP && tileCount == 2
                    val containerWidthPx = constraints.maxWidth
                    val containerHeightPx = constraints.maxHeight
                    val gapPx = with(density) { 4.dp.roundToPx() }
                    // UI-PB-P2-3: Pass consistent foldable hinge into BOTH predictedRegions and AdaptiveTileLayout.
                    val containerHinge = fold?.relativeHingeRect(tileContainerOrigin)
                    val verticalHinge = fold?.isVerticalOrientation == true
                    val predictedRegions = remember(
                        mv.layout,
                        containerWidthPx,
                        containerHeightPx,
                        tileCount,
                        gapPx,
                        containerHinge,
                        verticalHinge,
                        state.isTvDevice,
                        primaryIdx,
                        mv.zoomedTileIndex,
                    ) {
                        computeMultiViewTileRegions(
                            layout = mv.layout,
                            width = containerWidthPx,
                            height = containerHeightPx,
                            count = tileCount,
                            gap = gapPx,
                            hinge = containerHinge,
                            verticalHinge = verticalHinge,
                            tvSafeArea = state.isTvDevice,
                            primaryTileIndex = primaryIdx,
                            zoomedTileIndex = mv.zoomedTileIndex,
                        )
                    }
                    AdaptiveTileLayout(
                        layoutKey = mv.layout,
                        modifier = Modifier.fillMaxSize(),
                        separating = fold,
                        tvSafeArea = state.isTvDevice,
                        containerOrigin = if (fold != null) tileContainerOrigin else null,
                        primaryTileIndex = primaryIdx,
                        zoomedTileIndex = mv.zoomedTileIndex,
                    ) {
                        mv.tileChannels.take(capacity).forEachIndexed { i, channel ->
                            val tileRect = predictedRegions.getOrNull(i)
                            val isTopRow = tileRect?.let { it.top <= 2 } ?: (i == 0)
                            val touchesLeft = state.isTvDevice && tileRect != null && tileRect.left <= 2
                            val touchesRight = state.isTvDevice && tileRect != null && tileRect.right >= containerWidthPx - 2
                            val touchesBottom = state.isTvDevice && tileRect != null && tileRect.bottom >= containerHeightPx - 2
                            val leftInset = if (touchesLeft) tvSafeX else 0.dp
                            // The PiP video sits at physical bottom-right even in RTL.
                            // Reserve its strip so the main title and audio badge stay visible.
                            val rightInset = if (pipPair && i == primaryIdx && mv.zoomedTileIndex == null && tileRect != null) {
                                val pip = predictedRegions[1 - primaryIdx]
                                with(density) { (tileRect.right - pip.left).coerceAtLeast(0).toDp() }
                            } else if (touchesRight) tvSafeX else 0.dp
                            val overlayStartInset = if (isRtl) rightInset else leftInset
                            val overlayEndInset = if (isRtl) leftInset else rightInset
                            val overlayBottomInset = if (touchesBottom) tvSafeY else 0.dp
                            val isPipSecondary = pipPair && mv.zoomedTileIndex == null && i != primaryIdx
                            val isZoomedOutHidden = mv.zoomedTileIndex != null && mv.zoomedTileIndex != i
                            MultiViewGridTile(
                                playbackEngine = viewModel.playbackEngine,
                                tileIndex = i,
                                channel = channel,
                                displayTitle = viewModel.resolveDisplayChannelTitle(channel, state),
                                isFocusedTile = mv.focusedTileIndex == i,
                                isAudioPlaying = mv.audioPlayingTileIndex == i && i !in mv.tileErrors,
                                pipPair = pipPair,
                                isPipSecondary = isPipSecondary,
                                isZoomedOutHidden = isZoomedOutHidden,
                                errorMessage = mv.tileErrors[i],
                                overlayStartInset = overlayStartInset,
                                overlayEndInset = overlayEndInset,
                                overlayBottomInset = overlayBottomInset,
                                compactBadge = tileRect != null && with(density) {
                                    tileRect.width.toDp() - leftInset - rightInset < 220.dp * fontScale
                                },
                                tileChromeVisible = showControlsHud || showTileNavigation,
                                showHudInlineFullscreen = !showControlsHud && !isPipSecondary,
                                tileFocusRequester = tileFocus[i],
                                onFocusTile = {
                                    if (mvFlags.suppressHudOnNextTileFocus) {
                                        mvFlags.suppressHudOnNextTileFocus = false
                                    } else if (!state.isTvDevice || showControlsHud) {
                                        showControlsHud = true
                                        bumpHudTimer()
                                    }
                                    if (shouldAutoSwapPipTileOnFocus(isPipSecondary, i, mv.tileErrors)) {
                                        viewModel.swapFocusBetweenTilesZeroRebuffer(i)
                                    } else {
                                        viewModel.focusMultiViewTile(i)
                                    }
                                },
                                onPromoteFullscreen = { viewModel.promoteMultiViewTileToFullscreen(i) },
                                onRetry = { viewModel.retryMultiViewTile(i) },
                                onSwap = { swapTargetTileIndex = i },
                                modifier = Modifier.fillMaxSize()
                                    .let { mod -> if (isPipSecondary) mod.zIndex(2f) else if (mv.zoomedTileIndex == i) mod.zIndex(3f) else mod }
                                    .pipPeerNavigation(
                                        peer = if (pipPair && mv.zoomedTileIndex == null) tileFocus[1 - i] else null,
                                        hasErrorActions = i in mv.tileErrors,
                                    )
                                    .onKeyEvent { event ->
                                        if (isTopRow && event.type == KeyEventType.KeyDown && event.isDpadUpKey()) {
                                            mvFlags.suppressHudOnNextTileFocus = false
                                            showControlsHud = true
                                            focusToolbar = true
                                            true
                                        } else false
                                    },
                            )
                        }
                    }
                }
            }
        }

        // A remote user can leave the toolbar open while choosing an action (only overlay when tiles are active).
        if (showControlsHud && mv.tileChannels.isNotEmpty()) {
            LaunchedEffect(focusToolbar, showControlsHud) {
                if (focusToolbar && showControlsHud) {
                    try {
                        withFrameNanos { }
                        runCatching { toolbarFocus.requestFocus() }
                    } finally {
                        // UI-PB-P1-4: Always reset focusToolbar even if effect cancels mid-frame.
                        focusToolbar = false
                    }
                }
            }
            CompositionLocalProvider(
                LocalDialbirdColors provides videoPalette,
                LocalVideoOverlaySurface provides true,
            ) {
                val hudContent: @Composable () -> Unit = {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        val hudPadX = if (state.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
                        val hudPadTop = if (state.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
                        val hudShape = if (state.isTvDevice) MvToolbarShapeTv else RectangleShape
                        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                        val firstControlIsPreset = availablePresets.size > 1
                        val compactHud = maxWidth < 600.dp * LocalDensity.current.fontScale
                        val stopLimit = if (compactHud) maxWidth * 0.42f else maxWidth
                        val countLabel = pluralStringResource(
                            Res.plurals.multiview_tiles_of_max, effectiveMaxTiles, mv.tileChannels.size, effectiveMaxTiles,
                        )
                        val compactDesktop = PlatformSystemInfo.sdkInt == 0 && !state.isTvDevice && maxWidth < 960.dp
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = hudPadX, end = hudPadX, top = hudPadTop)
                                .clip(hudShape)
                                .background(toolbarFill)
                                .then(
                                    if (state.isTvDevice) Modifier.border(1.dp, toolbarBorder, MvToolbarShapeTv)
                                    else Modifier.drawWithCache {
                                        val sw = 1.dp.toPx()
                                        val y = size.height - sw / 2f
                                        onDrawWithContent {
                                            drawContent()
                                            drawLine(
                                                color = toolbarBorder,
                                                start = Offset(0f, y),
                                                end = Offset(size.width, y),
                                                strokeWidth = sw,
                                            )
                                        }
                                    },
                                )
                                .pointerInput(hudKeepAlive) {
                                    awaitPointerEventScope {
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            if (event.type == PointerEventType.Press || event.type == PointerEventType.Move) {
                                                bumpHudTimer()
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            // M01: Track focus and Down-key return across the ENTIRE toolbar row,
                            // including the sibling pinned Stop button.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { toolbarHasFocus = it.hasFocus }
                                    .onPreviewKeyEvent { event ->
                                        if (event.type == KeyEventType.KeyDown && event.isDpadDownKey()) {
                                            val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
                                            if (renderedCount > 0) {
                                                val focusTargetIndex = resolveMultiViewFocusTargetIndex(
                                                    tileCount = renderedCount,
                                                    focusedTileIndex = mv.focusedTileIndex,
                                                    zoomedTileIndex = mv.zoomedTileIndex,
                                                )
                                                runCatching { tileFocus[focusTargetIndex].requestFocus() }
                                                true
                                            } else false
                                        } else false
                                    }
                                    .focusGroup(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                            Box(modifier = Modifier.weight(1f)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(toolbarScroll),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (canAddGame) {
                                        DialbirdActionPill(
                                            label = stringResource(Res.string.multiview_add_live_game),
                                            focusRequester = toolbarFocus,
                                            accentTint = DialbirdLiveGreen,
                                            maxLines = 1,
                                            onClick = {
                                                bumpHudTimer()
                                                liveMatchTargetTileIndex = mv.tileChannels.size
                                            },
                                        )
                                    }
                                    if (firstControlIsPreset) {
                                        Row(
                                            modifier = Modifier
                                                .selectableGroup()
                                                .clip(MvToolbarGroupShape)
                                                .background(videoPalette.canvas)
                                                .border(1.dp, videoPalette.cardDivider, MvToolbarGroupShape)
                                                .padding(4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            availablePresets.forEachIndexed { idx, preset ->
                                                val fullLabel = friendlyMultiViewPresetLabel(preset)
                                                val shortPip = compactDesktop && preset == MultiViewLayoutPreset.PIP
                                                DialbirdActionPill(
                                                    label = if (shortPip) stringResource(Res.string.player_pip) else fullLabel,
                                                    contentDescription = if (shortPip) fullLabel else null,
                                                    selected = mv.layoutPreset == preset,
                                                    selectable = true,
                                                    focusRequester = if (!canAddGame && idx == 0) toolbarFocus else null,
                                                    maxLines = 1,
                                                    onClick = {
                                                        bumpHudTimer()
                                                        viewModel.setMultiViewLayoutPreset(preset)
                                                    },
                                                )
                                            }
                                        }
                                        Box(
                                            modifier = Modifier
                                                .width(1.dp)
                                                .height(26.dp)
                                                .background(MvHudDivider),
                                        )
                                    }
                                    DialbirdActionPill(
                                        label = stringResource(Res.string.multiview_fullscreen),
                                        accentTint = DialbirdLiveGreen,
                                        focusRequester = if (!canAddGame && !firstControlIsPreset) toolbarFocus else null,
                                        maxLines = 1,
                                        onClick = { viewModel.promoteMultiViewTileToFullscreen(mv.focusedTileIndex) },
                                    )
                                    if (mv.tileChannels.size > 1) {
                                        DialbirdActionPill(
                                            label = stringResource(Res.string.multiview_zoom_tile),
                                            selected = mv.zoomedTileIndex == mv.focusedTileIndex,
                                            accentTint = DialbirdGold,
                                            maxLines = 1,
                                            onClick = {
                                                bumpHudTimer()
                                                viewModel.focusAndZoomTileZeroRebuffer(mv.focusedTileIndex, toggleZoom = true)
                                            },
                                        )
                                        if (mv.layoutPreset == MultiViewLayoutPreset.PIP || mv.layoutPreset == MultiViewLayoutPreset.FOCUS_1_PLUS_3) {
                                            DialbirdActionPill(
                                                label = stringResource(Res.string.multiview_swap),
                                                accentTint = DialbirdAccentText,
                                                maxLines = 1,
                                                onClick = {
                                                    bumpHudTimer()
                                                    val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles)
                                                    if (renderedCount > 1) {
                                                        val nextIdx = resolveMultiViewSwapTarget(
                                                            preset = mv.layoutPreset,
                                                            primaryTileIndex = mv.primaryTileIndex,
                                                            focusedTileIndex = mv.focusedTileIndex,
                                                            renderedCount = renderedCount,
                                                        )
                                                        viewModel.swapFocusBetweenTilesZeroRebuffer(nextIdx)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                    if (availableMatches.isNotEmpty()) {
                                        DialbirdActionPill(
                                            label = stringResource(Res.string.multiview_pick_live_match),
                                            accentTint = DialbirdLiveGreen,
                                            maxLines = 1,
                                            onClick = {
                                                bumpHudTimer()
                                                liveMatchTargetTileIndex = mv.focusedTileIndex
                                            },
                                        )
                                    }
                                    DialbirdActionPill(stringResource(Res.string.multiview_autofill_sports), maxLines = 1) {
                                        bumpHudTimer()
                                        viewModel.autoFillMultiView()
                                    }
                                    DialbirdActionPill(
                                        label = stringResource(Res.string.multiview_choose_channels),
                                        selected = showChannelPicker,
                                        accentTint = DialbirdGold,
                                        maxLines = 1,
                                        onClick = { showChannelPicker = !showChannelPicker },
                                    )
                                    DialbirdActionPill(stringResource(Res.string.multiview_replace_channel), maxLines = 1) {
                                        swapTargetTileIndex = mv.focusedTileIndex
                                    }
                                    if (!state.isMutationRestricted || visiblePresets.isNotEmpty()) {
                                        DialbirdActionPill(
                                            label = if (visiblePresets.isEmpty()) stringResource(Res.string.multiview_presets) else stringResource(Res.string.multiview_presets_count, visiblePresets.size),
                                            selected = showPresetsDialog,
                                            accentTint = DialbirdGold,
                                            maxLines = 1,
                                            onClick = {
                                                bumpHudTimer()
                                                showPresetsDialog = true
                                            },
                                        )
                                    }
                                    if (compactHud) DialbirdMetadataTag(text = countLabel, tint = DialbirdAccentText)
                                }
                                MultiViewHudScrollFades(
                                    canScrollBackward = toolbarScroll.canScrollBackward,
                                    canScrollForward = toolbarScroll.canScrollForward,
                                    isRtl = isRtl,
                                )
                            }
                            // Pin Stop, but leave the count in the scroll strip when width is scarce.
                            Row(
                                modifier = Modifier.widthIn(max = stopLimit),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val fullStop = stringResource(Res.string.multiview_stop)
                                DialbirdActionPill(
                                    label = if (compactHud) stringResource(Res.string.common_stop) else fullStop,
                                    contentDescription = fullStop.takeIf { compactHud },
                                    accentTint = DialbirdRose,
                                    maxLines = if (compactHud) 2 else 1,
                                    onClick = viewModel::releaseMultiViewPlayers,
                                )
                                if (!compactHud) DialbirdMetadataTag(text = countLabel, tint = DialbirdAccentText)
                            }
                            }
                            if (mv.statusNotice.isNotBlank()) {
                                Box(
                                    modifier = Modifier
                                        .clip(DialbirdShapeControl)
                                        .background(MvNoticeBackdrop)
                                        .border(1.dp, MvNoticeBorder, DialbirdShapeControl)
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = mv.statusNotice,
                                        color = CinemaGlassDarkPalette.overlayWarningText,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }
                if (fold != null) {
                    AdaptiveTileLayout("2-split", Modifier.fillMaxSize(), fold) {
                        hudContent()
                    }
                } else {
                    hudContent()
                }
            }
        }

        if (showPresetsDialog) {
            MultiViewPresetsDialog(
                presets = visiblePresets,
                canSaveCurrent = !state.isMutationRestricted && mv.tileChannels.isNotEmpty(),
                canDeletePresets = !state.isMutationRestricted,
                currentLayoutLabel = friendlyMultiViewLayoutLabel(mv.layout),
                currentChannelCount = mv.tileChannels.size,
                onSaveCurrent = { name -> viewModel.saveCurrentMultiViewPreset(name) },
                onLoadPreset = { preset ->
                    restoreTileFocus = true
                    showPresetsDialog = false
                    viewModel.loadMultiViewPreset(preset)
                },
                onDeletePreset = { id -> viewModel.deleteMultiViewPreset(id) },
                onDismiss = {
                    restoreTileFocus = true
                    showPresetsDialog = false
                },
            )
        }

        if (showChannelPicker || swapTargetTileIndex != null) {
            val swapIdx = swapTargetTileIndex
            MultiViewPickerOverlay(
                channels = state.visibleChannels,
                initialChannels = mv.tileChannels,
                maxSelectable = if (swapIdx != null) 1 else effectiveMaxTiles,
                swapTileIndex = swapIdx,
                onLaunch = { chosen ->
                    restoreTileFocus = true
                    showChannelPicker = false
                    swapTargetTileIndex = null
                    if (swapIdx != null && chosen.isNotEmpty()) {
                        viewModel.addOrSwapMultiViewTile(swapIdx, chosen.first())
                    } else {
                        viewModel.assignMultiViewChannels(chosen)
                    }
                },
                onDismiss = {
                    restoreTileFocus = true
                    showChannelPicker = false
                    swapTargetTileIndex = null
                },
            )
        }

        val liveMatchSlot = liveMatchTargetTileIndex
        if (liveMatchSlot != null) {
            LiveMatchPickerDialog(
                slotIndex = liveMatchSlot,
                games = availableMatches,
                onSelectGame = { game, feedIndex ->
                    viewModel.pickLiveMatchToTile(liveMatchSlot, game, feedIndex) {
                        restoreTileFocus = true
                        liveMatchTargetTileIndex = null
                    }
                },
                onDismiss = {
                    viewModel.cancelTilePick(liveMatchSlot)
                    restoreTileFocus = true
                    liveMatchTargetTileIndex = null
                },
            )
        }
    }
}
