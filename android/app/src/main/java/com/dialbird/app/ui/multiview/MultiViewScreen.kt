package com.dialbird.app.ui.multiview

import androidx.compose.ui.focus.FocusRequester
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.collectAsState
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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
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
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.player.ClippedTileVideoSurface
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardDivider
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexDoubleRingCard
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexInfoCard
import com.dialbird.app.ui.theme.PlexLiveGreen
import com.dialbird.app.ui.theme.PlexMetadataTag
import com.dialbird.app.ui.theme.PlexObsidian
import com.dialbird.app.ui.theme.PlexRose
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.isConfirmKey
import kotlinx.coroutines.delay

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
    var hudTick by remember { mutableIntStateOf(0) }
    var toolbarHasFocus by remember { mutableStateOf(false) }
    val toolbarFocus = remember { FocusRequester() }
    var focusToolbar by remember { mutableStateOf(false) }
    val tileFocus = remember { List(4) { FocusRequester() } }
    val emptyChooseFocus = remember { FocusRequester() }
    var restoreTileFocus by remember { mutableStateOf(false) }
    var prevHasTiles by remember { mutableStateOf(mv.tileChannels.isNotEmpty()) }
    LaunchedEffect(mv.tileChannels.isNotEmpty(), state.isTvDevice) {
        val hasTiles = mv.tileChannels.isNotEmpty()
        if (state.isTvDevice && hasTiles != prevHasTiles) {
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
        prevHasTiles = hasTiles
    }
    LaunchedEffect(restoreTileFocus, showChannelPicker, showPresetsDialog, swapTargetTileIndex, mv.tileChannels, mv.layout) {
        if (restoreTileFocus && !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null) {
            restoreTileFocus = false
            val renderedCount = minOf(mv.tileChannels.size, budget.maxTilesForLayout(mv.layout), tileFocus.size)
            if (renderedCount > 0 && state.isTvDevice) {
                runCatching { tileFocus[mv.focusedTileIndex.coerceIn(0, renderedCount - 1)].requestFocus() }
            }
        }
    }

    LaunchedEffect(showControlsHud, toolbarHasFocus, hudTick, mv.tileChannels.size, showChannelPicker, showPresetsDialog, swapTargetTileIndex) {
        if (showControlsHud && !toolbarHasFocus && mv.tileChannels.isNotEmpty() && !showChannelPicker && !showPresetsDialog && swapTargetTileIndex == null) {
            delay(5_000L)
            showControlsHud = false
        }
    }

    BackHandler(enabled = showChannelPicker || showPresetsDialog || swapTargetTileIndex != null) {
        showChannelPicker = false
        showPresetsDialog = false
        swapTargetTileIndex = null
    }

    if (!budget.isMultiViewSupported) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(modifier = Modifier.widthIn(max = 620.dp)) {
                PlexInfoCard(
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (mv.tileChannels.isEmpty()) PlexCardSurface else Color.Black)
            .onPreviewKeyEvent {
                showControlsHud = true
                hudTick++
                false
            },
    ) {
        if (mv.tileChannels.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    modifier = Modifier.widthIn(max = 440.dp).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val maxTiles = budget.maxTilesForLayout(mv.layout)
                    PlexInfoCard(
                        title = stringResource(R.string.multiview_watch_together_title),
                        body = pluralStringResource(R.plurals.multiview_choose_up_to_channels, maxTiles, maxTiles),
                        actionLabel = stringResource(R.string.multiview_choose_channels),
                        onAction = { showChannelPicker = true },
                        secondaryActionLabel = stringResource(R.string.multiview_autofill_sports),
                        onSecondaryAction = viewModel::autoFillMultiView,
                        actionFocusRequester = emptyChooseFocus,
                    )
                    if (state.multiViewPresets.isNotEmpty()) {
                        PlexActionPill(
                            label = stringResource(R.string.multiview_load_saved_preset, state.multiViewPresets.size),
                            accentTint = PlexGold,
                            onClick = { showPresetsDialog = true },
                        )
                    }
                }
            }
        } else {
            CompositionLocalProvider(LocalVideoOverlaySurface provides true) {
                AdaptiveTileLayout(mv.layout, Modifier.fillMaxSize(), fold) {
                    val capacity = minOf(budget.maxTilesForLayout(mv.layout), tileFocus.size)
                    mv.tileChannels.take(capacity).forEachIndexed { i, channel ->
                        var isTopRow by remember { mutableStateOf(i == 0) }
                        MultiViewGridTile(
                            tileIndex = i,
                            channel = channel,
                            isFocusedTile = mv.focusedTileIndex == i,
                            isAudioPlaying = mv.audioPlayingTileIndex == i && i !in mv.tileErrors,
                            errorMessage = mv.tileErrors[i],
                            showPicture = viewModel.playerPool.getSlot(i)?.renderedChannel?.value == channel.channelId,
                            player = remember(state.playerPoolRevision, i) { viewModel.playerPool.getSlot(i)?.player },
                            tileFocusRequester = tileFocus[i],
                            onFocusTile = {
                                showControlsHud = true
                                hudTick++
                                viewModel.focusMultiViewTile(i)
                            },
                            onPromoteFullscreen = { viewModel.promoteMultiViewTileToFullscreen(i) },
                            onRetry = { viewModel.retryMultiViewTile(i) },
                            onSwap = { swapTargetTileIndex = i },
                            modifier = Modifier.fillMaxSize()
                                .onGloballyPositioned { isTopRow = i == 0 || it.positionInParent().y < 1f }
                                .onKeyEvent { event ->
                                    val key = event.nativeKeyEvent
                                    if (isTopRow && key.action == KeyEvent.ACTION_DOWN && key.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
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

        // A remote user can leave the toolbar open while choosing an action.
        if ((showControlsHud && mv.tileChannels.isNotEmpty()) ||
            (mv.tileChannels.isEmpty() && (budget.allowedLayouts.size > 1 || state.multiViewPresets.isNotEmpty()))
        ) {
            LaunchedEffect(focusToolbar) {
                if (focusToolbar) {
                    toolbarFocus.requestFocus()
                    focusToolbar = false
                }
            }
            CompositionLocalProvider(LocalVideoOverlaySurface provides true) {
            AdaptiveTileLayout("2-split", Modifier.fillMaxSize(), fold) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xD808090C))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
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
                                }.focusGroup().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (budget.allowedLayouts.size > 1) Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0x9E0E1015))
                                    .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(10.dp))
                                    .padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                budget.allowedLayouts.forEach { layoutKey ->
                                    PlexActionPill(
                                        label = friendlyMultiViewLayoutLabel(layoutKey),
                                        selected = mv.layout == layoutKey,
                                        onClick = {
                                            hudTick++
                                            viewModel.setMultiViewLayout(layoutKey)
                                        },
                                    )
                                }
                            }
                            if (mv.tileChannels.isNotEmpty()) {
                                PlexActionPill(
                                    label = stringResource(R.string.multiview_fullscreen),
                                    accentTint = PlexLiveGreen,
                                    onClick = { viewModel.promoteMultiViewTileToFullscreen(mv.focusedTileIndex) },
                                )
                                PlexActionPill(stringResource(R.string.multiview_autofill_sports)) {
                                    hudTick++
                                    viewModel.autoFillMultiView()
                                }
                                PlexActionPill(
                                    label = stringResource(R.string.multiview_choose_channels),
                                    focusRequester = toolbarFocus,
                                    selected = showChannelPicker,
                                    accentTint = PlexGold,
                                    onClick = { showChannelPicker = !showChannelPicker },
                                )
                                PlexActionPill(stringResource(R.string.multiview_replace_channel)) {
                                    swapTargetTileIndex = mv.focusedTileIndex
                                }
                            }
                            if (mv.tileChannels.isNotEmpty() || state.multiViewPresets.isNotEmpty()) {
                                PlexActionPill(
                                    label = if (state.multiViewPresets.isEmpty()) stringResource(R.string.multiview_presets) else stringResource(R.string.multiview_presets_count, state.multiViewPresets.size),
                                    selected = showPresetsDialog,
                                    accentTint = PlexGold,
                                    onClick = {
                                        hudTick++
                                        showPresetsDialog = true
                                    },
                                )
                            }
                            if (mv.tileChannels.isNotEmpty()) {
                                PlexActionPill(stringResource(R.string.multiview_stop), accentTint = PlexRose, onClick = viewModel::releaseMultiViewPlayers)
                            }
                            if (mv.tileChannels.isNotEmpty()) {
                                val maxForLayout = budget.maxTilesForLayout(mv.layout)
                                Text(
                                    pluralStringResource(R.plurals.multiview_tiles_of_max, maxForLayout, mv.tileChannels.size, maxForLayout),
                                    color = Color(0xFFEAE8DE), fontSize = 12.sp,
                                )
                            }
                        }
                        if (mv.statusNotice.isNotBlank()) {
                            Text(mv.statusNotice, color = Color(0xFFF6DCAD), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            }
        }

        if (showPresetsDialog) {
            MultiViewPresetsDialog(
                presets = state.multiViewPresets,
                canSaveCurrent = mv.tileChannels.isNotEmpty(),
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
            Dialog(
                onDismissRequest = { showChannelPicker = false; swapTargetTileIndex = null },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                AdaptiveTileLayout("2-split", Modifier.fillMaxSize(), fold) {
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
                            showChannelPicker = false
                            swapTargetTileIndex = null
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MultiViewGridTile(
    tileIndex: Int,
    channel: ChannelEntity,
    isFocusedTile: Boolean,
    isAudioPlaying: Boolean,
    errorMessage: String?,
    player: ExoPlayer?,
    showPicture: Boolean,
    tileFocusRequester: FocusRequester,
    onFocusTile: () -> Unit,
    onPromoteFullscreen: () -> Unit,
    onRetry: () -> Unit,
    onSwap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dpadFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(6.dp)
    val borderColor = when {
        dpadFocused -> Color(0xFFFFB08E)
        isAudioPlaying -> Color(0xFFE5CB8B)
        isFocusedTile -> Color(0x99FFFFFF)
        else -> PlexBorderSubtle
    }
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
                    onFocusTile()
                    true
                } else {
                    false
                }
            }
            .clickable { onFocusTile() }
    }
    val tileDesc = stringResource(R.string.a11y_multiview_tile, tileIndex + 1, channel.title)
    val audioStateDesc = stringResource(if (isAudioPlaying) R.string.multiview_audio_on else R.string.multiview_muted)
    val openFullscreenDesc = stringResource(R.string.a11y_open_fullscreen, channel.title)
    Box(
        modifier = modifier
            .clip(shape)
            .background(Color.Black)
            .border(if (dpadFocused || isAudioPlaying) 2.dp else 1.dp, borderColor, shape)
            .semantics {
                contentDescription = tileDesc
                stateDescription = audioStateDesc
            }
            .onFocusChanged {
                dpadFocused = it.hasFocus
                if (it.hasFocus) onFocusTile()
            }
            .then(interactiveMod),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val boxRatio = if (maxHeight > 0.dp) maxWidth / maxHeight else (16f / 9f)
            val videoMod = if (boxRatio > (16f / 9f)) {
                Modifier.fillMaxHeight().aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
            } else {
                Modifier.fillMaxWidth().aspectRatio(16f / 9f, matchHeightConstraintsFirst = false)
            }
            ClippedTileVideoSurface(player = player, modifier = videoMod)
            if (!showPicture || errorMessage != null) Box(Modifier.matchParentSize().background(Color.Black))
        }

        if (errorMessage != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xE80D1017))
                    .border(1.dp, PlexRose, RoundedCornerShape(10.dp))
                    .padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.multiview_tile_error, tileIndex + 1, errorMessage), color = Color(0xFFFFB09A), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PlexActionPill(stringResource(R.string.common_retry), selected = true, accentTint = PlexGold, focusRequester = tileFocusRequester, onClick = onRetry)
                    PlexActionPill(stringResource(R.string.multiview_swap), onClick = onSwap)
                }
            }
        }

        Row(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF008090C))))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(channel.title, modifier = Modifier.weight(1f), color = Color.White,
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (isAudioPlaying) PlexMetadataTag(stringResource(R.string.multiview_audio_on), Color(0xFFF6DCAD))
            if (isFocusedTile && errorMessage == null) {
                PlexActionPill(
                    label = stringResource(R.string.multiview_fullscreen),
                    accentTint = PlexLiveGreen,
                    modifier = Modifier.semantics { contentDescription = openFullscreenDesc },
                    onClick = onPromoteFullscreen,
                )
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
    currentLayoutLabel: String,
    currentChannelCount: Int,
    onSaveCurrent: (String) -> Unit,
    onLoadPreset: (MultiViewPresetEntity) -> Unit,
    onDeletePreset: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var presetName by remember { mutableStateOf("") }
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(24L)
        runCatching { closeFocus.requestFocus() }
    }
    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 540.dp) {
        CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(PlexCardSurface)
                    .border(1.dp, PlexCardDivider, RoundedCornerShape(14.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.multiview_presets_title), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    PlexActionPill(stringResource(R.string.common_close), focusRequester = closeFocus, onClick = onDismiss)
                }

                if (canSaveCurrent) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            pluralStringResource(R.plurals.multiview_save_current_layout, currentChannelCount, currentLayoutLabel, currentChannelCount),
                            color = PlexTextMuted,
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
                                label = { Text(stringResource(R.string.multiview_preset_name_label), color = PlexTextMuted, fontSize = 12.sp) },
                                placeholder = { Text(stringResource(R.string.multiview_preset_name_hint), color = PlexTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            PlexActionPill(stringResource(R.string.common_save), selected = true, accentTint = PlexGold) {
                                onSaveCurrent(presetName)
                                presetName = ""
                            }
                        }
                    }
                }

                if (presets.isEmpty()) {
                    Text(
                        stringResource(R.string.multiview_presets_empty),
                        color = PlexTextMuted,
                        fontSize = 13.sp,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(presets, key = { "mvpreset_${it.id}" }) { preset ->
                            val deletePresetDesc = stringResource(R.string.a11y_delete_preset, preset.name)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                PlexDoubleRingCard(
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
                                                color = PlexWhite,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = friendlyMultiViewLayoutLabel(preset.layoutMode),
                                                color = PlexTextMuted,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        PlexMetadataTag(stringResource(R.string.multiview_load_tag), PlexLiveGreen)
                                    }
                                }
                                PlexActionPill(
                                    label = stringResource(R.string.common_delete),
                                    accentTint = PlexRose,
                                    modifier = Modifier.semantics { contentDescription = deletePresetDesc },
                                    onClick = { onDeletePreset(preset.id) },
                                )
                            }
                        }
                    }
                }
            }
        }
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
    val filtered = remember(channels, query) {
        val q = query.trim()
        if (q.isEmpty()) channels.take(150)
        else channels.filter { it.title.contains(q, true) || it.bucket.contains(q, true) }.take(150)
    }

    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.Center) {
        LaunchedEffect(Unit) { cancelFocus.requestFocus() }
        Column(
            modifier = Modifier
                .widthIn(max = 580.dp).fillMaxWidth(if (maxWidth < 500.dp) 1f else 0.94f)
                .heightIn(max = if (maxHeight >= 360.dp) minOf(480.dp, maxHeight * 0.9f) else maxHeight)
                .clip(RoundedCornerShape(12.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(12.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (swapTileIndex != null) {
                        stringResource(R.string.multiview_replace_tile_title, swapTileIndex + 1)
                    } else {
                        stringResource(R.string.multiview_choose_channels)
                    },
                    modifier = Modifier.weight(1f), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                PlexActionPill(stringResource(R.string.common_cancel), focusRequester = cancelFocus, onClick = onDismiss)
            }
            ClubhouseTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.multiview_search_channels_hint), color = PlexTextMuted, fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (filtered.isEmpty()) Text(stringResource(R.string.browse_no_matching_channels), color = PlexTextMuted, fontSize = 14.sp)
            LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(filtered, key = { "mvp_${it.channelId}" }) { ch ->
                    val isSelected = picked.any { it.channelId == ch.channelId }
                    val existingTileIdx = if (swapTileIndex != null) {
                        initialChannels.indexOfFirst { it.channelId == ch.channelId }.takeIf { it >= 0 && it != swapTileIndex }
                    } else null
                    PlexDoubleRingCard(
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
                                Text(ch.title, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(DialbirdStringMappers.localizedBucketLabel(ch.bucket), color = PlexTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (swapTileIndex == null) {
                                val label = stringResource(
                                    when {
                                        isSelected -> R.string.multiview_selected
                                        picked.size >= maxSelectable -> R.string.multiview_limit_reached
                                        else -> R.string.common_add
                                    }
                                )
                                PlexMetadataTag(label, if (isSelected) com.dialbird.app.ui.theme.PlexAccentText else PlexTextMuted)
                            } else if (existingTileIdx != null) {
                                PlexMetadataTag(stringResource(R.string.multiview_tile_number, existingTileIdx + 1), com.dialbird.app.ui.theme.PlexAccentText)
                            }
                        }
                    }
                }
            }
            if (swapTileIndex == null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.multiview_selected_of_max, picked.size, maxSelectable), color = PlexTextMuted, fontSize = 13.sp)
                    PlexActionPill(stringResource(R.string.common_watch), enabled = picked.isNotEmpty(), accentTint = PlexGold,
                        onClick = { onLaunch(picked.toList()) })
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
    val info = flow?.collectAsState(initial = null)?.value
    return info?.displayFeatures?.filterIsInstance<FoldingFeature>()?.firstOrNull { it.isSeparating }
}

@Composable
private fun AdaptiveTileLayout(layoutKey: String, modifier: Modifier, separating: FoldingFeature?, content: @Composable () -> Unit) {
    var origin by remember { mutableStateOf(IntOffset.Zero) }
    Layout(
        content = content,
        modifier = modifier.onGloballyPositioned { coordinates ->
            val point = coordinates.positionInWindow()
            origin = IntOffset(point.x.roundToInt(), point.y.roundToInt())
        },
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
            placeables.forEachIndexed { i, child -> child.placeRelative(regions[i].left, regions[i].top) }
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
