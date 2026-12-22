package com.dialbird.app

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
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.PlayQualityPolicies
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
) {
    private var pipReceiverRegistered = false
    private var bgAudioReceiverRegistered = false
    private var dismissedFromPip = false
    private var videoBounds: Rect? = null
    private var pendingBgAudioAttemptId: Long = 0L

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PIP_TOGGLE_PAUSE) {
                viewModel.togglePauseSinglePlayer()
                updatePipParams()
            }
        }
    }

    private val bgAudioActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                MediaPlaybackService.ACTION_TOGGLE_PAUSE -> {
                    val isPlaying = viewModel.toggleBackgroundLiveAudioPause()
                    val sp = viewModel.uiState.value.singlePlayer
                    if (MediaPlaybackService.isRunning) {
                        MediaPlaybackService.update(
                            context = activity,
                            title = sp.title,
                            subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                            isPlaying = isPlaying,
                        )
                    }
                }
                MediaPlaybackService.ACTION_STOP -> {
                    viewModel.stopBackgroundLiveAudio()
                    pendingBgAudioAttemptId = 0L
                    MediaPlaybackService.stop(activity)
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
                IntentFilter(ACTION_PIP_TOGGLE_PAUSE),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pipReceiverRegistered = true
            updatePipParams()
        }
        if (!isTvDevice && !bgAudioReceiverRegistered) {
            val bgFilter = IntentFilter().apply {
                addAction(MediaPlaybackService.ACTION_TOGGLE_PAUSE)
                addAction(MediaPlaybackService.ACTION_STOP)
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
        maybePrePromoteBackgroundAudio()
    }

    fun onUserLeaveHint() {
        if (viewModel.uiState.value.cast.isConnectingOrConnected) return
        val pipEnabled = isPipEnabledForCurrentDevice()
        // P2-PAR-02: Do not relock parental controls on arbitrary in-app chooser/permission leaves;
        // enterPip() and onPictureInPictureModeChanged(true) / onBackgroundStop handle relocking cleanly.
        if (pipEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val sp = viewModel.uiState.value.singlePlayer
            if (sp.isSinglePlayerOpen && !sp.isPaused) {
                enterPip()
                return
            }
        }
        maybePrePromoteBackgroundAudio()
    }

    private fun maybePrePromoteBackgroundAudio() {
        val shouldPrePromote = shouldPrePromoteBackgroundAudio(
            isChangingConfigurations = activity.isChangingConfigurations,
            isTvDevice = isTvDevice,
            isInPictureInPictureMode = activity.isInPictureInPictureMode,
            dismissedFromPip = dismissedFromPip,
            alreadyPromotedAttemptId = pendingBgAudioAttemptId,
            shouldContinueBackgroundLiveAudio = viewModel.shouldContinueBackgroundLiveAudio(),
            isInMultiWindowMode = activity.isInMultiWindowMode,
        )
        if (!shouldPrePromote) return
        val sp = viewModel.uiState.value.singlePlayer
        val attemptId = MediaPlaybackService.startTracked(
            context = activity,
            title = sp.title,
            subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
            isPlaying = true,
        )
        if (attemptId > 0L) {
            pendingBgAudioAttemptId = attemptId
        }
    }

    fun onStop() {
        if (activity.isChangingConfigurations) return
        // A visible PiP activity remains STARTED. Stop also covers an obscured or dismissed PiP.
        val screenOff = activity.getSystemService(android.os.PowerManager::class.java)?.isInteractive == false
        val keepBgAudio = !isTvDevice &&
            (screenOff || !activity.isInPictureInPictureMode) &&
            !dismissedFromPip &&
            viewModel.shouldContinueBackgroundLiveAudio()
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
                    isPlaying = true,
                )
            }
            viewModel.onBackgroundStop(keepLiveAudioAlive = attemptId > 0L, bgHandoffAttemptId = attemptId)
        } else {
            pendingBgAudioAttemptId = 0L
            if (!isTvDevice) {
                MediaPlaybackService.stop(activity)
            }
            viewModel.onBackgroundStop(keepLiveAudioAlive = false)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        if (Build.VERSION.SDK_INT >= 35) {
            viewModel.setInPictureInPictureMode(pipState.isTransitioningToPip || activity.isInPictureInPictureMode)
        }
    }

    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, @Suppress("UNUSED_PARAMETER") newConfig: Configuration) {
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
    }

    fun onVideoBoundsChanged(bounds: Rect?) {
        if (!activity.isInPictureInPictureMode &&
            !viewModel.uiState.value.isInPictureInPictureMode &&
            videoBounds != bounds
        ) {
            videoBounds = bounds
            if (isPipEnabledForCurrentDevice()) {
                updatePipParams()
            }
        }
    }

    private fun buildPipParams(): PictureInPictureParams? {
        if (!isPipEnabledForCurrentDevice()) return null
        val sp = viewModel.uiState.value.singlePlayer
        val ratio = when (sp.aspectMode) {
            VideoAspectMode.RATIO_16_9 -> Rational(16, 9)
            VideoAspectMode.RATIO_4_3 -> Rational(4, 3)
            VideoAspectMode.FILL -> {
                val b = videoBounds
                val fillRatio = if (b != null && b.width() > 0 && b.height() > 0) {
                    (b.width().toFloat() / b.height().toFloat()).coerceIn(0.45f, 2.35f)
                } else {
                    sp.displayAspectRatio.coerceIn(0.45f, 2.35f)
                }
                Rational((fillRatio * 1000f).roundToInt().coerceAtLeast(1), 1000)
            }
            VideoAspectMode.FIT -> when {
                sp.displayAspectRatio in 0.45f..2.35f ->
                    Rational((sp.displayAspectRatio * 1000f).roundToInt().coerceAtLeast(1), 1000)
                sp.decodedWidth > 0 && sp.decodedHeight > 0 -> {
                    val r = sp.decodedWidth.toFloat() / sp.decodedHeight.toFloat()
                    if (r in 0.45f..2.35f) Rational(sp.decodedWidth, sp.decodedHeight) else Rational(16, 9)
                }
                else -> Rational(16, 9)
            }
        }
        val toggleIntent = PendingIntent.getBroadcast(
            activity,
            101,
            Intent(ACTION_PIP_TOGGLE_PAUSE).setPackage(activity.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val iconRes = if (sp.isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val label = activity.getString(if (sp.isPaused) R.string.common_resume else R.string.common_pause)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .setActions(listOf(RemoteAction(Icon.createWithResource(activity, iconRes), label, label, toggleIntent)))
        videoBounds?.takeUnless { it.isEmpty }?.let { builder.setSourceRectHint(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(
                viewModel.canEnterPictureInPicture() &&
                    sp.isSinglePlayerOpen &&
                    !sp.isPaused &&
                    viewModel.playbackActive.value,
            )
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    fun updatePipParams() {
        if (!hasPipFeature) return
        if (isPipEnabledForCurrentDevice()) {
            runCatching { buildPipParams()?.let { activity.setPictureInPictureParams(it) } }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                activity.setPictureInPictureParams(
                    PictureInPictureParams.Builder()
                        .setAutoEnterEnabled(false)
                        .build(),
                )
            }
        }
    }

    fun enterPip() {
        if (!isPipEnabledForCurrentDevice()) return
        if (!viewModel.uiState.value.singlePlayer.isSinglePlayerOpen || !viewModel.canEnterPictureInPicture()) return
        viewModel.relockForPictureInPicture()
        runCatching { buildPipParams()?.let { activity.enterPictureInPictureMode(it) } }
    }

    companion object {
        internal const val ACTION_PIP_TOGGLE_PAUSE = "com.dialbird.app.action.PIP_TOGGLE_PAUSE"

        internal fun shouldPrePromoteBackgroundAudio(
            isChangingConfigurations: Boolean,
            isTvDevice: Boolean,
            isInPictureInPictureMode: Boolean,
            dismissedFromPip: Boolean,
            alreadyPromotedAttemptId: Long,
            shouldContinueBackgroundLiveAudio: Boolean,
            isInMultiWindowMode: Boolean = false,
        ): Boolean = !isChangingConfigurations &&
            !isTvDevice &&
            !isInPictureInPictureMode &&
            !isInMultiWindowMode &&
            !dismissedFromPip &&
            alreadyPromotedAttemptId <= 0L &&
            shouldContinueBackgroundLiveAudio
    }
}
