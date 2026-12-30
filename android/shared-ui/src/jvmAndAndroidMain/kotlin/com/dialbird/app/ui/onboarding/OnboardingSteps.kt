package com.dialbird.app.ui.onboarding

import com.dialbird.app.ui.theme.PlayBird
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.LocalReturnToFamily
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.rememberMotionEnabled
import com.dialbird.app.ui.vod.PlexQuickSignInCard
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

internal val OnboardingProgressShape = RoundedCornerShape(3.dp)
internal val OnboardingWelcomeCardShape = RoundedCornerShape(18.dp)
internal val OnboardingChoiceTileShape = RoundedCornerShape(10.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WelcomeStep(
    appLanguageTag: String,
    onSelectLanguage: (String) -> Unit,
    privacyFocus: FocusRequester,
    onPrivacy: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val minViewportHeight = maxHeight
        val textScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val columns = when {
            maxWidth >= 620.dp * textScale -> 4
            maxWidth >= 292.dp * textScale -> 2
            else -> 1
        }
        val wide = columns == 4
        val palette = LocalDialbirdColors.current
        Box(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = minViewportHeight),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth()
                    .clip(OnboardingWelcomeCardShape)
                    .background(palette.card)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(palette.accent.copy(alpha = if (palette.isDark) 0.10f else 0.06f), Color.Transparent),
                            endY = with(LocalDensity.current) { 160.dp.toPx() },
                        ),
                    )
                    .border(1.dp, palette.cardDivider, OnboardingWelcomeCardShape)
                    .padding(horizontal = if (wide) 24.dp else 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(if (wide) 10.dp else 8.dp),
            ) {
                WelcomeIntroduction(wide)
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(Res.string.common_language),
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    // Reserve each language's column so moving focus doesn't reshuffle the choices.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().selectableGroup(),
                        maxItemsInEachRow = columns,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_system_default),
                            selected = appLanguageTag.isEmpty(),
                            accentTint = DialbirdGold,
                            modifier = Modifier.weight(1f),
                            maxLines = Int.MAX_VALUE,
                            selectable = true,
                            onClick = { onSelectLanguage(DialbirdLocales.SYSTEM_TAG) },
                        )
                        DialbirdLocales.SUPPORTED.forEach { localeOption ->
                            DialbirdActionPill(
                                label = localeOption.endonym,
                                selected = appLanguageTag == localeOption.tag,
                                accentTint = DialbirdGold,
                                modifier = Modifier.weight(1f),
                                maxLines = Int.MAX_VALUE,
                                selectable = true,
                                onClick = { onSelectLanguage(localeOption.tag) },
                            )
                        }
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (PlatformSystemInfo.sdkInt > 0) {
                        LocalReturnToFamily.current?.let { returnToFamily ->
                            DialbirdActionPill(
                                label = stringResource(Res.string.family_exit_library),
                                onClick = returnToFamily,
                            )
                        }
                    }
                    DialbirdActionPill(
                        stringResource(Res.string.common_privacy_policy),
                        focusRequester = privacyFocus,
                        onClick = onPrivacy,
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeIntroduction(wide: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (wide) {
            val accent = DialbirdGold
            Box(Modifier.size(116.dp).background(accent.copy(alpha = 0.08f), CircleShape), contentAlignment = Alignment.Center) {
                PlayBird(Modifier.size(76.dp))
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!wide) PlayBird(Modifier.size(40.dp))
                Text(
                    stringResource(Res.string.onboarding_welcome_heading),
                    color = DialbirdWhite,
                    fontSize = if (wide) 21.sp else 18.sp,
                    lineHeight = if (wide) 26.sp else 23.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Text(
                stringResource(Res.string.onboarding_welcome_body_1),
                color = DialbirdWhite,
                fontSize = if (wide) 15.sp else 14.sp,
                lineHeight = if (wide) 21.sp else 20.sp,
                style = TextStyle(lineBreak = LineBreak.Paragraph),
            )
            Text(
                stringResource(Res.string.onboarding_welcome_body_2),
                color = DialbirdTextMuted,
                fontSize = if (wide) 14.sp else 13.sp,
                lineHeight = if (wide) 20.sp else 18.sp,
                style = TextStyle(lineBreak = LineBreak.Paragraph),
            )
        }
    }
}

@Composable
internal fun ModulesStep(
    firstFocus: FocusRequester,
    modules: EnabledAppModules,
    showValidationError: Boolean,
    validationErrorSeq: Int = 0,
    compact: Boolean = false,
    onUpdateModules: (EnabledAppModules) -> Unit,
) {
    val scrollState = rememberScrollState()
    val motionEnabled = rememberMotionEnabled()
    LaunchedEffect(showValidationError, validationErrorSeq) {
        if (showValidationError) {
            if (motionEnabled) scrollState.animateScrollTo(0) else scrollState.scrollTo(0)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val prompt: @Composable () -> Unit = {
            Text(
                text = stringResource(Res.string.onboarding_modules_prompt),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
        }
        if (!compact) prompt()
        if (showValidationError) {
            val palette = LocalDialbirdColors.current
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(OnboardingChoiceTileShape)
                    .background(palette.card)
                    .border(CinemaTokens.BorderWidthSemantic, palette.error, OnboardingChoiceTileShape)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = stringResource(Res.string.modules_at_least_one_required),
                    color = palette.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        SelectableChoiceTile(
            title = stringResource(Res.string.onboarding_modules_plex_title),
            subtitle = stringResource(Res.string.onboarding_modules_plex_subtitle),
            selected = modules.plex,
            accentColor = DialbirdGold,
            focusRequester = firstFocus,
            onClick = { onUpdateModules(modules.copy(plex = !modules.plex)) },
        )
        SelectableChoiceTile(
            title = stringResource(Res.string.jellyfin_label),
            subtitle = stringResource(Res.string.onboarding_modules_jellyfin_subtitle),
            selected = modules.jellyfin,
            accentColor = DialbirdGold,
            onClick = { onUpdateModules(modules.copy(jellyfin = !modules.jellyfin)) },
        )
        SelectableChoiceTile(
            title = stringResource(Res.string.onboarding_modules_iptv_live_title),
            subtitle = stringResource(Res.string.onboarding_modules_iptv_live_subtitle),
            selected = modules.iptvLive,
            accentColor = DialbirdLiveGreen,
            onClick = { onUpdateModules(modules.copy(iptvLive = !modules.iptvLive)) },
        )
        if (modules.iptvLive) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SelectableChoiceTile(
                    title = stringResource(Res.string.onboarding_modules_sports_title),
                    subtitle = stringResource(Res.string.onboarding_modules_sports_subtitle),
                    selected = modules.sportsHub,
                    accentColor = DialbirdLiveGreen,
                    onClick = { onUpdateModules(modules.copy(sportsHub = !modules.sportsHub)) },
                )
                SelectableChoiceTile(
                    title = stringResource(Res.string.onboarding_modules_dvr_title),
                    subtitle = stringResource(Res.string.onboarding_modules_dvr_subtitle),
                    selected = modules.dvrRecordings,
                    accentColor = DialbirdLiveGreen,
                    onClick = { onUpdateModules(modules.copy(dvrRecordings = !modules.dvrRecordings)) },
                )
            }
        }
        SelectableChoiceTile(
            title = stringResource(Res.string.onboarding_modules_iptv_vod_title),
            subtitle = stringResource(Res.string.onboarding_modules_iptv_vod_subtitle),
            selected = modules.iptvVod,
            accentColor = DialbirdGold,
            onClick = { onUpdateModules(modules.copy(iptvVod = !modules.iptvVod)) },
        )
        SelectableChoiceTile(
            title = stringResource(Res.string.onboarding_modules_local_media_title),
            subtitle = stringResource(Res.string.onboarding_modules_local_media_subtitle),
            selected = modules.localMedia,
            accentColor = DialbirdLiveGreen,
            onClick = { onUpdateModules(modules.copy(localMedia = !modules.localMedia)) },
        )
        if (compact) prompt()
    }
}

@Composable
internal fun PlexOnboardingStep(
    firstFocus: FocusRequester,
    state: MainUiState,
    qrMatrixProvider: (String) -> com.dialbird.app.data.config.QrMatrix?,
    onStartPinAuth: () -> Unit,
    onCancelPinAuth: () -> Unit,
    onConfigureManualServer: (String, String, String, String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(Res.string.onboarding_plex_prompt),
            color = DialbirdTextMuted,
            fontSize = 13.sp,
        )
        PlexQuickSignInCard(
            plex = state.plex,
            qrMatrixProvider = qrMatrixProvider,
            onStartPinAuth = onStartPinAuth,
            onCancelPinAuth = onCancelPinAuth,
            onConfigureManualServer = onConfigureManualServer,
            primaryFocusRequester = firstFocus,
        )
        Text(
            text = stringResource(Res.string.onboarding_plex_skip_note),
            color = DialbirdTextSubtle,
            fontSize = 12.sp,
        )
    }
}

@Composable
internal fun JellyfinOnboardingStep(
    firstFocus: FocusRequester,
    state: MainUiState,
    onOpenConnectModal: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(Res.string.onboarding_jellyfin_prompt),
            color = DialbirdTextMuted,
            fontSize = 13.sp,
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(OnboardingChoiceTileShape)
                .background(DialbirdCardSurface)
                .border(1.dp, DialbirdBorderSubtle, OnboardingChoiceTileShape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = if (state.jellyfin.isConfigured) {
                    stringResource(
                        Res.string.settings_jellyfin_status_on,
                        state.jellyfin.serverName.ifBlank { state.jellyfin.serverUrl },
                        state.jellyfin.username.ifBlank { stringResource(Res.string.jellyfin_label) },
                    )
                } else {
                    stringResource(Res.string.settings_jellyfin_status_off)
                },
                color = DialbirdWhite,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            DialbirdActionPill(
                label = stringResource(
                    if (state.jellyfin.isConfigured) Res.string.settings_jellyfin_reconnect
                    else Res.string.settings_jellyfin_connect_btn,
                ),
                selected = true,
                accentTint = DialbirdGold,
                focusRequester = firstFocus,
                onClick = onOpenConnectModal,
            )
        }
    }
}

@Composable
internal fun SelectableChoiceTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    accentColor: Color,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val okArmed = remember { BooleanArray(1) }
    val palette = LocalDialbirdColors.current
    val tileBg = if (focused) palette.cardFocused else palette.card
    val selectedWash = if (selected && !focused) accentColor.copy(alpha = if (palette.isDark) 0.12f else 0.08f) else Color.Transparent
    val borderColor = when {
        focused -> palette.focusRing
        selected -> accentColor
        else -> palette.cardDivider
    }
    val checkFg = if (accentColor.luminance() > 0.177f) Color(0xFF061820) else palette.onAccent
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Row(
        modifier = Modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .fillMaxWidth()
            .clip(OnboardingChoiceTileShape)
            .drawWithCache {
                val sw = if (focused) 2.5.dp.toPx() else 1.dp.toPx()
                val half = sw / 2f
                val r = 10.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRoundRect(tileBg, cornerRadius = cr)
                    if (selectedWash != Color.Transparent) {
                        drawRoundRect(selectedWash, cornerRadius = cr)
                    }
                    drawRoundRect(borderColor, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) okArmed[0] = false
            }
            // UI-SH-P1-06: Use onPreviewKeyEvent so canceled confirm KeyUps & repeats are intercepted BEFORE .toggleable().
            .onPreviewKeyEvent { ev ->
                if (!ev.isConfirmKeyPress()) return@onPreviewKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (ev.dialbirdRepeatCount == 0) okArmed[0] = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        val fire = okArmed[0] && !ev.dialbirdIsCanceled
                        okArmed[0] = false
                        if (fire) onClick()
                        true
                    }
                    else -> false
                }
            }
            .toggleable(
                value = selected,
                interactionSource = interactionSource,
                indication = indication,
                role = Role.Checkbox,
                onValueChange = { onClick() },
            )
            .heightIn(min = 52.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = if (LocalDensity.current.fontScale > 1.3f) Alignment.Top else Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (selected) accentColor else Color.Transparent)
                .border(if (selected) 0.dp else 1.5.dp, if (selected) Color.Transparent else DialbirdBorderSubtle, CircleShape)
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                DialbirdCheckGlyph(tint = checkFg, size = 12.dp)
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = DialbirdWhite,
                fontSize = 15.sp,
                fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
