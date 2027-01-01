package com.dialbird.app.ui.player

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.ChannelNumberInput
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdIsLongPress
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isBackKey
import com.dialbird.app.ui.isCaptionsKey
import com.dialbird.app.ui.isChannelDownKey
import com.dialbird.app.ui.isChannelUpKey
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadLeftKey
import com.dialbird.app.ui.isDpadRightKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.isEscapeKey
import com.dialbird.app.ui.isGKey
import com.dialbird.app.ui.isGuideKey
import com.dialbird.app.ui.isInfoKey
import com.dialbird.app.ui.isMKey
import com.dialbird.app.ui.isMediaFastForwardKey
import com.dialbird.app.ui.isMediaPauseKey
import com.dialbird.app.ui.isMediaPlayKey
import com.dialbird.app.ui.isMediaPlayPauseKey
import com.dialbird.app.ui.isMediaRewindKey
import com.dialbird.app.ui.isMenuKey
import com.dialbird.app.ui.isMinusKey
import com.dialbird.app.ui.isPageDownKey
import com.dialbird.app.ui.isPageUpKey
import com.dialbird.app.ui.isPlusKey
import com.dialbird.app.ui.isProgBlueKey
import com.dialbird.app.ui.isProgGreenKey
import com.dialbird.app.ui.isProgRedKey
import com.dialbird.app.ui.isProgYellowKey
import com.dialbird.app.ui.isSearchKey
import com.dialbird.app.ui.isSpaceKey
import com.dialbird.app.ui.isTvKey
import com.dialbird.app.ui.isVolumeKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal fun executePlayerRemoteAction(
    action: RemoteKeyAction,
    defaultAction: RemoteKeyAction,
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    activeChannel: ChannelEntity?,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    noBackupMessage: String,
    multiviewUnavailableToast: String,
) {
    val effective = if (action == RemoteKeyAction.DEFAULT) defaultAction else action
    when (effective) {
        RemoteKeyAction.DEFAULT, RemoteKeyAction.NONE -> Unit
        RemoteKeyAction.MINI_GUIDE -> if (sp.isLiveStream) uiState.showMiniGuide = true
        RemoteKeyAction.ALTERNATE_FEEDS -> if (sp.isLiveStream) {
            if (sp.feedOptions.size > 1) uiState.showBroadcastPicker = true else viewModel.showToast(noBackupMessage)
        }
        RemoteKeyAction.RECENTS -> if (sp.isLiveStream) uiState.showRecentStrip = true
        RemoteKeyAction.AUDIO_CAPTIONS, RemoteKeyAction.AUDIO_TRACK -> {
            if (state.cast.isConnected) return
            viewModel.refreshTrackOptions(0)
            uiState.trackPickerMode = TrackPickerMode.AUDIO
        }
        RemoteKeyAction.SUBTITLE_TRACK -> {
            if (state.cast.isConnected) return
            viewModel.refreshTrackOptions(0)
            uiState.trackPickerMode = TrackPickerMode.CAPTIONS
        }
        RemoteKeyAction.START_OVER -> {
            if (!(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)) {
                sessionState.markSubtitleSeekDiscontinuity()
                viewModel.startOverCurrentProgram()
            }
        }
        RemoteKeyAction.RECORD -> {
            // UI-PB-P1-10: Enforce !state.isMutationRestricted on hardware Record shortcuts.
            if (!state.isMutationRestricted && state.enabledModules.effectiveDvr && sp.isLiveStream && activeChannel != null) {
                val active = state.recordings.firstOrNull {
                    it.channelId == sp.activeChannelId && it.status == Recording.ACTIVE
                }
                if (active == null) sessionState.showRecord = true else viewModel.stopRecording(active)
            }
        }
        RemoteKeyAction.MULTI_VIEW -> {
            when {
                state.canReturnToMultiView -> viewModel.returnToMultiView()
                sp.isLiveStream -> viewModel.playback.startLiveMultiView()
                state.multiViewBudget.isMultiViewSupported -> {
                    viewModel.closeSinglePlayer()
                    viewModel.selectSection(NavSection.MULTI_VIEW)
                }
                else -> viewModel.showToast(multiviewUnavailableToast)
            }
        }
        RemoteKeyAction.STATS_FOR_NERDS -> viewModel.toggleStatsForNerds()
        RemoteKeyAction.SLEEP_TIMER -> uiState.showSleepTimerModal = true
        RemoteKeyAction.ASPECT_RATIO -> {
            viewModel.cycleAspectMode()
            uiState.showOsd = true
            uiState.bumpOsdTimer()
        }
        RemoteKeyAction.LAST_CHANNEL -> viewModel.recallLastChannel()
        RemoteKeyAction.TV_GUIDE -> {
            viewModel.closeSinglePlayer()
            viewModel.selectSection(NavSection.TV_GUIDE)
        }
    }
}

internal fun handlePlayerBackOrEscape(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    keypad: ChannelNumberInput,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    isCasting: Boolean,
    showChannelDiag30sModal: Boolean,
    showCatchupDiagnosticsModal: Boolean,
    visibleSkipSegmentId: String? = null,
    onDismissSkipSegment: ((String) -> Unit)? = null,
) {
    when {
        keypad.active -> keypad.cancel()
        uiState.touchLocked -> {
            uiState.touchLocked = false
            uiState.showOsd = true
        }
        uiState.feedbackOpen -> uiState.feedbackOpen = false
        sessionState.showRecord -> sessionState.showRecord = false
        uiState.showExternalWarningDialog -> uiState.showExternalWarningDialog = false
        showChannelDiag30sModal -> viewModel.dismissChannelDiagnostics30s()
        showCatchupDiagnosticsModal -> viewModel.dismissCatchupDiagnostics()
        uiState.showGoBackToModal -> uiState.showGoBackToModal = false
        uiState.showEpisodeSwitcher -> uiState.showEpisodeSwitcher = false
        uiState.showStreamVariants -> uiState.showStreamVariants = false
        uiState.showChaptersSheet -> uiState.showChaptersSheet = false
        sessionState.showEdgeSubtitleSyncBar -> sessionState.showEdgeSubtitleSyncBar = false
        uiState.trackPickerMode != null -> uiState.trackPickerMode = null
        uiState.showTuningModal -> uiState.showTuningModal = false
        uiState.showRecoveryOptions -> uiState.showRecoveryOptions = false
        uiState.showSleepTimerModal -> uiState.showSleepTimerModal = false
        uiState.showBroadcastPicker -> uiState.showBroadcastPicker = false
        uiState.showRecentStrip -> uiState.showRecentStrip = false
        uiState.showMiniGuide -> uiState.showMiniGuide = false
        sp.upNextCountdownSec > 0 -> viewModel.cancelUpNextCountdown()
        !isCasting && uiState.showOsd -> uiState.showOsd = false
        !isCasting && visibleSkipSegmentId != null && onDismissSkipSegment != null -> onDismissSkipSegment(visibleSkipSegmentId)
        state.activeReminderBanner != null -> viewModel.dismissReminderBanner()
        state.canReturnToMultiView -> viewModel.returnToMultiView()
        else -> viewModel.closeSinglePlayer(resumeGuidePreview = true)
    }
}

internal fun Modifier.playerPreviewKeyEventHandler(
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    flags: PlayerInteractionFlags,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    keypad: ChannelNumberInput,
    scope: CoroutineScope,
    isCasting: Boolean,
    hasModalOpen: Boolean,
    recoveryVisible: Boolean,
    showUpNextCard: Boolean,
    isSurfaceFocused: Boolean,
    spacePressArmed: BooleanArray,
    isRtl: Boolean,
    liveRewindUnavailable: String,
    seekMinus15Label: String,
    seekPlus15Label: String,
    toggleFullscreen: (() -> Unit)?,
    desktopMuteToggle: (() -> Unit)?,
    onExecuteRemoteAction: (RemoteKeyAction, RemoteKeyAction) -> Unit,
    onHandleBackOrEscape: () -> Unit,
    onStepCoalescedSeek: (deltaMs: Long, isRepeat: Boolean) -> Unit,
    onFlushCoalescedSeek: () -> Unit,
): Modifier = onPreviewKeyEvent { ev ->
    val isDown = ev.type == KeyEventType.KeyDown
    val isUp = ev.type == KeyEventType.KeyUp
    val repeatCount = ev.dialbirdRepeatCount
    val isCanceled = ev.dialbirdIsCanceled
    val confirmKey = isConfirmKey(ev.key)
    // Any fresh confirm key press clears a stale long-press suppression flag.
    if (isDown && repeatCount == 0 && confirmKey) {
        flags.consumeNextConfirmUp = false
    }
    // Consume orphan confirm key-up after OK long-press so it never triggers a newly focused pill/modal (U-P4)
    if (isUp && confirmKey && flags.consumeNextConfirmUp) {
        flags.consumeNextConfirmUp = false
        flags.okPressArmed = false
        flags.okLongPressFired = false
        return@onPreviewKeyEvent true
    }
    if (state.isInPictureInPictureMode) return@onPreviewKeyEvent false
    if (uiState.touchLocked) {
        if (ev.isEscapeKey()) {
            if (isUp && !isCanceled) {
                onHandleBackOrEscape()
            }
            return@onPreviewKeyEvent true
        }
        if (ev.isVolumeKey() || ev.isBackKey()) {
            return@onPreviewKeyEvent false
        }
        if (confirmKey) {
            if (!uiState.unlockButtonVisible) {
                if (isDown && repeatCount == 0) {
                    uiState.revealTouchUnlockButton()
                    flags.touchUnlockArmed = false
                }
                return@onPreviewKeyEvent true
            }
            when (ev.type) {
                KeyEventType.KeyDown -> {
                    if (repeatCount == 0) flags.touchUnlockArmed = true
                }
                KeyEventType.KeyUp -> {
                    val unlock = flags.touchUnlockArmed && !isCanceled
                    flags.touchUnlockArmed = false
                    if (unlock) {
                        uiState.touchLocked = false
                        uiState.showOsd = true
                    }
                }
            }
            return@onPreviewKeyEvent true
        }
        return@onPreviewKeyEvent true
    }
    if (hasModalOpen) {
        if ((uiState.showMiniGuide || uiState.showRecentStrip) && ev.isEscapeKey()) {
            if (isUp && !isCanceled) {
                onHandleBackOrEscape()
            }
            return@onPreviewKeyEvent true
        }
        if (ev.isGuideKey() || ev.isTvKey() || ev.isSearchKey()) {
            return@onPreviewKeyEvent true
        }
        return@onPreviewKeyEvent false
    }
    if (sp.isLiveStream && keypad.handle(ev)) return@onPreviewKeyEvent true
    if (ev.isEscapeKey()) {
        if (isUp && !isCanceled) {
            onHandleBackOrEscape()
        }
        return@onPreviewKeyEvent true
    }
    if (ev.isSpaceKey()) {
        // UI-09 + UI-10: Yield Spacebar to Cast remote controls and any focused child button/overlay;
        // only toggle pause when the player surface itself holds focus and a fresh KeyDown armed it.
        val canToggleBySpace = isSurfaceFocused && !isCasting && !hasModalOpen &&
            !sessionState.showEdgeSubtitleSyncBar && !recoveryVisible && !showUpNextCard &&
            !sessionState.isSkipSegmentFocused
        if (!canToggleBySpace) {
            spacePressArmed[0] = false
            return@onPreviewKeyEvent false
        }
        when (ev.type) {
            KeyEventType.KeyDown -> {
                if (repeatCount == 0) spacePressArmed[0] = true
            }
            KeyEventType.KeyUp -> {
                val fire = spacePressArmed[0] && !isCanceled
                spacePressArmed[0] = false
                if (fire) {
                    viewModel.togglePauseSinglePlayer()
                    uiState.showOsd = true
                    uiState.bumpOsdTimer()
                }
            }
        }
        return@onPreviewKeyEvent true
    }

    if (isUp && (ev.isMediaFastForwardKey() || ev.isMediaRewindKey())) {
        if (sessionState.seekCoalescer.isActive) {
            onFlushCoalescedSeek()
            return@onPreviewKeyEvent true
        }
    }

    if (isDown) {
        uiState.bumpOsdTimer()

        if (!state.isTvDevice && ev.key == Key.F && !ev.isCtrlPressed && !ev.isAltPressed && !ev.isMetaPressed) {
            if (ev.isShiftPressed) {
                if (sp.isLiveStream) {
                    if (repeatCount == 0) onExecuteRemoteAction(RemoteKeyAction.ALTERNATE_FEEDS, RemoteKeyAction.NONE)
                    return@onPreviewKeyEvent true
                }
            } else if (toggleFullscreen != null) {
                if (repeatCount == 0) toggleFullscreen()
                return@onPreviewKeyEvent true
            }
        }

        when {
            ev.isMediaPlayPauseKey() -> {
                if (repeatCount == 0) viewModel.togglePauseSinglePlayer()
                uiState.showOsd = true
                return@onPreviewKeyEvent true
            }
            ev.isMediaPlayKey() -> {
                viewModel.resumeSinglePlayerIfPaused()
                uiState.showOsd = true
                return@onPreviewKeyEvent true
            }
            ev.isMediaPauseKey() -> {
                viewModel.pauseSinglePlayerIfPlaying()
                uiState.showOsd = true
                return@onPreviewKeyEvent true
            }
            ev.isMediaFastForwardKey() -> {
                if (canSeekInPlayer(
                        isLiveStream = sp.isLiveStream,
                        isSeekable = sp.isSeekable,
                        liveTimeshiftSec = state.liveTimeshiftSec,
                        isCastConnected = state.cast.isConnected,
                        allowsCastSeeking = state.cast.allowsCastSeeking,
                    )
                ) {
                    onStepCoalescedSeek(15_000L, repeatCount > 0)
                    uiState.showOsd = true
                    return@onPreviewKeyEvent true
                }
            }
            ev.isMediaRewindKey() -> {
                if (canSeekInPlayer(
                        isLiveStream = sp.isLiveStream,
                        isSeekable = sp.isSeekable,
                        liveTimeshiftSec = state.liveTimeshiftSec,
                        isCastConnected = state.cast.isConnected,
                        allowsCastSeeking = state.cast.allowsCastSeeking,
                    )
                ) {
                    onStepCoalescedSeek(-15_000L, repeatCount > 0)
                } else if (!state.cast.isConnected || state.cast.isLive) {
                    viewModel.showToast(liveRewindUnavailable)
                }
                uiState.showOsd = true
                return@onPreviewKeyEvent true
            }
            sp.isLiveStream && ev.isChannelUpKey() -> {
                viewModel.zapChannel(1)
                uiState.showOsd = true
                return@onPreviewKeyEvent true
            }
            sp.isLiveStream && ev.isChannelDownKey() -> {
                viewModel.zapChannel(-1)
                uiState.showOsd = true
                return@onPreviewKeyEvent true
            }
            ev.isCaptionsKey() -> {
                // U03: Guard local subtitle picker while casting so receiver state never desyncs.
                if (state.cast.isConnected || isCasting) {
                    return@onPreviewKeyEvent true
                }
                viewModel.refreshTrackOptions(0)
                uiState.trackPickerMode = TrackPickerMode.CAPTIONS
                return@onPreviewKeyEvent true
            }
            ev.isGuideKey() -> {
                if (repeatCount == 0) {
                    if (sp.isLiveStream) {
                        uiState.showMiniGuide = true
                    } else {
                        viewModel.closeSinglePlayer()
                        viewModel.selectSection(NavSection.TV_GUIDE)
                    }
                }
                return@onPreviewKeyEvent true
            }
            ev.isTvKey() -> {
                if (repeatCount == 0) {
                    viewModel.closeSinglePlayer()
                    viewModel.selectSection(NavSection.TV_GUIDE)
                }
                return@onPreviewKeyEvent true
            }
            ev.isProgRedKey() -> {
                if (repeatCount == 0) {
                    onExecuteRemoteAction(state.remoteKeyBindings.red, RemoteKeyAction.RECORD)
                }
                return@onPreviewKeyEvent true
            }
            ev.isProgGreenKey() -> {
                if (repeatCount == 0) {
                    onExecuteRemoteAction(state.remoteKeyBindings.green, RemoteKeyAction.AUDIO_CAPTIONS)
                }
                return@onPreviewKeyEvent true
            }
            ev.isProgYellowKey() -> {
                if (repeatCount == 0) {
                    onExecuteRemoteAction(state.remoteKeyBindings.yellow, RemoteKeyAction.MULTI_VIEW)
                }
                return@onPreviewKeyEvent true
            }
            ev.isProgBlueKey() -> {
                if (repeatCount == 0) {
                    onExecuteRemoteAction(state.remoteKeyBindings.blue, RemoteKeyAction.STATS_FOR_NERDS)
                }
                return@onPreviewKeyEvent true
            }
            ev.isInfoKey() || ev.isMenuKey() -> {
                uiState.osdOpenedByZap = false
                uiState.showOsd = true
                return@onPreviewKeyEvent true
            }
        }

        // Desktop shortcuts remain available over transport chrome. Dialogs have already consumed
        // their own input, and the exclusive controls retain their directional keys.
        if (!sessionState.showEdgeSubtitleSyncBar && !recoveryVisible && !showUpNextCard &&
            !ev.isCtrlPressed && !ev.isAltPressed && !ev.isMetaPressed
        ) {
            when {
                !state.isTvDevice && ev.isGKey() && repeatCount == 0 -> {
                    if (sp.isLiveStream) {
                        uiState.showMiniGuide = true
                    } else {
                        viewModel.closeSinglePlayer()
                        viewModel.selectSection(NavSection.TV_GUIDE)
                    }
                    return@onPreviewKeyEvent true
                }
                !state.isTvDevice && ev.isMKey() && repeatCount == 0 && desktopMuteToggle != null -> {
                    desktopMuteToggle()
                    uiState.showOsd = true
                    return@onPreviewKeyEvent true
                }
                !state.isTvDevice && sp.isLiveStream && (ev.isPageUpKey() || ev.isPlusKey()) -> {
                    viewModel.zapChannel(1)
                    uiState.showOsd = true
                    return@onPreviewKeyEvent true
                }
                !state.isTvDevice && sp.isLiveStream && (ev.isPageDownKey() || ev.isMinusKey()) -> {
                    viewModel.zapChannel(-1)
                    uiState.showOsd = true
                    return@onPreviewKeyEvent true
                }
            }
        }

        // P0-02 + M258 + UI-09: Yield D-pad/Enter to Cast remote controls while casting; keep D-pad
        // Up/Down/Left/Right working while the auto-focused Skip Intro/Credits pill is shown with OSD hidden.
        if (!isCasting && !hasModalOpen && !sessionState.showEdgeSubtitleSyncBar && !recoveryVisible && !showUpNextCard && (!uiState.showOsd || uiState.osdOpenedByZap)) {
            when {
                ev.isDpadUpKey() -> {
                    if (sp.isLiveStream) {
                        uiState.osdOpenedByZap = true
                        uiState.showOsd = true
                        viewModel.zapChannel(1)
                    } else {
                        uiState.osdOpenedByZap = false
                        uiState.showOsd = true
                    }
                    return@onPreviewKeyEvent true
                }
                ev.isDpadDownKey() -> {
                    if (sp.isLiveStream) {
                        uiState.osdOpenedByZap = true
                        uiState.showOsd = true
                        viewModel.zapChannel(-1)
                    } else {
                        uiState.osdOpenedByZap = false
                        uiState.showOsd = true
                    }
                    return@onPreviewKeyEvent true
                }
                ev.isDpadLeftKey() -> {
                    if (uiState.osdOpenedByZap) {
                        uiState.osdOpenedByZap = false
                        return@onPreviewKeyEvent true
                    }
                    if (!sp.isLiveStream) {
                        if (!sp.isSeekable) {
                            uiState.showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        sessionState.markSubtitleSeekDiscontinuity()
                        viewModel.seekRelativeSinglePlayer(-15_000L)
                        uiState.lastTapSeekLabel = seekMinus15Label
                        uiState.showOsd = true
                    } else if (isRtl) {
                        uiState.showMiniGuide = true
                    } else {
                        uiState.showRecentStrip = true
                    }
                    return@onPreviewKeyEvent true
                }
                ev.isDpadRightKey() -> {
                    if (uiState.osdOpenedByZap) {
                        uiState.osdOpenedByZap = false
                        return@onPreviewKeyEvent true
                    }
                    if (!sp.isLiveStream) {
                        if (!sp.isSeekable) {
                            uiState.showOsd = true
                            return@onPreviewKeyEvent true
                        }
                        sessionState.markSubtitleSeekDiscontinuity()
                        viewModel.seekRelativeSinglePlayer(15_000L)
                        uiState.lastTapSeekLabel = seekPlus15Label
                        uiState.showOsd = true
                    } else if (!isRtl) {
                        uiState.showMiniGuide = true
                    } else {
                        uiState.showRecentStrip = true
                    }
                    return@onPreviewKeyEvent true
                }
                confirmKey && !sessionState.isSkipSegmentFocused -> {
                    if (uiState.osdOpenedByZap) {
                        uiState.osdOpenedByZap = false
                        return@onPreviewKeyEvent true
                    }
                    if (repeatCount == 0) {
                        flags.okPressArmed = true
                        flags.okLongPressFired = false
                        flags.okLongPressJob?.cancel()
                        flags.okLongPressJob = scope.launch {
                            delay(550L)
                            if (flags.okPressArmed && !flags.okLongPressFired && !isCasting && !hasModalOpen && !sessionState.showEdgeSubtitleSyncBar &&
                                !recoveryVisible && !uiState.touchLocked && !state.isInPictureInPictureMode &&
                                !sessionState.isSkipSegmentFocused && (!uiState.showOsd || uiState.osdOpenedByZap)
                            ) {
                                flags.okLongPressFired = true
                                flags.consumeNextConfirmUp = true
                                flags.okPressArmed = false
                                onExecuteRemoteAction(state.remoteKeyBindings.okLongPress, RemoteKeyAction.LAST_CHANNEL)
                            }
                        }
                    } else if (flags.okPressArmed && !flags.okLongPressFired &&
                        (ev.dialbirdIsLongPress || repeatCount >= 4)
                    ) {
                        flags.okLongPressJob?.cancel()
                        flags.okLongPressJob = null
                        flags.okLongPressFired = true
                        flags.consumeNextConfirmUp = true
                        flags.okPressArmed = false
                        onExecuteRemoteAction(state.remoteKeyBindings.okLongPress, RemoteKeyAction.LAST_CHANNEL)
                    }
                    return@onPreviewKeyEvent true
                }
            }
        }
    } else if (isUp && confirmKey) {
        flags.okLongPressJob?.cancel()
        flags.okLongPressJob = null
        if (!isCasting && !hasModalOpen && !sessionState.showEdgeSubtitleSyncBar && !uiState.showOsd && !recoveryVisible && !showUpNextCard && !sessionState.isSkipSegmentFocused) {
            val shouldToggleOsd = flags.okPressArmed && !flags.okLongPressFired && !isCanceled
            flags.okPressArmed = false
            flags.okLongPressFired = false
            if (shouldToggleOsd) {
                uiState.showOsd = true
                uiState.bumpOsdTimer()
            }
            return@onPreviewKeyEvent true
        }
        flags.okPressArmed = false
        flags.okLongPressFired = false
    }
    false
}

internal fun Modifier.playerGestureSurface(
    blockedByAction: Boolean,
    viewModel: DialbirdStore,
    state: MainUiState,
    sp: ActivePlaybackState,
    flags: PlayerInteractionFlags,
    uiState: PlayerScreenUiState,
    sessionState: PlayerSessionUiState,
    progressState: PlayerProgressState,
    gestureHudRequests: Channel<Triple<Boolean, Int, Float>>,
    platformUi: PlatformUiBridge,
    playbackSessionKey: String,
    isCasting: Boolean,
    isMobileTouch: Boolean,
    hasModalOpen: Boolean,
    seekMinus15Label: String,
    seekPlus15Label: String,
    toggleFullscreen: (() -> Unit)?,
): Modifier = if (blockedByAction) this else this
    .pointerInput(state.isInPictureInPictureMode, isCasting, sp.isLiveStream, sp.isSeekable, state.liveTimeshiftSec, hasModalOpen, uiState.touchLocked, playbackSessionKey) {
        if (state.isInPictureInPictureMode || isCasting) return@pointerInput
        if (uiState.touchLocked) {
            // UI-P1-12: Tap anywhere while touch-locked to briefly reveal Unlock button.
            detectTapGestures(
                onTap = { uiState.revealTouchUnlockButton() },
            )
            return@pointerInput
        }
        val canDoubleTapSeek = canSeekInPlayer(
            isLiveStream = sp.isLiveStream,
            isSeekable = sp.isSeekable,
            liveTimeshiftSec = state.liveTimeshiftSec,
            isCastConnected = state.cast.isConnected,
            allowsCastSeeking = state.cast.allowsCastSeeking,
        )
        if (hasModalOpen) {
            // Wait for a potential second tap before dismissing. Neither tap may reach the media.
            fun dismissStrip() {
                if (uiState.showRecentStrip) uiState.showRecentStrip = false
                else if (uiState.showMiniGuide) uiState.showMiniGuide = false
            }
            detectTapGestures(onTap = { dismissStrip() }, onDoubleTap = { dismissStrip() })
            return@pointerInput
        }
        if (!canDoubleTapSeek) {
            detectTapGestures(
                onTap = {
                    when {
                        uiState.showRecentStrip -> uiState.showRecentStrip = false
                        uiState.showMiniGuide -> uiState.showMiniGuide = false
                        else -> {
                            uiState.showOsd = !uiState.showOsd
                            uiState.bumpOsdTimer()
                        }
                    }
                },
                onDoubleTap = toggleFullscreen?.let { toggle ->
                    { _ -> toggle() }
                },
            )
        } else {
            detectTapGestures(
                onTap = {
                    when {
                        uiState.showRecentStrip -> uiState.showRecentStrip = false
                        uiState.showMiniGuide -> uiState.showMiniGuide = false
                        else -> {
                            uiState.showOsd = !uiState.showOsd
                            uiState.bumpOsdTimer()
                        }
                    }
                },
                onDoubleTap = { offset ->
                    if (size.width > 0) {
                        if (offset.x < size.width * 0.4f) {
                            sessionState.markSubtitleSeekDiscontinuity()
                            viewModel.seekRelativeSinglePlayer(-15_000L)
                            uiState.lastTapSeekLabel = seekMinus15Label
                            uiState.showOsd = true
                            uiState.bumpOsdTimer()
                        } else if (offset.x > size.width * 0.6f) {
                            sessionState.markSubtitleSeekDiscontinuity()
                            viewModel.seekRelativeSinglePlayer(15_000L)
                            uiState.lastTapSeekLabel = seekPlus15Label
                            uiState.showOsd = true
                            uiState.bumpOsdTimer()
                        } else if (toggleFullscreen != null) {
                            toggleFullscreen()
                        } else {
                            viewModel.togglePauseSinglePlayer()
                            uiState.showOsd = true
                            uiState.bumpOsdTimer()
                        }
                    }
                },
            )
        }
    }
    .pointerInput(uiState) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press) uiState.bumpOsdTimer()
            }
        }
    }
    .pointerInput(state.isTvDevice, state.isInPictureInPictureMode, isCasting, hasModalOpen, uiState.touchLocked) {
        if (state.isTvDevice || PlatformSystemInfo.sdkInt != 0 || state.isInPictureInPictureMode || isCasting || hasModalOpen || uiState.touchLocked) {
            return@pointerInput
        }
        var lastPos: Offset? = null
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Move ||
                    event.type == PointerEventType.Enter
                ) {
                    val pos = event.changes.firstOrNull()?.position
                    if (pos != null && pos != lastPos) {
                        lastPos = pos
                        if (!uiState.showOsd || uiState.osdOpenedByZap) {
                            uiState.osdRevealedByPointer = true
                            uiState.osdOpenedByZap = false
                            uiState.showOsd = true
                        }
                        uiState.bumpOsdTimer()
                    }
                }
            }
        }
    }
    .pointerInput(isMobileTouch, state.isInPictureInPictureMode, isCasting, hasModalOpen, uiState.touchLocked, platformUi) {
        if (!isMobileTouch || state.isInPictureInPictureMode || isCasting || hasModalOpen || uiState.touchLocked) return@pointerInput
        val edgeGuardPx = 24.dp.toPx()
        var verticalGestureActive = false
        var isBrightnessSide = true
        var dragFraction = 0.5f
        var lastHudPercent = -1
        detectVerticalDragGestures(
            onDragStart = { startOffset ->
                val withinVerticalBounds = startOffset.y >= edgeGuardPx && startOffset.y <= (size.height - edgeGuardPx)
                verticalGestureActive = withinVerticalBounds && size.height > 0 && size.width > 0
                if (!verticalGestureActive) return@detectVerticalDragGestures
                lastHudPercent = -1
                isBrightnessSide = startOffset.x < size.width / 2f
                dragFraction = if (isBrightnessSide) {
                    platformUi.getScreenBrightnessFraction().coerceIn(0.02f, 1f)
                } else {
                    platformUi.getMediaVolumeFraction().coerceIn(0f, 1f)
                }
            },
            onVerticalDrag = { _, dragAmount ->
                if (!verticalGestureActive) return@detectVerticalDragGestures
                val span = (size.height * 0.65f).coerceAtLeast(120f)
                val delta = -dragAmount / span
                if (isBrightnessSide) {
                    dragFraction = (dragFraction + delta).coerceIn(0.02f, 1f)
                    flags.brightnessAdjustedByGesture = true
                    platformUi.setScreenBrightnessFraction(dragFraction)
                    val pct = (dragFraction * 100f).roundToInt().coerceIn(0, 100)
                    if (pct != lastHudPercent) {
                        lastHudPercent = pct
                        gestureHudRequests.trySend(Triple(true, pct, dragFraction))
                    }
                } else {
                    dragFraction = (dragFraction + delta).coerceIn(0f, 1f)
                    platformUi.setMediaVolumeFraction(dragFraction)
                    val pct = (dragFraction * 100f).roundToInt().coerceIn(0, 100)
                    if (pct != lastHudPercent) {
                        lastHudPercent = pct
                        gestureHudRequests.trySend(Triple(false, pct, dragFraction))
                    }
                }
            },
            onDragEnd = { verticalGestureActive = false },
            onDragCancel = { verticalGestureActive = false },
        )
    }
    .pointerInput(isMobileTouch, state.isInPictureInPictureMode, isCasting, hasModalOpen, uiState.touchLocked, sp.isLiveStream, sp.isSeekable, playbackSessionKey) {
        if (!isMobileTouch || state.isInPictureInPictureMode || isCasting || hasModalOpen || uiState.touchLocked) return@pointerInput
        if (sp.isLiveStream || !sp.isSeekable) return@pointerInput
        val edgeGuardPx = 24.dp.toPx()
        var horizontalGestureActive = false
        var basePosMs = 0L
        var totalDragPx = 0f
        detectHorizontalDragGestures(
            onDragStart = { startOffset ->
                val withinHorizontalBounds = startOffset.x >= edgeGuardPx && startOffset.x <= (size.width - edgeGuardPx)
                if (!withinHorizontalBounds || size.width <= 0) {
                    horizontalGestureActive = false
                    return@detectHorizontalDragGestures
                }
                val slotHandle = if (viewModel.playbackEngine.hasSlot(0)) viewModel.playbackEngine.acquireSlot(0) else null
                val dur = viewModel.playerTitleDuration(slotHandle?.durationMs()?.takeIf { it > 0L } ?: progressState.durationMs)
                if (dur <= 0L) {
                    horizontalGestureActive = false
                    return@detectHorizontalDragGestures
                }
                progressState.durationMs = dur
                basePosMs = (slotHandle?.currentPositionMs()?.let(viewModel::playerTitlePosition) ?: progressState.positionMs).coerceAtLeast(0L)
                totalDragPx = 0f
                sessionState.horizontalSeekDeltaMs = 0L
                sessionState.horizontalSeekPreviewMs = null
                horizontalGestureActive = true
            },
            onHorizontalDrag = { _, dragAmount ->
                if (!horizontalGestureActive) return@detectHorizontalDragGestures
                val dur = progressState.durationMs
                if (dur <= 0L) return@detectHorizontalDragGestures
                totalDragPx += dragAmount
                val widthPx = size.width.coerceAtLeast(1)
                val deltaMs = ((totalDragPx / widthPx.toFloat()) * minOf(dur.toFloat(), 180_000f)).toLong()
                val target = (basePosMs + deltaMs).coerceIn(0L, dur)
                val signedDelta = target - basePosMs
                sessionState.horizontalSeekDeltaMs = signedDelta
                if (signedDelta != 0L) {
                    sessionState.horizontalSeekPreviewMs = target
                }
            },
            onDragEnd = {
                val wasActive = horizontalGestureActive
                val dur = progressState.durationMs
                val signedDelta = sessionState.horizontalSeekDeltaMs
                val target = sessionState.horizontalSeekPreviewMs
                horizontalGestureActive = false
                sessionState.horizontalSeekPreviewMs = null
                sessionState.horizontalSeekDeltaMs = 0L
                if (wasActive && dur > 0L && signedDelta != 0L && target != null) {
                    sessionState.markSubtitleSeekDiscontinuity()
                    viewModel.seekToSinglePlayer(target)
                    uiState.showOsd = true
                    uiState.bumpOsdTimer()
                }
            },
            onDragCancel = {
                horizontalGestureActive = false
                sessionState.horizontalSeekPreviewMs = null
                sessionState.horizontalSeekDeltaMs = 0L
            },
        )
    }
