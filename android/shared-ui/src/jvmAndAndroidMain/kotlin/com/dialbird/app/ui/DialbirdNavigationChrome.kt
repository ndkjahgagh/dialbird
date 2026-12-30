package com.dialbird.app.ui

import com.dialbird.app.ui.theme.PlayBird
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberDialbirdDisplayFontFamily
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Composable
internal fun ClubhouseStatusClock(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isSyncing: Boolean,
    hasSyncError: Boolean,
    hasEnabledSources: Boolean,
    compact: Boolean = false,
) {
    val palette = LocalDialbirdColors.current
    val nowSec = LocalMinuteClockEpoch.current / 1000L
    val activeLocale = rememberActiveDialbirdLocale()
    val clockLabel = remember(nowSec, activeTimeZone, use24Hour, activeLocale) {
        formatEpochClock(nowSec, activeTimeZone, use24Hour, activeLocale)
    }
    val statusDesc = when {
        isSyncing -> stringResource(Res.string.a11y_sync_status_syncing, clockLabel)
        hasSyncError -> stringResource(Res.string.a11y_sync_status_error, clockLabel)
        else -> stringResource(Res.string.a11y_sync_status_ready, clockLabel)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .padding(end = 4.dp)
            .clip(CircleShape)
            .background(palette.card)
            .border(1.dp, palette.cardDivider, CircleShape)
            .padding(horizontal = if (compact) 8.dp else 10.dp, vertical = 5.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = statusDesc
            },
    ) {
        val dotColor = when {
            isSyncing -> palette.accentText
            hasSyncError -> palette.error
            hasEnabledSources -> palette.liveGreen
            else -> palette.textMuted
        }
        DialbirdSyncStatusGlyph(
            isSyncing = isSyncing,
            hasError = hasSyncError,
            hasEnabledSources = hasEnabledSources,
            tint = dotColor,
            size = 10.dp,
        )
        Text(
            text = if (isSyncing) stringResource(Res.string.common_syncing_clock, clockLabel) else clockLabel,
            color = palette.textMuted,
            style = TabularTextStyle,
            fontSize = if (compact) 12.sp else 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
internal fun DialbirdNavigationRail(
    sections: List<NavSection>,
    modules: EnabledAppModules,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val brandName = stringResource(Res.string.app_name)
    val palette = LocalDialbirdColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Compact tabs have 12dp of combined padding. Leave room for the larger
    // bold label without resizing the guide as selection or focus moves.
    val railWidth = if (compact) (84.dp * LocalDensity.current.fontScale).coerceIn(84.dp, 100.dp) else 188.dp
    Column(
        modifier = modifier
            .width(railWidth)
            .background(DialbirdDrawerBlack, DialbirdShapeCard)
            .drawBehind {
                val sw = 1.dp.toPx()
                val edgeX = if (isRtl) sw / 2f else size.width - sw / 2f
                drawLine(palette.cardDivider, Offset(edgeX, 8.dp.toPx()), Offset(edgeX, size.height - 8.dp.toPx()), strokeWidth = sw)
            }
            .verticalScroll(rememberScrollState())
            .selectableGroup()
            .padding(horizontal = if (compact) 4.dp else 9.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = if (compact) Arrangement.Center else Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlayBird(Modifier.size(30.dp), if (compact) brandName else null)
            if (!compact) {
                Text(
                    text = brandName,
                    color = palette.accentText,
                    fontFamily = rememberDialbirdDisplayFontFamily(),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.2).sp,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        sections.forEach { section ->
            val selected = section == activeSection
            NavigationItem(
                section = section,
                label = stringResource(DialbirdNavPolicy.navLabelRes(section, modules, compact = compact)),
                selected = selected,
                stacked = compact,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onSelectSection(section) },
            )
        }
    }
}

private val stackedLabelSize = 11.sp
private val stackedLabelPadding = 2.dp

private fun Density.stackedLabelDensity() = if (fontScale > 1.3f) Density(density, 1.3f) else this

@Composable
private fun NavigationItem(
    section: NavSection?,
    label: String,
    selected: Boolean,
    stacked: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val background = when {
        focused -> palette.cardFocused
        selected -> palette.accentText.copy(alpha = 0.14f)
        else -> Color.Transparent
    }
    val foreground = when {
        selected -> if (palette.isDark) palette.accentText else palette.focusRing
        focused -> palette.textPrimary
        else -> palette.textMuted
    }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    val target = modifier
        .clip(DialbirdShapeControl)
        .drawWithCache {
            val sw = 2.dp.toPx()
            val half = sw / 2f
            val r = 8.dp.toPx()
            val cr = CornerRadius(r, r)
            val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
            val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
            val stroke = Stroke(width = sw)
            val focusColor = palette.focusRing
            val accentColor = palette.accentText
            val barThick = if (stacked) 2.5.dp.toPx() else 3.dp.toPx()
            val barLen = if (stacked) 24.dp.toPx() else 20.dp.toPx()
            val barCr = CornerRadius(barThick / 2f)
            onDrawBehind {
                if (background != Color.Transparent) {
                    drawRoundRect(background, cornerRadius = cr)
                }
                if (selected) {
                    if (stacked) {
                        val bx = ((size.width - barLen) / 2f).coerceAtLeast(0f)
                        drawRoundRect(accentColor, Offset(bx, 0f), Size(barLen.coerceAtMost(size.width), barThick), barCr)
                    } else {
                        val bx = if (isRtl) size.width - barThick else 0f
                        val by = ((size.height - barLen) / 2f).coerceAtLeast(0f)
                        drawRoundRect(accentColor, Offset(bx, by), Size(barThick, barLen.coerceAtMost(size.height)), barCr)
                    }
                }
                if (focused) {
                    drawRoundRect(focusColor, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
        }
        .onFocusChanged { focused = it.isFocused }
        .selectable(
            selected = selected,
            interactionSource = interactionSource,
            indication = indication,
            role = Role.Tab,
            onClick = onClick,
        )
        .heightIn(min = 48.dp)
    val icon: @Composable () -> Unit = {
        if (section != null) DialbirdSectionIcon(section, foreground, size = 20.dp, active = selected)
        else DialbirdMoreGlyph(foreground, size = 20.dp)
    }
    // Both rail styles can scroll vertically to accommodate longer translations.
    val currentDensity = LocalDensity.current
    val text: @Composable () -> Unit = {
        val cappedDensity = if (stacked) currentDensity.stackedLabelDensity() else currentDensity
        CompositionLocalProvider(LocalDensity provides cappedDensity) {
            Text(
                // Keep the paragraph used for accessibility text layout in sync with the
                // actual wrapped label, including the density used by stacked tabs.
                text = AnnotatedString(label),
                color = if (selected && !focused && !stacked) DialbirdWhite else foreground,
                fontSize = if (stacked) stackedLabelSize else 14.sp,
                lineHeight = if (stacked) 14.sp else 20.sp,
                fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
                textAlign = if (stacked) TextAlign.Center else TextAlign.Start,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (stacked) {
        Column(
            target.padding(horizontal = stackedLabelPadding, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        ) {
            icon()
            text()
        }
    } else {
        Row(
            target.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            icon()
            text()
        }
    }
}

private val phoneTabGap = 2.dp

@Composable
private fun rememberPhoneTabWidths(labels: List<String>, widthPx: Int): IntArray {
    // Reserve the selected typeface even on inactive tabs. Focus, selection and
    // guide movement must not move tap targets or trigger text measurement.
    val labelDensity = LocalDensity.current.stackedLabelDensity()
    val style = LocalTextStyle.current.copy(fontSize = stackedLabelSize, fontWeight = FontWeight.Bold)
    val measurer = rememberTextMeasurer()
    return remember(labels, widthPx, labelDensity, style, measurer) {
        with(labelDensity) {
            var free = widthPx - phoneTabGap.roundToPx() * (labels.size - 1)
            val minimum = 48.dp.roundToPx()
            if (free < minimum * labels.size) return@remember IntArray(labels.size) { 1 }
            val desired = labels.map {
                val text = measurer.measure(it, style, maxLines = 1, density = labelDensity)
                maxOf(minimum, text.size.width + 2 * stackedLabelPadding.roundToPx() + 1)
            }
            // If all fit, give long labels their minimum first and split the rest
            // evenly. Otherwise let short labels donate space before long ones wrap.
            val fits = desired.sum() <= free
            val widths = IntArray(labels.size)
            desired.indices.sortedBy { if (fits) -desired[it] else desired[it] }.forEachIndexed { index, tab ->
                val share = free / (labels.size - index)
                widths[tab] = if (fits) maxOf(share, desired[tab]) else minOf(share, desired[tab])
                free -= widths[tab]
            }
            widths
        }
    }
}

@Composable
internal fun PhoneBottomNavBar(
    layout: PhoneNavLayout,
    modules: EnabledAppModules,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    onOpenMore: () -> Unit,
) {
    val dividerColor = DialbirdCardDivider
    val labels = layout.bottomTabs.map { stringResource(DialbirdNavPolicy.navLabelRes(it, modules, compact = true)) } +
        if (layout.showMoreButton) listOf(stringResource(Res.string.common_more)) else emptyList()
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .background(DialbirdDrawerBlack)
            .drawBehind {
                val sw = 1.dp.toPx()
                drawLine(dividerColor, Offset(0f, sw / 2f), Offset(size.width, sw / 2f), strokeWidth = sw)
            }
            .padding(horizontal = 6.dp, vertical = 5.dp),
    ) {
        val compact = maxWidth < 360.dp * LocalDensity.current.fontScale
        val visibleLabels = labels.mapIndexed { index, label ->
            if (!compact) label else when (layout.bottomTabs.getOrNull(index)) {
                NavSection.RECORDINGS -> stringResource(Res.string.nav_recordings_compact)
                NavSection.SPORTS -> stringResource(Res.string.nav_sports)
                else -> label
            }
        }
        val widths = rememberPhoneTabWidths(visibleLabels, constraints.maxWidth)
        Row(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(phoneTabGap),
            verticalAlignment = Alignment.Top,
        ) {
            visibleLabels.forEachIndexed { index, label ->
                val section = layout.bottomTabs.getOrNull(index)
                NavigationItem(
                    section = section,
                    label = label,
                    selected = if (section == null) activeSection in layout.moreSections else activeSection == section,
                    stacked = true,
                    modifier = Modifier.weight(widths[index].toFloat()).semantics {
                        if (label != labels[index]) contentDescription = labels[index]
                    },
                    onClick = { if (section == null) onOpenMore() else onSelectSection(section) },
                )
            }
        }
    }
}

@Composable
internal fun PhoneMoreDialog(
    moreSections: Set<NavSection>,
    modules: EnabledAppModules,
    canSync: Boolean,
    showCastOption: Boolean = false,
    isCastConnected: Boolean = false,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    onOpenCastPicker: () -> Unit = {},
    onSyncNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val hasAnyItem = showCastOption || moreSections.isNotEmpty() || (modules.iptvLive && canSync)
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.common_more),
        onDismissRequest = onDismiss,
        maxWidth = 380.dp,
        initialFocusRequester = if (hasAnyItem) firstFocus else null,
        autoFocusCloseOnTv = !hasAnyItem,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            var assignedFirst = false
            if (showCastOption) {
                val focusReq = if (!assignedFirst) {
                    assignedFirst = true
                    firstFocus
                } else null
                DialbirdActionPill(
                    label = stringResource(if (isCastConnected) Res.string.cast_manage_device else Res.string.cast_to_tv),
                    modifier = Modifier.fillMaxWidth(),
                    selected = isCastConnected,
                    accentTint = DialbirdGold,
                    focusRequester = focusReq,
                    onClick = onOpenCastPicker,
                )
            }
            moreSections.forEach { sec ->
                val focusReq = if (!assignedFirst) {
                    assignedFirst = true
                    firstFocus
                } else null
                val labelRes = when {
                    sec == NavSection.SETTINGS -> Res.string.nav_settings_and_sources
                    else -> DialbirdNavPolicy.navLabelRes(sec, modules, compact = false)
                }
                DialbirdActionPill(
                    label = stringResource(labelRes),
                    modifier = Modifier.fillMaxWidth(),
                    selected = activeSection == sec,
                    accentTint = DialbirdGold,
                    focusRequester = focusReq,
                    onClick = { onSelectSection(sec) },
                )
            }
            if (modules.iptvLive) {
                val focusReq = if (!assignedFirst && canSync) firstFocus else null
                DialbirdActionPill(
                    label = stringResource(Res.string.nav_sync_playlists_and_guide),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = canSync,
                    focusRequester = focusReq,
                    onClick = onSyncNow,
                )
            }
        }
    }
}
