package com.dialbird.app

import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.PictureInPictureUiState
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Rational
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.AndroidSavedRecordingPlayer
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.recording.allowsSavedRecordingPip
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Manages handheld Picture-in-Picture parameters/actions and Android 12–16 compliant background
 * live-audio foreground service handoff (pre-promoting in `onUserLeaveHint`/`onPause` rather than
 * waiting until `onStop`, APP-P1-8, APP-P3-1).
 */
internal class PipWindowController(
    private val activity: AppCompatActivity,
    private val viewModel: MainViewModel,
    private val isTvDevice: Boolean,
    private val hasPipFeature: Boolean,
    private val onBackgroundAudioStopped: () -> Unit = {},
) {
    private data class SavedPipSignal(
        val isPlaying: Boolean,
        val playWhenReady: Boolean,
        val hasError: Boolean,
        val isEnded: Boolean,
        val displayAspectRatio: Float?,
        val activeProfileId: String,
        val allowsSavedPip: Boolean,
    )

    private var pipReceiverRegistered = false
    private var bgAudioReceiverRegistered = false
    private var dismissedFromPip = false
    private var automaticEntryArmed = false
    private var manualEntryAccepted = false
    private var videoBounds: Rect? = null
    private var lastFullWindowBounds: Rect? = null
    private var pendingBgAudioAttemptId: Long = 0L
    internal var lastAppliedPipParams: PictureInPictureParams? = null
        private set
    internal var lastAppliedSourceRectHint: Rect? = null
        private set
    private var savedPlayer: PlatformSavedRecordingPlayer? = null
    private var savedOwnerId: String? = null
    private var savedPlayerObserverJob: Job? = null

    fun setSavedPlayer(player: PlatformSavedRecordingPlayer, attached: Boolean) {
        if (attached) {
            savedPlayer = player
            savedOwnerId = viewModel.uiState.value.activeProfile.id
            savedPlayerObserverJob?.cancel()
            val aspectFlow = (player as? AndroidSavedRecordingPlayer)?.videoAspectRatioFlow
                ?: flowOf(player.displayAspectRatio)
            val profileGateFlow = viewModel.uiState
                .map { it.activeProfile.id to it.allowsSavedRecordingPip() }
                .distinctUntilChanged()
            savedPlayerObserverJob = activity.lifecycleScope.launch {
                combine(player.state, aspectFlow, profileGateFlow) { playback, aspect, (profileId, allowsPip) ->
                    SavedPipSignal(
                        isPlaying = playback.isPlaying,
                        playWhenReady = playback.playWhenReady,
                        hasError = playback.hasError,
                        isEnded = playback.isEnded,
                        displayAspectRatio = aspect ?: player.displayAspectRatio,
                        activeProfileId = profileId,
                        allowsSavedPip = allowsPip,
                    )
                }
                    .distinctUntilChanged()
                    .collect {
                        if (savedPlayer === player) {
                            updatePipParams()
                        }
                    }
            }
        } else if (savedPlayer === player) {
            savedPlayerObserverJob?.cancel()
            savedPlayerObserverJob = null
            savedPlayer = null
            savedOwnerId = null
        } else return
        updatePipParams()
    }

    private fun canUseSavedPlayer(): Boolean {
        val current = savedPlayer?.state?.value ?: return false
        val state = viewModel.uiState.value
        return !current.hasError && !current.isEnded &&
            savedOwnerId == state.activeProfile.id && state.allowsSavedRecordingPip()
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // A RemoteAction can outlive the recording dialog. Never forward it to live TV.
            when (intent?.action) {
                ACTION_PIP_TOGGLE_PAUSE -> {
                    if (savedPlayer != null) return
                    viewModel.togglePauseSinglePlayer()
                }
                ACTION_PIP_TOGGLE_SAVED -> {
                    val saved = savedPlayer ?: return
                    if (!canUseSavedPlayer()) return
                    saved.setPlayWhenReady(!saved.state.value.playWhenReady)
                }
                else -> return
            }
            updatePipParams()
        }
    }

    private val bgAudioActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                MediaPlaybackService.ACTION_TOGGLE_PAUSE -> {
                    viewModel.toggleBackgroundLiveAudioPause()
                    val sp = viewModel.uiState.value.singlePlayer
                    if (MediaPlaybackService.isRunning) {
                        MediaPlaybackService.update(
                            context = activity,
                            title = sp.title,
                            subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                        )
                    }
                }
                MediaPlaybackService.ACTION_STOP -> {
                    viewModel.stopBackgroundLiveAudio()
                    pendingBgAudioAttemptId = 0L
                    MediaPlaybackService.stop(activity)
                    onBackgroundAudioStopped()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    // Pre-promote while a visible PiP or split-screen window is still STARTED,
                    // before onStop() transitions the process out of foreground on API 31–36.
                    // Never start FGS from a stopped activity or when MediaPlaybackService is already running (REG-03).
                    if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                        !MediaPlaybackService.isRunning
                    ) {
                        maybePrePromoteBackgroundAudio(screenOffOverride = true)
                    }
                }
            }
        }
    }

    fun isPipEnabledForCurrentDevice(): Boolean =
        PlayQualityPolicies.isPipAllowedForDevice(
            isTvDevice = isTvDevice,
            hasPipFeature = hasPipFeature,
        )

    fun registerReceivers() {
        if (hasPipFeature && !pipReceiverRegistered) {
            ContextCompat.registerReceiver(
                activity,
                pipActionReceiver,
                IntentFilter(ACTION_PIP_TOGGLE_PAUSE).apply { addAction(ACTION_PIP_TOGGLE_SAVED) },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pipReceiverRegistered = true
        }
        if (!isTvDevice && !bgAudioReceiverRegistered) {
            val bgFilter = IntentFilter().apply {
                addAction(MediaPlaybackService.ACTION_TOGGLE_PAUSE)
                addAction(MediaPlaybackService.ACTION_STOP)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                activity,
                bgAudioActionReceiver,
                bgFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            bgAudioReceiverRegistered = true
        }
    }

    fun unregisterReceiversAndCleanupOnDestroy() {
        savedPlayerObserverJob?.cancel()
        savedPlayerObserverJob = null
        savedPlayer = null
        savedOwnerId = null
        if (pipReceiverRegistered) {
            runCatching { activity.unregisterReceiver(pipActionReceiver) }
            pipReceiverRegistered = false
        }
        if (bgAudioReceiverRegistered) {
            runCatching { activity.unregisterReceiver(bgAudioActionReceiver) }
            bgAudioReceiverRegistered = false
        }
        pendingBgAudioAttemptId = 0L
        if (!activity.isChangingConfigurations && activity.isFinishing) {
            MediaPlaybackService.stop(activity)
        }
    }

    fun onStart() {
        dismissedFromPip = false
        pendingBgAudioAttemptId = 0L
        if (!isTvDevice) {
            MediaPlaybackService.stop(activity)
        }
    }

    fun onResume() {
        manualEntryAccepted = false
        dismissedFromPip = false
        if (pendingBgAudioAttemptId > 0L) {
            pendingBgAudioAttemptId = 0L
            if (!isTvDevice) {
                MediaPlaybackService.stop(activity)
            }
        }
        viewModel.setInPictureInPictureMode(activity.isInPictureInPictureMode)
    }

    fun onPause() {
        maybePrePromoteBackgroundAudio(fromUserLeaveHint = false)
    }

    fun onUserLeaveHint() {
        if (viewModel.uiState.value.cast.isConnectingOrConnected) return
        val pipEnabled = isPipEnabledForCurrentDevice()
        // P2-PAR-02: Do not relock parental controls on arbitrary in-app chooser/permission leaves;
        // enterPip() and onPictureInPictureModeChanged(true) / onBackgroundStop handle relocking cleanly.
        if (pipEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val sp = viewModel.uiState.value.singlePlayer
            val entering = if (savedPlayer != null) {
                canUseSavedPlayer() && savedPlayer?.state?.value?.isPlaying == true
            } else sp.isSinglePlayerOpen && !sp.isPaused
            if (entering) {
                enterPip()
                return
            }
        }
        maybePrePromoteBackgroundAudio(fromUserLeaveHint = true)
    }

    private fun maybePrePromoteBackgroundAudio(
        fromUserLeaveHint: Boolean = false,
        screenOffOverride: Boolean = false,
    ) {
        val screenOff = screenOffOverride ||
            activity.getSystemService(android.os.PowerManager::class.java)?.isInteractive == false
        val shouldPrePromote = shouldPrePromoteBackgroundAudio(
            isChangingConfigurations = activity.isChangingConfigurations,
            isTvDevice = isTvDevice,
            // API 35 can announce the transition before the Activity flag changes.
            isInPictureInPictureMode = activity.isInPictureInPictureMode || viewModel.uiState.value.isInPictureInPictureMode,
            dismissedFromPip = dismissedFromPip,
            alreadyPromotedAttemptId = pendingBgAudioAttemptId,
            shouldContinueBackgroundLiveAudio = viewModel.shouldContinueBackgroundLiveAudio(),
            isInMultiWindowMode = activity.isInMultiWindowMode,
            screenOff = screenOff,
            fromUserLeaveHint = fromUserLeaveHint,
        )
        if (!shouldPrePromote || (!screenOff && awaitingPipEntry())) return
        val sp = viewModel.uiState.value.singlePlayer
        val attemptId = MediaPlaybackService.startTracked(
            context = activity,
            title = sp.title,
            subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
        )
        if (attemptId > 0L) {
            pendingBgAudioAttemptId = attemptId
        }
    }

    private fun awaitingPipEntry(): Boolean {
        if (manualEntryAccepted) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !automaticEntryArmed ||
            activity.isFinishing || savedPlayer != null
        ) return false
        // setPictureInPictureParams can succeed even when PiP was disabled in Settings.
        // Do not defer a real audio handoff if the system cannot honor auto-entry.
        val ops = activity.getSystemService(AppOpsManager::class.java) ?: return false
        val allowed = try {
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
                android.os.Process.myUid(),
                activity.packageName,
            ) == AppOpsManager.MODE_ALLOWED
        } catch (_: SecurityException) {
            false
        }
        return shouldDeferForPip(
            sdk = Build.VERSION.SDK_INT,
            automaticEntryArmed = automaticEntryArmed,
            stillEligible = canAutoEnter(),
            pipAllowedBySystem = allowed,
            interactive = activity.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true,
        )
    }

    fun onStop(): Boolean {
        manualEntryAccepted = false
        if (activity.isChangingConfigurations) return false
        // A visible PiP activity remains STARTED. Stop also covers an obscured or dismissed PiP.
        val screenOff = activity.getSystemService(android.os.PowerManager::class.java)?.isInteractive == false
        // Recheck the real window state even if a configured entry was cancelled.
        val keepBgAudio = shouldKeepLiveAudioAtStop(
            isTvDevice = isTvDevice,
            isInPip = activity.isInPictureInPictureMode,
            dismissedFromPip = dismissedFromPip,
            screenOff = screenOff,
            eligible = viewModel.shouldContinueBackgroundLiveAudio(),
        )
        if (keepBgAudio) {
            val prePromoted = pendingBgAudioAttemptId
            pendingBgAudioAttemptId = 0L
            val attemptId = if (prePromoted > 0L) {
                prePromoted
            } else {
                val sp = viewModel.uiState.value.singlePlayer
                MediaPlaybackService.startTracked(
                    context = activity,
                    title = sp.title,
                    subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                )
            }
            val usable = MediaPlaybackService.usableAttempt(attemptId)
            val keptAlive = usable > 0L
            viewModel.onBackgroundStop(keepLiveAudioAlive = keptAlive, bgHandoffAttemptId = usable)
            return keptAlive
        } else {
            pendingBgAudioAttemptId = 0L
            if (!isTvDevice) {
                MediaPlaybackService.stop(activity)
            }
            viewModel.onBackgroundStop(keepLiveAudioAlive = false)
            return false
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        if (Build.VERSION.SDK_INT >= 35) {
            viewModel.setInPictureInPictureMode(pipState.isTransitioningToPip || activity.isInPictureInPictureMode)
        }
    }

    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, @Suppress("UNUSED_PARAMETER") newConfig: Configuration) {
        manualEntryAccepted = false
        if (isInPictureInPictureMode) {
            dismissedFromPip = false
            if (pendingBgAudioAttemptId > 0L) {
                pendingBgAudioAttemptId = 0L
                if (!isTvDevice) {
                    MediaPlaybackService.stop(activity)
                }
            }
        } else if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            dismissedFromPip = true
        }
        viewModel.setInPictureInPictureMode(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            // Re-push params after exiting PiP so any bounds cleared during PiP replace
            // AOSP's sticky mSourceRectHint using full window bounds (copyOnlySet ignores null).
            updatePipParams()
        }
    }

    fun onVideoBoundsChanged(bounds: Rect?) {
        // Never use the shrinking PiP window as the animation source. Disposal must
        // still invalidate the old player bounds even while the transition is in flight.
        if (bounds != null && (activity.isInPictureInPictureMode || viewModel.uiState.value.isInPictureInPictureMode)) return
        if (videoBounds != bounds) {
            videoBounds = bounds?.let { Rect(it) }
            if (isPipEnabledForCurrentDevice()) {
                updatePipParams()
            }
        }
    }

    private fun canAutoEnter(): Boolean {
        val recording = savedPlayer?.state?.value
        if (recording != null) return canUseSavedPlayer() && recording.isPlaying
        val sp = viewModel.uiState.value.singlePlayer
        return sp.isSinglePlayerOpen && !sp.isPaused && viewModel.playbackActive.value &&
            viewModel.canEnterPictureInPicture()
    }

    private fun fullWindowBounds(): Rect? {
        if (!activity.isInPictureInPictureMode) {
            val rect = Rect()
            val decor = activity.window?.decorView
            if (decor != null && decor.getGlobalVisibleRect(rect) && !rect.isEmpty) {
                lastFullWindowBounds = Rect(rect)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = activity.windowManager.currentWindowMetrics.bounds
                if (!metrics.isEmpty) {
                    lastFullWindowBounds = Rect(metrics)
                }
            }
        }
        return lastFullWindowBounds?.takeIf { !it.isEmpty }?.let(::Rect)
    }

    private fun buildPipParams(autoEnter: Boolean): Pair<PictureInPictureParams, Rect?>? {
        if (!isPipEnabledForCurrentDevice()) return null
        val sp = viewModel.uiState.value.singlePlayer
        val recording = savedPlayer?.state?.value
        val activeVideoBounds = videoBounds?.takeIf { recording == null && !it.isEmpty }
        val (numerator, denominator) = if (recording != null) {
            pipAspectRatio(VideoAspectMode.FIT, savedPlayer?.displayAspectRatio ?: 0f, 0, 0, 0, 0)
        } else pipAspectRatio(
            sp.aspectMode, sp.displayAspectRatio, sp.decodedWidth, sp.decodedHeight,
            activeVideoBounds?.width() ?: 0, activeVideoBounds?.height() ?: 0,
        )
        val ratio = Rational(numerator, denominator)
        val toggleIntent = PendingIntent.getBroadcast(
            activity,
            if (recording == null) 101 else 102,
            Intent(if (recording == null) ACTION_PIP_TOGGLE_PAUSE else ACTION_PIP_TOGGLE_SAVED)
                .setPackage(activity.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val paused = recording?.let { !it.playWhenReady } ?: sp.isPaused
        val iconRes = if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val label = activity.getString(if (paused) R.string.common_resume else R.string.common_pause)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .setActions(listOf(RemoteAction(Icon.createWithResource(activity, iconRes), label, label, toggleIntent)))
        // AOSP PictureInPictureParams.copyOnlySet() ignores null/empty mSourceRectHint and keeps
        // the prior hint; supply non-empty full window bounds when no live video rect applies.
        val fullBounds = fullWindowBounds()
        val useVideo = shouldUseVideoSourceRect(
            isRecordingActive = recording != null,
            videoWidth = activeVideoBounds?.width() ?: 0,
            videoHeight = activeVideoBounds?.height() ?: 0,
        )
        val sourceRect = if (useVideo) activeVideoBounds else fullBounds
        builder.setSourceRectHint(sourceRect)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build() to sourceRect?.let(::Rect)
    }

    fun updatePipParams() {
        if (!hasPipFeature) return
        if (isPipEnabledForCurrentDevice()) {
            val autoEnter = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canAutoEnter()
            val (params, sourceRect) = buildPipParams(autoEnter) ?: return
            val applied = runCatching { activity.setPictureInPictureParams(params) }.isSuccess
            if (applied) {
                lastAppliedPipParams = params
                lastAppliedSourceRectHint = sourceRect
            }
            automaticEntryArmed = applied && autoEnter
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val fallbackBounds = fullWindowBounds()
                val builder = PictureInPictureParams.Builder().setAutoEnterEnabled(false)
                fallbackBounds?.let { builder.setSourceRectHint(it) }
                val params = builder.build()
                activity.setPictureInPictureParams(params)
                lastAppliedPipParams = params
                lastAppliedSourceRectHint = fallbackBounds?.let(::Rect)
            }
        }
    }

    fun enterPip() {
        if (!isPipEnabledForCurrentDevice()) return
        if (savedPlayer != null) {
            if (!canUseSavedPlayer()) return
        } else if (!viewModel.uiState.value.singlePlayer.isSinglePlayerOpen || !viewModel.canEnterPictureInPicture()) return
        viewModel.relockForPictureInPicture()
        val built = buildPipParams(autoEnter = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canAutoEnter()) ?: return
        val (params, sourceRect) = built
        val accepted = runCatching {
            activity.enterPictureInPictureMode(params)
        }.getOrDefault(false)
        if (accepted) {
            lastAppliedPipParams = params
            lastAppliedSourceRectHint = sourceRect
        }
        manualEntryAccepted = accepted && !activity.isInPictureInPictureMode
    }

    companion object {
        internal const val ACTION_PIP_TOGGLE_PAUSE = "com.dialbird.app.action.PIP_TOGGLE_PAUSE"
        private const val ACTION_PIP_TOGGLE_SAVED = "com.dialbird.app.action.PIP_TOGGLE_SAVED"

        /**
         * Returns true only when live video bounds should be passed as sourceRectHint; otherwise
         * callers supply non-empty full window bounds so AOSP copyOnlySet() replaces stale hints.
         */
        internal fun shouldUseVideoSourceRect(
            isRecordingActive: Boolean,
            videoWidth: Int,
            videoHeight: Int,
        ): Boolean = !isRecordingActive && videoWidth > 0 && videoHeight > 0

        internal fun pipAspectRatio(
            mode: VideoAspectMode,
            displayAspect: Float,
            decodedWidth: Int,
            decodedHeight: Int,
            visibleWidth: Int,
            visibleHeight: Int,
        ): Pair<Int, Int> {
            if (mode == VideoAspectMode.RATIO_16_9) return 16 to 9
            if (mode == VideoAspectMode.RATIO_4_3) return 4 to 3

            val dimensions = when {
                mode == VideoAspectMode.FILL && visibleWidth > 0 && visibleHeight > 0 -> visibleWidth to visibleHeight
                displayAspect.isFinite() && displayAspect > 0f -> {
                    if (displayAspect >= 2.39f) return 239 to 100
                    if (displayAspect <= 1f / 2.39f) return 100 to 239
                    (displayAspect * 100_000).roundToInt() to 100_000
                }
                decodedWidth > 0 && decodedHeight > 0 -> decodedWidth to decodedHeight
                else -> return 16 to 9
            }
            val (width, height) = dimensions
            // Compare integer ratios so rounding near the portrait boundary cannot
            // give PictureInPictureParams an out-of-range aspect.
            if (width * 100L >= height * 239L) return 239 to 100
            if (height * 100L >= width * 239L) return 100 to 239
            var divisor = width
            var rest = height
            while (rest != 0) {
                val remainder = divisor % rest
                divisor = rest
                rest = remainder
            }
            return width / divisor to height / divisor
        }

        internal fun shouldDeferForPip(
            sdk: Int,
            automaticEntryArmed: Boolean,
            stillEligible: Boolean,
            pipAllowedBySystem: Boolean,
            interactive: Boolean,
        ): Boolean = sdk >= Build.VERSION_CODES.S && automaticEntryArmed &&
            stillEligible && pipAllowedBySystem && interactive

        internal fun shouldKeepLiveAudioAtStop(
            isTvDevice: Boolean,
            isInPip: Boolean,
            dismissedFromPip: Boolean,
            screenOff: Boolean,
            eligible: Boolean,
        ): Boolean = !isTvDevice && (screenOff || !isInPip) && !dismissedFromPip && eligible

        internal fun shouldPrePromoteBackgroundAudio(
            isChangingConfigurations: Boolean,
            isTvDevice: Boolean,
            isInPictureInPictureMode: Boolean,
            dismissedFromPip: Boolean,
            alreadyPromotedAttemptId: Long,
            shouldContinueBackgroundLiveAudio: Boolean,
            isInMultiWindowMode: Boolean = false,
            screenOff: Boolean = false,
            fromUserLeaveHint: Boolean = false,
        ): Boolean = !isChangingConfigurations &&
            !isTvDevice &&
            (screenOff || !isInPictureInPictureMode) &&
            (screenOff || fromUserLeaveHint || !isInMultiWindowMode) &&
            !dismissedFromPip &&
            alreadyPromotedAttemptId <= 0L &&
            shouldContinueBackgroundLiveAudio
    }
}
