package com.dialbird.app.ui

import android.view.KeyEvent
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.LaunchedEffect
import androidx.activity.compose.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dialbird.app.ToastState
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.LayoutDirection
import com.dialbird.app.LocalIsVoiceSearchAvailable
import com.dialbird.app.LocalLaunchVoiceSearch
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.DialbirdWordmarkFontFamily
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.TabularTextStyle
import androidx.compose.foundation.Image
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.dialbird.app.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.ui.browse.AllChannelsScreen
import com.dialbird.app.ui.browse.FavoritesScreen
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.ui.multiview.MultiViewScreen
import com.dialbird.app.ui.onboarding.OnboardingScreen
import com.dialbird.app.ui.player.PlayerScreen
import com.dialbird.app.ui.settings.SettingsScreen
import com.dialbird.app.ui.sports.SportsScreen
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInk
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTopUtilityRow
import com.dialbird.app.ui.theme.DialbirdWhite
import java.util.TimeZone

@Composable
fun DialbirdRootApp(
    viewModel: MainViewModel,
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (android.graphics.Rect?) -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId) {
        resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
    }
    val navSections = remember(state.multiViewBudget.isMultiViewSupported, state.showOnDemandTab) {
        buildList {
            add(NavSection.TV_GUIDE)
            add(NavSection.SPORTS)
            add(NavSection.FAVORITES)
            add(NavSection.ALL_CHANNELS)
            if (state.multiViewBudget.isMultiViewSupported) {
                add(NavSection.MULTI_VIEW)
            }
            add(NavSection.RECORDINGS)
            if (state.showOnDemandTab) {
                add(NavSection.VOD_LIBRARY)
            }
            add(NavSection.SETTINGS)
        }
    }

    var showPhoneMoreSheet by remember { mutableStateOf(false) }
    var pendingGuideTabFocus by remember { mutableStateOf(false) }
    var showPhoneBottomBarGlobal by remember { mutableStateOf(false) }
    val sectionStates = rememberSaveableStateHolder()
    val sectionRequesters = remember { NavSection.entries.associateWith { FocusRequester() } }
    val onDemandEntryRequester = remember { FocusRequester() }
    val activeTabRequester = sectionRequesters.getValue(state.activeSection)
    val launchVoiceSearch = LocalLaunchVoiceSearch.current
    val isVoiceSearchAvailable = LocalIsVoiceSearchAvailable.current
    val showCastPicker = com.dialbird.app.LocalShowCastPicker.current
    val voiceSearchPrompt = stringResource(R.string.browse_search_voice_prompt)
    val showMiniCastBar = !state.isTvDevice &&
        state.cast.isConnected &&
        !state.singlePlayer.isSinglePlayerOpen &&
        state.onboardingCompleted &&
        !state.showOnboardingOverlay

    // UI-P0-08: Focus the TV_GUIDE tab AFTER recomposition settles on TV_GUIDE (fixes synchronous Back race).
    LaunchedEffect(state.activeSection, pendingGuideTabFocus, state.isTvDevice) {
        if (pendingGuideTabFocus && state.activeSection == NavSection.TV_GUIDE) {
            pendingGuideTabFocus = false
            if (state.isTvDevice) {
                kotlinx.coroutines.delay(24L)
                runCatching { sectionRequesters.getValue(NavSection.TV_GUIDE).requestFocus() }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onKeyEvent { ev ->
                if (!state.onboardingCompleted || state.showOnboardingOverlay) return@onKeyEvent false
                val native = ev.nativeKeyEvent
                // UI-P1-03: Let TV users trigger an active Undo/action toast directly via MENU / BUTTON_Y without leaving EPG.
                if (state.isTvDevice && viewModel.toastState.value?.action != null &&
                    (native.keyCode == KeyEvent.KEYCODE_MENU || native.keyCode == KeyEvent.KEYCODE_BUTTON_Y)
                ) {
                    if (native.action == KeyEvent.ACTION_UP && !native.isCanceled) {
                        viewModel.invokeToastAction()
                    }
                    return@onKeyEvent true
                }
                when (native.keyCode) {
                    KeyEvent.KEYCODE_GUIDE -> {
                        if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                            showPhoneMoreSheet = false
                            if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                            viewModel.selectSection(NavSection.TV_GUIDE)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_TV -> {
                        if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                            showPhoneMoreSheet = false
                            if (state.singlePlayer.isSinglePlayerOpen && !state.singlePlayer.isLiveStream) {
                                viewModel.closeSinglePlayer()
                                viewModel.selectSection(NavSection.TV_GUIDE)
                            } else if (!state.singlePlayer.isSinglePlayerOpen) {
                                viewModel.selectSection(NavSection.TV_GUIDE)
                            }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_SEARCH -> {
                        if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                            showPhoneMoreSheet = false
                            if (isVoiceSearchAvailable && launchVoiceSearch != null) {
                                launchVoiceSearch(voiceSearchPrompt) { spoken ->
                                    if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                                    viewModel.setDirectorySearchQuery(spoken)
                                    viewModel.selectSection(NavSection.ALL_CHANNELS)
                                }
                            } else {
                                if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                                viewModel.selectSection(NavSection.ALL_CHANNELS)
                            }
                        }
                        true
                    }
                    else -> false
                }
            },
    ) {
        if (!state.onboardingCompleted || state.showOnboardingOverlay) {
            OnboardingScreen(state = state, viewModel = viewModel)
        } else if (state.singlePlayer.isSinglePlayerOpen) {
            androidx.compose.runtime.CompositionLocalProvider(
                com.dialbird.app.ui.theme.LocalVideoOverlaySurface provides true,
            ) {
                PlayerScreen(
                    viewModel = viewModel,
                    state = state,
                    activeTimeZone = activeTimeZone,
                    onEnterPip = onEnterPip,
                    onRotatePlayback = onRotatePlayback,
                    onVideoBoundsChange = onVideoBoundsChange,
                )
            }
        } else {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .let {
                        if (state.isTvDevice) it else it.safeDrawingPadding().imePadding()
                    },
            ) {
                val shortWindow = !state.isTvDevice && maxHeight < 480.dp
                val rootDensity = LocalDensity.current
                val rootIme = WindowInsets.ime
                val keyboardVisible by remember(shortWindow, rootDensity, rootIme) {
                    androidx.compose.runtime.derivedStateOf { shortWindow && rootIme.getBottom(rootDensity) > 0 }
                }
                val isPhoneCompact = !state.isTvDevice && (maxWidth < 600.dp || shortWindow)
                // UI-P1-04: Medium tablets (600-839dp) get a permanent compact 84dp rail; expanded (>=840dp) get a 188dp rail.
                val isMediumTablet = !state.isTvDevice && !isPhoneCompact && maxWidth < 840.dp
                val showRail = !state.isTvDevice && !isPhoneCompact
                val railCompact = isMediumTablet
                val railWidth = if (railCompact) 84.dp else 188.dp
                val showPhoneBottomBar = isPhoneCompact && !(shortWindow && keyboardVisible)
                LaunchedEffect(showPhoneBottomBar) { showPhoneBottomBarGlobal = showPhoneBottomBar }
                val immersive = state.isTvDevice && state.activeSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty()
                val safeX = if (state.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive).dp else 0.dp
                val safeY = if (state.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive).dp else 0.dp

                BackHandler(
                    enabled = PlayQualityPolicies.shouldInterceptRootBack(
                        hasReminderBanner = state.activeReminderBanner != null,
                        tabletDrawerOpen = false,
                        isRootSection = state.activeSection == NavSection.TV_GUIDE,
                    )
                ) {
                    when {
                        state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
                        state.activeSection != NavSection.TV_GUIDE -> {
                            pendingGuideTabFocus = true
                            viewModel.selectSection(NavSection.TV_GUIDE)
                        }
                    }
                }

                // Keep one content host in composition while navigation changes around it.
                Row(Modifier.fillMaxSize().padding(horizontal = safeX, vertical = safeY)) {
                    if (showRail) {
                        DialbirdNavigationRail(
                            sections = navSections,
                            activeSection = state.activeSection,
                            onSelectSection = viewModel::selectSection,
                            compact = railCompact,
                            modifier = Modifier.fillMaxHeight().width(railWidth),
                        )
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (state.isTvDevice && !immersive) {
                            ClubhouseNavigation(
                                sections = navSections,
                                selected = state.activeSection,
                                sectionRequesters = sectionRequesters,
                                activeContentDownRequester = if (state.activeSection == NavSection.VOD_LIBRARY) onDemandEntryRequester else null,
                                requestInitialFocus = !state.pendingContentFocusRestore && !state.pendingDirectoryFocusRestore,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                isSyncing = state.isSyncing,
                                hasSyncError = state.sources.any { it.enabled && it.lastSyncError.isNotBlank() },
                                hasEnabledSources = state.sources.any { it.enabled },
                                onSelect = viewModel::selectSection,
                            )
                        }
                        Column(
                            Modifier.weight(1f).fillMaxWidth()
                                .padding(horizontal = if (isPhoneCompact) 12.dp else 16.dp, vertical = if (shortWindow) 2.dp else 8.dp),
                            verticalArrangement = Arrangement.spacedBy(if (shortWindow) 2.dp else 8.dp),
                        ) {
                            // UI-P1-02: Render compact single-line top bar in short landscape windows instead of hiding all header chrome.
                            if (!state.isTvDevice) {
                                DialbirdTopUtilityRow(
                                    state = state,
                                    syncStatusTextFlow = viewModel.syncStatusText,
                                    activeTimeZone = activeTimeZone,
                                    isPhoneCompact = isPhoneCompact,
                                    compactLandscape = shortWindow,
                                    showMenuButton = false,
                                    onRefresh = { viewModel.syncAllSources() },
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                sectionStates.SaveableStateProvider(state.activeSection.name) {
                                    SectionContentHost(
                                        state = state,
                                        viewModel = viewModel,
                                        activeTimeZone = activeTimeZone,
                                        isPhoneCompact = isPhoneCompact,
                                        onDemandEntryRequester = onDemandEntryRequester,
                                        onDemandTabRequester = sectionRequesters[NavSection.VOD_LIBRARY],
                                    )
                                }
                            }
                        }
                        if (showMiniCastBar && !immersive) {
                            com.dialbird.app.cast.CastMiniControllerBar(
                                castState = state.cast,
                                onOpenRemote = { viewModel.openCastRemotePlayer() },
                                onTogglePlayPause = { viewModel.toggleCastPlayPause() },
                                onDisconnect = { viewModel.disconnectCast() },
                                modifier = Modifier.padding(
                                    horizontal = if (isPhoneCompact) 10.dp else 16.dp,
                                    vertical = 4.dp,
                                ),
                            )
                        }
                        if (showPhoneBottomBar) {
                            PhoneBottomNavBar(state.activeSection, viewModel::selectSection) { showPhoneMoreSheet = true }
                        }
                    }
                }
            }
        }

        if (showPhoneMoreSheet) {
            PhoneMoreDialog(
                multiViewSupported = state.multiViewBudget.isMultiViewSupported,
                showOnDemand = state.showOnDemandTab,
                canSync = state.sources.any { it.enabled } && !state.isSyncing,
                showCastOption = !state.isTvDevice && state.cast.isSupported && showCastPicker != null,
                isCastConnected = state.cast.isConnected,
                activeSection = state.activeSection,
                onSelectSection = { sec ->
                    showPhoneMoreSheet = false
                    viewModel.selectSection(sec)
                },
                onOpenCastPicker = {
                    showPhoneMoreSheet = false
                    showCastPicker?.invoke()
                },
                onSyncNow = {
                    showPhoneMoreSheet = false
                    viewModel.syncAllSources()
                },
                onDismiss = { showPhoneMoreSheet = false },
            )
        }

        if (state.showCastCredentialWarning && !state.isTvDevice && !state.parent.restricted) {
            com.dialbird.app.cast.CastCredentialWarningDialog(
                onCancel = viewModel::cancelCastCredentialWarning,
                onContinue = viewModel::confirmCastCredentialWarning,
            )
        }

        // Restore TV focus when transient overlays dismiss (U-N1); immersive Multi-View handles its own tile focus restore.
        val isTvImmersiveMultiView = state.isTvDevice &&
            state.activeSection == NavSection.MULTI_VIEW &&
            state.multiView.tileChannels.isNotEmpty()
        RestoreFocusOnOverlayDismiss(
            overlayOpen = state.activeReminderBanner != null,
            restoreTarget = activeTabRequester,
            enabled = state.isTvDevice && !state.singlePlayer.isSinglePlayerOpen && !isTvImmersiveMultiView,
        )

        // Global Scheduled Reminder Countdown Banner
        state.activeReminderBanner?.let { banner ->
            val dismissFocus = remember(banner.reminder.reminderId) { FocusRequester() }
            LaunchedEffect(banner.reminder.reminderId, state.isTvDevice) {
                if (state.isTvDevice) {
                    kotlinx.coroutines.delay(40L)
                    runCatching { dismissFocus.requestFocus() }
                }
            }
            androidx.compose.runtime.CompositionLocalProvider(
                com.dialbird.app.ui.theme.LocalVideoOverlaySurface provides false,
            ) {
                val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
                val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .safeDrawingPadding()
                        .padding(top = if (state.isTvDevice) 32.dp else 12.dp, end = if (state.isTvDevice) 48.dp else 12.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .widthIn(max = 360.dp)
                        .clip(DialbirdShapeCard)
                        .drawWithCache {
                            val sw = 1.5.dp.toPx()
                            val half = sw / 2f
                            val r = 12.dp.toPx()
                            val cr = CornerRadius(r, r)
                            val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                            val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                            val stroke = Stroke(width = sw)
                            val stripeW = 3.dp.toPx()
                            val stripeX = if (isRtl) size.width - stripeW else 0f
                            val fill = palette.cardFocused
                            val border = palette.accentText.copy(alpha = 0.80f)
                            val stripe = palette.liveGreen
                            onDrawBehind {
                                drawRoundRect(fill, cornerRadius = cr)
                                drawRect(stripe, topLeft = Offset(stripeX, 0f), size = Size(stripeW, size.height))
                                drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                            }
                        }
                        .padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // The 1 Hz countdown is collected only inside this leaf (state slicing 2b),
                    // so each tick recomposes one Text instead of the whole root.
                    ReminderBannerHeadline(
                        missed = banner.missed,
                        countdownFlow = viewModel.reminderCountdown,
                    )
                    Text(
                        text = banner.reminder.title,
                        color = DialbirdWhite,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (banner.channelTitle.isNotBlank()) {
                        Text(
                            text = banner.channelTitle,
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DialbirdActionPill(stringResource(R.string.nav_reminder_tune_now), selected = true, accentTint = DialbirdLiveGreen) {
                            viewModel.tuneActiveReminderBanner()
                        }
                        DialbirdActionPill(stringResource(R.string.common_dismiss), focusRequester = dismissFocus) {
                            viewModel.dismissReminderBanner()
                        }
                    }
                }
            }
        }

        val onVideo = state.singlePlayer.isSinglePlayerOpen ||
            (state.activeSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty())
        DialbirdToastOverlay(
            toastStateFlow = viewModel.toastState,
            isTvDevice = state.isTvDevice,
            onVideo = onVideo,
            showMiniCastBar = showMiniCastBar,
            showPhoneBottomBarGlobal = showPhoneBottomBarGlobal,
            onSetDismissPaused = viewModel::setToastDismissPaused,
            onInvokeAction = viewModel::invokeToastAction,
            onDismiss = viewModel::dismissToast,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun DialbirdToastOverlay(
    toastStateFlow: StateFlow<ToastState?>,
    isTvDevice: Boolean,
    onVideo: Boolean,
    showMiniCastBar: Boolean,
    showPhoneBottomBarGlobal: Boolean,
    onSetDismissPaused: (Boolean) -> Unit,
    onInvokeAction: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeToast by toastStateFlow.collectAsStateWithLifecycle()
    val toast = activeToast ?: return
    val msg = toast.message
    val action = toast.action
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val effectivePalette = if (onVideo && !palette.isDark) com.dialbird.app.ui.theme.BroadcastOledDarkPalette else palette
    val toastDensity = LocalDensity.current
    val toastIme = WindowInsets.ime
    val imeVisibleNow by remember(showPhoneBottomBarGlobal, isTvDevice, toastDensity, toastIme) {
        androidx.compose.runtime.derivedStateOf {
            !isTvDevice && showPhoneBottomBarGlobal && toastIme.getBottom(toastDensity) > 0
        }
    }
    var undoFocused by remember(msg, action) { mutableStateOf(false) }
    var dismissFocused by remember(msg, action) { mutableStateOf(false) }
    val toastAnyFocused = undoFocused || dismissFocused
    LaunchedEffect(toastAnyFocused) {
        onSetDismissPaused(toastAnyFocused)
    }
    BackHandler(enabled = action != null && toastAnyFocused) {
        onDismiss()
    }
    val toastBottomPad = when {
        isTvDevice -> 28.dp
        showMiniCastBar && showPhoneBottomBarGlobal -> 136.dp
        showMiniCastBar -> 84.dp
        showPhoneBottomBarGlobal && !imeVisibleNow -> 72.dp
        else -> 16.dp
    }
    val toastHorizontalPad = if (isTvDevice) 48.dp else 20.dp
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Row(
        modifier = modifier
            .safeDrawingPadding().imePadding()
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(
                bottom = toastBottomPad,
                start = toastHorizontalPad,
                end = toastHorizontalPad,
            )
            .clip(DialbirdShapeCard)
            .drawWithCache {
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = 12.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val stripeW = 3.dp.toPx()
                val stripeX = if (isRtl) size.width - stripeW else 0f
                val fill = if (onVideo) effectivePalette.overlayCard else palette.cardFocused
                val border = if (onVideo) effectivePalette.overlayBorder else palette.borderSubtle
                val stripe = effectivePalette.accentText
                onDrawBehind {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawRect(stripe, topLeft = Offset(stripeX, 0f), size = Size(stripeW, size.height))
                    drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .padding(start = 18.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = msg,
            color = if (onVideo) effectivePalette.overlayText else palette.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        action?.let { act ->
            androidx.compose.runtime.CompositionLocalProvider(
                com.dialbird.app.ui.theme.LocalVideoOverlaySurface provides onVideo,
            ) {
                val actionLabel = if (isTvDevice) {
                    stringResource(R.string.a11y_tv_menu_action_hint, act.label)
                } else {
                    act.label
                }
                DialbirdActionPill(
                    label = actionLabel,
                    selected = true,
                    accentTint = effectivePalette.accent,
                    maxLines = 1,
                    onPillFocusChanged = { focused -> undoFocused = focused },
                ) {
                    onInvokeAction()
                }
                DialbirdActionPill(
                    label = stringResource(R.string.common_dismiss),
                    selected = false,
                    maxLines = 1,
                    onPillFocusChanged = { focused -> dismissFocused = focused },
                ) {
                    onDismiss()
                }
            }
        }
    }
}

@Composable
private fun SectionContentHost(
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    onDemandEntryRequester: FocusRequester? = null,
    onDemandTabRequester: FocusRequester? = null,
) {
    when (state.activeSection) {
        NavSection.TV_GUIDE -> TvGuideScreen(
            state = state,
            viewModel = viewModel,
            activeTimeZone = activeTimeZone,
            isPhoneCompact = isPhoneCompact,
        )
        NavSection.SPORTS -> SportsScreen(
            state = state,
            viewModel = viewModel,
            activeTimeZone = activeTimeZone,
            isPhoneCompact = isPhoneCompact,
        )
        NavSection.FAVORITES -> FavoritesScreen(
            state = state,
            viewModel = viewModel,
            activeTimeZone = activeTimeZone,
            isPhoneCompact = isPhoneCompact,
        )
        NavSection.ALL_CHANNELS -> AllChannelsScreen(
            state = state,
            viewModel = viewModel,
            activeTimeZone = activeTimeZone,
            isPhoneCompact = isPhoneCompact,
        )
        NavSection.MULTI_VIEW -> MultiViewScreen(
            state = state,
            viewModel = viewModel,
        )
        NavSection.RECORDINGS -> com.dialbird.app.ui.recording.RecordingsScreen(state, viewModel, activeTimeZone)
        NavSection.VOD_LIBRARY -> com.dialbird.app.ui.vod.OnDemandScreen(
            state = state,
            viewModel = viewModel,
            isPhoneCompact = isPhoneCompact,
            contentEntryFocusRequester = onDemandEntryRequester,
            topTabFocusRequester = onDemandTabRequester,
        )
        NavSection.SETTINGS -> SettingsScreen(
            state = state,
            viewModel = viewModel,
            isPhoneCompact = isPhoneCompact,
        )
    }
}

@Composable
private fun ClubhouseNavigation(
    sections: List<NavSection>,
    selected: NavSection,
    sectionRequesters: Map<NavSection, FocusRequester>,
    activeContentDownRequester: FocusRequester? = null,
    requestInitialFocus: Boolean,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isSyncing: Boolean,
    hasSyncError: Boolean,
    hasEnabledSources: Boolean,
    onSelect: (NavSection) -> Unit,
) {
    LaunchedEffect(Unit) {
        if (requestInitialFocus) {
            runCatching { sectionRequesters[selected]?.requestFocus() }
        }
    }
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val compactBar = sections.size >= 7
    Row(
        Modifier.fillMaxWidth().padding(bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compactBar) 6.dp else 8.dp),
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()).focusGroup().selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compactBar) 2.dp else 4.dp),
        ) {
            Image(painterResource(R.drawable.dialbird_mark), null, Modifier.size(if (compactBar) 28.dp else 35.dp))
            Text(
                stringResource(R.string.app_name),
                color = com.dialbird.app.ui.theme.DialbirdAccentText,
                fontSize = if (compactBar) 20.sp else 25.sp,
                fontFamily = DialbirdWordmarkFontFamily,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.25).sp,
                modifier = Modifier.padding(start = 3.dp, end = if (compactBar) 8.dp else 12.dp),
            )
            sections.forEach { section ->
                androidx.compose.runtime.key(section) {
                    ClubhouseNavTab(
                        section = section,
                        active = section == selected,
                        tabRequester = sectionRequesters[section],
                        activeContentDownRequester = if (section == selected) activeContentDownRequester else null,
                        compact = compactBar,
                        onSelect = onSelect,
                    )
                }
            }
        }
        ClubhouseStatusClock(
            activeTimeZone = activeTimeZone,
            use24Hour = use24Hour,
            isSyncing = isSyncing,
            hasSyncError = hasSyncError,
            hasEnabledSources = hasEnabledSources,
            compact = compactBar,
        )
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(palette.accentText.copy(alpha = 0.35f)))
}

@Composable
private fun ClubhouseNavTab(
    section: NavSection,
    active: Boolean,
    tabRequester: FocusRequester?,
    activeContentDownRequester: FocusRequester?,
    compact: Boolean = false,
    onSelect: (NavSection) -> Unit,
) {
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    var focused by remember { mutableStateOf(false) }
    val label = stringResource(section.shortTitleRes)
    val tabBg = when {
        focused -> palette.cardFocused
        active -> palette.accentText.copy(alpha = 0.12f)
        else -> Color.Transparent
    }
    val tabFg = when {
        active -> palette.accentText
        focused -> palette.textPrimary
        else -> palette.textMuted
    }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Column(
        Modifier
            .then(if (tabRequester != null) Modifier.focusRequester(tabRequester) else Modifier)
            .focusProperties {
                down = activeContentDownRequester ?: FocusRequester.Default
            }
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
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
                onDrawBehind {
                    if (tabBg != Color.Transparent) {
                        drawRoundRect(tabBg, cornerRadius = cr)
                    }
                    if (focused) {
                        drawRoundRect(focusColor, Offset(half, half), insetSize, insetCr, style = stroke)
                    }
                }
            }
            .onFocusChanged { focused = it.isFocused }
            .selectable(
                selected = active,
                interactionSource = interactionSource,
                indication = indication,
                role = Role.Tab,
                onClick = { onSelect(section) },
            )
            .padding(horizontal = if (compact) 7.dp else 10.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            color = tabFg,
            fontSize = if (compact) 13.sp else 14.sp,
            fontWeight = if (active || focused) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        Spacer(
            Modifier
                .width(24.dp)
                .height(2.5.dp)
                .clip(CircleShape)
                .background(if (active) palette.accentText else Color.Transparent),
        )
    }
}

@Composable
private fun ClubhouseStatusClock(
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isSyncing: Boolean,
    hasSyncError: Boolean,
    hasEnabledSources: Boolean,
    compact: Boolean = false,
) {
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val nowSec = com.dialbird.app.ui.theme.LocalMinuteClockEpoch.current / 1000L
    val activeLocale = com.dialbird.app.ui.theme.rememberActiveDialbirdLocale()
    val clockLabel = remember(nowSec, activeTimeZone, use24Hour, activeLocale) {
        com.dialbird.app.ui.theme.formatEpochClock(nowSec, activeTimeZone, use24Hour, activeLocale)
    }
    val statusDesc = when {
        isSyncing -> stringResource(R.string.a11y_sync_status_syncing, clockLabel)
        hasSyncError -> stringResource(R.string.a11y_sync_status_error, clockLabel)
        else -> stringResource(R.string.a11y_sync_status_ready, clockLabel)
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
                liveRegion = LiveRegionMode.Polite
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
            text = if (isSyncing) stringResource(R.string.common_syncing_clock, clockLabel) else clockLabel,
            color = palette.textMuted,
            style = TabularTextStyle,
            fontSize = if (compact) 12.sp else 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun DialbirdNavigationRail(
    sections: List<NavSection>,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val brandName = stringResource(R.string.app_name)
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(
        modifier = modifier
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
            Image(painterResource(R.drawable.dialbird_mark), if (compact) brandName else null, Modifier.size(30.dp))
            if (!compact) {
                Text(
                    text = brandName,
                    color = palette.accentText,
                    fontFamily = DialbirdWordmarkFontFamily,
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
                label = stringResource(if (compact) section.shortTitleRes else section.titleRes),
                selected = selected,
                stacked = compact,
                modifier = Modifier.fillMaxWidth(),
                onClick = { onSelectSection(section) },
            )
        }
    }
}

@Composable
private fun NavigationItem(
    section: NavSection?, label: String, selected: Boolean, stacked: Boolean,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val background = when {
        focused -> palette.cardFocused
        selected -> palette.accentText.copy(alpha = 0.14f)
        else -> Color.Transparent
    }
    val foreground = when {
        selected -> palette.accentText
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
    // UI-P1-01: Never strip navigation labels at high fontScale; gently cap compact stacked nav-bar fontScale to 1.3f.
    val currentDensity = LocalDensity.current
    val text: @Composable () -> Unit = {
        val cappedDensity = if (stacked && currentDensity.fontScale > 1.3f) {
            Density(currentDensity.density, 1.3f)
        } else {
            currentDensity
        }
        CompositionLocalProvider(LocalDensity provides cappedDensity) {
            Text(
                text = label,
                color = if (selected && !focused && !stacked) DialbirdWhite else foreground,
                fontSize = if (stacked) 11.sp else 14.sp,
                lineHeight = if (stacked) 14.sp else 20.sp,
                fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (stacked) {
        Column(
            target.padding(horizontal = 2.dp, vertical = 4.dp),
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

private val phoneTabs = listOf(
    NavSection.TV_GUIDE,
    NavSection.SPORTS,
    NavSection.FAVORITES,
    NavSection.ALL_CHANNELS,
)

private val phoneMoreSections = setOf(
    NavSection.MULTI_VIEW,
    NavSection.RECORDINGS,
    NavSection.VOD_LIBRARY,
    NavSection.SETTINGS,
)

@Composable
private fun PhoneBottomNavBar(
    activeSection: NavSection, onSelectSection: (NavSection) -> Unit, onOpenMore: () -> Unit,
) {
    val dividerColor = DialbirdCardDivider
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(DialbirdDrawerBlack)
            .drawBehind {
                val sw = 1.dp.toPx()
                drawLine(dividerColor, Offset(0f, sw / 2f), Offset(size.width, sw / 2f), strokeWidth = sw)
            }
            .selectableGroup()
            .padding(horizontal = 6.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        phoneTabs.forEach { section ->
            NavigationItem(section, stringResource(section.shortTitleRes), activeSection == section, stacked = true, modifier = Modifier.weight(1f),
                onClick = { onSelectSection(section) })
        }
        NavigationItem(null, stringResource(R.string.common_more), activeSection in phoneMoreSections,
            stacked = true, modifier = Modifier.weight(1f), onClick = onOpenMore)
    }
}

@Composable
private fun PhoneMoreDialog(
    multiViewSupported: Boolean,
    showOnDemand: Boolean = false,
    canSync: Boolean,
    showCastOption: Boolean = false,
    isCastConnected: Boolean = false,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    onOpenCastPicker: () -> Unit = {},
    onSyncNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    AdaptiveDialogScaffold(
        title = stringResource(R.string.common_more),
        onDismissRequest = onDismiss,
        maxWidth = 380.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showCastOption) {
                DialbirdActionPill(
                    label = stringResource(if (isCastConnected) R.string.cast_manage_device else R.string.cast_to_tv),
                    modifier = Modifier.fillMaxWidth(),
                    selected = isCastConnected,
                    accentTint = DialbirdGold,
                    onClick = onOpenCastPicker,
                )
            }
            DialbirdActionPill(stringResource(R.string.nav_recordings), selected = activeSection == NavSection.RECORDINGS,
                modifier = Modifier.fillMaxWidth()) { onSelectSection(NavSection.RECORDINGS) }
            if (showOnDemand) {
                DialbirdActionPill(
                    label = stringResource(R.string.nav_on_demand),
                    modifier = Modifier.fillMaxWidth(),
                    selected = activeSection == NavSection.VOD_LIBRARY,
                    accentTint = DialbirdGold,
                    onClick = { onSelectSection(NavSection.VOD_LIBRARY) },
                )
            }
            if (multiViewSupported) {
                DialbirdActionPill(
                    label = stringResource(R.string.nav_multi_view), modifier = Modifier.fillMaxWidth(),
                    selected = activeSection == NavSection.MULTI_VIEW,
                    accentTint = DialbirdGold,
                    onClick = { onSelectSection(NavSection.MULTI_VIEW) },
                )
            }
            DialbirdActionPill(
                label = stringResource(R.string.nav_settings_and_sources), modifier = Modifier.fillMaxWidth(),
                selected = activeSection == NavSection.SETTINGS,
                accentTint = DialbirdGold,
                onClick = { onSelectSection(NavSection.SETTINGS) },
            )
            DialbirdActionPill(
                label = stringResource(R.string.nav_sync_playlists_and_guide), modifier = Modifier.fillMaxWidth(),
                enabled = canSync,
                onClick = onSyncNow,
            )
        }
    }
}

@Composable
private fun ReminderBannerHeadline(
    missed: Boolean,
    countdownFlow: StateFlow<Int?>,
) {
    val seconds by countdownFlow.collectAsStateWithLifecycle()
    Text(
        text = seconds?.takeUnless { missed }?.let { stringResource(R.string.nav_reminder_tuning_in, it) }
            ?: stringResource(R.string.nav_reminder_missed),
        color = com.dialbird.app.ui.theme.DialbirdAccentText,
        style = TabularTextStyle,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
    )
}
