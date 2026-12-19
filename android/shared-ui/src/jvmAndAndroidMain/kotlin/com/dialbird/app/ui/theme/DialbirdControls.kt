package com.dialbird.app.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.DialbirdNavPolicy
import com.dialbird.app.ui.DialbirdSyncStatusGlyph
import com.dialbird.app.ui.LocalCastUiSlot
import com.dialbird.app.ui.LocalShowCastPicker
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdIsLongPress
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.dialbirdSecondaryClick
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.isInfoKey
import com.dialbird.app.ui.isMenuKey
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

private val EmptySyncStatusFlow: StateFlow<String> = MutableStateFlow("")

@Composable
private fun SyncStatusSubtitle(
    syncStatusTextFlow: StateFlow<String>,
    isSyncing: Boolean,
    hasError: Boolean,
    hasEnabledSources: Boolean,
    hasLoadedCatalog: Boolean,
    compactLandscape: Boolean,
    onOpenSources: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val statusColor = when {
        isSyncing -> DialbirdAccentText
        hasError -> DialbirdRose
        hasEnabledSources -> DialbirdLiveGreen
        else -> DialbirdTextSubtle
    }
    val syncStatusText by syncStatusTextFlow.collectAsStateMultiplatform()
    val statusLabel = syncStatusText.ifBlank {
        stringResource(
            if (hasLoadedCatalog) Res.string.common_no_sources_configured
            else Res.string.guide_loading_channels_title,
        )
    }
    val statusStateDesc = when {
        isSyncing -> stringResource(Res.string.a11y_sync_status_syncing, statusLabel)
        hasError -> stringResource(Res.string.a11y_sync_status_error, statusLabel)
        hasEnabledSources -> stringResource(Res.string.a11y_sync_status_ready, statusLabel)
        else -> statusLabel
    }
    val canTapError = hasError && !isSyncing && onOpenSources != null
    val clickModifier = if (canTapError) {
        modifier
            .clip(DialbirdShapeBadge)
            .clickable(onClick = onOpenSources!!)
            .padding(horizontal = 4.dp, vertical = 2.dp)
    } else {
        modifier
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compactLandscape) 4.dp else 6.dp),
        modifier = clickModifier.semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
            contentDescription = statusStateDesc
        },
    ) {
        DialbirdSyncStatusGlyph(
            isSyncing = isSyncing,
            hasError = hasError,
            hasEnabledSources = hasEnabledSources,
            tint = statusColor,
            size = 9.dp,
        )
        Text(
            text = statusLabel,
            color = if (hasError && !isSyncing) DialbirdRose else DialbirdTextMuted,
            fontSize = if (compactLandscape) 11.sp else 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun DialbirdTopUtilityRow(
    state: MainUiState,
    syncStatusTextFlow: StateFlow<String> = EmptySyncStatusFlow,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
    compactLandscape: Boolean = false,
    showMenuButton: Boolean = false,
    onToggleMenu: () -> Unit = {},
    onRefresh: () -> Unit,
    refreshFocusRequester: FocusRequester? = null,
    onOpenProfilePicker: (() -> Unit)? = null,
    onOpenSources: (() -> Unit)? = null,
    effectiveSection: NavSection = state.activeSection,
) {
    val enabledSources = state.sources.count { it.enabled }
    val error = state.sources.any { it.enabled && it.lastSyncError.isNotBlank() }
    val activeLocale = rememberActiveDialbirdLocale()
    val sectionTitleFont = if (DialbirdLocales.needsSystemFont(activeLocale)) {
        FontFamily.Default
    } else {
        LocalDialbirdSansFontFamily.current
    }
    val sectionTitleRes = DialbirdNavPolicy.navLabelRes(effectiveSection, state.enabledModules)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = if (compactLandscape) 40.dp else 48.dp),
        horizontalArrangement = Arrangement.spacedBy(if (isPhoneCompact || compactLandscape) 8.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!compactLandscape && isPhoneCompact) PlayBird(Modifier.size(29.dp))
        if (showMenuButton) DialbirdActionPill(stringResource(Res.string.common_menu), maxLines = 1, onClick = onToggleMenu)
        if (compactLandscape) {
            // UI-P1-02: Slim single-line utility bar in short landscape windows keeping title, status, Sync, and Cast.
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(sectionTitleRes),
                    fontFamily = sectionTitleFont,
                    color = DialbirdWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                SyncStatusSubtitle(
                    syncStatusTextFlow = syncStatusTextFlow,
                    isSyncing = state.isSyncing,
                    hasError = error,
                    hasEnabledSources = enabledSources > 0,
                    hasLoadedCatalog = state.hasLoadedCatalog,
                    compactLandscape = true,
                    onOpenSources = onOpenSources,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        } else {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(sectionTitleRes),
                    fontFamily = sectionTitleFont,
                    color = DialbirdWhite,
                    fontSize = if (isPhoneCompact) 21.sp else 23.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                SyncStatusSubtitle(
                    syncStatusTextFlow = syncStatusTextFlow,
                    isSyncing = state.isSyncing,
                    hasError = error,
                    hasEnabledSources = enabledSources > 0,
                    hasLoadedCatalog = state.hasLoadedCatalog,
                    compactLandscape = false,
                    onOpenSources = onOpenSources,
                )
            }
        }
        if (enabledSources > 0 && effectiveSection != NavSection.SETTINGS && effectiveSection != NavSection.SPORTS) {
            DialbirdActionPill(
                label = when {
                    state.isSyncing -> stringResource(Res.string.common_syncing)
                    isPhoneCompact || compactLandscape -> stringResource(Res.string.common_sync)
                    else -> stringResource(Res.string.common_sync_now)
                },
                maxLines = 1,
                enabled = !state.isSyncing,
                focusRequester = refreshFocusRequester,
                onClick = onRefresh,
            )
        }
        val showCastPicker = LocalShowCastPicker.current
        val castUiSlot = LocalCastUiSlot.current
        if (!state.isTvDevice && state.cast.isSupported && showCastPicker != null && castUiSlot != null) {
            castUiSlot.ToolbarBadge(
                castState = state.cast,
                onClick = showCastPicker,
                modifier = Modifier,
            )
        }
        if (onOpenProfilePicker != null && state.profiles.size > 1) {
            DialbirdActionPill(
                label = if (state.activeProfile.isKidsProfile) {
                    "${state.activeProfile.name} · ${stringResource(Res.string.profiles_kids_badge)}"
                } else {
                    state.activeProfile.name
                },
                selected = state.activeProfile.isKidsProfile,
                accentTint = if (state.activeProfile.isKidsProfile) DialbirdLiveGreen else DialbirdGold,
                maxLines = 1,
                onClick = onOpenProfilePicker,
            )
        }
        if (!compactLandscape && (!isPhoneCompact || !state.useDeviceLocalTimezone)) {
            HeaderClock(activeTimeZone, state.use24HourTime)
        }
    }
}

@Composable
private fun HeaderClock(timeZone: TimeZone, use24Hour: Boolean) {
    val activeLocale = rememberActiveDialbirdLocale()
    val now = LocalMinuteClockEpoch.current
    val palette = LocalDialbirdColors.current
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(palette.card)
            .border(1.dp, palette.cardDivider, CircleShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            formatEpochMsInZone(now, timeZone, use24Hour, activeLocale),
            color = DialbirdTextMuted,
            style = TabularTextStyle,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

// Keep the full 48dp input target outside while clipping the visual pill and press ripple cleanly inside.
private fun Modifier.controlSurface(
    fill: Color,
    outline: Color,
    focused: Boolean,
    innerGapColor: Color? = null,
    innerBorderColor: Color? = null,
    strokeWidth: Dp = if (focused) CinemaTokens.FocusWidthTv else CinemaTokens.BorderWidthHairline,
): Modifier = drawWithCache {
    val sw = strokeWidth.toPx()
    val stroke = Stroke(width = sw)
    val half = sw / 2f
    val origin = Offset(half, half)
    val bounds = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
    val baseRadiusPx = CinemaTokens.RadiusControl.toPx()
    val radius = CornerRadius((baseRadiusPx - half).coerceAtLeast(0f))
    val gapStrokeWidth = CinemaTokens.FocusGap.toPx()
    val gapInset = sw + gapStrokeWidth / 2f
    val gapOrigin = Offset(gapInset, gapInset)
    val gapBounds = Size(
        (size.width - gapInset * 2f).coerceAtLeast(0f),
        (size.height - gapInset * 2f).coerceAtLeast(0f),
    )
    val gapRadius = CornerRadius((baseRadiusPx - gapInset).coerceAtLeast(0f))
    val gapStroke = Stroke(width = gapStrokeWidth)
    val innerBorderSw = CinemaTokens.BorderWidthHairline.toPx()
    val innerBorderInset = sw + gapStrokeWidth + innerBorderSw / 2f
    val innerBorderOrigin = Offset(innerBorderInset, innerBorderInset)
    val innerBorderBounds = Size(
        (size.width - innerBorderInset * 2f).coerceAtLeast(0f),
        (size.height - innerBorderInset * 2f).coerceAtLeast(0f),
    )
    val innerBorderRadius = CornerRadius((baseRadiusPx - innerBorderInset).coerceAtLeast(0f))
    val innerBorderStroke = Stroke(width = innerBorderSw)
    onDrawBehind {
        drawRoundRect(fill, origin, bounds, radius)
        if (innerGapColor != null && focused) {
            drawRoundRect(innerGapColor, gapOrigin, gapBounds, gapRadius, style = gapStroke)
        }
        if (innerBorderColor != null && focused) {
            drawRoundRect(innerBorderColor, innerBorderOrigin, innerBorderBounds, innerBorderRadius, style = innerBorderStroke)
        }
        drawRoundRect(outline, origin, bounds, radius, style = stroke)
    }
}

@Composable
fun DialbirdActionPill(
    label: String,
    selected: Boolean = false,
    accentTint: Color? = null,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onPillFocusChanged: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    selectable: Boolean = false,
    role: Role? = null,
    maxLines: Int = 2,
    contentDescription: String? = null,
    leadingIcon: (@Composable (Color) -> Unit)? = null,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val effectivePalette = if (onDarkVideo && !palette.isDark) CinemaGlassDarkPalette else palette
    val resolvedAccentTint = if (onDarkVideo && !palette.isDark && accentTint != null) {
        when (accentTint) {
            palette.accent -> effectivePalette.accent
            palette.accentText -> effectivePalette.accentText
            palette.liveGreen -> effectivePalette.liveGreen
            palette.error -> effectivePalette.error
            palette.warning -> effectivePalette.warning
            else -> accentTint
        }
    } else {
        accentTint
    }
    val accent = resolvedAccentTint ?: effectivePalette.accent
    val hasSemanticTint = resolvedAccentTint != null && resolvedAccentTint != effectivePalette.accent
    val bg = when {
        !enabled -> if (onDarkVideo) effectivePalette.overlayPillIdle.copy(alpha = 0.55f) else palette.pillIdle.copy(alpha = 0.72f)
        selected -> accent
        hasSemanticTint -> accent.copy(
            alpha = when {
                isFocused && onDarkVideo -> 0.26f
                isFocused -> 0.22f
                onDarkVideo -> 0.18f
                else -> 0.12f
            },
        )
        isFocused -> if (onDarkVideo) effectivePalette.overlayCardFocused else palette.cardFocused
        else -> if (onDarkVideo) effectivePalette.overlayPillIdle else palette.pillIdle
    }
    val borderColor = when {
        !enabled -> if (onDarkVideo) effectivePalette.overlayBorder.copy(alpha = 0.6f) else palette.cardDivider.copy(alpha = 0.75f)
        isFocused -> effectivePalette.focusRing
        selected -> accent.copy(alpha = 0.9f)
        hasSemanticTint -> accent.copy(alpha = 0.85f)
        else -> if (onDarkVideo) effectivePalette.overlayBorder else palette.borderSubtle
    }
    val strokeWidth = when {
        isFocused -> CinemaTokens.FocusWidthTv
        enabled && hasSemanticTint && !selected -> CinemaTokens.BorderWidthSemantic
        else -> CinemaTokens.BorderWidthHairline
    }
    // VP1-02 / UX-01: Dark semantic fills (luminance <= 0.177f) require white ink for WCAG AA contrast.
    val selectedFg = if (accent.luminance() > 0.177f) {
        if (accent == effectivePalette.accent && effectivePalette.onAccent.luminance() <= 0.177f) effectivePalette.onAccent else CinemaGlassDarkPalette.onAccent
    } else {
        Color.White
    }
    // C01: Non-selected semantic pills (e.g. Delete/error, warning, liveGreen) always use high-contrast
    // primary ink over subtle tints with a strong semantic border so focused/pressed states stay well above 4.5:1.
    val textColor = when {
        !enabled -> if (onDarkVideo) effectivePalette.overlayTextMuted.copy(alpha = 0.72f) else palette.textSubtle
        selected -> selectedFg
        hasSemanticTint -> if (onDarkVideo) effectivePalette.overlayText else palette.textPrimary
        isFocused -> if (onDarkVideo) effectivePalette.overlayText else palette.textPrimary
        else -> if (onDarkVideo) effectivePalette.overlayText else palette.pillTextIdle
    }
    val innerGapColor = if (enabled && isFocused && (selected || hasSemanticTint)) {
        if (onDarkVideo) effectivePalette.overlayCard else palette.canvas
    } else null
    val innerSemanticBorder = if (enabled && isFocused && hasSemanticTint && !selected) {
        accent.copy(alpha = 0.9f)
    } else null
    val baseMod = if (focusRequester != null) modifier.focusRequester(focusRequester) else modifier
    val isSelectable = selectable || role == Role.Tab || role == Role.RadioButton
    val resolvedRole = role ?: if (isSelectable) Role.RadioButton else Role.Button
    val interactionSource = remember { MutableInteractionSource() }
    val interactionMod = if (isSelectable) {
        Modifier.selectable(
            selected = selected,
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = resolvedRole,
            onClick = onClick,
        )
    } else {
        Modifier.clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = resolvedRole,
            onClick = onClick,
        )
    }
    val contentDescMod = if (contentDescription != null) {
        Modifier.clearAndSetSemantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    Box(
        modifier = baseMod
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .onFocusChanged {
                isFocused = it.hasFocus
                onPillFocusChanged?.invoke(it.hasFocus)
            }
            .then(interactionMod)
            .padding(vertical = 3.dp)
            .clip(DialbirdShapeControl)
            .controlSurface(bg, borderColor, isFocused, innerGapColor, innerSemanticBorder, strokeWidth)
            .indication(interactionSource, LocalIndication.current)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = contentDescMod,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isSelectable && selected) {
                DialbirdCheckGlyph(tint = textColor, size = 12.dp)
            }
            if (leadingIcon != null) {
                leadingIcon(textColor)
            }
            if (label.isNotEmpty()) {
                Text(
                    text = label,
                    color = textColor,
                    fontSize = 13.sp,
                    fontWeight = if (isFocused || selected) FontWeight.Bold else FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun DialbirdMetadataTag(text: String, tint: Color = DialbirdTextMuted) {
    val isTv = LocalIsTvDevice.current
    val isDark = LocalDialbirdColors.current.isDark || LocalVideoOverlaySurface.current
    val fillAlpha = if (isDark) 0.13f else 0.09f
    Box(
        modifier = Modifier
            .drawWithCache {
                val sw = CinemaTokens.BorderWidthHairline.toPx()
                val half = sw / 2f
                val r = CinemaTokens.RadiusTag.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val fill = tint.copy(alpha = fillAlpha)
                val outline = tint.copy(alpha = 0.45f)
                onDrawBehind {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawRoundRect(outline, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = tint,
            fontSize = if (isTv) 12.sp else 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.25.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private class CardKeyHoldState {
    var okDownArmed: Boolean = false
    var longPressConsumed: Boolean = false
    var menuKeyArmed: Boolean = false
    var longPressJob: Job? = null

    fun reset() {
        longPressJob?.cancel()
        longPressJob = null
        okDownArmed = false
        longPressConsumed = false
        menuKeyArmed = false
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DialbirdDoubleRingCard(
    modifier: Modifier = Modifier,
    onFocused: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    onClick: () -> Unit,
    content: @Composable (focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var selfFocused by remember { mutableStateOf(false) }
    var hasEverFocused by remember { mutableStateOf(false) }
    val keyHold = remember { CardKeyHoldState() }
    val scope = rememberCoroutineScope()
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current

    DisposableEffect(Unit) {
        onDispose { keyHold.reset() }
    }

    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val motionEnabled = rememberMotionEnabled()
    val isTv = LocalIsTvDevice.current
    val scaleAnim = remember(hasEverFocused) { if (hasEverFocused) Animatable(1f) else null }
    if (scaleAnim != null) {
        val targetScale = if (focused && motionEnabled && !onDarkVideo) {
            if (isTv) CinemaTokens.FOCUS_SCALE_ARTWORK else CinemaTokens.FOCUS_SCALE_COMPACT
        } else 1f
        LaunchedEffect(targetScale) {
            if (scaleAnim.value != targetScale) {
                scaleAnim.animateTo(targetScale, tween(durationMillis = CinemaTokens.FOCUS_TRANSITION_MS, easing = FastOutSlowInEasing))
            }
        }
    }
    val effectivePalette = if (onDarkVideo && !palette.isDark) CinemaGlassDarkPalette else palette
    val cardBg = if (onDarkVideo) {
        if (focused) effectivePalette.overlayCardFocused else effectivePalette.overlayCard
    } else {
        if (focused) palette.cardFocused else palette.card
    }
    val innerBorder = if (isTv) {
        Color.Transparent
    } else if (onDarkVideo) {
        if (focused) effectivePalette.overlayText.copy(alpha = 0.28f) else effectivePalette.overlayBorder
    } else {
        if (focused) palette.accentText.copy(alpha = 0.50f) else palette.cardDivider
    }

    val resolvedLongClickLabel = if (onLongClick != null) {
        longClickLabel?.takeIf { it.isNotBlank() }
    } else null

    // Keep the modifier chain structurally invariant across focus transitions so Compose never
    // detaches the active FocusTargetNode (which would drop TV D-pad focus back to the top tab bar).
    Box(
        modifier = modifier
            .graphicsLayer {
                val s = scaleAnim?.value ?: 1f
                scaleX = s
                scaleY = s
            }
            .then(
                if (onLongClick != null && resolvedLongClickLabel != null) {
                    Modifier.semantics {
                        customActions = listOf(
                            CustomAccessibilityAction(resolvedLongClickLabel) {
                                currentOnLongClick?.invoke()
                                true
                            },
                        )
                    }
                } else {
                    Modifier
                }
            )
            .drawWithCache {
                val outerSw = if (isTv) CinemaTokens.FocusWidthTv.toPx() else CinemaTokens.FocusWidthCompact.toPx()
                val outerHalf = outerSw / 2f
                val outerR = CinemaTokens.RadiusCardOuter.toPx()
                val outerCr = CornerRadius((outerR - outerHalf).coerceAtLeast(0f))
                val outerSize = Size((size.width - outerSw).coerceAtLeast(0f), (size.height - outerSw).coerceAtLeast(0f))
                val outerStroke = Stroke(width = outerSw)
                val ringColor = effectivePalette.focusRing
                onDrawBehind {
                    if (focused) {
                        drawRoundRect(ringColor, Offset(outerHalf, outerHalf), outerSize, outerCr, style = outerStroke)
                    }
                }
            }
            .padding(CinemaTokens.CardRingPadding)
            .drawWithCache {
                val sw = CinemaTokens.BorderWidthHairline.toPx()
                val half = sw / 2f
                val r = CinemaTokens.RadiusGuideCell.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRoundRect(cardBg, cornerRadius = cr)
                    drawRoundRect(innerBorder, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .clip(DialbirdShapeGuideCell)
            .onFocusChanged {
                focused = it.hasFocus
                selfFocused = it.isFocused
                if (it.hasFocus) {
                    if (!hasEverFocused) hasEverFocused = true
                    onFocused()
                }
                if (!it.isFocused) {
                    keyHold.reset()
                }
            }
            .onPreviewKeyEvent { ev ->
                if (!selfFocused) return@onPreviewKeyEvent false
                if (currentOnLongClick != null && (ev.isMenuKey() || ev.isInfoKey())) {
                    val repeatCount = ev.dialbirdRepeatCount
                    return@onPreviewKeyEvent when (ev.type) {
                        KeyEventType.KeyDown -> {
                            if (repeatCount == 0) keyHold.menuKeyArmed = true
                            true
                        }
                        KeyEventType.KeyUp -> {
                            val fire = keyHold.menuKeyArmed && !ev.dialbirdIsCanceled
                            keyHold.menuKeyArmed = false
                            if (fire) currentOnLongClick?.invoke()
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
                            keyHold.longPressConsumed = false
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = if (currentOnLongClick != null) {
                                scope.launch {
                                    delay(CinemaTokens.LONG_PRESS_MS)
                                    if (keyHold.okDownArmed && !keyHold.longPressConsumed) {
                                        keyHold.longPressConsumed = true
                                        keyHold.okDownArmed = false
                                        currentOnLongClick?.invoke()
                                    }
                                }
                            } else {
                                null
                            }
                        } else if (currentOnLongClick != null && keyHold.okDownArmed && !keyHold.longPressConsumed &&
                            (ev.dialbirdIsLongPress || repeatCount >= 4)
                        ) {
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = null
                            keyHold.longPressConsumed = true
                            keyHold.okDownArmed = false
                            currentOnLongClick?.invoke()
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        keyHold.longPressJob?.cancel()
                        keyHold.longPressJob = null
                        val shouldClick = keyHold.okDownArmed && !keyHold.longPressConsumed && !ev.dialbirdIsCanceled
                        keyHold.okDownArmed = false
                        keyHold.longPressConsumed = false
                        if (shouldClick) currentOnClick()
                        true
                    }
                    else -> false
                }
            }
            .let { base ->
                val withSecondary = base.dialbirdSecondaryClick(onLongClick)
                if (onLongClick != null) {
                    withSecondary.combinedClickable(
                        interactionSource = interactionSource,
                        indication = indication,
                        onClick = onClick,
                        onLongClick = onLongClick,
                    )
                } else {
                    withSecondary.clickable(
                        interactionSource = interactionSource,
                        indication = indication,
                        onClick = onClick,
                    )
                }
            }
    ) {
        content(focused)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DialbirdInfoCard(
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    actionFocusRequester: FocusRequester? = null,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val bodyLineHeight = if (activeLocale.language.lowercase(Locale.ROOT) in TALL_SCRIPT_LANGS) 22.sp else 19.sp
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DialbirdShapeCard)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdCardDivider, DialbirdShapeCard)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(text = title, color = DialbirdWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(text = body, color = DialbirdTextMuted, fontSize = 13.sp, lineHeight = bodyLineHeight)
        if ((actionLabel != null && onAction != null) || (secondaryActionLabel != null && onSecondaryAction != null)) {
            Spacer(modifier = Modifier.height(2.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (actionLabel != null && onAction != null) {
                    DialbirdActionPill(
                        label = actionLabel,
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = actionFocusRequester,
                        onClick = onAction,
                    )
                }
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    DialbirdActionPill(
                        label = secondaryActionLabel,
                        onClick = onSecondaryAction,
                    )
                }
            }
        }
    }
}

private val OverlayFavoriteStar = Color(0xFFF3C969)

@Composable
fun DialbirdFavoritePill(
    isFavorite: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val effectivePalette = if (onDarkVideo && !palette.isDark) CinemaGlassDarkPalette else palette
    val starAccent = if (onDarkVideo) OverlayFavoriteStar else palette.accentText
    val fill = when {
        focused -> if (onDarkVideo) effectivePalette.overlayCardFocused else palette.cardFocused
        isFavorite -> starAccent.copy(alpha = if (onDarkVideo) 0.22f else 0.17f)
        else -> if (onDarkVideo) effectivePalette.overlayPillIdle else palette.pillIdle
    }
    val outline = when {
        focused -> effectivePalette.focusRing
        isFavorite -> starAccent
        else -> if (onDarkVideo) effectivePalette.overlayBorder else palette.borderSubtle
    }
    val glyphTint = when {
        isFavorite -> starAccent
        focused -> if (onDarkVideo) effectivePalette.overlayText else palette.textPrimary
        else -> if (onDarkVideo) effectivePalette.overlayTextMuted else palette.textMuted
    }
    val favoriteDesc = stringResource(Res.string.a11y_favorite_channel)
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics { contentDescription = favoriteDesc }
            .onFocusChanged { focused = it.hasFocus }
            .toggleable(
                value = isFavorite,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Checkbox,
                onValueChange = { onClick() },
            )
            .padding(3.dp)
            .clip(DialbirdShapeControl)
            .controlSurface(fill, outline, focused)
            .indication(interactionSource, LocalIndication.current),
        contentAlignment = Alignment.Center,
    ) {
        DialbirdFavoriteStarGlyph(
            filled = isFavorite,
            tint = glyphTint,
            size = 18.dp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExternalPlayerWarningContent(
    onCancel: () -> Unit,
    onContinue: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val bodyLineHeight = if (activeLocale.language.lowercase(Locale.ROOT) in TALL_SCRIPT_LANGS) 22.sp else 19.sp
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(24L)
        runCatching { cancelFocus.requestFocus() }
    }
    CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(DialbirdShapeDialog)
                .background(DialbirdCardSurface)
                .border(CinemaTokens.BorderWidthHairline, DialbirdBorderSubtle.copy(alpha = 0.78f), DialbirdShapeDialog)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(Res.string.guide_ext_warning_title),
                color = DialbirdWhite,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = stringResource(Res.string.guide_ext_warning_body),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                    lineHeight = bodyLineHeight,
                )
            }
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), selected = false, focusRequester = cancelFocus, onClick = onCancel)
                DialbirdActionPill(stringResource(Res.string.common_continue), selected = true, accentTint = DialbirdGold, onClick = onContinue)
            }
        }
    }
}

@Composable
fun ExternalPlayerWarningDialog(
    onCancel: () -> Unit,
    onContinue: () -> Unit,
) {
    DialbirdConfirmDialog(
        title = stringResource(Res.string.guide_ext_warning_title),
        body = stringResource(Res.string.guide_ext_warning_body),
        confirmLabel = stringResource(Res.string.common_continue),
        cancelLabel = stringResource(Res.string.common_cancel),
        destructive = false,
        onConfirm = onContinue,
        onDismiss = onCancel,
    )
}
