package com.dialbird.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalDialbirdSansFontFamily
import com.dialbird.app.ui.theme.LocalReimaginedColors
import com.dialbird.app.ui.theme.PlayBird
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Composable
internal fun ReimaginedHeader(
    state: MainUiState,
    store: DialbirdStore,
    sections: List<NavSection>,
    selected: NavSection,
    requesters: Map<NavSection, FocusRequester>,
    entry: FocusRequester?,
    entryAttached: () -> Boolean = { true },
    activeTimeZone: TimeZone,
    hasSyncError: Boolean,
    hasSources: Boolean,
    compact: Boolean,
) {
    val colors = LocalReimaginedColors.current
    val dark = LocalDialbirdColors.current.isDark
    LaunchedEffect(Unit) {
        // VP2-12: Do not steal TV focus out of Settings when toggling Reimagined <-> Classic live.
        if (state.isTvDevice &&
            selected != NavSection.SETTINGS &&
            !state.pendingContentFocusRestore &&
            !state.pendingDirectoryFocusRestore
        ) {
            withFrameNanos { }
            val entered = selected == NavSection.HOME && entry?.requestFocusSafely() == true
            if (!entered) requesters.getValue(selected).requestFocusSafely()
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp),
    ) {
        PlayBird(Modifier.size(if (compact) 32.dp else 38.dp))
        Text(
            stringResource(Res.string.app_name),
            fontFamily = LocalDialbirdSansFontFamily.current,
            fontSize = if (compact) 20.sp else 24.sp,
            letterSpacing = (-0.5).sp,
            fontWeight = FontWeight.Bold,
            color = colors.text,
            maxLines = 1,
            modifier = Modifier.padding(end = if (compact) 6.dp else 16.dp),
        )
        // All tabs remain composed so focus requesters also work off-screen at large font scales.
        val focusManager = LocalFocusManager.current
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            sections.forEach { section ->
                if (section == NavSection.SETTINGS) return@forEach
                val active = selected == section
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
                    ) {
                        if (active) {
                            if (entry?.requestFocusSafely() != true) {
                                focusManager.moveFocus(FocusDirection.Down)
                            }
                        } else {
                            store.selectSection(section)
                        }
                    }
                }
            }
        }
        val hasSearchTarget = state.enabledModules.iptvLive ||
            state.enabledModules.iptvVod ||
            state.enabledModules.plex ||
            state.enabledModules.jellyfin
        if (hasSearchTarget) {
            HeaderButton(stringResource(Res.string.common_search), onClick = {
                if (state.enabledModules.iptvLive) {
                    if (state.isTvDevice) {
                        store.openGuideSearchModal()
                    } else {
                        store.selectSection(NavSection.ALL_CHANNELS)
                    }
                } else {
                    store.selectSection(NavSection.VOD_LIBRARY)
                }
            }) {
                Canvas(Modifier.size(22.dp)) {
                    val edge = size.minDimension
                    drawCircle(colors.text, edge * .31f, Offset(edge * .4f, edge * .4f), style = Stroke(2.dp.toPx()))
                    drawLine(colors.text, Offset(edge * .63f, edge * .63f),
                        Offset(edge * .91f, edge * .91f), 2.dp.toPx(), StrokeCap.Round)
                }
            }
        }
        val cast = LocalCastUiSlot.current
        val showCast = LocalShowCastPicker.current
        if (!state.isTvDevice && state.cast.isSupported && showCast != null && cast != null) {
            cast.ToolbarBadge(castState = state.cast, onClick = showCast, modifier = Modifier)
        }
        // VP2-04: Hide global theme toggle when parental/Kids restrictions lock settings mutations.
        if (!state.isMutationRestricted) {
            HeaderButton(
                stringResource(if (dark) Res.string.re_ui_light else Res.string.re_ui_dark),
                onClick = { store.setThemeMode(if (dark) AppThemeMode.LIGHT else AppThemeMode.DARK_OLED) },
            ) {
                Canvas(Modifier.size(22.dp)) {
                    drawCircle(colors.text, size.minDimension * .41f, style = Stroke(1.8.dp.toPx()))
                    drawArc(colors.text, if (dark) 90f else -90f, 180f, true,
                        topLeft = Offset(size.width * .09f, size.height * .09f), size = size * .82f)
                }
            }
        }
        val settingsActive = selected == NavSection.SETTINGS
        HeaderButton(
            stringResource(Res.string.nav_settings),
            modifier = Modifier.focusRequester(requesters.getValue(NavSection.SETTINGS)),
            onClick = { store.selectSection(NavSection.SETTINGS) },
        ) {
            DialbirdSectionIcon(NavSection.SETTINGS, if (settingsActive) colors.focus else colors.text, 22.dp, active = settingsActive)
        }
        if (state.profiles.size > 1 || state.activeProfile.isKidsProfile) {
            val profileLabel = if (state.activeProfile.isKidsProfile) {
                "${state.activeProfile.name} · Kids"
            } else {
                state.activeProfile.name
            }
            HeaderButton(profileLabel, onClick = { store.openProfilePicker() }) {
                if (state.activeProfile.isKidsProfile) {
                    Box(
                        Modifier
                            .background(LocalDialbirdColors.current.liveGreen, CircleShape)
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "K",
                            color = androidx.compose.ui.graphics.Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                        )
                    }
                } else {
                    Box(Modifier.size(30.dp).background(colors.card, CircleShape), contentAlignment = Alignment.Center) {
                        Text(state.activeProfile.name.take(1).uppercase(), color = colors.text, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        val sync = stringResource(Res.string.common_sync_now)
        var clockFocused by remember { mutableStateOf(false) }
        val clock = if (hasSources) Modifier
            .onFocusChanged { clockFocused = it.isFocused }
            .then(if (clockFocused) Modifier.border(2.dp, colors.focus, CircleShape) else Modifier)
            .clip(CircleShape)
            .clickable(enabled = !state.isSyncing, onClickLabel = sync, role = Role.Button) { store.syncAllSources() }
            .padding(4.dp) else Modifier
        Box(clock) {
            ClubhouseStatusClock(activeTimeZone, state.use24HourTime, state.isSyncing, hasSyncError, hasSources, compact)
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
    activate: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val colors = LocalReimaginedColors.current
    val shape = RoundedCornerShape(9.dp)
    Box(
        modifier = Modifier.heightIn(min = if (compact) 42.dp else 48.dp)
            .focusRequester(requester)
            .focusProperties { if (entry != null && entryAttached()) down = entry }
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .then(if (focused) Modifier.border(2.dp, colors.focus, shape) else Modifier)
            .selectable(selected, role = Role.Tab, onClick = activate)
            .padding(horizontal = if (compact) 9.dp else 12.dp)
            .drawBehind {
                if (selected && !focused) {
                    val y = size.height - 3.dp.toPx()
                    drawLine(colors.focus, Offset(0f, y), Offset(size.width, y), 3.dp.toPx(), StrokeCap.Round)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, maxLines = 1, softWrap = false,
            color = if (selected || focused) colors.text else colors.secondary,
            fontSize = if (compact) 15.sp else 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun HeaderButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val colors = LocalReimaginedColors.current
    Box(
        modifier.size(44.dp).onFocusChanged { focused = it.isFocused }
            .clip(CircleShape)
            .then(if (focused) Modifier.border(2.dp, colors.focus, CircleShape) else Modifier)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}
