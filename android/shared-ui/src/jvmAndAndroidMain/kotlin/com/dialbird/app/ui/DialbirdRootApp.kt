package com.dialbird.app.ui

import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.ToastState
import com.dialbird.app.ui.browse.AllChannelsScreen
import com.dialbird.app.ui.browse.FavoritesScreen
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.ui.multiview.MultiViewScreen
import com.dialbird.app.ui.onboarding.OnboardingScreen
import com.dialbird.app.ui.player.PlayerScreen
import com.dialbird.app.ui.settings.SettingsScreen
import com.dialbird.app.ui.sports.SportsScreen
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdShapeControl
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTopUtilityRow
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.DialbirdWordmarkFontFamily
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import kotlinx.coroutines.flow.StateFlow
import java.util.TimeZone

@Composable
fun DialbirdRootApp(
    viewModel: DialbirdStore,
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (VideoBoundsPx?) -> Unit = {},
) = ProvidePlatformBackHost {
    val state by viewModel.uiState.collectAsStateMultiplatform()
    val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId, SystemTimeZoneRevision.current) {
        resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
    }
    val handheldSections = remember(
        state.enabledModules,
        state.multiViewBudget.isMultiViewSupported,
        state.showOnDemandTab,
    ) {
        DialbirdNavPolicy.handheldSectionsFor(state)
    }

    val tvSections = remember(
        state.enabledModules,
        state.multiViewBudget.isMultiViewSupported,
        state.showOnDemandTab,
        state.simpleTvMode,
    ) {
        val base = DialbirdNavPolicy.tvSectionsFor(state)
        if (state.simpleTvMode) {
            base.filter {
                it == NavSection.HOME ||
                    it == NavSection.TV_GUIDE ||
                    it == NavSection.VOD_LIBRARY ||
                    it == NavSection.RECORDINGS ||
                    it == NavSection.SETTINGS
            }.ifEmpty { base }
        } else {
            base
        }
    }
    val tvSelected = if (state.activeSection in tvSections) state.activeSection else (tvSections.firstOrNull() ?: NavSection.SETTINGS)
    val handheldSelected = if (state.activeSection in handheldSections) state.activeSection else (handheldSections.firstOrNull() ?: NavSection.SETTINGS)
    val effectiveSection = if (state.isTvDevice) tvSelected else handheldSelected
    val rootSection = remember(state.isTvDevice, state.enabledModules, tvSections, handheldSections) {
        DialbirdNavPolicy.rootSectionFor(state, tvSections, handheldSections)
    }
    LaunchedEffect(state.isTvDevice, state.activeSection, effectiveSection) {
        if (state.activeSection != effectiveSection) {
            viewModel.selectSection(effectiveSection)
        }
    }
    val launchVoiceSearch = LocalLaunchVoiceSearch.current
    val isVoiceSearchAvailable = LocalIsVoiceSearchAvailable.current
    val showCastPicker = LocalShowCastPicker.current
    val castUi = LocalCastUiSlot.current
    val showCastOption = !state.isTvDevice && state.cast.isSupported && showCastPicker != null
    val hasEnabledIptvSource = state.enabledModules.iptvLive && state.sources.any { it.enabled }
    val canSyncIptv = hasEnabledIptvSource && !state.isSyncing
    val phoneNavLayout = remember(handheldSections, showCastOption, hasEnabledIptvSource, state.enabledModules.iptvLive) {
        DialbirdNavPolicy.phoneBottomLayoutFor(
            handheldSections = handheldSections,
            showCastOption = showCastOption,
            canSync = hasEnabledIptvSource,
            iptvLive = state.enabledModules.iptvLive,
        )
    }

    var showPhoneMoreSheet by remember { mutableStateOf(false) }
    var pendingRootRailFocus by remember { mutableStateOf(false) }
    var showPhoneBottomBarGlobal by remember { mutableStateOf(false) }
    val sectionStates = rememberSaveableStateHolder()
    val sectionRequesters = remember { NavSection.entries.associateWith { FocusRequester() } }
    val onDemandEntryRequester = remember { FocusRequester() }
    val homeEntryRequester = remember { FocusRequester() }
    val activeTabRequester = sectionRequesters.getValue(effectiveSection)
    val voiceSearchPrompt = stringResource(Res.string.browse_search_voice_prompt)
    val showMiniCastBar = !state.isTvDevice &&
        state.cast.isConnected &&
        !state.singlePlayer.isSinglePlayerOpen &&
        state.onboardingCompleted &&
        !state.showOnboardingOverlay

    LaunchedEffect(state.activeSection, pendingRootRailFocus, state.isTvDevice) {
        if (pendingRootRailFocus && state.activeSection == rootSection) {
            if (state.isTvDevice) {
                withFrameNanos { }
                runCatching { sectionRequesters.getValue(rootSection).requestFocus() }
            }
            pendingRootRailFocus = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .dialbirdPlatformBackDispatch()
            .onKeyEvent { ev ->
                if (!state.onboardingCompleted || state.showOnboardingOverlay) return@onKeyEvent false
                val isDown = ev.type == KeyEventType.KeyDown
                val isUp = ev.type == KeyEventType.KeyUp
                val repeatCount = ev.dialbirdRepeatCount
                val isCanceled = ev.dialbirdIsCanceled
                // UI-P1-03: Let TV users trigger an active Undo/action toast directly via MENU / BUTTON_Y without leaving EPG.
                if (state.isTvDevice && viewModel.toastState.value?.action != null && ev.isMenuOrButtonY()) {
                    if (isUp && !isCanceled) {
                        viewModel.invokeToastAction()
                    }
                    return@onKeyEvent true
                }
                when {
                    ev.isGuideKey() -> {
                        if (state.enabledModules.iptvLive && isDown && repeatCount == 0) {
                            showPhoneMoreSheet = false
                            if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                            viewModel.selectSection(NavSection.TV_GUIDE)
                        }
                        state.enabledModules.iptvLive
                    }
                    ev.isTvKey() -> {
                        if (state.enabledModules.iptvLive && isDown && repeatCount == 0) {
                            showPhoneMoreSheet = false
                            if (state.singlePlayer.isSinglePlayerOpen && !state.singlePlayer.isLiveStream) {
                                viewModel.closeSinglePlayer()
                                viewModel.selectSection(NavSection.TV_GUIDE)
                            } else if (!state.singlePlayer.isSinglePlayerOpen) {
                                viewModel.selectSection(NavSection.TV_GUIDE)
                            }
                        }
                        state.enabledModules.iptvLive
                    }
                    ev.isSearchKey() -> {
                        val handled = state.enabledModules.iptvLive || state.enabledModules.hasAnyVod
                        if (handled && isDown && repeatCount == 0) {
                            showPhoneMoreSheet = false
                            if (state.enabledModules.iptvLive) {
                                if (isVoiceSearchAvailable && launchVoiceSearch != null) {
                                    launchVoiceSearch(voiceSearchPrompt) { spoken ->
                                        if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                                        if (state.isTvDevice) {
                                            viewModel.openChannelSearch(spoken)
                                        } else {
                                            viewModel.setDirectorySearchQuery(spoken)
                                            viewModel.selectSection(NavSection.ALL_CHANNELS)
                                        }
                                    }
                                } else {
                                    if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                                    if (state.isTvDevice) {
                                        viewModel.openChannelSearch(state.guideSearchQuery.ifBlank { state.directorySearchQuery })
                                    } else {
                                        viewModel.selectSection(NavSection.ALL_CHANNELS)
                                    }
                                }
                            } else {
                                if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                                viewModel.selectSection(NavSection.VOD_LIBRARY)
                            }
                        }
                        handled
                    }
                    else -> false
                }
            },
    ) {
        if (state.customSeedImportPending || state.customSeedImportError != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 460.dp)
                        .fillMaxWidth()
                        .clip(DialbirdShapeCard)
                        .background(DialbirdCardSurface)
                        .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (state.customSeedImportPending) {
                        CircularProgressIndicator(color = DialbirdGold)
                        Text(
                            text = stringResource(Res.string.common_loading),
                            color = DialbirdWhite,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else {
                        val err = state.customSeedImportError.orEmpty()
                        Text(
                            text = stringResource(Res.string.common_error_prefix, err),
                            color = DialbirdRose,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_retry),
                                selected = true,
                                accentTint = DialbirdGold,
                            ) {
                                viewModel.retryCustomSeedBootstrap()
                            }
                            if (!state.customSeedRecoveryRequired) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.common_continue),
                                ) {
                                    viewModel.continueAfterCustomSeedFailure()
                                }
                            }
                        }
                    }
                }
            }
        } else if (!state.onboardingCompleted || state.showOnboardingOverlay) {
            OnboardingScreen(state = state, viewModel = viewModel)
        } else if (state.singlePlayer.isSinglePlayerOpen) {
            PlayerScreen(
                viewModel = viewModel,
                state = state,
                activeTimeZone = activeTimeZone,
                onEnterPip = onEnterPip,
                onRotatePlayback = onRotatePlayback,
                onVideoBoundsChange = onVideoBoundsChange,
            )
        } else {
            // Measure window size classes before imePadding so opening the software keyboard on
            // landscape tablets/foldables never shrinks maxHeight into shortWindow / isPhoneCompact.
            val staticSafeInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .let {
                        if (state.isTvDevice) it else it.windowInsetsPadding(staticSafeInsets)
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
                val overlayTakesFullscreen = state.customSeedImportPending ||
                    state.customSeedImportError != null ||
                    state.singlePlayer.isSinglePlayerOpen ||
                    !state.onboardingCompleted ||
                    (state.isProfilePickerVisible && !state.showOnboardingOverlay)
                val showPhoneBottomBar = isPhoneCompact && !(shortWindow && keyboardVisible) && !overlayTakesFullscreen
                LaunchedEffect(showPhoneBottomBar) { showPhoneBottomBarGlobal = showPhoneBottomBar }
                val immersive = state.isTvDevice && state.activeSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty()
                val safeX = if (state.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive).dp else 0.dp
                val safeY = if (state.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive).dp else 0.dp

                PlatformBackHandler(
                    enabled = PlayQualityPolicies.shouldInterceptRootBack(
                        hasReminderBanner = state.activeReminderBanner != null,
                        tabletDrawerOpen = false,
                        isRootSection = state.activeSection == rootSection,
                    )
                ) {
                    when {
                        state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
                        state.activeSection != rootSection -> {
                            pendingRootRailFocus = true
                            viewModel.selectSection(rootSection)
                        }
                    }
                }

                val showTvRail = state.isTvDevice && !immersive
                Box(
                    Modifier
                        .fillMaxSize()
                        .let { if (state.isTvDevice) it else it.imePadding() }
                        .padding(horizontal = safeX, vertical = safeY),
                ) {
                    Row(Modifier.fillMaxSize().padding(start = if (showTvRail) TvRailGutter else 0.dp)) {
                        if (showRail) {
                            DialbirdNavigationRail(
                                sections = handheldSections,
                                modules = state.enabledModules,
                                activeSection = state.activeSection,
                                onSelectSection = viewModel::selectSection,
                                compact = railCompact,
                                modifier = Modifier.fillMaxHeight().width(railWidth),
                            )
                        }
                        Column(Modifier.weight(1f).fillMaxHeight()) {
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
                                        onOpenProfilePicker = { viewModel.openProfilePicker() },
                                        onOpenSources = { viewModel.selectSection(NavSection.SETTINGS) },
                                    )
                                }
                                Box(Modifier.weight(1f).fillMaxWidth()) {
                                    sectionStates.SaveableStateProvider("${state.activeProfile.id}:${effectiveSection.name}") {
                                        SectionContentHost(
                                            state = state,
                                            activeSection = effectiveSection,
                                            viewModel = viewModel,
                                            activeTimeZone = activeTimeZone,
                                            isPhoneCompact = isPhoneCompact,
                                            homeEntryRequester = homeEntryRequester,
                                            onDemandEntryRequester = onDemandEntryRequester,
                                            onDemandNavigationRequester = if (showTvRail) activeTabRequester else null,
                                        )
                                    }
                                }
                            }
                            if (showMiniCastBar && !immersive && castUi != null) {
                                castUi.MiniBar(
                                    store = viewModel,
                                    onOpenRemote = { viewModel.openCastRemotePlayer() },
                                    modifier = Modifier.padding(
                                        horizontal = if (isPhoneCompact) 10.dp else 16.dp,
                                        vertical = 4.dp,
                                    ),
                                )
                            }
                            if (showPhoneBottomBar) {
                                PhoneBottomNavBar(
                                    layout = phoneNavLayout,
                                    modules = state.enabledModules,
                                    activeSection = state.activeSection,
                                    onSelectSection = viewModel::selectSection,
                                    onOpenMore = { showPhoneMoreSheet = true },
                                )
                            }
                        }
                    }
                    if (showTvRail) {
                        TvNavigationRail(
                            sections = tvSections,
                            selected = tvSelected,
                            requesters = sectionRequesters,
                            contentEntry = when (state.activeSection) {
                                NavSection.HOME -> homeEntryRequester
                                NavSection.VOD_LIBRARY -> onDemandEntryRequester
                                else -> null
                            },
                            requestInitialFocus = !state.pendingContentFocusRestore && !state.pendingDirectoryFocusRestore,
                            activeTimeZone = activeTimeZone,
                            state = state,
                            onSelect = viewModel::selectSection,
                            onOpenProfilePicker = viewModel::openProfilePicker,
                        )
                    }
                }
            }
        }

        if (showPhoneMoreSheet) {
            PhoneMoreDialog(
                moreSections = phoneNavLayout.moreSections,
                modules = state.enabledModules,
                canSync = canSyncIptv,
                showCastOption = showCastOption,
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

        if (state.isProfilePickerVisible && state.onboardingCompleted && !state.showOnboardingOverlay) {
            ProfilePickerDialog(
                state = state,
                onSwitchProfile = { profileId, kidsExitPin, targetPin -> viewModel.switchProfile(profileId, kidsExitPin, targetPin) },
                onCreateProfile = { name, color, isKids, groupsJson, countryJson, pin ->
                    viewModel.createProfile(
                        name = name,
                        avatarColor = color,
                        isKidsProfile = isKids,
                        allowedGroupsJson = groupsJson,
                        countryFilterJson = countryJson,
                        pin = pin,
                    )
                },
                onDismiss = viewModel::dismissProfilePicker,
                onVerifyKidsExitPin = { pin -> viewModel.verifyKidsExitPin(pin) },
                pinLockoutSeconds = { gate -> viewModel.pinLockoutRemainingSeconds(gate) },
            )
        }

        if (state.showCastCredentialWarning && !state.isTvDevice && !state.effectiveParentRules.restricted && castUi != null) {
            castUi.CredentialWarningDialog(
                onCancel = viewModel::cancelCastCredentialWarning,
                onContinue = viewModel::confirmCastCredentialWarning,
            )
        }

        // Restore TV focus when transient overlays dismiss (U-N1); immersive Multi-View handles its own tile focus restore.
        val isTvImmersiveMultiView = state.isTvDevice &&
            state.activeSection == NavSection.MULTI_VIEW &&
            state.multiView.tileChannels.isNotEmpty()
        RestoreFocusOnOverlayDismiss(
            overlayOpen = state.activeReminderBanner != null ||
                (state.isProfilePickerVisible && state.onboardingCompleted && !state.showOnboardingOverlay),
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
                        DialbirdActionPill(stringResource(Res.string.nav_reminder_tune_now), selected = true, accentTint = DialbirdLiveGreen) {
                            viewModel.tuneActiveReminderBanner()
                        }
                        DialbirdActionPill(stringResource(Res.string.common_dismiss), focusRequester = dismissFocus) {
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
    val activeToast by toastStateFlow.collectAsStateMultiplatform()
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
    val currentSetDismissPaused = rememberUpdatedState(onSetDismissPaused)
    DisposableEffect(toastAnyFocused) {
        currentSetDismissPaused.value(toastAnyFocused)
        onDispose {
            if (toastAnyFocused) currentSetDismissPaused.value(false)
        }
    }
    PlatformBackHandler(enabled = action != null && toastAnyFocused) {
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
                    stringResource(Res.string.a11y_tv_menu_action_hint, act.label)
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
                    label = stringResource(Res.string.common_dismiss),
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
    activeSection: NavSection = state.activeSection,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    homeEntryRequester: FocusRequester,
    onDemandEntryRequester: FocusRequester? = null,
    onDemandNavigationRequester: FocusRequester? = null,
) {
    when (activeSection) {
        NavSection.HOME -> WatchNowHomeScreen(state, viewModel, homeEntryRequester)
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
            navigationFocusRequester = onDemandNavigationRequester,
        )
        NavSection.SETTINGS -> SettingsScreen(
            state = state,
            viewModel = viewModel,
            isPhoneCompact = isPhoneCompact,
        )
    }
}

/** The expanded rail overlays a fixed gutter so the guide never reflows under focus. */
@Composable
private fun TvNavigationRail(
    sections: List<NavSection>,
    selected: NavSection,
    requesters: Map<NavSection, FocusRequester>,
    contentEntry: FocusRequester?,
    requestInitialFocus: Boolean,
    activeTimeZone: TimeZone,
    state: MainUiState,
    onSelect: (NavSection) -> Unit,
    onOpenProfilePicker: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    LaunchedEffect(Unit) {
        if (requestInitialFocus) {
            withFrameNanos { }
            val enteredHome = selected == NavSection.HOME &&
                runCatching { contentEntry?.requestFocus() == true }.getOrDefault(false)
            if (!enteredHome) {
                val targetRequester = requesters[selected]
                if (targetRequester != null) {
                    val focused = runCatching { targetRequester.requestFocus() }.getOrDefault(false)
                    if (!focused) {
                        withFrameNanos { }
                        runCatching { targetRequester.requestFocus() }
                    }
                }
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxHeight()
            .width(if (expanded) 198.dp else TvRailGutter)
            .background(palette.drawer, DialbirdShapeCard)
            .onFocusChanged { expanded = it.hasFocus }
            .focusGroup()
            .verticalScroll(rememberScrollState())
            .selectableGroup()
            .padding(horizontal = 6.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 9.dp, top = 4.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Image(painterResource(Res.drawable.dialbird_mark), null, Modifier.size(30.dp))
            if (expanded) {
                Text(
                    stringResource(Res.string.app_name),
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.textPrimary,
                    maxLines = 1,
                )
            }
        }
        sections.forEach { section ->
            key(section) {
                val label = stringResource(DialbirdNavPolicy.tvRailLabelRes(section, state.enabledModules))
                NavigationItem(
                    section = section,
                    label = label,
                    selected = selected == section,
                    stacked = false,
                    iconOnly = !expanded,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(requesters.getValue(section))
                        .focusProperties {
                            if (selected == section && contentEntry != null) end = contentEntry
                        },
                    onClick = { onSelect(section) },
                )
            }
        }
        if (expanded) {
            if (state.profiles.size > 1) {
                Spacer(Modifier.height(4.dp))
                DialbirdActionPill(
                    label = if (state.activeProfile.isKidsProfile) {
                        "${state.activeProfile.name} · ${stringResource(Res.string.profiles_kids_badge)}"
                    } else {
                        state.activeProfile.name
                    },
                    selected = state.activeProfile.isKidsProfile,
                    accentTint = if (state.activeProfile.isKidsProfile) DialbirdLiveGreen else DialbirdGold,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onOpenProfilePicker,
                )
            }
            Spacer(Modifier.height(4.dp))
            ClubhouseStatusClock(
                activeTimeZone = activeTimeZone,
                use24Hour = state.use24HourTime,
                isSyncing = state.isSyncing,
                hasSyncError = state.sources.any { it.enabled && it.lastSyncError.isNotBlank() },
                hasEnabledSources = state.sources.any { it.enabled },
                compact = true,
            )
        }
    }
}

private val TvRailGutter = 60.dp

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
private fun DialbirdNavigationRail(
    sections: List<NavSection>,
    modules: com.dialbird.app.data.config.EnabledAppModules,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val brandName = stringResource(Res.string.app_name)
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
            Image(painterResource(Res.drawable.dialbird_mark), if (compact) brandName else null, Modifier.size(30.dp))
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
                label = stringResource(DialbirdNavPolicy.navLabelRes(section, modules, compact = compact)),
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
    modifier: Modifier = Modifier, iconOnly: Boolean = false, onClick: () -> Unit,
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
        .then(if (iconOnly) Modifier.semantics { contentDescription = label } else Modifier)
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
            horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(10.dp),
        ) {
            icon()
            if (!iconOnly) text()
        }
    }
}

@Composable
private fun PhoneBottomNavBar(
    layout: PhoneNavLayout,
    modules: com.dialbird.app.data.config.EnabledAppModules,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    onOpenMore: () -> Unit,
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
        layout.bottomTabs.forEach { section ->
            NavigationItem(
                section = section,
                label = stringResource(DialbirdNavPolicy.navLabelRes(section, modules, compact = true)),
                selected = activeSection == section,
                stacked = true,
                modifier = Modifier.weight(1f),
                onClick = { onSelectSection(section) },
            )
        }
        if (layout.showMoreButton) {
            NavigationItem(
                section = null,
                label = stringResource(Res.string.common_more),
                selected = activeSection in layout.moreSections,
                stacked = true,
                modifier = Modifier.weight(1f),
                onClick = onOpenMore,
            )
        }
    }
}

@Composable
private fun PhoneMoreDialog(
    moreSections: Set<NavSection>,
    modules: com.dialbird.app.data.config.EnabledAppModules,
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
        title = stringResource(Res.string.common_more),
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
                    label = stringResource(if (isCastConnected) Res.string.cast_manage_device else Res.string.cast_to_tv),
                    modifier = Modifier.fillMaxWidth(),
                    selected = isCastConnected,
                    accentTint = DialbirdGold,
                    onClick = onOpenCastPicker,
                )
            }
            moreSections.forEach { sec ->
                val labelRes = when {
                    sec == NavSection.SETTINGS -> Res.string.nav_settings_and_sources
                    else -> DialbirdNavPolicy.navLabelRes(sec, modules, compact = false)
                }
                DialbirdActionPill(
                    label = stringResource(labelRes),
                    modifier = Modifier.fillMaxWidth(),
                    selected = activeSection == sec,
                    accentTint = DialbirdGold,
                    onClick = { onSelectSection(sec) },
                )
            }
            if (modules.iptvLive) {
                DialbirdActionPill(
                    label = stringResource(Res.string.nav_sync_playlists_and_guide),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = canSync,
                    onClick = onSyncNow,
                )
            }
        }
    }
}

@Composable
private fun ReminderBannerHeadline(
    missed: Boolean,
    countdownFlow: StateFlow<Int?>,
) {
    val seconds by countdownFlow.collectAsStateMultiplatform()
    Text(
        text = seconds?.takeUnless { missed }?.let { stringResource(Res.string.nav_reminder_tuning_in, it) }
            ?: stringResource(Res.string.nav_reminder_missed),
        color = com.dialbird.app.ui.theme.DialbirdAccentText,
        style = TabularTextStyle,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
    )
}
