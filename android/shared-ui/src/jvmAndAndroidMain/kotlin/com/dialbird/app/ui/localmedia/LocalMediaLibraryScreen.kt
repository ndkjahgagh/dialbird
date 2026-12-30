package com.dialbird.app.ui.localmedia

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.LocalMediaTrackEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.localmedia.LocalMediaEditionWithDetails
import com.dialbird.app.localmedia.LocalMediaScanProgress
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.LocalLaunchLocalMediaFilePicker
import com.dialbird.app.ui.LocalLaunchLocalMediaFolderPicker
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.vm.localmedia.LocalMediaUiState
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

private val LocalMediaInsetShape = RoundedCornerShape(CinemaTokens.RadiusControl)

private fun deriveDisplayNameFromAccessRef(rawRef: String): String {
    val clean = rawRef.trim().trimEnd('/', '\\')
    if (clean.isEmpty()) return "Local media"
    val lastSeg = clean.substringAfterLast('/').substringAfterLast('\\').substringAfterLast(':')
    return lastSeg.ifBlank { clean }
}

@Composable
fun LocalMediaLibraryScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    isPhoneCompact: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val launchFilePicker = LocalLaunchLocalMediaFilePicker.current
    val launchFolderPicker = LocalLaunchLocalMediaFolderPicker.current
    val pickerUnavailableMsg = stringResource(Res.string.local_media_picker_unavailable)
    val localMedia = state.localMedia

    LocalMediaLibraryContent(
        localMedia = localMedia,
        canPickFolder = localMedia.supportsFolderPicker || launchFolderPicker != null,
        canPickSingleFile = localMedia.supportsSingleFilePicker || launchFilePicker != null,
        isPhoneCompact = isPhoneCompact,
        onOpenSingleVideo = {
            if (launchFilePicker != null) {
                launchFilePicker { picked ->
                    val ref = picked?.trim().orEmpty()
                    if (ref.isNotEmpty()) {
                        scope.launch {
                            viewModel.openLocalMediaSingleFile(
                                platformAccessRef = ref,
                                displayName = deriveDisplayNameFromAccessRef(ref),
                            )
                        }
                    }
                }
            } else if (localMedia.supportsSingleFilePicker) {
                scope.launch {
                    val req = viewModel.localMediaController.pickAndOpenSingleFile(state.activeProfile.id)
                    if (req != null) {
                        viewModel.playLocalMediaEdition(req.editionId, startOver = false)
                    }
                }
            } else {
                viewModel.showToast(pickerUnavailableMsg)
            }
        },
        onAddFolder = {
            if (launchFolderPicker != null) {
                launchFolderPicker { picked ->
                    val ref = picked?.trim().orEmpty()
                    if (ref.isNotEmpty()) {
                        scope.launch {
                            viewModel.addLocalMediaRoot(
                                platformAccessRef = ref,
                                displayName = deriveDisplayNameFromAccessRef(ref),
                            )
                        }
                    }
                }
            } else if (localMedia.supportsFolderPicker) {
                scope.launch {
                    viewModel.localMediaController.pickAndAddLibraryRootAndScan(state.activeProfile.id)
                }
            } else {
                viewModel.showToast(pickerUnavailableMsg)
            }
        },
        onCancelScan = viewModel::cancelLocalMediaScan,
        onRescanRoot = { root -> viewModel.scanLocalMediaRoot(root.rootId) },
        onReconnectRoot = { root ->
            if (launchFolderPicker != null) {
                launchFolderPicker { picked ->
                    val ref = picked?.trim().orEmpty()
                    if (ref.isNotEmpty()) {
                        scope.launch {
                            viewModel.reconnectLocalMediaRoot(
                                rootId = root.rootId,
                                newPlatformAccessRef = ref,
                                newDisplayName = deriveDisplayNameFromAccessRef(ref),
                            )
                        }
                    }
                }
            } else {
                scope.launch {
                    viewModel.reconnectLocalMediaRoot(
                        rootId = root.rootId,
                        newPlatformAccessRef = root.platformAccessRef,
                        newDisplayName = root.displayName,
                    )
                }
            }
        },
        onForgetRoot = { root ->
            scope.launch { viewModel.forgetLocalMediaRoot(root.rootId) }
        },
        onPlayEdition = { editionId, startOver ->
            viewModel.playLocalMediaEdition(editionId = editionId, startOver = startOver)
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalMediaLibraryContent(
    localMedia: LocalMediaUiState,
    canPickFolder: Boolean,
    canPickSingleFile: Boolean,
    isPhoneCompact: Boolean = false,
    onOpenSingleVideo: () -> Unit,
    onAddFolder: () -> Unit,
    onCancelScan: () -> Unit,
    onRescanRoot: (LocalMediaRootEntity) -> Unit,
    onReconnectRoot: (LocalMediaRootEntity) -> Unit,
    onForgetRoot: (LocalMediaRootEntity) -> Unit,
    onPlayEdition: (editionId: String, startOver: Boolean) -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var confirmForgetRoot by remember { mutableStateOf<LocalMediaRootEntity?>(null) }
    var showSkippedDetails by remember { mutableStateOf(false) }

    val activeScan = localMedia.activeScan
    val skippedScanToShow = activeScan?.takeIf { it.skippedCount > 0 || it.skippedEntries.isNotEmpty() }
        ?: localMedia.lastCompletedScan?.takeIf { it.skippedCount > 0 || it.skippedEntries.isNotEmpty() }
    val hasDisconnectedRoots = remember(localMedia.roots) {
        localMedia.roots.any { it.permissionStatus != LocalMediaRootEntity.STATUS_GRANTED }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            horizontal = if (isPhoneCompact) 4.dp else 8.dp,
            vertical = 8.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "local_media_header", contentType = "header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DialbirdShapeCard)
                    .background(DialbirdCardSurface)
                    .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(Res.string.nav_local_library),
                    color = DialbirdWhite,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = stringResource(Res.string.local_media_header_subtitle),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (canPickSingleFile) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.local_media_open_single_video),
                            selected = true,
                            accentTint = DialbirdGold,
                            onClick = onOpenSingleVideo,
                        )
                    }
                    if (canPickFolder) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.local_media_add_folder),
                            accentTint = DialbirdLiveGreen,
                            onClick = onAddFolder,
                        )
                    }
                }
                localMedia.statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(
                        text = msg,
                        color = DialbirdLiveGreen,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                localMedia.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(
                        text = err,
                        color = DialbirdRose,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }

        if (activeScan != null || skippedScanToShow != null) {
            val scan = activeScan ?: skippedScanToShow!!
            item(key = "local_media_scan_card", contentType = "scan_progress") {
                LocalMediaScanProgressCard(
                    scan = scan,
                    isActive = activeScan != null,
                    showSkippedDetails = showSkippedDetails,
                    onToggleSkippedDetails = { showSkippedDetails = !showSkippedDetails },
                    onCancelScan = onCancelScan,
                )
            }
        }

        if (hasDisconnectedRoots) {
            item(key = "local_media_disconnected_banner", contentType = "warning_banner") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(LocalMediaInsetShape)
                        .background(DialbirdGold.copy(alpha = 0.12f))
                        .border(1.dp, DialbirdGold.copy(alpha = 0.55f), LocalMediaInsetShape)
                        .padding(12.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.local_media_disconnected_banner),
                        color = DialbirdWhite,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }

        if (localMedia.roots.isEmpty() && localMedia.editions.isEmpty()) {
            item(key = "local_media_empty", contentType = "empty") {
                DialbirdInfoCard(
                    title = stringResource(Res.string.local_media_empty_title),
                    body = stringResource(Res.string.local_media_empty_body),
                    actionLabel = if (canPickSingleFile) stringResource(Res.string.local_media_open_single_video) else null,
                    onAction = if (canPickSingleFile) onOpenSingleVideo else null,
                    secondaryActionLabel = if (canPickFolder) stringResource(Res.string.local_media_add_folder) else null,
                    onSecondaryAction = if (canPickFolder) onAddFolder else null,
                )
            }
        }

        if (localMedia.roots.isNotEmpty()) {
            item(key = "local_media_roots_header", contentType = "section_header") {
                Text(
                    text = stringResource(Res.string.local_media_roots_section_title, localMedia.roots.size),
                    color = DialbirdAccentText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp).semantics { heading() },
                )
            }
            items(localMedia.roots, key = { "root_${it.rootId}" }, contentType = { "local_root" }) { root ->
                LocalMediaRootCard(
                    root = root,
                    isScanning = activeScan?.rootId == root.rootId,
                    onRescan = { onRescanRoot(root) },
                    onReconnect = { onReconnectRoot(root) },
                    onForget = { confirmForgetRoot = root },
                )
            }
        }

        if (localMedia.editions.isNotEmpty()) {
            item(key = "local_media_editions_header", contentType = "section_header") {
                Text(
                    text = stringResource(Res.string.local_media_editions_section_title, localMedia.editions.size),
                    color = DialbirdAccentText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp).semantics { heading() },
                )
            }
            items(localMedia.editions, key = { "ed_${it.edition.editionId}" }, contentType = { "local_edition" }) { details ->
                LocalMediaEditionCard(
                    details = details,
                    isRtl = isRtl,
                    onPlay = { startOver -> onPlayEdition(details.edition.editionId, startOver) },
                )
            }
        }
    }

    confirmForgetRoot?.let { root ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.local_media_forget_confirm_title),
            body = stringResource(Res.string.local_media_forget_confirm_body, root.displayName),
            confirmLabel = stringResource(Res.string.local_media_root_forget),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                confirmForgetRoot = null
                onForgetRoot(root)
            },
            onDismiss = { confirmForgetRoot = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalMediaScanProgressCard(
    scan: LocalMediaScanProgress,
    isActive: Boolean,
    showSkippedDetails: Boolean,
    onToggleSkippedDetails: () -> Unit,
    onCancelScan: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DialbirdShapeCard)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdAccentText.copy(alpha = 0.6f), DialbirdShapeCard)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (isActive) {
            Text(
                text = stringResource(Res.string.local_media_scan_in_progress),
                color = DialbirdAccentText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(4.dp),
                color = DialbirdGold,
                trackColor = DialbirdCardDivider,
            )
        }
        Text(
            text = stringResource(
                Res.string.local_media_scan_counts,
                scan.scannedCount,
                scan.videoCount,
                scan.subtitleCount,
                scan.skippedCount,
            ),
            color = DialbirdWhite,
            style = TabularTextStyle,
            fontSize = 12.sp,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isActive) {
                DialbirdActionPill(
                    label = stringResource(Res.string.local_media_scan_cancel),
                    accentTint = DialbirdRose,
                    onClick = onCancelScan,
                )
            }
            if (scan.skippedEntries.isNotEmpty()) {
                DialbirdActionPill(
                    label = if (showSkippedDetails) {
                        stringResource(Res.string.local_media_scan_hide_skipped)
                    } else {
                        stringResource(Res.string.local_media_scan_show_skipped, scan.skippedEntries.size)
                    },
                    onClick = onToggleSkippedDetails,
                )
            }
        }
        if (showSkippedDetails && scan.skippedEntries.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(LocalMediaInsetShape)
                    .background(DialbirdObsidian)
                    .border(1.dp, DialbirdCardDivider, LocalMediaInsetShape)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                scan.skippedEntries.take(20).forEach { entry ->
                    Text(
                        text = "${entry.relativePath}: ${entry.reason}",
                        color = DialbirdTextMuted,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalMediaRootCard(
    root: LocalMediaRootEntity,
    isScanning: Boolean,
    onRescan: () -> Unit,
    onReconnect: () -> Unit,
    onForget: () -> Unit,
) {
    val isGranted = root.permissionStatus == LocalMediaRootEntity.STATUS_GRANTED
    val statusLabel = stringResource(
        when (root.permissionStatus) {
            LocalMediaRootEntity.STATUS_GRANTED -> Res.string.local_media_root_status_connected
            LocalMediaRootEntity.STATUS_REVOKED -> Res.string.local_media_root_status_revoked
            else -> Res.string.local_media_root_status_disconnected
        },
    )
    val statusTint = when (root.permissionStatus) {
        LocalMediaRootEntity.STATUS_GRANTED -> DialbirdLiveGreen
        LocalMediaRootEntity.STATUS_REVOKED -> DialbirdRose
        else -> DialbirdGold
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LocalMediaInsetShape)
            .background(DialbirdCardSurface)
            .border(1.dp, if (isGranted) DialbirdBorderSubtle else statusTint.copy(alpha = 0.65f), LocalMediaInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = root.displayName,
                color = DialbirdWhite,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            DialbirdMetadataTag(text = statusLabel, tint = statusTint)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isGranted && root.scope == LocalMediaRootEntity.SCOPE_DIRECTORY) {
                DialbirdActionPill(
                    label = stringResource(Res.string.local_media_root_rescan),
                    enabled = !isScanning,
                    accentTint = DialbirdAccentText,
                    onClick = onRescan,
                )
            }
            if (!isGranted) {
                DialbirdActionPill(
                    label = stringResource(Res.string.local_media_root_reconnect),
                    selected = true,
                    accentTint = DialbirdGold,
                    onClick = onReconnect,
                )
            }
            DialbirdActionPill(
                label = stringResource(Res.string.local_media_root_forget),
                accentTint = DialbirdRose,
                onClick = onForget,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalMediaEditionCard(
    details: LocalMediaEditionWithDetails,
    isRtl: Boolean,
    onPlay: (startOver: Boolean) -> Unit,
) {
    val edition = details.edition
    val progress = details.progress
    val isDisconnected = details.root.permissionStatus != LocalMediaRootEntity.STATUS_GRANTED ||
        edition.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED
    val isMissing = edition.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_MISSING
    val isAmbiguous = edition.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS ||
        edition.matchConfidence == LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS
    val canPlay = !isDisconnected && !isMissing

    val subtitleTracks = remember(details.tracks) {
        details.tracks.filter { it.kind.equals(LocalMediaTrackEntity.KIND_SUBTITLE, ignoreCase = true) }
    }
    val resumePosMs = progress?.confirmedPartPositionMs?.coerceAtLeast(0L) ?: 0L
    val totalDurationMs = progress?.durationMs?.takeIf { it > 0L } ?: edition.durationMs.coerceAtLeast(0L)
    val hasResume = resumePosMs > 0L && progress?.completed != true
    val progressFraction = if (hasResume && totalDurationMs > 0L) {
        (resumePosMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LocalMediaInsetShape)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdBorderSubtle, LocalMediaInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = edition.title,
                color = if (canPlay) DialbirdWhite else DialbirdTextMuted,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            if (edition.cutLabel.isNotBlank()) {
                DialbirdMetadataTag(text = edition.cutLabel, tint = DialbirdGold)
            }
            if (details.parts.size > 1) {
                DialbirdMetadataTag(
                    text = stringResource(Res.string.local_media_parts_count, details.parts.size),
                    tint = DialbirdAccentText,
                )
            }
            if (isDisconnected) {
                DialbirdMetadataTag(
                    text = stringResource(Res.string.local_media_root_status_disconnected),
                    tint = DialbirdGold,
                )
            } else if (isMissing) {
                DialbirdMetadataTag(
                    text = stringResource(Res.string.local_media_status_missing),
                    tint = DialbirdRose,
                )
            } else if (isAmbiguous) {
                DialbirdMetadataTag(
                    text = stringResource(Res.string.local_media_status_ambiguous),
                    tint = DialbirdGold,
                )
            }
        }
        if (subtitleTracks.isNotEmpty()) {
            val forcedTag = stringResource(Res.string.local_media_subtitle_forced_tag)
            val sdhTag = stringResource(Res.string.local_media_subtitle_sdh_tag)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                subtitleTracks.forEach { track ->
                    val badgeLabel = buildList {
                        val lang = track.language.trim().lowercase(Locale.ROOT).ifBlank {
                            track.label.trim().ifBlank { "sub" }
                        }
                        add(lang)
                        if (track.isForced) add(forcedTag)
                        if (track.isSdh) add(sdhTag)
                    }.joinToString(" · ")
                    DialbirdMetadataTag(text = badgeLabel, tint = DialbirdAccentText)
                }
            }
        }
        if (hasResume) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (progressFraction > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(DialbirdCardDivider),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(progressFraction)
                                    .height(4.dp)
                                    .background(DialbirdGold),
                            )
                        }
                    }
                    val resumeText = if (totalDurationMs > 0L) {
                        "${LocaleFormatters.formatDuration(resumePosMs, isRtl)} / ${LocaleFormatters.formatDuration(totalDurationMs, isRtl)}"
                    } else {
                        LocaleFormatters.formatDuration(resumePosMs, isRtl)
                    }
                    Text(
                        text = resumeText,
                        color = DialbirdTextSubtle,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                    )
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(if (hasResume) Res.string.common_resume else Res.string.common_play),
                selected = true,
                accentTint = DialbirdGold,
                enabled = canPlay,
                onClick = { onPlay(false) },
            )
            if (hasResume) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_start_over),
                    enabled = canPlay,
                    onClick = { onPlay(true) },
                )
            }
        }
    }
}
