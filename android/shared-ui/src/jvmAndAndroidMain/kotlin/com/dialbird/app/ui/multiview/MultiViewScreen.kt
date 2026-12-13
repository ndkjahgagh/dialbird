package com.dialbird.app.ui.multiview

import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.data.config.ParentalGate
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.zIndex
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.sports.GameEventItem
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.graphicsLayer
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdSpeakerGlyph
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.PlatformFoldingState
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isBackOrEscapeKey
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.rememberPlatformFoldingState
import com.dialbird.app.ui.theme.BroadcastOledDarkPalette
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val MvTileShapeTv = RectangleShape
private val MvTileShapeHandheld = RoundedCornerShape(6.dp)
private val MvToolbarShapeTv = RoundedCornerShape(12.dp)
private val MvToolbarGroupShape = RoundedCornerShape(10.dp)
private val MvAudioPillShape = RoundedCornerShape(5.dp)
private val MvIndexBadgeShape = RoundedCornerShape(4.dp)
private val MvErrorCardShape = RoundedCornerShape(10.dp)
private val MvTileBottomScrim = Brush.verticalGradient(
    listOf(Color.Transparent, Color(0x88080D0B), Color(0xF2070B09)),
)
private val MvHudBackdrop = Color(0xE80A0F0D)
private val MvHudBorder = Color(0x47A5B2AA)
private val MvHudDivider = Color(0x38A5B2AA)
private val MvHudFadeLeft = Brush.horizontalGradient(listOf(MvHudBackdrop, Color.Transparent))
private val MvHudFadeRight = Brush.horizontalGradient(listOf(Color.Transparent, MvHudBackdrop))
private val MvAudioBadgeFill = Color(0xCC181409)
private val MvNoticeBackdrop = Color(0x24E5A00D)
private val MvNoticeBorder = Color(0x55E5A00D)

private class MultiViewBookkeepingState(
    var prevHasTiles: Boolean,
    var hadReminderBanner: Boolean,
) {
    var suppressHudOnNextTileFocus: Boolean = false
}

@Composable
fun MultiViewScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
) {
    val fold = rememberPlatformFoldingState()?.takeIf { it.isSeparating }
    val budget = state.multiViewBudget
    val mv = state.multiView
    var showChannelPicker by remember { mutableStateOf(false) }
    var showPresetsDialog by remember { mutableStateOf(false) }
    var swapTargetTileIndex by remember { mutableStateOf<Int?>(null) }
    var liveMatchTargetTileIndex by remember { mutableStateOf<Int?>(null) }
    var showControlsHud by remember { mutableStateOf(true) }
    val hudKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
    fun bumpHudTimer() { hudKeepAlive.trySend(Unit) }
    var toolbarHasFocus by remember { mutableStateOf(false) }
    val toolbarFocus = remember { FocusRequester() }
    var focusToolbar by remember { mutableStateOf(false) }
    val tileFocus = remember { List(4) { FocusRequester() } }
    val playbackSlots by viewModel.playbackEngine.slots.collectAsStateMultiplatform()
    val emptyChooseFocus = remember { FocusRequester() }
    var restoreTileFocus by remember { mutableStateOf(false) }
    val effectiveMaxTiles = remember(budget.maxConcurrentTiles, mv.layout) {
        mv.effectiveMaxTiles(budget)
    }
    val availablePresets = remember(budget) {
        viewModel.availableMultiViewLayoutPresets(budget)
    }
    val liveMatches = remember(
        state.games,
        state.myTeams,
        state.enabledModules,
        state.allEnabledChannels,
        state.unhealthyChannelIds,
        state.effectiveParentRules,
        state.activeProfile,
        state.sources,
        state.channelPrefs,
    ) {
        viewModel.liveMatchOptionsForTilePicker()
    }
    val mvFlags = remember {
        MultiViewBookkeepingState(
            prevHasTiles = mv.tileChannels.isNotEmpty(),
            hadReminderBanner = state.activeReminderBanner != null,
        )
    }
    LaunchedEffect(mv.tileChannels.isNotEmpty(), state.isTvDevice) {
        val hasTiles = mv.tileChannels.isNotEmpty()
        if (state.isTvDevice && hasTiles != mvFlags.prevHasTiles) {
            kotlinx.coroutines.delay(40L)
            if (hasTiles) {
                val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
                if (renderedCount > 0) {
                    runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
                }
            } else {
                runCatching { emptyChooseFocus.requestFocus() }
            }
        }
        mvFlags.prevHasTiles = hasTiles
    }
    val focusedTileHasError = mv.tileErrors[mv.focusedTileIndex] != null
    LaunchedEffect(mv.focusedTileIndex, focusedTileHasError, state.isTvDevice) {
        if (state.isTvDevice && mv.tileChannels.isNotEmpty() && !toolbarHasFocus &&
            !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null && liveMatchTargetTileIndex == null
        ) {
            val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
            if (renderedCount > 0) {
                withFrameNanos { }
                runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
            }
        }
    }
    LaunchedEffect(state.activeReminderBanner != null, state.isTvDevice) {
        val hasBanner = state.activeReminderBanner != null
        if (mvFlags.hadReminderBanner && !hasBanner && state.isTvDevice && mv.tileChannels.isNotEmpty() &&
            !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null && liveMatchTargetTileIndex == null
        ) {
            val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
            if (renderedCount > 0) {
                withFrameNanos { }
                runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
            }
        }
        mvFlags.hadReminderBanner = hasBanner
    }
    LaunchedEffect(restoreTileFocus, showChannelPicker, showPresetsDialog, swapTargetTileIndex, liveMatchTargetTileIndex, mv.tileChannels, mv.layout) {
        if (restoreTileFocus && !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null && liveMatchTargetTileIndex == null) {
            restoreTileFocus = false
            val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
            if (renderedCount > 0 && state.isTvDevice) {
                withFrameNanos { }
                val focused = runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }.isSuccess
                if (focused) {
                    withFrameNanos { }
                }
            }
            mvFlags.suppressHudOnNextTileFocus = false
        }
    }

    LaunchedEffect(showControlsHud, toolbarHasFocus, mv.tileChannels.size, showChannelPicker, showPresetsDialog, swapTargetTileIndex, liveMatchTargetTileIndex) {
        if (showControlsHud && !toolbarHasFocus && mv.tileChannels.isNotEmpty() && !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null && liveMatchTargetTileIndex == null) {
            while (true) {
                val signal = withTimeoutOrNull(5_000L) { hudKeepAlive.receive() }
                if (signal == null) {
                    showControlsHud = false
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
        Column(
            modifier = Modifier.fillMaxSize().padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            com.dialbird.app.ui.theme.DialbirdShimmerBox(modifier = Modifier.fillMaxWidth().height(48.dp), cornerRadius = 10.dp)
            com.dialbird.app.ui.theme.DialbirdShimmerBox(modifier = Modifier.fillMaxWidth().weight(1f), cornerRadius = 12.dp)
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
                        else Res.string.multiview_connections_limit_body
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

    val presetChannels = remember(state.multiViewPresets) {
        state.multiViewPresets.associateWith { preset ->
            runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(preset.channelIdsJson) }.getOrDefault(emptyList())
        }
    }
    val visiblePresets = remember(presetChannels, state.activeProfile, state.effectiveParentRules, state.allEnabledChannels, state.sources, state.channelPrefs) {
        val sources = state.sources.associateBy { it.id }
        val allowedIds = state.allEnabledChannels.filter { ch ->
            val pref = state.channelPrefs[ch.channelId]
            pref?.hidden != true && ch.visibility != "hidden" &&
                ParentalGate.allowsChannel(ch, state.effectiveParentRules, pref?.customGroup) &&
                ProfileController.allowsChannel(ch, state.activeProfile, pref?.customGroup, sources[ch.sourceId]?.sourceType)
        }.mapTo(HashSet()) { it.channelId }
        presetChannels.filterValues { ids -> ids.isNotEmpty() && ids.all { it in allowedIds } }.keys.toList()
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
            .onPreviewKeyEvent { ev ->
                if (!ev.isBackOrEscapeKey()) {
                    mvFlags.suppressHudOnNextTileFocus = false
                    showControlsHud = true
                    bumpHudTimer()
                }
                false
            },
    ) {
        if (mv.tileChannels.isEmpty()) {
            // UI-P1-18: Place empty-state toolbar and info card in one vertical layout so they never collide in short landscape.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (availablePresets.size > 1 || visiblePresets.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(DialbirdObsidian.copy(alpha = 0.72f))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (availablePresets.size > 1) {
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
                        if (visiblePresets.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.multiview_presets_count, visiblePresets.size),
                                selected = showPresetsDialog,
                                accentTint = DialbirdGold,
                                maxLines = 1,
                                onClick = { showPresetsDialog = true },
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier.weight(1f, fill = true).fillMaxWidth(),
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
                        if (visiblePresets.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.multiview_load_saved_preset, visiblePresets.size),
                                accentTint = DialbirdGold,
                                onClick = { showPresetsDialog = true },
                            )
                        }
                    }
                }
            }
        } else {
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            CompositionLocalProvider(
                LocalDialbirdColors provides BroadcastOledDarkPalette,
                LocalVideoOverlaySurface provides true,
            ) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val tvSafeX = if (state.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
                    val tvSafeY = if (state.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
                    val density = LocalDensity.current
                    val capacity = minOf(effectiveMaxTiles, tileFocus.size)
                    val tileCount = minOf(mv.tileChannels.size, capacity)
                    val primaryIdx = mv.primaryTileIndex.coerceIn(0, (tileCount - 1).coerceAtLeast(0))
                    val pipPair = mv.layoutPreset == MultiViewLayoutPreset.PIP && tileCount == 2
                    val containerWidthPx = constraints.maxWidth
                    val containerHeightPx = constraints.maxHeight
                    val gapPx = with(density) { 4.dp.roundToPx() }
                    val predictedRegions = remember(
                        mv.layout,
                        containerWidthPx,
                        containerHeightPx,
                        tileCount,
                        gapPx,
                        primaryIdx,
                        mv.zoomedTileIndex,
                    ) {
                        computeMultiViewTileRegions(
                            layout = mv.layout,
                            width = containerWidthPx,
                            height = containerHeightPx,
                            count = tileCount,
                            gap = gapPx,
                            primaryTileIndex = primaryIdx,
                            zoomedTileIndex = mv.zoomedTileIndex,
                        )
                    }
                    AdaptiveTileLayout(
                        layoutKey = mv.layout,
                        modifier = Modifier.fillMaxSize(),
                        separating = fold,
                        primaryTileIndex = primaryIdx,
                        zoomedTileIndex = mv.zoomedTileIndex,
                    ) {
                        mv.tileChannels.take(capacity).forEachIndexed { i, channel ->
                            val tileRect = predictedRegions.getOrNull(i)
                            val isTopRow = tileRect?.let { it.top <= 2 } ?: (i == 0)
                            val touchesLeft = state.isTvDevice && tileRect != null && tileRect.left <= 2
                            val touchesRight = state.isTvDevice && tileRect != null && tileRect.right >= containerWidthPx - 2
                            val touchesBottom = state.isTvDevice && tileRect != null && tileRect.bottom >= containerHeightPx - 2
                            val slotState = playbackSlots[i]
                            val slotDar = slotState?.displayAspectRatio ?: (16f / 9f)
                            val overlayStartInset = if (isRtl) (if (touchesRight) tvSafeX else 0.dp) else (if (touchesLeft) tvSafeX else 0.dp)
                            val overlayEndInset = if (isRtl) (if (touchesLeft) tvSafeX else 0.dp) else (if (touchesRight) tvSafeX else 0.dp)
                            val overlayBottomInset = if (touchesBottom) tvSafeY else 0.dp
                            val isPipSecondary = pipPair && mv.zoomedTileIndex == null && i != primaryIdx
                            val isZoomedOutHidden = mv.zoomedTileIndex != null && mv.zoomedTileIndex != i
                            MultiViewGridTile(
                                tileIndex = i,
                                channel = channel,
                                isFocusedTile = mv.focusedTileIndex == i,
                                isAudioPlaying = mv.audioPlayingTileIndex == i && i !in mv.tileErrors,
                                pipPair = pipPair,
                                isZoomedTile = mv.zoomedTileIndex == i,
                                isZoomedOutHidden = isZoomedOutHidden,
                                errorMessage = mv.tileErrors[i],
                                showPicture = slotState != null && slotState.firstFrameRendered && slotState.status != SlotPlaybackStatus.ERROR && slotState.channelId == channel.channelId,
                                displayAspectRatio = slotDar,
                                overlayStartInset = overlayStartInset,
                                overlayEndInset = overlayEndInset,
                                overlayBottomInset = overlayBottomInset,
                                showHudInlineFullscreen = !showControlsHud,
                                tileFocusRequester = tileFocus[i],
                                onFocusTile = {
                                    if (mvFlags.suppressHudOnNextTileFocus) {
                                        mvFlags.suppressHudOnNextTileFocus = false
                                    } else {
                                        showControlsHud = true
                                        bumpHudTimer()
                                    }
                                    if (isPipSecondary) {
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
                    withFrameNanos { }
                    runCatching { toolbarFocus.requestFocus() }
                    focusToolbar = false
                }
            }
            CompositionLocalProvider(
                LocalDialbirdColors provides BroadcastOledDarkPalette,
                LocalVideoOverlaySurface provides true,
            ) {
                val hudContent: @Composable () -> Unit = {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        val hudPadX = if (state.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive = false).dp else 0.dp
                        val hudPadTop = if (state.isTvDevice) com.dialbird.app.ui.PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive = false).dp else 0.dp
                        val hudShape = if (state.isTvDevice) MvToolbarShapeTv else RectangleShape
                        val toolbarScroll = rememberScrollState()
                        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = hudPadX, end = hudPadX, top = hudPadTop)
                                .clip(hudShape)
                                .background(MvHudBackdrop)
                                .then(
                                    if (state.isTvDevice) Modifier.border(1.dp, MvHudBorder, MvToolbarShapeTv)
                                    else Modifier.drawWithCache {
                                        val sw = 1.dp.toPx()
                                        val y = size.height - sw / 2f
                                        onDrawWithContent {
                                            drawContent()
                                            drawLine(
                                                color = MvHudBorder,
                                                start = Offset(0f, y),
                                                end = Offset(size.width, y),
                                                strokeWidth = sw,
                                            )
                                        }
                                    },
                                )
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .onFocusChanged { toolbarHasFocus = it.hasFocus }
                                        .onPreviewKeyEvent { event ->
                                            if (event.type == KeyEventType.KeyDown && event.isDpadDownKey()) {
                                                val renderedCount = minOf(mv.tileChannels.size, effectiveMaxTiles, tileFocus.size)
                                                if (renderedCount > 0) {
                                                    runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
                                                    true
                                                } else false
                                            } else false
                                        }.focusGroup().horizontalScroll(toolbarScroll),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (availablePresets.size > 1) {
                                        Row(
                                            modifier = Modifier
                                                .selectableGroup()
                                                .clip(MvToolbarGroupShape)
                                                .background(Color(0x9E0E1512))
                                                .border(1.dp, Color(0x30A5B2AA), MvToolbarGroupShape)
                                                .padding(4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            availablePresets.forEach { preset ->
                                                DialbirdActionPill(
                                                    label = friendlyMultiViewPresetLabel(preset),
                                                    selected = mv.layoutPreset == preset,
                                                    selectable = true,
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
                                                        val nextIdx = (mv.primaryTileIndex + 1) % renderedCount
                                                        viewModel.swapFocusBetweenTilesZeroRebuffer(nextIdx)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                    if (liveMatches.isNotEmpty()) {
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
                                        focusRequester = toolbarFocus,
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
                                    DialbirdActionPill(stringResource(Res.string.multiview_stop), accentTint = DialbirdRose, maxLines = 1, onClick = viewModel::releaseMultiViewPlayers)
                                    val maxForLayout = effectiveMaxTiles
                                    DialbirdMetadataTag(
                                        text = pluralStringResource(Res.plurals.multiview_tiles_of_max, maxForLayout, mv.tileChannels.size, maxForLayout),
                                        tint = DialbirdAccentText,
                                    )
                                }
                                if (toolbarScroll.canScrollBackward) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.CenterStart)
                                            .width(24.dp)
                                            .height(48.dp)
                                            .background(if (isRtl) MvHudFadeRight else MvHudFadeLeft),
                                    )
                                }
                                if (toolbarScroll.canScrollForward) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.CenterEnd)
                                            .width(24.dp)
                                            .height(48.dp)
                                            .background(if (isRtl) MvHudFadeLeft else MvHudFadeRight),
                                    )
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
                                        color = Color(0xFFF6DCAD),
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
                games = liveMatches,
                onSelectGame = { game ->
                    restoreTileFocus = true
                    liveMatchTargetTileIndex = null
                    viewModel.assignLiveMatchToTile(liveMatchSlot, game)
                },
                onDismiss = {
                    restoreTileFocus = true
                    liveMatchTargetTileIndex = null
                },
            )
        }
    }
}

/** The inset sits inside the main tile, so spatial focus search cannot reliably reach it. */
internal fun Modifier.pipPeerNavigation(peer: FocusRequester?, hasErrorActions: Boolean): Modifier {
    if (peer == null) return this
    return onKeyEvent { event ->
        // Keep Up for the toolbar and horizontal keys for the Retry / Swap actions.
        val move = event.isDpadDownKey() || (!hasErrorActions && (event.isDpadLeftKey() || event.isDpadRightKey()))
        if (!move) return@onKeyEvent false
        val repeats = event.dialbirdRepeatCount // Desktop also tracks releases to re-arm the same key.
        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
        if (repeats == 0) peer.requestFocus()
        true
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MultiViewGridTile(
    tileIndex: Int,
    channel: ChannelEntity,
    isFocusedTile: Boolean,
    isAudioPlaying: Boolean,
    pipPair: Boolean = false,
    isZoomedTile: Boolean = false,
    isZoomedOutHidden: Boolean = false,
    errorMessage: String?,
    showPicture: Boolean,
    displayAspectRatio: Float = 16f / 9f,
    overlayStartInset: Dp = 0.dp,
    overlayEndInset: Dp = 0.dp,
    overlayBottomInset: Dp = 0.dp,
    showHudInlineFullscreen: Boolean = true,
    tileFocusRequester: FocusRequester,
    onFocusTile: () -> Unit,
    onPromoteFullscreen: () -> Unit,
    onRetry: () -> Unit,
    onSwap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isTv = LocalIsTvDevice.current
    val motionEnabled = LocalMotionEnabled.current
    var dpadFocused by remember { mutableStateOf(false) }
    var hasEverFocused by remember { mutableStateOf(false) }
    val shape = if (isTv) MvTileShapeTv else MvTileShapeHandheld
    val cornerDp = if (isTv) 0.dp else 6.dp
    // UI-P2-02: Consistent ClubhouseFocus ring on focused Multi-View tiles with inner black contrast separator.
    val borderColor = when {
        dpadFocused -> ClubhouseFocus
        isAudioPlaying -> DialbirdAccentText
        isFocusedTile -> Color(0x99FFFFFF)
        else -> DialbirdBorderSubtle
    }
    val borderWidthDp = when {
        dpadFocused -> 3.dp
        isAudioPlaying -> 2.5.dp
        isFocusedTile -> 1.5.dp
        else -> 1.dp
    }
    // Never scale SurfaceView containers on TV via graphicsLayer: SurfaceFlinger hole-punch layers
    // do not inherit Compose canvas scale transforms, causing border/video edge misalignment.
    // On handhelds with motion enabled, keep the graphicsLayer modifier structurally stable and only
    // lazily instantiate Animatable on first focus so keyboard/D-pad focus is never detached.
    val tileScaleAnim = remember(isTv, motionEnabled, hasEverFocused) {
        if (!isTv && motionEnabled && hasEverFocused) Animatable(1f) else null
    }
    if (tileScaleAnim != null) {
        LaunchedEffect(dpadFocused, tileScaleAnim) {
            val target = if (dpadFocused) 1.012f else 1f
            if (tileScaleAnim.value != target) {
                tileScaleAnim.animateTo(
                    targetValue = target,
                    animationSpec = tween(120, easing = FastOutSlowInEasing),
                )
            }
        }
    }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    val interactiveMod = if (errorMessage != null || isZoomedOutHidden) {
        Modifier
    } else {
        Modifier
            .focusRequester(tileFocusRequester)
            .onKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown &&
                    ev.dialbirdRepeatCount == 0 &&
                    isConfirmKey(ev.key)
                ) {
                    // Pressing OK on an already-focused tile promotes it to fullscreen (U-M2)
                    if (isFocusedTile) onPromoteFullscreen() else onFocusTile()
                    true
                } else {
                    false
                }
            }
            .clickable(
                interactionSource = interactionSource,
                indication = indication,
            ) {
                if (!isTv && showHudInlineFullscreen) {
                    onFocusTile()
                } else if (isFocusedTile) {
                    onPromoteFullscreen()
                } else {
                    onFocusTile()
                }
            }
    }
    val tileDesc = stringResource(Res.string.a11y_multiview_tile, tileIndex + 1, channel.title)
    val audioStateDesc = stringResource(if (isAudioPlaying) Res.string.multiview_audio_on else Res.string.multiview_muted)
    val openFullscreenDesc = stringResource(Res.string.a11y_open_fullscreen, channel.title)
    val safeDar = displayAspectRatio.coerceIn(0.4f, 3.2f)
    Box(
        modifier = modifier
            .zIndex(if (dpadFocused) 1f else 0f)
            .then(if (isZoomedOutHidden) Modifier.graphicsLayer(alpha = 0f).clearAndSetSemantics { } else Modifier)
            .then(
                if (!isTv && motionEnabled) {
                    Modifier.graphicsLayer {
                        val s = tileScaleAnim?.value ?: 1f
                        scaleX = s
                        scaleY = s
                    }
                } else {
                    Modifier
                },
            )
            .clip(shape)
            .drawWithCache {
                val sw = borderWidthDp.toPx()
                val half = sw / 2f
                val cornerPx = cornerDp.toPx()
                val outerStroke = Stroke(width = sw)
                val outerOrigin = Offset(half, half)
                val outerSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val outerCr = CornerRadius((cornerPx - half).coerceAtLeast(0f))
                val innerSw = 1.dp.toPx()
                val innerInset = sw + innerSw / 2f
                val innerStroke = Stroke(width = innerSw)
                val innerOrigin = Offset(innerInset, innerInset)
                val innerSize = Size((size.width - innerInset * 2f).coerceAtLeast(0f), (size.height - innerInset * 2f).coerceAtLeast(0f))
                val innerCr = CornerRadius((cornerPx - innerInset).coerceAtLeast(0f))
                val innerSepColor = Color(0xE6000000)
                onDrawWithContent {
                    drawContent()
                    if (dpadFocused) {
                        if (cornerPx > 0f) {
                            drawRoundRect(innerSepColor, innerOrigin, innerSize, innerCr, style = innerStroke)
                        } else {
                            drawRect(innerSepColor, innerOrigin, innerSize, style = innerStroke)
                        }
                    }
                    if (cornerPx > 0f) {
                        drawRoundRect(borderColor, outerOrigin, outerSize, outerCr, style = outerStroke)
                    } else {
                        drawRect(borderColor, outerOrigin, outerSize, style = outerStroke)
                    }
                }
            }
            .semantics {
                contentDescription = tileDesc
                stateDescription = audioStateDesc
            }
            .onFocusChanged {
                dpadFocused = it.hasFocus
                if (it.hasFocus) {
                    if (!hasEverFocused) hasEverFocused = true
                    onFocusTile()
                }
            }
            .then(interactiveMod),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val boxRatio = if (maxHeight > 0.dp) maxWidth / maxHeight else safeDar
            val videoMod = if (boxRatio > safeDar) {
                Modifier.fillMaxHeight().aspectRatio(safeDar, matchHeightConstraintsFirst = true)
            } else {
                Modifier.fillMaxWidth().aspectRatio(safeDar, matchHeightConstraintsFirst = false)
            }
            // Both PiP players retain their TextureView across swaps and explicit zoom.
            // Other TV layouts keep their lower-overhead SurfaceViews.
            if (!isZoomedOutHidden || pipPair) {
                PlatformVideoSurface(
                    slotId = tileIndex,
                    aspectMode = VideoAspectMode.FIT,
                    useTextureView = !isTv || pipPair,
                    isOverlaySurface = pipPair || isZoomedTile,
                    modifier = videoMod,
                )
            }
            if (!showPicture || errorMessage != null || isZoomedOutHidden) Box(Modifier.matchParentSize().background(Color.Black))
        }

        if (errorMessage != null && !isZoomedOutHidden) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(8.dp)
                    .clip(MvErrorCardShape)
                    .background(Color(0xEB0C1110))
                    .border(1.dp, DialbirdRose, MvErrorCardShape)
                    .padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(Res.string.multiview_tile_error, tileIndex + 1, errorMessage), color = Color(0xFFFFB09A), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                // UI-P1-18: Wrap Retry & Swap in FlowRow so verbose locales (e.g. Portuguese) never clip on 2x2 phones.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DialbirdActionPill(stringResource(Res.string.common_retry), selected = true, accentTint = DialbirdGold, focusRequester = tileFocusRequester, onClick = onRetry)
                    DialbirdActionPill(stringResource(Res.string.multiview_swap), onClick = onSwap)
                }
            }
        }

        // UI-P0-09: Keep inline Fullscreen pill strictly for touch devices so TV D-pad never bounces into a nested pill.
        // Anchored TopEnd (and hidden while top HUD already shows Fullscreen) so the bottom scorebug strip stays slim on 2x2 phones.
        if (!isTv && !isZoomedOutHidden && isFocusedTile && errorMessage == null && showHudInlineFullscreen) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 8.dp, end = 8.dp + overlayEndInset),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.multiview_fullscreen),
                    accentTint = DialbirdLiveGreen,
                    contentDescription = openFullscreenDesc,
                    onClick = onPromoteFullscreen,
                )
            }
        }

        Row(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .background(MvTileBottomScrim)
                .padding(
                    start = 10.dp + overlayStartInset,
                    end = 10.dp + overlayEndInset,
                    top = 10.dp,
                    bottom = 8.dp + overlayBottomInset,
                ),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Compact tabular tile index pip so viewers know tile 1..4 at a glance
            val pipActive = isAudioPlaying || isFocusedTile
            Box(
                modifier = Modifier
                    .clip(MvIndexBadgeShape)
                    .background(if (pipActive) MvAudioBadgeFill else Color(0xAA0C1110))
                    .border(
                        1.dp,
                        if (isAudioPlaying) DialbirdAccentText.copy(alpha = 0.78f) else Color(0x47A5B2AA),
                        MvIndexBadgeShape,
                    )
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "${tileIndex + 1}",
                    color = if (isAudioPlaying) DialbirdAccentText else Color(0xFFD5DCD6),
                    style = TabularTextStyle,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = channel.title,
                modifier = Modifier.weight(1f),
                color = if (isAudioPlaying || isFocusedTile) Color(0xFFEAE7DE) else Color(0xC8E6E3DA),
                fontSize = 13.sp,
                fontWeight = if (isAudioPlaying || isFocusedTile) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isAudioPlaying) {
                // UI-P2-07: Crisp Compose speaker vector inside dark-tinted badge for immediate 10-foot recognition.
                Row(
                    modifier = Modifier
                        .clip(MvAudioPillShape)
                        .background(MvAudioBadgeFill)
                        .border(1.dp, DialbirdAccentText.copy(alpha = 0.78f), MvAudioPillShape)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialbirdSpeakerGlyph(tint = DialbirdAccentText, size = 12.dp)
                    Text(
                        text = stringResource(Res.string.multiview_audio_on),
                        color = DialbirdAccentText,
                        fontSize = if (isTv) 12.sp else 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun friendlyMultiViewPresetLabel(preset: MultiViewLayoutPreset): String = when (preset) {
    MultiViewLayoutPreset.TWO_SIDE_BY_SIDE -> stringResource(Res.string.multiview_layout_1plus1)
    MultiViewLayoutPreset.PIP -> stringResource(Res.string.multiview_layout_pip)
    MultiViewLayoutPreset.GRID_2X2 -> stringResource(Res.string.multiview_layout_2x2)
    MultiViewLayoutPreset.FOCUS_1_PLUS_3 -> stringResource(Res.string.multiview_layout_1plus3)
}

@Composable
private fun friendlyMultiViewLayoutLabel(layoutKey: String): String = when (layoutKey.trim().uppercase()) {
    "TWO_SIDE_BY_SIDE", "1+1", "2-SPLIT" -> stringResource(Res.string.multiview_layout_1plus1)
    "PIP", "PICTURE_IN_PICTURE" -> stringResource(Res.string.multiview_layout_pip)
    "2X2" -> stringResource(Res.string.multiview_layout_2x2)
    "1+3" -> stringResource(Res.string.multiview_layout_1plus3)
    else -> layoutKey
}

@Composable
private fun LiveMatchPickerDialog(
    slotIndex: Int,
    games: List<GameEventItem>,
    onSelectGame: (GameEventItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = "${stringResource(Res.string.multiview_pick_live_match)} · ${stringResource(Res.string.multiview_tile_number, slotIndex + 1)}",
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(games, key = { idx, g -> "${g.gameId}_$idx" }) { idx, game ->
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == 0) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectGame(game) },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = game.title,
                            color = DialbirdWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val leagueLabel = DialbirdStringMappers.localizedLeagueLabel(game.league, game.leagueLabel)
                        val detailLabel = DialbirdStringMappers.localizedEspnStatusDetail(game.statusDetail)
                        val meta = listOf(leagueLabel, detailLabel).filter { it.isNotBlank() }.joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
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
    }
}

@Composable
private fun MultiViewPresetsDialog(
    presets: List<MultiViewPresetEntity>,
    canSaveCurrent: Boolean,
    canDeletePresets: Boolean = true,
    currentLayoutLabel: String,
    currentChannelCount: Int,
    onSaveCurrent: (String) -> Unit,
    onLoadPreset: (MultiViewPresetEntity) -> Unit,
    onDeletePreset: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var presetName by remember { mutableStateOf("") }
    var pendingDeletePreset by remember { mutableStateOf<MultiViewPresetEntity?>(null) }
    val closeFocus = remember { FocusRequester() }
    CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
        com.dialbird.app.ui.AdaptiveDialogScaffold(
            title = stringResource(Res.string.multiview_presets_title),
            onDismissRequest = onDismiss,
            maxWidth = 540.dp,
            closeFocusRequester = closeFocus,
            autoFocusCloseOnTv = true,
        ) {
            if (canSaveCurrent) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        pluralStringResource(Res.plurals.multiview_save_current_layout, currentChannelCount, currentLayoutLabel, currentChannelCount),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ClubhouseTextField(
                            value = presetName,
                            onValueChange = { presetName = it },
                            label = { Text(stringResource(Res.string.multiview_preset_name_label)) },
                            placeholder = { Text(stringResource(Res.string.multiview_preset_name_hint), color = DialbirdTextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        // UI-P1-18: Disable Save when presetName is blank.
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_save),
                            selected = presetName.isNotBlank(),
                            enabled = presetName.isNotBlank(),
                            accentTint = DialbirdGold,
                        ) {
                            val trimmed = presetName.trim()
                            if (trimmed.isNotEmpty()) {
                                onSaveCurrent(trimmed)
                                presetName = ""
                            }
                        }
                    }
                }
            }

            if (presets.isEmpty()) {
                Text(
                    stringResource(Res.string.multiview_presets_empty),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 300.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(presets, key = { "mvpreset_${it.id}" }, contentType = { "mv_preset" }) { preset ->
                        val deletePresetDesc = stringResource(Res.string.a11y_delete_preset, preset.name)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DialbirdDoubleRingCard(
                                modifier = Modifier.weight(1f),
                                onClick = { onLoadPreset(preset) },
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(
                                            text = preset.name,
                                            color = DialbirdWhite,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = friendlyMultiViewLayoutLabel(preset.layoutMode),
                                            color = DialbirdTextMuted,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    DialbirdMetadataTag(stringResource(Res.string.multiview_load_tag), DialbirdLiveGreen)
                                }
                            }
                            if (canDeletePresets) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.common_delete),
                                    accentTint = DialbirdRose,
                                    contentDescription = deletePresetDesc,
                                    onClick = { pendingDeletePreset = preset },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    pendingDeletePreset?.let { preset ->
        // UI-P2-05: Styled DialbirdConfirmDialog focusing safe Cancel first (never pre-selecting destructive Delete).
        DialbirdConfirmDialog(
            title = stringResource(Res.string.multiview_delete_preset_title),
            body = stringResource(Res.string.multiview_delete_preset_body, preset.name),
            confirmLabel = stringResource(Res.string.common_delete),
            destructive = true,
            onConfirm = {
                val id = preset.id
                pendingDeletePreset = null
                onDeletePreset(id)
            },
            onDismiss = { pendingDeletePreset = null },
        )
    }
}

@Composable
private fun MultiViewPickerOverlay(
    channels: List<ChannelEntity>,
    initialChannels: List<ChannelEntity>,
    maxSelectable: Int,
    swapTileIndex: Int? = null,
    onLaunch: (List<ChannelEntity>) -> Unit,
    onDismiss: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    val picked = remember(maxSelectable, swapTileIndex) {
        mutableStateListOf<ChannelEntity>().apply {
            if (swapTileIndex == null) addAll(initialChannels.take(maxSelectable))
        }
    }
    var query by remember { mutableStateOf("") }
    // UI-P0-09: Debounce & offload O(20k) playlist filtering to Dispatchers.Default.
    val filtered by produceState(initialValue = channels, channels, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            value = channels
            return@produceState
        }
        delay(120L)
        value = withContext(Dispatchers.Default) {
            channels.filter { it.title.contains(q, true) || it.bucket.contains(q, true) }
        }
    }

    com.dialbird.app.ui.AdaptiveDialogScaffold(
        title = if (swapTileIndex != null) {
            stringResource(Res.string.multiview_replace_tile_title, swapTileIndex + 1)
        } else {
            stringResource(Res.string.multiview_choose_channels)
        },
        onDismissRequest = onDismiss,
        maxWidth = 580.dp,
        initialFocusRequester = cancelFocus,
        headerAction = {
            DialbirdActionPill(stringResource(Res.string.common_cancel), focusRequester = cancelFocus, onClick = onDismiss)
        },
        footer = if (swapTileIndex == null) {
            {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(Res.string.multiview_selected_of_max, picked.size, maxSelectable), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                    DialbirdActionPill(
                        stringResource(Res.string.common_watch),
                        enabled = picked.isNotEmpty(),
                        accentTint = DialbirdGold,
                        onClick = { onLaunch(picked.toList()) },
                    )
                }
            }
        } else {
            null
        },
    ) {
        ClubhouseTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(Res.string.multiview_search_channels_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (filtered.isEmpty()) Text(stringResource(Res.string.browse_no_matching_channels), color = DialbirdTextMuted, fontSize = 14.sp)
        LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(filtered, key = { "mvp_${it.channelId}" }, contentType = { "mv_picker_ch" }) { ch ->
                val isSelected = picked.any { it.channelId == ch.channelId }
                val existingTileIdx = if (swapTileIndex != null) {
                    initialChannels.indexOfFirst { it.channelId == ch.channelId }.takeIf { it >= 0 && it != swapTileIndex }
                } else null
                DialbirdDoubleRingCard(
                    onClick = {
                        if (swapTileIndex != null) {
                            if (existingTileIdx == null) onLaunch(listOf(ch))
                        } else if (isSelected) {
                            picked.removeAll { it.channelId == ch.channelId }
                        } else if (picked.size < maxSelectable) {
                            picked.add(ch)
                        }
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(ch.title, color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(DialbirdStringMappers.localizedBucketLabel(ch.bucket), color = DialbirdTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (swapTileIndex == null) {
                            val label = stringResource(
                                when {
                                    isSelected -> Res.string.multiview_selected
                                    picked.size >= maxSelectable -> Res.string.multiview_limit_reached
                                    else -> Res.string.common_add
                                }
                            )
                            DialbirdMetadataTag(label, if (isSelected) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdTextMuted)
                        } else if (existingTileIdx != null) {
                            DialbirdMetadataTag(stringResource(Res.string.multiview_tile_number, existingTileIdx + 1), com.dialbird.app.ui.theme.DialbirdAccentText)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdaptiveTileLayout(
    layoutKey: String,
    modifier: Modifier,
    separating: PlatformFoldingState?,
    primaryTileIndex: Int = 0,
    zoomedTileIndex: Int? = null,
    content: @Composable () -> Unit,
) {
    var origin by remember { mutableStateOf(IntOffset.Zero) }
    val positionedMod = if (separating != null) {
        modifier.onGloballyPositioned { coordinates ->
            val point = coordinates.positionInWindow()
            val next = IntOffset(point.x.roundToInt(), point.y.roundToInt())
            if (next != origin) origin = next
        }
    } else {
        modifier
    }
    Layout(
        content = content,
        modifier = positionedMod,
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val hinge = separating?.let {
            IntRect(it.boundsLeft - origin.x, it.boundsTop - origin.y, it.boundsRight - origin.x, it.boundsBottom - origin.y)
        }
        val regions = computeMultiViewTileRegions(
            layout = layoutKey,
            width = width,
            height = height,
            count = children.size,
            gap = 4.dp.roundToPx(),
            hinge = hinge,
            verticalHinge = separating?.isVerticalOrientation == true,
            primaryTileIndex = primaryTileIndex,
            zoomedTileIndex = zoomedTileIndex,
        )
        val placeables = children.zip(regions).map { (child, rect) ->
            child.measure(Constraints.fixed(rect.width.coerceAtLeast(0), rect.height.coerceAtLeast(0)))
        }
        layout(width, height) {
            // Use physical coordinates (`place`) so RTL never mirrors tiles across a physical hinge (U-M3).
            placeables.forEachIndexed { i, child -> child.place(regions[i].left, regions[i].top) }
        }
    }
}

internal fun computeMultiViewTileRegions(
    layout: String,
    width: Int,
    height: Int,
    count: Int,
    gap: Int,
    hinge: IntRect? = null,
    verticalHinge: Boolean = false,
    primaryTileIndex: Int = 0,
    zoomedTileIndex: Int? = null,
): List<IntRect> {
    if (count <= 0) return emptyList()
    val full = IntRect(0, 0, width, height)
    val preset = MultiViewLayoutPreset.fromLayoutId(layout)
    // Keep the hidden PiP texture measured at its inset size so zoom need not detach it.
    if (preset != MultiViewLayoutPreset.PIP && zoomedTileIndex != null && zoomedTileIndex in 0 until count) {
        return List(count) { idx -> if (idx == zoomedTileIndex) full else IntRect(0, 0, 0, 0) }
    }
    if (preset == MultiViewLayoutPreset.PIP) {
        if (count == 1) return listOf(full)
        val primary = (zoomedTileIndex ?: primaryTileIndex).coerceIn(0, count - 1)
        if (width <= 0 || height <= 0) {
            return List(count) { idx -> if (idx == primary) full else IntRect(0, 0, 0, 0) }
        }
        val maxPipW = (width * 0.45f).roundToInt().coerceAtLeast(1)
        val minPipW = minOf(120, maxPipW)
        val pipW = (width * 0.30f).roundToInt().coerceIn(minPipW, maxPipW)
        val maxPipH = (height * 0.40f).roundToInt().coerceAtLeast(1)
        val minPipH = minOf(72, maxPipH)
        val pipH = ((pipW * 9f) / 16f).roundToInt().coerceIn(minPipH, maxPipH)
        val margin = (gap * 4).coerceAtLeast(16)
        val pipLeft = (width - pipW - margin).coerceAtLeast(0)
        val pipTop = (height - pipH - margin).coerceAtLeast(0)
        val pipRect = IntRect(pipLeft, pipTop, (pipLeft + pipW).coerceAtMost(width), (pipTop + pipH).coerceAtMost(height))
        return List(count) { idx ->
            if (idx == primary) full else pipRect
        }
    }
    val mappedLayout = when (preset) {
        MultiViewLayoutPreset.TWO_SIDE_BY_SIDE -> "2-split"
        MultiViewLayoutPreset.GRID_2X2 -> "2x2"
        MultiViewLayoutPreset.FOCUS_1_PLUS_3 -> "1+3"
        MultiViewLayoutPreset.PIP -> "2-split"
    }
    val baseRegions = tileRegions(mappedLayout, width, height, count, gap, hinge, verticalHinge)
    if (preset == MultiViewLayoutPreset.FOCUS_1_PLUS_3 && count > 1 && primaryTileIndex in 1 until count && baseRegions.size == count) {
        val out = MutableList(count) { full }
        out[primaryTileIndex] = baseRegions[0]
        var nextSlot = 1
        for (i in 0 until count) {
            if (i != primaryTileIndex) {
                out[i] = baseRegions[nextSlot++]
            }
        }
        return out
    }
    return baseRegions
}

/** Coordinates are relative to the tile surface, including when it occupies only part of the window. */
fun tileRegions(
    layout: String, width: Int, height: Int, count: Int, gap: Int,
    hinge: IntRect? = null, verticalHinge: Boolean = false,
): List<IntRect> {
    if (count == 0) return emptyList()
    val full = IntRect(0, 0, width, height)
    val usableHinge = hinge?.takeIf {
        if (verticalHinge) it.left > 0 && it.right < width && it.bottom > 0 && it.top < height
        else it.top > 0 && it.bottom < height && it.right > 0 && it.left < width
    }
    if (count == 1 && usableHinge == null) return listOf(full)
    val verticalSplit = if (usableHinge != null) verticalHinge else width >= height
    fun split(rect: IntRect, vertically: Boolean, parts: Int): List<IntRect> {
        val extent = if (vertically) rect.width else rect.height
        val spacing = minOf(gap, extent / parts)
        val usable = extent - spacing * (parts - 1)
        return List(parts) { index ->
            val start = usable * index / parts + spacing * index
            val end = usable * (index + 1) / parts + spacing * index
            if (vertically) IntRect(rect.left + start, rect.top, rect.left + end, rect.bottom)
            else IntRect(rect.left, rect.top + start, rect.right, rect.top + end)
        }
    }
    val extent = if (verticalSplit) width else height
    val divider = if (layout == "1+3") (extent * 0.64f).roundToInt() else extent / 2
    val start = usableHinge?.let { if (verticalSplit) it.left else it.top } ?: divider
    val end = usableHinge?.let { if (verticalSplit) it.right else it.bottom } ?: (start + gap).coerceAtMost(extent)
    val first = if (verticalSplit) IntRect(0, 0, start, height) else IntRect(0, 0, width, start)
    val second = if (verticalSplit) IntRect(end, 0, width, height) else IntRect(0, end, width, height)
    if (count == 1) return listOf(if (start >= extent - end) first else second)
    if (layout == "2-split") return listOf(first, second)
    if (layout == "1+3") return listOf(first) + split(second, !verticalSplit, count - 1)
    val a = split(first, !verticalSplit, 2)
    val b = split(second, !verticalSplit, 2)
    return (if (verticalSplit) listOf(a[0], b[0], a[1], b[1]) else a + b).take(count)
}
