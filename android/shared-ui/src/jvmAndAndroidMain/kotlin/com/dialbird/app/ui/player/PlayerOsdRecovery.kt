package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_back
import com.dialbird.shared.ui.generated.resources.common_options
import com.dialbird.shared.ui.generated.resources.common_send_feedback
import com.dialbird.shared.ui.generated.resources.player_copy_playback_details
import com.dialbird.shared.ui.generated.resources.player_external_player
import com.dialbird.shared.ui.generated.resources.player_next_backup_feed
import com.dialbird.shared.ui.generated.resources.player_playback_options
import com.dialbird.shared.ui.generated.resources.player_retry_now
import com.dialbird.shared.ui.generated.resources.player_stall_prompt
import com.dialbird.shared.ui.generated.resources.player_try_software_decoding
import com.dialbird.shared.ui.generated.resources.player_view_recordings
import com.dialbird.shared.ui.generated.resources.vod_download
import org.jetbrains.compose.resources.stringResource

internal enum class RecoveryActionKind {
    VIEW_RECORDINGS,
    RETRY,
    SOFTWARE_DECODE,
    NEXT_BACKUP_FEED,
    DOWNLOAD_VOD,
}

internal data class RecoveryActionPlan(
    val primary: RecoveryActionKind,
    val fallback: RecoveryActionKind?,
    val overflow: List<RecoveryActionKind>,
)

/**
 * P01: Picks exactly ONE primary recovery action by failure cause, keeps at most ONE viable
 * fallback beside Back and Options, and routes extra actions into the Options dialog.
 */
internal fun resolveRecoveryActionPlan(
    isRecordingHandoff: Boolean,
    failureCategory: PlaybackFailureCategory,
    offerSoftwareDecode: Boolean,
    hasAlternateLiveFeed: Boolean,
    canDownloadVod: Boolean,
): RecoveryActionPlan {
    val available = buildList {
        if (isRecordingHandoff) add(RecoveryActionKind.VIEW_RECORDINGS)
        if (offerSoftwareDecode) add(RecoveryActionKind.SOFTWARE_DECODE)
        if (hasAlternateLiveFeed) add(RecoveryActionKind.NEXT_BACKUP_FEED)
        if (canDownloadVod) add(RecoveryActionKind.DOWNLOAD_VOD)
        add(RecoveryActionKind.RETRY)
    }
    val primary = when {
        isRecordingHandoff -> RecoveryActionKind.VIEW_RECORDINGS
        failureCategory == PlaybackFailureCategory.DECODER && offerSoftwareDecode -> RecoveryActionKind.SOFTWARE_DECODE
        (failureCategory == PlaybackFailureCategory.NOT_FOUND ||
            failureCategory == PlaybackFailureCategory.PROVIDER_BLOCKED ||
            failureCategory == PlaybackFailureCategory.SERVER ||
            failureCategory == PlaybackFailureCategory.NETWORK) && hasAlternateLiveFeed -> RecoveryActionKind.NEXT_BACKUP_FEED
        else -> RecoveryActionKind.RETRY
    }
    val fallbackOrder = when (primary) {
        RecoveryActionKind.VIEW_RECORDINGS -> listOf(
            RecoveryActionKind.RETRY,
            RecoveryActionKind.NEXT_BACKUP_FEED,
            RecoveryActionKind.SOFTWARE_DECODE,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.SOFTWARE_DECODE -> listOf(
            RecoveryActionKind.RETRY,
            RecoveryActionKind.NEXT_BACKUP_FEED,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.NEXT_BACKUP_FEED -> listOf(
            RecoveryActionKind.RETRY,
            RecoveryActionKind.SOFTWARE_DECODE,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.RETRY -> listOf(
            RecoveryActionKind.NEXT_BACKUP_FEED,
            RecoveryActionKind.SOFTWARE_DECODE,
            RecoveryActionKind.DOWNLOAD_VOD,
        )
        RecoveryActionKind.DOWNLOAD_VOD -> listOf(RecoveryActionKind.RETRY)
    }
    val fallback = fallbackOrder.firstOrNull { it in available && it != primary }
    val overflow = available.filter { it != primary && it != fallback }
    return RecoveryActionPlan(primary = primary, fallback = fallback, overflow = overflow)
}

@Composable
private fun RecoveryActionPill(
    kind: RecoveryActionKind,
    isPrimary: Boolean,
    viewModel: DialbirdStore,
    focusRequester: FocusRequester? = null,
    onActionTriggered: () -> Unit = {},
) {
    when (kind) {
        RecoveryActionKind.VIEW_RECORDINGS -> DialbirdActionPill(
            label = stringResource(Res.string.player_view_recordings),
            selected = isPrimary,
            accentTint = playerControlAccent,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.closeSinglePlayer()
            viewModel.selectSection(NavSection.RECORDINGS)
        }
        RecoveryActionKind.RETRY -> DialbirdActionPill(
            label = stringResource(Res.string.player_retry_now),
            selected = isPrimary,
            accentTint = playerControlAccent,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.retryCurrentStream(forceSoftwareDecoder = false)
        }
        RecoveryActionKind.SOFTWARE_DECODE -> DialbirdActionPill(
            label = stringResource(Res.string.player_try_software_decoding),
            selected = isPrimary,
            accentTint = PlayerLiveGreen,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.retryCurrentStream(forceSoftwareDecoder = true)
        }
        RecoveryActionKind.NEXT_BACKUP_FEED -> DialbirdActionPill(
            label = stringResource(Res.string.player_next_backup_feed),
            selected = isPrimary,
            accentTint = PlayerLiveGreen,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            viewModel.tryNextBackupFeed()
        }
        RecoveryActionKind.DOWNLOAD_VOD -> DialbirdActionPill(
            label = stringResource(Res.string.vod_download),
            selected = isPrimary,
            accentTint = PlayerLiveGreen,
            focusRequester = focusRequester,
        ) {
            onActionTriggered()
            if (viewModel.downloadActiveIptvVodItem()) {
                viewModel.closeSinglePlayer(resumeGuidePreview = false)
            }
        }
    }
}

@Composable
private fun rememberRecoveryPlan(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
): Pair<PlaybackFailureCategory, RecoveryActionPlan> {
    val isRecordingHandoff = sp.errorCode == PlaybackErrorCode.RECORDING_HANDOFF
    val failureCategory = remember(sp.errorCode, sp.lastFailureHttpCode, sp.isDecoderFailure) {
        PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
    }
    val offerSwDecode = remember(
        sp.errorCode,
        sp.lastFailureHttpCode,
        sp.isDecoderFailure,
        sp.videoDecoderOverride,
        state.videoDecoderMode,
    ) {
        viewModel.canOfferSoftwareDecodingForCurrentError()
    }
    val hasAlternateLiveFeed = sp.isLiveStream && sp.feedOptions.size > 1
    val canDownloadVod = sp.isIptvVodPlayback && !sp.isOfflinePlayback && sp.errorMessage != null && !state.isMutationRestricted
    return failureCategory to remember(isRecordingHandoff, failureCategory, offerSwDecode, hasAlternateLiveFeed, canDownloadVod) {
        resolveRecoveryActionPlan(
            isRecordingHandoff = isRecordingHandoff,
            failureCategory = failureCategory,
            offerSoftwareDecode = offerSwDecode,
            hasAlternateLiveFeed = hasAlternateLiveFeed,
            canDownloadVod = canDownloadVod,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerRecoveryCard(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    retryFocusRequester: FocusRequester,
    onOpenRecoveryOptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (failureCategory, plan) = rememberRecoveryPlan(viewModel, state, sp)
    val recoveryHint = remember(failureCategory, sp.lastFailureHttpCode) {
        PlaybackRecoveryPolicy.resolveRecoveryHint(
            category = failureCategory,
            httpStatusCode = sp.lastFailureHttpCode,
        )
    }
    val reasonRes = remember(recoveryHint) { resolveRecoveryReasonRes(recoveryHint) }
    val reasonText = reasonRes?.let { stringResource(it) }
    LaunchedEffect(sp.errorMessage, sp.stallDetected) { FeedbackEvents.record(FeedbackEvents.Event.PLAYER_RECOVERY) }
    Column(
        modifier = modifier
            .widthIn(max = 520.dp)
            .clip(PlayerRecoveryCardShape)
            .background(CinemaGlassDarkPalette.overlayPanel)
            .border(1.5.dp, if (sp.errorMessage != null) CinemaGlassDarkPalette.error else CinemaGlassDarkPalette.accent, PlayerRecoveryCardShape)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // P01: Scrollable message/reason body keeps Back and primary recovery actions pinned and reachable.
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = sp.errorMessage ?: stringResource(Res.string.player_stall_prompt),
                modifier = Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
                color = PlayerWhite,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            if (reasonText != null && sp.errorMessage != null) {
                Text(
                    text = reasonText,
                    color = PlayerTextMuted,
                    fontSize = 12.sp,
                )
            }
        }
        FlowRow(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RecoveryActionPill(
                kind = plan.primary,
                isPrimary = true,
                viewModel = viewModel,
                focusRequester = retryFocusRequester,
            )
            plan.fallback?.let { fallbackKind ->
                RecoveryActionPill(
                    kind = fallbackKind,
                    isPrimary = false,
                    viewModel = viewModel,
                )
            }
            DialbirdActionPill(stringResource(Res.string.common_back)) {
                viewModel.closeSinglePlayer(resumeGuidePreview = true)
            }
            DialbirdActionPill(stringResource(Res.string.common_options), onClick = onOpenRecoveryOptions)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerRecoveryOptionsDialog(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    platformUi: PlatformUiBridge,
    onOpenPlaybackOptions: () -> Unit,
    onOpenFeedback: () -> Unit,
    onRequestExternalPlayer: () -> Unit,
    onDismiss: () -> Unit,
) {
    val allowExternal = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED && state.allowsHandoff(sp.activeSourceId)
    val (_, plan) = rememberRecoveryPlan(viewModel, state, sp)
    val firstFocus = remember { FocusRequester() }
    CompositionLocalProvider(
        LocalDialbirdColors provides CinemaGlassDarkPalette,
        LocalVideoOverlaySurface provides true,
    ) {
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.common_options),
            onDismissRequest = onDismiss,
            maxWidth = 480.dp,
            initialFocusRequester = firstFocus,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_copy_playback_details),
                        focusRequester = firstFocus,
                    ) {
                        platformUi.copyPlaybackDetails(viewModel)
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_send_feedback),
                        onClick = {
                            onDismiss()
                            onOpenFeedback()
                        },
                    )
                    if (allowExternal) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.player_external_player),
                            onClick = {
                                onDismiss()
                                onRequestExternalPlayer()
                            },
                        )
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_playback_options),
                        onClick = {
                            onDismiss()
                            onOpenPlaybackOptions()
                        },
                    )
                    plan.overflow.forEach { extraKind ->
                        RecoveryActionPill(
                            kind = extraKind,
                            isPrimary = false,
                            viewModel = viewModel,
                            onActionTriggered = onDismiss,
                        )
                    }
                }
            }
        }
    }
}
