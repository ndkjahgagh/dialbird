package com.dialbird.app

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.UiModeManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.Rational
import android.view.Display
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil.Coil
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.theme.DialbirdAppTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.abs
import kotlin.math.roundToInt

/** Launches system/Android TV voice recognition via RecognizerIntent (zero RECORD_AUDIO permission). */
val LocalLaunchVoiceSearch = staticCompositionLocalOf<((prompt: String?, onResult: (String) -> Unit) -> Unit)?> { null }

/** Whether the device has an Activity capable of handling RecognizerIntent.ACTION_RECOGNIZE_SPEECH. */
val LocalIsVoiceSearchAvailable = staticCompositionLocalOf { false }

/** Launches SAF ACTION_OPEN_DOCUMENT_TREE for external DVR storage, persisting URI permissions. */
val LocalLaunchDvrFolderPicker = staticCompositionLocalOf<((onResult: (String?) -> Unit) -> Unit)?> { null }

class MainActivity : AppCompatActivity() {

    private data class ActivityUiFlags(
        val videoActive: Boolean = false,
        val keepScreenOn: Boolean = false,
        val isSingleOpen: Boolean = false,
        val isSinglePaused: Boolean = false,
    )

    private data class PipAspectSpec(
        val width: Int = 0,
        val height: Int = 0,
        val displayAspectRatio: Float = 16f / 9f,
        val fpsFloat: Float = 0f,
    )

    private val viewModel: MainViewModel by viewModels()

    private val isTvDevice: Boolean by lazy {
        val uiModeMgr = getSystemService(UiModeManager::class.java)
        uiModeMgr?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private val hasPipFeature: Boolean by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private val supportsHandheldPip: Boolean by lazy {
        !isTvDevice && hasPipFeature
    }

    private val supportsTvPip: Boolean by lazy {
        isTvDevice && hasPipFeature
    }

    private val isVoiceSearchAvailable: Boolean by lazy {
        runCatching {
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(packageManager) != null
        }.getOrDefault(false)
    }

    private var pipReceiverRegistered = false
    private var bgAudioReceiverRegistered = false
    private var dismissedFromPip = false
    private var videoBounds: Rect? = null
    private var lastAppliedDisplayModeId = -1
    private var baselineDisplayModeId = -1

    private var pendingVoiceSearchCallback: ((String) -> Unit)? = null
    private var pendingDvrFolderCallback: ((String?) -> Unit)? = null

    private val voiceSearchLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = pendingVoiceSearchCallback
        pendingVoiceSearchCallback = null
        if (result.resultCode == RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) {
                callback?.invoke(spoken)
            }
        }
    }

    private val dvrFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = pendingDvrFolderCallback
        pendingDvrFolderCallback = null
        val treeUri = if (result.resultCode == RESULT_OK) result.data?.data else null
        if (treeUri != null) {
            val persisted = RecordingStorage.persistSafTreeUri(this, treeUri)
            if (persisted) {
                viewModel.setDvrSafTreeUri(treeUri.toString())
                callback?.invoke(treeUri.toString())
            } else {
                viewModel.showToast(getString(R.string.err_dvr_persist_folder))
                callback?.invoke(null)
            }
        } else {
            callback?.invoke(null)
        }
    }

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
                            context = this@MainActivity,
                            title = sp.title,
                            subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                            isPlaying = isPlaying,
                        )
                    }
                }
                MediaPlaybackService.ACTION_STOP -> {
                    viewModel.stopBackgroundLiveAudio()
                    MediaPlaybackService.stop(this@MainActivity)
                }
            }
        }
    }

    private fun isPipEnabledForCurrentDevice(): Boolean =
        com.dialbird.app.ui.PlayQualityPolicies.isPipAllowedForDevice(
            isTvDevice = isTvDevice,
            hasPipFeature = hasPipFeature,
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.dialbird.app.ui.settings.FeedbackEvents.record(com.dialbird.app.ui.settings.FeedbackEvents.Event.APP_OPENED)
        if (!coilConfigured) {
            Coil.setImageLoader(IptvHttpClient.createCoilImageLoader(applicationContext))
            coilConfigured = true
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (isTvDevice) {
            hideSystemBars()
        } else {
            showSystemBars()
        }
        viewModel.configureDeviceFormFactor(
            isTv = isTvDevice,
            pipSupported = supportsHandheldPip,
            tvPipSupported = false,
        )
        handleIncomingIntent(intent, isNewIntent = false)

        if (hasPipFeature) {
            ContextCompat.registerReceiver(
                this,
                pipActionReceiver,
                IntentFilter(ACTION_PIP_TOGGLE_PAUSE),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pipReceiverRegistered = true
        }

        if (!isTvDevice) {
            val bgFilter = IntentFilter().apply {
                addAction(MediaPlaybackService.ACTION_TOGGLE_PAUSE)
                addAction(MediaPlaybackService.ACTION_STOP)
            }
            ContextCompat.registerReceiver(
                this,
                bgAudioActionReceiver,
                bgFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            bgAudioReceiverRegistered = true
        }

        setContent {
            val activityFlagsFlow = remember(viewModel) {
                viewModel.uiState
                    .map { state ->
                        val playingVideo = state.singlePlayer.isSinglePlayerOpen ||
                            (state.activeSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty())
                        val keepOn = state.isVideoPlaying
                        ActivityUiFlags(
                            videoActive = playingVideo,
                            keepScreenOn = keepOn,
                            isSingleOpen = state.singlePlayer.isSinglePlayerOpen,
                            isSinglePaused = state.singlePlayer.isPaused,
                        )
                    }
                    .distinctUntilChanged()
            }
            val uiFlags by activityFlagsFlow.collectAsState(initial = ActivityUiFlags())
            val videoActive = uiFlags.videoActive
            val keepScreenOn = uiFlags.keepScreenOn
            val isSingleOpen = uiFlags.isSingleOpen
            val isSinglePaused = uiFlags.isSinglePaused

            val videoAspectFlow = remember(viewModel) {
                viewModel.uiState
                    .map {
                        PipAspectSpec(
                            width = it.singlePlayer.decodedWidth,
                            height = it.singlePlayer.decodedHeight,
                            displayAspectRatio = it.singlePlayer.displayAspectRatio,
                            fpsFloat = it.singlePlayer.decodedFpsFloat,
                        )
                    }
                    .distinctUntilChanged()
            }
            val videoAspect by videoAspectFlow.collectAsState(initial = PipAspectSpec())
            val videoW = videoAspect.width
            val videoH = videoAspect.height
            val videoDar = videoAspect.displayAspectRatio
            val videoFpsFloat = videoAspect.fpsFloat
            val afrMode by remember(viewModel) {
                viewModel.uiState.map { it.afrMode }.distinctUntilChanged()
            }.collectAsState(initial = AfrMode.SEAMLESS_ONLY)
            val afrSwitchDelayMs by remember(viewModel) {
                viewModel.uiState.map { it.afrSwitchDelayMs }.distinctUntilChanged()
            }.collectAsState(initial = 0)
            val isInPip by remember(viewModel) {
                viewModel.uiState.map { it.isInPictureInPictureMode }.distinctUntilChanged()
            }.collectAsState(initial = false)
            val tvPipEnabled by remember(viewModel) {
                viewModel.uiState.map { it.tvPipEnabled }.distinctUntilChanged()
            }.collectAsState(initial = false)

            LaunchedEffect(keepScreenOn) {
                if (keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            LaunchedEffect(videoActive, isSingleOpen, isInPip, afrMode, videoFpsFloat, afrSwitchDelayMs) {
                if (isTvDevice) {
                    hideSystemBars()
                } else {
                    if (videoActive || isInPip) {
                        hideSystemBars()
                    } else {
                        showSystemBars()
                    }
                    if (!isSingleOpen && !isInPip && requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                }
                applyTrueAfrMode(
                    afrMode = afrMode,
                    videoFpsFloat = if (isSingleOpen) videoFpsFloat else 0f,
                    videoActive = isSingleOpen && !isInPip,
                    afrSwitchDelayMs = afrSwitchDelayMs,
                )
            }

            LaunchedEffect(isSingleOpen, isSinglePaused, keepScreenOn, videoW, videoH, videoDar, tvPipEnabled) {
                if (hasPipFeature) {
                    updatePipParams()
                }
            }

            val themeMode by remember(viewModel) {
                viewModel.uiState.map { it.themeMode }.distinctUntilChanged()
            }.collectAsState(initial = com.dialbird.app.ui.theme.AppThemeMode.DARK_OLED)
            val themeLightStartMin by remember(viewModel) {
                viewModel.uiState.map { it.themeLightStartMin }.distinctUntilChanged()
            }.collectAsState(initial = 7 * 60)
            val themeDarkStartMin by remember(viewModel) {
                viewModel.uiState.map { it.themeDarkStartMin }.distinctUntilChanged()
            }.collectAsState(initial = 20 * 60)
            val useDeviceTz by remember(viewModel) {
                viewModel.uiState.map { it.useDeviceLocalTimezone }.distinctUntilChanged()
            }.collectAsState(initial = true)
            val manualTz by remember(viewModel) {
                viewModel.uiState.map { it.manualTimezoneId }.distinctUntilChanged()
            }.collectAsState(initial = "")
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val lifecycleOwner = LocalLifecycleOwner.current
            var scheduleTickMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(themeMode, lifecycleOwner) {
                if (themeMode == com.dialbird.app.ui.theme.AppThemeMode.SCHEDULED) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            scheduleTickMs = System.currentTimeMillis()
                            val waitMs = 60_000L - (scheduleTickMs % 60_000L)
                            kotlinx.coroutines.delay(waitMs.coerceAtLeast(1_000L))
                        }
                    }
                }
            }
            val activeThemeTz = remember(useDeviceTz, manualTz) {
                com.dialbird.app.ui.theme.resolveDisplayTimeZone(useDeviceTz, manualTz)
            }
            val activePalette = com.dialbird.app.ui.theme.resolveDialbirdPalette(
                mode = themeMode,
                systemDark = systemDark,
                nowMs = scheduleTickMs,
                timeZone = activeThemeTz,
                lightStartMin = themeLightStartMin,
                darkStartMin = themeDarkStartMin,
            )
            SideEffect {
                window.decorView.setBackgroundColor(activePalette.canvas.toArgb())
                val ctrl = WindowCompat.getInsetsController(window, window.decorView)
                ctrl.isAppearanceLightStatusBars = !activePalette.isDark
                ctrl.isAppearanceLightNavigationBars = !activePalette.isDark
            }

            val voiceSearchInvoker = remember { { prompt: String?, onResult: (String) -> Unit -> launchVoiceSearch(prompt, onResult) } }
            val dvrFolderInvoker = remember { { onResult: (String?) -> Unit -> launchDvrFolderPicker(onResult) } }

            CompositionLocalProvider(
                LocalLaunchVoiceSearch provides voiceSearchInvoker,
                LocalIsVoiceSearchAvailable provides isVoiceSearchAvailable,
                LocalLaunchDvrFolderPicker provides dvrFolderInvoker,
            ) {
                DialbirdAppTheme(palette = activePalette) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = activePalette.canvas,
                    ) {
                        DialbirdRootApp(
                            viewModel = viewModel,
                            onEnterPip = { enterPip() },
                            onVideoBoundsChange = { bounds ->
                                if (!isInPictureInPictureMode && videoBounds != bounds) {
                                    videoBounds = bounds
                                    if (isPipEnabledForCurrentDevice()) {
                                        updatePipParams()
                                    }
                                }
                            },
                            onRotatePlayback = {
                                if (isInMultiWindowMode || (Build.VERSION.SDK_INT >= 36 && resources.configuration.smallestScreenWidthDp >= 600)) {
                                    viewModel.showToast(getString(R.string.player_rotate_multiwindow_toast))
                                } else if (!isTvDevice) {
                                    requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipActionReceiver) }
            pipReceiverRegistered = false
        }
        if (bgAudioReceiverRegistered) {
            runCatching { unregisterReceiver(bgAudioActionReceiver) }
            bgAudioReceiverRegistered = false
        }
        if (!isChangingConfigurations) {
            MediaPlaybackService.stop(this)
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent, isNewIntent = true)
    }

    private fun handleIncomingIntent(intent: Intent?, isNewIntent: Boolean) {
        if (intent == null) return
        when (intent.action) {
            RecordingService.OPEN_LIBRARY -> {
                if (isNewIntent) viewModel.closeSinglePlayer()
                viewModel.selectSection(NavSection.RECORDINGS)
                return
            }
            ReminderAlarmReceiver.ACTION_WATCH_REMINDER -> {
                val reminderId = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID).orEmpty()
                val channelId = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_CHANNEL_ID).orEmpty()
                val gameId = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_GAME_ID).orEmpty()
                viewModel.handleReminderDeepLink(
                    reminderId = reminderId,
                    channelId = channelId,
                    gameId = gameId,
                )
                return
            }
            MediaPlaybackService.ACTION_OPEN_PLAYER -> {
                return
            }
        }
        when (val target = TvHomeChannelPublisher.parseDeepLink(intent.data)) {
            is TvHomeChannelPublisher.DeepLinkTarget.Channel -> {
                viewModel.handleDeepLinkChannel(target.channelId)
            }
            is TvHomeChannelPublisher.DeepLinkTarget.Replay -> {
                viewModel.handleDeepLinkReplay(target.replayId)
            }
            is TvHomeChannelPublisher.DeepLinkTarget.Recording -> {
                if (isNewIntent) viewModel.closeSinglePlayer()
                viewModel.handleDeepLinkRecording(target.recordingId)
            }
            TvHomeChannelPublisher.DeepLinkTarget.Home -> {
                if (isNewIntent && !viewModel.uiState.value.singlePlayer.isSinglePlayerOpen) {
                    viewModel.selectSection(NavSection.TV_GUIDE)
                }
            }
            null -> Unit
        }
    }

    fun launchVoiceSearch(prompt: String? = null, onResult: (String) -> Unit) {
        if (!isVoiceSearchAvailable) {
            viewModel.showToast(getString(R.string.err_voice_search_unavailable))
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!prompt.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
            }
            val langTag = DialbirdLocales.activeLocale(this@MainActivity).toLanguageTag()
            if (langTag.isNotBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            }
        }
        pendingVoiceSearchCallback = onResult
        try {
            voiceSearchLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingVoiceSearchCallback = null
            viewModel.showToast(getString(R.string.err_voice_search_unavailable))
        }
    }

    fun launchDvrFolderPicker(onResult: (String?) -> Unit = {}) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }
        pendingDvrFolderCallback = onResult
        try {
            dvrFolderPickerLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingDvrFolderCallback = null
            viewModel.showToast(getString(R.string.err_folder_picker_unavailable))
            onResult(null)
        }
    }

    override fun onStart() {
        super.onStart()
        dismissedFromPip = false
        if (!isTvDevice) {
            MediaPlaybackService.stop(this)
        }
        viewModel.onForegroundStart()
    }

    override fun onResume() {
        super.onResume()
        dismissedFromPip = false
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            // A visible PiP activity remains STARTED. Stop also covers an obscured or dismissed PiP.
            val keepBgAudio = !isTvDevice &&
                !isInPictureInPictureMode &&
                !dismissedFromPip &&
                viewModel.shouldContinueBackgroundLiveAudio()
            if (keepBgAudio) {
                val sp = viewModel.uiState.value.singlePlayer
                val started = MediaPlaybackService.start(
                    context = this,
                    title = sp.title,
                    subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                    isPlaying = true,
                )
                viewModel.onBackgroundStop(keepLiveAudioAlive = started)
            } else {
                if (!isTvDevice) {
                    MediaPlaybackService.stop(this)
                }
                viewModel.onBackgroundStop(keepLiveAudioAlive = false)
            }
        }
        super.onStop()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val pipEnabled = isPipEnabledForCurrentDevice()
        if (pipEnabled && viewModel.uiState.value.singlePlayer.isSinglePlayerOpen) {
            viewModel.relockForPictureInPicture()
        }
        if (!pipEnabled || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        val sp = viewModel.uiState.value.singlePlayer
        if (sp.isSinglePlayerOpen && !sp.isPaused) {
            enterPip()
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    override fun onPictureInPictureUiStateChanged(pipState: android.app.PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (Build.VERSION.SDK_INT >= 35) {
            viewModel.setInPictureInPictureMode(pipState.isTransitioningToPip || isInPictureInPictureMode)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            dismissedFromPip = false
        } else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            dismissedFromPip = true
        }
        viewModel.setInPictureInPictureMode(isInPictureInPictureMode)
    }

    private fun buildPipParams(): PictureInPictureParams? {
        if (!isPipEnabledForCurrentDevice()) return null
        val sp = viewModel.uiState.value.singlePlayer
        val ratio = when {
            sp.displayAspectRatio in 0.45f..2.35f ->
                Rational((sp.displayAspectRatio * 1000f).roundToInt().coerceAtLeast(1), 1000)
            sp.decodedWidth > 0 && sp.decodedHeight > 0 -> {
                val r = sp.decodedWidth.toFloat() / sp.decodedHeight.toFloat()
                if (r in 0.45f..2.35f) Rational(sp.decodedWidth, sp.decodedHeight) else Rational(16, 9)
            }
            else -> Rational(16, 9)
        }
        val toggleIntent = PendingIntent.getBroadcast(
            this,
            101,
            Intent(ACTION_PIP_TOGGLE_PAUSE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val iconRes = if (sp.isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val label = getString(if (sp.isPaused) R.string.common_resume else R.string.common_pause)
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(ratio)
            .setActions(listOf(RemoteAction(Icon.createWithResource(this, iconRes), label, label, toggleIntent)))
        videoBounds?.takeUnless { it.isEmpty }?.let { builder.setSourceRectHint(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(
                viewModel.canEnterPictureInPicture() &&
                    sp.isSinglePlayerOpen &&
                    !sp.isPaused &&
                    viewModel.uiState.value.isVideoPlaying,
            )
        }
        return builder.build()
    }

    private fun updatePipParams() {
        if (!hasPipFeature) return
        if (isPipEnabledForCurrentDevice()) {
            runCatching { buildPipParams()?.let { setPictureInPictureParams(it) } }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                setPictureInPictureParams(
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
        runCatching { buildPipParams()?.let { enterPictureInPictureMode(it) } }
    }

    fun enterHandheldPip() = enterPip()

    private fun applyTrueAfrMode(
        afrMode: AfrMode,
        videoFpsFloat: Float,
        videoActive: Boolean,
        afrSwitchDelayMs: Int,
    ) {
        runCatching {
            val targetModeId = if (!videoActive || afrMode == AfrMode.OFF) {
                baselineDisplayModeId = -1
                0
            } else if (videoFpsFloat <= 1f) {
                // Hold the current display refresh mode across initial channel-zap buffering
                // so a 24fps->24fps or 59.94fps zap doesn't flicker to 60Hz and back.
                return
            } else {
                @Suppress("DEPRECATION")
                val activeDisplay: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    display ?: windowManager.defaultDisplay
                } else {
                    windowManager.defaultDisplay
                }
                val currentMode = activeDisplay?.mode
                val modes = activeDisplay?.supportedModes
                if (currentMode == null || modes.isNullOrEmpty()) {
                    0
                } else {
                    if (lastAppliedDisplayModeId <= 0 || baselineDisplayModeId <= 0) {
                        baselineDisplayModeId = currentMode.modeId
                    }
                    val baselineMode = modes.firstOrNull { it.modeId == baselineDisplayModeId } ?: currentMode
                    val sameResModes = modes.filter {
                        it.physicalWidth == baselineMode.physicalWidth &&
                            it.physicalHeight == baselineMode.physicalHeight
                    }
                    val seamlessRates: Set<Float> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        currentMode.alternativeRefreshRates.toSet() + currentMode.refreshRate +
                            baselineMode.alternativeRefreshRates.toSet() + baselineMode.refreshRate
                    } else {
                        setOf(currentMode.refreshRate, baselineMode.refreshRate)
                    }
                    val candidates = if (afrMode == AfrMode.SEAMLESS_ONLY) {
                        sameResModes.filter { m -> seamlessRates.any { abs(it - m.refreshRate) <= 0.1f } }
                    } else {
                        sameResModes
                    }
                    var bestMode: Display.Mode? = null
                    var bestScore = Float.MAX_VALUE
                    for (mode in candidates) {
                        for (mult in 1..5) {
                            val diff = abs(mode.refreshRate - videoFpsFloat * mult)
                            if (diff <= 0.15f) {
                                // Prefer exact 1x match (23.976@23.976, 59.94@59.94), then clean 2x..5x (120@24)
                                val score = diff + (mult - 1) * 0.25f
                                if (score < bestScore) {
                                    bestScore = score
                                    bestMode = mode
                                }
                            }
                        }
                    }
                    if (afrMode == AfrMode.SEAMLESS_ONLY && bestMode == null) {
                        0
                    } else {
                        bestMode?.modeId ?: 0
                    }
                }
            }
            if (targetModeId != lastAppliedDisplayModeId) {
                lastAppliedDisplayModeId = targetModeId
                window.attributes = window.attributes.apply { preferredDisplayModeId = targetModeId }
                if (targetModeId != 0 && videoActive && afrSwitchDelayMs > 0) {
                    viewModel.applyAfrResyncPause(afrSwitchDelayMs)
                }
            }
        }
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        private const val ACTION_PIP_TOGGLE_PAUSE = "com.dialbird.app.action.PIP_TOGGLE_PAUSE"
        @Volatile
        private var coilConfigured = false
    }
}
