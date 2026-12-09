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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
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
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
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
    onClick: () -> Unit,
) {
    val posterUrl = remember(plex.activeBaseUrl, item.ratingKey, item.thumb, item.parentThumb, item.grandparentThumb) {
        plexItemArtworkUrl(plex, item)
    }
    val subtitle = remember(item.type, item.grandparentTitle, item.year, item.parentIndex, item.index) {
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
        title = item.title,
        subtitle = subtitle,
        rating = ratingText,
        posterUrl = posterUrl,
        imageLoader = imageLoader,
        progressFraction = progress,
        retryGeneration = retryGeneration,
        cacheKey = "plex:${plex.serverMachineId}:${item.ratingKey}:${item.thumb.hashCode()}",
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
            onDismiss = onDismiss,
        )
    }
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
    var pendingPinUser by remember { mutableStateOf<PlexHomeUser?>(null) }
    var searchDraft by rememberSaveable(plex.searchQuery) { mutableStateOf(plex.searchQuery) }
    var showLocalDownloads by rememberSaveable { mutableStateOf(false) }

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

    Column(
        modifier = Modifier.fillMaxSize().focusGroup(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Connected Header: Server + Route Badge + Play Mode Pill
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = plex.serverName.ifBlank { stringResource(Res.string.plex_label) },
                color = DialbirdWhite,
                fontSize = if (isPhoneCompact) 16.sp else 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.CenterVertically).padding(end = 4.dp),
            )
            val row1UpModifier = if (upFocusRequester != null) {
                Modifier.focusProperties { up = upFocusRequester }
            } else {
                Modifier
            }
            DialbirdActionPill(
                label = routeBadgeText,
                selected = routeTier == PlexRouteTier.LAN_SMB || routeTier == PlexRouteTier.LAN_HTTP,
                enabled = !plex.homeSessionLocked,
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
                enabled = !plex.homeSessionLocked,
                accentTint = DialbirdGold,
                modifier = row1UpModifier,
                onClick = {
                    val idx = playModeOrder.indexOf(plex.preferredPlaybackMode)
                    val next = playModeOrder[(idx + 1) % playModeOrder.size]
                    viewModel.setPlexPreferredPlaybackMode(next)
                },
            )
        }

        // Plex Home Profile Switcher Bar. Restricted, Kids and Plex-Home-bound profiles only see the
        // users they may switch to (their own bound user), plus the active user for context.
        val switchableHomeUsers = remember(plex.homeUsers, plex.activeHomeUserUuid, state.activeProfile, state.parent, state.kidsSettingsUnlocked) {
            plex.homeUsers.filter { user ->
                state.allowsPlexHomeSwitchTo(user.uuid) ||
                    (plex.activeHomeUserUuid.isNotBlank() && user.uuid == plex.activeHomeUserUuid)
            }
        }
        if (switchableHomeUsers.size > 1 || (plex.homeSessionLocked && switchableHomeUsers.isNotEmpty())) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                item(key = "plex_home_lbl") {
                    Text(
                        text = stringResource(Res.string.plex_home_users_label),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(end = 2.dp),
                    )
                }
                itemsIndexed(switchableHomeUsers, key = { _, user -> user.uuid }) { index, user ->
                    val isActive = user.uuid == plex.activeHomeUserUuid ||
                        (plex.activeHomeUserUuid.isBlank() && user.admin)
                    val label = if (user.protected) "${user.title} 🔒" else user.title
                    DialbirdActionPill(
                        label = label,
                        selected = isActive,
                        focusRequester = entryFocusRequester.takeIf { plex.homeSessionLocked && index == 0 },
                        accentTint = DialbirdLiveGreen,
                        onClick = {
                            if (state.allowsPlexHomeSwitchTo(user.uuid)) {
                                if (user.protected) {
                                    pendingPinUser = user
                                } else {
                                    scope.launch { viewModel.switchPlexHomeUser(user.uuid, null) }
                                }
                            }
                        },
                    )
                }
            }
        }

        if (plex.homeSessionLocked) {
            if (plex.homeUsers.isEmpty()) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_switch_user_btn),
                    focusRequester = entryFocusRequester,
                    onClick = viewModel::loadPlexHomeUsers,
                )
            }
            return@Column
        }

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
                    onClick = {
                        showLocalDownloads = false
                        searchDraft = ""
                        viewModel.searchPlex("")
                        viewModel.selectPlexSection(null)
                    },
                )
            }
            items(plex.sections, key = { "plex_sec_${it.key}" }) { sec ->
                DialbirdActionPill(
                    label = sec.title,
                    selected = !showLocalDownloads && plex.selectedSectionKey == sec.key && plex.searchQuery.isBlank(),
                    accentTint = DialbirdGold,
                    onClick = {
                        showLocalDownloads = false
                        searchDraft = ""
                        viewModel.searchPlex("")
                        viewModel.selectPlexSection(sec.key)
                    },
                )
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
            plex.isLoadingHome || plex.isLoadingItems -> {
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
                    onItemClick = { item ->
                        focusRestore.mark("plex:${item.ratingKey}")
                        viewModel.openPlexItemDetail(item)
                    },
                )
            }
            plex.selectedSectionKey != null -> {
                PlexItemsGrid(
                    items = plex.sectionItems,
                    plex = plex,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    focusRestore = focusRestore,
                    hasMore = plex.sectionHasMore,
                    onLoadMore = {
                        plex.selectedSectionKey?.let { key ->
                            viewModel.loadPlexSectionItems(key, offset = plex.sectionNextOffset)
                        }
                    },
                    onItemClick = { item ->
                        focusRestore.mark("plex:${item.ratingKey}")
                        viewModel.openPlexItemDetail(item)
                    },
                )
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
                    items(plex.hubs.filter { it.items.isNotEmpty() }.distinctBy { it.hubIdentifier to it.title }, key = { "${it.hubIdentifier}:${it.title}" }) { hub ->
                        if (hub.items.isNotEmpty()) {
                            val hubKey = hub.hubIdentifier.ifBlank { hub.title }
                            PlexHubRow(
                                hub = hub,
                                plex = plex,
                                imageLoader = imageLoader,
                                retryGeneration = retryGeneration,
                                focusRestore = focusRestore,
                                onItemClick = { item ->
                                    focusRestore.mark("plex:$hubKey:${item.ratingKey}")
                                    viewModel.openPlexItemDetail(item)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = pendingPinUser != null,
        restoreTarget = entryFocusRequester,
        enabled = state.isTvDevice,
    )

    pendingPinUser?.let { targetUser ->
        PlexHomePinDialog(
            user = targetUser,
            onSubmitPin = { pin -> viewModel.switchPlexHomeUser(targetUser.uuid, pin) },
            onDismiss = { pendingPinUser = null },
        )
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
    val hubKey = hub.hubIdentifier.ifBlank { hub.title }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = hub.title,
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
                PlexPosterCard(
                    item = item,
                    plex = plex,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    modifier = Modifier
                        .width(if (LocalIsTvDevice.current) 144.dp else 124.dp)
                        .focusRequester(focusRestore.rememberRequester("plex:$hubKey:${item.ratingKey}")),
                    onClick = { onItemClick(item) },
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
) {
    if (items.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(text = stringResource(Res.string.plex_empty_hubs), color = DialbirdTextMuted)
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = if (LocalIsTvDevice.current) 148.dp else 124.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        gridItemsIndexed(items.distinctBy { it.ratingKey }, key = { _, it -> it.ratingKey }) { _, item ->
            PlexPosterCard(
                item = item,
                plex = plex,
                imageLoader = imageLoader,
                retryGeneration = retryGeneration,
                modifier = Modifier.focusRequester(focusRestore.rememberRequester("plex:${item.ratingKey}")),
                onClick = { onItemClick(item) },
            )
        }
        if (hasMore) {
            item(key = "plex_load_more", span = { GridItemSpan(maxLineSpan) }) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.plex_load_more),
                        selected = true,
                        accentTint = DialbirdGold,
                        onClick = onLoadMore,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlexDetailDialog(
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
    ) -> Unit,
    onDownload: (PlexMediaItem, PlexDownloadMode) -> Unit,
    onToggleSmartRule: (PlexDownloadRuleEntity?, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val plex = state.plex
    val isShowOrSeason = item.type.equals("show", ignoreCase = true) ||
        item.type.equals("season", ignoreCase = true)
    val children = plex.detailChildren
    val playableTarget = remember(item, children, isShowOrSeason) {
        if (!isShowOrSeason) item else children.firstOrNull { it.type.equals("episode", ignoreCase = true) }
    }
    val streams = playableTarget?.primaryPart?.streams.orEmpty()
    val audioStreams = remember(streams) { streams.filter { it.isAudio } }
    val subtitleStreams = remember(streams) { streams.filter { it.isSubtitle } }

    var selectedAudioId by remember(playableTarget?.ratingKey, streams) {
        mutableStateOf(audioStreams.firstOrNull { it.selected }?.id ?: audioStreams.firstOrNull()?.id)
    }
    var selectedSubId by remember(playableTarget?.ratingKey, streams) {
        mutableStateOf(subtitleStreams.firstOrNull { it.selected }?.id)
    }
    var selectedMode by remember(item.ratingKey, plex.preferredPlaybackMode) {
        mutableStateOf(plex.preferredPlaybackMode)
    }
    val primaryActionFocus = remember { FocusRequester() }
    val hasPrimaryFocusTarget = playableTarget != null || (isShowOrSeason && children.isNotEmpty())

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
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val hasResume = playableTarget.viewOffsetMs > 0L
                        DialbirdActionPill(
                            label = stringResource(if (hasResume) Res.string.common_resume else Res.string.common_play),
                            selected = true,
                            accentTint = DialbirdGold,
                            focusRequester = primaryActionFocus,
                            onClick = {
                                val idx = children.indexOfFirst { it.ratingKey == playableTarget.ratingKey }
                                val nextEp = if (idx >= 0) children.getOrNull(idx + 1) else null
                                onPlay(playableTarget, nextEp, children, false, selectedMode, selectedAudioId, selectedSubId)
                            },
                        )
                        if (hasResume) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_start_over),
                                onClick = {
                                    val idx = children.indexOfFirst { it.ratingKey == playableTarget.ratingKey }
                                    val nextEp = if (idx >= 0) children.getOrNull(idx + 1) else null
                                    onPlay(playableTarget, nextEp, children, true, selectedMode, selectedAudioId, selectedSubId)
                                },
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
                                    selected = selectedAudioId == st.id,
                                    accentTint = DialbirdGold,
                                    onClick = { selectedAudioId = st.id },
                                )
                            }
                        }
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
                                label = stringResource(Res.string.plex_subtitles_off),
                                selected = selectedSubId == null,
                                accentTint = DialbirdGold,
                                onClick = { selectedSubId = null },
                            )
                            subtitleStreams.forEachIndexed { idx, st ->
                                val fallbackLabel = stringResource(Res.string.player_subtitle_track_fallback, idx + 1)
                                DialbirdActionPill(
                                    label = formatPlexStreamLabel(st, fallbackLabel),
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
                val seasonsOnly = children.all { it.type.equals("season", ignoreCase = true) }
                item(key = "plex_detail_children_hdr") {
                    Text(
                        text = stringResource(if (seasonsOnly) Res.string.plex_seasons_heading else Res.string.plex_episodes_heading),
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                itemsIndexed(children, key = { idx, child -> "plex_child_${child.ratingKey}_$idx" }) { idx, child ->
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().let { mod ->
                            if (playableTarget == null && idx == 0) mod.focusRequester(primaryActionFocus) else mod
                        },
                        onClick = {
                            if (child.type.equals("season", ignoreCase = true)) {
                                onLoadChildren(child.ratingKey)
                            } else {
                                val nextEp = children.getOrNull(idx + 1)
                                val isSelectedTarget = child.ratingKey == playableTarget?.ratingKey
                                onPlay(
                                    child,
                                    nextEp,
                                    children,
                                    false,
                                    selectedMode,
                                    if (isSelectedTarget) selectedAudioId else null,
                                    if (isSelectedTarget) selectedSubId else null,
                                )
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
