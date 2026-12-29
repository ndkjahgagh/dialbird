package com.dialbird.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.ceil
import kotlin.math.floor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.PlayBird
import com.dialbird.app.ui.theme.rememberDialbirdDisplayFontFamily
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

internal fun shouldShowHeaderAppearanceShortcut(
    maxWidthDp: Float,
    fontScale: Float,
    compact: Boolean,
    visibleTabCount: Int,
    isMutationRestricted: Boolean,
    hasCastButton: Boolean,
    hasProfileButton: Boolean,
    brandMarkOnly: Boolean = false,
): Boolean {
    if (isMutationRestricted) return false
    // Drop the redundant appearance shortcut first when tabs compress on narrow/large-text layouts,
    // while keeping it visible on standard 1080p TV (960dp / compact=true) when space remains.
    if (compact && maxWidthDp < 780f) return false
    val fixedChromeDp = 168f +
        (if (hasCastButton) 48f else 0f) +
        (if (hasProfileButton) 48f else 0f) +
        212f
    // With the TV wordmark collapsed, keep two large tabs visible. The others remain
    // composed and scroll into view on D-pad focus without changing the selected section.
    val tabCount = if (brandMarkOnly) visibleTabCount.coerceAtMost(2) else visibleTabCount
    val estimatedTabsDp = tabCount * (92f * fontScale.coerceAtLeast(1f))
    return maxWidthDp - fixedChromeDp >= estimatedTabsDp
}

internal fun computeHeaderTabTargetScrollPx(
    tabLeftPx: Float,
    tabWidthPx: Float,
    contentWidthPx: Int,
    viewportWidthPx: Int,
    currentScrollPx: Int,
    maxScrollPx: Int,
    isRtl: Boolean,
): Int? {
    if (maxScrollPx <= 0 || viewportWidthPx <= 0 || contentWidthPx <= 0 || tabWidthPx <= 0f) {
        return null
    }
    val tabStart = if (isRtl) contentWidthPx - (tabLeftPx + tabWidthPx) else tabLeftPx
    val tabEnd = tabStart + tabWidthPx
    val visibleStart = currentScrollPx.toFloat()
    val visibleEnd = visibleStart + viewportWidthPx.toFloat()
    if (tabStart >= visibleStart && tabEnd <= visibleEnd) {
        return null
    }
    val desired = if (tabStart < visibleStart) {
        floor(tabStart).toInt()
    } else {
        ceil(tabEnd - viewportWidthPx.toFloat()).toInt()
    }
    return desired.coerceIn(0, maxScrollPx).takeIf { it != currentScrollPx }
}

@Composable
internal fun ReimaginedHeader(
    state: MainUiState,
    store: DialbirdStore,
    sections: List<NavSection>,
    selected: NavSection,
    requesters: Map<NavSection, FocusRequester>,
    entry: FocusRequester?,
    entryAttached: () -> Boolean = { true },
    searchLibrary: (() -> Unit)? = null,
    activeTimeZone: TimeZone,
    hasSyncError: Boolean,
    hasSources: Boolean,
    compact: Boolean,
) {
    val colors = LocalDialbirdColors.current
    val dark = colors.isDark
    val displayFont = rememberDialbirdDisplayFontFamily()
    val visibleTabSections = remember(sections) { DialbirdNavPolicy.headerTabSectionsFor(sections) }
    val activeTab = if (state.simpleTvMode && selected == NavSection.FAVORITES &&
        NavSection.FAVORITES !in visibleTabSections && NavSection.HOME in visibleTabSections
    ) NavSection.HOME else selected
    val tabScrollState = rememberScrollState()
    val tabBounds = remember { mutableStateMapOf<NavSection, Triple<Float, Float, Int>>() }
    var tabViewportWidthPx by remember { mutableIntStateOf(0) }
    val layoutDirection = LocalLayoutDirection.current
    val fontScale = LocalDensity.current.fontScale
    var showAppearanceDialog by remember { mutableStateOf(false) }
    val appearanceFocus = remember { FocusRequester() }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = showAppearanceDialog,
        restoreTarget = appearanceFocus,
        fallbackTarget = requesters[activeTab],
        enabled = state.isTvDevice,
    )

    val selectedTabBounds = tabBounds[activeTab]
    LaunchedEffect(activeTab, selectedTabBounds, tabViewportWidthPx, tabScrollState.maxValue, layoutDirection, fontScale) {
        if (activeTab in visibleTabSections && selectedTabBounds != null && tabScrollState.maxValue > 0) {
            val (leftPx, widthPx, contentWidthPx) = selectedTabBounds
            val target = computeHeaderTabTargetScrollPx(
                tabLeftPx = leftPx,
                tabWidthPx = widthPx,
                contentWidthPx = contentWidthPx,
                viewportWidthPx = tabViewportWidthPx,
                currentScrollPx = tabScrollState.value,
                maxScrollPx = tabScrollState.maxValue,
                isRtl = layoutDirection == LayoutDirection.Rtl,
            )
            if (target != null) {
                tabScrollState.scrollTo(target)
            }
        }
    }

    val cast = LocalCastUiSlot.current
    val showCast = LocalShowCastPicker.current
    val showCastButton = !state.isTvDevice && state.cast.isSupported && showCast != null && cast != null
    val showProfileButton = state.profiles.size > 1 || state.activeProfile.isKidsProfile

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        // The tabs are subcomposed during measurement. Start the one-shot entry request
        // here so it cannot run a frame before their focus requesters are attached.
        LaunchedEffect(Unit) {
            // VP2-12: Do not steal TV focus out of Settings when toggling Reimagined <-> Classic live.
            if (state.isTvDevice &&
                selected != NavSection.SETTINGS &&
                !state.pendingContentFocusRestore &&
                !state.pendingDirectoryFocusRestore
            ) {
                withFrameNanos { }
                val entered = selected == NavSection.HOME && entry?.requestFocusSafely() == true
                if (!entered) requesters[activeTab]?.requestFocusSafely()
            }
        }
        val brandMarkOnly = state.isTvDevice && compact && (fontScale >= 1.3f || maxWidth < 780.dp)
        val showAppearanceShortcut = shouldShowHeaderAppearanceShortcut(
            maxWidthDp = maxWidth.value,
            fontScale = fontScale,
            compact = compact,
            visibleTabCount = visibleTabSections.size,
            isMutationRestricted = state.isMutationRestricted,
            hasCastButton = showCastButton,
            hasProfileButton = showProfileButton,
            brandMarkOnly = brandMarkOnly,
        )
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
        ) {
            val brand = stringResource(Res.string.app_name)
            PlayBird(Modifier.size(if (compact) 32.dp else 38.dp), if (brandMarkOnly) brand else null)
            if (!brandMarkOnly) {
                Text(
                    brand,
                    fontFamily = displayFont,
                    fontSize = if (compact) 20.sp else 24.sp,
                    letterSpacing = (-0.5).sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                    maxLines = 1,
                    modifier = Modifier.padding(end = if (compact) 6.dp else 16.dp),
                )
            }
            // All visible tabs remain composed so focus requesters also work off-screen at large font scales.
            val focusManager = LocalFocusManager.current
            Row(
                Modifier
                    .weight(1f)
                    .onSizeChanged { tabViewportWidthPx = it.width }
                    .drawWithContent {
                        drawContent()
                        val range = tabScrollState.maxValue
                        if (range in 1 until Int.MAX_VALUE && size.width > 0f) {
                            val thumb = size.width * size.width / (size.width + range)
                            val x = (size.width - thumb) * tabScrollState.value / range
                            val start = if (layoutDirection == LayoutDirection.Rtl) size.width - thumb - x else x
                            val y = size.height - 1.dp.toPx()
                            drawLine(colors.textMuted, Offset(start, y), Offset(start + thumb, y), 2.dp.toPx())
                        }
                    }
                    .pointerInput(tabScrollState) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type != PointerEventType.Scroll) continue
                                val change = event.changes.firstOrNull() ?: continue
                                if (change.isConsumed || change.scrollDelta.x != 0f) continue
                                val delta = change.scrollDelta.y * 48.dp.toPx()
                                if (tabScrollState.dispatchRawDelta(delta) != 0f) change.consume()
                            }
                        }
                    }
                    .horizontalScroll(tabScrollState)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                visibleTabSections.forEach { section ->
                    val active = activeTab == section
                    val label = when {
                        section == NavSection.TV_GUIDE -> Res.string.re_ui_live_tv
                        section == NavSection.VOD_LIBRARY && !DialbirdNavPolicy.usePlexLabelForVod(state.enabledModules) ->
                            Res.string.vod_library_heading
                        else -> DialbirdNavPolicy.navLabelRes(section, state.enabledModules, compact = compact)
                    }
                    key(section) {
                        HeaderTab(
                            label = stringResource(label),
                            selected = active,
                            requester = requesters.getValue(section),
                            entry = if (active) entry else null,
                            entryAttached = entryAttached,
                            compact = compact,
                            modifier = Modifier.onGloballyPositioned { coords ->
                                val parentWidth = coords.parentLayoutCoordinates?.size?.width ?: 0
                                val next = Triple(coords.positionInParent().x, coords.size.width.toFloat(), parentWidth)
                                if (tabBounds[section] != next) {
                                    tabBounds[section] = next
                                }
                            },
                        ) {
                            if (selected == section) {
                                if (entry?.takeIf { entryAttached() }?.requestFocusSafely() != true) {
                                    focusManager.moveFocus(FocusDirection.Down)
                                }
                            } else {
                                store.selectSection(section)
                            }
                        }
                    }
                }
            }
            val hasSearchTarget = selected != NavSection.TV_GUIDE && (
                (selected == NavSection.VOD_LIBRARY && searchLibrary != null) ||
                    (selected != NavSection.VOD_LIBRARY && state.enabledModules.iptvLive &&
                        (!state.isTvDevice || !state.effectiveParentRules.restricted))
                )
            if (hasSearchTarget) {
                HeaderButton(stringResource(Res.string.common_search), onClick = {
                    when {
                        selected == NavSection.VOD_LIBRARY -> searchLibrary?.invoke()
                        state.enabledModules.iptvLive && !state.effectiveParentRules.restricted -> {
                            store.epg.openGuideSearchModal()
                        }
                        state.enabledModules.iptvLive -> {
                            store.selectSection(NavSection.ALL_CHANNELS)
                        }
                    }
                }) {
                    Canvas(Modifier.size(22.dp)) {
                        val edge = size.minDimension
                        drawCircle(colors.textPrimary, edge * .31f, Offset(edge * .4f, edge * .4f), style = Stroke(2.dp.toPx()))
                        drawLine(colors.textPrimary, Offset(edge * .63f, edge * .63f),
                            Offset(edge * .91f, edge * .91f), 2.dp.toPx(), StrokeCap.Round)
                    }
                }
            }
            if (showCastButton) {
                cast.ToolbarBadge(castState = state.cast, onClick = showCast, modifier = Modifier)
            }
            // VP2-04 / H03 / H06: Hide under parental lock or when tabs compress; open chooser without overriding Auto.
            if (showAppearanceShortcut) {
                val currentModeText = when (state.themeMode) {
                    AppThemeMode.LIGHT -> stringResource(Res.string.settings_theme_oled_light)
                    AppThemeMode.DARK_OLED -> stringResource(Res.string.settings_theme_oled_dark)
                    AppThemeMode.SYSTEM -> "${stringResource(Res.string.common_auto)} · ${stringResource(Res.string.theme_follow_system)}"
                    AppThemeMode.SCHEDULED -> "${stringResource(Res.string.common_auto)} · ${stringResource(Res.string.theme_scheduled)}"
                }
                HeaderButton(
                    label = stringResource(Res.string.settings_theme_mode),
                    modifier = Modifier.focusRequester(appearanceFocus),
                    stateDesc = currentModeText,
                    onClick = { showAppearanceDialog = true },
                ) {
                    Canvas(Modifier.size(22.dp)) {
                        drawCircle(colors.textPrimary, size.minDimension * .41f, style = Stroke(1.8.dp.toPx()))
                        drawArc(colors.textPrimary, if (dark) 90f else -90f, 180f, true,
                            topLeft = Offset(size.width * .09f, size.height * .09f), size = size * .82f)
                    }
                }
            }
            val settingsActive = selected == NavSection.SETTINGS
            HeaderButton(
                stringResource(Res.string.nav_settings),
                modifier = Modifier
                    .focusRequester(requesters.getValue(NavSection.SETTINGS))
                    .semantics { this.selected = settingsActive }
                    .focusProperties {
                        up = FocusRequester.Cancel
                        if (settingsActive && entry != null && entryAttached()) down = entry
                    },
                onClick = {
                    if (!settingsActive) store.selectSection(NavSection.SETTINGS)
                    else if (entry?.takeIf { entryAttached() }?.requestFocusSafely() != true) {
                        focusManager.moveFocus(FocusDirection.Down)
                    }
                },
            ) {
                DialbirdSectionIcon(NavSection.SETTINGS, if (settingsActive) colors.focusRing else colors.textPrimary, 22.dp, active = settingsActive)
            }
            if (showProfileButton) {
                val profileLabel = if (state.activeProfile.isKidsProfile) {
                    state.activeProfile.name + " · " + stringResource(Res.string.profiles_kids_badge)
                } else {
                    state.activeProfile.name
                }
                HeaderButton(profileLabel, onClick = { store.openProfilePicker() }) {
                    if (state.activeProfile.isKidsProfile) {
                        Box(
                            Modifier
                                .size(36.dp)
                                .background(colors.liveGreen, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                takeGraphemes(stringResource(Res.string.profiles_kids_badge), 1),
                                color = colors.onAccent,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                maxLines = 1,
                            )
                        }
                    } else {
                        Box(
                            Modifier.size(36.dp).background(colors.card, CircleShape)
                                .border(1.5.dp, colors.textMuted, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                takeGraphemes(state.activeProfile.name.uppercase(), 1),
                                color = colors.textPrimary, fontWeight = FontWeight.Bold,
                                fontSize = 14.sp, maxLines = 1,
                            )
                        }
                    }
                }
            }
            val sync = stringResource(Res.string.settings_user_sync_now_btn)
            val syncing = stringResource(Res.string.common_syncing)
            var clockFocused by remember { mutableStateOf(false) }
            val clock = if (hasSources) Modifier
                .heightIn(min = 48.dp)
                .focusProperties { up = FocusRequester.Cancel }
                .onFocusChanged { clockFocused = it.isFocused }
                .then(if (clockFocused) Modifier.border(CinemaTokens.FocusWidthCompact, colors.focusRing, CircleShape) else Modifier)
                .clip(CircleShape)
                .semantics { if (state.isSyncing) stateDescription = syncing }
                .clickable(enabled = !state.isSyncing, onClickLabel = sync, role = Role.Button) { store.syncAllSources() }
                .padding(horizontal = 4.dp, vertical = 4.dp) else Modifier
            Box(clock, contentAlignment = Alignment.Center) {
                ClubhouseStatusClock(activeTimeZone, state.use24HourTime, state.isSyncing, hasSyncError, hasSources, compact)
            }
        }
    }

    if (showAppearanceDialog) {
        HeaderAppearanceDialog(
            themeMode = state.themeMode,
            onSelectMode = { mode, close ->
                store.setThemeMode(mode)
                if (close) showAppearanceDialog = false
            },
            onDismiss = { showAppearanceDialog = false },
        )
    }
}

@Composable
private fun HeaderAppearanceDialog(
    themeMode: AppThemeMode,
    onSelectMode: (AppThemeMode, close: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val isAuto = themeMode == AppThemeMode.SYSTEM || themeMode == AppThemeMode.SCHEDULED
    val lightFocus = remember { FocusRequester() }
    val darkFocus = remember { FocusRequester() }
    val autoFocus = remember { FocusRequester() }
    val initialFocus = when (themeMode) {
        AppThemeMode.LIGHT -> lightFocus
        AppThemeMode.DARK_OLED -> darkFocus
        AppThemeMode.SYSTEM, AppThemeMode.SCHEDULED -> autoFocus
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_theme_mode),
        onDismissRequest = onDismiss,
        maxWidth = 380.dp,
        initialFocusRequester = initialFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_theme_oled_light),
                selected = themeMode == AppThemeMode.LIGHT,
                selectable = true,
                role = Role.RadioButton,
                focusRequester = lightFocus,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onSelectMode(AppThemeMode.LIGHT, true) },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.settings_theme_oled_dark),
                selected = themeMode == AppThemeMode.DARK_OLED,
                selectable = true,
                role = Role.RadioButton,
                focusRequester = darkFocus,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onSelectMode(AppThemeMode.DARK_OLED, true) },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.common_auto),
                selected = isAuto,
                selectable = true,
                role = Role.RadioButton,
                focusRequester = autoFocus,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (!isAuto) onSelectMode(AppThemeMode.SYSTEM, false)
                },
            )
            if (isAuto) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp).selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.theme_follow_system),
                        selected = themeMode == AppThemeMode.SYSTEM,
                        selectable = true,
                        role = Role.RadioButton,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onSelectMode(AppThemeMode.SYSTEM, true) },
                    )
                    DialbirdActionPill(
                        label = stringResource(Res.string.theme_scheduled),
                        selected = themeMode == AppThemeMode.SCHEDULED,
                        selectable = true,
                        role = Role.RadioButton,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onSelectMode(AppThemeMode.SCHEDULED, true) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HeaderTab(
    label: String,
    selected: Boolean,
    requester: FocusRequester,
    entry: FocusRequester?,
    entryAttached: () -> Boolean = { true },
    compact: Boolean,
    modifier: Modifier = Modifier,
    activate: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val colors = LocalDialbirdColors.current
    val shape = RoundedCornerShape(CinemaTokens.RadiusHeaderTab)
    Box(
        modifier = modifier.heightIn(min = 48.dp)
            .focusRequester(requester)
            .focusProperties {
                up = FocusRequester.Cancel
                if (entry != null && entryAttached()) down = entry
            }
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .then(if (focused) Modifier.border(CinemaTokens.FocusWidthCompact, colors.focusRing, shape) else Modifier)
            .selectable(selected, role = Role.Tab, onClick = activate)
            .padding(horizontal = if (compact) 9.dp else 12.dp)
            .drawBehind {
                if (selected && !focused) {
                    val y = size.height - 3.dp.toPx()
                    drawLine(colors.focusRing, Offset(0f, y), Offset(size.width, y), 3.dp.toPx(), StrokeCap.Round)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, maxLines = 1, softWrap = false,
            color = if (selected || focused) colors.textPrimary else colors.textMuted,
            fontSize = if (compact) 15.sp else 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun HeaderButton(
    label: String,
    modifier: Modifier = Modifier,
    stateDesc: String? = null,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val colors = LocalDialbirdColors.current
    Box(
        modifier.size(48.dp).focusProperties { up = FocusRequester.Cancel }.onFocusChanged { focused = it.isFocused }
            .clip(CircleShape)
            .then(if (focused) Modifier.border(CinemaTokens.FocusWidthCompact, colors.focusRing, CircleShape) else Modifier)
            .semantics {
                contentDescription = label
                if (stateDesc != null) stateDescription = stateDesc
            }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}
