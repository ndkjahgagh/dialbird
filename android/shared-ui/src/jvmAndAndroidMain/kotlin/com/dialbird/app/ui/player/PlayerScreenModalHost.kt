package com.dialbird.app.ui.player

import androidx.compose.runtime.Composable
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.ActiveSeriesEpisodeOption
import androidx.compose.runtime.getValue
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.sports.BroadcastPickerDialog
import com.dialbird.app.ui.theme.ExternalPlayerWarningDialog
import com.dialbird.app.ui.vod.PlexFindSubtitles
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Composable
internal fun PlayerModalDialogsHost(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    activeChannel: ChannelEntity?,
    adjacentEpisodes: List<ActiveSeriesEpisodeOption>,
    prevAdjacentEpisode: ActiveSeriesEpisodeOption?,
    nextAdjacentEpisode: ActiveSeriesEpisodeOption?,
    audioSyncState: PlayerAudioSyncUiState,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    progressState: PlayerProgressState,
    activeTimeZone: TimeZone,
    isRtl: Boolean,
    hasPreviousChannel: Boolean,
    canShowGoBack: Boolean,
    canShowStreamVariants: Boolean,
    canShowChapters: Boolean,
    effectiveRecoveryVisible: Boolean,
    showCatchupDiagnosticsModal: Boolean,
    showChannelDiag30sModal: Boolean,
    platformUi: PlatformUiBridge,
    feedOfflineToast: String,
    onRequestExternalPlayer: () -> Unit,
) {
    if (uiState.showBroadcastPicker && sp.feedOptions.size > 1) {
        val recIdx = selectHealthyFeedIndex(sp.feedOptions, state.unhealthyChannelIds)
        BroadcastPickerDialog(
            title = sp.title,
            feeds = sp.feedOptions,
            recommendedIndex = recIdx,
            activeIndex = sp.activeFeedIndex,
            isInPlayer = true,
            unhealthyIds = state.unhealthyChannelIds,
            onSelectFeed = { idx ->
                uiState.showBroadcastPicker = false
                viewModel.switchFeedInPlayer(idx)
            },
            onOfflineSelected = { viewModel.showToast(feedOfflineToast) },
            onDismiss = { uiState.showBroadcastPicker = false },
        )
    }

    uiState.trackPickerMode?.let { mode ->
        val tracks = if (mode == TrackPickerMode.AUDIO) sp.audioTracks else sp.subtitleTracks
        TrackSelectionDialog(
            findSubtitles = {
                val plex = viewModel.activeTarget as? ActivePlaybackTarget.PlexItemTarget
                if (plex != null && !plex.plan.isOffline && !state.cast.isConnectingOrConnected &&
                    viewModel.plexController.canFindSubtitles(plex.item)
                ) {
                    PlexFindSubtitles(
                        viewModel,
                        plex.item,
                        plex.plan.activePartId,
                        state.plex.sessionRevision,
                    ) { media, id ->
                        viewModel.playback.activateAddedPlexSubtitle(media, id, plex.plan.sessionIdentifier)
                        uiState.trackPickerMode = null
                    }
                }
            },
            mode = mode,
            tracks = tracks,
            audioSyncState = audioSyncState,
            onSelectAudioSyncScope = { sessionState.audioSyncScope = it },
            captionOffsetMs = state.captionStyle.offsetMs,
            onAdjustAudioSync = { nextOffset ->
                applyAudioSyncAdjustment(
                    syncState = audioSyncState,
                    activeChannelId = sp.activeChannelId,
                    nextOffsetMs = nextOffset,
                    onSetChannelOffset = viewModel::setChannelAudioOffsetMs,
                    onSetGlobalOffset = viewModel::setAudioSyncOffsetMs,
                )
            },
            onAdjustCaptionOffset = { nextOffsetMs ->
                viewModel.setVodCaptionOffsetMs(nextOffsetMs)
            },
            onOpenEdgeSyncBar = {
                uiState.trackPickerMode = null
                sessionState.showEdgeSubtitleSyncBar = true
            },
            onSelect = { opt ->
                uiState.trackPickerMode = null
                if (mode == TrackPickerMode.AUDIO) {
                    if (opt != null) viewModel.selectAudioTrack(opt)
                } else {
                    viewModel.selectSubtitleTrack(opt)
                }
            },
            onDismiss = { uiState.trackPickerMode = null },
        )
    }

    if (uiState.showSleepTimerModal) {
        SleepTimerDialog(
            viewModel = viewModel,
            onSelectMinutes = { mins ->
                uiState.showSleepTimerModal = false
                viewModel.setSleepTimerMinutes(mins)
            },
            onDismiss = { uiState.showSleepTimerModal = false },
        )
    }

    if (uiState.showTuningModal) {
        val chPref = state.channelPrefs[sp.activeChannelId]
        val effectiveDecoder = sp.videoDecoderOverride
            ?: chPref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
            ?: state.videoDecoderMode
        val effectiveAudioMode = chPref?.preferredAudioMode?.takeIf { it != "AUTO" }
            ?.let { AudioOutputMode.fromString(it) } ?: state.audioOutputMode
        val effectiveEnginePref = chPref?.preferredEngine
            ?.takeIf { it.isNotBlank() && it != "AUTO" }
            ?.let { PlaybackEnginePreference.fromString(it) }
            ?: state.playbackEnginePreference
        val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        PlayerQuickOptionsDialog(
            viewModel = viewModel,
            audioSyncState = audioSyncState,
            onSelectAudioSyncScope = { sessionState.audioSyncScope = it },
            audioGainPercent = sp.audioGainPercent,
            activeEngineBackend = sp.activeEngineBackend,
            enginePreference = effectiveEnginePref,
            decoderOverride = effectiveDecoder,
            broadcastLoudnessMode = state.broadcastLoudnessMode,
            passthroughActive = effectiveAudioMode == AudioOutputMode.HDMI_PASSTHROUGH,
            isLive = sp.isLiveStream,
            isPlexPlayback = sp.isPlexPlayback && !sp.isOfflinePlayback,
            plexPlaybackMode = state.plex.preferredPlaybackMode,
            pgsHdrBrightnessPercent = state.pgsHdrBrightnessPercent,
            hasCatchupChannel = activeChannel?.hasCatchup == true && !replaysLocked,
            hasChannelDiagnostics = activeChannel != null,
            hasPreviousChannel = hasPreviousChannel,
            playbackSpeed = sp.playbackSpeed,
            captionStyle = state.captionStyle,
            statsForNerdsEnabled = state.showStatsForNerds,
            showFormatBadges = state.showFormatBadges,
            subUseMargins = state.subUseMargins,
            allowExternalPlayer = sp.errorCode != PlaybackErrorCode.TRANSPORT_BLOCKED && state.allowsHandoff(sp.activeSourceId),
            aspectLabel = stringResource(sp.aspectMode.labelRes()),
            pictureAdjustments = state.pictureAdjustments,
            pictureCompareOriginal = state.pictureCompareOriginal,
            onUpdatePictureAdjustments = viewModel::setPictureAdjustments,
            onTogglePictureCompareOriginal = viewModel::setPictureCompareOriginal,
            onResetPictureAdjustments = viewModel::resetPictureAdjustments,
            onZapChannel = { delta ->
                uiState.showTuningModal = false
                viewModel.zapChannel(delta)
            },
            onOpenRecents = {
                uiState.showTuningModal = false
                uiState.showRecentStrip = true
            },
            onLastChannel = {
                uiState.showTuningModal = false
                viewModel.recallLastChannel()
            },
            onCycleAspect = viewModel::cycleAspectMode,
            onSleep = {
                uiState.showTuningModal = false
                uiState.showSleepTimerModal = true
            },
            onToggleStats = viewModel::toggleStatsForNerds,
            onRunChannelDiagnostics30s = if (sp.isLiveStream && sp.activeChannelId.isNotBlank()) {
                {
                    uiState.showTuningModal = false
                    viewModel.runChannelDiagnostics30s(sp.activeChannelId)
                }
            } else {
                null
            },
            onToggleFormatBadges = { viewModel.setShowFormatBadges(!state.showFormatBadges) },
            onToggleSubUseMargins = { viewModel.setSubUseMargins(!state.subUseMargins) },
            onOpenEdgeSyncBar = {
                uiState.showTuningModal = false
                sessionState.showEdgeSubtitleSyncBar = true
            },
            onAdjustVodCaptionOffsetMs = viewModel::setVodCaptionOffsetMs,
            onSelectSpeed = viewModel::setPlaybackSpeed,
            onSelectAudioGainPercent = { pct -> viewModel.setAudioGainPercent(pct) },
            onSelectEnginePreference = { pref ->
                if (viewModel.changePlaybackEnginePreference(pref, activeChannel?.channelId)) {
                    viewModel.retryCurrentStream(forceSoftwareDecoder = false, resumePlayback = !sp.isPaused)
                }
            },
            onSelectPlexPlaybackMode = { mode ->
                applyPlexPlaybackModeInPlayer(viewModel, mode)
            },
            onSelectPgsHdrBrightnessPercent = viewModel::setPgsHdrBrightnessPercent,
            onOpenGoBackTo = {
                uiState.showTuningModal = false
                uiState.showGoBackToModal = true
            },
            onRunCatchupDiagnostics = {
                uiState.showTuningModal = false
                activeChannel?.let { viewModel.runCatchupDiagnostics(it) }
            },
            onSelectLoudnessMode = viewModel::setBroadcastLoudnessMode,
            onUpdateCaptionStyle = viewModel::setCaptionStyle,
            onAdjustAudioSync = { nextOffset ->
                applyAudioSyncAdjustment(
                    syncState = audioSyncState,
                    activeChannelId = sp.activeChannelId,
                    nextOffsetMs = nextOffset,
                    onSetChannelOffset = viewModel::setChannelAudioOffsetMs,
                    onSetGlobalOffset = viewModel::setAudioSyncOffsetMs,
                )
            },
            onSwitchDecoder = { mode ->
                viewModel.switchSinglePlayerDecoder(mode)
                uiState.showTuningModal = false
            },
            onTryBackupFeed = {
                uiState.showTuningModal = false
                viewModel.tryNextBackupFeed()
            },
            onOpenExternal = {
                uiState.showTuningModal = false
                onRequestExternalPlayer()
            },
            onDismiss = { uiState.showTuningModal = false },
        )
    }

    if (uiState.showRecoveryOptions && effectiveRecoveryVisible) {
        PlayerRecoveryOptionsDialog(
            viewModel = viewModel,
            state = state,
            sp = sp,
            platformUi = platformUi,
            onOpenPlaybackOptions = { uiState.showTuningModal = true },
            onOpenFeedback = { uiState.feedbackOpen = true },
            onRequestExternalPlayer = onRequestExternalPlayer,
            onDismiss = { uiState.showRecoveryOptions = false },
        )
    }

    if (uiState.showGoBackToModal && activeChannel != null && canShowGoBack) {
        GoBackToCatchupDialog(
            channelTitle = sp.title,
            onSelectLookback = { startEpochSec, durationMinutes ->
                uiState.showGoBackToModal = false
                sessionState.markSubtitleSeekDiscontinuity()
                viewModel.playManualCatchup(activeChannel, startEpochSec, durationMinutes)
            },
            onDismiss = { uiState.showGoBackToModal = false },
        )
    }

    if (uiState.showEpisodeSwitcher && adjacentEpisodes.size > 1) {
        EpisodeSwitcherDialog(
            episodes = adjacentEpisodes,
            prevEpisode = prevAdjacentEpisode,
            nextEpisode = nextAdjacentEpisode,
            onSelectEpisode = { ep ->
                uiState.showEpisodeSwitcher = false
                viewModel.switchActiveSeriesEpisode(ep)
            },
            onDismiss = { uiState.showEpisodeSwitcher = false },
        )
    }

    if (uiState.showStreamVariants && canShowStreamVariants) {
        StreamVariantsDialog(
            variants = sp.streamVariants,
            activeVariantId = sp.activeStreamVariantId,
            activeChannelId = sp.activeChannelId,
            onSelectVariant = { variant ->
                uiState.showStreamVariants = false
                viewModel.switchActiveChannelStreamVariant(variant.variantId)
            },
            onDismiss = { uiState.showStreamVariants = false },
        )
    }

    if (uiState.showChaptersSheet && canShowChapters) {
        PlayerChaptersModal(
            chapters = sp.jellyfinChapters,
            progressState = progressState,
            isRtl = isRtl,
            onSelectChapter = { ch ->
                uiState.showChaptersSheet = false
                sessionState.markSubtitleSeekDiscontinuity()
                viewModel.seekToSinglePlayer(ch.startMs)
                uiState.bumpOsdTimer()
            },
            onDismiss = { uiState.showChaptersSheet = false },
        )
    }

    if (showCatchupDiagnosticsModal) {
        val diagSourceOffset = state.sourceCatchupOffsets[activeChannel?.sourceId] ?: 0
        CatchupDiagnosticsDialog(
            diagnostics = state.catchupDiagnostics,
            activeTimeZoneId = activeTimeZone.id,
            sourceOffsetMinutes = diagSourceOffset,
            onDismiss = viewModel::dismissCatchupDiagnostics,
        )
    }

    if (showChannelDiag30sModal) {
        val diag30s by viewModel.channelDiagnostics30sFlow.collectAsStateMultiplatform()
        ChannelDiagnostics30sDialog(
            diag = diag30s,
            onCancel = viewModel::cancelChannelDiagnostics30s,
            onDismiss = viewModel::dismissChannelDiagnostics30s,
        )
    }

    if (uiState.showExternalWarningDialog) {
        ExternalPlayerWarningDialog(
            onCancel = { uiState.showExternalWarningDialog = false },
            onContinue = {
                uiState.showExternalWarningDialog = false
                viewModel.acknowledgeExternalPlayerWarning()
                platformUi.openCurrentStreamInExternalPlayer(viewModel)
            },
        )
    }
}
