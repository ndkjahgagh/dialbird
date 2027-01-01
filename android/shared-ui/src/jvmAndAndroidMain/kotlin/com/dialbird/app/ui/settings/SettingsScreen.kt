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
import androidx.compose.foundation.gestures.animateScrollBy
import com.dialbird.app.ui.guide.guideRowOverflow
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.rememberScrollState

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
import com.dialbird.app.ui.LocalReturnToFamily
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
import kotlinx.coroutines.CancellationException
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

private sealed interface SettingsModal {
    data object Pin : SettingsModal
    data object KidsUnlockPin : SettingsModal
    data object Restrictions : SettingsModal
    data object Search : SettingsModal
    data class SourceEditor(val target: SourceEditorTarget) : SettingsModal
    data class DeleteSource(val source: PlaylistSourceEntity) : SettingsModal
    data class DeleteExtraEpg(val epg: ExtraEpgSourceEntity) : SettingsModal
    data object Feedback : SettingsModal
    data object Privacy : SettingsModal
    data object Licenses : SettingsModal
    data object Backup : SettingsModal
    data object RemoteKeys : SettingsModal
    data object CaptionStyle : SettingsModal
    data object AddExtraEpg : SettingsModal
    data object SmbDvr : SettingsModal
    data object Jellyfin : SettingsModal
    data object ConfirmDisconnectJellyfin : SettingsModal
    data object PlexSignIn : SettingsModal
    data object PlexHomeSwitcher : SettingsModal
    data object ConfirmDisconnectPlex : SettingsModal
    data object CountryFilter : SettingsModal
    data object TitleOptimizerWords : SettingsModal
    data class FilterGroups(val source: PlaylistSourceEntity) : SettingsModal
    data object TvCloneImport : SettingsModal
    data object TvCloneShare : SettingsModal
    data object ConfirmDisablePin : SettingsModal
    data object AllHiddenChannels : SettingsModal
    data object CreateProfile : SettingsModal
    data class EditProfile(val profile: UserProfileEntity) : SettingsModal
    data class DeleteProfile(val profile: UserProfileEntity) : SettingsModal
    data class SwitchPinProfile(val profile: UserProfileEntity) : SettingsModal
    data class DeleteAuthProfile(val profile: UserProfileEntity) : SettingsModal
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    isPhoneCompact: Boolean = false,
) {
    var activeModal by remember { mutableStateOf<SettingsModal?>(null) }

    val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId, SystemTimeZoneRevision.current) {
        resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val isAndroidPlatform = PlatformSystemInfo.sdkInt > 0
    val returnToFamily = if (isAndroidPlatform) LocalReturnToFamily.current else null
    val familyLabel = if (returnToFamily != null) stringResource(Res.string.family_exit_library) else null
    val isTouchMode = !state.isTvDevice && LocalInputModeManager.current.inputMode == InputMode.Touch
    val launchDvrFolderPicker = LocalLaunchDvrFolderPicker.current
    val focusRestore = rememberTvFocusRestoreScope()
    val gridState = rememberLazyGridState()
    val jumpScope = rememberCoroutineScope()
    val syncDrafts = rememberUserSyncDrafts(state.userSyncConfig, state.activeProfile.id)
    // A lazy card may be disposed just by scrolling. Clear diagnostics only when leaving Settings.
    androidx.compose.runtime.DisposableEffect(viewModel) {
        onDispose {
            val diagnostics = viewModel.channelDiagnostics30sFlow.value
            if (!diagnostics.isRunning && diagnostics.error != null) {
                viewModel.dismissChannelDiagnostics30s()
            }
        }
    }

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
    var searchQuery by remember(targets) { mutableStateOf("") }
    var unavailable by remember(targets) { mutableStateOf(false) }
    var pendingJump by remember(targets) { mutableStateOf<SettingTarget?>(null) }
    var highlightedTarget by remember(targets) { mutableStateOf<SettingTarget?>(null) }
    // Suppress RestoreFocusOnOverlayDismiss when closing SettingsSearchDialog to jump to a target.
    var suppressNextFocusRestore by remember(targets) { mutableStateOf(false) }

    LaunchedEffect(targets) {
        if (activeModal == SettingsModal.Search) activeModal = null
    }

    val anyModalOpen = activeModal != null || state.lanSetup.isActive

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
            pendingJump = null
            when (activeModal) {
                SettingsModal.Pin, SettingsModal.KidsUnlockPin, null -> Unit
                SettingsModal.Jellyfin -> {
                    viewModel.cancelJellyfinQuickConnect()
                    activeModal = null
                }
                SettingsModal.PlexSignIn -> {
                    viewModel.cancelPlexAuth()
                    activeModal = null
                }
                else -> activeModal = null
            }
        }
    }

    when (activeModal) {
        SettingsModal.Pin -> ParentPinDialog(viewModel, create = !state.parent.enabled) { activeModal = null }
        SettingsModal.KidsUnlockPin -> ProfilePinPromptDialog(
            title = stringResource(Res.string.profiles_unlock_kids_settings),
            subtitle = stringResource(Res.string.profiles_kids_locked_body),
            onSubmitPin = { pin -> viewModel.unlockKidsSettings(pin) },
            onSuccess = { activeModal = null },
            onDismiss = { activeModal = null },
            lockoutSeconds = { viewModel.pinLockoutRemainingSeconds(ProfileController.PinGate.KIDS_EXIT) },
        )
        else -> Unit
    }
    if (state.parent.restricted) {
        val unlockKey = "unlock_settings"
        DialbirdInfoCard(
            title = stringResource(Res.string.parental_on_title),
            body = stringResource(Res.string.parental_on_body),
            actionLabel = stringResource(Res.string.parental_unlock_settings),
            secondaryActionLabel = familyLabel,
            onSecondaryAction = returnToFamily,
            onAction = {
                focusRestore.mark(unlockKey)
                activeModal = SettingsModal.Pin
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
                secondaryActionLabel = familyLabel,
                onSecondaryAction = returnToFamily,
                onAction = {
                    focusRestore.mark(kidsUnlockKey)
                    if (pinRequired) {
                        activeModal = SettingsModal.KidsUnlockPin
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
                                activeModal = SettingsModal.Pin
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
    if (activeModal == SettingsModal.Restrictions) ParentRestrictions(state, viewModel) { activeModal = null }

    // AND-PERF-3: Resolve hidden channels in O(|hidden|) via store index instead of scanning 20k allEnabledChannels.
    val hiddenChannels = remember(viewModel, state.channelPrefs, state.allEnabledChannels) {
        val hiddenIds = state.channelPrefs.values.asSequence()
            .filter { it.hidden }
            .mapTo(LinkedHashSet()) { it.channelId }
        if (hiddenIds.isEmpty()) {
            emptyList()
        } else if (state.allEnabledChannels === viewModel.uiState.value.allEnabledChannels) {
            hiddenIds.mapNotNull(viewModel::lookupEnabledChannelById)
        } else {
            state.allEnabledChannels.filter { it.channelId in hiddenIds }
        }
    }
    LaunchedEffect(hiddenChannels.isEmpty()) {
        if (hiddenChannels.isEmpty()) {
            focusRestore.evict("hidden_manage")
            if (activeModal == SettingsModal.AllHiddenChannels) {
                // The last card and its Manage button are gone. Mount its nearest surviving neighbour.
                lastMarkedCard = SettingsCardId.NETWORK_DIAGNOSTICS
                if (state.isTvDevice) gridState.scrollToItem(SettingsCardId.NETWORK_DIAGNOSTICS.gridIndex)
                activeModal = null
            }
        }
    }

    fun openSourceEditor(target: SourceEditorTarget, focusKey: String) {
        markFocus(focusKey, SettingsCardId.SOURCES)
        activeModal = SettingsModal.SourceEditor(target)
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
            Res.string.settings_network_diagnostics_title to SettingsCardId.NETWORK_DIAGNOSTICS,
        )
    }

    val passthrough = state.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH
    if (activeModal == SettingsModal.Search) {
        SettingsSearchDialog(
            modules = state.enabledModules,
            passthrough = passthrough,
            query = searchQuery,
            unavailable = unavailable,
            onQuery = { searchQuery = it; unavailable = false },
            onSelect = {
                suppressNextFocusRestore = true
                activeModal = null
                pendingJump = it
                unavailable = false
            },
            onDismiss = { activeModal = null; searchQuery = ""; unavailable = false },
            isAndroidPlatform = isAndroidPlatform,
            hasHiddenChannels = hiddenChannels.isNotEmpty(),
            isTvDevice = state.isTvDevice,
        )
    }

    LaunchedEffect(highlightedTarget) {
        if (highlightedTarget != null) {
            delay(2_200L)
            highlightedTarget = null
        }
    }

    // P1-11: Support both Touch-mode scroll+BringIntoView arrival (with highlight) and TV/Keyboard focus arrival.
    LaunchedEffect(pendingJump, state.enabledModules, targets, passthrough, isAndroidPlatform, isTouchMode, state.isTvDevice, hiddenChannels.size) {
        val target = pendingJump ?: return@LaunchedEffect
        val cardIndex = target.cardId.gridIndex
        val arrived = target.available(
            state.enabledModules, passthrough, isAndroidPlatform, hiddenChannels.isNotEmpty(), isTvDevice = state.isTvDevice,
        ) && withTimeoutOrNull(4_000L) {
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
            activeModal = SettingsModal.Search
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val cappedWidth = PlayQualityPolicies.largeScreenContentMaxWidthDp(state.isTvDevice, maxWidth.value)
        val gridColumns = if (state.isTvDevice || isPhoneCompact || maxWidth < 860.dp) GridCells.Fixed(1) else GridCells.Adaptive(420.dp)
        Column(
            modifier = Modifier
                .then(if (cappedWidth != null) Modifier.widthIn(max = cappedWidth.dp) else Modifier)
                .fillMaxSize(),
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
                    viewModel.settings.consumePendingOpenSources()
                    jumpToCategory(SettingsCardId.SOURCES)
                }
            }

            // S01 / S03 / S04 / P03: Refresh personalization health and offline outbox status when Settings is active.
            LaunchedEffect(
                state.activeProfile.id,
                state.plex.sessionRevision,
                state.plex.serverMachineId,
                state.plex.activeHomeUserUuid,
                state.plex.homeSessionLocked,
                state.plex.accountScope,
                state.jellyfin.sessionRevision,
                state.jellyfin.serverId,
                state.jellyfin.userId,
            ) {
                viewModel.refreshPersonalizationHealth()
                viewModel.refreshOutboxSyncStatus()
            }

            val tabs = androidx.compose.foundation.lazy.rememberLazyListState()
            LaunchedEffect(activeAnchorTarget, categoryAnchors, returnToFamily, familyLabel) {
                val index = categoryAnchors.indexOfFirst { it.second == activeAnchorTarget }
                if (index < 0) return@LaunchedEffect
                val offset = if (returnToFamily != null && familyLabel != null) 1 else 0
                val item = tabs.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index + offset }
                if (item == null || item.offset < 0 || item.offset + item.size > tabs.layoutInfo.viewportEndOffset) {
                    if (item != null && item.offset >= 0) {
                        val overflow = item.offset + item.size - tabs.layoutInfo.viewportEndOffset
                        tabs.animateScrollBy((overflow + 18).toFloat())
                    } else {
                        tabs.animateScrollToItem(index + offset)
                    }
                }
            }
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val searchAction: @Composable () -> Unit = {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_search_controls),
                            focusRequester = focusRestore.rememberRequester("settings_search"),
                        ) {
                            markFocus("settings_search", SettingsCardId.MODULES)
                            activeModal = SettingsModal.Search
                        }
                }
                val categories: @Composable (Modifier) -> Unit = { layout ->
                    LazyRow(
                        state = tabs,
                        modifier = layout.focusGroup()
                            .guideRowOverflow(tabs, com.dialbird.app.ui.theme.LocalDialbirdColors.current.canvas),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (returnToFamily != null && familyLabel != null) {
                            item(key = "settings_family_library") {
                                DialbirdActionPill(label = familyLabel, onClick = returnToFamily)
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
                }
                if (isPhoneCompact) {
                    searchAction()
                    categories(Modifier.fillMaxWidth())
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        searchAction()
                        categories(Modifier.weight(1f))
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
                            onFilterGroups = { activeModal = SettingsModal.FilterGroups(it) },
                            onRequestDeleteSource = { activeModal = SettingsModal.DeleteSource(it) },
                        )
                    }
                    item(key = SettingsCardId.EXTRA_EPG.gridKey) {
                        ExtraEpgSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.EXTRA_EPG),
                            onMarkFocus = ::markFocus,
                            onOpenAddModal = { activeModal = SettingsModal.AddExtraEpg },
                            onRequestDeleteExtraEpg = { activeModal = SettingsModal.DeleteExtraEpg(it) },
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
                            onOpenSmbDvrModal = { activeModal = SettingsModal.SmbDvr },
                        )
                    }
                    item(key = SettingsCardId.PARENTAL.gridKey) {
                        ParentalSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.PARENTAL),
                            onMarkFocus = ::markFocus,
                            onOpenRestrictions = { activeModal = SettingsModal.Restrictions },
                            onConfirmDisablePin = { activeModal = SettingsModal.ConfirmDisablePin },
                            onOpenPinDialog = { activeModal = SettingsModal.Pin },
                        )
                    }
                    item(key = SettingsCardId.PROFILES.gridKey) {
                        ProfilesSettingsCard(
                            state = state,
                            cardModifier = cardMod(SettingsCardId.PROFILES),
                            onSwitchProfile = { profile ->
                                lastMarkedCard = SettingsCardId.PROFILES
                                if (requiresPinForProfileSwitch(state, profile)) {
                                    activeModal = SettingsModal.SwitchPinProfile(profile)
                                } else {
                                    viewModel.settings.switchProfileAsync(profile.id, null)
                                }
                            },
                            onOpenProfilePicker = {
                                markFocus("prof_switch", SettingsCardId.PROFILES)
                                viewModel.openProfilePicker()
                            },
                            onAddProfile = {
                                markFocus("prof_add", SettingsCardId.PROFILES)
                                activeModal = SettingsModal.CreateProfile
                            },
                            onEditProfile = { profile ->
                                markFocus("prof_edit_${profile.id}", SettingsCardId.PROFILES)
                                activeModal = SettingsModal.EditProfile(profile)
                            },
                            onDeleteProfile = { profile ->
                                markFocus("prof_del_${profile.id}", SettingsCardId.PROFILES)
                                activeModal = SettingsModal.DeleteProfile(profile)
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
                            onOpenBackup = { activeModal = SettingsModal.Backup },
                            onOpenTvCloneShare = { activeModal = SettingsModal.TvCloneShare },
                            onOpenTvCloneImport = { activeModal = SettingsModal.TvCloneImport },
                        )
                    }
                    item(key = SettingsCardId.USER_SYNC.gridKey) {
                        var inFlightOutboxKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
                        val outboxActionError = stringResource(
                            Res.string.common_error_prefix,
                            stringResource(Res.string.settings_outbox_title),
                        )
                        fun runOutboxAction(
                            entry: com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity,
                            action: suspend () -> Unit,
                        ) {
                            val opKey = "${entry.plexUserUuid}|${entry.serverMachineId}|${entry.ratingKey}"
                            if (opKey in inFlightOutboxKeys) return
                            inFlightOutboxKeys = inFlightOutboxKeys + opKey
                            jumpScope.launch {
                                try {
                                    action()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    viewModel.showToast(outboxActionError)
                                } finally {
                                    inFlightOutboxKeys = inFlightOutboxKeys - opKey
                                }
                            }
                        }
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
                                activeModal = SettingsModal.SmbDvr
                            },
                            onSaveSyncConfig = { cfg, pass, phrase ->
                                viewModel.saveUserSyncConfig(cfg, pass, phrase)
                            },
                            onTestConnection = viewModel.userSync::testUserSyncConnection,
                            onSyncNow = viewModel::syncNowWithUserRemote,
                            syncPinOwner = ProfileController.syncPinOwner(
                                state.profiles, state.userSyncStatus.pendingParentalRelaxations,
                            )?.name,
                            hasParentOrAdminPin = state.parent.enabled || state.profiles.any {
                                it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
                            },
                            onConfirmProfileSync = viewModel::confirmPendingParentalRelaxationSync,
                            onDismissProfileSync = viewModel::dismissPendingParentalRelaxationSync,
                            onClearSync = { jumpScope.launch { viewModel.settings.clearUserSyncConfigOnIo() } },
                            personalizationHealth = state.personalizationHealth,
                            outboxSyncStatus = state.outboxSyncStatus,
                            onRepairPersonalization = { watchlist, followed, keepRecoverableBase ->
                                viewModel.repairPersonalizationStore(
                                    watchlist = watchlist,
                                    followed = followed,
                                    keepRecoverableBase = keepRecoverableBase,
                                )
                            },
                            onResolveOutboxUseLocal = { entry ->
                                runOutboxAction(entry) { viewModel.resolveOutboxConflictUseLocal(entry) }
                            },
                            onResolveOutboxUseServer = { entry ->
                                runOutboxAction(entry) { viewModel.resolveOutboxConflictUseServer(entry) }
                            },
                            onRetryBlockedOutbox = { entry ->
                                runOutboxAction(entry) { viewModel.retryBlockedOutboxEntry(entry) }
                            },
                        )
                    }
                    item(key = SettingsCardId.HELP_PRIVACY.gridKey) {
                        HelpPrivacySettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.HELP_PRIVACY),
                            onMarkFocus = ::markFocus,
                            onOpenFeedback = { activeModal = SettingsModal.Feedback },
                            onOpenPrivacy = { activeModal = SettingsModal.Privacy },
                            onOpenLicenses = { activeModal = SettingsModal.Licenses },
                        )
                    }
                    item(key = SettingsCardId.PLAYBACK.gridKey) {
                        PlaybackSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            focusRestore = focusRestore,
                            cardModifier = cardMod(SettingsCardId.PLAYBACK),
                            onMarkFocus = ::markFocus,
                            onOpenRemoteKeys = { activeModal = SettingsModal.RemoteKeys },
                            onOpenCaptionStyle = { activeModal = SettingsModal.CaptionStyle },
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
                            onOpenCountryFilter = { activeModal = SettingsModal.CountryFilter },
                            onOpenTitleOptimizerWords = { activeModal = SettingsModal.TitleOptimizerWords },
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
                            onOpenJellyfinModal = { activeModal = SettingsModal.Jellyfin },
                            onConfirmDisconnectJellyfin = { activeModal = SettingsModal.ConfirmDisconnectJellyfin },
                            onSaveTmdbToken = { token -> jumpScope.launch { viewModel.settings.setTmdbReadTokenOnIo(token) } },
                        )
                    }
                    item(key = SettingsCardId.PLEX_AV.gridKey) {
                        PlexAvSettingsCard(
                            state = state,
                            viewModel = viewModel,
                            cardModifier = cardMod(SettingsCardId.PLEX_AV),
                            onOpenSignInModal = {
                                lastMarkedCard = SettingsCardId.PLEX_AV
                                activeModal = SettingsModal.PlexSignIn
                            },
                            onOpenHomeUserSwitcher = {
                                lastMarkedCard = SettingsCardId.PLEX_AV
                                activeModal = SettingsModal.PlexHomeSwitcher
                            },
                            onConfirmDisconnect = {
                                lastMarkedCard = SettingsCardId.PLEX_AV
                                activeModal = SettingsModal.ConfirmDisconnectPlex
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
                                onOpenManageAll = { activeModal = SettingsModal.AllHiddenChannels },
                                firstRestoreFocusRequester = LocalSettingRequesters.current[SettingTarget.HiddenChannels],
                            )
                        }
                    }
                }
            }
        }
    }

    if (state.lanSetup.isActive) {
        LanSetupModal(
            lanSetup = state.lanSetup,
            onDismiss = { viewModel.stopLanOnboarding() },
        )
    }

    val availableProfileGroups = remember(state.buckets, state.availableCustomGroups) {
        state.buckets + state.availableCustomGroups
    }

    when (val modal = activeModal) {
        null,
        SettingsModal.Pin,
        SettingsModal.KidsUnlockPin,
        SettingsModal.Restrictions,
        SettingsModal.Search,
        -> Unit

        SettingsModal.AllHiddenChannels -> if (hiddenChannels.isNotEmpty()) {
            AllHiddenChannelsDialog(
                hiddenChannels = hiddenChannels,
                onRestoreChannel = { ch -> viewModel.setChannelHidden(ch.channelId, hidden = false, title = ch.title) },
                onDismiss = { activeModal = null },
            )
        }

        SettingsModal.ConfirmDisablePin -> DialbirdConfirmDialog(
            title = stringResource(Res.string.parental_disable_pin_confirm_title),
            body = stringResource(Res.string.parental_disable_pin_confirm_body),
            confirmLabel = stringResource(Res.string.parental_turn_off_pin),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                activeModal = null
                focusRestore.evict("parent_off")
                viewModel.disableParentalControls()
            },
            onDismiss = { activeModal = null },
        )

        SettingsModal.Feedback -> FeedbackDialog(state) { activeModal = null }
        SettingsModal.Privacy -> PrivacyPolicyDialog(state) { activeModal = null }
        SettingsModal.Licenses -> OpenSourceLicensesDialog { activeModal = null }

        is SettingsModal.SourceEditor -> {
            val target = modal.target
            val savedFilter = remember(target) { target.existing?.id?.let(viewModel::getSourceFilterDsl).orEmpty() }
            SourceEditorDialog(
                target = target,
                secretStore = viewModel.secretStore,
                onDismiss = { activeModal = null },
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

        is SettingsModal.FilterGroups -> {
            val src = modal.source
            SourceGroupFilterDialog(
                source = src,
                onLoadGroups = { viewModel.fetchSourceAvailableGroups(src.id) },
                onSaveGroups = { chosen -> viewModel.updateSourceIncludedGroups(src.id, chosen) },
                onDismiss = { activeModal = null },
            )
        }

        SettingsModal.TvCloneImport -> TvCloneImportDialog(
            onDiscoverTvs = viewModel::discoverLanCloneTvs,
            onPullAndImport = viewModel::pullLanCloneAndImport,
            onDismiss = { activeModal = null },
            onProbeFingerprint = viewModel::probeLanCloneFingerprint,
        )

        SettingsModal.TvCloneShare -> {
            val cancelCloneFocus = remember { FocusRequester() }
            AdaptiveDialogScaffold(
                title = stringResource(Res.string.tv_clone_share_title),
                onDismissRequest = { activeModal = null },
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
                            onClick = { activeModal = null },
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
                        activeModal = null
                        viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = false)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.tv_clone_share_with_creds),
                            accentTint = DialbirdRose,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            activeModal = null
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

        SettingsModal.Backup -> BackupRestoreDialog(
            viewModel = viewModel,
            onDismiss = { activeModal = null },
        )

        SettingsModal.RemoteKeys -> RemoteKeyMappingDialog(
            bindings = state.remoteKeyBindings,
            onSave = viewModel::setRemoteKeyBindings,
            onReset = viewModel.settings::resetRemoteKeyBindings,
            onDismiss = { activeModal = null },
        )

        SettingsModal.CaptionStyle -> CaptionStyleDialog(
            style = state.captionStyle,
            onSave = viewModel::setCaptionStyle,
            onReset = viewModel::resetCaptionStyle,
            onDismiss = { activeModal = null },
        )

        SettingsModal.AddExtraEpg -> AddExtraEpgDialog(
            onAdd = viewModel::addExtraEpgSource,
            onDismiss = { activeModal = null },
        )

        SettingsModal.SmbDvr -> SmbDvrConfigDialog(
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
            onDismiss = { activeModal = null },
        )

        SettingsModal.Jellyfin -> JellyfinConfigDialog(
            jellyfinState = state.jellyfin,
            onStartQuickConnect = viewModel::startJellyfinQuickConnect,
            onCancelQuickConnect = viewModel::cancelJellyfinQuickConnect,
            onSignInPassword = viewModel::signInJellyfinWithPassword,
            onDiscoverServers = if (state.isMutationRestricted) null else viewModel::discoverJellyfinServers,
            onDismiss = {
                viewModel.cancelJellyfinQuickConnect()
                activeModal = null
            },
        )

        SettingsModal.ConfirmDisconnectJellyfin -> DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_jellyfin_disconnect_title),
            body = stringResource(Res.string.settings_jellyfin_disconnect_body),
            confirmLabel = stringResource(Res.string.settings_jellyfin_disconnect_btn),
            destructive = true,
            onConfirm = {
                activeModal = null
                focusRestore.evict("jellyfin_disconnect")
                viewModel.disconnectJellyfin()
            },
            onDismiss = { activeModal = null },
        )

        SettingsModal.PlexSignIn -> PlexSignInSettingsDialog(
            state = state,
            viewModel = viewModel,
            onDismiss = {
                if (state.plex.isSigningIn || state.plex.pinCode.isNotBlank()) {
                    viewModel.cancelPlexAuth()
                }
                activeModal = null
            },
        )

        SettingsModal.PlexHomeSwitcher -> {
            val switchableHomeUsers = remember(
                state.plex.homeUsers,
                state.activeProfile,
                state.parent,
                state.kidsSettingsUnlocked,
            ) {
                switchablePlexHomeUsersForSettings(state)
            }
            if (switchableHomeUsers.isEmpty()) {
                LaunchedEffect(Unit) { activeModal = null }
            } else {
                PlexHomeUserSwitcherDialog(
                    users = switchableHomeUsers,
                    activeUserUuid = state.plex.activeHomeUserUuid,
                    onSwitchUser = viewModel::switchPlexHomeUser,
                    onDismiss = { activeModal = null },
                    homeSessionLocked = state.plex.homeSessionLocked,
                )
            }
        }

        SettingsModal.ConfirmDisconnectPlex -> DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_plex_disconnect_title),
            body = stringResource(Res.string.settings_plex_disconnect_body),
            confirmLabel = stringResource(Res.string.settings_plex_disconnect_btn),
            destructive = true,
            onConfirm = {
                activeModal = null
                focusRestore.evict("plex_disconnect")
                viewModel.disconnectPlex()
            },
            onDismiss = { activeModal = null },
        )

        SettingsModal.CountryFilter -> CountryFilterDialog(
            selectedCountries = state.allowedCountries,
            includeUntagged = state.countryFilterIncludeUntagged,
            mode = state.countryFilterMode,
            allEnabledChannels = state.allEnabledChannels,
            onToggleCountry = viewModel::toggleAllowedCountry,
            onClearAll = { viewModel.setAllowedCountries(emptySet()) },
            onIncludeUntaggedChanged = viewModel::setCountryFilterIncludeUntagged,
            onModeChanged = viewModel::setCountryFilterMode,
            onDismiss = { activeModal = null },
        )

        SettingsModal.TitleOptimizerWords -> TitleOptimizerWordsDialog(
            words = state.titleOptimizerWords,
            onSaveWords = viewModel::setTitleOptimizerWords,
            onResetDefaults = viewModel::resetTitleOptimizerWords,
            onDismiss = { activeModal = null },
        )

        is SettingsModal.DeleteExtraEpg -> {
            val epg = modal.epg
            DialbirdConfirmDialog(
                title = stringResource(Res.string.settings_delete_epg_title),
                body = stringResource(Res.string.settings_delete_epg_body, epg.name),
                confirmLabel = stringResource(Res.string.common_delete),
                cancelLabel = stringResource(Res.string.common_cancel),
                destructive = true,
                onConfirm = {
                    val id = epg.id
                    activeModal = null
                    focusRestore.evict("epg_del_$id")
                    viewModel.deleteExtraEpgSource(id)
                },
                onDismiss = { activeModal = null },
            )
        }

        is SettingsModal.DeleteSource -> {
            val src = modal.source
            DialbirdConfirmDialog(
                title = stringResource(Res.string.settings_delete_source_title),
                body = stringResource(Res.string.settings_delete_source_body, src.name),
                confirmLabel = stringResource(Res.string.settings_delete_source_confirm),
                cancelLabel = stringResource(Res.string.common_cancel),
                destructive = true,
                onConfirm = {
                    val id = src.id
                    activeModal = null
                    focusRestore.evict("src_del_$id")
                    focusRestore.evict("src_edit_$id")
                    focusRestore.evict("src_filter_$id")
                    viewModel.deleteSource(id)
                },
                onDismiss = { activeModal = null },
            )
        }

        SettingsModal.CreateProfile -> ProfileEditorDialog(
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
                activeModal = null
            },
            onDismiss = { activeModal = null },
        )

        is SettingsModal.EditProfile -> {
            val target = modal.profile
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
                    activeModal = null
                },
                onDismiss = { activeModal = null },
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

        is SettingsModal.DeleteProfile -> {
            val target = modal.profile
            DialbirdConfirmDialog(
                title = stringResource(Res.string.profiles_delete_confirm_title),
                body = stringResource(Res.string.profiles_delete_confirm_body, target.name),
                confirmLabel = stringResource(Res.string.common_delete),
                cancelLabel = stringResource(Res.string.common_cancel),
                destructive = true,
                onConfirm = {
                    val id = target.id
                    val authRequired = ProfileController.manageAuthRequirement(
                        state = state,
                        existing = target,
                        changesPin = false,
                        turnsOffKids = false,
                        deleting = true,
                    ) != ProfileController.ProfileManageAuth.NONE
                    if (authRequired) {
                        activeModal = SettingsModal.DeleteAuthProfile(target)
                    } else {
                        activeModal = null
                        focusRestore.evict("prof_del_$id")
                        focusRestore.evict("prof_edit_$id")
                        focusRestore.evict("prof_switch_$id")
                        jumpScope.launch { viewModel.deleteProfile(id) }
                    }
                },
                onDismiss = { activeModal = null },
            )
        }

        is SettingsModal.DeleteAuthProfile -> {
            val target = modal.profile
            ProfilePinPromptDialog(
                title = stringResource(Res.string.profiles_delete_confirm_title),
                subtitle = stringResource(Res.string.profiles_auth_pin_body, target.name),
                onSubmitPin = { pin -> viewModel.deleteProfile(target.id, pin) },
                onSuccess = {
                    focusRestore.evict("prof_del_${target.id}")
                    focusRestore.evict("prof_edit_${target.id}")
                    focusRestore.evict("prof_switch_${target.id}")
                    activeModal = null
                },
                onDismiss = { activeModal = null },
                lockoutSeconds = { viewModel.pinLockoutRemainingSeconds(ProfileController.PinGate.PROFILE_MANAGEMENT) },
            )
        }

        is SettingsModal.SwitchPinProfile -> {
            val target = modal.profile
            ProfileSwitchPinFlow(
                state = state,
                target = target,
                onSwitchProfile = { profileId, kidsExitPin, targetPin ->
                    viewModel.switchProfile(profileId, kidsExitPin, targetPin)
                },
                onSuccess = { activeModal = null },
                onDismiss = { activeModal = null },
                onVerifyKidsExitPin = { pin -> viewModel.verifyKidsExitPin(pin) },
                pinLockoutSeconds = { gate -> viewModel.pinLockoutRemainingSeconds(gate) },
            )
        }
    }
}
