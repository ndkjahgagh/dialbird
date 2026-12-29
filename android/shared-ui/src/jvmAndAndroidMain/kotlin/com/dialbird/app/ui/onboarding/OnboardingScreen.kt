package com.dialbird.app.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.resolveOnboardingSteps
import com.dialbird.app.ui.DialbirdPlayGlyph
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.settings.JellyfinConfigDialog
import com.dialbird.app.ui.settings.LanSetupModal
import com.dialbird.app.ui.settings.PrivacyPolicyDialog
import com.dialbird.app.ui.settings.SourceEditorDialog
import com.dialbird.app.ui.settings.SourceEditorTarget
import com.dialbird.app.ui.settings.TvCloneImportDialog
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberDialbirdDisplayFontFamily
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
fun OnboardingScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
) {
    var draftModules by remember(state.modulesConfigured, state.enabledModules) {
        mutableStateOf(
            if (state.modulesConfigured) state.enabledModules
            else EnabledAppModules(
                iptvLive = true,
                sportsHub = true,
                dvrRecordings = true,
                iptvVod = false,
                plex = false,
                jellyfin = false,
            ),
        )
    }
    var modulesValidationError by remember { mutableStateOf(false) }
    var modulesValidationSeq by remember { mutableIntStateOf(0) }
    val steps = remember(draftModules) { resolveOnboardingSteps(draftModules) }

    // UI-P1-17: Persist onboarding step across Activity recreation / process death.
    var step by rememberSaveable(state.onboardingInitialStep) {
        mutableIntStateOf(state.onboardingInitialStep.coerceIn(0, (steps.size - 1).coerceAtLeast(0)))
    }
    val safeStepIndex = step.coerceIn(0, (steps.size - 1).coerceAtLeast(0))
    val currentStepKind = steps[safeStepIndex]
    val isLastStep = safeStepIndex == steps.lastIndex

    var editorTarget by remember { mutableStateOf<SourceEditorTarget?>(null) }
    var showTvCloneImport by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var showJellyfinModal by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val primaryFocus = remember { FocusRequester() }
    val demoFocus = remember { FocusRequester() }
    val stepContentFocus = remember { FocusRequester() }
    val privacyFocus = remember { FocusRequester() }
    val focusRestoreScope = rememberTvFocusRestoreScope()

    // UI-P0-13: Restore TV focus after dismissing Privacy, Source Editor, TV Clone, Jellyfin, or LAN Setup modals.
    val anyModalOpen = showPrivacy || editorTarget != null || showTvCloneImport || showJellyfinModal || state.lanSetup.isActive
    val overlayVisible by androidx.compose.runtime.rememberUpdatedState(anyModalOpen)
    val canDemo = currentStepKind == OnboardingStepKind.WELCOME && !anyModalOpen &&
        !state.isProfileSelectionRequired && !state.isProfilePickerVisible && !state.isMutationRestricted &&
        !state.singlePlayer.isSinglePlayerOpen && state.multiView.tileChannels.isEmpty() &&
        !state.cast.isConnectingOrConnected && !state.isInPictureInPictureMode
    var showDemo by remember(state.activeProfile.id, canDemo) { mutableStateOf(false) }
    var restoreDemoFocus by remember(state.activeProfile.id, canDemo) { mutableStateOf(false) }
    if (showDemo) {
        LocalTvDemo(onExit = {
            restoreDemoFocus = state.isTvDevice
            showDemo = false
        })
        return
    }
    RestoreFocusOnOverlayDismiss(
        overlayOpen = anyModalOpen,
        restoreTargetProvider = { focusRestoreScope.lastFocused ?: stepContentFocus },
        fallbackTarget = primaryFocus,
        enabled = state.isTvDevice,
    )

    PlatformBackHandler(enabled = safeStepIndex > 0 || state.onboardingCanDismiss) {
        if (safeStepIndex > 0) {
            step = safeStepIndex - 1
        } else if (state.onboardingCanDismiss) {
            viewModel.finishOnboarding()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        val shortWindow = maxHeight < 420.dp
        val density = LocalDensity.current
        val compactModules = currentStepKind == OnboardingStepKind.MODULES &&
            (shortWindow || (maxHeight < 560.dp && density.fontScale > 1.2f))
        val imeInsets = WindowInsets.ime
        val editingShortWindow by remember(shortWindow, density, imeInsets) {
            derivedStateOf { shortWindow && imeInsets.getBottom(density) > 0 }
        }
        val safeX = if (state.isTvDevice) maxWidth * 0.05f else 14.dp
        val maxSkipWidth = (maxWidth - safeX * 2).coerceAtLeast(0.dp) * 0.48f
        val safeY = if (state.isTvDevice) maxHeight * 0.05f else if (shortWindow) 2.dp else 12.dp
        val activeLocale = rememberActiveDialbirdLocale()
        val displayTitleFont = rememberDialbirdDisplayFontFamily(activeLocale)

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = safeX, vertical = safeY)
                .widthIn(max = 864.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (shortWindow) 2.dp else 10.dp),
        ) {
            if (!editingShortWindow) Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = stringResource(Res.string.onboarding_step_indicator, safeStepIndex + 1, steps.size),
                        color = DialbirdAccentText,
                        fontSize = if (shortWindow) 11.sp else 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(
                            when (currentStepKind) {
                                OnboardingStepKind.WELCOME -> Res.string.onboarding_title_welcome
                                OnboardingStepKind.MODULES -> if (compactModules) Res.string.settings_cat_modules else Res.string.onboarding_title_modules
                                OnboardingStepKind.MARKETS -> Res.string.onboarding_title_local_stations
                                OnboardingStepKind.LEAGUES -> Res.string.onboarding_title_sports_leagues
                                OnboardingStepKind.TEAMS -> Res.string.onboarding_title_favorite_teams
                                OnboardingStepKind.PLEX_SIGN_IN -> Res.string.onboarding_title_plex_signin
                                OnboardingStepKind.JELLYFIN_SIGN_IN -> Res.string.onboarding_title_jellyfin_signin
                                OnboardingStepKind.PLAYLIST -> Res.string.onboarding_title_connect_provider
                            },
                        ),
                        fontFamily = displayTitleFont,
                        color = DialbirdWhite,
                        fontSize = if (state.isTvDevice) 26.sp else if (shortWindow || compactModules) 17.sp else 22.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }

                if (state.onboardingCanDismiss || safeStepIndex > 0) {
                    // An unconstrained translation can consume the entire header width,
                    // wrapping the step counter down the page and hiding the module list.
                    val skipSetup = stringResource(Res.string.onboarding_skip_setup)
                    DialbirdActionPill(
                        label = if (compactModules) stringResource(Res.string.onboarding_skip_compact) else skipSetup,
                        contentDescription = skipSetup.takeIf { compactModules },
                        modifier = if (compactModules) Modifier.widthIn(max = maxSkipWidth) else Modifier,
                    ) {
                        if (draftModules.iptvLive || draftModules.hasAnyVod) {
                            viewModel.setEnabledAppModules(draftModules)
                        }
                        viewModel.finishOnboarding()
                    }
                }
            }

            if (!editingShortWindow) Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (i in steps.indices) {
                    val segColor = when {
                        i == safeStepIndex -> DialbirdGold
                        i < safeStepIndex -> DialbirdGold.copy(alpha = 0.55f)
                        else -> DialbirdBorderSubtle
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(if (i == safeStepIndex) 4.dp else 3.dp)
                            .clip(OnboardingProgressShape)
                            .background(segColor),
                    )
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (currentStepKind) {
                    OnboardingStepKind.WELCOME -> WelcomeStep(
                        appLanguageTag = state.appLanguageTag,
                        onSelectLanguage = viewModel::setAppLanguage,
                        privacyFocus = privacyFocus,
                        onPrivacy = {
                            focusRestoreScope.record(privacyFocus)
                            showPrivacy = true
                        },
                    )
                    OnboardingStepKind.MODULES -> ModulesStep(
                        firstFocus = stepContentFocus,
                        modules = draftModules,
                        showValidationError = modulesValidationError,
                        compact = compactModules,
                        validationErrorSeq = modulesValidationSeq,
                        onUpdateModules = { updated ->
                            draftModules = updated
                            if (updated.iptvLive || updated.hasAnyVod) {
                                modulesValidationError = false
                            }
                        },
                    )
                    OnboardingStepKind.MARKETS -> MarketsStep(
                        firstFocus = stepContentFocus,
                        metros = state.availableMetros,
                        selectedRegions = state.selectedRegions,
                        selectedMetros = state.selectedMetros,
                        onToggleRegion = { viewModel.toggleRegionSelection(it) },
                        onToggleMetro = { viewModel.toggleMetroSelection(it) },
                    )
                    OnboardingStepKind.LEAGUES -> LeaguesStep(
                        firstFocus = stepContentFocus,
                        leagues = state.availableLeagues,
                        enabledLeagues = state.enabledLeagues,
                        onToggleLeague = { viewModel.toggleLeagueSelection(it) },
                        onSelectAll = { viewModel.setEnabledLeagues(state.availableLeagues.map { it.key }.toSet()) },
                        onClearAll = { viewModel.setEnabledLeagues(emptySet()) },
                    )
                    OnboardingStepKind.TEAMS -> TeamsStep(
                        firstFocus = stepContentFocus,
                        state = state,
                        onToggleTeam = { key, enabled -> viewModel.toggleMyTeamEnabled(key, enabled) },
                    )
                    OnboardingStepKind.PLEX_SIGN_IN -> PlexOnboardingStep(
                        firstFocus = stepContentFocus,
                        state = state,
                        qrMatrixProvider = { url -> viewModel.generateQrMatrix(url, 220) },
                        onStartPinAuth = viewModel::startPlexPinAuth,
                        onCancelPinAuth = viewModel::cancelPlexAuth,
                        onConfigureManualServer = { url, token, name, machineId ->
                            scope.launch { viewModel.configurePlexServerManually(url, token, name, machineId) }
                        },
                    )
                    OnboardingStepKind.JELLYFIN_SIGN_IN -> JellyfinOnboardingStep(
                        firstFocus = stepContentFocus,
                        state = state,
                        onOpenConnectModal = {
                            focusRestoreScope.record(stepContentFocus)
                            showJellyfinModal = true
                        },
                    )
                    OnboardingStepKind.PLAYLIST -> PlaylistStep(
                        firstFocus = stepContentFocus,
                        onRecordTriggerFocus = focusRestoreScope::record,
                        sources = state.sources,
                        isSyncing = state.isSyncing,
                        isTvDevice = state.isTvDevice,
                        onAddXtream = { editorTarget = SourceEditorTarget(null, SourceType.XTREAM) },
                        onAddPortal = { editorTarget = SourceEditorTarget(null, SourceType.STALKER) },
                        onAddM3u = { editorTarget = SourceEditorTarget(null, SourceType.M3U_PLAYLIST) },
                        onAddHdHomeRun = { editorTarget = SourceEditorTarget(null, SourceType.HDHOMERUN) },
                        onAddDispatcharr = { editorTarget = SourceEditorTarget(null, SourceType.DISPATCHARR) },
                        onStartQr = { viewModel.startLanOnboarding() },
                        onImportFromTv = { showTvCloneImport = true },
                    )
                }
            }

            // UI-SH-P1-06: Guard background TV focus requests when any onboarding modal is open
            // so completing a source/Jellyfin/Plex save inside a modal never steals focus behind it.
            LaunchedEffect(
                currentStepKind,
                state.isTvDevice,
                // Modal dismissal belongs to RestoreFocusOnOverlayDismiss, not initial step focus.
                state.sources.isNotEmpty(),
                state.plex.isConfigured,
                state.jellyfin.isConfigured,
            ) {
                if (!state.isTvDevice || overlayVisible) return@LaunchedEffect
                withFrameNanos { }
                if (overlayVisible) return@LaunchedEffect
                val target = when {
                    canDemo && restoreDemoFocus -> {
                        restoreDemoFocus = false
                        demoFocus
                    }
                    currentStepKind == OnboardingStepKind.WELCOME -> primaryFocus
                    currentStepKind == OnboardingStepKind.PLAYLIST && state.sources.isNotEmpty() -> primaryFocus
                    currentStepKind == OnboardingStepKind.PLEX_SIGN_IN && state.plex.isConfigured -> primaryFocus
                    currentStepKind == OnboardingStepKind.JELLYFIN_SIGN_IN && state.jellyfin.isConfigured -> primaryFocus
                    else -> stepContentFocus
                }
                if (!target.requestFocusSafely()) {
                    primaryFocus.requestFocusSafely()
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (safeStepIndex > 0) {
                    DialbirdActionPill(
                        stringResource(Res.string.common_back),
                        selected = false,
                        modifier = Modifier.weight(1f, fill = false).padding(end = 8.dp),
                        maxLines = 2,
                    ) {
                        step = safeStepIndex - 1
                    }
                } else if (canDemo) {
                    DialbirdActionPill(
                        stringResource(Res.string.demo_try),
                        modifier = Modifier.weight(1f, fill = false).padding(end = 8.dp),
                        focusRequester = demoFocus,
                        leadingIcon = { DialbirdPlayGlyph(tint = it, size = 16.dp) },
                        maxLines = 2,
                    ) { showDemo = true }
                } else {
                    Spacer(Modifier.width(8.dp))
                }

                val nextLabel = when {
                    currentStepKind == OnboardingStepKind.WELCOME -> stringResource(Res.string.onboarding_get_started)
                    isLastStep -> stringResource(Res.string.onboarding_finish_setup)
                    else -> stringResource(Res.string.common_continue)
                }
                DialbirdActionPill(
                    label = nextLabel,
                    selected = true,
                    accentTint = DialbirdGold,
                    modifier = Modifier.weight(1f, fill = false).widthIn(min = 136.dp),
                    maxLines = 2,
                    focusRequester = primaryFocus,
                ) {
                    if (currentStepKind == OnboardingStepKind.MODULES) {
                        if (!draftModules.iptvLive && !draftModules.hasAnyVod) {
                            modulesValidationError = true
                            modulesValidationSeq++
                            return@DialbirdActionPill
                        }
                        viewModel.setEnabledAppModules(draftModules)
                    }
                    if (!isLastStep) {
                        step = safeStepIndex + 1
                    } else {
                        viewModel.finishOnboarding()
                    }
                }
            }
        }

        if (showPrivacy) PrivacyPolicyDialog(state) { showPrivacy = false }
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
        editorTarget?.let { target ->
            val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId, SystemTimeZoneRevision.current) {
                resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
            }
            SourceEditorDialog(
                target = target,
                secretStore = viewModel.secretStore,
                onDismiss = { editorTarget = null },
                onSave = viewModel::saveSourceWithFilterAndSync,
                onLoadDraftGroups = viewModel::fetchDraftSourceGroups,
                onCatchupOffsetSaved = viewModel::setSourceCatchupOffsetMinutes,
                onDiscoverHdHomeRun = viewModel::discoverHdHomeRunTuners,
                onTestDispatcharr = viewModel::testDispatcharrConnection,
                onDiscoverDispatcharr = viewModel::discoverDispatcharrServers,
                onProbeHdHomeRun = viewModel::probeHdHomeRunBase,
                activeTimeZone = activeTimeZone,
            )
        }

        if (showTvCloneImport) {
            TvCloneImportDialog(
                onDiscoverTvs = viewModel::discoverLanCloneTvs,
                onProbeFingerprint = viewModel::probeLanCloneFingerprint,
                onPullAndImport = viewModel::pullLanCloneAndImport,
                onDismiss = { showTvCloneImport = false },
            )
        }

        if (state.lanSetup.isActive) {
            LanSetupModal(
                lanSetup = state.lanSetup,
                onDismiss = { viewModel.stopLanOnboarding() },
            )
        }
    }
}

/** Onboarding source-row state: a failed or still-running first sync must not look like a healthy source. */
internal enum class OnboardingSourceStatus { SYNCING, ERROR, PENDING, OK }

internal fun onboardingSourceStatus(isSyncing: Boolean, lastSyncError: String, lastSyncEpochSec: Long): OnboardingSourceStatus =
    when {
        isSyncing -> OnboardingSourceStatus.SYNCING
        lastSyncError.isNotBlank() -> OnboardingSourceStatus.ERROR
        lastSyncEpochSec <= 0L -> OnboardingSourceStatus.PENDING
        else -> OnboardingSourceStatus.OK
    }
