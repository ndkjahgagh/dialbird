package com.dialbird.app.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.ui.browse.AllChannelsScreen
import com.dialbird.app.ui.browse.FavoritesScreen
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.ui.multiview.MultiViewScreen
import com.dialbird.app.ui.onboarding.OnboardingScreen
import com.dialbird.app.ui.player.PlayerScreen
import com.dialbird.app.ui.settings.SettingsScreen
import com.dialbird.app.ui.sports.SportsScreen
import com.dialbird.app.ui.theme.DialbirdTopUtilityRow
import com.dialbird.app.ui.theme.LocalChannelLogoLoadFailureReporter
import com.dialbird.app.ui.theme.LocalTopNavigation
import com.dialbird.app.ui.vod.LibrarySearchTarget
import com.dialbird.app.ui.vod.LocalLibrarySearch
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Composable
fun DialbirdRootApp(
    viewModel: DialbirdStore,
    onEnterPip: () -> Unit = {},
    onRotatePlayback: () -> Unit = {},
    onVideoBoundsChange: (VideoBoundsPx?) -> Unit = {},
    sectionStates: SaveableStateHolder = rememberSaveableStateHolder(),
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
                    it == NavSection.LOCAL_LIBRARY ||
                    it == NavSection.RECORDINGS ||
                    it == NavSection.MULTI_VIEW ||
                    it == NavSection.SETTINGS
            }.ifEmpty { base }
        } else {
            base
        }
    }
    // Favorites has a Simple TV Home card but no dedicated rail entry.
    val favoritesOpen = state.activeSection == NavSection.FAVORITES && state.enabledModules.iptvLive
    val tvSelected = if (state.activeSection in tvSections || favoritesOpen) state.activeSection
        else tvSections.firstOrNull() ?: NavSection.SETTINGS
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
    val hasEnabledSources = remember(state.sources) { state.sources.any { it.enabled } }
    val hasSyncError = remember(state.sources) { state.sources.any { it.enabled && it.lastSyncError.isNotBlank() } }
    val hasEnabledIptvSource = state.enabledModules.iptvLive && hasEnabledSources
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
    var homeContentHasFocus by remember { mutableStateOf(false) }

    val sectionRequesters = remember { NavSection.entries.associateWith { FocusRequester() } }
    val onDemandEntryRequester = remember { FocusRequester() }
    val homeEntryRequester = remember { FocusRequester() }
    val sectionEntryRequesters = remember(homeEntryRequester, onDemandEntryRequester) {
        NavSection.entries.associateWith { section ->
            when (section) {
                NavSection.HOME -> homeEntryRequester
                NavSection.VOD_LIBRARY -> onDemandEntryRequester
                else -> FocusRequester()
            }
        }
    }
    val activeContentEntry = sectionEntryRequesters.getValue(effectiveSection)
    val librarySearch = remember(effectiveSection, state.activeProfile.id, onDemandEntryRequester) {
        LibrarySearchTarget(onDemandEntryRequester)
    }
    // M259: Track whether homeEntryRequester has an attached node so header/rail fall back to geometric search when scrolled out.
    val homeEntryAttached = remember { mutableStateOf(false) }
    val activeTabRequester = sectionRequesters.getValue(
        if (state.isTvDevice && favoritesOpen) NavSection.HOME else effectiveSection,
    )
    val voiceSearchPrompt = stringResource(Res.string.browse_search_voice_prompt)
    val isSeedBlocked = state.customSeedImportPending || state.customSeedImportError != null
    val isOnboardingVisible = !state.onboardingCompleted || state.showOnboardingOverlay
    val isProfilePickerActive = state.isProfilePickerVisible && state.onboardingCompleted && !state.showOnboardingOverlay
    val isBlockingOverlayActive = isSeedBlocked || isOnboardingVisible || state.isProfileSelectionRequired || isProfilePickerActive
    val showMiniCastBar = !state.isTvDevice &&
        state.cast.isConnected &&
        !state.singlePlayer.isSinglePlayerOpen &&
        state.onboardingCompleted &&
        !state.showOnboardingOverlay
    val isTvImmersiveMultiView = state.isTvDevice &&
        effectiveSection == NavSection.MULTI_VIEW &&
        state.multiView.tileChannels.isNotEmpty()
    val visibleReminderBanner = if (isBlockingOverlayActive) null else state.activeReminderBanner

    LaunchedEffect(state.singlePlayer.isSinglePlayerOpen) {
        if (state.singlePlayer.isSinglePlayerOpen) {
            showPhoneBottomBarGlobal = false
        }
    }

    LaunchedEffect(effectiveSection, pendingRootRailFocus, state.isTvDevice) {
        if (pendingRootRailFocus && effectiveSection == rootSection) {
            if (state.isTvDevice) {
                withFrameNanos { }
                sectionRequesters.getValue(rootSection).requestFocusSafely()
            }
            pendingRootRailFocus = false
        }
    }

    val logoFailureReporter = remember(viewModel) {
        { channelId: String, sourceId: String ->
            viewModel.onChannelLogoLoadFailed(channelId, sourceId)
        }
    }

    CompositionLocalProvider(LocalChannelLogoLoadFailureReporter provides logoFailureReporter) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .dialbirdPlatformBackDispatch()
            .onPreviewKeyEvent { ev ->
                if (!isBlockingOverlayActive && state.isTvDevice && ev.isMenuOrButtonY() &&
                    viewModel.toastState.value?.action != null
                ) {
                    if (ev.type == KeyEventType.KeyUp && !ev.dialbirdIsCanceled) viewModel.invokeToastAction()
                    true
                } else false
            }
            .onKeyEvent { ev ->
                if (isBlockingOverlayActive) return@onKeyEvent false
                val isDown = ev.type == KeyEventType.KeyDown
                val repeatCount = ev.dialbirdRepeatCount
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
                        val canShowVod = DialbirdNavPolicy.canShowVodLibrary(state)
                        val handled = state.enabledModules.iptvLive || canShowVod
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
                            } else if (canShowVod) {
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
        if (isSeedBlocked) {
            CustomSeedBootstrapOverlay(
                pending = state.customSeedImportPending,
                error = state.customSeedImportError,
                recoveryRequired = state.customSeedRecoveryRequired,
                isTvDevice = state.isTvDevice,
                onRetry = viewModel::retryCustomSeedBootstrap,
                onContinue = viewModel::continueAfterCustomSeedFailure,
            )
        } else if (isOnboardingVisible) {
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
                    derivedStateOf { shortWindow && rootIme.getBottom(rootDensity) > 0 }
                }
                val isPhoneCompact = !state.isTvDevice && (maxWidth < 600.dp || shortWindow)
                // Medium tablets use a compact rail. Expanded tablets have room for full labels.
                val isMediumTablet = !state.isTvDevice && !isPhoneCompact && maxWidth < 840.dp
                val wideHeader = !isPhoneCompact && !isTvImmersiveMultiView &&
                    (state.isTvDevice || maxWidth >= 1100.dp)
                // In a short, wide window a bottom bar can take the last complete
                // guide row. Keep phone controls, but move navigation to the side.
                val landscapeRail = shortWindow && maxWidth >= 520.dp && maxWidth > maxHeight
                val showRail = landscapeRail || (!state.isTvDevice && !isPhoneCompact && !wideHeader)
                val railCompact = isMediumTablet || landscapeRail
                val reservePhoneBottomBar = isPhoneCompact && !showRail && !(shortWindow && keyboardVisible) &&
                    !isSeedBlocked && !state.singlePlayer.isSinglePlayerOpen &&
                    state.onboardingCompleted && !state.showOnboardingOverlay
                val showPhoneBottomBar = reservePhoneBottomBar && !isProfilePickerActive &&
                    !state.isProfileSelectionRequired
                var bottomBarHeight by remember(rootDensity) { mutableStateOf(0.dp) }
                LaunchedEffect(showPhoneBottomBar) { showPhoneBottomBarGlobal = showPhoneBottomBar }
                val immersive = isTvImmersiveMultiView
                val safeX = if (state.isTvDevice) PlayQualityPolicies.tvOverscanHorizontalDp(maxWidth.value, immersive).dp else 0.dp
                val safeY = if (state.isTvDevice) PlayQualityPolicies.tvOverscanVerticalDp(maxHeight.value, immersive).dp else 0.dp

                val backMovesHomeToRail = state.isTvDevice &&
                    effectiveSection == NavSection.HOME &&
                    rootSection == NavSection.HOME &&
                    homeContentHasFocus &&
                    visibleReminderBanner == null
                PlatformBackHandler(
                    enabled = visibleReminderBanner == null && (backMovesHomeToRail || PlayQualityPolicies.shouldInterceptRootBack(
                        hasReminderBanner = false,
                        tabletDrawerOpen = false,
                        isRootSection = effectiveSection == rootSection,
                    )),
                ) {
                    when {
                        backMovesHomeToRail -> {
                            sectionRequesters.getValue(NavSection.HOME).requestFocusSafely()
                        }
                        effectiveSection != rootSection -> {
                            if (effectiveSection != NavSection.MULTI_VIEW || !viewModel.playback.returnFromLiveMultiView()) {
                                pendingRootRailFocus = true
                                viewModel.selectSection(rootSection)
                            }
                        }
                    }
                }

                Box(
                    Modifier
                        .fillMaxSize()
                        .let { if (state.isTvDevice) it else it.imePadding() }
                        .padding(horizontal = safeX, vertical = safeY),
                ) {
                    Row(Modifier.fillMaxSize()) {
                        if (showRail) {
                            DialbirdNavigationRail(
                                sections = handheldSections,
                                modules = state.enabledModules,
                                activeSection = effectiveSection,
                                onSelectSection = viewModel::selectSection,
                                compact = railCompact,
                                modifier = Modifier.fillMaxHeight(),
                            )
                        }
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Column(
                                Modifier.weight(1f).fillMaxWidth()
                                    .padding(
                                        horizontal = if (wideHeader && state.isTvDevice) 0.dp else if (isPhoneCompact) 12.dp else 16.dp,
                                        vertical = if (shortWindow || (wideHeader && state.isTvDevice)) 2.dp else 8.dp,
                                    ),
                                verticalArrangement = Arrangement.spacedBy(if (shortWindow || wideHeader) 4.dp else 8.dp),
                            ) {
                                // UI-P1-02: Render compact single-line top bar in short landscape windows instead of hiding all header chrome.
                                if (wideHeader) {
                                    ReimaginedHeader(
                                        state = state,
                                        store = viewModel,
                                        sections = if (state.isTvDevice) tvSections else handheldSections,
                                        selected = effectiveSection,
                                        requesters = sectionRequesters,
                                        entry = activeContentEntry,
                                        searchLibrary = librarySearch.open,
                                        entryAttached = {
                                            when (effectiveSection) {
                                                NavSection.HOME -> homeEntryAttached.value
                                                NavSection.VOD_LIBRARY -> librarySearch.entryAttached
                                                else -> true
                                            }
                                        },
                                        activeTimeZone = activeTimeZone,
                                        hasSyncError = hasSyncError,
                                        hasSources = hasEnabledIptvSource,
                                        compact = this@BoxWithConstraints.maxWidth < 1100.dp,
                                    )
                                } else if (!state.isTvDevice) {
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
                                        effectiveSection = effectiveSection,
                                    )
                                }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .then(
                                            if (effectiveSection != NavSection.HOME && effectiveSection != NavSection.VOD_LIBRARY) {
                                                Modifier.focusRequester(activeContentEntry).focusGroup()
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .onFocusChanged { homeContentHasFocus = effectiveSection == NavSection.HOME && it.hasFocus },
                                ) {
                                    val navigation = if (wideHeader) activeTabRequester else null
                                    CompositionLocalProvider(
                                        LocalTopNavigation provides if (wideHeader) navigation else null,
                                        LocalLibrarySearch provides if (wideHeader) librarySearch else null,
                                    ) {
                                        sectionStates.SaveableStateProvider("${state.activeProfile.id}:${effectiveSection.name}") {
                                            SectionContentHost(
                                                state = state,
                                                activeSection = effectiveSection,
                                                viewModel = viewModel,
                                                activeTimeZone = activeTimeZone,
                                                isPhoneCompact = isPhoneCompact,
                                                homeEntryRequester = homeEntryRequester,
                                                onHomeEntryAttachedChanged = { homeEntryAttached.value = it },
                                                onDemandEntryRequester = onDemandEntryRequester,
                                            )
                                        }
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
                                Box(Modifier.onSizeChanged { bottomBarHeight = with(rootDensity) { it.height.toDp() } }) {
                                    PhoneBottomNavBar(
                                        layout = phoneNavLayout,
                                        modules = state.enabledModules,
                                        activeSection = effectiveSection,
                                        onSelectSection = viewModel::selectSection,
                                        onOpenMore = { showPhoneMoreSheet = true },
                                    )
                                }
                            } else if (reservePhoneBottomBar && isProfilePickerActive) {
                                // Preserve the measured content viewport without leaving hidden navigation interactive.
                                Spacer(Modifier.height(bottomBarHeight))
                            }
                        }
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
                activeSection = effectiveSection,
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

        if (isProfilePickerActive) {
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

        // P01: Global offline alternate-version confirmation prompt (never silently swaps pinned Plex version).
        if (!isBlockingOverlayActive) {
            state.pendingPlexOfflineAlternatePrompt?.let { prompt ->
                com.dialbird.app.ui.vod.PlexOfflineAlternateDialog(
                    prompt = prompt,
                    onConfirmPlayDownloaded = viewModel::confirmPlayPlexOfflineAlternate,
                    onDismiss = viewModel::dismissPlexOfflineAlternatePrompt,
                )
            }
        }

        // Hoist reminder Back interception to root so Back dismisses the banner even during PlayerScreen (UI-SH-P1-02).
        PlatformBackHandler(enabled = visibleReminderBanner != null) {
            viewModel.dismissReminderBanner()
        }

        // Restore TV focus to active rail when ProfilePicker dismisses.
        RestoreFocusOnOverlayDismiss(
            overlayOpen = isProfilePickerActive,
            restoreTarget = activeTabRequester,
            enabled = state.isTvDevice && !state.singlePlayer.isSinglePlayerOpen && !isTvImmersiveMultiView,
        )

        // Restore TV focus back to screen content (not popping open the TV rail) when reminder banner dismisses.
        val onVideo = state.singlePlayer.isSinglePlayerOpen ||
            (effectiveSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty())
        RestoreFocusOnOverlayDismiss(
            overlayOpen = visibleReminderBanner != null,
            restoreTarget = activeContentEntry,
            fallbackTarget = activeTabRequester,
            enabled = state.isTvDevice && !state.singlePlayer.isSinglePlayerOpen && !isTvImmersiveMultiView,
        )

        // Global Scheduled Reminder Countdown Banner (suppressed on onboarding/seed/profile-picker; never steals video focus)
        visibleReminderBanner?.let { banner ->
            GlobalReminderBanner(
                banner = banner,
                countdownFlow = viewModel.reminderCountdown,
                isTvDevice = state.isTvDevice,
                allowAutoFocusOnTv = !state.singlePlayer.isSinglePlayerOpen && !isTvImmersiveMultiView,
                onVideo = onVideo,
                onTuneNow = viewModel::tuneActiveReminderBanner,
                onDismiss = viewModel::dismissReminderBanner,
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }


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
        if (state.activeSection != NavSection.SETTINGS || onVideo) {
            SessionPerformanceOverlay(state.allEnabledChannels.size, Modifier.align(Alignment.TopStart))
        }
    }
    }
}

// Android TV's pivot scrolls even a fully visible action toward the top. Use the
// minimum displacement policy here so that the featured title stays in view.
@OptIn(ExperimentalFoundationApi::class)
private object HomeScrollSpec : BringIntoViewSpec

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SectionContentHost(
    state: MainUiState,
    activeSection: NavSection = state.activeSection,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    homeEntryRequester: FocusRequester,
    onHomeEntryAttachedChanged: (Boolean) -> Unit = {},
    onDemandEntryRequester: FocusRequester? = null,
) {
    when (activeSection) {
        NavSection.HOME -> {
            val scroll = if (state.isTvDevice && !state.simpleTvMode) {
                HomeScrollSpec
            } else LocalBringIntoViewSpec.current
            CompositionLocalProvider(LocalBringIntoViewSpec provides scroll) {
                WatchNowHomeScreen(state, viewModel, homeEntryRequester, onHomeEntryAttachedChanged)
            }
        }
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
        )
        NavSection.LOCAL_LIBRARY -> com.dialbird.app.ui.localmedia.LocalMediaLibraryScreen(
            state = state,
            viewModel = viewModel,
            isPhoneCompact = isPhoneCompact,
        )
        NavSection.SETTINGS -> SettingsScreen(
            state = state,
            viewModel = viewModel,
            isPhoneCompact = isPhoneCompact,
        )
    }
}
