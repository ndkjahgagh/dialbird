package com.dialbird.app.ui.vod

import com.dialbird.app.ui.ProfilePinPromptDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PLEX_WATCH_HISTORY_HUB_ID
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexCollectionRoute
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformBackHandler
import com.dialbird.app.ui.QrMatrixCanvas
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

fun plexRouteTierLabelRes(tier: PlexRouteTier): StringResource = when (tier) {
    PlexRouteTier.OFFLINE -> Res.string.plex_route_offline
    PlexRouteTier.LAN_SMB -> Res.string.plex_route_lan_smb
    PlexRouteTier.LAN_HTTP -> Res.string.plex_route_lan
    PlexRouteTier.TAILSCALE -> Res.string.plex_route_tailscale
    PlexRouteTier.WAN -> Res.string.plex_route_wan
}

fun plexPlaybackModeLabelRes(mode: PlexPlaybackMode): StringResource = when (mode) {
    PlexPlaybackMode.AUTO -> Res.string.plex_mode_auto
    PlexPlaybackMode.FORCE_DIRECT_PLAY -> Res.string.plex_mode_direct_play
    PlexPlaybackMode.FORCE_DIRECT_STREAM -> Res.string.plex_mode_direct_stream
    PlexPlaybackMode.CONTROLLED_TRANSCODE -> Res.string.plex_mode_transcode
}

/** Extracts concise media capability badges (`4K`, `DV`, `HDR10`, `TrueHD`, `DTS-HD`, `PGS`, `ASS`, bitrate). */
fun plexFormatBadges(item: PlexMediaItem): List<String> {
    val badges = LinkedHashSet<String>()
    val ver = item.primaryMedia
    val part = item.primaryPart
    if (ver != null) {
        when {
            ver.height >= 2000 || ver.width >= 3800 -> badges.add("4K")
            ver.height >= 1000 || ver.width >= 1900 -> badges.add("1080p")
            ver.height >= 700 || ver.width >= 1200 -> badges.add("720p")
        }
        val streams = part?.streams.orEmpty()
        val videoStream = streams.firstOrNull { it.isVideo }
        when {
            videoStream?.isDolbyVision == true -> badges.add("DV")
            videoStream?.colorTransfer.equals("smpte2084", ignoreCase = true) ||
                videoStream?.colorSpace.equals("bt2020nc", ignoreCase = true) -> badges.add("HDR10")
        }
        val audioCodec = (streams.firstOrNull { it.isAudio && it.selected }?.codec
            ?: streams.firstOrNull { it.isAudio }?.codec
            ?: ver.audioCodec).lowercase(Locale.ROOT)
        when {
            "truehd" in audioCodec -> badges.add("TrueHD")
            "dts" in audioCodec && ("hd" in audioCodec || "ma" in audioCodec || "x" in audioCodec) -> badges.add("DTS-HD")
            "dts" in audioCodec -> badges.add("DTS")
            "eac3" in audioCodec -> badges.add("EAC3")
            "ac3" in audioCodec -> badges.add("AC3")
            "aac" in audioCodec -> badges.add("AAC")
        }
        if (streams.any { it.isSubtitle && it.isImageSubtitle }) badges.add("PGS")
        if (streams.any { it.isSubtitle && it.isAssSubtitle }) badges.add("ASS")
        if (ver.bitrateKbps >= 1_000) {
            val mbps = (ver.bitrateKbps / 1_000.0)
            val formatted = if (mbps >= 10.0) "${mbps.toInt()} Mbps" else String.format(Locale.US, "%.1f Mbps", mbps)
            badges.add(formatted)
        }
    }
    return badges.toList()
}

fun plexItemArtworkUrl(
    plex: PlexUiState,
    item: PlexMediaItem,
    maxWidth: Int = 400,
    maxHeight: Int = 600,
): String {
    val rawPath = item.thumb.ifBlank { item.parentThumb }.ifBlank { item.grandparentThumb }
    if (rawPath.isBlank() || plex.activeBaseUrl.isBlank()) return ""
    // Token is attached securely by IptvHttpClient.createArtworkHttpClient() for the configured Plex origin.
    return PlexClient.buildImageUrl(
        baseUrl = plex.activeBaseUrl,
        thumbOrArtPath = rawPath,
        token = "",
        maxWidth = maxWidth,
        maxHeight = maxHeight,
    )
}

@Composable
fun PlexPosterCard(
    item: PlexMediaItem,
    plex: PlexUiState,
    imageLoader: ImageLoader,
    modifier: Modifier = Modifier,
    retryGeneration: Int = 0,
    seriesFirst: Boolean = false,
    onClick: () -> Unit,
) {
    val path = item.thumb.ifBlank { item.parentThumb }.ifBlank { item.grandparentThumb }
    val artworkKey = remember(plex.artworkScope, plex.artworkProfileId, plex.activeHomeUserUuid, plex.serverMachineId,
        plex.sessionRevision, item.ratingKey, path) {
        com.dialbird.app.PlexOwnership.artwork(plex, item, path, "poster:400x600:280x420")
    }
    val posterUrl = remember(plex.activeBaseUrl, item.ratingKey, item.thumb, item.parentThumb, item.grandparentThumb) {
        plexItemArtworkUrl(plex, item)
    }
    val episode = if (seriesFirst) item.episodeCaption() else null
    val subtitle = episode?.subtitle ?: remember(item.type, item.grandparentTitle, item.year, item.parentIndex, item.index) {
        when {
            item.type.equals("episode", ignoreCase = true) -> {
                val epTag = if (item.parentIndex != null && item.index != null) {
                    "S${item.parentIndex}E${item.index}"
                } else ""
                listOfNotNull(item.grandparentTitle.takeIf { it.isNotBlank() }, epTag.takeIf { it.isNotBlank() })
                    .joinToString(" · ")
            }
            else -> item.year?.toString().orEmpty()
        }
    }
    val progress = remember(item.viewOffsetMs, item.durationMs, item.viewCount) {
        when {
            item.durationMs > 0L && item.viewOffsetMs > 0L ->
                (item.viewOffsetMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
            item.isWatched -> 1f
            else -> 0f
        }
    }
    val ratingText = remember(item.audienceRating, item.rating) {
        val r = item.audienceRating ?: item.rating
        r?.let { String.format(Locale.US, "%.1f", it) }.orEmpty()
    }
    VodPosterCardBase(
        title = episode?.title ?: item.title,
        subtitle = if (item.type.equals("collection", true)) stringResource(Res.string.plex_collections) else subtitle,
        rating = ratingText,
        posterUrl = posterUrl,
        imageLoader = imageLoader,
        progressFraction = progress,
        retryGeneration = retryGeneration,
        cacheKey = artworkKey,
        modifier = modifier,
        onClick = onClick,
    )
}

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
    var manualUrl by rememberSaveable { mutableStateOf(plex.activeBaseUrl) }
    var manualToken by remember { mutableStateOf("") }
    var manualName by rememberSaveable { mutableStateOf(plex.serverName) }
    var manualMachineId by rememberSaveable { mutableStateOf(plex.serverMachineId) }
    val qrMatrix = remember(plex.pinLinkUrl, plex.pinCode) {
        if (plex.pinCode.isNotBlank()) qrMatrixProvider(plex.pinLinkUrl) else null
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(DialbirdShapeCard)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(Res.string.plex_sign_in_title),
            color = DialbirdWhite,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(Res.string.plex_sign_in_subtitle, plex.pinLinkUrl),
            color = DialbirdTextMuted,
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

        if (plex.pinCode.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF0A110E))
                    .border(1.dp, DialbirdGold.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (qrMatrix != null) {
                    QrMatrixCanvas(
                        matrix = qrMatrix,
                        contentDescription = plex.pinLinkUrl,
                        modifier = Modifier
                            .size(132.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = plex.pinCode,
                        color = DialbirdGold,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 34.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 6.sp,
                    )
                    Text(
                        text = stringResource(Res.string.plex_pin_waiting, plex.pinLinkUrl),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                    if (plex.pinExpiresAtText.isNotBlank()) {
                        Text(
                            text = stringResource(Res.string.plex_pin_expires, plex.pinExpiresAtText),
                            color = DialbirdTextSubtle,
                            fontSize = 11.sp,
                        )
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
                focusRequester = primaryFocusRequester,
                onClick = onStartPinAuth,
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
                    .background(Color(0xFF0A110E))
                    .border(1.dp, DialbirdBorderSubtle, RoundedCornerShape(10.dp))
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
                    onClick = {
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
    androidx.compose.runtime.key(user.uuid) {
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
                            if (profiles.requiresChoice && index == 0) modifier.focusRequester(entryFocus) else Modifier,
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
                    modifier = modifier,
                    focusRequester = entryFocus,
                    onClick = onRefresh,
                )
            }
            if (busy) CircularProgressIndicator(color = DialbirdGold, modifier = Modifier.size(24.dp))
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
    onOpenDownloadsTab: (() -> Unit)? = null,
) {
    val plex = state.plex
    val scope = rememberCoroutineScope()
    val profilePopup = remember(state.activeProfile.id, plex.serverMachineId, plex.isConfigured) { PlexProfilePopup() }
    var searchDraft by rememberSaveable(state.activeProfile.id, plex.activeHomeUserUuid, plex.searchQuery) { mutableStateOf(plex.searchQuery) }
    var showLocalDownloads by rememberSaveable(state.activeProfile.id, plex.activeHomeUserUuid) { mutableStateOf(false) }

    LaunchedEffect(plex.isConfigured, plex.activeHomeUserUuid, plex.homeSessionLocked, plex.homeUsersHydrated) {
        if (plex.isConfigured && (!plex.homeUsersHydrated || plex.homeUsers.isEmpty())) {
            viewModel.loadPlexHomeUsers()
        }
    }

    if (!plex.isConfigured) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PlexQuickSignInCard(
                plex = plex,
                qrMatrixProvider = { url -> viewModel.generateQrMatrix(url, 220) },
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
    ) {
        state.vodDownloads.filter { dl ->
            dl.sourceId == "plex" && OfflineDownloadPolicy.canAccess(dl, state)
        }
    }

    val route = plex.selectedSectionKey
    val watchingHome = route == null && state.isHostForeground && !state.singlePlayer.isSinglePlayerOpen &&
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
            route != null -> activeSectionFocus
            else -> entryFocusRequester
        }
        focusParent = false
        withFrameNanos { }
        runCatching { target.requestFocus() }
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
                Modifier.focusProperties { up = upFocusRequester }
            } else {
                Modifier
            }
            if (!profiles.requiresChoice) {
                Text(
                    text = collection?.takeIf { it.route == route && plex.searchQuery.isBlank() && !showLocalDownloads }
                        ?.title?.takeIf { it.isNotBlank() } ?: plex.serverName.ifBlank { stringResource(Res.string.plex_label) },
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

        // Section Switcher Pills (Home, Library Sections, Downloads)
        LazyRow(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "plex_sec_home") {
                DialbirdActionPill(
                    label = stringResource(Res.string.plex_tab_home),
                    selected = !showLocalDownloads && plex.selectedSectionKey == null && plex.searchQuery.isBlank(),
                    accentTint = DialbirdGold,
                    focusRequester = entryFocusRequester,
                    modifier = Modifier.focusProperties {
                        start = navigationFocusRequester ?: FocusRequester.Cancel
                    },
                    onClick = { navigate(null) },
                )
            }
            items(plex.sections, key = { "plex_library_${it.key}" }) { sec ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        label = sec.title,
                        focusRequester = activeSectionFocus.takeIf { sectionKey == sec.key },
                        selected = !showLocalDownloads && route == sec.key && plex.searchQuery.isBlank(),
                        accentTint = DialbirdGold,
                        onClick = { navigate(sec.key) },
                    )
                    if (collectionIndex != null && sectionKey == sec.key && !showLocalDownloads && plex.searchQuery.isBlank()) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.plex_collections),
                            selected = inCollections,
                            selectable = true,
                            accentTint = DialbirdGold,
                            onClick = { navigate(collectionIndex) },
                        )
                    }
                }
            }
            item(key = "plex_sec_downloads") {
                DialbirdActionPill(
                    label = if (plexDownloads.isNotEmpty()) {
                        stringResource(Res.string.vod_downloads_tab_count, plexDownloads.size)
                    } else {
                        stringResource(Res.string.plex_tab_downloads)
                    },
                    selected = showLocalDownloads,
                    accentTint = DialbirdLiveGreen,
                    onClick = {
                        if (onOpenDownloadsTab != null) {
                            onOpenDownloadsTab()
                        } else {
                            showLocalDownloads = true
                        }
                    },
                )
            }
        }

        // Search Bar
        if (!showLocalDownloads) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (inCollections && plex.searchQuery.isBlank()) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_back),
                        focusRequester = backFocus,
                        onPillFocusChanged = { focused -> if (!focused) restoreCollection = null },
                        onClick = { navigate(PlexCollectionRoute.parent(route)) },
                    )
                }
                ClubhouseTextField(
                    value = searchDraft,
                    onValueChange = { searchDraft = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            stringResource(Res.string.plex_search_placeholder),
                            color = DialbirdTextMuted,
                            fontSize = 13.sp,
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.plex_search_btn),
                    selected = searchDraft.isNotBlank(),
                    accentTint = DialbirdGold,
                    onClick = { viewModel.searchPlex(searchDraft) },
                )
                if (plex.searchQuery.isNotBlank() || searchDraft.isNotBlank()) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        onClick = {
                            searchDraft = ""
                            viewModel.searchPlex("")
                        },
                    )
                }
            }
        }

        plex.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            Text(text = err, color = DialbirdRose, fontSize = 12.sp)
        }

        // Body Content
        when {
            showLocalDownloads -> {
                VodDownloadsBody(
                    downloads = plexDownloads,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    onPause = viewModel::pauseVodDownload,
                    onResume = viewModel::resumeVodDownload,
                    onPlayOffline = viewModel::playOfflineDownload,
                    onDelete = viewModel::deleteVodDownload,
                )
            }
            (plex.isLoadingHome && plex.hubs.isEmpty() && route == null) ||
                (plex.isLoadingItems && plex.searchQuery.isNotBlank()) -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DialbirdGold)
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
                    onLoadMore = {},
                    onItemClick = ::openItem,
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
                        onLoadMore = { viewModel.loadPlexSectionItems(route, offset = plex.sectionNextOffset) },
                        onItemClick = ::openItem,
                        restoreRatingKey = restoreCollection,
                        onRestored = { restoreCollection = null },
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
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(
                        plex.hubs.filter { it.items.isNotEmpty() }.distinctBy { it.shelfKey() },
                        key = { it.shelfKey() },
                    ) { hub ->
                        PlexHubRow(
                            hub = hub,
                            plex = plex,
                            imageLoader = imageLoader,
                            retryGeneration = retryGeneration,
                            focusRestore = focusRestore,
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
    onItemClick: (PlexMediaItem) -> Unit,
) {
    val hubKey = hub.shelfKey()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = when (hub.hubIdentifier) {
                PLEX_CONTINUE_WATCHING_HUB_ID -> stringResource(Res.string.vod_continue_watching)
                PLEX_WATCH_HISTORY_HUB_ID -> stringResource(Res.string.plex_watch_history)
                else -> hub.title
            },
            color = DialbirdWhite,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() },
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(hub.items.distinctBy { it.ratingKey }, key = { it.ratingKey }) { item ->
                val focusKey = "plex_hub:${hubKey.length}:$hubKey:${item.ratingKey}"
                PlexPosterCard(
                    item = item,
                    plex = plex,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    seriesFirst = hub.isViewingActivity(),
                    modifier = Modifier
                        .width(if (LocalIsTvDevice.current) 144.dp else 124.dp)
                        .focusRequester(focusRestore.rememberRequester(focusKey)),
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
private fun PlexItemsGrid(
    items: List<PlexMediaItem>,
    plex: PlexUiState,
    imageLoader: ImageLoader,
    retryGeneration: Int,
    focusRestore: TvFocusRestoreScope,
    hasMore: Boolean,
    onLoadMore: () -> Unit,
    onItemClick: (PlexMediaItem) -> Unit,
    restoreRatingKey: String? = null,
    onRestored: () -> Unit = {},
) {
    val visible = remember(items) { items.distinctBy { it.ratingKey } }
    val gridState = rememberLazyGridState()
    val loading = plex.isLoadingItems
    val route = plex.selectedSectionKey.takeIf { plex.searchQuery.isBlank() }
    val offset = plex.sectionNextOffset
    val failed = plex.errorMessage != null
    var autoPages by remember { mutableStateOf(0) }
    var requestedFrom by remember { mutableStateOf<Int?>(null) }
    var footerFocused by remember { mutableStateOf(false) }
    fun focusKey(item: PlexMediaItem) = "plex_grid:${route ?: "search"}:${item.ratingKey}"
    LaunchedEffect(restoreRatingKey, loading, visible.size, failed) {
        if (restoreRatingKey == null || loading || failed || visible.isEmpty()) return@LaunchedEffect
        // Never chase a removed/hidden title by fetching an unbounded number of pages.
        val position = visible.indexOfFirst { it.ratingKey == restoreRatingKey }.coerceAtLeast(0)
        gridState.scrollToItem(position)
        withFrameNanos { }
        runCatching { focusRestore.rememberRequester(focusKey(visible[position])).requestFocus() }
        onRestored()
    }
    LaunchedEffect(loading, offset, hasMore, visible.size, failed) {
        if (loading || route == null) return@LaunchedEffect
        if (shouldAdvancePlexGrid(visible.size, hasMore, offset, loading, failed, autoPages)) {
            autoPages++
            onLoadMore()
            return@LaunchedEffect
        }
        val previousSize = requestedFrom ?: return@LaunchedEffect
        requestedFrom = null
        if (failed || visible.isEmpty() || (visible.size <= previousSize && hasMore)) return@LaunchedEffect
        // The footer moves with a growing list. Continue at the first appended card.
        val target = previousSize.coerceAtMost(visible.lastIndex)
        gridState.scrollToItem(target)
        withFrameNanos { }
        runCatching { focusRestore.rememberRequester(focusKey(visible[target])).requestFocus() }
    }
    if (visible.isEmpty() && !hasMore) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                loading -> CircularProgressIndicator(color = DialbirdGold)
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
    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(minSize = if (LocalIsTvDevice.current) 148.dp else 124.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        gridItemsIndexed(visible, key = { _, it -> "title:${it.ratingKey}" }) { _, item ->
            PlexPosterCard(
                item = item,
                plex = plex,
                imageLoader = imageLoader,
                retryGeneration = retryGeneration,
                modifier = Modifier.focusRequester(focusRestore.rememberRequester(focusKey(item))),
                onClick = {
                    focusRestore.mark(focusKey(item))
                    onItemClick(item)
                },
            )
        }
        if (hasMore) {
            item(key = "plex_load_more", span = { GridItemSpan(maxLineSpan) }) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    DialbirdActionPill(
                        label = stringResource(
                            when {
                                loading -> Res.string.common_loading
                                failed -> Res.string.common_retry
                                else -> Res.string.plex_load_more
                            },
                        ),
                        selected = true,
                        accentTint = DialbirdGold,
                        // Keep the focused footer mounted while waiting for a page.
                        onPillFocusChanged = { focused ->
                            footerFocused = focused
                            if (!focused && loading) requestedFrom = null
                        },
                        onClick = {
                            if (!loading) {
                                if (footerFocused) requestedFrom = visible.size
                                onLoadMore()
                            }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlexDetailDialog(
    viewModel: DialbirdStore,
    item: PlexMediaItem,
    state: MainUiState,
    imageLoader: ImageLoader,
    retryGeneration: Int,
    onLoadChildren: (String) -> Unit,
    onPlay: (
        item: PlexMediaItem,
        nextEp: PlexMediaItem?,
        queue: List<PlexMediaItem>,
        startOver: Boolean,
        modeOverride: PlexPlaybackMode?,
        audioId: Long?,
        subId: Long?,
        automaticSubtitles: Boolean,
    ) -> Unit,
    onDownload: (PlexMediaItem, PlexDownloadMode) -> Unit,
    onToggleSmartRule: (PlexDownloadRuleEntity?, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val plex = state.plex
    val isShowOrSeason = item.type.equals("show", ignoreCase = true) ||
        item.type.equals("season", ignoreCase = true)
    val children = plex.detailChildren
    val threshold = state.watchedThresholdPercent
    val originalTarget = remember(item, children, plex.hubs, threshold) {
        val continuing = plex.hubs.firstOrNull { it.hubIdentifier == PLEX_CONTINUE_WATCHING_HUB_ID }?.items.orEmpty()
        plexDetailTarget(item, children, continuing, threshold)
    }
    val visibleChildren = remember(children) {
        children.filter { it.type.equals("season", true) || it.isPlayableEpisode() }.distinctBy { it.ratingKey }
    }
    val episodes = remember(visibleChildren) { visibleChildren.filter { it.isPlayableEpisode() } }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var refreshed by remember(originalTarget?.ratingKey, plex.sessionRevision) { mutableStateOf<PlexMediaItem?>(null) }
    val playableTarget = refreshed ?: originalTarget
    val streams = playableTarget?.primaryPart?.streams.orEmpty()
    val audioStreams = remember(streams) { streams.filter { it.isAudio } }
    val subtitleStreams = remember(streams) { streams.filter { it.isSubtitle } }

    var selectedAudioId by remember(playableTarget?.ratingKey, plex.sessionRevision) {
        mutableStateOf<Long?>(null)
    }
    var automaticSubtitles by remember(playableTarget?.ratingKey, streams) { mutableStateOf(false) }
    var selectedSubId by remember(playableTarget?.ratingKey, plex.sessionRevision) {
        mutableStateOf<Long?>(null)
    }
    var selectedMode by remember(item.ratingKey, plex.preferredPlaybackMode) {
        mutableStateOf(plex.preferredPlaybackMode)
    }
    val primaryActionFocus = remember { FocusRequester() }
    val hasPrimaryFocusTarget = playableTarget != null || (isShowOrSeason && visibleChildren.isNotEmpty())

    fun play(target: PlexMediaItem, restart: Boolean = false) {
        val selected = target.ratingKey == playableTarget?.ratingKey
        val index = episodes.indexOfFirst { it.ratingKey == target.ratingKey }
        val next = if (index >= 0) episodes.getOrNull(index + 1) else null
        onPlay(
            target, next, if (index >= 0) episodes else emptyList(), restart, selectedMode,
            if (selected) selectedAudioId else null,
            if (selected) selectedSubId else null,
            selected && automaticSubtitles && selectedSubId == null,
        )
    }

    val badges = remember(playableTarget) { playableTarget?.let(::plexFormatBadges).orEmpty() }
    val seriesKey = when {
        item.type.equals("show", ignoreCase = true) -> item.ratingKey
        item.grandparentRatingKey.isNotBlank() -> item.grandparentRatingKey
        item.parentRatingKey.isNotBlank() && item.type.equals("season", ignoreCase = true) -> item.parentRatingKey
        else -> ""
    }
    val seriesTitle = when {
        item.type.equals("show", ignoreCase = true) -> item.title
        item.grandparentTitle.isNotBlank() -> item.grandparentTitle
        item.parentTitle.isNotBlank() && item.type.equals("season", ignoreCase = true) -> item.parentTitle
        else -> item.title
    }
    val existingRule = remember(plex.smartRules, seriesKey, plex.serverMachineId) {
        if (seriesKey.isBlank()) null
        else plex.smartRules.firstOrNull {
            it.seriesRatingKey == seriesKey &&
                (plex.serverMachineId.isBlank() || it.serverMachineId == plex.serverMachineId)
        }
    }

    AdaptiveDialogScaffold(
        title = item.title,
        onDismissRequest = onDismiss,
        maxWidth = 760.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryFocusTarget },
        autoFocusCloseOnTv = !hasPrimaryFocusTarget,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "plex_detail_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    VodPosterArtwork(
                        title = item.title,
                        posterUrl = plexItemArtworkUrl(plex, item),
                        imageLoader = imageLoader,
                        retryGeneration = retryGeneration,
                        decodeWidthPx = 240,
                        decodeHeightPx = 360,
                        cacheKey = null,
                        modifier = Modifier
                            .width(120.dp)
                            .aspectRatio(2f / 3f)
                            .clip(DialbirdShapeCard),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val metaLine = listOfNotNull(
                            item.year?.toString(),
                            item.contentRating.takeIf { it.isNotBlank() },
                            (item.durationMs / 60_000L).takeIf { it > 0L }?.let { stringResource(Res.string.common_minutes_short, it.toInt()) },
                        ).joinToString(" · ")
                        if (metaLine.isNotBlank()) {
                            Text(text = metaLine, color = DialbirdTextMuted, fontSize = 13.sp)
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            plex.activeRouteTier?.let { tier ->
                                DialbirdMetadataTag(
                                    text = stringResource(plexRouteTierLabelRes(tier)),
                                    tint = if (tier == PlexRouteTier.LAN_SMB) DialbirdLiveGreen else DialbirdGold,
                                )
                            }
                            badges.forEach { badge ->
                                DialbirdMetadataTag(text = badge, tint = DialbirdAccentText)
                            }
                        }
                        if (item.summary.isNotBlank()) {
                            Text(
                                text = item.summary,
                                color = DialbirdTextMuted,
                                fontSize = 13.sp,
                                maxLines = 5,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (plex.isLoadingDetail) {
                item(key = "plex_detail_loading") {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = DialbirdGold)
                    }
                }
            }

            // Play Mode & Primary Play / Resume / Start Over Actions
            if (playableTarget != null) {
                item(key = "plex_detail_actions") {
                    val incomplete = (playableTarget.primaryMedia?.parts?.size ?: 0) > 1 &&
                        com.dialbird.app.plex.PlexPartSpan.resolve(playableTarget, playableTarget.primaryPart, null) == null
                    if (incomplete) {
                        Text(stringResource(Res.string.plex_split_incomplete), color = DialbirdTextMuted, fontSize = 13.sp)
                    }
                    val resumeMs = playableTarget.detailResumeMs(threshold).takeUnless { incomplete }
                    val episode = playableTarget.episodeCaption()
                    if (episode != null) {
                        Text(
                            text = if (isShowOrSeason && playableTarget.grandparentTitle.isNotBlank()) {
                                episode.subtitle.ifBlank { playableTarget.title }
                            } else {
                                listOf(episode.title, episode.subtitle).filter { it.isNotBlank() }.joinToString(" · ")
                            },
                            fontSize = 14.sp,
                            color = DialbirdWhite,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = if (resumeMs != null) {
                                stringResource(Res.string.recordings_resume_at, LocaleFormatters.formatDuration(resumeMs, isRtl))
                            } else stringResource(Res.string.common_play),
                            selected = true,
                            accentTint = DialbirdGold,
                            focusRequester = primaryActionFocus,
                            onClick = { play(playableTarget) },
                        )
                        if (resumeMs != null) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_start_over),
                                onClick = { play(playableTarget, restart = true) },
                            )
                        }
                        listOf(
                            PlexPlaybackMode.AUTO,
                            PlexPlaybackMode.FORCE_DIRECT_PLAY,
                            PlexPlaybackMode.FORCE_DIRECT_STREAM,
                            PlexPlaybackMode.CONTROLLED_TRANSCODE,
                        ).forEach { mode ->
                            DialbirdActionPill(
                                label = stringResource(plexPlaybackModeLabelRes(mode)),
                                selected = selectedMode == mode,
                                accentTint = DialbirdLiveGreen,
                                onClick = { selectedMode = mode },
                            )
                        }
                    }
                }
            }

            // Audio & Subtitle Track Selectors
            if (audioStreams.isNotEmpty()) {
                item(key = "plex_detail_audio") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(Res.string.plex_audio_tracks_title),
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            audioStreams.forEachIndexed { idx, st ->
                                val fallbackLabel = stringResource(Res.string.player_audio_track_fallback, idx + 1)
                                DialbirdActionPill(
                                    label = formatPlexStreamLabel(st, fallbackLabel),
                                    selected = (selectedAudioId ?: audioStreams.firstOrNull { it.selected }?.id
                                        ?: audioStreams.firstOrNull()?.id) == st.id,
                                    accentTint = DialbirdGold,
                                    onClick = { selectedAudioId = st.id },
                                )
                            }
                        }
                    }
                }
            }

            if (playableTarget != null && viewModel.plexController.canFindSubtitles(playableTarget)) {
                item(key = "plex_find_subs") {
                    PlexFindSubtitles(viewModel, playableTarget, playableTarget.primaryPart?.id, plex.sessionRevision) { media, id ->
                        refreshed = media
                        selectedSubId = id
                    }
                }
            }
            if (subtitleStreams.isNotEmpty()) {
                item(key = "plex_detail_subs") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(Res.string.plex_subtitle_tracks_title),
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_auto),
                                selected = selectedSubId == null,
                                accentTint = DialbirdGold,
                                onClick = { selectedSubId = null; automaticSubtitles = true },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.plex_subtitles_off),
                                selected = selectedSubId == PLEX_SUBTITLES_OFF,
                                accentTint = DialbirdGold,
                                onClick = { selectedSubId = PLEX_SUBTITLES_OFF },
                            )
                            subtitleStreams.forEachIndexed { idx, st ->
                                val fallbackLabel = stringResource(Res.string.player_subtitle_track_fallback, idx + 1)
                                val track = formatPlexStreamLabel(st, fallbackLabel)
                                val forced = stringResource(Res.string.plex_track_forced)
                                DialbirdActionPill(
                                    label = listOfNotNull(
                                        track,
                                        forced.takeIf { st.forced && !track.contains(it, true) },
                                        "SDH".takeIf { st.hearingImpaired && !track.contains(it, true) },
                                    ).joinToString(" · "),
                                    selected = selectedSubId == st.id,
                                    accentTint = DialbirdGold,
                                    onClick = { selectedSubId = st.id },
                                )
                            }
                        }
                    }
                }
            }

            // Offline Download Actions & Smart Rule
            val downloadTarget = playableTarget?.takeIf {
                !state.isMutationRestricted && OfflineDownloadPolicy.allowsEnqueue(it.librarySectionTitle, it.contentRating, state)
            }
            val canManageRule = !state.isMutationRestricted && seriesKey.isNotBlank() &&
                OfflineDownloadPolicy.allowsEnqueue(item.librarySectionTitle, item.contentRating, state)
            if (downloadTarget != null || canManageRule) {
                item(key = "plex_detail_dl") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (downloadTarget != null) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.plex_download_original),
                                accentTint = DialbirdLiveGreen,
                                onClick = { onDownload(downloadTarget, PlexDownloadMode.ORIGINAL) },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.plex_download_qsv_1080p),
                                onClick = { onDownload(downloadTarget, PlexDownloadMode.TRANSCODED_1080P_8M) },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.plex_download_qsv_720p),
                                onClick = { onDownload(downloadTarget, PlexDownloadMode.TRANSCODED_720P_4M) },
                            )
                        }
                        if (canManageRule && plex.serverMachineId.isNotBlank()) {
                            val activeRule = existingRule?.takeIf { it.enabled }
                            val ruleActive = activeRule != null
                            DialbirdActionPill(
                                label = if (activeRule != null) {
                                    stringResource(Res.string.plex_smart_rule_active, activeRule.keepNextUnwatchedCount)
                                } else {
                                    stringResource(Res.string.plex_smart_rule_next_n)
                                },
                                selected = ruleActive,
                                accentTint = DialbirdGold,
                                onClick = {
                                    val nextRule = if (ruleActive) null else PlexDownloadRuleEntity(
                                        profileId = state.activeProfile.id,
                                        serverMachineId = plex.serverMachineId,
                                        seriesRatingKey = seriesKey,
                                        seriesTitle = seriesTitle,
                                        keepNextUnwatchedCount = 3,
                                        autoDeleteWatchedAndSynced = true,
                                        wifiOnly = true,
                                        downloadMode = PlexDownloadMode.ORIGINAL.name,
                                        enabled = true,
                                        updatedAtEpochMs = System.currentTimeMillis(),
                                    )
                                    onToggleSmartRule(nextRule, !ruleActive)
                                },
                            )
                        }
                    }
                }
            }

            // Season / Episode Drill-Down
            if (isShowOrSeason && children.isNotEmpty()) {
                val seasonsOnly = visibleChildren.isNotEmpty() && visibleChildren.all { it.type.equals("season", ignoreCase = true) }
                item(key = "plex_detail_children_hdr") {
                    Text(
                        text = stringResource(
                            when {
                                visibleChildren.isEmpty() -> Res.string.vod_no_episodes_found
                                seasonsOnly -> Res.string.plex_seasons_heading
                                else -> Res.string.plex_episodes_heading
                            },
                        ),
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                itemsIndexed(visibleChildren, key = { idx, child -> "plex_child_${child.ratingKey}_$idx" }) { idx, child ->
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().let { mod ->
                            if (playableTarget == null && idx == 0) mod.focusRequester(primaryActionFocus) else mod
                        },
                        onClick = {
                            if (child.type.equals("season", ignoreCase = true)) {
                                onLoadChildren(child.ratingKey)
                            } else {
                                play(child)
                            }
                        },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val prefix = when {
                                child.type.equals("episode", ignoreCase = true) && child.index != null -> "${child.index}. "
                                else -> ""
                            }
                            Text(
                                text = "$prefix${child.title}",
                                color = DialbirdWhite,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            val durMin = (child.durationMs / 60_000L).takeIf { it > 0L }
                            if (durMin != null) {
                                Text(text = stringResource(Res.string.common_minutes_short, durMin.toInt()), color = DialbirdTextMuted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatPlexStreamLabel(stream: PlexMediaStream, fallbackTrackLabel: String): String {
    val primary = stream.extendedDisplayTitle.ifBlank { stream.displayTitle }
    if (primary.isNotBlank()) return primary
    val lang = stream.language.ifBlank { stream.languageCode.uppercase(Locale.ROOT) }.ifBlank { fallbackTrackLabel }
    val codec = stream.codec.uppercase(Locale.ROOT)
    return listOfNotNull(lang, codec.takeIf { it.isNotBlank() }).joinToString(" · ")
}
