package com.dialbird.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.LocalLaunchDvrFolderPicker
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.ProfileEditorDialog
import com.dialbird.app.ui.ProfilePinPromptDialog
import com.dialbird.app.ui.ProfileSwitchPinFlow
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requiresPinForKidsUnlock
import com.dialbird.app.ui.requiresPinForProfileSwitch
import com.dialbird.app.ui.settings.cards.AddExtraEpgDialog
import com.dialbird.app.ui.settings.cards.AllHiddenChannelsDialog
import com.dialbird.app.ui.settings.cards.AppearanceSettingsCard
import com.dialbird.app.ui.settings.cards.AudioSettingsCard
import com.dialbird.app.ui.settings.cards.BackgroundSyncSettingsCard
import com.dialbird.app.ui.settings.cards.CaptionStyleDialog
import com.dialbird.app.ui.settings.cards.ChannelFiltersSettingsCard
import com.dialbird.app.ui.settings.cards.DvrSettingsCard
import com.dialbird.app.ui.settings.cards.ExtraEpgSettingsCard
import com.dialbird.app.ui.settings.cards.GuideAndMultiViewSettingsCard
import com.dialbird.app.ui.settings.cards.HelpPrivacySettingsCard
import com.dialbird.app.ui.settings.cards.HiddenChannelsSettingsCard
import com.dialbird.app.ui.settings.cards.OnDemandSettingsCard
import com.dialbird.app.ui.settings.cards.ParentalSettingsCard
import com.dialbird.app.ui.settings.cards.PersonalizationBackupSettingsCard
import com.dialbird.app.ui.settings.cards.PlaybackSettingsCard
import com.dialbird.app.ui.settings.cards.ProfilesSettingsCard
import com.dialbird.app.ui.settings.cards.RemoteKeyMappingDialog
import com.dialbird.app.ui.settings.cards.SourcesSettingsCard
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.vm.ProfileController
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

/**
 * D-39: the "Tunneled Video Playback (Android TV)" toggle only applies to Android's MediaCodec path.
 * Hidden on Desktop (sdkInt == 0); shown on Android TV, and on other Android devices only while
 * the flag is already on so it can still be turned off.
 */
internal fun showTunneledPlaybackToggle(sdkInt: Int, isTvDevice: Boolean, tunneledPlayback: Boolean): Boolean =
    sdkInt > 0 && (isTvDevice || tunneledPlayback)

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    isPhoneCompact: Boolean = false,
) {
    var pinOpen by remember { mutableStateOf(false) }
    var restrictionsOpen by remember { mutableStateOf(false) }
    var editorTarget by remember { mutableStateOf<SourceEditorTarget?>(null) }
    var pendingDeleteSource by remember { mutableStateOf<PlaylistSourceEntity?>(null) }
    var pendingDeleteExtraEpg by remember { mutableStateOf<ExtraEpgSourceEntity?>(null) }
    var showFeedback by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var showBackupModal by remember { mutableStateOf(false) }
    var showRemoteKeyModal by remember { mutableStateOf(false) }
    var showCaptionStyleModal by remember { mutableStateOf(false) }
    var showAddExtraEpgModal by remember { mutableStateOf(false) }
    var showSmbDvrModal by remember { mutableStateOf(false) }
    var showJellyfinModal by remember { mutableStateOf(false) }
    var confirmDisconnectJellyfin by remember { mutableStateOf(false) }
    var showPlexSignInModal by remember { mutableStateOf(false) }
    var showPlexHomeSwitcherModal by remember { mutableStateOf(false) }
    var confirmDisconnectPlex by remember { mutableStateOf(false) }
    var showCountryFilterModal by remember { mutableStateOf(false) }
    var showTitleOptimizerWordsModal by remember { mutableStateOf(false) }
    var filterGroupsSource by remember { mutableStateOf<PlaylistSourceEntity?>(null) }
    var showTvCloneImport by remember { mutableStateOf(false) }
    var showTvCloneShareDialog by remember { mutableStateOf(false) }
    var confirmDisablePin by remember { mutableStateOf(false) }
    var showAllHiddenDialog by remember { mutableStateOf(false) }
    var showKidsUnlockPinDialog by remember { mutableStateOf(false) }
    var showCreateProfileDialog by remember { mutableStateOf(false) }
    var editingProfileTarget by remember { mutableStateOf<UserProfileEntity?>(null) }
    var pendingDeleteProfile by remember { mutableStateOf<UserProfileEntity?>(null) }
    var pendingSwitchPinProfile by remember { mutableStateOf<UserProfileEntity?>(null) }
    var pendingDeleteAuthProfile by remember { mutableStateOf<UserProfileEntity?>(null) }

    val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId, SystemTimeZoneRevision.current) {
        resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isAndroidPlatform = PlatformSystemInfo.sdkInt > 0
    val isTouchMode = !state.isTvDevice && LocalInputModeManager.current.inputMode == InputMode.Touch
    val launchDvrFolderPicker = LocalLaunchDvrFolderPicker.current
    val focusRestore = rememberTvFocusRestoreScope()
    val gridState = rememberLazyGridState()
    val jumpScope = rememberCoroutineScope()
    val syncDrafts = rememberUserSyncDrafts(state.userSyncConfig, state.activeProfile.id)

    val cardAnchorRequesters = remember { SettingsCardId.entries.associateWith { FocusRequester() } }
    var lastMarkedCard by remember { mutableStateOf<SettingsCardId?>(null) }
    fun markFocus(key: String, card: SettingsCardId) {
        lastMarkedCard = card
        focusRestore.mark(key)
    }

    val targets = remember(state.activeProfile.id) { SettingTarget.entries.associateWith { FocusRequester() } }
    val bringIntoViewRequesters = remember(state.activeProfile.id) {
        SettingTarget.entries.associateWith { BringIntoViewRequester() }
    }
    var searchOpen by remember(targets) { mutableStateOf(false) }
    var searchQuery by remember(targets) { mutableStateOf("") }
    var unavailable by remember(targets) { mutableStateOf(false) }
    var pendingJump by remember(targets) { mutableStateOf<SettingTarget?>(null) }
    var highlightedTarget by remember(targets) { mutableStateOf<SettingTarget?>(null) }
    // Suppress RestoreFocusOnOverlayDismiss when closing SettingsSearchDialog to jump to a target.
    var suppressNextFocusRestore by remember(targets) { mutableStateOf(false) }

    val anyModalOpen = pinOpen || restrictionsOpen || searchOpen || editorTarget != null ||
        pendingDeleteSource != null || pendingDeleteExtraEpg != null || showFeedback || showPrivacy || showLicenses ||
        showBackupModal || showRemoteKeyModal || showCaptionStyleModal || showAddExtraEpgModal ||
        showSmbDvrModal || showJellyfinModal || confirmDisconnectJellyfin ||
        showPlexSignInModal || showPlexHomeSwitcherModal || confirmDisconnectPlex ||
        showCountryFilterModal || showTitleOptimizerWordsModal ||
        filterGroupsSource != null || showTvCloneImport || showTvCloneShareDialog ||
        state.lanSetup.isActive || confirmDisablePin || showAllHiddenDialog ||
        showKidsUnlockPinDialog || showCreateProfileDialog || editingProfileTarget != null ||
        pendingDeleteProfile != null || pendingSwitchPinProfile != null || pendingDeleteAuthProfile != null

    // P1-12: Supply enclosing card fallback so deleting/disconnecting a focused button never strands TV focus.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = anyModalOpen,
        restoreTargetProvider = {
            if (suppressNextFocusRestore || pendingJump != null) null else focusRestore.restoreTarget()
        },
        fallbackTargetProvider = {
            if (suppressNextFocusRestore || pendingJump != null) {
                null
            } else {
                lastMarkedCard?.let { cardAnchorRequesters[it] } ?: cardAnchorRequesters[SettingsCardId.MODULES]
            }
        },
        enabled = state.isTvDevice,
    )
    LaunchedEffect(anyModalOpen) {
        if (anyModalOpen) suppressNextFocusRestore = false
    }

    // P0-02 / P0-05: Stop LAN onboarding / TV Clone HTTPS server immediately when settings become restricted.
    LaunchedEffect(state.isMutationRestricted, state.lanSetup.isActive) {
        if (state.isMutationRestricted && state.lanSetup.isActive) {
            viewModel.stopLanOnboarding()
        }
    }
    LaunchedEffect(state.isMutationRestricted) {
        if (state.isMutationRestricted) {
            restrictionsOpen = false
            searchOpen = false
            pendingJump = null
            editorTarget = null
            pendingDeleteSource = null
            pendingDeleteExtraEpg = null
            showFeedback = false
            showPrivacy = false
            showLicenses = false
            showBackupModal = false
            showRemoteKeyModal = false
            showCaptionStyleModal = false
            showAddExtraEpgModal = false
            showSmbDvrModal = false
            if (showJellyfinModal) viewModel.cancelJellyfinQuickConnect()
            showJellyfinModal = false
            confirmDisconnectJellyfin = false
            if (showPlexSignInModal) viewModel.cancelPlexAuth()
            showPlexSignInModal = false
            showPlexHomeSwitcherModal = false
            confirmDisconnectPlex = false
            showCountryFilterModal = false
            showTitleOptimizerWordsModal = false
            filterGroupsSource = null
            showTvCloneImport = false
            showTvCloneShareDialog = false
            confirmDisablePin = false
            showAllHiddenDialog = false
            showCreateProfileDialog = false
            editingProfileTarget = null
            pendingDeleteProfile = null
            pendingSwitchPinProfile = null
            pendingDeleteAuthProfile = null
        }
    }

    if (pinOpen) ParentPinDialog(viewModel, create = !state.parent.enabled) { pinOpen = false }
    if (showKidsUnlockPinDialog) {
        ProfilePinPromptDialog(
            title = stringResource(Res.string.profiles_unlock_kids_settings),
            subtitle = stringResource(Res.string.profiles_kids_locked_body),
            onSubmitPin = { pin -> viewModel.unlockKidsSettings(pin) },
            onSuccess = { showKidsUnlockPinDialog = false },
            onDismiss = { showKidsUnlockPinDialog = false },
            lockoutSeconds = { viewModel.pinLockoutRemainingSeconds(ProfileController.PinGate.KIDS_EXIT) },
        )
    }
    if (state.parent.restricted) {
        val unlockKey = "unlock_settings"
        DialbirdInfoCard(
            title = stringResource(Res.string.parental_on_title),
            body = stringResource(Res.string.parental_on_body),
            actionLabel = stringResource(Res.string.parental_unlock_settings),
            onAction = {
                focusRestore.mark(unlockKey)
                pinOpen = true
            },
            actionFocusRequester = focusRestore.rememberRequester(unlockKey),
        )
        return
    }
    if (state.isKidsModeRestricted) {
        val kidsUnlockKey = "unlock_kids_settings"
        val pinRequired = requiresPinForKidsUnlock(state)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            DialbirdInfoCard(
                title = stringResource(Res.string.profiles_kids_locked_title),
                body = if (pinRequired) {
                    stringResource(Res.string.profiles_kids_locked_body)
                } else {
                    stringResource(Res.string.profiles_kids_locked_no_pin_body)
                },
                actionLabel = stringResource(Res.string.profiles_unlock_kids_settings),
                onAction = {
                    focusRestore.mark(kidsUnlockKey)
                    if (pinRequired) {
                        showKidsUnlockPinDialog = true
                    } else {
                        jumpScope.launch { viewModel.unlockKidsSettings(null) }
                    }
                },
                actionFocusRequester = focusRestore.rememberRequester(kidsUnlockKey),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!pinRequired) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.parental_set_pin),
                        accentTint = DialbirdGold,
                    ) {
                        // M13: Unlock Kids Settings first (succeeds with null PIN when !pinRequired) so submitParentPin(create=true) is allowed.
                        jumpScope.launch {
                            if (viewModel.unlockKidsSettings(null)) {
                                pinOpen = true
                            }
                        }
                    }
                }
                if (state.profiles.size > 1) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.profiles_switch_btn),
                        accentTint = DialbirdGold,
                    ) {
                        viewModel.openProfilePicker()
                    }
                }
            }
        }
        return
    }
    if (restrictionsOpen) ParentRestrictions(state, viewModel) { restrictionsOpen = false }

    val hiddenChannels = remember(state.channelPrefs, state.allEnabledChannels) {
        val hiddenIds = state.channelPrefs.values.filter { it.hidden }.mapTo(HashSet()) { it.channelId }
        if (hiddenIds.isEmpty()) emptyList() else state.allEnabledChannels.filter { it.channelId in hiddenIds }
    }
    LaunchedEffect(hiddenChannels.isEmpty()) {
        if (hiddenChannels.isEmpty()) {
            focusRestore.evict("hidden_manage")
            if (showAllHiddenDialog) {
                showAllHiddenDialog = false
            }
        }
    }

    fun openSourceEditor(target: SourceEditorTarget, focusKey: String) {
        markFocus(focusKey, SettingsCardId.SOURCES)
        editorTarget = target
    }

    // Typed Settings category anchor rail mapped strictly via SettingsCardId (P3-05).
    val categoryAnchors = remember(state.enabledModules.plex) {
        listOf(
            Res.string.settings_cat_modules to SettingsCardId.MODULES,
            Res.string.settings_cat_sources to SettingsCardId.SOURCES,
            Res.string.settings_cat_appearance to SettingsCardId.APPEARANCE,
            Res.string.settings_cat_dvr_parental to SettingsCardId.DVR,
            Res.string.settings_cat_profiles to SettingsCardId.PROFILES,
            Res.string.settings_cat_backup_privacy to SettingsCardId.PERSONALIZATION_BACKUP,
            Res.string.settings_cat_sync to SettingsCardId.USER_SYNC,
            Res.string.settings_cat_playback_audio to SettingsCardId.PLAYBACK,
            Res.string.settings_channel_filter_card_title to SettingsCardId.CHANNEL_FILTERS,
            Res.string.settings_cat_guide_mv to SettingsCardId.GUIDE_MV,
            Res.string.nav_on_demand to SettingsCardId.ON_DEMAND,
            (if (state.enabledModules.plex) Res.string.settings_cat_plex_av else Res.string.settings_cat_av) to SettingsCardId.PLEX_AV,
            Res.string.settings_speed_test_title to SettingsCardId.NETWORK_DIAGNOSTICS,
        )
    }

    val passthrough = state.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH
    if (searchOpen) {
        SettingsSearchDialog(
            modules = state.enabledModules,
            passthrough = passthrough,
            query = searchQuery,
            unavailable = unavailable,
            onQuery = { searchQuery = it; unavailable = false },
            onSelect = {
                suppressNextFocusRestore = true
                searchOpen = false
                pendingJump = it
                unavailable = false
            },
            onDismiss = { searchOpen = false; searchQuery = ""; unavailable = false },
            isAndroidPlatform = isAndroidPlatform,
            hasHiddenChannels = hiddenChannels.isNotEmpty(),
        )
    }

    LaunchedEffect(highlightedTarget) {
        if (highlightedTarget != null) {
            delay(2_200L)
            highlightedTarget = null
        }
    }

    // P1-11: Support both Touch-mode scroll+BringIntoView arrival (with highlight) and TV/Keyboard focus arrival.
    LaunchedEffect(pendingJump, state.enabledModules, targets, passthrough, isAndroidPlatform, isTouchMode, hiddenChannels.size) {
        val target = pendingJump ?: return@LaunchedEffect
        val cardIndex = target.cardId.gridIndex
        val arrived = target.available(state.enabledModules, passthrough, isAndroidPlatform, hiddenChannels.isNotEmpty()) && withTimeoutOrNull(4_000L) {
            gridState.scrollToItem(cardIndex)
            snapshotFlow { gridState.layoutInfo.visibleItemsInfo.any { it.index == cardIndex } }.first { it }
            withFrameNanos { }
            runCatching { bringIntoViewRequesters[target]?.bringIntoView() }
            if (isTouchMode) {
                true
            } else {
                do {
                    delay(32L)
                    val acquired = runCatching { targets.getValue(target).requestFocus() }.getOrDefault(false)
                } while (!acquired)
                true
            }
        } == true
        pendingJump = null
        if (arrived) {
            searchQuery = ""
            highlightedTarget = target
        } else {
            unavailable = true
            searchOpen = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val cappedWidth = PlayQualityPolicies.largeScreenContentMaxWidthDp(state.isTvDevice, maxWidth.value)
        val gridColumns = if (state.isTvDevice || isPhoneCompact || maxWidth < 860.dp) GridCells.Fixed(1) else GridCells.Adaptive(420.dp)
        Column(
            modifier = Modifier
                .then(if (cappedWidth != null) Modifier.widthIn(max = cappedWidth.dp).fillMaxWidth() else Modifier.fillMaxSize()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            var requestedCategory by remember { mutableStateOf<SettingsCardId?>(null) }
            var activeJumpJob by remember { mutableStateOf<Job?>(null) }

            // P2-12: Clear requestedCategory whenever the user manually scrolls the grid.
            LaunchedEffect(gridState) {
                snapshotFlow { gridState.isScrollInProgress }.collect { scrolling ->
                    if (scrolling && activeJumpJob?.isActive != true) {
                        requestedCategory = null
                    }
                }
            }

            val activeAnchorTarget by remember(gridState, categoryAnchors) {
                derivedStateOf {
                    val lastTarget = categoryAnchors.last().second
                    val visibleItems = gridState.layoutInfo.visibleItemsInfo
                    val first = visibleItems.firstOrNull { it.index == gridState.firstVisibleItemIndex }
                    val req = requestedCategory
                    val requested = req?.let { id -> visibleItems.firstOrNull { it.index == id.gridIndex } }
                    if (req != null && requested != null && (requested.row == first?.row || !gridState.canScrollForward)) {
                        req
                    } else if (!gridState.canScrollForward && visibleItems.any { it.index >= lastTarget.gridIndex }) {
                        lastTarget
                    } else {
                        val currentFirst = gridState.firstVisibleItemIndex
                        categoryAnchors.lastOrNull { currentFirst >= it.second.gridIndex }?.second
                            ?: categoryAnchors.first().second
                    }
                }
            }

            fun jumpToCategory(cardId: SettingsCardId) {
                val targetIndex = cardId.gridIndex
                // P2-12: Cancel any in-flight category jump before starting a new one.
                activeJumpJob?.cancel()
                requestedCategory = cardId
                activeJumpJob = jumpScope.launch {
                    gridState.animateScrollToItem(targetIndex)
                    withTimeoutOrNull(450L) {
                        snapshotFlow {
                            gridState.layoutInfo.visibleItemsInfo.any { it.index == targetIndex }
                        }.first { it }
                    }
                    delay(32L)
                    runCatching { cardAnchorRequesters[cardId]?.requestFocus() }
                }
            }

            LaunchedEffect(state.pendingOpenSources) {
                if (state.pendingOpenSources) {
                    viewModel.consumePendingOpenSources()
                    jumpToCategory(SettingsCardId.SOURCES)
                }
            }

            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().focusGroup().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "settings_search") {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_search_controls),
                            focusRequester = focusRestore.rememberRequester("settings_search"),
                        ) {
                            markFocus("settings_search", SettingsCardId.MODULES)
                            searchOpen = true
                        }
                    }
                    items(categoryAnchors, key = { "cat_${it.second.gridKey}_${it.first.key}" }, contentType = { "settings_cat" }) { (labelRes, cardId) ->
                        val targetIndex = cardId.gridIndex
                        DialbirdActionPill(
                            label = stringResource(labelRes),
                            selected = activeAnchorTarget == cardId,
                            selectable = true,
                            role = Role.Tab,
                            accentTint = DialbirdGold,
                            modifier = Modifier.focusProperties {
                                val targetVisible = gridState.layoutInfo.visibleItemsInfo.any { it.index == targetIndex }
                                if (targetVisible) {
                                    down = cardAnchorRequesters[cardId] ?: FocusRequester.Default
                                }
                            },
                        ) {
                            jumpToCategory(cardId)
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            }

            CompositionLocalProvider(
                LocalSettingRequesters provides targets,
                LocalSettingBringIntoViewRequesters provides bringIntoViewRequesters,
                LocalHighlightedSettingTarget provides highlightedTarget,
            ) {
                fun cardMod(id: SettingsCardId): Modifier =
                    Modifier.focusRequester(cardAnchorRequesters.getValue(id)).focusGroup()

                LazyVerticalGrid(
                    state = gridState,
                    columns = gridColumns,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(bottom = 160.dp),
                ) {
                    item(key = SettingsCardId.MODULES.gridKey) {
                        EnabledModulesSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            cardModifier = cardMod(SettingsCardId.MODULES),
                        )
                    }
                    item(key = SettingsCardId.SOURCES.gridKey) {
                        SourcesSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            activeTimeZone = activeTimeZone,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.SOURCES),
                            onMarkFocus = ::markFocus,
                            onOpenSourceEditor = ::openSourceEditor,
                            onStartLanOnboarding = { viewModel.startLanOnboarding() },
                            onFilterGroups = { filterGroupsSource = it },
                            onRequestDeleteSource = { pendingDeleteSource = it },
                        )
                    }
                    item(key = SettingsCardId.EXTRA_EPG.gridKey) {
                        ExtraEpgSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.EXTRA_EPG),
                            onMarkFocus = ::markFocus,
                            onOpenAddModal = { showAddExtraEpgModal = true },
                            onRequestDeleteExtraEpg = { pendingDeleteExtraEpg = it },
                        )
                    }
                    item(key = SettingsCardId.BG_SYNC.gridKey) {
                        BackgroundSyncSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            cardModifier = cardMod(SettingsCardId.BG_SYNC),
                        )
                    }
                    item(key = SettingsCardId.APPEARANCE.gridKey) {
                        AppearanceSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            activeLocale = activeLocale,
                            cardModifier = cardMod(SettingsCardId.APPEARANCE),
                        )
                    }
                    item(key = SettingsCardId.DVR.gridKey) {
                        DvrSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            launchDvrFolderPicker = launchDvrFolderPicker,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.DVR),
                            onMarkFocus = ::markFocus,
                            onOpenSmbDvrModal = { showSmbDvrModal = true },
                        )
                    }
                    item(key = SettingsCardId.PARENTAL.gridKey) {
                        ParentalSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.PARENTAL),
                            onMarkFocus = ::markFocus,
                            onOpenRestrictions = { restrictionsOpen = true },
                            onConfirmDisablePin = { confirmDisablePin = true },
                            onOpenPinDialog = { pinOpen = true },
                        )
                    }
                    item(key = SettingsCardId.PROFILES.gridKey) {
                        ProfilesSettingsCard(
                            state = state,
                            cardModifier = cardMod(SettingsCardId.PROFILES),
                            onSwitchProfile = { profile ->
                                lastMarkedCard = SettingsCardId.PROFILES
                                if (requiresPinForProfileSwitch(state, profile)) {
                                    pendingSwitchPinProfile = profile
                                } else {
                                    viewModel.switchProfileAsync(profile.id, null)
                                }
                            },
                            onOpenProfilePicker = {
                                markFocus("prof_switch", SettingsCardId.PROFILES)
                                viewModel.openProfilePicker()
                            },
                            onAddProfile = {
                                markFocus("prof_add", SettingsCardId.PROFILES)
                                showCreateProfileDialog = true
                            },
                            onEditProfile = { profile ->
                                markFocus("prof_edit_${profile.id}", SettingsCardId.PROFILES)
                                editingProfileTarget = profile
                            },
                            onDeleteProfile = { profile ->
                                markFocus("prof_del_${profile.id}", SettingsCardId.PROFILES)
                                pendingDeleteProfile = profile
                            },
                            onLockKidsSettings = viewModel::lockKidsSettings,
                            focusRestore = focusRestore,
                        )
                    }
                    item(key = SettingsCardId.PERSONALIZATION_BACKUP.gridKey) {
                        PersonalizationBackupSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.PERSONALIZATION_BACKUP),
                            onMarkFocus = ::markFocus,
                            onOpenBackup = { showBackupModal = true },
                            onOpenTvCloneShare = { showTvCloneShareDialog = true },
                            onOpenTvCloneImport = { showTvCloneImport = true },
                        )
                    }
                    item(key = SettingsCardId.USER_SYNC.gridKey) {
                        UserSyncSettingsCard(
                            scope = jumpScope,
                            drafts = syncDrafts,
                            syncConfig = state.userSyncConfig,
                            syncStatus = state.userSyncStatus,
                            smbDvr = state.smbDvr,
                            activeTimeZone = activeTimeZone,
                            use24HourTime = state.use24HourTime,
                            activeLocale = activeLocale,
                            cardModifier = cardMod(SettingsCardId.USER_SYNC),
                            onConfigureSmbDvr = {
                                lastMarkedCard = SettingsCardId.USER_SYNC
                                showSmbDvrModal = true
                            },
                            onSaveSyncConfig = { cfg, pass, phrase ->
                                viewModel.saveUserSyncConfig(cfg, pass, phrase)
                            },
                            onTestConnection = viewModel::testUserSyncConnection,
                            onSyncNow = viewModel::syncNowWithUserRemote,
                            syncPinOwner = ProfileController.syncPinOwner(
                                state.profiles, state.userSyncStatus.pendingParentalRelaxations,
                            )?.name,
                            hasParentOrAdminPin = state.parent.enabled || state.profiles.any {
                                it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
                            },
                            onConfirmProfileSync = viewModel::confirmPendingParentalRelaxationSync,
                            onDismissProfileSync = viewModel::dismissPendingParentalRelaxationSync,
                            onClearSync = { jumpScope.launch { viewModel.clearUserSyncConfigOnIo() } },
                        )
                    }
                    item(key = SettingsCardId.HELP_PRIVACY.gridKey) {
                        HelpPrivacySettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.HELP_PRIVACY),
                            onMarkFocus = ::markFocus,
                            onOpenFeedback = { showFeedback = true },
                            onOpenPrivacy = { showPrivacy = true },
                            onOpenLicenses = { showLicenses = true },
                        )
                    }
                    item(key = SettingsCardId.PLAYBACK.gridKey) {
                        PlaybackSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.PLAYBACK),
                            onMarkFocus = ::markFocus,
                            onOpenRemoteKeys = { showRemoteKeyModal = true },
                            onOpenCaptionStyle = { showCaptionStyleModal = true },
                        )
                    }
                    item(key = SettingsCardId.AUDIO.gridKey) {
                        AudioSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            cardModifier = cardMod(SettingsCardId.AUDIO),
                        )
                    }
                    item(key = SettingsCardId.CHANNEL_FILTERS.gridKey) {
                        ChannelFiltersSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.CHANNEL_FILTERS),
                            onMarkFocus = ::markFocus,
                            onOpenCountryFilter = { showCountryFilterModal = true },
                            onOpenTitleOptimizerWords = { showTitleOptimizerWordsModal = true },
                        )
                    }
                    item(key = SettingsCardId.GUIDE_MV.gridKey) {
                        GuideAndMultiViewSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            activeTimeZone = activeTimeZone,
                            isRtl = isRtl,
                            cardModifier = cardMod(SettingsCardId.GUIDE_MV),
                        )
                    }
                    item(key = SettingsCardId.ON_DEMAND.gridKey) {
                        OnDemandSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.ON_DEMAND),
                            onMarkFocus = ::markFocus,
                            onOpenJellyfinModal = { showJellyfinModal = true },
                            onConfirmDisconnectJellyfin = { confirmDisconnectJellyfin = true },
                            onSaveTmdbToken = { token -> jumpScope.launch { viewModel.setTmdbReadTokenOnIo(token) } },
                        )
                    }
                    item(key = SettingsCardId.PLEX_AV.gridKey) {
                        PlexAvSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            cardModifier = cardMod(SettingsCardId.PLEX_AV),
                            onOpenSignInModal = {
                                lastMarkedCard = SettingsCardId.PLEX_AV
                                showPlexSignInModal = true
                            },
                            onOpenHomeUserSwitcher = {
                                lastMarkedCard = SettingsCardId.PLEX_AV
                                showPlexHomeSwitcherModal = true
                            },
                            onConfirmDisconnect = {
                                lastMarkedCard = SettingsCardId.PLEX_AV
                                confirmDisconnectPlex = true
                            },
                            focusRestore = focusRestore,
                        )
                    }
                    item(key = SettingsCardId.NETWORK_DIAGNOSTICS.gridKey) {
                        NetworkDiagnosticsSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            activeTimeZone = activeTimeZone,
                            activeLocale = activeLocale,
                            cardModifier = cardMod(SettingsCardId.NETWORK_DIAGNOSTICS),
                        )
                    }
                    if (hiddenChannels.isNotEmpty()) {
                        item(key = SettingsCardId.HIDDEN_CHANNELS.gridKey) {
                            HiddenChannelsSettingsCard(
                                hiddenChannels = hiddenChannels,
                                focusRestore = focusRestore,
                                cardModifier = cardMod(SettingsCardId.HIDDEN_CHANNELS).settingTargetAnchor(SettingTarget.HiddenChannels),
                                onMarkFocus = ::markFocus,
                                onRestoreChannel = { ch ->
                                    viewModel.setChannelHidden(ch.channelId, hidden = false, title = ch.title)
                                },
                                onOpenManageAll = { showAllHiddenDialog = true },
                                firstRestoreFocusRequester = LocalSettingRequesters.current[SettingTarget.HiddenChannels],
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAllHiddenDialog && hiddenChannels.isNotEmpty()) {
        AllHiddenChannelsDialog(
            hiddenChannels = hiddenChannels,
            onRestoreChannel = { ch -> viewModel.setChannelHidden(ch.channelId, hidden = false, title = ch.title) },
            onDismiss = { showAllHiddenDialog = false },
        )
    }

    if (confirmDisablePin) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.parental_disable_pin_confirm_title),
            body = stringResource(Res.string.parental_disable_pin_confirm_body),
            confirmLabel = stringResource(Res.string.parental_turn_off_pin),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                confirmDisablePin = false
                focusRestore.evict("parent_off")
                viewModel.disableParentalControls()
            },
            onDismiss = { confirmDisablePin = false },
        )
    }

    if (showFeedback) FeedbackDialog { showFeedback = false }
    if (showPrivacy) PrivacyPolicyDialog { showPrivacy = false }
    if (showLicenses) OpenSourceLicensesDialog { showLicenses = false }
    if (state.lanSetup.isActive) {
        LanSetupModal(
            lanSetup = state.lanSetup,
            onDismiss = { viewModel.stopLanOnboarding() },
        )
    }

    editorTarget?.let { target ->
        val savedFilter = remember(target) { target.existing?.id?.let(viewModel::getSourceFilterDsl).orEmpty() }
        SourceEditorDialog(
            target = target,
            secretStore = viewModel.secretStore,
            onDismiss = { editorTarget = null },
            onSave = viewModel::saveSourceWithFilterAndSync,
            onLoadDraftGroups = viewModel::fetchDraftSourceGroups,
            onDiscoverHdHomeRun = viewModel::discoverHdHomeRunTuners,
            onTestDispatcharr = viewModel::testDispatcharrConnection,
            onDiscoverDispatcharr = viewModel::discoverDispatcharrServers,
            onProbeHdHomeRun = viewModel::probeHdHomeRunBase,
            activeTimeZone = activeTimeZone,
            initialCatchupOffsetMinutes = state.sourceCatchupOffsets[target.existing?.id] ?: 0,
            initialFilterExpression = savedFilter,
            onCatchupOffsetSaved = viewModel::setSourceCatchupOffsetMinutes,
        )
    }

    filterGroupsSource?.let { src ->
        SourceGroupFilterDialog(
            source = src,
            onLoadGroups = { viewModel.fetchSourceAvailableGroups(src.id) },
            onSaveGroups = { chosen -> viewModel.updateSourceIncludedGroups(src.id, chosen) },
            onDismiss = { filterGroupsSource = null },
        )
    }

    if (showTvCloneImport) {
        TvCloneImportDialog(
            onDiscoverTvs = viewModel::discoverLanCloneTvs,
            onPullAndImport = viewModel::pullLanCloneAndImport,
            onDismiss = { showTvCloneImport = false },
            onProbeFingerprint = viewModel::probeLanCloneFingerprint,
        )
    }

    if (showTvCloneShareDialog) {
        val cancelCloneFocus = remember { FocusRequester() }
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.tv_clone_share_title),
            onDismissRequest = { showTvCloneShareDialog = false },
            maxWidth = 520.dp,
            initialFocusRequester = cancelCloneFocus,
            footer = {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_cancel),
                        focusRequester = cancelCloneFocus,
                        onClick = { showTvCloneShareDialog = false },
                    )
                }
            },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(Res.string.tv_clone_share_choose_body), color = DialbirdTextMuted, fontSize = 13.sp)
                DialbirdActionPill(
                    label = stringResource(Res.string.tv_clone_share_settings_only),
                    selected = true,
                    accentTint = DialbirdGold,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    showTvCloneShareDialog = false
                    viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = false)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.tv_clone_share_with_creds),
                        accentTint = DialbirdRose,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        showTvCloneShareDialog = false
                        viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = true)
                    }
                    Text(
                        stringResource(Res.string.tv_clone_share_creds_warning),
                        color = DialbirdTextSubtle,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }

    if (showBackupModal) {
        BackupRestoreDialog(
            viewModel = viewModel,
            onDismiss = { showBackupModal = false },
        )
    }

    if (showRemoteKeyModal) {
        RemoteKeyMappingDialog(
            bindings = state.remoteKeyBindings,
            onSave = viewModel::setRemoteKeyBindings,
            onReset = viewModel::resetRemoteKeyBindings,
            onDismiss = { showRemoteKeyModal = false },
        )
    }

    if (showCaptionStyleModal) {
        CaptionStyleDialog(
            style = state.captionStyle,
            onSave = viewModel::setCaptionStyle,
            onReset = viewModel::resetCaptionStyle,
            onDismiss = { showCaptionStyleModal = false },
        )
    }

    if (showAddExtraEpgModal) {
        AddExtraEpgDialog(
            onAdd = viewModel::addExtraEpgSource,
            onDismiss = { showAddExtraEpgModal = false },
        )
    }

    if (showSmbDvrModal) {
        SmbDvrConfigDialog(
            smbState = state.smbDvr,
            onTest = { host, share, subdir, username, password, keepExistingPassword, domain, allowLegacySmb2 ->
                viewModel.testSmbDvrConnection(
                    host = host,
                    share = share,
                    subdir = subdir,
                    username = username,
                    password = password,
                    keepExistingPassword = keepExistingPassword,
                    domain = domain,
                    allowUnencryptedSmb2Fallback = allowLegacySmb2,
                )
            },
            onSave = { enabled, host, share, subdir, username, password, keepExistingPassword, domain, allowLegacySmb2 ->
                viewModel.saveSmbDvrConfig(
                    enabled = enabled,
                    host = host,
                    share = share,
                    subdir = subdir,
                    username = username,
                    password = password,
                    keepExistingPassword = keepExistingPassword,
                    domain = domain,
                    allowUnencryptedSmb2Fallback = allowLegacySmb2,
                )
            },
            onClear = { onCleared -> viewModel.clearSmbDvrConfig(onCleared) },
            onDismiss = { showSmbDvrModal = false },
        )
    }

    if (showJellyfinModal) {
        JellyfinConfigDialog(
            jellyfinState = state.jellyfin,
            onStartQuickConnect = viewModel::startJellyfinQuickConnect,
            onCancelQuickConnect = viewModel::cancelJellyfinQuickConnect,
            onSignInPassword = viewModel::signInJellyfinWithPassword,
            onDiscoverServers = if (state.isMutationRestricted) null else viewModel::discoverJellyfinServers,
            onDismiss = {
                viewModel.cancelJellyfinQuickConnect()
                showJellyfinModal = false
            },
        )
    }

    if (confirmDisconnectJellyfin) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_jellyfin_disconnect_title),
            body = stringResource(Res.string.settings_jellyfin_disconnect_body),
            confirmLabel = stringResource(Res.string.settings_jellyfin_disconnect_btn),
            destructive = true,
            onConfirm = {
                confirmDisconnectJellyfin = false
                focusRestore.evict("jellyfin_disconnect")
                viewModel.disconnectJellyfin()
            },
            onDismiss = { confirmDisconnectJellyfin = false },
        )
    }

    if (showPlexSignInModal) {
        PlexSignInSettingsDialog(
            state = state,
            viewModel = viewModel,
            onDismiss = {
                if (state.plex.isSigningIn || state.plex.pinCode.isNotBlank()) {
                    viewModel.cancelPlexAuth()
                }
                showPlexSignInModal = false
            },
        )
    }

    if (showPlexHomeSwitcherModal) {
        val switchableHomeUsers = remember(
            state.plex.homeUsers,
            state.activeProfile,
            state.parent,
            state.kidsSettingsUnlocked,
        ) {
            switchablePlexHomeUsersForSettings(state)
        }
        if (switchableHomeUsers.isEmpty()) {
            LaunchedEffect(Unit) { showPlexHomeSwitcherModal = false }
        } else {
            PlexHomeUserSwitcherDialog(
                users = switchableHomeUsers,
                activeUserUuid = state.plex.activeHomeUserUuid,
                onSwitchUser = viewModel::switchPlexHomeUser,
                onDismiss = { showPlexHomeSwitcherModal = false },
                homeSessionLocked = state.plex.homeSessionLocked,
            )
        }
    }

    if (confirmDisconnectPlex) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_plex_disconnect_title),
            body = stringResource(Res.string.settings_plex_disconnect_body),
            confirmLabel = stringResource(Res.string.settings_plex_disconnect_btn),
            destructive = true,
            onConfirm = {
                confirmDisconnectPlex = false
                focusRestore.evict("plex_disconnect")
                viewModel.disconnectPlex()
            },
            onDismiss = { confirmDisconnectPlex = false },
        )
    }

    if (showCountryFilterModal) {
        CountryFilterDialog(
            selectedCountries = state.allowedCountries,
            includeUntagged = state.countryFilterIncludeUntagged,
            mode = state.countryFilterMode,
            allEnabledChannels = state.allEnabledChannels,
            onToggleCountry = viewModel::toggleAllowedCountry,
            onClearAll = { viewModel.setAllowedCountries(emptySet()) },
            onIncludeUntaggedChanged = viewModel::setCountryFilterIncludeUntagged,
            onModeChanged = viewModel::setCountryFilterMode,
            onDismiss = { showCountryFilterModal = false },
        )
    }

    if (showTitleOptimizerWordsModal) {
        TitleOptimizerWordsDialog(
            words = state.titleOptimizerWords,
            onSaveWords = viewModel::setTitleOptimizerWords,
            onResetDefaults = viewModel::resetTitleOptimizerWords,
            onDismiss = { showTitleOptimizerWordsModal = false },
        )
    }

    pendingDeleteExtraEpg?.let { epg ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_delete_epg_title),
            body = stringResource(Res.string.settings_delete_epg_body, epg.name),
            confirmLabel = stringResource(Res.string.common_delete),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = epg.id
                pendingDeleteExtraEpg = null
                focusRestore.evict("epg_del_$id")
                viewModel.deleteExtraEpgSource(id)
            },
            onDismiss = { pendingDeleteExtraEpg = null },
        )
    }

    pendingDeleteSource?.let { src ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_delete_source_title),
            body = stringResource(Res.string.settings_delete_source_body, src.name),
            confirmLabel = stringResource(Res.string.settings_delete_source_confirm),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = src.id
                pendingDeleteSource = null
                focusRestore.evict("src_del_$id")
                focusRestore.evict("src_edit_$id")
                focusRestore.evict("src_filter_$id")
                viewModel.deleteSource(id)
            },
            onDismiss = { pendingDeleteSource = null },
        )
    }

    val availableProfileGroups = remember(state.buckets, state.availableCustomGroups) {
        state.buckets + state.availableCustomGroups
    }

    if (showCreateProfileDialog) {
        ProfileEditorDialog(
            existing = null,
            availableGroups = availableProfileGroups,
            onSave = { name, color, isKids, groupsJson, countryJson, pin, _, _, _, _ ->
                viewModel.createProfile(
                    name = name,
                    avatarColor = color,
                    isKidsProfile = isKids,
                    allowedGroupsJson = groupsJson,
                    countryFilterJson = countryJson,
                    pin = pin,
                )
                showCreateProfileDialog = false
            },
            onDismiss = { showCreateProfileDialog = false },
        )
    }

    editingProfileTarget?.let { target ->
        ProfileEditorDialog(
            existing = target,
            availableGroups = availableProfileGroups,
            onSave = { name, color, isKids, groupsJson, countryJson, pin, clearPinFlag, clearGroupsFlag, clearCountryFlag, authPin ->
                viewModel.updateProfile(
                    profileId = target.id,
                    name = name,
                    avatarColor = color,
                    isKidsProfile = isKids,
                    allowedGroupsJson = groupsJson,
                    countryFilterJson = countryJson,
                    pin = pin,
                    clearPin = clearPinFlag,
                    clearAllowedGroups = clearGroupsFlag,
                    clearCountryFilter = clearCountryFlag,
                    authPin = authPin,
                )
                editingProfileTarget = null
            },
            onDismiss = { editingProfileTarget = null },
            authRequirement = { changesPin, turnsOffKids, widensKidsScope ->
                ProfileController.manageAuthRequirement(
                    state = state,
                    existing = target,
                    changesPin = changesPin,
                    turnsOffKids = turnsOffKids,
                    widensKidsScope = widensKidsScope,
                    deleting = false,
                )
            },
        )
    }

    pendingDeleteProfile?.let { target ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.profiles_delete_confirm_title),
            body = stringResource(Res.string.profiles_delete_confirm_body, target.name),
            confirmLabel = stringResource(Res.string.common_delete),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = target.id
                pendingDeleteProfile = null
                val authRequired = ProfileController.manageAuthRequirement(
                    state = state,
                    existing = target,
                    changesPin = false,
                    turnsOffKids = false,
                    deleting = true,
                ) != ProfileController.ProfileManageAuth.NONE
                if (authRequired) {
                    pendingDeleteAuthProfile = target
                } else {
                    focusRestore.evict("prof_del_$id")
                    focusRestore.evict("prof_edit_$id")
                    focusRestore.evict("prof_switch_$id")
                    jumpScope.launch { viewModel.deleteProfile(id) }
                }
            },
            onDismiss = { pendingDeleteProfile = null },
        )
    }

    pendingDeleteAuthProfile?.let { target ->
        ProfilePinPromptDialog(
            title = stringResource(Res.string.profiles_delete_confirm_title),
            subtitle = stringResource(Res.string.profiles_auth_pin_body, target.name),
            onSubmitPin = { pin -> viewModel.deleteProfile(target.id, pin) },
            onSuccess = {
                focusRestore.evict("prof_del_${target.id}")
                focusRestore.evict("prof_edit_${target.id}")
                focusRestore.evict("prof_switch_${target.id}")
                pendingDeleteAuthProfile = null
            },
            onDismiss = { pendingDeleteAuthProfile = null },
            lockoutSeconds = { viewModel.pinLockoutRemainingSeconds(ProfileController.PinGate.PROFILE_MANAGEMENT) },
        )
    }

    pendingSwitchPinProfile?.let { target ->
        ProfileSwitchPinFlow(
            state = state,
            target = target,
            onSwitchProfile = { profileId, kidsExitPin, targetPin ->
                viewModel.switchProfile(profileId, kidsExitPin, targetPin)
            },
            onSuccess = { pendingSwitchPinProfile = null },
            onDismiss = { pendingSwitchPinProfile = null },
            onVerifyKidsExitPin = { pin -> viewModel.verifyKidsExitPin(pin) },
            pinLockoutSeconds = { gate -> viewModel.pinLockoutRemainingSeconds(gate) },
        )
    }
}
