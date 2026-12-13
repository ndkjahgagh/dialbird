package com.dialbird.app.ui.onboarding

import androidx.compose.foundation.Image
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import com.dialbird.app.DialbirdStore
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.i18n.DialbirdStringMappers
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.BoxWithConstraints
import com.dialbird.app.ui.settings.PrivacyPolicyDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.settings.JellyfinConfigDialog
import com.dialbird.app.ui.settings.LanSetupModal
import com.dialbird.app.ui.settings.SourceEditorDialog
import com.dialbird.app.ui.settings.SourceEditorTarget
import com.dialbird.app.ui.settings.TvCloneImportDialog
import com.dialbird.app.ui.settings.editorFieldColors
import com.dialbird.app.ui.vod.PlexQuickSignInCard
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class OnboardingStepKind {
    WELCOME,
    MODULES,
    MARKETS,
    LEAGUES,
    TEAMS,
    PLEX_SIGN_IN,
    JELLYFIN_SIGN_IN,
    PLAYLIST,
}

fun resolveOnboardingSteps(modules: EnabledAppModules): List<OnboardingStepKind> = buildList {
    add(OnboardingStepKind.WELCOME)
    add(OnboardingStepKind.MODULES)
    if (modules.effectiveSports) {
        add(OnboardingStepKind.MARKETS)
        add(OnboardingStepKind.LEAGUES)
        add(OnboardingStepKind.TEAMS)
    }
    if (modules.plex) {
        add(OnboardingStepKind.PLEX_SIGN_IN)
    }
    if (modules.jellyfin) {
        add(OnboardingStepKind.JELLYFIN_SIGN_IN)
    }
    if (modules.iptvLive || modules.iptvVod) {
        add(OnboardingStepKind.PLAYLIST)
    }
}

@Serializable
private data class OnboardingLeagueSlugRef(
    val league_key: String = "",
)

@OptIn(ExperimentalLayoutApi::class)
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
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val primaryFocus = remember { FocusRequester() }
    val stepContentFocus = remember { FocusRequester() }
    val privacyFocus = remember { FocusRequester() }
    val focusRestoreScope = rememberTvFocusRestoreScope()

    // UI-P0-13: Restore TV focus after dismissing Privacy, Source Editor, TV Clone, Jellyfin, or LAN Setup modals.
    val anyModalOpen = showPrivacy || editorTarget != null || showTvCloneImport || showJellyfinModal || state.lanSetup.isActive
    val canDemo = currentStepKind == OnboardingStepKind.WELCOME && !anyModalOpen &&
        !state.isProfileSelectionRequired && !state.isProfilePickerVisible && !state.isMutationRestricted &&
        !state.singlePlayer.isSinglePlayerOpen && state.multiView.tileChannels.isEmpty() &&
        !state.cast.isConnectingOrConnected && !state.isInPictureInPictureMode
    var showDemo by remember(state.activeProfile.id, canDemo) { mutableStateOf(false) }
    if (showDemo) {
        LocalTvDemo(onExit = { showDemo = false })
        return
    }
    RestoreFocusOnOverlayDismiss(
        overlayOpen = anyModalOpen,
        restoreTargetProvider = { focusRestoreScope.lastFocused ?: stepContentFocus },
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
        val imeInsets = WindowInsets.ime
        val editingShortWindow by remember(shortWindow, density, imeInsets) {
            androidx.compose.runtime.derivedStateOf { shortWindow && imeInsets.getBottom(density) > 0 }
        }
        val safeX = if (state.isTvDevice) maxWidth * 0.05f else 14.dp
        val safeY = if (state.isTvDevice) maxHeight * 0.05f else if (shortWindow) 2.dp else 12.dp
        val activeLocale = rememberActiveDialbirdLocale()
        val displayTitleFont = if (DialbirdLocales.needsSystemFont(activeLocale)) FontFamily.Default else FontFamily.Serif

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = safeX, vertical = safeY),
            verticalArrangement = Arrangement.spacedBy(if (shortWindow) 2.dp else 10.dp),
        ) {
            // Header & Step Indicator
            if (!editingShortWindow) Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = stringResource(Res.string.onboarding_step_indicator, safeStepIndex + 1, steps.size),
                        color = com.dialbird.app.ui.theme.DialbirdAccentText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(
                            when (currentStepKind) {
                                OnboardingStepKind.WELCOME -> Res.string.onboarding_title_welcome
                                OnboardingStepKind.MODULES -> Res.string.onboarding_title_modules
                                OnboardingStepKind.MARKETS -> Res.string.onboarding_title_local_stations
                                OnboardingStepKind.LEAGUES -> Res.string.onboarding_title_sports_leagues
                                OnboardingStepKind.TEAMS -> Res.string.onboarding_title_favorite_teams
                                OnboardingStepKind.PLEX_SIGN_IN -> Res.string.onboarding_title_plex_signin
                                OnboardingStepKind.JELLYFIN_SIGN_IN -> Res.string.onboarding_title_jellyfin_signin
                                OnboardingStepKind.PLAYLIST -> Res.string.onboarding_title_connect_provider
                            }
                        ),
                        fontFamily = displayTitleFont,
                        color = DialbirdWhite,
                        fontSize = if (state.isTvDevice) 26.sp else if (shortWindow) 17.sp else 22.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }

                if (state.onboardingCanDismiss || safeStepIndex > 0) {
                    DialbirdActionPill(stringResource(Res.string.onboarding_skip_setup), selected = false) {
                        if (draftModules.iptvLive || draftModules.hasAnyVod) {
                            viewModel.setEnabledAppModules(draftModules)
                        }
                        viewModel.finishOnboarding()
                    }
                }
            }

            // Progress Bar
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
                            .height(if (i == safeStepIndex) 5.dp else 3.dp)
                            .clip(OnboardingProgressShape)
                            .background(segColor),
                    )
                }
            }

            // Step Body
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

            // Footer Navigation (UI-P1-02: Always keep compact Back / Continue reachable even when IME is open in landscape!)
            LaunchedEffect(currentStepKind, state.isTvDevice, state.sources.isNotEmpty(), state.plex.isConfigured, state.jellyfin.isConfigured) {
                if (state.isTvDevice) {
                    androidx.compose.runtime.withFrameNanos { }
                    val target = when {
                        currentStepKind == OnboardingStepKind.WELCOME -> primaryFocus
                        currentStepKind == OnboardingStepKind.PLAYLIST && state.sources.isNotEmpty() -> primaryFocus
                        currentStepKind == OnboardingStepKind.PLEX_SIGN_IN && state.plex.isConfigured -> primaryFocus
                        currentStepKind == OnboardingStepKind.JELLYFIN_SIGN_IN && state.jellyfin.isConfigured -> primaryFocus
                        else -> stepContentFocus
                    }
                    if (runCatching { target.requestFocus() }.isFailure) {
                        runCatching { primaryFocus.requestFocus() }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (safeStepIndex > 0) {
                    DialbirdActionPill(stringResource(Res.string.common_back), selected = false, maxLines = 1) {
                        step = safeStepIndex - 1
                    }
                } else if (canDemo) {
                    DialbirdActionPill(
                        stringResource(Res.string.demo_try),
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                    ) { showDemo = true }
                } else {
                    Spacer(Modifier.width(8.dp))
                }

                val nextLabel = when {
                    currentStepKind == OnboardingStepKind.WELCOME -> stringResource(Res.string.onboarding_get_started_with_arrow, "").trim()
                    isLastStep -> stringResource(Res.string.onboarding_finish_setup)
                    else -> stringResource(Res.string.common_continue)
                }
                DialbirdActionPill(
                    label = nextLabel,
                    selected = true,
                    accentTint = DialbirdGold,
                    maxLines = 1,
                    focusRequester = primaryFocus,
                ) {
                    if (currentStepKind == OnboardingStepKind.MODULES) {
                        if (!draftModules.iptvLive && !draftModules.hasAnyVod) {
                            modulesValidationError = true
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

        if (showPrivacy) PrivacyPolicyDialog { showPrivacy = false }
        if (showJellyfinModal) {
            JellyfinConfigDialog(
                jellyfinState = state.jellyfin,
                onStartQuickConnect = viewModel::startJellyfinQuickConnect,
                onCancelQuickConnect = viewModel::cancelJellyfinQuickConnect,
                onSignInPassword = viewModel::signInJellyfinWithPassword,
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
                onSave = viewModel::saveSourceAndSync,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WelcomeStep(
    appLanguageTag: String,
    onSelectLanguage: (String) -> Unit,
    privacyFocus: FocusRequester,
    onPrivacy: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val minViewportHeight = maxHeight
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.fillMaxWidth().heightIn(min = minViewportHeight),
                contentAlignment = Alignment.Center,
            ) {
                val palette = LocalDialbirdColors.current
                Column(
                    Modifier.widthIn(max = 780.dp).fillMaxWidth()
                        .clip(OnboardingWelcomeCardShape)
                        .drawWithCache {
                            val sw = 1.dp.toPx()
                            val half = sw / 2f
                            val r = 18.dp.toPx()
                            val cr = CornerRadius(r, r)
                            val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                            val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                            val stroke = Stroke(width = sw)
                            val topAccentH = 3.dp.toPx()
                            val fill = palette.card
                            val border = palette.borderSubtle.copy(alpha = 0.8f)
                            val accent = palette.accent
                            onDrawBehind {
                                drawRoundRect(fill, cornerRadius = cr)
                                drawRect(accent, Offset.Zero, Size(size.width, topAccentH))
                                drawRoundRect(border, Offset(half, half), insetSize, insetCr, style = stroke)
                            }
                        }
                        .padding(horizontal = 22.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(OnboardingLogoPlaqueShape)
                                .background(DialbirdObsidian)
                                .border(1.dp, DialbirdGold.copy(alpha = 0.35f), OnboardingLogoPlaqueShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                painterResource(Res.drawable.dialbird_mark),
                                contentDescription = null,
                                modifier = Modifier.size(38.dp),
                            )
                        }
                        Text(
                            stringResource(Res.string.onboarding_welcome_heading),
                            color = DialbirdWhite,
                            fontSize = 21.sp,
                            lineHeight = 26.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        stringResource(Res.string.onboarding_welcome_body_1),
                        color = DialbirdTextMuted,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                    Text(
                        stringResource(Res.string.onboarding_welcome_body_2),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                    Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(Res.string.common_language),
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_system_default),
                                selected = appLanguageTag.isEmpty(),
                                accentTint = DialbirdGold,
                                selectable = true,
                                onClick = { onSelectLanguage(DialbirdLocales.SYSTEM_TAG) },
                            )
                            DialbirdLocales.SUPPORTED.forEach { localeOption ->
                                DialbirdActionPill(
                                    label = localeOption.endonym,
                                    selected = appLanguageTag == localeOption.tag,
                                    accentTint = DialbirdGold,
                                    selectable = true,
                                    onClick = { onSelectLanguage(localeOption.tag) },
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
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
}

@Composable
private fun ModulesStep(
    firstFocus: FocusRequester,
    modules: EnabledAppModules,
    showValidationError: Boolean,
    onUpdateModules: (EnabledAppModules) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(Res.string.onboarding_modules_prompt),
            color = DialbirdTextMuted,
            fontSize = 13.sp,
        )
        if (showValidationError) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(OnboardingChoiceTileShape)
                    .background(DialbirdRose.copy(alpha = 0.16f))
                    .border(1.dp, DialbirdRose, OnboardingChoiceTileShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = stringResource(Res.string.modules_at_least_one_required),
                    color = DialbirdRose,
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
            title = stringResource(Res.string.onboarding_modules_jellyfin_title),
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
    }
}

@Composable
private fun PlexOnboardingStep(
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
private fun JellyfinOnboardingStep(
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MarketsStep(
    firstFocus: FocusRequester,
    metros: List<MetroRegionConfig>,
    selectedRegions: Set<String>,
    selectedMetros: Set<String>,
    onToggleRegion: (String) -> Unit,
    onToggleMetro: (String) -> Unit,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val regions = remember(metros) { metros.map { it.region }.filter { it.isNotBlank() }.distinct() }
    val filteredMetros = remember(metros, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) metros else metros.filter {
            q in it.displayName.lowercase() || it.displayName.contains(q, ignoreCase = true) ||
                it.region.contains(q, ignoreCase = true) || it.cities.any { c -> c.contains(q, ignoreCase = true) }
        }
    }

    // UI-P1-17: Use multi-column Adaptive grid on TV too (no more wasted 60% single-column strip).
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 210.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "markets_header", span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(Res.string.onboarding_markets_prompt),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    regions.forEachIndexed { idx, reg ->
                        DialbirdActionPill(
                            label = DialbirdStringMappers.localizedRegionLabel(reg),
                            selected = reg in selectedRegions,
                            selectable = true,
                            role = Role.Checkbox,
                            focusRequester = if (idx == 0) firstFocus else null,
                        ) { onToggleRegion(reg) }
                    }
                }

                ClubhouseTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text(stringResource(Res.string.onboarding_markets_search_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                    singleLine = true,
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .then(if (regions.isEmpty()) Modifier.focusRequester(firstFocus) else Modifier),
                )
            }
        }
        if (filteredMetros.isEmpty()) item(key = "markets_empty", span = { GridItemSpan(maxLineSpan) }) {
            // No metros at all means the bundled sports/markets config is unavailable, not a search miss.
            val emptyText = if (metros.isEmpty()) Res.string.onboarding_sports_data_unavailable else Res.string.onboarding_markets_empty
            Text(stringResource(emptyText), color = DialbirdTextMuted, modifier = Modifier.padding(vertical = 12.dp))
        }
        items(filteredMetros, key = { it.key }) { metro ->
            val isSelected = metro.key in selectedMetros
            SelectableChoiceTile(
                title = metro.displayName,
                subtitle = DialbirdStringMappers.localizedRegionLabel(metro.region),
                selected = isSelected,
                accentColor = DialbirdGold,
                onClick = { onToggleMetro(metro.key) },
            )
        }
    }
}

@Composable
private fun LeaguesStep(
    firstFocus: FocusRequester,
    leagues: List<LeagueMeta>,
    enabledLeagues: Set<String>,
    onToggleLeague: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = pluralStringResource(Res.plurals.onboarding_leagues_prompt, enabledLeagues.size, enabledLeagues.size),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            // Select all / Clear are meaningless (and used to persist an empty league set) when no leagues loaded.
            if (leagues.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(stringResource(Res.string.onboarding_leagues_select_all), selected = false, onClick = onSelectAll)
                    DialbirdActionPill(stringResource(Res.string.common_clear), selected = false, onClick = onClearAll)
                }
            }
        }

        if (leagues.isEmpty()) {
            Text(
                text = stringResource(Res.string.onboarding_sports_data_unavailable),
                color = DialbirdTextMuted,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 190.dp),
            contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            items(leagues.size, key = { leagues[it].key }) { idx ->
                val lg = leagues[idx]
                // UI-P2-07: Never leak raw internal slug "COLLEGE-BASEBALL" — use localized league label cleanly.
                val localizedTitle = DialbirdStringMappers.localizedLeagueLabel(lg.key, lg.label)
                SelectableChoiceTile(
                    title = localizedTitle,
                    subtitle = "",
                    selected = lg.key in enabledLeagues,
                    accentColor = DialbirdLiveGreen,
                    focusRequester = if (idx == 0) firstFocus else null,
                    onClick = { onToggleLeague(lg.key) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeamsStep(
    firstFocus: FocusRequester,
    state: MainUiState,
    onToggleTeam: (String, Boolean) -> Unit,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filterLeague by rememberSaveable { mutableStateOf<String?>(null) }

    val teamLeaguesByKey = remember(state.myTeamEntities) {
        val parser = Json { ignoreUnknownKeys = true }
        state.myTeamEntities.associate { entity ->
            val keys = runCatching {
                parser.decodeFromString<List<OnboardingLeagueSlugRef>>(entity.leaguesJson).map { it.league_key }.toSet()
            }.getOrDefault(emptySet())
            entity.teamKey to keys
        }
    }

    // UI-P2-06: Memoize available team leagues and fallback map outside composition loop.
    val leagueFallbackByKey = remember(state.availableLeagues) {
        state.availableLeagues.associate { it.key to it.label }
    }
    val availableTeamLeagueKeys = remember(state.availableLeagues, teamLeaguesByKey) {
        val presentKeys = teamLeaguesByKey.values.flatten().toSet()
        state.availableLeagues.map { it.key }.filter { it in presentKeys }
    }

    // Latch initial enabled state per league filter so toggling a team never teleports the focused tile off-screen.
    val initialEnabledKeys = remember(filterLeague) {
        state.myTeamEntities.filter { it.enabled }.mapTo(HashSet()) { it.teamKey }
    }
    val filteredTeams = remember(state.myTeamEntities, searchQuery, filterLeague, teamLeaguesByKey, initialEnabledKeys) {
        val q = searchQuery.trim()
        state.myTeamEntities.filter { team ->
            val leagueOk = filterLeague == null || filterLeague in teamLeaguesByKey[team.teamKey].orEmpty()
            val queryOk = q.isEmpty() ||
                team.displayName.contains(q, ignoreCase = true) ||
                team.shortName.contains(q, ignoreCase = true) ||
                team.badgeCode.contains(q, ignoreCase = true)
            leagueOk && queryOk
        }.sortedWith(compareBy({ it.teamKey !in initialEnabledKeys }, { it.displayName }))
    }

    val enabledCount = remember(state.myTeamEntities) { state.myTeamEntities.count { it.enabled } }

    // UI-P1-17: Multi-column Adaptive grid on TV too.
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 220.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "teams_header", span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = pluralStringResource(Res.plurals.onboarding_teams_prompt, enabledCount, enabledCount),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ClubhouseTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text(stringResource(Res.string.onboarding_teams_search_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                        singleLine = true,
                        colors = editorFieldColors(),
                        modifier = Modifier.weight(1f).widthIn(max = 460.dp),
                    )
                }

                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.onboarding_teams_all_count, state.myTeamEntities.size),
                        selected = filterLeague == null,
                        selectable = true,
                        focusRequester = firstFocus,
                    ) {
                        filterLeague = null
                    }
                    availableTeamLeagueKeys.forEach { key ->
                        val fallback = leagueFallbackByKey[key] ?: key.uppercase()
                        val lbl = DialbirdStringMappers.localizedLeagueLabel(key, fallback)
                        DialbirdActionPill(lbl, selected = filterLeague == key, selectable = true) { filterLeague = key }
                    }
                }
            }
        }
        if (filteredTeams.isEmpty()) item(key = "teams_empty", span = { GridItemSpan(maxLineSpan) }) {
            // An empty team list (not just an empty filter result) means the bundled sports config is unavailable.
            val emptyText = if (state.myTeamEntities.isEmpty()) Res.string.onboarding_sports_data_unavailable else Res.string.onboarding_teams_empty
            Text(stringResource(emptyText), color = DialbirdTextMuted, modifier = Modifier.padding(vertical = 12.dp))
        }
        items(filteredTeams, key = { it.teamKey }, contentType = { "choice_tile" }) { team ->
            val leagueKeys = teamLeaguesByKey[team.teamKey].orEmpty()
            val resolvedSubtitle = if (leagueKeys.isEmpty()) {
                team.badgeCode
            } else {
                leagueKeys.mapNotNull { key ->
                    val fallback = leagueFallbackByKey[key] ?: return@mapNotNull null
                    DialbirdStringMappers.localizedLeagueLabel(key, fallback)
                }.joinToString(" · ").ifBlank { team.badgeCode }
            }
            SelectableChoiceTile(
                title = team.displayName,
                subtitle = resolvedSubtitle,
                selected = team.enabled,
                accentColor = DialbirdGold,
                onClick = { onToggleTeam(team.teamKey, !team.enabled) },
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun PlaylistStep(
    firstFocus: FocusRequester,
    onRecordTriggerFocus: (FocusRequester) -> Unit,
    isTvDevice: Boolean,
    sources: List<PlaylistSourceEntity>,
    isSyncing: Boolean,
    onAddXtream: () -> Unit,
    onAddM3u: () -> Unit,
    onAddPortal: () -> Unit,
    onAddHdHomeRun: () -> Unit,
    onAddDispatcharr: () -> Unit,
    onStartQr: () -> Unit,
    onImportFromTv: () -> Unit,
) {
    val xtreamFocus = remember { FocusRequester() }
    val m3uFocus = remember { FocusRequester() }
    val portalFocus = remember { FocusRequester() }
    val hdhrFocus = remember { FocusRequester() }
    val dispatcharrFocus = remember { FocusRequester() }
    val qrFocus = remember { FocusRequester() }
    val cloneFocus = remember { FocusRequester() }
    // On TV, Scan QR from Phone is the most ergonomic primary option; on handheld, Xtream is primary.
    val effectiveQrFocus = if (isTvDevice) firstFocus else qrFocus
    val effectiveXtreamFocus = if (isTvDevice) xtreamFocus else firstFocus

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(if (isTvDevice) Res.string.onboarding_playlist_prompt_tv else Res.string.onboarding_playlist_prompt_handheld),
            color = DialbirdTextMuted,
            fontSize = 13.sp,
        )

        // Primary recommended setup options
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (isTvDevice) {
                DialbirdActionPill(
                    label = stringResource(Res.string.onboarding_scan_qr),
                    selected = true,
                    accentTint = DialbirdGold,
                    focusRequester = effectiveQrFocus,
                    onClick = { onRecordTriggerFocus(effectiveQrFocus); onStartQr() },
                )
            }
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_xtream),
                selected = !isTvDevice,
                accentTint = DialbirdGold,
                focusRequester = effectiveXtreamFocus,
                onClick = { onRecordTriggerFocus(effectiveXtreamFocus); onAddXtream() },
            )
            DialbirdActionPill(
                label = stringResource(if (isTvDevice) Res.string.onboarding_add_m3u_tv else Res.string.onboarding_add_m3u_handheld),
                selected = false,
                accentTint = DialbirdLiveGreen,
                focusRequester = m3uFocus,
                onClick = { onRecordTriggerFocus(m3uFocus); onAddM3u() },
            )
        }

        Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))

        // Secondary provider / transfer options
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_stalker),
                focusRequester = portalFocus,
                onClick = { onRecordTriggerFocus(portalFocus); onAddPortal() },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_hdhomerun),
                focusRequester = hdhrFocus,
                onClick = { onRecordTriggerFocus(hdhrFocus); onAddHdHomeRun() },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_dispatcharr),
                focusRequester = dispatcharrFocus,
                onClick = { onRecordTriggerFocus(dispatcharrFocus); onAddDispatcharr() },
            )
            if (!isTvDevice) {
                DialbirdActionPill(
                    label = stringResource(Res.string.onboarding_scan_qr),
                    selected = false,
                    focusRequester = effectiveQrFocus,
                    onClick = { onRecordTriggerFocus(effectiveQrFocus); onStartQr() },
                )
            }
            DialbirdActionPill(
                label = stringResource(Res.string.tv_clone_import_btn),
                selected = false,
                focusRequester = cloneFocus,
                onClick = { onRecordTriggerFocus(cloneFocus); onImportFromTv() },
            )
        }

        if (sources.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(stringResource(Res.string.onboarding_configured_sources, sources.size), color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            sources.forEach { src ->
                val status = onboardingSourceStatus(isSyncing, src.lastSyncError, src.lastSyncEpochSec)
                val statusColor = when (status) {
                    OnboardingSourceStatus.SYNCING -> DialbirdGold
                    OnboardingSourceStatus.ERROR -> DialbirdRose
                    OnboardingSourceStatus.PENDING -> DialbirdTextMuted
                    OnboardingSourceStatus.OK -> DialbirdLiveGreen
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(OnboardingChoiceTileShape)
                        .background(DialbirdCardSurface)
                        .border(1.dp, if (status == OnboardingSourceStatus.ERROR) DialbirdRose.copy(alpha = 0.55f) else DialbirdCardDivider, OnboardingChoiceTileShape)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (status == OnboardingSourceStatus.SYNCING) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                color = statusColor,
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor))
                        }
                        val typeLabel = stringResource(DialbirdStringMappers.sourceTypeLabelRes(SourceType.fromString(src.sourceType)))
                        Text(
                            text = src.name,
                            color = DialbirdWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        DialbirdMetadataTag(
                            text = if (status == OnboardingSourceStatus.SYNCING) {
                                stringResource(Res.string.common_syncing)
                            } else {
                                pluralStringResource(Res.plurals.onboarding_source_channels, src.lastSyncChannelCount, typeLabel, src.lastSyncChannelCount)
                            },
                            tint = statusColor,
                        )
                    }
                    if (status == OnboardingSourceStatus.ERROR) {
                        Text(
                            text = stringResource(Res.string.common_error_prefix, src.lastSyncError.trim()),
                            color = DialbirdRose,
                            fontSize = 12.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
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

private val OnboardingProgressShape = RoundedCornerShape(3.dp)
private val OnboardingWelcomeCardShape = RoundedCornerShape(18.dp)
private val OnboardingLogoPlaqueShape = RoundedCornerShape(12.dp)
private val OnboardingChoiceTileShape = RoundedCornerShape(10.dp)

@Composable
private fun SelectableChoiceTile(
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
    val tileBg = when {
        focused -> palette.cardFocused
        selected -> palette.card
        else -> palette.card
    }
    val selectedWash = if (selected && !focused) accentColor.copy(alpha = if (palette.isDark) 0.12f else 0.08f) else Color.Transparent
    val borderColor = when {
        focused -> palette.focusRing
        selected -> accentColor
        else -> palette.cardDivider
    }
    val checkFg = if (accentColor.luminance() > 0.177f) Color(0xFF0A110E) else palette.onAccent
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
            .onKeyEvent { ev ->
                if (!ev.isConfirmKeyPress()) return@onKeyEvent false
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (ev.dialbirdRepeatCount == 0) okArmed[0] = true
                        true
                    }
                    KeyEventType.KeyUp -> {
                        // UI-P2-09: Guard key-up with !ev.dialbirdIsCanceled.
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
        verticalAlignment = Alignment.CenterVertically,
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
                    color = DialbirdTextSubtle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
