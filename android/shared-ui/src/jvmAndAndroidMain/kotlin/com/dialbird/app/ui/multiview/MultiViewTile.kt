package com.dialbird.app.ui.multiview

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.isDpadUpKey
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.DialbirdSpeakerGlyph
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.PlatformVideoSurface
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource

private val MvTileShapeTv = RectangleShape
private val MvTileShapeHandheld = RoundedCornerShape(6.dp)
private val MvAudioPillShape = RoundedCornerShape(5.dp)
private val MvIndexBadgeShape = RoundedCornerShape(4.dp)
private val MvErrorCardShape = RoundedCornerShape(10.dp)
private val ModernTileScrim = Brush.verticalGradient(
    listOf(
        Color.Transparent,
        CinemaGlassDarkPalette.overlayScrim.copy(alpha = 0.75f),
        CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.98f),
    ),
)

internal data class TileVideoVisualState(
    val showPicture: Boolean,
    val displayAspectRatio: Float,
)

internal data class TileSurfaceConfig(
    val mountSurface: Boolean,
    val useTextureView: Boolean,
    val isOverlaySurface: Boolean,
)

internal fun extractTileVideoVisualState(
    slots: Map<Int, PlayerSlotState>,
    tileIndex: Int,
    channelId: String,
): TileVideoVisualState {
    val slotState = slots[tileIndex]
    val showPicture = slotState != null &&
        slotState.firstFrameRendered &&
        slotState.status != SlotPlaybackStatus.ERROR &&
        slotState.channelId == channelId
    val dar = (slotState?.displayAspectRatio ?: (16f / 9f)).coerceIn(0.4f, 3.2f)
    return TileVideoVisualState(showPicture = showPicture, displayAspectRatio = dar)
}

/**
 * Contract synchronized with `AndroidVideoSurfaces.kt` (`P0-08` / `UI-PB-P1-2`):
 * - On TV, ALL layouts (including PiP) use `SurfaceView` (`useTextureView = false`) so `1+3 -> PiP`
 *   never switches a live HW decoder from `SurfaceView` to `TextureView`.
 * - ONLY the PiP inset tile (`isPipSecondary`) sets `isOverlaySurface = true` (triggering pre-attach
 *   `SurfaceView.setZOrderMediaOverlay(true)` in `AndroidVideoSurfaces.kt`). Primary and non-PiP
 *   zoomed tiles stay `isOverlaySurface = false` (zero surface recreation on zoom).
 * - In PiP zoom (`pipPair && isZoomedOutHidden`), unmounting the hidden inset surface avoids both
 *   offscreen TextureView GPU uploads on handhelds and `setZOrderMediaOverlay(true)` punch-through on TV.
 * - In non-PiP zoom (`!pipPair && isZoomedOutHidden`), the surface remains mounted via `movableContentOf`
 *   at 0x0 with `isOverlaySurface = false` so un-zooming incurs zero surface teardown/rebuffer.
 */
internal fun resolveTileSurfaceConfig(
    isTv: Boolean,
    pipPair: Boolean,
    isPipSecondary: Boolean,
    isZoomedOutHidden: Boolean,
): TileSurfaceConfig = TileSurfaceConfig(
    mountSurface = !(pipPair && isZoomedOutHidden),
    useTextureView = !isTv,
    isOverlaySurface = isPipSecondary,
)

/** The inset sits inside the main tile, so spatial focus search cannot reliably reach it. */
internal fun Modifier.pipPeerNavigation(peer: FocusRequester?, hasErrorActions: Boolean): Modifier {
    if (peer == null) return this
    return onKeyEvent { event ->
        // Keep Up for the toolbar and horizontal keys for the Retry / Swap actions.
        val move = event.isDpadDownKey() || (!hasErrorActions && (event.isDpadLeftKey() || event.isDpadRightKey()))
        if (!move) return@onKeyEvent false
        val repeats = event.dialbirdRepeatCount // Desktop also tracks releases to re-arm the same key.
        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
        if (repeats == 0) peer.requestFocusSafely()
        true
    }
}

/**
 * Isolated leaf composable subscribing solely to per-tile visual state (`showPicture` & `displayAspectRatio`)
 * so high-frequency `PlaybackEngine.slots` updates never recompose `MultiViewScreen` or tile chrome (`UI-PB-P1-1`),
 * while preserving the underlying `PlatformVideoSurface` across non-PiP zoom via `movableContentOf` (`UI-PB-P1-2`).
 */
@Composable
private fun MultiViewTileVideoSurface(
    playbackEngine: PlaybackEngine,
    tileIndex: Int,
    channelId: String,
    surfaceConfig: TileSurfaceConfig,
    hasError: Boolean,
    isZoomedOutHidden: Boolean,
    modifier: Modifier = Modifier,
) {
    val initialVisualState = remember(playbackEngine, tileIndex, channelId) {
        extractTileVideoVisualState(playbackEngine.slots.value, tileIndex, channelId)
    }
    val visualState by remember(playbackEngine, tileIndex, channelId) {
        playbackEngine.slots
            .map { slots -> extractTileVideoVisualState(slots, tileIndex, channelId) }
            .distinctUntilChanged()
    }.collectAsStateMultiplatform(initial = initialVisualState)

    val movableSurface = remember(tileIndex) {
        movableContentOf<Boolean, Boolean, Modifier> { useTextureView, isOverlaySurface, videoMod ->
            PlatformVideoSurface(
                slotId = tileIndex,
                aspectMode = VideoAspectMode.FIT,
                useTextureView = useTextureView,
                isOverlaySurface = isOverlaySurface,
                modifier = videoMod,
            )
        }
    }

    if (!surfaceConfig.mountSurface) return

    val safeDar = visualState.displayAspectRatio
    // The fitted inset may be narrower or shorter than the tile. Keep the
    // primary video out of its bars even after the first-frame veil is lifted.
    val backing = if (surfaceConfig.isOverlaySurface) modifier.background(Color.Black) else modifier
    BoxWithConstraints(modifier = backing, contentAlignment = Alignment.Center) {
        val videoMod = if (isZoomedOutHidden) {
            Modifier.fillMaxSize()
        } else {
            val boxRatio = if (maxHeight > 0.dp) maxWidth / maxHeight else safeDar
            if (boxRatio > safeDar) {
                Modifier.fillMaxHeight().aspectRatio(safeDar, matchHeightConstraintsFirst = true)
            } else {
                Modifier.fillMaxWidth().aspectRatio(safeDar, matchHeightConstraintsFirst = false)
            }
        }
        movableSurface(surfaceConfig.useTextureView, surfaceConfig.isOverlaySurface, videoMod)
        if (!visualState.showPicture || hasError || isZoomedOutHidden) {
            Box(Modifier.matchParentSize().background(Color.Black))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MultiViewGridTile(
    playbackEngine: PlaybackEngine,
    tileIndex: Int,
    channel: ChannelEntity,
    displayTitle: String = channel.title,
    isFocusedTile: Boolean,
    isAudioPlaying: Boolean,
    pipPair: Boolean = false,
    isPipSecondary: Boolean = false,
    isZoomedOutHidden: Boolean = false,
    errorMessage: String?,
    overlayStartInset: Dp = 0.dp,
    overlayEndInset: Dp = 0.dp,
    overlayBottomInset: Dp = 0.dp,
    tileChromeVisible: Boolean = true,
    showHudInlineFullscreen: Boolean = true,
    compactBadge: Boolean = false,
    tileFocusRequester: FocusRequester,
    onFocusTile: () -> Unit,
    onPromoteFullscreen: () -> Unit,
    onRetry: () -> Unit,
    onSwap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isTv = LocalIsTvDevice.current
    val palette = LocalDialbirdColors.current
    val speakerFill = palette.accent
    val speakerInk = palette.onAccent
    var dpadFocused by remember { mutableStateOf(false) }
    val shape = if (isTv) MvTileShapeTv else MvTileShapeHandheld
    val cornerDp = if (isTv) 0.dp else 6.dp
    // Keep the outer keyboard focus stroke independent of the selected audio source.
    val showFocus = dpadFocused && (tileChromeVisible || errorMessage != null)
    val borderColor = if (showFocus) Color.White else CinemaGlassDarkPalette.overlayScrimStrong.copy(alpha = 0.80f)
    val borderWidthDp = if (showFocus) 3.dp else 1.dp
    val surfaceConfig = resolveTileSurfaceConfig(
        isTv = isTv,
        pipPair = pipPair,
        isPipSecondary = isPipSecondary,
        isZoomedOutHidden = isZoomedOutHidden,
    )
    // Draw the focus ring inside the measured tile, including at screen and hinge edges.
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    val desktop = PlatformSystemInfo.sdkInt == 0 && !isTv
    val interactiveMod = if (errorMessage != null || isZoomedOutHidden) {
        Modifier
    } else {
        val handleConfirm: (KeyEvent) -> Boolean = { ev ->
            if (!isConfirmKey(ev.key)) {
                false
            } else {
                val repeats = ev.dialbirdRepeatCount
                if (ev.type == KeyEventType.KeyDown && repeats == 0) {
                    if (isFocusedTile) onPromoteFullscreen() else onFocusTile()
                    true
                } else {
                    desktop
                }
            }
        }
        // On desktop, handle Enter before clickable translates it into a tile click.
        val keyInput = if (desktop) Modifier.onPreviewKeyEvent(handleConfirm) else Modifier.onKeyEvent(handleConfirm)
        Modifier
            .focusRequester(tileFocusRequester)
            .then(keyInput)
            .clickable(
                interactionSource = interactionSource,
                indication = indication,
            ) {
                // Desktop can focus on mouse-down and reveal the toolbar before mouse-up.
                // A tile click always selects audio there. Fullscreen has its own controls.
                if (desktop || (!isTv && showHudInlineFullscreen) || !isFocusedTile) {
                    onFocusTile()
                } else {
                    onPromoteFullscreen()
                }
            }
    }
    val tileDesc = stringResource(Res.string.a11y_multiview_tile, tileIndex + 1, displayTitle)
    val audioStateDesc = stringResource(if (isAudioPlaying) Res.string.multiview_audio_on else Res.string.multiview_muted)
    val openFullscreenDesc = stringResource(Res.string.a11y_open_fullscreen, displayTitle)
    Box(
        modifier = modifier
            .zIndex(if (dpadFocused) 1f else 0f)
            .then(if (isZoomedOutHidden) Modifier.clearAndSetSemantics { } else Modifier)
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
                val audioStroke = if (isAudioPlaying) Stroke(width = (if (tileChromeVisible) 2.dp else 1.dp).toPx()) else null
                val audioTint = if (tileChromeVisible) speakerFill else speakerFill.copy(alpha = 0.30f)
                val audioInset = sw + (if (showFocus) innerSw else 0f) + (audioStroke?.width ?: 0f) / 2f
                val audioOrigin = Offset(audioInset, audioInset)
                val audioBounds = Size((size.width - 2 * audioInset).coerceAtLeast(0f), (size.height - 2 * audioInset).coerceAtLeast(0f))
                val audioCr = CornerRadius((cornerPx - audioInset).coerceAtLeast(0f))
                onDrawWithContent {
                    drawContent()
                    if (!isZoomedOutHidden) {
                        if (showFocus) {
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
                        if (audioStroke != null && audioBounds.width > 0f && audioBounds.height > 0f) {
                            drawRoundRect(audioTint, audioOrigin, audioBounds, audioCr, style = audioStroke)
                        }
                    }
                }
            }
            .semantics {
                if (!isZoomedOutHidden) {
                    contentDescription = tileDesc
                    stateDescription = audioStateDesc
                }
            }
            .onFocusChanged {
                // Moving into the inline Fullscreen button must not reveal the HUD and hide that button.
                val inlineButtonFocused = desktop && errorMessage == null && it.hasFocus && !it.isFocused
                dpadFocused = it.hasFocus
                if (it.hasFocus && !inlineButtonFocused) {
                    onFocusTile()
                }
            }
            .then(interactiveMod),
    ) {
        MultiViewTileVideoSurface(
            playbackEngine = playbackEngine,
            tileIndex = tileIndex,
            channelId = channel.channelId,
            surfaceConfig = surfaceConfig,
            hasError = errorMessage != null,
            isZoomedOutHidden = isZoomedOutHidden,
            modifier = Modifier.fillMaxSize(),
        )

        if (errorMessage != null && !isZoomedOutHidden) {
            val errorLabel = stringResource(Res.string.multiview_tile_error, tileIndex + 1, errorMessage)
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val scale = LocalDensity.current.fontScale
                if (isPipSecondary || maxWidth < 300.dp * scale || maxHeight < 240.dp * scale) {
                    // Keep a single entry point inside a small tile. Neither action is constrained
                    // by a 108 x 61 dp inset or the narrow rail of a portrait 1+3 layout.
                    var expanded by remember(channel.channelId, errorMessage) { mutableStateOf(false) }
                    RestoreFocusOnOverlayDismiss(
                        overlayOpen = expanded,
                        restoreTarget = tileFocusRequester,
                        enabled = LocalIsTvDevice.current,
                    )
                    Box(
                        Modifier.fillMaxSize()
                            .background(CinemaGlassDarkPalette.overlayPanel)
                            .border(1.dp, DialbirdRose, MvErrorCardShape)
                            .focusRequester(tileFocusRequester)
                            .semantics { contentDescription = errorLabel }
                            .clickable(role = Role.Button) { expanded = true }
                            .padding(4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            errorLabel, color = CinemaGlassDarkPalette.overlayErrorText,
                            fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (expanded) {
                        val retryFocus = remember { FocusRequester() }
                        AdaptiveDialogScaffold(
                            title = displayTitle,
                            onDismissRequest = { expanded = false },
                            maxWidth = 420.dp,
                            initialFocusRequester = retryFocus,
                        ) {
                            Column(
                                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(errorLabel, color = CinemaGlassDarkPalette.overlayErrorText, fontSize = 14.sp)
                                DialbirdActionPill(
                                    stringResource(Res.string.common_retry), selected = true,
                                    accentTint = DialbirdGold, focusRequester = retryFocus,
                                    onClick = { expanded = false; onRetry() },
                                )
                                DialbirdActionPill(stringResource(Res.string.multiview_swap), onClick = {
                                    expanded = false
                                    onSwap()
                                })
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.padding(8.dp).clip(MvErrorCardShape)
                            .background(CinemaGlassDarkPalette.overlayPanel)
                            .border(1.dp, DialbirdRose, MvErrorCardShape)
                            .padding(10.dp).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            errorLabel, color = CinemaGlassDarkPalette.overlayErrorText,
                            fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            maxLines = 3, overflow = TextOverflow.Ellipsis,
                        )
                        val swapFocus = remember { FocusRequester() }
                        DialbirdActionPill(
                            stringResource(Res.string.common_retry), selected = true,
                            modifier = Modifier.onPreviewKeyEvent { event ->
                                event.type == KeyEventType.KeyDown && event.isDpadDownKey() &&
                                    swapFocus.requestFocusSafely()
                            },
                            accentTint = DialbirdGold, focusRequester = tileFocusRequester, onClick = onRetry,
                        )
                        // Up from Swap reaches Retry before the tile's parent can open the HUD.
                        Box(Modifier.onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.isDpadUpKey()) {
                                tileFocusRequester.requestFocusSafely()
                                true
                            } else false
                        }) {
                            DialbirdActionPill(
                                stringResource(Res.string.multiview_swap), focusRequester = swapFocus, onClick = onSwap,
                            )
                        }
                    }
                }
            }
        }

        // UI-P0-09: Keep inline Fullscreen pill strictly for touch devices so TV D-pad never bounces into a nested pill.
        // Anchored TopEnd (and hidden while top HUD already shows Fullscreen) so the bottom scorebug strip stays slim on 2x2 phones.
        if (tileChromeVisible && !isTv && !isZoomedOutHidden && isFocusedTile && errorMessage == null && showHudInlineFullscreen) {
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

        if (tileChromeVisible && !isZoomedOutHidden && errorMessage == null) {
            Row(
                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .background(ModernTileScrim)
                    .padding(
                        start = 10.dp + overlayStartInset,
                        end = 10.dp + overlayEndInset,
                        top = 10.dp,
                        bottom = 8.dp + overlayBottomInset,
                    ),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Keep the title and speaker glyph in narrow tiles. The tile index is also announced.
                val pipActive = isAudioPlaying || isFocusedTile
                if (!compactBadge) Box(
                    modifier = Modifier
                        .clip(MvIndexBadgeShape)
                        .background(if (pipActive) palette.overlayCard else palette.overlayScrim.copy(alpha = 0.67f))
                        .border(
                            1.dp,
                            if (isAudioPlaying) DialbirdAccentText.copy(alpha = 0.78f) else palette.overlayBorder.copy(alpha = 0.40f),
                            MvIndexBadgeShape,
                        )
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${tileIndex + 1}",
                        color = if (isAudioPlaying) DialbirdAccentText else CinemaGlassDarkPalette.pillTextIdle,
                        style = TabularTextStyle,
                        fontSize = if (isTv) 12.sp else 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = displayTitle,
                    modifier = Modifier.weight(1f),
                    color = when {
                        isAudioPlaying || isFocusedTile -> palette.overlayText
                        else -> palette.overlayText.copy(alpha = 0.80f)
                    },
                    fontSize = if (isTv && !isPipSecondary) 15.sp else 13.sp,
                    fontWeight = if (isAudioPlaying || isFocusedTile) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isAudioPlaying) {
                    // UI-P2-07: Crisp Compose speaker vector inside dark-tinted badge for immediate 10-foot recognition.
                    Row(
                        modifier = Modifier
                            .clip(MvAudioPillShape)
                            .background(speakerFill)
                            .border(1.dp, DialbirdAccentText.copy(alpha = 0.78f), MvAudioPillShape)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DialbirdSpeakerGlyph(tint = speakerInk, size = if (isTv) 14.dp else 12.dp)
                        if (!compactBadge) Text(
                            text = stringResource(Res.string.multiview_audio_on),
                            color = speakerInk,
                            fontSize = if (isTv) 12.sp else 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
