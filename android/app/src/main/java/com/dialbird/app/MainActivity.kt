package com.dialbird.app

import androidx.lifecycle.viewModelScope
import com.dialbird.app.data.config.runSuspendCatching
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.SearchManager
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
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognizerIntent
import android.util.Rational
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil3.SingletonImageLoader
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.activeLocale
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.LocalCastChannel
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchDvrFolderPicker
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.LocalShowCastPicker
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMotionEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt



class MainActivity : AppCompatActivity(), ExternalPlayerLauncher.ExternalPlayerResultHost {

    private data class PlaybackWindowState(
        val videoActive: Boolean = false,
        val keepScreenOn: Boolean = false,
        val isSingleOpen: Boolean = false,
        val isSinglePaused: Boolean = false,
        val isCasting: Boolean = false,
        val videoAspect: PipAspectSpec = PipAspectSpec(),
        val afrMode: AfrMode = AfrMode.OFF,
        val afrScope: com.dialbird.app.player.AfrScope = com.dialbird.app.player.AfrScope.ALL,
        val isLivePlayback: Boolean = false,
        val afrSwitchDelayMs: Int = 0,
        val isInPip: Boolean = false,
        val menuHoldFromUi: Boolean = false,
        val pipRestrictionKey: PipRestrictionKey = PipRestrictionKey(
            effectiveParent = com.dialbird.app.data.config.ParentRules(),
            activeChannelId = "",
            activeChannelCustomGroup = null,
            plexHomeSessionLocked = false,
            isCatchupPlayback = false,
            isReplayPlayback = false,
        ),
        val isMultiViewVideoActive: Boolean = false,
    )

    private data class ThemeAndWindowSlice(
        val themeMode: com.dialbird.app.ui.theme.AppThemeMode = com.dialbird.app.ui.theme.AppThemeMode.SYSTEM,
        val themeLightStartMin: Int = 7 * 60,
        val themeDarkStartMin: Int = 20 * 60,
        val useDeviceLocalTimezone: Boolean = true,
        val manualTimezoneId: String = "",
        val parentalUnlocked: Boolean = false,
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

    private sealed interface ExternalPlayerTargetSnapshot {
        data class ActiveTarget(
            val target: ActivePlaybackTarget,
            val profileId: String,
            val plexServerMachineId: String = "",
            val plexUserUuid: String = "",
            val jellyfinUserId: String = "",
            val jellyfinServerUrl: String = "",
        ) : ExternalPlayerTargetSnapshot

        data class ChannelTarget(
            val channel: ChannelEntity,
            val profileId: String,
        ) : ExternalPlayerTargetSnapshot
    }

    private var pipReceiverRegistered = false
    private var bgAudioReceiverRegistered = false
    private var thermalListenerRegistered = false
    private var displayListenerRegistered = false
    private var dismissedFromPip = false
    private var videoBounds: Rect? = null
    private var lastAppliedDisplayModeId = 0
    private var baselineDisplayModeId = -1
    private var baselineDisplayId = -1
    private var baselineDisplaySpec: DisplayModeSpec? = null
    private var pendingAfrTargetModeId = 0
    private var afrDisplayListener: DisplayManager.DisplayListener? = null
    private var mediaSearchJob: Job? = null
    private var pendingExternalPlayerTarget: ExternalPlayerTargetSnapshot? = null
    private val motionEnabledState = mutableStateOf(true)
    private val hasWindowFocusState = mutableStateOf(true)
    private val isActivityResumedState = mutableStateOf(false)
    private val displayRevalidateSeqState = mutableIntStateOf(0)

    private var pendingVoiceSearchCallback: ((String) -> Unit)? = null
    private var pendingDvrFolderCallback: ((String?) -> Unit)? = null

    private val thermalStatusListener = PowerManager.OnThermalStatusChangedListener { status ->
        runCatching { IptvPlayerPool.notifyThermalStatus(status) }
    }

    private val externalPlayerActivityLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        handleExternalPlayerActivityResult(result.resultCode, result.data)
    }

    override fun launchExternalPlayerForResult(intent: Intent): Boolean = runCatching {
        externalPlayerActivityLauncher.launch(intent)
        true
    }.getOrDefault(false)

    internal fun captureExternalPlayerLaunchTarget(store: DialbirdStore, channel: ChannelEntity? = null) {
        val st = store.uiState.value
        val profileId = st.activeProfile.id
        val target = store.activeTarget
        pendingExternalPlayerTarget = when {
            channel != null -> ExternalPlayerTargetSnapshot.ChannelTarget(channel, profileId)
            target != null -> ExternalPlayerTargetSnapshot.ActiveTarget(
                target = target,
                profileId = profileId,
                plexServerMachineId = st.plex.serverMachineId,
                plexUserUuid = st.plex.activeHomeUserUuid,
                jellyfinUserId = st.jellyfin.userId,
                jellyfinServerUrl = st.jellyfin.serverUrl,
            )
            else -> null
        }
    }

    internal fun clearPendingExternalPlayerTarget() {
        pendingExternalPlayerTarget = null
    }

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
            SingletonImageLoader.setSafe { AndroidArtworkLoaders.createCoilImageLoader(applicationContext) }
            coilConfigured = true
        }
        motionEnabledState.value = readMotionEnabled()
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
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
            updatePipParams()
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
            val playbackWindowFlow = remember(viewModel) {
                combine(viewModel.uiState, viewModel.playbackActive) { state, playbackActive ->
                    state to playbackActive
                }
                    .map { (state, playbackActive) ->
                        projectPlaybackWindowState(state, playbackActive)
                    }
                    .distinctUntilChanged()
            }
            val playbackWindow by playbackWindowFlow.collectAsState(
                initial = projectPlaybackWindowState(initialState, initialPlaybackActive),
            )
            val themeSliceFlow = remember(viewModel) {
                viewModel.uiState
                    .map(::projectThemeAndWindowSlice)
                    .distinctUntilChanged()
            }
            val themeSlice by themeSliceFlow.collectAsState(
                initial = projectThemeAndWindowSlice(initialState),
            )
            val videoActive = playbackWindow.videoActive
            val keepScreenOn = playbackWindow.keepScreenOn
            val isSingleOpen = playbackWindow.isSingleOpen
            val isSinglePaused = playbackWindow.isSinglePaused
            val isCasting = playbackWindow.isCasting
            val videoW = playbackWindow.videoAspect.width
            val videoH = playbackWindow.videoAspect.height
            val videoDar = playbackWindow.videoAspect.displayAspectRatio
            val videoFpsFloat = playbackWindow.videoAspect.fpsFloat
            val videoAspectMode = playbackWindow.videoAspect.aspectMode
            val afrMode = playbackWindow.afrMode
            val afrScope = playbackWindow.afrScope
            val isLivePlayback = playbackWindow.isLivePlayback
            val afrSwitchDelayMs = playbackWindow.afrSwitchDelayMs
            val isInPip = playbackWindow.isInPip
            val menuHoldFromUi = playbackWindow.menuHoldFromUi
            val pipRestrictionKey = playbackWindow.pipRestrictionKey
            val isMultiViewVideoActive = playbackWindow.isMultiViewVideoActive
            val activeHdrFormat by remember(viewModel) {
                viewModel.playbackEngine.slots
                    .map { slots -> slots[0]?.hdrFormat?.ifBlank { "SDR" } ?: "SDR" }
                    .distinctUntilChanged()
            }.collectAsState(initial = viewModel.playbackEngine.slots.value[0]?.hdrFormat?.ifBlank { "SDR" } ?: "SDR")
            val hasWindowFocus = hasWindowFocusState.value
            val isResumed = isActivityResumedState.value
            val displayRevalidateSeq = displayRevalidateSeqState.intValue
            val afrMenuHold = menuHoldFromUi || (!hasWindowFocus && isResumed && !isInPip)
            val parentalUnlocked = themeSlice.parentalUnlocked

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

            LaunchedEffect(
                videoActive,
                isSingleOpen,
                isInPip,
                isCasting,
                afrMode,
                afrScope,
                isLivePlayback,
                videoFpsFloat,
                afrSwitchDelayMs,
                activeHdrFormat,
                afrMenuHold,
                displayRevalidateSeq,
            ) {
                if (isTvDevice) {
                    hideSystemBars()
                } else {
                    if ((!isCasting && isSingleOpen) || isInPip) {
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
                    activeHdrFormat = activeHdrFormat,
                    menuHold = afrMenuHold,
                )
            }

            LaunchedEffect(isSingleOpen, isSinglePaused, keepScreenOn, isCasting, videoW, videoH, videoDar, videoAspectMode, pipRestrictionKey) {
                if (hasPipFeature) {
                    updatePipParams()
                }
            }

            val themeMode = themeSlice.themeMode
            val themeLightStartMin = themeSlice.themeLightStartMin
            val themeDarkStartMin = themeSlice.themeDarkStartMin
            val useDeviceTz = themeSlice.useDeviceLocalTimezone
            val manualTz = themeSlice.manualTimezoneId
            val isSinglePlayerOpen = isSingleOpen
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

    private fun getActiveDisplay(): Display? = @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        display ?: windowManager.defaultDisplay
    } else {
        windowManager.defaultDisplay
    }

    private fun Display.Mode.toSpec(): DisplayModeSpec = DisplayModeSpec(
        modeId = modeId,
        physicalWidth = physicalWidth,
        physicalHeight = physicalHeight,
        refreshRate = refreshRate,
        supportedHdrTypes = if (Build.VERSION.SDK_INT >= 34) {
            runCatching { supportedHdrTypes.filter { it > 0 }.toSet() }.getOrDefault(emptySet())
        } else {
            emptySet()
        },
        alternativeRefreshRates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { alternativeRefreshRates.toSet() }.getOrDefault(emptySet())
        } else {
            emptySet()
        },
    )

    private fun readAfrModeWhitelist(): AfrModeWhitelist = runCatching {
        val prefs = getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val entries = prefs.getStringSet(PREF_AFR_MODE_WHITELIST, emptySet()).orEmpty()
        val resolutions = prefs.getStringSet(PREF_AFR_ALLOWED_RESOLUTIONS, emptySet()).orEmpty()
        val rates = prefs.getStringSet(PREF_AFR_ALLOWED_REFRESH_RATES, emptySet()).orEmpty()
        parseAfrWhitelist(entries, resolutions, rates)
    }.getOrDefault(AfrModeWhitelist())

    private fun revalidateAfrDisplayState(
        activeDisplay: Display?,
        resetAppliedIfMismatched: Boolean = false,
    ) {
        val currentMode = activeDisplay?.mode ?: return
        val displayId = activeDisplay.displayId
        val rawSupported = activeDisplay.supportedModes?.map { it.toSpec() }.orEmpty()
        val currentSpec = currentMode.toSpec()
        val effectiveSupported = if (rawSupported.any { it.modeId == currentSpec.modeId }) {
            rawSupported
        } else {
            rawSupported + currentSpec
        }

        // Reconcile baseline mode across HDMI/AVR hotplugs where modeId ints may renumber.
        val resolvedBaseline = baselineDisplaySpec?.let { savedSpec ->
            effectiveSupported.firstOrNull {
                it.modeId == baselineDisplayModeId &&
                    it.physicalWidth == savedSpec.physicalWidth &&
                    it.physicalHeight == savedSpec.physicalHeight &&
                    isWithinAfrTolerance(it.refreshRate, savedSpec.refreshRate)
            } ?: findMatchingMode(effectiveSupported, savedSpec)
        } ?: effectiveSupported.firstOrNull { it.modeId == baselineDisplayModeId }

        if (resolvedBaseline != null && baselineDisplayId == displayId) {
            baselineDisplayModeId = resolvedBaseline.modeId
            baselineDisplaySpec = resolvedBaseline
        } else if (shouldRefreshBaselineDisplayMode(
                baselineDisplayId = baselineDisplayId,
                activeDisplayId = displayId,
                baselineDisplayModeId = baselineDisplayModeId,
                lastAppliedDisplayModeId = lastAppliedDisplayModeId,
                currentModeId = currentSpec.modeId,
                currentWidth = currentSpec.physicalWidth,
                currentHeight = currentSpec.physicalHeight,
                baselineWidth = resolvedBaseline?.physicalWidth,
                baselineHeight = resolvedBaseline?.physicalHeight,
            )
        ) {
            baselineDisplayId = displayId
            baselineDisplayModeId = currentSpec.modeId
            baselineDisplaySpec = currentSpec
        }

        if (resetAppliedIfMismatched || (lastAppliedDisplayModeId > 0 && currentSpec.modeId != lastAppliedDisplayModeId)) {
            if (currentSpec.modeId != lastAppliedDisplayModeId) {
                lastAppliedDisplayModeId = 0
            }
        }
    }

    private fun registerAfrDisplayListener() {
        if (displayListenerRegistered) return
        val dm = getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                onDisplayTopologyOrModeChanged(displayId)
            }

            override fun onDisplayRemoved(displayId: Int) {
                onDisplayTopologyOrModeChanged(displayId)
            }

            override fun onDisplayChanged(displayId: Int) {
                onDisplayTopologyOrModeChanged(displayId)
            }
        }
        afrDisplayListener = listener
        runCatching {
            dm.registerDisplayListener(listener, android.os.Handler(mainLooper))
            displayListenerRegistered = true
        }
    }

    private fun onDisplayTopologyOrModeChanged(displayId: Int) {
        val curDisplay = getActiveDisplay()
        val targetId = pendingAfrTargetModeId
        if (targetId > 0 && curDisplay != null && curDisplay.displayId == displayId && curDisplay.mode.modeId == targetId) {
            pendingAfrTargetModeId = 0
            viewModel.completeAfrResyncPauseNow()
            return
        }
        if (curDisplay == null || curDisplay.displayId == displayId || baselineDisplayId == displayId) {
            revalidateAfrDisplayState(curDisplay, resetAppliedIfMismatched = true)
            displayRevalidateSeqState.intValue += 1
        }
    }

    private fun unregisterAfrDisplayListener() {
        afrDisplayListener?.let { listener ->
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
            afrDisplayListener = null
        }
        displayListenerRegistered = false
        pendingAfrTargetModeId = 0
    }

    private fun registerThermalStatusListener() {
        if (thermalListenerRegistered) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            pm.addThermalStatusListener(ContextCompat.getMainExecutor(this), thermalStatusListener)
            thermalListenerRegistered = true
            IptvPlayerPool.notifyThermalStatus(pm.currentThermalStatus)
        }
    }

    private fun unregisterThermalStatusListener() {
        if (!thermalListenerRegistered) return
        runCatching {
            getSystemService(PowerManager::class.java)?.removeThermalStatusListener(thermalStatusListener)
        }
        thermalListenerRegistered = false
    }

    override fun onDestroy() {
        mediaSearchJob?.cancel()
        mediaSearchJob = null
        unregisterAfrDisplayListener()
        unregisterThermalStatusListener()
        if (pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipActionReceiver) }
            pipReceiverRegistered = false
        }
        if (bgAudioReceiverRegistered) {
            runCatching { unregisterReceiver(bgAudioActionReceiver) }
            bgAudioReceiverRegistered = false
        }
        if (!isChangingConfigurations && isFinishing) {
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
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            if (shouldClear) {
                setIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
            }
            return
        }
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
                    val reminderId = intent.getStringExtra(ReminderAlarmReceiver.EXTRA_REMINDER_ID)
                        ?: intent.data?.schemeSpecificPart?.let(android.net.Uri::decode)
                        ?: ""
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
                MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> {
                    handleMediaPlayFromSearchIntent(intent)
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
                    viewModel.handleDeepLinkRecording(target.recordingId)
                }
                is TvHomeChannelPublisher.DeepLinkTarget.Catchup -> {
                    viewModel.handleDeepLinkCatchup(target.channelId, target.startEpochSec)
                }
                is TvHomeChannelPublisher.DeepLinkTarget.Plex -> {
                    viewModel.openPlexDeepLink(target.serverMachineId, target.ratingKey)
                }
                TvHomeChannelPublisher.DeepLinkTarget.Home -> {
                    if (isNewIntent && !viewModel.uiState.value.singlePlayer.isSinglePlayerOpen) {
                        viewModel.selectSection(NavSection.TV_GUIDE)
                    }
                }
                null -> {
                    if (
                        !isTvDevice &&
                        isNewIntent &&
                        intent.data == null &&
                        !intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
                        viewModel.uiState.value.cast.isConnected
                    ) {
                        viewModel.openCastRemotePlayer()
                    }
                }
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

    private fun handleMediaPlayFromSearchIntent(intent: Intent) {
        TvHomeChannelPublisher.parseDeepLink(intent.data)?.let { deepLink ->
            when (deepLink) {
                is TvHomeChannelPublisher.DeepLinkTarget.Channel -> viewModel.handleDeepLinkChannel(deepLink.channelId)
                is TvHomeChannelPublisher.DeepLinkTarget.Replay -> viewModel.handleDeepLinkReplay(deepLink.replayId)
                is TvHomeChannelPublisher.DeepLinkTarget.Recording -> viewModel.handleDeepLinkRecording(deepLink.recordingId)
                is TvHomeChannelPublisher.DeepLinkTarget.Catchup -> viewModel.handleDeepLinkCatchup(deepLink.channelId, deepLink.startEpochSec)
                is TvHomeChannelPublisher.DeepLinkTarget.Plex -> viewModel.openPlexDeepLink(deepLink.serverMachineId, deepLink.ratingKey)
                TvHomeChannelPublisher.DeepLinkTarget.Home -> viewModel.selectSection(NavSection.TV_GUIDE)
            }
            return
        }
        val request = parseMediaPlayFromSearchExtras(
            action = intent.action,
            mediaFocus = intent.getStringExtra(MediaStore.EXTRA_MEDIA_FOCUS),
            queryExtra = intent.getStringExtra(SearchManager.QUERY),
            titleExtra = intent.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE),
            textExtra = intent.getStringExtra(Intent.EXTRA_TEXT),
            dataUriString = intent.data?.toString(),
        ) ?: return

        mediaSearchJob?.cancel()
        mediaSearchJob = lifecycleScope.launch {
            val readyState = withTimeoutOrNull(8_000L) {
                viewModel.uiState.first {
                    it.hasLoadedCatalog ||
                        it.visibleChannels.isNotEmpty() ||
                        it.showOnDemandTab ||
                        !it.isSyncing
                }
            } ?: viewModel.uiState.value

            val q = request.query
            if (q.isBlank()) {
                viewModel.selectSection(
                    when {
                        request.preferVod && readyState.showOnDemandTab -> NavSection.VOD_LIBRARY
                        isTvDevice -> NavSection.TV_GUIDE
                        else -> NavSection.ALL_CHANNELS
                    },
                )
                return@launch
            }

            if (!request.preferVod) {
                val matchedChannel = findBestSearchChannelMatch(readyState.visibleChannels, q)
                if (matchedChannel != null) {
                    viewModel.handleDeepLinkChannel(matchedChannel.channelId)
                    return@launch
                }
                val epgHits = runSuspendCatching { viewModel.searchGuidePrograms(q, includeCatchupDays = 0, limit = 10) }
                    .getOrDefault(emptyList())
                val nowSec = System.currentTimeMillis() / 1000L
                val liveHit = epgHits.firstOrNull { nowSec in it.program.startEpochSec..it.program.endEpochSec }
                    ?: epgHits.firstOrNull()
                if (liveHit != null) {
                    viewModel.handleDeepLinkChannel(liveHit.channel.channelId)
                    return@launch
                }
            }

            val rules = com.dialbird.app.data.config.ParentalGate.forExternalLauncher(readyState.parent)
            if (!(rules.restricted && rules.lockReplays)) {
                val replayMatch = readyState.sportsReplays.firstOrNull {
                    it.title.contains(q, ignoreCase = true)
                }
                if (replayMatch != null) {
                    viewModel.handleDeepLinkReplay(replayMatch.replayId)
                    return@launch
                }
            }

            if (readyState.showOnDemandTab) {
                if (readyState.enabledModules.plex && readyState.plex.isConfigured) {
                    viewModel.selectSection(NavSection.VOD_LIBRARY)
                    viewModel.searchPlex(q)
                    return@launch
                }
                if (readyState.enabledModules.jellyfin && readyState.jellyfin.isConfigured) {
                    viewModel.selectSection(NavSection.VOD_LIBRARY)
                    viewModel.updateJellyfinSearchQuery(q)
                    return@launch
                }
                if (readyState.enabledModules.iptvVod && readyState.iptvVodEnabled) {
                    viewModel.selectSection(NavSection.VOD_LIBRARY)
                    viewModel.updateIptvVodSearchQuery(q)
                    return@launch
                }
            }

            if (isTvDevice) {
                viewModel.store.openChannelSearch(q)
            } else {
                viewModel.selectSection(NavSection.ALL_CHANNELS)
                viewModel.setDirectorySearchQuery(q)
            }
        }
    }

    private fun handleExternalPlayerActivityResult(resultCode: Int, data: Intent?) {
        val snapshot = pendingExternalPlayerTarget
        pendingExternalPlayerTarget = null
        if (snapshot !is ExternalPlayerTargetSnapshot.ActiveTarget) return
        val parsed = ExternalPlayerLauncher.parseActivityResult(resultCode, data) ?: return
        val target = snapshot.target
        val profileId = snapshot.profileId
        val effectivePosMs = parsed.positionMs.coerceAtLeast(0L)
        val effectiveDurMs = parsed.durationMs.coerceAtLeast(0L)

        when (target) {
            is ActivePlaybackTarget.LiveChannel -> Unit
            is ActivePlaybackTarget.ReplayVod -> {
                val key = PlaybackProgressEntity.buildKey("replay", target.replay.replayId)
                updateLocalWatchProgressFromExternalPlayer(
                    profileId = profileId,
                    key = key,
                    itemType = "replay",
                    itemId = target.replay.replayId,
                    title = target.replay.title,
                    channelId = null,
                    positionMs = effectivePosMs,
                    durationMs = effectiveDurMs,
                    completed = parsed.completed,
                )
            }
            is ActivePlaybackTarget.CatchupProgram -> {
                val itemId = "${target.channel.channelId}:${target.program.providerStartEpochSec()}"
                val key = PlaybackProgressEntity.buildKey("catchup", itemId)
                val estDur = effectiveDurMs.takeIf { it > 0L }
                    ?: ((target.program.endEpochSec - target.program.startEpochSec).coerceAtLeast(0L) * 1000L)
                updateLocalWatchProgressFromExternalPlayer(
                    profileId = profileId,
                    key = key,
                    itemType = "catchup",
                    itemId = itemId,
                    title = target.program.title,
                    channelId = target.channel.channelId,
                    positionMs = effectivePosMs,
                    durationMs = estDur,
                    completed = parsed.completed,
                )
            }
            is ActivePlaybackTarget.IptvVodItem -> {
                val itemId = target.episode?.id ?: target.item.id
                val key = PlaybackProgressEntity.buildKey("iptv_vod", itemId)
                val legacyKey = PlaybackProgressEntity.buildKey("vod", itemId)
                val title = target.episode?.let { "${target.item.title} · S${it.seasonNumber}E${it.episodeNumber}" }
                    ?: target.item.title
                updateLocalWatchProgressFromExternalPlayer(
                    profileId = profileId,
                    key = key,
                    legacyKey = legacyKey,
                    itemType = "iptv_vod",
                    itemId = itemId,
                    title = title,
                    channelId = target.item.categoryName.takeIf { it.isNotBlank() },
                    positionMs = effectivePosMs,
                    durationMs = effectiveDurMs,
                    completed = parsed.completed,
                )
            }
            is ActivePlaybackTarget.JellyfinItemTarget -> {
                val curJf = viewModel.uiState.value.jellyfin
                val sameSession = curJf.isConfigured &&
                    viewModel.uiState.value.activeProfile.id == profileId &&
                    curJf.userId == snapshot.jellyfinUserId &&
                    curJf.serverUrl == snapshot.jellyfinServerUrl
                if (sameSession) {
                    viewModel.store.jellyfin.reportJellyfinProgressAsync(
                        plan = target.plan,
                        positionMs = effectivePosMs,
                        isPaused = true,
                        isTranscoding = target.usingTranscode,
                        stopped = parsed.completed,
                    )
                }
            }
            is ActivePlaybackTarget.PlexItemTarget -> {
                viewModel.viewModelScope.launch(Dispatchers.IO) {
                    runSuspendCatching {
                        viewModel.store.plexController.queueOfflineProgress(
                            ratingKey = target.item.ratingKey,
                            positionMs = effectivePosMs,
                            durationMs = effectiveDurMs,
                            markedWatched = parsed.completed,
                            expectedProfileId = profileId,
                            serverMachineIdOverride = snapshot.plexServerMachineId,
                            userUuidOverride = snapshot.plexUserUuid,
                        )
                        if (viewModel.uiState.value.enabledModules.plex &&
                            viewModel.store.plexController.flushOfflineProgressOutbox() > 0
                        ) {
                            withContext(Dispatchers.Main) {
                                viewModel.store.loadPlexHomeHubs(forceRefresh = true)
                            }
                        }
                    }
                }
            }
        }

        if (!parsed.completed && effectivePosMs > 0L && viewModel.uiState.value.activeProfile.id == profileId &&
            viewModel.store.activeTarget == target && viewModel.uiState.value.singlePlayer.isSinglePlayerOpen
        ) {
            viewModel.seekToSinglePlayer(effectivePosMs)
        }
    }

    private fun updateLocalWatchProgressFromExternalPlayer(
        profileId: String,
        key: String,
        legacyKey: String? = null,
        itemType: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean,
    ) {
        if (completed) {
            viewModel.store.clearWatchProgress(key, profileId)
            if (legacyKey != null) viewModel.store.clearWatchProgress(legacyKey, profileId)
            return
        }
        val shouldPersist = (durationMs > 0L && positionMs >= 5_000L) || (durationMs == 0L && positionMs >= 10_000L)
        if (!shouldPersist) return
        viewModel.viewModelScope.launch(Dispatchers.IO) {
            runSuspendCatching {
                DialbirdDatabase.getInstance(applicationContext).playbackProgressDao().upsert(
                    PlaybackProgressEntity(
                        profileId = profileId,
                        itemKey = key,
                        itemType = itemType,
                        itemId = itemId,
                        title = title,
                        channelId = channelId,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        updatedAtEpochMs = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        dismissedFromPip = false
        registerAfrDisplayListener()
        registerThermalStatusListener()
        if (!isTvDevice) {
            MediaPlaybackService.stop(this)
        }
        viewModel.onForegroundStart()
    }

    override fun onResume() {
        super.onResume()
        dismissedFromPip = false
        isActivityResumedState.value = true
        hasWindowFocusState.value = window?.decorView?.hasWindowFocus() ?: true
        motionEnabledState.value = readMotionEnabled()
        isVoiceSearchAvailableState.value = queryVoiceSearchAvailable()
        viewModel.setInPictureInPictureMode(isInPictureInPictureMode)
        revalidateAfrDisplayState(getActiveDisplay(), resetAppliedIfMismatched = true)
        displayRevalidateSeqState.intValue += 1
    }

    override fun onPause() {
        isActivityResumedState.value = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hasWindowFocusState.value = hasFocus
    }

    private fun readMotionEnabled(): Boolean = runCatching {
        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)

    override fun onStop() {
        unregisterThermalStatusListener()
        unregisterAfrDisplayListener()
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
            builder.setSeamlessResizeEnabled(true)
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

    private fun findActiveVideoSurfaces(root: View): List<Surface> {
        val surfaces = ArrayList<Surface>(2)
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val v = stack.removeLast()
            if (v is SurfaceView) {
                val s = v.holder?.surface
                if (s != null && s.isValid) {
                    surfaces.add(s)
                }
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    stack.addLast(v.getChildAt(i))
                }
            }
        }
        return surfaces
    }

    private fun applySeamlessFrameRateFallback(fpsFloat: Float) {
        if (fpsFloat <= 1f) return
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching { window.decorView.setRequestedFrameRate(fpsFloat) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (surface in findActiveVideoSurfaces(window.decorView)) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        surface.setFrameRate(
                            fpsFloat,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                            Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                        )
                    } else {
                        surface.setFrameRate(
                            fpsFloat,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        )
                    }
                }
            }
        }
    }

    private fun clearSeamlessFrameRateFallback() {
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching {
                window.decorView.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (surface in findActiveVideoSurfaces(window.decorView)) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= 34) {
                        surface.clearFrameRate()
                    } else {
                        surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                    }
                }
            }
        }
    }

    private fun applyTrueAfrMode(
        afrMode: AfrMode,
        videoFpsFloat: Float,
        videoActive: Boolean,
        afrSwitchDelayMs: Int,
        activeHdrFormat: String = "SDR",
        menuHold: Boolean = false,
    ) {
        if (menuHold) {
            // Defer AFR mode switches/resets while settings or overlay dialogs are open so TV
            // never black-screens mid-navigation.
            return
        }
        runCatching {
            val activeDisplay = getActiveDisplay()
            val currentMode = activeDisplay?.mode
            val activeModeId = currentMode?.modeId ?: -1

            if (videoActive && afrMode != AfrMode.OFF && videoFpsFloat <= 1f) {
                // Hold the current display refresh mode across initial channel-zap buffering
                // so a 24fps->24fps or 59.94fps zap doesn't flicker to 60Hz and back.
                return
            }

            val selection: AfrModeSelectionResult = if (!videoActive || afrMode == AfrMode.OFF || currentMode == null) {
                AfrModeSelectionResult(targetModeId = 0, selectedSpec = null, usedSeamlessArrFallback = false)
            } else {
                val rawSupported = activeDisplay.supportedModes?.map { it.toSpec() }.orEmpty()
                val currentSpec = currentMode.toSpec()
                val effectiveModes = if (rawSupported.any { it.modeId == currentSpec.modeId }) {
                    rawSupported
                } else {
                    rawSupported + currentSpec
                }
                revalidateAfrDisplayState(activeDisplay, resetAppliedIfMismatched = false)
                val baselineSpec = baselineDisplaySpec ?: effectiveModes.firstOrNull { it.modeId == baselineDisplayModeId } ?: currentSpec
                selectBestAfrDisplayMode(
                    afrMode = afrMode,
                    videoFpsFloat = videoFpsFloat,
                    videoActive = videoActive,
                    activeHdrFormat = activeHdrFormat,
                    currentMode = currentSpec,
                    baselineMode = baselineSpec,
                    supportedModes = effectiveModes,
                    whitelist = readAfrModeWhitelist(),
                )
            }

            val targetModeId = selection.targetModeId
            if (selection.usedSeamlessArrFallback && videoActive && videoFpsFloat > 1f) {
                applySeamlessFrameRateFallback(videoFpsFloat)
            } else {
                clearSeamlessFrameRateFallback()
            }

            if (shouldApplyDisplayModeChange(
                    targetModeId = targetModeId,
                    activeModeId = activeModeId,
                    lastAppliedDisplayModeId = lastAppliedDisplayModeId,
                    currentWindowPreferredModeId = window.attributes.preferredDisplayModeId,
                )
            ) {
                pendingAfrTargetModeId = 0
                lastAppliedDisplayModeId = targetModeId
                window.attributes = window.attributes.apply { preferredDisplayModeId = targetModeId }
                if (targetModeId != 0 && targetModeId != activeModeId && afrMode != AfrMode.SEAMLESS_ONLY && videoActive && afrSwitchDelayMs > 0) {
                    viewModel.applyAfrResyncPause(afrSwitchDelayMs)
                    pendingAfrTargetModeId = targetModeId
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

    private data class PipRestrictionKey(
        val effectiveParent: com.dialbird.app.data.config.ParentRules,
        val activeChannelId: String,
        val activeChannelCustomGroup: String?,
        val plexHomeSessionLocked: Boolean,
        val isCatchupPlayback: Boolean,
        val isReplayPlayback: Boolean,
    )

    internal data class DisplayModeSpec(
        val modeId: Int,
        val physicalWidth: Int,
        val physicalHeight: Int,
        val refreshRate: Float,
        val supportedHdrTypes: Set<Int> = emptySet(),
        val alternativeRefreshRates: Set<Float> = emptySet(),
    )

    internal data class AfrModeWhitelist(
        val allowedModeEntries: Set<String> = emptySet(),
        val allowedResolutions: Set<Pair<Int, Int>> = emptySet(),
        val allowedRefreshRatesHz: Set<Float> = emptySet(),
    ) {
        val isEmpty: Boolean
            get() = allowedModeEntries.isEmpty() && allowedResolutions.isEmpty() && allowedRefreshRatesHz.isEmpty()

        fun allows(spec: DisplayModeSpec): Boolean {
            if (allowedResolutions.isNotEmpty() && (spec.physicalWidth to spec.physicalHeight) !in allowedResolutions) {
                return false
            }
            if (allowedRefreshRatesHz.isNotEmpty() && allowedRefreshRatesHz.none { isWithinAfrTolerance(spec.refreshRate, it) }) {
                return false
            }
            if (allowedModeEntries.isNotEmpty()) {
                val matchedEntry = allowedModeEntries.any { entry ->
                    val atIdx = entry.indexOf('@')
                    if (atIdx > 0) {
                        val resPart = entry.substring(0, atIdx)
                        val hzPart = entry.substring(atIdx + 1).toFloatOrNull()
                        val res = parseResolutionToken(resPart)
                        res != null && hzPart != null &&
                            res.first == spec.physicalWidth &&
                            res.second == spec.physicalHeight &&
                            isWithinAfrTolerance(spec.refreshRate, hzPart)
                    } else {
                        val res = parseResolutionToken(entry)
                        if (res != null) {
                            res.first == spec.physicalWidth && res.second == spec.physicalHeight
                        } else {
                            val hz = entry.removePrefix("@").toFloatOrNull()
                            hz != null && isWithinAfrTolerance(spec.refreshRate, hz)
                        }
                    }
                }
                if (!matchedEntry) return false
            }
            return true
        }
    }

    internal data class AfrModeSelectionResult(
        val targetModeId: Int,
        val selectedSpec: DisplayModeSpec?,
        val usedSeamlessArrFallback: Boolean,
    )

    internal data class MediaPlaySearchRequest(
        val query: String,
        val mediaFocus: String,
        val preferVod: Boolean,
    )

    companion object {
        private const val ACTION_PIP_TOGGLE_PAUSE = "com.dialbird.app.action.PIP_TOGGLE_PAUSE"
        internal const val PREF_AFR_MODE_WHITELIST = "afr_mode_whitelist"
        internal const val PREF_AFR_ALLOWED_RESOLUTIONS = "afr_allowed_resolutions"
        internal const val PREF_AFR_ALLOWED_REFRESH_RATES = "afr_allowed_refresh_rates"
        internal const val MAX_AFR_RELATIVE_DIFF = 0.0011f // 0.11% tolerance (e.g. 23.976 vs 24.000)

        @Volatile
        private var coilConfigured = false

        internal fun isWithinAfrTolerance(modeRefreshHz: Float, targetHz: Float): Boolean {
            if (modeRefreshHz <= 0f || targetHz <= 0f) return false
            return abs(modeRefreshHz - targetHz) <= targetHz * MAX_AFR_RELATIVE_DIFF
        }

        internal fun parseResolutionToken(raw: String): Pair<Int, Int>? {
            val parts = raw.trim().lowercase(Locale.ROOT).split('x')
            if (parts.size != 2) return null
            val w = parts[0].toIntOrNull() ?: return null
            val h = parts[1].toIntOrNull() ?: return null
            return if (w > 0 && h > 0) w to h else null
        }

        internal fun parseAfrWhitelist(
            entriesRaw: Set<String> = emptySet(),
            resolutionsRaw: Set<String> = emptySet(),
            refreshRatesRaw: Set<String> = emptySet(),
        ): AfrModeWhitelist {
            val cleanEntries = entriesRaw.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val parsedRes = resolutionsRaw.asSequence().mapNotNull(::parseResolutionToken).toSet()
            val parsedRates = refreshRatesRaw.asSequence()
                .mapNotNull { it.trim().removeSuffix("hz").removeSuffix("Hz").trim().toFloatOrNull() }
                .filter { it > 1f }
                .toSet()
            return AfrModeWhitelist(
                allowedModeEntries = cleanEntries,
                allowedResolutions = parsedRes,
                allowedRefreshRatesHz = parsedRates,
            )
        }

        internal fun findMatchingMode(
            modes: List<DisplayModeSpec>,
            target: DisplayModeSpec,
        ): DisplayModeSpec? =
            modes.firstOrNull {
                it.physicalWidth == target.physicalWidth &&
                    it.physicalHeight == target.physicalHeight &&
                    isWithinAfrTolerance(it.refreshRate, target.refreshRate)
            }

        internal fun requiredHdrTypeForFormat(hdrFormat: String): Int? {
            val norm = hdrFormat.trim().lowercase(Locale.ROOT)
            return when {
                norm.isEmpty() || norm == "sdr" -> null
                "dolby" in norm || norm == "dv" -> Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION
                "hdr10+" in norm || "hdr10plus" in norm -> Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS
                "hdr10" in norm -> Display.HdrCapabilities.HDR_TYPE_HDR10
                "hlg" in norm -> Display.HdrCapabilities.HDR_TYPE_HLG
                "hdr" in norm -> -1
                else -> null
            }
        }

        internal fun hdrSafetyTier(
            modeHdrTypes: Set<Int>,
            activeHdrFormat: String,
            anyModeReportsHdr: Boolean,
        ): Int {
            val requiredType = requiredHdrTypeForFormat(activeHdrFormat) ?: return 0
            if (!anyModeReportsHdr) return 0
            if (requiredType == -1) {
                return if (modeHdrTypes.any { it > 0 }) 0 else 3
            }
            return when {
                requiredType in modeHdrTypes -> 0
                requiredType == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS &&
                    Display.HdrCapabilities.HDR_TYPE_HDR10 in modeHdrTypes -> 1
                modeHdrTypes.any { it > 0 } -> 2
                else -> 3
            }
        }

        internal fun selectBestAfrDisplayMode(
            afrMode: AfrMode,
            videoFpsFloat: Float,
            videoActive: Boolean,
            activeHdrFormat: String = "SDR",
            currentMode: DisplayModeSpec?,
            baselineMode: DisplayModeSpec? = currentMode,
            supportedModes: List<DisplayModeSpec>,
            whitelist: AfrModeWhitelist = AfrModeWhitelist(),
        ): AfrModeSelectionResult {
            if (!videoActive || afrMode == AfrMode.OFF || currentMode == null || videoFpsFloat <= 1f) {
                return AfrModeSelectionResult(0, baselineMode ?: currentMode, usedSeamlessArrFallback = false)
            }
            val effectiveModes = if (supportedModes.any { it.modeId == currentMode.modeId }) {
                supportedModes
            } else {
                supportedModes + currentMode
            }
            val baseSpec = baselineMode ?: currentMode
            val baseRes = baseSpec.physicalWidth to baseSpec.physicalHeight
            val sameResFallback = effectiveModes.filter {
                it.physicalWidth == baseRes.first && it.physicalHeight == baseRes.second
            }
            val resolutionPool = if (whitelist.allowedResolutions.isNotEmpty() || whitelist.allowedModeEntries.isNotEmpty()) {
                effectiveModes.filter { whitelist.allows(it) }.ifEmpty { sameResFallback }
            } else {
                sameResFallback.filter { whitelist.allows(it) }.ifEmpty { sameResFallback }
            }

            val seamlessRates = buildSet {
                add(currentMode.refreshRate)
                addAll(currentMode.alternativeRefreshRates)
                add(baseSpec.refreshRate)
                addAll(baseSpec.alternativeRefreshRates)
            }

            val candidates = if (afrMode == AfrMode.SEAMLESS_ONLY) {
                resolutionPool.filter { mode -> seamlessRates.any { rate -> isWithinAfrTolerance(mode.refreshRate, rate) } }
            } else {
                resolutionPool
            }

            val anyModeReportsHdr = effectiveModes.any { mode -> mode.supportedHdrTypes.any { it > 0 } }
            var bestMode: DisplayModeSpec? = null
            var bestScore = Float.MAX_VALUE
            for (mode in candidates) {
                val hdrTier = hdrSafetyTier(mode.supportedHdrTypes, activeHdrFormat, anyModeReportsHdr)
                val isSeamless = seamlessRates.any { rate -> isWithinAfrTolerance(mode.refreshRate, rate) }
                val resPenalty = if (mode.physicalWidth == baseRes.first && mode.physicalHeight == baseRes.second) 0f else 0.5f
                val seamlessPenalty = if (isSeamless) 0f else 0.05f
                for (mult in 1..5) {
                    val targetHz = videoFpsFloat * mult
                    if (isWithinAfrTolerance(mode.refreshRate, targetHz)) {
                        val relDiff = abs(mode.refreshRate - targetHz) / targetHz
                        val score = hdrTier * 1000f + (mult - 1) * 0.25f + seamlessPenalty + resPenalty + relDiff * 100f
                        if (score < bestScore) {
                            bestScore = score
                            bestMode = mode
                        }
                    }
                }
            }

            // Disney+ P1: Refuse switching to an SDR-only mode when active stream is HDR and
            // current/baseline mode preserves HDR capability.
            if (bestMode != null && anyModeReportsHdr && requiredHdrTypeForFormat(activeHdrFormat) != null) {
                val bestHdrTier = hdrSafetyTier(bestMode.supportedHdrTypes, activeHdrFormat, true)
                val currentHdrTier = hdrSafetyTier(currentMode.supportedHdrTypes, activeHdrFormat, true)
                val baselineHdrTier = hdrSafetyTier(baseSpec.supportedHdrTypes, activeHdrFormat, true)
                val minRetainedTier = minOf(currentHdrTier, baselineHdrTier)
                if (bestHdrTier == 3 && minRetainedTier < 3) {
                    bestMode = null
                }
            }

            if (afrMode == AfrMode.SEAMLESS_ONLY && bestMode == null) {
                return AfrModeSelectionResult(targetModeId = 0, selectedSpec = null, usedSeamlessArrFallback = true)
            }
            return AfrModeSelectionResult(
                targetModeId = bestMode?.modeId ?: 0,
                selectedSpec = bestMode,
                usedSeamlessArrFallback = false,
            )
        }

        internal fun shouldApplyDisplayModeChange(
            targetModeId: Int,
            activeModeId: Int,
            lastAppliedDisplayModeId: Int,
            currentWindowPreferredModeId: Int = lastAppliedDisplayModeId,
        ): Boolean = if (targetModeId > 0) {
            targetModeId != activeModeId ||
                targetModeId != lastAppliedDisplayModeId ||
                currentWindowPreferredModeId != targetModeId
        } else {
            lastAppliedDisplayModeId != 0 || currentWindowPreferredModeId != 0
        }

        private fun projectPlaybackWindowState(
            state: MainUiState,
            playbackActive: Boolean,
        ): PlaybackWindowState {
            val isCasting = state.cast.isConnected
            val isMultiViewVideoActive = state.activeSection == NavSection.MULTI_VIEW &&
                state.multiView.tileChannels.isNotEmpty()
            val playingVideo = (!isCasting && state.singlePlayer.isSinglePlayerOpen) || isMultiViewVideoActive
            val keepOn = (playbackActive && !isCasting) || state.lanSetup.isActive
            return PlaybackWindowState(
                videoActive = playingVideo,
                keepScreenOn = keepOn,
                isSingleOpen = state.singlePlayer.isSinglePlayerOpen,
                isSinglePaused = state.singlePlayer.isPaused,
                isCasting = state.cast.isConnectingOrConnected,
                videoAspect = PipAspectSpec(
                    width = state.singlePlayer.decodedWidth,
                    height = state.singlePlayer.decodedHeight,
                    displayAspectRatio = state.singlePlayer.displayAspectRatio,
                    fpsFloat = state.singlePlayer.decodedFpsFloat,
                    aspectMode = state.singlePlayer.aspectMode,
                ),
                afrMode = state.afrMode,
                afrScope = state.afrScope,
                isLivePlayback = state.singlePlayer.isLiveStream,
                afrSwitchDelayMs = state.afrSwitchDelayMs,
                isInPip = state.isInPictureInPictureMode,
                menuHoldFromUi = shouldHoldAfrForUiState(state),
                pipRestrictionKey = PipRestrictionKey(
                    effectiveParent = state.effectiveParentRules,
                    activeChannelId = state.singlePlayer.activeChannelId,
                    activeChannelCustomGroup = state.channelPrefs[state.singlePlayer.activeChannelId]?.customGroup,
                    plexHomeSessionLocked = state.plex.homeSessionLocked,
                    isCatchupPlayback = state.singlePlayer.isCatchupPlayback,
                    isReplayPlayback = state.singlePlayer.isReplayPlayback,
                ),
                isMultiViewVideoActive = isMultiViewVideoActive,
            )
        }

        private fun projectThemeAndWindowSlice(state: MainUiState): ThemeAndWindowSlice =
            ThemeAndWindowSlice(
                themeMode = state.themeMode,
                themeLightStartMin = state.themeLightStartMin,
                themeDarkStartMin = state.themeDarkStartMin,
                useDeviceLocalTimezone = state.useDeviceLocalTimezone,
                manualTimezoneId = state.manualTimezoneId,
                parentalUnlocked = state.parent.enabled && state.parent.unlocked,
            )

        internal fun shouldHoldAfrForUiState(st: MainUiState): Boolean =
            shouldHoldAfrTransition(
                activeSection = st.activeSection,
                showOnboardingOverlay = st.showOnboardingOverlay,
                showProfilePicker = st.showProfilePicker,
                showCastCredentialWarning = st.showCastCredentialWarning,
                lanSetupActive = st.lanSetup.isActive,
                hasActiveReminderBanner = st.activeReminderBanner != null,
                hasCatchupDiagnosticsOpen = st.catchupDiagnostics.isLoading || st.catchupDiagnostics.report != null,
                hasWindowFocus = true,
                isResumed = true,
                isInPip = false,
            )

        internal fun shouldHoldAfrTransition(
            activeSection: NavSection,
            showOnboardingOverlay: Boolean,
            showProfilePicker: Boolean,
            showCastCredentialWarning: Boolean,
            lanSetupActive: Boolean,
            hasActiveReminderBanner: Boolean,
            hasCatchupDiagnosticsOpen: Boolean,
            hasWindowFocus: Boolean,
            isResumed: Boolean,
            isInPip: Boolean,
        ): Boolean = activeSection == NavSection.SETTINGS ||
            showOnboardingOverlay ||
            showProfilePicker ||
            showCastCredentialWarning ||
            lanSetupActive ||
            hasActiveReminderBanner ||
            hasCatchupDiagnosticsOpen ||
            (!hasWindowFocus && isResumed && !isInPip)

        internal fun parseMediaPlayFromSearchExtras(
            action: String?,
            mediaFocus: String?,
            queryExtra: String?,
            titleExtra: String?,
            textExtra: String?,
            dataUriString: String?,
        ): MediaPlaySearchRequest? {
            if (action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return null
            val uriFallback = dataUriString?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                runCatching {
                    val uri = java.net.URI(raw)
                    val queryParams = uri.rawQuery?.split('&')
                        ?.mapNotNull { pair ->
                            val idx = pair.indexOf('=')
                            if (idx <= 0) {
                                null
                            } else {
                                val k = java.net.URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                                val v = java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                                k to v
                            }
                        }?.toMap().orEmpty()
                    queryParams["q"]
                        ?: queryParams["query"]
                        ?: uri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                }.getOrNull()
            }
            val query = listOf(queryExtra, titleExtra, textExtra, uriFallback)
                .firstOrNull { !it.isNullOrBlank() }
                ?.trim()
                .orEmpty()
            val focus = mediaFocus?.trim().orEmpty()
            val focusLower = focus.lowercase(Locale.ROOT)
            val preferVod = "movie" in focusLower ||
                "episode" in focusLower ||
                "series" in focusLower ||
                "tv-episode" in focusLower ||
                focusLower == "vnd.android.cursor.item/video"
            return MediaPlaySearchRequest(
                query = query,
                mediaFocus = focus,
                preferVod = preferVod,
            )
        }

        internal fun findBestSearchChannelMatch(
            channels: List<ChannelEntity>,
            query: String,
        ): ChannelEntity? {
            val clean = query.trim()
            if (clean.isEmpty() || channels.isEmpty()) return null
            val cleanLower = clean.lowercase(Locale.ROOT)
            val queryNumber = cleanLower.removePrefix("channel").trim().toIntOrNull()
            return channels.firstOrNull {
                it.title.equals(clean, ignoreCase = true) ||
                    it.callSign.equals(clean, ignoreCase = true) ||
                    it.tvgName.equals(clean, ignoreCase = true)
            } ?: queryNumber?.let { num ->
                channels.firstOrNull { it.channelNumber == num }
            } ?: channels.firstOrNull {
                it.title.lowercase(Locale.ROOT).startsWith(cleanLower) ||
                    it.callSign.lowercase(Locale.ROOT).startsWith(cleanLower)
            } ?: channels.filter {
                it.title.contains(clean, ignoreCase = true) ||
                    it.network.contains(clean, ignoreCase = true)
            }.singleOrNull()
        }

        internal fun shouldRefreshBaselineDisplayMode(
            baselineDisplayId: Int,
            activeDisplayId: Int,
            baselineDisplayModeId: Int,
            lastAppliedDisplayModeId: Int,
            currentModeId: Int,
            currentWidth: Int,
            currentHeight: Int,
            baselineWidth: Int?,
            baselineHeight: Int?,
        ): Boolean {
            if (baselineDisplayId != activeDisplayId || baselineDisplayModeId <= 0) return true
            if (baselineWidth == null || baselineHeight == null) return true
            if (currentWidth != baselineWidth || currentHeight != baselineHeight) return true
            if (lastAppliedDisplayModeId <= 0 && baselineDisplayModeId != currentModeId) return true
            return false
        }
    }
}
