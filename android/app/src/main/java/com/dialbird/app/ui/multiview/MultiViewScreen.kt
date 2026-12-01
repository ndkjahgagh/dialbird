package com.dialbird.app.ui.multiview

import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.zIndex
import androidx.compose.ui.focus.FocusRequester
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.FoldingFeature
import kotlin.math.roundToInt
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.positionInParent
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.exoplayer.ExoPlayer
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.semantics.heading
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdSpeakerGlyph
import com.dialbird.app.ui.theme.BroadcastOledDarkPalette
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.player.ClippedTileVideoSurface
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
import com.dialbird.app.ui.theme.isConfirmKey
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
    viewModel: MainViewModel,
) {
    val fold = rememberSeparatingFold()
    val budget = state.multiViewBudget
    val mv = state.multiView
    var showChannelPicker by remember { mutableStateOf(false) }
    var showPresetsDialog by remember { mutableStateOf(false) }
    var swapTargetTileIndex by remember { mutableStateOf<Int?>(null) }
    var showControlsHud by remember { mutableStateOf(true) }
    val hudKeepAlive = remember { Channel<Unit>(Channel.CONFLATED) }
    fun bumpHudTimer() { hudKeepAlive.trySend(Unit) }
    var toolbarHasFocus by remember { mutableStateOf(false) }
    val toolbarFocus = remember { FocusRequester() }
    var focusToolbar by remember { mutableStateOf(false) }
    val tileFocus = remember { List(4) { FocusRequester() } }
    // State slicing P1: pool revision is its own flow, so slot churn no longer republishes MainUiState.
    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateWithLifecycle()
    val emptyChooseFocus = remember { FocusRequester() }
    var restoreTileFocus by remember { mutableStateOf(false) }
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
                val renderedCount = minOf(mv.tileChannels.size, budget.maxTilesForLayout(mv.layout), tileFocus.size)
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
            !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null
        ) {
            val renderedCount = minOf(mv.tileChannels.size, budget.maxTilesForLayout(mv.layout), tileFocus.size)
            if (renderedCount > 0) {
                withFrameNanos { }
                runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
            }
        }
    }
    LaunchedEffect(state.activeReminderBanner != null, state.isTvDevice) {
        val hasBanner = state.activeReminderBanner != null
        if (mvFlags.hadReminderBanner && !hasBanner && state.isTvDevice && mv.tileChannels.isNotEmpty() &&
            !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null
        ) {
            val renderedCount = minOf(mv.tileChannels.size, budget.maxTilesForLayout(mv.layout), tileFocus.size)
            if (renderedCount > 0) {
                withFrameNanos { }
                runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
            }
        }
        mvFlags.hadReminderBanner = hasBanner
    }
    LaunchedEffect(restoreTileFocus, showChannelPicker, showPresetsDialog, swapTargetTileIndex, mv.tileChannels, mv.layout) {
        if (restoreTileFocus && !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null) {
            restoreTileFocus = false
            val renderedCount = minOf(mv.tileChannels.size, budget.maxTilesForLayout(mv.layout), tileFocus.size)
            if (renderedCount > 0 && state.isTvDevice) {
                withFrameNanos { }
                val focused = runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }.isSuccess
                if (!focused) mvFlags.suppressHudOnNextTileFocus = false
            } else {
                mvFlags.suppressHudOnNextTileFocus = false
            }
        }
    }

    LaunchedEffect(showControlsHud, toolbarHasFocus, mv.tileChannels.size, showChannelPicker, showPresetsDialog, swapTargetTileIndex) {
        if (showControlsHud && !toolbarHasFocus && mv.tileChannels.isNotEmpty() && !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null) {
            while (true) {
                val signal = withTimeoutOrNull(5_000L) { hudKeepAlive.receive() }
                if (signal == null) {
                    showControlsHud = false
                    break
                }
            }
        }
    }

    // UI-P0-09: Pressing Back while Multi-View HUD is visible closes HUD & restores tile focus instead of exiting Multi-View!
    BackHandler(
        enabled = showControlsHud && mv.tileChannels.isNotEmpty() &&
            !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null,
    ) {
        mvFlags.suppressHudOnNextTileFocus = true
        showControlsHud = false
        restoreTileFocus = true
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
                    title = stringResource(R.string.multiview_needs_two_title),
                    body = stringResource(
                        if (budget.deviceDecoderCap < 2) R.string.multiview_decoder_limit_body
                        else R.string.multiview_connections_limit_body
                    ),
                    actionLabel = stringResource(R.string.common_browse_tv_guide),
                    onAction = { viewModel.selectSection(NavSection.TV_GUIDE) },
                    secondaryActionLabel = stringResource(R.string.common_open_settings),
                    onSecondaryAction = { viewModel.selectSection(NavSection.SETTINGS) },
                )
            }
        }
        return
    }

    val visiblePresets = remember(state.multiViewPresets, state.parent, state.allEnabledChannels, state.channelPrefs) {
        if (!state.parent.restricted) {
            state.multiViewPresets
        } else {
            val allowedIds = state.allEnabledChannels
                .filter { ch ->
                    val effGroup = state.channelPrefs[ch.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() } ?: ch.bucket
                    state.parent.allows(ch) && !state.parent.blocks(ch.channelId, effGroup, ch.canonicalKey)
                }
                .mapTo(HashSet()) { it.channelId }
            state.multiViewPresets.filter { preset ->
                val ids = runCatching {
                    kotlinx.serialization.json.Json.decodeFromString<List<String>>(preset.channelIdsJson)
                }.getOrDefault(emptyList())
                ids.isNotEmpty() && ids.all { it in allowedIds }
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
            .onPreviewKeyEvent { ev ->
                val kc = ev.nativeKeyEvent.keyCode
                if (kc != KeyEvent.KEYCODE_BACK && kc != KeyEvent.KEYCODE_ESCAPE) {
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
                if (budget.allowedLayouts.size > 1 || visiblePresets.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(DialbirdObsidian.copy(alpha = 0.72f))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (budget.allowedLayouts.size > 1) {
                            Row(
                                modifier = Modifier
                                    .selectableGroup()
                                    .clip(MvToolbarGroupShape)
                                    .background(DialbirdCardSurface)
                                    .border(1.dp, DialbirdCardDivider, MvToolbarGroupShape)
                                    .padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                budget.allowedLayouts.forEach { layoutKey ->
                                    DialbirdActionPill(
                                        label = friendlyMultiViewLayoutLabel(layoutKey),
                                        selected = mv.layout == layoutKey,
                                        selectable = true,
                                        maxLines = 1,
                                        onClick = { viewModel.setMultiViewLayout(layoutKey) },
                                    )
                                }
                            }
                        }
                        if (visiblePresets.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(R.string.multiview_presets_count, visiblePresets.size),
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
                        val maxTiles = budget.maxTilesForLayout(mv.layout)
                        DialbirdInfoCard(
                            title = stringResource(R.string.multiview_watch_together_title),
                            body = pluralStringResource(R.plurals.multiview_choose_up_to_channels, maxTiles, maxTiles),
                            actionLabel = stringResource(R.string.multiview_choose_channels),
                            onAction = { showChannelPicker = true },
                            secondaryActionLabel = stringResource(R.string.multiview_autofill_sports),
                            onSecondaryAction = viewModel::autoFillMultiView,
                            actionFocusRequester = emptyChooseFocus,
                        )
                        if (visiblePresets.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(R.string.multiview_load_saved_preset, visiblePresets.size),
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
                    AdaptiveTileLayout(mv.layout, Modifier.fillMaxSize(), fold) {
                        val capacity = minOf(budget.maxTilesForLayout(mv.layout), tileFocus.size)
                        mv.tileChannels.take(capacity).forEachIndexed { i, channel ->
                            // UI-P2-06: Key isTopRow on (i, mv.layout) without snapshot-state churn.
                            val isTopRowFlag = remember(i, mv.layout) { BooleanArray(1).apply { this[0] = (i == 0) } }
                            var touchesLeft by remember(i, mv.layout) { mutableStateOf(false) }
                            var touchesRight by remember(i, mv.layout) { mutableStateOf(false) }
                            var touchesBottom by remember(i, mv.layout) { mutableStateOf(false) }
                            val slot = remember(playerPoolRevision, i) { viewModel.playerPool.getSlot(i) }
                            val slotDar = slot?.displayAspectRatioState?.floatValue ?: (16f / 9f)
                            val overlayStartInset = if (isRtl) (if (touchesRight) tvSafeX else 0.dp) else (if (touchesLeft) tvSafeX else 0.dp)
                            val overlayEndInset = if (isRtl) (if (touchesLeft) tvSafeX else 0.dp) else (if (touchesRight) tvSafeX else 0.dp)
                            val overlayBottomInset = if (touchesBottom) tvSafeY else 0.dp
                            MultiViewGridTile(
                                tileIndex = i,
                                channel = channel,
                                isFocusedTile = mv.focusedTileIndex == i,
                                isAudioPlaying = mv.audioPlayingTileIndex == i && i !in mv.tileErrors,
                                errorMessage = mv.tileErrors[i],
                                showPicture = slot?.renderedChannel?.value == channel.channelId,
                                player = slot?.player,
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
                                    viewModel.focusMultiViewTile(i)
                                },
                                onPromoteFullscreen = { viewModel.promoteMultiViewTileToFullscreen(i) },
                                onRetry = { viewModel.retryMultiViewTile(i) },
                                onSwap = { swapTargetTileIndex = i },
                                modifier = Modifier.fillMaxSize()
                                    .onGloballyPositioned { coords ->
                                        val pos = coords.positionInParent()
                                        isTopRowFlag[0] = i == 0 || pos.y < 1f
                                        if (state.isTvDevice) {
                                            val parentSize = coords.parentLayoutCoordinates?.size
                                            if (parentSize != null && parentSize.width > 0 && parentSize.height > 0) {
                                                touchesLeft = pos.x < 2f
                                                touchesRight = (pos.x + coords.size.width) >= (parentSize.width - 2f)
                                                touchesBottom = (pos.y + coords.size.height) >= (parentSize.height - 2f)
                                            }
                                        }
                                    }
                                    .onKeyEvent { event ->
                                        val key = event.nativeKeyEvent
                                        if (isTopRowFlag[0] && key.action == KeyEvent.ACTION_DOWN && key.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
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
                                            val key = event.nativeKeyEvent
                                            if (key.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && key.action == KeyEvent.ACTION_DOWN) {
                                                val renderedCount = minOf(mv.tileChannels.size, budget.maxTilesForLayout(mv.layout), tileFocus.size)
                                                if (renderedCount > 0) {
                                                    runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
                                                    true
                                                } else false
                                            } else false
                                        }.focusGroup().horizontalScroll(toolbarScroll),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (budget.allowedLayouts.size > 1) {
                                        Row(
                                            modifier = Modifier
                                                .selectableGroup()
                                                .clip(MvToolbarGroupShape)
                                                .background(Color(0x9E0E1512))
                                                .border(1.dp, Color(0x30A5B2AA), MvToolbarGroupShape)
                                                .padding(4.dp),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            budget.allowedLayouts.forEach { layoutKey ->
                                                DialbirdActionPill(
                                                    label = friendlyMultiViewLayoutLabel(layoutKey),
                                                    selected = mv.layout == layoutKey,
                                                    selectable = true,
                                                    maxLines = 1,
                                                    onClick = {
                                                        bumpHudTimer()
                                                        viewModel.setMultiViewLayout(layoutKey)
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
                                        label = stringResource(R.string.multiview_fullscreen),
                                        accentTint = DialbirdLiveGreen,
                                        maxLines = 1,
                                        onClick = { viewModel.promoteMultiViewTileToFullscreen(mv.focusedTileIndex) },
                                    )
                                    DialbirdActionPill(stringResource(R.string.multiview_autofill_sports), maxLines = 1) {
                                        bumpHudTimer()
                                        viewModel.autoFillMultiView()
                                    }
                                    DialbirdActionPill(
                                        label = stringResource(R.string.multiview_choose_channels),
                                        focusRequester = toolbarFocus,
                                        selected = showChannelPicker,
                                        accentTint = DialbirdGold,
                                        maxLines = 1,
                                        onClick = { showChannelPicker = !showChannelPicker },
                                    )
                                    DialbirdActionPill(stringResource(R.string.multiview_replace_channel), maxLines = 1) {
                                        swapTargetTileIndex = mv.focusedTileIndex
                                    }
                                    if (!state.parent.restricted || visiblePresets.isNotEmpty()) {
                                        DialbirdActionPill(
                                            label = if (visiblePresets.isEmpty()) stringResource(R.string.multiview_presets) else stringResource(R.string.multiview_presets_count, visiblePresets.size),
                                            selected = showPresetsDialog,
                                            accentTint = DialbirdGold,
                                            maxLines = 1,
                                            onClick = {
                                                bumpHudTimer()
                                                showPresetsDialog = true
                                            },
                                        )
                                    }
                                    DialbirdActionPill(stringResource(R.string.multiview_stop), accentTint = DialbirdRose, maxLines = 1, onClick = viewModel::releaseMultiViewPlayers)
                                    val maxForLayout = budget.maxTilesForLayout(mv.layout)
                                    DialbirdMetadataTag(
                                        text = pluralStringResource(R.plurals.multiview_tiles_of_max, maxForLayout, mv.tileChannels.size, maxForLayout),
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
                canSaveCurrent = !state.parent.restricted && mv.tileChannels.isNotEmpty(),
                canDeletePresets = !state.parent.restricted,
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
                maxSelectable = if (swapIdx != null) 1 else budget.maxTilesForLayout(mv.layout),
                swapTileIndex = swapIdx,
                onLaunch = { chosen ->
                    restoreTileFocus = true
                    showChannelPicker = false
                    swapTargetTileIndex = null
                    if (swapIdx != null && chosen.isNotEmpty()) {
                        viewModel.swapMultiViewTile(swapIdx, chosen.first())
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
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MultiViewGridTile(
    tileIndex: Int,
    channel: ChannelEntity,
    isFocusedTile: Boolean,
    isAudioPlaying: Boolean,
    errorMessage: String?,
    player: ExoPlayer?,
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
    val interactiveMod = if (errorMessage != null) {
        Modifier
    } else {
        Modifier
            .focusRequester(tileFocusRequester)
            .onKeyEvent { ev ->
                if (ev.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                    ev.nativeKeyEvent.repeatCount == 0 &&
                    isConfirmKey(ev.nativeKeyEvent.keyCode)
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
                if (isFocusedTile) onPromoteFullscreen() else onFocusTile()
            }
    }
    val tileDesc = stringResource(R.string.a11y_multiview_tile, tileIndex + 1, channel.title)
    val audioStateDesc = stringResource(if (isAudioPlaying) R.string.multiview_audio_on else R.string.multiview_muted)
    val openFullscreenDesc = stringResource(R.string.a11y_open_fullscreen, channel.title)
    val safeDar = displayAspectRatio.coerceIn(0.4f, 3.2f)
    Box(
        modifier = modifier
            .zIndex(if (dpadFocused) 1f else 0f)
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
            ClippedTileVideoSurface(player = player, useSurfaceView = isTv, modifier = videoMod)
            if (!showPicture || errorMessage != null) Box(Modifier.matchParentSize().background(Color.Black))
        }

        if (errorMessage != null) {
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
                Text(stringResource(R.string.multiview_tile_error, tileIndex + 1, errorMessage), color = Color(0xFFFFB09A), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                // UI-P1-18: Wrap Retry & Swap in FlowRow so verbose locales (e.g. Portuguese) never clip on 2x2 phones.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DialbirdActionPill(stringResource(R.string.common_retry), selected = true, accentTint = DialbirdGold, focusRequester = tileFocusRequester, onClick = onRetry)
                    DialbirdActionPill(stringResource(R.string.multiview_swap), onClick = onSwap)
                }
            }
        }

        // UI-P0-09: Keep inline Fullscreen pill strictly for touch devices so TV D-pad never bounces into a nested pill.
        // Anchored TopEnd (and hidden while top HUD already shows Fullscreen) so the bottom scorebug strip stays slim on 2x2 phones.
        if (!isTv && isFocusedTile && errorMessage == null && showHudInlineFullscreen) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 8.dp, end = 8.dp + overlayEndInset),
            ) {
                DialbirdActionPill(
                    label = stringResource(R.string.multiview_fullscreen),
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
                        text = stringResource(R.string.multiview_audio_on),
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
private fun friendlyMultiViewLayoutLabel(layoutKey: String): String = when (layoutKey) {
    "2-split" -> stringResource(R.string.multiview_layout_2split)
    "2x2" -> stringResource(R.string.multiview_layout_2x2)
    "1+3" -> stringResource(R.string.multiview_layout_1plus3)
    else -> layoutKey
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
            title = stringResource(R.string.multiview_presets_title),
            onDismissRequest = onDismiss,
            maxWidth = 540.dp,
            closeFocusRequester = closeFocus,
            autoFocusCloseOnTv = true,
        ) {
            if (canSaveCurrent) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        pluralStringResource(R.plurals.multiview_save_current_layout, currentChannelCount, currentLayoutLabel, currentChannelCount),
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
                            label = { Text(stringResource(R.string.multiview_preset_name_label)) },
                            placeholder = { Text(stringResource(R.string.multiview_preset_name_hint), color = DialbirdTextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        // UI-P1-18: Disable Save when presetName is blank.
                        DialbirdActionPill(
                            label = stringResource(R.string.common_save),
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
                    stringResource(R.string.multiview_presets_empty),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 300.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(presets, key = { "mvpreset_${it.id}" }, contentType = { "mv_preset" }) { preset ->
                        val deletePresetDesc = stringResource(R.string.a11y_delete_preset, preset.name)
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
                                    DialbirdMetadataTag(stringResource(R.string.multiview_load_tag), DialbirdLiveGreen)
                                }
                            }
                            if (canDeletePresets) {
                                DialbirdActionPill(
                                    label = stringResource(R.string.common_delete),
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
            title = stringResource(R.string.multiview_delete_preset_title),
            body = stringResource(R.string.multiview_delete_preset_body, preset.name),
            confirmLabel = stringResource(R.string.common_delete),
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
            stringResource(R.string.multiview_replace_tile_title, swapTileIndex + 1)
        } else {
            stringResource(R.string.multiview_choose_channels)
        },
        onDismissRequest = onDismiss,
        maxWidth = 580.dp,
        initialFocusRequester = cancelFocus,
        headerAction = {
            DialbirdActionPill(stringResource(R.string.common_cancel), focusRequester = cancelFocus, onClick = onDismiss)
        },
        footer = if (swapTileIndex == null) {
            {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.multiview_selected_of_max, picked.size, maxSelectable), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                    DialbirdActionPill(
                        stringResource(R.string.common_watch),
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
            label = { Text(stringResource(R.string.multiview_search_channels_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (filtered.isEmpty()) Text(stringResource(R.string.browse_no_matching_channels), color = DialbirdTextMuted, fontSize = 14.sp)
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
                                    isSelected -> R.string.multiview_selected
                                    picked.size >= maxSelectable -> R.string.multiview_limit_reached
                                    else -> R.string.common_add
                                }
                            )
                            DialbirdMetadataTag(label, if (isSelected) com.dialbird.app.ui.theme.DialbirdAccentText else DialbirdTextMuted)
                        } else if (existingTileIdx != null) {
                            DialbirdMetadataTag(stringResource(R.string.multiview_tile_number, existingTileIdx + 1), com.dialbird.app.ui.theme.DialbirdAccentText)
                        }
                    }
                }
            }
        }
    }
}

private tailrec fun Context.hostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.hostActivity()
    else -> null
}

@Composable
private fun rememberSeparatingFold(): FoldingFeature? {
    val context = LocalContext.current
    val activity = remember(context) { context.hostActivity() }
    val flow = remember(activity) { activity?.let { WindowInfoTracker.getOrCreate(it).windowLayoutInfo(it) } }
    val info = flow?.collectAsStateWithLifecycle(initialValue = null)?.value
    return info?.displayFeatures?.filterIsInstance<FoldingFeature>()?.firstOrNull { it.isSeparating }
}

@Composable
private fun AdaptiveTileLayout(layoutKey: String, modifier: Modifier, separating: FoldingFeature?, content: @Composable () -> Unit) {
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
        val hinge = separating?.bounds?.let {
            IntRect(it.left - origin.x, it.top - origin.y, it.right - origin.x, it.bottom - origin.y)
        }
        val regions = tileRegions(layoutKey, width, height, children.size, 4.dp.roundToPx(),
            hinge, separating?.orientation == FoldingFeature.Orientation.VERTICAL)
        val placeables = children.zip(regions).map { (child, rect) ->
            child.measure(Constraints.fixed(rect.width, rect.height))
        }
        layout(width, height) {
            // Use physical coordinates (`place`) so RTL never mirrors tiles across a physical hinge (U-M3).
            placeables.forEachIndexed { i, child -> child.place(regions[i].left, regions[i].top) }
        }
    }
}

/** Coordinates are relative to the tile surface, including when it occupies only part of the window. */
internal fun tileRegions(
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
