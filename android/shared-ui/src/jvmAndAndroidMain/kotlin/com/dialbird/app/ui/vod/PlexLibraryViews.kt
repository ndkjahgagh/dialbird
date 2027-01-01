package com.dialbird.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PLEX_WATCH_HISTORY_HUB_ID
import com.dialbird.app.plex.PlexCollectionRoute
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.ProfilePinPromptDialog
import com.dialbird.app.ui.QrMatrixCanvas
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlexQuickSignInCard(
    plex: PlexUiState,
    qrMatrixProvider: (String) -> QrMatrix?,
    onStartPinAuth: () -> Unit,
    onCancelPinAuth: () -> Unit,
    onConfigureManualServer: (url: String, token: String, name: String, machineId: String) -> Unit,
    showManualSetupOption: Boolean = true,
    primaryFocusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    var showManual by rememberSaveable { mutableStateOf(false) }
    // Saving this form stores the address, and a relay address must never be stored.
    var manualUrl by rememberSaveable {
        mutableStateOf(if (plex.activeRouteTier == PlexRouteTier.RELAY) "" else plex.activeBaseUrl)
    }
    var manualToken by remember { mutableStateOf("") }
    var manualName by rememberSaveable { mutableStateOf(plex.serverName) }
    var manualMachineId by rememberSaveable { mutableStateOf(plex.serverMachineId) }
    val hasPin = plex.pinCode.isNotBlank()
    val latestQrProvider by rememberUpdatedState(qrMatrixProvider)
    var qrMatrix by remember(hasPin, plex.pinLinkUrl) { mutableStateOf<QrMatrix?>(null) }
    LaunchedEffect(hasPin, plex.pinLinkUrl) {
        val url = plex.pinLinkUrl
        qrMatrix = if (hasPin && url.isNotBlank()) {
            withContext(Dispatchers.Default) { latestQrProvider(url) }
        } else {
            null
        }
    }
    val isTv = LocalIsTvDevice.current
    val getPinFallbackFocus = remember { FocusRequester() }
    val getPinFocus = primaryFocusRequester ?: getPinFallbackFocus
    val manualConnectFocus = remember { FocusRequester() }
    var restoreFocusAfterBusy by remember { mutableStateOf<FocusRequester?>(null) }
    var wasBusy by remember { mutableStateOf(plex.isBusy) }
    LaunchedEffect(plex.isBusy, isTv) {
        if (wasBusy && !plex.isBusy && restoreFocusAfterBusy != null) {
            val target = restoreFocusAfterBusy
            restoreFocusAfterBusy = null
            if (isTv) {
                withFrameNanos { }
                if (target?.requestFocusSafely() != true) {
                    getPinFocus.requestFocusSafely()
                }
            }
        }
        wasBusy = plex.isBusy
    }
    val palette = LocalDialbirdColors.current
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(DialbirdShapeCard)
            .background(DialbirdCardSurface)
            .border(CinemaTokens.BorderWidthHairline, DialbirdBorderSubtle, DialbirdShapeCard)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(
                if (hasPin && qrMatrix != null) Res.string.plex_sign_in_title
                else Res.string.plex_sign_in_pin_only_title,
            ),
            color = palette.textPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = if (hasPin) {
                stringResource(Res.string.plex_sign_in_subtitle, plex.pinLinkUrl)
            } else {
                stringResource(Res.string.plex_connect_code_prompt)
            },
            color = palette.textMuted,
            fontSize = 13.sp,
        )

        if (plex.isConfigured) {
            DialbirdMetadataTag(
                text = stringResource(
                    Res.string.settings_plex_status_connected,
                    plex.serverName.ifBlank { stringResource(Res.string.plex_label) },
                    plex.username.ifBlank { plex.activeHomeUserTitle.ifBlank { stringResource(Res.string.plex_label) } },
                ),
                tint = DialbirdLiveGreen,
            )
        }

        if (hasPin) {
            val qrPlate: @Composable () -> Unit = {
                Box(
                    modifier = Modifier
                        .size(144.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.White)
                        .border(CinemaTokens.BorderWidthHairline, palette.borderSubtle.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                        .padding(6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    qrMatrix?.let { matrix ->
                        QrMatrixCanvas(
                            matrix = matrix,
                            contentDescription = plex.pinLinkUrl,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
            val pinDetails: @Composable (Modifier, Boolean) -> Unit = { colMod, compactSpacing ->
                Column(
                    modifier = colMod,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = plex.pinCode,
                        color = palette.accentText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = if (compactSpacing) 4.sp else 6.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                    Text(
                        text = stringResource(Res.string.plex_pin_waiting, plex.pinLinkUrl),
                        color = palette.textMuted,
                        fontSize = 12.sp,
                    )
                    if (plex.pinExpiresAtText.isNotBlank()) {
                        Text(
                            text = stringResource(Res.string.plex_pin_expires, plex.pinExpiresAtText),
                            color = palette.textSubtle,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.cardFocused)
                    .border(CinemaTokens.BorderWidthSemantic, palette.accent.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                    .padding(16.dp),
            ) {
                val stackVertically = qrMatrix != null && maxWidth < (144.dp + 16.dp + 196.dp * fontScale)
                if (stackVertically) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        qrPlate()
                        pinDetails(Modifier.fillMaxWidth(), true)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (qrMatrix != null) {
                            qrPlate()
                        }
                        pinDetails(Modifier.weight(1f), false)
                    }
                }
            }
        }

        plex.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            Text(text = err, color = DialbirdRose, fontSize = 12.sp)
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.plex_get_pin_btn),
                selected = plex.pinCode.isBlank(),
                accentTint = DialbirdGold,
                enabled = !plex.isBusy,
                modifier = Modifier.observeLibraryEntry(primaryFocusRequester, enabled = !plex.isBusy),
                focusRequester = getPinFocus,
                onClick = {
                    restoreFocusAfterBusy = getPinFocus
                    onStartPinAuth()
                },
            )
            if (plex.isSigningIn || plex.pinCode.isNotBlank()) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_cancel),
                    accentTint = DialbirdRose,
                    onClick = onCancelPinAuth,
                )
            }
            if (showManualSetupOption) {
                DialbirdActionPill(
                    label = stringResource(Res.string.plex_manual_setup_toggle),
                    selected = showManual,
                    onClick = { showManual = !showManual },
                )
            }
        }

        if (showManualSetupOption && showManual) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.cardFocused)
                    .border(CinemaTokens.BorderWidthHairline, palette.borderSubtle, RoundedCornerShape(10.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ClubhouseTextField(
                    value = manualUrl,
                    onValueChange = { manualUrl = it },
                    label = { Text(stringResource(Res.string.plex_server_url_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = manualToken,
                    onValueChange = { manualToken = it },
                    label = { Text(stringResource(Res.string.plex_token_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = manualName,
                    onValueChange = { manualName = it },
                    label = { Text(stringResource(Res.string.plex_server_name_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = manualMachineId,
                    onValueChange = { manualMachineId = it },
                    label = { Text(stringResource(Res.string.plex_machine_id_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.plex_connect_manual_btn),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    enabled = manualUrl.isNotBlank() && manualToken.isNotBlank() && !plex.isBusy,
                    focusRequester = manualConnectFocus,
                    onClick = {
                        restoreFocusAfterBusy = manualConnectFocus
                        onConfigureManualServer(
                            manualUrl.trim(),
                            manualToken.trim(),
                            manualName.trim(),
                            manualMachineId.trim(),
                        )
                    },
                )
            }
        }
    }
}

@Composable
fun PlexHomePinDialog(
    user: PlexHomeUser,
    onSubmitPin: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    key(user.uuid) {
        ProfilePinPromptDialog(
            title = stringResource(Res.string.plex_home_pin_title),
            subtitle = stringResource(Res.string.plex_home_pin_body, user.title),
            onSubmitPin = onSubmitPin,
            onSuccess = onDismiss,
            maxDigits = 4,
            autoSubmitOnComplete = true,
            onDismiss = onDismiss,
        )
    }
}

private data class PlexCollectionAnchor(val route: String, val ratingKey: String, val title: String)

internal data class PlexLibraryProfiles(
    val choices: List<PlexHomeUser>,
    val active: PlexHomeUser?,
    val requiresChoice: Boolean,
) {
    val canChange: Boolean get() = active != null && choices.size > 1
}

internal fun plexLibraryProfiles(state: MainUiState): PlexLibraryProfiles {
    val plex = state.plex
    if (state.isProfileSelectionRequired) return PlexLibraryProfiles(emptyList(), null, true)
    // Resolve the label against the permitted roster too. An old active title or an admin flag
    // must never identify a different viewer while a local profile switch is being applied.
    val choices = plex.homeUsers.filter { state.allowsPlexHomeSwitchTo(it.uuid) }
        .distinctBy { it.uuid.trim().lowercase(Locale.ROOT) }
    val active = choices.firstOrNull { it.uuid.trim().equals(plex.activeHomeUserUuid.trim(), true) }
        ?.takeUnless { plex.homeSessionLocked }
    // Manual servers can have no Home roster at all. The controller still owns their session gate.
    val requiresChoice = plex.homeSessionLocked || (active == null && plex.homeUsers.isNotEmpty())
    return PlexLibraryProfiles(choices, active, requiresChoice)
}

internal class PlexProfilePopup {
    var expanded by mutableStateOf(false)
    var pinUserId by mutableStateOf<String?>(null)
    val open: Boolean get() = expanded || pinUserId != null
}

@Composable
internal fun PlexLibraryProfileAction(
    profiles: PlexLibraryProfiles,
    popup: PlexProfilePopup,
    state: MainUiState,
    entryFocus: FocusRequester,
    onRefresh: () -> Unit,
    onSwitch: suspend (String, String?) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val buttonFocus = remember { FocusRequester() }
    val choiceFocus = remember { FocusRequester() }
    var lastChoice by remember(popup) { mutableStateOf<String?>(null) }
    var switching by remember(popup) { mutableStateOf(false) }
    val pinUser = profiles.choices.firstOrNull { it.uuid == popup.pinUserId && it.protected }
    val dialogOpen = profiles.canChange && popup.expanded
    val busy = switching || state.plex.isBusy
    val focusId = profiles.choices.firstOrNull { it.uuid == lastChoice }?.uuid
        ?: profiles.active?.uuid ?: profiles.choices.firstOrNull()?.uuid
    LaunchedEffect(profiles.canChange, pinUser, popup) {
        if (!profiles.canChange) popup.expanded = false
        if (pinUser == null) popup.pinUserId = null
    }
    fun choose(user: PlexHomeUser) {
        if (busy || !state.allowsPlexHomeSwitchTo(user.uuid)) return
        lastChoice = user.uuid
        when {
            user == profiles.active -> popup.expanded = false
            user.protected -> popup.pinUserId = user.uuid
            else -> {
                switching = true
                scope.launch {
                    try {
                        if (onSwitch(user.uuid, null)) popup.expanded = false
                    } finally {
                        switching = false
                    }
                }
            }
        }
    }
    @Composable
    fun ProfileChoices() {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).focusGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            profiles.choices.forEachIndexed { index, user ->
                key(user.uuid) {
                    DialbirdActionPill(
                        label = if (user.protected) stringResource(Res.string.plex_profile_pin_required, user.title) else user.title,
                        selected = user == profiles.active,
                        selectable = true,
                        accentTint = DialbirdLiveGreen,
                        modifier = Modifier.fillMaxWidth().then(
                            if (profiles.requiresChoice && index == 0) {
                                modifier.observeLibraryEntry(entryFocus).focusRequester(entryFocus)
                            } else Modifier,
                        ),
                        focusRequester = choiceFocus.takeIf { user.uuid == focusId },
                        onClick = { choose(user) },
                    )
                }
            }
            if (profiles.choices.isEmpty()) {
                if (state.plex.homeUsers.isNotEmpty()) {
                    Text(stringResource(Res.string.parental_access_required), color = DialbirdTextMuted)
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_refresh),
                    modifier = modifier.observeLibraryEntry(entryFocus, enabled = profiles.requiresChoice),
                    focusRequester = entryFocus.takeIf { profiles.requiresChoice },
                    onClick = onRefresh,
                )
            }
            if (busy) CircularProgressIndicator(color = DialbirdAccentText, modifier = Modifier.size(24.dp))
        }
    }
    if (profiles.requiresChoice) {
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(Res.string.plex_choose_profile),
                color = DialbirdWhite,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                modifier = Modifier.semantics { heading() },
            )
            ProfileChoices()
        }
    } else if (profiles.canChange) {
        val active = requireNotNull(profiles.active)
        DialbirdActionPill(
            label = stringResource(Res.string.plex_current_profile, active.title),
            modifier = modifier.widthIn(max = 260.dp),
            maxLines = 1,
            focusRequester = buttonFocus,
            onClick = {
                lastChoice = active.uuid
                popup.expanded = true
            },
        )
        if (dialogOpen && pinUser == null) {
            AdaptiveDialogScaffold(
                title = stringResource(Res.string.plex_choose_profile),
                onDismissRequest = { popup.expanded = false },
                dismissEnabled = !switching,
                initialFocusRequester = choiceFocus,
                maxWidth = 460.dp,
            ) { ProfileChoices() }
        }
    }
    // Keep the PIN job mounted until the controller has finished validating the new session
    // and resolving its route. On cancellation, return to the same choice in the picker.
    pinUser?.let { target ->
        PlexHomePinDialog(
            user = target,
            onSubmitPin = { pin ->
                onSwitch(target.uuid, pin).also { success -> if (success) popup.expanded = false }
            },
            onDismiss = { popup.pinUserId = null },
        )
    }
    RestoreFocusOnOverlayDismiss(
        overlayOpen = profiles.requiresChoice || dialogOpen || pinUser != null,
        restoreTarget = if (profiles.canChange) buttonFocus else entryFocus,
        fallbackTarget = entryFocus,
        enabled = state.isTvDevice,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = pinUser != null,
        restoreTarget = choiceFocus,
        fallbackTarget = entryFocus,
        enabled = state.isTvDevice && profiles.requiresChoice,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlexLibraryBody(
    state: MainUiState,
    viewModel: DialbirdStore,
    imageLoader: ImageLoader,
    retryGeneration: Int,
    isPhoneCompact: Boolean,
    focusRestore: TvFocusRestoreScope,
    entryFocusRequester: FocusRequester,
    upFocusRequester: FocusRequester?,
    navigationFocusRequester: FocusRequester?,
    upFocusResolver: (() -> FocusRequester?)? = null,
    onOpenDownloadsTab: (() -> Unit)? = null,
) {
    val plex = state.plex
    val scope = rememberCoroutineScope()
    val profilePopup = remember(state.activeProfile.id, plex.serverMachineId, plex.isConfigured) { PlexProfilePopup() }
    var searchDraft by rememberSaveable(state.activeProfile.id, plex.activeHomeUserUuid, plex.searchQuery) { mutableStateOf(plex.searchQuery) }
    var showLocalDownloads by rememberSaveable(state.activeProfile.id, plex.activeHomeUserUuid, state.onDemandSearchRevision) { mutableStateOf(false) }

    LaunchedEffect(plex.isConfigured, plex.activeHomeUserUuid, plex.homeSessionLocked, plex.homeUsersHydrated) {
        if (plex.isConfigured && (!plex.homeUsersHydrated || plex.homeUsers.isEmpty())) {
            viewModel.loadPlexHomeUsers()
        }
    }

    if (!plex.isConfigured) {
        val qrProvider = remember(viewModel) { { url: String -> viewModel.generateQrMatrix(url, 220) } }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PlexQuickSignInCard(
                modifier = Modifier.widthIn(max = 600.dp),
                plex = plex,
                qrMatrixProvider = qrProvider,
                onStartPinAuth = viewModel::startPlexPinAuth,
                onCancelPinAuth = viewModel::cancelPlexAuth,
                onConfigureManualServer = { url, token, name, machineId ->
                    scope.launch { viewModel.configurePlexServerManually(url, token, name, machineId) }
                },
                primaryFocusRequester = entryFocusRequester,
            )
        }
        return
    }

    val profiles = remember(
        plex.homeUsers, plex.activeHomeUserUuid, plex.homeSessionLocked,
        state.activeProfile, state.parent, state.kidsSettingsUnlocked,
    ) { plexLibraryProfiles(state) }
    val routeTier = plex.activeRouteTier
    val routeBadgeText = if (routeTier != null) {
        stringResource(
            Res.string.plex_route_latency_badge,
            stringResource(plexRouteTierLabelRes(routeTier)),
            plex.activeRouteLatencyMs.toInt().coerceAtLeast(0),
        )
    } else {
        stringResource(Res.string.plex_race_route_btn)
    }
    val playModeOrder = remember {
        listOf(
            PlexPlaybackMode.AUTO,
            PlexPlaybackMode.FORCE_DIRECT_PLAY,
            PlexPlaybackMode.FORCE_DIRECT_STREAM,
            PlexPlaybackMode.CONTROLLED_TRANSCODE,
        )
    }
    val plexDownloads = remember(
        state.vodDownloads,
        state.parent,
        state.activeProfile,
        plex,
        state.unifiedContinueWatching,
        state.allEnabledChannels,
        state.isProfileSelectionRequired,
    ) {
        state.vodDownloads
            .filter { dl -> dl.sourceId == "plex" && OfflineDownloadPolicy.canAccess(dl, state) }
            .distinctBy { it.downloadId }
    }
    val uniqueSections = remember(plex.sections) { plex.sections.distinctBy { it.key } }
    val sectionRowState = rememberLazyListState()

    val route = plex.selectedSectionKey
    val watchingHome = route == null && state.isHostForeground && state.isHostWindowVisible && !state.singlePlayer.isSinglePlayerOpen &&
        !profiles.requiresChoice && plex.detailItem == null &&
        !showLocalDownloads && plex.searchQuery.isBlank() && !profilePopup.open && plex.activeBaseUrl.isNotBlank()
    LaunchedEffect(watchingHome, state.activeProfile.id, plex.activeHomeUserUuid, plex.serverMachineId, plex.activeBaseUrl) {
        if (watchingHome) viewModel.observeVisiblePlexHome()
    }
    val sectionKey = PlexCollectionRoute.section(route)
    val collectionIndex = remember(sectionKey) {
        sectionKey?.let { runCatching { PlexCollectionRoute.index(it) }.getOrNull() }
    }
    val inCollections = PlexCollectionRoute.isIndex(route) || PlexCollectionRoute.isMembers(route)
    // Keep only navigation context for the current viewer. A profile switch must clear the title too.
    var collection by remember(plex.sessionRevision, state.activeProfile.id, plex.homeSessionLocked) {
        mutableStateOf<PlexCollectionAnchor?>(null)
    }
    val backFocus = remember { FocusRequester() }
    val activeSectionFocus = remember { FocusRequester() }
    val searchField = remember { FocusRequester() }
    val downloadsTab = remember { FocusRequester() }
    val downloadsBody = remember { FocusRequester() }
    var focusParent by remember(plex.sessionRevision, state.activeProfile.id) { mutableStateOf(false) }
    var restoreCollection by remember(plex.sessionRevision, state.activeProfile.id) { mutableStateOf<String?>(null) }
    fun openItem(item: PlexMediaItem) {
        if (item.type.equals("collection", true)) {
            val origin = route.takeIf { plex.searchQuery.isBlank() }
            val memberRoute = PlexCollectionRoute.members(origin, item.ratingKey) ?: return
            collection = PlexCollectionAnchor(memberRoute, item.ratingKey, item.title)
        }
        viewModel.openPlexItemDetail(item)
    }
    fun navigate(section: String?) {
        showLocalDownloads = false
        searchDraft = ""
        focusParent = state.isTvDevice && inCollections && section == PlexCollectionRoute.parent(route)
        restoreCollection = collection?.takeIf { focusParent && it.route == route && PlexCollectionRoute.isIndex(section) }?.ratingKey
        if (plex.searchQuery.isNotBlank()) viewModel.searchPlex("")
        viewModel.selectPlexSection(section)
    }
    LaunchedEffect(route) {
        if (!state.isTvDevice || profiles.requiresChoice || plex.searchQuery.isNotBlank() || showLocalDownloads) return@LaunchedEffect
        // The previous poster or Back control has left composition. Give the remote a stable target
        // immediately, including when a request fails or all of its results are filtered.
        val target = when {
            PlexCollectionRoute.isMembers(route) -> backFocus
            !focusParent -> return@LaunchedEffect
            inCollections -> backFocus
            route != null -> {
                val sectionIndex = uniqueSections.indexOfFirst { it.key == sectionKey }
                if (sectionIndex >= 0) sectionRowState.scrollToItem(sectionIndex + 1)
                activeSectionFocus
            }
            else -> {
                sectionRowState.scrollToItem(0)
                entryFocusRequester
            }
        }
        focusParent = false
        withFrameNanos { }
        if (!target.requestFocusSafely()) entryFocusRequester.requestFocusSafely()
    }
    PlatformBackHandler(
        enabled = inCollections && !showLocalDownloads && !profiles.requiresChoice &&
            plex.detailItem == null && !profilePopup.open && !state.singlePlayer.isSinglePlayerOpen,
    ) {
        if (plex.searchQuery.isNotBlank()) {
            searchDraft = ""
            viewModel.searchPlex("")
        } else {
            navigate(PlexCollectionRoute.parent(route))
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().focusGroup(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // A locked Home replaces the library actions with the permitted profile choices.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val row1UpModifier = if (upFocusRequester != null) {
                Modifier.focusProperties { up = upFocusResolver?.invoke() ?: upFocusRequester }
            } else {
                Modifier
            }
            val collectionTitle = collection?.takeIf { it.route == route && plex.searchQuery.isBlank() && !showLocalDownloads }?.title
            if (!profiles.requiresChoice && !collectionTitle.isNullOrBlank()) {
                Text(
                    text = collectionTitle,
                    color = DialbirdWhite,
                    fontSize = if (isPhoneCompact) 16.sp else 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.CenterVertically).padding(end = 4.dp),
                )
            }
            PlexLibraryProfileAction(
                profiles = profiles,
                popup = profilePopup,
                state = state,
                entryFocus = entryFocusRequester,
                onRefresh = viewModel::loadPlexHomeUsers,
                onSwitch = viewModel::switchPlexHomeUser,
                modifier = row1UpModifier,
            )
            if (profiles.requiresChoice) return@FlowRow
            DialbirdActionPill(
                label = routeBadgeText,
                selected = routeTier == PlexRouteTier.LAN_SMB || routeTier == PlexRouteTier.LAN_HTTP,
                accentTint = if (routeTier == PlexRouteTier.LAN_SMB) DialbirdLiveGreen else DialbirdGold,
                modifier = row1UpModifier,
                onClick = { viewModel.racePlexEndpoints(forceRefresh = true) },
            )
            DialbirdActionPill(
                label = stringResource(
                    Res.string.plex_play_mode_label,
                    stringResource(plexPlaybackModeLabelRes(plex.preferredPlaybackMode)),
                ),
                selected = plex.preferredPlaybackMode != PlexPlaybackMode.AUTO,
                accentTint = DialbirdGold,
                modifier = row1UpModifier,
                onClick = {
                    val idx = playModeOrder.indexOf(plex.preferredPlaybackMode)
                    val next = playModeOrder[(idx + 1) % playModeOrder.size]
                    viewModel.setPlexPreferredPlaybackMode(next)
                },
            )
        }

        if (profiles.requiresChoice) return@Column

        // Section Switcher Pills (Home, Library Sections, Downloads).
        // Attach entryFocusRequester on the LazyRow container (never a recyclable child item) so
        // scrolling horizontally never detaches bodyEntryRequester (P0-03).
        LazyRow(
            state = sectionRowState,
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .observeLibraryEntry(entryFocusRequester)
                .focusRequester(entryFocusRequester)
                .focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "plex_sec_home", contentType = "home") {
                DialbirdActionPill(
                    label = stringResource(Res.string.plex_tab_home),
                    selected = !showLocalDownloads && plex.selectedSectionKey == null && plex.searchQuery.isBlank(),
                    selectable = true,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    modifier = Modifier.focusProperties {
                        start = navigationFocusRequester ?: FocusRequester.Cancel
                        if (onOpenDownloadsTab != null && uniqueSections.isEmpty()) end = FocusRequester.Cancel
                    },
                    onClick = { navigate(null) },
                )
            }
            items(uniqueSections, key = { "plex_library_${it.key}" }, contentType = { "section" }) { sec ->
                val showCollections = collectionIndex != null && sectionKey == sec.key && !showLocalDownloads && plex.searchQuery.isBlank()
                val lastSection = onOpenDownloadsTab != null && uniqueSections.lastOrNull()?.key == sec.key
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        label = sec.title,
                        focusRequester = activeSectionFocus.takeIf { sectionKey == sec.key },
                        selected = !showLocalDownloads && route == sec.key && plex.searchQuery.isBlank(),
                        selectable = true,
                        role = Role.Tab,
                        accentTint = DialbirdGold,
                        modifier = Modifier.focusProperties { if (lastSection && !showCollections) end = FocusRequester.Cancel },
                        onClick = { navigate(sec.key) },
                    )
                    if (showCollections) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.plex_collections),
                            selected = inCollections,
                            selectable = true,
                            role = Role.Tab,
                            accentTint = DialbirdGold,
                            modifier = Modifier.focusProperties { if (lastSection) end = FocusRequester.Cancel },
                            onClick = { navigate(collectionIndex) },
                        )
                    }
                }
            }
            if (onOpenDownloadsTab == null) {
                item(key = "plex_sec_downloads", contentType = "downloads") {
                    DialbirdActionPill(
                        label = if (plexDownloads.isNotEmpty()) {
                            stringResource(Res.string.vod_downloads_tab_count, plexDownloads.size)
                        } else {
                            stringResource(Res.string.plex_tab_downloads)
                        },
                        selected = showLocalDownloads,
                        selectable = true,
                        role = Role.Tab,
                        accentTint = DialbirdGold,
                        focusRequester = downloadsTab,
                        modifier = Modifier.focusProperties {
                            end = FocusRequester.Cancel
                            if (showLocalDownloads && plexDownloads.isNotEmpty()) down = downloadsBody
                        },
                        onClick = { showLocalDownloads = true },
                    )
                }
            }
        }

        val openSearch = LocalLibrarySearch.current?.pending == true
        LaunchedEffect(openSearch) {
            if (openSearch) showLocalDownloads = false
        }
        if (!showLocalDownloads) {

            FocusLibrarySearch(searchField, entryFocusRequester)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val showBack = inCollections && plex.searchQuery.isBlank()
                LibrarySearchControls(
                    draft = searchDraft,
                    query = plex.searchQuery,
                    onDraft = { searchDraft = it },
                    onSubmit = viewModel::searchPlex,
                    fieldFocusRequester = searchField,
                    up = { entryFocusRequester },
                    down = { FocusRequester.Default },
                    fieldStart = if (showBack) FocusRequester.Default else navigationFocusRequester ?: FocusRequester.Cancel,
                    placeholder = stringResource(Res.string.plex_search_placeholder),
                    leadingAction = if (showBack) {
                        {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_back),
                                focusRequester = backFocus,
                                onPillFocusChanged = { focused ->
                                    if (!focused && PlexCollectionRoute.isIndex(route)) restoreCollection = null
                                },
                                onClick = { navigate(PlexCollectionRoute.parent(route)) },
                            )
                        }
                    } else null,
                )
            }
        }

        plex.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            Text(text = err, color = DialbirdRose, fontSize = 12.sp)
        }

        // Body Content
        when {
            showLocalDownloads -> {
                VodDownloadsBody(
                    directoryUsage = viewModel.vodDownloadController::directoryUsageBytes,
                    subtitleWarning = viewModel.vodDownloadController::missingMandatorySubtitleWarning,
                    downloads = plexDownloads,
                    imageLoader = imageLoader,
                    state = state,
                    retryGeneration = retryGeneration,
                    entryFocusRequester = downloadsBody,
                    upFocusRequester = downloadsTab,
                    onChoosePlexProfile = { showLocalDownloads = false },
                    onPause = viewModel::pauseVodDownload,
                    onResume = viewModel::resumeVodDownload,
                    onPlayOffline = viewModel::playOfflineDownload,
                    onDelete = viewModel::deleteVodDownload,
                )
            }
            (plex.isLoadingHome && plex.hubs.isEmpty() && route == null) ||
                (plex.isLoadingItems && plex.searchQuery.isNotBlank()) -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DialbirdAccentText)
                }
            }
            plex.searchQuery.isNotBlank() -> {
                PlexItemsGrid(
                    items = plex.searchResults,
                    plex = plex,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    focusRestore = focusRestore,
                    hasMore = false,
                    hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
                    onLoadMore = {},
                    onItemClick = ::openItem,
                    navigationFocusRequester = navigationFocusRequester,
                )
            }
            route != null -> {
                key(plex.sessionRevision, state.activeProfile.id, route) {
                    PlexItemsGrid(
                        items = plex.sectionItems,
                        plex = plex,
                        imageLoader = imageLoader,
                        retryGeneration = retryGeneration,
                        focusRestore = focusRestore,
                        hasMore = plex.sectionHasMore,
                        hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
                        onLoadMore = { viewModel.loadPlexSectionItems(route, offset = plex.sectionNextOffset) },
                        onItemClick = ::openItem,
                        restoreRatingKey = restoreCollection,
                        onRestored = { restoreCollection = null },
                        navigationFocusRequester = navigationFocusRequester,
                    )
                }
            }
            plex.hubs.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    DialbirdInfoCard(
                        title = plex.serverName.ifBlank { stringResource(Res.string.plex_label) },
                        body = stringResource(Res.string.plex_empty_hubs),
                    )
                }
            }
            else -> {
                val nonEmptyHubs = remember(plex.hubs) {
                    plex.hubs.filter { it.items.isNotEmpty() }.distinctBy { it.shelfKey() }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(bottom = if (state.isTvDevice) 72.dp else 24.dp),
                ) {
                    items(
                        nonEmptyHubs,
                        key = { it.shelfKey() },
                        contentType = { "plex_hub_row" },
                    ) { hub ->
                        PlexHubRow(
                            hub = hub,
                            plex = plex,
                            imageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            focusRestore = focusRestore,
                            hideUnstartedEpisodeSpoilers = state.hideUnstartedEpisodeSpoilers,
                            firstShelfUp = searchField.takeIf { hub === nonEmptyHubs.firstOrNull() },
                            onItemClick = ::openItem,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlexHubRow(
    hub: PlexHub,
    plex: PlexUiState,
    imageLoader: ImageLoader,
    retryGeneration: Int,
    focusRestore: TvFocusRestoreScope,
    hideUnstartedEpisodeSpoilers: Boolean,
    firstShelfUp: FocusRequester?,
    onItemClick: (PlexMediaItem) -> Unit,
) {
    val hubKey = hub.shelfKey()
    val palette = LocalDialbirdColors.current
    val landscape = hub.hubIdentifier == PLEX_CONTINUE_WATCHING_HUB_ID
    val tv = LocalIsTvDevice.current
    val cardWidth = when {
        landscape -> if (tv) 224.dp else 212.dp
        tv -> 144.dp
        else -> 136.dp
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = when (hub.hubIdentifier) {
                PLEX_CONTINUE_WATCHING_HUB_ID -> stringResource(Res.string.vod_continue_watching)
                PLEX_WATCH_HISTORY_HUB_ID -> stringResource(Res.string.plex_watch_history)
                else -> hub.title
            },
            color = palette.textPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() },
        )
        val uniqueHubItems = remember(hub.items) { hub.items.distinctBy { it.ratingKey } }
        LazyRow(
            modifier = Modifier.focusGroup(),
            contentPadding = PaddingValues(horizontal = if (tv) 10.dp else 4.dp, vertical = if (tv) 10.dp else 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(uniqueHubItems, key = { it.ratingKey }, contentType = { "plex_poster" }) { item ->
                val focusKey = "plex_hub:${hubKey.length}:$hubKey:${item.ratingKey}"
                PlexPosterCard(
                    item = item,
                    plex = plex,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    seriesFirst = hub.isViewingActivity(),
                    landscape = landscape,
                    isContinueWatching = landscape,
                    hideUnstartedEpisodeSpoilers = hideUnstartedEpisodeSpoilers,
                    modifier = Modifier
                        .width(cardWidth)
                        .focusRequester(focusRestore.rememberRequester(focusKey))
                        .focusProperties { if (firstShelfUp != null) up = firstShelfUp },
                    onClick = {
                        focusRestore.mark(focusKey)
                        onItemClick(item)
                    },
                )
            }
        }
    }
}

@Composable
internal fun PlexItemsGrid(
    items: List<PlexMediaItem>,
    plex: PlexUiState,
    imageLoader: ImageLoader,
    retryGeneration: Int,
    focusRestore: TvFocusRestoreScope,
    hasMore: Boolean,
    hideUnstartedEpisodeSpoilers: Boolean,
    onLoadMore: () -> Unit,
    onItemClick: (PlexMediaItem) -> Unit,
    restoreRatingKey: String? = null,
    onRestored: () -> Unit = {},
    navigationFocusRequester: FocusRequester? = null,
) {
    val visible = remember(items) { items.distinctBy { it.ratingKey } }
    val gridState = rememberLazyGridState()
    val loading = plex.isLoadingItems
    val route = plex.selectedSectionKey.takeIf { plex.searchQuery.isBlank() }
    val offset = plex.sectionNextOffset
    val failed = plex.errorMessage != null
    var autoPages by remember { mutableStateOf(0) }
    fun focusKey(item: PlexMediaItem) = "plex_grid:${route ?: "search"}:${item.ratingKey}"
    var lastRequestedOffset by remember(route, restoreRatingKey) { mutableStateOf(0) }
    LaunchedEffect(restoreRatingKey, route, loading, offset, hasMore, visible, failed) {
        if (restoreRatingKey == null || !PlexCollectionRoute.isIndex(route) || loading || failed) return@LaunchedEffect
        val position = plexCollectionRestorePosition(visible, restoreRatingKey, hasMore, offset, lastRequestedOffset)
        if (position == null) {
            lastRequestedOffset = offset
            onLoadMore()
            return@LaunchedEffect
        }
        if (position >= 0) {
            gridState.scrollToItem(position)
            val target = focusRestore.rememberRequester(focusKey(visible[position]))
            repeat(3) {
                withFrameNanos { }
                if (target.requestFocusSafely()) {
                    onRestored()
                    return@LaunchedEffect
                }
            }
        }
        // The Back pill stays mounted if the index is empty or the tile vanished.
        onRestored()
    }
    LaunchedEffect(loading, offset, hasMore, visible.size, failed, restoreRatingKey) {
        if (loading || route == null || restoreRatingKey != null) return@LaunchedEffect
        if (shouldAdvancePlexGrid(visible.size, hasMore, offset, loading, failed, autoPages)) {
            autoPages++
            onLoadMore()
        }
    }
    if (visible.isEmpty() && !hasMore) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                loading -> CircularProgressIndicator(color = DialbirdAccentText)
                failed && route != null -> DialbirdActionPill(
                    label = stringResource(Res.string.common_retry),
                    onClick = onLoadMore,
                )
                else -> Text(
                    text = stringResource(
                        if (PlexCollectionRoute.isIndex(route)) Res.string.plex_no_collections else Res.string.vod_no_items_found,
                    ),
                    color = DialbirdTextMuted,
                )
            }
        }
        return
    }
    val isTv = LocalIsTvDevice.current
    VodPosterGridScaffold(
        items = visible,
        itemKey = { "title:${it.ratingKey}" },
        itemFocusKey = ::focusKey,
        itemContentType = "plex_poster",
        isTvDevice = isTv,
        minCellWidth = if (isTv) 148.dp else 124.dp,
        hasMore = hasMore,
        isLoading = loading,
        loadMoreKey = "plex_load_more",
        onLoadMore = onLoadMore,
        focusRestore = focusRestore,
        gridState = gridState,
        loadMoreFailed = failed,
        loadMoreSelected = true,
        loadMoreContinuationEnabled = route != null,
        constrainRowEdges = isTv,
        navigationFocusRequester = navigationFocusRequester,
        contentPadding = PaddingValues(start = 8.dp, top = 8.dp, end = 8.dp, bottom = if (isTv) 72.dp else 24.dp),
        modifier = Modifier.fillMaxSize(),
    ) { _, item, itemModifier ->
        PlexPosterCard(
            item = item,
            plex = plex,
            imageLoader = imageLoader,
            retryGeneration = retryGeneration,
            hideUnstartedEpisodeSpoilers = hideUnstartedEpisodeSpoilers,
            modifier = itemModifier,
            onClick = {
                focusRestore.mark(focusKey(item))
                onItemClick(item)
            },
        )
    }
}
