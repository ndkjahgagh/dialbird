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
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.util.Rational
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil.Coil
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMotionEnabled
import kotlinx.coroutines.flow.combine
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

/** Opens the Google Cast route chooser/controller strictly on mobile & tablet handhelds (always null on TV). */
val LocalShowCastPicker = staticCompositionLocalOf<(() -> Unit)?> { null }

/** Initiates casting a specific channel strictly on mobile & tablet handhelds (always null on TV). */
val LocalCastChannel = staticCompositionLocalOf<((com.dialbird.app.data.db.ChannelEntity) -> Unit)?> { null }

class MainActivity : AppCompatActivity() {

    private data class ActivityUiFlags(
        val videoActive: Boolean = false,
        val keepScreenOn: Boolean = false,
        val isSingleOpen: Boolean = false,
        val isSinglePaused: Boolean = false,
        val isCasting: Boolean = false,
    )

    private data class PipAspectSpec(
        val width: Int = 0,
        val height: Int = 0,
        val displayAspectRatio: Float = 16f / 9f,
        val fpsFloat: Float = 0f,
        val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    )

    private val viewModel: MainViewModel by viewModels()

    private val isTvDevice: Boolean by lazy {
        val uiModeMgr = getSystemService(UiModeManager::class.java)
        @Suppress("DEPRECATION")
        val legacyTvFeature = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        val aospDpadTvBox = !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            resources.configuration.navigation == Configuration.NAVIGATION_DPAD
        uiModeMgr?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            legacyTvFeature ||
            aospDpadTvBox
    }

    private val hasPipFeature: Boolean by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private val supportsHandheldPip: Boolean by lazy {
        !isTvDevice && hasPipFeature
    }

    private fun queryVoiceSearchAvailable(): Boolean = runCatching {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(packageManager) != null
    }.getOrDefault(false)

    private val isVoiceSearchAvailableState = mutableStateOf(false)

    private var pipReceiverRegistered = false
    private var bgAudioReceiverRegistered = false
    private var dismissedFromPip = false
    private var videoBounds: Rect? = null
    private var lastAppliedDisplayModeId = 0
    private var baselineDisplayModeId = -1
    private var baselineDisplayId = -1
    private var pendingAfrTargetModeId = 0
    private var afrDisplayListener: DisplayManager.DisplayListener? = null
    private val motionEnabledState = mutableStateOf(true)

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
        volumeControlStream = AudioManager.STREAM_MUSIC
        com.dialbird.app.ui.settings.FeedbackEvents.record(com.dialbird.app.ui.settings.FeedbackEvents.Event.APP_OPENED)
        if (!coilConfigured) {
            Coil.setImageLoader { AndroidArtworkLoaders.createCoilImageLoader(applicationContext) }
            coilConfigured = true
        }
        motionEnabledState.value = readMotionEnabled()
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
        if (savedInstanceState == null) {
            handleIncomingIntent(intent, isNewIntent = false)
        }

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
            val initialState = remember(viewModel) { viewModel.uiState.value }
            val initialPlaybackActive = remember(viewModel) { viewModel.playbackActive.value }
            val activityFlagsFlow = remember(viewModel) {
                combine(viewModel.uiState, viewModel.playbackActive) { state, playbackActive -> state to playbackActive }
                    .map { (state, playbackActive) ->
                        val isCasting = state.cast.isConnected
                        val playingVideo = (!isCasting && state.singlePlayer.isSinglePlayerOpen) ||
                            (state.activeSection == NavSection.MULTI_VIEW && state.multiView.tileChannels.isNotEmpty())
                        val keepOn = (playbackActive && !isCasting) || state.lanSetup.isActive
                        ActivityUiFlags(
                            videoActive = playingVideo,
                            keepScreenOn = keepOn,
                            isSingleOpen = state.singlePlayer.isSinglePlayerOpen,
                            isSinglePaused = state.singlePlayer.isPaused,
                            isCasting = state.cast.isConnectingOrConnected,
                        )
                    }
                    .distinctUntilChanged()
            }
            val uiFlags by activityFlagsFlow.collectAsState(
                initial = ActivityUiFlags(
                    videoActive = (!initialState.cast.isConnected && initialState.singlePlayer.isSinglePlayerOpen) ||
                        (initialState.activeSection == NavSection.MULTI_VIEW && initialState.multiView.tileChannels.isNotEmpty()),
                    keepScreenOn = (initialPlaybackActive && !initialState.cast.isConnected) || initialState.lanSetup.isActive,
                    isSingleOpen = initialState.singlePlayer.isSinglePlayerOpen,
                    isSinglePaused = initialState.singlePlayer.isPaused,
                    isCasting = initialState.cast.isConnectingOrConnected,
                ),
            )
            val videoActive = uiFlags.videoActive
            val keepScreenOn = uiFlags.keepScreenOn
            val isSingleOpen = uiFlags.isSingleOpen
            val isSinglePaused = uiFlags.isSinglePaused
            val isCasting = uiFlags.isCasting

            val videoAspectFlow = remember(viewModel) {
                viewModel.uiState
                    .map {
                        PipAspectSpec(
                            width = it.singlePlayer.decodedWidth,
                            height = it.singlePlayer.decodedHeight,
                            displayAspectRatio = it.singlePlayer.displayAspectRatio,
                            fpsFloat = it.singlePlayer.decodedFpsFloat,
                            aspectMode = it.singlePlayer.aspectMode,
                        )
                    }
                    .distinctUntilChanged()
            }
            val videoAspect by videoAspectFlow.collectAsState(
                initial = PipAspectSpec(
                    width = initialState.singlePlayer.decodedWidth,
                    height = initialState.singlePlayer.decodedHeight,
                    displayAspectRatio = initialState.singlePlayer.displayAspectRatio,
                    fpsFloat = initialState.singlePlayer.decodedFpsFloat,
                    aspectMode = initialState.singlePlayer.aspectMode,
                ),
            )
            val videoW = videoAspect.width
            val videoH = videoAspect.height
            val videoDar = videoAspect.displayAspectRatio
            val videoFpsFloat = videoAspect.fpsFloat
            val videoAspectMode = videoAspect.aspectMode
            val afrMode by remember(viewModel) {
                viewModel.uiState.map { it.afrMode }.distinctUntilChanged()
            }.collectAsState(initial = initialState.afrMode)
            val afrScope by remember(viewModel) {
                viewModel.uiState.map { it.afrScope }.distinctUntilChanged()
            }.collectAsState(initial = initialState.afrScope)
            val isLivePlayback by remember(viewModel) {
                viewModel.uiState.map { it.singlePlayer.isLiveStream }.distinctUntilChanged()
            }.collectAsState(initial = initialState.singlePlayer.isLiveStream)
            val afrSwitchDelayMs by remember(viewModel) {
                viewModel.uiState.map { it.afrSwitchDelayMs }.distinctUntilChanged()
            }.collectAsState(initial = initialState.afrSwitchDelayMs)
            val isInPip by remember(viewModel) {
                viewModel.uiState.map { it.isInPictureInPictureMode }.distinctUntilChanged()
            }.collectAsState(initial = initialState.isInPictureInPictureMode)
            val pipRestrictionKey by remember(viewModel) {
                viewModel.uiState
                    .map { it.parent to it.singlePlayer.activeChannelId }
                    .distinctUntilChanged()
            }.collectAsState(initial = initialState.parent to initialState.singlePlayer.activeChannelId)
            val parentalUnlocked by remember(viewModel) {
                viewModel.uiState
                    .map { it.parent.enabled && it.parent.unlocked }
                    .distinctUntilChanged()
            }.collectAsState(initial = initialState.parent.enabled && initialState.parent.unlocked)

            LaunchedEffect(parentalUnlocked) {
                if (parentalUnlocked) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    androidx.compose.runtime.withFrameNanos { }
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            LaunchedEffect(keepScreenOn) {
                if (keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            LaunchedEffect(videoActive, isSingleOpen, isInPip, isCasting, afrMode, afrScope, isLivePlayback, videoFpsFloat, afrSwitchDelayMs) {
                if (isTvDevice) {
                    hideSystemBars()
                } else {
                    if (videoActive || isInPip) {
                        hideSystemBars()
                    } else {
                        showSystemBars()
                    }
                    if ((!isSingleOpen || isCasting) && !isInPip && requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                }
                val afrActiveForStream = isSingleOpen && !isInPip && !isCasting && afrScope.appliesTo(isLivePlayback)
                applyTrueAfrMode(
                    afrMode = afrMode,
                    videoFpsFloat = if (afrActiveForStream) videoFpsFloat else 0f,
                    videoActive = afrActiveForStream,
                    afrSwitchDelayMs = afrSwitchDelayMs,
                )
            }

            LaunchedEffect(isSingleOpen, isSinglePaused, keepScreenOn, isCasting, videoW, videoH, videoDar, videoAspectMode, pipRestrictionKey) {
                if (hasPipFeature) {
                    updatePipParams()
                }
            }

            val themeMode by remember(viewModel) {
                viewModel.uiState.map { it.themeMode }.distinctUntilChanged()
            }.collectAsState(initial = initialState.themeMode)
            val themeLightStartMin by remember(viewModel) {
                viewModel.uiState.map { it.themeLightStartMin }.distinctUntilChanged()
            }.collectAsState(initial = initialState.themeLightStartMin)
            val themeDarkStartMin by remember(viewModel) {
                viewModel.uiState.map { it.themeDarkStartMin }.distinctUntilChanged()
            }.collectAsState(initial = initialState.themeDarkStartMin)
            val useDeviceTz by remember(viewModel) {
                viewModel.uiState.map { it.useDeviceLocalTimezone }.distinctUntilChanged()
            }.collectAsState(initial = initialState.useDeviceLocalTimezone)
            val manualTz by remember(viewModel) {
                viewModel.uiState.map { it.manualTimezoneId }.distinctUntilChanged()
            }.collectAsState(initial = initialState.manualTimezoneId)
            val isSinglePlayerOpen by remember(viewModel) {
                viewModel.uiState.map { it.singlePlayer.isSinglePlayerOpen }.distinctUntilChanged()
            }.collectAsState(initial = initialState.singlePlayer.isSinglePlayerOpen)
            val isMultiViewVideoActive by remember(viewModel) {
                viewModel.uiState.map {
                    it.activeSection == NavSection.MULTI_VIEW && it.multiView.tileChannels.isNotEmpty()
                }.distinctUntilChanged()
            }.collectAsState(
                initial = initialState.activeSection == NavSection.MULTI_VIEW &&
                    initialState.multiView.tileChannels.isNotEmpty(),
            )
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val lifecycleOwner = LocalLifecycleOwner.current
            val minuteClockState = remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(lifecycleOwner) {
                lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        val now = System.currentTimeMillis()
                        minuteClockState.longValue = now
                        val waitMs = 60_000L - (now % 60_000L)
                        kotlinx.coroutines.delay(waitMs.coerceAtLeast(1_000L))
                    }
                }
            }
            val activeThemeTz = remember(useDeviceTz, manualTz) {
                com.dialbird.app.ui.theme.resolveDisplayTimeZone(useDeviceTz, manualTz)
            }
            val activePalette by remember(themeMode, systemDark, activeThemeTz, themeLightStartMin, themeDarkStartMin) {
                derivedStateOf {
                    com.dialbird.app.ui.theme.resolveDialbirdPalette(
                        mode = themeMode,
                        systemDark = systemDark,
                        nowMs = if (themeMode == com.dialbird.app.ui.theme.AppThemeMode.SCHEDULED) {
                            minuteClockState.longValue
                        } else {
                            0L
                        },
                        timeZone = activeThemeTz,
                        lightStartMin = themeLightStartMin,
                        darkStartMin = themeDarkStartMin,
                        isTv = isTvDevice,
                    )
                }
            }
            // Keep light system bar icons over fullscreen Player or TV Multi-View video; preserve canvas behind phone Multi-View gutters/top bar.
            val isTvImmersiveMultiView = isTvDevice && isMultiViewVideoActive && !isSinglePlayerOpen
            val useDarkSystemBars = activePalette.isDark || isSinglePlayerOpen || isTvImmersiveMultiView
            LaunchedEffect(activePalette, useDarkSystemBars, isSinglePlayerOpen, isTvImmersiveMultiView) {
                when {
                    isSinglePlayerOpen || isTvImmersiveMultiView -> {
                        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
                    }
                    else -> {
                        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(activePalette.canvas.toArgb()))
                    }
                }
                val ctrl = WindowCompat.getInsetsController(window, window.decorView)
                ctrl.isAppearanceLightStatusBars = !useDarkSystemBars
                ctrl.isAppearanceLightNavigationBars = !useDarkSystemBars
            }

            val localConfig = androidx.compose.ui.platform.LocalConfiguration.current
            val canForceOrientation = !isTvDevice &&
                !isInMultiWindowMode &&
                !(Build.VERSION.SDK_INT >= 36 && localConfig.smallestScreenWidthDp >= 600)

            val voiceSearchInvoker = remember { { prompt: String?, onResult: (String) -> Unit -> launchVoiceSearch(prompt, onResult) } }
            val dvrFolderInvoker = remember { { onResult: (String?) -> Unit -> launchDvrFolderPicker(onResult) } }
            val onEnterPipCb = remember { { enterPip() } }
            val onVideoBoundsChangeCb = remember {
                { bounds: Rect? ->
                    if (!isInPictureInPictureMode &&
                        !viewModel.uiState.value.isInPictureInPictureMode &&
                        videoBounds != bounds
                    ) {
                        videoBounds = bounds
                        if (isPipEnabledForCurrentDevice()) {
                            updatePipParams()
                        }
                    }
                }
            }
            val onRotatePlaybackCb = remember {
                {
                    if (isInMultiWindowMode || (Build.VERSION.SDK_INT >= 36 && resources.configuration.smallestScreenWidthDp >= 600)) {
                        viewModel.showToast(getString(R.string.player_rotate_multiwindow_toast))
                    } else if (!isTvDevice) {
                        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    }
                }
            }

            val showCastPickerCb: (() -> Unit)? = remember(isTvDevice, activePalette.isDark) {
                if (isTvDevice) null
                else ({ viewModel.showCastPicker(this@MainActivity, activePalette.isDark) })
            }
            val castChannelCb: ((com.dialbird.app.data.db.ChannelEntity) -> Unit)? = remember(isTvDevice, activePalette.isDark) {
                if (isTvDevice) null
                else ({ ch -> viewModel.requestCastChannel(ch, this@MainActivity, activePalette.isDark) })
            }

            CompositionLocalProvider(
                LocalLaunchVoiceSearch provides voiceSearchInvoker,
                LocalIsVoiceSearchAvailable provides isVoiceSearchAvailableState.value,
                LocalLaunchDvrFolderPicker provides dvrFolderInvoker,
                LocalShowCastPicker provides showCastPickerCb,
                LocalCastChannel provides castChannelCb,
                LocalIsTvDevice provides isTvDevice,
                LocalMotionEnabled provides motionEnabledState.value,
                com.dialbird.app.ui.theme.LocalCanForceOrientation provides canForceOrientation,
            ) {
                DialbirdAppTheme(palette = activePalette) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = if (isSinglePlayerOpen || isTvImmersiveMultiView) Color.Transparent else activePalette.canvas,
                    ) {
                        MinuteClockHost(minuteClockState = minuteClockState) {
                            DialbirdRootApp(
                                viewModel = viewModel,
                                onEnterPip = onEnterPipCb,
                                onVideoBoundsChange = onVideoBoundsChangeCb,
                                onRotatePlayback = onRotatePlaybackCb,
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun MinuteClockHost(
        minuteClockState: LongState,
        content: @Composable () -> Unit,
    ) {
        CompositionLocalProvider(
            com.dialbird.app.ui.theme.LocalMinuteClockEpoch provides minuteClockState.longValue,
            content = content,
        )
    }

    private fun unregisterAfrDisplayListener() {
        afrDisplayListener?.let { listener ->
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
            afrDisplayListener = null
        }
        pendingAfrTargetModeId = 0
    }

    override fun onDestroy() {
        unregisterAfrDisplayListener()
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
        val shouldClear = intent.data != null || intent.action != Intent.ACTION_MAIN
        try {
            when (intent.action) {
                RecordingService.OPEN_LIBRARY -> {
                    val tok = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN)
                    if (!ReminderAlarmReceiver.verifyInternalIntentToken(this, tok)) return
                    if (isNewIntent) viewModel.closeSinglePlayer()
                    viewModel.selectSection(NavSection.RECORDINGS)
                    return
                }
                ReminderAlarmReceiver.ACTION_WATCH_REMINDER -> {
                    val tok = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN)
                    if (!ReminderAlarmReceiver.verifyInternalIntentToken(this, tok)) return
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
            if (isTvDevice) {
                when (val target = TvHomeChannelPublisher.parseDeepLink(intent.data)) {
                    is TvHomeChannelPublisher.DeepLinkTarget.Channel -> {
                        viewModel.handleDeepLinkChannel(target.channelId)
                    }
                    is TvHomeChannelPublisher.DeepLinkTarget.Replay -> {
                        viewModel.handleDeepLinkReplay(target.replayId)
                    }
                    is TvHomeChannelPublisher.DeepLinkTarget.Recording -> {
                        viewModel.handleDeepLinkRecording(target.recordingId)
                    }
                    is TvHomeChannelPublisher.DeepLinkTarget.Catchup -> {
                        viewModel.handleDeepLinkCatchup(target.channelId, target.startEpochSec)
                    }
                    TvHomeChannelPublisher.DeepLinkTarget.Home -> {
                        if (isNewIntent && !viewModel.uiState.value.singlePlayer.isSinglePlayerOpen) {
                            viewModel.selectSection(NavSection.TV_GUIDE)
                        }
                    }
                    null -> Unit
                }
            } else if (
                isNewIntent &&
                intent.data == null &&
                !intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
                viewModel.uiState.value.cast.isConnected
            ) {
                viewModel.openCastRemotePlayer()
            }
        } finally {
            // Clear consumed launch/new-intent data & action so recreation (e.g. locale switch) won't replay it (B-M3).
            if (shouldClear) {
                setIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
            }
        }
    }

    fun launchVoiceSearch(prompt: String? = null, onResult: (String) -> Unit) {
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
        motionEnabledState.value = readMotionEnabled()
        isVoiceSearchAvailableState.value = queryVoiceSearchAvailable()
        viewModel.setInPictureInPictureMode(isInPictureInPictureMode)
    }

    private fun readMotionEnabled(): Boolean = runCatching {
        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)

    override fun onStop() {
        if (!isChangingConfigurations) {
            // A visible PiP activity remains STARTED. Stop also covers an obscured or dismissed PiP.
            val keepBgAudio = !isTvDevice &&
                !isInPictureInPictureMode &&
                !dismissedFromPip &&
                viewModel.shouldContinueBackgroundLiveAudio()
            if (keepBgAudio) {
                val sp = viewModel.uiState.value.singlePlayer
                val attemptId = MediaPlaybackService.startTracked(
                    context = this,
                    title = sp.title,
                    subtitle = sp.currentProgramTitle.ifBlank { sp.subtitle },
                    isPlaying = true,
                )
                viewModel.onBackgroundStop(keepLiveAudioAlive = attemptId > 0L, bgHandoffAttemptId = attemptId)
            } else {
                if (!isTvDevice) {
                    MediaPlaybackService.stop(this)
                }
                viewModel.onBackgroundStop(keepLiveAudioAlive = false)
            }
        }
        super.onStop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            com.dialbird.app.data.ingest.CalmWorkGate.recordUserInput(
                event.eventTime.takeIf { it > 0L } ?: android.os.SystemClock.uptimeMillis(),
            )
        }
        if (!isTvDevice && viewModel.handleCastVolumeKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (viewModel.uiState.value.cast.isConnectingOrConnected) return
        val pipEnabled = isPipEnabledForCurrentDevice()
        // P2-PAR-02: Do not relock parental controls on arbitrary in-app chooser/permission leaves;
        // enterPip() and onPictureInPictureModeChanged(true) / onBackgroundStop handle relocking cleanly.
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
                    viewModel.playbackActive.value,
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

    private fun applyTrueAfrMode(
        afrMode: AfrMode,
        videoFpsFloat: Float,
        videoActive: Boolean,
        afrSwitchDelayMs: Int,
    ) {
        runCatching {
            var activeModeId = -1
            val targetModeId = if (!videoActive || afrMode == AfrMode.OFF) {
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
                if (currentMode != null) activeModeId = currentMode.modeId
                val modes = activeDisplay?.supportedModes
                if (currentMode == null || modes.isNullOrEmpty()) {
                    0
                } else {
                    val displayId = activeDisplay.displayId
                    if (baselineDisplayId != displayId || (baselineDisplayModeId <= 0 && lastAppliedDisplayModeId <= 0)) {
                        baselineDisplayId = displayId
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
                unregisterAfrDisplayListener()
                lastAppliedDisplayModeId = targetModeId
                window.attributes = window.attributes.apply { preferredDisplayModeId = targetModeId }
                if (targetModeId != 0 && targetModeId != activeModeId && afrMode != AfrMode.SEAMLESS_ONLY && videoActive && afrSwitchDelayMs > 0) {
                    viewModel.applyAfrResyncPause(afrSwitchDelayMs)
                    val dm = getSystemService(DisplayManager::class.java)
                    if (dm != null) {
                        pendingAfrTargetModeId = targetModeId
                        val listener = object : DisplayManager.DisplayListener {
                            override fun onDisplayAdded(displayId: Int) = Unit
                            override fun onDisplayRemoved(displayId: Int) = Unit
                            override fun onDisplayChanged(displayId: Int) {
                                val targetId = pendingAfrTargetModeId
                                if (targetId <= 0) {
                                    unregisterAfrDisplayListener()
                                    return
                                }
                                @Suppress("DEPRECATION")
                                val curDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    display ?: windowManager.defaultDisplay
                                } else {
                                    windowManager.defaultDisplay
                                }
                                if (curDisplay != null && curDisplay.displayId == displayId && curDisplay.mode.modeId == targetId) {
                                    unregisterAfrDisplayListener()
                                    viewModel.completeAfrResyncPauseNow()
                                }
                            }
                        }
                        afrDisplayListener = listener
                        dm.registerDisplayListener(listener, android.os.Handler(mainLooper))
                    }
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
