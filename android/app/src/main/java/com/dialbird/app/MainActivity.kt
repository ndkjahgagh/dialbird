package com.dialbird.app

import android.app.PictureInPictureUiState
import android.app.UiModeManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.family.FamilyEntry
import com.dialbird.app.family.FamilySession
import com.dialbird.app.ui.LocalAdultSession
import com.dialbird.app.ui.LocalReturnToFamily
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.LocalCastChannel
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchDvrFolderPicker
import com.dialbird.app.ui.LocalLaunchLocalMediaFilePicker
import com.dialbird.app.ui.LocalLaunchLocalMediaFolderPicker
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.LocalShowCastPicker
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.activeLocale
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMotionEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Thin Android Activity shell hosting Compose content and delegating AFR display control,
 * PiP / background audio FGS handoff, deep links / Assistant search / SAF pickers, and thermal
 * monitoring to dedicated collaborators ([AfrDisplayController], [PipWindowController],
 * [DeepLinkAndSearchRouter], [ThermalMonitor]).
 */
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
        val appLanguageTag: String = "",
        val parentalUnlocked: Boolean = false,
    )

    private data class PipAspectSpec(
        val width: Int = 0,
        val height: Int = 0,
        val displayAspectRatio: Float = 16f / 9f,
        val fpsFloat: Float = 0f,
        val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    )

    private data class PipRestrictionKey(
        val effectiveParent: com.dialbird.app.data.config.ParentRules,
        val activeChannelId: String,
        val activeChannelCustomGroup: String?,
        val plexHomeSessionLocked: Boolean,
        val isCatchupPlayback: Boolean,
        val isReplayPlayback: Boolean,
    )

    private val viewModel: MainViewModel by viewModels()
    private val family: FamilySession by viewModels()
    private var playerStarted = false
    private var restarting = false

    // Finish the previous task, including its ViewModelStore, rather than drawing
    // an access screen over a still-interactive adult playback session.
    private fun restartIfStale(incoming: Intent? = null): Boolean {
        if (restarting) return true
        if (!family.requiresTimeout) {
            family.stoppedAt = null
            return false
        }
        if (family.adult && !isTvDevice && com.dialbird.app.player.MediaPlaybackService.isRunning) {
            family.stoppedAt = null
            return false
        }
        if (!family.stale(android.os.SystemClock.elapsedRealtime())) return false
        restartAtGate(incoming)
        return true
    }

    private fun restartAtGate(incoming: Intent? = null, library: Boolean = false) {
        if (restarting) return
        restarting = true
        val restart = Intent.makeRestartActivityTask(componentName)
        // Never copy caller flags, ClipData, grants, or a prior session's intent.
        if (incoming != null && (incoming.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            restart.action = incoming.action
            restart.data = incoming.data
            for (key in listOf(
                android.provider.MediaStore.EXTRA_MEDIA_FOCUS, android.provider.MediaStore.EXTRA_MEDIA_TITLE,
                android.app.SearchManager.QUERY, Intent.EXTRA_TEXT,
                ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN, ReminderAlarmReceiver.EXTRA_REMINDER_ID,
                ReminderAlarmReceiver.EXTRA_REMINDER_CHANNEL_ID, ReminderAlarmReceiver.EXTRA_REMINDER_GAME_ID,
            )) incoming.getStringExtra(key)?.let { restart.putExtra(key, it) }
            ReminderAlarmReceiver.extractReminderTriggerEpochSec(incoming)?.let {
                restart.putExtra(ReminderAlarmReceiver.EXTRA_REMINDER_TRIGGER_EPOCH_SEC, it)
            }
        }
        if (library) restart.putExtra("com.dialbird.app.SHOW_OFFLINE_LIBRARY", true)
        startActivity(restart)
        finish()
    }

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

    private val isVoiceSearchAvailableState = mutableStateOf(false)
    private val motionEnabledState = mutableStateOf(true)
    private val hasWindowFocusState = mutableStateOf(true)
    private val isActivityResumedState = mutableStateOf(false)
    private val displayRevalidateSeqState = mutableIntStateOf(0)

    // Registered before STARTED (property initialization) so ActivityResultLaunchers are always attached.
    private val deepLinkRouter by lazy {
        DeepLinkAndSearchRouter(
            activity = this,
            viewModelProvider = { viewModel },
            isTvDeviceProvider = { isTvDevice },
        )
    }

    private val afrController: AfrDisplayController by lazy {
        AfrDisplayController(
            activity = this,
            onApplyResyncPause = { delayMs -> viewModel.applyAfrResyncPause(delayMs) },
            onCompleteResyncPauseNow = { viewModel.completeAfrResyncPauseNow() },
            onDisplayRevalidateRequested = { displayRevalidateSeqState.intValue += 1 },
        )
    }

    private val pipController: PipWindowController by lazy {
        PipWindowController(
            activity = this,
            viewModel = viewModel,
            isTvDevice = isTvDevice,
            hasPipFeature = hasPipFeature,
            onBackgroundAudioStopped = {
                if (family.adult &&
                    !isChangingConfigurations &&
                    !isFinishing &&
                    !restarting &&
                    !isInPictureInPictureMode &&
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) {
                    family.stoppedAt = android.os.SystemClock.elapsedRealtime()
                }
            },
        )
    }

    private val thermalMonitor: ThermalMonitor by lazy { ThermalMonitor(this) }

    override fun launchExternalPlayerForResult(intent: Intent): Boolean =
        deepLinkRouter.launchExternalPlayerForResult(intent)

    internal fun captureExternalPlayerLaunchTarget(store: DialbirdStore, channel: ChannelEntity? = null) =
        deepLinkRouter.captureExternalPlayerLaunchTarget(store, channel)

    internal fun clearPendingExternalPlayerTarget() =
        deepLinkRouter.clearPendingExternalPlayerTarget()

    fun launchVoiceSearch(prompt: String? = null, onResult: (String) -> Unit) =
        deepLinkRouter.launchVoiceSearch(prompt, onResult)

    fun launchDvrFolderPicker(onResult: (String?) -> Unit = {}) =
        deepLinkRouter.launchDvrFolderPicker(onResult)

    /** G01: Strictly read-only SAF tree picker for Local Media folders. */
    fun launchLocalMediaFolderPicker(onResult: (String?) -> Unit = {}) =
        deepLinkRouter.launchLocalMediaFolderPicker(onResult)

    /** G01: Strictly read-only SAF single-file picker for Local Media files. */
    fun launchLocalMediaFilePicker(onResult: (String?) -> Unit = {}) =
        deepLinkRouter.launchLocalMediaFilePicker(onResult)

    fun enterPip() = pipController.enterPip()

    internal fun supportsSavedPip(): Boolean = pipController.isPipEnabledForCurrentDevice()

    internal fun setSavedPipPlayer(player: com.dialbird.app.ui.PlatformSavedRecordingPlayer, attached: Boolean) =
        pipController.setSavedPlayer(player, attached)

    private fun queryVoiceSearchAvailable(): Boolean = runCatching {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(packageManager) != null
    }.getOrDefault(false)

    private fun readMotionEnabled(): Boolean = runCatching {
        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        motionEnabledState.value = readMotionEnabled()
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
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
        // The offline surface owns no player store, provider, Cast, voice or external
        // intent handlers. No launcher extra can request the adult route.
        if (!family.adult) {
            setContent {
                val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                val locale = remember(configuration) { DialbirdLocales.activeLocale(this@MainActivity) }
                val localized = remember(configuration, locale) { Configuration(configuration).apply { setLocale(locale) } }
                CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalConfiguration provides localized,
                    LocalAdultSession provides false,
                    LocalIsTvDevice provides isTvDevice,
                    LocalMotionEnabled provides motionEnabledState.value,
                ) {
                    val dark = androidx.compose.foundation.isSystemInDarkTheme()
                    val palette = if (dark) com.dialbird.app.ui.theme.CinemaGlassDarkPalette
                        else com.dialbird.app.ui.theme.CinemaGlassLightPalette
                    LaunchedEffect(palette) {
                        window.setBackgroundDrawable(palette.canvas.toArgb().toDrawable())
                        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
                        ctrl.isAppearanceLightStatusBars = !dark
                        ctrl.isAppearanceLightNavigationBars = !dark
                    }
                    DialbirdAppTheme(palette = palette, locale = locale) {
                        FamilyEntry(
                            session = family,
                            startInLibrary = intent.getBooleanExtra("com.dialbird.app.SHOW_OFFLINE_LIBRARY", false),
                            onOpen = {
                                if (!family.adult && !isFinishing && !restarting) {
                                    family.adult = true
                                    family.pendingLaunch = true
                                    recreate()
                                }
                            },
                            onExit = { finish() },
                        )
                    }
                }
            }
            return
        }
        playerStarted = true
        com.dialbird.app.ui.settings.FeedbackEvents.record(com.dialbird.app.ui.settings.FeedbackEvents.Event.APP_OPENED)
        viewModel.configureDeviceFormFactor(
            isTv = isTvDevice,
            pipSupported = supportsHandheldPip,
        )
        deepLinkRouter.restoreInstanceState(savedInstanceState)
        deepLinkRouter.observeExternalPlayerLaunchEvents()
        if (savedInstanceState == null || family.pendingLaunch) {
            family.pendingLaunch = false
            deepLinkRouter.handleIncomingIntent(intent, isNewIntent = false)
        }
        pipController.registerReceivers()
        val initialAfrSignal = afrSignal(viewModel.playbackEngine.slots.value[0])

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
            val playbackWindow by playbackWindowFlow.collectAsStateWithLifecycle(
                initialValue = projectPlaybackWindowState(initialState, initialPlaybackActive),
            )
            val themeSliceFlow = remember(viewModel) {
                viewModel.uiState
                    .map(::projectThemeAndWindowSlice)
                    .distinctUntilChanged()
            }
            val themeSlice by themeSliceFlow.collectAsStateWithLifecycle(
                initialValue = projectThemeAndWindowSlice(initialState),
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
            val activeSignal by remember(viewModel) {
                viewModel.playbackEngine.slots
                    .map { slots -> afrSignal(slots[0]) }
                    .distinctUntilChanged()
            }.collectAsStateWithLifecycle(
                initialValue = initialAfrSignal,
            )
            val activeHdrFormat = activeSignal.hdrFormat
            val isRadio = activeSignal.radioChannelId == pipRestrictionKey.activeChannelId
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
                isRadio,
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
                val afrActiveForStream = isSingleOpen && !isRadio && !isInPip && !isCasting && afrScope.appliesTo(isLivePlayback)
                afrController.applyTrueAfrMode(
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
                    pipController.updatePipParams()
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
            val tzRev = com.dialbird.app.ui.theme.SystemTimeZoneRevision.current
            val activeThemeTz = remember(useDeviceTz, manualTz, tzRev) {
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
                    )
                }
            }
            val isTvImmersiveMultiView = isTvDevice && isMultiViewVideoActive && !isSinglePlayerOpen
            val useDarkSystemBars = activePalette.isDark || isSinglePlayerOpen || isTvImmersiveMultiView

            val localConfig = androidx.compose.ui.platform.LocalConfiguration.current
            val canForceOrientation = !isTvDevice &&
                !isInMultiWindowMode &&
                !(Build.VERSION.SDK_INT >= 36 && localConfig.smallestScreenWidthDp >= 600)

            val voiceSearchInvoker = remember { { prompt: String?, onResult: (String) -> Unit -> launchVoiceSearch(prompt, onResult) } }
            val dvrFolderInvoker = remember { { onResult: (String?) -> Unit -> launchDvrFolderPicker(onResult) } }
            val onEnterPipCb = remember { { enterPip() } }
            val onVideoBoundsChangeCb = remember { { bounds: Rect? -> pipController.onVideoBoundsChanged(bounds) } }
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
            val castChannelCb: ((ChannelEntity) -> Unit)? = remember(isTvDevice, activePalette.isDark) {
                if (isTvDevice) null
                else ({ ch -> viewModel.requestCastChannel(ch, this@MainActivity, activePalette.isDark) })
            }

            val effectiveIsTvDevice by remember(viewModel, isTvDevice) {
                viewModel.uiState.map { it.isTvDevice }.distinctUntilChanged()
            }.collectAsStateWithLifecycle(initialValue = isTvDevice)

            val locale = remember(themeSlice.appLanguageTag, localConfig) {
                DialbirdLocales.activeLocale(this@MainActivity)
            }
            val resourceConfig = remember(localConfig, locale) {
                Configuration(localConfig).apply { setLocale(locale) }
            }
            CompositionLocalProvider(
                androidx.compose.ui.platform.LocalConfiguration provides resourceConfig,
                LocalAdultSession provides true,
                LocalVideoSurfaceFrameRates provides afrController.videoSurfaceFrameRates,
                LocalReturnToFamily provides { restartAtGate(library = true) },
                LocalLaunchVoiceSearch provides voiceSearchInvoker,
                LocalIsVoiceSearchAvailable provides isVoiceSearchAvailableState.value,
                LocalLaunchDvrFolderPicker provides dvrFolderInvoker,
                LocalLaunchLocalMediaFolderPicker provides { cb -> launchLocalMediaFolderPicker(cb) },
                LocalLaunchLocalMediaFilePicker provides { cb -> launchLocalMediaFilePicker(cb) },
                LocalShowCastPicker provides showCastPickerCb,
                LocalCastChannel provides castChannelCb,
                LocalIsTvDevice provides effectiveIsTvDevice,
                LocalMotionEnabled provides motionEnabledState.value,
                com.dialbird.app.ui.theme.LocalCanForceOrientation provides canForceOrientation,
            ) {
                DialbirdAppTheme(palette = activePalette, locale = locale) {
                    val resolvedCanvas = com.dialbird.app.ui.theme.LocalDialbirdColors.current.canvas
                    // Sync Android window background to resolved Cinema Glass canvas.
                    LaunchedEffect(resolvedCanvas, useDarkSystemBars, isSinglePlayerOpen, isTvImmersiveMultiView) {
                        val bgArgb = if (isSinglePlayerOpen || isTvImmersiveMultiView) {
                            android.graphics.Color.BLACK
                        } else {
                            resolvedCanvas.toArgb()
                        }
                        window.setBackgroundDrawable(bgArgb.toDrawable())
                        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
                        ctrl.isAppearanceLightStatusBars = !useDarkSystemBars
                        ctrl.isAppearanceLightNavigationBars = !useDarkSystemBars
                    }
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = if (isSinglePlayerOpen || isTvImmersiveMultiView) Color.Transparent else resolvedCanvas,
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (playerStarted) deepLinkRouter.saveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (restartIfStale(intent)) return
        setIntent(intent)
        if (!playerStarted) return
        deepLinkRouter.handleIncomingIntent(intent, isNewIntent = true)
    }

    private var lastKnownTimeZoneId: String = java.util.TimeZone.getDefault().id
    private var timeZoneReceiverRegistered: Boolean = false
    private val timeZoneChangeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) {
                syncSystemTimeZoneRevision()
            }
        }
    }

    private fun syncSystemTimeZoneRevision(force: Boolean = false) {
        val currentId = java.util.TimeZone.getDefault().id
        if (force || currentId != lastKnownTimeZoneId) {
            lastKnownTimeZoneId = currentId
            com.dialbird.app.ui.theme.SystemTimeZoneRevision.bump()
        }
    }

    override fun onStart() {
        super.onStart()
        if (restartIfStale()) return
        family.stoppedAt = null
        if (!playerStarted) return
        if (!timeZoneReceiverRegistered) {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                timeZoneChangeReceiver,
                android.content.IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            timeZoneReceiverRegistered = true
        }
        afrController.registerDisplayListener()
        thermalMonitor.register()
        pipController.onStart()
        com.dialbird.app.player.IptvPlayerPool.notifyHostForeground()
        com.dialbird.app.player.AndroidMpvPlaybackEngine.notifyHostForeground()
        com.dialbird.app.recording.RecordingScheduler.startForegroundDueWatcher(applicationContext, lifecycleScope)
        viewModel.onForegroundStart()
    }

    override fun onResume() {
        super.onResume()
        if (!playerStarted || restarting) return
        syncSystemTimeZoneRevision()
        isActivityResumedState.value = true
        hasWindowFocusState.value = window?.decorView?.hasWindowFocus() ?: true
        motionEnabledState.value = readMotionEnabled()
        // Query PackageManager off the Main thread (APP-P2-1).
        lifecycleScope.launch(Dispatchers.IO) {
            val available = queryVoiceSearchAvailable()
            withContext(Dispatchers.Main) {
                isVoiceSearchAvailableState.value = available
            }
        }
        afrController.refreshWhitelistAsync(lifecycleScope)
        pipController.onResume()
        afrController.revalidateOnResume()
    }

    override fun onPause() {
        isActivityResumedState.value = false
        if (playerStarted) pipController.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hasWindowFocusState.value = hasFocus
    }

    override fun onStop() {
        if (!playerStarted) {
            if (family.requiresTimeout && !isChangingConfigurations && !isFinishing && !restarting && !isInPictureInPictureMode) {
                family.stoppedAt = android.os.SystemClock.elapsedRealtime()
            }
            super.onStop()
            return
        }
        if (timeZoneReceiverRegistered) {
            runCatching { unregisterReceiver(timeZoneChangeReceiver) }
            timeZoneReceiverRegistered = false
        }
        thermalMonitor.unregister()
        afrController.unregisterDisplayListener()
        val keepingBackgroundAudio = pipController.onStop()
        if (family.adult &&
            !isChangingConfigurations &&
            !isFinishing &&
            !restarting &&
            !isInPictureInPictureMode &&
            !keepingBackgroundAudio
        ) {
            family.stoppedAt = android.os.SystemClock.elapsedRealtime()
        } else if (keepingBackgroundAudio) {
            family.stoppedAt = null
        }
        com.dialbird.app.recording.RecordingScheduler.stopForegroundDueWatcher()
        super.onStop()
    }

    override fun onDestroy() {
        if (!playerStarted) {
            super.onDestroy()
            return
        }
        deepLinkRouter.cancelPendingSearch()
        afrController.unregisterDisplayListener()
        thermalMonitor.unregister()
        pipController.unregisterReceiversAndCleanupOnDestroy()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!playerStarted || restarting) return super.dispatchKeyEvent(event)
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
        if (playerStarted && !restarting) pipController.onUserLeaveHint()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (playerStarted && !restarting) pipController.onPictureInPictureUiStateChanged(pipState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        com.dialbird.app.i18n.AppLocaleContext.invalidateCache()
        if (hasPipFeature && !isInPictureInPictureMode && playerStarted && !restarting) {
            // Re-push PiP bounds after decor relayout so portrait/landscape rotation never keeps
            // a stale AOSP mSourceRectHint when no live video rect is active.
            window?.decorView?.post {
                if (!isDestroyed && !isFinishing && !isInPictureInPictureMode && playerStarted && !restarting) {
                    pipController.updatePipParams()
                }
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (playerStarted && !restarting) pipController.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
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
                        val hzPart = AfrDisplayController.stripHzSuffix(entry.substring(atIdx + 1)).toFloatOrNull()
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
                            val hz = AfrDisplayController.stripHzSuffix(entry.removePrefix("@")).toFloatOrNull()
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

    internal data class AfrSignal(val hdrFormat: String, val radioChannelId: String?)

    companion object {
        // Distinguish audio-only playback from a TV tune that has not reported its FPS yet.
        internal fun afrSignal(slot: com.dialbird.app.player.api.PlayerSlotState?): AfrSignal = AfrSignal(
            hdrFormat = slot?.hdrFormat?.ifBlank { "SDR" } ?: "SDR",
            radioChannelId = slot?.takeIf { it.isRadio && !it.firstFrameRendered }?.channelId,
        )

        internal const val PREF_AFR_MODE_WHITELIST = AfrDisplayController.PREF_AFR_MODE_WHITELIST
        internal const val PREF_AFR_ALLOWED_RESOLUTIONS = AfrDisplayController.PREF_AFR_ALLOWED_RESOLUTIONS
        internal const val PREF_AFR_ALLOWED_REFRESH_RATES = AfrDisplayController.PREF_AFR_ALLOWED_REFRESH_RATES
        internal const val MAX_AFR_RELATIVE_DIFF = AfrDisplayController.MAX_AFR_RELATIVE_DIFF

        internal fun isWithinAfrTolerance(modeRefreshHz: Float, targetHz: Float): Boolean =
            AfrDisplayController.isWithinAfrTolerance(modeRefreshHz, targetHz)

        internal fun parseResolutionToken(raw: String): Pair<Int, Int>? =
            AfrDisplayController.parseResolutionToken(raw)

        internal fun parseAfrWhitelist(
            entriesRaw: Set<String> = emptySet(),
            resolutionsRaw: Set<String> = emptySet(),
            refreshRatesRaw: Set<String> = emptySet(),
        ): AfrModeWhitelist = AfrDisplayController.parseAfrWhitelist(entriesRaw, resolutionsRaw, refreshRatesRaw)

        internal fun findMatchingMode(
            modes: List<DisplayModeSpec>,
            target: DisplayModeSpec,
        ): DisplayModeSpec? = AfrDisplayController.findMatchingMode(modes, target)

        internal fun selectBestAfrDisplayMode(
            afrMode: AfrMode,
            videoFpsFloat: Float,
            videoActive: Boolean,
            activeHdrFormat: String = "SDR",
            currentMode: DisplayModeSpec?,
            baselineMode: DisplayModeSpec? = currentMode,
            supportedModes: List<DisplayModeSpec>,
            whitelist: AfrModeWhitelist = AfrModeWhitelist(),
        ): AfrModeSelectionResult = AfrDisplayController.selectBestAfrDisplayMode(
            afrMode = afrMode,
            videoFpsFloat = videoFpsFloat,
            videoActive = videoActive,
            activeHdrFormat = activeHdrFormat,
            currentMode = currentMode,
            baselineMode = baselineMode,
            supportedModes = supportedModes,
            whitelist = whitelist,
        )

        internal fun shouldApplyDisplayModeChange(
            targetModeId: Int,
            activeModeId: Int,
            lastAppliedDisplayModeId: Int,
            currentWindowPreferredModeId: Int = lastAppliedDisplayModeId,
            pendingAfrTargetModeId: Int = 0,
            retrySuppressed: Boolean = false,
        ): Boolean = AfrDisplayController.shouldApplyDisplayModeChange(
            targetModeId = targetModeId,
            activeModeId = activeModeId,
            lastAppliedDisplayModeId = lastAppliedDisplayModeId,
            currentWindowPreferredModeId = currentWindowPreferredModeId,
            pendingAfrTargetModeId = pendingAfrTargetModeId,
            retrySuppressed = retrySuppressed,
        )

        internal fun shouldHoldAfrForUiState(st: MainUiState): Boolean =
            AfrDisplayController.shouldHoldAfrForUiState(st)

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
        ): Boolean = AfrDisplayController.shouldHoldAfrTransition(
            activeSection = activeSection,
            showOnboardingOverlay = showOnboardingOverlay,
            showProfilePicker = showProfilePicker,
            showCastCredentialWarning = showCastCredentialWarning,
            lanSetupActive = lanSetupActive,
            hasActiveReminderBanner = hasActiveReminderBanner,
            hasCatchupDiagnosticsOpen = hasCatchupDiagnosticsOpen,
            hasWindowFocus = hasWindowFocus,
            isResumed = isResumed,
            isInPip = isInPip,
        )

        internal fun parseMediaPlayFromSearchExtras(
            action: String?,
            mediaFocus: String?,
            queryExtra: String?,
            titleExtra: String?,
            textExtra: String?,
            dataUriString: String?,
        ): MediaPlaySearchRequest? = DeepLinkAndSearchRouter.parseMediaPlayFromSearchExtras(
            action = action,
            mediaFocus = mediaFocus,
            queryExtra = queryExtra,
            titleExtra = titleExtra,
            textExtra = textExtra,
            dataUriString = dataUriString,
        )

        internal fun findBestSearchChannelMatch(
            channels: List<ChannelEntity>,
            query: String,
        ): ChannelEntity? = DeepLinkAndSearchRouter.findBestSearchChannelMatch(channels, query)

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
        ): Boolean = AfrDisplayController.shouldRefreshBaselineDisplayMode(
            baselineDisplayId = baselineDisplayId,
            activeDisplayId = activeDisplayId,
            baselineDisplayModeId = baselineDisplayModeId,
            lastAppliedDisplayModeId = lastAppliedDisplayModeId,
            currentModeId = currentModeId,
            currentWidth = currentWidth,
            currentHeight = currentHeight,
            baselineWidth = baselineWidth,
            baselineHeight = baselineHeight,
        )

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
                appLanguageTag = state.appLanguageTag,
                parentalUnlocked = state.parent.enabled && state.parent.unlocked,
            )
    }
}
