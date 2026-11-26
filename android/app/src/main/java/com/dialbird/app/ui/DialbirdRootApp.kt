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
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.LaunchedEffect
import androidx.activity.compose.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import com.dialbird.app.LocalIsVoiceSearchAvailable
import com.dialbird.app.LocalLaunchVoiceSearch
import com.dialbird.app.ui.theme.ClubhouseFocus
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
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.ui.theme.PlexAtmosphericBackdrop
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexDrawerBlack
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexInk
import com.dialbird.app.ui.theme.PlexLiveGreen
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexTopUtilityRow
import com.dialbird.app.ui.theme.PlexWhite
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
    val navSections = remember(state.multiViewBudget.isMultiViewSupported) {
        buildList {
            add(NavSection.TV_GUIDE)
            add(NavSection.SPORTS)
            add(NavSection.FAVORITES)
            add(NavSection.ALL_CHANNELS)
            if (state.multiViewBudget.isMultiViewSupported) {
                add(NavSection.MULTI_VIEW)
            }
            add(NavSection.RECORDINGS)
            add(NavSection.SETTINGS)
        }
    }

    val defaultAccent = PlexGold
    var atmospherePrimary by remember { mutableStateOf(Color(0xFF1F2937)) }
    var atmosphereAccent by remember { mutableStateOf(defaultAccent) }
    var tabletDrawerOpen by remember { mutableStateOf(false) }
    var showPhoneMoreSheet by remember { mutableStateOf(false) }
    var exitArmed by remember { mutableStateOf(false) }
    LaunchedEffect(exitArmed, state.activeSection) {
        if (exitArmed) { kotlinx.coroutines.delay(2_000L); exitArmed = false }
    }
    val sectionStates = rememberSaveableStateHolder()
    val railFocusRequester = remember { FocusRequester() }
    val launchVoiceSearch = LocalLaunchVoiceSearch.current
    val isVoiceSearchAvailable = LocalIsVoiceSearchAvailable.current
    val voiceSearchPrompt = stringResource(R.string.browse_search_voice_prompt)
    val pressBackToExitMsg = stringResource(R.string.common_press_back_again_exit)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onKeyEvent { ev ->
                if (!state.onboardingCompleted || state.showOnboardingOverlay) return@onKeyEvent false
                val native = ev.nativeKeyEvent
                when (native.keyCode) {
                    KeyEvent.KEYCODE_GUIDE -> {
                        if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                            tabletDrawerOpen = false
                            showPhoneMoreSheet = false
                            if (state.singlePlayer.isSinglePlayerOpen) viewModel.closeSinglePlayer()
                            viewModel.selectSection(NavSection.TV_GUIDE)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_TV -> {
                        if (native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) {
                            tabletDrawerOpen = false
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
                            tabletDrawerOpen = false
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
            val bgPrimary = if (state.activeSection == NavSection.SPORTS) atmospherePrimary else Color(0xFF1A2233)
            val bgAccent = if (state.activeSection == NavSection.SPORTS) atmosphereAccent else PlexGold
            PlexAtmosphericBackdrop(
                primary = bgPrimary,
                accent = bgAccent,
                modifier = Modifier.fillMaxSize(),
            )

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .let {
                        if (state.isTvDevice) it else it.safeDrawingPadding().imePadding()
                    },
            ) {
                val shortWindow = !state.isTvDevice && maxHeight < 480.dp
                val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                val isPhoneCompact = !state.isTvDevice && (maxWidth < 600.dp || shortWindow)
                val isTablet = !state.isTvDevice && !isPhoneCompact && maxWidth < 840.dp
                val immersive = state.isTvDevice && state.activeSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty()
                val showRail = !state.isTvDevice && !isPhoneCompact && !isTablet
                val railWidth = if (state.isTvDevice) 174.dp else 100.dp
                val safeX = if (state.isTvDevice) if (immersive) 0.dp else maxWidth * 0.03f else 0.dp
                val safeY = if (state.isTvDevice) if (immersive) 0.dp else maxHeight * 0.025f else 0.dp
                LaunchedEffect(isTablet) { if (!isTablet) tabletDrawerOpen = false }

                BackHandler(
                    enabled = state.activeReminderBanner != null ||
                        tabletDrawerOpen ||
                        state.activeSection != NavSection.TV_GUIDE ||
                        !exitArmed
                ) {
                    when {
                        state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
                        tabletDrawerOpen -> tabletDrawerOpen = false
                        state.activeSection != NavSection.TV_GUIDE -> {
                            viewModel.selectSection(NavSection.TV_GUIDE)
                            runCatching { railFocusRequester.requestFocus() }
                        }
                        else -> {
                            exitArmed = true
                            if (state.isTvDevice) {
                                runCatching { railFocusRequester.requestFocus() }
                            }
                            viewModel.showToast(pressBackToExitMsg)
                        }
                    }
                }

                // Keep one content host in composition while navigation changes around it.
                Row(Modifier.fillMaxSize().padding(horizontal = safeX, vertical = safeY)) {
                    if (showRail) {
                        PlexNavigationRail(
                            sections = navSections, activeSection = state.activeSection,
                            onSelectSection = viewModel::selectSection,
                            compact = !state.isTvDevice,
                            requestInitialFocus = state.isTvDevice && !state.pendingContentFocusRestore && !state.pendingDirectoryFocusRestore,
                            modifier = Modifier.focusRequester(railFocusRequester).fillMaxHeight().width(railWidth),
                        )
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (state.isTvDevice && !immersive) {
                            ClubhouseNavigation(
                                sections = navSections,
                                selected = state.activeSection,
                                requester = railFocusRequester,
                                requestInitialFocus = !state.pendingContentFocusRestore && !state.pendingDirectoryFocusRestore,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                isSyncing = state.isSyncing,
                                hasSyncError = state.sources.any { it.enabled && it.lastSyncError.isNotBlank() },
                                onSelect = viewModel::selectSection,
                            )
                        }
                        Column(
                            Modifier.weight(1f).fillMaxWidth()
                                .padding(horizontal = if (isPhoneCompact) 12.dp else 16.dp, vertical = if (shortWindow) 2.dp else 8.dp),
                            verticalArrangement = Arrangement.spacedBy(if (shortWindow) 2.dp else 8.dp),
                        ) {
                            if (!shortWindow && !state.isTvDevice) {
                                PlexTopUtilityRow(
                                    state = state, activeTimeZone = activeTimeZone, isPhoneCompact = isPhoneCompact,
                                    showMenuButton = isTablet, onToggleMenu = { tabletDrawerOpen = true },
                                    onRefresh = { viewModel.syncAllSources() },
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                sectionStates.SaveableStateProvider(state.activeSection.name) {
                                    SectionContentHost(
                                        state, viewModel, activeTimeZone, isPhoneCompact,
                                    ) { primary, accent ->
                                        atmospherePrimary = primary
                                        atmosphereAccent = accent
                                    }
                                }
                            }
                        }
                        if (isPhoneCompact && !(shortWindow && keyboardVisible)) {
                            PhoneBottomNavBar(state.activeSection, viewModel::selectSection) { showPhoneMoreSheet = true }
                        }
                    }
                }
                if (isTablet && tabletDrawerOpen) {
                    AdaptiveDialog(onDismissRequest = { tabletDrawerOpen = false }, maxWidth = 260.dp) {
                        PlexNavigationRail(
                            sections = navSections,
                            activeSection = state.activeSection,
                            onSelectSection = { sec -> tabletDrawerOpen = false; viewModel.selectSection(sec) },
                            requestInitialFocus = true,
                            modifier = Modifier.width(260.dp),
                        )
                    }
                }
            }
        }

        if (showPhoneMoreSheet) {
            PhoneMoreDialog(
                multiViewSupported = state.multiViewBudget.isMultiViewSupported,
                canSync = state.sources.any { it.enabled } && !state.isSyncing,
                activeSection = state.activeSection,
                onSelectSection = { sec ->
                    showPhoneMoreSheet = false
                    viewModel.selectSection(sec)
                },
                onSyncNow = {
                    showPhoneMoreSheet = false
                    viewModel.syncAllSources()
                },
                onDismiss = { showPhoneMoreSheet = false },
            )
        }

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
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .safeDrawingPadding()
                        .padding(top = if (state.isTvDevice) 32.dp else 12.dp, end = if (state.isTvDevice) 48.dp else 12.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .widthIn(max = 360.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(PlexCardSurface)
                        .border(2.dp, com.dialbird.app.ui.theme.PlexAccentText, RoundedCornerShape(12.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = banner.secondsRemaining?.let { tabularNumbersText(stringResource(R.string.nav_reminder_tuning_in, it)) }
                            ?: AnnotatedString(stringResource(R.string.nav_reminder_missed)),
                        color = com.dialbird.app.ui.theme.PlexAccentText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = banner.reminder.title,
                        color = PlexWhite,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (banner.channelTitle.isNotBlank()) {
                        Text(
                            text = banner.channelTitle,
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PlexActionPill(stringResource(R.string.nav_reminder_tune_now), selected = true, accentTint = PlexLiveGreen) {
                            viewModel.tuneActiveReminderBanner()
                        }
                        PlexActionPill(stringResource(R.string.common_dismiss), focusRequester = dismissFocus) {
                            viewModel.dismissReminderBanner()
                        }
                    }
                }
            }
        }

        // Global Toast Overlay
        state.toastMessage?.let { msg ->
            val onVideo = state.singlePlayer.isSinglePlayerOpen ||
                (state.activeSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty())
            val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
            var dismissedToast by remember(msg, state.toastAction) { mutableStateOf(false) }
            var undoFocused by remember(msg, state.toastAction) { mutableStateOf(false) }
            var dismissFocused by remember(msg, state.toastAction) { mutableStateOf(false) }
            val toastAnyFocused = undoFocused || dismissFocused
            LaunchedEffect(toastAnyFocused) {
                viewModel.setToastDismissPaused(toastAnyFocused)
            }
            if (!dismissedToast) {
                BackHandler(enabled = state.toastAction != null && toastAnyFocused) {
                    dismissedToast = true
                    viewModel.setToastDismissPaused(false)
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .safeDrawingPadding().imePadding()
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .padding(bottom = if (state.isTvDevice) 28.dp else 72.dp, start = 20.dp, end = 20.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (onVideo) palette.overlayCard else palette.card)
                        .border(1.dp, if (onVideo) palette.overlayBorder else palette.accentText.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = msg,
                        color = if (onVideo) palette.overlayText else palette.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    state.toastAction?.let { act ->
                        androidx.compose.runtime.CompositionLocalProvider(
                            com.dialbird.app.ui.theme.LocalVideoOverlaySurface provides onVideo,
                        ) {
                            PlexActionPill(
                                label = act.label,
                                selected = true,
                                accentTint = PlexGold,
                                onPillFocusChanged = { focused -> undoFocused = focused },
                            ) {
                                viewModel.invokeToastAction()
                            }
                            PlexActionPill(
                                label = stringResource(R.string.common_dismiss),
                                selected = false,
                                onPillFocusChanged = { focused -> dismissFocused = focused },
                            ) {
                                dismissedToast = true
                                viewModel.setToastDismissPaused(false)
                            }
                        }
                    }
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
    onAtmosphereChange: (Color, Color) -> Unit,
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
            onAtmosphereChange = onAtmosphereChange,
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
    requester: FocusRequester,
    requestInitialFocus: Boolean,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isSyncing: Boolean,
    hasSyncError: Boolean,
    onSelect: (NavSection) -> Unit,
) {
    LaunchedEffect(Unit) { if (requestInitialFocus) requester.requestFocus() }
    var nowSec by remember { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    LaunchedEffect(Unit) {
        while (true) {
            nowSec = System.currentTimeMillis() / 1000L
            val waitMs = 60_000L - (System.currentTimeMillis() % 60_000L)
            kotlinx.coroutines.delay(waitMs.coerceAtLeast(1_000L))
        }
    }
    val activeLocale = com.dialbird.app.ui.theme.rememberActiveDialbirdLocale()
    val clockLabel = remember(nowSec, activeTimeZone, use24Hour, activeLocale) {
        com.dialbird.app.ui.theme.formatEpochClock(nowSec, activeTimeZone, use24Hour, activeLocale)
    }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Image(painterResource(R.drawable.dialbird_mark), null, Modifier.size(35.dp))
            Text(stringResource(R.string.app_name), color = com.dialbird.app.ui.theme.PlexAccentText, fontSize = 25.sp, fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 3.dp, end = 12.dp))
            sections.forEach { section ->
                val active = section == selected
                var focused by remember(section) { mutableStateOf(false) }
                val label = stringResource(section.shortTitleRes)
                Column(Modifier.then(if (active) Modifier.focusRequester(requester) else Modifier)
                    .border(2.dp, if (focused) ClubhouseFocus else Color.Transparent, RoundedCornerShape(5.dp))
                    .onFocusChanged { focused = it.isFocused }
                    .selectable(active, role = Role.Tab, onClick = { onSelect(section) })
                    .heightIn(min = 44.dp).padding(horizontal = 9.dp),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, color = if (active || focused) com.dialbird.app.ui.theme.PlexAccentText else PlexTextMuted,
                        fontSize = 14.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                    Spacer(Modifier.height(3.dp))
                    Spacer(Modifier.width(20.dp).height(2.dp).background(if (active) com.dialbird.app.ui.theme.PlexAccentText else Color.Transparent))
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(end = 6.dp),
        ) {
            val dotColor = when {
                isSyncing -> com.dialbird.app.ui.theme.PlexAccentText
                hasSyncError -> com.dialbird.app.ui.theme.PlexRose
                else -> PlexLiveGreen
            }
            Box(Modifier.size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(dotColor))
            Text(
                text = tabularNumbersText(if (isSyncing) stringResource(R.string.common_syncing_clock, clockLabel) else clockLabel),
                color = PlexTextMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(com.dialbird.app.ui.theme.PlexAccentText.copy(alpha = 0.35f)))
}

@Composable
private fun PlexNavigationRail(
    requestInitialFocus: Boolean,
    sections: List<NavSection>,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val selectedRequester = remember { FocusRequester() }
    val initialSection = activeSection.takeIf { it in sections } ?: sections.firstOrNull()
    val brandName = stringResource(R.string.app_name)
    LaunchedEffect(Unit) { if (requestInitialFocus && initialSection != null) selectedRequester.requestFocus() }
    Column(
        modifier = modifier.background(PlexDrawerBlack, RoundedCornerShape(12.dp))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (compact) 4.dp else 9.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = if (compact) Arrangement.Center else Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(painterResource(R.drawable.dialbird_mark), if (compact) brandName else null, Modifier.size(30.dp))
            if (!compact) Text(brandName, color = PlexWhite, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(4.dp))
        sections.forEach { section ->
            val selected = section == activeSection
            NavigationItem(
                section = section, label = stringResource(section.titleRes), selected = selected, stacked = compact,
                modifier = Modifier.fillMaxWidth().then(if (section == initialSection) Modifier.focusRequester(selectedRequester) else Modifier),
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
    val background = when {
        focused -> PlexWhite
        selected -> com.dialbird.app.ui.theme.PlexAccentText.copy(alpha = 0.14f)
        else -> Color.Transparent
    }
    val focusedFg = if (palette.isDark) Color(0xFF0A110E) else PlexInk
    val foreground = if (focused) focusedFg else if (selected) com.dialbird.app.ui.theme.PlexAccentText else PlexTextMuted
    val iconOnly = stacked && LocalDensity.current.fontScale > 1.3f
    val target = modifier.then(if (iconOnly) Modifier.semantics { contentDescription = label } else Modifier)
        .clip(RoundedCornerShape(9.dp))
        .background(background)
        .onFocusChanged { focused = it.isFocused }
        .selectable(selected = selected, role = Role.Tab, onClick = onClick)
        .heightIn(min = 48.dp)
    val icon: @Composable () -> Unit = {
        if (section != null) PlexSectionIcon(section, foreground, size = 20.dp)
        else Canvas(Modifier.size(20.dp)) {
            repeat(3) { index ->
                drawCircle(foreground, size.width * 0.08f, Offset(size.width * (0.2f + index * 0.3f), size.height / 2f))
            }
        }
    }
    val text: @Composable () -> Unit = {
        Text(label, color = if (selected && !focused && !stacked) PlexWhite else foreground,
            fontSize = if (stacked) 11.sp else 14.sp, lineHeight = if (stacked) 16.sp else 20.sp,
            fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (stacked) {
        Column(target.padding(horizontal = 2.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
            icon()
            if (!iconOnly) text()
        }
    } else {
        Row(target.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            icon()
            if (!iconOnly) text()
        }
    }
}

private val phoneTabs = listOf(
    NavSection.TV_GUIDE,
    NavSection.SPORTS,
    NavSection.FAVORITES,
    NavSection.ALL_CHANNELS,
)

@Composable
private fun PhoneBottomNavBar(
    activeSection: NavSection, onSelectSection: (NavSection) -> Unit, onOpenMore: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().background(PlexDrawerBlack).padding(horizontal = 6.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        phoneTabs.forEach { section ->
            NavigationItem(section, stringResource(section.shortTitleRes), activeSection == section, stacked = true, modifier = Modifier.weight(1f),
                onClick = { onSelectSection(section) })
        }
        NavigationItem(null, stringResource(R.string.common_more), activeSection in setOf(NavSection.MULTI_VIEW, NavSection.RECORDINGS, NavSection.SETTINGS),
            stacked = true, modifier = Modifier.weight(1f), onClick = onOpenMore)
    }
}

@Composable
private fun PhoneMoreDialog(
    multiViewSupported: Boolean,
    canSync: Boolean,
    activeSection: NavSection,
    onSelectSection: (NavSection) -> Unit,
    onSyncNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 380.dp) {
        Column(
            modifier = Modifier
                .widthIn(max = 380.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, com.dialbird.app.ui.theme.PlexBorderSubtle, RoundedCornerShape(14.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.common_more), color = PlexWhite, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
            }
            PlexActionPill(stringResource(R.string.nav_recordings), selected = activeSection == NavSection.RECORDINGS,
                modifier = Modifier.fillMaxWidth()) { onSelectSection(NavSection.RECORDINGS) }
            if (multiViewSupported) {
                PlexActionPill(
                    label = stringResource(R.string.nav_multi_view), modifier = Modifier.fillMaxWidth(),
                    selected = activeSection == NavSection.MULTI_VIEW,
                    accentTint = PlexGold,
                    onClick = { onSelectSection(NavSection.MULTI_VIEW) },
                )
            }
            PlexActionPill(
                label = stringResource(R.string.nav_settings_and_sources), modifier = Modifier.fillMaxWidth(),
                selected = activeSection == NavSection.SETTINGS,
                accentTint = PlexGold,
                onClick = { onSelectSection(NavSection.SETTINGS) },
            )
            PlexActionPill(
                label = stringResource(R.string.nav_sync_playlists_and_guide), modifier = Modifier.fillMaxWidth(),
                enabled = canSync,
                onClick = onSyncNow,
            )
        }
    }
}

private fun tabularNumbersText(raw: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < raw.length) {
        val start = i
        val isNum = raw[i] in '0'..'9' || raw[i] == ':'
        while (i < raw.length && (raw[i] in '0'..'9' || raw[i] == ':') == isNum) {
            i++
        }
        val segment = raw.substring(start, i)
        if (isNum) {
            withStyle(SpanStyle(fontFeatureSettings = "tnum")) {
                append(segment)
            }
        } else {
            append(segment)
        }
    }
}
